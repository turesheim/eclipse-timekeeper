#!/usr/bin/env bash
set -euo pipefail
umask 077
# Send two committed Git refs to the private builder. No GitHub login is needed there.
# See docs/development/REMOTE-PREFLIGHT.md for the SSH alias and dependencies.
if (( $# == 1 )) && [[ $1 == --help || $1 == -h ]]; then
  echo "Usage: $0 [target-branch-or-commit]"
  echo "Run affected and pre-PR checks on dagsverk-build. The default target is origin/main."
  exit 0
fi
if (( $# > 1 )) || [[ ${1-} == -* ]]; then
  echo "Usage: $0 [target-branch-or-commit]" >&2
  exit 2
fi
cd "$(git rev-parse --show-toplevel)"
status=$(git status --porcelain)
test -z "$status" || { echo "Commit your changes first." >&2; exit 1; }
target=${1:-origin/main}
head=$(git rev-parse --verify 'HEAD^{commit}')
base=$(git rev-parse --verify --end-of-options "$target^{commit}")
test "$head" != "$base" || { echo "Choose a base different from HEAD." >&2; exit 1; }
git merge-base "$base" "$head" >/dev/null
command -v rsync >/dev/null || { echo "Install rsync on the development machine." >&2; exit 1; }
# Share these options with Git and rsync so desktop tunnels stay out of build sessions.
options=(-a -x -S none -o ClearAllForwardings=yes -o BatchMode=yes -o StrictHostKeyChecking=yes)
export GIT_SSH_COMMAND="ssh ${options[*]}"
if ! ssh -nT "${options[@]}" dagsverk-build \
    'test "$(id -un)" = dvbuild && test "$(git --git-dir="$HOME/dagsverk.git" rev-parse --is-bare-repository)" = true'; then
  echo "Check the dagsverk-build alias and run scripts/setup_linux_builder.sh before transferring commits." >&2
  exit 1
fi
mkdir -p target
out=$(mktemp -d "target/preflight-${head:0:12}-XXXXXXXX")
job=${out##*/}
echo "Run $job on dagsverk-build. Local log in $out/build.log"
git -c push.followTags=false push --atomic dagsverk-build:dagsverk.git \
  "$base:refs/heads/$job/base" "$head:refs/heads/$job/head"

ssh -T "${options[@]}" dagsverk-build \
  bash -s -- "$job" "$head" "$base" <<'CHECK' 2>&1 | tee "$out/build.log"
set -euo pipefail
umask 077
job=$1
head=$2
base=$3
root="$HOME/builds/$job"
mkdir "$root"
echo "Waiting for the builder lock"
exec 9>"$HOME/builds/preflight.lock"
flock 9
echo "Building $head against $base"
# Long temporary paths break the private Unix socket in the cloud rig tests.
export TMPDIR="$HOME/builds/tmp"
mkdir -p "$TMPDIR"
mkdir "$root/results"
git --git-dir="$HOME/dagsverk.git" worktree add --detach "$root/source" "$head"
cd "$root/source"
test "$(git rev-parse HEAD)" = "$head"
ancestor=$(git merge-base "$base" HEAD)
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
if test -x "$HOME/.local/jdk21/bin/javac"; then export JAVA_HOME="$HOME/.local/jdk21"; fi
export PATH="$HOME/.local/node24/bin:$HOME/.local/python313/bin:$HOME/.local/bin:$JAVA_HOME/bin:$PATH"
if test -x "$HOME/.local/x11/usr/bin/Xvfb"; then
  export PATH="$HOME/.local/x11/usr/bin:$PATH"
  export LD_LIBRARY_PATH="$HOME/.local/x11/usr/lib/x86_64-linux-gnu${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
fi
python3.13 -m venv "$root/venv"
source "$root/venv/bin/activate"
python3 -m pip install -r common/api/tests/requirements.txt
npm ci --ignore-scripts --prefix server/web
server/web/node_modules/.bin/playwright install chromium
python3 scripts/check_dev_environment.py tooling server contract web browser eclipse --browser chromium --https
python3 scripts/quality.py --affected --base "$ancestor" --plan
python3 scripts/quality.py --affected --base "$ancestor"
cp target/agent-quality/affected.json "$root/results/"
python3 scripts/quality.py --pre-pr --base "$base" --plan
python3 scripts/quality.py --pre-pr --base "$base"
cp target/agent-quality/pre-pr.json "$root/results/"
if test -d server/web/test-results; then
  find server/web/test-results -maxdepth 1 -type f -name '*.png' \
    -exec cp -t "$root/results" -- {} +
fi
test "$(git rev-parse HEAD)" = "$head"
status=$(git status --porcelain)
test -z "$status"
printf '%s %s\n' "$head" "$base" > "$root/results/commits"
CHECK
rsync -rt -e "$GIT_SSH_COMMAND" "dagsverk-build:builds/$job/results/" "$out/"
test "$(cat "$out/commits")" = "$head $base" || { echo "Unexpected build revisions." >&2; exit 1; }
status=$(git status --porcelain)
if test "$(git rev-parse HEAD)" != "$head" || test -n "$status" ||
   test "$(git rev-parse --verify --end-of-options "$target^{commit}")" != "$base"; then
  echo "Checkout or target changed during validation. See $out for the tested revisions." >&2
  exit 1
fi
echo "Preflight passed for $head against $base. Evidence in $out."
