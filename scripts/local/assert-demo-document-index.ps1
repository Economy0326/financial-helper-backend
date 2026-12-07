param([Parameter(Mandatory)][ValidateRange(1, 65535)][int]$BackendPort)
$ErrorActionPreference = 'Stop'

Add-Type -AssemblyName System.Net.Http
$handler = [Net.Http.HttpClientHandler]::new()
$handler.AllowAutoRedirect = $false
$handler.UseProxy = $false
$client = [Net.Http.HttpClient]::new($handler)
try {
    $client.Timeout = [TimeSpan]::FromSeconds(10)
    $response = $client.GetAsync("http://127.0.0.1:$BackendPort/ready").GetAwaiter().GetResult()
    $code = [int]$response.StatusCode
    if ($code -notin @(200, 503)) { throw "Unexpected demo readiness HTTP status: $code" }
    $readiness = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult() | ConvertFrom-Json
    if ($readiness.dependencies.database -cne 'UP') { throw 'Demo database is not ready' }
    if ($code -eq 200 -and $readiness.status -ceq 'READY' -and $readiness.dependencies.kure -ceq 'READY') {
        return
    }
    # An empty demo must start so that its first official document can be registered.
    if ($code -eq 503 -and $readiness.status -ceq 'NOT_READY' -and
            $readiness.dependencies.kure -ceq 'NO_ACTIVE_GENERATION' -and
            $readiness.dependencies.PSObject.Properties.Value -cnotcontains 'MISSING') {
        Write-Output 'No published document index yet. Document management is available.'
        return
    }
    throw 'Demo document search readiness check failed; inspect the local backend /ready response'
} finally {
    if ($response) { $response.Dispose() }
    $client.Dispose()
}
