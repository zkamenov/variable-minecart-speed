#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$PROJECT_DIR/../.." && pwd)"
SERVER_DIR="$ROOT_DIR/Servers/Paper/Server1"
PAPER_API="$SERVER_DIR/libraries/io/papermc/paper/paper-api/26.3.build.277-stable/paper-api-26.3.build.277-stable.jar"
CLASS_DIR="$PROJECT_DIR/build/classes"
JAR_PATH="$PROJECT_DIR/build/VariableMinecartSpeed.jar"
DEPENDENCY_CP="$(find "$SERVER_DIR/libraries" -type f -name '*.jar' -printf '%p:')"

if [[ ! -f "$PAPER_API" ]]; then
    printf 'Paper API jar not found: %s\n' "$PAPER_API" >&2
    exit 1
fi

rm -rf "$CLASS_DIR"
mkdir -p "$CLASS_DIR" "$SERVER_DIR/plugins"
javac --release 25 -classpath "$PAPER_API:$DEPENDENCY_CP" -d "$CLASS_DIR" \
    "$PROJECT_DIR/src/main/java/com/mcpapermods/variablespeed/VariableMinecartSpeedPlugin.java"
cp "$PROJECT_DIR/src/main/resources/plugin.yml" "$CLASS_DIR/plugin.yml"
jar --create --file "$JAR_PATH" -C "$CLASS_DIR" .
cp "$JAR_PATH" "$SERVER_DIR/plugins/VariableMinecartSpeed.jar"
printf 'Built and installed %s\n' "$SERVER_DIR/plugins/VariableMinecartSpeed.jar"
