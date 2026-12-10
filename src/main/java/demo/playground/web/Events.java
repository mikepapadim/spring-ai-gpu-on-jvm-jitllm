package demo.playground.web;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Everything the page shows, as one stream of server-sent events: the router's decision, reasoning
 * and answer text, tool calls as they start and end, calls waiting for approval, GPU samples, and
 * the JEP library's progress. One stream for the page keeps the client simple; each event names
 * the turn it belongs to.
 */
@Component
public class Events {

    public record Event(long id, String type, @Nullable String turn, Map<String, Object> data) {}

    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final AtomicLong ids = new AtomicLong();

    public SseEmitter subscribe() {
        SseEmitter emitter = new SseEmitter(0L);
        emitters.add(emitter);
        emitter.onCompletion(() -> emitters.remove(emitter));
        emitter.onTimeout(() -> emitters.remove(emitter));
        emitter.onError(ex -> emitters.remove(emitter));
        return emitter;
    }

    @jakarta.annotation.PreDestroy
    void close() {
        emitters.forEach(SseEmitter::complete);
        emitters.clear();
    }

    public synchronized void publish(String type, @Nullable String turn, Map<String, ?> data) {
        Event event = new Event(ids.incrementAndGet(), type, turn, new LinkedHashMap<>(data));
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event().id(Long.toString(event.id())).name(type).data(event, MediaType.APPLICATION_JSON));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(emitter);
            }
        }
    }
}
