param([switch]$Offline)
$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.IO.Compression.FileSystem

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$isWinHost = ($IsWindows -eq $true) -or ($env:OS -eq "Windows_NT")

$run = "store-it-" + [guid]::NewGuid().ToString("N").Substring(0, 10)
$created = @()

function Start-TestContainer([string[]]$Options) {
    $global:LASTEXITCODE = $null
    $id = docker run -d @Options
    if ($null -eq $LASTEXITCODE -or $LASTEXITCODE -ne 0) {
        throw "Docker could not start test container (exit code: $LASTEXITCODE)"
    }
    return $id.Trim()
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

function Assert-FreshBuildAndMandatoryTestArtifacts([string]$RootDir, [datetime]$BuildStartedUtc) {
    $targetDir = Join-Path $RootDir "target"
    if (-not (Test-Path -LiteralPath $targetDir)) {
        throw "Missing target directory after Maven clean verify: $targetDir"
    }

    # 1. Verify fresh repackaged executable Spring Boot JAR
    $jars = @(
        Get-ChildItem -Path $targetDir -Filter "single-store-service-*.jar" -File -ErrorAction SilentlyContinue |
            Where-Object { -not $_.Name.EndsWith(".original") }
    )
    if ($jars.Count -ne 1) {
        throw "Expected exactly 1 executable Spring Boot JAR in $targetDir, found $($jars.Count)"
    }
    $bootJar = $jars[0]
    if ($bootJar.LastWriteTimeUtc -lt $BuildStartedUtc) {
        throw "Spring Boot JAR $($bootJar.FullName) is stale (LastWriteTimeUtc=$($bootJar.LastWriteTimeUtc), BuildStartedUtc=$BuildStartedUtc)"
    }
    if ($bootJar.Length -lt 10MB) {
        throw "Spring Boot JAR $($bootJar.FullName) is unexpectedly small ($($bootJar.Length) bytes); expected repackaged fat JAR"
    }
    $zip = [System.IO.Compression.ZipFile]::OpenRead($bootJar.FullName)
    try {
        $hasLoader = $false
        $hasAppClasses = $false
        foreach ($entry in $zip.Entries) {
            if ($entry.FullName.StartsWith("org/springframework/boot/loader/")) { $hasLoader = $true }
            if ($entry.FullName.StartsWith("BOOT-INF/classes/vn/edu/sales/")) { $hasAppClasses = $true }
            if ($hasLoader -and $hasAppClasses) { break }
        }
        if (-not ($hasLoader -and $hasAppClasses)) {
            throw "JAR $($bootJar.Name) is missing Spring Boot loader or BOOT-INF application classes"
        }
    } finally {
        $zip.Dispose()
    }

    # 2. Verify Surefire reports exist, are fresh, and contain 0 failures/errors
    $surefireDir = Join-Path $targetDir "surefire-reports"
    $surefireXmls = @(Get-ChildItem -Path $surefireDir -Filter "TEST-*.xml" -File -ErrorAction SilentlyContinue)
    $surefireTxts = @(Get-ChildItem -Path $surefireDir -Filter "*.txt" -File -ErrorAction SilentlyContinue)
    if ($surefireXmls.Count -eq 0 -or $surefireTxts.Count -eq 0) {
        throw "Missing Surefire test reports in $surefireDir (xml=$($surefireXmls.Count), txt=$($surefireTxts.Count))"
    }
    $surefireTotal = 0
    foreach ($xmlFile in $surefireXmls) {
        if ($xmlFile.LastWriteTimeUtc -lt $BuildStartedUtc) {
            throw "Stale Surefire report detected: $($xmlFile.FullName)"
        }
        [xml]$doc = Get-Content -LiteralPath $xmlFile.FullName -Raw
        $ts = $doc.testsuite
        $surefireTotal += [int]$ts.tests
        if ([int]$ts.failures -gt 0 -or [int]$ts.errors -gt 0) {
            throw "Surefire failures/errors recorded in $($xmlFile.Name)"
        }
    }
    if ($surefireTotal -le 0) {
        throw "Surefire executed 0 unit tests"
    }

    # 3. Verify Failsafe reports exist, are fresh, and contain 0 failures/errors
    $failsafeDir = Join-Path $targetDir "failsafe-reports"
    $failsafeSummary = Join-Path $failsafeDir "failsafe-summary.xml"
    $failsafeXmls = @(Get-ChildItem -Path $failsafeDir -Filter "TEST-*.xml" -File -ErrorAction SilentlyContinue)
    $failsafeTxts = @(Get-ChildItem -Path $failsafeDir -Filter "*.txt" -File -ErrorAction SilentlyContinue)
    if (-not (Test-Path -LiteralPath $failsafeSummary) -or $failsafeXmls.Count -eq 0 -or $failsafeTxts.Count -eq 0) {
        throw "Missing Failsafe integration reports in $failsafeDir (summary=$(Test-Path -LiteralPath $failsafeSummary), xml=$($failsafeXmls.Count), txt=$($failsafeTxts.Count))"
    }
    $failsafeTotal = 0
    foreach ($xmlFile in $failsafeXmls) {
        if ($xmlFile.LastWriteTimeUtc -lt $BuildStartedUtc) {
            throw "Stale Failsafe report detected: $($xmlFile.FullName)"
        }
        [xml]$doc = Get-Content -LiteralPath $xmlFile.FullName -Raw
        $ts = $doc.testsuite
        $failsafeTotal += [int]$ts.tests
        if ([int]$ts.failures -gt 0 -or [int]$ts.errors -gt 0) {
            throw "Failsafe failures/errors recorded in $($xmlFile.Name)"
        }
    }

    # 4. Verify mandatory real-dependency & recovery integration test suites executed with 0 skipped
    $mandatorySuites = @(
        "vn.edu.sales.api.MySqlCheckoutConcurrencyIT",
        "vn.edu.sales.api.MySqlConcurrencyIT",
        "vn.edu.sales.infrastructure.persistence.MySqlBackgroundJobConcurrencyIT",
        "vn.edu.sales.api.BackgroundJobOwnershipAndFencingIT",
        "vn.edu.sales.api.DurableJobDispatchOutboxIT",
        "vn.edu.sales.infrastructure.messaging.RealRabbitMqPubSubOutboxIT",
        "vn.edu.sales.infrastructure.messaging.RealRabbitMqJobsAndPipelineIT",
        "vn.edu.sales.infrastructure.storage.RealS3ValetKeyIT",
        "vn.edu.sales.api.ExternalIntegrationResilienceApiIT",
        "vn.edu.sales.api.EmailDeliveryCrashAndRecoveryIT",
        "vn.edu.sales.api.system.ProductionProfileSecurityAndCrossPatternIT"
    )
    foreach ($suiteName in $mandatorySuites) {
        $reportPath = Join-Path $failsafeDir "TEST-$suiteName.xml"
        if (-not (Test-Path -LiteralPath $reportPath)) {
            throw "Mandatory integration test report missing: $reportPath"
        }
        [xml]$doc = Get-Content -LiteralPath $reportPath -Raw
        $ts = $doc.testsuite
        $ran = [int]$ts.tests
        $failed = [int]$ts.failures + [int]$ts.errors
        $skipped = [int]$ts.skipped
        if ($ran -lt 1) {
            throw "Mandatory integration suite $suiteName ran 0 tests"
        }
        if ($failed -ne 0) {
            throw "Mandatory integration suite $suiteName had $failed failure(s)/error(s)"
        }
        if ($skipped -ne 0) {
            throw "Mandatory integration suite $suiteName had $skipped skipped test(s); release acceptance forbids skipping mandatory ITs"
        }
    }

    $jarSizeMib = [Math]::Round($bootJar.Length / 1MB, 2)
    Write-Host "Artifact & test verification PASSED: $($bootJar.Name) ($jarSizeMib MiB), Surefire=$surefireTotal tests, Failsafe=$failsafeTotal tests, $($mandatorySuites.Count)/$($mandatorySuites.Count) mandatory IT suites ran with 0 skipped."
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
        $global:LASTEXITCODE = $null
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

    # Secrets are passed via environment variables (DB_PASSWORD, RABBIT_IT_PASS, S3_IT_SECRET_KEY),
    # never on the JVM command line where test XML reports or logs could capture them.
    $options = @("-B", "--no-transfer-progress")
    if ($Offline) {
        $m2Repo = if ($env:USERPROFILE) { "$env:USERPROFILE/.m2/repository" } else { "$HOME/.m2/repository" }
        $options += @("-o", "-Dmaven.repo.local=$m2Repo")
    } else {
        $options += @(
            "-Dmaven.artifact.threads=2",
            "-Daether.connector.http.reuseConnections=true",
            "-Daether.connector.http.retryHandler.count=8",
            "-Daether.connector.http.retryHandler.interval=4000",
            "-Daether.connector.http.retryHandler.intervalMax=180000",
            "-Daether.connector.http.retryHandler.serviceUnavailable=429,502,503,504"
        )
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

    $buildStartedUtc = (Get-Date).ToUniversalTime().AddSeconds(-2)

    Push-Location $repoRoot
    try {
        $prevEap = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        $global:LASTEXITCODE = $null
        if ($isWinHost) {
            & (Join-Path $repoRoot "mvnw.cmd") @options clean verify
        } else {
            & bash (Join-Path $repoRoot "mvnw") @options clean verify
        }
        $mvnExit = $LASTEXITCODE
        $ErrorActionPreference = $prevEap
        if ($null -eq $mvnExit -or $mvnExit -ne 0) {
            throw "Maven verify failed with exit code $mvnExit"
        }
    } finally {
        Pop-Location
    }

    Assert-FreshBuildAndMandatoryTestArtifacts -RootDir $repoRoot -BuildStartedUtc $buildStartedUtc
} finally {
    foreach ($id in $created) {
        docker rm -f -v $id *> $null
    }
}
