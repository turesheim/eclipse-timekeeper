# Dagsverk HTTP API v1

This contract defines the shared HTTP boundary for the Quarkus server, remote
Eclipse adapter, browser client and change synchronization.
The embedded implementation remains available and its database is not implicitly
copied, merged or opened by the server.

[openapi.json](../../common/api/openapi.json) describes `/api/v1` using
[OpenAPI 3.1](https://spec.openapis.org/oas/v3.1.1.html). API version 1 is
independent of the Dagsverk product version. The server must serve this
contract at `/api/v1/openapi.json`; publishing the contract does not certify an
implemented server. HTTP behavior follows
[RFC 9110](https://www.rfc-editor.org/rfc/rfc9110.html), bearer authentication
[RFC 6750](https://www.rfc-editor.org/rfc/rfc6750.html), and error bodies
[RFC 9457](https://www.rfc-editor.org/rfc/rfc9457.html).

## Identity and authorization

A bearer token maps to one immutable server owner and read/write permissions.
Multiple tokens/devices may belong to the same owner; rotating a token does not
change resource ownership. A valid read-only token can query its owner's data
but mutations return 403. Missing, invalid, expired or revoked tokens return
401 with `WWW-Authenticate: Bearer`. No owner is selected from a query, body,
external provider identity, Eclipse workspace or token text supplied as data.
The `/auth` endpoints provide account management, web sign-in and personal API
tokens; see [account operations](../operations/ACCOUNTS.md). There is no cross-owner
sharing endpoint. Administrator roles never grant another owner’s business data. TLS is required outside loopback development.
New personal API tokens are returned once by their creation endpoint; token
secrets never appear in resource DTOs, URLs, logs, errors or change notifications.
Web requests may instead use the HttpOnly Secure cookie; unsafe cookie requests
require the memory-only CSRF value returned by `/auth/session`. Successful browser
sign-in responses include `Clear-Site-Data: "cache"` so the reloaded web interface
uses fresh assets. Cookies and browser storage are preserved.

`POST /auth/password` accepts `newPassword` and exactly one of `currentPassword`
or `proof`. Obtain a passkey proof through `/auth/passkeys/proof/options` with
`{"action":"PASSWORD"}` and `/auth/passkeys/proof/finish`. This requires a genuine
account browser session and fresh user-verified WebAuthn assertion. The two-minute,
one-use proof is bound to the password action, owner, browser, session, origin, RP
and account version; it cannot be borrowed from enrollment or removal. Proof
consumption and password replacement are atomic. Success preserves passkeys and
revokes all sessions and API tokens for that owner. Other owners are unaffected.

Stateful clients bind their session to the first authenticated owner. Authorized
responses include `X-Timekeeper-Owner`, the canonical unpadded base64url encoding
of that owner's UTF-8 ID, including empty pages and 204 responses. Send that
value on subsequent requests. The header is an expected-owner restriction and
cannot grant access to a different owner. Malformed, duplicate or noncanonical
values return 400. A valid token mapped to a different owner returns 401
`OWNER_CHANGED` before reading resources or executing a mutation.

Omitting the header retains stateless token-owner behavior for existing API
consumers. Do not reassign issued tokens to other owners. The binding protects
existing sessions if registry configuration nevertheless changes. An existing
client retains its original binding through failures; restoring that owner can
recover the session, while an intentional account switch creates a new session.
The Java HTTP client learns the binding from the response header or resource/
profile `ownerId`, including a first empty page, and never silently replaces it.
Long polling also rechecks ownership while a request is waiting.

Every project, task, label, activity, external reference, profile, cursor,
command receipt and change event belongs to exactly one authenticated owner.
Ownership is immutable. All repository methods (including relation and external
reference lookup, existence checks, lists, reports and deletes) must operate
within that owner scope. Scope is established by the authenticated server
adapter before invoking `DefaultTimekeeperService`, using owner-bound repository
ports. The adapter supplies the authenticated owner to activity commands and
queries; the domain/application services remain independent of HTTP, Quarkus,
Eclipse and Mylyn. Server persistence enforces owner-scoped relations and
external-reference uniqueness, version checks and the single-open-interval rule
within the transaction. Merely checking an activity's `ownerId` at serialization
or filtering a shared repository after a service operation is insufficient.

Account refresh queries read a consistent snapshot of committed data without
acquiring the owner write lock. This covers the change feed, profile, focus
areas, work collections and reports, calendar, journal, vault and Notes search.
Credential and account validity are checked in short transactions before and
after each snapshot. Revocation or account disable prevents the private result
from being returned. First-use owner initialization and legacy vault or search
preparation still run in an owner transaction when needed. Activity queries
and the change feed also fall back to that transaction when the owner's local
day has changed and the server has yet to roll over the activity records.

A foreign resource or foreign relation is indistinguishable from a missing one:
404 `NOT_FOUND`, with no resource contents, versions or owner information.
Foreign filters also return 404. Lists, totals, provider lookups and exported
snapshots cannot reveal other owners. A portable import cannot assign an owner.
External identity `(providerId, repositoryId, externalId)` is unique **per owner**;
two owners may independently track the same Jira issue with different native
UUIDs. Linked tasks preserve their UUID/history when the provider is unavailable
or the reference is removed. `local` remains an embedded-only default and is
never a shared remote authentication fallback.

## Resources and client workflows

| Workflow | Operations |
| --- | --- |
| Projects | List/get, create, replace name, delete unused project |
| Tasks/subtasks | List/get/filter, create, replace summary/URL/project/parent, delete unused task |
| Provider integration | Find by provider identity, link/update/unlink reference with task version |
| Labels | List/get, create, replace name/color, delete unused label |
| Manual time | Create/get/edit/delete an interval with summary and assigned labels |
| Tracking | Read current interval, atomically activate/switch task, stop interval |
| Daily/weekly reports | Query intervals and authoritative daily/task totals in an explicit zone |
| Portable interchange | Export domain snapshot; atomic import with fresh UUIDs and relation remapping |
| Preferences | Read owner profile, explicitly set reporting zone; read and replace owner-private focus areas |
| Concurrent clients | Owner-scoped committed change feed, resource reload, ETag conflict resolution |

Requests use immutable input values; responses are immutable snapshots with
UUIDs, owner IDs and versions, never persistence entities or lazy relationships.
PUT replaces all editable fields. Nullable relations/end/color/URL must be
explicitly present with null when unset. Omitted required fields and unknown
input properties return 400; clients cannot set IDs, owners, versions or manual
flags through normal CRUD. Input length/range/format failures return 422.
Names are trimmed and must contain a non-whitespace character. Optional URLs
are absolute URIs; labels use null or `#RRGGBB`. Unknown query parameters return
400 rather than accidentally widening a query. Invalid JSON and malformed
headers/UUID path parameters are 400. Unsupported media types are 415. Request bodies over 20 MiB return 413 before
JSON processing; transfer limits also apply to exported snapshots. Successful
JSON is `application/json`; errors are `application/problem+json` with matching
HTTP/body status and stable `code`. Clients branch on status/code, not prose.

Clients have an optional `retired` boolean. Creation defaults to false; older records
without the field are active. Conditional updates that omit the flag preserve its
current value. Retirement does not delete or reassign any owned record. The API
continues to return the full directory so historical reports and associations keep
their labels; browser assignment choices exclude retired clients and their projects
except the record’s current assignment. JSON, CSV and account archives preserve the
flag, and import remaps IDs normally. Restoring a client sets `retired` to false.

Tasks may be unassigned. A task without a project can have an optional, owned
`clientId`; tasks in a project inherit that project's client. This business-client
metadata lives in the server adapter, like project and work-session clients.
Legacy writes that omit `clientId` retain the direct assignment. Supplying null
clears it. A supplied client must agree with the selected project. Portable JSON,
CSV and account archives retain direct clients and remap their IDs on import.
Task section and provider responses retain this metadata and return the same
canonical task validators as ordinary reads, so their ETags can be reused.
Subtasks have the same project as their parent, including when both are unassigned.
Self-parenting, cycles, and moving a task with children to another project
are conflicts (409). Deleting a project containing tasks, a task with children
or activities, or a label assigned to activities returns 409; no implicit cascade
loses recorded time. All referenced projects/tasks/labels must be owned.
External references may be included atomically at task creation (the optional
`externalReferences` defaults to an empty list) and are subsequently updated
separately from the editable task fields. A reference conflict at creation must
not leave an orphan task. After an ambiguous provider-linked create, reconcile
through the external-reference lookup instead of creating a duplicate.

`GET /tasks?includeNoteSources=true` optionally adds `sourceNote` metadata to
checklist-task list rows with a currently available owned source. The default
list and canonical task resources/ETags remain unchanged. Trashed sources are
omitted; `/tasks/{id}/note` resolves the current source when navigating.
`GET /tasks?compact=true` returns the compact `TaskListItemPage` projection with
identities, titles, assignments, planning, recurrence and reference information.
Optional empty values are omitted. With `includeNoteSources=true`, source note
metadata excludes the document heading alias. Read `/tasks/{id}` for the full
task and `/tasks/{id}/note` for current source metadata. Cursors bind the compact
filter along with the other query parameters and account revision.

Task planning is a separate conditional `PUT /tasks/{id}/planning` resource.
Its `status` is `NOT_STARTED`, `IN_PROGRESS`, `COMPLETED`, `WAITING`, or
`DEFERRED`; `scheduledDate` is a date-only civil day, and `completedAt` is a UTC
instant or null. The request supplies all three fields, and `completedAt` is
only valid with `COMPLETED`. A missing planning field on task creation uses
`NOT_STARTED`/null defaults. Existing `PUT /tasks/{id}` clients update the
legacy fields while preserving task planning. The scheduled day never implies
a midnight deadline, reminder, or time zone conversion. Further provider task
metadata and synchronization behavior are tracked in #413.

Task checklist items are distinct from child tasks linked by `parentTaskId`.
Each item has a stable Timekeeper UUID, text, completion state, optional
completion instant, and zero-based position matching its array order. Clients
may include `checklistItems` when creating a task. A conditional
`PUT /tasks/{id}/checklist` with `{ "items": [...] }` replaces only that list;
an empty list clears it. IDs and positions must be unique, positions must be
contiguous, and a completion instant requires `completed: true`. The ordinary
task and planning updates preserve checklist items they do not understand.

Task start and due values are separate from `scheduledDate`. A conditional
`PUT /tasks/{id}/timing` supplies both `start` and `due`; `null` clears one.
`{ "kind": "DATE", "date": "2026-03-29" }` is a civil day without a time
or time zone. A `DATE_TIME` also carries `time` and the original `timeZone`
identifier, which may use IANA or Windows naming. Timekeeper preserves that
wall time and identifier, including at DST gaps and overlaps, without deriving
an instant or converting it to midnight. Neither form creates a reminder.
Omitting timing fields on task creation uses null defaults. Ordinary task,
planning, and checklist updates preserve existing timing.

Task importance has separate `priority`, `flagged`, and `urgent` fields.
`priority` is `UNSPECIFIED`, `LOW`, `NORMAL`, or `HIGH`; an explicit `NORMAL`
is distinct from no priority. A conditional `PUT /tasks/{id}/importance`
supplies all three fields and changes no other task data. A provider connector
must retain unsupported flags in Timekeeper without inventing a corresponding
provider value. Legacy task, planning, checklist, and timing updates preserve
importance.
The ordinary task editor can also supply optional `priority` and `due` in
`PUT /tasks/{id}`. These fields and the legacy fields commit atomically under
the supplied task ETag, preserving start values, flags, urgency and other sections.

Task notes use a separate conditional `PUT /tasks/{id}/body` with a complete
`{ "format": "TEXT" | "HTML", "content": "..." }` value. Empty plain text clears
notes. The body is optional on creation and defaults to empty text. Older task
updates and the other task section endpoints preserve it. HTML is untrusted
source content; clients must sanitize it before rendering.

External task references have optional `source` metadata: `createdAt`,
`modifiedAt`, `remoteEtag`, and `remoteRevision`. The timestamps are provider
instants, and the version strings are opaque. A conditional
`PUT /tasks/{id}/external-references/source` addresses one existing reference by
provider, repository, and external ID and replaces its complete source state.
Explicit null clears a value. Older link calls omit `source` and preserve state
for an existing identity. The remote ETag is independent of the Timekeeper
`If-Match` value.

Each reference may also carry a versioned `baseline` containing `capturedAt`
and the normalized `fields` last agreed with that provider. The field map is
sparse: absence means unsupported or unknown, not a request to erase a value.
After a successful provider exchange, use conditional `PUT
/tasks/{id}/external-references/sync-state` to replace `source` and `baseline`
in one task write. A null baseline clears it. Keep credentials and transport
state out of the field map. Ordinary task edits and legacy link updates retain
the baseline; identity replacement inherits it until a new exchange completes.
The snapshot is the comparison base for a later field-level three-way merge.

An explicit local deletion of a task with external identities writes a durable,
owner-scoped tombstone with the deleted task ID, deletion time, prior task
version, and all active and alias
provider identities. `GET /task-tombstones` is paginated;
`GET /task-tombstones/by-external-reference` resolves a former identity. A
tombstone means Timekeeper deleted its local task. It does not mean the provider
deleted its remote item, and a temporary missing provider response must never
be treated as this deletion. The task's `DELETED` change and the tombstone's
`CREATED` change are emitted in the same transaction for retrying connectors.
Tombstones are included in portable transfer and private account archives.
Their record IDs are remapped when imported into another owner, while the
historical deleted task ID remains visible as `taskId`. Older transfers without
the collection still import.

`PUT /tasks/{id}/external-references/replace` atomically changes one current
provider identity using `previous` (provider, repository, external ID) and a
complete `current` reference. Both identities must belong to the same provider.
The old key becomes an `externalAliases` lookup key, so a provider rescan that
changes a remote ID can still resolve the same Timekeeper task. Alias keys are
unique per owner and survive ordinary task edits, archive, and portable transfer.
The new link inherits source, list association, provider data, and baseline when omitted.
Ordinary unlink forgets its current identity and does not create an alias.

Provider accounts and lists have owner-scoped `/task-connections` and
`/task-lists` collections. A connection holds a provider and remote account
identity, display name, access flags, and enabled state; no OAuth or Apple
credentials are stored in these resources. A list holds a stable Timekeeper ID,
remote list ID, connection ID, name, `STANDARD`/`BUILT_IN`/`SMART` kind,
read/write and sharing/ownership flags, presence, and order. Lists are separate
from Timekeeper projects. Repeating an identical create returns the existing
resource; a conflicting representation of the same remote identity returns
409. Updates require `If-Match`. Mark a missing list `present=false` or a
disconnected account `enabled=false`; remote disappearance must not trigger
deletion of local tasks.

A provider list may include `sharing` with a remote owner ID and disclosed
participants and roles. This context is distinct from the list's `shared`,
`owner`, `readable`, and `writable` flags and does not grant Timekeeper access.
Providers may expose only the flags, leaving participant details empty.
`PUT /task-lists/{id}/sharing` replaces the context with `If-Match`; ordinary
list updates preserve it. Portable JSON/CSV and account archives retain it.

Administrator-only `GET /admin/internet-accounts` returns redacted installation
setup and callback URLs. It does not contact a provider by default. With
`?check=true`, it resolves the operator-controlled shared service and reads
`/v1/providers` to report configured registrations. The response is `no-store`
and never includes client secrets, account grants or tokens. The administrator
can inspect the installation client ID and saved/effective sign-in settings.
`PUT` requires a browser administrator session, CSRF, `If-Match` and the current
administrator password. Secret updates explicitly preserve, replace or clear
the private value; OAuth changes apply immediately across server instances without
activating pending authentication or SMTP settings. Shared
service registrations remain independent. A configured registration does not
establish successful live provider consent.

A browser administrator can authorize with `verification: true` to test saved
configuration without creating an account connection. Completion returns
`InternetAccountVerification` with separate configuration, consent, background
access, Calendar and Tasks results; optional task editing checks the granted scope
without making a write. Provider credentials are discarded and temporary managed
grants are queued for deletion. Owner/browser binding, one-use state and current
administrator authority still apply. Settings are rechecked after network calls.
Verification cancellation returns `200` with `verification` and `cancelled`;
ordinary cancellation remains `204`.

Internet account sign-in and synchronization use `/task-providers`, separate from portable connection
metadata. `GET` returns configured-provider availability and owned status with
discovered/selected lists. Its `calendarSynchronization` flag describes whether
new sign-ins support calendars; direct and managed registration support calendars
and tasks independently.
`POST /task-providers/{provider}/authorize` starts a
browser-bound PKCE flow for `google` or `microsoft`; `POST
/task-providers/complete` consumes its one-use state and code. `POST
/task-providers/cancel` cancels an attempt. Credentials remain private and are
excluded from these responses and account archives. The callback is
`/web/task-provider-callback.html` at the public origin; see
[operator setup](../operations/SHARED-SIGN-IN.md).

The managed OAuth service is the default: authorize accepts the selected `services`
(`tasks`, `calendars`) and `language` (`en`, `nb`), and returns a validated
`authorizationOrigin` with its authorization URL. The NAS retains owner/browser
state and PKCE; the managed service holds provider registrations and refresh
tokens. A one-use handoff returns only to the initiating installation. Direct
registration is an explicit operator choice and supports both tasks and calendars.

`PUT /task-providers/{id}/calendars` saves selected calendar IDs and optional
owned-client mappings with `If-Match`. Its `calendarConfigurationVersion` is
independent of task-list configuration. Managed calendar subscriptions are
read-only API sources refreshed by the account worker, never by the URL feed
fetcher. Calendar-only accounts do not create task lists. Plain calendar
subscriptions remain independent and require no provider sign-in.

`GET /task-providers/{id}` reads owned status. `PUT /task-providers/{id}/lists`
replaces selected remote list IDs with `If-Match`; `DELETE /task-providers/{id}`
disconnects with `If-Match`, retaining tasks. `POST /task-providers/{id}/refresh`
queues a bounded background scan and returns 202. Selected lists synchronize
existing tasks and new additions automatically after a complete scan; no initial
import approval is required. The deprecated `reviewAdditions` field is accepted
for compatibility, ignored on input and always false on output. The legacy
first-import preview/approval endpoints remain available to older clients. Private leases fence results
after disconnect, reselection, reconnect or account disablement. These adapters
advertise import-only capabilities and do not perform provider writes.

`/task-list-sections` stores optional, owner-scoped provider groupings inside
one task list. A section has a stable Timekeeper ID, remote section ID, name,
`STANDARD` or `GROCERY_CATEGORY` kind, order, presence, and section write
permission. Discovery is idempotent by list and remote ID. Missing sections
can be marked `present=false`; a list with sections cannot be deleted. These
rows do not create Timekeeper projects or imply that Google Tasks or Microsoft
To Do expose Apple section behavior. An external task reference can point to
a section only when that section belongs to its provider list.
Sections are included in portable JSON/CSV transfer and private account
archives. Their list IDs are remapped with the owned provider list; older
transfers without sections remain accepted.

Each connection also has a versioned `capabilities` declaration. Connectors
replace it conditionally through `PUT /task-connections/{id}/capabilities`.
Entries state whether a field can be read, written, and deleted; an omitted
field means unknown. Ordinary connection updates preserve the declaration.
The initial declaration has no field claims. See
[task sync capabilities](TASK-SYNC-CAPABILITIES.md) for the version 1 provider
mapping and export gate.

`/task-sync-cursors` holds durable, owner-scoped connector progress separately
from task payloads. A connection-level cursor tracks list discovery; a
list-level cursor tracks tasks in that owned list. `INITIAL` has no cursor,
`INCREMENTAL` has an opaque provider cursor or delta URL, and
`RESCAN_REQUIRED` deliberately clears it. Creates are idempotent for an
identical connection/list state; updates and deletes require `If-Match`.
Disabling a connection or marking a list absent retains cursor state and
tasks. Cursors are excluded from portable transfers and account archives:
after restoration, a connector must perform a full scan before interpreting
remote absence as deletion. The opaque cursor is never a Timekeeper version.

`POST /task-sync/preview` compares up to 100 observed items from one owned
connection/list page with linked tasks and each reference's last-common
baseline. The endpoint does not write. Each item has a unique operation ID and
typed provider identity; field presence is the observation mask, while a JSON
null explicitly clears a nullable field. `REMOTE_ONLY` is a candidate local
update, `LOCAL_ONLY` preserves the user's edit, and two different edits to one
field produce `CONFLICT`. A missing baseline produces `NO_BASELINE`, not a
guess. Completion, hierarchy/order, and list/section are paired to prevent
partial changes. The connection capability declaration gates all observed
fields. Unknown or unreadable fields are `UNSUPPORTED` and remain local.
Opposing local-only and remote-only edits within a paired field group are
reported as a conflict, so an apply cannot combine mismatched halves.
Alias matches require identity reconciliation. Existing links must belong to
the requested list. A deleted item is deferred for an unhealthy source or an
incomplete scan; otherwise it requires explicit review and conflicts if the
local task changed. Preview responses include task ETags for a later
conditional apply step. Provider page tokens remain opaque.

`POST /task-sync/import` applies one healthy, observed root task that has no
existing provider identity. Its `operationId` is a durable command receipt; a
retry returns the original result. A repeated observation under a new
operation ID returns the existing task only when the accepted remote fields
still match its baseline. Local edits remain untouched. The connection must
declare the summary readable; other unclaimed fields are skipped and excluded
from the baseline. This initial import accepts the normalized task fields,
including civil schedule, completion, recurrence, reminders, checklist and
provider list association. A connector resolves a remote parent to its owned
Timekeeper task ID and imports parents before children. The child inherits the
parent's Timekeeper project, including no project. Remote changes to existing
tasks go through a separate
conditional apply workflow.

`POST /task-sync/apply` conditionally merges one existing provider observation.
The caller supplies the current task ETag through `If-Match`; the server
recomputes the three-way comparison inside the owner transaction. A remote-only
change updates the task, a local-only change stays local, and a converged
change advances the baseline. Conflicting, unbased, incomplete, cross-list,
alias and deleted observations are rejected. Supported remote fields update
the reference baseline at the same time as the task. The operation ID is a
durable receipt so retrying the exact request cannot apply it twice. Remote
deletions still need a separate explicit review workflow.

`POST /task-sync/export-preview` computes outbound field changes for one
linked task/reference. It compares the current task with that reference's
last-common baseline and includes only fields the connection declares readable
and writable. Clearing a changed field also requires `deletable=true`.
Unbased fields, read-only values, unsupported clears, incomplete paired groups
and list moves produce warnings rather than approximate provider writes. The
endpoint is read-only and returns the current task ETag. A connector must
still enforce provider item permissions, remote ETags and rate limits before
using the proposed fields.
The [connector protocol](TASK-SYNC-PROTOCOL.md) documents page commits,
stable retries, authorization, recovery, and reviewed deletion.

Provider lists and sections can retain an optional `providerData` envelope,
using the same `namespace`, positive `version`, and object `payload` contract as
external task references. This holds observed list type, grocery/list grouping,
icons, colors, pinning, or future provider fields without pretending every
provider exposes those concepts. It is independent of list permissions and
Timekeeper projects. A namespace must equal the owning connection's provider ID
or start with that ID plus a dot. Payload credentials remain forbidden; the
serialized payload is limited to 65,536 characters.

`PUT /task-lists/{id}/provider-data` and
`PUT /task-list-sections/{id}/provider-data` take a required `providerData`
property containing the complete envelope or explicit `null` to clear it. Both
require owner write permission and the record's `If-Match` ETag. Omitting that
property is invalid. A replacement deliberately replaces the entire envelope:
a connector must first preserve payload keys it does not understand and retry
from a fresh ETag on conflict. Ordinary list, sharing, and section updates
preserve the envelope. These endpoints store observations locally; they do not
write to a provider or imply provider capabilities.

Older stored records and exports may omit the field; domain/HTTP clients treat
that as no envelope. Account ZIPs and portable JSON/CSV transfers retain unknown
nested payload values while remapping Timekeeper list/section IDs. Provider
payload identifiers stay opaque and are not rewritten. The existing H2 and
PostgreSQL owner-scoped JSON resource storage needs no SQL layout change.

An external task reference can carry `taskListId` to point at an owned provider
list. The list's connection must use the same provider. The existing
`repositoryId` remains the provider identity namespace and must distinguish
accounts and lists when remote item IDs are only unique within a list. A legacy
link update that omits `taskListId` preserves the association. Portable import
remaps list IDs with the rest of the owned graph; deleting a referenced list is
rejected. The Timekeeper project remains independent of this association.
`sectionId` optionally identifies a section inside that list. Legacy link
updates preserve it when the list stays the same; moving a link to another list
clears the old section. `PUT /tasks/{id}/external-references/location` sets or
clears both IDs with `If-Match` and explicit nulls. Portable imports remap both
IDs, and deleting a referenced section is rejected.

An external reference may also carry `assignment` with an assignee, assigner,
and read-only provider source context. `sourceUrl` is separate from the task's
editable `url` and from linked resources. `writable=false` records that a
connector cannot edit the assignment even when the task itself is writable.
Legacy link updates preserve assignment data; `PUT
/tasks/{id}/external-references/assignment` conditionally replaces it or
clears it with explicit `null`. It survives account archives and portable
transfer without storing connector credentials.

`/tasks/{taskId}/attachments` stores up to 20 attachments per owned task.
Create and conditional replace verify canonical Base64 bytes, declared size,
and SHA-256 before persistence; each item is limited to 1 MiB. Optional
provider and remote IDs travel together. The paginated list exposes metadata
without bytes; item GET returns Base64 content, while `/content` downloads the
verified bytes with `no-store`, `nosniff`, and forced attachment headers. An idempotency key is
required for create. Deleting a task also deletes its attachments. Portable
JSON/CSV transfer and private archives include content and remap the parent
task ID; older snapshots without attachments remain accepted. Portable JSON
import retains its 20 MiB request limit, so larger backups use the private
chunked account archive.

An external reference can also hold an optional `providerData` envelope with
`namespace`, positive schema `version`, and an opaque JSON object `payload`.
The namespace is the provider ID or a dot-prefixed extension of it. The server
retains unknown payload fields through reads, unrelated and legacy writes,
portable transfers, and account archives. `PUT
/tasks/{id}/external-references/provider-data` conditionally replaces the
whole envelope for one linked identity; explicit `null` clears it. Connectors
must store only fields they can actually read, must keep their own OAuth or
Apple authorization material outside task data, and must not write an
approximation of an unsupported field to another provider.

Tasks have a nonnegative `siblingOrder` for local ordering among tasks with
the same parent. `PUT /tasks/{id}/order` changes only this value with `If-Match`;
legacy task and other section writes preserve it. Provider ordering tokens can
remain opaque in provider source state and are not inferred from this number.

Task `recurrence` separates an RFC 5545 rule from its `NEVER`, `UNTIL`, or
`COUNT` end condition. `UNTIL` uses the same date-only or zoned wall-time
representation as other task moments; connectors must convert it according to
their provider's rules. The `occurrences` array stores completed, skipped, or
moved exceptions keyed by each original generated slot. `PUT
/tasks/{id}/recurrence` replaces the entire series and its exceptions; `PUT
/tasks/{id}/occurrences` replaces exceptions without changing the series.
Both require `If-Match`. An empty series clears all exceptions, while older
task writes preserve them. The server stores these values but does not expand
rules or infer new due dates or alerts. A connector must report unsupported
recurrence before writing to a provider rather than approximate its rule.

Task `reminders` is a bounded list of individually identified triggers,
independent of scheduled, start, and due dates. `ABSOLUTE` requires a zoned
wall time; `RELATIVE` uses signed minutes before a `START` or `DUE` anchor
(negative means after). `LOCATION` stores a geofence and arrival/departure
transition; `CAR` stores connect/disconnect; `MESSAGE` stores an opaque contact
key. `PUT /tasks/{id}/reminders` conditionally replaces the whole list and
legacy task writes preserve it. Connectors must retain unsupported trigger
kinds locally and warn on attempted export; they must never convert them to a
timed alert or treat a due date as an alert. Apple companion authorization and
contact resolution remain outside task payloads.

Task sync accepts a partial reminder observation such as
`{"reminders":{"ABSOLUTE":[]}}`. Omitted kinds are unobserved and preserved;
empty groups clear only that kind. Capabilities and decisions use the exact
paths `reminders.ABSOLUTE`, `.RELATIVE`, `.LOCATION`, `.CAR`, and `.MESSAGE`.
Explicit kind declarations override the older aggregate `reminders` capability.
Full-array sync input and baselines remain readable as observations of all
kinds. Partial export returns only eligible changed groups; a complete legacy
aggregate declaration and baseline retain full-array export. The task read
model and ordinary reminder endpoint remain arrays. See the
[connector protocol](TASK-SYNC-PROTOCOL.md#partial-reminder-observations) for
baseline migration, conflict, collection limits, and provider restrictions.

Task sync recurrence observations use a partial `recurrence` object with
optional `series` and `occurrences`. Presence is the observation mask, with
independent capabilities and decisions at `recurrence.series` and
`recurrence.occurrences`. Missing history is preserved; `series:null` and
`occurrences:[]` are explicit clears. Preview/apply reject a rule clear that
would leave dependent unobserved history, and export blocks inconsistent or
unbased recurrence proposals with `INCOMPLETE_GROUP`. First import cannot infer
a rule from exceptions alone. Series-only imports retain sparse baselines, so
the local empty-list default is not mistaken for provider knowledge. Complete
legacy declarations and baselines remain readable; ordinary recurrence CRUD
retains its full object. See the [connector protocol](TASK-SYNC-PROTOCOL.md#partial-recurrence-observations)
for dependencies, compatibility export, normalization and legacy baseline policy.

Task `metadata` stores `tags`, `categories`, and `links` separately. Tags can
represent Apple Reminders tags; categories can represent Outlook categories.
Links have stable IDs and `LOCAL`, `PROVIDER_SOURCE`, or `PROVIDER_LINKED` kinds.
Provider source links, such as Google Tasks output-only links, remain separate
from the editable primary task `url`. Provider links carry a provider ID and
linked resources can carry a remote ID. `PUT /tasks/{id}/metadata` conditionally
replaces the full metadata value. Legacy task writes retain it, and connectors
must use their declared field capabilities before exporting any change.

Task sync observations can supply only the `metadata` components they actually
read, for example `{"metadata":{"categories":["Work"]}}`. Omitted `tags` or
`links` are unobserved and remain unchanged; an empty array clears only its own
component. Capabilities and field decisions use `metadata.tags`,
`metadata.categories`, and `metadata.links`. An explicit component declaration
overrides the older aggregate `metadata` capability; the aggregate remains a
fallback for connectors that can read the complete metadata value. Baselines
retain their nested JSON representation, including older complete values, and
set-valued tags/categories compare independently of array order. Export preview
returns only eligible changed components in its partial `metadata` object.
The ordinary `PUT /tasks/{id}/metadata` still requires all three components.

An interval end must be at or after its start. A manual interval may be open,
but each owner has at most one open interval across all tasks and clients.
Manual editing sets `manual=true` and cannot change activity task/owner. Creating,
editing or importing an interval whose start is after the backend's clock returns
422 `VALIDATION`, whether the interval is open or closed. A start exactly at the
current instant is allowed. Invalid writes leave records and revisions unchanged. Automatic
start/stop always uses the server clock. Clients do not submit their clocks for
live tracking.

Activities are stored as separate records for each local calendar day in the
owner's configured time zone (the machine's calendar zone for local Eclipse
storage). Ongoing tracking closes the previous day's record and continues at
midnight, retaining the active UUID on the newest record. Startup catches up
missed days. Both manual writes and imports use the same day boundaries.
Each part retains task, owner, summary, labels and the original manual flag;
manual edits still mark their resulting parts as manual. Exact instants and
nanoseconds are preserved, including 23/25-hour DST days. Splits occur only at
boundaries that have elapsed; a permitted future end is split further as those
days arrive. An end exactly at midnight creates no empty completed record.

Create/update responses and Location/ETag identify the last resulting day;
earlier parts appear as additional activities and change events. Each daily
record can be edited or deleted independently. A pre-midnight editor has a stale
version after rollover and must reload. Changing the reporting zone can split
existing records at additional boundaries; it never joins independently edited
records. Day maintenance and all parts of a write commit atomically under the
same per-owner lock, including across server replicas.

Portable interchange exports `timekeeper-domain-v3` JSON, including clients, mandatory
project/session client links, session summaries and optional task, direct-project
assignments. Import also accepts older `timekeeper-domain-v1` and
`timekeeper-domain-v2` snapshots, assigning their projects/sessions to General.
The formats contain no SQL/JPA table names. CSV v3 includes client/summary
columns and writes `taskConnections.csv` and `taskLists.csv` together when
provider collections are present. The descriptor marks these files as required,
so deleting both cannot silently discard them. Earlier v3 CSV exports without
either file remain readable; an export with only one provider file is invalid. v2 includes
`workSessions.csv`. Every declared file must be present. Older CSV clients
reject the new format instead of silently discarding independent sessions or
client metadata.
Portable task CSV adds a `taskExtras` JSON object column when tasks contain
planning, timing, importance, notes, or sibling order. This preserves optional
fields, including absent fields in mixed older and newer rows. Its descriptor
marks the column as required, so an incomplete export is rejected.
List and section CSV files add an optional `providerData` JSON column when any
row contains the field. A blank cell preserves absence, while JSON `null`
preserves an explicit empty envelope in a mixed export. Earlier headers remain
readable; envelope objects retain unknown nested keys.
Export reads a consistent owned snapshot. Import validates the entire graph,
then generates fresh UUIDs and rewrites references in one transaction; it never
updates existing records. Normalized baseline task/list/section IDs are remapped
after all imported tasks exist. If a historical ID is absent, its paired comparison group is omitted
from the baseline and requires reconciliation; other observations and their
capture time remain. Provider payload IDs and other opaque strings are retained.
Unassigned parent/child task trees are valid when both have no project; cycles
and mismatched project relationships remain invalid. Baseline finalization may
advance a newly imported task's version. Source IDs are correlation keys only.
A failure leaves no partial records, command receipt or events. External identity collisions are
409; invalid graphs are 422. Open imported intervals must respect the existing
owner's active interval. Import does not implicitly change the configured zone.
The result maps every source ID to its new ID. Transfer limits are 10,000 records
per type and 20 MiB; oversized import/export returns 413 without partial data.
Eclipse CSV and report-template adapters translate domain snapshots locally;
server API operations must not expose or write embedded persistence tables.
This is current-model interchange, not historical migration or database backup.


Task titles (`TaskSummary`) accept up to 1,024 characters, including the complete
Google Tasks v1 title limit. Task create/update, sync observation, response and
portable transfer use this same schema. Other resource names remain limited by
`Name`; this change does not widen client, project or label names. The web task
editor uses the same title limit and does not truncate imported titles.

## Versions and atomic tracking

GET and successful create/update/command responses include a strong opaque
ETag for the canonical snapshot representation, alongside its nonnegative JSON
version. Echo the received tag; do not construct it from the JSON version.
Serialize set-valued references/label IDs deterministically. A tag must change
when either stored state or its wire representation changes (including an API
representation revision). PUT, DELETE,
reference changes, profile updates and stop require exactly one strong If-Match.
A missing header returns 428 `PRECONDITION_REQUIRED`; weak, wildcard, list,
empty or malformed tags return 400. An owned stale version returns 412
`STALE_VERSION` without changes. Authorization precedes version checks so a
foreign stale write still returns 404. Versions are safe JSON integers, never
floating-point counters. Each successful change increments its resource version;
delete checks the current version too. A database compare-and-set is required;
a read/check followed by an unconditional write is not sufficient.

Start requires `expectedActiveId` and `expectedActiveVersion`: both null when
there was no open interval, otherwise the ID/version last observed by the client.
The server compares and changes active state under an owner-level lock within
one transaction, including the empty-state race. A mismatch returns 409
`ACTIVE_STATE_CHANGED` and changes nothing. When the current interval already
belongs to the requested task, return it unchanged with 200. Otherwise close the
old interval and create the new one with the same server-clock instant, returning
201. Relation validation, stop, creation, command receipt and notifications all
commit or roll back together. Different owners do not share an activation lock.
Stop uses the server clock and If-Match; stopping an already ended interval with
its current version returns it unchanged with 200.

Start, stop and import require an `Idempotency-Key` UUID. The namespace is per
owner across these operations. Persist the parsed request fingerprint (method,
canonical path, normalized JSON and original If-Match) and successful HTTP
status/body/ETag/Location with the changes in the same transaction. Authenticated
same-owner retries with the same fingerprint return **the original response**
without another change/event, including after restart and when the original
If-Match or observed active state has become stale. Reusing a key for different
input returns 409 `IDEMPOTENCY_KEY_REUSED` without changes. Normalize JSON object
key order and insignificant JSON whitespace; arrays retain order and scalar
values remain exact. A changed scalar or array is different input even if a
domain normalization would ultimately produce the same stored value. Validate the complete request before executing;
failed requests leave no receipt and can be retried after correction. Concurrent
identical requests must share one committed result; an in-memory cache alone is
insufficient. Authorization is rechecked on every retry, including permission
revocation. Receipts survive resource deletion and are retained at least seven
days from successful commit. Clients must not retry an uncertain operation after
that window without reconciling current server state. Canceling an HTTP request
does not prove rollback; retry with the same key after a timeout/503.

The replayed snapshot may be older than the current resource. Clients use a
fresh GET/change feed before further edits, and never replace unsaved fields
merely because a delayed command response arrives. Standard CRUD POSTs are not
implicitly replayable; reconcile ambiguous creates by reloading instead of
blindly creating another record. Import provides durable retries for bulk data.

## Work sessions

`/work-sessions` supports owned listing and manual creation; individual records
support read, versioned edit and deletion. `/work-sessions/active` returns the
running session or 204. `/work-sessions/start` and `/{id}/stop` use durable
idempotency keys, and stop also requires the original ETag. Sessions can span
midnight and never start or stop activity timers implicitly. The owner lock
allows only one running session per owner, including across replicas. Several
completed sessions may belong to the same day.

Activities may omit their task and optionally name a direct project. They are
independent of sessions. Moving, resizing, stopping or deleting a session never
changes activities or task timers; activities may exist outside every session.

`/work-sessions/{id}/report` derives context from that owner's overlapping
activities, including running timers, in one consistent snapshot. Tracked time
sums each interval clipped to the session; allocated time is the union of those
portions. Unallocated time subtracts that union from session duration, preserving
nanoseconds without counting overlaps twice. Boundary-crossing activities are
identified; activities merely touching an endpoint do not overlap.

Compatibility: optional activity `workSessionId` values in create/start and
v1/v2/v3 imports are accepted but ignored, even when that session is absent.
Exports and activity responses omit the retired field. The deprecated
`PUT /activities/{id}/work-session` rejects non-null attachment requests with 409;
`null` is an authorized, version-checked detach/no-op. It cannot create a link.
Server startup removes only legacy link metadata under each owner's database
lock, retaining resource IDs, versions, timestamps, task/project/label references
and active timers. The canonical SQL schema is unchanged. Reads ignore stale
link metadata and session deletion tolerates links written by older replicas;
upgrade all replicas together to obtain consistent temporal-report semantics.

## Queries, time zones and refresh

Collection pages use `limit` (default 100, maximum 500) and an opaque cursor.
Projects/tasks/labels sort by UUID; activities sort by start then UUID. A cursor
binds the authenticated owner, normalized filters, last key and owner revision.
Malformed, foreign or mismatched-filter cursors return 400. A committed owner
change during pagination returns 409 `CURSOR_EXPIRED`, requiring a new traversal;
there are no silent duplicate/omitted records across revisions. Each page returns
`items`, `nextCursor` (null when finished) and `revision`. A substring `q` filter
matches project/label name or task summary after trimming, case-insensitively.
Task `unassigned=true` cannot be combined with a project filter. Filters combine
with AND. Activity label filtering matches membership of that label.

Work session collections optionally accept both `from` and `to`, selecting
sessions overlapping that half-open UTC interval. An open session has no end
bound. `latestPerClient=true` returns the latest session by start instant per
client (ties by UUID), after the client, project and range filters. This
projection cannot be combined with a nonempty `q` or `labelId`. All work session
pages retain UUID ordering.

Task collections optionally accept `ids` (up to 50 comma-separated UUIDs) and
`plannedFrom` / `plannedTo` (a half-open stored civil-date range matching
`scheduledDate` or the date part of `due`). Both date bounds must be supplied.
With these bounds, `includeOverdue=true` also returns unfinished tasks whose
stored due date is earlier than `plannedFrom`. An earlier scheduled date alone
does not qualify.
A client converting deadline times across zones can request a wider civil-date
window and apply its exact account-zone date filter. Task ID selection omits
missing, deleted and foreign tasks. Task source metadata is resolved only for
items returned in the requested page.

All wire/persistence activity times are UTC RFC 3339 instants ending in `Z`,
with at most nine fractional digits. Local dates/times are never timestamps.
A profile stores an IANA zone ID (default UTC at provisioning); clients may
explicitly configure it. Remote Eclipse and web reporting use this profile,
rather than silently adopting different host zones. Report override `zoneId`
is explicit and does not change the profile. Unknown zones return 422.

Ranges are `[from,to)`, with to strictly after from. Queries include intervals
that overlap the range and keep original timestamps in returned snapshots.
Reports clip to the range and split durations by actual local midnight instants;
DST days may have 23 or 25 hours. A week starts Monday. Open intervals use one
returned `generatedAt` instant for the whole report. Totals sum recorded durations
(including manual overlaps) with nanosecond precision, serialized as ISO 8601
duration strings, not rounded decimal hours. Pagination never truncates totals.

Each committed change receives an increasing owner-local sequence, persisted
atomically with the data. Collection/report revision is the current sequence.
`GET /changes?after=<sequence>&waitSeconds=25` provides long polling; duplicate
notifications are harmless and sequence gaps are allowed. Events contain only
entity type, change type, owned ID, sequence and timestamp. PROFILE events may
also carry `workspaceImpact` (`NOTES` or `NOTE_SOURCES`) to identify changes
limited to Notes data or Notes and task-source metadata. Older clients can
continue treating these as PROFILE events; clients must account for every event
in a batch and fall back to a consistent reload for unknown scopes. At least seven days
are retained; an expired/ahead sequence returns 409 `RESYNC_REQUIRED`. Empty
responses keep `nextSequence=after`; process items before advancing the cursor.
A replay/no-op emits no event. Clients refresh affected resources after events,
preserve unsaved edits, and resolve a later stale save through If-Match. Reconnect
resumes from the last processed sequence. Full resynchronization starts at the
current revision, loads consistent pages (restarting on CURSOR_EXPIRED), then
catches up changes since that revision. The version check remains authoritative
when notifications race or a resource was deleted. Offline edits stay pending
and must not silently create an embedded fork or overwrite remote changes.

## Calendar subscriptions and event conversion

API contract 1.1.0 adds owned `/calendar-subscriptions` CRUD, a write-authorized
manual refresh, `/calendar-events?fromDate=…&toDate=…` and
`POST /calendar-subscriptions/{id}/events/{key}/activity`. Date windows are civil
account dates with an exclusive end and at most 31 days. Configuration changes
use ETags; creation and conversion require an `Idempotency-Key`. Subscription
representations include refresh outcomes and a safe origin hostname, never the
credential-bearing feed URL. Leave `url` blank/absent on an update to preserve it.

Events have stable UID/recurrence keys and an `eventVersion` fingerprint covering
the displayed source interval/details and client association. Conversion supplies
that version, the original view window and a reviewed `ActivityInput`. The server
resolves the current cached occurrence again. A changed/cancelled occurrence
returns `409 CALENDAR_EVENT_CHANGED`; a second conversion command returns
`409 CALENDAR_ALREADY_CONVERTED`. A future activity start returns
`422 CALENDAR_FUTURE_ACTIVITY`. All-day events require an explicitly reviewed,
completed interval; zero-duration timed events remain valid markers.

Each subscription independently selects calendar events (`includeEvents`) and/or
to-do items (`includeTodos`). At least one must be enabled. Existing subscriptions
and omitted creation options default to events enabled and to-dos disabled.
Omitting these optional fields on an update preserves the stored selection,
including when an older client changes visibility. Selection changes reuse the
cached feed and take effect without another provider download.

Subscribed feeds also expose `VTODO` items through `/calendar-events`, marked
with `componentType: "VTODO"`, `todoStatus` and `undated`. A dated to-do appears
on its `DUE` date/time, or its scheduled `DTSTART` when there is no due date;
`DTSTART` plus `DURATION` places its due marker at the calculated end. These are
calendar markers, not booked intervals. Date-only markers retain civil dates.
Recurrence, exclusions, moved occurrences, revisions and cancellations follow
the same bounded expansion as events, with distinct event/to-do identity keys.
Completed dated items retain their status. Open undated items appear across the
requested window with `undated: true`; their presentation bounds do not imply a
deadline and do not change their stable identity/version. Completed or cancelled
undated items are omitted. Both Today and Week show source details and permit
associated notes, while completion edits remain in the source calendar.
Attempting activity conversion of a subscribed to-do returns
`422 CALENDAR_TODO_READ_ONLY`. This does not create a native Timekeeper task or
provide provider write-back; only items actually published in the subscribed
ICS feed can be displayed. In particular, the separate task-provider APIs and
connectors described in [the task protocol](TASK-SYNC-PROTOCOL.md) remain separate.

Today, like Week, reloads subscription results every 30 seconds while visible.
The Tasks page reads `/calendar-tasks?limit=…&cursor=…` to browse every current
published to-do definition and detached recurrence instance, independently of
the calendar window. This includes undated, completed, cancelled and distant
dates. It does not generate an infinite occurrence list or create native tasks.
Native and Eclipse/Mylyn tasks retain their existing `/tasks` records.
Absolute calendar times retain UTC precision, including repeated local hours;
floating times retain their account-zone wall value without an invented instant.
The new catalog requires read permission, binds rows/cursors to the owner, and
never returns the subscription feed URL or fetches an upstream feed during a
read. Subsequent pages require `If-Match` with the response snapshot/ETag;
changed source/configuration/zone snapshots return 412 and require a restart.
Native account revision changes retain the normal `409 CURSOR_EXPIRED` behavior.
Per-subscription errors preserve unrelated results. Calendar completion remains
read-only; change it in the source provider.

The server refreshes upstream feeds at its existing 15-minute interval. Today
shows visible-subscription download/parse failures rather than silently treating
a partial result as an empty calendar. Source providers can cache published ICS
feeds independently of Timekeeper.

Private `CAL_SUB`, `CAL_FEED` and `CAL_LINK` records use existing owner-scoped
storage. Network I/O runs outside owner transactions; refresh claims and final
publication are fenced by expiring database leases and source configuration.
Activity creation, daily fragments, permanent occurrence identity and command
receipt commit under the same owner lock. Conversion authority outlives deleted
subscriptions/activities; source changes do not mutate recorded work. Activity
fragments inherit their source history. Account export wraps this history in the
existing opaque `ARCHIVE_AUDIT` category; imports retain only inert audit copies,
without subscription credentials, cached feeds or conversion authority. The
account archive and domain transfer formats remain unchanged.

Subscription/cache changes use a separate read-only refresh in the Calendar view,
including periodic reads while visible; they do not emit invented client changes
or unknown domain change types. Creating an activity emits normal ACTIVITY changes.

## Compatibility and verification

Within `/api/v1`, preserve paths, methods, required inputs, existing fields,
meanings, status/code behavior, time precision and ownership rules. Additive
optional response properties and endpoints are allowed; clients ignore unknown
response properties and handle unknown problem codes via HTTP status. Inputs
remain strict; new optional input fields require clients to check server support
before sending them to an older server. New required fields, removals, type or
semantic changes require `/api/v2`, with a documented deprecation period. The
OpenAPI document's minor/patch version tracks compatible edits. Domain transfer
format versioning is separate; changing its closed schema requires a new format.

Run static specification/schema tests:

```sh
python3 -m venv /tmp/timekeeper-contract-venv
/tmp/timekeeper-contract-venv/bin/pip install -r common/api/tests/requirements.txt
/tmp/timekeeper-contract-venv/bin/python -m unittest discover -s common/api/tests -v
```

[http_acceptance.py](../../common/api/tests/http_acceptance.py) is the reusable black-box server
suite. It performs writes and requires an **isolated test server/database** with
two owners and a read-only token for the first owner. Supply fixture tokens via
`TIMEKEEPER_TEST_TOKEN_A`, `TIMEKEEPER_TEST_TOKEN_B` and
`TIMEKEEPER_TEST_TOKEN_READ_ONLY`; never use real accounts/data. Run:

```sh
python common/api/tests/http_acceptance.py --base-url http://127.0.0.1:8080/api/v1
```

The suite checks actual HTTP authentication/authorization, cross-owner relations,
stale writes, atomic switching, duplicate commands, provider identities, DST
reports, pagination, imports and owner-scoped notifications. Static schema tests
do not prove server enforcement. The [packaged server suite](../operations/SERVER.md#build-and-automatic-acceptance)
also checks restart, durable receipts, concurrency and schema guards.
[Browser acceptance](../development/WEB-ACCEPTANCE.md) and
[installed Eclipse acceptance](../development/REMOTE-ECLIPSE.md) exercise client
behavior, unsaved edits and reconnect. Dated results are kept in verification.

## Clients in the server and web client

`/clients` provides owned, paginated CRUD for a name and required `#RRGGBB` color,
using the same authorization, opaque ETags and change feed as projects. A project
has exactly one `clientId`, and a client can own many projects. An optional
`icon` selects a bundled project symbol; omitted icon fields preserve the current
value on edits and explicit null clears it. The published `ProjectIcon` enum
limits values to known identifiers. Icons remain server metadata, survive legacy
Eclipse writes, and round-trip through account archives and domain JSON/CSV
transfers. Work sessions have exactly one `clientId` and an optional `summary`.
An optional, owned `projectId` derives the session client from the project.
A conflicting explicit client is rejected. Omitted projects are preserved on
edits; explicit null removes the project. Project filters are available on
`/work-sessions`. A referenced project cannot be deleted or moved to another
client until its sessions have been reassigned, preserving historical totals.
`/projects` and `/work-sessions` accept a `clientId` list filter. A referenced
client must belong to the authenticated owner. Deleting a referenced client is
409, with the whole transaction rolled back.

Client associations are server metadata stored in the canonical resource payload
and owned foreign-key relations. The common interval/project models and Eclipse
persistence/UI do not need client fields. Web writes supply clientId and an
optional summary (up to 4,000 characters). Omitted clients use General on creation
and preserve the existing client on edits; explicit null clients are rejected.
The separate title field is retired. Startup moves existing titles into summary,
preserving distinct notes and avoiding duplicate prefixes. Legacy title inputs
and archives remain accepted and are folded into summary; new responses omit title.
A server stop preserves the summary and client. Each mutation commits metadata
and its domain changes under one
owner lock, version and change event, and responses/ETags cover the complete
stored representation.

Startup backfills existing records for all stored owners, including owners no
longer in the token file. The backfill creates one owned General client, preserves
record IDs and exact intervals, increments changed resource versions and emits
change events. Repeated startup is idempotent. The generic SQL table schema is
unchanged. Back up the server data before upgrading, and upgrade all replicas
together to avoid older binaries dropping the new metadata.

## Toggl Track imports and Undo

The `/imports` endpoints accept normalized completed Detailed Report entries,
with explicit source-zone conversion and reviewed catalog mappings. CSV parsing
is separate from server authority. Preview writes no import or business records;
creating a job stores its immutable mappings, file/source fingerprints, account
report zone and selected count/time. Only authenticated ownership determines the
destination account. Source member/workspace identity never creates accounts or
shared workspaces. Work sessions are not inferred.

Commit sequential batches of at most 100 entries and 1,000 resulting local-day
activities. Each batch atomically commits domain changes, all daily IDs,
provenance, catalog decisions and its durable outcome. Repeating the same job,
index and input returns the original outcome; conflicting input is 409. After
an uncertain reply, GET the job before continuing: a cached historical outcome
can predate Undo. Completed jobs reconcile exact imported plus skipped source
nanoseconds and selected entry counts. Changing the account reporting zone
requires a new review/job; the importer does not change that preference.

Source IDs take priority over fingerprints of exact UTC instants, original
client/project/task names, descriptions and sorted tags. Filename, header variant
and chosen destination IDs are excluded. Later exports reuse the original active
claim, report edits without overwriting them, and retain the original creator.
Unclaimed exact matches require explicit distinct-create or version-checked
reuse. Indistinguishable source rows use reviewed occurrence numbers.

Whole-job Undo first fences new import batches, including a partially completed
job. Subsequent previews and commits each handle at most 100 records. Unchanged
created activities can be removed; edited records require explicit KEEP or
DELETE. Running timers, references from another active import and catalog
dependencies require keeping the record or resolving the blocker first. Reused
records are preserved. Children commit before their catalog parents are assessed.
Every commit rechecks its preview token under the owner lock, with durable
receipts and cursors for restart or lost replies. Automatic daily repartitioning
tracks all derived IDs; manual edits stay visible for review. Missing records are
reconciled without deleting anything else, and removing all original parts
releases only that original source claim, allowing deliberate re-import.

Private jobs, receipts, audit items, mapping plans and lineage use internal owned
resource types; public domain collections and portable exports omit them.
Protected database backups retain this authority. No database schema change is
required. Domain writes and deletions emit the normal owner-scoped change feed.

## Central service configuration

`/api/v1/admin/settings` returns redacted saved/effective configuration and an
ETag. PUT requires an actual administrator account session, CSRF and current
password proof; token-derived sessions cannot save. Shared desired settings take
effect at coordinated startup, with a monotonically newer origin epoch and a
local-version fence for running replicas. Schema 5 stores the global singleton
separately from owned work data; SMTP secrets are never part of API reads or
personal portability archives. HostPolicy applies the exact effective hostname
and loopback to every HTTP route, including static resources and health checks,
without forwarded-host trust. The framework localhost default is replaced by
this dynamic allowlist, rather than pinning the hostname in generated files.


### Work-session Undo

Clients may opt into Undo on conditional work-session PUT/DELETE requests with
`X-Timekeeper-Undo: true`. Successful responses include `X-Timekeeper-Undo-Id`
and `X-Timekeeper-Undo-Seconds` (600). Existing clients remain unchanged.
`POST /undo/{id}` accepts `{}` and requires an `Idempotency-Key` and write access.
Snapshots and command receipts are private to the authenticated owner.

Undo restores the original UUID, timestamps and metadata at a newer version,
rebuilding validated client/project/label references. It leaves activities
unchanged. It refuses a changed destination/session or a conflicting running
session with `UNDO_CONFLICT` (409); expired offers return `UNDO_EXPIRED` (410),
and missing offers return 404. No partial restore is committed. Repeating a
successful Undo returns its recorded result without writing again. At most 50
recent offers are retained per account; expired offers are pruned on subsequent
opt-in mutations. Undo snapshots are omitted from portable account exports.

## Private day labels and Markdown bodies

A day label and a Markdown note are separate account-private resources keyed by
civil `YYYY-MM-DD` date (years 0001–9999). They have separate versions, ETags,
existence and deletion lifecycles. Neither depends on timed work or the account
zone. The existing authentication, read/write permissions, CSRF, disabled-account
checks, revocation and optional `X-Timekeeper-Owner` binding apply to every route.

- `GET /day-labels?fromDate=...&toDate=...` lists nonempty labels for at most
  62 inclusive dates. `GET /day-labels/{date}` returns `DayLabel` and its ETag;
  a never-edited label reads as empty with version zero. `PUT` with `{text}` and
  `If-Match` saves the trimmed, single-line label (up to 80 Unicode characters).
  Empty text or conditional `DELETE` clears only the label and retains its
  independent version. A cleared label cannot regain an old valid ETag.
- `GET /day-notes/{date}/content` returns `DayNoteContent` without a label.
  Conditional `PUT` accepts only `{body}`. The body is exact valid UTF-8 Markdown,
  limited to **200,000 encoded bytes**; CRLF/LF, tabs and whitespace-only bodies
  are preserved. An empty body leaves the label intact. Conditional `DELETE`
  removes the Markdown document from WebDAV, retains its deletion version, and
  leaves the day label intact. Label changes never invalidate this note ETag.
- `GET /day-entries/{date}` is the editor read model: it includes the current
  label, body, independent `labelVersion` and note `version`, plus `labelEtag`
  and `noteEtag`. Its optional read-only `frontmatter` field provides the exact
  outer header from the same note version for banner presentation, separately
  from the editable body. `POST /day-entries/{date}` is an atomic form command, containing
  only the independently changed resources: `{text,labelVersion}`,
  `{body,noteVersion}`, or both pairs. It checks only supplied versions. A peer
  label edit does not block a note-only save, and a peer note edit does not block
  a label-only save. If either supplied version is stale, the whole command
  returns 412 with neither change committed. Missing versions and unrelated
  fields are rejected. This command does not accept a shared `If-Match` guard.

The existing `/day-notes` range reads and `/day-notes/{date}` routes remain as
compatibility projections. Their `text` field is deprecated and reads the
independent label. Their combined ETag includes `labelVersion`, so it protects
legacy writers against changes and clear/recreate cycles in either resource.
Legacy `PUT` updates only supplied fields. A label-only write increments the
label version, while the response `version` still describes the note. Legacy
`DELETE` deletes only the note and preserves the label. New clients should use
the independent routes. Range summaries contain labels and `hasBody`, never
body content; label-only days remain visible after a note is deleted.

Schema 10 is the current compatibility fence. It retains the schema-7 label separation, schema-8 prospective diagnostics and schema-9 installation-wide operation/audit table described in [instance backup architecture](INSTANCE-BACKUP.md), and fences canonical Notes hooks.
After an authorized offline upgrade, the server copies old label projections
into `DAY_LABEL` records in owner-scoped transactions before serving requests.
Old note versions, deletion markers and existing Markdown bytes are preserved;
virtual legacy documents are materialized without changing their note version.
Older server binaries must remain stopped and cannot reopen schema 10.

New Markdown documents contain no managed day label. An existing
`timekeeper-label` property is now inert legacy metadata: byte-exact reads and
body edits preserve it, but changing/removing it through WebDAV cannot change
the independent day label. Version 3 account ZIP snapshots carry a separate `dayLabels`
array in `archive.json`, including explicitly cleared labels, and separate
checksummed Markdown files. The v3 format selects independent label
restore semantics. Older v2 file archives and v1 inline archives still
use the documented legacy label import adapter. A differing current label or
active note causes a review conflict rather than an overwrite. Deleted notes
are not portable deletion commands; their surviving labels are portable.

All responses are private/no-store. Change notifications remain content-free
profile invalidations. For a read-only investigation, use the
[API diagnostics workflow](../operations/API-DIAGNOSTICS.md).

`GET /week-notes?fromWeek=YYYY-Www&toWeek=YYYY-Www` lists private weekly
note summaries for up to nine ISO weeks. `GET /week-notes/{week}` returns the
exact Markdown body and ETag. `PUT` with `{ "body": "..." }` and the current
`If-Match` saves it; `DELETE` with `If-Match` leaves a versioned tombstone.
`GET /week-notes/{week}/markdown` downloads `YYYY-Www.md`. ISO week-based
years are used at New Year. Account archives include these notes as separate
`YYYY-Www.md` files, and WebDAV exposes them at `/dav/notes/journal/`.

`GET /event-notes` lists private note summaries (without bodies), including notes
whose calendar subscription was removed. `GET /event-notes/{subscriptionId}/{key}`
returns the exact body, bounded original event snapshot and ETag; an untouched
identity reads as version zero. `PUT` requires `If-Match` and `{ "body": "..." }`.
For a first write, include `fromDate` and exclusive `toDate` (at most 31 days)
to resolve an occurrence from the signed-in account's cached feed. Unknown or
foreign subscriptions cannot be used to create a note. The first write inherits
the calendar client and, for a converted occurrence, the project if its linked
activities identify one project for that client. Subsequent writes need only
the body, including after subscription removal. `DELETE` requires the
current ETag and keeps a versioned tombstone. Read-only tokens cannot write.
Bodies have the same 200,000 UTF-8-byte limit as weekly notes. Responses are
private/no-store; change notifications contain no note content.

`GET /event-notes/{subscriptionId}/{key}/markdown` downloads
`event-<subscription UUID>-<64-character occurrence key>.md`. That stable ASCII
filename does not include a mutable title, slash, reserved device name or feed
credential. The document starts with a bounded `timekeeper-event` JSON
frontmatter line identifying the subscription, occurrence and original
UID/recurrence/title snapshot. The exact Markdown body follows. WebDAV exposes
the same file, with its existing guarded create/update/delete rules. Removing
or changing the identity header is rejected. Account ZIP export/import includes
these files and refuses to overwrite a differing active note. Imported notes
retain their identity; absent subscriptions are not recreated or reassigned.
Today and Week event details share the note icon and guarded Markdown dialog.
A journal-text icon on an event indicates a nonempty note; journal-plus in its
details starts a note. Editing notes does not convert events to activities or
change work totals.

`GET /journal-assets/{filename}` returns private attachment bytes with a strong
ETag and safe media type. `PUT` accepts JSON `{data}` with base64 bytes, using
`If-None-Match: *` for a new filename or `If-Match` for an existing one.
`DELETE` requires the current `If-Match` and retains a versioned deletion marker.
Attachment names are one safe ASCII path segment. PNG, JPEG, GIF and WebP files
with matching signatures can display inline; every other format downloads as an
octet-stream attachment. The browser route applies session, CSRF and owner
binding; WebDAV provides the same files under `/dav/notes/journal/assets/` for clients.
The account archive includes active attachments as binary files under `assets/`
and rejects conflicting filenames during review. Task attachment binary files
use `assets/task attachments/<id>.bin`, referenced by `archiveFile` in version 2/3 work metadata.
The complete ZIP is required when its `journalFiles` index is nonempty; older
version 1 ZIP and standalone JSON imports retain their inline content support.

See [journal storage protection](../operations/JOURNAL-STORAGE.md) for the
required deployment encryption, temporary/backup storage, key management and
readable-server trust boundary. The database and private account archive remain
authoritative. The [WebDAV collection](../operations/NOTES-WEBDAV.md) at
`/dav/notes/` uses the same owner, authorization and conditional-write rules.
Journal and event files live in their configured folders; attachments share the
same namespace. HTTP Basic uses the existing API token as password and requires
HTTPS outside loopback development.

### Private day-label and note diagnostics

`GET /day-notes/{date}/history?limit=50&cursor=...` returns current-state metadata
and prospective change history for the independent label and note. The route
requires only the owner's read permission. It excludes Markdown bodies,
attachments and authentication secrets; all responses are private and noncached.
See `DayNoteHistoryPage` and its client/build/event schemas in OpenAPI.

Events identify their independent resource and versions, operation/source,
changed-field names, previous/new label, available previous modification time,
authenticated client kind/public token ID, and the writing build. No-op and
failed/stale writes create no history. Archive preview and failed combined saves
roll back all evidence with their data. Note deletion preserves both its label
and retained diagnostics; recreation continues the event sequence.

Pages contain at most 100 events, default 50, from the latest 1,000 per date.
Signed cursors bind owner/date/account revision; any account change requires
restarting pagination after `409 CURSOR_EXPIRED`. History sequence numbers are
not write guards for either independent resource. Gap/retention flags and an
available current modification time distinguish missing legacy evidence from
recorded mutations. Source diagnostics in account archives remain inert audit
copies on import; actual local restoration emits new `ARCHIVE_RESTORE` events.
See [API diagnostics](../operations/API-DIAGNOSTICS.md) for a read-only workflow,
privacy boundaries, portability and the coordinated schema-8 upgrade.

### Administrator instance backup operations

An instance operation can report terminal `RESTORED` after the offline coordinator
has committed its database and material phases. It retains its audit receipt and
is not an upload that can be resumed or downloaded. Public confirmation commits
maintenance consent; it does not restart a host service. Stop every destination
process, then start one to run exclusive preboot recovery. Archive/target review
alone is advisory and keeps `restoreReady: false`. Completed-generation startup requires
the verified recovered material, or fails with `INSTANCE_RESTORE_MATERIAL_REQUIRED`.

The implemented routes use the separate `/api/v1/admin/instance` namespace.
The [operator guide](../operations/INSTANCE-BACKUP.md) describes preparation,
confirmation, restart and interrupted-operation recovery:

| Method | Path | Behavior |
| --- | --- | --- |
| GET | `/` | Read configured archive limits and up to 50 recent operation receipts for page-reload recovery; `canAccessUpload` is true only in the initiating session. No archive storage is opened. |
| POST | `/backups` | Verify `currentPassword`, consume an encryption `passphrase`, and return `202` with a durable operation receipt and its `Location`. |
| GET | `/operations/{id}` | Return the operation's ID, type, state, version and UTC update time. |
| POST | `/operations/{id}/download-grant` | Verify `currentPassword` and issue one private, session-bound download cookie lasting two minutes. |
| GET | `/operations/{id}/content` | Consume that cookie and stream the encrypted archive as a native attachment. |
| POST | `/operations/{id}/discard` | Verify `currentPassword`, expire a completed artifact, pending upload, failed job or review, and remove its private files. |
| POST | `/uploads` | Verify `currentPassword`, declare ciphertext `bytes` and `sha256`, and reserve a session-bound upload. |
| GET | `/uploads/{id}` | Read transfer progress, validation result and a safe archive review. |
| PUT | `/uploads/{id}/content?offset=…` | Append at most 1 MiB of binary ciphertext, or retry an acknowledged range with identical bytes. |
| POST | `/uploads/{id}/target` | Re-verify `currentPassword` and inspect the target database for existing accounts, business data, tokens and history. Requires archive REVIEW and the initiating session; returns advisory `databaseEligible`, blockers and `restoreReady: false`. Activation must recheck under an exclusive fence. |
| POST | `/uploads/{id}/validate` | Re-verify `currentPassword`, consume `passphrase`, and return `202` before full-file verification. |
| GET | `/uploads/{id}/staging` | Read the private preparation state and destination mapping. |
| POST | `/uploads/{id}/staging` | Verify current password/passphrase and reviewed operation version; prepare an immutable generation with destination origin/RP mapping. |
| POST | `/uploads/{id}/confirm` | Verify current password, reviewed version, generation and explicit confirmation; commit maintenance consent and return `202` requiring coordinated restart. |

The Administration **Backup & Restore** page uses these routes. It polls recent
operation metadata so a reload or lost start response does not require replaying
a creation request. Upload files are hashed in a worker with locally bundled
SHA-256, reading at most 1 MiB at a time. The encryption passphrase is requested
separately for archive verification; it is never sent to the hashing worker.
Resuming requires selecting the original file again. Its size and checksum must
match the server receipt before another chunk is sent. A lost acknowledgement
stops the transfer; a new resume reads the durable offset before continuing.
Downloads use a native attachment navigation after a password-authorized cookie
grant, without retaining a complete archive Blob in browser memory. The browser's
download manager is the authority for transfer completion. Archive review is not
a restore activation; the page lists the remaining target and offline checks.

Only current administrator browser-account sessions with write permission are
authorized. Managed or legacy API tokens, token-exchanged browser sessions,
regular users and read-only sessions cannot use these routes. Browser mutations
require the normal same-origin and CSRF checks. Credential input schemas reject
unknown fields; operation replies contain no contents, credentials, worker
capabilities or filesystem paths. Replies use `Cache-Control: no-store`.

Uploaded-archive validation also checks source authentication in a disposable
database. Unsupported password hashes, malformed passkey public keys or credential
indexes, invalid token records, invalid saved/effective service settings and an
inconsistent effective recovery origin/epoch cannot reach `REVIEW`, even when
archive encryption and file checksums are correct. Older-hostname passkeys remain
preserved for explicit deployment review. These source checks do not complete the
destination authentication, mapping or offline activation steps.
`INVALID_INSTANCE_AUTHENTICATION` distinguishes unsupported stored credentials or
service settings from a wrong passphrase or damaged archive
(`INVALID_INSTANCE_BACKUP`). Both retain encrypted upload bytes and remove private
plaintext working files; neither publishes a review.

The start call returns before snapshot completion. Its bounded background
worker renews a ten-minute lease; concurrent starts are rejected. `READY` means
the complete encrypted file is durably staged and the original administrator
session has been checked again. Wrong or missing current credentials cannot
create files. Revocation prevents publication. Failures retain a safe operation
receipt and audit; a later authorized start removes abandoned working files.

Encryption passphrases are not stored in operation or command receipts. These
POST actions do not support automatic replay using `Idempotency-Key`; use the
returned status URL instead of automatically resubmitting creation. A repeated
discard can finish filesystem cleanup after its database receipt was committed.
Native downloads require both the account session and the separate
`__Host-timekeeper-instance-download` cookie. The grant is bound to the exact
operation and session, stored only as a digest, expires after two minutes and is
consumed atomically before streaming. It is sent with `Secure`, `HttpOnly`,
`SameSite=Strict` and `Path=/`. The grant POST returns only `id`, `downloadUrl` and
`expiresAt`; its secret never appears in JSON, a query or a URL. Navigate the
browser to that returned URL to download the attachment without buffering the
archive in a JavaScript Blob. A replay, wrong job/session, expired grant or logged
out session is rejected. A replacement grant invalidates the earlier one.
Interrupted transfers require a new password-verified grant.

The audit records `DOWNLOAD_AUTHORIZED` and `DOWNLOAD_STARTED` without cookies,
digests, passwords or paths. The started event records consumption of authority,
not a claim that a browser saved the file. Preparation and confirmation bind the
reviewed operation version and generation; replacement happens only under the
exclusive startup coordinator, not inside the running web process.

Uploads are bound to their initiating administrator account session. The status
reply includes the original ciphertext checksum for safe resume. Chunk writes use
an explicit offset and immutable byte comparison rather than a resource ETag;
a changed retry returns `409 INSTANCE_UPLOAD_CONFLICT`. Gaps and malformed ranges
are rejected. Accepted chunks renew the ten-minute inactivity lease. Reloading
the page can resume through the status URL while that session and lease remain
valid. A new sign-in cannot take over the old upload. A freshly verified
administrator can discard a pending upload; the audit records the actual actor.

`complete` means all declared ciphertext bytes have arrived. It does not claim
checksum verification, decryption, or restore readiness. Once all bytes arrive,
validation accepts fresh password proof and the backup passphrase. The background
worker verifies the full ciphertext checksum, authenticated encryption, manifest,
format and relational image before publishing a review. Plaintext stays in the
private job working area and is removed before `REVIEW`. Wrong passphrases,
invalid archives and expansion-budget rejection return to `UPLOADING` with
`validationCode: INVALID_INSTANCE_BACKUP`; the same encrypted upload can be
validated again without retransmission. The passphrase is never retained.

Reviews expose only source deployment/build metadata, archive identity, time,
schema and per-table counts. `archiveVerified: true` describes those archive
checks. `restoreReady: false` remains explicit until target readiness,
authentication/configuration semantics, deployment mapping and offline activation
are implemented and checked. No restore endpoint currently applies this image to
the active database. The expanded-data budget defaults to 16 GiB and can be set
with `timekeeper.instance-backup.maximum-expanded-bytes`; raising it requires
corresponding private staging capacity.

## reMarkable connection

`GET /remarkable` returns the authenticated owner's private connection status
and a strong ETag without calling the provider. All responses use no-store.
The following changes require write permission, owner binding under the usual
session rules and the current `If-Match`. A missing validator returns 428 and a
stale validator returns 412. No route accepts an owner or a remote endpoint.

- `POST /remarkable/pair` accepts only an eight-character one-time code.
  It exchanges the code once, verifies a session and replaces the private
  credential on success. It never starts a document transfer.
- `POST /remarkable/check` reuses the credential to check the complete account
  index. A successful response records the time, item count and schema version.
  It reads no notebook bodies and establishes no tablet delivery.
- `DELETE /remarkable` fences pending results and removes the local credential.
  It leaves both document collections alone. Remote revocation is separate.

An attempt reserves an owner-scoped operation before the network call. The
result is accepted only for that operation and restore generation. Reload the
status after failures to obtain the current ETag. Never retry a pairing code
automatically, including after a timeout. The client can distinguish rejection,
reconnection, stale or incomplete observations, unsupported schema, backoff
and uncertain outcomes. Responses never include codes, tokens or notebook names.
See [compatibility](REMARKABLE.md) for the current publication gate.

### Choose Notes for reMarkable

`GET /remarkable/selection` lists the paired owner's eligible root entries.
Pass `parentId` for one directory or `entryId` alone to inspect one item and
its ancestry. Directories include ancestors in root-to-leaf order. Use
`nextOffset` with the same directory, page size and `If-Match` to continue.
Use the server's default page size or request a smaller limit. A 412 means
the client needs a fresh snapshot. No call reads note bodies or the cloud.

`PUT /remarkable/selection` requires write access and the selection ETag.
Replace the complete disjoint `included` and `excluded` arrays of stable IDs
(up to 2,048 each) and the `paused` flag together. A no-op keeps the ETag.
Only ordinary Markdown, day, week and event notes and folders are selectable.
The assets subtree, binaries, configuration paths, deleted and foreign entries
cannot receive new rules. No matching by name or raw path is supported.

The closest explicit rule on the entry or an ancestor wins. A folder rule
also covers future children. `inherited` describes the parent's effective
selection and `selected` includes the entry's own rule. These values stay
visible while paused. An explicit opt-in follows a valid move, while an
inherited selection changes with the parent. Pausing and removing rules leave
both copies intact.

The connection's `automaticWrites` reports paired server capability.
The selection's `automaticAvailable` controls whether to offer automatic
sync. The selection and progress responses use `automaticWrites` for
the current choice with that capability. Pause takes precedence.
Send the optional boolean `automatic` with the rules to enable or
disable periodic transfers. Omitting it preserves an existing setting
and never grants recurring access to a legacy selection. A first PUT
without this field saves manual rules. Unsupported servers reject
`automatic: true` with 409.

`POST /remarkable/selection/{entryId}` adds an unselected note and
requests one two-way pass for that note in the same owner transaction.
Send the selection ETag in `If-Match`, with no body. The response is the
selection page for the note. An inherited exclusion is cleared when its
parent already selects the note. Otherwise the note gets its own rule.
On first use with a capable server this action also enables automatic
sync. Existing selections retain their setting. The first pass can
create the selected parent folders and transfer linked images.
It skips siblings and discovery of new remote notebooks. Only a complete
pass can report success for the entire selection.

Folders and already included notes are ineligible. A pause, a pending or
running pass, provider backoff or a missing publisher prevents the change.
Read the selection again after a lost response. Never replay the request
automatically. Removing a note through the ordinary selection update keeps
both copies.

### Request a manual sync

Read `GET /remarkable/sync` and present the current selection to the
owner. The selection and progress responses share an opaque
`selectionRevision` for the saved rules and paired account. If the two
revisions differ, reload the selection before requesting a pass. This
value stays stable across content edits. Use the respective ETags for
conditional requests.

When `canRequest` is true, a user with write access can authorize
one bounded two-way pass by sending `POST /remarkable/sync` with the
progress ETag in `If-Match`. The request has no body. By default the
worker uses the entire saved scope, including linked images. Supply
`?entryId={id}` to request only an already selected note, its required
ancestor folders and linked images. This leaves the saved rules and
automatic setting unchanged. A folder, missing entry or unselected note
returns 409. A malformed or repeated ID returns 400. A pending request
expires after five minutes and cannot follow a different connection,
selection, restore generation or vault snapshot.

Read progress again after a lost response. Never retry the POST
automatically. `QUEUED` with `canRequest` true means the selection
can accept an immediate pass. Automatic selections continue in the background. `UP_TO_DATE` refers to the last
verified cloud observation. It cannot establish delivery to a tablet.

After an update to the reMarkable formatting rules, `queued` also counts
selected Dagsverk notes awaiting a formatting check. The worker can update
the existing notebook even when the note ETag is unchanged. This uses the
owner's usual automatic or manual sync setting and leaves the selection
revision unchanged.

In `GET /remarkable/sync`, an issue with reason `ATTACHMENT` and
`comparison: false` means that a linked local PNG could not be included
in the first publication. Show the note and a link to review its selection.
The response omits the asset path. The next worker pass checks the link
again, even when the note itself has not changed. `INCOMPLETE` still
describes an incomplete cloud copy.

For a folder, `EXCLUDED_CHILD` with `comparison: false` means a move
or rename could carry items outside the selection. Show the selected
folder and link to its selection. The response omits the names, IDs
and locations of the excluded items. The next pass rechecks the folder
even if its own revision has stayed the same. `MOVED` still covers
competing renames and destinations outside the selected tree.

### View diagram annotations

`GET /remarkable/diagrams/{entryId}` requires read access and the saved
note's content ETag in `If-Match`. A missing validator returns 428. A
changed note or mapping during rendering returns 412. Fetch the note
again before retrying. This endpoint uses the owner's local copies.
It never contacts a cloud provider or changes synchronization.

Each figure contains a visible Markdown fence and its one-based body
line, or the source and one-based notebook page of an unmatched earlier
figure. Source text uses LF and omits the private header. Display it as
literal text. PNGs are base64 encoded. Use `diagram` for the saved note.
Overlay `ink` on `previous` whenever present, otherwise on `diagram`.
Both layers share the same pixel bounds. Show `previousSource` with
its original preview. A `retained` flag means that a newer tablet layout
could not be verified. Keep the earlier image and ink together.

`review` indicates that the owner can open the existing notebook comparison.
`restored` identifies a portable copy without live cloud authority.
`unavailable` indicates a missing preview on a figure. `limited` indicates
that some content exceeded a limit or could not be matched safely. Responses
contain at most eight current and eight earlier entries, each PNG at most
1 MiB, and at most 8 MiB of PNG data before encoding.

### Notebook comparison

`GET /remarkable/reviews/{entryId}` returns the authenticated owner's
held comparison. Page numbers start at zero. Use the first response's
ETag in `If-Match` for later pages, native downloads and resolution.
If a request returns 412, retain any draft, read the first page again
and use the fresh validator to reopen the previous page if it still exists.

`originalLayout` and `cloudLayout` contain bounded PNG previews.
The optional `localLayout` appears on pages mapped to a Dagsverk graphic.
Its single preview shows the current linked image, table or diagram
without applying notebook annotations. An unverified source returns
`unavailable: true` and an empty panel list. The original and cloud
previews remain independent. Clients can omit the local column when
the field is absent.

The optional `detachedPage` gives the first zero-based page where visible
handwriting or a picture still points to a paragraph removed from the
common copy. The same index appears on each page of the comparison.
Two identical preview images can hide this change. Check `canUseCloud`
and `canUseLocal` separately before offering a decision that keeps sync on.

The optional `graphicChanges` list identifies up to eight mapped graphics
that differ between the common copy and the observed notebook. The list
is the same on every page of a comparison. Use the zero-based `page` to
open the affected page with the current validator.

| `kind` | What changed |
| --- | --- |
| `PAGE` | The original page is absent or at a different position. |
| `MISSING` | The same page has no live image placement, even if its PNG is still stored. |
| `IMAGE` | The image, its data or the set of placements differs. |
| `PLACEMENT` | The same image has different coordinates, size or cropping. |

These observations concern the original mapped image. They never
authorize a deletion or a text edit. A failed preview alone cannot
produce `MISSING`. Offline comparisons use the retained notebook.

`GET /remarkable/reviews/{entryId}/archive?copy=retained` downloads
the native notebook recorded at conflict time. The other copy values
are `base` and `cloud`. `PUT /remarkable/reviews/{entryId}` requires write
access and the current comparison. `LOCAL` and `CLOUD` select a complete
text version. For `MERGE`, send the complete reviewed Markdown body
in `text`, using LF separators. Omit private frontmatter and generated
preview references. The server reconstructs these from the note.

For a decision that keeps the note selected, check `canUseLocal` for
`LOCAL` and `canUseCloud` for `CLOUD` or `MERGE`. A merge must also
pass the layout checks for the actual draft. A 422 leaves the comparison
intact. A 412 requires a fresh comparison.

To save the text in Dagsverk and exclude just this note from sync,
send `localOnly: true` with `LOCAL`, `CLOUD` or `MERGE` after the owner
explicitly chooses to stop. This still requires a current online
comparison. The response includes `stopped: true` and `copyName: null`.
The current notebook stays in place. Never retry a failed decision
with this flag automatically.

`BOTH` keeps the Markdown, saves a separate native file beside the note,
and stops sync for it. The response gives the filename in `copyName`.
Omit `localOnly` and `text` for this choice.
See the [resolution rules](REMARKABLE.md#comparing-a-held-notebook).

## Notes collection API (schema 10)

Notes entry metadata includes an optional read-only `title`: the filename without
its extension for ordinary Markdown notes, including previously imported notes,
or the associated event title for event notes. Frontmatter and document headings
do not override the filename. Titles are bounded to 4,096 characters. The browser
uses the filename when no title is available. Title reads do not modify canonical
Markdown bytes, filenames, source dates, note versions or write validators.

Ordinary notes without an explicitly chosen title may also expose a read-only
`heading` alias from the first nonempty document-level ATX or Setext heading.
Formatting is reduced to plain text; frontmatter, code and quoted headings are
excluded. This derived alias preserves existing bare wikilinks after the display
title policy change. It is omitted when empty or identical to the filename title,
and is not persisted or exported in account archives.

`PUT /notes/entries/{id}/title` accepts a plain `title` for an ordinary Markdown
document and requires the current metadata `If-Match`. In one owner transaction
it retains that display title and renames the file in its current folder,
preserving its extension, ID, canonical bytes, content version and source dates.
Collisions, stale metadata and invalid portable filenames fail without changing
either document. Journal, event and attachment associations cannot be renamed
through this operation. Explicit titles survive account archives and subsequent
content edits; a later path rename updates the chosen title to its filename stem.

`GET /notes/client?sourceType=...&sourceKey=...` reads an account-private
note association with its own strong ETag. `PUT` accepts
`{clientId: <owned client UUID or null>, projectId?: <owned project UUID or null>}`
and requires that association's current
`If-Match` (428 when absent, 412 when stale). Clearing an unchanged association
is a no-op. Valid sources are ordinary Markdown, saved event notes, and daily or
weekly pages, including empty daily/weekly pages. Foreign notes/clients return
404; read-only tokens cannot write. Responses are private, no-store.

A project supplies its client; a conflicting explicit client is rejected.
Omitting `projectId` preserves it when the client is unchanged; changing the
client clears it. Association changes update all existing linked checklist tasks
atomically through the canonical task service. New tasks inherit the note
association; inline `@` assignments remain available on unassociated notes.
Normal task hierarchy conflicts roll back the entire association change.

Association writes retain canonical note bytes, dates, content validators and
edit history. Client and project relations protect the associated client and project from deletion
until its notes are detached. Account archives include optional `noteClients`
metadata and remap client and optional project IDs with the imported work graph. Review rolls back
these associations; an existing different association is an import conflict.
Note-only ZIPs do not contain business-client records or these associations.

`GET /notes/recent` lists ordinary and event note metadata within the configured
account-local recent-edit window. Daily and weekly journals, folders, attachments
and trash are filtered before paging. Results use stable edit-time ordering and
guarded snapshot pagination. A change in selection policy invalidates an earlier
snapshot. Existing canonical event notes are indexed on the first recent-list
read if needed.

`GET /notes/storage` requires read permission and returns owner-private logical
usage without initializing an unused collection. It includes effective `limits`,
`usage` (`bytes`, `entries`, `files`, `folders`), six `categories` (`NOTES`, `DAY`,
`WEEK`, `EVENT`, `ATTACHMENTS`, `TRASH`) with bytes/entry counts, and
`largestMarkdownBytes`/`largestAttachmentBytes`. Retained trash counts toward
both quotas; the virtual root does not. Active folders count toward total entries
but not a byte category. Category bars compare with the shared total allowance.
It is a no-store metadata response and never returns note bodies or paths.

`GET /admin/notes/limits` returns effective and deployment-default quotas,
`version`, `configured`, `canEdit`, and `maximumUploadBytes`, with a strong ETag
and no-store caching. `PUT /admin/notes/limits` accepts exactly
`{limits: {fileBytes, markdownBytes, totalBytes, entries}, currentPassword}`.
It requires a genuine administrator account session, fresh password proof,
CSRF protection for browser sessions and If-Match (428/412 for absent/stale
validators). API-token sessions cannot write. Values must be whole bytes/counts,
positive, with `markdownBytes ≤ fileBytes ≤ totalBytes`, at least four entries,
at most 1 GB/file and 1,000,000 entries. Increasing the file limit beyond the
HTTP upload ceiling returns 422 `VAULT_HTTP_LIMIT`. No-op saves keep the ETag.

Quota settings are installation-wide with their own durable version. They take
effect across instances immediately and do not activate pending authentication
or SMTP settings, advance the authentication epoch, or sign out browser sessions.
Saved overrides win over deployment defaults and survive encrypted instance
backup/restore. Account archives cannot change server policy. The defaults are
160,000,000 bytes/file, 10,000,000 bytes/ordinary Markdown file, 5,000,000,000
bytes/account and 100,000 files/folders; metadata pages remain 200.

`GET /notes` initializes the owner collection and returns root ID, settings,
limits and namespace snapshot. `/notes/settings` supports ETag-guarded partial
updates. `GET /notes/entries` lists a parent directory, filename/path search or
trash without loading file bytes. Supply the returned snapshot as If-Match on
subsequent pages; a namespace change returns 412 and requires a new first page.
`/notes/resolve?path=…` resolves a portable path to stable entry metadata.

Create folders with `POST /notes/folders` and raw files with
`PUT /notes/files?path=…` using If-None-Match: *. `/notes/entries/{id}/content`
reads/writes raw canonical bytes with the content ETag. Metadata includes `etag`
(content validator) and `entryEtag` (structural validator). Metadata responses
carry entryEtag in the HTTP ETag header; content responses carry the content
validator. Use entryEtag for PUT `/path`, DELETE entry and POST `/restore`.
New entries include `createdAt`, the original creation time supplied by import,
or otherwise the time they were added to the collection. Existing entries with
no recorded creation date omit it. `createdAtSource` is `ORIGINAL`, `ADDED` or
`UNKNOWN`; older entries without it have unknown provenance. It is preserved by editing, moving, recovery and account archives. `modifiedAt` describes
the canonical file content. Clients sort after following every metadata page;
unknown dates can be placed after known dates without fetching file bytes.
Create-only imports never overwrite conflicting destinations. Stale/missing preconditions
return 412/428; account quota growth returns 507. Day labels are independent.

The create-only file endpoint accepts optional `createdAt`, `modifiedAt` and
`createdAtSource` query parameters; the folder endpoint accepts the same optional fields in
`VaultFolderInput`. They are validated RFC 3339 instants, normalized to UTC within
years 0001–9999, and applied atomically to
the new namespace entry and its canonical content, with the resulting content
validator refreshed before replying. They cannot retime an existing file, bypass
If-None-Match, change a day label, or add an artificial content revision. Normal
content edits advance modification time and preserve creation time. Account
archives retain both dates and their creation-date provenance when present;
older archives remain accepted. Supplying `createdAtSource` requires `createdAt`;
when a source creation date is supplied without provenance it defaults to `ORIGINAL`.

For an explicitly reviewed replacement, `PUT /notes/entries/{id}/import` accepts
raw file bytes and the same optional date query parameters. Require the reviewed
`entryEtag` in `If-Match`; this guards edits, moves, deletion and replacement of the
reviewed entry. Replacements preserve entry ID and path, enforce the usual quotas
and native note validation, and update bytes and source dates in one transaction.
Without a supplied creation date, the existing creation date and provenance remain
unchanged. Folders/deleted entries cannot be overwritten. Native journal imports
leave independent day labels untouched. This endpoint requires write permission;
normal content edits retain their existing timestamp semantics.

Both file creation and reviewed replacement accept optional `taskPolicy`:
`CHECKBOX` (default) enrolls Markdown tasks with their checkbox state,
`COMPLETED` enrolls and completes every item, and `IGNORE` creates no tasks.
Imported completion instants use `modifiedAt` when supplied, otherwise the
import time. Completion patches only real source checkbox markers; source dates
are applied after reconciliation. Ignored items retain durable suppressed
identities, so maintenance and prose-only edits cannot create them later;
editing their title or checkbox deliberately enrolls them. Existing linked tasks
retain their identities and normal synchronization, including work history.
Binary and asset files are unaffected. Policy validation, source bytes, dates,
task enrollment and checkbox changes commit together under the owner lock and
the same create-only or reviewed-entry preconditions.

`GET /notes/search?q=…&limit=…&cursor=…` searches active Markdown and native
journal/event notes and published calendar event details independently from filename substring navigation. Its
`NotesSearchPage` contains current entry metadata and/or `calendarEvent` details and bounded plain-text excerpts
with UTF-16 highlight ranges, plus an opaque snapshot and optional continuation.
Bookmarked notes receive a small, deterministic relevance bonus. Bookmark changes
advance the search generation and invalidate existing cursors without changing
source bytes or content validators. All words are required across boosted title/path/body fields; double quotes form
phrases. An unquoted `tag:#name` requires an exact prose hashtag and can be
combined with words, phrases or other tags. Tag keys use NFC and case folding;
each tag is at most 128 UTF-16 code units including `#`. Unicode letters,
numbers, underscores, hyphens and slash-separated segments are supported.
Code, link destinations/labels, image labels, YAML frontmatter and wikilink
targets do not define tags. Query length is 512 UTF-16 code units and at most
32 analyzed terms or filters. `file:value` restricts results to a literal,
case-insensitive path substring (quote values containing spaces). `event:`,
`journal:` and `note:` constrain results to events, daily/weekly journals and
ordinary Markdown respectively. Each can precede a word or quoted phrase; an
empty type qualifier matches the whole type. Filters combine with ordinary words
and tags. The browser uses the existing filename catalog endpoint for a pure
`file:` query so folders and attachments also appear.
Visible event-enabled subscriptions contribute event titles, descriptions and locations,
including events without saved notes. Saved event-note text and live details share
one result. Recurring series use finite published definitions, never unbounded
occurrence expansion. `file:` excludes unsaved calendar definitions.
`GET /notes/search/calendar/{id}` rechecks the owned live result and returns
`NotesSearchHit` without creating a note. Optional `entry` identifies its real
saved note; `calendarEvent` carries display details without exposing feed URLs.
A series definition is distinguished from a concrete occurrence, and inherited
saved-occurrence metadata does not invent start/end times.
Default/capped page sizes are 50/200, and excerpts are at most 320 code units.
Owner, deletion, configuration and hidden-journal filters precede pagination.

Search captures committed SQL search state under authorization, releases the
owner transaction for index work, and reacquires authorization to validate the
generation and every canonical source binding/version before publishing results.
Signed cursors last ten minutes and bind account/query/visibility, collection,
restore epoch and committed note/calendar search generations. Stale tokens return 412; a replica
that cannot catch up within the bounded wait returns 503 without stale snippets.
`GET /notes/search/status` reports replica-local readiness. An unused account
returns `READY` with zero generations without creating a collection or search
state; probing readiness does not consume note storage or affect restore eligibility.
Write-protected
`POST /notes/search/rebuild` schedules a private rebuild. All responses are
`private, no-store`. See [Notes search operations](../operations/NOTES-WEBDAV.md#searching-note-contents).

`GET /notes/export` requires read permission and prepares a private ZIP using the
same authorization recheck, restore fence, repeatable-read snapshot, temporary-file
cleanup and download mechanism as `/data/account/export`. It contains active
portable paths and exact bytes, including configured journal/event folders and
assets, but no trash or account authority. Its `timekeeper-notes-v1` auxiliary
metadata records `path`, `kind` (`FILE`/`FOLDER`), optional `createdAt`/`modifiedAt`/`createdAtSource`,
and file `bytes`/`sha256`. It normally uses `timekeeper-notes-metadata.json`, with a UUID
suffix on collision. ZIP timestamp fields are also populated; the metadata
preserves nanosecond precision and empty folder dates across extraction/import.

The hierarchical `/dav/notes/` collection exposes the same sources,
with guarded PUT/DELETE/MOVE, MKCOL, strong ETags and stable DAV resource-id.
Daily, weekly and event notes share this hierarchy. Account archives use v4 with ZIP uploads
up to 1 GiB and JSON up to 256 MiB; archive.json remains separately bounded.
The [OpenAPI](../../common/api/openapi.json) defines complete shapes and paths.
See [Notes setup and transition](../operations/NOTES-WEBDAV.md).

## Focus areas

`GET /focus-areas` returns an owner-private singleton with `id`, `ownerId`,
`version` and `areas`. Each area has a UUID `id`, a name (1–80 characters) and
`clientIds` (up to 1,000 owned clients). Up to 100 areas are supported. IDs,
names (after trimming, case-insensitively) and memberships must be unique.
`PUT /focus-areas` replaces the complete `{areas: [...]}` definition using the
returned strong ETag in `If-Match`. Read/write permissions, CSRF and owner binding
are the usual API rules; missing/stale tags fail with 428/412. A membership of
another owner or an unknown client fails with 404. Empty memberships are valid.

Focus is a web presentation preference, not an authorization scope. API lists,
reports, export and client commands retain their usual explicit filters; a web
selection never silently changes API results. Activity focus follows a task's
current project, matching activity reports; taskless activities use their explicit
project. Work-session ownership is independent of task moves. Deleting a client makes its saved
membership inert; the next settings save drops that removed client. Definition
changes publish a content-free `PROFILE/UPDATED` invalidation. The settings have
an independent version and are preserved by profile/holiday edits.

### Note revision reads

`GET /notes/revisions?sourceType=DAY_NOTE|WEEK_NOTE|EVENT_NOTE|VAULT_CONTENT&sourceId=<uuid>`
returns owner-private prospective content snapshots, newest first. `sourceType`
and `sourceId` are the canonical binding exposed by Notes entry metadata; native
note resources also expose their canonical ID. `GET /notes/revisions/<revisionId>`
uses the same required source query parameters and returns exact `markdown` plus
its native-editor `body` (daily/event metadata remains outside that body).

Both reads require `read`, return `Cache-Control: private, no-store`, and reject
foreign-owner or mismatched-source revision IDs with 404. There is no unguarded
restore endpoint. The editor compares snapshots and applies one as an unsaved
draft; the ordinary content write still requires its current validator. Labels
are independent and are never restored from a note snapshot.

Recording starts with the first changed/deleted existing note after this feature
is installed. At most 20 snapshots per note, 1,000 snapshots per account and 8,000,000 raw snapshot bytes per
account are retained; oldest snapshots are evicted atomically. General binary
assets are excluded. Revision snapshots are server-local recovery data; portable
Markdown/WebDAV exports contain current files, not a revision database. Full
instance backups retain the underlying owner-private records.

### Note checklist tasks

Canonical Markdown writes for daily, weekly, saved event and ordinary Notes
resources reconcile nonempty Markdown checklist items into shared-domain tasks.
Read-only reads do not enroll existing notes. A bounded background worker enrolls
older active Markdown independently of browser reads. Source creation and task creation/updates commit
under the same account transaction; normal task completion patches only the
checkbox marker in the current source and changes its content ETag. Stale note
writers receive the existing 412 response and must retain/review their draft.
Code examples, escapes, YAML frontmatter and binary files are not task sources.
A document is limited to 1,000 checklist items. Prose annotations `@Client_Name`
or `@Project_Name` select an unambiguous owned client or project; underscores
stand for spaces. `@client:Name` and `@project:Name` resolve collisions between
the two catalogs. Unknown, ambiguous or conflicting names do not assign a task;
code, escapes, link labels and email addresses are not annotations. Source bytes
and annotation text are retained. Removing an item deletes its unused task. Tasks
with recorded work or subtasks are retained and unlinked. A deliberately deleted
task is not recreated by prose-only edits. Trash retains task identities for restore.
`GET /tasks/{id}/note` resolves the current active source as `VaultEntry`, following
file moves and renames, and returns 404 for an unlinked, deleted or foreign source.

`POST /notes/tasks/resolve` accepts `{sourceType, sourceKey, offset}` and the
canonical note **content ETag** in `If-Match`. The offset is a UTF-16 position in
the full Markdown after CRLF/CR normalization to LF, on the first physical line
of a nonempty checkbox item. It resolves the owned durable task by source
location, including duplicate titles, and returns the normal Task and its ETag.
Explicit resolution can enroll a legacy item or recreate a deliberately deleted
task at that checkbox. It never rewrites the note. Missing/stale validators,
foreign sources and read-only callers follow the ordinary 428/412/404/403 rules.
Subsequent metadata edits use conditional `PUT /tasks/{id}`. Note associations
supply enrollment defaults; ordinary prose edits preserve an explicit task
assignment. Explicitly changing the note association still reassigns its linked
tasks atomically.

Account snapshots may include `noteTasks`, an array of source references and
ordered checklist identities. Every non-null task ID must reference the owned
work graph exactly once and is remapped by account restoration. Null IDs retain
a deliberate task deletion. Preview rolls back both graph and link writes;
restoration suppresses automatic enrollment while restoring original bytes and
then validates/installs the remapped links. Older archives omit this optional field.


### Internet-account connection readiness

`GET /task-providers` returns owner-scoped connected data even when new OAuth
connections are unavailable. `providers` now reflects effective-mode readiness;
`readiness` supplies stable per-provider codes without infrastructure details.
`?check=true` explicitly bypasses the short-lived readiness cache. Managed checks
resolve discovery/override and verify the broker's healthy provider registrations;
direct checks validate the effective registration and HTTPS callback. Neither
starts provider consent. Authorization start revalidates before creating state.

Managed and direct grants support Google/Microsoft calendars and tasks separately
or together. Scopes match selected services; calendars remain read-only; Google and Microsoft task writes require explicit
TWO_WAY consent. New task grants request write permission by default. Existing
read-only grants need explicit reauthorization. Existing grants
retain their original refresh path through mode changes. Initialization failures
are retryable connection errors, not uncertain business-record writes. Genuine
persistent-write uncertainty still requires review of current values.

### Account text snippets

`GET /me` includes nullable `textSnippets`. `PUT /me` accepts the same optional
field under the existing profile ETag and write permission. Omission preserves
the preference, `null` restores the built-in defaults, and `[]` disables snippet
expansion. An override contains at most 50 objects with exactly `keyword` and
`content`. Keywords match `;[A-Za-z][A-Za-z0-9_-]{0,31}` and must be unique ignoring
case. Expansion templates are nonempty, limited to 8,192 Unicode code points
each and 64 KiB combined UTF-8 keyword/content bytes. Invalid input is 422 and
does not change the profile version. This private preference is separate from
note bodies and never executes template code. It follows the existing profile
preference policy for portable account archives (selected preferences only);
full instance backups retain it.

### Automatic task homes and retained deletion

`GET /task-sync/lists` returns the writable, explicitly subscribed list choices
for the authenticated owner, using the normal page envelope. `TaskCreateInput`
and `TaskInput` accept nullable `syncListId`; omission on update preserves the
current home, while null detaches synchronization without deleting either copy.
Project mappings never select tasks for export. Cross-account transfers are
refused. Ordinary task updates may also include notes, planning, start/deadline,
priority, order and metadata atomically under the task ETag.

Only lists connected through Internet accounts acquire automatic synchronization
homes during import or reference linking. Legacy connector references keep their
existing manual synchronization and deletion behavior.

Deleting a task with a synchronization home removes it from active task reads
and records durable provider deletion intent. Its row, worked time and external
identity tombstone remain available to history and transfer. The connector
applies trustworthy remote deletions after a healthy complete scan; delete/edit
conflicts and dependency restrictions require a specific decision. See
[AUTOMATIC-TASK-SYNC.md](AUTOMATIC-TASK-SYNC.md) for recovery and rollout limits.

A retained task and its tombstone share their source UUID. Import mappings are
qualified by `entityType`; both records retain their relationship after remapping.
A tombstone may have no external identities if creation had not yet been
acknowledged by the provider.

### Weather-location search

`GET /daily-banners/locations?q=Trondheim&language=nb` is an authenticated read
returning `{items:[{name,latitude,longitude}]}` with at most eight public results.
`q` has 2–120 characters; `language` is `en` (default) or `nb`. Other/duplicate
parameters are rejected. It does not read or change the caller’s weather
location; selecting and saving still uses the current profile ETag in `PUT /me`.
Responses are owner-bound and `private, no-store`.

Photon lookups run outside owner transactions, without credentials or account
identifiers. Requests are bounded by the existing provider transport and an
eight-second deadline. Per-process public-result caching lasts 24 hours (failed
lookups 30 seconds), with at most 256 keys. One outbound lookup at a time, at most
one per second and 500 per UTC day, keeps use moderate. Capacity/usage limits
return 429 `WEATHER_LOCATION_RATE_LIMITED`; provider failure returns 503
`WEATHER_LOCATION_UNAVAILABLE`, preserving manual coordinate entry. Search is
user-triggered and never runs while typing.
