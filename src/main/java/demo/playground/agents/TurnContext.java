package demo.playground.agents;

import org.jspecify.annotations.Nullable;

/**
 * The turn the GPU is working on. The model runs one request at a time, so turns are serialised
 * ({@link TurnService}) and one current turn is exact: the tool calls and retrieved documents seen
 * by observers and advisors, on whichever thread, belong to it. Outside a turn (an MCP client
 * calling a tool) it is {@code null}.
 */
public final class TurnContext {

    private static volatile @Nullable String current;

    private TurnContext() {}

    public static @Nullable String current() {
        return current;
    }

    static void set(@Nullable String turn) {
        current = turn;
    }
}
