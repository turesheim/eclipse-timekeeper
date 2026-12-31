package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.VaultCollection.id;
import static net.resheim.timekeeper.server.VaultCollection.path;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.commonmark.node.Image;
import org.commonmark.node.ListBlock;
import org.commonmark.node.ListItem;
import org.commonmark.node.Node;
import org.commonmark.node.Paragraph;
import org.commonmark.node.Text;
import org.commonmark.parser.IncludeSourceSpans;
import org.commonmark.parser.Parser;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Follow only locally established PNG dependencies. Incoming Markdown can never request a local attachment. */
final class RemarkableImages {
    static final int MAX_INPUT_BYTES = 16_000_000;
    private static final Parser MARKDOWN = Parser.builder()
            .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build();
    static final Pattern WIKI = Pattern.compile(
            "(?<!\\\\)!\\[\\[([^\\[\\]|#?\\\\:]{1,1024}\\.png)(?:\\|(\\d{1,4})(?:x(\\d{1,4}))?)?\\]\\]",
            Pattern.CASE_INSENSITIVE);
    static final Pattern IMAGE = Pattern.compile("!\\[[^\\[\\]]*\\]\\(([^\\s()#?\\\\:]{1,1024}\\.png)\\)", Pattern.CASE_INSENSITIVE);

    private RemarkableImages() {}

    // Unsized links retain their original private JSON shape for validating previously mapped PNGs.
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Link(int line, boolean wiki, String reference, Integer width, Integer height) {
        Link(int line, boolean wiki, String reference) { this(line, wiki, reference, null, null); }
        boolean sameTarget(Link other) {
            return wiki == other.wiki && reference.equals(other.reference)
                    && java.util.Objects.equals(width, other.width) && java.util.Objects.equals(height, other.height);
        }
        @Override public String toString() { return "Link[" + line + "]"; }
    }
    record Dependency(UUID entry, String hash, Link link) {
        @Override public String toString() { return "Dependency[]"; }
    }
    record Picture(Dependency dependency, byte[] png) {
        @Override public String toString() { return "Picture[]"; }

        RemarkableDiagram.Raster raster() throws IOException {
            var link = dependency.link();
            RemarkableNotebook.require(JournalMarkdown.hash(png).equals(dependency.hash()));
            RemarkableScene.checkPng(link.reference(), png);
            var header = ByteBuffer.wrap(png);
            return new RemarkableDiagram.Raster(RemarkableDiagram.Kind.ATTACHMENT, link.line(), link.line(),
                    png, header.getInt(16), header.getInt(20));
        }
    }

    static List<Link> references(RemarkableSource.Identity note, byte[] source) throws IOException {
        var body = RemarkableSource.literalBody(note, source);
        if (!body.contains("![") || body.length() > 256_000 || body.chars().filter(c -> c == '\n').count() > 8192)
            return List.of();
        var links = new ArrayList<Link>();
        var containers = new ArrayDeque<Node>();
        containers.add(MARKDOWN.parse(body));
        while (!containers.isEmpty()) {
            for (var block = containers.removeFirst().getFirstChild(); block != null; block = block.getNext()) {
                if (block instanceof ListBlock || block instanceof ListItem) containers.addLast(block);
                if (block instanceof Paragraph) collect(body, block, links);
            }
        }
        links.sort(Comparator.comparingInt(Link::line));
        for (int i = 1; i < links.size(); i++)
            if (links.get(i - 1).line == links.get(i).line) throw new IOException("Ambiguous image anchor");
        return List.copyOf(links);
    }

    /** A code span, link, HTML attribute or quote must never authorize reading a local attachment. */
    private static void collect(String body, Node paragraph, List<Link> links) throws IOException {
        for (var child = paragraph.getFirstChild(); child != null; child = child.getNext()) {
            boolean wiki = child instanceof Text;
            if (!wiki && (!(child instanceof Image) || child.getSourceSpans().size() != 1)) continue;
            for (var span : child.getSourceSpans()) {
                int start = span.getInputIndex();
                String raw = body.substring(start, start + span.getLength());
                var match = (wiki ? WIKI : IMAGE).matcher(raw);
                while (match.find()) {
                    if (!wiki && (match.start() != 0 || match.end() != raw.length())) continue;
                    String ref = match.group(1);
                    if (ref.startsWith("/") || ref.chars().anyMatch(Character::isISOControl)) continue;
                    if (ref.matches("(?i)(?:.*/)?remarkable-[0-9a-f]{64}\\.png"))
                        throw new IOException("Derived preview requires its original mapping");
                    if (links.size() == 8) throw new IOException("Too many attachment references");
                    links.add(new Link(span.getLineIndex(), wiki, ref,
                            wiki ? dimension(match.group(2)) : null, wiki ? dimension(match.group(3)) : null));
                }
            }
        }
    }

    private static Integer dimension(String value) {
        return value == null ? null : Math.max(1, Math.min(2000, Integer.parseInt(value)));
    }

    private static VaultPath relative(VaultPath parent, String reference) {
        if (reference.startsWith("/")) throw ApiFailure.validation();
        for (String segment : reference.split("/", -1)) {
            if (segment.equals(".")) continue;
            if (segment.equals("..")) {
                if (parent.isRoot()) throw ApiFailure.validation();
                parent = parent.parent();
            } else {
                var leaf = VaultPath.encoded(segment);
                if (leaf.segments().size() != 1) throw ApiFailure.validation();
                parent = parent.resolve(leaf.name());
            }
        }
        return parent;
    }

    private static ObjectNode unique(ObjectNode a, ObjectNode b) {
        if (a != null && b != null && !id(a).equals(id(b))) throw ApiFailure.conflict();
        return a == null ? b : a;
    }

    private static ObjectNode wikiFile(VaultIndex index, VaultPath target) {
        var file = index.at(target, false);
        if (file != null && VaultCollection.folder(file)) file = null;
        // A Markdown file with the same stem is also a candidate in the Desktop editor.
        if (target.name().length() <= VaultPath.MAX_SEGMENT_BYTES - 3) {
            var markdown = index.at(new VaultPath(target.value() + ".md"), false);
            if (markdown != null && !VaultCollection.folder(markdown)) file = unique(file, markdown);
        }
        return file;
    }

    private static ObjectNode resolve(ServerStore store, VaultIndex index, ObjectNode note, Link link) {
        var parent = path(note).parent();
        var ref = link.reference();
        if (!link.wiki()) {
            var local = index.at(relative(parent, ref), false);
            if (!Set.of("DAY", "WEEK", "EVENT").contains(note.path("kind").asText()) || !ref.startsWith("assets/"))
                return local;
            var assets = new VaultPath(new VaultSettings(store).get().path("assetsFolder").textValue());
            return unique(local, index.at(relative(assets, ref.substring(7)), false));
        }
        var leaf = new VaultPath(ref);
        var root = wikiFile(index, leaf);
        var beside = parent.isRoot() ? null : wikiFile(index, new VaultPath(parent.value() + "/" + ref));
        var match = unique(root, beside);
        if (match != null || leaf.segments().size() > 1) return match;
        // Like Notes, use a bare filename only when unambiguous. Never read unrelated file bodies.
        for (var entry : index.search(ref, false)) {
            if (VaultCollection.folder(entry)) continue;
            String name = VaultPath.searchKey(path(entry).name());
            if (name.equals(leaf.key()) || name.equals(leaf.key() + ".md")) match = unique(match, entry);
        }
        return match;
    }

    private static boolean sameTargets(List<Link> before, List<Link> after) {
        if (before.size() != after.size()) return false;
        for (int i = 0; i < before.size(); i++)
            if (!before.get(i).sameTarget(after.get(i))) return false;
        return true;
    }

    /** A shift also needs a private mapping for every link. Refresh checks each link at its original anchor. */
    static boolean preservesReferences(RemarkableSource.Identity note, RemarkableCopy.Contents base, byte[] source)
            throws IOException {
        var before = references(note, base.typed(base.source()));
        var after = references(note, source);
        return before.equals(after) || before.size() == base.figures().stream().filter(f -> f.sourceAsset() != null).count()
                && sameTargets(before, after);
    }

    static Optional<List<Picture>> capture(ServerStore store, VaultLimits limits, RemarkableSelection scope,
            ObjectNode note, List<Link> links, List<Dependency> previous) {
        if (!previous.isEmpty() && !sameTargets(previous.stream().map(Dependency::link).toList(), links))
            return Optional.empty();
        var vault = new VaultCollection(store, limits);
        var index = new VaultIndex(store);
        var images = new ArrayList<Picture>();
        long left = MAX_INPUT_BYTES;
        for (var link : links) {
            ObjectNode file;
            try {
                file = resolve(store, index, note, link);
            } catch (ApiFailure invalid) {
                if (invalid.status == 409 || invalid.status == 422) return Optional.empty();
                throw invalid;
            }
            // A new file can occupy a former asset's path. Check identity before reading its body.
            if (!scope.assetAllowed(file) || !previous.isEmpty() && !previous.get(images.size()).entry().equals(id(file)))
                return Optional.empty();
            long size = file.path("byteLength").asLong(-1);
            if (size == 0) return Optional.empty();
            if (size < 0 || size > JournalAssets.MAX_BYTES || (left -= size) < 0)
                throw new ApiFailure(413, "VAULT_FILE_TOO_LARGE");
            byte[] png = vault.read(file);
            var hash = JournalMarkdown.hash(png);
            if (png.length != size || !hash.equals(file.path("sha256").textValue())) throw ApiFailure.conflict();
            images.add(new Picture(new Dependency(id(file), hash, link), png));
        }
        return Optional.of(List.copyOf(images));
    }

    static Optional<List<Picture>> recapture(ServerStore store, VaultLimits limits, RemarkableSelection scope,
            ObjectNode note, List<Link> links, List<Dependency> previous) {
        if (previous.isEmpty()) return Optional.empty();
        try {
            return capture(store, limits, scope, note, links, previous);
        } catch (ApiFailure failure) {
            // Missing, ambiguous or oversized dependencies keep the old native version for review.
            if (failure.status == 404 || failure.status == 409 || failure.status == 413 || failure.status == 422)
                return Optional.empty();
            throw failure;
        }
    }

    static List<Dependency> dependencies(RemarkableSource.Identity note, byte[] body,
            List<RemarkableIllustrations.Figure> figures) throws IOException {
        if (figures.stream().noneMatch(figure -> figure.sourceAsset() != null)) return List.of();
        var links = references(note, body);
        var result = new ArrayList<Dependency>();
        for (var figure : figures) {
            if (figure.sourceAsset() == null) continue;
            var link = links.stream().filter(ref -> ref.line() == figure.first()).findFirst()
                    .orElseThrow(() -> new IOException("Missing image source"));
            result.add(new Dependency(figure.sourceAsset(), figure.imageHash(), link));
        }
        return List.copyOf(result);
    }

    static List<Dependency> tracked(JsonNode work) {
        return work.has("images") ? List.of(JsonValues.MAPPER.convertValue(work.get("images"), Dependency[].class))
                : List.of();
    }

    /** Older work rows can still have the line numbers from before an accepted tablet insertion.
     * The bound native figures establish the positions. Each file, digest and link must still agree in order. */
    static boolean sameFiles(List<Dependency> tracked, List<Dependency> mapped) {
        if (tracked.size() != mapped.size()) return false;
        for (int i = 0; i < mapped.size(); i++) {
            var a = tracked.get(i);
            var b = mapped.get(i);
            if (!b.entry().equals(a.entry()) || !b.hash().equals(a.hash()) || !b.link().sameTarget(a.link())) return false;
        }
        return true;
    }

    /** A review concerns the note and its established attachments, even when two edits both differ from the base. */
    static String reviewTag(ServerStore store, RemarkableSelection scope, ObjectNode note, ObjectNode work) {
        var tag = JsonValues.etag(note);
        var images = tracked(work);
        if (images.isEmpty()) return tag;
        var index = new VaultIndex(store);
        var version = JsonValues.object().put("note", tag);
        var attachments = version.putArray("images");
        for (var image : images) {
            String revision = null;
            try {
                var file = resolve(store, index, note, image.link());
                // Do not follow a replacement or inspect its bytes. An unavailable link is a distinct state.
                if (scope.assetAllowed(file) && image.entry().equals(id(file))) revision = JsonValues.etag(file);
            } catch (ApiFailure unavailable) {
                if (unavailable.status >= 500) throw unavailable;
            }
            attachments.add(revision);
        }
        return JsonValues.etag(version);
    }

    static boolean current(ServerStore store, RemarkableSelection scope, UUID local, List<Dependency> dependencies) {
        if (dependencies.isEmpty()) return true;
        var index = new VaultIndex(store);
        try {
            var note = index.get(local);
            for (var dependency : dependencies) {
                var file = resolve(store, index, note, dependency.link());
                if (!scope.assetAllowed(file) || !id(file).equals(dependency.entry())
                        || !dependency.hash().equals(file.path("sha256").textValue())) return false;
            }
            return true;
        } catch (ApiFailure changed) {
            if (changed.status >= 500) throw changed;
            return false;
        }
    }
}
