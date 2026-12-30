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
        Files.createDirectories(directory.resolve("factory/pipelines"));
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
        Files.writeString(directory.resolve("factory/pipelines/default.yaml"), "steps: [{name: checkout, run: echo checkout}, {name: work, run: echo done}]\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        try (Store store = new Store(directory.resolve("azure-target.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
            ObjectNode request = json.createObjectNode().put("provider", "azure_devops").put("project", "Velos")
                    .put("pipeline", "default").put("prompt", "Use the selected Azure target");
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
            jobs.handle("POST", "/api/v1/tickets/" + job.path("id").asText() + "/rerun", Map.of(), json.createObjectNode().put("from_step", "work"));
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
        Files.createDirectories(directory.resolve("factory/pipelines"));
        Files.writeString(directory.resolve("config.yaml"), "server: {factory: factory}\ngithub: {repositories: [owner/test]}\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        Files.writeString(directory.resolve("factory/pipelines/default.yaml"), "steps: [{name: test, run: echo done}]\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        try (Store store = new Store(directory.resolve("data.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"));
             Foreman foreman = new Foreman(store, new ForemanActions(jobs))) {
            foreman.propose(json.readTree("""
                    [{"type":"start","repo":"owner/test","pipeline":"default","task":"Check","model":"test-model"}]
                    """));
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
        Files.createDirectories(directory.resolve("factory/pipelines"));
        Files.writeString(directory.resolve("config.yaml"), "server:\n  factory: factory\n  local_workers: 0\ngithub:\n  repositories: [owner/test]\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        Files.writeString(directory.resolve("factory/pipelines/default.yaml"), "steps:\n  - name: test\n    run: echo done\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        try (Store store = new Store(directory.resolve("data.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
            ForemanActions actions = new ForemanActions(jobs);
            assertThrows(IllegalArgumentException.class, () -> actions.execute(Map.of("type", "retry", "job_id", "../other", "step", "test")));
        }
    }

    @Test void jobPassesFactoryRulesAndPromptToCodex() throws Exception {
        Files.createDirectories(directory.resolve("factory/pipelines"));
        Files.createDirectories(directory.resolve("factory/agents"));
        Files.createDirectories(directory.resolve("factory/prompts"));
        Files.createDirectories(directory.resolve("bin"));
        Files.writeString(directory.resolve("config.yaml"), "server:\n  factory: factory\n  local_workers: 1\ngithub:\n  repositories: [owner/test]\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        Files.writeString(directory.resolve("factory/pipelines/default.yaml"), "steps:\n  - name: checkout\n    run: 'git init -q -b \"$DARKM_BRANCH\"; git remote add origin \"https://github.com/$DARKM_REPO\"'\n  - name: implement\n    agent: implement\n");
        Files.writeString(directory.resolve("factory/prompts/rules.md"), "Factory rules\n");
        Path codex = directory.resolve("bin/codex");
        Files.writeString(codex, "#!/bin/sh\nprintf '%s\\n' \"$@\" > \"$DARKM_DIR/arguments.txt\"\ncat > \"$DARKM_DIR/received.txt\"\nprintf completed > \"$DARKM_AGENT_STATUS_FILE\"\n");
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
            Path arguments = received.resolveSibling("arguments.txt");
            String prompt = Files.readString(received);
            String codexArguments = Files.readString(arguments);
            assertTrue(prompt.contains("Factory rules"));
            assertTrue(prompt.contains("Agent instructions"));
            assertTrue(prompt.contains("Make a change"));
            assertTrue(codexArguments.contains("-c\nmodel_reasoning_effort=\"xhigh\""));
            try (Foreman foreman = new Foreman(store, new ForemanActions(jobs))) {
                foreman.propose(json.readTree("""
                        [{"type":"start","repo":"owner/test","pipeline":"default","task":"Another change","model":"test-model","effort":"high"}]
                        """));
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

    @Test void retriesImplementationWithWorkItemAndKeepsWorkspaceAndApprovals() throws Exception {
        Files.createDirectories(directory.resolve("factory/pipelines"));
        Files.createDirectories(directory.resolve("factory/agents"));
        Files.writeString(directory.resolve("config.yaml"), "server:\n  factory: factory\n  local_workers: 1\ngithub:\n  repositories: [owner/test]\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        Files.writeString(directory.resolve("factory/pipelines/default.yaml"), """
                steps:
                  - name: checkout
                    run: 'git init -q -b "$DARKM_BRANCH"; git remote get-url origin >/dev/null 2>&1 || git remote add origin "https://github.com/$DARKM_REPO"; echo checkout >> checkouts'
                  - name: approve-spec
                    gate:
                      message: Approve the plan?
                  - name: implement
                    agent: implement
                  - name: prepare-diff
                    run: test -f commit
                  - name: approve-diff
                    gate:
                      message: Approve the diff?
                  - name: publish
                    run: touch published
                """);
        Files.writeString(directory.resolve("factory/pipelines/required.yaml"), "extends: default\nrequire_work_item: true\n");
        Path fake = directory.resolve("fake-codex");
        Files.writeString(fake, """
                #!/bin/sh
                set -e
                if [ -z "$DARKM_WORK_ITEM_NUMBER" ]; then
                  echo existing-change > change
                else
                  grep -qx existing-change change
                  grep -qx "Azure Boards work item number: $DARKM_WORK_ITEM_NUMBER"
                  printf '#%s: finish change\\n' "$DARKM_WORK_ITEM_NUMBER" > commit
                fi
                printf completed > "$DARKM_AGENT_STATUS_FILE"
                """);
        fake.toFile().setExecutable(true);
        Files.writeString(directory.resolve("factory/agents/implement.md"), "---\nharness: codex\ncommand: " + fake + "\n---\nImplement\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        try (Store store = new Store(directory.resolve("data.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
            ObjectNode request = json.createObjectNode().put("pipeline", "required").put("prompt", "Test");
            request.putObject("vars").put("repo", "owner/test");
            assertThrows(IllegalArgumentException.class, () -> jobs.start(request));
            ObjectNode job = jobs.start(request.put("pipeline", "default"));
            String id = job.path("id").asText();
            String path = "/api/v1/tickets/" + id;
            Path workspace = directory.resolve("state/jobs").resolve(id).resolve(job.path("work_directory").asText()).resolve("workspace");
            waitForState(store, id, "waiting");
            jobs.handle("POST", path + "/approve", Map.of(), json.createObjectNode());
            waitForState(store, id, "failed");
            var detail = (ObjectNode) jobs.handle("GET", path, Map.of(), json.createObjectNode()).body();
            assertEquals("prepare-diff", detail.path("retry_from_step").asText());
            assertEquals("implement", detail.path("retry_implementation_step").asText());

            assertThrows(IllegalArgumentException.class, () -> jobs.handle("POST", path + "/rerun", Map.of(), json.createObjectNode().put("from_step", "publish")));
            ObjectNode retry = json.createObjectNode().put("from_step", "prepare-diff");
            jobs.handle("POST", path + "/rerun", Map.of(), retry);
            waitForState(store, id, "failed");
            ObjectNode failedRun = store.get("run", store.get("job", id).path("current_run").asText());
            assertEquals("prepare-diff", failedRun.path("resume_from_step").asText());

            jobs.handle("POST", path + "/rerun", Map.of(), retry.put("from_step", "implement").put("work_item_number", "1234"));
            waitForState(store, id, "waiting");
            ObjectNode recovered = store.get("job", id);
            assertEquals("1234", recovered.path("work_item_number").asText());
            assertEquals("approve-diff", recovered.path("gate").path("step").asText());
            assertEquals("checkout\n", Files.readString(workspace.resolve("checkouts")));
            assertEquals("#1234: finish change\n", Files.readString(workspace.resolve("commit")));
            assertFalse(Files.exists(workspace.resolve("published")));
            jobs.handle("POST", path + "/approve", Map.of(), json.createObjectNode());
            waitForState(store, id, "done");
            assertTrue(Files.exists(workspace.resolve("published")));
        }
    }

    @Test void returnsToSpecAndRequiresApprovalAgain() throws Exception {
        Files.createDirectories(directory.resolve("factory/pipelines"));
        Files.createDirectories(directory.resolve("factory/agents"));
        Files.writeString(directory.resolve("config.yaml"), "server:\n  factory: factory\n  local_workers: 1\ngithub:\n  repositories: [owner/test]\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        Files.writeString(directory.resolve("factory/pipelines/default.yaml"), """
                steps:
                  - name: checkout
                    run: 'git init -q -b "$DARKM_BRANCH"; git remote get-url origin >/dev/null 2>&1 || git remote add origin "https://github.com/$DARKM_REPO"'
                  - name: spec
                    agent: spec
                  - name: approve
                    gate:
                      message: Approve?
                      details: spec.md
                  - name: implement
                    agent: implement
                    return_to: spec
                """);
        Path fake = directory.resolve("fake-codex");
        Files.writeString(fake, """
                #!/bin/sh
                input=$(cat)
                case "$input" in
                  *SPEC_AGENT*)
                    if [ -f "$DARKM_DIR/return-feedback.md" ]; then
                      cat "$DARKM_DIR/return-feedback.md" > "$DARKM_DIR/spec.md"
                    else echo first > "$DARKM_DIR/spec.md"; fi ;;
                  *IMPLEMENT_AGENT*)
                    if [ ! -f "$DARKM_DIR/returned" ]; then
                      touch "$DARKM_DIR/returned"
                      darkm return 'Clarify the target' 'The target is ambiguous'
                    fi ;;
                esac
                [ -f "$DARKM_AGENT_STATUS_FILE" ] || printf completed > "$DARKM_AGENT_STATUS_FILE"
                """);
        fake.toFile().setExecutable(true);
        for (String name : new String[]{"spec", "implement"}) {
            Files.writeString(directory.resolve("factory/agents/" + name + ".md"), "---\nharness: codex\ncommand: " + fake + "\n---\n" + name.toUpperCase() + "_AGENT\n");
        }
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        try (Store store = new Store(directory.resolve("data.db")); Jobs jobs = new Jobs(store, config, directory.resolve("state"))) {
            ObjectNode request = json.createObjectNode().put("key", "return").put("pipeline", "default").put("prompt", "Test");
            request.putObject("vars").put("repo", "owner/test");
            String id = jobs.start(request).path("id").asText();
            waitForState(store, id, "waiting");
            jobs.handle("POST", "/api/v1/tickets/" + id + "/approve", Map.of(), json.createObjectNode());
            for (int attempt = 0; attempt < 200; attempt++) {
                ObjectNode job = store.get("job", id);
                if (job.path("state").asText().equals("waiting") && job.path("gate").path("details").asText().contains("Clarify the target")) break;
                Thread.sleep(25);
            }
            ObjectNode job = store.get("job", id);
            assertEquals("waiting", job.path("state").asText());
            assertTrue(job.path("gate").path("details").asText().contains("The target is ambiguous"));
            jobs.handle("POST", "/api/v1/tickets/" + id + "/approve", Map.of(), json.createObjectNode());
            waitForState(store, id, "done");
            assertTrue(store.list("run").stream().anyMatch(run -> {
                try { return store.events(run.path("id").asText(), 0).stream().anyMatch(event -> event.path("type").asText().equals("step.returned")); }
                catch (Exception e) { throw new RuntimeException(e); }
            }));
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
