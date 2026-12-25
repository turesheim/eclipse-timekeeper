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
import java.util.Set;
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

    /** A former selection can prove a path out. It never authorizes a destination. */
    static final class Scope {
        private final Map<UUID, Known> inactive = new HashMap<>();
        private final Set<UUID> retained = new HashSet<>();

        Scope(RemarkableInventory plan) {
            var active = new HashSet<UUID>();
            plan.items().forEach(item -> active.add(item.local()));
            var byRemote = new HashMap<UUID, Known>();
            plan.known().forEach((local, item) -> {
                byRemote.put(item.remote(), item);
                if (!active.contains(local)) inactive.put(item.remote(), item);
            });
            // Moving an ancestor also moves excluded peers and tombstones. Until readback either
            // the accepted or the proposed location of an unconfirmed write may be in use.
            var pending = new ArrayDeque<>(inactive.keySet());
            while (!pending.isEmpty()) {
                var item = byRemote.get(pending.removeFirst());
                if (item == null) continue;
                protect(item.location(), pending);
                protect(item.sentLocation(), pending);
            }
        }

        private void protect(Location location, ArrayDeque<UUID> pending) {
            if (location == null) return;
            var parent = location.remote().parent();
            if (parent != null && retained.add(parent)) pending.addLast(parent);
        }

        boolean hasExcludedChildren(UUID folder) { return retained.contains(folder); }

        Set<UUID> sourcePath(UUID parent, Collection<UUID> destinations, RemarkableLibrary library) {
            var allowed = new HashSet<>(destinations);
            while (!destinations.contains(parent)) {
                var known = inactive.get(parent);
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

    // Only splice the values of the named top-level strings. Re-encoding the entire metadata object
    // would normalize unknown numbers, escape sequences and even fields inside nested extensions.
    static byte[] replace(byte[] metadata, Map<String, String> replacements) {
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
                if (token != JsonToken.VALUE_STRING) throw new Failure(Problem.UNSUPPORTED);
                int start = Math.toIntExact(parser.currentTokenLocation().getByteOffset());
                parser.finishToken();
                if (parser.getText().equals(replacements.get(field))) continue;
                int end = Math.toIntExact(parser.currentLocation().getByteOffset());
                if (start < cursor || end <= start || end > metadata.length || metadata[start] != '"'
                        || metadata[end - 1] != '"') throw new Failure(Problem.UNSUPPORTED);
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
                if (!replacement.getValue().equals(check.path(replacement.getKey()).textValue()))
                    throw new Failure(Problem.UNSUPPORTED);
            return result;
        } catch (IOException | ArithmeticException invalid) {
            throw new Failure(Problem.UNSUPPORTED);
        }
    }
}
