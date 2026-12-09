package net.resheim.timekeeper.server;

import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.MimeUtility;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

final class MailTextPart {
    record Attachment(String index, String name, Part part) {}
    record Contents(Part plain, Part html, java.util.List<Attachment> attachments) {}

    static Contents scan(Part part) throws MessagingException, IOException {
        var scan = new Scan();
        scan.visit(part, "0", 0);
        return new Contents(scan.plain, scan.html, java.util.List.copyOf(scan.attachments));
    }

    private static class Scan {
        private final java.util.List<Attachment> attachments = new java.util.ArrayList<>();
        private int remaining = 100;
        private Part plain;
        private Part html;

        void visit(Part part, String index, int depth) throws MessagingException, IOException {
            if (depth > 10 || remaining-- <= 0) return;
            String name = part.getFileName();
            if (name != null || Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition())) {
                attachments.add(new Attachment(index, name == null ? "attachment" : name, part));
            } else if (plain == null && part.isMimeType("text/plain")) {
                plain = part;
            } else if (html == null && part.isMimeType("text/html")) {
                html = part;
            } else if (part.isMimeType("multipart/*") && part.getContent() instanceof Multipart contents) {
                for (int child = 0; child < contents.getCount() && remaining > 0; child++) {
                    visit(contents.getBodyPart(child), index + "." + child, depth + 1);
                }
            }
        }
    }

    static Charset charset(Part part) throws MessagingException {
        String name = new ContentType(part.getContentType()).getParameter("charset");
        if (name == null) return StandardCharsets.US_ASCII;
        try {
            return Charset.forName(MimeUtility.javaCharset(name));
        } catch (IllegalArgumentException failure) {
            return StandardCharsets.UTF_8;
        }
    }

    private MailTextPart() {}
}
