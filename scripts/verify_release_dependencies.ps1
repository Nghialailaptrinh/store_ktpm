param([switch]$Offline)
$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$mvnw = if ($env:OS -eq "Windows_NT") { Join-Path $repoRoot "mvnw.cmd" } else { Join-Path $repoRoot "mvnw" }

$run = "store-it-" + [guid]::NewGuid().ToString("N").Substring(0, 10)
$created = @()

function Start-TestContainer([string[]]$Options) {
    $id = docker run -d @Options
    if ($LASTEXITCODE -ne 0) { throw "Docker could not start test container" }
    return $id.Trim()
}

function Published-Port([string]$id, [int]$port) {
    $binding = docker port $id "$port/tcp"
    if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($binding)) {
        throw "Missing published port $port"
    }
    $firstLine = ($binding -split "\r?\n")[0].Trim()
    return $firstLine.Split(":")[-1]
}

function Wait-ContainerHealthy([string]$id, [string]$label, [int]$timeoutSec = 120) {
    $deadline = (Get-Date).AddSeconds($timeoutSec)
    do {
        $status = (docker inspect --format "{{.State.Health.Status}}" $id 2>$null)
        if ($status -eq "healthy") { return }
        if ((Get-Date) -gt $deadline) { throw "$label failed container health check (last status: $status)" }
        Start-Sleep -Seconds 2
    } while ($true)
}

function Get-FreeLoopbackPort {
    $listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, 0)
    $listener.Start()
    try {
        return ([System.Net.IPEndPoint]$listener.LocalEndpoint).Port
    } finally {
        $listener.Stop()
    }
}

$dbPort = Get-FreeLoopbackPort
$rabbitPort = Get-FreeLoopbackPort
while ($rabbitPort -eq $dbPort) { $rabbitPort = Get-FreeLoopbackPort }
$s3Port = Get-FreeLoopbackPort
while ($s3Port -eq $dbPort -or $s3Port -eq $rabbitPort) { $s3Port = Get-FreeLoopbackPort }

$env:MYSQL_PASSWORD = [guid]::NewGuid().ToString("N")
$env:MYSQL_ROOT_PASSWORD = [guid]::NewGuid().ToString("N")
$env:DB_USERNAME = "audit"
$env:DB_PASSWORD = $env:MYSQL_PASSWORD
$env:MYSQL_PWD = $env:MYSQL_PASSWORD
$env:RABBITMQ_DEFAULT_PASS = [guid]::NewGuid().ToString("N")
$env:RABBIT_IT_PASS = $env:RABBITMQ_DEFAULT_PASS
$env:MINIO_ROOT_PASSWORD = [guid]::NewGuid().ToString("N")
$env:S3_IT_SECRET_KEY = $env:MINIO_ROOT_PASSWORD
$env:JWT_SECRET = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes([guid]::NewGuid().ToString("N") + [guid]::NewGuid().ToString("N")))

try {
    $db = Start-TestContainer @(
        "--name", "$run-db",
        "--health-cmd", "mysqladmin ping -h127.0.0.1 --silent",
        "--health-interval", "2s",
        "--health-timeout", "3s",
        "-p", "127.0.0.1:${dbPort}:3306",
        "-e", "MYSQL_PASSWORD",
        "-e", "MYSQL_ROOT_PASSWORD",
        "-e", "MYSQL_DATABASE=audit",
        "-e", "MYSQL_USER=audit",
        "mysql:8.4"
    )
    $created += $db

    $rabbit = Start-TestContainer @(
        "--name", "$run-rabbit",
        "--health-cmd", "rabbitmq-diagnostics -q ping",
        "--health-interval", "3s",
        "--health-timeout", "5s",
        "-p", "127.0.0.1:${rabbitPort}:5672",
        "-e", "RABBITMQ_DEFAULT_USER=audit",
        "-e", "RABBITMQ_DEFAULT_PASS",
        "rabbitmq:4-management"
    )
    $created += $rabbit

    $storage = Start-TestContainer @(
        "--name", "$run-s3",
        "-p", "127.0.0.1:${s3Port}:9000",
        "-e", "MINIO_ROOT_USER=audit",
        "-e", "MINIO_ROOT_PASSWORD",
        "pgsty/silo:RELEASE.2026-11-12T00-00-00Z",
        "server", "/data"
    )
    $created += $storage

    $s3Endpoint = "http://127.0.0.1:$s3Port"
    $env:DB_URL = "jdbc:mysql://127.0.0.1:$dbPort/audit?allowPublicKeyRetrieval=true&useSSL=false"

    Wait-ContainerHealthy $db "MySQL 8.4" 120
    $sqlDeadline = (Get-Date).AddSeconds(90)
    do {
        $prevEap = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        docker exec -e MYSQL_PWD $db mysql --protocol=tcp "-h127.0.0.1" -uaudit "-eSELECT 1;" audit *> $null
        $probeRc = $LASTEXITCODE
        $ErrorActionPreference = $prevEap
        if ($probeRc -eq 0) { break }
        if ((Get-Date) -gt $sqlDeadline) { throw "MySQL schema/user readiness probe failed" }
        Start-Sleep -Seconds 2
    } while ($true)

    Wait-ContainerHealthy $rabbit "RabbitMQ 4" 120

    $s3Deadline = (Get-Date).AddSeconds(60)
    do {
        try {
            $resp = Invoke-WebRequest -UseBasicParsing -Uri "$s3Endpoint/minio/health/live" -TimeoutSec 3
            if ($resp.StatusCode -eq 200) { break }
        } catch {
        }
        if ((Get-Date) -gt $s3Deadline) { throw "S3-compatible object storage failed readiness check" }
        Start-Sleep -Seconds 1
    } while ($true)

    Remove-Item -Recurse -Force (Join-Path $repoRoot "target\maven-status") -ErrorAction SilentlyContinue

    # Secrets are passed via environment variables (DB_PASSWORD, RABBIT_IT_PASS, S3_IT_SECRET_KEY),
    # never on the JVM command line where test XML reports or logs could capture them.
    $options = @("-B", "--no-transfer-progress")
    if ($Offline) {
        $m2Repo = if ($env:USERPROFILE) { "$env:USERPROFILE/.m2/repository" } else { "$HOME/.m2/repository" }
        $options += @("-o", "-Dmaven.repo.local=$m2Repo")
    }
    $options += @(
        "-Dmysql.it.enabled=true",
        "-Drabbit.it.enabled=true",
        "-Drabbit.jobs.it.enabled=true",
        "-Drabbit.it.port=$rabbitPort",
        "-Drabbit.it.container=$run-rabbit",
        "-Drabbit.it.user=audit",
        "-Ds3.it.enabled=true",
        "-Ds3.it.endpoint=$s3Endpoint",
        "-Ds3.it.accessKey=audit"
    )

    Push-Location $repoRoot
    try {
        $ErrorActionPreference = "Continue"
        & $mvnw @options verify
        $mvnExit = $LASTEXITCODE
        $ErrorActionPreference = "Stop"
        if ($mvnExit -ne 0) { throw "Maven verify failed with exit code $mvnExit" }
    } finally {
        Pop-Location
    }
} finally {
    foreach ($id in $created) {
        docker rm -f -v $id *> $null
    }
}
