package darkm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import darkm.config.DarkMConfig;
import darkm.web.WebServer;
import java.util.List;
import java.util.Map;

/** Narrow action surface for the Foreman assistant. */
public final class ForemanActions {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Jobs jobs;
    private final Store store;
    private final DarkMConfig config;

    public ForemanActions(Jobs jobs) {
        this.jobs = jobs;
        this.store = jobs.store();
        this.config = jobs.config();
    }

    java.nio.file.Path recoveryDirectory(ObjectNode job) { return jobs.recoveryDirectory(job); }

    ObjectNode createPipelineDraft(ObjectNode draft) throws Exception {
        return new PipelineLibrary(store).create(draft);
    }

    /** Return bounded, recent job context suitable for an LLM prompt. */
    public synchronized String context() {
        try {
            ObjectNode result = JSON.createObjectNode();
            result.put("rules", "Only configured repositories and pipelines may be started. Approval is always a human decision.");
            result.set("agents", JSON.valueToTree(config.factory().agents().keySet()));
            ObjectNode pipelines = result.putObject("pipelines");
            config.factory().pipelines().forEach((name, pipeline) -> {
                ObjectNode summary = pipelines.putObject(name);
                summary.put("require_work_item", pipeline.path("require_work_item").asBoolean());
                var steps = summary.putArray("steps");
                for (JsonNode step : pipeline.path("steps")) steps.add(step.path("name").asText());
                if (pipeline.hasNonNull("description")) summary.set("description", pipeline.get("description"));
            });
            for (ObjectNode item : store.list("pipeline_draft")) {
                int version = item.path("publishedVersion").asInt();
                if (version == 0) continue;
                JsonNode definition = item.path("versions").path(version - 1).path("definition");
                if (!definition.isObject()) continue;
                ObjectNode summary = pipelines.putObject(item.path("id").asText());
                summary.put("name", definition.path("name").asText());
                summary.put("require_work_item", definition.path("require_work_item").asBoolean());
                var steps = summary.putArray("steps");
                for (JsonNode step : definition.path("steps")) steps.add(step.path("name").asText());
                if (definition.hasNonNull("description")) summary.set("description", definition.get("description"));
            }
            var repos = result.putArray("repositories");
            for (JsonNode repo : config.config().path("github").path("repositories")) repos.addObject().put("provider", "github").put("repo", repo.asText());
            for (ObjectNode saved : store.list("project")) {
                String repo = saved.path("repo").asText();
                if (!repos.toString().contains(repo)) repos.addObject().put("provider", "github").put("repo", repo);
            }
            result.put("azure_devops_organization", jobs.azureOrganization());
            for (var target : jobs.azureTargets()) repos.addObject().put("provider", "azure_devops")
                    .put("project", target.project()).put("repo", target.repository());
            var recent = result.putArray("recent_jobs");
            List<ObjectNode> all = store.list("job");
            for (int i = 0; i < Math.min(20, all.size()); i++) {
                ObjectNode job = all.get(i);
                ObjectNode item = recent.addObject().put("id", job.path("id").asText()).put("repo", job.path("repo").asText())
                        .put("pipeline", job.path("pipeline").asText()).put("state", job.path("state").asText())
                        .put("task", job.path("title").asText());
                if (job.hasNonNull("work_item_number")) item.set("work_item_number", job.get("work_item_number"));
                if (job.hasNonNull("provider")) item.set("provider", job.get("provider"));
                if (job.hasNonNull("project")) item.set("project", job.get("project"));
                if (job.hasNonNull("error")) item.put("failure", job.path("error").asText());
                ObjectNode run = store.get("run", job.path("current_run").asText());
                if (run != null) {
                    if (run.hasNonNull("current_step")) item.put("current_step", run.path("current_step").asText());
                    JsonNode stages = run.path("stages");
                    if (!stages.isEmpty() && stages.get(stages.size() - 1).hasNonNull("error")) item.put("failure", stages.get(stages.size() - 1).path("error").asText());
                    for (String field : List.of("failure", "error", "message")) if (run.hasNonNull(field)) item.put(field, run.path(field).asText());
                    var details = item.putArray("recent_output");
                    for (String encoded : store.recentOutput(run.path("id").asText())) {
                        String line = new String(java.util.Base64.getDecoder().decode(encoded), java.nio.charset.StandardCharsets.UTF_8).trim();
                        if (!line.isEmpty()) details.add(line.length() > 1000 ? line.substring(line.length() - 1000) : line);
                    }
                }
            }
            return result.toPrettyString();
        } catch (Exception e) { throw new IllegalStateException("Could not build Foreman context", e); }
    }

    /** Execute a validated start or retry action and return its job ID. */
    public synchronized String execute(Map<String, Object> action) {
        return execute(action, "");
    }

    synchronized String execute(Map<String, Object> action, String expectedRun) {
        try {
            String type = value(action, "type");
            if (type.equals("start")) {
                ObjectNode request = JSON.createObjectNode().put("pipeline", value(action, "pipeline"))
                        .put("prompt", value(action, "task")).put("source", "foreman")
                        .put("provider", value(action, "provider").isBlank() ? "github" : value(action, "provider"));
                String project = value(action, "project");
                if (!project.isBlank()) request.put("project", project);
                request.putObject("vars").put("repo", value(action, "repo"));
                String wi = value(action, "work_item_number");
                if (!wi.isBlank()) request.put("work_item_number", wi);
                String model = value(action, "model");
                if (!model.isBlank()) request.put("model", model);
                String effort = value(action, "effort");
                if (!effort.isBlank()) request.put("effort", effort);
                ObjectNode job = jobs.start(request);
                return job.path("id").asText();
            }
            if (type.equals("retry")) {
                synchronized (jobs) {
                String id = value(action, "job_id");
                if (!id.matches("job_[a-f0-9]{12}")) throw new IllegalArgumentException("Invalid job ID");
                ObjectNode existing = jobs.store().get("job", id);
                if (existing == null || !existing.path("state").asText().equals("failed")) throw new IllegalArgumentException("Retry requires an existing failed job");
                if (!expectedRun.isBlank() && !expectedRun.equals(existing.path("current_run").asText()))
                    throw new IllegalArgumentException("The failed run has changed; ask Foreman to review it");
                String step = value(action, "step");
                ObjectNode body = JSON.createObjectNode().put("from_step", step);
                body.put("foreman_no_auto_merge", true);
                String feedback = value(action, "feedback");
                if (!feedback.isBlank()) body.put("feedback", feedback);
                String workItem = value(action, "work_item_number");
                if (!workItem.isBlank()) body.put("work_item_number", workItem);
                WebServer.Response response = jobs.handle("POST", "/api/v1/tickets/" + id + "/rerun", Map.of(), body);
                if (response == null || response.status() >= 400) throw new IllegalArgumentException("Retry was rejected");
                return id;
                }
            }
            throw new IllegalArgumentException("Action type must be start or retry");
        } catch (Exception e) { throw new IllegalArgumentException("Could not execute Foreman action: " + e.getMessage(), e); }
    }

    private static String value(Map<String, Object> action, String key) {
        Object value = action.get(key);
        return value == null ? "" : value.toString().trim();
    }
}
