package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableCloud.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import com.fasterxml.jackson.core.JsonToken;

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
