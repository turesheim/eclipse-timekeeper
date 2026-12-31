package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.CloudProbe.check;
import static net.resheim.timekeeper.server.JsonValues.object;
import static net.resheim.timekeeper.server.RemarkableCloud.*;
import static net.resheim.timekeeper.server.RemarkablePublication.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;

import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier;

/** Runs the packaged schema, vault and worker only in CloudProbe's disposable namespace. */
final class WorkerProbe implements AutoCloseable {
    static final boolean POSTGRES = Boolean.getBoolean("dagsverk.rig.postgres");
    private static final int INTERRUPTED_AFTER_ACCEPTANCE = 73;
    static final String POSTGRES_URL = "jdbc:postgresql://127.0.0.1:5432/postgres?user=fixture";
    private static final String URL = POSTGRES ? POSTGRES_URL : "jdbc:h2:file:/tmp/worker";
    private static final String OWNER = UUID.randomUUID().toString();
    private static final Optional<String> KEY = Optional.of(Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(32)));
    private static final VaultPath DIRECTORY = new VaultPath("Workshop");
    private static final VaultPath NOTE = DIRECTORY.resolve("Plan.md");
    private static final String SOURCE = "\ufeff---\r\nkeep: yes\r\n---\r\n- [ ] Check\r\nFørste 🐦\r\n[[Øya]]\r\n";
    private final ServerStore store = new ServerStore();
    private final VaultLimits limits = new VaultLimits();
    private final RemarkableConnections auth = new RemarkableConnections(store, KEY);
    private final CloudProbe.Writer writer = new CloudProbe.Writer();
    private final RemarkableSchedule schedule = new RemarkableSchedule(store, limits, KEY, writer);
    private final VaultCollection vault = new VaultCollection(store, limits);
    private final Connection schema;

    private WorkerProbe(int seconds) throws Exception {
        schema = open(URL, seconds, store, limits);
    }

    static Connection open(String url, int seconds, ServerStore store, VaultLimits limits) throws Exception {
        var schema = DriverManager.getConnection(url);
        ServerSchema.initializeOrValidate(schema, false);
        store.restoreFence = new InstanceRestoreFence();
        store.restoreFence.initialize(schema);
        // Journal history records the same build identity as the packaged application's REST writes.
        store.serverInfo = new ServerInfo();
        store.serverInfo.deployment = Optional.empty();
        store.serverInfo.spkVersion = Optional.empty();
        store.serverInfo.initialize();
        store.clock = new BackendClock() {
            @Override public Instant now() { return super.now().plusSeconds(seconds); }
        };
        store.slowTransactionMillis = 5_000;
        store.jdbcUrl = url;
        store.datasource = AgroalDataSource.from(new AgroalDataSourceConfigurationSupplier()
                .connectionPoolConfiguration(pool -> pool.maxSize(4).connectionFactoryConfiguration(f -> f.jdbcUrl(url))));
        store.vaultLimits = limits;
        limits.store = store;
        limits.fileBytes = 32_000_000;
        limits.markdownBytes = 1_000_000;
        limits.totalBytes = 128_000_000;
        limits.entries = 500;
        limits.pageSize = 50;
        return schema;
    }

    @Override public void close() throws Exception {
        store.datasource.close();
        schema.close();
    }

    private void initialize(Device device) {
        store.transaction(OWNER, () -> {
            auth.paired(auth.begin(auth.status().etag(), true), device);
            vault.initialize();
            var folder = VaultCollection.id(vault.mkdir(DIRECTORY));
            vault.put(NOTE, null, true, SOURCE.getBytes(UTF_8));
            var excluded = VaultCollection.id(vault.put(DIRECTORY.resolve("Private.md"), null, true, "Local".getBytes(UTF_8)));
            var rules = object().put("paused", false).put("automatic", true);
            rules.putArray("included").add(folder.toString());
            rules.putArray("excluded").add(excluded.toString());
            var scope = new RemarkableSelection(store, limits, auth.binding());
            return scope.save(scope.page(null, null, null, 0, 20).etag(), rules);
        });
    }

    private void change(String updated) {
        store.transaction(OWNER, () -> vault.put(NOTE, vault.tag(vault.get(NOTE)), false, updated.getBytes(UTF_8)));
    }

    /** Only the disposable child JVM exits here. Its receipt and lease must already be durable. */
    public static void main(String[] args) throws Exception {
        CloudProbe.checkLoopback();
        check(POSTGRES && args.length == 1 && args[0].equals("interrupt-after-acceptance"),
                "Requires the isolated PostgreSQL rehearsal");
        var input = new DataInputStream(System.in);
        String owner = input.readUTF();
        var key = Optional.of(input.readUTF());
        var child = new ServerStore();
        var bounds = new VaultLimits();
        try (var schema = open(URL, 0, child, bounds); var pool = child.datasource) {
            var client = new CloudProbe.Writer();
            client.afterAcceptance = () -> Runtime.getRuntime().halt(INTERRUPTED_AFTER_ACCEPTANCE);
            var replica = new RemarkableSchedule(child, bounds, key, client);
            replica.execute(replica.claim(owner).orElseThrow());
            throw new IllegalStateException("Replica returned without a successful root update");
        }
    }

    private void interruptReplica(RemarkableCloud peer) throws Exception {
        var before = peer.root();
        var process = new ProcessBuilder("/jdk/bin/java", "-XX:ActiveProcessorCount=2", "-Xmx384m",
                "-Duser.home=/tmp", "-Ddagsverk.rig.postgres=true", "-Djava.awt.headless=true",
                "-cp", "/client:/client/*", WorkerProbe.class.getName(), "interrupt-after-acceptance")
                .redirectError(ProcessBuilder.Redirect.INHERIT).redirectOutput(ProcessBuilder.Redirect.INHERIT).start();
        try {
            try (var out = new DataOutputStream(process.getOutputStream())) {
                out.writeUTF(OWNER);
                out.writeUTF(KEY.orElseThrow());
            }
            check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == INTERRUPTED_AFTER_ACCEPTANCE,
                    "Replica did not stop after cloud acceptance");
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
        check(peer.root().generation() == before.generation() + 1, "Unexpected root change after interruption");
        check(schedule.claim(OWNER).isEmpty(), "Another worker stole the unexpired replica lease");
        System.out.println("PASS PostgreSQL replica JVM stopped after cloud acceptance and retained its lease");
    }

    private RemarkableRefresh background() {
        return background(store, limits, KEY, writer);
    }

    static RemarkableRefresh background(ServerStore store, VaultLimits limits, Optional<String> key, CloudProbe.Writer writer) {
        var refresh = new RemarkableRefresh();
        refresh.store = store;
        refresh.datasource = store.datasource;
        refresh.restoreFence = store.restoreFence;
        refresh.limits = limits;
        refresh.exchange = writer;
        refresh.keys = new RemarkableDeviceKey(key, "account-archives");
        refresh.start(null);
        return refresh;
    }

    /** Real periodic sweeps, two pools on the same database, no manual request or direct scheduler call. */
    private void automatic(RemarkableCloud peer, String updated) throws Exception {
        var id = identity();
        var before = peer.root();
        int sent = writer.mutations;
        try (var other = new WorkerProbe(600)) {
            var first = background();
            var second = other.background();
            try {
                change(updated);
                long deadline = System.nanoTime() + java.time.Duration.ofSeconds(45).toNanos();
                while (true) {
                    var status = store.transaction(OWNER, () -> new RemarkableStatus(store, limits, auth.binding(),
                            first.scheduler()).page(null, 0, 10).body());
                    if ("UP_TO_DATE".equals(status.path("phase").asText())) break;
                    check(System.nanoTime() < deadline, "Periodic worker failed to converge");
                    Thread.sleep(250);
                }
                check(writer.mutations - sent + other.writer.mutations == 1, "Repeated automatic publication");
                var library = RemarkableLibrary.open(peer);
                check(library.root().generation() == before.generation() + 1, "Unexpected automatic root generation");
                var book = library.download(id.notebook(), library.metadata(id.notebook()).revision());
                RemarkableText.read(book).bind(id, updated.getBytes(UTF_8));
                checkSource(updated);
                System.out.println("PASS two periodic workers, separate pools, automatic save and exactly one root change");
            } finally {
                first.close();
                second.close();
            }
        }
    }

    private void checkSource(String expected) {
        var bytes = store.transaction(OWNER, () -> vault.read(vault.get(NOTE)));
        check(Arrays.equals(expected.getBytes(UTF_8), bytes), "Unexpected Markdown bytes");
    }

    private RemarkableSource.Identity identity() {
        var plan = new RemarkableWork(store, limits, KEY).plan(OWNER);
        var id = store.transaction(OWNER, () -> VaultCollection.id(vault.get(NOTE)));
        check(plan.known().size() == 3, "Unexpected mappings");
        return new RemarkableSource.Identity(OWNER, id, plan.known().get(id).remote());
    }

    private void pass(boolean request, String phase) {
        if (request) {
            store.transaction(OWNER, () -> {
                var binding = auth.workerBinding();
                schedule.request(binding, new RemarkableSelection(store, limits, binding));
                return null;
            });
        }
        var job = schedule.claim(OWNER).orElseThrow();
        var replica = new RemarkableSchedule(store, limits, KEY, new CloudProbe.Writer());
        check(replica.claim(OWNER).isEmpty(), "Duplicate worker lease");
        schedule.execute(job);
        var status = store.transaction(OWNER, () -> new RemarkableStatus(store, limits, auth.binding(),
                Optional.of(schedule)).page(null, 0, 10).body());
        check(phase.equals(status.path("phase").asText()), "Unexpected phase " + status.path("phase"));
        if (phase.equals("ATTENTION"))
            check("OVERLAP".equals(status.at("/issues/0/reason").asText())
                    && status.at("/issues/0/comparison").asBoolean(), "Missing retained conflict");
    }

    static void peerEdit(RemarkableCloud peer, RemarkableSource.Identity id, String before, String after)
            throws IOException {
        var base = RemarkableLibrary.open(peer);
        var version = base.metadata(id.notebook()).revision();
        var original = base.download(id.notebook(), version);
        var prior = before.getBytes(UTF_8);
        var map = RemarkableText.read(original).bind(id, prior);
        var target = new Target(id.owner(), base.account(), id.entry(), id.notebook(), UUID.randomUUID(), base.root(), version);
        var changed = RemarkableTextEdit.propose(original, id, prior, map, after.getBytes(UTF_8), target.operation()).orElseThrow();
        notebook(base, target, changed).orElseThrow().send(new CloudProbe.Lease(target));
    }

    /** The peer adds a new copy under the mapped folder. Check what the worker actually stores in Notes. */
    private void incoming(RemarkableCloud peer) throws Exception {
        var work = new RemarkableWork(store, limits, KEY);
        var folder = store.transaction(OWNER, () -> VaultCollection.id(vault.get(DIRECTORY)));
        var parent = work.plan(OWNER).known().get(folder).remote();
        var base = RemarkableLibrary.open(peer);
        var target = new Target(OWNER, base.account(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                base.root(), null);
        var original = CloudProbe.copyForImport(target.item(), parent);
        notebook(base, target, original).orElseThrow().send(new CloudProbe.Lease(target));
        var root = peer.root();
        int sent = writer.mutations;
        pass(true, "ATTENTION"); // The previous note still needs review. Other notes must continue to sync.
        var note = store.transaction(OWNER, () -> vault.get(DIRECTORY.resolve("Ink and images.md")));
        var local = VaultCollection.id(note);
        check(target.item().equals(work.plan(OWNER).known().get(local).remote()), "Incoming identity changed");
        var lease = work.claim(OWNER, local).orElseThrow();
        var retained = work.baseline(lease).orElseThrow().open();
        work.release(lease);
        check(retained.previews().size() == 1, "Expected one mapped panel");
        String name = retained.previews().getFirst().filename();
        byte[] asset = store.transaction(OWNER, () -> JournalAssets.bytes(new JournalAssets(store).get(name)));
        byte[] source = store.transaction(OWNER, () -> vault.read(vault.get(local)));
        var preview = RemarkablePreview.render(original, original.pages().getFirst().id()).getFirst();
        check(preview.png().equals(java.nio.ByteBuffer.wrap(asset)), "Displayed PNG differs from accepted page");
        check(Arrays.equals(source, retained.source()) && new String(source, UTF_8).endsWith("![[" + name + "]]"),
                "Missing portable preview reference");
        for (var member : original.memberNames())
            check(original.member(member).equals(retained.notebook().member(member)), "Changed original member");
        pass(true, "ATTENTION");
        check(sent == writer.mutations && root.equals(peer.root()) && work.plan(OWNER).known().size() == 4,
                "Repeated import published or duplicated the drawing");
        var output = Path.of("/desktop-fixture");
        if (Files.isDirectory(output)) {
            Files.write(output.resolve("note.md"), source, StandardOpenOption.CREATE_NEW);
            Files.write(output.resolve("panel.png"), asset, StandardOpenOption.CREATE_NEW);
            for (String scene : List.of("original.rm", "pen-added.rm", "pen-moved.rm", "pen-erased.rm"))
                Files.copy(Path.of("/notebook", scene), output.resolve(scene));
        }
        System.out.println("PASS mixed notebook import, original members, portable Markdown, PNG and repeat pass");
    }

    /** A linked PNG and generated pages must travel with a new note, never as unrelated notebooks. */
    private void graphics(RemarkableCloud peer) throws Exception {
        var png = Path.of("/notebook/foto.png");
        if (!Files.isRegularFile(png)) return; // The wheel-only fixture has no placed images.
        var photo = Files.readAllBytes(png);
        var path = DIRECTORY.resolve("Field notes.md");
        String source = "# Trip\n\n| City | Days |\n| --- | ---: |\n| Oslo | 2 |\n\n"
                + "![Field photo](Photo.png)\n\n```mermaid\nflowchart LR\nA --> B\n```";
        var entry = store.transaction(OWNER, () -> {
            vault.put(DIRECTORY.resolve("Photo.png"), null, true, photo);
            return VaultCollection.id(vault.put(path, null, true, source.getBytes(UTF_8)));
        });
        var previous = RemarkableLibrary.open(peer).entries();
        int sent = writer.mutations;
        pass(false, "ATTENTION");
        var work = new RemarkableWork(store, limits, KEY);
        var id = work.plan(OWNER).known().get(entry).remote();
        var library = RemarkableLibrary.open(peer);
        check(library.entries().size() == previous.size() + 1
                && library.entries().entrySet().containsAll(previous.entrySet()), "Unrelated asset published");
        var book = library.download(id, library.metadata(id).revision());
        var lease = work.claim(OWNER, entry).orElseThrow();
        var copy = work.baseline(lease).orElseThrow().open();
        work.release(lease);
        check(book.pages().size() == 4 && copy.figures().size() == 3 && copy.previews().isEmpty()
                && Arrays.equals(copy.source(), source.getBytes(UTF_8)), "Missing source or unexpected preview");
        for (var page : book.pages().subList(1, 4))
            check(page.placements().size() == 1 && RemarkablePreview.render(book, page.id()).size() == 1,
                    "Missing image placement");
        var attachment = book.pages().get(2).placements().getFirst();
        check(book.member(attachment.member()).equals(java.nio.ByteBuffer.wrap(photo)), "Changed original photo");
        String updated = source.replace("Trip", "Journey");
        store.transaction(OWNER, () -> vault.put(path, vault.tag(vault.get(path)), false, updated.getBytes(UTF_8)));
        pass(false, "ATTENTION");
        pass(true, "ATTENTION");
        var latest = RemarkableLibrary.open(peer);
        var edited = latest.download(id, latest.metadata(id).revision());
        var identity = new RemarkableSource.Identity(OWNER, entry, id);
        RemarkableText.read(edited).bind(identity, updated.getBytes(UTF_8));
        for (var name : book.memberNames()) {
            if (!name.equals(id + "/" + book.pages().getFirst().id() + ".rm"))
                check(book.member(name).equals(edited.member(name)), "Changed unrelated image page or member");
        }
        check(writer.mutations == sent + 2, "Repeat pass published or duplicated the photo");
        System.out.println("PASS worker table, original photo, flowchart, prose edit and stable cloud members");

        String inserted = updated.replace("# Journey", "# Journey\nBring a map");
        store.transaction(OWNER, () -> vault.put(path, vault.tag(vault.get(path)), false, inserted.getBytes(UTF_8)));
        pass(false, "ATTENTION");
        pass(true, "ATTENTION");
        var shifted = RemarkableLibrary.open(peer);
        var moved = shifted.download(id, shifted.metadata(id).revision());
        check(writer.mutations == sent + 3 && shifted.root().generation() == latest.root().generation() + 1
                && moved.memberNames().equals(edited.memberNames()), "Unexpected publication after insertion");
        RemarkableText.read(moved).bind(identity, inserted.getBytes(UTF_8));
        for (var name : edited.memberNames()) {
            if (!name.equals(id + "/" + edited.pages().getFirst().id() + ".rm"))
                check(edited.member(name).equals(moved.member(name)), "Insertion changed a graphic or native layout");
        }
        System.out.println("PASS one insertion preserved all three native graphics and original file identities");

        // Change one swatch in the synthetic banner independently of the Markdown.
        var image = ImageIO.read(new ByteArrayInputStream(photo));
        for (int y = 0; y < image.getHeight() / 4; y++)
            for (int x = 0; x < image.getWidth() / 4; x++) image.setRGB(x, y, 0xffad376e);
        var out = new ByteArrayOutputStream();
        check(ImageIO.write(image, "PNG", out), "No PNG writer");
        var replacement = out.toByteArray();
        var file = DIRECTORY.resolve("Photo.png");
        store.transaction(OWNER, () -> vault.put(file, vault.tag(vault.get(file)), false, replacement));
        pass(false, "ATTENTION");
        pass(true, "ATTENTION");
        var refreshed = RemarkableLibrary.open(peer);
        var result = refreshed.download(id, refreshed.metadata(id).revision());
        check(writer.mutations == sent + 4 && refreshed.root().generation() == shifted.root().generation() + 1
                && refreshed.entries().size() == shifted.entries().size()
                && refreshed.entries().entrySet().containsAll(previous.entrySet()), "Unexpected image publication");
        check(moved.pages().equals(result.pages()) && moved.memberNames().equals(result.memberNames()),
                "Changed page, placement or file identity");
        for (var name : moved.memberNames()) {
            var expected = name.equals(attachment.member()) ? java.nio.ByteBuffer.wrap(replacement) : moved.member(name);
            check(expected.equals(result.member(name)), "Incorrect member after photo refresh");
        }
        check(Arrays.equals(inserted.getBytes(UTF_8), store.transaction(OWNER, () -> vault.read(vault.get(path)))),
                "Attachment edit rewrote Markdown");
        var output = Path.of("/desktop-fixture");
        if (Files.isDirectory(output)) {
            Files.write(output.resolve("photo-before.png"), RemarkableReview.bytes(moved.member(attachment.member())),
                    StandardOpenOption.CREATE_NEW);
            Files.write(output.resolve("photo-after.png"), RemarkableReview.bytes(result.member(attachment.member())),
                    StandardOpenOption.CREATE_NEW);
        }
        System.out.println("PASS one new PNG, original placement, unchanged Markdown and all other members, no echo");
        byte[] both = inserted.replace("Bring a map", "Bring a map\nBring water").getBytes(UTF_8);
        store.transaction(OWNER, () -> {
            vault.put(path, vault.tag(vault.get(path)), false, both);
            return vault.put(file, vault.tag(vault.get(file)), false, photo);
        });
        pass(false, "ATTENTION");
        pass(true, "ATTENTION");
        var combined = RemarkableLibrary.open(peer);
        var restored = combined.download(id, combined.metadata(id).revision());
        check(writer.mutations == sent + 5 && combined.root().generation() == refreshed.root().generation() + 1
                && restored.memberNames().equals(book.memberNames()), "Expected exactly one combined publication");
        RemarkableText.read(restored).bind(identity, both);
        for (var name : book.memberNames()) {
            if (!name.equals(id + "/" + book.pages().getFirst().id() + ".rm"))
                check(book.member(name).equals(restored.member(name)), "Original picture or placement was lost");
        }
        System.out.println("PASS one root update for simultaneous paragraph insertion and original PNG restoration");
    }

    /** A second client draws on one of two identical diagrams in each language. */
    private void diagrams(RemarkableCloud peer) throws Exception {
        var records = Path.of("/notebook");
        if (!Files.exists(records.resolve("foto.png"))) return; // The wheel-only fixture lacks image support.
        var desktop = Path.of("/desktop-fixture");
        if (Files.isDirectory(desktop))
            Files.copy(records.resolve("diagram-added.records"), desktop.resolve("diagram-added.records"));
        var path = DIRECTORY.resolve("Coast route.md");
        byte[] source = DiagramProbe.SOURCE.getBytes(UTF_8);
        var entry = store.transaction(OWNER, () -> VaultCollection.id(vault.put(path, null, true, source)));
        pass(false, "ATTENTION");
        var work = new RemarkableWork(store, limits, KEY);
        var id = work.plan(OWNER).known().get(entry).remote();
        var identity = new RemarkableSource.Identity(OWNER, entry, id);
        var library = RemarkableLibrary.open(peer);
        var original = library.download(id, library.metadata(id).revision());
        var updated = DiagramProbe.SOURCE.replace("Next stop", "Next stop\r\nGo via the bay").getBytes(UTF_8);
        byte[] expected = source;
        String previous = null;
        for (var stage : List.of("added", "moved", "erased")) {
            var revision = library.metadata(id).revision();
            var target = new Target(OWNER, library.account(), entry, id, UUID.randomUUID(), library.root(), revision);
            var marked = DiagramProbe.annotate(original, library.download(id, revision), records, stage);
            notebook(library, target, marked).orElseThrow().send(new CloudProbe.Lease(target));
            var accepted = peer.root();
            int writes = writer.mutations;
            if (stage.equals("moved")) {
                store.transaction(OWNER, () -> vault.put(path, vault.tag(vault.get(path)), false, updated));
                expected = updated;
                writes++;
            }
            pass(true, "ATTENTION");
            pass(true, "ATTENTION");
            library = RemarkableLibrary.open(peer);
            var result = library.download(id, library.metadata(id).revision());
            check(writer.mutations == writes && library.root().generation() == accepted.generation()
                    + (stage.equals("moved") ? 1 : 0), "Unexpected write after a diagram edit");
            check(result.memberNames().equals(original.memberNames()), "Changed diagram inventory");
            for (var name : marked.memberNames())
                if (!name.equals(id + "/" + original.pages().getFirst().id() + ".rm"))
                    check(marked.member(name).equals(result.member(name)), "Changed native ink or diagram");
            check(Arrays.equals(expected, store.transaction(OWNER, () -> vault.read(vault.get(path)))),
                    "Changed diagram Markdown");
            var lease = work.claim(OWNER, entry).orElseThrow();
            var copy = work.baseline(lease).orElseThrow().open();
            work.release(lease);
            var rows = DiagramProbe.view(identity, copy, expected, !stage.equals("erased"));
            String overlay = rows.get(1).path("ink").asText();
            if (stage.equals("moved")) check(!overlay.equals(previous), "Stale diagram ink");
            previous = overlay;
        }
        System.out.println("PASS duplicate Mermaid and PlantUML figures, added, moved and erased ink, prose edit and no echo");
    }

    static void run(Device device, Device other) throws Exception {
        var peer = connect(new CloudProbe.Writer(), other);
        var untouched = RemarkableLibrary.open(peer).entries();
        var updated = SOURCE.replace("Første", "Andre");
        RemarkableSource.Identity id;
        try (var first = new WorkerProbe(0)) {
            first.initialize(device);
            first.pass(false, "UP_TO_DATE");
            id = first.identity();
            first.checkSource(SOURCE);
            check(first.writer.mutations == 3, "Expected only a root, a selected folder and a notebook");
            first.change(updated);
            if (POSTGRES) {
                first.interruptReplica(peer);
            } else {
                first.writer.lose = true;
                first.pass(false, "RETRYING");
                check(first.writer.mutations == 4, "Repeated an uncertain request");
            }
        }
        var accepted = peer.root();
        // Advance only the isolated store's clock past the lease or retry delay, then reopen the same database.
        try (var reopened = new WorkerProbe(600)) {
            reopened.pass(false, "UP_TO_DATE");
            check(reopened.writer.mutations == 0 && accepted.equals(peer.root()), "Recovery rewrote the root");
            check(id.equals(reopened.identity()), "Document identity changed after restart");
            reopened.checkSource(updated);
            System.out.println("PASS packaged worker, recursive selection, exclusion, "
                    + (POSTGRES ? "PostgreSQL" : "H2") + " reopen and no replay");

            peerEdit(peer, id, updated, updated.replace("[ ]", "[x]"));
            reopened.change(updated.replace("Andre", "Tredje"));
            reopened.pass(false, "UP_TO_DATE");
            var merged = updated.replace("[ ]", "[x]").replace("Andre", "Tredje");
            reopened.checkSource(merged);
            reopened.pass(true, "UP_TO_DATE");
            check(reopened.writer.mutations == 1, "Convergence duplicated an edit");

            String fourth = merged.replace("Tredje", "Fjerde");
            reopened.automatic(peer, fourth);
            int sent = reopened.writer.mutations;
            String edited = fourth.replace("Øya", "Havn");
            peerEdit(peer, id, fourth, edited);
            String suffix = "- [ ] Ny 🐦\r\n";
            reopened.change(fourth + suffix);
            reopened.pass(false, "UP_TO_DATE");
            reopened.checkSource(edited + suffix);
            sent++;
            check(reopened.writer.mutations == sent, "Expected a single append");
            String extended = edited + suffix + "Etterpå\r\n";
            peerEdit(peer, id, edited + suffix, extended);
            var appended = peer.root();
            reopened.pass(true, "UP_TO_DATE");
            reopened.pass(true, "UP_TO_DATE");
            reopened.checkSource(extended);
            check(reopened.writer.mutations == sent && appended.equals(peer.root()), "Repeated a peer append");
            System.out.println("PASS local and peer appends, independent link edit, CRLF boundaries and no echo");

            String inserted = extended.replace("Fjerde", "Remember the map 🧭  \n\r\nFjerde");
            peerEdit(peer, id, extended, extended.replace("Havn", "Fjord"));
            reopened.change(inserted);
            reopened.pass(false, "UP_TO_DATE");
            String concurrent = inserted.replace("Havn", "Fjord");
            reopened.checkSource(concurrent);
            sent++;
            check(reopened.writer.mutations == sent, "Expected one merged insertion");
            String secondInsertion = concurrent.replace("[[Fjord]]", "Stay together\r\n[[Fjord]]");
            peerEdit(peer, id, concurrent, secondInsertion);
            var stable = peer.root();
            reopened.pass(true, "UP_TO_DATE");
            reopened.pass(true, "UP_TO_DATE");
            reopened.checkSource(secondInsertion);
            check(reopened.writer.mutations == sent && stable.equals(peer.root()) && reopened.identity().equals(id),
                    "Repeated a paragraph insertion or lost identity");
            System.out.println("PASS local and peer paragraph insertions, concurrent wikilink edit and stable notebook");

            peerEdit(peer, id, secondInsertion, secondInsertion.replace("Fjord", "Brygge"));
            String shorter = secondInsertion.replace("\r\nRemember the map 🧭  ", "");
            reopened.change(shorter);
            reopened.pass(false, "UP_TO_DATE");
            reopened.pass(true, "UP_TO_DATE");
            String combined = shorter.replace("Fjord", "Brygge");
            reopened.checkSource(combined);
            sent++;
            check(reopened.writer.mutations == sent, "Expected a single merged paragraph removal");
            String removed = combined.replace("\r\nStay together", "");
            peerEdit(peer, id, combined, removed);
            var afterRemoval = peer.root();
            reopened.pass(true, "UP_TO_DATE");
            reopened.pass(true, "UP_TO_DATE");
            reopened.checkSource(removed);
            check(reopened.writer.mutations == sent && afterRemoval.equals(peer.root()) && reopened.identity().equals(id),
                    "Repeated a peer removal or changed notebook identity");
            System.out.println("PASS explicit paragraph removals, retained peer edit, mixed line endings and no echo");

            peerEdit(peer, id, removed, removed.replace("Fjerde", "Cloud"));
            var ours = removed.replace("Fjerde", "Local");
            reopened.change(ours);
            var competing = peer.root();
            reopened.pass(false, "ATTENTION");
            reopened.pass(true, "ATTENTION");
            reopened.checkSource(ours);
            check(reopened.writer.mutations == sent && competing.equals(peer.root()), "Overwrote a competing edit");
            var latest = RemarkableLibrary.open(peer).entries();
            check(latest.size() == untouched.size() + 3 && latest.entrySet().containsAll(untouched.entrySet()),
                    "Changed an unrelated item or duplicated a document");
            System.out.println("PASS independent edits, Markdown byte preservation, overlap review and stable identities");
            reopened.incoming(peer);
            reopened.graphics(peer);
            reopened.diagrams(peer);
        }
    }
}
