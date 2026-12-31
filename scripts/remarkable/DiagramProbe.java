package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;

/** Two copies in each language. Only the second of each pair receives the synthetic pen. */
final class DiagramProbe {
    private static final String FLOW = "```mermaid\r\nflowchart LR\r\nA[Bus] --> B[Ferry]\r\nA --> C[Train]\r\n```";
    private static final String SEQUENCE = "```plantuml\r\n@startuml\r\nAlice -> Bob: Bus\r\n@enduml\r\n```";
    static final String SOURCE = "\ufeff---\r\nprivate: field\r\n---\r\n# Coast route\r\n\r\n"
            + FLOW + "\r\n\r\nNext stop\r\n\r\n" + FLOW + "\r\n\r\n"
            + SEQUENCE + "\r\n\r\nLast stop\r\n\r\n" + SEQUENCE;

    private static void require(boolean ok, String reason) {
        if (!ok) throw new IllegalStateException(reason);
    }

    static RemarkableNotebook annotate(RemarkableNotebook pristine, RemarkableNotebook book, Path records, String stage)
            throws Exception {
        byte[] strokes = Files.readAllBytes(records.resolve("diagram-" + stage + ".records"));
        var members = new LinkedHashMap<String, byte[]>();
        for (var name : book.memberNames()) members.put(name, RemarkableReview.bytes(book.member(name)));
        for (int page : new int[] {2, 4}) {
            var name = pristine.document() + "/" + pristine.pages().get(page).id() + ".rm";
            byte[] scene = RemarkableReview.bytes(pristine.member(name));
            byte[] revised = Arrays.copyOf(scene, scene.length + strokes.length);
            System.arraycopy(strokes, 0, revised, scene.length, strokes.length);
            members.put(name, revised);
        }
        return RemarkableNotebook.assemble(members);
    }

    static JsonNode view(RemarkableSource.Identity note, RemarkableCopy.Contents copy, byte[] source, boolean ink)
            throws Exception {
        require(Arrays.equals(copy.source(), source) && copy.previews().isEmpty(), "Unexpected source or appendix");
        var rows = RemarkableDiagramView.render(note, source, copy, null).path("figures");
        require(rows.size() == 4, "Missing or duplicated diagram");
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            require(row.path("page").asInt() == i + 2 && row.has("diagram") && !row.has("previous")
                    && row.has("ink") == (ink && i % 2 == 1), "Annotation on wrong occurrence");
        }
        return rows;
    }

    static void write(Path directory, Path records) throws Exception {
        var note = new RemarkableSource.Identity("fixture", UUID.randomUUID(), UUID.randomUUID());
        var source = SOURCE.getBytes(UTF_8);
        var proposal = RemarkableIllustrations.create(note, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "Coast route", 1000, source);
        var book = proposal.notebook();
        require(book.pages().size() == 5 && proposal.figures().size() == 4, "Expected four figure pages");
        var marked = annotate(book, book, records, "added");
        var copy = RemarkableCopy.prepare(note, source, marked, RemarkablePanels.EMPTY, proposal.figures()).open();
        var current = view(note, copy, source, true);
        for (int index : new int[] {1, 3}) {
            var block = index == 1 ? FLOW : SEQUENCE;
            int start = SOURCE.lastIndexOf(block);
            for (String replacement : new String[] {"Van", "!include invalid"}) {
                var body = "Van".equals(replacement) ? block.replace("Bus", replacement)
                        : block.replaceFirst("\\r\\n", "\r\n" + replacement + "\r\n");
                byte[] edited = (SOURCE.substring(0, start) + body + SOURCE.substring(start + block.length())).getBytes(UTF_8);
                var result = RemarkableMerge.compare(note, copy, edited, marked, UUID.randomUUID(), RemarkablePanels.EMPTY);
                require(result.issue() != RemarkableMerge.Issue.NONE && result.localEdit() == null
                        && result.cloudEdit() == null, "Replaced a marked figure");
                var changed = RemarkableDiagramView.render(note, edited, copy, null).path("figures").get(index);
                require(current.get(index).get("ink").equals(changed.get("ink"))
                        && current.get(index).get("diagram").equals(changed.get("previous")),
                        "Lost the annotated base render");
                if ("Van".equals(replacement)) {
                    require(changed.has("diagram") && !changed.get("diagram").equals(changed.get("previous")),
                            "Expected a separate updated render");
                } else require(changed.path("unavailable").asBoolean(), "Rendered an unsafe include");
            }
        }
        Files.write(directory.resolve("diagrams.md"), source, CREATE_NEW);
        Files.write(directory.resolve("diagrams.rmdoc"), RemarkableReview.bytes(book.original()), CREATE_NEW);
        Files.write(directory.resolve("diagrams-marked.rmdoc"), RemarkableReview.bytes(marked.original()), CREATE_NEW);
        // Only the offline comparator uses this second drawing. Never put it in the device kit.
        var dashed = RemarkableDiagram.render(FLOW.replace("A --> C", "A -.-> C")).getFirst();
        Files.write(records.resolve("dashed.png"), dashed.png(), CREATE_NEW);
        System.out.println("PASS edits to annotated diagrams and invalid includes retain the original ink and render");
    }
}
