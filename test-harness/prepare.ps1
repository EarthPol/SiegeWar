param(
    [string]$JavaHome = 'C:\Users\loic\.jdks\temurin-25.0.4.1',
    [string]$StorageAgent
)
$ErrorActionPreference = 'Stop'
$repo = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$localNetwork = Join-Path $repo '.local-network'
New-Item -ItemType Directory -Path (Join-Path $localNetwork 'downloads'),(Join-Path $localNetwork 'npm') -Force | Out-Null
$binaries = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'binaries.json') -Raw | ConvertFrom-Json
foreach ($binary in $binaries) {
    $fileName = ([Uri]$binary.url).Segments[-1]
    $destination = Join-Path (Join-Path $localNetwork 'downloads') $fileName
    if (!(Test-Path -LiteralPath $destination)) {
        Invoke-WebRequest -Uri $binary.url -OutFile $destination -Headers @{'User-Agent'='EarthPol-SiegeWar-LocalQualification/1.0 (development test)'}
    }
    if ((Get-FileHash -LiteralPath $destination -Algorithm SHA256).Hash.ToLowerInvariant() -ne $binary.sha256) {
        throw "Pinned binary hash mismatch: $fileName"
    }
}
$env:JAVA_HOME = $JavaHome
$env:Path = "$(Join-Path $JavaHome 'bin');$env:Path"
$env:SIEGE_TEST_JAVA = Join-Path $JavaHome 'bin\java.exe'
if ($StorageAgent) {$env:SIEGE_TEST_JAVA_AGENT = [System.IO.Path]::GetFullPath($StorageAgent)}
Push-Location $repo
try {
    & mvn.cmd -q -f test-harness/pom.xml package -DskipTests
    if ($LASTEXITCODE -ne 0) {throw 'Fixture build failed'}
    & npm.cmd install --prefix (Join-Path $localNetwork 'npm') --no-audit --no-fund minecraft-protocol@1.66.2
    if ($LASTEXITCODE -ne 0) {throw 'Protocol client install failed'}
    & node.exe test-harness/network.mjs prepare
    if ($LASTEXITCODE -ne 0) {throw 'Fixture preparation failed'}
} finally {Pop-Location}
