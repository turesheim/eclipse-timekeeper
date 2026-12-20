# Large-account Desktop synchronization performance

Measured locally on 2026-12-20 for [#819](https://github.com/turesheim/eclipse-timekeeper/issues/819).
The baseline package was built from `7510ebd194e4b0afba43e6e0dd9a356527ddb1cf`.
The candidate package was built from `779309433b1ba1d468a379cca6b97d6b66003415`.

## Fixture and measurements

Both runs used Chromium at 1440 × 900, loopback HTTP, the bundled H2 2.4.240
server, JDK 21, Node 24 and Python 3.14 (supported by the local environment
checker). Each run provisioned a new synthetic account containing 540 direct
tasks, 60 checklist tasks across 12 source notes, 540 completed sessions spaced
three days apart, one running session and a 20-paragraph daily journal. The
selected date was 2026-05-04. Historical navigation visited 2025-07-08 and the
corresponding month. The benchmark checked the 20-minute historical session
and the populated Tasks list. Running polling used an 11-second observation
window.

The packages ran sequentially on the same host, with no concurrent build.
Seeding was outside the measured phases. Manual refresh followed a settling
polling cycle and waited for successful collection responses. Elapsed time is
measured through UI readiness and a paint opportunity. API transfer bytes
come from browser Resource Timing, including response overhead.

| Phase | Before ms | After ms | Before requests | After requests | Before API bytes | After API bytes |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Cold workspace | 4,932 | 4,922 | 32 | 30 | 639,248 | 30,437 |
| Warm reload 1 | 2,240 | 2,804 | 31 | 31 | 637,305 | 32,376 |
| Warm reload 2 | 2,208 | 2,355 | 31 | 31 | 669,238 | 32,376 |
| Manual refresh | 564 | 545 | 18 | 17 | 616,828 | 9,958 |
| Historical day | 1,100 | 1,253 | 25 | 31 | 8,690 | 11,844 |
| Historical month | 341 | 1,050 | 4 | 24 | 1,312 | 15,254 |
| Open Tasks | 307 | 862 | 2 | 9 | 12,468 | 459,134 |
| Running poll | 11,059 | 11,040 | 12 | 12 | 6,483 | 6,479 |

Cold-start API transfer fell by **95.2%** and manual refresh by **98.4%**.
Cold-start time was approximately equal. The two warm timings increased by
564 ms and 147 ms respectively. Historical navigation and opening Tasks have
additional on-demand data reads, with a corresponding increase in navigation
latency. The full Tasks list still reads its two task pages to retain the
existing list-wide filters, ordering and counts.

### Collection responses

| Phase and collection | Before requests | After requests | Before response bytes | After response bytes |
| --- | ---: | ---: | ---: | ---: |
| Cold tasks | 2 | 1 | 443,879 | 997 |
| Cold work sessions | 2 | 2 | 165,261 | 1,273 |
| Refresh tasks | 2 | 1 | 443,879 | 997 |
| Refresh work sessions | 2 | 2 | 165,261 | 1,273 |
| Historical day tasks | 0 | 1 | 0 | 346 |
| Historical day work sessions | 0 | 1 | 0 | 649 |
| Historical month work sessions | 0 | 3 | 0 | 4,631 |
| Open Tasks task collection | 0 | 2 | 0 | 443,879 |
| Running poll task and session collections | 0 | 0 | 0 | 0 |

The combined task and session responses during cold startup dropped from
609,140 to 2,270 transfer bytes. Both running-poll phases completed three
activity and session report reads and transferred approximately 6.5 kB total.

## Database behavior and correctness

Collection pagination uses the existing owner/type/UUID primary key, selecting
at most one extra matching row to determine cursor continuation. Search retains
Unicode substring semantics using bounded batches. Task origins are resolved
only for returned task IDs; documents shared within a page are resolved once.
The pagination regression fixture holds 525 tasks across two pages, verifies
UUID ordering, read-only and foreign-account behavior, filter binding and
revision expiration, and marks a distant row with a sentinel to prove the
first page does not decode it. The note-task regression similarly verifies that
an unrelated source document outside the requested page remains untouched.

The work-session range query applies half-open interval comparisons to the
stored canonical UTC start and end keys. It preserves nine fractional digits
on both databases. It returns overlapping sessions plus a separately queried
latest-per-client projection for the session toolbar and focus groups. The
browser reuses that projection across understood task/note changes. Activity
reports also filter intervals in the database before decoding and aggregating
matching records. The existing date and name filters can still scan owner rows
inside the database or in bounded Java batches for sparse queries; there is no
new physical date index in this change.

Reproduce the comparison using the command in
[Browser acceptance](../development/WEB-ACCEPTANCE.md#browser-performance).
The detailed JSON reports include request timings and both encoded and decoded
response sizes. All data and screenshots are from synthetic accounts.
