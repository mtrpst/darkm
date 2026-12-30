package darkm.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/** Executes graph steps with LocalWorkers and reports durable graph state to its caller. */
public final class GraphWorkers implements AutoCloseable {
    public record Run(String id, Path workspace, Path controlDirectory, JsonNode graph, ObjectNode state,
                      Map<String, LocalWorkers.Agent> agents, Map<String, String> environment, long timeoutMillis) {}
    public interface Listener {
        void stateChanged(String id, ObjectNode state);
        void output(String id, String line);
        void finished(String id, String status, String message);
    }
    private static final class Job {
        final Run run;
        final PipelineGraph graph;
        final ObjectNode state;
        final Map<String, Path> workspaces = new HashMap<>();
        volatile boolean cancelled;
        boolean initialCheckout;
        final long startedNanos = System.nanoTime();
        final long budget;
        final boolean hasTimeout;
        Job(Run run) {
            this.run = run; graph = new PipelineGraph(run.graph()); state = run.state().deepCopy();
            hasTimeout = state.has("remainingTimeoutMillis") || run.timeoutMillis() > 0;
            budget = state.has("remainingTimeoutMillis") ? state.path("remainingTimeoutMillis").asLong() : run.timeoutMillis();
            state.path("workspaces").properties().forEach(entry -> workspaces.put(entry.getKey(), Path.of(entry.getValue().asText())));
        }
    }
    private record Active(Job job, PipelineGraph.Work work, Path control, Path workspace, String before, StringBuilder output) {}
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final Map<String, Active> active = new ConcurrentHashMap<>();
    private final LocalWorkers workers;
    private final Listener listener;

    public GraphWorkers(int count, Listener listener) {
        this(count, listener, new Semaphore(count));
    }

    public GraphWorkers(int count, Listener listener, Semaphore permits) {
        this.listener = listener;
        workers = new LocalWorkers(count, new LocalWorkers.Listener() {
            public void stepStarted(String id, int index, String name) {}
            public void output(String id, String line) {
                Active item = active.get(id);
                if (item != null) {
                    synchronized (item.output) {
                        item.output.append(line).append('\n');
                        if (item.output.length() > 4000) item.output.delete(0, item.output.length() - 4000);
                    }
                    listener.output(item.job.run.id(), line);
                }
            }
            public void waiting(String id, int index, String message, String details) { finish(id, "failed", "Unexpected approval in command worker"); }
            public void finished(String id, String status, String message) { finish(id, status, message); }
        }, permits);
    }

    public void submit(Run run) {
        Job job = new Job(run);
        if (jobs.putIfAbsent(run.id(), job) != null) throw new IllegalStateException("Run already submitted: " + run.id());
        synchronized (job) {
            job.graph.interrupt(job.state);
            try {
                if (!run.environment().containsKey("DARKM_JOB_ID")) drive(job);
                else if (Files.exists(run.workspace().resolve(".git"))) {
                    verifyWorkspace(run);
                    drive(job);
                } else if (!job.state.path("stepProgress").isEmpty()) {
                    done(job, "failed", "The job checkout is missing; the existing workspace cannot be resumed safely");
                } else if (startsWithCheckout(run)) {
                    job.initialCheckout = true;
                    drive(job);
                } else {
                    String checkoutId = run.id() + ":checkout";
                    active.put(checkoutId, new Active(job, null, run.controlDirectory(), run.workspace(), "", new StringBuilder()));
                    try {
                        workers.submit(new LocalWorkers.Run(checkoutId, run.workspace(), run.controlDirectory(),
                                List.of(new LocalWorkers.Step("checkout", "\"$DARKM_DIR/scripts/checkout.sh\"", null, null, null, 0)),
                                run.agents(), run.environment(), 0, run.timeoutMillis()));
                    } catch (RuntimeException e) {
                        active.remove(checkoutId);
                        throw e;
                    }
                }
            } catch (Exception e) { done(job, "failed", e.getMessage()); }
        }
    }

    public boolean cancel(String id) {
        Job job = jobs.get(id);
        if (job == null) return false;
        job.cancelled = true;
        for (var entry : active.entrySet()) if (entry.getValue().job == job) workers.cancel(entry.getKey());
        if (active.values().stream().noneMatch(item -> item.job == job)) done(job, "cancelled", "");
        return true;
    }

    private void drive(Job job) {
        if (job.cancelled) { done(job, "cancelled", ""); return; }
        long remaining = remaining(job);
        if (job.hasTimeout) {
            job.state.put("remainingTimeoutMillis", remaining);
            if (remaining <= 0) { job.state.put("status", "timed_out"); listener.stateChanged(job.run.id(), job.state.deepCopy()); done(job, "timed_out", "Run timed out"); return; }
        }
        List<PipelineGraph.Work> ready = job.graph.claim(job.state);
        for (PipelineGraph.Work work : ready) job.state.withObject("/stepProgress").put(work.id(), "running");
        listener.stateChanged(job.run.id(), job.state.deepCopy());
        if (job.cancelled) { done(job, "cancelled", ""); return; }
        String status = job.state.path("status").asText();
        if (status.equals("completed")) { done(job, "completed", ""); return; }
        if (status.equals("cancelled")) { done(job, "cancelled", "Stopped at approval"); return; }
        if (status.equals("waiting")) { jobs.remove(job.run.id(), job); return; }
        for (PipelineGraph.Work work : ready) {
            try { start(job, work); }
            catch (Exception e) {
                job.graph.fail(job.state, work.id(), e.getMessage());
                job.state.withObject("/stepProgress").put(work.id(), "failed");
                listener.stateChanged(job.run.id(), job.state.deepCopy());
            }
        }
        if (!ready.isEmpty() && active.values().stream().noneMatch(item -> item.job == job)) drive(job);
    }

    private void start(Job job, PipelineGraph.Work work) throws Exception {
        if (job.cancelled) throw new IOException("Run cancelled");
        if (job.run.environment().containsKey("DARKM_JOB_ID") && !job.initialCheckout) verifyWorkspace(job.run);
        Path workspace = job.run.workspace();
        Path control = job.run.controlDirectory();
        String parallelBranch = "";
        if (work.parallelId() != null) {
            int attempt = job.state.path("attempts").path(work.parallelId()).asInt();
            workspace = job.run.workspace().getParent().resolve("parallel").resolve(work.parallelId()).resolve(Integer.toString(attempt)).resolve(work.id());
            parallelBranch = "dev/mart/parallel-" + java.util.UUID.nameUUIDFromBytes(workspace.toAbsolutePath().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (!Files.exists(workspace)) {
                if (!gitOutput(job.run.workspace(), "status", "--porcelain").isBlank())
                    throw new IOException("Commit or resolve changes in the main workspace before starting parallel steps");
                Files.createDirectories(workspace.getParent());
                git(job.run.workspace(), "worktree", "add", "-b", parallelBranch, workspace.toAbsolutePath().toString(), "HEAD");
            }
            job.workspaces.put(work.id(), workspace);
            job.state.withObject("/workspaces").put(work.id(), workspace.toAbsolutePath().toString());
            listener.stateChanged(job.run.id(), job.state.deepCopy());
            control = job.run.controlDirectory().resolve("parallel").resolve(work.parallelId()).resolve(work.id());
            copyControl(job.run.controlDirectory(), control);
        }
        Files.createDirectories(control);
        Path outcome = control.resolve("outcome.txt");
        Files.deleteIfExists(outcome);
        JsonNode definition = work.step();
        String before = definition.path("expectChanges").asBoolean(false) && !job.state.path("message").asText().startsWith("Invalid outcome:")
                ? gitOutput(workspace, "rev-parse", "HEAD").trim() : "";
        String name = definition.path("name").asText(work.id());
        String agent = definition.path("type").asText().equals("agent") ? definition.path("agent").asText("") : "";
        String command = definition.path("type").asText().equals("command") ? definition.path("run").asText("") : "";
        Map<String, LocalWorkers.Agent> agents = new HashMap<>(job.run.agents());
        if (!agent.isBlank()) {
            LocalWorkers.Agent original = agents.get(agent);
            if (original == null) throw new IOException("Unknown agent: " + agent);
            String prompt = original.prompt() == null ? "" : original.prompt();
            boolean correctingOutcome = job.state.path("message").asText().startsWith("Invalid outcome:");
            if (correctingOutcome) prompt = "The previous agent already performed the task. Do not repeat work, change project files, run tests, or perform any action except writing the outcome file. Based on its previous output below, report one allowed outcome. If the correct outcome cannot be determined, do not guess.\n\nPrevious output:\n" + job.state.path("lastOutput").asText();
            else if (!definition.path("instructions").asText().isBlank()) prompt += "\n\n# Step instructions\n\n" + definition.path("instructions").asText();
            if (definition.path("outcomes").isObject() && !definition.path("outcomes").isEmpty())
                prompt += "\n\nReport exactly one outcome by writing its label to the file at $DARKM_OUTCOME_FILE. Allowed outcomes: " + definition.path("outcomes").properties().stream().map(Map.Entry::getKey).toList();
            if (!job.state.path("feedback").asText().isBlank()) prompt += "\n\nFeedback: " + job.state.path("feedback").asText();
            if (job.state.path("message").asText().startsWith("Invalid outcome:")) prompt += "\n\nYour previous response did not contain a valid outcome. " + job.state.path("message").asText() + ". Write one of the allowed labels to $DARKM_OUTCOME_FILE.";
            if (work.parallelId() != null) prompt += "\n\nThis workspace is isolated from other parallel steps. Preserve your changes here for integration; do not modify another step's workspace.";
            else if (definition.path("integrate").asBoolean(false) && !job.workspaces.isEmpty()) prompt += "\n\nParallel step workspaces are available in DARKM_PARALLEL_<STEP_ID> environment variables. They may contain both committed and uncommitted changes. Inspect each workspace and incorporate all intended changes into this workspace, resolving conflicts before reporting success.";
            agents.put(agent, new LocalWorkers.Agent(prompt, original.model(), original.command()));
        }
        Map<String, String> env = new HashMap<>(job.run.environment());
        if (!parallelBranch.isBlank()) env.put("DARKM_WORKSPACE_BRANCH", parallelBranch);
        env.put("DARKM_OUTCOME_FILE", outcome.toAbsolutePath().toString());
        if (job.state.path("message").asText().startsWith("Invalid outcome:")) env.put("DARKM_PROMPT", "Provide only the outcome of the work already performed.");
        job.workspaces.forEach((id, path) -> env.put("DARKM_PARALLEL_" + id.toUpperCase().replace('-', '_'), path.toAbsolutePath().toString()));
        LocalWorkers.Step step = new LocalWorkers.Step(name, command.isBlank() ? null : command, agent.isBlank() ? null : agent, null, null, 0);
        String workId = job.run.id() + ":" + work.id();
        active.put(workId, new Active(job, work, control, workspace, before, new StringBuilder()));
        try {
            long timeout = job.hasTimeout ? Math.max(1, remaining(job)) : 0;
            workers.submit(new LocalWorkers.Run(workId, workspace, control, List.of(step), agents, env, 0, timeout));
            if (job.cancelled) workers.cancel(workId);
        }
        catch (RuntimeException e) { active.remove(workId); throw e; }
    }

    private void finish(String id, String status, String message) {
        Active item = active.remove(id);
        if (item == null) return;
        Job job = item.job;
        synchronized (job) {
            if (job.cancelled) {
                if (active.values().stream().noneMatch(value -> value.job == job)) done(job, "cancelled", "");
                return;
            }
            try {
                if (item.work == null) {
                    if (!status.equals("completed")) { done(job, status, message.isBlank() ? "Checkout failed" : message); return; }
                    verifyWorkspace(job.run);
                    drive(job);
                    return;
                }
                if (job.initialCheckout && status.equals("completed")) {
                    verifyWorkspace(job.run);
                    job.initialCheckout = false;
                }
                if (status.equals("completed")) {
                    if (!item.before.isBlank() && item.before.equals(gitOutput(item.workspace, "rev-parse", "HEAD").trim())) {
                        String explanation;
                        synchronized (item.output) { explanation = item.output.toString().trim(); }
                        job.graph.fail(job.state, item.work.id(), "No new committed changes to review. Check for uncommitted changes.\n" + explanation);
                        job.state.withObject("/stepProgress").put(item.work.id(), "failed");
                        drive(job);
                        return;
                    }
                    Path outcome = item.control.resolve("outcome.txt");
                    String label = Files.exists(outcome) ? Files.readString(outcome).trim() : null;
                    job.graph.complete(job.state, item.work.id(), label);
                    synchronized (item.output) {
                        if (!item.output.isEmpty()) job.state.put("lastOutput", item.output.toString());
                    }
                    job.state.withObject("/stepProgress").put(item.work.id(), "completed");
                    if (item.work.parallelId() == null && item.work.step().path("type").asText().equals("agent")
                            && !job.state.path("cursor").asText().equals(item.work.id())) job.state.remove("feedback");
                } else {
                    job.graph.fail(job.state, item.work.id(), message.isBlank() ? status : message);
                    job.state.withObject("/stepProgress").put(item.work.id(), "failed");
                }
                drive(job);
            } catch (Exception e) { done(job, "failed", e.getMessage()); }
        }
    }

    private void done(Job job, String status, String message) {
        if (jobs.remove(job.run.id(), job)) listener.finished(job.run.id(), status, message == null ? "" : message);
    }

    private static long remaining(Job job) {
        if (job.budget <= 0) return 0;
        return Math.max(0, job.budget - java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - job.startedNanos));
    }

    private static void git(Path dir, String... args) throws Exception {
        gitOutput(dir, args);
    }

    private static boolean startsWithCheckout(Run run) {
        String cursor = run.state().path("cursor").asText();
        for (JsonNode step : run.graph().path("steps")) {
            if (cursor.equals(step.path("id").asText()))
                return step.path("type").asText().equals("command") && step.path("run").asText().trim().equals("checkout.sh");
        }
        return false;
    }

    private static void verifyWorkspace(Run run) throws Exception {
        Path workspace = run.workspace();
        String branch = run.environment().getOrDefault("DARKM_BRANCH", "");
        String repo = run.environment().getOrDefault("DARKM_REPO", "");
        if (branch.isBlank() || repo.isBlank() || !Files.exists(workspace.resolve(".git")))
            throw new IOException("The job workspace is not a verified checkout");
        if (!Path.of(gitOutput(workspace, "rev-parse", "--show-toplevel").trim()).toRealPath().equals(workspace.toRealPath()))
            throw new IOException("The job workspace is not the repository root");
        if (!branch.equals(gitOutput(workspace, "branch", "--show-current").trim()))
            throw new IOException("The job checkout is on the wrong branch");
        String origin = gitOutput(workspace, "remote", "get-url", "origin").trim();
        String expected = run.environment().getOrDefault("DARKM_REPO_URL", "https://github.com/" + repo);
        if (origin.startsWith("git@github.com:")) origin = "https://github.com/" + origin.substring("git@github.com:".length());
        if (origin.endsWith(".git")) origin = origin.substring(0, origin.length() - 4);
        if (expected.endsWith(".git")) expected = expected.substring(0, expected.length() - 4);
        if (!origin.equals(expected)) throw new IOException("The job checkout points to the wrong repository");
    }

    private static String gitOutput(Path dir, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        if (process.waitFor() != 0) throw new IOException("git " + args[0] + " failed: " + output.trim());
        return output;
    }

    private static void copyControl(Path source, Path target) throws IOException {
        Files.createDirectories(target);
        try (var files = Files.list(source)) {
            for (Path file : files.filter(Files::isRegularFile).toList())
                Files.copy(file, target.resolve(file.getFileName()), StandardCopyOption.REPLACE_EXISTING);
        }
        for (String name : List.of("scripts", "prompts")) {
            Path root = source.resolve(name);
            if (!Files.isDirectory(root)) continue;
            try (var paths = Files.walk(root)) {
                for (Path path : paths.toList()) {
                    Path destination = target.resolve(name).resolve(root.relativize(path));
                    if (Files.isDirectory(path)) Files.createDirectories(destination);
                    else Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
    }

    @Override public void close() { workers.close(); }
}
