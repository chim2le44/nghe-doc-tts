$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
$libsDir = Join-Path $repoRoot "app\libs"
New-Item -ItemType Directory -Force -Path $libsDir | Out-Null
$aarPath = Join-Path $libsDir "sherpa-onnx-static-link-onnxruntime-1.13.8.aar"
if (-not (Test-Path $aarPath)) {
    $url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.8/sherpa-onnx-static-link-onnxruntime-1.13.8.aar"
    Write-Host "Downloading $url ..."
    curl.exe -L --retry 3 -o $aarPath $url
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to download sherpa-onnx AAR"
    }
}
Write-Host "Ready: $aarPath"
