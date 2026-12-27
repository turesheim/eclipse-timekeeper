package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableNotebook.require;
import static net.resheim.timekeeper.server.RemarkableScene.*;

import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import net.resheim.timekeeper.server.RemarkableSource.Anchor;
import net.resheim.timekeeper.server.RemarkableSource.Baseline;
import net.resheim.timekeeper.server.RemarkableSource.Conflict;
import net.resheim.timekeeper.server.RemarkableSource.Identity;
import net.resheim.timekeeper.server.RemarkableSource.Line;

/** Literal typed text from a retained v6 notebook. No inferred wraps, style conversions or scene writes. */
final class RemarkableText {
    private static final Item END = new Item(0, 0);
    private static final UUID FIRST_PARAGRAPH = new UUID(0, 0);
    private final UUID document;
    private final List<Line> lines = new ArrayList<>();
    private int remainingItems = 65_536;
    private int remainingCharacters = 1_048_576;

    private RemarkableText(UUID document) {
        this.document = document;
    }

    static RemarkableText read(RemarkableNotebook notebook) throws IOException {
        var text = new RemarkableText(notebook.document());
        try {
            for (var page : notebook.pages()) {
                var records = new Records();
                visit(notebook.member(text.document + "/" + page.id() + ".rm"), records);
                if (records.root != null) text.append(page.id(), records);
            }
            return text;
        } catch (IOException | BufferUnderflowException | IllegalArgumentException failure) {
            throw new IOException("Invalid or unsupported reMarkable text");
        }
    }

    /** No visible characters means a graphics-only or empty document, never a request to erase a note. */
    Optional<byte[]> initialSource(Identity note) {
        checkDocument(note);
        if (lines.isEmpty()) return Optional.empty();
        var source = lines.stream().map(Line::text).collect(Collectors.joining("\n")).getBytes(UTF_8);
        bind(note, source); // Refuse native text that would become hidden frontmatter or a BOM.
        return Optional.of(source);
    }

    Baseline bind(Identity note, byte[] source) {
        checkDocument(note);
        var baseline = RemarkableSource.bind(note, source, lines.stream().map(Line::anchor).toList());
        if (!lines.equals(RemarkableSource.project(note, source, baseline)))
            throw new Conflict(note, "native text differs from the proposed common source");
        return baseline;
    }

    Optional<byte[]> patch(Identity note, byte[] source, Baseline baseline) {
        checkDocument(note);
        return RemarkableSource.patch(note, source, baseline, lines);
    }

    private void checkDocument(Identity note) {
        if (!document.equals(note.notebook())) throw new Conflict(note, "different notebook");
    }

    private static final class Records implements Visitor {
        private final Map<Integer, UUID> authors = new HashMap<>();
        private ByteBuffer root;

        @Override public void record(int tag, ByteBuffer body) throws IOException {
            switch (tag >>> 24) {
                case 7 -> {
                    require(tag == 0x07010100 && root == null);
                    root = body;
                }
                case 9 -> {
                    require(tag == 0x09010100 && authors.isEmpty());
                    int size = count(body);
                    require(size > 0 && size <= 255);
                    for (int i = 0; i < size; i++) {
                        var entry = nested(body, 0x0c);
                        require(count(entry) == 16);
                        var author = uuid(entry);
                        int index = Short.toUnsignedInt(entry.getShort());
                        require(index > 0 && index <= 255 && !entry.hasRemaining());
                        require(!author.equals(FIRST_PARAGRAPH) && !authors.containsValue(author));
                        require(authors.putIfAbsent(index, author) == null);
                    }
                    require(!body.hasRemaining());
                }
                default -> { /* Non-text records remain in the archive. */ }
            }
        }
    }

    private void append(UUID page, Records records) throws IOException {
        var root = records.root;
        require(id(root, 0x1f).equals(END));
        var content = nested(root, 0x2c);
        var items = nested(content, 0x1c);
        var sequence = nested(items, 0x1c);
        nested(content, 0x2c); // Retain paragraph styles verbatim, including unknown style extensions.
        require(!items.hasRemaining() && !content.hasRemaining());
        var position = nested(root, 0x3c);
        require(Double.isFinite(position.getDouble()) && Double.isFinite(position.getDouble()));
        require(!position.hasRemaining() && root.get() == 0x44 && Float.isFinite(root.getFloat()));
        // The Paper Pro adds an opaque tail after the width. Never reserialize this root.

        int size = count(sequence);
        require(size <= remainingItems);
        remainingItems -= size;
        var runs = new ArrayList<Run>();
        for (int i = 0; i < size; i++) {
            var run = readRun(nested(sequence, 0x0c));
            require(records.authors.containsKey(run.first.author()));
            runs.add(run);
        }
        require(!sequence.hasRemaining());
        var anchor = new Anchor(page, FIRST_PARAGRAPH, 0);
        var line = new StringBuilder();
        for (var run : order(runs)) {
            long counter = run.first.counter();
            for (int offset = 0; offset < run.text.length(); counter++) {
                int c = run.text.codePointAt(offset);
                offset += Character.charCount(c);
                if (c == '\n') {
                    addLine(anchor, line);
                    anchor = new Anchor(page, records.authors.get(run.first.author()), counter);
                    line.setLength(0);
                } else {
                    require(c != '\r' && c != 0);
                    line.appendCodePoint(c);
                }
            }
        }
        if (!line.isEmpty() || !anchor.author().equals(FIRST_PARAGRAPH)) addLine(anchor, line);
    }

    private void addLine(Anchor anchor, StringBuilder line) throws IOException {
        require(lines.size() < 65_536);
        lines.add(new Line(anchor, line.toString()));
    }

    private Run readRun(ByteBuffer data) throws IOException {
        var first = id(data, 0x2f);
        var left = id(data, 0x3f);
        var right = id(data, 0x4f);
        require(data.get() == 0x54);
        int length = data.getInt(); // Tombstones consume counters but emit no text.
        String text = "";
        if (data.hasRemaining()) {
            require(length == 0);
            var value = nested(data, 0x6c);
            int bytes = count(value);
            require(bytes <= 4 * remainingCharacters && value.get() == 1);
            if (bytes == 0) {
                require(value.get() == 0x24);
                value.getInt(); // Inline formatting also occupies one ID.
                length = 1;
            } else {
                text = UTF_8.newDecoder().decode(take(value, bytes)).toString();
                length = text.codePointCount(0, text.length());
            }
            require(!value.hasRemaining() && !data.hasRemaining());
        }
        require(length > 0 && length <= remainingCharacters && first.counter() <= Long.MAX_VALUE - (length - 1));
        remainingCharacters -= length;
        return new Run(first, new Item(first.author(), first.counter() + (length - 1)), left, right, text);
    }

    private static final class Run {
        final Item first, last, left, right;
        final String text;
        final List<Run> following = new ArrayList<>();
        int incoming;

        Run(Item first, Item last, Item left, Item right, String text) {
            this.first = first;
            this.last = last;
            this.left = left;
            this.right = right;
            this.text = text;
        }

        void before(Run later) {
            following.add(later);
            later.incoming++;
        }
    }

    // Each run reserves a contiguous range of scalar IDs. Only accept links to run boundaries.
    // A dangling link, cycle or multiple valid next items requires review, never a guessed order.
    private static List<Run> order(List<Run> runs) throws IOException {
        runs.sort(Comparator.comparingInt((Run r) -> r.first.author()).thenComparingLong(r -> r.first.counter()));
        var starts = new HashMap<Item, Run>();
        var ends = new HashMap<Item, Run>();
        Item previous = END;
        for (Run run : runs) {
            require(previous.author() != run.first.author() || previous.counter() < run.first.counter());
            previous = run.last;
            starts.put(run.first, run);
            ends.put(run.last, run);
        }
        for (Run run : runs) {
            if (!END.equals(run.left)) {
                require(ends.containsKey(run.left));
                ends.get(run.left).before(run);
            }
            if (!END.equals(run.right)) {
                require(starts.containsKey(run.right));
                run.before(starts.get(run.right));
            }
        }
        var ready = new ArrayDeque<Run>();
        for (Run run : runs) if (run.incoming == 0) ready.add(run);
        var result = new ArrayList<Run>();
        while (result.size() < runs.size()) {
            require(ready.size() == 1);
            var next = ready.remove();
            result.add(next);
            for (Run later : next.following) if (--later.incoming == 0) ready.add(later);
        }
        return result;
    }
}
