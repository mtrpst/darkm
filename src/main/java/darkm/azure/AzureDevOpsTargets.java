package darkm.azure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import darkm.Store;
import darkm.config.DarkMConfig;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Azure DevOps organization and repository targets saved by the app. */
public final class AzureDevOpsTargets {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final DarkMConfig config;
    private final Store store;

    public record Target(String project, String repository, String source) {}

    public AzureDevOpsTargets(DarkMConfig config, Store store) {
        this.config = config;
        this.store = store;
    }

    public String organization() throws Exception {
        ObjectNode saved = store.get("setting", "azure_devops");
        String organization = saved == null ? "" : saved.path("organization").asText("").trim();
        return organization.isBlank() ? config.azureOrganization() : organization;
    }

    public List<Target> targets() throws Exception {
        String organization = organization();
        if (organization.isBlank()) return List.of();
        Map<String, Target> targets = new LinkedHashMap<>();
        if (organization.equalsIgnoreCase(config.azureOrganization())) {
            for (DarkMConfig.AzureTarget target : config.azureTargets()) {
                targets.put(key(target.project(), target.repository()), new Target(target.project(), target.repository(), "config"));
            }
        }
        for (ObjectNode saved : store.list("azure_target")) {
            if (!organization.equalsIgnoreCase(saved.path("organization").asText())) continue;
            Target target = new Target(saved.path("project").asText(), saved.path("repository").asText(), "app");
            targets.putIfAbsent(key(target.project(), target.repository()), target);
        }
        return List.copyOf(targets.values());
    }

    public boolean hasTarget(String project, String repository) throws Exception {
        return targets().stream().anyMatch(target -> target.project().equalsIgnoreCase(project)
                && target.repository().equalsIgnoreCase(repository));
    }

    public boolean add(String organization, String project, String repository) throws Exception {
        String selectedOrganization = organization == null || organization.isBlank() ? organization() : organization.trim();
        String selectedProject = project == null ? "" : project.trim();
        String selectedRepository = repository == null ? "" : repository.trim();
        if (!validOrganization(selectedOrganization))
            throw new IllegalArgumentException("Enter a valid Azure DevOps organization");
        if (!validName(selectedProject) || !validName(selectedRepository))
            throw new IllegalArgumentException("Enter an Azure DevOps project and repository name");
        if (hasTarget(selectedOrganization, selectedProject, selectedRepository)) return false;

        if (!selectedOrganization.equalsIgnoreCase(config.azureOrganization())) {
            store.put("setting", "azure_devops", JSON.createObjectNode().put("organization", selectedOrganization));
        } else {
            ObjectNode saved = store.get("setting", "azure_devops");
            if (saved != null && !saved.path("organization").asText().equalsIgnoreCase(selectedOrganization)) {
                store.put("setting", "azure_devops", JSON.createObjectNode().put("organization", selectedOrganization));
            }
        }
        ObjectNode target = JSON.createObjectNode().put("organization", selectedOrganization)
                .put("project", selectedProject).put("repository", selectedRepository);
        store.put("azure_target", key(selectedOrganization, selectedProject, selectedRepository), target);
        return true;
    }

    public boolean remove(String project, String repository) throws Exception {
        String id = key(organization(), project, repository);
        ObjectNode saved = store.get("azure_target", id);
        if (saved == null) return false;
        store.delete("azure_target", id);
        return true;
    }

    public static boolean validOrganization(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}");
    }

    public static boolean validName(String value) {
        return value != null && !value.isBlank() && value.length() <= 128 && !value.equals(".") && !value.equals("..")
                && !value.contains("/") && !value.contains("\\") && value.chars().noneMatch(Character::isISOControl);
    }

    private boolean hasTarget(String organization, String project, String repository) throws Exception {
        if (organization.equalsIgnoreCase(config.azureOrganization()) && config.hasAzureTarget(project, repository)) return true;
        for (ObjectNode saved : store.list("azure_target")) {
            if (organization.equalsIgnoreCase(saved.path("organization").asText())
                    && project.equalsIgnoreCase(saved.path("project").asText())
                    && repository.equalsIgnoreCase(saved.path("repository").asText())) return true;
        }
        return false;
    }

    private static String key(String project, String repository) {
        return (project + "/" + repository).toLowerCase(Locale.ROOT);
    }

    private static String key(String organization, String project, String repository) {
        return (organization + "/" + project + "/" + repository).toLowerCase(Locale.ROOT);
    }
}
