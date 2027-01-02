package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.RemarkableCloud.*;
import static net.resheim.timekeeper.server.RemarkableInventory.*;
import static net.resheim.timekeeper.server.RemarkablePublication.*;

import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import net.resheim.timekeeper.server.RemarkableSelection.Item;
import net.resheim.timekeeper.server.RemarkableWork.Lease;

/** One bounded reconciliation pass against the owner's selected cloud account. */
final class RemarkableSync {
    private static final int LIMIT = 50;
    private final RemarkableWork work;
    private final PublicationExchange exchange;

    RemarkableSync(RemarkableWork work, PublicationExchange exchange) {
        this.work = work;
        this.exchange = exchange;
    }

    record Result(int accepted, int unchanged, int review, int deferred) {}
    record Batch(Result counts, UUID resumeEntry) {
        @Override public String toString() { return counts.toString(); }
    }
    private enum Action { ACCEPTED, REVIEW, DEFER }

    Result run(String owner) {
        return run(owner, null).counts();
    }

    Batch run(String owner, UUID resumeEntry) {
        return run(work.plan(owner), resumeEntry);
    }

    Batch run(RemarkableInventory inventory, UUID resumeEntry) {
        if (inventory.items().isEmpty()) return new Batch(new Result(0, 0, inventory.deleted().size(), 0), null);
        var cloud = connect(exchange, work.device(inventory));
        return new Pass(inventory, cloud).run(resumeEntry);
    }

    private final class Pass {
        private final RemarkableInventory inventory;
        private final RemarkableCloud cloud;
        private RemarkableMove.Scope moves;
        private final Map<UUID, UUID> folders = new HashMap<>();
        private RemarkableLibrary library;
        private boolean finished;
        private boolean dispatched;
        private boolean recheckFolders;
        private UUID unfinishedMove;

        Pass(RemarkableInventory inventory, RemarkableCloud cloud) {
            this.inventory = inventory;
            this.cloud = cloud;
            library = RemarkableLibrary.open(cloud);
            library.publisher();
        }

        Batch run(UUID resumeEntry) {
            int started = 0, accepted = 0, unchanged = 0, review = inventory.deleted().size(), deferred = 0;
            long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
            // A removed entry restarts the scan. Always revalidate ancestors against this pass's cloud root.
            boolean beforeResume = resumeEntry != null && inventory.items().stream().anyMatch(i -> resumeEntry.equals(i.local()));
            UUID next = null;
            for (var item : inventory.items()) {
                if (item.local().equals(resumeEntry)) beforeResume = false;
                UUID parent = item.parent() == null ? null : folders.get(item.parent());
                // The ancestor already requires review or another pass. Its children cannot progress independently.
                if (item.parent() != null && parent == null) continue;
                var desired = new Place(parent, item.title());
                var known = inventory.known().get(item.local());
                if (known != null) {
                    if (known.held(item, revision(known.remote()))) {
                        review++;
                        continue;
                    }
                    if (known.current(item, revision(known.remote()), desired)) {
                        if (item.folder()) folders.put(item.local(), known.remote());
                        unchanged++;
                        continue;
                    }
                }
                if (beforeResume) {
                    // Revisiting retryable failures here could consume every slot again.
                    if (known != null && known.problem() != null && !known.pending() && item.tag().equals(known.problemTag())) review++;
                    else deferred++;
                    continue;
                }
                if (started >= LIMIT || System.nanoTime() - deadline >= 0) {
                    if (next == null) next = item.local();
                    deferred++;
                    continue;
                }
                // A newer live version still belongs in the open comparison. Do not take a lease and
                // invalidate its validator on every scan. Only an actual removal changes the action.
                if (known != null && known.conflict() && !known.pending() && !removed(known.remote())) {
                    started++;
                    review++;
                    continue;
                }
                var claim = work.claim(inventory, item);
                if (claim.isEmpty()) {
                    deferred++;
                    continue;
                }
                started++;
                var lease = claim.get();
                switch (attempt(lease, known, desired)) {
                    case ACCEPTED -> {
                        accepted++;
                        if (item.folder() && (item.parent() == null || folders.containsKey(item.parent())))
                            folders.put(item.local(), lease.note().notebook());
                    }
                    case REVIEW -> review++;
                    case DEFER -> deferred++;
                }
            }
            if (recheckFolders) {
                deferred = Math.max(1, deferred);
                next = null;
            } else if (next == null) {
                // An earlier held rename can use the entire header budget again on every pass.
                next = unfinishedMove;
            }
            return new Batch(new Result(accepted, unchanged, review, deferred), next);
        }

        /** A peer may have moved an ancestor between our conditional write and the fresh observation. */
        private void refresh(String expectedRoot) {
            var previous = library;
            library = RemarkableLibrary.open(cloud);
            library.publisher();
            if (library.root().hash().equals(expectedRoot)) return;
            // The inventory is parent-first. Forget the whole affected branch, even unchanged subfolders.
            for (var item : inventory.items()) {
                var remote = folders.get(item.local());
                if (remote == null) continue;
                var id = remote.toString();
                if (item.parent() != null && !folders.containsKey(item.parent())
                        || !previous.entries().get(id).equals(library.entries().get(id))) {
                    folders.remove(item.local());
                    recheckFolders = true;
                }
            }
        }

        private String revision(UUID remote) {
            var entry = library.entries().get(remote.toString());
            return entry == null ? null : entry.hash();
        }

        private boolean removed(UUID id) {
            if (revision(id) == null) return true;
            try {
                var item = library.metadata(id);
                return "DocumentType".equals(item.type()) && (item.deleted() || "trash".equals(item.parent()));
            } catch (Failure failure) {
                if (failure.problem == Problem.INCOMPLETE || failure.problem == Problem.UNSUPPORTED
                        || failure.problem == Problem.UNSAFE) return false;
                throw failure;
            }
        }

        private Action attempt(Lease lease, Known known, Place desired) {
            finished = false;
            dispatched = false;
            try {
                if (lease.pending() != null) {
                    var action = reconcile(lease);
                    if (action == Action.ACCEPTED && lease.folder()) {
                        var saved = lease.sentLocation();
                        if (saved == null || !desired.equals(saved.local())) return Action.DEFER;
                    }
                    return action;
                }
                if (lease.revision() == null) return create(lease, desired);
                return update(lease, known, desired);
            } catch (Failure failure) {
                if (dispatched || lease.pending() != null) throw failure;
                return switch (failure.problem) {
                    case UNSAFE, INCOMPLETE, UNSUPPORTED -> review(lease, failure.problem.name(), null);
                    case STALE -> {
                        refresh(library.root().hash());
                        yield Action.DEFER;
                    }
                    default -> throw failure;
                };
            } catch (RemarkableWork.MoveOutsideSelection moved) {
                return review(lease, "MOVED", null);
            } catch (RemarkableMove.ExcludedChild excluded) {
                return review(lease, "EXCLUDED_CHILD", null);
            } catch (RemarkableIllustrations.InvalidAttachment invalid) {
                return review(lease, "ATTACHMENT", null);
            } catch (IOException | RemarkableSource.Conflict invalid) {
                return review(lease, "UNSUPPORTED", null);
            } catch (ApiFailure failure) {
                if (failure.status == 412 || failure.status == 404) return Action.DEFER;
                if (failure.status == 507 || failure.status == 413) return review(lease, "QUOTA", null);
                if (failure.status == 422 || failure.status == 409) return review(lease, "UNSUPPORTED", null);
                throw failure;
            } finally {
                if (!finished) {
                    try { work.release(lease); }
                    catch (ApiFailure fenced) {
                        // A revoked or expired claim is abandoned. Never release another worker's lease.
                        if (fenced.status >= 500) throw fenced;
                    }
                }
            }
        }

        private Action review(Lease lease, String reason, RemarkableCopy variant) {
            var current = inventory.known().get(lease.note().entry());
            if (current != null && current.conflict()) return Action.REVIEW;
            work.review(lease, reason, revision(lease.note().notebook()), variant);
            finished = true;
            return Action.REVIEW;
        }

        private Action reconcile(Lease lease) {
            var outcome = work.reconcile(lease, library);
            finished = true;
            return outcome == Outcome.CONFIRMED ? Action.ACCEPTED : Action.REVIEW;
        }

        private Action publish(Lease lease, RemarkablePublication proposal, RemarkableCopy copy, Location location) {
            return publish(lease, proposal, copy, location, false);
        }

        private Action publish(Lease lease, RemarkablePublication proposal, RemarkableCopy copy, Location location,
                boolean reformatted) {
            work.publish(lease, proposal, copy, location, lease.folder() && lease.revision() != null ? moves() : null,
                    reformatted);
            dispatched = true;
            refresh(proposal.receipt().rootHash());
            return reconcile(lease);
        }

        private Action create(Lease lease, Place desired) throws IOException {
            if (revision(lease.note().notebook()) != null) return review(lease, "IDENTITY", null);
            var target = lease.target(library.root());
            if (lease.folder()) {
                var proposal = folder(library, target, desired.parent(), desired.title(), System.currentTimeMillis());
                return publish(lease, proposal, null, Location.same(desired));
            }
            byte[] source = work.source(lease);
            var attachments = work.images(lease, RemarkableImages.references(lease.note(), source));
            // A missing or ambiguous file can become available without a change to the note's own tag.
            if (attachments.isEmpty()) return review(lease, "ATTACHMENT", null);
            var drawing = RemarkableIllustrations.create(lease.note(), UUID.randomUUID(), lease.token(), desired.parent(),
                    desired.title(), System.currentTimeMillis(), source, attachments.get());
            var book = drawing.notebook();
            var proposal = notebook(library, target, book).orElseThrow(() -> new Failure(Problem.UNSAFE));
            var copy = RemarkableCopy.prepare(lease.note(), source, book, RemarkablePanels.EMPTY, drawing.figures());
            return publish(lease, proposal, copy, Location.same(desired));
        }

        /** A destination may occur later in local sort order. Accept only its fully confirmed ancestor chain. */
        private Map<UUID, UUID> destinations() {
            var mapped = new HashMap<>(folders);
            for (var item : inventory.items()) {
                if (!item.folder() || mapped.containsKey(item.local())) continue;
                UUID parent = mapped.get(item.parent());
                var known = inventory.known().get(item.local());
                if (parent != null && known != null && known.current(item, revision(known.remote()), new Place(parent, item.title())))
                    mapped.put(item.local(), known.remote());
            }
            return mapped;
        }

        private record Routing(Location location, UUID inbound, RemarkableMove outbound) {}

        private RemarkableMove.Scope moves() {
            if (moves == null) moves = new RemarkableMove.Scope(inventory);
            return moves;
        }

        private Routing route(Location previous, Place desired, Place observed) {
            if (previous == null) return null;
            if (desired.equals(observed)) return new Routing(Location.same(desired), null, null);
            boolean local = !desired.equals(previous.local());
            boolean remote = !observed.equals(previous.remote());
            if (!local && !remote) return new Routing(previous, null, null);
            if (local && remote || desired.parent() == null || observed.parent() == null) return null;
            var mapped = destinations();
            if (!mapped.containsValue(desired.parent())) return null;
            if (local) {
                // A disambiguating local suffix does not rename the tablet notebook on a parent-only move.
                var title = desired.title().equals(previous.local().title()) ? observed.title() : desired.title();
                var checked = moves().sourcePath(observed.parent(), mapped.values(), library);
                var move = new RemarkableMove(mapped.get(VaultIndex.ROOT), checked,
                        desired.parent(), title, System.currentTimeMillis());
                return new Routing(new Location(desired, new Place(desired.parent(), title)), null, move);
            }
            if (!mapped.containsValue(observed.parent())) return null;
            var destination = mapped.entrySet().stream().filter(item -> item.getValue().equals(observed.parent()))
                    .map(Map.Entry::getKey).findFirst().orElseThrow();
            return new Routing(new Location(desired, observed), destination, null);
        }

        private RemarkableWork.Moved apply(Lease lease, Routing route) {
            if (route.inbound() == null) return new RemarkableWork.Moved(lease, route.location());
            library.checkCurrent();
            return work.relocate(lease, route.inbound(), route.location().remote());
        }

        private Optional<List<RemarkableImages.Picture>> changedImages(Lease lease, RemarkableCopy.Contents copy,
                byte[] local) throws IOException {
            var prior = RemarkableImages.dependencies(lease.note(), copy.typed(copy.source()), copy.figures());
            var links = RemarkableImages.references(lease.note(), copy.typed(local));
            return work.changedImages(lease, links, prior);
        }

        private static boolean onlyMetadataChanged(RemarkableNotebook prior, RemarkableNotebook current) {
            String metadata = prior.document() + ".metadata";
            return prior.memberNames().equals(current.memberNames()) && current.memberNames().stream()
                    .allMatch(name -> name.equals(metadata) || current.member(name).equals(prior.member(name)));
        }

        /** Only a selected note with an accepted, owner-bound native baseline can return under its original UUID. */
        private Action restore(Lease lease, Known known, Place desired, String observed) throws IOException {
            String reason = observed == null ? "MISSING" : "DELETE_REVIEW";
            if (lease.folder() || known.location() == null || desired.parent() == null) return review(lease, reason, null);
            var note = lease.note();
            var base = work.baseline(lease).orElseThrow(ApiFailure::conflict).open();
            var local = work.source(lease);
            var remote = base.notebook();
            RemarkableCopy backup = null;
            if (observed == null) {
                library.confirmAbsent(note.notebook(), lease.revision());
            } else {
                remote = library.download(note.notebook(), observed);
                if (onlyMetadataChanged(base.notebook(), remote)) {
                    base = new RemarkableCopy.Contents(base.source(), remote, base.baseline(), base.previews(), base.figures());
                } else {
                    // Keep the peer's last edits in private recovery storage before replacing its text.
                    backup = RemarkableCopy.variant(note, local, remote);
                    var incoming = RemarkableReview.rebase(note, base, local, remote);
                    if (incoming == null) return review(lease, reason, null);
                    base = incoming.copy();
                }
            }
            var panels = RemarkablePanels.render(remote, base.figures());
            if (!panels.links().equals(base.previews())) return review(lease, reason, null);
            var figures = base.figures();
            RemarkableIllustrations.Refresh graphics = null;
            if (!Arrays.equals(base.source(), local) || known.imageChanged()) {
                List<RemarkableImages.Picture> images = List.of();
                if (known.imageChanged()) {
                    var captured = changedImages(lease, base, local);
                    if (captured.isEmpty()) return review(lease, "ATTACHMENT", null);
                    images = captured.get();
                }
                var merge = RemarkableMerge.compare(note, base, local, remote, lease.token(), panels, images,
                        known.createdHere());
                if (merge.issue() == RemarkableMerge.Issue.STRUCTURE && images.isEmpty())
                    merge = RemarkableMerge.reviewed(note, base, local, remote, lease.token(), panels, known.createdHere());
                if (merge.issue() != RemarkableMerge.Issue.NONE || merge.localEdit() != null)
                    return review(lease, reason, null);
                if (merge.cloudEdit() != null) remote = merge.cloudEdit();
                graphics = merge.graphics();
                if (graphics != null) figures = graphics.proposal().figures();
            }
            var previous = known.location();
            var title = desired.title().equals(previous.local().title()) ? previous.remote().title() : desired.title();
            var destination = new RemarkableMove(folders.get(VaultIndex.ROOT), Set.copyOf(folders.values()),
                    desired.parent(), title, System.currentTimeMillis());
            var ready = lease.restoring(observed, backup);
            var restored = RemarkablePublication.restore(library, ready.target(library.root()), remote, destination, graphics);
            var candidate = RemarkableCopy.prepare(note, local, restored.notebook(), panels, figures);
            return publish(ready, restored.plan(), candidate, new Location(desired, new Place(desired.parent(), title)));
        }

        private Action update(Lease lease, Known known, Place desired) throws IOException {
            var document = lease.note().notebook();
            if (revision(document) == null) return restore(lease, known, desired, null);
            var metadata = library.metadata(document);
            if (!(lease.folder() ? "CollectionType" : "DocumentType").equals(metadata.type()))
                return review(lease, "UNSUPPORTED", null);
            if (metadata.deleted() || "trash".equals(metadata.parent())) {
                if (!"trash".equals(metadata.parent()) && !metadata.parent().isEmpty()
                        && (known.location() == null || !metadata.parent().equals(String.valueOf(known.location().remote().parent()))))
                    return review(lease, "MOVED", null);
                return restore(lease, known, desired, metadata.revision());
            }
            if (known.conflict()) return Action.REVIEW;
            var route = route(known.location(), desired, Place.of(metadata));
            if (route == null) return review(lease, "MOVED", null);
            if (lease.folder()) {
                if (route.outbound() != null) {
                    var next = moves().checkFolderMove(document, library, () -> work.check(lease));
                    if (next.isPresent()) {
                        work.deferMove(lease, next.get());
                        if (unfinishedMove == null) unfinishedMove = lease.note().entry();
                        finished = true;
                        return Action.DEFER;
                    }
                    var ready = work.merged(lease, metadata.revision(), null);
                    var rename = move(library, ready.target(library.root()), route.outbound())
                            .orElseThrow(() -> new Failure(Problem.STALE));
                    return publish(ready, rename, null, route.location());
                }
                library.checkCurrent();
                var moved = apply(lease, route);
                work.acknowledgeFolder(moved.lease(), metadata.revision(), moved.location());
                finished = true;
                return Action.ACCEPTED;
            }

            var copy = work.baseline(lease).orElseThrow(ApiFailure::conflict).open();
            byte[] local = work.source(lease);
            var remote = library.download(document, metadata.revision());
            if (known.originalBase() != null && metadata.revision().equals(lease.revision())
                    && route.inbound() == null && route.outbound() == null && Location.same(desired).equals(known.location())) {
                var replacement = RemarkableUpgrade.prepare(work, lease, known, desired, copy, local, remote);
                if (replacement.isPresent()) {
                    var upgrade = replacement.get();
                    var drawing = upgrade.proposal;
                    if (drawing.notebook() == remote) return keepPresentation(lease);
                    var candidate = RemarkableCopy.prepare(lease.note(), local, drawing.notebook(),
                            RemarkablePanels.EMPTY, drawing.figures());
                    var ready = work.merged(lease, metadata.revision(), null);
                    return publish(ready, RemarkablePublication.upgrade(library, upgrade), candidate, route.location(), true);
                }
            }
            List<RemarkableImages.Picture> attachments = List.of();
            RemarkablePanels panels;
            try {
                if (known.imageChanged()) {
                    attachments = changedImages(lease, copy, local)
                            .orElseThrow(() -> new IOException("Changed attachment identity"));
                }
                panels = RemarkablePanels.render(remote, copy.figures());
            } catch (IOException unsupported) {
                return review(lease, "LAYOUT", RemarkableCopy.variant(lease.note(), local, remote));
            }
            // Reconcile real edits first. A later pass can then refresh the exact, accepted common source.
            if (known.needsPresentation() && known.originalBase() == null && known.problem() == null
                    && !lease.dirty() && !known.imageChanged() && metadata.revision().equals(lease.revision())
                    && route.inbound() == null && route.outbound() == null && Arrays.equals(local, copy.source())
                    && panels.links().equals(copy.previews()) && RemarkableMerge.sameMembers(copy.notebook(), remote))
                return refreshPresentation(lease, copy, remote, panels, route.location());
            // A decision only authorizes the two exact versions the owner reviewed.
            boolean reviewed = lease.tag().equals(known.reviewedTag()) && metadata.revision().equals(lease.revision())
                    && !known.imageChanged();
            var merge = reviewed
                    ? RemarkableMerge.reviewed(lease.note(), copy, local, remote, lease.token(), panels, known.createdHere())
                    : RemarkableMerge.compare(lease.note(), copy, local, remote, lease.token(), panels, attachments,
                            known.createdHere());
            if (merge.issue() != RemarkableMerge.Issue.NONE)
                return review(lease, merge.issue().name(), RemarkableCopy.variant(lease.note(), local, remote));

            var figures = merge.graphics() == null ? copy.figures() : merge.graphics().proposal().figures();
            byte[] inbound = merge.localEdit();
            byte[] common = inbound == null ? local : inbound;
            if (merge.cloudEdit() == null && route.outbound() == null) {
                var next = RemarkableCopy.prepare(lease.note(), common, remote, panels, figures);
                library.checkCurrent();
                var moved = apply(lease, route);
                work.accept(moved.lease(), metadata.revision(), next, inbound, moved.location());
                finished = true;
                return Action.ACCEPTED;
            }

            // Do not install changed references separately from their PNGs while an outbound move or edit is pending.
            if (!panels.links().equals(copy.previews()))
                return review(lease, "LAYOUT", RemarkableCopy.variant(lease.note(), local, remote));
            library.checkCurrent();
            var moved = apply(lease, route);
            var ready = work.merged(moved.lease(), metadata.revision(), inbound);
            var next = merge.cloudEdit() == null ? remote : merge.cloudEdit();
            RemarkablePublication proposal;
            if (route.outbound() != null) {
                var renamed = relocate(library, ready.target(library.root()), next, route.outbound(), merge.graphics());
                proposal = renamed.plan();
                next = renamed.notebook();
            } else {
                proposal = notebook(library, ready.target(library.root()), next, merge.graphics())
                        .orElseThrow(() -> new Failure(Problem.UNSAFE));
            }
            var candidate = RemarkableCopy.prepare(lease.note(), common, next, panels, figures);
            return publish(ready, proposal, candidate, moved.location());
        }

        private Action refreshPresentation(Lease lease, RemarkableCopy.Contents copy, RemarkableNotebook remote,
                RemarkablePanels panels, Location location) throws IOException {
            // A formatting rule cannot authorize reflow underneath ink or a placed picture.
            var page = remote.pages().getFirst();
            if (copy.inkOnly() || RemarkableMerge.graphics(page)
                    || copy.baseline().paragraphs().stream().anyMatch(span -> !page.id().equals(span.anchor().page())))
                return keepPresentation(lease);
            var next = RemarkableTextEdit.typeset(lease.note(), remote, copy.typed(copy.source()), lease.token(), true);
            if (next == remote) return keepPresentation(lease);
            var candidate = RemarkableCopy.prepare(lease.note(), copy.source(), next, panels, copy.figures());
            var proposal = notebook(library, lease.target(library.root()), next)
                    .orElseThrow(() -> new Failure(Problem.UNSAFE));
            return publish(lease, proposal, candidate, location, true);
        }

        private Action keepPresentation(Lease lease) {
            library.checkCurrent();
            work.presented(lease);
            finished = true;
            return Action.ACCEPTED;
        }
    }
}
