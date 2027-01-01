package net.resheim.timekeeper.server;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import net.resheim.timekeeper.server.RemarkableSource.Baseline;
import net.resheim.timekeeper.server.RemarkableSource.Conflict;
import net.resheim.timekeeper.server.RemarkableSource.Identity;
import net.resheim.timekeeper.server.RemarkableSource.Line;

/** Pure three-way comparison. The worker retains both inputs and owns all canonical and remote writes. */
final class RemarkableMerge {
    private RemarkableMerge() {}

    enum Issue { NONE, STALE_BASE, OVERLAP, STRUCTURE, LAYOUT, UNSUPPORTED, DELETE_REVIEW }

    /** Null means no change to that side. On conflict neither candidate may escape. */
    record Result(Issue issue, byte[] localEdit, RemarkableNotebook cloudEdit, boolean remember,
            RemarkableIllustrations.Refresh graphics) {
        Result(Issue issue, byte[] localEdit, RemarkableNotebook cloudEdit, boolean remember) {
            this(issue, localEdit, cloudEdit, remember, null);
        }
        Result {
            if (localEdit != null) localEdit = localEdit.clone();
        }
        @Override public byte[] localEdit() { return localEdit == null ? null : localEdit.clone(); }
        @Override public String toString() { return "Result[" + issue + "]"; }
    }

    private static Result review(Issue issue) { return new Result(issue, null, null, false); }

    /** A mapped PNG is never a line of native text. Only an intact, private mapping permits removal of the tail. */
    static Result compare(Identity note, RemarkableCopy.Contents copy, byte[] local,
            RemarkableNotebook remote, UUID operation, RemarkablePanels panels) {
        return compare(note, copy, local, remote, operation, panels, List.of());
    }

    static Result compare(Identity note, RemarkableCopy.Contents copy, byte[] local,
            RemarkableNotebook remote, UUID operation, RemarkablePanels panels, List<RemarkableImages.Picture> attachments) {
        return compare(note, copy, local, remote, operation, panels, attachments, false);
    }

    static Result compare(Identity note, RemarkableCopy.Contents copy, byte[] local, RemarkableNotebook remote,
            UUID operation, RemarkablePanels panels, List<RemarkableImages.Picture> attachments, boolean createdHere) {
        try {
            byte[] ours = copy.typed(local);
            byte[] merged;
            RemarkableNotebook change = null;
            if (copy.inkOnly()) {
                if (!preservesPages(copy.notebook(), remote)) return review(Issue.LAYOUT);
                // Remote pen edits may add the first typed text. Never turn an empty page into a local deletion.
                merged = RemarkableText.read(remote).initialSource(note).orElse(new byte[0]);
            } else {
                // A new fence can hide a mapped link and change its display before text readback can check it.
                if (!RemarkableImages.preservesReferences(note, copy, ours)) return review(Issue.LAYOUT);
                var result = compare(note, copy.typed(copy.source()), copy.notebook(), copy.baseline(), ours, remote,
                        operation, copy.figures(), createdHere, panels);
                // An enclosing fence can expose formerly hidden separators and hide a mapped table or
                // diagram. Report the layout problem even if the paragraph alignment fails first.
                if (result.issue == Issue.STRUCTURE && !copy.figures().isEmpty()) {
                    var blocks = RemarkableDiagram.blocks(RemarkableSource.literalBody(note, ours));
                    var remaining = new ArrayList<>(blocks.stream().map(RemarkableDiagram.Block::kind).toList());
                    for (var figure : copy.figures())
                        if (figure.kind() != RemarkableDiagram.Kind.ATTACHMENT && !remaining.remove(figure.kind()))
                            return review(Issue.LAYOUT);
                }
                if (result.issue != Issue.NONE) return result;
                merged = result.localEdit == null ? ours : result.localEdit;
                change = result.cloudEdit;
            }
            if (!copy.inkOnly() && merged != ours && !RemarkableImages.preservesReferences(note, copy, merged))
                return review(Issue.LAYOUT);
            RemarkableIllustrations.Refresh graphics = null;
            if (!copy.figures().isEmpty() || !attachments.isEmpty()) {
                graphics = RemarkableIllustrations.refresh(note, copy, change == null ? remote : change, merged, attachments);
                if (graphics.changed()) change = graphics.proposal().notebook();
            }
            byte[] common = panels.append(merged);
            if (common.length == 0) return review(Issue.LAYOUT);
            return new Result(Issue.NONE, Arrays.equals(local, common) ? null : common, change,
                    change != null || !Arrays.equals(copy.source(), common) || !sameMembers(copy.notebook(), remote), graphics);
        } catch (Conflict | IOException unsafe) {
            return review(Issue.LAYOUT);
        }
    }

    /** Validate the exact draft both during review and when publishing it. Keep automatic merge rules separate. */
    static Result reviewed(Identity note, RemarkableCopy.Contents copy, byte[] local, RemarkableNotebook remote,
            UUID operation, RemarkablePanels panels, boolean createdHere) {
        if (!sameMembers(copy.notebook(), remote) || !panels.links().equals(copy.previews()) || copy.inkOnly())
            return review(Issue.STALE_BASE);
        try {
            byte[] body = copy.typed(local);
            if (!RemarkableImages.preservesReferences(note, copy, body)) return review(Issue.LAYOUT);
            var candidate = RemarkableTextEdit.reviewed(remote, note, copy.typed(copy.source()), copy.baseline(),
                    body, operation, copy.figures(), createdHere).orElse(null);
            if (candidate != null && touchesGraphics(copy.notebook(), remote, candidate)) return review(Issue.LAYOUT);
            RemarkableIllustrations.Refresh graphics = null;
            if (!copy.figures().isEmpty()) {
                graphics = RemarkableIllustrations.refresh(note, copy, candidate == null ? remote : candidate, body, List.of());
                if (graphics.changed()) return review(Issue.LAYOUT);
            }
            return new Result(Issue.NONE, null, candidate, true, graphics);
        } catch (Conflict | IOException unsafe) {
            return review(Issue.STRUCTURE);
        }
    }

    /** A missing or partial cloud response must never reach this comparison as a deletion. */
    static Result compare(Identity note, byte[] original, RemarkableNotebook retained, Baseline baseline,
            byte[] local, RemarkableNotebook remote, UUID operation) {
        if (local == null || remote == null) return review(Issue.DELETE_REVIEW);
        try {
            return compare(note, original, retained, baseline, local, remote, operation, List.of(), false,
                    RemarkablePanels.render(remote));
        } catch (IOException unsupported) {
            return review(Issue.LAYOUT);
        }
    }

    private static Result compare(Identity note, byte[] original, RemarkableNotebook retained, Baseline baseline,
            byte[] local, RemarkableNotebook remote, UUID operation, List<RemarkableIllustrations.Figure> figures,
            boolean createdHere, RemarkablePanels panels) {
        if (local == null || remote == null) return review(Issue.DELETE_REVIEW);
        if (local.length > RemarkableTextEdit.MAX_SOURCE_BYTES || original.length > RemarkableTextEdit.MAX_SOURCE_BYTES)
            return review(Issue.UNSUPPORTED);
        List<Line> prior;
        RemarkableText previous;
        try {
            previous = RemarkableText.read(retained);
            if (!previous.bind(note, original).equals(baseline))
                return review(Issue.STALE_BASE);
            prior = RemarkableSource.project(note, original, baseline);
        } catch (IOException | Conflict failure) {
            return review(Issue.STALE_BASE);
        }
        try {
            if (!note.notebook().equals(remote.document())) return review(Issue.STALE_BASE);
            if (!preservesPages(retained, remote)) return review(Issue.LAYOUT);
            var body = RemarkableSource.literalBody(note, local);
            if (body.chars().filter(ch -> ch == '\n').count() >= 65_536) return review(Issue.UNSUPPORTED);
            var layout = baseline.revised(original, body, createdHere);
            var ours = layout.lines();
            var commonSource = withLocalColonEscapes(note, original, baseline, previous, prior, layout, ours);
            if (commonSource != original) {
                baseline = previous.bind(note, commonSource);
                prior = RemarkableSource.project(note, commonSource, baseline);
            }
            var text = RemarkableText.read(remote);
            byte[] incoming = text.patch(note, commonSource, baseline, previous).orElse(commonSource);
            var incomingMap = text.bind(note, incoming);
            var theirs = RemarkableSource.project(note, incoming, incomingMap);
            byte[] merged;
            int localAdded = ours.size() - prior.size();
            int remoteAdded = theirs.size() - prior.size();
            if (remoteAdded < 0 && !panels.detachedPages(baseline, incomingMap).isEmpty())
                return review(Issue.LAYOUT);
            if (localAdded < 0 || remoteAdded < 0) {
                if (localAdded > 0 || remoteAdded > 0) return review(Issue.OVERLAP);
                merged = mergeDeletion(note, local, prior, ours, theirs);
                if (merged == null) return review(Issue.OVERLAP);
            } else if (localAdded > 0 && remoteAdded > 0) {
                // Never invent an order for concurrent insertions. Recognize an already accepted one.
                if (!ours.equals(theirs.stream().map(Line::text).toList())) return review(Issue.OVERLAP);
                merged = local;
            } else {
                int localAt = localAdded > 0 ? RemarkableSource.localInsertion(note, prior, ours) : prior.size();
                int remoteAt = remoteAdded > 0 ? RemarkableSource.firstDifferentAnchor(prior, theirs) : prior.size();
                var combined = new ArrayList<>(theirs);
                for (int i = 0; i < prior.size(); i++) {
                    var common = prior.get(i);
                    int position = i < remoteAt ? i : i + remoteAdded;
                    var current = theirs.get(position);
                    String localText = ours.get(i < localAt ? i : i + localAdded);
                    if (localText.equals(common.text()) || localText.equals(current.text())) continue;
                    if (!current.equals(common)) return review(Issue.OVERLAP);
                    // The proposal validates paragraph identity, including any batch of task changes.
                    combined.set(position, new Line(common.anchor(), localText));
                }
                // Patch against the current source so local BOM, frontmatter and line endings win.
                if (localAdded > 0) {
                    if (localAt == prior.size()) {
                        // An apparent append can also be an insertion before a repeated ending.
                        // Never choose which copy gets a peer edit, even if the edit creates the repeat.
                        int start = Math.min(RemarkableSource.suffixStart(prior, ours),
                                RemarkableSource.suffixStart(theirs, ours));
                        if (!prior.subList(start, localAt).equals(theirs.subList(start, localAt)))
                            return review(Issue.STRUCTURE);
                    }
                    merged = RemarkableSource.patchAroundInsertion(note, local, combined, localAt, localAdded);
                    // A peer edit must not make a different gap appear to be the local insertion.
                    if (!prior.equals(theirs) && RemarkableSource.localInsertion(note, theirs,
                            baseline.revised(original, RemarkableSource.literalBody(note, merged), createdHere).lines()) != localAt)
                        return review(Issue.STRUCTURE);
                } else {
                    var localMap = RemarkableSource.bind(note, local, prior.stream().map(Line::anchor).toList());
                    merged = RemarkableSource.patch(note, local, localMap, combined).orElse(local);
                }
            }
            var candidate = RemarkableTextEdit.propose(remote, note, incoming, incomingMap, merged, operation, figures,
                    createdHere);
            if (candidate.isPresent()) {
                // A peer can match one part of a local swap, making the remaining change look like a single edit.
                if (localAdded == 0 && !prior.equals(theirs)) RemarkableTextEdit.editedPage(note, prior, ours);
                if (touchesGraphics(retained, remote, candidate.get())) return review(Issue.LAYOUT);
            }
            var inbound = Arrays.equals(merged, local) ? null : merged;
            boolean remember = !Arrays.equals(merged, original) || !sameMembers(retained, remote);
            return new Result(Issue.NONE, inbound, candidate.orElse(null), remember);
        } catch (Conflict failure) {
            return review(Issue.STRUCTURE);
        } catch (IOException unsupported) {
            return review(Issue.UNSUPPORTED);
        }
    }

    /** Compare against the local spelling when the native emphasis has not changed. Never rewrite stored source. */
    private static byte[] withLocalColonEscapes(Identity note, byte[] original, Baseline baseline,
            RemarkableText previous, List<Line> prior, RemarkableMarkup.Layout layout, List<String> ours) {
        if (ours.size() != prior.size()) return original;
        List<RemarkableMarkup.Block> before = null, after = null;
        List<Line> adjusted = null;
        for (int i = 0; i < prior.size(); i++) {
            var line = prior.get(i);
            var local = ours.get(i);
            if (line.text().equals(local) || !line.text().replace("\\:", ":").equals(local.replace("\\:", ":"))) continue;
            if (before == null) {
                before = previous.formatting(note, baseline, prior);
                if (before.isEmpty()) return original;
                after = layout.blocks();
            }
            var oldBlock = before.get(i);
            var newBlock = after.get(i);
            if (!oldBlock.text().equals(newBlock.text()) || oldBlock.style() != newBlock.style()
                    || !oldBlock.formats().equals(newBlock.formats())
                    || !oldBlock.withoutColonEscapes().equals(newBlock.withoutColonEscapes())) continue;
            if (adjusted == null) adjusted = new ArrayList<>(prior);
            adjusted.set(i, new Line(line.anchor(), local));
        }
        return adjusted == null ? original : RemarkableSource.patch(note, original, baseline, adjusted).orElse(original);
    }

    /** The native reader has already checked any deletion record and all surviving lines. */
    private static byte[] mergeDeletion(Identity note, byte[] local, List<Line> prior, List<String> ours,
            List<Line> theirs) {
        int localAt = ours.size() < prior.size() ? RemarkableSource.localDeletion(note, prior, ours) : -1;
        if (theirs.size() < prior.size()) {
            int remoteAt = RemarkableSource.firstDifferentAnchor(prior, theirs);
            if (localAt >= 0) return localAt == remoteAt ? local : null;
            if (!ours.get(remoteAt).equals(prior.get(remoteAt).text())) return null;
            var map = RemarkableSource.bind(note, local, prior.stream().map(Line::anchor).toList());
            return RemarkableSource.remove(note, local, map, remoteAt);
        }
        if (!theirs.get(localAt).equals(prior.get(localAt))) return null;
        var combined = new ArrayList<>(theirs);
        combined.remove(localAt);
        var map = RemarkableSource.bind(note, local, combined.stream().map(Line::anchor).toList());
        var result = RemarkableSource.patch(note, local, map, combined).orElse(local);
        // An independent edit could make the gap ambiguous on the current native page.
        if (RemarkableSource.localDeletion(note, theirs, combined.stream().map(Line::text).toList()) != localAt)
            throw new Conflict(note, "ambiguous deletion");
        return result;
    }

    static boolean preservesPages(RemarkableNotebook earlier, RemarkableNotebook current) {
        if (current.pages().size() < earlier.pages().size()) return false;
        for (int i = 0; i < earlier.pages().size(); i++)
            if (!earlier.pages().get(i).id().equals(current.pages().get(i).id())) return false;
        return true;
    }

    // Text reflow is unproven on pages with annotations. Ink on a different page can be carried forward.
    private static boolean touchesGraphics(RemarkableNotebook earlier, RemarkableNotebook current, RemarkableNotebook next) {
        for (int i = 0; i < current.pages().size(); i++) {
            var page = current.pages().get(i);
            var scene = current.document() + "/" + page.id() + ".rm";
            if (!current.member(scene).equals(next.member(scene))
                    && (graphics(page) || i < earlier.pages().size() && graphics(earlier.pages().get(i)))) return true;
        }
        return false;
    }

    private static boolean graphics(RemarkableNotebook.Page page) {
        return page.strokeRecords() != 0 || !page.placements().isEmpty();
    }

    static boolean sameMembers(RemarkableNotebook a, RemarkableNotebook b) {
        return a.memberNames().equals(b.memberNames())
                && a.memberNames().stream().allMatch(name -> a.member(name).equals(b.member(name)));
    }
}
