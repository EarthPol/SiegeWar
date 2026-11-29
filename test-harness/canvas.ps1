param(
    [ValidateSet('prepare','environment','network','bots','setup','happy','outage','stage-supplies','finish','escrow','restart','deliver','bind','storage-fault','receipt')]
    [string]$Action='prepare',
    [string]$JavaHome='C:\Users\loic\.jdks\temurin-25.0.4.1'
)
$ErrorActionPreference='Stop'
$taskRepo=(Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$taskHome=Join-Path $taskRepo '.local-network-canvas'
$taskDownloads=Join-Path $taskHome 'downloads'
$taskPins=@{
    'canvas-build.941.jar'='3fc95dbfadb8c447035563f09a81951faf90f5e9a66062ca3f513041197a1ad3'
    'canvas-26.2.jar'='5d85043f89a873298f0e5d27770620769d3f8becac6ef1c87dd4d352adabba16'
    'towny-0.103.2.13.jar'='b19c2bddc55ca2172a67409d1211a2ccf60d714db53bdc760c0b467275ea67ae'
    'velocity-development.jar'='0c3d16b70ed757638b696a9a87d670b4301f23a6fef30c3acbbd9b0e0d7b29bb'
}
foreach($taskPin in $taskPins.GetEnumerator()){
    $taskFile=Join-Path $taskDownloads $taskPin.Key
    if(-not (Test-Path -LiteralPath $taskFile) -or (Get-FileHash -LiteralPath $taskFile -Algorithm SHA256).Hash.ToLowerInvariant() -ne $taskPin.Value){throw "Exact development binary unavailable: $($taskPin.Key)"}
}
$env:JAVA_HOME=$JavaHome
$env:Path="$(Join-Path $JavaHome 'bin');$env:Path"
$env:SIEGE_TEST_JAVA=Join-Path $JavaHome 'bin/java.exe'
$env:SIEGE_TEST_HOME=$taskHome
$env:SIEGE_TEST_ASSET_HOME=$taskHome
$env:SIEGE_TEST_PORT_OFFSET='500'
$env:SIEGE_TEST_MINECRAFT_VERSION='26.2'
$env:SIEGE_TEST_REGION_THREADS='true'
$env:SIEGE_TEST_ACTIVE_PROCESSORS='4'
$env:SIEGE_TEST_STORAGE_PROFILE='canvas-26.2-941'
$env:SIEGE_TEST_REQUIRED_BATTLES='1'
$env:SIEGE_TEST_SERVER_JAR=Join-Path $taskDownloads 'canvas-build.941.jar'
$env:SIEGE_TEST_PROXY_JAR=Join-Path $taskDownloads 'velocity-development.jar'
$env:SIEGE_TEST_TOWNY_JAR=Join-Path $taskDownloads 'towny-0.103.2.13.jar'
$env:SIEGE_TEST_JAVA_AGENT=Join-Path $taskRepo 'storage-provider/target/siege-storage-provider-0.1.0-SNAPSHOT-agent.jar'
Push-Location $taskRepo
try {
    if($Action -eq 'environment'){Write-Output 'Exact isolated Canvas environment configured for child processes.';return}
    elseif($Action -eq 'prepare') {
        foreach($taskBackend in @('main','worker','coordinator','proxy')){if(Test-Path -LiteralPath (Join-Path $taskHome $taskBackend)){throw 'Preserve the existing Canvas run; preparation refuses to overwrite backend or coordinator state'}}
        $taskNpm=Join-Path $taskHome 'npm'
        & npm.cmd install --prefix $taskNpm --no-audit --no-fund minecraft-protocol@1.68.0 minecraft-data@3.117.0
        if($LASTEXITCODE -ne 0){throw 'Canvas protocol client installation failed'}
        $taskProtocol=Join-Path $taskHome 'protocol-776';New-Item -ItemType Directory -Path $taskProtocol -Force | Out-Null
        foreach($taskName in @('protocol.json','version.json')){
            $taskTarget=Join-Path $taskProtocol $taskName
            if(-not (Test-Path -LiteralPath $taskTarget)){Invoke-WebRequest -Uri ('https://raw.githubusercontent.com/0xmthan/minecraft-data/4005723728fe00435209ebdd2234e9fb1184a184/data/pc/26.2/'+$taskName) -OutFile $taskTarget}
        }
        & node.exe -e "require('./test-harness/canvas-protocol.cjs'); console.log('Pinned wire schema verified')"
        if($LASTEXITCODE -ne 0){throw 'Canvas protocol schema validation failed'}
        & mvn.cmd -o -q -f test-harness/pom.xml package -DskipTests
        if($LASTEXITCODE -ne 0){throw 'Canvas fixture build failed'}
        $taskBootstrap=Join-Path $taskHome 'bootstrap';New-Item -ItemType Directory -Path $taskBootstrap -Force | Out-Null
        Push-Location $taskBootstrap
        try{& $env:SIEGE_TEST_JAVA '-Dpaperclip.patchonly=true' -jar $env:SIEGE_TEST_SERVER_JAR;if($LASTEXITCODE -ne 0){throw 'Canvas patch-only bootstrap failed'}}finally{Pop-Location}
        if((Get-FileHash -LiteralPath (Join-Path $taskBootstrap 'versions/26.2/canvas-26.2.jar') -Algorithm SHA256).Hash.ToLowerInvariant() -ne $taskPins['canvas-26.2.jar']){throw 'Bootstrapped Canvas differs from the exact development binary'}
        & node.exe test-harness/network.mjs prepare
        if($LASTEXITCODE -ne 0){throw 'Canvas network preparation failed'}
        foreach($taskBackend in @('main','worker')){foreach($taskAsset in @('cache','libraries','versions')){Copy-Item -LiteralPath (Join-Path $taskBootstrap $taskAsset) -Destination (Join-Path $taskHome $taskBackend) -Recurse}}
        @{server='Canvas 26.2 build 941 / 4a0ed14';storageProfile='canvas-26.2-941';protocol=776;dataVersion=4903;processorCount=4;binaryHashes=$taskPins;wireSchemaCommit='4005723728fe00435209ebdd2234e9fb1184a184';preparedOnly=$true} | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $taskHome 'prepared.json')
        Write-Output 'Canvas qualification prepared; no game server was started.'
    } elseif($Action -eq 'network') {
        $taskZip=[IO.Compression.ZipFile]::OpenRead($env:SIEGE_TEST_JAVA_AGENT)
        try{if(-not $taskZip.GetEntry('canvas-26.2-941.properties') -or -not $taskZip.GetEntry('canvas-26.2-941-server.sha256')){throw 'Refusing Canvas startup with an agent that lacks the exact Canvas profile'}}finally{$taskZip.Dispose()}
        & node.exe test-harness/network.mjs serve
    } elseif($Action -eq 'bots') {& node.exe test-harness/bots.cjs}
    elseif($Action -in @('setup','happy','outage')) {& node.exe test-harness/qualify.mjs $Action}
    elseif($Action -in @('bind','receipt')) {& node.exe test-harness/canvas-evidence.mjs $Action}
    elseif($Action -eq 'storage-fault') {& (Join-Path $PSScriptRoot 'canvas-storage-fault.ps1');return}
    else {& node.exe test-harness/escrow.mjs $Action}
    if($LASTEXITCODE -ne 0){throw "Canvas qualification action failed: $Action"}
} finally {Pop-Location}
