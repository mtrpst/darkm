package darkm.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import darkm.Store;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** Dashboard figures computed from recorded local jobs and runs. */
public final class Statistics {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Store store;

    public Statistics(Store store) { this.store = store; }

    public WebServer.Response handle(String method, String path, Map<String, String> query) throws Exception {
        if (!method.equals("GET") || !path.equals("/api/v1/stats")) return null;
        int days;
        try { days = Integer.parseInt(query.getOrDefault("days", "14")); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("days must be a number from 1 to 90"); }
        if (days < 1 || days > 90) throw new IllegalArgumentException("days must be a number from 1 to 90");
        String repo = query.getOrDefault("repo", "");
        return WebServer.Response.ok(calculate(days, repo));
    }

    private ObjectNode calculate(int days, String repo) throws Exception {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        LocalDate first = today.minusDays(days - 1L);
        List<ObjectNode> jobs = store.list("job");
        List<ObjectNode> runs = store.list("run");
        Map<String, ObjectNode> jobsById = new HashMap<>();
        TreeSet<String> repositories = new TreeSet<>();
        Map<String, ObjectNode> daily = new HashMap<>();
        Map<String, Group> pipelines = new HashMap<>(), repos = new HashMap<>(), sources = new HashMap<>();
        ObjectNode result = JSON.createObjectNode().put("days", days);
        if (!repo.isEmpty()) result.put("repo", repo);
        ArrayNode dailyArray = result.putArray("daily");
        for (LocalDate day = first; !day.isAfter(today); day = day.plusDays(1)) {
            ObjectNode entry = dailyArray.addObject().put("day", day.toString()).put("jobs", 0)
                    .put("succeeded", 0).put("failed", 0).put("cancelled", 0);
            entry.putObject("steps");
            daily.put(day.toString(), entry);
        }
        Counts jobCounts = new Counts();
        for (ObjectNode job : jobs) {
            jobsById.put(job.path("id").asText(), job);
            String name = job.path("repo").asText();
            if (!name.isBlank()) repositories.add(name);
            LocalDate created = date(job.path("created_at"));
            if (created == null || created.isBefore(first) || created.isAfter(today) || (!repo.isEmpty() && !repo.equals(name))) continue;
            String state = job.path("state").asText();
            jobCounts.add(state);
            group(pipelines, job.path("pipeline").asText()).jobs.add(state);
            group(repos, name).jobs.add(state);
            group(sources, job.path("source").asText()).jobs.add(state);
            increment(daily.get(created.toString()), "jobs");
        }
        int succeeded = 0, failed = 0, cancelled = 0, endedCount = 0;
        List<Long> runTimes = new ArrayList<>(), waitTimes = new ArrayList<>();
        for (ObjectNode run : runs) {
            ObjectNode job = jobsById.get(run.path("job_id").asText());
            if (job == null || (!repo.isEmpty() && !repo.equals(job.path("repo").asText()))) continue;
            LocalDate ended = date(run.path("ended_at"));
            if (ended == null || ended.isBefore(first) || ended.isAfter(today)) continue;
            endedCount++;
            String status = run.path("status").asText();
            ObjectNode day = daily.get(ended.toString());
            switch (status) {
                case "succeeded", "completed" -> { succeeded++; increment(day, "succeeded"); }
                case "cancelled" -> { cancelled++; increment(day, "cancelled"); }
                case "waiting" -> { }
                default -> { failed++; increment(day, "failed"); }
            }
            Long length = between(run.path("started_at"), run.path("ended_at"));
            Long wait = between(run.path("created_at"), run.path("started_at"));
            if (length != null) runTimes.add(length);
            if (wait != null) waitTimes.add(wait);
            group(pipelines, job.path("pipeline").asText()).addRun(length);
            group(repos, job.path("repo").asText()).addRun(length);
            group(sources, job.path("source").asText()).addRun(length);
        }
        result.set("repositories", JSON.valueToTree(repositories));
        result.set("jobs", jobCounts.json());
        result.set("runs", JSON.createObjectNode().put("total", endedCount).put("succeeded", succeeded).put("failed", failed).put("cancelled", cancelled));
        if (succeeded + failed > 0) result.put("success_rate", (double) succeeded / (succeeded + failed));
        else result.putNull("success_rate");
        result.set("run_millis", spread(runTimes));
        result.set("wait_millis", spread(waitTimes));
        result.set("presets", groupViews(pipelines));
        result.set("repos", groupViews(repos));
        result.set("sources", groupViews(sources));
        result.putArray("models");
        result.putArray("model_steps");
        result.putArray("steps");
        // The current store records no model usage, prices or PR timestamps.
        // Leave those metrics absent so that missing data is not reported as zero.
        if (endedCount > 0) result.put("cost_unknown", endedCount);
        return result;
    }

    private static Group group(Map<String, Group> groups, String name) {
        return groups.computeIfAbsent(name, Group::new);
    }

    private static ArrayNode groupViews(Map<String, Group> groups) {
        ArrayNode result = JSON.createArrayNode();
        groups.values().stream().sorted((a, b) -> {
            int count = Integer.compare(b.jobs.total, a.jobs.total);
            return count == 0 ? a.name.compareTo(b.name) : count;
        }).forEach(group -> {
            ObjectNode value = result.addObject().put("name", group.name).put("runs", group.runs);
            value.set("jobs", group.jobs.json());
            Long median = percentile(group.runTimes, 50);
            if (median == null) value.putNull("run_millis"); else value.put("run_millis", median);
            if (group.runs > 0) value.put("cost_unknown", group.runs);
        });
        return result;
    }

    private static ObjectNode spread(List<Long> values) {
        ObjectNode result = JSON.createObjectNode();
        Long median = percentile(values, 50), p90 = percentile(values, 90);
        if (median == null) result.putNull("median"); else result.put("median", median);
        if (p90 == null) result.putNull("p90"); else result.put("p90", p90);
        return result;
    }

    private static Long percentile(List<Long> values, int percent) {
        if (values.isEmpty()) return null;
        List<Long> sorted = values.stream().sorted().toList();
        return sorted.get((percent * sorted.size() + 99) / 100 - 1);
    }

    private static LocalDate date(JsonNode value) {
        try { return Instant.parse(value.asText()).atZone(ZoneOffset.UTC).toLocalDate(); }
        catch (DateTimeParseException e) { return null; }
    }

    private static Long between(JsonNode first, JsonNode last) {
        try { return Duration.between(Instant.parse(first.asText()), Instant.parse(last.asText())).toMillis(); }
        catch (DateTimeParseException e) { return null; }
    }

    private static void increment(ObjectNode node, String field) { node.put(field, node.path(field).asInt() + 1); }

    private static final class Counts {
        int total, active, waiting, done, failed, cancelled;
        void add(String state) {
            total++;
            switch (state) {
                case "working" -> active++;
                case "waiting" -> waiting++;
                case "done", "pr_ready" -> done++;
                case "cancelled" -> cancelled++;
                case "failed" -> failed++;
            }
        }
        ObjectNode json() {
            return JSON.createObjectNode().put("total", total).put("active", active).put("waiting", waiting)
                    .put("done", done).put("failed", failed).put("cancelled", cancelled);
        }
    }

    private static final class Group {
        final String name;
        final Counts jobs = new Counts();
        final List<Long> runTimes = new ArrayList<>();
        int runs;
        Group(String name) { this.name = name; }
        void addRun(Long length) { runs++; if (length != null) runTimes.add(length); }
    }
}
