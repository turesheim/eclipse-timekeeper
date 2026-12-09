package net.resheim.timekeeper.server;

import static org.junit.jupiter.api.Assertions.*;

import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.api.parallel.ResourceLock;

class MailTransportTest {
    private static final String HOST = "127.0.0.1";
    private static final String FIRST = "maria@example.invalid";
    private static final String SECOND = "elias@example.invalid";
    private static final String PASSWORD = "mail-fixture-password";
    private static final String KEYSTORE_PROPERTY = "greenmail.tls.keystore.file";
    private static final String KEYSTORE_PASSWORD_PROPERTY = "greenmail.tls.keystore.password";

    @TempDir Path state;

    @Test @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void submitsAnEmailAndReadsItsReplyOverAuthenticatedTls() throws Exception {
        var keyStore = certificate();
        var trust = trust(keyStore);
        var oldFile = System.getProperty(KEYSTORE_PROPERTY);
        var oldPassword = System.getProperty(KEYSTORE_PASSWORD_PROPERTY);
        System.setProperty(KEYSTORE_PROPERTY, keyStore.toString());
        System.setProperty(KEYSTORE_PASSWORD_PROPERTY, PASSWORD);
        var fixture = new GreenMail(new ServerSetup[]{
            new ServerSetup(0, HOST, ServerSetup.PROTOCOL_IMAPS),
            new ServerSetup(0, HOST, ServerSetup.PROTOCOL_SMTPS)
        });
        try {
            fixture.start();
            fixture.setUser(FIRST, FIRST, PASSWORD);
            fixture.setUser(SECOND, SECOND, PASSWORD);
            var first = mailbox(fixture, trust, FIRST);
            var second = mailbox(fixture, trust, SECOND);
            MailTransport.verifyIncoming(first);
            MailTransport.verifyOutgoing(first);

            assertTrue(MailTransport.send(first, SECOND, "Studio review", "**Agenda**", true, null));
            assertTrue(fixture.waitForIncomingEmail(5000, 1));
            var inbox = MailTransport.list(second, "INBOX", 0);
            var received = assertSingle(inbox);
            assertEquals("Studio review", received.subject());
            var details = MailTransport.detail(second, "INBOX", inbox.uidValidity(), received.uid());
            assertEquals("Agenda", details.text().strip());
            assertEquals(FIRST, details.replyTo());
            assertTrue(assertSingle(MailTransport.list(second, "INBOX", 0)).unread());

            var reply = new MailTransport.Reply("INBOX", inbox.uidValidity(), received.uid());
            assertTrue(MailTransport.send(second, FIRST, "Re: Studio review", "Works for me.", false, reply));
            assertTrue(fixture.waitForIncomingEmail(5000, 2));
            var replyMessage = java.util.Arrays.stream(fixture.getReceivedMessages())
                .filter(message -> {
                    try { return "Re: Studio review".equals(message.getSubject()); }
                    catch (jakarta.mail.MessagingException failure) { throw new AssertionError(failure); }
                }).findFirst().orElseThrow();
            assertNotNull(replyMessage.getHeader("In-Reply-To", null));
            assertEquals(replyMessage.getHeader("In-Reply-To", null), replyMessage.getHeader("References", null));
            assertTrue(replyMessage.isMimeType("text/plain"));
        } finally {
            try { fixture.stop(); }
            finally {
                restore(KEYSTORE_PROPERTY, oldFile);
                restore(KEYSTORE_PASSWORD_PROPERTY, oldPassword);
            }
        }
    }

    private static MailTransport.Summary assertSingle(MailTransport.Page page) {
        assertEquals(1, page.messages().size());
        return page.messages().getFirst();
    }

    private Path certificate() throws Exception {
        var file = state.resolve("mail.p12");
        var keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        var output = state.resolve("keytool.log");
        var process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "mail", "-keyalg", "RSA",
            "-dname", "CN=localhost", "-ext", "SAN=ip:" + HOST, "-keystore", file.toString(),
            "-storetype", "PKCS12", "-storepass", PASSWORD, "-validity", "1", "-noprompt")
            .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("Timed out generating the mail fixture certificate");
        }
        assertEquals(0, process.exitValue(), Files.readString(output));
        return file;
    }

    private static SSLSocketFactory trust(Path file) throws Exception {
        var keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(file)) { keys.load(input, PASSWORD.toCharArray()); }
        var trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        trusted.setCertificateEntry("mail", keys.getCertificate("mail"));
        var manager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        manager.init(trusted);
        var context = SSLContext.getInstance("TLS");
        context.init(null, manager.getTrustManagers(), null);
        return context.getSocketFactory();
    }

    private static MailTransport.Mailbox mailbox(GreenMail fixture, SSLSocketFactory trust, String address) {
        var imap = new MailTransport.Endpoint(HOST, fixture.getImaps().getPort(), true, trust);
        var smtp = new MailTransport.Endpoint(HOST, fixture.getSmtps().getPort(), true, trust);
        var credentials = new MailTransport.Credentials(address, PASSWORD, false);
        return new MailTransport.Mailbox(imap, smtp, credentials, credentials, address, "Sent", false);
    }

    private static void restore(String name, String value) {
        if (value == null) System.clearProperty(name);
        else System.setProperty(name, value);
    }
}
