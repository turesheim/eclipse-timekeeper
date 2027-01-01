package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import net.resheim.timekeeper.server.RemarkableSource.Anchor;
import net.resheim.timekeeper.server.RemarkableSource.Baseline;

/** Portable, content-addressed vault attachments. The association with a native group is private. */
final class RemarkablePanels {
    static final RemarkablePanels EMPTY = new RemarkablePanels(List.of(), Map.of(), Set.of());
    private final List<Link> links;
    private final Map<String, byte[]> images;
    private final Set<Anchor> targets;

    record Link(UUID page, UUID author, long group, boolean anchored, int strokes, int images, String filename) {
        Link {
            if (page == null || author == null || group < 0 || strokes < 0 || images < 0 || filename == null
                    || !filename.matches("remarkable-[a-f0-9]{64}\\.png")) throw new IllegalArgumentException();
        }
    }

    private RemarkablePanels(List<Link> links, Map<String, byte[]> images, Set<Anchor> targets) {
        this.links = List.copyOf(links);
        this.images = Map.copyOf(images);
        this.targets = Set.copyOf(targets);
    }

    List<Link> links() { return links; }

    /** Only a reference to a known, now missing paragraph is evidence. Other text items may also anchor ink. */
    Set<UUID> detachedPages(Baseline earlier, Baseline current) {
        if (targets.isEmpty()) return Set.of();
        var removed = current.removedSince(earlier);
        var pages = new HashSet<UUID>();
        for (var target : targets) if (removed.contains(target)) pages.add(target.page());
        return pages;
    }

    /** Rendering, hashing and image verification stay outside the transaction. Bound the whole notebook as well as each page. */
    static RemarkablePanels render(RemarkableNotebook notebook) throws IOException {
        return render(notebook, List.of());
    }

    static RemarkablePanels render(RemarkableNotebook notebook, List<RemarkableIllustrations.Figure> figures)
            throws IOException {
        var links = new ArrayList<Link>();
        var images = new HashMap<String, byte[]>();
        var targets = new HashSet<Anchor>();
        int pages = 0, remaining = 16_000_000;
        for (var page : notebook.pages()) {
            if (page.strokeRecords() == 0 && page.placements().isEmpty()) continue;
            var binding = figures.stream().filter(figure -> figure.page().equals(page.id())).findFirst();
            boolean generated = binding.isPresent();
            if (generated && page.strokeRecords() == 0) continue;
            if (++pages > 16) throw new IOException("Too many graphic pages");
            // New diagram copies are viewed from the native scene in Notes. Validate the association before
            // accepting ink, but never append another image reference to the author's fenced source.
            if (generated && binding.get().renderer() != null) {
                RemarkablePreview.layers(notebook, binding.get());
                continue;
            }
            for (var panel : RemarkablePreview.render(notebook, page.id())) {
                if (generated && panel.strokes() == 0) continue;
                var input = panel.png();
                if (links.size() >= 32 || input.remaining() > JournalAssets.MAX_BYTES || (remaining -= input.remaining()) < 0)
                    throw new IOException("Too many preview bytes");
                byte[] bytes = new byte[input.remaining()];
                input.get(bytes);
                String filename = "remarkable-" + JournalMarkdown.hash(bytes) + ".png";
                links.add(new Link(panel.page(), panel.author(), panel.group(), panel.anchored(),
                        panel.strokes(), panel.images(), filename));
                targets.addAll(panel.targets());
                images.putIfAbsent(filename, bytes);
            }
        }
        return links.isEmpty() ? EMPTY : new RemarkablePanels(links, images, targets);
    }

    private static byte[] suffix(List<Link> links, boolean inkOnly) {
        var result = new StringBuilder();
        for (var link : links) {
            if (!inkOnly || !result.isEmpty()) result.append("\n\n");
            result.append("![[").append(link.filename()).append("]]");
        }
        return result.toString().getBytes(UTF_8);
    }

    byte[] append(byte[] text) throws IOException {
        if (links.isEmpty()) return text;
        var end = suffix(links, text.length == 0);
        if (text.length > RemarkableTextEdit.MAX_SOURCE_BYTES - end.length)
            throw new IOException("Note with preview references exceeds the source limit");
        var result = Arrays.copyOf(text, text.length + end.length);
        System.arraycopy(end, 0, result, text.length, end.length);
        return result;
    }

    /** Only strip the exact generated tail recorded in this note's accepted map. Never scan user text for similar syntax. */
    static byte[] text(byte[] source, List<Link> links, boolean inkOnly) throws IOException {
        if (links.isEmpty()) return source;
        var end = suffix(links, inkOnly);
        int size = source.length - end.length;
        if (size < 0 || inkOnly != (size == 0) || !Arrays.equals(source, size, source.length, end, 0, end.length))
            throw new IOException("Preview references changed");
        return Arrays.copyOf(source, size);
    }

    /** Called in the accepting transaction. Never replace a user's asset or revive a deleted file. */
    void retain(ServerStore store) {
        var assets = new JournalAssets(store);
        images.forEach((name, bytes) -> {
            var prior = assets.existing(name);
            if (prior == null) {
                assets.save(name, null, bytes);
            } else if (prior.path("deleted").asBoolean() || !name.equals(prior.path("filename").textValue())
                    || !Arrays.equals(JournalAssets.bytes(prior), bytes)) {
                throw ApiFailure.conflict();
            }
        });
    }
}
