package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agroal.api.AgroalDataSource;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import net.resheim.eclipse.timekeeper.domain.*;
import net.resheim.eclipse.timekeeper.service.*;
import net.resheim.eclipse.timekeeper.service.Ports.*;

/** JDBC persistence adapter. Every read/write statement is bound to an owner. */
@ApplicationScoped
public class ServerStore {
    @Inject AgroalDataSource datasource;
    @Inject TokenRegistry tokens;
    @Inject BackendClock clock;
    @Inject AccountStore accounts;
    @Inject InstanceRestoreFence restoreFence;
    @Inject RecoveryMail recoveryMail;
    @Inject PasskeyRealm passkeyRealm;
    @Inject ServiceSettings serviceSettings;
    @Inject ServerInfo serverInfo;
    @Inject VaultLimits vaultLimits;
    VaultLimits vaultLimits(){return vaultLimits;}
    String restoreGeneration(){return restoreFence.generation();}
    Set<String> notesSearchOwners(){
        var owners=new HashSet<String>();
        try(var connection=datasource.getConnection();var held=restoreFence.enter(connection);var query=connection.createStatement();var rows=query.executeQuery("SELECT id FROM tk_owner")){
            while(rows.next())owners.add(rows.getString(1));return Set.copyOf(owners);
        }catch(SQLException failure){throw databaseFailure(failure);}
    }
    private final java.util.concurrent.ConcurrentMap<String,String> partitionDates=new java.util.concurrent.ConcurrentHashMap<>();
    private java.util.concurrent.ScheduledExecutorService maintenance;
    private Connection h2SchemaSession;
    @org.eclipse.microprofile.config.inject.ConfigProperty(name="quarkus.datasource.jdbc.url") String jdbcUrl;
    @org.eclipse.microprofile.config.inject.ConfigProperty(name="timekeeper.diagnostics.slow-transaction-ms",defaultValue="1000") long slowTransactionMillis;
    private static final org.jboss.logging.Logger TIMINGS=org.jboss.logging.Logger.getLogger(ServerStore.class);
    private final ThreadLocal<Context> context = new ThreadLocal<>();
    private final ThreadLocal<Map<String,Boolean>> changedTasks = new ThreadLocal<>();
    private final ThreadLocal<Boolean> providerObservation = new ThreadLocal<>();
    boolean observingProvider(){return Boolean.TRUE.equals(providerObservation.get());}
    <T>T providerObservation(Supplier<T> work){var prior=providerObservation.get();providerObservation.set(true);try{return work.get();}finally{if(prior==null)providerObservation.remove();else providerObservation.set(prior);}}
    /** Keep one rejected provider item from rolling back unrelated tasks in the same complete scan. */
    <T>T isolatedProviderItem(Supplier<T> work){
        java.sql.Savepoint point;
        try{point=currentConnection().setSavepoint();}catch(SQLException failure){throw databaseFailure(failure);}
        try{return work.get();}catch(RuntimeException failure){try{currentConnection().rollback(point);}catch(SQLException rollback){failure.addSuppressed(rollback);}throw failure;}
        finally{try{currentConnection().releaseSavepoint(point);}catch(SQLException failure){throw databaseFailure(failure);}}
    }
    private final ThreadLocal<UUID> creationClient = new ThreadLocal<>();
    private final ThreadLocal<TokenRegistry.Principal> journalPrincipal = new ThreadLocal<>();
    private final ThreadLocal<DayNoteHistory.Source> journalSource = new ThreadLocal<>();
    private final ThreadLocal<Boolean> noteTaskSync = new ThreadLocal<>();
    record Context(String owner, Connection connection, Instant now, boolean readOnly, RevisionDiagnostics.Write diagnostics) { }
    Connection currentConnection(){var current=context.get();return current==null?null:current.connection();}
    @org.eclipse.microprofile.config.inject.ConfigProperty(name="timekeeper.schema.allow-upgrade",defaultValue="false") boolean allowSchemaUpgrade;
    void start(@Observes StartupEvent event) throws Exception {
        DatabaseConfiguration.validate(jdbcUrl);
        try {
            if(postgres()) {
                try(var connection=datasource.getConnection()){initializeSchema(connection);}
            } else {
                // H2 2.4.240 IN-check comparators retain the DDL session. Pool
                // retirement must not close it while other connections are live
                // (h2database/h2database#4308). Keep this unpooled session until
                // runtime shutdown, without consuming a business-pool slot.
                var config=org.eclipse.microprofile.config.ConfigProvider.getConfig();
                var properties=new java.util.Properties();
                properties.putAll(datasource.getConfiguration().connectionPoolConfiguration().connectionFactoryConfiguration().jdbcProperties());
                properties.setProperty("user",config.getOptionalValue("quarkus.datasource.username",String.class).orElse("sa"));
                properties.setProperty("password",config.getOptionalValue("quarkus.datasource.password",String.class).orElse(""));
                h2SchemaSession=java.sql.DriverManager.getConnection(jdbcUrl,properties);
                initializeSchema(h2SchemaSession);
            }
            accounts.initialize();
            serviceSettings.initialize();
            passkeyRealm.initialize();
            recoveryMail.initialize();
            initializeConfiguredOwners();
            maintenance=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(work -> {
                var thread=new Thread(work,"Timekeeper day boundaries");thread.setDaemon(true);return thread;
            });
            maintenance.scheduleWithFixedDelay(this::maintainDays,1,1,java.util.concurrent.TimeUnit.SECONDS);
        }catch(Exception|Error failure){closeSchemaSession();throw failure;}
    }
    private static void logBoundaryFailure(Exception failure) {
        TIMINGS.warnf("Could not maintain daily activity boundaries %s",
                ProblemMapper.diagnostic("DAY_BOUNDARY_MAINTENANCE_FAILED",failure));
    }

    private void initializeSchema(Connection connection) throws Exception {
        ServerSchema.initializeOrValidate(connection,allowSchemaUpgrade);
        restoreFence.initialize(connection);
        // Apply only after validation: an acknowledged commit must survive process kill.
        if(!postgres())try(var statement=connection.createStatement()){statement.execute("SET WRITE_DELAY 0");}
    }
    @jakarta.annotation.PreDestroy void stopRuntime() {
        try{stopMaintenance();}finally{closeSchemaSession();}
    }
    void stopMaintenance() {
        if(maintenance==null)return;
        maintenance.shutdownNow();
        try {if(!maintenance.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS))
            System.getLogger(ServerStore.class.getName()).log(System.Logger.Level.WARNING,"Day-boundary maintenance did not stop within the shutdown deadline");}
        catch(InterruptedException stopped) {Thread.currentThread().interrupt();}
    }
    private void closeSchemaSession(){
        var session=h2SchemaSession;h2SchemaSession=null;
        if(session!=null)try{session.close();}catch(SQLException failure){TIMINGS.warn("Could not close the H2 schema session during runtime shutdown");}
    }
    private static String partitionDate(String zone,Instant now) {
        return zone+":"+now.atZone(java.time.ZoneId.of(zone)).toLocalDate();
    }
    boolean activityPartitionsCurrent() {
        try(var query=statement("SELECT zone_id FROM tk_owner WHERE id=?",owner());var rows=query.executeQuery()) {
            if(!rows.next())throw ApiFailure.notFound();
            return partitionDate(rows.getString(1),now()).equals(partitionDates.get(owner()));
        }catch(SQLException failure){throw databaseFailure(failure);}
    }
    private void maintainDays() {
        try {
            var owners=new java.util.HashMap<String,String>();
            try(var connection=datasource.getConnection();var held=restoreFence.enter(connection);var statement=connection.createStatement();
                var rows=statement.executeQuery("SELECT id,zone_id FROM tk_owner")) {
                while(rows.next()) owners.put(rows.getString(1),rows.getString(2));
            }
            Instant now=clock.now();
            for(var entry:owners.entrySet()) if(!partitionDate(entry.getValue(),now).equals(partitionDates.get(entry.getKey())))
                transaction(entry.getKey(),()->null);
        } catch(ApiFailure failure) {
            if(!InstanceRestoreFence.expected(failure))logBoundaryFailure(failure);
        } catch(RuntimeException | SQLException failure) {
            logBoundaryFailure(failure);
        }
    }
    void initializeConfiguredOwners() {
        var owners=new java.util.HashSet<String>();
        tokens.load().forEach(token -> owners.add(token.owner()));
        try(var connection=datasource.getConnection();var held=restoreFence.enter(connection);var query=connection.createStatement();var rows=query.executeQuery("SELECT id FROM tk_owner")) {
            while(rows.next()) owners.add(rows.getString(1));
        } catch(SQLException failure) {throw databaseFailure(failure);}
        for (String owner : owners) {
            transaction(owner,() -> { initializeDefaultLabels(); migrateClientDetails(); migrateWorkSessionDescriptions(); retireSessionLinks(); new DayLabels(this).migrate(); return null; });
        }
    }
    private void initializeDefaultLabels() {
        if (!list("LABEL").isEmpty()) return;
        var service=service();
        for (var label : DefaultLabels.definitions()) {
            service.createLabel(new net.resheim.eclipse.timekeeper.service.Commands.CreateLabel(
                    label.name(),Optional.of(label.hexColor())));
        }
    }
    public <T> T transaction(String owner, Supplier<T> work) {
        Context existing = context.get();
        if (existing != null) {
            if (!existing.owner().equals(owner)) throw new IllegalStateException("Cross-owner nested transaction");
            if(existing.readOnly())throw new IllegalStateException("Cannot write inside a read snapshot");
            return work.get();
        }
        long started=System.nanoTime(),acquired=0,locked=0,worked=0;String phase="pool",outcome="failed";
        try (var connection = datasource.getConnection();var held=restoreFence.enter(connection)) {
            acquired=System.nanoTime();phase="owner-lock";
            connection.setAutoCommit(false);
            try {
                // Provision a configured token owner without overwriting existing preferences.
                boolean created=false;
                try (var insert = connection.prepareStatement("INSERT INTO tk_owner(id,zone_id,version,revision,cursor_secret) VALUES(?,'UTC',0,0,?)"
                        + (postgres() ? " ON CONFLICT (id) DO NOTHING" : ""))) {
                    insert.setString(1,owner);
                    byte[] secret=new byte[32];new java.security.SecureRandom().nextBytes(secret);insert.setString(2,java.util.HexFormat.of().formatHex(secret));
                    try { created=insert.executeUpdate()!=0; } catch (SQLException e) { if (!"23505".equals(e.getSQLState())) throw e; }
                }
                RevisionDiagnostics.Write diagnostics;
                try (var lock = connection.prepareStatement("SELECT revision,cursor_secret FROM tk_owner WHERE id=? FOR UPDATE")) {
                    lock.setString(1,owner);
                    try (var rows = lock.executeQuery()) {
                        if (!rows.next()) throw new SQLException("Missing owner");
                        diagnostics = new RevisionDiagnostics.Write(rows.getLong(1),rows.getString(2));
                    }
                }
                locked=System.nanoTime();phase="work";
                context.set(new Context(owner,connection,clock.now(),false,diagnostics));
                changedTasks.set(new HashMap<>());
                AccountStore.ensureAccount(connection,owner);
                try(var initialized=statement("SELECT initialized FROM tk_account WHERE owner_id=?",owner);var rows=initialized.executeQuery()) {
                    if(!rows.next()) throw new SQLException("Missing account identity");
                    if(!rows.getBoolean(1)) {initializeDefaultLabels();update("UPDATE tk_account SET initialized=TRUE WHERE owner_id=?",owner);}
                }
                String date=partitionDate(profile().get("zoneId").asText(),now());
                if(!date.equals(partitionDates.get(owner))) service().rolloverActivities(new OwnerId(owner));
                T result = work.get();
                for(var task:changedTasks.get().entrySet()){
                    if(task.getValue())TaskProviderIntents.changed(this,task.getKey());
                    else providerObservation(()->{TaskProviderIntents.changed(this,task.getKey());return null;});
                }
                worked=System.nanoTime();phase="commit";
                long finalRevision=diagnostics.changed&&RevisionDiagnostics.recordsWrites()?revision():diagnostics.before;
                connection.commit();outcome="committed";partitionDates.put(owner,date);
                diagnostics.committed(finalRevision);
                return result;
            } catch (Throwable e) {
                if(e instanceof ApiFailure failure && failure.status>=500)outcome="server-error";
                try { connection.rollback(); } catch (SQLException rollback) { e.addSuppressed(rollback); }
                throw e;
            } finally { changedTasks.remove();context.remove(); }
        } catch (SQLException e) {outcome="database-error";throw databaseFailure(e);}
        finally {
            long ended=System.nanoTime(),elapsed=(ended-started)/1_000_000;
            if(elapsed>=Math.max(0,slowTransactionMillis) || outcome.endsWith("error")) {
                long poolEnd=acquired==0?ended:acquired,lockEnd=locked==0?ended:locked,workEnd=worked==0?ended:worked;
                TIMINGS.warnf("Database transaction outcome=%s phase=%s elapsed_ms=%d pool_ms=%d owner_lock_ms=%d work_ms=%d commit_ms=%d",
                        outcome,phase,elapsed,(poolEnd-started)/1_000_000,acquired==0?0:(lockEnd-acquired)/1_000_000,
                        locked==0?0:(workEnd-locked)/1_000_000,worked==0?0:(ended-worked)/1_000_000);
            }
        }
    }
    /** Committed canonical reads without provisioning, rollover or the owner write lock. */
    <T> T readSnapshot(String owner,Supplier<T> work){
        if(context.get()!=null)throw new IllegalStateException("Read snapshots must not nest inside owner transactions");
        try(var connection=datasource.getConnection();var held=restoreFence.enter(connection)){
            connection.setReadOnly(true);connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);connection.setAutoCommit(false);
            context.set(new Context(owner,connection,clock.now(),true,null));
            try{
                try(var query=statement("SELECT id FROM tk_owner WHERE id=?",owner);var rows=query.executeQuery()){if(!rows.next())throw ApiFailure.notFound();}
                return work.get();
            }finally{context.remove();connection.rollback();}
        }catch(SQLException failure){throw databaseFailure(failure);}
    }
    public <T> T authenticated(RequestIdentity identity,Supplier<T> work) {
        return transaction(identity.owner(),()->{
            identity.guard(current().connection());
            return asPrincipal(identity,work);
        });
    }
    /** Pure queries release credential locks before reading a consistent data snapshot. */
    public <T> T authenticatedReadSnapshot(RequestIdentity identity,Supplier<T> work) {
        return authenticatedReadSnapshot(identity,()->true,work);
    }
    /** Queries with lazy legacy preparation retain their first-use write transaction. */
    <T> T authenticatedReadSnapshot(RequestIdentity identity,java.util.function.BooleanSupplier ready,Supplier<T> work) {
        if(context.get()!=null)throw new IllegalStateException("Read snapshots must not nest inside owner transactions");
        try(var connection=datasource.getConnection();var held=restoreFence.enter(connection)) {
            connection.setAutoCommit(false);int isolation=connection.getTransactionIsolation();
            try {
                identity.guard(connection);boolean initialized;
                try(var query=connection.prepareStatement("SELECT initialized FROM tk_account WHERE owner_id=?")) {
                    query.setString(1,identity.owner());try(var rows=query.executeQuery()){initialized=rows.next()&&rows.getBoolean(1);}
                }
                connection.commit();
                if(initialized) {
                    connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);connection.setReadOnly(true);
                    T result=null;boolean prepared;
                    context.set(new Context(identity.owner(),connection,clock.now(),true,null));
                    try{prepared=ready.getAsBoolean();if(prepared)result=asPrincipal(identity,work);}finally{context.remove();}
                    connection.commit();connection.setReadOnly(false);connection.setTransactionIsolation(isolation);
                    // A revoked credential or disabled account must not receive the result.
                    if(prepared){identity.guard(connection);connection.commit();return result;}
                }
            } catch(Throwable failure) {
                try{connection.rollback();}catch(SQLException rollback){failure.addSuppressed(rollback);}throw failure;
            }
        }catch(SQLException failure){throw databaseFailure(failure);}
        // Preserve first-use initialization, default labels and legacy preparation.
        return authenticated(identity,work);
    }
    private <T> T asPrincipal(RequestIdentity identity,Supplier<T> work) {
        var previous=journalPrincipal.get();journalPrincipal.set(identity.principal());
        try{return work.get();}finally{if(previous==null)journalPrincipal.remove();else journalPrincipal.set(previous);}
    }
    /** Whitelist public client identity; never persist principal/session digests. */
    private ObjectNode safeJournalClient(TokenRegistry.Principal principal) {
        var result=object().put("authentication",principal.kind().equals("SESSION")?"BROWSER_SESSION":"API_TOKEN").putNull("tokenId");
        String digest=principal.digest();
        if(principal.kind().equals("SESSION")) {
            try(var query=statement("SELECT parent_digest FROM tk_auth_session WHERE owner_id=? AND digest=?",owner(),digest);var rows=query.executeQuery()) {
                digest=rows.next()?rows.getString(1):null;
            }catch(SQLException failure){throw databaseFailure(failure);}
        }
        if(digest!=null)try(var query=statement("SELECT id FROM tk_api_token WHERE owner_id=? AND digest=?",owner(),digest);var rows=query.executeQuery()) {
            if(rows.next())result.put("tokenId",rows.getObject(1,UUID.class).toString());
        }catch(SQLException failure){throw databaseFailure(failure);}
        return result;
    }
    <T> T withJournalSource(DayNoteHistory.Source source,Supplier<T> work) {
        var previous=journalSource.get();journalSource.set(source);
        try{return work.get();}finally{if(previous==null)journalSource.remove();else journalSource.set(previous);}
    }
    boolean noteTaskSync(){return Boolean.TRUE.equals(noteTaskSync.get());}
    <T> T withNoteTaskSync(Supplier<T> work){var previous=noteTaskSync.get();noteTaskSync.set(true);try{return work.get();}finally{if(previous==null)noteTaskSync.remove();else noteTaskSync.set(previous);}}
    DayNoteHistory.Source journalSource(){return Optional.ofNullable(journalSource.get()).orElse(DayNoteHistory.Source.INTERNAL);}
    ObjectNode journalClient(){var value=journalPrincipal.get();return value==null?object().put("authentication","INTERNAL").putNull("tokenId"):safeJournalClient(value);}
    ObjectNode journalBuild(){return serverInfo.journalIdentity();}
    private RuntimeException databaseFailure(SQLException e) {
        if ("23505".equals(e.getSQLState()) || "23503".equals(e.getSQLState()) || "23506".equals(e.getSQLState())) return ApiFailure.conflict();
        String state=e.getSQLState();
        TIMINGS.warnf("Database operation failed sql_state=%s",state!=null&&state.matches("[A-Z0-9]{5}")?state:"unknown");
        return new ApiFailure(503,"UNAVAILABLE");
    }
    Context current() { Context value = context.get(); if (value == null) throw new IllegalStateException("No owner transaction"); return value; }
    public String owner() { return current().owner(); }
    <T> T withCreationClient(UUID client,Supplier<T> work) {
        find("CLIENT",client).orElseThrow(ApiFailure::notFound);
        UUID previous=creationClient.get();creationClient.set(client);
        try {return work.get();} finally {if(previous==null) creationClient.remove();else creationClient.set(previous);}
    }
    public Instant now() { return current().now(); }
    PreparedStatement statement(String sql, Object... parameters) throws SQLException {
        var statement = current().connection().prepareStatement(sql);
        if(current().readOnly())statement.setQueryTimeout(5);
        for (int i=0;i<parameters.length;i++) statement.setObject(i+1,parameters[i]);
        return statement;
    }
    int update(String sql, Object... parameters) {
        if(current().readOnly())throw new IllegalStateException("Cannot write inside a read snapshot");
        try (var statement = statement(sql,parameters)) { return statement.executeUpdate(); }
        catch (SQLException e) { throw databaseFailure(e); }
    }
    public long revision() {
        try (var statement = statement("SELECT revision FROM tk_owner WHERE id=?",owner()); var rows = statement.executeQuery()) {
            if (!rows.next()) throw new IllegalStateException("Missing owner"); return rows.getLong(1);
        } catch (SQLException e) { throw databaseFailure(e); }
    }
    public byte[] cursorSecret() {
        try (var statement=statement("SELECT cursor_secret FROM tk_owner WHERE id=?",owner());var rows=statement.executeQuery()) {
            if (!rows.next()) throw new IllegalStateException("Missing owner");return java.util.HexFormat.of().parseHex(rows.getString(1));
        } catch (SQLException e) { throw databaseFailure(e); }
    }
    private static final UUID PROFILE_PREFERENCES=UUID.fromString("00000000-0000-0000-0000-000000000001");
    public ObjectNode profile() {
        try (var statement = statement("SELECT o.zone_id,o.version,l.locale FROM tk_owner o LEFT JOIN tk_locale l ON l.owner_id=o.id WHERE o.id=?",owner()); var rows = statement.executeQuery()) {
            if (!rows.next()) throw new IllegalStateException("Missing owner");
            var value = object(); value.put("ownerId",owner()); value.put("zoneId",rows.getString(1)); value.put("version",rows.getLong(2));value.put("locale",rows.getString(3));
            var preferences=find("PROFILE_PREF",PROFILE_PREFERENCES);
            value.putNull("weatherLocation");preferences.filter(saved->saved.hasNonNull("weatherLocation")).ifPresent(saved->value.set("weatherLocation",saved.get("weatherLocation").deepCopy()));
            value.put("holidayCountry",preferences.map(saved->saved.path("holidayCountry").asText(null)).orElse(null));
            value.put("typographyCss",preferences.map(saved->saved.path("typographyCss").asText(null)).orElse(null));value.putNull("textSnippets");preferences.filter(saved->saved.hasNonNull("textSnippets")).ifPresent(saved->value.set("textSnippets",saved.get("textSnippets").deepCopy()));return value;
        } catch (SQLException e) { throw databaseFailure(e); }
    }
    public ObjectNode updateProfile(String zone) {
        return updateProfile(zone,false,null);
    }
    public ObjectNode updateProfile(String zone,boolean updateLocale,String locale) {
        return updateProfile(zone,updateLocale,locale,false,null);
    }
    public ObjectNode updateProfile(String zone,boolean updateLocale,String locale,boolean updateHolidays,String holidayCountry) {
        return updateProfile(zone,updateLocale,locale,updateHolidays,holidayCountry,false,null);
    }
    public ObjectNode updateProfile(String zone,boolean updateLocale,String locale,boolean updateHolidays,String holidayCountry,boolean updateTypography,String typographyCss) {
        return updateProfile(zone,updateLocale,locale,updateHolidays,holidayCountry,updateTypography,typographyCss,false,null);
    }
    public ObjectNode updateProfile(String zone,boolean updateLocale,String locale,boolean updateHolidays,String holidayCountry,boolean updateTypography,String typographyCss,boolean updateSnippets,JsonNode snippets) {
        return updateProfile(zone,updateLocale,locale,updateHolidays,holidayCountry,updateTypography,typographyCss,updateSnippets,snippets,false,null);
    }
    public ObjectNode updateProfile(String zone,boolean updateLocale,String locale,boolean updateHolidays,String holidayCountry,boolean updateTypography,String typographyCss,boolean updateSnippets,JsonNode snippets,boolean updateWeather,JsonNode weatherLocation) {
        if(updateSnippets)snippets=TextSnippets.checked(snippets);
        var profile = profile(); long version = profile.get("version").asLong();
        if (update("UPDATE tk_owner SET zone_id=?,version=? WHERE id=? AND version=?",zone,version+1,owner(),version)!=1) throw new ApiFailure(412,"STALE_VERSION");
        if(updateLocale) {
            if(locale==null) update("DELETE FROM tk_locale WHERE owner_id=?",owner());
            else if(update("UPDATE tk_locale SET locale=? WHERE owner_id=?",locale,owner())==0) update("INSERT INTO tk_locale(owner_id,locale) VALUES(?,?)",owner(),locale);
        }
        if(updateHolidays || updateTypography || updateSnippets || updateWeather) {
            // Merge independent account preferences under the profile version
            // check. Resetting one preference must preserve the others.
            var preferences=(ObjectNode)find("PROFILE_PREF",PROFILE_PREFERENCES).map(JsonNode::deepCopy).orElseGet(JsonValues::object);
            preferences.put("id",PROFILE_PREFERENCES.toString()).put("ownerId",owner()).put("version",0);
            if(updateWeather) {if(weatherLocation==null||weatherLocation.isNull())preferences.remove("weatherLocation");else preferences.set("weatherLocation",weatherLocation.deepCopy());}
            if(updateHolidays) {if(holidayCountry==null) preferences.remove("holidayCountry");else preferences.put("holidayCountry",holidayCountry);}
            if(updateTypography) {if(typographyCss==null) preferences.remove("typographyCss");else preferences.put("typographyCss",typographyCss);}
            if(updateSnippets) {if(snippets==null)preferences.remove("textSnippets");else preferences.set("textSnippets",snippets);}
            update("DELETE FROM tk_resource WHERE owner_id=? AND entity_type='PROFILE_PREF' AND id=?",owner(),PROFILE_PREFERENCES);
            if(preferences.has("holidayCountry") || preferences.has("typographyCss") || preferences.has("textSnippets") || preferences.has("weatherLocation"))
                update("INSERT INTO tk_resource(owner_id,entity_type,id,version,payload) VALUES(?,'PROFILE_PREF',?,0,?)",owner(),PROFILE_PREFERENCES,preferences.toString());
        }
        change("PROFILE","UPDATED",owner()); return profile();
    }
    public Optional<JsonNode> find(String type, UUID id) {
        try (var statement = statement("SELECT id,version,payload FROM tk_resource WHERE owner_id=? AND entity_type=? AND id=?",owner(),type,id); var rows = statement.executeQuery()) {
            if (!rows.next()) return Optional.empty(); return Optional.of(checkedPayload(type,rows.getObject(1,UUID.class),rows.getLong(2),rows.getString(3)));
        } catch (SQLException e) { throw databaseFailure(e); }
    }
    /** Revalidate a canonical source without copying its document-sized payload. */
    long resourceVersion(String type,UUID id){
        try(var query=statement("SELECT version FROM tk_resource WHERE owner_id=? AND entity_type=? AND id=?",owner(),type,id);var rows=query.executeQuery()){
            return rows.next()?rows.getLong(1):0;
        }catch(SQLException failure){throw databaseFailure(failure);}
    }
    /** Owner-scoped existence check without loading document-sized payloads. */
    boolean hasResources(String...types){
        if(types.length==0)return false;
        var parameters=new Object[types.length+1];parameters[0]=owner();System.arraycopy(types,0,parameters,1,types.length);
        String placeholders=String.join(",",Collections.nCopies(types.length,"?"));
        try(var query=statement("SELECT 1 FROM tk_resource WHERE owner_id=? AND entity_type IN ("+placeholders+") FETCH FIRST 1 ROWS ONLY",parameters);var rows=query.executeQuery()){
            return rows.next();
        }catch(SQLException failure){throw databaseFailure(failure);}
    }
    List<JsonNode> resourcePage(String type,UUID after,int limit){
        if(limit<1||limit>NotesSearchChanges.MAX_BATCH)throw new IllegalArgumentException("Invalid resource page");
        // H2 needs the constant key prefix in ORDER BY to stop at the page limit.
        String sql="SELECT id,version,payload FROM tk_resource WHERE owner_id=? AND entity_type=?"+(after==null?"":" AND id>?")+" ORDER BY owner_id,entity_type,id FETCH FIRST "+limit+" ROWS ONLY";
        var result=new ArrayList<JsonNode>();
        try(var query=after==null?statement(sql,owner(),type):statement(sql,owner(),type,after);var rows=query.executeQuery()){
            while(rows.next())result.add(checkedPayload(type,rows.getObject(1,UUID.class),rows.getLong(2),rows.getString(3)));return List.copyOf(result);
        }catch(SQLException failure){throw databaseFailure(failure);}
    }
    /** SQL access to canonical JSON fields shared by H2 and PostgreSQL. */
    String resourceField(String... path) {
        if(postgres())return "(payload::jsonb #>> '{"+String.join(",",path)+"}')";
        String expression="(payload FORMAT JSON)";
        for(String field:path)expression="("+expression+".\""+field+"\")";
        return "NULLIF(TRIM(BOTH '\"' FROM CAST("+expression+" AS VARCHAR)), 'null')";
    }
    private String resourceInstant(String field) {
        // All persisted instants are canonical UTC. Pad the fraction to nine
        // digits for exact comparisons, including PostgreSQL's sub-microseconds.
        return "RPAD(REPLACE(REPLACE("+resourceField(field)+",'Z',''),'.',''),28,'0')";
    }
    private String instantKey(Instant instant) {
        return new java.time.format.DateTimeFormatterBuilder().appendInstant(9).toFormatter().format(instant).replace("Z","").replace(".","");
    }
    String overlappingResources(boolean includeRunning) {
        String start=resourceInstant("start"),end=resourceInstant("end");
        return start+" < ? AND ("+end+" > ?"+(includeRunning?" OR "+end+" IS NULL":"")+")";
    }
    private record CollectionScope(String owner,String secret,String generation,long revision,String type,UUID after,
                                   int limit,String condition,List<Object> arguments,boolean latestPerClient) { }
    // Only retain bounded page identities. Payloads are read from the current authenticated snapshot.
    private final Map<CollectionScope,List<UUID>> scopedPages=Collections.synchronizedMap(new LinkedHashMap<>(64,0.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<CollectionScope,List<UUID>> eldest){return size()>64;}
    });
    private long collectionRevision(String type){
        // Plain note changes cannot affect either result. Note source changes
        // can affect task membership, but never work-session membership.
        String excluded=type.equals("WORK_SESSION")?"('PROFILE_NOTES','PROFILE_NOTE_SRC')":"('PROFILE_NOTES')";
        try(var query=statement("SELECT sequence FROM tk_change WHERE owner_id=? AND entity_type NOT IN "+excluded+" ORDER BY sequence DESC FETCH FIRST 1 ROWS ONLY",owner());var rows=query.executeQuery()){
            return rows.next()?rows.getLong(1):revision();
        }catch(SQLException failure){throw databaseFailure(failure);}
    }
    private record PlannedRevision(String owner,String secret,String generation,long revision) { }
    private record PlannedTask(UUID id,String scheduled,String due,boolean completed) {
        boolean inRange(String from,String to,boolean includeOverdue){
            return matches(scheduled,from,to)||matches(due,from,to)
                    ||includeOverdue&&!completed&&due!=null&&due.compareTo(from)<0;
        }
        private static boolean matches(String value,String from,String to){
            return value!=null&&value.compareTo(from)>=0&&value.compareTo(to)<0;
        }
    }
    private final Map<PlannedRevision,List<PlannedTask>> plannedDates=Collections.synchronizedMap(new LinkedHashMap<>(16,0.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<PlannedRevision,List<PlannedTask>> eldest){return size()>16;}
    });
    /** Reuse a small, complete set of planned dates across adjacent calendar windows. */
    List<JsonNode> plannedTaskRows(String from,String to,boolean includeOverdue,UUID after,int limit){
        if(!current().readOnly())return null;
        var revision=new PlannedRevision(owner(),HexFormat.of().formatHex(cursorSecret()),restoreGeneration(),collectionRevision("TASK"));
        var dates=plannedDates.get(revision);
        if(dates==null){
            String scheduled=resourceField("scheduledDate"),due=resourceField("due","date");
            String sql="SELECT id,"+scheduled+","+due+","+resourceField("status")+" FROM tk_resource WHERE owner_id=? AND entity_type='TASK' AND ("+scheduled+
                    " IS NOT NULL OR "+due+" IS NOT NULL) AND COALESCE("+resourceField("deleted")+",'false')<>'true'"+
                    " ORDER BY owner_id,entity_type,id FETCH FIRST 501 ROWS ONLY";
            var selected=new ArrayList<PlannedTask>();
            try(var query=statement(sql,owner());var rows=query.executeQuery()){
                while(rows.next())selected.add(new PlannedTask(rows.getObject(1,UUID.class),rows.getString(2),rows.getString(3),"COMPLETED".equals(rows.getString(4))));
            }catch(SQLException failure){throw databaseFailure(failure);}
            dates=List.copyOf(selected);plannedDates.put(revision,dates);
        }
        // A dense planning catalog still uses the original scoped SQL query.
        if(dates.size()==501)return null;
        var ids=dates.stream().filter(task->task.inRange(from,to,includeOverdue)&&(after==null||task.id().toString().compareTo(after.toString())>0))
                .limit(limit).map(PlannedTask::id).toList();
        return resourcesByIds("TASK",ids);
    }
    List<JsonNode> scopedCollectionRows(String type,UUID after,int limit,String condition,List<Object> arguments,boolean latestPerClient){
        if(!current().readOnly())return collectionRows(type,after,limit,condition,arguments,latestPerClient);
        var key=new CollectionScope(owner(),HexFormat.of().formatHex(cursorSecret()),restoreGeneration(),collectionRevision(type),type,after,
                limit,condition,List.copyOf(arguments),latestPerClient);
        var ids=scopedPages.get(key);
        if(ids!=null)return resourcesByIds(type,ids);
        var rows=collectionRows(type,after,limit,condition,arguments,latestPerClient);
        scopedPages.put(key,rows.stream().map(row->uuid(row.get("id"))).toList());
        return rows;
    }
    List<JsonNode> collectionRows(String type,UUID after,int limit,String condition,List<Object> arguments,boolean latestPerClient) {
        var params=new ArrayList<Object>();params.add(owner());params.add(type);params.addAll(arguments);
        String columns="owner_id,entity_type,id,version,payload";
        String where=" FROM tk_resource WHERE owner_id=? AND entity_type=?"+(condition.isEmpty()?"":" AND "+condition);
        String selection="SELECT "+columns+where;
        if(latestPerClient)selection="SELECT "+columns+" FROM (SELECT "+columns+",ROW_NUMBER() OVER (PARTITION BY "+resourceField("clientId")
                +" ORDER BY "+resourceInstant("start")+" DESC,id) AS row_position"+where+") ranked WHERE row_position=1";
        if(after!=null){selection+=" AND id>?";params.add(after);}
        selection+=" ORDER BY owner_id,entity_type,id FETCH FIRST "+limit+" ROWS ONLY";
        return selectedResources(type,selection,params);
    }
    private List<JsonNode> selectedResources(String type,String sql,List<Object> params) {
        var result=new ArrayList<JsonNode>();
        try(var query=statement(sql,params.toArray());var rows=query.executeQuery()) {
            while(rows.next())result.add(checkedPayload(type,rows.getObject("id",UUID.class),rows.getLong("version"),rows.getString("payload")));
            return List.copyOf(result);
        }catch(SQLException failure){throw databaseFailure(failure);}
    }
    List<JsonNode> resourcesByIds(String type,List<UUID> ids) {
        if(ids.isEmpty())return List.of();
        String placeholders=String.join(",",Collections.nCopies(ids.size(),"?"));
        return collectionRows(type,null,ids.size(),"id IN ("+placeholders+")",new ArrayList<>(ids),false);
    }
    List<JsonNode> overlappingResources(String type,Instant from,Instant to) {
        return selectedResources(type,"SELECT id,version,payload FROM tk_resource WHERE owner_id=? AND entity_type=? AND "+overlappingResources(now().isAfter(from)),
                List.of(owner(),type,instantKey(to),instantKey(from)));
    }
    List<Object> overlapArguments(Instant from,Instant to){return List.of(instantKey(to),instantKey(from));}
    public List<JsonNode> list(String type) {
        List<JsonNode> list = new ArrayList<>();
        try (var statement = statement("SELECT id,version,payload FROM tk_resource WHERE owner_id=? AND entity_type=? ORDER BY id",owner(),type); var rows = statement.executeQuery()) {
            while (rows.next()) list.add(checkedPayload(type,rows.getObject(1,UUID.class),rows.getLong(2),rows.getString(3)));
            return List.copyOf(list);
        } catch (SQLException e) { throw databaseFailure(e); }
    }
    /** Stream one resource kind while building derived indexes for an existing account. */
    void scan(String type,java.util.function.Consumer<JsonNode> visitor) {
        try(var query=statement("SELECT id,version,payload FROM tk_resource WHERE owner_id=? AND entity_type=? ORDER BY id",owner(),type)) {
            query.setFetchSize(32);
            try(var rows=query.executeQuery()) {
                while(rows.next())visitor.accept(checkedPayload(type,rows.getObject(1,UUID.class),rows.getLong(2),rows.getString(3)));
            }
        }catch(SQLException failure){throw databaseFailure(failure);}
    }
    List<JsonNode> list(String type,UUID first,UUID last) {
        var result=new ArrayList<JsonNode>();
        try(var statement=statement("SELECT id,version,payload FROM tk_resource WHERE owner_id=? AND entity_type=? AND id>=? AND id<=? ORDER BY id",owner(),type,first,last);var rows=statement.executeQuery()) {
            while(rows.next())result.add(checkedPayload(type,rows.getObject(1,UUID.class),rows.getLong(2),rows.getString(3)));return List.copyOf(result);
        }catch(SQLException failure){throw databaseFailure(failure);}
    }
    /** Bounded range reads use the existing owner/type/id resource primary key. */
    List<JsonNode> list(String type,UUID first,UUID last,int limit) {
        if(limit<1||limit>NotesSearchChanges.MAX_BATCH)throw new IllegalArgumentException("Invalid resource batch");
        var result=new ArrayList<JsonNode>();
        try(var statement=statement("SELECT id,version,payload FROM tk_resource WHERE owner_id=? AND entity_type=? AND id>=? AND id<=? ORDER BY owner_id,entity_type,id FETCH FIRST "+limit+" ROWS ONLY",owner(),type,first,last);var rows=statement.executeQuery()){
            while(rows.next())result.add(checkedPayload(type,rows.getObject(1,UUID.class),rows.getLong(2),rows.getString(3)));return List.copyOf(result);
        }catch(SQLException failure){throw databaseFailure(failure);}
    }
    /** Indexed owner-private children without loading canonical document bytes. */
    List<JsonNode> children(String type,UUID parent,String kind) {
        var result=new ArrayList<JsonNode>();
        String sql="SELECT child.id,child.version,child.payload FROM tk_relation link JOIN tk_resource child ON child.owner_id=link.owner_id AND child.entity_type=link.to_type AND child.id=link.to_id "
                +"WHERE link.owner_id=? AND link.from_type=? AND link.from_id=? AND link.kind=? AND link.to_type=? ORDER BY child.id";
        try(var query=statement(sql,owner(),type,parent,kind,type);var rows=query.executeQuery()) {
            while(rows.next())result.add(checkedPayload(type,rows.getObject(1,UUID.class),rows.getLong(2),rows.getString(3)));
            return List.copyOf(result);
        }catch(SQLException failure){throw databaseFailure(failure);}
    }
    private JsonNode checkedPayload(String type, UUID id, long version, String json) {
        JsonNode value = parse(json);
        if (!owner().equals(value.path("ownerId").asText()) || !id.toString().equals(value.path("id").asText()) || version!=value.path("version").asLong(-1))
            throw new IllegalStateException("Stored resource identity/version mismatch");
        if (value instanceof com.fasterxml.jackson.databind.node.ObjectNode node) {
            node.remove("workSessionId");
            if(type.equals("TASK")) {
                if(!node.has("syncListId")){
                    var homes=new HashSet<String>();for(var ref:node.path("externalReferences"))if(ref.hasNonNull("taskListId")&&Set.of("google","microsoft").contains(ref.path("providerId").asText())){
                        var list=find("TASK_LIST",uuid(ref.get("taskListId")));if(list.isEmpty())continue;var connection=find("TASK_CONNECTION",uuid(list.get().get("connectionId")));if(connection.isPresent()&&connection.get().path("providerId").equals(ref.path("providerId"))&&ref.path("repositoryId").asText().equals(TaskCloudPull.repository(connection.get().path("remoteAccountId").asText(),list.get().path("remoteListId").asText())))homes.add(ref.path("taskListId").asText());
                    }
                    if(homes.size()==1)node.put("syncListId",homes.iterator().next());else node.putNull("syncListId");
                }
                if(!node.has("deleted"))node.put("deleted",false);
                if(!node.has("status"))node.put("status",TaskStatus.NOT_STARTED.name());
                if(!node.has("scheduledDate"))node.putNull("scheduledDate");
                if(!node.has("completedAt"))node.putNull("completedAt");
                if(!node.has("checklistItems"))node.putArray("checklistItems");
                if(!node.has("start"))node.putNull("start");
                if(!node.has("due"))node.putNull("due");
                if(!node.has("priority"))node.put("priority",TaskPriority.UNSPECIFIED.name());
                if(!node.has("flagged"))node.put("flagged",false);
                if(!node.has("urgent"))node.put("urgent",false);
            }
        }
        return value;
    }
    /** Retire only obsolete metadata; keep IDs, versions, timers and recorded work untouched. */
    void retireSessionLinks() {
        try (var query=statement("SELECT id,payload FROM tk_resource WHERE owner_id=? AND entity_type='ACTIVITY'",owner());var rows=query.executeQuery()) {
            var changed=new java.util.LinkedHashMap<UUID,String>();
            while(rows.next()) {
                var node=(com.fasterxml.jackson.databind.node.ObjectNode)parse(rows.getString(2));
                if(node.remove("workSessionId")!=null) changed.put(rows.getObject(1,UUID.class),node.toString());
            }
            changed.forEach((id,json)->update("UPDATE tk_resource SET payload=? WHERE owner_id=? AND entity_type='ACTIVITY' AND id=?",json,owner(),id));
        } catch(SQLException failure) {throw databaseFailure(failure);}
        update("DELETE FROM tk_relation WHERE owner_id=? AND from_type='ACTIVITY' AND kind='workSession' AND to_type='WORK_SESSION'",owner());
    }
    public <T> T save(String type,T value) {
        if(value instanceof Task task&&task.syncListId().isEmpty()&&task.externalReferences().size()==1){
            var previous=find("TASK",task.id().value());var reference=task.externalReferences().iterator().next();
            if(previous.isPresent()&&previous.get().path("externalReferences").isEmpty()&&reference.taskListId().filter(new TaskProviderHomes(this)::managed).isPresent()){
                var locatedNode=snapshot(owner(),task.withSyncList(reference.taskListId()));locatedNode.put("version",task.version());
                @SuppressWarnings("unchecked") T located=(T)decode("TASK",locatedNode);value=located;
            }
        }
        var node = snapshot(owner(),value);
        if(value instanceof Task task&&task.deleted()){
            var previous=find("TASK",task.id().value());
            if(previous.isPresent()){
                var keys=new HashSet<ExternalTaskReferenceKey>(task.externalAliases());task.externalReferences().forEach(ref->keys.add(ref.key()));
                var marker=find("TASK_TOMBSTONE",task.id().value());
                if(marker.isEmpty()){save("TASK_TOMBSTONE",new TaskTombstone(task.id().value(),now(),previous.get().path("version").asLong(),keys));change("TASK_TOMBSTONE","CREATED",task.id().value().toString());}
                else if(!keys.isEmpty()){
                    var known=aliases(marker.get().path("externalReferences"));if(!known.containsAll(keys)){
                        var updated=((ObjectNode)marker.get()).deepCopy();var references=updated.withArray("externalReferences");for(var key:keys)if(!known.contains(key))references.add(object().put("providerId",key.providerId()).put("repositoryId",key.repositoryId()).put("externalId",key.externalId()));
                        long version=marker.get().path("version").asLong()+1;updated.put("version",version);update("UPDATE tk_resource SET version=?,payload=? WHERE owner_id=? AND entity_type=? AND id=?",version,updated.toString(),owner(),"TASK_TOMBSTONE",task.id().value());change("TASK_TOMBSTONE","UPDATED",task.id().value().toString());
                    }
                }
            }
        }
        if(type.equals("TASK")) {
            var previous=find(type,uuid(node.get("id"))).orElse(null);
            if(!node.hasNonNull("projectId")&&previous!=null&&previous.hasNonNull("clientId"))node.set("clientId",previous.get("clientId").deepCopy());
        }
        if (type.equals("PROJECT") || type.equals("WORK_SESSION")) {
            var previous=find(type,uuid(node.get("id"))).orElse(null);
            node.put("clientId",previous!=null && previous.hasNonNull("clientId") ? previous.get("clientId").asText()
                    : creationClient.get()!=null ? creationClient.get().toString() : defaultClient().get("id").asText());
            if(type.equals("PROJECT") && previous!=null && previous.has("icon")) node.set("icon",previous.get("icon").deepCopy());
            if(type.equals("WORK_SESSION")) {
                // Web-only metadata survives domain timer/interval writes.
                node.set("labelIds",previous!=null && previous.has("labelIds") ? previous.get("labelIds").deepCopy() : array());
                if(previous!=null && previous.has("projectId")) node.set("projectId",previous.get("projectId").deepCopy());
            }
        }
        UUID id = uuid(node.get("id")); long version = node.get("version").asLong();
        if (version==0) update("INSERT INTO tk_resource(owner_id,entity_type,id,version,payload) VALUES(?,?,?,?,?)",owner(),type,id,version,node.toString());
        else if (update("UPDATE tk_resource SET version=?,payload=? WHERE owner_id=? AND entity_type=? AND id=? AND version=?",version,node.toString(),owner(),type,id,version-1)!=1)
            throw new ApiFailure(412,"STALE_VERSION");
        update("DELETE FROM tk_relation WHERE owner_id=? AND from_type=? AND from_id=?",owner(),type,id);
        if (value instanceof Task task) {
            task.projectId().ifPresent(project -> relation(type,id,"project","PROJECT",project.value()));
            task.parentTaskId().ifPresent(parent -> relation(type,id,"parent","TASK",parent.value()));
            Set<UUID> lists=new HashSet<>();task.syncListId().ifPresent(lists::add);task.externalReferences().forEach(reference -> reference.taskListId().ifPresent(lists::add));
            lists.forEach(list -> relation(type,id,"list","TASK_LIST",list));
            Set<UUID> sections=new HashSet<>();task.externalReferences().forEach(reference -> reference.sectionId().ifPresent(sections::add));
            sections.forEach(section -> relation(type,id,"section","TASK_SECTION",section));
            update("DELETE FROM tk_external_reference WHERE owner_id=? AND entity_type='TASK' AND task_id=?",owner(),id);
            task.externalReferences().forEach(reference -> {
                if (postgres()) update("INSERT INTO tk_external_reference(owner_id,provider_id,repository_id,external_id,entity_type,task_id,reference_key) VALUES(?,?,?,?,'TASK',?,?)",
                        owner(),reference.providerId(),reference.repositoryId(),reference.externalId(),id,
                        referenceKey(reference.providerId(),reference.repositoryId(),reference.externalId()));
                else update("INSERT INTO tk_external_reference(owner_id,provider_id,repository_id,external_id,entity_type,task_id) VALUES(?,?,?,?,'TASK',?)",
                        owner(),reference.providerId(),reference.repositoryId(),reference.externalId(),id);
            });
            task.externalAliases().forEach(alias -> {
                if (postgres()) update("INSERT INTO tk_external_reference(owner_id,provider_id,repository_id,external_id,entity_type,task_id,reference_key) VALUES(?,?,?,?,'TASK',?,?)",
                        owner(),alias.providerId(),alias.repositoryId(),alias.externalId(),id,
                        referenceKey(alias.providerId(),alias.repositoryId(),alias.externalId()));
                else update("INSERT INTO tk_external_reference(owner_id,provider_id,repository_id,external_id,entity_type,task_id) VALUES(?,?,?,?,'TASK',?)",
                        owner(),alias.providerId(),alias.repositoryId(),alias.externalId(),id);
            });
        }
        if (value instanceof TaskList list) relation(type,id,"connection","TASK_CONNECTION",list.connectionId());
        if (value instanceof TaskListSection section) relation(type,id,"list","TASK_LIST",section.taskListId());
        if (value instanceof TaskAttachment attachment) relation(type,id,"attachment","TASK",attachment.taskId());
        if (value instanceof TaskSyncCursor cursor) {
            relation(type,id,"connection","TASK_CONNECTION",cursor.connectionId());
            cursor.listId().ifPresent(list -> relation(type,id,"list","TASK_LIST",list));
        }
        if (value instanceof Activity activity) {
            activity.task().ifPresent(task -> relation(type,id,"task","TASK",task.value()));
            activity.projectId().ifPresent(project -> relation(type,id,"project","PROJECT",project.value()));
            activity.labelIds().forEach(label -> relation(type,id,"label","LABEL",label.value()));
            if (activity.end().isPresent()) update("DELETE FROM tk_active WHERE owner_id=? AND activity_id=?",owner(),id);
            else if (active().isEmpty()) update("INSERT INTO tk_active(owner_id,entity_type,activity_id) VALUES(?,'ACTIVITY',?)",owner(),id);
            else if (!active().orElseThrow().get("id").asText().equals(id.toString())) throw ApiFailure.conflict();
        }
        if (node.hasNonNull("clientId")) relation(type,id,"client","CLIENT",uuid(node.get("clientId")));
        if(type.equals("WORK_SESSION")) {
            node.path("labelIds").forEach(label -> relation(type,id,"label","LABEL",uuid(label)));
            if(node.hasNonNull("projectId")) relation(type,id,"project","PROJECT",uuid(node.get("projectId")));
        }
        if(value instanceof Task task)new NoteTasks(this).task(task);
        return value;
    }
    /** Task HTTP responses include server-owned client metadata and its canonical ETag. */
    ObjectNode taskSnapshot(Task task){
        var value=(ObjectNode)find("TASK",task.id().value()).orElseThrow(ApiFailure::notFound);
        if(value.path("version").asLong()!=task.version())throw new ApiFailure(412,"STALE_VERSION");
        return value.deepCopy();
    }
    private JsonNode defaultClient() {
        UUID id=UUID.nameUUIDFromBytes(("timekeeper-default-client:"+owner()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return find("CLIENT",id).orElseGet(() -> {
            var node=object();node.put("id",id.toString());node.put("ownerId",owner());node.put("version",0);
            node.put("name","General");node.put("color","#2563eb");writeClient(node);change("CLIENT","CREATED",id.toString());return node;
        });
    }
    void migrateClientDetails() {
        for(String type:List.of("PROJECT","WORK_SESSION")) for(var old:list(type)) {
            if(old.hasNonNull("clientId")) continue;
            var node=((ObjectNode)old).deepCopy();long version=node.get("version").asLong();
            node.put("clientId",defaultClient().get("id").asText());
            node.put("version",version+1);
            if(update("UPDATE tk_resource SET payload=?,version=? WHERE owner_id=? AND entity_type=? AND id=? AND version=?",node.toString(),version+1,owner(),type,uuid(node.get("id")),version)!=1) throw new ApiFailure(412,"STALE_VERSION");
            relation(type,uuid(node.get("id")),"client","CLIENT",uuid(node.get("clientId")));
            change(type,"UPDATED",node.get("id").asText());
        }
    }
    /** Owner-locked, repeatable payload migration; interval and catalogue links stay intact. */
    void migrateWorkSessionDescriptions() {
        var migrated=new java.util.HashMap<UUID,ImportProvenance.DescriptionMigration>();
        for(var old:list("WORK_SESSION")) {
            if(!old.has("title")) continue;
            var node=((ObjectNode)old).deepCopy();long version=node.path("version").asLong();
            node.put("summary",WorkSessionDescriptions.summary(old));node.remove("title");node.put("version",version+1);
            if(update("UPDATE tk_resource SET payload=?,version=? WHERE owner_id=? AND entity_type='WORK_SESSION' AND id=? AND version=?",
                    node.toString(),version+1,owner(),uuid(node.get("id")),version)!=1) throw new ApiFailure(412,"STALE_VERSION");
            migrated.put(uuid(node.get("id")),new ImportProvenance.DescriptionMigration(version,hash(canonical(old).toString()),node));
            change("WORK_SESSION","UPDATED",node.path("id").asText());
        }
        ImportProvenance.workSessionDescriptions(this,migrated);
    }
    JsonNode createClient(JsonNode input) {
        var node=((ObjectNode)input).deepCopy();node.put("id",UUID.randomUUID().toString());node.put("ownerId",owner());node.put("version",0);node.put("retired",input.path("retired").asBoolean(false));
        writeClient(node);change("CLIENT","CREATED",node.get("id").asText());return node;
    }
    JsonNode updateClient(UUID id,long version,JsonNode input) {
        var previous=find("CLIENT",id).orElseThrow(ApiFailure::notFound);
        var node=((ObjectNode)input).deepCopy();node.put("id",id.toString());node.put("ownerId",owner());node.put("version",version+1);node.put("retired",input.has("retired")?input.get("retired").asBoolean():previous.path("retired").asBoolean(false));
        writeClient(node);change("CLIENT","UPDATED",id.toString());return node;
    }
    private void writeClient(ObjectNode node) {
        long version=node.get("version").asLong();UUID id=uuid(node.get("id"));
        if(version==0) update("INSERT INTO tk_resource(owner_id,entity_type,id,version,payload) VALUES(?,'CLIENT',?,0,?)",owner(),id,node.toString());
        else if(update("UPDATE tk_resource SET version=?,payload=? WHERE owner_id=? AND entity_type='CLIENT' AND id=? AND version=?",version,node.toString(),owner(),id,version-1)!=1) throw new ApiFailure(412,"STALE_VERSION");
    }
    /** Completes a domain mutation in the same owner-locked transaction and version/event. */
    JsonNode clientDetails(String type,UUID id,JsonNode input) {
        var node=((ObjectNode)find(type,id).orElseThrow(ApiFailure::notFound)).deepCopy();
        if(input.has("clientId")) {
            if(type.equals("TASK")&&input.get("clientId").isNull())node.remove("clientId");
            else {UUID client=uuid(input.get("clientId"));find("CLIENT",client).orElseThrow(ApiFailure::notFound);node.put("clientId",client.toString());}
        }
        if(type.equals("TASK")&&node.hasNonNull("projectId")) {
            var project=find("PROJECT",uuid(node.get("projectId"))).orElseThrow(ApiFailure::notFound);
            if(input.hasNonNull("clientId")&&!input.get("clientId").equals(project.get("clientId")))throw ApiFailure.conflict();
            node.remove("clientId");
        }
        if(type.equals("PROJECT") && input.has("icon")) node.set("icon",input.get("icon").deepCopy());
        if(type.equals("PROJECT") && input.has("clientId")) {
            // Reassign sessions explicitly before moving a project to another client.
            // Historical client totals must never change as a side effect of editing a project.
            var previous=find(type,id).orElseThrow(ApiFailure::notFound);
            if(!node.get("clientId").equals(previous.get("clientId")) && sessionUsesProject(id)) throw ApiFailure.conflict();
        }
        if(type.equals("WORK_SESSION")) {
            if(input.has("projectId")) node.set("projectId",input.get("projectId").deepCopy());
            if(node.hasNonNull("projectId")) {
                var project=find("PROJECT",uuid(node.get("projectId"))).orElseThrow(ApiFailure::notFound);
                if(input.has("clientId") && !input.get("clientId").equals(project.get("clientId"))) throw ApiFailure.validation();
                node.set("clientId",project.get("clientId").deepCopy());
            }
            update("DELETE FROM tk_relation WHERE owner_id=? AND from_type='WORK_SESSION' AND from_id=? AND kind='project'",owner(),id);
            if(node.hasNonNull("projectId")) relation(type,id,"project","PROJECT",uuid(node.get("projectId")));
        }
        if(type.equals("WORK_SESSION") && input.has("labelIds")) {
            var assigned=node.putArray("labelIds");
            labels(input.get("labelIds")).stream().map(label->label.value()).sorted().forEach(label->{
                find("LABEL",label).orElseThrow(ApiFailure::notFound);assigned.add(label.toString());
            });
            update("DELETE FROM tk_relation WHERE owner_id=? AND from_type='WORK_SESSION' AND from_id=? AND kind='label'",owner(),id);
            assigned.forEach(label->relation(type,id,"label","LABEL",uuid(label)));
        }
        if(update("UPDATE tk_resource SET payload=? WHERE owner_id=? AND entity_type=? AND id=? AND version=?",node.toString(),owner(),type,id,node.get("version").asLong())!=1) throw new ApiFailure(412,"STALE_VERSION");
        update("DELETE FROM tk_relation WHERE owner_id=? AND from_type=? AND from_id=? AND kind='client'",owner(),type,id);
        if(node.hasNonNull("clientId"))relation(type,id,"client","CLIENT",uuid(node.get("clientId")));
        if(type.equals("PROJECT")&&input.has("clientId"))new NoteClients(this).projectClientChanged(id,uuid(node.get("clientId")));return node;
    }
    private boolean sessionUsesProject(UUID project) {
        try(var query=statement("SELECT 1 FROM tk_relation WHERE owner_id=? AND from_type='WORK_SESSION' AND kind='project' AND to_type='PROJECT' AND to_id=? FETCH FIRST 1 ROW ONLY",owner(),project);var rows=query.executeQuery()) {return rows.next();}
        catch(SQLException failure) {throw databaseFailure(failure);}
    }
    private void relation(String fromType,UUID fromId,String kind,String toType,UUID toId) {
        update("INSERT INTO tk_relation(owner_id,from_type,from_id,kind,to_type,to_id) VALUES(?,?,?,?,?,?)",owner(),fromType,fromId,kind,toType,toId);
    }
    public void delete(String type,UUID id) {
        if(Set.of("TASK_CONNECTION","TASK_LIST").contains(type)&&TaskProviderWrites.references(this,type,id))throw ApiFailure.conflict();
        // Older replicas may have written a legacy link after startup cleanup.
        if(type.equals("WORK_SESSION")) update("DELETE FROM tk_relation WHERE owner_id=? AND from_type='ACTIVITY' AND kind='workSession' AND to_type='WORK_SESSION' AND to_id=?",owner(),id);
        JsonNode existing = find(type,id).orElseThrow(ApiFailure::notFound);
        update("DELETE FROM tk_relation WHERE owner_id=? AND from_type=? AND from_id=?",owner(),type,id);
        if ("TASK".equals(type)) update("DELETE FROM tk_external_reference WHERE owner_id=? AND entity_type='TASK' AND task_id=?",owner(),id);
        if ("ACTIVITY".equals(type)) update("DELETE FROM tk_active WHERE owner_id=? AND activity_id=?",owner(),id);
        if (update("DELETE FROM tk_resource WHERE owner_id=? AND entity_type=? AND id=? AND version=?",owner(),type,id,existing.get("version").asLong())!=1) throw new ApiFailure(412,"STALE_VERSION");
        if(type.equals(VaultIndex.ENTRY))new NotesSearchChanges(this).changed(existing,null);
    }
    boolean related(String kind,String type,UUID id) {
        try (var statement = statement("SELECT 1 FROM tk_relation WHERE owner_id=? AND kind=? AND to_type=? AND to_id=? FETCH FIRST 1 ROW ONLY",owner(),kind,type,id); var rows = statement.executeQuery()) { return rows.next(); }
        catch (SQLException e) { throw databaseFailure(e); }
    }
    Optional<JsonNode> byReference(ExternalTaskReferenceKey reference) {
        String sql="SELECT task_id FROM tk_external_reference WHERE owner_id=? AND provider_id=? AND repository_id=? AND external_id=?"
                + (postgres() ? " AND reference_key=?" : "");
        Object[] parameters=postgres()
                ? new Object[]{owner(),reference.providerId(),reference.repositoryId(),reference.externalId(),referenceKey(reference.providerId(),reference.repositoryId(),reference.externalId())}
                : new Object[]{owner(),reference.providerId(),reference.repositoryId(),reference.externalId()};
        try (var statement = statement(sql,parameters); var rows = statement.executeQuery()) {
            return rows.next() ? find("TASK",rows.getObject(1,UUID.class)) : Optional.empty();
        } catch (SQLException e) { throw databaseFailure(e); }
    }
    public Optional<JsonNode> active() {
        try (var statement = statement("SELECT activity_id FROM tk_active WHERE owner_id=?",owner()); var rows = statement.executeQuery()) {
            if (!rows.next()) return Optional.empty();
            var value = find("ACTIVITY",rows.getObject(1,UUID.class)).orElseThrow(() -> new IllegalStateException("Missing active resource"));
            if (!value.get("end").isNull()) throw new IllegalStateException("Ended active resource"); return Optional.of(value);
        } catch (SQLException e) { throw databaseFailure(e); }
    }
    // Persist the invalidation scope alongside the owner-local sequence. The
    // change endpoint exposes both private types as the existing PROFILE event.
    static final String NOTES_CHANGE = "PROFILE_NOTES", NOTE_SOURCES_CHANGE = "PROFILE_NOTE_SRC";
    void noteChanged(boolean taskSources) {
        change(taskSources ? NOTE_SOURCES_CHANGE : NOTES_CHANGE, "UPDATED", owner());
    }
    public void change(String type,String change,String id) {
        long sequence = revision()+1;
        if (sequence>9007199254740991L) throw new IllegalStateException("Sequence exhausted");
        update("UPDATE tk_owner SET revision=? WHERE id=?",sequence,owner());
        update("INSERT INTO tk_change(owner_id,sequence,entity_type,entity_id,change_type,occurred_at) VALUES(?,?,?,?,?,?)",owner(),sequence,type,id,change,timestamp(now()));
        context.get().diagnostics().changed=true;
        if(type.equals("TASK"))changedTasks.get().merge(id,!observingProvider(),Boolean::logicalOr);
    }
    private boolean postgres() { return DatabaseConfiguration.postgres(jdbcUrl); }
    private String referenceKey(String provider, String repository, String external) {
        // Bound index size without truncating the full Unicode identity; lookups also compare all fields.
        return hash(MAPPER.createArrayNode().add(provider).add(repository).add(external).toString());
    }
    Object timestamp(Instant value) {
        // PostgreSQL timestamps have microsecond precision; preserve the API's nanoseconds.
        return postgres() ? value.toString() : OffsetDateTime.ofInstant(value,ZoneOffset.UTC);
    }
    Instant timestamp(java.sql.ResultSet rows, int column) throws SQLException {
        return postgres() ? Instant.parse(rows.getString(column)) : rows.getObject(column,OffsetDateTime.class).toInstant();
    }
    public WorkSessionService workSessionService() {
        String owner=owner();var ports=new ScopedPorts(owner);
        return new DefaultWorkSessionService(new WorkSessionPorts(ports.sessions(),ports.activities(),WorkSessionId::random,ServerStore.this::now,
                scopedServiceTransaction(owner),
                event -> change(event.entityType().name(),event.changeType().name(),event.entityId())));
    }
    public TimekeeperService service() {
        String owner = owner(); ScopedPorts ports = new ScopedPorts(owner);
        var ids = new IdentifierSource() {
            public ProjectId newProjectId() { return new ProjectId(UUID.randomUUID()); }
            public TaskId newTaskId() { return new TaskId(UUID.randomUUID()); }
            public ActivityId newActivityId() { return new ActivityId(UUID.randomUUID()); }
            public LabelId newLabelId() { return new LabelId(UUID.randomUUID()); }
        };
        var time=new TimeSource() {
            public Instant now() {return ServerStore.this.now();}
            public java.time.ZoneId zone(OwnerId ignored) {return java.time.ZoneId.of(profile().get("zoneId").asText());}
        };
        return new DefaultTimekeeperService(new ServicePorts(ports.projects(),ports.tasks(),ports.activities(),ports.labels(),ids,time,
                scopedServiceTransaction(owner),
                event -> change(event.entityType().name(),event.changeType().name(),event.entityId())),workSessionService());
    }
    private TransactionRunner scopedServiceTransaction(String owner) {
        return new TransactionRunner() {
            @Override public <T> T required(Supplier<T> work) {
                if(!owner.equals(owner()))throw new IllegalStateException("Service reused outside its owner scope");
                // The caller already chose a transaction or a read snapshot. SQL writes
                // still fail in the read snapshot.
                return work.get();
            }
        };
    }
    private class ScopedPorts {
        private final String boundOwner;
        ScopedPorts(String owner) { boundOwner=owner; }
        void check() { if (!boundOwner.equals(owner())) throw new IllegalStateException("Owner port reused outside its scope"); }
        <T> Optional<T> get(String type,UUID id,Class<T> target) { check(); return find(type,id).map(node -> target.cast(decode(type,node))); }
        <T> List<T> all(String type,Class<T> target) { check(); return list(type).stream().map(node -> target.cast(decode(type,node))).toList(); }
        ProjectRepository projects() { return new ProjectRepository() {
            public Optional<Project> find(ProjectId id) { return get("PROJECT",id.value(),Project.class); }
            public List<Project> findAllProjects() { return all("PROJECT",Project.class); }
            public Project save(Project value) { check(); return ServerStore.this.save("PROJECT",value); }
            public void delete(ProjectId id) { check(); ServerStore.this.delete("PROJECT",id.value()); }
        }; }
        TaskRepository tasks() { return new TaskRepository() {
            public Optional<Task> find(TaskId id) { return get("TASK",id.value(),Task.class); }
            public Optional<Task> findByExternalReference(ExternalTaskReferenceKey reference) { check(); return byReference(reference).map(node -> (Task)decode("TASK",node)); }
            public List<Task> findAllTasks() { return all("TASK",Task.class); }
            public boolean existsByProject(ProjectId id) { check(); return related("project","PROJECT",id.value()); }
            public boolean existsByParent(TaskId id) { check(); return list("TASK").stream().anyMatch(task->!task.path("deleted").asBoolean()&&task.path("parentTaskId").asText().equals(id.value().toString())); }
            public void validateSyncHome(Optional<Task> current,Optional<UUID> list){new TaskProviderHomes(ServerStore.this).validate(current,list);}
            public List<TaskList> synchronizedTaskLists(){return new TaskProviderHomes(ServerStore.this).lists();}
            public Task save(Task value) { check(); return ServerStore.this.save("TASK",value); }
            public void delete(TaskId id) {
                check();var task=get("TASK",id.value(),Task.class).orElseThrow(ApiFailure::notFound);
                TaskProviderWrites.deleted(ServerStore.this,task);
                var identities=new HashSet<ExternalTaskReferenceKey>(task.externalAliases());
                task.externalReferences().forEach(reference -> identities.add(reference.key()));
                for(var attachment:ServerStore.this.list("TASK_ATTACHMENT")) if(attachment.path("taskId").asText().equals(id.value().toString())) {
                    UUID attachmentId=uuid(attachment.get("id"));ServerStore.this.delete("TASK_ATTACHMENT",attachmentId);
                    change("TASK_ATTACHMENT","DELETED",attachmentId.toString());
                }
                ServerStore.this.delete("TASK",id.value());
                if(!identities.isEmpty()) {
                    ServerStore.this.save("TASK_TOMBSTONE",new TaskTombstone(id.value(),now(),task.version(),identities));
                    change("TASK_TOMBSTONE","CREATED",id.value().toString());
                }
            }
        }; }
        LabelRepository labels() { return new LabelRepository() {
            public Optional<Label> find(LabelId id) { return get("LABEL",id.value(),Label.class); }
            public List<Label> findAllLabels() { return all("LABEL",Label.class); }
            public Label save(Label value) { check(); return ServerStore.this.save("LABEL",value); }
            public void delete(LabelId id) { check(); ServerStore.this.delete("LABEL",id.value()); }
        }; }
        WorkSessionRepository sessions() {return new WorkSessionRepository() {
            public Optional<WorkSession> find(WorkSessionId id) {return get("WORK_SESSION",id.value(),WorkSession.class);}
            public Optional<WorkSession> findOpenWorkSessionByOwner(OwnerId owner) {
                check();if(!boundOwner.equals(owner.value())) throw ApiFailure.notFound();
                return scopedCollectionRows("WORK_SESSION",null,1,resourceField("end")+" IS NULL",List.of(),false).stream().map(value->(WorkSession)decode("WORK_SESSION",value)).findFirst();
            }
            public List<WorkSession> findWorkSessions(OwnerId owner) {
                check();if(!boundOwner.equals(owner.value())) throw ApiFailure.notFound();return all("WORK_SESSION",WorkSession.class);
            }
            public List<Activity> findSessionActivities(WorkSessionId id) {
                check();return all("ACTIVITY",Activity.class).stream().filter(value -> value.workSessionId().equals(Optional.of(id))).toList();
            }
            public WorkSession save(WorkSession value) {check();return ServerStore.this.save("WORK_SESSION",value);}
            public void delete(WorkSessionId id) {check();ServerStore.this.delete("WORK_SESSION",id.value());}
        };}
        ActivityRepository activities() { return new ActivityRepository() {
            public List<Activity> findAllActivities() {return all("ACTIVITY",Activity.class);}
            public Optional<Activity> find(ActivityId id) { return get("ACTIVITY",id.value(),Activity.class); }
            public Optional<Activity> findOpenByOwner(OwnerId id) { check(); if (!owner().equals(id.value())) throw ApiFailure.notFound(); return active().map(node -> (Activity)decode("ACTIVITY",node)); }
            public List<Activity> findOverlapping(Instant from,Instant to,Optional<OwnerId> owner,Optional<TaskId> task) {
                check(); if (owner.isPresent() && !boundOwner.equals(owner.get().value())) throw ApiFailure.notFound();
                return overlappingResources("ACTIVITY",from,to).stream().map(value->(Activity)decode("ACTIVITY",value))
                        .filter(value -> task.isEmpty() || task.get().equals(value.taskId())).toList();
            }
            public boolean existsByTask(TaskId id) { check(); return related("task","TASK",id.value()); }
            public boolean existsByLabel(LabelId id) { check(); return related("label","LABEL",id.value()); }
            public Activity save(Activity value) { check(); return ServerStore.this.save("ACTIVITY",value); }
            public Activity saveDailyPart(Activity value,Activity prior,boolean unchangedWork) {
                var saved=save(value);ImportProvenance.dailyPart(ServerStore.this,prior,saved,unchangedWork);
                if(prior!=null)new CalendarSubscriptions(ServerStore.this).inherit(prior.id().value(),saved.id().value());return saved;
            }
            public void delete(ActivityId id) { check(); ServerStore.this.delete("ACTIVITY",id.value()); }
        }; }
    }
}
