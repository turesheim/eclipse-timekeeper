#!/usr/bin/env bash
set -euo pipefail
umask 077
# Send two committed Git refs to the private builder. No GitHub login is needed there.
# See docs/development/REMOTE-PREFLIGHT.md for the SSH alias and dependencies.
if (( $# == 1 )) && [[ $1 == --help || $1 == -h ]]; then
  echo "Usage: $0 [target-branch-or-commit]"
  echo "Prefer dagsverk-build and fall back locally if unavailable. The default target is origin/main."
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
ancestor=$(git merge-base "$base" "$head")

check_checkout() {
  local status
  status=$(git status --porcelain)
  if test "$(git rev-parse HEAD)" != "$head" || test -n "$status" ||
     test "$(git rev-parse --verify --end-of-options "$target^{commit}")" != "$base"; then
    echo "Checkout or target changed during validation of $head against $base." >&2
    exit 1
  fi
}

local_preflight() {
  check_checkout
  echo "dagsverk-build unavailable. Running affected and pre-PR checks locally." >&2
  # A slower machine may need longer than the default 30 minutes for server verification.
  python3 scripts/quality.py --affected --base "$ancestor" --server-timeout 7200 --plan
  python3 scripts/quality.py --affected --base "$ancestor" --server-timeout 7200
  python3 scripts/quality.py --pre-pr --base "$base" --server-timeout 7200 --plan
  python3 scripts/quality.py --pre-pr --base "$base" --server-timeout 7200
  check_checkout
  echo "Local preflight passed for $head against $base. Reports in target/agent-quality."
  exit 0
}

# Share these options with Git and rsync so desktop tunnels stay out of build sessions.
options=(-a -x -S none -o ClearAllForwardings=yes -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=10)
transport="ssh ${options[*]}"
builder_available() {
  command -v ssh >/dev/null && command -v rsync >/dev/null &&
    ssh -nT "${options[@]}" dagsverk-build \
      'test "$(id -un)" = dvbuild && test "$(git --git-dir="$HOME/dagsverk.git" rev-parse --is-bare-repository)" = true'
}
if ! builder_available; then
  local_preflight
fi
mkdir -p target
out=$(mktemp -d "target/preflight-${head:0:12}-XXXXXXXX")
job=${out##*/}
echo "Run $job on dagsverk-build. Local log in $out/build.log"
if ! GIT_SSH_COMMAND="$transport" git -c push.followTags=false push --atomic dagsverk-build:dagsverk.git \
    "$base:refs/heads/$job/base" "$head:refs/heads/$job/head"; then
  if ! builder_available; then local_preflight; fi
  exit 1
fi

if ssh -T "${options[@]}" dagsverk-build \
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
then
  if ! rsync -rt -e "$transport" "dagsverk-build:builds/$job/results/" "$out/"; then
    if ! builder_available; then local_preflight; fi
    exit 1
  fi
else
  # SSH signals transport failure with 255. Preserve any real test or log failure.
  codes=("${PIPESTATUS[@]}")
  if [[ ${codes[0]} == 255 && ${codes[1]} == 0 ]] && ! builder_available; then local_preflight; fi
  echo "Remote preflight failed. See $out/build.log" >&2
  exit 1
fi
test "$(cat "$out/commits")" = "$head $base" || { echo "Unexpected build revisions." >&2; exit 1; }
test -s "$out/affected.json" && test -s "$out/pre-pr.json" || { echo "Missing builder reports." >&2; exit 1; }
check_checkout
# The stop hook can verify the actual report for this clean commit without
# treating another machine's tests as reusable local build inputs.
mkdir -p target/agent-quality
ln -sfn "../$job/affected.json" target/agent-quality/builder-affected.json
echo "Preflight passed for $head against $base. Evidence in $out."
