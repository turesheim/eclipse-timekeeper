# Browser acceptance

Run from the repository root with Java 21, Python 3.13 and Node 24. See
[repository setup](REPOSITORY.md) for Python dependencies and the Maven wrapper.
These checks use synthetic accounts and temporary storage.

## Unit checks and browser prerequisites

```sh
npm ci --ignore-scripts --prefix server/web
npm test --prefix server/web
npm exec --prefix server/web -- playwright install --with-deps chromium webkit
```

Unit/asset checks do not establish browser behavior. Linux browser installation
may need system packages; CI prepares its APT mirror with
`scripts/ci_ubuntu_mirror.py`. HTTPS fixtures also require `openssl` on `PATH`.

## Build and package the exact source

Commit the source to be tested and keep the checkout clean. The package tool
checks both Git state and the build identity embedded in the server. Rebuild if
that identity is stale; do not relabel an older distribution.

```sh
./mvnw -B -ntp -f server/pom.xml clean verify
python3 server/scripts/package_server.py --output server/target/distribution --commit "$(git rev-parse HEAD)"
python3 server/web/tests/acceptance.py --distribution server/target/distribution/timekeeper-server.zip --https
```

The runner verifies the ZIP checksum, starts its bundled application in a new JVM,
prepares isolated accounts/storage and stops it afterwards. The HTTPS reverse
proxy uses a temporary fixture certificate accepted only by the test browser.
For WebKit, use the same package and include `--browser webkit --https`.

## Select scenarios

Use `--spec <filename>` to select spec files and `--grep <pattern>` for scenarios.
Unselected scenarios remain unverified; record the selector with the result.
For example:

```sh
python3 server/web/tests/acceptance.py --distribution server/target/distribution/timekeeper-server.zip --https --spec administration.spec.js
python3 server/web/tests/acceptance.py --distribution server/target/distribution/timekeeper-server.zip --https --browser webkit --spec task-providers.spec.js --grep 'callback'
```

Find current scenarios in [server/web/tests](../../server/web/tests/). Common
starting points are:

| Change | Scenarios |
| --- | --- |
| Account authority or administrator settings | `accounts.spec.js`, `administration.spec.js` |
| Refresh, stale drafts or reconnect | `synchronization.spec.js`, `today-synchronization.spec.js` |
| Tasks, provider consent or imports | `tasks.spec.js`, `task-providers.spec.js` |
| Sessions and time-zone boundaries | `session-editor.spec.js`, `calendar.spec.js`, `track.spec.js` |
| Calendar feeds and conversion | `calendar-subscriptions.spec.js` |
| Markdown and journal editing | `markdown-editor.spec.js`, `markdown-fidelity.spec.js`, `day-notes.spec.js` |
| Notes navigation and search | `notes.spec.js`, `notes-navigator.spec.js`, `recent-notes.spec.js` |
| Typography or layout | `typography.spec.js`, `today-layout.spec.js`, plus the affected feature |

The runner also supports `--shard 1/4` through `4/4` for bounded CI batches.
Use the shared synthetic provider-page fixtures for consent/callback tests;
real external accounts are not needed for automated acceptance.

## Browser performance

`performance.spec.js` runs as part of the ordinary browser suite and is also
selected for targeted web source changes in CI. To run just the performance
scenario against a packaged server:

```sh
python3 server/web/tests/acceptance.py --distribution server/target/distribution/timekeeper-server.zip --spec performance.spec.js
```

The Desktop scenario creates an independent account with 40 tasks, 12 work
sessions and a 20-paragraph journal. It measures a cold authenticated workspace
load, three warm reloads, a manual refresh, opening Tasks and an 11-second idle
period in Tasks, a journal save and an externally created task. Account creation
and seeding are outside the measured windows. The JSON report includes
observed change-feed sequences, entity types, optional invalidation hints, and
activity report revisions without entity IDs or response content.

An opt-in large-account scenario seeds 540 direct tasks, 60 linked tasks in 12
checklist notes, 540 work sessions spaced three days apart and one running
session. It measures cold and warm startup, refresh, a historical day/month,
opening Tasks and an 11-second running-timer polling window. Run the same
scenario against two exact-source packages to compare the JSON reports:

```sh
TIMEKEEPER_LARGE_BENCHMARK=1 python3 server/web/tests/acceptance.py --distribution server/target/distribution/timekeeper-server.zip --spec performance.spec.js --grep 'Desktop large account'
```

The report is `server/web/test-results/web-large-performance.json`, with the
same per-resource transfer and timing data as the smaller fixture. Keep a copy
before running a second package, since the runner replaces test results.

The console and Markdown summary report elapsed milliseconds, API and asset
request counts, session and profile request counts, cached asset counts, and downloaded bytes. In GitHub, open the Build workflow run
and select **Summary** to read the performance table directly. Under
**Artifacts**, download the `web-acceptance-<shard>` artifact listed in the
summary for the detailed `web-performance.json` and `web-performance.md` files.
Locally, both reports are written to `server/web/test-results`. The JSON report
contains the following measurements:

- **Elapsed time** from navigation or action start until the expected UI is ready
  and has a paint opportunity. For the idle phase this is the observation time.
- **Transfer bytes** reported by browser Resource Timing, including an estimate
  of response overhead. Cache hits can contribute zero transfer bytes.
- **Encoded and decoded response body bytes**, which help identify large payloads
  and distinguish compression from reducing data volume.
- **Individual request durations and time to first byte** (when available), with
  the same-origin path and resource type. Query strings and response contents are
  omitted. Long-poll requests intentionally include their server wait time.

Bundled Desktop, Mobile and Admin entry documents revalidate on navigation and
reference the installed build’s versioned asset URLs. A reload after an upgrade
obtains the current asset graph. Requests for assets from a different build
return HTTP 410, preventing module versions from being mixed. The performance
scenario checks that Chromium reuses previously downloaded versioned assets on
warm reloads. Transfer totals include all same-origin resources, including assets
requested while a journal banner changes.

Measurements include same-origin responses completed within each phase. Pending
requests at its end may appear in a subsequent phase. These are browser-side
download measurements and exclude request uploads and TCP/TLS overhead. They
are descriptive baselines without fixed timing thresholds. Compare equivalent
fixture, browser, HTTP/HTTPS and execution environment across builds, using the
accompanying `acceptance.json` for source and distribution provenance.

## Specialized fixtures

| Option | Purpose | Requirement |
| --- | --- | --- |
| `--mail` | Capture actual email delivery through loopback SMTP | `--https` |
| `--passkeys` | Virtual WebAuthn registration, sign-in and fresh proofs | Chromium and `--https` |
| `--restore` | Enable private instance-restore staging in the fixture | Use the corresponding restore scenarios |

For example, the HTTPS mail/passkey suite runs with:

```sh
python3 server/web/tests/acceptance.py --distribution server/target/distribution/timekeeper-server.zip --https --mail --passkeys
```

Cross-replica protocol tests use separate containers and PostgreSQL:

```sh
python3 server/scripts/passkey_replica_acceptance.py --server-image timekeeper-server:test
python3 server/scripts/passkey_replica_acceptance.py --server-image timekeeper-server:test --postgres-image postgres:17.11-bookworm --output server/target/passkey-pg17-acceptance.json
```

Virtual keys do not establish Touch ID, native Password AutoFill, physical
security-key or cross-device interoperability. Record those checks separately
against the relevant HTTPS hostname/port. Installed Eclipse/browser interaction
uses the [remote-client acceptance](REMOTE-ECLIPSE.md) profile.

## Provider restart acceptance

With Java 21, Python 3.13 and Docker available:

```sh
python3 server/scripts/task_provider_restart.py --output server/target/verification/task-provider-restart.json
```

This starts disposable PostgreSQL 17 and two successive server test JVMs. It
checks page continuation without duplicates, an expired SENDING lease becoming
UNKNOWN without another provider request, and durable acknowledgements updating
the baseline without resending. The fixture advances stored expiry deadlines;
it does not establish immediate recovery after a real crash. Providers are
synthetic and no deployment or live Google account is contacted.

Use `--postgres-image postgres:18.6-bookworm` for PostgreSQL 18 and
`--expected-commit` to require an exact clean checkout. CI records results for
both PostgreSQL versions. The ordinary Maven suite skips this opt-in test.

For the Google-specific fixture map and opt-in live round trip, see
[Google Tasks connector acceptance](GOOGLE-TASKS-ACCEPTANCE.md).

## Layout and evidence

For changed surfaces, check keyboard operation, accessible names, mobile widths,
light/dark themes and both languages. Inspect screenshots as well as assertions.
Use `captureScreenshot` from `tests/screenshots.js`: when fixed bottom navigation
is visible it captures the viewport, avoiding misleading full-page placement.
Pages without that navigation can use full-page captures.

Reports, screenshots, server logs and source/checksum provenance are written to
`server/web/test-results`. Retain evidence for the exact package tested. Traces
and videos are disabled because they can retain credentials. Keep real tokens,
passwords, private keys, database dumps and user data out of committed evidence.
Do not sum overlapping runs or describe skipped/unavailable checks as passing.
Dated reports belong in [verification](../verification/README.md), not this guide.

## Archive memory and responsiveness

Use a separate clean checkout to build a PostgreSQL-profile distribution, so the
ordinary H2-backed browser fixture retains its own package. After the normal
quality checks, build and run:

```sh
./mvnw -B -ntp -f server/pom.xml clean package -DskipTests -Dquarkus.profile=postgresql
python3 server/scripts/package_server.py --output server/target/distribution --commit "$(git rev-parse HEAD)"
python3 server/scripts/archive_memory_acceptance.py --distribution server/target/distribution/timekeeper-server.zip
```

Docker and Java 21 are required. The fixture starts disposable PostgreSQL,
creates ordinary binary namespace entries through the API and expands only
synthetic canonical contents in that private database. It exports both account
and Notes ZIPs, checks every file's length/checksum, and probes readiness and
same-account reads during preparation. Default data is 80 files of 6 MiB plus
one 150 MiB file. The 384 MiB fixture heap intentionally tests the old failure
budget; supported production requires at least 2 GiB. The resulting JSON records
source/checksum provenance, timings and concurrent-read counts; its private log
contains only synthetic fixture activity. `--expect-oom` diagnoses an old build
and requires the known failure instead of reporting it as a passing export.
