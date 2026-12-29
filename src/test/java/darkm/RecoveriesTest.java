package darkm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import darkm.config.DarkMConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class RecoveriesTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();

    @Test void investigatesNewFailuresOnceAndOldFailuresOnRequest() throws Exception {
        Files.createDirectories(directory.resolve("factory/pipelines"));
        Files.writeString(directory.resolve("config.yaml"), "server: {factory: factory, local_workers: 0}\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 0\n");
        Files.writeString(directory.resolve("factory/pipelines/default.yaml"), "steps: [{name: work, run: echo done}]\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), directory.resolve("runner.yaml"));
        try (Store store = new Store(directory.resolve("data.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
            String oldJob = "job_000000000001", oldRun = "run_000000000001";
            saveFailure(store, oldJob, oldRun, "2020-01-01T00:00:00Z");
            AtomicInteger calls = new AtomicInteger();
            try (Recoveries recoveries = new Recoveries(store, new ForemanActions(jobs), prompt -> {
                assertTrue(prompt.contains("Workspace is unavailable"));
                calls.incrementAndGet();
                return "{\"diagnosis\":\"The workspace is unavailable.\",\"recommendation\":\"Inspect the job.\"}";
            })) {
                recoveries.checkFailures();
                assertNull(store.get("recovery", oldRun));
                String job = "job_000000000002", run = "run_000000000002";
                saveFailure(store, job, run, Instant.now().plusSeconds(1).toString());
                recoveries.checkFailures();
                recoveries.checkFailures();
                waitForDecision(store, run);
                assertEquals(1, calls.get());
                assertTrue(store.get("recovery", run).path("recommendation").asText().contains("paused"));
                recoveries.dismiss(run);
                recoveries.checkFailures();
                assertEquals("dismissed", store.get("recovery", run).path("status").asText());
                recoveries.request(oldJob);
                waitForDecision(store, oldRun);
                assertEquals(2, calls.get());
            }
        }
    }

    @Test void keepsInvestigationAcrossRestartAndReportsAChangedJob() throws Exception {
        Files.createDirectories(directory.resolve("factory/pipelines"));
        Files.writeString(directory.resolve("config.yaml"), "server: {factory: factory, local_workers: 0}\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 0\n");
        Files.writeString(directory.resolve("factory/pipelines/default.yaml"), "steps: [{name: work, run: echo done}]\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), directory.resolve("runner.yaml"));
        try (Store store = new Store(directory.resolve("data.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
            String job = "job_000000000003", run = "run_000000000003";
            AtomicInteger calls = new AtomicInteger();
            CountDownLatch started = new CountDownLatch(1), finish = new CountDownLatch(1);
            try (Recoveries recoveries = new Recoveries(store, new ForemanActions(jobs), prompt -> {
                calls.incrementAndGet();
                started.countDown();
                try { assertTrue(finish.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                return "{\"diagnosis\":\"A failure occurred.\",\"recommendation\":\"Retry.\"}";
            })) {
                saveFailure(store, job, run, Instant.now().toString());
                recoveries.checkFailures();
                assertTrue(started.await(5, TimeUnit.SECONDS));
                store.put("job", job, store.get("job", job).put("current_run", "run_000000000004").put("state", "working"));
                finish.countDown();
                waitForDecision(store, run);
                assertTrue(store.get("recovery", run).path("diagnosis").asText().contains("job changed"));
                assertTrue(store.get("recovery", run).path("recommendation").asText().contains("current job"));
            }
            store.put("job", job, store.get("job", job).put("current_run", run).put("state", "failed"));
            try (Recoveries restarted = new Recoveries(store, new ForemanActions(jobs), prompt -> {
                calls.incrementAndGet();
                return "{}";
            })) {
                restarted.checkFailures();
                assertEquals("needs_decision", store.get("recovery", run).path("status").asText());
                assertEquals(1, calls.get());
            }
        }
    }

    private void saveFailure(Store store, String job, String run, String ended) throws Exception {
        store.put("job", job, json.createObjectNode().put("id", job).put("state", "failed").put("current_run", run)
                .put("work_directory", "work").put("error", "Failed to prepare review"));
        store.put("run", run, json.createObjectNode().put("id", run).put("job_id", job).put("status", "failed")
                .put("current_step", "prepare-diff").put("ended_at", ended));
    }

    private void waitForDecision(Store store, String run) throws Exception {
        for (int i = 0; i < 100; i++) {
            ObjectNode recovery = store.get("recovery", run);
            if (recovery != null && recovery.path("status").asText().equals("needs_decision")) return;
            Thread.sleep(25);
        }
        fail("Investigation did not finish");
    }
}
