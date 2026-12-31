# Dagsverk

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="server/web/src/assets/branding/logo-dark.svg">
  <img src="server/web/src/assets/branding/logo.svg" width="436" height="154" alt="Dagsverk">
</picture>

[![Build](https://github.com/turesheim/eclipse-timekeeper/actions/workflows/build.yml/badge.svg)](https://github.com/turesheim/eclipse-timekeeper/actions/workflows/build.yml)

Dagsverk (formerly Timekeeper) is a self-hosted application for time tracking,
task management and Markdown note-taking. In the browser, you can write meeting
notes, turn checklist items into tasks and track time on each task. The Eclipse
plugins support local storage or the same server account as the browser, with
optional Mylyn integration.

**Dagsverk 2.0 is under development.** Current development builds are available
through the testing update site and GitHub Actions artifacts described below.

[Project website](https://turesheim.github.io/eclipse-timekeeper/) ·
[Documentation index](docs/README.md)

- **End users:** [Desktop browser](docs/user/DESKTOP.md) · [Mobile browser](docs/user/MOBILE.md) · [Eclipse](docs/user/eclipse/README.md) · [Account and data guides](docs/user/README.md)
- **Developers:** [Development documentation](docs/development/README.md)
- **Server administrators:** [Server administration documentation](docs/operations/README.md)

The product is gradually adopting the Dagsverk name. Existing Eclipse installation
names, package IDs, configuration variables and download URLs retain Timekeeper
for compatibility. See the [naming transition](docs/development/BRANDING.md).

## Web client

Open **Desktop** at `/web/` for the full workspace. For quick access to your
daily journal, calendar events, tasks and timers, sign in to
[**Mobile**](docs/operations/WEB-CLIENT.md) at `/mobile/` with the same account.

### Notes, journals and diagrams

- **Today** puts your daily journal alongside work sessions, calendar events,
  planned tasks and recent notes. Select a week number in the mini calendar to
  open your weekly journal. You can also take notes on individual calendar events.
- **Notes** organizes Markdown files and attachments in folders. Switch between
  formatted editing and Markdown source, link notes with `[[wikilinks]]`, and
  search across notes and journals. Associate a note with a client or project
  so new checklist tasks inherit that assignment.
- **Diagrams** render alongside your notes. Preview Mermaid and PlantUML code
  blocks locally, or create an editable drawing on Desktop with
  **Insert options → Insert diagram (draw.io)**. See the
  [Markdown editor guide](docs/user/MARKDOWN-EDITOR.md) for examples and
  [draw.io instructions](docs/user/MARKDOWN-EDITOR.md#drawio-diagrams).

### Import Markdown or an Obsidian vault

In **My Account → Notes → Import notes**, select **Choose vault folder** and
pick the folder containing your Markdown files and attachments. Review the
files and conflicts before importing. Dagsverk keeps relative paths and leaves
existing files unchanged by default. Obsidian plugins do not run in Dagsverk.

For Markdown checklists, you can create tasks that match the checkbox states,
mark all imported tasks complete, or keep the checkboxes without creating tasks.
You can also export your notes as a ZIP or synchronize a local folder over
WebDAV. See the [import and synchronization guide](docs/operations/NOTES-WEBDAV.md).

### Tasks and time tracking

- **Tasks** brings together tasks from notes, tasks you create directly and
  calendar to-dos. Filter by client or select **Time critical** to find urgent
  tasks and those due today or overdue. You can also
  [connect Google or Microsoft calendars and task lists](docs/operations/TASK-PROVIDERS.md).
- **Work sessions** record time for a client, optionally with a project and
  summary. In **Activities**, run a task timer independently of the session,
  enter time manually with or without a task, and review daily and weekly totals.
- **Calendar** shows monthly work-session totals by client and day. In **Week**,
  create, move, resize or copy sessions alongside calendar events. Dates and
  times use your account's time zone. After editing or deleting a session,
  use **Undo** in the notification to reverse the change.

### Account and data

- **Clients and projects** under **My Account** organize your work with client
  colors and searchable project icons. Use **Labels** to classify activities.
- **Themes** are Dagsverk (light) and Nattverk (dark). Choose a theme under
  **My Account → Profile**.
- **Toggl Track import** maps source clients and projects to new or existing
  records and supports undoing a whole import. Prefer the Legacy CSV export
  because it includes client names. Dagsverk calculates duration from the start
  and end times, ignoring the exported Duration column. See the
  [Toggl Track import guide](docs/user/TOGGL-IMPORT.md).
- **My Account** manages your profile, time zone, password, passkeys, recovery
  email addresses and personal API tokens. Download or restore your work through
  [Your data](docs/user/ACCOUNT-DATA.md).

Each server account's records and preferences are private to that account.
Administrators manage account access without access to other users' work records. See [accounts and recovery](docs/operations/ACCOUNTS.md).

## Run the server

The server provides API v1 at `/api/v1` and serves both web clients.

Each server process requires **at least 2 GiB of Java heap**, plus native JVM,
database and operating-system memory. Container defaults use `-Xmx2g`; see the
[server memory requirements](docs/operations/SERVER.md#configure-and-run).
The browser client needs no separate frontend service or Node.js process.
Open **About** in the account menu for the server/SPK version, build identity and
deployment time.

Choose a deployment:

- **Docker Compose:** follow the [local Docker guide](docs/operations/LOCAL-DOCKER.md)
  to configure persistent storage, generate the first-administrator setup code
  and start the PostgreSQL-backed deployment. With the default local settings,
  open **http://127.0.0.1:8080/web/**.
- **Synology DSM:** download the current SPK from
  [Synology latest](https://github.com/turesheim/eclipse-timekeeper/releases/tag/synology-latest),
  or the `synology-installer` artifact from a successful
  [Server containers workflow](https://github.com/turesheim/eclipse-timekeeper/actions/workflows/server-containers.yml)
  run. Extract it and install the `.spk` through **Package Center → Manual Install**.
  The candidate targets DS923+ (r1000) with Container Manager and SynoCommunity
  PostgreSQL 17;
  follow the [Synology installation guide](docs/operations/SYNOLOGY-PACKAGE.md)
  for prerequisites, setup, upgrades and backups.
- **Standalone Java:** download `server-standalone` from a successful
  [Build workflow](https://github.com/turesheim/eclipse-timekeeper/actions/workflows/build.yml)
  run. It contains the Java 21 server ZIP, bundled web client and checksum.
  See [server configuration](docs/operations/SERVER.md) for H2 or PostgreSQL storage.

Complete **First administrator setup** using the generated one-time code, then
sign in with your account. For access from other devices, configure HTTPS using
[Tailscale](docs/operations/TAILSCALE.md) or the reverse-proxy instructions in the
[deployment and backup guide](docs/operations/DEPLOYMENT.md).

When running Dagsverk on Synology, you can add shared logging with Grafana,
Loki and Alloy. The stack is an independent Container Manager project
under `extras/` and can collect logs from other NAS services.
[Set up shared logging on Synology](extras/centralised-synology-logging/README.md) · [Send Dagsverk logs to Grafana](server/deploy/DAGSVERK-LOGGING.md)

## Install the Eclipse plugins

Timekeeper 2.0 requires **Eclipse 2026-09 (4.41) and Java 21**. The project website
and update sites are hosted together on GitHub Pages. For current development
builds, use the [testing update site](https://turesheim.github.io/eclipse-timekeeper/updates/testing/):

```text
https://turesheim.github.io/eclipse-timekeeper/updates/testing/
```

1. Open **Help → Install New Software... → Add...** and paste the URL into **Location**.
2. Select **Timekeeper for Eclipse**. Also select **Timekeeper Mylyn integration**
   for Mylyn task activation and Task List integration. Repository connectors,
   such as Jira, are installed separately.
3. Keep the Eclipse 2026-09 software site enabled, complete installation and restart.
4. Open **Window → Show View → Other... → Timekeeper → Workweek**.

In **Preferences → Timekeeper → Backend**, choose **Local database** for local H2
storage, or **Timekeeper server** to connect to your server's `/api/v1` URL. Create
an Eclipse token under **My Account → API tokens** in the web client, enter it in
Eclipse and use **Test connection**, then apply settings and restart. See the [Eclipse connection guide](docs/operations/ECLIPSE-CLIENT.md)
for setup and the [storage guide](docs/operations/DATABASE-RECOVERY.md) for shared,
workspace-relative and explicit JDBC storage. Switching backends does not copy records.

The testing channel contains unreleased builds and updates after successful main
validation. Published releases use the [stable update site](https://turesheim.github.io/eclipse-timekeeper/updates/)
or the opt-in [preview channel](https://turesheim.github.io/eclipse-timekeeper/updates/preview/).
See the [installation guide](https://github.com/turesheim/eclipse-timekeeper/wiki/Installing-Timekeeper-2.0)
for release channels and installing a downloaded p2 archive.

## Repository and development

| Directory | Responsibility |
| --- | --- |
| [common](common/README.md) | Shared Java domain, service API, HTTP client and OpenAPI contract |
| [eclipse](eclipse/README.md) | Eclipse plugins, features, p2 repository, targets and installed tests |
| [server](server/README.md) | Quarkus server, Docker deployment and bundled [web client](server/web/README.md) |
| [docs](docs/README.md) | User, developer and server administrator guides |
| `scripts/` | Build, verification, release and publication tools |

Development uses **JDK 21, Python 3.13 and Node.js 24**. Follow the
[developer prerequisites](docs/development/REPOSITORY.md#build-and-test), including
the Python environment, then run from the repository root:

```sh
./mvnw -B -ntp clean verify
./mvnw -B -ntp -f server/pom.xml clean verify
npm ci --ignore-scripts --prefix server/web
npm test --prefix server/web
```

The root Maven build runs Eclipse UI tests and needs a graphical session or Xvfb
on Linux. Use `mvnw.cmd` on Windows. See the [repository guide](docs/development/REPOSITORY.md)
for focused and installed-client checks, [API v1](docs/architecture/API-V1.md) for
the contract, and [release instructions](docs/development/RELEASING.md) for packaging.

Agent-assisted development uses
[project skills, hooks and shared quality checks](docs/development/AGENT-WORKFLOW.md).

### Remote pre-PR builds

Use `scripts/remote_preflight.sh` to run affected checks and pre-PR builds
on a faster Linux machine. The development machine needs Git, Bash, OpenSSH
and `rsync`. Git sends the committed branch and target history to a trusted
builder over SSH. The builder checks out the exact commit in a fresh worktree,
reuses download caches and runs one build at a time. GitHub Actions still
checks the PR.

1. **On the development machine**, run `scripts/setup_linux_builder.sh --key`.
   This creates or reuses a dedicated SSH key. Copy the printed public line.
2. **On the builder**, [install the system packages and create the `dvbuild` account](docs/development/REMOTE-PREFLIGHT.md#prepare-the-builder).
   Add the public line to that user's `~/.ssh/authorized_keys`. Keep the
   private key on the development machine.
3. **On the development machine**, add this block to `~/.ssh/config` above
   any `Host *` defaults. Replace the hostname and port with the builder's.

```sshconfig
Host dagsverk-build
    HostName builder.example.net
    Port 22
    User dvbuild
    IdentityFile ~/.ssh/dagsverk_build
    IdentitiesOnly yes
    ClearAllForwardings yes
    ForwardX11 no
    ForwardAgent no
    ControlPath none
    RequestTTY no
```

Run `ssh -T -o HostKeyAlgorithms=ssh-ed25519 dagsverk-build 'id -un'`
and verify the host fingerprint against the builder's console before
accepting it. The command should print `dvbuild`. Install the tools once
from the development machine, then run a build from a clean branch.

```sh
scripts/setup_linux_builder.sh
git fetch origin main
scripts/remote_preflight.sh origin/main
```

For a stacked PR, pass its immediate parent, for example
`scripts/remote_preflight.sh feature/parent`. The command streams the log
and returns reports and available screenshots under `target/preflight-…/`.

**Local fallback** runs the same checks on the development machine when
the builder is unavailable. Keep the [local prerequisites](docs/development/REPOSITORY.md#build-and-test)
ready for that case. A failed remote test still fails the command.
See the [Linux builder guide](docs/development/REMOTE-PREFLIGHT.md) for
verification, troubleshooting and cleanup.

### Private reMarkable tests on Linux

The [rmfakecloud rig](docs/development/REMARKABLE-RIG.md) can run directly
on a Linux builder with synthetic accounts and a private network. Start with
`python3.13 -B scripts/remarkable/provision_rig.py --check` on that host.
If the host allows user namespaces through RootlessKit, follow the
[RootlessKit setup](docs/development/REMARKABLE-RIG.md#use-rootlesskit-on-a-linux-builder).
The rig is optional and runs separately from normal pre-PR builds.

## License

Dagsverk is licensed under the [Eclipse Public License 2.0](LICENSE).
