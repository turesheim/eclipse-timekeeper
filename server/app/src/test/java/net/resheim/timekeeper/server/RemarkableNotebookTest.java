package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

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
