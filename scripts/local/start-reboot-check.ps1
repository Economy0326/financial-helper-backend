[CmdletBinding()]
param([Parameter(Mandatory)][ValidateSet('Kure','Backend','Frontend')][string]$Service,
      [switch]$EnableDocumentRefresh)

$ErrorActionPreference = 'Stop'
$backend = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$port = @{ Kure=8091; Backend=8080; Frontend=3000 }[$Service]
if ([Net.NetworkInformation.IPGlobalProperties]::GetIPGlobalProperties().GetActiveTcpListeners().Port -contains $port) {
    throw "Port $port is already in use. Check the existing service before starting another."
}

Push-Location $backend
try {
    switch ($Service) {
        'Kure' {
            $model = Join-Path $env:USERPROFILE '.cache/huggingface/hub/models--nlpai-lab--KURE-v2/snapshots/3431f86d399d666083890dbb882aced6708873bc'
            $env:KURE_MODEL_PATH = (Resolve-Path -LiteralPath $model).Path
            $env:HF_HUB_OFFLINE = '1'
            $env:KURE_DEVICE = 'cpu'
            $indexes = (Resolve-Path -LiteralPath 'var/retrieval-indexes').Path
            & python.exe -m retrieval_runtime.runtime --host 127.0.0.1 --port 8091 --index-root $indexes
        }
        'Backend' {
            if ($env:DB_URL -notin @('jdbc:postgresql://localhost:5432/financial_helper','jdbc:postgresql://127.0.0.1:5432/financial_helper') -or
                !$env:DB_USERNAME -or !$env:DB_PASSWORD) {
                throw 'Check the local financial_helper DB connection settings.'
            }
            $jar = @(Get-ChildItem -File build/libs/*.jar | Where-Object Name -NotLike '*-plain.jar')
            if ($jar.Count -ne 1) { throw 'Expected one executable Backend JAR in build/libs.' }
            $env:KURE_RUNTIME_ENABLED = 'true'
            $env:KURE_RUNTIME_ENDPOINT = 'http://127.0.0.1:8091'
            $env:FRONTEND_ORIGIN = 'http://localhost:3000'
            $env:RAG_ENABLED = 'false'
            $env:LAW_OPEN_API_ENABLED = 'false'
            $refreshOptions = @()
            if (!$EnableDocumentRefresh) { $refreshOptions += '--app.managed-documents.check-cron=-' }
            & java.exe -jar $jar[0].FullName --spring.profiles.active=local --server.address=127.0.0.1 --server.port=8080 --spring.flyway.enabled=false --spring.jpa.hibernate.ddl-auto=validate @refreshOptions
        }
        'Frontend' {
            Set-Location (Join-Path $backend '../financial-helper-frontend')
            if (!(Test-Path '.next/BUILD_ID') -or $env:FH_UI_TEST_DIST_DIR) {
                throw 'Check the production Frontend build in .next and its build environment.'
            }
            & node.exe node_modules/next/dist/bin/next start -H 127.0.0.1 -p 3000
        }
    }
    $code = $LASTEXITCODE
} finally {
    Pop-Location
}
exit $code
