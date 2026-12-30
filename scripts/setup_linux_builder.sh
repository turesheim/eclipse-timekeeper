#!/usr/bin/env bash
# Run on the development machine. See docs/development/REMOTE-PREFLIGHT.md.
set -euo pipefail
umask 077

usage() {
  echo "Usage: $0 [--key]"
  echo "  --key   Prepare the dedicated SSH key locally and print its restricted public line."
  echo "  No arguments install the build tools as dvbuild via the dagsverk-build SSH alias."
  echo "See docs/development/REMOTE-PREFLIGHT.md for the administrator and SSH setup."
}

if (( $# > 1 )); then usage >&2; exit 2; fi
case ${1-} in
  --help|-h) usage; exit 0 ;;
  --key)
    key="$HOME/.ssh/dagsverk_build"
    mkdir -p "$HOME/.ssh"
    if [[ ! -e $key && ! -L $key && ! -e $key.pub && ! -L $key.pub ]]; then
      ssh-keygen -q -t ed25519 -f "$key" -N '' -C dagsverk-preflight
    fi
    if [[ ! -f $key || ! -f $key.pub ]]; then
      echo "Incomplete key pair at $key. Left existing files in place." >&2
      exit 1
    fi
    ssh-keygen -lf "$key.pub" >/dev/null
    read -r kind public _ < "$key.pub"
    test "$kind" = ssh-ed25519 || { echo "Expected an Ed25519 public key at $key.pub" >&2; exit 1; }
    printf 'restrict %s %s dagsverk-preflight\n' "$kind" "$public"
    exit 0 ;;
  "") ;;
  *) usage >&2; exit 2 ;;
esac

ssh -T -a -x -S none -o ClearAllForwardings=yes -o BatchMode=yes -o StrictHostKeyChecking=yes dagsverk-build bash -s <<'INSTALL'
set -euo pipefail
umask 077
test "$(id -un)" = dvbuild || { echo "Expected the dvbuild SSH account." >&2; exit 1; }
test "$(uname -sm)" = "Linux x86_64" || { echo "These archives require Linux x86-64." >&2; exit 1; }
mkdir -p "$HOME/.local/bin" "$HOME/builds/tmp"
echo "Waiting for any running preflight to finish"
exec 9>"$HOME/builds/preflight.lock"
flock 9
scratch=$(mktemp -d "$HOME/builds/tmp/install.XXXXXXXX")
trap 'rm -rf -- "$scratch"' EXIT
cd "$scratch"

# Ubuntu 24.04 may have a different system JDK and Python minor version.
install_archive() {
  local directory=$1 digest=$2 url=$3
  test ! -e "$HOME/.local/$directory"
  curl -fsSL --retry 3 -o "$directory.tar.gz" "$url"
  printf '%s  %s\n' "$digest" "$directory.tar.gz" | sha256sum -c -
  mkdir "$directory"
  tar -xzf "$directory.tar.gz" --strip-components=1 -C "$directory"
  mv "$directory" "$HOME/.local/"
}

if ! test -x /usr/lib/jvm/java-21-openjdk-amd64/bin/javac && ! test -x "$HOME/.local/jdk21/bin/javac"; then
  install_archive jdk21 bb8a93f9ae6e7a693b2b721e85dbeff26ae1a77447985a8d7afcdd9c7cf6222e \
    'https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/OpenJDK21U-jdk_x64_linux_hotspot_21.0.13.1_2.tar.gz'
fi
if ! python3.13 -c 'import ensurepip, venv' 2>/dev/null && ! test -x "$HOME/.local/python313/bin/python3.13"; then
  install_archive python313 f047c0214cc4e037b2189b0d48be9e499bb51d8342fe981d4584b2e1414f9740 \
    'https://github.com/astral-sh/python-build-standalone/releases/download/20261215/cpython-3.13.18%2B20261215-x86_64-unknown-linux-gnu-install_only.tar.gz'
fi

if ! test -x "$HOME/.local/node24/bin/node"; then
  node_url=https://nodejs.org/dist/latest-v24.x
  curl -fsSL --retry 3 -o node.sums "$node_url/SHASUMS256.txt"
  file=$(awk '$2 ~ /^node-v24\.[0-9]+\.[0-9]+-linux-x64\.tar\.xz$/ {print $2}' node.sums)
  test -n "$file"
  curl -fsSL --retry 3 -o "$file" "$node_url/$file"
  awk -v name="$file" '$2 == name' node.sums | sha256sum -c -
  tar -xf "$file" -C "$HOME/.local"
  ln -sfn "$HOME/.local/${file%.tar.xz}" "$HOME/.local/node24"
fi

if ! test -x "$HOME/.local/bin/gh"; then
  version=2.107.0
  url="https://github.com/cli/cli/releases/download/v$version"
  file="gh_${version}_linux_amd64.tar.gz"
  curl -fsSL --retry 3 -o gh.sums "$url/gh_${version}_checksums.txt"
  curl -fsSL --retry 3 -o "$file" "$url/$file"
  awk -v name="$file" '$2 == name' gh.sums | sha256sum -c -
  tar -xzf "$file" "gh_${version}_linux_amd64/bin/gh"
  install -m 755 "gh_${version}_linux_amd64/bin/gh" "$HOME/.local/bin/gh"
fi

if ! test -e "$HOME/dagsverk.git"; then git init --quiet --bare "$HOME/dagsverk.git"; fi
test "$(git --git-dir="$HOME/dagsverk.git" rev-parse --is-bare-repository)" = true
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
if test -x "$HOME/.local/jdk21/bin/javac"; then export JAVA_HOME="$HOME/.local/jdk21"; fi
export PATH="$HOME/.local/node24/bin:$HOME/.local/python313/bin:$HOME/.local/bin:$JAVA_HOME/bin:$PATH"
if test -x "$HOME/.local/x11/usr/bin/Xvfb"; then
  export PATH="$HOME/.local/x11/usr/bin:$PATH"
  export LD_LIBRARY_PATH="$HOME/.local/x11/usr/lib/x86_64-linux-gnu${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
fi
javac -version
python3.13 --version
node --version
gh --version
xvfb-run --auto-servernum --server-args="-screen 0 1280x900x24" xdotool getdisplaygeometry
INSTALL
