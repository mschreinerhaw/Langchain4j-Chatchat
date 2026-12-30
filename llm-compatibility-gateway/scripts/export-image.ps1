param(
    [string]$Image = 'llm-compatibility-gateway:1.2.0-rc.1',
    [string]$OutputDirectory = 'release/1.2.0-rc.1',
    [switch]$SkipBuild
)
$ErrorActionPreference = 'Stop'
$base = Split-Path -Parent $PSScriptRoot
$destination = if ([IO.Path]::IsPathRooted($OutputDirectory)) { $OutputDirectory } else { Join-Path $base $OutputDirectory }
New-Item -ItemType Directory -Force -Path $destination | Out-Null
if (-not $SkipBuild) {
    $trackedChanges = git -C $base status --porcelain --untracked-files=normal
    if ($LASTEXITCODE -ne 0 -or $trackedChanges) { throw 'Export requires a clean source checkout' }
    $sourceSha = git -C $base rev-parse HEAD
    if ($LASTEXITCODE -ne 0) { throw 'Cannot determine the source commit' }
    docker build --build-arg "GATEWAY_SOURCE_SHA=$sourceSha" --tag $Image $base
    if ($LASTEXITCODE -ne 0) { throw 'Docker build failed' }
}
$archive = Join-Path $destination 'llm-compatibility-gateway.tar'
docker image save --output $archive $Image
if ($LASTEXITCODE -ne 0) { throw 'Docker image export failed' }
$hash = (Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash.ToLowerInvariant()
[IO.File]::WriteAllText("$archive.sha256", "$hash  llm-compatibility-gateway.tar" + [char]10, [Text.Encoding]::ASCII)
foreach ($file in @('docker-compose.yml', 'docker-compose.http-test.yml', '.env.example', 'README.md')) {
    Copy-Item -LiteralPath (Join-Path $base $file) -Destination $destination
}
foreach ($file in @('install-offline.ps1', 'install-offline.sh', 'import-java-ca.ps1', 'import-java-ca.sh')) {
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot $file) -Destination $destination
}
$trust = Join-Path $destination 'gateway-trust'
New-Item -ItemType Directory -Path $trust -Force | Out-Null
foreach ($file in @('GatewayTrust.java', 'sync_gateway.py', 'install.sh', 'README.md')) {
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot "gateway-trust/$file") -Destination $trust
}
if (Get-Command javac -ErrorAction SilentlyContinue) {
    javac --release 17 -encoding UTF-8 -d $trust (Join-Path $trust 'GatewayTrust.java')
    if ($LASTEXITCODE -ne 0) { throw 'Gateway trust helper requires JDK 17+' }
} else {
    Write-Warning 'No javac. To enable trust sync, compile GatewayTrust.java with JDK 17 before distribution.'
}
Copy-Item -LiteralPath (Join-Path $base 'docs') -Destination $destination -Recurse -Force
Write-Output $archive
Write-Output "SHA-256 $hash"
