package darkm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import darkm.config.DarkMConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PipelineFlowTest {
    @TempDir Path directory;

    @Test void jobRunsParallelWorkReviewCorrectionAndBothApprovals() throws Exception {
        Files.createDirectories(directory.resolve("factory/pipelines"));
        createCheckout();
        Files.writeString(directory.resolve("config.yaml"), "server:\n  factory: factory\n  local_workers: 2\ngithub:\n  repositories: [owner/test]\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 2\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), directory.resolve("runner.yaml"));
        ObjectMapper json = new ObjectMapper();
        ObjectNode definition = (ObjectNode) json.readTree("""
                {"name":"Full flow","start":"setup","steps":[
                  {"id":"setup","type":"command","run":"git init -q -b dev/mart/flow-test; git config user.name test; git config user.email test@example.invalid; echo base > base; git add base; git commit -qm '#1: Create baseline so flow can be tested'","next":"plan"},
                  {"id":"plan","type":"approval","message":"Approve plan","outcomes":{"approved":"parallel","changes":"setup","stop":null}},
                  {"id":"parallel","type":"parallel","branches":["backend","frontend"],"next":"integrate"},
                  {"id":"backend","type":"command","run":"printf backend > backend.txt"},
                  {"id":"frontend","type":"command","run":"printf frontend > frontend.txt"},
                  {"id":"integrate","type":"command","run":"cp \\\"$DARKM_PARALLEL_BACKEND/backend.txt\\\" .; cp \\\"$DARKM_PARALLEL_FRONTEND/frontend.txt\\\" .; git add backend.txt frontend.txt; git commit -qm '#1: Combine changes so review can proceed'","next":"review"},
                  {"id":"review","type":"command","run":"if [ -f \\\"$DARKM_DIR/reviewed\\\" ]; then printf passed > \\\"$DARKM_OUTCOME_FILE\\\"; else touch \\\"$DARKM_DIR/reviewed\\\"; printf issues > \\\"$DARKM_OUTCOME_FILE\\\"; fi","outcomes":{"passed":"publish","issues":"fix"}},
                  {"id":"fix","type":"command","run":"printf fixed > fixed.txt","next":"review"},
                  {"id":"publish","type":"command","run":"printf '%s' '{\\\"url\\\":\\\"https://example.test/pr/123\\\"}' > \\\"$DARKM_DIR/ship.json\\\"","next":"final"},
                  {"id":"final","type":"approval","message":"Review PR","outcomes":{"approved":null,"changes":"fix","stop":null}}
                ]}
                """);
        try (Store store = new Store(directory.resolve("flow.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
            PipelineLibrary library = new PipelineLibrary(store);
            String pipeline = library.create(definition).path("id").asText();
            library.publish(pipeline);
            ObjectNode request = json.createObjectNode().put("pipeline", pipeline).put("prompt", "Test pipeline");
            request.putObject("vars").put("repo", "owner/test");
            String id = jobs.start(request).path("id").asText();
            waitForGate(store, id, "plan");
            jobs.handle("POST", "/api/v1/tickets/" + id + "/approve", Map.of(), json.createObjectNode());
            ObjectNode job = waitForGate(store, id, "final");
            Path workspace = directory.resolve("state/jobs").resolve(id).resolve(job.path("work_directory").asText()).resolve("workspace");
            assertEquals("backend", Files.readString(workspace.resolve("backend.txt")));
            assertEquals("frontend", Files.readString(workspace.resolve("frontend.txt")));
            assertEquals("fixed", Files.readString(workspace.resolve("fixed.txt")));
            assertEquals("https://example.test/pr/123", job.path("pr_url").asText());
            jobs.handle("POST", "/api/v1/tickets/" + id + "/request-changes", Map.of(), json.createObjectNode().put("feedback", "Please revise the result"));
            job = waitForGate(store, id, "final");
            assertEquals("https://example.test/pr/123", job.path("pr_url").asText());
            jobs.handle("POST", "/api/v1/tickets/" + id + "/approve", Map.of(), json.createObjectNode());
            for (int i = 0; i < 400; i++) {
                job = store.get("job", id);
                if (job.path("state").asText().equals("pr_ready")) break;
                Thread.sleep(25);
            }
            assertEquals("pr_ready", job.path("state").asText());
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DARKM_REAL_AGENT_TEST", matches = "1")
    void completeJobUsesRealAgentToResolveConflict() throws Exception {
        Files.createDirectories(directory.resolve("factory/pipelines"));
        createCheckout();
        Files.createDirectories(directory.resolve("factory/agents"));
        Files.writeString(directory.resolve("factory/agents/integrator.md"), """
                ---
                harness: codex
                ---
                Work only in this temporary workspace and its parallel workspaces. Do not access any other repository or external application.
                Cherry-pick the committed change at $DARKM_PARALLEL_BACKEND, then save the uncommitted frontend diff to $DARKM_DIR/frontend.patch and apply it with git apply --3way.
                Before resolving the resulting conflict, save git ls-files -u to $DARKM_DIR/conflicts.txt.
                Resolve shared.txt to exactly: mode=combined, backend=done, frontend=done, each on its own line.
                Stage and commit it with the single-line message '#1: Integrate both changes so the conflict is resolved'.
                Write integrated to the requested outcome file, or blocked if you cannot complete the work.
                """);
        Files.writeString(directory.resolve("config.yaml"), "server:\n  factory: factory\n  local_workers: 2\ngithub:\n  repositories: [owner/test]\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 2\nlogin: true\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), directory.resolve("runner.yaml"));
        ObjectMapper json = new ObjectMapper();
        ObjectNode definition = (ObjectNode) json.readTree("""
                {"name":"Real agent flow","start":"setup","timeout":"5m","steps":[
                  {"id":"setup","type":"command","run":"git init -q -b dev/mart/flow-agent-test; git config user.name test; git config user.email test@example.invalid; printf 'mode=base\\nbackend=pending\\nfrontend=pending\\n' > shared.txt; git add shared.txt; git commit -qm '#1: Create baseline so flow can be tested'","next":"plan"},
                  {"id":"plan","type":"approval","message":"Approve plan","outcomes":{"approved":"parallel","changes":"setup","stop":null}},
                  {"id":"parallel","type":"parallel","branches":["backend","frontend"],"next":"integrate"},
                  {"id":"backend","type":"command","run":"printf 'mode=backend\\nbackend=done\\nfrontend=pending\\n' > shared.txt; git add shared.txt; git commit -qm '#1: Update backend so integration can be tested'"},
                  {"id":"frontend","type":"command","run":"printf 'mode=frontend\\nbackend=pending\\nfrontend=done\\n' > shared.txt"},
                  {"id":"integrate","type":"agent","agent":"integrator","integrate":true,"outcomes":{"integrated":"review","blocked":"integrate"}},
                  {"id":"review","type":"command","run":"if [ -f \\\"$DARKM_DIR/reviewed\\\" ]; then printf passed > \\\"$DARKM_OUTCOME_FILE\\\"; else touch \\\"$DARKM_DIR/reviewed\\\"; printf issues > \\\"$DARKM_OUTCOME_FILE\\\"; fi","outcomes":{"passed":"publish","issues":"fix"}},
                  {"id":"fix","type":"command","run":"printf fixed > fixed.txt; git add fixed.txt; git commit -qm '#1: Apply review feedback so review can pass'","next":"review"},
                  {"id":"publish","type":"command","run":"printf '%s' '{\\\"url\\\":\\\"https://example.test/pr/123\\\"}' > \\\"$DARKM_DIR/ship.json\\\"","next":"final"},
                  {"id":"final","type":"approval","message":"Review PR","outcomes":{"approved":null,"changes":"fix","stop":null}}
                ]}
                """);
        try (Store store = new Store(directory.resolve("real-flow.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
            PipelineLibrary library = new PipelineLibrary(store);
            String pipeline = library.create(definition).path("id").asText();
            library.publish(pipeline);
            ObjectNode request = json.createObjectNode().put("pipeline", pipeline).put("prompt", "Resolve the temporary conflict and review the result.");
            request.putObject("vars").put("repo", "owner/test");
            String id = jobs.start(request).path("id").asText();
            waitForGate(store, id, "plan");
            jobs.handle("POST", "/api/v1/tickets/" + id + "/approve", Map.of(), json.createObjectNode());
            ObjectNode job = waitForGate(store, id, "final", 12000);
            Path root = directory.resolve("state/jobs").resolve(id).resolve(job.path("work_directory").asText());
            assertEquals("mode=combined\nbackend=done\nfrontend=done\n", Files.readString(root.resolve("workspace/shared.txt")));
            assertTrue(Files.size(root.resolve("control/conflicts.txt")) > 0);
            assertEquals("fixed", Files.readString(root.resolve("workspace/fixed.txt")));
            assertEquals("https://example.test/pr/123", job.path("pr_url").asText());
            jobs.handle("POST", "/api/v1/tickets/" + id + "/approve", Map.of(), json.createObjectNode());
            for (int i = 0; i < 400; i++) {
                job = store.get("job", id);
                if (job.path("state").asText().equals("pr_ready")) break;
                Thread.sleep(25);
            }
            assertEquals("pr_ready", job.path("state").asText());
        }
    }

    private void createCheckout() throws Exception {
        Path scripts = directory.resolve("factory/scripts");
        Files.createDirectories(scripts);
        Path checkout = scripts.resolve("checkout.sh");
        Files.writeString(checkout, "#!/bin/sh\nset -e\ngit init -q -b \"$DARKM_BRANCH\"\ngit remote add origin \"https://github.com/$DARKM_REPO\"\n");
        checkout.toFile().setExecutable(true);
    }

    private ObjectNode waitForGate(Store store, String id, String gate) throws Exception {
        return waitForGate(store, id, gate, 400);
    }

    private ObjectNode waitForGate(Store store, String id, String gate, int attempts) throws Exception {
        ObjectNode job = null;
        for (int i = 0; i < attempts; i++) {
            job = store.get("job", id);
            if (job.path("state").asText().equals("waiting") && job.path("graph_state").path("cursor").asText().equals(gate)) return job;
            if (job.path("state").asText().equals("waiting") && !job.path("gate").path("reason").asText().equals("approval")) break;
            if (job.path("state").asText().equals("failed")) break;
            Thread.sleep(25);
        }
        fail("Job did not reach " + gate + ": " + job);
        return null;
    }
}
