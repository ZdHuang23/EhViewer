[CmdletBinding()]
param(
    [string]$PythonExe = "C:\Users\hachiyuki\AppData\Local\Programs\Python\Python311\python.exe",
    [switch]$InstallGpuDeps,
    [string]$WslDistro = "Ubuntu"
)

$ErrorActionPreference = "Stop"

$ProjectRoot = Split-Path -Parent $PSScriptRoot
$VenvDir = Join-Path $ProjectRoot ".venv"
$VenvPython = Join-Path $VenvDir "Scripts\python.exe"
$VendorDir = Join-Path $ProjectRoot "vendor"
$MitRepoDir = Join-Path $VendorDir "manga-image-translator"

Write-Host "=== EH Translate Server GPU Setup ===" -ForegroundColor Cyan
Write-Host "Project root: $ProjectRoot"

if (-not (Test-Path $PythonExe)) {
    throw "Python 3.11 not found at $PythonExe. Pass -PythonExe <path> to override."
}

if (-not (Test-Path $VenvPython)) {
    Write-Host "Creating Python 3.11 venv with --system-site-packages at $VenvDir ..." -ForegroundColor Yellow
    & $PythonExe -m venv --system-site-packages $VenvDir
    if ($LASTEXITCODE -ne 0) { throw "Failed to create venv" }
} else {
    Write-Host "Using existing virtual environment: $VenvDir" -ForegroundColor Green
}

Write-Host "Installing core gateway requirements (preserving system torch/numpy/cv2)..." -ForegroundColor Yellow
& $VenvPython -m pip install --upgrade-strategy only-if-needed -r (Join-Path $ProjectRoot "requirements.txt")
if ($LASTEXITCODE -ne 0) { throw "Failed to install requirements.txt" }

Write-Host "Checking CUDA PyTorch visibility inside .venv..." -ForegroundColor Yellow
& $VenvPython -c "import torch; print('torch:', torch.__version__, 'cuda:', torch.cuda.is_available()); assert torch.cuda.is_available(), 'CUDA not available in torch'"
if ($LASTEXITCODE -ne 0) {
    throw "CUDA PyTorch is not available in system site-packages. Install torch+cu128 into system Python or .venv."
}

if ($InstallGpuDeps) {
    New-Item -ItemType Directory -Force -Path $VendorDir | Out-Null

    if (-not (Test-Path $MitRepoDir)) {
        Write-Host "Cloning manga-image-translator via WSL git..." -ForegroundColor Yellow
        $DriveLetter = $ProjectRoot.Substring(0, 1).ToLower()
        $RestPath = $ProjectRoot.Substring(2).Replace("\", "/")
        $WslMitPath = "/mnt/$DriveLetter$RestPath/vendor/manga-image-translator"
        wsl -d $WslDistro -- git clone --depth 1 https://github.com/zyddnys/manga-image-translator.git $WslMitPath
        if ($LASTEXITCODE -ne 0) { throw "Failed to clone manga-image-translator via WSL git" }
    } else {
        Write-Host "Using existing manga-image-translator checkout: $MitRepoDir" -ForegroundColor Green
    }

    Write-Host "Installing missing manga-image-translator dependencies without overwriting system torch..." -ForegroundColor Yellow
    & $VenvPython -m pip install --no-deps `
        --extra-index-url https://frederik-uni.github.io/manga-image-translator-rust/python/wheels/simple/ `
        khatt==0.4.0 python-bidi==0.6.11 rusty-manga-image-translator==0.12.1
    if ($LASTEXITCODE -ne 0) { throw "Failed to install missing MIT dependencies" }

    $PthPath = Join-Path $VenvDir "Lib\site-packages\mit_vendor.pth"
    [System.IO.File]::WriteAllText($PthPath, "$MitRepoDir`n", [System.Text.UTF8Encoding]::new($false))
    Write-Host "Registered vendor path in $PthPath" -ForegroundColor Green

    & $VenvPython -c "import torch, manga_translator; print('OK:', torch.__version__, 'cuda:', torch.cuda.is_available())"
    if ($LASTEXITCODE -ne 0) { throw "Failed to import manga_translator" }
} else {
    Write-Host ""
    Write-Host "Re-run with -InstallGpuDeps to clone manga-image-translator via WSL git and install missing deps." -ForegroundColor Yellow
}

Write-Host ""
Write-Host "=== Recommended SakuraLLM GGUF & llama.cpp Layout ===" -ForegroundColor Cyan
Write-Host "  llama-server : bin\llama-cpp\llama-server.exe"
Write-Host "  GGUF model   : models\sakura-7b-qwen2.5-v1.0-q6k.gguf"
Write-Host ""
Write-Host "Launch both llama-server and the FastAPI gateway with:"
Write-Host "  powershell -ExecutionPolicy Bypass -File scripts\start_all.ps1"
