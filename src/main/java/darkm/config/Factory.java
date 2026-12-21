package darkm.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/** Factory files in either the consolidated or the directory layout. */
public final class Factory {
    private final Map<String, ObjectNode> pipelines;
    private final Map<String, ObjectNode> agents;
    private final Map<String, ObjectNode> automations;

    private Factory(Map<String, ObjectNode> pipelines, Map<String, ObjectNode> agents,
                    Map<String, ObjectNode> automations) {
        this.pipelines = pipelines;
        this.agents = agents;
        this.automations = automations;
    }

    public static Factory load(Path directory) throws IOException {
        Map<String, ObjectNode> raw = new LinkedHashMap<>();
        ObjectNode agentDefaults = DarkMConfig.YAML.createObjectNode();
        Path consolidated = directory.resolve("factory.yaml");
        if (Files.exists(consolidated)) {
            JsonNode document = DarkMConfig.YAML.readTree(consolidated.toFile());
            if (document != null && document.path("agent_defaults").isObject())
                agentDefaults.setAll((ObjectNode) document.path("agent_defaults"));
            if (document != null && document.path("pipelines").isObject()) {
                document.path("pipelines").properties().forEach(entry -> {
                    if (entry.getValue().isObject()) raw.put(entry.getKey(), (ObjectNode) entry.getValue());
                });
            }
        } else {
            loadYamlDirectory(directory.resolve("presets"), raw);
            loadYamlDirectory(directory.resolve("pipelines"), raw);
        }
        Map<String, ObjectNode> resolved = new LinkedHashMap<>();
        for (String name : raw.keySet()) resolvePipeline(name, raw, resolved, new HashSet<>());
        Map<String, ObjectNode> agents = loadMarkdown(directory.resolve("agents"));
        for (ObjectNode agent : agents.values()) {
            agentDefaults.properties().forEach(entry -> {
                if (!agent.has(entry.getKey())) agent.set(entry.getKey(), entry.getValue().deepCopy());
            });
        }
        return new Factory(resolved, agents, loadMarkdown(directory.resolve("automations")));
    }

    private static void loadYamlDirectory(Path directory, Map<String, ObjectNode> target) throws IOException {
        if (!Files.isDirectory(directory)) return;
        try (Stream<Path> paths = Files.list(directory)) {
            for (Path path : paths.filter(Files::isRegularFile).sorted().toList()) {
                String filename = path.getFileName().toString();
                if (!filename.endsWith(".yaml") && !filename.endsWith(".yml")) continue;
                JsonNode node = DarkMConfig.YAML.readTree(path.toFile());
                if (node == null || !node.isObject()) throw new IOException("Expected a pipeline in " + path);
                String name = filename.substring(0, filename.lastIndexOf('.'));
                if (target.putIfAbsent(name, (ObjectNode) node) != null)
                    throw new IOException("Duplicate pipeline " + name);
            }
        }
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

    private static ObjectNode resolvePipeline(String name, Map<String, ObjectNode> raw,
                                              Map<String, ObjectNode> resolved, Set<String> visiting) throws IOException {
        if (resolved.containsKey(name)) return resolved.get(name);
        ObjectNode child = raw.get(name);
        if (child == null) throw new IOException("Unknown pipeline " + name);
        if (!visiting.add(name)) throw new IOException("Pipeline inheritance cycle involving " + name);
        String base = child.path("extends").asText("");
        ObjectNode result = base.isEmpty() ? DarkMConfig.YAML.createObjectNode()
                : resolvePipeline(base, raw, resolved, visiting).deepCopy();
        ArrayNode steps = result.has("steps") && result.get("steps").isArray()
                ? (ArrayNode) result.get("steps") : DarkMConfig.YAML.createArrayNode();
        merge(result, child, Set.of("steps", "extends"));
        List<JsonNode> ordered = new ArrayList<>();
        steps.forEach(step -> ordered.add(step.deepCopy()));
        Map<String, String> lastAfter = new HashMap<>();
        for (JsonNode value : child.path("steps")) {
            if (!value.isObject()) throw new IOException("Invalid step in pipeline " + name);
            ObjectNode step = ((ObjectNode) value).deepCopy();
            String stepName = step.path("name").asText();
            int existing = indexOf(ordered, stepName);
            if (existing >= 0) {
                ObjectNode merged = ((ObjectNode) ordered.get(existing)).deepCopy();
                for (String command : List.of("run", "agent", "gate", "trigger")) {
                    if (step.has(command)) {
                        for (String old : List.of("run", "agent", "gate", "trigger")) {
                            if (!old.equals(command)) merged.remove(old);
                        }
                        break;
                    }
                }
                merge(merged, step, Set.of("before", "after"));
                ordered.set(existing, merged);
                continue;
            }
            String before = step.path("before").asText("");
            String after = step.path("after").asText("");
            step.remove(List.of("before", "after"));
            if (!before.isEmpty() || !after.isEmpty()) {
                String anchor = !before.isEmpty() ? before : lastAfter.getOrDefault(after, after);
                int index = indexOf(ordered, anchor);
                if (index < 0) throw new IOException("Unknown step " + anchor + " in pipeline " + name);
                ordered.add(before.isEmpty() ? index + 1 : index, step);
                if (!after.isEmpty()) lastAfter.put(after, stepName);
            } else ordered.add(step);
        }
        ArrayNode resultSteps = DarkMConfig.YAML.createArrayNode();
        ordered.forEach(resultSteps::add);
        for (int i = 0; i < ordered.size(); i++) {
            JsonNode step = ordered.get(i);
            if (!step.has("return_to")) continue;
            String target = step.path("return_to").asText("");
            int targetIndex = indexOf(ordered, target);
            if (!step.path("agent").isTextual() || step.path("agent").asText().isBlank() || target.isBlank() || targetIndex < 0 || targetIndex >= i
                    || !ordered.get(targetIndex).path("agent").isTextual() || ordered.get(targetIndex).path("agent").asText().isBlank()) {
                throw new IOException("Invalid return_to for step " + step.path("name").asText() + " in pipeline " + name + ": choose an earlier agent step");
            }
        }
        result.set("steps", resultSteps);
        result.put("name", name);
        visiting.remove(name);
        resolved.put(name, result);
        return result;
    }

    private static int indexOf(List<JsonNode> steps, String name) {
        for (int i = 0; i < steps.size(); i++) if (steps.get(i).path("name").asText().equals(name)) return i;
        return -1;
    }

    private static void merge(ObjectNode target, ObjectNode source, Set<String> ignored) {
        source.properties().forEach(entry -> {
            if (ignored.contains(entry.getKey())) return;
            JsonNode current = target.get(entry.getKey());
            if (current != null && current.isObject() && entry.getValue().isObject())
                merge((ObjectNode) current, (ObjectNode) entry.getValue(), Set.of());
            else target.set(entry.getKey(), entry.getValue().deepCopy());
        });
    }

    public Map<String, ObjectNode> pipelines() { return Map.copyOf(pipelines); }
    public ObjectNode pipeline(String name) { return pipelines.get(name); }
    public Map<String, ObjectNode> agents() { return Map.copyOf(agents); }
    public ObjectNode agent(String name) { return agents.get(name); }
    public Map<String, ObjectNode> automations() { return Map.copyOf(automations); }
}
