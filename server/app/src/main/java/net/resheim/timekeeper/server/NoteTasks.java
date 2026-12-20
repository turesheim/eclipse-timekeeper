package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import net.resheim.eclipse.timekeeper.domain.*;
import net.resheim.eclipse.timekeeper.service.Commands.*;

/** Owner-private checklist identities. All source and task writes share the owner transaction. */
final class NoteTasks {
    static final String DOCUMENT="NOTE_TASK_DOC",LINK="NOTE_TASK_LINK";
    private final ServerStore store;
    NoteTasks(ServerStore store){this.store=store;}
    private static UUID id(String type,UUID source){return UUID.nameUUIDFromBytes(("timekeeper-note-tasks:"+type+":"+source).getBytes(StandardCharsets.UTF_8));}
    private static UUID id(VaultSources.Ref ref){return id(ref.type(),ref.id());}
    private static VaultSources.Ref reference(JsonNode value){return NoteReferences.key(value.path("sourceType").asText(),value.path("sourceKey").asText());}
    private static NoteTaskMarkup.Item item(JsonNode value){return new NoteTaskMarkup.Item(value.path("marker").asInt(),value.path("summary").asText(),value.path("checked").asBoolean(),value.path("depth").asInt());}
    private static boolean completed(Task task){return task.planning().status()==TaskStatus.COMPLETED;}
    private Task task(UUID id){return store.find("TASK",id).map(value->(Task)decode("TASK",value)).orElse(null);}
    private ObjectNode record(VaultSources.Ref ref){return store.find(DOCUMENT,id(ref)).map(value->((ObjectNode)value).deepCopy()).orElseGet(()->{
        var value=object().put("id",id(ref).toString()).put("sourceType",ref.type()).put("sourceKey",ref.key());value.putArray("items");return value;
    });}
    boolean hasLinks(VaultSources.Ref ref){return !record(ref).path("items").isEmpty();}
    private void save(String type,UUID id,ObjectNode fields){
        var previous=store.find(type,id).orElse(null);long version=previous==null?-1:previous.path("version").asLong();if(version>=9007199254740991L)throw ApiFailure.conflict();
        var value=fields.deepCopy().put("id",id.toString()).put("ownerId",store.owner());value.remove("version");
        if(previous!=null){var comparable=((ObjectNode)previous).deepCopy();comparable.remove("version");if(comparable.equals(value))return;}value.put("version",version+1);
        if(previous==null)store.update("INSERT INTO tk_resource(owner_id,entity_type,id,version,payload) VALUES(?,?,?,?,?)",store.owner(),type,id,0,value.toString());
        else if(store.update("UPDATE tk_resource SET version=?,payload=? WHERE owner_id=? AND entity_type=? AND id=? AND version=?",version+1,value.toString(),store.owner(),type,id,version)!=1)throw new ApiFailure(412,"STALE_VERSION");
    }
    private static String summary(String text){return text.codePointCount(0,text.length())<=1024?text:text.substring(0,text.offsetByCodePoints(0,1023))+"…";}
    private Task planning(Task task,boolean checked,java.time.Instant importedAt){
        if(completed(task)==checked&&(importedAt==null||!checked||task.planning().completedAt().equals(Optional.of(importedAt))))return task;
        return store.service().updateTaskPlanning(new UpdateTaskPlanning(task.id(),task.version(),new TaskPlanning(checked?TaskStatus.COMPLETED:TaskStatus.NOT_STARTED,task.planning().scheduledDate(),checked?Optional.of(importedAt==null?store.now():importedAt):Optional.empty())));
    }
    private Task create(VaultSources.Ref ref,String text,boolean checked,Instant importedAt){
        LocalDate scheduled=null,due=null;
        if(ref.type().equals(DayNotes.TYPE)){
            scheduled=due=DayNotes.date(ref.key());
        }else if(ref.type().equals(WeekNotes.TYPE)){
            scheduled=WeekNotes.week(ref.key()).monday();
            due=scheduled.plusDays(6);
            // Task dates use four-digit years. The last supported day is still within this ISO week.
            if(due.getYear()>9999)due=LocalDate.of(9999,12,31);
        }
        var planning=new TaskPlanning(checked?TaskStatus.COMPLETED:TaskStatus.NOT_STARTED,Optional.ofNullable(scheduled),
                checked?Optional.of(importedAt==null?store.now():importedAt):Optional.empty());
        var timing=new TaskTiming(Optional.empty(),Optional.ofNullable(due).map(TaskMoment::dateOnly));
        return store.service().createTask(new CreateTask(Optional.empty(),Optional.empty(),summary(text),Optional.empty(),
                Set.of(),planning,TaskChecklist.empty(),timing,TaskImportance.ordinary()));
    }
    /** Invoked after a successful canonical Markdown write, including DAV/import writers. */
    void source(VaultSources.Ref ref,byte[] bytes){
        if(store.noteTaskSync()||bytes==null)return;
        store.withNoteTaskSync(()->{reconcile(ref,new String(bytes,StandardCharsets.UTF_8),null,null,-1);return null;});
    }
    void imported(VaultSources.Ref ref,byte[] bytes,NoteTaskImport policy,java.time.Instant completedAt){
        store.withNoteTaskSync(()->{reconcile(ref,new String(bytes,StandardCharsets.UTF_8),policy,completedAt,-1);return null;});
    }
    /** Explicit editing resolves one saved checkbox, never a title-based guess. */
    UUID resolve(VaultSources.Ref ref,String match,int offset){
        var source=new VaultSources(store,store.vaultLimits(),ref);var state=source.snapshot();if(state.deleted())throw ApiFailure.notFound();VaultCollection.match(state.tag(),match);
        String text=new String(source.read(),StandardCharsets.UTF_8),normalized=text.replace("\r\n","\n").replace('\r','\n');
        if(offset<0||offset>normalized.length())throw ApiFailure.validation();
        var candidates=NoteTaskMarkup.items(normalized);int selected=-1;
        for(int i=0;i<candidates.size();i++){
            int marker=candidates.get(i).marker(),start=normalized.lastIndexOf('\n',marker-1)+1,end=normalized.indexOf('\n',marker);if(end<0)end=normalized.length();
            if(offset>=start&&offset<=end){selected=i;break;}
        }
        if(selected<0)throw ApiFailure.notFound();
        var raw=NoteTaskMarkup.items(text);if(raw.size()!=candidates.size())throw new ApiFailure(503,"UNAVAILABLE");int index=selected;
        // Reconciliation preserves durable IDs. Only this explicit action may
        // recreate a deliberately removed/ignored task at the chosen checkbox.
        store.withNoteTaskSync(()->{reconcile(ref,text,null,null,raw.get(index).marker());return null;});
        return uuid(record(ref).path("items").get(index).path("taskId"));
    }
    private void reconcile(VaultSources.Ref ref,String source,NoteTaskImport policy,java.time.Instant importedAt,int requested){
        var previous=record(ref);var old=new ArrayList<NoteTaskMarkup.Item>();previous.path("items").forEach(value->old.add(item(value)));
        var next=NoteTaskMarkup.items(source);if(next.size()>1000)throw ApiFailure.validation();
        int[] matches=NoteTaskMatches.previous(old,next);var result=previous.deepCopy();var items=result.putArray("items");var retained=new HashSet<UUID>();String normalized=source;
        var assignments=next.stream().anyMatch(value->!value.assignments().isEmpty())?new NoteTaskAssignments(store):null;
        var association=new NoteClients(store).get(ref);
        for(int i=0;i<next.size();i++){
            var current=next.get(i);var before=matches[i]<0?null:previous.path("items").get(matches[i]);UUID taskId=before==null?null:uuid(before.path("taskId"));Task task=taskId==null?null:task(taskId);
            boolean edited=before==null||!current.summary().equals(before.path("summary").asText())||current.checked()!=before.path("checked").asBoolean();
            // Deleting a normal task is deliberate. Unrelated prose edits must
            // not resurrect it; editing its checkbox/title can create a new task.
            boolean created=false;
            if(task==null&&(edited||policy!=null||current.marker()==requested)&&policy!=NoteTaskImport.IGNORE){task=create(ref,current.summary(),policy==NoteTaskImport.COMPLETED||current.checked(),importedAt);taskId=task.id().value();created=true;}
            else if(task!=null){
                if(before!=null&&!current.summary().equals(before.path("summary").asText())&&!task.summary().equals(summary(current.summary())))task=store.service().updateTask(new UpdateTask(task.id(),task.version(),task.projectId(),task.parentTaskId(),summary(current.summary()),task.url()));
                if(policy==NoteTaskImport.COMPLETED)task=planning(task,true,importedAt);
                else if(before!=null&&current.checked()!=before.path("checked").asBoolean())task=planning(task,current.checked(),importedAt);
            }
            if(task!=null&&completed(task)!=current.checked())normalized=NoteTaskMarkup.checked(normalized,current,completed(task));
            // An ignored item has the same durable suppression as a deliberately
            // deleted task. Maintenance and prose-only edits cannot enroll it.
            if(taskId==null)taskId=UUID.randomUUID();
            if(task!=null&&association.hasNonNull("clientId")){
                // A note association is the enrollment default; explicit task
                // edits survive prose changes. NoteClients.assign still applies
                // an explicitly changed note association to all linked tasks.
                if(created||before==null||!previous.has("contentTag"))task=assign(task,uuid(association.get("clientId")),association.hasNonNull("projectId")?uuid(association.get("projectId")):null);
            }else if(task!=null&&assignments!=null&&(created||before==null||!previous.has("contentTag")||!current.summary().equals(before.path("summary").asText()))) {
                var assignment=assignments.resolve(current.assignments()).orElse(null);
                if(assignment!=null)task=assign(task,assignment.client(),assignment.project().map(ProjectId::value).orElse(null));
            }
            retained.add(taskId);boolean checked=task==null?current.checked():completed(task);
            items.add(object().put("taskId",taskId.toString()).put("marker",current.marker()).put("summary",current.summary()).put("checked",checked).put("depth",current.depth()));
            save(LINK,taskId,object().put("documentId",id(ref).toString()));
        }
        for(var value:previous.path("items")){UUID taskId=uuid(value.path("taskId"));if(!retained.contains(taskId)){
            var removed=task(taskId);
            // Preserve recorded work and independently managed subtasks.
            if(removed!=null&&!store.related("task","TASK",taskId)&&!store.related("parent","TASK",taskId))store.service().deleteTask(new DeleteTask(removed.id(),removed.version()));
            store.update("DELETE FROM tk_resource WHERE owner_id=? AND entity_type=? AND id=?",store.owner(),LINK,taskId);
        }}
        // A task may have changed while its source was in Trash. Restore its
        // current completion without reformatting the restored document.
        if(!normalized.equals(source))write(ref,normalized);
        result.put("contentTag",new VaultSources(store,store.vaultLimits(),ref).snapshot().tag()).put("sourceVersion",store.resourceVersion(ref.type(),ref.id()));save(DOCUMENT,id(ref),result);
    }
    private Task assign(Task task,UUID client,UUID project){
        var desired=Optional.ofNullable(project).map(ProjectId::new);var stored=store.find("TASK",task.id().value()).orElseThrow();UUID previous=stored.hasNonNull("clientId")?uuid(stored.get("clientId")):null;
        if(task.projectId().equals(desired)&&Objects.equals(previous,project==null?client:null))return task;
        task=store.service().updateTask(new UpdateTask(task.id(),task.version(),desired,task.parentTaskId(),task.summary(),task.url()));
        var fields=object();if(project!=null||client==null)fields.putNull("clientId");else fields.put("clientId",client.toString());store.clientDetails("TASK",task.id().value(),fields);return task;
    }
    /** Reassign only still-existing linked tasks; never recreate deliberately removed tasks. */
    void assign(VaultSources.Ref ref,UUID client,UUID project){
        store.withNoteTaskSync(()->{for(var item:record(ref).path("items")){var task=task(uuid(item.path("taskId")));if(task!=null)assign(task,client,project);}return null;});
    }
    /** Bounded maintenance enrolls older files without needing a browser read or edit. */
    void existing(String type,UUID sourceId){
        long version=store.resourceVersion(type,sourceId);if(version==0)return;
        var checkpoint=store.find(DOCUMENT,id(type,sourceId)).orElse(null);
        if(checkpoint!=null&&checkpoint.path("sourceVersion").asLong(-1)==version)return;
        VaultSources.Ref ref;
        if(type.equals(VaultContent.TYPE)){
            var entry=new VaultIndex(store).referenced(type,sourceId);
            if(entry==null||entry.path("deleted").asBoolean()||!entry.path("kind").asText().equals("MARKDOWN")||!new VaultSettings(store).allowed(VaultCollection.path(entry)))return;
            ref=VaultSources.fromEntry(entry);
        }else {var stored=store.find(type,sourceId).orElse(null);if(stored==null)return;ref=VaultSources.fromStored(type,stored);}
        var source=new VaultSources(store,store.vaultLimits(),ref);var state=source.snapshot();
        if(state.deleted())return;
        if(checkpoint!=null&&checkpoint.path("contentTag").asText().equals(state.tag()))save(DOCUMENT,id(ref),((ObjectNode)checkpoint).deepCopy().put("sourceVersion",version));
        else source(ref,source.read());
    }
    ObjectNode origin(UUID task){
        var link=store.find(LINK,task).orElseThrow(ApiFailure::notFound);
        var vault=new VaultCollection(store,store.vaultLimits());vault.initialize();
        return origin(vault,uuid(link.path("documentId")),false);
    }
    private ObjectNode origin(VaultCollection vault,UUID documentId,boolean compact){
        var document=store.find(DOCUMENT,documentId).orElseThrow(ApiFailure::notFound);var ref=reference(document);
        var entry=new VaultIndex(store).referenced(ref.type(),ref.id());
        if(entry==null||entry.path("deleted").asBoolean())throw ApiFailure.notFound();return vault.taskSourceMetadata(entry,compact);
    }
    /** Optional list projection; resolve each owned source once without changing task validators. */
    boolean originsReady(){
        return !store.hasResources(LINK)||new VaultState(store,store.vaultLimits()).catalogReady();
    }
    Map<String,ObjectNode> origins(){
        return originsForLinks(store.list(LINK),false);
    }
    Map<String,ObjectNode> origins(List<UUID> tasks,boolean compact){
        return originsForLinks(store.resourcesByIds(LINK,tasks),compact);
    }
    private Map<String,ObjectNode> originsForLinks(List<JsonNode> links,boolean compact){
        if(links.isEmpty())return Map.of();
        var vault=new VaultCollection(store,store.vaultLimits());vault.initialize();
        var documents=new HashMap<String,ObjectNode>();var result=new HashMap<String,ObjectNode>();var missing=new HashSet<String>();
        for(var link:links){
            String document=link.path("documentId").asText();if(missing.contains(document))continue;
            var entry=documents.get(document);
            if(entry==null){
                try{entry=origin(vault,UUID.fromString(document),compact);documents.put(document,entry);}
                catch(ApiFailure error){if(error.status!=404&&!(error.status==403&&error.code.equals("VAULT_CONFIG_DISABLED")))throw error;missing.add(document);continue;}
            }
            result.put(link.path("id").asText(),entry);
        }
        return result;
    }
    /** Called by the canonical task repository; guarded against source -> task recursion. */
    void task(Task task){
        if(store.noteTaskSync())return;
        var link=store.find(LINK,task.id().value()).orElse(null);if(link==null)return;
        var document=store.find(DOCUMENT,uuid(link.path("documentId"))).map(value->((ObjectNode)value).deepCopy()).orElse(null);if(document==null)throw new ApiFailure(503,"UNAVAILABLE");
        var ref=reference(document);var source=new VaultSources(store,store.vaultLimits(),ref);if(source.snapshot().deleted())return;
        var item=java.util.stream.StreamSupport.stream(document.path("items").spliterator(),false).filter(value->value.path("taskId").asText().equals(task.id().value().toString())).findFirst().orElse(null);
        if(item==null)throw new ApiFailure(503,"UNAVAILABLE");if(item.path("checked").asBoolean()==completed(task))return;
        String text=new String(source.read(),StandardCharsets.UTF_8);var parsed=NoteTaskMarkup.items(text);var actual=parsed.stream().filter(value->value.marker()==item.path("marker").asInt()&&value.summary().equals(item.path("summary").asText())).findFirst().orElse(null);
        if(actual==null||actual.checked()!=item.path("checked").asBoolean())throw new ApiFailure(412,"STALE_VERSION");
        store.withNoteTaskSync(()->{write(ref,NoteTaskMarkup.checked(text,actual,completed(task)));((ObjectNode)item).put("checked",completed(task));save(DOCUMENT,id(ref),document);return null;});
    }
    private void write(VaultSources.Ref ref,String text){
        byte[] bytes=text.getBytes(StandardCharsets.UTF_8);var source=new VaultSources(store,store.vaultLimits(),ref);
        if(ref.type().equals(VaultContent.TYPE)){
            var entry=new VaultIndex(store).referenced(ref.type(),ref.id());if(entry==null||entry.path("deleted").asBoolean()||!entry.path("kind").asText().equals("MARKDOWN"))throw ApiFailure.notFound();
            new VaultCollection(store,store.vaultLimits()).put(VaultCollection.path(entry),source.snapshot().tag(),false,bytes);
        }else source.write(source.snapshot().tag(),bytes,true);
    }
    void install(VaultSources.Ref ref,JsonNode items){
        var previous=record(ref);if(!previous.path("items").isEmpty())throw ApiFailure.conflict();
        var value=previous.deepCopy();value.set("items",items.deepCopy());value.put("contentTag",new VaultSources(store,store.vaultLimits(),ref).snapshot().tag()).put("sourceVersion",store.resourceVersion(ref.type(),ref.id()));save(DOCUMENT,id(ref),value);
        for(var item:items){UUID taskId=uuid(item.path("taskId"));if(store.find(LINK,taskId).isPresent())throw ApiFailure.conflict();save(LINK,taskId,object().put("documentId",id(ref).toString()));}
    }
}
