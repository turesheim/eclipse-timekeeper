package net.resheim.timekeeper.server;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static net.resheim.timekeeper.server.RemarkableNotebook.require;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.UUID;

/** Combine a new Dagsverk text page with the fixed pen and image records from the synthetic import test. */
final class MixedFixture {
    public static void main(String[] args) throws Exception {
        var input = Path.of(args[0]);
        var output = Path.of(args[1]);
        var sample = RemarkableNotebook.read(input.resolve("original.rmdoc"));
        var note = new RemarkableSource.Identity("fixture", UUID.randomUUID(), sample.document());
        byte[] source = Files.readAllBytes(input.resolve("typed.md"));
        var page = sample.pages().getFirst();
        var typed = RemarkableIllustrations.create(note, page.id(), UUID.randomUUID(), UUID.randomUUID(),
                "Blåbær", 1000, source).notebook();

        // Both fixtures use layer 0:11. The pen and images start at 1:500, above the short text.
        String stem = sample.document() + "/" + page.id();
        String scene = stem + ".rm";
        var bytes = new RemarkableTextEdit.Bytes().append(RemarkableReview.bytes(typed.member(scene)));
        RemarkableScene.visit(sample.member(scene), (tag, body) -> {
            if (tag == 0x05020200 || tag == 0x0e030300 || tag == 0x0f020200)
                bytes.record(tag, new RemarkableTextEdit.Bytes().append(RemarkableReview.bytes(body)));
        });
        var members = new LinkedHashMap<String, byte[]>();
        for (var name : typed.memberNames()) members.put(name, RemarkableReview.bytes(typed.member(name)));
        members.put(scene, bytes.array());
        for (var name : sample.memberNames())
            if (name.startsWith(stem + "/")) members.put(name, RemarkableReview.bytes(sample.member(name)));
        var book = RemarkableNotebook.assemble(members);
        require(book.pages().equals(sample.pages()));
        save(output, "original", source, book);
        for (int i = 1; i <= 2; i++) {
            var baseline = RemarkableText.read(book).bind(note, source);
            byte[] edited = Files.readAllBytes(input.resolve("typed-" + i + ".md"));
            book = RemarkableTextEdit.propose(book, note, source, baseline, edited, UUID.randomUUID()).orElseThrow();
            save(output, i == 1 ? "first-edit" : "second-edit", edited, book);
            source = edited;
        }

        // The independent reader adds text-anchored groups to this disposable page only.
        var guide = new RemarkableSource.Identity("fixture", UUID.randomUUID(), UUID.randomUUID());
        byte[] captions = Files.readAllBytes(input.resolve("inline.md"));
        var plain = RemarkableNewNotebook.create(guide, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "Fjord guide", 1000, captions, true);
        Files.write(input.resolve("captions.rmdoc"), RemarkableReview.bytes(plain.original()), CREATE_NEW);
    }

    private static void save(Path output, String stem, byte[] markdown, RemarkableNotebook book) throws Exception {
        Files.write(output.resolve(stem + ".md"), markdown, CREATE_NEW);
        Files.write(output.resolve(stem + ".rmdoc"), RemarkableReview.bytes(book.original()), CREATE_NEW);
    }
}
