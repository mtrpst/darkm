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
}
