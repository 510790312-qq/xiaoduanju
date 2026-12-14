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
    $VersionLabel = "1.0.3"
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

# TVBox Python spider runtime: a trimmed embeddable CPython + the shared
# spider library (shared/tvbox/py) + pinned wheels for the packages
# Android provides via Chaquopy pip (requests/lxml/pycryptodome/pyquery/
# beautifulsoup4), so .py sites run on Windows without a system Python.
# Everything third-party is downloaded pinned by SHA256, never committed.
Write-Host "==> [3.6/4] Building TVBox Python host runtime (pyhost)..."
$PyHostSrc = Join-Path $Root "pyhost"
$PyDepsDir = Join-Path $Root "build\pyhost-deps"
New-Item -ItemType Directory -Force -Path $PyDepsDir | Out-Null
$PyEmbedZip = Join-Path $PyDepsDir "python-3.12.10-embed-amd64.zip"
$PyEmbedSha = "4acbed6dd1c744b0376e3b1cf57ce906f9dc9e95e68824584c8099a63025a3c3"
if (-not (Test-Path $PyEmbedZip) -or (Get-FileHash $PyEmbedZip -Algorithm SHA256).Hash.ToLowerInvariant() -ne $PyEmbedSha) {
  Invoke-WebRequest -Uri "https://www.python.org/ftp/python/3.12.10/python-3.12.10-embed-amd64.zip" -OutFile $PyEmbedZip
}
if ((Get-FileHash $PyEmbedZip -Algorithm SHA256).Hash.ToLowerInvariant() -ne $PyEmbedSha) {
  throw "pyhost embeddable Python checksum mismatch"
}
$PyHostOut = Join-Path $ReleaseDir "pyhost"
if (Test-Path $PyHostOut) { Remove-Item $PyHostOut -Recurse -Force }
New-Item -ItemType Directory -Force -Path (Join-Path $PyHostOut "python") | Out-Null
Expand-Archive -Path $PyEmbedZip -DestinationPath (Join-Path $PyHostOut "python") -Force
# Embeddable layout: point sys.path at the host library and the bundled
# wheels (host.py also inserts these, this keeps `python -c` honest).
Set-Content -Path (Join-Path $PyHostOut "python\python312._pth") -Encoding Ascii -Value @(
  "python312.zip",
  ".",
  "..",
  "..\lib",
  "..\site-packages"
)
Remove-Item (Join-Path $PyHostOut "python\python.cat") -Force -ErrorAction SilentlyContinue
Copy-Item (Join-Path $PyHostSrc "host.py") (Join-Path $PyHostOut "host.py") -Force
Copy-Item (Join-Path $PyHostSrc "shims") (Join-Path $PyHostOut "shims") -Recurse -Force
$PyLibOut = Join-Path $PyHostOut "lib"
New-Item -ItemType Directory -Force -Path $PyLibOut | Out-Null
$SharedPy = Join-Path $Root "..\shared\tvbox\py"
Copy-Item (Join-Path $SharedPy "idj_runner.py") (Join-Path $PyLibOut "idj_runner.py") -Force
Copy-Item (Join-Path $SharedPy "base") (Join-Path $PyLibOut "base") -Recurse -Force
Copy-Item (Join-Path $PyHostSrc "lib\_idj_host.py") (Join-Path $PyLibOut "_idj_host.py") -Force
# Pinned wheels (win_amd64 / cp312), transitive deps included explicitly
# so --no-deps resolution can never drift; each file is sha256-verified.
$PyWheels = @(
  @{ Spec = "requests==2.32.3"; File = "requests-2.32.3-py3-none-any.whl"; Sha = "70761cfe03c773ceb22aa2f671b4757976145175cdfca038c02654d061d6dcc6" },
  @{ Spec = "urllib3==2.8.0"; File = "urllib3-2.8.0-py3-none-any.whl"; Sha = "0cf3cae568d36aa9576b28dfb35f11328f1cb974ca7647d9475ebb86c75ac6e3" },
  @{ Spec = "certifi==2026.11.20"; File = "certifi-2026.11.20-py3-none-any.whl"; Sha = "7422df25243767b9877031a2248cb14d09ddac9beee846f4cef3d5c9191d488f" },
  @{ Spec = "charset-normalizer==3.5.3"; File = "charset_normalizer-3.5.3-cp312-cp312-win_amd64.whl"; Sha = "40b2ba91f0851aa864994b3c7022e4d96d09026717e6a72e44410d6fb3a74a13" },
  @{ Spec = "idna==3.22"; File = "idna-3.22-py3-none-any.whl"; Sha = "31a31af1332d71003834bba75d6ace36b5c68932a27e803d745d3fb0e78988e4" },
  @{ Spec = "beautifulsoup4==4.12.3"; File = "beautifulsoup4-4.12.3-py3-none-any.whl"; Sha = "b80878c9f40111313e55da8ba20bdba06d8fa3969fc68304167741bbf9e082ed" },
  @{ Spec = "soupsieve==4.1.5"; File = "soupsieve-4.1.5-py3-none-any.whl"; Sha = "dc826c879da19a5f4bac5bc326dbf02972eaae9fb63da33737ffa176112e073e" },
  @{ Spec = "lxml==5.3.0"; File = "lxml-5.3.0-cp312-cp312-win_amd64.whl"; Sha = "c1a69e58a6bb2de65902051d57fde951febad631a20a64572677a1052690482f" },
  @{ Spec = "pycryptodome==3.21.0"; File = "pycryptodome-3.21.0-cp36-abi3-win_amd64.whl"; Sha = "b7aa25fc0baa5b1d95b7633af4f5f1838467f1815442b22487426f94e0d66c53" },
  @{ Spec = "pyquery==2.0.0"; File = "pyquery-2.0.0-py3-none-any.whl"; Sha = "8dfc9b4b7c5f877d619bbae74b1898d5743f6ca248cfd5d72b504dd614da312f" },
  @{ Spec = "cssselect==1.6.0"; File = "cssselect-1.6.0-py3-none-any.whl"; Sha = "6df6eab9b264c0f2092a6e386b33610e1684a25e27925ecebe25e3d97cbf3525" }
)
$WheelDir = Join-Path $PyDepsDir "wheels"
New-Item -ItemType Directory -Force -Path $WheelDir | Out-Null
$NeedWheels = @($PyWheels | Where-Object {
  $Dest = Join-Path $WheelDir $_.File
  -not (Test-Path $Dest) -or (Get-FileHash $Dest -Algorithm SHA256).Hash.ToLowerInvariant() -ne $_.Sha
})
$BuildPython = $null
$PythonCmd = Get-Command python.exe -ErrorAction SilentlyContinue
if ($PythonCmd) { $BuildPython = $PythonCmd.Source }
if (-not $BuildPython) {
  $PyCmd = Get-Command py.exe -ErrorAction SilentlyContinue
  if ($PyCmd) { $BuildPython = $PyCmd.Source }
}
if (-not $BuildPython) {
  throw "Python 3.12 (pip) not found for pyhost wheel download; CI provides it via setup-python."
}
if ($NeedWheels.Count -gt 0) {
  $Specs = @($NeedWheels | ForEach-Object { $_.Spec })
  & $BuildPython -m pip download --only-binary=:all: --platform win_amd64 --python-version 3.12 --implementation cp --abi cp312 --no-deps -d $WheelDir @Specs
  if ($LASTEXITCODE -ne 0) { throw "pyhost wheel download failed" }
}
$SitePackages = Join-Path $PyHostOut "site-packages"
New-Item -ItemType Directory -Force -Path $SitePackages | Out-Null
foreach ($Wheel in $PyWheels) {
  $Dest = Join-Path $WheelDir $Wheel.File
  if (-not (Test-Path $Dest) -or (Get-FileHash $Dest -Algorithm SHA256).Hash.ToLowerInvariant() -ne $Wheel.Sha) {
    throw "pyhost wheel checksum mismatch: $($Wheel.File)"
  }
  & $BuildPython -m zipfile -e $Dest $SitePackages
  if ($LASTEXITCODE -ne 0) { throw "pyhost wheel extract failed: $($Wheel.File)" }
}
# Trim test suites the spiders never import.
foreach ($Trim in @("Crypto\SelfTest", "bs4\tests", "certifi\tests")) {
  Remove-Item (Join-Path $SitePackages $Trim) -Recurse -Force -ErrorAction SilentlyContinue
}
Get-ChildItem -Path $PyHostOut -Recurse -Directory -Filter "__pycache__" -ErrorAction SilentlyContinue |
  Remove-Item -Recurse -Force -ErrorAction SilentlyContinue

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
  "jarhost\lib\okhttp-4.12.0.jar",
  "pyhost\host.py",
  "pyhost\python\python.exe",
  "pyhost\python\python312.dll",
  "pyhost\lib\idj_runner.py",
  "pyhost\lib\base\spider.py",
  "pyhost\lib\_idj_host.py",
  "pyhost\site-packages\requests\__init__.py",
  "pyhost\site-packages\lxml\etree.cp312-win_amd64.pyd",
  "pyhost\site-packages\Crypto\Cipher\_raw_aes.pyd"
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
