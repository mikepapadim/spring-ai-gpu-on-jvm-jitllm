package demo.playground.agents;

/** The agents a message can be routed to. */
public enum AgentKind {

    JVM_DOCTOR("JVM Doctor", "Diagnoses this running JVM: memory, GC, threads, deadlocks, JIT, JFR recordings"),
    CODE_REVIEWER("Code Reviewer", "Reviews Java code, compiles it with javac, and runs snippets in JShell"),
    JEP_LIBRARIAN("JEP Librarian", "Answers questions about Java features from the JDK Enhancement Proposals of JDK 17 to 26");

    private final String title;
    private final String description;

    AgentKind(String title, String description) {
        this.title = title;
        this.description = description;
    }

    public String title() {
        return title;
    }

    public String description() {
        return description;
    }
}
