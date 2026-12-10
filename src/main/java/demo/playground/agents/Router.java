package demo.playground.agents;

import java.util.Arrays;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.chat.client.ChatClient;

/**
 * The routing step of the playground: the local model reads the message and picks an agent, as a
 * Java record through Spring AI's structured output ({@code entity(Route.class)}).
 */
public final class Router {

    public record Route(AgentKind agent, String reason) {}

    private static final String SYSTEM = """
            You route a developer's message to exactly one agent.
            %s
            A message that pastes Java code, or asks to compile, run or review a piece of code, goes to CODE_REVIEWER.
            Anything about this running JVM goes to JVM_DOCTOR: its memory, threads, GC or performance, and the
            demo actions on it (create a deadlock, allocate memory, record with JFR), even when they say "create" or "run".
            A question about how a Java feature works, or about a JEP, goes to JEP_LIBRARIAN.
            A short follow-up such as "and why?" or "do it" stays with the previous agent.
            The reason is one short sentence for the user.
            """;

    private final ChatClient client;

    public Router(ChatClient.Builder builder) {
        String agents = Arrays.stream(AgentKind.values())
                .map(a -> "- " + a.name() + ": " + a.description())
                .collect(Collectors.joining("\n"));
        this.client = builder.defaultSystem(SYSTEM.formatted(agents)).build();
    }

    public Route route(String message, @Nullable AgentKind previous) {
        String context = previous == null ? "There is no previous agent." : "The previous agent was " + previous.name() + ".";
        Route route = client.prompt()
                .user(context + "\n\nMessage:\n" + message)
                .call()
                .entity(Route.class);
        if (route == null || route.agent() == null) {
            return new Route(previous != null ? previous : AgentKind.JEP_LIBRARIAN, "No clear route; kept the conversation going.");
        }
        return route;
    }
}
