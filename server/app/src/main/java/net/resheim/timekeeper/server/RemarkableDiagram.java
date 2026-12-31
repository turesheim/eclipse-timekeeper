package net.resheim.timekeeper.server;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.Paragraph;
import org.commonmark.parser.IncludeSourceSpans;
import org.commonmark.parser.Parser;

/** Source ranges stay attached to the exact Markdown block, even when two diagrams render identically. */
final class RemarkableDiagram {
    private RemarkableDiagram() {}
    enum Kind {
        TABLE, FLOWCHART, ATTACHMENT, PLANTUML;

        boolean diagram() { return this == FLOWCHART || this == PLANTUML; }
    }
    record Raster(Kind kind, int first, int last, byte[] png, int width, int height) {
        @Override public String toString() { return "Raster[" + kind + "]"; }
    }

    private static final Parser PARSER = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS).build();
    private static final Pattern RULE = Pattern.compile(":?-{3,}:?");
    private static final Color INK = new Color(0x182d37), FILL = new Color(0xe5eff3);
    private static final Font BODY = new Font(Font.SANS_SERIF, Font.PLAIN, 28);
    private static final Font STRONG = BODY.deriveFont(Font.BOLD);

    record Block(Kind kind, int first, int last, String body) {
        @Override public String toString() { return "Block[" + kind + "]"; }
    }

    static boolean withinLimits(String markdown) {
        return markdown.length() <= 256_000 && markdown.chars().filter(c -> c == '\n').count() <= 8192;
    }

    /** Check the extent and Markdown context of an existing block without repainting it or requiring fonts. */
    static List<Block> blocks(String markdown) {
        if (!withinLimits(markdown)
                || !markdown.contains("|") && !markdown.contains("mermaid") && !markdown.contains("plantuml")) return List.of();
        var lines = markdown.split("\n", -1);
        var result = new ArrayList<Block>();
        var document = PARSER.parse(markdown);
        for (var block = document.getFirstChild(); block != null; block = block.getNext()) {
            var spans = block.getSourceSpans();
            if (spans.isEmpty()) continue;
            int first = spans.getFirst().getLineIndex(), last = spans.getLast().getLineIndex();
            if (last - first > 24) continue;
            if (block instanceof Paragraph && first < last && lines[first].stripLeading().startsWith("|")) {
                result.add(new Block(Kind.TABLE, first, last, null));
            } else if (block instanceof FencedCodeBlock fence && fence.getClosingFenceLength() != null
                    && fence.getLiteral().length() <= 4096) {
                Kind kind = switch (fence.getInfo()) {
                    case "mermaid" -> Kind.FLOWCHART;
                    case "plantuml" -> Kind.PLANTUML;
                    default -> null;
                };
                if (kind != null) result.add(new Block(kind, first, last, fence.getLiteral().strip()));
            }
        }
        return List.copyOf(result);
    }

    /** Parse each revision once. Even two identical drawings have separate source ranges. */
    record Occurrences(String[] lines, List<Block> diagrams) {
        @Override public String toString() { return "Occurrences[" + diagrams.size() + "]"; }

        static Occurrences of(String markdown) {
            if (markdown == null || !withinLimits(markdown)) return new Occurrences(new String[0], List.of());
            var found = blocks(markdown).stream().filter(block -> block.kind().diagram()).toList();
            return new Occurrences(markdown.split("\n", -1), found);
        }

        String text(int first, int last) {
            return String.join("\n", Arrays.copyOfRange(lines, first, last + 1));
        }

        /** An unchanged edge of the source anchors an occurrence. Replacing its contents requires both edges.
         * Matching text in a different position is a reason to stop, never evidence of identity. */
        Block corresponding(RemarkableIllustrations.Figure figure, Occurrences next) {
            if (diagrams.size() != next.diagrams.size()) return null;
            for (int i = 0; i < diagrams.size(); i++) {
                var a = diagrams.get(i);
                if (a.first != figure.first() || a.last != figure.last() || a.kind != figure.kind()) continue;
                var b = next.diagrams.get(i);
                if (a.kind != b.kind) return null;
                boolean left = a.first == b.first && Arrays.equals(lines, 0, a.first + 1, next.lines, 0, b.first + 1);
                boolean right = lines.length - a.last == next.lines.length - b.last
                        && Arrays.equals(lines, a.last, lines.length, next.lines, b.last, next.lines.length);
                if (Arrays.equals(lines, a.first, a.last + 1, next.lines, b.first, b.last + 1)) return left || right ? b : null;
                if (!left || !right) return null;
                for (int j = 0; j < diagrams.size(); j++)
                    if (j != i && diagrams.get(j).kind == b.kind && diagrams.get(j).body.equals(b.body)) return null;
                return b;
            }
            return null;
        }
    }

    static List<Raster> render(String markdown) throws IOException {
        var blocks = blocks(markdown);
        if (blocks.isEmpty()) return List.of();
        var lines = markdown.split("\n", -1);
        var result = new ArrayList<Raster>();
        int remaining = 8_000_000;
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(8).toNanos();
        for (var block : blocks) {
            var image = block.kind == Kind.TABLE ? table(block.first, block.last, lines)
                    : RemarkableDrawing.render(block, deadline);
            if (image != null) {
                if (result.size() == 8 || (remaining -= image.width * image.height) < 0)
                    throw new IOException("Generated graphics exceed the notebook limit");
                result.add(image);
            }
        }
        return List.copyOf(result);
    }

    interface Painter { void draw(Graphics2D canvas); }

    static Raster paint(Kind kind, int first, int last, int width, int height, Painter painter) throws IOException {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var canvas = image.createGraphics();
        try {
            canvas.setColor(Color.WHITE);
            canvas.fillRect(0, 0, width, height);
            canvas.setStroke(new BasicStroke(2));
            canvas.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            canvas.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            painter.draw(canvas);
        } finally {
            canvas.dispose();
        }
        var png = new ByteArrayOutputStream();
        try (var output = new MemoryCacheImageOutputStream(png)) {
            if (!ImageIO.write(image, "png", output)) throw new IOException("PNG encoder unavailable");
        }
        if (png.size() > 4_000_000) throw new IOException("Generated graphic is too large");
        return new Raster(kind, first, last, png.toByteArray(), width, height);
    }

    static int measure(Font font, String value) throws IOException {
        try {
            if (font.canDisplayUpTo(value) >= 0) return -1;
            var metrics = new java.awt.font.FontRenderContext(null, true, false);
            return (int) Math.ceil(font.getStringBounds(value, metrics).getWidth());
        } catch (RuntimeException | InternalError | LinkageError unavailable) {
            // The JDK initializes its font manager lazily. An empty fontconfig must only block this document.
            throw new IOException("Diagram fonts unavailable");
        }
    }

    private static Raster table(int first, int last, String[] lines) throws IOException {
        var rows = new ArrayList<String[]>();
        for (int index = first; index <= last; index++) {
            var line = lines[index].strip();
            if (line.length() < 3 || line.length() > 512 || !line.startsWith("|") || !line.endsWith("|")
                    || line.contains("\\") || line.contains("`") || line.codePoints().anyMatch(Character::isISOControl))
                return null;
            var cells = line.substring(1, line.length() - 1).split("\\|", -1);
            if (cells.length > 8 || !rows.isEmpty() && cells.length != rows.getFirst().length) return null;
            for (int column = 0; column < cells.length; column++) cells[column] = cells[column].strip();
            rows.add(cells);
        }
        var rules = rows.remove(1);
        for (String rule : rules) if (!RULE.matcher(rule).matches()) return null;
        var widths = new int[rules.length];
        for (int row = 0; row < rows.size(); row++) {
            for (int column = 0; column < widths.length; column++) {
                int width = measure(row == 0 ? STRONG : BODY, rows.get(row)[column]);
                if (width < 0) return null;
                widths[column] = Math.max(widths[column], Math.max(100, width + 40));
            }
        }
        int width = Arrays.stream(widths).sum();
        if (width > 1400) return null;
        return paint(Kind.TABLE, first, last, width + 4, rows.size() * 62 + 4, canvas -> {
            canvas.setColor(FILL);
            canvas.fillRect(2, 2, width, 62);
            canvas.setColor(INK);
            for (int row = 0; row < rows.size(); row++) {
                canvas.setFont(row == 0 ? STRONG : BODY);
                int x = 2, y = row * 62 + 2;
                for (int column = 0; column < widths.length; column++) {
                    canvas.drawRect(x, y, widths[column], 62);
                    String value = rows.get(row)[column];
                    int gap = widths[column] - canvas.getFontMetrics().stringWidth(value);
                    int inset = rules[column].endsWith(":") ? (rules[column].startsWith(":") ? gap / 2 : gap - 20) : 20;
                    canvas.drawString(value, x + inset, y + 41);
                    x += widths[column];
                }
            }
        });
    }
}
