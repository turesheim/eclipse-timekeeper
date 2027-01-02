package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.JsonValues.*;
import static net.resheim.timekeeper.server.RemarkableCloud.*;
import static net.resheim.timekeeper.server.RemarkablePublication.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import net.resheim.eclipse.timekeeper.domain.OwnerId;
import net.resheim.eclipse.timekeeper.domain.Task;
import net.resheim.eclipse.timekeeper.domain.TaskPlanning;
import net.resheim.eclipse.timekeeper.domain.TaskStatus;
import net.resheim.eclipse.timekeeper.service.Commands.CreateActivity;
import net.resheim.eclipse.timekeeper.service.Commands.UpdateTaskPlanning;
import net.resheim.timekeeper.server.RemarkableWork.Lease;

@QuarkusTest @TestProfile(VaultRemarkableHttpTest.Profile.class)
class VaultRemarkableWorkerTest {
    private static final Optional<String> KEY = Optional.of(Base64.getEncoder().encodeToString(new byte[32]));
    private static final byte[] SOURCE = "\uFEFF---\r\nkeep: yes\r\n---\r\n- [ ] Check\r\nFørste 🐦".getBytes(UTF_8);
    @Inject ServerStore store;
    @Inject VaultLimits limits;
    @Inject RemarkableRefresh refresh;
    @Inject ContractInputs inputs;
    @Inject AccountArchive archives;
    @Inject TokenRegistry tokens;

    private class Fixture {
        final String owner;
        final RemarkableWork work = new RemarkableWork(store, limits, KEY);
        final RemarkableConnections auth = new RemarkableConnections(store, KEY);
        final VaultCollection vault = new VaultCollection(store, limits);
        final RemarkablePublicationTest.Service service = new RemarkablePublicationTest.Service() {
            @Override public Reply send(Request request) throws IOException {
                assertNull(store.currentConnection(), "Cloud I/O held the owner lock");
                return super.send(request);
            }
        };
        final UUID folder, note, parent;

        Fixture() { this(true); }

        Fixture(boolean seedFolder) { this(UUID.randomUUID().toString(), seedFolder); }

        Fixture(String owner, boolean seedFolder) { this(owner, seedFolder, true); }

        Fixture(String owner, boolean seedFolder, boolean selected) {
            this.owner = owner;
            pairAgain();
            var ids = store.transaction(owner, () -> {
                vault.initialize();
                var root = new VaultPath("Studio");
                return new UUID[] {VaultCollection.id(vault.mkdir(root)),
                        VaultCollection.id(vault.put(root.resolve("Check.md"), null, true, SOURCE))};
            });
            folder = ids[0];
            note = ids[1];
            if (selected) select(false, false);
            if (!seedFolder) {
                parent = null;
                return;
            }
            var directory = work.claim(owner, folder).orElseThrow();
            parent = directory.note().notebook();
            var base = open(directory);
            work.publish(directory, folder(base, directory.target(base.root()), null, "Dagsverk", 1), null);
            assertEquals(Outcome.CONFIRMED, work.reconcile(directory, open(directory)));
        }

        void pairAgain() {
            var device = pair(service, "abcdefgh");
            store.transaction(owner, () -> auth.paired(auth.begin(auth.status().etag(), true), device));
        }

        void select(boolean pause, boolean exclude) {
            store.transaction(owner, () -> {
                var scope = new RemarkableSelection(store, limits, auth.binding());
                var rules = object().put("paused", pause).put("automatic", true);
                rules.putArray("included").add(folder.toString());
                var excluded = rules.putArray("excluded");
                if (exclude) excluded.add(note.toString());
                return scope.save(scope.page(null, null, null, 0, 20).etag(), rules);
            });
        }

        void selectOnlyNote() {
            store.transaction(owner, () -> {
                var scope = new RemarkableSelection(store, limits, auth.binding());
                var rules = object().put("paused", false).put("automatic", true);
                rules.putArray("included").add(note.toString());
                rules.putArray("excluded").add(folder.toString());
                return scope.save(scope.page(null, null, null, 0, 20).etag(), rules);
            });
        }

        Lease claim() { return work.claim(owner, note).orElseThrow(); }
        RemarkableSync.Result run() { return new RemarkableSync(work, service).run(owner); }
        RemarkableSchedule schedule() { return new RemarkableSchedule(store, limits, KEY, service); }
        RemarkableStatus status() { return new RemarkableStatus(store, limits, auth.binding(), Optional.of(schedule())); }
        ApiReplies progress() { return store.transaction(owner, () -> status().page(null, 0, 1)); }
        ApiReplies syncNow(String match) { return syncNow(match, null); }
        ApiReplies syncNow(String match, UUID entry) {
            return store.transaction(owner, () -> status().request(match, 1, entry));
        }
        ApiReplies selection(UUID entry) {
            return store.transaction(owner, () -> new RemarkableSelection(store, limits, auth.binding(), true)
                    .page(null, null, entry, 0, 1));
        }
        ApiReplies saveSelection(com.fasterxml.jackson.databind.JsonNode rules) {
            return store.transaction(owner, () -> {
                var scope = new RemarkableSelection(store, limits, auth.binding(), true);
                return scope.save(scope.page(null, null, null, 0, 1).etag(), rules);
            });
        }
        ApiReplies addNote(String match, UUID entry) {
            return store.transaction(owner, () -> status().addNote(match, entry));
        }
        final RemarkableReviews reviews = new RemarkableReviews(store, limits, KEY);
        RemarkableReviews.View observe() {
            var snapshot = store.transaction(owner, () -> reviews.snapshot(note));
            return reviews.observe(snapshot, service, () -> store.transaction(owner, () -> {
                reviews.check(snapshot);
                return null;
            }), image -> store.transaction(owner, () -> reviews.picture(snapshot, image)));
        }
        ApiReplies resolve(String tag, String choice, String text) {
            return resolve(tag, choice, text, false);
        }

        ApiReplies resolve(String tag, String choice, String text, boolean localOnly) {
            var view = observe();
            var body = object().put("choice", choice);
            if (text != null) body.put("text", text);
            if (localOnly) body.put("localOnly", true);
            var decision = view.review().choose(inputs.validate("RemarkableDecision", body), tag);
            view.confirm();
            var result = store.transaction(owner, () -> reviews.apply(view, decision));
            inputs.validate("RemarkableResolution", result.body());
            return result;
        }
        void request() {
            store.transaction(owner, () -> {
                var binding = auth.workerBinding();
                schedule().request(binding, new RemarkableSelection(store, limits, binding));
                return null;
            });
        }
        RemarkableInventory current() { return work.plan(owner); }
        RemarkableLibrary library() { return RemarkableLibrary.open(connect(service, work.device(current()))); }
        RemarkableLibrary open(Lease lease) { return RemarkableLibrary.open(connect(service, work.device(lease))); }

        byte[] read() { return store.transaction(owner, () -> vault.read(vault.get(note))); }

        void tablet(byte[] before, byte[] after) throws IOException {
            tablet(note, before, after);
        }

        void tablet(UUID note, byte[] before, byte[] after) throws IOException {
            var inventory = current();
            var library = library();
            var remote = inventory.known().get(note).remote();
            var version = library.metadata(remote).revision();
            var book = library.download(remote, version);
            var identity = new RemarkableSource.Identity(owner, note, remote);
            var baseline = RemarkableText.read(book).bind(identity, before);
            var operation = UUID.randomUUID();
            var changed = RemarkableTextEdit.propose(book, identity, before, baseline, after, operation).orElseThrow();
            var target = new Target(owner, inventory.account(), note, remote, operation, library.root(), version);
            notebook(library, target, changed).orElseThrow().send(independent(target));
        }

        /** A second client changes only the metadata or removes the item from the complete index. */
        void peerDelete(UUID local, String mode) {
            var library = library();
            var remote = current().known().get(local).remote();
            var entries = new TreeMap<>(library.entries());
            if ("purge".equals(mode)) entries.remove(remote.toString());
            else {
                var members = new TreeMap<>(library.files(remote, true));
                var name = remote + ".metadata";
                var data = (com.fasterxml.jackson.databind.node.ObjectNode) json(library.read(members.get(name), 2_000_000));
                if ("trash".equals(mode)) data.put("parent", "trash");
                else data.put("deleted", true);
                data.putObject("extension").put("deleted", true).put("parent", "untouched");
                var bytes = data.toString().getBytes(UTF_8);
                members.put(name, new RemarkableLibrary.Entry(service.reads.put(bytes), 0, name, 0, bytes.length));
                long size = members.values().stream().mapToLong(RemarkableLibrary.Entry::size).sum();
                var item = entries.get(remote.toString());
                entries.put(item.name(), new RemarkableLibrary.Entry(peerIndex(item.name(), members), item.kind(),
                        item.name(), members.size(), size));
            }
            service.root = peerIndex(".", entries);
            service.generation++;
            service.puts.clear();
        }

        private String peerIndex(String name, TreeMap<String, RemarkableLibrary.Entry> entries) {
            long size = entries.values().stream().mapToLong(RemarkableLibrary.Entry::size).sum();
            var data = new StringBuilder(service.schema == 3 ? "3\n" : "4\n0:" + name + ":" + entries.size() + ":" + size + "\n");
            var hashes = new java.io.ByteArrayOutputStream();
            for (var item : entries.values()) {
                data.append(item.hash()).append(':').append(item.kind()).append(':').append(item.name()).append(':')
                        .append(item.children()).append(':').append(item.size()).append('\n');
                hashes.writeBytes(java.util.HexFormat.of().parseHex(item.hash()));
            }
            var bytes = data.toString().getBytes(UTF_8);
            if (service.schema == 4) return service.reads.put(bytes);
            var hash = JournalMarkdown.hash(hashes.toByteArray());
            service.reads.blobs.put(hash, bytes);
            return hash;
        }

        Guard independent(Target target) {
            return new Guard() {
                public boolean active(Target active) { return target.equals(active); }
                public boolean sending(Receipt receipt) { return target.equals(receipt.target()); }
            };
        }

        void tabletMove(UUID local, UUID parent, String name) {
            var inventory = current();
            var base = library();
            var remote = inventory.known().get(local).remote();
            var target = new Target(owner, inventory.account(), local, remote, UUID.randomUUID(),
                    base.root(), base.metadata(remote).revision());
            var mapped = inventory.items().stream().filter(RemarkableSelection.Item::folder)
                    .map(item -> inventory.known().get(item.local()).remote()).collect(java.util.stream.Collectors.toSet());
            var change = new RemarkableMove(inventory.known().get(VaultIndex.ROOT).remote(), mapped,
                    inventory.known().get(parent).remote(), name, 9876);
            move(base, target, change).orElseThrow().send(independent(target));
        }

        void moveLocal(UUID id, String destination) {
            store.transaction(owner, () -> {
                var entry = vault.get(id);
                return vault.move(entry, new VaultPath(destination), vault.tag(entry));
            });
        }

        VaultPath path(UUID id) {
            return store.transaction(owner, () -> VaultCollection.path(vault.get(id)));
        }

        UUID mkdir(String path) {
            return store.transaction(owner, () -> VaultCollection.id(vault.mkdir(new VaultPath(path))));
        }

        UUID addRemote(UUID parent, String name, byte[] source) throws IOException {
            return addRemote(parent, name, source, false);
        }

        UUID addRemote(UUID parent, String name, byte[] source, boolean formatted) throws IOException {
            var inventory = current();
            var base = library();
            var id = UUID.randomUUID();
            var target = new Target(owner, inventory.account(), UUID.randomUUID(), id, UUID.randomUUID(),
                    base.root(), null);
            if (source == null) {
                folder(base, target, parent, name, 1000).send(independent(target));
            } else {
                var identity = new RemarkableSource.Identity(owner, target.local(), id);
                var book = RemarkableNewNotebook.create(identity, UUID.randomUUID(), UUID.randomUUID(), parent, name,
                        1000, source);
                // The tablet owns every paragraph here, including any explicit blank ones.
                if (formatted) book = RemarkableTextEdit.typeset(identity, book, source, UUID.randomUUID(), false);
                notebook(base, target, book).orElseThrow().send(independent(target));
            }
            return id;
        }

        RemarkableIncoming.Result discover(UUID cursor) {
            return new RemarkableIncoming(store, limits, KEY, service).run(owner, cursor);
        }

        RemarkableNotebook sketch(UUID document, boolean mixed, boolean erased) throws IOException {
            var plan = current();
            var base = library();
            var prior = base.entries().get(document.toString());
            var target = new Target(owner, plan.account(), UUID.randomUUID(), document, UUID.randomUUID(),
                    base.root(), prior == null ? null : prior.hash());
            var book = RemarkableNotebookTest.sketch(document, plan.known().get(folder).remote(), mixed, erased);
            notebook(base, target, book).orElseThrow().send(independent(target));
            return book;
        }

        byte[] read(UUID local) { return store.transaction(owner, () -> vault.read(vault.get(local))); }

        RemarkableCopy.Contents accepted(UUID local) throws IOException {
            var lease = work.claim(owner, local).orElseThrow();
            try { return work.baseline(lease).orElseThrow().open(); }
            finally { work.release(lease); }
        }

        UUID local(UUID remote) {
            return current().known().entrySet().stream().filter(row -> row.getValue().remote().equals(remote))
                    .map(java.util.Map.Entry::getKey).findFirst().orElse(null);
        }

        void write(byte[] content) {
            store.transaction(owner, () -> {
                var entry = vault.get(note);
                return vault.put(VaultCollection.path(entry), vault.tag(entry), false, content);
            });
        }

        UUID picture(String path) {
            return store.transaction(owner, () -> VaultCollection.id(
                    vault.put(new VaultPath(path), null, true, RemarkableNotebookTest.image())));
        }

        void replace(UUID id) {
            replace(id, "changed".getBytes(UTF_8));
        }

        void replace(UUID id, byte[] bytes) {
            store.transaction(owner, () -> {
                var file = vault.get(id);
                return vault.put(VaultCollection.path(file), vault.tag(file), false, bytes);
            });
        }

        RemarkableNotebook proposal(Lease lease) throws IOException {
            return RemarkableNewNotebook.create(lease.note(), UUID.randomUUID(), lease.token(), parent, "Check", 2,
                    work.source(lease));
        }

        void send(Lease lease) throws IOException {
            var book = proposal(lease);
            var copy = RemarkableCopy.prepare(lease.note(), work.source(lease), book);
            var base = open(lease);
            var plan = notebook(base, lease.target(base.root()), book).orElseThrow();
            work.publish(lease, plan, copy);
        }

        long retained() {
            return store.transaction(owner, () -> {
                var state = new VaultState(store, limits).get();
                var usage = new VaultStorage(store, limits).get();
                long sum = 0;
                for (var category : usage.path("categories")) sum += category.path("bytes").asLong();
                assertEquals(sum, state.path("totalBytes").asLong());
                return state.path("nativeBytes").asLong();
            });
        }

        void expire(Lease lease) {
            store.transaction(owner, () -> {
                var row = new RemarkableState(store, RemarkableWork.TYPE, lease.job());
                row.save(row.read().put("until", store.now().minusSeconds(1).toString()));
                return null;
            });
        }
    }

    private static byte[] source(String word) {
        return new String(SOURCE, UTF_8).replace("Første", word).getBytes(UTF_8);
    }

    private Fixture overlap() throws Exception {
        return overlap(new Fixture(false));
    }

    private Fixture overlap(Fixture f) throws Exception {
        f.run();
        f.tablet(SOURCE, source("Tablet"));
        f.write(source("Browser"));
        assertEquals(1, f.run().review());
        f.service.puts.clear();
        return f;
    }

    @Test void conditionalReviewHttpReturnsOnlyTheOwnersComparisonAndDownloadsAnInertAttachment() throws Exception {
        var f = overlap(new Fixture("b", false));
        VaultRemarkableHttpTest.LocalCloud.review = f.service;
        try {
            var url = "/api/v1/remarkable/reviews/" + f.note;
            verifyDiagramReadAccess(f);
            var request = io.restassured.RestAssured.given().header("Authorization", "Bearer test-b");
            var response = request.get(url);
            assertEquals(200, response.statusCode());
            String tag = response.header("ETag");
            assertNotNull(tag);
            assertEquals("no-store", response.header("Cache-Control"));
            inputs.validate("RemarkableComparison", parse(response.asString()));
            var download = io.restassured.RestAssured.given().header("Authorization", "Bearer test-b")
                    .header("If-Match", tag).accept("application/octet-stream").get(url + "/archive?copy=retained");
            assertEquals(200, download.statusCode());
            assertEquals("no-store", download.header("Cache-Control"));
            assertTrue(download.header("Content-Disposition").startsWith("attachment;"));
            assertArrayEquals(f.observe().review().archive("retained", tag), download.asByteArray());
            var decision = object().put("choice", "CLOUD").toString();
            assertEquals(403, io.restassured.RestAssured.given().header("Authorization", "Bearer test-read")
                    .header("If-Match", tag).contentType("application/json").body(decision).put(url).statusCode());
            assertEquals(428, request.contentType("application/json").body(decision).put(url).statusCode());
            assertEquals(200, request.header("If-Match", tag).put(url).statusCode());
            assertArrayEquals(source("Tablet"), f.read());
            assertTrue(f.service.puts.isEmpty());
        } finally {
            VaultRemarkableHttpTest.LocalCloud.review = null;
            store.transaction(f.owner, () -> f.auth.disconnect(f.auth.status().etag()));
        }
    }

    @Test void anExplicitTextMergeRebasesOnTheObservedNotebookAndOnlyTheNextWorkerPublishes() throws Exception {
        var f = overlap();
        var view = f.observe();
        var result = view.page(0, null);
        var status = inputs.validate("RemarkableComparison", result.body());
        assertTrue(status.path("online").asBoolean());
        assertTrue(status.path("canUseCloud").asBoolean());
        assertTrue(status.path("canUseLocal").asBoolean());
        assertEquals("- [ ] Check\nFørste 🐦", status.path("common").asText());
        assertEquals("- [ ] Check\nBrowser 🐦", status.path("local").asText());
        assertEquals("- [ ] Check\nTablet 🐦", status.path("cloud").asText());
        assertFalse(status.toString().contains("keep: yes"));
        assertFalse(status.toString().contains(f.owner));
        assertFalse(status.toString().contains(view.snapshot().note().notebook().toString()));
        var archive = view.review().archive("cloud", result.etag());
        assertArrayEquals(archive, view.review().archive("retained", result.etag()));
        assertFalse(java.util.Arrays.equals(archive, view.review().archive("base", result.etag())));
        assertEquals(428, assertThrows(ApiFailure.class, () -> view.review().archive("cloud", null)).status);
        assertEquals(422, assertThrows(ApiFailure.class, () -> f.resolve(result.etag(), "MERGE", "invalid\rbody")).status);
        f.resolve(result.etag(), "MERGE", "- [ ] Check\nCombined 🐦");
        assertArrayEquals(source("Combined"), f.read());
        assertTrue(f.service.puts.isEmpty());
        assertEquals(0, f.progress().body().path("review").asInt());
        assertEquals(1, f.progress().body().path("queued").asInt());
        assertEquals(1, f.run().accepted());
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        assertEquals(3, f.run().unchanged());
        var lease = f.claim();
        assertArrayEquals(source("Combined"), f.work.baseline(lease).orElseThrow().open().source());
        f.work.release(lease);
        assertThrows(ApiFailure.class, f::observe);
    }

    @Test void aReviewedMergeCanCombineSeveralParagraphsAndInsertLinesBesideAnIntactPicture() throws Exception {
        var f = new Fixture(false);
        f.picture("Studio/Map.png");
        String header = "\ufeff---\r\nprivate: yes\r\n---\r\n";
        String common = header + "# Trip\r\nMeet at ten\r\n- [ ] Pack\r\n\r\n![Map](Map.png)";
        String tablet = common.replace("ten", "noon");
        String local = common.replace("ten", "eleven").replace("Pack", "Pack\r\nTickets");
        f.write(common.getBytes(UTF_8));
        assertEquals(3, f.run().accepted());
        var original = f.accepted(f.note);
        var picture = original.notebook().pages().get(1);
        f.tablet(common.getBytes(UTF_8), tablet.getBytes(UTF_8));
        f.write(local.getBytes(UTF_8));
        assertEquals(1, f.run().review());
        f.service.puts.clear();
        var view = f.observe().page(0, null);
        assertTrue(view.body().path("canUseCloud").asBoolean());
        assertTrue(view.body().path("canUseLocal").asBoolean());
        assertEquals("# Trip\nMeet at noon\n- [ ] Pack\n\n![Map](Map.png)", view.body().path("cloud").asText());
        String merged = "# Trip\nMeet after noon\n- [x] Pack\nTickets 🐦\n\n![Map](Map.png)";
        assertEquals(422, assertThrows(ApiFailure.class, () -> f.resolve(view.etag(), "MERGE",
                merged.replace("Map.png", "Missing.png"))).status);
        f.resolve(view.etag(), "MERGE", merged);
        assertTrue(f.service.puts.isEmpty());
        var expected = (header + merged.replace("\n", "\r\n")).getBytes(UTF_8);
        assertArrayEquals(expected, f.read());
        assertEquals(1, f.run().accepted());
        var copy = f.accepted(f.note);
        assertArrayEquals(expected, copy.source());
        assertEquals(original.baseline().spans().getLast().anchor(), copy.baseline().spans().getLast().anchor());
        assertEquals(picture, copy.notebook().pages().get(1));
        String member = picture.placements().getFirst().member();
        assertEquals(original.notebook().member(member), copy.notebook().member(member));
        assertEquals(3, f.run().unchanged());
        assertEquals(1, java.util.Collections.frequency(f.service.puts, "root"));
    }

    @Test void choosingTheCloudCanUndoLocalInsertionsAndChoosingLocalCanRemoveReviewedParagraphs() throws Exception {
        var f = overlap();
        var expanded = (new String(source("Tablet"), UTF_8) + "\r\nOne\r\nTwo").getBytes(UTF_8);
        f.write(expanded);
        f.resolve(f.observe().page(0, null).etag(), "CLOUD", null);
        assertArrayEquals(source("Tablet"), f.read());
        assertEquals(3, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());

        f.tablet(source("Tablet"), expanded);
        assertEquals(1, f.run().accepted());
        assertArrayEquals(expanded, f.read());
        f.write(source("Short"));
        assertEquals(1, f.run().review());
        var view = f.observe().page(0, null);
        assertTrue(view.body().path("canUseLocal").asBoolean());
        f.resolve(view.etag(), "LOCAL", null);
        assertEquals(1, f.run().accepted());
        assertArrayEquals(source("Short"), f.accepted(f.note).source());
        assertEquals(3, f.run().unchanged());
    }

    @Test void choosingTheNotebookAfterConcurrentInsertionsKeepsTheNewLinkedTask() throws Exception {
        var f = new Fixture(false);
        f.run();
        var prior = store.transaction(f.owner, () -> store.service().tasks().stream().findFirst().orElseThrow().id());
        String original = new String(SOURCE, UTF_8);
        var expanded = (original + "\r\n- [ ] Book **train**").getBytes(UTF_8);
        f.tablet(SOURCE, expanded);
        f.write((original + "\r\nCall first").getBytes(UTF_8));
        assertEquals(1, f.run().review());
        f.service.puts.clear();
        var view = f.observe().page(0, null);
        assertTrue(view.body().path("canUseCloud").asBoolean());
        assertTrue(view.body().path("cloud").asText().endsWith("\n- [ ] Book **train**"));
        f.resolve(view.etag(), "CLOUD", null);
        assertArrayEquals(expanded, f.read());
        var task = store.transaction(f.owner, () -> store.service().tasks().stream()
                .filter(t -> !t.id().equals(prior)).findFirst().orElseThrow().id());
        var checked = (original + "\r\n- [x] Book **train**").getBytes(UTF_8);
        f.tablet(expanded, checked);
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        assertArrayEquals(checked, f.read());
        var tasks = store.transaction(f.owner, () -> store.service().tasks());
        assertEquals(2, tasks.size());
        assertEquals(TaskStatus.COMPLETED, tasks.stream().filter(t -> t.id().equals(task))
                .findFirst().orElseThrow().planning().status());
        assertEquals(3, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void explicitTextChoicesCanReplaceEmphasisAndKeepSyncOn() throws Exception {
        for (String choice : List.of("LOCAL", "CLOUD", "MERGE")) {
            var f = new Fixture(false);
            String header = "\ufeff---\r\nprivate: yes\r\n---\r\n";
            String original = header + "# Avtale\r\n- **Fri telefon\\:** Antatt dekket.\r\nKontor";
            String tablet = original.replace("Antatt dekket", "Dekket");
            String local = original.replace("**Fri telefon\\:** Antatt dekket", "Fri telefon: Delvis dekket");
            String merged = "# Avtale\n- *Fri telefon\\:* Avtalt med arbeidsgiver.\nKontor";
            f.write(original.getBytes(UTF_8));
            assertEquals(3, f.run().accepted());
            var before = f.accepted(f.note);
            f.tablet(original.getBytes(UTF_8), tablet.getBytes(UTF_8));
            f.write(local.getBytes(UTF_8));
            assertEquals(1, f.run().review());
            f.service.puts.clear();
            var view = f.observe().page(0, null);
            assertTrue(view.body().path("canUseCloud").asBoolean(), view.body().path("reason").asText());
            assertTrue(view.body().path("canUseLocal").asBoolean(), choice);
            f.resolve(view.etag(), choice, "MERGE".equals(choice) ? merged : null);
            String expected = switch (choice) {
                case "LOCAL" -> local;
                case "CLOUD" -> tablet;
                default -> header + merged.replace("\n", "\r\n");
            };
            assertArrayEquals(expected.getBytes(UTF_8), f.read());
            assertTrue(f.service.puts.isEmpty());
            if ("CLOUD".equals(choice)) assertEquals(3, f.run().unchanged());
            else assertEquals(1, f.run().accepted());
            var accepted = f.accepted(f.note);
            assertArrayEquals(expected.getBytes(UTF_8), accepted.source());
            assertEquals(before.baseline().spans().stream().map(RemarkableSource.Span::anchor).toList(),
                    accepted.baseline().spans().stream().map(RemarkableSource.Span::anchor).toList());
            assertEquals(3, f.run().unchanged());
            assertEquals("CLOUD".equals(choice) ? 0 : 1, java.util.Collections.frequency(f.service.puts, "root"));
        }
    }

    @Test void aLaterEditCannotReuseApprovalForAReviewedMultiParagraphWrite() throws Exception {
        for (boolean peer : List.of(false, true)) {
            var f = overlap();
            f.resolve(f.observe().page(0, null).etag(), "MERGE", "- [x] Check\nShared 🐦");
            if (peer) f.tablet(source("Tablet"), source("Later"));
            else f.write(new String(source("Later"), UTF_8).replace("[ ]", "[x]").getBytes(UTF_8));
            f.service.puts.clear();
            assertEquals(1, f.run().review());
            assertTrue(f.service.puts.isEmpty());
            assertTrue(f.observe().page(0, null).body().path(peer ? "cloud" : "local").asText().contains("Later"));
        }
    }

    @Test void aStaleReviewCannotOverwriteLaterBrowserOrTabletEditsOrAnotherOwnersSelection() throws Exception {
        var f = overlap();
        var before = f.observe().page(0, null);
        var other = overlap();
        assertEquals(412, assertThrows(ApiFailure.class, () -> other.resolve(before.etag(), "LOCAL", null)).status);
        f.write(source("Later"));
        assertEquals(412, assertThrows(ApiFailure.class, () -> f.resolve(before.etag(), "CLOUD", null)).status);
        var later = f.observe().page(0, null);
        f.tablet(source("Tablet"), source("Overnight"));
        f.service.puts.clear();
        assertEquals(412, assertThrows(ApiFailure.class, () -> f.resolve(later.etag(), "LOCAL", null)).status);
        var fresh = f.observe();
        var comparison = fresh.page(0, null);
        assertTrue(comparison.body().path("updated").asBoolean());
        assertEquals("- [ ] Check\nOvernight 🐦", comparison.body().path("cloud").asText());
        assertFalse(java.util.Arrays.equals(fresh.review().archive("retained", comparison.etag()),
                fresh.review().archive("cloud", comparison.etag())));
        assertArrayEquals(source("Later"), f.read());
        f.service.generation++;
        assertEquals(412, assertThrows(ApiFailure.class, fresh::confirm).status);
        var current = f.observe();
        var decision = current.review().choose(object().put("choice", "CLOUD"), current.page(0, null).etag());
        current.confirm();
        f.select(true, false);
        assertEquals(412, assertThrows(ApiFailure.class, () -> store.transaction(f.owner,
                () -> f.reviews.apply(current, decision))).status);
        f.select(false, false);
        f.resolve(f.observe().page(0, null).etag(), "CLOUD", null);
        assertArrayEquals(source("Overnight"), f.read());
        assertEquals(3, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
        assertArrayEquals(source("Browser"), other.read());
    }

    @Test void usingTheRemarkableVersionCanRestoreAnIntactPictureReferenceAndKeepSyncOn() throws Exception {
        var f = new Fixture(false);
        f.picture("Studio/Map.png");
        byte[] original = "Walk\n\n![Map](Map.png)".getBytes(UTF_8);
        byte[] tablet = "Walk at dawn\n\n![Map](Map.png)".getBytes(UTF_8);
        f.write(original);
        assertEquals(3, f.run().accepted());
        f.tablet(original, tablet);
        f.write("Walk this evening".getBytes(UTF_8));
        assertEquals(1, f.run().review());
        var view = f.observe().page(0, null);
        assertEquals("LAYOUT", view.body().path("reason").asText());
        assertTrue(view.body().path("canUseCloud").asBoolean());
        assertFalse(view.body().path("canUseLocal").asBoolean());
        f.service.puts.clear();
        f.resolve(view.etag(), "CLOUD", null);
        assertArrayEquals(tablet, f.read());
        assertEquals(3, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
        assertArrayEquals(tablet, f.accepted(f.note).source());
    }

    @Test void choosingTextForAnUnsafeNotebookPreservesBothCopiesAndStopsOnlyThatNote() throws Exception {
        for (String choice : List.of("LOCAL", "CLOUD", "MERGE", "CLOUD_SYNCED")) {
            var f = new Fixture(false);
            f.write(source("Original"));
            assertEquals(3, f.run().accepted());
            var base = f.accepted(f.note);
            var library = f.library();
            var remote = base.notebook().document();
            var identity = new RemarkableSource.Identity(f.owner, f.note, remote);
            UUID operation = UUID.randomUUID();
            var changed = RemarkableTextEdit.propose(base.notebook(), identity, base.typed(base.source()),
                    base.baseline(), source("Tablet"), operation).orElseThrow();
            var annotated = RemarkableNotebookTest.annotate(changed, changed.pages().getFirst().id());
            var target = new Target(f.owner, f.current().account(), f.note, remote, operation,
                    library.root(), library.metadata(remote).revision());
            notebook(library, target, annotated).orElseThrow().send(f.independent(target));
            f.write(source("Browser"));
            assertEquals(1, f.run().review());
            f.service.puts.clear();
            var view = f.observe().page(0, null);
            assertFalse(view.body().path("canUseLocal").asBoolean());
            assertTrue(view.body().path("canUseCloud").asBoolean());
            String draft = "MERGE".equals(choice) ? "- [ ] Check\nCombined 🐦" : null;
            if ("CLOUD_SYNCED".equals(choice)) {
                f.resolve(view.etag(), "CLOUD", null);
                var accepted = f.accepted(f.note);
                assertArrayEquals(source("Tablet"), accepted.typed(f.read()));
                assertEquals(1, accepted.previews().size());
                assertEquals(annotated.original(), accepted.notebook().original());
                assertEquals(3, f.run().unchanged());
                assertTrue(f.service.puts.isEmpty());
                continue;
            }
            var result = f.resolve(view.etag(), choice, draft, true);
            assertTrue(result.body().path("stopped").asBoolean());
            assertTrue(result.body().path("copyName").isNull());
            String expected = switch (choice) {
                case "LOCAL" -> "Browser";
                case "CLOUD" -> "Tablet";
                default -> "Combined";
            };
            assertArrayEquals(source(expected), f.read());
            assertTrue(f.current().items().stream().noneMatch(item -> item.local().equals(f.note)));
            assertEquals(0, f.run().review());
            assertTrue(f.service.puts.isEmpty());
            var currentLibrary = f.library();
            assertEquals(annotated.original(), currentLibrary.download(remote,
                    currentLibrary.metadata(remote).revision()).original());
        }
    }

    @Test void retainingBothCreatesARecoverableNativeFileAndStopsRecursiveSynchronization() throws Exception {
        var f = overlap();
        var current = f.observe();
        var tag = current.page(0, null).etag();
        var nativeBytes = current.review().archive("cloud", tag);
        var result = f.resolve(tag, "BOTH", null);
        var name = result.body().path("copyName").textValue();
        assertEquals("Check (reMarkable).rmdoc", name);
        assertArrayEquals(nativeBytes, store.transaction(f.owner, () -> f.vault.read(f.vault.get(new VaultPath("Studio/" + name)))));
        assertArrayEquals(source("Browser"), f.read());
        assertTrue(f.current().items().stream().noneMatch(item -> item.local().equals(f.note)));
        assertEquals(0, f.run().review());
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void theRetainedNotebookStaysDownloadableOfflineAndKeepingLocalStillUsesTheWorker() throws Exception {
        var f = overlap();
        var connected = f.service.reads.intercept;
        f.service.reads.intercept = request -> new Reply(503, "60", new byte[0]);
        var offline = f.observe();
        var saved = offline.page(0, null);
        assertFalse(saved.body().path("online").asBoolean());
        assertFalse(saved.body().path("canUseLocal").asBoolean());
        assertTrue(offline.review().archive("retained", saved.etag()).length > 0);
        assertThrows(ApiFailure.class, () -> offline.review().choose(object().put("choice", "BOTH"), saved.etag()));
        f.service.reads.intercept = connected;
        assertEquals(412, assertThrows(ApiFailure.class, () -> f.resolve(saved.etag(), "LOCAL", null)).status);
        f.resolve(f.observe().page(0, null).etag(), "LOCAL", null);
        assertArrayEquals(source("Browser"), f.read());
        assertTrue(f.service.puts.isEmpty());
        assertEquals(1, f.run().accepted());
        assertEquals(3, f.run().unchanged());
    }

    private void verifyDiagramReadAccess(Fixture f) {
        var entry = store.transaction(f.owner, () -> f.vault.put(new VaultPath("Preview.md"), null, true,
                "---\nprivate: header\n---\n```mermaid\nflowchart TB\nA --> B\n```".getBytes(UTF_8)));
        var url = "/api/v1/remarkable/diagrams/" + VaultCollection.id(entry);
        var user = io.restassured.RestAssured.given().header("Authorization", "Bearer test-b");
        assertEquals(428, user.get(url).statusCode());
        assertEquals(412, io.restassured.RestAssured.given().header("Authorization", "Bearer test-b")
                .header("If-Match", "\"old\"").get(url).statusCode());
        var tag = f.vault.tag(entry);
        assertEquals(404, io.restassured.RestAssured.given().header("Authorization", "Bearer test-a")
                .header("If-Match", tag).get(url).statusCode());
        var response = user.header("If-Match", tag).get(url);
        assertEquals(200, response.statusCode());
        assertEquals("no-store", response.header("Cache-Control"));
        assertNotNull(response.header("ETag"));
        var view = inputs.validate("RemarkableDiagrams", parse(response.asString()));
        assertFalse(view.toString().contains("private"));
        var diagram = view.path("figures").get(0);
        assertTrue(diagram.path("diagram").asText().startsWith("iVBOR"));
        assertFalse(diagram.has("ink"));
        assertFalse(view.path("review").asBoolean());
    }

    private RemarkableDiagrams.Snapshot snapshot(String owner, UUID local) {
        return store.transaction(owner, () -> {
            var vault = new VaultCollection(store, limits);
            return new RemarkableDiagrams(store, limits, KEY).snapshot(local, vault.tag(vault.get(local)));
        });
    }

    @Test void inkStaysOnTheRightOccurrenceAfterSyncEditsAndPortableRestore(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var f = new Fixture(false);
        var block = "```plantuml\r\n@startuml\r\nAlice -> Bob: Hei\r\n@enduml\r\n```";
        var text = "\uFEFF---\r\nprivate: header\r\n---\r\n" + block + "\r\n\r\n# Later\r\n" + block;
        var source = text.getBytes(UTF_8);
        f.write(source);
        assertEquals(3, f.run().accepted());
        var initial = f.accepted(f.note);
        var library = f.library();
        var doc = initial.notebook().document();
        var target = new Target(f.owner, f.current().account(), f.note, doc, UUID.randomUUID(),
                library.root(), library.metadata(doc).revision());
        var page = initial.figures().getLast().page();
        var annotated = RemarkableNotebookTest.annotate(initial.notebook(), page);
        notebook(library, target, annotated).orElseThrow().send(f.independent(target));
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        assertEquals(3, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
        assertArrayEquals(source, f.read());
        assertTrue(f.accepted(f.note).previews().isEmpty());
        var original = snapshot(f.owner, f.note);
        var view = inputs.validate("RemarkableDiagrams", original.render().body());
        var drawings = view.path("figures");
        assertEquals(2, drawings.size());
        assertFalse(drawings.get(0).has("ink"));
        var last = drawings.get(1);
        assertEquals(3, last.path("page").asInt());
        assertTrue(last.path("ink").asText().startsWith("iVBOR"));
        assertFalse(last.has("previous"));
        assertFalse(view.toString().contains("private"));
        assertFalse(view.toString().contains(doc.toString()));
        f.select(true, false);
        assertEquals(drawings, snapshot(f.owner, f.note).render().body().path("figures"));
        var reader = new RemarkableDiagrams(store, limits, KEY);
        assertEquals(412, assertThrows(ApiFailure.class, () -> store.transaction(f.owner, () -> {
            reader.check(original);
            return null;
        })).status);
        f.select(false, false);
        String updated = text.substring(0, text.lastIndexOf("Hei")) + "Tog" + text.substring(text.lastIndexOf("Hei") + 3);
        f.write(updated.getBytes(UTF_8));
        assertEquals(1, f.run().review());
        var changed = snapshot(f.owner, f.note).render().body();
        assertTrue(changed.path("review").asBoolean());
        var previous = changed.path("figures").get(1);
        assertEquals(last.get("ink"), previous.get("ink"));
        assertEquals(last.get("diagram"), previous.get("previous"));
        assertNotEquals(previous.get("previous"), previous.get("diagram"));
        assertFalse(previous.path("source").asText().contains("Hei"));
        assertTrue(previous.path("previousSource").asText().contains("Hei"));

        var recipient = UUID.randomUUID().toString();
        var file = dir.resolve("vault.zip");
        var vault = store.transaction(f.owner, () -> {
            var metadata = new java.io.ByteArrayOutputStream();
            var connection = store.currentConnection();
            try (var json = MAPPER.createGenerator(metadata);
                    var zip = new java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(file))) {
                json.writeStartObject();
                VaultArchive.metadata(connection, f.owner, json);
                json.writeEndObject();
                VaultArchive.files(connection, f.owner, (name, content) -> {
                    zip.putNextEntry(new java.util.zip.ZipEntry(name));
                    content.writeTo(zip);
                    zip.closeEntry();
                });
                RemarkableArchive.files(connection, f.owner, (name, bytes) -> {
                    zip.putNextEntry(new java.util.zip.ZipEntry(name));
                    zip.write(bytes);
                    zip.closeEntry();
                });
            } catch (Exception failure) { throw new AssertionError(failure); }
            return parse(metadata.toString(UTF_8)).path("vault");
        });
        store.transaction(recipient, () -> {
            new VaultCollection(store, limits).initialize();
            VaultArchive.prepare(vault, store);
            VaultArchive.restore(file, vault, store);
            return null;
        });
        var restored = snapshot(recipient, f.note).render().body();
        assertTrue(restored.path("restored").asBoolean());
        assertFalse(restored.path("review").asBoolean());
        assertEquals(changed.path("figures"), restored.path("figures"));
        assertTrue(store.transaction(recipient, () -> store.list(RemarkableWork.TYPE).isEmpty()));

        // Choose only the annotated source from the cloud, keeping an independent local heading.
        var review = f.observe().page(0, null);
        assertTrue(review.body().path("canUseCloud").asBoolean());
        assertFalse(review.body().path("canUseLocal").asBoolean());
        var prose = text.replace("Later", "Return");
        f.write(updated.replace("Later", "Return").getBytes(UTF_8));
        assertEquals(412, assertThrows(ApiFailure.class, () -> f.resolve(review.etag(), "CLOUD", null)).status);
        var fresh = f.observe().page(0, null);
        assertEquals(422, assertThrows(ApiFailure.class,
                () -> f.resolve(fresh.etag(), "MERGE", fresh.body().path("local").textValue())).status);
        assertEquals(updated.replace("Later", "Return"), new String(f.read(), UTF_8));
        f.resolve(fresh.etag(), "MERGE", fresh.body().path("cloud").textValue().replace("Later", "Return"));
        assertArrayEquals(prose.getBytes(UTF_8), f.read());
        assertTrue(f.service.puts.isEmpty());
        assertEquals(1, f.run().accepted());
        assertEquals(3, f.run().unchanged());
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        var merged = f.accepted(f.note);
        assertEquals(doc, merged.notebook().document());
        assertArrayEquals(prose.getBytes(UTF_8), merged.source());
        for (var figure : initial.figures()) {
            var member = doc + "/" + figure.page() + ".rm";
            assertEquals(annotated.member(member), merged.notebook().member(member));
        }
        var synced = snapshot(f.owner, f.note).render().body();
        assertFalse(synced.path("review").asBoolean());
        assertEquals(drawings, synced.path("figures"));

        // Another annotation changes a native member without changing any of the visible text.
        var edit = updated.replace("Later", "Return").getBytes(UTF_8);
        f.write(edit);
        assertEquals(1, f.run().review());
        var ready = f.observe().page(0, null);
        assertTrue(ready.body().path("canUseCloud").asBoolean());
        var latest = f.library();
        var peer = new Target(f.owner, f.current().account(), f.note, doc, UUID.randomUUID(),
                latest.root(), latest.metadata(doc).revision());
        var second = RemarkableNotebookTest.annotate(merged.notebook(), merged.figures().getFirst().page());
        notebook(latest, peer, second).orElseThrow().send(f.independent(peer));
        assertEquals(412, assertThrows(ApiFailure.class, () -> f.resolve(ready.etag(), "CLOUD", null)).status);
        var changedAgain = f.observe().page(0, null);
        assertFalse(changedAgain.body().path("canUseCloud").asBoolean());
        assertFalse(changedAgain.body().path("canUseLocal").asBoolean());
        assertEquals(422, assertThrows(ApiFailure.class, () -> f.resolve(changedAgain.etag(), "CLOUD", null)).status);
        assertArrayEquals(edit, f.read());
    }

    @Test void portableArchiveRetainsConflictAndUnconfirmedBytesWithoutInstallingCloudAuthority() throws Exception {
        var principal = tokens.authenticate("Bearer test-a");
        var f = overlap(new Fixture("a", false));
        try {
            var document = UUID.randomUUID();
            f.sketch(document, true, false);
            assertEquals(1, f.discover(null).imported());
            var drawing = f.local(document);
            var preview = f.accepted(drawing).previews().getFirst().filename();
            var image = store.transaction(f.owner, () -> JournalAssets.bytes(new JournalAssets(store).get(preview)));
            var markdown = f.read(drawing);
            var pending = store.transaction(f.owner, () -> VaultCollection.id(f.vault.put(
                    new VaultPath("Studio/Pending.md"), null, true, source("Pending"))));
            f.service.lose = true;
            assertEquals(Problem.UNCERTAIN, assertThrows(Failure.class, f::run).problem);
            assertTrue(f.current().known().get(pending).pending());
            f.request();
            var sealed = store.transaction(f.owner, () -> store.find(RemarkableConnections.AUTH,
                    RemarkableConnections.ID).orElseThrow().path("credential").textValue());
            var exported = new java.util.TreeMap<String,byte[]>();
            try (var download = archives.download(principal); var zip = new java.util.zip.ZipFile(download.file().toFile())) {
                var archive = inputs.validate("AccountArchiveSnapshot", AccountArchiveInput.read(download.file(), "application/zip"));
                var vault = archive.path("vault");
                var inventory = vault.path("remarkable");
                assertTrue(inventory.size() >= 12);
                for (var descriptor : inventory) {
                    var path = descriptor.path("path").textValue();
                    assertTrue(RemarkableArchive.owns(path));
                    try (var in = zip.getInputStream(zip.getEntry(path))) {
                        assertNull(exported.put(path, in.readAllBytes()));
                    }
                }
                assertEquals(4, exported.keySet().stream().filter(name -> name.endsWith("/notebook.rmdoc")).count());
                assertEquals(3, exported.keySet().stream().filter(name -> name.endsWith("/spans.json")).count());
                try (var in = zip.getInputStream(zip.getEntry("assets/" + preview))) {
                    assertArrayEquals(image, in.readAllBytes());
                }
                assertTrue(exported.values().stream().anyMatch(bytes -> java.util.Arrays.equals(bytes, source("Browser"))));
                assertTrue(exported.values().stream().anyMatch(bytes -> java.util.Arrays.equals(bytes, source("Pending"))));
                var json = exported.entrySet().stream().filter(entry -> entry.getKey().endsWith(".json"))
                        .map(entry -> new String(entry.getValue(), UTF_8)).collect(java.util.stream.Collectors.joining());
                assertTrue(json.contains("unconfirmed"));
                assertTrue(json.contains("OVERLAP"));
                assertTrue(json.contains(preview));
                assertTrue(json.contains(f.note.toString()));
                assertFalse(json.contains(sealed));
                for (String field : java.util.List.of("account", "owner", "lease", "credential", "token", "requested"))
                    assertFalse(json.contains("\"" + field + "\""));
                var corrupt = (com.fasterxml.jackson.databind.node.ArrayNode) inventory.deepCopy();
                ((com.fasterxml.jackson.databind.node.ObjectNode)corrupt.get(0)).put("sha256","0".repeat(64));
                assertThrows(ApiFailure.class, () -> RemarkableArchive.verify(zip, corrupt));
                String recipient = UUID.randomUUID().toString();
                store.transaction(recipient, () -> {
                    var collection = new VaultCollection(store, limits);
                    collection.initialize();
                    var state = new VaultState(store, limits);
                    var prior = state.get().path("collectionId").asText();
                    VaultArchive.prepare(vault, store);
                    ArchiveJournalFiles.restore(download.file(), archive.path("journalFiles"), store, true);
                    VaultArchive.restore(download.file(), vault, store);
                    assertEquals(prior, state.get().path("collectionId").asText());
                    assertArrayEquals(source("Browser"), collection.read(collection.get(f.note)));
                    assertArrayEquals(markdown, collection.read(collection.get(drawing)));
                    assertArrayEquals(image, JournalAssets.bytes(new JournalAssets(store).get(preview)));
                    assertEquals(exported.values().stream().mapToLong(bytes -> bytes.length).sum(),
                            state.get().path("nativeBytes").asLong());
                    for (String type : java.util.List.of(RemarkableConnections.AUTH, RemarkableSelection.SCOPE,
                            RemarkableWork.TYPE, RemarkableCopy.TYPE, RemarkableSchedule.TYPE)) assertTrue(store.list(type).isEmpty());
                    var again = new java.util.TreeMap<String,byte[]>();
                    try {
                        RemarkableArchive.files(store.currentConnection(), recipient, again::put);
                    } catch (Exception failure) { throw new AssertionError(failure); }
                    assertEquals(exported.keySet(), again.keySet());
                    exported.forEach((path, data) -> assertArrayEquals(data, again.get(path)));
                    var auth = new RemarkableConnections(store, KEY);
                    auth.paired(auth.begin(auth.status().etag(), true), pair(new RemarkablePublicationTest.Service(), "abcdefgh"));
                    assertFalse(new RemarkableSelection(store, limits, auth.binding()).configured());
                    return null;
                });
                assertTrue(f.schedule().claim(recipient).isEmpty());
            }
        } finally {
            store.transaction(f.owner, () -> f.auth.disconnect(f.auth.status().etag()));
        }
    }

    @Test void rebuildingAnEmptyVaultFencesSelectedFoldersWithoutChangingTheClientIdentity() {
        var owner = UUID.randomUUID().toString();
        var auth = new RemarkableConnections(store, KEY);
        var device = pair(new RemarkablePublicationTest.Service(), "abcdefgh");
        var work = new RemarkableWork(store, limits, KEY);
        store.transaction(owner, () -> {
            auth.paired(auth.begin(auth.status().etag(), true), device);
            var scope = new RemarkableSelection(store, limits, auth.binding());
            var directory = new VaultCollection(store, limits).get(new VaultPath("journal"));
            var rules = object().put("paused", false);
            rules.putArray("included").add(VaultCollection.id(directory).toString());
            rules.putArray("excluded");
            return scope.save(scope.page(null, null, null, 0, 20).etag(), rules);
        });
        var before = work.plan(owner);
        assertFalse(before.items().isEmpty());
        store.transaction(owner, () -> {
            var state = new VaultState(store, limits);
            var identity = state.get().path("collectionId").asText();
            var vault = object();
            vault.putArray("entries").addObject();
            VaultArchive.prepare(vault, store);
            var next = new RemarkableSelection(store, limits, auth.binding());
            assertEquals(identity, state.get().path("collectionId").asText());
            assertFalse(next.configured());
            assertFalse(before.valid(next));
            return null;
        });
        assertEquals(412, assertThrows(ApiFailure.class, () -> work.device(before)).status);
        assertTrue(work.plan(owner).items().isEmpty());
    }

    @Test void aRestoredSelectionRemainsPausedAfterPairingUntilTheOwnerResumesIt() {
        var f = new Fixture(false);
        store.transaction(f.owner, () -> {
            var binding = f.auth.binding();
            var scope = new RemarkableSelection(store, limits, binding);
            var row = new RemarkableState(store, RemarkableSelection.SCOPE,
                    ImportLedger.identifier("remarkable-scope", binding.account(), scope.collection()));
            row.save(row.read().put("restore", "old-instance"));
            return null;
        });
        f.pairAgain();
        assertEquals("PAUSED", f.progress().body().path("phase").asText());
        assertTrue(f.schedule().claim(f.owner).isEmpty());
        assertTrue(f.service.puts.isEmpty());
        f.select(false, false);
        assertTrue(f.schedule().claim(f.owner).isPresent());
    }

    @Test void removingTheLastNoteWhilePausedStillAllowsResumeAndAddingAnotherNote() {
        var f = new Fixture(false);
        f.selectOnlyNote();
        var rules = object().put("paused", true);
        rules.putArray("included").add(f.note.toString());
        rules.putArray("excluded").add(f.folder.toString());
        f.saveSelection(rules);
        rules.withArray("included").removeAll();
        f.saveSelection(rules);
        var paused = f.progress().body();
        assertEquals("PAUSED", paused.path("phase").asText());
        assertFalse(paused.path("canRequest").asBoolean());
        assertTrue(f.schedule().claim(f.owner).isEmpty());
        var resumed = f.saveSelection(rules.put("paused", false));
        assertTrue(resumed.body().path("automaticWrites").asBoolean());
        assertEquals("NOT_SELECTED", f.progress().body().path("phase").asText());
        f.addNote(resumed.etag(), f.note);
        assertTrue(f.schedule().claim(f.owner).isPresent());
    }

    @Test void aManualRequestIsDurableAndStatusTracksTheActualScopeAndLease() {
        var f = new Fixture(false);
        var other = new Fixture(false);
        int reads = f.service.reads.rootReads;
        var initial = f.progress();
        assertEquals(2, initial.body().path("queued").asInt());
        assertEquals("QUEUED", initial.body().path("phase").asText());
        assertTrue(initial.body().path("canRequest").asBoolean());
        assertEquals(412, assertThrows(ApiFailure.class, () -> other.syncNow(initial.etag())).status);
        var queued = f.syncNow(initial.etag());
        assertFalse(queued.body().path("canRequest").asBoolean());
        assertEquals(412, assertThrows(ApiFailure.class, () -> f.syncNow(initial.etag())).status);
        var scheduler = f.schedule();
        var manual = scheduler.claim(f.owner).orElseThrow();
        assertEquals("SYNCING", f.progress().body().path("phase").asText());
        assertEquals(reads, f.service.reads.rootReads);
        scheduler.execute(manual);
        var accepted = f.progress();
        assertEquals("UP_TO_DATE", accepted.body().path("phase").asText());
        assertEquals(0, accepted.body().path("queued").asInt());
        assertTrue(accepted.body().hasNonNull("lastSuccess"));
        f.write("Next".getBytes(UTF_8));
        assertEquals(412, assertThrows(ApiFailure.class, () -> f.syncNow(accepted.etag())).status);
        assertEquals(1, f.progress().body().path("queued").asInt());
        f.select(true, false);
        var paused = f.progress();
        assertEquals("PAUSED", paused.body().path("phase").asText());
        assertEquals(0, paused.body().path("queued").asInt());
        assertEquals(409, assertThrows(ApiFailure.class, () -> f.syncNow(paused.etag())).status);
    }

    @Test void versionFourRetainsTheAcceptedNativeCopyAndAppliesTheNextTabletEdit() throws Exception {
        var f = new Fixture(false);
        f.service.versionFour();
        f.run();
        var lease = f.claim();
        var accepted = f.work.baseline(lease).orElseThrow().open();
        assertArrayEquals(SOURCE, accepted.source());
        assertEquals(lease.revision(), f.library().metadata(lease.note().notebook()).revision());
        f.work.release(lease);
        f.tablet(SOURCE, source("Tablet"));
        f.service.puts.clear();
        f.run();
        assertArrayEquals(source("Tablet"), f.read());
        assertTrue(f.service.puts.isEmpty());
        f.write(source("Desktop"));
        f.run();
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        assertEquals(4, f.library().root().schema());
    }

    @Test void aFirstNoteEnablesRecurringSyncAndStoppingItFencesAnOutstandingPass() throws Exception {
        var f = new Fixture(UUID.randomUUID().toString(), false, false);
        var first = f.selection(f.note);
        assertTrue(first.body().path("automaticAvailable").asBoolean());
        assertTrue(first.body().path("automaticWrites").asBoolean());
        assertTrue(f.schedule().claim(f.owner).isEmpty());
        assertTrue(f.addNote(first.etag(), f.note).body().path("automaticWrites").asBoolean());
        var schedule = f.schedule();
        schedule.execute(schedule.claim(f.owner).orElseThrow());
        assertEquals("UP_TO_DATE", f.progress().body().path("phase").asText());
        f.service.puts.clear();
        f.write(source("Desktop"));
        var restarted = f.schedule();
        restarted.execute(restarted.claim(f.owner).orElseThrow());
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        f.tablet(source("Desktop"), source("Tablet"));
        store.transaction(f.owner, () -> {
            var binding = f.auth.binding();
            var scope = new RemarkableSelection(store, limits, binding);
            var state = new RemarkableState(store, RemarkableSchedule.TYPE, RemarkableSchedule.id(binding, scope));
            state.save(state.read().put("nextAt", store.now().minusSeconds(1).toString()));
            return null;
        });
        restarted.execute(restarted.claim(f.owner).orElseThrow());
        assertArrayEquals(source("Tablet"), f.read());
        f.service.puts.clear();
        f.write(source("One more change"));
        var pending = restarted.claim(f.owner).orElseThrow();
        var rules = object().put("automatic", false);
        rules.putArray("included").add(f.note.toString());
        f.saveSelection(rules);
        restarted.execute(pending);
        assertTrue(f.schedule().claim(f.owner).isEmpty());
        assertTrue(f.service.puts.isEmpty());
        assertFalse(f.progress().body().path("automaticWrites").asBoolean());
        f.request();
        restarted.execute(restarted.claim(f.owner).orElseThrow());
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
    }

    @Test void aLegacySelectionStaysManualUntilItsOwnerExplicitlyEnablesRecurringSync() {
        var f = new Fixture(false);
        store.transaction(f.owner, () -> {
            var binding = f.auth.binding();
            var scope = new RemarkableSelection(store, limits, binding);
            var row = new RemarkableState(store, RemarkableSelection.SCOPE,
                    ImportLedger.identifier("remarkable-scope", binding.account(), scope.collection()));
            var prior = row.read();
            prior.remove("automatic");
            row.save(prior);
            return null;
        });
        assertTrue(f.selection(f.note).body().path("automaticAvailable").asBoolean());
        assertFalse(f.selection(f.note).body().path("automaticWrites").asBoolean());
        assertTrue(f.schedule().claim(f.owner).isEmpty());
        var rules = object().put("paused", false);
        rules.putArray("included").add(f.note.toString());
        assertFalse(f.saveSelection(rules).body().path("automaticWrites").asBoolean());
        assertTrue(f.schedule().claim(f.owner).isEmpty());
        assertTrue(f.saveSelection(rules.put("automatic", true)).body().path("automaticWrites").asBoolean());
        var schedule = f.schedule();
        schedule.execute(schedule.claim(f.owner).orElseThrow());
        assertEquals("UP_TO_DATE", f.progress().body().path("phase").asText());
        assertTrue(f.progress().body().path("automaticWrites").asBoolean());
    }

    @Test void aNewClientCanTurnOffAutomaticSyncBeforeSelectingAnyNotes() {
        var f = new Fixture(UUID.randomUUID().toString(), false, false);
        var initial = f.saveSelection(object().put("automatic", false));
        assertFalse(initial.body().path("automaticWrites").asBoolean());
        assertFalse(f.addNote(initial.etag(), f.note).body().path("automaticWrites").asBoolean());
        var scheduler = f.schedule();
        scheduler.execute(scheduler.claim(f.owner).orElseThrow());
        f.write(source("Keep local"));
        assertTrue(scheduler.claim(f.owner).isEmpty());
    }

    @Test void aManualExchangeRequiresAFreshOwnerRequestAndConsumesItExactlyOnce() throws Exception {
        var f = new Fixture(false);
        var first = new RemarkableSchedule(store, limits, KEY, f.service::send);
        var second = new RemarkableSchedule(store, limits, KEY, f.service::send);
        assertTrue(first.claim(f.owner).isEmpty(), "Saving a selection must not queue a transfer");
        var initial = f.progress();
        assertTrue(initial.body().path("canRequest").asBoolean());
        assertFalse(f.syncNow(initial.etag()).body().path("canRequest").asBoolean());
        assertEquals(412, assertThrows(ApiFailure.class, () -> f.syncNow(initial.etag())).status);
        var pass = second.claim(f.owner).orElseThrow();
        assertTrue(first.claim(f.owner).isEmpty());
        second.execute(pass);
        assertEquals(3, f.service.puts.stream().filter("root"::equals).count());
        assertEquals("UP_TO_DATE", f.progress().body().path("phase").asText());
        f.service.puts.clear();
        f.write(source("Desktop"));
        assertTrue(second.claim(f.owner).isEmpty(), "The next edit needs a new request");
        assertTrue(f.service.puts.isEmpty());
        f.request();
        first.execute(first.claim(f.owner).orElseThrow());
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        assertTrue(second.claim(f.owner).isEmpty());
    }

    @Test void addingANoteInASelectedFolderQueuesOnlyThatNoteAndItsParents() {
        var f = new Fixture(false);
        f.select(false, true);
        var sibling = store.transaction(f.owner, () -> VaultCollection.id(f.vault.put(
                new VaultPath("Studio/Private.md"), null, true, "Not ready".getBytes(UTF_8))));
        var prior = f.selection(f.note);
        assertFalse(prior.body().at("/items/0/selected").asBoolean());
        var before = f.progress().etag();
        for (var ineligible : List.of(f.note, f.folder, UUID.randomUUID()))
            assertEquals(409, assertThrows(ApiFailure.class, () -> f.syncNow(before, ineligible)).status);
        assertEquals(before, f.progress().etag());
        var selected = f.addNote(prior.etag(), f.note);
        assertTrue(selected.body().at("/items/0/selected").asBoolean());
        assertEquals(f.folder.toString(), selected.body().at("/included/0").asText());
        assertEquals(1, selected.body().path("included").size());
        assertTrue(selected.body().path("excluded").isEmpty());
        assertEquals(412, assertThrows(ApiFailure.class, () -> f.addNote(prior.etag(), f.note)).status);
        var schedule = new RemarkableSchedule(store, limits, KEY, f.service::send);
        var pass = schedule.claim(f.owner).orElseThrow();
        assertEquals(f.note, pass.entry());
        schedule.execute(pass);
        assertEquals(3, f.service.puts.stream().filter("root"::equals).count());
        assertTrue(f.current().known().containsKey(f.note));
        assertFalse(f.current().known().containsKey(sibling));
        assertTrue(schedule.claim(f.owner).isEmpty());
        assertEquals(1, f.progress().body().path("queued").intValue());
        assertTrue(f.progress().body().path("lastSuccess").isNull());
        // A second pass from Notes must keep the inherited rule and leave the queued sibling alone.
        var rules = f.selection(f.note).body();
        var stale = f.progress().etag();
        var edited = source("Ready for a second pass");
        f.write(edited);
        assertEquals(412, assertThrows(ApiFailure.class, () -> f.syncNow(stale, f.note)).status);
        var tag = f.progress().etag();
        var requested = f.syncNow(tag, f.note);
        assertFalse(requested.body().path("canRequest").asBoolean());
        assertEquals(412, assertThrows(ApiFailure.class, () -> f.syncNow(tag, f.note)).status);
        var single = schedule.claim(f.owner).orElseThrow();
        assertEquals(f.note, single.entry());
        schedule.execute(single);
        assertArrayEquals(edited, f.read());
        assertEquals(4, f.service.puts.stream().filter("root"::equals).count());
        assertFalse(f.current().known().containsKey(sibling));
        assertEquals(rules, f.selection(f.note).body());
        assertEquals(1, f.progress().body().path("queued").intValue());
        f.syncNow(f.progress().etag());
        var all = schedule.claim(f.owner).orElseThrow();
        assertNull(all.entry());
        schedule.execute(all);
        assertTrue(f.current().known().containsKey(sibling));
    }

    @Test void aDirectRequestCanStartAnEmptySelectionAndNeverFollowsAnEditOrAChangedConnection() {
        var f = new Fixture(false);
        var schedule = new RemarkableSchedule(store, limits, KEY, f.service::send);
        Runnable clear = () -> store.transaction(f.owner, () -> {
            var scope = new RemarkableSelection(store, limits, f.auth.binding());
            return scope.save(scope.page(null, null, null, 0, 1).etag(), object());
        });
        clear.run();
        var empty = f.selection(f.note);
        assertEquals(428, assertThrows(ApiFailure.class, () -> f.addNote(null, f.note)).status);
        assertEquals(422, assertThrows(ApiFailure.class, () -> f.addNote(empty.etag(), f.folder)).status);
        f.addNote(empty.etag(), f.note);
        f.pairAgain();
        assertTrue(schedule.claim(f.owner).isEmpty());
        clear.run();
        f.addNote(f.selection(f.note).etag(), f.note);
        f.write(source("Changed"));
        assertTrue(schedule.claim(f.owner).isEmpty());
        assertTrue(f.service.puts.isEmpty());
        clear.run();
        var reply = f.addNote(f.selection(f.note).etag(), f.note);
        assertEquals(f.note.toString(), reply.body().at("/included/0").asText());
        schedule.execute(schedule.claim(f.owner).orElseThrow());
        assertEquals(2, f.service.puts.stream().filter("root"::equals).count());
        assertEquals("UP_TO_DATE", f.progress().body().path("phase").asText());
    }

    @Test void aNoteRequestCannotResumeAPauseOrOverwriteAPendingPass() {
        var f = new Fixture(false);
        f.select(true, true);
        var paused = f.selection(f.note);
        assertEquals(409, assertThrows(ApiFailure.class, () -> f.addNote(paused.etag(), f.note)).status);
        assertEquals(paused.etag(), f.selection(f.note).etag());
        f.select(false, true);
        var selection = f.selection(f.note);
        f.request();
        assertEquals(409, assertThrows(ApiFailure.class, () -> f.addNote(selection.etag(), f.note)).status);
        assertEquals(selection.etag(), f.selection(f.note).etag());
        var pass = new RemarkableSchedule(store, limits, KEY, f.service::send).claim(f.owner).orElseThrow();
        assertNull(pass.entry());
    }

    @Test void aQueuedManualRequestCannotFollowAChangedSelectionSnapshotOrConnection() {
        var f = new Fixture(false);
        var schedule = new RemarkableSchedule(store, limits, KEY, f.service::send);
        f.request();
        f.select(true, false);
        f.select(false, false);
        assertTrue(schedule.claim(f.owner).isEmpty());
        assertTrue(f.progress().body().path("canRequest").asBoolean());
        f.request();
        f.write(source("Later"));
        assertTrue(schedule.claim(f.owner).isEmpty());
        f.request();
        f.pairAgain();
        assertTrue(schedule.claim(f.owner).isEmpty());
        assertTrue(f.progress().body().path("canRequest").asBoolean());
        f.request();
        var claim = schedule.claim(f.owner).orElseThrow();
        f.write(source("After claim"));
        schedule.execute(claim);
        assertTrue(f.service.puts.isEmpty());
        assertEquals("STALE", f.progress().body().path("problem").asText());
    }

    @Test void anExpiredManualRequestCannotWakeUpLaterOrRestoreAnOldValidator() {
        var f = new Fixture(false);
        var schedule = new RemarkableSchedule(store, limits, KEY, f.service::send);
        var prior = f.progress().etag();
        f.syncNow(prior);
        store.transaction(f.owner, () -> {
            var intent = new RemarkableState(store, RemarkableSchedule.REQUEST, RemarkableConnections.ID);
            intent.save(intent.read().put("until", store.now().minusSeconds(1).toString()));
            return null;
        });
        assertTrue(schedule.claim(f.owner).isEmpty());
        assertTrue(f.progress().body().path("canRequest").asBoolean());
        assertEquals(412, assertThrows(ApiFailure.class, () -> f.syncNow(prior)).status);
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void onlyAPublisherCanRunAndTwoSchedulersCoalesceLocalWritesAndManualRequests() throws Exception {
        assertFalse(refresh.capable(), "An ordinary read-only exchange cannot start the worker");
        var f = new Fixture(false);
        var a = f.schedule();
        var b = f.schedule();
        var initial = a.claim(f.owner).orElseThrow();
        assertTrue(b.claim(f.owner).isEmpty());
        a.execute(initial);
        assertEquals(3, f.service.puts.stream().filter("root"::equals).count());
        // Storing the first native copies changes the vault generation. A fresh pass sees them as clean.
        f.service.puts.clear();
        b.execute(b.claim(f.owner).orElseThrow());
        assertTrue(a.claim(f.owner).isEmpty());
        f.request();
        f.request();
        var manual = b.claim(f.owner).orElseThrow();
        assertTrue(a.claim(f.owner).isEmpty());
        f.request();
        b.execute(manual);
        a.execute(a.claim(f.owner).orElseThrow());
        assertTrue(b.claim(f.owner).isEmpty());
        assertTrue(f.service.puts.isEmpty());
        f.write(new String(SOURCE, UTF_8).replace("Første", "Midtre").getBytes(UTF_8));
        var dirty = a.claim(f.owner).orElseThrow();
        f.write(new String(SOURCE, UTF_8).replace("Første", "Siste").getBytes(UTF_8));
        a.execute(dirty);
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        var lease = f.claim();
        assertArrayEquals(f.read(), f.work.baseline(lease).orElseThrow().open().source());
        f.work.release(lease);
    }

    @Test void expiredOwnerClaimAndPausedScopeCannotStartARequestOrAcknowledgeTheNextClaim() {
        var f = new Fixture(false);
        var schedule = f.schedule();
        var old = schedule.claim(f.owner).orElseThrow();
        store.transaction(f.owner, () -> {
            var row = new RemarkableState(store, RemarkableSchedule.TYPE, old.id());
            row.save(row.read().put("until", store.now().minusSeconds(1).toString()));
            return null;
        });
        var replacement = schedule.claim(f.owner).orElseThrow();
        int reads = f.service.reads.rootReads;
        schedule.execute(old);
        assertTrue(schedule.claim(f.owner).isEmpty());
        assertEquals(reads, f.service.reads.rootReads);
        f.select(true, false);
        schedule.execute(replacement);
        assertEquals(reads, f.service.reads.rootReads);
        assertTrue(f.service.puts.isEmpty());
        assertTrue(schedule.claim(f.owner).isEmpty());
        assertThrows(ApiFailure.class, f::request);
        f.select(false, false);
        schedule.execute(schedule.claim(f.owner).orElseThrow());
        assertEquals(3, f.current().known().size());
    }

    @Test void deletingAnEnrolledTreeKeepsItsNativeCopiesAndRestoringItNeverCreatesDuplicates() {
        var f = new Fixture(false);
        f.run();
        var documents = f.current().known();
        long bytes = f.retained();
        f.service.puts.clear();
        store.transaction(f.owner, () -> {
            var parent = f.vault.get(f.folder);
            f.vault.delete(parent, f.vault.tag(parent));
            return null;
        });
        int reads = f.service.reads.rootReads;
        assertEquals(new RemarkableSync.Result(0, 0, 2, 0), f.run());
        var first = f.progress();
        assertEquals("ATTENTION", first.body().path("phase").asText());
        assertEquals(2, first.body().path("review").asInt());
        assertEquals(1, first.body().path("nextOffset").asInt());
        assertEquals("LOCAL_DELETED", first.body().at("/issues/0/reason").asText());
        var second = store.transaction(f.owner, () -> f.status().page(first.etag(), 1, 1));
        assertNotEquals(first.body().at("/issues/0/entryId"), second.body().at("/issues/0/entryId"));
        assertFalse(second.body().has("nextOffset"));
        assertEquals(reads, f.service.reads.rootReads);
        assertEquals(bytes, f.retained());
        store.transaction(f.owner, () -> {
            var parent = f.vault.get(f.folder);
            return f.vault.restore(parent, f.vault.tag(parent));
        });
        assertEquals(412, assertThrows(ApiFailure.class, () -> store.transaction(f.owner,
                () -> f.status().page(first.etag(), 1, 1))).status);
        assertEquals(0, f.run().review());
        assertTrue(f.service.puts.isEmpty());
        for (var mapping : documents.entrySet())
            assertEquals(mapping.getValue().remote(), f.current().known().get(mapping.getKey()).remote());
        assertArrayEquals(SOURCE, f.read());
    }

    @Test void rateLimitBlocksNewWritesAndManualRequestsAndRevocationRequiresPairing() {
        var f = new Fixture(false);
        var schedule = f.schedule();
        var normal = f.service.reads.intercept;
        var attempt = schedule.claim(f.owner).orElseThrow();
        f.service.reads.intercept = request -> request.url().toString().endsWith("v4/root")
                ? new Reply(429, "120", new byte[0]) : null;
        schedule.execute(attempt);
        var limited = f.progress();
        assertEquals("RETRYING", limited.body().path("phase").asText());
        assertEquals("RATE_LIMITED", limited.body().path("problem").asText());
        assertTrue(limited.body().hasNonNull("retryAt"));
        assertEquals(409, assertThrows(ApiFailure.class, () -> f.syncNow(limited.etag())).status);
        f.service.reads.intercept = normal;
        f.pairAgain();
        var renewed = f.progress();
        assertEquals("RETRYING", renewed.body().path("phase").asText());
        assertEquals("RATE_LIMITED", renewed.body().path("problem").asText());
        assertEquals(limited.body().path("retryAt"), renewed.body().path("retryAt"));
        assertFalse(renewed.body().path("canRequest").asBoolean());
        f.write("Later".getBytes(UTF_8));
        f.request();
        assertTrue(schedule.claim(f.owner).isEmpty());
        store.transaction(f.owner, () -> {
            var row = new RemarkableState(store, RemarkableSchedule.TYPE, attempt.id());
            var state = row.read();
            assertEquals("RATE_LIMITED", state.path("error").asText());
            assertTrue(java.time.Instant.parse(state.path("retryAt").asText()).isAfter(store.now().plusSeconds(90)));
            row.save(state.put("retryAt", store.now().minusSeconds(1).toString()));
            return null;
        });
        f.service.reads.intercept = request -> request.url().toString().endsWith("user/new")
                ? new Reply(401, null, new byte[0]) : null;
        schedule.execute(schedule.claim(f.owner).orElseThrow());
        assertTrue(store.transaction(f.owner, () -> f.auth.status().body().path("reconnect").asBoolean()));
        assertEquals("REMARKABLE_RECONNECT", assertThrows(ApiFailure.class, () -> schedule.claim(f.owner)).code);
        assertTrue(f.service.puts.isEmpty());
        f.service.reads.intercept = normal;
        f.pairAgain();
        var repaired = f.progress();
        assertEquals("QUEUED", repaired.body().path("phase").asText());
        assertFalse(repaired.body().hasNonNull("retryAt"));
        assertTrue(repaired.body().path("canRequest").asBoolean());
        schedule.execute(schedule.claim(f.owner).orElseThrow());
        assertEquals("UP_TO_DATE", f.progress().body().path("phase").asText());
        assertEquals(3, f.current().known().size());
    }

    @Test void importsInkAsAnOwnedPngAndKeepsTheOriginalWhenTheLastStrokeDisappears() throws Exception {
        var f = new Fixture(false);
        f.run();
        var document = UUID.randomUUID();
        var sketch = f.sketch(document, false, false);
        f.service.puts.clear();
        assertEquals(new RemarkableIncoming.Result(1, 0, null), f.discover(null));
        var local = f.local(document);
        var retained = f.accepted(local);
        assertTrue(retained.inkOnly());
        assertEquals(sketch.memberNames(), retained.notebook().memberNames());
        for (var member : sketch.memberNames()) assertEquals(sketch.member(member), retained.notebook().member(member));
        var file = retained.previews().getFirst().filename();
        var source = ("![[" + file + "]]").getBytes(UTF_8);
        assertArrayEquals(source, f.read(local));
        var original = store.transaction(f.owner, () -> JournalAssets.bytes(new JournalAssets(store).get(file)));
        assertEquals("image/png", JournalAssets.mediaType(file, original));
        assertArrayEquals(original, RemarkableReview.bytes(RemarkablePreview.render(sketch,
                sketch.pages().getFirst().id()).getFirst().png()));
        assertNull(store.transaction(UUID.randomUUID().toString(), () -> new JournalAssets(store).existing(file)));
        assertEquals(4, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
        f.moveLocal(local, "Studio/Drawing.md");
        assertEquals(1, f.run().accepted());
        assertArrayEquals(source, f.read(local));
        assertEquals(local, f.local(document));
        var base = f.library();
        var target = new Target(f.owner, f.current().account(), local, document, UUID.randomUUID(), base.root(),
                base.metadata(document).revision());
        var erased = RemarkableNotebookTest.sketch(document, f.current().known().get(f.folder).remote(), false, true);
        var updated = erased.replaceMetadata(RemarkableReview.bytes(f.accepted(local).notebook().member(document + ".metadata")));
        notebook(base, target, updated).orElseThrow().send(f.independent(target));
        f.service.puts.clear();
        assertEquals(1, f.run().review());
        assertEquals("LAYOUT", f.current().known().get(local).problem());
        assertTrue(f.current().known().get(local).conflict());
        assertArrayEquals(source, f.read(local));
        assertArrayEquals(original, store.transaction(f.owner, () -> JournalAssets.bytes(new JournalAssets(store).get(file))));
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void acceptsPenErasureWithoutDuplicatingMixedTextOrReplacingTheHistoricalPreview() throws Exception {
        var f = new Fixture(false);
        f.run();
        var document = UUID.randomUUID();
        f.sketch(document, true, false);
        assertEquals(1, f.discover(null).imported());
        var local = f.local(document);
        var prior = f.accepted(local);
        var before = prior.previews().getFirst();
        assertEquals(1, before.images());
        assertEquals(1, before.strokes());
        f.sketch(document, true, true);
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        var after = f.accepted(local);
        var current = after.previews().getFirst();
        assertEquals(0, current.strokes());
        assertEquals(1, current.images());
        assertNotEquals(before.filename(), current.filename());
        assertArrayEquals(prior.typed(prior.source()), after.typed(f.read(local)));
        assertEquals("Same\nØy😀\nA\nSame\n\n\n![[" + current.filename() + "]]", new String(f.read(local), UTF_8));
        assertEquals(4, f.run().unchanged());
        assertEquals(2, store.transaction(f.owner, () -> new JournalAssets(store).list().size()));
        store.transaction(f.owner, () -> {
            var entry = f.vault.get(local);
            return f.vault.put(VaultCollection.path(entry), f.vault.tag(entry), false, "User edit".getBytes(UTF_8));
        });
        assertEquals(1, f.run().review());
        assertEquals("LAYOUT", f.current().known().get(local).problem());
        assertArrayEquals("User edit".getBytes(UTF_8), f.read(local));
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void prosePreservesGeneratedImagesAndChangingAnAnnotatedTableRetainsBothInputs() throws Exception {
        var f = new Fixture(false);
        var photo = f.picture("Studio/Map.png");
        String initial = "# Prose\r\n\r\n| City | Hours |\r\n| --- | ---: |\r\n| Oslo | 5 |"
                + "\r\n\r\n```mermaid\r\nflowchart LR\r\nA --> B\r\n```\r\n\r\n![[Map.png]]";
        f.write(initial.getBytes(UTF_8));
        assertEquals(3, f.run().accepted());
        var accepted = f.accepted(f.note);
        assertEquals(3, accepted.figures().size());
        assertEquals(photo, accepted.figures().getLast().sourceAsset());
        assertTrue(accepted.previews().isEmpty());
        assertArrayEquals(initial.getBytes(UTF_8), f.read());
        String edited = initial.replace("Prose", "Report");
        f.write(edited.getBytes(UTF_8));
        assertEquals(1, f.run().accepted());
        var latest = f.accepted(f.note);
        assertEquals(accepted.figures(), latest.figures());
        assertArrayEquals(edited.getBytes(UTF_8), f.read());

        var library = f.library();
        var remote = latest.notebook().document();
        var target = new Target(f.owner, f.current().account(), f.note, remote, UUID.randomUUID(),
                library.root(), library.metadata(remote).revision());
        var page = latest.figures().getFirst().page();
        var annotated = RemarkableNotebookTest.annotate(latest.notebook(), page);
        notebook(library, target, annotated).orElseThrow().send(f.independent(target));
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        var stored = f.accepted(f.note);
        assertEquals(1, stored.previews().size());
        assertEquals(page, stored.previews().getFirst().page());
        assertEquals(1, stored.previews().getFirst().strokes());
        assertEquals(1, stored.previews().getFirst().images());
        assertArrayEquals(edited.getBytes(UTF_8), stored.typed(f.read()));
        assertEquals(3, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());

        var newer = new String(f.read(), UTF_8).replace("Oslo | 5", "Oslo | 8").getBytes(UTF_8);
        f.write(newer);
        assertEquals(1, f.run().review());
        assertEquals("LAYOUT", f.current().known().get(f.note).problem());
        assertArrayEquals(newer, f.read());
        var view = f.observe().page(0, null);
        assertFalse(view.body().path("canUseLocal").asBoolean());
        assertTrue(view.body().path("canUseCloud").asBoolean());
        assertFalse(view.body().has("localLayout"));
        var table = f.observe().page(1, view.etag()).body();
        assertFalse(table.path("localLayout").path("unavailable").asBoolean(true));
        assertEquals(1, table.at("/localLayout/panels").size());
        assertNotEquals(table.at("/cloudLayout/panels/0"), table.at("/localLayout/panels/0"));
        assertEquals(1, f.observe().page(2, view.etag()).body().at("/localLayout/panels").size());
        assertThrows(ApiFailure.class, () -> f.resolve(view.etag(), "LOCAL", null));
        assertEquals(1, f.run().review());
        assertTrue(f.service.puts.isEmpty());
        assertEquals(annotated.member(remote + "/" + page + ".rm"),
                f.accepted(f.note).notebook().member(remote + "/" + page + ".rm"));
        var ready = f.observe().page(0, null);
        f.replace(photo, swatch(1, 0x00aa00));
        assertEquals(412, assertThrows(ApiFailure.class, () -> f.resolve(ready.etag(), "CLOUD", null)).status);
        assertFalse(f.observe().page(0, null).body().path("canUseCloud").asBoolean());
        assertArrayEquals(newer, f.read());
        f.replace(photo, RemarkableNotebookTest.image());
        f.resolve(f.observe().page(0, null).etag(), "CLOUD", null);
        assertArrayEquals(stored.source(), f.read());
        assertEquals(3, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
        assertEquals(stored.previews(), f.accepted(f.note).previews());
        assertTrue(RemarkableMerge.sameMembers(annotated, f.accepted(f.note).notebook()));
    }

    @Test void onlyAnApprovedGeneratedRasterMayChangeWithItsMarkdownAndNeitherDirectionEchoes() throws Exception {
        var f = new Fixture(false);
        var original = "| City | Hours |\n| --- | ---: |\n| Oslo | 5 |\n\n![[photo.png]]";
        f.picture("Studio/photo.png");
        f.write(original.getBytes(UTF_8));
        assertEquals(3, f.run().accepted());
        var base = f.accepted(f.note);
        var edit = original.replace("Oslo | 5", "Oslo | 8").getBytes(UTF_8);
        var id = base.baseline().identity();
        var change = RemarkableMerge.compare(id, base, edit, base.notebook(), UUID.randomUUID(), RemarkablePanels.EMPTY);
        assertEquals(RemarkableMerge.Issue.NONE, change.issue());
        var library = f.library();
        var target = new Target(f.owner, f.current().account(), f.note, id.notebook(), UUID.randomUUID(),
                library.root(), library.metadata(id.notebook()).revision());
        // A change to even the right PNG without the source/layout proof remains forbidden.
        assertEquals(Problem.UNSAFE, assertThrows(Failure.class,
                () -> notebook(library, target, change.cloudEdit())).problem);
        f.write(edit);
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        var first = f.accepted(f.note);
        assertArrayEquals(edit, first.source());
        assertEquals(1, f.service.puts.stream().filter(name -> name.endsWith(".png")).count());
        assertEquals(base.figures().getLast(), first.figures().getLast());
        assertNotEquals(base.figures().getFirst().imageHash(), first.figures().getFirst().imageHash());
        f.service.puts.clear();
        assertEquals(3, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());

        var remote = original.replace("Oslo | 5", "Oslo | 7").getBytes(UTF_8);
        f.tablet(edit, remote);
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        assertArrayEquals(remote, f.read());
        var second = f.accepted(f.note);
        assertEquals(first.figures().getLast(), second.figures().getLast());
        assertNotEquals(first.figures().getFirst().imageHash(), second.figures().getFirst().imageHash());
        assertEquals(1, f.service.puts.stream().filter(name -> name.endsWith(".png")).count());
        assertFalse(f.service.puts.stream().anyMatch(name -> name.endsWith(".rm")));
        f.service.puts.clear();
        assertEquals(3, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
    }

    private static byte[] swatch(int width, int rgb) throws IOException {
        var image = new java.awt.image.BufferedImage(width, 1, java.awt.image.BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, rgb);
        var out = new java.io.ByteArrayOutputStream();
        assertTrue(javax.imageio.ImageIO.write(image, "PNG", out));
        return out.toByteArray();
    }

    @Test void sameAssetRefreshCombinesWithPeerProseAndConfirmsOnlyTheBytesSent() throws Exception {
        var f = new Fixture(false);
        var photo = f.picture("Studio/Map.png");
        f.picture("Studio/Other.png");
        var source = "Trip\n\n![Map](Map.png)\n\n![[Other.png]]";
        f.write(source.getBytes(UTF_8));
        assertEquals(3, f.run().accepted());
        var base = f.accepted(f.note);
        var page = base.notebook().pages().get(1);
        var member = page.placements().getFirst().member();
        var prose = source.replace("Trip", "Tour").getBytes(UTF_8);
        f.tablet(source.getBytes(UTF_8), prose);
        var green = swatch(1, 0x008800);
        f.replace(photo, green);
        f.service.puts.clear();
        f.service.lose = true;
        assertEquals(Problem.UNCERTAIN, assertThrows(Failure.class, f::run).problem);
        f.service.lose = false;
        assertArrayEquals(prose, f.read());
        assertTrue(f.current().known().get(f.note).pending());
        assertEquals(java.util.List.of(member), f.service.puts.stream().filter(name -> name.endsWith(".png")).toList());
        assertFalse(f.service.puts.stream().anyMatch(name -> name.endsWith(".rm")));

        var blue = swatch(1, 0x0000aa);
        f.replace(photo, blue);
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        assertTrue(f.service.puts.isEmpty(), "Confirmation must read back the first update without replaying it");
        var sent = f.accepted(f.note);
        assertArrayEquals(green, RemarkableReview.bytes(sent.notebook().member(member)));
        assertTrue(f.current().known().get(f.note).imageChanged());
        assertEquals(1, f.run().accepted());
        var latest = f.accepted(f.note);
        assertArrayEquals(blue, RemarkableReview.bytes(latest.notebook().member(member)));
        assertEquals(photo, latest.figures().getFirst().sourceAsset());
        assertEquals(base.figures().getLast(), latest.figures().getLast());
        assertEquals(page, latest.notebook().pages().get(1));
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        f.service.puts.clear();
        assertEquals(3, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void substitutedResizedOrAnnotatedAttachmentsRetainTheOriginalAndRejectPublication() throws Exception {
        for (String kind : java.util.List.of("substitution", "resize", "annotation", "truncated")) {
            var f = new Fixture(false);
            var photo = f.picture("Studio/Photo.png");
            f.write("![[Photo.png]]".getBytes(UTF_8));
            assertEquals(3, f.run().accepted());
            var base = f.accepted(f.note);
            if (kind.equals("substitution")) {
                f.moveLocal(photo, "Studio/Old.png");
                photo = f.picture("Studio/Photo.png");
            }
            if (kind.equals("annotation")) {
                var remote = base.notebook().document();
                var library = f.library();
                var target = new Target(f.owner, f.current().account(), f.note, remote, UUID.randomUUID(),
                        library.root(), library.metadata(remote).revision());
                var ink = RemarkableNotebookTest.annotate(base.notebook(), base.figures().getFirst().page());
                notebook(library, target, ink).orElseThrow().send(f.independent(target));
            }
            byte[] replacement = kind.equals("truncated") ? java.util.Arrays.copyOf(RemarkableNotebookTest.image(), 35)
                    : swatch(kind.equals("resize") ? 2 : 1, 0x009999);
            f.replace(photo, replacement);
            f.service.puts.clear();
            assertEquals(1, f.run().review(), kind);
            var state = f.current().known().get(f.note);
            assertEquals("LAYOUT", state.problem(), kind);
            assertTrue(state.conflict(), kind);
            assertArrayEquals(replacement, f.read(photo));
            assertEquals(base.notebook().original(), f.accepted(f.note).notebook().original());
            assertTrue(f.service.puts.isEmpty(), kind);
        }
    }

    @Test void attachmentRefreshRechecksTheVaultBeforeSendingTheRoot() throws Exception {
        var f = new Fixture(false);
        var photo = f.picture("Studio/Map.png");
        f.write("![[Map.png]]".getBytes(UTF_8));
        assertEquals(3, f.run().accepted());
        var prior = f.service.root;
        f.replace(photo, swatch(1, 0xaa0000));
        var latest = swatch(1, 0x008800);
        f.service.puts.clear();
        f.service.intercept = request -> {
            if (request.filename() != null && request.filename().endsWith(".png")) f.replace(photo, latest);
            return null;
        };
        assertEquals(1, f.run().deferred());
        assertEquals(prior, f.service.root);
        assertFalse(f.service.puts.contains("root"));
        assertFalse(f.current().known().get(f.note).pending());
        f.service.intercept = request -> null;
        assertEquals(1, f.run().accepted());
        assertEquals(JournalMarkdown.hash(latest), f.accepted(f.note).figures().getFirst().imageHash());
    }

    @Test void firstChecklistAfterAPlainUploadBecomesEditableWithoutReplacingTheNotebook() throws Exception {
        var f = new Fixture(false);
        var original = "Pack the bag\n";
        f.write(original.getBytes(UTF_8));
        assertEquals(3, f.run().accepted());
        var before = f.accepted(f.note);
        var revised = ("* [ ] " + original).getBytes(UTF_8);
        f.write(revised);
        assertEquals(1, f.run().accepted());
        var after = f.accepted(f.note);
        var text = RemarkableText.read(after.notebook());
        var paragraph = before.baseline().spans().getFirst().anchor();
        assertEquals(before.baseline().identity(), after.baseline().identity());
        assertEquals(paragraph, after.baseline().spans().getFirst().anchor());
        assertEquals(RemarkableMarkup.OPEN, text.style(paragraph));
        assertArrayEquals(original.getBytes(UTF_8), text.initialSource(after.baseline().identity()).orElseThrow());
        assertArrayEquals(revised, after.source());
        assertEquals(0, f.run().accepted());
    }

    @Test void firstPassPublishesASizedTaskScreenshotAndAPercentEncodedDiagramAndKeepsThemOnCheckoff()
            throws Exception {
        var f = new Fixture(false);
        store.transaction(f.owner, () -> f.vault.mkdir(new VaultPath("Reference Files")));
        var screenshot = f.picture("Reference Files/View 01.02.03.png");
        var diagram = f.picture("Studio/Workspace layout.drawio.png");
        // Use an editable two-page draw.io export, including the original embedded diagram metadata.
        var drawing = java.nio.file.Files.readAllBytes(java.nio.file.Path.of(
                "../web/tests/fixtures/drawio/two-pages.drawio.png"));
        f.replace(diagram, drawing);
        var raster = new java.awt.image.BufferedImage(600, 300, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var bytes = new java.io.ByteArrayOutputStream();
        assertTrue(javax.imageio.ImageIO.write(raster, "PNG", bytes));
        f.replace(screenshot, bytes.toByteArray());
        var body = "Review ==changes==\n\n" + "* [x] Reviewed item\n".repeat(30)
                + "\n---\n\n* [ ] Check the toolbar.![[Reference Files/View 01.02.03.png|200]]"
                + "\n\n---\n\n![Layout](Workspace%20layout.drawio.png)";
        f.write(body.getBytes(UTF_8));
        assertEquals(3, f.run().accepted());
        var mapping = f.current().known().get(f.note);
        var remote = f.library().download(mapping.remote(), mapping.revision());
        assertEquals(3, remote.pages().size());
        var picture = remote.pages().get(1).placements().getFirst();
        assertArrayEquals(bytes.toByteArray(), RemarkableReview.bytes(remote.member(picture.member())));
        assertEquals(200f, picture.vertices().get(1).x() - picture.vertices().get(0).x(), 0.01f);
        assertEquals(100f, picture.vertices().get(2).y() - picture.vertices().get(0).y(), 0.01f);
        var layout = remote.pages().get(2).placements().getFirst();
        assertArrayEquals(drawing, RemarkableReview.bytes(remote.member(layout.member())));
        var saved = f.accepted(f.note);
        assertEquals(java.util.List.of(screenshot, diagram), saved.figures().stream()
                .map(RemarkableIllustrations.Figure::sourceAsset).toList());
        f.service.puts.clear();
        var checked = body.replace("[ ] Check", "[x] Check").getBytes(UTF_8);
        f.write(checked);
        assertEquals(1, f.run().accepted());
        assertFalse(f.service.puts.stream().anyMatch(name -> name.endsWith(".png")));
        assertEquals(remote.pages().subList(1, 3), f.accepted(f.note).notebook().pages().subList(1, 3));
        assertArrayEquals(checked, f.accepted(f.note).source());
        f.write(body.replace("|200", "|300").getBytes(UTF_8));
        assertEquals(1, f.run().review());
        assertEquals("LAYOUT", f.current().known().get(f.note).problem());
    }

    @Test void aNewTabletParagraphBeforeAPictureDoesNotBlockTheNextPngUpdate() throws Exception {
        var f = new Fixture(false);
        var map = f.picture("Studio/Map.png");
        var original = "Walk\n\n![Map](Map.png)".getBytes(UTF_8);
        var changed = "Walk\nAt dawn\n\n![Map](Map.png)".getBytes(UTF_8);
        f.write(original);
        assertEquals(3, f.run().accepted());
        var page = f.accepted(f.note).notebook().pages().getLast();
        var member = page.placements().getFirst().member();
        var lease = f.claim();
        f.work.release(lease);
        var oldImages = store.transaction(f.owner, () -> store.find(RemarkableWork.TYPE, lease.job()).orElseThrow()
                .get("images")).deepCopy();
        f.tablet(original, changed);
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        assertArrayEquals(changed, f.read());
        assertTrue(f.service.puts.isEmpty());

        // New imports advance the link. Older installations retained the previous line in the work row.
        store.transaction(f.owner, () -> {
            var row = new RemarkableState(store, RemarkableWork.TYPE, lease.job());
            var state = row.read();
            assertEquals(oldImages.at("/0/link/line").asInt() + 1, state.at("/images/0/link/line").asInt());
            state.set("images", oldImages);
            row.save(state);
            return null;
        });
        var next = swatch(1, 0x007777);
        f.replace(map, next);
        assertEquals(1, f.run().accepted(), "Update the picture at the moved paragraph");
        var current = f.accepted(f.note);
        assertArrayEquals(changed, current.source());
        assertEquals(page, current.notebook().pages().getLast());
        assertArrayEquals(next, RemarkableReview.bytes(current.notebook().member(member)));
        assertEquals(3, f.run().unchanged());
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        assertFalse(f.service.puts.stream().anyMatch(name -> name.endsWith(".rm")));
    }

    @Test void linkedPngsAreOwnedDependenciesAndAnInvalidImageEditHoldsTheNativeCopy() throws Exception {
        var f = new Fixture(false);
        var chart = f.picture("Studio/City hall.png");
        var map = f.picture("Map.png");
        f.picture("Studio/unrelated.png");
        var source = "Trip\n\n![City](City%20hall.png)\n\n![[Map.png]]";
        f.write(source.getBytes(UTF_8));
        assertEquals(3, f.run().accepted());
        assertEquals(3, f.current().known().size());
        var saved = f.accepted(f.note);
        assertTrue(saved.previews().isEmpty());
        assertEquals(java.util.List.of(chart, map), saved.figures().stream()
                .map(RemarkableIllustrations.Figure::sourceAsset).toList());
        for (var image : saved.figures()) {
            String member = saved.notebook().document() + "/" + image.page() + "/" + image.asset() + ".png";
            assertArrayEquals(RemarkableNotebookTest.image(), RemarkableReview.bytes(saved.notebook().member(member)));
        }
        f.write(source.replace("Trip", "Report").getBytes(UTF_8));
        assertEquals(1, f.run().accepted());
        assertEquals(saved.figures(), f.accepted(f.note).figures());
        f.service.puts.clear();
        f.replace(chart);
        assertTrue(f.current().known().get(f.note).imageChanged());
        assertEquals(1, f.run().review());
        assertEquals("LAYOUT", f.current().known().get(f.note).problem());
        var first = f.observe().page(0, null);
        assertFalse(first.body().path("canUseLocal").asBoolean());
        var invalid = f.observe().page(1, first.etag()).body();
        assertTrue(invalid.at("/localLayout/unavailable").asBoolean());
        assertEquals(0, invalid.at("/localLayout/panels").size());
        assertEquals(1, f.observe().page(2, first.etag()).body().at("/localLayout/panels").size());
        assertEquals(saved.figures(), f.accepted(f.note).figures());
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void aLayoutDecisionTracksTheLinkedPictureThroughConfirmationButIgnoresUnrelatedFiles() throws Exception {
        var f = new Fixture(false);
        var picture = f.picture("Studio/Map.png");
        var other = f.picture("Studio/Other.png");
        var source = "Trip\n\n![Map](Map.png)".getBytes(UTF_8);
        f.write(source);
        assertEquals(3, f.run().accepted());
        f.service.puts.clear();
        f.replace(picture, swatch(2, 0xff0000)); // Different width. Preserve both layouts.
        assertEquals(1, f.run().review());
        var first = f.observe().page(0, null);
        assertFalse(first.body().path("updated").asBoolean());
        f.replace(other);
        assertEquals(first.etag(), f.observe().page(0, null).etag());

        // Both versions differ from the common PNG. A single "changed" flag cannot distinguish them.
        f.replace(picture, swatch(2, 0x008800));
        assertEquals(412, assertThrows(ApiFailure.class, () -> f.resolve(first.etag(), "BOTH", null)).status);
        var fresh = f.observe();
        var page = fresh.page(0, null);
        assertTrue(page.body().path("updated").asBoolean());
        assertEquals(412, assertThrows(ApiFailure.class, () -> fresh.page(1, first.etag())).status);
        var picturePage = inputs.validate("RemarkableComparison", fresh.page(1, page.etag()).body());
        var raster = picturePage.at("/localLayout/panels/0").binaryValue();
        try (var stream = new java.io.ByteArrayInputStream(raster)) {
            var preview = javax.imageio.ImageIO.read(stream);
            assertEquals(2, preview.getWidth());
            assertEquals(0x008800, preview.getRGB(0, 0) & 0xffffff);
        }
        var decision = fresh.review().choose(object().put("choice", "BOTH"), page.etag());
        fresh.confirm();
        f.moveLocal(picture, "Studio/Moved.png");
        f.picture("Studio/Map.png");
        assertEquals(412, assertThrows(ApiFailure.class, () -> store.transaction(f.owner,
                () -> f.reviews.apply(fresh, decision))).status);
        assertTrue(f.current().known().get(f.note).conflict());
        var replacement = f.observe();
        var unavailable = replacement.page(1, replacement.page(0, null).etag()).body();
        assertTrue(unavailable.at("/localLayout/unavailable").asBoolean());
        assertEquals(0, unavailable.at("/localLayout/panels").size());
        assertEquals(1, unavailable.at("/cloudLayout/panels").size());
        assertArrayEquals(source, f.read());
        assertEquals("Check (reMarkable).rmdoc", f.resolve(f.observe().page(0, null).etag(), "BOTH", null)
                .body().path("copyName").asText());
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void removingAnAmbiguousImageNameAllowsTheOriginalMarkdownToSync() throws Exception {
        var f = new Fixture(false);
        f.picture("Studio/map.png");
        var duplicate = f.picture("map.png");
        f.write("![[map.png]]".getBytes(UTF_8));
        assertEquals(1, f.run().review());
        var issue = f.progress().body().at("/issues/0");
        assertEquals("ATTACHMENT", issue.path("reason").asText());
        assertFalse(issue.path("comparison").asBoolean());
        assertFalse(issue.toString().contains("map.png"));
        var held = f.current().known().get(f.note);
        assertNull(held.revision());
        assertFalse(f.service.puts.stream().anyMatch(file -> file.endsWith(".png")));
        store.transaction(f.owner, () -> {
            var file = f.vault.get(duplicate);
            f.vault.delete(file, f.vault.tag(file));
            return null;
        });
        assertEquals(1, f.run().accepted());
        assertEquals(held.remote(), f.current().known().get(f.note).remote());
        assertEquals(1, f.accepted(f.note).figures().size());
        assertEquals(0, f.run().accepted());
    }

    @Test void statusDoesNotClaimSuccessWhileANewerTabletEditIsWaitingForALease() throws Exception {
        var f = new Fixture(false);
        var scheduler = f.schedule();
        scheduler.execute(scheduler.claim(f.owner).orElseThrow());
        var previous = f.progress().body().get("lastSuccess");
        var edited = new String(SOURCE, UTF_8).replace("Første", "Andre").getBytes(UTF_8);
        f.tablet(SOURCE, edited);
        var busy = f.claim();
        f.request();
        scheduler.execute(scheduler.claim(f.owner).orElseThrow());
        var waiting = f.progress().body();
        assertArrayEquals(SOURCE, f.read());
        assertEquals("QUEUED", waiting.path("phase").asText());
        assertEquals(previous, waiting.get("lastSuccess"));

        f.work.release(busy);
        f.request();
        scheduler.execute(scheduler.claim(f.owner).orElseThrow());
        assertArrayEquals(edited, f.read());
        assertEquals("UP_TO_DATE", f.progress().body().path("phase").asText());
    }

    @Test void aRejectedWriteDoesNotLetLaterChildrenFollowAnAncestorOutOfScope() throws Exception {
        checkMovedAncestor(false);
    }

    @Test void aConfirmedWriteDoesNotLetLaterChildrenFollowAnAncestorOutOfScope() throws Exception {
        checkMovedAncestor(true);
    }

    private void checkMovedAncestor(boolean accepted) throws Exception {
        var f = new Fixture(false);
        var hill = f.mkdir("Studio/Hill");
        f.mkdir("Studio/Hill/Camp");
        f.mkdir("Studio/Valley");
        f.mkdir("Studio/Valley/Camp");
        var first = store.transaction(f.owner, () -> VaultCollection.id(
                f.vault.put(new VaultPath("Studio/Hill/Camp/A.md"), null, true, SOURCE)));
        var next = store.transaction(f.owner, () -> VaultCollection.id(
                f.vault.put(new VaultPath("Studio/Hill/Camp/B.md"), null, true, SOURCE)));
        var other = store.transaction(f.owner, () -> VaultCollection.id(
                f.vault.put(new VaultPath("Studio/Valley/Camp/C.md"), null, true, SOURCE)));
        f.run();
        var edited = new String(SOURCE, UTF_8).replace("Første", "Siste").getBytes(UTF_8);
        f.replace(first, edited);
        f.replace(next, edited);
        f.replace(other, edited);
        var prefix = f.current().known().get(next).remote() + "/";
        f.service.puts.clear();
        var before = f.service.generation;
        Runnable move = () -> {
            // The fixture checks each read against the most recent session. Resume the worker's after the peer call.
            int active = f.service.reads.sessions;
            f.tabletMove(hill, VaultIndex.ROOT, "Hill");
            f.service.reads.sessions = active;
        };
        if (accepted) {
            var read = f.service.reads.intercept;
            f.service.reads.intercept = request -> {
                if (f.service.generation != before) {
                    f.service.reads.intercept = read;
                    move.run();
                }
                return read.apply(request);
            };
        } else {
            f.service.intercept = request -> {
                if (request.filename() == null) {
                    f.service.intercept = ignored -> null;
                    move.run();
                }
                return null;
            };
        }
        var result = f.run();
        assertArrayEquals(accepted ? edited : SOURCE, f.accepted(first).source());
        assertTrue(f.service.puts.stream().noneMatch(name -> name.startsWith(prefix)));
        assertArrayEquals(SOURCE, f.accepted(next).source());
        assertArrayEquals(edited, f.read(next));
        assertArrayEquals(edited, f.accepted(other).source());
        assertTrue(result.deferred() > 0);
        assertEquals(before + (accepted ? 3 : 2), f.service.generation);
        var paused = f.run();
        assertEquals(1, paused.review());
        assertEquals(0, paused.deferred(), "Children behind a held folder should not trigger fast retries");
        assertEquals("MOVED", f.current().known().get(hill).problem());
        assertEquals(new VaultPath("Studio/Hill/Camp/B.md"), f.path(next));
        assertEquals(before + (accepted ? 3 : 2), f.service.generation);
        f.tabletMove(hill, f.folder, "Hill");
        f.run();
        assertArrayEquals(edited, f.accepted(next).source());
        assertEquals(before + 5, f.service.generation);
    }

    @Test void aResumedPassRechecksTheCloudFolderAndRestartsIfTheNextEntryHasGone() throws Exception {
        var f = new Fixture(false);
        f.run();
        var edited = new String(SOURCE, UTF_8).replace("Første", "Siste").getBytes(UTF_8);
        f.write(edited);
        f.tabletMove(f.folder, VaultIndex.ROOT, "Cabin");
        f.service.puts.clear();
        var sync = new RemarkableSync(f.work, f.service);
        assertTrue(sync.run(f.owner, f.note).counts().deferred() > 0);
        assertTrue(f.service.puts.isEmpty());
        assertArrayEquals(SOURCE, f.accepted(f.note).source());
        assertArrayEquals(edited, f.read());

        sync.run(f.owner, UUID.randomUUID());
        assertEquals(new VaultPath("Cabin"), f.path(f.folder));
        f.run();
        assertArrayEquals(edited, f.accepted(f.note).source());
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
    }

    @Test void retryingMissingPicturesCannotStarveALaterNoteAcrossWorkerRestarts() throws Exception {
        var f = new Fixture(false);
        var first = store.transaction(f.owner, () -> {
            UUID id = null;
            for (int i = 0; i < 51; i++) {
                var source = "![map](missing" + i + ".png)";
                var entry = f.vault.put(new VaultPath("Studio/Blocked" + i + ".md"), null, true, source.getBytes(UTF_8));
                if (i == 0) id = VaultCollection.id(entry);
            }
            return id;
        });
        var initial = f.schedule();
        initial.execute(initial.claim(f.owner).orElseThrow());
        var held = f.current().known().get(first);
        assertEquals("ATTACHMENT", held.problem());
        assertFalse(f.current().known().containsKey(f.note));
        assertEquals(2, f.service.puts.stream().filter("root"::equals).count());

        f.request();
        var replacement = f.schedule();
        replacement.execute(replacement.claim(f.owner).orElseThrow());
        assertTrue(f.current().known().containsKey(f.note), "The later note must get a turn before retrying the same links");
        assertArrayEquals(SOURCE, f.accepted(f.note).source());
        assertEquals(51, f.progress().body().path("review").asInt());
        assertEquals(3, f.service.puts.stream().filter("root"::equals).count());

        var repaired = f.picture("Studio/missing0.png");
        f.request();
        var next = f.schedule();
        next.execute(next.claim(f.owner).orElseThrow());
        assertEquals(held.remote(), f.current().known().get(first).remote());
        assertEquals(repaired, f.accepted(first).figures().getFirst().sourceAsset());
        assertEquals(50, f.progress().body().path("review").asInt());
        assertEquals(4, f.service.puts.stream().filter("root"::equals).count());
    }

    @Test void repairingAnUnreadablePngRetriesTheFirstUploadWithoutEditingTheNote() throws Exception {
        var f = new Fixture(false);
        var picture = f.picture("Studio/chart.png");
        f.replace(picture, java.util.Arrays.copyOf(RemarkableNotebookTest.image(), 35));
        f.write("![diagram](chart.png)".getBytes(UTF_8));
        assertEquals(1, f.run().review());
        var held = f.current().known().get(f.note);
        assertEquals("ATTACHMENT", held.problem());
        assertEquals(1, f.run().review());
        assertNull(held.revision());
        assertFalse(f.service.puts.stream().anyMatch(file -> file.endsWith(".png")));
        f.replace(picture, RemarkableNotebookTest.image());
        assertEquals(1, f.run().accepted());
        assertEquals(held.remote(), f.current().known().get(f.note).remote());
        assertEquals(picture, f.accepted(f.note).figures().getFirst().sourceAsset());
        assertEquals(0, f.run().accepted());
    }

    @Test void missingExcludedAmbiguousAndEscapingReferencesCannotPublishAPartialNotebook() throws Exception {
        var f = new Fixture(false);
        var other = new Fixture(false);
        other.picture("Studio/map.png");
        f.write("![[map.png]]".getBytes(UTF_8));
        assertEquals(1, f.run().review());
        assertEquals("ATTACHMENT", f.current().known().get(f.note).problem());
        f.service.puts.clear();
        var hidden = store.transaction(f.owner, () -> VaultCollection.id(f.vault.mkdir(new VaultPath("Studio/Private"))));
        f.picture("Studio/Private/map.png");
        store.transaction(f.owner, () -> {
            var scope = new RemarkableSelection(store, limits, f.auth.binding());
            var rules = object().put("paused", false);
            rules.putArray("included").add(f.folder.toString());
            rules.putArray("excluded").add(hidden.toString());
            return scope.save(scope.page(null, null, null, 0, 20).etag(), rules);
        });
        assertEquals(1, f.run().review());
        f.picture("Studio/photo.png");
        store.transaction(f.owner, () -> f.vault.put(new VaultPath("Studio/photo.png.md"), null, true, SOURCE));
        for (String invalid : java.util.List.of("![[photo.png]]", "![x](../../photo.png)",
                "![x](%2E%2E/photo.png)", "![x](Private%2Fmap.png)", "![x](Private/map.png)")) {
            f.write(invalid.getBytes(UTF_8));
            assertEquals(1, f.run().review(), invalid);
            assertNull(f.current().known().get(f.note).revision());
            assertFalse(f.service.puts.stream().anyMatch(file -> file.endsWith(".png")));
        }
        f.write("![[plan.png]]".getBytes(UTF_8));
        assertEquals(1, f.run().review());
        f.picture("Studio/plan.png");
        assertEquals(1, f.run().accepted());
        assertEquals(1, f.accepted(f.note).figures().size());
    }

    @Test void replacingAnImageDuringStagingStopsBeforeTheNextRootWrite() {
        var f = new Fixture(false);
        var image = f.picture("Studio/chart.png");
        f.write("![[chart.png]]".getBytes(UTF_8));
        f.service.intercept = request -> {
            if (request.filename() != null && request.filename().endsWith(".png")) f.replace(image);
            return null;
        };
        assertEquals(1, f.run().deferred());
        assertEquals(2, f.service.puts.stream().filter("root"::equals).count());
        var item = f.current().known().get(f.note);
        assertFalse(item.pending());
        assertNull(item.revision());
        assertFalse(f.library().entries().containsKey(item.remote().toString()));
    }

    /** Seed a confirmed export from the literal writer, before inline/sized PNGs and presentation versions. */
    private RemarkableCopy.Contents originalExport(Fixture f, byte[] markdown, boolean withLastImage) throws Exception {
        return previousExport(f, markdown, withLastImage, false);
    }

    private RemarkableCopy.Contents previousExport(Fixture f, byte[] markdown, boolean withLastImage, boolean formatted)
            throws Exception {
        f.write(markdown);
        f.select(false, true);
        assertEquals(2, f.run().accepted());
        f.select(false, false);
        var plan = f.current();
        var parent = plan.known().get(f.folder).remote();
        var title = plan.items().stream().filter(item -> item.local().equals(f.note)).findFirst().orElseThrow().title();
        var lease = f.claim();
        var plain = RemarkableNewNotebook.create(lease.note(), UUID.randomUUID(), lease.token(), parent, title, 2, markdown);
        if (formatted) plain = RemarkableTextEdit.typeset(lease.note(), plain, markdown, UUID.randomUUID(), false);
        var links = RemarkableImages.references(lease.note(), markdown);
        var attachments = f.work.images(lease, withLastImage ? java.util.List.of(links.getLast()) : java.util.List.of())
                .orElseThrow();
        var old = RemarkableIllustrations.addFigures(lease.note(), plain, lease.token(), markdown, attachments);
        var copy = RemarkableCopy.prepare(lease.note(), markdown, old.notebook(), RemarkablePanels.EMPTY, old.figures());
        var base = f.open(lease);
        var target = lease.target(base.root());
        var place = new RemarkableInventory.Place(parent, title);
        f.work.publish(lease, notebook(base, target, old.notebook()).orElseThrow(), copy,
                RemarkableInventory.Location.same(place), null);
        assertEquals(Outcome.CONFIRMED, f.work.reconcile(lease, f.open(lease)));
        setPresentationVersion(f, f.note, formatted ? 1 : null);
        f.service.puts.clear();
        return f.accepted(f.note);
    }

    private void setPresentationVersion(Fixture f, UUID local, Integer version) {
        var lease = f.work.claim(f.owner, local).orElseThrow();
        f.work.release(lease);
        store.transaction(f.owner, () -> {
            var row = new RemarkableState(store, RemarkableWork.TYPE, lease.job());
            var state = row.read();
            assertNotNull(state.remove("presentationVersion"));
            if (version != null) state.put("presentationVersion", version);
            else state.remove("createdHere");
            row.save(state);
            return null;
        });
    }

    @Test void newRulesRefreshAnUneditedNoteOnceAfterResumeWithoutTouchingItsPngOrSource() throws Exception {
        var f = new Fixture(false);
        f.picture("Studio/Map.png");
        String markdown = "# Fjell\r\n\r\nFørste **stopp**\r\n\r\n- [ ] Kart\r\n\r\n![[Map.png]]";
        var source = markdown.getBytes(UTF_8);
        var old = previousExport(f, source, true, true);
        assertEquals(7, old.baseline().paragraphs().size());
        assertEquals(1, f.progress().body().path("queued").asInt());
        f.select(true, false);
        var worker = f.schedule();
        assertTrue(worker.claim(f.owner).isEmpty());
        f.select(false, true);
        f.run();
        assertTrue(f.service.puts.isEmpty());
        f.select(false, false);
        worker.execute(worker.claim(f.owner).orElseThrow());
        var saved = f.accepted(f.note);
        assertArrayEquals(source, f.read());
        assertEquals(old.notebook().document(), saved.notebook().document());
        assertEquals(old.figures(), saved.figures());
        assertEquals(4, saved.baseline().paragraphs().size());
        assertTrue(old.baseline().paragraphs().containsAll(saved.baseline().paragraphs()));
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        assertEquals(1, f.service.puts.stream().filter(name -> name.endsWith(".rm")).count());
        assertFalse(f.service.puts.stream().anyMatch(name -> name.endsWith(".png")));
        assertEquals(0, f.progress().body().path("queued").asInt());
        var checked = markdown.replace("[ ]", "[x]").getBytes(UTF_8);
        f.tablet(source, checked);
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        assertArrayEquals(checked, f.read());
        assertEquals(3, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void aFormattingChangeWithNoVisibleEffectIsCheckedOnceAndSkipsImportedNotebooks() throws Exception {
        var f = new Fixture(false);
        var old = previousExport(f, "# Trip\n- [ ] Lunch".getBytes(UTF_8), false, true);
        var peer = f.addRemote(f.current().known().get(f.folder).remote(), "Peer", "# Trip\n\nLunch".getBytes(UTF_8), true);
        assertEquals(1, f.discover(null).imported());
        var local = f.local(peer);
        setPresentationVersion(f, local, 1);
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        assertTrue(RemarkableMerge.sameMembers(old.notebook(), f.accepted(f.note).notebook()));
        assertEquals(3, f.accepted(local).baseline().paragraphs().size());
        assertEquals(4, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void aPeerEditIsAcceptedBeforeRefreshingAndALostFormattingResponseIsNeverReplayed() throws Exception {
        var f = new Fixture(false);
        var source = "# Tur\n\n- [ ] Ta med **kart**".getBytes(UTF_8);
        var checked = "# Tur\n\n- [x] Ta med **kart**".getBytes(UTF_8);
        previousExport(f, source, false, true);
        f.tablet(source, checked);
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        assertArrayEquals(checked, f.read());
        assertTrue(f.service.puts.isEmpty());
        assertEquals(1, f.progress().body().path("queued").asInt());
        f.service.lose = true;
        assertEquals(Problem.UNCERTAIN, assertThrows(Failure.class, f::run).problem);
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        f.service.lose = false;
        f.service.puts.clear();
        assertEquals(1, new RemarkableSync(new RemarkableWork(store, limits, KEY), f.service).run(f.owner).accepted());
        var saved = f.accepted(f.note);
        assertEquals(2, saved.baseline().paragraphs().size());
        assertEquals(RemarkableMarkup.CHECKED, RemarkableText.read(saved.notebook())
                .style(saved.baseline().paragraphs().getLast().anchor()));
        assertArrayEquals(checked, f.read());
        assertEquals(3, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void aFormattingChangeCannotReflowTheTextBeneathAPenStroke() throws Exception {
        var f = new Fixture(false);
        var source = "# Hike\n\nMeeting point".getBytes(UTF_8);
        var old = previousExport(f, source, false, true);
        var library = f.library();
        var remote = old.notebook().document();
        var page = old.notebook().pages().getFirst().id();
        var annotated = RemarkableNotebookTest.annotate(old.notebook(), page);
        var target = new Target(f.owner, f.current().account(), f.note, remote, UUID.randomUUID(),
                library.root(), library.metadata(remote).revision());
        notebook(library, target, annotated).orElseThrow().send(f.independent(target));
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        var withPreview = f.read();
        assertEquals(1, f.run().accepted());
        assertEquals(3, f.run().unchanged());
        assertTrue(RemarkableMerge.sameMembers(annotated, f.accepted(f.note).notebook()));
        assertArrayEquals(withPreview, f.read());
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void stalePresentationSurvivesASimultaneousLocalEditAndAConflictDecision() throws Exception {
        var f = new Fixture(false);
        var source = "# Tide\n\nArrival at noon.".getBytes(UTF_8);
        var tablet = "# Tide\n\nArrival at dawn.".getBytes(UTF_8);
        var local = "# Tide\n\nArrival at dusk.".getBytes(UTF_8);
        previousExport(f, source, false, true);
        f.tablet(source, tablet);
        f.write(local);
        f.service.puts.clear();
        assertEquals(1, f.run().review());
        assertEquals(1, f.run().review());
        assertTrue(f.service.puts.isEmpty());
        assertArrayEquals(local, f.read());
        f.resolve(f.observe().page(0, null).etag(), "LOCAL", null);
        assertEquals(1, f.run().accepted());
        assertEquals(1, f.progress().body().path("queued").asInt());
        assertEquals(1, f.run().accepted());
        var saved = f.accepted(f.note);
        assertEquals(2, saved.baseline().paragraphs().size());
        assertArrayEquals(local, saved.source());
        assertEquals(3, f.run().unchanged());
    }

    @Test void upgradesTheFirstExportInPlaceIncludingAnInlinePictureWithoutReplacingAnExistingPage() throws Exception {
        var f = new Fixture(false);
        var first = f.picture("Studio/Map.png");
        var last = f.picture("Studio/Route plan.drawio.png");
        String text = "# Hike\n* [ ] Pack the **blue** bag 🐦 ![[Map.png|200]]\n\n![Route](Route%20plan.drawio.png)";
        var source = text.getBytes(UTF_8);
        var old = originalExport(f, source, true);
        assertEquals(1, old.figures().size());
        assertFalse(f.current().known().get(f.note).createdHere());
        assertEquals(1, f.run().accepted());
        assertTrue(f.current().known().get(f.note).createdHere());
        var saved = f.accepted(f.note);
        assertEquals(old.notebook().document(), saved.notebook().document());
        assertEquals(3, saved.baseline().paragraphs().size());
        assertTrue(old.baseline().paragraphs().containsAll(saved.baseline().paragraphs()));
        assertEquals(3, saved.notebook().pages().size());
        assertEquals(first, saved.figures().getFirst().sourceAsset());
        assertEquals(last, saved.figures().getLast().sourceAsset());
        assertEquals(old.figures().getFirst(), saved.figures().getLast());
        String content = saved.notebook().document() + ".content";
        var originalPages = MAPPER.readTree(RemarkableReview.bytes(old.notebook().member(content))).at("/cPages/pages");
        var revisedPages = MAPPER.readTree(RemarkableReview.bytes(saved.notebook().member(content))).at("/cPages/pages");
        assertEquals(originalPages.get(0), revisedPages.get(0));
        assertEquals(originalPages.get(1), revisedPages.get(2));
        assertNotEquals(revisedPages.at("/1/idx/timestamp"), revisedPages.at("/2/idx/timestamp"));
        assertEquals(1, f.service.puts.stream().filter(s -> s.endsWith(".png")).count());
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        var screen = RemarkableText.read(saved.notebook());
        assertEquals(6, screen.style(saved.baseline().spans().get(1).anchor()));
        assertArrayEquals(source, f.read());
        f.service.puts.clear();
        assertEquals(3, new RemarkableSync(new RemarkableWork(store, limits, KEY), f.service).run(f.owner).unchanged());
        assertTrue(f.service.puts.isEmpty());

        var checked = text.replace("[ ]", "[x]").getBytes(UTF_8);
        f.tablet(source, checked);
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        assertArrayEquals(checked, f.read());
        assertEquals(saved.figures().getLast(), f.accepted(f.note).figures().getLast());
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void aVerifiedOriginalWithNoMarkupStillParticipatesInFutureFormattingChecks() throws Exception {
        var f = new Fixture(false);
        originalExport(f, "Fjord".getBytes(UTF_8), false);
        assertEquals(1, f.run().accepted());
        assertTrue(f.current().known().get(f.note).createdHere());
        assertEquals(3, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void missingInitialImageCanBeRestoredWithoutEditingTheNoteOrLosingTheOriginal() throws Exception {
        var f = new Fixture(false);
        var source = "* [ ] Bring ![[Map.png|200]]".getBytes(UTF_8);
        var old = originalExport(f, source, false);
        assertEquals(1, f.run().review());
        assertEquals("ATTACHMENT", f.current().known().get(f.note).problem());
        assertTrue(f.service.puts.isEmpty());
        assertTrue(RemarkableMerge.sameMembers(old.notebook(), f.accepted(f.note).notebook()));
        var picture = f.picture("Studio/Map.png");
        assertEquals(1, f.run().accepted());
        assertEquals(picture, f.accepted(f.note).figures().getFirst().sourceAsset());
        assertArrayEquals(source, f.read());
    }

    @Test void anEditedOrImportedLiteralNotebookCannotRequestLocalPicturesDuringTheUpgrade() throws Exception {
        var f = new Fixture(false);
        f.picture("Studio/private.png");
        var source = "Hike\n* [ ] See ![[private.png|200]]".getBytes(UTF_8);
        originalExport(f, source, false);
        var edited = "Walk\n* [ ] See ![[private.png|200]]".getBytes(UTF_8);
        f.tablet(source, edited);
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        assertArrayEquals(edited, f.read());
        assertTrue(f.accepted(f.note).figures().isEmpty());
        assertTrue(f.service.puts.isEmpty());

        var imported = f.addRemote(f.current().known().get(f.folder).remote(), "Peer", source);
        assertEquals(1, f.discover(null).imported());
        var local = f.local(imported);
        setPresentationVersion(f, local, null);
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        assertTrue(f.accepted(local).figures().isEmpty());
        assertFalse(f.current().known().get(local).createdHere());
        assertEquals(4, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void incomingMarkdownCannotInstructTheWorkerToSendAnOwnedImage() throws Exception {
        var f = new Fixture(false);
        f.picture("Studio/private.png");
        var initial = "Trip\n\nOriginal".getBytes(UTF_8);
        f.write(initial);
        assertEquals(3, f.run().accepted());
        var source = "![[private.png]]".getBytes(UTF_8);
        var document = f.addRemote(f.current().known().get(f.folder).remote(), "Peer", source);
        f.service.puts.clear();
        assertEquals(1, f.discover(null).imported());
        assertArrayEquals(source, f.read(f.local(document)));
        assertTrue(f.accepted(f.local(document)).figures().isEmpty());
        assertEquals(4, f.run().unchanged());
        f.tablet(initial, "Trip\n\n![[private.png]]".getBytes(UTF_8));
        f.service.puts.clear();
        assertEquals(1, f.run().review());
        assertArrayEquals(initial, f.read());
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void aConflictingAssetNeverOverwritesBytesOrLeavesAPartialImport() throws Exception {
        var f = new Fixture(false);
        f.run();
        var document = UUID.randomUUID();
        var book = f.sketch(document, false, false);
        var name = RemarkablePanels.render(book).links().getFirst().filename();
        var unrelated = "Other bytes".getBytes(UTF_8);
        store.transaction(f.owner, () -> new JournalAssets(store).save(name, null, unrelated));
        var before = f.retained();
        assertEquals(new RemarkableIncoming.Result(0, 1, null), f.discover(null));
        assertNull(f.local(document));
        assertThrows(ApiFailure.class, () -> store.transaction(f.owner, () -> f.vault.get(new VaultPath("Studio/Sketch.md"))));
        assertArrayEquals(unrelated, store.transaction(f.owner, () -> JournalAssets.bytes(new JournalAssets(store).get(name))));
        assertEquals(before, f.retained());
    }

    @Test void onlyEnabledFolderChildrenBecomeOrdinaryNotesAndDiscoveryNeverReimportsAnExcludedPeer() throws Exception {
        var f = new Fixture(false);
        f.run();
        var known = f.current().known();
        var parent = known.get(f.folder).remote();
        var ignored = f.addRemote(known.get(VaultIndex.ROOT).remote(), "Unselected", null);
        var outside = f.addRemote(ignored, "Private", SOURCE);
        var nested = f.addRemote(parent, "Studio", null);
        var late = f.addRemote(nested, "Later", "Text".getBytes(UTF_8));
        var incoming = f.addRemote(parent, "Check", "Første 🐦\n- [ ] Imported".getBytes(UTF_8));
        f.select(false, true);
        f.service.puts.clear();
        f.service.reads.reads.clear();
        assertEquals(new RemarkableIncoming.Result(2, 0, null), f.discover(null));
        assertNull(f.local(ignored));
        assertNull(f.local(outside));
        assertNull(f.local(late));
        assertFalse(f.service.reads.reads.stream().anyMatch(name -> name != null
                && (name.startsWith(outside + "/") || name.startsWith(late + "/"))));
        var local = f.local(incoming);
        assertNotEquals(f.note, local);
        assertEquals(new VaultPath("Studio/Check (" + incoming.toString().substring(0, 8) + ").md"), f.path(local));
        assertArrayEquals(SOURCE, f.read());
        assertEquals(new RemarkableIncoming.Result(1, 0, null), f.discover(null));
        assertEquals(new VaultPath("Studio/Studio/Later.md"), f.path(f.local(late)));
        assertEquals(new RemarkableIncoming.Result(0, 0, null), f.discover(null));
        assertEquals(known.get(f.note).remote(), f.current().known().get(f.note).remote());
        assertEquals(5, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
        store.transaction(f.owner, () -> {
            var entry = f.vault.get(local);
            assertEquals("MARKDOWN", entry.path("kind").asText());
            assertEquals("Første 🐦\n- [ ] Imported", new String(f.vault.read(entry), UTF_8));
            assertEquals(2, store.service().tasks().size());
            return null;
        });
    }

    @Test void nativeCheckboxImportedFromTheTabletUpdatesOneLinkedTaskWithoutAnEcho() throws Exception {
        var f = new Fixture(false);
        f.run();
        var prior = store.transaction(f.owner, () -> store.service().tasks().stream().findFirst().orElseThrow().id());
        var parent = f.current().known().get(f.folder).remote();
        var text = "# Øya 🐦\n\n- [ ] Pack the **map**";
        byte[] source = text.getBytes(UTF_8);
        var notebook = f.addRemote(parent, "Ferry", source, true);
        f.service.puts.clear();
        assertEquals(1, f.discover(null).imported());
        var local = f.local(notebook);
        assertArrayEquals(source, f.accepted(local).source());
        var task = store.transaction(f.owner, () -> {
            var tasks = store.service().tasks();
            assertEquals(2, tasks.size());
            return tasks.stream().filter(t -> !t.id().equals(prior)).findFirst().orElseThrow();
        });
        assertEquals(TaskStatus.NOT_STARTED, task.planning().status());
        assertEquals(0, f.run().accepted());
        assertTrue(f.service.puts.isEmpty());

        var checked = text.replace("[ ]", "[x]").getBytes(UTF_8);
        f.tablet(local, source, checked);
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        assertEquals(0, f.run().accepted());
        assertTrue(f.service.puts.isEmpty());
        assertEquals(notebook, f.current().known().get(local).remote());
        store.transaction(f.owner, () -> {
            assertArrayEquals(checked, f.vault.read(f.vault.get(local)));
            var tasks = store.service().tasks();
            assertEquals(2, tasks.size());
            assertEquals(TaskStatus.COMPLETED, tasks.stream().filter(t -> t.id().equals(task.id()))
                    .findFirst().orElseThrow().planning().status());
            return null;
        });
    }

    @Test void newlyDiscoveredFoldersHaveABoundedCursorAndDoNotCreateJournalBindings() throws Exception {
        var f = new Fixture(false);
        var journal = store.transaction(f.owner, () -> {
            UUID id = VaultCollection.id(f.vault.get(new VaultPath("journal")));
            var scope = new RemarkableSelection(store, limits, f.auth.binding());
            var rules = object().put("paused", false);
            rules.putArray("included").add(id.toString());
            rules.putArray("excluded");
            scope.save(scope.page(null, null, null, 0, 20).etag(), rules);
            return id;
        });
        assertEquals(2, f.run().accepted());
        var parent = f.current().known().get(journal).remote();
        var candidate = f.addRemote(parent, "2026-11-08", "Ordinary".getBytes(UTF_8));
        for (int i = 0; i < 11; i++) f.addRemote(parent, "Folder " + i, null);
        var first = f.discover(null);
        assertEquals(10, first.imported());
        assertNotNull(first.next());
        assertEquals(new RemarkableIncoming.Result(2, 0, null), f.discover(first.next()));
        var local = f.local(candidate);
        assertNotEquals(new VaultPath("journal/2026-11-08.md"), f.path(local));
        store.transaction(f.owner, () -> {
            assertEquals("MARKDOWN", f.vault.get(local).path("kind").asText());
            assertTrue(store.find(DayNotes.TYPE, DayNotes.id(DayNotes.date("2026-11-08"))).isEmpty());
            return null;
        });
        assertEquals(14, f.run().unchanged());
    }

    @Test void pausingDuringDownloadDiscardsTheProposalAndAnUnchangedPeerCanBeImportedLater() throws Exception {
        var f = new Fixture(false);
        f.run();
        var parent = f.current().known().get(f.folder).remote();
        var incoming = f.addRemote(parent, "Tablet", "Text".getBytes(UTF_8));
        var original = f.service.reads.intercept;
        f.service.reads.intercept = request -> {
            if (request.filename() != null && request.filename().startsWith(incoming + "/")) f.select(true, false);
            return original.apply(request);
        };
        assertEquals(412, assertThrows(ApiFailure.class, () -> f.discover(null)).status);
        assertNull(f.local(incoming));
        assertEquals(new RemarkableIncoming.Result(0, 0, null), f.discover(null));
        f.select(false, false);
        f.service.reads.intercept = original;
        assertEquals(1, f.discover(null).imported());
        assertEquals(new VaultPath("Studio/Tablet.md"), f.path(f.local(incoming)));
    }

    @Test void aPinnedNoteCanLeaveAnUnchangedFormerSelectionWithoutMovingItsSiblings() throws Exception {
        var f = new Fixture(false);
        var shelf = f.mkdir("Studio/Shelf");
        f.moveLocal(f.note, "Studio/Shelf/Check.md");
        var sibling = store.transaction(f.owner, () -> VaultCollection.id(
                f.vault.put(new VaultPath("Studio/Shelf/Private.md"), null, true, SOURCE)));
        assertEquals(5, f.run().accepted());
        var initial = f.current().known();
        var notebook = initial.get(f.note).remote();
        var elsewhere = initial.get(sibling).remote();
        var previous = f.library().metadata(elsewhere);
        f.selectOnlyNote();
        f.moveLocal(f.note, "Check again.md");
        var edited = new String(SOURCE, UTF_8).replace("Første", "Andre").getBytes(UTF_8);
        f.write(edited);
        f.service.puts.clear();
        f.service.reads.reads.clear();
        assertEquals(0, f.run().review());
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        assertFalse(f.service.reads.reads.stream().anyMatch(name -> name != null && name.startsWith(elsewhere + "/")));
        var placed = f.library().metadata(notebook);
        assertEquals(initial.get(VaultIndex.ROOT).remote().toString(), placed.parent());
        assertEquals("Check again", placed.name());
        assertArrayEquals(edited, f.accepted(f.note).source());
        assertEquals(previous, f.library().metadata(elsewhere));
        assertEquals(initial.get(shelf).remote().toString(), previous.parent());
        f.service.puts.clear();
        assertEquals(2, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void aChangedFormerAncestorCannotAuthorizeAMoveOrReceiveNewNotes() throws Exception {
        var f = new Fixture(false);
        var shelf = f.mkdir("Studio/Shelf");
        f.moveLocal(f.note, "Studio/Shelf/Check.md");
        assertEquals(4, f.run().accepted());
        var initial = f.current().known();
        var original = f.library().metadata(initial.get(f.note).remote());
        f.tabletMove(f.folder, VaultIndex.ROOT, "Peer");
        var unseen = f.addRemote(initial.get(shelf).remote(), "Unrelated", SOURCE);
        f.selectOnlyNote();
        f.service.puts.clear();
        f.service.reads.reads.clear();
        assertEquals(1, f.run().review());
        assertEquals("MOVED", f.current().known().get(f.note).problem());
        assertEquals(0, f.discover(null).imported());
        assertNull(f.local(unseen));
        assertFalse(f.service.reads.reads.stream().anyMatch(name -> name != null && name.startsWith(unseen + "/")));
        assertEquals(original, f.library().metadata(initial.get(f.note).remote()));
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void aLocalFolderChangeDoesNotMoveAnExcludedPeerInTheCloud() {
        var f = new Fixture(false);
        assertEquals(3, f.run().accepted());
        var initial = f.current().known();
        var studio = initial.get(f.folder).remote();
        var document = initial.get(f.note).remote();
        f.select(false, true);
        f.moveLocal(f.folder, "Filed");
        f.service.puts.clear();
        assertEquals(1, f.run().review());
        assertEquals("EXCLUDED_CHILD", f.current().known().get(f.folder).problem());
        assertEquals("Studio", f.library().metadata(studio).name());
        assertEquals(studio.toString(), f.library().metadata(document).parent());
        assertTrue(f.service.puts.isEmpty());
        f.select(false, false);
        assertEquals(0, f.run().review());
        assertEquals("Filed", f.library().metadata(studio).name());
        assertEquals(document, f.current().known().get(f.note).remote());
        assertEquals(3, f.run().unchanged());
    }

    @Test void aLargeExclusionCheckResumesAcrossReplicasAndRestartsAfterAPeerMove() {
        var f = new Fixture(false);
        var folder = f.mkdir("Studio/Shelf");
        var earlier = f.mkdir("Studio/Bay");
        var excluded = store.transaction(f.owner, () -> {
            var ids = new java.util.ArrayList<UUID>();
            for (int i = 0; i < 101; i++)
                ids.add(VaultCollection.id(f.vault.mkdir(new VaultPath("Studio/Box" + i))));
            return ids;
        });
        for (int i = 0; i < 3; i++) f.run();
        var initial = f.current().known();
        var shelf = initial.get(folder).remote();
        store.transaction(f.owner, () -> {
            var scope = new RemarkableSelection(store, limits, f.auth.binding());
            var rules = object().put("paused", false);
            rules.putArray("included").add(f.folder.toString());
            var skipped = rules.putArray("excluded");
            excluded.forEach(id -> skipped.add(id.toString()));
            return scope.save(scope.page(null, null, null, 0, 20).etag(), rules);
        });
        var names = new java.util.HashMap<String, UUID>();
        for (var id : excluded) {
            f.tabletMove(id, f.folder, "Changed " + names.size());
            names.put(initial.get(id).remote() + ".metadata", id);
        }
        f.moveLocal(folder, "Studio/Rack");
        Runnable pass = () -> {
            f.request();
            var replica = f.schedule();
            f.service.reads.reads.clear();
            f.service.puts.clear();
            replica.execute(replica.claim(f.owner).orElseThrow());
            assertTrue(f.service.reads.reads.stream().filter(names::containsKey).count() <= 100);
        };
        pass.run();
        assertTrue(f.service.puts.isEmpty());
        var scanned = f.service.reads.reads.stream().filter(names::containsKey).toList();
        assertEquals(100, scanned.size());
        // This entry was already checked. A new root invalidates the earlier partial result.
        var child = names.get(scanned.getFirst());
        f.tabletMove(child, folder, "Arrived");
        pass.run();
        assertTrue(f.service.puts.isEmpty());
        assertEquals("EXCLUDED_CHILD", f.current().known().get(folder).problem());
        assertEquals("Shelf", f.library().metadata(shelf).name());
        f.tabletMove(child, f.folder, "Returned");
        pass.run();
        assertTrue(f.service.puts.isEmpty());
        pass.run();
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        assertEquals(1, f.service.reads.reads.stream().filter(names::containsKey).count());
        assertEquals("Rack", f.library().metadata(shelf).name());
        assertNull(f.current().known().get(folder).problem());
        pass.run();
        assertTrue(f.service.puts.isEmpty());

        // Reviewing an earlier folder consumes all 100 reads. Let the other rename finish first next time.
        f.tabletMove(names.get(scanned.getLast()), earlier, "Arrived");
        f.moveLocal(earlier, "Studio/First");
        f.moveLocal(folder, "Studio/Second");
        pass.run();
        assertTrue(f.service.puts.isEmpty());
        assertEquals("EXCLUDED_CHILD", f.current().known().get(earlier).problem());
        pass.run();
        assertEquals("Second", f.library().metadata(shelf).name());
        assertEquals("Bay", f.library().metadata(initial.get(earlier).remote()).name());
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
    }

    @Test void leavingTheSelectionDuringStagingStopsTheCloudFolderRename() {
        var f = new Fixture(false);
        assertEquals(3, f.run().accepted());
        var initial = f.current().known();
        f.moveLocal(f.folder, "Filed");
        f.service.puts.clear();
        f.service.intercept = request -> {
            if ("root.docSchema".equals(request.filename())) f.moveLocal(f.note, "Private.md");
            return null;
        };
        var result = f.run();
        assertEquals("Private.md", f.path(f.note).value());
        assertFalse(f.service.puts.contains("root"));
        assertTrue(result.deferred() > 0);
        assertFalse(f.current().known().get(f.folder).pending());
        f.service.intercept = request -> null;
        assertEquals(1, f.run().review());
        assertEquals("EXCLUDED_CHILD", f.current().known().get(f.folder).problem());
        var cloud = f.library();
        var folder = initial.get(f.folder).remote();
        assertEquals("Studio", cloud.metadata(folder).name());
        assertEquals(folder.toString(), cloud.metadata(initial.get(f.note).remote()).parent());
        f.moveLocal(f.note, "Filed/Check.md");
        assertEquals(0, f.run().review());
        assertEquals("Filed", f.library().metadata(folder).name());
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
    }

    @Test void leavingTheSelectionDuringDiscoveryStopsTheCloudFolderRename() {
        var f = new Fixture(false);
        assertEquals(3, f.run().accepted());
        var before = f.service.generation;
        f.moveLocal(f.folder, "Filed");
        f.service.puts.clear();
        var read = f.service.reads.intercept;
        f.service.reads.intercept = request -> {
            f.service.reads.intercept = read;
            f.moveLocal(f.note, "Private.md");
            return read.apply(request);
        };
        f.run();
        assertEquals("Private.md", f.path(f.note).value());
        assertEquals(before, f.service.generation);
        assertTrue(f.service.puts.isEmpty());
        assertEquals(1, f.run().review());
    }

    @Test void aLaterDeletionStillStopsTheRenameAfterAnUnrelatedSave() {
        var f = new Fixture(false);
        assertEquals(3, f.run().accepted());
        var folder = f.current().known().get(f.folder).remote();
        f.moveLocal(f.folder, "Filed");
        f.service.puts.clear();
        f.service.intercept = request -> {
            if ((folder + ".metadata").equals(request.filename())) f.mkdir("Unselected");
            if ("root.docSchema".equals(request.filename())) {
                store.transaction(f.owner, () -> {
                    var entry = f.vault.get(f.note);
                    f.vault.delete(entry, f.vault.tag(entry));
                    return null;
                });
            }
            return null;
        };
        assertTrue(f.run().deferred() > 0);
        assertTrue(f.service.puts.contains(folder + ".metadata"));
        assertFalse(f.service.puts.contains("root"));
        assertEquals(f.note, f.current().deleted().getFirst().local());
        f.service.intercept = request -> null;
        assertEquals(2, f.run().review());
        assertEquals("Studio", f.library().metadata(folder).name());
        assertEquals("EXCLUDED_CHILD", f.current().known().get(f.folder).problem());
    }

    @Test void anUnrelatedVaultChangeDoesNotStopTheCloudFolderRename() {
        var f = new Fixture(false);
        assertEquals(3, f.run().accepted());
        var folder = f.current().known().get(f.folder).remote();
        f.moveLocal(f.folder, "Filed");
        f.service.puts.clear();
        f.service.intercept = request -> {
            if ("root.docSchema".equals(request.filename())) {
                f.service.intercept = other -> null;
                f.mkdir("Unselected");
            }
            return null;
        };
        assertEquals(0, f.run().deferred());
        assertEquals("Filed", f.library().metadata(folder).name());
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
    }

    @Test void aPeerCanMoveAnExcludedNotebookIntoADifferentBranchBeforeItsRename() {
        var f = new Fixture(false);
        var west = f.mkdir("Studio/West");
        var east = f.mkdir("Studio/East");
        var shelf = f.mkdir("Studio/East/Shelf");
        var north = f.mkdir("Studio/North");
        f.moveLocal(f.note, "Studio/West/Check.md");
        assertEquals(7, f.run().accepted());
        var initial = f.current().known();
        var note = initial.get(f.note).remote();
        f.select(false, true);
        f.tabletMove(f.note, shelf, "Keep here");
        var moved = f.library().metadata(note);
        f.moveLocal(east, "Studio/Sunrise");
        f.moveLocal(north, "Studio/Mountain");
        f.service.puts.clear();
        f.service.reads.reads.clear();
        assertEquals(1, f.run().review());
        assertEquals("EXCLUDED_CHILD", f.current().known().get(east).problem());
        var issue = f.progress().body().path("issues").get(0);
        assertEquals("EXCLUDED_CHILD", issue.path("reason").asText());
        assertEquals("Sunrise", issue.path("name").asText());
        assertTrue(issue.path("folder").asBoolean());
        assertFalse(issue.path("comparison").asBoolean());
        assertFalse(issue.toString().contains("Keep here"));
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        assertTrue(f.service.reads.reads.stream().filter(n -> n != null && n.startsWith(note.toString()))
                .allMatch(n -> n.equals(note + ".docSchema") || n.equals(note + ".metadata")));
        assertEquals("East", f.library().metadata(initial.get(east).remote()).name());
        assertEquals("Mountain", f.library().metadata(initial.get(north).remote()).name());
        assertEquals(moved, f.library().metadata(note));
        f.tabletMove(f.note, west, "Back");
        f.service.puts.clear();
        assertEquals(0, f.run().review());
        assertEquals("Sunrise", f.library().metadata(initial.get(east).remote()).name());
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        assertEquals("Back", f.library().metadata(note).name());
        assertEquals(new VaultPath("Studio/West/Check.md"), f.path(f.note));
    }

    @Test void anUnchangedExcludedNotebookFollowsItsMovedAncestorInTheCloud() {
        var f = new Fixture(false);
        var east = f.mkdir("Studio/East");
        var shelf = f.mkdir("Studio/Shelf");
        f.moveLocal(f.note, "Studio/Shelf/Check.md");
        assertEquals(5, f.run().accepted());
        var initial = f.current().known();
        var note = initial.get(f.note).remote();
        f.select(false, true);
        f.tabletMove(shelf, east, "Shelf");
        f.moveLocal(east, "Studio/Sunrise");
        f.service.puts.clear();
        f.service.reads.reads.clear();
        f.run();
        assertEquals("EXCLUDED_CHILD", f.current().known().get(east).problem());
        assertTrue(f.service.puts.isEmpty());
        assertTrue(f.service.reads.reads.stream().noneMatch(n -> n != null && n.startsWith(note.toString())));
        assertEquals("East", f.library().metadata(initial.get(east).remote()).name());
        assertEquals(initial.get(east).remote().toString(), f.library().metadata(initial.get(shelf).remote()).parent());
    }

    @Test void anUnverifiedExclusionHoldsTheRenameAndAHealthyHeaderReleasesIt() {
        var f = new Fixture(false);
        var shelf = f.mkdir("Studio/Shelf");
        assertEquals(4, f.run().accepted());
        var initial = f.current().known();
        var note = initial.get(f.note).remote();
        f.select(false, true);
        f.tabletMove(f.note, f.folder, "New title");
        f.moveLocal(shelf, "Studio/Desk");
        var original = f.service.reads.intercept;
        f.service.reads.intercept = request -> (note + ".metadata").equals(request.filename())
                ? new Reply(200, null, new byte[] {1}) : original.apply(request);
        f.service.puts.clear();
        assertEquals(1, f.run().review());
        assertEquals("EXCLUDED_CHILD", f.current().known().get(shelf).problem());
        assertTrue(f.service.puts.isEmpty());
        f.service.reads.intercept = original;
        assertEquals(0, f.run().review());
        assertEquals("Desk", f.library().metadata(initial.get(shelf).remote()).name());
        assertEquals("New title", f.library().metadata(note).name());
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
    }

    @Test void theNextFolderRenameRechecksAnExcludedPeerAfterTheRootChanged() {
        var f = new Fixture(false);
        var first = f.mkdir("Studio/First");
        var second = f.mkdir("Studio/Second");
        assertEquals(5, f.run().accepted());
        var initial = f.current().known();
        f.select(false, true);
        f.tabletMove(f.note, f.folder, "New title");
        f.moveLocal(first, "Studio/First renamed");
        f.moveLocal(second, "Studio/Second renamed");
        var read = f.service.reads.intercept;
        var before = f.service.generation;
        f.service.reads.intercept = request -> {
            if (f.service.generation != before) {
                f.service.reads.intercept = read;
                int active = f.service.reads.sessions;
                f.tabletMove(f.note, second, "Now here");
                f.service.reads.sessions = active;
            }
            return read.apply(request);
        };
        assertEquals(1, f.run().review());
        assertEquals(before + 2, f.service.generation);
        assertEquals("EXCLUDED_CHILD", f.current().known().get(second).problem());
        var cloud = f.library();
        assertEquals("First renamed", cloud.metadata(initial.get(first).remote()).name());
        assertEquals("Second", cloud.metadata(initial.get(second).remote()).name());
        assertEquals(initial.get(second).remote().toString(), cloud.metadata(initial.get(f.note).remote()).parent());
    }

    @Test void aPauseDuringAncestryChecksStopsBeforeReadingANewParent() throws Exception {
        var f = new Fixture(false);
        var shelf = f.mkdir("Studio/Shelf");
        assertEquals(4, f.run().accepted());
        f.select(false, true);
        var plan = f.current();
        var studio = plan.known().get(f.folder).remote();
        var root = plan.known().get(VaultIndex.ROOT).remote();
        var destination = plan.known().get(shelf).remote();
        var nested = f.addRemote(destination, "On the tablet", null);
        var note = plan.known().get(f.note);
        var library = f.library();
        var target = new Target(f.owner, plan.account(), f.note, note.remote(), UUID.randomUUID(),
                library.root(), note.revision());
        var change = new RemarkableMove(root, Set.of(root, studio, destination, nested), nested, "Keep here", 9876);
        move(library, target, change).orElseThrow().send(f.independent(target));
        f.moveLocal(shelf, "Studio/Desk");
        var normal = f.service.reads.intercept;
        f.service.reads.intercept = request -> {
            if ((note.remote() + ".metadata").equals(request.filename())) f.select(true, true);
            return normal.apply(request);
        };
        f.service.reads.reads.clear();
        f.service.puts.clear();
        f.run();
        assertTrue(f.current().items().isEmpty());
        assertFalse(f.service.reads.reads.contains(nested + ".metadata"));
        assertTrue(f.service.puts.isEmpty());
        f.service.reads.intercept = normal;
        f.select(false, true);
        assertEquals(1, f.run().review());
        assertEquals("EXCLUDED_CHILD", f.current().known().get(shelf).problem());
        assertTrue(f.service.reads.reads.contains(nested + ".metadata"));
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void anExcludedNotebookWithALostReceiptProtectsBothParentChainsUntilReadback() {
        var f = new Fixture(false);
        var west = f.mkdir("Studio/West");
        f.mkdir("Studio/West/First");
        var east = f.mkdir("Studio/East");
        var next = f.mkdir("Studio/East/Second");
        var free = f.mkdir("Studio/North");
        f.moveLocal(f.note, "Studio/West/First/Check.md");
        assertEquals(8, f.run().accepted());
        var initial = f.current().known();
        var note = initial.get(f.note).remote();
        f.moveLocal(f.note, "Studio/East/Second/Check.md");
        f.service.lose = true;
        assertEquals(Problem.UNCERTAIN, assertThrows(Failure.class, f::run).problem);
        f.service.lose = false;
        assertTrue(f.current().known().get(f.note).pending());
        f.select(false, true);
        f.moveLocal(west, "Studio/Sunset");
        f.moveLocal(east, "Studio/Sunrise");
        f.moveLocal(free, "Studio/Mountain");
        f.service.puts.clear();
        assertEquals(2, f.run().review());
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        var held = f.library();
        assertEquals("West", held.metadata(initial.get(west).remote()).name());
        assertEquals("East", held.metadata(initial.get(east).remote()).name());
        assertEquals("Mountain", held.metadata(initial.get(free).remote()).name());
        var accepted = held.metadata(note);
        assertEquals(initial.get(next).remote().toString(), accepted.parent());
        f.select(false, false);
        f.service.puts.clear();
        assertEquals(0, f.run().review());
        assertFalse(f.current().known().get(f.note).pending());
        assertEquals(2, f.service.puts.stream().filter("root"::equals).count());
        // Readback confirms the sent validator. The local parent rename changed it after the send.
        f.service.puts.clear();
        assertEquals(0, f.run().review());
        assertEquals(accepted, f.library().metadata(note));
        assertEquals(8, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void oneRootChangeCarriesLocalRenameMoveAndIndependentTextWithoutChangingIdentity() throws Exception {
        var f = new Fixture(false);
        var archive = f.mkdir("Studio/Archive");
        assertEquals(4, f.run().accepted());
        var initial = f.current().known();
        var remoteId = initial.get(f.note).remote();
        var tablet = new String(SOURCE, UTF_8).replace("[ ]", "[x]").getBytes(UTF_8);
        f.tablet(SOURCE, tablet);
        f.moveLocal(f.note, "Studio/Archive/Review.md");
        f.write(new String(SOURCE, UTF_8).replace("Første", "Andre").getBytes(UTF_8));
        f.service.puts.clear();
        assertEquals(new RemarkableSync.Result(1, 3, 0, 0), f.run());
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        assertEquals(remoteId, f.current().known().get(f.note).remote());
        var meta = f.library().metadata(remoteId);
        assertEquals("Review", meta.name());
        assertEquals(initial.get(archive).remote().toString(), meta.parent());
        var lease = f.claim();
        var copy = f.work.baseline(lease).orElseThrow().open();
        var expected = new String(tablet, UTF_8).replace("Første", "Andre").getBytes(UTF_8);
        assertArrayEquals(expected, copy.source());
        assertArrayEquals(expected, f.read());
        assertEquals(meta.revision(), fingerprint(copy.notebook()).legacyRevision());
        f.work.release(lease);
        assertEquals(4, f.run().unchanged());
        f.moveLocal(archive, "Studio/Filed");
        assertEquals(0, f.run().review());
        assertEquals("Filed", f.library().metadata(initial.get(archive).remote()).name());
        assertEquals(initial.get(archive).remote().toString(), f.library().metadata(remoteId).parent());
    }

    @Test void remoteMovesKeepStableIdsAndNeverOverwriteCollisionTargetsOrEscapeTheVault() {
        var f = new Fixture(false);
        var destination = f.mkdir("Studio/Review");
        var other = store.transaction(f.owner, () -> VaultCollection.id(
                f.vault.put(new VaultPath("Studio/Review/Copy.md"), null, true, "Private text".getBytes(UTF_8))));
        f.run();
        var document = f.current().known().get(f.note).remote();
        f.tabletMove(f.note, destination, "Copy");
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        assertEquals(new VaultPath("Studio/Review/Copy (" + document.toString().substring(0, 8) + ").md"), f.path(f.note));
        assertArrayEquals("Private text".getBytes(UTF_8), store.transaction(f.owner, () -> f.vault.read(f.vault.get(other))));
        assertEquals(5, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
        f.tabletMove(f.note, f.folder, "../secret");
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        assertEquals(new VaultPath("Studio/Notebook " + document + ".md"), f.path(f.note));
        assertEquals(5, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
        assertEquals(document, f.current().known().get(f.note).remote());
        assertArrayEquals(SOURCE, f.read());
    }

    @Test void divergentNamesAndRemoteFolderMovesWithExcludedChildrenAreHeldForReview() {
        var f = new Fixture(false);
        f.run();
        f.tabletMove(f.note, f.folder, "Tablet");
        f.moveLocal(f.note, "Studio/Local.md");
        assertEquals(1, f.run().review());
        assertEquals("MOVED", f.current().known().get(f.note).problem());
        assertEquals("Tablet", f.library().metadata(f.current().known().get(f.note).remote()).name());
        assertEquals(new VaultPath("Studio/Local.md"), f.path(f.note));
        f.select(false, true);
        f.tabletMove(f.folder, VaultIndex.ROOT, "Changed");
        assertEquals(1, f.run().review());
        assertEquals("EXCLUDED_CHILD", f.current().known().get(f.folder).problem());
        assertEquals(new VaultPath("Studio"), f.path(f.folder));
        assertEquals(new VaultPath("Studio/Local.md"), f.path(f.note));
    }

    @Test void aJournalContentEditPreservesTheDayLabelAndACloudRenameCannotRebindTheDate() throws Exception {
        var f = new Fixture(false);
        var date = DayNotes.date("2026-11-08");
        var source = "Original\r\n".getBytes(UTF_8);
        var day = store.transaction(f.owner, () -> {
            var entry = f.vault.put(new VaultPath("journal/2026-11-08.md"), null, true, source);
            var labels = new DayLabels(store);
            labels.save(date, etag(labels.get(date)), "Travel");
            var scope = new RemarkableSelection(store, limits, f.auth.binding());
            var rules = object().put("paused", false);
            rules.putArray("included").add(entry.path("parentId").asText());
            rules.putArray("excluded");
            scope.save(scope.page(null, null, null, 0, 20).etag(), rules);
            return VaultCollection.id(entry);
        });
        assertEquals(3, f.run().accepted());
        f.tablet(day, source, "Edited\r\n".getBytes(UTF_8));
        assertEquals(1, f.run().accepted());
        var journal = store.transaction(f.owner, () -> {
            assertEquals("Travel", new DayLabels(store).get(date).path("text").asText());
            assertEquals("Edited\r\n", new DayNotes(store).getContent(date).path("body").asText());
            return uuid(f.vault.get(day).path("parentId"));
        });
        f.tabletMove(day, journal, "2026-11-09");
        assertEquals(1, f.run().review());
        assertEquals(new VaultPath("journal/2026-11-08.md"), f.path(day));
    }

    @Test void aWeekItsMondayAndAnEventKeepIndependentBindingsAcrossBothEditors() throws Exception {
        var f = new Fixture(false);
        var week = WeekNotes.week("2026-W44");
        var monday = week.monday();
        // The two journal resources share a source UUID, but must never share a notebook.
        assertEquals(DayNotes.id(monday), WeekNotes.id(week));
        var key = new EventNotes.Key(UUID.randomUUID(), "ad".repeat(32));
        var value = object().put("subscriptionId", key.subscription().toString()).put("eventKey", key.event())
                .put("body", "Minutes\r\nNext steps\r\n");
        value.set("event", object().put("uid", "private uid").put("recurrenceId", "2026-10-26T09:00:00Z")
                .put("title", "Weekly meeting"));
        String event = "\uFEFF" + new String(EventNotes.document(value), UTF_8)
                .replaceFirst("---\n", "---\r\n# Keep the comment\r\n").replace("\n---\n", "\r\n---\r\n");
        String plan = "# Plan\r\nFirst item\r\nSecond item  \r\n";
        var ids = store.transaction(f.owner, () -> {
            var dayNote = f.vault.put(new VaultPath("journal/" + monday + ".md"), null, true, "Day".getBytes(UTF_8));
            var weekNote = f.vault.put(new VaultPath("journal/" + week.filename()), null, true, plan.getBytes(UTF_8));
            var eventNote = f.vault.put(new VaultPath("events/" + key.filename()), null, true, event.getBytes(UTF_8));
            var scope = new RemarkableSelection(store, limits, f.auth.binding());
            var rules = object().put("paused", false);
            rules.putArray("included").add(dayNote.path("parentId").asText()).add(eventNote.path("parentId").asText());
            rules.putArray("excluded");
            scope.save(scope.page(null, null, null, 0, 20).etag(), rules);
            return new UUID[] {VaultCollection.id(dayNote), VaultCollection.id(weekNote), VaultCollection.id(eventNote)};
        });
        assertEquals(6, f.run().accepted());
        var known = f.current().known();
        assertNotEquals(known.get(ids[0]).remote(), known.get(ids[1]).remote());
        var eventIdentity = new RemarkableSource.Identity(f.owner, ids[2], known.get(ids[2]).remote());
        var projected = RemarkableText.read(f.accepted(ids[2]).notebook()).initialSource(eventIdentity).orElseThrow();
        assertArrayEquals("Minutes\nNext steps\n".getBytes(UTF_8), projected);

        f.tablet(ids[1], plan.getBytes(UTF_8), plan.replace("First", "Tablet").getBytes(UTF_8));
        f.tablet(ids[2], event.getBytes(UTF_8), event.replace("Minutes", "Decisions").getBytes(UTF_8));
        store.transaction(f.owner, () -> {
            var weeks = new WeekNotes(store);
            weeks.save(week, etag(weeks.get(week)), object().put("body", plan.replace("Second", "Local")));
            var events = new EventNotes(store);
            return events.save(key, etag(events.get(key)), object().put("body", "Minutes\r\nActions\r\n"));
        });
        assertEquals(2, f.run().accepted());
        var mergedWeek = plan.replace("First", "Tablet").replace("Second", "Local").getBytes(UTF_8);
        var mergedEvent = event.replace("Minutes", "Decisions").replace("Next steps", "Actions").getBytes(UTF_8);
        store.transaction(f.owner, () -> {
            assertEquals("Day", new DayNotes(store).getContent(monday).path("body").asText());
            assertArrayEquals(mergedWeek, new WeekNotes(store).document(week));
            var events = new EventNotes(store);
            assertArrayEquals(mergedEvent, events.document(key));
            assertEquals(value.get("event"), events.get(key).get("event"));
            return null;
        });
        assertArrayEquals(mergedWeek, f.accepted(ids[1]).source());
        assertArrayEquals(mergedEvent, f.accepted(ids[2]).source());
        assertEquals(new RemarkableSync.Result(0, 6, 0, 0), f.run());
        var current = f.current().known();
        for (UUID id : ids) assertEquals(known.get(id).remote(), current.get(id).remote());
    }

    @Test void plansOneMappedTreeAndSkipsUnselectedContentAndIdleWrites() {
        var f = new Fixture(false);
        var outside = store.transaction(f.owner, () -> VaultCollection.id(
                f.vault.put(new VaultPath("Outside.md"), null, true, SOURCE)));
        f.select(false, true);
        assertEquals(new RemarkableSync.Result(2, 0, 0, 0), f.run());
        assertFalse(f.current().known().containsKey(f.note));
        f.select(false, false);
        assertEquals(new RemarkableSync.Result(1, 2, 0, 0), f.run());
        var inventory = f.current();
        assertFalse(inventory.known().containsKey(outside));
        var root = inventory.known().get(VaultIndex.ROOT).remote();
        var directory = inventory.known().get(f.folder).remote();
        var document = inventory.known().get(f.note).remote();
        var library = f.library();
        assertEquals("Dagsverk", library.metadata(root).name());
        assertEquals("", library.metadata(root).parent());
        assertEquals(root.toString(), library.metadata(directory).parent());
        assertEquals(directory.toString(), library.metadata(document).parent());
        assertEquals("Check", library.metadata(document).name());
        f.service.puts.clear();
        assertEquals(new RemarkableSync.Result(0, 3, 0, 0), f.run());
        assertEquals(inventory, f.current());
        var child = store.transaction(f.owner, () -> VaultCollection.id(
                f.vault.put(new VaultPath("Studio/Another.md"), null, true, "Extra".getBytes(UTF_8))));
        assertEquals(new RemarkableSync.Result(1, 3, 0, 0), f.run());
        assertTrue(f.current().known().containsKey(child));
        assertEquals(1, f.service.puts.stream().filter("root"::equals).count());
        f.select(true, false);
        int reads = f.service.reads.rootReads;
        assertEquals(new RemarkableSync.Result(0, 0, 0, 0), f.run());
        assertEquals(reads, f.service.reads.rootReads);
    }

    @Test void anAppendedTaskAndAnIndependentCompletionKeepTheOriginalTaskAndOnlyPublishOnce() throws Exception {
        var f = new Fixture(false);
        String body = "\ufeff---\r\nkeep: untouched\r\n---\r\n- [ ] Review\r\n";
        f.write(body.getBytes(UTF_8));
        assertEquals(3, f.run().accepted());
        var task = store.transaction(f.owner, () -> store.service().tasks().stream().findFirst().orElseThrow().id());
        String checked = body.replace("[ ]", "[x]");
        f.tablet(body.getBytes(UTF_8), checked.getBytes(UTF_8));
        String suffix = "- [ ] Deliver 🐦\r\n";
        f.write((body + suffix).getBytes(UTF_8));
        f.service.puts.clear();
        assertEquals(new RemarkableSync.Result(1, 2, 0, 0), f.run());
        assertEquals(3, f.run().unchanged());
        assertEquals(1, java.util.Collections.frequency(f.service.puts, "root"));
        byte[] merged = (checked + suffix).getBytes(UTF_8);
        assertArrayEquals(merged, f.read());
        assertArrayEquals(merged, f.accepted(f.note).source());
        var tasks = store.transaction(f.owner, () -> store.service().tasks());
        assertEquals(2, tasks.size());
        assertEquals(TaskStatus.COMPLETED, tasks.stream().filter(item -> item.id().equals(task))
                .findFirst().orElseThrow().planning().status());
    }

    @Test void mergesIndependentOfflineEditsAndRetainsAnOverlapWhileAnotherNoteProgresses() throws Exception {
        var f = new Fixture(false);
        assertEquals(3, f.run().accepted());
        var original = new String(SOURCE, UTF_8);
        byte[] theirs = original.replace("[ ]", "[x]").getBytes(UTF_8);
        f.tablet(SOURCE, theirs);
        f.write(original.replace("Første", "Andre").getBytes(UTF_8));
        byte[] both = original.replace("[ ]", "[x]").replace("Første", "Andre").getBytes(UTF_8);
        assertEquals(new RemarkableSync.Result(1, 2, 0, 0), f.run());
        assertArrayEquals(both, f.read());
        var accepted = f.claim();
        assertArrayEquals(both, f.work.baseline(accepted).orElseThrow().open().source());
        f.work.release(accepted);
        assertEquals(3, f.run().unchanged());

        byte[] tablet = new String(both, UTF_8).replace("Andre", "Tredje").getBytes(UTF_8);
        f.tablet(both, tablet);
        byte[] ours = new String(both, UTF_8).replace("Andre", "Other").getBytes(UTF_8);
        f.write(ours);
        store.transaction(f.owner, () -> f.vault.put(new VaultPath("Studio/Next.md"), null, true, SOURCE));
        assertEquals(new RemarkableSync.Result(1, 2, 1, 0), f.run());
        assertArrayEquals(ours, f.read());
        var current = f.current();
        assertEquals("OVERLAP", current.known().get(f.note).problem());
        var progress = f.progress().body();
        assertEquals("ATTENTION", progress.path("phase").asText());
        assertTrue(progress.at("/issues/0/comparison").asBoolean());
        assertEquals(f.note.toString(), progress.at("/issues/0/entryId").asText());
        assertEquals("OVERLAP", progress.at("/issues/0/reason").asText());
        assertFalse(progress.toString().contains("Tredje"));
        assertFalse(progress.toString().contains(current.known().get(f.note).remote().toString()));
        var conflict = f.claim();
        var copy = store.transaction(f.owner, () -> {
            var row = store.find(RemarkableWork.TYPE, conflict.job()).orElseThrow();
            return RemarkableCopy.load(store, uuid(row.get("variant")), conflict.note());
        });
        assertThrows(IOException.class, copy::open);
        var retained = copy.openVariant();
        assertArrayEquals(ours, retained.source());
        assertNotNull(RemarkableText.read(retained.notebook()).bind(conflict.note(), tablet));
        assertArrayEquals(both, f.work.baseline(conflict).orElseThrow().open().source());
        f.work.release(conflict);
        f.service.puts.clear();
        assertEquals(new RemarkableSync.Result(0, 3, 1, 0), f.run());
        assertTrue(f.service.puts.isEmpty());
        assertEquals(3, store.transaction(f.owner, () -> store.list(RemarkableCopy.TYPE).size()));
    }

    @Test void skipsAnUnchangedUnsupportedNoteAndRetriesWhenTheSourceChanges() {
        var f = new Fixture(false);
        f.write(new byte[0]);
        assertEquals(new RemarkableSync.Result(2, 0, 1, 0), f.run());
        var snapshot = f.current();
        assertEquals("UNSUPPORTED", snapshot.known().get(f.note).problem());
        assertEquals(new RemarkableSync.Result(0, 2, 1, 0), f.run());
        assertEquals(snapshot, f.current());
        f.write(SOURCE);
        assertEquals(new RemarkableSync.Result(1, 2, 0, 0), f.run());
        assertNull(f.current().known().get(f.note).problem());
    }

    @Test void nextPassRecoversLostResponseAndAppliesRemoteOnlyWithoutEcho() throws Exception {
        var f = new Fixture(false);
        f.service.lose = true;
        assertEquals(Problem.UNCERTAIN, assertThrows(Failure.class, f::run).problem);
        f.service.lose = false;
        assertEquals(3, f.run().accepted());
        assertEquals(3, f.service.puts.stream().filter("root"::equals).count());
        var updated = new String(SOURCE, UTF_8).replace("Første", "Andre").getBytes(UTF_8);
        f.tablet(SOURCE, updated);
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        assertArrayEquals(updated, f.read());
        assertEquals(3, f.run().unchanged());
        assertTrue(f.service.puts.isEmpty());
    }

    @Test void twoReplicasRecoverTheAcceptedVersionAfterLostResponseAndKeepConcurrentWork() throws Exception {
        var f = new Fixture();
        var other = new RemarkableWork(store, limits, KEY);
        var first = CompletableFuture.supplyAsync(() -> f.work.claim(f.owner, f.note));
        var second = other.claim(f.owner, f.note);
        var result = first.get(20, TimeUnit.SECONDS);
        assertNotEquals(result.isPresent(), second.isPresent());
        var lease = result.orElseGet(second::orElseThrow);
        assertTrue(lease.dirty());
        f.service.lose = true;
        assertEquals(Problem.UNCERTAIN, assertThrows(Failure.class, () -> f.send(lease)).problem);
        assertTrue(f.retained() > SOURCE.length);
        var newer = "A newer local edit".getBytes(UTF_8);
        f.write(newer);
        assertTrue(other.claim(f.owner, f.note).isEmpty());
        f.expire(lease);
        var recovered = other.claim(f.owner, f.note).orElseThrow();
        assertNotEquals(lease.token(), recovered.token());
        assertEquals(lease.token(), recovered.pending().target().operation());
        assertThrows(ApiFailure.class, () -> f.work.device(lease));
        assertThrows(ApiFailure.class, () -> recovered.target(recovered.pending().target().root()));
        var uploads = f.service.puts.size();
        assertEquals(Outcome.CONFIRMED, other.reconcile(recovered, f.open(recovered)));
        var after = f.claim();
        assertNull(after.pending());
        assertEquals(lease.note(), after.note());
        assertTrue(after.dirty());
        assertArrayEquals(newer, other.source(after));
        var retained = other.baseline(after).orElseThrow().open();
        assertArrayEquals(SOURCE, retained.source());
        assertEquals(lease.note(), retained.baseline().identity());
        assertEquals(uploads, f.service.puts.size());
        assertEquals(1, store.transaction(f.owner, () -> store.list(RemarkableCopy.TYPE).size()));
        assertTrue(store.transaction(UUID.randomUUID().toString(), () -> store.list(RemarkableCopy.TYPE).isEmpty()));
    }

    @Test void changedScopeAndConnectionFenceWorkersButKeepAlreadySentOutcomes() throws Exception {
        var f = new Fixture();
        var lease = f.claim();
        f.send(lease);
        store.transaction(f.owner, () -> f.auth.disconnect(f.auth.status().etag()));
        assertThrows(ApiFailure.class, () -> f.work.device(lease));
        f.pairAgain();
        var next = f.claim();
        assertEquals(lease.note(), next.note());
        assertNotNull(next.pending());
        assertThrows(ApiFailure.class, () -> f.work.release(lease));
        f.select(true, false);
        assertTrue(f.work.claim(f.owner, f.note).isEmpty());
        assertThrows(ApiFailure.class, () -> f.work.device(next));
        f.select(false, true);
        assertTrue(f.work.claim(f.owner, f.note).isEmpty());
        f.select(false, false);
        var current = f.claim();
        assertEquals(Outcome.CONFIRMED, f.work.reconcile(current, f.open(current)));
        var accepted = f.claim();
        assertFalse(accepted.dirty());
        store.transaction(f.owner, () -> {
            var entry = f.vault.get(f.note);
            return f.vault.move(entry, new VaultPath("Outside.md"), f.vault.tag(entry));
        });
        assertThrows(ApiFailure.class, () -> f.work.source(accepted));
        assertTrue(f.work.claim(f.owner, f.note).isEmpty());
        assertTrue(f.retained() > SOURCE.length);
    }

    @Test void disablingAnAccountFencesBothActiveAndNewReplicas() {
        var f = new Fixture();
        var lease = f.claim();
        store.transaction(f.owner, () -> store.update(
                "UPDATE tk_account SET state='DISABLED',username=?,password_hash='fixture' WHERE owner_id=?",
                "disabled-" + f.owner, f.owner));
        assertEquals(401, assertThrows(ApiFailure.class, () -> f.work.device(lease)).status);
        assertEquals(401, assertThrows(ApiFailure.class, f::claim).status);
    }

    @Test void rejectionBeforeCommitReleasesTheCopyAndAllowsRecomputation() throws Exception {
        var f = new Fixture();
        var lease = f.claim();
        f.service.intercept = request -> request.filename() == null ? new Reply(412, null, new byte[0]) : null;
        assertEquals(Problem.STALE, assertThrows(Failure.class, () -> f.send(lease)).problem);
        assertEquals(0, f.retained());
        f.work.release(lease);
        var retry = f.claim();
        assertNull(retry.pending());
        assertEquals(lease.note(), retry.note());
        f.service.intercept = request -> null;
        f.send(retry);
        assertEquals(Outcome.CONFIRMED, f.work.reconcile(retry, f.open(retry)));
        assertFalse(f.claim().dirty());
    }

    @Test void refusesMismatchedPayloadAndStopsDuringStagingWhenLocalValidatorChanges() throws Exception {
        var f = new Fixture();
        var lease = f.claim();
        var base = f.open(lease);
        var book = f.proposal(lease);
        var plan = notebook(base, lease.target(base.root()), book).orElseThrow();
        var wrong = RemarkableCopy.prepare(lease.note(), SOURCE, f.proposal(lease));
        f.service.puts.clear();
        assertThrows(ApiFailure.class, () -> f.work.publish(lease, plan, wrong));
        assertTrue(f.service.puts.isEmpty());
        f.service.intercept = request -> {
            f.write("Changed during staging".getBytes(UTF_8));
            return null;
        };
        var copy = RemarkableCopy.prepare(lease.note(), SOURCE, book);
        assertThrows(ApiFailure.class, () -> f.work.publish(lease, plan, copy));
        assertEquals(1, f.service.puts.size());
        assertFalse(f.service.puts.contains("root"));
        assertEquals(0, f.retained());
    }

    @Test void quotaFailureStopsBeforeRootAndRollsBackPrivateAccounting() throws Exception {
        var f = new Fixture();
        var lease = f.claim();
        var base = f.open(lease);
        var book = f.proposal(lease);
        var plan = notebook(base, lease.target(base.root()), book).orElseThrow();
        var copy = RemarkableCopy.prepare(lease.note(), SOURCE, book);
        var constrained = new RemarkableWork(store, new VaultLimits() {
            @Override int fileBytes() { return 100_000; }
            @Override long totalBytes() { return SOURCE.length + 10; }
        }, KEY);
        f.service.puts.clear();
        assertEquals(507, assertThrows(ApiFailure.class, () -> constrained.publish(lease, plan, copy)).status);
        assertFalse(f.service.puts.contains("root"));
        assertTrue(f.work.baseline(lease).isEmpty());
        assertEquals(0, f.retained());
        assertArrayEquals(SOURCE, f.work.source(lease));
        f.work.release(lease);
        assertNull(f.claim().pending());
    }

    @Test void selectedNotebookReturnsOnTheSamePageWithCurrentTextAndItsPictureAfterTrashOrPurge() throws Exception {
        for (String mode : List.of("trash", "flag", "purge")) {
            var f = new Fixture(false);
            if (!mode.equals("trash")) f.service.versionFour();
            f.picture("Studio/Map.png");
            f.write("# Trip\nEstimated time\n![Map](Map.png)".getBytes(UTF_8));
            assertEquals(3, f.run().accepted());
            var before = f.accepted(f.note);
            var doc = before.notebook().document();
            var location = f.current().known().get(f.note).location();
            var items = f.library().entries().keySet();
            f.peerDelete(f.note, mode);
            var updated = "# Trip\nDeparture at noon\n![Map](Map.png)".getBytes(UTF_8);
            f.write(updated);
            assertEquals(1, f.run().accepted(), mode);
            var library = f.library();
            assertEquals(items, library.entries().keySet());
            var metadata = library.metadata(doc);
            assertFalse(metadata.deleted());
            assertEquals(location.remote(), RemarkableInventory.Place.of(metadata));
            var book = library.download(doc, metadata.revision());
            assertEquals(before.notebook().pages(), book.pages());
            assertEquals(before.figures(), f.accepted(f.note).figures());
            assertArrayEquals(updated, f.accepted(f.note).source());
            assertArrayEquals(updated, f.read());
            if (!mode.equals("purge")) {
                var raw = json(RemarkableReview.bytes(book.member(doc + ".metadata")));
                assertTrue(raw.at("/extension/deleted").asBoolean());
                assertEquals("untouched", raw.at("/extension/parent").textValue());
            }
            assertEquals(3, f.run().unchanged());
            assertEquals(1, java.util.Collections.frequency(f.service.puts, "root"));
        }
    }

    @Test void aRemovedPeerDuringTextReviewRestoresDagsverkOnceEvenAfterAnUncertainResponse() throws Exception {
        var f = overlap();
        var before = f.current().known().get(f.note);
        f.peerDelete(f.note, "trash");
        f.service.lose = true;
        assertEquals(Problem.UNCERTAIN, assertThrows(Failure.class, f::run).problem);
        f.service.lose = false;
        assertTrue(f.current().known().get(f.note).pending());
        assertEquals(1, f.run().accepted());
        assertEquals(3, f.run().unchanged());
        assertEquals(before.remote(), f.accepted(f.note).notebook().document());
        assertArrayEquals(source("Browser"), f.accepted(f.note).source());
        assertEquals(0, f.progress().body().path("review").asInt());
        assertEquals(1, java.util.Collections.frequency(f.service.puts, "root"));
    }

    @Test void restoreHonoursPausesExclusionsFolderBoundariesAndTheLastMomentWriteFence() throws Exception {
        var f = new Fixture(false);
        f.run();
        f.peerDelete(f.note, "flag");
        f.select(true, false);
        f.run();
        f.select(false, true);
        f.run();
        assertTrue(f.service.puts.isEmpty());
        f.select(false, false);
        f.service.intercept = request -> {
            if ("root.docSchema".equals(request.filename())) f.select(true, false);
            return null;
        };
        assertEquals(1, f.run().deferred());
        assertFalse(f.service.puts.contains("root"));
        f.select(false, false);
        f.service.intercept = request -> null;
        f.peerDelete(f.folder, "trash");
        assertEquals(1, f.run().review());
        assertTrue(f.service.puts.isEmpty());
        assertArrayEquals(SOURCE, f.read());
    }

    @Test void anUnavailableMemberOrRacingGenerationNeverAuthorizesAReplacement() throws Exception {
        var f = new Fixture(false);
        f.run();
        var recorded = f.current().known().get(f.note);
        f.peerDelete(f.note, "trash");
        var provider = f.service.reads.intercept;
        f.service.reads.intercept = request -> (recorded.remote() + ".content").equals(request.filename())
                ? new Reply(404, null, new byte[0]) : provider.apply(request);
        assertEquals(1, f.run().review());
        assertTrue(f.service.puts.isEmpty());
        f.service.reads.intercept = provider;
        f.peerDelete(f.note, "purge");
        f.service.intercept = request -> {
            if ("root.docSchema".equals(request.filename())) f.service.generation++;
            return null;
        };
        assertEquals(1, f.run().deferred());
        assertFalse(f.service.puts.contains("root"));
        assertEquals(recorded.revision(), f.current().known().get(f.note).revision());
        assertArrayEquals(SOURCE, f.read());
    }

    @Test void aConcurrentLiveEditStillNeedsReviewAndNeverInheritsTheTrashDecision() throws Exception {
        var f = overlap();
        f.tablet(source("Tablet"), source("Overnight"));
        f.service.puts.clear();
        var view = f.observe().page(0, null);
        assertEquals(1, f.run().review());
        assertEquals(view.etag(), f.observe().page(0, null).etag());
        assertTrue(f.service.puts.isEmpty());
        f.peerDelete(f.note, "trash");
        f.service.intercept = request -> {
            if ("root.docSchema".equals(request.filename())) f.write(source("Even later"));
            return null;
        };
        assertEquals(1, f.run().deferred());
        assertFalse(f.service.puts.contains("root"));
        assertTrue(f.current().known().get(f.note).conflict());
        f.service.intercept = request -> null;
        assertEquals(1, f.run().accepted());
        assertArrayEquals(source("Even later"), f.accepted(f.note).source());
        assertEquals(3, f.run().unchanged());
    }

    @Test void uncertaintyNeverBecomesADuplicateCreateOrAnInferredDeletion() throws Exception {
        var f = new Fixture();
        var lease = f.claim();
        f.service.intercept = request -> request.filename() == null ? new Reply(503, null, new byte[0]) : null;
        assertEquals(Problem.UNCERTAIN, assertThrows(Failure.class, () -> f.send(lease)).problem);
        int sent = f.service.puts.size();
        assertEquals(Outcome.UNRESOLVED, f.work.reconcile(lease, f.open(lease)));
        var next = f.claim();
        assertNotNull(next.pending());
        assertTrue(f.work.baseline(next).isEmpty());
        f.service.generation++;
        assertEquals(Outcome.DIVERGED, f.work.reconcile(next, f.open(next)));
        var review = f.claim();
        assertEquals(next.pending(), review.pending());
        assertTrue(f.work.baseline(review).isEmpty());
        assertArrayEquals(SOURCE, f.work.source(review));
        assertTrue(f.retained() > SOURCE.length);
        assertEquals(sent, f.service.puts.size());
    }

    @Test void multipleTaskCompletionsAndPeerReopeningKeepTaskIdsAndRecordedWork() throws Exception {
        var f = new Fixture(false);
        String source = "\ufeff---\r\nkeep: yes\r\n---\r\n- [ ] Check\r\n- [ ] Publish\r\n";
        f.write(source.getBytes(UTF_8));
        assertEquals(3, f.run().accepted());
        var tasks = store.transaction(f.owner, () -> store.service().tasks());
        assertEquals(2, tasks.size());
        var start = java.time.Instant.parse("2026-11-08T09:00:00Z");
        var activity = store.transaction(f.owner, () -> store.service().createActivity(new CreateActivity(
                tasks.stream().findFirst().orElseThrow().id(), new OwnerId(f.owner), start,
                Optional.of(start.plusSeconds(300)), "Original work", java.util.Set.of())));
        for (var task : tasks) {
            store.transaction(f.owner, () -> store.service().updateTaskPlanning(new UpdateTaskPlanning(
                    task.id(), task.version(), new TaskPlanning(TaskStatus.COMPLETED,
                            task.planning().scheduledDate(), Optional.of(store.now())))));
        }
        var completed = source.replace("[ ]", "[x]").getBytes(UTF_8);
        assertArrayEquals(completed, f.read());
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        assertEquals(1, java.util.Collections.frequency(f.service.puts, "root"));
        assertArrayEquals(completed, f.accepted(f.note).source());
        f.tablet(completed, source.getBytes(UTF_8));
        f.service.puts.clear();
        assertEquals(1, f.run().accepted());
        assertEquals(new RemarkableSync.Result(0, 3, 0, 0), f.run());
        assertTrue(f.service.puts.isEmpty());
        assertArrayEquals(source.getBytes(UTF_8), f.read());
        store.transaction(f.owner, () -> {
            var reopened = store.service().tasks();
            assertEquals(2, reopened.size());
            assertEquals(tasks.stream().map(Task::id).collect(java.util.stream.Collectors.toSet()),
                    reopened.stream().map(Task::id).collect(java.util.stream.Collectors.toSet()));
            assertTrue(reopened.stream().allMatch(task -> task.planning().status() == TaskStatus.NOT_STARTED));
            assertEquals(activity, store.service().activity(activity.id()).orElseThrow());
            return null;
        });
    }

    @Test void inboundCheckmarkUpdatesExactlyOneLinkedTaskAndReplacesTheBaselineAtomically() throws Exception {
        var f = new Fixture();
        var first = f.claim();
        f.send(first);
        assertEquals(Outcome.CONFIRMED, f.work.reconcile(first, f.open(first)));
        var lease = f.claim();
        var before = f.work.baseline(lease).orElseThrow().open();
        var originalTask = store.transaction(f.owner, () -> store.service().tasks().stream().findFirst().orElseThrow());
        byte[] incoming = new String(SOURCE, UTF_8).replace("[ ]", "[x]").getBytes(UTF_8);
        var edited = RemarkableTextEdit.propose(before.notebook(), lease.note(), SOURCE, before.baseline(),
                incoming, UUID.randomUUID()).orElseThrow();
        var copy = RemarkableCopy.prepare(lease.note(), incoming, edited);
        var hash = fingerprint(edited).legacyRevision();
        assertThrows(ApiFailure.class, () -> f.work.accept(lease, hash, copy, "Mismatch".getBytes(UTF_8)));
        assertArrayEquals(SOURCE, f.work.source(lease));
        f.work.accept(lease, hash, copy, incoming);
        var next = f.claim();
        assertFalse(next.dirty());
        assertArrayEquals(incoming, f.work.source(next));
        assertArrayEquals(incoming, f.work.baseline(next).orElseThrow().open().source());
        assertTrue(f.retained() > incoming.length);
        store.transaction(f.owner, () -> {
            var tasks = store.service().tasks();
            assertEquals(1, tasks.size());
            var task = tasks.stream().findFirst().orElseThrow();
            assertEquals(originalTask.id(), task.id());
            assertEquals("COMPLETED", task.planning().status().name());
            assertEquals(1, store.list(RemarkableCopy.TYPE).size());
            return null;
        });
        f.write("Later".getBytes(UTF_8));
        assertThrows(ApiFailure.class, () -> f.work.accept(next, hash, copy, incoming));
    }
}
