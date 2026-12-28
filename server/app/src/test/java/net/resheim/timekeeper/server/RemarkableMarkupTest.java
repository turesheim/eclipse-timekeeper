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

    @Test void upgradingTheFirstLiteralExportPreservesParagraphIdsAndFutureCheckmarks() throws Exception {
        var source = SOURCE.getBytes(UTF_8);
        var literal = RemarkableNewNotebook.create(note, page, author, folder, "Original", 1, source);
        var before = RemarkableText.read(literal).bind(note, source);
        var upgraded = RemarkableTextEdit.typeset(note, literal, source, UUID.randomUUID());
        assertEquals(visible(book(SOURCE)), visible(upgraded));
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
        assertEquals("Observations 🐦\nToday\n\nPack the blue bag\nVisit Bergen with Ada\n"
                + "Read notes (https://example.org/guide) and https://example.org\n[ ]\nSee code and draw.io\n\n"
                + "```md\n* [x] sample **literal**\n```\n", visible(book));
        var text = RemarkableText.read(book);
        var source = SOURCE.getBytes(UTF_8);
        var baseline = text.bind(note, source);
        assertEquals(List.of(2, 3, 1, 6, 7, 6, 4, 4, 1, 1, 1, 1, 1),
                baseline.spans().stream().map(span -> text.style(span.anchor())).toList());
        assertTrue(text.patch(note, source, baseline, text).isEmpty());
        assertArrayEquals(source, RemarkableCopy.prepare(note, source, book).open().source());
        assertEquals(book.original(), book(SOURCE).original());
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
