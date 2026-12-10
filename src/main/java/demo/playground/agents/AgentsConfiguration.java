package demo.playground.agents;

import demo.playground.library.JepLibrary;
import demo.playground.library.JitLlmEmbeddingModel;
import demo.playground.tools.CodeTools;
import demo.playground.tools.JvmTools;
import demo.playground.web.Events;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.client.advisor.toolsearch.ToolSearchToolCallingAdvisor;
import org.springframework.ai.document.Document;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.generation.augmentation.ContextualQueryAugmenter;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.ai.session.compaction.TurnCountTrigger;
import org.springframework.ai.session.compaction.WindowCompactionStrategy;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.toolsearch.index.lucene.LuceneToolIndex;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The playground's agents, all on the same local model: the router, and three agents that each
 * show off a part of Spring AI 2.1.
 */
@Configuration(proxyBeanMethods = false)
class AgentsConfiguration {

    private static final String DOCTOR = """
            You are the JVM Doctor. You diagnose the Java virtual machine this conversation runs in: the
            one that runs you, two language models on a GPU, and a Spring Boot web app.
            You have instruments for memory, garbage collection, threads, deadlocks, the JIT and JDK
            Flight Recorder. Search for the instrument you need with toolSearchTool, then call it.
            Measure before you conclude, cite the numbers you measured, and keep the diagnosis short:
            what you looked at, what you found, what to do about it.
            """;

    private static final String REVIEWER = """
            You are the Code Reviewer, a senior Java engineer reviewing code on the JDK this app runs on.
            Compile code with compileJava before you say anything about whether it compiles, and quote the
            compiler's diagnostics. Run code with runJava only when running it answers the question.
            Point out bugs first, then risks, then style, and suggest modern Java where it helps:
            records, sealed types, pattern matching, switch expressions, virtual threads.
            """;

    private static final String LIBRARIAN = """
            You are the JEP Librarian. You answer questions about Java features from the JDK Enhancement
            Proposals of recent JDK releases, which are given to you as context.
            Name the JEPs you use, with their number and release, for example "JEP 444 (JDK 21)".
            When a feature went through previews, answer for its final version and say in which release
            it became final. If the context does not cover the question, say so.
            """;

    /**
     * The retrieved passages, with what a reader of JEPs knows: a feature that became final in one
     * release is still there in the later ones. Spring AI's default template asks the model to answer
     * only from the context, which made it say "I don't know" about JDK 25 from a JDK 22 JEP.
     */
    private static final String LIBRARIAN_CONTEXT = """
            Passages of JDK Enhancement Proposals, each headed with its JEP, title, release and section:
            ---------------------
            {context}
            ---------------------
            Answer the question from these passages. A feature that became final in one JDK release is
            available in every later release, so a question about a later JDK is answered by the final JEP.
            If the passages do not cover the question, say so in one sentence.

            Question: {query}
            """;

    @Bean
    JitLlmEmbeddingModel embeddingModel(@Value("${playground.embedding-model}") Path gguf,
            @Value("${spring.ai.jitllm.chat.on-gpu:false}") boolean onGpu) {
        return new JitLlmEmbeddingModel(gguf, onGpu);
    }

    @Bean
    JepLibrary jepLibrary(JitLlmEmbeddingModel embeddingModel, @Value("${playground.data}") Path data,
            @Value("${playground.jdk-releases}") List<Integer> releases, Events events) {
        return new JepLibrary(SimpleVectorStore.builder(embeddingModel).build(), data, releases, events);
    }

    /** Sessions live in memory: the demo keeps no state across restarts. */
    @Bean
    SessionRepository sessionRepository() {
        return InMemorySessionRepository.builder().build();
    }

    @Bean
    Router router(ChatClient.Builder builder) {
        return new Router(builder);
    }

    @Bean
    Map<AgentKind, Agent> agents(ChatClient.Builder doctor, ChatClient.Builder reviewer, ChatClient.Builder librarian,
            SessionService sessions, ToolCallingManager toolCallingManager, JvmTools jvmTools, CodeTools codeTools,
            JepLibrary library, Events events) {
        Map<AgentKind, Agent> agents = new EnumMap<>(AgentKind.class);

        // JVM Doctor: a dozen instruments, but the model sees only toolSearchTool until it asks for one.
        List<ToolCallback> doctorTools = List.of(ToolCallbacks.from(jvmTools));
        List<Advisor> doctorAdvisors = new ArrayList<>(session(sessions));
        // The application's ToolCallingManager: it is observed, and it honours requiresConfirmation.
        doctorAdvisors.add(ToolSearchToolCallingAdvisor.builder()
                .toolCallingManager(toolCallingManager)
                .toolIndex(new LuceneToolIndex())
                .maxResults(4)
                // Tools found before a pause stay available when the turn resumes.
                .referenceToolNameAccumulation(true)
                .build());
        agents.put(AgentKind.JVM_DOCTOR, new Agent(AgentKind.JVM_DOCTOR,
                doctor.defaultSystem(DOCTOR).defaultToolCallbacks(doctorTools).defaultAdvisors(doctorAdvisors).build(),
                doctorTools));

        // Code Reviewer: javac and JShell; running code waits for the user's confirmation.
        List<ToolCallback> reviewerTools = List.of(ToolCallbacks.from(codeTools));
        agents.put(AgentKind.CODE_REVIEWER, new Agent(AgentKind.CODE_REVIEWER,
                reviewer.defaultSystem(REVIEWER).defaultToolCallbacks(reviewerTools).defaultAdvisors(session(sessions)).build(),
                reviewerTools));

        // JEP Librarian: retrieval-augmented generation over the JEPs, embedded on the GPU.
        List<Advisor> librarianAdvisors = new ArrayList<>(session(sessions));
        librarianAdvisors.add(RetrievalAugmentationAdvisor.builder()
                .documentRetriever(VectorStoreDocumentRetriever.builder()
                        .vectorStore(library.store())
                        .topK(6)
                        .similarityThreshold(0.3)
                        .build())
                .queryAugmenter(ContextualQueryAugmenter.builder()
                        .promptTemplate(new PromptTemplate(LIBRARIAN_CONTEXT))
                        .build())
                .documentPostProcessors((query, documents) -> {
                    events.publish("sources", TurnContext.current(), Map.of("query", query.text(),
                            "documents", documents.stream().map(AgentsConfiguration::source).toList()));
                    return documents;
                })
                .build());
        agents.put(AgentKind.JEP_LIBRARIAN, new Agent(AgentKind.JEP_LIBRARIAN,
                librarian.defaultSystem(LIBRARIAN).defaultAdvisors(librarianAdvisors).build(),
                List.of()));
        return agents;
    }

    /** Session memory, kept to the last six turns: local models have small contexts. */
    private static List<Advisor> session(SessionService sessions) {
        return SessionAdvisors.builder(sessions)
                .compaction(new TurnCountTrigger(8), WindowCompactionStrategy.builder().lastTurns(6).build())
                .build();
    }

    private static Map<String, Object> source(Document document) {
        Map<String, Object> metadata = document.getMetadata();
        String text = document.getText() == null ? "" : document.getText();
        int header = text.indexOf(":\n");
        return Map.of("jep", metadata.getOrDefault("jep", ""), "title", metadata.getOrDefault("title", ""),
                "release", metadata.getOrDefault("release", ""), "section", metadata.getOrDefault("section", ""),
                "url", metadata.getOrDefault("url", ""), "score", document.getScore() == null ? 0 : document.getScore(),
                "excerpt", (header >= 0 ? text.substring(header + 2) : text).lines().findFirst().orElse(""));
    }
}
