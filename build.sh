#!/usr/bin/env bash
# dungeoncore のビルド（Gradle 不使用。paper-api に対して直接コンパイルする）
#
# 使い方:
#   bash build.sh
#
# 出力:
#   dist/dungeoncore-<version>.jar   （version は src/main/resources/plugin.yml から読む）
#
# 依存 jar は次の順で探す:
#   1. 環境変数 LIBS に jar を置いたディレクトリを指定
#   2. このリポジトリ直下の libs/
#   3. ../NationSystem/libs/（同じ作業ツリーに置いてある前提）
set -e

ROOT="$(cd "$(dirname "$0")" && pwd)"
MODULE="$ROOT/dungeoncore"
SRC="$MODULE/src/main/java"
RES="$MODULE/src/main/resources"
OUT="$ROOT/build"
DIST="$ROOT/dist"

VERSION="$(grep -E '^version:' "$RES/plugin.yml" | head -1 | tr -d '\r' | awk '{print $2}')"
[ -n "$VERSION" ] || { echo "plugin.yml から version を読めませんでした" >&2; exit 1; }

# --- 依存 jar を集める -------------------------------------------------------
CP=""
add_dir() {
  [ -d "$1" ] || return 0
  for j in "$1"/*.jar; do
    [ -e "$j" ] || continue
    CP="$CP:$j"
  done
}

add_dir "${LIBS:-}"
add_dir "$ROOT/libs"
add_dir "$ROOT/../NationSystem/libs"
# guava は NationSystem/libs に無い。Material を参照すると型注釈の解決に要るので、
# 揃っているこちらも見る。
add_dir "/opt/minecraft/libraries"
# gson は周回の記録（runlog/）が使う。paper-api の依存で、実行時はサーバーが持っている。
# 本番の libraries には 2.8.0 と 2.11.0 が並び、どちらが読まれるかは読み込み順で決まる。
# 古いほうに対してコンパイルし、どちらが読まれても動くようにする。
add_dir "${GSON_DIR:-/opt/minecraft/libraries/com/google/code/gson/gson/2.8.0}"

CP="${CP#:}"
[ -n "$CP" ] || { echo "依存 jar が見つかりません。LIBS を指定してください" >&2; exit 1; }

case "$CP" in
  *paper-api*) ;;
  *) echo "paper-api が見つかりません。libs/ に置くか LIBS を指定してください" >&2; exit 1 ;;
esac

# --- コンパイル --------------------------------------------------------------
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$DIST"

echo "== version: $VERSION"
echo "== compile: $SRC"
find "$SRC" -name '*.java' > "$OUT/sources.txt"
javac -nowarn -encoding UTF-8 --release 21 -cp "$CP" -d "$OUT/classes" @"$OUT/sources.txt"

# --- パッケージング ----------------------------------------------------------
cp -r "$RES/." "$OUT/classes/"
JAR="$DIST/dungeoncore-$VERSION.jar"
rm -f "$JAR"
(cd "$OUT/classes" && jar --create --file "$JAR" .)

echo "== built: $JAR"
echo "OK"
