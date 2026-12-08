# RAG Workbench Java

Independent Java 21 backend for the RAG Workbench TypeScript contract. Phase 0 includes the Spring Boot application, typed settings, wire DTOs, error responses, mock health endpoints, and RocketMQ Compose configuration.

## Build and run

Use Java 21 and Maven 3.9.x. On Windows PowerShell:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21.0.10'
$env:Path = "$env:JAVA_HOME\bin;D:\apache-maven-3.9.16-bin\apache-maven-3.9.16\bin;$env:Path"
mvn test-compile
mvn test
mvn spring-boot:run
```

The app listens at `http://127.0.0.1:8080` by default. `GET /api/health` reports `ready` in mock mode, with five simulated probes and zero indexed chunks. Actuator serves `/actuator/health`, `/actuator/metrics`, and `/actuator/prometheus`.

## Configuration

- **Mock** is the default and uses no Docker services or model credentials. A Spring Boot import filter keyed to `rag.mode` keeps JDBC, Redis/Redisson, Elasticsearch, RocketMQ, and Spring AI auto-configuration out of the mock context. Actuator reports the health contributors actually present.
- **Live** restores the infrastructure auto-configuration path. Phase 0 reports `degraded` for live API health until the live probes and integrations are implemented. AI model and MCP server auto-configuration default to disabled until their implementation phases opt in.
- Use [.env.example](.env.example) as a reference for shell environment variables. To use a local YAML override, copy [application-local.yml.example](src/main/resources/application-local.yml.example) to the repository root as `application-local.yml` and set `SPRING_PROFILES_ACTIVE=local`. Keep credentials in the ignored override or environment. Blank LLM, embedding, and rerank overrides use the DashScope settings. Blank G1 thresholds use the mode's calibration.

## Layout

- `contract` defines JSON and SSE payloads, including optional fields and fields that can explicitly contain JSON null.
- `config` binds and validates `rag.*` settings and controls auto-configuration by mode.
- `health` and `error` provide the Phase 0 REST endpoint and shared error handling.
- [RocketMQ Compose](deploy/docker-compose.rocketmq.yml) adds a development NameServer and broker on loopback. The broker advertises the Windows host address, and the two memory limits sum to 1,152 MiB. Check the Compose configuration without a Docker engine with `docker compose -f deploy/docker-compose.rocketmq.yml config --quiet`.
