package darkm.azure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AzureDevOpsTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void readsWorkItemsCreatesPullRequestsAndAddsThePrToHistory() throws Exception {
        List<String> requests = new ArrayList<>();
        List<String> authorizationHeaders = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            authorizationHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            requests.add(method + " " + path + " " + body);
            String response;
            if (method.equals("GET") && path.endsWith("/_apis/wit/workitems/42")) {
                response = "{\"id\":42,\"fields\":{\"System.Title\":\"Fix the widget\",\"System.Description\":\"Details\",\"System.State\":\"Active\"},\"relations\":[]}";
            } else if (method.equals("GET") && path.endsWith("/_apis/git/repositories/yocto")) {
                response = "{\"id\":\"repo-guid\",\"defaultBranch\":\"refs/heads/main\",\"project\":{\"id\":\"project-guid\"}}";
            } else if (method.equals("GET") && path.endsWith("/_apis/git/repositories/repo-guid/pullrequests")) {
                response = "{\"value\":[]}";
            } else if (method.equals("POST") && path.endsWith("/_apis/git/repositories/repo-guid/pullrequests")) {
                response = "{\"pullRequestId\":8,\"status\":\"active\",\"artifactId\":\"vstfs:///Git/PullRequestId/project-guid/repo-guid/8\"}";
            } else if (method.equals("GET") && path.endsWith("/_apis/git/repositories/repo-guid/pullrequests/8")) {
                response = "{\"pullRequestId\":8,\"status\":\"active\"}";
            } else if (method.equals("PATCH") && path.endsWith("/_apis/wit/workitems/42")) {
                response = "{}";
            } else {
                response = "{}";
                exchange.sendResponseHeaders(404, response.length());
                exchange.getResponseBody().write(response.getBytes(StandardCharsets.UTF_8));
                exchange.close();
                return;
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length());
            exchange.getResponseBody().write(response.getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            AzureDevOps api = new AzureDevOps("org", "test-token", base);
            JsonNode item = api.workItem("Velos", "42");
            assertEquals("Fix the widget", item.path("fields").path("System.Title").asText());
            JsonNode pr = api.createPullRequest("Velos", "yocto", "dev/mart/job", "", "Fix widget", "Summary", "42");
            assertEquals("8", pr.path("pullRequestId").asText());
            assertEquals("active", api.pullRequest("Velos", "yocto", "8").path("status").asText());
            assertEquals("https://dev.azure.com/org/Velos/_git/yocto/pullrequest/8", pr.path("url").asText());
            assertTrue(requests.stream().anyMatch(value -> value.contains("\"path\":\"/relations/-\"")
                    && value.contains("\"rel\":\"ArtifactLink\"")
                    && value.contains("vstfs:///Git/PullRequestId/project-guid/repo-guid/8")));
            assertFalse(requests.toString().contains("workItemRefs"));
            assertTrue(requests.stream().anyMatch(value -> value.contains("\"path\":\"/fields/System.History\"") && value.contains(pr.path("url").asText())));
            assertTrue(requests.stream().anyMatch(value -> value.startsWith("GET /org/Velos/_apis/wit/workitems/42")));
            assertTrue(requests.stream().anyMatch(value -> value.startsWith("POST /org/Velos/_apis/git/repositories/repo-guid/pullrequests")));
            assertTrue(requests.stream().anyMatch(value -> value.startsWith("GET /org/Velos/_apis/git/repositories/repo-guid/pullrequests/8")));
            assertTrue(authorizationHeaders.stream().allMatch(value -> value.equals("Bearer test-token")));
            assertFalse(requests.toString().contains("test-token"));
        } finally {
            server.stop(0);
        }
    }

    @Test void updatesAnExistingOpenPullRequestForTheBranch() throws Exception {
        List<String> requests = new ArrayList<>();
        List<String> authorizationHeaders = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            authorizationHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            requests.add(method + " " + path + " " + body);
            String response = "{}";
            if (method.equals("GET") && path.endsWith("/_apis/git/repositories/yocto")) response = "{\"id\":\"repo-guid\",\"defaultBranch\":\"refs/heads/main\",\"project\":{\"id\":\"project-guid\"}}";
            else if (method.equals("GET") && path.endsWith("/_apis/git/repositories/repo-guid/pullrequests")) response = "{\"value\":[{\"pullRequestId\":9,\"artifactId\":\"vstfs:///Git/PullRequestId/project-guid/repo-guid/9\"}]}";
            else if (method.equals("GET") && path.endsWith("/_apis/wit/workitems/42")) response = "{\"id\":42,\"relations\":[]}";
            else if (method.equals("PATCH") && path.endsWith("/_apis/git/repositories/repo-guid/pullrequests/9")) response = "{\"pullRequestId\":9}";
            else if (method.equals("PATCH") && path.endsWith("/_apis/wit/workitems/42")) response = "{}";
            else {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length());
            exchange.getResponseBody().write(response.getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();
        try {
            AzureDevOps api = new AzureDevOps("org", "test-token", "http://127.0.0.1:" + server.getAddress().getPort());
            JsonNode pr = api.createPullRequest("Velos", "yocto", "dev/mart/job", "", "Updated title", "Updated body", "42");
            assertEquals("9", pr.path("pullRequestId").asText());
            assertTrue(requests.stream().anyMatch(value -> value.startsWith("PATCH /org/Velos/_apis/git/repositories/repo-guid/pullrequests/9")
                    && value.contains("Updated title") && !value.contains("workItemRefs")));
            assertFalse(requests.stream().anyMatch(value -> value.startsWith("POST /")));
            assertTrue(requests.stream().anyMatch(value -> value.startsWith("PATCH /org/Velos/_apis/wit/workitems/42")
                    && value.contains("/relations/-") && value.contains("ArtifactLink")
                    && value.contains("vstfs:///Git/PullRequestId/project-guid/repo-guid/9")));
            assertTrue(requests.stream().anyMatch(value -> value.startsWith("PATCH /org/Velos/_apis/wit/workitems/42")
                    && value.contains("System.History") && value.contains(pr.path("url").asText())));
            assertTrue(authorizationHeaders.stream().allMatch(value -> value.equals("Bearer test-token")));
        } finally {
            server.stop(0);
        }
    }
}
