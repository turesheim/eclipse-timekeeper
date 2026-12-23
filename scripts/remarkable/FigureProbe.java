package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** Fixed synthetic input. Pass only an empty output directory, never a personal notebook. */
public final class FigureProbe {
    public static void main(String[] args) throws Exception {
        var directory = Path.of(args[0]);
        var note = new RemarkableSource.Identity("fixture", UUID.randomUUID(), UUID.randomUUID());
        var source = ("\ufeff---\r\nprivate: Test\r\n---\r\n# Field notes\r\n\r\n"
                + "| Day | Distance | Temperature |\r\n| --- | ---: | ---: |\r\n"
                + "| Monday | 8 km | 12 °C |\r\n| Tuesday | 5 km | 9 °C |\r\n\r\n"
                + "```mermaid\r\nflowchart LR\r\nA[Measure] --> B[Check] --> C[Publish]\r\n```").getBytes(UTF_8);
        var proposal = RemarkableIllustrations.create(note, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "Field notes", 1000, source);
        if (proposal.figures().size() != 2) throw new IllegalStateException("Missing fixture images");
        var book = proposal.notebook();
        Files.write(directory.resolve("source.md"), source, CREATE_NEW);
        Files.write(directory.resolve("figures.rmdoc"), RemarkableReview.bytes(book.original()), CREATE_NEW);
        Files.write(directory.resolve("mapping.json"), JsonValues.MAPPER.writeValueAsBytes(proposal.figures()), CREATE_NEW);
        for (var item : proposal.figures()) {
            var panel = RemarkablePreview.render(book, item.page()).getFirst();
            Files.write(directory.resolve(item.kind().name().toLowerCase(java.util.Locale.ROOT) + ".png"),
                    RemarkableReview.bytes(panel.png()), CREATE_NEW);
        }

        String title = "Field notes";
        record Edit(String stem, String title) {}
        for (var edit : java.util.List.of(new Edit("first-edit", "Field plans"), new Edit("second-edit", "Field tests"))) {
            byte[] revised = new String(source, UTF_8).replace(title, edit.title()).getBytes(UTF_8);
            var map = RemarkableText.read(book).bind(note, source);
            book = RemarkableTextEdit.propose(book, note, source, map, revised, UUID.randomUUID()).orElseThrow();
            Files.write(directory.resolve(edit.stem() + ".md"), revised, CREATE_NEW);
            Files.write(directory.resolve(edit.stem() + ".rmdoc"), RemarkableReview.bytes(book.original()), CREATE_NEW);
            title = edit.title();
            source = revised;
        }
        var copy = RemarkableCopy.prepare(note, source, book, RemarkablePanels.EMPTY, proposal.figures()).open();
        byte[] inserted = new String(source, UTF_8).replace(title, title + "\r\nBring the map").getBytes(UTF_8);
        var result = RemarkableMerge.compare(note, copy, inserted, book, UUID.randomUUID(), RemarkablePanels.EMPTY);
        if (result.issue() != RemarkableMerge.Issue.NONE || result.cloudEdit() == null || result.graphics().changed())
            throw new IllegalStateException("Paragraph insertion changed a graphic");
        Files.write(directory.resolve("inserted.md"), inserted, CREATE_NEW);
        Files.write(directory.resolve("inserted.rmdoc"), RemarkableReview.bytes(result.cloudEdit().original()), CREATE_NEW);
        Files.write(directory.resolve("inserted-mapping.json"),
                JsonValues.MAPPER.writeValueAsBytes(result.graphics().proposal().figures()), CREATE_NEW);
        var next = RemarkableCopy.prepare(note, inserted, result.cloudEdit(), RemarkablePanels.EMPTY,
                result.graphics().proposal().figures()).open();
        var removed = RemarkableMerge.compare(note, next, source, result.cloudEdit(), UUID.randomUUID(), RemarkablePanels.EMPTY);
        if (removed.issue() != RemarkableMerge.Issue.NONE || removed.cloudEdit() == null
                || !removed.graphics().proposal().figures().equals(proposal.figures()))
            throw new IllegalStateException("Paragraph removal lost the original mapping");
        Files.write(directory.resolve("removed.rmdoc"), RemarkableReview.bytes(removed.cloudEdit().original()), CREATE_NEW);
    }
}
