package darkm.worker;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class LocalWorkersTest {
    @TempDir Path directory;

    @Test void stopsAQuietStepAtItsConfiguredIdleLimit() throws Exception {
        Result result = new Result();
        try (LocalWorkers workers = new LocalWorkers(1, result)) {
            workers.submit(run(new LocalWorkers.Step("quiet", "printf start; sleep 5", null, null, null, 0, 200), 5000));
            assertTrue(result.done.await(4, TimeUnit.SECONDS));
            assertEquals("timed_out", result.status);
            assertTrue(result.lines.stream().anyMatch(line -> line.contains("printing nothing")));
        }
    }

    @Test void stopsTheRunEvenWhenItsStepHasNoTimeLimit() throws Exception {
        Result result = new Result();
        try (LocalWorkers workers = new LocalWorkers(1, result)) {
            workers.submit(run(new LocalWorkers.Step("slow", "sleep 5", null, null, null, 0), 200));
            assertTrue(result.done.await(4, TimeUnit.SECONDS));
            assertEquals("timed_out", result.status);
        }
    }

    @Test void formatsCodexEventsForTheLog() {
        assertEquals("▸ Run git status", CodexOutput.readable("{\"type\":\"item.started\",\"item\":{\"type\":\"command_execution\",\"command\":\"git status\"}}"));
        assertEquals("Hello", CodexOutput.readable("{\"type\":\"item.completed\",\"item\":{\"type\":\"agent_message\",\"text\":\"Hello\"}}"));
    }

    private LocalWorkers.Run run(LocalWorkers.Step step, long timeout) {
        return new LocalWorkers.Run("test", directory.resolve("work"), directory.resolve("control"), List.of(step), Map.of(),
                Map.of("PATH", System.getenv().getOrDefault("PATH", "/usr/bin:/bin")), 0, timeout);
    }

    private static class Result implements LocalWorkers.Listener {
        final CountDownLatch done = new CountDownLatch(1);
        final List<String> lines = new ArrayList<>();
        volatile String status;
        public void stepStarted(String id, int index, String name) {}
        public synchronized void output(String id, String line) { lines.add(line); }
        public void waiting(String id, int index, String message, String details) { done.countDown(); }
        public void finished(String id, String status, String message) { this.status = status; done.countDown(); }
    }
}
