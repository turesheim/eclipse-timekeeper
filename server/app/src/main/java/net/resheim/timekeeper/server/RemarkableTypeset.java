package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.RemarkableScene.*;
import static net.resheim.timekeeper.server.RemarkableTextEdit.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.resheim.timekeeper.server.RemarkableMarkup.Block;
import net.resheim.timekeeper.server.RemarkableSource.Conflict;
import net.resheim.timekeeper.server.RemarkableSource.Identity;

/** Reserve one v6 scalar ID for each Unicode code point and each inline property switch. */
final class RemarkableTypeset {
    private final List<Piece> pieces = new ArrayList<>();
    private final Map<Item, Integer> properties = new LinkedHashMap<>();
    private final StringBuilder buffer = new StringBuilder();
    private int next = 16;
    private int characters, lines;

    RemarkableTypeset(Identity note, List<Block> blocks) {
        for (var block : blocks) {
            if (lines == 0) properties.put(END, block.style());
            else {
                if (block.style() != RemarkableMarkup.PLAIN) properties.put(new Item(1, next), block.style());
                buffer.append('\n');
                next++;
                characters++;
            }
            for (var span : block.spans()) {
                if (span.format() != 0) format(span.format());
                int count = block.text().codePointCount(span.start(), span.end());
                buffer.append(block.text(), span.start(), span.end());
                next += count;
                characters += count;
                if (span.format() != 0) format(span.format() + 1);
            }
            lines++;
        }
        flush();
        if (characters == 0 || next - 16 > 1_048_576 || lines > 65_536 || pieces.size() > 65_536)
            throw new Conflict(note, "empty or oversized typed projection");
    }

    int characters() { return characters; }
    int lines() { return lines; }

    private void flush() {
        if (buffer.isEmpty()) return;
        int first = pieces.isEmpty() ? 16 : Math.toIntExact(pieces.getLast().last().counter() + 1);
        pieces.add(new Piece(new Item(1, first), buffer.toString(), 0));
        buffer.setLength(0);
    }

    private void format(int code) {
        flush();
        pieces.add(Piece.format(new Item(1, next++), code));
    }

    Bytes runs() {
        var output = new Bytes().count(pieces.size());
        // Each new item is appended to the text that already exists, including format switches.
        // A forward reference can hide the beginning of the page in reMarkable clients.
        Item left = END;
        for (var piece : pieces) {
            output.block(0x0c, piece.encoded(left, END));
            left = piece.last();
        }
        return output;
    }

    Bytes styles() {
        var output = new Bytes().count(properties.size());
        int clock = next;
        for (var entry : properties.entrySet()) {
            var stamp = entry.getKey().equals(END) ? new Item(1, 15) : new Item(1, clock++);
            RemarkableStyles.write(output, entry.getKey(), stamp, entry.getValue());
        }
        return output;
    }
}
