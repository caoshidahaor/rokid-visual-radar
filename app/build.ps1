$ErrorActionPreference = "Stop"
$ROOT = $PSScriptRoot
$SDK = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { Join-Path $env:LOCALAPPDATA "Android\Sdk" }
if (-not (Test-Path -LiteralPath $SDK)) { throw "Android SDK not found. Set ANDROID_HOME." }
$BT = Get-ChildItem -LiteralPath (Join-Path $SDK "build-tools") -Directory -ErrorAction SilentlyContinue | Sort-Object { try { [version]$_.Name } catch { [version]"0.0" } } -Descending | Select-Object -First 1 -ExpandProperty FullName
if (-not $BT) { throw "Android build-tools not found under $SDK\build-tools." }
$ANDROID_JAR = Get-ChildItem -LiteralPath (Join-Path $SDK "platforms") -Directory -ErrorAction SilentlyContinue | Sort-Object { try { [version]($_.Name -replace '^android-','') } catch { [version]"0.0" } } -Descending | ForEach-Object { Join-Path $_.FullName "android.jar" } | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
if (-not $ANDROID_JAR) { throw "android.jar not found. Install an Android platform in the SDK." }
if ($env:JAVA_HOME -and (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME "bin\javac.exe"))) { $JDK = $env:JAVA_HOME } else { $javac = Get-Command javac.exe -ErrorAction SilentlyContinue; if (-not $javac) { throw "JDK not found. Set JAVA_HOME." }; $JDK = Split-Path -Parent (Split-Path -Parent $javac.Source) }
$env:JAVA_HOME = $JDK
$env:PATH = "$JDK\bin;$env:PATH"
$BUILD = Join-Path $ROOT "build"
$VENDOR = if ($env:TFLITE_VENDOR) { $env:TFLITE_VENDOR } else { Join-Path (Split-Path $ROOT -Parent) "vendor" }
$MODELS = if ($env:MODELS_DIR) { $env:MODELS_DIR } else { Join-Path (Split-Path $ROOT -Parent) "models" }

function Invoke-ApkSign([string]$InApk, [string]$OutApk) {
    if ($env:ANDROID_KEYSTORE) {
        if (-not $env:ANDROID_KEYSTORE_PASS) { throw "ANDROID_KEYSTORE_PASS is required when ANDROID_KEYSTORE is set." }
        $keyPass = if ($env:ANDROID_KEY_PASS) { $env:ANDROID_KEY_PASS } else { $env:ANDROID_KEYSTORE_PASS }
        $alias = if ($env:ANDROID_KEY_ALIAS) { $env:ANDROID_KEY_ALIAS } else { "release" }
        $env:ANDROID_KEY_PASS = $keyPass
        $signArgs = @("sign", "--ks", $env:ANDROID_KEYSTORE, "--ks-key-alias", $alias, "--ks-pass", "env:ANDROID_KEYSTORE_PASS", "--key-pass", "env:ANDROID_KEY_PASS", "--out", $OutApk, $InApk)
    } else {
        Write-Host "ANDROID_KEYSTORE not set; signing with a local debug key in build\debug.keystore (not for distribution)."
        $ks = Join-Path $BUILD "debug.keystore"
        if (-not (Test-Path -LiteralPath $ks)) {
            & "$JDK\bin\keytool.exe" -genkeypair -keystore $ks -storepass android -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
            if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
        }
        $signArgs = @("sign", "--ks", $ks, "--ks-pass", "pass:android", "--key-pass", "pass:android", "--out", $OutApk, $InApk)
    }
    & "$BT\apksigner.bat" @signArgs
    if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }
    & "$BT\apksigner.bat" verify $OutApk
    if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }
}

$JARS = @(
    "$VENDOR\tflite\classes.jar",
    "$VENDOR\api216\classes.jar",
    "$VENDOR\gpu216\classes.jar",
    "$VENDOR\gpuapi216\classes.jar",
    "$VENDOR\gpuplugin\classes.jar"
)
$SOS = @(
    @{src = "$VENDOR\tflite\jni\arm64-v8a\libtensorflowlite_jni.so";      dst = "lib/arm64-v8a/libtensorflowlite_jni.so"},
    @{src = "$VENDOR\gpu216\jni\arm64-v8a\libtensorflowlite_gpu_jni.so";   dst = "lib/arm64-v8a/libtensorflowlite_gpu_jni.so"},
    @{src = "$VENDOR\gpuplugin\jni\arm64-v8a\libgpu_delegate_plugin.so";   dst = "lib/arm64-v8a/libgpu_delegate_plugin.so"}
)
foreach ($j in $JARS) { if (-not (Test-Path $j)) { throw "缺少 jar: $j" } }
foreach ($s in $SOS) { if (-not (Test-Path $s.src)) { throw "缺少 so: $($s.src)" } }

if (Test-Path $BUILD) { Remove-Item $BUILD -Recurse -Force }
New-Item -ItemType Directory -Force -Path "$BUILD\classes", "$BUILD\gen", "$BUILD\dex" | Out-Null

Write-Host "== aapt2 =="
& "$BT\aapt2.exe" compile --dir "$ROOT\res" -o "$BUILD\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }
& "$BT\aapt2.exe" link -o "$BUILD\app-unsigned.apk" -I "$ANDROID_JAR" `
    --manifest "$ROOT\AndroidManifest.xml" `
    --min-sdk-version 28 --target-sdk-version 28 `
    --version-code 1 --version-name "0.1" `
    --java "$BUILD\gen" "$BUILD\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "== javac =="
$sources = @()
$sources += Get-ChildItem "$ROOT\src" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$sources += Get-ChildItem "$BUILD\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$cp = $ANDROID_JAR + ";" + ($JARS -join ";")
& "$JDK\bin\javac.exe" --release 8 -encoding UTF-8 -nowarn -d "$BUILD\classes" -classpath $cp $sources
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "== d8 =="
$classFiles = Get-ChildItem "$BUILD\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& "$BT\d8.bat" --lib "$ANDROID_JAR" --min-api 28 --output "$BUILD\dex" $classFiles $JARS
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "== 打包 =="
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$BUILD\app-unsigned.apk", [System.IO.Compression.ZipArchiveMode]::Update)
function Add-ZipFile($zip, $entryName, $filePath) {
    $entry = $zip.CreateEntry($entryName, [System.IO.Compression.CompressionLevel]::Optimal)
    $src = [System.IO.File]::OpenRead($filePath)
    $dst = $entry.Open()
    $src.CopyTo($dst)
    $dst.Close(); $src.Close()
}
Add-ZipFile $zip "classes.dex" "$BUILD\dex\classes.dex"
foreach ($s in $SOS) { Add-ZipFile $zip $s.dst $s.src }
Add-ZipFile $zip "assets/models/effdet_lite0_int8.tflite" "$MODELS\effdet_lite0_int8.tflite"
Add-ZipFile $zip "assets/models/effdet_lite2_int8.tflite" "$MODELS\effdet_lite2_int8.tflite"
$zip.Dispose()

Write-Host "== zipalign + sign =="
& "$BT\zipalign.exe" -f -p 4 "$BUILD\app-unsigned.apk" "$BUILD\app-aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }
Invoke-ApkSign "$BUILD\app-aligned.apk" "$ROOT\视觉雷达.apk"
& "$BT\apksigner.bat" verify "$ROOT\视觉雷达.apk"
Write-Host "== BUILD OK =="
Get-Item "$ROOT\视觉雷达.apk" | Select-Object Name, Length
