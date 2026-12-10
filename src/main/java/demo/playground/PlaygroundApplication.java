package demo.playground;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Spring AI agents on a local GPU: one JVM runs the web app, the agents, two language models
 * (jitLLM on TornadoVM) and the vector store.
 */
@SpringBootApplication
@EnableScheduling
public class PlaygroundApplication {

    public static void main(String[] args) {
        SpringApplication.run(PlaygroundApplication.class, args);
    }
}
