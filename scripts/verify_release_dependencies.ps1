param([switch]$Offline)
$ErrorActionPreference = "Stop"
$run = "store-it-" + [guid]::NewGuid().ToString("N").Substring(0, 10)
$created = @()
function Start-TestContainer([string[]]$Options) {
    $id = docker run -d @Options
    if ($LASTEXITCODE -ne 0) { throw "Docker could not start test container" }
    return $id
}
function Published-Port($id, $port) {
    $binding = docker port $id "$port/tcp"
    if ($LASTEXITCODE -ne 0) { throw "Missing published port $port" }
    return $binding.Split(":")[-1]
}
$env:MYSQL_PASSWORD = [guid]::NewGuid().ToString("N")
$env:MYSQL_ROOT_PASSWORD = [guid]::NewGuid().ToString("N")
$env:DB_USERNAME = "audit"
$env:DB_PASSWORD = $env:MYSQL_PASSWORD
$env:RABBITMQ_DEFAULT_PASS = [guid]::NewGuid().ToString("N")
$env:MINIO_ROOT_PASSWORD = [guid]::NewGuid().ToString("N")
$env:JWT_SECRET = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes([guid]::NewGuid().ToString("N") + [guid]::NewGuid().ToString("N")))
try {
    $db = Start-TestContainer @("--name", "$run-db", "--health-cmd", "mysqladmin ping -h127.0.0.1 --silent", "--health-interval", "2s", "--health-timeout", "3s", "-p", "127.0.0.1::3306", "-e", "MYSQL_PASSWORD", "-e", "MYSQL_ROOT_PASSWORD", "-e", "MYSQL_DATABASE=audit", "-e", "MYSQL_USER=audit", "mysql:8.4")
    $created += $db
    $rabbit = Start-TestContainer @("--name", "$run-rabbit", "-p", "127.0.0.1:25679:5672", "-e", "RABBITMQ_DEFAULT_USER=audit", "-e", "RABBITMQ_DEFAULT_PASS", "rabbitmq:4-management")
    $created += $rabbit
    $storage = Start-TestContainer @("--name", "$run-s3", "-p", "127.0.0.1::9000", "-e", "MINIO_ROOT_USER=audit", "-e", "MINIO_ROOT_PASSWORD", "pgsty/silo:RELEASE.2026-11-12T00-00-00Z", "server", "/data")
    $created += $storage
    $env:DB_URL = "jdbc:mysql://127.0.0.1:$(Published-Port $db 3306)/audit?allowPublicKeyRetrieval=true&useSSL=false"
    $deadline = (Get-Date).AddSeconds(120)
    do {
        if ((docker inspect --format "{{.State.Health.Status}}" $db) -eq "healthy") { break }
        if ((Get-Date) -gt $deadline) { throw "MySQL failed readiness check" }
        Start-Sleep 2
    } while ($true)
    $options = @("-B", "--no-transfer-progress")
    if ($Offline) { $options += @("-o", "-Dmaven.repo.local=$env:USERPROFILE/.m2/repository") }
    $options += @("-Dmysql.it.enabled=true", "-Drabbit.it.enabled=true", "-Drabbit.jobs.it.enabled=true", "-Drabbit.it.port=$(Published-Port $rabbit 5672)", "-Drabbit.it.container=$run-rabbit", "-Drabbit.it.user=audit", "-Drabbit.it.pass=$env:RABBITMQ_DEFAULT_PASS", "-Ds3.it.enabled=true", "-Ds3.it.endpoint=http://127.0.0.1:$(Published-Port $storage 9000)", "-Ds3.it.accessKey=audit", "-Ds3.it.secretKey=$env:MINIO_ROOT_PASSWORD")
    $ErrorActionPreference = "Continue"
    & mvn @options verify
    $ErrorActionPreference = "Stop"
    if ($LASTEXITCODE -ne 0) { throw "Maven verify failed" }
} finally {
    foreach ($id in $created) { docker rm -f -v $id | Out-Null }
}
