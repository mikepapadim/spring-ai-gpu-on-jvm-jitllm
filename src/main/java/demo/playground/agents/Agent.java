package demo.playground.agents;

import java.util.List;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.ToolCallback;

/**
 * An agent: a {@link ChatClient} with its own system prompt, tools and advisors, all on the same
 * local model. {@code tools} are the agent's callbacks, which resuming a paused turn needs.
 */
public record Agent(AgentKind kind, ChatClient client, List<ToolCallback> tools) {}
