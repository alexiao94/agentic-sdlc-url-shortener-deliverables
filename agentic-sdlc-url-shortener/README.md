# Agentic SDLC orchestrator that builds a URL shortener

An **agentic software-delivery system**: give it a request in plain language, and Claude-backed agents
turn it into a reviewed, tested service, under a governed workflow where people approve every
high-impact step. The service lives in **its own repository**, as a team's would: the orchestrator built it
there and changes it there through pull requests:
[alexiao94/shortener-service](https://github.com/alexiao94/shortener-service): 0.1.0 was the greenfield
build, and every version since came from a request run through the orchestrator (a web interface,
self-service registration, sign-in with e-mail and password, bug fixes, a refactor), each released as a
merged pull request.

```bash
java -jar orchestrator/target/sdlc-orchestrator-1.0.0.jar build \
  "Build a URL shortener service with core APIs, analytics and reliability features" \
  --repository=<you>/url-shortener          # a new name: created at the first approved release
```

What happens:

1. **Requirements agent** turns the request into a testable spec. If something cannot be assumed safely,
   it asks you clarification questions first. **You approve the spec.**
2. **Impact analysis** (on existing code) and the **architect agent** produce a design.
   **You approve the design.**
3. **Planner agent** breaks the design into tasks with dependencies. A gate checks the plan covers every
   requirement and has no cycles. **You approve the plan**, and the orchestrator adds one stage per task
   to the workflow graph.
4. **Implementer agent**, one task at a time: a tool-using loop that reads the code, writes files and runs
   the tests itself until they pass. Every write is checked by the policy engine first.
   A final integration pass runs the whole suite and maps every requirement to the tests that prove it.
5. **Verification, security review and documentation** run in parallel: the real test suite, a full
   security and compliance scan, and docs generated from the code. A failure sends the work back to the
   implementer with the findings.
6. **You approve the release**, and the orchestrator opens a **pull request** on the service's repository
   with the evidence in its description. A new service's repository is created at this point (private),
   from the platform template: CI and deploy workflows, Dockerfile, secret-scan rules.
7. **CI runs on the PR** (the full test suite against real PostgreSQL and Redis, the image build, a secret
   scan). **Merging the PR on GitHub** is the final approval: the run completes, recording who merged it,
   and the **deploy workflow** publishes the image to GitHub Container Registry, labelled with its version
   and commit. Closing the PR stops the release.

Every run starts from a fresh copy of the repository's `main`, so a change always builds on what was
actually merged.

The orchestrator itself never uses a model to judge: gates, tests, policy and approvals are computed,
and the audit log links every artifact to its inputs, its model and the prompt files behind it.

| Read this | For |
|---|---|
| [docs/REVIEWER_GUIDE.md](docs/REVIEWER_GUIDE.md) | A 10-minute route through the evidence, and each assignment requirement mapped to where it is met |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | Components, orchestration model, control flow, key decisions |
| [docs/SCENARIOS.md](docs/SCENARIOS.md) | Greenfield, brownfield and ambiguous requests: decomposition, orchestration, validation |
| [docs/ENGINEERING_SUMMARY.md](docs/ENGINEERING_SUMMARY.md) | Plan and rationale, testing approach, risks, trade-offs, build vs buy, limitations |

## Setup (JDK 21+, Maven 3.9+, Docker running)

**To try it for free first** (no API key, no GitHub, about 2 minutes on a clean machine):

```bash
mvn verify                    # builds the orchestrator and runs its 153 tests
java -jar orchestrator/target/sdlc-orchestrator-1.0.0.jar demo --offline --target=build/replay/shortener-service
java -jar orchestrator/target/sdlc-orchestrator-1.0.0.jar serve    # browse the three runs at http://localhost:8090
```

The demo replays the greenfield, brownfield and ambiguous scenarios with recorded agent outputs and injected
faults (see "Offline replay" below). **To build with live agents:**

```bash
ant auth login                # or set ANTHROPIC_API_KEY (Claude Console account; usage is billed)
gh auth login                 # repositories and pull requests are created with your GitHub account
```

Repositories and pull requests need `git` and the GitHub CLI signed in to an account that can create and
push to them. The default repository is `orchestrator.repository` (`ORCHESTRATOR_REPOSITORY`). Without
GitHub (or offline), build in a local folder: `--target=DIR` with `ORCHESTRATOR_RELEASE_MODE=directory`
copies an approved release into the folder, and there is no merge checkpoint.

If Claude Code warns that its own `/login` is expiring, run `/login` first: otherwise Claude Code can
switch to the Console sign-in and bill your conversation there. Docker must be running because the
service's tests use real PostgreSQL and Redis through Testcontainers.

## Building and changing the service

```bash
JAR=orchestrator/target/sdlc-orchestrator-1.0.0.jar

# New service (a repository that does not exist yet): greenfield
java -jar $JAR build "Build a URL shortener service with core APIs, analytics and reliability features" \
    --repository=<you>/url-shortener

# Change to an existing repository (default: orchestrator.repository): brownfield
java -jar $JAR build "Disabled links keep redirecting for a while. Fix it, and let links expire by date or click count."

# A vague request: the requirements agent asks before anything is designed
java -jar $JAR build "Our short links feel unsafe and marketing wants better insight. Improve the shortener."
```

The orchestrator keeps its own clone of each repository in `repos/` (reset to `origin/main` before every
run; never edit it). Each run writes
everything to `runs/<runId>/`: `scenario.yaml` (the exact workflow it ran), `REPORT.md`, `audit.jsonl`
(hash-chained), `context.json` (artifacts with lineage), `graph.mmd`, `changes.patch`, `metrics.json`,
and the review files in `approvals/`.

### Approvals in the browser

```bash
java -jar $JAR serve          # then open http://localhost:8090
```

The web console lets you type a request and start a build, follow each run's stages and activity live,
and decide each checkpoint: it shows what is up for review (requirements, design decisions, plan tasks,
the diff, release readiness, clarification questions with their options), with **Approve / Reject /
Amend**, a comment, and for an amendment the stage that re-runs with it: a required choice, usually
"requirements" for a new or changed requirement (re-running only the stage under review, such as the
release, cannot act on a new requirement). Enter your name once under
"Reviewing as"; every decision is recorded with it.

Every run page has a **chat** ("Ask about this run", docked at the bottom right), open whatever the run
is doing: "What is the implementer doing?", "Why did verify fail?", and at a checkpoint "Can REQ-5 be
proven by a test?" or "What happens if I reject this?" (each checkpoint's **Ask about this** opens it).
A model answers from where the run stands, any checkpoint waiting for a decision, the conversation so
far, and, through read-only tools, the run's artifacts, its full event history and its staging
workspace. It cannot change anything, and asking does not move the run: only decisions do. It uses the
run's model for the role that produced the waiting checkpoint (the planner's otherwise), answers in the
background, and keeps each question and answer in `runs/<id>/questions/` (`GET` / `POST
/runs/{id}/questions`).

Progress is shown as the run's **dependency graph**, updated live: one box per stage with its status,
including the task stages the plan adds during the run (dashed). Each row holds stages whose
dependencies are all above it, so stages side by side may run in parallel; ◆ marks a checkpoint a person always decides (◇: only when the change is high
impact), and a
dashed arrow back up shows which stage a failing gate reopens. Hover or focus a stage to light up
everything it waits for and everything waiting for it; its tooltip lists its exact dependencies, gates and
attempts. Arrows already implied by others are left out to keep it readable. "Phases" switches to the
grouped list (`GET /runs/{id}/graph` serves the graph).

To see an agent's inner process, watch its card under "Agents at work" (each file it reads or writes, each
test run, what it says between steps, and a summary of its reasoning on each turn), or open its
**Transcript**: the role prompt and brief it was given, every tool call with its arguments and result,
its reasoning summaries and its replies, with tokens (`runs/<id>/transcripts/<stage>-<execution>.jsonl`,
texts over 20,000 characters cut). Reasoning summaries come from the Claude API provider; the raw
reasoning is never returned by any provider, and Claude Code (the `claude-code` provider) sends none in
print mode, so those runs show the rest without them. `serve` needs the same credentials as `build`
(`ant auth login`, or `ANTHROPIC_API_KEY` in its environment). It listens on localhost only and has no
login: a shared deployment puts it behind the organisation's SSO.

### Approvals in the terminal

`build` asks on the console at each checkpoint: it shows a readable summary (requirements,
design decisions, tasks, diff, readiness checks) and the path of the full review file. You can:

* **approve**: the run continues;
* **reject**, with what must change: the stage runs again with your words as feedback;
* **amend** an earlier stage, e.g. "expired links must return 410": that stage re-runs with the
  amendment, and everything that depended on it re-runs too.

With `--approvals=inbox` the run pauses instead, and you decide later, from any terminal or the REST API:

```bash
java -jar $JAR approve <runId> design --decision=approve --by=you --comment="ok"
java -jar $JAR approve <runId> plan   --decision=reject  --by=you --comment="do auth before analytics"
java -jar $JAR resume  <runId> --by=you
java -jar $JAR stop    <runId> --by=you --reason="change freeze"     # kill switch: safe stop
java -jar $JAR verify  <runId>                                      # audit hash-chain check
java -jar $JAR metrics                                              # reliability metrics across runs
```

Every decision is attributed and audited. Tasks pause only when the policy engine flags their change
(a new migration, a dependency off the allowlist, a very large change); the release is never pre-approved.

## Choosing the model: Claude, your Claude subscription, GitHub Models or a local Ollama

Each agent role (requirements analyst, architect, planner, implementer) can use a different model, written
`provider:model`:

| Provider | Example | Credentials |
|---|---|---|
| `anthropic` (default) | `anthropic:claude-opus-5-5` | `ant auth login`, or `ANTHROPIC_API_KEY` |
| `github` (GitHub Models, OpenAI-compatible) | `github:openai/gpt-4.1` (ids from GitHub's model catalog) | `GITHUB_MODELS_TOKEN`: a GitHub token with `models: read` |
| `ollama` (local, offline) | `ollama:qwen2.5-coder:32b` (any model you have pulled) | none: nothing leaves the machine |
| `claude-code` (your Claude subscription, personal use) | `claude-code:claude-sonnet-5-5` | Claude Code signed in to a Claude plan (`claude auth login`) |

```bash
java -jar $JAR build "..." --model=github:openai/gpt-4.1                 # every role
java -jar $JAR build "..." --model=implementer=github:openai/gpt-4.1     # just the implementer
java -jar $JAR build "..." --model=ollama:qwen2.5-coder:32b              # fully local
```

### With your Claude subscription (Claude Code)

`claude-code:<model>` sends each request through the [Claude Code](https://code.claude.com) program,
signed in to your Claude Pro or Max plan, instead of the API. Requests count against the plan's usage
limits and nothing is billed per token.

**It is off by default, and only for one person on their own machine.** Using subscription sign-in
in a hosted or shared deployment of the orchestrator needs Anthropic's authorization, so such a
deployment keeps the default provider list, and anyone reproducing a run uses `anthropic`.

- **Turn it on** (locally): `ORCHESTRATOR_ALLOWED_PROVIDERS=anthropic,claude-code,github,ollama`.
- **Setup:** install Claude Code and sign in once (`claude auth login`). The orchestrator finds `claude`
  on the PATH, else the copy inside the VS Code extension; `CLAUDE_CODE_COMMAND` names another.
- **Same governance:** each request runs `claude -p` in an empty temporary folder, with the role prompt as
  the whole system prompt and without your settings, hooks, plugins or a saved session. Claude Code's own
  tools (Bash, Edit and the rest) are turned off. The implementer gets the orchestrator's tools instead,
  served to Claude Code as a local MCP server at a random loopback address, so every write still passes
  the policy check and every test run stays in the workspace sandbox.
- **Never the API by mistake:** `ANTHROPIC_API_KEY` and the other API credentials are removed from Claude
  Code's environment, so it uses the subscription even when the console also has an API key.
- **Usage limits:** a full build makes dozens of long requests. When the plan's limit is reached, or the
  sign-in expires, the run stops safely with that reason; resume it once the limit resets.
- **Pick it:** in the console, type it in *every agent* under "Models per agent". On the command line, use
  `--model=claude-code:claude-sonnet-5-5`, or make it the default with
  `ORCHESTRATOR_LLM_DEFAULT_MODEL=claude-code:claude-sonnet-5-5`. The cost table shows $0 for these rows.
- **Live check:** `CLAUDE_CODE_LIVE=1 mvn test -Dtest=ClaudeCodeLiveTest` (uses a little plan usage).

### Offline with Ollama

1. Install [Ollama](https://ollama.com) and pull a model that supports tool calling, for example
   `ollama pull qwen2.5-coder:32b` (smaller and faster: `qwen2.5-coder:14b`, `llama3.1:8b`).
2. Give it a context window large enough for the agents' prompts (the spec, design and code they read),
   before starting the server: `OLLAMA_CONTEXT_LENGTH=32768 ollama serve` (PowerShell:
   `$env:OLLAMA_CONTEXT_LENGTH=32768; ollama serve`). The default is too small and Ollama truncates silently.
3. Pick it per run (`--model=ollama:...`, or the console's model pickers, which list your pulled models),
   or make it the default for every role: `ORCHESTRATOR_LLM_DEFAULT_MODEL=ollama:qwen2.5-coder:32b`.

Ollama is reached at `http://localhost:11434/v1` (`OLLAMA_BASE_URL` to change it; Docker Compose uses
`host.docker.internal`, or `--profile ollama` starts an Ollama container). If Ollama is not running, or the
model was never pulled, the run stops safely with that reason; start it or pull the model, then resume.
For a fully offline build the implementer's Maven test runs also need their dependencies in the local
repository (run once online, then `orchestrator.maven.offline: true`).

Expect less than Claude from a local model: slower turns (the request timeout is 30 minutes), more
retries, and plans or code the gates reject more often. The gates, policy checks and approvals catch that
the same way; they do not lower the bar for a local model.

In the web console, open "Models per agent" on the new-request form. To switch models on a run that is
already under way (say, a cheaper model for the remaining tasks, or a stronger one after repeated
failures), use **Change models** on the run's page, or `PUT /runs/{id}/models?by=<name>` with
`{"implementer": "github:openai/gpt-4.1"}` (an empty value returns a role to its default). Every stage
started afterwards uses the new model, retries included. A stage already running keeps the model it
started with, and approved work is not redone. A paused or stopped run picks the change up when it
continues. The request and the moment the run applied it are both in the audit log. Defaults per role are set in
`orchestrator.models` (`application.yml`). Only providers on `orchestrator.policy.allowed-providers` can
be used, since sending the code to an AI vendor is a data-handling decision. Whatever the model, the
governance is identical: the same tools, the same policy check before every write, the same gates and
approvals. The audit log records the provider, the model requested and the model that answered, for every
output. The prompts were written for Claude; another model may need its own tuning of the prompt files.

## What the agents are told, and what they may do

* Each agent's instructions are a Markdown file in
  [orchestrator/src/main/resources/prompts/](orchestrator/src/main/resources/prompts/).
* The product's engineering rules (stack, allowed dependencies, security, tests) are
  [scenarios/conventions.md](scenarios/conventions.md): PostgreSQL, Redis, Spring Security with hashed,
  owned API keys, Actuator, OpenAPI and Testcontainers. Pass `--conventions=FILE` to use others.
* The workflow is [orchestrator/src/main/resources/workflows/build.yaml](orchestrator/src/main/resources/workflows/build.yaml).
* Agents never write files directly. The implementer's writes go through the policy engine first (write
  scope, released migrations, secrets, personal data, dependency allowlist); the coordinator checks its
  whole change again, applies it reversibly and puts it through the gates.
* A model refusal is recorded with its category and not retried with the same prompt; an exhausted stage
  stops the run safely for a human, never silently substituting recorded output.

## Running the service

The service's repository has its own `docker-compose.yml` (service, PostgreSQL, Redis) and README:

```bash
gh repo clone alexiao94/shortener-service && cd shortener-service
cp .env.example .env            # fill in the secrets
docker compose up -d --build    # or set SHORTENER_IMAGE to a released image, then pull and up
```

Every merge to its `main` publishes `ghcr.io/alexiao94/shortener-service`, tagged with the version,
`sha-<commit>` and `latest`. The console's **Deployed** panel reads the running container's labels: the
version and commit it was built from, or "local build". Roll back by running the previous tag, or by
reverting the merge, which publishes the previous code again.

## Docker for the orchestrator

```bash
docker compose -f docker-compose.yml -f docker-compose.testcontainers.yml run --rm orchestrator \
    build "Build a URL shortener service with core APIs, analytics and reliability features" \
    --target=/work/build/local/shortener-service
```

The container has no git or GitHub CLI, so it builds in a local folder and releases by copying. It needs `ANTHROPIC_API_KEY` (in `.env`), and the Docker socket for the
Testcontainers tests: read the warning in `docker-compose.testcontainers.yml`.

## Offline replay (no API key)

`scenarios/greenfield`, `brownfield` and `ambiguous` hold the same three kinds of request with **recorded
agent outputs** (replay fixtures), including deliberately flawed attempts. They exist so the workflow and
its governance can be demonstrated and tested without an API key and deterministically:

```bash
java -jar $JAR demo --offline --target=build/replay/shortener-service    # ~75 s, free
```

The recorded outputs were written by hand and build a lightweight version of the service (embedded H2,
in-process cache and rate limiter). Section 4 of the architecture doc explains the difference.

## Repository layout

```
orchestrator/          Spring Boot app: engine, governance, agents, CLI, REST API, tests
  src/main/java/com/acme/orchestrator/
    agents/            Base contract every agent implements: Agent, AgentContext, AgentResult,
                       AgentUnavailableException, ModelRefusedException, Promoting
      deterministic/   Computed agents: impact analyzer, test planner, test engineer, security reviewer,
                       documentation writer, release manager, ambiguity detector, clarifier; plus the
                       replay agents used offline
      llm/             Model-backed agents (requirements analyst, architect, planner, tool-using
                       implementer), their tools, prompt library, ModelRouter and the LlmGateway contract
        anthropic/     Claude: ClaudeGateway (the API), ClaudeCodeGateway and McpToolBridge (a Claude
                       subscription through Claude Code)
        openai/        OpenAiCompatibleGateway: GitHub Models and Ollama, through the OpenAI SDK
  src/main/resources/
    prompts/           Each agent's instructions, one Markdown file per role
    workflows/         build.yaml: the governed workflow behind `build`
    repo-template/     The platform template a new service's repository starts from (CI, deploy, Dockerfile)
  src/main/java/com/acme/orchestrator/release/
                       Repositories, pull-request releases, release notes
scenarios/             conventions.md, and the recorded greenfield / brownfield / ambiguous runs (offline replay)
repos/                 (git-ignored) the orchestrator's clone of each service repository
docker/                Replay-build and orchestrator images, Maven warm-up for offline agent builds
docs/                  Architecture, scenarios, engineering summary
```
