# Sync a test note with reMarkable in Desktop

Use **Sync with reMarkable** in the note menu. Dagsverk sends the
note and its linked images to the Dagsverk folder on reMarkable and
automatically brings back supported changes. The server continues
syncing while the browser is closed. Only selected notes and folders
participate.

See [Markdown styles on reMarkable](#markdown-styles-on-remarkable)
for examples of headings, tasks, highlights, links, pictures and code.
Try [Fjordtur.md](../development/remarkable/Fjordtur.md) with the
[round-trip checklist](../development/remarkable/README.md) to test
both directions and resolve conflicting edits.

**Tablet compatibility is still being tested.** Start with a disposable
note and keep a backup. Use a reMarkable account linked to a test tablet. This
unofficial connection gives Dagsverk access at the account level.
Dagsverk enforces your selection. Choosing a single folder does
not restrict the credential to that folder.

## Pair and check

1. Sign in to Dagsverk at its HTTPS address with an account that can
   make changes. Open **My Account → reMarkable**. You can pair
   without administrator access. Read-only sessions can view status.
2. Choose **Get a one-time code**. Sign in on reMarkable's own site
   with the account shown under **Settings → General → Account** on the
   test tablet. If the site cannot identify the account, check that
   address before continuing.
3. Return to Dagsverk. Enter only the eight-character **One-time code**
   and choose **Pair account**. Keep passwords, codes and tokens out of
   screenshots and support requests.
4. Choose **Check connection**. Look for the time of the last successful
   check and the number of items in the account index. The count can
   include folders and items outside your selection. No notebook content
   is downloaded by this check.

Dagsverk sends the browser client type `browser-chrome` even if you use
Safari. You do not need to run a desktop app, enable Developer Mode or
register a Connect application. Pairing does not add Dagsverk to the
tablet's Integrations menu or establish eligibility for Connect features.

The server encrypts the reusable device credential for your Dagsverk
account. **Disconnect** removes that credential from Dagsverk and leaves
both collections intact. It does not revoke a client at reMarkable.
Provider-side revocation has not been verified.

## Choose notes and folders

For a single note, open **Notes → Note tools (…) → Sync with reMarkable**.
Dagsverk saves pending edits before asking for confirmation. The first
transfer includes this note and its linked images. Once the note is
selected, including through a folder, the menu offers two actions.

- **Sync now with reMarkable** checks this note and its linked images
  without waiting for the next automatic check. Other notes keep their
  usual schedule.
- **Remove from reMarkable** stops future syncs and keeps both copies,
  even when a parent folder is selected.

For multiple notes or a whole folder, open **My Account → reMarkable →
Choose notes and folders**. Review the items and choose **Save selection**.
With **Sync changes automatically** checked, saving starts synchronization.
Dagsverk checks saved edits on the next worker pass. An idle notebook can
take up to ten minutes to refresh. **Sync now** requests an earlier pass.

New selections start with automatic sync on. Selections saved in earlier
versions stay manual. Check **Sync changes automatically** and save to
switch the whole selection over. In manual mode, choose **Sync now with
reMarkable** in Notes for one note or **Sync now** in My Account for
the whole selection.

### Pause and resume

Open **My Account → reMarkable** and turn **Synchronization** off or on
next to the sync status. The switch takes effect immediately. Pausing keeps
the connection, both copies of each note, and your folder and exclusion
rules. Turning it back on resumes automatic sync if you had enabled it.
In manual mode, use **Sync now** when you are ready.

When editing **Choose notes and folders**, use **Enable synchronization
when saved** to set the same preference for the selection you are editing.
It takes effect when you choose **Save selection**.

### Try a round trip

1. Create a short Markdown note in Dagsverk. Open its **Note tools**
   menu and choose **Sync with reMarkable**. Confirm the request.
2. Check the progress in **My Account → reMarkable**. With just this note
   selected, wait for **Up to date in the cloud**.
   The tablet needs its own connection to receive the change.
3. Open the notebook under **Dagsverk** on the tablet. Change one line
   of typed text, close the notebook and let the tablet sync.
4. After the next automatic sync, reopen the same note in Notes
   and check the line. If you see **Needs attention**, review the
   affected document before making another change.
5. Edit the line in Dagsverk and save. After synchronization, check
   that the tablet receives the edit in the same notebook.

**Refresh status** reads Dagsverk's progress. **Check connection**
reads only the cloud index. Neither starts a sync.

| What you want | What to do |
| --- | --- |
| Include a folder and future notes inside it | Select the folder. Its descendants show **Included by folder**. |
| Leave out a note inside a selected folder | Clear the note's checkbox. It now shows **Excluded**. |
| Keep an inherited note selected after moving it | Choose **Keep on move** to give it its own rule. |
| Follow the parent folder again | Choose **Clear rule**. The closest remaining rule applies. |
| Pause or resume all selected notes | Turn **Synchronization** off or on in **My Account → reMarkable**. |
| Delete the notebook on reMarkable and keep the Markdown | Choose **Remove from reMarkable** in Note tools to stop syncing the note. Then delete the notebook on reMarkable. |

A move changes what a note inherits. Direct rules follow the item through
a rename or move. Clearing a selection does not delete either copy.
Referenced images are dependencies of a note. They do not select every
file in the attachments folder.

If you delete a notebook on reMarkable while its note is still selected,
Dagsverk restores the notebook from the saved note on the next sync.
This also applies to notes included by a folder. While paused, nothing
is restored. In manual mode, use **Sync now**. Deleting a whole folder
on reMarkable needs a separate decision. Restore the folder there first.
An incomplete download or an unsafe change to handwriting or pictures
can also delay a restore. Check **My Account → reMarkable** for details.

During a sync, a directly selected note can move to the top of
the Dagsverk folder when you exclude its previous folder. Check the old
location first if another device has changed it.

If a folder warning mentions items outside your selection, check its
contents in both places. A tablet may have moved an excluded notebook
into the folder. Or you may have moved a note out of the selection
in Dagsverk while the cloud folder was being renamed. To keep the
notebook outside the move, place it outside that folder on the tablet.
The next sync checks the folder again. You can leave the selection as
it is.

## Markdown styles on reMarkable

Dagsverk keeps the original Markdown and sends an editable notebook.
All the text of a new note goes on **one scrolling page**. Pictures
follow on separate pages in the same notebook. The private header
(frontmatter) stays in Dagsverk.

Try this in **Markdown source** in a new note.

```markdown
# Fieldwork 🐦

## Departure

- [ ] Pack the **blue** bag
- [x] Ask _Ada_ about ==weather==
```

On the tablet, **Fieldwork 🐦** is a heading and **Departure** is a
subheading. Both tasks have tappable checkboxes. **blue** and **weather**
look bold and *Ada* looks italic. Check the first task on the tablet
and let it sync. The source becomes `- [x] Pack the **blue** bag`.
The second task still says `==weather==`, even though the tablet displays
highlights and bold text alike.

### Headings, lists and tasks

| Markdown in Dagsverk | What appears on reMarkable |
| --- | --- |
| A paragraph | Editable text. Long lines wrap to fit. |
| One empty line between paragraphs or around a heading | The next block starts on the next line. Dagsverk keeps the Markdown separator. |
| Two or more consecutive empty lines | All stay visible as space for writing. |
| `# Fieldwork` | Heading |
| `## Departure` through `###### Departure` | One bold subheading style. Dagsverk keeps the original heading level. |
| `- Camp`, `* Camp` or `+ Camp` | Bullet. Indented sublists share one nested bullet style. |
| `1. Camp` | The number and period remain part of the text. |
| `- [ ] Pack`, `* [x] Pack` or `+ [X] Pack` | Open or checked task. Tapping the box updates the existing checklist item in Dagsverk. |
| `[ ] Pack` or `- \[ ] Pack` | Visible brackets. A task needs a list marker and an unescaped checkbox. |

A single line break stays a line break. Blank lines within a code block
or list stay in place. A notebook created on the tablet keeps its own
blank paragraphs.

### Emphasis, links and code

| Markdown in Dagsverk | What appears on reMarkable |
| --- | --- |
| `**blue**` or `__blue__` | **blue** |
| `**Meet\:**` or `**Meet:**` | **Meet:** with the colon in bold |
| `*Ada*` or `_Ada_` | *Ada* |
| `==weather==` | **weather** in bold, without a coloured background |
| `` `print()` `` | Ordinary text, without backticks or a special code font |
| A fenced code block | The fences, language name and code remain visible as text. |
| `[Map](https://example.org)` | `Map (https://example.org)`. A web address used as its own label appears once. |
| `[[Øya]]` or `[Plan](Plan.md)` | The reference stays visible as text. Open linked notes in Dagsverk. |
| `~~old~~`, `H~2~O`, `x^2^`, `> Quote` or `---` | Dagsverk sends the punctuation as ordinary text. |

Keep emphasis simple. For example, `==check **today**==` can show
the equals signs around the phrase, with only **today** in bold.
An emoji such as 🐦 is a text character. A saved shortcode such as
`:blueberries:` stays as typed.

### Edit formatted notes

Change a word inside an existing style or tap a checkbox on the tablet.
Dagsverk uses the original note to put the edit back inside the right
markers. For example, extending **blue** to **light blue** in a highlight
gives `==light blue==`. Unchanged lines, list markers, line endings and
frontmatter are preserved.

If you change only the backslash before a colon in bold or italic text,
Dagsverk keeps your spelling. For example, change `**Meet\:** Noon` to
`**Meet:** Noon` while someone edits the time to Dusk on the tablet.
Both apps will show **Meet:** Dusk. A backslash in code stays literal.

You can add a first heading, task or emphasis to a plain note you
started in Dagsverk. You can also append formatted tasks. Changing
several paragraphs at once, editing across style boundaries or changing
a link target on the tablet can require review. Check **My Account →
reMarkable** for **Needs attention**.

### Notes you start on the tablet

For a new notebook in a selected folder, Dagsverk converts native headings,
subheadings, bullets, checkboxes and simple bold or italic text to Markdown
when it can reproduce the same text and styles. An open checkbox becomes
`- [ ]` and a checked one becomes `- [x]`. Checking it later on the tablet
updates the linked task. Bold becomes `**bold**` and italic becomes `*italic*`.

The same rules apply when you add a new paragraph on the tablet or
fill an empty line in a synced note. For example, a new native checkbox
labelled **Book train** arrives as `- [ ] Book train`. This also works
when you pick the reMarkable version after a conflict. Existing lines
keep their original Markdown spelling.

If the formatting is ambiguous, Dagsverk imports the visible typed text
and retains the original notebook. Keep the Markdown if you export a
notebook separately. Dagsverk cannot infer whether bold originally used
`**`, `__` or `==`. Very large notes can also show literal Markdown. Formatting
is skipped above 8,193 lines or roughly 256,000 characters of body
text. Some characters, including many emoji, count twice.

### Notes you synced with an earlier version

When a Dagsverk update changes how Markdown appears on reMarkable, automatic
sync checks your selected Dagsverk notes again. You can leave them closed.
There is no need to edit the note or remove and add it again. If you paused
sync, the check waits until you resume. With manual sync, choose **Sync now**.

The check updates the same notebook only when the result looks different.
Your Markdown stays the same. Pending edits sync first, and you can resolve
any conflict before the layout changes. Dagsverk leaves the layout alone
when text shares a page with handwriting or a placed picture. Pictures on
other pages keep their original pages and annotations.

For an untouched notebook from the first exporter, sync can also add PNGs
that were already linked when you first sent it. If a linked file is
missing, restore it at its original path and sync again.

### Find images on the tablet

When you first sync a note, each linked PNG gets a page after the typed
text. Turn the page to see the images in source order. You can place an
image after a checklist item, for example `* [ ] Check ![[Plan.png|200]]`.
The width limits the displayed size. A link like
`![Layout](Office%20plan.drawio.png)` keeps the original PNG, including
the editable draw.io data. Use one image per line and up to eight images
and generated graphics in total. Dagsverk does not fetch external URLs.

The text page shows the filename for a wiki image and the label for a
Markdown image. For example, `![[Map.png|200]]` shows `Map.png` and
`![Campsite](Camp.png)` shows `Campsite`. A JPEG link stays as text.

If you add a paragraph above a picture on the tablet, let the edit
sync back to Dagsverk. You can then update the same PNG in Dagsverk
without moving its page. Keep the link, size and order of the pictures
the same. Changes that might displace ink need review.

### Tables and diagrams

Keep the source in Dagsverk. For a simple table, Mermaid flowchart or
supported PlantUML diagram, the notebook contains the typed source **and** a picture
on a later page. Turn the page to see it. To change the picture, edit
the source in Dagsverk. If an update could move a drawing away from
the part you annotated, Dagsverk holds the change for review.

Try these examples in **Markdown source**.

````markdown
| Item | Count |
| --- | ---: |
| Bag | 2 |

```mermaid
flowchart LR
A[Start] --> B[Coast]
A --> C[Hills]
B --> D[Camp]
C --> D
```

```plantuml
@startuml
Team -> Ferry: Check crossings
Ferry --> Team: 10.45 to Øya
@enduml
```
````

- **Tables** need a pipe at both ends of every row and the same number
  of cells in each row. Use up to eight columns and 25 lines including
  the header and separator.
- **Mermaid** supports small flowcharts with `LR`, `RL`, `TD`, `TB` or
  `BT`. Use named boxes with plain labels, chains and branches. Arrows
  can be solid (`-->`), dashed (`-.->`) or two-way (`<-->`). For a
  round trip, connect the last box to the first, as in
  `A[Port] --> B[Island] --> C[Ferry] --> A`. A single loop can have
  3 to 10 boxes. One extra box can point to steps in the loop.
- **PlantUML** supports simple sequence messages between participants
  and links between explicitly declared classes. Put the diagram between
  `@startuml` and `@enduml`.

The Notes editor can display more diagrams than the tablet export.
Intersecting loops, long labels that cannot fit, includes, styling directives and
other unsupported syntax stay readable as source. If a picture already
exists, an unsafe change keeps the previous picture for review. For
a more complex drawing, link a local PNG.

### See handwriting on a diagram

In **Notes**, open a saved note with a Mermaid or PlantUML block. Choose
**Note tools → View diagrams**. If the note has several diagrams, use
the list above the preview to choose one. Line numbers start at the
first line after the private header.

| View | What you see |
| --- | --- |
| **Diagram** | The saved diagram without handwriting. |
| **Annotated** | The tablet picture with its handwriting. When the source changes, the earlier picture appears beside the current one. |
| **Source** | The Markdown fence as text. Edit it in the note. |
| **Previous** | The earlier picture without handwriting. Expand **Previous source** to read the earlier fence. |

Only available views appear. Switching views leaves the notebook untouched.
If Dagsverk cannot tell which diagram the ink belongs to, the earlier page
appears separately. Use **Compare versions** when a change needs review.
You can also view diagrams from a restored account archive while offline
from the reMarkable service. Viewing them does not enable synchronization.

## Troubleshooting

- **Sign-in returns to the login page.** On a forwarded HTTP port,
  Dagsverk can accept your API token even if the browser drops the
  secure session cookie. Open Dagsverk over trusted HTTPS and select
  **Existing API token** again. This [sign-in problem](../operations/ACCOUNTS.md#browser-sessions-and-account-management)
  happens before reMarkable pairing. Use the Dagsverk token only for
  sign-in and a code from reMarkable only for pairing.
- **The code expired or the request was interrupted.** Refresh the
  connection status first. If you still need to pair, get a new code.
- **Reconnect required.** Pair again with the same reMarkable account
  and check the connection. Its saved rules belong to that account.
  A different account has its own selection.
- **The selection changed while you were editing.** Review the draft
  before choosing **Reload selection**. Reapply your changes to the
  latest list.
- **Sync now is missing or disabled.** Sign in with write access, save
  your selection, clear any unfinished pairing code and check that the
  selection is active. If reMarkable asks you to wait, try again after
  the time shown. After an interruption, refresh status before retrying.
- **Sync interrupted.** Follow the reason in the progress panel. Keep
  both copies if Dagsverk could not confirm an update. The next sync
  checks the cloud before sending another update. If the cloud format
  is unsupported, keep the original notebook and check the connection.

## Review changes and recover test data

The [isolated rehearsal](../development/REMARKABLE-RIG.md) uses synthetic
notebooks. Your Markdown stays in Dagsverk if a notebook goes missing.

Markdown remains the text source. The worker maps editable paragraphs
to their native text and keeps the note's private header in Dagsverk.
Edit the source of a table or supported flowchart in Dagsverk. A pen
mark on its picture is an annotation. A preview shows only supported
ink and images. Keep the native notebook for its editable objects,
including strokes and placements.

### Merge changes and keep syncing

1. Open **My Account → reMarkable** and choose **Compare** next to the
   note. The comparison uses the same view as **Note revisions**.
   Lines with − come from Dagsverk and lines with + come from reMarkable.
   Expand **Last common version** to see what both copies started with.
2. For text conflicts, Dagsverk preselects changes made on just one side.
   A layout review can leave these changes open for you to check.
   Choose **Use Dagsverk**, **Use reMarkable** or **Include both**.
   Including both puts the Dagsverk lines first in the same note. Choosing
   a side with no lines removes that passage.
3. Check **Merged text**. You can also choose **Merge the text myself**
   and type directly. Undecided passages start with the Dagsverk text.
   Once you type, the line choices lock to protect your draft. **Start
   over with line choices** asks before discarding your edits. For a very
   large comparison, use the full texts and the manual editor.
4. Choose **Apply decision**. Dagsverk saves the note and checks the
   notebook again on the next sync. In manual mode, use **Sync now**.
   If either version changed during review, your draft remains available
   and you can compare again.

To use one complete version, choose **Use the Dagsverk version in both
apps** or **Use the reMarkable version in both apps**. You can skip the
line choices. Before you select **Apply decision**, you can switch back
to **Merge the text myself** to recover your line choices and draft.

Open an affected page to check moved or missing images.
Download the original notebooks if the previews are incomplete. A text
merge cannot safely reposition ink or repair a changed picture.

If a picture or handwriting was attached to a deleted paragraph, the
comparison points to the affected page. Even a blank line can hold a
drawing. Check the page on your reMarkable, since the small previews
can look identical. If the page looks right, choose **Use the reMarkable
version in both apps** and **Apply decision** to keep that notebook
intact and continue syncing.

If the text decision cannot be synced safely, select the Dagsverk text,
the reMarkable text, or edit the merged draft, then choose **Save text
and stop syncing this note**. This saves the text in Dagsverk, keeps the
current reMarkable notebook intact and stops syncing only this note.

If you edited a table or diagram in Dagsverk and the annotated
notebook is unchanged, choose **Use reMarkable** for the table or
diagram lines. Choose the surrounding text you want to keep, check
**Merged text**, then select **Apply decision**. This keeps the drawing
and its ink together and leaves sync on. To discard all local text
edits, choose **Use the reMarkable version in both apps**. If a draft
changes the annotated graphic, you can correct it and try again.
You can keep other linked PNGs in the note as long as those files
are still available and unchanged.

**Keep both and stop syncing this note** saves a separate `.rmdoc`
beside the Markdown and removes the note from the selection.

### Recover test data

Use an [account archive](ACCOUNT-DATA.md) to preserve native files,
source maps and unresolved changes. A Notes-only ZIP omits private
recovery data. After account import, a new account export lets you
retrieve the retained files. After a full instance restore, pair again
and review the paused selection.

## What has been tested

Two Paper Pro exports from software 3.30.0.115 were read offline. In
separate local imports on a Paper Pro, a tester reopened a long note
after editing a word and checking a task. In a mixed notebook, the
tester moved and erased a pen mark while the picture and text remained
editable. The [verification record](../verification/REMARKABLE-CLOUD.md)
separates these observations from the disposable service tests.
Fresh pairing with a linked test account, delivery through the official
cloud and the applicable Connect requirements still need verification.
Test with copies before selecting important notes.
