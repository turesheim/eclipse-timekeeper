package net.resheim.timekeeper.server;

import java.io.IOException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;

import net.resheim.timekeeper.server.RemarkableCloud.Method;
import net.resheim.timekeeper.server.RemarkableCloud.Reply;
import net.resheim.timekeeper.server.RemarkableCloud.Request;
import jakarta.enterprise.context.ApplicationScoped;

/** Fixed HTTPS endpoints only. Never redirect, forward cookies, decompress or automatically retry a write. */
@ApplicationScoped
class RemarkableHttp implements RemarkableCloud.PublicationExchange {
    private static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("remarkable-request-deadline").factory());

    static {
        DEADLINES.setRemoveOnCancelPolicy(true);
    }

    @Override public Reply send(Request request) throws IOException {
        if (!allowed(request)) throw new RemarkableCloud.Failure(RemarkableCloud.Problem.UNSAFE);
        var connection = ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(5))
                .setSocketTimeout(Timeout.ofSeconds(15)).build();
        var manager = PoolingHttpClientConnectionManagerBuilder.create().setMaxConnTotal(1)
                .setDefaultConnectionConfig(connection).build();
        try (var client = HttpClients.custom().setConnectionManager(manager).disableRedirectHandling()
                .disableAutomaticRetries().disableCookieManagement().disableAuthCaching()
                .disableContentCompression().build()) {
            var call = new HttpUriRequestBase(request.method().name(), request.url());
            call.setConfig(RequestConfig.custom().setResponseTimeout(Timeout.ofSeconds(15)).build());
            call.setHeader("User-Agent", "Dagsverk");
            call.setHeader("Accept-Encoding", "identity");
            call.setHeader("Authorization", request.authorization());
            if (request.filename() != null) call.setHeader("rm-filename", request.filename());
            boolean file = request.method() == Method.PUT && request.filename() != null;
            if (file) call.setHeader("x-goog-hash", request.checksum());
            if (request.payload() != null) call.setEntity(new ByteArrayEntity(request.payload(),
                    file ? ContentType.APPLICATION_OCTET_STREAM : ContentType.APPLICATION_JSON));
            var cancel = DEADLINES.schedule(call::cancel, 30, TimeUnit.SECONDS);
            try {
                return client.execute(call, response -> {
                    int status = response.getCode();
                    var delay = response.getFirstHeader("Retry-After");
                    String retry = delay == null ? null : delay.getValue();
                    var body = response.getEntity();
                    if (status < 200 || status >= 300 || status == 206 || body == null) {
                        call.cancel(); // Do not read or drain a provider error body.
                        return new Reply(status, retry, new byte[0]);
                    }
                    String encoding = body.getContentEncoding();
                    if ((encoding != null && !encoding.equalsIgnoreCase("identity"))
                            || body.getContentLength() > request.limit()) {
                        call.cancel();
                        throw new RemarkableCloud.Failure(RemarkableCloud.Problem.INCOMPLETE);
                    }
                    try (var input = body.getContent()) {
                        byte[] bytes = input.readNBytes(request.limit() + 1);
                        if (bytes.length > request.limit()) call.cancel();
                        return new Reply(status, retry, bytes);
                    }
                });
            } finally {
                cancel.cancel(false);
            }
        }
    }

    static boolean allowed(Request request) {
        var address = request.url().toString();
        return switch (request.method()) {
            case POST -> address.equals(RemarkableCloud.AUTH + "device/new")
                    || address.equals(RemarkableCloud.AUTH + "user/new");
            case GET -> address.equals(RemarkableCloud.SYNC + "v4/root")
                    || (address.startsWith(RemarkableCloud.SYNC)
                            && address.substring(RemarkableCloud.SYNC.length()).matches("v3/files/[0-9a-f]{64}"));
            case PUT -> request.payload() != null && request.authorization() != null
                    && request.authorization().startsWith("Bearer ")
                    && (request.filename() == null
                            ? address.equals(RemarkableCloud.SYNC + "v3/root") && conditionalRoot(request.payload())
                            : address.startsWith(RemarkableCloud.SYNC)
                                    && address.substring(RemarkableCloud.SYNC.length()).matches("v3/files/[0-9a-f]{64}")
                                    && RemarkableCloud.validUpload(request.filename(), request.payload()));
        };
    }

    private static boolean conditionalRoot(byte[] payload) {
        if (payload.length > 4096) return false;
        try {
            var update = RemarkableCloud.json(payload);
            var generation = update.path("generation");
            return update.size() == 3 && generation.isIntegralNumber() && generation.canConvertToLong()
                    && generation.longValue() >= 0 && update.path("hash").isTextual()
                    && update.path("hash").textValue().matches("[0-9a-f]{64}")
                    && update.path("broadcast").isBoolean() && update.path("broadcast").booleanValue();
        } catch (RemarkableCloud.Failure malformed) {
            return false;
        }
    }
}
