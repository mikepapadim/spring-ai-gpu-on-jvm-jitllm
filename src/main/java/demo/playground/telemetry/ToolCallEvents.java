package demo.playground.telemetry;

import demo.playground.agents.TurnContext;
import demo.playground.web.Events;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.stereotype.Component;

/**
 * Every tool call, as Spring AI observes it: the agents' tools, the tool search advisor's
 * {@code toolSearchTool}, and calls from MCP clients. The page draws them as a timeline.
 */
@Component
class ToolCallEvents implements ObservationHandler<ToolCallingObservationContext> {

    private static final String START = ToolCallEvents.class.getName() + ".start";

    private final Events events;

    ToolCallEvents(Events events) {
        this.events = events;
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ToolCallingObservationContext;
    }

    @Override
    public void onStart(ToolCallingObservationContext context) {
        context.put(START, System.nanoTime());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("phase", "start");
        data.put("id", context.getToolCallId());
        data.put("name", context.getToolDefinition().name());
        data.put("arguments", context.getToolCallArguments());
        data.put("source", TurnContext.current() == null ? "mcp" : "agent");
        events.publish("tool", TurnContext.current(), data);
    }

    @Override
    public void onError(ToolCallingObservationContext context) {
        publishEnd(context, context.getError() == null ? "failed" : String.valueOf(context.getError().getMessage()), true);
    }

    @Override
    public void onStop(ToolCallingObservationContext context) {
        if (context.getError() == null) {
            publishEnd(context, context.getToolCallResult(), false);
        }
    }

    private void publishEnd(ToolCallingObservationContext context, String result, boolean failed) {
        Long start = context.get(START);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("phase", "end");
        data.put("id", context.getToolCallId());
        data.put("name", context.getToolDefinition().name());
        data.put("result", result == null ? "" : result.length() > 3000 ? result.substring(0, 3000) + "..." : result);
        data.put("failed", failed);
        data.put("ms", start == null ? 0 : (System.nanoTime() - start) / 1_000_000);
        events.publish("tool", TurnContext.current(), data);
    }
}
