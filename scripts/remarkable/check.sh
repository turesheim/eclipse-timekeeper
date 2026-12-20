#!/bin/sh
# Use an activated fixture environment and JDK 21.
set -eu
cd "$(dirname "$0")"
work=$(mktemp -d)
echo "Synthetic fixtures in $work"
python -B probe.py "$work/first"
python -B probe.py "$work/second"
javac --release 21 -d "$work" PlainText.java TextReader.java NotebookFixture.java SceneProbe.java ArchiveComparison.java
for dir in "$work/first" "$work/second"; do
    java -cp "$work" SceneProbe "$dir"
    python -B verify.py "$dir"
    java -cp "$work" ArchiveComparison "$dir/original.rmdoc" "$dir/java-1.rmdoc"
    java -cp "$work" ArchiveComparison "$dir/java-1.rmdoc" "$dir/java-2.rmdoc"
    for change in ink asset identity; do
        if java -cp "$work" ArchiveComparison "$dir/original.rmdoc" "$dir/$change.zip" 2>"$work/error"; then
            echo "Missed $change change" >&2
            exit 1
        fi
        grep -q 'java.io.IOException' "$work/error"
    done
done
diff -r "$work/first" "$work/second"
