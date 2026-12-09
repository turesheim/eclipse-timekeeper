package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.object;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class MailAccountsTest {
    private final MailAccounts accounts = new MailAccounts();

    @BeforeEach void configure() {
        accounts.allowedHosts = Optional.of("imap.example.invalid,smtp.example.invalid");
        accounts.credentialsKey = Optional.of(Base64.getEncoder().encodeToString(new byte[32]));
    }

    @Test void credentialsAreEncryptedAndBoundToTheirOwner() {
        var privateAccount = accounts.prepare(input(), UUID.randomUUID(), "owner1");

        assertFalse(privateAccount.toString().contains("private-fixture-password"));
        assertEquals("private-fixture-password", accounts.mailbox(privateAccount).incoming().secret());
        assertFalse(MailAccounts.visible(privateAccount).has("imap"));
        assertFalse(MailAccounts.visible(privateAccount).has("ownerId"));

        privateAccount.put("ownerId", "owner2");
        assertEquals("MAIL_CREDENTIAL_UNAVAILABLE",
            assertThrows(ApiFailure.class, () -> accounts.mailbox(privateAccount)).code);
    }

    @Test void acceptsOnlyConfiguredHostsAndTlsPorts() {
        var input = input();
        ((ObjectNode) input.path("imap")).put("host", "localhost");
        assertEquals("MAIL_HOST_UNAVAILABLE",
            assertThrows(ApiFailure.class, () -> accounts.prepare(input, UUID.randomUUID(), "owner")).code);

        ((ObjectNode) input.path("imap")).put("host", "imap.example.invalid").put("port", 22);
        assertEquals("VALIDATION",
            assertThrows(ApiFailure.class, () -> accounts.prepare(input, UUID.randomUUID(), "owner")).code);
    }

    private static ObjectNode input() {
        var input = object().put("name", "Studio").put("address", "maria@example.invalid")
            .put("sentFolder", "Sent").put("saveSentCopy", true);
        input.set("imap", endpoint("imap.example.invalid", 993));
        input.set("smtp", endpoint("smtp.example.invalid", 465));
        return input;
    }

    private static ObjectNode endpoint(String host, int port) {
        return object().put("host", host).put("port", port).put("implicitTls", true)
            .put("username", "maria").put("password", "private-fixture-password");
    }
}
