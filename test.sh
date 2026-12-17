#!/usr/bin/env bash
# 周回の記録（runlog/）の回帰試験。サーバーは要らない。JUnit も使わない。
#
#   bash test.sh
#
# 先に bash build.sh を通しておくこと（build/classes を読む）。
# 出力は build/test-classes。dist/ の jar には触らない。
set -e

ROOT="$(cd "$(dirname "$0")" && pwd)"
# 依存 jar は build.sh と同じ場所から集める（Player が adventure を引くので paper-api だけでは足りない）
CP="$ROOT/build/classes"
for d in "${LIBS:-}" "$ROOT/libs" "$ROOT/../NationSystem/libs" "/opt/minecraft/libraries" \
         "${GSON_DIR:-/opt/minecraft/libraries/com/google/code/gson/gson/2.8.0}"; do
  [ -d "$d" ] || continue
  for j in "$d"/*.jar; do
    [ -e "$j" ] && CP="$CP:$j"
  done
done

[ -d "$ROOT/build/classes/dungeoncore/runlog" ] || { echo "先に bash build.sh を実行してください" >&2; exit 1; }

OUT="$ROOT/build/test-classes"
rm -rf "$OUT"
mkdir -p "$OUT"
find "$ROOT/dungeoncore/src/test/java" -name '*.java' > "$ROOT/build/test-sources.txt"
javac -nowarn -encoding UTF-8 --release 21 -cp "$CP" -d "$OUT" @"$ROOT/build/test-sources.txt"
java -cp "$OUT:$CP" dungeoncore.runlog.RunLogTests
