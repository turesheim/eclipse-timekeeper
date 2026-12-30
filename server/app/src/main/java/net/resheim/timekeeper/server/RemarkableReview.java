package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import net.resheim.timekeeper.server.RemarkableCopy.Contents;
import net.resheim.timekeeper.server.RemarkableImages.Dependency;
import net.resheim.timekeeper.server.RemarkableImages.Picture;
import net.resheim.timekeeper.server.RemarkableSource.Conflict;
import net.resheim.timekeeper.server.RemarkableSource.Identity;
import net.resheim.timekeeper.server.RemarkableSource.Line;

/** One comparison, decoded outside the owner transaction. Never derive Markdown edits from graphics. */
final class RemarkableReview {
    private final Identity note;
    private final Contents base;
    private final Contents retained;
    private final byte[] local;
    private final RemarkableNotebook remote;
    private final byte[] incoming;
    private final String tag;
    private final boolean online;
    private final Function<Dependency, Optional<Picture>> attachment;

    RemarkableReview(Identity note, Contents base, Contents retained, byte[] local, RemarkableNotebook remote,
            String tag, boolean online, Function<Dependency, Optional<Picture>> attachment) {
        this.note = note;
        this.base = base;
        this.retained = retained;
        this.local = local;
        this.remote = remote;
        this.tag = tag;
        this.online = online;
        this.attachment = attachment;
        incoming = applyRemote();
    }

    /** Restore mapped text for comparison independently of whether the layout permits a text-only resolution. */
    private byte[] mappedText(RemarkableText text) throws IOException {
        var original = base.typed(base.source());
        var prior = RemarkableText.read(base.notebook());
        return text.patch(note, original, base.baseline(), prior).orElse(original);
    }

    /** Use the current note as the source of untouched bytes, including its private header. */
    private byte[] applyRemote() {
        // Choosing text cannot safely reattach a changed or missing graphic. Keep both originals available.
        if (!base.previews().isEmpty() || !base.figures().isEmpty() || remote.pages().stream()
                .anyMatch(page -> page.strokeRecords() != 0 || !page.placements().isEmpty())) return null;
        try {
            var anchors = base.baseline().spans().stream().map(RemarkableSource.Span::anchor).toList();
            var map = RemarkableSource.bind(note, local, anchors);
            var text = RemarkableText.read(remote);
            var incoming = mappedText(text);
            var restored = RemarkableSource.project(note, incoming, text.bind(note, incoming));
            var result = RemarkableSource.patch(note, local, map, restored).orElse(local);
            text.bind(note, result);
            if (!RemarkableImages.references(note, base.source()).equals(RemarkableImages.references(note, result))) return null;
            return result;
        } catch (Conflict | IOException unsupported) {
            return null;
        }
    }

    static byte[] bytes(ByteBuffer buffer) {
        byte[] value = new byte[buffer.remaining()];
        buffer.get(value);
        return value;
    }

    byte[] archive(String side, String match) {
        RemarkableState.match(tag, match);
        return bytes(switch (side) {
            case "base" -> base.notebook().original();
            case "retained" -> retained.notebook().original();
            case "cloud" -> remote.original();
            default -> throw ApiFailure.validation();
        });
    }

    /** Limit a response to one page per side and a small set of inert PNG panels. */
    private static ObjectNode page(RemarkableNotebook notebook, int index) {
        var result = object().put("pages", notebook.pages().size()).put("unavailable", false);
        var panels = result.putArray("panels");
        if (index >= notebook.pages().size()) return result;
        var page = notebook.pages().get(index);
        if (page.strokeRecords() == 0 && page.placements().isEmpty()) return result;
        try {
            int left = 1024 * 1024;
            for (var panel : RemarkablePreview.render(notebook, page.id())) {
                if (panels.size() >= 8 || (left -= panel.png().remaining()) < 0) {
                    result.put("unavailable", true);
                    break;
                }
                panels.add(Base64.getEncoder().encodeToString(bytes(panel.png())));
            }
        } catch (IOException unsupported) {
            result.put("unavailable", true);
        }
        return result;
    }

    /** Cropping can hide a move. A failed render cannot establish whether a placement is missing. */
    private String graphicChange(int index) {
        var original = base.notebook().pages().get(index);
        if (index >= remote.pages().size() || !original.id().equals(remote.pages().get(index).id())) return "PAGE";
        var before = original.placements().getFirst();
        var placements = remote.pages().get(index).placements();
        if (placements.isEmpty()) return "MISSING";
        if (placements.size() != 1) return "IMAGE";
        var current = placements.getFirst();
        if (!before.asset().equals(current.asset())
                || !base.notebook().member(before.member()).equals(remote.member(current.member()))) return "IMAGE";
        if (!before.vertices().equals(current.vertices())) return "PLACEMENT";
        return before.equals(current) ? null : "IMAGE";
    }

    private void graphicChanges(ObjectNode result) {
        var changes = array();
        // RemarkableIllustrations.verify binds one image per mapped page immediately after the text page.
        for (int index = 1; index <= base.figures().size(); index++) {
            var kind = graphicChange(index);
            if (kind != null) changes.addObject().put("page", index).put("kind", kind);
        }
        if (!changes.isEmpty()) result.set("graphicChanges", changes);
    }

    /** Show the current authored graphic for this mapped page without applying the notebook's ink to it. */
    private void localLayout(ObjectNode result, int index) {
        if (index >= base.notebook().pages().size() || base.figures().isEmpty()) return;
        var page = base.notebook().pages().get(index).id();
        var figure = base.figures().stream().filter(item -> item.page().equals(page)).findFirst().orElse(null);
        if (figure == null) return;
        var layout = result.putObject("localLayout").put("pages", base.notebook().pages().size()).put("unavailable", true);
        var panels = layout.putArray("panels");
        try {
            byte[] source = base.typed(local);
            byte[] graphic;
            if (figure.sourceAsset() != null) {
                var previous = RemarkableImages.dependencies(note, base.typed(base.source()), List.of(figure)).getFirst();
                if (!RemarkableImages.references(note, source).contains(previous.link())) return;
                var picture = attachment.apply(previous);
                if (picture.isEmpty()) return;
                graphic = picture.get().png();
            } else {
                var rendered = RemarkableDiagram.render(RemarkableSource.literalBody(note, source));
                graphic = figure.match(rendered).png();
            }
            var preview = RemarkablePreview.thumbnail(graphic);
            if (preview.remaining() > 1024 * 1024) return;
            panels.add(Base64.getEncoder().encodeToString(bytes(preview)));
            layout.put("unavailable", false);
        } catch (IOException | Conflict | IllegalArgumentException | IndexOutOfBoundsException unsupported) {
            // Keep the two original previews and native downloads available. Never guess a new mapping.
        }
    }

    private String body(byte[] source) {
        try {
            return RemarkableSource.literalBody(note, source);
        } catch (Conflict unsupported) {
            return null;
        }
    }

    private String cloudBody() {
        if (incoming != null) return body(incoming);
        try {
            var text = RemarkableText.read(remote);
            if (base.baseline() != null) {
                try {
                    var mapped = mappedText(text);
                    text.bind(note, mapped);
                    return body(mapped);
                } catch (Conflict | IOException changed) {
                    // Where the map is ambiguous, show the actual visible text without inferring any delimiters.
                }
            }
            return text.initialSource(note).map(this::body).orElse(null);
        } catch (IOException | Conflict unsupported) {
            return null;
        }
    }

    /** Run the same layout and source checks that a later worker must pass before publication. */
    private boolean supported(byte[] candidate) {
        if (incoming == null) return false;
        try {
            if (!RemarkableImages.references(note, incoming).equals(RemarkableImages.references(note, candidate))) return false;
            var baseline = RemarkableText.read(remote).bind(note, incoming);
            var decision = RemarkableMerge.compare(note, incoming, remote, baseline, candidate, remote, UUID.randomUUID());
            return decision.issue() == RemarkableMerge.Issue.NONE && decision.localEdit() == null;
        } catch (IOException | Conflict unsupported) {
            return false;
        }
    }

    ApiReplies page(String name, String reason, boolean changed, int index, String match) {
        if (match != null || index > 0) RemarkableState.match(tag, match);
        if (index < 0 || index >= Math.max(remote.pages().size(), base.notebook().pages().size()))
            throw ApiFailure.validation();
        var result = object().put("name", name).put("reason", reason).put("online", online)
                .put("updated", changed || !Arrays.equals(local, retained.source()))
                .put("common", body(base.source())).put("local", body(local)).put("cloud", cloudBody())
                .put("canUseCloud", online && incoming != null).put("canUseLocal", online && supported(local))
                .put("page", index);
        result.set("originalLayout", page(base.notebook(), index));
        graphicChanges(result);
        localLayout(result, index);
        result.set("cloudLayout", page(remote, index));
        return new ApiReplies(200, result, tag, null);
    }

    private byte[] merge(String draft) {
        if (draft == null || draft.indexOf('\r') >= 0 || draft.length() > RemarkableTextEdit.MAX_SOURCE_BYTES)
            throw ApiFailure.validation();
        var anchors = base.baseline().spans().stream().map(RemarkableSource.Span::anchor).toList();
        if (draft.chars().filter(ch -> ch == '\n').count() + 1 != anchors.size()) throw ApiFailure.validation();
        List<String> lines = List.of(draft.split("\n", -1));
        var replacement = new ArrayList<Line>();
        for (int i = 0; i < lines.size(); i++) replacement.add(new Line(anchors.get(i), lines.get(i)));
        var map = RemarkableSource.bind(note, local, anchors);
        return RemarkableSource.patch(note, local, map, replacement).orElse(local);
    }

    record Decision(String choice, RemarkableCopy next, byte[] target, boolean accepted, byte[] separate) {
        @Override public String toString() { return "Decision[]"; }
    }

    Decision choose(JsonNode input, String match) {
        RemarkableState.match(tag, match);
        if (!online) throw new ApiFailure(409, "REMARKABLE_UNAVAILABLE");
        String choice = input.path("choice").asText();
        if ("MERGE".equals(choice) != input.has("text")) throw ApiFailure.validation();
        if ("BOTH".equals(choice)) return new Decision(choice, null, null, false, bytes(remote.original()));
        if (incoming == null) throw ApiFailure.validation();
        try {
            byte[] target = switch (choice) {
                case "LOCAL" -> local;
                case "CLOUD" -> incoming;
                case "MERGE" -> merge(input.path("text").textValue());
                default -> throw ApiFailure.validation();
            };
            boolean accepted = Arrays.equals(incoming, target);
            if (!accepted && !supported(target)) throw new ApiFailure(422, "REMARKABLE_UNSAFE");
            var next = RemarkableCopy.prepare(note, incoming, remote);
            return new Decision(choice, next, Arrays.equals(target, local) ? null : target, accepted, null);
        } catch (IOException | Conflict unsupported) {
            throw ApiFailure.validation();
        }
    }
}
