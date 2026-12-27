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

/** Owner-level scheduling. The vault generation is durable intent, even when a process dies before a wakeup. */
final class RemarkableSchedule {
    static final String TYPE = "RM_SCHEDULE";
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
            UUID cursor, UUID resumeEntry) {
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

    /** Coalesce repeated requests, including a click during a pass. Never bypass provider backoff. */
    void request(Binding binding, RemarkableSelection scope) {
        if (!scope.configured() || scope.paused()) throw ApiFailure.conflict();
        var row = new RemarkableState(store, TYPE, id(binding, scope));
        var state = row.read();
        if (!state.path("requested").asBoolean()) row.save(state.put("requested", true));
    }

    Optional<Claim> claim(String owner) {
        return store.transaction(owner, () -> {
            var auth = new RemarkableConnections(store, key);
            var binding = auth.workerBinding();
            var scope = new RemarkableSelection(store, limits, binding);
            if (!scope.configured() || scope.paused()) return Optional.empty();
            var id = id(binding, scope);
            var row = new RemarkableState(store, TYPE, id);
            var state = row.read();
            var now = store.now();
            String fence = scope.fence();
            if (running(state, fence, now) || future(state, "retryAt", now)) return Optional.empty();
            boolean same = fence.equals(state.path("fence").textValue());
            if (same && !state.path("requested").asBoolean() && future(state, "nextAt", now)
                    && scope.snapshot().equals(state.path("snapshot").textValue())) return Optional.empty();
            auth.workerDevice();
            UUID token = UUID.randomUUID();
            if (!same) state.remove(List.of("cursor", "resumeEntry", "more", "idle", "error",
                    "failures", "snapshot", "lastSuccess", "blocked"));
            var cursor = state.hasNonNull("cursor") ? uuid(state.get("cursor")) : null;
            var resumeEntry = state.hasNonNull("resumeEntry") ? uuid(state.get("resumeEntry")) : null;
            state.put("lease", token.toString()).put("until", now.plusSeconds(360).toString())
                    .put("fence", fence).put("requested", false).put("lastAttempt", now.toString());
            row.save(state);
            return Optional.of(new Claim(owner, binding, id, token, fence, scope.snapshot(), cursor, resumeEntry));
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
            var changes = new RemarkableSync(work, exchange).run(claim.owner, claim.resumeEntry);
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
            } else {
                int blocked = (claim.cursor == null ? 0 : state.path("blocked").asInt()) + incoming.blocked();
                state.put("snapshot", claim.snapshot).put("blocked", blocked).put("failures", 0);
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
