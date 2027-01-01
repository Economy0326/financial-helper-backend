[CmdletBinding()]
param([Parameter(Mandatory)][ValidateSet('Kure','Backend','Frontend')][string]$Service,
      [switch]$EnableDocumentRefresh)

$ErrorActionPreference = 'Stop'
function Get-ArchiveSha256([string]$path) {
    $stream = [IO.File]::OpenRead($path)
    try {
        $algorithm = [Security.Cryptography.SHA256]::Create()
        try { [BitConverter]::ToString($algorithm.ComputeHash($stream)).Replace('-', '') }
        finally { $algorithm.Dispose() }
    } finally { $stream.Dispose() }
}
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
            # Spring Boot loads classes lazily. A Gradle rebuild must not replace the open archive.
            $sha = Get-ArchiveSha256 $jar[0].FullName
            $runtimeDir = [IO.Directory]::CreateDirectory((Join-Path $backend 'var/native-runtime')).FullName
            $runtimeJar = Join-Path $runtimeDir "$sha.jar"
            if (![IO.File]::Exists($runtimeJar)) {
                $staged = Join-Path $runtimeDir ([guid]::NewGuid().ToString() + '.tmp')
                try {
                    [IO.File]::Copy($jar[0].FullName, $staged)
                    if ((Get-ArchiveSha256 $staged) -ne $sha) { throw 'Backend build changed during copy.' }
                    try { [IO.File]::Move($staged, $runtimeJar) }
                    catch [IO.IOException] { if (![IO.File]::Exists($runtimeJar)) { throw } }
                } finally { [IO.File]::Delete($staged) }
            }
            if ((Get-ArchiveSha256 $runtimeJar) -ne $sha) { throw 'Backend runtime JAR checksum mismatch.' }
            $env:KURE_RUNTIME_ENABLED = 'true'
            $env:KURE_RUNTIME_ENDPOINT = 'http://127.0.0.1:8091'
            $env:FRONTEND_ORIGIN = 'http://localhost:3000'
            $env:RAG_ENABLED = 'false'
            $env:LAW_OPEN_API_ENABLED = 'false'
            $refreshOptions = @()
            if (!$EnableDocumentRefresh) { $refreshOptions += '--app.managed-documents.check-cron=-' }
            & java.exe -jar $runtimeJar --spring.profiles.active=local --server.address=127.0.0.1 --server.port=8080 --spring.flyway.enabled=false --spring.jpa.hibernate.ddl-auto=validate @refreshOptions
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
