package darkm;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import darkm.config.DarkMConfig;
import darkm.web.ConfigEndpoints;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedPipelineJobTest {
    @TempDir Path directory;

    @Test void removesOldFilePipelineJobsAndTheirHistoryWithoutDeletingWorkspace() throws Exception {
        Files.createDirectories(directory.resolve("factory"));
        Files.writeString(directory.resolve("config.yaml"), "server: {factory: factory, local_workers: 0}\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), directory.resolve("runner.yaml"));
        ObjectMapper json = new ObjectMapper();
        Path workspaceFile = directory.resolve("state/jobs/old/workspace/user-file");
        Files.createDirectories(workspaceFile.getParent());
        Files.writeString(workspaceFile, "keep");
        try (Store store = new Store(directory.resolve("history.db"))) {
            store.put("job", "old", json.createObjectNode().put("id", "old").put("pipeline", "default").put("state", "done"));
            store.put("run", "old-run", json.createObjectNode().put("id", "old-run").put("job_id", "old"));
            store.event("old-run", json.createObjectNode().put("type", "process.output"));
            store.put("foreman_gate", "gate", json.createObjectNode().put("id", "gate").put("job_id", "old"));
            store.put("recovery", "old-run", json.createObjectNode().put("run_id", "old-run").put("job_id", "old"));
            ObjectNode managed = json.createObjectNode().put("id", "managed").put("state", "done");
            managed.putObject("pipeline_snapshot").put("name", "Managed");
            store.put("job", "managed", managed);
            try (Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
                assertNull(store.get("job", "old"));
                assertNull(store.get("run", "old-run"));
                assertTrue(store.events("old-run", 0).isEmpty());
                assertNull(store.get("foreman_gate", "gate"));
                assertNull(store.get("recovery", "old-run"));
                assertNotNull(store.get("job", "managed"));
                assertEquals("keep", Files.readString(workspaceFile));
            }
        }
    }

    @Test void launchUsesPublishedSnapshotAndDoesNotListDrafts() throws Exception {
        Files.createDirectories(directory.resolve("factory/pipelines"));
        Files.writeString(directory.resolve("config.yaml"), "server:\n  factory: factory\n  local_workers: 0\ngithub:\n  repositories: [owner/test]\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        ObjectMapper json = new ObjectMapper();
        try (Store store = new Store(directory.resolve("data.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
            PipelineLibrary library = new PipelineLibrary(store);
            ObjectNode definition = (ObjectNode) json.readTree("""
                    {"name":"Example","start":"check","steps":[{"id":"check","name":"Check","type":"command","run":"echo one"}]}
                    """);
            String id = library.create(definition).path("id").asText();
            var endpoints = new ConfigEndpoints(config, store);
            assertTrue(endpoints.handle("GET", "/api/v1/pipelines", json.createObjectNode()).body().path("pipelines").isEmpty());
            ObjectNode unavailable = json.createObjectNode().put("pipeline", id).put("prompt", "Test");
            unavailable.putObject("vars").put("repo", "owner/test");
            assertThrows(IllegalArgumentException.class, () -> jobs.start(unavailable));
            unavailable.put("pipeline", "default");
            assertThrows(IllegalArgumentException.class, () -> jobs.start(unavailable));
            unavailable.remove("pipeline");
            assertThrows(IllegalArgumentException.class, () -> jobs.start(unavailable));
            library.publish(id);
            assertEquals(id, endpoints.handle("GET", "/api/v1/pipelines", json.createObjectNode()).body().path("pipelines").get(0).path("name").asText());
            ObjectNode request = json.createObjectNode().put("pipeline", id).put("prompt", "Test");
            request.putObject("vars").put("repo", "owner/test");
            ObjectNode job = jobs.start(request);
            ((ObjectNode) definition.path("steps").get(0)).put("run", "echo two");
            library.save(id, definition);
            library.publish(id);
            ObjectNode saved = store.get("job", job.path("id").asText());
            assertEquals(1, saved.path("pipeline_version").asInt());
            assertEquals("echo one", saved.path("pipeline_snapshot").path("steps").get(0).path("run").asText());
            assertEquals("check", saved.path("graph_state").path("cursor").asText());
        }
    }

    @Test void approvalResumesTheOriginallyPublishedGraph() throws Exception {
        Files.createDirectories(directory.resolve("factory/pipelines"));
        writeCheckoutScript();
        Files.writeString(directory.resolve("config.yaml"), "server:\n  factory: factory\n  local_workers: 1\ngithub:\n  repositories: [owner/test]\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        ObjectMapper json = new ObjectMapper();
        try (Store store = new Store(directory.resolve("approval.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
            PipelineLibrary library = new PipelineLibrary(store);
            ObjectNode definition = (ObjectNode) json.readTree("""
                    {"name":"Example","start":"first","steps":[
                      {"id":"first","name":"First","type":"command","run":"touch first","next":"approval"},
                      {"id":"approval","name":"Approval","type":"approval","message":"Continue?","outcomes":{"approved":"last","changes":"first","stop":null}},
                      {"id":"last","name":"Last","type":"command","run":"touch original"}]}
                    """);
            String pipeline = library.create(definition).path("id").asText();
            library.publish(pipeline);
            ObjectNode request = json.createObjectNode().put("pipeline", pipeline).put("prompt", "Test");
            request.putObject("vars").put("repo", "owner/test");
            String id = jobs.start(request).path("id").asText();
            waitForState(store, id, "waiting");
            ObjectNode waiting = store.get("job", id);
            Path plan = directory.resolve("state/jobs").resolve(id).resolve(waiting.path("work_directory").asText()).resolve("control/spec.md");
            Files.writeString(plan, "Review this plan");
            ObjectNode detail = (ObjectNode) jobs.handle("GET", "/api/v1/tickets/" + id, Map.of(), json.createObjectNode()).body();
            assertEquals("Review this plan", detail.path("ticket").path("gate").path("plan").asText());
            ((ObjectNode) definition.path("steps").get(2)).put("run", "touch changed");
            library.save(pipeline, definition);
            library.publish(pipeline);
            jobs.handle("POST", "/api/v1/tickets/" + id + "/approve", Map.of(), json.createObjectNode());
            waitForState(store, id, "done");
            ObjectNode job = store.get("job", id);
            Path workspace = directory.resolve("state/jobs").resolve(id).resolve(job.path("work_directory").asText()).resolve("workspace");
            assertTrue(Files.exists(workspace.resolve("original")));
            assertFalse(Files.exists(workspace.resolve("changed")));
            String oldDirectory = job.path("work_directory").asText();
            jobs.handle("POST", "/api/v1/tickets/" + id + "/rerun", Map.of(), json.createObjectNode());
            waitForState(store, id, "waiting");
            ObjectNode rerun = store.get("job", id);
            assertNotEquals(oldDirectory, rerun.path("work_directory").asText());
            assertEquals("approval", rerun.path("graph_state").path("cursor").asText());
        }
    }

    @Test void interruptedGraphWaitsForRetryAfterRestart() throws Exception {
        Files.createDirectories(directory.resolve("factory/pipelines"));
        Files.writeString(directory.resolve("config.yaml"), "server:\n  factory: factory\n  local_workers: 0\ngithub:\n  repositories: [owner/test]\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        ObjectMapper json = new ObjectMapper();
        try (Store store = new Store(directory.resolve("restart.db"))) {
            PipelineLibrary library = new PipelineLibrary(store);
            ObjectNode definition = (ObjectNode) json.readTree("""
                    {"name":"Example","start":"check","steps":[{"id":"check","name":"Check","type":"command","run":"echo one"}]}
                    """);
            String pipeline = library.create(definition).path("id").asText();
            library.publish(pipeline);
            String id;
            try (Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
                ObjectNode request = json.createObjectNode().put("pipeline", pipeline).put("prompt", "Test");
                request.putObject("vars").put("repo", "owner/test");
                id = jobs.start(request).path("id").asText();
                ObjectNode job = store.get("job", id);
                ((ObjectNode) job.path("graph_state")).put("status", "running");
                store.put("job", id, job);
                ObjectNode run = store.get("run", job.path("current_run").asText());
                run.put("status", "running");
                store.put("run", run.path("id").asText(), run);
            }
            try (Jobs restarted = new Jobs(store, config, directory.resolve("state"))) {
                ObjectNode job = store.get("job", id);
                assertEquals("waiting", job.path("state").asText());
                assertEquals("interrupted", job.path("graph_state").path("reason").asText());
                restarted.handle("POST", "/api/v1/tickets/" + id + "/retry-step", Map.of(), json.createObjectNode());
                assertEquals("ready", store.get("job", id).path("graph_state").path("status").asText());
            }
        }
    }

    @Test void pullRequestIsVisibleAtFinalApproval() throws Exception {
        Files.createDirectories(directory.resolve("factory/pipelines"));
        writeCheckoutScript();
        Files.writeString(directory.resolve("config.yaml"), "server:\n  factory: factory\n  local_workers: 1\ngithub:\n  repositories: [owner/test]\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        ObjectMapper json = new ObjectMapper();
        try (Store store = new Store(directory.resolve("pr.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
            PipelineLibrary library = new PipelineLibrary(store);
            ObjectNode definition = json.createObjectNode().put("name", "Example").put("start", "publish");
            var steps = definition.putArray("steps");
            steps.addObject().put("id", "publish").put("name", "Publish").put("type", "command")
                    .put("run", "printf '%s' '{\"url\":\"https://example.test/pr/123\"}' > \"$DARKM_DIR/ship.json\"").put("next", "approval");
            steps.addObject().put("id", "approval").put("name", "Review PR").put("type", "approval")
                    .putObject("outcomes").putNull("approved").put("changes", "publish").putNull("stop");
            String pipeline = library.create(definition).path("id").asText();
            library.publish(pipeline);
            ObjectNode request = json.createObjectNode().put("pipeline", pipeline).put("prompt", "Test");
            request.putObject("vars").put("repo", "owner/test");
            String id = jobs.start(request).path("id").asText();
            waitForState(store, id, "waiting");
            ObjectNode job = store.get("job", id);
            assertEquals("https://example.test/pr/123", job.path("pr_url").asText());
            assertTrue(job.path("gate").path("details").asText().contains("https://example.test/pr/123"));
            ObjectNode run = store.get("run", job.path("current_run").asText());
            assertTrue(run.path("stages").toString().contains("Publish"));
            assertTrue(store.events(run.path("id").asText(), 0).stream().anyMatch(event -> event.path("type").asText().equals("step.running")));
        }
    }

    private void writeCheckoutScript() throws Exception {
        Path scripts = directory.resolve("factory/scripts");
        Files.createDirectories(scripts);
        Path script = scripts.resolve("checkout.sh");
        Files.writeString(script, "#!/bin/sh\nset -e\ngit init -q -b \"$DARKM_BRANCH\"\ngit remote add origin https://github.com/owner/test.git\n");
        script.toFile().setExecutable(true);
    }

    private void waitForState(Store store, String id, String expected) throws Exception {
        for (int i = 0; i < 200; i++) {
            if (expected.equals(store.get("job", id).path("state").asText())) return;
            Thread.sleep(25);
        }
        fail("Job did not reach " + expected + ": " + store.get("job", id));
    }
}
