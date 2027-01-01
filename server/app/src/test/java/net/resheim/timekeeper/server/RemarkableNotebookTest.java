package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ReadOnlyBufferException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RemarkableNotebookTest {
    @TempDir Path directory;
    private static final UUID DOC = UUID.randomUUID(), A = UUID.randomUUID(), B = UUID.randomUUID();
    private static final String FIRST = DOC + "/" + A, SECOND = DOC + "/" + B;
    private static final String CONTENT = """
            {"formatVersion":2,"fileType":"notebook","pageCount":2,"cPages":{"pages":[
             {"id":"%s","idx":{"value":"ba"}},{"id":"%s","idx":{"value":"bb"}}]}}
            """.formatted(A, B);
    private static final byte[] HEADER = "reMarkable .lines file, version=6          ".getBytes(UTF_8);
    // Synthetic image declarations and table quad from scripts/remarkable/check.sh --images.
    private static final byte[] DECLARATIONS = Base64.getDecoder().decode(
            "gQAAAAADAw4cfAAAAAIMOQAAAAMILMuZF7RKoLvifd274+wcFAAAAB8B2AQsCwAAAAkBdGFibGUucG5nLAsAAAAfAdgELAIA"
            + "AAARAAw4AAAABfUNGAPwaESgO1H1GYRcgRwTAAAAHwHiBCwKAAAACAFmb3RvLnBuZywLAAAAHwHiBCwCAAAAEQA=");
    private static final byte[] TABLE = Base64.getDecoder().decode(
            "nwAAAAACAg8fAAsvAdkEPwH0A08AAFQAAAAAbIcAAAAHHBkAAAAfAdkELBAAAAADCCzLmRe0SqC74n3du+PsLwHZBDxBAAAA"
            + "EAAAyMMAgGhEAAAAAAAAAAAAAKDCAIBoRAAAgD8AAAAAAACgwgBAg0QAAIA/AACAPwAAyMMAQINEAAAAAAAAgD9MGQAAAAYA"
            + "AAAAAQAAAAIAAAACAAAAAwAAAAAAAAA=");
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
    static byte[] image() { return PNG.clone(); }

    // Synthetic v6 records encoded independently with the pinned rmscene fixture writer. Runs are
    // deliberately out of order and include a two-character tombstone and two formatting markers.
    private static final byte[] AUTHORS = Base64.getDecoder().decode("GQAAAAABAQkBDBMAAAAQfYtjAbp8zEW4avVPPMhg3AEA");
    private static final String TEXT = "11010000000101071f00002cef0000001cd30000001cce00000007"
            + "0c1b0000002f013c3f013b4f000054000000006c0800000006010a53616d650a"
            + "0c1d0000002f01373f01184f013b54000000006c0a0000000801c39879f09f98800a"
            + "0c1a0000002f01103f00004f011554000000006c07000000050153616d650a"
            + "0c0e0000002f01153f01144f01175402000000"
            + "0c1a0000002f01173f01164f011854000000006c0700000000012401000000"
            + "0c1a0000002f01183f01174f013754000000006c0700000000012402000000"
            + "0c160000002f013b3f013a4f013c54000000006c03000000010141"
            + "2c120000001c0d0000000100001f010f2c0200000011013c100000000000000000407dc00000000000406d404400006a44";
    private static final String PLAIN = "Same\nØy😀\nA\nSame\n";
    private final RemarkableSource.Identity note = new RemarkableSource.Identity("alice", UUID.randomUUID(), DOC);
    private static final String ROOT = "1c000000000102021f00012c0a0000001f00002c0200000000013c050000001f00002101";
    private static final String LAYER = "23000000000102021f000b2c110000001f000c2c0900000007014c617965722031"
            + "3c050000001f00002101";
    private static final String CHILD = "1a000000000101041f00012f000d3f00004f000054000000006c04000000022f000b";
    private static final String STROKE = "62000000000202051f000b2f01f4033f00004f000054000000006c4b00000003"
            + "1411000000240000000038000000000000f03f44000000005c2a0000000000964300009643140008002d80"
            + "00009b4300009b43140008002d800000a54300008c43140008002d806f0001";
    private static final String ERASED = "12000000000202051f000b2f01f4033f00004f00005401000000";

    private static byte[] page(byte[]... blocks) {
        var data = new ByteArrayOutputStream();
        data.writeBytes(HEADER);
        for (var block : blocks) data.writeBytes(block);
        return data.toByteArray();
    }

    private static Map<String, byte[]> members() {
        var map = new LinkedHashMap<String, byte[]>();
        map.put(SECOND + ".rm", page());
        map.put(DOC + ".metadata", "{\"type\":\"DocumentType\"}".getBytes(UTF_8));
        map.put(DOC + ".content", CONTENT.getBytes(UTF_8));
        map.put(FIRST + "/table.png", PNG);
        map.put(FIRST + "/foto.png", PNG);
        byte[] unknown = HexFormat.of().parseHex("06000000000203fa6f7061717565");
        byte[] deleted = HexFormat.of().parseHex("120000000002020f1f000b2f01ac023f00004f00005403000000");
        map.put(FIRST + ".rm", page(DECLARATIONS, unknown, deleted, TABLE));
        map.put(DOC + "/future.bin", new byte[]{3, 1, 4});
        return map;
    }

    private Path write(Map<String, byte[]> members) throws IOException {
        Path file = directory.resolve("private.rmdoc");
        try (var zip = new ZipOutputStream(Files.newOutputStream(file))) {
            for (var member : members.entrySet()) {
                zip.putNextEntry(new ZipEntry(member.getKey()));
                zip.write(member.getValue());
                zip.closeEntry();
            }
            zip.setComment("retain exact ZIP metadata");
        }
        return file;
    }

    private void rejected(Map<String, byte[]> members) throws IOException {
        Path file = write(members);
        var failure = assertThrows(IOException.class, () -> RemarkableNotebook.read(file));
        assertEquals("Invalid or unsupported reMarkable notebook", failure.getMessage());
        assertNull(failure.getCause());
    }

    private RemarkableNotebook withText(String hex) throws IOException {
        var map = members();
        map.put(FIRST + ".rm", page(DECLARATIONS, HexFormat.of().parseHex(hex), TABLE, AUTHORS));
        return RemarkableNotebook.read(write(map));
    }

    private RemarkableNotebook graphics(String records, byte[] image) throws IOException {
        var map = members();
        map.put(FIRST + ".rm", page(AUTHORS, DECLARATIONS, HexFormat.of().parseHex(records), image));
        return RemarkableNotebook.read(write(map));
    }

    /** Reuse the independently encoded scene records in the two-client worker tests. */
    static RemarkableNotebook sketch(UUID document, UUID parent, boolean mixed, boolean erased) throws IOException {
        var files = new LinkedHashMap<String, byte[]>();
        var first = document + "/" + A;
        files.put(document + ".metadata", JsonValues.object().put("type", "DocumentType")
                .put("visibleName", "Sketch").put("parent", parent.toString()).put("lastModified", "1000")
                .toString().getBytes(UTF_8));
        files.put(document + ".content", CONTENT.getBytes(UTF_8));
        files.put(document + "/" + B + ".rm", page());
        var records = HexFormat.of().parseHex(ROOT + LAYER + CHILD + (erased ? ERASED : STROKE) + (mixed ? TEXT : ""));
        if (mixed) {
            files.put(first + ".rm", page(AUTHORS, DECLARATIONS, records, TABLE));
            files.put(first + "/table.png", PNG);
            files.put(first + "/foto.png", PNG);
        } else {
            files.put(first + ".rm", page(AUTHORS, records));
        }
        return RemarkableNotebook.assemble(files);
    }

    /** A synthetic pen on top of image item 1:601. Preserve all the writer's other records. */
    static RemarkableNotebook annotate(RemarkableNotebook original, UUID page) throws IOException {
        var files = new LinkedHashMap<String, byte[]>();
        String name = original.document() + "/" + page + ".rm";
        for (var member : original.memberNames()) files.put(member, RemarkableReview.bytes(original.member(member)));
        var scene = new ByteArrayOutputStream();
        scene.writeBytes(files.get(name));
        var placed = original.pages().stream().filter(p -> page.equals(p.id())).findFirst().orElseThrow();
        // On a picture page the stroke follows the placement. On a text page it is the first layer item.
        String stroke = placed.placements().isEmpty() ? STROKE
                : "63" + STROKE.substring(2).replaceFirst("3f0000", "3f01d904");
        scene.writeBytes(HexFormat.of().parseHex(stroke));
        files.put(name, scene.toByteArray());
        return RemarkableNotebook.assemble(files);
    }

    @Test void onlyStripsTheMappedPreviewTailAndLeavesIdenticalUserLinksInTheBody() throws Exception {
        var book = graphics(ROOT + LAYER + CHILD + STROKE + TEXT, TABLE);
        var panels = RemarkablePanels.render(book);
        var source = panels.append(PLAIN.getBytes(UTF_8));
        var copy = RemarkableCopy.prepare(note, source, book, panels).open();
        assertArrayEquals(PLAIN.getBytes(UTF_8), copy.typed(source));
        assertEquals(1, copy.previews().size());
        assertEquals(1, copy.previews().getFirst().images());
        var user = ("![[description.png]]\r\n![[" + copy.previews().getFirst().filename() + "]]").getBytes(UTF_8);
        assertArrayEquals(user, copy.typed(panels.append(user)));
        assertThrows(IOException.class, () -> copy.typed(user));
        var repeated = RemarkableMerge.compare(note, copy, source, book, UUID.randomUUID(), panels);
        assertEquals(RemarkableMerge.Issue.NONE, repeated.issue());
        assertNull(repeated.localEdit());
        assertNull(repeated.cloudEdit());
        assertFalse(repeated.remember());
        assertEquals(RemarkableMerge.Issue.LAYOUT,
                RemarkableMerge.compare(note, copy, user, book, UUID.randomUUID(), panels).issue());
    }

    private static java.awt.image.BufferedImage raster(RemarkablePreview.Panel panel) throws IOException {
        var bytes = new byte[panel.png().remaining()];
        panel.png().get(bytes);
        assertThrows(ReadOnlyBufferException.class, () -> panel.png().put(0, (byte) 0));
        return ImageIO.read(new ByteArrayInputStream(bytes));
    }

    @Test void createsTheIndependentPlainSceneAndKeepsPrivateFrontmatterOutOfItsMembers() throws Exception {
        var author = UUID.fromString("01638b7d-7cba-45cc-b86a-f54f3cc860dc");
        var parent = UUID.randomUUID();
        var literal = "aÆ\nAb😄\n";
        var source = ("\ufeff---\r\nprivate: true\r\n---\r\n" + literal.replace("\n", "\r\n")).getBytes(UTF_8);
        var book = RemarkableNewNotebook.create(note, A, author, parent, "Blå «dag»", 123, source);
        var scene = book.member(FIRST + ".rm");
        var raw = new byte[scene.remaining()];
        scene.get(raw);
        // SHA-256 of rmscene 0.8.0 simple_text_document(literal, AUTHOR), encoded as in probe.py.
        assertEquals("4fe3f5154207060b3b6470f5bafb53647d9329be70ed522af15d40f42dd87819",
                JournalMarkdown.hash(raw));
        assertEquals(book.original(), RemarkableNewNotebook.create(note, A, author, parent,
                "Blå «dag»", 123, literal.getBytes(UTF_8)).original());
        var metadata = JsonValues.MAPPER.readTree(UTF_8.decode(book.member(DOC + ".metadata")).toString());
        assertEquals(parent.toString(), metadata.path("parent").asText());
        assertEquals("Blå «dag»", metadata.path("visibleName").asText());
        var read = RemarkableText.read(book);
        assertArrayEquals(literal.getBytes(UTF_8), read.initialSource(note).orElseThrow());
        assertEquals(author, read.bind(note, source).spans().get(1).anchor().author());
        assertTrue(RemarkablePreview.render(book, A).isEmpty());
        byte[] revised = ("\ufeff---\r\nprivate: true\r\n---\r\naÆ\r\n- [x] [[Øya]] 😄\r\n").getBytes(UTF_8);
        var changed = RemarkableTextEdit.propose(book, note, source, read.bind(note, source), revised,
                UUID.randomUUID()).orElseThrow();
        assertArrayEquals(revised, RemarkableText.read(changed).patch(note, source, read.bind(note, source)).orElseThrow());
    }

    @Test void appendsParagraphsOnlyAfterAllExistingLinesOnAnUnambiguousLastPage() throws Exception {
        byte[] source = "Same\r\nSame".getBytes(UTF_8);
        var book = RemarkableNewNotebook.create(note, A, UUID.randomUUID(), UUID.randomUUID(), "Draft", 0, source);
        var baseline = RemarkableText.read(book).bind(note, source);
        var operation = UUID.randomUUID();
        byte[] revised = "Same\r\nSame\r\nØy😀\r\n\r\nSame".getBytes(UTF_8);
        var changed = RemarkableTextEdit.propose(book, note, source, baseline, revised, operation).orElseThrow();
        var read = RemarkableText.read(changed);
        assertArrayEquals(revised, read.patch(note, source, baseline).orElseThrow());
        var map = read.bind(note, revised);
        assertEquals(new RemarkableSource.Anchor(A, operation, 5), map.spans().get(3).anchor());
        var more = "Same\r\nSame\r\nØy😀\r\n\r\nSame!".getBytes(UTF_8);
        assertTrue(RemarkableTextEdit.propose(changed, note, revised, map, more, UUID.randomUUID()).isPresent());
        var ambiguous = withText(TEXT);
        var prior = PLAIN.getBytes(UTF_8);
        assertThrows(RemarkableSource.Conflict.class, () -> RemarkableTextEdit.propose(ambiguous, note, prior,
                RemarkableText.read(ambiguous).bind(note, prior), (PLAIN + "\nextra").getBytes(UTF_8), operation));
    }

    @Test void refusesInvalidOrOversizedNewTextWithoutPublishingAnEmptyNotebook() {
        for (byte[] source : List.of(new byte[0], "---\nowner: private\n---\n".getBytes(UTF_8),
                new byte[]{(byte) 0xff}, "x".repeat(1_048_577).getBytes(UTF_8), "\n".repeat(65_536).getBytes(UTF_8)))
            assertThrows(RemarkableSource.Conflict.class, () -> RemarkableNewNotebook.create(note, A, UUID.randomUUID(),
                    UUID.randomUUID(), "Draft", 123, source));
    }

    private static byte[] unchangedRecords(RemarkableNotebook book) throws IOException {
        var records = new ByteArrayOutputStream();
        RemarkableScene.visit(book.member(FIRST + ".rm"), (tag, body) -> {
            if (tag >>> 24 == 7 || tag >>> 24 == 9 || tag >>> 24 == 10) return;
            records.writeBytes(ByteBuffer.allocate(8).putInt(tag).putInt(body.remaining()).array());
            while (body.hasRemaining()) records.write(body.get());
        });
        return records.toByteArray();
    }

    @Test void proposesTwoIndependentTextEditsWithoutRebuildingInkOrReplacingTheOriginal() throws Exception {
        String info = "140000000000010a1401000000240200000034110000004405000000";
        var book = graphics(ROOT + LAYER + CHILD + STROKE + TEXT + info, TABLE);
        var bytes = ByteBuffer.wrap(Files.readAllBytes(directory.resolve("private.rmdoc")));
        String header = "\ufeff---\r\ncustom: preserve\r\n---\r\n";
        String original = header + PLAIN.replace("\n", "\r\n");
        byte[] source = original.getBytes(UTF_8);
        var baseline = RemarkableText.read(book).bind(note, source);
        UUID operation = UUID.randomUUID();
        byte[] headerOnly = original.replace("preserve", "changed").getBytes(UTF_8);
        assertTrue(RemarkableTextEdit.propose(book, note, source, baseline, headerOnly, operation).isEmpty());
        String first = original.replace("Øy😀", "Øya 😀 **[[før]]**");
        byte[] edited = first.getBytes(UTF_8);
        var changed = RemarkableTextEdit.propose(book, note, source, baseline, edited, operation).orElseThrow();
        // An interrupted attempt can recreate the identical candidate without inventing another identity.
        assertEquals(changed.original(),
                RemarkableTextEdit.propose(book, note, source, baseline, edited, operation).orElseThrow().original());
        assertArrayEquals(edited, RemarkableText.read(changed).patch(note, source, baseline).orElseThrow());
        var resumed = RemarkableText.read(changed).bind(note, edited);
        byte[] second = first.replace("A\r\nSame", "A\r\nSærlig").getBytes(UTF_8);
        assertThrows(RemarkableSource.Conflict.class,
                () -> RemarkableTextEdit.propose(changed, note, edited, resumed, second, operation));
        var again = RemarkableTextEdit.propose(changed, note, edited, resumed, second, UUID.randomUUID()).orElseThrow();
        assertArrayEquals(second, RemarkableText.read(again).patch(note, source, baseline).orElseThrow());
        assertTrue(RemarkableTextEdit.propose(again, note, second, RemarkableText.read(again).bind(note, second),
                second, UUID.randomUUID()).isEmpty());
        assertArrayEquals(unchangedRecords(book), unchangedRecords(again));
        assertEquals(book.pages(), again.pages());
        assertEquals(RemarkablePreview.render(book, A), RemarkablePreview.render(again, A));
        for (String member : members().keySet())
            if (!member.equals(FIRST + ".rm")) assertEquals(book.member(member), again.member(member));
        assertEquals(bytes, book.original());
    }

    @Test void tombstonesCharactersAndKeepsTheActualNewlinesOfBlankAndRepeatedParagraphs() throws Exception {
        var book = withText(TEXT);
        byte[] original = PLAIN.getBytes(UTF_8);
        var map = RemarkableText.read(book).bind(note, original);
        for (String value : List.of(PLAIN.replace("A\nSame", "\nSame"), PLAIN.replace("Øy😀", "Ø😀"),
                "Start " + PLAIN, PLAIN + "Last", PLAIN.replace("Øy😀", "👨‍👩‍👧‍👦"),
                PLAIN.replace("Øy😀", "æ".repeat(60_000)))) {
            byte[] target = value.getBytes(UTF_8);
            var result = RemarkableTextEdit.propose(book, note, original, map, target, UUID.randomUUID()).orElseThrow();
            assertArrayEquals(target, RemarkableText.read(result).patch(note, original, map).orElseThrow());
            assertEquals(map.spans().stream().map(RemarkableSource.Span::anchor).toList(),
                    RemarkableText.read(result).bind(note, target).spans().stream().map(RemarkableSource.Span::anchor).toList());
        }
    }

    @Test void declinesStaleAmbiguousAndUnknownNativeEdits() throws Exception {
        var book = withText(TEXT);
        byte[] original = PLAIN.getBytes(UTF_8);
        var map = RemarkableText.read(book).bind(note, original);
        for (String value : List.of(PLAIN.replace("Øy", "Ø\ny"), PLAIN.replace("A\n", ""),
                PLAIN.replace("Øy😀\nA", "A\nØy😀"), PLAIN.replace("A\n", "\r"))) {
            assertThrows(RemarkableSource.Conflict.class, () -> RemarkableTextEdit.propose(book, note, original,
                    map, value.getBytes(UTF_8), UUID.randomUUID()));
        }
        byte[] target = PLAIN.replace("A", "EDIT").getBytes(UTF_8);
        assertThrows(RemarkableSource.Conflict.class,
                () -> RemarkableTextEdit.propose(book, note, target, map, original, UUID.randomUUID()));
        for (var extra : List.of("06000000000203fa6f7061717565", "140000000000010a1401000000240200000034100000004405000000")) {
            var unsupported = withText(TEXT + extra);
            assertThrows(RemarkableSource.Conflict.class,
                    () -> RemarkableTextEdit.propose(unsupported, note, original, map, target, UUID.randomUUID()));
            assertEquals(ByteBuffer.wrap(Files.readAllBytes(directory.resolve("private.rmdoc"))), unsupported.original());
        }
    }

    @Test void mergesNewInkOnAnotherPageButBlocksTextReflowNearPenOrImageContent() throws Exception {
        byte[] source = PLAIN.getBytes(UTF_8);
        byte[] revised = PLAIN.replace("Øy😀", "Øy med en lang, ny linje 😀").getBytes(UTF_8);
        var mixed = graphics(ROOT + LAYER + CHILD + STROKE + TEXT, TABLE);
        var blocked = RemarkableMerge.compare(note, source, mixed, RemarkableText.read(mixed).bind(note, source),
                revised, mixed, UUID.randomUUID());
        assertEquals(RemarkableMerge.Issue.LAYOUT, blocked.issue());
        assertNull(blocked.localEdit());
        assertNull(blocked.cloudEdit());
        var parts = members();
        parts.put(FIRST + ".rm", page(AUTHORS, HexFormat.of().parseHex(TEXT)));
        var prior = RemarkableNotebook.read(write(parts));
        parts.put(SECOND + ".rm", page(AUTHORS, HexFormat.of().parseHex(ROOT + LAYER + CHILD + STROKE)));
        var peer = RemarkableNotebook.read(write(parts));
        var base = RemarkableText.read(prior).bind(note, source);
        var result = RemarkableMerge.compare(note, source, prior, base, revised, peer, UUID.randomUUID());
        assertEquals(RemarkableMerge.Issue.NONE, result.issue());
        assertEquals(peer.member(SECOND + ".rm"), result.cloudEdit().member(SECOND + ".rm"));
        assertEquals(1, RemarkablePreview.render(result.cloudEdit(), B).getFirst().strokes());
        var inkOnly = RemarkableMerge.compare(note, source, prior, base, source, peer, UUID.randomUUID());
        assertTrue(inkOnly.remember());
        assertNull(inkOnly.localEdit());
        assertNull(inkOnly.cloudEdit());
    }

    @Test void holdsADeletedParagraphStillTargetedByTheParentOfAnInkLayer() throws Exception {
        // The independent v6 writer attached the parent to the newline before the second "Same" (1:60).
        var root = "52000000000102021f00012c0a0000001f00002c0200000000013c050000001f00002101"
                + "7c070000001f01a0062f013c8c01060000001f01a10621029c01090000001f01a2062400000f42ac01090000001f01a306240000eac3";
        var prior = graphics(root + LAYER + CHILD + STROKE + TEXT, new byte[0]);
        var original = PLAIN.getBytes(UTF_8);
        var shorter = PLAIN.replace("A\nSame\n", "A\n").getBytes(UTF_8);
        var baseline = RemarkableText.read(prior).bind(note, original);
        var peer = RemarkableTextEdit.propose(prior, note, original, baseline, shorter, UUID.randomUUID()).orElseThrow();
        var panels = RemarkablePanels.render(prior);
        var source = panels.append(original);
        var copy = RemarkableCopy.prepare(note, source, prior, panels).open();
        var current = RemarkablePanels.render(peer);
        assertEquals(panels.links(), current.links());
        var held = RemarkableMerge.compare(note, copy, source, peer, UUID.randomUUID(), current);
        assertEquals(RemarkableMerge.Issue.LAYOUT, held.issue());
        assertNull(held.localEdit());
        assertNull(held.cloudEdit());
        assertFalse(held.remember());
        assertNull(RemarkableReview.rebase(note, copy, source, peer));

        var retained = RemarkableCopy.variant(note, source, peer).openVariant();
        var review = new RemarkableReview(note, copy, retained, source, peer, "\"ink\"", true, null);
        var data = review.page("Ink", "LAYOUT", false, 0, null).body();
        assertEquals(0, data.path("detachedPage").asInt(-1));
        assertFalse(data.path("canUseLocal").asBoolean());
        assertTrue(data.path("canUseCloud").asBoolean());
        var choice = review.choose(JsonValues.object().put("choice", "CLOUD"), "\"ink\"");
        assertTrue(choice.accepted());
        assertArrayEquals(current.append(shorter), choice.target());
        assertEquals(peer.original(), choice.next().open().notebook().original());
        assertEquals(prior.original(), copy.notebook().original());
    }

    @Test void rendersInkAndPlacedPixelsInOneGroupWithoutInventingText() throws Exception {
        var book = graphics(ROOT + LAYER + CHILD + STROKE, TABLE);
        var panels = RemarkablePreview.render(book, A);
        assertEquals(1, panels.size());
        var panel = panels.getFirst();
        assertEquals(1, panel.strokes());
        assertEquals(1, panel.images());
        assertFalse(panel.anchored());
        var image = raster(panel);
        assertEquals(755, image.getWidth());
        assertEquals(795, image.getHeight());
        assertEquals(0xffffff, image.getRGB(1, 1) & 0xffffff);
        assertNotEquals(0xffffff, image.getRGB(722, 43) & 0xffffff);
        assertEquals(0, image.getRGB(40, 710) & 0xffffff);
        assertTrue(RemarkableText.read(book).initialSource(note).isEmpty());
        assertEquals(panels, RemarkablePreview.render(book, A));
        assertTrue(RemarkablePreview.render(book, B).isEmpty());
    }

    @Test void respectsLayerVisibilityAndTombstonesAndKeepsTheSource() throws Exception {
        var hidden = graphics(ROOT.replace("2101", "2100") + LAYER + CHILD + STROKE, TABLE);
        assertTrue(RemarkablePreview.render(hidden, A).isEmpty());
        assertEquals(1, hidden.pages().getFirst().strokeRecords());
        var erased = graphics(ROOT + LAYER + CHILD + ERASED, TABLE);
        var panel = RemarkablePreview.render(erased, A).getFirst();
        assertEquals(0, panel.strokes());
        assertEquals(1, panel.images());
        assertEquals(344, raster(panel).getWidth());
        var ink = graphics(ROOT + LAYER + CHILD + STROKE, new byte[0]);
        assertEquals(1, RemarkablePreview.render(ink, A).getFirst().strokes());
        assertEquals(ByteBuffer.wrap(Files.readAllBytes(directory.resolve("private.rmdoc"))), ink.original());
    }

    @Test void rejectsUnresolvedLayersUnsupportedToolsAndNonFiniteOrExcessiveGeometry() throws Exception {
        for (String records : List.of(ROOT + LAYER + STROKE, ROOT + LAYER + CHILD + STROKE + STROKE,
                ROOT + LAYER + CHILD + STROKE.replace("14110000", "14060000"),
                ROOT + LAYER + CHILD + STROKE.replace("00009643", "0000807f"),
                ROOT + LAYER + CHILD + STROKE.replace("14000800", "1400ffff"),
                ROOT + LAYER + CHILD + STROKE.replace("00020205", "00020305"))) {
            var book = graphics(records, TABLE);
            var failure = assertThrows(IOException.class, () -> RemarkablePreview.render(book, A));
            assertEquals("Cannot preview this reMarkable page", failure.getMessage());
            assertNull(failure.getCause());
            assertEquals(ByteBuffer.wrap(Files.readAllBytes(directory.resolve("private.rmdoc"))), book.original());
        }
        byte[] moved = TABLE.clone();
        moved[HexFormat.of().formatHex(TABLE).indexOf("0000c8c3") / 2 + 2] ^= 1;
        var tilted = graphics(ROOT + LAYER + CHILD + STROKE, moved);
        assertThrows(IOException.class, () -> RemarkablePreview.render(tilted, A));
    }

    @Test void importsInNativeOrderAndPatchesOnlyTheMappedParagraph() throws Exception {
        var original = withText(TEXT);
        var typed = RemarkableText.read(original);
        assertArrayEquals(PLAIN.getBytes(UTF_8), typed.initialSource(note).orElseThrow());
        String start = "\ufeff---\r\nprivate: !opaque\r\n...\r\nSame\r\nØy😀\nA\r\n";
        byte[] source = (start + "Same\n").getBytes(UTF_8);
        var base = typed.bind(note, source);
        assertEquals(new RemarkableSource.Anchor(A, UUID.fromString("01638b7d-7cba-45cc-b86a-f54f3cc860dc"), 58),
                base.spans().get(2).anchor());
        assertTrue(typed.patch(note, source, base).isEmpty());
        assertThrows(RemarkableSource.Conflict.class, () -> typed.bind(note, (start + "other\n").getBytes(UTF_8)));
        var other = new RemarkableSource.Identity(note.owner(), note.entry(), UUID.randomUUID());
        assertThrows(RemarkableSource.Conflict.class, () -> typed.initialSource(other));

        // The second "Same" occurs first in the wire order.
        var edited = RemarkableText.read(withText(TEXT.replaceFirst("53616d65", "4e657874")));
        var mapper = JsonValues.MAPPER;
        var restored = mapper.readValue(mapper.writeValueAsBytes(base), RemarkableSource.Baseline.class);
        byte[] next = edited.patch(note, source, restored).orElseThrow();
        assertArrayEquals((start + "Next\n").getBytes(UTF_8), next);
        assertTrue(edited.patch(note, next, edited.bind(note, next)).isEmpty());
        assertEquals(1, original.pages().getFirst().placements().size());
        assertArrayEquals(PLAIN.getBytes(UTF_8), RemarkableText.read(original).initialSource(note).orElseThrow());
    }

    @Test void distinguishesInkOnlyPagesAndFollowsManifestOrder() throws Exception {
        var map = members();
        var graphics = RemarkableText.read(RemarkableNotebook.read(write(map)));
        assertTrue(graphics.initialSource(note).isEmpty());
        byte[] source = PLAIN.getBytes(UTF_8);
        var base = RemarkableText.read(withText(TEXT)).bind(note, source);
        assertThrows(RemarkableSource.Conflict.class, () -> graphics.patch(note, source, base));
        map.put(FIRST + ".rm", page(AUTHORS, HexFormat.of().parseHex(TEXT)));
        map.put(SECOND + ".rm", page(AUTHORS, HexFormat.of().parseHex(TEXT.replace("53616d65", "50616765"))));
        var both = RemarkableText.read(RemarkableNotebook.read(write(map)));
        byte[] initial = both.initialSource(note).orElseThrow();
        assertEquals(PLAIN + "\n" + PLAIN.replace("Same", "Page"), new String(initial, UTF_8));
        assertEquals(B, both.bind(note, initial).spans().getLast().anchor().page());
        assertThrows(RemarkableSource.Conflict.class, () -> both.patch(note, source, base));
    }

    @Test void refusesAmbiguousOrdersInvalidUtf8AndExcessiveTombstonesButRetainsTheOriginal() throws Exception {
        for (String invalid : List.of(TEXT + TEXT, TEXT.replace("00010107", "00010207"),
                TEXT.replace("2f013c", "2f023c"), TEXT.replace("2f013c", "2f013a"),
                TEXT.replace("4f013c", "4f017f"), TEXT.replace("4f0000", "4f0110"),
                TEXT.replace("3f013b", "3f0000").replace("4f013c", "4f0000"),
                TEXT.replace("c39879", "ff9879"), TEXT.replace("5402000000", "54ffffff7f"))) {
            var book = withText(invalid);
            var error = assertThrows(IOException.class, () -> RemarkableText.read(book));
            assertEquals("Invalid or unsupported reMarkable text", error.getMessage());
            assertNull(error.getCause());
            assertEquals(ByteBuffer.wrap(Files.readAllBytes(directory.resolve("private.rmdoc"))), book.original());
        }
    }

    @Test void keepsOriginalArchiveAndResolvesLivePlacementsInManifestOrder() throws Exception {
        var input = members();
        Path file = write(input);
        byte[] exact = Files.readAllBytes(file);
        var book = RemarkableNotebook.read(file);
        Files.delete(file);
        assertEquals(DOC, book.document());
        assertEquals(List.of(A, B), book.pages().stream().map(RemarkableNotebook.Page::id).toList());
        assertEquals(ByteBuffer.wrap(exact), book.original());
        input.forEach((name, bytes) -> assertEquals(ByteBuffer.wrap(bytes), book.member(name)));
        assertThrows(ReadOnlyBufferException.class, () -> book.original().put((byte) 1));
        assertThrows(ReadOnlyBufferException.class, () -> book.member(FIRST + ".rm").put((byte) 2));
        assertTrue(book.pages().getLast().placements().isEmpty());
        var images = book.pages().getFirst().placements();
        assertEquals(1, images.size());
        var image = images.getFirst();
        assertEquals(UUID.fromString("cb2c0803-1799-4ab4-a0bb-e27dddbbe3ec"), image.asset());
        assertEquals(FIRST + "/table.png", image.member());
        assertEquals(new RemarkableScene.Vertex(-400, 930, 0, 0), image.vertices().getFirst());
        assertEquals(new RemarkableScene.Vertex(-80, 1050, 1, 1), image.vertices().get(2));
    }

    @Test void refusesMissingAndAmbiguousPagesInsteadOfInferringOrder() throws Exception {
        for (String manifest : List.of(CONTENT.replace(B.toString(), A.toString()),
                CONTENT.replace("bb", "aa"), CONTENT.replace("\"pageCount\":2", "\"pageCount\":3"),
                CONTENT.replace("\"formatVersion\":2", "\"formatVersion\":1,\"formatVersion\":2"),
                CONTENT.replace("\"formatVersion\":2", "\"formatVersion\":3"), CONTENT + "{}")) {
            var map = members();
            map.put(DOC + ".content", manifest.getBytes(UTF_8));
            rejected(map);
        }
        var map = members();
        map.remove(SECOND + ".rm");
        rejected(map);
        map = members();
        map.put(DOC + "/" + UUID.randomUUID() + ".rm", page());
        rejected(map);
    }

    @Test void refusesUnsafeNamesTruncationAndExcessiveRecords() throws Exception {
        for (String name : List.of("../secret", "/private", "x\\y", "c:secret", "x//z", "./s")) {
            var map = members();
            map.put(DOC + "/" + name, new byte[]{1});
            rejected(map);
        }
        var map = members();
        map.put(FIRST + ".rm", page(HexFormat.of().parseHex("ffffff7f00010105")));
        rejected(map);
        map = members();
        map.put(DOC + ".metadata", new byte[2 * 1024 * 1024 + 1]);
        rejected(map);
        Path file = write(members());
        Files.write(file, Arrays.copyOf(Files.readAllBytes(file), (int) Files.size(file) - 40));
        assertThrows(IOException.class, () -> RemarkableNotebook.read(file));
    }

    @Test void aLocalComparisonBoundsTheImageAndRemovesPrivateMetadata() throws Exception {
        var original = new java.awt.image.BufferedImage(1536, 384, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var bytes = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(original, "png", bytes));
        byte[] data = bytes.toByteArray();
        byte[] comment = "tEXtComment\0private document metadata".getBytes(UTF_8);
        var crc = new java.util.zip.CRC32();
        crc.update(comment);
        var file = ByteBuffer.allocate(data.length + comment.length + 8);
        file.put(data, 0, 33).putInt(comment.length - 4).put(comment).putInt((int) crc.getValue());
        file.put(data, 33, data.length - 33);
        var png = RemarkableReview.bytes(RemarkablePreview.thumbnail(file.array()));
        var decoded = ImageIO.read(new ByteArrayInputStream(png));
        assertEquals(512, decoded.getWidth());
        assertEquals(128, decoded.getHeight());
        assertFalse(new String(png, java.nio.charset.StandardCharsets.ISO_8859_1).contains("private document metadata"));
        file.put(46, (byte) (file.get(46) ^ 1));
        assertThrows(IOException.class, () -> RemarkablePreview.thumbnail(file.array()));
    }

    @Test void refusesMissingOrCorruptPngAndInvalidPlacement() throws Exception {
        var map = members();
        map.put(SECOND + "/table.png", map.remove(FIRST + "/table.png"));
        rejected(map);
        map = members();
        var bad = PNG.clone();
        bad[bad.length - 1] ^= 1;
        map.put(FIRST + "/table.png", bad);
        rejected(map);
        map = members();
        map.put(FIRST + ".rm", page(TABLE));
        rejected(map);
        map.put(FIRST + ".rm", page(DECLARATIONS, TABLE, TABLE));
        rejected(map);
        var truncated = TABLE.clone();
        truncated[4] = 1;
        map.put(FIRST + ".rm", page(DECLARATIONS, truncated));
        rejected(map);
    }
}
