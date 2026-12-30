package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.object;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;

import com.fasterxml.jackson.databind.node.ObjectNode;

import net.resheim.timekeeper.server.RemarkableDiagram.Block;
import net.resheim.timekeeper.server.RemarkableDiagram.Kind;
import net.resheim.timekeeper.server.RemarkableDiagram.Occurrences;
import net.resheim.timekeeper.server.RemarkableIllustrations.Figure;
import net.resheim.timekeeper.server.RemarkableSource.Identity;

/** Read-only PNG and text projections. An ink layer always belongs to 'previous' when that field is present. */
final class RemarkableDiagramView {
    private final long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
    private final ObjectNode result = object().put("limited", false);
    private int remaining = 8 * 1024 * 1024;

    private RemarkableDiagramView() {}

    static ObjectNode render(Identity note, byte[] source, RemarkableCopy.Contents base, RemarkableNotebook incoming)
            throws IOException {
        var view = new RemarkableDiagramView();
        var figures = view.result.putArray("figures");
        var body = RemarkableSource.literalBody(note, source);
        String before = null;
        if (base != null && !base.figures().isEmpty()) {
            before = RemarkableSource.literalBody(note, base.typed(base.source()));
            // A changed preview appendix must not move the annotation onto a different block.
            try { body = RemarkableSource.literalBody(note, base.typed(source)); }
            catch (IOException changedAppendix) { view.result.put("limited", true); }
        }
        if (!RemarkableDiagram.withinLimits(body)) {
            view.result.put("limited", true);
            body = "";
        }
        var current = Occurrences.of(body);
        var rows = new LinkedHashMap<Block, ObjectNode>();
        for (var block : current.diagrams()) {
            if (rows.size() == 8) {
                view.result.put("limited", true);
                break;
            }
            var row = item(block.kind()).put("line", block.first() + 1).put("source", current.text(block.first(), block.last()));
            figures.add(row);
            rows.put(block, row);
        }

        if (before != null) {
            var original = Occurrences.of(before);
            for (int i = 0; i < base.figures().size(); i++) {
                var figure = base.figures().get(i);
                if (!figure.kind().diagram()) continue;
                if (original.diagrams().stream().noneMatch(prior -> prior.kind() == figure.kind()
                        && prior.first() == figure.first() && prior.last() == figure.last())) {
                    view.result.put("limited", true);
                    continue;
                }
                var block = original.corresponding(figure, current);
                var row = rows.get(block);
                if (row == null) {
                    // Keep unmatched historical occurrences separate, even for two byte-identical diagrams.
                    row = item(figure.kind());
                    figures.add(row);
                }
                var prior = original.text(figure.first(), figure.last());
                row.put("page", i + 2);
                view.layers(row, figure, prior, base.notebook(), incoming);
            }
        }
        rows.forEach((block, row) -> {
            if (!row.has("diagram")) view.draw(row, block);
        });
        return view.result;
    }

    private static ObjectNode item(Kind kind) {
        return object().put("language", kind == Kind.PLANTUML ? "plantuml" : "mermaid");
    }

    private void layers(ObjectNode row, Figure figure, String prior, RemarkableNotebook accepted, RemarkableNotebook incoming) {
        RemarkablePreview.Layers layers = null;
        if (incoming != null) {
            try { layers = RemarkablePreview.layers(incoming, figure); }
            catch (IOException unsafe) { row.put("retained", true); }
        }
        if (layers == null) {
            try { layers = RemarkablePreview.layers(accepted, figure); }
            catch (IOException unsafe) {
                row.put("unavailable", true).put("previousSource", prior);
                return;
            }
        }
        boolean changed = !prior.equals(row.path("source").textValue()) || row.has("retained");
        if (changed) row.put("previousSource", prior);
        if (put(row, changed ? "previous" : "diagram", layers.image()) && layers.ink() != null)
            put(row, "ink", layers.ink());
    }

    private void draw(ObjectNode row, Block block) {
        try {
            var raster = RemarkableDrawing.render(block, deadline);
            if (raster != null && put(row, "diagram", RemarkablePreview.thumbnail(raster.png()))) return;
        } catch (IOException unsupported) {
            // Syntax, resources or time budget may prevent a new preview. The native pair stays visible.
        }
        row.put("unavailable", true);
    }

    private boolean put(ObjectNode row, String field, ByteBuffer data) {
        int size = data.remaining();
        if (size > 1024 * 1024 || size > remaining) {
            result.put("limited", true);
            row.put("unavailable", true);
            return false;
        }
        remaining -= size;
        row.put(field, Base64.getEncoder().encodeToString(RemarkableReview.bytes(data)));
        return true;
    }
}
