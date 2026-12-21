package darkm.azure;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Reads a short-lived Azure DevOps access token from the local Azure CLI sign-in. */
public final class AzureCli {
    private static final String DEVOPS_RESOURCE = "499b84ac-1321-427f-aa17-267ca6975798";

    private AzureCli() {}

    public static String accessToken() throws IOException, InterruptedException {
        Process process;
        try {
            process = new ProcessBuilder("az", "account", "get-access-token", "--resource", DEVOPS_RESOURCE,
                    "--query", "accessToken", "--output", "tsv")
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException e) {
            throw new IOException("Azure CLI is required; run az login as the DarkM user", e);
        }
        String token = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        if (process.waitFor() != 0 || token.isBlank()) {
            throw new IOException("Azure CLI could not get an Azure DevOps token; run az login as the DarkM user");
        }
        return token;
    }
}
