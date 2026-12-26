[CmdletBinding()]
param(
    [string]$EnvFile = "",
    [string]$ModelPath = "",
    [int]$LlamaPort = 8080,
    [int]$ContextSize = 4096,
    [int]$GpuLayers = 99,
    [int]$WaitTimeoutSec = 120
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

$LlamaExe = Join-Path $ProjectRoot "bin\llama-cpp\llama-server.exe"
if (-not (Test-Path $LlamaExe)) {
    throw "llama-server.exe not found at $LlamaExe"
}

if (-not $ModelPath) {
    $ModelsDir = Join-Path $ProjectRoot "models"
    $Preferred14B = Join-Path $ModelsDir "sakura-14b-qwen3-v2.0beta1-iq4xs.gguf"
    $Preferred7B = Join-Path $ModelsDir "sakura-7b-qwen2.5-v1.0-q6k.gguf"
    if (Test-Path $Preferred14B) {
        $ModelPath = $Preferred14B
    } elseif (Test-Path $Preferred7B) {
        $ModelPath = $Preferred7B
    } else {
        $Found = Get-ChildItem -Path $ModelsDir -Filter "sakura*.gguf" -ErrorAction SilentlyContinue | Select-Object -First 1
        if (-not $Found) {
            $Found = Get-ChildItem -Path $ModelsDir -Filter "*.gguf" -ErrorAction SilentlyContinue | Select-Object -First 1
        }
        if ($Found) {
            $ModelPath = $Found.FullName
        } else {
            throw "No GGUF model found in $ModelsDir. Pass -ModelPath <path>."
        }
    }
}

if (-not (Test-Path $ModelPath)) {
    throw "Model file not found: $ModelPath"
}

$VenvPython = Join-Path $ProjectRoot ".venv\Scripts\python.exe"
if (-not (Test-Path $VenvPython)) {
    throw "Virtualenv Python not found at $VenvPython. Run scripts/setup_gpu_engine.ps1 first."
}

$bindHost = if ($env:EH_TRANSLATE_HOST) { $env:EH_TRANSLATE_HOST } else { "0.0.0.0" }
$bindPort = if ($env:EH_TRANSLATE_PORT) { $env:EH_TRANSLATE_PORT } else { "5050" }
$modelAlias = if ($env:EH_TRANSLATE_LLM_MODEL) { $env:EH_TRANSLATE_LLM_MODEL } else { "sakura-14b" }

$LlamaProc = $null
try {
    Write-Host "Starting llama-server on http://127.0.0.1:${LlamaPort} with $ModelPath ..." -ForegroundColor Cyan
    $LlamaArgs = @(
        "-m", "`"$ModelPath`"",
        "--host", "127.0.0.1",
        "--port", "$LlamaPort",
        "-ngl", "$GpuLayers",
        "-c", "$ContextSize",
        "--reasoning", "off",
        "--alias", "$modelAlias"
    )
    $LlamaProc = Start-Process -FilePath $LlamaExe -ArgumentList $LlamaArgs -PassThru -NoNewWindow

    $ModelsUrl = "http://127.0.0.1:${LlamaPort}/v1/models"
    $Deadline = (Get-Date).AddSeconds($WaitTimeoutSec)
    $Ready = $false
    Write-Host "Waiting for $ModelsUrl ..." -ForegroundColor Yellow
    while ((Get-Date) -lt $Deadline) {
        if ($LlamaProc.HasExited) {
            throw "llama-server exited prematurely with code $($LlamaProc.ExitCode)."
        }
        try {
            $Resp = Invoke-WebRequest -Uri $ModelsUrl -UseBasicParsing -TimeoutSec 3
            if ($Resp.StatusCode -eq 200) {
                $Ready = $true
                break
            }
        } catch {
            Start-Sleep -Milliseconds 500
        }
    }
    if (-not $Ready) {
        throw "Timed out waiting for llama-server at $ModelsUrl after ${WaitTimeoutSec}s."
    }

    Write-Host "llama-server is ready! Starting EH Translate Server on http://${bindHost}:${bindPort} (engine=$($env:EH_TRANSLATE_ENGINE)) ..." -ForegroundColor Green
    if (-not $env:NO_PROXY) {
        $env:NO_PROXY = "127.0.0.1,localhost"
    } elseif ($env:NO_PROXY -notmatch "127\.0\.0\.1") {
        $env:NO_PROXY = "$($env:NO_PROXY),127.0.0.1,localhost"
    }
    Set-Location $ProjectRoot
    & $VenvPython -m uvicorn app.main:app --host $bindHost --port $bindPort
} finally {
    if ($null -ne $LlamaProc -and -not $LlamaProc.HasExited) {
        Write-Host "Stopping llama-server (PID $($LlamaProc.Id))..." -ForegroundColor Yellow
        Stop-Process -Id $LlamaProc.Id -Force -ErrorAction SilentlyContinue
    }
}
