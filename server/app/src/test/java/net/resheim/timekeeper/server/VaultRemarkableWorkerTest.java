package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.JsonValues.*;
import static net.resheim.timekeeper.server.RemarkableCloud.*;
import static net.resheim.timekeeper.server.RemarkablePublication.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import net.resheim.timekeeper.server.RemarkableWork.Lease;

@QuarkusTest @TestProfile(VaultRemarkableHttpTest.Profile.class)
class VaultRemarkableWorkerTest {
    private static final Optional<String> KEY = Optional.of(Base64.getEncoder().encodeToString(new byte[32]));
    private static final byte[] SOURCE = "\uFEFF---\r\nkeep: yes\r\n---\r\n- [ ] Check\r\nFørste 🐦".getBytes(UTF_8);
    @Inject ServerStore store;
    @Inject VaultLimits limits;

    private class Fixture {
        final String owner = UUID.randomUUID().toString();
        final RemarkableWork work = new RemarkableWork(store, limits, KEY);
        final RemarkableConnections auth = new RemarkableConnections(store, KEY);
        final VaultCollection vault = new VaultCollection(store, limits);
        final RemarkablePublicationTest.Service service = new RemarkablePublicationTest.Service() {
            @Override public Reply send(Request request) throws IOException {
                assertNull(store.currentConnection(), "Cloud I/O held the owner lock");
                return super.send(request);
            }
        };
        final UUID folder, note, parent;

        Fixture() {
            pairAgain();
            var ids = store.transaction(owner, () -> {
                vault.initialize();
                var root = new VaultPath("Studio");
                return new UUID[] {VaultCollection.id(vault.mkdir(root)),
                        VaultCollection.id(vault.put(root.resolve("Check.md"), null, true, SOURCE))};
            });
            folder = ids[0];
            note = ids[1];
            select(false, false);
            var directory = work.claim(owner, folder).orElseThrow();
            parent = directory.note().notebook();
            var base = open(directory);
            work.publish(directory, folder(base, directory.target(base.root()), null, "Dagsverk", 1), null);
            assertEquals(Outcome.CONFIRMED, work.reconcile(directory, open(directory)));
        }

        void pairAgain() {
            var device = pair(service, "abcdefgh");
            store.transaction(owner, () -> auth.paired(auth.begin(auth.status().etag(), true), device));
        }

        void select(boolean pause, boolean exclude) {
            store.transaction(owner, () -> {
                var scope = new RemarkableSelection(store, limits, auth.binding());
                var rules = object().put("paused", pause);
                rules.putArray("included").add(folder.toString());
                var excluded = rules.putArray("excluded");
                if (exclude) excluded.add(note.toString());
                return scope.save(scope.page(null, null, null, 0, 20).etag(), rules);
            });
        }

        Lease claim() { return work.claim(owner, note).orElseThrow(); }
        RemarkableLibrary open(Lease lease) { return RemarkableLibrary.open(connect(service, work.device(lease))); }

        void write(byte[] content) {
            store.transaction(owner, () -> {
                var entry = vault.get(note);
                return vault.put(VaultCollection.path(entry), vault.tag(entry), false, content);
            });
        }

        RemarkableNotebook proposal(Lease lease) throws IOException {
            return RemarkableNewNotebook.create(lease.note(), UUID.randomUUID(), lease.token(), parent, "Check", 2,
                    work.source(lease));
        }

        void send(Lease lease) throws IOException {
            var book = proposal(lease);
            var copy = RemarkableCopy.prepare(lease.note(), work.source(lease), book);
            var base = open(lease);
            var plan = notebook(base, lease.target(base.root()), book).orElseThrow();
            work.publish(lease, plan, copy);
        }

        long retained() {
            return store.transaction(owner, () -> {
                var state = new VaultState(store, limits).get();
                var usage = new VaultStorage(store, limits).get();
                long sum = 0;
                for (var category : usage.path("categories")) sum += category.path("bytes").asLong();
                assertEquals(sum, state.path("totalBytes").asLong());
                return state.path("nativeBytes").asLong();
            });
        }

        void expire(Lease lease) {
            store.transaction(owner, () -> {
                var row = new RemarkableState(store, RemarkableWork.TYPE, lease.job());
                row.save(row.read().put("until", store.now().minusSeconds(1).toString()));
                return null;
            });
        }
    }

    @Test void twoReplicasRecoverTheAcceptedVersionAfterLostResponseAndKeepConcurrentWork() throws Exception {
        var f = new Fixture();
        var other = new RemarkableWork(store, limits, KEY);
        var first = CompletableFuture.supplyAsync(() -> f.work.claim(f.owner, f.note));
        var second = other.claim(f.owner, f.note);
        var result = first.get(20, TimeUnit.SECONDS);
        assertNotEquals(result.isPresent(), second.isPresent());
        var lease = result.orElseGet(second::orElseThrow);
        assertTrue(lease.dirty());
        f.service.lose = true;
        assertEquals(Problem.UNCERTAIN, assertThrows(Failure.class, () -> f.send(lease)).problem);
        assertTrue(f.retained() > SOURCE.length);
        var newer = "A newer local edit".getBytes(UTF_8);
        f.write(newer);
        assertTrue(other.claim(f.owner, f.note).isEmpty());
        f.expire(lease);
        var recovered = other.claim(f.owner, f.note).orElseThrow();
        assertNotEquals(lease.token(), recovered.token());
        assertEquals(lease.token(), recovered.pending().target().operation());
        assertThrows(ApiFailure.class, () -> f.work.device(lease));
        assertThrows(ApiFailure.class, () -> recovered.target(recovered.pending().target().root()));
        var uploads = f.service.puts.size();
        assertEquals(Outcome.CONFIRMED, other.reconcile(recovered, f.open(recovered)));
        var after = f.claim();
        assertNull(after.pending());
        assertEquals(lease.note(), after.note());
        assertTrue(after.dirty());
        assertArrayEquals(newer, other.source(after));
        var retained = other.baseline(after).orElseThrow().open();
        assertArrayEquals(SOURCE, retained.source());
        assertEquals(lease.note(), retained.baseline().identity());
        assertEquals(uploads, f.service.puts.size());
        assertEquals(1, store.transaction(f.owner, () -> store.list(RemarkableCopy.TYPE).size()));
        assertTrue(store.transaction(UUID.randomUUID().toString(), () -> store.list(RemarkableCopy.TYPE).isEmpty()));
    }

    @Test void changedScopeAndConnectionFenceWorkersButKeepAlreadySentOutcomes() throws Exception {
        var f = new Fixture();
        var lease = f.claim();
        f.send(lease);
        store.transaction(f.owner, () -> f.auth.disconnect(f.auth.status().etag()));
        assertThrows(ApiFailure.class, () -> f.work.device(lease));
        f.pairAgain();
        var next = f.claim();
        assertEquals(lease.note(), next.note());
        assertNotNull(next.pending());
        assertThrows(ApiFailure.class, () -> f.work.release(lease));
        f.select(true, false);
        assertTrue(f.work.claim(f.owner, f.note).isEmpty());
        assertThrows(ApiFailure.class, () -> f.work.device(next));
        f.select(false, true);
        assertTrue(f.work.claim(f.owner, f.note).isEmpty());
        f.select(false, false);
        var current = f.claim();
        assertEquals(Outcome.CONFIRMED, f.work.reconcile(current, f.open(current)));
        var accepted = f.claim();
        assertFalse(accepted.dirty());
        store.transaction(f.owner, () -> {
            var entry = f.vault.get(f.note);
            return f.vault.move(entry, new VaultPath("Outside.md"), f.vault.tag(entry));
        });
        assertThrows(ApiFailure.class, () -> f.work.source(accepted));
        assertTrue(f.work.claim(f.owner, f.note).isEmpty());
        assertTrue(f.retained() > SOURCE.length);
    }

    @Test void disablingAnAccountFencesBothActiveAndNewReplicas() {
        var f = new Fixture();
        var lease = f.claim();
        store.transaction(f.owner, () -> store.update(
                "UPDATE tk_account SET state='DISABLED',username=?,password_hash='fixture' WHERE owner_id=?",
                "disabled-" + f.owner, f.owner));
        assertEquals(401, assertThrows(ApiFailure.class, () -> f.work.device(lease)).status);
        assertEquals(401, assertThrows(ApiFailure.class, f::claim).status);
    }

    @Test void rejectionBeforeCommitReleasesTheCopyAndAllowsRecomputation() throws Exception {
        var f = new Fixture();
        var lease = f.claim();
        f.service.intercept = request -> request.filename() == null ? new Reply(412, null, new byte[0]) : null;
        assertEquals(Problem.STALE, assertThrows(Failure.class, () -> f.send(lease)).problem);
        assertEquals(0, f.retained());
        f.work.release(lease);
        var retry = f.claim();
        assertNull(retry.pending());
        assertEquals(lease.note(), retry.note());
        f.service.intercept = request -> null;
        f.send(retry);
        assertEquals(Outcome.CONFIRMED, f.work.reconcile(retry, f.open(retry)));
        assertFalse(f.claim().dirty());
    }

    @Test void refusesMismatchedPayloadAndStopsDuringStagingWhenLocalValidatorChanges() throws Exception {
        var f = new Fixture();
        var lease = f.claim();
        var base = f.open(lease);
        var book = f.proposal(lease);
        var plan = notebook(base, lease.target(base.root()), book).orElseThrow();
        var wrong = RemarkableCopy.prepare(lease.note(), SOURCE, f.proposal(lease));
        f.service.puts.clear();
        assertThrows(ApiFailure.class, () -> f.work.publish(lease, plan, wrong));
        assertTrue(f.service.puts.isEmpty());
        f.service.intercept = request -> {
            f.write("Changed during staging".getBytes(UTF_8));
            return null;
        };
        var copy = RemarkableCopy.prepare(lease.note(), SOURCE, book);
        assertThrows(ApiFailure.class, () -> f.work.publish(lease, plan, copy));
        assertEquals(1, f.service.puts.size());
        assertFalse(f.service.puts.contains("root"));
        assertEquals(0, f.retained());
    }

    @Test void quotaFailureStopsBeforeRootAndRollsBackPrivateAccounting() throws Exception {
        var f = new Fixture();
        var lease = f.claim();
        var base = f.open(lease);
        var book = f.proposal(lease);
        var plan = notebook(base, lease.target(base.root()), book).orElseThrow();
        var copy = RemarkableCopy.prepare(lease.note(), SOURCE, book);
        var constrained = new RemarkableWork(store, new VaultLimits() {
            @Override int fileBytes() { return 100_000; }
            @Override long totalBytes() { return SOURCE.length + 10; }
        }, KEY);
        f.service.puts.clear();
        assertEquals(507, assertThrows(ApiFailure.class, () -> constrained.publish(lease, plan, copy)).status);
        assertFalse(f.service.puts.contains("root"));
        assertTrue(f.work.baseline(lease).isEmpty());
        assertEquals(0, f.retained());
        assertArrayEquals(SOURCE, f.work.source(lease));
        f.work.release(lease);
        assertNull(f.claim().pending());
    }

    @Test void uncertaintyNeverBecomesADuplicateCreateOrAnInferredDeletion() throws Exception {
        var f = new Fixture();
        var lease = f.claim();
        f.service.intercept = request -> request.filename() == null ? new Reply(503, null, new byte[0]) : null;
        assertEquals(Problem.UNCERTAIN, assertThrows(Failure.class, () -> f.send(lease)).problem);
        int sent = f.service.puts.size();
        assertEquals(Outcome.UNRESOLVED, f.work.reconcile(lease, f.open(lease)));
        var next = f.claim();
        assertNotNull(next.pending());
        assertTrue(f.work.baseline(next).isEmpty());
        f.service.generation++;
        assertEquals(Outcome.DIVERGED, f.work.reconcile(next, f.open(next)));
        var review = f.claim();
        assertEquals(next.pending(), review.pending());
        assertTrue(f.work.baseline(review).isEmpty());
        assertArrayEquals(SOURCE, f.work.source(review));
        assertTrue(f.retained() > SOURCE.length);
        assertEquals(sent, f.service.puts.size());
    }

    @Test void inboundCheckmarkUpdatesExactlyOneLinkedTaskAndReplacesTheBaselineAtomically() throws Exception {
        var f = new Fixture();
        var first = f.claim();
        f.send(first);
        assertEquals(Outcome.CONFIRMED, f.work.reconcile(first, f.open(first)));
        var lease = f.claim();
        var before = f.work.baseline(lease).orElseThrow().open();
        var originalTask = store.transaction(f.owner, () -> store.service().tasks().stream().findFirst().orElseThrow());
        byte[] incoming = new String(SOURCE, UTF_8).replace("[ ]", "[x]").getBytes(UTF_8);
        var edited = RemarkableTextEdit.propose(before.notebook(), lease.note(), SOURCE, before.baseline(),
                incoming, UUID.randomUUID()).orElseThrow();
        var copy = RemarkableCopy.prepare(lease.note(), incoming, edited);
        var hash = fingerprint(edited).revision();
        assertThrows(ApiFailure.class, () -> f.work.accept(lease, hash, copy, "Mismatch".getBytes(UTF_8)));
        assertArrayEquals(SOURCE, f.work.source(lease));
        f.work.accept(lease, hash, copy, incoming);
        var next = f.claim();
        assertFalse(next.dirty());
        assertArrayEquals(incoming, f.work.source(next));
        assertArrayEquals(incoming, f.work.baseline(next).orElseThrow().open().source());
        assertTrue(f.retained() > incoming.length);
        store.transaction(f.owner, () -> {
            var tasks = store.service().tasks();
            assertEquals(1, tasks.size());
            var task = tasks.stream().findFirst().orElseThrow();
            assertEquals(originalTask.id(), task.id());
            assertEquals("COMPLETED", task.planning().status().name());
            assertEquals(1, store.list(RemarkableCopy.TYPE).size());
            return null;
        });
        f.write("Later".getBytes(UTF_8));
        assertThrows(ApiFailure.class, () -> f.work.accept(next, hash, copy, incoming));
    }
}
