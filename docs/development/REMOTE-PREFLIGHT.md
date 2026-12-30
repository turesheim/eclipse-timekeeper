# Run pre-PR checks on a Linux builder

Use a trusted machine on a private network when local builds compete with
your other work. The development machine needs Git, Bash, OpenSSH and
`rsync`. It sends committed Git history over SSH. A separate account runs
the [same quality checks](AGENT-WORKFLOW.md#before-opening-a-pr)
in a clean worktree. Your GitHub session, local edits, vault and reMarkable
test service stay on the development machine. GitHub Actions remains the
merge gate.

## Prepare the builder

These commands target Debian 13 on x86-64. For one build at a time,
eight fast cores, 16–32 GiB of RAM and 50 GiB of free SSD space are a
reasonable starting point. Allow SSH from the development machine and
outbound HTTPS for dependencies. Tests bind to loopback. No inbound HTTP
port, graphical login, GitHub token, cloud credentials or Docker access
is necessary.

As the administrator, install [JDK 21](https://packages.debian.org/trixie/openjdk-21-jdk),
[Python 3.13](https://packages.debian.org/trixie/python3.13-venv), Xvfb and
the [Chromium dependencies](https://playwright.dev/docs/browsers#install-system-dependencies)
for the pinned Playwright release. Create the build account once.

```bash
sudo apt-get update
sudo apt-get install -y openssh-server git rsync curl ca-certificates xz-utils unzip util-linux \
  openjdk-21-jdk python3.13-venv openssl xvfb xauth xdotool libgtk-3-0t64 libxss1 \
  libxtst6 fonts-noto-color-emoji fonts-unifont libfontconfig1 libfreetype6 \
  xfonts-scalable fonts-liberation fonts-ipafont-gothic fonts-wqy-zenhei \
  fonts-tlwg-loma-otf fonts-freefont-ttf libasound2t64 libatk-bridge2.0-0t64 \
  libatk1.0-0t64 libatspi2.0-0t64 libcairo2 libcups2t64 libdbus-1-3 libdrm2 \
  libgbm1 libglib2.0-0t64 libnspr4 libnss3 libpango-1.0-0 libx11-6 libxcb1 \
  libxcomposite1 libxdamage1 libxext6 libxfixes3 libxkbcommon0 libxrandr2
sudo adduser --disabled-password --gecos '' dvbuild
sudo -u dvbuild mkdir -p -m 700 /home/dvbuild/.ssh
sudo systemctl enable --now ssh
ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub
```

Keep the displayed host fingerprint for the first connection. Leave
`dvbuild` outside the sudo and Docker groups. A build can run any code
in its checkout as this account. Send only trusted commits to this machine.

## Set up SSH

On the development machine, use a dedicated key. Skip creation if you
already have the key. The example uses an unattended key, so keep the
private file readable only by its owner. Copy only the printed public line.

```bash
umask 077
mkdir -p "$HOME/.ssh"
ssh-keygen -t ed25519 -f "$HOME/.ssh/dagsverk_build" -N '' -C dagsverk-preflight
sed 's/^/restrict /' "$HOME/.ssh/dagsverk_build.pub"
```

As the builder administrator, run the next command, paste the single
`restrict ssh-ed25519 …` line and press Enter and Ctrl-D.

```bash
sudo -u dvbuild tee -a /home/dvbuild/.ssh/authorized_keys >/dev/null
```

Run `sudo chmod 600 /home/dvbuild/.ssh/authorized_keys` on the builder.
[OpenSSH restrict](https://man.openbsd.org/sshd.8#AUTHORIZED_KEYS_FILE_FORMAT)
disables forwarding and terminal allocation. The key still permits shell
commands as the build user.

Add this block to `~/.ssh/config` on the development machine, above any
`Host *` defaults. Replace the hostname and port with those of your builder.
Git, SSH and `rsync` all use the same alias. The build opens a separate
connection so it can leave desktop sessions and their tunnels alone.

```sshconfig
Host dagsverk-build
    HostName builder.example.net
    Port 22
    User dvbuild
    IdentityFile ~/.ssh/dagsverk_build
    IdentitiesOnly yes
    ForwardAgent no
    ForwardX11 no
    ClearAllForwardings yes
    ControlPath none
    RequestTTY no
    ServerAliveInterval 30
    ServerAliveCountMax 4
```

Verify the fingerprint against the one printed by the administrator before
accepting the host key. Check that the first command prints `dvbuild` and
the second needs no input.

```bash
ssh -T -a -x -S none -o ClearAllForwardings=yes -o HostKeyAlgorithms=ssh-ed25519 dagsverk-build 'id -un'
ssh -T -a -x -S none -o ClearAllForwardings=yes -o BatchMode=yes -o StrictHostKeyChecking=yes dagsverk-build 'nproc && df -h "$HOME"'
```

## Install the user tools

Run this once on the development machine. It installs [Node.js 24](https://nodejs.org/dist/latest-v24.x/)
and [GitHub CLI](https://github.com/cli/cli/releases/tag/v2.107.0)
under the build user's home after checking their published SHA-256 sums.
The prerequisite checker inspects the CLI version without signing in.
The private bare Git repository receives only the requested refs and
their history. The first transfer can be large.

```bash
ssh -T -a -x -S none -o ClearAllForwardings=yes -o BatchMode=yes -o StrictHostKeyChecking=yes dagsverk-build bash -s <<'INSTALL'
set -euo pipefail
umask 077
test "$(id -un)" = dvbuild || { echo "Expected the dvbuild SSH account." >&2; exit 1; }
test "$(uname -m)" = x86_64 || { echo "These archives require Linux x86-64." >&2; exit 1; }
mkdir -p "$HOME/.local/bin" "$HOME/builds"
scratch=$(mktemp -d)
cd "$scratch"
node_url=https://nodejs.org/dist/latest-v24.x
curl -fsSLo node.sums "$node_url/SHASUMS256.txt"
file=$(awk '$2 ~ /^node-v24\.[0-9]+\.[0-9]+-linux-x64\.tar\.xz$/ {print $2}' node.sums)
test -n "$file"
curl -fsSLo "$file" "$node_url/$file"
awk -v name="$file" '$2 == name' node.sums | sha256sum -c -
tar -xf "$file" -C "$HOME/.local"
ln -sfn "$HOME/.local/${file%.tar.xz}" "$HOME/.local/node24"

version=2.107.0
url="https://github.com/cli/cli/releases/download/v$version"
file="gh_${version}_linux_amd64.tar.gz"
curl -fsSLo gh.sums "$url/gh_${version}_checksums.txt"
curl -fsSLo "$file" "$url/$file"
awk -v name="$file" '$2 == name' gh.sums | sha256sum -c -
tar -xzf "$file" "gh_${version}_linux_amd64/bin/gh"
install -m 755 "gh_${version}_linux_amd64/bin/gh" "$HOME/.local/bin/gh"
export PATH="$HOME/.local/node24/bin:$HOME/.local/bin:$PATH"
node --version
npm --version
gh --version
git init --quiet --bare "$HOME/dagsverk.git"
INSTALL
```

## Run a check

Save the following Bash script as `~/bin/dagsverk-preflight` on the
development machine, outside the repository. It uses [an atomic Git push](https://git-scm.com/docs/git-push)
to the private builder and [a detached worktree](https://git-scm.com/docs/git-worktree)
for each run. Builds share download caches and wait for one another.
Each run gets its own Python environment, Node dependencies and test data.
Keep the temporary path short. The Linux rig tests create Unix sockets
below it, and a long checkout path can exceed the socket path limit.

```bash
#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$(git rev-parse --show-toplevel)"
test -z "$(git status --porcelain)" || { echo "Commit your changes first." >&2; exit 1; }
head=$(git rev-parse --verify 'HEAD^{commit}')
base=$(git rev-parse --verify --end-of-options "${1:-origin/main}^{commit}")
test "$head" != "$base" || { echo "Choose a base different from HEAD." >&2; exit 1; }
mkdir -p target
out=$(mktemp -d "target/preflight-${head:0:12}-XXXXXXXX")
job=${out##*/}
echo "Run $job on dagsverk-build"
options=(-a -x -S none -o ClearAllForwardings=yes -o BatchMode=yes -o StrictHostKeyChecking=yes)
export GIT_SSH_COMMAND="ssh ${options[*]}"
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
exec 9>"$HOME/builds/preflight.lock"
flock 9
export TMPDIR="$HOME/builds/tmp"
mkdir -p "$TMPDIR"
mkdir "$root/results"
git --git-dir="$HOME/dagsverk.git" worktree add --detach "$root/source" "$head"
cd "$root/source"
test "$(git rev-parse HEAD)" = "$head"
ancestor=$(git merge-base "$base" HEAD)
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export PATH="$HOME/.local/node24/bin:$HOME/.local/bin:$JAVA_HOME/bin:$PATH"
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
test -z "$(git status --porcelain)"
printf '%s %s\n' "$head" "$base" > "$root/results/commits"
CHECK
rsync -rt -e "$GIT_SSH_COMMAND" "dagsverk-build:builds/$job/results/" "$out/"
test "$(cat "$out/commits")" = "$head $base"
test "$(git rev-parse HEAD)" = "$head"
test -z "$(git status --porcelain)"
echo "Preflight passed for $head against $base. Evidence in $out."
```

Run `git fetch origin main` in the development checkout, then
`bash ~/bin/dagsverk-preflight origin/main`. For a stacked PR, pass
the immediate parent branch instead of `origin/main`. The parent can
also be local and unpublished. Start with a small documentation change
to check connectivity, provisioning and results before moving a full build.

The command exits on failure. Inspect `build.log` in the printed
`target/preflight-…` directory and keep it private. On success, compare
the two IDs in `commits` with the intended head and base. The JSON
receipts belong to the builder. Keep them separate from local hook
receipts in `target/agent-quality`. Report where the tests ran. Only
screenshots remaining in the final browser output are copied. Run the
specific browser scenario again if you need earlier screenshots. Review
images before [attaching them to a PR](AGENT-WORKFLOW.md#pr-screenshots).

The builder retains each worktree and virtual environment for diagnosis.
Check free disk space between builds. After collecting evidence, remove
only the completed job's worktree with `git --git-dir="$HOME/dagsverk.git" worktree remove "$HOME/builds/$job/source"`
on the builder, where `job` is the exact run name printed at startup.
Archive or discard that job's remaining results and virtual environment
as needed. Keep the Maven, browser and package caches for subsequent runs.
