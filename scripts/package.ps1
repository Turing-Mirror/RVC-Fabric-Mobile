param([string]$OutputDirectory = "", [string]$Version = "v2")
$ErrorActionPreference = "Stop"
$projectRoot = Split-Path $PSScriptRoot -Parent
if (-not $OutputDirectory) { $OutputDirectory = Join-Path $projectRoot "dist" }
New-Item -ItemType Directory -Force -Path $OutputDirectory | Out-Null
$apk = Join-Path $projectRoot "android-app/app/build/outputs/apk/debug/app-debug.apk"
if (-not (Test-Path -LiteralPath $apk)) { throw "Build :app:assembleDebug first" }
Copy-Item -LiteralPath $apk -Destination (Join-Path $OutputDirectory "RVC-Fabric-Mobile-$Version.apk")
$sources = @("pc_bridge", "scripts/start_bridge.py", "requirements.txt", "README.md", "docs/mobile-v1.md", "docs/mobile-v2.md")
$stageDirectory = Join-Path $OutputDirectory "bridge-$Version"
if (Test-Path -LiteralPath $stageDirectory) { throw "Use a new output directory" }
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
Compress-Archive -Path (Join-Path $stageDirectory "*") -DestinationPath (Join-Path $OutputDirectory "RVC-Fabric-Mobile-Bridge-$Version.zip") -Force
Get-FileHash (Join-Path $OutputDirectory "RVC-Fabric-Mobile-$Version.apk"), (Join-Path $OutputDirectory "RVC-Fabric-Mobile-Bridge-$Version.zip") -Algorithm SHA256
