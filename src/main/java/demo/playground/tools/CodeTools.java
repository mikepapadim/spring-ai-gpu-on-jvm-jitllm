package demo.playground.tools;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import jdk.jshell.JShell;
import jdk.jshell.Snippet;
import jdk.jshell.SnippetEvent;
import jdk.jshell.SourceCodeAnalysis;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * The Code Reviewer's tools: javac, in memory, for the compiler's own diagnostics, and JShell to run
 * a snippet. Running code is gated: it needs the user's confirmation, and JShell runs it in a JVM of
 * its own, not in this one.
 */
@Component
public class CodeTools {

    private static final Pattern PUBLIC_TYPE = Pattern.compile("public\\s+(?:final\\s+|abstract\\s+|sealed\\s+)*(?:class|interface|record|enum)\\s+(\\w+)");

    @Tool(description = "Compiles Java source with javac (the JDK this app runs on, all preview features off) "
            + "and returns the compiler's errors and warnings with line numbers, or that it compiles cleanly")
    @McpTool(name = "compile_java", description = "Compiles Java source with javac and returns its diagnostics",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true))
    public Map<String, Object> compileJava(
            @ToolParam(description = "A complete Java compilation unit") @McpToolParam(description = "A complete Java compilation unit") String source) {
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        Matcher m = PUBLIC_TYPE.matcher(source);
        String name = m.find() ? m.group(1) : "Snippet";
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        JavaFileObject unit = new SimpleJavaFileObject(URI.create("string:///" + name + ".java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };
        StandardJavaFileManager standard = javac.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8);
        // Class files go nowhere: only the diagnostics matter.
        var discard = new ForwardingJavaFileManager<>(standard) {
            @Override
            public JavaFileObject getJavaFileForOutput(Location location, String className, JavaFileObject.Kind kind,
                    javax.tools.FileObject sibling) {
                return new SimpleJavaFileObject(URI.create("mem:///" + className + kind.extension), kind) {
                    @Override
                    public java.io.OutputStream openOutputStream() {
                        return java.io.OutputStream.nullOutputStream();
                    }
                };
            }
        };
        boolean ok = javac.getTask(null, discard, diagnostics, List.of("-Xlint:all", "-proc:none"), null, List.of(unit)).call();
        List<Map<String, Object>> found = new ArrayList<>();
        for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
            found.add(Map.of("kind", d.getKind().name(), "line", d.getLineNumber(), "column", d.getColumnNumber(),
                    "message", d.getMessage(null)));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("compiles", ok);
        out.put("javac", Runtime.version().toString());
        out.put("diagnostics", found);
        return out;
    }

    @Tool(description = "Runs a Java snippet in JShell (statements, expressions or declarations, no class wrapper needed) "
            + "in a separate JVM, and returns each snippet's value, its output, and any exception", requiresConfirmation = true)
    public Map<String, Object> runJava(@ToolParam(description = "Java statements, expressions or declarations") String code) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        List<Map<String, Object>> results = new ArrayList<>();
        try (JShell shell = JShell.builder().out(new PrintStream(output, true, StandardCharsets.UTF_8))
                .err(new PrintStream(output, true, StandardCharsets.UTF_8)).build()) {
            SourceCodeAnalysis analysis = shell.sourceCodeAnalysis();
            String remaining = code;
            while (!remaining.isBlank() && results.size() < 50) {
                SourceCodeAnalysis.CompletionInfo info = analysis.analyzeCompletion(remaining);
                String snippet = info.completeness().isComplete() ? info.source() : remaining;
                for (SnippetEvent event : shell.eval(snippet)) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("source", event.snippet().source().strip());
                    r.put("status", event.status().name());
                    if (event.value() != null) {
                        r.put("value", event.value());
                    }
                    if (event.exception() != null) {
                        r.put("exception", event.exception().getClass().getSimpleName() + ": " + event.exception().getMessage());
                    }
                    if (event.status() == Snippet.Status.REJECTED) {
                        r.put("errors", shell.diagnostics(event.snippet()).map(d -> d.getMessage(null)).toList());
                    }
                    results.add(r);
                }
                remaining = info.completeness().isComplete() ? info.remaining() : "";
            }
        }
        String printed = output.toString(StandardCharsets.UTF_8);
        return Map.of("results", results, "output", printed.length() > 4000 ? printed.substring(0, 4000) + "..." : printed);
    }
}
