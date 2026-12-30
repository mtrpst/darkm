package darkm.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import darkm.azure.AzureCli;
import darkm.azure.AzureDevOps;
import darkm.azure.AzureDevOpsTargets;
import darkm.config.DarkMConfig;
import darkm.Store;

import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Configuration views and local project setup. */
public final class ConfigEndpoints {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final DarkMConfig config;
    private final Store store;
    private final AzureDevOpsTargets azureTargets;

    public ConfigEndpoints(DarkMConfig config, Store store) {
        this.config = config;
        this.store = store;
        this.azureTargets = new AzureDevOpsTargets(config, store);
    }

    public WebServer.Response handle(String method, String path, JsonNode body) throws Exception {
        if (path.equals("/api/v1/projects") && method.equals("POST")) return addProject(body);
        if (path.startsWith("/api/v1/projects/") && method.equals("DELETE")) return removeProject(path.substring("/api/v1/projects/".length()));
        if (path.equals("/api/v1/azure-targets") && method.equals("POST")) return addAzureTarget(body);
        if (path.startsWith("/api/v1/azure-targets/") && method.equals("DELETE")) return removeAzureTarget(path.substring("/api/v1/azure-targets/".length()));
        if (path.startsWith("/api/v1/azure-organizations/") && method.equals("GET")) return azureDirectory(path);
        if (!method.equals("GET")) return null;
        return switch (path) {
            case "/api/v1/repositories" -> WebServer.Response.ok(repositories());
            case "/api/v1/pipelines", "/api/v1/presets" -> WebServer.Response.ok(pipelines());
            case "/api/v1/agents" -> WebServer.Response.ok(agents());
            case "/api/v1/factory" -> WebServer.Response.ok(factory());
            case "/api/v1/setup" -> WebServer.Response.ok(setup());
            case "/api/v1/settings/github" -> WebServer.Response.ok(github());
            default -> null;
        };
    }

    private ArrayNode repositoryNames() throws Exception {
        ArrayNode names = JSON.createArrayNode();
        JsonNode repositories = config.config().path("github").path("repositories");
        if (repositories.isArray()) repositories.forEach(value -> names.add(value.asText()));
        for (ObjectNode project : store.list("project")) {
            String name = project.path("repo").asText();
            boolean present = false;
            for (JsonNode configured : names) if (configured.asText().equalsIgnoreCase(name)) present = true;
            if (!present) names.add(name);
        }
        return names;
    }

    public boolean containsRepository(String repo) throws Exception {
        for (JsonNode name : repositoryNames()) if (name.asText().equalsIgnoreCase(repo)) return true;
        return false;
    }

    private WebServer.Response addProject(JsonNode body) throws Exception {
        String repo = body.path("repo").asText().trim();
        if (!repo.matches("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}") || repo.endsWith("/.git") || repo.endsWith("/.") || repo.endsWith("/.."))
            throw new IllegalArgumentException("Enter a GitHub repository as owner/name");
        if (containsRepository(repo)) return new WebServer.Response(409, JSON.createObjectNode().put("error", "This repository is already a project"));
        ObjectNode project = JSON.createObjectNode().put("repo", repo).put("source", "app").put("added_by", "local");
        store.put("project", repo.toLowerCase(Locale.ROOT), project);
        return new WebServer.Response(201, project);
    }

    private WebServer.Response removeProject(String repo) throws Exception {
        if (repo.isBlank() || !repo.contains("/")) return null;
        String key = repo.toLowerCase(Locale.ROOT);
        if (store.get("project", key) == null) return new WebServer.Response(404, JSON.createObjectNode().put("error", "Project not found or configured in config.yaml"));
        store.delete("project", key);
        return WebServer.Response.noContent();
    }

    private WebServer.Response addAzureTarget(JsonNode body) throws Exception {
        String organization = body.path("organization").asText("");
        String project = body.path("project").asText("");
        String repository = body.path("repo").asText("");
        if (!azureTargets.add(organization, project, repository))
            return new WebServer.Response(409, JSON.createObjectNode().put("error", "This Azure DevOps repository is already connected"));
        ObjectNode target = JSON.createObjectNode().put("provider", "azure_devops").put("project", project.trim())
                .put("repo", repository.trim()).put("source", "app").put("added_by", "local");
        return new WebServer.Response(201, target);
    }

    private WebServer.Response removeAzureTarget(String path) throws Exception {
        int separator = path.indexOf('/');
        if (separator <= 0 || separator == path.length() - 1) return null;
        String project = path.substring(0, separator);
        String repository = path.substring(separator + 1);
        if (!azureTargets.remove(project, repository))
            return new WebServer.Response(404, JSON.createObjectNode().put("error", "Repository not found or configured in config.yaml"));
        return WebServer.Response.noContent();
    }

    private WebServer.Response azureDirectory(String path) throws Exception {
        String[] parts = path.substring("/api/v1/azure-organizations/".length()).split("/", -1);
        if (parts.length == 2 && parts[1].equals("projects")) {
            if (!AzureDevOpsTargets.validOrganization(parts[0])) throw new IllegalArgumentException("Enter a valid Azure DevOps organization");
            try {
                return WebServer.Response.ok(JSON.createObjectNode().set("projects", JSON.valueToTree(new AzureDevOps(parts[0], AzureCli::accessToken).projects())));
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new IllegalArgumentException("Could not load Azure DevOps projects: " + e.getMessage(), e);
            }
        }
        if (parts.length == 4 && parts[1].equals("projects") && parts[3].equals("repositories")) {
            if (!AzureDevOpsTargets.validOrganization(parts[0]) || !AzureDevOpsTargets.validName(parts[2]))
                throw new IllegalArgumentException("Enter a valid Azure DevOps organization and project");
            try {
                return WebServer.Response.ok(JSON.createObjectNode().set("repositories", JSON.valueToTree(new AzureDevOps(parts[0], AzureCli::accessToken).repositories(parts[2]))));
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new IllegalArgumentException("Could not load Azure DevOps repositories: " + e.getMessage(), e);
            }
        }
        return null;
    }

    private ObjectNode repositories() throws Exception {
        ObjectNode result = JSON.createObjectNode();
        result.set("repositories", repositoryNames());
        result.put("name", "local");
        ArrayNode targets = result.putArray("targets");
        for (JsonNode name : repositoryNames()) targets.addObject().put("provider", "github").put("project", "").put("repo", name.asText());
        for (AzureDevOpsTargets.Target target : azureTargets.targets()) {
            targets.addObject().put("provider", "azure_devops").put("project", target.project()).put("repo", target.repository());
        }
        return result;
    }

    private ArrayNode pipelineViews() {
        ArrayNode result = JSON.createArrayNode();
        try {
            for (ObjectNode item : store.list("pipeline_draft")) {
                int version = item.path("publishedVersion").asInt();
                if (version == 0) continue;
                JsonNode published = item.path("versions").path(version - 1);
                if (!published.isObject()) continue;
                JsonNode definition = published.path("definition");
                ObjectNode view = result.addObject().put("name", item.path("id").asText())
                        .put("display_name", definition.path("name").asText()).put("version", version).put("source", "app");
                for (String field : List.of("description", "inputs", "steps", "require_work_item")) {
                    if (definition.has(field)) view.set(field, definition.get(field).deepCopy());
                }
            }
        } catch (Exception e) { throw new IllegalStateException("Could not load published pipelines", e); }
        return result;
    }

    private ObjectNode pipelines() {
        ObjectNode result = JSON.createObjectNode().put("default", "");
        ArrayNode values = pipelineViews();
        result.set("pipelines", values);
        result.set("presets", values.deepCopy());
        return result;
    }

    private ArrayNode agentViews() {
        ArrayNode result = JSON.createArrayNode();
        ArrayNode pipelines = pipelineViews();
        for (String name : config.factory().agents().keySet().stream().sorted().toList()) {
            ObjectNode view = config.factory().agent(name).deepCopy();
            view.put("source", "factory/agents/" + name + ".md");
            ArrayNode uses = view.putArray("uses");
            ArrayNode usedPipelines = JSON.createArrayNode();
            for (JsonNode pipeline : pipelines) {
                boolean used = false;
                String pipelineName = pipeline.path("display_name").asText(pipeline.path("name").asText());
                for (JsonNode step : pipeline.path("steps")) {
                    if (!name.equals(step.path("agent").asText())) continue;
                    ObjectNode use = uses.addObject().put("pipeline", pipelineName)
                            .put("preset", pipelineName).put("step", step.path("name").asText())
                            .put("harness", view.path("harness").asText(""));
                    if (view.has("model")) use.set("model", view.get("model"));
                    used = true;
                }
                if (used) usedPipelines.add(pipelineName);
            }
            view.set("pipelines", usedPipelines);
            view.set("presets", usedPipelines.deepCopy());
            if (!view.has("harness")) view.put("harness", "");
            result.add(view);
        }
        return result;
    }

    private ObjectNode agents() {
        ObjectNode result = JSON.createObjectNode();
        result.set("agents", agentViews());
        return result;
    }

    private ObjectNode factory() {
        boolean consolidated = Files.exists(config.factoryDirectory().resolve("factory.yaml"));
        ObjectNode result = JSON.createObjectNode().put("layout", consolidated ? "consolidated" : "directory");
        ObjectNode locations = result.putObject("edit_locations");
        locations.put("agents", "factory/agents/");
        locations.put("scripts", "factory/scripts/");
        locations.put("automations", "factory/automations/");
        result.set("agents", agentViews());
        ArrayNode automations = result.putArray("automations");
        for (String name : config.factory().automations().keySet().stream().sorted().toList()) {
            ObjectNode automation = config.factory().automations().get(name).deepCopy();
            automation.remove("prompt");
            automation.put("source", "file");
            automation.put("location", "factory/automations/" + name + ".md");
            automation.put("editable", false);
            automations.add(automation);
        }
        return result;
    }

    private ObjectNode setup() throws Exception {
        ArrayNode names = repositoryNames();
        ObjectNode result = JSON.createObjectNode();
        ArrayNode projects = result.putArray("projects");
        for (JsonNode repo : names) {
            ObjectNode saved = store.get("project", repo.asText().toLowerCase(Locale.ROOT));
            ObjectNode project = projects.addObject();
            if (saved != null) project.setAll(saved);
            project.put("provider", "github");
            if (saved == null) project.put("repo", repo.asText()).put("source", "config");
        }
        List<AzureDevOpsTargets.Target> configuredAzureTargets = azureTargets.targets();
        for (AzureDevOpsTargets.Target target : configuredAzureTargets) {
            ObjectNode project = projects.addObject().put("provider", "azure_devops").put("project", target.project())
                    .put("repo", target.repository()).put("source", target.source());
            if (target.source().equals("app")) project.put("added_by", "local");
        }
        boolean hasGitHubToken = hasEnvironment("GH_TOKEN") || hasEnvironment("GITHUB_TOKEN") || hasGitHubLogin();
        boolean hasWorkers = config.workerCount() > 0;
        boolean hasAzure = !azureTargets.organization().isBlank() && !configuredAzureTargets.isEmpty();
        boolean hasProjects = !projects.isEmpty();
        boolean hasPipeline = !pipelineViews().isEmpty();
        result.put("azure_organization", azureTargets.organization());
        result.put("ready", (hasGitHubToken || hasAzure) && hasWorkers && hasProjects && hasPipeline);
        ArrayNode checks = result.putArray("checks");
        check(checks, "GitHub", hasGitHubToken, !hasAzure, hasGitHubToken ? "GitHub credentials are configured." : "Set GH_TOKEN or sign in with gh auth login.");
        check(checks, "Azure DevOps", hasAzure, !hasGitHubToken, hasAzure ? "An organization and allowed repositories are configured. Sign in with az login to run jobs." : "Add an organization, project and repository under Settings → Projects.");
        check(checks, "Runner", hasWorkers, true, hasWorkers ? config.workerCount() + " local worker slots configured." : "No local worker slots configured.");
        check(checks, "Projects", hasProjects, true, hasProjects ? projects.size() + " configured." : "No repository is configured.");
        check(checks, "Pipelines", hasPipeline, true, hasPipeline ? "A published pipeline is available." : "Create and publish a pipeline.");
        return result;
    }

    private static void check(ArrayNode checks, String name, boolean ok, boolean required, String detail) {
        checks.addObject().put("name", name).put("ok", ok).put("required", required).put("detail", detail);
    }

    private static boolean hasEnvironment(String name) {
        String value = System.getenv(name);
        return value != null && !value.isBlank();
    }

    private static boolean hasGitHubLogin() {
        try {
            Process process = new ProcessBuilder("gh", "auth", "status", "--hostname", "github.com")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (process.waitFor(3, TimeUnit.SECONDS)) return process.exitValue() == 0;
            process.destroyForcibly();
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        }
        return false;
    }

    private ObjectNode github() throws Exception {
        JsonNode github = config.config().path("github");
        ObjectNode result = JSON.createObjectNode().put("handle", github.path("handle").asText(""));
        ArrayNode repos = result.putArray("repositories");
        repositoryNames().forEach(repo -> {
            ObjectNode item = repos.addObject().put("repo", repo.asText());
            item.put("problem", "Repository access has not been checked.");
            item.putArray("warnings");
        });
        ObjectNode issues = result.putObject("github_issues").put("enabled", false);
        issues.putArray("allowed_users");
        issues.putArray("repositories");
        return result;
    }
}
