package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.object;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import java.time.Instant;
import java.util.HashSet;
import java.util.Optional;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@ApplicationScoped
class GoogleMailAccounts {
    @Inject ServerStore store;
    @Inject TaskProviderConfiguration configuration;
    @Inject TaskProviderClients clients;
    @ConfigProperty(name = "timekeeper.mail.google.enabled", defaultValue = "false") boolean enabled;

    boolean enabled() {
        return enabled;
    }

    void requireGrant(TaskCloudProvider.Provider provider, TaskCloudProvider.Account account, TaskProviderOAuth.Tokens tokens) {
        if (!enabled || provider != TaskCloudProvider.Provider.GOOGLE || !tokens.scopes().contains(ProviderScopes.GOOGLE_MAIL))
            throw new ApiFailure(409, "TASK_PROVIDER_PERMISSION_REQUIRED");
        try {
            var address = new InternetAddress(account.name(), true);
            address.validate();
            if (!account.name().equals(address.getAddress()) || !account.name().contains("@"))
                throw new AddressException();
        } catch (AddressException failure) {
            throw new ApiFailure(502, "MAIL_AUTHENTICATION_FAILED");
        }
    }

    Optional<JsonNode> find(UUID id) {
        if (!enabled) return Optional.empty();
        var connection = store.find("TASK_CONNECTION", id);
        if (connection.isEmpty() || !connection.get().path("providerId").asText().equals("google")
            || !connection.get().path("enabled").asBoolean()) return Optional.empty();
        return store.find(TaskProviderConnections.AUTH, id).filter(grant ->
            grant.path("services").path("email").asBoolean() && !grant.path("paused").asBoolean()
                && grant.hasNonNull("mailAddress"));
    }

    ObjectNode visible(JsonNode grant) {
        var address = grant.path("mailAddress").asText();
        return object().put("id", grant.path("id").asText()).put("version", grant.path("version").asLong())
            .put("name", "Google").put("address", address).put("managed", true);
    }

    TaskProviderOAuth.Tokens tokens(JsonNode grant, Instant now, String accountId) {
        var scopes = new HashSet<String>();
        grant.path("scopes").forEach(scope -> scopes.add(scope.asText()));
        var previous = new TaskProviderOAuth.Tokens(grant.path("accessToken").asText(),
            grant.path("refreshToken").asText(), Instant.parse(grant.path("tokenExpires").asText()), scopes);
        var services = TaskProviderConnections.services(grant);
        var provider = TaskCloudProvider.Provider.GOOGLE;
        TaskProviderOAuth.Tokens tokens;
        if (grant.hasNonNull("brokerEndpoint")) {
            String broker = grant.path("brokerEndpoint").asText();
            if (!TaskProviderConnections.sharedHash(broker).equals(grant.path("settingsHash").asText()))
                throw new ApiFailure(409, "TASK_PROVIDER_CONFIGURATION_CHANGED");
            if (previous.expires().isAfter(now.plusSeconds(60))) return requireScope(previous);
            var response = clients.shared(SharedConnectConfiguration.validate(broker)).refresh(previous.refresh());
            if (!response.path("services").equals(services) || !response.path("provider").asText().equals("google")
                || !response.path("remoteAccountId").asText().equals(accountId))
                throw new ApiFailure(409, "TASK_PROVIDER_ACCOUNT_CHANGED");
            tokens = SharedConnectClient.tokens(response, previous.refresh());
        } else {
            var registration = configuration.settings(provider);
            if (!TaskProviderConnections.settingsHash(registration).equals(grant.path("settingsHash").asText()))
                throw new ApiFailure(409, "TASK_PROVIDER_CONFIGURATION_CHANGED");
            if (previous.expires().isAfter(now.plusSeconds(60))) return requireScope(previous);
            tokens = clients.oauth(provider).refresh(registration, previous, now, services);
        }
        return requireScope(tokens);
    }

    private static TaskProviderOAuth.Tokens requireScope(TaskProviderOAuth.Tokens tokens) {
        if (!tokens.scopes().contains(ProviderScopes.GOOGLE_MAIL))
            throw new ApiFailure(409, "TASK_PROVIDER_PERMISSION_REQUIRED");
        return tokens;
    }

    MailTransport.Mailbox mailbox(JsonNode grant, TaskProviderOAuth.Tokens tokens) {
        var address = grant.path("mailAddress").asText();
        var credentials = new MailTransport.Credentials(address, tokens.access(), true);
        return new MailTransport.Mailbox(new MailTransport.Endpoint("imap.gmail.com", 993, true),
            new MailTransport.Endpoint("smtp.gmail.com", 465, true), credentials, credentials,
            address, "[Gmail]/Sent Mail", false);
    }
}
