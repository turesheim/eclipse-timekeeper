package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableCloud.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import com.fasterxml.jackson.core.JsonToken;

import net.resheim.timekeeper.server.RemarkableInventory.Known;
import net.resheim.timekeeper.server.RemarkableInventory.Location;

/** Both ancestor chains must stay within the caller's explicitly mapped destination tree. */
record RemarkableMove(UUID root, Set<UUID> folders, UUID parent, String title, long modified) {
    RemarkableMove {
        folders = Set.copyOf(folders);
        if (root == null || parent == null || !folders.contains(root) || !folders.contains(parent)
                || title == null || title.isBlank() || title.length() > 255 || modified < 0
                || !UTF_8.newEncoder().canEncode(title) || title.chars().anyMatch(Character::isISOControl))
            throw new Failure(Problem.UNSAFE);
    }

    @Override public String toString() { return "RemarkableMove[]"; }

    static final class ExcludedChild extends RuntimeException {}

    /** The first unfinished branch, valid only for the exact set of inputs checked so far. */
    record Cursor(UUID next, String tag) {
        @Override public String toString() { return "Cursor[]"; }
    }

    /** A former selection can prove a path out. It never authorizes a destination. */
    static final class Scope {
        private static final int MAX_HEADERS = 100;
        private final Map<UUID, Known> mapped = new HashMap<>();
        private final Set<UUID> active = new HashSet<>();
        private final NavigableSet<UUID> inactive = new TreeSet<>();
        private final String fence;
        private String snapshot;
        private record Parent(String revision, UUID id) {
            @Override public String toString() { return "Parent[]"; }
        }
        private final Map<UUID, Parent> observed = new HashMap<>();
        private RemarkableLibrary indexed;
        private String indexTag;
        private int headers;

        Scope(RemarkableInventory plan) {
            fence = plan.fence();
            snapshot = plan.snapshot();
            plan.items().forEach(item -> active.add(item.local()));
            plan.known().forEach((local, item) -> {
                mapped.put(item.remote(), item);
                if (!active.contains(local)) inactive.add(item.remote());
            });
        }

        /** A local move or deletion can end inherited selection without changing the folder or its rules. */
        boolean stillSelected(RemarkableSelection scope) {
            if (snapshot.equals(scope.snapshot())) return true;
            var missing = new HashSet<>(active);
            scope.plan().forEach(item -> missing.remove(item.local()));
            if (!missing.isEmpty()) return false;
            snapshot = scope.snapshot();
            return true;
        }

        /** Include pending and missing paths as well as peer revisions. Lease renewals do not change ancestry. */
        private String indexTag(RemarkableLibrary library) {
            if (indexed == library) return indexTag;
            var inputs = JsonValues.object().put("scope", fence);
            inputs.set("root", JsonValues.MAPPER.valueToTree(library.root()));
            inputs.set("entries", JsonValues.MAPPER.valueToTree(library.entries()));
            var links = inputs.putObject("links");
            mapped.forEach((id, item) -> {
                var link = links.putObject(id.toString()).put("excluded", inactive.contains(id))
                        .put("revision", item.revision()).put("pending", item.pending());
                if (item.location() != null) link.put("parent", String.valueOf(item.location().remote().parent()));
                if (item.sentLocation() != null) link.put("sent", String.valueOf(item.sentLocation().remote().parent()));
            });
            indexTag = JsonValues.etag(inputs);
            indexed = library;
            return indexTag;
        }

        private Cursor cursor(UUID folder, UUID next, RemarkableLibrary library) {
            return new Cursor(next, JsonValues.etag(JsonValues.object().put("index", indexTag(library))
                    .put("folder", folder.toString()).put("next", next.toString())));
        }

        /** The flat index can change a parent without changing any of its children. */
        Optional<Cursor> checkFolderMove(UUID folder, RemarkableLibrary library, Runnable checkLease) {
            var saved = mapped.get(folder).moveCursor();
            var remaining = inactive;
            if (saved != null && inactive.contains(saved.next()) && saved.equals(cursor(folder, saved.next(), library)))
                remaining = inactive.tailSet(saved.next(), true);
            var seen = new HashSet<UUID>();
            for (var child : remaining) {
                int before = headers;
                if (!checkBranch(folder, child, seen, library, checkLease)) {
                    // Never skip a partly checked chain. A single path beyond the full budget needs review.
                    if (before == 0) throw new ExcludedChild();
                    return Optional.of(cursor(folder, child, library));
                }
            }
            return Optional.empty();
        }

        private boolean checkBranch(UUID folder, UUID child, Set<UUID> seen, RemarkableLibrary library, Runnable checkLease) {
            var pending = new ArrayDeque<UUID>();
            pending.add(child);
            while (!pending.isEmpty()) {
                var id = pending.removeFirst();
                if (folder.equals(id)) throw new ExcludedChild();
                if (!seen.add(id)) continue;
                var known = mapped.get(id);
                var entry = library.entries().get(id.toString());
                // Never resolve an uncertain write or infer a deletion from this ancestry check.
                if (known != null && (known.pending() || entry == null)) {
                    follow(known.location(), pending);
                    follow(known.sentLocation(), pending);
                }
                if (entry == null) {
                    if (known == null) throw new ExcludedChild();
                    continue;
                }
                if (known != null && known.location() != null && entry.hash().equals(known.revision())) {
                    follow(known.location(), pending);
                    continue;
                }
                // A peer can move an excluded item or an ancestor underneath an unmapped folder.
                // Only inspect its header. The conditional root write guards this observation.
                var parent = observed.get(id);
                if (parent == null || !entry.hash().equals(parent.revision())) {
                    if (headers >= MAX_HEADERS) return false;
                    checkLease.run();
                    headers++;
                    parent = readParent(library, id);
                    observed.put(id, parent);
                }
                if (parent.id() != null) pending.add(parent.id());
            }
            return true;
        }

        private static Parent readParent(RemarkableLibrary library, UUID child) {
            try {
                var metadata = library.metadata(child);
                var parent = metadata.parent();
                return new Parent(metadata.revision(), parent.isEmpty() || "trash".equals(parent) ? null : id(parent));
            } catch (Failure failure) {
                // Hold the move for a fresh check. The selected folder itself can be fully supported.
                if (failure.problem == Problem.UNSUPPORTED || failure.problem == Problem.INCOMPLETE
                        || failure.problem == Problem.UNSAFE) throw new ExcludedChild();
                throw failure;
            }
        }

        private static void follow(Location location, ArrayDeque<UUID> pending) {
            if (location != null && location.remote().parent() != null) pending.add(location.remote().parent());
        }

        Set<UUID> sourcePath(UUID parent, Collection<UUID> destinations, RemarkableLibrary library) {
            var allowed = new HashSet<>(destinations);
            while (!destinations.contains(parent)) {
                var known = inactive.contains(parent) ? mapped.get(parent) : null;
                var entry = library.entries().get(parent.toString());
                if (known == null || known.pending() || known.problem() != null || known.location() == null
                        || entry == null || !entry.hash().equals(known.revision()) || !allowed.add(parent))
                    throw new RemarkableWork.MoveOutsideSelection();
                parent = known.location().remote().parent();
                if (parent == null) throw new RemarkableWork.MoveOutsideSelection();
            }
            return allowed;
        }
    }

    private static UUID id(String value) {
        try {
            var result = UUID.fromString(value);
            if (!result.toString().equals(value)) throw new Failure(Problem.UNSAFE);
            return result;
        } catch (IllegalArgumentException invalid) {
            throw new Failure(Problem.UNSAFE);
        }
    }

    private void checkPath(RemarkableLibrary library, UUID item, UUID ancestor) {
        var seen = new HashSet<UUID>();
        for (int depth = 0; depth < VaultPath.MAX_DEPTH; depth++) {
            if (!folders.contains(ancestor) || !seen.add(ancestor) || item.equals(ancestor))
                throw new Failure(Problem.UNSAFE);
            var folder = library.metadata(ancestor);
            if (!"CollectionType".equals(folder.type()) || folder.deleted()) throw new Failure(Problem.STALE);
            if (root.equals(ancestor)) {
                if (!folder.parent().isEmpty()) throw new Failure(Problem.STALE);
                return;
            }
            ancestor = id(folder.parent());
        }
        throw new Failure(Problem.UNSAFE);
    }

    byte[] apply(RemarkableLibrary library, UUID item, byte[] metadata) {
        var current = json(metadata);
        if (item.equals(root) || !current.path("type").isTextual()
                || !Set.of("CollectionType", "DocumentType").contains(current.path("type").asText())
                || current.has("deleted") && !current.path("deleted").isBoolean() || current.path("deleted").asBoolean()
                || !current.path("parent").isTextual() || !current.path("visibleName").isTextual()
                || !current.path("lastModified").isTextual()) throw new Failure(Problem.UNSAFE);
        UUID previous = id(current.path("parent").textValue());
        checkPath(library, item, previous);
        if (!previous.equals(parent)) checkPath(library, item, parent);
        if (previous.equals(parent) && title.equals(current.path("visibleName").textValue())) return metadata;
        return replace(metadata, Map.of("parent", parent.toString(), "visibleName", title,
                "lastModified", Long.toString(modified)));
    }

    /** Restore a notebook to the currently selected parent. A trashed folder is never a destination. */
    byte[] restore(RemarkableLibrary library, UUID item, byte[] metadata, boolean absent) {
        var current = json(metadata);
        if (item.equals(root) || !"DocumentType".equals(current.path("type").textValue())
                || !current.path("parent").isTextual() || !current.path("visibleName").isTextual()
                || current.has("deleted") && !current.path("deleted").isBoolean())
            throw new Failure(Problem.UNSAFE);
        boolean deleted = current.path("deleted").asBoolean();
        if (!absent && !deleted && !"trash".equals(current.path("parent").textValue()))
            throw new Failure(Problem.STALE);
        checkPath(library, item, parent);
        var fields = new HashMap<String, Object>();
        fields.put("parent", parent.toString());
        fields.put("visibleName", title);
        if (deleted) fields.put("deleted", false);
        if (current.has("lastModified")) fields.put("lastModified", Long.toString(modified));
        return replace(metadata, fields);
    }

    // Only splice the values of named top-level fields. Re-encoding the entire metadata object
    // would normalize unknown numbers, escape sequences and even fields inside nested extensions.
    static byte[] replace(byte[] metadata, Map<String, ?> replacements) {
        var pending = new HashSet<>(replacements.keySet());
        var out = new ByteArrayOutputStream();
        int cursor = 0;
        try (var parser = JsonValues.MAPPER.getFactory().createParser(metadata)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw new Failure(Problem.UNSUPPORTED);
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String field = parser.currentName();
                var token = parser.nextToken();
                if (!pending.remove(field)) {
                    parser.skipChildren();
                    continue;
                }
                boolean undelete = "deleted".equals(field) && token == JsonToken.VALUE_TRUE
                        && Boolean.FALSE.equals(replacements.get(field));
                if (!undelete && (token != JsonToken.VALUE_STRING || !(replacements.get(field) instanceof String)))
                    throw new Failure(Problem.UNSUPPORTED);
                int start = Math.toIntExact(parser.currentTokenLocation().getByteOffset());
                parser.finishToken();
                if (parser.getText().equals(replacements.get(field))) continue;
                int end = Math.toIntExact(parser.currentLocation().getByteOffset());
                if (start < cursor || end <= start || end > metadata.length
                        || !undelete && (metadata[start] != '"' || metadata[end - 1] != '"'))
                    throw new Failure(Problem.UNSUPPORTED);
                out.write(metadata, cursor, start - cursor);
                out.writeBytes(JsonValues.MAPPER.writeValueAsString(replacements.get(field)).getBytes(UTF_8));
                cursor = end;
            }
            if (!pending.isEmpty() || parser.currentToken() != JsonToken.END_OBJECT || parser.nextToken() != null)
                throw new Failure(Problem.UNSUPPORTED);
            out.write(metadata, cursor, metadata.length - cursor);
            byte[] result = out.toByteArray();
            if (result.length > 2 * 1024 * 1024) throw new Failure(Problem.UNSUPPORTED);
            var check = json(result);
            for (var replacement : replacements.entrySet())
                if (!check.path(replacement.getKey()).equals(JsonValues.MAPPER.valueToTree(replacement.getValue())))
                    throw new Failure(Problem.UNSUPPORTED);
            return result;
        } catch (IOException | ArithmeticException invalid) {
            throw new Failure(Problem.UNSUPPORTED);
        }
    }
}
