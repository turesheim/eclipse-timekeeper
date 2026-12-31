package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableCloud.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

import net.resheim.timekeeper.server.RemarkableLibrary.Entry;

/** One publication in the format of the complete, pinned cloud index. */
final class RemarkablePublication {
    private static final int MIB = 1024 * 1024;

    private static int itemKind(Root root) { return root.schema() == 3 ? 80_000_000 : 0; }

    /** A null item revision explicitly means create-if-absent. Names never locate an existing object. */
    record Target(String owner, String account, UUID local, UUID item, UUID operation, Root root, String revision) {
        Target {
            if (owner == null || owner.isBlank() || account == null || local == null || item == null
                    || operation == null || root == null) throw new Failure(Problem.UNSAFE);
            digest(account);
            digest(root.hash());
            if (revision != null) digest(revision);
        }
        @Override public String toString() { return "Target[]"; }
    }

    // The legacy document address covers only child hashes. Retain a digest over names and sizes as well.
    record Receipt(Target target, String itemHash, String manifest, String rootHash) {
        Receipt {
            digest(itemHash);
            digest(manifest);
            digest(rootHash);
        }
        @Override public String toString() { return "Receipt[]"; }
    }

    enum Outcome { CONFIRMED, UNRESOLVED, DIVERGED }

    interface Guard {
        /** Recheck selection, owner, generation, lease and local version before sending private data. */
        boolean active(Target target);
        /** Commit the receipt and immutable payload identity before attempting the root CAS. */
        boolean sending(Receipt receipt);
    }

    private record Blob(String name, String hash, byte[] data) {
        @Override public String toString() { return "Blob[]"; }
    }

    private final RemarkableLibrary base;
    private final Receipt receipt;
    private final List<Blob> uploads;
    private boolean attempted;

    private RemarkablePublication(RemarkableLibrary base, Receipt receipt, List<Blob> uploads) {
        this.base = base;
        this.receipt = receipt;
        this.uploads = List.copyOf(uploads);
    }

    Receipt receipt() { return receipt; }

    record Fingerprint(String legacyRevision, String legacyManifest, String versionFour) {
        boolean matches(String revision, String manifest) {
            if (versionFour.equals(revision)) return manifest == null || versionFour.equals(manifest);
            return legacyRevision.equals(revision) && (manifest == null || legacyManifest.equals(manifest));
        }
        @Override public String toString() { return "Fingerprint[]"; }
    }

    /** Retained notebooks carry their members, not the account's index. Bind both supported encodings. */
    static Fingerprint fingerprint(RemarkableNotebook notebook) {
        var files = new TreeMap<String, Entry>();
        for (var name : notebook.memberNames()) {
            var data = notebook.member(name);
            var bytes = new byte[data.remaining()];
            data.get(bytes);
            files.put(name, new Entry(JournalMarkdown.hash(bytes), 0, name, 0, bytes.length));
        }
        var name = notebook.document().toString();
        var legacy = index(3, name, files, 2 * MIB);
        return new Fingerprint(legacy.hash, JournalMarkdown.hash(legacy.data), index(4, name, files, 2 * MIB).hash);
    }

    private static void checkTarget(RemarkableLibrary base, Target target) {
        base.publisher();
        if (!base.account().equals(target.account)) throw new Failure(Problem.UNSAFE);
        if (!base.root().equals(target.root)) throw new Failure(Problem.STALE);
        var current = base.entries().get(target.item.toString());
        if (current == null ? target.revision != null : !current.hash().equals(target.revision))
            throw new Failure(Problem.STALE);
        if (current != null && current.kind() != itemKind(base.root())) throw new Failure(Problem.UNSUPPORTED);
    }

    private static void requireFolder(RemarkableLibrary base, UUID id) {
        var folder = base.metadata(id);
        if (!"CollectionType".equals(folder.type()) || folder.deleted() || "trash".equals(folder.parent()))
            throw new Failure(Problem.UNSAFE);
    }

    /** Only a verified pristine export may gain new figure pages. Check every member against this live manifest. */
    static RemarkablePublication upgrade(RemarkableLibrary base, RemarkableUpgrade upgrade) {
        var target = upgrade.lease.target(base.root());
        checkTarget(base, target);
        var prior = base.files(target.item, true);
        var original = upgrade.original;
        var next = upgrade.proposal.notebook();
        if (target.revision == null || !target.item.equals(original.document()) || !prior.keySet().equals(original.memberNames()))
            throw new Failure(Problem.UNSAFE);
        var changes = new TreeMap<String, byte[]>();
        for (var name : next.memberNames()) {
            if (prior.containsKey(name)) {
                var entry = prior.get(name);
                byte[] old = RemarkableUpgrade.read(original, name);
                if (old.length != entry.size() || !JournalMarkdown.hash(old).equals(entry.hash()))
                    throw new Failure(Problem.UNSAFE);
                if (original.member(name).equals(next.member(name))) continue;
            }
            changes.put(name, RemarkableUpgrade.read(next, name));
        }
        if (changes.isEmpty()) throw new Failure(Problem.UNSAFE);
        return plan(base, target, prior, changes);
    }

    /** The codec supplies a verified proposal. Refuse to omit or replace any other member of an existing notebook. */
    static Optional<RemarkablePublication> notebook(RemarkableLibrary base, Target target, RemarkableNotebook proposal) {
        return notebook(base, target, proposal, null, null);
    }

    static Optional<RemarkablePublication> notebook(RemarkableLibrary base, Target target, RemarkableNotebook proposal,
            RemarkableIllustrations.Refresh graphics) {
        return notebook(base, target, proposal, null, graphics);
    }

    record Relocated(RemarkableNotebook notebook, RemarkablePublication plan) {}

    /** The existing UUID is either still in the trash or verified absent from this complete root. */
    static Relocated restore(RemarkableLibrary base, Target target, RemarkableNotebook proposal,
            RemarkableMove destination, RemarkableIllustrations.Refresh graphics) throws IOException {
        checkTarget(base, target);
        if (!target.item.equals(proposal.document())) throw new Failure(Problem.UNSAFE);
        String name = target.item + ".metadata";
        var original = RemarkableReview.bytes(proposal.member(name));
        if (target.revision != null) {
            var entry = base.files(target.item, true).get(name);
            if (!java.util.Arrays.equals(original, base.read(entry, 2 * MIB))) throw new Failure(Problem.STALE);
        }
        var changed = destination.restore(base, target.item, original, target.revision == null);
        var updated = proposal.replaceMetadata(changed);
        var plan = notebook(base, target, updated, changed, graphics).orElseThrow(() -> new Failure(Problem.STALE));
        return new Relocated(updated, plan);
    }

    /** Publish the name and any independent text patch under a single pinned root. */
    static Relocated relocate(RemarkableLibrary base, Target target, RemarkableNotebook proposal,
            RemarkableMove move) throws IOException {
        return relocate(base, target, proposal, move, null);
    }

    static Relocated relocate(RemarkableLibrary base, Target target, RemarkableNotebook proposal,
            RemarkableMove move, RemarkableIllustrations.Refresh graphics) throws IOException {
        checkTarget(base, target);
        if (target.revision == null || !target.item.equals(proposal.document())) throw new Failure(Problem.UNSAFE);
        var entry = base.files(target.item, true).get(target.item + ".metadata");
        var original = base.read(entry, 2 * MIB);
        if (!proposal.member(entry.name()).equals(java.nio.ByteBuffer.wrap(original))) throw new Failure(Problem.STALE);
        var changed = move.apply(base, target.item, original);
        var updated = proposal.replaceMetadata(changed);
        var plan = notebook(base, target, updated, changed, graphics).orElseThrow(() -> new Failure(Problem.STALE));
        return new Relocated(updated, plan);
    }

    private static Optional<RemarkablePublication> notebook(RemarkableLibrary base, Target target,
            RemarkableNotebook proposal, byte[] verifiedMove, RemarkableIllustrations.Refresh graphics) {
        checkTarget(base, target);
        if (!proposal.document().equals(target.item)) throw new Failure(Problem.UNSAFE);
        var prior = target.revision == null ? Map.<String, Entry>of() : base.files(target.item, true);
        if (target.revision != null && !proposal.memberNames().equals(prior.keySet())) throw new Failure(Problem.UNSAFE);
        var changes = new TreeMap<String, byte[]>();
        for (var name : proposal.memberNames()) {
            var data = proposal.member(name);
            var bytes = new byte[data.remaining()];
            data.get(bytes);
            if (name.equals(target.item + ".metadata")) {
                var metadata = json(bytes);
                if (!"DocumentType".equals(metadata.path("type").textValue()) || !metadata.path("parent").isTextual()
                        || "trash".equals(metadata.path("parent").textValue())
                        || metadata.has("deleted") && !metadata.path("deleted").isBoolean()
                        || metadata.path("deleted").asBoolean()) throw new Failure(Problem.UNSAFE);
                if (target.revision == null) {
                    String parent = metadata.path("parent").textValue();
                    try {
                        var id = UUID.fromString(parent);
                        if (!id.toString().equals(parent)) throw new Failure(Problem.UNSAFE);
                        requireFolder(base, id);
                    } catch (IllegalArgumentException invalid) {
                        throw new Failure(Problem.UNSAFE);
                    }
                }
            }
            if (target.revision != null) {
                var previous = prior.get(name);
                var hash = JournalMarkdown.hash(bytes);
                if (previous.hash().equals(hash) && previous.size() == bytes.length) continue;
                boolean metadata = name.equals(target.item + ".metadata") && java.util.Arrays.equals(bytes, verifiedMove);
                boolean mapped = graphics != null && graphics.permits(prior, proposal, name, hash);
                if (!name.endsWith(".rm") && !metadata && !mapped) throw new Failure(Problem.UNSAFE);
            }
            changes.put(name, bytes);
        }
        if (changes.isEmpty()) return Optional.empty();
        return Optional.of(plan(base, target, prior, changes));
    }

    static RemarkablePublication folder(RemarkableLibrary base, Target target, UUID parent, String title, long millis) {
        checkTarget(base, target);
        if (target.revision != null || target.item.equals(parent) || millis < 0 || title == null || title.isBlank()
                || title.length() > 255 || title.chars().anyMatch(Character::isISOControl)
                || !UTF_8.newEncoder().canEncode(title) || parent == null && !"Dagsverk".equals(title))
            throw new Failure(Problem.UNSAFE);
        if (parent != null) requireFolder(base, parent);
        var metadata = JsonValues.object().put("visibleName", title).put("type", "CollectionType")
                .put("parent", parent == null ? "" : parent.toString()).put("pinned", false)
                .put("createdTime", Long.toString(millis)).put("lastModified", Long.toString(millis));
        return plan(base, target, Map.of(), Map.of(target.item + ".metadata", metadata.toString().getBytes(UTF_8),
                target.item + ".content", "{\"tags\":[]}".getBytes(UTF_8)));
    }

    static Optional<RemarkablePublication> move(RemarkableLibrary base, Target target, RemarkableMove move) {
        checkTarget(base, target);
        if (target.revision == null) throw new Failure(Problem.UNSAFE);
        var prior = base.files(target.item, true);
        String filename = target.item + ".metadata";
        byte[] original = base.read(prior.get(filename), 2 * MIB);
        byte[] metadata = move.apply(base, target.item, original);
        if (java.util.Arrays.equals(original, metadata)) return Optional.empty();
        return Optional.of(plan(base, target, prior, Map.of(filename, metadata)));
    }

    private static RemarkablePublication plan(RemarkableLibrary base, Target target, Map<String, Entry> prior,
            Map<String, byte[]> changes) {
        var uploads = new ArrayList<Blob>();
        var files = new TreeMap<>(prior);
        String item = target.item.toString();
        for (var change : changes.entrySet()) {
            String name = change.getKey();
            if (name.length() > 512 || name.contains(":") || name.chars().anyMatch(c -> c < 32 || c > 126))
                throw new Failure(Problem.UNSUPPORTED);
            byte[] bytes = change.getValue();
            String hash = JournalMarkdown.hash(bytes);
            files.put(name, new Entry(hash, 0, name, 0, bytes.length));
            uploads.add(new Blob(name, hash, bytes));
        }
        int schema = base.root().schema();
        var manifest = index(schema, item, files, 2 * MIB);
        // Schema 3 omits names from the address. Do not alias a different live manifest under that address.
        if (manifest.hash.equals(base.root().hash())
                || base.entries().values().stream().anyMatch(ref -> ref.hash().equals(manifest.hash)))
            throw new Failure(Problem.UNSAFE);
        var root = new TreeMap<>(base.entries());
        root.put(item, new Entry(manifest.hash, itemKind(base.root()), item, files.size(), size(files)));
        if (root.size() > 20_000 || files.size() > 4096) throw new Failure(Problem.UNSUPPORTED);
        var next = index(schema, "root", root, 4 * MIB);
        if (next.hash.equals(base.root().hash()) || next.hash.equals(manifest.hash)
                || base.entries().values().stream().anyMatch(ref -> ref.hash().equals(next.hash)))
            throw new Failure(Problem.UNSAFE);
        uploads.add(manifest);
        uploads.add(next);
        return new RemarkablePublication(base, new Receipt(target, manifest.hash,
                JournalMarkdown.hash(manifest.data), next.hash), uploads);
    }

    private static long size(Map<String, Entry> files) {
        long total = 0;
        for (var entry : files.values()) {
            if (entry.size() > Math.min(128L * MIB - total, 32L * MIB)) throw new Failure(Problem.UNSUPPORTED);
            total += entry.size();
        }
        return total;
    }

    private static Blob index(int schema, String name, Map<String, Entry> entries, int limit) {
        var body = new StringBuilder().append(schema).append('\n');
        if (schema == 4) {
            long total = 0;
            for (var entry : entries.values()) {
                if (entry.size() > Long.MAX_VALUE - total) throw new Failure(Problem.UNSUPPORTED);
                total += entry.size();
            }
            body.append("0:").append(name.equals("root") ? "." : name).append(':')
                    .append(entries.size()).append(':').append(total).append('\n');
        } else if (schema != 3) throw new Failure(Problem.UNSUPPORTED);
        var digests = new ByteArrayOutputStream();
        for (var ref : new TreeMap<>(entries).values()) {
            if (schema == 3) digests.writeBytes(HexFormat.of().parseHex(ref.hash()));
            body.append(ref.hash()).append(':').append(ref.kind()).append(':').append(ref.name()).append(':')
                    .append(ref.children()).append(':').append(ref.size()).append('\n');
            if (body.length() > limit) throw new Failure(Problem.UNSUPPORTED);
        }
        var bytes = body.toString().getBytes(UTF_8);
        return new Blob(name + ".docSchema", JournalMarkdown.hash(schema == 3 ? digests.toByteArray() : bytes), bytes);
    }

    /** Blob staging is repeatable. After dispatch begins, resolve the outcome by observation only. */
    synchronized void send(Guard guard) {
        if (attempted) throw new Failure(Problem.UNCERTAIN);
        var cloud = base.publisher();
        checkTarget(base, receipt.target);
        base.checkCurrent();
        var staged = new HashSet<String>();
        for (var blob : uploads) {
            if (!staged.add(blob.hash)) continue;
            if (!guard.active(receipt.target)) throw new Failure(Problem.STALE);
            cloud.upload(blob.name, blob.hash, blob.data);
        }
        base.checkCurrent();
        attempted = true;
        if (!guard.sending(receipt)) throw new Failure(Problem.STALE);
        cloud.publish(receipt.target.root, receipt.rootHash);
    }

    /** Use a new observation after success, a restart or a lost response. Never replay an ambiguous PUT. */
    static Outcome observe(RemarkableLibrary fresh, Receipt receipt) {
        var target = receipt.target;
        if (!fresh.account().equals(target.account)) throw new Failure(Problem.UNSAFE);
        fresh.requireMatchingSchema();
        if (fresh.root().schema() != target.root.schema()) throw new Failure(Problem.UNSUPPORTED);
        if (fresh.root().generation() <= target.root.generation()) return Outcome.UNRESOLVED;
        var current = fresh.entries().get(target.item.toString());
        if (current == null || current.kind() != itemKind(fresh.root()) || !current.hash().equals(receipt.itemHash))
            return Outcome.DIVERGED;
        var files = fresh.files(target.item, true);
        var canonical = index(fresh.root().schema(), target.item.toString(), files, 2 * MIB);
        if (!JournalMarkdown.hash(canonical.data).equals(receipt.manifest))
            return Outcome.DIVERGED;
        size(files);
        for (var file : files.values()) fresh.read(file, 32 * MIB);
        fresh.checkCurrent();
        return Outcome.CONFIRMED;
    }
}
