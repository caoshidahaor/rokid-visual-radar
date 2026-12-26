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

$TFL_IMPL = "$VENDOR\tflite\classes.jar"
$TFL_API = "$VENDOR\api216\classes.jar"
$TFL_SO = "$VENDOR\tflite\jni\arm64-v8a\libtensorflowlite_jni.so"
$GPU_IMPL = "$VENDOR\gpu216\classes.jar"
$GPU_API = "$VENDOR\gpuapi216\classes.jar"
$GPU_SO = "$VENDOR\gpu216\jni\arm64-v8a\libtensorflowlite_gpu_jni.so"
$TASK_IMPL = "$VENDOR\taskvision\classes.jar"
$TASK_BASE = "$VENDOR\taskbase\classes.jar"
$SUPPORT_API = "$VENDOR\supportapi\classes.jar"
$TASK_SO = "$VENDOR\taskvision\jni\arm64-v8a\libtask_vision_jni.so"
$ODML = "$VENDOR\odml\classes.jar"
$GPUPLUGIN_SO = "$VENDOR\gpuplugin\jni\arm64-v8a\libgpu_delegate_plugin.so"
foreach ($p in @($TFL_IMPL, $TFL_API, $TFL_SO, $GPU_IMPL, $GPU_API, $GPU_SO, $TASK_IMPL, $TASK_BASE, $SUPPORT_API, $TASK_SO, $ODML, $GPUPLUGIN_SO)) { if (-not (Test-Path $p)) { throw "缺少依赖: $p" } }

if (Test-Path $BUILD) { Remove-Item $BUILD -Recurse -Force }
New-Item -ItemType Directory -Force -Path "$BUILD\classes", "$BUILD\gen", "$BUILD\dex" | Out-Null

Write-Host "== 1. aapt2 compile =="
& "$BT\aapt2.exe" compile --dir "$ROOT\res" -o "$BUILD\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

Write-Host "== 2. aapt2 link =="
& "$BT\aapt2.exe" link -o "$BUILD\app-unsigned.apk" -I "$ANDROID_JAR" `
    --manifest "$ROOT\AndroidManifest.xml" `
    --min-sdk-version 28 --target-sdk-version 28 `
    --version-code 1 --version-name "1.0" `
    --java "$BUILD\gen" "$BUILD\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "== 3. javac =="
$sources = @()
$sources += Get-ChildItem "$ROOT\src" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$sources += Get-ChildItem "$BUILD\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$cp = "$ANDROID_JAR;$TFL_IMPL;$TFL_API;$GPU_IMPL;$GPU_API;$TASK_IMPL;$TASK_BASE;$SUPPORT_API;$ODML"
& "$JDK\bin\javac.exe" --release 8 -encoding UTF-8 -nowarn -d "$BUILD\classes" -classpath $cp $sources
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "== 4. d8 =="
$classFiles = @()
$classFiles += Get-ChildItem "$BUILD\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& "$BT\d8.bat" --lib "$ANDROID_JAR" --min-api 28 --output "$BUILD\dex" $classFiles $TFL_IMPL $TFL_API $GPU_IMPL $GPU_API $TASK_IMPL $TASK_BASE $SUPPORT_API $ODML
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "== 5. 打入 classes.dex + native 库 =="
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
Add-ZipFile $zip "lib/arm64-v8a/libtensorflowlite_jni.so" $TFL_SO
Add-ZipFile $zip "lib/arm64-v8a/libtensorflowlite_gpu_jni.so" $GPU_SO
Add-ZipFile $zip "lib/arm64-v8a/libtask_vision_jni.so" $TASK_SO
Add-ZipFile $zip "lib/arm64-v8a/libgpu_delegate_plugin.so" $GPUPLUGIN_SO

Get-ChildItem $MODELS -Filter *.tflite | ForEach-Object {
    Add-ZipFile $zip ("assets/models/" + $_.Name) $_.FullName
    Write-Host "  + assets/models/$($_.Name)"
}
$zip.Dispose()

Write-Host "== 6. zipalign =="
& "$BT\zipalign.exe" -f -p 4 "$BUILD\app-unsigned.apk" "$BUILD\app-aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "== 7. sign =="
Invoke-ApkSign "$BUILD\app-aligned.apk" "$ROOT\雷达基准.apk"
& "$BT\apksigner.bat" verify "$ROOT\雷达基准.apk"
Write-Host "== BUILD OK =="
Get-Item "$ROOT\雷达基准.apk" | Select-Object Name, Length
