package darkm.worker;

import java.nio.file.Files;
import java.nio.file.Path;
import java.io.File;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PullRequestsTest {
    @TempDir Path directory;
    private static final String OLD = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String NEW = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    @Test void branchUpdatesRequireTheReviewedHeadAndHoldHumanChanges() throws Exception {
        Path bin = directory.resolve("bin");
        Path control = directory.resolve("control");
        Files.createDirectories(bin);
        Files.createDirectories(control);
        Files.writeString(control.resolve("ship.json"), "{\"head\":\"" + OLD + "\",\"without_review\":true,\"merge_gate_decision\":\"approve\",\"merge_gate_risk\":\"low\",\"merge_gate_reason\":\"safe\"}");
        Path command = bin.resolve("gh");
        Files.writeString(command, """
                #!/bin/sh
                case "$1 $2" in
                  'pr view') printf '{"number":1,"url":"https://github.com/a/b/pull/1","state":"OPEN","headRefOid":"%s","mergeStateStatus":"BEHIND"}' "$TEST_HEAD" ;;
                  'pr checks') printf '[{"name":"tests","bucket":"pass"}]' ;;
                  'repo view') printf '{"nameWithOwner":"a/b"}' ;;
                  'api --method') printf '%s\\n' "$@" > "$TEST_CALL"; printf '{}' ;;
                  'api repos/a/b/commits/'*) printf '{"parents":[{"sha":"%s"},{"sha":"cccc"}],"commit":{"committer":{"email":"human@example.com"},"verification":{"verified":true}}}' "$TEST_OLD" ;;
                  *) exit 1 ;;
                esac
                """);
        command.toFile().setExecutable(true);
        assertEquals("waiting|", check(bin, control, OLD));
        assertTrue(Files.readString(directory.resolve("call")).contains("expected_head_sha=" + OLD));
        assertEquals("held|", check(bin, control, NEW));
    }

    private String check(Path bin, Path control, String head) throws Exception {
        String classpath = String.join(File.pathSeparator, Arrays.stream(new Class<?>[]{PullRequestsTest.class, PullRequests.class,
                        com.fasterxml.jackson.databind.ObjectMapper.class, com.fasterxml.jackson.core.JsonFactory.class, com.fasterxml.jackson.annotation.JsonInclude.class})
                .map(type -> Path.of(type.getProtectionDomain().getCodeSource().getLocation().getPath()).toString()).toList());
        List<String> arguments = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, PullRequestsTest.Check.class.getName(), directory.toString(), control.toString()));
        ProcessBuilder process = new ProcessBuilder(arguments).redirectErrorStream(true);
        process.environment().remove("JAVA_TOOL_OPTIONS");
        process.environment().put("PATH", bin + ":" + System.getenv().getOrDefault("PATH", "/usr/bin:/bin"));
        process.environment().put("TEST_HEAD", head);
        process.environment().put("TEST_OLD", OLD);
        process.environment().put("TEST_CALL", directory.resolve("call").toString());
        Process running = process.start();
        String output = new String(running.getInputStream().readAllBytes()).strip();
        assertEquals(0, running.waitFor(), output);
        return output;
    }

    public static class Check {
        public static void main(String[] args) {
            PullRequests.Result result = PullRequests.check(Path.of(args[0]), Path.of(args[1]), "branch", true);
            System.out.print(result.state() + "|" + result.reason());
        }
    }
}
