package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Base64;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import net.resheim.timekeeper.server.RemarkableSource.Baseline;
import net.resheim.timekeeper.server.RemarkableSource.Identity;

/** An immutable, private recovery copy independent of the ordinary note revision window. */
final class RemarkableCopy {
    static final String TYPE = "RM_COPY";
    private final ObjectNode payload;
    private final Identity identity;
    private final long bytes;
    private final RemarkablePublication.Fingerprint prepared;

    private RemarkableCopy(Identity identity, ObjectNode payload, RemarkablePublication.Fingerprint prepared) {
        this.identity = identity;
        this.payload = payload;
        this.prepared = prepared;
        bytes = payload.path("retainedBytes").asLong(-1);
    }

    static RemarkableCopy prepare(Identity identity, byte[] source, RemarkableNotebook notebook) throws IOException {
        if (source.length > RemarkableTextEdit.MAX_SOURCE_BYTES) throw new IOException("Source too large");
        var baseline = RemarkableText.read(notebook).bind(identity, source);
        var record = payload(identity, source, notebook, MAPPER.writeValueAsBytes(baseline));
        return new RemarkableCopy(identity, record, RemarkablePublication.fingerprint(notebook));
    }

    /** An unresolved comparison has two different inputs. It cannot serve as a common copy. */
    static RemarkableCopy variant(Identity identity, byte[] local, RemarkableNotebook remote) throws IOException {
        var record = payload(identity, local, remote, new byte[0]).put("variant", true);
        return new RemarkableCopy(identity, record, null);
    }

    private static ObjectNode payload(Identity identity, byte[] source, RemarkableNotebook notebook,
            byte[] map) throws IOException {
        if (!notebook.document().equals(identity.notebook()) || source.length > RemarkableTextEdit.MAX_SOURCE_BYTES)
            throw new IOException("Invalid copy input");
        var input = notebook.original();
        byte[] archive = new byte[input.remaining()];
        input.get(archive);
        if (map.length > 32 * 1024 * 1024) throw new IOException("Source map too large");
        return object().put("codec", 1).put("local", identity.entry().toString())
                .put("sourceHash", JournalMarkdown.hash(source))
                .put("document", identity.notebook().toString()).put("source", encode(source))
                .put("archive", encode(archive)).put("archiveHash", JournalMarkdown.hash(archive))
                .put("mapping", encode(map)).put("retainedBytes", (long) archive.length + map.length + source.length);
    }

    boolean matches(Identity note, String revision, String manifest) {
        return identity.equals(note) && prepared != null && prepared.revision().equals(revision)
                && (manifest == null || prepared.manifest().equals(manifest));
    }

    boolean matchesSource(JsonNode entry) {
        return prepared != null && payload.path("sourceHash").asText().equals(entry.path("sha256").textValue());
    }

    private static String encode(byte[] bytes) { return Base64.getEncoder().encodeToString(bytes); }

    static RemarkableCopy load(ServerStore store, UUID id, Identity expected) {
        var value = (ObjectNode) store.find(TYPE, id).orElseThrow(ApiFailure::conflict);
        if (!store.owner().equals(expected.owner()) || !expected.entry().toString().equals(value.path("local").textValue())
                || !expected.notebook().toString().equals(value.path("document").textValue()))
            throw ApiFailure.conflict();
        return new RemarkableCopy(expected, value, null);
    }

    record Contents(byte[] source, RemarkableNotebook notebook, Baseline baseline) {
        @Override public String toString() { return "Contents[]"; }
    }

    /** Decode, validate and rebind outside the owner lock. Never trust a recovered map without its input bytes. */
    Contents open() throws IOException {
        return read(false);
    }

    Contents openVariant() throws IOException { return read(true); }

    private Contents read(boolean variant) throws IOException {
        if (payload.path("codec").asInt() != 1 || payload.path("variant").asBoolean() != variant)
            throw new IOException("Unsupported reMarkable recovery format");
        try {
            byte[] source = decode(payload, "source", RemarkableTextEdit.MAX_SOURCE_BYTES);
            byte[] archive = decode(payload, "archive", 64 * 1024 * 1024);
            byte[] map = decode(payload, "mapping", 32 * 1024 * 1024);
            if (bytes != (long) source.length + archive.length + map.length
                    || !JournalMarkdown.hash(source).equals(payload.path("sourceHash").textValue())
                    || !JournalMarkdown.hash(archive).equals(payload.path("archiveHash").textValue()))
                throw new IOException();
            var file = Files.createTempFile("dagsverk-copy-", ".rmdoc");
            try {
                Files.write(file, archive);
                var notebook = RemarkableNotebook.read(file);
                if (!notebook.document().equals(identity.notebook())) throw new IOException();
                if (variant && map.length == 0) return new Contents(source, notebook, null);
                if (variant) throw new IOException();
                var mapping = MAPPER.readValue(map, Baseline.class);
                if (!RemarkableText.read(notebook).bind(identity, source).equals(mapping)) throw new IOException();
                return new Contents(source, notebook, mapping);
            } finally {
                Files.deleteIfExists(file);
            }
        } catch (IOException | IllegalArgumentException | RemarkableSource.Conflict invalid) {
            throw new IOException("Invalid reMarkable recovery copy");
        }
    }

    private static byte[] decode(JsonNode record, String name, int maximum) throws IOException {
        String value = record.path(name).textValue();
        if (value == null || value.length() > 4 * ((maximum + 2) / 3)) throw new IOException();
        byte[] data = Base64.getDecoder().decode(value);
        if (data.length > maximum) throw new IOException();
        return data;
    }

    void put(ServerStore store, VaultLimits limits, UUID id, Identity expected) {
        if (!store.owner().equals(identity.owner()) || !identity.equals(expected)
                || bytes < 0 || store.resourceVersion(TYPE, id) != 0) throw ApiFailure.conflict();
        if (bytes > limits.fileBytes()) throw new ApiFailure(413, "VAULT_FILE_TOO_LARGE");
        new VaultState(store, limits).nativeStorage(bytes);
        var row = new RemarkableState(store, TYPE, id);
        var value = row.read();
        value.setAll(payload);
        row.save(value);
    }

    static void release(ServerStore store, VaultLimits limits, UUID id, Identity expected) {
        var previous = load(store, id, expected);
        if (previous.bytes < 0 || store.update("DELETE FROM tk_resource WHERE owner_id=? AND entity_type=? AND id=?",
                store.owner(), TYPE, id) != 1) throw ApiFailure.conflict();
        new VaultState(store, limits).nativeStorage(-previous.bytes);
    }
}
