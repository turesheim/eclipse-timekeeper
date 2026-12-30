package net.resheim.timekeeper.server;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;
import static net.resheim.timekeeper.server.JsonValues.*;

import java.time.LocalDate;
import java.util.*;

import io.quarkus.test.junit.*;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import net.resheim.eclipse.timekeeper.domain.*;
import org.junit.jupiter.api.Test;

@QuarkusTest @TestProfile(CollectionPaginationTest.Profile.class)
class CollectionPaginationTest {
    public static class Profile implements QuarkusTestProfile {
        public Map<String,String> getConfigOverrides(){return ArchiveTestDatabase.configuration("collectionpagination","jdbc:h2:mem:collection_pagination");}
    }
    @Inject ServerStore store;

    private static Response get(String owner,String path,Map<String,?> filters){
        return given().header("Authorization","Bearer "+owner).queryParams(filters).get("/api/v1"+path);
    }
    private static List<String> ids(Response response){
        assertEquals(200,response.statusCode(),response.asString());return response.jsonPath().getList("items.id",String.class);
    }
    @Test void taskPagesKeepUuidOrderingFiltersOwnershipAndCursorRevision(){
        var expected=store.transaction("a",()->{
            var values=new ArrayList<String>();
            for(int index=0;index<525;index++){
                // Include UUIDs on both sides of the signed Java long boundary.
                UUID id=new UUID(index<260?index:Long.MIN_VALUE+index,1);
                var planning=index<2?new TaskPlanning(TaskStatus.NOT_STARTED,Optional.of(LocalDate.parse("2026-05-04")),Optional.empty()):TaskPlanning.unplanned();
                var timing=index==2?new TaskTiming(Optional.empty(),Optional.of(TaskMoment.dateOnly(LocalDate.parse("2026-05-04")))):TaskTiming.empty();
                var task=new Task(new TaskId(id),Optional.empty(),Optional.empty(),"Pagination fixture "+index,Optional.empty(),Set.of(),planning,TaskChecklist.empty(),timing,0);
                store.save("TASK",task);values.add(id.toString());
            }
            store.change("TASK","CREATED",values.getLast());return values.stream().sorted().toList();
        });
        var first=get("test-read","/tasks",Map.of("limit",500));assertEquals(expected.subList(0,500),ids(first));
        String cursor=first.jsonPath().getString("nextCursor");assertNotNull(cursor);
        var next=get("test-a","/tasks",Map.of("limit",500,"cursor",cursor));assertEquals(expected.subList(500,525),ids(next));
        assertEquals(first.jsonPath().getLong("revision"),next.jsonPath().getLong("revision"));assertNull(next.jsonPath().getString("nextCursor"));
        assertEquals(400,get("test-b","/tasks",Map.of("cursor",cursor)).statusCode());
        assertEquals(400,get("test-a","/tasks",Map.of("cursor",cursor,"q","Pagination fixture")).statusCode());
        assertEquals(expected.subList(0,3),ids(get("test-read","/tasks",Map.of("plannedFrom","2026-05-04","plannedTo","2026-05-05"))));
        assertTrue(ids(get("test-a","/tasks",Map.of("plannedFrom","2026-05-05","plannedTo","2026-05-06"))).isEmpty());
        var overdue=Map.of("plannedFrom","2026-06-01","plannedTo","2026-06-02","includeOverdue","true");
        assertEquals(List.of(expected.get(2)),ids(get("test-read","/tasks",overdue)));
        assertTrue(ids(get("test-b","/tasks",overdue)).isEmpty());
        assertEquals(List.of(expected.get(2)),ids(get("test-a","/tasks",Map.of("plannedFrom","2026-06-01",
                "plannedTo","2026-06-02","includeOverdue",true,"ids",String.join(",",expected.subList(0,3))))));
        assertEquals(400,get("test-a","/tasks",Map.of("includeOverdue",true)).statusCode());
        assertEquals(400,get("test-a","/tasks",Map.of("plannedFrom","2026-06-01","plannedTo","2026-06-02","includeOverdue","invalid")).statusCode());
        var compact=get("test-read","/tasks",Map.of("compact",true,"limit",500));
        assertEquals(expected.subList(0,500),ids(compact));
        assertFalse(compact.jsonPath().getMap("items[0]").containsKey("body"));
        assertEquals("Pagination fixture 0",compact.jsonPath().getString("items[0].summary"));
        assertEquals(expected.subList(500,525),ids(get("test-read","/tasks",Map.of("compact",true,"limit",500,"cursor",compact.jsonPath().getString("nextCursor")))));
        assertEquals(400,get("test-a","/tasks",Map.of("compact",true,"cursor",cursor)).statusCode());
        assertEquals(400,get("test-a","/tasks",Map.of("compact","invalid")).statusCode());
        var selected=List.of(expected.getFirst(),expected.getLast());String requested=String.join(",",selected);
        assertEquals(selected,ids(get("test-read","/tasks",Map.of("ids",requested))));
        assertTrue(ids(get("test-b","/tasks",Map.of("ids",requested))).isEmpty());
        assertEquals(400,get("test-a","/tasks",Map.of("plannedFrom","2026-05-04")).statusCode());
        assertEquals(422,get("test-a","/tasks",Map.of("plannedFrom","2026-05-05","plannedTo","2026-05-04")).statusCode());
        // Make accidental decoding of a distant row observable. One page (and
        // its lookahead) must never materialize the remainder of the collection.
        UUID distant=UUID.fromString(expected.getLast());
        var original=store.transaction("a",()->{
            var value=(com.fasterxml.jackson.databind.node.ObjectNode)store.find("TASK",distant).orElseThrow();
            store.update("UPDATE tk_resource SET payload=? WHERE owner_id=? AND entity_type='TASK' AND id=?",value.deepCopy().put("ownerId","unrelated").toString(),"a",distant);
            return value;
        });
        try{assertEquals(expected.subList(0,1),ids(get("test-a","/tasks",Map.of("limit",1))));}
        finally{store.transaction("a",()->{store.update("UPDATE tk_resource SET payload=? WHERE owner_id=? AND entity_type='TASK' AND id=?",original.toString(),"a",distant);return null;});}
        // A sparse Unicode substring query still returns canonical UUID order.
        var filtered=get("test-a","/tasks",Map.of("q"," FIXTURE 52 ","limit",2));assertEquals(2,ids(filtered).size());assertNotNull(filtered.jsonPath().getString("nextCursor"));
        store.transaction("a",()->{store.change("TASK","UPDATED",expected.getFirst());return null;});
        var expired=get("test-a","/tasks",Map.of("cursor",cursor));assertEquals(409,expired.statusCode());assertEquals("CURSOR_EXPIRED",expired.jsonPath().getString("code"));
        var newTask=given().header("Authorization","Bearer test-a").contentType("application/json")
                .body(object().put("summary","New planned task").putNull("projectId").putNull("parentTaskId").putNull("url").put("scheduledDate","2026-05-05").toString()).post("/api/v1/tasks");
        assertEquals(201,newTask.statusCode(),newTask.asString());
        assertEquals(List.of(newTask.jsonPath().getString("id")),ids(get("test-read","/tasks",Map.of("plannedFrom","2026-05-05","plannedTo","2026-05-06"))));
        store.transaction("a",()->{
            var task=store.service().task(new TaskId(UUID.fromString(expected.getFirst()))).orElseThrow();
            store.save("TASK",task.withDeleted(true));store.change("TASK","UPDATED",expected.getFirst());return null;
        });
        var activeExpected=new ArrayList<>(expected.subList(1,expected.size()));activeExpected.add(newTask.jsonPath().getString("id"));Collections.sort(activeExpected);
        var compactAfterDeletion=get("test-read","/tasks",Map.of("compact",true,"limit",2));
        assertEquals(activeExpected.subList(0,2),ids(compactAfterDeletion));
        assertEquals(activeExpected.subList(2,4),ids(get("test-read","/tasks",Map.of("compact",true,"limit",2,"cursor",compactAfterDeletion.jsonPath().getString("nextCursor")))));
    }
    private static String session(String client,String start,String end){
        var input=object().put("summary","Window fixture").put("clientId",client).put("start",start);
        if(end==null)input.putNull("end");else input.put("end",end);
        var response=given().header("Authorization","Bearer test-a").contentType("application/json").body(input.toString()).post("/api/v1/work-sessions");
        assertEquals(201,response.statusCode(),response.asString());return response.jsonPath().getString("id");
    }
    private static String client(String name){
        var response=given().header("Authorization","Bearer test-a").contentType("application/json").body(object().put("name",name).put("color","#305070").toString()).post("/api/v1/clients");
        assertEquals(201,response.statusCode(),response.asString());return response.jsonPath().getString("id");
    }
    @Test void sessionWindowIncludesMidnightOverlapAtNanosecondPrecisionAndRetainsLatestByClient(){
        String client=client("Window first"),peer=client("Window peer");
        String from="2025-10-25T22:00:00Z",to="2025-10-26T23:00:00Z";
        session(client,"2025-10-25T21:00:00Z",from);
        String crossing=session(client,"2025-10-25T21:59:59.999999999Z","2025-10-25T22:00:00.000000001Z");
        String inside=session(client,"2025-10-26T22:59:59.999999999Z",to);
        String latest=session(client,to,"2025-10-27T00:00:00Z");
        String running=session(peer,"2025-10-24T00:00:00Z",null);
        var query=Map.of("from",from,"to",to,"limit",1);var first=get("test-read","/work-sessions",query);
        var found=new ArrayList<>(ids(first));String cursor=first.jsonPath().getString("nextCursor");
        while(cursor!=null){var page=get("test-a","/work-sessions",Map.of("from",from,"to",to,"limit",1,"cursor",cursor));found.addAll(ids(page));cursor=page.jsonPath().getString("nextCursor");}
        assertEquals(List.of(crossing,inside,running).stream().sorted().toList(),found);
        assertEquals(List.of(latest,running).stream().sorted().toList(),ids(get("test-a","/work-sessions",Map.of("latestPerClient",true))));
        assertTrue(ids(get("test-b","/work-sessions",query)).isEmpty());
        assertEquals(400,get("test-a","/work-sessions",Map.of("from",from)).statusCode());
        assertEquals(422,get("test-a","/work-sessions",Map.of("from",to,"to",from)).statusCode());
        assertEquals(running,get("test-a","/work-sessions/active",Map.of()).jsonPath().getString("id"));
        var window=Map.of("from",from,"to",to);
        assertEquals(found,ids(get("test-a","/work-sessions",window)));
        assertEquals(found,ids(get("test-read","/work-sessions",window)));
        String added=session(client,"2025-10-26T10:00:00Z","2025-10-26T11:00:00Z");
        assertTrue(ids(get("test-a","/work-sessions",window)).contains(added));
    }
}
