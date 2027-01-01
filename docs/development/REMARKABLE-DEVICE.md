# Check synthetic notebooks on a test tablet

This kit contains six synthetic notebooks and successive local edits.
It was checked with a packaged Dagsverk reader. A physical tablet may
reject the format or change the document during import. Use only a
disposable test library and a tablet intended for testing. Keep personal
notebooks, production accounts and device credentials out of this test.

## Check the kit

Set `kit` to the absolute path of this directory. Run the commands from
the matching Dagsverk checkout with Python 3.13 and JDK 21 on PATH.
Use the same trusted server ZIP and adjacent checksum used to make the kit.

```sh
kit=/path/to/exports
dist=server/target/distribution/timekeeper-server.zip
( cd "$kit" && sha256sum -c SHA256SUMS )
( cd "$(dirname "$dist")" && sha256sum -c "$kit/SERVER.sha256" )
```

The checksums detect changed files. Keep the originals. Each row below
is one notebook with a unique identity for this run. Later archives in
the row share that identity. **Only the starting archive is an import
candidate.** Keep the later archives on the computer for comparison.
Importing several versions could overwrite or duplicate the notebook.

| Starting archive | What to inspect | Reference edits |
| --- | --- | --- |
| `mixed/original.rmdoc` | **Blåbær 🫐** as a heading, one native checkbox, bold **tekst**, a pen mark, a table and a colour grid on one page | Change `Første` to `Midtre`, then `Midtre` to `Tredje`. Check the text styles, pen and both pictures after each reopening. |
| `figures.rmdoc` | Typed text on page 1, the table on page 2 and the flowchart on page 3 | Change `Field notes` to `Field plans`, then `Field plans` to `Field tests`. Insert `Bring the map` directly below the heading. Finally delete just that paragraph, including its line break. |
| `checklist.rmdoc` | Native heading, subheading, checkboxes, bold, italic, a bullet and two picture pages | Check **Pack the blue bag**, sync, reopen and export. Compare against `checked.md`. Keep `checked.rmdoc` offline. |
| `trail.rmdoc` | One scrolling text page with **START**, **Trail 07** and **FINISH** in that order | Edit a word near **START**, then close and reopen. Check **Point 07.1** and reopen again. Verify both edits, all three markers and the neighbouring tasks. |
| `diagrams.rmdoc` | **Coast route** on page 1, identical Mermaid pictures on pages 2 and 3 and identical PlantUML pictures on pages 4 and 5 | Draw on pages 3 and 5 only. Keep the simulated `diagrams-marked.rmdoc` on the computer. |
| `inline.rmdoc` | **Fjord guide 🫐** on one scrolling page. Look for a table, flowchart with a blue arrow, sequence and colour grid | Follow the reflow check below. Keep `inline.md` as a text reference. |

Some Markdown files include hidden frontmatter. The separate JSON files
record private source mappings. Neither belongs in the tablet library.
For the mixed notebook the typed source excludes its two placed images.
The small tick to the right is a pen stroke, separate from the checkbox.
The wiki reference to Øya remains text on the tablet. The Python code
and its fences use ordinary text.
If you see a literal `#` before Blåbær, `- [ ]` or `==tekst==`, record
the problem. Do the word edits separately from checking the box.

The kit generator checks two additional Unicode edits on the mixed
page with the packaged writer. These are temporary proposals. Each
must trigger layout review. To repeat that test locally with a fresh
browser export, see “Test edits on a mixed page” in the matching
checkout's `docs/development/REMARKABLE-RIG.md`.

## Check pictures as the text moves

**Fjord guide** is an experiment. The kit attaches each picture to a
different blank paragraph below a caption. The empty rows in
`inline.md` reserve space. The pictures and pen mark live in the
notebook. Dagsverk does not use this experimental layout when sending a note.

1. Check the text, the literal `[[Trip log]]` reference and the indented
   code. Check that the four pictures follow their captions and that you can
   scroll from the heading to **FINISH** without changing pages. Record
   any overlap or clipping before attempting edits.
2. Insert a few lines above **1. Distance table**. Reopen and check that
   all four pictures moved with their captions. The blue arrow should
   still point to the flowchart under **2. Route**.
3. Move just the arrow with the lasso. Reopen, erase it, reopen again
   and check the text, checkbox and four pictures. Keep a separate
   export at each stage for comparison.

Compare the fresh baseline with the export after inserting lines.
Use the original typed Markdown only if the baseline matches it.

```sh
observed=/path/to/fjord-observations
python3.13 -B scripts/remarkable/check_exports.py --distribution "$dist" \
  --source "$kit/inline.md" "$observed/baseline.rmdoc" "$observed/inserted.rmdoc"
```

The panel numbers follow the current previews on each page. In the
unmodified sample, panel 2 contains one picture and one pen stroke.
The checker follows each visible group's native identity and the
text references of its parent groups. **Text attachment changed**
means the references differ or the group is new. **Text attachment
lost** means a reference still points to a paragraph that disappeared
since the previous export. Both need review even with identical crops.
An unchanged reference alone cannot show where the tablet drew the group.

## Distinguish duplicate diagrams

Use a fresh copy of the Coast route sample for each device. Draw an
arrow over the second copy of each diagram. Reopen and export. Check
that pages 2 and 4 remain clean. Move just one arrow with the lasso,
edit the words **Next stop** on page 1, reopen and export again.
Erase each arrow without deleting the picture, then reopen and export.
Keep the exports in order. Record the model, firmware, page number and
which objects could still be selected independently.

For a paired synthetic library, also check the note after two sync
passes. In **Note tools → View diagrams**, compare the two copies in
each language using **Diagram** and **Annotated**. With ink still on
page 5, change only the last `Bus` to `Van` in Dagsverk. The original
marked picture should remain available beside the new diagram during
review. Keep the original evidence before resolving a conflict.

### Compare the two copies offline

To isolate changes to a picture, start with the baseline exported
from the tablet before adding any marks. Keep the text unchanged for
this sequence. Export again after marking pages 3 and 5. Move just the
picture on page 3, reopen and export, then export once more after a
second sync or reopening. Keep these four observations together.

```sh
observed=/path/to/coast-observations
python3.13 -B scripts/remarkable/check_exports.py --distribution "$dist" \
  --source "$kit/diagrams.md" --expect "$kit/diagrams.md" \
  "$observed/baseline.rmdoc" "$observed/marked.rmdoc" \
  "$observed/moved.rmdoc" "$observed/reopened.rmdoc"
```

Expect `REVIEW` for a changed picture or stroke. Each step compares
the existing picture pages in order. Check the page numbers against
the tablet. For pages 2 and 4, look for unchanged values throughout.

| Field | What the comparison checks |
| --- | --- |
| Items and assets | The ordered image item IDs and assigned asset IDs. Changes to an existing author slot also affect the item check. |
| Geometry | The ordered picture vertices and texture coordinates, even if a cropped preview looks identical. |
| PNG files | The linked file set and its exact bytes. This can change without changing the image size. |
| Stroke records and tombstones | The page's native pen and deletion records, including history. |

These results describe changes on a page. Verify visually which
picture each stroke follows and whether the tablet can still move
and erase it. Do not infer a stroke association from an unchanged ID.
The rig also moves one marked copy and substitutes a different
flowchart at the same pixel size in temporary files. Those files stay
outside the import kit.

## Keep each observation separate

1. Record the date, tablet model, firmware and transfer method. If
   native import is unavailable or the notebook fails to open, record
   that result and stop that case. Never force a replacement.
2. After importing the starting archive, reopen the notebook, inspect
   every page and export a fresh baseline from the test library. The
   tablet may assign a new document ID. Keep its baseline and all
   later browser exports outside the kit under different filenames.
3. For each reference edit, change only the specified text. Close and
   reopen the notebook. Check that it remains editable, then export
   it again. Inspect line breaks, page order, pen position, image size
   and placement. Compare the graphics with `table.png` and
   `flowchart.png`. Record any layout drift even if the files pass.
4. Compare successive exports of this same tablet document. For the
   mixed notebook, set `observed` to the directory of untouched exports
   named as below. The checker reads local files and prints counts.
   Each `--expect-step` gives the exact Markdown after one edit, in order.

```sh
observed=/path/to/observations
python3.13 -B scripts/remarkable/check_exports.py --distribution "$dist" \
  --source "$kit/mixed/original.md" \
  --expect-step "$kit/mixed/first-edit.md" --expect-step "$kit/mixed/second-edit.md" \
  "$observed/baseline.rmdoc" "$observed/first.rmdoc" "$observed/second.rmdoc"
```

For the three-page notebook, use a separate directory for its own baseline
and four edits. Keep both the insertion and the deletion. The final typed
text matches the second heading edit, but the notebook must also record
the deletion. An older export with the same visible text cannot prove that.

```sh
observed=/path/to/figure-observations
python3.13 -B scripts/remarkable/check_exports.py --distribution "$dist" \
  --source "$kit/source.md" \
  --expect-step "$kit/first-edit.md" --expect-step "$kit/second-edit.md" \
  --expect-step "$kit/inserted.md" --expect-step "$kit/second-edit.md" \
  "$observed/baseline.rmdoc" "$observed/first.rmdoc" "$observed/second.rmdoc" \
  "$observed/inserted.rmdoc" "$observed/removed.rmdoc"
```

PASS means the checked data agreed. REVIEW means another native change needs inspection.
BLOCKED means the inputs or expected result could not be verified.
Preserve every original in all three cases.

For each pair, record the counts on the existing pages. Stroke and image
item records include native history. Live placements count resolved images.
The checker counts a linked PNG only once on a page even if it is used twice.
Look at the number of changed pages as well as the totals. Moving a picture
can change the placement and leave both the count and the PNG unchanged.
An added page is reported separately.

Only after the text checks, test native ink separately. Add a small
mark, reopen, move it and erase it in distinct steps. Record the visible
result and export after each step. Pen changes are expected to require
review by the text-only comparison. A passing text check cannot establish
editable ink, offline cloud reconciliation or safe publication.

Repeat with a placed image. Move it, resize it and remove it in separate
steps, retaining each export. Confirm the other image and the typed
Markdown remain editable. Record placement, cropping, nearby ink and any
unexpected changes after reopening. Stop the case if a change is unsafe.

## Compare a separate handwriting-only notebook

Use a disposable drawing that has at least one visible pen stroke,
no typed text and no placed images. Keep a baseline and one export
after each operation. Set `observed` to that separate directory.

```sh
observed=/path/to/pen-observations
python3.13 -B scripts/remarkable/check_exports.py --distribution "$dist" \
  --ink-only "$observed/baseline.rmdoc" "$observed/added.rmdoc" \
  "$observed/moved.rmdoc" "$observed/erased.rmdoc"
```

Compare the number of visible strokes to what you saw after reopening.
A move can leave that number unchanged. REVIEW is expected after a pen
edit, even when erasing the new mark restores every pixel of the first
preview. The native history can still differ. Use the earlier text
checks for mixed pages.
