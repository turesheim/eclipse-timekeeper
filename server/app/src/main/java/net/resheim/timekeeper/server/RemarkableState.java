package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;

import java.util.UUID;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Private records in an existing owner transaction. Never append them to the public change stream. */
final class RemarkableState {
    private final ServerStore store;
    private final String type;
    private final UUID id;

    RemarkableState(ServerStore store, String type, UUID id) {
        this.store = store;
        this.type = type;
        this.id = id;
    }

    ObjectNode read() {
        return store.find(type, id).map(row -> (ObjectNode) row).orElseGet(() ->
                object().put("id", id.toString()).put("ownerId", store.owner()).put("version", 0));
    }

    static void match(String current, String expected) {
        if (expected == null) throw new ApiFailure(428, "PRECONDITION_REQUIRED");
        if (!expected.matches("\"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}\"")) throw ApiFailure.badRequest();
        if (!current.equals(expected)) throw new ApiFailure(412, "STALE_VERSION");
    }

    void save(ObjectNode state) {
        if (!store.owner().equals(state.path("ownerId").textValue()) || !id.toString().equals(state.path("id").textValue()))
            throw ApiFailure.conflict();
        long version = state.path("version").asLong(-1);
        if (version < 0 || version >= 9007199254740991L) throw ApiFailure.conflict();
        state.put("version", version + 1);
        if (version == 0) {
            store.update("INSERT INTO tk_resource(owner_id,entity_type,id,version,payload) VALUES(?,?,?,?,?)",
                    store.owner(), type, id, 1, state.toString());
        } else if (store.update("UPDATE tk_resource SET version=?,payload=? WHERE owner_id=? AND entity_type=? AND id=? AND version=?",
                version + 1, state.toString(), store.owner(), type, id, version) != 1) {
            throw new ApiFailure(412, "STALE_VERSION");
        }
    }
}
