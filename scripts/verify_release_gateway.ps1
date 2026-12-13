param([switch]$LocalImages)
$ErrorActionPreference = "Stop"
$run = "store-accept-" + [guid]::NewGuid().ToString("N").Substring(0, 10)
$env:E2E_DOCKER_PROJECT = $run
$env:APP_BUILD_STAGE = "prebuilt-jar"
$env:MYSQL_USER = "accept"
$env:MYSQL_PASSWORD = [guid]::NewGuid().ToString("N")
$env:MYSQL_ROOT_PASSWORD = [guid]::NewGuid().ToString("N")
$env:MYSQL_PWD = $env:MYSQL_PASSWORD
$env:JWT_SECRET = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes([guid]::NewGuid().ToString("N") + [guid]::NewGuid().ToString("N")))
$env:BOOTSTRAP_ADMIN_EMAIL = "accept@example.test"
$env:BOOTSTRAP_ADMIN_PASSWORD = "Adm9!" + [guid]::NewGuid().ToString("N")
$env:OBJECT_STORAGE_SECRET_KEY = [guid]::NewGuid().ToString("N")
$env:OBJECT_STORAGE_ACCESS_KEY = "accept"
$env:RABBITMQ_PASSWORD = [guid]::NewGuid().ToString("N")
$env:GATEWAY_HOST_PORT = "25080"
$env:STORAGE_HOST_PORT = "25090"
$env:EDGE_SUBNET = "172.29.237.0/28"
$env:GATEKEEPER_IPV4 = "172.29.237.10"
$env:E2E_BASE_URL = "http://127.0.0.1:25080"
$env:E2E_API_URL = $env:E2E_BASE_URL
$env:CORS_ALLOWED_ORIGINS = $env:E2E_BASE_URL
$env:OBJECT_STORAGE_PUBLIC_ENDPOINT = "http://127.0.0.1:25090"
$env:SIMULATOR_FAULT_CONTROL_ENABLED = "true"
$env:SIMULATOR_CONTROL_TOKEN = [guid]::NewGuid().ToString("N")
$env:E2E_SIMULATOR_TOKEN = $env:SIMULATOR_CONTROL_TOKEN
$env:E2E_ADMIN_EMAIL = $env:BOOTSTRAP_ADMIN_EMAIL
$env:E2E_ADMIN_PASSWORD = $env:BOOTSTRAP_ADMIN_PASSWORD
$env:E2E_PHASE3_FULL = "true"
$stack = @("compose", "-p", $run, "-f", "compose.yaml", "-f", "compose.async.yaml", "-f", "compose.storage.yaml", "-f", "compose.workers.yaml", "-f", "compose.integration.yaml")
$build = "--build"
if ($LocalImages) {
    $env:PLAYWRIGHT_CHANNEL = "msedge"
    $ErrorActionPreference = "Continue"
    docker build -t store-audit-inventory-ui:local ./frontend
    if ($LASTEXITCODE) { throw "Frontend build failed" }
    $stack += @("-f", "scripts/compose.acceptance-local.yaml")
    $build = "--no-build"
}
try {
    $ErrorActionPreference = "Continue"
    docker @stack up $build -d --wait --wait-timeout 300
    if ($LASTEXITCODE) { throw "Gateway stack failed to start" }
    $second = docker @stack run --no-deps -d --name "$run-second" -p 127.0.0.1::8080 -e APP_INSTANCE_ID=second api
    if ($LASTEXITCODE) { throw "Second API failed to start" }
    $port = (docker port "$run-second" 8080/tcp).Split(":")[-1]
    $env:E2E_SECOND_API = "http://127.0.0.1:" + $port
    $deadline = (Get-Date).AddSeconds(120)
    do {
        if ((docker inspect --format "{{.State.Health.Status}}" "$run-second") -eq "healthy") { break }
        if ((Get-Date) -gt $deadline) { throw "Second API is unavailable" }
        Start-Sleep 2
    } while ($true)
    $env:E2E_MYSQL_CONTAINER = docker @stack ps -q mysql
    $env:E2E_PROVIDER_CONTAINER = docker @stack ps -q provider-simulator
    node scripts/verify_two_instance_payment.mjs
    if ($LASTEXITCODE) { throw "Payment acceptance failed" }
    npm --prefix frontend run test:e2e
    if ($LASTEXITCODE) { throw "Full browser suite failed" }
} finally {
    if ($second) { docker rm -f "$run-second" | Out-Null }
    docker @stack down --volumes
}
