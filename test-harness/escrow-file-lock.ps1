$ErrorActionPreference = 'Stop'
$taskRepo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$taskHome = (Resolve-Path -LiteralPath (Join-Path $taskRepo '.local-network-escrow-fault')).Path
$taskEvidence = Get-Content -LiteralPath (Join-Path $taskHome 'escrow.json') -Raw | ConvertFrom-Json
$taskSecrets = Get-Content -LiteralPath (Join-Path $taskHome 'secrets.json') -Raw | ConvertFrom-Json
$taskFixtureHeaders = @{Authorization = 'Bearer ' + $taskSecrets.fixture}
$taskTownyHeaders = @{Authorization = 'Bearer ' + $taskSecrets.towny}
function Invoke-TaskControl([string]$Action, $Payload) {
    Invoke-RestMethod -Uri ('http://127.0.0.1:28382/' + $Action) -Method Post -Headers $taskFixtureHeaders -ContentType 'application/json' -Body ($Payload | ConvertTo-Json -Compress) -TimeoutSec 15
}
function Get-TaskOwnership {
    $taskRequest = @{schemaVersion=1;commandId=[guid]::NewGuid().ToString();type='CUSTODY_GET';expectedRevision=-1;actor=@{id='offline-escrow-file-failure';administrator=$true};payload=@{playerId=$taskEvidence.current.uuid}}
    $taskResponse = Invoke-RestMethod -Uri 'http://127.0.0.1:28381/v1/control' -Method Post -Headers $taskTownyHeaders -ContentType 'application/json' -Body ($taskRequest | ConvertTo-Json -Depth 10 -Compress) -TimeoutSec 15
    if(-not $taskResponse.accepted){throw 'Ownership query refused'}
    $taskResponse.data
}
$taskWorker = (Resolve-Path -LiteralPath (Join-Path $taskHome 'worker')).Path
$taskProperties = Get-Content -LiteralPath (Join-Path $taskWorker 'server.properties')
$taskLevel = (($taskProperties | Where-Object {$_ -match '^level-name='}) -replace '^level-name=','').Trim()
if($taskLevel -notmatch '^[a-zA-Z0-9_-]+$'){throw 'Invalid disposable source world'}
$taskFile = (Resolve-Path -LiteralPath (Join-Path $taskWorker ($taskLevel + '/playerdata/' + $taskEvidence.current.uuid + '.dat'))).Path
if(-not $taskFile.StartsWith($taskWorker + [IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)){throw 'Offline source is outside the disposable backend'}
$taskWorld = Join-Path $taskWorker ('siege_' + $taskEvidence.siegeId)
if(-not (Test-Path -LiteralPath $taskWorld -PathType Container)){throw 'Expected unfinished disposable siege world'}

# Permit the real offline NBT read, but deny native replacement/deletion of its source file.
# The product's ordinary storage path must report this real Windows failure.
$taskHandle = [IO.FileStream]::new($taskFile,[IO.FileMode]::Open,[IO.FileAccess]::Read,[IO.FileShare]::Read)
function Get-TaskHeldHash {
    $taskHandle.Position=0
    [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($taskHandle))
}
try {
    $taskBeforeHash=Get-TaskHeldHash
    $null=Invoke-TaskControl 'start' @{target='coordinator'}
    $taskDeadline=[DateTime]::UtcNow.AddSeconds(90)
    do {
        Start-Sleep -Milliseconds 500
        $taskStatus=Invoke-RestMethod -Uri 'http://127.0.0.1:28384/status' -Method Post -Headers $taskFixtureHeaders -ContentType 'application/json' -Body '{}' -TimeoutSec 15
        if($taskStatus.custody.quarantined){break}
    } while([DateTime]::UtcNow -lt $taskDeadline)
    if(-not $taskStatus.custody.quarantined){throw 'Native offline source replacement denial did not quarantine custody'}
    $taskOwner=Get-TaskOwnership
    if($taskOwner.owner.kind -ne 'WORKER' -or $taskOwner.ownershipEpoch -ne $taskEvidence.beforeOwner.ownershipEpoch){throw 'Failed offline drain released worker ownership'}
    if((Get-TaskHeldHash) -ne $taskBeforeHash){throw 'Failed native offline replacement changed the sole saved source'}
    if(-not (Test-Path -LiteralPath $taskWorld -PathType Container)){throw 'World deleted after uncertain offline drain'}
    $taskFault=Join-Path $taskWorker 'plugins/SiegeRuntime/storage-checkpoints/FAULT'
    if(-not (Test-Path -LiteralPath $taskFault -PathType Leaf)){throw 'Offline write fault was not persisted'}
    @{nativeOfflineReplacementDenied=$true;sourceBytesUnchanged=$true;workerOwnershipRetained=$true;worldRetained=$true;persistentFault=$true;transferPhase=$taskOwner.transfer.phase} | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $taskHome 'escrow-fault.json')
    Write-Output 'Native offline replacement failed safely: source bytes, worker ownership and world retained; custody quarantined.'
} finally {$taskHandle.Dispose()}
