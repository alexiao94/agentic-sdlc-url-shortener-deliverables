# {{name}}

{{description}}

This repository was created by the agentic SDLC orchestrator. Changes arrive as pull requests from its
runs (branches `agent/<run-id>`): each one carries the approved requirements, design decisions, readiness
checks and rollback plan in its description. Review and merge them like any other PR.

| Workflow | What it does |
|---|---|
| [CI](.github/workflows/ci.yml) | Tests (`mvn verify`), image build and secret scan on every PR and push to `main` |
| [Deploy](.github/workflows/deploy.yml) | On every merge to `main`, publishes `ghcr.io/{{repository}}` tagged with the version, `sha-<commit>` and `latest` |

Build and test locally with `mvn verify` (Docker running, for Testcontainers).
