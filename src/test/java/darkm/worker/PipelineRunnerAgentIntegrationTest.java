package darkm.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** Opt-in because it runs a real Codex agent. All Git operations use a temporary repository. */
@EnabledIfEnvironmentVariable(named = "DARKM_REAL_AGENT_TEST", matches = "1")
class PipelineRunnerAgentIntegrationTest {
    @TempDir Path directory;

    @Test void agentIntegratesCommittedAndUncommittedConflictingChanges() throws Exception {
        Path workspace = directory.resolve("work");
        Path control = directory.resolve("control");
        Files.createDirectories(workspace);
        git(workspace, "init", "-b", "dev/mart/integration-test");
        git(workspace, "config", "user.name", "DarkM test");
        git(workspace, "config", "user.email", "test@example.invalid");
        Files.writeString(workspace.resolve("shared.txt"), "mode=base\nbackend=pending\nfrontend=pending\n");
        git(workspace, "add", "shared.txt");
        git(workspace, "commit", "-m", "#1: Preserve baseline so integration can be tested");

        var graph = new ObjectMapper().readTree("""
                {"start":"both","steps":[
                  {"id":"both","type":"parallel","branches":["backend","frontend"],"next":"integrate"},
                  {"id":"backend","type":"command","run":"printf 'mode=backend\\nbackend=done\\nfrontend=pending\\n' > shared.txt; git add shared.txt; git commit -m '#1: Update backend so integration has a committed change'"},
                  {"id":"frontend","type":"command","run":"printf 'mode=frontend\\nbackend=pending\\nfrontend=done\\n' > shared.txt"},
                  {"id":"integrate","type":"agent","agent":"integrator","integrate":true,
                   "outcomes":{"integrated":null,"blocked":null}}
                ]}
                """);
        String prompt = """
                Work only in this temporary workspace, and read the parallel workspaces. Do not access any other repository, network service, or external application.
                Integrate the committed backend change with git cherry-pick using the HEAD of $DARKM_PARALLEL_BACKEND.
                Then save the uncommitted frontend diff to $DARKM_DIR/frontend.patch and apply it with git apply --3way.
                The changes conflict in shared.txt. Before resolving the conflict, save the output of git ls-files -u to $DARKM_DIR/conflicts.txt.
                Resolve shared.txt to exactly these lines: mode=combined, backend=done, frontend=done, each on its own line.
                Stage and commit the resolution with a single-line message '#1: Integrate both changes so the conflict is resolved'.
                Finally write integrated to the requested outcome file. If you cannot complete the work, write blocked instead.
                """;
        Map<String, StepRunner.Agent> agents = Map.of("integrator", new StepRunner.Agent(prompt, "", "codex"));
        Map<String, String> environment = new HashMap<>();
        for (String name : new String[]{"PATH", "HOME", "USER", "LOGNAME", "TMPDIR", "LANG"}) {
            if (System.getenv(name) != null) environment.put(name, System.getenv(name));
        }
        environment.put("DARKM_REPO", "temporary-local-repository");
        environment.put("DARKM_BRANCH", "dev/mart/integration-test");
        environment.put("DARKM_PROMPT", "Integrate both temporary changes and verify the conflict resolution.");
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<ObjectNode> state = new AtomicReference<>();
        AtomicReference<String> result = new AtomicReference<>();
        StringBuilder output = new StringBuilder();
        try (PipelineRunner workers = new PipelineRunner(2, new PipelineRunner.Listener() {
            public void stateChanged(String id, ObjectNode value) { state.set(value); }
            public void output(String id, String line) { synchronized (output) { output.append(line).append('\n'); } }
            public void finished(String id, String status, String message) { result.set(status + ":" + message); done.countDown(); }
        })) {
            workers.submit(new PipelineRunner.Run("real-agent", workspace, control, graph,
                    new PipelineGraph(graph).initialState(), agents, environment, 300000));
            assertTrue(done.await(300, TimeUnit.SECONDS), "Agent did not finish: " + output);
            assertEquals("completed:", result.get(), output.toString());
            assertEquals("mode=combined\nbackend=done\nfrontend=done\n", Files.readString(workspace.resolve("shared.txt")), output.toString());
            assertTrue(Files.size(control.resolve("conflicts.txt")) > 0, "The test did not observe a real Git conflict");
            assertEquals("integrated", Files.readString(control.resolve("outcome.txt")).trim());
            assertTrue(state.get().path("workspaces").hasNonNull("backend"));
            assertTrue(state.get().path("workspaces").hasNonNull("frontend"));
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
