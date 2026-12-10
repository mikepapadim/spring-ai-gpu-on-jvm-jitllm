package demo.playground.library;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.beehive.jitllm.api.EmbeddingSession;
import org.beehive.jitllm.api.LocalModel;
import org.beehive.jitllm.api.LocalModels;
import org.beehive.jitllm.api.ModelOptions;
import org.beehive.jitllm.api.TextGenerationModel;
import org.beehive.jitllm.runtime.backend.BackendId;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

/**
 * A Spring AI {@link EmbeddingModel} on the GPU: Qwen3-Embedding in jitLLM, through TornadoVM. The
 * vector is the model's last-token hidden state, L2-normalised ({@link EmbeddingSession}).
 *
 * <p>Qwen3-Embedding is trained with an instruction in front of queries and none in front of
 * documents. Spring AI's vector stores embed documents in batches ({@link #call}) and the query
 * as one string ({@link #embed(String)}), so that is where the instruction goes.
 */
public final class JitLlmEmbeddingModel implements EmbeddingModel, AutoCloseable {

    static final String QUERY_INSTRUCTION =
            "Instruct: Given a question about Java, retrieve passages of JDK Enhancement Proposals that answer it\nQuery:";

    private final LocalModel model;
    private final EmbeddingSession session;
    private final String name;

    public JitLlmEmbeddingModel(Path gguf, boolean onGpu) {
        try {
            ModelOptions.Builder options = ModelOptions.builder().contextLength(2048);
            if (!onGpu) {
                options.backend(BackendId.CPU);
            }
            this.model = LocalModels.load(gguf, options.build());
        } catch (IOException ex) {
            throw new UncheckedIOException("Cannot load the embedding model " + gguf, ex);
        }
        this.session = EmbeddingSession.open((TextGenerationModel) model);
        this.name = gguf.getFileName().toString().replaceFirst("\\.gguf$", "");
    }

    public String name() {
        return name;
    }

    /** Documents, as they are. */
    @Override
    public synchronized EmbeddingResponse call(EmbeddingRequest request) {
        List<Embedding> embeddings = new ArrayList<>(request.getInstructions().size());
        for (String text : request.getInstructions()) {
            embeddings.add(new Embedding(session.embed(text), embeddings.size()));
        }
        return new EmbeddingResponse(embeddings);
    }

    @Override
    public float[] embed(Document document) {
        return call(new EmbeddingRequest(List.of(document.getText()), null)).getResult().getOutput();
    }

    /** A query, with Qwen3-Embedding's retrieval instruction in front. */
    @Override
    public synchronized float[] embed(String query) {
        return session.embed(QUERY_INSTRUCTION + query);
    }

    @Override
    public int dimensions() {
        return session.dimension();
    }

    @Override
    public void close() {
        session.close();
        model.close();
    }
}
