package darkm.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import darkm.Store;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WebServerTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();

    @Test void scopedTokensCannotChangeJobsOrSignIn() throws Exception {
        try (Store store = new Store(directory.resolve("test.db"));
             WebServer server = new WebServer(0, directory, store, (method, path, query, body) -> WebServer.Response.ok(json.createObjectNode()), "local-test-secret")) {
            server.start();
            String base = "http://localhost:" + server.port();
            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> created = client.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/tokens"))
                    .header("Authorization", "Bearer local-test-secret").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"reader\",\"role\":\"operator\",\"scope\":\"read\"}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(201, created.statusCode());
            JsonNode response = json.readTree(created.body());
            String token = response.path("token").asText();
            assertFalse(token.isBlank());
            assertFalse(created.body().contains("hash"));
            assertEquals(200, send(client, base + "/api/v1/tickets", token, "GET"));
            assertEquals(403, send(client, base + "/darkm/run", token, "POST"));
            assertEquals(403, send(client, base + "/api/v1/tokens", token, "GET"));
            HttpResponse<String> login = client.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/session"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.createObjectNode().put("token", token).toString())).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(401, login.statusCode());
            HttpResponse<String> regenerated = client.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/tokens/reader/regenerate"))
                    .header("Authorization", "Bearer local-test-secret").POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(201, regenerated.statusCode());
            assertEquals(401, send(client, base + "/api/v1/tickets", token, "GET"));
            assertEquals(200, send(client, base + "/api/v1/tickets", json.readTree(regenerated.body()).path("token").asText(), "GET"));

            HttpResponse<String> person = client.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/tokens"))
                    .header("Authorization", "Bearer local-test-secret").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"person\",\"role\":\"operator\"}")).build(), HttpResponse.BodyHandlers.ofString());
            String personToken = json.readTree(person.body()).path("token").asText();
            HttpResponse<String> personLogin = client.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/session"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.createObjectNode().put("token", personToken).toString())).build(), HttpResponse.BodyHandlers.ofString());
            String cookie = personLogin.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
            HttpRequest.Builder account = HttpRequest.newBuilder(URI.create(base + "/api/v1/me")).header("Cookie", cookie);
            assertEquals(200, client.send(account.build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            client.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/tokens/person/regenerate"))
                    .header("Authorization", "Bearer local-test-secret").POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(401, client.send(account.build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }

    private int send(HttpClient client, String url, String token, String method) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Bearer " + token);
        if (method.equals("POST")) request.POST(HttpRequest.BodyPublishers.ofString("{}"));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }
}
