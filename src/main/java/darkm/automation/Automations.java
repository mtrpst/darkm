package darkm.automation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import darkm.Store;
import darkm.config.Factory;
import darkm.web.WebServer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** Saved jobs and their optional schedules. */
public final class Automations implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PATH = "/api/v1/automations";
    private final Store store;
    private final Factory factory;
    private final Function<ObjectNode, ObjectNode> start;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();

    public Automations(Store store, Factory factory, Function<ObjectNode, ObjectNode> start) {
        this.store = store;
        this.factory = factory;
        this.start = start;
        timer.scheduleWithFixedDelay(this::checkSchedules, 0, 15, TimeUnit.SECONDS);
    }

    public synchronized WebServer.Response handle(String method, String path, JsonNode body) throws Exception {
        if (!path.equals(PATH) && !path.startsWith(PATH + "/")) return null;
        if (path.equals(PATH) && method.equals("GET")) {
            ArrayNode items = JSON.createArrayNode();
            for (ObjectNode item : all()) items.add(status(item));
            return WebServer.Response.ok(JSON.createObjectNode().set("automations", items));
        }
        if (path.equals(PATH) && method.equals("POST")) {
            String name = body.path("name").asText().trim();
            if (find(name) != null) return error(409, "An automation with this name already exists");
            ObjectNode item = validate(name, body);
            item.put("created_at", Instant.now().toString());
            item.put("updated_at", item.path("created_at").asText());
            store.put("automation", name, item);
            resetSchedule(name);
            return new WebServer.Response(201, item);
        }
        if (!path.startsWith(PATH + "/")) return null;
        String suffix = path.substring((PATH + "/").length());
        boolean run = suffix.endsWith("/run");
        String name = run ? suffix.substring(0, suffix.length() - 4) : suffix;
        if (name.contains("/")) return null;
        ObjectNode existing = find(name);
        if (existing == null) return error(404, "Automation not found");
        if (run && method.equals("POST")) {
            ObjectNode active = activeJob(name);
            if (active != null) return WebServer.Response.ok(active);
            ObjectNode started = start.apply(request(existing, body, "automation-" + UUID.randomUUID(), false));
            resetSchedule(name);
            return new WebServer.Response(201, started);
        }
        if (run) return null;
        if (factory.automations().containsKey(name)) return error(409, "File automations cannot be edited here");
        if (method.equals("DELETE")) {
            store.delete("automation", name);
            store.delete("automation_schedule", name);
            return WebServer.Response.noContent();
        }
        if (method.equals("PUT")) {
            ObjectNode item = validate(name, body);
            item.put("created_at", existing.path("created_at").asText());
            item.put("updated_at", Instant.now().toString());
            store.put("automation", name, item);
            resetSchedule(name);
            return WebServer.Response.ok(item);
        }
        return null;
    }

    private ObjectNode validate(String name, JsonNode body) throws Exception {
        if (!name.matches("[A-Za-z0-9][A-Za-z0-9_-]*")) throw new IllegalArgumentException("Invalid automation name");
        String repo = body.path("repo").asText().trim();
        String pipeline = body.path("pipeline").asText(body.path("preset").asText()).trim();
        String prompt = body.path("prompt").asText().trim();
        if (repo.isEmpty() || pipeline.isEmpty() || prompt.isEmpty()) throw new IllegalArgumentException("Repository, pipeline and prompt are required");
        if (!published(pipeline)) throw new IllegalArgumentException("Pipeline is not published or no longer exists: " + pipeline);
        String harness = body.path("harness").asText().trim();
        if (!harness.isEmpty() && !harness.equals("codex")) throw new IllegalArgumentException("Only Codex is supported");
        String schedule = body.path("schedule").asText().trim();
        String timezone = body.path("timezone").asText().trim();
        if (!schedule.isEmpty()) {
            if (timezone.isEmpty()) timezone = "UTC";
            new Cron(schedule, timezone).next(Instant.now());
        } else if (!timezone.isEmpty()) throw new IllegalArgumentException("Timezone requires a schedule");
        ObjectNode result = ((ObjectNode) body).deepCopy();
        result.put("name", name).put("repo", repo).put("pipeline", pipeline).put("preset", pipeline)
                .put("prompt", prompt).put("harness", harness).put("schedule", schedule).put("timezone", timezone);
        return result;
    }

    private List<ObjectNode> all() throws Exception {
        List<ObjectNode> items = new ArrayList<>();
        for (ObjectNode file : factory.automations().values()) items.add(file.deepCopy().put("editable", false));
        for (ObjectNode item : store.list("automation")) if (!factory.automations().containsKey(item.path("name").asText())) items.add(item.put("editable", true));
        items.sort(Comparator.comparing(item -> item.path("name").asText()));
        return items;
    }

    private ObjectNode find(String name) throws Exception {
        ObjectNode file = factory.automations().get(name);
        return file != null ? file.deepCopy() : store.get("automation", name);
    }

    private ObjectNode status(ObjectNode item) throws Exception {
        String pipeline = item.path("pipeline").asText(item.path("preset").asText());
        item.put("pipeline", pipeline).put("preset", pipeline).put("agent", pipeline);
        item.remove("pipeline_error");
        JsonNode definition = publishedDefinition(pipeline);
        boolean available = definition != null;
        item.remove("pipeline_display_name");
        if (available && !definition.path("name").asText().isBlank()) item.put("pipeline_display_name", definition.path("name").asText());
        if (!available) item.put("pipeline_error", "Pipeline is not published or no longer exists: " + pipeline);
        ObjectNode latest = latestJob(item.path("name").asText());
        if (latest != null) item.set("last_ticket", latest);
        if (available && !item.path("schedule").asText().isBlank()) item.put("next_due", nextDue(item).toString());
        return item;
    }

    private boolean published(String id) throws Exception {
        return publishedDefinition(id) != null;
    }

    private JsonNode publishedDefinition(String id) throws Exception {
        ObjectNode item = store.get("pipeline_draft", id);
        if (item == null) return null;
        int version = item.path("publishedVersion").asInt();
        JsonNode definition = item.path("versions").path(version - 1).path("definition");
        return version > 0 && definition.isObject() ? definition : null;
    }

    private Instant nextDue(ObjectNode item) throws Exception {
        String name = item.path("name").asText();
        ObjectNode saved = store.get("automation_schedule", name);
        String expression = item.path("schedule").asText();
        String timezone = item.path("timezone").asText();
        if (saved != null && expression.equals(saved.path("schedule").asText()) && timezone.equals(saved.path("timezone").asText()))
            return Instant.parse(saved.path("next_due").asText());
        Instant next = cron(item).next(Instant.now());
        saveNextDue(item, next);
        return next;
    }

    private void saveNextDue(ObjectNode item, Instant next) throws Exception {
        store.put("automation_schedule", item.path("name").asText(), JSON.createObjectNode()
                .put("next_due", next.toString()).put("schedule", item.path("schedule").asText())
                .put("timezone", item.path("timezone").asText()));
    }

    private void resetSchedule(String name) throws Exception { store.delete("automation_schedule", name); }

    private Cron cron(ObjectNode item) {
        String timezone = item.path("timezone").asText();
        return new Cron(item.path("schedule").asText(), timezone.isBlank() ? "UTC" : timezone);
    }

    private ObjectNode request(ObjectNode saved, JsonNode overrides, String key, boolean scheduled) throws Exception {
        ObjectNode values = saved.deepCopy();
        if (overrides != null && overrides.isObject()) {
            if (overrides.has("prompt") && overrides.path("prompt").asText().isBlank()) throw new IllegalArgumentException("Prompt cannot be empty");
            if (overrides.has("repo") && overrides.path("repo").asText().isBlank()) throw new IllegalArgumentException("Repository cannot be empty");
            if (overrides.has("pipeline") && overrides.path("pipeline").asText().isBlank()) throw new IllegalArgumentException("Pipeline cannot be empty");
            if (overrides.has("pipeline") && !overrides.path("pipeline").asText().equals(saved.path("pipeline").asText()) && !overrides.has("vars")) values.remove("vars");
            values.setAll((ObjectNode) overrides);
        }
        ObjectNode validated = validate(saved.path("name").asText(), values);
        ObjectNode request = JSON.createObjectNode().put("key", key).put("source", scheduled ? "schedule" : "web")
                .put("automation_name", saved.path("name").asText());
        for (String field : List.of("pipeline", "prompt", "base_branch", "harness", "model", "runs_on"))
            if (validated.has(field)) request.set(field, validated.get(field));
        ObjectNode vars = validated.path("vars").isObject() ? ((ObjectNode) validated.path("vars")).deepCopy() : JSON.createObjectNode();
        vars.put("repo", validated.path("repo").asText());
        request.set("vars", vars);
        return request;
    }

    private ObjectNode latestJob(String name) throws Exception {
        for (ObjectNode job : store.list("job")) {
            if (name.equals(job.path("automation_name").asText()) || name.equals(job.path("request").path("automation_name").asText())) return job;
        }
        return null;
    }

    private ObjectNode activeJob(String name) throws Exception {
        ObjectNode job = latestJob(name);
        if (job == null) return null;
        String state = job.path("state").asText();
        return state.equals("working") || state.equals("waiting") ? job : null;
    }

    synchronized void checkSchedules() {
        try {
            for (ObjectNode item : all()) {
                try {
                    if (item.path("schedule").asText().isBlank()) continue;
                    String pipeline = item.path("pipeline").asText(item.path("preset").asText());
                    if (!published(pipeline)) continue;
                    Instant due = nextDue(item);
                    if (due.isAfter(Instant.now())) continue;
                    String name = item.path("name").asText();
                    if (activeJob(name) != null) continue;
                    start.apply(request(item, null, "schedule-" + name + "-" + due.getEpochSecond(), true));
                    saveNextDue(item, cron(item).next(Instant.now()));
                } catch (Exception e) { System.err.println("Could not run automation " + item.path("name").asText() + ": " + e.getMessage()); }
            }
        } catch (Exception e) { System.err.println("Could not run scheduled automation: " + e.getMessage()); }
    }

    private static WebServer.Response error(int status, String message) {
        return new WebServer.Response(status, JSON.createObjectNode().put("error", message));
    }

    @Override public void close() { timer.shutdownNow(); }
}
