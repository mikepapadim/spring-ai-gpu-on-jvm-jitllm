package demo.playground.tools;

import java.lang.management.ClassLoadingMXBean;
import java.lang.management.CompilationMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.RuntimeMXBean;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * The JVM Doctor's instruments: this very JVM, the one running the agents and the GPU models, seen
 * through the platform MXBeans and JFR. Read-only tools are also published over MCP; the three that
 * change the JVM (a JFR recording, memory pressure, a deadlock) need the user's confirmation.
 */
@Component
public class JvmTools {

    private static final long MB = 1024 * 1024;

    /** Events JFR emits once per chunk to describe the configuration, not what the JVM was doing. */
    private static final java.util.regex.Pattern CONFIGURATION_EVENTS = java.util.regex.Pattern.compile(
            "jdk\\.(Module.*|.*Flag|ActiveSetting|ActiveRecording|SystemProcess|InitialSystemProperty|NativeLibrary"
                    + "|InitialEnvironmentVariable|CPUInformation|OSInformation|JVMInformation|.*Configuration|PhysicalMemory"
                    + "|VirtualizationInformation|ContainerConfiguration|CodeCacheConfiguration|GCHeapConfiguration)");

    private final List<byte[]> ballast = new CopyOnWriteArrayList<>();

    @Tool(description = "JVM vendor, version, uptime, input arguments, available processors")
    @McpTool(name = "jvm_runtime", description = "JVM vendor, version, uptime, input arguments, available processors",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true))
    public Map<String, Object> runtimeInfo() {
        RuntimeMXBean rt = ManagementFactory.getRuntimeMXBean();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("vm", rt.getVmName() + " " + rt.getVmVersion() + " (" + rt.getVmVendor() + ")");
        out.put("javaVersion", Runtime.version().toString());
        out.put("uptime", Duration.ofMillis(rt.getUptime()).toString());
        out.put("availableProcessors", Runtime.getRuntime().availableProcessors());
        out.put("inputArguments", rt.getInputArguments().stream()
                .filter(a -> !a.startsWith("-Djava.class.path") && !a.contains("password"))
                .limit(40).toList());
        return out;
    }

    @Tool(description = "Heap and non-heap memory: used, committed and max, in MB, and the ballast the demo holds")
    @McpTool(name = "jvm_memory", description = "Heap and non-heap memory: used, committed and max, in MB",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true))
    public Map<String, Object> memoryUsage() {
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("heap", mb(memory.getHeapMemoryUsage()));
        out.put("nonHeap", mb(memory.getNonHeapMemoryUsage()));
        out.put("objectsPendingFinalization", memory.getObjectPendingFinalizationCount());
        out.put("demoBallastMb", ballast.size());
        return out;
    }

    @Tool(description = "Every memory pool (Eden, Survivor, Old Gen, Metaspace, CodeHeap...) with used and max MB and usage after the last GC")
    public List<Map<String, Object>> memoryPools() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("name", pool.getName());
            p.put("type", pool.getType().name());
            p.put("usage", mb(pool.getUsage()));
            if (pool.getCollectionUsage() != null) {
                p.put("afterLastGc", mb(pool.getCollectionUsage()));
            }
            out.add(p);
        }
        return out;
    }

    @Tool(description = "Garbage collectors: name, number of collections and total time spent collecting")
    @McpTool(name = "jvm_gc", description = "Garbage collectors: collections and total time",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true))
    public List<Map<String, Object>> garbageCollectors() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            out.add(Map.of("name", gc.getName(), "collections", gc.getCollectionCount(),
                    "timeMs", gc.getCollectionTime(), "pools", List.of(gc.getMemoryPoolNames())));
        }
        return out;
    }

    @Tool(description = "Thread counts: live, daemon, peak, total started, and live threads per state (RUNNABLE, BLOCKED, WAITING...)")
    @McpTool(name = "jvm_threads", description = "Thread counts, and live threads per state",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true))
    public Map<String, Object> threadSummary() {
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("live", threads.getThreadCount());
        out.put("daemon", threads.getDaemonThreadCount());
        out.put("peak", threads.getPeakThreadCount());
        out.put("totalStarted", threads.getTotalStartedThreadCount());
        out.put("byState", java.util.Arrays.stream(threads.dumpAllThreads(false, false))
                .collect(Collectors.groupingBy(t -> t.getThreadState().name(), Collectors.counting())));
        return out;
    }

    @Tool(description = "Finds threads deadlocked on monitors or locks, with the lock each waits for, who holds it, and their stacks")
    @McpTool(name = "jvm_deadlocks", description = "Finds deadlocked threads and the locks involved",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true))
    public Map<String, Object> findDeadlocks() {
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        long[] ids = threads.findDeadlockedThreads();
        if (ids == null) {
            return Map.of("deadlocked", 0);
        }
        List<Map<String, Object>> found = new ArrayList<>();
        for (ThreadInfo info : threads.getThreadInfo(ids, true, true)) {
            found.add(Map.of("thread", info.getThreadName(), "state", info.getThreadState().name(),
                    "waitingFor", String.valueOf(info.getLockName()),
                    "heldBy", String.valueOf(info.getLockOwnerName()),
                    "stack", stack(info, 6)));
        }
        return Map.of("deadlocked", ids.length, "threads", found);
    }

    @Tool(description = "The threads that used the most CPU time so far, with their state and top stack frames")
    public List<Map<String, Object>> busiestThreads(@ToolParam(description = "How many threads, 1 to 20") int limit) {
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        record Busy(ThreadInfo info, long cpuNanos) {}
        List<Busy> busy = new ArrayList<>();
        for (ThreadInfo info : threads.dumpAllThreads(false, false)) {
            busy.add(new Busy(info, Math.max(0, threads.getThreadCpuTime(info.getThreadId()))));
        }
        return busy.stream()
                .sorted(Comparator.comparingLong(Busy::cpuNanos).reversed())
                .limit(Math.clamp(limit, 1, 20))
                .map(b -> Map.<String, Object>of("thread", b.info().getThreadName(),
                        "cpuMs", b.cpuNanos() / 1_000_000, "state", b.info().getThreadState().name(),
                        "stack", stack(b.info(), 4)))
                .toList();
    }

    @Tool(description = "Classes loaded now, loaded in total and unloaded")
    public Map<String, Object> classLoading() {
        ClassLoadingMXBean classes = ManagementFactory.getClassLoadingMXBean();
        return Map.of("loaded", classes.getLoadedClassCount(), "totalLoaded", classes.getTotalLoadedClassCount(),
                "unloaded", classes.getUnloadedClassCount());
    }

    @Tool(description = "The JIT compiler's name and the total time it has spent compiling")
    public Map<String, Object> jitCompiler() {
        CompilationMXBean jit = ManagementFactory.getCompilationMXBean();
        return Map.of("compiler", jit.getName(), "totalCompilationMs", jit.getTotalCompilationTime());
    }

    @Tool(description = "Records the JVM with JDK Flight Recorder for some seconds and summarises the events: "
            + "top event types, GC pauses, CPU load, hottest methods", requiresConfirmation = true)
    public Map<String, Object> recordWithJfr(@ToolParam(description = "Seconds to record, 2 to 30") int seconds)
            throws Exception {
        java.nio.file.Path file = java.nio.file.Files.createTempFile("playground", ".jfr");
        try (Recording recording = new Recording(jdk.jfr.Configuration.getConfiguration("profile"))) {
            recording.start();
            Thread.sleep(Duration.ofSeconds(Math.clamp(seconds, 2, 30)));
            recording.stop();
            recording.dump(file);
        }
        Map<String, Long> types = new LinkedHashMap<>();
        Map<String, Long> hotMethods = new LinkedHashMap<>();
        List<Double> gcPausesMs = new ArrayList<>();
        double maxCpu = 0;
        for (RecordedEvent event : RecordingFile.readAllEvents(file)) {
            String type = event.getEventType().getName();
            if (!CONFIGURATION_EVENTS.matcher(type).matches()) {
                types.merge(type, 1L, Long::sum);
            }
            switch (type) {
                case "jdk.GarbageCollection" -> gcPausesMs.add(event.getDuration("sumOfPauses").toNanos() / 1e6);
                case "jdk.CPULoad" -> maxCpu = Math.max(maxCpu, event.getFloat("machineTotal"));
                case "jdk.ExecutionSample" -> {
                    var frames = event.getStackTrace() == null ? null : event.getStackTrace().getFrames();
                    if (frames != null && !frames.isEmpty()) {
                        var m = frames.getFirst().getMethod();
                        hotMethods.merge(m.getType().getName() + "." + m.getName(), 1L, Long::sum);
                    }
                }
                default -> {}
            }
        }
        java.nio.file.Files.deleteIfExists(file);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("seconds", seconds);
        out.put("topEventTypes", top(types, 8));
        out.put("gcPauses", gcPausesMs.size());
        out.put("gcPauseMaxMs", gcPausesMs.stream().mapToDouble(d -> d).max().orElse(0));
        out.put("machineCpuMax", Math.round(maxCpu * 100) + "%");
        out.put("hottestMethods", top(hotMethods, 6));
        return out;
    }

    @Tool(description = "Demo only: allocates and keeps the given number of MB on the heap, to create memory pressure",
            requiresConfirmation = true)
    public Map<String, Object> allocateBallast(@ToolParam(description = "MB to allocate, 1 to 2048") int megabytes) {
        for (int i = 0; i < Math.clamp(megabytes, 1, 2048); i++) {
            ballast.add(new byte[(int) MB]);
        }
        return Map.of("ballastMb", ballast.size(), "heap", mb(ManagementFactory.getMemoryMXBean().getHeapMemoryUsage()));
    }

    @Tool(description = "Releases the demo ballast allocated by allocateBallast and asks for a garbage collection")
    public Map<String, Object> releaseBallast() {
        int released = ballast.size();
        ballast.clear();
        System.gc();
        return Map.of("releasedMb", released, "heap", mb(ManagementFactory.getMemoryMXBean().getHeapMemoryUsage()));
    }

    @Tool(description = "Demo only: starts two threads that deadlock on two locks, so that findDeadlocks has something to find",
            requiresConfirmation = true)
    public String createDeadlock() {
        Object a = new Object();
        Object b = new Object();
        java.util.concurrent.CountDownLatch both = new java.util.concurrent.CountDownLatch(2);
        Thread.ofPlatform().daemon().name("demo-transfer-A").start(() -> lockBoth(a, b, both));
        Thread.ofPlatform().daemon().name("demo-transfer-B").start(() -> lockBoth(b, a, both));
        return "Started demo-transfer-A and demo-transfer-B, daemon threads that lock the same two monitors in "
                + "opposite order. Nothing can release them, but as daemon threads they do not keep the JVM alive.";
    }

    private static void lockBoth(Object first, Object second, java.util.concurrent.CountDownLatch both) {
        synchronized (first) {
            both.countDown();
            try {
                both.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
            synchronized (second) {
                Thread.onSpinWait();
            }
        }
    }

    private static Map<String, Long> mb(MemoryUsage usage) {
        return Map.of("usedMb", usage.getUsed() / MB, "committedMb", usage.getCommitted() / MB,
                "maxMb", usage.getMax() < 0 ? -1 : usage.getMax() / MB);
    }

    private static List<String> stack(ThreadInfo info, int frames) {
        return java.util.Arrays.stream(info.getStackTrace()).limit(frames).map(StackTraceElement::toString).toList();
    }

    private static Map<String, Long> top(Map<String, Long> counts, int n) {
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(n)
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, (x, y) -> x, LinkedHashMap::new));
    }
}
