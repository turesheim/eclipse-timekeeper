package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.smallrye.common.annotation.Blocking;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.*;
import net.resheim.eclipse.timekeeper.domain.*;
import net.resheim.eclipse.timekeeper.service.Commands.*;
import net.resheim.eclipse.timekeeper.service.Queries.ActivityQuery;

@Path("/api/v1") @Blocking @Consumes("application/json") @Produces("application/json")
public class TimekeeperResource {
    @Inject ServerStore store;
    @Inject RequestIdentity identity;
    @Inject ContractInputs inputs;
    @Inject CommandReceipts receipts;
    @Inject Pages pages;
    @Context UriInfo uri;
    private Response tx(Supplier<ApiReplies> work) { return store.authenticated(identity,() -> work.get().response()); }
    private Response read(Supplier<ApiReplies> work) {return store.authenticatedReadSnapshot(identity,()->work.get().response());}
    private Response readActivities(Supplier<ApiReplies> work) {
        return store.authenticatedReadSnapshot(identity,store::activityPartitionsCurrent,()->work.get().response());
    }
    private static ApiReplies json(JsonNode value) { return new ApiReplies(200,value,null,null); }
    private static ApiReplies empty() { return new ApiReplies(204,null,null,null); }
    private JsonNode required(String type,UUID id) { return store.find(type,id).filter(value->!type.equals("TASK")||!value.path("deleted").asBoolean()).orElseThrow(ApiFailure::notFound); }
    private ExternalTaskReference checkedReference(ExternalTaskReference reference) {
        reference.providerData().ifPresent(data -> checkedProviderData(reference.providerId(),data));
        checkedLocation(reference.providerId(),reference.taskListId(),reference.sectionId());
        return reference;
    }
    private void checkedLocation(String providerId,Optional<UUID> listId,Optional<UUID> sectionId) {
        if(sectionId.isPresent() && listId.isEmpty()) throw ApiFailure.validation();
        listId.ifPresent(id -> {
            var list=required("TASK_LIST",id);
            var connection=required("TASK_CONNECTION",uuid(list.get("connectionId")));
            if(!connection.get("providerId").asText().equals(providerId)) throw ApiFailure.validation();
        });
        sectionId.ifPresent(id -> {
            var section=required("TASK_SECTION",id);
            if(!section.path("taskListId").asText().equals(listId.orElseThrow().toString())) throw ApiFailure.validation();
        });
    }
    private static ExternalTaskProviderData checkedProviderData(String providerId,ExternalTaskProviderData data) {
        if(!data.namespace().equals(providerId) && !data.namespace().startsWith(providerId+".")) throw ApiFailure.validation();
        if(!parse(data.json()).isObject()) throw ApiFailure.validation();
        return data;
    }
    private Set<ExternalTaskReference> checkedReferences(JsonNode values) {
        var result=references(values);result.forEach(this::checkedReference);return result;
    }
    private static Optional<ProjectId> project(JsonNode input) { return optionalText(input.get("projectId")).map(UUID::fromString).map(ProjectId::new); }
    private static Optional<TaskId> parent(JsonNode input) { return optionalText(input.get("parentTaskId")).map(UUID::fromString).map(TaskId::new); }
    private static TaskConnection connection(JsonNode input,UUID id,long version) {
        return new TaskConnection(id,input.get("providerId").asText(),input.get("remoteAccountId").asText(),input.get("name").asText(),
                input.get("readable").asBoolean(),input.get("writable").asBoolean(),input.get("enabled").asBoolean(),capabilities(input.get("capabilities")),version);
    }
    private static TaskList taskList(JsonNode input,UUID id,long version) {
        return new TaskList(id,uuid(input.get("connectionId")),input.get("remoteListId").asText(),input.get("name").asText(),
                TaskListKind.valueOf(input.get("kind").asText()),input.get("readable").asBoolean(),input.get("writable").asBoolean(),
                input.get("shared").asBoolean(),input.get("owner").asBoolean(),input.get("present").asBoolean(),input.get("position").asInt(),sharing(input.get("sharing")),version);
    }
    private static TaskListSection taskListSection(JsonNode input,UUID id,long version) {
        return new TaskListSection(id,uuid(input.get("taskListId")),input.get("remoteSectionId").asText(),input.get("name").asText(),
                TaskListSectionKind.valueOf(input.get("kind").asText()),input.get("position").asInt(),input.get("present").asBoolean(),input.get("writable").asBoolean(),version);
    }
    private static TaskSyncCursor taskSyncCursor(JsonNode input,UUID id,long version) {
        return new TaskSyncCursor(id,uuid(input.get("connectionId")),optionalText(input.get("listId")).map(UUID::fromString),
                TaskSyncMode.valueOf(input.get("mode").asText()),optionalText(input.get("cursor")),
                optionalText(input.get("lastObservedAt")).map(Instant::parse),optionalText(input.get("lastCompleteAt")).map(Instant::parse),version);
    }
    private void validateCursorParent(TaskSyncCursor cursor) {
        required("TASK_CONNECTION",cursor.connectionId());
        cursor.listId().ifPresent(id -> {
            var list=required("TASK_LIST",id);
            if(!list.path("connectionId").asText().equals(cursor.connectionId().toString())) throw ApiFailure.validation();
        });
    }
    private static TaskPlanning planning(JsonNode input) {
        try {return new TaskPlanning(optionalText(input.get("status")).map(TaskStatus::valueOf).orElse(TaskStatus.NOT_STARTED),
                optionalText(input.get("scheduledDate")).map(LocalDate::parse),optionalText(input.get("completedAt")).map(Instant::parse));}
        catch(IllegalArgumentException error) {throw ApiFailure.validation();}
    }
    @GET @Path("/openapi.json") public JsonNode openApi() { return inputs.contract(); }
    @GET @Path("/{collection}/{id}") public Response get(@PathParam("collection") String collection,@PathParam("id") String id) {
        String type=ContractInputs.type(collection);UUID key=ContractInputs.pathId(id);
        ContractInputs.queries(uri.getQueryParameters());
        Supplier<ApiReplies> work=()->ApiReplies.resource(200,required(type,key),null);
        return type.equals("ACTIVITY")?readActivities(work):read(work);
    }
    @POST @Path("/{collection}") public Response create(@PathParam("collection") String collection,JsonNode body) {
        String type=ContractInputs.type(collection);JsonNode input=inputs.validate(ContractInputs.input(type,true),body);
        ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {
            if(type.equals("CLIENT")) {var node=store.createClient(input);return ApiReplies.resource(201,node,"/api/v1/clients/"+node.get("id").asText());}
            if(type.equals("TASK_CONNECTION")) {
                var candidate=connection(input,UUID.randomUUID(),0);
                for(var existing:store.list(type)) if(existing.get("providerId").asText().equals(candidate.providerId()) && existing.get("remoteAccountId").asText().equals(candidate.remoteAccountId())) {
                    var old=(TaskConnection)decode(type,existing);
                    if(old.name().equals(candidate.name()) && old.readable()==candidate.readable() && old.writable()==candidate.writable() && old.enabled()==candidate.enabled() && old.capabilities().equals(candidate.capabilities()))
                        return ApiReplies.resource(200,existing,null);
                    throw ApiFailure.conflict();
                }
                store.save(type,candidate);store.change(type,"CREATED",candidate.id().toString());
                return ApiReplies.resource(201,resourceSnapshot(candidate),"/api/v1/task-connections/"+candidate.id());
            }
            if(type.equals("TASK_LIST")) {
                var candidate=taskList(input,UUID.randomUUID(),0);
                required("TASK_CONNECTION",candidate.connectionId());
                for(var existing:store.list(type)) if(existing.get("connectionId").asText().equals(candidate.connectionId().toString()) && existing.get("remoteListId").asText().equals(candidate.remoteListId())) {
                    var old=(TaskList)decode(type,existing);
                    if(old.name().equals(candidate.name()) && old.kind()==candidate.kind() && old.readable()==candidate.readable() && old.writable()==candidate.writable()
                            && old.shared()==candidate.shared() && old.owner()==candidate.owner() && old.present()==candidate.present() && old.position()==candidate.position()
                            && old.sharing().equals(candidate.sharing()))
                        return ApiReplies.resource(200,existing,null);
                    throw ApiFailure.conflict();
                }
                store.save(type,candidate);store.change(type,"CREATED",candidate.id().toString());
                return ApiReplies.resource(201,resourceSnapshot(candidate),"/api/v1/task-lists/"+candidate.id());
            }
            if(type.equals("TASK_SECTION")) {
                var candidate=taskListSection(input,UUID.randomUUID(),0);required("TASK_LIST",candidate.taskListId());
                for(var existing:store.list(type)) if(existing.path("taskListId").asText().equals(candidate.taskListId().toString())
                        && existing.path("remoteSectionId").asText().equals(candidate.remoteSectionId())) {
                    var old=(TaskListSection)decode(type,existing);
                    if(old.name().equals(candidate.name()) && old.kind()==candidate.kind() && old.position()==candidate.position()
                            && old.present()==candidate.present() && old.writable()==candidate.writable()) return ApiReplies.resource(200,existing,null);
                    throw ApiFailure.conflict();
                }
                store.save(type,candidate);store.change(type,"CREATED",candidate.id().toString());
                return ApiReplies.resource(201,resourceSnapshot(candidate),"/api/v1/task-list-sections/"+candidate.id());
            }
            if(type.equals("TASK_SYNC_CURSOR")) {
                var candidate=taskSyncCursor(input,UUID.randomUUID(),0);validateCursorParent(candidate);
                for(var existing:store.list(type)) if(existing.path("connectionId").asText().equals(candidate.connectionId().toString())
                        && optionalText(existing.get("listId")).map(UUID::fromString).equals(candidate.listId())) {
                    var old=(TaskSyncCursor)decode(type,existing);
                    if(old.mode()==candidate.mode() && old.cursor().equals(candidate.cursor())
                            && old.lastObservedAt().equals(candidate.lastObservedAt()) && old.lastCompleteAt().equals(candidate.lastCompleteAt()))
                        return ApiReplies.resource(200,existing,null);
                    throw ApiFailure.conflict();
                }
                store.save(type,candidate);store.change(type,"CREATED",candidate.id().toString());
                return ApiReplies.resource(201,resourceSnapshot(candidate),"/api/v1/task-sync-cursors/"+candidate.id());
            }
            var service=store.service();Object value=switch(type) {
                case "PROJECT" -> service.createProject(new CreateProject(input.get("name").asText()));
                case "TASK" -> service.createTask(new CreateTask(project(input),parent(input),input.get("summary").asText(),optionalText(input.get("url")),checkedReferences(input.get("externalReferences")),planning(input),checklist(input.get("checklistItems")),timing(input),importance(input),body(input),input.path("siblingOrder").asInt(0),aliases(input.get("externalAliases")),recurrence(input.get("recurrence")),reminders(input.get("reminders")),metadata(input.get("metadata")),optionalText(input.get("syncListId")).map(UUID::fromString)));
                case "LABEL" -> service.createLabel(new CreateLabel(input.get("name").asText(),optionalText(input.get("color"))));
                case "ACTIVITY" -> service.createActivity(new CreateActivity(optionalText(input.get("taskId")).map(UUID::fromString).map(TaskId::new).orElse(null),new OwnerId(store.owner()),Instant.parse(input.get("start").asText()),optionalText(input.get("end")).map(Instant::parse),input.get("summary").asText(),labels(input.get("labelIds")),optionalText(input.get("workSessionId")).map(UUID::fromString).map(WorkSessionId::new),project(input)));
                case "WORK_SESSION" -> store.workSessionService().createWorkSession(new CreateWorkSession(new OwnerId(store.owner()),Instant.parse(input.get("start").asText()),optionalText(input.get("end")).map(Instant::parse),WorkSessionDescriptions.summary(input)));
                default -> throw ApiFailure.notFound();
            };
            JsonNode snapshot=stored(type,value,input);return ApiReplies.resource(201,snapshot,"/api/v1/"+collection+"/"+snapshot.get("id").asText());
        });
    }
    @PUT @Path("/task-connections/{id}/capabilities") public Response updateTaskConnectionCapabilities(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("TaskCapabilities",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {var before=required("TASK_CONNECTION",key);ApiReplies.match(before,match);
            var current=(TaskConnection)decode("TASK_CONNECTION",before);
            var updated=current.withCapabilities(capabilities(input));store.save("TASK_CONNECTION",updated);store.change("TASK_CONNECTION","UPDATED",key.toString());
            return ApiReplies.resource(200,resourceSnapshot(updated),null);
        });
    }
    @PUT @Path("/task-lists/{id}/sharing") public Response updateTaskListSharing(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("TaskListSharing",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {var before=required("TASK_LIST",key);ApiReplies.match(before,match);
            var updated=((TaskList)decode("TASK_LIST",before)).withSharing(sharing(input));
            store.save("TASK_LIST",updated);store.change("TASK_LIST","UPDATED",key.toString());
            return ApiReplies.resource(200,resourceSnapshot(updated),null);
        });
    }
    @PUT @Path("/task-lists/{id}/provider-data") public Response updateTaskListProviderData(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        return updateListProviderData("TASK_LIST",id,match,body);
    }
    @PUT @Path("/task-list-sections/{id}/provider-data") public Response updateTaskListSectionProviderData(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        return updateListProviderData("TASK_SECTION",id,match,body);
    }
    private Response updateListProviderData(String type,String id,String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("TaskListProviderDataInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {
            var before=required(type,key);ApiReplies.match(before,match);
            var list=type.equals("TASK_LIST")?before:required("TASK_LIST",uuid(before.get("taskListId")));
            var connection=required("TASK_CONNECTION",uuid(list.get("connectionId")));
            var data=optionalProviderData(input.get("providerData"))
                    .map(value -> checkedProviderData(connection.path("providerId").asText(),value));
            Object updated=type.equals("TASK_LIST")?((TaskList)decode(type,before)).withProviderData(data)
                    :((TaskListSection)decode(type,before)).withProviderData(data);
            store.save(type,updated);store.change(type,"UPDATED",key.toString());
            return ApiReplies.resource(200,resourceSnapshot(updated),null);
        });
    }
    @PUT @Path("/tasks/{id}/planning") public Response planTask(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("TaskPlanningInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {long version=ApiReplies.match(required("TASK",key),match);
            return ApiReplies.resource(200,resourceSnapshot(store.service().updateTaskPlanning(new UpdateTaskPlanning(new TaskId(key),version,planning(input)))),null);
        });
    }
    @PUT @Path("/tasks/{id}/checklist") public Response updateTaskChecklist(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("TaskChecklistInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {long version=ApiReplies.match(required("TASK",key),match);
            return ApiReplies.resource(200,resourceSnapshot(store.service().updateTaskChecklist(new UpdateTaskChecklist(new TaskId(key),version,checklist(input.get("items"))))),null);
        });
    }
    @PUT @Path("/tasks/{id}/timing") public Response updateTaskTiming(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("TaskTimingInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {long version=ApiReplies.match(required("TASK",key),match);
            return ApiReplies.resource(200,resourceSnapshot(store.service().updateTaskTiming(new UpdateTaskTiming(new TaskId(key),version,timing(input)))),null);
        });
    }
    @PUT @Path("/tasks/{id}/importance") public Response updateTaskImportance(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("TaskImportanceInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {long version=ApiReplies.match(required("TASK",key),match);
            return ApiReplies.resource(200,resourceSnapshot(store.service().updateTaskImportance(new UpdateTaskImportance(new TaskId(key),version,importance(input)))),null);
        });
    }
    @PUT @Path("/tasks/{id}/body") public Response updateTaskBody(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("TaskBodyInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {long version=ApiReplies.match(required("TASK",key),match);
            var updated=store.service().updateTaskBody(new UpdateTaskBody(new TaskId(key),version,
                    new TaskBody(TaskBodyFormat.valueOf(input.get("format").asText()),input.get("content").asText())));
            return ApiReplies.resource(200,resourceSnapshot(updated),null);
        });
    }
    @PUT @Path("/tasks/{id}/recurrence") public Response updateTaskRecurrence(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("TaskRecurrence",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {long version=ApiReplies.match(required("TASK",key),match);
            return ApiReplies.resource(200,resourceSnapshot(store.service().updateTaskRecurrence(new UpdateTaskRecurrence(new TaskId(key),version,recurrence(input)))),null);
        });
    }
    @PUT @Path("/tasks/{id}/occurrences") public Response updateTaskOccurrences(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("TaskOccurrencesInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {long version=ApiReplies.match(required("TASK",key),match);
            return ApiReplies.resource(200,resourceSnapshot(store.service().updateTaskOccurrences(new UpdateTaskOccurrences(new TaskId(key),version,occurrences(input.get("occurrences"))))),null);
        });
    }
    @PUT @Path("/tasks/{id}/reminders") public Response updateTaskReminders(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("TaskRemindersInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {long version=ApiReplies.match(required("TASK",key),match);
            return ApiReplies.resource(200,resourceSnapshot(store.service().updateTaskReminders(new UpdateTaskReminders(new TaskId(key),version,reminders(input.get("reminders"))))),null);
        });
    }
    @PUT @Path("/tasks/{id}/metadata") public Response updateTaskMetadata(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("TaskMetadata",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {long version=ApiReplies.match(required("TASK",key),match);
            return ApiReplies.resource(200,resourceSnapshot(store.service().updateTaskMetadata(new UpdateTaskMetadata(new TaskId(key),version,metadata(input)))),null);
        });
    }
    @PUT @Path("/tasks/{id}/order") public Response updateTaskOrder(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("TaskOrderInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {long version=ApiReplies.match(required("TASK",key),match);
            return ApiReplies.resource(200,resourceSnapshot(store.service().updateTaskOrder(new UpdateTaskOrder(new TaskId(key),version,input.get("siblingOrder").asInt()))),null);
        });
    }
    @PUT @Path("/{collection}/{id}") public Response update(@PathParam("collection") String collection,@PathParam("id") String id,@HeaderParam("If-Match") String match,@HeaderParam("X-Timekeeper-Undo") String undo,JsonNode body) {
        String type=ContractInputs.type(collection);UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate(ContractInputs.input(type,false),body);
        boolean reversible=WorkSessionUndo.requested(undo,type);
        ContractInputs.queries(uri.getQueryParameters());return tx(() -> {
            var before=required(type,key);long version=ApiReplies.match(before,match);
            if(type.equals("CLIENT")) return ApiReplies.resource(200,store.updateClient(key,version,input),null);
            if(type.equals("TASK_CONNECTION")) {
                var old=(TaskConnection)decode(type,before);
                var updated=old.update(input.get("name").asText(),input.get("readable").asBoolean(),input.get("writable").asBoolean(),input.get("enabled").asBoolean());
                store.save(type,updated);store.change(type,"UPDATED",key.toString());return ApiReplies.resource(200,resourceSnapshot(updated),null);
            }
            if(type.equals("TASK_LIST")) {
                var old=(TaskList)decode(type,before);
                var updated=old.update(input.get("name").asText(),TaskListKind.valueOf(input.get("kind").asText()),input.get("readable").asBoolean(),
                        input.get("writable").asBoolean(),input.get("shared").asBoolean(),input.get("owner").asBoolean(),
                        input.get("present").asBoolean(),input.get("position").asInt());
                store.save(type,updated);store.change(type,"UPDATED",key.toString());return ApiReplies.resource(200,resourceSnapshot(updated),null);
            }
            if(type.equals("TASK_SECTION")) {
                var old=(TaskListSection)decode(type,before);
                var updated=old.update(input.get("name").asText(),TaskListSectionKind.valueOf(input.get("kind").asText()),
                        input.get("position").asInt(),input.get("present").asBoolean(),input.get("writable").asBoolean());
                store.save(type,updated);store.change(type,"UPDATED",key.toString());return ApiReplies.resource(200,resourceSnapshot(updated),null);
            }
            if(type.equals("TASK_SYNC_CURSOR")) {
                var old=(TaskSyncCursor)decode(type,before);
                var updated=old.update(TaskSyncMode.valueOf(input.get("mode").asText()),optionalText(input.get("cursor")),
                        optionalText(input.get("lastObservedAt")).map(Instant::parse),optionalText(input.get("lastCompleteAt")).map(Instant::parse));
                store.save(type,updated);store.change(type,"UPDATED",key.toString());return ApiReplies.resource(200,resourceSnapshot(updated),null);
            }
            var service=store.service();Object value=switch(type) {
                case "PROJECT" -> service.updateProject(new UpdateProject(new ProjectId(key),version,input.get("name").asText()));
                case "TASK" -> service.updateTask(new UpdateTask(new TaskId(key),version,project(input),parent(input),input.get("summary").asText(),optionalText(input.get("url")),input.has("syncListId")?Optional.of(optionalText(input.get("syncListId")).map(UUID::fromString)):Optional.empty()));
                case "LABEL" -> service.updateLabel(new UpdateLabel(new LabelId(key),version,input.get("name").asText(),optionalText(input.get("color"))));
                case "ACTIVITY" -> service.updateActivity(new UpdateActivity(new ActivityId(key),version,Instant.parse(input.get("start").asText()),optionalText(input.get("end")).map(Instant::parse),input.get("summary").asText(),labels(input.get("labelIds"))));
                case "WORK_SESSION" -> store.workSessionService().updateWorkSession(new UpdateWorkSession(new WorkSessionId(key),version,Instant.parse(input.get("start").asText()),optionalText(input.get("end")).map(Instant::parse),WorkSessionDescriptions.summary(input)));
                default -> throw ApiFailure.notFound();
            };var after=stored(type,value,input);var reply=ApiReplies.resource(200,after,null);
            return reversible ? new WorkSessionUndo(store).offer(before,after,reply):reply;
        });
    }
    @DELETE @Path("/{collection}/{id}") public Response delete(@PathParam("collection") String collection,@PathParam("id") String id,@HeaderParam("If-Match") String match,@HeaderParam("X-Timekeeper-Undo") String undo) {
        String type=ContractInputs.type(collection);UUID key=ContractInputs.pathId(id);ContractInputs.queries(uri.getQueryParameters());
        boolean reversible=WorkSessionUndo.requested(undo,type);
        return tx(() -> {
            var before=required(type,key);long version=ApiReplies.match(before,match);var service=store.service();
            switch(type) {
                case "CLIENT" -> {store.delete(type,key);store.change(type,"DELETED",key.toString());}
                case "TASK_CONNECTION" -> {if(store.related("connection",type,key)) throw ApiFailure.conflict();store.delete(type,key);store.change(type,"DELETED",key.toString());}
                case "TASK_LIST" -> {if(store.related("list",type,key)) throw ApiFailure.conflict();store.delete(type,key);store.change(type,"DELETED",key.toString());}
                case "TASK_SECTION" -> {if(store.related("section",type,key)) throw ApiFailure.conflict();store.delete(type,key);store.change(type,"DELETED",key.toString());}
                case "TASK_SYNC_CURSOR" -> {store.delete(type,key);store.change(type,"DELETED",key.toString());}
                case "PROJECT" -> service.deleteProject(new DeleteProject(new ProjectId(key),version));
                case "TASK" -> service.deleteTask(new DeleteTask(new TaskId(key),version));
                case "LABEL" -> service.deleteLabel(new DeleteLabel(new LabelId(key),version));
                case "ACTIVITY" -> service.deleteActivity(new DeleteActivity(new ActivityId(key),version));
                case "WORK_SESSION" -> store.workSessionService().deleteWorkSession(new DeleteWorkSession(new WorkSessionId(key),version));
                default -> throw ApiFailure.notFound();
            }return reversible ? new WorkSessionUndo(store).offer(before,null,empty()):empty();
        });
    }
    private ObjectNode resourceSnapshot(Object value){return value instanceof Task task?store.taskSnapshot(task):snapshot(store.owner(),value);}
    private JsonNode stored(String type,Object value,JsonNode input) {
        if(type.equals("TASK")) {
            var task=(Task)value;
            if(input.has("priority")||input.has("flagged")||input.has("urgent")){
                var next=new TaskImportance(input.has("priority")?TaskPriority.valueOf(input.path("priority").asText()):task.importance().priority(),input.has("flagged")?input.path("flagged").asBoolean():task.importance().flagged(),input.has("urgent")?input.path("urgent").asBoolean():task.importance().urgent());
                if(!task.importance().equals(next))task=store.service().updateTaskImportance(new UpdateTaskImportance(task.id(),task.version(),next));
            }
            if(input.has("start")||input.has("due")) {
                var proposed=resourceSnapshot(task).deepCopy();if(input.has("start"))proposed.set("start",input.get("start"));if(input.has("due"))proposed.set("due",input.get("due"));var next=timing(proposed);
                if(!task.timing().equals(next))task=store.service().updateTaskTiming(new UpdateTaskTiming(task.id(),task.version(),next));
            }
            if(input.has("body")&&!task.body().equals(body(input)))task=store.service().updateTaskBody(new UpdateTaskBody(task.id(),task.version(),body(input)));
            if(input.has("status")||input.has("scheduledDate")||input.has("completedAt")){
                var proposed=resourceSnapshot(task).deepCopy();for(String field:List.of("status","scheduledDate","completedAt"))if(input.has(field))proposed.set(field,input.get(field));
                if(!proposed.path("status").asText().equals("COMPLETED"))proposed.putNull("completedAt");var next=planning(proposed);
                if(!task.planning().equals(next))task=store.service().updateTaskPlanning(new UpdateTaskPlanning(task.id(),task.version(),next));
            }
            if(input.has("siblingOrder")&&task.siblingOrder()!=input.path("siblingOrder").asInt())task=store.service().updateTaskOrder(new UpdateTaskOrder(task.id(),task.version(),input.path("siblingOrder").asInt()));
            if(input.has("metadata")){
                var proposed=metadata(input.get("metadata"));if(!task.metadata().equals(proposed))task=store.service().updateTaskMetadata(new UpdateTaskMetadata(task.id(),task.version(),proposed));
            }
            return store.clientDetails(type,task.id().value(),input);
        }
        var node=resourceSnapshot(value);
        return Set.of("PROJECT","WORK_SESSION").contains(type) ? store.clientDetails(type,uuid(node.get("id")),input) : node;
    }
    @GET @Path("/tasks/{id}/note") public Response taskNote(@PathParam("id") String id) {
        UUID key=ContractInputs.pathId(id);ContractInputs.queries(uri.getQueryParameters());
        var tasks=new NoteTasks(store);
        return store.authenticatedReadSnapshot(identity,tasks::originsReady,()->{
            required("TASK",key);return ApiReplies.resource(200,tasks.origin(key),null).response();
        });
    }
    private JsonNode sessionSnapshot(WorkSession value) {return required("WORK_SESSION",value.id().value());}
    @GET @Path("/tasks/by-external-reference") public Response external() {
        ContractInputs.queries(uri.getQueryParameters(),"providerId","repositoryId","externalId");var query=uri.getQueryParameters();
        var ref=referenceQuery(query);return read(() -> ApiReplies.resource(200,resourceSnapshot(store.service().findTask(ref).orElseThrow(ApiFailure::notFound)),null));
    }
    @GET @Path("/task-tombstones/by-external-reference") public Response deletedExternal() {
        ContractInputs.queries(uri.getQueryParameters(),"providerId","repositoryId","externalId");
        var key=referenceQuery(uri.getQueryParameters());
        return read(() -> {
            JsonNode newest=null;
            for(var tombstone:store.list("TASK_TOMBSTONE")) for(var ref:tombstone.path("externalReferences"))
                if(ref.path("providerId").asText().equals(key.providerId()) && ref.path("repositoryId").asText().equals(key.repositoryId())
                        && ref.path("externalId").asText().equals(key.externalId()))
                    if(newest==null || Instant.parse(tombstone.path("deletedAt").asText()).isAfter(Instant.parse(newest.path("deletedAt").asText()))
                            || tombstone.path("deletedAt").asText().equals(newest.path("deletedAt").asText())
                            && tombstone.path("id").asText().compareTo(newest.path("id").asText())>0) newest=tombstone;
            if(newest==null) throw ApiFailure.notFound();
            return ApiReplies.resource(200,newest,null);
        });
    }
    private ExternalTaskReferenceKey referenceQuery(MultivaluedMap<String,String> query) {
        var value=object();for(String key:List.of("providerId","repositoryId","externalId")) { if(query.getFirst(key)==null) throw ApiFailure.badRequest();value.put(key,query.getFirst(key)); }
        value.putNull("externalUrl");inputs.validate("ExternalReference",value);return reference(value).key();
    }
    @PUT @Path("/tasks/{id}/external-references") public Response link(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("ExternalReference",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> { long version=ApiReplies.match(required("TASK",key),match);return ApiReplies.resource(200,resourceSnapshot(store.service().linkExternalReference(new LinkExternalReference(new TaskId(key),version,checkedReference(reference(input))))),null); });
    }
    @PUT @Path("/tasks/{id}/external-references/location") public Response updateExternalTaskLocation(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("ExternalTaskLocationInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {
            long version=ApiReplies.match(required("TASK",key),match);
            var reference=alias(input);
            var listId=optionalText(input.get("taskListId")).map(UUID::fromString);
            var sectionId=optionalText(input.get("sectionId")).map(UUID::fromString);
            checkedLocation(reference.providerId(),listId,sectionId);
            var updated=store.service().updateExternalTaskLocation(new UpdateExternalTaskLocation(new TaskId(key),version,reference,listId,sectionId));
            return ApiReplies.resource(200,resourceSnapshot(updated),null);
        });
    }
    @PUT @Path("/tasks/{id}/external-references/assignment") public Response updateExternalTaskAssignment(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("ExternalTaskAssignmentInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {
            long version=ApiReplies.match(required("TASK",key),match);
            var reference=alias(input);
            var assignment=Optional.ofNullable(input.get("assignment")).filter(value -> !value.isNull()).map(JsonValues::assignment);
            var updated=store.service().updateExternalTaskAssignment(new UpdateExternalTaskAssignment(new TaskId(key),version,reference,assignment));
            return ApiReplies.resource(200,resourceSnapshot(updated),null);
        });
    }
    @PUT @Path("/tasks/{id}/external-references/replace") public Response replaceExternalReference(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("ExternalReferenceReplacementInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {long version=ApiReplies.match(required("TASK",key),match);
            var current=checkedReference(reference(input.get("current")));
            var updated=store.service().replaceExternalReference(new ReplaceExternalReference(new TaskId(key),version,alias(input.get("previous")),current));
            return ApiReplies.resource(200,resourceSnapshot(updated),null);
        });
    }
    @PUT @Path("/tasks/{id}/external-references/source") public Response updateExternalTaskSource(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("ExternalTaskSourceInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {long version=ApiReplies.match(required("TASK",key),match);
            var reference=new ExternalTaskReferenceKey(input.get("providerId").asText(),input.get("repositoryId").asText(),input.get("externalId").asText());
            var updated=store.service().updateExternalTaskSource(new UpdateExternalTaskSource(new TaskId(key),version,reference,source(input.get("source"))));
            return ApiReplies.resource(200,resourceSnapshot(updated),null);
        });
    }
    @PUT @Path("/tasks/{id}/external-references/sync-state") public Response updateExternalTaskSyncState(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("ExternalTaskSyncStateInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {long version=ApiReplies.match(required("TASK",key),match);
            var reference=new ExternalTaskReferenceKey(input.get("providerId").asText(),input.get("repositoryId").asText(),input.get("externalId").asText());
            var baseline=Optional.ofNullable(input.get("baseline")).filter(value -> !value.isNull()).map(JsonValues::baseline);
            var updated=store.service().updateExternalTaskSyncState(new UpdateExternalTaskSyncState(new TaskId(key),version,reference,source(input.get("source")),baseline));
            return ApiReplies.resource(200,resourceSnapshot(updated),null);
        });
    }
    @PUT @Path("/tasks/{id}/external-references/provider-data") public Response updateExternalTaskProviderData(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID key=ContractInputs.pathId(id);JsonNode input=inputs.validate("ExternalTaskProviderDataInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {long version=ApiReplies.match(required("TASK",key),match);
            var reference=new ExternalTaskReferenceKey(input.get("providerId").asText(),input.get("repositoryId").asText(),input.get("externalId").asText());
            var data=Optional.ofNullable(input.get("providerData")).filter(value -> !value.isNull()).map(JsonValues::providerData)
                    .map(value -> checkedProviderData(reference.providerId(),value));
            var updated=store.service().updateExternalTaskProviderData(new UpdateExternalTaskProviderData(new TaskId(key),version,reference,data));
            return ApiReplies.resource(200,resourceSnapshot(updated),null);
        });
    }
    @DELETE @Path("/tasks/{id}/external-references") public Response unlink(@PathParam("id") String id,@HeaderParam("If-Match") String match) {
        UUID key=ContractInputs.pathId(id);ContractInputs.queries(uri.getQueryParameters(),"providerId","repositoryId","externalId");var reference=referenceQuery(uri.getQueryParameters());
        return tx(() -> { long version=ApiReplies.match(required("TASK",key),match);return ApiReplies.resource(200,resourceSnapshot(store.service().unlinkExternalReference(new UnlinkExternalReference(new TaskId(key),version,reference))),null); });
    }
    @GET @Path("/activities/active") public Response active() {
        ContractInputs.queries(uri.getQueryParameters());return readActivities(() -> store.active().map(value -> ApiReplies.resource(200,value,null)).orElseGet(TimekeeperResource::empty));
    }
    @POST @Path("/activities/start") public Response start(@HeaderParam("Idempotency-Key") String key,JsonNode body) {
        JsonNode input=inputs.validate("StartActivityInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> receipts.execute(key,"POST","/activities/start",null,input,() -> {
            var active=store.active();var expectedId=input.get("expectedActiveId");var expectedVersion=input.get("expectedActiveVersion");
            if(expectedId.isNull()!=expectedVersion.isNull()) throw ApiFailure.validation();
            if((active.isEmpty() && !expectedId.isNull()) || (active.isPresent() && (expectedId.isNull() || !active.get().get("id").asText().equals(uuid(expectedId).toString()) || active.get().get("version").asLong()!=expectedVersion.asLong())))
                throw new ApiFailure(409,"ACTIVE_STATE_CHANGED");
            UUID task=optionalText(input.get("taskId")).map(UUID::fromString).orElse(null);if(task!=null) required("TASK",task);for(LabelId label:labels(input.get("labelIds"))) required("LABEL",label.value());
            if(task!=null && active.isPresent() && active.get().get("taskId").asText().equals(task.toString())) return ApiReplies.resource(200,active.get(),null);
            var service=store.service();if(active.isPresent()) service.stopActivity(new StopActivity(new ActivityId(uuid(active.get().get("id"))),active.get().get("version").asLong()));
            var created=service.startActivity(new StartActivity(task==null ? null : new TaskId(task),new OwnerId(store.owner()),input.get("summary").asText(),labels(input.get("labelIds")),optionalText(input.get("workSessionId")).map(UUID::fromString).map(WorkSessionId::new),project(input)));
            return ApiReplies.resource(201,resourceSnapshot(created),"/api/v1/activities/"+created.id().value());
        }));
    }
    @POST @Path("/activities/{id}/stop") public Response stop(@PathParam("id") String id,@HeaderParam("If-Match") String match,@HeaderParam("Idempotency-Key") String key) {
        UUID activity=ContractInputs.pathId(id);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> receipts.execute(key,"POST","/activities/"+activity+"/stop",match,null,() -> {
            JsonNode current=required("ACTIVITY",activity);long version=ApiReplies.match(current,match);
            if(!current.get("end").isNull()) return ApiReplies.resource(200,current,null);
            return ApiReplies.resource(200,resourceSnapshot(store.service().stopActivity(new StopActivity(new ActivityId(activity),version))),null);
        }));
    }
    @GET @Path("/work-sessions/active") public Response activeWorkSession() {
        ContractInputs.queries(uri.getQueryParameters());return read(() -> store.workSessionService().activeWorkSession(new OwnerId(store.owner()))
                .map(value -> ApiReplies.resource(200,sessionSnapshot(value),null)).orElseGet(TimekeeperResource::empty));
    }
    @POST @Path("/work-sessions/start") public Response startWorkSession(@HeaderParam("Idempotency-Key") String key,JsonNode body) {
        var input=inputs.validate("StartWorkSessionInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> receipts.execute(key,"POST","/work-sessions/start",null,input,() -> {
            var value=store.workSessionService().startWorkSession(new StartWorkSession(new OwnerId(store.owner()),WorkSessionDescriptions.summary(input)));
            return ApiReplies.resource(201,store.clientDetails("WORK_SESSION",value.id().value(),input),"/api/v1/work-sessions/"+value.id().value());
        }));
    }
    @POST @Path("/work-sessions/{id}/stop") public Response stopWorkSession(@PathParam("id") String id,@HeaderParam("If-Match") String match,@HeaderParam("Idempotency-Key") String key) {
        UUID session=ContractInputs.pathId(id);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> receipts.execute(key,"POST","/work-sessions/"+session+"/stop",match,null,() -> {
            var current=required("WORK_SESSION",session);long version=ApiReplies.match(current,match);
            return ApiReplies.resource(200,sessionSnapshot(store.workSessionService().stopWorkSession(new StopWorkSession(new WorkSessionId(session),version))),null);
        }));
    }
    @PUT @Path("/activities/{id}/work-session") public Response associateWorkSession(@PathParam("id") String id,@HeaderParam("If-Match") String match,JsonNode body) {
        UUID activity=ContractInputs.pathId(id);var input=inputs.validate("WorkSessionAssociationInput",body);ContractInputs.queries(uri.getQueryParameters());
        return tx(() -> {
            long version=ApiReplies.match(required("ACTIVITY",activity),match);
            var result=store.workSessionService().associateWorkSession(new AssociateWorkSession(new ActivityId(activity),version,
                    optionalText(input.get("workSessionId")).map(UUID::fromString).map(WorkSessionId::new)));
            var value=resourceSnapshot(result.activity());var response=object();response.set("activity",value);response.put("outsideSession",result.outsideSession());
            return new ApiReplies(200,response,etag(value),null);
        });
    }
    @GET @Path("/work-sessions/{id}/report") public Response workSessionReport(@PathParam("id") String id) {
        var session=new WorkSessionId(ContractInputs.pathId(id));ContractInputs.queries(uri.getQueryParameters());
        return readActivities(() -> {
            var report=store.workSessionService().workSessionReport(session);var response=object();response.set("session",sessionSnapshot(report.session()));
            var activities=response.putArray("activities");report.activities().forEach(value -> activities.add(resourceSnapshot(value)));
            var time=response.putObject("time");time.put("duration",report.time().duration().toString());time.put("trackedActivityTime",report.time().trackedActivityTime().toString());
            time.put("allocatedTime",report.time().allocatedTime().toString());time.put("unallocatedTime",report.time().unallocatedTime().toString());
            var outside=time.putArray("outsideSession");report.time().outsideSession().stream().map(ActivityId::value).sorted().forEach(value -> outside.add(value.toString()));
            response.put("generatedAt",store.now().toString());response.put("revision",store.revision());return json(response);
        });
    }
    @GET @Path("/focus-areas") public Response focusAreas() {
        ContractInputs.queries(uri.getQueryParameters());return read(()->ApiReplies.resource(200,new FocusAreas(store).get(),null));
    }
    @PUT @Path("/focus-areas") public Response focusAreas(@HeaderParam("If-Match") String match,JsonNode body) {
        ContractInputs.queries(uri.getQueryParameters());var input=inputs.validate("FocusAreasInput",body);
        return tx(()->ApiReplies.resource(200,new FocusAreas(store).save(match,input),null));
    }
    @GET @Path("/me") public Response profile() { ContractInputs.queries(uri.getQueryParameters());return read(() -> ApiReplies.resource(200,store.profile(),null)); }
    @PUT @Path("/me") public Response profile(@HeaderParam("If-Match") String match,JsonNode body) {
        var input=inputs.validate("ProfileInput",body);String zone=ContractInputs.zone(input.get("zoneId").asText()).getId();ContractInputs.queries(uri.getQueryParameters());
        String locale=input.hasNonNull("locale") ? input.get("locale").asText() : null;
        return tx(() -> { ApiReplies.match(store.profile(),match);return ApiReplies.resource(200,store.updateProfile(zone,input.has("locale"),locale,input.has("holidayCountry"),input.hasNonNull("holidayCountry") ? input.get("holidayCountry").asText() : null,input.has("typographyCss"),input.hasNonNull("typographyCss") ? input.get("typographyCss").asText() : null,input.has("textSnippets"),input.get("textSnippets"),input.has("weatherLocation"),input.get("weatherLocation")),null); });
    }
    @GET @Path("/{collection}") public Response list(@PathParam("collection") String collection) {
        String type=ContractInputs.type(collection);var query=uri.getQueryParameters();
        if(type.equals("ACTIVITY")) ContractInputs.queries(query,"from","to","taskId","projectId","labelId","limit","cursor");
        else if(type.equals("TASK")) ContractInputs.queries(query,"q","projectId","parentTaskId","unassigned","includeNoteSources","compact","ids","plannedFrom","plannedTo","includeOverdue","limit","cursor");
        else if(type.equals("WORK_SESSION")) ContractInputs.queries(query,"q","clientId","projectId","labelId","from","to","latestPerClient","limit","cursor");
        else if(type.equals("PROJECT")) ContractInputs.queries(query,"q","clientId","limit","cursor");
        else if(type.equals("TASK_LIST")) ContractInputs.queries(query,"q","connectionId","limit","cursor");
        else if(type.equals("TASK_SECTION")) ContractInputs.queries(query,"q","listId","limit","cursor");
        else if(type.equals("TASK_SYNC_CURSOR")) ContractInputs.queries(query,"connectionId","listId","limit","cursor");
        else if(type.equals("TASK_TOMBSTONE")) ContractInputs.queries(query,"limit","cursor");
        else ContractInputs.queries(query,"q","limit","cursor");
        int limit=ContractInputs.number(query.getFirst("limit"),100,1,500);String q=Optional.ofNullable(query.getFirst("q")).orElse("").trim().toLowerCase(Locale.ROOT);if(q.codePointCount(0,q.length())>200) throw ApiFailure.validation();
        Supplier<ApiReplies> work=() -> {
            boolean noteSources=type.equals("TASK")&&query.containsKey("includeNoteSources");
            if(noteSources&&!Set.of("true","false").contains(query.getFirst("includeNoteSources")))throw ApiFailure.badRequest();
            String overdue=query.getFirst("includeOverdue");
            if(overdue!=null&&(!Set.of("true","false").contains(overdue)||!query.containsKey("plannedFrom")))throw ApiFailure.badRequest();
            String compact=query.getFirst("compact");
            if(compact!=null&&!Set.of("true","false").contains(compact))throw ApiFailure.badRequest();
            validateFilters(query,type.equals("ACTIVITY"));
            ObjectNode filters=object();query.forEach((name,entries) -> {
                if(Set.of("limit","cursor").contains(name) || (name.equals("q") && q.isEmpty()) || (name.equals("unassigned") && entries.getFirst().equals("false"))) return;
                String value=entries.getFirst();
                if(name.endsWith("Id")) value=ContractInputs.pathId(value).toString();
                if(name.equals("ids"))value=hash(String.join(",",taskIds(value).stream().map(UUID::toString).toList()));
                if(name.equals("from") || name.equals("to")) value=ContractInputs.instant(value).toString();
                filters.put(name,name.equals("q") ? q : value);
            });
            if(type.equals("ACTIVITY")) {
                var values=activities(query).stream().map(value -> (JsonNode)resourceSnapshot(value)).toList();
                return json(pages.page(type,values,canonical(filters),limit,query.getFirst("cursor")));
            }
            var result=pages.page(type,canonical(filters),limit,query.getFirst("cursor"),(after,count)->collectionPage(type,query,q,after,count));
            if(noteSources&&query.getFirst("includeNoteSources").equals("true")) {
                var items=(com.fasterxml.jackson.databind.node.ArrayNode)result.get("items");
                var ids=new ArrayList<UUID>();items.forEach(item->ids.add(uuid(item.get("id"))));
                var origins=new NoteTasks(store).origins(ids,"true".equals(compact));
                for(int index=0;index<items.size();index++) {
                    var item=items.get(index);var source=origins.get(item.path("id").asText());
                    if(source!=null)items.set(index,((ObjectNode)item).deepCopy().set("sourceNote",source));
                }
            }
            if("true".equals(compact)) {
                var items=(com.fasterxml.jackson.databind.node.ArrayNode)result.get("items");
                for(int index=0;index<items.size();index++)items.set(index,compactTask(items.get(index)));
            }
            return json(result);
        };
        if(type.equals("ACTIVITY"))return readActivities(work);
        if(type.equals("TASK")&&"true".equals(query.getFirst("includeNoteSources")))
            return store.authenticatedReadSnapshot(identity,()->new NoteTasks(store).originsReady(),()->work.get().response());
        return read(work);
    }
    /** The task browser needs assignments, planning and presentation, but loads documents on demand. */
    private ObjectNode compactTask(JsonNode task){
        var summary=object();
        for(String field:List.of("id","ownerId","version","summary","status","projectId","parentTaskId","clientId",
                "url","scheduledDate","start","due","urgent","sourceNote")) {
            var value=task.get(field);
            if(value!=null&&!value.isNull()&&(!field.equals("urgent")||value.asBoolean()))summary.set(field,value);
        }
        var references=task.path("externalReferences");
        if(!references.isEmpty())summary.set("externalReferences",references);
        if(task.path("recurrence").hasNonNull("series"))summary.set("recurrence",task.get("recurrence"));
        return summary;
    }
    private List<JsonNode> collectionPage(String type,MultivaluedMap<String,String> query,String q,UUID after,int count) {
        var conditions=new ArrayList<String>();var arguments=new ArrayList<Object>();
        for(String name:List.of("clientId","projectId","parentTaskId","connectionId","listId"))if(query.containsKey(name)){
            String field=type.equals("TASK_SECTION")&&name.equals("listId")?"taskListId":name;
            conditions.add(store.resourceField(field)+"=?");arguments.add(ContractInputs.pathId(query.getFirst(name)).toString());
        }
        boolean includeOverdue="true".equals(query.getFirst("includeOverdue"));
        if(type.equals("TASK")){
            conditions.add("COALESCE("+store.resourceField("deleted")+",'false')<>'true'");
            if("true".equals(query.getFirst("unassigned")))conditions.add(store.resourceField("projectId")+" IS NULL");
            if(query.containsKey("ids")){
                var ids=taskIds(query.getFirst("ids"));
                conditions.add("id IN ("+String.join(",",Collections.nCopies(ids.size(),"?"))+")");
                arguments.addAll(ids);
            }
            if(query.containsKey("plannedFrom")||query.containsKey("plannedTo")){
                LocalDate from=plannedDate(query.getFirst("plannedFrom")),to=plannedDate(query.getFirst("plannedTo"));
                if(!to.isAfter(from))throw ApiFailure.validation();
                String scheduled=store.resourceField("scheduledDate"),due=store.resourceField("due","date");
                String earlier=includeOverdue?" OR ("+due+"<? AND "+store.resourceField("status")+"<>'COMPLETED')":"";
                conditions.add("(("+scheduled+">=? AND "+scheduled+"<?) OR ("+due+">=? AND "+due+"<?)"+earlier+")");
                arguments.addAll(List.of(from.toString(),to.toString(),from.toString(),to.toString()));
                if(includeOverdue)arguments.add(from.toString());
            }
        }
        boolean latest=false;
        if(type.equals("WORK_SESSION")){
            if(query.containsKey("from")||query.containsKey("to")){
                Instant from=ContractInputs.instant(query.getFirst("from")),to=ContractInputs.instant(query.getFirst("to"));
                if(!to.isAfter(from))throw ApiFailure.validation();
                conditions.add(store.overlappingResources(true));arguments.addAll(store.overlapArguments(from,to));
            }
            if(query.containsKey("latestPerClient")){
                String flag=query.getFirst("latestPerClient");if(!Set.of("true","false").contains(flag))throw ApiFailure.badRequest();latest=flag.equals("true");
                if(latest&&(!q.isEmpty()||query.containsKey("labelId")))throw ApiFailure.badRequest();
            }
        }
        if(query.containsKey("labelId")){
            conditions.add("EXISTS (SELECT 1 FROM tk_relation link WHERE link.owner_id=tk_resource.owner_id AND link.from_type=tk_resource.entity_type AND link.from_id=tk_resource.id AND link.kind='label' AND link.to_type='LABEL' AND link.to_id=?)");
            arguments.add(ContractInputs.pathId(query.getFirst("labelId")));
        }
        String condition=String.join(" AND ",conditions);
        if(q.isEmpty()||type.equals("TASK_TOMBSTONE")){
            if(type.equals("TASK")&&"true".equals(query.getFirst("compact"))&&Set.of("compact","includeNoteSources","limit","cursor","q").containsAll(query.keySet())){
                // Decode each bounded page once instead of extracting deleted from every JSON payload in SQL.
                var rows=store.collectionRows(type,after,count,"",List.of(),false);
                var matches=new ArrayList<JsonNode>();
                for(var row:rows)if(!row.path("deleted").asBoolean())matches.add(row);
                if(rows.size()==count&&matches.size()<count){
                    matches.addAll(store.collectionRows(type,uuid(rows.getLast().get("id")),count-matches.size(),condition,arguments,false));
                }
                return matches;
            }
            if(type.equals("TASK")&&query.containsKey("plannedFrom")&&Set.of("plannedFrom","plannedTo","includeOverdue","includeNoteSources","compact","limit","cursor","q").containsAll(query.keySet())){
                var planned=store.plannedTaskRows(query.getFirst("plannedFrom"),query.getFirst("plannedTo"),includeOverdue,after,count);
                if(planned!=null)return planned;
            }
            if(latest||query.containsKey("plannedFrom")||type.equals("WORK_SESSION")&&query.containsKey("from"))
                return store.scopedCollectionRows(type,after,count,condition,arguments,latest);
            return store.collectionRows(type,after,count,condition,arguments,latest);
        }
        // Retain Java's Unicode case folding and substring semantics for search.
        // Sparse searches may scan several bounded batches, but only matching
        // records through the next page are retained.
        var matches=new ArrayList<JsonNode>();
        String field=Set.of("WORK_SESSION","TASK").contains(type)?"summary":type.equals("TASK_SYNC_CURSOR")?"mode":"name";
        while(matches.size()<count){
            int batch=Math.max(count,128);
            var rows=store.collectionRows(type,after,batch,condition,arguments,false);
            for(var row:rows)if(row.path(field).asText().toLowerCase(Locale.ROOT).contains(q)){
                matches.add(row);if(matches.size()==count)return matches;
            }
            if(rows.size()<batch)return matches;
            after=uuid(rows.getLast().get("id"));
        }
        return matches;
    }
    private List<UUID> taskIds(String value){
        String[] ids=value.split(",",-1);if(ids.length>50)throw ApiFailure.badRequest();
        return Arrays.stream(ids).map(ContractInputs::pathId).distinct().sorted(Comparator.comparing(UUID::toString)).toList();
    }
    private LocalDate plannedDate(String value){
        try{if(value==null||!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))throw ApiFailure.badRequest();return LocalDate.parse(value);}
        catch(java.time.DateTimeException failure){throw ApiFailure.badRequest();}
    }
    private void validateFilters(MultivaluedMap<String,String> query){validateFilters(query,false);}
    private void validateFilters(MultivaluedMap<String,String> query,boolean history) {
        for(var entry:Map.of("clientId","CLIENT","connectionId","TASK_CONNECTION","listId","TASK_LIST","taskId","TASK","projectId","PROJECT","parentTaskId","TASK","labelId","LABEL").entrySet())if(query.containsKey(entry.getKey())){
            UUID id=ContractInputs.pathId(query.getFirst(entry.getKey()));if(history&&entry.getKey().equals("taskId"))store.find("TASK",id).orElseThrow(ApiFailure::notFound);else required(entry.getValue(),id);
        }
        if(query.containsKey("unassigned") && !Set.of("true","false").contains(query.getFirst("unassigned"))) throw ApiFailure.badRequest();
    }
    private List<Activity> activities(MultivaluedMap<String,String> query) {
        validateFilters(query,true);Instant from=ContractInputs.instant(query.getFirst("from")),to=ContractInputs.instant(query.getFirst("to"));if(!to.isAfter(from)) throw ApiFailure.validation();
        var task=Optional.ofNullable(query.getFirst("taskId")).map(ContractInputs::pathId).map(TaskId::new);
        var project=Optional.ofNullable(query.getFirst("projectId")).map(ContractInputs::pathId).map(ProjectId::new);
        var report=store.service().activities(new ActivityQuery(from,to,Optional.of(new OwnerId(store.owner())),task,project,ZoneId.of("UTC")));
        return report.activities().stream().filter(value -> !query.containsKey("labelId") || value.labelIds().contains(new LabelId(ContractInputs.pathId(query.getFirst("labelId")))))
                .sorted(Comparator.comparing(Activity::start).thenComparing(value -> value.id().value().toString())).toList();
    }
    @GET @Path("/reports/activities") public Response report() {
        var query=uri.getQueryParameters();ContractInputs.queries(query,"from","to","taskId","projectId","labelId","zoneId");
        return readActivities(() -> {
            List<Activity> values=activities(query);Instant from=ContractInputs.instant(query.getFirst("from")),to=ContractInputs.instant(query.getFirst("to")),asOf=store.now();
            ZoneId zone=ContractInputs.zone(Optional.ofNullable(query.getFirst("zoneId")).orElse(store.profile().get("zoneId").asText()));
            ObjectNode result=object();result.put("from",from.toString());result.put("to",to.toString());result.put("zoneId",zone.getId());result.put("generatedAt",asOf.toString());result.put("revision",store.revision());
            Duration total=values.stream().map(value -> value.durationBetween(from,to,asOf)).reduce(Duration.ZERO,Duration::plus);result.put("total",total.toString());var days=result.putArray("days");
            // Iterate only dates touched by recorded intervals, not empty centuries of a query.
            SortedMap<LocalDate,SortedMap<String,Duration>> sums=new TreeMap<>();
            for(Activity activity:values) {
                Instant start=activity.start().isAfter(from) ? activity.start() : from,end=activity.end().orElse(asOf).isBefore(to) ? activity.end().orElse(asOf) : to;
                if(!end.isAfter(start)) continue;
                LocalDate date=start.atZone(zone).toLocalDate(),last=end.minusNanos(1).atZone(zone).toLocalDate();
                for(;!date.isAfter(last);date=date.plusDays(1)) {
                    Instant dayStart=date.atStartOfDay(zone).toInstant(),dayEnd=date.plusDays(1).atStartOfDay(zone).toInstant();
                    Instant clippedStart=start.isAfter(dayStart) ? start : dayStart,clippedEnd=end.isBefore(dayEnd) ? end : dayEnd;
                    Duration duration=Duration.between(clippedStart,clippedEnd);sums.computeIfAbsent(date,ignored -> new TreeMap<>()).merge(activity.taskId()==null ? "" : activity.taskId().value().toString(),duration,Duration::plus);
                }
            }
            sums.forEach((date,tasks) -> {var day=object();day.put("date",date.toString());day.put("total",tasks.values().stream().reduce(Duration.ZERO,Duration::plus).toString());var taskTotals=day.putArray("tasks");tasks.forEach((id,duration) -> {var row=object();if(id.isEmpty()) row.putNull("taskId");else row.put("taskId",id);row.put("total",duration.toString());taskTotals.add(row);});days.add(day);});
            return json(result);
        });
    }
}
