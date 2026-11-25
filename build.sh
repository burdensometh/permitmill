#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
out=${BUILD_DIR:-build}
mkdir -p "$out"
out=$(cd "$out" && pwd)
case "$out" in
  /) echo 'refusing root build directory' >&2; exit 2 ;;
esac
classes=$(mktemp -d "$out/.classes.XXXXXX")
assembled=$(mktemp -d "$out/.jar.XXXXXX")
trap 'rm -rf -- "$classes" "$assembled"' EXIT
find src/main/java -type f -name '*.java' -print | LC_ALL=C sort > "$classes.sources"
mv "$classes.sources" "$assembled/sources"
javac --release 21 -encoding UTF-8 -Xlint:all -d "$classes" @"$assembled/sources"
jar --create --file "$assembled/permitmill.jar" --main-class permitmill.grant.cli.Main -C "$classes" .
mv -f -- "$assembled/permitmill.jar" "$out/permitmill.jar"
printf '%s\n' "$out/permitmill.jar"
