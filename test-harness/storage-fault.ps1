param([string]$Player = 'SiegeAlice')
$ErrorActionPreference = 'Stop'
$taskRepo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$taskHome = (Resolve-Path -LiteralPath (Join-Path $taskRepo '.local-network')).Path
$taskSecrets = Get-Content -LiteralPath (Join-Path $taskHome 'secrets.json') -Raw | ConvertFrom-Json
$taskEvidence = Get-Content -LiteralPath (Join-Path $taskHome 'qualification.json') -Raw | ConvertFrom-Json
$taskHeaders = @{ Authorization = 'Bearer ' + $taskSecrets.fixture }
function Invoke-Fixture([string]$Action, $Data) {
    Invoke-RestMethod -Uri ('http://127.0.0.1:28083/' + $Action) -Method Post -Headers $taskHeaders -ContentType 'application/json' -Body ($Data | ConvertTo-Json -Depth 30 -Compress) -TimeoutSec 50
}
function Get-Ownership([string]$PlayerId) {
    $taskRequest = @{ schemaVersion = 1; commandId = [guid]::NewGuid().ToString(); type = 'CUSTODY_GET'; expectedRevision = -1; actor = @{ id = 'local-storage-fault'; administrator = $true }; payload = @{ playerId = $PlayerId } }
    $taskResponse = Invoke-RestMethod -Uri 'http://127.0.0.1:28081/v1/control' -Method Post -Headers @{ Authorization = 'Bearer ' + $taskSecrets.towny } -ContentType 'application/json' -Body ($taskRequest | ConvertTo-Json -Depth 10 -Compress) -TimeoutSec 15
    if (-not $taskResponse.accepted) { throw 'Coordinator refused the ownership query.' }
    $taskResponse.data
}
$taskBefore = Invoke-Fixture 'inspect' @{ player = $Player }
if (-not $taskBefore.custody.active) { throw 'Fault injection requires an active main-owned test player.' }
$taskOwnerBefore = Get-Ownership $taskBefore.uuid
if ($taskOwnerBefore.owner.kind -ne 'TOWNY') { throw 'Coordinator does not identify the main server as owner.' }
$taskDataRoot = (Resolve-Path -LiteralPath (Join-Path $taskHome 'main')).Path
$taskCandidate = Join-Path $taskDataRoot ($taskBefore.world + '/playerdata/' + $taskBefore.uuid + '.dat')
$taskPlayerFile = (Resolve-Path -LiteralPath $taskCandidate).Path
if (-not $taskPlayerFile.StartsWith($taskDataRoot + [IO.Path]::DirectorySeparatorChar, [StringComparison]::OrdinalIgnoreCase)) { throw 'Test player file is outside the disposable backend.' }

# Windows denies the native atomic player-file replacement while this handle is held.
# This is a real filesystem error; no product failure flag or fake acknowledgment is used.
$taskLock = [IO.FileStream]::new($taskPlayerFile, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::None)
try {
    $null = Invoke-Fixture 'command' @{ command = 'minecraft:save-all flush' }
    $null = Invoke-Fixture 'command' @{ player = $Player; command = 'stb enter ' + $taskEvidence.siegeId }
    $taskDeadline = [DateTime]::UtcNow.AddSeconds(90)
    do {
        Start-Sleep -Milliseconds 500
        $taskAfter = Invoke-Fixture 'inspect' @{ player = $Player }
        if ($taskAfter.custody.quarantined) { break }
    } while ([DateTime]::UtcNow -lt $taskDeadline)
    if (-not $taskAfter.custody.quarantined) { throw 'The real storage error did not quarantine the backend.' }
    $taskBeforeItems = @($taskBefore.inventory | Where-Object type -ne 'AIR' | ForEach-Object { $_.normalizedBytes } | Sort-Object)
    $taskAfterItems = @($taskAfter.inventory | Where-Object type -ne 'AIR' | ForEach-Object { $_.normalizedBytes } | Sort-Object)
    if (($taskBeforeItems | ConvertTo-Json -Compress) -ne ($taskAfterItems | ConvertTo-Json -Compress)) { throw 'The source inventory changed after its storage write failed.' }
    $taskFaultFile = Join-Path $taskDataRoot 'plugins/SiegeTownyBridge/storage-checkpoints/FAULT'
    if (-not (Test-Path -LiteralPath $taskFaultFile -PathType Leaf)) { throw 'The storage fault was not persisted for restart recovery.' }
    $taskOwnerAfter = Get-Ownership $taskBefore.uuid
    if ($taskOwnerAfter.owner.kind -ne 'TOWNY' -or $taskOwnerAfter.ownershipEpoch -ne $taskOwnerBefore.ownershipEpoch) { throw 'The failed source save transferred inventory ownership.' }
    $taskPreviousTransfer = $taskOwnerAfter.transfer.transferId -eq $taskOwnerBefore.transfer.transferId -and $taskOwnerAfter.transfer.phase -eq 'COMPLETE'
    $taskUnpublishedTransfer = $taskOwnerAfter.transfer.phase -in @('REQUESTED', 'RECONCILIATION_REQUIRED') -and $null -eq $taskOwnerAfter.transfer.payload
    if (-not ($taskPreviousTransfer -or $taskUnpublishedTransfer)) { throw 'The failed source save published new transferable assets.' }
    $taskResult = [ordered]@{ player = $Player; realFileReplacementDenied = $true; sourceInventoryUnchanged = $true; backendQuarantined = $true; persistentFault = $true; ownershipEpochUnchanged = $true; noNewExportedPayload = $true; faultSha256 = (Get-FileHash -LiteralPath $taskFaultFile -Algorithm SHA256).Hash; head = (Get-Content -LiteralPath (Join-Path (Split-Path $taskFaultFile) 'HEAD') -Raw).Trim() }
    $taskResult | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $taskHome 'storage-fault.json') -Encoding utf8
    $taskResult | ConvertTo-Json -Compress
} finally { $taskLock.Dispose() }
