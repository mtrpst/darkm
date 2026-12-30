package darkm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Small JSON-RPC client for one persistent local Codex app-server process. */
public final class CodexAppServer implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private Process process;
    private BufferedReader reader;
    private BufferedWriter writer;
    private long nextId;
    private String threadId;
    private String memoryEnabledThreadId;
    private volatile long contextTokens = -1;
    private volatile long modelContextWindow = -1;
    private final boolean allowAzureReads;
    private volatile ObjectNode configuration = JSON.createObjectNode().put("model", "gpt-6-luna").put("effort", "xhigh");
    private volatile ArrayNode azureTools = JSON.createArrayNode();

    public CodexAppServer() { this(true); }
    CodexAppServer(boolean allowAzureReads) { this.allowAzureReads = allowAzureReads; }

    public synchronized void configure(String model, String effort) {
        configuration = JSON.createObjectNode().put("model", model).put("effort", effort);
    }

    public ObjectNode configuration() { return configuration.deepCopy(); }
    public JsonNode azureTools() { return azureTools.deepCopy(); }

    public synchronized ArrayNode models() throws Exception {
        ensureStarted();
        ArrayNode models = JSON.createArrayNode();
        ObjectNode params = JSON.createObjectNode();
        while (true) {
            JsonNode page = request("model/list", params);
            for (JsonNode entry : page.required("data")) {
                ArrayNode efforts = models.addObject().put("id", entry.required("model").asText()).putArray("efforts");
                for (JsonNode option : entry.required("supportedReasoningEfforts")) {
                    efforts.add(option.required("reasoningEffort").asText());
                }
            }
            if (!page.hasNonNull("nextCursor")) return models;
            params.put("cursor", page.get("nextCursor").asText());
        }
    }

    public synchronized String open(String resumeThreadId) throws Exception {
        if (process != null && process.isAlive() && resumeThreadId != null && resumeThreadId.equals(threadId)) {
            enableThreadMemory();
            return threadId;
        }
        ensureStarted();
        ObjectNode params = JSON.createObjectNode().put("model", configuration.get("model").asText()).put("approvalPolicy", "never").put("sandbox", "read-only");
        // Codex merges MCP settings, so an empty map leaves the user's servers enabled.
        JsonNode servers = request("config/read", JSON.createObjectNode()).required("config").required("mcp_servers");
        ObjectNode overrides = params.putObject("config").putObject("mcp_servers");
        ArrayNode tools = JSON.createArrayNode();
        servers.fieldNames().forEachRemaining(name -> {
            ObjectNode server = overrides.putObject(name);
            if (allowAzureReads && name.equals("AzureDevOps")) {
                tools.add("core_list_projects").add("wit_work_item").add("wit_query")
                        .add("search_workitem").add("search_code").add("repo_repository").add("repo_file")
                        .add("repo_branch").add("repo_search_commits").add("repo_pull_request").add("repo_pull_request_thread");
                server.set("enabled_tools", tools);
            } else server.put("enabled", false);
        });
        if (resumeThreadId != null && !resumeThreadId.isBlank()) {
            params.put("threadId", resumeThreadId);
            JsonNode result = request("thread/resume", params);
            threadId = result.path("thread").path("id").asText(resumeThreadId);
        } else {
            JsonNode result = request("thread/start", params);
            threadId = result.path("thread").path("id").asText();
            contextTokens = -1;
            modelContextWindow = -1;
        }
        if (threadId == null || threadId.isBlank()) throw new IllegalStateException("Codex did not return a thread id");
        azureTools = tools;
        enableThreadMemory();
        return threadId;
    }

    private void enableThreadMemory() throws Exception {
        if (!allowAzureReads) return;
        if (threadId.equals(memoryEnabledThreadId)) return;
        request("thread/memoryMode/set", JSON.createObjectNode().put("threadId", threadId).put("mode", "enabled"));
        memoryEnabledThreadId = threadId;
    }

    public synchronized String turn(String prompt) throws Exception {
        if (threadId == null || threadId.isBlank()) throw new IllegalStateException("Open a Codex thread first");
        long id = ++nextId;
        ObjectNode params = configuration().put("threadId", threadId).put("approvalPolicy", "never");
        if (!allowAzureReads) params.putObject("sandboxPolicy").put("type", "readOnly").put("networkAccess", false);
        params.putArray("input").addObject().put("type", "text").put("text", prompt);
        send(id, "turn/start", params);
        StringBuilder answer = new StringBuilder();
        while (true) {
            JsonNode message = readMessage();
            if (message.has("id") && message.path("id").asLong(-1) == id) {
                if (message.has("error")) throw new IllegalStateException(message.path("error").path("message").asText("Codex turn failed"));
                continue;
            }
            String method = message.path("method").asText();
            JsonNode event = message.path("params");
            if (!threadId.equals(event.path("threadId").asText())) continue;
            if (method.equals("item/completed")) {
                JsonNode item = event.path("item");
                if (item.path("type").asText().equals("agentMessage")) {
                    answer.setLength(0);
                    answer.append(item.path("text").asText());
                }
            } else if (method.equals("thread/tokenUsage/updated")) {
                JsonNode usage = event.path("tokenUsage");
                if (usage.path("last").has("totalTokens")) contextTokens = usage.path("last").path("totalTokens").asLong(-1);
                if (usage.path("modelContextWindow").asLong(-1) > 0) modelContextWindow = usage.path("modelContextWindow").asLong();
            } else if (method.equals("turn/completed")) {
                String status = event.path("turn").path("status").asText();
                if (!status.isBlank() && !status.equals("completed")) throw new IllegalStateException(event.path("turn").path("error").path("message").asText("Codex turn ended with " + status));
                return answer.toString();
            }
        }
    }

    public ObjectNode contextUsage() {
        if (contextTokens < 0 || modelContextWindow <= 0) return null;
        ObjectNode usage = JSON.createObjectNode().put("usedTokens", contextTokens).put("windowTokens", modelContextWindow);
        usage.put("percent", Math.max(0, Math.min(100, Math.round((double) contextTokens * 100 / modelContextWindow))));
        return usage;
    }

    private void ensureStarted() throws Exception {
        if (process != null && process.isAlive()) return;
        memoryEnabledThreadId = null;
        process = new ProcessBuilder("codex", "app-server", "--stdio", "-c", "features.plugins=false", "-c", "agents.enabled=false", "-c", "features.apps=false",
                "-c", "features.memories=" + allowAzureReads, "-c", "memories.generate_memories=" + allowAzureReads,
                "-c", "memories.use_memories=" + allowAzureReads, "-c", "memories.disable_on_external_context=false")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        ObjectNode clientInfo = JSON.createObjectNode().put("name", "darkm").put("version", "1");
        ObjectNode initialize = JSON.createObjectNode().set("clientInfo", clientInfo);
        initialize.putObject("capabilities").put("experimentalApi", true);
        request("initialize", initialize);
        sendNotification("initialized", JSON.createObjectNode());
    }

    private JsonNode request(String method, JsonNode params) throws Exception {
        long id = ++nextId;
        send(id, method, params);
        while (true) {
            JsonNode message = readMessage();
            if (!message.has("id") || message.path("id").asLong(-1) != id) continue;
            if (message.has("error")) throw new IllegalStateException(message.path("error").path("message").asText("Codex app-server request failed"));
            return message.path("result");
        }
    }

    private synchronized void send(long id, String method, JsonNode params) throws Exception {
        ObjectNode message = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", id).put("method", method);
        message.set("params", params);
        writer.write(message.toString()); writer.newLine(); writer.flush();
    }

    private synchronized void sendNotification(String method, JsonNode params) throws Exception {
        ObjectNode message = JSON.createObjectNode().put("jsonrpc", "2.0").put("method", method);
        message.set("params", params);
        writer.write(message.toString()); writer.newLine(); writer.flush();
    }

    private synchronized JsonNode readMessage() throws Exception {
        String line = reader.readLine();
        if (line == null) throw new IllegalStateException("Codex app-server stopped unexpectedly");
        return JSON.readTree(line);
    }

    @Override public void close() {
        if (process != null) {
            process.destroy();
            try { if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); process.destroyForcibly(); }
            process = null;
        }
    }
}
