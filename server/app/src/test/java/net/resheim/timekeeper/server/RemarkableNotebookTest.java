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

    private static java.awt.image.BufferedImage raster(RemarkablePreview.Panel panel) throws IOException {
        var bytes = new byte[panel.png().remaining()];
        panel.png().get(bytes);
        assertThrows(ReadOnlyBufferException.class, () -> panel.png().put(0, (byte) 0));
        return ImageIO.read(new ByteArrayInputStream(bytes));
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
