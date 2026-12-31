package net.resheim.timekeeper.server;

import static net.resheim.timekeeper.server.JsonValues.*;
import static net.resheim.timekeeper.server.VaultCollection.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** A stable selection for one owner, vault collection and verified cloud account. No network or content reads. */
final class RemarkableSelection {
    static final String SCOPE = "RM_SCOPE";
    private static final Set<String> KINDS = Set.of("FOLDER", "MARKDOWN", "DAY", "WEEK", "EVENT");
    private final ServerStore store;
    private final VaultLimits limits;
    private final VaultIndex index;
    private final RemarkableConnections.Binding binding;
    private final RemarkableState row;
    private final String collection;
    private final String snapshot;
    private final VaultPath assets;
    private final ObjectNode state;
    private final boolean periodic;
    private Rules rules;

    record Rules(Set<UUID> included, Set<UUID> excluded, boolean paused) {
        Rules {
            included = Set.copyOf(included);
            excluded = Set.copyOf(excluded);
            if (!Collections.disjoint(included, excluded)) throw ApiFailure.validation();
        }

        private static Set<UUID> ids(JsonNode array) {
            var result = new HashSet<UUID>();
            for (JsonNode value : array)
                if (!result.add(ContractInputs.pathId(value.asText()))) throw ApiFailure.validation();
            return result;
        }

        static Rules read(JsonNode input) {
            return new Rules(ids(input.path("included")), ids(input.path("excluded")), input.path("paused").asBoolean());
        }

        void write(ObjectNode target) {
            var include = target.putArray("included");
            new TreeSet<>(included).forEach(id -> include.add(id.toString()));
            var exclude = target.putArray("excluded");
            new TreeSet<>(excluded).forEach(id -> exclude.add(id.toString()));
            target.put("paused", paused);
        }

        boolean selected(UUID id, boolean inherited) {
            return !excluded.contains(id) && (included.contains(id) || inherited);
        }
    }

    RemarkableSelection(ServerStore store, VaultLimits limits, RemarkableConnections.Binding binding) {
        this(store, limits, binding, false);
    }

    RemarkableSelection(ServerStore store, VaultLimits limits, RemarkableConnections.Binding binding, boolean periodic) {
        this.periodic = periodic;
        this.store = store;
        this.limits = limits;
        this.binding = binding;
        this.index = new VaultIndex(store);
        new VaultCatalog(store, limits).initialize();
        var vault = new VaultState(store, limits).get();
        collection = vault.path("importGeneration").asText(vault.path("collectionId").textValue());
        snapshot = etag(vault);
        assets = new VaultPath(new VaultSettings(store).get().path("assetsFolder").textValue());
        row = new RemarkableState(store, SCOPE, ImportLedger.identifier("remarkable-scope", binding.account(), collection));
        state = row.read();
        if (state.path("version").asLong() > 0 && (!binding.account().equals(state.path("account").textValue())
                || !collection.equals(state.path("collection").textValue()))) throw ApiFailure.conflict();
        rules = Rules.read(state);
        if (configured() && !java.util.Objects.equals(store.restoreGeneration(), state.path("restore").textValue()))
            rules = new Rules(rules.included(), rules.excluded(), true);
    }

    private String tag() {
        return etag(object().put("owner", store.owner()).put("connection", binding.generation())
                .put("restore", store.restoreGeneration()).put("scope", etag(state))
                .put("snapshot", snapshot).put("assets", assets.value()));
    }

    String collection() { return collection; }
    String snapshot() { return snapshot; }
    boolean configured() { return !rules.included().isEmpty(); }
    boolean paused() { return rules.paused(); }
    /** Older selections were saved with a promise that no files would move. Only new selections default on. */
    boolean automatic() { return state.path("automatic").asBoolean(state.path("version").asLong() == 0); }
    boolean automaticWrites() { return periodic && automatic(); }

    /** A worker also checks the particular entry. An unrelated note save must not expire every lease. */
    String fence() {
        return etag(object().put("owner", store.owner()).put("connection", binding.generation())
                .put("collection", collection)
                .put("restore", store.restoreGeneration()).put("scope", etag(state)).put("assets", assets.value()));
    }

    /** Compare saved rules across the editor and progress panel independently of changes to note contents. */
    String revision() { return hash(fence()); }

    boolean active(JsonNode entry) { return !rules.paused() && selected(entry); }

    boolean activeNote(UUID id) {
        return store.find(VaultIndex.ENTRY, id).filter(this::active).filter(entry -> !folder(entry)).isPresent();
    }

    /** A referenced raster is a dependency only. Explicitly excluded subtrees and configuration stay private. */
    boolean assetAllowed(JsonNode entry) {
        if (entry == null || rules.paused() || !Set.of("ASSET", "BINARY").contains(entry.path("kind").asText())
                || VaultSettings.configurationPath(path(entry))) return false;
        for (int depth = 0; depth <= VaultPath.MAX_DEPTH; depth++) {
            var local = id(entry);
            if (entry.path("deleted").asBoolean() || rules.excluded().contains(local)) return false;
            if (local.equals(VaultIndex.ROOT)) return true;
            entry = index.get(uuid(entry.path("parentId")));
        }
        return false;
    }

    /** Deleted entries keep their original parent IDs, even after a recursive move to the trash. */
    boolean retainedDeletion(JsonNode entry) {
        if (!entry.path("deleted").asBoolean() || !KINDS.contains(entry.path("kind").asText())
                || path(entry).beneath(assets) || VaultSettings.configurationPath(path(entry))) return false;
        for (int i = 0; i <= VaultPath.MAX_DEPTH; i++) {
            var local = id(entry);
            if (rules.excluded().contains(local) || local.equals(VaultIndex.ROOT)) return false;
            if (rules.included().contains(local)) return true;
            entry = index.get(uuid(entry.path("parentId")));
        }
        throw ApiFailure.conflict();
    }

    boolean activeForWork(JsonNode entry) {
        if (!VaultIndex.ROOT.equals(id(entry))) return active(entry);
        // The private destination is needed only while at least one live entry is selected.
        return !rules.paused() && rules.included().stream().anyMatch(id ->
                store.find(VaultIndex.ENTRY, id).filter(this::eligible).isPresent());
    }

    record Item(UUID local, UUID parent, String title, String tag, boolean folder) {
        @Override public String toString() { return "Item[]"; }
    }

    /** Include individual notes and nested opt-ins once, without scanning unselected subtrees. */
    List<Item> plan() {
        if (rules.paused()) return List.of();
        var pending = new ArrayDeque<JsonNode>();
        var seen = new HashSet<UUID>();
        var selected = new ArrayList<JsonNode>();
        for (var root : rules.included()) store.find(VaultIndex.ENTRY, root).filter(this::eligible).ifPresent(pending::add);
        while (!pending.isEmpty()) {
            var entry = pending.removeFirst();
            if (!seen.add(id(entry))) continue;
            selected.add(entry);
            if (folder(entry)) {
                for (var child : index.children(id(entry)))
                    if (eligible(child) && !rules.excluded().contains(id(child))) pending.addLast(child);
            }
        }
        if (selected.isEmpty()) return List.of();
        selected.sort(Comparator.<JsonNode>comparingInt(entry -> path(entry).segments().size())
                .thenComparing(entry -> path(entry).key()));
        var items = new ArrayList<Item>();
        var root = index.get(VaultIndex.ROOT);
        items.add(new Item(VaultIndex.ROOT, null, "Dagsverk", etag(root), true));
        for (var entry : selected) {
            UUID parent = uuid(entry.get("parentId"));
            String name = path(entry).name();
            if (!folder(entry)) name = NoteTitles.filenameTitle(name);
            items.add(new Item(id(entry), seen.contains(parent) ? parent : VaultIndex.ROOT, name, etag(entry), folder(entry)));
        }
        return List.copyOf(items);
    }

    private boolean eligible(JsonNode entry) {
        if (entry == null || entry.path("deleted").asBoolean() || !KINDS.contains(entry.path("kind").asText()))
            return false;
        var path = path(entry);
        return !path.isRoot() && !VaultSettings.configurationPath(path) && !path.beneath(assets);
    }

    private ObjectNode entry(UUID id) {
        var entry = store.find(VaultIndex.ENTRY, id).orElse(null);
        if (!eligible(entry)) throw ApiFailure.notFound();
        return (ObjectNode) entry;
    }

    /** The closest explicit rule wins. Walk by identity, never by title or string prefix. */
    private List<ObjectNode> trail(UUID directory) {
        var parents = new ArrayList<ObjectNode>();
        while (!directory.equals(VaultIndex.ROOT)) {
            var ancestor = entry(directory);
            if (!folder(ancestor)) throw ApiFailure.notFound();
            if (parents.size() >= VaultPath.MAX_DEPTH) throw ApiFailure.conflict();
            parents.add(ancestor);
            directory = uuid(ancestor.path("parentId"));
        }
        Collections.reverse(parents);
        return parents;
    }

    boolean selected(JsonNode entry) {
        if (!eligible(entry)) return false;
        boolean selected = false;
        for (var parent : trail(uuid(entry.path("parentId")))) selected = rules.selected(id(parent), selected);
        return rules.selected(id(entry), selected);
    }

    private ObjectNode describe(JsonNode entry, boolean inherited) {
        return object().put("id", id(entry).toString()).put("name", path(entry).name())
                .put("kind", entry.path("kind").textValue()).put("inherited", inherited)
                .put("selected", rules.selected(id(entry), inherited));
    }

    ApiReplies page(String match, UUID parent, UUID focus, int offset, int limit) {
        if (focus != null && (parent != null || offset != 0)) throw ApiFailure.validation();
        String current = tag();
        if (offset > 0 || match != null) RemarkableState.match(current, match);
        var result = object().put("automaticAvailable", periodic).put("automaticWrites", automaticWrites())
                .put("selectionRevision", revision());
        rules.write(result);
        var ancestors = result.putArray("ancestors");
        var items = result.putArray("items");
        var leaf = focus == null ? null : entry(focus);
        UUID directory = leaf != null ? uuid(leaf.path("parentId")) : parent == null ? VaultIndex.ROOT : parent;
        boolean inherited = false;
        for (var ancestor : trail(directory)) {
            ancestors.add(describe(ancestor, inherited));
            inherited = rules.selected(id(ancestor), inherited);
        }
        if (leaf != null) {
            items.add(describe(leaf, inherited));
        } else {
            var children = index.children(directory).stream().filter(this::eligible).toList();
            if (offset > children.size()) throw ApiFailure.validation();
            int end = (int) Math.min(children.size(), (long) offset + limit);
            for (var child : children.subList(offset, end)) items.add(describe(child, inherited));
            if (end < children.size()) result.put("nextOffset", end);
        }
        return new ApiReplies(200, result, current, null);
    }

    /** Keep a resolved note out of a recursive selection, including after a subsequent move. */
    void exclude(UUID local) {
        entry(local);
        var include = new HashSet<>(rules.included);
        var exclude = new HashSet<>(rules.excluded);
        include.remove(local);
        exclude.add(local);
        if (exclude.size() > 2048) throw ApiFailure.conflict();
        var input = object();
        new Rules(include, exclude, rules.paused).write(input);
        save(tag(), input);
    }

    /** Add just this note, restoring inheritance when its folder already covers it. */
    ApiReplies includeNote(String match, UUID local) {
        RemarkableState.match(tag(), match);
        var leaf = entry(local);
        if (folder(leaf)) throw ApiFailure.validation();
        if (rules.paused() || selected(leaf)) throw ApiFailure.conflict();
        var include = new HashSet<>(rules.included);
        var exclude = new HashSet<>(rules.excluded);
        exclude.remove(local);
        var parent = index.get(uuid(leaf.path("parentId")));
        if (!selected(parent)) include.add(local);
        if (include.size() > 2048) throw ApiFailure.conflict();
        replace(new Rules(include, exclude, false), automaticWrites());
        return page(null, null, local, 0, 1);
    }

    ApiReplies save(String match, JsonNode input) {
        RemarkableState.match(tag(), match);
        var next = Rules.read(input);
        // A tombstone may keep a prior rule for recovery. No new rule may target a hidden or missing ID.
        for (UUID id : next.included) if (!rules.included.contains(id)) entry(id);
        for (UUID id : next.excluded) if (!rules.excluded.contains(id)) entry(id);
        // A client can change its rules without granting a new recurring authorization.
        if (!next.equals(rules) || input.has("automatic"))
            replace(next, input.path("automatic").asBoolean(state.path("automatic").asBoolean(false)));
        return page(null, null, null, 0, limits.pageSize());
    }

    private void replace(Rules next, boolean automatic) {
        if (!next.equals(rules) || automatic != automatic()) {
            next.write(state);
            state.put("automatic", automatic).put("account", binding.account()).put("collection", collection)
                    .put("restore", store.restoreGeneration())
                    .put("modifiedAt", store.now().toString());
            row.save(state);
            RemarkableSchedule.cancel(store);
            rules = next;
        }
    }
}
