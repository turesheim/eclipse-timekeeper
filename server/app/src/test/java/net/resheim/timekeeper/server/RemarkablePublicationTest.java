package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableCloud.*;
import static net.resheim.timekeeper.server.RemarkablePublication.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** The writer is exercised through an in-memory service. Production refuses PUT even to the known hosts. */
class RemarkablePublicationTest {
    private static final UUID FOLDER = UUID.randomUUID(), DOC = UUID.randomUUID(), OTHER = UUID.randomUUID();
    private static final String UNRELATED = "b".repeat(64);
    private static final byte[] SOURCE = "Første 🐦\nSame\nSame".getBytes(UTF_8);
    private final RemarkableSource.Identity note = new RemarkableSource.Identity("a", UUID.randomUUID(), DOC);
    private final Service service = new Service();
    private final Device device = pair(service, "abcdefgh");

    static class Service implements PublicationExchange {
        final RemarkableCloudTest.Provider reads = new RemarkableCloudTest.Provider();
        final List<String> puts = new ArrayList<>();
        String root = JournalMarkdown.hash(HexFormat.of().parseHex(UNRELATED));
        int generation = 1, schema = 3;
        boolean lose;
        Function<Request, Reply> intercept = request -> null;

        Service() {
            reads.blobs.put(root, ("3\n" + UNRELATED + ":80000000:" + OTHER + ":1:4\n").getBytes(UTF_8));
            reads.intercept = request -> {
                if (request.url().toString().equals(SYNC + "v3/files/" + UNRELATED))
                    return new Reply(404, null, new byte[0]);
                if (!request.url().toString().equals(SYNC + "v4/root")) return null;
                return new Reply(200, null, JsonValues.object().put("schemaVersion", schema).put("generation", generation)
                        .put("hash", root).toString().getBytes(UTF_8));
            };
        }

        void versionFour() {
            schema = 4;
            root = reads.put(("4\n0:.:2:4\n" + UNRELATED + ":0:" + OTHER + ":1:4\n"
                    + "c".repeat(64) + ":0:opaque:0:0\n").getBytes(UTF_8));
        }

        @Override public Reply send(Request request) throws IOException {
            if (request.method() != Method.PUT) return reads.send(request);
            assertFalse(RemarkableHttp.allowed(request));
            assertFalse(request.toString().contains("Bearer"));
            var name = request.filename();
            puts.add(name == null ? "root" : name);
            var override = intercept.apply(request);
            if (override != null) return override;
            var url = request.url().toString();
            if (name != null) {
                assertTrue(url.startsWith(SYNC + "v3/files/"));
                String hash = url.substring((SYNC + "v3/files/").length());
                if (schema == 4 || !name.endsWith(".docSchema")) assertEquals(JournalMarkdown.hash(request.payload()), hash);
                assertTrue(request.checksum().startsWith("crc32c="));
                var prior = reads.blobs.putIfAbsent(hash, request.payload());
                if (prior != null) assertArrayEquals(prior, request.payload());
            } else {
                assertEquals(SYNC + "v3/root", url);
                var update = json(request.payload());
                if (update.path("generation").asLong() != generation) return new Reply(412, null, new byte[0]);
                root = update.path("hash").asText();
                assertTrue(reads.blobs.containsKey(root));
                generation++;
                if (lose) throw new IOException("lost after acceptance");
            }
            return new Reply(200, null, new byte[0]);
        }
    }

    private static class Lease implements Guard {
        Receipt saved;
        boolean allowed = true;
        @Override public boolean active(Target target) { return allowed; }
        @Override public boolean sending(Receipt receipt) {
            assertNull(saved);
            saved = receipt;
            return allowed;
        }
    }

    private RemarkableLibrary open() { return RemarkableLibrary.open(connect(service, device)); }

    private Target target(RemarkableLibrary pinned, UUID id, String revision) {
        return new Target(note.owner(), pinned.account(), note.entry(), id, UUID.randomUUID(), pinned.root(), revision);
    }

    private static void fails(Problem problem, Executable operation) {
        var failure = assertThrows(Failure.class, operation);
        assertEquals(problem, failure.problem);
        assertNull(failure.getCause());
    }

    private RemarkableLibrary setup() {
        var base = open();
        var plan = folder(base, target(base, FOLDER, null), null, "Dagsverk", 1);
        var lease = new Lease();
        plan.send(lease);
        var fresh = open();
        assertEquals(Outcome.CONFIRMED, observe(fresh, lease.saved));
        assertEquals("CollectionType", fresh.metadata(FOLDER).type());
        return fresh;
    }

    private RemarkableNotebook create() throws IOException {
        return RemarkableNewNotebook.create(note, UUID.randomUUID(), UUID.randomUUID(), FOLDER, "Same", 5, SOURCE);
    }

    @Test void stagesEveryMemberThenRecoversALostResponseAfterRestartAndPatchesOnlyTheScene() throws Exception {
        recoverAndEdit();
    }

    @Test void schemaFourUsesExactBytesAndPreservesUnrelatedAndOpaqueEntriesAcrossAnEdit() throws Exception {
        service.versionFour();
        recoverAndEdit();
        var library = open();
        var root = new String(service.reads.blobs.get(service.root), UTF_8);
        var entries = library.entries();
        assertTrue(root.startsWith("4\n0:.:4:" + entries.values().stream().mapToLong(RemarkableLibrary.Entry::size).sum() + "\n"));
        assertTrue(root.contains("c".repeat(64) + ":0:opaque:0:0\n"));
        assertFalse(root.contains(":80000000:"));
        var entry = entries.get(DOC.toString());
        var item = new String(service.reads.blobs.get(entry.hash()), UTF_8);
        assertTrue(item.startsWith("4\n0:" + DOC + ":4:" + entry.size() + "\n"));
    }

    @Test void schemaFourCannotAcknowledgeADifferentManifestOrAFormatSwitch() throws Exception {
        service.versionFour();
        var base = setup();
        var book = create();
        var plan = notebook(base, target(base, DOC, null), book).orElseThrow();
        var receipt = plan.receipt();
        var prepared = RemarkableCopy.prepare(note, SOURCE, book);
        assertTrue(prepared.matches(note, receipt.itemHash(), receipt.manifest()));
        assertFalse(prepared.matches(note, receipt.itemHash(), fingerprint(book).legacyManifest()));
        plan.send(new Lease());
        var other = new Receipt(receipt.target(), receipt.itemHash(), UNRELATED, receipt.rootHash());
        assertEquals(Outcome.DIVERGED, observe(open(), other));
        service.schema = 3;
        fails(Problem.UNSUPPORTED, () -> observe(open(), receipt));
    }

    @Test void schemaFourRejectsAggregateOverflowBeforeAnyUpload() {
        service.versionFour();
        service.root = service.reads.put(("4\n0:.:1:" + Long.MAX_VALUE + "\n" + UNRELATED
                + ":0:" + OTHER + ":1:" + Long.MAX_VALUE + "\n").getBytes(UTF_8));
        var base = open();
        fails(Problem.UNSUPPORTED, () -> folder(base, target(base, FOLDER, null), null, "Dagsverk", 1));
        assertTrue(service.puts.isEmpty());
    }

    private void recoverAndEdit() throws Exception {
        var base = setup();
        var plan = notebook(base, target(base, DOC, null), create()).orElseThrow();
        service.puts.clear();
        var guard = new Lease();
        assertEquals(Outcome.UNRESOLVED, observe(base, plan.receipt()));
        service.lose = true;
        fails(Problem.UNCERTAIN, () -> plan.send(guard));
        assertEquals(7, service.puts.size());
        assertEquals(List.of(DOC + ".docSchema", "root.docSchema", "root"), service.puts.subList(4, 7));
        fails(Problem.UNCERTAIN, () -> plan.send(guard));
        assertEquals(7, service.puts.size());
        var stored = JsonValues.MAPPER.writeValueAsBytes(guard.saved);
        assertFalse(new String(stored, UTF_8).contains(device.token()));
        assertFalse(new String(stored, UTF_8).contains("Første"));
        var receipt = JsonValues.MAPPER.readValue(stored, Receipt.class);
        service.lose = false;
        var fresh = open();
        assertEquals(Outcome.CONFIRMED, observe(fresh, receipt));
        var book = fresh.download(DOC, receipt.itemHash());
        var update = target(fresh, DOC, receipt.itemHash());
        assertTrue(notebook(fresh, update, book).isEmpty());
        byte[] changed = "Andre 🐦\nSame\nSame".getBytes(UTF_8);
        var baseline = RemarkableText.read(book).bind(note, SOURCE);
        var edited = RemarkableTextEdit.propose(book, note, SOURCE, baseline, changed, update.operation()).orElseThrow();
        var patch = notebook(fresh, update, edited).orElseThrow();
        service.puts.clear();
        patch.send(new Lease());
        assertEquals(List.of(DOC + "/" + book.pages().getFirst().id() + ".rm", DOC + ".docSchema",
                "root.docSchema", "root"), service.puts);
        var after = open();
        assertEquals(Outcome.CONFIRMED, observe(after, patch.receipt()));
        assertEquals(Outcome.DIVERGED, observe(after, receipt));
        var last = after.download(DOC, patch.receipt().itemHash());
        assertArrayEquals(changed, RemarkableText.read(last).patch(note, SOURCE, baseline).orElseThrow());
        assertEquals(UNRELATED, after.entries().get(OTHER.toString()).hash());
        assertTrue(service.reads.reads.stream().noneMatch(name -> name.startsWith(OTHER.toString())));
        fails(Problem.STALE, () -> notebook(after, update, edited));
        fails(Problem.STALE, () -> notebook(after, target(after, DOC, receipt.itemHash()), edited));
        fails(Problem.STALE, () -> notebook(after, target(after, DOC, null), edited));
    }

    @Test void refusesForeignAccountsUnselectedDestinationsAndRevokedLeasesBeforeDispatch() throws Exception {
        var base = setup();
        service.puts.clear();
        var fresh = create();
        var foreign = new Target("b", "0".repeat(64), note.entry(), DOC, UUID.randomUUID(), base.root(), null);
        fails(Problem.UNSAFE, () -> notebook(base, foreign, fresh));
        fails(Problem.UNSAFE, () -> notebook(base, target(base, UUID.randomUUID(), null), fresh));
        fails(Problem.UNSAFE, () -> folder(base, target(base, DOC, null), null, "Other", 0));
        var plan = notebook(base, target(base, DOC, null), fresh).orElseThrow();
        var lease = new Lease();
        lease.allowed = false;
        fails(Problem.STALE, () -> plan.send(lease));
        assertTrue(service.puts.isEmpty());
        assertNull(lease.saved);
        fails(Problem.STALE, () -> plan.send(new Lease() {
            @Override public boolean sending(Receipt ignored) { return false; }
        }));
        assertFalse(service.puts.contains("root"));
        assertFalse(open().ids().contains(DOC));
    }

    @Test void validatesTheActualMembersAfterAnUnrelatedRootChange() throws Exception {
        var base = setup();
        var plan = notebook(base, target(base, DOC, null), create()).orElseThrow();
        plan.send(new Lease());
        var later = open();
        folder(later, target(later, UUID.randomUUID(), null), FOLDER, "Same", 6).send(new Lease());
        var current = open();
        assertNotEquals(plan.receipt().rootHash(), current.root().hash());
        assertEquals(Outcome.CONFIRMED, observe(current, plan.receipt()));
        var files = current.files(DOC, true);
        var asset = files.get(DOC + ".content");
        service.reads.blobs.get(asset.hash())[0] ^= 1;
        fails(Problem.INCOMPLETE, () -> observe(current, plan.receipt()));
    }

    @Test void movesByIdentityInsideTheMappedTreeAndNeverTouchesTheScene() throws Exception {
        var start = setup();
        var child = UUID.randomUUID();
        folder(start, target(start, child, null), FOLDER, "Workshop", 2).send(new Lease());
        var parent = open();
        var original = create();
        notebook(parent, target(parent, DOC, null), original).orElseThrow().send(new Lease());
        var base = open();
        var target = target(base, DOC, base.entries().get(DOC.toString()).hash());
        var known = Set.of(FOLDER, child);
        var rename = new RemarkableMove(FOLDER, known, child, "Nytt \"navn\" 🐦", 12);
        var same = new RemarkableMove(FOLDER, known, FOLDER, "Same", 23);
        assertTrue(move(base, target, same).isEmpty());
        fails(Problem.UNSAFE, () -> new RemarkableMove(FOLDER, known, OTHER, "Unselected", 23));
        var nested = target(base, child, base.entries().get(child.toString()).hash());
        fails(Problem.UNSAFE, () -> move(base, nested, rename));
        var root = target(base, FOLDER, base.entries().get(FOLDER.toString()).hash());
        fails(Problem.UNSAFE, () -> move(base, root, rename));
        service.puts.clear();
        var change = move(base, target, rename).orElseThrow();
        change.send(new Lease());
        assertEquals(List.of(DOC + ".metadata", DOC + ".docSchema", "root.docSchema", "root"), service.puts);
        var after = open();
        assertEquals(Outcome.CONFIRMED, observe(after, change.receipt()));
        assertEquals(child.toString(), after.metadata(DOC).parent());
        assertEquals(rename.title(), after.metadata(DOC).name());
        var peer = after.download(DOC, change.receipt().itemHash());
        for (String member : original.memberNames())
            if (!member.endsWith(".metadata")) assertEquals(original.member(member), peer.member(member));
        assertTrue(service.reads.reads.stream().noneMatch(name -> name.startsWith(OTHER.toString())));
    }

    @Test void metadataEditsKeepNestedFieldsUnknownNumbersAndWhitespaceByteForByte() {
        String before = "{ \"x\" : [1.2345678901234567890123,{\"visibleName\":\"Ø\"}], \"visibleName\": \"abc\" }\n";
        var bytes = RemarkableMove.replace(before.getBytes(UTF_8), Map.of("visibleName", "Øya 🐦"));
        assertEquals(before.replace("abc", "Øya 🐦"), new String(bytes, UTF_8));
        fails(Problem.UNSUPPORTED, () -> RemarkableMove.replace(before.getBytes(UTF_8), Map.of("missing", "x")));
    }

    @Test void stopsOnPartialStagingAndDoesNotRetargetACompetingGeneration() throws Exception {
        loseRace();
    }

    @Test void schemaFourCannotReplaceACompetingRootDuringStagingOrPublication() throws Exception {
        service.versionFour();
        loseRace();
    }

    private void loseRace() throws Exception {
        var base = setup();
        var plan = notebook(base, target(base, DOC, null), create()).orElseThrow();
        var lease = new Lease();
        service.puts.clear();
        service.intercept = request -> new Reply(429, "120", new byte[0]);
        var failure = assertThrows(Failure.class, () -> plan.send(lease));
        assertEquals(Problem.RATE_LIMITED, failure.problem);
        assertTrue(failure.retrySeconds >= 120);
        assertNull(lease.saved);
        assertEquals(1, service.puts.size());
        service.intercept = request -> {
            if ("root.docSchema".equals(request.filename())) service.generation++;
            return null;
        };
        fails(Problem.STALE, () -> plan.send(lease));
        assertFalse(service.puts.contains("root"));
        assertNull(lease.saved);
        int count = service.puts.size();
        fails(Problem.STALE, () -> plan.send(lease));
        assertEquals(count, service.puts.size());
        service.intercept = request -> {
            if (request.filename() == null) service.generation++;
            return null;
        };
        var newer = open();
        var second = notebook(newer, target(newer, DOC, null), create()).orElseThrow();
        fails(Problem.STALE, () -> second.send(lease));
        fails(Problem.UNCERTAIN, () -> second.send(lease));
        assertEquals(Outcome.DIVERGED, observe(open(), lease.saved));
        assertFalse(open().ids().contains(DOC));
    }

    @Test void rejectsMixedSchemasAndTreatsServerFailureDuringCommitAsUnknown() {
        var readOnly = RemarkableLibrary.open(new RemarkableCloudTest.Provider().connected());
        fails(Problem.UNSAFE, () -> folder(readOnly, target(readOnly, FOLDER, null), null, "Dagsverk", 1));
        service.schema = 4;
        var mixed = open();
        fails(Problem.UNSUPPORTED, () -> folder(mixed, target(mixed, FOLDER, null), null, "Dagsverk", 1));
        assertTrue(service.puts.isEmpty());
        service.schema = 3;
        var base = open();
        var plan = folder(base, target(base, FOLDER, null), null, "Dagsverk", 1);
        service.intercept = request -> request.filename() == null ? new Reply(503, "300", new byte[0]) : null;
        var lease = new Lease();
        var failure = assertThrows(Failure.class, () -> plan.send(lease));
        assertEquals(Problem.UNCERTAIN, failure.problem);
        assertTrue(failure.retrySeconds >= 300);
        assertEquals(Outcome.UNRESOLVED, observe(open(), lease.saved));
    }
}
