package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.JsonValues.*;
import static net.resheim.timekeeper.server.RemarkableCloud.*;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Private owner state. Network calls run between begin and finish, outside both transactions. */
final class RemarkableConnections {
    static final String AUTH = "RM_AUTH";
    static final UUID ID = UUID.fromString("00000000-0000-0000-0000-000000000470");
    private static final SecureRandom RANDOM = new SecureRandom();
    private final ServerStore store;
    private final SecretKeySpec key;

    record Claim(String owner, String restore, String operation, Device device) {
        @Override public String toString() { return "Claim[]"; }
    }

    RemarkableConnections(ServerStore store, Optional<String> configured) {
        this.store = store;
        this.key = configured.map(RemarkableConnections::key).orElse(null);
    }

    private static SecretKeySpec key(String encoded) {
        try {
            byte[] bytes = Base64.getDecoder().decode(encoded);
            return bytes.length == 32 ? new SecretKeySpec(bytes, "AES") : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private ObjectNode state() {
        return store.find(AUTH, ID).map(row -> (ObjectNode) row).orElseGet(() ->
                object().put("id", ID.toString()).put("ownerId", store.owner()).put("version", 0));
    }

    private void save(ObjectNode state) {
        long version = state.path("version").asLong();
        state.put("version", version + 1);
        if (version == 0) {
            store.update("INSERT INTO tk_resource(owner_id,entity_type,id,version,payload) VALUES(?,?,?,?,?)",
                    store.owner(), AUTH, ID, 1, state.toString());
        } else if (store.update("UPDATE tk_resource SET version=?, payload=? WHERE owner_id=? AND entity_type=? AND id=? AND version=?",
                version + 1, state.toString(), store.owner(), AUTH, ID, version) != 1) throw stale();
    }

    private String tag(JsonNode state) {
        return etag(object().put("owner", store.owner()).put("restore", store.restoreGeneration())
                .put("enabled", key != null).put("busy", busy(state)).put("version", state.path("version").asLong()));
    }

    private boolean busy(JsonNode state) {
        return state.hasNonNull("until") && Instant.parse(state.path("until").asText()).isAfter(store.now());
    }

    ApiReplies status() { return status(state()); }

    private ApiReplies status(ObjectNode state) {
        boolean paired = state.hasNonNull("credential");
        boolean reconnect = paired && (state.path("reconnect").asBoolean()
                || !Objects.equals(store.restoreGeneration(), state.path("restore").textValue()));
        if (paired && key != null && !reconnect) {
            try {
                open(state);
            } catch (ApiFailure unreadable) {
                reconnect = true;
            }
        }
        var visible = object().put("available", key != null).put("paired", paired)
                .put("reconnect", reconnect).put("busy", busy(state)).put("automaticWrites", false);
        for (String field : new String[] {"lastCheck", "itemCount", "schemaVersion", "problem"})
            visible.set(field, state.get(field));
        return new ApiReplies(200, visible, tag(state), null);
    }

    Claim begin(String match, boolean pairing) {
        var state = state();
        VaultCollection.match(tag(state), match);
        if (key == null) throw new ApiFailure(503, "REMARKABLE_DISABLED");
        if (busy(state)) throw new ApiFailure(409, "REMARKABLE_BUSY");
        if (state.hasNonNull("retryAt") && Instant.parse(state.path("retryAt").asText()).isAfter(store.now()))
            throw new ApiFailure(429, "REMARKABLE_RATE_LIMITED");
        Device credential = pairing ? null : open(state);
        String operation = UUID.randomUUID().toString();
        state.put("operation", operation).put("until", store.now().plusSeconds(240).toString());
        save(state);
        return new Claim(store.owner(), store.restoreGeneration(), operation, credential);
    }

    ApiReplies paired(Claim claim, Device device) {
        var state = claimed(claim);
        if (claim.device != null) throw stale();
        // Every successful registration fences old workers, even for the same remote account.
        state.put("generation", UUID.randomUUID().toString()).put("device", device.id().toString())
                .put("account", device.account()).put("restore", store.restoreGeneration());
        state.put("credential", encrypt(state, device.token())).put("reconnect", false);
        state.remove(java.util.List.of("lastCheck", "itemCount", "schemaVersion"));
        save(state);
        return status(state);
    }

    ApiReplies checked(Claim claim, RemarkableLibrary library) {
        var state = claimed(claim);
        if (claim.device == null || !state.path("account").asText().equals(library.account())) throw stale();
        state.put("lastCheck", store.now().toString()).put("itemCount", library.ids().size())
                .put("schemaVersion", library.root().schema()).put("reconnect", false);
        save(state);
        return status(state);
    }

    void failed(Claim claim, Failure failure) {
        var state = claimed(claim);
        state.put("problem", failure.problem.name());
        if (claim.device != null && failure.problem == Problem.RECONNECT) state.put("reconnect", true);
        if (failure.retrySeconds > 0) state.put("retryAt", store.now().plusSeconds(failure.retrySeconds).toString());
        save(state);
    }

    private ObjectNode claimed(Claim claim) {
        var state = state();
        if (!store.owner().equals(claim.owner) || !Objects.equals(store.restoreGeneration(), claim.restore)
                || !state.path("operation").asText().equals(claim.operation) || !busy(state)) throw stale();
        state.remove(java.util.List.of("operation", "until", "problem", "retryAt"));
        return state;
    }

    ApiReplies disconnect(String match) {
        var state = state();
        VaultCollection.match(tag(state), match);
        // Retain the version even after forgetting the credential so a pre-disconnect ETag cannot recur.
        var cleared = object().put("id", ID.toString()).put("ownerId", store.owner())
                .put("version", state.path("version").asLong());
        save(cleared);
        return status(cleared);
    }

    private Cipher cipher(int mode, JsonNode state, byte[] nonce) throws GeneralSecurityException {
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(array().add(AUTH).add(store.owner()).add(store.restoreGeneration())
                .add(state.path("account")).add(state.path("device")).add(state.path("generation"))
                .toString().getBytes(UTF_8));
        return cipher;
    }

    private String encrypt(ObjectNode state, String token) {
        byte[] nonce = new byte[12];
        RANDOM.nextBytes(nonce);
        try {
            byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, state, nonce).doFinal(token.getBytes(UTF_8));
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(nonce.length + encrypted.length)
                    .put(nonce).put(encrypted).array());
        } catch (GeneralSecurityException invalid) {
            throw new ApiFailure(503, "REMARKABLE_DISABLED");
        }
    }

    private Device open(JsonNode state) {
        if (!state.hasNonNull("credential")) throw new ApiFailure(409, "REMARKABLE_NOT_PAIRED");
        try {
            byte[] sealed = Base64.getDecoder().decode(state.path("credential").asText());
            if (sealed.length < 28) throw new IllegalArgumentException();
            byte[] nonce = java.util.Arrays.copyOf(sealed, 12);
            byte[] plain = cipher(Cipher.DECRYPT_MODE, state, nonce).doFinal(sealed, 12, sealed.length - 12);
            return new Device(UUID.fromString(state.path("device").asText()), state.path("account").asText(),
                    new String(plain, UTF_8));
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            throw new ApiFailure(409, "REMARKABLE_RECONNECT");
        }
    }

    private static ApiFailure stale() { return new ApiFailure(412, "STALE_VERSION"); }
}
