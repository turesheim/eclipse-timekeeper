package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableMerge.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RemarkableMergeTest {
    private final RemarkableSource.Identity note = new RemarkableSource.Identity("A", UUID.randomUUID(), UUID.randomUUID());
    private static final String BODY = "Same\n- [ ] Read [[Øya]]\nSame\n";
    private static final byte[] INITIAL = BODY.getBytes(UTF_8);
    private RemarkableNotebook book;
    private RemarkableSource.Baseline baseline;

    @BeforeEach void create() throws Exception {
        book = RemarkableNewNotebook.create(note, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "Workshop", 1, INITIAL);
        baseline = RemarkableText.read(book).bind(note, INITIAL);
    }

    private RemarkableNotebook edit(String text) throws IOException {
        return RemarkableTextEdit.propose(book, note, INITIAL, baseline, text.getBytes(UTF_8), UUID.randomUUID()).orElseThrow();
    }

    private Result merge(byte[] local, RemarkableNotebook remote) {
        return compare(note, INITIAL, book, baseline, local, remote, UUID.randomUUID());
    }

    private static void noWrites(Result result, Issue issue) {
        assertEquals(issue, result.issue());
        assertFalse(result.remember());
        assertNull(result.cloudEdit());
        assertNull(result.localEdit());
    }

    @Test void keepsLocalHeaderAndLineEndingsWhenMergingAnIndependentTabletCheckbox() throws Exception {
        var peer = edit(BODY.replace("[ ]", "[x]"));
        String local = "\ufeff---\r\ncustom: untouched\r\n---\r\n" + BODY.replaceFirst("Same", "Local").replace("\n", "\r\n");
        var result = merge(local.getBytes(UTF_8), peer);
        assertEquals(Issue.NONE, result.issue());
        byte[] expected = local.replace("[ ]", "[x]").getBytes(UTF_8);
        assertArrayEquals(expected, result.localEdit());
        var synced = result.cloudEdit();
        assertNotNull(synced);
        var current = RemarkableText.read(synced);
        assertArrayEquals(BODY.replaceFirst("Same", "Local").replace("[ ]", "[x]").getBytes(UTF_8),
                current.initialSource(note).orElseThrow());
        assertTrue(result.remember());
        noWrites(compare(note, expected, synced, current.bind(note, expected), expected, synced, UUID.randomUUID()), Issue.NONE);
    }

    @Test void aLocalOnlyOrRemoteOnlyEditHasOnlyOneDestination() throws Exception {
        byte[] text = BODY.replace("Same\n- ", "Start\n- ").getBytes(UTF_8);
        var local = merge(text, book);
        assertNull(local.localEdit());
        assertArrayEquals(text, RemarkableText.read(local.cloudEdit()).initialSource(note).orElseThrow());
        var incoming = merge(INITIAL, local.cloudEdit());
        assertNull(incoming.cloudEdit());
        assertArrayEquals(text, incoming.localEdit());
        var converged = merge(text, local.cloudEdit());
        assertEquals(Issue.NONE, converged.issue());
        assertTrue(converged.remember());
        assertNull(converged.cloudEdit());
        assertNull(converged.localEdit());
        var hidden = merge(("---\nprivate: true\n---\n" + BODY).getBytes(UTF_8), book);
        assertTrue(hidden.remember());
        assertNull(hidden.localEdit());
        assertNull(hidden.cloudEdit());
        noWrites(merge(INITIAL, book), Issue.NONE);
    }

    @Test void retainsBothVersionsForOverlapsReordersMissingItemsAndStaleOwners() throws Exception {
        var remote = edit(BODY.replaceFirst("Same", "Tablet"));
        noWrites(merge(BODY.replaceFirst("Same", "Local").getBytes(UTF_8), remote), Issue.OVERLAP);
        noWrites(merge("- [ ] Read [[Øya]]\nSame\nSame\n".getBytes(UTF_8), book), Issue.STRUCTURE);
        noWrites(merge(BODY.replaceFirst("Same", "S\name").getBytes(UTF_8), book), Issue.STRUCTURE);
        noWrites(merge(INITIAL, null), Issue.DELETE_REVIEW);
        noWrites(merge(null, remote), Issue.DELETE_REVIEW);
        var other = new RemarkableSource.Identity("B", note.entry(), note.notebook());
        noWrites(compare(other, INITIAL, book, baseline, INITIAL, remote, UUID.randomUUID()), Issue.STALE_BASE);
        assertArrayEquals(INITIAL, RemarkableText.read(book).initialSource(note).orElseThrow());
    }

    @Test void matchingOnePartOfALocalSwapCannotTurnItIntoASingleLineEdit() throws Exception {
        var swapped = "- [ ] Read [[Øya]]\r\nSame\r\nSame\r\n".getBytes(UTF_8);
        var peer = edit(BODY.replaceFirst("Same", "- [ ] Read [[Øya]]"));
        noWrites(merge(swapped, peer), Issue.STRUCTURE);
        noWrites(merge(swapped, edit(BODY.replace("- [ ] Read [[Øya]]", "Same"))), Issue.STRUCTURE);
    }

    @Test void aMatchingPeerEditCannotHideASplitAndJoinAcrossTwoLines() throws Exception {
        var split = BODY.replace("Same\n- ", "Sa\nme- ").getBytes(UTF_8);
        noWrites(merge(split, edit(BODY.replaceFirst("Same", "Sa"))), Issue.STRUCTURE);
    }

    @Test void aMatchingPeerToggleCannotDisambiguateRepeatedTaskLabels() throws Exception {
        var source = "- [ ] Same\n- [x] Same".getBytes(UTF_8);
        var first = RemarkableNewNotebook.create(note, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "Work", 1, source);
        var map = RemarkableText.read(first).bind(note, source);
        var peer = RemarkableTextEdit.propose(first, note, source, map,
                "- [x] Same\n- [x] Same".getBytes(UTF_8), UUID.randomUUID()).orElseThrow();
        var local = "- [x] Same\n- [ ] Same".getBytes(UTF_8);
        noWrites(compare(note, source, first, map, local, peer, UUID.randomUUID()), Issue.STRUCTURE);
    }

    @Test void identicalAppendsConvergeAndCompetingAppendsDoNotInventAnOrder() throws Exception {
        String append = BODY + "\nOne";
        var remote = edit(append);
        var done = merge(append.getBytes(UTF_8), remote);
        assertTrue(done.remember());
        assertNull(done.localEdit());
        assertNull(done.cloudEdit());
        noWrites(merge((BODY + "\nTwo").getBytes(UTF_8), remote), Issue.OVERLAP);
        var local = merge(append.getBytes(UTF_8), book);
        assertArrayEquals(append.getBytes(UTF_8), RemarkableText.read(local.cloudEdit()).initialSource(note).orElseThrow());
    }

    @Test void aLocalInsertionAndAPeerTaskEditKeepEveryExistingAnchorAndMixedLineEnding() throws Exception {
        var peer = edit(BODY.replace("[ ]", "[x]"));
        var local = "\ufeff---\r\nprivate: true\n---\nSame\r\nNy 🐦  \n\r\n- [ ] Read [[Øya]]\nSame\r\n";
        var expected = local.replace("[ ]", "[x]").getBytes(UTF_8);
        var operation = UUID.randomUUID();
        var result = compare(note, INITIAL, book, baseline, local.getBytes(UTF_8), peer, operation);
        assertEquals(Issue.NONE, result.issue());
        assertArrayEquals(expected, result.localEdit());
        var changed = result.cloudEdit();
        var saved = RemarkableText.read(changed).bind(note, expected);
        for (int i = 0; i < baseline.spans().size(); i++)
            assertEquals(baseline.spans().get(i).anchor(), saved.spans().get(i == 0 ? i : i + 2).anchor());
        assertEquals(operation, saved.spans().get(1).anchor().author());
        assertEquals(1, saved.spans().get(1).anchor().counter());
        assertEquals(8, saved.spans().get(2).anchor().counter());
        noWrites(compare(note, expected, changed, saved, expected, changed, UUID.randomUUID()), Issue.NONE);
    }

    @Test void aPeerInsertionCanMergeWithAnEditBelowItAndDoesNotEcho() throws Exception {
        String addition = "Inspection 🫐\n";
        var peer = edit(BODY.replace("- [ ]", addition + "- [ ]"));
        var local = BODY.replace("[ ]", "[x]").replace("\n", "\r\n");
        var merged = merge(local.getBytes(UTF_8), peer);
        assertEquals(Issue.NONE, merged.issue());
        var expected = local.replace("- [x]", "Inspection 🫐\r\n- [x]").getBytes(UTF_8);
        assertArrayEquals(expected, merged.localEdit());
        var accepted = RemarkableText.read(merged.cloudEdit()).bind(note, expected);
        assertEquals(baseline.spans().get(1).anchor(), accepted.spans().get(2).anchor());
        var same = merge(BODY.replace("- [ ]", addition + "- [ ]").getBytes(UTF_8), peer);
        assertEquals(Issue.NONE, same.issue());
        assertNull(same.localEdit());
        assertNull(same.cloudEdit());
        noWrites(merge(BODY.replace("- [ ]", "Different\n- [ ]").getBytes(UTF_8), peer), Issue.OVERLAP);
    }

    @Test void repeatedTextCannotChooseBetweenPossibleInsertionPoints() throws Exception {
        var repeated = BODY.replaceFirst("Same", "Same\nSame");
        noWrites(merge(repeated.getBytes(UTF_8), book), Issue.STRUCTURE);
        var local = BODY.replace("- [ ]", "Renamed\n- [ ]");
        var peer = edit(BODY.replaceFirst("Same", "Renamed"));
        noWrites(merge(local.getBytes(UTF_8), peer), Issue.STRUCTURE);
    }

    @Test void repeatedEndCannotChooseWhichCopyGetsTheConcurrentTabletEdit() throws Exception {
        var peer = edit(BODY.replace("\nSame\n", "\nPeer\n"));
        noWrites(merge((BODY + "Same\n").getBytes(UTF_8), peer), Issue.STRUCTURE);
        noWrites(merge((BODY + "More\nSame\n").getBytes(UTF_8), peer), Issue.STRUCTURE);
        // The new text can also become a duplicate only after applying the peer change.
        noWrites(merge((BODY + "Peer\n").getBytes(UTF_8), peer), Issue.STRUCTURE);
        noWrites(merge((BODY + "\n").getBytes(UTF_8), edit(BODY + "Peer")), Issue.STRUCTURE);
        assertArrayEquals(INITIAL, RemarkableText.read(book).initialSource(note).orElseThrow());
    }

    @Test void anIndependentEditBeforeARepeatedEndStillConverges() throws Exception {
        var peer = edit(BODY.replaceFirst("Same", "Start"));
        String local = (BODY + "Same\n").replace("\n", "\r\n");
        var result = merge(local.getBytes(UTF_8), peer);
        assertEquals(Issue.NONE, result.issue());
        byte[] expected = local.replaceFirst("Same", "Start").getBytes(UTF_8);
        assertArrayEquals(expected, result.localEdit());
        var changed = result.cloudEdit();
        var map = RemarkableText.read(changed).bind(note, expected);
        noWrites(compare(note, expected, changed, map, expected, changed, UUID.randomUUID()), Issue.NONE);
    }

    @Test void aWholeInteriorParagraphNeedsAnExplicitNativeDeletionAndRetainsBothNeighbours() throws Exception {
        String header = "\ufeff---\r\nkeep: yes\r\n---\r\n";
        String body = "Before\r\nRemove 🐦  \nAfter\r\n";
        byte[] original = (header + body).getBytes(UTF_8);
        byte[] revised = (header + "Before\nAfter\r\n").getBytes(UTF_8);
        var retained = RemarkableNewNotebook.create(note, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "Draft", 1, original);
        var map = RemarkableText.read(retained).bind(note, original);
        var sent = compare(note, original, retained, map, revised, retained, UUID.randomUUID());
        assertEquals(Issue.NONE, sent.issue());
        assertNull(sent.localEdit());
        var peer = sent.cloudEdit();
        var text = RemarkableText.read(peer);
        var saved = text.bind(note, revised);
        assertEquals(map.spans().get(0).anchor(), saved.spans().get(0).anchor());
        assertEquals(map.spans().get(2).anchor(), saved.spans().get(1).anchor());
        assertEquals(map.spans().get(3).anchor(), saved.spans().get(2).anchor());
        var received = compare(note, original, retained, map, original, peer, UUID.randomUUID());
        assertEquals(Issue.NONE, received.issue());
        assertArrayEquals(revised, received.localEdit());
        assertNull(received.cloudEdit());
        var agreed = compare(note, original, retained, map, revised, peer, UUID.randomUUID());
        assertEquals(Issue.NONE, agreed.issue());
        assertTrue(agreed.remember());
        assertNull(agreed.localEdit());
        assertNull(agreed.cloudEdit());
        noWrites(compare(note, revised, peer, saved, revised, peer, UUID.randomUUID()), Issue.NONE);
    }

    @Test void aRemovedLineCanMergeWithAnIndependentEditButNotAnEditOfThatLine() throws Exception {
        String shorter = "Same\nSame\n";
        var remote = edit(BODY.replaceFirst("Same", "Tablet"));
        var sent = merge(shorter.getBytes(UTF_8), remote);
        assertEquals(Issue.NONE, sent.issue());
        assertArrayEquals("Tablet\nSame\n".getBytes(UTF_8), sent.localEdit());
        assertArrayEquals(sent.localEdit(), RemarkableText.read(sent.cloudEdit()).initialSource(note).orElseThrow());
        var peer = edit(shorter);
        var received = merge(BODY.replaceFirst("Same", "Local").replace("\n", "\r\n").getBytes(UTF_8), peer);
        assertEquals(Issue.NONE, received.issue());
        assertArrayEquals("Local\r\nSame\r\n".getBytes(UTF_8), received.localEdit());
        assertArrayEquals("Local\nSame\n".getBytes(UTF_8), RemarkableText.read(received.cloudEdit()).initialSource(note).orElseThrow());
        var checked = BODY.replace("[ ]", "[x]");
        noWrites(merge(checked.getBytes(UTF_8), peer), Issue.OVERLAP);
        noWrites(merge(shorter.getBytes(UTF_8), edit(checked)), Issue.OVERLAP);
        // A tombstone from the old single run does not account for the newer checkbox character's ID.
        var split = edit(checked);
        var current = checked.getBytes(UTF_8);
        var map = RemarkableText.read(split).bind(note, current);
        noWrites(compare(note, current, split, map, current, peer, UUID.randomUUID()), Issue.STRUCTURE);
        noWrites(compare(note, current, split, map, shorter.getBytes(UTF_8), split, UUID.randomUUID()), Issue.STRUCTURE);
    }

    @Test void absenceOfAnInsertedParagraphIsNotProofOfDeletion() throws Exception {
        String added = BODY.replace("- [ ]", "Check the original\n- [ ]");
        var prior = edit(added);
        byte[] extended = added.getBytes(UTF_8);
        var map = RemarkableText.read(prior).bind(note, extended);
        // A stale download has exactly the same surviving anchors and no tombstone for the missing line.
        noWrites(compare(note, extended, prior, map, extended, book, UUID.randomUUID()), Issue.STRUCTURE);
        var repeated = edit(BODY.replace("- [ ]", "Repeat\nRepeat\n- [ ]"));
        byte[] twice = BODY.replace("- [ ]", "Repeat\nRepeat\n- [ ]").getBytes(UTF_8);
        var repeatedMap = RemarkableText.read(repeated).bind(note, twice);
        var once = BODY.replace("- [ ]", "Repeat\n- [ ]").getBytes(UTF_8);
        noWrites(compare(note, twice, repeated, repeatedMap, once, repeated, UUID.randomUUID()), Issue.STRUCTURE);
        noWrites(merge(BODY.stripTrailing().getBytes(UTF_8), book), Issue.STRUCTURE);
        noWrites(merge(BODY.substring(5).getBytes(UTF_8), book), Issue.STRUCTURE);
        noWrites(merge("Same\n".getBytes(UTF_8), book), Issue.STRUCTURE);
    }

    @Test void appendingAfterAFinalNewlineReusesTheBlankAnchorAndPreservesIndependentPeerEdits() throws Exception {
        String header = "\ufeff---\r\nkeep: yes\r\n---\r\n";
        String appended = header + BODY.replace("\n", "\r\n") + "- [ ] 🫐 Øya\r\nNext\n";
        byte[] local = appended.getBytes(UTF_8);
        var peer = edit(BODY.replaceFirst("Same", "Strand 🏝"));
        var result = merge(local, peer);
        assertEquals(Issue.NONE, result.issue());
        byte[] accepted = appended.replaceFirst("Same", "Strand 🏝").getBytes(UTF_8);
        assertArrayEquals(accepted, result.localEdit());
        var updated = result.cloudEdit();
        var map = RemarkableText.read(updated).bind(note, accepted);
        assertEquals(baseline.spans().size() + 2, map.spans().size());
        for (int i = 0; i < baseline.spans().size(); i++)
            assertEquals(baseline.spans().get(i).anchor(), map.spans().get(i).anchor());
        noWrites(compare(note, accepted, updated, map, accepted, updated, UUID.randomUUID()), Issue.NONE);
    }

    @Test void aPeerAppendFillsTheLastEmptyParagraphWithoutAddingABlankLine() throws Exception {
        String suffix = "Ny 🫐\nNext\n";
        var appended = edit(BODY + suffix);
        var local = BODY.replace("[ ]", "[x]").replace("\n", "\r\n");
        var merged = merge(local.getBytes(UTF_8), appended);
        assertEquals(Issue.NONE, merged.issue());
        var expected = (local + suffix.replace("\n", "\r\n")).getBytes(UTF_8);
        assertArrayEquals(expected, merged.localEdit());
        RemarkableText.read(merged.cloudEdit()).bind(note, expected);
        var same = merge((BODY + suffix).getBytes(UTF_8), appended);
        assertEquals(Issue.NONE, same.issue());
        assertNull(same.localEdit());
        assertNull(same.cloudEdit());
        noWrites(merge((BODY + "Local\n").getBytes(UTF_8), appended), Issue.OVERLAP);
        noWrites(merge((BODY + "Local\n").getBytes(UTF_8), edit(BODY + "Peer")), Issue.OVERLAP);
        noWrites(merge((BODY.replaceFirst("Same", "Rewritten") + "Local\n").getBytes(UTF_8), book), Issue.STRUCTURE);
    }

    @Test void aBatchOfTaskChangesPreservesAnchorsThroughPeerEditsAndAnotherRoundTrip() throws Exception {
        String header = "\ufeff---\r\nprivate: yes\r\n---\r\n";
        String body = "# Work 🫐\r\n- [ ] Start [[Øya]]  \r\n  - [X] Finish\r\n- [ ] Send\r\n";
        byte[] source = (header + body).getBytes(UTF_8);
        var first = RemarkableNewNotebook.create(note, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "Work", 1, source);
        var map = RemarkableText.read(first).bind(note, source);
        var peer = RemarkableTextEdit.propose(first, note, source, map,
                (header + body.replace("Work", "Tasks")).getBytes(UTF_8), UUID.randomUUID()).orElseThrow();
        String toggled = body.replace("[ ]", "[x]").replace("[X]", "[ ]");
        var local = (header + toggled).getBytes(UTF_8);
        var operation = UUID.randomUUID();
        var partial = RemarkableTextEdit.propose(first, note, source, map,
                (header + body.replace("[ ] Start", "[x] Start")).getBytes(UTF_8), UUID.randomUUID()).orElseThrow();
        var remaining = compare(note, source, first, map, local, partial, operation);
        assertEquals(Issue.NONE, remaining.issue());
        assertNull(remaining.localEdit());
        RemarkableText.read(remaining.cloudEdit()).bind(note, local);
        var result = compare(note, source, first, map, local, peer, operation);
        assertEquals(Issue.NONE, result.issue());
        var merged = (header + toggled.replace("Work", "Tasks")).getBytes(UTF_8);
        assertArrayEquals(merged, result.localEdit());
        var update = result.cloudEdit();
        var accepted = RemarkableText.read(update).bind(note, merged);
        assertEquals(map.spans().stream().map(RemarkableSource.Span::anchor).toList(),
                accepted.spans().stream().map(RemarkableSource.Span::anchor).toList());
        var retry = compare(note, source, first, map, local, peer, operation).cloudEdit();
        assertEquals(update.memberNames(), retry.memberNames());
        for (var name : update.memberNames()) assertEquals(update.member(name), retry.member(name));
        noWrites(compare(note, merged, update, accepted, merged, update, UUID.randomUUID()), Issue.NONE);
        byte[] again = (header + body.replace("Work", "Tasks")).getBytes(UTF_8);
        var undo = compare(note, merged, update, accepted, again, update, UUID.randomUUID());
        assertEquals(Issue.NONE, undo.issue());
        RemarkableText.read(undo.cloudEdit()).bind(note, again);
    }

    @Test void repeatedLabelsCodeSamplesAndRewrittenTasksCannotBeInferredFromCheckboxPositions() throws Exception {
        for (String body : java.util.List.of("- [ ] Same\n- [x] Same", "- [ ] Work\n\n```\n- [x] Code\n```",
                "- [ ] Work\n- [x] Finish!")) {
            var source = body.getBytes(UTF_8);
            var nativeBook = RemarkableNewNotebook.create(note, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                    "Work", 1, source);
            var map = RemarkableText.read(nativeBook).bind(note, source);
            byte[] changed = body.replace("[ ]", "[X]").replace("[x]", "[ ]").replace('!', '?').getBytes(UTF_8);
            noWrites(compare(note, source, nativeBook, map, changed, nativeBook, UUID.randomUUID()), Issue.STRUCTURE);
        }
    }
}
