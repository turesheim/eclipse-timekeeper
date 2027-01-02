# reMarkable cloud verification from 21 December 2026 to 2 January 2027

For [#827](https://github.com/turesheim/eclipse-timekeeper/issues/827),
[#830](https://github.com/turesheim/eclipse-timekeeper/issues/830) and
[#833](https://github.com/turesheim/eclipse-timekeeper/issues/833).
New selections in Desktop can sync automatically. These tests use
disposable data. No device and official-cloud combination has been
verified for production use.

| Evidence | What it establishes | What remains open |
| --- | --- | --- |
| [Paper Pro exports](#native-records-on-24-december-2026) and [offline edits](#offline-mixed-edits-on-24-december-2026) | The reader and writer preserved the observed picture and ink records. | Live delivery and reflow after synchronization. |
| [Scrolling text](#long-scrolling-text-on-30-december-2026) and [mixed sample](#mixed-device-sample-on-30-december-2026) | A tester reopened the edited samples on a Paper Pro. | Duplicate figures and their annotation positions across devices. |
| [Private Linux rig](#native-linux-rig-and-duplicate-figures-on-3031-december-2026), [recovery](#desktop-merge-and-recovery-on-31-december-2026) and [linked pictures](#linked-pictures-on-31-december-2026) | Packaged clients, a second writer and disposable cloud state exercised synchronization and recovery. | Offline reconnection through the official service. |
| [Version choices](#version-choices-on-1-january-2027) | A second client read back both whole-version choices and a subsequent merge. | Physical rendering and delivery to an offline tablet. |
| [Deleted paragraph](#deleted-paragraph-on-1-january-2027) | The server held a picture and a pen mark for review even though both previews matched. | How a tablet places a group after its paragraph disappears. |
| [Fjordtur](#fjordtur-on-1-january-2027) | A native checklist addition and completion updated the same task in Desktop. | Physical display of the notebook and edits on a real tablet. |
| [Offline rendering](#offline-rendering-on-2-january-2027) | rmctl showed the new spacing, checkmarks, pictures and separate ink edits. | Firmware layout and editing after synchronization. |
| [Provider attempt](#provider-attempt) | The test account without a linked tablet could not pair. | Linked account setup, token reuse, revocation, concurrency and subscription requirements. |

## Isolated service

Follow the [rig instructions](../development/REMARKABLE-RIG.md). The
test environment was Ubuntu 26.04.1 x86-64, bubblewrap 0.11.1, Python
3.13.18, JDK 21, rmfakecloud v0.0.34 and Dagsverk 75d33195
(distribution SHA-256 `17b0fdef58eb748633431fc45f25dcccc35727ffb61897bfcb2eaac5fa14c810`).
The full mixed scenario used the pinned experimental image reader
814a313c. The two-client experiment also passed with rmscene 0.8.0 alone.

| Exercise | Observed result |
| --- | --- |
| Fresh home and clean fixture venv | The digest-checked download started without external account details. First login created the synthetic user. Seeding verified all generated notebook members. |
| Repeat provision and restart | Setup kept the library and secrets. A new client process used the saved device to renew its session. A second seed was refused. The selected document still yielded text, ink and two image placements. |
| Persistent user service | The private HTTP socket served health and the console. After a systemd user-service restart the same synthetic device read the mixed fixture. No host TCP listener was required. |
| Disposable pair and replay | Two distinct `browser-chrome` registrations correlated to one synthetic cloud account. Reusing a code failed. The empty schema 3 root lacked a hash. The production reader refused to infer a usable index from it. |
| Stale update and uncertain receipt | A fixture publisher discarded its successful response. A second publisher using the old generation received HTTP 412. A Dagsverk download pinned to the old index stopped. After restart, the first candidate hash and every selected member matched. |
| Second edit | The packaged reader mapped two successive native text edits. Rendered ink and image bytes stayed stable and the unrelated folder retained its root reference. The reader never requested that folder's members. |

These checks use the packaged Java protocol and document classes with a
local test exchange. The fixture publisher is separate from Dagsverk's
read path. The simulated loss discards the response at the caller.
The probe's private test token file does not exercise the server's
encrypted account storage. No measured result here verifies cloud TLS,
replica failover, real offline tablet merges, firmware acceptance or
subscription requirements.

## Packaged server and Desktop

Dagsverk 51ac0c9f (distribution SHA-256
`b97caafffbfc7f8ac1cd737a8f4831068aff636c3ee1a0d6a7271d25d7a2f1c5`)
used its standard HTTP client, H2 database and encrypted device store.
The test ran with a private TLS fixture and rmfakecloud v0.0.34. The
test-only TLS endpoint supplies the two cloud names inside an isolated
network namespace. The checks used real Dagsverk endpoints throughout.

| Exercise | Observed result |
| --- | --- |
| Desktop, Chromium, 1440 × 1000 px | After first administrator setup and sign-out, a regular API token opened Desktop over HTTPS. Pairing and checking the connection reported two entries. The saved folder and exclusion survived a reload. A new note inherited its folder's rule. |
| Separate writer | A second session moved that note outside the folder. The open editor retained its draft after the stale save. Reload showed the moved note outside the selection, the earlier selection intact and the note contents unchanged. |
| Account and permission checks | Replaying the one-time code failed without replacing a working connection. A second owner remained unpaired. A reader could not start a check. A stale selection save failed with HTTP 412. |
| Restart and re-pairing | With the original key, a restarted server renewed access and read the seeded index. Local disconnect blocked access. A fresh code for the same synthetic account restored access to the saved selection. Old selection validators still failed. |
| Key unavailable | A second restart with a different key required reconnection and still allowed local disconnect. |

This test uses generated credentials and the setup flow under
[the application instructions](../development/REMARKABLE-RIG.md#exercise-the-packaged-application).
The browser and API assertions cover selection and a read-only cloud
connection. They give no evidence of server publication, tablet reception,
provider-side revocation or Safari behavior.

## Guarded writes on the disposable service

The full clean-home test with `--images` and `--evidence` passed again on
Dagsverk 651b116c (distribution SHA-256
`6fa1414ca520d428bb489ae35a279ad6960cd3370e77de63bcd8bfb99e8f36e1`).
The disposable two-client step used the packaged schema 3 publisher
through a local test exchange. The application still uses read-only
transport for documents.

| Exercise | Observed result |
| --- | --- |
| Mixed notebook | A native paragraph patch changed the intended text. After dropping the root response a new client verified the saved receipt, manifest and every notebook member. Ink, image placements and the unrelated folder survived. |
| New destination | The publisher added a dedicated folder and a new editable text notebook under it. Readback matched the proposed notebook and preserved unrelated root entries. |
| Move and rename | A move between mapped folders retained the document ID, scene bytes and unrelated entry. The new parent and title matched the request. |

These operations were driven directly by the test probe. They do not
demonstrate live concurrency, background scheduling or tablet acceptance.

## Packaged worker on 22 December 2026

The disposable service check passed with Dagsverk 300aa36e
(distribution SHA-256
`619f4d6525b208881bcd5f0990c67a8f91589751414f2bda2c1df1753c1d549c`).
The test used two paired clients, the packaged vault and scheduler,
the test-only local exchange and an isolated H2 file.

- The worker created one destination, one selected folder and one notebook.
  An excluded sibling and every pre-existing cloud entry stayed untouched.
  A second scheduler could not claim the same pass.
- The service accepted a local edit. The test discarded the reply, closed
  H2 and advanced the fixture clock past backoff. A new worker reopened
  the database and confirmed the original notebook ID without a second PUT.
- The second client changed a checkbox while Dagsverk changed another line.
  Both edits survived, including the original BOM, frontmatter and CRLF.
  A repeat pass made no new publication. A later overlap retained the
  local bytes, left the cloud root alone and reported a comparison.

The test calls the scheduler directly. The packaged application, with its
normal read-only document transport, still cannot dispatch those writes.

## Fresh installation and publication checks on 22 December 2026

The [one-command setup](../development/REMARKABLE-RIG.md#start-from-a-clean-checkout)
ran from a Git archive of `a2e4b67e` with its matching distribution
(SHA-256 `09651ca47c70342e93792942753298bf1fd9aaee1af49f46ab5e0ba6b544d61e`).
It verified the Linux x64 binary, two Python wheels and the experimental
reader ZIP. The first run used `--save-downloads` and `--evidence`.
Reusing the four files with `--offline --install` passed the rehearsal,
restarted the private systemd user service and read its original mixed
notebook with the saved device. No personal account was used.

| Test | Observation |
| --- | --- |
| Independent image reader | The reader recovered the literal Markdown, two native image objects, exact byte ranges and expected page placements. |
| Periodic scheduling | Two workers with independent pools opened one H2 file. A local edit without a manual request advanced the root generation exactly once. |
| Paired peer | The peer read an isolated table, an original linked PNG and a flowchart under the selected folder. A prose edit left the graphic members unchanged. A repeat pass sent no additional root write. |
| Mixed import | The worker retained all original members and produced one portable attachment. Desktop in Chromium at 1440 × 1550 px showed the expected pixels and retained the exact PNG and Markdown bytes after transfer through the normal APIs. |
| Image dependencies | All 112 focused H2 and 71 PostgreSQL 18 checks passed, including exclusion, owner isolation, an image changed during staging, a later independent edit and a peer-authored reference. |
| Generated image update | Follow-up commit `03715cfa` passed 114 focused H2 and 72 PostgreSQL 18 checks. A local edit and a peer edit each replaced only the expected table raster. A later pass wrote nothing. Resizing or adding ink blocked replacement. |

The two pools ran in one JVM. This exercise does not establish process
failover or live provider behavior. The first Desktop run used a separate
application database. The packaged application remained read-only toward
the cloud throughout.

## Desktop and WebDAV on 22 December 2026

The disposable Desktop rehearsal passed with distribution `88d95515`
(SHA-256 `fb91776bdc34768065fa0bd10ff0325a0d48a16a222c722842e3225d535144eb`).
An offline run of `provision_rig.py --offline` with `--evidence` and
the extended harness from `c3a25dd3` passed against that same ZIP.

The worker used the device and folder selection saved through Desktop.
The application and worker took turns opening the original H2 file.
After a peer changed the heading, WebDAV saved a second-line edit with
the original local validator. The read-only request returned 403 and
a retry with the stale validator returned 412. A new peer session saw
both changes on the original notebook after a single root update. A
second pass left the root unchanged. The other six entries kept their
original hashes.

After restart, Chromium displayed both edits and opened the new mixed
notebook under the selected folder. The authenticated Markdown and PNG
responses matched the independent worker fixture byte for byte. Every
decoded pixel matched. The installed library separately passed the
read-only check with its existing device.

## Re-pairing and linked images on 23 December 2026

The offline Desktop and WebDAV rehearsal passed again on the full
server build of `087049fc` (SHA-256
`02b242fe4bc8f315ae19820950d6b6fbcf8ecd4cc467262e69c4ef0adc630354`).
The installed service also renewed its session and read back the existing
mixed notebook with the saved device.

With the focused package of `ed41e375` (SHA-256
`5559b2911003c5668b0524fdf7b5c3d136a9ac95b1888a5fa1b40f0c44aaa386`),
the worker changed a colour swatch in the original linked PNG. A separate
client downloaded the modified notebook. Only the intended PNG changed.
The image placement, all other members and the original Markdown were
unchanged. A second pass did not publish. The peer ran on rmfakecloud
v0.0.34. No tablet rendered or edited that image.

## Linked tasks on 23 December 2026

The offline `--evidence` rehearsal passed against the packaged web build
of `839ee00e` (SHA-256
`33bcaacea62e0d59fc9ace264988a8dc648f21a9f092fca854efadcf6bc98752`).
Before the editor fix, clicking two checkboxes converted dash bullets to
asterisks. The native writer held that multi-line rewrite for review.
With the fix, Chromium changed exactly two checkbox characters. An
independent client read the completed checklist on its original page and
reopened both tasks. The next two worker passes left the root unchanged.
After restarting Dagsverk with the same H2 file, a new browser showed both
tasks open. The original Markdown bytes, both task IDs and the complete
five-minute activity record matched. The disposable library used a second
rmfakecloud client to exercise the peer edit. Tablet behavior remains open.

## Local export comparison on 23 December 2026

The [packaged export check](../development/REMARKABLE-RIG.md#compare-native-exports-locally)
used `888ad409` (distribution SHA-256
`d21ac77b5710048d6e35363e7adde7a48a3dd39b13957a172e7f204da6eae76a`).

- Two successive synthetic heading changes kept all 11 paragraph
  anchors, three page IDs, both image placements and the same panels.
  The independent image reader verified all three archives. The final
  Markdown matched byte for byte. A wrong final source was rejected.
  Adding an opaque member or an invisible scene record separately
  required review despite unchanged text and visible images.
- The two private browser exports from the Paper Pro running 3.30.0.115
  returned REVIEW. All 18 original anchors survived, a nineteenth was
  added and all three panels matched. There was an extra page, a change
  outside the text sequence on the original page and three changed or
  new archive members including the new page. No expected final source
  was supplied. Both archive digests were unchanged after the check.

These checks cover local reads. The synthetic archives were never
imported onto a device. No private file was published.

## Desktop layout decisions on 23 December 2026

The clean offline `--evidence` run used rmfakecloud v0.0.34 and the
focused package of `52d1edd2` (SHA-256
`406476bd61fab9b550d8ceafd4e7331a85b7a0e515958d29a7967865f9fd7b6c`).
After the WebDAV merge, the peer appended a line with a Unicode character
after the final newline. The next two passes left the root unchanged.
Desktop showed the original edits, the new line and the final newline.

Changing a mapped PNG to another size held the note for review. A reader
could inspect the comparison but received HTTP 403 on a decision.
An independent writer changed the PNG again while the owner reviewed the
second page. The old decision returned HTTP 412, and Desktop required a
fresh choice. The owner kept both versions. The saved native file matched
the current notebook download exactly. The latest local PNG and Markdown
were unchanged and the comparison was no longer available.

The same stale-decision test failed on the previous package `e8f1f7f3`.
The server regression passed on H2 and PostgreSQL 18. Only the disposable
test worker could publish to the isolated library.

## Graphic comparisons and PostgreSQL recovery on 23 December 2026

The focused server package of `f7d25615` (SHA-256
`b2e82bdb410b65ce9deab0664f2cf3315157040afc2464fe3e97f68d631d50cf`)
passed the offline Desktop rehearsal. The comparison showed the changed
local route between the original and current native previews. After an
independent edit, the stale decision failed and the same page showed
the newer local image. Saving a separate copy retained the original
Markdown and the latest PNG. All 21 reMarkable Chromium cases and
three focused Linux WebKit comparisons passed over HTTPS.

The [isolated worker test](../development/REMARKABLE-RIG.md#exercise-worker-recovery-on-postgresql)
used that package with rmfakecloud v0.0.34 and separate temporary
PostgreSQL 17.12 and 18.7 clusters on Linux x86-64. Both runs passed.

- A second JVM stopped immediately after the server accepted the root
  update. Its lease excluded another claimant. After the simulated lease
  expiry the worker reopened the database, verified the exact source
  and original notebook identity, and sent no second mutation.
- Two periodic workers in a single JVM shared the database through
  separate pools. A local edit advanced the root once. The same tests
  for peer appends, retained conflicts, mixed imports and linked image
  replacement passed on both versions.

These results exercise worker process loss with the database and
rmfakecloud still running. They do not establish database failover,
operation on a NAS, a production cloud update or tablet compatibility.

## Insertions and synthetic device samples on 23 December 2026

The package of `6d2a480b` (SHA-256
`7a4134935440ec81b2e65809bcd29a03e9b6bb4e1f25c1bf1997d642468f5492`)
passed the isolated rmfakecloud v0.0.34 worker scenarios on H2,
PostgreSQL 17.12 and 18.7. Each run inserted a line above a table,
linked PNG and flowchart. The three native pages and image bytes
remained unchanged. A later insertion with a PNG replacement updated
the root once across two passes. In Desktop a subsequent resize still
required review and showed the inserted line in all three versions.

The [device samples](../development/REMARKABLE-DEVICE.md) were checked
locally using that package. The pinned image reader verified four
versions of the three-page notebook. A paragraph insertion increased
the anchor count from 11 to 12. Only the line numbers changed in
the private graphic maps. The second notebook retained eight anchors,
one ink and image panel and exact expected Markdown across two edits.
These are synthetic archives. No tablet import was attempted.

## Packaged Desktop and account recovery on 23–24 December 2026

The [private rig](../development/REMARKABLE-RIG.md) used the server at
`1503778d` with rmfakecloud v0.0.34 and synthetic accounts on Linux x86-64.
The following SHA-256 values identify the two distributions.

| Server profile | ZIP digest |
| --- | --- |
| H2 | `97d00b730a6c9f1edd7e2774d25d45bb8c679620f27a32eadf2e24f0b9e1fafa` |
| PostgreSQL | `7dc00e48888b438e44c8baffa1ee011e4d5e047cfa0506d120e1051608adc6fc` |

On 23 December, `--postgres-desktop` passed with PostgreSQL 18.7.
It allowed a separate worker to use the same database as the running
server. The journal scenario then passed with PostgreSQL 17.12 and H2.
The daily note and its week retained separate bindings despite sharing
a source ID. Two stale requests failed. The daily label, weekly merge
and event metadata matched the expected values and exact source bytes.

On H2 the harness discarded the response to a successful notebook creation
while a separate graphic conflict was open. A reader could export the
account but could not start an import. Import into a second account
required the preview validator. Repeating it returned the same receipt.
The re-export contained the exact native files, private mappings, conflict
and pending operation. Chromium rendered the drawing and both placed
images. The second account was unpaired and had no active selection.

## Encrypted instance restore on 24 December 2026

The [instance rehearsal](../development/REMARKABLE-RIG.md#restore-a-new-instance)
passed on H2 and PostgreSQL 18.7. Each run used the corresponding
distribution above and its own disposable service. The PostgreSQL
source and destination ran on separate clusters.
The synthetic administrator backed up the instance before the portable
import. A fresh instance with separate storage accepted the encrypted
upload. Confirmation blocked ordinary API requests until restart.
After recovery the re-export matched the source instance byte for byte
for all checked files. Pairing was required again. The original folder
selection and exclusion were paused. After explicit resume in Desktop
the isolated worker confirmed the already accepted notebook by reading
the cloud revision. It sent no mutation. The layout conflict remained open.

## Unsupported page and recovery on 24 December 2026

The [unsupported version test](../development/REMARKABLE-RIG.md#test-an-unsupported-notebook-version)
passed with Chromium on H2 and PostgreSQL 18.7 using the same two server
distributions. A synthetic peer supplied a supported text edit inside a
page with a deliberately unknown header. Two passes kept the local edit,
the previous mapping and the peer version intact. The worker uploaded
nothing. Desktop listed that notebook separately from an existing layout
conflict. After the peer restored its saved v6 page, the worker published
both edits in a single update. The separate conflict remained open.

The H2 run also passed with Linux WebKit 27.2 and a new browser context
for each session. Desktop signed in over HTTPS with an existing API token
after first-administrator setup. The test exercised pairing, folder
selection, note and task changes, both restores and the unsupported
page. The browser trusted a temporary certificate inside the test
context. No macOS Safari or physical tablet participated.

## Paragraph deletion in the device samples on 24 December 2026

The [local comparison](../development/REMARKABLE-RIG.md#compare-native-exports-locally)
passed with the H2 distribution above. The three-page sample went through
two heading edits, an insertion and an explicit deletion in order. The
number of anchors changed from 11 to 12 and back to 11. The final Markdown
matched the second edit byte for byte. The independent reader checked
the two graphic pages, their image bytes, source ranges and placement.
Substituting the older export with identical text for the deletion export
failed. No synthetic archive was imported on a tablet.

## Native records on 24 December 2026

The [packaged reader](../development/REMARKABLE-RIG.md#compare-native-exports-locally)
used the H2 distribution above without a server or network. Both private
browser exports came from the same Paper Pro on 3.30.0.115. No companion
application was involved. The account, Connect status and official cloud
schema are unknown. The comparison ran outside the test service.

The generated mixed notebook and both browser exports used format 2
containers, v6 scenes, image declaration tag `0x0e030300` and image item
tag `0x0f020200`. The generated container included pagedata. Neither
browser export included it. The generated page had one layer group,
one stroke and two placed PNGs. The original tablet page had four groups
and a scene information record. Matching record versions leave the tablet
import and rendering questions open.

| Original tablet page | First export | Second export | Comparison |
| --- | ---: | ---: | --- |
| Stroke records | 33 | 33 | Same ordered bytes |
| Image declaration records | 1 | 1 | Same bytes |
| Image item records | 2 | 1 | One empty item disappeared |
| Live image placements | 1 | 1 | Same item, asset, member and vertices |
| Linked PNGs | 1 | 1 | Same name and bytes |
| Glyph records | 0 | 1 | Added |
| Scene tombstone records | 0 | 1 | Added |

The independent image reader pinned above confirmed 33 strokes and
one linked PNG in each. Its no-op rewrite shortened the root text record
by seven bytes in **both** exports. The second page of the later export
rewrote identically. The originals retained their digests.

The packaged reader returned REVIEW. All three rendered panels matched,
but there were also changes outside the text, including an extra page.
No expected final source was supplied.

The synthetic test changed one graphic at a time. Each change required
review with exact Markdown readback. A PNG text chunk changed the linked
bytes on one page with identical placement and pixels. Moving the image
changed its placement and left the crop identical. Halving its width
changed both the placement and the crop. Replacing the image item with
a deletion left both PNG files in the archive and only one live placement.
No tablet import, live update or publication was attempted.

## Provider rejection in the disposable service on 24 December 2026

The [packaged application rehearsal](../development/REMARKABLE-RIG.md#exercise-the-packaged-application)
ran with H2 and server commit `1b80cdcb` from the offline kit. The
standalone ZIP SHA-256 was
`416b74998793f55f0cc2c8a02bd91e75b1c51d31cf472ff42b187b903f2e7ead`.

The server reused the paired device after its own restart. The rig then
restarted rmfakecloud v0.0.34 with the same library and a fresh signing
key. The Dagsverk encryption key stayed unchanged. The next check
returned HTTP 409 with a reconnection requirement. The stale validator
gave HTTP 412. A current request could not use the rejected credential.

A fresh code for the same account restored the two-entry index. The
original folder stayed paused and the other account stayed unpaired.
Local disconnect, another pairing and the separate test with a different
Dagsverk encryption key also passed. No production service was contacted.
The rotation affected all clients of this disposable server. Individual
device revocation and provider-side logout remain unverified.

## Offline mixed edits on 24 December 2026

The [packaged writer check](../development/REMARKABLE-RIG.md#test-edits-on-a-mixed-page)
ran separately on two Paper Pro 3.30.0.115 browser exports and on the
synthetic mixed notebook. It used the server from `6ef82739`, JDK 21
and experimental rmscene commit `814a313c92d65eb8c9e13f2557a168003aa60718`.
The server ZIP SHA-256 was
`968e4a9c1946aa20f076c36b6102cdcfde3eb12a9119df573e52f42a6b82ac7f`.

Both changes on each input preserved the neighboring character IDs,
style and geometry bytes, handwriting, placed images and previews.
The independent reader recovered the intended text and verified the
page counts and author list after each edit. The automatic merge held
all six proposals for layout review. The separate-page table notebook
and a Markdown file failed the mixed-page check as expected.

All three input notebooks retained their digests. The private exports
stayed outside the rig. This run used no cloud account and did not
test import, text reflow or editing on the tablet.

### Checking every export in order

With the same packaged server, the [device kit](../development/REMARKABLE-DEVICE.md)
matched all four expected Markdown versions of the three-page notebook
and both versions of the mixed page. The three-page notebook went from
11 paragraphs to 12 on insertion and back to 11 on deletion.

Repeating the second heading edit in place of the insertion had passed
the final-only comparison. With `--expect-step` the comparison stopped
at step 3. Replacing the last export with the earlier 11-paragraph
version also failed because the native deletion was missing.

## Pen edits on 24 December 2026

The [ink-only comparison](../development/REMARKABLE-DEVICE.md#compare-a-separate-handwriting-only-notebook)
read five synthetic v6 exports with the packaged server from `6ef82739`.
The pinned experimental rmscene reader generated the pen records.
Addition, movement, erasure of the new mark, and erasure of the original
left 2, 2, 1 and 0 visible strokes from a starting count of 1. The
original and fourth previews were identical. The comparison still
required review because their deletion histories differed. An unchanged
page passed. A blank baseline and a mixed page were rejected.

The [Desktop rehearsal](../development/REMARKABLE-RIG.md#follow-a-pen-mark-through-three-restarts)
used the same H2 distribution, rmfakecloud v0.0.34, JDK 21 and Chromium
156.0.8078.4. After an encrypted instance restore, a separate test client
added, moved and erased a blue arrow in a mixed notebook. Each step
changed the cloud root once. Two worker passes imported the exact page
without uploading. The previous PNG was still available. The original
check mark, authored text, placed images and their binaries survived.

The changed pixels stayed inside the expected arrow area on both
updates. Erasure restored the original PNG bytes. Desktop reopened the
note after each worker run and checked the Markdown and every pixel.
The synthetic move uses a new stroke and a deletion record. Real pen
gestures, firmware behavior and delivery to a tablet remain untested.

## Packaged verification on 25 December 2026

The following checks used Linux x86-64, JDK 21, Python 3.13, Node 24
and synthetic accounts. The isolated service was rmfakecloud v0.0.34.
The Desktop runs used Chromium 156.0.8078.4 or Linux WebKit 27.2. Each
server ZIP was checked against its adjacent digest before use.

| Check | Observed result |
| --- | --- |
| [Paragraph order](../development/REMARKABLE-RIG.md#check-repeated-and-reordered-paragraphs), `97a05df9`, H2 and PostgreSQL 18.7 | Desktop reopened both comparisons after restore. Two passes preserved the common, local and cloud versions without guessing which repeated line had changed. Only the equal-length case allowed a manual text choice. |
| [Attachment repair](../development/REMARKABLE-RIG.md#repair-a-linked-png-without-editing-the-note), `6ef82739`, H2 and PostgreSQL 18.7 | A truncated PNG stopped the first publication. Replacing the PNG alone published the reserved notebook once. The Markdown stayed identical and three unrelated conflicts remained. |
| Device rejection, test scripts `15fe481c`, server `6ef82739` | Chromium and WebKit on H2 and Chromium on PostgreSQL 17.12 repeated the key rotation and recovery check. A fresh pairing recovered the same index and the paused selection. |
| [Persistent console](../development/REMARKABLE-RIG.md#inspect-the-synthetic-account) | A private loopback bridge to the Unix socket let both browsers sign in, open Documents and reload the two seeded entries. A separate process used the saved synthetic device to read the index, text, pen mark and two images. |
| [Image placement](../development/REMARKABLE-RIG.md#compare-a-moved-and-a-missing-image), `1e24aa28`, H2 and PostgreSQL 18.7 | A moved picture with an identical crop and a deleted placement with its PNG still present looked ambiguous in the old client. Desktop identified the change on page two in each case. All 24 reMarkable browser cases also passed in Linux WebKit. |
| [Paragraph before an image](../development/REMARKABLE-RIG.md#continue-writing-before-a-separate-image-page), `87e02d37`, H2 and PostgreSQL 17.12 | Appending text kept the picture in place. A second pass left the index unchanged. Desktop still offered review for the subsequent resize. |
| [Folder move during a pass](../development/REMARKABLE-RIG.md#move-a-folder-between-two-notebook-updates), `4cdb11de`, H2 and PostgreSQL 17.12 | A peer moved Hill after the first write. The second edit stayed local. After restart, returning Hill delivered the edit to the same notebook. The folder warning cleared and three independent conflicts stayed open. |
| [Desktop guide](../user/REMARKABLE.md), `fff267c2` | Both browsers opened the packaged guide over HTTPS. Keyboard activation requested the expected GitHub page without a referrer or authorization header. The test intercepted the request locally. |
| [Pinned selection](../development/REMARKABLE-RIG.md#keep-one-note-when-excluding-a-folder), `4e3c9427`, H2 and PostgreSQL 18.7 | Desktop kept Tide selected after excluding Coast. A restarted worker moved and renamed Tide with one update. Wind stayed excluded and no other entry changed. |
| Direct worker tests, `4e3c9427` | 57 cases passed on each of H2 2.4.240, PostgreSQL 17.12 and PostgreSQL 18.7. They included the move of a pinned note, both possible locations after a lost response, a stale parent and independent replica claims. The direct harness omitted the HTTP and account archive tests. |

Chromium ran the image, append, folder and pinned selection checks on
both databases listed for each row. WebKit repeated those checks on H2.
The pinned selection run produced 29 Desktop screenshots per browser
and database combination. The two private Paper Pro browser exports
were checked separately offline with the `4e3c9427` reader. The 33 strokes,
placed image and three previews still matched. Both proposals preserved
the native records and required review. The input digests did not change.

The [clean setup](../development/REMARKABLE-RIG.md#start-from-a-clean-checkout)
used a Git archive of `4e3c9427`, an empty home, a cleared environment,
the four pinned offline downloads and a prebuilt server ZIP. It had the
documented system prerequisites but no checkout metadata, project
virtual environment, installed web modules or saved pairing. The
prerequisite check created no exports. Running the application rehearsal
without installation then exercised pairing, restart, rejection, recovery
and disconnect. All eight synthetic notebook exports and the server ZIP
passed their checksum checks. Only the owner could access the exports.
The rehearsal left no fixture credentials or service sockets behind.

The console check did not exercise a remote SSH client. The WebKit
checks ran on Linux. Safari on macOS, delivery to an offline tablet,
individual device revocation and the official service remain unverified.

## User-initiated transfers on 27 December 2026

The packaged server at `b677a757` ran on H2 with Java 21 and Chromium
156.0.8078.4 on Linux. The [isolated rehearsal](../development/REMARKABLE-RIG.md)
used rmfakecloud v0.0.34 and the packaged HTTPS client. A regular user
paired without an administrator-supplied key. Restart preserved the
connection. A read-only session could not request a sync.

The user selected **Trip log.md** and left **Keep local.md** unselected.
Cancelling the first confirmation preserved the progress validator.
After confirmation a separate client observed exactly two new items,
the **Dagsverk** folder and one editable notebook. It changed “Take
the map.” to “Take the compass.” in the notebook. After another restart
and **Sync now**, Desktop displayed that change under the same note ID.
The control note and unrelated cloud entries were unchanged. The cloud
generation advanced twice for creation and once for the peer edit.
The return pass made no further cloud write.

This was a schema 3 service. Separate simulated schema 4 tests at
`2d3b94af` checked creation, update, readback and a lost response.
Neither result establishes live service compatibility or tablet delivery.

## Automatic transfers with formatted tasks and pictures on 28–29 December 2026

The [isolated rehearsal](../development/REMARKABLE-RIG.md) at `aef4f0f4`
used rmfakecloud v0.0.34, OpenJDK 21.0.13.1, Python 3.13.18, Node
24.24.0 and Chromium 156.0.8078.4 on Linux. Both runs used
`provision_rig.py` with the pinned offline downloads, a packaged
distribution, fresh evidence and export directories and
`--instance-restore`. The second run used the PostgreSQL-profile
package with `--postgres` and `--postgres-desktop`.

| Packaged Desktop server | Distribution SHA-256 | Observed result |
| --- | --- | --- |
| H2 | `6c1f0a979a232a612d523f1e91f44b85f675d90cbd5db2bd87539c93fad79b71` | Automatic transfers in both directions, successful encrypted restore and mandatory re-pairing with the selection paused. |
| PostgreSQL 17.12 | `61da70caf1f36b0e62076685da2df5c9ff6bfd87d8a3dc7915700da09e45975d` | Same transfer and restore checks. A separate replica stopped after cloud acceptance. The replacement worker recovered without a duplicate publication. |

A regular user created **Trip log.md** with a sized wiki embed next
to a task and a second Markdown PNG link containing an encoded space.
Both images were present at first save. After pairing, **Sync with
reMarkable** in the open note created a folder and one notebook. A
second client verified the heading, native task states, page order and
both original PNGs, then completed the first task. Following a server
restart, Desktop showed the checked task and both images. The stored
Markdown differed only at the task marker. The return pass made no
cloud write. After another restart a normal Markdown save updated the
same notebook with the same page IDs and PNGs. The browser made no
manual sync request. **Keep local.md** and unrelated cloud entries
were unchanged.

The separate offline check used two Paper Pro 3.30.0.115 browser
exports. Two successive text proposals per export preserved the native
ink, placed pictures, styles, opaque records and rendered previews.
The layout guard held all four proposals for review. The export pair
also required review. These checks left the input files unchanged
and did not test reopening a published change on a tablet.

## Long scrolling text on 30 December 2026

The reporter saw only the end of a long note on reMarkable and in its
desktop app. An offline read of the browser export found the opening
heading, all sections and the end on one native page. The original
document and its contents remain outside the repository.

Three synthetic notebooks had identical visible text on one page each.
The independent reader recovered 35,226 characters and 473 paragraphs
from each. A and B had the same 133 text and formatting runs, paragraph
styles, left neighbours and scalar IDs within their respective pages.

| Synthetic notebook | Encoding | Reported result |
| --- | --- | --- |
| A | Each run except the last pointed ahead to the next run | The start was cut off. |
| B | Each run used the previous scalar and an open right boundary | START, Trail 07 and FINISH were visible. |
| C | One text run without inline emphasis | All three markers were visible. |

On the Paper Pro the tester then changed a word near START in B, closed
and reopened the notebook, checked **Point 07.1**, and closed and reopened
it again. Both edits and all three markers survived.

The writer now uses B for new formatted text. The [test kit](../development/REMARKABLE-DEVICE.md)
includes a separate long note with the same markers. These checks cover
an imported text notebook. They did not exercise live pairing, ink or
picture edits, or change any existing cloud notebook.

In a separate run with rmfakecloud v0.0.34 and Desktop in Chromium
156.0.8078.4, the packaged server (distribution SHA-256
`d1c4fabc9f2eb79e2e7493cc958fd3363c189c27fd1257a2c511bba9d68a090e`)
published the kit's long note automatically after selection. A second
client read all 13 sections from one native page and checked **Point 07.1**.
After a server restart, Desktop showed all three markers and 26 tasks.
Only the expected checkbox changed in the Markdown. The service received
no duplicate write.

## Mixed device sample on 30 December 2026

On the Paper Pro, edits to the earlier mixed sample worked. Its heading,
checkbox and highlighted word still had visible Markdown punctuation.
The table, colour grid and pen mark were visible. This sample had come
from the literal import test. It did not exercise the Dagsverk writer
for a new formatted note.

The [device kit](../development/REMARKABLE-DEVICE.md) now uses the
packaged writer for the text and the same synthetic pen and image
records. The independent reader rejected the literal sample as a
formatted page. It confirmed the native heading, checkbox, bold word,
pen coordinates and image rectangles in the new sample and both edits.
The packaged reader recovered the exact Markdown after each change.
The offline layout check still held both automatic edits for review.

On the corrected **Blåbær** sample the Paper Pro tester confirmed the
heading, emoji, checklist, table, colour grid and the separate pen tick.
After editing a word and reopening the notebook, the tester could move
the tick, reopen and erase it. The picture and text remained independently
editable. Code appeared as ordinary text. The wiki reference did not
navigate on the tablet. The tester did not report the weight of the
highlighted word. This was a local import test, without an official
cloud round trip or a comparison of the tablet's exported bytes.

## Native Linux rig and duplicate figures on 30–31 December 2026

An Ubuntu 24.04 builder used RootlessKit 2.0.2, uidmap and bubblewrap
with rmfakecloud v0.0.34. The test process saw only loopback, the calling
user and group IDs, and no effective capabilities. The offline kit,
packaged HTTPS application, Chromium and separate instance restore ran
on the host. The private systemd user service also reused its device
after an explicit restart. A read of the seeded notebook found text,
ink and two placed images.

The diagram check used the server package from `2a2861c6`. Its server
and web sources match `bbe5e27d` after updating the PR stack. The pinned
independent reader found four distinct image IDs in **Coast route**.
Within each language the PNGs were identical. Adding a blue pen stroke
to just the second copy changed only the two intended page scenes.
The packaged reader retained the marked render for a source change
and an invalid include in each language.

Using separate clients in the private cloud, the worker on H2,
PostgreSQL 17.12 and PostgreSQL 18.7 read the new marks, moved them
while Dagsverk inserted a paragraph, and read back their erasure.
Each step ran twice. The two clean copies, all four PNGs, the byte
order mark, frontmatter, line endings and fences survived. Only the
prose edit caused a Dagsverk publication. The PostgreSQL runs also
recovered an interrupted upload without replay.

These marks were generated by the test client. The duplicate-diagram
scenario still needs physical-device and official-cloud evidence.

## Desktop merge and recovery on 31 December 2026

The packaged server above ran with H2, Chromium and a disposable
rmfakecloud library. A regular user paused synchronization for **Trip log**.
Dagsverk and a test peer edited the same heading and paragraph. After
restart the user resumed synchronization, kept the peer heading and
chose the Dagsverk paragraph. The browser checked all three inputs and
the resulting draft. The peer read the merged text, native emphasis,
task states, original page IDs and both PNGs.

The peer moved that notebook to the trash. The next successful
automatic pass restored it to the original folder under the same ID.
Every file except the metadata matched the merged notebook. The root
generation advanced five times for two peer edits, one merge, one
move to the trash and one restoration. No other item changed.
The browser never requested **Sync now**.

In **Coast route**, the browser switched each pen layer on and off.
Only the second copy of each diagram had ink. When another editor
changed the last sequence from **Bus** to **Van**, Desktop showed
the earlier annotated sequence beside the current one. The peer still
had the original wording and both pen marks. These checks used the
isolated service. They do not establish how the official cloud handles
trash or a disconnected physical tablet.

## Trash recovery with an active server on 31 December 2026

One supplementary H2 run timed out waiting for a successful pass after
the peer trashed **Trip log** and the application restarted. That run
did not record enough state to identify the cause. A repeat with the
same package and restart succeeded. The rig now also checks deletion
while Dagsverk stays up, and reports the last observed phase, counts
and whether the success timestamp advanced on timeout.

The uninterrupted checks passed with H2 and PostgreSQL 18.7. The peer
verified one restoration under the same ID and folder and unchanged
file hashes apart from metadata. These tests used rmfakecloud.
Later in the H2 run, one diagram read returned HTTP 412 while the
browser was polling for review. The two bounded diagram polls now
fetch a fresh note validator on that response. A stale write or an
unexpected response still fails the test.

Another H2 run reached a newer success timestamp before the final
provider count check failed. The probe now waits for the actual
provider update while the server stays active. It polls only at the
generation produced by the trash write. A duplicate publication still
fails the exact count check.

The H2 run of the revised probe at `92cec263` passed with the server
package from `e0891ed3`. It also waits for both images to finish loading
before checking the restored note in Desktop.

## Receiving a scrolling notebook and resolving diagrams on 31 December 2026

On the Ubuntu builder above, the peer at `3f437406` put **Fjord guide**
in a new selected folder while **Coast route** still needed review.
The independent reader found one text page, four anchored pictures
and a pen arrow. Two offline proposals that could displace the pictures
were held for review. Desktop loaded all four previews. The first
import flattened the native text styles. At `c0afd5cf` the imported
heading and checkbox also appeared in Notes, with the wiki reference
and fenced code intact. The peer saw no echo.

The diagram exercise at `4dffdfd9` used the server from `d294ebfe`
on H2 and a fresh build on PostgreSQL 18.7. After an account restore,
the unpaired account could still inspect the annotated sequence.
The original owner combined a local paragraph with the annotated
sequence from the notebook. The peer saw one publication, the chosen
text and identical diagram files and strokes. Other entries were
unchanged.

At `46860e45`, a regular user requested **Trip log** alone in Desktop.
The remaining manual pass stayed queued. Empty, duplicate and excluded
IDs, a read-only request and a stale retry were rejected. The H2 run
saved 54 screenshots and the PostgreSQL 18.7 run saved 36. Both
verified the checksums of 14 synthetic exports. All these runs used
rmfakecloud v0.0.34. Physical rendering of the scrolling pictures
and the duplicate diagrams remains unverified.

## Linked pictures on 31 December 2026

Two worker cases failed at `4b94d7de`. After a peer inserted a paragraph,
a replacement PNG never reached the notebook. In a separate case an
unchanged PNG prevented a text decision about an annotated table.
At `4395d8f4`, 153 focused Java tests and 12 Chromium HTTPS cases
passed. An older stored link position could follow the same mapped
file. Changing the file during a diagram review invalidated the
decision. Restoring its bytes allowed a new decision.

In the packaged H2 and PostgreSQL 18.7 runs, the peer inserted
**At dawn.** above two picture links in **Trip log**. Dagsverk then
changed Monday's distance from 8 to 9 km in the first PNG. The
peer saw exactly two root updates. The original page IDs, placements,
scenes, other PNG and unrelated library entries survived. Each run
checked all 14 exports against its manifest. These tests used
rmfakecloud v0.0.34 on the native Linux builder.

## Version choices on 1 January 2027

The earlier Desktop rehearsal stopped at **Route** because it still
expected disabled text choices. With the updated [packaged application
check](../development/REMARKABLE-RIG.md#exercise-the-packaged-application)
at `ccd535ff`, Chromium 156.0.8078.4 ran over HTTPS on the Linux
builder with Java 21 and disposable rmfakecloud v0.0.34 libraries.
The H2 run included instance restore. The PostgreSQL 18.7 run included
the replica interruption and restart check. Both verified all 32
entries in the synthetic export manifest.

In each run the owner resolved three successive conflicts on **Trip log**.
The peer wrote the heading and paragraph separately in each round.
Choosing Dagsverk added one publication. Choosing reMarkable added
none. Combining the reMarkable heading and Dagsverk paragraph added
one. Desktop read back the saved Markdown including `**Meet\:**` and
used the previous result as the next common version. The peer saw
**Meet:** without the backslash, the same tasks, page identities and
two PNGs. No unrelated entry changed. A later trash and recovery cycle
preserved all members except metadata.

With a resized local image, Desktop offered an explicit stop for text
decisions. A stale request to keep both failed after a second image edit.
The subsequent native copy matched the download. After instance restore
the moved and missing picture cases also showed the stop warning.
These observations cover the private service only.

## Deleted paragraph on 1 January 2027

Two edits of the synthetic **Fjord guide** removed adjacent blank
paragraphs below the route caption, one per copy. Both produced the
same Markdown and the same four PNG previews. With the packaged
reader at `208bf2df`, the [export check](../development/REMARKABLE-DEVICE.md#check-pictures-as-the-text-moves)
accepted the neighbouring deletion. It reported a lost attachment on
panel 2 only when the removed paragraph held the flowchart and arrow.
It also detected a move to a different existing paragraph.

At `5202b34e`, the [packaged application check](../development/REMARKABLE-RIG.md#exercise-the-packaged-application)
ran against disposable rmfakecloud v0.0.34 libraries on Linux. H2
included instance restore. PostgreSQL 18.7 included two replicas.
Both runs verified all 32 kit checksums.

The peer removed the paragraph holding the picture and arrow. Desktop
kept the preceding Markdown and identified page 1. The owner chose
**Use the reMarkable version in both apps**. The peer confirmed the
original assets and ink, with no further cloud write. The independent
**Coast route** review stayed open and the owner resolved it separately.
Neither check determines where a physical tablet draws the arrow.

## Fjordtur on 1 January 2027

The [sample and test guide](../development/remarkable/README.md) use a
fictional day trip. A temporary extension to the packaged application
check sent both variants through rmfakecloud v0.0.34 on Linux. A second
client opened the standalone notebook with four pages and the illustrated
one with six. Each had the three text markers, three native checkboxes
and the timetable and diagrams. The linked PNGs matched the input bytes.

The peer added an unchecked **Ta med tau** with the last word bold.
At `5202b34e` Desktop showed the words at the end of the previous task.
At `50d99221` the H2 and PostgreSQL 18.7 runs each showed a fourth
checkbox. The next peer edit completed that same task ID. The rest of
the Markdown matched exactly and the peer detected no extra upload.
Both runs checked all 32 device kit checksums. These observations cover
the private service. The hands-on guide also includes independent tests
for concurrent editing and annotation placement.

## Offline rendering on 2 January 2027

The [offline check](../development/REMARKABLE-RIG.md#verify-rendering-with-rmctl)
used rmctl 1.5.3 on Linux and a 702 × 936 px viewport. The **North Trail**
views showed **START**, **Trail 07** and **FINISH** on one scrolling page.
All 26 task markers had the expected states. The **Fieldwork** checkmark
changed on the text page and both pictures stayed identical. Both pairs
of **Coast route** diagrams matched before the pen edits. Only pages
3 and 5 changed afterwards.

To check the temporary PNG paths used by rmctl, a separate local probe
passed the original scenes and picture bytes directly to rmrender-lib
1.6.4. The SVG output matched byte for byte on all 17 pages across both
**Fjordtur** variants, **Blåbær**, **Coast route** and **Fjord guide**.
The original archives stayed intact.

At `767a4381`, removing one Markdown separator between blocks reduced
the **Fjordtur** paragraph counts from 71 to 47 and 75 to 49. With
rmfakecloud v0.0.34 on H2 and PostgreSQL 18.7, an upgrade from
`e65e923a` to `c242fcb7` refreshed a selected notebook without a source
edit. One publication reduced ten paragraphs to seven, retained both
PNGs and accepted a subsequent checkmark without another upload.
In a separate long-note upgrade, **North Trail** went from 449 to 368
paragraphs. All 316 nonempty paragraphs retained their IDs. The complete
702 × 24,329 px render matched a fresh export.

The older **North Trail A** and **B** exports produced identical PNGs in
rmctl. On the Paper Pro, A lost the beginning and B showed all three
markers. Keep the native ordering checks and physical tablet tests even
when the screenshots match.

## Provider attempt

A disposable account without a linked tablet was tried with packaged
Dagsverk 5253e992 using the one-time code flow. The account panel reported
an unavailable connection. The Dagsverk request returned 503 and no
usable credential was saved. The provider's account page asked for
the account shown in the tablet settings. No live library was read or
changed. This does not identify a provider HTTP status, prove a subscription
requirement or establish that a client description was rejected.

No second linked test account was available. Fresh live pairing,
credential reuse, revocation and re-pairing, schema and concurrency
behavior and tablet editability after publication remain open. The
[Paper Pro 3.30.0.115 export comparison](../architecture/REMARKABLE.md)
is separate offline evidence. Neither private export entered this rig.
