package demo.playground.web;

import demo.playground.agents.AgentKind;
import demo.playground.agents.TurnService;
import demo.playground.library.JepLibrary;
import demo.playground.library.JitLlmEmbeddingModel;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api")
class PlaygroundController {

    record TurnRequest(String session, String message, @Nullable AgentKind agent) {}

    record DecisionRequest(Map<String, Boolean> allowed) {}

    private final TurnService turns;
    private final Events events;
    private final JepLibrary library;
    private final JitLlmEmbeddingModel embeddingModel;
    private final ChatModel chatModel;
    private final Path chatModelPath;

    PlaygroundController(TurnService turns, Events events, JepLibrary library, JitLlmEmbeddingModel embeddingModel,
            ChatModel chatModel, @Value("${spring.ai.jitllm.chat.model-path}") Path chatModelPath) {
        this.turns = turns;
        this.events = events;
        this.library = library;
        this.embeddingModel = embeddingModel;
        this.chatModel = chatModel;
        this.chatModelPath = chatModelPath;
    }

    @GetMapping("/events")
    SseEmitter events() {
        return events.subscribe();
    }

    @PostMapping("/turns")
    Map<String, String> submit(@RequestBody TurnRequest request) {
        return Map.of("turn", turns.submit(request.session(), request.message(), request.agent()));
    }

    @PostMapping("/turns/{turn}/decisions")
    ResponseEntity<Void> decide(@PathVariable String turn, @RequestBody DecisionRequest request) {
        turns.decide(turn, request.allowed());
        return ResponseEntity.accepted().build();
    }

    @GetMapping("/status")
    Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chatModel", chatModelPath.getFileName().toString().replaceFirst("\\.gguf$", ""));
        out.put("embeddingModel", embeddingModel.name());
        out.put("java", Runtime.version().toString());
        out.put("library", Map.of("state", library.state().name(), "progress", library.progress(), "passages", library.chunks()));
        List<Map<String, String>> agents = Arrays.stream(AgentKind.values())
                .map(a -> Map.of("id", a.name(), "title", a.title(), "description", a.description()))
                .toList();
        out.put("agents", agents);
        out.put("chatModelClass", chatModel.getClass().getSimpleName());
        return out;
    }
}
