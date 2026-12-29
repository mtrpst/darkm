package darkm.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Durable scheduler for a published pipeline. The caller persists state after each change. */
public final class PipelineGraph {
    public record Work(String id, JsonNode step, String parallelId) {}

    private final Map<String, JsonNode> steps = new HashMap<>();
    private final String start;

    public PipelineGraph(JsonNode pipeline) {
        if (!pipeline.path("steps").isArray() || pipeline.path("steps").isEmpty())
            throw new IllegalArgumentException("Pipeline must contain steps");
        for (JsonNode step : pipeline.path("steps")) {
            String id = step.path("id").asText("");
            if (!id.matches("[a-zA-Z0-9_-]+") || steps.putIfAbsent(id, step.deepCopy()) != null)
                throw new IllegalArgumentException("Step IDs must be unique and contain only letters, numbers, underscores, or hyphens");
        }
        start = pipeline.path("start").asText("");
        if (!steps.containsKey(start)) throw new IllegalArgumentException("Pipeline start is not a step");
        Set<String> children = new HashSet<>();
        for (JsonNode step : steps.values()) {
            String type = step.path("type").asText("");
            if (!Set.of("agent", "command", "approval", "parallel").contains(type))
                throw new IllegalArgumentException("Unknown step type: " + type);
            if (type.equals("agent") && step.path("agent").asText("").isBlank())
                throw new IllegalArgumentException("Agent step needs an agent: " + step.path("id").asText());
            if (type.equals("command") && step.path("run").asText("").isBlank())
                throw new IllegalArgumentException("Command step needs a command: " + step.path("id").asText());
            if (step.has("maxAttempts") && (!step.path("maxAttempts").isIntegralNumber() || !step.path("maxAttempts").canConvertToInt() || step.path("maxAttempts").asInt() < 1))
                throw new IllegalArgumentException("maxAttempts must be a positive integer");
            validateTarget(step.path("next"));
            JsonNode outcomes = step.path("outcomes");
            if (!outcomes.isMissingNode() && !outcomes.isObject()) throw new IllegalArgumentException("Outcomes must be an object");
            if (type.equals("approval") && (!outcomes.has("approved") || !outcomes.has("changes") || !outcomes.has("stop") || outcomes.path("changes").isNull()))
                throw new IllegalArgumentException("Approval needs approved, changes and stop outcomes, with a changes target");
            outcomes.properties().forEach(entry -> validateTarget(entry.getValue()));
            if (type.equals("parallel")) {
                if (!step.path("branches").isArray() || step.path("branches").isEmpty())
                    throw new IllegalArgumentException("Parallel step needs branches");
                for (JsonNode branch : step.path("branches")) {
                    String id = branch.asText("");
                    JsonNode child = steps.get(id);
                    if (child == null || !Set.of("agent", "command").contains(child.path("type").asText()) || !children.add(id))
                        throw new IllegalArgumentException("Invalid or shared parallel branch: " + id);
                    if (child.hasNonNull("next") || !child.path("outcomes").isMissingNode())
                        throw new IllegalArgumentException("Parallel branches cannot route independently: " + id);
                }
            }
        }
        if (children.contains(start)) throw new IllegalArgumentException("Pipeline cannot start inside a parallel step");
        for (JsonNode step : steps.values()) {
            if (children.contains(step.path("next").asText())) throw new IllegalArgumentException("Cannot route into a parallel branch");
            step.path("outcomes").properties().forEach(entry -> {
                if (children.contains(entry.getValue().asText())) throw new IllegalArgumentException("Cannot route into a parallel branch");
            });
            if (step.path("type").asText().equals("approval")) {
                String changes = step.path("outcomes").path("changes").asText();
                if (!reachable(changes, step.path("id").asText(), new HashSet<>()))
                    throw new IllegalArgumentException("Approval changes path must return to the same approval: " + step.path("id").asText());
                if (!step.path("outcomes").path("stop").isNull())
                    throw new IllegalArgumentException("Approval stop outcome must end the job");
            }
        }
    }

    private boolean reachable(String id, String target, Set<String> visited) {
        if (id.equals(target)) return true;
        JsonNode node = steps.get(id);
        if (node == null || !visited.add(id)) return false;
        if (reachable(node.path("next").asText(""), target, visited)) return true;
        for (var entry : node.path("outcomes").properties())
            if (reachable(entry.getValue().asText(""), target, visited)) return true;
        return false;
    }

    private void validateTarget(JsonNode target) {
        if (target.isMissingNode() || target.isNull()) return;
        if (!target.isTextual() || !steps.containsKey(target.asText()))
            throw new IllegalArgumentException("Unknown step target: " + target.asText());
    }

    public ObjectNode initialState() {
        ObjectNode state = JsonNodeFactory.instance.objectNode();
        state.put("status", "ready");
        state.put("cursor", start);
        state.set("attempts", JsonNodeFactory.instance.objectNode());
        return state;
    }

    /** Claims all currently ready work; approval gates set status to waiting instead. */
    public List<Work> claim(ObjectNode state) {
        List<Work> work = new ArrayList<>();
        if (!state.path("status").asText().equals("ready") && !state.path("status").asText().equals("running")) return work;
        String id = state.path("cursor").asText();
        JsonNode step = step(id);
        String type = step.path("type").asText();
        if (type.equals("parallel")) {
            ObjectNode branches = (ObjectNode) state.get("branches");
            if (branches == null) {
                if (!begin(state, step)) return work;
                branches = state.putObject("branches");
                for (JsonNode child : step.path("branches")) branches.put(child.asText(), "pending");
            }
            for (JsonNode child : step.path("branches")) {
                String childId = child.asText();
                if (branches.path(childId).asText().equals("pending")) {
                    branches.put(childId, "running");
                    work.add(new Work(childId, step(childId).deepCopy(), id));
                }
            }
            state.put("status", "running");
            return work;
        }
        if (!state.path("status").asText().equals("ready") || !begin(state, step)) return work;
        if (type.equals("approval")) {
            pause(state, "approval", id);
            return work;
        }
        state.put("status", "running");
        work.add(new Work(id, step.deepCopy(), null));
        return work;
    }

    /** Records a successful command or agent outcome and advances when its group is done. */
    public void complete(ObjectNode state, String id, String outcome) {
        ObjectNode branches = (ObjectNode) state.get("branches");
        if (branches != null && branches.has(id)) {
            requireBranchRunning(branches, id);
            branches.put(id, "completed");
            finishBranches(state, branches);
            return;
        }
        requireCurrent(state, id, "running");
        route(state, step(id), outcome);
    }

    /** A failed branch waits for its siblings; a failed standalone step pauses immediately. */
    public void fail(ObjectNode state, String id, String message) {
        ObjectNode branches = (ObjectNode) state.get("branches");
        if (branches != null && branches.has(id)) {
            requireBranchRunning(branches, id);
            branches.put(id, "failed");
            state.withObject("/errors").put(id, message);
            finishBranches(state, branches);
            return;
        }
        requireCurrent(state, id, "running");
        state.put("message", message);
        pause(state, "step_failed", id);
    }

    /** Records an approval outcome; feedback is stored for the caller to pass to the next step. */
    public void decide(ObjectNode state, String outcome, String feedback) {
        if (!state.path("status").asText().equals("waiting") || !state.path("reason").asText().equals("approval"))
            throw new IllegalStateException("No approval is waiting");
        state.put("feedback", feedback == null ? "" : feedback);
        if ("stop".equals(outcome)) {
            state.put("status", "cancelled");
            state.remove("reason");
            return;
        }
        route(state, step(state.path("cursor").asText()), outcome);
    }

    /** Retry failed work only. Successful parallel results remain recorded. */
    public void retry(ObjectNode state) {
        if (!state.path("status").asText().equals("waiting")) throw new IllegalStateException("Pipeline is not waiting");
        String reason = state.path("reason").asText();
        if (reason.equals("parallel_failed")) {
            ObjectNode branches = (ObjectNode) state.path("branches");
            branches.properties().forEach(entry -> { if (entry.getValue().asText().equals("failed")) branches.put(entry.getKey(), "pending"); });
        } else if (reason.equals("step_failed") || reason.equals("attempt_limit") || reason.equals("invalid_outcome") || reason.equals("interrupted")) {
            ((ObjectNode) state.path("attempts")).put(state.path("cursor").asText(), 0);
        } else throw new IllegalStateException("Cannot retry: " + reason);
        state.remove(List.of("reason", "message"));
        state.put("status", "ready");
    }

    /** A process interrupted by a restart must be explicitly retried. */
    public void interrupt(ObjectNode state) {
        if (!state.path("status").asText().equals("running")) return;
        ObjectNode branches = (ObjectNode) state.get("branches");
        if (branches != null) {
            branches.properties().forEach(entry -> {
                if (entry.getValue().asText().equals("running")) branches.put(entry.getKey(), "failed");
            });
            pause(state, "parallel_failed", state.path("cursor").asText());
        } else pause(state, "interrupted", state.path("cursor").asText());
    }

    private boolean begin(ObjectNode state, JsonNode step) {
        String id = step.path("id").asText();
        ObjectNode attempts = (ObjectNode) state.path("attempts");
        int count = attempts.path(id).asInt();
        int max = step.path("maxAttempts").asInt(3);
        if (count >= max) {
            String explanation = state.path("lastOutput").asText("").trim();
            state.put("message", "Reached " + max + " attempts" + (explanation.isEmpty() ? "" : ":\n" + explanation));
            pause(state, "attempt_limit", id);
            return false;
        }
        attempts.put(id, count + 1);
        return true;
    }

    private void route(ObjectNode state, JsonNode step, String outcome) {
        JsonNode outcomes = step.path("outcomes");
        JsonNode target = outcomes.isObject() && !outcomes.isEmpty() ? outcomes.path(outcome == null ? "" : outcome) : step.path("next");
        if (outcomes.isObject() && !outcomes.isEmpty() && target.isMissingNode()) {
            state.put("message", "Invalid outcome: " + outcome);
            int count = state.path("attempts").path(step.path("id").asText()).asInt();
            if (!step.path("type").asText().equals("agent") || count >= step.path("maxAttempts").asInt(3)) pause(state, "invalid_outcome", step.path("id").asText());
            else state.put("status", "ready");
            return;
        }
        state.remove(List.of("reason", "message"));
        if (target.isMissingNode() || target.isNull()) {
            state.put("status", "completed");
            state.remove("cursor");
        } else {
            state.put("cursor", target.asText());
            state.put("status", "ready");
        }
    }

    private void finishBranches(ObjectNode state, ObjectNode branches) {
        boolean pending = false, failed = false;
        for (JsonNode value : branches) {
            pending |= value.asText().equals("pending") || value.asText().equals("running");
            failed |= value.asText().equals("failed");
        }
        if (pending) return;
        if (failed) { pause(state, "parallel_failed", state.path("cursor").asText()); return; }
        state.remove("branches");
        route(state, step(state.path("cursor").asText()), null);
    }

    private JsonNode step(String id) {
        JsonNode result = steps.get(id);
        if (result == null) throw new IllegalStateException("Unknown step: " + id);
        return result;
    }

    private static void pause(ObjectNode state, String reason, String id) {
        state.put("status", "waiting");
        state.put("reason", reason);
        state.put("cursor", id);
    }

    private static void requireCurrent(ObjectNode state, String id, String status) {
        if (!state.path("status").asText().equals(status) || !state.path("cursor").asText().equals(id))
            throw new IllegalStateException("Step is not running: " + id);
    }

    private static void requireBranchRunning(ObjectNode branches, String id) {
        if (!branches.path(id).asText().equals("running")) throw new IllegalStateException("Branch is not running: " + id);
    }
}
