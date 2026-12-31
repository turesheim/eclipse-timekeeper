package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableDiagram.Kind.FLOWCHART;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.node.ObjectNode;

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

    @Test void aMissingPlacementIsDifferentFromAnEmptyPreviewOrAReplacedPage() throws Exception {
        var source = (TABLE + "\r\n\r\n" + TABLE).getBytes(UTF_8);
        var original = propose(source);
        var book = original.notebook();
        var first = original.figures().getFirst();
        var copy = RemarkableCopy.prepare(note, source, book, RemarkablePanels.EMPTY, original.figures()).open();
        // The PNG is still in the archive and the second table looks exactly like the first.
        var files = new HashMap<String, byte[]>();
        for (var name : book.memberNames()) files.put(name, RemarkableReview.bytes(book.member(name)));
        files.put(book.document() + "/" + first.page() + ".rm", RemarkableNewNotebook.blank(author));
        var erased = RemarkableNotebook.assemble(files);
        var decision = RemarkableMerge.compare(note, copy, source, erased, UUID.randomUUID(), RemarkablePanels.EMPTY);
        assertEquals(RemarkableMerge.Issue.LAYOUT, decision.issue());
        assertNull(decision.localEdit());
        assertNull(decision.cloudEdit());
        var retained = RemarkableCopy.variant(note, source, erased).openVariant();
        var review = new RemarkableReview(note, copy, retained, source, erased, "\"test\"", false, null);
        var start = review.page("Plan", "LAYOUT", false, 0, null).body();
        assertEquals(JsonValues.parse("[{\"page\":1,\"kind\":\"MISSING\"}]"), start.path("graphicChanges"));
        assertFalse(start.path("canUseCloud").asBoolean());
        var graphic = review.page("Plan", "LAYOUT", false, 1, "\"test\"").body();
        assertEquals(start.path("graphicChanges"), graphic.path("graphicChanges"));
        assertEquals(1, graphic.at("/localLayout/panels").size());
        assertEquals(0, graphic.at("/cloudLayout/panels").size());
        assertEquals(1, graphic.at("/originalLayout/panels").size());
        assertEquals(1, review.page("Plan", "LAYOUT", false, 2, "\"test\"").body().at("/cloudLayout/panels").size());
        assertArrayEquals(source, copy.source());

        var scene = book.document() + "/" + first.page() + ".rm";
        files.put(scene, RemarkableReview.bytes(book.member(scene)));
        files.put(book.pages().get(1).placements().getFirst().member(), RemarkableNotebookTest.image());
        var changedPicture = new RemarkableReview(note, copy, retained, source,
                RemarkableNotebook.assemble(files), "\"file\"", true, null);
        assertEquals("IMAGE", changedPicture.page("Plan", "LAYOUT", true, 0, null).body().at("/graphicChanges/0/kind").asText());

        var annotated = RemarkableNotebookTest.annotate(book, first.page());
        var ink = new RemarkableReview(note, copy, retained, source, annotated, "\"ink\"", true, null);
        assertFalse(ink.page("Plan", "LAYOUT", true, 0, null).body().has("graphicChanges"));
        var other = RemarkableIllustrations.create(note, UUID.randomUUID(), author, parent, "Plan", 123, source);
        var replaced = new RemarkableReview(note, copy, retained, source, other.notebook(), "\"new\"", true, null);
        var changed = replaced.page("Plan", "LAYOUT", true, 0, null).body();
        assertEquals("PAGE", changed.at("/graphicChanges/0/kind").asText());
        assertEquals("PAGE", changed.at("/graphicChanges/1/kind").asText());
    }

    @Test void proseInsertionKeepsEachIdenticalTableAndItsOwnPenMarksOnTheOriginalPage() throws Exception {
        String text = "# Notes\r\n\r\n" + TABLE + "\r\n\r\n" + DIAGRAM + "\r\n\r\n" + TABLE;
        var source = text.getBytes(UTF_8);
        var original = propose(source);
        var book = RemarkableNotebookTest.annotate(original.notebook(), original.figures().getLast().page());
        var panels = RemarkablePanels.render(book, original.figures());
        var copy = RemarkableCopy.prepare(note, panels.append(source), book, panels, original.figures()).open();
        var edit = panels.append(text.replace("# Notes", "# Notes\r\nBring the map").getBytes(UTF_8));
        var inserted = RemarkableMerge.compare(note, copy, edit, book, UUID.randomUUID(), panels);
        assertEquals(RemarkableMerge.Issue.NONE, inserted.issue());
        assertNull(inserted.localEdit());
        assertFalse(inserted.graphics().changed());
        var updated = inserted.cloudEdit();
        for (var member : book.memberNames())
            if (!member.equals(note.notebook() + "/" + page + ".rm")) assertEquals(book.member(member), updated.member(member));
        var figures = inserted.graphics().proposal().figures();
        for (int i = 0; i < figures.size(); i++) {
            var before = original.figures().get(i);
            var after = figures.get(i);
            assertEquals(before.first() + 1, after.first());
            assertEquals(before.last() + 1, after.last());
            assertEquals(before.start(), after.start());
            assertEquals(before.end(), after.end());
            assertEquals(before.page(), after.page());
            assertEquals(before.asset(), after.asset());
        }
        var inbound = RemarkableMerge.compare(note, copy, copy.source(), updated, UUID.randomUUID(), panels);
        assertEquals(RemarkableMerge.Issue.NONE, inbound.issue());
        assertNull(inbound.cloudEdit());
        assertArrayEquals(edit, inbound.localEdit());
        assertEquals(figures, inbound.graphics().proposal().figures());
        var reopened = RemarkableCopy.prepare(note, edit, updated, panels, figures).open();
        var repaint = new String(edit, UTF_8).replaceFirst("Søn", "Man").getBytes(UTF_8);
        var result = RemarkableMerge.compare(note, reopened, repaint, updated, UUID.randomUUID(), panels);
        assertEquals(RemarkableMerge.Issue.NONE, result.issue());
        var revised = result.graphics().proposal().figures();
        assertNotEquals(figures.getFirst().imageHash(), revised.getFirst().imageHash());
        assertEquals(figures.getLast(), revised.getLast());
    }

    @Test void appendToLongScrollingTextBeforeMappedPagesKeepsThePeerHeadingAndTableAnnotation() throws Exception {
        var header = "\ufeff---\r\nprivate: true\r\n---\r\n";
        var text = header + "# Journey\r\n" + "- [[Rute]] blåbær 🫐  \r\n".repeat(2100)
                + "\r\n" + TABLE + "\r\n\r\n" + DIAGRAM + "\r\n";
        var source = text.getBytes(UTF_8);
        var proposal = propose(source);
        var book = proposal.notebook();
        var copy = RemarkableCopy.prepare(note, source, book, RemarkablePanels.EMPTY, proposal.figures()).open();
        var annotated = RemarkableNotebookTest.annotate(book, proposal.figures().getFirst().page());
        var peer = text.replace("# Journey", "# Fjord");
        var remote = RemarkableTextEdit.propose(annotated, note, source, copy.baseline(), peer.getBytes(UTF_8),
                UUID.randomUUID()).orElseThrow();
        var previews = RemarkablePanels.render(remote, proposal.figures());
        assertEquals(1, previews.links().size());
        var ending = "Sjekk fjorden 🗺️\r\n\r\nNext\r\n";
        var local = (text + ending).getBytes(UTF_8);
        var expected = (peer + ending).getBytes(UTF_8);
        var merged = RemarkableMerge.compare(note, copy, local, remote, UUID.randomUUID(), previews);
        assertEquals(RemarkableMerge.Issue.NONE, merged.issue());
        assertArrayEquals(previews.append(expected), merged.localEdit());
        assertEquals(proposal.figures(), merged.graphics().proposal().figures());
        var written = merged.cloudEdit();
        assertEquals(remote.pages(), written.pages());
        for (var name : remote.memberNames())
            if (!name.equals(book.document() + "/" + page + ".rm")) assertEquals(remote.member(name), written.member(name));
        var saved = RemarkableCopy.prepare(note, merged.localEdit(), written, previews, proposal.figures()).open();
        assertEquals(copy.baseline().spans().getLast().anchor(),
                saved.baseline().spans().get(copy.baseline().spans().size() - 1).anchor());
        var again = RemarkableMerge.compare(note, saved, saved.source(), written, UUID.randomUUID(), previews);
        assertEquals(RemarkableMerge.Issue.NONE, again.issue());
        assertFalse(again.remember());
        assertNull(again.localEdit());
        assertNull(again.cloudEdit());
    }

    @Test void appendingProseRequiresAllLaterPagesToBeMappedAndTheFinalTableToBeIntact() throws Exception {
        var source = TABLE.getBytes(UTF_8);
        var proposal = propose(source);
        var book = proposal.notebook();
        var copy = RemarkableCopy.prepare(note, source, book, RemarkablePanels.EMPTY, proposal.figures()).open();
        var unmapped = RemarkableCopy.prepare(note, source, book).open();
        var local = (TABLE + "\r\n\r\nSummary").getBytes(UTF_8);
        var added = RemarkableMerge.compare(note, copy, local, book, UUID.randomUUID(), RemarkablePanels.EMPTY);
        assertEquals(RemarkableMerge.Issue.NONE, added.issue());
        assertArrayEquals(local, RemarkableText.read(added.cloudEdit()).patch(note, source, copy.baseline()).orElseThrow());
        var unknown = RemarkableMerge.compare(note, unmapped, local, book, UUID.randomUUID(), RemarkablePanels.EMPTY);
        assertEquals(RemarkableMerge.Issue.STRUCTURE, unknown.issue());
        assertNull(unknown.cloudEdit());
        var trailing = RemarkableMerge.compare(note, copy, local, extraPage(book), UUID.randomUUID(), RemarkablePanels.EMPTY);
        assertEquals(RemarkableMerge.Issue.STRUCTURE, trailing.issue());
        assertNull(trailing.cloudEdit());
        var expanded = (TABLE + "\r\n| Ny | 3 |").getBytes(UTF_8);
        var unsafe = RemarkableMerge.compare(note, copy, expanded, book, UUID.randomUUID(), RemarkablePanels.EMPTY);
        assertEquals(RemarkableMerge.Issue.LAYOUT, unsafe.issue());
        assertNull(unsafe.cloudEdit());
    }

    private RemarkableNotebook extraPage(RemarkableNotebook book) throws IOException {
        // A new blank page after the table could be where the owner intended to continue writing.
        var files = new HashMap<String, byte[]>();
        for (var name : book.memberNames()) files.put(name, RemarkableReview.bytes(book.member(name)));
        var manifest = book.document() + ".content";
        var content = (ObjectNode) JsonValues.MAPPER.readTree(files.get(manifest));
        var extra = UUID.randomUUID();
        content.put("pageCount", 3).withArray("/cPages/pages").addObject().put("id", extra.toString())
                .putObject("idx").put("value", "bc");
        files.put(manifest, JsonValues.MAPPER.writeValueAsBytes(content));
        files.put(book.document() + ".pagedata", "Blank\nBlank\nBlank\n".getBytes(UTF_8));
        files.put(book.document() + "/" + extra + ".rm", RemarkableNewNotebook.blank(author));
        return RemarkableNotebook.assemble(files);
    }

    @Test void insertingWithinOrExtendingATableOrHidingItsSourceRequiresReview() throws Exception {
        String text = "# Notes\n\n" + TABLE + "\n\nEnd";
        var source = text.getBytes(UTF_8);
        var original = propose(source);
        var copy = RemarkableCopy.prepare(note, source, original.notebook(), RemarkablePanels.EMPTY, original.figures()).open();
        for (String invalid : List.of(text.replace("\r\n| Søn | 2 |", ""),
                text.replace("| Søn", "| Lør | 1 |\r\n| Søn"),
                text.replace("| 2 |", "| 2 |\n| Man | 1 |"), text.replace("# Notes", "# Notes\n~~~"))) {
            var blocked = RemarkableMerge.compare(note, copy, invalid.getBytes(UTF_8), original.notebook(),
                    UUID.randomUUID(), RemarkablePanels.EMPTY);
            assertEquals(RemarkableMerge.Issue.LAYOUT, blocked.issue());
            assertNull(blocked.cloudEdit());
            assertNull(blocked.localEdit());
        }
    }

    @Test void aShiftedLinkMustKeepItsNativeAnchorAndPrivateFileMapping() throws Exception {
        String text = "# Notes\n\n![[Route.png]]\n\nEnd";
        var source = text.getBytes(UTF_8);
        var entry = UUID.randomUUID();
        var image = RemarkableNotebookTest.image();
        var link = RemarkableImages.references(note, source).getFirst();
        var picture = new RemarkableImages.Picture(new RemarkableImages.Dependency(entry, JournalMarkdown.hash(image), link), image);
        var original = RemarkableIllustrations.create(note, page, author, parent, "Photos", 123, source, List.of(picture));
        var copy = RemarkableCopy.prepare(note, source, original.notebook(), RemarkablePanels.EMPTY, original.figures()).open();
        var edit = text.replace("# Notes", "# Notes\nCheck the trail").getBytes(UTF_8);
        var result = RemarkableMerge.compare(note, copy, edit, original.notebook(), UUID.randomUUID(), RemarkablePanels.EMPTY);
        assertEquals(RemarkableMerge.Issue.NONE, result.issue());
        assertFalse(result.graphics().changed());
        var saved = RemarkableCopy.prepare(note, edit, result.cloudEdit(), RemarkablePanels.EMPTY, result.graphics().proposal().figures());
        assertEquals(List.of(new RemarkableImages.Dependency(entry, picture.dependency().hash(),
                new RemarkableImages.Link(3, true, "Route.png"))), saved.images());
        assertEquals(original.figures().getFirst().page(), saved.open().figures().getFirst().page());
        var other = new RemarkableImages.Picture(new RemarkableImages.Dependency(UUID.randomUUID(),
                picture.dependency().hash(), saved.images().getFirst().link()), image);
        assertEquals(RemarkableMerge.Issue.LAYOUT, RemarkableMerge.compare(note, copy, edit, original.notebook(),
                UUID.randomUUID(), RemarkablePanels.EMPTY, List.of(other)).issue());
        var plain = propose(source);
        var unmapped = RemarkableCopy.prepare(note, source, plain.notebook()).open();
        assertEquals(RemarkableMerge.Issue.LAYOUT, RemarkableMerge.compare(note, unmapped, edit, plain.notebook(),
                UUID.randomUUID(), RemarkablePanels.EMPTY).issue());
        for (String invalid : List.of(text.replace("# Notes", "# Notes\n~~~"),
                text.replace("Route", "Other"), text.replace("# Notes", "# Notes\nCheck\n\n![[Other.png]]"))) {
            assertEquals(RemarkableMerge.Issue.LAYOUT, RemarkableMerge.compare(note, copy, invalid.getBytes(UTF_8),
                    original.notebook(), UUID.randomUUID(), RemarkablePanels.EMPTY).issue());
        }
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

    @Test void localPngsAndGeneratedGraphicsKeepTheirSourceOrder() throws Exception {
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

    @Test void anUnsizedImageStillMatchesItsPersistedDependencyBeforeSizeSupport() throws Exception {
        var old = JsonValues.MAPPER.readTree("{\"line\":2,\"wiki\":true,\"reference\":\"Photo.png\"}");
        var link = JsonValues.MAPPER.treeToValue(old, RemarkableImages.Link.class);
        assertEquals(old, JsonValues.MAPPER.valueToTree(link));
        assertEquals(link, RemarkableImages.references(note, "Photo\n\n![[Photo.png]]".getBytes(UTF_8)).getFirst());
    }

    @Test void checklistImagesAndInlineEmbedsUseTheAuthoredLineAndASeparateSizeHint() throws Exception {
        var body = "* [x] Check ![[Studio/Photo 01.png|200]]\r\n"
                + "* [ ] ![Plan](Workspace%20layout.drawio.png)\r\n\r\n"
                + "Read ![[Map.png|380x150]] after lunch.\n\n![inline](image.png) with prose";
        var source = body.getBytes(UTF_8);
        assertEquals(List.of(new RemarkableImages.Link(0, true, "Studio/Photo 01.png", 200, null),
                new RemarkableImages.Link(1, false, "Workspace%20layout.drawio.png"),
                new RemarkableImages.Link(3, true, "Map.png", 380, 150),
                new RemarkableImages.Link(5, false, "image.png")), RemarkableImages.references(note, source));
        assertThrows(IOException.class, () -> RemarkableImages.references(note,
                "![[one.png]] ![two](two.png)".getBytes(UTF_8)));
    }

    @Test void fillingGapsBetweenOriginalPagesPreservesManifestEntriesAndSceneBytes() throws Exception {
        var source = ("A ![[A.png|200]]\n\n![[B.png]]\n\nC ![[C.png|100]]\n\n"
                + "![[D.png]]\n\nE ![[E.png|150]]").getBytes(UTF_8);
        var png = RemarkableNotebookTest.image();
        var all = RemarkableImages.references(note, source).stream().map(link -> new RemarkableImages.Picture(
                new RemarkableImages.Dependency(UUID.randomUUID(), JournalMarkdown.hash(png), link), png)).toList();
        var plain = RemarkableNewNotebook.create(note, page, author, parent, "Map", 123, source);
        var old = RemarkableIllustrations.addFigures(note, plain, author, source, List.of(all.get(1), all.get(3)));
        var revised = RemarkableIllustrations.addFigures(note, plain, author, source, all, old.figures());
        var name = note.notebook() + ".content";
        var before = JsonValues.MAPPER.readTree(RemarkableReview.bytes(old.notebook().member(name))).at("/cPages/pages");
        var after = JsonValues.MAPPER.readTree(RemarkableReview.bytes(revised.notebook().member(name))).at("/cPages/pages");
        assertEquals(6, after.size());
        assertEquals(before.get(0), after.get(0));
        assertEquals(before.get(1), after.get(2));
        assertEquals(before.get(2), after.get(4));
        var stamps = new java.util.HashSet<String>();
        for (var entry : after) assertTrue(stamps.add(entry.at("/idx/timestamp").asText()));
        for (String member : old.notebook().memberNames())
            if (member.endsWith(".rm") || member.endsWith(".png"))
                assertEquals(old.notebook().member(member), revised.notebook().member(member));
    }

    @Test void noEmbeddedInstructionsInCodeFrontMatterOrExternalAddresses() throws Exception {
        for (String literal : List.of("    ![[hidden.png]]", "~~~\n![[hidden.png]]\n~~~",
                "![photo](https://example.invalid/secret.png)", "![](//server/image.png)", "![[/etc/config.png]]",
                "* [ ] `![[private.png|200]]`", "- \\![[file.png]]", "![bad](file:///bad.png)",
                "Go [![[private.png|120]]](https://example.invalid)", "<!-- ![[hidden.png]] -->",
                "> * [ ] ![[secret.png|200]]", "* [x] ![[https://example.invalid/a.png|20]]",
                "---\n![[header.png]]\n---\ntext", "![[file.png|caption]]", "![link](photo.png?account=test)",
                "![icon](blob:secret.png)", "> ![[private.png]]", "![icon](data:image/png;base64,AAA)")) {
            assertTrue(RemarkableImages.references(note, literal.getBytes(UTF_8)).isEmpty(), literal);
        }
        assertThrows(IOException.class, () -> RemarkableImages.references(note, "![[picture.png]]\n\n".repeat(9).getBytes(UTF_8)));
        String preview = "![[remarkable-" + "a".repeat(64) + ".png]]";
        assertThrows(IOException.class, () -> RemarkableImages.references(note, preview.getBytes(UTF_8)));
    }


    private static final String PLANT = "```plantuml\r\n@startuml\r\nAlice -> Bob: Hei\r\nBob --> Alice: Ja\r\n@enduml\r\n```";
    private static final String BRANCH = "```mermaid\r\nflowchart LR\r\nA[\"Vest\"] --> B[Hei]\r\nA -.-> C[Øst]\r\n```";
    private static final String LOOP = "```mermaid\r\nflowchart LR\r\n"
            + "A[\"Havn\"] --> B[Hei] --> C[Utsiktspunkt] --> D[Skog]\r\n"
            + "D --> E[Strand] --> F[Hytte] --> G[Kai] --> H[Øya] --> I[Ferge] --> A\r\n"
            + "V[\"Værmelding og sikkerhetskontroller\"] -.-> C\r\nV -.-> E\r\nV -.-> F\r\nV -.-> G\r\n```";

    @Test void routesWithBranchesAndAClosedCircuitShareOneEditableTextPage() throws Exception {
        String outward = """
                ~~~mermaid
                flowchart LR
                A["Deltakere og turledere"] <--> B["Felles turplan"]
                B --> C["Felles organisasjonsmodell"]
                C --> D["Turforslag og kart"]
                C --> E["Transport og overnatting"]
                C --> F["Rutevalg og tid"]
                C --> G["Vær-, føre- og trafikkmeldinger"]
                H["Informasjon og påmelding"] --> B
                I["Kontaktpersoner"] --> B
                J["Oppfølging og beredskap"] --> B
                B --> K["Evaluering, forbedring og erfaringer"]
                ~~~""";
        String returnTrip = """
                ~~~mermaid
                flowchart TB
                A["Innspill fra turen"] --> B["Trygghet underveis"]
                A --> C["Fra start til mål"]
                A --> D["Felles opplevelser"]
                A --> E["Planer for neste tur"]
                F["Reiserapport"] --> A
                G["Innspill fra deltakerne"] --> A
                H["Vurdering av vær og føre"] --> A
                ~~~""";
        var source = String.join("\n\n", "# Ut", outward, "# Runde", LOOP, "# Hjem", returnTrip).getBytes(UTF_8);
        var proposal = propose(source);
        var opened = RemarkableCopy.prepare(note, source, proposal.notebook(), RemarkablePanels.EMPTY, proposal.figures()).open();
        assertEquals(4, opened.notebook().pages().size());
        assertEquals(3, opened.figures().size());
        assertTrue(RemarkableText.read(opened.notebook()).patch(note, source, opened.baseline()).isEmpty());
    }

    @Test void drawingLayersRecomposeTheNativeViewWithoutAddingAnyMarkup() throws Exception {
        for (String block : List.of(PLANT, BRANCH)) {
            var source = block.getBytes(UTF_8);
            var proposal = propose(source);
            var figure = proposal.figures().getFirst();
            var original = proposal.notebook();
            var base = RemarkableCopy.prepare(note, source, original, RemarkablePanels.EMPTY, proposal.figures()).open();
            var marked = RemarkableNotebookTest.annotate(original, figure.page());
            var layers = RemarkablePreview.layers(marked, figure);
            assertNull(RemarkablePreview.layers(original, figure).ink());
            var image = ImageIO.read(new ByteArrayInputStream(RemarkableReview.bytes(layers.image())));
            var ink = ImageIO.read(new ByteArrayInputStream(RemarkableReview.bytes(layers.ink())));
            var nativePanel = RemarkablePreview.render(marked, figure.page()).getFirst();
            var expected = ImageIO.read(new ByteArrayInputStream(RemarkableReview.bytes(nativePanel.png())));
            assertEquals(image.getWidth(), ink.getWidth());
            assertEquals(image.getHeight(), ink.getHeight());
            assertEquals(0, ink.getRGB(0, 0) >>> 24);
            var canvas = image.createGraphics();
            try { canvas.drawImage(ink, 0, 0, null); } finally { canvas.dispose(); }
            int visible = 0;
            for (int y = 0; y < ink.getHeight(); y++) for (int x = 0; x < ink.getWidth(); x++) {
                if ((ink.getRGB(x, y) >>> 24) != 0) visible++;
                for (int shift = 0; shift <= 16; shift += 8) {
                    int expectedChannel = expected.getRGB(x, y) >>> shift & 255;
                    int actualChannel = image.getRGB(x, y) >>> shift & 255;
                    assertTrue(Math.abs(expectedChannel - actualChannel) <= 2);
                }
            }
            assertTrue(visible > 0);
            var panels = RemarkablePanels.render(marked, proposal.figures());
            assertTrue(panels.links().isEmpty());
            var merge = RemarkableMerge.compare(note, base, source, marked, UUID.randomUUID(), panels);
            assertEquals(RemarkableMerge.Issue.NONE, merge.issue());
            assertNull(merge.localEdit());
            assertNull(merge.cloudEdit());
            var changed = propose(block.replace("Hei", "Tog").getBytes(UTF_8));
            assertThrows(IOException.class, () -> RemarkablePreview.layers(marked, changed.figures().getFirst()));
        }
    }

    @Test void earlierFlowchartsUseTheirSavedRasterWithOrWithoutARendererTag() throws Exception {
        var source = DIAGRAM.getBytes(UTF_8);
        var original = propose(source);
        var mapper = JsonValues.MAPPER;
        ObjectNode saved = mapper.valueToTree(original.figures().getFirst());
        for (String profile : List.of("", "dagsverk-epaper-1")) {
            if (profile.isEmpty()) saved.remove("renderer");
            else saved.put("renderer", profile);
            var prior = mapper.treeToValue(saved, RemarkableIllustrations.Figure.class);
            var accepted = RemarkableCopy.prepare(note, source, original.notebook(), RemarkablePanels.EMPTY, List.of(prior)).open();
            assertEquals(List.of(prior), accepted.figures());
            assertEquals(original.notebook().original(), accepted.notebook().original());
        }
        saved.put("renderer", "unrecognized");
        var modified = mapper.treeToValue(saved, RemarkableIllustrations.Figure.class);
        assertThrows(IOException.class, () -> RemarkableCopy.prepare(note, source, original.notebook(),
                RemarkablePanels.EMPTY, List.of(modified)));
    }

    @Test void aLaterIdenticalDiagramCanChangeWithoutReassigningTheFirstDrawing() throws Exception {
        for (String block : List.of(PLANT, BRANCH, LOOP)) {
            String prefix = "\ufeff---\r\ntitle: Reiser\r\n---\r\n" + block + "\r\n\r\n# Neste\r\n\r\n";
            var original = (prefix + block + "\r\n").getBytes(UTF_8);
            var result = propose(original);
            assertEquals(2, result.figures().size());
            var first = result.figures().getFirst();
            var second = result.figures().getLast();
            assertEquals(RemarkableDrawing.VERSION, second.renderer());
            assertNotEquals(first.start(), second.start());
            assertNotEquals(first.asset(), second.asset());
            assertNotEquals(first.page(), second.page());
            assertEquals(first.imageHash(), second.imageHash());
            assertEquals(JournalMarkdown.hash(block.getBytes(UTF_8)), second.sourceHash());
            var book = result.notebook();
            var base = RemarkableCopy.prepare(note, original, book, RemarkablePanels.EMPTY, result.figures()).open();
            assertTrue(RemarkableText.read(book).patch(note, original, base.baseline()).isEmpty());
            var edit = (prefix + block.replace("Hei", "Tog") + "\r\n").getBytes(UTF_8);
            var merged = RemarkableMerge.compare(note, base, edit, book, UUID.randomUUID(), RemarkablePanels.EMPTY);
            assertEquals(RemarkableMerge.Issue.NONE, merged.issue());
            var next = merged.graphics().proposal();
            assertEquals(first, next.figures().getFirst());
            var changed = next.figures().getLast();
            assertNotEquals(second.imageHash(), changed.imageHash());
            assertEquals(second.sceneHash(), changed.sceneHash());
            assertEquals(second.asset(), changed.asset());
            assertEquals(book.pages(), next.notebook().pages());
            var accepted = RemarkableCopy.prepare(note, edit, next.notebook(), RemarkablePanels.EMPTY, next.figures()).open();
            var repeated = RemarkableMerge.compare(note, accepted, edit, next.notebook(), UUID.randomUUID(), RemarkablePanels.EMPTY);
            assertEquals(RemarkableMerge.Issue.NONE, repeated.issue());
            assertNull(repeated.cloudEdit());
            assertNull(repeated.localEdit());
            var marked = RemarkableNotebookTest.annotate(book, second.page());
            var blocked = RemarkableMerge.compare(note, base, edit, marked, UUID.randomUUID(),
                    RemarkablePanels.render(marked, result.figures()));
            assertEquals(RemarkableMerge.Issue.LAYOUT, blocked.issue());
            assertNull(blocked.cloudEdit());
            assertNull(blocked.localEdit());
        }
    }

    @Test void aChangedTabletImageCannotInheritInkEvenWhenThePixelDimensionsAreUnchanged() throws Exception {
        var source = PLANT.getBytes(UTF_8);
        var proposal = propose(source);
        var figure = proposal.figures().getFirst();
        var original = RemarkableNotebookTest.annotate(proposal.notebook(), figure.page());
        var base = RemarkableCopy.prepare(note, source, original, RemarkablePanels.EMPTY, proposal.figures()).open();
        var changed = propose(PLANT.replace("Hei", "Tog").getBytes(UTF_8)).notebook();
        var png = original.pages().get(1).placements().getFirst().member();
        var newer = changed.member(changed.pages().get(1).placements().getFirst().member());
        assertEquals(original.member(png).getLong(16), newer.getLong(16));
        var files = new HashMap<String, byte[]>();
        for (String path : original.memberNames())
            files.put(path, RemarkableReview.bytes(path.equals(png) ? newer : original.member(path)));
        var swapped = RemarkableNotebook.assemble(files);
        var prior = RemarkableDiagramView.render(note, source, base, null).at("/figures/0");
        var row = RemarkableDiagramView.render(note, source, base, swapped).at("/figures/0");
        assertTrue(row.path("retained").asBoolean());
        assertEquals(prior.get("ink"), row.get("ink"));
        assertEquals(prior.get("diagram"), row.get("previous"));
        assertThrows(IOException.class, () -> RemarkablePanels.render(swapped, proposal.figures()));
        var erased = RemarkableDiagramView.render(note, source, base, proposal.notebook()).at("/figures/0");
        assertFalse(erased.has("ink"));
        assertFalse(erased.has("previous"));
    }

    @Test void reorderingOrBreakingDiagramsNeverTransfersInkToDifferentSource() throws Exception {
        var other = BRANCH.replace("Vest", "Nord");
        var source = (BRANCH + "\r\n\r\n" + other).getBytes(UTF_8);
        var original = propose(source);
        var base = RemarkableCopy.prepare(note, source, original.notebook(), RemarkablePanels.EMPTY, original.figures()).open();
        var painted = RemarkableNotebookTest.annotate(original.notebook(), original.figures().getFirst().page());
        var moved = (other + "\r\n\r\n" + BRANCH).getBytes(UTF_8);
        var merged = RemarkableMerge.compare(note, base, moved, original.notebook(), UUID.randomUUID(), RemarkablePanels.EMPTY);
        // The text merger catches the swap before any replacement of a raster is proposed.
        assertEquals(RemarkableMerge.Issue.STRUCTURE, merged.issue());
        assertNull(merged.cloudEdit());
        var comparison = RemarkableDiagramView.render(note, moved, base, painted).path("figures");
        assertEquals(4, comparison.size());
        assertTrue(comparison.get(0).has("diagram"));
        assertFalse(comparison.get(0).has("ink"));
        assertFalse(comparison.get(1).has("ink"));
        assertFalse(comparison.get(2).has("source"));
        assertTrue(comparison.get(2).has("previous"));
        assertTrue(comparison.get(2).has("ink"));
        assertFalse(comparison.get(3).has("ink"));
        var invalid = (BRANCH.replace("flowchart LR", "broken LR") + "\r\n\r\n" + other).getBytes(UTF_8);
        var first = RemarkableDiagramView.render(note, invalid, base, painted).path("figures").get(0);
        assertTrue(first.path("unavailable").asBoolean());
        assertFalse(first.has("diagram"));
        assertEquals(comparison.get(2).get("previous"), first.get("previous"));
        assertEquals(comparison.get(2).get("ink"), first.get("ink"));
        var erased = RemarkableDiagramView.render(note, source, base, original.notebook()).path("figures").get(0);
        assertFalse(erased.has("ink"));
    }

    @Test void unsupportedDiagramEditsCannotReplaceTheOnlyGoodRendering() throws Exception {
        var source = PLANT.getBytes(UTF_8);
        var original = propose(source);
        assertEquals(1, original.figures().size());
        var copy = RemarkableCopy.prepare(note, source, original.notebook(), RemarkablePanels.EMPTY, original.figures()).open();
        for (String line : List.of("!include /private.puml", "!includeurl https://example.invalid/graph",
                "Alice -> Bob: <img:secret>", "Alice ->", "skinparam shadowing false")) {
            var edit = PLANT.replace("Alice -> Bob: Hei", line).getBytes(UTF_8);
            assertTrue(propose(edit).figures().isEmpty());
            var merged = RemarkableMerge.compare(note, copy, edit, original.notebook(), UUID.randomUUID(), RemarkablePanels.EMPTY);
            assertEquals(RemarkableMerge.Issue.LAYOUT, merged.issue());
            assertNull(merged.cloudEdit());
            assertArrayEquals(source, copy.source());
            assertEquals(original.notebook().original(), copy.notebook().original());
        }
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
