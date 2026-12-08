# RAG Workbench Java

Java 21 backend for the RAG Workbench TypeScript contract. It provides document ingestion and review, hybrid retrieval, streaming chat, MCP tools, and an offline evaluation runner.

## Build and run

Use Java 21 and Maven 3.9.x. On Windows PowerShell:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21.0.10'
$env:Path = "$env:JAVA_HOME\bin;D:\apache-maven-3.9.16-bin\apache-maven-3.9.16\bin;$env:Path"
mvn -B -ntp -o -s .mvn/settings-central.xml test
mvn -B -ntp -o -s .mvn/settings-central.xml package -DskipTests
java -jar target/rag-workbench-java-0.1.0-SNAPSHOT.jar
```

The app listens at `http://127.0.0.1:8080` by default. `GET /api/health` reports `ready` in mock mode, with five simulated probes and zero indexed chunks. Actuator serves `/actuator/health`, `/actuator/metrics`, and `/actuator/prometheus`.

## Configuration

- **Mock** is the default and uses in-memory infrastructure and deterministic providers. The Spring Boot import filter keeps live infrastructure and model auto-configuration out of the mock context. The MCP server is enabled in both modes.
- **Live** enables the configured infrastructure and providers. Set `RAG_MODE=live` and supply the environment or local YAML values described below.
- Use [.env.example](.env.example) as a reference for shell environment variables. To use a local YAML override, copy [application-local.yml.example](src/main/resources/application-local.yml.example) to the repository root as `application-local.yml` and set `SPRING_PROFILES_ACTIVE=local`. Keep credentials in the ignored override or environment. Blank LLM, embedding, and rerank overrides use the DashScope settings. Blank G1 thresholds use the mode's calibration.

## Integration

- Connect an MCP client to `http://127.0.0.1:8080/mcp` or launch the [stdio script](scripts/serve-mcp-stdio.ps1). Add `--rag.seed-demo=true` when starting the server to load the demo corpus.
- Run the four-question mock evaluation with `./scripts/run-eval.ps1 -SeedDemo`. The D1 run uses the 48-question JSONL from the TypeScript checkout and writes a local report.
- Run `node scripts/proxy-frontend.mjs` alongside the backend and the existing Next.js server, then open `http://127.0.0.1:3001`.

See the [Phase 4 integration guide](docs/phase4-integration.md) for setup, protocol requests, evaluation options, and the Nginx template.

## Layout

- `contract` defines JSON and SSE payloads, including optional fields and fields that can explicitly contain JSON null.
- `config` binds and validates `rag.*` settings and controls auto-configuration by mode.
- `mcp` and `eval` provide the MCP tools and transports, B0–B5 ablations, and report generation.
- [RocketMQ Compose](deploy/docker-compose.rocketmq.yml) adds a development NameServer and broker on loopback. The broker advertises the Windows host address, and the two memory limits sum to 1,152 MiB. Check the Compose configuration without a Docker engine with `docker compose -f deploy/docker-compose.rocketmq.yml config --quiet`.
