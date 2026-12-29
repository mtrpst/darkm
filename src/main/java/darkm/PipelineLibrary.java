package darkm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import darkm.web.WebServer;
import darkm.worker.PipelineGraph;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Predicate;

/** Drafts and published pipeline versions kept in DarkM. */
public final class PipelineLibrary {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Store store;
    private final Predicate<String> agentExists;

    public PipelineLibrary(Store store) { this(store, name -> true); }
    public PipelineLibrary(Store store, Predicate<String> agentExists) { this.store = store; this.agentExists = agentExists; }

    public void seedExample() throws Exception {
        synchronized (store) {
            String id = "pipeline_development";
            if (store.get("pipeline_draft", id) != null) return;
            try (var input = PipelineLibrary.class.getResourceAsStream("/development-pipeline.json")) {
                if (input == null) throw new IllegalStateException("Development pipeline is missing");
                ObjectNode item = JSON.createObjectNode().put("id", id).put("publishedVersion", 0);
                item.set("draft", object(JSON.readTree(input)));
                store.put("pipeline_draft", id, item);
            }
        }
    }

    public synchronized ObjectNode create(ObjectNode draft) throws Exception {
        String id = "pipeline_" + UUID.randomUUID().toString().replace("-", "");
        ObjectNode item = JSON.createObjectNode().put("id", id).put("publishedVersion", 0);
        item.set("draft", draft.deepCopy());
        store.put("pipeline_draft", id, item);
        return item;
    }

    public synchronized ObjectNode get(String id) throws Exception {
        ObjectNode item = store.get("pipeline_draft", id);
        if (item == null) throw new IllegalArgumentException("Pipeline not found");
        return item;
    }

    public synchronized ObjectNode save(String id, ObjectNode draft) throws Exception {
        synchronized (store) {
            ObjectNode item = get(id);
            item.set("draft", draft.deepCopy());
            store.put("pipeline_draft", id, item);
            return item;
        }
    }

    public synchronized ObjectNode publish(String id) throws Exception {
        synchronized (store) {
            ObjectNode item = get(id);
            ObjectNode draft = (ObjectNode) item.path("draft");
            validate(draft);
            int version = item.path("publishedVersion").asInt() + 1;
            ObjectNode published = item.withArray("versions").addObject().put("version", version).put("publishedAt", Instant.now().toString());
            published.set("definition", draft.deepCopy());
            item.put("publishedVersion", version);
            store.put("pipeline_draft", id, item);
            return item;
        }
    }

    private void validate(ObjectNode draft) {
        if (draft.path("name").asText().isBlank()) throw new IllegalArgumentException("A pipeline name is required");
        if (!draft.path("steps").isArray() || draft.path("steps").isEmpty()) throw new IllegalArgumentException("At least one step is required");
        if (draft.path("start").asText().isBlank()) throw new IllegalArgumentException("A starting step is required");
        new PipelineGraph(draft);
        for (JsonNode step : draft.path("steps")) {
            if (step.path("type").asText().equals("agent") && !agentExists.test(step.path("agent").asText()))
                throw new IllegalArgumentException("Unknown agent: " + step.path("agent").asText());
        }
    }

    public WebServer.Response handle(String method, String path, JsonNode body) throws Exception {
        if (path.equals("/api/pipelines")) {
            if (method.equals("GET")) {
                ObjectNode result = JSON.createObjectNode();
                result.set("pipelines", JSON.valueToTree(store.list("pipeline_draft")));
                return WebServer.Response.ok(result);
            }
            if (method.equals("POST")) return WebServer.Response.ok(create(object(body)));
        }
        if (path.startsWith("/api/pipelines/")) {
            String suffix = path.substring("/api/pipelines/".length());
            if (suffix.endsWith("/publish") && method.equals("POST")) return WebServer.Response.ok(publish(suffix.substring(0, suffix.length() - 8)));
            if (!suffix.contains("/")) {
                if (method.equals("GET")) return WebServer.Response.ok(get(suffix));
                if (method.equals("PUT")) return WebServer.Response.ok(save(suffix, object(body)));
            }
        }
        if (path.equals("/api/pipeline-steps")) {
            if (method.equals("GET")) {
                ObjectNode result = JSON.createObjectNode();
                result.set("steps", JSON.valueToTree(store.list("pipeline_step")));
                return WebServer.Response.ok(result);
            }
            if (method.equals("POST")) {
                ObjectNode request = object(body);
                if (request.path("name").asText().isBlank() || !request.path("step").isObject()) throw new IllegalArgumentException("A name and step are required");
                String id = "step_" + UUID.randomUUID().toString().replace("-", "");
                ObjectNode item = JSON.createObjectNode().put("id", id).put("name", request.path("name").asText());
                item.set("step", request.path("step").deepCopy());
                store.put("pipeline_step", id, item);
                return WebServer.Response.ok(item);
            }
        }
        return null;
    }

    private static ObjectNode object(JsonNode value) {
        if (!value.isObject()) throw new IllegalArgumentException("Expected an object");
        return (ObjectNode) value;
    }
}
