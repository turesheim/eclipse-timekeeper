package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;
import static net.resheim.timekeeper.server.RemarkablePublication.*;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import com.fasterxml.jackson.databind.node.ObjectNode;

import net.resheim.timekeeper.server.RemarkableCloud.Device;
import net.resheim.timekeeper.server.RemarkableCloud.Root;
import net.resheim.timekeeper.server.RemarkableInventory.Location;
import net.resheim.timekeeper.server.RemarkableInventory.Place;
import net.resheim.timekeeper.server.RemarkableSelection.Item;
import net.resheim.timekeeper.server.RemarkableSource.Identity;

/** Owner-serialized leases. No connection, note or operation is shared between accounts or collections. */
final class RemarkableWork {
    static final String TYPE = "RM_WORK";
    private static final List<String> CLAIM = List.of("lease", "until", "fence");
    private final ServerStore store;
    private final VaultLimits limits;
    private final Optional<String> key;
    private final Consumer<RemarkableSelection> gate;

    RemarkableWork(ServerStore store, VaultLimits limits, Optional<String> key) {
        this(store, limits, key, scope -> {});
    }

    RemarkableWork(ServerStore store, VaultLimits limits, Optional<String> key, Consumer<RemarkableSelection> gate) {
        this.store = store;
        this.limits = limits;
        this.key = key;
        this.gate = gate;
    }

    RemarkableSelection scope(RemarkableConnections.Binding binding) {
        var scope = new RemarkableSelection(store, limits, binding);
        gate.accept(scope);
        return scope;
    }

    private record Restore(String previousRevision, RemarkableCopy backup) {
        @Override public String toString() { return "Restore[]"; }
    }

    record Lease(Identity note, String account, UUID job, UUID token, String tag, String revision,
            boolean folder, boolean dirty, Receipt pending, Location sentLocation, Restore restore) {
        private Lease(Identity note, String account, UUID job, UUID token, String tag, String revision,
                boolean folder, boolean dirty, Receipt pending, Location sentLocation) {
            this(note, account, job, token, tag, revision, folder, dirty, pending, sentLocation, null);
        }

        Lease restoring(String observed, RemarkableCopy backup) {
            if (folder || revision == null || pending != null || restore != null) throw stale();
            if (observed != null) RemarkableCloud.digest(observed);
            return new Lease(note, account, job, token, tag, observed, false, true, null, null,
                    new Restore(revision, backup));
        }

        Target target(Root observed) {
            if (pending != null) throw stale();
            return new Target(note.owner(), account, note.entry(), note.notebook(), token, observed, revision);
        }
        @Override public String toString() { return "Lease[]"; }
    }

    private record Current(RemarkableState row, ObjectNode state, ObjectNode entry, RemarkableSelection scope) {}

    private static ApiFailure stale() { return new ApiFailure(412, "STALE_VERSION"); }

    private static boolean held(ObjectNode state, String fence, Instant now) {
        return state.hasNonNull("lease") && fence.equals(state.path("fence").textValue())
                && Instant.parse(state.path("until").asText()).isAfter(now);
    }

    static UUID key(String account, String collection, UUID entry) {
        return ImportLedger.identifier("remarkable-work", account, collection, entry.toString());
    }

    RemarkableInventory plan(String owner) {
        return store.transaction(owner, () -> {
            var binding = new RemarkableConnections(store, key).workerBinding();
            return RemarkableInventory.read(store, binding, scope(binding));
        });
    }

    Device device(RemarkableInventory plan) {
        return store.transaction(plan.owner(), () -> {
            var auth = new RemarkableConnections(store, key);
            var binding = auth.workerBinding();
            var scope = scope(binding);
            if (!binding.account().equals(plan.account()) || !plan.valid(scope) || plan.items().isEmpty()
                    || !scope.activeForWork(new VaultIndex(store).get(VaultIndex.ROOT))) throw stale();
            return auth.workerDevice();
        });
    }

    /** The vault generation changes in the canonical transaction. Compare individual entries to coalesce unsent edits. */
    Optional<Lease> claim(String owner, UUID local) {
        return claim(owner, local, null, null);
    }

    Optional<Lease> claim(RemarkableInventory plan, Item item) {
        return claim(plan.owner(), item.local(), plan, item);
    }

    private Optional<Lease> claim(String owner, UUID local, RemarkableInventory plan, Item item) {
        return store.transaction(owner, () -> {
            var auth = new RemarkableConnections(store, key);
            var binding = auth.workerBinding();
            var scope = scope(binding);
            var entry = new VaultIndex(store).get(local);
            if (!scope.activeForWork(entry)) return Optional.empty();
            UUID id = key(binding.account(), scope.collection(), local);
            var row = new RemarkableState(store, TYPE, id);
            var state = row.read();
            if (plan != null) {
                var known = plan.known().get(local);
                if (!plan.valid(scope) || !plan.account().equals(binding.account())
                        || !item.tag().equals(etag(entry))
                        || state.path("version").asLong() != (known == null ? 0 : known.version())) return Optional.empty();
            }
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
            // The matching inventory version carries any continuation into this attempt only.
            state.remove("moveCursor");
            state.put("lease", token.toString()).put("until", store.now().plusSeconds(300).toString())
                    .put("fence", fence);
            row.save(state);
            var tag = etag(entry);
            var pending = state.hasNonNull("receipt") ? MAPPER.convertValue(state.get("receipt"), Receipt.class) : null;
            var sent = tag.equals(state.path("sentTag").textValue()) && state.hasNonNull("sentLocation")
                    ? MAPPER.convertValue(state.get("sentLocation"), Location.class) : null;
            return Optional.of(new Lease(note, binding.account(), id, token, tag, state.path("revision").textValue(),
                    VaultCollection.folder(entry), !tag.equals(state.path("acceptedTag").textValue()), pending, sent));
        });
    }

    private <T> T checked(Lease lease, boolean unchanged, Function<Current, T> action) {
        return store.transaction(lease.note.owner(), () -> {
            var binding = new RemarkableConnections(store, key).workerBinding();
            var scope = scope(binding);
            var entry = new VaultIndex(store).get(lease.note.entry());
            if (!binding.account().equals(lease.account) || !scope.activeForWork(entry)
                    || !key(lease.account, scope.collection(), lease.note.entry()).equals(lease.job)
                    || unchanged && !etag(entry).equals(lease.tag)) throw stale();
            var row = new RemarkableState(store, TYPE, lease.job);
            var state = row.read();
            if (!held(state, scope.fence(), store.now()) || !lease.token.toString().equals(state.path("lease").textValue())
                    || !lease.note.notebook().toString().equals(state.path("document").textValue())) throw stale();
            return action.apply(new Current(row, state, entry, scope));
        });
    }

    Device device(Lease lease) {
        return checked(lease, false, current -> new RemarkableConnections(store, key).workerDevice());
    }

    void check(Lease lease) {
        checked(lease, true, current -> null);
    }

    byte[] source(Lease lease) {
        return checked(lease, true, current -> new VaultCollection(store, limits).read(current.entry));
    }

    Optional<List<RemarkableImages.Picture>> images(Lease lease, List<RemarkableImages.Link> links) {
        if (lease.folder || lease.revision != null || lease.pending != null) throw stale();
        if (links.isEmpty()) return Optional.of(List.of());
        return checked(lease, true, current ->
                RemarkableImages.capture(store, limits, current.scope, current.entry, links, List.of()));
    }

    /** Resolve only links proven to be in a pristine local export, under the same active selection and lease. */
    Optional<List<RemarkableImages.Picture>> missingImages(Lease lease, RemarkableUpgrade.Original original) {
        if (lease.folder || lease.revision == null || lease.pending != null || lease.dirty || !lease.equals(original.lease))
            throw stale();
        return checked(lease, true, current -> {
            if (current.state.has("presentationVersion") || !original.author.equals(uuid(current.state.get("base")))
                    || !original.previous.equals(RemarkableImages.tracked(current.state))
                    || !RemarkableImages.current(store, current.scope, lease.note.entry(), original.previous))
                throw stale();
            return RemarkableImages.capture(store, limits, current.scope, current.entry, original.missing, List.of());
        });
    }

    /** Both the durable work row and the decoded common copy must authorize the same local files. */
    Optional<List<RemarkableImages.Picture>> changedImages(Lease lease, List<RemarkableImages.Link> links,
            List<RemarkableImages.Dependency> previous) {
        if (lease.folder || lease.revision == null || lease.pending != null) throw stale();
        if (previous.isEmpty()) return Optional.empty();
        return checked(lease, true, current -> {
            if (!RemarkableImages.sameFiles(RemarkableImages.tracked(current.state), previous)) return Optional.empty();
            return RemarkableImages.recapture(store, limits, current.scope, current.entry, links, previous);
        });
    }

    Optional<RemarkableCopy> baseline(Lease lease) {
        return checked(lease, false, current -> current.state.hasNonNull("base")
                ? Optional.of(RemarkableCopy.load(store, uuid(current.state.get("base")), lease.note)) : Optional.empty());
    }

    /** Carry only the first unfinished check. This cannot advance a baseline or authorize publication. */
    void deferMove(Lease lease, RemarkableMove.Cursor next) {
        if (!lease.folder || lease.pending != null || lease.revision == null) throw stale();
        checked(lease, true, current -> {
            current.state.set("moveCursor", MAPPER.valueToTree(next));
            current.state.remove(List.of("problem", "problemTag", "problemRevision"));
            finish(current);
            return null;
        });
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

    /** Preserve a clean merge locally before attempting its conditional publication. */
    Lease merged(Lease lease, String observedRevision, byte[] merged) {
        if (lease.pending != null || lease.revision == null || lease.folder && merged != null) throw stale();
        RemarkableCloud.digest(observedRevision);
        return checked(lease, true, current -> {
            if (current.state.has("receipt") || current.state.has("variant")) throw stale();
            var entry = current.entry;
            if (merged != null) {
                var vault = new VaultCollection(store, limits);
                entry = vault.put(VaultCollection.path(entry), vault.tag(entry), false, merged);
            }
            return new Lease(lease.note, lease.account, lease.job, lease.token, etag(entry), observedRevision,
                    lease.folder, true, null, null);
        });
    }

    record Moved(Lease lease, Location location) {}

    static final class MoveOutsideSelection extends RuntimeException {}

    /** Let the vault validate bindings and paths, including every descendant of a moved directory. */
    Moved relocate(Lease lease, UUID destination, Place observed) {
        if (lease.pending != null || lease.revision == null || lease.note.entry().equals(VaultIndex.ROOT)) throw stale();
        return checked(lease, true, current -> {
            if (current.state.has("receipt") || current.state.has("variant")) throw stale();
            var index = new VaultIndex(store);
            var vault = new VaultCollection(store, limits);
            var scope = new RemarkableSelection(store, limits, new RemarkableConnections(store, key).workerBinding());
            var directory = index.get(destination);
            if (!VaultCollection.folder(directory) || !scope.activeForWork(directory)) throw stale();
            var parent = new RemarkableState(store, TYPE, key(lease.account, scope.collection(), destination)).read();
            if (!observed.parent().toString().equals(parent.path("document").textValue())
                    || !parent.hasNonNull("revision") || parent.has("receipt") || parent.has("problem"))
                throw stale();
            var subtree = index.subtree(lease.note.entry());
            // Refuse to move unselected siblings, assets or an excluded subtree along with a folder.
            if (!subtree.stream().allMatch(scope::active)) throw new RemarkableMove.ExcludedChild();
            var prior = VaultCollection.path(current.entry);
            var path = VaultCollection.path(directory);
            if (destination.equals(VaultIndex.ROOT)) {
                // A single selected note can live in a private, unselected local directory.
                var previous = MAPPER.convertValue(current.state.get("location"), Location.class);
                if (previous != null && observed.parent().equals(previous.remote().parent())) path = prior.parent();
            }
            var target = RemarkableNames.destination(index, vault, path, observed.title(), lease.folder,
                    lease.note.notebook(), lease.note.entry());
            var moved = vault.move(current.entry, target, vault.tag(current.entry));
            for (var member : subtree)
                if (!scope.active(index.get(VaultCollection.id(member)))) throw new MoveOutsideSelection();
            var name = lease.folder ? target.name() : NoteTitles.filenameTitle(target.name());
            var updated = new Lease(lease.note, lease.account, lease.job, lease.token, etag(moved), lease.revision,
                    lease.folder, true, null, null);
            return new Moved(updated, new Location(new Place(observed.parent(), name), observed));
        });
    }

    void publish(Lease lease, RemarkablePublication plan, RemarkableCopy candidate) {
        publish(lease, plan, candidate, null, null);
    }

    void publish(Lease lease, RemarkablePublication plan, RemarkableCopy candidate, Location location,
            RemarkableMove.Scope move) {
        publish(lease, plan, candidate, location, move, false);
    }

    void publish(Lease lease, RemarkablePublication plan, RemarkableCopy candidate, Location location,
            RemarkableMove.Scope move, boolean reformatted) {
        var receipt = plan.receipt();
        if (store.currentConnection() != null || lease.pending != null || lease.folder != (candidate == null)
                || (lease.folder && lease.revision != null) != (move != null)
                || !lease.target(receipt.target().root()).equals(receipt.target())
                || candidate != null && !candidate.matches(lease.note, receipt.itemHash(), receipt.manifest()))
            throw stale();
        try {
            plan.send(guard(lease, candidate, location, move, reformatted));
        } catch (RemarkableCloud.Failure failure) {
            // Only an explicit rejection settles a dispatched request without observation.
            switch (failure.problem) {
                case STALE, RECONNECT, RATE_LIMITED -> checked(lease, false, current -> {
                    if (current.state.has("receipt") && receipt.equals(receipt(current.state))) {
                        if (!lease.folder) RemarkableCopy.release(store, limits, lease.token, lease.note);
                        current.state.remove(List.of("receipt", "sentTag", "sentLocation", "sentImages", "sentPresentationVersion"));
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
    private Guard guard(Lease lease, RemarkableCopy candidate, Location location, RemarkableMove.Scope move, boolean reformatted) {
        return new Guard() {
            private boolean currentSource(Current current) {
                if (lease.restore == null) {
                    if (current.state.has("variant")) return false;
                } else if (!current.state.hasNonNull("base")
                        || !lease.restore.previousRevision.equals(current.state.path("revision").textValue())) return false;
                if (move != null && !move.stillSelected(current.scope)) throw stale();
                if (candidate == null) return true;
                if (!RemarkableImages.current(store, current.scope, lease.note.entry(), candidate.images())) throw stale();
                return candidate.matchesSource(current.entry);
            }
            private boolean valid(Target target) {
                return store.currentConnection() == null && lease.target(target.root()).equals(target);
            }
            @Override public boolean active(Target target) {
                return valid(target) && checked(lease, true, current -> !current.state.has("receipt")
                        && currentSource(current));
            }
            @Override public boolean sending(Receipt receipt) {
                return valid(receipt.target()) && checked(lease, true, current -> {
                    if (current.state.has("receipt") || !currentSource(current)) return false;
                    if (lease.restore != null && lease.restore.backup != null) {
                        retire(current.state, "previousTrash", lease.note);
                        var id = UUID.randomUUID();
                        lease.restore.backup.put(store, limits, id, lease.note);
                        current.state.put("previousTrash", id.toString());
                    }
                    if (candidate != null) {
                        candidate.put(store, limits, lease.token, lease.note);
                        // Exact reconstruction of a legacy first export proves origin even if this send fails.
                        if (reformatted) current.state.put("createdHere", true);
                        // An ordinary edit, restore or move can still contain an older projection.
                        int version = reformatted || !current.state.hasNonNull("base") ? RemarkableMarkup.PRESENTATION_VERSION
                                : current.state.path("presentationVersion").asInt(1);
                        current.state.put("sentPresentationVersion", version);
                    }
                    if (candidate != null && !candidate.images().isEmpty())
                        current.state.set("sentImages", MAPPER.valueToTree(candidate.images()));
                    current.state.set("receipt", MAPPER.valueToTree(receipt));
                    current.state.put("sentTag", lease.tag);
                    if (location != null) current.state.set("sentLocation", MAPPER.valueToTree(location));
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
                if (!lease.folder) {
                    // A new notebook belongs to Dagsverk only after its creation was observed.
                    if (receipt.target().revision() == null && !current.state.hasNonNull("base"))
                        current.state.put("createdHere", true);
                    // A pre-versioned receipt may have been sent by the previous server before restart.
                    int version = current.state.path("sentPresentationVersion").asInt(1);
                    current.state.remove("sentPresentationVersion");
                    current.state.put("presentationVersion", version);
                    // A confirmed restore can supersede a comparison. Until readback both inputs stay active.
                    if (current.state.hasNonNull("variant")) {
                        retire(current.state, "previousVariant", lease.note);
                        retire(current.state, "previousBase", lease.note);
                        current.state.set("previousVariant", current.state.remove("variant"));
                        current.state.set("previousBase", current.state.remove("base"));
                    }
                    replaceBase(current.state, receipt.target().operation(), lease.note);
                }
                current.state.put("acceptedTag", current.state.path("sentTag").textValue())
                        .put("revision", receipt.itemHash()).put("acceptedAt", store.now().toString());
                if (current.state.has("sentLocation")) current.state.set("location", current.state.remove("sentLocation"));
                if (current.state.has("sentImages")) current.state.set("images", current.state.remove("sentImages"));
                current.state.remove(List.of("receipt", "sentTag", "problem", "problemRevision", "problemTag"));
            } else {
                // No replay, automatic deletion or baseline advance for a missing or different remote item.
                current.state.put("problem", result.name());
            }
            finish(current);
            return result;
        });
    }

    private void retire(ObjectNode state, String field, Identity note) {
        if (state.hasNonNull(field)) RemarkableCopy.release(store, limits, uuid(state.remove(field)), note);
    }

    private void replaceBase(ObjectNode state, UUID id, Identity note) {
        retire(state, "base", note);
        state.remove("reviewedTag");
        state.put("base", id.toString());
        if (!state.has("presentationVersion")) state.put("presentationVersion", RemarkableMarkup.PRESENTATION_VERSION);
    }

    /** An identical projection needs neither a new cloud revision nor another private recovery copy. */
    void presented(Lease lease) {
        if (lease.folder || lease.dirty || lease.revision == null || lease.pending != null) throw stale();
        checked(lease, true, current -> {
            var state = current.state;
            if (state.has("receipt") || state.has("variant") || !lease.revision.equals(state.path("revision").textValue())
                    || !RemarkableImages.current(store, current.scope, lease.note.entry(), RemarkableImages.tracked(state)))
                throw stale();
            // Also remember a verified original export that already has the right appearance.
            state.put("presentationVersion", RemarkableMarkup.PRESENTATION_VERSION).put("createdHere", true);
            state.remove(List.of("problem", "problemRevision", "problemTag"));
            finish(current);
            return null;
        });
    }

    /** Atomically apply inbound Markdown through the canonical writer and retain the accepted native version. */
    void accept(Lease lease, String revision, RemarkableCopy copy, byte[] inbound) {
        accept(lease, revision, copy, inbound, null);
    }

    void accept(Lease lease, String revision, RemarkableCopy copy, byte[] inbound, Location location) {
        if (lease.folder || lease.pending != null || !copy.matches(lease.note, revision, null)) throw stale();
        RemarkableCloud.digest(revision);
        checked(lease, true, current -> {
            if (current.state.has("receipt") || current.state.has("variant")) throw stale();
            var vault = new VaultCollection(store, limits);
            var entry = current.entry;
            if (inbound != null) entry = vault.put(VaultCollection.path(entry), vault.tag(entry), false, inbound);
            if (!copy.matchesSource(entry) || !RemarkableImages.current(store, current.scope, lease.note.entry(), copy.images())) throw stale();
            replaceBase(current.state, lease.token, lease.note);
            copy.put(store, limits, lease.token, lease.note);
            // A peer can insert or remove a paragraph above a linked image without changing its file.
            if (!copy.images().isEmpty()) current.state.set("images", MAPPER.valueToTree(copy.images()));
            current.state.put("acceptedTag", etag(entry)).put("revision", revision).put("acceptedAt", store.now().toString());
            if (location != null) current.state.set("location", MAPPER.valueToTree(location));
            current.state.remove(List.of("problem", "problemRevision", "problemTag"));
            finish(current);
            return null;
        });
    }

    void acknowledgeFolder(Lease lease, String revision, Location location) {
        if (!lease.folder || lease.pending != null || lease.revision == null) throw stale();
        RemarkableCloud.digest(revision);
        checked(lease, true, current -> {
            if (current.state.has("receipt")) throw stale();
            current.state.set("location", MAPPER.valueToTree(location));
            current.state.put("acceptedTag", lease.tag).put("revision", revision).put("acceptedAt", store.now().toString());
            current.state.remove(List.of("problem", "problemRevision", "problemTag"));
            finish(current);
            return null;
        });
    }

    void review(Lease lease, String reason, String revision, RemarkableCopy variant) {
        if (lease.pending != null || !reason.matches("[A-Z_]{1,48}")) throw stale();
        if (revision != null) RemarkableCloud.digest(revision);
        checked(lease, true, current -> {
            if (current.state.has("receipt") || current.state.has("variant")) throw stale();
            if (variant != null) {
                variant.put(store, limits, lease.token, lease.note);
                current.state.put("variant", lease.token.toString());
            }
            var tag = variant == null ? lease.tag
                    : RemarkableImages.reviewTag(store, current.scope, current.entry, current.state);
            current.state.remove("reviewedTag");
            current.state.put("problem", reason).put("problemTag", tag).put("problemRevision", revision);
            finish(current);
            return null;
        });
    }
}
