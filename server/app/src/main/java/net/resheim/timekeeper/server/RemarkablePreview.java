package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.RemarkableNotebook.require;
import static net.resheim.timekeeper.server.RemarkableScene.*;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.geom.Line2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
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
import java.util.UUID;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import net.resheim.timekeeper.server.RemarkableSource.Anchor;

/** Bounded PNG crops of visible ink and images. Never infer the page coordinates of anchored groups. */
final class RemarkablePreview implements Visitor {
    private static final Item ROOT = new Item(0, 1);
    private static final int[] COLORS = {
        0x171717, 0x777777, 0xffffff, 0xf7dc50, 0x80d578, 0xf497ae, 0x2859ba,
        0xbc2532, 0x999999, 0xffdb40, 0x288244, 0x00a5bc, 0xbd298d, 0xffc400
    };

    record Panel(UUID page, UUID author, long group, List<Anchor> targets, int strokes, int images, ByteBuffer png) {
        Panel {
            targets = List.copyOf(targets);
            png = png.asReadOnlyBuffer();
        }
        boolean anchored() { return !targets.isEmpty(); }
        @Override public ByteBuffer png() { return png.asReadOnlyBuffer(); }
        @Override public String toString() { return "Panel[]"; }
    }

    @FunctionalInterface
    private interface Graphic {
        void paint(Graphics2D canvas) throws IOException;
    }

    private static final class Group {
        final List<Run<Graphic>> items = new ArrayList<>();
        Graphic picture;
        Rectangle2D bounds;
        boolean declared, visible;
        Item parent, anchor;
        int strokes, images;

        void include(double x, double y) throws IOException {
            require(Math.abs(x) <= 100_000 && Math.abs(y) <= 100_000);
            if (bounds == null) bounds = new Rectangle2D.Double(x, y, 0, 0);
            else bounds.add(x, y);
        }
    }

    private final RemarkableNotebook book;
    private final Map<Item, Placement> placements = new HashMap<>();
    private final Map<Item, Group> groups = new LinkedHashMap<>();
    private final Map<Integer, UUID> authors = new HashMap<>();
    private final HashSet<Item> seen = new HashSet<>();
    private int remainingPoints = 100_000;
    private int remainingImageBytes = 32 * 1024 * 1024;
    private int remainingPixels = 16_000_000;
    private int remainingOutput = 8_000_000;
    private double remainingArea = 32_000_000;

    private RemarkablePreview(RemarkableNotebook book) {
        this.book = book;
    }

    private static RemarkablePreview read(RemarkableNotebook book, UUID page) throws IOException {
        var preview = new RemarkablePreview(book);
        var current = book.pages().stream().filter(p -> p.id().equals(page)).findFirst().orElseThrow(IOException::new);
        for (var placed : current.placements()) preview.placements.put(placed.item(), placed);
        visit(book.member(book.document() + "/" + page + ".rm"), preview);
        return preview;
    }

    static List<Panel> render(RemarkableNotebook book, UUID page) throws IOException {
        try {
            return read(book, page).panels(page);
        } catch (IOException | BufferUnderflowException | IllegalArgumentException | IndexOutOfBoundsException failure) {
            throw new IOException("Cannot preview this reMarkable page");
        }
    }

    record Layers(ByteBuffer image, ByteBuffer ink) {}
    private enum Part { ALL, IMAGE, INK }

    /** Both PNGs use the same crop, scale and origin. Only the verified generated layer can be separated. */
    static Layers layers(RemarkableNotebook book, RemarkableIllustrations.Figure figure) throws IOException {
        try {
            RemarkableIllustrations.verifyPage(book, figure);
            var preview = read(book, figure.page());
            var layer = preview.groups.get(RemarkableNewNotebook.LAYER);
            var root = preview.groups.get(ROOT);
            require(preview.placements.isEmpty() && layer != null && layer.declared && layer.visible && layer.anchor == null
                    && ROOT.equals(layer.parent) && root != null && root.declared && root.visible && root.anchor == null
                    && layer.images == 1 && layer.picture != null);
            for (var group : preview.groups.values()) require(group == layer || group.bounds == null);
            var ordered = order(layer.items);
            // An earlier pen mark might be hidden by the figure. Never bring it to the front.
            require(ordered.stream().map(item -> item.value).filter(java.util.Objects::nonNull).findFirst()
                    .orElseThrow(IOException::new) == layer.picture);
            var image = preview.paint(layer, ordered, Part.IMAGE);
            var ink = layer.strokes == 0 ? null : preview.paint(layer, ordered, Part.INK);
            return new Layers(image, ink);
        } catch (BufferUnderflowException | IllegalArgumentException | IndexOutOfBoundsException failure) {
            throw new IOException("Cannot separate this reMarkable page");
        }
    }

    private Group group(Item id) throws IOException {
        require(!END.equals(id));
        var group = groups.computeIfAbsent(id, ignored -> new Group());
        require(groups.size() <= 4096);
        return group;
    }

    @Override public void record(int tag, ByteBuffer body) throws IOException {
        switch (tag >>> 24) {
            case 0, 1, 7, 10, 13, 14 -> { /* Metadata, tree declarations, typed text and asset declarations. */ }
            case 9 -> {
                require(tag == 0x09010100 && authors.isEmpty());
                readAuthors(body, authors);
            }
            case 2 -> {
                require(tag == 0x02020100 || tag == 0x02010100);
                var group = group(id(body, 0x1f));
                require(!group.declared);
                group.declared = true;
                nested(body, 0x2c); // Label, never rendered.
                var visible = nested(body, 0x3c);
                id(visible, 0x1f);
                require(visible.get() == 0x21 && visible.remaining() == 1);
                int flag = visible.get();
                require(flag == 0 || flag == 1);
                group.visible = flag == 1;
                if (body.hasRemaining()) {
                    var anchor = nested(body, 0x7c);
                    id(anchor, 0x1f); // Last writer, independent of the referenced text item.
                    group.anchor = id(anchor, 0x2f);
                    require(!anchor.hasRemaining());
                    // Leave type, threshold and origin untouched. A target alone gives no page coordinates.
                    for (int field = 8; field <= 10; field++) {
                        require(count(body) == (field << 4 | 0x0c));
                        take(body, body.getInt());
                    }
                }
                require(!body.hasRemaining());
            }
            case 3, 4, 5, 8, 15 -> item(tag, body);
            default -> throw new IOException("Unsupported scene record");
        }
    }

    private void item(int tag, ByteBuffer body) throws IOException {
        int type = tag >>> 24;
        require((tag & 0xffffff) == (type == 15 || type == 5 ? 0x020200 : 0x010100));
        Item parent = id(body, 0x1f), key = id(body, 0x2f), left = id(body, 0x3f), right = id(body, 0x4f);
        require(!key.equals(END) && seen.add(key) && body.get() == 0x54);
        int deleted = body.getInt();
        var group = group(parent);
        Graphic graphic = null;
        if (deleted == 0) {
            var value = nested(body, 0x6c);
            switch (type) {
                case 3 -> require(value.get() == 1); // Text highlight, outside the ink crop.
                case 4 -> {
                    require(value.get() == 2);
                    Item childId = id(value, 0x2f);
                    var child = group(childId);
                    require(!ROOT.equals(childId) && child.parent == null && !value.hasRemaining());
                    child.parent = parent;
                }
                case 5 -> graphic = stroke(group, value);
                case 15 -> group.picture = graphic = picture(group, placements.remove(key));
                default -> throw new IOException("Missing deletion length");
            }
        }
        require(deleted >= 0 && !body.hasRemaining() && key.counter() <= Long.MAX_VALUE - Math.max(0, deleted - 1));
        Item last = new Item(key.author(), key.counter() + Math.max(0, deleted - 1));
        group.items.add(new Run<>(key, last, left, right, graphic));
    }

    private List<Panel> panels(UUID page) throws IOException {
        require(placements.isEmpty());
        var panels = new ArrayList<Panel>();
        for (var entry : groups.entrySet()) {
            var group = entry.getValue();
            Item key = entry.getKey();
            boolean visible = true;
            var targets = new ArrayList<Anchor>();
            for (int depth = 0; ; depth++) {
                Group current = groups.get(key);
                require(depth < 64 && current != null && current.declared);
                visible &= current.visible;
                if (current.anchor != null && group.bounds != null) {
                    var target = current.anchor;
                    UUID author = target.author() == 0 ? SYSTEM_AUTHOR : authors.get(target.author());
                    require(author != null);
                    targets.add(new Anchor(page, author, target.counter()));
                }
                if (ROOT.equals(key)) break;
                key = current.parent;
            }
            if (group.bounds == null || !visible) continue;
            key = entry.getKey();
            UUID author = key.author() == 0 ? SYSTEM_AUTHOR : authors.get(key.author());
            require(author != null && panels.size() < 64);
            panels.add(new Panel(page, author, key.counter(), targets, group.strokes, group.images,
                    paint(group, order(group.items), Part.ALL)));
        }
        return List.copyOf(panels);
    }

    private ByteBuffer paint(Group group, List<Run<Graphic>> ordered, Part part) throws IOException {
        var area = group.bounds;
        double scale = Math.min(1, 1000 / Math.max(area.getWidth(), area.getHeight()));
        int width = (int) Math.ceil(area.getWidth() * scale) + 24;
        int height = (int) Math.ceil(area.getHeight() * scale) + 24;
        remainingOutput -= width * height;
        require(remainingOutput >= 0);
        var image = new BufferedImage(width, height,
                part == Part.INK ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        var canvas = image.createGraphics();
        try {
            if (part != Part.INK) {
                canvas.setColor(Color.WHITE);
                canvas.fillRect(0, 0, width, height);
            }
            canvas.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            canvas.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            canvas.translate(12, 12);
            canvas.scale(scale, scale);
            canvas.translate(-area.getX(), -area.getY());
            for (var item : ordered) {
                if (item.value == null || part == Part.INK && item.value == group.picture
                        || part == Part.IMAGE && item.value != group.picture) continue;
                item.value.paint(canvas);
            }
        } finally {
            canvas.dispose();
        }
        return png(image);
    }

    /** Bound even an incompressible RGB preview and omit the source file's private PNG metadata. */
    static ByteBuffer thumbnail(byte[] source) throws IOException {
        checkPng("graphic.png", source);
        var data = ByteBuffer.wrap(source);
        int width = data.getInt(16), height = data.getInt(20);
        require(width <= 8192 && height <= 8192);
        var original = pixels(data);
        double scale = Math.min(1, 512d / Math.max(width, height));
        int w = (int) Math.ceil(width * scale), h = (int) Math.ceil(height * scale);
        var image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var canvas = image.createGraphics();
        try {
            canvas.setColor(Color.WHITE);
            canvas.fillRect(0, 0, w, h);
            canvas.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            canvas.drawImage(original, 0, 0, w, h, null);
        } finally {
            canvas.dispose();
        }
        return png(image);
    }

    private static ByteBuffer png(BufferedImage image) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new MemoryCacheImageOutputStream(bytes)) {
            require(ImageIO.write(image, "png", output));
        }
        return ByteBuffer.wrap(bytes.toByteArray());
    }

    private record Point(float x, float y, float width) {}

    private Graphic stroke(Group group, ByteBuffer data) throws IOException {
        require(data.get() == 3 && data.get() == 0x14);
        int tool = data.getInt();
        require(switch (tool) {
            case 0, 1, 2, 3, 4, 5, 7, 12, 13, 14, 15, 16, 17, 18, 21, 23 -> true;
            default -> false; // In particular, never draw an eraser as a pen.
        });
        require(data.get() == 0x24);
        int color = data.getInt();
        require(color >= 0 && color < COLORS.length);
        require(data.get() == 0x38 && Double.isFinite(data.getDouble()));
        require(data.get() == 0x44 && Float.isFinite(data.getFloat()));
        var raw = nested(data, 0x5c);
        int size = raw.remaining() / 14;
        require(size > 0 && raw.remaining() % 14 == 0 && size <= remainingPoints);
        remainingPoints -= size;
        var points = new Point[size];
        for (int i = 0; i < size; i++) {
            float x = raw.getFloat(), y = raw.getFloat();
            raw.getShort(); // Speed
            float width = Math.max(1, Short.toUnsignedInt(raw.getShort()) / 4f);
            raw.getShort(); // Direction and pressure
            require(width <= 128);
            group.include(x - width / 2, y - width / 2);
            group.include(x + width / 2, y + width / 2);
            var a = new Point(x, y, width);
            points[i] = a;
            var b = points[Math.max(0, i - 1)];
            if (width > b.width) {
                group.include(b.x - width / 2, b.y - width / 2);
                group.include(b.x + width / 2, b.y + width / 2);
            }
            remainingArea -= width * (width + Math.hypot(b.x - a.x, b.y - a.y));
            require(remainingArea >= 0);
        }
        id(data, 0x6f);
        if (data.hasRemaining() && data.get(data.position()) == 0x7f) id(data, 0x7f);
        int argb = (tool == 5 || tool == 18 ? 0x70000000 : 0xff000000) | COLORS[color];
        if (data.hasRemaining()) {
            require(count(data) == 0x84);
            argb = data.getInt();
        }
        require(!data.hasRemaining());
        var ink = new Color(argb, true);
        group.strokes++;
        return canvas -> {
            canvas.setColor(ink);
            for (int i = 0; i < points.length; i++) {
                var a = points[i];
                var b = points[Math.max(0, i - 1)];
                canvas.setStroke(new BasicStroke(a.width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                canvas.draw(new Line2D.Float(b.x, b.y, a.x, a.y));
            }
        };
    }

    private Graphic picture(Group group, Placement placed) throws IOException {
        require(placed != null);
        var quad = placed.vertices();
        var a = quad.get(0);
        var c = quad.get(2);
        require(a.x() < c.x() && a.y() < c.y() && a.u() == 0 && a.v() == 0 && c.u() == 1 && c.v() == 1);
        require(quad.get(1).equals(new Vertex(c.x(), a.y(), 1, 0)));
        require(quad.get(3).equals(new Vertex(a.x(), c.y(), 0, 1)));
        group.include(a.x(), a.y());
        group.include(c.x(), c.y());
        group.images++;
        return canvas -> {
            var image = decode(book.member(placed.member()));
            var transform = AffineTransform.getTranslateInstance(a.x(), a.y());
            transform.scale((c.x() - a.x()) / image.getWidth(), (c.y() - a.y()) / image.getHeight());
            canvas.drawImage(image, transform, null);
        };
    }

    // CRCs, framing and per-image pixel limits were checked on archive ingestion. Only decode
    // bounded raster chunks. Exclude profiles and compressed text before invoking the PNG reader.
    private BufferedImage decode(ByteBuffer data) throws IOException {
        int width = data.getInt(16), height = data.getInt(20);
        require(width <= 8192 && height <= 8192 && width * height <= remainingPixels);
        require(data.remaining() <= remainingImageBytes);
        remainingImageBytes -= data.remaining();
        remainingPixels -= width * height;
        return pixels(data);
    }

    private static BufferedImage pixels(ByteBuffer data) throws IOException {
        var bytes = new byte[data.remaining()];
        data.get(bytes, 0, 8);
        int length = 8;
        while (data.hasRemaining()) {
            int size = data.getInt(data.position()) + 12;
            int type = data.getInt(data.position() + 4);
            if (type == 0x504c5445) require(size <= 768 + 12); // PLTE
            if (type == 0x74524e53) require(size <= 256 + 12); // tRNS
            if (type == 0x49484452 || type == 0x49444154 || type == 0x49454e44
                    || type == 0x504c5445 || type == 0x74524e53) {
                data.get(bytes, length, size);
                length += size;
            } else {
                require((type & 0x20000000) != 0);
                data.position(data.position() + size);
            }
        }
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes, 0, length))) {
            var reader = ImageIO.getImageReadersByFormatName("png").next();
            try {
                reader.setInput(input, true, true);
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        }
    }
}
