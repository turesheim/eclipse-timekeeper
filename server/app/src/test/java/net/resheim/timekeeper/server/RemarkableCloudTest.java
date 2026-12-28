package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableCloud.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class RemarkableCloudTest {
    private static final UUID DOC = UUID.randomUUID(), PAGE = UUID.randomUUID(), OTHER = UUID.randomUUID();
    private static final String CODE = "abcdefgh";
    private static final String SECRET = "private-account";

    private static Failure expect(Problem problem, Executable operation) {
        var failure = assertThrows(Failure.class, operation);
        assertEquals(problem, failure.problem);
        assertEquals(problem.name(), failure.getMessage());
        assertNull(failure.getCause());
        return failure;
    }

    private static byte[] token(UUID id, String account, String kind) {
        String payload = JsonValues.object().put("device-id", id.toString()).put("auth0-userid", account).toString();
        return ("fixture." + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(UTF_8))
                + "." + kind).getBytes(UTF_8);
    }

    private static Reply ok(byte[] bytes) { return new Reply(200, null, bytes); }

    static final class Provider implements Exchange {
        final Map<String, byte[]> blobs = new LinkedHashMap<>();
        final List<String> reads = new ArrayList<>();
        String root;
        int generation = 7, registrations, sessions, rootReads;
        UUID device;
        Function<Request, Reply> intercept = request -> null;

        Provider() {
            var files = new LinkedHashMap<String, String>();
            files.put(DOC + ".content", """
                    {"formatVersion":2,"fileType":"notebook","pageCount":1,
                    "cPages":{"pages":[{"id":"%s","idx":{"value":"ba"}}]}}
                    """.formatted(PAGE));
            files.put(DOC + ".metadata", """
                    {"type":"DocumentType","visibleName":"Same title","parent":""}
                    """);
            files.put(DOC + "/" + PAGE + ".rm", "reMarkable .lines file, version=6          ");
            files.put(DOC + "/opaque.bin", "unrecognized");
            var index = new StringBuilder();
            long size = 0;
            for (var file : files.entrySet()) {
                byte[] bytes = file.getValue().getBytes(UTF_8);
                index.append(put(bytes)).append(":0:").append(file.getKey()).append(":0:").append(bytes.length).append('\n');
                size += bytes.length;
            }
            var item = put(("4\n0:" + DOC + ":4:" + size + "\n" + index).getBytes(UTF_8));
            // The other item deliberately cannot be fetched. Listing and downloading DOC must leave it alone.
            root = put(("4\n0:.:3:" + size + "\n" + item + ":0:" + DOC + ":4:" + size + "\n"
                    + "b".repeat(64) + ":0:" + OTHER + ":0:0\n" + "a".repeat(64) + ":0:future:0:0\n")
                    .getBytes(UTF_8));
        }

        String put(byte[] bytes) {
            String hash = JournalMarkdown.hash(bytes);
            blobs.put(hash, bytes);
            return hash;
        }

        @Override public Reply send(Request request) {
            assertTrue(RemarkableHttp.allowed(request));
            assertFalse(request.toString().contains("Bearer"));
            assertFalse(request.toString().contains(CODE));
            String url = request.url().toString();
            if (url.equals(AUTH + "device/new")) {
                registrations++;
                assertEquals("Bearer", request.authorization());
                var body = json(request.payload());
                assertEquals(CODE, body.path("code").textValue());
                assertEquals("browser-chrome", body.path("deviceDesc").textValue());
                device = UUID.fromString(body.path("deviceID").textValue());
                assertEquals(3, body.size());
            } else if (url.equals(AUTH + "user/new")) {
                sessions++;
                assertEquals("Bearer " + new String(token(device, SECRET, "device"), UTF_8), request.authorization());
                assertEquals(0, request.payload().length);
            } else {
                assertEquals(Method.GET, request.method());
                assertEquals("Bearer " + new String(token(device, SECRET, "session" + sessions), UTF_8),
                        request.authorization());
                if (url.equals(SYNC + "v4/root")) rootReads++;
                else reads.add(request.filename());
            }
            var override = intercept.apply(request);
            if (override != null) return override;
            if (url.equals(AUTH + "device/new")) return ok(token(device, SECRET, "device"));
            if (url.equals(AUTH + "user/new")) return ok(token(device, SECRET, "session" + sessions));
            if (url.equals(SYNC + "v4/root")) return ok(JsonValues.object().put("hash", root)
                    .put("generation", generation).put("schemaVersion", 4).toString().getBytes(UTF_8));
            var bytes = blobs.get(url.substring((SYNC + "v3/files/").length()));
            assertNotNull(bytes);
            return ok(bytes);
        }

        RemarkableCloud connected() { return connect(this, pair(this, CODE)); }
    }

    @Test void pairsOnceReusesDeviceAfterRestartAndReadsOnlyTheSelectedNotebook() {
        var provider = new Provider();
        var device = pair(provider, CODE);
        assertEquals(1, provider.registrations);
        assertEquals(1, provider.sessions);
        assertEquals(0, provider.rootReads);
        assertTrue(provider.reads.isEmpty());
        assertFalse(device.toString().contains(device.token()));
        assertFalse(JsonValues.MAPPER.valueToTree(device).has("token"));
        assertFalse(device.toString().contains(SECRET));
        var cloud = connect(provider, new Device(device.id(), device.account(), device.token()));
        var library = RemarkableLibrary.open(cloud);
        assertEquals(List.of(DOC, OTHER), library.ids());
        assertTrue(library.entries().containsKey("future"));
        assertThrows(UnsupportedOperationException.class, () -> library.entries().clear());
        var meta = library.metadata(DOC);
        assertEquals("Same title", meta.name());
        assertFalse(meta.deleted());
        var notebook = library.download(DOC, meta.revision());
        assertEquals(DOC, notebook.document());
        assertEquals(PAGE, notebook.pages().getFirst().id());
        assertEquals(ByteBuffer.wrap("unrecognized".getBytes(UTF_8)), notebook.member(DOC + "/opaque.bin"));
        assertTrue(provider.reads.stream().noneMatch(path -> path.startsWith(OTHER.toString())));
        assertEquals(1, provider.registrations);
        assertEquals(2, provider.sessions);
        expect(Problem.RECONNECT, () -> connect(provider, new Device(device.id(), "foreign", device.token())));
        expect(Problem.RECONNECT, () -> connect(provider, new Device(UUID.randomUUID(), device.account(), device.token())));
        assertEquals(2, provider.sessions);
    }

    @Test void refusesInvalidCodeAndDoesNotReplayAConsumedCodeOrLeakProviderResponses() {
        var provider = new Provider();
        expect(Problem.INVALID_CODE, () -> pair(provider, "invalid"));
        assertEquals(0, provider.registrations);
        provider.intercept = request -> new Reply(400, null, SECRET.getBytes(UTF_8));
        expect(Problem.INVALID_CODE, () -> pair(provider, CODE));
        assertEquals(1, provider.registrations);
        int[] sends = {0};
        expect(Problem.UNCERTAIN, () -> pair(request -> {
            sends[0]++;
            throw new IOException(SECRET);
        }, CODE));
        assertEquals(1, sends[0]);
        provider.intercept = request -> ok(token(UUID.randomUUID(), SECRET, "device"));
        expect(Problem.RECONNECT, () -> pair(provider, CODE));
        provider.intercept = request -> request.url().toString().endsWith("user/new")
                ? ok(token(provider.device, "another", "session")) : null;
        expect(Problem.RECONNECT, () -> pair(provider, CODE));
    }

    @Test void renewsAtMostOnceAndHonorsProviderBackoff() {
        var provider = new Provider();
        var cloud = provider.connected();
        provider.intercept = request -> provider.rootReads == 1 && request.method() == Method.GET
                ? new Reply(401, null, new byte[0]) : null;
        assertEquals(7, cloud.root().generation());
        assertEquals(3, provider.sessions);
        provider.intercept = request -> request.method() == Method.GET ? new Reply(401, null, new byte[0]) : null;
        expect(Problem.RECONNECT, cloud::root);
        assertEquals(4, provider.sessions);
        provider.intercept = request -> new Reply(429, "120", new byte[0]);
        assertTrue(expect(Problem.RATE_LIMITED, cloud::root).retrySeconds >= 120);
        assertEquals(4, provider.sessions);
        provider.intercept = request -> new Reply(302, null, new byte[0]);
        expect(Problem.UNAVAILABLE, cloud::root);
        provider.intercept = request -> new Reply(403, null, new byte[0]);
        expect(Problem.RECONNECT, cloud::root);
    }

    @Test void refusesPartialOrCorruptBodiesAndAChangedRootEvenWhenAnotherItemChanged() {
        var provider = new Provider();
        var cloud = provider.connected();
        var library = RemarkableLibrary.open(cloud);
        String revision = library.entries().get(DOC.toString()).hash();
        expect(Problem.STALE, () -> library.download(DOC, "stale"));
        expect(Problem.INCOMPLETE, () -> library.metadata(UUID.randomUUID()));
        assertEquals(List.of("root.docSchema"), provider.reads);
        for (var bad : List.of(new Reply(404, null, new byte[0]), new Reply(206, null, new byte[0]),
                ok(new byte[12]), ok(new byte[4096]))) {
            provider.intercept = request -> (DOC + "/opaque.bin").equals(request.filename()) ? bad : null;
            expect(Problem.INCOMPLETE, () -> library.download(DOC, revision));
        }
        provider.intercept = request -> null;
        provider.generation++;
        expect(Problem.STALE, () -> library.download(DOC, revision));
        provider.intercept = request -> {
            if ("root.docSchema".equals(request.filename())) provider.generation++;
            return null;
        };
        expect(Problem.STALE, () -> RemarkableLibrary.open(cloud));
    }

    @Test void checksBothIndexFormatsAndRejectsDuplicatesTruncationAndUnknownSchemas() {
        String a = "a".repeat(64), b = "b".repeat(64);
        String rows = b + ":0:b:0:1\n" + a + ":0:a:0:2\n";
        byte[] legacy = ("3\n" + rows).getBytes(UTF_8);
        String hash = JournalMarkdown.hash(java.util.HexFormat.of().parseHex(a + b));
        assertEquals(2, RemarkableLibrary.index(legacy, hash, ".", 2).size());
        expect(Problem.INCOMPLETE, () -> RemarkableLibrary.index(legacy, a, ".", 2));
        for (String text : List.of("4\n0:.:3:3\n" + rows, "4\n0:.:2:4\n" + rows,
                "4\n0:.:2:3\n" + rows.replace(":a:", ":b:"))) {
            byte[] bytes = text.getBytes(UTF_8);
            expect(Problem.INCOMPLETE, () -> RemarkableLibrary.index(bytes, JournalMarkdown.hash(bytes), ".", 3));
        }
        var provider = new Provider();
        var cloud = provider.connected();
        provider.intercept = request -> request.method() == Method.GET
                ? ok(("{\"hash\":\"" + hash + "\",\"schemaVersion\":5,\"generation\":1}").getBytes(UTF_8)) : null;
        expect(Problem.UNSUPPORTED, cloud::root);
    }

    @Test void permitsOnlyFileAndConditionalRootWritesAtExactSyncAddresses() {
        var hash = "b".repeat(64);
        var file = SYNC + "v3/files/" + hash;
        var body = JsonValues.object().put("generation", 4).put("hash", hash).put("broadcast", true);
        var data = "123456789".getBytes(UTF_8);
        var upload = new Request(Method.PUT, URI.create(file), "Bearer fixture", "root.docSchema", data, 4096);
        assertTrue(RemarkableHttp.allowed(upload));
        assertEquals("crc32c=4waSgw==", upload.checksum());
        assertTrue(RemarkableHttp.allowed(new Request(Method.PUT, URI.create(SYNC + "v3/root"),
                "Bearer fixture", null, body.toString().getBytes(UTF_8), 4096)));
        for (String url : List.of(file + "?x=1", file + "#id", file + "/", file.toUpperCase(java.util.Locale.ROOT),
                SYNC + "v3/root", SYNC + "v4/root", AUTH + "user/new", file.replace("https", "http"),
                file.replace(".com/", ".com.example.org/"), file.replace("/sync/", "/a/../sync/"))) {
            assertFalse(RemarkableHttp.allowed(new Request(Method.PUT, URI.create(url),
                    "Bearer fixture", upload.filename(), data, 4096)));
        }
        for (String name : List.of("", "  ", "test\r\nbad", "a".repeat(513))) {
            assertFalse(RemarkableHttp.allowed(new Request(Method.PUT, URI.create(file), "Bearer fixture", name, data, 4096)));
        }
        for (var invalid : List.of(body.deepCopy().put("generation", -1), body.deepCopy().put("hash", "short"),
                body.deepCopy().put("force", true), body.deepCopy().without("generation"))) {
            assertFalse(RemarkableHttp.allowed(new Request(Method.PUT, URI.create(SYNC + "v3/root"),
                    "Bearer fixture", null, invalid.toString().getBytes(UTF_8), 4096)));
        }
    }

    @Test void liveTransportBlocksMalformedRequestsAndUnrecognizedDestinationsBeforeOpeningSockets() {
        var live = new RemarkableHttp();
        for (String url : List.of(SYNC + "v3/root", SYNC + "v3/files/" + "b".repeat(64),
                AUTH + "device/new", "https://example.org/")) {
            var put = new Request(Method.PUT, URI.create(url), SECRET, null, new byte[0], 0);
            expect(Problem.UNSAFE, () -> live.send(put));
        }
        for (String url : List.of("http://eu.tectonic.remarkable.com/sync/v4/root",
                SYNC + "v4/root?other", SYNC + "v3/files/../root", "https://example.org/")) {
            var get = new Request(Method.GET, URI.create(url), SECRET, null, null, 0);
            expect(Problem.UNSAFE, () -> live.send(get));
        }
    }
}
