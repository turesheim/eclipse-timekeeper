package net.resheim.timekeeper.server;

import static java.nio.ByteOrder.LITTLE_ENDIAN;
import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableNotebook.require;
import static net.resheim.timekeeper.server.RemarkableScene.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import net.resheim.timekeeper.server.RemarkableSource.Anchor;
import net.resheim.timekeeper.server.RemarkableSource.Baseline;
import net.resheim.timekeeper.server.RemarkableSource.Conflict;
import net.resheim.timekeeper.server.RemarkableSource.Identity;
import net.resheim.timekeeper.server.RemarkableSource.Line;

/** Offline v6 proposals. A successful readback does not establish safe layout or authorize publication. */
final class RemarkableTextEdit {
    private record Edit(int start, int end, String inserted, List<RemarkableMarkup.Format> formats) {
        Edit(int start, int end, String inserted) { this(start, end, inserted, List.of()); }
        boolean insertsItems() { return !inserted.isEmpty() || !formats.isEmpty(); }
        @Override public String toString() { return "Edit[]"; }
    }

    static final int MAX_SOURCE_BYTES = 4 * 1024 * 1024;
    private final List<Edit> edits = new ArrayList<>();
    private final HashSet<Item> retiredSwitches = new HashSet<>();
    private final Map<Anchor, Integer> styles = new LinkedHashMap<>();
    private SwitchInsertion switchInsertion;
    private int applied;
    private int nextCounter = 1;
    private int author;
    private int length, lines, delta, addedLines;
    private int insertedIds;

    private RemarkableTextEdit() {}

    static Optional<RemarkableNotebook> propose(RemarkableNotebook book, Identity note, byte[] original,
            Baseline baseline, byte[] revised, UUID operation) throws IOException {
        return propose(book, note, original, baseline, revised, operation, List.of());
    }

    static Optional<RemarkableNotebook> propose(RemarkableNotebook book, Identity note, byte[] original,
            Baseline baseline, byte[] revised, UUID operation, List<RemarkableIllustrations.Figure> figures) throws IOException {
        return propose(book, note, original, baseline, revised, operation, figures, false);
    }

    static Optional<RemarkableNotebook> propose(RemarkableNotebook book, Identity note, byte[] original,
            Baseline baseline, byte[] revised, UUID operation, List<RemarkableIllustrations.Figure> figures,
            boolean createdHere) throws IOException {
        return propose(book, note, original, baseline, revised, operation, figures, createdHere, false);
    }

    static Optional<RemarkableNotebook> reviewed(RemarkableNotebook book, Identity note, byte[] original,
            Baseline baseline, byte[] revised, UUID operation, List<RemarkableIllustrations.Figure> figures,
            boolean createdHere) throws IOException {
        // A text choice cannot assign paragraphs between pages or authorize reflow on a drawing.
        var page = baseline.spans().getFirst().anchor().page();
        boolean single = baseline.paragraphs().stream().allMatch(span -> page.equals(span.anchor().page()));
        return propose(book, note, original, baseline, revised, operation, figures, createdHere, single);
    }

    private static Optional<RemarkableNotebook> propose(RemarkableNotebook book, Identity note, byte[] original,
            Baseline baseline, byte[] revised, UUID operation, List<RemarkableIllustrations.Figure> figures,
            boolean createdHere, boolean reviewed) throws IOException {
        if (original.length > MAX_SOURCE_BYTES || revised.length > MAX_SOURCE_BYTES || baseline.spans().size() > 65_536)
            throw new Conflict(note, "text edit exceeds the supported size");
        var previous = RemarkableText.read(book);
        if (!previous.bind(note, original).equals(baseline))
            throw new Conflict(note, "stale native source map");
        var before = RemarkableSource.project(note, original, baseline);
        var body = RemarkableSource.literalBody(note, revised);
        if (body.codePointCount(0, body.length()) > 1_048_576 || body.chars().filter(c -> c == '\n').count() >= 65_536)
            throw new Conflict(note, "text edit exceeds the supported size");
        var layout = baseline.revised(original, body, createdHere);
        var after = layout.lines();
        // The editor supplies bytes, not native anchors. Multiple changed lines can also be a move or
        // a split paired with a join. Do not give a different paragraph another paragraph's annotations.
        int added = after.size() - before.size();
        boolean grows = added > 0;
        int at = reviewed ? -1 : grows ? RemarkableSource.localInsertion(note, before, after)
                : added < 0 ? RemarkableSource.localDeletion(note, before, after) : -1;
        boolean append = at == before.size();
        UUID changed = reviewed ? before.getFirst().anchor().page()
                : at >= 0 ? before.get(at - 1).anchor().page() : editedPage(note, before, after);
        if (append && !lastTextPage(book, changed, figures))
            throw new Conflict(note, "ambiguous append");
        if (changed == null) return Optional.empty();
        try {
            require(operation != null);
            var originalBlocks = previous.forEdit(note, baseline, before, createdHere);
            var reviewedMapping = reviewed ? RemarkableSource.reviewedParagraphs(before, after) : null;
            var updatedBlocks = originalBlocks.isEmpty() ? List.<RemarkableMarkup.Block>of()
                    : projectChanges(layout, originalBlocks, at, added, reviewedMapping);
            var shown = updatedBlocks.isEmpty() ? after : updatedBlocks.stream().map(RemarkableMarkup.Block::text).toList();
            var anchors = new ArrayList<Anchor>();
            var patch = new RemarkableTextEdit();
            if (reviewed) {
                if (after.size() == 1 && shown.getFirst().isEmpty()) throw new Conflict(note, "empty reviewed note");
                patch.review(previous, before, after, originalBlocks, updatedBlocks, shown, changed, operation, anchors,
                        reviewedMapping);
            } else {
                for (int i = 0; i < before.size(); i++) {
                    var prior = before.get(i);
                    String visible = originalBlocks.isEmpty() ? prior.text() : originalBlocks.get(i).text();
                    if (added < 0 && i == at) {
                        patch.remove(visible);
                        continue;
                    }
                    anchors.add(prior.anchor());
                    if (prior.anchor().page().equals(changed)) {
                        if (added == 0 && !prior.text().equals(after.get(i)) && !updatedBlocks.isEmpty())
                            patch.editLine(previous, prior.anchor(), originalBlocks.get(i), updatedBlocks.get(i));
                        else patch.line(visible, added == 0 ? shown.get(i) : visible);
                    }
                    if (grows && i + 1 == at)
                        patch.insert(shown, updatedBlocks, at, added, append && prior.text().isEmpty(), changed, operation, anchors);
                }
            }
            var target = RemarkableSource.bind(note, revised, anchors);
            if (!originalBlocks.isEmpty()) {
                var priorById = new HashMap<Anchor, RemarkableMarkup.Block>();
                for (int i = 0; i < before.size(); i++) priorById.put(before.get(i).anchor(), originalBlocks.get(i));
                for (int i = 0; i < anchors.size(); i++) {
                    var key = anchors.get(i);
                    var prior = priorById.get(key);
                    var block = updatedBlocks.get(i);
                    if (prior != null && prior.equals(block)) continue;
                    int old = prior == null ? RemarkableMarkup.PLAIN : prior.style();
                    if (old != block.style()) {
                        require(changed.equals(key.page()) && previous.style(key) == old);
                        patch.styles.put(key, block.style());
                    }
                    // Never silently strip or move an inline style. Edits within its existing run preserve the switches.
                    if (reviewed) continue;
                    var formats = block.spans().stream().map(RemarkableMarkup.Span::format).filter(f -> f != 0).toList();
                    var saved = prior == null ? List.of()
                            : prior.spans().stream().map(RemarkableMarkup.Span::format).filter(f -> f != 0).toList();
                    if (saved.isEmpty() && !formats.isEmpty()) require(!previous.hasInlineStyle(key));
                    else require(formats.equals(saved));
                }
                if (patch.styles.isEmpty() && patch.edits.isEmpty() && patch.switchInsertion == null) {
                    require(previous.bind(note, revised).equals(target));
                    return Optional.empty();
                }
            }
            var scene = book.member(book.document() + "/" + changed + ".rm");
            var result = book.replacePage(changed, patch.apply(scene, operation));
            // Every surviving newline ID must still start the same paragraph, including repeated and empty lines.
            var reader = RemarkableText.read(result);
            require(reader.bind(note, revised).equals(target));
            if (reviewed && !updatedBlocks.isEmpty()) {
                for (int i = 0; i < updatedBlocks.size(); i++) {
                    var block = updatedBlocks.get(i);
                    var key = anchors.get(i);
                    // Verify removal as well as addition. A literal source map alone accepts extra native styling.
                    if (patch.retiredSwitches.isEmpty() || reviewedMapping[i] < 0
                            || originalBlocks.get(reviewedMapping[i]).equals(block)) continue;
                    require(reader.style(key) == block.style() && reader.formatsMatch(key, block.formats()));
                }
            }
            if (!reviewed && added < 0) require(reader.patch(note, original, baseline, previous).isPresent());
            return Optional.of(result);
        } catch (BufferUnderflowException | IllegalArgumentException | IOException failure) {
            throw new Conflict(note, "unsupported native text edit");
        }
    }

    /** Keep a legacy literal span on an untouched line, even when a nearby paragraph is changed. */
    private static List<RemarkableMarkup.Block> projectChanges(RemarkableMarkup.Layout layout,
            List<RemarkableMarkup.Block> before,
            int at, int added, int[] reviewedMapping) {
        var blocks = new ArrayList<>(layout.blocks());
        List<RemarkableMarkup.Block> legacy = null;
        for (int i = 0; i < blocks.size(); i++) {
            int old = reviewedMapping != null ? reviewedMapping[i]
                    : added > 0 && i >= at ? (i < at + added ? -1 : i - added)
                    : added < 0 && i >= at ? i - added : i;
            if (old < 0) continue;
            var prior = before.get(old);
            var next = blocks.get(i);
            if (!prior.original().equals(next.original()) || prior.equals(next)) continue;
            if (legacy == null) legacy = layout.legacyBlocks();
            if (prior.equals(legacy.get(i))) blocks.set(i, prior);
        }
        return blocks;
    }

    /** Reproject the same source by raw row, never by similarity. Only an omitted separator can lose an ID. */
    static RemarkableNotebook typeset(Identity note, RemarkableNotebook original, byte[] source, UUID operation,
            boolean compact) throws IOException {
        var page = original.pages().getFirst().id();
        var previous = RemarkableText.read(original);
        var baseline = previous.bind(note, source);
        var lines = RemarkableSource.project(note, source, baseline);
        var prior = previous.formatting(note, baseline, lines);
        var layout = RemarkableMarkup.Layout.of(RemarkableSource.literalBody(note, source), compact);
        var blocks = layout.blocks();
        var anchors = new ArrayList<Anchor>();
        var patch = new RemarkableTextEdit();
        for (int row = 0, i = 0; row < baseline.spans().size(); row++) {
            var span = baseline.spans().get(row);
            boolean omit = layout.separators().get(row);
            if (span.separator()) {
                require(omit);
                continue;
            }
            var anchor = span.anchor();
            require(anchor.page().equals(page));
            var old = prior.isEmpty() ? RemarkableMarkup.Block.literal(lines.get(i).text()) : prior.get(i);
            i++;
            if (omit) {
                require(old.text().isEmpty() && previous.style(anchor) == RemarkableMarkup.PLAIN
                        && !previous.hasInlineStyle(anchor));
                patch.remove("");
                continue;
            }
            var block = blocks.get(anchors.size());
            anchors.add(anchor);
            require(old.original().equals(block.original()));
            if (old.equals(block)) {
                patch.line(old.text(), old.text());
                continue;
            }
            // Do not replace a peer's own heading, checkbox or inline style with a guessed equivalent.
            require(previous.style(anchor) == old.style() && previous.formatsMatch(anchor, old.formats()));
            if (block.style() != old.style()) patch.styles.put(anchor, block.style());
            if (block.formats().equals(old.formats())) patch.line(old.text(), block.text());
            else if (old.formats().isEmpty()) patch.formattedLine(old.text(), block);
            else {
                patch.retiredSwitches.addAll(previous.switchItems(anchor));
                patch.replaceFormattedLine(old.text(), block);
            }
        }
        require(anchors.size() == blocks.size());
        if (patch.styles.isEmpty() && patch.edits.isEmpty() && patch.retiredSwitches.isEmpty()) return original;
        var scene = original.member(note.notebook() + "/" + page + ".rm");
        var updated = original.replacePage(page, patch.apply(scene, operation));
        var reader = RemarkableText.read(updated);
        require(reader.bind(note, source).equals(RemarkableSource.bind(note, source, anchors)));
        for (int i = 0; i < blocks.size(); i++) {
            var key = anchors.get(i);
            var block = blocks.get(i);
            require(reader.style(key) == patch.styles.getOrDefault(key, previous.style(key)));
            require(reader.formatsMatch(key, block.formats()) || block.formats().isEmpty()
                    && previous.switchItems(key).equals(reader.switchItems(key)));
        }
        return updated;
    }

    /** Only the saved map identifies trailing illustration pages. The merge verifies their full layout before release. */
    private static boolean lastTextPage(RemarkableNotebook book, UUID changed, List<RemarkableIllustrations.Figure> figures) {
        var pages = book.pages();
        if (figures.isEmpty()) return pages.getLast().id().equals(changed);
        if (pages.size() != figures.size() + 1 || !pages.getFirst().id().equals(changed)) return false;
        for (int i = 0; i < figures.size(); i++)
            if (!figures.get(i).page().equals(pages.get(i + 1).id())) return false;
        return true;
    }

    /** Resolve same-length paragraph lists against the original anchors before accepting an outbound edit. */
    static UUID editedPage(Identity note, List<Line> before, List<String> after) {
        if (before.size() != after.size()) throw new Conflict(note, "different paragraph counts");
        UUID changed = null;
        int changes = 0;
        for (int i = 0; i < before.size(); i++) {
            var line = before.get(i);
            if (line.text().equals(after.get(i))) continue;
            if (changed != null && !changed.equals(line.anchor().page()))
                throw new Conflict(note, "ambiguous paragraph mapping");
            changed = line.anchor().page();
            changes++;
        }
        if (changes > 1) {
            String original = String.join("\n", before.stream().map(Line::text).toList());
            if (!onlyTaskMarkers(original, String.join("\n", after)))
                throw new Conflict(note, "ambiguous paragraph mapping");
        }
        return changed;
    }

    /** A coalesced task update may touch several lines. Never infer a reorder from matching list syntax. */
    private static boolean onlyTaskMarkers(String before, String after) {
        if (before.length() != after.length()) return false;
        var original = NoteTaskMarkup.items(before);
        var revised = NoteTaskMarkup.items(after);
        if (original.size() != revised.size()) return false;
        var seen = new HashSet<String>();
        var repeated = new HashSet<String>();
        for (var item : original) if (!seen.add(item.summary())) repeated.add(item.summary());
        var expected = new StringBuilder(before);
        for (int i = 0; i < original.size(); i++) {
            var a = original.get(i);
            var b = revised.get(i);
            if (a.marker() != b.marker() || a.depth() != b.depth() || !a.summary().equals(b.summary())
                    || !a.assignments().equals(b.assignments())) return false;
            if (a.checked() == b.checked()) continue;
            if (repeated.contains(a.summary())) return false;
            expected.setCharAt(a.marker() + 1, after.charAt(b.marker() + 1));
        }
        return after.contentEquals(expected);
    }

    private void review(RemarkableText previous, List<Line> before, List<String> after,
            List<RemarkableMarkup.Block> original, List<RemarkableMarkup.Block> updated, List<String> shown,
            UUID page, UUID operation, List<Anchor> anchors, int[] source) throws IOException {
        int next = 0;
        for (int i = 0; i < before.size(); i++) {
            var line = before.get(i);
            String visible = original.isEmpty() ? line.text() : original.get(i).text();
            if (next == source.length || source[next] != i) {
                retiredSwitches.addAll(previous.switchItems(line.anchor()));
                remove(visible);
                continue;
            }
            anchors.add(line.anchor());
            if (!updated.isEmpty() && !original.get(i).equals(updated.get(next))) {
                var block = updated.get(next);
                if (previous.formatsMatch(line.anchor(), block.formats())) line(visible, block.text());
                else {
                    retiredSwitches.addAll(previous.switchItems(line.anchor()));
                    replaceFormattedLine(visible, block);
                }
            } else line(visible, shown.get(next));
            int start = ++next;
            while (next < source.length && source[next] < 0) next++;
            if (next > start) insert(shown, updated, start, next - start, false, page, operation, anchors);
        }
        require(next == source.length);
    }

    private void add(Edit edit) {
        edits.add(edit);
        insertedIds += edit.inserted.codePointCount(0, edit.inserted.length()) + edit.formats.size();
    }

    private void remove(String text) {
        int start = length;
        line(text, text);
        add(new Edit(start, length, ""));
        delta += start - length;
        addedLines--;
    }

    private void editLine(RemarkableText previous, Anchor anchor, RemarkableMarkup.Block old,
            RemarkableMarkup.Block next) throws IOException {
        var marks = next.formats();
        if (!marks.isEmpty() && old.formats().isEmpty()) {
            formattedLine(old.text(), next);
            return;
        }
        var change = old.besideSwitch(next.text(), marks);
        if (change == null || !change.apply(old.withTaskState(next.style())).equals(next.original())) {
            line(old.text(), next.text());
            return;
        }
        line(old.text(), old.text());
        if (change.end() > change.start()) {
            // A matching space outside the style must not pull a deletion across the closing switch.
            int at = length - old.text().codePointCount(change.start(), old.text().length());
            int removed = old.text().codePointCount(change.start(), change.end());
            add(new Edit(at, at + removed, ""));
            delta -= removed;
            return;
        }
        require(switchInsertion == null);
        var item = previous.switchItem(anchor, change.switchIndex());
        switchInsertion = new SwitchInsertion(item, change.before(), change.text());
        delta += change.text().codePointCount(0, change.text().length());
    }

    /** Keep the existing glyph IDs when a save only adds emphasis. No prior switches may be present. */
    private void formattedLine(String old, RemarkableMarkup.Block block) {
        if (!old.equals(block.text())) {
            replaceFormattedLine(old, block);
            return;
        }
        line(old, old);
        int count = old.codePointCount(0, old.length());
        int from = 0, position = length - count;
        for (var mark : block.formats()) {
            position += old.codePointCount(from, mark.offset());
            add(new Edit(position, position, "", List.of(new RemarkableMarkup.Format(0, mark.code()))));
            from = mark.offset();
        }
    }

    private void replaceFormattedLine(String old, RemarkableMarkup.Block block) {
        line(old, old);
        int count = old.codePointCount(0, old.length());
        if (count != 0 || !block.text().isEmpty() || !block.formats().isEmpty())
            add(new Edit(length - count, length, block.text(), block.formats()));
        delta += block.text().codePointCount(0, block.text().length()) - count;
    }

    private void insert(List<String> shown, List<RemarkableMarkup.Block> blocks, int at, int count, boolean fillLast,
            UUID page, UUID operation, List<Anchor> anchors) {
        var text = new StringBuilder();
        var formats = new ArrayList<RemarkableMarkup.Format>();
        int from = delta;
        // A final LF already anchors the first new paragraph. Each switch takes an ID but adds no visible text.
        for (int i = fillLast ? at - 1 : at; i < at + count; i++) {
            if (i >= at) {
                anchors.add(new Anchor(page, operation, insertedIds + delta - from + formats.size() + 1L));
                text.append('\n');
                delta++;
            }
            if (!blocks.isEmpty()) for (var mark : blocks.get(i).formats())
                formats.add(new RemarkableMarkup.Format(text.length() + mark.offset(), mark.code()));
            String line = shown.get(i);
            text.append(line);
            delta += line.codePointCount(0, line.length());
        }
        addedLines += count;
        add(new Edit(length, length, text.toString(), formats));
    }

    private void line(String old, String next) {
        if (lines++ != 0) length++;
        int count = old.codePointCount(0, old.length());
        if (!old.equals(next)) {
            int[] a = old.codePoints().toArray(), b = next.codePoints().toArray();
            int first = 0, last = Math.min(a.length, b.length);
            while (first < last && a[first] == b[first]) first++;
            int tail = 0;
            while (tail < last - first && a[a.length - tail - 1] == b[b.length - tail - 1]) tail++;
            add(new Edit(length + first, length + a.length - tail, new String(b, first, b.length - first - tail)));
            delta += b.length - a.length;
        }
        length += count;
    }

    private byte[] apply(ByteBuffer scene, UUID operation) throws IOException {
        var authors = new HashMap<Integer, UUID>();
        visit(scene, (tag, data) -> {
            if (tag == 0x09010100) readAuthors(data, authors);
        });
        require(!authors.isEmpty() && !authors.containsValue(operation) && !SYSTEM_AUTHOR.equals(operation));
        for (author = 1; authors.containsKey(author); author++) { /* Allocate only a new author slot. */ }
        boolean insert = switchInsertion != null || !styles.isEmpty() || edits.stream().anyMatch(Edit::insertsItems);
        require(!insert || author <= 255);
        var attributes = new LinkedHashMap<Item, Integer>();
        if (!styles.isEmpty()) {
            var indices = new HashMap<UUID, Integer>();
            indices.put(SYSTEM_AUTHOR, 0);
            indices.put(operation, author);
            authors.forEach((index, uuid) -> indices.put(uuid, index));
            for (var entry : styles.entrySet()) {
                var key = entry.getKey();
                require(indices.containsKey(key.author()));
                attributes.put(new Item(indices.get(key.author()), key.counter()), entry.getValue());
            }
        }
        var out = new Bytes().append(header());
        visit(scene, (tag, body) -> {
            byte[] payload = switch (tag) {
                case 0x07010100 -> root(body, attributes);
                case 0x09010100 -> insert ? register(body, operation) : bytes(body);
                case 0x0a010000 -> statistics(body);
                // Copy the complete raw payload of known non-text blocks, including opaque suffixes.
                case 0x00010100, 0x01010100, 0x02020100, 0x03010100, 0x04010100, 0x05020200,
                        0x08010100, 0x0d010000, 0x0e030300, 0x0f020200 -> bytes(body);
                default -> throw new IOException();
            };
            out.integer(payload.length).integer(tag).append(payload);
        });
        require(applied == edits.size());
        return out.array();
    }

    private byte[] register(ByteBuffer body, UUID operation) throws IOException {
        int size = count(body);
        return new Bytes().count(size + 1).append(bytes(body)).author(operation, author).array();
    }

    private byte[] statistics(ByteBuffer data) throws IOException {
        byte[] result = bytes(data);
        var values = ByteBuffer.wrap(result).order(LITTLE_ENDIAN);
        require(result.length == 20 || result.length == 25);
        for (int i = 0; i < result.length; i += 5) require(values.get(i) == (i / 5 + 1) * 16 + 4);
        require(values.getInt(11) == length + 1 && values.getInt(16) == lines);
        values.putInt(11, length + delta + 1);
        values.putInt(16, lines + addedLines);
        return result;
    }

    private byte[] root(ByteBuffer body, Map<Item, Integer> attributes) throws IOException {
        require(id(body, 0x1f).equals(END));
        var content = nested(body, 0x2c);
        var items = nested(content, 0x1c);
        var input = nested(items, 0x1c);
        require(!items.hasRemaining());
        int n = count(input), remaining = 1_048_576;
        require(n <= 65_536);
        var records = new LinkedHashMap<Run<String>, byte[]>();
        var tombstones = new HashSet<Item>();
        for (int i = 0; i < n; i++) {
            var raw = nested(input, 0x0c);
            var parsed = RemarkableText.parseRun(raw.duplicate().order(LITTLE_ENDIAN), remaining);
            var run = parsed.run();
            if (parsed.deleted()) tombstones.add(run.first);
            remaining -= Math.toIntExact(run.last.counter() - run.first.counter() + 1);
            records.put(run, bytes(raw));
        }
        require(!input.hasRemaining());
        Map<Run<String>, Bytes> changed = new HashMap<>();
        int offset = 0;
        var runs = order(new ArrayList<>(records.keySet()));
        for (int index = 0; index < runs.size(); index++) {
            var run = runs.get(index);
            if (retiredSwitches.contains(run.first)) {
                require(run.value.isEmpty() && run.first.equals(run.last));
                changed.put(run, new Bytes().block(0x0c, new Piece(run.first, "", 1).encoded(run.left, run.right)));
                continue;
            }
            var parts = split(run, offset, tombstones.contains(run.first));
            if (!parts.isEmpty()) {
                Item before = index == 0 ? END : runs.get(index - 1).last;
                Item after = index == runs.size() - 1 ? END : runs.get(index + 1).first;
                changed.put(run, encodeSplit(run, parts, before, after));
                n += parts.size() - 1;
                require(n <= 65_536);
            }
            offset += run.value.codePointCount(0, run.value.length());
        }
        require(offset == length);
        if (switchInsertion != null) {
            require(edits.isEmpty() && n < 65_536);
            n++;
        }
        var output = new Bytes().count(n);
        for (var record : records.entrySet()) {
            var run = record.getKey();
            var parts = changed.get(run);
            if (parts == null) output.block(0x0c, new Bytes().append(record.getValue()));
            else output.append(parts.array());
        }
        if (switchInsertion != null) output.block(0x0c, switchInsertion.encode(runs, author));
        // Preserve the complete style wrapper on ordinary edits, and always preserve bounds and opaque tails.
        var updated = new Bytes().block(0x1c, new Bytes().block(0x1c, output));
        if (!attributes.isEmpty()) updated.block(0x2c, RemarkableStyles.update(nested(content, 0x2c), author, attributes));
        updated.append(bytes(content));
        return new Bytes().octet(0x1f).id(END).block(0x2c, updated).append(bytes(body)).array();
    }

    /** A switch has its own ID even where there is no visible text on one side of it. */
    private record SwitchInsertion(Item item, boolean before, String text) {
        Bytes encode(List<Run<String>> runs, int author) throws IOException {
            for (int i = 0; i < runs.size(); i++) {
                if (!runs.get(i).first.equals(item)) continue;
                int at = before ? i : i + 1;
                Item left = at == 0 ? END : runs.get(at - 1).last;
                Item right = at == runs.size() ? END : runs.get(at).first;
                return new Piece(new Item(author, 1), text, 0).encoded(left, right);
            }
            throw new IOException("Missing native formatting switch");
        }
        @Override public String toString() { return "SwitchInsertion[]"; }
    }

    /** Keep the original insertion history, including deleted IDs. Only new items use the gap between fragments. */
    private Bytes encodeSplit(Run<String> run, List<Piece> parts, Item before, Item after) {
        var output = new Bytes();
        Item retainedLeft = run.left, left = before;
        for (int i = 0; i < parts.size();) {
            var part = parts.get(i);
            if (part.first.author() != author) {
                output.block(0x0c, part.encoded(retainedLeft, run.right));
                retainedLeft = part.last();
                left = retainedLeft;
                i++;
                continue;
            }
            int end = i + 1;
            while (end < parts.size() && parts.get(end).first.author() == author) end++;
            Item right = end == parts.size() ? after : parts.get(end).first;
            while (i < end) {
                var inserted = parts.get(i++);
                output.block(0x0c, inserted.encoded(left, right));
                left = inserted.last();
            }
        }
        return output;
    }

    private List<Piece> split(Run<String> run, int offset, boolean deleted) throws IOException {
        if (applied == edits.size()) return List.of();
        if (run.value.isEmpty()) {
            // A reviewed style replacement can span prior tombstones. Their IDs remain in order.
            if (!deleted || retiredSwitches.isEmpty()) require(edits.get(applied).start >= offset);
            return List.of();
        }
        int size = run.value.codePointCount(0, run.value.length()), end = offset + size;
        if (edits.get(applied).start >= end && end != length) return List.of();
        var result = new ArrayList<Piece>();
        int[] points = run.value.codePoints().toArray();
        int cursor = 0;
        while (applied < edits.size()) {
            var edit = edits.get(applied);
            if (edit.start >= end && end != length) break;
            // The LF and the paragraph must occupy one contiguous range of IDs in a single text run.
            if (addedLines < 0) require(edit.start >= offset && edit.end <= end);
            int start = Math.max(edit.start - offset, 0), stop = Math.min(size, edit.end - offset);
            require(cursor <= start && start <= stop && stop <= size);
            if (cursor < start) result.add(new Piece(at(run, cursor), new String(points, cursor, start - cursor), 0));
            if (stop > start) result.add(new Piece(at(run, start), "", stop - start));
            if (edit.start >= offset && edit.insertsItems()) {
                int from = 0;
                for (var format : edit.formats) {
                    append(result, edit.inserted.substring(from, format.offset()));
                    result.add(Piece.format(new Item(author, nextCounter++), format.code()));
                    from = format.offset();
                }
                append(result, edit.inserted.substring(from));
            }
            cursor = stop;
            if (edit.end > end) break;
            applied++;
        }
        if (cursor < size) result.add(new Piece(at(run, cursor), new String(points, cursor, size - cursor), 0));
        return result;
    }

    private void append(List<Piece> result, String text) {
        if (text.isEmpty()) return;
        result.add(new Piece(new Item(author, nextCounter), text, 0));
        nextCounter += text.codePointCount(0, text.length());
    }

    private static Item at(Run<String> run, int offset) {
        return new Item(run.first.author(), run.first.counter() + offset);
    }

    record Piece(Item first, String text, int deleted, int format) {
        Piece(Item first, String text, int deleted) { this(first, text, deleted, 0); }
        static Piece format(Item first, int code) { return new Piece(first, "", 0, code); }
        @Override public String toString() { return "Piece[]"; }
        Item last() {
            int size = format != 0 ? 1 : deleted > 0 ? deleted : text.codePointCount(0, text.length());
            return new Item(first.author(), first.counter() + size - 1);
        }

        Bytes encoded(Item left, Item right) {
            var item = new Bytes().octet(0x2f).id(first).octet(0x3f).id(left).octet(0x4f).id(right)
                    .octet(0x54).integer(deleted);
            if (format != 0) item.block(0x6c, new Bytes().count(0).octet(1).octet(0x24).integer(format));
            else if (deleted == 0) {
                byte[] value = text.getBytes(UTF_8);
                item.block(0x6c, new Bytes().count(value.length).octet(1).append(value));
            }
            return item;
        }
    }

    private static byte[] bytes(ByteBuffer from) {
        var value = new byte[from.remaining()];
        from.get(value);
        return value;
    }

    static final class Bytes {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        Bytes append(byte[] value) { out.writeBytes(value); return this; }
        Bytes octet(int value) { out.write(value); return this; }
        Bytes integer(int value) {
            for (int i = 0; i < 32; i += 8) out.write(value >>> i);
            return this;
        }
        Bytes count(long value) {
            while (value >= 128) {
                out.write(((int) value & 127) | 128);
                value >>>= 7;
            }
            return octet((int) value);
        }
        Bytes id(Item id) { return octet(id.author()).count(id.counter()); }
        Bytes author(UUID value, int index) {
            return block(0x0c, new Bytes().count(16).uuid(value).octet(index).octet(0));
        }
        Bytes uuid(UUID value) {
            long high = value.getMostSignificantBits();
            var uuid = ByteBuffer.allocate(16).order(LITTLE_ENDIAN).putInt((int) (high >>> 32))
                    .putShort((short) (high >>> 16)).putShort((short) high)
                    .order(java.nio.ByteOrder.BIG_ENDIAN).putLong(value.getLeastSignificantBits());
            return append(uuid.array());
        }
        Bytes record(int tag, Bytes data) { return integer(data.out.size()).integer(tag).append(data.array()); }
        Bytes block(int tag, Bytes data) { return octet(tag).integer(data.out.size()).append(data.array()); }
        byte[] array() { return out.toByteArray(); }
    }
}
