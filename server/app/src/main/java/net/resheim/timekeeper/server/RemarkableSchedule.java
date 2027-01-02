package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import net.resheim.timekeeper.server.RemarkableCloud.Failure;
import net.resheim.timekeeper.server.RemarkableCloud.Problem;
import net.resheim.timekeeper.server.RemarkableCloud.PublicationExchange;
import net.resheim.timekeeper.server.RemarkableConnections.Binding;

/** Owner-level scheduling for automatic selections and one-time requests. */
final class RemarkableSchedule {
    static final String TYPE = "RM_SCHEDULE";
    static final String REQUEST = "RM_REQUEST";
    private final ServerStore store;
    private final VaultLimits limits;
    private final Optional<String> key;
    private final PublicationExchange exchange;

    RemarkableSchedule(ServerStore store, VaultLimits limits, Optional<String> key, PublicationExchange exchange) {
        this.store = store;
        this.limits = limits;
        this.key = key;
        this.exchange = exchange;
    }

    record Claim(String owner, Binding binding, UUID id, UUID token, String fence, String snapshot,
            UUID cursor, UUID resumeEntry, UUID entry, boolean strictSnapshot) {
        @Override public String toString() { return "Claim[]"; }
    }

    static UUID id(Binding binding, RemarkableSelection scope) {
        return ImportLedger.identifier("remarkable-schedule", binding.account(), scope.collection());
    }

    private static boolean future(JsonNode state, String field, Instant now) {
        return state.hasNonNull(field) && Instant.parse(state.path(field).textValue()).isAfter(now);
    }

    static boolean running(JsonNode state, String fence, Instant now) {
        return state.hasNonNull("lease") && fence.equals(state.path("fence").textValue()) && future(state, "until", now);
    }

    private RemarkableState pending() {
        return new RemarkableState(store, REQUEST, RemarkableConnections.ID);
    }

    // An older worker must reject a targeted request instead of broadening it to the entire selection.
    private static String requestFence(RemarkableSelection scope, JsonNode intent) {
        if (!intent.hasNonNull("entry")) return scope.fence();
        return etag(object().put("scope", scope.fence()).put("entry", uuid(intent.get("entry")).toString()));
    }

    private static boolean matches(JsonNode intent, RemarkableSelection scope, Instant now) {
        return future(intent, "until", now) && requestFence(scope, intent).equals(intent.path("fence").textValue())
                && scope.snapshot().equals(intent.path("snapshot").textValue());
    }

    boolean requested(RemarkableSelection scope) {
        return matches(pending().read(), scope, store.now());
    }

    /** The singleton is also the durable work queue. Never infer permission from an old selection. */
    void request(Binding binding, RemarkableSelection scope) {
        request(binding, scope, null);
    }

    void request(Binding binding, RemarkableSelection scope, UUID entry) {
        if (!scope.configured() || scope.paused()) throw ApiFailure.conflict();
        var row = pending();
        var intent = row.read();
        if (matches(intent, scope, store.now())) return;
        if (entry == null) intent.remove("entry");
        else intent.put("entry", entry.toString());
        row.save(intent.put("fence", requestFence(scope, intent)).put("snapshot", scope.snapshot())
                .put("until", store.now().plusSeconds(300).toString()));
        // A consumed or expired request must never make a previous progress validator usable again.
        var schedule = new RemarkableState(store, TYPE, id(binding, scope));
        schedule.save(schedule.read());
    }

    static void cancel(ServerStore store) {
        store.update("DELETE FROM tk_resource WHERE owner_id=? AND entity_type=? AND id=?",
                store.owner(), REQUEST, RemarkableConnections.ID);
    }

    boolean periodic() { return exchange instanceof RemarkableCloud.PeriodicExchange; }

    Optional<Claim> claim(String owner) {
        return store.transaction(owner, () -> {
            var intent = pending().read();
            var now = store.now();
            boolean queued = intent.path("version").asLong() > 0;
            if (queued && !future(intent, "until", now)) {
                cancel(store);
                queued = false;
            }
            if (!periodic() && !queued) return Optional.empty();
            var auth = new RemarkableConnections(store, key);
            var binding = auth.workerBinding();
            var scope = new RemarkableSelection(store, limits, binding);
            boolean requested = matches(intent, scope, now);
            if (queued && !requested) cancel(store);
            if (!requested && (!periodic() || !scope.automatic())) return Optional.empty();
            if (!scope.configured() || scope.paused()) return Optional.empty();
            var id = id(binding, scope);
            var row = new RemarkableState(store, TYPE, id);
            var state = row.read();
            String fence = scope.fence();
            if (running(state, fence, now) || future(state, "retryAt", now)) return Optional.empty();
            boolean same = fence.equals(state.path("fence").textValue());
            if (same && !requested && future(state, "nextAt", now)
                    && state.path("presentationVersion").asInt() >= RemarkableMarkup.PRESENTATION_VERSION
                    && scope.snapshot().equals(state.path("snapshot").textValue())) return Optional.empty();
            auth.workerDevice();
            if (requested) cancel(store);
            UUID token = UUID.randomUUID();
            if (!same) state.remove(List.of("cursor", "resumeEntry", "more", "idle", "error",
                    "failures", "snapshot", "lastSuccess", "blocked"));
            var cursor = state.hasNonNull("cursor") ? uuid(state.get("cursor")) : null;
            var resumeEntry = state.hasNonNull("resumeEntry") ? uuid(state.get("resumeEntry")) : null;
            state.put("lease", token.toString()).put("until", now.plusSeconds(360).toString())
                    .put("fence", fence).put("lastAttempt", now.toString());
            row.save(state);
            var entry = requested && intent.hasNonNull("entry") ? uuid(intent.get("entry")) : null;
            return Optional.of(new Claim(owner, binding, id, token, fence, scope.snapshot(), cursor, resumeEntry, entry,
                    requested && (entry != null || !periodic() || !scope.automatic())));
        });
    }

    private ObjectNode active(Claim claim, RemarkableSelection scope) {
        if (!claim.owner.equals(store.owner()) || !claim.fence.equals(scope.fence()))
            throw new ApiFailure(412, "STALE_VERSION");
        var state = new RemarkableState(store, TYPE, claim.id).read();
        if (!running(state, claim.fence, store.now()) || !claim.token.toString().equals(state.path("lease").textValue()))
            throw new ApiFailure(412, "STALE_VERSION");
        return state;
    }

    void execute(Claim claim) {
        if (store.currentConnection() != null) throw new IllegalStateException("Worker requires an independent transaction");
        var work = new RemarkableWork(store, limits, key, scope -> active(claim, scope));
        try {
            var inventory = work.plan(claim.owner);
            if (claim.strictSnapshot && !claim.snapshot.equals(inventory.snapshot()))
                throw new Failure(Problem.STALE);
            var sync = new RemarkableSync(work, exchange);
            if (claim.entry != null) {
                var target = inventory.forNote(claim.entry);
                var changes = sync.run(target, null);
                // Only a sole note at the private root exhausts the selection without discovering new documents.
                boolean complete = inventory.items().size() == 2 && inventory.deleted().isEmpty();
                finish(claim, changes, complete ? new RemarkableIncoming.Result(0, 0, null) : null, null, 0);
                return;
            }
            var changes = sync.run(inventory, claim.resumeEntry);
            var incoming = new RemarkableIncoming(store, limits, key, exchange, work).run(claim.owner, claim.cursor);
            finish(claim, changes, incoming, null, 0);
        } catch (Failure failure) {
            finish(claim, null, null, failure.problem, failure.retrySeconds);
        } catch (ApiFailure failure) {
            if (failure.status != 401 && failure.status != 409 && failure.status != 412)
                finish(claim, null, null, Problem.UNAVAILABLE, 0);
            // A changed scope or authorization owns its next claim. Leave the old one fenced.
        }
    }

    private void finish(Claim claim, RemarkableSync.Batch batch, RemarkableIncoming.Result incoming, Problem failure,
            long retrySeconds) {
        store.transaction(claim.owner, () -> {
            var auth = new RemarkableConnections(store, key);
            var binding = auth.workerBinding();
            if (!binding.equals(claim.binding)) throw new ApiFailure(412, "STALE_VERSION");
            var state = active(claim, new RemarkableSelection(store, limits, binding));
            state.remove(List.of("lease", "until", "retryAt", "error"));
            var now = store.now();
            if (failure != null) {
                state.remove("nextAt");
                state.put("error", failure.name());
                if (failure == Problem.RECONNECT) {
                    // The rejected device is fenced until a fresh pairing. No timed retry can renew it.
                    auth.rejected(binding);
                } else {
                    int failures = Math.min(8, state.path("failures").asInt() + 1);
                    long delay = Math.max(retrySeconds, Math.min(1800, 15L << (failures - 1)));
                    state.put("failures", failures).put("retryAt", now.plusSeconds(delay).toString());
                }
            } else if (incoming == null) {
                // A partial pass cannot attest to the freshness of other notes or advance their cursors.
                state.put("more", true).put("failures", 0);
            } else {
                int blocked = (claim.cursor == null ? 0 : state.path("blocked").asInt()) + incoming.blocked();
                state.put("snapshot", claim.snapshot).put("blocked", blocked).put("failures", 0);
                state.put("presentationVersion", RemarkableMarkup.PRESENTATION_VERSION);
                if (incoming.next() == null) state.remove("cursor");
                else state.put("cursor", incoming.next().toString());
                if (batch.resumeEntry() == null) state.remove("resumeEntry");
                else state.put("resumeEntry", batch.resumeEntry().toString());
                var changes = batch.counts();
                boolean more = changes.deferred() > 0 || incoming.next() != null || incoming.imported() > 0;
                state.put("more", more);
                boolean idle = !more && changes.accepted() == 0;
                int quiet = idle ? Math.min(5, state.path("idle").asInt() + 1) : 0;
                long delay = more ? 5 : Math.min(600, 20L << quiet);
                state.put("idle", quiet).put("nextAt", now.plusSeconds(delay).toString());
                if (!more && changes.review() == 0 && blocked == 0)
                    state.put("lastSuccess", now.toString());
            }
            new RemarkableState(store, TYPE, claim.id).save(state);
            return null;
        });
    }
}
