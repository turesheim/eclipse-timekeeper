package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;

import java.io.IOException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import net.resheim.timekeeper.server.RemarkableSource.Identity;

/** Owner-scoped snapshots for Notes. No cloud access, publication or mutation of the canonical Markdown. */
final class RemarkableDiagrams {
    private final ServerStore store;
    private final VaultLimits limits;
    private final Optional<String> key;

    RemarkableDiagrams(ServerStore store, VaultLimits limits, Optional<String> key) {
        this.store = store;
        this.limits = limits;
        this.key = key;
    }

    private record Current(ObjectNode entry, JsonNode mapping, String validator, boolean recovery, boolean review) {
        @Override public String toString() { return "Current[]"; }
    }

    private Current current(UUID id, String match) {
        var vault = new VaultCollection(store, limits);
        var entry = vault.get(id);
        if (entry.path("deleted").asBoolean() || VaultSettings.configurationPath(VaultCollection.path(entry))
                || !Set.of("MARKDOWN", "DAY", "WEEK", "EVENT").contains(entry.path("kind").asText()))
            throw ApiFailure.notFound();
        RemarkableState.match(vault.tag(entry), match);
        if (entry.path("byteLength").asLong() > RemarkableTextEdit.MAX_SOURCE_BYTES)
            throw new ApiFailure(413, "VAULT_FILE_TOO_LARGE");

        var auth = new RemarkableConnections(store, key);
        var status = auth.status();
        var validator = object().put("entry", etag(entry)).put("connection", status.etag())
                .put("owner", store.owner()).put("restore", store.restoreGeneration());
        if (status.body().path("available").asBoolean() && status.body().path("paired").asBoolean()
                && !status.body().path("reconnect").asBoolean()) {
            var binding = auth.binding();
            var scope = new RemarkableSelection(store, limits, binding);
            validator.put("scope", scope.fence());
            if (scope.selected(entry)) {
                var work = store.find(RemarkableWork.TYPE, RemarkableWork.key(binding.account(), scope.collection(), id))
                        .orElse(null);
                if (work != null && work.hasNonNull("base")) {
                    if (!binding.account().equals(work.path("account").textValue())
                            || !scope.collection().equals(work.path("collection").textValue())
                            || !id.toString().equals(work.path("local").textValue())) throw ApiFailure.conflict();
                    boolean review = scope.active(entry) && work.hasNonNull("variant") && work.hasNonNull("location")
                            && work.hasNonNull("problemRevision") && !work.hasNonNull("receipt");
                    return new Current(entry, work, etag(validator.put("live", etag(work))), false, review);
                }
            }
        }
        var saved = RemarkableArchive.view(store, id);
        if (saved != null) validator.put("recovery", etag(saved));
        return new Current(entry, saved, etag(validator), saved != null, false);
    }

    Snapshot snapshot(UUID id, String match) {
        var current = current(id, match);
        var mapping = current.mapping;
        var local = new VaultCollection(store, limits).read(current.entry);
        var note = new Identity(store.owner(), id, mapping == null ? id : uuid(mapping.get("document")));
        var live = mapping != null && !current.recovery;
        return new Snapshot(note, match, current.validator, current.review, local,
                live ? RemarkableCopy.load(store, uuid(mapping.get("base")), note) : null,
                live && mapping.hasNonNull("variant") ? RemarkableCopy.load(store, uuid(mapping.get("variant")), note) : null,
                current.recovery ? RemarkableArchive.recover(store, mapping) : null);
    }

    void check(Snapshot snapshot) {
        var current = current(snapshot.note.entry(), snapshot.match);
        if (!current.validator.equals(snapshot.validator)) throw new ApiFailure(412, "STALE_VERSION");
    }

    /** Open the immutable, bounded copies and paint only after leaving the owner transaction. */
    record Snapshot(Identity note, String match, String validator, boolean review, byte[] local,
            RemarkableCopy base, RemarkableCopy variant, RemarkableArchive.Recovered restored) {
        @Override public String toString() { return "DiagramSnapshot[]"; }

        ApiReplies render() {
            try {
                var accepted = restored != null ? restored.open(note) : base == null ? null : base.open();
                var incoming = restored != null ? restored.incoming(note) : variant == null ? null : variant.openVariant().notebook();
                var view = RemarkableDiagramView.render(note, local, accepted, incoming);
                return ApiReplies.resource(200, view.put("review", review).put("restored", restored != null), null);
            } catch (IOException | RemarkableSource.Conflict | IllegalArgumentException | IndexOutOfBoundsException invalid) {
                throw ApiFailure.conflict();
            }
        }
    }
}
