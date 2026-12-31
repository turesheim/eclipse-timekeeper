package net.resheim.timekeeper.server;

import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import io.smallrye.common.annotation.Blocking;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;

@Path("/api/v1/remarkable")
@Blocking
@Produces("application/json")
public class RemarkableResource {
    @Inject ServerStore store;
    @Inject RequestIdentity identity;
    @Inject ContractInputs inputs;
    @Inject VaultLimits limits;
    @Inject RemarkableCloud.Exchange http;
    @Inject RemarkableRefresh refresh;
    @Inject RemarkableDeviceKey keys;
    @Context UriInfo uri;

    private RemarkableConnections connections() {
        ContractInputs.queries(uri.getQueryParameters());
        return new RemarkableConnections(store, keys.value(), refresh.automatic());
    }

    private <T> T tx(Supplier<T> work) {
        return store.authenticated(identity, work);
    }

    @GET public Response status() {
        return tx(connections()::status).response();
    }

    private RemarkableSelection selection() {
        var auth = new RemarkableConnections(store, keys.value());
        return new RemarkableSelection(store, limits, auth.binding(), refresh.automatic());
    }

    private RemarkableStatus sync() {
        return new RemarkableStatus(store, limits, new RemarkableConnections(store, keys.value()).binding(), refresh.scheduler());
    }

    @GET @Path("/sync")
    public Response progress(@HeaderParam("If-Match") String match,
            @QueryParam("offset") String offset, @QueryParam("limit") String limit) {
        ContractInputs.queries(uri.getQueryParameters(), "offset", "limit");
        int start = ContractInputs.number(offset, 0, 0, Integer.MAX_VALUE);
        int count = ContractInputs.number(limit, limits.pageSize(), 1, limits.pageSize());
        return tx(() -> sync().page(match, start, count)).response();
    }

    @POST @Path("/sync")
    public Response request(@HeaderParam("If-Match") String match) {
        var query = uri.getQueryParameters();
        ContractInputs.queries(query, "entryId");
        var entry = query.containsKey("entryId") ? ContractInputs.pathId(query.getFirst("entryId")) : null;
        var response = tx(() -> sync().request(match, limits.pageSize(), entry));
        refresh.wake();
        return response.response();
    }

    private RemarkableReviews.View comparison(RemarkableReviews reviews, String id) {
        var local = ContractInputs.pathId(id);
        var snapshot = tx(() -> reviews.snapshot(local));
        return reviews.observe(snapshot, http, () -> tx(() -> {
            reviews.check(snapshot);
            return null;
        }), image -> tx(() -> reviews.picture(snapshot, image)));
    }

    @GET @Path("/diagrams/{entryId}")
    public Response diagrams(@PathParam("entryId") String id, @HeaderParam("If-Match") String match) {
        ContractInputs.queries(uri.getQueryParameters());
        var diagrams = new RemarkableDiagrams(store, limits, keys.value());
        var snapshot = tx(() -> diagrams.snapshot(ContractInputs.pathId(id), match));
        var result = snapshot.render();
        return tx(() -> {
            diagrams.check(snapshot);
            return result;
        }).response();
    }

    @GET @Path("/reviews/{entryId}")
    public Response review(@PathParam("entryId") String id, @QueryParam("page") String page,
            @HeaderParam("If-Match") String match) {
        ContractInputs.queries(uri.getQueryParameters(), "page");
        int index = ContractInputs.number(page, 0, 0, 4095);
        var reviews = new RemarkableReviews(store, limits, keys.value());
        var view = comparison(reviews, id);
        var result = view.page(index, match);
        return tx(() -> {
            reviews.check(view.snapshot());
            return result;
        }).response();
    }

    @GET @Path("/reviews/{entryId}/archive") @Produces("application/octet-stream")
    public Response archive(@PathParam("entryId") String id, @QueryParam("copy") String copy,
            @HeaderParam("If-Match") String match) {
        ContractInputs.queries(uri.getQueryParameters(), "copy");
        if (copy == null || !java.util.Set.of("base", "retained", "cloud").contains(copy)) throw ApiFailure.validation();
        if (match == null) throw new ApiFailure(428, "PRECONDITION_REQUIRED");
        var reviews = new RemarkableReviews(store, limits, keys.value());
        var view = comparison(reviews, id);
        var bytes = view.review().archive(copy, match);
        return tx(() -> {
            reviews.check(view.snapshot());
            return Response.ok(bytes, "application/octet-stream").header("Cache-Control", "no-store")
                    .header("Content-Disposition", "attachment; filename=\"notebook-" + copy + ".rmdoc\"")
                    .header("X-Content-Type-Options", "nosniff").header("ETag", match).build();
        });
    }

    @PUT @Path("/reviews/{entryId}") @Consumes("application/json")
    public Response resolve(@PathParam("entryId") String id, @HeaderParam("If-Match") String match, JsonNode body) {
        ContractInputs.queries(uri.getQueryParameters());
        if (match == null) throw new ApiFailure(428, "PRECONDITION_REQUIRED");
        var input = inputs.validate("RemarkableDecision", body);
        var reviews = new RemarkableReviews(store, limits, keys.value());
        var view = comparison(reviews, id);
        var decision = view.review().choose(input, match);
        view.confirm();
        var result = tx(() -> reviews.apply(view, decision));
        refresh.wake();
        return result.response();
    }

    @POST @Path("/selection/{entryId}")
    public Response syncNote(@PathParam("entryId") String id, @HeaderParam("If-Match") String match) {
        ContractInputs.queries(uri.getQueryParameters());
        var entry = ContractInputs.pathId(id);
        var response = tx(() -> sync().addNote(match, entry));
        refresh.wake();
        return response.response();
    }

    @GET @Path("/selection")
    public Response scope(@HeaderParam("If-Match") String match, @QueryParam("parentId") String parent,
            @QueryParam("entryId") String entry, @QueryParam("offset") String offset, @QueryParam("limit") String limit) {
        ContractInputs.queries(uri.getQueryParameters(), "parentId", "entryId", "offset", "limit");
        if (entry != null && (parent != null || offset != null || limit != null)) throw ApiFailure.validation();
        var directory = parent == null ? null : ContractInputs.pathId(parent);
        var focus = entry == null ? null : ContractInputs.pathId(entry);
        int start = ContractInputs.number(offset, 0, 0, Integer.MAX_VALUE);
        int count = ContractInputs.number(limit, limits.pageSize(), 1, limits.pageSize());
        return tx(() -> selection().page(match, directory, focus, start, count)).response();
    }

    @PUT @Path("/selection") @Consumes("application/json")
    public Response select(@HeaderParam("If-Match") String match, JsonNode body) {
        ContractInputs.queries(uri.getQueryParameters());
        var input = inputs.validate("RemarkableSelectionInput", body);
        if (input.path("automatic").asBoolean() && !refresh.automatic())
            throw new ApiFailure(409, "REMARKABLE_UNSUPPORTED");
        var result = tx(() -> selection().save(match, input));
        if (result.body().path("automaticWrites").asBoolean()) refresh.wake();
        return result.response();
    }

    @POST @Path("/pair") @Consumes("application/json")
    public Response pair(@HeaderParam("If-Match") String match, JsonNode body) {
        String code = inputs.validate("RemarkablePairInput", body).path("code").textValue();
        return attempt(match, code);
    }

    @POST @Path("/check")
    public Response check(@HeaderParam("If-Match") String match) {
        return attempt(match, null);
    }

    private Response attempt(String match, String code) {
        var connections = connections();
        var claim = tx(() -> connections.begin(match, code != null));
        try {
            if (code != null) {
                var device = RemarkableCloud.pair(http, code);
                return tx(() -> connections.paired(claim, device)).response();
            }
            var library = RemarkableLibrary.open(RemarkableCloud.connect(http, claim.device()));
            return tx(() -> connections.checked(claim, library)).response();
        } catch (RemarkableCloud.Failure failure) {
            tx(() -> {
                connections.failed(claim, failure);
                return null;
            });
            int status = switch (failure.problem) {
                case INVALID_CODE -> 422;
                case RATE_LIMITED -> 429;
                case RECONNECT, STALE -> 409;
                default -> 503;
            };
            throw new ApiFailure(status, "REMARKABLE_" + failure.problem.name());
        }
    }

    @DELETE public Response disconnect(@HeaderParam("If-Match") String match) {
        return tx(() -> connections().disconnect(match)).response();
    }
}
