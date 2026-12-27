package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableNotebook.require;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/** Private subprocess of check_mixed_edits.py. Only the captured pipe receives native page bytes. */
final class MixedEditCheck {
    private static void page(DataOutputStream output, RemarkableNotebook book, String name) throws IOException {
        var data = RemarkableReview.bytes(book.member(name));
        output.writeInt(data.length);
        output.write(data);
    }

    public static void main(String[] args) throws Exception {
        require(args.length == 0 && System.console() == null);
        var path = System.in.readNBytes(16385);
        require(path.length > 0 && path.length <= 16384);
        var original = RemarkableNotebook.read(Path.of(new String(path, UTF_8)));
        var note = new RemarkableSource.Identity("offline", UUID.randomUUID(), original.document());
        var reader = RemarkableText.read(original);
        var source = reader.initialSource(note).orElseThrow();
        var spans = reader.bind(note, source).spans();
        var id = spans.getFirst().anchor().page();
        require(spans.stream().allMatch(span -> id.equals(span.anchor().page())));
        var scene = original.document() + "/" + id + ".rm";
        var panels = RemarkablePreview.render(original, id);
        require(panels.stream().anyMatch(p -> p.strokes() > 0) && panels.stream().anyMatch(p -> p.images() > 0));
        var text = new String(source, UTF_8);
        var word = Pattern.compile("\\p{L}{4,}").matcher(text);
        require(word.find());
        int start = text.offsetByCodePoints(word.start(), 2);
        int end = text.offsetByCodePoints(start, 1);
        var output = new DataOutputStream(System.out);
        page(output, original, scene);
        var current = original;
        for (var replacement : List.of("aø", "ø😊")) {
            var changed = (text.substring(0, start) + replacement + text.substring(end)).getBytes(UTF_8);
            var baseline = reader.bind(note, source);
            var operation = UUID.randomUUID();
            var held = RemarkableMerge.compare(note, source, current, baseline, changed, current, operation);
            require(held.issue() == RemarkableMerge.Issue.LAYOUT && !held.remember()
                    && held.cloudEdit() == null && held.localEdit() == null && held.graphics() == null);

            current = RemarkableTextEdit.propose(current, note, source, baseline, changed, operation).orElseThrow();
            require(original.document().equals(current.document()) && original.pages().equals(current.pages()));
            require(original.memberNames().equals(current.memberNames()));
            for (String name : original.memberNames())
                if (!name.equals(scene)) require(original.member(name).equals(current.member(name)));
            require(panels.equals(RemarkablePreview.render(current, id)));
            reader = RemarkableText.read(current);
            require(Arrays.equals(changed, reader.patch(note, source, baseline).orElseThrow()));
            source = changed;
            require(RemarkableTextEdit.propose(current, note, source, reader.bind(note, source), source, operation).isEmpty());
            page(output, current, scene);
        }
        output.flush();
    }
}
