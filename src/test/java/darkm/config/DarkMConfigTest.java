package darkm.config;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DarkMConfigTest {
    @TempDir Path directory;

    @Test
    void loadsExistingRunnerSlotsAndResolvesPathsFromConfigDirectory() throws Exception {
        write("config.yaml", "server:\n  factory: team/factory\n");
        write("runner.yaml", "slots: 3\nlogin: true\n");

        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));

        assertEquals(3, config.workerCount());
        assertTrue(config.runner().path("login").asBoolean());
        assertEquals(directory.resolve("team/factory"), config.factoryDirectory());
        assertEquals(directory.resolve(".darkm/state.db"), config.resolve(Path.of(".darkm/state.db")));
    }

    @Test
    void loadsInheritedPipelineWithOrderedApprovalGatesAndAgent() throws Exception {
        write("config.yaml", "server:\n  factory: factory\n  local_workers: 2\n");
        write("runner.yaml", "slots: 1\n");
        write("factory/pipelines/default.yaml", """
                timeout: 60m
                inputs:
                  environment:
                    default: staging
                steps:
                  - name: checkout
                    run: checkout.sh
                  - name: implement
                    agent: implement
                  - name: publish
                    run: publish.sh
                """);
        write("factory/pipelines/approval.yaml", """
                extends: default
                steps:
                  - name: spec
                    before: implement
                    agent: spec
                  - name: approve-spec
                    before: implement
                    gate:
                      message: Approve the plan?
                      details: spec.md
                      timeout: 72h
                  - name: prepare-diff
                    after: implement
                    run: git diff
                  - name: approve-diff
                    after: implement
                    gate: Approve the diff?
                """);
        write("factory/agents/spec.md", "---\nharness: codex\nmodel: gpt-test\n---\nWrite a plan.\n");
        write("factory/automations/nightly.md", "---\nschedule: '0 0 * * *'\nrepo: team/repo\n---\nCheck code.\n");

        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        JsonNode pipeline = config.factory().pipeline("approval");
        List<String> names = new ArrayList<>();
        pipeline.path("steps").forEach(step -> names.add(step.path("name").asText()));

        assertEquals(2, config.workerCount());
        assertEquals(List.of("checkout", "spec", "approve-spec", "implement", "prepare-diff", "approve-diff", "publish"), names);
        assertEquals("staging", pipeline.path("inputs").path("environment").path("default").asText());
        assertEquals("spec.md", pipeline.path("steps").get(2).path("gate").path("details").asText());
        assertEquals("codex", config.factory().agent("spec").path("harness").asText());
        assertEquals("Write a plan.\n", config.factory().agent("spec").path("prompt").asText());
        assertEquals("team/repo", config.factory().automations().get("nightly").path("repo").asText());
    }

    @Test
    void rejectsInvalidWorkerCountsAndMalformedConfiguration() throws Exception {
        write("runner.yaml", "slots: 1\n");
        for (String value : List.of("-1", "1.5", "not-a-number", "null", "2147483648")) {
            write("config.yaml", "server:\n  local_workers: " + value + "\n");
            DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
            assertThrows(IllegalArgumentException.class, config::workerCount, value);
        }
        write("config.yaml", "server: [\n");
        assertThrows(IOException.class, () -> DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml")));
        write("config.yaml", "server: {}\n");
        write("runner.yaml", "slots: -2\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        assertThrows(IllegalArgumentException.class, config::workerCount);
    }

    @Test
    void rejectsBrokenPipelineInheritance() throws Exception {
        write("config.yaml", "server:\n  factory: factory\n");
        write("runner.yaml", "slots: 1\n");
        write("factory/pipelines/a.yaml", "extends: b\n");
        write("factory/pipelines/b.yaml", "extends: a\n");

        IOException error = assertThrows(IOException.class,
                () -> DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml")));
        assertTrue(error.getMessage().contains("cycle"));
    }

    @Test
    void returnPathMustPointFromAnAgentToAnEarlierAgent() throws Exception {
        write("config.yaml", "server:\n  factory: factory\n");
        write("runner.yaml", "slots: 1\n");
        for (String target : List.of("missing", "review", "shell")) {
            write("factory/pipelines/default.yaml", "steps:\n  - name: shell\n    run: echo ok\n  - name: review\n    agent: review\n    return_to: " + target + "\n");
            assertThrows(IOException.class, () -> DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml")));
        }
    }

    private void write(String relative, String content) throws IOException {
        Path target = directory.resolve(relative);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content);
    }
}
