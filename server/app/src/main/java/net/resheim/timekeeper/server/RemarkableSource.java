package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.Arrays;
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

    static String literalBody(Identity identity, byte[] source) {
        int offset = bodyStart(identity, source);
        return new String(source, offset, source.length - offset, UTF_8).replace("\r\n", "\n");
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

    private static boolean matchesPrefix(List<Line> prior, int index, String text) {
        String original = prior.get(index).text();
        // A final newline already owns an empty paragraph. Typing there retains its anchor.
        return original.equals(text) || index == prior.size() - 1 && original.isEmpty();
    }

    static boolean appendOnly(List<Line> prior, List<String> after) {
        if (after.size() <= prior.size()) return false;
        for (int i = 0; i < prior.size(); i++)
            if (!matchesPrefix(prior, i, after.get(i))) return false;
        return true;
    }

    /** Preserve an unanchored local suffix byte for byte while patching the already mapped lines. */
    static byte[] patchBeforeAppend(Identity identity, byte[] local, List<Line> merged) {
        int remaining = merged.size();
        for (int i = bodyStart(identity, local); i < local.length; i++) {
            if (local[i] != '\n' || --remaining != 0) continue;
            int end = i > 0 && local[i - 1] == '\r' ? i - 1 : i;
            byte[] prefix = Arrays.copyOf(local, end);
            var map = bind(identity, prefix, merged.stream().map(Line::anchor).toList());
            var update = patch(identity, prefix, map, merged);
            if (update.isEmpty()) return local;
            var out = new ByteArrayOutputStream();
            out.writeBytes(update.get());
            out.write(local, end, local.length - end);
            return out.toByteArray();
        }
        throw new Conflict(identity, "missing appended paragraphs");
    }

    /** Returns no candidate for an exact no-op. A split, join or reorder requires review. */
    static Optional<byte[]> patch(Identity identity, byte[] source, Baseline baseline, List<Line> remote) {
        var original = project(identity, source, baseline);
        if (remote.size() < original.size()) throw new Conflict(identity, "line count decreased");
        if (original.equals(remote)) return Optional.empty();
        var output = new ByteArrayOutputStream();
        if (remote.size() > original.size()) {
            for (int i = 0; i < original.size(); i++) {
                var prior = original.get(i);
                var next = remote.get(i);
                if (next == null || !prior.anchor().equals(next.anchor()) || !matchesPrefix(original, i, next.text()))
                    throw new Conflict(identity, "append changed existing paragraphs");
            }
            // Match the last source separator, falling back to LF for a single line.
            int last = baseline.spans().getLast().start();
            boolean crlf = last >= 2 && source[last - 2] == '\r' && source[last - 1] == '\n';
            output.writeBytes(source);
            if (original.getLast().text().isEmpty())
                output.writeBytes(encodeLine(identity, remote.get(original.size() - 1).text()));
            for (Line line : remote.subList(original.size(), remote.size())) {
                if (line == null || line.anchor() == null
                        || !line.anchor().page().equals(original.getLast().anchor().page()))
                    throw new Conflict(identity, "missing or foreign page anchor");
                if (crlf) output.write('\r');
                output.write('\n');
                output.writeBytes(encodeLine(identity, line.text()));
            }
        } else {
            int copied = 0;
            for (int i = 0; i < original.size(); i++) {
                Line next = remote.get(i);
                Line prior = original.get(i);
                if (next == null || !prior.anchor().equals(next.anchor()))
                    throw new Conflict(identity, "line identity or order changed");
                if (prior.equals(next)) continue;
                Span span = baseline.spans().get(i);
                output.write(source, copied, span.start() - copied);
                output.writeBytes(encodeLine(identity, next.text()));
                copied = span.end();
            }
            output.write(source, copied, source.length - copied);
        }
        byte[] result = output.toByteArray();
        // Rebinding rejects duplicate anchors, including collisions with old lines.
        var rebound = bind(identity, result, remote.stream().map(Line::anchor).toList());
        if (rebound.spans().getFirst().start() != baseline.spans().getFirst().start())
            throw new Conflict(identity, "edit would change the frontmatter boundary");
        return Optional.of(result);
    }

    private static byte[] encodeLine(Identity identity, String value) {
        if (value == null || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0
                || value.indexOf('\0') >= 0 || !UTF_8.newEncoder().canEncode(value))
            throw new Conflict(identity, "invalid line edit");
        return value.getBytes(UTF_8);
    }
}
