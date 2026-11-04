param(
    [Parameter(Mandatory=$true)][string]$DesktopRoot,
    [string]$Python = "python",
    [int]$Port = 8787,
    [switch]$InputDenoise
)
$ErrorActionPreference = "Stop"
$projectRoot = Split-Path $PSScriptRoot -Parent
$networkPython = Join-Path $projectRoot '.local/bridge-venv/Scripts/python.exe'
if (-not (Test-Path -LiteralPath $networkPython)) {
    & (Join-Path $PSScriptRoot 'setup_bridge.ps1') -Python $Python
}
$bridgeArguments = @((Join-Path $PSScriptRoot 'start_bridge.py'), '--root', $DesktopRoot, '--port', $Port)
if ($InputDenoise) { $bridgeArguments += '--input-denoise' }
& $networkPython @bridgeArguments
exit $LASTEXITCODE
