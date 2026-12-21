package darkm.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import darkm.azure.AzureCli;
import darkm.azure.AzureDevOps;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/** Compatibility commands called by existing factory scripts. */
public final class ShipCommand {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path CONTROL = Path.of(System.getenv().getOrDefault("DARKM_DIR", "."));

    public static void main(String[] args) {
        try {
            if (args.length == 0) throw new IOException("missing darkm command");
            switch (args[0]) {
                case "gate" -> gate(args);
                case "verdict" -> System.out.println(review().path("verdict").asText());
                case "merge" -> merge(args);
                case "pr" -> pullRequest(args);
                default -> throw new IOException("unsupported darkm command: " + args[0]);
            }
        } catch (Exception e) {
            System.err.println(e.getMessage());
            System.exit(1);
        }
    }

    private static ObjectNode read(String filename) throws IOException {
        Path file = CONTROL.resolve(filename);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 65536) {
            throw new IOException("Missing or invalid " + filename);
        }
        JsonNode node = JSON.readTree(Files.readString(file));
        if (!(node instanceof ObjectNode object)) throw new IOException("Invalid " + filename);
        return object;
    }

    private static ObjectNode review() throws IOException {
        ObjectNode review = read("review.json");
        if (!Set.of("accepted", "revision_needed", "human_decision_needed").contains(review.path("verdict").asText())) {
            throw new IOException("Invalid review verdict");
        }
        return review;
    }

    private static ObjectNode readGate() throws IOException {
        ObjectNode gate = read("merge-gate.json");
        String decision = gate.path("decision").asText().trim();
        String risk = gate.path("risk").asText().trim();
        String reason = gate.path("reason").asText().trim();
        if (!Set.of("approve", "human_review").contains(decision)
                || !Set.of("low", "medium", "high").contains(risk)
                || reason.isEmpty() || reason.codePointCount(0, reason.length()) > 2000) {
            throw new IOException("Invalid merge-gate.json");
        }
        gate.put("decision", decision).put("risk", risk).put("reason", reason);
        return gate;
    }

    private static void gate(String[] args) throws Exception {
        ObjectNode gate = readGate();
        if (Arrays.asList(args).contains("--tripwire")) {
            String base = System.getenv().getOrDefault("DARKM_BASE_REF", "origin/HEAD");
            for (int i = 1; i + 1 < args.length; i++) if (args[i].equals("--base")) base = args[i + 1];
            String names = command("git", "diff", "--no-renames", "--name-only", "-z", base + "...HEAD");
            List<String> reasons = new ArrayList<>();
            List<String> testFiles = new ArrayList<>();
            for (String file : names.split("\u0000")) {
                if (file.isEmpty()) continue;
                String path = file.toLowerCase();
                if (path.startsWith(".github/workflows/") || path.equals(".darkm/merge-policy.md") || path.equals("merge_policy.md")
                        || path.startsWith("migrations/") || path.contains("/migrations/")
                        || (path.endsWith(".sql") && (path.startsWith("db/") || path.contains("/db/") || path.startsWith("schema/") || path.contains("/schema/")))) {
                    reasons.add("modifies protected file " + file);
                }
                String name = Path.of(path).getFileName().toString();
                if (name.endsWith("_test.go") || name.contains(".test.") || name.contains(".spec.")
                        || (name.startsWith("test_") && name.endsWith(".py")) || name.endsWith("_test.py") || name.endsWith(".rs")
                        || path.startsWith("__tests__/") || path.contains("/__tests__/")) testFiles.add(file);
            }
            List<String> diffCommand = new ArrayList<>(List.of("git", "diff", "--no-renames", "--unified=0", "--no-color", base + "...HEAD", "--"));
            diffCommand.addAll(testFiles);
            String diff = testFiles.isEmpty() ? "" : command(diffCommand.toArray(String[]::new));
            for (String line : diff.lines().toList()) {
                if (line.startsWith("+") && !line.startsWith("+++") && line.matches(".*(t\\.Skip\\(|t\\.Skipf\\(|t\\.SkipNow\\(|b\\.Skip\\(|b\\.Skipf\\(|b\\.SkipNow\\(|it\\.skip\\(|test\\.skip\\(|describe\\.skip\\(|xit\\(|xtest\\(|xdescribe\\(|@pytest\\.mark\\.skip|@unittest\\.skip|pytest\\.skip\\(|#\\[ignore|it\\.fixme\\(|test\\.fixme\\(|skip\\s*:\\s*(true|['\"]).*")) {
                    reasons.add("adds a skipped test");
                    break;
                }
            }
            if (!reasons.isEmpty()) {
                gate.put("decision", "human_review").put("risk", "high").put("reason", "Tripwire: " + String.join("; ", reasons)).put("tripwire", true);
                JSON.writerWithDefaultPrettyPrinter().writeValue(CONTROL.resolve("merge-gate.json").toFile(), gate);
            }
        }
        System.out.printf("%s (%s): %s%n", gate.path("decision").asText(), gate.path("risk").asText(), gate.path("reason").asText());
    }

    private static void merge(String[] args) throws Exception {
        String branch = System.getenv().getOrDefault("DARKM_BRANCH", "");
        String prText;
        try {
            prText = command("gh", "pr", "view", branch, "--json", "number,url,state,headRefOid,comments,labels");
        } catch (IOException e) {
            if (e.getMessage().contains("no pull requests found")) {
                System.out.println("No pull request to merge");
                return;
            }
            throw e;
        }
        JsonNode pr = JSON.readTree(prText);
        String url = pr.path("url").asText();
        String state = pr.path("state").asText();
        if (state.equals("MERGED") || state.equals("CLOSED")) {
            Files.writeString(CONTROL.resolve("result.md"), (state.equals("MERGED") ? "Merged: " : "Closed without merging: ") + url + "\n");
            return;
        }
        boolean withoutReview = Arrays.asList(args).contains("--without-review");
        boolean requireGate = Arrays.asList(args).contains("--require-gate");
        boolean autoMerge = "true".equals(System.getenv("DARKM_AUTO_MERGE"));
        ObjectNode ship = JSON.createObjectNode();
        ship.put("head", pr.path("headRefOid").asText());
        ship.put("without_review", withoutReview);
        String hold = autoMerge ? "" : "auto-merge is off";
        if (Files.exists(CONTROL.resolve("review.json")) || !withoutReview) {
            try {
                String verdict = review().path("verdict").asText();
                ship.put("verdict", verdict);
                if (!verdict.equals("accepted") && hold.isEmpty()) hold = "the review needs a person's decision";
            } catch (IOException e) { if (hold.isEmpty()) hold = e.getMessage(); }
        }
        ObjectNode gate = null;
        if (Files.exists(CONTROL.resolve("merge-gate.json")) || requireGate) {
            try {
                gate = readGate();
                String decision = gate.path("decision").asText();
                String risk = gate.path("risk").asText();
                String reason = gate.path("reason").asText();
                ship.put("merge_gate_decision", decision).put("merge_gate_risk", risk).put("merge_gate_reason", reason);
                if ((!decision.equals("approve") || !risk.equals("low")) && hold.isEmpty()) hold = "merge gate requires human review (" + risk + " risk): " + reason;
            } catch (IOException e) { if (hold.isEmpty()) hold = e.getMessage(); }
        }
        if (!hold.isEmpty()) ship.put("hold", hold);
        JSON.writeValue(CONTROL.resolve("ship.json").toFile(), ship);
        if (gate != null) {
            String comment = "### Darkm Merge Gate — " + (hold.isEmpty() ? "Approved for auto-merge" : "Left open")
                    + "\n\n" + gate.path("reason").asText() + "\n\nHead: `" + pr.path("headRefOid").asText() + "`";
            try { command("gh", "pr", "comment", pr.path("number").asText(), "--body", comment); }
            catch (IOException e) { System.err.println("Could not post merge gate comment: " + e.getMessage()); }
        }
        String result = hold.isEmpty() ? "Merges once its checks pass: " + url : "Left open: " + hold + ". " + url;
        Files.writeString(CONTROL.resolve("result.md"), result + "\n");
        System.out.println(result);
    }

    private static void pullRequest(String[] args) throws Exception {
        if (args.length < 6 || !args[1].equals("create") || !args[2].equals("--title") || !args[4].equals("--body-file")) {
            throw new IOException("Usage: darkm pr create --title TITLE --body-file FILE");
        }
        String title = args[3].trim();
        if (title.isBlank()) throw new IOException("Pull request title is required");
        Path bodyFile = Path.of(args[5]).toAbsolutePath().normalize();
        Path expectedBody = CONTROL.toAbsolutePath().normalize().resolve("pr-body.md");
        if (!bodyFile.equals(expectedBody)) throw new IOException("Pull request body file must be control/pr-body.md");
        String body = Files.readString(bodyFile);
        String project = System.getenv().getOrDefault("DARKM_PROJECT", "");
        String repository = System.getenv().getOrDefault("DARKM_REPO", "");
        String branch = System.getenv().getOrDefault("DARKM_BRANCH", "");
        String base = System.getenv().getOrDefault("DARKM_BASE_BRANCH", "");
        String workItem = System.getenv().getOrDefault("DARKM_WORK_ITEM_NUMBER", "");
        AzureDevOps api = new AzureDevOps(System.getenv("DARKM_AZURE_ORGANIZATION"), AzureCli::accessToken);
        JsonNode pullRequest = api.createPullRequest(project, repository, branch, base, title, body, workItem);
        String id = pullRequest.path("pullRequestId").asText();
        if (id.isBlank()) throw new IOException("Azure DevOps did not return a pull request ID");
        String url = pullRequest.path("url").asText();
        ObjectNode ship = JSON.createObjectNode().put("provider", "azure_devops").put("project", project)
                .put("repository", repository).put("pull_request_id", id).put("url", url);
        try { ship.put("head", command("git", "rev-parse", "HEAD").trim()); }
        catch (Exception e) { throw new IOException("Could not record pull request head", e); }
        JSON.writeValue(CONTROL.resolve("ship.json").toFile(), ship);
        Files.writeString(CONTROL.resolve("result.md"), "Opened: " + url + "\n");
        System.out.println("Opened: " + url);
    }

    private static String command(String... args) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(args).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        if (process.waitFor() != 0) throw new IOException(output.isBlank() ? "Command failed: " + args[0] : output.strip());
        return output;
    }
}
