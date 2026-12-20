import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Synthetic v6 plain text runs for the compatibility experiment only. */
final class PlainText {
    // The fixture reserves author 1, counters 16..499 for its initial
    // text and 500 for ink. Subsequent insertions start at 501.
    record Run(int start, String value, int deleted) {
        Run {
            if (start < 16 || deleted < 0 || (deleted > 0) != value.isEmpty()
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
                throw new IllegalArgumentException("Invalid plain text run");
            }
        }

        int end() {
            return Math.addExact(start, (deleted > 0 ? deleted : value.codePointCount(0, value.length())) - 1);
        }
    }

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private PlainText octet(int value) {
        out.write(value);
        return this;
    }

    private PlainText integer(int value) {
        for (int i = 0; i < 32; i += 8) {
            octet(value >>> i);
        }
        return this;
    }

    private PlainText count(int value) {
        while (value >= 128) {
            octet((value & 127) | 128);
            value >>>= 7;
        }
        return octet(value);
    }

    private PlainText id(int counter) {
        return octet(counter == 0 ? 0 : 1).count(counter);
    }

    private PlainText data(byte[] bytes) {
        out.writeBytes(bytes);
        return this;
    }

    private PlainText nested(int tag, PlainText body) {
        return octet(tag).integer(body.out.size()).data(body.out.toByteArray());
    }

    static byte[] root(List<Run> runs) {
        PlainText items = new PlainText().count(runs.size());
        for (int i = 0; i < runs.size(); i++) {
            Run run = runs.get(i);
            if (run.start() <= 500 && run.end() >= 500) {
                throw new IllegalArgumentException("Text would reuse the stroke ID");
            }
            for (Run other : runs.subList(0, i)) {
                if (run.start() <= other.end() && other.start() <= run.end()) {
                    throw new IllegalArgumentException("Overlapping CRDT identifiers");
                }
            }
            int left = i == 0 ? 0 : runs.get(i - 1).end();
            int right = i + 1 == runs.size() ? 0 : runs.get(i + 1).start();
            PlainText item = new PlainText().octet(0x2f).id(run.start()).octet(0x3f).id(left)
                    .octet(0x4f).id(right).octet(0x54).integer(run.deleted());
            if (run.deleted() == 0) {
                byte[] bytes = run.value().getBytes(StandardCharsets.UTF_8);
                item.nested(0x6c, new PlainText().count(bytes.length).octet(1).data(bytes));
            }
            items.nested(0x0c, item);
        }
        // One plain paragraph style, matching the synthetic scene.
        PlainText style = new PlainText().count(1).id(0).octet(0x1f).id(15)
                .nested(0x2c, new PlainText().octet(0x11).octet(1));
        PlainText content = new PlainText().nested(0x1c, new PlainText().nested(0x1c, items))
                .nested(0x2c, new PlainText().nested(0x1c, style));
        byte[] position = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putDouble(-468).putDouble(234).array();
        PlainText body = new PlainText().octet(0x1f).id(0).nested(0x2c, content)
                .nested(0x3c, new PlainText().data(position)).octet(0x44).integer(Float.floatToIntBits(936));
        return new PlainText().integer(body.out.size()).octet(0).octet(1).octet(1).octet(7)
                .data(body.out.toByteArray()).out.toByteArray();
    }
}
