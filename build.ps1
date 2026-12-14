param(
    [switch]$SkipTests,
    [string]$JdkBin = '',
    [string]$SdkDir = ''
)
$ErrorActionPreference = 'Stop'

$projDir = Split-Path -Parent $MyInvocation.MyCommand.Path
if (-not $JdkBin) {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\javac.exe'))) {
        $JdkBin = Join-Path $env:JAVA_HOME 'bin'
    } else {
        $javacCmd = Get-Command javac.exe -ErrorAction SilentlyContinue
        if ($javacCmd) { $JdkBin = Split-Path -Parent $javacCmd.Source }
    }
}
if (-not $JdkBin -or -not (Test-Path (Join-Path $JdkBin 'javac.exe'))) {
    throw 'JDK 17 not found. Set JAVA_HOME or pass -JdkBin <path-to-jdk-bin>.'
}
if (-not $SdkDir) {
    foreach ($cand in @($env:ANDROID_SDK_ROOT, $env:ANDROID_HOME, (Join-Path $env:LOCALAPPDATA 'Android\Sdk'), 'D:\android-sdk')) {
        if ($cand -and (Test-Path (Join-Path $cand 'platforms\android-34\android.jar'))) {
            $SdkDir = $cand
            break
        }
    }
}
if (-not $SdkDir) { throw 'Android SDK 34 not found. Set ANDROID_SDK_ROOT or pass -SdkDir.' }
$btDir = Join-Path $SdkDir 'build-tools\34.0.0'
$androidJar = Join-Path $SdkDir 'platforms\android-34\android.jar'

$javac = Join-Path $jdkBin 'javac.exe'
$java = Join-Path $jdkBin 'java.exe'
$jar = Join-Path $jdkBin 'jar.exe'
$keytool = Join-Path $jdkBin 'keytool.exe'
$aapt2 = Join-Path $btDir 'aapt2.exe'
$d8 = Join-Path $btDir 'd8.bat'
$zipalign = Join-Path $btDir 'zipalign.exe'
$apksigner = Join-Path $btDir 'apksigner.bat'

$stage = Join-Path $env:TEMP 'hermesvoice-build'
if (Test-Path $stage) { Remove-Item -Recurse -Force $stage }
New-Item -ItemType Directory -Force -Path $stage | Out-Null

# Stage pure-ASCII inputs for aapt2/d8 (Windows aapt2 rejects Cyrillic paths)
Copy-Item -Recurse -Force (Join-Path $projDir 'res') (Join-Path $stage 'res')
Copy-Item -Recurse -Force (Join-Path $projDir 'src') (Join-Path $stage 'src')
Copy-Item -Force (Join-Path $projDir 'AndroidManifest.xml') (Join-Path $stage 'AndroidManifest.xml')

if (-not $SkipTests) {
    Write-Host '==> Running pure-JVM core unit tests...'
    $testOut = Join-Path $stage 'test-classes'
    New-Item -ItemType Directory -Force -Path $testOut | Out-Null
    Copy-Item -Recurse -Force (Join-Path $projDir 'tests') (Join-Path $stage 'tests')
    $coreSrc = @(Get-ChildItem (Join-Path $stage 'src\com\hermesvoice\app\core') -Filter '*.java' | ForEach-Object { $_.FullName })
    $testSrc = @(Get-ChildItem (Join-Path $stage 'tests') -Recurse -Filter '*.java' | ForEach-Object { $_.FullName })
    $testList = Join-Path $stage 'test-sources.txt'
    Set-Content -Encoding ASCII -Path $testList -Value ($coreSrc + $testSrc)
    & $javac -encoding UTF-8 -d $testOut "@$testList"
    if ($LASTEXITCODE -ne 0) { throw 'Core test javac failed' }
    & $java -cp $testOut com.hermesvoice.app.core.VoiceCoreSelfTest
    if ($LASTEXITCODE -ne 0) { throw 'Core self-test failed' }
}

$genDir = Join-Path $stage 'gen'
$objDir = Join-Path $stage 'obj'
$dexDir = Join-Path $stage 'dex'
$resZip = Join-Path $stage 'res.zip'
$baseApk = Join-Path $stage 'base.apk'
$alignedApk = Join-Path $stage 'aligned.apk'
New-Item -ItemType Directory -Force -Path $genDir, $objDir, $dexDir | Out-Null

Write-Host '==> Compiling Android resources (aapt2)...'
& $aapt2 compile --dir (Join-Path $stage 'res') -o $resZip
if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile failed' }

& $aapt2 link -o $baseApk -I $androidJar --manifest (Join-Path $stage 'AndroidManifest.xml') --java $genDir --auto-add-overlay $resZip
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link failed' }

Write-Host '==> Compiling Java 17 sources...'
$allJava = @()
$allJava += @(Get-ChildItem (Join-Path $stage 'src') -Recurse -Filter '*.java' | ForEach-Object { $_.FullName })
$allJava += @(Get-ChildItem $genDir -Recurse -Filter '*.java' | ForEach-Object { $_.FullName })
$srcList = Join-Path $stage 'app-sources.txt'
Set-Content -Encoding ASCII -Path $srcList -Value $allJava
& $javac -encoding UTF-8 --release 11 -classpath $androidJar -d $objDir "@$srcList"
if ($LASTEXITCODE -ne 0) { throw 'Android javac failed' }

Write-Host '==> Building DEX (d8)...'
$classFiles = @(Get-ChildItem $objDir -Recurse -Filter '*.class' | ForEach-Object { $_.FullName })
$env:JAVA_HOME = Split-Path -Parent $jdkBin
& $d8 --min-api 26 --lib $androidJar --output $dexDir $classFiles
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }

Write-Host '==> Packaging, zipaligning, signing APK...'
Push-Location $dexDir
& $jar uf $baseApk 'classes.dex'
Pop-Location
if ($LASTEXITCODE -ne 0) { throw 'jar uf classes.dex failed' }

& $zipalign -f -p 4 $baseApk $alignedApk
if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }

$ksPath = if ($env:HV_KEYSTORE_PATH) { $env:HV_KEYSTORE_PATH } else { Join-Path $env:USERPROFILE '.hermesvoice-keystore.jks' }
$ksPass = if ($env:HV_KEYSTORE_PASS) { $env:HV_KEYSTORE_PASS } else { 'changeit-local-dev' }
if (-not (Test-Path $ksPath)) {
    & $keytool -genkeypair -v -keystore $ksPath -storepass $ksPass -keypass $ksPass `
        -alias hermesvoice -keyalg RSA -keysize 2048 -validity 10000 `
        -dname 'CN=HermesVoice, OU=Personal, O=HermesVoice, L=Local, S=Local, C=RU'
    if ($LASTEXITCODE -ne 0) { throw 'keytool failed' }
}

$distDir = Join-Path $projDir 'dist'
New-Item -ItemType Directory -Force -Path $distDir | Out-Null
$finalApk = Join-Path $stage 'hermes-voice.apk'

& $apksigner sign --ks $ksPath --ks-pass "pass:$ksPass" --key-pass "pass:$ksPass" --ks-key-alias hermesvoice --out $finalApk $alignedApk
if ($LASTEXITCODE -ne 0) { throw 'apksigner sign failed' }

& $apksigner verify --verbose $finalApk
if ($LASTEXITCODE -ne 0) { throw 'apksigner verify failed' }

$outApk = Join-Path $distDir 'hermes-voice.apk'
Copy-Item -Force $finalApk $outApk
$szKb = [Math]::Round((Get-Item $outApk).Length / 1024, 1)
Write-Host "BUILD_OK: $outApk ($szKb KB)"
