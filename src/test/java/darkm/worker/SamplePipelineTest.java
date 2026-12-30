package darkm.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SamplePipelineTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();

    @Test void reviewRemovesStaleVerdictAndRoutesOnlyAfterFreshVerdict() throws Exception {
        Path control = directory.resolve("control");
        Path scripts = control.resolve("scripts");
        Files.createDirectories(scripts);
        Files.copy(Path.of("factory/scripts/review.sh"), scripts.resolve("review.sh"));
        scripts.resolve("review.sh").toFile().setExecutable(true);
        Files.writeString(control.resolve("review.json"), "{\"verdict\":\"accepted\"}");
        Path fakeAgent = directory.resolve("fake-agent");
        executable(fakeAgent, "#!/bin/sh\ncat >/dev/null\nif [ -f \"$DARKM_DIR/write-review\" ]; then printf '%s' '{\"verdict\":\"accepted\"}' > \"$DARKM_DIR/review.json\"; fi\nprintf completed > \"$DARKM_AGENT_STATUS_FILE\"\n");
        ObjectNode graph = json.createObjectNode().put("start", "review");
        ObjectNode review = sampleStep("review").deepCopy();
        review.putObject("outcomes").putNull("accepted");
        graph.putArray("steps").add(review);
        PipelineGraph scheduler = new PipelineGraph(graph);
        AtomicReference<ObjectNode> saved = new AtomicReference<>();
        CountDownLatch waiting = new CountDownLatch(1), done = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>();
        PipelineRunner.Listener listener = new PipelineRunner.Listener() {
            public void stateChanged(String id, ObjectNode state) { saved.set(state); if (state.path("status").asText().equals("waiting")) waiting.countDown(); }
            public void output(String id, String line) {}
            public void finished(String id, String status, String message) { result.set(status); done.countDown(); }
        };
        Map<String, StepRunner.Agent> agents = Map.of("review", new StepRunner.Agent("Review", "", fakeAgent.toString()));
        Map<String, String> env = Map.of("PATH", System.getenv().getOrDefault("PATH", "/usr/bin:/bin"));
        try (PipelineRunner workers = new PipelineRunner(1, listener)) {
            workers.submit(new PipelineRunner.Run("review1", directory.resolve("work"), control, graph, scheduler.initialState(), agents, env, 10000));
            assertTrue(waiting.await(10, TimeUnit.SECONDS));
            assertEquals("step_failed", saved.get().path("reason").asText());
            assertFalse(Files.exists(control.resolve("review.json")));
        }
        Files.createFile(control.resolve("write-review"));
        ObjectNode state = saved.get().deepCopy();
        scheduler.retry(state);
        try (PipelineRunner workers = new PipelineRunner(1, listener)) {
            workers.submit(new PipelineRunner.Run("review2", directory.resolve("work"), control, graph, state, agents, env, 10000));
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertEquals("completed", result.get());
            assertEquals("accepted", Files.readString(control.resolve("outcome.txt")).trim());
        }
    }

    @Test void githubPublishRecordsPullRequestForApproval() throws Exception {
        Path control = directory.resolve("control");
        Path scripts = control.resolve("scripts");
        Files.createDirectories(scripts);
        executable(scripts.resolve("publish.sh"), "#!/bin/sh\nexit 0\n");
        executable(scripts.resolve("gh"), "#!/bin/sh\nprintf '%s' '{\"url\":\"https://example.test/pr/123\",\"number\":123,\"headRefOid\":\"abc\"}'\n");
        ObjectNode graph = json.createObjectNode().put("start", "publish");
        ObjectNode publish = sampleStep("publish").deepCopy();
        publish.remove("next");
        graph.putArray("steps").add(publish);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>();
        try (PipelineRunner workers = new PipelineRunner(1, new PipelineRunner.Listener() {
            public void stateChanged(String id, ObjectNode state) {}
            public void output(String id, String line) {}
            public void finished(String id, String status, String message) { result.set(status + ":" + message); done.countDown(); }
        })) {
            workers.submit(new PipelineRunner.Run("publish", directory.resolve("work"), control, graph,
                    new PipelineGraph(graph).initialState(), Map.of(), Map.of("PATH", "/usr/bin:/bin", "DARKM_PROVIDER", "github", "DARKM_BRANCH", "dev/mart/test"), 10000));
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertEquals("completed:", result.get());
            assertEquals("https://example.test/pr/123", json.readTree(control.resolve("ship.json").toFile()).path("url").asText());
        }
    }

    @Test void blockedIntegrationShowsLastExplanationAtAttemptLimit() throws Exception {
        Path fakeAgent = directory.resolve("fake-agent");
        executable(fakeAgent, "#!/bin/sh\ncat >/dev/null\necho 'Conflict in shared.txt needs a decision'\nprintf blocked > \"$DARKM_OUTCOME_FILE\"\nprintf completed > \"$DARKM_AGENT_STATUS_FILE\"\n");
        JsonNode graph = json.readTree("""
                {"start":"integrate","steps":[{"id":"integrate","type":"agent","agent":"integrator","maxAttempts":2,"outcomes":{"blocked":"integrate","integrated":null}}]}
                """);
        CountDownLatch waiting = new CountDownLatch(1);
        AtomicReference<ObjectNode> saved = new AtomicReference<>();
        try (PipelineRunner workers = new PipelineRunner(1, new PipelineRunner.Listener() {
            public void stateChanged(String id, ObjectNode state) { saved.set(state); if (state.path("status").asText().equals("waiting")) waiting.countDown(); }
            public void output(String id, String line) {}
            public void finished(String id, String status, String message) {}
        })) {
            workers.submit(new PipelineRunner.Run("blocked", directory.resolve("work"), directory.resolve("control"), graph,
                    new PipelineGraph(graph).initialState(), Map.of("integrator", new StepRunner.Agent("Integrate", "", fakeAgent.toString())),
                    Map.of("PATH", "/usr/bin:/bin"), 10000));
            assertTrue(waiting.await(10, TimeUnit.SECONDS));
            assertEquals("attempt_limit", saved.get().path("reason").asText());
            assertTrue(saved.get().path("message").asText().contains("Conflict in shared.txt needs a decision"));
            assertEquals(2, saved.get().path("attempts").path("integrate").asInt());
        }
    }

    private ObjectNode sampleStep(String id) throws Exception {
        try (var input = getClass().getResourceAsStream("/development-pipeline.json")) {
            for (JsonNode step : json.readTree(input).path("steps")) if (id.equals(step.path("id").asText())) return (ObjectNode) step;
        }
        throw new IllegalStateException("Missing sample step " + id);
    }

    private static void executable(Path path, String content) throws Exception {
        Files.writeString(path, content);
        assertTrue(path.toFile().setExecutable(true));
    }
}
