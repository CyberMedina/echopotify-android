# Syncs tracked web assets from D:\SpotifyEchoShow into the Capacitor APK's offline bundle
param(
  [string]$SourceRepo = "D:\SpotifyEchoShow",
  [string]$TargetDir = "D:\SpotiEchoCapacitor\android\app\src\main\assets\spotiecho_bundle"
)

$ErrorActionPreference = "Stop"

if (Test-Path $TargetDir) {
  Remove-Item -Path $TargetDir -Recurse -Force
}
New-Item -ItemType Directory -Path $TargetDir -Force | Out-Null

$rootFiles = @("index.html", "manifest.webmanifest", "sw.js")
foreach ($f in $rootFiles) {
  $src = Join-Path $SourceRepo $f
  if (Test-Path $src) {
    Copy-Item -Path $src -Destination (Join-Path $TargetDir $f) -Force
  }
}

$srcSubdirs = @("src\css", "src\js", "src\assets")
foreach ($sub in $srcSubdirs) {
  $srcPath = Join-Path $SourceRepo $sub
  $dstPath = Join-Path $TargetDir $sub
  if (Test-Path $srcPath) {
    Copy-Item -Path $srcPath -Destination $dstPath -Recurse -Force
  }
}

$count = (Get-ChildItem -Path $TargetDir -Recurse -File).Count
$sizeKb = [math]::Round(((Get-ChildItem -Path $TargetDir -Recurse -File | Measure-Object Length -Sum).Sum / 1KB), 1)
Write-Host "Synced $count files ($sizeKb KB) into $TargetDir"
