package darkm.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
    void ignoresOldPipelineFilesAndLoadsAgentsAndAutomations() throws Exception {
        write("config.yaml", "server:\n  factory: factory\n  local_workers: 2\n");
        write("runner.yaml", "slots: 1\n");
        write("factory/pipelines/invalid.yaml", "invalid: [\n");
        write("factory/agents/spec.md", "---\nharness: codex\nmodel: gpt-test\n---\nWrite a plan.\n");
        write("factory/automations/nightly.md", "---\nschedule: '0 0 * * *'\nrepo: team/repo\n---\nCheck code.\n");

        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        assertEquals(2, config.workerCount());
        assertEquals("codex", config.factory().agent("spec").path("harness").asText());
        assertEquals("Write a plan.\n", config.factory().agent("spec").path("prompt").asText());
        assertEquals("team/repo", config.factory().automations().get("nightly").path("repo").asText());
        write("factory/factory.yaml", "agent_defaults:\n  harness: other\n  effort: high\n");
        config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        assertEquals("codex", config.factory().agent("spec").path("harness").asText());
        assertEquals("high", config.factory().agent("spec").path("effort").asText());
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

    private void write(String relative, String content) throws IOException {
        Path target = directory.resolve(relative);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content);
    }
}
