package darkm.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import darkm.Store;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/** Local HTTP transport for the upstream web application. */
public final class WebServer implements AutoCloseable {
    public interface Backend {
        Response handle(String method, String path, Map<String, String> query, JsonNode body) throws Exception;
    }

    public record Response(int status, JsonNode body) {
        public static Response ok(JsonNode body) { return new Response(200, body); }
        public static Response noContent() { return new Response(204, null); }
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String COOKIE = "darkm_session";
    private final HttpServer server;
    private final Path staticDir;
    private final Backend backend;
    private final Store store;
    private final String token;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private record Person(String name, String scope) {}
    private static final class Session {
        final String id, name, created, agent, address;
        volatile String lastSeen;
        Session(String id, String name, String created, String agent, String address) {
            this.id = id; this.name = name; this.created = created; this.lastSeen = created; this.agent = agent; this.address = address;
        }
    }

    public WebServer(int port, Path staticDir, Store store, Backend backend) throws IOException {
        this(port, staticDir, store, backend, loadToken());
    }

    WebServer(int port, Path staticDir, Store store, Backend backend, String token) throws IOException {
        this.staticDir = staticDir.toAbsolutePath().normalize();
        this.backend = backend;
        this.store = store;
        this.token = token;
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    }

    public void start() { server.start(); }
    public int port() { return server.getAddress().getPort(); }
    @Override public void close() { server.stop(0); }

    private static String loadToken() throws IOException {
        String env = System.getenv("DARKM_TOKEN");
        if (env != null && !env.isBlank()) return env;
        Path path = Path.of(".darkm", "darkm-web.token").toAbsolutePath();
        Files.createDirectories(path.getParent());
        if (!Files.exists(path)) {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(path, randomToken());
        }
        String value = Files.readString(path).trim();
        if (value.isEmpty()) throw new IOException("Empty web token file: " + path);
        System.out.println("Web sign-in token file: " + path);
        return value;
    }

    private static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.getResponseHeaders().set("X-Frame-Options", "DENY");
            exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
            exchange.getResponseHeaders().set("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; connect-src 'self'; img-src 'self' blob: https://avatars.githubusercontent.com; font-src 'self'; base-uri 'self'; frame-ancestors 'none'");
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            if (!validHost(exchange)) { error(exchange, 403, "invalid host"); return; }
            if (path.equals("/healthz")) { json(exchange, 200, JSON.createObjectNode().put("status", "ok")); return; }
            if (path.equals("/api/v1/auth/status") && method.equals("GET")) {
                ObjectNode body = JSON.createObjectNode().put("authenticated", person(exchange) != null).put("token_signin_enabled", true);
                body.putArray("methods");
                json(exchange, 200, body);
                return;
            }
            if (!sameOrigin(exchange)) { error(exchange, 403, "invalid origin"); return; }
            if (path.equals("/api/v1/session") && method.equals("POST")) {
                JsonNode request = readJson(exchange);
                Person person = tokenOwner(request.path("token").asText());
                if (person == null || !person.scope().isBlank()) { error(exchange, 401, "invalid token"); return; }
                String session = randomToken();
                sessions.put(session, new Session(randomToken(), person.name(), Instant.now().toString(), exchange.getRequestHeaders().getFirst("User-Agent"), exchange.getRemoteAddress().getAddress().getHostAddress()));
                exchange.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + session + "; Path=/; HttpOnly; SameSite=Strict");
                json(exchange, 200, JSON.createObjectNode().put("name", person.name()));
                return;
            }
            if (path.startsWith("/api/") || path.startsWith("/darkm/")) {
                Person person = person(exchange);
                if (person == null) { error(exchange, 401, "a token is required"); return; }
                if (!permitted(person, method, path)) { error(exchange, 403, "This token cannot perform that action"); return; }
                if (path.equals("/api/v1/session") && method.equals("DELETE")) {
                    sessions.remove(cookie(exchange));
                    exchange.getResponseHeaders().add("Set-Cookie", COOKIE + "=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0");
                    exchange.sendResponseHeaders(204, -1);
                    return;
                }
                if (path.equals("/api/v1/me") && method.equals("GET")) {
                    json(exchange, 200, JSON.createObjectNode().put("auth_method", "token").put("role", "admin").put("token_name", person.name()));
                    return;
                }
                if (path.equals("/api/v1/me/sessions") && method.equals("GET")) {
                    ObjectNode result = JSON.createObjectNode();
                    ArrayNode list = result.putArray("sessions");
                    String current = cookie(exchange);
                    sessions.forEach((secret, session) -> {
                        if (!session.name.equals(person.name())) return;
                        list.addObject().put("id", session.id).put("auth_method", "token").put("user_agent", session.agent)
                                .put("ip_address", session.address).put("created_at", session.created).put("last_seen_at", session.lastSeen).put("current", secret.equals(current));
                    });
                    json(exchange, 200, result);
                    return;
                }
                if (path.startsWith("/api/v1/me/sessions/") && method.equals("DELETE")) {
                    String id = path.substring("/api/v1/me/sessions/".length());
                    boolean removed = sessions.entrySet().removeIf(entry -> entry.getValue().name.equals(person.name()) && entry.getValue().id.equals(id));
                    if (!removed) { error(exchange, 404, "session not found"); return; }
                    exchange.sendResponseHeaders(204, -1);
                    return;
                }
                JsonNode request = readJson(exchange);
                Response result = tokenRequest(person, method, path, request);
                if (result == null) result = backend.handle(method, path, query(exchange.getRequestURI().getRawQuery()), request);
                if (result == null) { error(exchange, 404, "not found"); return; }
                json(exchange, result.status(), result.body());
                return;
            }
            if (!method.equals("GET") && !method.equals("HEAD")) { error(exchange, 405, "method not allowed"); return; }
            staticFile(exchange, path, method.equals("HEAD"));
        } catch (IllegalArgumentException ex) {
            error(exchange, 400, ex.getMessage());
        } catch (Exception ex) {
            System.err.println("Web request failed: " + ex);
            error(exchange, 500, "internal error");
        } finally {
            exchange.close();
        }
    }

    private boolean validHost(HttpExchange exchange) {
        String host = exchange.getRequestHeaders().getFirst("Host");
        if (host == null) return false;
        try {
            String name = URI.create("http://" + host).getHost();
            return "localhost".equalsIgnoreCase(name) || "127.0.0.1".equals(name) || "[::1]".equals(name) || "::1".equals(name);
        } catch (IllegalArgumentException ex) { return false; }
    }

    private boolean sameOrigin(HttpExchange exchange) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin == null || exchange.getRequestMethod().equals("GET") || exchange.getRequestMethod().equals("HEAD")) return true;
        try {
            URI uri = URI.create(origin);
            return "http".equalsIgnoreCase(uri.getScheme()) && uri.getRawAuthority().equalsIgnoreCase(exchange.getRequestHeaders().getFirst("Host"));
        } catch (RuntimeException ex) { return false; }
    }

    private Person person(HttpExchange exchange) throws Exception {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        if (authorization != null) return authorization.startsWith("Bearer ") ? tokenOwner(authorization.substring(7)) : null;
        Session session = sessions.get(cookie(exchange));
        if (session == null) return null;
        session.lastSeen = Instant.now().toString();
        String name = session.name;
        if (name.equals("local")) return new Person(name, "");
        ObjectNode saved = store.get("web_token", name);
        if (saved == null || saved.hasNonNull("revoked_at")) return null;
        return new Person(name, saved.path("scope").asText());
    }

    private Person tokenOwner(String candidate) throws Exception {
        if (matches(candidate)) return new Person("local", "");
        String digest = digest(candidate);
        for (ObjectNode saved : store.list("web_token")) {
            if (!saved.hasNonNull("revoked_at") && MessageDigest.isEqual(digest.getBytes(StandardCharsets.UTF_8), saved.path("hash").asText().getBytes(StandardCharsets.UTF_8)))
                return new Person(saved.path("name").asText(), saved.path("scope").asText());
        }
        return null;
    }

    private static boolean permitted(Person person, String method, String path) {
        if (person.scope().isBlank()) return true;
        boolean read = path.startsWith("/api/v1/tickets") || path.startsWith("/api/v1/runs/")
                || path.equals("/api/v1/automations") || path.equals("/api/v1/stats")
                || path.equals("/api/v1/pipelines") || path.equals("/api/v1/repositories") || path.equals("/api/v1/runners");
        if (method.equals("GET")) return read;
        if (!person.scope().equals("run") || !method.equals("POST")) return false;
        return path.equals("/darkm/run") || path.matches("/api/v1/tickets/[^/]+/(cancel|rerun|approve|deny)")
                || path.matches("/api/v1/automations/[^/]+/run");
    }

    private Response tokenRequest(Person person, String method, String path, JsonNode body) throws Exception {
        if (!path.equals("/api/v1/tokens") && !path.startsWith("/api/v1/tokens/")) return null;
        if (path.equals("/api/v1/tokens") && method.equals("GET")) return Response.ok(tokenList(person));
        if (path.equals("/api/v1/tokens") && method.equals("POST")) {
            String name = body.path("name").asText().trim();
            String role = body.path("role").asText("operator");
            String scope = body.path("scope").asText("");
            if (!name.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}") || name.equals("local")) throw new IllegalArgumentException("Invalid token name");
            if (!role.equals("operator") || !java.util.Set.of("", "run", "read").contains(scope)) throw new IllegalArgumentException("Unsupported token role or scope");
            if (store.get("web_token", name) != null) return new Response(409, JSON.createObjectNode().put("error", "Token name already exists"));
            ObjectNode saved = JSON.createObjectNode().put("name", name).put("role", role).put("scope", scope).put("created_at", Instant.now().toString());
            return createToken(person, saved);
        }
        String suffix = path.substring("/api/v1/tokens/".length());
        boolean regenerate = suffix.endsWith("/regenerate");
        String name = regenerate ? suffix.substring(0, suffix.length() - "/regenerate".length()) : suffix;
        if (name.contains("/") || name.equals("local")) return null;
        ObjectNode saved = store.get("web_token", name);
        if (saved == null || saved.hasNonNull("revoked_at")) return new Response(404, JSON.createObjectNode().put("error", "Token not found"));
        if (regenerate && method.equals("POST")) {
            sessions.values().removeIf(value -> value.name.equals(name));
            return createToken(person, saved);
        }
        if (!regenerate && method.equals("DELETE")) {
            saved.put("revoked_at", Instant.now().toString()); saved.remove("hash");
            store.put("web_token", name, saved);
            sessions.values().removeIf(value -> value.name.equals(name));
            return person.name().equals(name) ? Response.noContent() : Response.ok(tokenList(person));
        }
        return null;
    }

    private Response createToken(Person person, ObjectNode saved) throws Exception {
        String secret = randomToken();
        saved.put("hash", digest(secret)).put("prefix", secret.substring(0, 6));
        store.put("web_token", saved.path("name").asText(), saved);
        ObjectNode response = tokenList(person);
        response.put("name", saved.path("name").asText()).put("role", "operator").put("scope", saved.path("scope").asText()).put("token", secret);
        return new Response(201, response);
    }

    private ObjectNode tokenList(Person person) throws Exception {
        ObjectNode response = JSON.createObjectNode();
        ArrayNode tokens = response.putArray("tokens");
        tokens.addObject().put("name", "local").put("role", "operator").put("scope", "").put("protected", true).put("current", person.name().equals("local"));
        for (ObjectNode token : store.list("web_token")) {
            token.remove("hash"); token.put("current", person.name().equals(token.path("name").asText())); tokens.add(token);
        }
        return response;
    }

    private static String digest(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private boolean matches(String candidate) {
        return MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), candidate.getBytes(StandardCharsets.UTF_8));
    }

    private static String cookie(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Cookie");
        if (header != null) for (String part : header.split(";")) {
            String value = part.trim();
            if (value.startsWith(COOKIE + "=")) return value.substring(COOKIE.length() + 1);
        }
        return "";
    }

    private static JsonNode readJson(HttpExchange exchange) throws IOException {
        byte[] bytes = exchange.getRequestBody().readNBytes(1024 * 1024 + 1);
        if (bytes.length > 1024 * 1024) throw new IllegalArgumentException("request body too large");
        if (bytes.length == 0) return JSON.createObjectNode();
        try { return JSON.readTree(bytes); }
        catch (IOException ex) { throw new IllegalArgumentException("invalid JSON"); }
    }

    private static Map<String, String> query(String query) {
        Map<String, String> result = new java.util.LinkedHashMap<>();
        if (query == null) return result;
        for (String part : query.split("&")) {
            String[] pair = part.split("=", 2);
            result.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8), pair.length > 1 ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : "");
        }
        return result;
    }

    private void staticFile(HttpExchange exchange, String name, boolean head) throws IOException {
        Path file = staticDir.resolve(name.substring(1)).normalize();
        if (!file.startsWith(staticDir)) { error(exchange, 404, "not found"); return; }
        if (Files.isDirectory(file)) file = file.resolve("index.html");
        if (!Files.isRegularFile(file)) { error(exchange, 404, "not found"); return; }
        String contentType = switch (file.getFileName().toString().replaceAll("^.*\\.", "")) {
            case "html" -> "text/html; charset=utf-8";
            case "js" -> "text/javascript; charset=utf-8";
            case "css" -> "text/css; charset=utf-8";
            case "svg" -> "image/svg+xml";
            case "woff2" -> "font/woff2";
            case "png" -> "image/png";
            case "ico" -> "image/x-icon";
            default -> "application/octet-stream";
        };
        exchange.getResponseHeaders().set("Content-Type", contentType);
        if (head) { exchange.getResponseHeaders().set("Content-Length", Long.toString(Files.size(file))); exchange.sendResponseHeaders(200, -1); return; }
        exchange.sendResponseHeaders(200, Files.size(file));
        Files.copy(file, exchange.getResponseBody());
    }

    private static void error(HttpExchange exchange, int status, String message) throws IOException {
        json(exchange, status, JSON.createObjectNode().put("error", message));
    }

    private static void json(HttpExchange exchange, int status, JsonNode value) throws IOException {
        if (status == 204) { exchange.sendResponseHeaders(status, -1); return; }
        byte[] data = JSON.writeValueAsBytes(value == null ? JSON.nullNode() : value);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, data.length);
        exchange.getResponseBody().write(data);
    }
}
