package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.databind.node.ObjectNode;

import net.resheim.timekeeper.server.RemarkableConnections.Binding;
import net.resheim.timekeeper.server.RemarkableSelection.Item;

/** Private owner snapshot. A status request never calls the cloud or opens a document. */
final class RemarkableStatus {
    private final ServerStore store;
    private final Binding binding;
    private final RemarkableSelection scope;
    private final Optional<RemarkableSchedule> scheduler;

    RemarkableStatus(ServerStore store, VaultLimits limits, Binding binding, Optional<RemarkableSchedule> scheduler) {
        this.store = store;
        this.binding = binding;
        this.scope = new RemarkableSelection(store, limits, binding, scheduler.map(RemarkableSchedule::periodic).orElse(false));
        this.scheduler = scheduler;
    }

    private static ObjectNode issue(Item item, String reason, boolean comparison) {
        var issue = object().put("name", item.title()).put("folder", item.folder())
                .put("reason", reason).put("comparison", comparison);
        if (VaultIndex.ROOT.equals(item.local())) issue.putNull("entryId");
        else issue.put("entryId", item.local().toString());
        return issue;
    }

    ApiReplies page(String match, int offset, int limit) {
        var state = new RemarkableState(store, RemarkableSchedule.TYPE, RemarkableSchedule.id(binding, scope)).read();
        var now = store.now();
        String fence = scope.fence();
        boolean current = fence.equals(state.path("fence").textValue());
        boolean running = RemarkableSchedule.running(state, fence, now);
        boolean waiting = state.hasNonNull("retryAt") && Instant.parse(state.path("retryAt").textValue()).isAfter(now);
        boolean requested = scheduler.isPresent() && scheduler.get().requested(scope);
        var issues = array();
        var validator = object().put("fence", fence).put("vault", scope.snapshot()).put("running", running)
                .put("waiting", waiting).put("requested", requested)
                .put("available", scheduler.isPresent()).put("automatic", scope.automaticWrites())
                .put("presentationVersion", RemarkableMarkup.PRESENTATION_VERSION)
                .put("schedule", state.path("version").asLong());
        var versions = validator.putObject("versions");
        int queued = 0;
        boolean active = scope.configured() && !scope.paused();
        if (active) {
            var plan = RemarkableInventory.read(store, binding, scope);
            for (var item : plan.items()) {
                var known = plan.known().get(item.local());
                if (known != null) versions.put(item.local().toString(), known.version());
                if (known != null && known.problem() != null) {
                    issues.add(issue(item, known.problem(), known.conflict() && !known.pending()));
                } else if (!VaultIndex.ROOT.equals(item.local()) && (known == null || known.pending() || known.imageChanged()
                        || known.needsPresentation() || !item.tag().equals(known.acceptedTag()))) {
                    queued++;
                }
            }
            for (var item : plan.deleted()) issues.add(issue(item, "LOCAL_DELETED", false));
        }
        var tag = etag(validator);
        if (offset > 0 || match != null) RemarkableState.match(tag, match);
        if (offset > issues.size()) throw ApiFailure.validation();
        int blocked = current ? state.path("blocked").asInt() : 0;
        String phase;
        // Removing the last note while paused must still leave a way to resume before adding a note.
        if (scope.paused()) phase = "PAUSED";
        else if (!scope.configured()) phase = "NOT_SELECTED";
        else if (scheduler.isEmpty()) phase = "UNAVAILABLE";
        else if (running) phase = "SYNCING";
        else if (waiting) phase = "RETRYING";
        else if (!issues.isEmpty() || blocked > 0) phase = "ATTENTION";
        else if (queued > 0 || requested || !current || state.hasNonNull("cursor") || state.path("more").asBoolean()
                || !state.hasNonNull("lastSuccess") || state.hasNonNull("error")) phase = "QUEUED";
        else phase = "UP_TO_DATE";

        var body = object().put("phase", phase).put("queued", queued).put("review", issues.size()).put("blocked", blocked)
                .put("automaticWrites", scope.automaticWrites())
                .put("selectionRevision", scope.revision())
                .put("canRequest", scheduler.isPresent() && active && !running && !waiting && !requested);
        body.set("lastSuccess", current ? state.get("lastSuccess") : null);
        // The account's retry window survives re-pairing and scope changes. Keep its reason visible too.
        body.set("problem", current || active && waiting ? state.get("error") : null);
        body.set("retryAt", active && waiting ? state.get("retryAt") : null);
        var page = body.putArray("issues");
        int end = (int) Math.min(issues.size(), (long) offset + limit);
        for (int i = offset; i < end; i++) page.add(issues.get(i));
        if (end < issues.size()) body.put("nextOffset", end);
        return new ApiReplies(200, body, tag, null);
    }

    /** Inclusion and authorization share the owner's transaction. No half-saved selection on failure. */
    ApiReplies addNote(String match, UUID entry) {
        var state = new RemarkableState(store, RemarkableSchedule.TYPE, RemarkableSchedule.id(binding, scope)).read();
        var now = store.now();
        boolean busy = RemarkableSchedule.running(state, scope.fence(), now)
                || state.hasNonNull("retryAt") && Instant.parse(state.path("retryAt").textValue()).isAfter(now)
                || scheduler.isPresent() && scheduler.get().requested(scope);
        var selection = scope.includeNote(match, entry);
        if (scheduler.isEmpty()) throw new ApiFailure(409, "REMARKABLE_UNSUPPORTED");
        if (busy) throw new ApiFailure(409, "REMARKABLE_BUSY");
        scheduler.get().request(binding, scope, entry);
        return selection;
    }

    ApiReplies request(String match, int limit, UUID entry) {
        var before = page(null, 0, limit);
        RemarkableState.match(before.etag(), match);
        if (scheduler.isEmpty()) throw new ApiFailure(409, "REMARKABLE_UNSUPPORTED");
        if (!before.body().path("canRequest").asBoolean()) throw ApiFailure.conflict();
        if (entry != null && !scope.activeNote(entry)) throw ApiFailure.conflict();
        scheduler.get().request(binding, scope, entry);
        return page(null, 0, limit);
    }
}
