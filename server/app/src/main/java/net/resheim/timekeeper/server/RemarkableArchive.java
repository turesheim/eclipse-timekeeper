package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Portable recovery material. Imported files never become live identities, credentials or work. */
final class RemarkableArchive {
    static final String SAVED = "RM_RECOVERY";
    private static final String VIEW = "RM_RECOVERY_VIEW";
    private static final String ROOT = "vault/remarkable/";
    private static final int MAX_FILES = 250_000;
    private static final int MIB = 1024 * 1024;
    private static final Pattern PATH = Pattern.compile(ROOT
            + "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}/"
            + "(selection\\.json|mapping\\.json|source\\.md|notebook\\.rmdoc|spans\\.json)");
    private RemarkableArchive() {}

    static boolean owns(String name) { return name != null && PATH.matcher(name).matches(); }

    @FunctionalInterface interface File {
        void accept(String path, byte[] bytes) throws IOException;
    }

    private static int maximum(String path) {
        if (path.endsWith("/notebook.rmdoc")) return 64 * MIB;
        if (path.endsWith("/spans.json")) return 32 * MIB;
        if (path.endsWith("/source.md")) return RemarkableTextEdit.MAX_SOURCE_BYTES;
        return MIB;
    }

    private static byte[] decode(JsonNode copy, String field, String checksum) throws IOException {
        byte[] bytes = Base64.getDecoder().decode(copy.path(field).asText());
        if (!JournalMarkdown.hash(bytes).equals(copy.path(checksum).textValue()))
            throw new IOException("Invalid native recovery file");
        return bytes;
    }

    /** Keep the shape explicit. Even a future field on a live work record must stay private by default. */
    private static ObjectNode mapping(ObjectNode row) {
        String scope = ImportLedger.identifier("remarkable-scope", row.path("account").asText(),
                row.path("collection").asText()).toString();
        var record = object().put("format", 1).put("selection", scope);
        for (String field : List.of("local", "document", "revision", "base", "variant", "previousBase", "previousVariant",
                "previousTrash", "problem", "problemRevision", "acceptedAt", "resolution", "resolvedAt"))
            if (row.hasNonNull(field)) record.put(field, row.path(field).asText());
        for (String field : List.of("location", "sentLocation")) {
            if (row.hasNonNull(field)) record.set(field, MAPPER.valueToTree(
                    MAPPER.convertValue(row.path(field), RemarkableInventory.Location.class)));
        }
        if (row.hasNonNull("receipt")) {
            var receipt = MAPPER.convertValue(row.path("receipt"), RemarkablePublication.Receipt.class);
            record.putObject("unconfirmed").put("operation", receipt.target().operation().toString())
                    .put("itemHash", receipt.itemHash()).put("manifest", receipt.manifest()).put("rootHash", receipt.rootHash());
        }
        return record;
    }

    static void files(Connection connection, String owner, File output) throws SQLException, IOException {
        AccountArchive.records(connection, owner, RemarkableSelection.SCOPE, row -> {
            var rules = object().put("format", 1);
            RemarkableSelection.Rules.read(row).write(rules);
            output.accept(ROOT + uuid(row.get("id")) + "/selection.json", MAPPER.writeValueAsBytes(rules));
        });
        AccountArchive.records(connection, owner, RemarkableWork.TYPE, row ->
                output.accept(ROOT + uuid(row.get("id")) + "/mapping.json", MAPPER.writeValueAsBytes(mapping(row))));
        AccountArchive.records(connection, owner, RemarkableCopy.TYPE, row -> {
            String prefix = ROOT + uuid(row.get("id")) + "/";
            output.accept(prefix + "source.md", decode(row, "source", "sourceHash"));
            output.accept(prefix + "notebook.rmdoc", decode(row, "archive", "archiveHash"));
            byte[] map = Base64.getDecoder().decode(row.path("mapping").asText());
            if (map.length > 0) {
                var baseline = MAPPER.readValue(map, RemarkableCopy.Mapping.class);
                if (!baseline.identity().equals(new RemarkableSource.Identity(owner, uuid(row.get("local")),
                        uuid(row.get("document"))))) throw new IOException("Invalid native source map");
                var spans = object().put("version", baseline.version()).put("digest", baseline.digest())
                        .put("local", baseline.identity().entry().toString())
                        .put("document", baseline.identity().notebook().toString());
                spans.set("spans", MAPPER.valueToTree(baseline.spans()));
                if (!baseline.previews().isEmpty()) spans.set("previews", MAPPER.valueToTree(baseline.previews()));
                if (!baseline.figures().isEmpty()) spans.set("figures", MAPPER.valueToTree(baseline.figures()));
                output.accept(prefix + "spans.json", MAPPER.writeValueAsBytes(spans));
            }
        });
        AccountArchive.records(connection, owner, SAVED, row -> {
            String name = row.path("path").textValue();
            if (!owns(name)) throw new IOException("Invalid recovered path");
            output.accept(name, decode(row, "data", "sha256"));
        });
    }

    static void metadata(Connection connection, String owner, JsonGenerator json) throws SQLException, IOException {
        var paths = new HashSet<String>();
        files(connection, owner, (path, bytes) -> {
            if (paths.isEmpty()) json.writeArrayFieldStart("remarkable");
            if (!owns(path) || !paths.add(path) || bytes.length > maximum(path) || paths.size() > MAX_FILES)
                throw new IOException("Invalid native archive inventory");
            json.writeTree(object().put("path", path).put("bytes", bytes.length).put("sha256", JournalMarkdown.hash(bytes)));
        });
        if (!paths.isEmpty()) json.writeEndArray();
    }

    private static byte[] read(ZipFile zip, JsonNode descriptor) throws IOException {
        String path = descriptor.path("path").textValue();
        var length = descriptor.path("bytes");
        if (!descriptor.isObject() || descriptor.size() != 3 || !owns(path) || !length.isIntegralNumber()
                || !length.canConvertToInt() || length.asInt() < 0 || length.asInt() > maximum(path))
            throw ApiFailure.validation();
        var entry = zip.getEntry(path);
        int size = length.asInt();
        if (entry == null || entry.isDirectory() || entry.getSize() != size) throw ApiFailure.validation();
        try (var stream = zip.getInputStream(entry)) {
            var bytes = stream.readNBytes(size + 1);
            if (bytes.length != size || !JournalMarkdown.hash(bytes).equals(descriptor.path("sha256").textValue()))
                throw ApiFailure.validation();
            return bytes;
        }
    }

    static Set<String> verify(ZipFile zip, JsonNode inventory) throws IOException {
        if (!inventory.isArray() || inventory.isEmpty() || inventory.size() > MAX_FILES) throw ApiFailure.validation();
        var paths = new HashSet<String>();
        for (var file : inventory) {
            if (!paths.add(file.path("path").textValue())) throw ApiFailure.validation();
            read(zip, file);
        }
        for (String path : paths) {
            if (path.endsWith("selection.json") || path.endsWith("mapping.json")) continue;
            String prefix = path.substring(0, path.lastIndexOf('/') + 1);
            if (!paths.contains(prefix + "notebook.rmdoc") || !paths.contains(prefix + "source.md"))
                throw ApiFailure.validation();
        }
        return paths;
    }

    /** A small owner-local lookup only. Repeated exports of different bindings are ambiguous. */
    private static void index(ServerStore store, byte[] bytes) {
        UUID local, document, base, variant;
        try {
            var info = MAPPER.readTree(bytes);
            if (info == null || info.path("format").asInt() != 1 || !info.hasNonNull("base")) return;
            local = UUID.fromString(info.path("local").asText());
            document = UUID.fromString(info.path("document").asText());
            base = UUID.fromString(info.path("base").asText());
            variant = info.hasNonNull("variant") ? UUID.fromString(info.path("variant").asText()) : null;
        } catch (IOException | IllegalArgumentException invalid) {
            return; // Keep unknown formats as inert recovery files.
        }
        var row = new RemarkableState(store, VIEW, local);
        var value = row.read();
        if (value.path("version").asLong() != 0) {
            row.save(value.put("ambiguous", true));
            return;
        }
        if (variant != null) value.put("variant", variant.toString());
        row.save(value.put("document", document.toString()).put("base", base.toString()));
    }

    static JsonNode view(ServerStore store, UUID local) {
        return store.find(VIEW, local).filter(item -> !item.path("ambiguous").asBoolean()).orElse(null);
    }

    private static JsonNode file(ServerStore store, UUID id, String name) {
        String path = ROOT + id + "/" + name;
        return store.find(SAVED, ImportLedger.identifier("remarkable-recovery", path))
                .filter(row -> path.equals(row.path("path").textValue())
                        && row.path("byteLength").asLong(Long.MAX_VALUE) <= maximum(path))
                .orElseThrow(ApiFailure::conflict);
    }

    record Recovered(JsonNode source, JsonNode notebook, JsonNode spans, JsonNode variant) {
        @Override public String toString() { return "Recovered[]"; }
        RemarkableCopy.Contents open(RemarkableSource.Identity note) throws IOException {
            return RemarkableCopy.restored(note, decode(source, "data", "sha256"), decode(notebook, "data", "sha256"),
                    decode(spans, "data", "sha256"));
        }

        RemarkableNotebook incoming(RemarkableSource.Identity note) throws IOException {
            return variant == null ? null : RemarkableCopy.restoredVariant(note, decode(variant, "data", "sha256"));
        }
    }

    static Recovered recover(ServerStore store, JsonNode view) {
        var id = uuid(view.get("base"));
        return new Recovered(file(store, id, "source.md"), file(store, id, "notebook.rmdoc"),
                file(store, id, "spans.json"), view.hasNonNull("variant")
                        ? file(store, uuid(view.get("variant")), "notebook.rmdoc") : null);
    }

    static void restore(ZipFile zip, JsonNode inventory, ServerStore store) throws IOException {
        if (inventory.isMissingNode()) return;
        var limits = store.vaultLimits();
        var state = new VaultState(store, limits);
        for (var file : inventory) {
            String path = file.path("path").asText();
            var id = ImportLedger.identifier("remarkable-recovery", path);
            var row = new RemarkableState(store, SAVED, id);
            var item = row.read();
            if (item.path("version").asLong() != 0) throw ApiFailure.conflict();
            var bytes = read(zip, file);
            if (bytes.length > limits.fileBytes()) throw new ApiFailure(413, "VAULT_FILE_TOO_LARGE");
            if (path.endsWith("/mapping.json")) index(store, bytes);
            state.nativeStorage(bytes.length);
            row.save(item.put("path", path).put("byteLength", bytes.length).put("sha256", file.path("sha256").asText())
                    .put("data", Base64.getEncoder().encodeToString(bytes)));
        }
    }
}
