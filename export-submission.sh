#!/usr/bin/env bash
# Builds the application and puts the submission package together in
# exports/due-prog-3-wy4ind-project (and a zip of it next to the folder).
#
#   ./export-submission.sh               build without running the tests
#   ./export-submission.sh --with-tests  run the full test suite first
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$DIR"

NAME="due-prog-3-wy4ind-project"
OUT="$DIR/exports/$NAME"
TESTS="-DskipTests"
if [[ "${1:-}" == "--with-tests" ]]; then
  TESTS=""
fi

if ! command -v java >/dev/null 2>&1 && [[ -z "${JAVA_HOME:-}" ]]; then
  echo "[export] Java 17 or newer is needed to build. Install a JDK (e.g. Temurin 17) and try again."
  exit 1
fi

echo "[export] Building the application..."
./mvnw -q -B clean package $TESTS

echo "[export] Putting the package together in exports/$NAME ..."
rm -rf "$OUT" "$OUT.zip"
mkdir -p "$OUT/docs"

cp target/due-prog-03.jar README.md run-linux.sh run-mac.command run-windows.bat "$OUT/"
chmod +x "$OUT/run-linux.sh" "$OUT/run-mac.command"

# docs/ holds only the three submitted documents, as PDF.
for doc in Projektterv Programterv Adatbazisterv; do
  cp "documentation/pdf/$doc.pdf" "$OUT/docs/"
done
echo "[export] Added Projektterv, Programterv and Adatbazisterv (PDF) to docs/."

# The full source code of the last commit, as a plain folder next to the jar.
mkdir -p "$OUT/source"
git archive --format=tar HEAD | tar -xf - -C "$OUT/source"
chmod +x "$OUT/source/mvnw" "$OUT/source/run-linux.sh" "$OUT/source/run-mac.command" 2>/dev/null || true
# The handed-in .gitignore lists only what a build or a run leaves behind, not the local workspace.
awk '
  /^#/ { skip = ($0 ~ /^# Local planning files/ || $0 ~ /^# Deep research/) }
  skip && /^$/ { skip = 0; next }
  skip { next }
  /^# Documentation, reports, diagrams and handovers/ { print "# Local working folder, not tracked"; next }
  { print }
' "$OUT/source/.gitignore" > "$OUT/source/.gitignore.tmp"
mv "$OUT/source/.gitignore.tmp" "$OUT/source/.gitignore"
if [[ -n "$(git status --porcelain -- src pom.xml)" ]]; then
  echo "[export] NOTE: src/ or pom.xml has uncommitted changes; source/ holds the last commit only."
fi

# Files made on this computer carry no download flag; clear any copied one anyway.
if command -v xattr >/dev/null 2>&1; then
  xattr -dr com.apple.quarantine "$OUT" 2>/dev/null || true
fi

(cd "$DIR/exports" && zip -qr "$NAME.zip" "$NAME")

echo "[export] Done:"
echo "  folder: $OUT"
echo "  zip:    $OUT.zip"
