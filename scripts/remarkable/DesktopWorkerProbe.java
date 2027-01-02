package net.resheim.timekeeper.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.resheim.timekeeper.server.CloudProbe.check;
import static net.resheim.timekeeper.server.RemarkableCloud.*;
import static net.resheim.timekeeper.server.RemarkablePublication.*;

import java.awt.Rectangle;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.NetworkInterface;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import javax.imageio.ImageIO;

import com.fasterxml.jackson.databind.JsonNode;

/** Exercise the selection saved by Desktop. The PostgreSQL application remains open during worker passes. */
public final class DesktopWorkerProbe {
    private static final String OWNER = "owner-a";
    private static final String URL = WorkerProbe.POSTGRES ? WorkerProbe.POSTGRES_URL : "jdbc:h2:file:/tmp/test;IFEXISTS=TRUE;USER=sa";
    private static final VaultPath FOLDER = new VaultPath("Studio");
    private static final UUID MIXED = UUID.fromString("8d781595-c810-416c-9185-41e3b5502d6e");
    private static final String OPEN = "# Fieldwork\n\n- [ ] Check field notes\n- [ ] Send report\n";
    private static final String RETURN = "Return to base\nCheck supplies\n";
    // Dagsverk, Studio, Research, Journal and Meetings, plus Workshop, Checklist, day, week and event.
    private static final int PUBLISHED = 10;
    private static final int LIBRARY = 2 + PUBLISHED + 1; // Original fixtures and the peer's mixed notebook.

    private static RemarkableSource.Identity identity(RemarkableInventory inventory, JsonNode note) {
        var local = UUID.fromString(note.path("id").asText());
        return new RemarkableSource.Identity(OWNER, local, inventory.known().get(local).remote());
    }

    /** Change native text on a second device, checking that the event metadata stayed in Dagsverk. */
    private static void editJournal(RemarkableInventory published, RemarkableCloud peer, JsonNode notes) throws Exception {
        var books = new HashSet<UUID>();
        for (var note : notes) {
            var id = identity(published, note);
            check(books.add(id.notebook()), "Two journal entries share a notebook");
            var library = RemarkableLibrary.open(peer);
            var book = library.download(id.notebook(), library.metadata(id.notebook()).revision());
            var body = note.path("original").asText();
            var visible = RemarkableText.read(book).initialSource(id).orElseThrow();
            String expected = body.startsWith("# ") ? body.substring(2) : body;
            check(Arrays.equals(visible, expected.replace("\r\n", "\n").getBytes(UTF_8)), "Unexpected journal projection");
            var header = note.path("frontmatter").asText("");
            WorkerProbe.peerEdit(peer, id, header + body, header + note.path("peer").asText());
        }
        check(books.size() == 3, "Missing daily, weekly or event notebook");
    }

    private static void verifyJournal(RemarkableInventory before, RemarkableInventory after, RemarkableLibrary library,
            JsonNode notes, Set<String> changed) throws Exception {
        for (var note : notes) {
            var id = identity(before, note);
            check(id.equals(identity(after, note)), "Journal notebook was replaced");
            var book = library.download(id.notebook(), library.metadata(id.notebook()).revision());
            var merged = note.path("frontmatter").asText("") + note.path("merged").asText();
            RemarkableText.read(book).bind(id, merged.getBytes(UTF_8));
            if (note.has("local")) changed.add(id.notebook().toString());
        }
        System.out.println("PASS separate daily, weekly and event notebooks with independent edits");
    }

    /** Claim the controlled pass before the running PostgreSQL server can pick up its request. */
    private static void pass(ServerStore store, VaultLimits limits, RemarkableConnections.Binding binding,
            RemarkableSchedule schedule) {
        var job = store.transaction(OWNER, () -> {
            schedule.request(binding, new RemarkableSelection(store, limits, binding));
            return schedule.claim(OWNER).orElseThrow();
        });
        schedule.execute(job);
    }

    private static void reconcile(ServerStore store, VaultLimits limits, RemarkableConnections.Binding binding,
            RemarkableSchedule schedule) {
        for (int attempt = 0; attempt < 2; attempt++) pass(store, limits, binding, schedule);
    }

    private static void layout(ServerStore store, VaultLimits limits, RemarkableConnections.Binding binding,
            RemarkableSchedule schedule, RemarkableWork work, RemarkableCloud peer) throws Exception {
        var from = RemarkableLibrary.open(peer);
        var vault = new VaultCollection(store, limits);
        var route = FOLDER.resolve("Route.png");
        var path = FOLDER.resolve("Route.md");
        var original = RemarkableDiagram.render("```mermaid\nflowchart LR\nA[Camp] --> B[Lake]\n```").getFirst();
        var resized = RemarkableDiagram.render("```mermaid\nflowchart LR\nA[Camp] --> B[Lake] --> C[Summit]\n```").getFirst();
        check(original.width() != resized.width(), "Expected a resized image");
        var note = store.transaction(OWNER, () -> {
            vault.put(route, null, true, original.png());
            return VaultCollection.id(vault.put(path, null, true,
                    "# Inspection route\n\n![Route](Route.png)".getBytes(UTF_8)));
        });
        reconcile(store, limits, binding, schedule);
        var accepted = RemarkableLibrary.open(peer);
        var remote = work.plan(OWNER).known().get(note).remote();
        var book = accepted.download(remote, accepted.metadata(remote).revision());
        var placement = book.pages().get(1).placements().getFirst();
        check(accepted.root().generation() == from.root().generation() + 1
                && accepted.entries().size() == from.entries().size() + 1
                && accepted.entries().entrySet().containsAll(from.entries().entrySet())
                && book.member(placement.member()).equals(java.nio.ByteBuffer.wrap(original.png())),
                "Unexpected route publication");
        String inserted = "# Inspection route\nCheck the trail\n\n![Route](Route.png)";
        store.transaction(OWNER, () -> vault.put(path, vault.tag(vault.get(path)), false, inserted.getBytes(UTF_8)));
        reconcile(store, limits, binding, schedule);
        var shifted = RemarkableLibrary.open(peer);
        var latest = shifted.download(remote, shifted.metadata(remote).revision());
        var identity = new RemarkableSource.Identity(OWNER, note, remote);
        RemarkableText.read(latest).bind(identity, inserted.getBytes(UTF_8));
        check(shifted.root().generation() == accepted.root().generation() + 1
                && latest.pages().get(1).equals(book.pages().get(1))
                && latest.member(placement.member()).equals(book.member(placement.member())), "Route graphic moved");
        var appended = (inserted + "\n\nRecord the water level.").getBytes(UTF_8);
        store.transaction(OWNER, () -> vault.put(path, vault.tag(vault.get(path)), false, appended));
        reconcile(store, limits, binding, schedule);
        var extended = RemarkableLibrary.open(peer);
        var next = extended.download(remote, extended.metadata(remote).revision());
        check(extended.root().generation() == shifted.root().generation() + 1
                && next.pages().equals(latest.pages()) && next.memberNames().equals(latest.memberNames()),
                "Expected one append before the mapped Route graphic");
        RemarkableText.read(next).bind(identity, appended);
        for (var name : latest.memberNames())
            if (!name.equals(remote + "/" + latest.pages().getFirst().id() + ".rm"))
                check(next.member(name).equals(latest.member(name)), "Append changed another native member");
        System.out.println("PASS appended prose before a linked picture without changing its placement or publishing twice");
        store.transaction(OWNER, () -> vault.put(route, vault.tag(vault.get(route)), false, resized.png()));
        reconcile(store, limits, binding, schedule);
        var held = work.plan(OWNER).known().get(note);
        check(held.conflict() && "LAYOUT".equals(held.problem()) && extended.root().equals(peer.root()),
                "Resized image did not preserve both inputs");
        System.out.println("PASS image placement retained and layout conflict ready for Desktop");
    }

    private static final String TRIP = "# Fieldwork\n\nTake the map.\n\n"
            + "* [ ] Check the route.![[Field kit/Schedule.png|200]]\n* [x] Pack the **blue** bag.\n"
            + "* [ ] Ask _Ada_ about ==weather==.\n\n![Trail route](Trail%20route.drawio.png)\n";
    private static final String TRIP_RETURNED = TRIP.replace("[ ] Check", "[x] Check");
    private static final String TRIP_UPDATED = TRIP_RETURNED.replace("Take the map.", "Take the **compass** and the map.");
    private static final String TRIP_PREFIXED = TRIP_UPDATED.replace("**compass**", "**brass compass**");
    private static final String TRIP_EXTENDED = TRIP_PREFIXED.replace("compass**", "compass case**");
    // Each round must start with the result of the preceding sync or decision.
    private record TripEdits(String common, String local, String peer, String result) {}
    private static final String TRIP_MEETING = TRIP_EXTENDED.replace("the map.", "the map. **Meet\\:** Noon.");
    private static final String TRIP_LAKE = TRIP_MEETING.replace("Fieldwork", "Lake survey").replace("the map.", "the pass.");
    private static final String TRIP_BAY = TRIP_EXTENDED.replace("Fieldwork", "Bay survey").replace("the map.", "the bag.");
    private static final String TRIP_DUSK = TRIP_MEETING.replace("Fieldwork", "Coast survey").replace("Noon.", "Dusk.");
    private static final String TRIP_CLEAN = TRIP_DUSK.replace("\\:", ":");
    private static final String TRIP_HILL = TRIP_CLEAN.replace("Coast survey", "Hill survey");
    private static final String TRIP_SHARED = TRIP_HILL.replace("the map.", "the key.");
    private static final Map<String, TripEdits> TRIP_EDITS = Map.of(
            "local", new TripEdits(TRIP_EXTENDED, TRIP_LAKE, TRIP_BAY, TRIP_LAKE),
            "cloud", new TripEdits(TRIP_LAKE, TRIP_BAY, TRIP_MEETING, TRIP_MEETING),
            "spelling", new TripEdits(TRIP_MEETING, TRIP_MEETING.replace("\\:", ":"), TRIP_DUSK, TRIP_CLEAN),
            "merge", new TripEdits(TRIP_CLEAN, TRIP_CLEAN.replace("Coast survey", "Lake survey").replace("the map.", "the key."),
                    TRIP_HILL.replace("the map.", "the lamp."), TRIP_SHARED));
    // The hidden separator stays with the original "Take the" paragraph when a peer inserts above it.
    private static final String TRIP_SHIFTED = TRIP_SHARED.replace("\n\nTake the", "\nAt dawn.\n\nTake the");
    private static final Path PREVIOUS_TRIP = Path.of("/tmp/previous-notebook");
    private static final Path TRIP_LIBRARY = Path.of("/tmp/trip-library.json");
    private static final Path TRAIL_LIBRARY = Path.of("/tmp/trail-library.json");
    private static final Path DIAGRAM_LIBRARY = Path.of("/tmp/diagram-library.json");
    private static final Path HELD_DIAGRAM = Path.of("/tmp/diagrams-held.rmdoc");
    private static final Path HELD_LIBRARY = Path.of("/tmp/held-library.json");
    private static final Path INLINE_LIBRARY = Path.of("/tmp/inline-library.json");

    private static void rememberLibrary(RemarkableLibrary cloud, String folder, Path destination) throws IOException {
        var snapshot = JsonValues.object().put("generation", cloud.root().generation()).put("folder", folder);
        var prior = snapshot.putObject("entries");
        cloud.entries().forEach((name, entry) -> prior.put(name, entry.hash()));
        Files.write(destination, JsonValues.MAPPER.writeValueAsBytes(snapshot));
    }

    private static UUID onlyNewNotebook(RemarkableLibrary cloud, Path snapshot, int writes) throws IOException {
        var before = JsonValues.MAPPER.readTree(snapshot.toFile());
        var entries = before.path("entries");
        entries.properties().forEach(entry -> check(cloud.entries().get(entry.getKey()).hash().equals(entry.getValue().asText()),
                "Sync changed another library entry"));
        var added = cloud.ids().stream().filter(id -> !entries.has(id.toString())).toList();
        check(added.size() == 1 && cloud.root().generation() == before.path("generation").asLong() + writes,
                "Unexpected publication or echo");
        var doc = added.getFirst();
        check(cloud.metadata(doc).parent().equals(before.path("folder").asText()), "Notebook outside the original folder");
        return doc;
    }

    private static void trail(RemarkableCloud peer, RemarkableLibrary cloud, boolean sent) throws Exception {
        var doc = onlyNewNotebook(cloud, TRAIL_LIBRARY, sent ? 1 : 2);
        var metadata = cloud.metadata(doc);
        var local = UUID.fromString(Files.readString(Path.of("/tmp/trail-id")));
        var note = new RemarkableSource.Identity("owner-c", local, doc);
        var book = cloud.download(doc, metadata.revision());
        check(book.pages().size() == 1, "Expected one scrolling text page");
        String original = FigureProbe.trailSource();
        String checked = original.replace("[ ] Point 07.1.", "[x] Point 07.1.");
        var text = RemarkableText.read(book);
        var map = text.bind(note, (sent ? original : checked).getBytes(UTF_8));
        check(map.paragraphs().stream().filter(span -> text.style(span.anchor()) == RemarkableMarkup.CHECKED).count()
                == (sent ? 13 : 14), "Wrong number of native checkmarks");
        if (sent) WorkerProbe.peerEdit(peer, note, original, checked);
        else {
            rememberLibrary(cloud, metadata.parent(), DIAGRAM_LIBRARY);
            Files.writeString(Path.of("/tmp/diagrams.md"), DiagramProbe.SOURCE);
        }
        System.out.println(sent ? "PASS peer read every paragraph on one native page and checked a task in section 7"
                : "PASS peer still has the long note and the new checkmark with no echo");
    }

    private static void diagrams(RemarkableLibrary cloud, boolean sent) throws Exception {
        var doc = onlyNewNotebook(cloud, DIAGRAM_LIBRARY, sent ? 1 : 2);
        var version = cloud.metadata(doc).revision();
        var local = UUID.fromString(Files.readString(Path.of("/tmp/diagrams-id")));
        var book = cloud.download(doc, version);
        var identity = new RemarkableSource.Identity("owner-c", local, doc);
        RemarkableText.read(book).bind(identity, DiagramProbe.SOURCE.getBytes(UTF_8));
        check(book.pages().size() == 5, "Missing diagram pages");
        if (sent) {
            var annotated = DiagramProbe.annotate(book, book, Path.of("/desktop-fixture"), "added");
            var target = new Target(identity.owner(), cloud.account(), local, doc, UUID.randomUUID(), cloud.root(), version);
            notebook(cloud, target, annotated).orElseThrow().send(new CloudProbe.Lease(target));
        } else {
            for (int i = 1; i < 5; i++)
                check(book.pages().get(i).strokeRecords() == (i % 2 == 0 ? 1 : 0), "Changed diagram annotations");
            Files.write(HELD_DIAGRAM, RemarkableReview.bytes(book.original()));
            rememberLibrary(cloud, cloud.metadata(doc).parent(), HELD_LIBRARY);
            System.out.println("PASS diagram review kept both annotated copies and the original source in the cloud");
        }
    }

    /** Compare the peer download with the held notebook, including every image and pen record. */
    private static void resolvedDiagrams(RemarkableLibrary cloud) throws Exception {
        var before = JsonValues.MAPPER.readTree(HELD_LIBRARY.toFile());
        var entries = before.path("entries");
        var held = RemarkableNotebook.read(HELD_DIAGRAM);
        var doc = held.document();
        check(cloud.root().generation() == before.path("generation").asLong() + 1
                && entries.size() == cloud.entries().size(), "Expected a single publication with no extra notebook");
        cloud.entries().forEach((name, entry) -> check(name.equals(doc.toString())
                || entry.hash().equals(entries.path(name).textValue()), "Diagram resolution touched another entry"));
        var metadata = cloud.metadata(doc);
        check(metadata.parent().equals(before.path("folder").textValue()) && !metadata.deleted(), "Moved held notebook");
        var book = cloud.download(doc, metadata.revision());
        var local = UUID.fromString(Files.readString(Path.of("/tmp/diagrams-id")));
        var identity = new RemarkableSource.Identity("owner-c", local, doc);
        RemarkableText.read(book).bind(identity, DiagramProbe.SOURCE.replace("Last stop", "Harbour stop").getBytes(UTF_8));
        check(held.pages().stream().map(RemarkableNotebook.Page::id).toList()
                .equals(book.pages().stream().map(RemarkableNotebook.Page::id).toList()), "Changed diagram page order");
        var body = doc + "/" + held.pages().getFirst().id() + ".rm";
        check(held.memberNames().equals(book.memberNames()), "Changed diagram notebook members");
        for (var name : held.memberNames())
            if (name.startsWith(doc + "/") && !name.equals(body))
                check(held.member(name).equals(book.member(name)), "Changed graphic or pen record");
        System.out.println("PASS peer read the new prose once with all diagram pages and ink unchanged");
    }

    private static void inlineGuide(RemarkableLibrary cloud, String stage) throws Exception {
        boolean send = stage.equals("inline-send"), detach = stage.equals("inline-detach");
        boolean edited = detach || stage.equals("inline-accepted");
        var original = RemarkableNotebook.read(Path.of("/desktop-fixture", edited ? "inline-detached.rmdoc" : "inline.rmdoc"));
        var doc = original.document();
        var metadata = doc + ".metadata";
        if (!send) check(doc.equals(onlyNewNotebook(cloud, INLINE_LIBRARY, edited && !detach ? 2 : 1)), "Guide was replaced");
        if (send || detach) {
            var folder = send ? onlyNewNotebook(cloud, HELD_LIBRARY, 1) : UUID.fromString(cloud.metadata(doc).parent());
            check("Landing".equals(cloud.metadata(folder).name()), "Unexpected destination folder");
            if (send) rememberLibrary(cloud, folder.toString(), INLINE_LIBRARY);
            var files = new LinkedHashMap<String, byte[]>();
            for (var name : original.memberNames()) files.put(name, RemarkableReview.bytes(original.member(name)));
            var header = (com.fasterxml.jackson.databind.node.ObjectNode) JsonValues.MAPPER.readTree(files.get(metadata));
            header.put("parent", folder.toString());
            files.put(metadata, JsonValues.MAPPER.writeValueAsBytes(header));
            var book = RemarkableNotebook.assemble(files);
            var local = UUID.randomUUID();
            var identity = new RemarkableSource.Identity("owner-c", local, doc);
            var text = RemarkableText.read(book).importedSource(identity).orElseThrow();
            var panels = RemarkablePanels.render(book);
            var links = panels.links();
            check(book.pages().size() == 1 && links.size() == 4, "Expected four panels on a single page");
            for (int index = 0; index < links.size(); index++) {
                var link = links.get(index);
                check(link.anchored() && link.images() == 1 && link.strokes() == (index == 1 ? 1 : 0),
                        "Expected the arrow on the flowchart alone");
            }
            if (send) Files.write(Path.of("/tmp/inline-note.md"), panels.append(text));
            var target = new Target(identity.owner(), cloud.account(), local, doc, UUID.randomUUID(), cloud.root(),
                    send ? null : cloud.metadata(doc).revision());
            notebook(cloud, target, book).orElseThrow().send(new CloudProbe.Lease(target));
            System.out.println(send ? "PASS peer sent one scrolling notebook with four anchored images and one arrow"
                    : "PASS peer removed only the blank paragraph under the flowchart and pen arrow");
        } else {
            var saved = cloud.download(doc, cloud.metadata(doc).revision());
            check(saved.memberNames().equals(original.memberNames()), "Changed file list");
            for (var name : original.memberNames())
                if (!name.equals(metadata)) check(saved.member(name).equals(original.member(name)), "Changed guide data");
            // Include the new guide and its folder in the next check for unrelated writes.
            rememberLibrary(cloud, JsonValues.MAPPER.readTree(HELD_LIBRARY.toFile()).path("folder").textValue(), HELD_LIBRARY);
            System.out.println(edited ? "PASS peer confirmed the accepted edit and original ink without an upload"
                    : "PASS one incoming guide with unchanged text, image placements and ink and no echo");
        }
    }

    private static void tripFiles() throws IOException {
        var notes = JsonValues.object().put("original", TRIP).put("returned", TRIP_RETURNED).put("updated", TRIP_UPDATED)
                .put("prefixed", TRIP_PREFIXED).put("extended", TRIP_EXTENDED)
                .put("shared", TRIP_SHARED).put("shifted", TRIP_SHIFTED);
        notes.set("edits", JsonValues.MAPPER.valueToTree(TRIP_EDITS));
        Files.write(Path.of("/tmp/trip.json"), JsonValues.MAPPER.writeValueAsBytes(notes));
        String table = "| Day | Distance | Temperature |\n| --- | ---: | ---: |\n"
                + "| Monday | 8 km | 12 °C |\n| Tuesday | 5 km | 9 °C |\n";
        var graphics = RemarkableDiagram.render(table + "\n```mermaid\nflowchart LR\nA[Measure] --> B[Check] --> C[Publish]\n```");
        check(graphics.size() == 2, "Missing trip pictures");
        Files.write(Path.of("/tmp/schedule.png"), graphics.getFirst().png());
        Files.write(Path.of("/tmp/longer.png"), RemarkableDiagram.render(table.replace("8 km", "9 km")).getFirst().png());
        Files.write(Path.of("/tmp/route.png"), graphics.getLast().png());
    }

    private static String checkTrip(RemarkableNotebook book, RemarkableSource.Identity note, String expectedSource)
            throws IOException {
        var text = RemarkableText.read(book);
        var map = text.bind(note, expectedSource.getBytes(UTF_8));
        check(map.paragraphs().size() == 7, "Extra paragraphs around the heading, task list or picture");
        boolean sent = expectedSource.equals(TRIP);
        check(text.style(map.spans().getFirst().anchor()) == RemarkableMarkup.HEADING
                && text.style(map.spans().get(4).anchor()) == (sent ? RemarkableMarkup.OPEN : RemarkableMarkup.CHECKED)
                && text.style(map.spans().get(5).anchor()) == RemarkableMarkup.CHECKED, "Missing native task or heading");
        if (!sent) {
            String phrase = expectedSource.lines().skip(2).findFirst().orElseThrow().replace("**", "").replace("\\:", ":");
            check(new String(text.initialSource(note).orElseThrow(), UTF_8).contains("\n" + phrase + "\n"),
                    "Markdown delimiters appeared in native text");
            check(text.hasInlineStyle(map.spans().get(2).anchor()), "Missing emphasis added in Desktop");
        }
        check(book.pages().size() == 3, "Expected a typed page and both picture pages");
        var assets = new StringBuilder(book.pages().getFirst().id().toString());
        for (int i = 1; i <= 2; i++) {
            var page = book.pages().get(i);
            check(page.placements().size() == 1, "Missing native picture");
            var member = page.placements().getFirst().member();
            byte[] expected = Files.readAllBytes(Path.of(i == 1 ? "/tmp/schedule.png" : "/tmp/route.png"));
            check(ByteBuffer.wrap(expected).equals(book.member(member)), "Different picture or page order");
            assets.append('/').append(page.id()).append('/').append(member);
        }
        return assets.toString();
    }

    /** Only the text presentation and the new schedule page should change during the upgrade. */
    private static String originalTrip(RemarkableSource.Identity note, UUID folder, RemarkableNotebook book)
            throws IOException {
        var map = RemarkableText.read(book).bind(note, TRIP.getBytes(UTF_8));
        // The three source separators have no native IDs after the formatting refresh.
        var anchors = java.util.stream.IntStream.of(0, 2, 4, 5, 6, 8, 9)
                .mapToObj(row -> map.spans().get(row).anchor()).toList();
        check(anchors.stream().noneMatch(java.util.Objects::isNull), "A real paragraph lost its anchor");
        var route = book.pages().getLast();
        check(route.placements().size() == 1, "Missing original placement");
        var png = route.placements().getFirst().member();
        check(book.member(png).equals(ByteBuffer.wrap(Files.readAllBytes(Path.of("/tmp/route.png")))),
                "Changed original route image");
        var scene = book.member(book.document() + "/" + route.id() + ".rm");
        return note.entry() + "/" + folder + "/" + book.document() + "/" + anchors + "/" + route.id()
                + "/" + png + "/" + JournalMarkdown.hash(RemarkableReview.bytes(scene));
    }

    /** Inspect the old upload independently, before the new server opens the database. */
    private static void previousTrip(RemarkableLibrary cloud, JsonNode entries) throws IOException {
        var added = cloud.ids().stream().filter(id -> !entries.has(id.toString())).map(cloud::metadata).toList();
        check(added.size() == 2, "Expected two new items in the previous library");
        var document = added.stream().filter(item -> item.type().equals("DocumentType")).findFirst().orElseThrow();
        var folder = added.stream().filter(item -> item.type().equals("CollectionType")).findFirst().orElseThrow();
        check(folder.name().equals("Dagsverk") && document.parent().equals(folder.id().toString()),
                "Original notebook outside Dagsverk");
        var notes = JsonValues.MAPPER.readTree(Path.of("/tmp/automatic-notes.json").toFile());
        var note = new RemarkableSource.Identity("owner-c", UUID.fromString(notes.get(0).textValue()), document.id());
        var book = cloud.download(document.id(), document.revision());
        var text = RemarkableText.read(book);
        check(book.pages().getFirst().placements().isEmpty()
                && text.bind(note, TRIP.getBytes(UTF_8)).paragraphs().size() == 10,
                "Expected the previous writer's three extra blank paragraphs");
        if (book.pages().size() == 3) {
            check(text.style(text.bind(note, TRIP.getBytes(UTF_8)).spans().get(4).anchor()) == RemarkableMarkup.OPEN,
                    "Missing previously formatted task");
            Files.writeString(Path.of("/tmp/previous-schedule"), scheduleScene(book));
            System.out.println("PASS peer found formatted tasks, extra paragraphs and both PNGs on the previous server");
        } else {
            check(book.pages().size() == 2 && Arrays.equals(TRIP.getBytes(UTF_8), text.initialSource(note).orElseThrow()),
                    "Expected literal Markdown and only the standalone picture in the previous version");
            System.out.println("PASS peer found literal tasks, a missing inline image and the original standalone PNG");
        }
        Files.writeString(PREVIOUS_TRIP, originalTrip(note, folder.id(), book));
    }

    private static String scheduleScene(RemarkableNotebook book) throws IOException {
        var page = book.pages().get(1);
        var scene = book.member(book.document() + "/" + page.id() + ".rm");
        var png = page.placements().getFirst().member();
        return page.id() + "/" + png + "/" + JournalMarkdown.hash(RemarkableReview.bytes(scene))
                + "/" + JournalMarkdown.hash(RemarkableReview.bytes(book.member(png)));
    }

    /** Inspect the ordinary HTTPS worker through a separate synthetic client, with no access to its session. */
    private static void automatic(RemarkableCloud peer, RemarkableLibrary cloud, Optional<String> key, String stage)
            throws Exception {
        var record = Path.of("/tmp/automatic-library.json");
        if (stage.equals("automatic-before")) {
            tripFiles();
            var before = JsonValues.object().put("generation", cloud.root().generation());
            var entries = before.putObject("entries");
            cloud.entries().forEach((name, entry) -> entries.put(name, entry.hash()));
            Files.write(record, JsonValues.MAPPER.writeValueAsBytes(before));
            return;
        }
        var before = JsonValues.MAPPER.readTree(record.toFile());
        var entries = before.path("entries");
        check(cloud.entries().size() == entries.size() + 2, "Expected only a Dagsverk folder and one selected note");
        entries.properties().forEach(entry -> check(cloud.entries().get(entry.getKey()).hash().equals(entry.getValue().asText()),
                "An unrelated item changed"));
        long initial = before.path("generation").asLong();
        if (stage.equals("automatic-legacy") || stage.equals("automatic-manual")) {
            check(cloud.root().generation() == initial + 2, "Unexpected publication before opt-in");
            if (stage.equals("automatic-legacy")) previousTrip(cloud, entries);
            else System.out.println("PASS upgrade kept the existing selection manual without publishing");
            return;
        }
        boolean sent = stage.equals("automatic-sent");
        boolean received = stage.equals("automatic-received");
        boolean extended = stage.equals("automatic-extended");
        boolean upgraded = Files.isRegularFile(PREVIOUS_TRIP);
        int changes = switch (stage) {
            case "automatic-sent" -> 2;
            case "automatic-received" -> 3;
            case "automatic-updated" -> 4;
            case "automatic-extended" -> 6;
            default -> throw new IllegalArgumentException("Unexpected automatic sync step");
        };
        check(cloud.root().generation() == initial + (upgraded ? 1 : 0) + changes,
                "Unexpected publication or echo of the tablet edit");
        if (received) {
            System.out.println("PASS automatic download did not echo the peer edit");
            return;
        }
        var store = new ServerStore();
        var limits = new VaultLimits();
        try (var schema = WorkerProbe.open(URL, 0, store, limits); var datasource = store.datasource) {
            var owner = "owner-c";
            var vault = new VaultCollection(store, limits);
            var id = store.transaction(owner, () -> VaultCollection.id(vault.get(new VaultPath("Trip log.md"))));
            var plan = new RemarkableWork(store, limits, key).plan(owner);
            check(plan.known().size() == 2 && plan.account().equals(cloud.account()), "Unexpected automatic selection");
            var folder = plan.known().get(VaultIndex.ROOT).remote();
            var doc = plan.known().get(id).remote();
            check(cloud.metadata(folder).name().equals("Dagsverk") && cloud.metadata(doc).parent().equals(folder.toString()),
                    "Selected note outside Dagsverk");
            var identity = new RemarkableSource.Identity(owner, id, doc);
            var mapping = Path.of("/tmp/automatic-notebook");
            var book = cloud.download(doc, cloud.metadata(doc).revision());
            String expected = sent ? TRIP : extended ? TRIP_EXTENDED : TRIP_UPDATED;
            String ids = id + "/" + folder + "/" + doc + "/" + checkTrip(book, identity, expected);
            if (!sent) {
                check(Files.readString(mapping).equals(ids), "A stable identity changed");
                if (!upgraded && !extended) {
                    WorkerProbe.peerEdit(peer, identity, TRIP_UPDATED, TRIP_PREFIXED);
                    System.out.println("PASS peer inserted a word just inside the opening bold switch");
                } else if (extended) {
                    System.out.println("PASS peer found both words inside the same emphasis and no duplicate publication");
                    rememberLibrary(cloud, folder.toString(), TRIP_LIBRARY);
                }
                System.out.println("PASS peer verified new native emphasis, checkbox, page IDs and both original PNGs");
                return;
            }
            if (upgraded) {
                check(Files.readString(PREVIOUS_TRIP).equals(originalTrip(identity, folder, book)),
                        "Upgrade changed an identity, paragraph anchor or original picture scene");
                var schedule = Path.of("/tmp/previous-schedule");
                if (Files.exists(schedule)) check(Files.readString(schedule).equals(scheduleScene(book)),
                        "The refresh replaced the existing schedule picture or page");
                System.out.println("PASS one refresh removed three separators and kept every other paragraph ID and original image scene");
            }
            Files.writeString(mapping, ids);
            WorkerProbe.peerEdit(peer, identity, TRIP, TRIP_RETURNED);
            System.out.println("PASS peer checked off a task beside an inline PNG in the original native notebook");
        }
    }

    /** Each round has two peer saves. Adopting the peer copy must not publish it again. */
    private static void reviewTrip(RemarkableCloud peer, RemarkableLibrary cloud, CloudProbe.Writer writer,
            String stage, String decision) throws Exception {
        var edits = TRIP_EDITS.get(decision);
        var before = JsonValues.MAPPER.readTree(TRIP_LIBRARY.toFile());
        var entries = before.path("entries");
        String ids = Files.readString(Path.of("/tmp/automatic-notebook"));
        var parts = ids.split("/", 4);
        var doc = UUID.fromString(parts[2]);
        var identity = new RemarkableSource.Identity("owner-c", UUID.fromString(parts[0]), doc);
        boolean editing = stage.equals("trip-peer");
        boolean restoring = stage.equals("trip-restored");
        long start = before.path("generation").asLong();
        if (restoring) {
            // Another successful pass can finish between accepting the merge and trashing the notebook.
            // A timestamp alone cannot establish recovery. Wait only while the root is at the trash write.
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(120).toNanos();
            while (cloud.root().generation() == start + 4 && System.nanoTime() < deadline) {
                Thread.sleep(1000);
                cloud = RemarkableLibrary.open(peer);
            }
        }
        long writes = cloud.root().generation() - start;
        int publications = switch (decision) {
            case "cloud", "spelling" -> 0;
            case "local", "merge" -> 1;
            default -> throw new IllegalArgumentException("Unexpected Trip log round");
        };
        int expected = editing ? 0 : restoring ? 5 : 2 + publications;
        check(entries.size() == cloud.entries().size() && writes == expected,
                "Unexpected publication count during " + stage + ": " + writes);
        for (var item : cloud.entries().values()) {
            if (editing || !item.name().equals(doc.toString()))
                check(item.hash().equals(entries.path(item.name()).textValue()), "Changed an unrelated library entry");
        }
        var metadata = cloud.metadata(doc);
        check(!metadata.deleted() && metadata.parent().equals(parts[1]) && parts[1].equals(before.path("folder").asText()),
                "Trip log did not return to its original folder");
        var book = cloud.download(doc, metadata.revision());
        check(parts[3].equals(checkTrip(book, identity, editing ? edits.common() : edits.result())),
                "Trip log changed page or picture identities");
        if (editing) {
            String heading = edits.peer().lines().findFirst().orElseThrow()
                    + edits.common().substring(edits.common().indexOf('\n'));
            WorkerProbe.peerEdit(peer, identity, edits.common(), heading);
            WorkerProbe.peerEdit(peer, identity, heading, edits.peer());
            System.out.println("PASS peer edited both paragraphs while the saved selection was paused");
            return;
        }
        if (stage.equals("trip-chosen")) {
            rememberLibrary(cloud, parts[1], TRIP_LIBRARY);
            System.out.println("PASS peer verified both pictures and the " + decision
                    + " result with Dagsverk uploads = " + publications);
            return;
        }
        var saved = Path.of("/tmp/trip-members.json");
        var members = JsonValues.object();
        for (var file : cloud.files(doc, true).values())
            if (!file.name().equals(doc + ".metadata")) members.put(file.name(), file.hash());
        if (!restoring) {
            Files.write(saved, JsonValues.MAPPER.writeValueAsBytes(members));
            writer.trashTrip(cloud, book, parts[1]);
            check("trash".equals(RemarkableLibrary.open(peer).metadata(doc).parent()), "Peer did not trash Trip log");
            System.out.println("PASS peer read both chosen paragraphs and moved the same notebook to the trash");
            return;
        }
        check(members.equals(JsonValues.MAPPER.readTree(saved.toFile())), "Restoring the notebook changed its contents");
        rememberLibrary(cloud, parts[1], TRAIL_LIBRARY);
        Files.writeString(Path.of("/tmp/trail.md"), FigureProbe.trailSource());
        System.out.println("PASS restored Trip log once under the original ID with every scene and image unchanged");
    }

    /** Move both links down on the peer. The following Dagsverk change may replace just the first PNG. */
    private static void shiftPictures(RemarkableCloud peer, RemarkableLibrary cloud, boolean send) throws Exception {
        var parts = Files.readString(Path.of("/tmp/automatic-notebook")).split("/", 4);
        var doc = UUID.fromString(parts[2]);
        var note = new RemarkableSource.Identity("owner-c", UUID.fromString(parts[0]), doc);
        var snapshot = Path.of("/tmp/shifted.rmdoc");
        if (send) {
            rememberLibrary(cloud, parts[1], TRIP_LIBRARY);
            WorkerProbe.peerEdit(peer, note, TRIP_SHARED, TRIP_SHIFTED);
            var updated = RemarkableLibrary.open(peer);
            var sent = updated.download(doc, updated.metadata(doc).revision());
            Files.write(snapshot, RemarkableReview.bytes(sent.original()));
            return;
        }
        var before = JsonValues.MAPPER.readTree(TRIP_LIBRARY.toFile());
        var entries = before.path("entries");
        check(cloud.root().generation() == before.path("generation").asLong() + 2
                && entries.size() == cloud.entries().size(), "Expected only the insertion and the PNG update");
        cloud.entries().forEach((name, entry) -> check(name.equals(doc.toString())
                || entry.hash().equals(entries.path(name).textValue()), "Picture update touched another entry"));
        var sent = RemarkableNotebook.read(snapshot);
        var book = cloud.download(doc, cloud.metadata(doc).revision());
        RemarkableText.read(book).bind(note, TRIP_SHIFTED.getBytes(UTF_8));
        check(sent.pages().equals(book.pages()) && sent.memberNames().equals(book.memberNames()), "Moved a picture");
        var member = sent.pages().get(1).placements().getFirst().member();
        check(!sent.member(member).equals(book.member(member))
                && ByteBuffer.wrap(Files.readAllBytes(Path.of("/tmp/longer.png"))).equals(book.member(member)),
                "Missing revised schedule");
        for (var name : sent.memberNames())
            if (name.startsWith(doc + "/") && !name.equals(member))
                check(sent.member(name).equals(book.member(name)), "Changed another picture or scene");
        System.out.println("PASS peer found only the new schedule after inserting a paragraph above both links");
    }

    public static void main(String[] args) throws Exception {
        for (var nic : NetworkInterface.networkInterfaces().toList())
            check(nic.isLoopback(), "Test requires a loopback-only network");
        check(Files.isDirectory(Path.of("/desktop-fixture")), "Missing test directory");
        var input = JsonValues.MAPPER.readTree(System.in);
        var key = Optional.ofNullable(input.path("key").textValue());
        var exchange = new CloudProbe.Writer();
        var other = new CloudProbe.Writer();
        var peer = connect(other, pair(other, input.path("code").textValue()));
        var original = RemarkableLibrary.open(peer);
        if (args.length == 1 && Set.of("trip-peer", "trip-chosen", "trip-trash", "trip-restored").contains(args[0])) {
            reviewTrip(peer, original, other, args[0], input.path("decision").asText("merge"));
            return;
        }
        if (args.length == 1 && Set.of("diagrams-sent", "diagrams-held").contains(args[0])) {
            diagrams(original, args[0].equals("diagrams-sent"));
            return;
        }
        if (args.length == 1 && args[0].equals("diagrams-resolved")) {
            resolvedDiagrams(original);
            shiftPictures(peer, original, true);
            return;
        }
        if (args.length == 1 && args[0].equals("trip-shifted")) {
            shiftPictures(peer, original, false);
            return;
        }
        if (args.length == 1 && Set.of("inline-send", "inline-received", "inline-detach", "inline-accepted").contains(args[0])) {
            inlineGuide(original, args[0]);
            return;
        }
        if (args.length == 1 && Set.of("trail-sent", "trail-received").contains(args[0])) {
            trail(peer, original, args[0].equals("trail-sent"));
            return;
        }
        if (args.length == 1 && Set.of("automatic-before", "automatic-legacy", "automatic-manual", "automatic-sent",
                "automatic-received", "automatic-updated", "automatic-extended").contains(args[0])) {
            automatic(peer, original, key, args[0]);
            return;
        }
        var journal = JsonValues.MAPPER.readTree(Path.of("/tmp/journal.json").toFile());
        if (args.length == 1 && Set.of("resume", "compatible", "ambiguous", "repair", "hold", "release",
                "withdraw", "return").contains(args[0])) {
            check(Files.isRegularFile(Path.of("/web/instance_panel.mjs")), "Missing recovery fixture");
            resume(peer, original, key, exchange, other, args[0]);
            return;
        }
        boolean publish = args.length == 1 && args[0].equals("publish");
        check(publish || args.length == 1 && args[0].equals("reconcile"), "Expected a worker stage");
        if (publish) {
            check(original.entries().size() == 2 && original.root().generation() == 1, "Expected a fresh disposable library");
        } else {
            check(original.entries().size() == LIBRARY && original.entries().containsKey(MIXED.toString()),
                    "Expected the prepared peer library");
        }
        var store = new ServerStore();
        var limits = new VaultLimits();
        try (var schema = WorkerProbe.open(URL, 0, store, limits); var datasource = store.datasource) {
            var vault = new VaultCollection(store, limits);
            var binding = store.transaction(OWNER, () -> new RemarkableConnections(store, key).workerBinding());
            check(binding.account().equals(original.account()), "Account mismatch");
            var work = new RemarkableWork(store, limits, key);
            var schedule = new RemarkableSchedule(store, limits, key, exchange);
            var folder = store.transaction(OWNER, () -> VaultCollection.id(vault.get(FOLDER)));
            var local = store.transaction(OWNER, () -> VaultCollection.id(vault.get(FOLDER.resolve("Workshop.md"))));
            var tasks = store.transaction(OWNER, () -> VaultCollection.id(vault.get(FOLDER.resolve("Checklist.md"))));
            var selected = work.plan(OWNER);
            check(selected.items().size() == PUBLISHED && selected.known().size() == (publish ? 0 : PUBLISHED)
                    && selected.items().stream().anyMatch(item -> item.local().equals(local))
                    && selected.items().stream().anyMatch(item -> item.local().equals(tasks)), "Unexpected Desktop selection");
            if (publish) {
                pass(store, limits, binding, schedule);
                var published = work.plan(OWNER);
                check(exchange.mutations == PUBLISHED && published.known().size() == PUBLISHED, "Unexpected publication count");
                editJournal(published, peer, journal);
                var note = new RemarkableSource.Identity(OWNER, local, published.known().get(local).remote());
                WorkerProbe.peerEdit(peer, note, "# Test note\nPlan\n", "# Field notes\nPlan\n");
                var library = RemarkableLibrary.open(peer);
                var target = new Target(OWNER, library.account(), UUID.randomUUID(), MIXED, UUID.randomUUID(),
                        library.root(), null);
                var mixed = CloudProbe.copyFromSeed(library, MIXED, published.known().get(folder).remote());
                notebook(library, target, mixed).orElseThrow().send(new CloudProbe.Lease(target));
                check(RemarkableLibrary.open(peer).entries().entrySet().containsAll(original.entries().entrySet()),
                        "Changed a pre-existing entry");
                System.out.println("PASS saved Desktop scope, paired device, peer edit and new mixed notebook");
                return;
            }

            var note = new RemarkableSource.Identity(OWNER, local, selected.known().get(local).remote());
            var checklist = new RemarkableSource.Identity(OWNER, tasks, selected.known().get(tasks).remote());
            var before = original.download(checklist.notebook(), original.metadata(checklist.notebook()).revision());
            RemarkableText.read(before).bind(checklist, OPEN.getBytes(UTF_8));
            String done = OPEN.replace("[ ]", "[x]");
            var edited = store.transaction(OWNER, () -> vault.read(vault.get(tasks)));
            check(Arrays.equals(edited, done.getBytes(UTF_8)), "Unexpected checklist formatting at byte " +
                    Arrays.mismatch(edited, done.getBytes(UTF_8)));
            reconcile(store, limits, binding, schedule);
            var incoming = store.transaction(OWNER, () -> vault.get(FOLDER.resolve("Ink and images.md")));
            var id = VaultCollection.id(incoming);
            check(work.plan(OWNER).known().get(id).remote().equals(MIXED), "Lost imported identity");
            var source = store.transaction(OWNER, () -> vault.read(vault.get(local)));
            check(Arrays.equals(source, "# Field notes\nShared plan\n".getBytes(UTF_8)), "Missing peer or WebDAV edit");
            var originalText = store.transaction(OWNER, () -> vault.read(vault.get(id)));
            check(Arrays.equals(originalText, Files.readAllBytes(Path.of("/desktop-fixture/note.md"))), "Changed drawing text");
            var current = RemarkableLibrary.open(peer);
            var changed = new HashSet<>(Set.of(note.notebook().toString(), checklist.notebook().toString()));
            verifyJournal(selected, work.plan(OWNER), current, journal, changed);
            check(changed.size() == 4 && exchange.mutations == changed.size()
                    && current.root().generation() == original.root().generation() + changed.size()
                    && current.entries().size() == LIBRARY, "Unexpected or duplicate publication " + exchange.mutations +
                    " changes for " + current.entries().size() + " entries");
            for (var entry : original.entries().entrySet()) {
                boolean replaced = !entry.getValue().equals(current.entries().get(entry.getKey()));
                check(changed.contains(entry.getKey()) == replaced, "Unexpected set of cloud changes");
            }
            var merged = current.download(note.notebook(), current.metadata(note.notebook()).revision());
            RemarkableText.read(merged).bind(note, source);
            System.out.println("PASS WebDAV and peer edits merged once, same notebook, same application database and mixed import");

            var checked = current.download(checklist.notebook(), current.metadata(checklist.notebook()).revision());
            RemarkableText.read(checked).bind(checklist, done.getBytes(UTF_8));
            check(checked.pages().equals(before.pages()), "Changed checklist pages");
            WorkerProbe.peerEdit(peer, checklist, done, OPEN);
            String appended = "# Field notes\nShared plan\nMeet at the lake 🐦\n";
            WorkerProbe.peerEdit(peer, note, new String(source, UTF_8), appended);
            var reopened = peer.root();
            reconcile(store, limits, binding, schedule);
            check(exchange.mutations == changed.size() && reopened.equals(peer.root()), "Replayed the peer edit");
            var saved = store.transaction(OWNER, () -> vault.read(vault.get(tasks)));
            check(Arrays.equals(saved, OPEN.getBytes(UTF_8)), "Changed checklist bytes after reopening");
            System.out.println("PASS one checklist update, peer reopened both tasks, no echo or change to original Markdown");
            var updated = store.transaction(OWNER, () -> vault.read(vault.get(local)));
            check(Arrays.equals(updated, appended.getBytes(UTF_8)), "Changed peer append or trailing line");
            System.out.println("PASS peer append following a final newline, original WebDAV edit and no echo");
            String inserted = appended.replace("Shared plan", "Bring the trail map\n\nShared plan");
            WorkerProbe.peerEdit(peer, note, appended, inserted);
            var accepted = peer.root();
            reconcile(store, limits, binding, schedule);
            check(exchange.mutations == changed.size() && accepted.equals(peer.root()), "Replayed a peer insertion");
            var latest = store.transaction(OWNER, () -> vault.read(vault.get(local)));
            check(Arrays.equals(latest, inserted.getBytes(UTF_8)), "Lost an inserted paragraph or an existing edit");
            System.out.println("PASS peer insertion above WebDAV edit, blank paragraph and original suffix preserved");
            String shorter = inserted.replace("map\n\nShared", "map\nShared");
            WorkerProbe.peerEdit(peer, note, inserted, shorter);
            var removed = peer.root();
            reconcile(store, limits, binding, schedule);
            check(exchange.mutations == changed.size() && removed.equals(peer.root()), "Replayed a peer deletion");
            var result = store.transaction(OWNER, () -> vault.read(vault.get(local)));
            check(Arrays.equals(result, shorter.getBytes(UTF_8)), "Removing a blank paragraph changed its neighbours");
            System.out.println("PASS peer removed just the blank paragraph without changing the WebDAV edit");
            layout(store, limits, binding, schedule, work, peer);

            // Keep a genuinely unconfirmed operation beside the unresolved layout conflict for a backup.
            var pending = store.transaction(OWNER, () -> VaultCollection.id(vault.put(
                    FOLDER.resolve("Return.md"), null, true, RETURN.getBytes(UTF_8))));
            var generation = peer.root().generation();
            exchange.lose = true;
            pass(store, limits, binding, schedule);
            check(work.plan(OWNER).known().get(pending).pending() && peer.root().generation() == generation + 1,
                    "Expected a lost receipt after acceptance");
            System.out.println("PASS unconfirmed creation retained for account recovery");
        }
    }

    /** Only the second, freshly restored database may be opened here. */
    private static void resume(RemarkableCloud peer, RemarkableLibrary library, Optional<String> key,
            CloudProbe.Writer exchange, CloudProbe.Writer other, String stage) throws Exception {
        // This separate JVM has no Quarkus preboot. Use the verified recovery bindings for the normal restore fence.
        var restored = InstanceRestoreMaterial.active(Path.of("/tmp/destination-restore"));
        var settings = new java.util.Properties();
        try (var input = Files.newInputStream(restored.configuration())) {
            settings.load(input);
        }
        for (var name : Set.of("timekeeper.instance-restore.storage", "timekeeper.instance-restore.generation"))
            System.setProperty(name, settings.getProperty(name));
        var url = WorkerProbe.POSTGRES ? "jdbc:postgresql://127.0.0.1:5433/postgres?user=fixture"
                : "jdbc:h2:file:/tmp/destination;IFEXISTS=TRUE;USER=sa";
        var store = new ServerStore();
        var limits = new VaultLimits();
        try (var schema = WorkerProbe.open(url, 0, store, limits); var datasource = store.datasource) {
            var vault = new VaultCollection(store, limits);
            var binding = store.transaction(OWNER, () -> new RemarkableConnections(store, key).workerBinding());
            check(binding.account().equals(library.account()), "Wrong recovered account");
            var work = new RemarkableWork(store, limits, key);
            var pending = store.transaction(OWNER, () -> VaultCollection.id(vault.get(FOLDER.resolve("Return.md"))));
            var route = store.transaction(OWNER, () -> VaultCollection.id(vault.get(FOLDER.resolve("Route.md"))));
            var schedule = new RemarkableSchedule(store, limits, key, exchange);
            Runnable passes = () -> reconcile(store, limits, binding, schedule);
            if (stage.equals("withdraw") || stage.equals("return")) {
                localMove(store, vault, work, peer, exchange, passes, stage.equals("return"));
                return;
            }
            if (stage.equals("hold") || stage.equals("release")) {
                excludedPeer(store, vault, work, peer, exchange, passes, stage.equals("release"));
                return;
            }
            if (stage.equals("ambiguous")) {
                String original = "# Field notes\nBring the trail map\nUpdated plan\nMeet at the hut 🐦\n";
                ambiguousEdit(store, vault, work, peer, exchange, passes, "Workshop.md", original,
                        original + "Meet at the hut 🐦\n", original.replace("Meet", "Stay"));
                ambiguousEdit(store, vault, work, peer, exchange, passes, "Return.md", RETURN,
                        "Check supplies\nReturn to base\n", "Check supplies\nCheck supplies\n");
                attachment(store, vault, work, peer, exchange, passes, false);
                pen(store, vault, work, peer, exchange, other, passes, "pen-added", "pen-moved");
                routePicture(work, route, peer, exchange, other, passes, false);
                moveFolder(store, vault, work, peer, exchange, passes, false);
                pinnedNote(store, vault, work, peer, exchange, passes, false);
                return;
            }
            if (stage.equals("repair")) {
                pinnedNote(store, vault, work, peer, exchange, passes, true);
                attachment(store, vault, work, peer, exchange, passes, true);
                pen(store, vault, work, peer, exchange, other, passes, "pen-moved", "pen-erased");
                routePicture(work, route, peer, exchange, other, passes, true);
                moveFolder(store, vault, work, peer, exchange, passes, true);
                return;
            }
            if (stage.equals("compatible")) {
                pageVersion(store, vault, work, peer, exchange, other, passes, true);
                pen(store, vault, work, peer, exchange, other, passes, "original", "pen-added");
                return;
            }
            var retained = work.plan(OWNER).known().get(pending);
            check(retained.pending(), "Pending receipt did not survive restore");
            var existing = library.metadata(retained.remote()).revision();
            passes.run();
            var current = work.plan(OWNER).known();
            var confirmed = current.get(pending);
            check(!confirmed.pending() && confirmed.problem() == null && retained.remote().equals(confirmed.remote())
                    && existing.equals(confirmed.revision()) && exchange.mutations == 0 && peer.root().equals(library.root()),
                    "Restored worker failed to confirm the original write by readback");
            check(current.get(route).conflict() && "LAYOUT".equals(current.get(route).problem()),
                    "Instance recovery lost the unresolved layout");
            System.out.println("PASS accepted the existing cloud revision without replay and retained the layout conflict");
            pageVersion(store, vault, work, peer, exchange, other, passes, false);
        }
    }

    /** An independent peer first supplies an unreadable page, then the same edit in a supported format. */
    private static void pageVersion(ServerStore store, VaultCollection vault, RemarkableWork work, RemarkableCloud peer,
            CloudProbe.Writer exchange, CloudProbe.Writer other, Runnable passes, boolean compatible) throws Exception {
        var path = FOLDER.resolve("Workshop.md");
        var local = store.transaction(OWNER, () -> VaultCollection.id(vault.get(path)));
        var known = work.plan(OWNER).known().get(local);
        var document = known.remote();
        var identity = new RemarkableSource.Identity(OWNER, local, document);
        String original = "# Field notes\nBring the trail map\nShared plan\nMeet at the lake 🐦\n";
        String ours = original.replace("Shared plan", "Updated plan");
        String theirs = original.replace("lake", "hut");
        var copy = Path.of("/tmp/compatible.rm");
        var library = RemarkableLibrary.open(peer);
        var files = library.files(document, true);
        var pages = files.keySet().stream().filter(name -> name.endsWith(".rm")).toList();
        check(pages.size() == 1, "Expected a single Workshop page");
        String name = pages.getFirst();
        if (!compatible) {
            var base = library.download(document, known.revision());
            var before = original.getBytes(UTF_8);
            var map = RemarkableText.read(base).bind(identity, before);
            var edited = RemarkableTextEdit.propose(base, identity, before, map, theirs.getBytes(UTF_8),
                    UUID.randomUUID()).orElseThrow();
            var supported = RemarkableReview.bytes(edited.member(name));
            Files.write(copy, supported, java.nio.file.StandardOpenOption.CREATE_NEW);
            store.transaction(OWNER, () -> vault.put(path, vault.tag(vault.get(path)), false, ours.getBytes(UTF_8)));
            other.fixturePage(library, document, name, RemarkableReview.bytes(base.member(name)), futurePage(supported));
            var suspended = RemarkableLibrary.open(peer);
            passes.run();
            var held = work.plan(OWNER).known().get(local);
            check("UNSUPPORTED".equals(held.problem()) && !held.pending() && !held.conflict()
                    && known.revision().equals(held.revision()) && known.acceptedTag().equals(held.acceptedTag())
                    && suspended.metadata(document).revision().equals(held.problemRevision()),
                    "Unsupported page advanced the baseline or lost the review");
            check(exchange.uploads == 0 && exchange.mutations == 0 && peer.root().equals(suspended.root())
                    && Arrays.equals(ours.getBytes(UTF_8), store.transaction(OWNER, () -> vault.read(vault.get(local)))),
                    "Worker changed one side of an unsupported notebook");
            System.out.println("PASS synthetic v7 page held across two passes without uploading or replacing local text");
            return;
        }
        check("UNSUPPORTED".equals(known.problem()), "Lost the format warning on restart");
        var supported = Files.readAllBytes(copy);
        other.fixturePage(library, document, name, futurePage(supported), supported);
        var restored = peer.root();
        passes.run();
        var next = work.plan(OWNER).known().get(local);
        var after = RemarkableLibrary.open(peer);
        var expected = ours.replace("lake", "hut").getBytes(UTF_8);
        check(next.problem() == null && !next.pending() && document.equals(next.remote())
                && Arrays.equals(expected, store.transaction(OWNER, () -> vault.read(vault.get(local))))
                && exchange.mutations == 1 && after.root().generation() == restored.generation() + 1,
                "Compatible page failed to merge the independent edits once");
        RemarkableText.read(after.download(document, next.revision())).bind(identity, expected);
        System.out.println("PASS a compatible peer revision resumed just this notebook with both independent edits");
    }

    private static void ambiguousEdit(ServerStore store, VaultCollection vault, RemarkableWork work, RemarkableCloud peer,
            CloudProbe.Writer exchange, Runnable passes, String name, String original, String localText,
            String peerText) throws Exception {
        var path = FOLDER.resolve(name);
        var local = store.transaction(OWNER, () -> VaultCollection.id(vault.get(path)));
        var before = work.plan(OWNER).known().get(local);
        var identity = new RemarkableSource.Identity(OWNER, local, before.remote());
        byte[] ours = localText.getBytes(UTF_8);
        store.transaction(OWNER, () -> vault.put(path, vault.tag(vault.get(path)), false, ours));
        WorkerProbe.peerEdit(peer, identity, original, peerText);
        var updated = RemarkableLibrary.open(peer);
        passes.run();
        var held = work.plan(OWNER).known().get(local);
        check(held.conflict() && "STRUCTURE".equals(held.problem()) && !held.pending()
                && before.revision().equals(held.revision()) && before.acceptedTag().equals(held.acceptedTag())
                && updated.metadata(before.remote()).revision().equals(held.problemRevision()),
                "Ambiguous paragraph change lost the conflict or the original baseline");
        check(exchange.uploads == 0 && exchange.mutations == 0 && updated.root().equals(peer.root())
                && Arrays.equals(ours, store.transaction(OWNER, () -> vault.read(vault.get(local)))),
                "An automatic merge guessed the edited paragraph");
        System.out.println("PASS " + name + " retained both versions without upload or replay");
    }

    /** Repair only a linked image across an application restart. The note's own validator must stay unchanged. */
    private static void attachment(ServerStore store, VaultCollection vault, RemarkableWork work, RemarkableCloud peer,
            CloudProbe.Writer exchange, Runnable passes, boolean repair) throws Exception {
        var path = FOLDER.resolve("Trail map.md");
        var image = FOLDER.resolve("Trail.png");
        int writes = exchange.mutations;
        var png = store.transaction(OWNER, () -> vault.read(vault.get(FOLDER.resolve("Route.png"))));
        var library = RemarkableLibrary.open(peer);
        if (!repair) {
            var local = store.transaction(OWNER, () -> {
                vault.put(image, null, true, Arrays.copyOf(png, 35));
                return VaultCollection.id(vault.put(path, null, true, "![Map](Trail.png)".getBytes(UTF_8)));
            });
            passes.run();
            var held = work.plan(OWNER).known().get(local);
            check("ATTACHMENT".equals(held.problem()) && !held.conflict() && !held.pending() && held.revision() == null
                    && exchange.uploads == 0 && exchange.mutations == 0 && library.root().equals(peer.root()),
                    "An unreadable local PNG should block the first upload");
            System.out.println("PASS incomplete local PNG held without publishing any files");
            return;
        }
        var local = store.transaction(OWNER, () -> VaultCollection.id(vault.get(path)));
        var before = work.plan(OWNER).known().get(local);
        store.transaction(OWNER, () -> vault.put(image, vault.tag(vault.get(image)), false, png));
        passes.run();
        var accepted = work.plan(OWNER).known().get(local);
        var after = RemarkableLibrary.open(peer);
        check(accepted.problem() == null && !accepted.pending() && before.remote().equals(accepted.remote())
                && before.problemTag().equals(accepted.acceptedTag()) && exchange.mutations == writes + 1
                && after.root().generation() == library.root().generation() + 1
                && after.entries().size() == library.entries().size() + 1
                && after.entries().entrySet().containsAll(library.entries().entrySet()),
                "Repair failed to publish exactly the originally selected note");
        var book = after.download(accepted.remote(), accepted.revision());
        var placement = book.pages().get(1).placements().getFirst();
        check(book.member(placement.member()).equals(java.nio.ByteBuffer.wrap(png)), "Wrong repaired PNG");
        System.out.println("PASS repaired PNG published once with the original Markdown and reserved notebook identity");
    }

    /** Move a selected descendant to the unselected root just after the first notebook update. */
    private static void moveFolder(ServerStore store, VaultCollection vault, RemarkableWork work, RemarkableCloud peer,
            CloudProbe.Writer exchange, Runnable passes, boolean returning) throws Exception {
        var hill = FOLDER.resolve("Hill");
        var rain = hill.resolve("Rain.md");
        var snow = hill.resolve("Snow.md");
        var original = "Check the forecast".getBytes(UTF_8);
        var change = "Check the snow line".getBytes(UTF_8);
        if (!returning) {
            store.transaction(OWNER, () -> {
                vault.mkdir(hill);
                vault.put(rain, null, true, "Visit the lake".getBytes(UTF_8));
                return vault.put(snow, null, true, original);
            });
            passes.run();
        }
        var folder = store.transaction(OWNER, () -> VaultCollection.id(vault.get(hill)));
        var note = store.transaction(OWNER, () -> VaultCollection.id(vault.get(snow)));
        var plan = work.plan(OWNER);
        var root = plan.known().get(VaultIndex.ROOT).remote();
        var studio = plan.known().get(store.transaction(OWNER, () -> VaultCollection.id(vault.get(FOLDER)))).remote();
        var remote = plan.known().get(folder).remote();
        var saved = plan.known().get(note);
        var generation = peer.root().generation();
        int writes = exchange.mutations;
        Runnable relocate = () -> {
            var base = RemarkableLibrary.open(peer);
            var target = new Target(OWNER, plan.account(), folder, remote, UUID.randomUUID(),
                    base.root(), base.metadata(remote).revision());
            var destination = new RemarkableMove(root, Set.of(root, studio), returning ? studio : root,
                    "Hill", System.currentTimeMillis());
            move(base, target, destination).orElseThrow().send(new CloudProbe.Lease(target));
        };
        if (returning) {
            check("MOVED".equals(plan.known().get(folder).problem()), "Lost the held folder after restart");
            relocate.run();
        } else {
            store.transaction(OWNER, () -> {
                vault.put(rain, vault.tag(vault.get(rain)), false, "Visit the camp".getBytes(UTF_8));
                return vault.put(snow, vault.tag(vault.get(snow)), false, change);
            });
            exchange.afterAcceptance = () -> {
                exchange.afterAcceptance = () -> {};
                relocate.run();
            };
        }
        passes.run();
        var known = work.plan(OWNER).known();
        var after = RemarkableLibrary.open(peer);
        var version = after.metadata(saved.remote()).revision();
        check(after.root().generation() == generation + 2 && exchange.mutations == writes + 1
                && (returning ? known.get(folder).problem() == null : "MOVED".equals(known.get(folder).problem()))
                && version.equals(known.get(note).revision()) && saved.remote().equals(known.get(note).remote())
                && Arrays.equals(change, store.transaction(OWNER, () -> vault.read(vault.get(snow)))),
                "Unexpected publication or loss of the queued edit during a peer move");
        var book = after.download(saved.remote(), version);
        RemarkableText.read(book).bind(new RemarkableSource.Identity(OWNER, note, saved.remote()), returning ? change : original);
        System.out.println(returning ? "PASS queued edit reached the same notebook after the folder returned"
                : "PASS moved folder held the second edit while the first was confirmed");
    }

    /** Desktop gives Tide its own rule and excludes Coast between these two worker processes. */
    private static void pinnedNote(ServerStore store, VaultCollection vault, RemarkableWork work, RemarkableCloud peer,
            CloudProbe.Writer exchange, Runnable passes, boolean move) throws Exception {
        var coast = FOLDER.resolve("Coast");
        var tide = coast.resolve("Tide.md");
        if (!move) {
            store.transaction(OWNER, () -> {
                vault.mkdir(coast);
                vault.put(tide, null, true, "Read the tide chart".getBytes(UTF_8));
                return vault.put(coast.resolve("Wind.md"), null, true, "Check the forecast".getBytes(UTF_8));
            });
            passes.run();
            return;
        }
        var plan = work.plan(OWNER);
        var folder = store.transaction(OWNER, () -> VaultCollection.id(vault.get(coast)));
        var local = store.transaction(OWNER, () -> VaultCollection.id(vault.get(tide)));
        var document = plan.known().get(local).remote();
        var root = plan.known().get(VaultIndex.ROOT).remote();
        var before = RemarkableLibrary.open(peer);
        check(before.metadata(document).parent().equals(plan.known().get(folder).remote().toString())
                && plan.items().stream().noneMatch(item -> item.local().equals(folder))
                && plan.items().stream().anyMatch(item -> item.local().equals(local) && VaultIndex.ROOT.equals(item.parent())),
                "Desktop did not retain just the selected note under Coast");
        int writes = exchange.mutations;
        var destination = new VaultPath("Tide chart.md");
        var text = "Read the morning tide chart".getBytes(UTF_8);
        store.transaction(OWNER, () -> {
            var entry = vault.get(tide);
            var moved = vault.move(entry, destination, vault.tag(entry));
            return vault.put(destination, vault.tag(moved), false, text);
        });
        passes.run();
        var accepted = work.plan(OWNER).known().get(local);
        var after = RemarkableLibrary.open(peer);
        var moved = after.metadata(document);
        check(accepted.problem() == null && !accepted.pending() && document.equals(accepted.remote())
                && moved.revision().equals(accepted.revision()) && root.toString().equals(moved.parent())
                && "Tide chart".equals(moved.name()) && exchange.mutations == writes + 1
                && after.root().generation() == before.root().generation() + 1
                && before.entries().keySet().equals(after.entries().keySet())
                && before.entries().entrySet().stream().allMatch(item -> document.toString().equals(item.getKey())
                        || item.getValue().equals(after.entries().get(item.getKey()))),
                "The pinned notebook failed to follow its ID or another item changed");
        RemarkableText.read(after.download(document, moved.revision())).bind(
                new RemarkableSource.Identity(OWNER, local, document), text);
        System.out.println("PASS pinned note moved and changed once without moving its excluded sibling");
    }

    /** A second client puts an excluded notebook in a folder that the local user is renaming. */
    private static void excludedPeer(ServerStore store, VaultCollection vault, RemarkableWork work, RemarkableCloud peer,
            CloudProbe.Writer exchange, Runnable passes, boolean returning) {
        var coast = FOLDER.resolve("Coast");
        var wind = coast.resolve("Wind.md");
        var pier = FOLDER.resolve("Pier");
        var quay = FOLDER.resolve("Quay");
        if (!returning) {
            store.transaction(OWNER, () -> vault.mkdir(pier));
            passes.run();
        }
        var plan = work.plan(OWNER);
        var known = plan.known();
        var root = known.get(VaultIndex.ROOT).remote();
        var studio = known.get(store.transaction(OWNER, () -> VaultCollection.id(vault.get(FOLDER)))).remote();
        var previous = known.get(store.transaction(OWNER, () -> VaultCollection.id(vault.get(coast)))).remote();
        var local = store.transaction(OWNER, () -> VaultCollection.id(vault.get(returning ? quay : pier)));
        var folder = known.get(local).remote();
        var note = store.transaction(OWNER, () -> VaultCollection.id(vault.get(wind)));
        var document = known.get(note).remote();
        var before = RemarkableLibrary.open(peer);
        check(plan.items().stream().noneMatch(item -> item.local().equals(note))
                && (returning ? folder : previous).toString().equals(before.metadata(document).parent())
                && "Pier".equals(before.metadata(folder).name()), "Expected the existing excluded notebook and folder");
        var target = new Target(OWNER, plan.account(), note, document, UUID.randomUUID(),
                before.root(), before.metadata(document).revision());
        var location = new RemarkableMove(root, Set.of(root, studio, previous, folder), returning ? previous : folder,
                "Wind", System.currentTimeMillis());
        move(before, target, location).orElseThrow().send(new CloudProbe.Lease(target));
        var placed = RemarkableLibrary.open(peer);
        if (!returning) {
            store.transaction(OWNER, () -> {
                var entry = vault.get(pier);
                return vault.move(entry, quay, vault.tag(entry));
            });
        }
        int writes = exchange.mutations;
        passes.run();
        var after = RemarkableLibrary.open(peer);
        var updated = work.plan(OWNER).known().get(local);
        check((returning ? updated.problem() == null : "EXCLUDED_CHILD".equals(updated.problem()))
                && folder.equals(updated.remote()) && (returning ? "Quay" : "Pier").equals(after.metadata(folder).name())
                && exchange.mutations == writes + (returning ? 1 : 0)
                && after.root().generation() == placed.root().generation() + (returning ? 1 : 0)
                && after.entries().keySet().equals(placed.entries().keySet())
                && after.entries().entrySet().stream().allMatch(item -> returning && folder.toString().equals(item.getKey())
                        || item.getValue().equals(placed.entries().get(item.getKey())))
                && note.equals(store.transaction(OWNER, () -> VaultCollection.id(vault.get(wind)))),
                "The worker moved the excluded notebook or lost the queued rename");
        System.out.println(returning ? "PASS published the folder rename once after the peer returned Wind"
                : "PASS held the folder rename without touching the newly arrived excluded notebook");
    }

    /** A local move between uploading the index and committing it must still stop the rename. */
    private static void localMove(ServerStore store, VaultCollection vault, RemarkableWork work, RemarkableCloud peer,
            CloudProbe.Writer exchange, Runnable passes, boolean returning) {
        var quay = FOLDER.resolve("Quay");
        var port = FOLDER.resolve("Port");
        var outside = FOLDER.resolve("Coast").resolve("Compass.md");
        var inside = port.resolve("Compass.md");
        var source = "Follow the shore".getBytes(UTF_8);
        if (!returning) {
            store.transaction(OWNER, () -> vault.put(quay.resolve("Compass.md"), null, true, source));
            passes.run();
        }
        var folder = store.transaction(OWNER, () -> VaultCollection.id(vault.get(returning ? port : quay)));
        var note = store.transaction(OWNER, () -> VaultCollection.id(vault.get(returning ? outside : quay.resolve("Compass.md"))));
        var known = work.plan(OWNER).known();
        var remote = known.get(folder).remote();
        var book = known.get(note).remote();
        var before = RemarkableLibrary.open(peer);
        int writes = exchange.mutations;
        check("Quay".equals(before.metadata(remote).name()) && remote.toString().equals(before.metadata(book).parent()),
                "Expected Compass under the original cloud folder");
        if (returning) {
            check("EXCLUDED_CHILD".equals(known.get(folder).problem()), "Missing held rename after restart");
            store.transaction(OWNER, () -> vault.move(vault.get(outside), inside, vault.tag(vault.get(outside))));
        } else {
            store.transaction(OWNER, () -> vault.move(vault.get(quay), port, vault.tag(vault.get(quay))));
            exchange.afterRootUpload = () -> {
                exchange.afterRootUpload = () -> {};
                store.transaction(OWNER, () -> vault.move(vault.get(inside), outside, vault.tag(vault.get(inside))));
            };
        }
        passes.run();
        var current = work.plan(OWNER);
        var item = current.known().get(folder);
        var after = RemarkableLibrary.open(peer);
        check((returning ? item.problem() == null : "EXCLUDED_CHILD".equals(item.problem()))
                && !item.pending() && remote.equals(item.remote()) && book.equals(current.known().get(note).remote())
                && current.items().stream().anyMatch(entry -> note.equals(entry.local())) == returning
                && (returning ? "Port" : "Quay").equals(after.metadata(remote).name())
                && exchange.mutations == writes + (returning ? 1 : 0)
                && after.root().generation() == before.root().generation() + (returning ? 1 : 0)
                && after.entries().keySet().equals(before.entries().keySet())
                && after.entries().entrySet().stream().allMatch(entry -> returning && remote.toString().equals(entry.getKey())
                        || entry.getValue().equals(before.entries().get(entry.getKey()))),
                "A local move during staging lost the rename or changed the wrong cloud entry");
        store.transaction(OWNER, () -> {
            var entry = vault.get(returning ? inside : outside);
            check(note.equals(VaultCollection.id(entry)) && Arrays.equals(source, vault.read(entry)),
                    "The local note changed during the move");
            return null;
        });
        System.out.println(returning ? "PASS published once after the same note returned to the selection"
                : "PASS local move out of selection stopped the staged cloud rename");
    }

    /** Only for the one generated Route image. Keep the PNG even when the peer deletes its placement. */
    private static byte[] changePlacement(byte[] original, boolean remove) throws IOException {
        var out = new RemarkableTextEdit.Bytes().append(RemarkableScene.header());
        RemarkableScene.visit(ByteBuffer.wrap(original.clone()), (tag, body) -> {
            var record = new RemarkableTextEdit.Bytes();
            if (tag == 0x0f020200) {
                for (int field : new int[]{0x1f, 0x2f, 0x3f, 0x4f}) RemarkableScene.id(body, field);
                check(body.get() == 0x54 && body.getInt(body.position()) == 0, "Expected a live image");
                if (remove) {
                    body.limit(body.position() + 4);
                    body.putInt(1);
                } else {
                    body.getInt();
                    var value = RemarkableScene.nested(body, 0x6c);
                    check(value.get() == 7, "Expected an image item");
                    RemarkableScene.nested(value, 0x1c);
                    RemarkableScene.id(value, 0x2f);
                    var quad = RemarkableScene.nested(value, 0x3c);
                    check(RemarkableScene.count(quad) == 16, "Expected image corners");
                    for (int y = quad.position() + 4; y < quad.limit(); y += 16)
                        quad.putFloat(y, quad.getFloat(y) + 72);
                }
            }
            out.record(tag, record.append(RemarkableReview.bytes(body.rewind())));
        });
        return out.array();
    }

    private static void routePicture(RemarkableWork work, UUID route, RemarkableCloud peer,
            CloudProbe.Writer exchange, CloudProbe.Writer other, Runnable passes, boolean remove) throws Exception {
        var held = work.plan(OWNER).known().get(route);
        var before = RemarkableLibrary.open(peer);
        var id = held.remote();
        var book = before.download(id, before.metadata(id).revision());
        var page = book.pages().get(1);
        var scene = id + "/" + page.id() + ".rm";
        var prior = RemarkableReview.bytes(book.member(scene));
        int sent = exchange.uploads, roots = exchange.mutations;
        other.fixturePage(before, id, scene, prior, changePlacement(prior, remove));
        var observed = RemarkableLibrary.open(peer);
        var next = observed.download(id, observed.metadata(id).revision());
        check(next.pages().get(1).placements().size() == (remove ? 0 : 1)
                && next.memberNames().equals(book.memberNames()), "Wrong image inventory");
        for (var name : book.memberNames())
            if (!name.equals(scene)) check(book.member(name).equals(next.member(name)), "Changed another member");
        if (!remove) {
            check(!next.pages().equals(book.pages()) && RemarkablePreview.render(next, page.id()).getFirst().png()
                    .equals(RemarkablePreview.render(book, page.id()).getFirst().png()), "Expected identical crops after move");
        }
        passes.run();
        var current = work.plan(OWNER).known().get(route);
        check(current.conflict() && held.revision().equals(current.revision()) && !current.pending()
                && observed.root().generation() == before.root().generation() + 1
                && observed.root().equals(peer.root()) && sent == exchange.uploads && roots == exchange.mutations,
                "Replaced a held graphic or replayed a peer edit");
        System.out.println("PASS peer " + (remove ? "removed" : "moved") + " the Route placement, retained native PNG");
    }

    /** A peer changes just the synthetic drawing across three separate worker and server restarts. */
    private static void pen(ServerStore store, VaultCollection vault, RemarkableWork work, RemarkableCloud peer,
            CloudProbe.Writer exchange, CloudProbe.Writer other, Runnable passes, String previous, String stage) throws Exception {
        var folder = Path.of("/desktop-fixture");
        var path = FOLDER.resolve("Ink and images.md");
        var local = store.transaction(OWNER, () -> VaultCollection.id(vault.get(path)));
        var known = work.plan(OWNER).known().get(local);
        var before = RemarkableLibrary.open(peer);
        var book = before.download(MIXED, known.revision());
        var page = book.pages().getFirst();
        var scene = MIXED + "/" + page.id() + ".rm";
        var next = Files.readAllBytes(folder.resolve(stage + ".rm"));
        int sent = exchange.uploads, roots = exchange.mutations;
        other.fixturePage(before, MIXED, scene, Files.readAllBytes(folder.resolve(previous + ".rm")), next);
        var observed = RemarkableLibrary.open(peer);
        passes.run();
        var current = work.plan(OWNER).known().get(local);
        check(current.remote().equals(MIXED) && !current.pending() && current.problem() == null
                && current.revision().equals(observed.metadata(MIXED).revision())
                && observed.root().generation() == before.root().generation() + 1
                && observed.root().equals(peer.root()) && exchange.uploads == sent && exchange.mutations == roots,
                "Pen edit was missed or echoed");
        var lease = work.claim(OWNER, local).orElseThrow();
        var accepted = work.baseline(lease).orElseThrow().open();
        work.release(lease);
        var saved = accepted.notebook();
        check(saved.memberNames().equals(book.memberNames()) && saved.member(scene).equals(java.nio.ByteBuffer.wrap(next)),
                "Lost the peer's native history");
        for (var name : saved.memberNames()) {
            if (!scene.equals(name)) check(saved.member(name).equals(book.member(name)), "Changed another notebook member");
        }
        check(accepted.previews().size() == 1, "Missing or duplicate panel");
        var link = accepted.previews().getFirst();
        boolean erased = stage.equals("pen-erased");
        check(link.strokes() == (erased ? 1 : 2) && link.images() == page.placements().size(), "Incorrect live objects");
        var asset = store.transaction(OWNER, () -> JournalAssets.bytes(new JournalAssets(store).get(link.filename())));
        var original = Files.readAllBytes(folder.resolve("panel.png"));
        var prior = previous.equals("original") ? original : Files.readAllBytes(Path.of("/tmp/" + previous + ".png"));
        var filename = "remarkable-" + JournalMarkdown.hash(prior) + ".png";
        check(!Arrays.equals(asset, prior) && Arrays.equals(asset, original) == erased, "Wrong ink preview");
        check(Arrays.equals(prior, store.transaction(OWNER, () -> JournalAssets.bytes(new JournalAssets(store).get(filename)))),
                "Replacing the preview changed an earlier revision's PNG");
        if (!erased && link.images() == 2) arrow(original, asset, stage.equals("pen-moved"));
        Files.write(Path.of("/tmp/" + stage + ".png"), asset, java.nio.file.StandardOpenOption.CREATE_NEW);
        System.out.println("PASS " + stage + " retained the exact page and all assets without an echo");
    }

    /** The two placed images and original check mark fix the bounds of this synthetic 727 × 1024 crop. */
    private static void arrow(byte[] original, byte[] updated, boolean moved) throws IOException {
        var before = ImageIO.read(new ByteArrayInputStream(original));
        var after = ImageIO.read(new ByteArrayInputStream(updated));
        check(after.getWidth() == 727 && after.getHeight() == 1024
                && before.getWidth() == after.getWidth() && before.getHeight() == after.getHeight(), "Changed pen crop");
        var area = moved ? new Rectangle(130, 525, 74, 100) : new Rectangle(293, 285, 74, 100);
        int ink = 0;
        for (int y = 0; y < after.getHeight(); y++) {
            for (int x = 0; x < after.getWidth(); x++) {
                if (before.getRGB(x, y) == after.getRGB(x, y)) continue;
                check(area.contains(x, y), "Pen edit changed pixels outside the arrow");
                ink++;
            }
        }
        check(ink > 800, "Missing pen mark");
    }

    /** Only the peer's own synthetic v6 input. Never change an unreadable cloud page. */
    private static byte[] futurePage(byte[] supported) {
        byte[] future = supported.clone();
        int offset = "reMarkable .lines file, version=".length();
        check(future[offset] == '6', "Expected a v6 sample");
        future[offset] = '7';
        return future;
    }
}
