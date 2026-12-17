package darkm.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Checks a job's pull request once, without waiting for CI. */
public final class PullRequests {
    public record Result(String state, String message, String url, String reason) {
        public Result(String state, String message, String url) { this(state, message, url, ""); }
    }
    private record CommandResult(int exitCode, String output) {}
    private static final ObjectMapper JSON = new ObjectMapper();

    private PullRequests() {}

    public static Result check(Path workspace, Path controlDirectory, String branch, boolean autoMerge) {
        String url = "";
        try {
            if (branch == null || branch.isBlank()) return new Result("held", "Missing job branch", url);
            CommandResult response = command(workspace, "gh", "pr", "view", branch, "--json", "number,url,state,headRefOid,mergeStateStatus");
            if (response.exitCode() != 0) return new Result("waiting", "Could not read the pull request: " + response.output().strip(), url);
            JsonNode pullRequest = JSON.readTree(response.output());
            if (pullRequest == null || !pullRequest.isObject()) return new Result("held", "Invalid pull request response", url);
            url = pullRequest.path("url").asText();
            String state = pullRequest.path("state").asText();
            if (state.equals("MERGED")) return new Result("merged", "Pull request was merged", url);
            if (state.equals("CLOSED")) return new Result("closed", "Pull request was closed", url);
            if (!state.equals("OPEN")) return new Result("waiting", "Pull request state is unknown", url);
            JsonNode handoff = readFile(controlDirectory.resolve("ship.json"));
            if (handoff == null) return new Result("held", "Missing or invalid merge handoff", url);
            if (!handoff.path("merge_gate_decision").asText().equals("approve")
                    || !handoff.path("merge_gate_risk").asText().equals("low")
                    || handoff.path("merge_gate_reason").asText().isBlank()) {
                return new Result("held", "Merge gate did not approve low risk", url);
            }
            if (!handoff.path("without_review").asBoolean(false) && !handoff.path("verdict").asText().equals("accepted")) {
                return new Result("held", "The review is not accepted", url);
            }
            if (!handoff.path("verdict").asText().isBlank() && !handoff.path("verdict").asText().equals("accepted")) {
                return new Result("held", "The review is not accepted", url);
            }
            String head = handoff.path("head").asText();
            ObjectNode watch = readFile(controlDirectory.resolve("watch.json")) instanceof ObjectNode saved ? saved : JSON.createObjectNode();
            if (watch.hasNonNull("head")) head = watch.path("head").asText();
            String oldHead = watch.path("old_head").asText();
            String currentHead = pullRequest.path("headRefOid").asText();
            if (!oldHead.isBlank()) {
                if (currentHead.isBlank() || currentHead.equals(oldHead)) return new Result("waiting", "Waiting for the branch update", url);
                String repo = repository(workspace);
                if (repo.isBlank() || !isGitHubUpdate(workspace, repo, currentHead, oldHead))
                    return new Result("held", "The branch changed after review", url);
                head = currentHead;
                watch.put("head", head).put("since", Instant.now().toString());
                watch.remove("old_head");
                JSON.writeValue(controlDirectory.resolve("watch.json").toFile(), watch);
            }
            if (head.isBlank() || !head.equals(currentHead)) {
                return new Result("held", "The pull request changed after review", url);
            }

            String mergeState = pullRequest.path("mergeStateStatus").asText();
            if (mergeState.equals("DIRTY")) return new Result("held", "The pull request has merge conflicts", url, "merge_conflict");
            if (!mergeState.equals("CLEAN") && !mergeState.equals("BEHIND")) return new Result("waiting", "GitHub reports merge state: " + mergeState, url);

            CommandResult checksResponse = command(workspace, "gh", "pr", "checks", branch, "--json", "name,bucket");
            JsonNode checks;
            try { checks = JSON.readTree(checksResponse.output()); }
            catch (IOException e) {
                if (!checksResponse.output().contains("no checks reported")) throw e;
                checks = JSON.createArrayNode();
            }
            if (checks == null || !checks.isArray()) return new Result("waiting", "Could not verify the checks", url);
            if (checks.isEmpty() && checksResponse.exitCode() != 0 && !checksResponse.output().contains("no checks reported"))
                return new Result("waiting", "Could not verify the checks", url);
            Instant since = watch.hasNonNull("since") ? Instant.parse(watch.path("since").asText()) : Files.getLastModifiedTime(controlDirectory.resolve("ship.json")).toInstant();
            if (checks.isEmpty() && Duration.between(since, Instant.now()).compareTo(Duration.ofSeconds(150)) < 0)
                return new Result("waiting", "Waiting for checks", url);
            List<String> names = new ArrayList<>();
            for (JsonNode check : checks) {
                names.add(check.path("name").asText());
                String bucket = check.path("bucket").asText();
                if (bucket.equals("fail") || bucket.equals("cancel")) return new Result("held", "A check failed: " + check.path("name").asText(), url, "check_failed");
                if (!bucket.equals("pass") && !bucket.equals("skipping")) return new Result("waiting", "Waiting for check: " + check.path("name").asText(), url);
            }
            if (checksResponse.exitCode() != 0 && !checks.isEmpty()) return new Result("waiting", "Could not verify the checks", url);
            for (JsonNode previous : watch.path("checks")) {
                if (!names.contains(previous.asText())) {
                    if (Duration.between(since, Instant.now()).compareTo(Duration.ofSeconds(150)) < 0) return new Result("waiting", "Waiting for checks to restart", url);
                    return new Result("held", "A previous check did not restart: " + previous.asText(), url);
                }
            }
            if (!autoMerge) return new Result("held", "Auto-merge is off", url);
            if (!handoff.path("hold").asText().isBlank()) return new Result("held", handoff.path("hold").asText(), url);
            String number = pullRequest.path("number").asText();
            if (number.isBlank()) return new Result("held", "Missing pull request number", url);
            if (mergeState.equals("BEHIND")) {
                int updates = watch.path("updates").asInt();
                if (updates >= 3) return new Result("held", "The branch fell behind its base three times", url);
                String repo = repository(workspace);
                if (repo.isBlank()) return new Result("waiting", "Could not determine repository", url);
                CommandResult update = command(workspace, "gh", "api", "--method", "PUT", "repos/" + repo + "/pulls/" + number + "/update-branch", "-f", "expected_head_sha=" + head);
                if (update.exitCode() != 0) return new Result("held", "Could not update the branch: " + update.output().strip(), url);
                watch.put("head", head).put("old_head", head).put("since", Instant.now().toString()).put("updates", updates + 1);
                ArrayNode savedChecks = watch.putArray("checks");
                names.forEach(savedChecks::add);
                JSON.writeValue(controlDirectory.resolve("watch.json").toFile(), watch);
                return new Result("waiting", "The branch was updated; waiting for checks", url);
            }
            CommandResult merge = command(workspace, "gh", "pr", "merge", number, "--" + mergeMethod(workspace), "--delete-branch", "--match-head-commit", head);
            if (merge.exitCode() != 0) return new Result("held", "GitHub did not merge the pull request: " + merge.output().strip(), url);
            return new Result("merged", "Pull request merged after checks passed", url);
        } catch (Exception e) {
            return new Result("waiting", "Could not check the pull request: " + e.getMessage(), url);
        }
    }

    private static JsonNode readFile(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 65536) return null;
        JsonNode node = JSON.readTree(Files.readString(file));
        return node != null && node.isObject() ? node : null;
    }

    private static String mergeMethod(Path workspace) {
        try {
            String name = repository(workspace);
            if (name.isBlank()) return "merge";
            CommandResult settings = command(workspace, "gh", "api", "--method", "GET", "repos/" + name);
            if (settings.exitCode() != 0) return "merge";
            JsonNode allowed = JSON.readTree(settings.output());
            if (allowed.path("allow_merge_commit").asBoolean()) return "merge";
            if (allowed.path("allow_squash_merge").asBoolean()) return "squash";
            if (allowed.path("allow_rebase_merge").asBoolean()) return "rebase";
        } catch (Exception ignored) { }
        return "merge";
    }

    private static String repository(Path workspace) throws IOException, InterruptedException {
        CommandResult response = command(workspace, "gh", "repo", "view", "--json", "nameWithOwner");
        if (response.exitCode() != 0) return "";
        String name = JSON.readTree(response.output()).path("nameWithOwner").asText();
        return name.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+") ? name : "";
    }

    private static boolean isGitHubUpdate(Path workspace, String repository, String head, String oldHead) throws IOException, InterruptedException {
        if (!head.matches("[0-9a-fA-F]{40,64}")) return false;
        CommandResult response = command(workspace, "gh", "api", "repos/" + repository + "/commits/" + head);
        if (response.exitCode() != 0) return false;
        JsonNode commit = JSON.readTree(response.output());
        JsonNode parents = commit.path("parents");
        String email = commit.path("commit").path("committer").path("email").asText();
        return parents.isArray() && parents.size() == 2 && parents.get(0).path("sha").asText().equals(oldHead)
                && email.equalsIgnoreCase("noreply@github.com") && commit.path("commit").path("verification").path("verified").asBoolean(false);
    }

    private static CommandResult command(Path workspace, String... command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(new ArrayList<>(List.of(command))).directory(workspace.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new CommandResult(process.waitFor(), output);
    }
}
