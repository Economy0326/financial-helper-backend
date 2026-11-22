param([switch]$FullSuite, [switch]$DepositPdf, [switch]$SixTopicPreflight, [switch]$CandidateDecision, [switch]$VerificationRecords, [switch]$VerifiedDecision, [switch]$R1BReviewerAuth, [switch]$R1BReady, [switch]$R1BReport, [switch]$R3A, [switch]$R3BScenario, [switch]$R3BScenarioReport, [switch]$R3UI, [switch]$FscPreview, [switch]$BatchReady, [switch]$DocumentReview, [switch]$BaselineWorkspace)
$ErrorActionPreference = 'Stop'
if ($env:FH_DOCUMENT_BROWSER -eq 'true' -and (-not $BatchReady -or $env:FH_R4B2_REAL_KURE -eq 'true')) {
    throw 'The document browser test requires BatchReady with synthetic KURE'
}
if (([int][bool]$FullSuite + [int][bool]$DepositPdf + [int][bool]$SixTopicPreflight + [int][bool]$CandidateDecision + [int][bool]$VerificationRecords + [int][bool]$VerifiedDecision + [int][bool]$R1BReviewerAuth + [int][bool]$R1BReady + [int][bool]$R1BReport + [int][bool]$R3A + [int][bool]$R3BScenario + [int][bool]$R3BScenarioReport + [int][bool]$R3UI + [int][bool]$FscPreview + [int][bool]$BatchReady + [int][bool]$DocumentReview + [int][bool]$BaselineWorkspace) -gt 1) {
    throw 'Choose one test mode'
}
if ($R1BReviewerAuth -or $R1BReady -or $R1BReport -or $R3A -or $R3BScenario -or $R3BScenarioReport -or $R3UI -or $FscPreview -or $BatchReady -or $DocumentReview) {
    # These modes must never inherit a running user's runtime endpoint.
    $env:KURE_RUNTIME_ENABLED = 'false'
    $env:LAW_OPEN_API_ENABLED = 'false'
}
if ($DepositPdf -and (-not $env:DEPOSIT_PDF_PREFLIGHT_PATH -or
        -not (Test-Path -LiteralPath $env:DEPOSIT_PDF_PREFLIGHT_PATH -PathType Leaf))) {
    throw 'DEPOSIT_PDF_PREFLIGHT_PATH must point to a verified local PDF'
}
$run = [guid]::NewGuid().ToString('N')
if ($BaselineWorkspace) {
    $tempDirectory = Get-Item -LiteralPath $env:TEMP -ErrorAction Stop
    for ($dir = $tempDirectory; $null -ne $dir; $dir = $dir.Parent) {
        if (($dir.Attributes -band [IO.FileAttributes]::ReparsePoint) -or
            (Test-Path -LiteralPath (Join-Path $dir.FullName '.git')) -or
            ((Test-Path -LiteralPath (Join-Path $dir.FullName 'HEAD')) -and
             (Test-Path -LiteralPath (Join-Path $dir.FullName 'objects')))) {
            throw 'Baseline TEMP must be outside Git and use an unlinked directory'
        }
    }
    $env:DOCKER_HOST = 'npipe:////./pipe/docker_engine'
    Remove-Item Env:DOCKER_CONTEXT, Env:FH_BASELINE_MODE, Env:FH_APPROVE_BASELINE_CAPTURE -ErrorAction SilentlyContinue
    $env:AI_ENABLED = 'false'
    $env:LAW_OPEN_API_ENABLED = 'false'
}
$name = 'fh-isolated-' + $run
$env:POSTGRES_DB = 'fh_test_' + $run
$env:POSTGRES_USER = 'fh_user_' + $run.Substring(0, 12)
$env:POSTGRES_PASSWORD = [guid]::NewGuid().ToString('N') + [guid]::NewGuid().ToString('N')
$id = $null
$result = 1
$kureProcess = $null
$indexRoot = $null
$kureOut = $null
$kureErr = $null
try {
    docker info --format '{{.OSType}}' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Docker Engine is unavailable' }
    docker image inspect postgres:16-alpine --format '{{.Id}}' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Local postgres:16-alpine image is unavailable; no pull was attempted' }
    $id = (docker run -d --rm --pull never --name $name --label "financial-helper.test-run=$run" `
        --tmpfs '/var/lib/postgresql/data:rw,noexec,nosuid,size=256m' -p '127.0.0.1::5432' `
        -e POSTGRES_DB -e POSTGRES_USER -e POSTGRES_PASSWORD postgres:16-alpine -c max_connections=300).Trim()
    if ($LASTEXITCODE -ne 0 -or $id -notmatch '^[a-f0-9]{64}$') { throw 'Container creation failed' }
    $container = (docker inspect $id | ConvertFrom-Json)[0]
    $binding = $container.NetworkSettings.Ports.'5432/tcp'
    if ($container.Id -ne $id -or $container.Name -ne ('/' + $name) -or
        $container.Config.Labels.'financial-helper.test-run' -ne $run -or
        $binding.Count -ne 1 -or $binding[0].HostIp -ne '127.0.0.1' -or $binding[0].HostPort -eq '15432' -or
        -not $container.HostConfig.Tmpfs.'/var/lib/postgresql/data' -or $container.Mounts.Count -ne 0) {
        throw 'Container isolation verification failed'
    }
    $env:FH_TEST_RUN_ID = $run
    $env:FH_TEST_CONTAINER_ID = $id
    $env:TEST_DB_URL = 'jdbc:postgresql://127.0.0.1:' + $binding[0].HostPort + '/' + $env:POSTGRES_DB
    $env:TEST_DB_USERNAME = $env:POSTGRES_USER
    $env:TEST_DB_PASSWORD = $env:POSTGRES_PASSWORD
    Write-Output "Synthetic test container: $id, $name, 127.0.0.1:$($binding[0].HostPort); tmpfs verified"
    $ready = $false
    for ($i = 0; $i -lt 30; $i++) {
        docker exec $id pg_isready -U $env:POSTGRES_USER -d $env:POSTGRES_DB *> $null
        if ($LASTEXITCODE -eq 0) { $ready = $true; break }
        Start-Sleep -Seconds 1
    }
    if (-not $ready) { throw 'Temporary PostgreSQL did not become ready' }
    if ($BaselineWorkspace -or $DepositPdf -or $SixTopicPreflight -or (($R3UI -or $BatchReady) -and $env:FH_R4B2_REAL_KURE -eq 'true')) {
        $indexRoot = (New-Item -ItemType Directory -Path (Join-Path $env:TEMP ('fh-isolated-kure-' + $run)) -ErrorAction Stop).FullName
        $listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, 0)
        $listener.Start()
        $kurePort = $listener.LocalEndpoint.Port
        $listener.Stop()
        $kureOut = Join-Path $indexRoot 'runtime.out'
        $kureErr = Join-Path $indexRoot 'runtime.err'
        if ($BaselineWorkspace -or (($R3UI -or $BatchReady) -and $env:FH_R4B2_REAL_KURE -eq 'true')) {
            $env:HF_HUB_OFFLINE = '1'; $env:TRANSFORMERS_OFFLINE = '1'; $env:KURE_DEVICE = 'cpu'
        }
        $kureProcess = Start-Process -FilePath (Get-Command python.exe).Source `
            -ArgumentList @('retrieval_runtime/runtime.py','--host','127.0.0.1','--port',"$kurePort",'--index-root',('"' + $indexRoot + '"')) `
            -WorkingDirectory (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path `
            -WindowStyle Hidden -RedirectStandardOutput $kureOut -RedirectStandardError $kureErr -PassThru
        $kureReady = $false
        for ($i = 0; $i -lt 90; $i++) {
            if ($kureProcess.HasExited) { throw 'Isolated KURE runtime exited before readiness' }
            try {
                if ((Invoke-WebRequest -UseBasicParsing "http://127.0.0.1:$kurePort/v1/runtime" -TimeoutSec 2).StatusCode -eq 200) {
                    $kureReady = $true; break
                }
            } catch {}
            Start-Sleep -Seconds 2
        }
        if (-not $kureReady) { throw 'Isolated KURE runtime did not become ready' }
        $env:KURE_RUNTIME_ENABLED = 'true'
        $env:KURE_RUNTIME_ENDPOINT = "http://127.0.0.1:$kurePort"
        $env:DEPOSIT_REAL_KURE_EVAL = 'true'
        Write-Output "Isolated KURE runtime ready on 127.0.0.1:$kurePort"
    }
    Push-Location (Join-Path $PSScriptRoot '../..')
    try {
        if ($BaselineWorkspace) {
            $env:FH_BASELINE_INDEX_ROOT = $indexRoot
            Write-Output 'Isolated baseline workspace ready. Provision the approved private fixture in this shell; exit releases this workspace.'
            & powershell.exe -NoLogo -NoProfile
            $result = $LASTEXITCODE
        } elseif ($FullSuite) {
            & .\gradlew.bat test --no-daemon
            $result = $LASTEXITCODE
            if ($result -eq 0) {
                & .\gradlew.bat build --no-daemon
                $result = $LASTEXITCODE
            }
        } elseif ($DepositPdf) {
            & .\gradlew.bat test --no-daemon --rerun-tasks `
                --tests 'com.financialhelper.source.DepositPdfPersistencePreflightIntegrationTest'
            $result = $LASTEXITCODE
        } elseif ($SixTopicPreflight) {
            $env:SIX_TOPIC_OFFICIAL_PREFLIGHT = 'true'
            & .\gradlew.bat test --no-daemon --rerun-tasks `
                --tests 'com.financialhelper.source.SixTopicOfficialSourcePreflightIntegrationTest'
            $result = $LASTEXITCODE
        } elseif ($R3UI) {
            $env:FH_UI_E2E = 'true'
            & .\gradlew.bat test --rerun --offline --no-daemon `
                --tests 'com.financialhelper.source.CandidateDecisionIntegrationTest'
            $result = $LASTEXITCODE
        } elseif ($R3BScenarioReport) {
            & .\gradlew.bat test --offline --no-daemon --rerun-tasks `
                --tests 'com.financialhelper.source.CandidateDecisionIntegrationTest' `
                --tests 'com.financialhelper.source.DocumentClaimBatchReadyIntegrationTest'
            $result = $LASTEXITCODE
        } elseif ($R3BScenario) {
            & .\gradlew.bat test --offline --no-daemon --rerun-tasks `
                --tests 'com.financialhelper.retrieval.ConsultationOfficialInformationApiIntegrationTest' `
                --tests 'com.financialhelper.retrieval.OfficialInformationCorpusPersistenceIntegrationTest' `
                --tests 'com.financialhelper.ai.information.LegacyInformationReportHttpIntegrationTest'
            $result = $LASTEXITCODE
        } elseif ($FscPreview) {
            & .\gradlew.bat test --offline --no-daemon --tests 'com.financialhelper.source.FscReviewerLivePreviewIntegrationTest'
            $result = $LASTEXITCODE
        } elseif ($DocumentReview) {
            & .\gradlew.bat test --offline --no-daemon --tests 'com.financialhelper.source.DocumentClaimReviewerIntegrationTest'
            $result = $LASTEXITCODE
        } elseif ($BatchReady) {
            if ($env:FH_DOCUMENT_BROWSER -eq 'true') {
                & .\gradlew.bat test --offline --rerun --tests 'com.financialhelper.source.DocumentClaimBatchReadyIntegrationTest.currentDocumentBrowser'
            } else {
                & .\gradlew.bat test --offline --no-daemon --rerun-tasks --tests 'com.financialhelper.source.DocumentClaimBatchReadyIntegrationTest'
            }
            $result = $LASTEXITCODE
        } elseif ($R3A) {
            & .\gradlew.bat test --offline --no-daemon --rerun-tasks `
                --tests 'com.financialhelper.source.DocumentClaimReviewerIntegrationTest' `
                --tests 'com.financialhelper.source.CandidateDecisionIntegrationTest' `
                --tests 'com.financialhelper.source.FscReviewerLivePreviewIntegrationTest'
            $result = $LASTEXITCODE
        } elseif ($R1BReviewerAuth) {
            & .\gradlew.bat test --no-daemon --rerun-tasks `
                --tests 'com.financialhelper.source.SourceReviewerHttpIntegrationTest'
            $result = $LASTEXITCODE
        } elseif ($R1BReady) {
            & .\gradlew.bat test --no-daemon --rerun-tasks `
                --tests 'com.financialhelper.source.ActiveRetrievalGenerationIntegrationTest'
            $result = $LASTEXITCODE
        } elseif ($R1BReport) {
            & .\gradlew.bat test --no-daemon --rerun-tasks `
                --tests 'com.financialhelper.retrieval.OfficialInformationCorpusPersistenceIntegrationTest' `
                --tests 'com.financialhelper.ai.information.LegacyInformationReportHttpIntegrationTest'
            $result = $LASTEXITCODE
        } elseif ($VerifiedDecision) {
            & .\gradlew.bat test --no-daemon --rerun-tasks `
                --tests 'com.financialhelper.source.VerifiedCandidateDecisionIntegrationTest' `
                --tests 'com.financialhelper.source.SourceUrlVerificationRecordIntegrationTest' `
                --tests 'com.financialhelper.source.CurrentGuidanceEvidencePolicyTest'
            $result = $LASTEXITCODE
        } elseif ($VerificationRecords) {
            & .\gradlew.bat test --no-daemon --rerun-tasks `
                --tests 'com.financialhelper.source.SourceUrlVerificationRecordIntegrationTest'
            $result = $LASTEXITCODE
        } elseif ($CandidateDecision) {
            & .\gradlew.bat test --no-daemon --rerun-tasks `
                --tests 'com.financialhelper.source.CandidateDecisionIntegrationTest' `
                --tests 'com.financialhelper.source.DocumentClaimBatchReadyIntegrationTest' `
                --tests 'com.financialhelper.source.TemporalEvidenceAssistantTest' `
                --tests 'com.financialhelper.source.OfficialSourceVerificationServiceTest' `
                --tests 'com.financialhelper.source.PinnedOfficialSourceContentFetcherTest' `
                --tests 'com.financialhelper.source.SourceUrlPolicyTest' `
                --tests 'com.financialhelper.source.PdfSourceDocumentParserTest' `
                --tests 'com.financialhelper.source.OfficialInformationSourceIdentityTest'
            $result = $LASTEXITCODE
        } else {
            & .\gradlew.bat test --no-daemon --rerun-tasks `
                --tests 'com.financialhelper.retrieval.OfficialInformationCorpusPersistenceIntegrationTest.informationReportUsesReviewedCorpusAndRevocationMakesItStale' `
                --tests 'com.financialhelper.retrieval.GoldenCoverageEvaluationTest'
            $result = $LASTEXITCODE
        }
    } finally { Pop-Location }
} finally {
    if ($kureProcess -and -not $kureProcess.HasExited) {
        Stop-Process -Id $kureProcess.Id -ErrorAction SilentlyContinue
        $kureProcess.WaitForExit(10000) | Out-Null
    }
    if ($id -and $id -match '^[a-f0-9]{64}$') {
        $current = (docker inspect $id 2>$null | ConvertFrom-Json)[0]
        if ($current -and $current.Id -eq $id -and $current.Name -eq ('/' + $name) -and
            $current.Config.Labels.'financial-helper.test-run' -eq $run) {
            docker rm -f $id | Out-Null
            if ($LASTEXITCODE -ne 0) {
                Write-Warning 'Temporary test container removal failed'
                $result = 1
            } else {
                Write-Output 'Temporary test container removed'
            }
        } else {
            Write-Warning 'Container identity mismatch; no container was removed'
            $result = 1
        }
    }
    if ($indexRoot) {
        $resolved = [System.IO.Path]::GetFullPath($indexRoot)
        $tempPrefix = [System.IO.Path]::GetFullPath($env:TEMP).TrimEnd('\') + '\'
        if ($resolved.StartsWith($tempPrefix, [System.StringComparison]::OrdinalIgnoreCase) -and
                (Split-Path -Leaf $resolved) -eq ('fh-isolated-kure-' + $run)) {
            Remove-Item -LiteralPath $resolved -Recurse -Force -ErrorAction SilentlyContinue
        }
    }
    Remove-Item Env:POSTGRES_PASSWORD, Env:TEST_DB_PASSWORD, Env:FH_TEST_RUN_ID, Env:FH_TEST_CONTAINER_ID, Env:KURE_RUNTIME_ENABLED, Env:KURE_RUNTIME_ENDPOINT, Env:DEPOSIT_REAL_KURE_EVAL, Env:SIX_TOPIC_OFFICIAL_PREFLIGHT -ErrorAction SilentlyContinue
}
exit $result
