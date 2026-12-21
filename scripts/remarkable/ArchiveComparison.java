import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

/** Read-only diagnostics for comparing synthetic tablet exports. Never authorizes a write. */
final class ArchiveComparison {
    private static final int MAX_PAGE = 32 * 1024 * 1024;
    private static final long MAX_TOTAL = 256L * 1024 * 1024;
    private static final byte[] HEADER = "reMarkable .lines file, version=6          "
            .getBytes(StandardCharsets.US_ASCII);

    private record Member(String digest, List<String> nonText) {}

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static List<String> nonText(byte[] page) throws IOException {
        ByteBuffer input = ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN);
        if (input.remaining() < HEADER.length || !input.slice(0, HEADER.length).equals(ByteBuffer.wrap(HEADER))) {
            throw new IOException("Unrecognized page version");
        }
        input.position(HEADER.length);
        List<String> hashes = new ArrayList<>();
        boolean hasText = false;
        while (input.hasRemaining()) {
            if (input.remaining() < 8 || hashes.size() >= 100000) {
                throw new IOException("Incomplete or excessive scene records");
            }
            int offset = input.position();
            long size = Integer.toUnsignedLong(input.getInt());
            int tag = input.getInt();
            if (size > input.remaining()) {
                throw new IOException("Truncated scene record");
            }
            input.position(input.position() + (int) size);
            if ((tag >>> 24) == 7) {
                if (hasText || tag != 0x07010100 || size == 0) {
                    throw new IOException("Ambiguous or unsupported text record");
                }
                hasText = true;
                hashes.add("root");
            } else {
                MessageDigest digest = sha256();
                digest.update(page, offset, input.position() - offset);
                hashes.add(HexFormat.of().formatHex(digest.digest()));
            }
        }
        return List.copyOf(hashes);
    }

    private static Map<String, Member> read(Path path) throws IOException {
        Map<String, Member> members = new HashMap<>();
        long remaining = MAX_TOTAL;
        try (ZipFile zip = new ZipFile(path.toFile())) {
            if (zip.size() > 10000) {
                throw new IOException("Too many archive members");
            }
            for (var entries = zip.entries(); entries.hasMoreElements();) {
                var entry = entries.nextElement();
                String name = entry.getName();
                if (members.containsKey(name) || entry.getSize() < 0 || entry.getSize() > remaining) {
                    throw new IOException("Duplicate member or excessive archive size");
                }
                boolean scene = name.endsWith(".rm");
                if (scene && entry.getSize() > MAX_PAGE) {
                    throw new IOException("Page exceeds diagnostic limit");
                }
                var digest = sha256();
                var crc = new java.util.zip.CRC32();
                var data = scene ? new java.io.ByteArrayOutputStream() : null;
                try (InputStream stream = zip.getInputStream(entry)) {
                    long expected = entry.getSize();
                    byte[] buffer = new byte[16384];
                    for (int n; (n = stream.read(buffer)) != -1;) {
                        if (n > expected) {
                            throw new IOException("Member larger than declared");
                        }
                        expected -= n;
                        remaining -= n;
                        digest.update(buffer, 0, n);
                        crc.update(buffer, 0, n);
                        if (scene) {
                            data.write(buffer, 0, n);
                        }
                    }
                    if (expected != 0 || crc.getValue() != entry.getCrc()) {
                        throw new IOException("Member checksum or length mismatch");
                    }
                }
                members.put(name, new Member(HexFormat.of().formatHex(digest.digest()),
                        scene ? nonText(data.toByteArray()) : null));
            }
        }
        if (members.values().stream().noneMatch(m -> m.nonText() != null)) {
            throw new IOException("No scene members");
        }
        return members;
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 2) {
            throw new IllegalArgumentException("Expected before.rmdoc and after.rmdoc");
        }
        var before = read(Path.of(args[0]));
        var after = read(Path.of(args[1]));
        if (!before.keySet().equals(after.keySet())) {
            throw new IOException("Member identities changed, review document, pages and assets");
        }
        int changed = 0;
        for (String name : before.keySet()) {
            Member previous = before.get(name);
            Member next = after.get(name);
            if (!previous.digest().equals(next.digest())) {
                if (previous.nonText() == null) {
                    throw new IOException("Non-scene member changed, review metadata, content and assets");
                }
                if (!previous.nonText().equals(next.nonText())) {
                    throw new IOException("Scene changed outside root text, review ink, layout and unknown records");
                }
                changed++;
            }
        }
        System.out.println("Changed root text blocks: " + changed + ". All other member payloads match.");
    }
}
