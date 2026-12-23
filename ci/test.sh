#!/usr/bin/env bash
# Usage: bash ci/test.sh in a clean checkout with JDK 21 and Docker.
set -euo pipefail
for script in run ci/*.sh; do bash -n "$script"; done
if [[ -n ${CI:-} ]]; then
  qa=$(mktemp -d)
  trap 'rm -rf -- "$qa"' EXIT
  python3 -m venv "$qa"
  source "$qa/bin/activate"
  python3 -m pip install --require-hashes -r ci/requirements.txt
  python3 -m compileall -q lab
  black --check lab
  flake8 --max-line-length=105 lab
  mypy --cache-dir=/dev/null --check-untyped-defs lab
fi
./run test
./run demo
if result=$(./run check examples/too-early.sql 2>&1); then
  echo 'A destructive bridge passed the release gate.' >&2
  exit 1
fi
grep -Fq 'expanded GET+POST v1=503/42703 v2=ok' <<<"$result"
grep -Fq 'FAIL IllegalStateException compatibility changed' <<<"$result"
echo 'Rejected early removal of amount during expansion.'
