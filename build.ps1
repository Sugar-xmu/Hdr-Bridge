# HdrBridge build: javac -> aapt2 link -> d8 -> dex into apk -> zipalign -> sign
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

# --- locate the toolchain ---------------------------------------------------
# ANDROID_HOME (or ANDROID_SDK_ROOT) wins; otherwise the default Windows spot.
$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (-not $sdk) { $sdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
if (-not (Test-Path $sdk)) {
    throw "Android SDK not found. Set ANDROID_HOME to your SDK directory."
}

# newest installed build-tools + newest platform that is still >= compileSdk 34
$btDir = Get-ChildItem (Join-Path $sdk 'build-tools') -Directory -ErrorAction SilentlyContinue |
    Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
if (-not $btDir) { throw "No build-tools installed under $sdk\build-tools" }
$platDir = Get-ChildItem (Join-Path $sdk 'platforms') -Directory -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -match '^android-(\d+)$' -and [int]$Matches[1] -ge 34 } |
    Sort-Object { [int]($_.Name -replace 'android-', '') } -Descending | Select-Object -First 1
if (-not $platDir) { throw "Need an android-34+ platform in $sdk\platforms (compileSdk 34)" }

$aapt2 = Join-Path $btDir.FullName 'aapt2.exe'
$d8 = Join-Path $btDir.FullName 'd8.bat'
$zipalign = Join-Path $btDir.FullName 'zipalign.exe'
$apksigner = Join-Path $btDir.FullName 'apksigner.bat'
$androidJar = Join-Path $platDir.FullName 'android.jar'

# JAVA_HOME wins; otherwise fall back to the javac on PATH
$javaHome = $env:JAVA_HOME
if (-not $javaHome) {
    $j = Get-Command javac -ErrorAction SilentlyContinue
    if ($j) { $javaHome = Split-Path (Split-Path $j.Source) }
}
if (-not $javaHome) { throw "JDK not found. Set JAVA_HOME." }
$javac = Join-Path $javaHome 'bin\javac.exe'
$keytool = Join-Path $javaHome 'bin\keytool.exe'
$env:PATH = (Join-Path $javaHome 'bin') + ';' + $env:PATH

$build = 'build'
Remove-Item $build -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Path $build, "$build\classes" | Out-Null

# 1. compile
$sources = Get-ChildItem -Recurse 'src' -Filter '*.java' | ForEach-Object FullName
& $javac -source 11 -target 11 -nowarn -classpath $androidJar `
    -d "$build\classes" @sources
if ($LASTEXITCODE -ne 0) { throw 'javac failed' }

# 2. compile resources, then link resources/manifest
& $aapt2 compile --dir res -o "$build\res.zip"
if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile failed' }
& $aapt2 link -o "$build\base.apk" -I $androidJar `
    --manifest AndroidManifest.xml "$build\res.zip"
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link failed' }

# 3. dex
$dexInput = Get-ChildItem -Recurse "$build\classes" -Filter '*.class' | ForEach-Object FullName
& $d8 --release --lib $androidJar --output $build @dexInput
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }

# 4. insert classes.dex into the apk
Add-Type -AssemblyName System.IO.Compression.FileSystem
$apkPath = (Resolve-Path "$build\base.apk").Path
$zip = [System.IO.Compression.ZipFile]::Open($apkPath, 'Update')
try {
    $entry = $zip.CreateEntry('classes.dex')
    $s = $entry.Open()
    $dex = [IO.File]::ReadAllBytes((Resolve-Path "$build\classes.dex").Path)
    $s.Write($dex, 0, $dex.Length)
    $s.Dispose()
} finally {
    $zip.Dispose()
}

# 5. align + sign
& $zipalign -f 4 $apkPath "$build\app-aligned.apk"
if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }

$ks = "$PSScriptRoot\debug.keystore"   # outside build/ so the signature stays
if (-not (Test-Path $ks)) {            # stable across rebuilds (no forced uninstall)
    & $keytool -genkeypair -keystore $ks -storepass android -keypass android `
        -alias hdrbridge -keyalg RSA -keysize 2048 -validity 10000 `
        -dname 'CN=HdrBridge' | Out-Null
}
& $apksigner sign --ks $ks --ks-pass pass:android --key-pass pass:android `
    --out "$build\HdrBridge.apk" "$build\app-aligned.apk"
if ($LASTEXITCODE -ne 0) { throw 'apksigner failed' }

& $apksigner verify --print-certs "$build\HdrBridge.apk" | Select-Object -First 3
Write-Host "OK -> $build\HdrBridge.apk"
