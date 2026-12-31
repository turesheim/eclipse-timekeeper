package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableCloud.*;
import static net.resheim.timekeeper.server.RemarkablePublication.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32C;
import java.util.zip.ZipInputStream;

import com.fasterxml.jackson.databind.node.ObjectNode;

/** Test-only HTTP exchange for packaged classes. No operator credentials or external URLs. */
public final class CloudProbe {
    private static final URI LOCAL = URI.create("http://127.0.0.1:3000");
    private static final UUID DOC = UUID.fromString("0a8a9f8a-ecc1-40d3-afa0-295ab7480725");
    private static final UUID OTHER = UUID.randomUUID();
    private static final String KEY = UUID.randomUUID().toString();
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build();

    static void check(boolean ok, String step) {
        if (!ok) throw new AssertionError(step);
    }

    private static HttpRequest.Builder request(String path) {
        var address = LOCAL.resolve(path);
        check(LOCAL.getAuthority().equals(address.getAuthority()) && "http".equals(address.getScheme()), "Non-local request");
        return HttpRequest.newBuilder(address).timeout(Duration.ofSeconds(10)).header("User-Agent", "Dagsverk");
    }

    private static HttpResponse<byte[]> send(HttpRequest.Builder builder) throws IOException {
        try {
            return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted");
        }
    }

    private static byte[] ok(HttpRequest.Builder builder, String operation) throws IOException {
        var response = send(builder);
        check(response.statusCode() == 200, operation + " HTTP " + response.statusCode());
        return response.body();
    }

    private static final class Server implements AutoCloseable {
        private final Process process;

        Server() throws Exception {
            var builder = new ProcessBuilder("/rmfakecloud").redirectError(ProcessBuilder.Redirect.DISCARD)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD);
            builder.environment().clear();
            builder.environment().putAll(Map.of("DATADIR", "/tmp/data", "JWT_SECRET_KEY", KEY, "LOGLEVEL", "error",
                    "PORT", "3000", "STORAGE_URL", LOCAL.toString(), "GOMAXPROCS", "2", "HASH_SCHEMA_VERSION", "3"));
            process = builder.start();
            for (int i = 0; i < 100 && process.isAlive(); i++) {
                try {
                    if (send(request("/health")).statusCode() == 200) return;
                } catch (IOException starting) {
                    // Wait only for the health endpoint. Never retry an exchange.
                }
                Thread.sleep(100);
            }
            close();
            throw new IOException("rmfakecloud did not become ready");
        }

        String code() throws IOException {
            var credentials = JsonValues.object().put("email", "compatibility@example.invalid").put("password", PASSWORD);
            return pairingCode(credentials.toString());
        }

        @Override public void close() throws Exception {
            process.destroy();
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor();
        }
    }

    private static String pairingCode(String credentials) throws IOException {
        var login = send(request("/ui/api/login").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(credentials)));
        check(login.statusCode() == 200, "Synthetic user login HTTP " + login.statusCode());
        String cookie = login.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0];
        return JsonValues.parse(new String(ok(request("/ui/api/newcode").header("Cookie", cookie), "New code"), UTF_8)).asText();
    }

    private static class Local implements Exchange {
        private String session;
        private final Set<String> reads = new HashSet<>();
        private final Set<String> uploaded = new HashSet<>();

        @Override public Reply send(Request original) throws IOException {
            check(RemarkableHttp.allowed(original), "Unexpected request on the production read path");
            var local = request(original.url().getPath()).header("Authorization", original.authorization());
            if (original.filename() != null) {
                local.header("rm-filename", original.filename());
                reads.add(original.filename());
            }
            if (original.method() == Method.POST) local.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(original.payload()));
            var response = CloudProbe.send(local);
            if (original.url().getPath().endsWith("/user/new") && response.statusCode() == 200)
                session = new String(response.body(), UTF_8).strip();
            return new Reply(response.statusCode(), response.headers().firstValue("Retry-After").orElse(null), response.body());
        }

        // Prepare the synthetic baseline independently of the server's selected-document writer.
        private void upload(String hash, String filename, byte[] bytes) throws IOException {
            if (!uploaded.add(hash)) return;
            var crc = new CRC32C();
            crc.update(bytes);
            var checksum = ByteBuffer.allocate(4).putInt((int) crc.getValue()).array();
            ok(request("/sync/v3/files/" + hash).header("Authorization", "Bearer " + session)
                    .header("rm-filename", filename).header("x-goog-hash", "crc32c=" + Base64.getEncoder().encodeToString(checksum))
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)), "Fixture blob");
        }

        private Reference index(String name, Map<String, Reference> files) throws IOException {
            var body = new StringBuilder("3\n");
            var hashes = new ByteArrayOutputStream();
            long bytes = 0;
            for (var item : new TreeMap<>(files).entrySet()) {
                var ref = item.getValue();
                hashes.writeBytes(HexFormat.of().parseHex(ref.hash));
                body.append(ref.hash).append(ref.children == 0 ? ":0:" : ":80000000:").append(item.getKey())
                        .append(':').append(ref.children).append(':').append(ref.size).append('\n');
                bytes += ref.size;
            }
            String hash = JournalMarkdown.hash(hashes.toByteArray());
            upload(hash, name + ".docSchema", body.toString().getBytes(UTF_8));
            return new Reference(hash, files.size(), bytes);
        }

        private Reference notebook(String name) throws IOException {
            var files = new TreeMap<String, Reference>();
            for (var member : members(name).entrySet()) {
                var bytes = member.getValue();
                String hash = JournalMarkdown.hash(bytes);
                upload(hash, member.getKey(), bytes);
                files.put(member.getKey(), new Reference(hash, 0, bytes.length));
            }
            return index(DOC.toString(), files);
        }

        private Reference unrelated() throws IOException {
            var bytes = JsonValues.object().put("type", "CollectionType").put("visibleName", "Unselected")
                    .put("parent", "").toString().getBytes(UTF_8);
            String hash = JournalMarkdown.hash(bytes);
            String name = OTHER + ".metadata";
            upload(hash, name, bytes);
            return index(OTHER.toString(), Map.of(name, new Reference(hash, 0, bytes.length)));
        }

        String candidate(String name, Reference other) throws IOException {
            return index("root", Map.of(DOC.toString(), notebook(name), OTHER.toString(), other)).hash;
        }

        private static Map<String, Reference> references(Map<String, RemarkableLibrary.Entry> entries) {
            var result = new TreeMap<String, Reference>();
            entries.forEach((name, entry) -> {
                check(entry.kind() == (entry.children() == 0 ? 0 : 80_000_000), "Unexpected fixture schema");
                result.put(name, new Reference(entry.hash(), entry.children(), entry.size()));
            });
            return result;
        }

        /** A synthetic peer supplies exactly one test page. An unrecognized page must never pass the real writer. */
        void fixturePage(RemarkableLibrary base, UUID id, String page, byte[] expected, byte[] replacement)
                throws IOException {
            check(this instanceof Writer && Files.isRegularFile(Path.of("/web/instance_panel.mjs"))
                    && base.root().schema() == 3 && page.startsWith(id + "/") && page.endsWith(".rm"),
                    "Expected the disposable Desktop fixture");
            fixtureMember(base, id, page, expected, replacement);
        }

        /** Change only the parent in the disposable peer's metadata. Leave the notebook itself intact. */
        void trashTrip(RemarkableLibrary base, RemarkableNotebook trip, String folder) throws IOException {
            var id = trip.document();
            String name = id + ".metadata";
            var expected = RemarkableReview.bytes(trip.member(name));
            var metadata = JsonValues.MAPPER.readValue(expected, ObjectNode.class);
            check(this instanceof Writer && Files.isRegularFile(Path.of("/web/check_panel.mjs"))
                    && base.root().schema() == 3 && metadata.path("parent").asText().equals(folder)
                    && metadata.path("visibleName").asText().equals("Trip log"), "Expected the disposable Trip log");
            metadata.put("parent", "trash");
            fixtureMember(base, id, name, expected, JsonValues.MAPPER.writeValueAsBytes(metadata));
        }

        private void fixtureMember(RemarkableLibrary base, UUID id, String name, byte[] expected, byte[] replacement)
                throws IOException {
            var files = references(base.files(id, true));
            check(files.get(name).hash.equals(JournalMarkdown.hash(expected)), "The peer file changed");
            var root = references(base.entries());
            String hash = JournalMarkdown.hash(replacement);
            upload(hash, name, replacement);
            files.put(name, new Reference(hash, 0, replacement.length));
            root.put(id.toString(), index(id.toString(), files));
            var candidate = index("root", root);
            base.checkCurrent();
            check(publish(candidate.hash, base.root().generation()) == 200, "Peer fixture publication failed");
        }

        int publish(String hash, long generation) throws IOException {
            var body = JsonValues.object().put("generation", generation).put("hash", hash).put("broadcast", true);
            return CloudProbe.send(request("/sync/v3/root").header("Authorization", "Bearer " + session)
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(body.toString()))).statusCode();
        }
    }

    private record Reference(String hash, int children, long size) {}

    /** Only instantiated for the separate, disposable server. Deliberately lose one accepted root response. */
    static final class Writer extends Local implements PeriodicExchange {
        boolean lose;
        Runnable afterRootUpload = () -> {};
        Runnable afterAcceptance = () -> {};
        volatile int mutations;
        volatile int uploads;
        @Override public Reply send(Request original) throws IOException {
            if (original.method() != Method.PUT) return super.send(original);
            check(RemarkableHttp.allowed(original), "Publication did not pass the HTTPS request checks");
            var endpoint = original.url().toString();
            var local = request(original.url().getPath()).header("Authorization", original.authorization());
            boolean root = original.filename() == null;
            if (root) {
                check(endpoint.equals(SYNC + "v3/root"), "Unexpected root request");
                local.header("Content-Type", "application/json");
                mutations++;
            } else {
                check(endpoint.startsWith(SYNC) && endpoint.substring(SYNC.length()).matches("v3/files/[0-9a-f]{64}"),
                        "Unexpected file request");
                local.header("rm-filename", original.filename()).header("x-goog-hash", original.checksum());
                uploads++;
            }
            var result = CloudProbe.send(local.PUT(HttpRequest.BodyPublishers.ofByteArray(original.payload())));
            if ("root.docSchema".equals(original.filename()) && result.statusCode() / 100 == 2) afterRootUpload.run();
            if (root && result.statusCode() == 200) {
                afterAcceptance.run();
                if (lose) throw new IOException("Accepted response discarded");
            }
            return new Reply(result.statusCode(), null, result.body());
        }
    }

    static final class Lease implements Guard {
        private final Target target;
        Receipt saved;
        Lease(Target target) { this.target = target; }
        @Override public boolean active(Target expected) { return target.equals(expected) && saved == null; }
        @Override public boolean sending(Receipt receipt) {
            check(active(receipt.target()), "Attempted to reuse a sent operation");
            saved = receipt;
            return true;
        }
    }

    private static Target target(RemarkableLibrary base, UUID id, UUID local) {
        var entry = base.entries().get(id.toString());
        return new Target("test", base.account(), local, id, UUID.randomUUID(), base.root(),
                entry == null ? null : entry.hash());
    }

    private static void writeThroughAdapter(Device device, Reference other, RemarkableSource.Identity note,
            RemarkableNotebook book, byte[] before, ByteBuffer ink) throws Exception {
        var client = new Writer();
        var cloud = connect(client, device);
        var base = RemarkableLibrary.open(cloud);
        var change = target(base, DOC, note.entry());
        var source = new String(before, UTF_8).replace("Tredje avsnitt.", "Siste avsnitt.").getBytes(UTF_8);
        var map = RemarkableText.read(book).bind(note, before);
        var edited = RemarkableTextEdit.propose(book, note, before, map, source, change.operation()).orElseThrow();
        var plan = notebook(base, change, edited).orElseThrow();
        var lease = new Lease(change);
        client.lose = true;
        expect(Problem.UNCERTAIN, () -> plan.send(lease));
        check(client.mutations == 1, "Unexpected retry after lost response");
        var saved = JsonValues.MAPPER.writeValueAsBytes(lease.saved);
        var receipt = JsonValues.MAPPER.readValue(saved, Receipt.class);
        var restarted = new Writer();
        var next = connect(restarted, device);
        var fresh = RemarkableLibrary.open(next);
        check(observe(fresh, receipt) == Outcome.CONFIRMED, "Lost acknowledgement not reconciled");
        var result = fresh.download(DOC, receipt.itemHash());
        check(ink.equals(preview(result)), "Ink or image changed");
        check(java.util.Arrays.equals(source, RemarkableText.read(result).patch(note, before, map).orElseThrow()),
                "Retained typed edit changed");
        for (String name : edited.memberNames())
            check(result.member(name).equals(edited.member(name)), "Proposed member differs from readback");
        check(restarted.mutations == 0, "Recovery repeated a mutation");
        System.out.println("PASS packaged text edit, guarded upload, lost response, new client and exact readback");

        UUID folderId = UUID.randomUUID();
        var directory = target(fresh, folderId, UUID.randomUUID());
        var create = folder(fresh, directory, null, "Dagsverk", 123);
        create.send(new Lease(directory));
        var inventory = RemarkableLibrary.open(next);
        check(observe(inventory, create.receipt()) == Outcome.CONFIRMED, "Folder creation");
        var draft = target(inventory, UUID.randomUUID(), UUID.randomUUID());
        var added = new RemarkableSource.Identity(draft.owner(), draft.local(), draft.item());
        var markdown = "\ufeff---\r\nprivate: true\r\n---\r\n- [x] [[Øya]] 🫐\r\n".getBytes(UTF_8);
        var created = RemarkableNewNotebook.create(added, UUID.randomUUID(), draft.operation(), folderId,
                "Workshop", 456, markdown);
        var publication = notebook(inventory, draft, created).orElseThrow();
        publication.send(new Lease(draft));
        var after = RemarkableLibrary.open(next);
        check(observe(after, publication.receipt()) == Outcome.CONFIRMED, "Notebook creation");
        check(after.metadata(draft.item()).parent().equals(folderId.toString()), "Wrong folder");
        var newNote = after.download(draft.item(), publication.receipt().itemHash());
        RemarkableText.read(newNote).bind(added, markdown);
        check(other.hash.equals(after.entries().get(OTHER.toString()).hash()), "Unrelated item lost");
        check(observe(after, receipt) == Outcome.CONFIRMED, "Unrelated root update hid the earlier edit");
        System.out.println("PASS packaged folder and notebook creation with retained unrelated items");

        var subfolder = target(after, UUID.randomUUID(), UUID.randomUUID());
        folder(after, subfolder, folderId, "Studio", 789).send(new Lease(subfolder));
        var withFolder = RemarkableLibrary.open(next);
        var moveTarget = target(withFolder, draft.item(), draft.local());
        var destination = new RemarkableMove(folderId, Set.of(folderId, subfolder.item()), subfolder.item(),
                "Moved 🫐", 1000);
        var moved = move(withFolder, moveTarget, destination).orElseThrow();
        moved.send(new Lease(moveTarget));
        var latest = RemarkableLibrary.open(next);
        check(observe(latest, moved.receipt()) == Outcome.CONFIRMED, "Move readback");
        var relocated = latest.metadata(draft.item());
        check(relocated.name().equals(destination.title()) && relocated.parent().equals(destination.parent().toString()),
                "Unexpected destination");
        var same = latest.download(draft.item(), relocated.revision());
        for (String member : newNote.memberNames())
            if (!member.endsWith(".metadata")) check(same.member(member).equals(newNote.member(member)), "Move changed member");
        check(other.hash.equals(latest.entries().get(OTHER.toString()).hash()), "Unrelated item lost after move");
        for (var reader : new Local[]{client, restarted})
            check(reader.reads.stream().noneMatch(name -> name.startsWith(OTHER.toString())), "Unselected download");
        System.out.println("PASS mapped move and rename kept notebook identity, scene bytes and unrelated root entry");
    }

    private static Map<String, byte[]> members(String name) throws IOException {
        var files = new TreeMap<String, byte[]>();
        try (var zip = new ZipInputStream(Files.newInputStream(Path.of("/notebook", name + ".rmdoc")))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry())
                files.put(entry.getName(), zip.readAllBytes());
        }
        return files;
    }

    static RemarkableNotebook copyForImport(UUID notebook, UUID parent) throws IOException {
        return copyForImport(members("original"), notebook, parent);
    }

    static RemarkableNotebook copyFromSeed(RemarkableLibrary library, UUID notebook, UUID parent) throws IOException {
        var seeded = library.download(DOC, library.metadata(DOC).revision());
        var original = new TreeMap<String, byte[]>();
        for (var key : seeded.memberNames()) original.put(key, RemarkableReview.bytes(seeded.member(key)));
        return copyForImport(original, notebook, parent);
    }

    private static RemarkableNotebook copyForImport(Map<String, byte[]> source, UUID notebook, UUID parent) throws IOException {
        var files = new TreeMap<String, byte[]>();
        for (var member : source.entrySet()) {
            check(member.getKey().startsWith(DOC.toString()), "Unexpected fixture namespace");
            var bytes = member.getValue();
            if (member.getKey().equals(DOC + ".metadata")) {
                var metadata = JsonValues.object().put("type", "DocumentType").put("visibleName", "Ink and images")
                        .put("parent", parent.toString()).put("lastModified", "1001");
                bytes = JsonValues.MAPPER.writeValueAsBytes(metadata);
            }
            files.put(notebook + member.getKey().substring(DOC.toString().length()), bytes);
        }
        return RemarkableNotebook.assemble(files);
    }

    private static RemarkableNotebook verify(RemarkableLibrary library, Reference other, String name) throws IOException {
        check(library.root().schema() == 3 && library.ids().size() == 2, "Inventory");
        check(other.hash.equals(library.entries().get(OTHER.toString()).hash()), "Unrelated root changed");
        var metadata = library.metadata(DOC);
        var book = library.download(DOC, metadata.revision());
        for (var member : members(name).entrySet())
            check(book.member(member.getKey()).equals(ByteBuffer.wrap(member.getValue())), "Member mismatch");
        check(book.pages().size() == 1 && book.pages().getFirst().strokeRecords() == 1, "Stroke retention");
        return book;
    }

    private static ByteBuffer preview(RemarkableNotebook notebook) throws IOException {
        var panels = RemarkablePreview.render(notebook, notebook.pages().getFirst().id());
        int images = Files.exists(Path.of("/notebook/foto.png")) ? 2 : 0;
        check(panels.size() == 1 && panels.getFirst().images() == images, "Image retention");
        return panels.getFirst().png();
    }

    private static void expect(Problem expected, Runnable work) {
        try {
            work.run();
            throw new AssertionError("Expected " + expected);
        } catch (Failure failure) {
            check(failure.problem == expected, "Unexpected failure " + failure.problem);
        }
    }

    private static void persistent(boolean seed) throws IOException {
        var client = new Local();
        Path saved = Path.of("/device/fixture.json");
        Device device;
        if (Files.exists(saved)) {
            var value = json(Files.readAllBytes(saved));
            device = new Device(UUID.fromString(value.path("id").asText()), value.path("account").asText(),
                    value.path("token").asText());
            System.out.println("Using existing synthetic client");
        } else {
            device = pair(client, pairingCode(Files.readString(Path.of("/login.json"))));
            var value = JsonValues.object().put("id", device.id().toString()).put("account", device.account())
                    .put("token", device.token());
            Files.writeString(saved, value.toString(), StandardOpenOption.CREATE_NEW);
            System.out.println("Paired a synthetic client");
        }
        var cloud = connect(client, device);
        if (seed) {
            // Only an explicit seed invocation may initialize the exact v0.0.34 empty root.
            try {
                cloud.root();
                throw new AssertionError("Refusing to seed an existing root. Use --persistent.");
            } catch (Failure failure) {
                if (failure.problem != Problem.UNSUPPORTED) throw failure;
            }
            var empty = json(ok(request("/sync/v4/root").header("Authorization", "Bearer " + client.session), "Fresh root"));
            check(empty.equals(JsonValues.object().put("generation", 0).put("schemaVersion", 3)),
                    "Refusing to seed an unrecognized root");
            var other = client.unrelated();
            check(client.publish(client.candidate("original", other), 0) == 200, "Seed refused");
            verify(RemarkableLibrary.open(cloud), other, "original");
            System.out.println("PASS initialized empty test account and verified all fixture members");
        }
        var library = RemarkableLibrary.open(cloud);
        var metadata = library.metadata(DOC);
        var book = library.download(DOC, metadata.revision());
        var page = book.pages().getFirst();
        var panels = RemarkablePreview.render(book, page.id());
        check(RemarkableText.read(book).initialSource(new RemarkableSource.Identity("test", UUID.randomUUID(), DOC))
                .isPresent() && page.strokeRecords() > 0 && !panels.isEmpty(), "Expected synthetic text and ink");
        System.out.println("PASS session, index, selected native notebook, text, ink and "
                + panels.getFirst().images() + " placed images");
    }

    static void checkLoopback() throws IOException {
        for (var nic : NetworkInterface.networkInterfaces().toList())
            check(nic.isLoopback(), "Test requires an isolated loopback-only network");
    }

    public static void main(String[] args) throws Exception {
        checkLoopback();
        if (args.length > 0) {
            check(args.length == 1 && Set.of("seed", "check").contains(args[0]), "Unknown mode");
            persistent(args[0].equals("seed"));
            return;
        }
        Files.createDirectory(Path.of("/tmp/data"));
        var first = new Local();
        var second = new Local();
        var identity = new RemarkableSource.Identity("test", UUID.randomUUID(), DOC);
        Device device;
        Reference other;
        String accepted;
        byte[] original;
        ByteBuffer ink;
        RemarkableSource.Baseline base;
        try (var service = new Server()) {
            var code = service.code();
            device = pair(first, code);
            expect(Problem.INVALID_CODE, () -> pair(first, code));
            var peer = pair(second, service.code());
            check(device.account().equals(peer.account()) && !device.id().equals(peer.id()), "Account correlation");
            System.out.println("PASS two distinct devices paired, reused code rejected");
            var a = connect(first, device);
            var b = connect(second, peer);
            expect(Problem.UNSUPPORTED, a::root);
            other = first.unrelated();
            check(first.publish(first.candidate("original", other), 0) == 200, "Initial publication");
            var initial = RemarkableLibrary.open(a);
            var stale = RemarkableLibrary.open(b);
            check(initial.root().equals(stale.root()), "Initial observations differ");
            var book = verify(initial, other, "original");
            ink = preview(book);
            var text = RemarkableText.read(book);
            original = text.initialSource(identity).orElseThrow();
            base = text.bind(identity, original);
            check(new String(original, UTF_8).contains("Første avsnitt."), "Missing native text");
            System.out.println("PASS selected notebook downloaded with exact members and native text");
            accepted = first.candidate("java-1", other);
            first.publish(accepted, initial.root().generation()); // Deliberately discard the result.
            check(second.publish(second.candidate("java-2", other), stale.root().generation()) == 412, "Stale write accepted");
            expect(Problem.STALE, () -> stale.download(DOC, stale.entries().get(DOC.toString()).hash()));
            System.out.println("PASS stale root rejected by rmfakecloud and stale download rejected by Dagsverk");
        }
        try (var restarted = new Server()) {
            var cloud = connect(first, device);
            var current = RemarkableLibrary.open(cloud);
            check(accepted.equals(current.root().hash()), "Unconfirmed operation after restart");
            var one = verify(current, other, "java-1");
            var changed = RemarkableText.read(one).patch(identity, original, base).orElseThrow();
            check(new String(changed, UTF_8).contains("Midtre avsnitt.") && ink.equals(preview(one)), "First edit");
            var next = RemarkableText.read(one).bind(identity, changed);
            check(first.publish(first.candidate("java-2", other), current.root().generation()) == 200, "Second publication");
            var two = verify(RemarkableLibrary.open(cloud), other, "java-2");
            var finalText = RemarkableText.read(two).patch(identity, changed, next).orElseThrow();
            check(new String(finalText, UTF_8).contains("Tredje avsnitt.") && ink.equals(preview(two)), "Second edit");
            for (var client : new Local[]{first, second})
                check(client.reads.stream().noneMatch(name -> name.startsWith(OTHER.toString())), "Unselected download");
            System.out.println("PASS session renewal after server restart, readback, two edits, stable ink and unrelated entry");
            writeThroughAdapter(device, other, identity, two, finalText, ink);
            WorkerProbe.run(device, pair(new Local(), restarted.code()));
        }
    }
}
