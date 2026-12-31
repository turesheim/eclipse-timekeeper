package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;
import static net.resheim.timekeeper.server.RemarkableCloud.*;
import static net.resheim.timekeeper.server.VaultCollection.*;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import com.fasterxml.jackson.databind.node.ObjectNode;

import net.resheim.timekeeper.server.RemarkableConnections.Binding;
import net.resheim.timekeeper.server.RemarkableImages.Dependency;
import net.resheim.timekeeper.server.RemarkableImages.Picture;
import net.resheim.timekeeper.server.RemarkableInventory.Location;
import net.resheim.timekeeper.server.RemarkableInventory.Place;
import net.resheim.timekeeper.server.RemarkableReview.Decision;
import net.resheim.timekeeper.server.RemarkableSource.Identity;

/** Transaction boundary for comparisons. Only the ordinary worker can publish a resolved change. */
final class RemarkableReviews {
    private final ServerStore store;
    private final VaultLimits limits;
    private final Optional<String> key;

    RemarkableReviews(ServerStore store, VaultLimits limits, Optional<String> key) {
        this.store = store;
        this.limits = limits;
        this.key = key;
    }

    record Snapshot(Identity note, Binding binding, String validator, String name, String reason, byte[] local, boolean changed,
            String revision, Location location, RemarkableCopy base, RemarkableCopy variant, Device device,
            boolean createdHere, Optional<List<Dependency>> currentImages) {
        @Override public String toString() { return "Snapshot[]"; }
    }

    record View(Snapshot snapshot, RemarkableReview review, RemarkableLibrary library, String revision) {
        @Override public String toString() { return "View[]"; }
        ApiReplies page(int index, String match) {
            return review.page(snapshot.name, snapshot.reason, snapshot.changed || !revision.equals(snapshot.revision), index, match);
        }

        void confirm() {
            if (library == null) throw new ApiFailure(409, "REMARKABLE_UNAVAILABLE");
            try {
                library.checkCurrent();
            } catch (Failure failure) {
                throw failure.problem == Problem.STALE ? stale() : unavailable(failure);
            }
        }
    }

    private record Current(Binding binding, RemarkableSelection scope, ObjectNode entry, RemarkableState row,
            ObjectNode work, String validator, boolean changed) {
        @Override public String toString() { return "Current[]"; }
    }

    private static ApiFailure stale() { return new ApiFailure(412, "STALE_VERSION"); }

    private static ApiFailure unavailable(Failure failure) {
        return switch (failure.problem) {
            case RECONNECT -> new ApiFailure(409, "REMARKABLE_RECONNECT");
            case RATE_LIMITED -> new ApiFailure(429, "REMARKABLE_RATE_LIMITED");
            default -> new ApiFailure(503, "REMARKABLE_UNAVAILABLE");
        };
    }

    private Current current(UUID id, String expected) {
        var binding = new RemarkableConnections(store, key).binding();
        var scope = new RemarkableSelection(store, limits, binding);
        var entry = new VaultCollection(store, limits).get(id);
        var row = new RemarkableState(store, RemarkableWork.TYPE, RemarkableWork.key(binding.account(), scope.collection(), id));
        var work = row.read();
        if (!scope.active(entry) || folder(entry) || !work.hasNonNull("variant") || !work.hasNonNull("base")
                || !work.hasNonNull("problemRevision") || !work.hasNonNull("location") || work.hasNonNull("receipt")
                || !binding.account().equals(work.path("account").textValue())
                || !scope.collection().equals(work.path("collection").textValue())
                || !id.toString().equals(work.path("local").textValue()))
            throw expected == null ? ApiFailure.notFound() : stale();
        var local = RemarkableImages.reviewTag(store, scope, entry, work);
        var validator = etag(object().put("scope", scope.fence()).put("local", local).put("work", etag(work)));
        if (expected != null && !expected.equals(validator)) throw stale();
        return new Current(binding, scope, entry, row, work, validator, !local.equals(work.path("problemTag").textValue()));
    }

    Snapshot snapshot(UUID id) {
        var current = current(id, null);
        var work = current.work;
        var note = new Identity(store.owner(), id, uuid(work.get("document")));
        var images = RemarkableImages.tracked(work);
        return new Snapshot(note, current.binding, current.validator, path(current.entry).name(), work.path("problem").asText(),
                new VaultCollection(store, limits).read(current.entry), current.changed, work.path("problemRevision").textValue(),
                MAPPER.convertValue(work.get("location"), Location.class),
                RemarkableCopy.load(store, uuid(work.get("base")), note),
                RemarkableCopy.load(store, uuid(work.get("variant")), note),
                new RemarkableConnections(store, key).workerDevice(), work.path("createdHere").asBoolean(),
                RemarkableImages.current(store, current.scope, id, images) ? Optional.of(images) : Optional.empty());
    }

    void check(Snapshot snapshot) {
        if (!store.owner().equals(snapshot.note.owner())) throw stale();
        current(snapshot.note.entry(), snapshot.validator);
    }

    /** Load only an established attachment for the requested page inside a fresh authenticated transaction. */
    Optional<Picture> picture(Snapshot snapshot, Dependency image) {
        if (!store.owner().equals(snapshot.note.owner())) throw stale();
        var current = current(snapshot.note.entry(), snapshot.validator);
        if (!RemarkableImages.tracked(current.work).contains(image)) return Optional.empty();
        return RemarkableImages.recapture(store, limits, current.scope, current.entry, List.of(image.link()), List.of(image))
                .map(List::getFirst);
    }

    /** Validate authority before every request. Compare the current cloud copy without replacing the retained pair. */
    View observe(Snapshot snapshot, Exchange exchange, Runnable check, Function<Dependency, Optional<Picture>> attachment) {
        if (store.currentConnection() != null) throw new IllegalStateException("Review requires an independent transaction");
        try {
            var base = snapshot.base.open();
            var retained = snapshot.variant.openVariant();
            String revision = snapshot.revision;
            var remote = retained.notebook();
            RemarkableLibrary library = null;
            try {
                var cloud = connect(request -> {
                    check.run();
                    return exchange.send(request);
                }, snapshot.device);
                var observed = RemarkableLibrary.open(cloud);
                if (!observed.account().equals(snapshot.binding.account())) throw stale();
                var id = snapshot.note.notebook();
                var metadata = observed.metadata(id);
                if (!metadata.deleted() && "DocumentType".equals(metadata.type())
                        && Place.of(metadata).equals(snapshot.location.remote())) {
                    var latest = metadata.revision().equals(revision) ? remote : observed.download(id, metadata.revision());
                    observed.checkCurrent();
                    revision = metadata.revision();
                    remote = latest;
                    library = observed;
                }
            } catch (Failure unavailable) {
                if (unavailable.problem == Problem.RECONNECT) throw unavailable(unavailable);
                // Keep the retained source downloadable when the cloud cannot supply a complete comparison.
            }
            var validator = etag(object().put("snapshot", snapshot.validator).put("revision", revision)
                    .put("online", library != null));
            var review = new RemarkableReview(snapshot.note, base, retained, snapshot.local, remote, validator,
                    library != null, attachment, snapshot.createdHere,
                    snapshot.currentImages.isPresent() && (!"LAYOUT".equals(snapshot.reason)
                            || snapshot.createdHere && unchangedGraphics(snapshot, base, retained, remote)));
            return new View(snapshot, review, library, revision);
        } catch (IOException corrupt) {
            throw new ApiFailure(409, "REMARKABLE_UNSUPPORTED");
        }
    }

    /** A local edit can invalidate a drawing even though the tablet still holds the exact annotated baseline.
     * Keep that source available for a text decision. Never use a preview to infer native equality. */
    private static boolean unchangedGraphics(Snapshot snapshot, RemarkableCopy.Contents base,
            RemarkableCopy.Contents retained, RemarkableNotebook remote) throws IOException {
        var pages = remote.pages();
        if (base.figures().isEmpty() || pages.size() != base.figures().size() + 1
                || pages.getFirst().strokeRecords() != 0 || !pages.getFirst().placements().isEmpty()) return false;
        if (!RemarkableMerge.sameMembers(base.notebook(), remote)
                || !RemarkableMerge.sameMembers(retained.notebook(), remote)) return false;
        var drawn = base.figures().stream().anyMatch(figure -> figure.sourceAsset() == null && pages.stream()
                .anyMatch(page -> page.id().equals(figure.page()) && page.strokeRecords() > 0));
        return drawn && RemarkableImages.sameFiles(snapshot.currentImages.orElseThrow(),
                RemarkableImages.dependencies(snapshot.note, base.typed(base.source()), base.figures()));
    }

    /** Apply a previously confirmed observation. Recheck the local note and scope in the same transaction. */
    ApiReplies apply(View view, Decision decision) {
        var snapshot = view.snapshot;
        if (view.library == null || !store.owner().equals(snapshot.note.owner())) throw stale();
        var current = current(snapshot.note.entry(), snapshot.validator);
        var state = current.work;
        var vault = new VaultCollection(store, limits);
        var entry = current.entry;
        var response = object().put("choice", decision.choice()).putNull("copyName");
        // Keep one resolved comparison per note in private quota, even when ordinary revisions are pruned.
        retire(state, "previousVariant", snapshot.note);
        state.set("previousVariant", state.remove("variant"));
        state.remove("reviewedTag");
        if (decision.separate() != null) {
            var target = separate(path(entry), snapshot.note.entry());
            vault.put(target, null, true, decision.separate());
            current.scope.exclude(snapshot.note.entry());
            response.put("copyName", target.name());
        } else {
            if (!decision.next().matches(snapshot.note, view.revision, null)) throw stale();
            if (decision.target() != null) entry = vault.put(path(entry), vault.tag(entry), false, decision.target());
            retire(state, "previousBase", snapshot.note);
            state.set("previousBase", state.remove("base"));
            var id = UUID.randomUUID();
            decision.next().put(store, limits, id, snapshot.note);
            if (!RemarkableImages.current(store, current.scope, snapshot.note.entry(), decision.next().images())) throw stale();
            if (!decision.next().images().isEmpty()) state.set("images", MAPPER.valueToTree(decision.next().images()));
            state.put("base", id.toString()).put("revision", view.revision).put("presentationVersion", 1);
            if (decision.accepted()) {
                if (!decision.next().matchesSource(entry)) throw stale();
                state.put("acceptedTag", etag(entry)).put("acceptedAt", store.now().toString());
            } else {
                state.remove(List.of("acceptedTag", "acceptedAt"));
                state.put("reviewedTag", etag(entry));
            }
        }
        state.remove(List.of("problem", "problemRevision", "problemTag", "lease", "fence", "until"));
        state.put("resolvedAt", store.now().toString()).put("resolution", decision.choice());
        current.row.save(state);
        return ApiReplies.resource(200, response, null);
    }

    private void retire(ObjectNode state, String field, Identity note) {
        if (state.hasNonNull(field)) RemarkableCopy.release(store, limits, uuid(state.remove(field)), note);
    }

    private VaultPath separate(VaultPath source, UUID entry) {
        var index = new VaultIndex(store);
        var parent = source.parent();
        String stem = NoteTitles.filenameTitle(source.name());
        for (String name : List.of(stem + " (reMarkable)", stem + " (reMarkable " + entry.toString().substring(0, 8) + ")",
                "Notebook " + entry)) {
            try {
                var target = parent.resolve(name + ".rmdoc");
                if (index.at(target, true) == null) return target;
            } catch (ApiFailure invalid) {
                if (invalid.status != 400 && invalid.status != 422) throw invalid;
            }
        }
        throw ApiFailure.conflict();
    }
}
