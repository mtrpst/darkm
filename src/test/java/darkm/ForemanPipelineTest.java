package darkm;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import darkm.config.DarkMConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ForemanPipelineTest {
    @TempDir Path directory;

    @Test void generatedPipelineIsSavedAsAnUnpublishedEditableDraft() throws Exception {
        Files.createDirectories(directory.resolve("factory/pipelines"));
        Files.writeString(directory.resolve("config.yaml"), "server:\n  factory: factory\n  local_workers: 0\n");
        Files.writeString(directory.resolve("runner.yaml"), "slots: 1\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        try (Store store = new Store(directory.resolve("data.db"));
             Jobs jobs = new Jobs(store, config, directory.resolve("state"));
             Foreman foreman = new Foreman(store, new ForemanActions(jobs))) {
            var result = new ObjectMapper().readTree("""
                    {"reply":"Here is your draft.","pipeline_draft":{"name":"Review","start":"check",
                     "steps":[{"id":"check","name":"Check","type":"command","run":"echo ok"}]}}
                    """);
            foreman.saveReply(result);
            String id = foreman.get().path("messages").get(0).path("pipeline_draft_id").asText();
            var item = new PipelineLibrary(store).get(id);
            assertEquals("Review", item.path("draft").path("name").asText());
            assertEquals(0, item.path("publishedVersion").asInt());
            assertTrue(store.list("pipeline_version").isEmpty());
        }
    }
}
