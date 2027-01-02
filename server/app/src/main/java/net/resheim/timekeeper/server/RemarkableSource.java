package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * UTF-8 source projection for an already identified notebook. One anchor per native paragraph.
 * The caller must resolve native CRDT order and exclude visual wraps.
 * No archive writes, persistence or network access.
 */
final class RemarkableSource {
    private RemarkableSource() {}

    record Identity(String owner, UUID entry, UUID notebook) {
        Identity {
            if (owner == null || owner.isBlank() || entry == null || notebook == null)
                throw new IllegalArgumentException("Incomplete notebook identity");
        }
    }

    // Native identity of the paragraph start, never inferred from the paragraph text.
    record Anchor(UUID page, UUID author, long counter) {
        Anchor {
            if (page == null || author == null || counter < 0)
                throw new IllegalArgumentException("Invalid text anchor");
        }
    }

    record Line(Anchor anchor, String text) {
        @Override public String toString() { return "Line[" + anchor + "]"; }
    }

    // An omitted Markdown separator has a source row for figure positions, but no native ID.
    record Span(Anchor anchor, int start, int end) {
        boolean separator() { return anchor == null; }
    }

    // Persist this with the exact original source and archive in private account state.
    record Baseline(int version, Identity identity, String digest, List<Span> spans) {
        Baseline { spans = List.copyOf(spans); }

        List<Span> paragraphs() { return spans.stream().filter(span -> !span.separator()).toList(); }

        /** Keep the original spacing of already linked notebooks, including hand-made blank paragraphs. */
        RemarkableMarkup.Layout revised(byte[] original, String body, boolean createdHere) {
            boolean compact = spans.stream().anyMatch(Span::separator)
                    || createdHere && RemarkableMarkup.separators(literalBody(identity, original)).isEmpty();
            return RemarkableMarkup.Layout.of(body, compact);
        }

        /** A separator belongs to the following anchor. A new native paragraph has no hidden Markdown. */
        RemarkableMarkup.Layout restore(List<Line> lines) {
            var separated = new HashSet<Anchor>();
            for (int i = 1; i < spans.size(); i++)
                if (spans.get(i - 1).separator()) separated.add(spans.get(i).anchor());
            var body = new StringBuilder();
            var rows = new BitSet();
            int separatedCount = 0;
            for (int i = 0; i < lines.size(); i++) {
                if (i != 0) {
                    body.append('\n');
                    if (separated.contains(lines.get(i).anchor())) {
                        rows.set(i + separatedCount);
                        separatedCount++;
                        body.append('\n');
                    }
                }
                body.append(lines.get(i).text());
            }
            return new RemarkableMarkup.Layout(body.toString(), rows);
        }

        /** Two empty paragraphs may have identical Markdown but different graphics attached. */
        Set<Anchor> removedSince(Baseline earlier) {
            if (!identity.equals(earlier.identity)) throw new Conflict(identity, "unrelated source maps");
            var removed = new HashSet<Anchor>();
            for (var span : earlier.spans) if (!span.separator()) removed.add(span.anchor());
            for (var span : spans) removed.remove(span.anchor());
            return removed;
        }
    }

    static final class Conflict extends RuntimeException {
        Conflict(Identity identity, String reason) {
            super("Cannot map note " + identity.entry() + " to notebook " + identity.notebook() + ": " + reason);
        }
    }

    /** UTF-8 offsets are half-open. BOM, frontmatter and line terminators stay outside the spans. */
    static Baseline bind(Identity identity, byte[] source, List<Anchor> anchors) {
        return new Baseline(1, identity, JournalMarkdown.hash(source), locate(identity, source, anchors, 0, 0));
    }

    /** A local insertion has no native IDs until a proposal has been verified. Never persist a partial map. */
    private static List<Span> locate(Identity identity, byte[] source, List<Anchor> anchors, int at, int added) {
        Objects.requireNonNull(identity);
        int start = bodyStart(identity, source);
        var spans = new ArrayList<Span>();
        var seen = new HashSet<Anchor>();
        int count = 1;
        for (int i = start; i < source.length; i++) if (source[i] == '\n') count++;
        // Prefer an exact literal map. Only the complete deterministic projection may use fewer IDs.
        var separators = count == anchors.size() + added ? new BitSet()
                : RemarkableMarkup.separators(new String(source, start, source.length - start, UTF_8).replace("\r\n", "\n"));
        int row = 0, line = 0, next = 0;
        for (int i = start; i <= source.length; i++) {
            if (i < source.length && source[i] != '\n') continue;
            int end = i > start && i < source.length && source[i - 1] == '\r' ? i - 1 : i;
            if (separators.get(row++)) {
                if (added == 0) spans.add(new Span(null, start, end));
                start = i + 1;
                continue;
            }
            if (line < at || line >= at + added) {
                if (next >= anchors.size()) throw new Conflict(identity, "missing line");
                Anchor anchor = anchors.get(next++);
                if (anchor == null || !seen.add(anchor)) throw new Conflict(identity, "ambiguous anchor");
                spans.add(new Span(anchor, start, end));
            }
            line++;
            start = i + 1;
        }
        if (next != anchors.size() || line != anchors.size() + added) throw new Conflict(identity, "extra line");
        return spans;
    }

    static String literalBody(Identity identity, byte[] source) {
        int offset = bodyStart(identity, source);
        return new String(source, offset, source.length - offset, UTF_8).replace("\r\n", "\n");
    }

    /** A reviewed body may change paragraph count. Keep the private prefix and reuse the note's separators. */
    static byte[] reviewedBody(Identity identity, byte[] source, String body) {
        if (body == null || body.length() > RemarkableTextEdit.MAX_SOURCE_BYTES || body.indexOf('\r') >= 0
                || body.indexOf('\0') >= 0 || !UTF_8.newEncoder().canEncode(body))
            throw new Conflict(identity, "invalid reviewed text");
        int prefix = bodyStart(identity, source);
        var out = new ByteArrayOutputStream();
        out.write(source, 0, prefix);
        int cursor = prefix;
        boolean crlf = prefix >= 2 && source[prefix - 2] == '\r';
        for (byte b : body.getBytes(UTF_8)) {
            if (b == '\n') {
                while (cursor < source.length && source[cursor] != '\n') cursor++;
                if (cursor < source.length) {
                    crlf = cursor > prefix && source[cursor - 1] == '\r';
                    cursor++;
                }
                if (crlf) out.write('\r');
            }
            out.write(b);
        }
        byte[] result = out.toByteArray();
        if (result.length > RemarkableTextEdit.MAX_SOURCE_BYTES || bodyStart(identity, result) != prefix)
            throw new Conflict(identity, "review would change the private header or exceed the note limit");
        return result;
    }

    private static int bodyStart(Identity identity, byte[] source) {
        try {
            String text = UTF_8.newDecoder().decode(ByteBuffer.wrap(source)).toString();
            if (text.indexOf('\0') >= 0 || text.replace("\r\n", "").contains("\r"))
                throw new Conflict(identity, "unsupported control character");
            var header = JournalMarkdown.header(text);
            if (header == null) return text.startsWith("\ufeff") ? 3 : 0;
            return text.substring(0, header.bodyStart()).getBytes(UTF_8).length;
        } catch (CharacterCodingException | JournalMarkdown.Invalid invalid) {
            throw new Conflict(identity, "invalid UTF-8 or frontmatter boundary");
        }
    }

    static List<Line> project(Identity identity, byte[] source, Baseline baseline) {
        var paragraphs = baseline.paragraphs();
        var anchors = paragraphs.stream().map(Span::anchor).toList();
        if (!baseline.equals(bind(identity, source, anchors)))
            throw new Conflict(identity, "stale or unsupported baseline");
        return paragraphs.stream().map(span -> new Line(span.anchor(),
                new String(source, span.start(), span.end() - span.start(), UTF_8))).toList();
    }

    private static boolean matchesPrefix(List<Line> prior, int index, String text) {
        String original = prior.get(index).text();
        // A final newline already owns an empty paragraph. Typing there retains its anchor.
        return original.equals(text) || index == prior.size() - 1 && original.isEmpty();
    }

    /** First original line that could also match the end of the longer source. */
    static int suffixStart(List<Line> prior, List<String> after) {
        int offset = after.size() - prior.size();
        int at = prior.size();
        while (at > 0 && prior.get(at - 1).text().equals(after.get(at - 1 + offset))) at--;
        return at;
    }

    /**
     * Align an explicitly reviewed, single-page draft. Keep the root and matching paragraph anchors.
     * Pair replacements in order within each gap. An unpaired new line needs a fresh newline ID.
     */
    static int[] reviewedParagraphs(List<Line> before, List<String> after) {
        int[] source = new int[after.size()];
        Arrays.fill(source, -1);
        source[0] = 0;
        int start = 1, oldEnd = before.size(), end = after.size();
        while (start < oldEnd && start < end && before.get(start).text().equals(after.get(start))) {
            source[start] = start;
            start++;
        }
        while (oldEnd > start && end > start && before.get(oldEnd - 1).text().equals(after.get(end - 1)))
            source[--end] = --oldEnd;
        // Bound the longest common subsequence table. A large rewrite still preserves both outer ranges.
        int rows = oldEnd - start + 1, columns = end - start + 1;
        if (rows > 1 && columns > 1 && (long) rows * columns <= 1_048_576) {
            var lengths = new int[rows * columns];
            for (int i = rows - 2; i >= 0; i--) {
                for (int j = columns - 2; j >= 0; j--) {
                    int at = i * columns + j;
                    lengths[at] = before.get(start + i).text().equals(after.get(start + j))
                            ? 1 + lengths[at + columns + 1] : Math.max(lengths[at + 1], lengths[at + columns]);
                }
            }
            int i = 0, j = 0;
            while (i + 1 < rows && j + 1 < columns) {
                int at = i * columns + j;
                if (before.get(start + i).text().equals(after.get(start + j))) source[start + j++] = start + i++;
                else if (lengths[at + columns] > lengths[at + 1]) i++;
                else j++;
            }
        }
        int old = start, next = start;
        for (int i = start; i <= end; i++) {
            if (i < end && source[i] < 0) continue;
            int limit = i == end ? oldEnd : source[i];
            while (next < i && old < limit) source[next++] = old++;
            next = i + 1;
            old = limit + 1;
        }
        return source;
    }

    /** Only one gap can separate an unchanged prefix and suffix. An overlap makes the location ambiguous. */
    static int localInsertion(Identity identity, List<Line> prior, List<String> after) {
        if (after.size() <= prior.size()) throw new Conflict(identity, "no inserted paragraphs");
        int prefix = 0;
        while (prefix < prior.size() && matchesPrefix(prior, prefix, after.get(prefix))) prefix++;
        if (prefix == prior.size()) return prefix;
        if (prefix == 0 || prefix != suffixStart(prior, after)
                || !prior.get(prefix - 1).anchor().page().equals(prior.get(prefix).anchor().page()))
            throw new Conflict(identity, "ambiguous insertion");
        return prefix;
    }

    private static void requireInterior(Identity identity, List<Line> prior, int at) {
        if (at <= 0 || at + 1 >= prior.size()
                || !prior.get(at).anchor().page().equals(prior.get(at - 1).anchor().page())
                || !prior.get(at).anchor().page().equals(prior.get(at + 1).anchor().page()))
            throw new Conflict(identity, "missing neighbour on the same page");
    }

    /** Accept exactly one whole interior paragraph with one possible alignment. */
    static int localDeletion(Identity identity, List<Line> prior, List<String> after) {
        if (prior.size() != after.size() + 1) throw new Conflict(identity, "missing paragraphs");
        int first = 0;
        while (first < after.size() && prior.get(first).text().equals(after.get(first))) first++;
        int last = after.size();
        while (last > 0 && prior.get(last).text().equals(after.get(last - 1))) last--;
        if (first != last) throw new Conflict(identity, "ambiguous deletion");
        requireInterior(identity, prior, first);
        return first;
    }

    // Repeated native text has distinct LF identities.
    static int firstDifferentAnchor(List<Line> prior, List<Line> remote) {
        int at = 0;
        while (at < prior.size() && at < remote.size() && remote.get(at) != null
                && prior.get(at).anchor().equals(remote.get(at).anchor()))
            at++;
        return at;
    }

    /** Remove the separator owned by the deleted anchor, leaving the next separator byte-exact. */
    static byte[] remove(Identity identity, byte[] source, Baseline baseline, int at) {
        var spans = baseline.paragraphs();
        int start = spans.get(at - 1).end(), end = spans.get(at).end();
        var result = Arrays.copyOf(source, source.length - (end - start));
        System.arraycopy(source, end, result, start, source.length - end);
        if (bodyStart(identity, result) != spans.getFirst().start())
            throw new Conflict(identity, "edit would change the frontmatter boundary");
        return result;
    }

    static byte[] patchAroundInsertion(Identity identity, byte[] local, List<Line> merged, int at, int added) {
        var spans = locate(identity, local, merged.stream().map(Line::anchor).toList(), at, added);
        byte[] result = replace(identity, local, spans, merged);
        if (bodyStart(identity, result) != spans.getFirst().start())
            throw new Conflict(identity, "edit would change the frontmatter boundary");
        return result;
    }

    /** Returns no candidate for an exact no-op. A split, join or reorder requires review. */
    static Optional<byte[]> patch(Identity identity, byte[] source, Baseline baseline, List<Line> remote) {
        return patch(identity, source, baseline, remote, Map.of());
    }

    static Optional<byte[]> patch(Identity identity, byte[] source, Baseline baseline, List<Line> remote,
            Map<Anchor, Integer> tombstones) {
        var original = project(identity, source, baseline);
        if (original.equals(remote)) return Optional.empty();
        byte[] result;
        if (remote.size() < original.size()) {
            if (original.size() != remote.size() + 1) throw new Conflict(identity, "missing paragraphs");
            int at = firstDifferentAnchor(original, remote);
            requireInterior(identity, original, at);
            var prior = original.get(at);
            int count = 1 + prior.text().codePointCount(0, prior.text().length());
            if (tombstones.getOrDefault(prior.anchor(), 0) != count)
                throw new Conflict(identity, "unconfirmed deletion");
            for (int i = 0; i < remote.size(); i++)
                if (!original.get(i < at ? i : i + 1).equals(remote.get(i)))
                    throw new Conflict(identity, "deletion changed other paragraphs");
            result = remove(identity, source, baseline, at);
        } else {
            var paragraphs = baseline.paragraphs();
            result = remote.size() == original.size() ? replace(identity, source, paragraphs, remote)
                    : insert(identity, source, paragraphs, original, remote);
        }
        // Rebinding rejects duplicate anchors, including collisions with old lines.
        var rebound = bind(identity, result, remote.stream().map(Line::anchor).toList());
        if (rebound.spans().getFirst().start() != baseline.spans().getFirst().start())
            throw new Conflict(identity, "edit would change the frontmatter boundary");
        return Optional.of(result);
    }

    private static byte[] replace(Identity identity, byte[] source, List<Span> spans, List<Line> remote) {
        ByteArrayOutputStream output = null;
        int copied = 0;
        for (int i = 0; i < spans.size(); i++) {
            var span = spans.get(i);
            var next = remote.get(i);
            if (next == null || !span.anchor().equals(next.anchor()))
                throw new Conflict(identity, "line identity or order changed");
            var bytes = encodeLine(identity, next.text());
            if (Arrays.equals(bytes, 0, bytes.length, source, span.start(), span.end())) continue;
            if (output == null) output = new ByteArrayOutputStream();
            output.write(source, copied, span.start() - copied);
            output.writeBytes(bytes);
            copied = span.end();
        }
        if (output == null) return source;
        output.write(source, copied, source.length - copied);
        return output.toByteArray();
    }

    private static byte[] insert(Identity identity, byte[] source, List<Span> spans, List<Line> prior, List<Line> remote) {
        int at = firstDifferentAnchor(prior, remote);
        int added = remote.size() - prior.size();
        boolean append = at == prior.size();
        if (at == 0) throw new Conflict(identity, "missing first paragraph");
        UUID page = prior.get(at - 1).anchor().page();
        if (!append && !page.equals(prior.get(at).anchor().page()))
            throw new Conflict(identity, "ambiguous page boundary");
        for (int i = 0; i < prior.size(); i++) {
            var next = remote.get(i < at ? i : i + added);
            if (next == null || !prior.get(i).anchor().equals(next.anchor())
                    || !(append ? matchesPrefix(prior, i, next.text()) : prior.get(i).text().equals(next.text())))
                throw new Conflict(identity, "insertion changed existing paragraphs");
        }
        // Keep the existing separator with its original anchor. New lines use that separator's spelling.
        int offset = spans.get(at - 1).end();
        int start = spans.get(append ? at - 1 : at).start();
        boolean crlf = start >= 2 && source[start - 2] == '\r' && source[start - 1] == '\n';
        var output = new ByteArrayOutputStream();
        output.write(source, 0, offset);
        if (append && prior.getLast().text().isEmpty()) output.writeBytes(encodeLine(identity, remote.get(at - 1).text()));
        for (Line line : remote.subList(at, at + added)) {
            if (line == null || line.anchor() == null || !page.equals(line.anchor().page()))
                throw new Conflict(identity, "missing or foreign page anchor");
            if (crlf) output.write('\r');
            output.write('\n');
            output.writeBytes(encodeLine(identity, line.text()));
        }
        output.write(source, offset, source.length - offset);
        return output.toByteArray();
    }

    private static byte[] encodeLine(Identity identity, String value) {
        if (value == null || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0
                || value.indexOf('\0') >= 0 || !UTF_8.newEncoder().canEncode(value))
            throw new Conflict(identity, "invalid line edit");
        return value.getBytes(UTF_8);
    }
}
