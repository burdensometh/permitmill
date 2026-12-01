#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
out=${BUILD_DIR:-build}
if [[ ! -f $out/permitmill.jar ]]; then
    bash ./build.sh
fi
tests=$(mktemp -d "$out/.tests.XXXXXX")
trap 'rm -rf -- "$tests"' EXIT
javac --release 21 -encoding UTF-8 -Xlint:all -cp "$out/permitmill.jar" -d "$tests" src/test/java/permitmill/AuthorityTest.java
java -ea -cp "$out/permitmill.jar:$tests" permitmill.AuthorityTest
PYTHONDONTWRITEBYTECODE=1 python3 tests/http_api.py --jar "$out/permitmill.jar"
PYTHONDONTWRITEBYTECODE=1 python3 -I tests/checkpoint_recovery.py --jar "$out/permitmill.jar" \
  --output "$tests/checkpoint"
