package demo.playground.agents;

import demo.playground.web.Events;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallDecision;
import org.springframework.ai.model.tool.ToolCallDecisions;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.stereotype.Service;

/**
 * Runs the conversation: route each message, stream the chosen agent's reasoning and answer to the
 * page, and pause when the agent wants a tool that needs the user's confirmation. A paused turn is
 * resumed with the user's decisions, Spring AI 2.1's stateless tool call confirmation.
 *
 * <p>One local model on one GPU answers one request at a time, so turns run one after the other on
 * a single thread.
 */
@Service
public class TurnService {

    /** A turn waiting for the user's decisions. */
    record Paused(String session, Agent agent, ChatResponse reply) {}

    private static final Logger logger = LoggerFactory.getLogger(TurnService.class);

    private final Router router;
    private final Map<AgentKind, Agent> agents;
    private final ToolCallingManager toolCallingManager;
    private final Events events;
    private final SessionService sessions;
    private final ExecutorService gpu =
            Executors.newSingleThreadExecutor(Thread.ofPlatform().name("gpu-turns").daemon().factory());
    private final Map<String, AgentKind> lastAgent = new ConcurrentHashMap<>();
    private final Map<String, Paused> paused = new ConcurrentHashMap<>();

    TurnService(Router router, Map<AgentKind, Agent> agents, ToolCallingManager toolCallingManager, Events events,
            SessionService sessions) {
        this.sessions = sessions;
        this.router = router;
        this.agents = agents;
        this.toolCallingManager = toolCallingManager;
        this.events = events;
    }

    /**
     * Warms the GPU up before the first question: the first request builds the model's execution
     * plan and JIT-compiles its kernels, which would otherwise make the first route take half a minute.
     */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    void warmUp() {
        gpu.execute(() -> {
            long start = System.nanoTime();
            try {
                router.route("Hello", null);
                logger.info("Warmed up the chat model on the GPU in {} ms", (System.nanoTime() - start) / 1_000_000);
            } catch (RuntimeException ex) {
                logger.warn("Warming up the chat model failed", ex);
            }
        });
    }

    @jakarta.annotation.PreDestroy
    void stop() {
        gpu.shutdownNow();
    }

    /** Starts a turn and returns its id; the page follows it on the event stream. */
    public String submit(String session, String message, @Nullable AgentKind forced) {
        String turn = UUID.randomUUID().toString();
        gpu.execute(() -> run(turn, () -> {
            events.publish("turn", turn, Map.of("session", session, "message", message));
            AgentKind kind = forced;
            if (kind == null) {
                long start = System.nanoTime();
                Router.Route route = router.route(message, lastAgent.get(session));
                kind = route.agent();
                events.publish("route", turn, Map.of("agent", kind.name(), "title", kind.title(),
                        "reason", route.reason(), "ms", (System.nanoTime() - start) / 1_000_000));
            } else {
                events.publish("route", turn, Map.of("agent", kind.name(), "title", kind.title(),
                        "reason", "Chosen by the user.", "ms", 0));
            }
            lastAgent.put(session, kind);
            Agent agent = agents.get(kind);
            stream(turn, session, agent, agent.client().prompt().user(message));
        }));
        return turn;
    }

    /** Resumes a paused turn with one decision per tool call of the paused reply. */
    public void decide(String turn, Map<String, Boolean> allowed) {
        Paused pause = paused.remove(turn);
        if (pause == null) {
            throw new IllegalArgumentException("No turn " + turn + " is waiting for a decision");
        }
        gpu.execute(() -> run(turn, () -> {
            List<ToolCallDecision> decisions = new ArrayList<>();
            AssistantMessage reply = pause.reply().getResult().getOutput();
            for (String key : ToolCallDecisions.toolCallKeys(reply)) {
                decisions.add(Boolean.TRUE.equals(allowed.get(key))
                        ? ToolCallDecision.allow(key)
                        : ToolCallDecision.deny(key, "The user declined this call. Explain what you would have learned "
                                + "from it, and continue without it."));
            }
            events.publish("decided", turn, Map.of("decisions", allowed));
            ToolExecutionResult result = toolCallingManager.executeToolCalls(
                    new Prompt(List.of(), ToolCallingChatOptions.builder().toolCallbacks(pause.agent().tools()).build()),
                    pause.reply(), new ToolCallDecisions(decisions));
            Message toolResults = result.conversationHistory().getLast();
            // Resend the turn so far, as the session stored it, with the tool results at the end. The
            // session advisor prepends only what came before it, and stores only the tool results; the
            // tool search advisor sees the tools it found before the pause in it.
            List<Message> turnSoFar = new ArrayList<>(currentTurn(sessionId(pause.session(), pause.agent().kind())));
            turnSoFar.add(toolResults);
            stream(turn, pause.session(), pause.agent(), pause.agent().client().prompt().messages(turnSoFar));
        }));
    }

    /**
     * Answers a question with one agent, for an MCP client, and returns the answer. The turn shows on
     * the page like any other, marked as coming over MCP.
     */
    public String ask(AgentKind kind, String question) throws Exception {
        String turn = UUID.randomUUID().toString();
        return gpu.submit(() -> {
            TurnContext.set(turn);
            try {
                events.publish("turn", turn, Map.of("session", "mcp", "message", question, "source", "mcp"));
                events.publish("route", turn, Map.of("agent", kind.name(), "title", kind.title(),
                        "reason", "Asked by an MCP client.", "ms", 0));
                Agent agent = agents.get(kind);
                return stream(turn, "mcp", agent, agent.client().prompt().user(question));
            } finally {
                TurnContext.set(null);
            }
        }).get(10, java.util.concurrent.TimeUnit.MINUTES);
    }

    /** Streams one agent's answer to the page, and returns its text. */
    private String stream(String turn, String session, Agent agent, ChatClient.ChatClientRequestSpec request) {
        AtomicReference<ChatResponse> last = new AtomicReference<>();
        StringBuilder answer = new StringBuilder();
        long start = System.nanoTime();
        request.advisors(SessionAdvisors.session(sessionId(session, agent.kind())))
                .stream()
                .chatResponse()
                .doOnNext(chunk -> {
                    last.set(chunk);
                    if (chunk.getResult() == null) {
                        return;
                    }
                    AssistantMessage output = chunk.getResult().getOutput();
                    for (ReasoningPart part : output.getReasoning()) {
                        if (part.text() != null && !part.text().isEmpty()) {
                            events.publish("reasoning", turn, Map.of("text", part.text()));
                        }
                    }
                    if (output.getText() != null && !output.getText().isEmpty()) {
                        answer.append(output.getText());
                        events.publish("text", turn, Map.of("text", output.getText()));
                    }
                })
                .blockLast();
        ChatResponse response = last.get();
        if (response != null && ToolCallDecisions.isAwaitingDecision(response)) {
            paused.put(turn, new Paused(session, agent, response));
            AssistantMessage reply = response.getResult().getOutput();
            List<String> keys = ToolCallDecisions.toolCallKeys(reply);
            List<String> awaiting = ToolCallDecisions.awaitingDecision(response);
            List<Map<String, Object>> calls = new ArrayList<>();
            for (int i = 0; i < keys.size(); i++) {
                AssistantMessage.ToolCall call = reply.getToolCalls().get(i);
                calls.add(Map.of("key", keys.get(i), "name", call.name(), "arguments", call.arguments(),
                        "needsConfirmation", awaiting.contains(keys.get(i))));
            }
            events.publish("confirm", turn, Map.of("calls", calls));
            return answer.toString();
        }
        events.publish("done", turn, metrics(response, start));
        return answer.toString();
    }

    /** Each agent keeps its own session, so one agent's retrieved passages do not crowd another's context. */
    private static String sessionId(String session, AgentKind kind) {
        return session + ":" + kind.name();
    }

    /** The session's messages from the last user message on: the turn that paused. */
    private List<Message> currentTurn(String sessionId) {
        List<Message> active = sessions.getActiveMessages(sessionId);
        for (int i = active.size() - 1; i >= 0; i--) {
            if (active.get(i) instanceof UserMessage) {
                return active.subList(i, active.size());
            }
        }
        return active;
    }

    private void run(String turn, Runnable body) {
        TurnContext.set(turn);
        try {
            body.run();
        } catch (RuntimeException ex) {
            logger.warn("Turn {} failed", turn, ex);
            events.publish("error", turn, Map.of("message", String.valueOf(ex.getMessage())));
        } finally {
            TurnContext.set(null);
        }
    }

    private static Map<String, Object> metrics(@Nullable ChatResponse response, long start) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ms", (System.nanoTime() - start) / 1_000_000);
        if (response != null && response.getMetadata() != null) {
            var metadata = response.getMetadata();
            if (metadata.getUsage() != null) {
                out.put("promptTokens", metadata.getUsage().getPromptTokens());
                out.put("completionTokens", metadata.getUsage().getCompletionTokens());
            }
            Object rate = metadata.get("generated-tokens-per-second");
            if (rate != null) {
                out.put("tokensPerSecond", rate);
            }
            Object onGpu = metadata.get("on-gpu");
            if (onGpu != null) {
                out.put("onGpu", onGpu);
            }
        }
        return out;
    }
}
