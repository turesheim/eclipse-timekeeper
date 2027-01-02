package net.resheim.timekeeper.server;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.regex.Pattern;

import org.commonmark.node.Code;
import org.commonmark.node.Emphasis;
import org.commonmark.node.Heading;
import org.commonmark.node.Image;
import org.commonmark.node.Link;
import org.commonmark.node.ListBlock;
import org.commonmark.node.ListItem;
import org.commonmark.node.Node;
import org.commonmark.node.Paragraph;
import org.commonmark.node.StrongEmphasis;
import org.commonmark.node.Text;
import org.commonmark.parser.IncludeSourceSpans;
import org.commonmark.parser.Parser;

import net.resheim.timekeeper.server.RemarkableSource.Conflict;
import net.resheim.timekeeper.server.RemarkableSource.Identity;

/** A reversible view of supported Markdown. The canonical UTF-8 and its native newline anchors stay private. */
final class RemarkableMarkup {
    // Advance for every change to the outbound Markdown rules. Keep the previous projection readable.
    static final int PRESENTATION_VERSION = 2;

    static final int PLAIN = 1, HEADING = 2, SUBHEADING = 3, BULLET = 4, NESTED = 5, OPEN = 6, CHECKED = 7;
    static final int BOLD = 1, ITALIC = 3;
    private static final Parser MARKDOWN = Parser.builder()
            .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build();
    private static final Pattern TITLE = Pattern.compile("^ {0,3}(#{1,6})[ \\t]+");
    private static final Pattern ITEM = Pattern.compile("^([ \\t]*)[-*+][ \\t]+(?:\\[([ xX])\\][ \\t]+)?");
    private static final Pattern HIGHLIGHT = Pattern.compile("(?<![=\\\\])==([^=\\n]+)==(?![=])");
    // Groups 1–3 are the wiki target and dimensions, 4 the highlight and 5 an escaped punctuation mark.
    private static final Pattern SPECIAL = Pattern.compile(RemarkableImages.WIKI.pattern() + "|"
            + HIGHLIGHT.pattern() + "|\\\\(\\p{Punct})", Pattern.CASE_INSENSITIVE);

    private RemarkableMarkup() {}

    /** Only a single empty row between top-level blocks is Markdown spacing. Keep literal and reserved space. */
    static BitSet separators(String body) {
        var rows = new BitSet();
        if (!body.contains("\n\n") || body.length() > 256_000) return rows;
        var lines = body.split("\n", -1);
        if (lines.length > 8193) return rows;
        int last = -1;
        for (var block = MARKDOWN.parse(body).getFirstChild(); block != null; block = block.getNext()) {
            var spans = block.getSourceSpans();
            if (spans.isEmpty()) continue;
            int first = spans.getFirst().getLineIndex();
            if (last >= 0 && first == last + 2 && lines[first - 1].isEmpty()
                    && !lines[last].isBlank() && !lines[first].isBlank())
                rows.set(first - 1);
            last = spans.getLast().getLineIndex();
        }
        return rows;
    }

    /** Parse the authored Markdown before removing separators, so neighbouring blocks cannot change each other's style. */
    record Layout(String source, BitSet separators) {
        static Layout of(String body, boolean compact) {
            return new Layout(body, compact ? RemarkableMarkup.separators(body) : new BitSet());
        }

        List<String> lines() { return visible(Arrays.asList(source.split("\n", -1))); }
        List<Block> blocks() { return visible(project(source)); }
        List<Block> legacyBlocks() { return visible(legacy(source)); }

        private <T> List<T> visible(List<T> all) {
            if (separators.isEmpty()) return all;
            var result = new ArrayList<T>(all.size() - separators.cardinality());
            for (int i = 0; i < all.size(); i++) if (!separators.get(i)) result.add(all.get(i));
            return result;
        }

        @Override public String toString() { return "Layout[]"; }
    }

    /** Offsets are UTF-16 in these two strings. Only plain ranges have a one-to-one source offset. */
    record Span(int start, int end, int source, int format, boolean escapedColons) {
        int sourceBoundary(String original, int offset) {
            if (!escapedColons) return source + offset - start;
            int at = source;
            for (int i = start; i < offset; i++, at++)
                if (original.charAt(at) == '\\' && original.charAt(at + 1) == ':') at++;
            return at;
        }
    }
    record Format(int offset, int code) {}

    /** Conventional spellings for a new note that has no earlier Markdown to preserve. */
    static String importedLine(String text, int style, List<Format> formats) {
        var line = new StringBuilder(switch (style) {
            case HEADING -> "# ";
            case SUBHEADING -> "## ";
            case BULLET -> "- ";
            case NESTED -> "  - ";
            case OPEN -> "- [ ] ";
            case CHECKED -> "- [x] ";
            default -> "";
        });
        int start = 0;
        for (var change : formats) {
            line.append(text, start, change.offset());
            line.append(switch (change.code()) {
                case BOLD, BOLD + 1 -> "**";
                case ITALIC, ITALIC + 1 -> "*";
                default -> "";
            });
            start = change.offset();
        }
        return line.append(text, start, text.length()).toString();
    }

    record BoundaryEdit(int switchIndex, boolean before, int start, int end, int source, int sourceEnd, String text) {
        String apply(String markdown) {
            return markdown.substring(0, source) + text + markdown.substring(sourceEnd);
        }
        @Override public String toString() { return "BoundaryEdit[]"; }
    }
    record Block(String original, String text, int style, int marker, List<Span> spans) {
        @Override public String toString() { return "Block[" + style + "]"; }

        static Block literal(String value) {
            return new Block(value, value, PLAIN, -1, List.of(new Span(0, value.length(), 0, 0, false)));
        }

        List<Format> formats() {
            var result = new ArrayList<Format>();
            for (var span : spans) if (span.format != 0) {
                result.add(new Format(span.start, span.format));
                result.add(new Format(span.end, span.format + 1));
            }
            return result;
        }

        /** The offsets of the native switches distinguish e.g. **blue sky** from **blue** sky. */
        BoundaryEdit besideSwitch(String value, List<Format> updated) {
            int delta = value.length() - text.length();
            if (delta == 0 || updated.isEmpty()) return null;
            var prior = formats();
            if (prior.size() != updated.size()) return null;
            // One insertion or deletion leaves the first switches in place and shifts all the rest.
            int gap = 0;
            for (int i = 0; i < prior.size(); i++) {
                if (updated.get(i).code != prior.get(i).code) return null;
                int shift = updated.get(i).offset - prior.get(i).offset;
                if (shift == 0 && gap == i) gap++;
                else if (shift != delta) return null;
            }
            int removed = Math.max(0, -delta);
            for (int i = Math.max(0, gap - 1); i <= gap && i < prior.size(); i++) {
                boolean before = i == gap;
                int start = prior.get(i).offset - (before ? removed : 0);
                int end = start + removed, limit = end + delta;
                if (start < 0 || end > text.length() || !value.regionMatches(0, text, 0, start)
                        || !value.regionMatches(limit, text, end, text.length() - end)) continue;
                // A removed range must belong to a single editable span, even next to a link.
                var span = editableSpan(start, end);
                int source = removed > 0 ? span == null ? -1 : span.sourceBoundary(original, start)
                        : switchOffset(i, before, start);
                if (source >= 0) {
                    int sourceEnd = removed == 0 ? source : span.sourceBoundary(original, end);
                    return new BoundaryEdit(i, before, start, end, source, sourceEnd, value.substring(start, limit));
                }
            }
            return null;
        }

        private int switchOffset(int index, boolean before, int at) {
            var span = spans.stream().filter(s -> s.format != 0).skip(index / 2).findFirst().orElseThrow();
            int width = span.format == ITALIC ? 1 : 2;
            int source = span.sourceBoundary(original, at);
            if (index % 2 == 0 && before) return source - width;
            if (index % 2 == 1 && !before) return source + width;
            return source;
        }

        private Span editableSpan(int start, int end) {
            for (var span : spans)
                if (span.source >= 0 && start >= span.start && end <= span.end)
                    return span;
            return null;
        }

        String withTaskState(int actual) {
            if (marker >= 0 && actual != style && (actual == OPEN || actual == CHECKED))
                return original.substring(0, marker) + (actual == OPEN ? ' ' : 'x') + original.substring(marker + 1);
            return original;
        }

        /** Remove only colon escapes consumed inside mapped emphasis. Keep code, links and literal spans opaque. */
        String withoutColonEscapes() {
            var source = new StringBuilder();
            int copied = 0;
            for (var span : spans) {
                if (!span.escapedColons) continue;
                source.append(original, copied, span.source).append(text, span.start, span.end);
                copied = span.sourceBoundary(original, span.end);
            }
            return copied == 0 ? original : source.append(original, copied, original.length()).toString();
        }

        boolean canonicalInline() {
            return importedLine(text, style, formats()).equals(withoutColonEscapes());
        }

        /** Preserve the spelling, delimiters, link targets, whitespace and original list marker. */
        String restore(Identity note, String value, int actual, List<Format> updated) {
            if (original.equals(text)) return value;
            String source = withTaskState(actual);
            if (style != PLAIN && actual != style && source.equals(original))
                throw new Conflict(note, "changed native paragraph style");
            if (value.equals(text)) return source;
            var edit = besideSwitch(value, updated);
            if (edit != null) return edit.apply(source);
            int first = 0, last = text.length(), limit = value.length();
            while (first < last && first < limit && text.charAt(first) == value.charAt(first)) first++;
            while (last > first && limit > first && text.charAt(last - 1) == value.charAt(limit - 1)) {
                last--;
                limit--;
            }
            var span = editableSpan(first, last);
            if (span == null) throw new Conflict(note, "edit crosses Markdown delimiters");
            return source.substring(0, span.sourceBoundary(original, first)) + value.substring(first, limit)
                    + source.substring(span.sourceBoundary(original, last));
        }
    }

    static List<Block> project(String body) { return project(body, false); }

    /** Earlier notebooks rendered an emphasis span containing an escaped colon literally. */
    static List<Block> legacy(String body) { return project(body, true); }

    private static List<Block> project(String body, boolean legacy) {
        String[] lines = body.split("\n", -1);
        // Match the existing attachment parser's bounds and keep oversized documents literal.
        if (body.length() > 256_000 || lines.length > 8193)
            return Arrays.stream(lines).map(Block::literal).toList();
        var layout = new Builder[lines.length];
        for (int i = 0; i < lines.length; i++) layout[i] = new Builder(lines[i]);
        var containers = new ArrayDeque<Node>();
        containers.add(MARKDOWN.parse(body));
        while (!containers.isEmpty()) {
            for (var node = containers.removeFirst().getFirstChild(); node != null; node = node.getNext()) {
                if (node instanceof ListBlock || node instanceof ListItem) containers.addLast(node);
                if (!(node instanceof Paragraph || node instanceof Heading) || node.getSourceSpans().isEmpty()) continue;
                var start = node.getSourceSpans().getFirst().getLineIndex();
                layout[start].prefix(node);
                for (var child = node.getFirstChild(); child != null; child = child.getNext()) {
                    if (child.getSourceSpans().size() != 1) continue;
                    var span = child.getSourceSpans().getFirst();
                    var line = layout[span.getLineIndex()];
                    int column = span.getColumnIndex();
                    line.inline(child, column, column + span.getLength(), legacy);
                }
            }
        }
        return Arrays.stream(layout).map(Builder::build).toList();
    }

    private static final class Builder {
        final String source;
        final StringBuilder text = new StringBuilder();
        final List<Span> spans = new ArrayList<>();
        int cursor, marker = -1, style = PLAIN;

        Builder(String source) { this.source = source; }

        void prefix(Node node) {
            if (node instanceof Heading) {
                var title = TITLE.matcher(source);
                if (title.find()) {
                    style = title.group(1).length() == 1 ? HEADING : SUBHEADING;
                    cursor = title.end();
                }
            } else if (node.getParent() instanceof ListItem list && node == list.getFirstChild()) {
                var item = ITEM.matcher(source);
                if (!item.find()) return;
                cursor = item.end();
                marker = item.start(2);
                if (marker >= 0) style = source.charAt(marker) == ' ' ? OPEN : CHECKED;
                else style = list.getParent().getParent() instanceof ListItem ? NESTED : BULLET;
            }
        }

        private void append(String value, int offset, int format, boolean escapedColons) {
            if (value.isEmpty()) return;
            spans.add(new Span(text.length(), text.length() + value.length(), offset, format, escapedColons));
            text.append(value);
        }

        private void replace(int start, int end, String value, int offset, int format) {
            replace(start, end, value, offset, format, false);
        }

        private void replace(int start, int end, String value, int offset, int format, boolean escapedColons) {
            if (start < cursor || value.isEmpty()) return;
            append(source.substring(cursor, start), cursor, 0, false);
            append(value, offset, format, escapedColons);
            cursor = end;
        }

        void inline(Node node, int start, int end, boolean legacy) {
            if (end <= cursor || end > source.length()) return;
            if (node instanceof Text) {
                var matches = SPECIAL.matcher(source).region(Math.max(cursor, start), end);
                while (matches.find()) {
                    if (matches.group(1) != null) {
                        String name = matches.group(1);
                        String caption = name.substring(name.lastIndexOf('/') + 1);
                        if (matches.start() > cursor && !Character.isWhitespace(source.charAt(matches.start() - 1)))
                            caption = " (" + caption + ")";
                        replace(matches.start(), matches.end(), caption, -1, 0);
                    } else if (matches.group(4) != null) {
                        replace(matches.start(), matches.end(), matches.group(4), matches.start(4), BOLD);
                    } else replace(matches.start(), matches.end(), matches.group(5), -1, 0);
                }
                return;
            }
            if (start < cursor) return;
            var raw = source.substring(start, end);
            if (node instanceof Code code) {
                var label = code.getLiteral();
                int within = raw.indexOf(label);
                if (within > 0) replace(start, end, label, start + within, 0);
                return;
            }
            if (!(node.getFirstChild() instanceof Text label) || node.getLastChild() != label) return;
            String value = label.getLiteral();
            if (node instanceof Emphasis || node instanceof StrongEmphasis) {
                int skip = node instanceof Emphasis ? 1 : 2;
                String authored = raw.substring(skip, raw.length() - skip);
                boolean escaped = !legacy && authored.contains("\\:") && authored.replace("\\:", ":").equals(value);
                if (authored.equals(value) || escaped)
                    replace(start, end, value, start + skip, skip == 1 ? ITALIC : BOLD, escaped);
            } else if (node instanceof Link link) {
                String address = link.getDestination();
                if (!(address.startsWith("https://") || address.startsWith("http://"))
                        || address.chars().anyMatch(Character::isISOControl)) return;
                String display = address.equals(value) ? value : value + " (" + address + ")";
                replace(start, end, display, -1, 0);
            } else if (node instanceof Image && RemarkableImages.IMAGE.matcher(raw).matches()) {
                replace(start, end, value, -1, 0);
            }
        }

        Block build() {
            if (cursor == 0) return Block.literal(source);
            append(source.substring(cursor), cursor, 0, false);
            if (text.isEmpty()) return Block.literal(source);
            return new Block(source, text.toString(), style, marker, List.copyOf(spans));
        }
    }
}
