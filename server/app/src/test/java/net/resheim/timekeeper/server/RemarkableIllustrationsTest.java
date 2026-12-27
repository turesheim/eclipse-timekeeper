package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableDiagram.Kind.FLOWCHART;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class RemarkableIllustrationsTest {
    private static final String TABLE = "| Dag | Antall |\r\n| --- | ---: |\r\n| Søn | 2 |";
    private static final String DIAGRAM = "```mermaid\r\nflowchart LR\r\nA[Draft] --> B[Review] --> C[Ready]\r\n```";
    private final UUID page = UUID.randomUUID(), author = UUID.randomUUID(), parent = UUID.randomUUID();
    private final RemarkableSource.Identity note = new RemarkableSource.Identity("owner", UUID.randomUUID(), UUID.randomUUID());

    private RemarkableIllustrations.Proposal propose(byte[] source) throws IOException {
        return RemarkableIllustrations.create(note, page, author, parent, "Weekly review", 123, source);
    }

    @Test @EnabledOnOs(OS.LINUX)
    void aHeadlessHostWithNoConfiguredFontsCanStillProcessTheNextNotebook(@TempDir Path home) throws Exception {
        // Font discovery is process-global. Keep the empty configuration out of the test JVM and the host.
        Path config = home.resolve("fonts.conf");
        Files.writeString(config, "<fontconfig><dir prefix=\"relative\">empty</dir></fontconfig>");
        Files.createDirectory(home.resolve("empty"));
        Path output = home.resolve("result.txt");
        var command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx128m", "-Djava.awt.headless=true", "-Duser.home=" + home, "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                Headless.class.getName()).redirectErrorStream(true).redirectOutput(output.toFile());
        command.environment().put("FONTCONFIG_FILE", config.toString());
        command.environment().put("FONTCONFIG_PATH", home.toString());
        command.environment().put("HOME", home.toString());
        var process = command.start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), Files.readString(output));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    public static class Headless {
        public static void main(String[] args) throws Exception {
            for (String markdown : List.of(TABLE, DIAGRAM)) {
                try {
                    // A JDK with its own fallback fonts can still draw the graphic.
                    assertEquals(1, RemarkableDiagram.render(markdown.replace("\r\n", "\n")).size());
                } catch (IOException unavailable) {
                    assertEquals("Diagram fonts unavailable", unavailable.getMessage());
                }
            }
            var fixture = new RemarkableIllustrationsTest();
            var source = "A plain note".getBytes(UTF_8);
            var result = fixture.propose(source);
            assertTrue(result.figures().isEmpty());
            RemarkableText.read(result.notebook()).bind(fixture.note, source);
        }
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

    @Test void repaintOnlyTheChangedPristineRasterAndRejectResizeOrAnnotation() throws Exception {
        var source = (TABLE + "\r\n\r\n" + DIAGRAM).getBytes(UTF_8);
        var original = propose(source);
        var copy = RemarkableCopy.prepare(note, source, original.notebook(), RemarkablePanels.EMPTY, original.figures()).open();
        var edit = new String(source, UTF_8).replace("Søn | 2", "Søn | 9").getBytes(UTF_8);
        var result = RemarkableMerge.compare(note, copy, edit, original.notebook(), UUID.randomUUID(), RemarkablePanels.EMPTY);
        assertEquals(RemarkableMerge.Issue.NONE, result.issue());
        assertNull(result.localEdit());
        var changed = result.graphics().proposal();
        assertSame(result.cloudEdit(), changed.notebook());
        var first = original.figures().getFirst();
        var refreshed = changed.figures().getFirst();
        assertEquals(first.page(), refreshed.page());
        assertEquals(first.asset(), refreshed.asset());
        assertEquals(first.sceneHash(), refreshed.sceneHash());
        assertNotEquals(first.imageHash(), refreshed.imageHash());
        assertEquals(original.figures().getLast(), changed.figures().getLast());
        String png = note.notebook() + "/" + first.page() + "/" + first.asset() + ".png";
        var expected = RemarkableDiagram.render(RemarkableSource.literalBody(note, edit)).getFirst().png();
        assertArrayEquals(expected, RemarkableReview.bytes(changed.notebook().member(png)));
        for (var name : original.notebook().memberNames()) {
            if (!name.equals(png) && !name.equals(note.notebook() + "/" + page + ".rm"))
                assertEquals(original.notebook().member(name), changed.notebook().member(name));
        }
        var annotated = RemarkableNotebookTest.annotate(original.notebook(), first.page());
        var blocked = RemarkableMerge.compare(note, copy, edit, annotated, UUID.randomUUID(),
                RemarkablePanels.render(annotated, original.figures()));
        assertEquals(RemarkableMerge.Issue.LAYOUT, blocked.issue());
        assertNull(blocked.cloudEdit());
        var large = new String(source, UTF_8).replace("Søn | 2", "Søn | 234567890123456").getBytes(UTF_8);
        var resized = RemarkableMerge.compare(note, copy, large, original.notebook(), UUID.randomUUID(), RemarkablePanels.EMPTY);
        assertEquals(RemarkableMerge.Issue.LAYOUT, resized.issue());
        assertNull(resized.cloudEdit());
    }

    @Test void onlyStandaloneLocalPngsBecomeDependenciesAndTheirOrderMatchesTheSource() throws Exception {
        String body = "![Photo](../images/City%20hall.png)\n\n" + TABLE + "\n\n![[Street.PNG]]";
        var source = body.getBytes(UTF_8);
        var links = RemarkableImages.references(note, source);
        assertEquals(List.of(new RemarkableImages.Link(0, false, "../images/City%20hall.png"),
                new RemarkableImages.Link(6, true, "Street.PNG")), links);
        var image = RemarkableNotebookTest.image();
        var pictures = links.stream().map(link -> new RemarkableImages.Picture(new RemarkableImages.Dependency(
                UUID.randomUUID(), JournalMarkdown.hash(image), link), image)).toList();
        var result = RemarkableIllustrations.create(note, page, author, parent, "Photos", 123, source, pictures);
        var mapped = result.figures();
        assertEquals(List.of(RemarkableDiagram.Kind.ATTACHMENT, RemarkableDiagram.Kind.TABLE, RemarkableDiagram.Kind.ATTACHMENT),
                mapped.stream().map(RemarkableIllustrations.Figure::kind).toList());
        assertNull(mapped.get(1).sourceAsset());
        assertNotEquals(mapped.getFirst().asset(), mapped.getLast().asset());
        var copy = RemarkableCopy.prepare(note, source, result.notebook(), RemarkablePanels.EMPTY, mapped);
        assertEquals(pictures.stream().map(RemarkableImages.Picture::dependency).toList(), copy.images());
        assertArrayEquals(source, copy.open().source());
        image[0] = 0;
        assertThrows(IOException.class, () -> RemarkableIllustrations.create(note, page, author, parent, "Photos", 123,
                source, pictures));
    }

    @Test void noEmbeddedInstructionsInCodeFrontMatterOrExternalAddresses() throws Exception {
        for (String literal : List.of("    ![[hidden.png]]", "~~~\n![[hidden.png]]\n~~~",
                "![photo](https://example.invalid/secret.png)", "![](//server/image.png)", "![[/etc/config.png]]",
                "![inline](image.png) with prose", "- ![[file.png]]", "![bad](file:///bad.png)",
                "---\n![[header.png]]\n---\ntext", "![[file.png|caption]]", "![link](photo.png?account=test)",
                "![icon](blob:secret.png)", "> ![[private.png]]", "![icon](data:image/png;base64,AAA)")) {
            assertTrue(RemarkableImages.references(note, literal.getBytes(UTF_8)).isEmpty(), literal);
        }
        assertThrows(IOException.class, () -> RemarkableImages.references(note, "![[picture.png]]\n\n".repeat(9).getBytes(UTF_8)));
        String preview = "![[remarkable-" + "a".repeat(64) + ".png]]";
        assertThrows(IOException.class, () -> RemarkableImages.references(note, preview.getBytes(UTF_8)));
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
