#!/usr/bin/env bash
# Makes a JDK AOT cache (Project Leyden, JEP 483/514/515) for the playground, which bin/run.sh then
# starts from.
#
#   bin/train-aot.sh [--rebuild]
#
# 1. Extracts the Spring Boot jar into target/aot (the JDK caches classes from plain jars on the
#    class path, not from the jars nested in a Spring Boot jar).
# 2. Runs a training run that starts the whole app, both models on the GPU included, and exits once
#    the Spring context is refreshed (-Dspring.context.exit=onRefresh). The JDK records the classes
#    the run loaded and linked, and writes the cache, target/aot/app.aot.
#
# The GPU must be free for the training run: it loads both models, as the app does. A cache is only
# valid for the build it was trained on; bin/run.sh ignores it once the jar changes.
set -euo pipefail
cd "$(dirname "$0")/.."
source bin/env.sh

playground_build "${1:-}"
rm -rf "$PLAYGROUND_AOT_DIR"
java -Djarmode=tools -jar "$PLAYGROUND_JAR" extract --destination "$PLAYGROUND_AOT_DIR"
jar="$PLAYGROUND_AOT_DIR/$(basename "$PLAYGROUND_JAR")"

start=$(date +%s)
java "${PLAYGROUND_JVM[@]}" -XX:AOTCacheOutput="$PLAYGROUND_AOT_DIR/app.aot" \
    -Dspring.context.exit=onRefresh -Dspring.main.banner-mode=off -jar "$jar" \
    | grep -E "AOT|Started|ERROR" || true
[[ -f $PLAYGROUND_AOT_DIR/app.aot ]] || { echo "No AOT cache was written" >&2; exit 1; }
sha256sum "$PLAYGROUND_JAR" > "$PLAYGROUND_AOT_DIR/trained-on.sha256"
echo "Wrote $PLAYGROUND_AOT_DIR/app.aot ($(du -h "$PLAYGROUND_AOT_DIR/app.aot" | cut -f1)) in $(( $(date +%s) - start )) s."
echo "bin/run.sh now starts from it."
