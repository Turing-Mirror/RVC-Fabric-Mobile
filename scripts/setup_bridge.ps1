param([string]$Python = "python")
$ErrorActionPreference = "Stop"
$projectRoot = Split-Path $PSScriptRoot -Parent
& $Python -c 'import sys; assert sys.version_info >= (3, 10), "Python 3.10 or newer is required"'
if ($LASTEXITCODE -ne 0) { throw "Select Python 3.10 or newer with -Python" }
$environment = Join-Path $projectRoot '.local/bridge-venv'
if (-not (Test-Path -LiteralPath (Join-Path $environment 'Scripts/python.exe'))) {
    & $Python -m venv $environment
    if ($LASTEXITCODE -ne 0) { throw "Could not create bridge environment" }
}
& (Join-Path $environment 'Scripts/python.exe') -m pip install -r (Join-Path $projectRoot 'requirements.txt')
if ($LASTEXITCODE -ne 0) { throw "Could not install bridge dependencies" }
Write-Output "Bridge environment ready."
