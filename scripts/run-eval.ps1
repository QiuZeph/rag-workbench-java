param(
    [string]$DatasetId,
    [string]$DatasetPath,
    [string[]]$Groups,
    [switch]$Judge,
    [switch]$SeedDemo,
    [string]$OutputPath,
    [string]$JarPath = (Join-Path $PSScriptRoot '../target/rag-workbench-java-0.1.0-SNAPSHOT.jar')
)

$ErrorActionPreference = 'Stop'
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { 'java' }
$jar = (Resolve-Path -LiteralPath $JarPath).Path
$javaArgs = @('-jar', $jar, '--rag.eval.run-on-startup=true')
if ($DatasetId) { $javaArgs += "--rag.eval.dataset-id=$DatasetId" }
if ($DatasetPath) { $javaArgs += "--rag.eval.dataset-path=$DatasetPath" }
if ($Groups) { $javaArgs += "--rag.eval.groups=$($Groups -join ',')" }
if ($Judge) { $javaArgs += '--rag.eval.enable-judge-sample=true' }
if ($SeedDemo) { $javaArgs += '--rag.seed-demo=true' }
if ($OutputPath) { $javaArgs += "--rag.eval.output-path=$OutputPath" }

& $java @javaArgs
exit $LASTEXITCODE
