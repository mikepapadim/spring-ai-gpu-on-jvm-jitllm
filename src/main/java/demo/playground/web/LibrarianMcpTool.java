package demo.playground.web;

import demo.playground.agents.AgentKind;
import demo.playground.agents.TurnService;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

/**
 * The JEP Librarian over MCP: Claude Code, an IDE or any MCP client can ask the local model about
 * Java features. The question and the answer show on the playground's page as they happen.
 */
@Component
class LibrarianMcpTool {

    private final TurnService turns;

    LibrarianMcpTool(TurnService turns) {
        this.turns = turns;
    }

    @McpTool(name = "ask_jep_librarian",
            description = "Asks the JEP Librarian, a local model on a GPU, a question about a Java feature. "
                    + "It answers from the JDK Enhancement Proposals of JDK 17 to 26 and names the JEPs it used.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true))
    public String askJepLibrarian(@McpToolParam(description = "A question about Java, e.g. 'What are scoped values?'") String question)
            throws Exception {
        return turns.ask(AgentKind.JEP_LIBRARIAN, question);
    }
}
