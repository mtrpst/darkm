package darkm.worker;

import java.nio.file.Path;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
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

    @Test void gitDoesNotDiscoverAParentCheckout() throws Exception {
        assertEquals(0, new ProcessBuilder("git", "init", "-q", directory.toString()).start().waitFor());
        Result result = new Result();
        try (LocalWorkers workers = new LocalWorkers(1, result)) {
            workers.submit(run(new LocalWorkers.Step("check", "if git rev-parse --show-toplevel >/dev/null 2>&1; then exit 1; fi", null, null, null, 0), 5000));
            assertTrue(result.done.await(5, TimeUnit.SECONDS));
            assertEquals("completed", result.status);
        }
    }

    @Test void returnsMultipleTimesWithoutAGate() throws Exception {
        Path fake = directory.resolve("fake-codex");
        Files.writeString(fake, """
                #!/bin/sh
                input=$(cat)
                case "$input" in
                  *EARLIER_AGENT*)
                    if [ -f "$DARKM_DIR/return-feedback.md" ]; then cat "$DARKM_DIR/return-feedback.md" >> "$DARKM_DIR/history"; fi ;;
                  *LATER_AGENT*)
                    if [ ! -f "$DARKM_DIR/one" ]; then touch "$DARKM_DIR/one"; darkm return first reason
                    elif [ ! -f "$DARKM_DIR/two" ]; then touch "$DARKM_DIR/two"; darkm return second reason; fi ;;
                esac
                [ -f "$DARKM_DIR/return-request.md" ] || printf completed > "$DARKM_AGENT_STATUS_FILE"
                """);
        fake.toFile().setExecutable(true);
        Result result = new Result();
        List<LocalWorkers.Step> steps = List.of(
                new LocalWorkers.Step("earlier", null, "earlier", null, null, 0),
                new LocalWorkers.Step("later", null, "later", null, null, 0, 0, null, "earlier"));
        Map<String, LocalWorkers.Agent> agents = Map.of(
                "earlier", new LocalWorkers.Agent("EARLIER_AGENT", "", fake.toString()),
                "later", new LocalWorkers.Agent("LATER_AGENT", "", fake.toString()));
        try (LocalWorkers workers = new LocalWorkers(1, result)) {
            workers.submit(new LocalWorkers.Run("loop", directory.resolve("work"), directory.resolve("control"), steps, agents,
                    Map.of("PATH", System.getenv().getOrDefault("PATH", "/usr/bin:/bin")), 0, 5000));
            assertTrue(result.done.await(5, TimeUnit.SECONDS));
            assertEquals("completed", result.status);
            String history = Files.readString(directory.resolve("control/history"));
            assertTrue(history.contains("first"));
            assertTrue(history.contains("second"));
        }
    }

    @Test void agentMustReportCompletionBeforeTheNextStep() throws Exception {
        Path fake = directory.resolve("fake-codex");
        Files.writeString(fake, "#!/bin/sh\ncat >/dev/null\ncase \"$DARKM_PROMPT\" in completed) printf completed > \"$DARKM_AGENT_STATUS_FILE\";; blocked) printf blocked > \"$DARKM_AGENT_STATUS_FILE\";; esac\n");
        fake.toFile().setExecutable(true);
        for (String outcome : List.of("completed", "blocked", "missing")) {
            Result result = new Result();
            Path control = directory.resolve("control-" + outcome);
            Files.createDirectories(control);
            Files.writeString(control.resolve("agent-status"), "completed");
            List<LocalWorkers.Step> steps = List.of(
                    new LocalWorkers.Step("agent", null, "agent", null, null, 0),
                    new LocalWorkers.Step("after", "touch \"$DARKM_DIR/after\"", null, null, null, 0));
            try (LocalWorkers workers = new LocalWorkers(1, result)) {
                workers.submit(new LocalWorkers.Run(outcome, directory.resolve("work-" + outcome), control, steps,
                        Map.of("agent", new LocalWorkers.Agent("Test", "", fake.toString())),
                        Map.of("PATH", System.getenv().getOrDefault("PATH", "/usr/bin:/bin"), "DARKM_PROMPT", outcome), 0, 5000));
                assertTrue(result.done.await(5, TimeUnit.SECONDS));
                assertEquals(outcome.equals("completed") ? "completed" : "failed", result.status);
                assertEquals(outcome.equals("completed"), Files.exists(control.resolve("after")));
            }
        }
    }

    @Test void agentRequiresTheSelectedCheckoutAndBranch() throws Exception {
        Path workspace = directory.resolve("checkout");
        Files.createDirectories(workspace);
        assertEquals(0, new ProcessBuilder("git", "init", "-q", workspace.toString()).start().waitFor());
        assertEquals(0, new ProcessBuilder("git", "-C", workspace.toString(), "symbolic-ref", "HEAD", "refs/heads/dev/mart/job_test").start().waitFor());
        assertEquals(0, new ProcessBuilder("git", "-C", workspace.toString(), "remote", "add", "origin", "https://github.com/example/repo.git").start().waitFor());
        Path fake = directory.resolve("fake-codex");
        Files.writeString(fake, "#!/bin/sh\ncat >/dev/null\ntouch \"$DARKM_DIR/agent-ran\"\nprintf completed > \"$DARKM_AGENT_STATUS_FILE\"\n");
        fake.toFile().setExecutable(true);
        for (String scenario : List.of("correct", "wrongBranch", "wrongRepo", "noCheckout", "script", "parallel")) {
            Result result = new Result();
            Path control = directory.resolve("verify-" + scenario);
            LocalWorkers.Step step = scenario.equals("script")
                    ? new LocalWorkers.Step("script", "darkm agent agent", null, null, null, 0)
                    : new LocalWorkers.Step("agent", null, "agent", null, null, 0);
            Map<String, String> env = new HashMap<>(Map.of("PATH", System.getenv().getOrDefault("PATH", "/usr/bin:/bin"),
                    "DARKM_JOB_ID", "job_test", "DARKM_BRANCH", scenario.equals("wrongBranch") || scenario.equals("parallel") ? "dev/mart/other" : "dev/mart/job_test",
                    "DARKM_REPO", scenario.equals("wrongRepo") ? "example/other" : "example/repo"));
            if (scenario.equals("parallel")) env.put("DARKM_WORKSPACE_BRANCH", "dev/mart/job_test");
            try (LocalWorkers workers = new LocalWorkers(1, result)) {
                workers.submit(new LocalWorkers.Run(scenario, scenario.equals("noCheckout") ? directory.resolve("empty") : workspace, control,
                        List.of(step), Map.of("agent", new LocalWorkers.Agent("Test", "", fake.toString())), env, 0, 5000));
                assertTrue(result.done.await(5, TimeUnit.SECONDS));
                boolean valid = scenario.equals("correct") || scenario.equals("script") || scenario.equals("parallel");
                assertEquals(valid ? "completed" : "failed", result.status, scenario);
                assertEquals(valid, Files.exists(control.resolve("agent-ran")), scenario);
            }
        }
    }

    @Test void cancelsAWorkingStep() throws Exception {
        Result result = new Result();
        try (LocalWorkers workers = new LocalWorkers(1, result)) {
            workers.submit(run(new LocalWorkers.Step("slow", "sleep 5", null, null, null, 0), 10000));
            assertTrue(result.started.await(2, TimeUnit.SECONDS));
            assertTrue(workers.cancel("test"));
            assertTrue(result.done.await(2, TimeUnit.SECONDS));
            assertEquals("cancelled", result.status);
        }
    }

    private LocalWorkers.Run run(LocalWorkers.Step step, long timeout) {
        return new LocalWorkers.Run("test", directory.resolve("work"), directory.resolve("control"), List.of(step), Map.of(),
                Map.of("PATH", System.getenv().getOrDefault("PATH", "/usr/bin:/bin")), 0, timeout);
    }

    private static class Result implements LocalWorkers.Listener {
        final CountDownLatch done = new CountDownLatch(1);
        final CountDownLatch started = new CountDownLatch(1);
        final List<String> lines = new ArrayList<>();
        volatile String status;
        public void stepStarted(String id, int index, String name) { started.countDown(); }
        public synchronized void output(String id, String line) { lines.add(line); }
        public void waiting(String id, int index, String message, String details) { done.countDown(); }
        public void finished(String id, String status, String message) { this.status = status; done.countDown(); }
    }
}
