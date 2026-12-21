package darkm.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Reads the existing DarkM configuration without changing it. */
public final class DarkMConfig {
    public record AzureTarget(String project, String repository) {}
    static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private final Path directory;
    private final JsonNode config;
    private final JsonNode runner;
    private final Path factoryDirectory;
    private final Factory factory;

    private DarkMConfig(Path directory, JsonNode config, JsonNode runner) throws IOException {
        this.directory = directory;
        this.config = config;
        this.runner = runner;
        this.factoryDirectory = resolve(Path.of(config.path("server").path("factory").asText("factory")));
        this.factory = Factory.load(factoryDirectory);
    }

    public static DarkMConfig load(Path configFile, Path runnerFile) throws IOException {
        Path absolute = configFile.toAbsolutePath().normalize();
        Path directory = absolute.getParent();
        Path runnerPath = runnerFile.isAbsolute() ? runnerFile : directory.resolve(runnerFile);
        return new DarkMConfig(directory, read(absolute), read(runnerPath.normalize()));
    }

    private static JsonNode read(Path file) throws IOException {
        if (!Files.exists(file)) return YAML.createObjectNode();
        JsonNode node = YAML.readTree(file.toFile());
        if (node == null) return YAML.createObjectNode();
        if (!node.isObject()) throw new IOException("Expected a mapping in " + file);
        return node;
    }

    public JsonNode config() { return config; }
    public JsonNode runner() { return runner; }
    public Factory factory() { return factory; }
    public Path factoryDirectory() { return factoryDirectory; }
    public Path directory() { return directory; }
    public Path resolve(Path path) { return path.isAbsolute() ? path.normalize() : directory.resolve(path).normalize(); }

    public String azureOrganization() { return config.path("azure_devops").path("organization").asText("").trim(); }

    public List<AzureTarget> azureTargets() {
        List<AzureTarget> targets = new ArrayList<>();
        if (azureOrganization().isBlank()) return List.of();
        JsonNode projects = config.path("azure_devops").path("projects");
        projects.properties().forEach(project -> {
            JsonNode repositories = project.getValue().path("repositories");
            if (repositories.isArray()) repositories.forEach(repo -> {
                String name = repo.isTextual() ? repo.asText().trim() : repo.path("name").asText("").trim();
                if (!name.isBlank()) targets.add(new AzureTarget(project.getKey(), name));
            });
        });
        return List.copyOf(targets);
    }

    public boolean hasAzureTarget(String project, String repository) {
        return azureTargets().stream().anyMatch(target -> target.project().equalsIgnoreCase(project)
                && target.repository().equalsIgnoreCase(repository));
    }

    /** local_workers overrides runner slots; the existing slots setting remains the default. */
    public int workerCount() {
        JsonNode value = config.path("server").get("local_workers");
        String setting = "server.local_workers";
        if (value == null) {
            value = runner.get("slots");
            setting = "runner.slots";
        }
        if (value == null) return 1;
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0)
            throw new IllegalArgumentException(setting + " must be a non-negative integer");
        return value.intValue();
    }
}
