#!/usr/bin/env bash
# Regression tests for changed-modules.sh (ADR-024). Builds a throwaway two-module git repo and
# asserts the detected modules for each kind of change. CI runs this before detecting changes.
#   .github/scripts/changed-modules-test.sh
set -euo pipefail
script="$(cd "$(dirname "$0")" && pwd)/changed-modules.sh"
repo=$(mktemp -d)
trap 'rm -rf "$repo"' EXIT
cd "$repo"
git init -q
git config user.name test
git config user.email test@example.invalid
git config core.hooksPath /dev/null

commit() { git add -A && git commit -qm "$1" && git rev-parse HEAD; }
fails=0
check() { # name base head expected-json
  local actual
  actual=$("$script" "$2" "$3")
  if [[ $actual == "modules=$4" ]]; then
    echo "ok   $1"
  else
    echo "FAIL $1: expected modules=$4, got $actual"
    fails=$((fails + 1))
  fi
}
all='["services/alpha","services/beta"]'

mkdir -p services/alpha/src services/beta/src docs .github/workflows .mvn
echo '<project/>' > pom.xml
for m in alpha beta; do
  echo '<project/>' > "services/$m/pom.xml"
  echo 'class A {}' > "services/$m/src/A.java"
done
echo 'notes' > docs/notes.md
b=$(commit init)

echo 'class A { int x; }' > services/alpha/src/A.java
h=$(commit single);                      check "one module's source"                 "$b" "$h" '["services/alpha"]'; b=$h
git mv services/alpha/src/A.java services/beta/src/Moved.java
h=$(commit move);                        check "file moved across modules (rename)"  "$b" "$h" "$all"; b=$h
echo x > "services/beta/src/messages_fr_é.properties"
h=$(commit non-ascii);                   check "non-ASCII filename"                  "$b" "$h" '["services/beta"]'; b=$h
echo x > "services/alpha/src/My \"quoted\" File.txt"
h=$(commit quote);                       check "space + double quote in filename"    "$b" "$h" '["services/alpha"]'; b=$h
echo 'more' >> docs/notes.md
h=$(commit docs);                        check "docs only"                           "$b" "$h" '[]'; b=$h
echo '<project><!-- x --></project>' > pom.xml
h=$(commit root-pom);                    check "root pom.xml"                        "$b" "$h" "$all"; b=$h
echo 'x' > .mvn/jvm.config
h=$(commit mvn);                         check ".mvn/ change"                        "$b" "$h" "$all"; b=$h
echo 'name: x' > .github/workflows/x.yml
h=$(commit ci);                          check ".github/ change"                     "$b" "$h" "$all"; b=$h
git rm -rq services/beta
h=$(commit delete-module);               check "deleted module only"                 "$b" "$h" '[]'; b=$h
check "all-zero base (new branch)" 0000000000000000000000000000000000000000 HEAD '["services/alpha"]'
check "empty base"                 ""                                       HEAD '["services/alpha"]'
check "unknown base sha"           deadbeefdeadbeefdeadbeefdeadbeefdeadbeef HEAD '["services/alpha"]'

if ((fails > 0)); then
  echo "$fails change-detection case(s) failed"
  exit 1
fi
echo "all change-detection cases passed"
