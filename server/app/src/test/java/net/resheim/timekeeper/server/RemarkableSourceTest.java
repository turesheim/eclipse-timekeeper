package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableSource.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class RemarkableSourceTest {
    private final Identity note = new Identity("alice", UUID.randomUUID(), UUID.randomUUID());
    private final UUID page = UUID.randomUUID();
    private final UUID author = UUID.randomUUID();

    private List<Anchor> anchors(int count) {
        return IntStream.range(0, count).mapToObj(i -> new Anchor(page, author, i)).toList();
    }

    @Test void aReviewedBodyNeverCreatesOrExposesPrivateHeaderFields() {
        var plain = "First\nSecond".getBytes(UTF_8);
        for (var draft : List.of("---\nsecret: yes\n---\nBody", "\ufeffNew", "Nul\0", "A\rB", "\ud800"))
            assertThrows(Conflict.class, () -> reviewedBody(note, plain, draft));
        String header = "\ufeff---\r\nkeep: !private value\n...\r\n";
        var prior = (header + "First\r\nSecond\nLast").getBytes(UTF_8);
        assertArrayEquals((header + "One\r\nSecond\nLast\nNew").getBytes(UTF_8),
                reviewedBody(note, prior, "One\nSecond\nLast\nNew"));
    }

    @Test void editsOnlyTheSecondIdenticalLineAfterReload() throws Exception {
        String prefix = "\ufeff---\r\nprivate: !opaque value\n...\r\n# Blåbær 🫐  \r\n\n"
                + "- [ ] Les [[Øya]]\r\n==tekst== and \\*\n";
        String suffix = "\r\n```python\nprint('æøå')\n```\r\n";
        byte[] bytes = (prefix + "- [ ] Les [[Øya]]" + suffix).getBytes(UTF_8);
        var initial = bind(note, bytes, anchors(9));
        var mapper = JsonValues.MAPPER;
        byte[] state = mapper.writeValueAsBytes(initial);
        assertFalse(new String(state, UTF_8).contains("private"));
        var restored = mapper.readValue(state, Baseline.class);
        var lines = new ArrayList<>(project(note, bytes, restored));
        assertEquals("# Blåbær 🫐  ", lines.getFirst().text());
        assertEquals("", lines.getLast().text());
        assertTrue(patch(note, bytes, restored, lines).isEmpty());
        assertEquals(lines.get(2).text(), lines.get(4).text());
        lines.set(4, new Line(lines.get(4).anchor(), "- [x] Lest 🫐"));
        assertArrayEquals((prefix + "- [x] Lest 🫐" + suffix).getBytes(UTF_8),
                patch(note, bytes, restored, lines).orElseThrow());
        assertFalse(lines.toString().contains("Lest"));
    }

    @Test void rejectsStaleOrForeignMappingsAndUnsupportedVersions() {
        byte[] source = "private".getBytes(UTF_8);
        var baseline = bind(note, source, anchors(1));
        for (var foreign : List.of(new Identity("bob", note.entry(), note.notebook()),
                new Identity(note.owner(), UUID.randomUUID(), note.notebook()),
                new Identity(note.owner(), note.entry(), UUID.randomUUID())))
            assertThrows(Conflict.class, () -> project(foreign, source, baseline));
        assertThrows(Conflict.class, () -> project(note, "changed".getBytes(UTF_8), baseline));
        assertThrows(Conflict.class, () -> project(note, source,
                new Baseline(2, note, baseline.digest(), baseline.spans())));
        var bad = new Span(anchors(1).getFirst(), 0, 3);
        assertThrows(Conflict.class, () -> project(note, source,
                new Baseline(1, note, baseline.digest(), List.of(bad))));
    }

    @Test void refusesReordersSplitsJoinsDuplicateIdsAndMalformedText() {
        byte[] source = "same\nsame".getBytes(UTF_8);
        var keys = anchors(2);
        var baseline = bind(note, source, keys);
        var lines = project(note, source, baseline);
        assertThrows(Conflict.class, () -> bind(note, source, List.of(keys.getFirst(), keys.getFirst())));
        assertThrows(Conflict.class, () -> patch(note, source, baseline, lines.reversed()));
        assertThrows(Conflict.class, () -> patch(note, source, baseline, lines.subList(0, 1)));
        for (String value : List.of("split\nline", "\r", "\0", "\ud800", "---", "\ufeffnew")) {
            var edit = List.of(new Line(keys.getFirst(), value), lines.getLast());
            assertThrows(Conflict.class, () -> patch(note, source, baseline, edit));
        }
        assertThrows(Conflict.class, () -> bind(note, new byte[]{(byte) 0xff}, anchors(1)));
        assertThrows(Conflict.class, () -> bind(note, "---\nsecret".getBytes(UTF_8), anchors(1)));
    }

    @Test void supportsEmptyAndLongLinesWithoutTreatingVisualWrapsAsBreaks() {
        String text = "😀æ".repeat(30000);
        byte[] source = ("\ufeff\n" + text).getBytes(UTF_8);
        var keys = anchors(2);
        var baseline = bind(note, source, keys);
        assertEquals(text, project(note, source, baseline).getLast().text());
        var edited = List.of(new Line(keys.getFirst(), "ny"), new Line(keys.getLast(), ""));
        assertArrayEquals("\ufeffny\n".getBytes(UTF_8), patch(note, source, baseline, edited).orElseThrow());
    }

    @Test void appendsWithStableAnchorsAndSurvivesAnotherSync() throws Exception {
        var keys = anchors(5);
        String original = "\ufeff---\nlabel: private\n---\nSame\r\nSame";
        byte[] bytes = original.getBytes(UTF_8);
        var baseline = bind(note, bytes, keys.subList(0, 2));
        var lines = new ArrayList<>(project(note, bytes, baseline));
        lines.add(new Line(keys.get(2), "Nytt avsnitt 🫐"));
        lines.add(new Line(keys.get(3), ""));
        lines.add(new Line(keys.get(4), "Same"));
        var candidate = patch(note, bytes, baseline, lines).orElseThrow();
        assertArrayEquals((original + "\r\nNytt avsnitt 🫐\r\n\r\nSame").getBytes(UTF_8), candidate);
        var mapper = JsonValues.MAPPER;
        var saved = mapper.writeValueAsBytes(bind(note, candidate, keys));
        var restored = mapper.readValue(saved, Baseline.class);
        assertTrue(patch(note, candidate, restored, lines).isEmpty());
        assertThrows(Conflict.class, () -> patch(note, candidate, baseline, lines));
    }

    @Test void appendedParagraphsCannotHideSplitsCollisionsOrNewPages() {
        byte[] source = "first".getBytes(UTF_8);
        var keys = anchors(3);
        var baseline = bind(note, source, keys.subList(0, 1));
        var first = new Line(keys.getFirst(), "first");
        var extra = new Line(keys.get(1), "second");
        assertArrayEquals("first\nsecond".getBytes(UTF_8),
                patch(note, source, baseline, List.of(first, extra)).orElseThrow());
        for (var lines : List.of(List.of(first, first), List.of(first, extra, extra),
                List.of(extra, first), List.of(new Line(first.anchor(), "fir"), new Line(extra.anchor(), "st")),
                List.of(first, new Line(extra.anchor(), "line\nbreak")),
                List.of(first, new Line(new Anchor(UUID.randomUUID(), author, 10), "page"))))
            assertThrows(Conflict.class, () -> patch(note, source, baseline, lines));
        var rule = "---".getBytes(UTF_8);
        var header = bind(note, rule, keys.subList(0, 1));
        assertThrows(Conflict.class, () -> patch(note, rule, header, List.of(
                new Line(first.anchor(), "---"), extra, new Line(keys.get(2), "---"))));
    }

    @Test void nativeInsertionUsesTheSurroundingSeparatorAndRetainsRepeatedParagraphIdentities() {
        var ids = anchors(5);
        var source = "\ufeff---\nprivate: yes\n---\nSame\r\nSame\nLast".getBytes(UTF_8);
        var baseline = bind(note, source, ids.subList(0, 3));
        var prior = project(note, source, baseline);
        var incoming = List.of(prior.getFirst(), new Line(ids.get(3), "Same"), new Line(ids.get(4), "Ny 🐦"),
                prior.get(1), prior.getLast());
        var result = patch(note, source, baseline, incoming).orElseThrow();
        assertArrayEquals("\ufeff---\nprivate: yes\n---\nSame\r\nSame\r\nNy 🐦\r\nSame\nLast".getBytes(UTF_8), result);
        var saved = bind(note, result, incoming.stream().map(Line::anchor).toList());
        var next = new ArrayList<>(incoming);
        next.set(3, new Line(ids.get(1), "Original"));
        assertArrayEquals("\ufeff---\nprivate: yes\n---\nSame\r\nSame\r\nNy 🐦\r\nOriginal\nLast".getBytes(UTF_8),
                patch(note, result, saved, next).orElseThrow());
    }

    @Test void anInsertionCannotHideASplitReorderForeignPageOrSecondGap() {
        var ids = anchors(5);
        var source = "first\nsecond\nthird".getBytes(UTF_8);
        var baseline = bind(note, source, ids.subList(0, 3));
        var a = new Line(ids.getFirst(), "first");
        var b = new Line(ids.get(1), "second");
        var c = new Line(ids.get(2), "third");
        var extra = new Line(ids.get(3), "new");
        for (var invalid : List.of(List.of(a, extra, c, b), List.of(a, b, b, c),
                List.of(a, extra, b, new Line(ids.get(4), "another"), c),
                List.of(a, new Line(ids.get(3), "sec"), new Line(b.anchor(), "ond"), c),
                List.of(a, new Line(new Anchor(UUID.randomUUID(), author, 1), "other"), b, c)))
            assertThrows(Conflict.class, () -> patch(note, source, baseline, invalid));
        var other = new Line(new Anchor(UUID.randomUUID(), author, 0), "second");
        var boundary = bind(note, source, List.of(a.anchor(), other.anchor(), c.anchor()));
        assertThrows(Conflict.class, () -> patch(note, source, boundary, List.of(a, extra, other, c)));
    }
}
