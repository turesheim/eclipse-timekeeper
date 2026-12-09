package net.resheim.timekeeper.server;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;

final class OutgoingMailBody {
    static void apply(MimeMessage message, String markdown, boolean richText) throws MessagingException {
        var body = MailMarkdown.render(markdown, richText);
        if (!richText) {
            message.setText(body.plainText(), "UTF-8");
            return;
        }
        var alternatives = new MimeMultipart("alternative");
        var plain = new MimeBodyPart();
        plain.setText(body.plainText(), "UTF-8");
        alternatives.addBodyPart(plain);
        var html = new MimeBodyPart();
        html.setText(body.html(), "UTF-8", "html");
        alternatives.addBodyPart(html);
        message.setContent(alternatives);
    }

    private OutgoingMailBody() {}
}
