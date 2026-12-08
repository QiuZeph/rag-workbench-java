param(
    [string]$JarPath = (Join-Path $PSScriptRoot '../target/rag-workbench-java-0.1.0-SNAPSHOT.jar'),
    [switch]$SeedDemo
)

$ErrorActionPreference = 'Stop'
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { 'java' }
$jar = (Resolve-Path -LiteralPath $JarPath).Path
$javaArgs = @('-jar', $jar, '--spring.profiles.include=mcp-stdio')
if ($SeedDemo) { $javaArgs += '--rag.seed-demo=true' }

& $java @javaArgs
exit $LASTEXITCODE
