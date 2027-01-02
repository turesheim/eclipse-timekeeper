package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import net.resheim.timekeeper.server.RemarkableSource.Identity;

class RemarkableMarkupTest {
    private final Identity note = new Identity("fixture", UUID.randomUUID(), UUID.randomUUID());
    private final UUID page = UUID.randomUUID(), author = UUID.randomUUID(), folder = UUID.randomUUID();
    private static final String HEADER = "\ufeff---\r\nprivate: local\r\n---\r\n";
    private static final String SOURCE = HEADER + "# Observations 🐦\r\n## Today\r\n\r\n"
            + "* [ ] Pack the **blue** bag\r\n* [X] Visit ==Bergen== with _Ada_\r\n"
            + "* [ ] Read [notes](https\\://example.org/guide) and <https://example.org>\r\n"
            + "* \\[ ]\r\n* See `code` and draw\\.io\r\n\r\n"
            + "```md\r\n* [x] sample **literal**\r\n```\r\n";

    private RemarkableNotebook book(String source) throws IOException {
        return RemarkableIllustrations.create(note, page, author, folder, "Field notes", 1, source.getBytes(UTF_8)).notebook();
    }

    private RemarkableNotebook edit(RemarkableNotebook book, String before, String after) throws IOException {
        var source = before.getBytes(UTF_8);
        var baseline = RemarkableText.read(book).bind(note, source);
        return RemarkableTextEdit.propose(book, note, source, baseline, after.getBytes(UTF_8), UUID.randomUUID()).orElseThrow();
    }

    private String visible(RemarkableNotebook book) throws IOException {
        return new String(RemarkableText.read(book).initialSource(note).orElseThrow(), UTF_8);
    }

    @Test void markdownSeparatorsStayInTheVaultAcrossATabletEditAndAReview() throws Exception {
        String original = HEADER + "# Øya\r\n\r\nVi møtes ved kaia.\n\nTa med **tau**.\r\n\n## Retur\r\n\r\n* [ ] Sjekk båten\r\n";
        var source = original.getBytes(UTF_8);
        var notebook = book(original);
        assertEquals("Øya\nVi møtes ved kaia.\nTa med tau.\nRetur\nSjekk båten\n", visible(notebook));
        var previous = RemarkableText.read(notebook);
        var saved = RemarkableCopy.prepare(note, source, notebook).open();
        assertArrayEquals(source, saved.source());
        assertTrue(previous.patch(note, source, saved.baseline(), previous).isEmpty());
        var revised = original.replace("[ ]", "[x]");
        var peer = RemarkableText.read(edit(notebook, original, revised));
        assertEquals(revised, new String(peer.patch(note, source, saved.baseline(), previous).orElseThrow(), UTF_8));
        assertEquals(revised, new String(peer.reviewedSource(note, source, saved.baseline(), previous), UTF_8));
        var local = original.replace("kaia", "fyret");
        var merge = RemarkableMerge.compare(note, source, notebook, saved.baseline(), local.getBytes(UTF_8),
                edit(notebook, original, revised), UUID.randomUUID());
        assertEquals(RemarkableMerge.Issue.NONE, merge.issue());
        assertEquals(local.replace("[ ]", "[x]"), new String(merge.localEdit(), UTF_8));
    }

    @Test void softBreaksCodeAndIntentionalEmptyRowsSurviveTheParagraphProjection() throws IOException {
        var body = "\nFirst\nsecond  \nthird\n\nNext\n\n\nRoom\n\n~~~text\none\n\ntwo\n~~~\n\nEnd\n";
        assertEquals("\nFirst\nsecond  \nthird\nNext\n\n\nRoom\n~~~text\none\n\ntwo\n~~~\nEnd\n", visible(book(body)));
    }

    @Test void aNewTabletTaskDoesNotStealTheSeparatorFromTheFollowingHeading() throws Exception {
        var original = "# Trip\n\n- [ ] First\n\n## Home\n\nLast";
        var inserted = original.replace("First", "First\n- [ ] Take **rope**");
        var source = original.getBytes(UTF_8);
        var notebook = book(original);
        var prior = RemarkableText.read(notebook);
        var baseline = prior.bind(note, source);
        var peer = RemarkableText.read(edit(notebook, original, inserted));
        var restored = peer.patch(note, source, baseline, prior).orElseThrow();
        assertEquals(inserted, new String(restored, UTF_8));
        assertArrayEquals(restored, peer.reviewedSource(note, source, baseline, prior));
        assertTrue(peer.patch(note, restored, peer.bind(note, restored), peer).isEmpty());
    }

    @Test void addingMarkdownSeparatorsAfterTheFirstSyncNeedsNoNativeRewrite() throws Exception {
        var original = "# Trip\nStart\nFinish";
        var notebook = book(original);
        var before = original.getBytes(UTF_8);
        var copy = RemarkableCopy.prepare(note, before, notebook).open();
        var spaced = original.replace("\n", "\n\n").getBytes(UTF_8);
        var merge = RemarkableMerge.compare(note, copy, spaced, notebook, UUID.randomUUID(),
                RemarkablePanels.EMPTY, List.of(), true);
        assertEquals(RemarkableMerge.Issue.NONE, merge.issue());
        assertNull(merge.cloudEdit());
        assertNull(merge.localEdit());
        assertTrue(merge.remember());
        var next = RemarkableCopy.prepare(note, spaced, notebook).open();
        assertTrue(next.baseline().removedSince(copy.baseline()).isEmpty());
        assertTrue(copy.baseline().removedSince(next.baseline()).isEmpty());
        var change = new String(spaced, UTF_8).replace("Start", "Begin");
        var peer = edit(notebook, new String(spaced, UTF_8), change);
        var result = RemarkableMerge.compare(note, next, spaced, peer, UUID.randomUUID(),
                RemarkablePanels.EMPTY, List.of(), true);
        assertEquals(RemarkableMerge.Issue.NONE, result.issue());
        assertArrayEquals(change.getBytes(UTF_8), result.localEdit());
        assertNull(result.cloudEdit());
    }

    @Test void firstImportUsesConventionalDelimitersWithoutChangingTheNativeWords() throws IOException {
        var input = "# Øya 🐦\n### Departure\n\n* Pack _food_\n  * Visit ==Bergen==\n"
                + "* [ ] Read the **map**\n* [X] Ask Ada\n";
        var text = RemarkableText.read(book(input));
        assertEquals("# Øya 🐦\n## Departure\n- Pack *food*\n  - Visit **Bergen**\n"
                + "- [ ] Read the **map**\n- [x] Ask Ada\n", new String(text.importedSource(note).orElseThrow(), UTF_8));
    }

    @Test void firstImportNeverHidesTypedMarkersOrInventsASecondCheckbox() throws IOException {
        // The typed '#' in the prose is literal. Adding a heading prefix elsewhere cannot hide it on re-export.
        var initial = "# Heading\n\n\\# Display this";
        var notebook = book(initial);
        var text = RemarkableText.read(edit(notebook, initial, initial + "\n\n- [ ] Pack"));
        assertEquals("Heading\n# Display this\nPack", new String(text.importedSource(note).orElseThrow(), UTF_8));
        var previous = RemarkableText.read(notebook);
        var raw = previous.importedSource(note).orElseThrow();
        assertArrayEquals(text.importedSource(note).orElseThrow(),
                text.patch(note, raw, previous.bind(note, raw), previous).orElseThrow());
        var literal = "- [x] Keep *this* spelling\n".getBytes(UTF_8);
        var original = RemarkableNewNotebook.create(note, page, author, folder, "Original", 1, literal);
        assertArrayEquals(literal, RemarkableText.read(original).importedSource(note).orElseThrow());
    }

    @Test void upgradingTheFirstLiteralExportPreservesParagraphIdsAndFutureCheckmarks() throws Exception {
        var source = SOURCE.getBytes(UTF_8);
        var literal = RemarkableNewNotebook.create(note, page, author, folder, "Original", 1, source);
        var before = RemarkableText.read(literal).bind(note, source);
        var upgraded = RemarkableTextEdit.typeset(note, literal, source, UUID.randomUUID(), false);
        assertEquals("Observations 🐦\nToday\n\nPack the blue bag\nVisit Bergen with Ada\n"
                + "Read notes (https://example.org/guide) and https://example.org\n[ ]\nSee code and draw.io\n\n"
                + "```md\n* [x] sample **literal**\n```\n", visible(upgraded));
        var text = RemarkableText.read(upgraded);
        assertEquals(before, text.bind(note, source));
        assertTrue(text.patch(note, source, before, text).isEmpty());
        var checked = SOURCE.replace("* [ ] Pack", "* [x] Pack");
        var next = edit(upgraded, SOURCE, checked);
        assertArrayEquals(checked.getBytes(UTF_8), RemarkableText.read(next).patch(note, source, before, text).orElseThrow());
        for (String name : literal.memberNames())
            if (!name.endsWith(".rm")) assertEquals(literal.member(name), next.member(name));
    }

    @Test void nativeParagraphsAndInlineSpansKeepAnExactPrivateSourceMap() throws Exception {
        var book = book(SOURCE);
        assertEquals("Observations 🐦\nToday\nPack the blue bag\nVisit Bergen with Ada\n"
                + "Read notes (https://example.org/guide) and https://example.org\n[ ]\nSee code and draw.io\n"
                + "```md\n* [x] sample **literal**\n```\n", visible(book));
        var text = RemarkableText.read(book);
        var source = SOURCE.getBytes(UTF_8);
        var baseline = text.bind(note, source);
        assertEquals(List.of(2, 3, 6, 7, 6, 4, 4, 1, 1, 1, 1),
                baseline.paragraphs().stream().map(span -> text.style(span.anchor())).toList());
        assertTrue(text.patch(note, source, baseline, text).isEmpty());
        assertArrayEquals(source, RemarkableCopy.prepare(note, source, book).open().source());
        assertEquals(book.original(), book(SOURCE).original());
    }

    @Test void pastedEscapedColonHasTheSameNativeFormattingAndKeepsItsOriginalMarkdown() throws Exception {
        String original = HEADER + "# Avtale\r\n- **Fri telefon\\:** Antatt dekket av arbeidsgiver.";
        String unescaped = original.replace("\\:", ":");
        var source = original.getBytes(UTF_8);
        var notebook = book(original);
        var prior = RemarkableText.read(notebook);
        var baseline = prior.bind(note, source);
        assertEquals("Avtale\nFri telefon: Antatt dekket av arbeidsgiver.", visible(notebook));
        assertEquals(notebook.original(), book(unescaped).original());
        assertTrue(prior.patch(note, source, baseline, prior).isEmpty());
        assertTrue(RemarkableTextEdit.propose(notebook, note, source, baseline, unescaped.getBytes(UTF_8),
                UUID.randomUUID()).isEmpty());

        String updated = original.replace("Fri telefon", "Fri mobil");
        var tablet = edit(notebook, original, updated);
        assertArrayEquals(updated.getBytes(UTF_8),
                RemarkableText.read(tablet).patch(note, source, baseline, prior).orElseThrow());
        assertArrayEquals(source, RemarkableCopy.prepare(note, source, notebook).open().source());
    }

    @Test void changingOnlyColonEscapesKeepsTheTabletEditAndLocalSpelling() throws Exception {
        for (boolean adding : List.of(false, true)) {
            String escaped = HEADER + "# Trip\r\n-\u00a0**Meet\\:**\u00a0Before lunch.\r\n- *Place\\:* Lake";
            String plain = escaped.replace("\\:", ":");
            String original = adding ? plain : escaped;
            String local = (adding ? escaped : plain).replace("private: local", "private: changed");
            var notebook = book(original);
            byte[] before = original.getBytes(UTF_8);
            var baseline = RemarkableText.read(notebook).bind(note, before);
            var tablet = edit(notebook, original, original.replace("Before", "After"));
            var result = RemarkableMerge.compare(note, before, notebook, baseline,
                    local.getBytes(UTF_8), tablet, UUID.randomUUID());
            assertEquals(RemarkableMerge.Issue.NONE, result.issue());
            assertArrayEquals(local.replace("Before", "After").getBytes(UTF_8), result.localEdit());
            assertNull(result.cloudEdit());
            assertTrue(result.remember());
            var next = RemarkableText.read(tablet).bind(note, result.localEdit());
            var repeated = RemarkableMerge.compare(note, result.localEdit(), tablet, next,
                    result.localEdit(), tablet, UUID.randomUUID());
            assertEquals(RemarkableMerge.Issue.NONE, repeated.issue());
            assertFalse(repeated.remember());
        }
    }

    @Test void cleaningSeveralEscapesAndEditingOneHeadingNeedsOnlyOneNativeEdit() throws Exception {
        String original = "# Trip\n- **Time\\:** Noon\n- **Place\\:** Island";
        var notebook = book(original);
        byte[] before = original.getBytes(UTF_8);
        var baseline = RemarkableText.read(notebook).bind(note, before);
        String local = original.replace("\\:", ":");
        var cleaned = RemarkableMerge.compare(note, before, notebook, baseline, local.getBytes(UTF_8),
                notebook, UUID.randomUUID());
        assertEquals(RemarkableMerge.Issue.NONE, cleaned.issue());
        assertTrue(cleaned.remember());
        assertNull(cleaned.localEdit());
        assertNull(cleaned.cloudEdit());
        String updated = local.replace("Trip", "Walk");
        var result = RemarkableMerge.compare(note, before, notebook, baseline, updated.getBytes(UTF_8),
                notebook, UUID.randomUUID());
        assertEquals(RemarkableMerge.Issue.NONE, result.issue());
        assertNull(result.localEdit());
        assertEquals("Walk\nTime: Noon\nPlace: Island", visible(result.cloudEdit()));
        RemarkableText.read(result.cloudEdit()).bind(note, updated.getBytes(UTF_8));
    }

    @Test void realOverlapsAndVisibleCodeEscapesStillNeedReview() throws Exception {
        for (String original : List.of("# Trip\n- **Meet\\:** Noon", "# Trip\n```\nMeet\\: Noon\n```")) {
            var notebook = book(original);
            byte[] before = original.getBytes(UTF_8);
            var baseline = RemarkableText.read(notebook).bind(note, before);
            var tablet = edit(notebook, original, original.replace("Noon", "Morning"));
            String local = original.replace("\\:", ":");
            if (original.contains("**")) local = local.replace("Noon", "Evening");
            var result = RemarkableMerge.compare(note, before, notebook, baseline,
                    local.getBytes(UTF_8), tablet, UUID.randomUUID());
            assertEquals(RemarkableMerge.Issue.OVERLAP, result.issue());
            assertNull(result.localEdit());
            assertNull(result.cloudEdit());
        }
    }

    @Test void anOlderLiteralEmphasisSpanDoesNotPreventAnUnrelatedEditOrReadback() throws Exception {
        String source = "# Avtale\n- **Fri telefon\\:** Antatt dekket.\nArbeidsgiver";
        // An earlier writer left the inline span literal but used a native heading and bullet.
        var literalSpan = "- \\*\\*Fri telefon\\\\\\:\\*\\* Antatt dekket.";
        var oldBook = book(source.replace("- **Fri telefon\\:** Antatt dekket.", literalSpan));
        var prior = RemarkableText.read(oldBook);
        var bytes = source.getBytes(UTF_8);
        var baseline = prior.bind(note, bytes);
        assertTrue(visible(oldBook).contains("**Fri telefon\\:**"));
        String edited = source.replace("Arbeidsgiver", "Bedriften");
        var changed = edit(oldBook, source, edited);
        assertTrue(visible(changed).contains("**Fri telefon\\:**"));
        assertArrayEquals(edited.getBytes(UTF_8),
                RemarkableText.read(changed).patch(note, bytes, baseline, prior).orElseThrow());

        var refreshed = RemarkableTextEdit.typeset(note, changed, edited.getBytes(UTF_8), UUID.randomUUID(), true);
        var current = RemarkableText.read(refreshed);
        assertEquals("Avtale\nFri telefon: Antatt dekket.\nBedriften", visible(refreshed));
        assertTrue(current.hasInlineStyle(baseline.paragraphs().get(1).anchor()));
        assertEquals(baseline.paragraphs().stream().map(RemarkableSource.Span::anchor).toList(),
                current.bind(note, edited.getBytes(UTF_8)).paragraphs().stream().map(RemarkableSource.Span::anchor).toList());
        assertSame(refreshed, RemarkableTextEdit.typeset(note, refreshed, edited.getBytes(UTF_8), UUID.randomUUID(), true));
    }

    @Test void reviewCanRecoverNativeFormatChangesAroundAnEscapedColon() throws Exception {
        String original = HEADER + "# Avtale\r\n- **Fri telefon\\:** Antatt dekket.";
        var source = original.getBytes(UTF_8);
        var notebook = book(original);
        var prior = RemarkableText.read(notebook);
        var baseline = prior.bind(note, source);
        String revised = original.replace("**Fri telefon\\:**", "*Fri telefon:*");
        var tablet = RemarkableTextEdit.reviewed(notebook, note, source, baseline, revised.getBytes(UTF_8),
                UUID.randomUUID(), List.of(), true).orElseThrow();
        var cloud = RemarkableText.read(tablet);
        assertArrayEquals(revised.getBytes(UTF_8), cloud.reviewedSource(note, source, baseline, prior));
        var base = RemarkableCopy.prepare(note, source, notebook).open();
        var incoming = RemarkableReview.rebase(note, base, source, tablet);
        assertNotNull(incoming);
        assertArrayEquals(revised.getBytes(UTF_8), incoming.copy().source());
    }

    @Test void tabletCheckmarksCanMergeWithAnIndependentLocalEditWithoutChangingAnchors() throws Exception {
        var book = book(SOURCE);
        var done = SOURCE.replace("* [ ] Pack", "* [x] Pack").replace("* [X] Visit", "* [ ] Visit");
        var tablet = edit(book, SOURCE, done);
        assertEquals(visible(book), visible(tablet));
        var source = SOURCE.getBytes(UTF_8);
        var prior = RemarkableText.read(book);
        var baseline = prior.bind(note, source);
        var remote = RemarkableText.read(tablet);
        assertArrayEquals(done.getBytes(UTF_8), remote.patch(note, source, baseline, prior).orElseThrow());
        assertEquals(7, remote.style(baseline.spans().get(3).anchor()));
        assertEquals(6, remote.style(baseline.spans().get(4).anchor()));
        var local = SOURCE.replace("Observations", "Birds").getBytes(UTF_8);
        var result = RemarkableMerge.compare(note, source, book, baseline, local, tablet, UUID.randomUUID());
        assertEquals(RemarkableMerge.Issue.NONE, result.issue());
        var merged = done.replace("Observations", "Birds").getBytes(UTF_8);
        assertArrayEquals(merged, result.localEdit());
        var target = RemarkableText.read(result.cloudEdit()).bind(note, merged);
        assertEquals(baseline.spans().stream().map(RemarkableSource.Span::anchor).toList(),
                target.spans().stream().map(RemarkableSource.Span::anchor).toList());
    }

    @Test void textEditsWithinEmphasisKeepDelimitersAndOpaqueLinkTargets() throws Exception {
        var book = book(SOURCE);
        var source = SOURCE.getBytes(UTF_8);
        var prior = RemarkableText.read(book);
        var baseline = prior.bind(note, source);
        for (var change : List.of(SOURCE.replace("blue", "red"), SOURCE.replace("Bergen", "Oslo"),
                SOURCE.replace("Read ", "Revisit "), SOURCE.replace("Today", "Tomorrow"))) {
            var edited = edit(book, SOURCE, change);
            assertArrayEquals(change.getBytes(UTF_8),
                    RemarkableText.read(edited).patch(note, source, baseline, prior).orElseThrow());
        }
    }

    @Test void typingOnEitherSideOfTheSameStyleBoundaryRoundTripsWithoutMovingTheDelimiters() throws Exception {
        for (String marks : List.of("**", "_", "==")) {
            var marked = marks + "blå" + marks;
            var original = HEADER + "# Plan\r\n* [ ] Pack " + marked + " wool 🐦\r\nSee [the map](https://example.org)";
            var source = original.getBytes(UTF_8);
            var book = book(original);
            var baseline = RemarkableText.read(book).bind(note, source);
            for (var replacement : List.of("light " + marked, marks + "light blå" + marks,
                    marks + "blå🫐" + marks, marked + "🫐")) {
                var edited = original.replace(marked, replacement).getBytes(UTF_8);
                var sent = RemarkableMerge.compare(note, source, book, baseline, edited, book, UUID.randomUUID());
                assertEquals(RemarkableMerge.Issue.NONE, sent.issue(), replacement);
                var next = sent.cloudEdit();
                assertNotNull(next);
                var returned = RemarkableMerge.compare(note, source, book, baseline, source, next, UUID.randomUUID());
                assertEquals(RemarkableMerge.Issue.NONE, returned.issue(), replacement);
                assertArrayEquals(edited, returned.localEdit());
                assertNull(returned.cloudEdit());
                var updated = RemarkableText.read(next).bind(note, edited);
                assertEquals(baseline.spans().stream().map(RemarkableSource.Span::anchor).toList(),
                        updated.spans().stream().map(RemarkableSource.Span::anchor).toList());
            }
        }
    }

    @Test void addingAWordInsideEmphasisAndCheckingItsTaskPreservesTheOtherSpans() throws Exception {
        var original = HEADER + "* [ ] Ask _Ada_ about **Lake** and [the trail](https://example.org).\r\n";
        var revised = original.replace("[ ]", "[x]").replace("**Lake", "**Blue Lake");
        var source = original.getBytes(UTF_8);
        var book = book(original);
        var prior = RemarkableText.read(book);
        var baseline = prior.bind(note, source);
        var changed = edit(book, original, revised);
        var received = RemarkableText.read(changed);
        assertEquals(RemarkableMarkup.CHECKED, received.style(baseline.spans().getFirst().anchor()));
        assertArrayEquals(revised.getBytes(UTF_8), received.patch(note, source, baseline, prior).orElseThrow());
        assertThrows(RemarkableSource.Conflict.class, () -> edit(book, original, revised.replace("**", "_")));
    }

    @Test void wordDeletionKeepsTheSpaceOutsideEmphasis() throws Exception {
        for (String marks : List.of("**", "_", "==")) {
            String target = HEADER + "* [ ] Pack the " + marks + "blue" + marks + " bag 🫐\r\n";
            for (var added : List.of("light blue", "blue wool")) {
                String original = target.replace("blue", added);
                var source = original.getBytes(UTF_8);
                var book = book(original);
                var prior = RemarkableText.read(book);
                var baseline = prior.bind(note, source);
                var shortened = edit(book, original, target);
                var received = RemarkableText.read(shortened);
                assertArrayEquals(target.getBytes(UTF_8), received.patch(note, source, baseline, prior).orElseThrow());
                var restored = edit(shortened, target, original);
                assertArrayEquals(source, RemarkableText.read(restored).patch(note, target.getBytes(UTF_8),
                        received.bind(note, target.getBytes(UTF_8)), received).orElseThrow());
            }
        }
    }

    @Test void addingInlineFormattingToAPlainParagraphKeepsItsAnchorAndSubsequentWordEdits() throws Exception {
        var original = HEADER + "# Plans\r\nPack the blue bag.\r\n";
        var revised = original.replace("blue", "**blue**");
        var book = book(original);
        var baseline = RemarkableText.read(book).bind(note, original.getBytes(UTF_8));
        var styled = edit(book, original, revised);
        assertEquals(visible(book), visible(styled));
        var source = revised.getBytes(UTF_8);
        var text = RemarkableText.read(styled);
        var mapped = text.bind(note, source);
        assertEquals(baseline.spans().get(1).anchor(), mapped.spans().get(1).anchor());
        var changed = revised.replace("blue", "grønn");
        var peer = edit(styled, revised, changed);
        assertArrayEquals(changed.getBytes(UTF_8),
                RemarkableText.read(peer).patch(note, source, mapped, text).orElseThrow());
    }

    @Test void insertedStyledTasksKeepSeparateParagraphIdsAfterEmojiAndInlineSwitches() throws Exception {
        var original = "# Plans\nMeet at 10";
        var revised = original + "\n* [ ] Pack the **blue** bag 🎒\n* [ ] Ask _Ada_ about ==weather==";
        var initial = book(original);
        var added = edit(initial, original, revised);
        assertEquals("Plans\nMeet at 10\nPack the blue bag 🎒\nAsk Ada about weather", visible(added));
        var text = RemarkableText.read(added);
        var previous = RemarkableText.read(initial);
        var before = original.getBytes(UTF_8);
        var received = text.patch(note, before, previous.bind(note, before), previous).orElseThrow();
        assertEquals(original + "\n- [ ] Pack the **blue** bag 🎒\n- [ ] Ask *Ada* about **weather**",
                new String(received, UTF_8));
        var source = revised.getBytes(UTF_8);
        var mapped = text.bind(note, source);
        var done = revised.replace("[ ] Ask", "[x] Ask");
        var checked = RemarkableText.read(edit(added, revised, done));
        assertEquals(RemarkableMarkup.OPEN, checked.style(mapped.spans().get(2).anchor()));
        assertEquals(RemarkableMarkup.CHECKED, checked.style(mapped.spans().get(3).anchor()));
        assertArrayEquals(done.getBytes(UTF_8), checked.patch(note, source, mapped, text).orElseThrow());
    }

    @Test void typingAtTheFinalNewlineKeepsThatAnchorBeforeTheNewStyledParagraphs() throws Exception {
        var original = "# Plans\n";
        var revised = original + "* [ ] Visit ==Ålesund== 🐦\n* [x] Take the **boat**\n";
        var book = book(original);
        var previous = RemarkableText.read(book);
        var before = original.getBytes(UTF_8);
        var baseline = previous.bind(note, before);
        var last = baseline.spans().getLast().anchor();
        var updated = edit(book, original, revised);
        assertEquals("Plans\nVisit Ålesund 🐦\nTake the boat\n", visible(updated));
        var text = RemarkableText.read(updated);
        assertEquals("# Plans\n- [ ] Visit **Ålesund** 🐦\n- [x] Take the **boat**\n",
                new String(text.patch(note, before, baseline, previous).orElseThrow(), UTF_8));
        var mapped = text.bind(note, revised.getBytes(UTF_8));
        assertEquals(last, mapped.spans().get(1).anchor());
        assertEquals(RemarkableMarkup.OPEN, text.style(last));
        assertEquals(RemarkableMarkup.CHECKED, text.style(mapped.spans().get(2).anchor()));
        assertEquals(RemarkableMarkup.PLAIN, text.style(mapped.spans().getLast().anchor()));
    }

    @Test void anUnattributedPlainNotebookKeepsLiteralSourceAndExistingStylesCannotBeReplaced() throws Exception {
        var original = "Pack the bag";
        var nativeCopy = RemarkableNewNotebook.create(note, page, author, folder, "Plans", 1, original.getBytes(UTF_8));
        var revised = "* [ ] Pack the **bag**";
        assertEquals(revised, visible(edit(nativeCopy, original, revised)));
        var styled = book(revised);
        assertThrows(RemarkableSource.Conflict.class, () -> edit(styled, revised, revised.replace("**", "_")));
        assertEquals(original, visible(styled));
    }

    @Test void newTaskAfterNativeTextUsesItsOwnNewlineAndRemainsEditable() throws Exception {
        var source = "# Plans\n* [ ] Boat";
        var revised = source + "\n* [ ] Train";
        var added = edit(book(source), source, revised);
        var changed = revised.replace("[ ] Train", "[x] Train");
        var done = edit(added, revised, changed);
        assertEquals("Plans\nBoat\nTrain", visible(done));
        var text = RemarkableText.read(done);
        var baseline = text.bind(note, changed.getBytes(UTF_8));
        assertEquals(7, text.style(baseline.spans().getLast().anchor()));
        assertEquals(6, text.style(baseline.spans().get(1).anchor()));
    }

    @Test void aGraphicConflictStillComparesTheOriginalMarkdownAndKeepsTextChoicesDisabled() throws Exception {
        String markdown = "# Itinerary\n* [ ] Pack\n\n![Route](Plan.png)";
        var source = markdown.getBytes(UTF_8);
        var png = RemarkableNotebookTest.image();
        var link = RemarkableImages.references(note, source).getFirst();
        var dependency = new RemarkableImages.Dependency(UUID.randomUUID(), JournalMarkdown.hash(png), link);
        var picture = new RemarkableImages.Picture(dependency, png);
        var original = RemarkableIllustrations.create(note, page, author, folder, "Route", 1, source, List.of(picture));
        var book = original.notebook();
        var common = RemarkableCopy.prepare(note, source, book, RemarkablePanels.EMPTY, original.figures()).open();
        var checked = markdown.replace("[ ]", "[x]");
        var tablet = edit(book, markdown, checked);
        var changed = RemarkableNotebookTest.annotate(tablet, original.figures().getFirst().page());
        var variant = RemarkableCopy.variant(note, source, changed).openVariant();
        var review = new RemarkableReview(note, common, variant, source, changed, "\"test\"", true,
                ignored -> java.util.Optional.of(picture));
        var shown = review.page("Route", "LAYOUT", false, 0, null).body();
        assertEquals(markdown, shown.path("common").asText());
        assertEquals(checked, shown.path("cloud").asText());
        assertFalse(shown.path("canUseCloud").asBoolean());
        assertFalse(shown.path("canUseLocal").asBoolean());
    }

    @Test void literalNotebooksKeepTheirOriginalMarkersAndCannotBeReboundToOtherText() throws Exception {
        var source = "# Plans\n- [ ] Boat";
        var literal = RemarkableNewNotebook.create(note, page, author, folder, "Test", 1, source.getBytes(UTF_8));
        String next = source.replace("[ ]", "[x]");
        assertEquals(next, visible(edit(literal, source, next)));
        var styled = RemarkableText.read(book(source));
        assertThrows(RemarkableSource.Conflict.class, () -> styled.bind(note, next.getBytes(UTF_8)));
    }
}
