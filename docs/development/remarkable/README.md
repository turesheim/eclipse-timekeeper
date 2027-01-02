# Try a round trip with Fjordtur

[Fjordtur.md](Fjordtur.md) is a fictional day trip. It works on its own.
Keep the original and use a clean copy in a disposable test account.
The note creates three tasks. Keep the test guide outside the imported
folder. Record your Dagsverk build, device, firmware and result for each
step. Do not include pairing codes, account details or personal notes.

## Start with one note

1. Download the raw Markdown. In Dagsverk, create a note called
   **Fjordtur** and paste the entire file into **Markdown source**.
   Include the first three dashes. Save. For the optional PNG test,
   [add the files below](#include-two-pngs) before the first sync.
2. In **Note tools**, select **Sync with reMarkable** and confirm.
   Allow the tablet to sync, then open **Fjordtur** in **Dagsverk**.
   Open the same notebook on every pass.
3. Find **START**, **MIDDLE** and **FINISH** on one scrolling text page.
   Check **Øya**, the berries, **Avgang:** with no visible backslash,
   the italic word *Husk* and the bold word **tidevannet**.
   Check that the three boxes are open, checked and open in that order.
   The code sample under **Feltnotater** must stay literal.
4. Look at the heading and first two sentences.
   Each starts on the next line with no empty paragraph between them.
   After a tablet edit, check that the blank lines are still present
   in **Markdown source**.
   To check an upgrade, sync this note with the earlier server first.
   Leave automatic sync on and the note closed. After the server update,
   check that the same notebook gets the new spacing without a manual
   request. Sync again and check that no duplicate appears.
5. Turn the page. Expect the timetable on page 2, the route on page 3
   and the exchange between Turleder and Kaptein on page 4. Keep the
   typed table and diagram source in the note.

Wait for each edit to arrive and reopen both copies before continuing.
Use **My Account → reMarkable** to inspect progress. Check the actual
tablet as well. A cloud acknowledgement alone cannot confirm delivery.

## Check both directions

| Try this | Expected result |
| --- | --- |
| In Dagsverk, change only `rød sekk` to `gul sekk`. | The same notebook updates. All three text markers and the picture pages remain in order. |
| On reMarkable, check **Pakk den blå termosen**. | Dagsverk keeps the original asterisk and bold markers in `* [x] Pakk den **blå** termosen`. The linked task completes once. |
| On reMarkable, uncheck it again. | The same task reopens. The other two checkboxes and the code sample stay unchanged. |
| On reMarkable, change only `sju ærfugler` to `åtte ærfugler`. | Only that sentence changes in Markdown. The YAML header stays in Dagsverk. The escaped colon, links, highlight and code fences survive. |
| On reMarkable, add a native unchecked item **Ta med tau** below the packing list. Then check it after the next sync. | Dagsverk creates one linked task and updates it on the second pass. |
| In Dagsverk, turn **Synchronization** off, change `gul sekk` to `grå sekk` and save. | The tablet keeps `gul sekk` while paused. Turn synchronization back on and check for `grå sekk` in the same notebook. |

## Try concurrent edits

Use a test account with no other pending changes. Start each round with
matching copies. Turn **Synchronization** off in Dagsverk. Edit one copy
in Dagsverk and the other on the tablet. Save both, close the notebook
and let the tablet send its edit to the cloud. Turn synchronization
back on in Dagsverk.

- **Independent changes.** Change the colour of the backpack in Dagsverk
  and change `Koppen er grønn.` to `Koppen er blå.` on the tablet.
  Both edits should arrive automatically.
- **Same sentence.** In Dagsverk change `Vi møtes ved kaia.` to
  `Vi møtes ved kiosken.` On the tablet change it to
  `Vi møtes ved fyret.` Open **Compare** in **My Account → reMarkable**.
  Check the last common version and both edits. Try each row in a
  separate round. Between rounds restore the original sentence on one
  side and wait for both copies to agree.

| Decision | Expected in both copies |
| --- | --- |
| **Use the Dagsverk version in both apps** | Vi møtes ved kiosken. |
| **Use the reMarkable version in both apps** | Vi møtes ved fyret. |
| **Merge the text myself** and edit the draft | Vi møtes ved kiosken og går til fyret. |

After **Apply decision**, let the next pass finish. Check that the note
is still selected, there is only one notebook and the conflict stays
resolved after reopening. If only a local save is offered, leave the
decision open and record the layout warning.

## Check which copies sync

Use fresh disposable copies for these independent checks. Save a clean
copy of the file outside the vault first.

| Try this | Expected result |
| --- | --- |
| Select just **Fjordtur**. Leave an unrelated test note in the same folder unselected. | Only **Fjordtur** appears in the tablet library. |
| Rename the selected note in Dagsverk. | The existing notebook follows the rename. No duplicate appears. |
| Leave sync enabled and move only the unmodified test notebook to the tablet’s trash. Keep the Dagsverk note. | After the cloud confirms the move, the next sync restores one notebook. Leave the trash intact while testing. |
| In Dagsverk, choose **Remove from reMarkable**, then edit the note. | Both copies remain. The new edit stays in Dagsverk. |

## Include two PNGs

Before the first sync, place [banner.png](../../../server/web/tests/fixtures/banner.png)
and [two-pages.drawio.png](../../../server/web/tests/fixtures/drawio/two-pages.drawio.png)
next to a fresh copy of `Fjordtur.md`. Rename the second image to
`Tur plan.drawio.png`. Insert these lines just above **FINISH**.

```markdown
![[banner.png|240]]

![Turplan](Tur%20plan.drawio.png)

```

Import the folder under **My Account → Notes → Import notes**. Choose
**Create tasks from their checkbox state** and check the three filenames
before choosing **Import new files**. Sync just the Markdown note.
Expect a colour grid on page 5 and a green box labelled **Stage A** on
page 6. Check both links in Markdown after a text edit.

## Finish with ink

On the tablet, circle **Naustet** on page 3. Reopen and confirm the
circle is still selectable. After sync, use **Note tools → View diagrams**
in Dagsverk. Switch between **Diagram** and **Annotated**. Only the route
should carry ink. Move the mark on the tablet and check again.

For a layout conflict, change `B[Naustet]` to `B[Brygga vest]` in
the Mermaid source while the circle is still there. Look for the
previous annotated drawing alongside the new source. Leave the review
open if the placement is uncertain. Use the original test file for a
fresh run.
