package net.resheim.timekeeper.server;

import static io.restassured.RestAssured.given;
import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.JsonValues.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipInputStream;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

@QuarkusTest @TestProfile(VaultRemarkableHttpTest.Profile.class)
class VaultRemarkableHttpTest {
    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);
    private static final String PATH = "/api/v1/remarkable";
    private static final String PAIR = "{\"code\":\"abcdefgh\"}";

    public static class Profile implements QuarkusTestProfile {
        public Map<String, String> getConfigOverrides() {
            return VaultTestDatabase.configuration("remarkable", Map.of(
                    "quarkus.datasource.jdbc.url", "jdbc:h2:mem:remarkable",
                    "timekeeper.remarkable.device-key", KEY));
        }
        public Set<Class<?>> getEnabledAlternatives() { return Set.of(LocalCloud.class); }
    }

    @Alternative @ApplicationScoped
    public static class LocalCloud implements RemarkableCloud.Exchange {
        @Inject ServerStore store;
        static final RemarkableCloudTest.Provider PROVIDER = new RemarkableCloudTest.Provider();
        static volatile CountDownLatch entered, release;
        static volatile RemarkableCloud.Exchange review;

        @Override public RemarkableCloud.Reply send(RemarkableCloud.Request request) throws java.io.IOException {
            assertThrows(IllegalStateException.class, store::current);
            if (review != null) return review.send(request);
            if (request.url().toString().endsWith("device/new")) {
                if ("badcode1".equals(RemarkableCloud.json(request.payload()).path("code").asText()))
                    return new RemarkableCloud.Reply(400, null, "private-account".getBytes(UTF_8));
                if (entered != null) {
                    entered.countDown();
                    try {
                        assertTrue(release.await(30, TimeUnit.SECONDS));
                    } catch (InterruptedException failure) {
                        throw new AssertionError(failure);
                    }
                }
            }
            return PROVIDER.send(request);
        }
    }

    @Inject ServerStore store;
    @Inject ContractInputs inputs;
    @Inject VaultLimits limits;

    private Response call(String owner, String method, String suffix, String match, String body) {
        var request = given().header("Authorization", "Bearer test-" + owner).contentType("application/json");
        if (match != null) request.header("If-Match", match);
        if (body != null) request.body(body);
        var response = request.request(method, PATH + suffix);
        assertFalse(response.asString().contains("abcdefgh"));
        assertFalse(response.asString().contains("private-account"));
        assertFalse(response.asString().contains("fixture."));
        if (response.statusCode() == 200) {
            inputs.validate(suffix.startsWith("/sync") ? "RemarkableSyncStatus" :
                    suffix.startsWith("/selection") ? "RemarkableSelection" : "RemarkableConnection",
                    parse(response.asString()));
            assertEquals("no-store", response.header("Cache-Control"));
            assertNotNull(response.header("ETag"));
        }
        return response;
    }

    private Response status(String owner) {
        var response = call(owner, "GET", "", null, null);
        assertEquals(200, response.statusCode());
        return response;
    }

    private static String rules(boolean paused, List<UUID> include, List<UUID> exclude) {
        var input = object().put("paused", paused);
        var yes = input.putArray("included");
        var no = input.putArray("excluded");
        include.forEach(id -> yes.add(id.toString()));
        exclude.forEach(id -> no.add(id.toString()));
        return input.toString();
    }

    private Response scope(String query) {
        var result = call("a", "GET", "/selection" + query, null, null);
        assertEquals(200, result.statusCode());
        assertFalse(result.jsonPath().getBoolean("automaticWrites"));
        return result;
    }

    private boolean selected(UUID entry) {
        var result = scope("?entryId=" + entry);
        assertEquals(entry.toString(), result.jsonPath().getString("items[0].id"));
        return result.jsonPath().getBoolean("items[0].selected");
    }

    @Test void recursiveRulesFollowIdsAndFenceStaleEditsWithoutFetchingAnyCloudContent() {
        assertEquals(409, call("a", "GET", "/selection", null, null).statusCode());
        assertEquals(200, call("a", "POST", "/pair", status("a").header("ETag"), PAIR).statusCode());
        int cloudReads = LocalCloud.PROVIDER.rootReads;
        try {
            var vault = new VaultCollection(store, limits);
            String name = "Group-" + UUID.randomUUID();
            var root = new VaultPath(name);
            var hidden = root.resolve("Private");
            UUID[] ids = store.transaction("a", () -> {
                vault.initialize();
                return new UUID[] {
                    uuid(vault.mkdir(root).path("id")),
                    uuid(vault.mkdir(hidden).path("id")),
                    uuid(vault.put(root.resolve("Follow.md"), null, true, "Independent".getBytes(UTF_8)).path("id")),
                    uuid(vault.put(root.resolve("Inherited.md"), null, true, "First".getBytes(UTF_8)).path("id")),
                    uuid(vault.put(hidden.resolve("Secret.md"), null, true, "Second".getBytes(UTF_8)).path("id")),
                    uuid(vault.put(root.resolve("Bytes.png"), null, true, new byte[] {1}).path("id")),
                    uuid(vault.get(new VaultPath(new VaultSettings(store).get().path("assetsFolder").asText())).path("id"))
                };
            });
            UUID foreign = store.transaction("b", () -> {
                vault.initialize();
                return uuid(vault.mkdir(root).path("id"));
            });
            var first = scope("?limit=1");
            String initial = first.header("ETag");
            assertFalse(first.jsonPath().getBoolean("automaticAvailable"));
            assertEquals(409, call("a", "PUT", "/selection", initial,
                    rules(false, List.of(ids[2]), List.of()).replace("{", "{\"automatic\":true,")).statusCode());
            assertEquals(1, first.jsonPath().getInt("nextOffset"));
            assertEquals(428, call("a", "GET", "/selection?offset=1", null, null).statusCode());
            assertEquals(200, call("a", "GET", "/selection?offset=1", initial, null).statusCode());
            assertEquals(400, call("a", "GET", "/selection?ownerId=b", null, null).statusCode());
            assertEquals(422, call("a", "GET", "/selection?entryId=" + ids[2] + "&limit=2", null, null).statusCode());
            assertEquals(422, call("a", "PUT", "/selection", initial,
                    rules(false, List.of(ids[0], ids[0]), List.of())).statusCode());
            String request = rules(false, List.of(ids[0], ids[2]), List.of(ids[1]));
            assertEquals(403, call("read", "PUT", "/selection", initial, request).statusCode());
            assertEquals(428, call("a", "PUT", "/selection", null, request).statusCode());
            assertEquals(400, call("a", "PUT", "/selection", initial + "," + initial, request).statusCode());
            assertEquals(422, call("a", "PUT", "/selection", initial,
                    rules(false, List.of(ids[0]), List.of(ids[0]))).statusCode());
            for (UUID rejected : List.of(ids[5], ids[6], foreign, UUID.randomUUID())) {
                assertEquals(404, call("a", "POST", "/selection/" + rejected, initial, null).statusCode());
                assertEquals(404, call("a", "GET", "/selection?entryId=" + rejected, null, null).statusCode());
                assertEquals(404, call("a", "PUT", "/selection", initial,
                        rules(false, List.of(rejected), List.of())).statusCode());
            }
            String target = "/selection/" + ids[2];
            assertEquals(400, call("a", "POST", target + "?owner=b", initial, null).statusCode());
            assertEquals(403, call("read", "POST", target, initial, null).statusCode());
            assertEquals(428, call("a", "POST", target, null, null).statusCode());
            assertEquals(422, call("a", "POST", "/selection/" + ids[0], initial, null).statusCode());
            assertEquals(409, call("a", "POST", target, initial, null).statusCode());
            assertEquals(initial, scope("").header("ETag"), "Unavailable worker must not change the selection");
            var saved = call("a", "PUT", "/selection", initial, request);
            assertEquals(412, call("a", "POST", target, initial, null).statusCode());
            assertEquals(200, saved.statusCode());
            String active = saved.header("ETag");
            assertNotEquals(initial, active);
            var progress = call("a", "GET", "/sync", null, null);
            assertEquals(200, progress.statusCode());
            String rulesRevision = saved.jsonPath().getString("selectionRevision");
            assertNotNull(rulesRevision);
            assertEquals(rulesRevision, progress.jsonPath().getString("selectionRevision"));
            assertEquals("UNAVAILABLE", progress.jsonPath().getString("phase"));
            assertFalse(progress.jsonPath().getBoolean("canRequest"));
            assertEquals(3, progress.jsonPath().getInt("queued"));
            assertTrue(progress.jsonPath().getList("issues").isEmpty());
            String snapshot = progress.header("ETag");
            assertEquals(400, call("a", "GET", "/sync?account=b", null, null).statusCode());
            assertEquals(428, call("a", "GET", "/sync?offset=1", null, null).statusCode());
            assertEquals(428, call("a", "POST", "/sync", null, null).statusCode());
            assertEquals(412, call("a", "POST", "/sync", active, null).statusCode());
            assertEquals(403, call("read", "POST", "/sync", snapshot, null).statusCode());
            assertEquals(409, call("a", "POST", "/sync", snapshot, null).statusCode());
            assertEquals(snapshot, call("a", "GET", "/sync", null, null).header("ETag"));
            assertEquals(active, call("a", "PUT", "/selection", active, request).header("ETag"));
            assertEquals(412, call("a", "GET", "/selection?offset=1", initial, null).statusCode());
            assertTrue(selected(ids[2]));
            assertTrue(selected(ids[3]));
            assertFalse(selected(ids[4]));
            var children = scope("?parentId=" + ids[0]);
            assertEquals(3, children.jsonPath().getList("items").size());
            assertTrue(children.jsonPath().getBoolean("ancestors[0].selected"));
            assertFalse(children.asString().contains("Bytes.png"));
            assertFalse(children.asString().contains("Independent"));
            UUID future = store.transaction("a", () -> {
                for (int i : List.of(2, 3)) {
                    var entry = vault.get(ids[i]);
                    vault.move(entry, new VaultPath(name + "-" + i + ".md"), vault.tag(entry));
                }
                return uuid(vault.put(root.resolve("New.md"), null, true, new byte[0]).path("id"));
            });
            assertTrue(selected(ids[2]));
            assertFalse(selected(ids[3]));
            assertTrue(selected(future));
            assertEquals(rulesRevision, scope("").jsonPath().getString("selectionRevision"));
            assertEquals(412, call("a", "PUT", "/selection", active, request).statusCode());
            var pause = call("a", "PUT", "/selection", scope("").header("ETag"),
                    rules(true, List.of(ids[0]), List.of(future)));
            assertEquals(200, pause.statusCode());
            assertTrue(pause.jsonPath().getBoolean("paused"));
            assertNotEquals(rulesRevision, pause.jsonPath().getString("selectionRevision"));
            assertFalse(selected(future));
            assertFalse(selected(ids[2]));
            assertEquals(200, call("a", "DELETE", "", status("a").header("ETag"), null).statusCode());
            assertEquals(409, call("a", "GET", "/selection", null, null).statusCode());
            assertEquals(200, call("a", "POST", "/pair", status("a").header("ETag"), PAIR).statusCode());
            assertTrue(scope("").jsonPath().getBoolean("paused"));
            assertNotEquals(pause.jsonPath().getString("selectionRevision"), scope("").jsonPath().getString("selectionRevision"));
            assertTrue(selected(ids[0]));
            assertEquals(412, call("a", "PUT", "/selection", pause.header("ETag"), request).statusCode());
            assertEquals(cloudReads, LocalCloud.PROVIDER.rootReads);
        } finally {
            assertEquals(200, call("a", "DELETE", "", status("a").header("ETag"), null).statusCode());
        }
    }

    @Test void nestedOptInsSurviveFolderRenameAndLocalTrashByIdentity() {
        store.transaction(UUID.randomUUID().toString(), () -> {
            var auth = new RemarkableConnections(store, Optional.of(KEY));
            auth.paired(auth.begin(auth.status().etag(), true),
                    new RemarkableCloud.Device(UUID.randomUUID(), "synthetic", "fixture"));
            var vault = new VaultCollection(store, limits);
            vault.initialize();
            var outer = vault.mkdir(new VaultPath("Shared"));
            var inner = vault.mkdir(new VaultPath("Shared/Local"));
            var chosen = vault.put(new VaultPath("Shared/Local/Note.md"), null, true, "Keep".getBytes(UTF_8));
            var other = vault.put(new VaultPath("Shared/Local/Other.md"), null, true, "Local".getBytes(UTF_8));
            var unrelated = vault.put(new VaultPath("Note.md"), null, true, "Independent".getBytes(UTF_8));
            UUID chosenId = uuid(chosen.path("id"));
            var request = parse(rules(false, List.of(uuid(outer.path("id")), chosenId), List.of(uuid(inner.path("id")))));
            var selection = new RemarkableSelection(store, limits, auth.binding());
            selection.save(selection.page(null, null, null, 0, 10).etag(), request);
            assertTrue(selection.selected(chosen));
            assertFalse(selection.selected(other));
            assertFalse(selection.selected(unrelated));
            vault.move(outer, new VaultPath("Renamed"), vault.tag(outer));
            var moved = vault.get(chosenId);
            var reloaded = new RemarkableSelection(store, limits, auth.binding());
            var details = reloaded.page(null, null, chosenId, 0, 10).body();
            assertEquals("Renamed", details.path("ancestors").get(0).path("name").asText());
            assertFalse(details.path("items").get(0).path("inherited").asBoolean());
            assertTrue(reloaded.selected(moved));
            vault.delete(moved, vault.tag(moved));
            var trashed = vault.get(chosenId);
            var afterDelete = new RemarkableSelection(store, limits, auth.binding());
            assertFalse(afterDelete.selected(trashed));
            var current = afterDelete.page(null, null, null, 0, 10);
            assertEquals(current.etag(), afterDelete.save(current.etag(), request).etag());
            var restored = vault.restore(trashed, vault.tag(trashed));
            assertTrue(new RemarkableSelection(store, limits, auth.binding()).selected(restored));
            return null;
        });
    }

    @Test void switchingCloudAccountNeverBindsPreviousRulesToTheNewDevice() {
        store.transaction(UUID.randomUUID().toString(), () -> {
            var auth = new RemarkableConnections(store, Optional.of(KEY));
            String old = null;
            for (String account : List.of("one", "two", "one")) {
                var claim = auth.begin(auth.status().etag(), true);
                auth.paired(claim, new RemarkableCloud.Device(UUID.randomUUID(), account, "fixture"));
                var scope = new RemarkableSelection(store, limits, auth.binding());
                var page = scope.page(null, null, null, 0, 10);
                if (old == null) {
                    var folder = uuid(page.body().path("items").get(0).path("id"));
                    old = scope.save(page.etag(), parse(rules(false, List.of(folder), List.of()))).etag();
                } else {
                    assertNotEquals(old, page.etag());
                    assertEquals(account.equals("one") ? 1 : 0, page.body().path("included").size());
                }
            }
            return null;
        });
    }

    @Test void credentialIsPrivateFencedAndOmittedFromPortableBackups() throws Exception {
        var initial = status("a");
        String tag = initial.header("ETag");
        assertTrue(initial.jsonPath().getBoolean("available"));
        assertNotEquals(tag, status("b").header("ETag"));
        assertEquals(401, given().get(PATH).statusCode());
        assertEquals(403, call("read", "POST", "/pair", tag, PAIR).statusCode());
        assertEquals(428, call("a", "POST", "/pair", null, PAIR).statusCode());
        assertEquals(412, call("b", "POST", "/pair", tag, PAIR).statusCode());
        assertEquals(400, call("a", "POST", "/pair", tag, "{\"password\":\"never\"}").statusCode());
        assertEquals(422, call("a", "POST", "/pair", tag, "{\"code\":\"badcode1\"}").statusCode());
        var failed = status("a");
        assertEquals("INVALID_CODE", failed.jsonPath().getString("problem"));
        assertFalse(failed.jsonPath().getBoolean("paired"));
        assertEquals(412, call("a", "POST", "/pair", tag, PAIR).statusCode());
        var paired = call("a", "POST", "/pair", failed.header("ETag"), PAIR);
        assertEquals(200, paired.statusCode());
        assertTrue(paired.jsonPath().getBoolean("paired"));
        assertFalse(paired.jsonPath().getBoolean("automaticWrites"));
        assertNull(paired.jsonPath().get("lastCheck"));
        assertFalse(status("b").jsonPath().getBoolean("paired"));
        assertEquals(403, call("read", "DELETE", "", paired.header("ETag"), null).statusCode());
        var check = call("a", "POST", "/check", paired.header("ETag"), null);
        assertEquals(200, check.statusCode());
        assertEquals(2, check.jsonPath().getInt("itemCount"));
        assertEquals(4, check.jsonPath().getInt("schemaVersion"));
        assertNotNull(check.jsonPath().getString("lastCheck"));
        assertTrue(LocalCloud.PROVIDER.reads.stream().allMatch("root.docSchema"::equals));

        var state = store.transaction("a", () -> store.find(RemarkableConnections.AUTH, RemarkableConnections.ID).orElseThrow());
        assertFalse(state.toString().contains("fixture."));
        assertFalse(state.toString().contains("private-account"));
        String sealed = state.path("credential").asText();
        assertFalse(sealed.isEmpty());
        var archive = given().header("Authorization", "Bearer test-a").get("/api/v1/data/account/export");
        assertEquals(200, archive.statusCode());
        try (var zip = new ZipInputStream(new ByteArrayInputStream(archive.asByteArray()))) {
            int count = 0;
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                String text = new String(zip.readAllBytes(), UTF_8);
                assertFalse(text.contains(sealed));
                assertFalse(text.contains(state.path("account").asText()));
                assertFalse(text.contains("RM_AUTH"));
                count++;
            }
            assertTrue(count > 0);
        }

        var revoked = new RemarkableCloud.Reply(403, null, new byte[0]);
        LocalCloud.PROVIDER.intercept = request -> revoked;
        try {
            assertEquals(409, call("a", "POST", "/check", check.header("ETag"), null).statusCode());
            assertTrue(status("a").jsonPath().getBoolean("reconnect"));
        } finally {
            LocalCloud.PROVIDER.intercept = request -> null;
        }
        var result = call("a", "DELETE", "", status("a").header("ETag"), null);
        assertEquals(200, result.statusCode());
        assertFalse(result.jsonPath().getBoolean("paired"));
        assertNotEquals(tag, result.header("ETag"));
        assertFalse(store.transaction("a", () -> store.find(RemarkableConnections.AUTH, RemarkableConnections.ID)
                .orElseThrow().has("credential")));
    }

    @Test void disconnectFencesAStillRunningPairingAndCompetingClaims() throws Exception {
        var before = status("b");
        LocalCloud.entered = new CountDownLatch(1);
        LocalCloud.release = new CountDownLatch(1);
        var pending = CompletableFuture.supplyAsync(() -> call("b", "POST", "/pair", before.header("ETag"), PAIR));
        try {
            assertTrue(LocalCloud.entered.await(30, TimeUnit.SECONDS));
            var current = status("b");
            assertTrue(current.jsonPath().getBoolean("busy"));
            assertEquals(409, call("b", "POST", "/pair", current.header("ETag"), PAIR).statusCode());
            assertEquals(200, call("b", "DELETE", "", current.header("ETag"), null).statusCode());
        } finally {
            LocalCloud.release.countDown();
            LocalCloud.entered = null;
        }
        assertEquals(412, pending.get(30, TimeUnit.SECONDS).statusCode());
        assertFalse(status("b").jsonPath().getBoolean("paired"));
    }

    @Test void disabledServerAndChangedKeyCannotUseCredentials() {
        String owner = UUID.randomUUID().toString();
        store.transaction(owner, () -> {
            var disabled = new RemarkableConnections(store, Optional.empty());
            assertFalse(disabled.status().body().path("available").asBoolean());
            var failure = assertThrows(ApiFailure.class, () -> disabled.begin(disabled.status().etag(), true));
            assertEquals("REMARKABLE_DISABLED", failure.code);
            var original = new RemarkableConnections(store, Optional.of(KEY));
            var claim = original.begin(original.status().etag(), true);
            original.paired(claim, new RemarkableCloud.Device(UUID.randomUUID(), "account", "sensitive"));
            byte[] key = new byte[32];
            key[0] = 1;
            var rotated = new RemarkableConnections(store, Optional.of(Base64.getEncoder().encodeToString(key)));
            assertTrue(rotated.status().body().path("reconnect").asBoolean());
            assertEquals("REMARKABLE_RECONNECT", assertThrows(ApiFailure.class,
                    () -> rotated.begin(rotated.status().etag(), false)).code);
            return null;
        });
    }
}
