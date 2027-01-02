package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableNotebook.require;
import static net.resheim.timekeeper.server.RemarkableScene.*;
import static net.resheim.timekeeper.server.RemarkableTextEdit.Bytes;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import net.resheim.timekeeper.server.RemarkableDiagram.Kind;
import net.resheim.timekeeper.server.RemarkableSource.Anchor;
import net.resheim.timekeeper.server.RemarkableSource.Baseline;
import net.resheim.timekeeper.server.RemarkableSource.Identity;

/** Isolated graphic pages. Keep the authored text and all page identities independent. */
final class RemarkableIllustrations {
    private RemarkableIllustrations() {}

    /** A linked file can be repaired independently of the Markdown that references it. */
    static final class InvalidAttachment extends IOException {
        InvalidAttachment(IOException cause) { super(cause); }
    }

    record Figure(Kind kind, int first, int last, Anchor start, Anchor end, String sourceHash,
            UUID page, UUID asset, String imageHash, String sceneHash, UUID sourceAsset, String renderer) {
        @Override public String toString() { return "Figure[" + kind + "]"; }

        /** Every original row must still be adjacent, even when two tables have identical bytes. */
        Figure locate(Baseline before, Baseline after) throws IOException {
            int at = 0;
            while (at < after.spans().size() && !start.equals(after.spans().get(at).anchor())) at++;
            int length = last - first + 1;
            require(at + length <= after.spans().size());
            for (int i = 0; i < length; i++) {
                var row = before.spans().get(first + i);
                require(!row.separator() && row.anchor().equals(after.spans().get(at + i).anchor()));
            }
            return at == first ? this : new Figure(kind, at, at + length - 1, start, end, sourceHash,
                    page, asset, imageHash, sceneHash, sourceAsset, renderer);
        }

        RemarkableDiagram.Raster match(List<RemarkableDiagram.Raster> rendered) throws IOException {
            return rendered.stream().filter(item -> item.first() == first && item.last() == last && item.kind() == kind)
                    .findFirst().orElseThrow(() -> new IOException("Changed graphic block"));
        }
    }

    record Proposal(RemarkableNotebook notebook, List<Figure> figures) {
        Proposal { figures = List.copyOf(figures); }
        @Override public String toString() { return "Proposal[figures=" + figures.size() + "]"; }
    }

    private static String hash(byte[] source, Baseline baseline, int first, int last) {
        return JournalMarkdown.hash(Arrays.copyOfRange(source, baseline.spans().get(first).start(),
                baseline.spans().get(last).end()));
    }

    static Proposal create(Identity note, UUID page, UUID author, UUID parent, String title, long millis, byte[] source)
            throws IOException {
        return create(note, page, author, parent, title, millis, source, List.of());
    }

    static Proposal create(Identity note, UUID page, UUID author, UUID parent, String title, long millis, byte[] source,
            List<RemarkableImages.Picture> attachments) throws IOException {
        var book = RemarkableNewNotebook.create(note, page, author, parent, title, millis, source, true);
        return addFigures(note, book, author, source, attachments);
    }

    static Proposal addFigures(Identity note, RemarkableNotebook book, UUID author, byte[] source,
            List<RemarkableImages.Picture> attachments) throws IOException {
        return addFigures(note, book, author, source, attachments, List.of());
    }

    static Proposal addFigures(Identity note, RemarkableNotebook book, UUID author, byte[] source,
            List<RemarkableImages.Picture> attachments, List<Figure> existing) throws IOException {
        var images = new ArrayList<>(RemarkableDiagram.render(RemarkableSource.literalBody(note, source)));
        require(images.size() + attachments.size() <= 8);
        try {
            return illustrate(note, book, author, source, images, attachments, existing);
        } catch (IOException failure) {
            if (attachments.isEmpty()) throw failure;
            throw new InvalidAttachment(failure);
        }
    }

    private static Proposal illustrate(Identity note, RemarkableNotebook book, UUID author, byte[] source,
            List<RemarkableDiagram.Raster> images, List<RemarkableImages.Picture> attachments,
            List<Figure> existing) throws IOException {
        var dependencies = new java.util.HashMap<Integer, RemarkableImages.Dependency>();
        for (var attachment : attachments) {
            var image = attachment.raster();
            require(dependencies.put(image.first(), attachment.dependency()) == null);
            images.add(image);
        }
        require(images.stream().mapToLong(i -> (long) i.width() * i.height()).sum() <= 8_000_000);
        images.sort(java.util.Comparator.comparingInt(RemarkableDiagram.Raster::first));
        if (images.isEmpty()) return new Proposal(book, List.of());
        var baseline = RemarkableText.read(book).bind(note, source);
        var doc = note.notebook();
        var files = new TreeMap<String, byte[]>();
        for (String member : book.memberNames()) files.put(member, bytes(book.member(member)));
        var content = (ObjectNode) JsonValues.MAPPER.readTree(files.get(doc + ".content"));
        var pages = (ArrayNode) content.at("/cPages/pages");
        var figures = new ArrayList<Figure>();
        int retained = 0, inserted = 0;
        for (var image : images) {
            var start = baseline.spans().get(image.first()).anchor();
            var end = baseline.spans().get(image.last()).anchor();
            require(start != null && end != null);
            // Never deduplicate by source bytes. Two identical blocks may have completely different annotations.
            UUID id = ImportLedger.identifier("remarkable-page", doc.toString(), start.page().toString(),
                    start.author().toString(), Long.toString(start.counter()));
            UUID asset = ImportLedger.identifier("remarkable-picture", id.toString());
            String name = asset + ".png";
            // Original exports use ba, bb, bc, ... . Allocate a key between existing neighbors (ba < baa < bb)
            // and fresh timestamps for new pages. Never move a retained page or reuse its property clocks.
            boolean keep = retained < existing.size() && existing.get(retained).page().equals(id);
            int ordinal = keep ? ++retained : existing.size() + ++inserted;
            String key = keep || existing.isEmpty() ? "b" + (char) ('a' + ordinal)
                    : "b" + (char) ('a' + retained) + (char) ('a' + inserted - 1);
            var manifest = pages.addObject().put("id", id.toString());
            manifest.putObject("idx").put("timestamp", "1:" + (ordinal * 2 + 2)).put("value", key);
            manifest.putObject("template").put("timestamp", "1:" + (ordinal * 2 + 3)).put("value", "Blank");
            var dependency = dependencies.get(image.first());
            byte[] scene = scene(author, asset, name, image.width(), image.height(),
                    dependency == null ? null : dependency.link());
            require(files.putIfAbsent(doc + "/" + id + ".rm", scene) == null);
            files.put(doc + "/" + id + "/" + name, image.png());
            figures.add(new Figure(image.kind(), image.first(), image.last(), start, end,
                    hash(source, baseline, image.first(), image.last()), id, asset,
                    JournalMarkdown.hash(image.png()), JournalMarkdown.hash(scene), dependency == null ? null : dependency.entry(),
                    image.kind().diagram() ? RemarkableDrawing.VERSION : null));
        }
        require(retained == existing.size());
        content.put("pageCount", pages.size());
        files.put(doc + ".content", JsonValues.MAPPER.writeValueAsBytes(content));
        files.put(doc + ".pagedata", "Blank\n".repeat(pages.size()).getBytes(UTF_8));
        var proposal = RemarkableNotebook.assemble(files);
        require(RemarkableText.read(proposal).bind(note, source).equals(baseline));
        verify(proposal, baseline, source, figures);
        for (var figure : figures) {
            if (figure.kind == Kind.ATTACHMENT)
                require(RemarkablePreview.render(proposal, figure.page).size() == 1);
        }
        return new Proposal(proposal, figures);
    }

    private record Replacement(String original, String revised, String scene, String layout) {}

    /** The only authority to replace a mapped PNG. Scoped to one source mapping, layout and byte pair. */
    static final class Refresh {
        private final Proposal proposal;
        private final Map<String, Replacement> changed;

        private Refresh(Proposal proposal, Map<String, Replacement> changed) {
            this.proposal = proposal;
            this.changed = Map.copyOf(changed);
        }

        Proposal proposal() { return proposal; }
        boolean changed() { return !changed.isEmpty(); }

        boolean permits(Map<String, RemarkableLibrary.Entry> prior, RemarkableNotebook candidate, String name, String digest) {
            var change = changed.get(name);
            return change != null && prior.containsKey(name) && prior.containsKey(change.scene)
                    && change.original.equals(prior.get(name).hash()) && change.revised.equals(digest)
                    && change.layout.equals(prior.get(change.scene).hash())
                    && candidate.member(change.scene).equals(proposal.notebook.member(change.scene));
        }
    }

    private static Map<Integer, RemarkableImages.Picture> changedPictures(Identity note, byte[] source,
            List<Figure> figures, List<RemarkableImages.Picture> attachments) throws IOException {
        var originals = RemarkableImages.dependencies(note, source, figures);
        if (attachments.isEmpty()) return Map.of();
        require(originals.size() == attachments.size());
        var changes = new TreeMap<Integer, RemarkableImages.Picture>();
        for (int i = 0; i < originals.size(); i++) {
            var old = originals.get(i);
            var picture = attachments.get(i);
            var next = picture.dependency();
            require(old.entry().equals(next.entry()) && old.link().sameTarget(next.link()));
            if (!old.hash().equals(next.hash())) changes.put(old.link().line(), picture);
        }
        return changes;
    }

    /** Replace a mapped raster only when every placement byte and both native scenes are still pristine. */
    static Refresh refresh(Identity note, RemarkableCopy.Contents base, RemarkableNotebook candidate, byte[] source,
            List<RemarkableImages.Picture> attachments) throws IOException {
        var baseline = RemarkableText.read(candidate).bind(note, source);
        // Check the peer's graphic objects against the old map before interpreting any authored changes.
        verify(candidate, base.baseline(), base.typed(base.source()), base.figures());
        var mapped = new ArrayList<Figure>();
        for (var figure : base.figures()) mapped.add(figure.locate(base.baseline(), baseline));
        var pictures = changedPictures(note, source, mapped, attachments);
        var figures = new ArrayList<Figure>();
        var replacements = new TreeMap<String, Replacement>();
        var rasters = new TreeMap<String, byte[]>();
        List<RemarkableDiagram.Raster> rendered = null;
        List<RemarkableDiagram.Block> blocks = null;
        RemarkableDiagram.Occurrences previousDiagrams = null, currentDiagrams = null;
        for (var figure : mapped) {
            var digest = hash(source, baseline, figure.first, figure.last);
            var picture = pictures.get(figure.first);
            boolean sameSource = digest.equals(figure.sourceHash);
            if (!sameSource && figure.kind.diagram()) {
                if (previousDiagrams == null) {
                    var before = RemarkableSource.literalBody(note, base.typed(base.source()));
                    previousDiagrams = RemarkableDiagram.Occurrences.of(before);
                    currentDiagrams = RemarkableDiagram.Occurrences.of(RemarkableSource.literalBody(note, source));
                }
                var matched = previousDiagrams.corresponding(base.figures().get(figures.size()), currentDiagrams);
                require(matched != null && matched.first() == figure.first && matched.last() == figure.last);
            }
            if (!sameSource && figure.kind == Kind.ATTACHMENT && picture == null) {
                // The prose or checkbox beside a mapped embed can change without moving its page.
                var old = base.figures().get(figures.size());
                var before = RemarkableImages.dependencies(note, base.typed(base.source()), List.of(old)).getFirst();
                var after = RemarkableImages.dependencies(note, source, List.of(figure)).getFirst();
                require(before.link().sameTarget(after.link()));
                figures.add(new Figure(figure.kind, figure.first, figure.last, figure.start, figure.end, digest,
                        figure.page, figure.asset, figure.imageHash, figure.sceneHash, figure.sourceAsset, figure.renderer));
                continue;
            }
            if (sameSource && picture == null) {
                // An adjacent row or an enclosing fence can change the block without changing any of its old bytes.
                if (figure.kind != Kind.ATTACHMENT && !baseline.digest().equals(base.baseline().digest())) {
                    if (blocks == null) blocks = RemarkableDiagram.blocks(RemarkableSource.literalBody(note, source));
                    require(blocks.stream().anyMatch(block -> block.kind() == figure.kind
                            && block.first() == figure.first && block.last() == figure.last));
                }
                figures.add(figure);
                continue;
            }
            String stem = candidate.document() + "/" + figure.page;
            String scene = stem + ".rm";
            String member = stem + "/" + figure.asset + ".png";
            require(candidate.member(scene).equals(base.notebook().member(scene))
                    && JournalMarkdown.hash(bytes(candidate.member(scene))).equals(figure.sceneHash));
            RemarkableDiagram.Raster image;
            if (figure.kind == Kind.ATTACHMENT) {
                require(sameSource && picture != null);
                image = picture.raster();
            } else {
                if (rendered == null) rendered = RemarkableDiagram.render(RemarkableSource.literalBody(note, source));
                image = figure.match(rendered);
            }
            var original = candidate.member(member);
            require(original.getInt(16) == image.width() && original.getInt(20) == image.height());
            String revised = JournalMarkdown.hash(image.png());
            if (!revised.equals(figure.imageHash)) {
                replacements.put(member, new Replacement(figure.imageHash, revised, scene, figure.sceneHash));
                rasters.put(member, image.png());
            }
            figures.add(new Figure(figure.kind, figure.first, figure.last, figure.start, figure.end, digest,
                    figure.page, figure.asset, revised, figure.sceneHash, figure.sourceAsset,
                    figure.kind.diagram() ? RemarkableDrawing.VERSION : null));
        }
        if (!replacements.isEmpty()) {
            for (String name : candidate.memberNames())
                if (!rasters.containsKey(name)) rasters.put(name, bytes(candidate.member(name)));
            candidate = RemarkableNotebook.assemble(rasters);
            for (var figure : figures) {
                if (pictures.containsKey(figure.first)) require(RemarkablePreview.render(candidate, figure.page).size() == 1);
            }
        }
        verify(candidate, baseline, source, figures);
        return new Refresh(new Proposal(candidate, figures), replacements);
    }

    static void verify(RemarkableNotebook book, Baseline baseline, byte[] source, List<Figure> figures) throws IOException {
        require(figures.size() <= 8 && figures.size() < book.pages().size());
        int previous = -1;
        for (int index = 0; index < figures.size(); index++) {
            var figure = figures.get(index);
            require((figure.kind == Kind.ATTACHMENT) == (figure.sourceAsset != null));
            // Earlier Mermaid copies have no renderer tag. Their saved bytes remain authoritative.
            if (figure.renderer != null) require(figure.kind.diagram()
                    && (RemarkableDrawing.VERSION.equals(figure.renderer) || "dagsverk-epaper-1".equals(figure.renderer)));
            if (figure.kind == Kind.PLANTUML) require(figure.renderer != null);
            require(figure.first > previous && figure.last >= figure.first && figure.last < baseline.spans().size());
            previous = figure.last;
            require(!baseline.spans().get(figure.first).separator() && !baseline.spans().get(figure.last).separator()
                    && baseline.spans().get(figure.first).anchor().equals(figure.start)
                    && baseline.spans().get(figure.last).anchor().equals(figure.end)
                    && hash(source, baseline, figure.first, figure.last).equals(figure.sourceHash));
            require(book.pages().get(index + 1).id().equals(figure.page));
            verifyPage(book, figure);
        }
    }

    static void verifyPage(RemarkableNotebook book, Figure figure) throws IOException {
        var item = book.pages().stream().filter(page -> page.id().equals(figure.page))
                .findFirst().orElseThrow(IOException::new);
        require(item.placements().size() == 1);
        var placed = item.placements().getFirst();
        String stem = book.document() + "/" + item.id();
        require(placed.asset().equals(figure.asset) && placed.member().equals(stem + "/" + figure.asset + ".png"));
        require(JournalMarkdown.hash(bytes(book.member(placed.member()))).equals(figure.imageHash));
        // A native pen record may change independently. Every other byte still identifies the original layout.
        var layout = new Bytes().append(header());
        visit(book.member(stem + ".rm"), (tag, body) -> {
            if (tag >>> 24 != 5) layout.record(tag, new Bytes().append(bytes(body)));
        });
        require(JournalMarkdown.hash(layout.array()).equals(figure.sceneHash));
    }

    private static byte[] bytes(ByteBuffer buffer) {
        var data = new byte[buffer.remaining()];
        buffer.get(data);
        return data;
    }

    private static Bytes value(Item stamp, Bytes contents) {
        return new Bytes().octet(0x1f).id(stamp).block(0x2c, contents);
    }

    /** Image info 3/3 and image item 2/2 from the independently generated v6 fixture. */
    private static byte[] scene(UUID author, UUID asset, String filename, int width, int height, RemarkableImages.Link link) {
        var stamp = new Item(1, 600);
        var picture = new Item(1, 601);
        byte[] utf = filename.getBytes(UTF_8);
        var name = value(stamp, new Bytes().count(utf.length).octet(1).append(utf));
        var flags = value(stamp, new Bytes().octet(0x11).octet(0));
        var entry = new Bytes().uuid(asset).block(0x1c, name).block(0x2c, flags);
        var info = new Bytes().block(0x1c, new Bytes().count(1).block(0x0c, entry));
        float scale = Math.min(1f, Math.min(936f / width, 1280f / height));
        if (link != null && link.width() != null) scale = Math.min(scale, (float) link.width() / width);
        if (link != null && link.height() != null) scale = Math.min(scale, (float) link.height() / height);
        float x = width * scale / 2, y = 180, bottom = y + height * scale;
        var vertices = new Bytes().count(16);
        for (float v : new float[]{-x,y,0,0, x,y,1,0, x,bottom,1,1, -x,bottom,0,1})
            vertices.integer(Float.floatToIntBits(v));
        var indices = new Bytes().count(6);
        for (int vertex : new int[]{0,1,2,2,3,0}) indices.integer(vertex);
        var body = new Bytes().octet(7).block(0x1c, value(picture, new Bytes().uuid(asset)))
                .octet(0x2f).id(picture).block(0x3c, vertices).block(0x4c, indices);
        var item = new Bytes().octet(0x1f).id(RemarkableNewNotebook.LAYER).octet(0x2f).id(picture)
                .octet(0x3f).id(END).octet(0x4f).id(END).octet(0x54).integer(0).block(0x6c, body);
        return new Bytes().append(RemarkableNewNotebook.blank(author))
                .record(0x0e030300, info).record(0x0f020200, item).array();
    }
}
