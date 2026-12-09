# Phase 4 integration

Run commands from the Java repository root with Java 21 and Maven 3.9.x on `PATH`. With dependencies in the Maven cache, build and test offline.

```powershell
mvn -B -ntp -o -s .mvn/settings-central.xml test
mvn -B -ntp -o -s .mvn/settings-central.xml package -DskipTests
```

If your cached packaging plugins are in a project-local Maven repository, add `-Dmaven.repo.local=target/maven-repository` to the package command.

## MCP over Streamable HTTP

Start the Java backend with the optional demo corpus to try the tools against two indexed documents.

```powershell
java -jar target/rag-workbench-java-0.1.0-SNAPSHOT.jar --rag.seed-demo=true
```

Use `http://127.0.0.1:8080/mcp` as the client URL. The server accepts MCP `2025-03-26` and `2024-11-05`. Send the returned `Mcp-Session-Id` header on every request after `initialize`. Send `notifications/initialized` with that header before listing or calling tools. `DELETE /mcp` ends the session and cancels its active calls. `GET /mcp` returns `405`. An explicit `Accept: text/event-stream` requests an SSE response when `application/json` is absent from `Accept`.

MCP HTTP requests require a loopback `Host` of `127.0.0.1`, `localhost`, or `[::1]`, with an optional port. When a client sends `Origin`, it must be an HTTP or HTTPS origin on one of those hosts. POST requests require `Content-Type: application/json`. Streamable HTTP defaults to a 1 MiB body limit, 20 items per batch, 16 concurrent tool calls, and a 30-second deadline. Configure these under `rag.mcp.http`.

```powershell
$uri = 'http://127.0.0.1:8080/mcp'
$initialize = @{
    jsonrpc = '2.0'
    id = 1
    method = 'initialize'
    params = @{ protocolVersion = '2025-03-26'; capabilities = @{}; clientInfo = @{ name = 'local'; version = '1.0' } }
} | ConvertTo-Json -Depth 5
$handshake = Invoke-WebRequest -UseBasicParsing -Uri $uri -Method Post -ContentType 'application/json' -Body $initialize
$session = [string]($handshake.Headers['Mcp-Session-Id'] | Select-Object -First 1)
$headers = @{ 'Mcp-Session-Id' = $session }
$options = @{ Uri = $uri; Method = 'Post'; Headers = $headers; ContentType = 'application/json' }
Invoke-WebRequest @options -UseBasicParsing -Body '{"jsonrpc":"2.0","method":"notifications/initialized"}' | Out-Null
Invoke-RestMethod @options -Body '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
```

The tools are `search_knowledge_base`, `list_documents`, and `ask_knowledge_base`. Each response provides JSON in `content[0].text` and its parsed object in `structuredContent`. The tools accept caller-supplied `accessRole` and `department`. The role `admin` or an omitted role skips role filtering. Caller-supplied roles operate independently of enterprise SSO or IdP authentication.

Spring AI also exposes the legacy SSE transport at `/sse` with `/mcp/message` as the message endpoint.

## MCP over stdio

Launch the PowerShell helper from the Java repository root. Use `-SeedDemo` to load the sample corpus.

```powershell
./scripts/serve-mcp-stdio.ps1 -SeedDemo
```

For a client that takes a command and argument list, use `java` as the command and the following arguments. Supply an absolute JAR path if the client's working directory differs from this repository.

```json
["-jar", "target/rag-workbench-java-0.1.0-SNAPSHOT.jar", "--spring.profiles.include=mcp-stdio", "--rag.seed-demo=true"]
```

The server uses UTF-8 JSON-RPC lines on stdin and stdout, sends logs to stderr, and closes when the client closes stdin. Select stdio with `--spring.ai.mcp.server.stdio=true`, `SPRING_AI_MCP_SERVER_STDIO=true`, an external Spring config file, or a profile group that includes `mcp-stdio`.

## D1 offline evaluation

The built-in `mock` dataset has four demo questions. The D1 dataset has 48 questions, including 40 answerable and 8 unanswerable cases. Point the CLI at the JSONL file in the sibling TypeScript checkout.

```powershell
$dataset = Resolve-Path -LiteralPath '../rag-workbench/eval/dataset-u1.jsonl'
./scripts/run-eval.ps1 -DatasetId dataset-u1 -DatasetPath $dataset.Path -SeedDemo
```

By default the runner emits B0–B5 and writes `eval/report-<id>.json`. Use `-Groups B2,B5` to select groups, `-Judge` for the optional generation and scoring sample, and `-OutputPath` for an explicit report file. B0 is computed for the delta even when the report only shows selected groups. The CLI exits after printing a JSON summary with the report path, question counts, recall, refusal rates, and p50 latency.

The mock run exercises all 48 questions against the demo corpus. The D1 gold chunk IDs refer to the D1 corpus. Use the corresponding indexed corpus to measure D1 retrieval quality.

To run through HTTP, configure `rag.eval.dataset-dir` or `rag.eval.dataset-path` at backend startup. With `dataset-dir`, the runner looks for `<datasetId>.jsonl`. A configured `dataset-path` takes precedence. Submit a job and retrieve its report using the returned ID.

```powershell
$api = 'http://127.0.0.1:8080/api/eval'
$request = '{"datasetId":"dataset-u1","groups":["B0","B5"],"enableJudgeSample":false}'
$job = Invoke-RestMethod -Uri "$api/run" -Method Post -ContentType 'application/json' -Body $request
Invoke-RestMethod -Uri "$api/reports/$($job.evalJobId)"
Invoke-RestMethod -Uri "$api/reports"
```

The run endpoint returns `202`. A report that is still pending returns `404`. Completed jobs return the report and failed jobs return their recorded error. The runner serializes jobs and applies the `MAX_EVAL_LLM_CALLS` and `MAX_EVAL_RERANK_CALLS` budgets. If a budget runs out after a selected group completes, the report and CLI summary flag the partial result and identify the interrupted group and question.

## Existing Next.js frontend

Start the existing Next.js development server on `127.0.0.1:3000` with `pnpm dev --hostname 127.0.0.1 --port 3000` from the frontend checkout. Start the Java backend on `127.0.0.1:8080`. In the Java checkout, run the proxy and open `http://127.0.0.1:3001`.

```powershell
node scripts/proxy-frontend.mjs
```

The proxy sends `/api`, `/api/*`, `/mcp`, `/actuator`, and `/actuator/*` to Java. The Next.js server serves the UI, static assets, and HMR WebSocket through the same browser origin. Streaming chat, multipart uploads, and PDF byte-range requests pass through the proxy. Override defaults with `PROXY_HOST`, `PROXY_PORT`, `BACKEND_URL`, and `FRONTEND_URL`. The body limit defaults to 65 MiB and can be set in bytes with `PROXY_MAX_BODY_BYTES`. The [Nginx template](../deploy/nginx-frontend-proxy.conf) provides equivalent routing.

For a UI smoke check, open the document list and review workspace, select a PDF citation to check highlighting, inspect the retrieval debug panel, and send a chat prompt to check streamed tokens.
