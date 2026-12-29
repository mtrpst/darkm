package darkm.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PipelineGraphTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void correctionLoopPausesAtLimitAndApprovalRoutes() throws Exception {
        PipelineGraph graph = new PipelineGraph(JSON.readTree("""
                {"start":"review","steps":[
                  {"id":"review","type":"agent","agent":"review","maxAttempts":2,"outcomes":{"issues":"fix","passed":"approval"}},
                  {"id":"fix","type":"command","run":"true","next":"review"},
                  {"id":"approval","type":"approval","outcomes":{"approved":null,"changes":"fix","stop":null}}
                ]}
                """));
        ObjectNode state = graph.initialState();
        assertEquals("review", graph.claim(state).getFirst().id());
        graph.complete(state, "review", "issues");
        graph.claim(state);
        graph.complete(state, "fix", null);
        graph.claim(state);
        graph.complete(state, "review", "issues");
        graph.claim(state);
        graph.complete(state, "fix", null);
        state.put("lastOutput", "Both changes conflict in shared.txt");
        assertTrue(graph.claim(state).isEmpty());
        assertEquals("attempt_limit", state.path("reason").asText());
        assertTrue(state.path("message").asText().contains("Both changes conflict in shared.txt"));
        graph.retry(state);
        graph.claim(state);
        graph.complete(state, "review", "passed");
        assertTrue(graph.claim(state).isEmpty());
        assertEquals("approval", state.path("reason").asText());
        graph.decide(state, "approved", "");
        assertEquals("completed", state.path("status").asText());
    }

    @Test void failedParallelBranchDoesNotDiscardSuccessfulResult() throws Exception {
        PipelineGraph graph = new PipelineGraph(JSON.readTree("""
                {"start":"both","steps":[
                  {"id":"both","type":"parallel","branches":["backend","frontend"],"next":"join"},
                  {"id":"backend","type":"agent","agent":"implement"},{"id":"frontend","type":"agent","agent":"implement"},
                  {"id":"join","type":"command","run":"true"}
                ]}
                """));
        ObjectNode state = graph.initialState();
        assertEquals(2, graph.claim(state).size());
        graph.fail(state, "backend", "failed");
        assertEquals("running", state.path("status").asText());
        graph.complete(state, "frontend", null);
        assertEquals("parallel_failed", state.path("reason").asText());
        graph.retry(state);
        var retry = graph.claim(state);
        assertEquals(1, retry.size());
        assertEquals("backend", retry.getFirst().id());
        graph.complete(state, "backend", null);
        assertEquals("join", graph.claim(state).getFirst().id());
    }
}
