package darkm;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ForemanInboxTest {
    private final ObjectMapper json = new ObjectMapper();
    @TempDir Path directory;

    @Test void decisionsSurviveRestartAndChangedRunsAreFlagged() throws Exception {
        try (Store store = new Store(directory.resolve("data.db"))) {
            store.put("job", "job_123456789abc", json.createObjectNode().put("id", "job_123456789abc")
                    .put("state", "failed").put("current_run", "run_one"));
            String proposalId;
            try (Foreman foreman = new Foreman(store, null)) {
                foreman.propose(json.readTree("[{\"type\":\"retry\",\"job_id\":\"job_123456789abc\",\"step\":\"build\"}]"));
                foreman.saveQuestions(json.readTree("[{\"text\":\"Which criteria apply?\",\"job_id\":\"job_123456789abc\"}]"));
                proposalId = foreman.get().path("proposals").fieldNames().next();
            }
            try (Foreman restarted = new Foreman(store, null)) {
                assertFalse(restarted.get().path("proposals").path(proposalId).path("stale").asBoolean());
                assertEquals(1, restarted.get().path("questions").size());
                var job = store.get("job", "job_123456789abc");
                job.put("current_run", "run_two");
                store.put("job", "job_123456789abc", job);
                assertTrue(restarted.get().path("proposals").path(proposalId).path("stale").asBoolean());
                assertTrue(restarted.get().path("questions").get(0).path("stale").asBoolean());
                assertThrows(IllegalArgumentException.class, () -> restarted.decide(proposalId, true));
            }
        }
    }

    @Test void waitingGateSurvivesAJobChange() throws Exception {
        try (Store store = new Store(directory.resolve("data.db")); Foreman foreman = new Foreman(store, null)) {
            var job = json.createObjectNode().put("id", "job_123456789abc").put("state", "waiting").put("current_run", "run_one");
            job.putObject("gate").put("index", 1).put("waiting_since", "2026-01-01T00:00:00Z");
            store.put("job", "job_123456789abc", job);
            assertFalse(foreman.get().path("gates").get(0).path("stale").asBoolean());
            job.put("state", "cancelled");
            store.put("job", "job_123456789abc", job);
            var gate = foreman.get().path("gates").get(0);
            assertTrue(gate.path("stale").asBoolean());
            foreman.dismissGate(gate.path("id").asText());
            assertTrue(foreman.get().path("gates").isEmpty());
        }
    }

    @Test void failedProposalRemainsVisibleForReview() throws Exception {
        try (Store store = new Store(directory.resolve("data.db")); Foreman foreman = new Foreman(store, null)) {
            foreman.propose(json.readTree("[{\"type\":\"start\",\"task\":\"Test\"}]"));
            String id = foreman.get().path("proposals").fieldNames().next();
            assertThrows(IllegalStateException.class, () -> foreman.decide(id, true));
            var proposal = foreman.get().path("proposals").path(id);
            assertTrue(proposal.path("stale").asBoolean());
            assertTrue(proposal.path("error").asText().contains("could not be completed"));
            assertThrows(IllegalArgumentException.class, () -> foreman.decide(id, true));
        }
    }

    @Test void failedAnswerDeliveryLeavesTheQuestionAndAnswer() throws Exception {
        try (Store store = new Store(directory.resolve("data.db")); Foreman foreman = new Foreman(store, null)) {
            foreman.saveQuestions(json.readTree("[{\"text\":\"What should happen?\"}]"));
            String id = foreman.get().path("questions").get(0).path("id").asText();
            foreman.answerQuestion(id, "Continue after review");
            for (int i = 0; i < 100 && foreman.get().path("busy").asBoolean(); i++) Thread.sleep(10);
            assertFalse(foreman.get().path("busy").asBoolean());
            assertEquals("Continue after review", foreman.get().path("questions").get(0).path("last_answer").asText());
        }
    }
}
