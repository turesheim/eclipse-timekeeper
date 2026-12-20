package net.resheim.timekeeper.server;

import static org.junit.jupiter.api.Assertions.*;
import static io.restassured.RestAssured.given;
import static net.resheim.timekeeper.server.JsonValues.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import io.quarkus.test.junit.*;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import net.resheim.eclipse.timekeeper.domain.*;
import net.resheim.eclipse.timekeeper.service.Commands.*;

@QuarkusTest @TestProfile(NoteTasksTest.Profile.class)
class NoteTasksTest {
    public static class Profile implements QuarkusTestProfile {public Map<String,String> getConfigOverrides(){return ArchiveTestDatabase.configuration("notetasks","jdbc:h2:mem:note_tasks_test");}}
    @Inject ServerStore store;
    @Inject VaultLimits limits;
    private static byte[] bytes(String text){return text.getBytes(StandardCharsets.UTF_8);}
    private Task completed(Task task,boolean done){return store.service().updateTaskPlanning(new UpdateTaskPlanning(task.id(),task.version(),new TaskPlanning(done?TaskStatus.COMPLETED:TaskStatus.NOT_STARTED,task.planning().scheduledDate(),done?Optional.of(store.now()):Optional.empty())));}
    private VaultCollection vault(){var vault=new VaultCollection(store,limits);vault.initialize();return vault;}
    @Test void explicitResolutionSelectsOneRealCheckboxAndRetainsCanonicalBytes(){
        store.transaction("tasks-resolve",()->{
            var vault=vault();String text="\ufeff---\r\ncustom: exact\r\n---\r\n😀\r\n- [ ] Same\r\n  - [ ] Same\r\n```md\r\n- [ ] Example\r\n```\r\n";
            var entry=vault.put(new VaultPath("Resolve.md"),null,true,bytes(text));var ref=VaultSources.fromEntry(entry);var tasks=new NoteTasks(store);String normalized=text.replace("\r\n","\n"),tag=vault.tag(entry);int first=normalized.indexOf("Same"),second=normalized.indexOf("Same",first+1);
            UUID one=tasks.resolve(ref,tag,first),two=tasks.resolve(ref,tag,second);assertNotEquals(one,two);assertEquals(two,tasks.resolve(ref,tag,second));assertEquals(2,store.service().tasks().size());
            assertEquals(404,assertThrows(ApiFailure.class,()->tasks.resolve(ref,tag,normalized.indexOf("Example"))).status);assertEquals(428,assertThrows(ApiFailure.class,()->tasks.resolve(ref,null,first)).status);assertEquals(412,assertThrows(ApiFailure.class,()->tasks.resolve(ref,"\"old\"",first)).status);
            for(var task:store.service().tasks())store.service().deleteTask(new DeleteTask(task.id(),task.version()));assertTrue(store.service().tasks().isEmpty());UUID recreated=tasks.resolve(ref,tag,second);assertNotEquals(two,recreated);assertEquals(1,store.service().tasks().size());assertEquals(recreated,tasks.resolve(ref,tag,second));
            assertArrayEquals(bytes(text),vault.read(vault.get(VaultCollection.id(entry))));assertEquals(tag,vault.tag(vault.get(VaultCollection.id(entry))));return null;
        });
    }
    @Test void resolveHttpGuardsSourceOwnershipAndReturnsTheCanonicalTaskValidator(){
        String text="- [ ] Task properties "+UUID.randomUUID()+"\n",path="Resolve "+UUID.randomUUID()+".md";
        var created=given().header("Authorization","Bearer test-a").queryParam("path",path).header("If-None-Match","*").contentType("application/octet-stream").body(bytes(text)).put("/api/v1/notes/files");assertEquals(201,created.statusCode());String key=created.jsonPath().getString("sourceKey"),entry=created.jsonPath().getString("id"),tag=given().header("Authorization","Bearer test-a").get("/api/v1/notes/entries/"+entry+"/content").header("ETag");var input=object().put("sourceType",VaultContent.TYPE).put("sourceKey",key).put("offset",8);
        assertEquals(403,resolve("test-read",tag,input).statusCode());assertEquals(404,resolve("test-b",tag,input).statusCode());assertEquals(428,resolve("test-a",null,input).statusCode());assertEquals(412,resolve("test-a","\"old\"",input).statusCode());
        var resolved=resolve("test-a",tag,input);assertEquals(200,resolved.statusCode());String id=resolved.jsonPath().getString("id");assertEquals(resolved.header("ETag"),given().header("Authorization","Bearer test-a").get("/api/v1/tasks/"+id).header("ETag"));assertEquals(id,resolve("test-a",tag,input).jsonPath().getString("id"));
        // Use the ordinary task endpoint; unedited planning and provider identity are retained.
        var update=object().put("summary",resolved.jsonPath().getString("summary")).putNull("url").putNull("projectId").putNull("parentTaskId").put("priority","HIGH").put("scheduledDate","2026-11-20");update.set("body",object().put("format","TEXT").put("content","Exact notes"));update.set("due",object().put("kind","DATE_TIME").put("date","2026-11-21").put("time","12:13:14.123456789").put("timeZone","Europe/Oslo"));
        var saved=given().header("Authorization","Bearer test-a").header("If-Match",resolved.header("ETag")).contentType("application/json").body(update.toString()).put("/api/v1/tasks/"+id);assertEquals(200,saved.statusCode(),saved.asString());assertEquals("HIGH",saved.jsonPath().getString("priority"));assertEquals("12:13:14.123456789",saved.jsonPath().getString("due.time"));assertEquals(412,given().header("Authorization","Bearer test-a").header("If-Match",resolved.header("ETag")).contentType("application/json").body(update.toString()).put("/api/v1/tasks/"+id).statusCode());
        var content=given().header("Authorization","Bearer test-a").get("/api/v1/notes/entries/"+entry+"/content");assertEquals(text,content.asString());assertEquals(tag,content.header("ETag"));
    }
    private io.restassured.response.Response resolve(String token,String tag,Object body){var request=given().header("Authorization","Bearer "+token).contentType("application/json");if(tag!=null)request.header("If-Match",tag);return request.body(body.toString()).post("/api/v1/notes/tasks/resolve");}
    @Test void canonicalFileWritesTrackSeparateTasksWithoutChangingMarkdown(){
        store.transaction("tasks-file",()->{
            var vault=vault();String text="\ufeff---\r\ncustom: preserved\r\n---\r\n# Work\r\n- [ ] First **task**\r\n- [x] Same\r\n- [ ] Same\r\n```md\r\n- [ ] Example only\r\n```\r\n";
            var entry=vault.put(new VaultPath("Work.md"),null,true,bytes(text));var tasks=store.service().tasks();assertEquals(3,tasks.size());assertArrayEquals(bytes(text),vault.read(entry));assertEquals(3,tasks.stream().map(Task::id).distinct().count());assertEquals(1,tasks.stream().filter(task->task.planning().status()==TaskStatus.COMPLETED).count());
            String next=text.replace("First **task**","Renamed task").replace("- [x] Same","- [ ] Same");var saved=vault.put(new VaultPath("Work.md"),vault.tag(entry),false,bytes(next));assertEquals(3,store.service().tasks().size());assertTrue(store.service().tasks().stream().allMatch(task->task.planning().status()==TaskStatus.NOT_STARTED));assertTrue(store.service().tasks().stream().anyMatch(task->task.summary().equals("Renamed task")));assertArrayEquals(bytes(next),vault.read(saved));
            var versions=store.service().tasks().stream().map(Task::version).sorted().toList();vault.put(new VaultPath("Work.md"),vault.tag(saved),false,bytes(next+"\r\nProse only\r\n"));assertEquals(versions,store.service().tasks().stream().map(Task::version).sorted().toList());return null;
        });
    }
    @Test void normalTaskCompletionPatchesOnlyTheCheckboxAndRejectsAnOldSourceValidator(){
        store.transaction("tasks-reverse",()->{
            var vault=vault();String text="\ufeff---\r\ncustom: exact\r\n---\r\n- [ ] Keep **formatting** 😀\r\n";var entry=vault.put(new VaultPath("Exact.md"),null,true,bytes(text));String tag=vault.tag(entry);var task=store.service().tasks().getFirst();
            task=completed(task,true);var current=vault.get(VaultCollection.id(entry));assertArrayEquals(bytes(text.replace("[ ]","[x]")),vault.read(current));assertNotEquals(tag,vault.tag(current));assertEquals(412,assertThrows(ApiFailure.class,()->vault.put(new VaultPath("Exact.md"),tag,false,bytes(text+"Draft"))).status);
            completed(task,false);assertArrayEquals(bytes(text),vault.read(vault.get(VaultCollection.id(entry))));return null;
        });
    }
    @Test void taskIdentityFollowsReorderingAndFileMovesAndRemovalDeletesUnusedTasks(){
        store.transaction("tasks-identity",()->{
            var vault=vault();var entry=vault.put(new VaultPath("Before.md"),null,true,bytes("- [ ] Alpha\n- [ ] Beta\n"));var ids=new HashMap<String,TaskId>();store.service().tasks().forEach(task->ids.put(task.summary(),task.id()));
            entry=vault.move(entry,new VaultPath("After.md"),vault.tag(entry));entry=vault.put(new VaultPath("After.md"),vault.tag(entry),false,bytes("- [x] Beta\n- [ ] Added\n- [ ] Alpha\n"));assertEquals(ids.get("Beta"),store.service().tasks().stream().filter(task->task.summary().equals("Beta")).findFirst().orElseThrow().id());
            entry=vault.put(new VaultPath("After.md"),vault.tag(entry),false,bytes("- [ ] Alpha\n"));assertEquals(1,store.service().tasks().size());assertTrue(store.service().task(ids.get("Beta")).isEmpty());assertArrayEquals(bytes("- [ ] Alpha\n"),vault.read(vault.get(VaultCollection.id(entry))));return null;
        });
    }
    @Test void deletingANormalTaskDoesNotRecreateItOnUnrelatedNoteEdits(){
        store.transaction("tasks-delete",()->{
            var vault=vault();var entry=vault.put(new VaultPath("Deleted task.md"),null,true,bytes("- [ ] Deliberate\n"));var task=store.service().tasks().getFirst();store.service().deleteTask(new DeleteTask(task.id(),task.version()));
            entry=vault.put(new VaultPath("Deleted task.md"),vault.tag(entry),false,bytes("Prose\n\n- [ ] Deliberate\n"));assertTrue(store.service().tasks().isEmpty());entry=vault.put(new VaultPath("Deleted task.md"),vault.tag(entry),false,bytes("Prose\n\n- [x] Deliberate\n"));assertEquals(1,store.service().tasks().size());assertNotEquals(task.id(),store.service().tasks().getFirst().id());return null;
        });
    }
    @Test void trashRetainsIdentitiesAndRestoresTheCurrentTaskState(){
        store.transaction("tasks-trash",()->{
            var vault=vault();var entry=vault.put(new VaultPath("Restore.md"),null,true,bytes("- [ ] Restored\r\n"));var task=store.service().tasks().getFirst();vault.delete(entry,vault.tag(entry));completed(task,true);var trashed=vault.get(VaultCollection.id(entry));var restored=vault.restore(trashed,vault.tag(trashed));assertEquals(1,store.service().tasks().size());assertArrayEquals(bytes("- [x] Restored\r\n"),vault.read(restored));return null;
        });
    }
    @Test void nativeDailyAndWeeklyWritersWorkBeforeTheNotesCollectionHasBeenOpened(){
        store.transaction("tasks-native",()->{
            var notes=new DayNotes(store);var day=DayNotes.date("2026-11-09");notes.saveContent(day,etag(notes.getContent(day)),object().put("body","- [ ] Daily task\n"));var task=store.service().tasks().getFirst();completed(task,true);assertEquals("- [x] Daily task\n",notes.getContent(day).path("body").asText());
            var weeks=new WeekNotes(store);var week=WeekNotes.week("2026-W46");weeks.saveDocument(week,etag(weeks.get(week)),bytes("- [x] Weekly task\n"));assertEquals(2,store.service().tasks().size());assertFalse(new VaultState(store,limits).get().path("initialized").asBoolean());return null;
        });
    }
    @Test void journalTaskDatesAreSetAtCreationAndManualEditsSurviveSourceChanges(){
        store.transaction("journal-task-dates",()->{
            var day=LocalDate.parse("2026-12-31");
            var daily=new DayNotes(store);
            daily.saveContent(day,etag(daily.getContent(day)),object().put("body","- [ ] Daily task\n"));
            var task=store.service().tasks().getFirst();
            assertEquals(Optional.of(day),task.planning().scheduledDate());
            assertEquals(Optional.of(TaskMoment.dateOnly(day)),task.timing().due());
            assertTrue(task.timing().start().isEmpty());

            var weekly=new WeekNotes(store);
            var week=WeekNotes.week("2026-W53");
            weekly.saveDocument(week,etag(weekly.get(week)),bytes("- [x] Weekly task\n"));
            var weeklyTask=store.service().tasks().stream().filter(item->item.summary().equals("Weekly task")).findFirst().orElseThrow();
            assertEquals(TaskStatus.COMPLETED,weeklyTask.planning().status());
            assertEquals(Optional.of(LocalDate.parse("2026-12-28")),weeklyTask.planning().scheduledDate());
            assertEquals(Optional.of(TaskMoment.dateOnly(LocalDate.parse("2027-01-03"))),weeklyTask.timing().due());

            var changed=store.service().updateTaskPlanning(new UpdateTaskPlanning(task.id(),task.version(),
                    new TaskPlanning(TaskStatus.NOT_STARTED,Optional.of(day.plusDays(3)),Optional.empty())));
            var timing=new TaskTiming(Optional.empty(),Optional.of(TaskMoment.dateOnly(day.plusDays(7))));
            store.service().updateTaskTiming(new UpdateTaskTiming(changed.id(),changed.version(),timing));
            daily.saveContent(day,etag(daily.getContent(day)),object().put("body","- [x] Renamed daily task\n"));
            var saved=store.service().task(task.id()).orElseThrow();
            assertEquals("Renamed daily task",saved.summary());
            assertEquals(TaskStatus.COMPLETED,saved.planning().status());
            assertEquals(Optional.of(day.plusDays(3)),saved.planning().scheduledDate());
            assertEquals(timing,saved.timing());

            vault().put(new VaultPath("Ordinary.md"),null,true,bytes("- [ ] Undated task\n"));
            var undated=store.service().tasks().stream().filter(item->item.summary().equals("Undated task")).findFirst().orElseThrow();
            assertTrue(undated.planning().scheduledDate().isEmpty());
            assertTrue(undated.timing().due().isEmpty());
            return null;
        });
    }
    @Test void binaryFilesAndNonCheckboxExamplesNeverCreateTasks(){
        store.transaction("tasks-examples",()->{var vault=vault();vault.put(new VaultPath("Example.bin"),null,true,bytes("- [ ] Binary bytes"));vault.put(new VaultPath("Examples.md"),null,true,bytes("```markdown\n- [ ] Code\n```\n\n    - [ ] Indented\n\n\\- [ ] Escaped\n\n[ ] Ordinary text\n"));assertTrue(store.service().tasks().isEmpty());return null;});
    }
    @Test void bindingsAreOwnedAndCompletionCannotTouchAnotherAccountsNote(){
        UUID[] id={null};store.transaction("tasks-owner-a",()->{var entry=vault().put(new VaultPath("Private.md"),null,true,bytes("- [ ] Private task\n"));id[0]=VaultCollection.id(entry);return null;});
        store.transaction("tasks-owner-b",()->{assertTrue(store.service().tasks().isEmpty());var entry=vault().put(new VaultPath("Private.md"),null,true,bytes("- [ ] Other task\n"));completed(store.service().tasks().getFirst(),true);assertArrayEquals(bytes("- [x] Other task\n"),vault().read(vault().get(VaultCollection.id(entry))));return null;});
        store.transaction("tasks-owner-a",()->{assertArrayEquals(bytes("- [ ] Private task\n"),vault().read(vault().get(id[0])));return null;});
    }
    @Test void savedEventTasksPreserveIdentityFrontmatterAndTaskPlanning(){
        store.transaction("tasks-event",()->{
            var key=new EventNotes.Key(UUID.randomUUID(),"ab".repeat(32));var events=new EventNotes(store);var value=object().put("subscriptionId",key.subscription().toString()).put("eventKey",key.event()).put("body","- [ ] Event task\n");value.set("event",object().put("uid","event uid").put("recurrenceId","2026-11-09T10:00:00Z").put("title","Meeting"));byte[] before=EventNotes.document(value);events.saveDocument(key,etag(events.get(key)),before);var task=store.service().tasks().getFirst();
            task=store.service().updateTaskPlanning(new UpdateTaskPlanning(task.id(),task.version(),new TaskPlanning(TaskStatus.WAITING,Optional.of(java.time.LocalDate.of(2026,11,12)),Optional.empty())));events.saveDocument(key,etag(events.get(key)),bytes(new String(before,StandardCharsets.UTF_8)+"\nProse"));assertEquals(TaskStatus.WAITING,store.service().task(task.id()).orElseThrow().planning().status());
            completed(task,true);assertArrayEquals(bytes(new String(before,StandardCharsets.UTF_8).replace("[ ]","[x]")+"\nProse"),events.document(key));assertEquals(java.time.LocalDate.of(2026,11,12),store.service().task(task.id()).orElseThrow().planning().scheduledDate().orElseThrow());return null;
        });
    }
    @Test void openingOrSavingUnchangedLegacyNotesDoesNotEnrollThem(){
        store.transaction("tasks-existing",()->{var vault=vault();var entry=store.withNoteTaskSync(()->vault.put(new VaultPath("Existing.md"),null,true,bytes("- [ ] Existing task\n")));vault.read(entry);vault.put(new VaultPath("Existing.md"),vault.tag(entry),false,bytes("- [ ] Existing task\n"));assertTrue(store.service().tasks().isEmpty());vault.put(new VaultPath("Existing.md"),vault.tag(entry),false,bytes("- [ ] Existing task\n\nEdited prose\n"));assertEquals(1,store.service().tasks().size());return null;});
    }
    @Test void longChecklistTextKeepsItsSourceAndUsesAValidUnicodeTaskTitle(){
        store.transaction("tasks-long",()->{var vault=vault();String title="😀".repeat(1100),text="- [ ] "+title+"\n";var entry=vault.put(new VaultPath("Long.md"),null,true,bytes(text));var task=store.service().tasks().getFirst();assertEquals(1024,task.summary().codePointCount(0,task.summary().length()));assertTrue(task.summary().endsWith("…"));assertArrayEquals(bytes(text),vault.read(entry));completed(task,true);assertArrayEquals(bytes(text.replace("[ ]","[x]")),vault.read(vault.get(VaultCollection.id(entry))));return null;});
    }
    @Test void invalidChecklistWriteRollsBackBothTheSourceAndAllTaskChanges(){
        assertEquals(422,assertThrows(ApiFailure.class,()->store.transaction("tasks-limit",()->vault().put(new VaultPath("Too many.md"),null,true,bytes("- [ ] Item\n".repeat(1001))))).status);
        store.transaction("tasks-limit",()->{assertTrue(store.service().tasks().isEmpty());assertTrue(store.list(NoteTasks.DOCUMENT).isEmpty());assertTrue(store.list(VaultContent.TYPE).isEmpty());return null;});
    }
    @Test void publicWritersRespectReadOnlyTokensAndForeignTaskAndFileValidators(){
        var created=given().header("Authorization","Bearer test-a").queryParam("path","HTTP checklist.md").header("If-None-Match","*").contentType("application/octet-stream").body(bytes("- [ ] HTTP task\n")).put("/api/v1/notes/files");assertEquals(201,created.statusCode());String entry=created.jsonPath().getString("id");
        var tasks=given().header("Authorization","Bearer test-a").queryParam("limit",500).get("/api/v1/tasks");String id=tasks.jsonPath().getString("items[0].id");var task=given().header("Authorization","Bearer test-a").get("/api/v1/tasks/"+id);String planning="{\"status\":\"COMPLETED\",\"scheduledDate\":null,\"completedAt\":\"2026-11-09T10:00:00Z\"}";
        assertEquals(403,given().header("Authorization","Bearer test-read").header("If-Match",task.header("ETag")).contentType("application/json").body(planning).put("/api/v1/tasks/"+id+"/planning").statusCode());
        assertEquals(404,given().header("Authorization","Bearer test-b").header("If-Match",task.header("ETag")).contentType("application/json").body(planning).put("/api/v1/tasks/"+id+"/planning").statusCode());
        assertEquals(403,given().header("Authorization","Bearer test-read").header("If-Match",created.header("ETag")).contentType("application/octet-stream").body(bytes("- [x] HTTP task\n")).put("/api/v1/notes/entries/"+entry+"/content").statusCode());
        assertEquals("- [ ] HTTP task\n",given().header("Authorization","Bearer test-a").get("/api/v1/notes/entries/"+entry+"/content").asString());
    }
    @Test void disabledConfigurationSourcesDoNotBreakTheTaskListProjection(){
        store.transaction("tasks-disabled-source",()->{
            var settings=new VaultSettings(store);settings.save(etag(settings.get()),object().put("syncObsidianConfig",true));
            var vault=vault();vault.mkdir(new VaultPath(".obsidian"));vault.put(new VaultPath(".obsidian/Checklist.md"),null,true,bytes("- [ ] Configuration task\n"));assertEquals(1,new NoteTasks(store).origins().size());
            settings.save(etag(settings.get()),object().put("syncObsidianConfig",false));assertTrue(new NoteTasks(store).origins().isEmpty());assertEquals(1,store.service().tasks().size());return null;
        });
    }
    @Test void taskListSourceProjectionIsOptionalOwnedAndKeepsCanonicalValidators(){
        String title="List source "+UUID.randomUUID(),path=title+".md";
        var created=given().header("Authorization","Bearer test-a").queryParam("path",path).header("If-None-Match","*").contentType("application/octet-stream").body(bytes("# Heading alias\n- [ ] "+title+"\n")).put("/api/v1/notes/files");assertEquals(201,created.statusCode());String entry=created.jsonPath().getString("id");
        var plain=given().header("Authorization","Bearer test-a").queryParam("q",title).get("/api/v1/tasks");assertEquals(200,plain.statusCode());String task=plain.jsonPath().getString("items[0].id");assertNull(plain.jsonPath().get("items[0].sourceNote"));
        String tag=given().header("Authorization","Bearer test-a").get("/api/v1/tasks/"+task).header("ETag");
        var projected=given().header("Authorization","Bearer test-read").queryParam("q",title).queryParam("includeNoteSources",true).get("/api/v1/tasks");assertEquals(200,projected.statusCode());assertEquals(entry,projected.jsonPath().getString("items[0].sourceNote.id"));assertEquals("MARKDOWN",projected.jsonPath().getString("items[0].sourceNote.kind"));assertEquals("Heading alias",projected.jsonPath().getString("items[0].sourceNote.heading"));
        var compact=given().header("Authorization","Bearer test-read").queryParam("q",title).queryParam("includeNoteSources",true).queryParam("compact",true).get("/api/v1/tasks");
        assertEquals(200,compact.statusCode());assertEquals(entry,compact.jsonPath().getString("items[0].sourceNote.id"));assertFalse(compact.jsonPath().getMap("items[0]").containsKey("body"));assertNull(compact.jsonPath().get("items[0].sourceNote.heading"));
        assertEquals(tag,given().header("Authorization","Bearer test-a").get("/api/v1/tasks/"+task).header("ETag"));
        assertTrue(given().header("Authorization","Bearer test-b").queryParam("q",title).queryParam("includeNoteSources",true).get("/api/v1/tasks").jsonPath().getList("items").isEmpty());
        assertEquals(400,given().header("Authorization","Bearer test-a").queryParam("includeNoteSources","maybe").get("/api/v1/tasks").statusCode());
        assertEquals(204,given().header("Authorization","Bearer test-a").header("If-Match",created.header("ETag")).delete("/api/v1/notes/entries/"+entry).statusCode());
        var trashed=given().header("Authorization","Bearer test-a").queryParam("q",title).queryParam("includeNoteSources",true).get("/api/v1/tasks");assertEquals(200,trashed.statusCode());assertEquals(task,trashed.jsonPath().getString("items[0].id"));assertNull(trashed.jsonPath().get("items[0].sourceNote"));
    }
    @Test void sourceProjectionDoesNotResolveUnrelatedPageOrigins(){
        String prefix="Page origin "+UUID.randomUUID();
        for(int index=0;index<2;index++){
            String title=prefix+" "+index;
            var created=given().header("Authorization","Bearer test-a").queryParam("path",title+".md").header("If-None-Match","*").contentType("application/octet-stream").body(bytes("- [ ] "+title+"\n")).put("/api/v1/notes/files");
            assertEquals(201,created.statusCode());
        }
        var tasks=given().header("Authorization","Bearer test-a").queryParam("q",prefix).get("/api/v1/tasks").jsonPath().getList("items.id",String.class);
        assertEquals(2,tasks.size());
        // Mark the second page's document with a sentinel that would fail if
        // decoded. The first page must resolve only its own note origin.
        var unrelated=store.transaction("a",()->{
            var link=store.find(NoteTasks.LINK,UUID.fromString(tasks.getLast())).orElseThrow();
            UUID id=uuid(link.get("documentId"));
            var original=(com.fasterxml.jackson.databind.node.ObjectNode)store.find(NoteTasks.DOCUMENT,id).orElseThrow();
            store.update("UPDATE tk_resource SET payload=? WHERE owner_id=? AND entity_type=? AND id=?",original.deepCopy().put("ownerId","unrelated").toString(),"a",NoteTasks.DOCUMENT,id);
            return original;
        });
        String cursor;
        try{
            var page=given().header("Authorization","Bearer test-read").queryParam("q",prefix).queryParam("includeNoteSources",true).queryParam("limit",1).get("/api/v1/tasks");
            assertEquals(200,page.statusCode());assertEquals(tasks.getFirst(),page.jsonPath().getString("items[0].id"));assertNotNull(page.jsonPath().getString("items[0].sourceNote.id"));
            cursor=page.jsonPath().getString("nextCursor");assertNotNull(cursor);
        }finally{
            store.transaction("a",()->{store.update("UPDATE tk_resource SET payload=? WHERE owner_id=? AND entity_type=? AND id=?",unrelated.toString(),"a",NoteTasks.DOCUMENT,uuid(unrelated.get("id")));return null;});
        }
        var page=given().header("Authorization","Bearer test-a").queryParam("q",prefix).queryParam("includeNoteSources",true).queryParam("limit",1).queryParam("cursor",cursor).get("/api/v1/tasks");
        assertEquals(200,page.statusCode());assertEquals(tasks.getLast(),page.jsonPath().getString("items[0].id"));assertNotNull(page.jsonPath().getString("items[0].sourceNote.id"));assertNull(page.jsonPath().getString("nextCursor"));
    }

}
