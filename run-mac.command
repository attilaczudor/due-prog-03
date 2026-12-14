#!/usr/bin/env bash
set -euo pipefail

# ReWear WMS (due-prog-03) launcher for macOS and Linux (run-mac.command and run-linux.sh are the same script).
#
# First run on a new computer:
#   1. Finds Java 17 or newer. If there is none, downloads a portable Temurin JDK 17 into ./.runtime/jdk-17
#      (nothing is installed system-wide).
#   2. Looks for due-prog-03.jar next to this script. If it is missing, or older than the source code next to
#      it, builds it first with the bundled Maven wrapper (from the project itself, or from the source/ folder
#      of an export folder) and puts it next to this script.
#   3. Starts the application.
# Later runs reuse what the first run set up.

DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$DIR"

APP="due-prog-03"
OS="$(uname -s)"
RUNTIME="$DIR/.runtime"

say() { echo "[ReWear WMS] $*"; }
fail() {
  say "$*"
  if [[ "$OS" == "Darwin" ]]; then read -r -p "Press Enter to close this window..." _ || true; fi
  exit 1
}

# Follows symbolic links without relying on readlink -f (missing on older macOS).
resolve() {
  local p="$1" t
  while [[ -L "$p" ]]; do
    t="$(readlink "$p")"
    case "$t" in /*) p="$t" ;; *) p="$(dirname "$p")/$t" ;; esac
  done
  echo "$p"
}

java_major() {
  "$1" -version 2>&1 | awk -F '"' '/version/ {v=$2; split(v, a, "."); m=(a[1]=="1" ? a[2] : a[1]); sub(/[^0-9].*/, "", m); print m; exit}'
}

portable_home() {
  if [[ "$OS" == "Darwin" ]]; then echo "$RUNTIME/jdk-17/Contents/Home"; else echo "$RUNTIME/jdk-17"; fi
}

# Possible Java homes, best first, one per line.
java_homes() {
  [[ -n "${JAVA_HOME:-}" ]] && echo "$JAVA_HOME"
  portable_home
  if [[ "$OS" == "Darwin" ]]; then
    /usr/libexec/java_home -v 17+ 2>/dev/null || true
  fi
  local j
  j="$(command -v java 2>/dev/null || true)"
  # On macOS /usr/bin/java is only a stub that opens an install dialog when no JDK exists; java_home covers it.
  if [[ -n "$j" && ! ( "$OS" == "Darwin" && "$j" == "/usr/bin/java" ) ]]; then
    j="$(resolve "$j")"
    dirname "$(dirname "$j")"
  fi
}

# A JDK (with javac) of version 17+, needed to build.
find_jdk() {
  local h
  while IFS= read -r h; do
    [[ -z "$h" ]] && continue
    if [[ -x "$h/bin/java" && -x "$h/bin/javac" && "$(java_major "$h/bin/java")" -ge 17 ]] 2>/dev/null; then
      echo "$h"; return 0
    fi
  done < <(java_homes)
  return 1
}

# Any Java 17+ (a JRE is enough), needed to run.
find_java() {
  local h
  while IFS= read -r h; do
    [[ -z "$h" ]] && continue
    if [[ -x "$h/bin/java" && "$(java_major "$h/bin/java")" -ge 17 ]] 2>/dev/null; then
      echo "$h/bin/java"; return 0
    fi
  done < <(java_homes)
  return 1
}

download_jdk() {
  local arch os_name url tgz
  case "$(uname -m)" in
    arm64|aarch64) arch="aarch64" ;;
    *) arch="x64" ;;
  esac
  if [[ "$OS" == "Darwin" ]]; then os_name="mac"; else os_name="linux"; fi
  command -v curl >/dev/null 2>&1 || fail "Java 17 is missing and curl is not available to download it. Install Java 17 or newer."
  url="https://api.adoptium.net/v3/binary/latest/17/ga/${os_name}/${arch}/jdk/hotspot/normal/eclipse"
  say "Java 17+ not found. Downloading a portable Temurin JDK 17 ($os_name, $arch) into .runtime/ ..."
  mkdir -p "$RUNTIME"
  tgz="$RUNTIME/temurin17.tar.gz"
  curl -fL --progress-bar "$url" -o "$tgz" || fail "Could not download Java 17. Check the internet connection, or install Java 17 or newer."
  rm -rf "$RUNTIME/jdk-17"
  mkdir -p "$RUNTIME/jdk-17"
  tar -xzf "$tgz" -C "$RUNTIME/jdk-17" --strip-components=1
  rm -f "$tgz"
  [[ -x "$(portable_home)/bin/javac" ]] || fail "The downloaded Java could not be unpacked."
}

need_jdk() {
  JDK_HOME="$(find_jdk || true)"
  if [[ -z "$JDK_HOME" ]]; then
    download_jdk
    JDK_HOME="$(portable_home)"
  fi
}

# The jar always lives next to this script. The source is this folder (the project), or the source/ folder
# (or the older source zip) of an export folder.
JAR_PATH="$DIR/$APP.jar"
SRC=""
if [[ -f "$DIR/pom.xml" && -f "$DIR/mvnw" ]]; then
  SRC="$DIR"
fi

NEEDS_BUILD=0
if [[ ! -f "$JAR_PATH" ]]; then
  say "No $APP.jar next to this script: it is built first, then started."
  NEEDS_BUILD=1
elif [[ -n "$SRC" && -n "$(find "$SRC/src" "$SRC/pom.xml" -newer "$JAR_PATH" -type f -print 2>/dev/null | head -n 1)" ]]; then
  say "The source code changed since the last build."
  NEEDS_BUILD=1
fi

JDK_HOME=""
say "[1/3] Looking for Java 17 or newer..."
if [[ "$NEEDS_BUILD" == 1 ]]; then
  need_jdk
  if [[ -z "$SRC" ]]; then
    # Build from a copy, so the source/ folder of an export stays as it was handed in.
    rm -rf "$RUNTIME/source"
    mkdir -p "$RUNTIME/source"
    if [[ -f "$DIR/source/pom.xml" ]]; then
      say "Copying the source code from source/ ..."
      cp -R "$DIR/source" "$RUNTIME/source/$APP-source"
    elif [[ -f "$DIR/$APP-source.zip" ]]; then
      say "Unpacking $APP-source.zip ..."
      (cd "$RUNTIME/source" && "$JDK_HOME/bin/jar" xf "$DIR/$APP-source.zip")
    else
      fail "$APP.jar is missing and there is no source code (source/ or $APP-source.zip) to build it from."
    fi
    SRC="$RUNTIME/source/$APP-source"
    [[ -f "$SRC/pom.xml" ]] || fail "The source code does not hold the project (no pom.xml)."
  fi
  say "[2/3] Building $APP.jar (the first build downloads Maven and the libraries; a few minutes)..."
  (cd "$SRC" && JAVA_HOME="$JDK_HOME" sh ./mvnw -q -B -DskipTests package) \
    || fail "The build failed. See the messages above; an internet connection is needed the first time."
  cp "$SRC/target/$APP.jar" "$JAR_PATH"
  say "      Built $JAR_PATH"
  JAVA_BIN="$JDK_HOME/bin/java"
else
  say "[2/3] Using $APP.jar next to this script."
  JAVA_BIN="$(find_java || true)"
  if [[ -z "$JAVA_BIN" ]]; then
    need_jdk
    JAVA_BIN="$JDK_HOME/bin/java"
  fi
fi

say "[3/3] Starting ReWear WMS with $JAVA_BIN ..."
exec "$JAVA_BIN" -jar "$JAR_PATH"
