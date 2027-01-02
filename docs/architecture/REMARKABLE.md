# reMarkable compatibility for Dagsverk Notes

Initial decision for [#827](https://github.com/turesheim/eclipse-timekeeper/issues/827)
under [#470](https://github.com/turesheim/eclipse-timekeeper/issues/470), 2026-12-20.

Use the [isolated rmfakecloud rig](../development/REMARKABLE-RIG.md)
for reproducible synthetic service tests. The [cloud verification
record](../verification/REMARKABLE-CLOUD.md) separates these results from
the provider attempt and the offline device evidence below.

The server implements v6 reading and writing in Java 21. Keep rmscene
as an independent fixture generator and comparison tool outside the
server distribution. See [background coordination](#background-coordination)
for the current automatic sync policy.

## What Primstav already implements

Source review of [Primstav at b243849](https://github.com/turesheim/primstav/tree/b24384929b75e51a4910d44a2c00340d0578fc2a)
identified two useful patterns. The Swift app was not run here.

- [NativeStatus.swift](https://github.com/turesheim/primstav/blob/b24384929b75e51a4910d44a2c00340d0578fc2a/app/native-macos/Sources/NativeStatus.swift#L757-L956)
  reads root and document schemas, carries forward unrelated entries, checks
  root hash and generation before uploading, publishes with the observed
  generation and verifies the document afterward. Use this sequence as the
  first transport test case. Require a known generation and account-scoped
  credentials. The macOS desktop token bridge and PDF update path do not
  establish server authentication or native notebook concurrency guarantees.
- [NativeRemarkableOverlayWriter.swift](https://github.com/turesheim/primstav/blob/b24384929b75e51a4910d44a2c00340d0578fc2a/app/native-macos/Sources/NativeRemarkableOverlayWriter.swift#L156-L226)
  retains raw ranges of unrelated scene blocks when replacing its overlay.
  The Java experiment applies that principle to a synthetic root text block.
  Reject incomplete tails and ambiguous targets. Layer labels and IDs derived
  from file length cannot establish ownership of user content.

## Preservation boundary

- Scope each baseline to the authenticated account, stable [vault entry](NOTES-VAULT.md)
  and remote document ID. Retain the exact Markdown bytes, vault revision,
  original native archive and observed remote document and root versions
  independently of ordinary note history. Keep credentials outside this state.
- Inventory the archive by original member name and digest, including content,
  metadata, ordered page IDs, scenes, layers, author and CRDT records, groups,
  anchors, image objects, referenced binaries and unknown members. Retain
  unrecognized bytes even when the reader returns a partial scene.
- Map half-open UTF-8 byte ranges in the baseline source to page and native
  item IDs. Keep frontmatter opaque. Record exact table and diagram source,
  asset identity and digest, placement, transform and related ink separately
  from derived previews. Ambiguous mappings or uncertain reflow must preserve
  both versions for review.
- A successful parse alone cannot authorize a write. Require demonstrated
  preservation for the exact format and device combination and guarded updates
  for the account and cloud schema. Block unknown versions or objects. After
  an uncertain response, reconcile against the retained candidate and fresh
  remote state before retrying. Never delete and recreate a notebook to update it.

## Offline evidence on 2026-12-20

From the repository root with JDK 21 (tested on Temurin 21.0.13.1) and CPython 3.13.18, run the following commands.

```sh
work=$(mktemp -d)
python3.13 -m venv "$work/env"
"$work/env/bin/pip" install --only-binary=:all: --require-hashes -r scripts/remarkable/requirements.txt
PATH="$work/env/bin:$PATH" sh scripts/remarkable/check.sh
```

The requirements pin the tested wheels by SHA-256 (rmscene 0.8.0 and
packaging 23.2). No source checkout was used. Expect a PASS, a warning about
type 250 and a BLOCKED diagnostic for each run, then Java and independent reader passes and an empty diff. BLOCKED
describes the candidate write. The experiment itself succeeds when it
recognizes the unknown record and reports the observed bytes.

| Case | Observation | Limit |
| --- | --- | --- |
| Synthetic v6 page with one text run and one pen stroke | Norwegian characters, emoji, literal Markdown, code and blank lines decoded after both edits. The stroke stayed reachable at its original coordinates. Reverting each text change restored the preceding scene byte for byte. | The Python baseline replaces a single run. It does not update CRDT history or page counters, measure reflow or prove tablet editability. |
| Unknown type 250 appended to the second edit | The reader reported an unreadable block. A no-op rewrite changed the header from `06000000000203fa` to `06000000000101fa`. The six payload bytes survived. | Minimum/current versions changed from 2/3 to 1/1. Block this rewrite and retain the original. |
| [Java probe](../../scripts/remarkable/SceneProbe.java) | Two successive root text substitutions produced the exact expected pages with opaque records before and after the original blocks. Missing, duplicate and unsupported root text, incomplete headers and bodies, and an oversized length were rejected. | The JDK alone runs this step on generated files. It copies pre-encoded text blocks and cannot establish whether an unknown record refers to changed text. |
| [Java text codec](../../scripts/remarkable/PlainText.java) | Java reproduced the original root byte for byte. Two edits used tombstones for removed characters and fresh IDs for inserted text. Both readers recovered the text. The independent reader checked surviving character IDs and stroke coordinates. | Only the synthetic linear sequence, one author and fixed layout are supported. Counters and words are fixture-specific. This is not a general CRDT merge. |
| [Archive candidates](../../scripts/remarkable/NotebookFixture.java) | Three deterministic ZIPs carry metadata, content, pagedata and a v6 page. Independent extraction verified page bytes, stable document and page IDs and unchanged non-scene members. | The container is a hypothesis based on Primstav and [community USB documentation](https://github.com/Scratchydisk/remarkable-rm/blob/main/docs/remarkable-usb-api.md). No import or device rendering was tested. |
| Full archive with placed images, device and live cloud | Untested. Model, firmware, companion app, account, Connect status and cloud schema unavailable. | No supported write combination. |

## Offline placed-image experiment on 2026-12-20

The default wheel test keeps a literal table and image link in the text.
For the mixed notebook use the same environment and JDK with desktop fonts
available. The optional mode checks the source ZIP digest before loading
[rmscene PR 52](https://github.com/ricklupton/rmscene/pull/52) directly
from the ZIP for this run. No installation or server changes are required.

```sh
revision=814a313c92d65eb8c9e13f2557a168003aa60718
curl -fsSL "https://codeload.github.com/ricklupton/rmscene/zip/$revision" -o "$work/images.zip"
PATH="$work/env/bin:$PATH" sh scripts/remarkable/check.sh --images "$work/images.zip"
```

On Temurin 21.0.13.1 and CPython 3.13.18, both runs produced identical
fixture directories. The generated pages and archives are diagnostic files
only. Do not import them as notebooks.

- [Image fixture](../../scripts/remarkable/images.py) uses the experimental
  0.8.1-dev writer and reader for a v6 image declaration (0x0e) and two
  placements (0x0f). The ordinary PNG is the repository's synthetic banner.
  Java draws the fixed table using the host font, so its raster may differ
  across hosts. The archive stores both PNGs under the document and page
  IDs following the [community reader's layout](https://github.com/dsebastien/obsidian-remarkable-sync/blob/ae3e50ed9d6dadea447795c089cbf7634a29e068/src/app/services/parser/document-parser.service.ts).
- Each Java edit changed one root text block. The comparison found identical
  non-text records and asset bytes. The reader recovered both image IDs,
  filenames, vertex and texture coordinates, ordering and the pen stroke.
  The comparison rejected a moved placement, missing table PNG and changed
  attachment bytes as well as changes to ink, pagedata and page identity.
- Private `baseline.json` beside the archives records half-open UTF-8 source
  ranges, digests, asset IDs, member paths and vertices. Replacing only the
  prose range with each decoded edit recovered the expected Markdown bytes
  including frontmatter, table and image link. This covers one fixed source
  layout. The fixture has no general table parser or layout engine.
- The same experimental library writes and decodes the image records.
  Independent device validation of the flags, counters, coordinates, asset
  lookup, reflow and editability remains blocked. No physical tablet,
  companion app or cloud account participated.

## Paper Pro browser export on 2026-12-20

A user supplied a native notebook exported through the browser from a
reMarkable Paper Pro running 3.30.0.115. No companion app was involved in
the reported export. Account, Connect and cloud schema are unknown.
Only this export was used for the device observations below. No notebook
content or identifiers are included in the repository.

The format 2 archive contained metadata, content, a v6 page and a page-local
PNG. It had no pagedata member. The page contained 33 strokes, one image
declaration and two image items. One item had a deletion length and no value.
The experimental reader resolved the other to the PNG with 16 placement
floats. The four extra bytes on that placement survived a no-edit rewrite.
All image and stroke records matched byte for byte in that experiment.

**Blocked for writes.** The 0.8.0 wheel could not read the image records.
The pinned experimental reader preserved them but shortened the root text
record by seven bytes even without edits. Inspection found seven unread
bytes inside a paragraph style and three occurrences of unsupported style
code 10. The text includes formatting and deletion records outside the
Java fixture subset. Preserve the entire original archive. A successful
read of the PNG does not establish safe reflow, publication or editability.

Run this diagnostic on a trusted local file using the verified ZIP from
the image experiment. It compares raw scene records against an in-memory
rewrite. It never extracts or republishes the notebook.

```sh
PYTHONPATH="$work/images.zip/rmscene-$revision/src" "$work/env/bin/python" -B \
    scripts/remarkable/audit.py "$HOME/reMarkable Sample.rmdoc"
```

Expect exit 1 and a changed type 7 record with a delta of -7 bytes for
this sample. Exit 2 means the audit could not finish. Exit 0 only establishes
an identical scene rewrite. The PNG check verifies the referenced member
and signature, without decoding pixels. Both fixture modes exercise a
synthetic style with seven extra bytes. Image mode also checks a missing PNG.

## Preserving opaque styles on 2026-12-21

On the same Paper Pro export, the [run probe](../../scripts/remarkable/run_probe.py)
changed one word twice in memory. It used the experimental reader and
serialized only the nested list of text items. The original style list,
including the unsupported style codes and the seven extra bytes, stayed
opaque. The full rewrite in the previous experiment still fails.

```sh
PYTHONPATH="$work/images.zip/rmscene-$revision/src" "$work/env/bin/python" -B \
    scripts/remarkable/run_probe.py "$HOME/reMarkable Sample.rmdoc"
```

The probe first required the unedited runs to reproduce the entire page.
After each edit it checked the decoded text, ordered character IDs, formatting
markers and deletion records. Replacing the edited list with the original
list restored the entire page byte for byte. Both edits passed. The archive
digest was unchanged. Both fixture modes also passed with extended paragraph
styles and rejected a synthetic extension inside a text item that the writer
would have dropped.

This test selects a word within a single run on a single page and uses
synthetic counters. It writes no files. It cannot establish valid author
counter allocation across devices, whether the retained style data depends
on a deleted character, or how the tablet would reflow the text and ink.
This experiment alone did not establish automatic publication support.

## Reading native text on 2026-12-21

The server reads v6 root text from the retained format 2 archive. It orders
runs using both neighboring item IDs, counts Unicode scalar values and keeps
deletions and formatting markers in that order without emitting them. Every
text-bearing page starts with its own nil paragraph anchor. A literal LF
starts another paragraph with the page ID, author UUID and counter of that
LF. A new note uses UTF-8 and one LF between adjacent text-bearing pages.
Blank pages add no text. No visible characters yields no source candidate.
The original notebook remains available even when text decoding fails.

Limits per notebook are 65,536 runs, 65,536 lines and 1,048,576 scalar IDs
including tombstones. Missing or overlapping IDs, links into the middle of
a run, cycles and ambiguous order block conversion. The reader leaves
paragraph styles and geometry extensions in the original. A successful read
does not authorize a write or resolve a layout conflict.

Two browser exports from the same Paper Pro running 3.30.0.115 were checked
locally with Java 21 against the independent experimental reader above.
The second export had an extra blank page. The first page went from 18 to
19 paragraphs with the original 18 anchors and texts intact. After a JSON
round trip of the mapping, the server recovered the append with the test
source's opaque frontmatter and CRLFs intact. Rebinding and reading again
yielded no new edit. The source archives retained their original digests.
These observations cover tablet-to-server reads only. Neither export nor
any private identifiers are test resources.

## Offline typed notebook proposals on 2026-12-21

The Java writer accepts a stable document ID, page ID, author ID,
destination folder, title and timestamp to create a single scrolling
page. It projects literal UTF-8 Markdown, hides the BOM and frontmatter
and maps CRLF to LF on the page. The original source remains the common
base. The generated scene for a synthetic Unicode and trailing newline
case matched `rmscene` 0.8.0 byte for byte. This check covers a scene.
The generated format 2 manifest still needs a tablet import test.

For an existing document the writer first binds the retained scene to
the exact source map. It can change one paragraph, insert consecutive
paragraphs or remove one complete paragraph between two existing
ones on the same page, or append
paragraphs at the end of the final text page. A trailing newline already starts
an empty paragraph. An append can fill it, preserving its native ID
and assigning new IDs only to the new separators. Independent edits
to earlier paragraphs on the other side can merge with the append.
If the added text repeats the end of the note, a concurrent edit to
that ending needs review. The same applies if the tablet edit creates
the repetition. The local text alone cannot identify which copy to edit.
Different concurrent insertions, a split or an ambiguous page boundary
require review. A changed span uses the longest unchanged scalar prefix and
suffix, tombstones the removed IDs and assigns an unused author slot to
insertions. A stable operation UUID makes a retry reproducible. The
writer retains the other runs, styles, geometry, non-text records and
unrelated ZIP members. It updates known page counts for characters and
lines, then reopens the proposal and checks the complete mapping.

- For a local insertion, the unchanged prefix and suffix must meet at
  exactly one position. The proposal inserts new LF IDs before the
  existing separator. For an incoming insertion, every existing paragraph
  must keep its anchor, text and order. New paragraphs reuse the adjacent
  source separator, including CRLF. Independent edits on the other side
  are aligned with the original anchors. If they make the local position
  ambiguous, retain both versions for review. Splits, joins and insertions
  before the initial page anchor remain unsupported.
- A local paragraph removal must have exactly one possible position.
  The LF and every Unicode character of the paragraph must occupy a
  single run of consecutive native IDs. The proposal records their
  deletion and keeps the following paragraph's original separator.
  Incoming text must contain an explicit deletion record with that
  start ID and scalar count. Compare it against the original page and
  require every surviving line to be unchanged. A shorter download
  alone never removes a paragraph. Editing the removed paragraph on
  the other side, losing an end of the page or crossing a run boundary
  requires review. Document deletion remains a separate decision.
- Multiple task completions or reopenings on one page can share a
  proposal. The Notes checklist parser must identify the same tasks,
  marker offsets, nesting and assignments on both sides. Only the
  checkbox characters may change. A changed task with a repeated
  summary requires review. Each insertion receives its own counter
  under the operation's author ID.
- No visible change produces no proposal. A new empty projection, a
  split, a join, other changes to multiple existing paragraphs and
  an edit across inline formatting or deletion records require review.
  Check local paragraph changes against the last accepted version as
  well as the current page before publishing. A concurrent tablet edit
  can match one half of a local swap and hide the change of order.
- The source is bounded to 4 MiB on either side. The reader limits
  above still apply, including deleted IDs. An unknown record version
  on an edited page or exhaustion of its 255 author slots blocks insertion.
- [Two successive word edits](../development/REMARKABLE-RIG.md#test-edits-on-a-mixed-page)
  on each of the two private Paper Pro
  exports passed a local comparison against the pinned experimental
  reader. The edited text matched. Newline IDs, styles, geometry,
  opaque tails, strokes and PNG members were unchanged. Both input
  archives kept their original digests.

No private notebook or candidate was uploaded. An unchanged ink record
does not prove it will align with reflowed text. The writer only builds
offline proposals. Publication, safe layout, concurrent author allocation
and reopening edited content on the tablet remain unverified.

## Derived group previews on 2026-12-21

Java 21 with the `java.desktop` module in headless mode can render v6
version 2 strokes and axis-aligned, uncropped PNGs in group coordinates.
Each visible group gets a separate white-backed crop keyed by page, group
author UUID and counter. The preview respects visibility of ancestors, the
item order inside the group and explicit tombstones. It approximates pen
color and width and omits typed text and text highlights. It makes no
assumption about vertical offsets between groups anchored to text.
Eraser tools, unrecognized graphics records, unsupported transforms and
ambiguous drawing order in a crop block preview generation for that page.
Keep the original archive and report the error independently of other pages.

Per-page limits are 4,096 groups, 64 ancestor levels, 100,000 points,
32 MiB of PNG input including repeated placements, 16 million decoded
pixels and 8 million output pixels across up to 64 crops. Individual PNGs
are limited to 8,192 pixels per side. The renderer reads only checked
archive members, strips non-raster metadata before decoding and uses
memory-backed image streams. It requires no network, display or fonts.

The same two Paper Pro exports produced three byte-identical pairs of
anchored previews, with 27 strokes and a placed PNG, five strokes and one
stroke respectively. The added blank page produced none. A synthetic page
with a checkmark, table and second image rendered as one crop. These
observations establish neither tablet layout after reflow nor native writes.

### Portable previews for the test worker

For an incoming notebook, the worker renders visible groups in manifest
page order. It appends each PNG as an Obsidian-compatible file embed such
as `![[remarkable-<sha256>.png]]`. The filename comes from the PNG bytes.
The configured journal asset folder holds one copy per owner. Bare names
allow the Notes resolver to find the same attachment after a note moves.
If the name already belongs to different data or a deleted asset, the
transaction rolls back. Users can resolve an ambiguous name in Notes.

The private version 2 source map records the ordered page, author,
group, anchoring, stroke and image counts and attachment name for each
embed. Typed offsets cover the original Markdown prefix only. The worker
removes the exact mapped suffix before comparing text. Similar links
elsewhere in the document remain user text. An ink-only note has an
empty typed span list. The accepted native archive supplies the original
strokes, placements and image binaries for every crop.

A changed crop produces a new name. Old assets stay available to
historical revisions and retained conflicts. No cleanup is scheduled.
An edit to the mapped references, removal of the last visible content
or an unverified change to an annotated layout requires review. Keep
both copies to recover the original when text-only resolution is unsafe.
The worker commits the note, journal attachments, source map and native
archive together. Rendering is bounded to 16 graphic pages, 32 panels,
5 MB per PNG and 16 MB of PNGs per document. The existing asset and
vault quotas also apply. The worker never loads Markdown URLs.

### Markdown in Dagsverk notebooks

New publications render a bounded Markdown projection. CommonMark block and inline spans separate
ordinary paragraphs and list items from code and quoted examples. ATX
headings, subheadings, bullets, nested bullets and checkboxes use native
paragraph properties. The first is keyed by the nil item. Each later
property belongs to its preceding LF. Inline weight and slant changes
take their own scalar IDs, including the reset after each span. Highlighted
words use bold. HTTP links show their address. Local picture links become
captions on the text page.

One empty line between two top-level blocks separates them in Markdown.
It gets no extra native paragraph. The writer parses the complete body
before omitting the separator so a list, heading or fence retains its
original meaning. Leading, trailing and consecutive empty lines stay
visible, as do empty rows inside blocks.

The saved source map still stores one UTF-8 range for each real native
paragraph. Binding first tries the exact original line count. A shorter
map must match the complete set of omitted separators. Their byte ranges
stay in the source and their row numbers still count when locating
figures. When rebuilding a comparison, the separator follows the anchor
of the paragraph below it. A tablet insertion above that paragraph
leaves the original separator with its anchor. Imported notebooks keep
their native blank paragraphs.

When a local line differs only in colon escapes inside mapped bold or
italic text, the merge uses that spelling for the common line before
applying tablet edits. It checks the saved source and anchors first,
then binds the temporary spelling to the same native text. Literal
escapes in code, links and older notebooks stay significant. The saved
source changes only when sync accepts the result.

Long notes keep all their text on one scrolling page. Each new run of
characters or formatting switch follows the last scalar already written
and has an open right boundary. A later insertion references the two
existing neighbours of its gap. Splitting an old run retains its original
insertion history, including deleted IDs. A dependency on a future
character can leave just the end of the page visible in reMarkable even
though sorting the final sequence recovers every word.

On the first pass over a previously accepted note without a presentation
version, the worker checks whether it is still the original Dagsverk
publication. The saved operation ID must reproduce the original author,
first scene, metadata, page list and all existing figures byte for byte.
The local source, location, tracked dependencies and current provider
revision must still match. Only that proof permits reading newly recognized
local PNGs under the active selection and lease.

The update retires old glyphs and omitted separators with native deletion
records and retains all other paragraph IDs. A separate publication
path checks the complete preceding manifest and preserves each existing
picture and scene. Only the text
scene and page list may change alongside new picture pages. The normal
conditional root write, recovery receipt and readback apply. An unverified
copy follows ordinary reconciliation. The accepted base records the
presentation version so unchanged notes return to the fast path.

Advance `RemarkableMarkup.PRESENTATION_VERSION` whenever a change to the
outbound formatting rules can affect a published note. Keep the previous
projection readable for saved source maps. Test upgrades from that projection,
including the case where the new rules leave the note unchanged.

An older version on a confirmed Dagsverk creation queues a formatting check
even when both content revisions match. The scheduler skips its idle delay
after an upgrade but still honors the current lease, provider backoff,
selection, pause and manual mode. A live edit, move, unresolved receipt or
conflict takes precedence. The accepted formatting version survives ordinary
edits until a later pass evaluates the common source.

The check compares the accepted archive with the observed notebook and
matches paragraphs by source row. The writer can retire an empty Markdown
separator and reapply mapped styles. It checks the surviving IDs, styles
and source against the result. It preserves inline ink and picture layouts
by leaving those pages alone. An unchanged projection only updates private
state. Otherwise the worker sends the text scene through normal conditional
publication, records the version with the receipt and advances the accepted
version on confirmed readback. A formatting check grants no new file access.

Binding first accepts a byte-preserving literal projection for older and
imported notebooks. Otherwise the rendered text and mapped paragraph
styles must match the private source. A tablet checkmark changes the
single character in the existing Markdown marker. A word replacement
inside one mapped span keeps delimiters intact. Link targets and picture
references are protected. A change crossing a delimiter, moving an
unrecognized property or losing an anchor requires review. Retained
native formatting records remain in the scene. A local checklist update
advances the modified property timestamps without replacing unrelated
properties or image members.

A confirmed create records the notebook's origin in the private worker
state. When the entire notebook still consists of plain paragraphs, this
allows a later save to introduce a heading, checkbox or inline emphasis.
Literal imports and unrecognized properties stay outside this conversion.
For an emphasis-only change, the writer inserts formatting switches
between the original glyph IDs. When inserting paragraphs, each switch
consumes one native ID but adds no visible character. An existing final
newline stays attached to the first paragraph typed there. Changing the
kind or order of existing switches requires review.

When text changes beside a formatting switch, the position of the switch
determines which characters belong inside the Markdown delimiters. For example,
`**blue sky**` and `**blue** sky` have the same visible letters. In the
first case the closing switch moves by four characters. In the second
it stays in place. Dagsverk checks the offsets of all switches on the
line and inserts the new text between existing native IDs. On return
it uses those offsets to preserve the original delimiters. When a word
is removed, the same check keeps a space on the other side of the switch
intact. The deleted text must fit within one editable source span.

### Proposed native graphic pages

The [offline graphic check](../development/REMARKABLE-RIG.md#inspect-proposed-table-and-flowchart-pages)
keeps editable text and diagram source on the first page. Each supported block
gets an additional native image page in source order. Placing annotations
on a separate page avoids guessing how long text will reflow around them.
Source ranges use the original UTF-8 bytes and line anchors. Repeated
blocks have different image and page identities even for identical PNGs.
The candidate writer can verify a prose change independently of the
graphic page. A change of page identity, placement, source anchors or
the native image digest requires review.

The disposable worker stores a version 3 mapping with the block kind,
first and last native text anchors, line range, page and image IDs and
source, layout and image hashes. For diagrams the private mapping also
records the renderer profile. Older Mermaid entries lack a profile
and keep their original raster. The archive export includes these
fields. Before accepting either side, rebind the exact Markdown and
verify every mapped page. V6 pen records can be added or erased if
every other scene record is byte-identical and the visible pen order
can be rendered. Tables, linked images and older unversioned graphics
keep the existing preview attachments. For a diagram with a recorded
renderer profile, Notes reads the layers from the retained notebook.
Synchronizing a pen edit leaves the Markdown and its attachments alone.

The [diagram view](API-V1.md#view-diagram-annotations) draws the image
and transparent ink with the same page transform and crop. It checks the
original page, image, non-pen records, visibility and drawing order. If a
new layout fails validation, the last valid layers stay together and the
owner can compare the retained notebooks. A changed source needs stable
surrounding text on both sides of the fence. Ambiguous occurrences are
shown separately. A reordered diagram never inherits another page's ink.

During portable restore a private index associates a note with the saved
mapping. Multiple mappings for the same entry disable the lookup. Each
read checks the recovered files, binds the map to the importing owner and
validates the complete notebook outside the transaction. The index creates
no credentials, selection or worker entries. The original recovery files
remain unchanged for the next export.

Inserting or removing prose above a graphic can shift its source range. Find the
original start anchor in the new text and require every row to retain
its anchor in sequence. Check the new Markdown context as well. Adding
a row, absorbing the table into adjacent prose or enclosing the block
in a code fence requires review. A line shift alone keeps the image,
placement and any ink on its separate page.

The same rule permits an append to the scrolling text page when
every following page belongs to the saved graphic mapping in order.
Rebind the text and verify the complete graphic layout before accepting
the proposal. A blank sheet after a table is ambiguous. Even an image
that looks identical to a generated graphic needs a matching map.
Appending a row to the table itself still requires review.

The isolated worker can update a generated table or diagram when its
literal source changes on either side. It checks the original native
members and requires the same kind, anchored rows and raster
dimensions. The affected graphic scene must still match the original
unannotated scene byte for byte. The publication plan checks the old
image and layout hashes against the pinned cloud index and permits only
the specific replacement PNG. Neither the filename nor the placement
changes. An overlay, a resized raster or unsupported syntax retains both
versions for review. Other image pages keep their native data.

### Local image dependencies

On first publication of a selected local note, the worker recognizes
local PNG embeds in ordinary paragraphs, list items and checklists. Both
`![Map](../photos/City%20hall.png)` and `![[Plan.png|200]]` can follow
prose on the same line. One line anchors one picture. A numeric width or
width and height bound its native placement, preserving aspect ratio and
the original bytes. Code, quoted examples, HTML attributes and external
addresses never trigger a download. Resolve an ordinary relative path
from the note. Journal references under `assets/` also consider the
configured asset folder. Wiki names must identify one file under the
same rules as the Desktop file resolver. Ambiguous references, excluded
subtrees, configuration files and missing dependencies block the note.
Resolving a reference does not select its folder or any other file.

Before the first publication, a missing, ambiguous, excluded or unreadable
PNG blocks the entire proposal. Report `ATTACHMENT` for that note and
resolve the dependencies afresh on the next pass. Repairing a linked file
or removing a duplicate name can leave the Markdown validator unchanged.
Keep the reserved notebook ID across these attempts. The existing quota
and unsupported Markdown checks still apply.

The private map records the source asset ID separately from the image
ID used by the tablet. The worker rechecks the owner, selection,
resolution and content hash during staging and before the root update.
The pending receipt records the exact dependencies sent so a newer
local edit remains pending after a restart and readback.

Shifting a link by inserting or removing text also requires an existing private
mapping for every image. The same links must remain in the same order
at their original native anchors. A checkbox beside an embed can change
without replacing the image. Changing the target or dimensions requires
review.

An accepted tablet edit updates the stored link positions alongside
the baseline. Older work records may still have the original line
numbers. Match their ordered file identities, hashes, references and
dimensions against the bound baseline before reading replacement PNGs.
The native figure anchors determine where each link belongs.

For a later PNG edit, the accepted source map and the private work record
must agree. Resolve only the original links and check each file ID before
reading the bytes. The isolated worker replaces a changed PNG only when
the link, source file identity, dimensions and original unannotated
placement still match. It first verifies the new image can be rendered.
A different file at the old path, a changed link, a malformed image,
resizing or annotation retains the previous layout for review.
A new notebook received from the peer can contain
literal links, but the worker never follows them to publish local bytes.
Generated preview names are reserved for their original source map.
Local dependencies share a 16 MB input budget with a 5 MB limit per
file. Generated graphics and local images together have the limits below.

### Rendering and limits

The server uses its existing CommonMark parser to identify top-level
paragraphs and closed Mermaid and PlantUML fences. Simple pipe tables use literal
cell text and explicit outer bars. The separator supports left, center
and right alignment. Tables allow eight columns and 24 displayed rows
within a 1,400-pixel text area.

The server's `dagsverk-epaper-2` renderer parses a limited literal grammar.
It accepts small Mermaid flowcharts with branches between adjacent ranks
and simple PlantUML sequences and class associations. It also lays out a
single Mermaid loop of 3 to 10 boxes around the page, with one optional
input in the centre. Each arrow must clear unrelated boxes. Disconnected
loops and extra branches remain literal. Existing `dagsverk-epaper-1`
figures retain their original PNGs and mappings. Parsing the entire
fence produces a list of text labels and indexed arrows. Only those values
drive drawing. There is no script engine, preprocessor, network client,
user-provided path or SVG interpreter. Java2D produces PNG directly on
white using the two digest-checked Liberation Sans fonts shipped with
the PDF viewer. A diagram has at most 16 nodes, 24 edges and 4,096
UTF-16 units in a fence of at most 25 lines. The layout caps the raster
at 1,392 by 1,760 pixels. The painter has two concurrent slots and an
eight-second deadline per note. A timed-out worker retains its slot
until it exits. An invalid first projection stays literal. A change
that would invalidate a mapped graphic requires review, even at the
same dimensions if the scene has handwriting.

Generation uses the headless Java 21 desktop module. Table rendering
still uses installed fonts and can differ across hosts. The accepted
image bytes and hashes are retained. Generation allows 256,000 UTF-16
units, 8,192 newlines, eight images and eight million output pixels per
note. Longer documents keep their literal typed projection when the
text codec accepts them. No tablet compatibility is inferred from the
independent reader.

## Comparing exports

The [packaged export checker](../development/REMARKABLE-RIG.md#compare-native-exports-locally)
reconstructs the saved paragraph mapping through JSON at each step,
rebinds the changed Markdown and checks for a no-op on repeat read.
For the device kit it compares the reconstructed bytes to the expected
source after each edit, including changes later undone.
It checks notebook identity, the existing page sequence and the same
author slot assignments. An additional author is permitted. It compares
the ordered native record bodies, including unknown records, styles and
geometry. The root text sequence and the character and paragraph count
fields are allowed to change. The check covers paragraph anchors and
decoded text within that sequence. It cannot certify character-level
editing history or author allocation on other devices.

For each adjacent pair the report breaks down the original pages by
ordered stroke, image declaration, image item, glyph and scene tombstone
records. These checks include the complete record bodies. It also compares
the ordered live image placements by item, asset, member and vertices, and
the distinct linked PNG members by name and exact bytes on each page.
These counts explain differences without printing names or identifiers.
An empty category on both sides is omitted. A change in record order
across categories still matters in the complete scene comparison.

Any difference in the rendered group panels, additional pages, other
scene data or other archive members requires review. This includes
metadata and unreferenced files. ZIP compression and entry timestamps
are outside this comparison. Keep all originals.

The separate ink-only comparison has no text mapping. It counts strokes
in visible rendered groups and checks the entire scene bytes on every
original page. A deletion can change history while restoring an earlier
preview. The ordinary text check still requires a typed baseline.

Keep the original exports immutable. Run this JDK 21 diagnostic locally on
two exports of the same synthetic notebook after an intended text-only edit.

```sh
java scripts/remarkable/ArchiveComparison.java before.rmdoc after.rmdoc
```

The comparison reads ZIP entries without extracting them. It checks names,
payloads and the ordered raw scene records, including unknown headers. It
reports the number of changed root text blocks. Inspect root content separately
for changed styles, layout and IDs. A zero exit only means that no other
payload changed. ZIP metadata is outside the comparison. A changed timestamp
inside document metadata or a changed page counter also requires review.
Diagnostic limits are 10,000 entries, 256 MiB expanded total, 32 MiB per
scene and 100,000 records per page. Tests change an ink block, pagedata and
a page name separately to check refusal.

## Dependency review

Reviewed project documentation on 2026-12-20. The offline tests executed the pinned rmscene wheel,
the experimental MIT source revision above and packaging 23.2. No third-party source or runtime
has been added to the server. Preserve upstream license and copyright notices
if MIT code is incorporated and review transitive dependencies before packaging.

| Reference | License reported upstream | Decision |
| --- | --- | --- |
| [rmscene](https://github.com/ricklupton/rmscene) | MIT | Python fixture oracle. The observed unknown-header rewrite blocks whole-page updates. |
| [rmc](https://github.com/ricklupton/rmc) | MIT | Python rendering reference. Its documented mixed text and stroke positioning issue rules out relying on its previews as layout evidence. |
| [rmapi](https://github.com/ddvk/rmapi) | AGPL-3.0 | Maintained fork of a Go client. Exclude destructive force uploads. Do not bundle or port code without license review. |
| [rmapi-js](https://github.com/erikbrinkman/rmapi-js) | MIT | Archived JavaScript client. Compare generation handling against Primstav. Avoid adding a JS runtime to the server. |
| [rmsync](https://github.com/madhavsuresh/rmsync) | [MIT](https://github.com/madhavsuresh/rmsync/blob/main/LICENSE) | Swift staging and review reference. Its macOS daemon requires a separate lifecycle and user-mediated pulls. |
| [Obsidian synchronizer](https://github.com/dsebastien/obsidian-remarkable-sync) | MIT | Consult rendering and import workflows only. An Obsidian plugin cannot run inside the Java server. |

## Client registration for #830

The community clients pair with a user-provided code. During registration
[rmapi](https://github.com/ddvk/rmapi/blob/master/api/auth.go) describes
the device as `desktop-linux`. The [rmapi-js registration options](https://github.com/erikbrinkman/rmapi-js/blob/main/src/index.ts)
default to `browser-chrome` and warn that an invalid description can be
rejected. The returned device token supports subsequent authentication
without running either desktop client. These are source observations only.

There is no verified server category for Dagsverk. Before enabling a
connection, confirm an appropriate client description and the identity
shown to the account owner during pairing and revocation. Do not silently
fall back to another application's identity. Browser export of a notebook
provides no evidence about registration or cloud authorization.

## Unofficial transport decision on 2026-12-21

Reviewed [hafacc/rmapi at 12feaaa](https://github.com/hafacc/rmapi/tree/12feaaabce06a6eef94cca9d4f0e036b7bea39d6)
([MIT](https://github.com/hafacc/rmapi/blob/12feaaabce06a6eef94cca9d4f0e036b7bea39d6/LICENSE)).
The repository lists rmapi-rs 0.1.3, rmapi-js 15.0.0 using the Rust core
through WebAssembly and Android bindings. Its offline library maintains
an account copy and handles publication itself. Dagsverk needs a selected
set and durable operation receipts tied to owner transactions. Use its
[wire protocol](https://github.com/hafacc/rmapi/blob/12feaaabce06a6eef94cca9d4f0e036b7bea39d6/rust/src/raw.rs)
as a reference. The adapter uses the existing Java HTTP and JSON libraries.
It adds no Rust, Node, WebAssembly or native runtime to the distribution.

The [maintained registration client](https://github.com/hafacc/rmapi/blob/12feaaabce06a6eef94cca9d4f0e036b7bea39d6/rust/src/auth.rs)
defaults to `browser-chrome` and points users to
[desktop pairing](https://my.remarkable.com/device/desktop/connect).
The adapter uses that single description, identifies its HTTP client as
Dagsverk and has no fallback identity. A one-time code is exchanged once.
Only a provider-accepted device credential may identify an account. Token
claims correlate the device and account and grant no Dagsverk permissions.
The provider may grant account-wide access. Selection is local policy.
Pairing grants no official partner status and establishes no Connect eligibility.

The current endpoints are fixed to the reference client's token service
and European sync service. The raw protocol returns a single root index.
Validate every entry, including opaque ones, and check the root before and
after enumeration. Version 3 indexes address the sorted child digests.
Version 4 indexes address the exact index bytes and declare counts and sizes.
Download all verified members of a selected notebook into private temporary
storage, recheck the root, and retain the resulting archive. Failure,
missing members, revocation and partial responses cannot establish deletion.
An unknown index format blocks the operation.

Tests used a simulated exchange for code rejection, token reuse after
reconstructing a client, renewal, revocation, provider delays, stale roots,
incomplete indexes and corrupt downloads. The HTTP adapter permits only
the two token exchanges, explicit reads, named content-addressed uploads
and a generation-conditional root update. File PUTs include the filename
and CRC32C. A root PUT has a JSON body with the observed generation,
candidate hash and broadcast flag. Redirects and automatic retries are
disabled. Pairing, region support, account identity, revocation and
concurrency have **not** been validated against a live account.

### Guarded publication

Publication requires an explicit write-capable exchange. The writer
preserves the pinned index format. Schema 3 hashes ordered child digests
and uses the directory kind for items. Schema 4 hashes the exact bytes
of the sorted manifest, declares the entry count and aggregate size,
and uses kind zero throughout. The [reference implementation](https://github.com/hafacc/rmapi/blob/12feaaabce06a6eef94cca9d4f0e036b7bea39d6/rust/src/raw/index.rs#L885-L930)
uses `.` for the root header and the document ID for the item header.
The worker refuses to change an item whose index format differs from
the account's root. A schema change during readback cannot confirm a write.

The in-memory service exercises both formats, including unrelated
entries, generation races and recovery from a lost commit response.
The [isolated rig](../development/REMARKABLE-RIG.md) exercises the following
sequence on synthetic documents, including the packaged HTTPS client.

1. Pin the account, item ID, expected item revision and root generation.
   Creation requires an absent ID. Check both ancestor chains for moves
   within the mapped tree. Keep unrelated root entries byte-addressable.
2. Check the caller's lease before staging each changed blob. Retain every
   other member. Check the root again and persist the operation receipt
   before the conditional root update. Send that update once.
3. Read a fresh index after a successful or lost response. Verify an
   advanced generation, the expected item digest, a digest covering the
   canonical member names and sizes, and each member's actual bytes.
   Another document can change in the meantime. A missing, different or
   inconclusive result cannot advance the accepted baseline.

## Common copies and worker recovery

The worker primitives are exercised against a simulated service.
A mapping belongs to the Dagsverk
owner, verified cloud account, vault collection and stable entry ID.
The worker allocates a remote UUID before attempting creation. A title
or path match never establishes identity.

The current vault version records changes in the same transaction as
canonical content and namespace updates. A worker compares individual
entry validators to coalesce unsent edits. A private work row holds
a five-minute lease. Rechecking the lease, current selection, account
state, connection generation and restore generation fences old workers.
Cloud requests and native conversion run outside the owner transaction.

Before the conditional root request, retain the proposed notebook, exact
Markdown, versioned source map, entry validator and receipt. Recovery
checks the actual remote manifest and members, even after a new worker
takes over. Only the **sent** version becomes the common copy. A newer
local edit stays pending. Explicit rejection releases the proposal.
An inconclusive outcome retains it and prevents another creation.

Common copies and unconfirmed proposals remain independent of note
revision cleanup. They count toward attachment bytes and the owner's
Notes quota. Replacing a copy and applying inbound Markdown through
the normal vault writer are atomic. Quota failure rolls back both.
The [portable recovery files](#portable-recovery) preserve these copies
without enabling outbound work on the receiving account.

The three-way comparison uses native line identities and byte ranges.
Independent paragraph edits can combine. An overlap, reordered page,
ambiguous change of structure or proposed text reflow on an annotated
page requires review. The comparison never interprets a failed download
as a deletion. A missing or deleted document does not remove its peer.

When a tablet edit deletes a paragraph, the comparison checks the page,
author and counter of that paragraph against the text references of
visible groups and their parents. A surviving picture or pen mark that
still references the deleted paragraph requires layout review. This also
prevents an automatic restore from silently adopting the changed layout.
The owner can accept the current notebook intact after inspecting it.
The check uses the native records in the retained and current archives.
It makes no assumption about the tablet's fallback placement.

### A bounded pass in the test service

The pass starts with an owner snapshot and a fresh cloud root. It
visits included entries once in parent-first order, skipping excluded
subtrees unless a deeper explicit rule selects a descendant. A private
mapping for the vault root owns the dedicated Dagsverk folder. Only
confirmed parent IDs can receive children. An individually selected
entry with an unselected parent goes directly under Dagsverk.

A pass starts at most 50 operations and stops starting more after two
minutes. The owner schedule remembers the first deferred entry by its
local ID. A replacement worker can continue past a group of broken image
links without spending every pass on the same files. It rechecks parent
folders against the latest cloud root before touching any children.
The next sweep starts at the beginning when the entry has gone, the
selection or connection changes, or the worker reaches the end. Incoming
discovery has its own cursor. A deferred cloud edit still counts as
work to do when a competing worker holds the lease and the local note
has no changes. The last successful sync time stays visible.

Unchanged mappings require no claims or new copies. A pending
root request is reconciled before considering new work. Text conflicts
retain the local source at detection, the complete remote archive and
the preceding common copy. Other documents can still progress.

### Restoring a selected notebook

Deleting the cloud notebook keeps the Dagsverk note selected. When
the owner has an accepted native baseline, the worker republishes
the saved note under the same document UUID. A trash parent or explicit
deletion flag requires a complete verified notebook. If a peer purged
the document, require two complete, matching observations of the same
root, with no item under its ID or alias of the previous revision.
Use a conditional create for that ID only. A failed member read, partial
index or unconfirmed publish never authorizes a create.

Recheck the selected parent chain, note version, attachments, account,
lease and root before publication. Restore the native page identities
and preserve unmodified members, ink and picture mappings. When a peer
edited the document before trashing it, retain the latest differing
native archive as `previousTrash` in private recovery storage. Charge it
against quota before committing the root. Only successful readback
retires a held comparison into the previous pair. A live peer edit
still needs the usual review. Unsafe layout changes, missing folders,
trashed folders and moves outside the mapped tree remain on hold.
Pausing or excluding the note prevents restoration. No document
deletion is propagated.

The H2 and PostgreSQL scenarios exercise hierarchy, pause, future
descendants, simultaneous independent edits, overlapping edits, lost
response recovery, a blocked empty source, a second unaffected note and
an idle pass. Manual selections wait for **Sync now**. Automatic selections
let the server pick up saved edits and periodically check for peer changes.

### Names and moves

Record both the vault name and the cloud name relative to mapped parent
IDs. Remote titles are untrusted strings. Use an ordinary portable leaf
where possible, a stable short ID suffix on collision and an ID-based name
for unsafe or reserved paths. A local suffix need not appear on the tablet.
Never identify a notebook by matching a filename.

A local move can share a conditional root update with an independent
text edit. A remote move passes through the vault's ordinary association
and path checks. Moving a folder cannot drag excluded documents with it.
The destination must remain selected. A journal rename cannot silently
change its day or week. If both sides choose different destinations,
retain their names and request review. Neither a move out of scope nor
an exclusion deletes anything.

A directly selected note can leave a folder after the folder leaves
the selection. Check every former ancestor back to a confirmed folder
against the exact cloud revision in the last accepted mapping. Refuse
missing, changed, pending or disputed ancestors. Such a path can only
be used to move the selected item out. It never enables imports or new
destinations. The dedicated folder receives the note if its local
parent is outside the selection.

Before renaming or moving a cloud folder, follow parent IDs upwards
from excluded entries and tombstones. A peer can move a whole branch
without changing the notebook at its leaf. Reuse a saved parent only
when that entry's revision still matches the observed index. Read the
index and metadata of a changed entry or a newly encountered ancestor,
never its pages or attachments. A missing entry retains its last known
path. An unconfirmed write protects both possible paths until readback.

Each pass checks at most 100 new headers for folder moves. Walk excluded
IDs in order. If the budget runs out, keep the first unfinished ID and
a validator on the folder's private work record. A replacement worker
can resume at that ID only for the same folder, connection, selection,
root, index and mapped parent links, including unconfirmed moves.
Recheck a partial chain from its leaf. An earlier folder held for
review must leave the next pass available to the unfinished rename.
The cursor grants no authority to send a request or advance a baseline.

Hold a rename for review if it would carry an excluded entry along,
a header is unreadable or a single branch exceeds the entire budget.
This can delay a rename in an unrelated branch. No peer names or paths
appear in the warning. Ordinary note edits remain available.

Moving a note out of a selected folder or sending it to the trash
can end its inherited selection without changing the folder's own
entry or any explicit rules. Before staging each file and again when
saving the root request, check the vault generation under the owner
lock. If it changed, verify that every entry selected at the start
of the pass is still selected. If one has left, defer the rename and
recheck the new exclusions before trying again. An unrelated save
does not cancel the rename. For incoming folder moves, check the
current local subtree under the owner lock before changing any paths.

After a rejected update or a successful write followed by another
client's change, check the confirmed folders against the new cloud
index. A changed or missing ancestor invalidates its whole branch for
the rest of the pass, even when a child's own parent ID is unchanged.
Finish checks in unrelated branches and restart at the top on the next
pass. If a move would take a note outside its selection or move excluded
children, preserve the local tree and show the folder for review. A held
folder alone does not put all its descendants on a five-second retry
loop. Their queued edits remain visible and the ordinary poll can pick
them up again when the folder returns.

### Newly discovered notebooks

The cloud root is flat. To find new children of enabled destinations,
the test worker reads index and metadata records for previously unmapped
objects. This can expose the names and parent IDs of unrelated items to
the client. It does not download those notebooks or their image binaries.
Mapping is by verified account and document identity, never by title.
Every previous mapping, including an excluded, missing or pending entry,
reserves its remote ID against duplicate import.

Only a confirmed selected folder can receive newly discovered notes.
The dedicated root on its own does not enroll anything else. A scan
inspects at most 100 headers or ten candidate items and carries a cursor
to the next batch. A newly imported folder must be confirmed before its
children become eligible. Unreadable headers cannot imply deletion.

For a first import with no earlier Markdown, first validate the visible
text as a literal body. Then try conventional Markdown for native
headings, subheadings, bullets, nested bullets, checkboxes and simple
emphasis. Reparse the complete candidate with the outbound projection.
Accept it only when the text, paragraph styles and inline switch
positions match on every line. Otherwise import the literal body.
Mappings already established for other notes are never rewritten by
this step. Existing task creation and reconciliation rules still apply.

When a mapped notebook gains a paragraph, the same check applies to the
new text, including the first text typed into an existing blank line.
Restore the authored Markdown of existing paragraphs first. Spell the
new native styles with conventional delimiters only if the complete
projection reproduces every native word, style and switch. Otherwise
retain the visible text of the additions. The automatic merge and the
explicit comparison use the same conversion before task reconciliation.

Before downloading and again at commit, recheck the connection, scope,
destination ID and validator. Validate and map the native bytes outside
the database transaction. Create the ordinary Markdown note, linked tasks,
private companion and accepted mapping atomically. A date-shaped title
never implicitly acquires a journal binding. Ambiguous, unsupported or
over-quota documents remain in the cloud.

### Background coordination

The packaged server scans paired owners every five seconds. A saved,
active selection with automatic sync enabled authorizes recurring work.
The worker picks up committed vault changes on its next sweep and backs
off between cloud polls when idle. New selections default to automatic
sync in Desktop. A selection saved before this option existed remains
manual until its owner enables automatic sync. Pairing alone selects
nothing. A restore pauses saved rules.

A one-time request is consumed when the scheduler grants the lease.
It is valid for five minutes and carries the selection fence and vault
snapshot from the confirmed status. Manual and targeted requests
recheck the initial inventory before cloud access. An expired worker
cannot silently restart a manual pass. The next request can resolve
a retained receipt by reading the provider.

The coordinator visits bounded batches of owners and permits two
concurrent passes per replica. Each pass claims a six-minute owner
lease, in addition to the shorter entry leases. Entry claims, cloud
access and acceptance check the current owner lease and selection.
Changing the connection, changing the scope or restoring the instance
fences earlier work. Network access never holds the scheduling lock.

After a successful change the next cloud check is due in 20 seconds.
An idle library is polled at increasing intervals up to ten minutes.
Temporary failures wait at least 15 seconds and respect the
provider's retry delay. Account throttling and its displayed reason
survive a selection change or a fresh pairing to the same account.
A rejected credential fences the device until a new pairing succeeds.
The replacement device can then reconcile without a further delay.

A deleted selected entry stays in the Notes trash with its stable
identity and private mapping. Review uses the retained parent IDs,
including for recursive deletion. Restoring the entry can reuse the
existing notebook. Pausing, excluding or disconnecting suspends work.
There is no cross-system delete request.

### Progress and manual refresh

The individual Notes action binds the stable note ID into the pending
request's validator. A worker that only understands whole selections
cannot claim it. The worker follows the selected ancestor chain and
retains all existing mappings for move safety. Unrelated notebooks and
incoming discovery stay outside the pass. A partial pass leaves the
full selection due for a later check.

`GET /api/v1/remarkable/sync` reports the paired owner's current selection.
It uses the vault and private work records without opening notebooks or
contacting the provider. The queued count includes folders and notes, and
excludes the private destination. Review items have local names and entry
IDs when available. The blocked count covers incoming notebooks that
could not be imported. A successful pass records cloud acceptance only.

Use the response ETag for later pages and `POST /api/v1/remarkable/sync`.
The Notes menu adds `entryId` to request an earlier pass for one selected
note. The owner transaction rechecks membership, including inherited
selection and exclusions. This request cannot add the note or change the
automatic setting. My Account requests the full saved selection.
The command records the request before waking the scheduler. A new claim,
scope change, local edit or expired lease invalidates the earlier snapshot.
After an uncertain response, read the current status before deciding
whether to request another pass. A read-only session can examine progress.
The UI disables the command while edits to the selection are unsaved.
It also compares the saved selection revision with each progress response.
If another session changed the rules or connection, the owner must reload
the selection before authorizing it from that editor.
If more work remains after a bounded pass, the owner can request another.

### Comparing a held notebook

Open a selected note by its local entry ID. A comparison contains the
common, current local and observed cloud text bodies. Frontmatter, the
BOM and provider identities stay out of the review form. The server
checks the work record and selection before each request. If the
provider is unavailable or the notebook moved, the retained comparison
and its native files remain available while the connection is usable.
Only a verified, current observation can be applied.

Each side shows at most eight PNG panels and one MiB of PNG data from
one requested page. These are previews of supported groups. They do
not reconstruct the typed page or replace the original notebook. The
common, retained and observed native archives are private downloads.
Opening another page or downloading requires the comparison ETag.

When the common page has a mapped figure, the comparison also shows a
thumbnail of the current Dagsverk graphic. Tables and flowcharts must
still match the original kind and line range. A linked image must match
the original link, line and file identity. Read only that attachment in
an authenticated transaction, then decode and re-encode the raster
outside the transaction. The result is at most 512 pixels on its longest
side and contains no original PNG metadata. An unavailable graphic does
not hide the native versions. A comparison never places ink over a new
source graphic.

The comparison links to each affected graphic page. Two tightly cropped
previews can look identical after a move. Check the native page identity,
live placements, PNG bytes and corners before describing an image as moved
or missing. If another page occupies the same position, show the page
change. Neither an absent preview nor the presence of a PNG in the archive
is sufficient to determine whether an image is still placed.

The ETag covers each PNG already mapped to the note. The comparison uses
the current version of the original file if its link still resolves
unambiguously within the allowed scope. A missing, excluded, ambiguous
or replaced file counts as unavailable. The check reads metadata only.
Changing a linked image invalidates the previous decision even when the
Markdown stays identical. Editing an unrelated file leaves the comparison
valid. The server repeats this check when it applies the decision.

Desktop compares both text bodies to their last common version with
the bounded line comparison used for Notes revisions. It suggests
one-sided changes and leaves overlaps for the owner. Equal changes
appear once. If the display budget is exceeded the owner can still
edit the entire body. A truncated display never becomes the draft.
Only the final text goes to the server.

An explicit decision checks the latest cloud root and both document
versions. Choosing the cloud text updates the original note using the
canonical vault writer. Keeping local text or combining paragraphs
rebases on the observed cloud version. Only a later, guarded worker
may publish the result. On a single text page the reviewed draft can
change several paragraphs, insert lines and remove lines together.
Keep the root, align matching paragraphs, then pair replacements in
order. Retain original newline identities for surviving paragraphs.
New text, formatting switches and separators share a fresh author and
counter sequence. Read back the result against every expected anchor.
Mapped pictures must still be attached to their original source and
the preview references must match. Changes requiring reflow on ink
or movement of a graphic remain blocked.

Adopting the current notebook can succeed even when writing new text
would move ink on a page. The server must be able to reconstruct the
source against the observed notebook, preserve existing page identities
in order and bind the result to the native text. A layout conflict with
mapped figures also requires the original figure scenes and unchanged
linked PNGs. The comparison leaves every change for the owner to choose,
since even a one-sided edit may affect the drawing. A local version or
merged draft must pass a separate check that the proposed write leaves
the mapped figures and their ink intact. A later tablet edit invalidates
the comparison, even if all visible text is identical.

The worker can use this explicit edit only for the reviewed local
entry tag, cloud revision, native members and unchanged attachments.
Any later edit goes through the normal three-way comparison. Accepting
a new base or retaining a new conflict clears the previous approval.
If the owner explicitly chooses to stop syncing this note, a text
decision can instead save the chosen body locally. The server keeps
the pre-decision Markdown and current native notebook together in
private recovery storage. Keeping both adds the native notebook as a
separate `.rmdoc` next to the unchanged note. Both options exclude only
this note and leave the cloud notebook in place.

In addition to the active baseline and any unresolved comparison, the
server keeps the most recently resolved variant and prior common copy
under the owner's native storage quota. A subsequent resolution can
retire the previous pair. Retention is independent of the note revision
window. A quota error rolls back the entire decision.

### Portable recovery

Account ZIP files with private reMarkable data add an optional
`vault.remarkable` inventory. Each record names one allowlisted path,
byte length and SHA-256. Under `vault/remarkable/`, each selection has a
rule file and each mapped entry has a `mapping.json`. Its references
identify copies in adjacent directories. Each holds the complete
`notebook.rmdoc`, original `source.md` and, for a common or proposed
version, `spans.json`. Unconfirmed changes include the proposed operation
ID and observed hashes. A conflict carries the local and native inputs.
The account ZIP contains neither the paired device token nor its encrypted
envelope, scheduler leases or executable publication requests.

An uploaded archive is untrusted. Validate every file and store its bytes
as private recovery data counted against the owner's Notes quota.
Importing a replacement gives reMarkable a new generation while preserving
the vault identity used by existing clients. Imports never install
credentials, active selections, mappings or outbound jobs. Export the
account again to recover the retained files. Automated adoption of a
portable mapping requires separate validation against a live account and
is unavailable. See [instance backup](INSTANCE-BACKUP.md) for the distinct
whole-database recovery path.

## Remaining evidence for #827

1. Validate image writers, rendering and transport on actual samples.
   Recheck maintenance and licensing before selecting any dependency. Record exact
   commits or artifacts. Keep experiment dependencies out of production.
2. Start with the [mixed export comparison](../verification/REMARKABLE-CLOUD.md#native-records-on-24-december-2026).
   Record device, firmware, app, account conditions and schema for each
   new run. Import over USB, edit on the tablet and retrieve the archive.
   Repeat a paragraph edit against the same page and document IDs twice,
   reopening each time.
   Check editable strokes, erasure, movement, layers, image transforms and
   deletion, page operations, scrolling and reflow against retained originals.
3. On a disposable test account exercise two clients with stale document and
   root versions, a lost response, restart and offline tablet edits. Verify
   both variants remain recoverable without duplicate publication. Cloud
   acceptance alone cannot establish delivery to an offline tablet.
