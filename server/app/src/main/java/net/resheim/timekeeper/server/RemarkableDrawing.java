package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.RemarkableDiagram.*;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontFormatException;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import net.resheim.timekeeper.server.RemarkableGraph.Direction;
import net.resheim.timekeeper.server.RemarkableGraph.Model;

/** The only drawing inputs are literal labels and indexed edges. No script, HTML, SVG or external resource loader. */
final class RemarkableDrawing {
    private RemarkableDrawing() {}
    static final String VERSION = "dagsverk-epaper-2";
    private static final Color PEN = new Color(0x172529), PAPER = new Color(0xeff4f3);
    private static final BasicStroke SOLID = new BasicStroke(3);
    private static final BasicStroke DASHED = new BasicStroke(3, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND,
            1, new float[]{11, 7}, 0);
    private static final Semaphore CAPACITY = new Semaphore(2);

    // Ship the exact two font files already distributed with the PDF viewer. Never substitute host fonts.
    private static final class Type {
        static final Font TITLE = font("Bold", "361c61b82d575c5c35fd9157fda8b0194bcfcd0d88ea8521a4fb5dd53d33dddc");
        static final Font BODY = font("Regular", "f8ace1f892b2bd9dc1792ba7f097fa7588f84fed48321480e04de5390828221f");

        private static Font font(String style, String digest) {
            String path = "/META-INF/resources/web/assets/pdfjs/standard_fonts/LiberationSans-" + style + ".ttf";
            try (var input = RemarkableDrawing.class.getResourceAsStream(path)) {
                if (input == null) return null;
                byte[] bytes = input.readNBytes(256_000);
                if (!JournalMarkdown.hash(bytes).equals(digest)) return null;
                return Font.createFont(Font.TRUETYPE_FONT, new ByteArrayInputStream(bytes)).deriveFont(25f);
            } catch (IOException | FontFormatException failure) {
                return null;
            }
        }
    }

    /** Bound raster work even if the platform font manager stalls. A timed-out painter retains its own slot. */
    static Raster render(Block block, long deadline) throws IOException {
        Model model = RemarkableGraph.parse(block);
        if (model == null) return null;
        if (deadline - System.nanoTime() <= 0) throw new IOException("Diagram rendering timed out");
        try {
            if (!CAPACITY.tryAcquire(deadline - System.nanoTime(), TimeUnit.NANOSECONDS))
                throw new IOException("Diagram renderer busy");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Diagram rendering interrupted");
        }
        var task = new FutureTask<>(() -> {
            if (Type.TITLE == null || Type.BODY == null) throw new IOException("Diagram fonts unavailable");
            return model.direction() == Direction.SEQUENCE ? sequence(block, model) : graph(block, model);
        });
        try {
            Thread.ofPlatform().daemon().name("Dagsverk diagram").start(() -> {
                try { task.run(); } finally { CAPACITY.release(); }
            });
        } catch (RuntimeException | Error failed) {
            CAPACITY.release();
            throw failed;
        }
        try {
            return task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof IOException error) throw error;
            if (failed.getCause() instanceof InternalError || failed.getCause() instanceof LinkageError)
                throw new IOException("Diagram fonts unavailable");
            throw new IOException("Diagram rendering failed");
        } catch (TimeoutException | InterruptedException failure) {
            task.cancel(true);
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IOException("Diagram rendering timed out");
        }
    }

    private record Box(int x, int y, int width, List<String> lines) {
        Point toward(Box other) {
            int dx = other.x - x, dy = other.y - y;
            double scale = Math.min((width / 2.0 + 3) / Math.abs(dx), 51.0 / Math.abs(dy));
            return new Point(x + (int) Math.round(dx * scale), y + (int) Math.round(dy * scale));
        }

        void paint(Graphics2D g) {
            g.setStroke(SOLID);
            g.setColor(PAPER);
            g.fillRoundRect(x - width / 2, y - 48, width, 96, 16, 16);
            g.setColor(PEN);
            g.drawRoundRect(x - width / 2, y - 48, width, 96, 16, 16);
            g.setFont(Type.TITLE);
            int top = y + 9 - (lines.size() - 1) * 14;
            for (String line : lines) {
                centered(g, line, x, top);
                top += 28;
            }
        }

        @Override public String toString() { return "Box[]"; }
    }

    private static void centered(Graphics2D canvas, String text, int x, int y) {
        canvas.drawString(text, x - canvas.getFontMetrics().stringWidth(text) / 2, y);
    }

    private static Box box(String title, int x, int y, int width) throws IOException {
        var lines = new ArrayList<String>();
        String current = "";
        for (var word : title.split(" +")) {
            int size = measure(Type.TITLE, word);
            if (size < 0 || size > width - 24) return null;
            String next = current.isEmpty() ? word : current + " " + word;
            if (measure(Type.TITLE, next) > width - 24) {
                lines.add(current);
                current = word;
            } else current = next;
        }
        lines.add(current);
        return lines.size() > 3 ? null : new Box(x, y, width, lines);
    }

    private static void arrow(Graphics2D canvas, int x, int y, int toX, int toY, boolean dashed, boolean both) {
        var g = (Graphics2D) canvas.create();
        try {
            g.setColor(PEN);
            g.translate(x, y);
            g.rotate(Math.atan2(toY - y, toX - x));
            int end = (int) Math.hypot(toX - x, toY - y);
            g.setStroke(dashed ? DASHED : SOLID);
            g.drawLine(both ? 12 : 0, 0, end - 12, 0);
            g.fillPolygon(new int[]{end, end - 18, end - 18}, new int[]{0, -9, 9}, 3);
            if (both) g.fillPolygon(new int[]{0, 18, 18}, new int[]{0, -9, 9}, 3);
        } finally {
            g.dispose();
        }
    }

    private static Raster sequence(Block block, Model model) throws IOException {
        int count = model.labels().size();
        if (count > 5 || model.edges().size() > 16) return null;
        int cell = 1200 / count, height = 180 + model.edges().size() * 86;
        var boxes = new ArrayList<Box>();
        for (int i = 0; i < count; i++) {
            var box = box(model.labels().get(i), cell * i + cell / 2, 64, cell - 40);
            if (box == null) return null;
            boxes.add(box);
        }
        for (var edge : model.edges()) {
            int length = measure(Type.BODY, edge.label());
            if (length < 0 || length > cell * Math.abs(edge.to() - edge.from()) - 24) return null;
        }
        return paint(block.kind(), block.first(), block.last(), 1200, height, g -> {
            for (var box : boxes) {
                box.paint(g);
                g.setStroke(DASHED);
                g.drawLine(box.x, 112, box.x, height - 16);
            }
            int y = 184;
            for (var edge : model.edges()) {
                int left = boxes.get(edge.from()).x, right = boxes.get(edge.to()).x;
                arrow(g, left, y, right, y, edge.dashed(), false);
                int width = g.getFontMetrics(Type.BODY).stringWidth(edge.label());
                int middle = (left + right) / 2;
                g.setColor(Color.WHITE);
                g.fillRect(middle - width / 2 - 5, y - 41, width + 10, 32);
                g.setColor(PEN);
                g.setFont(Type.BODY);
                centered(g, edge.label(), middle, y - 18);
                y += 86;
            }
        });
    }

    /** Longest paths in a small DAG. A single cycle has its own layout. */
    private static Raster graph(Block block, Model model) throws IOException {
        int count = model.labels().size();
        int[] depth = new int[count];
        int ranks = 1;
        for (int round = 0; round < count; round++) {
            boolean done = true;
            for (var edge : model.edges()) {
                if (depth[edge.to()] > depth[edge.from()]) continue;
                depth[edge.to()] = depth[edge.from()] + 1;
                ranks = Math.max(ranks, depth[edge.to()] + 1);
                done = false;
            }
            if (done) break;
            if (round == count - 1) return block.kind() == Kind.FLOWCHART ? loop(block, model) : null;
        }
        for (var edge : model.edges()) if (depth[edge.to()] != depth[edge.from()] + 1) return null;
        int[] lanes = new int[ranks];
        int across = 1;
        for (int rank : depth) across = Math.max(across, ++lanes[rank]);
        var direction = model.direction();
        boolean horizontal = direction == Direction.LR || direction == Direction.RL;
        boolean reverse = direction == Direction.RL || direction == Direction.BT;
        int columns = horizontal ? ranks : across;
        int rows = horizontal ? across : ranks;
        if (columns > 8 || rows > 10) return null;
        int cell = Math.min(440, 1392 / columns), row = horizontal ? 145 : 176;
        int width = cell * columns, height = row * rows;
        int boxWidth = cell - (horizontal ? 70 : 24);
        var boxes = new ArrayList<Box>();
        int[] used = new int[ranks];
        for (int i = 0; i < count; i++) {
            int rank = depth[i];
            int offset = 2 * used[rank]++ + across - lanes[rank];
            int position = reverse ? ranks - rank - 1 : rank;
            int x = horizontal ? position * cell + cell / 2 : (offset + 1) * cell / 2;
            int y = horizontal ? (offset + 1) * row / 2 : position * row + row / 2;
            var box = box(model.labels().get(i), x, y, boxWidth);
            if (box == null) return null;
            boxes.add(box);
        }
        return paint(block.kind(), block.first(), block.last(), width, height, g -> {
            int sign = reverse ? -1 : 1;
            int dx = horizontal ? sign * (boxWidth / 2 + 3) : 0, dy = horizontal ? 0 : sign * 51;
            for (var edge : model.edges()) {
                var from = boxes.get(edge.from());
                var to = boxes.get(edge.to());
                arrow(g, from.x + dx, from.y + dy, to.x - dx, to.y - dy, edge.dashed(), edge.both());
            }
            for (var box : boxes) box.paint(g);
        });
    }

    /** Reserve the centre for an optional input. Follow the declared arrow direction from the first box. */
    private static Raster loop(Block block, Model model) throws IOException {
        var loop = model.loop();
        if (loop == null) return null;
        int count = loop.order().size();
        int width = 1392, height = count > 8 ? 856 : 624;
        int left = width / 6, right = width - left, top = 80, bottom = height - top;
        var rim = new ArrayList<Point>();
        rim.add(new Point(left, top));
        if (count >= 5) rim.add(new Point(width / 2, top));
        rim.add(new Point(right, top));
        int sides = Math.max(count - 6, 0);
        int east = (sides + 1) / 2, west = sides / 2;
        for (int k = 1; k <= east; k++) rim.add(new Point(right, top + k * (bottom - top) / (east + 1)));
        if (count >= 4) rim.add(new Point(right, bottom));
        if (count == 3 || count >= 6) rim.add(new Point(width / 2, bottom));
        if (count >= 4) rim.add(new Point(left, bottom));
        for (int k = 1; k <= west; k++) rim.add(new Point(left, bottom - k * (bottom - top) / (west + 1)));

        var direction = model.direction();
        boolean vertical = direction == Direction.TB || direction == Direction.BT;
        var boxes = new Box[model.labels().size()];
        // Keep the input inside a triangular route, clear of its sloping edges.
        var centre = new Point(width / 2, count == 3 ? top + (bottom - top) / 3 : height / 2);
        for (int i = 0; i < boxes.length; i++) {
            int index = loop.order().indexOf(i);
            var point = i == loop.feed() ? centre : rim.get(vertical ? (count - index) % count : index);
            boxes[i] = box(model.labels().get(i), direction == Direction.RL ? width - point.x : point.x,
                    direction == Direction.BT ? height - point.y : point.y, 392);
            if (boxes[i] == null) return null;
        }
        for (var edge : model.edges()) {
            var from = boxes[edge.from()];
            var to = boxes[edge.to()];
            for (var other : boxes) {
                if (other == from || other == to) continue;
                var bounds = new Rectangle(other.x - other.width / 2 - 4, other.y - 52, other.width + 8, 104);
                if (bounds.intersectsLine(from.x, from.y, to.x, to.y)) return null;
            }
        }
        return paint(block.kind(), block.first(), block.last(), width, height, g -> {
            for (var edge : model.edges()) {
                var from = boxes[edge.from()];
                var to = boxes[edge.to()];
                var start = from.toward(to);
                var end = to.toward(from);
                arrow(g, start.x, start.y, end.x, end.y, edge.dashed(), edge.both());
            }
            for (var box : boxes) box.paint(g);
        });
    }
}
