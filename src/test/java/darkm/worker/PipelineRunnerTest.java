package darkm.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class PipelineRunnerTest {
    @TempDir Path directory;

    @Test void jobChecksOutAndVerifiesWorkspaceBeforeRunning() throws Exception {
        Path workspace = directory.resolve("work");
        Path control = directory.resolve("control");
        Files.createDirectories(control.resolve("scripts"));
        Path checkout = control.resolve("scripts/checkout.sh");
        Files.writeString(checkout, "#!/bin/sh\nset -e\ngit init -q -b \"$DARKM_BRANCH\"\ngit remote add origin https://github.com/owner/repo.git\n");
        checkout.toFile().setExecutable(true);
        var graph = new ObjectMapper().readTree("""
                {"start":"one","steps":[{"id":"one","type":"command","run":"touch ran"}]}
                """);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>();
        try (PipelineRunner workers = new PipelineRunner(1, new PipelineRunner.Listener() {
            public void stateChanged(String id, ObjectNode value) {}
            public void output(String id, String line) {}
            public void finished(String id, String status, String message) { result.set(status + ":" + message); done.countDown(); }
        })) {
            workers.submit(new PipelineRunner.Run("job", workspace, control, graph, new PipelineGraph(graph).initialState(), Map.of(),
                    Map.of("PATH", "/usr/bin:/bin", "DARKM_JOB_ID", "job", "DARKM_REPO", "owner/repo", "DARKM_BRANCH", "dev/mart/job"), 10000));
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertEquals("completed:", result.get());
            assertTrue(Files.exists(workspace.resolve("ran")));
        }
    }

    @Test void resumeDoesNotUseParentRepositoryWhenCheckoutIsMissing() throws Exception {
        Path parent = directory.resolve("parent");
        Files.createDirectories(parent);
        git(parent, "init", "-b", "dev/mart/job");
        Path workspace = parent.resolve("workspace");
        Files.createDirectories(workspace);
        var graph = new ObjectMapper().readTree("""
                {"start":"one","steps":[{"id":"one","type":"command","run":"touch should-not-run"}]}
                """);
        ObjectNode state = new PipelineGraph(graph).initialState();
        state.putObject("stepProgress").put("previous", "completed");
        AtomicReference<String> result = new AtomicReference<>();
        try (PipelineRunner workers = new PipelineRunner(1, new PipelineRunner.Listener() {
            public void stateChanged(String id, ObjectNode value) {}
            public void output(String id, String line) {}
            public void finished(String id, String status, String message) { result.set(status + ":" + message); }
        })) {
            workers.submit(new PipelineRunner.Run("job", workspace, directory.resolve("control"), graph, state, Map.of(),
                    Map.of("PATH", "/usr/bin:/bin", "DARKM_JOB_ID", "job", "DARKM_REPO", "owner/repo", "DARKM_BRANCH", "dev/mart/job"), 10000));
            assertTrue(result.get().contains("checkout is missing"));
            assertFalse(Files.exists(workspace.resolve("should-not-run")));
        }
    }

    @Test void explicitCheckoutRunsOnceAsAGraphStep() throws Exception {
        Path workspace = directory.resolve("work");
        Path control = directory.resolve("control");
        Files.createDirectories(control.resolve("scripts"));
        Path checkout = control.resolve("scripts/checkout.sh");
        Files.writeString(checkout, "#!/bin/sh\nset -e\nprintf x >> \"$DARKM_DIR/checkout-count\"\ngit init -q -b \"$DARKM_BRANCH\"\ngit remote add origin https://github.com/owner/repo.git\n");
        checkout.toFile().setExecutable(true);
        var graph = new ObjectMapper().readTree("""
                {"start":"checkout","steps":[
                  {"id":"checkout","type":"command","run":"checkout.sh","next":"work"},
                  {"id":"work","type":"command","run":"touch ran"}]}
                """);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<ObjectNode> saved = new AtomicReference<>();
        AtomicReference<String> result = new AtomicReference<>();
        try (PipelineRunner workers = new PipelineRunner(1, new PipelineRunner.Listener() {
            public void stateChanged(String id, ObjectNode value) { saved.set(value); }
            public void output(String id, String line) {}
            public void finished(String id, String status, String message) { result.set(status + ":" + message); done.countDown(); }
        })) {
            workers.submit(new PipelineRunner.Run("job", workspace, control, graph, new PipelineGraph(graph).initialState(), Map.of(),
                    Map.of("PATH", "/usr/bin:/bin", "DARKM_JOB_ID", "job", "DARKM_REPO", "owner/repo", "DARKM_BRANCH", "dev/mart/job"), 10000));
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertEquals("completed:", result.get());
            assertEquals("x", Files.readString(control.resolve("checkout-count")));
            assertEquals("completed", saved.get().path("stepProgress").path("checkout").asText());
            assertTrue(Files.exists(workspace.resolve("ran")));
        }
    }

    @Test void jobRejectsCheckoutOnAnotherBranch() throws Exception {
        Path workspace = directory.resolve("work");
        Files.createDirectories(workspace);
        git(workspace, "init", "-b", "dev/mart/other");
        git(workspace, "remote", "add", "origin", "https://github.com/owner/repo.git");
        var graph = new ObjectMapper().readTree("""
                {"start":"one","steps":[{"id":"one","type":"command","run":"touch should-not-run"}]}
                """);
        AtomicReference<String> result = new AtomicReference<>();
        try (PipelineRunner workers = new PipelineRunner(1, new PipelineRunner.Listener() {
            public void stateChanged(String id, ObjectNode value) {}
            public void output(String id, String line) {}
            public void finished(String id, String status, String message) { result.set(status + ":" + message); }
        })) {
            workers.submit(new PipelineRunner.Run("job", workspace, directory.resolve("control"), graph,
                    new PipelineGraph(graph).initialState(), Map.of(),
                    Map.of("PATH", "/usr/bin:/bin", "DARKM_JOB_ID", "job", "DARKM_REPO", "owner/repo", "DARKM_BRANCH", "dev/mart/job"), 10000));
            assertTrue(result.get().contains("wrong branch"));
            assertFalse(Files.exists(workspace.resolve("should-not-run")));
        }
    }

    @Test void parallelWorkspacesPreserveDirtyFilesAndReachIntegration() throws Exception {
        Path workspace = directory.resolve("work");
        Files.createDirectories(workspace);
        git(workspace, "init", "-b", "dev/mart/parallel-test");
        git(workspace, "config", "user.name", "DarkM test");
        git(workspace, "config", "user.email", "test@example.invalid");
        Files.writeString(workspace.resolve("base"), "base");
        git(workspace, "add", "base");
        git(workspace, "commit", "-m", "#1: Create baseline so parallel work can be tested");
        var graph = new ObjectMapper().readTree("""
                {"start":"both","steps":[
                  {"id":"both","type":"parallel","branches":["backend","frontend"],"next":"gate"},
                  {"id":"backend","type":"command","run":"printf backend > backend.txt"},
                  {"id":"frontend","type":"command","run":"printf frontend > frontend.txt"},
                  {"id":"gate","type":"approval","outcomes":{"approved":"join","changes":"both","stop":null}},
                  {"id":"join","type":"command","run":"cp \\\"$DARKM_PARALLEL_BACKEND/backend.txt\\\" . && cp \\\"$DARKM_PARALLEL_FRONTEND/frontend.txt\\\" ."}
                ]}
                """);
        ObjectNode state = new PipelineGraph(graph).initialState();
        CountDownLatch done = new CountDownLatch(1);
        CountDownLatch waiting = new CountDownLatch(1);
        AtomicReference<ObjectNode> saved = new AtomicReference<>();
        AtomicReference<String> result = new AtomicReference<>();
        PipelineRunner.Listener listener = new PipelineRunner.Listener() {
            public void stateChanged(String id, ObjectNode value) { saved.set(value); if (value.path("status").asText().equals("waiting")) waiting.countDown(); }
            public void output(String id, String line) {}
            public void finished(String id, String status, String message) { result.set(status + ":" + message); done.countDown(); }
        };
        try (PipelineRunner workers = new PipelineRunner(2, listener)) {
            workers.submit(new PipelineRunner.Run("job", workspace, directory.resolve("control"), graph, state, Map.of(),
                    Map.of("PATH", System.getenv().getOrDefault("PATH", "/usr/bin:/bin")), 10000));
            assertTrue(waiting.await(10, TimeUnit.SECONDS));
        }
        ObjectNode resumed = saved.get().deepCopy();
        new PipelineGraph(graph).decide(resumed, "approved", "");
        try (PipelineRunner workers = new PipelineRunner(2, listener)) {
            workers.submit(new PipelineRunner.Run("job", workspace, directory.resolve("control"), graph, resumed, Map.of(),
                    Map.of("PATH", System.getenv().getOrDefault("PATH", "/usr/bin:/bin")), 10000));
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertEquals("completed:", result.get());
            assertTrue(Files.exists(Path.of(saved.get().path("workspaces").path("backend").asText()).resolve("backend.txt")));
            assertTrue(Files.exists(Path.of(saved.get().path("workspaces").path("frontend").asText()).resolve("frontend.txt")));
            assertEquals("backend", Files.readString(workspace.resolve("backend.txt")));
            assertEquals("frontend", Files.readString(workspace.resolve("frontend.txt")));
        }
    }

    @Test void timeoutAppliesAcrossSteps() throws Exception {
        var graph = new ObjectMapper().readTree("""
                {"start":"one","steps":[
                  {"id":"one","type":"command","run":"sleep 0.3","next":"two"},
                  {"id":"two","type":"command","run":"sleep 1"}
                ]}
                """);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>();
        try (PipelineRunner workers = new PipelineRunner(1, new PipelineRunner.Listener() {
            public void stateChanged(String id, ObjectNode value) {}
            public void output(String id, String line) {}
            public void finished(String id, String status, String message) { result.set(status); done.countDown(); }
        })) {
            workers.submit(new PipelineRunner.Run("timeout", directory.resolve("work"), directory.resolve("control"), graph,
                    new PipelineGraph(graph).initialState(), Map.of(), Map.of("PATH", "/usr/bin:/bin"), 500));
            assertTrue(done.await(3, TimeUnit.SECONDS));
            assertEquals("timed_out", result.get());
        }
    }

    @Test void exhaustedBudgetDoesNotBecomeUnlimitedOnResume() throws Exception {
        var graph = new ObjectMapper().readTree("""
                {"start":"one","steps":[{"id":"one","type":"command","run":"touch should-not-run"}]}
                """);
        ObjectNode state = new PipelineGraph(graph).initialState().put("remainingTimeoutMillis", 0);
        AtomicReference<String> result = new AtomicReference<>();
        try (PipelineRunner workers = new PipelineRunner(1, new PipelineRunner.Listener() {
            public void stateChanged(String id, ObjectNode value) {}
            public void output(String id, String line) {}
            public void finished(String id, String status, String message) { result.set(status); }
        })) {
            workers.submit(new PipelineRunner.Run("expired", directory.resolve("work"), directory.resolve("control"), graph,
                    state, Map.of(), Map.of("PATH", "/usr/bin:/bin"), 500));
            assertEquals("timed_out", result.get());
            assertFalse(Files.exists(directory.resolve("work/should-not-run")));
        }
    }

    @Test void cancelDoesNotWaitForStateCallback() throws Exception {
        var graph = new ObjectMapper().readTree("""
                {"start":"one","steps":[{"id":"one","type":"command","run":"sleep 0.2"}]}
                """);
        Object monitor = new Object();
        CountDownLatch callback = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        try (PipelineRunner workers = new PipelineRunner(1, new PipelineRunner.Listener() {
            public void stateChanged(String id, ObjectNode value) {
                if (value.path("status").asText().equals("completed")) {
                    callback.countDown();
                    synchronized (monitor) { }
                }
            }
            public void output(String id, String line) {}
            public void finished(String id, String status, String message) { done.countDown(); }
        })) {
            workers.submit(new PipelineRunner.Run("cancel", directory.resolve("work"), directory.resolve("control"), graph,
                    new PipelineGraph(graph).initialState(), Map.of(), Map.of("PATH", "/usr/bin:/bin"), 5000));
            synchronized (monitor) {
                assertTrue(callback.await(2, TimeUnit.SECONDS));
                assertTrue(workers.cancel("cancel"));
            }
            assertTrue(done.await(2, TimeUnit.SECONDS));
        }
    }

    private static void git(Path dir, String... args) throws Exception {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        Process process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);
    }
}
