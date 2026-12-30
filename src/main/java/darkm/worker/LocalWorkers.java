package darkm.worker;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

/** Executes jobs locally; the caller owns persistence and the run lifecycle. */
public final class LocalWorkers implements AutoCloseable {
    public record Step(String name, String run, String agent, long timeoutMillis, long idleTimeoutMillis, String model) {
        public Step(String name, String run, String agent, long timeoutMillis) {
            this(name, run, agent, timeoutMillis, 0, null);
        }
        public Step(String name, String run, String agent, long timeoutMillis, long idleTimeoutMillis) {
            this(name, run, agent, timeoutMillis, idleTimeoutMillis, null);
        }
    }
    public record Agent(String prompt, String model, String command) {}
    public record Run(String id, Path workspace, Path controlDirectory, List<Step> steps,
                      Map<String, Agent> agents, Map<String, String> environment, int startIndex, long timeoutMillis) {
        public Run(String id, Path workspace, Path controlDirectory, List<Step> steps,
                   Map<String, Agent> agents, Map<String, String> environment, int startIndex) {
            this(id, workspace, controlDirectory, steps, agents, environment, startIndex, 0);
        }
    }

    public interface Listener {
        void stepStarted(String id, int index, String name);
        void output(String id, String line);
        void finished(String id, String status, String message);
    }

    private static final class ActiveRun {
        volatile boolean cancelled;
        volatile Process process;
    }
    private record CommandResult(int exitCode, boolean timedOut) {}

    private final ExecutorService pool;
    private final Listener listener;
    private final Semaphore permits;
    private final Map<String, ActiveRun> active = new ConcurrentHashMap<>();

    public LocalWorkers(int count, Listener listener) {
        this(count, listener, new Semaphore(count));
    }

    public LocalWorkers(int count, Listener listener, Semaphore permits) {
        if (count < 1) throw new IllegalArgumentException("worker count must be at least one");
        this.pool = Executors.newFixedThreadPool(count);
        this.listener = listener;
        this.permits = permits;
    }

    public void submit(Run run) {
        ActiveRun current = new ActiveRun();
        if (active.putIfAbsent(run.id(), current) != null) {
            throw new IllegalStateException("run already submitted: " + run.id());
        }
        pool.submit(() -> {
            try {
                permits.acquire();
                try { execute(run, current); }
                finally { permits.release(); }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                active.remove(run.id(), current);
                listener.finished(run.id(), "cancelled", "Worker interrupted");
            }
        });
    }

    public boolean cancel(String id) {
        ActiveRun current = active.get(id);
        if (current == null) return false;
        current.cancelled = true;
        Process process = current.process;
        if (process != null) stop(process);
        return true;
    }

    private void execute(Run run, ActiveRun current) {
        String status = "completed";
        String message = "";
        long startTime = System.nanoTime();
        try {
            Files.createDirectories(run.workspace());
            Files.createDirectories(run.controlDirectory());
            prepareAgentCommands(run);
            for (int i = run.startIndex(); i < run.steps().size(); i++) {
                if (current.cancelled) { status = "cancelled"; break; }
                long remaining = run.timeoutMillis() > 0 ? run.timeoutMillis() - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startTime) : Long.MAX_VALUE;
                if (remaining <= 0) { status = "timed_out"; message = "Run timed out"; break; }
                Step step = run.steps().get(i);
                listener.stepStarted(run.id(), i, step.name());
                String command = step.agent() != null && !step.agent().isBlank()
                        ? "darkm agent " + shellQuote(step.agent()) : step.run();
                if (command == null || command.isBlank()) throw new IOException("step has no command: " + step.name());
                long stepLimit = step.timeoutMillis() > 0 ? Math.min(step.timeoutMillis(), remaining) : remaining;
                CommandResult result = runCommand(run, current, command, stepLimit, step.idleTimeoutMillis(), step.agent() != null && !step.agent().isBlank(), step.model());
                if (current.cancelled) { status = "cancelled"; break; }
                if (result.timedOut()) { status = "timed_out"; message = "Step " + step.name() + " timed out"; break; }
                if (result.exitCode() != 0) {
                    status = "failed";
                    message = "Step " + step.name() + " failed with exit code " + result.exitCode();
                    break;
                }
            }
        } catch (Exception e) {
            status = current.cancelled ? "cancelled" : "failed";
            message = e.getMessage() == null ? e.toString() : e.getMessage();
        } finally {
            active.remove(run.id(), current);
            listener.finished(run.id(), status, message);
        }
    }

    private CommandResult runCommand(Run run, ActiveRun current, String command, long timeoutMillis, long idleTimeoutMillis, boolean codex, String model) throws Exception {
        ProcessBuilder builder = new ProcessBuilder("/bin/sh", "-c", command);
        builder.directory(run.workspace().toFile()).redirectErrorStream(true);
        Map<String, String> env = builder.environment();
        env.clear();
        env.putAll(run.environment());
        String ceiling = run.workspace().toAbsolutePath().normalize().getParent().toString();
        String configuredCeilings = env.get("GIT_CEILING_DIRECTORIES");
        env.put("GIT_CEILING_DIRECTORIES", ceiling + (configuredCeilings == null || configuredCeilings.isBlank() ? "" : File.pathSeparator + configuredCeilings));
        String path = env.getOrDefault("PATH", System.getenv().getOrDefault("PATH", "/usr/bin:/bin"));
        env.put("PATH", run.controlDirectory().resolve("scripts") + ":" + run.controlDirectory().resolve("bin") + ":" + path);
        env.put("DARKM_DIR", run.controlDirectory().toAbsolutePath().toString());
        env.put("DARKM_WORKSPACE", run.workspace().toAbsolutePath().normalize().toString());
        if (model != null && !model.isBlank()) env.put("DARKM_STEP_MODEL", model);
        Process process = builder.start();
        current.process = process;
        if (current.cancelled) stop(process);
        AtomicLong lastOutput = new AtomicLong(System.nanoTime());
        Thread reader = new Thread(() -> {
            try (InputStreamReader input = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)) {
                char[] buffer = new char[4096];
                StringBuilder line = new StringBuilder();
                int count;
                while ((count = input.read(buffer)) != -1) {
                    lastOutput.set(System.nanoTime());
                    for (int i = 0; i < count; i++) {
                        if (buffer[i] == '\n') {
                            writeOutput(run.id(), line.toString(), codex);
                            line.setLength(0);
                        } else if (buffer[i] != '\r') line.append(buffer[i]);
                    }
                }
                if (!line.isEmpty()) writeOutput(run.id(), line.toString(), codex);
            } catch (IOException e) {
                if (!current.cancelled) listener.output(run.id(), "Could not read step output: " + e.getMessage());
            }
        });
        reader.start();
        long started = System.nanoTime();
        long idleLimit = idleTimeoutMillis > 0 ? idleTimeoutMillis : TimeUnit.MINUTES.toMillis(15);
        boolean ended = false;
        while (!(ended = process.waitFor(100, TimeUnit.MILLISECONDS))) {
            long now = System.nanoTime();
            if (TimeUnit.NANOSECONDS.toMillis(now - started) >= timeoutMillis) break;
            if (TimeUnit.NANOSECONDS.toMillis(now - lastOutput.get()) >= idleLimit) {
                listener.output(run.id(), "Step stopped after printing nothing for " + idleLimit + "ms");
                break;
            }
        }
        if (!ended) {
            stop(process);
            process.waitFor();
            listener.output(run.id(), "Step timed out");
        }
        reader.join();
        current.process = null;
        return new CommandResult(ended ? process.exitValue() : 124, !ended);
    }

    private void writeOutput(String id, String line, boolean codex) {
        String output = codex ? CodexOutput.readable(line) : line;
        if (!output.isEmpty()) listener.output(id, output);
    }

    private static void stop(Process process) {
        List<ProcessHandle> children = process.descendants().toList();
        for (ProcessHandle child : children) child.destroyForcibly();
        process.destroyForcibly();
    }

    private static void prepareAgentCommands(Run run) throws IOException {
        Path agents = run.controlDirectory().resolve("darkm-agents");
        Path bin = run.controlDirectory().resolve("bin");
        Files.createDirectories(agents);
        Files.createDirectories(bin);
        for (var entry : run.agents().entrySet()) {
            String name = entry.getKey();
            if (!name.matches("[a-zA-Z0-9_-]+")) throw new IOException("invalid agent name: " + name);
            Agent agent = entry.getValue();
            Path prompt = agents.resolve(name + ".prompt");
            Files.writeString(prompt, agent.prompt() == null ? "" : agent.prompt());
            String executable = agent.command() == null || agent.command().isBlank() ? "codex" : agent.command();
            List<String> args = new ArrayList<>(List.of(shellQuote(executable), "exec", "--json", "--skip-git-repo-check", "--dangerously-bypass-approvals-and-sandbox"));
            args.add("\"$@\"");
            args.add("-");
                String script = "#!/bin/sh\nset -e\n"
                    + "if [ -n \"${DARKM_JOB_ID:-}\" ]; then\n"
                    + "  root=$(git rev-parse --show-toplevel) || { echo 'Job workspace is not a Git checkout' >&2; exit 1; }\n"
                    + "  [ \"$(cd \"$root\" && pwd -P)\" = \"$(cd \"$DARKM_WORKSPACE\" && pwd -P)\" ] || { echo 'Git checkout is not the job workspace' >&2; exit 1; }\n"
                    + "  branch=$(git symbolic-ref --quiet --short HEAD) || { echo 'Job workspace has no branch' >&2; exit 1; }\n"
                    + "  [ \"$branch\" = \"${DARKM_WORKSPACE_BRANCH:-$DARKM_BRANCH}\" ] || { echo 'Job workspace is on the wrong branch' >&2; exit 1; }\n"
                    + "  origin=$(git remote get-url origin)\n"
                    + "  case \"${DARKM_PROVIDER:-github}:$origin\" in\n"
                    + "    github:https://github.com/\"$DARKM_REPO\"|github:https://github.com/\"$DARKM_REPO\".git|github:git@github.com:\"$DARKM_REPO\"|github:git@github.com:\"$DARKM_REPO\".git|github:ssh://git@github.com/\"$DARKM_REPO\"|github:ssh://git@github.com/\"$DARKM_REPO\".git|azure_devops:\"${DARKM_REPO_URL:-}\") ;;\n"
                    + "    *) echo 'Job workspace origin does not match the selected repository' >&2; exit 1 ;;\n"
                    + "  esac\nfi\n"
                    + "export DARKM_AGENT_STATUS_FILE=\"$DARKM_DIR/agent-status\"\nrm -f \"$DARKM_AGENT_STATUS_FILE\"\nmodel=${DARKM_STEP_MODEL:-}\nif [ -z \"$model\" ]; then model=" + shellQuote(agent.model() == null ? "" : agent.model()) + "; fi\nset -- -c \"model_reasoning_effort=\\\"${DARKM_REASONING_EFFORT:-xhigh}\\\"\"\nif [ -n \"$model\" ]; then set -- --model \"$model\" \"$@\"; fi\n{ printf 'You are working in a clone of %s on branch %s.\\nThe control directory is %s. Files named below without a path are there.\\n\\n' \"$DARKM_REPO\" \"$DARKM_BRANCH\" \"$DARKM_DIR\"; "
                    + "if [ -f \"$DARKM_DIR/prompts/rules.md\" ]; then cat \"$DARKM_DIR/prompts/rules.md\"; printf '\\n\\n'; fi; cat " + shellQuote(prompt.toAbsolutePath().toString())
                    + "; "
                    + "printf '\\n\\nWhen your assigned step is complete, write completed to $DARKM_AGENT_STATUS_FILE. If you cannot complete it, write blocked instead. Do not write completed when work is blocked or unfinished.\\n'; "
                    + "printf '\\n\\n# The task\\n\\n%s' \"${DARKM_PROMPT:-}\"; } | " + String.join(" ", args) + "\n"
                    + "status=$(cat \"$DARKM_AGENT_STATUS_FILE\" 2>/dev/null || true)\n"
                    + "case \"$status\" in completed) ;; blocked) echo 'Agent reported that work is blocked' >&2; exit 1 ;; *) echo 'Agent did not report completed or blocked' >&2; exit 1 ;; esac\n";
            writeExecutable(agents.resolve(name), script);
        }
        String javaExec = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = java.util.Arrays.stream(System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(File.pathSeparator)))
                .map(p -> Path.of(p).toAbsolutePath().normalize().toString()).collect(java.util.stream.Collectors.joining(File.pathSeparator));
        String shipCommand = "exec " + shellQuote(javaExec) + " -cp " + shellQuote(classpath) + " darkm.worker.ShipCommand \"$@\"";
        writeExecutable(bin.resolve("darkm"), """
                #!/bin/sh
                set -e
                case "$1" in
                  agent) shift; name="$1"; case "$name" in ''|*[!a-zA-Z0-9_-]*) echo 'Invalid agent name' >&2; exit 1;; esac; exec "$DARKM_DIR/darkm-agents/$name" ;;
                  push) if [ "$DARKM_PROVIDER" = "azure_devops" ]; then exec azure-git push -u origin HEAD; else exec git push -u origin HEAD; fi ;;
                  merge|gate|verdict|pr) %s ;;
                  *) echo "darkm $1 is not yet supported by the Java worker" >&2; exit 1 ;;
                esac
                """.formatted(shipCommand));
        writeExecutable(bin.resolve("azure-git"), """
                #!/bin/sh
                set -e
                token=$(az account get-access-token --resource 499b84ac-1321-427f-aa17-267ca6975798 --query accessToken --output tsv 2>/dev/null) || {
                  echo 'Azure CLI sign-in unavailable; run az login as the DarkM user.' >&2
                  exit 1
                }
                [ -n "$token" ] || { echo 'Azure CLI returned no access token.' >&2; exit 1; }
                export GIT_CONFIG_COUNT=1
                export GIT_CONFIG_KEY_0=http.extraheader
                export GIT_CONFIG_VALUE_0="AUTHORIZATION: bearer $token"
                exec git "$@"
                """);
    }

    private static void writeExecutable(Path path, String content) throws IOException {
        Files.writeString(path, content);
        Files.setPosixFilePermissions(path, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    @Override public void close() {
        for (String id : active.keySet()) cancel(id);
        pool.shutdown();
        try {
            if (!pool.awaitTermination(10, TimeUnit.SECONDS)) pool.shutdownNow();
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
