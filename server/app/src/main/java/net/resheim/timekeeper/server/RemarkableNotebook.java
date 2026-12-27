package net.resheim.timekeeper.server;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Immutable format-2 notebook. Retain the exact input ZIP independently of any proposed replacement. */
final class RemarkableNotebook {
    private static final int MIB = 1024 * 1024;
    private static final int MAX_PACKED = 64 * MIB;
    private static final int MAX_EXPANDED = 128 * MIB;
    private static final int MAX_MEMBERS = 4096;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    static {
        JSON.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
                .maxNestingDepth(48).maxStringLength(256 * 1024).maxNumberLength(64).build());
    }

    record Page(UUID id, int strokeRecords, List<RemarkableScene.Placement> placements) {
        Page { placements = List.copyOf(placements); }
    }

    private final byte[] original;
    private final Map<String, byte[]> members;
    private final UUID document;
    private final List<Page> pages;

    private RemarkableNotebook(byte[] original, Map<String, byte[]> members, UUID document, List<Page> pages) {
        this.original = original;
        this.members = Map.copyOf(members);
        this.document = document;
        this.pages = List.copyOf(pages);
    }

    UUID document() { return document; }
    List<Page> pages() { return pages; }
    Set<String> memberNames() { return members.keySet(); }
    ByteBuffer original() { return ByteBuffer.wrap(original).asReadOnlyBuffer(); }
    ByteBuffer member(String name) {
        byte[] data = members.get(name);
        if (data == null) throw new IllegalArgumentException("Unknown notebook member");
        return ByteBuffer.wrap(data).asReadOnlyBuffer();
    }

    /** Repackage one validated page in private staging. Preserve every other member, including unknown files. */
    RemarkableNotebook replacePage(UUID page, byte[] replacement) throws IOException {
        String target = document + "/" + page + ".rm";
        require(pages.stream().anyMatch(p -> p.id().equals(page)) && replacement.length <= 32 * MIB);
        return replace(target, replacement);
    }

    RemarkableNotebook replaceMetadata(byte[] replacement) throws IOException {
        String target = document + ".metadata";
        require(members.containsKey(target) && replacement.length <= 2 * MIB);
        return replace(target, replacement);
    }

    private RemarkableNotebook replace(String target, byte[] replacement) throws IOException {
        var candidate = new HashMap<>(members);
        candidate.put(target, replacement);
        var result = assemble(candidate);
        require(result.document.equals(document) && pages.equals(result.pages));
        return result;
    }

    /** Only for generated or previously validated members. Read the complete candidate back before use. */
    static RemarkableNotebook assemble(Map<String, byte[]> members) throws IOException {
        require(members.size() <= MAX_MEMBERS);
        int remaining = MAX_EXPANDED;
        Path staged = Files.createTempFile("dagsverk-native-", ".rmdoc");
        try {
            try (var out = new ZipOutputStream(Files.newOutputStream(staged))) {
                for (var member : new TreeMap<>(members).entrySet()) {
                    require(member.getValue().length <= Math.min(remaining, 32 * MIB));
                    remaining -= member.getValue().length;
                    var entry = new ZipEntry(member.getKey());
                    entry.setTimeLocal(java.time.LocalDateTime.of(2000, 1, 1, 0, 0));
                    out.putNextEntry(entry);
                    out.write(member.getValue());
                    out.closeEntry();
                    require(Files.size(staged) <= MAX_PACKED);
                }
            }
            var result = read(staged);
            require(members.keySet().equals(result.members.keySet()));
            for (var entry : members.entrySet())
                require(java.util.Arrays.equals(entry.getValue(), result.members.get(entry.getKey())));
            return result;
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    /** Caller supplies a private, completed download. No paths from the notebook reach the filesystem. */
    static RemarkableNotebook read(Path staged) throws IOException {
        try {
            byte[] bytes;
            try (var input = Files.newInputStream(staged)) {
                bytes = input.readNBytes(MAX_PACKED + 1);
            }
            require(bytes.length <= MAX_PACKED);
            Map<String, byte[]> members = readMembers(staged, bytes);
            var manifests = members.keySet().stream().filter(n -> n.endsWith(".content")).toList();
            require(manifests.size() == 1);
            String manifest = manifests.getFirst();
            UUID document = id(manifest.substring(0, manifest.length() - ".content".length()));
            for (String name : members.keySet())
                require(name.startsWith(document + "/") || name.startsWith(document + "."));

            JsonNode metadata = json(members.get(document + ".metadata"));
            JsonNode content = json(members.get(manifest));
            require("DocumentType".equals(metadata.path("type").textValue()));
            require("notebook".equals(content.path("fileType").textValue()));
            require(content.path("formatVersion").isInt() && content.path("formatVersion").intValue() == 2);
            JsonNode declared = content.path("cPages").path("pages");
            require(declared.isArray() && !declared.isEmpty() && declared.size() <= MAX_MEMBERS);
            require(content.path("pageCount").isInt() && content.path("pageCount").intValue() == declared.size());

            var scenes = new HashSet<String>();
            var pages = new ArrayList<Page>();
            String previous = "";
            for (var page : declared) {
                UUID key = id(page.path("id").textValue());
                String order = page.path("idx").path("value").textValue();
                // Only accept unambiguous, already ordered exports. Never infer order from ZIP entries.
                require(order != null && previous.compareTo(order) < 0 && !page.has("deleted"));
                previous = order;
                String base = document + "/" + key;
                String scene = base + ".rm";
                require(scenes.add(scene) && members.containsKey(scene));
                pages.add(RemarkableScene.read(key, members.get(scene), base + "/", members));
            }
            for (String name : members.keySet())
                require(!name.endsWith(".rm") || scenes.contains(name));
            return new RemarkableNotebook(bytes, members, document, pages);
        } catch (IOException | IllegalArgumentException | java.nio.BufferUnderflowException failure) {
            // ZIP and JSON exceptions may include private paths or notebook text.
            throw new IOException("Invalid or unsupported reMarkable notebook");
        }
    }

    private static Map<String, byte[]> readMembers(Path staged, byte[] bytes) throws IOException {
        var contents = new HashMap<String, byte[]>();
        int remaining = MAX_EXPANDED;
        // Check the central directory as well as the local headers. ZipInputStream alone accepts
        // archives truncated after the last file. It also verifies the actual expanded data CRC.
        try (var zip = new ZipFile(staged.toFile());
                var stream = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            require(zip.size() > 0 && zip.size() <= MAX_MEMBERS);
            for (var entry = stream.getNextEntry(); entry != null; entry = stream.getNextEntry()) {
                String name = entry.getName();
                require(contents.size() < zip.size() && !contents.containsKey(name));
                require(name.length() <= 512 && !name.contains("\\") && !name.contains(":")
                        && name.chars().noneMatch(Character::isISOControl));
                for (String part : name.split("/", -1))
                    require(!part.isBlank() && !part.equals(".") && !part.equals(".."));
                var central = zip.getEntry(name);
                int limit = name.endsWith(".content") || name.endsWith(".metadata") ? 2 * MIB : 32 * MIB;
                require(central != null && !central.isDirectory() && name.equals(central.getName()));
                long size = central.getSize();
                require(size >= 0 && size <= Math.min(limit, remaining));
                byte[] data = stream.readNBytes((int) size + 1);
                require(data.length == size && entry.getCrc() == central.getCrc()
                        && entry.getCompressedSize() == central.getCompressedSize()
                        && entry.getMethod() == central.getMethod());
                remaining -= data.length;
                contents.put(name, data);
            }
            require(contents.size() == zip.size());
        }
        return contents;
    }

    private static UUID id(String value) throws IOException {
        require(value != null && value.length() == 36);
        var result = UUID.fromString(value);
        require(result.toString().equals(value));
        return result;
    }

    private static JsonNode json(byte[] bytes) throws IOException {
        require(bytes != null);
        var node = JSON.readTree(bytes);
        require(node.isObject());
        return node;
    }

    static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("Invalid notebook structure");
    }
}
