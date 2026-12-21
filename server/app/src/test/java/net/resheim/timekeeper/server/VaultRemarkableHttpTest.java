package net.resheim.timekeeper.server;

import static io.restassured.RestAssured.given;
import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.JsonValues.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.util.Base64;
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

        @Override public RemarkableCloud.Reply send(RemarkableCloud.Request request) {
            assertThrows(IllegalStateException.class, store::current);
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

    private Response call(String owner, String method, String suffix, String match, String body) {
        var request = given().header("Authorization", "Bearer test-" + owner).contentType("application/json");
        if (match != null) request.header("If-Match", match);
        if (body != null) request.body(body);
        var response = request.request(method, PATH + suffix);
        assertFalse(response.asString().contains("abcdefgh"));
        assertFalse(response.asString().contains("private-account"));
        assertFalse(response.asString().contains("fixture."));
        if (response.statusCode() == 200) {
            inputs.validate("RemarkableConnection", parse(response.asString()));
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
