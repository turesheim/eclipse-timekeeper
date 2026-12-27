package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.zip.CRC32C;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** One unofficial client per claimed connection. Sessions never cross workers or enter storage. */
final class RemarkableCloud {
    static final String PAIRING_PAGE = "https://my.remarkable.com/device/desktop/connect";
    static final String DESCRIPTION = "browser-chrome";
    static final String AUTH = "https://webapp-prod.cloud.remarkable.engineering/token/json/2/";
    static final String SYNC = "https://eu.tectonic.remarkable.com/sync/";
    private static final int TOKEN_LIMIT = 16_384;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    static {
        JSON.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
                .maxNestingDepth(48).maxStringLength(256 * 1024).maxNumberLength(64).build());
    }

    enum Problem {
        INVALID_CODE, RECONNECT, UNSUPPORTED, INCOMPLETE, STALE, UNAVAILABLE, RATE_LIMITED, UNCERTAIN, UNSAFE
    }

    static final class Failure extends RuntimeException {
        final Problem problem;
        final long retrySeconds;

        Failure(Problem problem) { this(problem, 0); }
        Failure(Problem problem, long retrySeconds) {
            super(problem.name());
            this.problem = problem;
            this.retrySeconds = retrySeconds;
        }
    }

    record Device(UUID id, String account, @JsonIgnore String token) {
        @Override public String toString() { return "Device[]"; }
    }

    record Root(String hash, long generation, int schema) {}

    enum Method { GET, POST, PUT }
    record Request(Method method, URI url, String authorization, String filename, byte[] payload, int limit) {
        String checksum() {
            if (method != Method.PUT || filename == null) throw new Failure(Problem.UNSAFE);
            var crc = new CRC32C();
            crc.update(payload);
            var bytes = ByteBuffer.allocate(4).putInt((int) crc.getValue()).array();
            return "crc32c=" + Base64.getEncoder().encodeToString(bytes);
        }

        @Override public String toString() { return "Request[" + method + "]"; }
    }
    record Reply(int status, String retryAfter, byte[] bytes) {
        @Override public String toString() { return "Reply[" + status + "]"; }
    }

    @FunctionalInterface interface Exchange {
        Reply send(Request request) throws IOException;
    }

    /** Document writes require a separate capability and a claimed selection. */
    interface PublicationExchange extends Exchange {}

    /** Only the isolated compatibility fixtures currently run unattended passes. */
    interface PeriodicExchange extends PublicationExchange {}

    private final Exchange http;
    private final Device device;
    private String session;

    private RemarkableCloud(Exchange http, Device device) {
        this.http = http;
        this.device = device;
    }

    static Device pair(Exchange http, String code) {
        if (code == null || !code.matches("[a-zA-Z0-9]{8}")) throw new Failure(Problem.INVALID_CODE);
        UUID id = UUID.randomUUID();
        byte[] payload = JsonValues.object().put("deviceID", id.toString()).put("deviceDesc", DESCRIPTION)
                .put("code", code).toString().getBytes(UTF_8);
        var registration = new Request(Method.POST, URI.create(AUTH + "device/new"), "Bearer", null, payload, TOKEN_LIMIT);
        var response = send(http, registration);
        if (response.status == 400 || response.status == 401 || response.status == 403 || response.status == 422)
            throw new Failure(Problem.INVALID_CODE);
        String token = token(success(response));
        var claims = claims(token, id);
        String account = claims.path("auth0-userid").textValue();
        if (account == null || account.isBlank() || account.length() > 1024) throw new Failure(Problem.UNSUPPORTED);
        var device = new Device(id, JsonValues.hash(account), token);
        // Claims from the fixed registration endpoint are correlation data only. Require provider acceptance.
        new RemarkableCloud(http, device).renew();
        return device;
    }

    static RemarkableCloud connect(Exchange http, Device device) {
        if (device == null || device.id == null || device.account == null || device.token == null)
            throw new Failure(Problem.RECONNECT);
        String account = claims(device.token, device.id).path("auth0-userid").textValue();
        if (account == null || !device.account.equals(JsonValues.hash(account))) throw new Failure(Problem.RECONNECT);
        return new RemarkableCloud(http, device);
    }

    private static JsonNode claims(String token, UUID device) {
        if (token.length() > TOKEN_LIMIT || !token.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"))
            throw new Failure(Problem.RECONNECT);
        try {
            var claims = json(Base64.getUrlDecoder().decode(token.substring(token.indexOf('.') + 1, token.lastIndexOf('.'))));
            if (!device.toString().equals(claims.path("device-id").textValue())) throw new Failure(Problem.RECONNECT);
            return claims;
        } catch (IllegalArgumentException | Failure invalid) {
            throw new Failure(Problem.RECONNECT);
        }
    }

    private static String token(byte[] bytes) {
        return new String(bytes, UTF_8).strip();
    }

    private void renew() {
        var request = new Request(Method.POST, URI.create(AUTH + "user/new"), "Bearer " + device.token,
                null, new byte[0], TOKEN_LIMIT);
        String value = token(success(send(http, request)));
        var claims = claims(value, device.id);
        if (claims.has("auth0-userid") && !device.account.equals(JsonValues.hash(claims.path("auth0-userid").asText())))
            throw new Failure(Problem.RECONNECT);
        session = value;
    }

    String account() { return device.account; }

    void requirePublication() {
        if (!(http instanceof PublicationExchange)) throw new Failure(Problem.UNSAFE);
    }

    static boolean validUpload(String name, byte[] data) {
        return name != null && !name.isBlank() && name.length() <= 512
                && name.chars().noneMatch(c -> c < 32 || c > 126 || c == ':' || c == '\\')
                && data != null && data.length <= 32 * 1024 * 1024;
    }

    void upload(String name, String hash, byte[] data) {
        requirePublication();
        if (session == null || !validUpload(name, data)) throw new Failure(Problem.UNSAFE);
        success(send(http, new Request(Method.PUT, URI.create(SYNC + "v3/files/" + digest(hash)),
                "Bearer " + session, name, data, 4096)));
    }

    /** One attempt. A success still requires a separate readback before moving the common baseline. */
    void publish(Root observed, String candidate) {
        requirePublication();
        if (session == null || (observed.schema != 3 && observed.schema != 4)
                || observed.generation < 0 || observed.hash.equals(candidate))
            throw new Failure(Problem.UNSAFE);
        var body = JsonValues.object().put("generation", observed.generation).put("hash", digest(candidate))
                .put("broadcast", true).toString().getBytes(UTF_8);
        try {
            var reply = send(http, new Request(Method.PUT, URI.create(SYNC + "v3/root"),
                    "Bearer " + session, null, body, 4096));
            if (reply.status != 200) {
                if (reply.status == 412 || reply.status == 409 || reply.status == 401
                        || reply.status == 403 || reply.status == 429) success(reply);
                throw new Failure(Problem.UNCERTAIN, reply.status == 503 ? retrySeconds(reply.retryAfter) : 0);
            }
        } catch (Failure failure) {
            if (failure.problem == Problem.INCOMPLETE) throw new Failure(Problem.UNCERTAIN);
            throw failure;
        }
    }

    Root root() {
        var json = json(get("v4/root", null, 4096));
        var generation = json.path("generation");
        var schema = json.path("schemaVersion");
        if (!generation.isIntegralNumber() || !generation.canConvertToLong() || generation.longValue() < 0
                || !schema.isInt() || (schema.intValue() != 3 && schema.intValue() != 4))
            throw new Failure(Problem.UNSUPPORTED);
        return new Root(digest(json.path("hash").textValue()), generation.longValue(), schema.intValue());
    }

    byte[] blob(String name, String hash, int limit) {
        if (name == null || name.length() > 512 || name.isEmpty() || name.chars().anyMatch(c -> c < 32 || c > 126)
                || limit < 0 || limit > 32 * 1024 * 1024) throw new Failure(Problem.UNSUPPORTED);
        return get("v3/files/" + digest(hash), name, limit);
    }

    private byte[] get(String path, String name, int limit) {
        if (session == null) renew();
        for (int attempt = 0; ; attempt++) {
            var request = new Request(Method.GET, URI.create(SYNC + path), "Bearer " + session, name, null, limit);
            var response = send(http, request);
            if (response.status != 401 || attempt > 0) return success(response);
            renew();
        }
    }

    static String digest(String value) {
        if (value == null || !value.matches("[0-9a-f]{64}")) throw new Failure(Problem.UNSUPPORTED);
        return value;
    }

    static JsonNode json(byte[] bytes) {
        try {
            var data = JSON.readTree(UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
            if (!data.isObject()) throw new Failure(Problem.UNSUPPORTED);
            return data;
        } catch (IOException invalid) {
            throw new Failure(Problem.UNSUPPORTED);
        }
    }

    private static Reply send(Exchange http, Request request) {
        try {
            var reply = http.send(request);
            if (reply.bytes.length > request.limit) throw new Failure(Problem.INCOMPLETE);
            return reply;
        } catch (IOException transport) {
            // No automatic retries, even if a one-use code was consumed before a timeout.
            throw new Failure(request.method == Method.GET ? Problem.UNAVAILABLE : Problem.UNCERTAIN);
        }
    }

    private static byte[] success(Reply response) {
        if (response.status >= 200 && response.status < 300 && response.status != 206) return response.bytes;
        throw switch (response.status) {
            case 401, 403 -> new Failure(Problem.RECONNECT);
            case 404, 410, 206 -> new Failure(Problem.INCOMPLETE);
            case 409, 412 -> new Failure(Problem.STALE);
            case 429, 503 -> new Failure(Problem.RATE_LIMITED, retrySeconds(response.retryAfter));
            default -> new Failure(Problem.UNAVAILABLE);
        };
    }

    static long retrySeconds(String header) {
        long seconds = 60;
        if (header != null) {
            try {
                seconds = header.matches("[0-9]{1,10}") ? Long.parseLong(header)
                        : ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond()
                                - Instant.now().getEpochSecond();
            } catch (java.time.DateTimeException ignored) { /* Default delay. */ }
        }
        return Math.clamp(seconds, 5L, 86_400L) + ThreadLocalRandom.current().nextInt(6);
    }
}
