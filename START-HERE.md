# Agentic SDLC orchestrator: deliverables

This repository has two folders:

| Folder | What it is |
|---|---|
| `agentic-sdlc-url-shortener/` | The prototype: an orchestrator in Java 21 and Spring Boot that turns a plain-language request into a governed run of agents, with human checkpoints, and releases the result as a pull request. It also holds the documentation. |
| `final-url-shortener/` | The final URL shortener, version 0.4.4: the latest release of what the orchestrator built and then changed over eight live runs. It is the `main` branch of the service's repository, `shortener-service`, which the docs refer to by that name. |

## Where each deliverable is

| Deliverable | File |
|---|---|
| Working prototype and setup instructions | `agentic-sdlc-url-shortener/README.md` |
| Architecture overview | `agentic-sdlc-url-shortener/docs/ARCHITECTURE.md` |
| Three scenarios (greenfield, brownfield, ambiguous), with decomposition, orchestration and validation | `agentic-sdlc-url-shortener/docs/SCENARIOS.md` |
| Testing approach, limitations and trade-offs; final engineering summary | `agentic-sdlc-url-shortener/docs/ENGINEERING_SUMMARY.md` |
| Each requirement and scope item mapped to its evidence | `agentic-sdlc-url-shortener/docs/REVIEWER_GUIDE.md` |
| Full reports of recorded and live runs | `agentic-sdlc-url-shortener/docs/sample-runs/` |

Start with `docs/REVIEWER_GUIDE.md`: its first section is a 10-minute route through the evidence.

## Try it without an API key

With JDK 21, Maven 3.9 and Docker running, from `agentic-sdlc-url-shortener/`:

```
mvn verify
java -jar orchestrator/target/sdlc-orchestrator-1.0.0.jar demo --offline --target=build/replay/shortener-service
java -jar orchestrator/target/sdlc-orchestrator-1.0.0.jar serve
```

The first command builds the prototype and runs its tests. The second replays the three scenarios, with injected faults, in about a minute. The third opens the console at http://localhost:8090.

To run the final service, see `final-url-shortener/README.md`.

## Where this code comes from

Both folders are copies of the `main` branch of two private repositories, without their Git history:

| Folder | Repository | Commit |
|---|---|---|
| `agentic-sdlc-url-shortener/` | `alexiao94/agentic-sdlc-url-shortener` | `de8612a` |
| `final-url-shortener/` | `alexiao94/shortener-service` | `14ab54b` |

The docs link to those repositories and to their pull requests, where each release was reviewed. **Those links are private**: they open only for people given access, and show "not found" otherwise. Everything they point to in code and documentation is in this repository. The run reports in `agentic-sdlc-url-shortener/docs/sample-runs/` record what happened in each run, approvals included.

In `final-url-shortener/`, `docs/CHANGELOG.md` lists every release from 0.1.0 to 0.4.4. Each release came from an orchestrator run and was merged as a pull request.
