package darkm.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Makes the Codex event stream readable in the job log. */
final class CodexOutput {
    private static final ObjectMapper JSON = new ObjectMapper();

    static String readable(String line) {
        if (!line.startsWith("{")) return line;
        try {
            JsonNode event = JSON.readTree(line);
            String type = event.path("type").asText();
            JsonNode item = event.path("item");
            String kind = item.path("type").asText();
            return switch (type) {
                case "thread.started" -> "Codex started";
                case "turn.started", "item.updated" -> "";
                case "turn.completed" -> "Finished turn";
                case "turn.failed" -> "Stopped: " + event.path("error").path("message").asText();
                case "error" -> "Error: " + event.path("message").asText();
                case "item.started" -> kind.equals("command_execution") ? "▸ Run " + item.path("command").asText() : "";
                case "item.completed" -> switch (kind) {
                    case "agent_message" -> item.path("text").asText();
                    case "command_execution" -> item.path("exit_code").asInt(0) == 0 ? "" : "Command failed with status " + item.path("exit_code").asInt();
                    case "file_change" -> fileChanges(item);
                    case "web_search" -> "▸ Search the web for " + item.path("query").asText();
                    case "mcp_tool_call" -> "▸ Use " + item.path("server").asText() + " " + item.path("tool").asText();
                    case "error" -> "Error: " + item.path("text").asText();
                    default -> "";
                };
                default -> line;
            };
        } catch (Exception e) {
            return line;
        }
    }

    private static String fileChanges(JsonNode item) {
        StringBuilder text = new StringBuilder();
        for (JsonNode change : item.path("changes")) {
            if (!text.isEmpty()) text.append('\n');
            text.append("▸ Edit ").append(change.path("path").asText());
        }
        return text.toString();
    }
}
