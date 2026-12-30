package darkm.automation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import darkm.Store;
import darkm.config.Factory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class AutomationsTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();

    @Test void manualRunsKeepOneActiveJobAndShowItsStatus() throws Exception {
        Factory factory = factory();
        try (Store store = new Store(directory.resolve("jobs.db"))) {
            publishPipeline(store);
            AtomicInteger count = new AtomicInteger();
            try (Automations automations = new Automations(store, factory, request -> createJob(store, count, request))) {
                ObjectNode body = automation("nightly", "");
                assertEquals(201, automations.handle("POST", "/api/v1/automations", body).status());
                assertEquals("Default", automations.handle("GET", "/api/v1/automations", null).body()
                        .path("automations").get(0).path("pipeline_display_name").asText());
                var first = automations.handle("POST", "/api/v1/automations/nightly/run", json.createObjectNode());
                assertEquals(201, first.status());
                assertEquals("web", first.body().path("source").asText());
                var repeated = automations.handle("POST", "/api/v1/automations/nightly/run", json.createObjectNode());
                assertEquals(200, repeated.status());
                assertEquals(first.body().path("id"), repeated.body().path("id"));
                assertEquals(1, count.get());
                assertEquals(first.body().path("id"), automations.handle("GET", "/api/v1/automations", null).body()
                        .path("automations").get(0).path("last_ticket").path("id"));
                ObjectNode job = store.get("job", first.body().path("id").asText());
                job.put("state", "done");
                store.put("job", job.path("id").asText(), job);
                ObjectNode override = json.createObjectNode().put("prompt", "Different task");
                assertEquals(201, automations.handle("POST", "/api/v1/automations/nightly/run", override).status());
                assertEquals("Original task", automations.handle("GET", "/api/v1/automations", null).body()
                        .path("automations").get(0).path("prompt").asText());
            }
        }
    }

    @Test void scheduledRunsWaitUntilExistingJobFinishes() throws Exception {
        Factory factory = factory();
        try (Store store = new Store(directory.resolve("jobs.db"))) {
            publishPipeline(store);
            AtomicInteger count = new AtomicInteger();
            try (Automations automations = new Automations(store, factory, request -> createJob(store, count, request))) {
                automations.handle("POST", "/api/v1/automations", automation("nightly", "* * * * *"));
                store.put("automation_schedule", "nightly", json.createObjectNode()
                        .put("next_due", Instant.now().minusSeconds(10).toString()).put("schedule", "* * * * *").put("timezone", "UTC"));
                automations.checkSchedules();
                assertEquals(1, count.get());
                ObjectNode job = store.list("job").getFirst();
                assertEquals("schedule", job.path("source").asText());
                store.put("automation_schedule", "nightly", json.createObjectNode()
                        .put("next_due", Instant.now().minusSeconds(10).toString()).put("schedule", "* * * * *").put("timezone", "UTC"));
                automations.checkSchedules();
                assertEquals(1, count.get());
                job.put("state", "done");
                store.put("job", job.path("id").asText(), job);
                automations.checkSchedules();
                assertEquals(2, count.get());
            }
        }
    }

    @Test void removedOrUnpublishedPipelinesCannotRunAndDoNotTriggerSchedules() throws Exception {
        Factory factory = factory();
        try (Store store = new Store(directory.resolve("jobs.db"))) {
            publishPipeline(store);
            ObjectNode draft = json.createObjectNode().put("publishedVersion", 0);
            store.put("pipeline_draft", "pipeline_draft", draft);
            AtomicInteger count = new AtomicInteger();
            try (Automations automations = new Automations(store, factory, request -> createJob(store, count, request))) {
                assertThrows(IllegalArgumentException.class, () -> automations.handle("POST", "/api/v1/automations", automation("draft", "").put("pipeline", "pipeline_draft")));
                ObjectNode legacy = automation("legacy", "* * * * *").put("pipeline", "default");
                store.put("automation", "legacy", legacy);
                store.put("automation_schedule", "legacy", json.createObjectNode()
                        .put("next_due", Instant.now().minusSeconds(10).toString()).put("schedule", "* * * * *").put("timezone", "UTC"));
                ObjectNode listed = (ObjectNode) automations.handle("GET", "/api/v1/automations", null).body().path("automations").get(0);
                assertTrue(listed.path("pipeline_error").asText().contains("default"));
                assertFalse(listed.has("next_due"));
                assertThrows(IllegalArgumentException.class, () -> automations.handle("POST", "/api/v1/automations/legacy/run", json.createObjectNode()));
                automations.checkSchedules();
                assertEquals(0, count.get());
                assertEquals("default", store.get("automation", "legacy").path("pipeline").asText());
                assertEquals(200, automations.handle("PUT", "/api/v1/automations/legacy", automation("legacy", "")).status());
                assertEquals(201, automations.handle("POST", "/api/v1/automations/legacy/run", json.createObjectNode()).status());
            }
        }
    }

    private void publishPipeline(Store store) throws Exception {
        ObjectNode item = json.createObjectNode().put("publishedVersion", 1);
        item.putArray("versions").addObject().putObject("definition").put("name", "Default");
        store.put("pipeline_draft", "pipeline_default", item);
    }

    private Factory factory() throws Exception {
        Path pipelines = directory.resolve("factory/pipelines");
        Files.createDirectories(pipelines);
        Files.writeString(pipelines.resolve("default.yaml"), "steps:\n  - name: hello\n    run: echo hello\n");
        return Factory.load(directory.resolve("factory"));
    }

    private ObjectNode automation(String name, String schedule) {
        return json.createObjectNode().put("name", name).put("repo", "owner/repo").put("pipeline", "pipeline_default")
                .put("prompt", "Original task").put("schedule", schedule).put("timezone", schedule.isEmpty() ? "" : "UTC");
    }

    private ObjectNode createJob(Store store, AtomicInteger count, ObjectNode request) {
        try {
            ObjectNode job = json.createObjectNode().put("id", "job_" + count.incrementAndGet()).put("state", "working")
                    .put("source", request.path("source").asText()).put("automation_name", request.path("automation_name").asText());
            job.set("request", request.deepCopy());
            store.put("job", job.path("id").asText(), job);
            return job;
        } catch (Exception e) { throw new RuntimeException(e); }
    }
}
