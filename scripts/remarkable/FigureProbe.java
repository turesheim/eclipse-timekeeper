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

        checklist(directory);
        trail(directory);
        DiagramProbe.write(directory, Path.of(args[1]));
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

    /** Keep this long note on a single scrollable page, with native formatting near both ends. */
    static String trailSource() {
        var body = new StringBuilder("# START - North trail\n\nFollow the creek to the forest.\n\n");
        for (int i = 1; i <= 13; i++) {
            String day = i < 10 ? "0" + i : Integer.toString(i);
            body.append("## Trail ").append(day).append(" - Lake and forest\n\n")
                    .append("Leave **before sunrise** and follow the path to the lake.\n\n");
            for (int stop = 1; stop <= 19; stop++) {
                body.append(stop == 1 ? "- [ ] " : stop == 2 ? "- [x] " : "- ");
                body.append("Point ").append(day).append('.').append(stop)
                        .append(". The creek bends and the path leads back to the bridge. ")
                        .append("Take a short break before the next stretch and mark the turn on the map.\n");
                if (stop % 4 == 0) body.append('\n');
            }
            body.append("\nThe map shows *one path* in the forest.\n\n")
                    .append("We visited the clearing and counted birds in the trees.\n\n")
                    .append("A short stop on the hillside before turning back.\n\n");
        }
        body.append("# FINISH - North trail\n\nEnd of the trail.");
        return body.toString();
    }

    private static void trail(Path directory) throws Exception {
        var note = new RemarkableSource.Identity("fixture", UUID.randomUUID(), UUID.randomUUID());
        var source = trailSource().getBytes(UTF_8);
        var book = RemarkableIllustrations.create(note, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "North trail", 1000, source).notebook();
        Files.write(directory.resolve("trail.md"), source, CREATE_NEW);
        Files.write(directory.resolve("trail.rmdoc"), RemarkableReview.bytes(book.original()), CREATE_NEW);
    }

    private static void checklist(Path directory) throws Exception {
        var note = new RemarkableSource.Identity("fixture", UUID.randomUUID(), UUID.randomUUID());
        String markdown = "\ufeff---\r\nprivate: Test\r\n---\r\n# Fieldwork 🐦\r\n## Departure\r\n"
                + "* [ ] Pack the **blue** bag\r\n* [x] Ask _Ada_ about ==weather==\r\n"
                + "* Compare [field notes](https\\://example.org/guide)\r\n"
                + "* [ ] Check distances ![[Plan/table.png|200]]\r\n\r\n![Route](flowchart.png)";
        var source = markdown.getBytes(UTF_8);
        var links = RemarkableImages.references(note, source);
        var pictures = new java.util.ArrayList<RemarkableImages.Picture>();
        for (var link : links) {
            var bytes = Files.readAllBytes(directory.resolve(link.wiki() ? "table.png" : "flowchart.png"));
            var resource = new RemarkableImages.Dependency(UUID.randomUUID(), JournalMarkdown.hash(bytes), link);
            pictures.add(new RemarkableImages.Picture(resource, bytes));
        }
        var proposal = RemarkableIllustrations.create(note, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "Fieldwork checklist", 1000, source, pictures);
        var book = proposal.notebook();
        var copy = RemarkableCopy.prepare(note, source, book, RemarkablePanels.EMPTY, proposal.figures()).open();
        var checked = markdown.replace("[ ] Pack", "[x] Pack").getBytes(UTF_8);
        var result = RemarkableMerge.compare(note, copy, checked, book, UUID.randomUUID(), RemarkablePanels.EMPTY);
        if (result.issue() != RemarkableMerge.Issue.NONE || result.cloudEdit() == null || result.graphics().changed())
            throw new IllegalStateException("A checkmark changed a picture");
        Files.write(directory.resolve("checklist.md"), source, CREATE_NEW);
        Files.write(directory.resolve("checklist.rmdoc"), RemarkableReview.bytes(book.original()), CREATE_NEW);
        Files.write(directory.resolve("checked.md"), checked, CREATE_NEW);
        Files.write(directory.resolve("checked.rmdoc"), RemarkableReview.bytes(result.cloudEdit().original()), CREATE_NEW);

        // Extra states for the independent reader only. The tablet kit still has one reference edit.
        book = result.cloudEdit();
        String done = new String(checked, UTF_8);
        record Edit(String stem, String colour) {}
        for (var edit : java.util.List.of(new Edit("prefix", "light blue"), new Edit("suffix", "light blue 🫐"),
                new Edit("undo", "light blue"))) {
            var next = done.replace("**blue**", "**" + edit.colour() + "**").getBytes(UTF_8);
            var baseline = RemarkableText.read(book).bind(note, checked);
            book = RemarkableTextEdit.propose(book, note, checked, baseline, next, UUID.randomUUID(),
                    proposal.figures()).orElseThrow();
            Files.write(directory.resolve("checked-" + edit.stem() + ".rmdoc"),
                    RemarkableReview.bytes(book.original()), CREATE_NEW);
            checked = next;
        }
    }
}
