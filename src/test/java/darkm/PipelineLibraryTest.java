package darkm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class PipelineLibraryTest {
    @TempDir Path temp;

    @Test void publishedVersionsStayUnchangedWhenDraftIsEdited() throws Exception {
        ObjectMapper json = new ObjectMapper();
        try (Store store = new Store(temp.resolve("darkm.db"))) {
            PipelineLibrary library = new PipelineLibrary(store);
            ObjectNode draft = (ObjectNode) json.readTree("""
                    {"name":"Example","start":"first","steps":[{"id":"first","type":"command","run":"true"}]}
                    """);
            String id = library.create(draft).path("id").asText();
            library.publish(id);
            draft.put("name", "Updated");
            library.save(id, draft);
            ObjectNode saved = library.get(id);
            assertEquals("Example", saved.path("versions").get(0).path("definition").path("name").asText());
            assertEquals("Updated", saved.path("draft").path("name").asText());
            library.publish(id);
            assertEquals(2, library.get(id).path("publishedVersion").asInt());
        }
    }

    @Test void invalidGraphCannotBePublished() throws Exception {
        try (Store store = new Store(temp.resolve("darkm.db"))) {
            PipelineLibrary library = new PipelineLibrary(store);
            ObjectNode draft = (ObjectNode) new ObjectMapper().readTree("""
                    {"name":"Example","start":"missing","steps":[{"id":"first","type":"command","run":"true"}]}
                    """);
            String id = library.create(draft).path("id").asText();
            assertThrows(IllegalArgumentException.class, () -> library.publish(id));
            assertEquals(0, library.get(id).path("publishedVersion").asInt());
        }
    }

    @Test void missingAgentCannotBePublished() throws Exception {
        try (Store store = new Store(temp.resolve("darkm.db"))) {
            PipelineLibrary library = new PipelineLibrary(store, name -> false);
            ObjectNode draft = (ObjectNode) new ObjectMapper().readTree("""
                    {"name":"Example","start":"first","steps":[{"id":"first","type":"agent","agent":"missing"}]}
                    """);
            String id = library.create(draft).path("id").asText();
            assertThrows(IllegalArgumentException.class, () -> library.publish(id));
        }
    }

    @Test void developmentDraftIsSeededOnlyOnceAndCanBePublished() throws Exception {
        try (Store store = new Store(temp.resolve("darkm.db"))) {
            PipelineLibrary library = new PipelineLibrary(store);
            library.seedExample();
            ObjectNode draft = (ObjectNode) library.get("pipeline_development").path("draft");
            draft.put("name", "My workflow");
            library.save("pipeline_development", draft);
            library.seedExample();
            assertEquals("My workflow", library.get("pipeline_development").path("draft").path("name").asText());
            assertEquals(1, library.publish("pipeline_development").path("publishedVersion").asInt());
        }
    }
}
