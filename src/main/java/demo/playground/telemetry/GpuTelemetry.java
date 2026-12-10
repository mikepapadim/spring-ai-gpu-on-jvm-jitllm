package demo.playground.telemetry;

import demo.playground.web.Events;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The GPU, as nvidia-smi sees it twice a second: how busy, how much power, how much memory. The
 * page draws sparklines from it, so the GPU can be seen going to work when an agent thinks.
 * Without nvidia-smi (a Mac, a machine without NVIDIA) it stays quiet.
 */
@Component
class GpuTelemetry {

    private static final String QUERY = "--query-gpu=name,utilization.gpu,power.draw,memory.used,memory.total,temperature.gpu";

    private final Events events;
    private volatile boolean available = true;
    private volatile @Nullable Map<String, Object> latest;

    GpuTelemetry(Events events) {
        this.events = events;
    }

    @Scheduled(fixedDelay = 500)
    void sample() {
        if (!available) {
            return;
        }
        try {
            Process smi = new ProcessBuilder("nvidia-smi", QUERY, "--format=csv,noheader,nounits").redirectErrorStream(true).start();
            String line;
            try (BufferedReader out = new BufferedReader(new InputStreamReader(smi.getInputStream(), StandardCharsets.UTF_8))) {
                line = out.readLine();
            }
            if (!smi.waitFor(2, TimeUnit.SECONDS) || line == null || smi.exitValue() != 0) {
                available = false;
                return;
            }
            String[] f = line.split(",\\s*");
            Map<String, Object> sample = new LinkedHashMap<>();
            sample.put("name", f[0]);
            sample.put("busy", number(f[1]));
            sample.put("powerW", number(f[2]));
            sample.put("memoryUsedMb", number(f[3]));
            sample.put("memoryTotalMb", number(f[4]));
            sample.put("temperatureC", number(f[5]));
            sample.put("time", System.currentTimeMillis());
            latest = sample;
            events.publish("gpu", null, sample);
        } catch (IOException | RuntimeException ex) {
            available = false;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    @Nullable Map<String, Object> latest() {
        return latest;
    }

    private static double number(String text) {
        try {
            return Double.parseDouble(text.trim());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }
}
