# Working on Dagsverk with Codex

`AGENTS.md` holds the durable project agreements. Project-specific workflows
live under `.agents/skills/dagsverk-*/SKILL.md`. Skills are normally discoverable
automatically, and can be invoked explicitly as `$dagsverk-change`,
`$dagsverk-backend`, `$dagsverk-web`, `$dagsverk-eclipse` and `$dagsverk-review`.
The pre-existing Bootstrap 6 skills remain intact but are disabled by name in
the project's `.codex/config.toml`, since this application pins Bootstrap 5.3.8.
Re-enable the relevant skill only for an intentionally scoped migration.

## Describe the result

For an implementation task, state the goal and observable expectations. Include
constraints that matter. The agent should infer routine details from current
code and documentation, and ask only about material missing decisions.

```text
Use $dagsverk-change to add client filtering to Workweek.
Expected: selecting a client shows only its sessions; clearing the filter
restores all clients. Totals match the visible sessions. Empty results remain
usable on narrow screens, in English and Norwegian.
Scope: preserve API behavior and existing saved records.
Verify the filtering and totals, including changing and clearing the selection.
```

This is an example task, not a declaration that the feature is missing. For a
defect, provide reproduction steps and expected versus actual behavior when
available. Small tasks need no separate planning document.

## Shared quality command

Run from the repository root using the [documented prerequisites](REPOSITORY.md):

```sh
python3 scripts/quality.py --affected --plan
python3 scripts/quality.py --quick
python3 scripts/quality.py --affected
python3 scripts/quality.py --full
```

The default is `--affected`. Selection includes staged, unstaged and untracked
non-ignored files. Use `--base <revision>` to include committed changes since a
known base; in a feature branch, use its merge base with the target branch.
Selection uses the same conservative product routing as `scripts/ci_changes.py`.
Use `--paths <file> ...` to scope local verification to the task when unrelated
pre-existing work is present. Hooks include their session's changed paths in the
suggested command. Receipts still fingerprint the whole checkout and must cover
every command group required by the session's changes.

| Group | Checks |
| --- | --- |
| Quick | Diff whitespace, changed Python/JS/JSON/TOML/XML syntax, skill entry metadata |
| Tooling | Python tests under `scripts/tests` |
| Contract | Python tests under `common/api/tests` |
| Web | Existing Node unit tests and generated-asset checks |
| Server | Independent server Maven reactor, `verify` |
| Server for notebook conversion | `server-remarkable` runs the app's reMarkable tests and the upstream modules for isolated notebook changes |
| Eclipse | Root Tycho reactor, `verify` |

`--full` runs the full server reactor once along with the other groups.
Runtime/package/browser/installed-client and
deployment acceptance still follow the [component guides](REPOSITORY.md).
For example, a UI behavior change needs relevant Playwright scenarios against
a package built from that source. A CSS-only edit may need visual checks even
when unit tests pass. Scripts never install dependencies, regenerate assets,
deploy or fix source automatically. Build/test commands may write normal output.

Results go to ignored `target/agent-quality/`. A successful receipt records the
HEAD, staged blob identities and hashes/modes of dirty and untracked source files. Any source change
invalidates it; edits during execution cause the run to fail. Receipts describe
executed command groups, not proof that acceptance criteria are met.

## PR screenshots

Capture screenshots locally with synthetic data. Keep the images out of Git
and attach them directly to the PR. Do not create branches for screenshots.
Use matching local paths in the Markdown and the `--attach` flags so GitHub CLI
replaces each path with its uploaded URL in place.

For example, in a local PR body file next to the two screenshots, include

```markdown
### Desktop · 1440 × 1000 px

| Before | After |
| --- | --- |
| ![Desktop before](./before.png) | ![Desktop after](./after.png) |
```

From that directory, run the following command with the full PR description
in `pr.md` and the repository selected.

```sh
gh pr create --body-file pr.md --attach ./before.png --attach ./after.png
```

For an existing PR, use `gh pr edit NUMBER` with the same flags. Preserve the
existing description in the body file. Verify that the images render on the PR.
See [GitHub CLI attachments](https://docs.github.com/en/github-cli/github-cli/attaching-files-with-github-cli).

For changes to reMarkable rendering, [check the synthetic exports with
rmctl](REMARKABLE-RIG.md#verify-rendering-with-rmctl) and attach the
affected views from the base and head. Describe any device checks separately.

## Before opening a PR

When the user has configured a [Linux builder](REMOTE-PREFLIGHT.md) for
the repository, prefer `scripts/remote_preflight.sh <target-branch>` on a
clean committed branch. It runs both the affected checks and the preflight,
falling back locally if the builder is unavailable. Report where the
checks ran. Keep quick checks and uncommitted work on the development machine.

To run the preflight locally, use these commands from the repository root.

```sh
python3 scripts/quality.py --pre-pr --plan
python3 scripts/quality.py --pre-pr
```

Preflight computes the changes your branch would introduce into local
`origin/main`, excluding changes already present there. If the simulated
merge conflicts, selection falls back to the branch diff from its merge base. Fetch the target branch first for an up-to-date plan. Use
`--base <target-ref>` for a different PR target and `--ci-full` to match a PR
with the `ci:full` label. The plan includes committed and uncommitted changes
and reports whether CI will select the desktop matrix. Commit the changes
before executing a preflight that packages the server. Package provenance
requires a clean checkout, and preflight uses the release packagers directly.

Use the [build prerequisites](REPOSITORY.md). For web or installed-client
checks, also install the Node test dependencies and Chromium:

```sh
npm ci --ignore-scripts --prefix server/web
cd server/web
npx playwright install chromium
```

On Linux, Playwright may need system dependencies (`npx playwright install
--with-deps chromium`). Install Xvfb and xdotool for headless installed-client
testing. The preflight uses Xvfb when it is available and no display is set.

Local preflight can reuse successful tooling, contract, web and server checks
from the latest passing `--affected` run for up to 24 hours. Staging or
committing identical files preserves eligibility. A source edit, changed
command or change to the recorded tool environment invalidates reuse.
The focused notebook check cannot satisfy the full server check. When
packaged recovery is selected, a clean rebuild repeats the recovery test
class to supply the current test classpath for the restore fixture.
The plan lists reused checks. Preflight still builds a clean distribution for
selected acceptance checks and runs them against that commit. Use
`--pre-pr --ci-full` to bypass reuse and request full coverage. GitHub Actions
always runs its selected jobs independently.

On a host where the server build takes longer than 30 minutes, use
`python3 scripts/quality.py --affected --server-timeout 7200` to allow up to
two hours for Maven verification. Keep the same tool environment for
`--pre-pr` so it can reuse the completed checks. The option also applies
when preflight runs server verification itself. Other checks keep their
usual limits. Failed or timed-out runs cannot be reused.

Preflight runs packaging/tooling tests and the selected API, server, web
and acceptance suites. It sequences the browser shards locally and runs
desktop tests for the host OS when the matrix is selected. The packaged
server is shared by the HTTP, browser and Linux installed-client checks.
Docker/PostgreSQL and Synology certification have their own fixtures in the
[container workflow](../../.github/workflows/server-containers.yml). Hosted
CI also covers the other desktop operating systems and publication jobs.

## Codex hooks

`.codex/hooks.json` resolves the scripts from the Git root, so starting Codex
in a subdirectory works. Review/trust the project hooks in Codex's hooks UI
(`/hooks` where available), then start a new session. Restart after changing
skill configuration. Repository hooks are subject to the host's managed policy;
adding the files alone does not prove that a running client loaded them.

- `SessionStart` records the initial source state and reports tool versions and
  the number of existing changes. Existing changes alone do not require work.
- `PostToolUse` compares source to that baseline. It runs read-only quick checks
  when source changes, with a five-second debounce and fingerprint deduplication.
  It inspects source rather than parsing shell commands or transcripts.
- `Stop` checks for a successful receipt covering the affected groups and current
  source. Missing/failed verification prompts one automatic continuation per turn.
  It never loops indefinitely or approves/deploys anything. If verification remains
  unavailable, the agent must state the limitation in its final response.

State is per session under ignored `target/agent-hooks/`; deleting it requires
a new session baseline. Hooks never store prompts, transcripts or environment
values. Hook errors are surfaced and require manual quality checks. The hooks
can be disabled through Codex configuration (`[features] hooks = false`). CI
independently runs quick checks and the existing tests and acceptance jobs.

## Evaluate the workflow

`evals/agent/cases.json` contains representative prompts and observable criteria,
including cases where a skill should not run. For a skill/model change, exercise
the relevant cases in disposable checkouts at the same starting revision, with
synthetic data and no release credentials. Use ordinary authorized Codex sessions
or `codex exec --json` to capture the run. Keep traces private and outside source
control; they can include sensitive tool output.

Record revision/model, selected skills, actual test results, acceptance outcomes,
unrelated changes and avoidable retries. Compare outcomes with and without the
change; repeat ambiguous cases. Test skill selection separately from successful
task execution. Human assessment is needed for intent and visual quality.
Add cases for observed failures. The Python hook/quality tests verify deterministic
behavior; they do not substitute for these agent behavior evaluations.
