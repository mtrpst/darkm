package darkm.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import darkm.Store;
import darkm.config.DarkMConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ConfigEndpointsTest {
    @TempDir Path directory;

    @Test void projectsAddedInTheAppAreAvailableAndCanBeRemoved() throws Exception {
        Files.writeString(directory.resolve("config.yaml"), "github:\n  repositories: [owner/existing]\n");
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        try (Store store = new Store(directory.resolve("test.db"))) {
            ConfigEndpoints pages = new ConfigEndpoints(config, store);
            ObjectMapper json = new ObjectMapper();
            assertEquals(201, pages.handle("POST", "/api/v1/projects", json.createObjectNode().put("repo", "owner/new" )).status());
            assertTrue(pages.containsRepository("owner/new"));
            assertEquals(409, pages.handle("POST", "/api/v1/projects", json.createObjectNode().put("repo", "owner/NEW")).status());
            assertEquals(204, pages.handle("DELETE", "/api/v1/projects/owner/new", json.createObjectNode()).status());
            assertFalse(pages.containsRepository("owner/new"));
            assertTrue(pages.containsRepository("owner/existing"));
            assertEquals(404, pages.handle("DELETE", "/api/v1/projects/owner/existing", json.createObjectNode()).status());
        }
    }

    @Test void repositoryTargetsIncludeConfiguredAzureProjectsWithoutSecrets() throws Exception {
        Files.writeString(directory.resolve("config.yaml"), """
                github:
                  repositories: [owner/app]
                azure_devops:
                  organization: example
                  projects:
                    Velos:
                      repositories: [yocto, velos]
                """);
        DarkMConfig config = DarkMConfig.load(directory.resolve("config.yaml"), Path.of("runner.yaml"));
        try (Store store = new Store(directory.resolve("targets.db"))) {
            var response = new ConfigEndpoints(config, store).handle("GET", "/api/v1/repositories", new ObjectMapper().createObjectNode());
            var body = response.body();
            assertEquals("owner/app", body.path("repositories").get(0).asText());
            assertEquals(3, body.path("targets").size());
            assertEquals("azure_devops", body.path("targets").get(1).path("provider").asText());
            assertEquals("Velos", body.path("targets").get(1).path("project").asText());
            assertEquals("yocto", body.path("targets").get(1).path("repo").asText());
            assertFalse(body.toString().contains("token"));
        }
    }
}
