#!/usr/bin/env bash
set -euo pipefail

APP="/Applications/IntelliJ IDEA.app/Contents"
JBR="$APP/jbr/Contents/Home"
CP="$APP/lib/*:$APP/lib/modules/*:$APP/plugins/vcs-git/lib/*:$APP/plugins/platform-vcs-plugin/lib/*:$APP/plugins/platform-vcs-plugin/lib/modules/*"

ROOT="$(cd "$(dirname "$0")" && pwd)"
BUILD="$ROOT/build"
OUT="$BUILD/classes"
JAR="$BUILD/branch-composer.jar"

rm -rf "$OUT"
mkdir -p "$OUT"

find "$ROOT/src/main/java" -name "*.java" > "$BUILD/sources.txt"
"$JBR/bin/javac" --release 21 -encoding UTF-8 -cp "$CP" -d "$OUT" @"$BUILD/sources.txt"

mkdir -p "$OUT"
cp -R "$ROOT/src/main/resources/." "$OUT/"

rm -f "$JAR"
(cd "$OUT" && zip -qr "$JAR" .)

echo "built: $JAR"

if [[ "${1:-}" == "--install" ]]; then
  PLUGDIR="$HOME/Library/Application Support/JetBrains/IntelliJIdea2026.3/plugins/branch-composer/lib"
  mkdir -p "$PLUGDIR"
  cp "$JAR" "$PLUGDIR/branch-composer.jar"
  echo "installed: $PLUGDIR/branch-composer.jar"
fi