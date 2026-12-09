package net.resheim.timekeeper.server;

import static org.junit.jupiter.api.Assertions.*;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class OutgoingMailBodyTest {
    @Test void richTextSendsPlainAndHtmlAlternativesInThatOrder() throws Exception {
        var message = roundTrip(true);
        assertTrue(message.isMimeType("multipart/alternative"));
        var parts = assertInstanceOf(MimeMultipart.class, message.getContent());
        assertEquals(2, parts.getCount());
        assertTrue(parts.getBodyPart(0).isMimeType("text/plain"));
        assertEquals("Møte", ((String) parts.getBodyPart(0).getContent()).strip());
        assertTrue(parts.getBodyPart(1).isMimeType("text/html"));
        assertTrue(((String) parts.getBodyPart(1).getContent()).contains("<strong>Møte</strong>"));
    }

    @Test void plainTextSendsOnlyOneTextPart() throws Exception {
        var message = roundTrip(false);
        assertTrue(message.isMimeType("text/plain"));
        assertEquals("Møte", ((String) message.getContent()).strip());
    }

    private MimeMessage roundTrip(boolean richText) throws Exception {
        var session = Session.getInstance(new Properties());
        var message = new MimeMessage(session);
        OutgoingMailBody.apply(message, "**Møte**", richText);
        var wire = new ByteArrayOutputStream();
        message.writeTo(wire);
        return new MimeMessage(session, new ByteArrayInputStream(wire.toByteArray()));
    }
}
