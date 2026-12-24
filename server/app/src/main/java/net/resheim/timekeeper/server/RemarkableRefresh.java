package net.resheim.timekeeper.server;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import io.agroal.api.AgroalDataSource;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

/** Two in-flight owners per replica. A live read-only exchange never starts a background worker. */
@ApplicationScoped
class RemarkableRefresh {
    private static final Logger LOG = Logger.getLogger(RemarkableRefresh.class);
    private static final int BATCH = 25;
    @Inject ServerStore store;
    @Inject VaultLimits limits;
    @Inject AgroalDataSource datasource;
    @Inject InstanceRestoreFence restoreFence;
    @Inject RemarkableCloud.Exchange exchange;
    @ConfigProperty(name = "timekeeper.remarkable.device-key") Optional<String> key;

    private final Semaphore capacity = new Semaphore(2);
    private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final java.util.concurrent.ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("remarkable-refresh").factory());
    private volatile boolean closed;
    private String cursor;

    boolean capable() { return !closed && key.isPresent() && exchange instanceof RemarkableCloud.PublicationExchange; }

    Optional<RemarkableSchedule> scheduler() {
        if (!capable()) return Optional.empty();
        return Optional.of(new RemarkableSchedule(store, limits, key, (RemarkableCloud.PublicationExchange) exchange));
    }

    void start(@Observes StartupEvent event) {
        if (capable()) timer.scheduleWithFixedDelay(this::sweep, 5, 5, TimeUnit.SECONDS);
    }

    @PreDestroy void close() {
        closed = true;
        timer.shutdownNow();
        workers.shutdownNow();
    }

    void wake() {
        if (capable()) {
            try { timer.execute(this::sweep); }
            catch (RejectedExecutionException stopping) { /* A durable request survives shutdown. */ }
        }
    }

    private void sweep() {
        if (!capable() || capacity.availablePermits() == 0) return;
        var owners = new ArrayList<String>();
        String sql = "SELECT r.owner_id FROM tk_resource r JOIN tk_account a ON a.owner_id=r.owner_id "
                + "WHERE r.entity_type=? AND r.id=? AND a.state<>'DISABLED' "
                + (cursor == null ? "" : "AND r.owner_id>? ") + "ORDER BY r.owner_id FETCH FIRST " + BATCH + " ROWS ONLY";
        try (var connection = datasource.getConnection(); var held = restoreFence.enter(connection);
                var query = connection.prepareStatement(sql)) {
            query.setString(1, RemarkableConnections.AUTH);
            query.setObject(2, RemarkableConnections.ID);
            if (cursor != null) query.setString(3, cursor);
            try (var rows = query.executeQuery()) {
                while (rows.next()) owners.add(rows.getString(1));
            }
        } catch (SQLException | RuntimeException unavailable) {
            LOG.warn("reMarkable polling deferred");
            return;
        }

        var scheduler = scheduler();
        if (scheduler.isEmpty()) return;
        var schedule = scheduler.get();
        for (var owner : owners) {
            if (closed || !capacity.tryAcquire()) return;
            cursor = owner;
            boolean submitted = false;
            try {
                var claim = schedule.claim(owner);
                if (claim.isEmpty()) continue;
                workers.submit(() -> {
                    try { schedule.execute(claim.get()); }
                    catch (RuntimeException unavailable) { LOG.warn("reMarkable pass deferred"); }
                    finally { capacity.release(); }
                });
                submitted = true;
            } catch (ApiFailure inactive) {
                if (inactive.status >= 500) LOG.warn("reMarkable claim deferred");
            } catch (RuntimeException unavailable) {
                LOG.warn("reMarkable worker unavailable");
            } finally {
                if (!submitted) capacity.release();
            }
        }
        if (owners.size() < BATCH) cursor = null;
    }
}
