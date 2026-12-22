# DarkM

DarkM is a Java 25 application that runs local jobs with Codex. The interface and its license are credited in [UPSTREAM.md](UPSTREAM.md).

Jobs can use GitHub repositories or configured Azure DevOps projects and repositories.

## Start

Install Java 25, Node.js and npm. From this directory, copy the example on first use, then start DarkM. The copy command preserves an existing local configuration. Git ignores `config.yaml`.

```sh
cp -n config.example.yaml config.yaml
./gradlew run
```

The Gradle wrapper builds the interface on first start. The app reads `config.yaml`, `runner.yaml`, and `factory/` in this directory. Use `--config` or `--runner` to select other files, and `--port` to change the default port of 7332. Sign in with the token in `.darkm/darkm-web.token`; the file is created on first start. To provide a token yourself, set `DARKM_TOKEN` before starting.

The server stores its own data in `.darkm/darkm.db` and does not migrate or modify the original database. Set `server.local_workers` in `config.yaml` to control how many jobs can run at once. If omitted, the existing `slots` in `runner.yaml` is used. A value of `0` disables local workers.

GitHub access requires `gh` and its normal login or `GH_TOKEN`. Azure DevOps uses the Entra sign-in cached by Azure CLI for the OS user that runs DarkM. Codex must be on the path. Set `runner.yaml`'s `login: true` to use your local Codex login, or list other required environment variables under `env`. Factory scripts use the `darkm` command and `DARKM_` environment variables.

## Enable Azure DevOps

1. In **Settings → Projects**, enter the Azure DevOps organization and load its projects. Choose a project and repository, then add it. Only repositories you add are available to jobs. DarkM saves this local setup in `.darkm/darkm.db`.
2. Run `az login` as the same OS user that runs DarkM. The signed-in account needs permission to view and edit work items, read and contribute code, and create pull requests. Leave policy bypass and force-push disabled.
3. Open **Jobs → New job → Provider → Azure DevOps**, choose the project and repository, and enter the work item number if required. GitHub remains the default.

You can also configure targets in `config.yaml`. For `https://dev.azure.com/example-org/example-project`, use this format:

```yaml
azure_devops:
  organization: example-org
  projects:
    example-project:
      repositories: [example-api, example-web]
```

Restart DarkM after changing `config.yaml`. Settings added in the app are available immediately.

DarkM asks Azure CLI for a short-lived Entra access token for each Azure DevOps API or Git operation. Keep the Azure CLI sign-in under the same OS user as DarkM. The configured repository list controls what appears in job setup and what Foreman can propose.

## Work item numbers and failed steps

Set `require_work_item: true` in a pipeline to require an Azure Boards work item number when starting a job. Other pipelines accept the number as an optional input. The run API uses `work_item_number`, and the runner provides it to agents and scripts as `DARKM_WORK_ITEM_NUMBER`.

When a step fails after checkout, **Retry from** uses the same workspace. If implementation or diff preparation failed because a work item number was missing, enter the number and retry implementation. The job proceeds through any approval gates that follow.

## Returning to an earlier step

An agent step can opt in to returning work to an earlier agent step:

```yaml
steps:
  - name: implement
    agent: implement
  - name: review
    agent: review
    return_to: implement
```

The later agent requests a return with `darkm return "what must change" "why"` and ends its step. The earlier agent receives the feedback in `$DARKM_DIR/return-feedback.md`. DarkM then continues through the steps again, including any approval gates between them. Returns have no count limit; the pipeline timeout still applies.

## Current limits

This is an early implementation. Remote workers, Linear, GitHub Issues intake, other agent harnesses, team management, and the original command-line interface are not included. Some upstream web controls are still visible but not implemented. GitHub merge monitoring is conservative and waits when it cannot verify checks. Local worker gates keep their workspace on disk while waiting.
