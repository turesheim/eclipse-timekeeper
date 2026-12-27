package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.CloudProbe.check;
import static net.resheim.timekeeper.server.RemarkableCloud.*;
import static net.resheim.timekeeper.server.RemarkablePublication.*;

import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;

/** Exercise the selection saved by Desktop while the disposable application is stopped. */
public final class DesktopWorkerProbe {
    private static final String OWNER = "owner-a";
    private static final String URL = "jdbc:h2:file:/tmp/test;IFEXISTS=TRUE;USER=sa";
    private static final VaultPath FOLDER = new VaultPath("Studio");
    private static final UUID MIXED = UUID.fromString("8d781595-c810-416c-9185-41e3b5502d6e");

    public static void main(String[] args) throws Exception {
        for (var nic : NetworkInterface.networkInterfaces().toList())
            check(nic.isLoopback(), "Test requires a loopback-only network");
        check(Files.isDirectory(Path.of("/desktop-fixture")), "Missing test directory");
        var input = JsonValues.MAPPER.readTree(System.in);
        var key = Optional.of(input.path("key").textValue());
        var exchange = new CloudProbe.Writer();
        var other = new CloudProbe.Writer();
        var peer = connect(other, pair(other, input.path("code").textValue()));
        var original = RemarkableLibrary.open(peer);
        boolean publish = args.length == 1 && args[0].equals("publish");
        check(publish || args.length == 1 && args[0].equals("reconcile"), "Expected a worker stage");
        if (publish) {
            check(original.entries().size() == 2 && original.root().generation() == 1, "Expected a fresh disposable library");
        } else {
            check(original.entries().size() == 7 && original.entries().containsKey(MIXED.toString()),
                    "Expected the prepared peer library");
        }
        var store = new ServerStore();
        var limits = new VaultLimits();
        try (var schema = WorkerProbe.open(URL, 0, store, limits); var datasource = store.datasource) {
            var vault = new VaultCollection(store, limits);
            var binding = store.transaction(OWNER, () -> new RemarkableConnections(store, key).workerBinding());
            check(binding.account().equals(original.account()), "Account mismatch");
            var work = new RemarkableWork(store, limits, key);
            var schedule = new RemarkableSchedule(store, limits, key, exchange);
            var folder = store.transaction(OWNER, () -> VaultCollection.id(vault.get(FOLDER)));
            var local = store.transaction(OWNER, () -> VaultCollection.id(vault.get(FOLDER.resolve("Workshop.md"))));
            var selected = work.plan(OWNER);
            check(selected.items().size() == 4 && selected.known().size() == (publish ? 0 : 4)
                    && selected.items().stream().anyMatch(item -> item.local().equals(local)), "Unexpected Desktop selection");
            if (publish) {
                schedule.execute(schedule.claim(OWNER).orElseThrow());
                var published = work.plan(OWNER);
                check(exchange.mutations == 4 && published.known().size() == 4, "Unexpected publication count");
                var note = new RemarkableSource.Identity(OWNER, local, published.known().get(local).remote());
                WorkerProbe.peerEdit(peer, note, "# Test note\nPlan\n", "# Field notes\nPlan\n");
                var library = RemarkableLibrary.open(peer);
                var target = new Target(OWNER, library.account(), UUID.randomUUID(), MIXED, UUID.randomUUID(),
                        library.root(), null);
                var mixed = CloudProbe.copyFromSeed(library, MIXED, published.known().get(folder).remote());
                notebook(library, target, mixed).orElseThrow().send(new CloudProbe.Lease(target));
                check(RemarkableLibrary.open(peer).entries().entrySet().containsAll(original.entries().entrySet()),
                        "Changed a pre-existing entry");
                System.out.println("PASS saved Desktop scope, paired device, peer edit and new mixed notebook");
                return;
            }

            var note = new RemarkableSource.Identity(OWNER, local, selected.known().get(local).remote());
            for (int pass = 0; pass < 2; pass++) {
                store.transaction(OWNER, () -> {
                    schedule.request(binding, new RemarkableSelection(store, limits, binding));
                    return null;
                });
                schedule.execute(schedule.claim(OWNER).orElseThrow());
            }
            var incoming = store.transaction(OWNER, () -> vault.get(FOLDER.resolve("Ink and images.md")));
            var id = VaultCollection.id(incoming);
            check(work.plan(OWNER).known().get(id).remote().equals(MIXED), "Lost imported identity");
            var source = store.transaction(OWNER, () -> vault.read(vault.get(local)));
            check(Arrays.equals(source, "# Field notes\nShared plan\n".getBytes(UTF_8)), "Missing peer or WebDAV edit");
            var originalText = store.transaction(OWNER, () -> vault.read(vault.get(id)));
            check(Arrays.equals(originalText, Files.readAllBytes(Path.of("/desktop-fixture/note.md"))), "Changed drawing text");
            var current = RemarkableLibrary.open(peer);
            check(exchange.mutations == 1 && current.root().generation() == original.root().generation() + 1
                    && current.entries().size() == 7, "Unexpected or duplicate publication");
            for (var entry : original.entries().entrySet()) {
                if (!entry.getKey().equals(note.notebook().toString()))
                    check(entry.getValue().equals(current.entries().get(entry.getKey())), "Unrelated cloud change");
            }
            var merged = current.download(note.notebook(), current.metadata(note.notebook()).revision());
            RemarkableText.read(merged).bind(note, source);
            System.out.println("PASS WebDAV and peer edits merged once, same notebook, same application database and mixed import");
        }
    }
}
