#!/usr/bin/env bash
# Builds the playground if needed and runs it on the GPU: one JVM, started with TornadoVM's argfile,
# runs Spring Boot, the agents, both language models and the vector store.
#
#   bin/run.sh [--rebuild] [extra JVM or Spring arguments]
#
# With a JDK AOT cache from bin/train-aot.sh trained on this build, it starts from the cache
# (PLAYGROUND_AOT=0 to start without it). Settings: see bin/env.sh and the README.
set -euo pipefail
cd "$(dirname "$0")/.."
source bin/env.sh

rebuild=
if [[ ${1:-} == --rebuild ]]; then
    rebuild=--rebuild
    shift
fi
playground_build $rebuild

# The cache is valid only for the jar it was trained on: train-aot.sh records the jar's checksum.
if [[ ${PLAYGROUND_AOT:-1} != 0 && -f $PLAYGROUND_AOT_DIR/app.aot ]] \
    && sha256sum --status -c "$PLAYGROUND_AOT_DIR/trained-on.sha256" 2>/dev/null; then
    exec java "${PLAYGROUND_JVM[@]}" -XX:AOTCache="$PLAYGROUND_AOT_DIR/app.aot" "$@" \
        -jar "$PLAYGROUND_AOT_DIR/$(basename "$PLAYGROUND_JAR")"
fi
if [[ -f $PLAYGROUND_AOT_DIR/app.aot ]]; then
    echo "(the AOT cache was trained on another build, or PLAYGROUND_AOT=0: starting without it; bin/train-aot.sh makes a new one)" >&2
fi
exec java "${PLAYGROUND_JVM[@]}" "$@" -jar "$PLAYGROUND_JAR"
