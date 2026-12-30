package darkm.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

/** Factory agents and automations. */
public final class Factory {
    private final Map<String, ObjectNode> agents;
    private final Map<String, ObjectNode> automations;

    private Factory(Map<String, ObjectNode> agents, Map<String, ObjectNode> automations) {
        this.agents = agents;
        this.automations = automations;
    }

    public static Factory load(Path directory) throws IOException {
        ObjectNode agentDefaults = DarkMConfig.YAML.createObjectNode();
        Path consolidated = directory.resolve("factory.yaml");
        if (Files.exists(consolidated)) {
            JsonNode document = DarkMConfig.YAML.readTree(consolidated.toFile());
            if (document != null && document.path("agent_defaults").isObject())
                agentDefaults.setAll((ObjectNode) document.path("agent_defaults"));
        }
        Map<String, ObjectNode> agents = loadMarkdown(directory.resolve("agents"));
        for (ObjectNode agent : agents.values()) {
            agentDefaults.properties().forEach(entry -> {
                if (!agent.has(entry.getKey())) agent.set(entry.getKey(), entry.getValue().deepCopy());
            });
        }
        return new Factory(agents, loadMarkdown(directory.resolve("automations")));
    }

    private static Map<String, ObjectNode> loadMarkdown(Path directory) throws IOException {
        Map<String, ObjectNode> result = new LinkedHashMap<>();
        if (!Files.isDirectory(directory)) return result;
        try (Stream<Path> paths = Files.list(directory)) {
            for (Path path : paths.filter(Files::isRegularFile).sorted().toList()) {
                String filename = path.getFileName().toString();
                if (!filename.endsWith(".md")) continue;
                String name = filename.substring(0, filename.length() - 3);
                String content = Files.readString(path).replace("\r\n", "\n");
                ObjectNode item = DarkMConfig.YAML.createObjectNode();
                if (content.startsWith("---\n")) {
                    int end = content.indexOf("\n---", 4);
                    if (end < 0) throw new IOException("Missing front matter closing delimiter in " + path);
                    JsonNode metadata = DarkMConfig.YAML.readTree(content.substring(4, end));
                    if (metadata != null && metadata.isObject()) item.setAll((ObjectNode) metadata);
                    int body = end + 4;
                    if (body < content.length() && content.charAt(body) == '\n') body++;
                    content = content.substring(body);
                }
                item.put("name", name);
                item.put("prompt", content);
                result.put(name, item);
            }
        }
        return result;
    }

    public Map<String, ObjectNode> agents() { return Map.copyOf(agents); }
    public ObjectNode agent(String name) { return agents.get(name); }
    public Map<String, ObjectNode> automations() { return Map.copyOf(automations); }
}
