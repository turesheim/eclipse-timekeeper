# Large-account Desktop synchronization performance

Measured locally on 2026-12-20 for [#819](https://github.com/turesheim/eclipse-timekeeper/issues/819).
The baseline package was built from `7510ebd194e4b0afba43e6e0dd9a356527ddb1cf`.
The initial candidate package was built from `779309433b1ba1d468a379cca6b97d6b66003415`.
The optimized candidate package was built from `ea00659b195d83a86f9b514cd617eb85d69d340f`.

## Fixture and measurements

All four runs used Chromium at 1440 × 900, loopback HTTP, the bundled H2 2.4.240
server, JDK 21 and Node 24. The initial comparison used Python 3.14. The
repeat comparison used the pinned Python 3.13. Each run provisioned a new
synthetic account containing 540 direct
tasks, 60 checklist tasks across 12 source notes, 540 completed sessions spaced
three days apart, one running session and a 20-paragraph daily journal. The
selected date was 2026-05-04. Historical navigation visited 2025-07-08 and the
corresponding month. The benchmark checked the 20-minute historical session
and the populated Tasks list. Running polling used an 11-second observation
window.

The packages in each comparison ran sequentially on the same host, with no concurrent build.
Seeding was outside the measured phases. Manual refresh followed a settling
polling cycle and waited for successful collection responses. Elapsed time is
measured through UI readiness and a paint opportunity. API transfer bytes
come from browser Resource Timing, including response overhead.

### Repeat comparison after navigation optimizations

Both packages were rerun with readiness sampled on animation frames. The
same fixture and successful UI conditions were used. This avoids including
Playwright assertion retry intervals in the elapsed time. The report includes
request start offsets as well as request durations. The initial measurements
are retained below for comparison.

| Phase | Before ms | Optimized ms | Before requests | Optimized requests | Before API bytes | Optimized API bytes |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Cold workspace | 4,413 | 5,017 | 31 | 29 | 637,307 | 29,523 |
| Warm reload 1 | 2,286 | 2,328 | 31 | 29 | 637,305 | 29,521 |
| Warm reload 2 | 2,076 | 1,322 | 30 | 29 | 636,089 | 29,521 |
| Manual refresh | 590 | 424 | 18 | 17 | 616,828 | 10,258 |
| Historical day | 1,084 | 603 | 25 | 10 | 8,690 | 6,859 |
| Historical month | 426 | 395 | 4 | 2 | 1,312 | 656 |
| Open Tasks | 356 | 488 | 2 | 3 | 12,468 | 184,577 |
| Running poll | 11,019 | 11,037 | 8 | 8 | 4,322 | 4,320 |

The optimized package transferred **95.4% fewer API bytes** at cold startup
and **98.3% fewer** during manual refresh. Historical day navigation took
603 ms compared with 1,084 ms, and the first Track visit reused the selected
Today month. The second warm reload took 1,322 ms. In this run, cold startup
and the first warm reload were 604 ms and 42 ms slower respectively. Browser
readiness timings vary between runs. Across all eight measured phases, API
transfer dropped from 2,554,321 to 295,235 bytes (88.4%).

The first Tasks visit took 488 ms, compared with 356 ms in the repeated
baseline and 862 ms in the initial comparison. Its compact catalog transfers
184,577 bytes on first entry, which is about 60% less than the initial
candidate's 459,134 bytes. The baseline had transferred the full task records
before navigation. The optimized client retains list-wide ordering, filters
and counts, fetches the individual task document when its detail opens, and
reuses a previously loaded catalog at the confirmed account revision. The
first visit remains 132 ms slower than the repeated preloaded baseline.

### Initial comparison

The following original measurements use the earlier assertion-based readiness
sampling and candidate package, before the navigation optimizations.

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

### Collection responses in the repeat comparison

Request duration columns sum individual Resource Timing durations. Parallel
requests can overlap within the elapsed phase time.

| Phase and collection | Before requests | Optimized requests | Before bytes | Optimized bytes | Before request ms | Optimized request ms |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Cold tasks | 2 | 1 | 443,879 | 997 | 599 | 1,060 |
| Cold work sessions | 2 | 2 | 165,261 | 1,575 | 369 | 1,808 |
| Refresh tasks | 2 | 1 | 443,879 | 997 | 333 | 65 |
| Refresh work sessions | 2 | 2 | 165,261 | 1,575 | 202 | 224 |
| Historical day tasks | 0 | 1 | 0 | 346 | 0 | 24 |
| Historical day work sessions | 0 | 1 | 0 | 3,379 | 0 | 195 |
| Historical month work sessions | 0 | 0 | 0 | 0 | 0 | 0 |
| Open Tasks task collection | 0 | 2 | 0 | 184,122 | 0 | 177 |

Neither running-poll phase reloaded task or session collections. The repeated
runs completed two activity and session report reads over the observation
window and transferred approximately 4.3 kB.

## Database behavior and correctness

Collection pagination uses the existing owner/type/UUID primary key, selecting
at most one extra matching row to determine cursor continuation. Search retains
Unicode substring semantics using bounded batches. Task origins are resolved
only for returned task IDs. Documents shared within a page are resolved once.
Compact pages omit task bodies and avoid reading source documents to calculate
heading aliases. The unfiltered compact path decodes the bounded page once,
with a filtered continuation if retained deleted tasks occur in the page.
The pagination regression fixture holds 525 tasks across two pages, verifies
UUID ordering, read-only and foreign-account behavior, filter binding and
revision expiration, and marks a distant row with a sentinel to prove the
first page stops decoding before reaching it. The note-task regression similarly verifies that
an unrelated source document outside the requested page remains untouched.

A separate 2,000-row execution-plan fixture used the task collection predicate
and a 501-row limit for a 500-item page. H2 2.4.240 reported `scanCount: 501`
for the first page and `scanCount: 502` for the following page. Both plans were
index sorted. PostgreSQL 18.7 showed a primary-key index scan and 501 actual
rows on both pages, with the UUID lower bound applied to the second page.

The work-session range query applies half-open interval comparisons to the
stored canonical UTC start and end keys. It preserves nine fractional digits
on both databases. It returns overlapping sessions plus a separately queried
latest-per-client projection for the session toolbar and focus groups. The
browser reuses that projection across understood task/note changes and keeps
up to four previously read month windows (at most 500 records per window)
within the authenticated session. Today and the first Track visit from Today
use the selected civil month. The server retains bounded page identities at the
applicable owner revision and caches up to 500 planned date projections per
owner revision; denser planning catalogs use the scoped SQL query. Server caches
are bound to the owner and restore generation. Activity
reports also filter intervals in the database before decoding and aggregating
matching records. The existing date and name filters can still scan owner rows
inside the database or in bounded Java batches for sparse queries. The range
queries use the existing resource schema.

Reproduce the comparison using the command in
[Browser acceptance](../development/WEB-ACCEPTANCE.md#browser-performance).
The detailed JSON reports include request timings and both encoded and decoded
response sizes. All data and screenshots are from synthetic accounts.

A subsequent linked-task completion-interleaving regression ran against the
package from `fc849ca0ab1df9a17a517819cc795925b76ac9be` on Python 3.13, Java 21
and Node 24. It passed while holding a task read through a concurrent workspace
refresh, then verified the linked source checkbox, task completion and tracking.
