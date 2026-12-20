package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Literal text projection for an already identified notebook. One anchor per authored line,
 * including empty lines. The caller must resolve native CRDT order and exclude visual wraps.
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

    record Span(Anchor anchor, int start, int end) {}

    // Persist this with the exact original source and archive in private account state.
    record Baseline(int version, Identity identity, String digest, List<Span> spans) {
        Baseline { spans = List.copyOf(spans); }
    }

    static final class Conflict extends RuntimeException {
        Conflict(Identity identity, String reason) {
            super("Cannot map note " + identity.entry() + " to notebook " + identity.notebook() + ": " + reason);
        }
    }

    /** UTF-8 offsets are half-open. BOM, frontmatter and line terminators stay outside the spans. */
    static Baseline bind(Identity identity, byte[] source, List<Anchor> anchors) {
        Objects.requireNonNull(identity);
        int start = bodyStart(identity, source);
        var spans = new ArrayList<Span>();
        var seen = new HashSet<Anchor>();
        for (int i = start; i <= source.length; i++) {
            if (i < source.length && source[i] != '\n') continue;
            int end = i > start && i < source.length && source[i - 1] == '\r' ? i - 1 : i;
            if (spans.size() >= anchors.size()) throw new Conflict(identity, "missing line");
            Anchor anchor = anchors.get(spans.size());
            if (anchor == null || !seen.add(anchor)) throw new Conflict(identity, "ambiguous anchor");
            spans.add(new Span(anchor, start, end));
            start = i + 1;
        }
        if (spans.size() != anchors.size()) throw new Conflict(identity, "extra line");
        return new Baseline(1, identity, JournalMarkdown.hash(source), spans);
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
        var anchors = baseline.spans().stream().map(Span::anchor).toList();
        if (!baseline.equals(bind(identity, source, anchors)))
            throw new Conflict(identity, "stale or unsupported baseline");
        return baseline.spans().stream().map(span -> new Line(span.anchor(),
                new String(source, span.start(), span.end() - span.start(), UTF_8))).toList();
    }

    /** Returns no candidate for an exact no-op. A split, join or reorder requires review. */
    static Optional<byte[]> patch(Identity identity, byte[] source, Baseline baseline, List<Line> remote) {
        var original = project(identity, source, baseline);
        if (original.size() != remote.size()) throw new Conflict(identity, "line count changed");
        var output = new ByteArrayOutputStream();
        var encoder = UTF_8.newEncoder();
        int copied = 0;
        boolean changed = false;
        for (int i = 0; i < original.size(); i++) {
            Line next = remote.get(i);
            Line prior = original.get(i);
            if (next == null || !prior.anchor().equals(next.anchor()))
                throw new Conflict(identity, "line identity or order changed");
            if (prior.equals(next)) continue;
            String value = next.text();
            if (value == null || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0
                    || value.indexOf('\0') >= 0 || !encoder.canEncode(value))
                throw new Conflict(identity, "invalid line edit");
            Span span = baseline.spans().get(i);
            output.write(source, copied, span.start() - copied);
            output.writeBytes(value.getBytes(UTF_8));
            copied = span.end();
            changed = true;
        }
        if (!changed) return Optional.empty();
        output.write(source, copied, source.length - copied);
        byte[] result = output.toByteArray();
        if (bodyStart(identity, result) != baseline.spans().getFirst().start())
            throw new Conflict(identity, "edit would change the frontmatter boundary");
        return Optional.of(result);
    }
}
