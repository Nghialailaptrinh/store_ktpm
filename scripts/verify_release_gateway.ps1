param([switch]$LocalImages)
$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$isWinHost = ($IsWindows -eq $true) -or ($env:OS -eq "Windows_NT")

function Get-FreeLoopbackPort {
    $listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, 0)
    $listener.Start()
    try {
        return ([System.Net.IPEndPoint]$listener.LocalEndpoint).Port
    } finally {
        $listener.Stop()
    }
}

$gwPort = Get-FreeLoopbackPort
$s3Port = Get-FreeLoopbackPort
while ($s3Port -eq $gwPort) {
    $s3Port = Get-FreeLoopbackPort
}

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
$env:GATEWAY_HOST_PORT = "$gwPort"
$env:STORAGE_HOST_PORT = "$s3Port"
$env:EDGE_SUBNET = "172.29.237.0/28"
$env:GATEKEEPER_IPV4 = "172.29.237.10"
$env:E2E_BASE_URL = "http://127.0.0.1:$gwPort"
$env:E2E_API_URL = $env:E2E_BASE_URL
$env:CORS_ALLOWED_ORIGINS = $env:E2E_BASE_URL
$env:OBJECT_STORAGE_PUBLIC_ENDPOINT = "http://127.0.0.1:$s3Port"
$env:SIMULATOR_FAULT_CONTROL_ENABLED = "true"
$env:SIMULATOR_CONTROL_TOKEN = [guid]::NewGuid().ToString("N")
$env:E2E_SIMULATOR_TOKEN = $env:SIMULATOR_CONTROL_TOKEN
$env:E2E_ADMIN_EMAIL = $env:BOOTSTRAP_ADMIN_EMAIL
$env:E2E_ADMIN_PASSWORD = $env:BOOTSTRAP_ADMIN_PASSWORD
$env:E2E_PHASE3_FULL = "true"

$stack = @(
    "compose", "-p", $run,
    "-f", "compose.yaml",
    "-f", "compose.async.yaml",
    "-f", "compose.storage.yaml",
    "-f", "compose.workers.yaml",
    "-f", "compose.integration.yaml"
)
$build = "--build"

Push-Location $repoRoot
try {
    if ($LocalImages) {
        if ($isWinHost -and -not $env:PLAYWRIGHT_CHANNEL) {
            $env:PLAYWRIGHT_CHANNEL = "msedge"
        }
        $mavenStatusDir = Join-Path (Join-Path $repoRoot "target") "maven-status"
        Remove-Item -Recurse -Force $mavenStatusDir -ErrorAction SilentlyContinue
        $m2Repo = if ($env:USERPROFILE) { "$env:USERPROFILE/.m2/repository" } else { "$HOME/.m2/repository" }
        $pkgOptions = @("-B", "--no-transfer-progress", "-o", "-Dmaven.repo.local=$m2Repo", "-DskipTests", "package")

        $prevEap = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        $global:LASTEXITCODE = $null
        if ($isWinHost) {
            & (Join-Path $repoRoot "mvnw.cmd") @pkgOptions
        } else {
            & bash (Join-Path $repoRoot "mvnw") @pkgOptions
        }
        $pkgExit = $LASTEXITCODE
        if ($null -eq $pkgExit -or $pkgExit -ne 0) {
            $ErrorActionPreference = $prevEap
            throw "Backend JAR build failed with exit code $pkgExit"
        }

        docker image inspect single-store-team-api:latest *> $null
        if ($LASTEXITCODE -ne 0) {
            docker build --build-arg APP_BUILD_STAGE=prebuilt-jar -t single-store-team-api:latest .
            if ($null -eq $LASTEXITCODE -or $LASTEXITCODE -ne 0) { throw "Base API image build failed" }
        }
        docker image inspect store-p3-e2e-accept-provider-simulator:latest *> $null
        if ($LASTEXITCODE -ne 0) {
            docker build -t store-p3-e2e-accept-provider-simulator:latest ./deploy/simulator
            if ($null -eq $LASTEXITCODE -or $LASTEXITCODE -ne 0) { throw "Provider simulator image build failed" }
        }
        docker build -t store-audit-inventory-ui:local ./frontend
        if ($null -eq $LASTEXITCODE -or $LASTEXITCODE -ne 0) { throw "Frontend build failed" }
        $ErrorActionPreference = $prevEap

        $stack += @("-f", "scripts/compose.acceptance-local.yaml")
        $build = "--no-build"
    } else {
        $targetDir = Join-Path $repoRoot "target"
        $prebuiltJars = @(
            Get-ChildItem -Path $targetDir -Filter "single-store-service-*.jar" -File -ErrorAction SilentlyContinue |
                Where-Object { -not $_.Name.EndsWith(".original") }
        )
        if ($prebuiltJars.Count -ne 1 -or $prebuiltJars[0].Length -lt 10MB) {
            throw "Missing valid prebuilt Spring Boot JAR in $targetDir (found $($prebuiltJars.Count)); build or download release-jar artifact first"
        }
    }

    $second = $null
    try {
        $ErrorActionPreference = "Continue"
        $global:LASTEXITCODE = $null
        docker @stack up $build -d --wait --wait-timeout 300
        if ($null -eq $LASTEXITCODE -or $LASTEXITCODE -ne 0) { throw "Gateway stack failed to start" }

        $global:LASTEXITCODE = $null
        $second = docker @stack run --no-deps -d --name "$run-second" -p 127.0.0.1::8080 -e APP_INSTANCE_ID=second api
        if ($null -eq $LASTEXITCODE -or $LASTEXITCODE -ne 0) { throw "Second API failed to start" }

        $port = ((docker port "$run-second" 8080/tcp) -split "\r?\n")[0].Trim().Split(":")[-1]
        $env:E2E_SECOND_API = "http://127.0.0.1:" + $port
        $deadline = (Get-Date).AddSeconds(120)
        do {
            if ((docker inspect --format "{{.State.Health.Status}}" "$run-second") -eq "healthy") { break }
            if ((Get-Date) -gt $deadline) { throw "Second API is unavailable" }
            Start-Sleep -Seconds 2
        } while ($true)

        $env:E2E_MYSQL_CONTAINER = (docker @stack ps -q mysql).Trim()
        $env:E2E_PROVIDER_CONTAINER = (docker @stack ps -q provider-simulator).Trim()

        $global:LASTEXITCODE = $null
        node scripts/verify_two_instance_payment.mjs
        if ($null -eq $LASTEXITCODE -or $LASTEXITCODE -ne 0) { throw "Payment acceptance failed" }

        $global:LASTEXITCODE = $null
        npm --prefix frontend run test:e2e
        if ($null -eq $LASTEXITCODE -or $LASTEXITCODE -ne 0) { throw "Full browser suite failed" }
    } catch {
        docker @stack ps -a
        docker @stack logs --no-color --tail=120 gatekeeper frontend api job-worker ambassador provider-simulator mysql rabbitmq object-storage
        throw
    } finally {
        if ($second) { docker rm -f "$run-second" *> $null }
        docker @stack down --volumes --remove-orphans *> $null
    }
} finally {
    Pop-Location
}
