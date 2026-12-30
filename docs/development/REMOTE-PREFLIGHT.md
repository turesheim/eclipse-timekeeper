# Run pre-PR checks on a Linux builder

Set up one trusted machine that can check several branches in turn. The
development machine keeps your working copy, GitHub session and local
test services. The builder receives the committed history for the two
specified revisions and can run any code in that history. Use only trusted
branches and keep credentials, vaults and private exports out of Git.

## Prepare the builder

Use a private Ubuntu 24.04 or Debian 13 machine on x86-64. Eight fast
cores, 16–32 GiB of memory and 50 GiB of free SSD space are a reasonable
starting point. Allow SSH from the development machine and outbound
HTTPS for dependencies. The test servers listen on loopback. The builder
needs no inbound HTTP port, Docker access or GitHub token.

**On the development machine**, install Git, Bash, OpenSSH and `rsync`.
Run the following from the repository root. The [setup script](../../scripts/setup_linux_builder.sh)
creates an unattended Ed25519 key at `~/.ssh/dagsverk_build` or reuses
an existing pair there. Protect the private file. Copy only the printed
`restrict ssh-ed25519 …` line.

```sh
scripts/setup_linux_builder.sh --key
```

**On the builder**, an administrator installs the system packages and
creates the Linux account once. Skip the account creation if `dvbuild`
already exists. Leave the user outside the sudo and Docker groups. The
system packages include [Chromium dependencies](https://playwright.dev/docs/browsers#install-system-dependencies)
and Xvfb for headless Eclipse checks.

```sh
sudo apt-get update
sudo apt-get install -y openssh-server git rsync curl ca-certificates xz-utils unzip util-linux \
  openssl xvfb xauth xdotool libgtk-3-0t64 libxss1 \
  libxtst6 fonts-noto-color-emoji fonts-unifont libfontconfig1 libfreetype6 \
  xfonts-scalable fonts-liberation fonts-ipafont-gothic fonts-wqy-zenhei \
  fonts-tlwg-loma-otf fonts-freefont-ttf libasound2t64 libatk-bridge2.0-0t64 \
  libatk1.0-0t64 libatspi2.0-0t64 libcairo2 libcups2t64 libdbus-1-3 libdrm2 \
  libgbm1 libglib2.0-0t64 libnspr4 libnss3 libpango-1.0-0 libx11-6 libxcb1 \
  libxcomposite1 libxdamage1 libxext6 libxfixes3 libxkbcommon0 libxrandr2
sudo useradd -m -s /bin/bash dvbuild
sudo -u dvbuild mkdir -p -m 700 /home/dvbuild/.ssh
sudo systemctl enable --now ssh
ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub
```

Keep the displayed SSH host fingerprint. On the builder, run the next
command, paste the single public line and press Enter followed by Ctrl-D.

```sh
sudo -u dvbuild tee -a /home/dvbuild/.ssh/authorized_keys >/dev/null
```

Run `sudo chmod 600 /home/dvbuild/.ssh/authorized_keys` afterwards.
[OpenSSH restrict](https://man.openbsd.org/sshd.8#AUTHORIZED_KEYS_FILE_FORMAT)
disables forwarding and terminal allocation. It still allows shell
commands as the build user.

## Configure the development machine

Use the [SSH configuration in the README](../../README.md#remote-pre-pr-builds).
Set `HostName` and `Port` to the address and SSH port reachable from the
machine that runs the checks. For example, set `Port 2224` for a service on
port 2224. Keep `dagsverk-build` as the alias. Git, SSH and `rsync` use it.

Verify the host fingerprint against the builder console before accepting
the first connection. Expect `dvbuild` and then a CPU count and disk usage
with no password prompt.

```sh
ssh -T -a -x -S none -o ClearAllForwardings=yes -o HostKeyAlgorithms=ssh-ed25519 dagsverk-build 'id -un'
ssh -T -a -x -S none -o ClearAllForwardings=yes -o BatchMode=yes -o StrictHostKeyChecking=yes dagsverk-build 'nproc && df -h "$HOME"'
scripts/setup_linux_builder.sh
```

Run the installer on the development machine. It connects as `dvbuild`,
waits for running builds and prepares a private bare repository and tools
under that user's home. It leaves system Java and Python defaults alone.
On hosts without JDK 21 or Python 3.13 it installs [Temurin 21](https://adoptium.net/installation/archives/)
or [standalone CPython](https://github.com/astral-sh/python-build-standalone/releases).
It also provisions [Node.js 24](https://nodejs.org/dist/latest-v24.x/) and
[GitHub CLI](https://github.com/cli/cli/releases/tag/v2.107.0). The CLI
version check works without a login. The installer checks archive digests
before extraction. The final Xvfb check should print `1280 900`.

### Existing Ubuntu desktop

If the machine already has the desktop libraries, `xauth` and `xkbcomp`,
the builder account can unpack missing Xvfb and xdotool packages without
sudo. Run this optional step as `dvbuild` before running the installer.
Both scripts recognize these per-user paths.

```sh
set -eu
umask 077
mkdir -p "$HOME/.local/x11" "$HOME/.local/share/fonts"
cd "$(mktemp -d)"
apt-get download xvfb libxdo3 xdotool fonts-unifont
for pkg in ./*.deb; do dpkg-deb -x "$pkg" "$HOME/.local/x11"; done
cp -a "$HOME/.local/x11/usr/share/fonts/." "$HOME/.local/share/fonts/"
```

## Run and verify a build

Start with a small committed change. From a clean development checkout,
fetch the current target and run one of the examples below.

```sh
git fetch origin main
scripts/remote_preflight.sh origin/main
```

For a stacked PR, pass its immediate parent. A local branch that has
never been published works as a target.

```sh
scripts/remote_preflight.sh feature/parent
```

The [runner](../../scripts/remote_preflight.sh) uses an
[atomic push](https://git-scm.com/docs/git-push) to send the head and base.
The builder creates a [detached worktree](https://git-scm.com/docs/git-worktree),
a fresh Python environment and a clean npm install. Builds take turns
using a file lock. The first build populates the download caches. The
runner checks prerequisites, then runs the plan and the checks for both
`--affected` and `--pre-pr`. GitHub Actions remains the merge gate.

The terminal and `target/preflight-…/build.log` on the development machine
show progress. Keep the log private. On success, the same directory
contains the Git IDs in `commits`, both JSON reports and any screenshots
remaining from the final browser batch. Review images before
[attaching them to the PR](AGENT-WORKFLOW.md#pr-screenshots).
After both revisions are verified, the runner links the returned affected
report from `target/agent-quality/builder-affected.json`. The stop hook
recognizes checks covering that exact checkout. Local builds still use their
own environment and reports when deciding which checks to reuse.

## Local fallback

Use the same command when the builder is offline. The runner checks
connectivity before transferring any commits. If the builder is unavailable,
the command announces a local run and invokes both quality plans and
their checks in the current checkout. It allows up to two hours for
server verification on slower hardware. Set up the [local toolchain](REPOSITORY.md#build-and-test)
and [browser prerequisites](AGENT-WORKFLOW.md#before-opening-a-pr)
in advance. Local runs use your active environment and write reports
to `target/agent-quality`.

If the SSH connection drops during a transfer or build, the runner checks
the connection again before falling back. A remote test failure, a rejected
push to a reachable builder or a change of revision fails the command.
Check the reported location and exit status before opening a PR.

## Troubleshooting and cleanup

| Symptom | What to check |
| --- | --- |
| The command builds locally | Verify that `ssh` and `rsync` are installed, check the SSH login and run the installer once to initialize `~/dagsverk.git`. |
| SSH rejects the key | Confirm the remote user and port with `ssh -G dagsverk-build`. Authorize the key from the machine running the build. Keep the SSH directory at mode 700 and its `authorized_keys` file at 600. |
| Port forwarding or X11 warnings | Put the alias above `Host *` in the client config. Both scripts disable forwarding and connection sharing so existing desktop sessions can stay open. |
| The job waits for the builder lock | Another build or setup is using the download caches. Wait for it to finish. |
| A prerequisite or check failed | Inspect the first failing command in the log. The runner exits with a failure status. Fix the cause and run again. |
| The branch or target changed | Compare `commits` with the intended revisions. Run again on the new committed head and base. |

The builder retains each worktree for diagnosis. Check free space
periodically. Once you have collected evidence, set `job` to the exact
completed run name on the builder. Use
`git --git-dir="$HOME/dagsverk.git" worktree remove "$HOME/builds/$job/source"`
and archive or discard that job's results and virtual environment. Keep
the shared Maven, browser and package caches.
