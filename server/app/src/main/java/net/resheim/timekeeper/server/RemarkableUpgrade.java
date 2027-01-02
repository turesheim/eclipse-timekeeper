package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.RemarkableNotebook.require;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import net.resheim.timekeeper.server.RemarkableImages.Dependency;
import net.resheim.timekeeper.server.RemarkableImages.Link;
import net.resheim.timekeeper.server.RemarkableImages.Picture;
import net.resheim.timekeeper.server.RemarkableInventory.Known;
import net.resheim.timekeeper.server.RemarkableInventory.Place;
import net.resheim.timekeeper.server.RemarkableWork.Lease;

/** One-time presentation update for an untouched first upload. Never derive local file requests from a peer. */
final class RemarkableUpgrade {
    /** Only an exact reconstruction with the original private operation ID can authorize new attachment reads. */
    static final class Original {
        final Lease lease;
        final UUID author;
        final List<Dependency> previous;
        final List<Link> missing;

        private Original(Lease lease, UUID author, List<Dependency> previous, List<Link> missing) {
            this.lease = lease;
            this.author = author;
            this.previous = previous;
            this.missing = missing;
        }
    }

    final Lease lease;
    final RemarkableNotebook original;
    final RemarkableIllustrations.Proposal proposal;

    private RemarkableUpgrade(Lease lease, RemarkableNotebook original, RemarkableIllustrations.Proposal proposal)
            throws IOException {
        this.lease = lease;
        this.original = original;
        this.proposal = proposal;
        var next = proposal.notebook();
        String doc = original.document().toString();
        String first = doc + "/" + original.pages().getFirst().id() + ".rm";
        require(next.document().equals(original.document()) && next.memberNames().containsAll(original.memberNames()));
        // The text scene and page list can change. Keep every other original member byte for byte.
        for (var name : original.memberNames()) {
            if (!name.equals(first) && !name.equals(doc + ".content") && !name.equals(doc + ".pagedata"))
                require(next.member(name).equals(original.member(name)));
        }
    }

    static Optional<RemarkableUpgrade> prepare(RemarkableWork work, Lease lease, Known known, Place desired,
            RemarkableCopy.Contents retained, byte[] source, RemarkableNotebook remote) throws IOException {
        UUID author = known.originalBase();
        if (author == null || lease.dirty() || known.imageChanged() || known.pending() || known.conflict()
                || known.problem() != null && !"ATTACHMENT".equals(known.problem())
                || !retained.previews().isEmpty() || retained.baseline() == null || !Arrays.equals(source, retained.source())
                || !RemarkableMerge.sameMembers(retained.notebook(), remote))
            return Optional.empty();

        var note = lease.note();
        var pictures = new ArrayList<Picture>();
        List<Dependency> previous;
        RemarkableNotebook plain;
        try {
            // The first outbound receipt uses its operation UUID as both the saved base and the scene author.
            // Incoming, reviewed and subsequently edited copies have a different base, even if the text is identical.
            var doc = remote.document();
            long created = Long.parseLong(JsonValues.MAPPER.readTree(read(remote, doc + ".metadata"))
                    .path("createdTime").textValue());
            plain = RemarkableNewNotebook.create(note, remote.pages().getFirst().id(), author, desired.parent(),
                    desired.title(), created, source);
            String scene = doc + "/" + plain.pages().getFirst().id() + ".rm";
            if (!plain.member(scene).equals(remote.member(scene))) return Optional.empty();
            previous = RemarkableImages.dependencies(note, source, retained.figures());
            for (var figure : retained.figures()) {
                if (figure.sourceAsset() == null) continue;
                var dependency = previous.get(pictures.size());
                pictures.add(new Picture(dependency, read(remote, doc + "/" + figure.page() + "/" + figure.asset() + ".png")));
            }
            var original = RemarkableIllustrations.addFigures(note, plain, author, source, pictures);
            if (!original.figures().equals(retained.figures()) || !RemarkableMerge.sameMembers(original.notebook(), remote))
                return Optional.empty();
        } catch (RemarkableSource.Conflict | IllegalArgumentException | IOException different) {
            return Optional.empty(); // Continue with ordinary reconciliation for every other notebook.
        }

        var links = RemarkableImages.references(note, source);
        var existing = previous.stream().map(Dependency::link).toList();
        var missing = links.stream().filter(link -> !existing.contains(link)).toList();
        if (!missing.isEmpty()) {
            var verified = new Original(lease, author, previous, missing);
            pictures.addAll(work.missingImages(lease, verified).orElseThrow(() ->
                    new RemarkableIllustrations.InvalidAttachment(new IOException("Unavailable local PNG"))));
        }
        if (pictures.stream().mapToLong(picture -> picture.png().length).sum() > RemarkableImages.MAX_INPUT_BYTES)
            throw new RemarkableIllustrations.InvalidAttachment(new IOException("Too many picture bytes"));
        var styled = RemarkableTextEdit.typeset(note, plain, source, lease.token(), true);
        var next = styled == plain && missing.isEmpty()
                ? new RemarkableIllustrations.Proposal(remote, retained.figures())
                : RemarkableIllustrations.addFigures(note, styled, author, source, pictures, retained.figures());
        require(next.figures().containsAll(retained.figures()));
        return Optional.of(new RemarkableUpgrade(lease, remote, next));
    }

    static byte[] read(RemarkableNotebook book, String name) {
        var data = book.member(name);
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        return bytes;
    }
}
