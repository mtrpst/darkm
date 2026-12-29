package darkm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import darkm.web.WebServer;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

/** Recent local job activity for Foreman's briefing. */
public final class Briefing {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Store store;

    public Briefing(Store store) { this.store = store; }

    public synchronized WebServer.Response handle(String method, String path, Map<String, String> query) throws Exception {
        if (method.equals("POST") && path.equals("/api/foreman/briefing/visit")) {
            Instant now = Instant.now();
            ObjectNode previous = store.get("briefing", "visit");
            String since = previous == null ? now.minus(24, ChronoUnit.HOURS).toString() : previous.path("visited_at").asText();
            store.put("briefing", "visit", JSON.createObjectNode().put("visited_at", now.toString()));
            return WebServer.Response.ok(JSON.createObjectNode().put("since", since).put("visited_at", now.toString()));
        }
        if (method.equals("GET") && path.equals("/api/foreman/briefing")) {
            Instant since = Instant.parse(query.get("since"));
            ObjectNode result = JSON.createObjectNode().put("since", since.toString()).put("generated_at", Instant.now().toString());
            var runs = result.putArray("runs");
            for (ObjectNode run : store.list("run")) {
                if (!java.util.List.of("succeeded", "failed", "timed_out", "cancelled").contains(run.path("status").asText())) continue;
                if (!run.hasNonNull("ended_at") || Instant.parse(run.path("ended_at").asText()).isBefore(since)) continue;
                runs.add(run);
            }
            return WebServer.Response.ok(result);
        }
        return null;
    }
}
