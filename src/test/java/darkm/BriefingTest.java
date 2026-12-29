package darkm;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class BriefingTest {
    @TempDir Path temp;

    @Test void visitWindowSurvivesRestartAndExcludesWaitingRuns() throws Exception {
        var json = new ObjectMapper();
        String firstVisit;
        try (Store store = new Store(temp.resolve("darkm.db"))) {
            var briefing = new Briefing(store);
            var first = briefing.handle("POST", "/api/foreman/briefing/visit", Map.of()).body();
            firstVisit = first.path("visited_at").asText();
            assertTrue(Instant.parse(first.path("since").asText()).isBefore(Instant.now().minus(23, ChronoUnit.HOURS)));
            store.put("run", "done", json.createObjectNode().put("id", "done").put("status", "succeeded").put("ended_at", Instant.now().toString()));
            store.put("run", "waiting", json.createObjectNode().put("id", "waiting").put("status", "waiting").put("ended_at", Instant.now().toString()));
            assertEquals(1, briefing.handle("GET", "/api/foreman/briefing", Map.of("since", firstVisit)).body().path("runs").size());
        }
        try (Store store = new Store(temp.resolve("darkm.db"))) {
            var next = new Briefing(store).handle("POST", "/api/foreman/briefing/visit", Map.of()).body();
            assertEquals(firstVisit, next.path("since").asText());
        }
    }
}
