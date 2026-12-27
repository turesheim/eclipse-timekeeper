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
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.Paragraph;
import org.commonmark.parser.IncludeSourceSpans;
import org.commonmark.parser.Parser;

/** A small literal table and Mermaid chain renderer. Unsupported syntax stays editable as text. No URI or HTML input. */
final class RemarkableDiagram {
    private RemarkableDiagram() {}
    enum Kind { TABLE, FLOWCHART, ATTACHMENT }
    record Raster(Kind kind, int first, int last, byte[] png, int width, int height) {
        @Override public String toString() { return "Raster[" + kind + "]"; }
    }

    private static final Parser PARSER = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS).build();
    private static final Pattern RULE = Pattern.compile(":?-{3,}:?");
    private static final Pattern NODE = Pattern.compile("([A-Za-z][A-Za-z0-9_]{0,31})(?:\\[([\\p{L}\\p{N} _.,!?+-]{1,64})\\])?");
    private static final Color INK = new Color(0x182d37), FILL = new Color(0xe5eff3);
    private static final Font BODY = new Font(Font.SANS_SERIF, Font.PLAIN, 28);
    private static final Font STRONG = BODY.deriveFont(Font.BOLD);

    record Block(Kind kind, int first, int last, String flow) {
        @Override public String toString() { return "Block[" + kind + "]"; }
    }

    /** Check the extent and Markdown context of an existing block without repainting it or requiring fonts. */
    static List<Block> blocks(String markdown) {
        if (markdown.length() > 256_000 || markdown.chars().filter(c -> c == '\n').count() > 8192
                || !markdown.contains("|") && !markdown.contains("mermaid")) return List.of();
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
            } else if (block instanceof FencedCodeBlock fence && "mermaid".equals(fence.getInfo())
                    && fence.getClosingFenceLength() != null && fence.getLiteral().length() <= 1024) {
                result.add(new Block(Kind.FLOWCHART, first, last, fence.getLiteral().strip()));
            }
        }
        return List.copyOf(result);
    }

    static List<Raster> render(String markdown) throws IOException {
        var blocks = blocks(markdown);
        if (blocks.isEmpty()) return List.of();
        var lines = markdown.split("\n", -1);
        var result = new ArrayList<Raster>();
        int remaining = 8_000_000;
        for (var block : blocks) {
            var image = block.kind == Kind.TABLE ? table(block.first, block.last, lines)
                    : flow(block.first, block.last, block.flow);
            if (image != null) {
                if (result.size() == 8 || (remaining -= image.width * image.height) < 0)
                    throw new IOException("Generated graphics exceed the notebook limit");
                result.add(image);
            }
        }
        return List.copyOf(result);
    }

    private interface Painter { void draw(Graphics2D canvas); }

    private static Raster paint(Kind kind, int first, int last, int width, int height, Painter painter) throws IOException {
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
        return new Raster(kind, first, last, png.toByteArray(), width, height);
    }

    private static int measure(Font font, String value) throws IOException {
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

    private static Raster flow(int first, int last, String body) throws IOException {
        var lines = body.split("\n", -1);
        if (lines.length != 2 || !lines[0].strip().matches("(flowchart|graph) +(TD|TB|LR)")) return null;
        boolean horizontal = lines[0].strip().endsWith("LR");
        var ids = new HashSet<String>();
        var labels = new ArrayList<String>();
        int longest = 0;
        for (String node : lines[1].split("-->", -1)) {
            var match = NODE.matcher(node.strip());
            if (labels.size() == 8 || !match.matches() || !ids.add(match.group(1))) return null;
            String title = match.group(2) == null ? match.group(1) : match.group(2).strip();
            int width = measure(STRONG, title);
            if (title.isEmpty() || width < 0) return null;
            longest = Math.max(longest, width);
            labels.add(title);
        }
        if (labels.size() < 2) return null;
        int box = Math.max(150, longest + 60);
        int width = horizontal ? (box + 84) * labels.size() - 84 : box;
        if (width > 1400) return null;
        return paint(Kind.FLOWCHART, first, last, width + 8, horizontal ? 92 : 168 * labels.size() - 76, canvas -> {
            canvas.setFont(STRONG);
            canvas.setStroke(new BasicStroke(4));
            for (int index = 0; index < labels.size(); index++) {
                int x = 4 + (horizontal ? index * (box + 84) : 0), y = 4 + (horizontal ? 0 : index * 168);
                canvas.setColor(FILL);
                canvas.fillRoundRect(x, y, box, 84, 20, 20);
                canvas.setColor(INK);
                canvas.drawRoundRect(x, y, box, 84, 20, 20);
                String label = labels.get(index);
                canvas.drawString(label, x + (box - canvas.getFontMetrics().stringWidth(label)) / 2, y + 52);
                if (index == 0) continue;
                var arrow = (Graphics2D) canvas.create();
                try {
                    arrow.translate(horizontal ? x - 4 : x + box / 2, horizontal ? y + 42 : y - 4);
                    if (!horizontal) arrow.rotate(Math.PI / 2);
                    arrow.drawLine(-78, 0, -10, 0);
                    arrow.fillPolygon(new int[]{0, -20, -20}, new int[]{0, -11, 11}, 3);
                } finally {
                    arrow.dispose();
                }
            }
        });
    }
}
