#!/bin/sh
# Use an activated fixture environment and JDK 21.
set -eu
mode=
changes="ink asset identity"
if [ "$#" -ne 0 ]; then
    if [ "$#" -ne 2 ] || [ "$1" != --images ]; then
        echo "Usage: sh check.sh [--images path/to/pinned-rmscene.zip]" >&2
        exit 2
    fi
    revision=814a313c92d65eb8c9e13f2557a168003aa60718
    digest=8ef8e9bdeb0395c5256ee781a0bb752bb78d5d211340297775bf760ffe7d4e80
    archive=$(realpath "$2")
    echo "$digest  $archive" | sha256sum -c -
    export PYTHONPATH="$archive/rmscene-$revision/src"
    mode=--images
    changes="$changes missing binary moved"
fi
cd "$(dirname "$0")"
work=$(mktemp -d)
echo "Synthetic fixtures in $work"
javac --release 21 -d "$work" PlainText.java TextReader.java NotebookFixture.java SceneProbe.java ArchiveComparison.java
for dir in "$work/first" "$work/second"; do
    python -B probe.py "$dir" $mode
    if [ "$mode" = --images ]; then
        cp ../../server/web/tests/fixtures/banner.png "$dir/foto.png"
    fi
    java -Djava.awt.headless=true -cp "$work" SceneProbe "$dir"
    python -B verify.py "$dir"
    python -B audit.py "$dir/original.rmdoc"
    if [ "$mode" = --images ]; then
        if python -B audit.py "$dir/missing.zip" 2>"$work/missing"; then
            echo "Missed unresolved image" >&2
            exit 1
        fi
        grep -Fq 'BLOCKED' "$work/missing"
    fi
    if python -B audit.py "$dir/style.zip" >"$work/style"; then
        echo "Missed lossy style rewrite" >&2
        exit 1
    fi
    grep -Fq '1 changed type 7 record(s), -7 bytes' "$work/style"
    python -B run_probe.py "$dir/style.zip"
    if python -B run_probe.py "$dir/run.zip" 2>"$work/run"; then
        echo "Missed lossy text item rewrite" >&2
        exit 1
    fi
    grep -Fq 'BLOCKED: text run bytes changed without edits' "$work/run"
    java -cp "$work" ArchiveComparison "$dir/original.rmdoc" "$dir/java-1.rmdoc"
    java -cp "$work" ArchiveComparison "$dir/java-1.rmdoc" "$dir/java-2.rmdoc"
    for change in $changes; do
        if java -cp "$work" ArchiveComparison "$dir/original.rmdoc" "$dir/$change.zip" 2>"$work/error"; then
            echo "Missed $change change" >&2
            exit 1
        fi
        grep -q 'java.io.IOException' "$work/error"
    done
done
diff -r "$work/first" "$work/second"
