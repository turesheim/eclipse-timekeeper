# Dagsverk web client

Open `/web/` for Desktop or `/mobile` for Mobile on your Dagsverk server. Use
the same account as Eclipse to share work records between clients. First
installation, password recovery, passkeys
and API tokens are covered in [Accounts](ACCOUNTS.md).

On Mobile, use **Today** to see the day's calendar and write in your daily
journal. Use **Tasks** to review and complete tasks or track time on a task.
The work-session and activity timers are available from both views. Saved
draw.io diagrams display inline. Open Desktop to create or edit diagrams.

Existing bookmarks and home-screen shortcuts at `/web/` still open Desktop.
Use the **Mobile** link in Desktop navigation to switch, then save `/mobile` as
your phone shortcut. If a link opens a Desktop-only view from Mobile, follow
**Open in Desktop** to reach it with the same sign-in.

## Track work

A **work session** records a work period for a client and optional project.
An **activity** records time on a task. Their timers are independent; starting or
stopping one does not start or stop the other. Work sessions do not require a
task or activity link.

The Work Session card shows the running or most recently completed session.
Its Edit and Delete actions apply to that displayed session. Use Week or Calendar to find and
edit older sessions. Activity timers and manual time entry are
available through tasks and Activities.

Activities shows recorded task time and daily totals.
Labels classify activities and are managed under **My Account → Labels**.

<details>
<summary>Work-session screenshots</summary>

![Work session on desktop](../assets/screenshots/bootstrap-work-session-desktop.png)

![Work session on a narrow screen](../assets/screenshots/bootstrap-work-session-narrow.png)

</details>

## Today, Week and Calendar

Today combines the daily journal, calendar events and recent notes. Week places
planned calendar time alongside recorded work. Calendar provides day/month
navigation and summaries; select a day or item for its details and available actions.

Select a week number in Today's mini calendar to open its weekly note in the
journal pane. On phones, use the week note button beside the date. Select a day
or close the weekly editor to return to the daily journal. Today saves pending
changes before switching entries.

Planned tasks use the same compact cards as the other Today summaries, with the
client's color along the edge. Select a task to open its details without leaving
your daily note. The popup includes task links and authenticated attachment images
from its Markdown or HTML description. Closing it returns focus to the task.
Read-only sessions can view details and images; editing and tracking require write
access. Remote image URLs remain text rather than loading external content.

Dates and totals use the account's time zone. Change it under
**My Account → Profile → Time zone**. An explicitly chosen zone follows the account
across devices; changing browser language does not change it. Public holidays
use a separate country preference.

Calendar feeds can supply events and read-only to-dos without provider sign-in.
Google and Microsoft accounts can provide calendars and tasks through
[Internet accounts](TASK-PROVIDERS.md). Selected calendars and task lists
synchronize automatically. Converting a calendar event to worked time still
requires confirmation.

<details>
<summary>Calendar screenshots</summary>

![Calendar month on desktop](../assets/screenshots/track-month-desktop.png)

![Calendar month on a narrow screen](../assets/screenshots/track-month-narrow.png)

</details>

## Tasks and projects

Tasks combines native tasks with published calendar to-dos. Use Today, All,
Time critical, client and category filters to find work. **Hide completed tasks**
is initially enabled. Calendar to-dos remain read-only; native tasks support
editing, completion and activity tracking. Bulk completion reviews the visible
native-task count before writing.

Clients represent customers, not login accounts. Projects group work for a client;
tasks can also have a direct client assignment. A project report opens separately
and uses the account's reporting zone. Google Tasks imports automatically;
supported local edits synchronize automatically after two-way OAuth consent.
Read-only access never sends those edits to Google.
See [task providers](TASK-PROVIDERS.md) for supported operations and reconnect steps.

To retire a client, open Account → Clients, edit it and set **Client status** to
**Retired**. Its work, tasks, notes and existing mappings stay associated with it.
It appears where those records are displayed, and is omitted from new assignment
choices along with its projects. Client administration hides retired clients by
default; select **Show retired clients** and edit the status to **Active** to restore
one. Restoration keeps the same client and history.

## Notes and journals

Use Notes for folders, Markdown documents and attachments. Today edits the daily
journal; Week and calendar details can open related notes. These views share the
same stored document. Opening calendar details alone does not create a note.

The editor supports formatted and source views, links, lists, code and diagrams.
See the [Markdown editor guide](../user/MARKDOWN-EDITOR.md) for shortcuts and supported
syntax. **Open in workspace** saves pending edits before opening the document in
Today or Notes. A failed or conflicting save keeps the draft available for review.

Search covers notes, journals and published event details. Prefix a query with
`note:`, `journal:` or `event:` to narrow it; `file:` searches the filename catalog,
including folders and attachments. Results can stay open while you edit.
[WebDAV](NOTES-WEBDAV.md) provides access from other clients; use a separate API
token for each client and review synchronization conflicts before overwriting files.

For the optional read-only test, open **My Account → reMarkable**.
See [Check a reMarkable connection](../user/REMARKABLE.md) for pairing,
selection and recovery. Saving a selection leaves document transfers off.

<details>
<summary>Notes screenshot</summary>

![Notes folder tree and editor](../assets/screenshots/notes-workspace-expanded.png)

</details>

## Account and appearance

Select your initials on the workspace toolbar to open **My Account** for Profile,
Labels, Internet accounts, Notes, API tokens and appearance settings. English
and Norwegian Bokmål are available. The browser
language is the default; an explicit account choice takes effect after reload.
Themes and typography settings change presentation, not stored Markdown or work data.

Passkeys can sign in and authorize supported account actions. Changing server
settings and running protected backup/restore actions still require the current
administrator password.
Administrators manage access through `/admin/`; their role does not reveal other
users' work records. See [accounts and recovery](ACCOUNTS.md).

<details>
<summary>Passkey management screenshots</summary>

![Passkey management on desktop](../assets/screenshots/passkeys-desktop.png)

![Passkey management on a narrow screen](../assets/screenshots/passkeys-mobile.png)

</details>

## Import, export and recovery

Use [Toggl Track import](../user/TOGGL-IMPORT.md) to review time entries before applying
an import and to inspect its history or Undo actions. Use
[personal account archives](../user/ACCOUNT-DATA.md) to review and transfer one account's
work. Imports allocate new identities; they do not overwrite a different account.

An account archive is not an installation backup. Administrators use
[full-instance backup and restore](INSTANCE-BACKUP.md) to preserve accounts,
credentials, Notes and installation security material together.

<details>
<summary>Import and archive screenshots</summary>

![Toggl import review](../assets/screenshots/toggl-import-review.png)

![Toggl import history on a narrow screen](../assets/screenshots/toggl-import-history-narrow.png)

![Account archive review on desktop](../assets/screenshots/account-data-review-desktop.png)

![Account archive review on a narrow screen](../assets/screenshots/account-data-review-mobile.png)

</details>

## Synchronization and problems

Clients signed into the same account refresh committed changes automatically.
Read-only access permits inspection but disables writes. If another client changes
an edited record, review the conflict and current values before saving again.
An uncertain response can mean a write committed: inspect the current record or
operation receipt instead of repeating it.

During a connection failure, recoverable drafts remain in the current tab;
Refresh retries synchronization. Sign-out and authorization failures clear local
account data and drafts. Do not use a draft as a backup.

**About** identifies the running server version, source commit, build time,
recorded deployment time and process start. Give that identity to the operator
when reporting a problem. See [API diagnostics](API-DIAGNOSTICS.md) for a read-only
investigation workflow. Browser implementation and test commands are in the
[development guide](../development/WEB-CLIENT.md).
