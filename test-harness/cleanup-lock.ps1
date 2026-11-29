# Disposable Windows qualification: hold one known file until cleanup records a failed deletion, then release it.
$ErrorActionPreference = 'Stop'
$taskRepo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$taskHome = (Resolve-Path -LiteralPath (Join-Path $taskRepo '.local-network-step5')).Path
$taskSetup = Get-Content -LiteralPath (Join-Path $taskHome 'qualification.json') -Raw | ConvertFrom-Json
$taskId = [guid]::Parse($taskSetup.siegeId)
$taskWorker = (Resolve-Path -LiteralPath (Join-Path $taskHome 'worker')).Path
$taskWorld = (Resolve-Path -LiteralPath (Join-Path $taskWorker ('siege_' + $taskId))).Path
if ((Split-Path -Parent $taskWorld) -ne $taskWorker) { throw 'Disposable battlefield escaped its worker directory.' }
$taskSecrets = Get-Content -LiteralPath (Join-Path $taskHome 'secrets.json') -Raw | ConvertFrom-Json
$taskHeaders = @{ Authorization = 'Bearer ' + $taskSecrets.towny }
$taskFile = Join-Path $taskWorld 'qualification-locked.bin'
$taskLock = [IO.FileStream]::new($taskFile, [IO.FileMode]::CreateNew, [IO.FileAccess]::ReadWrite, [IO.FileShare]::None)
try {
    'LOCK_READY: exact disposable siege file held until a failed deletion is recorded.'
    $taskDeadline = [DateTime]::UtcNow.AddSeconds(120)
    do {
        Start-Sleep -Milliseconds 500
        $taskRequest = @{ schemaVersion = 1; commandId = [guid]::NewGuid().ToString(); type = 'GET'; siegeId = $taskId.ToString(); expectedRevision = -1; actor = @{ id = 'local-cleanup-lock'; administrator = $true }; payload = @{} }
        $taskResponse = Invoke-RestMethod -Uri 'http://127.0.0.1:28181/v1/control' -Method Post -Headers $taskHeaders -ContentType 'application/json' -Body ($taskRequest | ConvertTo-Json -Depth 8 -Compress) -TimeoutSec 10
        $taskView = $taskResponse.data
        if ($taskResponse.accepted -and $taskView.cleanupStatus -eq 'DELETION_PENDING' -and $taskView.error -like '*qualification-locked.bin*') { break }
    } while ([DateTime]::UtcNow -lt $taskDeadline)
    if ($taskView.cleanupStatus -ne 'DELETION_PENDING' -or $taskView.error -notlike '*qualification-locked.bin*') { throw 'Cleanup did not record the expected locked-file deletion failure.' }
    if (-not (Test-Path -LiteralPath $taskWorld -PathType Container)) { throw 'The locked instance was unexpectedly deleted.' }
    $taskRecord = Get-Content -LiteralPath (Join-Path $taskWorker ('plugins/SiegeRuntime/instances/' + $taskId + '.json')) -Raw | ConvertFrom-Json
    $taskPayload = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($taskRecord.payload)) | ConvertFrom-Json
    if ($taskPayload.provisioning -ne 'DELETION_PENDING' -or -not $taskPayload.retirementReceipt) { throw 'Failed cleanup lost its sealed tombstone or retirement proof.' }
    @{ failedDeletionRetainedTombstone = $true; worldRetainedUntilRetry = $true; retirementReceiptRetained = $true } | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $taskHome 'cleanup-retry.json') -Encoding utf8
    'PASS: failed deletion retained its sealed tombstone and proof; releasing the lock for retry.'
} finally { $taskLock.Dispose() }
