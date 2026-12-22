package darkm.azure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Small Azure DevOps REST client for Boards and Azure Repos job actions. */
public final class AzureDevOps {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String organization;
    private final AccessTokenProvider accessTokenProvider;
    private final String baseUrl;
    private final HttpClient client = HttpClient.newHttpClient();

    @FunctionalInterface
    public interface AccessTokenProvider {
        String accessToken() throws IOException, InterruptedException;
    }

    public AzureDevOps(String organization, String accessToken) {
        this(organization, accessToken, "https://dev.azure.com");
    }

    public AzureDevOps(String organization, String accessToken, String baseUrl) {
        this(organization, () -> accessToken, baseUrl);
    }

    public AzureDevOps(String organization, AccessTokenProvider accessTokenProvider) {
        this(organization, accessTokenProvider, "https://dev.azure.com");
    }

    private AzureDevOps(String organization, AccessTokenProvider accessTokenProvider, String baseUrl) {
        this.organization = organization == null ? "" : organization.trim();
        this.accessTokenProvider = accessTokenProvider;
        this.baseUrl = baseUrl == null ? "https://dev.azure.com" : baseUrl.replaceAll("/+$", "");
    }

    public JsonNode workItem(String project, String id) throws IOException, InterruptedException {
        return request("GET", path(project, "_apis/wit/workitems/" + segment(id)) + "?api-version=7.1&$expand=all", null, false);
    }

    public JsonNode repository(String project, String repository) throws IOException, InterruptedException {
        return request("GET", path(project, "_apis/git/repositories/" + segment(repository)) + "?api-version=7.1", null, false);
    }

    public List<String> projects() throws IOException, InterruptedException {
        JsonNode response = request("GET", "_apis/projects?$top=1000&stateFilter=wellFormed&api-version=7.1", null, false);
        List<String> names = new ArrayList<>();
        for (JsonNode project : response.path("value")) {
            String name = project.path("name").asText("");
            if (!name.isBlank()) names.add(name);
        }
        names.sort(String.CASE_INSENSITIVE_ORDER);
        return List.copyOf(names);
    }

    public List<String> repositories(String project) throws IOException, InterruptedException {
        JsonNode response = request("GET", path(project, "_apis/git/repositories?api-version=7.1"), null, false);
        List<String> names = new ArrayList<>();
        for (JsonNode repository : response.path("value")) {
            String name = repository.path("name").asText("");
            if (!name.isBlank() && !repository.path("isDisabled").asBoolean()) names.add(name);
        }
        names.sort(String.CASE_INSENSITIVE_ORDER);
        return List.copyOf(names);
    }

    public JsonNode createPullRequest(String project, String repository, String branch, String baseBranch,
                                      String title, String description, String workItemId)
            throws IOException, InterruptedException {
        JsonNode repo = repository(project, repository);
        String repositoryId = repo.path("id").asText(repository);
        String query = "?searchCriteria.sourceRefName=" + segment(ref(branch)) + "&searchCriteria.status=active&api-version=7.1";
        JsonNode existing = request("GET", path(project, "_apis/git/repositories/" + segment(repositoryId) + "/pullrequests") + query, null, false);
        if (existing.path("value").isArray() && !existing.path("value").isEmpty()) {
            JsonNode current = existing.path("value").get(0);
            String id = current.path("pullRequestId").asText();
            if (id.isBlank()) throw new IOException("Azure DevOps returned an invalid open pull request");
            ObjectNode update = JSON.createObjectNode().put("title", title).put("description", description == null ? "" : description);
            JsonNode updated = request("PATCH", path(project, "_apis/git/repositories/" + segment(repositoryId)
                    + "/pullrequests/" + segment(id)) + "?api-version=7.1", update, false);
            ObjectNode result = updated.isObject() ? (ObjectNode) updated.deepCopy() : JSON.createObjectNode();
            String url = pullRequestUrl(project, repository, id);
            if (workItemId != null && !workItemId.isBlank()) {
                linkWorkItemToPullRequest(project, workItemId, current.path("artifactId").asText());
                updateWorkItemHistory(project, workItemId, "DarkM updated pull request: " + url);
            }
            result.put("pullRequestId", id).put("url", url);
            return result;
        }
        String target = baseBranch == null || baseBranch.isBlank() ? repo.path("defaultBranch").asText() : baseBranch;
        if (target.isBlank()) throw new IOException("Azure DevOps repository has no default branch");
        ObjectNode body = JSON.createObjectNode().put("sourceRefName", ref(branch)).put("targetRefName", ref(target))
                .put("title", title).put("description", description == null ? "" : description);
        JsonNode created = request("POST", path(project, "_apis/git/repositories/" + segment(repositoryId) + "/pullrequests") + "?api-version=7.1", body, false);
        String id = created.path("pullRequestId").asText();
        if (id.isBlank()) throw new IOException("Azure DevOps did not return a pull request ID");
        String url = pullRequestUrl(project, repository, id);
        if (workItemId != null && !workItemId.isBlank()) {
            linkWorkItemToPullRequest(project, workItemId, created.path("artifactId").asText());
            updateWorkItemHistory(project, workItemId, "DarkM opened pull request: " + url);
        }
        ObjectNode result = created.isObject() ? (ObjectNode) created.deepCopy() : JSON.createObjectNode();
        result.put("url", url);
        return result;
    }

    public JsonNode pullRequest(String project, String repository, String id) throws IOException, InterruptedException {
        JsonNode repo = repository(project, repository);
        String repositoryId = repo.path("id").asText(repository);
        return request("GET", path(project, "_apis/git/repositories/" + segment(repositoryId) + "/pullrequests/" + segment(id)) + "?api-version=7.1", null, false);
    }

    private void updateWorkItemHistory(String project, String id, String message) throws IOException, InterruptedException {
        ArrayNode patch = JSON.createArrayNode();
        patch.addObject().put("op", "add").put("path", "/fields/System.History").put("value", message);
        request("PATCH", path(project, "_apis/wit/workitems/" + segment(id)) + "?api-version=7.1", patch, true);
    }

    private void linkWorkItemToPullRequest(String project, String workItemId, String artifactId)
            throws IOException, InterruptedException {
        if (artifactId.isBlank()) throw new IOException("Azure DevOps did not return a pull request artifact ID");
        JsonNode item = workItem(project, workItemId);
        for (JsonNode relation : item.path("relations")) {
            if (relation.path("rel").asText().equals("ArtifactLink")
                    && relation.path("url").asText().equalsIgnoreCase(artifactId)) return;
        }
        ArrayNode patch = JSON.createArrayNode();
        patch.addObject().put("op", "add").put("path", "/relations/-")
                .putObject("value").put("rel", "ArtifactLink").put("url", artifactId)
                .putObject("attributes").put("name", "Pull Request");
        request("PATCH", path(project, "_apis/wit/workitems/" + segment(workItemId)) + "?api-version=7.1", patch, true);
    }

    public String pullRequestUrl(String project, String repository, String id) {
        return "https://dev.azure.com/" + segment(organization) + "/" + segment(project) + "/_git/" + segment(repository) + "/pullrequest/" + segment(id);
    }

    private JsonNode request(String method, String path, JsonNode body, boolean patch) throws IOException, InterruptedException {
        if (organization.isBlank()) throw new IOException("Azure DevOps organization is not configured");
        String token = accessTokenProvider.accessToken();
        if (token == null || token.isBlank()) throw new IOException("Azure DevOps access token is not available");
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + "/" + segment(organization) + "/" + path))
                .header("Authorization", "Bearer " + token).header("Accept", "application/json");
        if (body == null) request.method(method, HttpRequest.BodyPublishers.noBody());
        else request.header("Content-Type", patch ? "application/json-patch+json" : "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("Azure DevOps request failed (HTTP " + response.statusCode() + ")");
        }
        if (response.body().isBlank()) return JSON.createObjectNode();
        return JSON.readTree(response.body());
    }

    private String path(String project, String suffix) {
        return segment(project) + "/" + suffix;
    }

    private static String segment(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String ref(String branch) {
        return branch.startsWith("refs/heads/") ? branch : "refs/heads/" + branch;
    }
}
