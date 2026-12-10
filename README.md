# Spring AI agents on a GPU, in the JVM

**An agent playground for Spring AI 2.1, on a local GPU, with no Python and no cloud API.** A router
sends each message to one of three agents. The **JVM Doctor** examines the JVM it runs in; the
**Code Reviewer** compiles and runs Java; the **JEP Librarian** answers from the JDK Enhancement
Proposals. One Java process runs the Spring Boot app, the agents, a 27B chat model and an embedding
model on the GPU ([jitLLM](https://github.com/beehive-lab/jitllm) on
[TornadoVM](https://github.com/beehive-lab/TornadoVM)), and the vector store.

![The playground: the router's choice, tool search, a paused tool call approved by the user, the answer, JEP sources, and the GPU at work](docs/playground.png)

The answers are the model's own: a 27B model on one GPU is good, and still gets a detail wrong now
and then.

The page shows each turn as it happens: which agent the router chose and why, the tools the agent
searched for and called (with arguments, results and timings), the calls it wants to make that need
your approval, the JEP passages retrieval found, and the GPU working (busy %, power, memory, tokens
per second).

## What it shows of Spring AI 2.1

| Feature | Where | What you see |
|---|---|---|
| **Structured output** | [`Router`](src/main/java/demo/playground/agents/Router.java) | The local model routes each message by answering with a Java record, `Route(AgentKind agent, String reason)`. |
| **Tool search** | JVM Doctor, [`AgentsConfiguration`](src/main/java/demo/playground/agents/AgentsConfiguration.java) | `ToolSearchToolCallingAdvisor` with a Lucene index: the model starts with only `toolSearchTool`, asks for "detect deadlock thread dump", and gets the four tools that match out of a dozen. |
| **Tool call confirmation** | [`JvmTools`](src/main/java/demo/playground/tools/JvmTools.java), [`CodeTools`](src/main/java/demo/playground/tools/CodeTools.java), [`TurnService`](src/main/java/demo/playground/agents/TurnService.java) | `@Tool(requiresConfirmation = true)` on the tools that change something (a JFR recording, a demo deadlock, memory pressure, running code). The turn pauses, the page asks, and the turn resumes with your decisions, statelessly. |
| **Tool call limits** | [`application.properties`](src/main/resources/application.properties) | `spring.ai.tools.limits.*`: no more than 3 `runJava` or one JFR recording per call, 16 tool calls in all. |
| **Tool calling** | all `@Tool` methods | The platform MXBeans and JFR for the Doctor; `javax.tools` and JShell for the Reviewer. |
| **Retrieval-augmented generation** | JEP Librarian | `RetrievalAugmentationAdvisor` over a `SimpleVectorStore` of 4,048 JEP passages (JDK 17–26), embedded on the GPU by Qwen3-Embedding through jitLLM's `EmbeddingSession`, wrapped as a Spring AI `EmbeddingModel` ([`JitLlmEmbeddingModel`](src/main/java/demo/playground/library/JitLlmEmbeddingModel.java)). |
| **Session memory** | every agent | `SessionAdvisors` with an in-memory `SessionRepository` and window compaction; each agent keeps its own session per conversation. |
| **Reasoning as `ReasoningPart`** | the page | With `PLAYGROUND_THINKING=default`, the model's thinking streams in its own chunks, apart from the answer. |
| **MCP server** | [`JvmTools`](src/main/java/demo/playground/tools/JvmTools.java), [`LibrarianMcpTool`](src/main/java/demo/playground/web/LibrarianMcpTool.java) | `@McpTool` methods over Streamable HTTP: the read-only JVM tools, `compile_java`, and `ask_jep_librarian`, which puts the local model at the disposal of Claude Code or an IDE. |
| **Observations** | [`ToolCallEvents`](src/main/java/demo/playground/telemetry/ToolCallEvents.java) | One Micrometer `ObservationHandler` sees every tool call, the advisor's `toolSearchTool` and MCP calls included, and streams it to the page. |

And from Spring Boot 4.2: virtual threads, server-sent events from Spring MVC, Actuator
(`/actuator/metrics` includes Spring AI's `gen_ai.*` metrics).

## Stack

| | Version | |
|---|---|---|
| JDK | 25 | Vector API, FFM |
| [Spring Boot](https://spring.io/projects/spring-boot) | 4.2.0 | |
| [Spring AI](https://spring.io/projects/spring-ai) | 2.1.0 | ChatClient, advisors, tool search, sessions, RAG, MCP |
| [jitLLM](https://github.com/beehive-lab/jitllm) | 3.1.1 | GGUF inference in Java; its [Spring AI starter](https://github.com/beehive-lab/jitllm/tree/main/spring-ai) provides the `ChatModel` |
| [TornadoVM](https://github.com/beehive-lab/TornadoVM) | 8.2.0 (CUDA SDK for JDK 22+) | runs jitLLM's kernels on the GPU |
| Chat model | [Qwen3.8-27B](https://huggingface.co/unsloth/Qwen3.8-27B-GGUF), Q4_0 | about 16 GB on the GPU |
| Embedding model | [Qwen3-Embedding-0.6B](https://huggingface.co/Qwen/Qwen3-Embedding-0.6B-GGUF), Q8_0 | under 1 GB |

Every dependency is a release on Maven Central.

## Quick start

On Linux with an NVIDIA GPU of 24 GB (RTX 4090 or larger), JDK 25 and the TornadoVM 8.2.0 SDK:

```bash
sdk install java 25.0.2-open
sdk install tornadovm 8.2.0-jdk22plus-cuda

# the models, once (16 GB and 0.6 GB)
curl -L -o ~/Qwen3.8-27B-Q4_0.gguf https://huggingface.co/unsloth/Qwen3.8-27B-GGUF/resolve/main/Qwen3.8-27B-Q4_0.gguf
mkdir -p ~/models && curl -L -o ~/models/Qwen3-Embedding-0.6B-Q8_0.gguf \
  https://huggingface.co/Qwen/Qwen3-Embedding-0.6B-GGUF/resolve/main/Qwen3-Embedding-0.6B-Q8_0.gguf

bin/run.sh          # builds the app if needed, then runs it: http://localhost:8080
```

`bin/run.sh` starts one JVM with TornadoVM's argfile (`java @$TORNADOVM_HOME/tornado-argfile -jar …`).
The app starts in about 2 seconds and warms the model up on the GPU in the background (about 12 s,
or the first question would pay for it).

The first start also builds the JEP library: it fetches the JEPs of JDK 17 to 26 from openjdk.org
(130 pages, politely, cached in `data/pages`) and embeds 4,048 passages on the GPU (29 s). It saves
them to `data/jeps.json`, which later starts load in a moment. The other agents work meanwhile.

### Faster start-up with a JDK AOT cache

JDK 25's AOT cache (Project Leyden, [JEP 483](https://openjdk.org/jeps/483),
[514](https://openjdk.org/jeps/514), [515](https://openjdk.org/jeps/515)) works with the playground,
GPU models and all:

```bash
bin/train-aot.sh    # once per build: about 5 s, with the GPU free (it loads both models)
bin/run.sh          # starts from the cache when it was trained on this build
```

`bin/train-aot.sh` extracts the Spring Boot jar into `target/aot` (the JDK caches classes from plain
jars on the class path, not from jars nested in a Spring Boot jar), then runs a training run that
starts the whole app, both models on the GPU included, and exits once the Spring context is refreshed
(`-Dspring.context.exit=onRefresh`). The JDK writes the classes it loaded and linked to
`target/aot/app.aot` (67 MB) and records the jar's checksum.

`bin/run.sh` then starts from the cache, `-XX:AOTCache=target/aot/app.aot`, as long as the jar is
the one it was trained on. After a rebuild it starts without the cache and says so: train again.
`PLAYGROUND_AOT=0` starts without it.

| RTX 4090, JDK 25.0.2 | Spring's "Started in" | process |
|---|---|---|
| without the cache | 1.97 s | 2.13 s |
| with the cache | 1.51 s | 1.65 s |

About a quarter faster, every start. The JDK opens and maps the cache, but leaves two of its
optimisations off, the archived module graph and AOT-linked classes, because TornadoVM's argfile puts
the SDK on the module path. Warming the model up on the GPU (about 12 s, in the background) is not
affected: that is TornadoVM compiling the model's kernels for the GPU, not the JVM starting.

### Settings

| Variable | Default | |
|---|---|---|
| `PLAYGROUND_CHAT_MODEL` | `~/Qwen3.8-27B-Q4_0.gguf` | the chat GGUF |
| `PLAYGROUND_EMBEDDING_MODEL` | `~/models/Qwen3-Embedding-0.6B-Q8_0.gguf` | the embedding GGUF |
| `PLAYGROUND_THINKING` | `disabled` | `default` lets the model reason first; the page streams it |
| `PLAYGROUND_CONTEXT` | `12288` | context length, in tokens |
| `PLAYGROUND_MAX_TOKENS` | `4096` | per answer |
| `PLAYGROUND_DEVICE_MEMORY` | `21GB` | TornadoVM's device memory budget |
| `PLAYGROUND_ON_GPU` | `true` | `false` runs both models on the CPU, slowly |
| `PLAYGROUND_AOT` | `1` | `0` starts without the AOT cache from `bin/train-aot.sh` |
| `JAVA_HOME`, `TORNADOVM_HOME` | JDK 25, the 8.2.0 SDK under `~/.sdkman` | used when they are JDK 22+ and an 8.2+ SDK |

On a 12 GB GPU, `PLAYGROUND_CHAT_MODEL=~/models/Qwen3-4B-Q8_0.gguf` (from
[Qwen/Qwen3-4B-GGUF](https://huggingface.co/Qwen/Qwen3-4B-GGUF)) and `PLAYGROUND_DEVICE_MEMORY=10GB`
run the same app; a 4B model calls tools less reliably.

## Things to try

- **"Create a demo deadlock, then find it and tell me which threads and locks are involved."** The
  Doctor searches its tools, asks you before it starts two threads that deadlock, then finds them
  with the `ThreadMXBean`, names the locks, and says how to fix it.
- **"Record this JVM with JFR for 5 seconds and tell me where the time goes."** A real Flight
  Recorder recording of the JVM that is running the models, after you allow it.
- **Paste Java code and ask for a review.** The Reviewer compiles it with `javac` and quotes the
  diagnostics; it runs code in JShell (in a JVM of its own) only after you allow it.
- **"How do I call a C function without JNI in JDK 25?"** The Librarian finds the FFM API JEPs and
  answers from the final one (JEP 454, JDK 22), with the sources on the page.
- **Ask a follow-up.** "And why?" stays with the previous agent, which remembers the conversation.

## MCP

The app is also an MCP server, at `http://localhost:8080/mcp` (Streamable HTTP). For Claude Code:

```bash
claude mcp add --transport http jvm-agents http://localhost:8080/mcp
```

| Tool | |
|---|---|
| `ask_jep_librarian` | asks the JEP Librarian, on the local GPU; the turn shows on the page as it runs |
| `jvm_runtime`, `jvm_memory`, `jvm_gc`, `jvm_threads`, `jvm_deadlocks` | the Doctor's read-only instruments |
| `compile_java` | javac's diagnostics for a compilation unit |

The tools that change the JVM are not published over MCP: they need someone to confirm them on the page.

## How it fits together

```mermaid
flowchart LR
  B["Browser"] -- "POST /api/turns<br/>GET /api/events (SSE)" --> T
  M["MCP client<br/>(Claude Code, IDE)"] -- "/mcp" --> X["@McpTool methods"]
  subgraph JVM["One Java process: JDK 25, Spring Boot 4.2, Spring AI 2.1"]
    T["TurnService<br/>one turn at a time"] --> R["Router<br/>entity(Route.class)"]
    T --> D["JVM Doctor<br/>tool search + confirmation"]
    T --> C["Code Reviewer<br/>javac, JShell"]
    T --> L["JEP Librarian<br/>RetrievalAugmentationAdvisor"]
    X --> T
    L --> V["SimpleVectorStore<br/>4,048 JEP passages"]
    V --> E["JitLlmEmbeddingModel<br/>Qwen3-Embedding-0.6B"]
    R & D & C & L --> CM["JitLlmChatModel<br/>Qwen3.8-27B"]
    O["ToolCallEvents<br/>ObservationHandler"] -.-> T
  end
  CM & E --> GPU[("One NVIDIA GPU<br/>TornadoVM 8.2 CUDA")]
```

Notes from building it:

- **One turn at a time.** The model answers one request at a time on the GPU, so turns run on one
  thread. That also makes "the current turn" exact for the observation handler and the retrieval
  hook, whichever thread they run on.
- **Resuming a paused turn with tool search and session memory.** The tool search advisor finds the
  tools it disclosed earlier by reading its own `toolSearchTool` results in the prompt. The session
  advisor adds the history later in the chain, so a resumed turn sends the turn so far (from the
  session, `getActiveMessages`) with the tool results at the end. The session advisor prepends only
  what came before it and stores only the tool results.
- **Reasoning off by default.** In tool loops Qwen 3 can reason for thousands of tokens per round
  and run out of budget before it answers. Without a reasoning phase the agents route in 3 s and
  answer in 10 to 20 s.
- **Tool call limits.** Once, the Reviewer repeated the same `runJava` call 45 times in one reply.
  Spring AI 2.1's limits cap each tool per call; over a limit, the turn ends with a message instead.
- **Retrieval prompt.** Spring AI's default augmentation template tells the model to answer only
  from the context, which made it say "I don't know" about JDK 25 when the passages were from the
  JEP that made the feature final in JDK 22. The Librarian's template says that a final feature is
  in every later release.

## Measured

RTX 4090 (24 GB), JDK 25.0.2, TornadoVM 8.2.0 CUDA, Qwen3.8-27B Q4_0:

| | |
|---|---|
| Start-up | 2 s to serve (1.5 s from the AOT cache), 12 s to warm the model up |
| GPU memory | 19.3 GB of 24 GB with both models |
| Routing | 2.5–3 s |
| Answers | 46 tokens/s; 10–20 s for a turn with tools |
| Tool search | 1–60 ms per search (Lucene) |
| JEP library | 130 JEPs, 4,048 passages, embedded in 29 s on first start |

Other NVIDIA GPUs with enough memory should work. TornadoVM's OpenCL and Metal SDKs run jitLLM too,
but this app has only been run on CUDA, and its GPU panel reads `nvidia-smi`.

## Development

```bash
./mvnw package                         # the jar, target/agent-playground-1.0.0.jar
node tools/shot.mjs docs/playground.png "doctor: How healthy is this JVM?" "librarian: What are scoped values?"
```

`tools/shot.mjs` drives the running app in headless Chrome: it sends the prompts through the page,
allows the calls that ask for confirmation, waits for each answer, and saves a screenshot. It fails
if the page logged an error.

## License

[Apache License 2.0](LICENSE).
