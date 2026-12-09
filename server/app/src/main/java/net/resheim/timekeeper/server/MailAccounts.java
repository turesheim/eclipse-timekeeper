package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.object;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.mail.internet.InternetAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@ApplicationScoped
class MailAccounts {
    static final String KIND = "MAIL_ACCOUNT";
    private static final SecureRandom RANDOM = new SecureRandom();

    @Inject ServerStore store;
    @ConfigProperty(name = "timekeeper.mail.hosts", defaultValue = "") Optional<String> allowedHosts;
    @ConfigProperty(name = "timekeeper.mail.credentials-key") Optional<String> credentialsKey;

    boolean available() {
        return allowedHosts.filter(hosts -> !hosts.isBlank()).isPresent() && credentialsKey.isPresent();
    }

    ObjectNode prepare(JsonNode input, UUID id, String owner) {
        requireAvailable();
        if (input == null || !input.isObject()) throw ApiFailure.validation();
        String address = text(input, "address", 320);
        try {
            var parsed = new InternetAddress(address, true);
            if (!address.equals(parsed.getAddress()) || parsed.isGroup() || !address.contains("@"))
                throw ApiFailure.validation();
            parsed.validate();
        } catch (jakarta.mail.internet.AddressException failure) {
            throw ApiFailure.validation();
        }
        var value = object().put("id", id.toString()).put("ownerId", owner).put("version", 0)
            .put("address", address).put("name", text(input, "name", 120));
        if (!input.path("saveSentCopy").isBoolean()) throw ApiFailure.validation();
        value.put("sentFolder", text(input, "sentFolder", 255))
            .put("saveSentCopy", input.path("saveSentCopy").booleanValue());
        value.set("imap", prepareEndpoint(input.path("imap"), owner, id, "imap"));
        value.set("smtp", prepareEndpoint(input.path("smtp"), owner, id, "smtp"));
        return value;
    }

    private ObjectNode prepareEndpoint(JsonNode input, String owner, UUID id, String protocol) {
        String host = text(input, "host", 253);
        checkHost(host);
        int port = input.path("port").asInt(-1);
        if (!input.path("port").isIntegralNumber() || !input.path("port").canConvertToInt()
            || !input.path("implicitTls").isBoolean()) throw ApiFailure.validation();
        boolean implicitTls = input.path("implicitTls").booleanValue();
        if (protocol.equals("imap") ? port != (implicitTls ? 993 : 143) : port != (implicitTls ? 465 : 587))
            throw ApiFailure.validation();
        String username = text(input, "username", 320);
        String secret = text(input, "password", 4096);
        return object().put("host", host).put("port", port).put("implicitTls", implicitTls)
            .put("username", username).put("credential", seal(secret, owner, id, protocol));
    }

    ObjectNode insert(ObjectNode value) {
        if (store.list(KIND).size() >= 20) throw new ApiFailure(422, "MAIL_ACCOUNT_LIMIT");
        store.update("INSERT INTO tk_resource(owner_id,entity_type,id,version,payload) VALUES(?,?,?,?,?)",
            store.owner(), KIND, UUID.fromString(value.path("id").asText()), 0, value.toString());
        return visible(value);
    }

    JsonNode required(UUID id) {
        return store.find(KIND, id).orElseThrow(ApiFailure::notFound);
    }

    static ObjectNode visible(JsonNode value) {
        return object().put("id", value.path("id").asText())
            .put("address", value.path("address").asText()).put("name", value.path("name").asText())
            .put("version", value.path("version").asLong());
    }

    MailTransport.Mailbox mailbox(JsonNode value) {
        requireAvailable();
        var imap = value.path("imap");
        var smtp = value.path("smtp");
        return new MailTransport.Mailbox(endpoint(imap), endpoint(smtp),
            credentials(value, imap, "imap"), credentials(value, smtp, "smtp"), value.path("address").asText(),
            value.path("sentFolder").asText("Sent"), value.path("saveSentCopy").asBoolean());
    }

    private MailTransport.Endpoint endpoint(JsonNode input) {
        String host = input.path("host").asText();
        checkHost(host);
        return new MailTransport.Endpoint(host, input.path("port").asInt(), input.path("implicitTls").asBoolean());
    }

    private MailTransport.Credentials credentials(JsonNode account, JsonNode endpoint, String protocol) {
        try {
            byte[] packed = Base64.getDecoder().decode(endpoint.path("credential").asText());
            var cipher = cipher(Cipher.DECRYPT_MODE, Arrays.copyOf(packed, 12), account.path("ownerId").asText(),
                UUID.fromString(account.path("id").asText()), protocol);
            byte[] decoded = cipher.doFinal(packed, 12, packed.length - 12);
            return new MailTransport.Credentials(endpoint.path("username").asText(),
                new String(decoded, StandardCharsets.UTF_8), false);
        } catch (GeneralSecurityException | IllegalArgumentException failure) {
            throw new ApiFailure(503, "MAIL_CREDENTIAL_UNAVAILABLE");
        }
    }

    private String seal(String secret, String owner, UUID id, String protocol) {
        byte[] nonce = new byte[12];
        RANDOM.nextBytes(nonce);
        try {
            var cipher = cipher(Cipher.ENCRYPT_MODE, nonce, owner, id, protocol);
            byte[] encrypted = cipher.doFinal(secret.getBytes(StandardCharsets.UTF_8));
            byte[] packed = Arrays.copyOf(nonce, nonce.length + encrypted.length);
            System.arraycopy(encrypted, 0, packed, nonce.length, encrypted.length);
            return Base64.getEncoder().encodeToString(packed);
        } catch (GeneralSecurityException | IllegalArgumentException failure) {
            throw new ApiFailure(503, "MAIL_CREDENTIAL_UNAVAILABLE");
        }
    }

    private Cipher cipher(int mode, byte[] nonce, String owner, UUID id, String protocol)
            throws GeneralSecurityException {
        byte[] key = Base64.getDecoder().decode(credentialsKey.orElseThrow());
        if (key.length != 32) throw new IllegalArgumentException("Expected AES-256 key");
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD((owner + "\n" + id + "\n" + protocol).getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    private void requireAvailable() {
        if (!available()) throw new ApiFailure(503, "MAIL_UNAVAILABLE");
    }

    private void checkHost(String host) {
        if (!host.matches("[A-Za-z0-9][A-Za-z0-9.-]{0,252}")
            || Arrays.stream(allowedHosts.orElse("").split(",")).map(String::strip).noneMatch(host::equalsIgnoreCase))
            throw new ApiFailure(422, "MAIL_HOST_UNAVAILABLE");
    }

    static String text(JsonNode input, String field, int max) {
        var value = input.path(field);
        if (!value.isTextual() || value.textValue().isBlank() || value.textValue().length() > max
            || value.textValue().chars().anyMatch(Character::isISOControl)) throw ApiFailure.validation();
        return value.textValue();
    }
}
