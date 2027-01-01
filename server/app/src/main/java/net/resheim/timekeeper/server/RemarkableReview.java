package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;

import java.io.IOException;
import java.nio.ByteBuffer;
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

/** One comparison, decoded outside the owner transaction. Never derive Markdown edits from graphics. */
final class RemarkableReview {
    private final Identity note;
    private final Contents base;
    private final Contents retained;
    private final byte[] local;
    private final RemarkableNotebook remote;
    record Incoming(Contents copy, RemarkablePanels panels) {}
    private final Incoming incoming;
    private final boolean createdHere;
    private final String tag;
    private final boolean online;
    private final Function<Dependency, Optional<Picture>> attachment;

    RemarkableReview(Identity note, Contents base, Contents retained, byte[] local, RemarkableNotebook remote,
            String tag, boolean online, Function<Dependency, Optional<Picture>> attachment) {
        this(note, base, retained, local, remote, tag, online, attachment, false, true);
    }

    RemarkableReview(Identity note, Contents base, Contents retained, byte[] local, RemarkableNotebook remote,
            String tag, boolean online, Function<Dependency, Optional<Picture>> attachment, boolean createdHere,
            boolean textReview) {
        this.note = note;
        this.base = base;
        this.retained = retained;
        this.local = local;
        this.remote = remote;
        this.tag = tag;
        this.online = online;
        this.attachment = attachment;
        this.createdHere = createdHere;
        incoming = textReview ? rebase(note, base, local, remote, true) : null;
    }

    /** Restore mapped text for comparison independently of whether the layout permits a text-only resolution. */
    private static byte[] mappedText(Identity note, Contents base, RemarkableText text) throws IOException {
        var original = base.typed(base.source());
        var prior = RemarkableText.read(base.notebook());
        return text.reviewedSource(note, original, base.baseline(), prior);
    }

    /** Use the current note as the source of untouched bytes, including its private header. */
    static Incoming rebase(Identity note, Contents base, byte[] local, RemarkableNotebook remote) {
        return rebase(note, base, local, remote, false);
    }

    private static Incoming rebase(Identity note, Contents base, byte[] local, RemarkableNotebook remote,
            boolean acceptPreviews) {
        if (base.inkOnly() || !RemarkableMerge.preservesPages(base.notebook(), remote)) return null;
        try {
            var panels = RemarkablePanels.render(remote, base.figures());
            if (!panels.links().equals(base.previews()) && (!acceptPreviews || !base.figures().isEmpty())) return null;
            var text = RemarkableText.read(remote);
            var body = RemarkableSource.literalBody(note, mappedText(note, base, text));
            var result = RemarkableSource.reviewedBody(note, base.typed(local), body);
            if (!RemarkableImages.preservesReferences(note, base, result)) return null;
            var baseline = text.bind(note, result);
            // Restoring a trashed notebook must not silently replace the last known attachment.
            if (!acceptPreviews && !panels.detachedPages(base.baseline(), baseline).isEmpty()) return null;
            var figures = base.figures();
            if (!figures.isEmpty()) {
                var refresh = RemarkableIllustrations.refresh(note, base, remote, result, List.of());
                if (refresh.changed()) return null;
                figures = refresh.proposal().figures();
            }
            return new Incoming(new Contents(panels.append(result), remote, baseline, panels.links(), figures), panels);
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
            } else if (figure.kind().diagram()) {
                var remarkableBody = RemarkableSource.literalBody(note, source);
                var old = RemarkableDiagram.Occurrences.of(body(base.source()));
                var current = old.corresponding(figure, RemarkableDiagram.Occurrences.of(remarkableBody));
                if (current == null) return;
                var rendered = RemarkableDrawing.render(current, System.nanoTime() + java.time.Duration.ofSeconds(8).toNanos());
                if (rendered == null) return;
                graphic = rendered.png();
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
            return RemarkableSource.literalBody(note, base.typed(source));
        } catch (Conflict | IOException unsupported) {
            return null;
        }
    }

    private String cloudBody() {
        try {
            if (incoming != null)
                return RemarkableSource.literalBody(note, incoming.copy.typed(incoming.copy.source()));
            var text = RemarkableText.read(remote);
            if (base.baseline() != null) {
                try {
                    var mapped = mappedText(note, base, text);
                    text.bind(note, mapped);
                    return RemarkableSource.literalBody(note, mapped);
                } catch (Conflict | IOException changed) {
                    // Where the map is ambiguous, show the actual visible text without inferring any delimiters.
                }
            }
            return text.importedSource(note).map(source -> RemarkableSource.literalBody(note, source)).orElse(null);
        } catch (IOException | Conflict unsupported) {
            return null;
        }
    }

    /** Run the same layout and source checks that a later worker must pass before publication. */
    private boolean supported(byte[] candidate) {
        if (incoming == null) return false;
        var decision = RemarkableMerge.reviewed(note, incoming.copy, candidate, remote, UUID.randomUUID(),
                incoming.panels, createdHere);
        return decision.issue() == RemarkableMerge.Issue.NONE && decision.localEdit() == null;
    }

    private boolean supportedLocal() {
        if (incoming == null) return false;
        try {
            return supported(incoming.panels.append(base.typed(local)));
        } catch (IOException changed) {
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
                .put("canUseCloud", online && incoming != null).put("canUseLocal", online && supportedLocal())
                .put("page", index);
        result.set("originalLayout", page(base.notebook(), index));
        if (incoming != null) {
            var detached = incoming.panels.detachedPages(base.baseline(), incoming.copy.baseline());
            for (int i = 0; !detached.isEmpty() && i < remote.pages().size(); i++) {
                if (detached.contains(remote.pages().get(i).id())) {
                    result.put("detachedPage", i);
                    break;
                }
            }
        }
        graphicChanges(result);
        localLayout(result, index);
        result.set("cloudLayout", page(remote, index));
        return new ApiReplies(200, result, tag, null);
    }

    record Decision(String choice, RemarkableCopy next, byte[] target, boolean accepted, byte[] separate, boolean stopped,
            RemarkablePanels previews) {
        @Override public String toString() { return "Decision[]"; }
    }

    Decision choose(JsonNode input, String match) {
        RemarkableState.match(tag, match);
        if (!online) throw new ApiFailure(409, "REMARKABLE_UNAVAILABLE");
        String choice = input.path("choice").asText();
        if ("MERGE".equals(choice) != input.has("text")) throw ApiFailure.validation();
        boolean localOnly = input.path("localOnly").asBoolean();
        if ("BOTH".equals(choice)) {
            if (localOnly) throw ApiFailure.validation();
            return new Decision(choice, null, null, false, bytes(remote.original()), true, null);
        }
        if (localOnly) return stopWithText(choice, input.path("text").textValue());
        if (incoming == null) throw ApiFailure.validation();
        try {
            var source = incoming.copy.source();
            byte[] target = switch (choice) {
                case "LOCAL" -> incoming.panels.append(base.typed(local));
                case "CLOUD" -> source;
                case "MERGE" -> incoming.panels.append(RemarkableSource.reviewedBody(note, base.typed(local),
                        input.path("text").textValue()));
                default -> throw ApiFailure.validation();
            };
            boolean accepted = Arrays.equals(source, target);
            if (!accepted && !supported(target)) throw new ApiFailure(422, "REMARKABLE_UNSAFE");
            var next = RemarkableCopy.prepare(note, source, remote, incoming.panels, incoming.copy.figures());
            return new Decision(choice, next, Arrays.equals(target, local) ? null : target, accepted, null, false, incoming.panels);
        } catch (IOException | Conflict unsupported) {
            throw ApiFailure.validation();
        }
    }

    /** Save the chosen text and keep the complete, current notebook in recovery storage. */
    private Decision stopWithText(String choice, String draft) {
        try {
            byte[] typed = base.typed(local);
            byte[] target = switch (choice) {
                case "LOCAL" -> local;
                case "CLOUD", "MERGE" -> {
                    String body = "CLOUD".equals(choice) ? cloudBody() : draft;
                    if (body == null) throw ApiFailure.validation();
                    byte[] changed = RemarkableSource.reviewedBody(note, typed, body);
                    byte[] withPreviews = Arrays.copyOf(changed, changed.length + local.length - typed.length);
                    System.arraycopy(local, typed.length, withPreviews, changed.length, local.length - typed.length);
                    yield withPreviews;
                }
                default -> throw ApiFailure.validation();
            };
            var backup = RemarkableCopy.variant(note, local, remote);
            return new Decision(choice, backup, Arrays.equals(local, target) ? null : target, false, null, true, null);
        } catch (IOException | Conflict unsupported) {
            throw ApiFailure.validation();
        }
    }

}
