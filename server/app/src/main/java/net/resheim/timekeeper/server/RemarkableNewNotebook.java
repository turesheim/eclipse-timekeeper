package net.resheim.timekeeper.server;

import static java.nio.ByteOrder.LITTLE_ENDIAN;
import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.RemarkableScene.*;
import static net.resheim.timekeeper.server.RemarkableTextEdit.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;

import net.resheim.timekeeper.server.RemarkableSource.Conflict;
import net.resheim.timekeeper.server.RemarkableSource.Identity;

/** Deterministic offline proposal for a new one-page typed notebook. No cloud operations. */
final class RemarkableNewNotebook {
    private static final Item ROOT = new Item(0, 1);
    static final Item LAYER = new Item(0, 11);
    private RemarkableNewNotebook() {}

    /** All identities and the creation time are inputs so a retry can reproduce exactly the same archive. */
    static RemarkableNotebook create(Identity note, UUID page, UUID author, UUID parent,
            String title, long createdMillis, byte[] source) throws IOException {
        return create(note, page, author, parent, title, createdMillis, source, false);
    }

    static RemarkableNotebook create(Identity note, UUID page, UUID author, UUID parent,
            String title, long createdMillis, byte[] source, boolean formatted) throws IOException {
        UUID doc = note.notebook();
        if (page == null || author == null || parent == null || SYSTEM_AUTHOR.equals(doc)
                || SYSTEM_AUTHOR.equals(author) || SYSTEM_AUTHOR.equals(page) || SYSTEM_AUTHOR.equals(parent)
                || doc.equals(parent) || doc.equals(page) || title == null || title.isBlank() || title.length() > 255
                || title.chars().anyMatch(Character::isISOControl) || !UTF_8.newEncoder().canEncode(title)
                || createdMillis < 0 || source.length > MAX_SOURCE_BYTES)
            throw new Conflict(note, "unsupported new notebook");
        String literal = RemarkableSource.literalBody(note, source);
        int characters = literal.codePointCount(0, literal.length());
        long lines = literal.chars().filter(ch -> ch == '\n').count() + 1;
        if (characters == 0 || characters > 1_048_576 || lines > 65_536)
            throw new Conflict(note, "empty or oversized typed projection");

        var blocks = formatted ? RemarkableMarkup.Layout.of(literal, true).blocks()
                : Arrays.stream(literal.split("\n", -1)).map(RemarkableMarkup.Block::literal).toList();
        var layout = new RemarkableTypeset(note, blocks);
        String when = Long.toString(createdMillis);
        var metadata = JsonValues.object().put("type", "DocumentType").put("visibleName", title)
                .put("parent", parent.toString()).put("pinned", false).put("createdTime", when)
                .put("lastModified", when).put("lastOpenedPage", 0);
        var content = JsonValues.object().put("fileType", "notebook").put("formatVersion", 2).put("pageCount", 1);
        var pages = content.putObject("cPages");
        pages.putObject("original").put("timestamp", "1:1").put("value", 0);
        pages.putArray("uuids").addObject().put("first", author.toString()).put("second", 1);
        var first = pages.putArray("pages").addObject().put("id", page.toString());
        first.putObject("idx").put("timestamp", "1:2").put("value", "ba");
        first.putObject("template").put("timestamp", "1:2").put("value", "Blank");

        var book = RemarkableNotebook.assemble(Map.of(
                doc + ".metadata", metadata.toString().getBytes(UTF_8),
                doc + ".content", content.toString().getBytes(UTF_8),
                doc + ".pagedata", "Blank\n".getBytes(UTF_8),
                doc + "/" + page + ".rm", scene(author, layout)));
        RemarkableText.read(book).bind(note, source);
        return book;
    }

    static byte[] blank(UUID author) {
        return scene(author, null);
    }

    private static byte[] scene(UUID author, RemarkableTypeset layout) {
        int characters = layout == null ? 0 : layout.characters();
        int lines = layout == null ? 0 : layout.lines();
        var migration = new Bytes().octet(0x1f).id(new Item(1, 1)).octet(0x21).octet(1).octet(0x31).octet(0);
        var info = new Bytes().octet(0x14).integer(1).octet(0x24).integer(0)
                .octet(0x34).integer(characters + 1).octet(0x44).integer(lines).octet(0x54).integer(0);
        var tree = new Bytes().octet(0x1f).id(LAYER).octet(0x2f).id(END).octet(0x31).octet(1)
                .block(0x4c, new Bytes().octet(0x1f).id(ROOT));
        var child = new Bytes().octet(0x1f).id(ROOT).octet(0x2f).id(new Item(0, 13))
                .octet(0x3f).id(END).octet(0x4f).id(END).octet(0x54).integer(0)
                .block(0x6c, new Bytes().octet(2).octet(0x2f).id(LAYER));
        var page = new Bytes().append(header()).record(0x09010100, new Bytes().count(1).author(author, 1))
                .record(0x00010100, migration).record(0x0a010000, info).record(0x01010100, tree);
        if (layout != null) page.record(0x07010100, text(layout));
        return page.record(0x02020100, group(ROOT, END, ""))
                .record(0x02020100, group(LAYER, new Item(0, 12), "Layer 1")).record(0x04010100, child).array();
    }

    private static Bytes group(Item id, Item stamp, String name) {
        byte[] label = name.getBytes(UTF_8);
        return new Bytes().octet(0x1f).id(id).block(0x2c, new Bytes().octet(0x1f).id(stamp)
                .block(0x2c, new Bytes().count(label.length).octet(1).append(label)))
                .block(0x3c, new Bytes().octet(0x1f).id(END).octet(0x21).octet(1));
    }

    private static Bytes text(RemarkableTypeset layout) {
        var runs = layout.runs();
        var style = layout.styles();
        var content = new Bytes().block(0x1c, new Bytes().block(0x1c, runs))
                .block(0x2c, new Bytes().block(0x1c, style));
        var position = ByteBuffer.allocate(16).order(LITTLE_ENDIAN).putDouble(-468).putDouble(234);
        return new Bytes().octet(0x1f).id(END).block(0x2c, content)
                .block(0x3c, new Bytes().append(position.array())).octet(0x44).integer(Float.floatToIntBits(936));
    }
}
