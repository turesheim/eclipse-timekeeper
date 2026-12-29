# Sync a test note with reMarkable in Desktop

Use **Sync with reMarkable** in the note menu. Dagsverk sends the
note and its linked images to the Dagsverk folder on reMarkable and
automatically brings back supported changes. The server continues
syncing while the browser is closed. Only selected notes and folders
participate.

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
transfer includes this note and its linked images. The menu changes to
**Remove from reMarkable**. This stops future syncs and keeps
both copies, even when a parent folder is selected.

For multiple notes or a whole folder, open **My Account → reMarkable →
Choose notes and folders**. Review the items and choose **Save selection**.
With **Sync changes automatically** checked, saving starts synchronization.
Dagsverk checks saved edits on the next worker pass. An idle notebook can
take up to ten minutes to refresh. **Sync now** requests an earlier pass.

New selections start with automatic sync on. Selections saved in earlier
versions stay manual. Check **Sync changes automatically** and save to
switch the whole selection over. In manual mode, the note menu sends
the chosen note once. Use **Sync now** for later changes.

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
| Suspend the whole selection without losing the rules | Choose **Pause this selection and keep its rules**, then save. |

A move changes what a note inherits. Direct rules follow the item through
a rename or move. Clearing a selection does not delete either copy.
Referenced images are dependencies of a note. They do not select every
file in the attachments folder.

### Edit formatted notes

New notebooks use native headings, bullets and checkboxes for ordinary
Markdown headings, lists and tasks. Tap a checkbox to complete a task.
A supported edit keeps the original list marker, line endings and private
frontmatter in Dagsverk. Keep a copy of the Markdown if you export the
notebook separately.

When you sync an ordinary paragraph first, you can turn it into a task
or add emphasis later. This also works for new tasks appended to a
formatted note. An imported plain notebook keeps its literal text.

Simple bold and italic spans use native formatting. Highlights such as
`==important==` appear in bold. Web links show their addresses as text.
Inline code is readable without the backticks. Fenced examples, unsupported
syntax and very large notes stay literal. Edits across formatting boundaries
can require review. Check **My Account → reMarkable** if changes stop.

### Notes you synced with an earlier version

The next sync can format an untouched Dagsverk notebook and add PNGs that
were already linked when you first sent it. The notebook keeps its identity
and your Markdown stays the same. If a linked file is missing, restore it at
its original path and sync again.

Imported notebooks and copies you have edited since the first upload keep
their existing layout. Dagsverk leaves handwriting, annotations and changes
from other devices in place.

### Find images on the tablet

When you first sync a note, each linked PNG gets a page after the typed
text. Turn the page to see the images in source order. You can place an
image after a checklist item, for example `* [ ] Check ![[Plan.png|200]]`.
The width limits the displayed size. A link like
`![Layout](Office%20plan.drawio.png)` keeps the original PNG, including
the editable draw.io data. Use one image per line and up to eight images
and generated graphics in total. Dagsverk does not fetch external URLs.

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
notebooks. A missing or deleted notebook
stops the affected update and leaves the other copy intact.

Markdown remains the text source. The worker maps editable paragraphs
to their native text and keeps the note's private header in Dagsverk.
Edit the source of a table or supported flowchart in Dagsverk. A pen
mark on its picture is an annotation. A preview shows only supported
ink and images. Keep the native notebook for its editable objects,
including strokes and placements.

For a held note, choose **Compare** to inspect the common, local and
cloud versions. Open an affected page to check moved or missing images.
Download the original notebooks if the previews are incomplete. When
text can be reconciled safely, select a version or combine the paragraphs.
If the versions change, compare them again before applying your draft.
**Keep both and stop syncing this note** saves a separate `.rmdoc` beside
the Markdown and removes the note from the selection.

Use an [account archive](ACCOUNT-DATA.md) to preserve native files,
source maps and unresolved changes. A Notes-only ZIP omits private
recovery data. After account import, a new account export lets you
retrieve the retained files. After a full instance restore, pair again
and review the paused selection.

## What has been tested

Two Paper Pro exports from software 3.30.0.115 were read offline. The
[verification record](../verification/REMARKABLE-CLOUD.md) separates those
results from the disposable service tests. Live pairing with a linked
test account, reopening edits on a physical tablet and the applicable
Connect requirements remain unverified in the test rig. Test with copies
before selecting important notes.
