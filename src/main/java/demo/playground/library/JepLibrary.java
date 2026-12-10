package demo.playground.library;

import demo.playground.web.Events;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.task.SimpleAsyncTaskExecutor;

/**
 * The JEP Librarian's books: the JDK Enhancement Proposals delivered in recent JDK releases,
 * fetched once from openjdk.org, split into paragraphs and embedded on the GPU into a Spring AI
 * {@link SimpleVectorStore}, saved to {@code data/jeps.json}.
 *
 * <p>Each chunk starts with its JEP, title, release and section, so that a paragraph that only says
 * "the API" is still found by a question about virtual threads.
 */
public final class JepLibrary {

    public enum State { LOADING, INDEXING, READY, FAILED }

    private static final Logger logger = LoggerFactory.getLogger(JepLibrary.class);

    private static final Pattern JEP_LINK = Pattern.compile("/jeps/(\\d+)$");

    /** The sections that say what a feature is; History, Testing and the like add noise. */
    private static final List<String> SECTIONS = List.of("Summary", "Goals", "Motivation", "Description");

    private static final int CHUNK_CHARS = 700;

    private final SimpleVectorStore store;
    private final Path dataDir;
    private final List<Integer> releases;
    private final Events events;
    private final AtomicReference<State> state = new AtomicReference<>(State.LOADING);
    private volatile String progress = "";
    private volatile int chunks;

    public JepLibrary(SimpleVectorStore store, Path dataDir, List<Integer> releases, Events events) {
        this.store = store;
        this.dataDir = dataDir;
        this.releases = releases;
        this.events = events;
    }

    public SimpleVectorStore store() {
        return store;
    }

    public State state() {
        return state.get();
    }

    public String progress() {
        return progress;
    }

    public int chunks() {
        return chunks;
    }

    /** Loads the saved index, or builds it in the background so the app starts at once. */
    @EventListener(ApplicationReadyEvent.class)
    public void open() {
        Path index = dataDir.resolve("jeps.json");
        if (Files.isRegularFile(index)) {
            store.load(index.toFile());
            chunks = countChunks(index);
            ready("loaded " + chunks + " passages from " + index);
            return;
        }
        new SimpleAsyncTaskExecutor("jep-indexer").execute(() -> {
            try {
                build(index);
            } catch (RuntimeException ex) {
                logger.error("Indexing the JEPs failed", ex);
                state.set(State.FAILED);
                progress = "indexing failed: " + ex.getMessage();
                events.publish("library", null, Map.of("state", "FAILED", "progress", progress));
            }
        });
    }

    private void build(Path index) {
        state.set(State.INDEXING);
        TreeSet<Integer> jeps = new TreeSet<>();
        Map<Integer, Integer> releaseOf = new LinkedHashMap<>();
        for (int release : releases) {
            for (int jep : jepsOf(release)) {
                jeps.add(jep);
                releaseOf.putIfAbsent(jep, release);
            }
        }
        List<Document> documents = new ArrayList<>();
        int done = 0;
        for (int jep : jeps) {
            documents.addAll(chunks(jep, releaseOf.get(jep)));
            done++;
            report("read JEP " + jep + " (" + done + "/" + jeps.size() + ")");
        }
        report("embedding " + documents.size() + " passages on the GPU");
        long start = System.nanoTime();
        for (int from = 0; from < documents.size(); from += 32) {
            store.add(documents.subList(from, Math.min(documents.size(), from + 32)));
            report("embedded " + Math.min(documents.size(), from + 32) + "/" + documents.size() + " passages");
        }
        store.save(index.toFile());
        chunks = documents.size();
        ready("indexed " + chunks + " passages of " + jeps.size() + " JEPs in "
                + Duration.ofNanos(System.nanoTime() - start).toSeconds() + " s");
    }

    private List<Integer> jepsOf(int release) {
        Element page = fetch("https://openjdk.org/projects/jdk/" + release + "/", "jdk-" + release + ".html");
        List<Integer> jeps = new ArrayList<>();
        for (Element link : page.select("a[href]")) {
            Matcher m = JEP_LINK.matcher(link.attr("href"));
            if (m.find()) {
                jeps.add(Integer.parseInt(m.group(1)));
            }
        }
        return jeps;
    }

    private List<Document> chunks(int jep, int release) {
        Element page = fetch("https://openjdk.org/jeps/" + jep, "jep-" + jep + ".html");
        String title = page.select("h1").text();
        List<Document> out = new ArrayList<>();
        for (Element heading : page.select("h2")) {
            String section = heading.text();
            if (!SECTIONS.contains(section)) {
                continue;
            }
            StringBuilder chunk = new StringBuilder();
            for (Element e = heading.nextElementSibling(); e != null && !e.tagName().equals("h2"); e = e.nextElementSibling()) {
                String text = e.text();
                if (text.isBlank()) {
                    continue;
                }
                if (chunk.length() > 0 && chunk.length() + text.length() > CHUNK_CHARS) {
                    out.add(document(jep, title, release, section, chunk.toString()));
                    chunk.setLength(0);
                }
                chunk.append(chunk.length() > 0 ? "\n" : "").append(text);
            }
            if (chunk.length() > 0) {
                out.add(document(jep, title, release, section, chunk.toString()));
            }
        }
        return out;
    }

    private static Document document(int jep, String title, int release, String section, String text) {
        String header = title + " (JDK " + release + "), " + section + ":\n";
        return Document.builder()
                .text(header + text)
                .metadata(Map.of("jep", jep, "title", title, "release", release, "section", section,
                        "url", "https://openjdk.org/jeps/" + jep))
                .build();
    }

    /** A page, from {@code data/pages} when fetched before, politely otherwise. */
    private Element fetch(String url, String file) {
        Path cached = dataDir.resolve("pages").resolve(file);
        try {
            if (!Files.isRegularFile(cached)) {
                Files.createDirectories(cached.getParent());
                Thread.sleep(400);
                String html = Jsoup.connect(url).userAgent("spring-ai-agent-playground").timeout(30_000).execute().body();
                Files.writeString(cached, html);
            }
            return Jsoup.parse(Files.readString(cached), url).body();
        } catch (IOException ex) {
            throw new UncheckedIOException("Fetching " + url + " failed", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    private void report(String message) {
        progress = message;
        events.publish("library", null, Map.of("state", state.get().name(), "progress", message));
    }

    private void ready(String message) {
        state.set(State.READY);
        report(message);
        logger.info("JEP library: {}", message);
    }

    private static int countChunks(Path index) {
        try {
            String json = Files.readString(index);
            int count = 0;
            for (int i = json.indexOf("\"embedding\""); i >= 0; i = json.indexOf("\"embedding\"", i + 1)) {
                count++;
            }
            return count;
        } catch (IOException ex) {
            return 0;
        }
    }
}
