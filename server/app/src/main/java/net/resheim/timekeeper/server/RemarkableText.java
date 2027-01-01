package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableNotebook.require;
import static net.resheim.timekeeper.server.RemarkableScene.*;

import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import net.resheim.timekeeper.server.RemarkableSource.Anchor;
import net.resheim.timekeeper.server.RemarkableSource.Baseline;
import net.resheim.timekeeper.server.RemarkableSource.Conflict;
import net.resheim.timekeeper.server.RemarkableSource.Identity;
import net.resheim.timekeeper.server.RemarkableSource.Line;

/** Read v6 typed paragraphs. Only a matching source map can restore Markdown hidden by native styles. */
final class RemarkableText {
    private final UUID document;
    private final List<Line> lines = new ArrayList<>();
    private final Map<Anchor, Integer> styles = new HashMap<>();
    private record Switch(Item item, RemarkableMarkup.Format format) {}
    private final Map<Anchor, List<Switch>> formats = new HashMap<>();
    private final Map<Anchor, Integer> tombstones = new HashMap<>();
    private final Set<Anchor> fragmented = new HashSet<>();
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

    boolean hasText() { return !lines.isEmpty(); }

    /** No visible characters means a graphics-only or empty document, never a request to erase a note. */
    Optional<byte[]> initialSource(Identity note) {
        checkDocument(note);
        if (lines.isEmpty()) return Optional.empty();
        var source = lines.stream().map(Line::text).collect(Collectors.joining("\n")).getBytes(UTF_8);
        bind(note, source); // Refuse native text that would become hidden frontmatter or a BOM.
        return Optional.of(source);
    }

    /** A new notebook has no existing Markdown delimiters. Retain a literal projection on any ambiguity. */
    Optional<byte[]> importedSource(Identity note) {
        var literal = initialSource(note);
        if (literal.isEmpty() || formats.isEmpty() && styles.values().stream().allMatch(s -> s == RemarkableMarkup.PLAIN))
            return literal;
        var source = lines.stream().map(this::importedLine).collect(Collectors.joining("\n"));
        return replays(source) ? Optional.of(source.getBytes(UTF_8)) : literal;
    }

    private String importedLine(Line line) {
        return RemarkableMarkup.importedLine(line.text(), style(line.anchor()), nativeFormats(line.anchor()));
    }

    /** A literal marker, a fenced block or a list continuation can change how adjacent paragraphs parse. */
    private boolean replays(String source) {
        var projected = RemarkableMarkup.project(source);
        if (projected.size() != lines.size()) return false;
        for (int i = 0; i < lines.size(); i++) {
            var line = lines.get(i);
            var block = projected.get(i);
            if (!line.text().equals(block.text()) || style(line.anchor()) != block.style()
                    || !formatsMatch(line.anchor(), block.formats())) return false;
        }
        return true;
    }

    /** A new paragraph or a filled blank has no authored marker. Never reformat an existing Markdown line. */
    private List<Line> importAdditions(List<Line> prior, List<Line> restored) {
        if (prior.equals(restored)) return restored;
        var authored = new HashSet<Anchor>();
        for (var old : prior) if (!old.text().isEmpty()) authored.add(old.anchor());
        List<Line> candidate = null;
        for (int i = 0; i < lines.size(); i++) {
            var line = lines.get(i);
            if (line.text().isEmpty() || authored.contains(line.anchor())) continue;
            var markdown = importedLine(line);
            if (markdown.equals(line.text())) continue;
            if (candidate == null) candidate = new ArrayList<>(restored);
            candidate.set(i, new Line(line.anchor(), markdown));
        }
        return candidate != null && replays(candidate.stream().map(Line::text).collect(Collectors.joining("\n")))
                ? candidate : restored;
    }

    Baseline bind(Identity note, byte[] source) {
        checkDocument(note);
        var baseline = RemarkableSource.bind(note, source, lines.stream().map(Line::anchor).toList());
        formatting(note, RemarkableSource.project(note, source, baseline));
        return baseline;
    }

    int style(Anchor anchor) { return styles.getOrDefault(anchor, RemarkableMarkup.PLAIN); }

    boolean hasInlineStyle(Anchor anchor) { return formats.containsKey(anchor); }

    Item switchItem(Anchor anchor, int index) { return formats.get(anchor).get(index).item(); }

    List<Item> switchItems(Anchor anchor) {
        var items = formats.get(anchor);
        return items == null ? List.of() : items.stream().map(Switch::item).toList();
    }

    boolean formatsMatch(Anchor anchor, List<RemarkableMarkup.Format> expected) {
        return nativeFormats(anchor).equals(expected);
    }

    private List<RemarkableMarkup.Format> nativeFormats(Anchor anchor) {
        var items = formats.get(anchor);
        return items == null ? List.of() : items.stream().map(Switch::format).toList();
    }

    /** An initially plain Dagsverk note can acquire its first heading, task or emphasis on a later save. */
    List<RemarkableMarkup.Block> forEdit(Identity note, List<Line> source, boolean createdHere) {
        var mapped = formatting(note, source);
        if (!mapped.isEmpty() || !createdHere || !formats.isEmpty() || styles.isEmpty()
                || styles.values().stream().anyMatch(style -> style != RemarkableMarkup.PLAIN))
            return mapped;
        var blocks = RemarkableMarkup.project(source.stream().map(Line::text).collect(Collectors.joining("\n")));
        // Leave pre-existing literal Markdown in a native edit alone.
        return blocks.stream().allMatch(block -> block.original().equals(block.text())) ? blocks : mapped;
    }

    /** Empty means a literal notebook, including older Dagsverk exports and imported native material. */
    List<RemarkableMarkup.Block> formatting(Identity note, List<Line> source) {
        if (source.equals(lines)) return List.of();
        String body = source.stream().map(Line::text).collect(Collectors.joining("\n"));
        var blocks = new ArrayList<>(RemarkableMarkup.project(body));
        List<RemarkableMarkup.Block> legacy = null;
        if (blocks.size() != lines.size()) throw new Conflict(note, "different paragraph count");
        for (int i = 0; i < blocks.size(); i++) {
            var current = lines.get(i);
            if (!current.anchor().equals(source.get(i).anchor()))
                throw new Conflict(note, "different paragraph anchor");
            if (matches(current, blocks.get(i))) continue;
            if (legacy == null) legacy = RemarkableMarkup.legacy(body);
            var old = legacy.get(i);
            if (!matches(current, old)) throw new Conflict(note, "native text differs from the proposed common source");
            blocks.set(i, old);
        }
        return blocks;
    }

    private boolean matches(Line line, RemarkableMarkup.Block block) {
        return line.text().equals(block.text())
                && (block.style() == RemarkableMarkup.PLAIN || block.style() == style(line.anchor()))
                && (block.formats().isEmpty() || block.formats().equals(nativeFormats(line.anchor())));
    }

    Optional<byte[]> patch(Identity note, byte[] source, Baseline baseline) {
        return patch(note, source, baseline, null);
    }

    Optional<byte[]> patch(Identity note, byte[] source, Baseline baseline, RemarkableText previous) {
        return patch(note, source, baseline, previous, false);
    }

    /** An explicit comparison can show concurrent insertions and deletions without guessing a three-way patch. */
    byte[] reviewedSource(Identity note, byte[] source, Baseline baseline, RemarkableText previous) {
        if (!previous.bind(note, source).equals(baseline) || !hasText())
            throw new Conflict(note, "missing comparison text");
        return patch(note, source, baseline, previous, true).orElse(source);
    }

    private Optional<byte[]> patch(Identity note, byte[] source, Baseline baseline, RemarkableText previous,
            boolean reviewed) {
        checkDocument(note);
        if (!reviewed && lines.size() < baseline.spans().size()) {
            // A single deletion record proves the full extent only for one original run of consecutive IDs.
            if (previous == null || !previous.bind(note, source).equals(baseline))
                throw new Conflict(note, "missing original text run");
            int at = RemarkableSource.firstDifferentAnchor(previous.lines, lines);
            if (previous.fragmented.contains(previous.lines.get(at).anchor()))
                throw new Conflict(note, "deletion spans native runs");
        }
        var prior = RemarkableSource.project(note, source, baseline);
        var blocks = previous == null ? matching(note, prior) : previous.formatting(note, prior);
        if (blocks.isEmpty() && !reviewed)
            return RemarkableSource.patch(note, source, baseline, importAdditions(prior, lines), tombstones);
        var mapped = new HashMap<Anchor, RemarkableMarkup.Block>();
        var deletions = new HashMap<>(tombstones);
        for (int i = 0; i < blocks.size(); i++) {
            var anchor = prior.get(i).anchor();
            var block = blocks.get(i);
            mapped.put(anchor, block);
            // The scene stores only the displayed scalars. Validate those before translating a deletion.
            if (tombstones.containsKey(anchor)) {
                String visible = block.text();
                if (tombstones.get(anchor) == 1 + visible.codePointCount(0, visible.length()))
                    deletions.put(anchor, 1 + block.original().codePointCount(0, block.original().length()));
                else deletions.remove(anchor);
            }
        }
        if (reviewed) {
            try {
                return Optional.of(reviewedBody(note, source, prior, mapped, false));
            } catch (Conflict changedFormatting) {
                return Optional.of(reviewedBody(note, source, prior, mapped, true));
            }
        }
        var restored = new ArrayList<Line>();
        for (var line : lines) {
            var block = mapped.get(line.anchor());
            restored.add(block == null ? line : new Line(line.anchor(),
                    block.restore(note, line.text(), style(line.anchor()), nativeFormats(line.anchor()))));
        }
        return RemarkableSource.patch(note, source, baseline, importAdditions(prior, restored), deletions);
    }

    private byte[] reviewedBody(Identity note, byte[] source, List<Line> previous,
            Map<Anchor, RemarkableMarkup.Block> originals, boolean allowStyleChanges) {
        var body = new ArrayList<Line>();
        for (var line : lines) {
            var prior = originals.get(line.anchor());
            String value = line.text();
            int style = style(line.anchor());
            var marks = nativeFormats(line.anchor());
            if (prior != null && allowStyleChanges && prior.canonicalInline()
                    && (!value.equals(prior.text()) || style != prior.style() || !marks.equals(prior.formats()))) {
                // Only reconstruct paragraphs whose complete source is represented by the native text and switches.
                value = RemarkableMarkup.importedLine(value, style, marks);
            } else if (prior != null) {
                value = prior.restore(note, value, style, marks);
            }
            body.add(new Line(line.anchor(), value));
        }
        var markdown = importAdditions(previous, body).stream().map(Line::text).collect(Collectors.joining("\n"));
        byte[] result = RemarkableSource.reviewedBody(note, source, markdown);
        bind(note, result);
        var blocks = RemarkableMarkup.project(RemarkableSource.literalBody(note, result));
        for (int i = 0; i < blocks.size(); i++) {
            var line = lines.get(i);
            var prior = originals.get(line.anchor());
            if (prior == null || !prior.canonicalInline()) continue;
            var block = blocks.get(i);
            if (!line.text().equals(block.text()) || style(line.anchor()) != block.style()
                    || !formatsMatch(line.anchor(), block.formats()))
                throw new Conflict(note, "cannot replay the reviewed paragraph");
        }
        return result;
    }

    private List<RemarkableMarkup.Block> matching(Identity note, List<Line> prior) {
        try {
            return formatting(note, prior);
        } catch (Conflict changed) {
            // Without a verified prior scene the input is a literal projection.
            return List.of();
        }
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
                    readAuthors(body, authors);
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
        var attributes = nested(content, 0x2c);
        try {
            for (var entry : RemarkableStyles.read(attributes).entrySet()) {
                var key = entry.getKey();
                var author = key.equals(END) ? SYSTEM_AUTHOR : records.authors.get(key.author());
                if (author != null) styles.put(new Anchor(page, author, key.counter()), entry.getValue().style());
            }
        } catch (IOException | BufferUnderflowException opaque) {
            // Literal imports predate style support. Unknown properties remain byte-exact in the scene.
        }
        require(!items.hasRemaining() && !content.hasRemaining());
        var position = nested(root, 0x3c);
        require(Double.isFinite(position.getDouble()) && Double.isFinite(position.getDouble()));
        require(!position.hasRemaining() && root.get() == 0x44 && Float.isFinite(root.getFloat()));
        // The Paper Pro adds an opaque tail after the width. Preserve the tail verbatim.

        int size = count(sequence);
        require(size <= remainingItems);
        remainingItems -= size;
        var runs = new ArrayList<Run<String>>();
        var switches = new HashMap<Item, Integer>();
        for (int i = 0; i < size; i++) {
            var parsed = parseRun(nested(sequence, 0x0c), remainingCharacters);
            var run = parsed.run();
            int length = Math.toIntExact(run.last.counter() - run.first.counter() + 1);
            remainingCharacters -= length;
            require(records.authors.containsKey(run.first.author()));
            if (parsed.format() != 0) switches.put(run.first, parsed.format());
            if (parsed.deleted()) {
                var key = new Anchor(page, records.authors.get(run.first.author()), run.first.counter());
                require(tombstones.put(key, length) == null);
            }
            runs.add(run);
        }
        require(!sequence.hasRemaining());
        var anchor = new Anchor(page, SYSTEM_AUTHOR, 0);
        var line = new StringBuilder();
        for (var run : order(runs)) {
            var change = switches.get(run.first);
            if (change != null) formats.computeIfAbsent(anchor, key -> new ArrayList<>())
                    .add(new Switch(run.first, new RemarkableMarkup.Format(line.length(), change)));
            if (!run.value.isEmpty() && run.value.charAt(0) != '\n' && !anchor.author().equals(SYSTEM_AUTHOR))
                fragmented.add(anchor);
            long counter = run.first.counter();
            for (int offset = 0; offset < run.value.length(); counter++) {
                int c = run.value.codePointAt(offset);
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
        if (!line.isEmpty() || !anchor.author().equals(SYSTEM_AUTHOR)) addLine(anchor, line);
    }

    private void addLine(Anchor anchor, StringBuilder line) throws IOException {
        require(lines.size() < 65_536);
        lines.add(new Line(anchor, line.toString()));
    }

    static Run<String> readRun(ByteBuffer data, int remainingCharacters) throws IOException {
        return parseRun(data, remainingCharacters).run();
    }

    record Parsed(Run<String> run, boolean deleted, int format) {}

    static Parsed parseRun(ByteBuffer data, int remainingCharacters) throws IOException {
        var first = id(data, 0x2f);
        var left = id(data, 0x3f);
        var right = id(data, 0x4f);
        require(data.get() == 0x54);
        int length = data.getInt(); // Tombstones consume counters but emit no text.
        String text = "";
        int format = 0;
        boolean deleted = !data.hasRemaining();
        if (!deleted) {
            require(length == 0);
            var value = nested(data, 0x6c);
            int bytes = count(value);
            require(bytes <= 4 * remainingCharacters && value.get() == 1);
            if (bytes == 0) {
                require(value.get() == 0x24);
                format = value.getInt(); // Inline formatting also occupies one ID.
                length = 1;
            } else {
                text = UTF_8.newDecoder().decode(take(value, bytes)).toString();
                length = text.codePointCount(0, text.length());
            }
            require(!value.hasRemaining() && !data.hasRemaining());
        }
        require(length > 0 && length <= remainingCharacters && first.counter() <= Long.MAX_VALUE - (length - 1));
        return new Parsed(new Run<>(first, new Item(first.author(), first.counter() + (length - 1)), left, right, text),
                deleted, format);
    }
}
