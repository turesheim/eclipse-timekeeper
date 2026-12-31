package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableCloud.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** A complete immutable root index pinned to one connection. Fetch item bodies only on explicit selection. */
final class RemarkableLibrary {
    private static final int MIB = 1024 * 1024;
    private final RemarkableCloud cloud;
    private final Root root;
    private final Map<String, Entry> entries;
    private final boolean matchingRoot;

    record Entry(String hash, int kind, String name, int children, long size) {
        @Override public String toString() { return "Entry[]"; }
    }

    record Metadata(UUID id, String revision, String type, String name, String parent, boolean deleted) {
        @Override public String toString() { return "Metadata[]"; }
    }

    private RemarkableLibrary(RemarkableCloud cloud, Root root, byte[] input) {
        this.cloud = cloud;
        this.root = root;
        this.entries = index(input, root.hash(), ".", 20_000);
        this.matchingRoot = root.schema() == input[0] - '0';
    }

    static RemarkableLibrary open(RemarkableCloud cloud) {
        var root = cloud.root();
        var input = cloud.blob("root.docSchema", root.hash(), 4 * MIB);
        var library = new RemarkableLibrary(cloud, root, input);
        library.checkCurrent();
        return library;
    }

    Root root() { return root; }
    String account() { return cloud.account(); }
    Map<String, Entry> entries() { return entries; }

    /** Includes folders, notebooks, tombstones and other item IDs. Never infer deletion from absence. */
    List<UUID> ids() {
        var ids = new ArrayList<UUID>();
        for (String name : entries.keySet()) {
            try {
                if (name.length() == 36) {
                    var id = UUID.fromString(name);
                    if (id.toString().equals(name)) ids.add(id);
                }
            } catch (IllegalArgumentException ignored) { /* Opaque root entry. */ }
        }
        return List.copyOf(ids);
    }

    void checkCurrent() {
        if (!root.equals(cloud.root())) throw new Failure(Problem.STALE);
    }

    /** An absent document requires two complete, identical observations, never a failed member read. */
    void confirmAbsent(UUID id, String priorRevision) {
        publisher();
        for (var item : entries.values()) {
            if (item.name().equalsIgnoreCase(id.toString()) || item.hash().equals(priorRevision))
                throw new Failure(Problem.UNSAFE);
        }
        var fresh = open(cloud);
        fresh.publisher();
        if (!root.equals(fresh.root) || !entries.equals(fresh.entries)) throw new Failure(Problem.STALE);
    }

    private Entry revision(UUID id) {
        var entry = entries.get(id.toString());
        if (entry == null) throw new Failure(Problem.INCOMPLETE);
        return entry;
    }

    private Map<String, Entry> files(UUID id) {
        return files(id, false);
    }

    RemarkableCloud publisher() {
        cloud.requirePublication();
        requireMatchingSchema();
        return cloud;
    }

    void requireMatchingSchema() {
        if (!matchingRoot) throw new Failure(Problem.UNSUPPORTED);
    }

    Map<String, Entry> files(UUID id, boolean requireMatching) {
        var entry = revision(id);
        var data = cloud.blob(id + ".docSchema", entry.hash, 2 * MIB);
        var files = index(data, entry.hash, id.toString(), 4096);
        if (requireMatching && root.schema() != data[0] - '0') throw new Failure(Problem.UNSUPPORTED);
        if (entry.children != files.size()) throw new Failure(Problem.INCOMPLETE);
        long remaining = entry.size;
        for (var file : files.values()) {
            if (file.size > remaining) throw new Failure(Problem.INCOMPLETE);
            remaining -= file.size;
            String name = file.name;
            if (file.kind != 0 || file.children != 0 || !(name.startsWith(id + ".") || name.startsWith(id + "/")))
                throw new Failure(Problem.UNSUPPORTED);
            for (String part : name.split("/", -1))
                if (part.isBlank() || part.equals(".") || part.equals("..")) throw new Failure(Problem.UNSUPPORTED);
        }
        if (remaining != 0) throw new Failure(Problem.INCOMPLETE);
        return files;
    }

    byte[] read(Entry file, int limit) {
        if (file == null || file.size > limit) throw new Failure(Problem.INCOMPLETE);
        var bytes = cloud.blob(file.name, file.hash, (int) file.size);
        if (bytes.length != file.size || !file.hash.equals(JournalMarkdown.hash(bytes)))
            throw new Failure(Problem.INCOMPLETE);
        return bytes;
    }

    Metadata metadata(UUID id) {
        var metadata = json(read(files(id).get(id + ".metadata"), 2 * MIB));
        String type = metadata.path("type").textValue();
        String name = metadata.path("visibleName").textValue();
        String parent = metadata.path("parent").textValue();
        if (type == null || name == null || name.length() > 1024 || parent == null || parent.length() > 128
                || (metadata.has("deleted") && !metadata.get("deleted").isBoolean()))
            throw new Failure(Problem.UNSUPPORTED);
        return new Metadata(id, revision(id).hash, type, name, parent, metadata.path("deleted").asBoolean());
    }

    /** Assemble all verified cloud members in private staging. Nothing becomes a canonical note here. */
    RemarkableNotebook download(UUID id, String expected) {
        if (!revision(id).hash.equals(expected)) throw new Failure(Problem.STALE);
        var files = files(id);
        long remaining = 128 * MIB;
        for (var file : files.values()) {
            if (file.size > Math.min(remaining, 32 * MIB)) throw new Failure(Problem.INCOMPLETE);
            remaining -= file.size;
        }
        try {
            Path staged = Files.createTempFile("dagsverk-notebook-", ".rmdoc");
            try {
                try (var zip = new ZipOutputStream(Files.newOutputStream(staged))) {
                    for (var file : files.values()) {
                        var member = new ZipEntry(file.name);
                        member.setTimeLocal(java.time.LocalDateTime.of(2000, 1, 1, 0, 0));
                        zip.putNextEntry(member);
                        zip.write(read(file, 32 * MIB));
                        zip.closeEntry();
                        if (Files.size(staged) > 64 * MIB) throw new Failure(Problem.INCOMPLETE);
                    }
                }
                checkCurrent();
                var notebook = RemarkableNotebook.read(staged);
                if (!notebook.document().equals(id)) throw new Failure(Problem.UNSUPPORTED);
                return notebook;
            } finally {
                Files.deleteIfExists(staged);
            }
        } catch (IOException invalid) {
            throw new Failure(Problem.UNSUPPORTED);
        }
    }

    // Schema 4 addresses the index bytes. Schema 3 addresses the concatenated binary child digests
    // in filename order. Retain all entries, including ones with no notebook interpretation.
    static Map<String, Entry> index(byte[] bytes, String expected, String name, int limit) {
        try {
            var text = UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            var lines = text.lines().iterator();
            if (!lines.hasNext()) throw new Failure(Problem.INCOMPLETE);
            String schema = lines.next();
            boolean legacy = schema.equals("3");
            if (!legacy && !schema.equals("4")) throw new Failure(Problem.UNSUPPORTED);
            int count = -1;
            long size = -1;
            if (!legacy) {
                if (!lines.hasNext()) throw new Failure(Problem.INCOMPLETE);
                var header = lines.next().split(":", 5);
                if (header.length != 4 || !header[0].equals("0") || !header[1].equals(name))
                    throw new Failure(Problem.UNSUPPORTED);
                count = Math.toIntExact(number(header[2]));
                size = number(header[3]);
            }
            var entries = new LinkedHashMap<String, Entry>();
            long total = 0;
            while (lines.hasNext()) {
                String line = lines.next();
                if (line.length() > 640 || entries.size() >= limit) throw new Failure(Problem.INCOMPLETE);
                String[] parts = line.split(":", 6);
                if (parts.length != 5 || parts[2].isBlank() || parts[2].length() > 512 || parts[2].contains("\\")
                        || parts[2].chars().anyMatch(c -> c < 32 || c > 126)) throw new Failure(Problem.UNSUPPORTED);
                int kind = Math.toIntExact(number(parts[1]));
                if (kind != 0 && !(legacy && kind == 80_000_000)) throw new Failure(Problem.UNSUPPORTED);
                var entry = new Entry(digest(parts[0]), kind, parts[2], Math.toIntExact(number(parts[3])), number(parts[4]));
                if (entries.putIfAbsent(entry.name, entry) != null) throw new Failure(Problem.INCOMPLETE);
                total = Math.addExact(total, entry.size);
            }
            byte[] addressed = bytes;
            if (legacy) {
                var hashes = new ByteArrayOutputStream();
                for (var entry : new TreeMap<>(entries).values()) hashes.writeBytes(HexFormat.of().parseHex(entry.hash));
                addressed = hashes.toByteArray();
            } else if (entries.size() != count || total != size) throw new Failure(Problem.INCOMPLETE);
            if (!JournalMarkdown.hash(addressed).equals(expected)) throw new Failure(Problem.INCOMPLETE);
            return Collections.unmodifiableMap(entries);
        } catch (CharacterCodingException | ArithmeticException | IllegalArgumentException invalid) {
            throw new Failure(Problem.UNSUPPORTED);
        }
    }

    private static long number(String text) {
        if (!text.matches("[0-9]{1,19}")) throw new Failure(Problem.UNSUPPORTED);
        return Long.parseLong(text);
    }
}
