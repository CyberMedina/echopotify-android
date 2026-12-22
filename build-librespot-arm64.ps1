$ErrorActionPreference = "Stop"

# Build librespot (ARM64 / arm64-v8a) for SpotiEcho Mobile Capacitor APK
param(
  [string]$LibrespotDir = "",
  [string]$NdkDir = "",
  [int]$Api = 30
)

$scriptRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
if (-not $LibrespotDir) {
  $subDir = Join-Path $scriptRoot "native\librespot"
  if (Test-Path (Join-Path $subDir "Cargo.toml")) {
    $LibrespotDir = $subDir
  } else {
    $LibrespotDir = "D:\SpotifyEchoShow\librespot"
  }
}

if (-not $NdkDir) {
  if ($env:ANDROID_NDK_HOME -and (Test-Path $env:ANDROID_NDK_HOME)) {
    $NdkDir = $env:ANDROID_NDK_HOME
  } else {
    $NdkDir = "D:\Android\Sdk\ndk\26.1.10909125"
  }
}

if (Test-Path "D:\rust\rustup") { $env:RUSTUP_HOME = "D:\rust\rustup" }
if (Test-Path "D:\rust\cargo")  { $env:CARGO_HOME  = "D:\rust\cargo" }
if (Test-Path "D:\tmp")         { $env:TEMP = "D:\tmp"; $env:TMP = "D:\tmp" }

$selfContained = "D:\rust\rustup\toolchains\stable-x86_64-pc-windows-gnu\lib\rustlib\x86_64-pc-windows-gnu\bin\self-contained"
$ndk = Join-Path $NdkDir "toolchains\llvm\prebuilt\windows-x86_64\bin"
if (Test-Path $selfContained) { $env:PATH = "$selfContained;$env:PATH" }
if ($env:CARGO_HOME)          { $env:PATH = "$($env:CARGO_HOME)\bin;$env:PATH" }

$env:CC_aarch64_linux_android  = "$ndk\aarch64-linux-android$Api-clang.cmd"
$env:CXX_aarch64_linux_android = "$ndk\aarch64-linux-android$Api-clang++.cmd"
$env:AR_aarch64_linux_android  = "$ndk\llvm-ar.exe"
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = "$ndk\aarch64-linux-android$Api-clang.cmd"

Push-Location $LibrespotDir
try {
  Write-Host "Building librespot from $LibrespotDir for aarch64-linux-android (API $Api)..."
  cargo build --release --target aarch64-linux-android --no-default-features --features "rustls-tls-webpki-roots,with-libmdns"
  if ($LASTEXITCODE -ne 0) { throw "cargo build failed with exit code $LASTEXITCODE" }

  $bin = Join-Path $LibrespotDir "target\aarch64-linux-android\release\librespot"
  & "$ndk\llvm-strip.exe" $bin
  if ($LASTEXITCODE -ne 0) { throw "llvm-strip failed" }

  $dest = Join-Path $scriptRoot "android\app\src\main\jniLibs\arm64-v8a"
  New-Item -ItemType Directory -Force $dest | Out-Null
  Copy-Item -Force $bin (Join-Path $dest "liblibrespot.so")

  Get-Item (Join-Path $dest "liblibrespot.so") | Select-Object FullName, Length
} finally {
  Pop-Location
}
