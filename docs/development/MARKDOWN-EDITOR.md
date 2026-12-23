# Shared Markdown editor

`MarkdownField` is the product component used by Notes, Today and the daily,
weekly and event-note dialogs. It owns the common toolbar, plain Markdown source
area, formatting mode, uploads and revision comparison. Hosts supply resource
resolution and guarded save operations; they retain ownership of the day label,
ETag, unsaved state and dismissal decisions.

The [user guide](../user/MARKDOWN-EDITOR.md) defines the supported dialect
and interactions. The original Milkdown decision is recorded in issue #393;
the separate About prototype and its scratchpad controls have been retired.

## Runtime boundaries

- `src/markdown-field.js` manages modes and the in-memory document. YAML
  frontmatter stays separate, opaque and read-only in the formatted projection.
  Unchanged source, BOM and mixed line endings survive a round trip exactly.
- `src/markdown-banner.js` reads supported top-level Obsidian Banners properties
  for a decorative image outside the rich document. Native daily/event bodies
  omit file metadata from the editable body. Daily editor responses provide the
  exact outer `frontmatter` separately, so banner rendering avoids three extra
  serialized vault requests. Event notes and older servers retain the Notes API
  fallback. Neither path adds metadata to a body write. Previews use the
  same authenticated resolver/raster checks and are disposed on mode, note or
  account changes. Ordinary prose edits preserve banner metadata; automatic capture
  and explicit daily actions use the guarded full-file updates described below.
- `editor/milkdown.js` provides the shared Milkdown/ProseMirror schema, history,
  keyboard behavior and semantic admission guard. `editor/markdown-source.js`
  reuses unchanged top-level Markdown spans after a rich edit. When only task
  checkboxes change, it patches the parsed markers in the original source.
  This retains list numbering, bullet style, indentation and line endings.
  The patched document must have the same meaning as the current rich document.
  Unfamiliar blocks remain inert editable source fragments.
- Markdown source is a native textarea. There is no enhanced-source editor,
  source-tools toolbar or split-preview renderer. Switching modes retains the
  rich document/history when it can be reconciled. Notes and Today provide a
  host-owned `NoteContents` sidebar using the same heading and navigation API in
  either mode; selecting a heading does not reserialize the document.
- `src/markdown-experience.js` adds resource-aware completion, existing-asset
  selection, image properties and guarded revision comparison through the same
  component. `src/markdown-actions.js` groups these and host document actions in
  one keyboard-accessible popover. Cursor and scroll positions remain in memory
  while the host is open; new Notes documents initially open formatted.
- `editor/code-highlight.js` supplies read-only language parsers for code-block
  decorations. It lazy-loads only for code content, preserving the block's
  authored source. Pinned highlight.js grammars supply validated decoration
  ranges; unknown languages and fences over 200,000 characters remain plain.
  `shell` fences use the Bash script grammar without requiring a prompt;
  `console` and `shellsession` retain the prompt-aware transcript grammar.
  Arrow Down from the last visual line, Arrow Right at the end, or clicking below
  a final code block moves to following prose. An empty trailing caret paragraph
  does not change the authored Markdown until text is entered.
  The top-right badge groups language selection and copying. Theme surfaces stay
  unchanged; token foregrounds blend existing semantic and body-text colors.
- Emoji shortcodes use a micromark token and an inline atom, preserving the
  authored alias through source switches, undo and serialization. The pinned
  local gemoji data is regenerated with `npm run vendor:emoji`; code, escapes
  and URL destinations remain literal.
- Pasted HTTP(S) URLs become links with autolink source spelling. The link schema
  retains this spelling through DOM edits and source replacement; explicitly
  authored resource links keep their normal Markdown syntax. Plain paste and
  code remain literal, and URL-over-selection retains the selected label.
  Link marks end at their boundary, so following prose does not extend the label.
- Mermaid fences use an atomic presentation node and lazy-load the locally
  bundled Pele renderer. Formatted mode shows only an inert SVG image; Markdown
  source edits its complete fenced text. Theme colors are embedded in the image,
  and theme/container-width changes redraw it. Links and images are disabled;
  the 10,000-byte source bound and 300-edge limit remain in place. Pele also
  bounds SVG output to 2,000,000 characters. External-resource requests are rejected.
  Safe HTML anchors project through the normal link schema; authored HTML is
  never inserted as executable document content.

The component retains private drafts in memory. Clearing a host or ending its
session destroys the formatted projection and clears its source. The shared `DocumentAutosave` queue serializes guarded host writes, drains edits
made during a save and flushes before navigation. Writes are debounced for one
second with a five-second typing deadline; failures keep the draft and block
navigation. Unknown replies are reconciled by reads before further writes. Body edits
and day labels use independent records and validators.

Note dialogs keep their content inert until the note read completes. Close stays
available while loading; mode and editing actions become available against the
loaded document. This prevents an early mode selection from being overwritten
by the initial formatted projection.

## Assets and licenses

Install the pinned dependencies, then regenerate editor assets and attribution:

```sh
npm ci --ignore-scripts --prefix server/web
npm run vendor:editor --prefix server/web
npm run vendor:mermaid --prefix server/web
npm run vendor:notices --prefix server/web
npm test --prefix server/web
```

The build-time entries are `editor/milkdown.js` and `editor/code-highlight.js`.
Maven packages their generated local ESM/CSS under `src/assets/milkdown`.
There is no runtime bundler, Node service or external editor CDN.
`editor/mermaid.js` adapts Pele to the existing Mermaid fence and asset URLs;
`vendor:mermaid` regenerates its local bundle and complete upstream license.
Pele uses its own layout and CSS theme variables, so Mermaid theme directives
do not reproduce Mermaid.js styling. Math labels retain TeX source; no external
math or icon resolver is installed.
`vendor-editor.mjs` follows the actual bundle graph and records complete licenses
and dependency versions. Unknown or missing licenses fail generation. About's
highlight.js attribution includes its pinned version and complete BSD-3-Clause
license. The obsolete direct CodeMirror/Lezer language dependencies are removed.

Deterministic uncompressed sizes are recorded in `assets/milkdown/sizes.json`;
the generation log also reports local gzip estimates. Compare that metadata
rather than carrying historical prototype sizes forward as current measurements.

## Verification

Component tests use the real `MarkdownField` through test-only Playwright routes
and small file-load/capture adapters under `tests/fixtures/editor`. These fixtures
are outside Maven's web resources and are never shipped. Tests explicitly check
that the retired prototype and enhanced-source asset return 404.

Editor/fidelity cases cover exact untouched Markdown, edited-block preservation,
opaque metadata, mode-switch history, ordinary Backspace, checklist caret and
keyboard behavior, paste/drop, code highlighting, Mermaid, safe links and
read-only access. Notes/Today/journal suites exercise the same component with
actual authenticated persistence. Manual-client acceptance verifies guarded
folder synchronization and browser edits against the packaged server over HTTPS.
The [#515 verification record](../verification/MARKDOWN-EDITOR-515.md) separates
historical measurements from current implementation and platform coverage.

The [#548 presentation verification](../verification/MARKDOWN-EDITOR-548.md)
records the subsequent code badge, link, diagram and note-action coverage.

The bookmark action attaches to the top edge of Notes and inline journal cards.
Its ribbon has a straight top in the filled, add and remove states.
It has no button border: a filled bookmark marks saved metadata, an outlined plus
adds it, and an outlined dash appears when removing it with pointer or keyboard.
A visible keyboard focus outline and a touch target of at least 44 pixels remain.
Popup bookmarks align with their note-content edge below the window controls.

**Associate with client or project** appears in Notes/Today **Main actions** and in
**Note tools** for dialog editors, including empty daily/weekly pages.
The dialog lists every owned client and its optional projects, including those outside
the workspace focus filter, and **No client** removes the association. A small
client/project name and color marker appear at the top right of the note. Read-only sessions
can see the label. Selecting a client does not save a body draft or change its
bytes, dates or content ETag. Stale or uncertain association writes are resolved
by reading metadata; another write requires an explicit choice. Saved event
notes, native journal editors and ordinary note popups share this behavior.

An associated note supplies the client/project of new checklist tasks. Changing
its association updates existing linked tasks atomically without rewriting the
note. Normal task dependency rules apply; a conflict leaves all records intact.

While the caret is in a checkbox item, a compact **+** to the left of its checkbox opens **Edit task details** in
both editor modes. The compact dialog offers client, project, scheduled day,
deadline, priority and notes for that item's existing task. It flushes the note
draft before resolving the source location, preserving duplicate task identity
and the note's bytes. Per-task assignments survive later prose edits. Metadata
saves use the task ETag; stale results retain the dialog draft until explicit
reload, and uncertain results are checked by reading without replaying a write.
The shared field supplies this behavior in Notes, daily/weekly journals, saved
event notes and note popups. Read-only fields do not offer the control.

## Text snippets

**My account → Text snippets** stores up to 50 private keyword/expansion pairs.
Type a keyword and a space in either editor mode. Defaults are `;dt` (current
account date/time), `;dd` (date), and `;tm` (time). `;dd+7` adds seven calendar
days; `;dd+1m` adds one calendar month, clamping to the last valid day. Negative
offsets work too. Saving an empty list disables expansion; Restore defaults
removes the account override. Existing profile writes that omit `textSnippets`
preserve the saved list. Snippets follow the account time zone, independently
of the date of the open journal page.

Templates support the [Alfred date/time placeholder syntax](https://www.alfredapp.com/help/workflows/advanced/placeholders/):
`{date}`, `{time}`, `{datetime}`, `{isodate:yyyy-MM-dd}`, `{isotime:HH:mm}`, and
`{date +1M -7d:MMMM yyyy}`. Placeholder arithmetic uses `Y`/`y` for years, `M`
for months, `D`/`d` for days, `h` for hours, `m` for minutes and `s` for seconds.
Calendar arithmetic preserves civil time. ISO-prefixed formats use English
month/day names; other formats follow the account locale. Supported custom
format fields are `yyyy`, `yy`, `MMMM`, `MMM`, `MM`, `M`, `dd`, `d`, `EEEE`,
`EEE`, `HH`, `H`, `hh`, `h`, `mm`, `m`, `ss`, `s`, `a`, and quoted literals.
Localized styles are `short`, `medium`, `long`, and `full`. `{cursor}` positions
the caret. Unknown placeholders and unsupported formats remain literal;
clipboard, workflows, scripts, recursive snippets and HTML execution are not
supported.

Expansion requires a typed space and a collapsed selection. Code blocks,
inline code, links, paste, IME composition and read-only editors leave the
shortcut literal. One Undo restores the shortcut. The expansion is plain text,
including multiline content. Each template is bounded to 8,192 Unicode code
points; account templates are limited to 64 KiB of UTF-8 text in total.

## Saved daily banner presentation

`daily-banner-automatic.js` renders bundled seasonal artwork immediately for a
civil day. It requests weather only when the profile has a location and no saved
three-slot forecast. Empty days and read-only sessions remain presentation only.
Existing daily notes capture a private artwork asset and the available forecast
in the background. Missing saved forecasts can be filled later; populated saved
forecasts and authored custom images are preserved. Imported banner metadata
without a Dagsverk snapshot, unsupported properties and unknown snapshot versions
are left opaque and are not captured automatically.

Weather, full-file preparation and artwork uploads stay outside the autosave
queue. `DocumentAutosave.exclusive` drains prose, performs the conditional metadata
write, then drains edits made during that write before navigation can finish.
Hosts adopt the new header and validators without rebuilding the rich editor or
its undo history. A final full-file read must match the host's current validator;
stale and uncertain results retain the draft and require recovery. Date/account
generations fence late replies. Captures require the existing note identity and
never recreate a missing note at its former path. Recent notes rebuilds its
expanded pages atomically from a fresh snapshot after metadata changes, retaining
the requested extent and focused entry. A changed date window resets paging. Catalog lookups retry at most twice after
a cache invalidation or stale snapshot while their account and note remain the
same; changing either cancels the old lookup.

`daily-banner-tools.js` also provides explicit capture, image and restore actions.
These flush host autosave before reading the complete vault file and perform an
ETagged update through `vaultEditorResources`. Ordinary body edits keep frontmatter
opaque. Banner updates patch only owned top-level properties, retaining unrelated
YAML, line endings, BOM and prose. Imported custom banners keep their crop; known
seasonal assets use natural proportions with mobile forecast content below them.

`dagsverk_seasonal_banner` is a YAML text property containing version-1 JSON:
`date`, `zoneId`, `season`, `seasonal` (private vault `reference`, `x`, `y`, catalog
`id` and `version`), and `forecast` (zero or three slots with local `time`,
`condition`, saved localized `label`, `temperature` and `temperatureCelsius`).
Forecast proposals also retain provider `instant`, `symbol`, `provider` and
`capturedAt` for provenance. The current standard banner fields can override the
saved seasonal image. Restore changes only those fields. A populated saved forecast
never fetches weather. Each captured illustration is copied into the private vault,
so WebDAV and account archives preserve the original bytes. Saved seasonal images
use canonical path resolution and a binary read, with the bundled version as an
immediate placeholder; unchanged images remain visible during metadata refresh.

`GET /api/v1/daily-banners/{date}/preview` reads the authenticated account's
optional `weatherLocation` and time zone. MET Norway Locationforecast requests
use a fixed HTTPS host, bounded transport, an identifying User-Agent, a
three-hour cache, coalescing and bounded concurrency. Missing data or provider
failure returns a seasonal-only proposal. No account identifiers or tokens are
sent. Slots use three distinct provider points on the local date, closest to
09:00, 12:00 and 15:00; their actual local times are saved and displayed.

Original catalog artwork is generated by `vendor-seasonal-banners.mjs` using
only Node standard libraries. It is covered by the repository license and has
no external assets. Run `npm run vendor:seasonal-banners --prefix server/web`
and inspect generated images when adding artwork. Existing versions are
immutable: use a new version/path for changed art. Unit and asset checks verify
that the checked-in PNGs match the deterministic generator.

## PDF attachments

Formatted notes render owned PDF embeds such as `![[Report.pdf]]`,
`![[Report.pdf#page=2|600]]` and `![Report](Report.pdf#page=2)` using a
locally bundled PDF.js worker. The preview renders one page to a canvas with
previous/next controls. PDF pages fill the available horizontal space,
including when an existing Obsidian embed specifies a width. Insert asset
creates an inline embed for an existing PDF attachment. The Markdown reference
and attachment bytes are kept unchanged. The existing link opens the original vault attachment, which also
has a paged preview and the download action. Malformed or missing files retain
an attachment link and an error message.

PDF bytes are read through the authenticated vault resource resolver. The
worker and supporting fonts, character maps and JavaScript image decoders
load locally when a preview enters view. No PDF scripting or interactive
annotation layer is loaded. Page canvases are bounded and outstanding loads
and workers are disposed when their editor node is destroyed.
