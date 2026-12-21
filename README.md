# DarkM

DarkM is a Java 25 application that runs local jobs with Codex. The interface and its license are credited in [UPSTREAM.md](UPSTREAM.md).

Jobs can use GitHub repositories or configured Azure DevOps projects and repositories.

## Start

Install Java 25, Node.js and npm. From this directory, run:

```sh
./gradlew run
```

The Gradle wrapper builds the interface on first start. The app reads `config.yaml`, `runner.yaml`, and `factory/` in this directory. Use `--config` or `--runner` to select other files, and `--port` to change the default port of 7332. Sign in with the token in `.darkm/darkm-web.token`; the file is created on first start. To provide a token yourself, set `DARKM_TOKEN` before starting.

The server stores its own data in `.darkm/darkm.db` and does not migrate or modify the original database. Set `server.local_workers` in `config.yaml` to control how many jobs can run at once. If omitted, the existing `slots` in `runner.yaml` is used. A value of `0` disables local workers.

GitHub access requires `gh` and its normal login or `GH_TOKEN`. Azure DevOps access uses the organization and project/repository allowlist in `config.yaml`, plus a PAT supplied to the control plane through the configured `token_env` environment variable. Azure jobs read work items, open Azure Repos pull requests, associate the work item with the PR, and record the PR URL in its history. Grant only View work items, Edit work items, Read, Contribute, and Contribute to pull requests; do not grant policy bypass or force-push. Codex must be on the path. Set `runner.yaml`'s `login: true` to use your local Codex login, or list other required environment variables under `env`. Factory scripts use the `darkm` command and `DARKM_` environment variables.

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

This is an early implementation. Remote workers, Azure DevOps, Linear, GitHub Issues intake, other agent harnesses, team management, and the original command-line interface are not included. Some upstream web controls are still visible but not implemented. GitHub merge monitoring is conservative and waits when it cannot verify checks. Local worker gates keep their workspace on disk while waiting.
