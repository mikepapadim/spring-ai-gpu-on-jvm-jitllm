# Sourced by bin/run.sh and bin/train-aot.sh: picks the JDK and the TornadoVM SDK, checks the models,
# and sets PLAYGROUND_JVM, the JVM arguments both use.
#
# Environment (all optional):
#   JAVA_HOME                   JDK 22+ (default: ~/.sdkman/candidates/java/25.0.2-open)
#   TORNADOVM_HOME              a TornadoVM 8.2+ SDK for JDK 22+ (default: ~/.sdkman/candidates/tornadovm/8.2.0-jdk22plus-cuda)
#   PLAYGROUND_CHAT_MODEL       chat GGUF (default: ~/Qwen3.8-27B-Q4_0.gguf)
#   PLAYGROUND_EMBEDDING_MODEL  embedding GGUF (default: ~/models/Qwen3-Embedding-0.6B-Q8_0.gguf)
#   PLAYGROUND_DEVICE_MEMORY    TornadoVM's device budget (default: 21GB)

PLAYGROUND_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
PLAYGROUND_JAR=target/agent-playground-1.0.0.jar
PLAYGROUND_AOT_DIR=target/aot

default_java=$HOME/.sdkman/candidates/java/25.0.2-open
java_feature() { "$1/bin/java" -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.specification.version = //p'; }
if [[ -z ${JAVA_HOME:-} || ! -x ${JAVA_HOME}/bin/java ]] || (( $(java_feature "$JAVA_HOME") < 22 )); then
    [[ -n ${JAVA_HOME:-} ]] && echo "(JAVA_HOME=$JAVA_HOME is older than JDK 22: using $default_java)" >&2
    export JAVA_HOME=$default_java
fi

default_tornadovm=$HOME/.sdkman/candidates/tornadovm/8.2.0-jdk22plus-cuda
if [[ -z ${TORNADOVM_HOME:-} || ! -f ${TORNADOVM_HOME}/tornado-argfile ]] \
    || ! ls "$TORNADOVM_HOME"/share/java/tornado/tornado-api-8.[2-9]*.jar >/dev/null 2>&1; then
    [[ -n ${TORNADOVM_HOME:-} ]] && echo "(TORNADOVM_HOME=$TORNADOVM_HOME is not a TornadoVM 8.2+ SDK: using $default_tornadovm)" >&2
    export TORNADOVM_HOME=$default_tornadovm
fi
if [[ ! -f $TORNADOVM_HOME/tornado-argfile ]]; then
    echo "No TornadoVM SDK at $TORNADOVM_HOME: sdk install tornadovm 8.2.0-jdk22plus-cuda" >&2
    return 1 2>/dev/null || exit 1
fi
export PATH=$JAVA_HOME/bin:$TORNADOVM_HOME/bin:$PATH

for model in "${PLAYGROUND_CHAT_MODEL:-$HOME/Qwen3.8-27B-Q4_0.gguf}" "${PLAYGROUND_EMBEDDING_MODEL:-$HOME/models/Qwen3-Embedding-0.6B-Q8_0.gguf}"; do
    if [[ ! -f $model ]]; then
        echo "Missing model $model (see the README)" >&2
        return 1 2>/dev/null || exit 1
    fi
done

PLAYGROUND_JVM=(
    @"$TORNADOVM_HOME/tornado-argfile"
    --add-modules jdk.incubator.vector,jdk.jshell
    -Duse.tornadovm=true
    -Dtornado.device.memory="${PLAYGROUND_DEVICE_MEMORY:-21GB}"
)

# Builds the jar when a source is newer than it.
playground_build() {
    if [[ ${1:-} == --rebuild || ! -f $PLAYGROUND_JAR ]] || [[ -n $(find src pom.xml -newer "$PLAYGROUND_JAR" -print -quit) ]]; then
        ./mvnw -q -B -DskipTests package
    fi
}
