[CmdletBinding()]
param(
    [string]$EnvFile = ""
)

$ErrorActionPreference = "Stop"

$ProjectRoot = Split-Path -Parent $PSScriptRoot
if (-not $EnvFile) {
    $EnvFile = Join-Path $ProjectRoot ".env"
}

if (Test-Path $EnvFile) {
    Write-Host "Loading environment from $EnvFile" -ForegroundColor Cyan
    Get-Content $EnvFile -Encoding UTF8 | ForEach-Object {
        $line = $_.Trim()
        if (-not $line -or $line.StartsWith("#")) { return }
        $idx = $line.IndexOf("=")
        if ($idx -lt 1) { return }
        $key = $line.Substring(0, $idx).Trim()
        $val = $line.Substring($idx + 1).Trim()
        if (($val.StartsWith('"') -and $val.EndsWith('"')) -or ($val.StartsWith("'") -and $val.EndsWith("'"))) {
            $val = $val.Substring(1, $val.Length - 2)
        }
        [Environment]::SetEnvironmentVariable($key, $val, "Process")
    }
}

$VenvActivate = Join-Path $ProjectRoot ".venv\Scripts\Activate.ps1"
if (Test-Path $VenvActivate) {
    . $VenvActivate
} else {
    Write-Warning ".venv not found at $VenvActivate. Using system Python."
}

$bindHost = if ($env:EH_TRANSLATE_HOST) { $env:EH_TRANSLATE_HOST } else { "0.0.0.0" }
$bindPort = if ($env:EH_TRANSLATE_PORT) { $env:EH_TRANSLATE_PORT } else { "5050" }

Write-Host "Starting EH Translate Server on http://${bindHost}:${bindPort} (engine=$($env:EH_TRANSLATE_ENGINE))" -ForegroundColor Green
Write-Host "Tip: To allow LAN/Tailscale inbound access on Windows Firewall, run as Admin:" -ForegroundColor DarkGray
Write-Host "  New-NetFirewallRule -DisplayName 'EH Translate Server' -Direction Inbound -Protocol TCP -LocalPort $bindPort -Action Allow" -ForegroundColor DarkGray

# Firewall rule example (run once in elevated PowerShell if needed):
# New-NetFirewallRule -DisplayName "EH Translate Server" -Direction Inbound -Protocol TCP -LocalPort 5050 -Action Allow

Set-Location $ProjectRoot
python -m uvicorn app.main:app --host $bindHost --port $bindPort
