# DarkM

DarkM is a Java 25 application that runs local jobs with Codex. The interface and its license are credited in [UPSTREAM.md](UPSTREAM.md).

A future goal is to add Azure DevOps support.

## Start

Install Java 25, Node.js and npm. From this directory, run:

```sh
./gradlew run
```

The Gradle wrapper builds the interface on first start. The app reads `config.yaml`, `runner.yaml`, and `factory/` in this directory. Use `--config` or `--runner` to select other files, and `--port` to change the default port of 7332. Sign in with the token in `.darkm/darkm-web.token`; the file is created on first start. To provide a token yourself, set `DARKM_TOKEN` before starting.

The server stores its own data in `.darkm/darkm.db` and does not migrate or modify the original database. Set `server.local_workers` in `config.yaml` to control how many jobs can run at once. If omitted, the existing `slots` in `runner.yaml` is used. A value of `0` disables local workers.

GitHub access requires `gh` and its normal login or `GH_TOKEN`; Codex must be on the path. Set `runner.yaml`'s `login: true` to use your local Codex login, or list the required environment variables under `env`. Factory scripts use the `darkm` command and `DARKM_` environment variables.

## Current limits

This is an early implementation. Remote workers, Azure DevOps, Linear, GitHub Issues intake, other agent harnesses, team management, and the original command-line interface are not included. Some upstream web controls are still visible but not implemented. GitHub merge monitoring is conservative and waits when it cannot verify checks. Local worker gates keep their workspace on disk while waiting.
