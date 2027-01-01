package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import net.resheim.timekeeper.server.RemarkableIllustrations.Figure;
import net.resheim.timekeeper.server.RemarkableSource.Baseline;
import net.resheim.timekeeper.server.RemarkableSource.Identity;
import net.resheim.timekeeper.server.RemarkableSource.Span;

/** An immutable, private recovery copy independent of the ordinary note revision window. */
final class RemarkableCopy {
    static final String TYPE = "RM_COPY";
    private final ObjectNode payload;
    private final Identity identity;
    private final long bytes;
    private final RemarkablePublication.Fingerprint prepared;
    private final RemarkablePanels panels;
    private final List<RemarkableImages.Dependency> images;

    private RemarkableCopy(Identity identity, ObjectNode payload, RemarkablePublication.Fingerprint prepared) {
        this(identity, payload, prepared, RemarkablePanels.EMPTY, List.of());
    }

    private RemarkableCopy(Identity identity, ObjectNode payload, RemarkablePublication.Fingerprint prepared,
            RemarkablePanels panels, List<RemarkableImages.Dependency> images) {
        this.identity = identity;
        this.payload = payload;
        this.prepared = prepared;
        this.panels = panels;
        this.images = images;
        bytes = payload.path("retainedBytes").asLong(-1);
    }

    static RemarkableCopy prepare(Identity identity, byte[] source, RemarkableNotebook notebook) throws IOException {
        return prepare(identity, source, notebook, RemarkablePanels.EMPTY);
    }

    static RemarkableCopy prepare(Identity identity, byte[] source, RemarkableNotebook notebook,
            RemarkablePanels panels) throws IOException {
        return prepare(identity, source, notebook, panels, List.of());
    }

    static RemarkableCopy prepare(Identity identity, byte[] source, RemarkableNotebook notebook,
            RemarkablePanels panels, List<Figure> figures) throws IOException {
        if (source.length > RemarkableTextEdit.MAX_SOURCE_BYTES) throw new IOException("Source too large");
        var mapping = mapping(identity, source, notebook, panels.links(), figures);
        var record = payload(identity, source, notebook, MAPPER.writeValueAsBytes(mapping));
        var images = figures.isEmpty() ? List.<RemarkableImages.Dependency>of() :
                RemarkableImages.dependencies(identity, RemarkablePanels.text(source, panels.links(), false), figures);
        return new RemarkableCopy(identity, record, RemarkablePublication.fingerprint(notebook), panels, images);
    }

    List<RemarkableImages.Dependency> images() { return images; }

    private static int version(List<RemarkablePanels.Link> previews, List<Figure> figures) {
        return !figures.isEmpty() ? 3 : previews.isEmpty() ? 1 : 2;
    }

    record Mapping(int version, Identity identity, String digest, List<Span> spans, List<RemarkablePanels.Link> previews,
            List<Figure> figures) {
        Mapping {
            spans = List.copyOf(spans);
            previews = previews == null ? List.of() : List.copyOf(previews);
            figures = figures == null ? List.of() : List.copyOf(figures);
            if (previews.size() > 32 || figures.size() > 8 || version != RemarkableCopy.version(previews, figures))
                throw new IllegalArgumentException();
        }
    }

    private static Mapping mapping(Identity identity, byte[] source, RemarkableNotebook notebook,
            List<RemarkablePanels.Link> previews, List<Figure> figures) throws IOException {
        var text = RemarkableText.read(notebook);
        boolean inkOnly = !previews.isEmpty() && !text.hasText();
        byte[] body = RemarkablePanels.text(source, previews, inkOnly);
        var baseline = inkOnly ? null : text.bind(identity, body);
        if (!figures.isEmpty()) {
            if (inkOnly) throw new IOException("Generated page lost its source");
            RemarkableIllustrations.verify(notebook, baseline, body, figures);
        }
        return new Mapping(version(previews, figures), identity, JournalMarkdown.hash(source),
                inkOnly ? List.of() : baseline.paragraphs(), previews, figures);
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
        return identity.equals(note) && prepared != null && prepared.matches(revision, manifest);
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

    record Contents(byte[] source, RemarkableNotebook notebook, Baseline baseline, List<RemarkablePanels.Link> previews,
            List<Figure> figures) {
        boolean inkOnly() { return !previews.isEmpty() && baseline == null; }
        byte[] typed(byte[] bytes) throws IOException { return RemarkablePanels.text(bytes, previews, inkOnly()); }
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
            if (variant && map.length != 0) throw new IOException();
            if (variant) return verified(identity, source, archive, null);
            var saved = MAPPER.readValue(map, Mapping.class);
            if (saved == null) throw new IOException();
            return verified(identity, source, archive, saved);
        } catch (IOException | IllegalArgumentException | RemarkableSource.Conflict invalid) {
            throw new IOException("Invalid reMarkable recovery copy");
        }
    }

    /** The portable map omits the owner. Rebind only after checking both identities, bytes and scene. */
    static Contents restored(Identity identity, byte[] source, byte[] archive, byte[] spans) throws IOException {
        if (!(MAPPER.readTree(spans) instanceof ObjectNode saved)
                || !identity.entry().toString().equals(saved.path("local").textValue())
                || !identity.notebook().toString().equals(saved.path("document").textValue())
                || saved.has("identity")) throw new IOException("Invalid restored source map");
        saved.remove(List.of("local", "document"));
        saved.set("identity", MAPPER.valueToTree(identity));
        return verified(identity, source, archive, MAPPER.treeToValue(saved, Mapping.class));
    }

    static RemarkableNotebook restoredVariant(Identity identity, byte[] archive) throws IOException {
        return verified(identity, new byte[0], archive, null).notebook();
    }

    private static Contents verified(Identity identity, byte[] source, byte[] archive, Mapping saved) throws IOException {
        var file = Files.createTempFile("dagsverk-copy-", ".rmdoc");
        try {
            Files.write(file, archive);
            var notebook = RemarkableNotebook.read(file);
            if (!notebook.document().equals(identity.notebook())) throw new IOException();
            if (saved == null) return new Contents(source, notebook, null, List.of(), List.of());
            if (!mapping(identity, source, notebook, saved.previews(), saved.figures()).equals(saved)) throw new IOException();
            var typed = RemarkablePanels.text(source, saved.previews(), saved.spans().isEmpty());
            var baseline = saved.spans().isEmpty() ? null :
                    RemarkableSource.bind(identity, typed, saved.spans().stream().map(Span::anchor).toList());
            return new Contents(source, notebook, baseline, saved.previews(), saved.figures());
        } finally {
            Files.deleteIfExists(file);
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
        panels.retain(store);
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
