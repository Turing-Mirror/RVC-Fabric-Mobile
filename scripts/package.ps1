param([string]$OutputDirectory = "", [string]$Version = "")
$ErrorActionPreference = "Stop"
$projectRoot = Split-Path $PSScriptRoot -Parent
if (-not $OutputDirectory) { $OutputDirectory = Join-Path $projectRoot "dist" }
New-Item -ItemType Directory -Force -Path $OutputDirectory | Out-Null
$apk = Join-Path $projectRoot "android-app/app/build/outputs/apk/release/app-release.apk"
if (-not (Test-Path -LiteralPath $apk)) { throw "Build and sign :app:assembleRelease first" }
$metadata = Get-Content -Raw -LiteralPath (Join-Path (Split-Path $apk -Parent) 'output-metadata.json') | ConvertFrom-Json
if (-not $Version) { $Version = $metadata.elements[0].versionName }
if ($metadata.elements[0].versionName -ne $Version) { throw "APK version does not match package version" }
$sources = @("pc_bridge", "scripts/start_bridge.py", "scripts/setup_bridge.ps1", "scripts/run_bridge.ps1", "requirements.txt", "requirements-lock.txt", "README.md", "docs/mobile-v1.md", "docs/mobile-v2.md", "docs/mobile-v3.md", "docs/audit-v3.md", "docs/mobile-v4.md")
$stageDirectory = Join-Path $OutputDirectory "bridge-$Version"
foreach ($target in @($stageDirectory, (Join-Path $OutputDirectory "RVC-Fabric-Mobile-$Version.apk"), (Join-Path $OutputDirectory "RVC-Fabric-Mobile-Bridge-$Version.zip"))) {
    if (Test-Path -LiteralPath $target) { throw "Output already exists: $target" }
}
Copy-Item -LiteralPath $apk -Destination (Join-Path $OutputDirectory "RVC-Fabric-Mobile-$Version.apk")
New-Item -ItemType Directory -Path $stageDirectory | Out-Null
foreach ($source in $sources) {
    $destination = Join-Path $stageDirectory $source
    New-Item -ItemType Directory -Force -Path (Split-Path $destination -Parent) | Out-Null
    if (Test-Path -LiteralPath (Join-Path $projectRoot $source) -PathType Container) {
        New-Item -ItemType Directory -Force -Path $destination | Out-Null
        Get-ChildItem -LiteralPath (Join-Path $projectRoot $source) -File | Where-Object Extension -eq ".py" | ForEach-Object {
            Copy-Item -LiteralPath $_.FullName -Destination $destination
        }
    } else { Copy-Item -LiteralPath (Join-Path $projectRoot $source) -Destination $destination }
}
Compress-Archive -Path (Join-Path $stageDirectory "*") -DestinationPath (Join-Path $OutputDirectory "RVC-Fabric-Mobile-Bridge-$Version.zip")
Get-FileHash (Join-Path $OutputDirectory "RVC-Fabric-Mobile-$Version.apk"), (Join-Path $OutputDirectory "RVC-Fabric-Mobile-Bridge-$Version.zip") -Algorithm SHA256
