---
name: dagsverk-change
description: Implement a feature or fix a defect in Dagsverk with observable acceptance criteria and verification. Use for code changes and pull request creation in this repository; use dagsverk-review for a review-only request.
---

# Dagsverk changes

Read the root `AGENTS.md` and the relevant component guide. Use
`docs/architecture/README.md` for boundaries and
`docs/development/AGENT-WORKFLOW.md` for quality commands and task examples.
Paths in this skill are relative to the repository root.

- Check the relevant [local prerequisites](../../../docs/development/REPOSITORY.md#check-prerequisites)
  before verification. Report missing tools and continue independent checks.
- Identify the user's desired behavior, affected users/clients and observable
  success conditions. For a defect, reproduce it or explain what evidence is
  available. For larger tasks, record a concise plan in the conversation.
  Do not create planning files or request approval for routine choices.
- Inspect existing implementation, tests and local changes before editing.
  Separate current requirements from dated reports in `docs/verification/`.
- Use `dagsverk-backend`, `dagsverk-web` or `dagsverk-eclipse` where applicable.
  Preserve technical identifiers during the Dagsverk naming transition.
- Implement the smallest coherent change. Cover meaningful changed behavior
  and regressions; reuse existing acceptance fixtures and synthetic accounts.
- Add a `Co-authored-by: Agent Name <agent-email>` trailer after a blank line
  in each new commit the AI agent contributes to. Use the agent's configured
  or documented attribution identity. For Codex, default to
  `Co-authored-by: Codex <noreply@openai.com>`. Preserve existing co-authors
  and keep the trailer in any squash commit message you prepare.
- Verify the attribution in the commit messages before opening a PR, including
  drafts.
- Every PR that affects the UI must include screenshots in its description.
  Capture images locally and attach them directly with `gh pr create --attach`
  or `gh pr edit --attach`. Keep screenshots out of Git and do not create
  review branches for them. Follow the [attachment workflow](../../../docs/development/AGENT-WORKFLOW.md#pr-screenshots).
  For each affected client, capture comparable views or states from the PR
  base and proposed change using the same synthetic data and display settings.
  Embed them side by side with **Before** on the left and **After** on the right.
  For a new feature with no comparable prior view or state, embed a labeled
  screenshot of the new UI. If evidence cannot be captured or attached, report
  what is missing and why.
- Run `python3 scripts/quality.py --affected --plan`, then the selected checks.
  Add scenario checks appropriate to the behavior. A test command appearing
  in a plan or a successful syntax check does not establish acceptance.
- Before opening a PR, run `python3 scripts/quality.py --pre-pr --plan` and
  then `python3 scripts/quality.py --pre-pr` on the committed branch. The plan
  uses the effective diff against local `origin/main`. Use `--base <target-ref>`
  for another target and `--ci-full` when the PR carries that label. See the
  [preflight guide](../../../docs/development/AGENT-WORKFLOW.md#before-opening-a-pr)
  for prerequisites and coverage. Report checks blocked by the local environment.
- Review the final diff against each acceptance criterion and the agreed scope.
  Report the resulting behavior, executed checks and any remaining uncertainty.
  Preserve the user's authorization boundaries throughout.
