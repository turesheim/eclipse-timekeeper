package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableScene.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import net.resheim.timekeeper.server.RemarkableSource.Identity;

class RemarkableTextOrderTest {
    private final Identity note = new Identity("fixture", UUID.randomUUID(), UUID.randomUUID());
    private final UUID page = UUID.randomUUID(), author = UUID.randomUUID(), folder = UUID.randomUUID();

    private RemarkableNotebook create(String markdown) throws IOException {
        return RemarkableIllustrations.create(note, page, author, folder, "Field notes", 7,
                markdown.getBytes(UTF_8)).notebook();
    }

    // These fixtures use a new, consecutive author number per edit. Replay each author's insertions
    // in clock order. A final topological sort alone can mask a reference to an item that didn't exist yet.
    private String replay(RemarkableNotebook book) throws IOException {
        assertEquals(1, book.pages().size());
        var runs = new ArrayList<Run<String>>();
        visit(book.member(note.notebook() + "/" + page + ".rm"), (tag, body) -> {
            if (tag != 0x07010100) return;
            assertEquals(END, id(body, 0x1f));
            var input = nested(nested(nested(body, 0x2c), 0x1c), 0x1c);
            for (int n = count(input); n > 0; n--)
                runs.add(RemarkableText.readRun(nested(input, 0x0c), 1_048_576));
        });
        runs.sort(Comparator.comparingInt((Run<String> run) -> run.first.author())
                .thenComparingLong(run -> run.first.counter()));
        var history = new ArrayList<Run<String>>();
        for (var run : runs) {
            int at = 0;
            if (!run.left.equals(END)) {
                while (at < history.size() && !history.get(at).last.equals(run.left)) at++;
                assertTrue(at < history.size(), "Missing left origin for " + run.first);
                at++;
            }
            assertEquals(at == history.size() ? END : history.get(at).first, run.right,
                    "Right origin must exist before inserting " + run.first);
            history.add(at, run);
        }
        var text = new StringBuilder();
        history.forEach(run -> text.append(run.value));
        return text.toString();
    }

    @Test void oneScrollingPageReplaysAllSectionsIncludingTasksAfterRestart() throws Exception {
        var source = new StringBuilder("\ufeff---\r\ntitle: Local\r\n---\r\n# Start\r\n\r\n");
        var expected = new StringBuilder("Start\n\n");
        for (int i = 1; i <= 16; i++) {
            source.append("## Day ").append(i).append("\r\n**Morning** at the lake, _evening_ at home.\r\n");
            expected.append("Day ").append(i).append("\nMorning at the lake, evening at home.\n");
            for (int j = 0; j < 24; j++) {
                String item = "Stop " + i + "." + j + " 🐦 " + "Look for birds. ".repeat(5);
                source.append("* [ ] ").append(item).append("\r\n");
                expected.append(item).append('\n');
            }
            source.append("\r\n");
            expected.append('\n');
        }
        String markdown = source + "# End\r\n\r\n**Done**\r\n";
        var bytes = markdown.getBytes(UTF_8);
        var book = create(markdown);
        var visible = expected + "End\n\nDone\n";
        assertEquals(visible, replay(book));
        assertEquals(book.original(), create(markdown).original());
        var saved = RemarkableCopy.prepare(note, bytes, book).open();
        var prior = RemarkableText.read(saved.notebook());
        assertArrayEquals(bytes, saved.source());
        assertTrue(prior.patch(note, bytes, saved.baseline(), prior).isEmpty());
        assertEquals(16 * 24, saved.baseline().spans().stream()
                .filter(s -> prior.style(s.anchor()) == RemarkableMarkup.OPEN).count());
        for (var change : List.of("# Start", "[ ] Stop 7.3 ", "**Done**")) {
            String replacement = switch (change) {
                case "# Start" -> "# Begin";
                case "**Done**" -> "**Finished**";
                default -> "[x] Stop 7.3 ";
            };
            var edited = markdown.replace(change, replacement).getBytes(UTF_8);
            var next = RemarkableTextEdit.propose(saved.notebook(), note, bytes, saved.baseline(), edited,
                    UUID.randomUUID()).orElseThrow();
            var reader = RemarkableText.read(next);
            assertEquals(new String(reader.initialSource(note).orElseThrow(), UTF_8), replay(next));
            assertArrayEquals(edited, reader.patch(note, bytes, saved.baseline(), prior).orElseThrow());
        }
    }

    @Test void insertionsBetweenRetainedCharactersCanBeReplayedWithoutFutureIds() throws Exception {
        String before = "Take the map\nReturn";
        var book = create(before);
        for (var after : List.of("Take the **blue** map\nReturn", "Take the **large** map\nReturn",
                "Take the **large** map\nReturn\n* [ ] Ask _Ada_")) {
            var bytes = before.getBytes(UTF_8);
            var baseline = RemarkableText.read(book).bind(note, bytes);
            book = RemarkableTextEdit.propose(book, note, bytes, baseline, after.getBytes(UTF_8),
                    UUID.randomUUID(), List.of(), true).orElseThrow();
            assertEquals(after.replace("**", "").replace("_", "").replace("* [ ] ", ""), replay(book));
            before = after;
        }
    }

    @Test void styleSwitchesAtThePageEdgesRemainEditableAfterRepeatedInsertions() throws Exception {
        String before = "**Blue**";
        var book = create(before);
        for (var after : List.of("**Bluebird**", "One **Bluebird**", "One **Bluebird** here",
                "One **little Bluebird** here", "One **little Bluebird** over here")) {
            byte[] source = before.getBytes(UTF_8);
            var prior = RemarkableText.read(book);
            var saved = prior.bind(note, source);
            book = RemarkableTextEdit.propose(book, note, source, saved, after.getBytes(UTF_8),
                    UUID.randomUUID()).orElseThrow();
            assertEquals(after.replace("**", ""), replay(book));
            assertArrayEquals(after.getBytes(UTF_8), RemarkableText.read(book).patch(note, source, saved, prior).orElseThrow());
            before = after;
        }
    }
}
