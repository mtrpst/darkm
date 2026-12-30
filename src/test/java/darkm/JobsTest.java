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
        createCheckout();
        Files.writeString(directory.resolve("config.yaml"), "server:\n  factory: factory\n  local_workers: 1\ngithub:\n  repositories: [owner/test]\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        try (Store store = new Store(directory.resolve("data.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
            String pipeline = publish(store, """
                    {"name":"Approval","start":"first","steps":[
                      {"id":"first","name":"first","type":"command","run":"echo before","next":"approve"},
                      {"id":"approve","name":"approve","type":"approval","message":"Continue?","outcomes":{"approved":"last","changes":"first","stop":null}},
                      {"id":"last","name":"last","type":"command","run":"echo after"}]}
                    """);
            ObjectNode request = json.createObjectNode().put("key", "one").put("pipeline", pipeline).put("prompt", "Test");
            request.putObject("vars").put("repo", "owner/test");
            String id = jobs.start(request).path("id").asText();
            assertEquals("github", store.get("job", id).path("provider").asText());
            assertEquals(id, jobs.start(request).path("id").asText());
            waitForState(store, id, "waiting");
            ObjectNode waiting = store.get("job", id);
            Path plan = directory.resolve("state/jobs").resolve(id).resolve(waiting.path("work_directory").asText()).resolve("control/spec.md");
            Files.writeString(plan, "Plan to review");
            ObjectNode detail = (ObjectNode) jobs.handle("GET", "/api/v1/tickets/" + id, Map.of(), json.createObjectNode()).body();
            assertEquals("Plan to review", detail.path("ticket").path("gate").path("plan").asText());
            assertFalse(store.get("job", id).path("gate").has("plan"));
            Files.delete(plan);
            Files.createSymbolicLink(plan, directory.resolve("config.yaml"));
            detail = (ObjectNode) jobs.handle("GET", "/api/v1/tickets/" + id, Map.of(), json.createObjectNode()).body();
            assertFalse(detail.path("ticket").path("gate").has("plan"));
            ObjectNode expected = json.createObjectNode().put("expected_run", waiting.path("current_run").asText())
                    .put("expected_gate_waiting_since", waiting.path("gate").path("waiting_since").asText())
                    .put("expected_gate_index", waiting.path("gate").path("index").asInt());
            ObjectNode stale = expected.deepCopy().put("expected_run", "old-run");
            assertThrows(IllegalArgumentException.class, () -> jobs.handle("POST", "/api/v1/tickets/" + id + "/approve", Map.of(), stale));
            assertEquals("waiting", store.get("job", id).path("state").asText());
            jobs.handle("POST", "/api/v1/tickets/" + id + "/approve", Map.of(), expected);
            waitForState(store, id, "done");
            assertEquals("resolved", store.list("foreman_gate").getFirst().path("status").asText());
            assertEquals(2, store.list("run").size());
        }
    }

    @Test void azureTargetAndProviderAreStoredOnTheJob() throws Exception {
        Files.writeString(directory.resolve("config.yaml"), """
                server:
                  factory: factory
                  local_workers: 0
                azure_devops:
                  organization: example
                  projects:
                    Velos:
                      repositories: [yocto]
                """);
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        try (Store store = new Store(directory.resolve("azure-target.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
            String pipeline = publish(store, """
                    {"name":"Azure","start":"work","steps":[{"id":"work","name":"work","type":"command","run":"echo done"}]}
                    """);
            ObjectNode request = json.createObjectNode().put("provider", "azure_devops").put("project", "Velos")
                    .put("pipeline", pipeline).put("prompt", "Use the selected Azure target");
            request.putObject("vars").put("repo", "yocto");
            ObjectNode job = jobs.start(request);
            assertEquals("azure_devops", job.path("provider").asText());
            assertEquals("Velos", job.path("project").asText());
            assertEquals("yocto", job.path("repo").asText());
            Path workspace = directory.resolve("state/jobs").resolve(job.path("id").asText()).resolve(job.path("work_directory").asText()).resolve("workspace");
            Files.createDirectories(workspace);
            ObjectNode failed = store.get("job", job.path("id").asText()).put("state", "failed");
            store.put("job", job.path("id").asText(), failed);
            ObjectNode run = store.list("run").getFirst().put("status", "failed").put("current_step", "work");
            store.put("run", run.path("id").asText(), run);
            assertThrows(IllegalArgumentException.class, () -> jobs.handle("POST", "/api/v1/tickets/" + job.path("id").asText() + "/rerun", Map.of(), json.createObjectNode().put("from_step", "work")));
            jobs.handle("POST", "/api/v1/tickets/" + job.path("id").asText() + "/rerun", Map.of(), json.createObjectNode());
            ObjectNode retried = store.get("job", job.path("id").asText());
            assertEquals("azure_devops", retried.path("provider").asText());
            assertEquals("Velos", retried.path("project").asText());
            assertEquals("yocto", retried.path("repo").asText());
            assertThrows(IllegalArgumentException.class, () -> {
                ObjectNode invalid = request.deepCopy();
                invalid.put("project", "Other");
                jobs.start(invalid);
            });
        }
    }

    @Test void foremanOnlyStartsAnApprovedProposalOnce() throws Exception {
        createCheckout();
        Files.writeString(directory.resolve("config.yaml"), "server: {factory: factory}\ngithub: {repositories: [owner/test]}\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        try (Store store = new Store(directory.resolve("data.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"));
             Foreman foreman = new Foreman(store, new ForemanActions(jobs))) {
            String pipeline = publish(store, """
                    {"name":"Check","start":"test","steps":[{"id":"test","name":"test","type":"command","run":"echo done"}]}
                    """);
            var proposals = json.createArrayNode();
            proposals.addObject().put("type", "start").put("repo", "owner/test").put("pipeline", pipeline)
                    .put("task", "Check").put("model", "test-model");
            foreman.propose(proposals);
            String id = foreman.get().path("proposals").fieldNames().next();
            assertTrue(store.list("job").isEmpty());
            foreman.decide(id, true);
            assertThrows(IllegalArgumentException.class, () -> foreman.decide(id, true));
            assertEquals(1, store.list("job").size());
            assertEquals("test-model", store.list("job").getFirst().path("request").path("model").asText());
            waitForState(store, store.list("job").getFirst().path("id").asText(), "done");
        }
    }

    @Test void foremanDoesNotCreateManualMemoryProposals() throws Exception {
        try (Store store = new Store(directory.resolve("data.db")); Foreman foreman = new Foreman(store, null)) {
            foreman.propose(json.readTree("""
                    [{"type":"memory","text":"Keep plans concise."}]
                    """));
            assertTrue(foreman.get().path("proposals").isEmpty());
            assertNull(store.get("setting", "foreman_memory"));
        }
    }

    @Test void foremanShowsOnlyMessagesFromCurrentShift() throws Exception {
        try (Store store = new Store(directory.resolve("data.db"))) {
            store.put("setting", "foreman_thread", json.createObjectNode().put("id", "thread")
                    .put("shift_started_at", "2026-12-22T12:00:00Z"));
            store.put("foreman_message", "before", json.createObjectNode().put("role", "user")
                    .put("text", "Earlier shift").put("created_at", "2026-12-22T11:59:00Z"));
            store.put("foreman_message", "after", json.createObjectNode().put("role", "user")
                    .put("text", "Current shift").put("created_at", "2026-12-22T12:01:00Z"));
            try (Foreman foreman = new Foreman(store, null)) {
                assertEquals(1, foreman.get().path("messages").size());
                assertEquals("Current shift", foreman.get().path("messages").get(0).path("text").asText());
            }
        }
    }

    @Test void foremanRetryAcceptsOnlyExistingFailedJobIds() throws Exception {
        Files.writeString(directory.resolve("config.yaml"), "server:\n  factory: factory\n  local_workers: 0\ngithub:\n  repositories: [owner/test]\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        try (Store store = new Store(directory.resolve("data.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
            ForemanActions actions = new ForemanActions(jobs);
            assertThrows(IllegalArgumentException.class, () -> actions.execute(Map.of("type", "retry", "job_id", "../other", "step", "test")));
        }
    }

    @Test void jobPassesFactoryRulesAndPromptToCodex() throws Exception {
        createCheckout();
        Files.createDirectories(directory.resolve("factory/agents"));
        Files.createDirectories(directory.resolve("factory/prompts"));
        Files.createDirectories(directory.resolve("bin"));
        Files.writeString(directory.resolve("config.yaml"), "server:\n  factory: factory\n  local_workers: 1\ngithub:\n  repositories: [owner/test]\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        Files.writeString(directory.resolve("factory/prompts/rules.md"), "Factory rules\n");
        Path codex = directory.resolve("bin/codex");
        Files.writeString(codex, "#!/bin/sh\nprintf '%s\\n' \"$@\" > \"$DARKM_DIR/arguments.txt\"\ncat > \"$DARKM_DIR/received.txt\"\nprintf completed > \"$DARKM_AGENT_STATUS_FILE\"\n");
        codex.toFile().setExecutable(true);
        Files.writeString(directory.resolve("factory/agents/implement.md"), "---\nharness: codex\ncommand: " + codex + "\n---\nAgent instructions\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        try (Store store = new Store(directory.resolve("data.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
            String pipeline = publish(store, """
                    {"name":"Implement","start":"implement","steps":[{"id":"implement","name":"implement","type":"agent","agent":"implement"}]}
                    """);
            ObjectNode request = json.createObjectNode().put("key", "codex").put("pipeline", pipeline).put("prompt", "Make a change");
            request.putObject("vars").put("repo", "owner/test");
            String id = jobs.start(request).path("id").asText();
            waitForState(store, id, "done");
            ObjectNode job = store.get("job", id);
            Path received = directory.resolve("state/jobs").resolve(id).resolve(job.path("work_directory").asText()).resolve("control/received.txt");
            Path arguments = received.resolveSibling("arguments.txt");
            String prompt = Files.readString(received);
            String codexArguments = Files.readString(arguments);
            assertTrue(prompt.contains("Factory rules"));
            assertTrue(prompt.contains("Agent instructions"));
            assertTrue(prompt.contains("Make a change"));
            assertTrue(codexArguments.contains("-c\nmodel_reasoning_effort=\"xhigh\""));
            try (Foreman foreman = new Foreman(store, new ForemanActions(jobs))) {
                var proposals = json.createArrayNode();
                proposals.addObject().put("type", "start").put("repo", "owner/test").put("pipeline", pipeline)
                        .put("task", "Another change").put("model", "test-model").put("effort", "high");
                foreman.propose(proposals);
                String proposalId = foreman.get().path("proposals").fieldNames().next();
                foreman.decide(proposalId, true);
                ObjectNode proposed = store.list("job").stream().filter(item -> item.path("source").asText().equals("foreman")).findFirst().orElseThrow();
                String proposedId = proposed.path("id").asText();
                waitForState(store, proposedId, "done");
                Path proposedArguments = directory.resolve("state/jobs").resolve(proposedId).resolve(proposed.path("work_directory").asText()).resolve("control/arguments.txt");
                String selectedArguments = Files.readString(proposedArguments);
                assertTrue(selectedArguments.contains("--model\ntest-model"));
                assertTrue(selectedArguments.contains("-c\nmodel_reasoning_effort=\"high\""));
            }
        }
    }

    @Test void queuedJobStartsWhenWorkersAreEnabledAfterRestart() throws Exception {
        createCheckout();
        Path configFile = directory.resolve("config.yaml");
        Files.writeString(configFile, "server:\n  factory: factory\n  local_workers: 0\ngithub:\n  repositories: [owner/test]\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        try (Store store = new Store(directory.resolve("data.db"))) {
            DarkMConfig config = DarkMConfig.load(configFile, Path.of("runner.yaml"));
            String pipeline = publish(store, """
                    {"name":"Test","start":"test","steps":[{"id":"test","name":"test","type":"command","run":"echo done"}]}
                    """);
            ObjectNode request = json.createObjectNode().put("key", "queued").put("pipeline", pipeline).put("prompt", "Test");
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

    private String publish(Store store, String definition) throws Exception {
        PipelineLibrary library = new PipelineLibrary(store);
        String id = library.create((ObjectNode) json.readTree(definition)).path("id").asText();
        library.publish(id);
        return id;
    }

    private void createCheckout() throws Exception {
        Path scripts = directory.resolve("factory/scripts");
        Files.createDirectories(scripts);
        Path checkout = scripts.resolve("checkout.sh");
        Files.writeString(checkout, "#!/bin/sh\nset -e\ngit init -q -b \"$DARKM_BRANCH\"\ngit remote add origin \"https://github.com/$DARKM_REPO\"\n");
        checkout.toFile().setExecutable(true);
    }

    private void waitForState(Store store, String id, String expected) throws Exception {
        for (int attempt = 0; attempt < 400; attempt++) {
            if (expected.equals(store.get("job", id).path("state").asText())) return;
            Thread.sleep(25);
        }
        fail("Job did not reach " + expected + ": " + store.get("job", id));
    }
}
