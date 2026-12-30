package darkm.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ShipCommandTest {
    @TempDir Path directory;

    @Test void pullRequestChecksJobCheckoutAndChanges() throws Exception {
        Path workspace = Files.createDirectory(directory.resolve("workspace"));
        git(workspace, "init", "-b", "main");
        git(workspace, "config", "user.name", "Test");
        git(workspace, "config", "user.email", "test@example.test");
        Files.writeString(workspace.resolve("file"), "base\n");
        git(workspace, "add", "file");
        git(workspace, "commit", "-m", "base");
        String base = git(workspace, "rev-parse", "HEAD").trim();
        git(workspace, "switch", "-c", "dev/mart/job_test");
        git(workspace, "remote", "add", "origin", "https://github.com/owner/repo.git");
        assertThrows(IOException.class, () -> ShipCommand.validateChanges(workspace, base));
        Files.writeString(workspace.resolve("file"), "change\n");
        assertThrows(IOException.class, () -> ShipCommand.validateWorkspace(workspace, workspace, "github", "owner/repo", "dev/mart/job_test", ""));
        git(workspace, "add", "file");
        git(workspace, "commit", "-m", "change");
        ShipCommand.validateWorkspace(workspace, workspace, "github", "owner/repo", "dev/mart/job_test", "");
        ShipCommand.validateChanges(workspace, base);
        assertThrows(IOException.class, () -> ShipCommand.validateWorkspace(workspace, directory, "github", "owner/repo", "dev/mart/job_test", ""));
        Path nested = Files.createDirectories(workspace.resolve(".darkm/job-workspace"));
        assertThrows(IOException.class, () -> ShipCommand.validateWorkspace(nested, nested, "github", "owner/repo", "dev/mart/job_test", ""));
        Files.delete(nested);
        Files.delete(nested.getParent());
        assertThrows(IOException.class, () -> ShipCommand.validateWorkspace(workspace, workspace, "github", "owner/repo", "dev/mart/other", ""));
        assertThrows(IOException.class, () -> ShipCommand.validateWorkspace(workspace, workspace, "github", "owner/other", "dev/mart/job_test", ""));
        git(workspace, "remote", "set-url", "--push", "origin", "https://github.com/owner/other.git");
        assertThrows(IOException.class, () -> ShipCommand.validateWorkspace(workspace, workspace, "github", "owner/repo", "dev/mart/job_test", ""));
        git(workspace, "remote", "set-url", "--delete", "--push", "origin", "https://github.com/owner/other.git");
        Files.writeString(workspace.resolve("file"), "base\n");
        git(workspace, "add", "file");
        git(workspace, "commit", "-m", "revert");
        assertThrows(IOException.class, () -> ShipCommand.validateChanges(workspace, base));
        git(workspace, "remote", "set-url", "origin", "owner/repo.git");
        assertThrows(IOException.class, () -> ShipCommand.validateWorkspace(workspace, workspace, "github", "owner/repo", "dev/mart/job_test", ""));
    }

    @Test void pullRequestRequiresAcceptedReview() throws Exception {
        assertThrows(IOException.class, () -> ShipCommand.requireAcceptedReview(directory));
        Path review = directory.resolve("review.json");
        Files.writeString(review, "{\"verdict\":\"revision_needed\"}");
        assertThrows(IOException.class, () -> ShipCommand.requireAcceptedReview(directory));
        Files.writeString(review, "{\"verdict\":\"accepted\"}");
        ShipCommand.requireAcceptedReview(directory);
    }

    private static String git(Path directory, String... args) throws Exception {
        var command = new java.util.ArrayList<String>();
        command.add("git");
        command.addAll(java.util.List.of(args));
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);
        return output;
    }
}
