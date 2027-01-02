# A private reMarkable test rig

Use [rmfakecloud v0.0.34](https://github.com/ddvk/rmfakecloud/releases/tag/v0.0.34)
with synthetic data to exercise Dagsverk's unofficial client. The rig needs
neither a tablet nor a reMarkable account. It cannot establish Connect
eligibility, live provider behavior or whether a real tablet will accept
an edited document. See the [dated results](../verification/REMARKABLE-CLOUD.md)
and [preservation rules](../architecture/REMARKABLE.md).

## Start from a clean checkout

Use a normal user on Linux x86-64 with Python 3.13 (including venv and pip),
a JDK 21 on PATH, fonts and bubblewrap with unprivileged network
namespaces. On Ubuntu the relevant OS packages include `bubblewrap`,
`ca-certificates` and `fonts-dejavu-core`. Use a host with working
namespace support. The scripts deliberately have no host-network fallback.
The optional persistent service requires a systemd user manager.
The home directory must be on a filesystem with Unix sockets and the full
socket path must fit in 107 bytes.

### Use RootlessKit on a Linux builder

If direct bubblewrap setup fails with a permission error while configuring
loopback, a Linux host may allow [RootlessKit](https://github.com/rootless-containers/rootlesskit#subuid)
to create the outer user namespace. This works without a VM, access to the
Docker socket or a change to the host's namespace policy. RootlessKit runs
only the bubblewrap launcher. Bubblewrap creates a separate network for
each test process and maps the original user and group IDs inside it.

1. Have the host administrator provide RootlessKit and the `uidmap` package.
   On Ubuntu with RootlessKit already installed, `sudo apt install uidmap`
   supplies both mapping helpers. The build account needs its own ranges
   in `/etc/subuid` and `/etc/subgid`.
2. Sign in as the normal build user, open the checkout and check the
   prerequisites. Keep the export in the shell for the rest of this guide.

   ```sh
   command -v rootlesskit newuidmap newgidmap bwrap
   grep "^$(id -un):" /etc/subuid /etc/subgid
   export DAGSVERK_RIG_ROOTLESSKIT=1
   python3.13 -B scripts/remarkable/provision_rig.py --check
   ```

3. Follow the normal rehearsal below. Add `--install` to keep a library
   across sessions. The generated user unit records the launcher choice.
   Export the same setting in new shells before running probes or repeating
   the installation. A conflicting unit is left untouched.

The check requires the caller's numeric identity and only the loopback
interface inside the rig. A missing helper or denied namespace stops the
run. Leave the variable unset on machines where bubblewrap works directly.

### Check the prerequisites

Follow [repository setup](REPOSITORY.md) for the build prerequisites.
Before building or downloading files, check the machine from the repository root.

```sh
python3.13 -B scripts/remarkable/provision_rig.py --check
```

This creates a temporary Python environment, verifies a loopback-only
network namespace and checks the compiler and isolated Java runtime.
Use the same options you intend to run with. For example, after installing
the [Desktop prerequisites](#exercise-the-packaged-application) and
copying an offline kit, check the full setup with this command.

```sh
python3.13 -B scripts/remarkable/provision_rig.py --check --install \
  --distribution server/target/distribution/timekeeper-server.zip \
  --offline /path/to/downloads --evidence /path/to/new-evidence
```

The options determine which additional checks run.

| Option | What `--check` verifies |
| --- | --- |
| `--distribution` | The ZIP matches its adjacent SHA-256 checksum. |
| `--offline` | Both pinned downloads and both Python wheels match their required hashes. |
| `--postgres DIR` | A disposable PostgreSQL 17 or 18 cluster starts and stops inside the isolated namespace. |
| `--postgres-desktop` | Both `--postgres` and `--evidence` are present. The rehearsal checks the server profile at startup. |
| `--instance-restore` | A disposable Desktop run with `--evidence` is requested. Only the full rehearsal restores data. |
| `--upgrade-from` | The previous server ZIP matches its own adjacent checksum, has a different digest and accompanies a Desktop run with `--distribution` and `--evidence`. |
| `--application` | The isolated application can find OpenSSL 3 and the JDK includes keytool. |
| `--evidence` | The application prerequisites are present, the output directory is new and Node 24 can open a test page with the selected engine in the namespace. |
| `--browser` | Choose `chromium` (default) or `webkit` with `--evidence`. A missing engine stops setup before downloads or installation. |
| `--exports` | The new output path has an existing parent and is separate from screenshots and downloads. |
| `--install` | The normal home path fits a Unix socket and the systemd user manager responds. |

The check never downloads the kit, starts the service or creates the
evidence directory. It cannot establish that the application or fonts
work with the sample notebook. Run the rehearsal to verify those.
If namespaces are blocked, use a Linux environment that permits them.
Keep the private network boundary in place.

### Rehearse the installation

Use the ZIP and adjacent checksum from a trusted build of this branch
or [build and package the current commit](WEB-ACCEPTANCE.md#build-and-package-the-exact-source).
Run this command from the repository root. It uses a new virtual
environment and a disposable home. It needs no existing rig or login.

```sh
python3.13 -B scripts/remarkable/provision_rig.py --distribution server/target/distribution/timekeeper-server.zip
```

The command checks the distribution checksum, installs only hash-pinned
wheels, verifies both downloads and runs the independent graphic reader
and the full mixed-notebook rehearsal. It discards the environment and
temporary library when finished.

- Add [`--postgres /usr/lib/postgresql/18`](#exercise-worker-recovery-on-postgresql)
  to repeat the worker scenario on a disposable PostgreSQL cluster.
- Add [`--postgres-desktop`](#keep-desktop-running-on-postgresql) with
  `--postgres`, `--evidence` and a PostgreSQL-profile package to exercise
  the browser while the worker writes through a separate process.
- Add `--application` for the packaged HTTPS and account tests or
  `--evidence /new/directory` for the [Desktop check](#exercise-the-packaged-application)
  and its extra prerequisites. Add `--browser webkit` to run the same
  HTTPS sign-in, pairing and recovery scenarios in Linux WebKit.
- With `--evidence`, add [`--instance-restore`](#restore-a-new-instance) to
  test recovery of an encrypted backup in a separate empty database.
- With `--evidence`, add [`--upgrade-from`](#upgrade-a-synced-note) to
  check an existing selection and its native notebook across two server versions.
- Add `--exports /new/directory` to keep the
  [synthetic device samples](REMARKABLE-DEVICE.md) after a successful
  rehearsal. This works offline. No tablet connection is required.
- Add `--install` to install the [persistent user service](#keep-a-library-across-sessions)
  **after** a successful rehearsal. Use a stable Python 3.13 interpreter.
  A new rig is seeded once. Repeating the command restarts the service and
  checks the existing library. If a previous installation stopped before
  seeding, inspect the existing data before using the manual seed command.
- Use `--save-downloads /new/directory` on a connected machine. Transfer
  that directory, the trusted ZIP and checksum to another prepared host.
  Use `--offline /copied/directory` there. These four downloads contain
  no credentials. OS packages, JDK, the application distribution and
  optional browser prerequisites are separate. Keep all downloads,
  notebooks, screenshots and service state outside the repository.

## Run individual stages

To keep the Python environment for additional checks, use the commands
below with curl installed. They exercise the same disposable library.

```sh
dist=server/target/distribution/timekeeper-server.zip
tools=scripts/remarkable
work=$(mktemp -d)
python3.13 -m venv "$work/env"
py="$work/env/bin/python"
"$py" -m pip install --only-binary=:all: --require-hashes -r "$tools/requirements.txt"
rev=814a313c92d65eb8c9e13f2557a168003aa60718
curl -fsSL "https://codeload.github.com/ricklupton/rmscene/zip/$rev" -o "$work/images.zip"
"$py" -B "$tools/check_rig.py" --distribution "$dist" --images "$work/images.zip"
```

The last command creates its own temporary home, downloads and verifies
the Linux x64 release, provisions a synthetic account and seeds a new
library. It stops the service, repeats setup, reuses the saved device and
checks that another seed is refused. It then runs a separate two-client
test with competing publications. In this disposable library the packaged
publisher edits a mixed notebook, loses the root response and checks the
result with a new client. It also creates a folder and notebook and
checks a move and rename.

[WorkerProbe](../../scripts/remarkable/WorkerProbe.java) uses the same
disposable service and a private H2 file. It runs the packaged scheduler
directly, reopens the database after an uncertain submission and checks
that the next worker confirms the edit without retransmission. Two periodic
workers with independent connection pools share the same H2 file and
publish a local change once without a manual request. A second paired
device changes another line and then the same line to exercise
merging and conflict retention. The clients also append after a
CRLF while an earlier link is edited, then check a second append in
the opposite direction for a duplicate write. They insert paragraphs
in both directions, including a blank line, while a separate wikilink
changes. The worker checks exact line endings and the notebook ID.
While the overlap is awaiting review,
that device adds a mixed notebook under the mapped folder. The worker
imports its text, pen preview and native data, then checks a second pass
for duplicates. With the image reader, the worker also publishes a note
containing a table, a linked PNG and a flowchart. The peer checks the
original photo bytes, each placement and the unchanged image pages after
a prose edit and a paragraph insertion. A separate edit to one colour
swatch in the linked PNG must
change only that image member, with one root update across two passes.
Restoring the original photo while inserting a second paragraph must
publish both changes together exactly once.
The test supplies its own clock, owner
and synthetic key. It does not start a production background worker.
Both environments are discarded.
Expect PASS lines for startup, readback, restart, stale writes, H2 reopen
and overlap review. The
type 250 warning and BLOCKED line are the expected unknown-record diagnostic.
Omit `--images` for the wheel-only text and ink case. For offline runs supply
the downloaded `rmfakecloud-x64` with `--rmfakecloud /path/to/rmfakecloud-x64`
to `check_rig.py`, `prepare` or `install`. The digest check still applies.

## Exercise worker recovery on PostgreSQL

Use a trusted Debian or Ubuntu x86-64 installation of `postgresql-18`
or `postgresql-17` with `libpq5` and the required system libraries.
Use the package directory containing `bin` and `lib`. An extracted package
tree also works if the matching `share/postgresql` and
`lib/x86_64-linux-gnu/libpq.so.5` exist under the same prefix. The
four-file offline kit does not include OS packages.

```sh
pg=/usr/lib/postgresql/18
python3.13 -B scripts/remarkable/provision_rig.py --check --postgres "$pg"
python3.13 -B scripts/remarkable/provision_rig.py --postgres "$pg" \
  --distribution server/target/distribution/timekeeper-server.zip
```

The default H2 run comes first. The extra run starts a separate
rmfakecloud library, initializes a new cluster on private loopback and
uses the packaged JDBC driver. No database address, login or existing
data directory is needed. A random password, the database files and
the database log live in the namespace's temporary filesystem. The
option has no effect on the permanent service or the H2 database used
by the Desktop rehearsal.

A second worker JVM exits abruptly just after rmfakecloud accepts a root
update, before the worker can record the response. The first process
checks that the lease still holds. After advancing only the test clock,
it reopens the database and checks that the original notebook and exact
Markdown were recovered without another root update. Look for
`PostgreSQL replica JVM stopped` and `PostgreSQL reopen and no replay`.
The two periodic workers then repeat the remaining scenarios with
separate connection pools in one JVM.

### Keep Desktop running on PostgreSQL

By default `--postgres` adds the worker recovery checks and leaves
the packaged Desktop test on H2. For a live handoff, use a separate
clean checkout of the same commit. Follow the
[Desktop prerequisites](#exercise-the-packaged-application) and build a
PostgreSQL-profile ZIP there. This keeps the normal H2 package intact.

```sh
./mvnw -B -ntp -f server/pom.xml clean package -DskipTests -Dquarkus.profile=postgresql
python3.13 server/scripts/package_server.py --output server/target/distribution --commit "$(git rev-parse HEAD)"
python3.13 -B scripts/remarkable/provision_rig.py \
  --distribution server/target/distribution/timekeeper-server.zip \
  --postgres /usr/lib/postgresql/18 --postgres-desktop --evidence /path/to/new-evidence
```

The server and test worker open separate pools in a fresh PostgreSQL
cluster. They share a loopback-only namespace. The startup recovery
helper reads the disposable database password through
`DAGSVERK_SERVER_DB_PASSWORD_FILE` inside the private tmpfs. The operator turns off automatic
sync for the controlled fault tests. The test worker requests and claims
each pass under the owner lock to observe committed WebDAV and Desktop
edits and count the exact cloud changes.

The same server process that accepts both edits serves the resulting
layout comparison and the final note. The test worker requires a
disposable home, fixture and private socket. The separate automatic test
uses the packaged HTTP client. The temporary database is independent of the
worker recovery cluster and is discarded when the test ends.

## Compare native exports locally

To keep a complete test set, choose a new location outside the checkout.

```sh
python3.13 -B scripts/remarkable/provision_rig.py \
  --distribution server/target/distribution/timekeeper-server.zip \
  --offline /path/to/downloads --exports /path/to/exports
```

Each run assigns fresh notebook and page IDs. The set contains six
notebooks in fourteen native archives, their Markdown, two server previews, two
private source maps, checksums and a [device guide](REMARKABLE-DEVICE.md).
Only the initial archive of each notebook is a candidate for testing
on a disposable tablet. Keep the other versions for local comparisons.

**Fjord guide** combines the packaged text writer and an independent
fixture builder. On a single scrolling page, four groups attach to
separate paragraph IDs. They contain a table, a Mermaid flowchart,
a PlantUML sequence and a PNG colour key. Only the flowchart carries
ink. The reader checks their order, anchors and image bytes after
reopening. Both offline text proposals must trigger layout review.
The rig also deletes one of two adjacent blank paragraphs beneath
the flowchart. Both deletions produce the same Markdown and previews.
Only the loss of the paragraph holding the picture and arrow should
trigger review. Moving the group to a different paragraph also needs
review. These variants stay outside the import kit.
This construction is confined to the kit. The vertical spacing is
experimental and needs a tablet check after reflow.

When `--exports` and `--evidence` run together, a peer puts **Fjord guide**
in a newly selected **Landing** folder in the disposable cloud. Desktop
opens the received note and loads four owned PNG previews below the
text. Check the heading and task in the editor and the literal wiki
link and code block in the imported Markdown. The test compares
Markdown and asset digests, checks that the
unrelated diagram review stays open and checks for a duplicate upload.
The peer then deletes the paragraph holding the flowchart and arrow.
Desktop must keep the previous Markdown and show the affected page
even though all four previews match. After the owner chooses the entire
reMarkable version, the peer checks every scene and image and verifies
that the library generation did not advance. Only a tablet can verify
placement relative to the text after editing.

**Coast route** has two pairs of identical diagrams. The independent
reader checks the separate image identities, both pairs of PNGs, the
text page and which copies contain ink. On the disposable cloud a second
client adds, moves and erases the pen marks. Dagsverk inserts a paragraph
during the move. Each stage runs twice to detect duplicate writes. A
changed marked diagram or blocked include must keep its last annotated
render. The Desktop check captures the two overlays and the review of
the edited sequence. It exports the account, restores it under a fresh
owner and restarts the server. The unpaired owner must see the same
four diagrams, both pen layers and the earlier annotated sequence
without a live review link. The rig compares every native file on
re-export and checks that the peer still has the original notebook.
Desktop then merges **Harbour stop** with the original **Bus**
sequence. The peer checks the resulting text and compares each native
diagram and pen record against the held copy.

Finally, the member switches to manual sync and requests **Trip log**
from Notes. The rig verifies the other work is still queued. The peer
inserts a paragraph above both picture links and Dagsverk updates
Monday's distance from 8 to 9 km in the first PNG. The two targeted
checks must preserve the paragraph, checkmarks, both page placements
and the second PNG. The peer checks each scene and the root generation.
These checks run without a tablet.

The [offline comparison](REMARKABLE-DEVICE.md#compare-the-two-copies-offline)
identifies changed placements, PNG files and pen records by page.
The fixture check uses a temporary copy of the marked notebook. It
moves the second flowchart and then changes one edge to a dashed line
without changing the raster dimensions. The marked sequence and both
unmarked pages must stay intact. The comparison must flag the changes
for review and keep notebook identifiers out of the report.

The clean rehearsal also checks a Markdown heading, table and flowchart.
It edits the heading twice, inserts a paragraph above the graphics and
removes that paragraph. An independent reader checks each version. The
packaged reader follows all five versions in order. The last archive,
`removed.rmdoc`, must match `second-edit.md` and the original graphic map.
Substituting `second-edit.rmdoc` for it must fail because the older export
has no record of the deletion. Using that same older export in place of
`inserted.rmdoc` must also fail, even with the correct last archive.

The same rehearsal reads `checklist.rmdoc` and `checked.rmdoc` with the
pinned independent reader. It checks headings, list styles, an open task
becoming checked, ordinary bold, highlighted and italic words, a link
and two original PNGs. The offline test then inserts text inside each
end of the same bold phrase and undoes the last edit. The reader checks which
letters and emoji are bold. Each change must leave all paragraph
anchors and every other archive member unchanged.

The same reader checks `trail.rmdoc` against `trail.md`. It follows a
single scrolling text page through 13 sections with open and checked
tasks, bold and italic text. A reference to an item created later by
the same author fails the check even if the reader can still recover
every paragraph. Use the [device check](REMARKABLE-DEVICE.md) to verify
that **START**, **Trail 07** and **FINISH** are all visible after reopening.

To keep a set for inspection, use the variables
from [the individual stages](#run-individual-stages).

```sh
kit="$work/exports"
"$py" -B "$tools/check_figures.py" --distribution "$dist" --images "$work/images.zip" --output "$kit"
python3.13 -B "$tools/check_exports.py" --distribution "$dist" \
  --source "$kit/source.md" \
  --expect-step "$kit/first-edit.md" --expect-step "$kit/second-edit.md" \
  --expect-step "$kit/inserted.md" --expect-step "$kit/second-edit.md" \
  "$kit/figures.rmdoc" "$kit/first-edit.rmdoc" "$kit/second-edit.rmdoc" \
  "$kit/inserted.rmdoc" "$kit/removed.rmdoc"
```

For a real device check keep two to sixteen untouched browser exports of
the **same notebook** outside the checkout, in chronological order. Run
the last command with those file paths. No login, service, network access
or image reader is required for this command. Use a trusted distribution
and JDK 21. The checker runs locally and prints counts and the distribution
checksum. It verifies the input digests again when the comparison finishes.

Supply the original Markdown with `--source` if available. This preserves
its BOM, frontmatter and line endings. Otherwise the first export defines
the literal UTF-8 text with LF separators.

Use one `--expect-step` per export after the baseline, in order, to check
every edit byte for byte. If you know only the final Markdown, replace
all of these options with a single `--expect FILE`. A final match alone
can miss an earlier edit that was later undone. Omit both options when
the intended text is unknown. In that case the checker cannot verify
that the edits matched the author's intent.

| Result | Meaning |
| --- | --- |
| PASS (0) | The server mapped the text, a second read made no change and the checked native data agreed. An unchanged input pair also passes and is labeled unchanged. |
| BLOCKED (1) | The inputs, document identity, mapping, expected text or preview could not be verified. |
| REVIEW (2) | The text mapped but another change was detected. Check every original, including any new page, metadata update or invisible record. |

The [comparison contract](../architecture/REMARKABLE.md#comparing-exports)
describes what is checked. A passing comparison cannot establish that
the tablet accepted an import or that ink stayed aligned after reflow.

For a [handwriting-only notebook](REMARKABLE-DEVICE.md#compare-a-separate-handwriting-only-notebook),
use `--ink-only` without Markdown options. The baseline must render at
least one visible stroke. Typed text or a placed image in any export
blocks this comparison. The checker reports visible strokes and native
records separately. Only unchanged notebook members pass. Changed
members require review, even when erasure restores the original preview.
The rehearsal with `--exports` checks those cases in temporary storage.
The ink-only checks do not add another import candidate.

### Test edits on a mixed page

The disposable cloud tests use a literal Markdown notebook to check
imports. The device kit uses the packaged Dagsverk writer to typeset
the same source. The test adds the original synthetic stroke and two
picture placements to that page. It verifies the heading, task and bold
text with the independent reader before and after two word changes.
The packaged reader checks both Markdown edits, including the original
delimiters, and verifies the graphics and their PNG bytes.

The rehearsal with `--exports` also checks two offline edits using the
packaged Java writer. To repeat just this check, point `downloads` at
the directory saved with `--save-downloads` and `kit` at the export set.
Use the matching trusted server ZIP and JDK 21.

```sh
dist=server/target/distribution/timekeeper-server.zip
kit=/path/to/exports
downloads=/path/to/downloads
work=$(mktemp -d)
python3.13 -m venv "$work/env"
py="$work/env/bin/python"
"$py" -m pip install --no-index --find-links "$downloads" --only-binary=:all: \
  --require-hashes -r scripts/remarkable/requirements.txt
"$py" -B scripts/remarkable/check_mixed_edits.py --distribution "$dist" \
  --images "$downloads/images.zip" "$kit/mixed/original.rmdoc"
```

You can substitute one trusted local browser export. It must have a
single text-bearing page with visible ink, a placed image and a word
of at least four letters. Other pages may contain graphics. Keep the
original outside the checkout. This command needs no running service,
device login or network. It never imports a file into the test library.

The test changes the third letter of the first such word twice, using
Norwegian text and an emoji. It compares the private proposals with
the pinned independent reader, checks the surrounding character IDs,
styles, counts and author registrations, and requires identical ink,
image bytes, previews and other archive members. Automatic sync must
hold each change for layout review. A successful run prints two PASS
lines. BLOCKED means one of the checks could not be completed.

The writer uses a private temporary directory. A captured pipe carries
only the three versions of the page back to the checker. It saves no
candidate notebook and prints no source text. Keep even a successful
result separate from a physical edit and reopen test.

## Verify rendering with rmctl

For a change to the appearance of a reMarkable notebook, run this check
on the PR base and head. Start with the [synthetic exports](#compare-native-exports-locally)
from each build. Keep both original kits. Use the same renderer and
viewport for both runs. Only use synthetic data in PRs.

The check uses the full [rmctl 1.5.3 Linux amd64 release](https://github.com/altessa-s/rmctl/releases/tag/v1.5.3).
It needs the [Linux rendering libraries](https://github.com/altessa-s/rmctl/blob/v1.5.3/docs/rendering.md)
and the repository's Node 24, Playwright and Chromium setup. On Ubuntu
install `libcairo2`, `libpango-1.0-0`, `libpangocairo-1.0-0`,
`libfontconfig1`, `libharfbuzz0b` and `libgdk-pixbuf-2.0-0`.
Download once and keep the archive for offline runs.

```sh
archive=rmctl_1.5.3_linux_amd64.tar.gz
gh release download v1.5.3 --repo altessa-s/rmctl --pattern "$archive" --dir /path/to/downloads
python3.13 -B scripts/remarkable/check_rendering.py \
  --archive "/path/to/downloads/$archive" --exports /path/to/exports \
  --evidence /path/to/new-render-evidence
```

Use a new evidence directory for each run. Add `--sample /path/to/example.rmdoc`
for a change-specific synthetic notebook. Repeat the option to compare
edits. The first extra notebook produces `sample-1-1.png` for its first
page, or separate `-start`, `-middle` and `-end` captures for a long page.

The script verifies the archive digest and kit checksums, unpacks the
renderer and PDFium in a temporary directory and runs `rmctl --offline`
with an empty home. No account, tablet or server is needed for this step.
The renderer and its libraries stay out of the Dagsverk distribution.

- **North Trail** uses the original notebook. Check **START**, **Trail 07**
  and **FINISH**. The test reads all 26 checkbox states from the rendered
  pixels and verifies the separate Fieldwork checkmark and picture pages.
- **Coast route** starts with two matching pairs. The test compares the
  images before and after the pen edits. Only pages 3 and 5 should change.
- **Blåbær** and **Fjord guide** show ink alongside pictures. Inspect
  the tick, arrow, captions and picture placement. The test rejects
  missing pages, skipped records, blank views and changed or missing PNGs.

For illustrated notebooks rmctl 1.5.3 rejects nested PNG paths.
The check moves each PNG from `document/page/file.png` to
`document/file.png` in a temporary rendering copy only. It refuses filename
collisions and checks the PNGs embedded in each rendered SVG against the
original page. The scenes, manifests and picture bytes stay unchanged.
Never import the temporary copy. Offline Chromium displays rmctl's PNGs
or outlined SVGs as images on white.

Inspect the affected views before attaching them to the PR with
[`gh pr create --attach` or `gh pr edit --attach`](AGENT-WORKFLOW.md#pr-screenshots).
Label the comparison **reMarkable · rmctl 1.5.3 · 702 × 936 px**.
Give the image height separately for full-page captures. Use **Before**
on the left and **After** on the right. Keep Desktop and Mobile evidence
separate. Report a failed or unavailable check explicitly.

Retain the native record and [tablet checks](REMARKABLE-DEVICE.md).
[The original North Trail ordering defect](../verification/REMARKABLE-CLOUD.md#offline-rendering-on-2-january-2027)
is an example of a tablet problem invisible to rmctl.

## Exercise the packaged application

With the same checkout, Python environment, distribution and OpenSSL 3
installed under `/usr`, add `--application` to the clean test. This starts
the packaged Dagsverk server using H2, an automatically generated key and synthetic
owners. It checks pairing, rejected code reuse, a read-only index check,
account isolation and selection validators. Two server restarts exercise
credential reuse, disconnect, re-pairing and a changed key. No browser or
running user service is required.

With Desktop evidence enabled, a regular user also creates **Trip log.md**
and **Keep local.md**. The browser chooses **Sync with reMarkable**
on the first note. The packaged server handles automatic transfers over
HTTPS inside the private namespace. A separate client checks that the
only additions are a Dagsverk folder and one editable notebook. The
note starts with a sized wiki PNG beside a task and a separate image
whose filename contains a space. The peer verifies the native heading,
checkbox states and both pictures, then checks off the task. On restart,
the browser verifies the exact updated Markdown, task and images. The
peer checks that receiving the edit caused no extra publication. After
another restart, the user adds a bold word to an ordinary paragraph in
the Markdown editor and saves. The peer checks the native emphasis,
the absence of visible delimiters and each original page ID and PNG.
In a fresh installation the peer then changes **compass** to **brass compass**.
After restart Desktop verifies the exact Markdown and adds **case** inside
the same bold phrase. The peer checks the full phrase, both images and
checkboxes, and counts one publication for each edit.
The browser never requests **Sync now**. The test checks the
local ID, the remote folder and document IDs, the unchanged control
note, the cloud generation and all unrelated entries.

The browser then runs four rounds of concurrent edits on **Trip log**.
It pauses **Synchronization** before each round. After restart the browser
resumes sync. Three rounds need a decision. In the other round, removing a
backslash in Dagsverk must let the peer's new heading and time through
automatically.

| Decision in Desktop | What the other client must see | Extra Dagsverk uploads |
| --- | --- | --- |
| **Use the Dagsverk version in both apps** | The Lake survey heading and the new bold **Meet:** label | 1 |
| **Use the reMarkable version in both apps** | The Fieldwork heading and the peer's updated packing list | 0 |
| No review after changing `**Meet\:**` to `**Meet:**` | Coast survey and **Meet:** Dusk. | 0 |
| Choose the peer's heading and the Dagsverk paragraph | Hill survey and the reminder to take the key | 1 |

The two saves by the peer are counted separately in each round. The
browser checks the exact Markdown, including the local spelling of the colon. The peer
checks the visible colon, native emphasis, task states, page identities
and both PNGs. The next comparison must start from the preceding result.

The peer then moves that notebook to the trash while the server stays
up. A successful pass can finish just before deletion, so the peer
waits for the next provider generation and checks the original notebook
in its original folder. The browser then checks for a new successful
automatic pass with no restart or manual request. Every file except the metadata must
match the accepted merge. From the start of the last round the library
generation must account for two peer edits, one merge, the move to the
trash and one restoration.

Next the user selects **North trail.md**. A peer reads all 13 sections
from a single native page and checks one task in the middle. Desktop
reopens the same note after restart, verifies the exact Markdown and
all 26 tasks, and shows the opening, middle and closing markers. The
last peer read checks that Dagsverk did not publish the checkmark again.

The disposable rehearsal also restarts rmfakecloud once with a new
signing key. Dagsverk keeps its encryption key and its database. The
provider must reject the previously working device credential, and
Dagsverk must ask the owner to reconnect. A fresh code should reopen
the same two-entry library with the original selection still paused.
This is a separate check from losing the Dagsverk encryption key.

Only `check_rig.py` controls this restart. A private Unix socket connects
the application test to its parent process for one acknowledgement.
Both the key and the provider data stay in the temporary home. The
installed service and its credentials are outside this test.

Key rotation invalidates all clients of the temporary provider. It
cannot verify individual device revocation. The pinned release's
[logout handler](https://github.com/ddvk/rmfakecloud/blob/v0.0.34/internal/app/handlers.go#L119-L128)
returns success without recording a revoked device. A Dagsverk
disconnect removes the local credential only.

For the full Desktop check use `--evidence` with a **new** directory.
It includes the application test. Use Node 24, the locked web dependencies
and the matching Playwright browser with its Linux system libraries. Install
`fonts-noto-color-emoji` for the sample heading or set `DAGSVERK_RIG_EMOJI_FONT`
to a local copy of `NotoColorEmoji.ttf` for this run only.

```sh
npm ci --prefix server/web --ignore-scripts
(cd server/web && npx --no-install playwright install chromium webkit)
"$py" -B "$tools/check_rig.py" --distribution "$dist" --images "$work/images.zip" \
  --evidence "$work/evidence"
```

Only the chosen browser is required. For Linux system packages see
[browser prerequisites](WEB-ACCEPTANCE.md). To repeat the run on
WebKit, use a separate evidence directory.

```sh
"$py" -B "$tools/check_rig.py" --distribution "$dist" --images "$work/images.zip" \
  --browser webkit --evidence "$work/evidence-webkit"
```

The same options work with `provision_rig.py` and its `--check` mode.
The rehearsal prints the browser and version. A Linux WebKit result
does not establish behavior in Safari on macOS or iOS. Use HTTPS
for sign-in so that the browser can keep the Secure session cookie.

On a minimal Debian or Ubuntu host you can supply missing browser
libraries without installing them system-wide. Set
`DAGSVERK_RIG_BROWSER_PACKAGES` to a directory containing
`usr/lib/x86_64-linux-gnu` and `usr/share` extracted from trusted,
matching distribution packages. Keep this tree outside the checkout.
This option requires bubblewrap with read-only overlay support.
It adds only those two directories inside the Desktop test namespace,
with existing system files taking precedence. Check the chosen browser
with `--check --browser webkit --evidence /path/to/new-evidence` first.
The offline downloads do not include these packages.

The test initializes the first administrator through the setup API, signs
out and signs in via Desktop's existing token option over HTTPS. It pairs
through the real form, checks the index, selects a folder and excludes one
note. It verifies a new descendant, a concurrent move, a stale draft and
local disconnect. No operator code or test-only authentication is needed.

After re-pairing, the test restores the rules selected in Desktop.
On H2 the temporary application stops so [the test worker](../../scripts/remarkable/DesktopWorkerProbe.java)
can open the same H2 database with the original ephemeral encryption key.
It uses the paired device to publish to the disposable library. A second
device edits a heading and adds a mixed notebook under the selected folder.
It also edits a Monday, its week and a calendar event. The rig creates
these in the configured journal and event folders under Studio. All
three must have distinct notebook IDs. The event uses a synthetic
occurrence from an imported file, so no calendar feed is needed.

Before the next worker pass the application restarts. A WebDAV client
changes the second line. The test expects a read-only write to fail and
a stale retry to leave the edit intact. In the same session, Desktop
checks two tasks in a different note. The rig compares the authored
Markdown, the original task IDs and a five-minute work record. A second
client updates the day label and edits other lines in the week and
event through their own APIs. Both stale retries must return HTTP 412.

Two worker passes must publish exactly once for each changed notebook,
merge the text edits, import the drawing once and leave all nine other
cloud entries unchanged. This includes the daily notebook, whose new
label belongs only in Dagsverk. The second device reopens both tasks and appends
a line after the final newline of the merged note. Two more worker passes
must restore the original checklist and import the new line without
sending either edit back. The peer then inserts a reminder and a blank
paragraph above the existing WebDAV edit. Another two passes must
accept the peer's explicit removal of just the blank paragraph.
After the H2 restart or directly on PostgreSQL, Desktop checks both tasks and their work history,
the merged source including the final line break, the stored Markdown and
attachment bytes, and every decoded pixel of the drawing against the
independent worker run. It also opens the merged week and compares the
day, week and event APIs with the original vault entries. Daily history
must record exactly one additional note version and one label change,
both with the packaged build identity. Only the
event body appears on the second device. The event download must retain
the exact UTF-8 byte order mark, comments, metadata and CRLF endings.

The worker also publishes a route with an embedded PNG. Resizing the
linked file must leave the cloud notebook intact and open a layout
comparison. The worker then loses the receipt for a different notebook.
During the retry period the comparison must remain available and status
must show that manual sync is unavailable. The rig waits for the
same comparison to appear with manual sync enabled again. It verifies
that the account round trip preserves that state.

A reader can inspect the comparison but cannot decide. While Desktop
has the comparison open, an independent writer changes just the image.
The first decision must return HTTP 412. Desktop refreshes the versions,
returns to the same page with the new local thumbnail between the two
native previews and requires another explicit choice. Keeping both must preserve the
latest local PNG and Markdown and save a separate native file that
matches the cloud download byte for byte.

### Upgrade a synced note

Use two trusted Dagsverk server ZIPs and their adjacent `.zip.sha256` files.
Use the same database profile for both. Pick the earlier server according to
the upgrade you want to exercise.

| Earlier revision | What the test verifies |
| --- | --- |
| `e65e923a04120227292e1efc71e5c888a810f91e` | Automatic sync stays on. The older notebook has native tasks, both pictures and three extra paragraphs. The new server updates it once without a save or manual request. |
| `368ffba8c0370fb22f47070b0f97240f2933fd25` | Manual sync stays manual. The old writer publishes literal tasks and only the standalone PNG. The new server waits for opt-in before adding the native styles and missing picture. |

Use a separate checkout to [package the previous server](WEB-ACCEPTANCE.md#build-and-package-the-exact-source)
and build the current server in the regular checkout.

```sh
git worktree add --detach ../dagsverk-before e65e923a04120227292e1efc71e5c888a810f91e
# After building each package, run from the current checkout.
python3.13 -B scripts/remarkable/provision_rig.py \
  --distribution server/target/distribution/timekeeper-server.zip \
  --upgrade-from ../dagsverk-before/server/target/distribution/timekeeper-server.zip \
  --evidence /path/to/new-evidence
```

Add `--check` for preflight only. The full command runs the normal tests
first. A separate namespace then starts the older server with an empty
database. A regular user selects **Trip log.md**. A peer checks the original
cloud copy before the new server opens the same database with the same
encryption key. The peer checks that 10 paragraphs become 7 and the
surviving paragraph IDs, notebook, existing pictures and their scenes
stay intact. It then repeats the peer edit, restart and local save
without a manual sync.

The six Desktop screenshots in `upgrade/` show the original note,
the older selection, the upgraded selection on opening and after sync,
the returned checkmark and the subsequent local edit. All accounts,
files and changes in this test are synthetic.

### Recover an account with an unconfirmed write

Before the layout decision, the test worker creates `Return.md` and
discards the successful cloud response. The packaged server exports a
portable ZIP while the conflict and the pending creation are both present.
[The recovery check](../../scripts/remarkable/account_rig.py) compares
the file inventory, sizes and digests with the actual ZIP members.
It checks the saved drawing, conflict, source maps and unconfirmed
operation. A reader can export but cannot start an import.

An independent synthetic owner uploads the ZIP in chunks, previews it
and confirms the import using the reviewed version. Repeating the same
request must return the same receipt. A second export must reproduce
every private reMarkable file byte for byte. Desktop opens the merged
note and the drawing under the second account and checks that the
connection form is unpaired. The first owner still decides the conflict.
The test keeps both ZIPs inside the disposable namespace.

This handoff is limited to the new home and socket created by
`check_rig.py`. On H2 the server stays stopped during worker writes. Its bundled
HTTP client cannot publish, even in the test. The standalone application
check and the installed user service never run this worker.

### Restore a new instance

```sh
python3.13 -B scripts/remarkable/provision_rig.py \
  --distribution server/target/distribution/timekeeper-server.zip \
  --evidence /path/to/new-evidence --instance-restore
```

This option needs the Desktop prerequisites above. It uses two H2
databases. With a PostgreSQL-profile package and both
[`--postgres` and `--postgres-desktop`](#keep-desktop-running-on-postgresql),
the test uses two private clusters with separate passwords instead.
The destination database, administrator, restore storage and device key
are created inside the test namespace. The rig accepts no external
target or backup file.

The synthetic administrator signs in with a password and downloads an
encrypted backup while the conflict and creation above are unresolved.
The target accepts the upload through the administration API, validates
it and stages it. Confirmation must block ordinary requests until the
packaged server restarts and completes recovery.

The recovered account must export the same private notebook data and
have no paired device. After pairing, the server must reject a repeated
code. Checking the index must clear this warning. The result must still
be visible after restart. Re-pairing with the same synthetic library must
leave the original rules paused. Desktop records the paused selection,
then explicitly resumes it. Two test worker passes must confirm the
previously accepted upload by reading its revision, make no cloud
mutations and preserve the open layout comparison. Both databases,
the encrypted backup and the private recovery files are temporary.

### Test an unsupported notebook version

The instance rehearsal continues with a synthetic peer edit to
`Workshop.md`. The peer saves a supported page in private temporary
storage, then publishes a test copy with a deliberately unrecognized
`version=7` header. This tests the version check only. It makes no
claim about a real firmware version or the contents of a future format.

With a separate local edit pending, two worker passes must keep the
accepted baseline, the local edit and the peer revision intact. The
worker must upload no files and publish no root. After a restart,
Desktop must identify the affected note and keep the independent
`Route.md` layout conflict available for comparison.

The synthetic peer then publishes its saved supported page under the
same identity, conditional on the test page still being present. Two
more worker passes must merge both edits exactly once. Only the format
warning should disappear. Never change a version header on a real
notebook. Retain the original and wait for a supported version.

### Check repeated and reordered paragraphs

After recovery, Dagsverk repeats the last sentence of `Workshop.md`
while the peer edits that sentence. Two passes must preserve the
original baseline and both edits without uploading files or replacing
the local note. After another restart, Desktop opens the comparison
and checks the exact text of all three versions. The separate layout
conflict must still be available.

The same run swaps the two lines of `Return.md`. The peer changes
the first line to match the second. Looking only at that latest peer
version would make the swap appear to change a single line. The worker
must retain the accepted order and both edits without uploading. Desktop
compares all three versions without selecting a winner. For both notes
it offers each text version, a manual merge and the option to keep both
copies. The repeated line in `Workshop.md` changes the paragraph count.
That prevents an unattended merge but still allows an explicit text
choice. **Apply decision** stays disabled until the user chooses.

### Repair a linked PNG without editing the note

The worker also creates `Trail map.md` with a truncated local PNG.
Two passes must leave the cloud root unchanged and upload no files.
Desktop shows a message about the linked image beside the three
unrelated comparisons. After restart, the test replaces just the PNG.
It verifies one new notebook with the reserved ID, the original note
validator and the exact repaired image bytes. Desktop must clear the
attachment warning and retain the three comparisons.

### Move a folder between two notebook updates

The restored instance creates two ordinary notes under `Studio/Hill`.
As soon as rmfakecloud accepts the first update, a separate client moves
`Hill` out of `Studio` into the Dagsverk root. The worker reads the new
index before it can send the second edit. Desktop must show one queued
change and a location warning for `Hill`. The local `Snow.md` still has
the edit and its cloud notebook still has the original text.

After restart, the peer returns the same folder to `Studio`. The queued
edit must reach the original notebook exactly once. The two attachment
screenshots also show the folder warning appear and clear. The other
three comparisons must stay open.

### Keep one note when excluding a folder

In the same rehearsal, Desktop opens `Studio/Coast` and uses the keyboard
to choose **Keep on move** for `Tide.md`. It excludes Coast and saves.
On reopening the folder, only Tide should be checked. The next worker
moves it to `Tide chart.md` at the top level and changes one line.

Check `pin-saved.png` and `pin-moved.png`. The same direct rule should
appear before and after the move. Wind stays in the excluded folder.
The worker verifies the new text and the existing notebook ID under
the dedicated Dagsverk folder. Two passes must change the cloud root
only once and leave every other entry identical.

### Protect an excluded notebook after a peer move

The instance rehearsal continues with Wind outside the selection. A
second client moves its cloud notebook from Coast to a selected folder
called Pier. In Dagsverk the owner renames Pier to Quay. The worker must
keep the cloud folder named Pier. In `exclusion-held.png`, look for a
warning on Quay about items outside the selection. The warning must
leave out the excluded notebook's name.

After restart, the peer returns Wind to Coast. The worker renames the
same folder once across two passes. Every other cloud entry must match
the index just after the peer move. In `exclusion-released.png`, the
folder warning should be gone and the three unrelated comparisons
should still be visible.

### Move a note out while a rename is in progress

The rehearsal adds Compass to Quay, then renames Quay to Port. After
the worker uploads the proposed index, the fixture moves Compass into
the excluded Coast folder in Dagsverk. The cloud root must stay put.
In `local-move-held.png`, check for the warning on Port. The warning
should leave out the name of the note.

After restart, the fixture returns the same note to Port. Two passes
must rename the original cloud folder exactly once, preserve the
notebook and leave every other cloud entry unchanged. Check
`local-move-released.png` for the three unrelated comparisons and
no remaining warning on Port.

### Follow a pen mark through three restarts

The same disposable peer edits the restored `Ink and images` notebook
in three steps. It adds a blue arrow, moves it above the table, then
erases it. The fixture models movement with a deletion record and
a new stroke. The original check mark, text and image records stay
byte for byte intact. This is one synthetic history. Check the format
and editability of real tablet pen operations separately under #827.

After each edit the test runs two worker passes, restarts Desktop
and checks the stored native page, all other archive members, the
previous PNG and the new preview link. Only the peer may upload.
With the two placed images, all pixel changes must stay within the
expected arrow position. Erasure must reproduce the original PNG.
The browser independently checks the stored Markdown and decodes
every displayed pixel.

### Continue writing before a separate image page

The worker inserts a reminder above the Route image link, then adds
“Record the water level.” below it. Both changes belong on the first
page. Only the text scene may change during the append. The second
page still contains the same native picture. The test checks the
original link and the new paragraph across the subsequent layout
conflict, download and explicit decision to keep both copies.

### Compare a moved and a missing image

With `--instance-restore`, a peer moves the Route image down 72 units
while the restored Dagsverk note still has an unresolved layout conflict.
The next peer edit removes only the placement. Both steps retain the
native PNG, the local image and the source link. The test checks that
two worker passes leave the conflict open without publishing anything.

Open the affected page from the first page of the comparison. The
original and moved images have identical preview pixels. Desktop must
explain the position change, then the missing image after the next
restart. For either text choice or a merge, Desktop must explain that
saving the text stops sync for this note and leaves the notebook alone.
Choosing **Keep both** offers a separate native file instead. The rig
leaves the moved and missing image comparisons unresolved. Check actual
image behavior separately on the tablet as described in
[the device guide](REMARKABLE-DEVICE.md).

### Desktop evidence

The full Desktop rehearsal writes these synthetic screenshots.

| Client | Viewport | Files |
| --- | --- | --- |
| Desktop after provider restart | 1440 × 1000 px | `device-rejected.png`, `device-renewed.png` |
| Desktop before and after the peer edit and the next save | 1440 × 1000 px | `automatic-original.png`, `automatic-returned.png`, `automatic-updated.png` |
| Desktop whole-version decisions | 1440 × 1600 px | `trip-local.png`, `trip-cloud.png` |
| Desktop automatic sync after removing a colon escape | 1440 × 1250 px | `trip-spelling.png` |
| Desktop formatted note with the peer's new time | 1440 × 1000 px | `trip-meeting.png` |
| Desktop paragraph choices and merged draft | 1440 × 1600 px | `trip-review.png` |
| Desktop note after cloud recovery | 1440 × 1000 px | `trip-restored.png` |
| Desktop after the peer checks a task on the long page | 1440 × 1000 px | `trail-start.png`, `trail-middle.png`, `trail-finish.png` |
| Desktop note menu and automatic sync status | 1440 × 1120 px | `automatic-selection.png`, `automatic-synced.png` |
| Desktop | 1440 × 1000 px | `remarkable-index.png`, `remarkable-scope.png`, `tasks-completed.png`, `tasks-markdown.png`, `tasks-reopened.png`, `journal-week.png`, `peer-append.png`, `route-saved.png`, `restored-connection.png` |
| Desktop | 1440 × 1550 px | `remarkable-drawing.png`, `route-layout.png`, `route-refreshed.png`, `restored-drawing.png` |
| Desktop with `--instance-restore` | 1440 × 1250 px | `instance-paused.png`, `format-held.png`, `format-recovered.png`, `repeated-end.png`, `reordered.png`, `attachment-held.png`, `attachment-repaired.png`, `route-moved.png`, `route-missing.png`, `pin-saved.png`, `pin-moved.png`, `exclusion-held.png`, `exclusion-released.png`, `local-move-held.png`, `local-move-released.png` |
| Desktop with `--instance-restore` | 1440 × 1550 px | `pen-added.png`, `pen-moved.png`, `pen-erased.png` |

Inspect the screenshots before attaching them to a PR. Keep them outside the checkout. A failed run
prints the failing stage and discards the screenshots. No browser traces
are retained.

[check_application.py](../../scripts/remarkable/check_application.py)
starts a separate network namespace with only loopback. The JDK uses a
temporary hosts file, trust store and a fixed TLS endpoint on the two
cloud names used by the client. The local SOCKS handshake accepts only
`192.0.2.1:443` and forwards decrypted requests only to the private
rmfakecloud socket. The browser accepts the short-lived fixture certificate
inside this test context. No host trust store, DNS or application endpoint
is changed. Never enter a real account or credential into this fixture.
The test cannot validate the provider's certificate, availability or
firmware behavior.

## Inspect proposed table and flowchart pages

Use the same ZIP and Python environment, with fonts installed. The
following offline check creates a synthetic three-page notebook and
opens it with the independent experimental reader. Choose a new output
directory outside the checkout.

```sh
"$py" -B "$tools/check_figures.py" --distribution "$dist" --images "$work/images.zip" \
  --output "$work/figures"
```

Compare `table.png` and `flowchart.png` with `source.md`. These PNGs
are server previews of placed image objects in `figures.rmdoc`.
The private `mapping.json` and `inserted-mapping.json` files stay outside
the notebook. The insertion moves both source ranges one line down.
The check verifies typed text and confirms that the anchors, native image
IDs, placements, source hashes and image members remain unchanged.
A physical tablet must still accept the document,
allow annotations and reopen it after editing.

## Keep a library across sessions

The following commands install a user unit, start it and initialize a
**new, empty test account**. Use a stable Python 3.13 installation for
the launcher. No service depends on this checkout or the fixture venv.

```sh
python3.13 -B "$tools/cloud_rig.py" install
python3.13 -B "$tools/cloud_rig.py" status
"$py" -B "$tools/check_cloud.py" --distribution "$dist" --seed --images "$work/images.zip"
```

Use `--seed` only once. It accepts exactly the pinned server's absent hash,
generation zero and schema 3. It publishes a synthetic mixed notebook and
an unrelated folder with a guarded root update. A missing or malformed
production root never grants write permission. Use the following for
later checks. These need only the JDK, Python standard library and ZIP.

```sh
python3.13 -B "$tools/check_cloud.py" --distribution "$dist" --persistent
systemctl --user restart dagsverk-rmfakecloud.service
python3.13 -B "$tools/cloud_rig.py" status
python3.13 -B "$tools/check_cloud.py" --distribution "$dist" --persistent
```

Wait for a healthy status after restarting. The probe pairs a synthetic device
if one has never been saved, then checks session renewal, the index, the
fixture notebook, typed text, ink and image count. It never publishes a
document in this mode. Keep the seeded notebook intact for this check.
Use `check_rig.py` for destructive scenarios.

- Use `systemctl --user stop dagsverk-rmfakecloud.service` and
  `systemctl --user start dagsverk-rmfakecloud.service` to stop and start.
  The unit starts with the user manager. Logging out can stop it. Installation
  leaves system linger settings alone.
- Without systemd run `python3.13 -B "$tools/cloud_rig.py" prepare` once,
  then `python3.13 -B "$tools/cloud_rig.py" serve` in a dedicated terminal.
  Use a second terminal for status and the probe. Stop the server before
  switching between these two modes.
- Rerun `install` to refresh the launcher after a checkout or Python update.
  A changed executable digest or conflicting unit stops installation.
  Review a new upstream release, source, license and empty-root semantics
  before changing the pin. Retest in a disposable home first.
- To retire the service, run
  `systemctl --user disable --now dagsverk-rmfakecloud.service`, remove
  just the generated `~/.config/systemd/user/dagsverk-rmfakecloud.service`
  and run `systemctl --user daemon-reload`. Move the entire stopped private
  directory aside to archive it or to begin again. Restore all of it together.
  Never commit the state directory, login, signing key or device token.

## Inspect the synthetic account

All data is under `~/.local/share/dagsverk-rmfakecloud` with mode 0700.
`login.json` contains the generated test login. Read it privately on the
server. Keep all passwords, bearer tokens and pairing codes out of logs,
chat, issues and screenshots. Do not use a real password, account, device
or notebook here.

Only the private HTTP socket is shared. For remote inspection replace the
user, host and absolute home path in the following example, then open
`http://127.0.0.1:40198/` in a separate browser profile. Keep the SSH
session open while using the page. The command starts no shell or tmux.

```sh
ssh -NT -o ExitOnForwardFailure=yes -L 127.0.0.1:40198:/home/user/.local/share/dagsverk-rmfakecloud/run/cloud.sock user@host
```

Sign in with the generated test login and open **Documents**. On a
freshly seeded service, look for the notebook **Dagsverk 470 synthetic**
and the folder **Unselected**. Reload to check that both are still
visible. Leave them unchanged for the next read-only check.

This is the rmfakecloud console. Dagsverk's normal pairing link still goes to
reMarkable. Never enter a fixture code in the production UI. The isolated
probe uses only the fixed local socket. No MQTT service, host port, system
trust changes, browser security exception or public tunnel is required.

## Test boundary

[cloud_rig.py](../../scripts/remarkable/cloud_rig.py) pins the upstream
[AGPL-3.0 project](https://github.com/ddvk/rmfakecloud/tree/v0.0.34) executable
to SHA-256 `e32879291d9e50bd9017a8396c617c02dadf5c9fc9fea4b3c9a5a76ba3f5a865`.
The upstream server runs as a separate unmodified process. It listens
inside its own network namespace. Bootstrap creates the first test user
before opening the socket. Registration stays closed. A separate
namespace for [CloudProbe](../../scripts/remarkable/CloudProbe.java)
contains only loopback, the fixture mounts and the test runtime. The probe
loads the client from the checked distribution, checks allowed requests
and adapts them to local HTTP. The persistent check only reads the library.
The disposable application test routes the packaged HTTPS client's uploads
to the private synthetic service without changing its endpoint allowlist.
Neither the upstream binary, the experimental image reader nor these test
adapters ship with Dagsverk.
