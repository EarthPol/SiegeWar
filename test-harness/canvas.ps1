param(
    [ValidateSet('prepare','environment','network','bots','setup','happy','outage','stage-supplies','finish','escrow','restart','deliver','bind','storage-fault','receipt')]
    [string]$Action='prepare',
    [string]$JavaHome='C:\Users\loic\.jdks\temurin-25.0.4.1',
    [ValidateSet('26.2','26.3')]
    [string]$CanvasVersion='26.2',
    [string[]]$AssetDirectory=@()
)
$ErrorActionPreference='Stop'
$taskRepo=(Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$taskProfile=(Get-Content -LiteralPath (Join-Path $PSScriptRoot 'canvas-pins.json') -Raw | ConvertFrom-Json -AsHashtable)[$CanvasVersion]
$taskHome=Join-Path $taskRepo $taskProfile.namespace
$taskDownloads=Join-Path $taskHome 'downloads'
$taskLauncher="canvas-build.$($taskProfile.build).jar"
$taskPatched="canvas-$CanvasVersion.jar"
$taskVersionPath="versions/$CanvasVersion/$taskPatched"
$taskPins=@{
    $taskLauncher=$taskProfile.launcherSha256
    $taskProfile.proxyJar=$taskProfile.proxySha256
    $taskProfile.townyJar=$taskProfile.townySha256
}
function Confirm-Pin([string]$File,[string]$Sha256) {
    if(-not (Test-Path -LiteralPath $File -PathType Leaf) -or (Get-FileHash -LiteralPath $File -Algorithm SHA256).Hash.ToLowerInvariant() -ne $Sha256){
        throw "Missing or mismatched pinned binary: $File"
    }
}

if($Action -eq 'prepare'){
    foreach($taskBackend in @('main','worker','coordinator','proxy')){
        if(Test-Path -LiteralPath (Join-Path $taskHome $taskBackend)){throw 'Preserve the existing Canvas run; preparation refuses to overwrite backend or coordinator state'}
    }
}
foreach($taskPin in $taskPins.GetEnumerator()){
    $taskFile=Join-Path $taskDownloads $taskPin.Key
    if($Action -eq 'prepare' -and -not (Test-Path -LiteralPath $taskFile)){
        foreach($taskDirectory in $AssetDirectory){
            $taskSource=Join-Path $taskDirectory $taskPin.Key
            if(-not (Test-Path -LiteralPath $taskSource -PathType Leaf)){continue}
            Confirm-Pin $taskSource $taskPin.Value
            New-Item -ItemType Directory -Force -Path $taskDownloads | Out-Null
            Copy-Item -LiteralPath $taskSource -Destination $taskFile
            break
        }
    }
    Confirm-Pin $taskFile $taskPin.Value
}
$env:JAVA_HOME=$JavaHome
$env:Path="$(Join-Path $JavaHome 'bin');$env:Path"
$env:SIEGE_TEST_JAVA=Join-Path $JavaHome 'bin/java.exe'
$env:SIEGE_TEST_HOME=$taskHome
$env:SIEGE_TEST_ASSET_HOME=$taskHome
$env:SIEGE_TEST_PORT_OFFSET=[string]$taskProfile.portOffset
$env:SIEGE_TEST_MINECRAFT_VERSION=$CanvasVersion
$env:SIEGE_TEST_REGION_THREADS='true'
$env:SIEGE_TEST_ACTIVE_PROCESSORS='4'
$env:SIEGE_TEST_STORAGE_PROFILE=$taskProfile.profile
$env:SIEGE_TEST_STORAGE_CHECKPOINT_DIRECTORY=$taskProfile.checkpointDirectory
$env:SIEGE_TEST_REQUIRED_BATTLES='1'
$env:SIEGE_TEST_SERVER_JAR=Join-Path $taskDownloads $taskLauncher
$env:SIEGE_TEST_PROXY_JAR=Join-Path $taskDownloads $taskProfile.proxyJar
$env:SIEGE_TEST_TOWNY_JAR=Join-Path $taskDownloads $taskProfile.townyJar
$env:SIEGE_TEST_JAVA_AGENT=Join-Path $taskRepo 'storage-provider/target/siege-storage-provider-0.1.0-SNAPSHOT-agent.jar'
Push-Location $taskRepo
try {
    if($Action -eq 'environment'){Write-Output 'Exact isolated Canvas environment configured for child processes.';return}
    elseif($Action -eq 'prepare') {
        $taskNpm=Join-Path $taskHome 'npm'
        $taskProtocolPackage='minecraft-protocol@1.68.0'
        if($taskProfile.minecraftProtocolArchive){
            $taskProtocolPackage=Join-Path $taskDownloads 'minecraft-protocol-entity-delta.tgz'
            if(-not (Test-Path -LiteralPath $taskProtocolPackage -PathType Leaf)){
                Invoke-WebRequest -Uri $taskProfile.minecraftProtocolArchive -OutFile $taskProtocolPackage
            }
            Confirm-Pin $taskProtocolPackage $taskProfile.minecraftProtocolArchiveSha256
        }
        & npm.cmd install --prefix $taskNpm --no-audit --no-fund --ignore-scripts $taskProtocolPackage "minecraft-data@$($taskProfile.minecraftData)"
        if($LASTEXITCODE -ne 0){throw 'Canvas protocol client installation failed'}
        $taskProtocol=Join-Path $taskHome "protocol-$($taskProfile.protocol)";New-Item -ItemType Directory -Path $taskProtocol -Force | Out-Null
        foreach($taskName in @('protocol.json','version.json')){
            $taskTarget=Join-Path $taskProtocol $taskName
            if(-not (Test-Path -LiteralPath $taskTarget)){Invoke-WebRequest -Uri "https://raw.githubusercontent.com/0xmthan/minecraft-data/$($taskProfile.schemaCommit)/data/pc/$CanvasVersion/$taskName" -OutFile $taskTarget}
        }
        & node.exe -e "require('./test-harness/canvas-protocol.cjs'); console.log('Pinned wire schema verified')"
        if($LASTEXITCODE -ne 0){throw 'Canvas protocol schema validation failed'}
        & mvn.cmd -o -q -f test-harness/pom.xml package -DskipTests
        if($LASTEXITCODE -ne 0){throw 'Canvas fixture build failed'}
        $taskBootstrap=Join-Path $taskHome 'bootstrap';New-Item -ItemType Directory -Path $taskBootstrap -Force | Out-Null
        Push-Location $taskBootstrap
        try{& $env:SIEGE_TEST_JAVA '-Dpaperclip.patchonly=true' -jar $env:SIEGE_TEST_SERVER_JAR;if($LASTEXITCODE -ne 0){throw 'Canvas patch-only bootstrap failed'}}finally{Pop-Location}
        Confirm-Pin (Join-Path $taskBootstrap $taskVersionPath) $taskProfile.patchedSha256
        & node.exe test-harness/network.mjs prepare
        if($LASTEXITCODE -ne 0){throw 'Canvas network preparation failed'}
        foreach($taskBackend in @('main','worker')){foreach($taskAsset in @('cache','libraries','versions')){Copy-Item -LiteralPath (Join-Path $taskBootstrap $taskAsset) -Destination (Join-Path $taskHome $taskBackend) -Recurse}}
        $taskPins[$taskPatched]=$taskProfile.patchedSha256
        @{server="Canvas $CanvasVersion build $($taskProfile.build)";storageProfile=$taskProfile.profile;protocol=$taskProfile.protocol;dataVersion=$taskProfile.dataVersion;processorCount=4;binaryHashes=$taskPins;wireSchemaCommit=$taskProfile.schemaCommit;preparedOnly=$true} | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $taskHome 'prepared.json')
        Write-Output 'Canvas qualification prepared; no game server was started.'
    } elseif($Action -eq 'network') {
        foreach($taskBackend in @('main','worker')){
            Confirm-Pin (Join-Path $taskHome "$taskBackend/$taskVersionPath") $taskProfile.patchedSha256
        }
        $taskZip=[IO.Compression.ZipFile]::OpenRead($env:SIEGE_TEST_JAVA_AGENT)
        try{if(-not $taskZip.GetEntry("$($taskProfile.profile).properties") -or -not $taskZip.GetEntry("$($taskProfile.profile)-server.sha256")){throw 'Refusing Canvas startup with an agent that lacks the exact Canvas profile'}}finally{$taskZip.Dispose()}
        & node.exe test-harness/network.mjs serve
    } elseif($Action -eq 'bots') {& node.exe test-harness/bots.cjs}
    elseif($Action -in @('setup','happy','outage')) {& node.exe test-harness/qualify.mjs $Action}
    elseif($Action -in @('bind','receipt')) {& node.exe test-harness/canvas-evidence.mjs $Action}
    elseif($Action -eq 'storage-fault') {& (Join-Path $PSScriptRoot 'canvas-storage-fault.ps1');return}
    else {& node.exe test-harness/escrow.mjs $Action}
    if($LASTEXITCODE -ne 0){throw "Canvas qualification action failed: $Action"}
} finally {Pop-Location}
