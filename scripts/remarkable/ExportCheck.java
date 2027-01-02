package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.RemarkableNotebook.require;
import static net.resheim.timekeeper.server.RemarkableScene.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;

import net.resheim.timekeeper.server.RemarkablePreview.Panel;
import net.resheim.timekeeper.server.RemarkableSource.Anchor;

/** Read-only checks against the packaged codec. Do not print paths, identifiers, text or native data. */
public final class ExportCheck {
    private static String stage = "inputs";

    private record Block(int tag, ByteBuffer bytes) {}

    /** Keep the order and exact payload of opaque records even where the rendered pixels agree. */
    private static final class Scene implements Visitor {
        private final List<Block> records = new ArrayList<>();
        private final Map<Integer, UUID> authors = new HashMap<>();

        Scene(ByteBuffer data) throws IOException {
            visit(data, this);
        }

        @Override public void record(int tag, ByteBuffer body) throws IOException {
            if (tag == 0x07010100) {
                require(id(body, 0x1f).equals(END));
                var content = nested(body, 0x2c);
                nested(content, 0x1c); // Text runs are checked through the actual source mapping below.
                records.add(new Block(tag, content)); // Paragraph styles.
                records.add(new Block(tag, body)); // Position, width and any opaque tail.
            } else if (tag == 0x09010100) {
                readAuthors(body, authors);
                records.add(new Block(tag, body)); // Record position. Old slots must still identify the same authors.
            } else if (tag == 0x0a010000 && (body.remaining() == 20 || body.remaining() == 25)) {
                byte[] stats = RemarkableReview.bytes(body);
                for (int i = 0; i < stats.length; i += 5) require(stats[i] == (i / 5 + 1) * 16 + 4);
                Arrays.fill(stats, 11, 15, (byte) 0); // Character count.
                Arrays.fill(stats, 16, 20, (byte) 0); // Paragraph count.
                records.add(new Block(tag, ByteBuffer.wrap(stats)));
            } else {
                records.add(new Block(tag, body));
            }
        }

        boolean retainedBy(Scene next) {
            return next.authors.entrySet().containsAll(authors.entrySet()) && records.equals(next.records);
        }

        List<Block> ofType(int type) {
            return records.stream().filter(record -> record.tag() >>> 24 == type).toList();
        }
    }

    /** Explain differences on the original pages without weakening the full ordered comparison. */
    private static final class Counts {
        private int original, current, changedPages;

        boolean compare(Collection<?> before, Collection<?> after) {
            original += before.size();
            current += after.size();
            if (before.equals(after)) return true;
            changedPages++;
            return false;
        }

        void report(String kind) {
            if (original + current > 0) {
                System.out.printf("Compared %s on existing pages. Before %d. After %d. Pages changed %d.%n",
                        kind, original, current, changedPages);
            }
        }
    }

    private static Map<String, ByteBuffer> linked(RemarkableNotebook notebook, int index) {
        var assets = new HashMap<String, ByteBuffer>();
        for (var placement : notebook.pages().get(index).placements()) {
            assets.computeIfAbsent(placement.member(), notebook::member);
        }
        return assets;
    }

    private static String difference(boolean same) {
        return same ? "unchanged" : "changed";
    }

    /** Compare ordered placements on a known page. Never use identical pixels to match occurrences. */
    private static void reportPictures(int page, List<Placement> before, List<Placement> after,
            boolean sameAuthors, boolean sameFiles, boolean sameInk, boolean sameDeletions) {
        if (before.isEmpty() && after.isEmpty()) return;
        boolean sameCount = before.size() == after.size();
        boolean sameItems = sameCount && sameAuthors, sameAssets = sameCount, sameGeometry = sameCount;
        for (int i = 0; sameCount && i < before.size(); i++) {
            var old = before.get(i);
            var current = after.get(i);
            sameItems &= old.item().equals(current.item());
            sameAssets &= old.asset().equals(current.asset());
            sameGeometry &= old.vertices().equals(current.vertices());
        }
        System.out.printf("Compared page %d. Pictures %d to %d. Items %s. Assets %s. Geometry %s. "
                + "PNG files %s. Stroke records %s. Tombstones %s.%n",
                page, before.size(), after.size(), difference(sameItems), difference(sameAssets), difference(sameGeometry),
                difference(sameFiles), difference(sameInk), difference(sameDeletions));
    }

    private static byte[] markdown(JsonNode path) throws IOException {
        try (var stream = Files.newInputStream(Path.of(path.textValue()))) {
            byte[] bytes = stream.readNBytes(RemarkableTextEdit.MAX_SOURCE_BYTES + 1);
            require(bytes.length <= RemarkableTextEdit.MAX_SOURCE_BYTES);
            return bytes;
        }
    }

    /** Panel numbers describe the current crops. Match groups by native identity within this page. */
    private static boolean reportAttachments(int page, List<Panel> before, List<Panel> after, Set<Anchor> removed) {
        boolean retained = true;
        for (int index = 0; index < after.size(); index++) {
            var panel = after.get(index);
            var old = before.stream().filter(p -> p.group() == panel.group() && p.author().equals(panel.author()))
                    .findFirst().orElse(null);
            if (!panel.anchored() && (old == null || !old.anchored())) continue;
            boolean same = old != null && panel.targets().equals(old.targets());
            long lost = panel.targets().stream().distinct().filter(removed::contains).count();
            System.out.printf("Compared panel %d on page %d. Pictures %d. Strokes %d. "
                    + "Text attachment %s. Removed paragraph targets %d.%n",
                    index + 1, page, panel.images(), panel.strokes(), lost > 0 ? "lost" : difference(same), lost);
            retained &= same && lost == 0;
        }
        return retained;
    }

    private static boolean comparePages(RemarkableNotebook before, RemarkableNotebook after, boolean inkOnly,
            Set<Anchor> removed) throws IOException {
        int changedScenes = 0, changedPanels = 0, panels = 0;
        boolean retained = true;
        var ink = new Counts();
        var declarations = new Counts();
        var items = new Counts();
        var placements = new Counts();
        var images = new Counts();
        var glyphs = new Counts();
        var deletions = new Counts();
        var remaining = new HashSet<>(before.memberNames());
        remaining.addAll(after.memberNames());
        for (int index = 0; index < before.pages().size(); index++) {
            var page = before.pages().get(index).id();
            require(page.equals(after.pages().get(index).id()));
            String name = before.document() + "/" + page + ".rm";
            remaining.remove(name);
            var oldScene = new Scene(before.member(name));
            var newScene = new Scene(after.member(name));
            if (inkOnly ? !before.member(name).equals(after.member(name)) : !oldScene.retainedBy(newScene)) changedScenes++;
            boolean sameInk = ink.compare(oldScene.ofType(5), newScene.ofType(5));
            declarations.compare(oldScene.ofType(14), newScene.ofType(14));
            items.compare(oldScene.ofType(15), newScene.ofType(15));
            var oldPictures = before.pages().get(index).placements();
            var newPictures = after.pages().get(index).placements();
            placements.compare(oldPictures, newPictures);
            boolean sameFiles = images.compare(linked(before, index).entrySet(), linked(after, index).entrySet());
            glyphs.compare(oldScene.ofType(3), newScene.ofType(3));
            boolean sameDeletions = deletions.compare(oldScene.ofType(8), newScene.ofType(8));
            reportPictures(index + 1, oldPictures, newPictures, newScene.authors.entrySet().containsAll(oldScene.authors.entrySet()),
                    sameFiles, sameInk, sameDeletions);
            var original = RemarkablePreview.render(before, page);
            var current = RemarkablePreview.render(after, page);
            panels += original.size();
            if (!original.stream().map(Panel::png).toList().equals(current.stream().map(Panel::png).toList()))
                changedPanels++;
            if (!inkOnly) retained &= reportAttachments(index + 1, original, current, removed);
        }
        // Report changed metadata, manifests, new pages and even unreferenced archive members.
        remaining.removeIf(name -> before.memberNames().contains(name) && after.memberNames().contains(name)
                && before.member(name).equals(after.member(name)));
        int extra = after.pages().size() - before.pages().size();
        System.out.printf("Compared %d existing %s and %d %s. Added pages %d. "
                + "Pages with changed previews %d. Pages with other scene changes %d. Other changed members %d.%n",
                before.pages().size(), before.pages().size() == 1 ? "page" : "pages",
                panels, panels == 1 ? "panel" : "panels", extra, changedPanels, changedScenes, remaining.size());
        ink.report("stroke records");
        declarations.report("image declaration records");
        items.report("image item records including deletions");
        placements.report("live image placements");
        images.report("linked PNG files");
        glyphs.report("glyph records");
        deletions.report("scene tombstone records");
        return retained && extra == 0 && changedPanels == 0 && changedScenes == 0 && remaining.isEmpty();
    }

    private static int visibleStrokes(RemarkableNotebook notebook) throws IOException {
        require(!RemarkableText.read(notebook).hasText());
        require(notebook.pages().stream().allMatch(page -> page.placements().isEmpty()));
        return RemarkablePanels.render(notebook).links().stream().mapToInt(RemarkablePanels.Link::strokes).sum();
    }

    /** With no text projection, every changed scene byte needs review, even if the visible ink is identical. */
    private static boolean ink(JsonNode paths, RemarkableNotebook before) throws IOException {
        int strokes = visibleStrokes(before);
        require(strokes > 0);
        boolean stable = true;
        for (int index = 1; index < paths.size(); index++) {
            stage = "ink and notebook identity at step " + index;
            var after = RemarkableNotebook.read(Path.of(paths.get(index).textValue()));
            require(before.document().equals(after.document()) && after.pages().size() >= before.pages().size());
            int current = visibleStrokes(after);
            System.out.printf("Step %d. Visible strokes before %d. After %d.%n", index, strokes, current);
            stable &= comparePages(before, after, true, Set.of());
            strokes = current;
            before = after;
        }
        return stable;
    }

    private static boolean check(JsonNode input) throws IOException {
        var paths = input.path("exports");
        require(paths.isArray() && paths.size() >= 2 && paths.size() <= 16);
        var steps = input.path("steps");
        if (input.hasNonNull("steps"))
            require(steps.isArray() && steps.size() == paths.size() - 1 && !input.hasNonNull("expect"));
        stage = "initial notebook and source";
        var before = RemarkableNotebook.read(Path.of(paths.get(0).textValue()));
        if (input.path("inkOnly").asBoolean()) {
            stage = "initial ink-only notebook";
            require(!input.hasNonNull("source") && !input.hasNonNull("expect") && !steps.isArray());
            return ink(paths, before);
        }
        var note = new RemarkableSource.Identity("export-check", UUID.randomUUID(), before.document());
        var text = RemarkableText.read(before);
        var source = input.hasNonNull("source") ? markdown(input.get("source")) : text.initialSource(note).orElseThrow();
        var baseline = text.bind(note, source);
        boolean stable = true;
        for (int index = 1; index < paths.size(); index++) {
            stage = "notebook identity at step " + index;
            var after = RemarkableNotebook.read(Path.of(paths.get(index).textValue()));
            require(before.document().equals(after.document()) && after.pages().size() >= before.pages().size());
            stage = "text mapping at step " + index;
            var reader = RemarkableText.read(after);
            var mapper = JsonValues.MAPPER;
            var restored = mapper.readValue(mapper.writeValueAsBytes(baseline), RemarkableSource.Baseline.class);
            var update = reader.patch(note, source, restored, text);
            source = update.orElse(source);
            var rebound = reader.bind(note, source);
            require(reader.patch(note, source, rebound).isEmpty());
            if (steps.isArray()) {
                stage = "expected Markdown at step " + index;
                require(Arrays.equals(source, markdown(steps.get(index - 1))));
                System.out.printf("Step %d. Markdown matched byte for byte.%n", index);
            }
            System.out.printf("Step %d. Original anchors %d. Current anchors %d. Text %s. Repeat read unchanged.%n",
                    index, baseline.paragraphs().size(), rebound.paragraphs().size(), update.isPresent() ? "edited" : "unchanged");
            stage = "page order, native records and previews at step " + index;
            stable &= comparePages(before, after, false, rebound.removedSince(baseline));
            before = after;
            text = reader;
            baseline = rebound;
        }
        if (input.hasNonNull("expect")) {
            stage = "expected final Markdown";
            require(Arrays.equals(source, markdown(input.get("expect"))));
            System.out.println("Final Markdown matched byte for byte.");
        }
        return stable;
    }

    public static void main(String[] args) {
        try {
            var input = JsonValues.MAPPER.readTree(System.in);
            boolean ink = input.path("inkOnly").asBoolean();
            if (!check(input)) {
                System.err.println(ink ? "REVIEW changes in the ink-only notebook. Keep every original."
                        : "REVIEW graphic attachments or changes outside the mapped text. Keep every original.");
                System.exit(2);
            }
            System.out.println(ink ? "PASS unchanged ink-only notebook. This does not verify tablet editability."
                    : "PASS mapped readback. This does not verify tablet layout or authorize publication.");
        } catch (IOException | RuntimeException failure) {
            System.err.println("BLOCKED checking " + stage + ". Keep every original.");
            System.exit(1);
        }
    }
}
