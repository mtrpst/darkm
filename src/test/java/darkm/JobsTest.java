package darkm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import darkm.config.DarkMConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class JobsTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();

    @Test void jobWaitsForApprovalAndContinues() throws Exception {
        Files.createDirectories(directory.resolve("factory/pipelines"));
        Files.writeString(directory.resolve("config.yaml"), "server:\n  factory: factory\n  local_workers: 1\ngithub:\n  repositories: [owner/test]\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        Files.writeString(directory.resolve("factory/pipelines/default.yaml"), """
                steps:
                  - name: first
                    run: echo before
                  - name: approve
                    gate:
                      message: Continue?
                  - name: last
                    run: echo after
                """);
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        try (Store store = new Store(directory.resolve("data.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
            ObjectNode request = json.createObjectNode().put("key", "one").put("pipeline", "default").put("prompt", "Test");
            request.putObject("vars").put("repo", "owner/test");
            String id = jobs.start(request).path("id").asText();
            assertEquals(id, jobs.start(request).path("id").asText());
            waitForState(store, id, "waiting");
            jobs.handle("POST", "/api/v1/tickets/" + id + "/approve", Map.of(), json.createObjectNode());
            waitForState(store, id, "done");
            assertEquals(2, store.list("run").size());
        }
    }

    @Test void jobPassesFactoryRulesAndPromptToCodex() throws Exception {
        Files.createDirectories(directory.resolve("factory/pipelines"));
        Files.createDirectories(directory.resolve("factory/agents"));
        Files.createDirectories(directory.resolve("factory/prompts"));
        Files.createDirectories(directory.resolve("bin"));
        Files.writeString(directory.resolve("config.yaml"), "server:\n  factory: factory\n  local_workers: 1\ngithub:\n  repositories: [owner/test]\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        Files.writeString(directory.resolve("factory/pipelines/default.yaml"), "steps:\n  - name: implement\n    agent: implement\n");
        Files.writeString(directory.resolve("factory/prompts/rules.md"), "Factory rules\n");
        Path codex = directory.resolve("bin/codex");
        Files.writeString(codex, "#!/bin/sh\ncat > \"$DARKM_DIR/received.txt\"\n");
        codex.toFile().setExecutable(true);
        Files.writeString(directory.resolve("factory/agents/implement.md"), "---\nharness: codex\ncommand: " + codex + "\n---\nAgent instructions\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        try (Store store = new Store(directory.resolve("data.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
            ObjectNode request = json.createObjectNode().put("key", "codex").put("pipeline", "default").put("prompt", "Make a change");
            request.putObject("vars").put("repo", "owner/test");
            String id = jobs.start(request).path("id").asText();
            waitForState(store, id, "done");
            ObjectNode job = store.get("job", id);
            Path received = directory.resolve("state/jobs").resolve(id).resolve(job.path("work_directory").asText()).resolve("control/received.txt");
            String prompt = Files.readString(received);
            assertTrue(prompt.contains("Factory rules"));
            assertTrue(prompt.contains("Agent instructions"));
            assertTrue(prompt.contains("Make a change"));
        }
    }

    @Test void queuedJobStartsWhenWorkersAreEnabledAfterRestart() throws Exception {
        Files.createDirectories(directory.resolve("factory/pipelines"));
        Path configFile = directory.resolve("config.yaml");
        Files.writeString(configFile, "server:\n  factory: factory\n  local_workers: 0\ngithub:\n  repositories: [owner/test]\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        Files.writeString(directory.resolve("factory/pipelines/default.yaml"), "steps:\n  - name: test\n    run: echo done\n");
        try (Store store = new Store(directory.resolve("data.db"))) {
            DarkMConfig config = DarkMConfig.load(configFile, Path.of("runner.yaml"));
            ObjectNode request = json.createObjectNode().put("key", "queued").put("pipeline", "default").put("prompt", "Test");
            request.putObject("vars").put("repo", "owner/test");
            String id;
            try (Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
                id = jobs.start(request).path("id").asText();
                assertEquals("queued", store.list("run").getFirst().path("status").asText());
            }
            Files.writeString(configFile, "server:\n  factory: factory\n  local_workers: 1\ngithub:\n  repositories: [owner/test]\n");
            try (Jobs jobs = new Jobs(store, DarkMConfig.load(configFile, Path.of("runner.yaml")), directory.resolve("state"))) {
                waitForState(store, id, "done");
            }
        }
    }

    private void waitForState(Store store, String id, String expected) throws Exception {
        for (int attempt = 0; attempt < 100; attempt++) {
            if (expected.equals(store.get("job", id).path("state").asText())) return;
            Thread.sleep(25);
        }
        fail("Job did not reach " + expected + ": " + store.get("job", id));
    }
}
