$ErrorActionPreference = 'Stop'

$RepoRoot = Split-Path -Parent $PSScriptRoot
$SrcDir = Join-Path $RepoRoot 'build\sea-g2p-src'
$SdkRoot = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
$NdkBin = Join-Path $SdkRoot 'ndk\28.2.13676358\toolchains\llvm\prebuilt\windows-x86_64\bin'

$Clang = Join-Path $NdkBin 'aarch64-linux-android26-clang.cmd'
$Ar = Join-Path $NdkBin 'llvm-ar.exe'
$Strip = Join-Path $NdkBin 'llvm-strip.exe'
if (-not (Test-Path $Clang)) { throw "Android NDK clang not found at: $Clang" }
if (-not (Test-Path $Ar)) { throw "Android NDK llvm-ar not found at: $Ar" }

if (-not (Test-Path (Join-Path $SrcDir '.git'))) {
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $SrcDir) | Out-Null
    git clone --depth 1 --branch v0.10.0 https://github.com/pnnbao97/sea-g2p.git $SrcDir
    if ($LASTEXITCODE -ne 0) { throw "git clone failed with exit code $LASTEXITCODE" }
}

$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = $Clang
$env:CC_aarch64_linux_android = $Clang
$env:AR_aarch64_linux_android = $Ar
$CargoHome = if ($env:CARGO_HOME) { $env:CARGO_HOME } else { Join-Path $env:USERPROFILE '.cargo' }
$RemapFlags = "--remap-path-prefix=$CargoHome=/cargo --remap-path-prefix=$env:USERPROFILE=/user --remap-path-prefix=$SrcDir=/src"
$env:RUSTFLAGS = if ($env:RUSTFLAGS) { "$env:RUSTFLAGS $RemapFlags" } else { $RemapFlags }

Push-Location $SrcDir
try {
    cargo build --release --target aarch64-linux-android --no-default-features --features capi
    if ($LASTEXITCODE -ne 0) { throw "cargo build failed with exit code $LASTEXITCODE" }
} finally {
    Pop-Location
}

$SoSrc = Join-Path $SrcDir 'target\aarch64-linux-android\release\libsea_g2p_rs.so'
$HeaderSrc = Join-Path $SrcDir 'include\sea_g2p.h'
$SoDstDir = Join-Path $RepoRoot 'app\src\main\jniLibs\arm64-v8a'
$HeaderDstDir = Join-Path $RepoRoot 'app\src\main\cpp\include'

if (-not (Test-Path $SoSrc)) { throw "Built library not found at: $SoSrc" }
if (-not (Test-Path $HeaderSrc)) { throw "C header not found at: $HeaderSrc" }

New-Item -ItemType Directory -Force -Path $SoDstDir | Out-Null
New-Item -ItemType Directory -Force -Path $HeaderDstDir | Out-Null

$SoDstPath = Join-Path $SoDstDir 'libsea_g2p_rs.so'
Copy-Item -Force $SoSrc $SoDstPath
if (Test-Path $Strip) {
    & $Strip --strip-unneeded $SoDstPath
    if ($LASTEXITCODE -ne 0) { throw "llvm-strip failed with exit code $LASTEXITCODE" }
}
Copy-Item -Force $HeaderSrc (Join-Path $HeaderDstDir 'sea_g2p.h')

Write-Host "Copied libsea_g2p_rs.so -> $SoDstDir"
Write-Host "Copied sea_g2p.h -> $HeaderDstDir"
