# Windows PowerShell setup for official droidrun/mobilerun CLI with Sarvam AI
$ErrorActionPreference = "Stop"

Write-Host "=== Mobilerun + Sarvam AI Local CLI Setup ==="
if (-not $env:SARVAM_API_KEY) {
    Write-Host "NOTE: Set `$env:SARVAM_API_KEY before running mobilerun."
}

pip install --upgrade "mobilerun @ git+https://github.com/droidrun/mobilerun.git"
Write-Host "Running mobilerun setup..."
mobilerun setup

Write-Host "Checking Portal connection..."
mobilerun ping

Write-Host "Ready! Run a task with:"
Write-Host '  mobilerun run "Open YouTube and search for OM songs" --config mobilerun-sarvam/config.yaml'
