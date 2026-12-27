import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** Offline v6 experiment for #827. Never publishes or modifies input files. */
public final class SceneProbe {
    private static final byte[] HEADER = "reMarkable .lines file, version=6          "
            .getBytes(StandardCharsets.US_ASCII);
    private static final int ROOT_TEXT = 7;

    private record Span(int start, int end) {}

    // Like Primstav's overlay writer, retain entire unrelated blocks including
    // their version bytes. Reject incomplete framing even after finding text.
    private static Span locateText(byte[] scene) {
        ByteBuffer input = ByteBuffer.wrap(scene).order(ByteOrder.LITTLE_ENDIAN);
        if (input.remaining() < HEADER.length || !Arrays.equals(HEADER, 0, HEADER.length, scene, 0, HEADER.length)) {
            throw new IllegalArgumentException("Expected a v6 page");
        }
        input.position(HEADER.length);
        Span text = null;
        while (input.hasRemaining()) {
            int start = input.position();
            if (input.remaining() < 8) {
                throw new IllegalArgumentException("Incomplete block header");
            }
            long length = Integer.toUnsignedLong(input.getInt());
            byte reserved = input.get();
            byte minimum = input.get();
            byte current = input.get();
            byte type = input.get();
            if (length > input.remaining()) {
                throw new IllegalArgumentException("Incomplete block body");
            }
            input.position(input.position() + (int) length);
            if (type == ROOT_TEXT) {
                if (text != null || reserved != 0 || minimum != 1 || current != 1 || length == 0) {
                    throw new IllegalArgumentException("Ambiguous or unsupported root text");
                }
                text = new Span(start, input.position());
            }
        }
        if (text == null) {
            throw new IllegalArgumentException("Missing root text");
        }
        return text;
    }

    private static byte[] splice(byte[] original, byte[] edited) {
        Span old = locateText(original);
        Span replacement = locateText(edited);
        var output = new ByteArrayOutputStream();
        output.write(original, 0, old.start());
        output.write(edited, replacement.start(), replacement.end() - replacement.start());
        output.write(original, old.end(), original.length - old.end());
        return output.toByteArray();
    }

    private static byte[] surround(byte[] scene, byte[] block) {
        var output = new ByteArrayOutputStream();
        output.writeBytes(HEADER);
        output.writeBytes(block);
        output.write(scene, HEADER.length, scene.length - HEADER.length);
        output.writeBytes(block);
        return output.toByteArray();
    }

    private static void expectRejected(byte[] data) {
        try {
            locateText(data);
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Accepted unsafe scene framing");
    }

    private static byte[] withRoot(byte[] scene, byte[] root) {
        var output = new ByteArrayOutputStream();
        output.writeBytes(HEADER);
        output.writeBytes(root);
        return splice(scene, output.toByteArray());
    }

    private static String decode(byte[] page) {
        Span text = locateText(page);
        byte[] root = Arrays.copyOfRange(page, text.start(), text.end());
        StringBuilder visible = new StringBuilder();
        for (var run : TextReader.decode(root)) {
            visible.append(run.value());
        }
        return visible.toString();
    }

    private static void checkText(Path fixtures, byte[] original, NotebookFixture notebook) throws Exception {
        String source = Files.readString(fixtures.resolve("source.md"));
        boolean images = Files.exists(fixtures.resolve("foto.png"));
        int end = images ? source.indexOf("\n\n| Dag") : source.length();
        String body = source.substring(source.indexOf("# Blåbær"), end);
        if (!Arrays.equals(original, withRoot(original, PlainText.root(List.of(new PlainText.Run(16, body, 0)))))) {
            throw new AssertionError("Java root differs from independent fixture");
        }
        int offset = body.indexOf("Første");
        String prefix = body.substring(0, offset);
        String suffix = body.substring(offset + "Første".length());
        var before = new PlainText.Run(16, prefix, 0);
        var removed = new PlainText.Run(before.end() + 1, "", "Første".codePointCount(0, "Første".length()));
        var after = new PlainText.Run(removed.end() + 1, suffix, 0);
        // This framing experiment splices only type 7. Keep the scalar count correct in the untouched page info.
        var first = new PlainText.Run(501, "Midtre", 0);
        var second = new PlainText.Run(first.end() + 1, "Tredje", 0);
        byte[] one = withRoot(original, PlainText.root(List.of(before, removed, first, after)));
        byte[] two = withRoot(one, PlainText.root(List.of(before, removed,
                new PlainText.Run(first.start(), "", first.end() - first.start() + 1), second, after)));
        if (!decode(original).equals(body) || !decode(one).equals(prefix + "Midtre" + suffix)
                || !decode(two).equals(prefix + "Tredje" + suffix)) {
            throw new AssertionError("Java decoded unexpected text");
        }
        byte[] changed = two.clone();
        changed[locateText(two).end() - 1] ^= 1;
        try {
            decode(changed);
            throw new AssertionError("Unexpected geometry accepted");
        } catch (IllegalArgumentException expected) {
            // This fixture writer cannot preserve changed layout.
        }
        notebook.write(fixtures.resolve("original.rmdoc"), original, images);
        notebook.write(fixtures.resolve("java-1.rmdoc"), one, images);
        notebook.write(fixtures.resolve("java-2.rmdoc"), two, images);
        Files.write(fixtures.resolve("java-1.rm"), one, java.nio.file.StandardOpenOption.CREATE_NEW);
        Files.write(fixtures.resolve("java-2.rm"), two, java.nio.file.StandardOpenOption.CREATE_NEW);
        System.out.println("PASS: Java generated the reference root and two edits with tombstones");
    }

    public static void main(String[] args) throws Exception {
        Path fixtures = Path.of(args[0]);
        byte[] original = Files.readAllBytes(fixtures.resolve("original.rm"));
        var notebook = args.length == 2 && args[1].equals("--fresh")
                ? new NotebookFixture(UUID.randomUUID(), UUID.randomUUID()) : NotebookFixture.CLOUD;
        checkText(fixtures, original, notebook);
        byte[] opaque = HexFormat.of().parseHex("06000000000203fa6f7061717565");
        byte[] page = surround(original, opaque);
        for (String name : new String[]{"edit-1.rm", "edit-2.rm"}) {
            byte[] edited = Files.readAllBytes(fixtures.resolve(name));
            byte[] result = splice(page, edited);
            if (Arrays.equals(page, result) || !Arrays.equals(result, surround(edited, opaque))) {
                throw new AssertionError("Unexpected bytes after " + name);
            }
            page = result;
        }
        Span text = locateText(page);
        expectRejected(HEADER);
        expectRejected(surround(original, Arrays.copyOfRange(page, text.start(), text.end())));
        expectRejected(Arrays.copyOf(page, page.length - 1));
        expectRejected(Arrays.copyOf(page, page.length - opaque.length + 3));
        byte[] unsupported = page.clone();
        unsupported[text.start() + 6] = 2;
        expectRejected(unsupported);
        byte[] oversized = page.clone();
        Arrays.fill(oversized, HEADER.length, HEADER.length + 4, (byte) 0xff);
        expectRejected(oversized);
        System.out.println("PASS: Java preserved opaque records across two edits and rejected unsafe framing");
    }
}
