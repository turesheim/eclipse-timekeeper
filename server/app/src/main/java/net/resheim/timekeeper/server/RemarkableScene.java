package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.RemarkableNotebook.require;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.CRC32;

/** Inventory of v6 page records. The notebook retains the original records, including opaque tails. */
final class RemarkableScene {
    private static final byte[] HEADER = "reMarkable .lines file, version=6          "
            .getBytes(StandardCharsets.US_ASCII);

    static byte[] header() { return HEADER.clone(); }

    static final Item END = new Item(0, 0);
    static final UUID SYSTEM_AUTHOR = new UUID(0, 0);
    record Item(int author, long counter) {}
    record Vertex(float x, float y, float u, float v) {}
    record Placement(Item item, UUID asset, String member, List<Vertex> vertices) {
        Placement { vertices = List.copyOf(vertices); }
        @Override public String toString() { return "Placement[]"; }
    }

    private final Map<UUID, String> declarations = new HashMap<>();
    private final List<Placement> placements = new ArrayList<>();
    private final HashSet<String> checkedAssets = new HashSet<>();
    private final HashSet<Item> imageIds = new HashSet<>();
    private int strokeRecords;

    interface Visitor {
        void record(int tag, ByteBuffer body) throws IOException;
    }

    static void visit(ByteBuffer page, Visitor visitor) throws IOException {
        var data = page.slice().order(ByteOrder.LITTLE_ENDIAN);
        require(data.remaining() >= HEADER.length && data.slice(0, HEADER.length).equals(ByteBuffer.wrap(HEADER)));
        data.position(HEADER.length);
        for (int count = 0; data.hasRemaining(); count++) {
            require(count < 100_000);
            int length = data.getInt();
            int tag = data.getInt();
            visitor.record(tag, take(data, length));
        }
    }

    static RemarkableNotebook.Page read(UUID page, byte[] bytes, String folder, Map<String, byte[]> members)
            throws IOException {
        var scene = new RemarkableScene();
        var images = new ArrayList<ByteBuffer>();
        visit(ByteBuffer.wrap(bytes), (tag, body) -> {
            switch (tag >>> 24) {
                case 5 -> scene.strokeRecords++;
                case 14 -> {
                    require(tag == 0x0e030300);
                    scene.declare(body, folder, members);
                }
                case 15 -> {
                    require(tag == 0x0f020200 && images.size() < 4096);
                    images.add(body);
                }
                default -> { /* Leave all other scene content untouched. */ }
            }
        });
        for (var image : images) scene.place(image);
        return new RemarkableNotebook.Page(page, scene.strokeRecords, scene.placements);
    }

    private void declare(ByteBuffer data, String folder, Map<String, byte[]> members) throws IOException {
        var list = nested(data, 0x1c);
        int count = count(list);
        require(count <= 4096 - declarations.size());
        for (int i = 0; i < count; i++) {
            var entry = nested(list, 0x0c);
            UUID key = uuid(entry);
            var name = nested(entry, 0x1c);
            id(name, 0x1f);
            var value = nested(name, 0x2c);
            int length = count(value);
            require(length > 0 && length <= 255 && value.get() == 1 && value.remaining() == length);
            String filename = StandardCharsets.UTF_8.newDecoder().decode(value).toString();
            require(!filename.contains("/") && !filename.contains("\\"));
            String member = folder + filename;
            if (checkedAssets.add(member)) checkPng(filename, members.get(member));
            require(declarations.putIfAbsent(key, member) == null);
        }
        require(!list.hasRemaining());
    }

    // Validate framing and limit the future pixel budget without decoding any untrusted pixels.
    static void checkPng(String filename, byte[] png) throws IOException {
        require(png != null && png.length >= 33 && JournalAssets.mediaType(filename, png).equals("image/png"));
        var data = ByteBuffer.wrap(png);
        data.position(8);
        boolean pixels = false;
        var crc = new CRC32();
        for (int i = 0; i < 100_000 && data.hasRemaining(); i++) {
            require(data.remaining() >= 12);
            int length = data.getInt();
            require(length >= 0 && length <= data.remaining() - 8);
            crc.reset();
            crc.update(png, data.position(), length + 4);
            int type = data.getInt();
            if (i == 0) {
                require(type == 0x49484452 && length == 13); // IHDR
                int width = data.getInt(16), height = data.getInt(20);
                require(width > 0 && height > 0 && (long) width * height <= 16_000_000);
            } else {
                require(type != 0x49484452);
            }
            data.position(data.position() + length);
            require((int) crc.getValue() == data.getInt());
            if (type == 0x49444154 && length > 0) pixels = true; // IDAT
            if (type == 0x49454e44) { // IEND
                require(pixels && length == 0 && !data.hasRemaining());
                return;
            }
        }
        throw new IOException("Incomplete PNG");
    }

    private void place(ByteBuffer data) throws IOException {
        id(data, 0x1f);
        Item item = id(data, 0x2f);
        require(imageIds.add(item));
        id(data, 0x3f);
        id(data, 0x4f);
        require(data.get() == 0x54);
        int deleted = data.getInt();
        if (deleted > 0 && !data.hasRemaining()) return;
        require(deleted == 0);
        var value = nested(data, 0x6c);
        require(value.get() == 7);
        var reference = nested(value, 0x1c);
        id(reference, 0x1f);
        var raw = nested(reference, 0x2c);
        require(raw.remaining() == 16);
        UUID key = uuid(raw);
        require(declarations.containsKey(key));
        id(value, 0x2f);
        var buffer = nested(value, 0x3c);
        require(count(buffer) == 16 && buffer.remaining() == 64);
        var vertices = new ArrayList<Vertex>();
        for (int i = 0; i < 4; i++)
            vertices.add(new Vertex(number(buffer), number(buffer), number(buffer), number(buffer)));
        var indices = nested(value, 0x4c);
        require(count(indices) == 6 && indices.remaining() == 24);
        for (int expected : new int[]{0, 1, 2, 2, 3, 0}) require(indices.getInt() == expected);
        placements.add(new Placement(item, key, declarations.get(key), vertices));
    }

    private static float number(ByteBuffer data) throws IOException {
        float value = data.getFloat();
        require(Float.isFinite(value));
        return value;
    }

    // UUID.bytes_le stores the first three fields little endian and the last eight bytes in wire order.
    static UUID uuid(ByteBuffer data) throws IOException {
        var raw = take(data, 16);
        long high = (long) raw.getInt() << 32 | (long) Short.toUnsignedInt(raw.getShort()) << 16
                | Short.toUnsignedInt(raw.getShort());
        return new UUID(high, raw.order(ByteOrder.BIG_ENDIAN).getLong());
    }

    static ByteBuffer take(ByteBuffer data, int length) throws IOException {
        require(length >= 0 && length <= data.remaining());
        var value = data.slice(data.position(), length).order(ByteOrder.LITTLE_ENDIAN);
        data.position(data.position() + length);
        return value;
    }

    static ByteBuffer nested(ByteBuffer data, int tag) throws IOException {
        require(data.get() == tag);
        return take(data, data.getInt());
    }

    static Item id(ByteBuffer data, int tag) throws IOException {
        require(data.get() == tag);
        return id(data);
    }

    static Item id(ByteBuffer data) throws IOException {
        return new Item(Byte.toUnsignedInt(data.get()), unsigned(data));
    }

    static int count(ByteBuffer data) throws IOException {
        long value = unsigned(data);
        require(value <= Integer.MAX_VALUE);
        return (int) value;
    }

    private static long unsigned(ByteBuffer data) throws IOException {
        long value = 0;
        for (int shift = 0; shift < 63; shift += 7) {
            int next = Byte.toUnsignedInt(data.get());
            value |= (long) (next & 127) << shift;
            if (next < 128) return value;
        }
        throw new IOException("Unsupported variable-length integer");
    }

    static void readAuthors(ByteBuffer body, Map<Integer, UUID> authors) throws IOException {
        int size = count(body);
        require(size > 0 && size <= 255);
        for (int i = 0; i < size; i++) {
            var entry = nested(body, 0x0c);
            require(count(entry) == 16);
            var author = uuid(entry);
            int index = Short.toUnsignedInt(entry.getShort());
            require(index > 0 && index <= 255 && !entry.hasRemaining());
            require(!author.equals(SYSTEM_AUTHOR) && !authors.containsValue(author));
            require(authors.putIfAbsent(index, author) == null);
        }
        require(!body.hasRemaining());
    }

    static final class Run<T> {
        final Item first, last, left, right;
        final T value;
        final List<Run<T>> following = new ArrayList<>();
        int incoming;

        Run(Item first, Item last, Item left, Item right, T value) {
            this.first = first;
            this.last = last;
            this.left = left;
            this.right = right;
            this.value = value;
        }

        private void before(Run<T> later) {
            following.add(later);
            later.incoming++;
        }
    }

    // Each run reserves a contiguous range of scalar IDs. Only accept links to run boundaries.
    // A dangling link, cycle or multiple valid next items requires review, never a guessed order.
    static <T> List<Run<T>> order(List<Run<T>> runs) throws IOException {
        runs.sort(Comparator.comparingInt((Run<T> r) -> r.first.author()).thenComparingLong(r -> r.first.counter()));
        var starts = new HashMap<Item, Run<T>>();
        var ends = new HashMap<Item, Run<T>>();
        Item previous = END;
        for (Run<T> run : runs) {
            require(previous.author() != run.first.author() || previous.counter() < run.first.counter());
            previous = run.last;
            starts.put(run.first, run);
            ends.put(run.last, run);
        }
        for (Run<T> run : runs) {
            if (!END.equals(run.left)) {
                require(ends.containsKey(run.left));
                ends.get(run.left).before(run);
            }
            if (!END.equals(run.right)) {
                require(starts.containsKey(run.right));
                run.before(starts.get(run.right));
            }
        }
        var ready = new ArrayDeque<Run<T>>();
        for (Run<T> run : runs) if (run.incoming == 0) ready.add(run);
        var result = new ArrayList<Run<T>>();
        while (result.size() < runs.size()) {
            require(ready.size() == 1);
            var next = ready.remove();
            result.add(next);
            for (Run<T> later : next.following) if (--later.incoming == 0) ready.add(later);
        }
        return result;
    }
}
