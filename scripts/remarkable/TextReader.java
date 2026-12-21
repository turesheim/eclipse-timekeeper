import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Strict reader for the single-author, linear fixture subset only. */
final class TextReader {
    private final ByteBuffer input;

    private TextReader(byte[] bytes) {
        input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    private void require(boolean condition) {
        if (!condition) {
            throw new IllegalArgumentException("Unsupported text at offset " + input.position());
        }
    }

    private int octet() {
        require(input.hasRemaining());
        return Byte.toUnsignedInt(input.get());
    }

    private int integer() {
        require(input.remaining() >= 4);
        return input.getInt();
    }

    private int count() {
        int value = 0;
        for (int shift = 0; shift <= 28; shift += 7) {
            int next = octet();
            require(shift < 28 || next < 8);
            value |= (next & 127) << shift;
            if (next < 128) {
                return value;
            }
        }
        throw new IllegalArgumentException("Invalid variable-length integer");
    }

    private int id(int tag) {
        require(octet() == tag);
        int author = octet();
        int counter = count();
        require(author == (counter == 0 ? 0 : 1));
        return counter;
    }

    private int nested(int tag) {
        require(octet() == tag);
        int size = integer();
        require(size >= 0 && size <= input.remaining());
        return input.position() + size;
    }

    private List<PlainText.Run> read() {
        int size = integer();
        require(size == input.remaining() - 4 && integer() == 0x07010100);
        require(id(0x1f) == 0);
        nested(0x2c);
        int container = nested(0x1c);
        require(nested(0x1c) == container);
        int total = count();
        require(total > 0 && total <= 1024);
        var runs = new ArrayList<PlainText.Run>();
        for (int i = 0; i < total; i++) {
            int end = nested(0x0c);
            int start = id(0x2f);
            id(0x3f);
            id(0x4f);
            require(octet() == 0x54);
            int deleted = integer();
            String value = "";
            if (deleted == 0) {
                require(nested(0x6c) == end);
                int length = count();
                require(octet() == 1 && length == end - input.position());
                value = new String(input.array(), input.position(), length, StandardCharsets.UTF_8);
                input.position(end);
            }
            require(input.position() == end);
            runs.add(new PlainText.Run(start, value, deleted));
        }
        require(input.position() == container);
        // Reject any differences, including links that imply concurrency,
        // noncanonical UTF-8, unexpected style records or changed geometry.
        require(Arrays.equals(input.array(), PlainText.root(runs)));
        return List.copyOf(runs);
    }

    static List<PlainText.Run> decode(byte[] bytes) {
        return new TextReader(bytes).read();
    }
}
