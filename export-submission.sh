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

echo "[export] Generating the API documentation (Javadoc)..."
JAVADOC_OK=1
./mvnw -q -B org.apache.maven.plugins:maven-javadoc-plugin:3.11.2:javadoc \
  -Ddoclint=none -Dshow=private -Dquiet=true -Ddocencoding=UTF-8 -Dcharset=UTF-8 \
  "-Dwindowtitle=ReWear WMS (due-prog-03)" "-Ddoctitle=ReWear WMS (due-prog-03) - API" \
  >/dev/null 2>&1 || JAVADOC_OK=0

echo "[export] Putting the package together in exports/$NAME ..."
rm -rf "$OUT" "$OUT.zip"
mkdir -p "$OUT/docs"

cp target/due-prog-03.jar README.md run-linux.sh run-mac.command run-windows.bat \
   packaging/SUBMISSION.txt packaging/HOW-TO-OPEN-ON-MAC.txt "$OUT/"
chmod +x "$OUT/run-linux.sh" "$OUT/run-mac.command"

# The submitted documents are tracked in documentation/; local extras in docs/_assignment come along too,
# but the tracked versions win where both have a file.
mkdir -p "$OUT/docs/assignment"
if [[ -d docs/_assignment ]]; then
  cp -R docs/_assignment/. "$OUT/docs/assignment/"
  echo "[export] Added docs/_assignment."
fi
cp -R documentation/. "$OUT/docs/assignment/"
echo "[export] Added the project documents from documentation/ as docs/assignment."
if [[ -f graphify-out/GRAPH_REPORT.md ]]; then
  mkdir -p "$OUT/docs/graphify"
  cp graphify-out/GRAPH_REPORT.md "$OUT/docs/graphify/"
  [[ -f graphify-out/graph.html ]] && cp graphify-out/graph.html "$OUT/docs/graphify/"
  echo "[export] Added the graphify code graph as docs/graphify."
fi
for extra in adr reports Project-Background.md; do
  if [[ -e "docs/$extra" ]]; then
    cp -R "docs/$extra" "$OUT/docs/$extra"
    echo "[export] Added docs/$extra."
  fi
done

if [[ "$JAVADOC_OK" == 1 && -d target/reports/apidocs ]]; then
  cp -R target/reports/apidocs "$OUT/docs/javadoc"
else
  echo "[export] WARNING: Javadoc could not be generated (it needs internet the first time); skipped."
fi

# The full source code of the last commit, as a plain folder next to the jar.
mkdir -p "$OUT/source"
git archive --format=tar HEAD | tar -xf - -C "$OUT/source"
chmod +x "$OUT/source/mvnw" "$OUT/source/run-linux.sh" "$OUT/source/run-mac.command" 2>/dev/null || true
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
