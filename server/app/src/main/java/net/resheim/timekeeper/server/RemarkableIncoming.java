package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;
import static net.resheim.timekeeper.server.RemarkableCloud.*;
import static net.resheim.timekeeper.server.RemarkableInventory.*;
import static net.resheim.timekeeper.server.VaultCollection.*;

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.databind.node.ObjectNode;
import net.resheim.timekeeper.server.RemarkableLibrary.Metadata;
import net.resheim.timekeeper.server.RemarkableSelection.Item;
import net.resheim.timekeeper.server.RemarkableSource.Identity;

/** Discover by metadata only. Download a document only under a confirmed, actively selected folder. */
final class RemarkableIncoming {
    private static final int MAX_HEADERS = 100, MAX_ITEMS = 10;
    private final ServerStore store;
    private final VaultLimits limits;
    private final Optional<String> key;
    private final RemarkableWork work;
    private final PublicationExchange exchange;

    RemarkableIncoming(ServerStore store, VaultLimits limits, Optional<String> key, PublicationExchange exchange) {
        this(store, limits, key, exchange, new RemarkableWork(store, limits, key));
    }

    RemarkableIncoming(ServerStore store, VaultLimits limits, Optional<String> key, PublicationExchange exchange,
            RemarkableWork work) {
        this.store = store;
        this.limits = limits;
        this.key = key;
        this.work = work;
        this.exchange = exchange;
    }

    record Result(int imported, int blocked, UUID next) {
        @Override public String toString() { return "Result[imported=" + imported + ", blocked=" + blocked + "]"; }
    }

    /** A sorted cursor bounds metadata work. The following pass revisits children of newly adopted folders. */
    Result run(String owner, UUID after) {
        var plan = work.plan(owner);
        if (plan.items().stream().noneMatch(item -> item.folder() && item.parent() != null))
            return new Result(0, 0, null);
        var library = RemarkableLibrary.open(connect(exchange, work.device(plan)));
        library.publisher();
        var destinations = destinations(plan, library);
        if (destinations.isEmpty()) return new Result(0, 0, null);
        var reserved = new HashSet<UUID>();
        plan.known().values().forEach(known -> reserved.add(known.remote()));
        long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        int examined = 0, imported = 0, blocked = 0;
        UUID cursor = after;
        for (var remote : library.ids().stream().sorted().toList()) {
            if (reserved.contains(remote) || after != null && remote.compareTo(after) <= 0) continue;
            if (examined >= MAX_HEADERS || imported + blocked >= MAX_ITEMS || System.nanoTime() - deadline >= 0)
                return new Result(imported, blocked, cursor);
            cursor = remote;
            examined++;
            work.device(plan); // A pause or connection change also stops metadata discovery.
            Metadata metadata;
            try {
                metadata = library.metadata(remote);
            } catch (Failure failure) {
                if (failure.problem != Problem.UNSUPPORTED && failure.problem != Problem.INCOMPLETE) throw failure;
                // No verified destination. An unreadable header says nothing about other items or deletions.
                continue;
            }
            var parent = destinations.get(metadata.parent());
            if (parent == null || metadata.deleted()) continue;
            boolean folder = "CollectionType".equals(metadata.type());
            if (!folder && !"DocumentType".equals(metadata.type())) continue;
            try {
                if (!store.transaction(owner, () -> allowed(plan, parent, metadata) != null)) continue;
                var prepared = folder ? null : prepare(plan, metadata, library);
                library.checkCurrent();
                if (store.transaction(owner, () -> adopt(plan, parent, metadata, prepared))) imported++;
            } catch (IOException | RemarkableSource.Conflict unsupported) {
                blocked++;
            } catch (Failure failure) {
                if (failure.problem != Problem.UNSUPPORTED && failure.problem != Problem.INCOMPLETE) throw failure;
                blocked++;
            } catch (ApiFailure failure) {
                if (failure.status == 412 || failure.status == 401 || failure.status >= 500 && failure.status != 507)
                    throw failure;
                blocked++;
            }
        }
        return new Result(imported, blocked, null);
    }

    private static Map<String, Item> destinations(RemarkableInventory plan, RemarkableLibrary library) {
        var confirmed = new HashMap<UUID, UUID>();
        var results = new HashMap<String, Item>();
        for (var item : plan.items()) {
            if (!item.folder()) continue;
            var known = plan.known().get(item.local());
            if (known == null) continue;
            var entry = library.entries().get(known.remote().toString());
            var parent = confirmed.get(item.parent());
            if (item.parent() != null && parent == null || entry == null
                    || !known.current(item, entry.hash(), new Place(parent, item.title()))) continue;
            confirmed.put(item.local(), known.remote());
            // Top-level placement of individual explicit notes is never a general import rule.
            if (item.parent() != null) results.put(known.remote().toString(), item);
        }
        return results;
    }

    private record Prepared(Identity note, byte[] source, RemarkableCopy copy) {
        @Override public String toString() { return "Prepared[]"; }
    }

    private static Prepared prepare(RemarkableInventory plan, Metadata metadata, RemarkableLibrary library) throws IOException {
        var identity = new Identity(plan.owner(), UUID.randomUUID(), metadata.id());
        var notebook = library.download(metadata.id(), metadata.revision());
        var panels = RemarkablePanels.render(notebook);
        byte[] bytes = panels.append(RemarkableText.read(notebook).importedSource(identity).orElse(new byte[0]));
        if (bytes.length == 0) throw new Failure(Problem.UNSUPPORTED);
        return new Prepared(identity, bytes, RemarkableCopy.prepare(identity, bytes, notebook, panels));
    }

    /** Recheck before downloading and again under the owner lock before creating either object. */
    private ObjectNode allowed(RemarkableInventory plan, Item parent, Metadata metadata) {
        var binding = new RemarkableConnections(store, key).workerBinding();
        var scope = work.scope(binding);
        if (!binding.account().equals(plan.account()) || !plan.valid(scope)) throw new ApiFailure(412, "STALE_VERSION");
        var directory = new VaultIndex(store).get(parent.local());
        if (parent.parent() == null || !folder(directory) || !scope.active(directory) || !parent.tag().equals(etag(directory)))
            return null;
        var expected = plan.known().get(parent.local());
        var id = RemarkableWork.key(plan.account(), plan.collection(), parent.local());
        if (store.resourceVersion(RemarkableWork.TYPE, id) != expected.version()
                || !expected.remote().toString().equals(metadata.parent())) return null;
        // Includes excluded entries, pending operations, detached notes and retained tombstones.
        for (var row : store.list(RemarkableWork.TYPE)) {
            if (plan.account().equals(row.path("account").textValue()) && plan.collection().equals(row.path("collection").textValue())
                    && metadata.id().toString().equals(row.path("document").textValue())) return null;
        }
        return directory;
    }

    private boolean adopt(RemarkableInventory plan, Item parent, Metadata metadata, Prepared prepared) {
        var directory = allowed(plan, parent, metadata);
        if (directory == null) return false;
        boolean folder = prepared == null;
        if (folder != "CollectionType".equals(metadata.type())) throw ApiFailure.conflict();
        var index = new VaultIndex(store);
        var vault = new VaultCollection(store, limits);
        var path = RemarkableNames.destination(index, vault, path(directory), metadata.name(), folder, metadata.id(), null);
        var entry = folder ? vault.mkdir(path) : vault.createMarkdown(path, prepared.note.entry(), prepared.source);
        var local = id(entry);
        var row = new RemarkableState(store, RemarkableWork.TYPE, RemarkableWork.key(plan.account(), plan.collection(), local));
        var state = row.read();
        if (state.path("version").asLong() != 0) throw ApiFailure.conflict();
        var remote = Place.of(metadata);
        var location = new Location(new Place(remote.parent(), folder ? path.name() : NoteTitles.filenameTitle(path.name())), remote);
        state.set("location", MAPPER.valueToTree(location));
        state.put("account", plan.account()).put("collection", plan.collection()).put("local", local.toString())
                .put("document", metadata.id().toString()).put("acceptedTag", etag(entry))
                .put("revision", metadata.revision()).put("acceptedAt", store.now().toString());
        if (!folder) {
            if (!prepared.copy.matches(prepared.note, metadata.revision(), null) || !prepared.copy.matchesSource(entry))
                throw ApiFailure.conflict();
            var reference = UUID.randomUUID();
            prepared.copy.put(store, limits, reference, prepared.note);
            state.put("base", reference.toString()).put("presentationVersion", RemarkableMarkup.PRESENTATION_VERSION);
        }
        row.save(state);
        return true;
    }
}
