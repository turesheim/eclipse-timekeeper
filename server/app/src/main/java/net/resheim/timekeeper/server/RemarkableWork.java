package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;
import static net.resheim.timekeeper.server.RemarkablePublication.*;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import com.fasterxml.jackson.databind.node.ObjectNode;

import net.resheim.timekeeper.server.RemarkableCloud.Device;
import net.resheim.timekeeper.server.RemarkableCloud.Root;
import net.resheim.timekeeper.server.RemarkableSource.Identity;

/** Owner-serialized leases. No connection, note or operation is shared between accounts or collections. */
final class RemarkableWork {
    static final String TYPE = "RM_WORK";
    private static final List<String> CLAIM = List.of("lease", "until", "fence");
    private final ServerStore store;
    private final VaultLimits limits;
    private final Optional<String> key;

    RemarkableWork(ServerStore store, VaultLimits limits, Optional<String> key) {
        this.store = store;
        this.limits = limits;
        this.key = key;
    }

    record Lease(Identity note, String account, UUID job, UUID token, String tag, String revision,
            boolean folder, boolean dirty, Receipt pending) {
        Target target(Root observed) {
            if (pending != null) throw stale();
            return new Target(note.owner(), account, note.entry(), note.notebook(), token, observed, revision);
        }
        @Override public String toString() { return "Lease[]"; }
    }

    private record Current(RemarkableState row, ObjectNode state, ObjectNode entry) {}

    private static ApiFailure stale() { return new ApiFailure(412, "STALE_VERSION"); }

    private static boolean held(ObjectNode state, String fence, Instant now) {
        return state.hasNonNull("lease") && fence.equals(state.path("fence").textValue())
                && Instant.parse(state.path("until").asText()).isAfter(now);
    }

    private static UUID key(String account, String collection, UUID entry) {
        return ImportLedger.identifier("remarkable-work", account, collection, entry.toString());
    }

    /** The vault generation changes in the canonical transaction. Compare individual entries to coalesce unsent edits. */
    Optional<Lease> claim(String owner, UUID local) {
        return store.transaction(owner, () -> {
            var auth = new RemarkableConnections(store, key);
            var binding = auth.workerBinding();
            var scope = new RemarkableSelection(store, limits, binding);
            var entry = new VaultIndex(store).get(local);
            if (!scope.active(entry)) return Optional.empty();
            UUID id = key(binding.account(), scope.collection(), local);
            var row = new RemarkableState(store, TYPE, id);
            var state = row.read();
            var fence = scope.fence();
            if (held(state, fence, store.now())) return Optional.empty();
            if (state.path("version").asLong() == 0) {
                state.put("account", binding.account()).put("collection", scope.collection())
                        .put("local", local.toString()).put("document", UUID.randomUUID().toString());
            }
            if (!binding.account().equals(state.path("account").textValue())
                    || !scope.collection().equals(state.path("collection").textValue())
                    || !local.toString().equals(state.path("local").textValue())) throw stale();
            var note = new Identity(owner, local, uuid(state.path("document")));
            var token = UUID.randomUUID();
            state.put("lease", token.toString()).put("until", store.now().plusSeconds(300).toString())
                    .put("fence", fence);
            row.save(state);
            var tag = etag(entry);
            var pending = state.hasNonNull("receipt") ? MAPPER.convertValue(state.get("receipt"), Receipt.class) : null;
            return Optional.of(new Lease(note, binding.account(), id, token, tag, state.path("revision").textValue(),
                    VaultCollection.folder(entry), !tag.equals(state.path("acceptedTag").textValue()), pending));
        });
    }

    private <T> T checked(Lease lease, boolean unchanged, Function<Current, T> action) {
        return store.transaction(lease.note.owner(), () -> {
            var binding = new RemarkableConnections(store, key).workerBinding();
            var scope = new RemarkableSelection(store, limits, binding);
            var entry = new VaultIndex(store).get(lease.note.entry());
            if (!binding.account().equals(lease.account) || !scope.active(entry)
                    || !key(lease.account, scope.collection(), lease.note.entry()).equals(lease.job)
                    || unchanged && !etag(entry).equals(lease.tag)) throw stale();
            var row = new RemarkableState(store, TYPE, lease.job);
            var state = row.read();
            if (!held(state, scope.fence(), store.now()) || !lease.token.toString().equals(state.path("lease").textValue())
                    || !lease.note.notebook().toString().equals(state.path("document").textValue())) throw stale();
            return action.apply(new Current(row, state, entry));
        });
    }

    Device device(Lease lease) {
        return checked(lease, false, current -> new RemarkableConnections(store, key).workerDevice());
    }

    byte[] source(Lease lease) {
        return checked(lease, true, current -> new VaultCollection(store, limits).read(current.entry));
    }

    Optional<RemarkableCopy> baseline(Lease lease) {
        return checked(lease, false, current -> current.state.hasNonNull("base")
                ? Optional.of(RemarkableCopy.load(store, uuid(current.state.get("base")), lease.note)) : Optional.empty());
    }

    void release(Lease lease) {
        checked(lease, false, current -> {
            finish(current);
            return null;
        });
    }

    private static void finish(Current current) {
        current.state.remove(CLAIM);
        current.row.save(current.state);
    }

    void publish(Lease lease, RemarkablePublication plan, RemarkableCopy candidate) {
        var receipt = plan.receipt();
        if (store.currentConnection() != null || lease.pending != null || lease.folder != (candidate == null)
                || !lease.target(receipt.target().root()).equals(receipt.target())
                || candidate != null && !candidate.matches(lease.note, receipt.itemHash(), receipt.manifest()))
            throw stale();
        try {
            plan.send(guard(lease, candidate));
        } catch (RemarkableCloud.Failure failure) {
            // Only an explicit rejection settles a dispatched request without observation.
            switch (failure.problem) {
                case STALE, RECONNECT, RATE_LIMITED -> checked(lease, false, current -> {
                    if (current.state.has("receipt") && receipt.equals(receipt(current.state))) {
                        if (!lease.folder) RemarkableCopy.release(store, limits, lease.token, lease.note);
                        current.state.remove(List.of("receipt", "sentTag"));
                        current.row.save(current.state);
                    }
                    return null;
                });
                default -> { /* Keep uncertain results for readback. */ }
            }
            throw failure;
        }
    }

    private static Receipt receipt(ObjectNode state) {
        return MAPPER.convertValue(state.get("receipt"), Receipt.class);
    }

    /** Save the exact proposed bytes and receipt before the only irreversible request, never a token. */
    private Guard guard(Lease lease, RemarkableCopy candidate) {
        return new Guard() {
            private boolean valid(Target target) {
                return store.currentConnection() == null && lease.target(target.root()).equals(target);
            }
            @Override public boolean active(Target target) {
                return valid(target) && checked(lease, true, current -> !current.state.has("receipt")
                        && (candidate == null || candidate.matchesSource(current.entry)));
            }
            @Override public boolean sending(Receipt receipt) {
                return valid(receipt.target()) && checked(lease, true, current -> {
                    if (current.state.has("receipt") || candidate != null && !candidate.matchesSource(current.entry))
                        return false;
                    if (candidate != null) candidate.put(store, limits, lease.token, lease.note);
                    current.state.set("receipt", MAPPER.valueToTree(receipt));
                    current.state.put("sentTag", lease.tag);
                    current.row.save(current.state);
                    return true;
                });
            }
        };
    }

    /** Check the remote outcome outside every database transaction, including after a process restart. */
    Outcome reconcile(Lease lease, RemarkableLibrary fresh) {
        if (store.currentConnection() != null) throw stale();
        var receipt = checked(lease, false, current -> {
            if (!current.state.hasNonNull("receipt")) throw stale();
            var value = receipt(current.state);
            var target = value.target();
            if (!target.owner().equals(lease.note.owner()) || !target.account().equals(lease.account)
                    || !target.local().equals(lease.note.entry()) || !target.item().equals(lease.note.notebook()))
                throw stale();
            return value;
        });
        var result = observe(fresh, receipt);
        return checked(lease, false, current -> {
            if (!receipt.equals(receipt(current.state))) throw stale();
            if (result == Outcome.CONFIRMED) {
                if (!lease.folder) replaceBase(current.state, receipt.target().operation(), lease.note);
                current.state.put("acceptedTag", current.state.path("sentTag").textValue())
                        .put("revision", receipt.itemHash()).put("acceptedAt", store.now().toString());
                current.state.remove(List.of("receipt", "sentTag", "problem"));
            } else {
                // No replay, automatic deletion or baseline advance for a missing or different remote item.
                current.state.put("problem", result.name());
            }
            finish(current);
            return result;
        });
    }

    private void replaceBase(ObjectNode state, UUID id, Identity note) {
        if (state.hasNonNull("base")) RemarkableCopy.release(store, limits, uuid(state.get("base")), note);
        state.put("base", id.toString());
    }

    /** Atomically apply inbound Markdown through the canonical writer and retain the accepted native version. */
    void accept(Lease lease, String revision, RemarkableCopy copy, byte[] inbound) {
        if (lease.folder || lease.pending != null || !copy.matches(lease.note, revision, null)) throw stale();
        RemarkableCloud.digest(revision);
        checked(lease, true, current -> {
            if (current.state.has("receipt")) throw stale();
            var vault = new VaultCollection(store, limits);
            var entry = current.entry;
            if (inbound != null) entry = vault.put(VaultCollection.path(entry), vault.tag(entry), false, inbound);
            if (!copy.matchesSource(entry)) throw stale();
            replaceBase(current.state, lease.token, lease.note);
            copy.put(store, limits, lease.token, lease.note);
            current.state.put("acceptedTag", etag(entry)).put("revision", revision).put("acceptedAt", store.now().toString());
            current.state.remove("problem");
            finish(current);
            return null;
        });
    }
}
