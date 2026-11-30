param([string]$Player='SiegeAlice')
$ErrorActionPreference='Stop'
$taskRepo=(Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$taskVersion=$env:SIEGE_TEST_MINECRAFT_VERSION ?? '26.2'
$taskProfile=(Get-Content -LiteralPath (Join-Path $PSScriptRoot 'canvas-pins.json') -Raw | ConvertFrom-Json -AsHashtable)[$taskVersion]
if(-not $taskProfile){throw 'Unsupported Canvas fault fixture profile'}
$taskHome=(Resolve-Path -LiteralPath (Join-Path $taskRepo $taskProfile.namespace)).Path
$taskSecrets=Get-Content -LiteralPath (Join-Path $taskHome 'secrets.json') -Raw | ConvertFrom-Json
$taskHeaders=@{Authorization='Bearer '+$taskSecrets.fixture}
$taskFixturePort=28083+$taskProfile.portOffset
$taskCoordinatorPort=28081+$taskProfile.portOffset
function Invoke-Fixture([string]$Action,$Data){Invoke-RestMethod -Uri ("http://127.0.0.1:${taskFixturePort}/"+$Action) -Method Post -Headers $taskHeaders -ContentType 'application/json' -Body ($Data | ConvertTo-Json -Depth 30 -Compress) -TimeoutSec 50}
function Get-Ownership([string]$PlayerId){
    $taskRequest=@{schemaVersion=1;commandId=[guid]::NewGuid().ToString();type='CUSTODY_GET';expectedRevision=-1;actor=@{id='local-canvas-storage-fault';administrator=$true};payload=@{playerId=$PlayerId}}
    $taskResponse=Invoke-RestMethod -Uri "http://127.0.0.1:${taskCoordinatorPort}/v1/control" -Method Post -Headers @{Authorization='Bearer '+$taskSecrets.towny} -ContentType 'application/json' -Body ($taskRequest | ConvertTo-Json -Depth 10 -Compress) -TimeoutSec 15
    if(-not $taskResponse.accepted){throw 'Coordinator refused the ownership query'}
    $taskResponse.data
}
function Inventory-Fingerprint($State){
    $taskState=@{inventory=@($State.inventory | Where-Object type -ne 'AIR' | ForEach-Object {$_.normalizedBytes} | Sort-Object);ender=@($State.ender | ForEach-Object {$_.normalizedBytes});level=$State.level;exp=$State.exp;totalExperience=$State.totalExperience}
    [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes(($taskState | ConvertTo-Json -Depth 10 -Compress)))).ToLowerInvariant()
}
$taskBefore=Invoke-Fixture 'inspect' @{player=$Player}
if(-not $taskBefore.custody.active -or $taskBefore.custody.quarantined){throw 'Native denial requires a healthy active main-owned test player'}
$taskOwnerBefore=Get-Ownership $taskBefore.uuid
if($taskOwnerBefore.owner.kind -ne 'TOWNY' -or $taskOwnerBefore.transfer.phase -ne 'COMPLETE'){throw 'Prior custody must be fully settled on main'}
$taskDataRoot=(Resolve-Path -LiteralPath (Join-Path $taskHome 'main')).Path
$taskProperties=Get-Content -LiteralPath (Join-Path $taskDataRoot 'server.properties') -Raw
$taskLevel=[regex]::Match($taskProperties,'(?m)^level-name=([^\r\n]+)').Groups[1].Value
if(-not $taskLevel -or $taskLevel.Contains('/') -or $taskLevel.Contains('\')){throw 'Invalid disposable level name'}
$taskPlayerFile=(Resolve-Path -LiteralPath (Join-Path $taskDataRoot ($taskLevel+'/players/data/'+$taskBefore.uuid+'.dat'))).Path
if(-not $taskPlayerFile.StartsWith($taskDataRoot+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)){throw 'Native player file escaped the isolated Canvas backend'}
$taskBeforeHash=(Get-FileHash -LiteralPath $taskPlayerFile -Algorithm SHA256).Hash
$taskBeforeFingerprint=Inventory-Fingerprint $taskBefore
$taskFaultFile=Join-Path $taskDataRoot "plugins/SiegeTownyBridge/$($taskProfile.checkpointDirectory)/FAULT"
if(Test-Path -LiteralPath $taskFaultFile){throw 'Refusing to overwrite an existing native fault qualification'}
$taskLock=[IO.FileStream]::new($taskPlayerFile,[IO.FileMode]::Open,[IO.FileAccess]::Read,[IO.FileShare]::None)
try{
    # This runs the actual native save on Alice's entity scheduler without reseeding or changing items.
    $null=Invoke-Fixture 'save' @{player=$Player}
    $taskDeadline=[DateTime]::UtcNow.AddSeconds(45)
    do{
        Start-Sleep -Milliseconds 500
        $taskAfter=Invoke-Fixture 'inspect' @{player=$Player}
        if($taskAfter.custody.quarantined){break}
    }while([DateTime]::UtcNow -lt $taskDeadline)
    if(-not $taskAfter.custody.quarantined -or -not (Test-Path -LiteralPath $taskFaultFile -PathType Leaf)){throw 'Native write denial did not persist FAULT and quarantine custody'}
    if((Inventory-Fingerprint $taskAfter) -ne $taskBeforeFingerprint){throw 'Current main assets changed after the failed native save'}
    $taskOwnerAfter=Get-Ownership $taskBefore.uuid
    if(($taskOwnerAfter | ConvertTo-Json -Depth 30 -Compress) -ne ($taskOwnerBefore | ConvertTo-Json -Depth 30 -Compress)){throw 'Native denial changed settled coordinator ownership'}
}finally{$taskLock.Dispose()}
Start-Sleep -Seconds 2
$taskReleased=Invoke-Fixture 'inspect' @{player=$Player}
$taskStatus=Invoke-Fixture 'status' @{}
if(-not $taskReleased.custody.quarantined -or $taskStatus.storage.healthy -or -not (Test-Path -LiteralPath $taskFaultFile)){throw 'Releasing the file handle cleared the native fault hold'}
if((Inventory-Fingerprint $taskReleased) -ne $taskBeforeFingerprint -or (Get-FileHash -LiteralPath $taskPlayerFile -Algorithm SHA256).Hash -ne $taskBeforeHash){throw 'Releasing denial changed current items or the saved native player file'}
$taskResult=[ordered]@{completedAt=[DateTime]::UtcNow.ToString('o');player=$Player;uuid=$taskBefore.uuid;nativePlayerFile=$taskPlayerFile;realNativeWriteDenied=$true;sourceInventoryUnchanged=$true;sourceFileUnchanged=$true;backendQuarantined=$true;persistentFault=$true;ownershipUnchanged=$true;holdAfterRelease=$true;inventoryFingerprint=$taskBeforeFingerprint;playerFileSha256=$taskBeforeHash.ToLowerInvariant();faultSha256=(Get-FileHash -LiteralPath $taskFaultFile -Algorithm SHA256).Hash.ToLowerInvariant();entryRejectionCauseNotIsolatedBecauseSiegeClosed=$true}
$taskResult | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $taskHome 'storage-fault.json') -Encoding utf8
Write-Output 'VERIFIED Canvas native player-file write denial, durable FAULT/quarantine, unchanged current assets and ownership, and sticky hold after releasing the handle.'
