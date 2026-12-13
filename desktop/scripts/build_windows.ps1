param(
  [string]$OutDir = "",
  [string]$VersionLabel = "",
  [switch]$SkipInstaller
)

$ErrorActionPreference = "Stop"

$Root = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
if ([string]::IsNullOrWhiteSpace($OutDir)) {
  $OutDir = Join-Path $Root "dist"
}
if ([string]::IsNullOrWhiteSpace($VersionLabel)) {
  $pubspec = Get-Content (Join-Path $Root "pubspec.yaml")
  $verLine = $pubspec | Where-Object { $_ -match '^version:\s*(.+)$' } | Select-Object -First 1
  if ($verLine -match '^version:\s*([^+\s]+)') {
    $VersionLabel = $Matches[1]
  } else {
    $VersionLabel = "1.0.0"
  }
}
$VersionLabel = $VersionLabel.TrimStart('v')

Write-Host "==> [1/4] Building Rust idj_core.dll (release)..."
Push-Location (Join-Path $Root "rust")
try {
  cargo test --locked
  if ($LASTEXITCODE -ne 0) { throw "cargo test failed" }
  cargo build --locked --release
  if ($LASTEXITCODE -ne 0) { throw "cargo build --release failed" }
} finally {
  Pop-Location
}

$DllSrc = Join-Path $Root "rust\target\release\idj_core.dll"
if (-not (Test-Path $DllSrc)) {
  throw "Expected Rust library not found at $DllSrc"
}

Write-Host "==> [2/4] Building Flutter Windows x64 release app..."
Push-Location $Root
try {
  flutter pub get
  if ($LASTEXITCODE -ne 0) { throw "flutter pub get failed" }
  $BuiltOk = $false
  for ($attempt = 1; $attempt -le 3; $attempt++) {
    flutter build windows --release
    if ($LASTEXITCODE -eq 0) {
      $BuiltOk = $true
      break
    }
    Write-Warning "flutter build windows --release failed (attempt $attempt/3); cleaning cached media_kit archives before retry..."
    Get-ChildItem -Path (Join-Path $Root "build\windows\x64") -Include "*.7z","*.zip" -File -ErrorAction SilentlyContinue | Remove-Item -Force -ErrorAction SilentlyContinue
    if ($attempt -lt 3) {
      Start-Sleep -Seconds ($attempt * 10)
    }
  }
  if (-not $BuiltOk) { throw "flutter build windows --release failed after 3 attempts" }
} finally {
  Pop-Location
}

$ReleaseDir = Join-Path $Root "build\windows\x64\runner\Release"
$ExePath = Join-Path $ReleaseDir "Xduanju.exe"
if (-not (Test-Path $ExePath)) {
  throw "Expected executable not found at $ExePath"
}

Write-Host "==> [3/4] Staging idj_core.dll alongside Xduanju.exe..."
Copy-Item -Path $DllSrc -Destination (Join-Path $ReleaseDir "idj_core.dll") -Force

# TVBox JAR spider runtime: a trimmed JRE + dex2jar + android/catvod stubs
# (desktop/jarhost) so csp_ JAR sites run on Windows without a system Java.
# Third-party jars are downloaded pinned by SHA256, never committed.
Write-Host "==> [3.5/4] Building TVBox JAR host runtime (jarhost)..."
$JavaHome = $env:JAVA_HOME
if ([string]::IsNullOrWhiteSpace($JavaHome) -or -not (Test-Path (Join-Path $JavaHome "bin\javac.exe"))) {
  $JavacCmd = Get-Command javac.exe -ErrorAction SilentlyContinue
  if ($JavacCmd) { $JavaHome = Split-Path (Split-Path $JavacCmd.Source) }
}
if ([string]::IsNullOrWhiteSpace($JavaHome) -or -not (Test-Path (Join-Path $JavaHome "bin\jlink.exe"))) {
  throw "JDK 17 (javac/jlink) not found; set JAVA_HOME. CI provides it via setup-java."
}
$JarHostSrc = Join-Path $Root "jarhost\src"
$DepsDir = Join-Path $Root "build\jarhost-deps"
$LibDir = Join-Path $DepsDir "lib"
New-Item -ItemType Directory -Force -Path $LibDir | Out-Null
$PinnedDeps = @(
  @{ Url = "https://repo1.maven.org/maven2/com/squareup/okhttp3/okhttp/4.12.0/okhttp-4.12.0.jar"; Sha = "b1050081b14bb7a3a7e55a4d3ef01b5dcfabc453b4573a4fc019767191d5f4e0" },
  @{ Url = "https://repo1.maven.org/maven2/com/squareup/okio/okio-jvm/3.6.0/okio-jvm-3.6.0.jar"; Sha = "67543f0736fc422ae927ed0e504b98bc5e269fda0d3500579337cb713da28412" },
  @{ Url = "https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/1.8.21/kotlin-stdlib-1.8.21.jar"; Sha = "042a1cd1ac976cdcfe5eb63f1d8e0b0b892c9248e15a69c8cfba495d546ea52a" },
  @{ Url = "https://repo1.maven.org/maven2/com/google/code/gson/gson/2.11.0/gson-2.11.0.jar"; Sha = "57928d6e5a6edeb2abd3770a8f95ba44dce45f3b23b7a9dc2b309c581552a78b" },
  @{ Url = "https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar"; Sha = "3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed" },
  @{ Url = "https://repo1.maven.org/maven2/org/jsoup/jsoup/1.17.2/jsoup-1.17.2.jar"; Sha = "f60b33b38e9d7ac93eaaa68a6c70f706bb99036494b2e2add2bfee11d09ac6f5" }
)
foreach ($Dep in $PinnedDeps) {
  $Name = Split-Path $Dep.Url -Leaf
  $Dest = Join-Path $LibDir $Name
  if (-not (Test-Path $Dest) -or (Get-FileHash $Dest -Algorithm SHA256).Hash.ToLowerInvariant() -ne $Dep.Sha) {
    Invoke-WebRequest -Uri $Dep.Url -OutFile $Dest
  }
  if ((Get-FileHash $Dest -Algorithm SHA256).Hash.ToLowerInvariant() -ne $Dep.Sha) {
    throw "jarhost dependency checksum mismatch: $Name"
  }
}
# dex2jar (Apache-2.0): only the dex->class conversion jars are bundled,
# not the 13MB icu4j / antlr smali tooling.
$DexZip = Join-Path $DepsDir "dex-tools-v2.4.zip"
$DexSha = "ee7c45eb3c1d2474a6145d8d447e651a736a22d9664b6d3d3be5a5a817dda23a"
if (-not (Test-Path $DexZip) -or (Get-FileHash $DexZip -Algorithm SHA256).Hash.ToLowerInvariant() -ne $DexSha) {
  Invoke-WebRequest -Uri "https://github.com/pxb1988/dex2jar/releases/download/v2.4/dex-tools-v2.4.zip" -OutFile $DexZip
}
if ((Get-FileHash $DexZip -Algorithm SHA256).Hash.ToLowerInvariant() -ne $DexSha) {
  throw "dex-tools checksum mismatch"
}
$DexExtract = Join-Path $DepsDir "dex-tools"
if (-not (Test-Path (Join-Path $DexExtract "dex-tools-v2.4\lib\dex-tools-v2.4.jar"))) {
  Expand-Archive -Path $DexZip -DestinationPath $DexExtract -Force
}
foreach ($DexJar in @("dex-tools-v2.4.jar", "dex-translator-v2.4.jar", "dex-reader-v2.4.jar", "dex-reader-api-v2.4.jar", "dex-ir-v2.4.jar", "asm-9.5.jar", "asm-tree-9.5.jar", "asm-analysis-9.5.jar", "asm-commons-9.5.jar", "asm-util-9.5.jar")) {
  Copy-Item (Join-Path $DexExtract "dex-tools-v2.4\lib\$DexJar") (Join-Path $LibDir $DexJar) -Force
}
$ClassesDir = Join-Path $DepsDir "classes"
if (Test-Path $ClassesDir) { Remove-Item $ClassesDir -Recurse -Force }
New-Item -ItemType Directory -Force -Path $ClassesDir | Out-Null
$Sources = Get-ChildItem -Path $JarHostSrc -Recurse -Filter "*.java" | ForEach-Object { $_.FullName }
if ($Sources.Count -eq 0) { throw "No jarhost sources under $JarHostSrc" }
& (Join-Path $JavaHome "bin\javac.exe") --release 8 -encoding UTF-8 -cp (Join-Path $LibDir "*") -d $ClassesDir @Sources
if ($LASTEXITCODE -ne 0) { throw "jarhost javac failed" }
$JarHostOut = Join-Path $ReleaseDir "jarhost"
if (Test-Path $JarHostOut) { Remove-Item $JarHostOut -Recurse -Force }
New-Item -ItemType Directory -Force -Path (Join-Path $JarHostOut "lib") | Out-Null
& (Join-Path $JavaHome "bin\jar.exe") --create --file (Join-Path $JarHostOut "host.jar") --main-class host.Main -C $ClassesDir .
if ($LASTEXITCODE -ne 0) { throw "jarhost jar packaging failed" }
Copy-Item (Join-Path $LibDir "*.jar") (Join-Path $JarHostOut "lib") -Force
& (Join-Path $JavaHome "bin\jlink.exe") --add-modules "java.base,java.desktop,java.logging,java.management,java.naming,java.net.http,java.scripting,java.sql,java.xml,jdk.charsets,jdk.crypto.ec,jdk.localedata,jdk.unsupported,jdk.zipfs" --strip-debug --no-header-files --no-man-pages --compress=2 --output (Join-Path $JarHostOut "jre")
if ($LASTEXITCODE -ne 0) { throw "jarhost jlink failed" }

# A successful build on a developer/CI machine can hide missing runtime files.
# Reject incomplete portable bundles before publishing them to clean Windows PCs.
$RequiredFiles = @(
  "Xduanju.exe",
  "idj_core.dll",
  "flutter_windows.dll",
  "libmpv-2.dll",
  "msvcp140.dll",
  "vcruntime140.dll",
  "vcruntime140_1.dll",
  "data\icudtl.dat",
  "data\app.so",
  "data\flutter_assets\AssetManifest.bin",
  "jarhost\host.jar",
  "jarhost\jre\bin\java.exe",
  "jarhost\lib\dex-translator-v2.4.jar",
  "jarhost\lib\okhttp-4.12.0.jar"
)
foreach ($RequiredFile in $RequiredFiles) {
  if (-not (Test-Path -LiteralPath (Join-Path $ReleaseDir $RequiredFile) -PathType Leaf)) {
    throw "Portable Windows bundle is missing required file: $RequiredFile"
  }
}

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$ZipName = "Xduanju-$VersionLabel-windows-x64.zip"
$ZipPath = Join-Path $OutDir $ZipName
if (Test-Path $ZipPath) {
  Remove-Item $ZipPath -Force
}

Write-Host "==> [4/5] Packaging portable ZIP: $ZipPath ..."
$StageRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("idj_win_stage_" + [System.Guid]::NewGuid().ToString("N"))
$AppFolder = Join-Path $StageRoot "Xduanju-$VersionLabel-windows-x64"
New-Item -ItemType Directory -Force -Path $AppFolder | Out-Null
try {
  Copy-Item -Path (Join-Path $ReleaseDir "*") -Destination $AppFolder -Recurse -Force
  Compress-Archive -Path $AppFolder -DestinationPath $ZipPath -CompressionLevel Optimal
} finally {
  if (Test-Path $StageRoot) {
    Remove-Item $StageRoot -Recurse -Force
  }
}

$Hash = (Get-FileHash -Path $ZipPath -Algorithm SHA256).Hash.ToLowerInvariant()
Set-Content -Path "$ZipPath.sha256" -Value "$Hash  $ZipName" -Encoding Ascii
Write-Host "==> Created Windows portable package: $ZipPath (SHA256: $Hash)"

if (-not $SkipInstaller) {
  Write-Host "==> [5/5] Building Windows installer EXE (Inno Setup)..."
  $IsccCmd = Get-Command iscc.exe -ErrorAction SilentlyContinue
  $IsccPath = if ($IsccCmd) { $IsccCmd.Source } else { "" }
  if (-not $IsccPath) {
    foreach ($Candidate in @(
      "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe",
      "${env:ProgramFiles}\Inno Setup 6\ISCC.exe",
      "${env:LOCALAPPDATA}\Programs\Inno Setup 6\ISCC.exe"
    )) {
      if (Test-Path -LiteralPath $Candidate -PathType Leaf) {
        $IsccPath = $Candidate
        break
      }
    }
  }
  if (-not $IsccPath) {
    throw "Inno Setup compiler (ISCC.exe) not found. Install Inno Setup 6 or pass -SkipInstaller."
  }

  $InstallerBase = "Xduanju-$VersionLabel-windows-x64-setup"
  $InstallerName = "$InstallerBase.exe"
  $InstallerPath = Join-Path $OutDir $InstallerName
  if (Test-Path $InstallerPath) {
    Remove-Item $InstallerPath -Force
  }

  $InstallerStage = Join-Path ([System.IO.Path]::GetTempPath()) ("idj_win_inst_" + [System.Guid]::NewGuid().ToString("N"))
  New-Item -ItemType Directory -Force -Path $InstallerStage | Out-Null
  try {
    Copy-Item -Path (Join-Path $ReleaseDir "*") -Destination $InstallerStage -Recurse -Force
    Set-Content -Path (Join-Path $InstallerStage ".iduanju-installed") -Value $VersionLabel -Encoding Ascii
    $IssPath = Join-Path $PSScriptRoot "installer.iss"
    & $IsccPath "/DAppVersion=$VersionLabel" "/DSourceDir=$InstallerStage" "/DOutputDir=$OutDir" "/DOutputBaseName=$InstallerBase" $IssPath
    if ($LASTEXITCODE -ne 0) { throw "ISCC.exe failed with exit code $LASTEXITCODE" }
  } finally {
    if (Test-Path $InstallerStage) {
      Remove-Item $InstallerStage -Recurse -Force
    }
  }

  if (-not (Test-Path -LiteralPath $InstallerPath -PathType Leaf)) {
    throw "Expected installer executable not found at $InstallerPath"
  }
  $InstallerHash = (Get-FileHash -Path $InstallerPath -Algorithm SHA256).Hash.ToLowerInvariant()
  Set-Content -Path "$InstallerPath.sha256" -Value "$InstallerHash  $InstallerName" -Encoding Ascii
  Write-Host "==> Created Windows installer: $InstallerPath (SHA256: $InstallerHash)"
}
