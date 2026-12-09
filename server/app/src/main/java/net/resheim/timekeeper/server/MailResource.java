package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.object;

import com.fasterxml.jackson.databind.JsonNode;
import io.smallrye.common.annotation.Blocking;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Response;
import java.util.UUID;

@Path("/api/v1/mail")
@Blocking
@Consumes("application/json")
@Produces("application/json")
public class MailResource {
    @Inject RequestIdentity identity;
    @Inject ServerStore store;
    @Inject MailAccounts accounts;
    @Inject GoogleMailAccounts googleMail;
    @Inject ContractInputs inputs;

    @GET @Path("/accounts")
    public Response list() {
        browser();
        return store.authenticatedReadSnapshot(identity, () -> {
            var response = object().put("available", accounts.available());
            var items = response.putArray("items");
            store.list(MailAccounts.KIND).forEach(item -> items.add(MailAccounts.visible(item)));
            if (googleMail.enabled()) {
                for (var connection : store.list("TASK_CONNECTION")) {
                    googleMail.find(ContractInputs.pathId(connection.path("id").asText()))
                        .ifPresent(grant -> items.add(googleMail.visible(grant)));
                }
            }
            return privateResponse(Response.ok(response));
        });
    }

    @POST @Path("/accounts")
    public Response create(JsonNode input) {
        browser();
        var owner = store.authenticatedReadSnapshot(identity, store::owner);
        var candidate = accounts.prepare(inputs.validate("MailAccountInput", input), UUID.randomUUID(), owner);
        var mailbox = accounts.mailbox(candidate);
        MailTransport.verifyIncoming(mailbox);
        MailTransport.verifyOutgoing(mailbox);
        return store.authenticated(identity, () -> privateResponse(Response.status(201).entity(accounts.insert(candidate))));
    }

    @DELETE @Path("/accounts/{id}")
    public Response remove(@PathParam("id") String id, @HeaderParam("If-Match") String match) {
        browser();
        UUID key = ContractInputs.pathId(id);
        return store.authenticated(identity, () -> {
            ApiReplies.match(accounts.required(key), match);
            store.delete(MailAccounts.KIND, key);
            return privateResponse(Response.noContent());
        });
    }

    @GET @Path("/accounts/{id}/messages")
    public Response messages(@PathParam("id") String id, @QueryParam("folder") String folder,
            @DefaultValue("0") @QueryParam("offset") int offset) {
        var account = mailbox(id);
        var result = MailTransport.list(account, folder(account, folder), offset);
        return stillConnected(id, result);
    }

    @GET @Path("/accounts/{id}/messages/{uid}")
    public Response message(@PathParam("id") String id, @PathParam("uid") long uid,
            @QueryParam("validity") long validity, @QueryParam("folder") String folder) {
        if (uid <= 0 || validity <= 0) throw ApiFailure.validation();
        var account = mailbox(id);
        var result = MailTransport.detail(account, folder(account, folder), validity, uid);
        return stillConnected(id, result);
    }

    @GET @Path("/accounts/{id}/messages/{uid}/attachments/{part}")
    @Produces("application/octet-stream")
    public Response attachment(@PathParam("id") String id, @PathParam("uid") long uid,
            @PathParam("part") String part, @QueryParam("validity") long validity,
            @QueryParam("folder") String folder) {
        if (uid <= 0 || validity <= 0 || !part.matches("0(?:[.][0-9]{1,3}){0,10}"))
            throw ApiFailure.validation();
        var account = mailbox(id);
        byte[] content = MailTransport.attachment(account, folder(account, folder), validity, uid, part);
        return store.authenticatedReadSnapshot(identity, () -> {
            requireConnected(ContractInputs.pathId(id));
            return privateResponse(Response.ok(content).type("application/octet-stream")
                .header("Content-Disposition", "attachment").header("X-Content-Type-Options", "nosniff"));
        });
    }

    @POST @Path("/accounts/{id}/send")
    public Response send(@PathParam("id") String id, JsonNode input) {
        var account = mailbox(id);
        input = inputs.validate("MailSendInput", input);
        String markdown = input.path("markdown").textValue();
        if (markdown.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 200_000)
            throw ApiFailure.validation();
        MailTransport.Reply reply = null;
        if (input.hasNonNull("reply")) {
            var source = input.path("reply");
            if (!source.path("validity").isIntegralNumber() || !source.path("uid").isIntegralNumber()
                || !source.path("validity").canConvertToLong() || !source.path("uid").canConvertToLong()
                || source.path("validity").longValue() <= 0 || source.path("uid").longValue() <= 0)
                throw ApiFailure.validation();
            reply = new MailTransport.Reply(folder(account, source.path("folder").asText()), source.path("validity").longValue(),
                source.path("uid").longValue());
        }
        boolean sentCopySaved = MailTransport.send(account, MailAccounts.text(input, "to", 8192),
            MailAccounts.text(input, "subject", 998), markdown, input.path("richText").booleanValue(), reply);
        return privateResponse(Response.ok(object().put("sentCopySaved", sentCopySaved)));
    }

    private Response stillConnected(String id, Object result) {
        return store.authenticatedReadSnapshot(identity, () -> {
            requireConnected(ContractInputs.pathId(id));
            return privateResponse(Response.ok(result));
        });
    }

    private MailTransport.Mailbox mailbox(String id) {
        browser();
        UUID key = ContractInputs.pathId(id);
        var setup = store.authenticatedReadSnapshot(identity, () -> {
            var plain = store.find(MailAccounts.KIND, key);
            if (plain.isPresent()) return new MailSetup(accounts.mailbox(plain.get()), null, null, store.now());
            var grant = googleMail.find(key).orElseThrow(ApiFailure::notFound);
            var connection = store.find("TASK_CONNECTION", key).orElseThrow(ApiFailure::notFound);
            return new MailSetup(null, grant, connection.path("remoteAccountId").asText(), store.now());
        });
        if (setup.plain() != null) return setup.plain();
        TaskProviderOAuth.Tokens tokens;
        try {
            tokens = googleMail.tokens(setup.grant(), setup.now(), setup.remoteId());
        } catch (TaskProviderHttp.Failure failure) {
            throw new ApiFailure(failure.status == 409 ? 409 : 502, failure.status == 409
                ? "TASK_PROVIDER_RECONNECT_REQUIRED" : "MAIL_CONNECTION_FAILED");
        }
        return store.authenticated(identity, () -> {
            var latest = googleMail.find(key).orElseThrow(ApiFailure::notFound);
            if (!latest.path("generation").equals(setup.grant().path("generation"))) throw ApiFailure.conflict();
            if (!latest.path("tokenExpires").equals(setup.grant().path("tokenExpires")))
                throw new ApiFailure(409, "MAIL_CREDENTIAL_CHANGED");
            if (!latest.path("accessToken").asText().equals(tokens.access())) {
                var renewed = ((com.fasterxml.jackson.databind.node.ObjectNode) latest).deepCopy();
                renewed.put("accessToken", tokens.access()).put("refreshToken", tokens.refresh())
                    .put("tokenExpires", tokens.expires().toString());
                var scopes = renewed.putArray("scopes");
                tokens.scopes().stream().sorted().forEach(scopes::add);
                new TaskProviderConnections(store).save(TaskProviderConnections.AUTH, renewed);
            }
            return googleMail.mailbox(latest, tokens);
        });
    }

    private record MailSetup(MailTransport.Mailbox plain, JsonNode grant, String remoteId, java.time.Instant now) {
        @Override public String toString() { return "Authorized Mail setup"; }
    }

    private void requireConnected(UUID id) {
        if (store.find(MailAccounts.KIND, id).isEmpty() && googleMail.find(id).isEmpty()) throw ApiFailure.notFound();
    }

    private void browser() {
        if (!"SESSION".equals(identity.principal().kind())) throw new ApiFailure(403, "FORBIDDEN");
    }

    private static String folder(MailTransport.Mailbox account, String value) {
        if ("inbox".equals(value)) return "INBOX";
        if ("sent".equals(value)) return account.sentFolder();
        throw ApiFailure.validation();
    }

    private static Response privateResponse(Response.ResponseBuilder response) {
        return response.header("Cache-Control", "no-store").build();
    }
}
