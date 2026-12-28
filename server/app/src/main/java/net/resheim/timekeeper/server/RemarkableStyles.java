package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.RemarkableNotebook.require;
import static net.resheim.timekeeper.server.RemarkableScene.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;

import net.resheim.timekeeper.server.RemarkableTextEdit.Bytes;

/** v6 paragraph properties are keyed by the preceding newline, or END for the first paragraph. */
final class RemarkableStyles {
    private RemarkableStyles() {}

    record Property(Item timestamp, int style, byte[] raw) {}

    static Map<Item, Property> read(ByteBuffer wrapper) throws IOException {
        var input = nested(wrapper, 0x1c);
        int count = count(input);
        require(count <= 65_536);
        var result = new LinkedHashMap<Item, Property>();
        for (int i = 0; i < count; i++) {
            int start = input.position();
            var key = id(input);
            var timestamp = id(input, 0x1f);
            var value = nested(input, 0x2c);
            require(value.get() == 0x11);
            int style = Byte.toUnsignedInt(value.get());
            var raw = new byte[input.position() - start];
            input.get(start, raw);
            // Unknown extensions can travel with untouched properties but cannot safely be edited.
            var property = new Property(timestamp, value.hasRemaining() ? -1 : style, raw);
            require(result.put(key, property) == null);
        }
        require(!input.hasRemaining() && !wrapper.hasRemaining());
        return result;
    }

    static void write(Bytes output, Item key, Item stamp, int style) {
        output.id(key).octet(0x1f).id(stamp).block(0x2c, new Bytes().octet(0x11).octet(style));
    }

    /** Advance only the changed properties. Preserve unrelated timestamps, tombstones and style bytes. */
    static Bytes update(ByteBuffer wrapper, int author, Map<Item, Integer> changes) throws IOException {
        var prior = read(wrapper);
        var keys = new HashSet<>(prior.keySet());
        keys.addAll(changes.keySet());
        require(keys.size() <= 65_536);
        // The new author uses counters up to 1,048,576 for text in this operation.
        long clock = 1_048_576;
        for (var property : prior.values()) clock = Math.max(clock, property.timestamp.counter());
        require(clock <= Long.MAX_VALUE - changes.size());
        var output = new Bytes().count(keys.size());
        for (var entry : prior.entrySet()) {
            var style = changes.get(entry.getKey());
            var property = entry.getValue();
            if (style == null) output.append(property.raw);
            else {
                require(property.style >= 0 && property.style <= RemarkableMarkup.CHECKED);
                write(output, entry.getKey(), new Item(author, ++clock), style);
            }
        }
        for (var entry : changes.entrySet())
            if (!prior.containsKey(entry.getKey())) write(output, entry.getKey(), new Item(author, ++clock), entry.getValue());
        return new Bytes().block(0x1c, output);
    }
}
