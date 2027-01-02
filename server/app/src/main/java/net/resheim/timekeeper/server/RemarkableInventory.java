package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import net.resheim.timekeeper.server.RemarkableSelection.Item;

/** One owner snapshot. Keep mappings for excluded entries so discovery can never import their peers twice. */
record RemarkableInventory(String owner, String account, String collection, String fence, String snapshot, List<Item> items,
        Map<UUID, Known> known, List<Item> deleted) {
    @Override public String toString() { return "RemarkableInventory[]"; }

    record Place(UUID parent, String title) {
        @Override public String toString() { return "Place[]"; }
        static Place of(RemarkableLibrary.Metadata metadata) {
            if (metadata.parent().isEmpty()) return new Place(null, metadata.name());
            try {
                UUID parent = UUID.fromString(metadata.parent());
                if (parent.toString().equals(metadata.parent())) return new Place(parent, metadata.name());
            } catch (IllegalArgumentException malformed) { /* Refuse ambiguous parents. */ }
            throw new RemarkableCloud.Failure(RemarkableCloud.Problem.UNSAFE);
        }
    }

    record Location(Place local, Place remote) {
        @Override public String toString() { return "Location[]"; }
        static Location same(Place value) { return new Location(value, value); }
    }

    record Known(UUID remote, long version, String revision, String acceptedTag, boolean pending, Location location, Location sentLocation,
            String problem, String problemTag, String problemRevision, boolean conflict, boolean imageChanged,
            RemarkableMove.Cursor moveCursor, UUID originalBase, boolean createdHere, int presentationVersion, String reviewedTag) {
        @Override public String toString() { return "Known[]"; }
        boolean needsPresentation() {
            return originalBase != null || createdHere && presentationVersion < RemarkableMarkup.PRESENTATION_VERSION;
        }

        boolean current(Item item, String remoteRevision, Place requested) {
            return !needsPresentation() && !pending && !imageChanged && problem == null && revision != null
                    && revision.equals(remoteRevision)
                    && item.tag().equals(acceptedTag) && location != null && requested.equals(location.local());
        }

        boolean held(Item item, String remoteRevision) {
            return !pending && (conflict || "UNSUPPORTED".equals(problem) && item.tag().equals(problemTag))
                    && java.util.Objects.equals(problemRevision, remoteRevision);
        }
    }

    boolean valid(RemarkableSelection scope) { return collection.equals(scope.collection()) && fence.equals(scope.fence()); }

    /** Keep all mappings for the move guards, but authorize only the note and its selected ancestor chain. */
    RemarkableInventory forNote(UUID entry) {
        var path = new java.util.ArrayDeque<Item>();
        UUID next = entry;
        for (var item : items.reversed()) {
            if (!item.local().equals(next)) continue;
            boolean leaf = path.isEmpty();
            if (leaf ? item.folder() : !item.folder())
                throw new RemarkableCloud.Failure(RemarkableCloud.Problem.STALE);
            path.addFirst(item);
            next = item.parent();
            if (next == null) break;
        }
        if (next != null || !VaultIndex.ROOT.equals(path.getFirst().local()))
            throw new RemarkableCloud.Failure(RemarkableCloud.Problem.STALE);
        return new RemarkableInventory(owner, account, collection, fence, snapshot, List.copyOf(path), known, List.of());
    }

    static RemarkableInventory read(ServerStore store, RemarkableConnections.Binding binding, RemarkableSelection scope) {
        var mappings = new HashMap<UUID, Known>();
        var reserved = new HashSet<UUID>();
        store.scan(RemarkableWork.TYPE, row -> {
            if (!binding.account().equals(row.path("account").textValue())
                    || !scope.collection().equals(row.path("collection").textValue())) return;
            var local = uuid(row.path("local"));
            var remote = uuid(row.path("document"));
            if (!store.owner().equals(row.path("ownerId").textValue()) || !reserved.add(remote)
                    || !RemarkableWork.key(binding.account(), scope.collection(), local).equals(uuid(row.get("id"))))
                throw ApiFailure.conflict();
            JsonNode placement = row.get("location");
            var location = placement == null ? null : MAPPER.convertValue(placement, Location.class);
            var sent = row.hasNonNull("sentLocation") ? MAPPER.convertValue(row.get("sentLocation"), Location.class) : null;
            boolean changed = !RemarkableImages.current(store, scope, local, RemarkableImages.tracked(row));
            mappings.put(local, new Known(remote, row.path("version").asLong(), row.path("revision").textValue(), row.path("acceptedTag").textValue(),
                    row.hasNonNull("receipt"), location, sent, row.path("problem").textValue(), row.path("problemTag").textValue(),
                    row.path("problemRevision").textValue(), row.hasNonNull("variant"), changed,
                    row.hasNonNull("moveCursor") ? MAPPER.convertValue(row.get("moveCursor"), RemarkableMove.Cursor.class) : null,
                    row.hasNonNull("base") && !row.has("presentationVersion") ? uuid(row.get("base")) : null,
                    row.path("createdHere").asBoolean(), row.path("presentationVersion").asInt(), row.path("reviewedTag").textValue()));
        });
        var items = scope.plan();
        var detached = new HashSet<>(mappings.keySet());
        items.forEach(item -> detached.remove(item.local()));
        detached.remove(VaultIndex.ROOT);
        var deleted = new ArrayList<Item>();
        if (!scope.paused() && scope.configured()) {
            for (var id : detached) {
                var entry = store.find(VaultIndex.ENTRY, id).orElse(null);
                if (entry != null && scope.retainedDeletion(entry))
                    deleted.add(new Item(id, uuid(entry.path("parentId")), VaultCollection.path(entry).name(),
                            etag(entry), VaultCollection.folder(entry)));
            }
        }
        deleted.sort(java.util.Comparator.comparing(Item::local));
        return new RemarkableInventory(store.owner(), binding.account(), scope.collection(), scope.fence(), scope.snapshot(), items,
                Map.copyOf(mappings), List.copyOf(deleted));
    }
}
