package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableDiagram.Kind.FLOWCHART;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

class RemarkableIllustrationsTest {
    private static final String TABLE = "| Dag | Antall |\r\n| --- | ---: |\r\n| Søn | 2 |";
    private static final String DIAGRAM = "```mermaid\r\nflowchart LR\r\nA[Draft] --> B[Review] --> C[Ready]\r\n```";
    private final UUID page = UUID.randomUUID(), author = UUID.randomUUID(), parent = UUID.randomUUID();
    private final RemarkableSource.Identity note = new RemarkableSource.Identity("owner", UUID.randomUUID(), UUID.randomUUID());

    private RemarkableIllustrations.Proposal propose(byte[] source) throws IOException {
        return RemarkableIllustrations.create(note, page, author, parent, "Weekly review", 123, source);
    }

    @Test void authoredSourceAndTwoRepeatedTablesKeepDistinctStableNativeObjects() throws Exception {
        var authored = "\ufeff---\r\ntitle: test\r\n---\r\n# Header\r\n\r\n" + TABLE + "\r\n\r\n" + DIAGRAM
                + "\r\n\r\n" + TABLE + "\r\n";
        var source = authored.getBytes(UTF_8);
        var result = propose(source);
        var book = result.notebook();
        assertEquals(List.of(RemarkableDiagram.Kind.TABLE, FLOWCHART, RemarkableDiagram.Kind.TABLE), result.figures().stream()
                .map(RemarkableIllustrations.Figure::kind).toList());
        assertEquals(4, book.pages().size());
        assertEquals(book.original(), propose(source).notebook().original());
        var first = result.figures().getFirst();
        var last = result.figures().getLast();
        assertEquals(first.imageHash(), last.imageHash());
        assertEquals(JournalMarkdown.hash(TABLE.getBytes(UTF_8)), first.sourceHash());
        assertNotEquals(first.asset(), last.asset());
        assertNotEquals(first.page(), last.page());
        assertNotEquals(first.start(), last.start());
        assertEquals(page, book.pages().getFirst().id());
        for (var figure : result.figures()) {
            var panel = RemarkablePreview.render(book, figure.page()).getFirst();
            assertEquals(1, panel.images());
            assertEquals(0, panel.strokes());
            var raster = ImageIO.read(new ByteArrayInputStream(RemarkableReview.bytes(panel.png())));
            assertTrue(raster.getWidth() > 100 && raster.getHeight() > 60);
            assertTrue(java.util.stream.IntStream.range(0, raster.getWidth())
                    .anyMatch(x -> raster.getRGB(x, raster.getHeight() / 2) != -1));
        }
        var text = RemarkableText.read(book);
        var baseline = text.bind(note, source);
        assertTrue(text.patch(note, source, baseline).isEmpty());
        var revision = authored.replace("Header", "New header").getBytes(UTF_8);
        var updated = RemarkableTextEdit.propose(book, note, source, baseline, revision, UUID.randomUUID()).orElseThrow();
        RemarkableIllustrations.verify(updated, RemarkableText.read(updated).bind(note, revision), revision, result.figures());
        for (var member : book.memberNames())
            if (!member.equals(note.notebook() + "/" + page + ".rm")) assertEquals(book.member(member), updated.member(member));
        var changed = authored.replaceFirst("Søn", "Man").getBytes(UTF_8);
        var changedBook = RemarkableTextEdit.propose(book, note, source, baseline, changed, UUID.randomUUID()).orElseThrow();
        var changedMap = RemarkableText.read(changedBook).bind(note, changed);
        assertThrows(IOException.class, () -> RemarkableIllustrations.verify(changedBook, changedMap, changed, result.figures()));
    }

    @Test void limitsTheSupportedGrammarAndDoesNotInterpretCodeAsTablesOrLinksAsInstructions() throws Exception {
        for (String literal : List.of("```text\n" + TABLE + "\n```", TABLE.replace("---:", "---: | ---"),
                "```mermaid\nflowchart TD\nA --> B\nclick A \"https://example.invalid/\"\n```",
                "```mermaid\nflowchart TD\nA --> B --> A\n```", "```mermaid\nflowchart TD\nA --> B\n",
                "```mermaid\nflowchart TD\nA[<img src=x>] --> B\n```", "![data](https://example.invalid/file)")) {
            var source = literal.getBytes(UTF_8);
            var result = propose(source);
            assertTrue(result.figures().isEmpty());
            assertEquals(1, result.notebook().pages().size());
            assertNotNull(RemarkableText.read(result.notebook()).bind(note, source));
        }
        assertEquals(1, propose(DIAGRAM.replace("LR", "TB").getBytes(UTF_8)).figures().size());
        assertThrows(IOException.class, () -> propose((TABLE + "\n\n").repeat(9).getBytes(UTF_8)));
    }
}
