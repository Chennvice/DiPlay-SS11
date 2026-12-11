param(
    [Parameter(Mandatory = $true)][string]$BaseApk,
    [Parameter(Mandatory = $true)][string]$SourceArchive,
    [Parameter(Mandatory = $true)][string]$SmaliJar,
    [Parameter(Mandatory = $true)][string]$BaksmaliJar
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true

if (!$env:JAVA_HOME -or !$env:ANDROID_HOME) {
    throw 'Set JAVA_HOME and ANDROID_HOME before building.'
}
$base = (Resolve-Path -LiteralPath $BaseApk).Path
$archive = (Resolve-Path -LiteralPath $SourceArchive).Path
$smali = (Resolve-Path -LiteralPath $SmaliJar).Path
$baksmali = (Resolve-Path -LiteralPath $BaksmaliJar).Path
$build = Join-Path $PSScriptRoot 'build'
$tools = Join-Path $env:ANDROID_HOME 'build-tools/30.0.3'
$android = Join-Path $env:ANDROID_HOME 'platforms/android-22/android.jar'
$java = Join-Path $env:JAVA_HOME 'bin/java.exe'
$output = Join-Path $build 'DiPlay-SS11-r15-unsigned.apk'

python (Join-Path $PSScriptRoot 'adapt.py') prepare $base $archive $java $baksmali
if ($LASTEXITCODE -ne 0) { throw "prepare failed: $LASTEXITCODE" }
$stubs = Join-Path $build 'stubs'
$classes = Join-Path $build 'java'
$dex = Join-Path $build 'java-dex'
New-Item -ItemType Directory -Force -Path $stubs,$classes,$dex | Out-Null

# Javac references these API signatures. D8 only packages the actual bridge classes.
$transport = 'package com.shilapi.xcertplay.transport; '
$kotlin = 'package kotlin.jvm.functions; '
$files = @{
    'BlockingDuplexByteStream.java' = $transport + 'public interface BlockingDuplexByteStream {}'
    'AnwPairedDevice.java' = $transport + 'public class AnwPairedDevice { public AnwPairedDevice(String address, String name) {} public String getName() { return null; } }'
    'BluetoothRfcommDuplexStream.java' = $transport + 'public class BluetoothRfcommDuplexStream implements BlockingDuplexByteStream { public BluetoothRfcommDuplexStream(android.bluetooth.BluetoothSocket socket) {} }'
    'CallbackDuplexByteStream.java' = $transport + 'public class CallbackDuplexByteStream implements BlockingDuplexByteStream { public CallbackDuplexByteStream(kotlin.jvm.functions.Function3 sender, kotlin.jvm.functions.Function0 close, int buffer, int cap) {} public boolean onBytes(byte[] bytes) {return false;} public boolean onFailure(Throwable error) {return false;} }'
    'Function0.java' = $kotlin + 'public interface Function0<R> {R invoke();}'
    'Function1.java' = $kotlin + 'public interface Function1<P,R> {R invoke(P value);}'
    'Function3.java' = $kotlin + 'public interface Function3<A,B,C,R> {R invoke(A a,B b,C c);}'
    'H52Runtime.java' = 'package com.shilapi.xcertplay.media; public class H52Runtime { public static boolean isSs11() { return false; } }'
    'CarPlayController.java' = 'package com.shilapi.xcertplay.orchestration; public class CarPlayController { public boolean sendMediaButton(int button) { return false; } }'
}
foreach ($name in $files.Keys) {
    Set-Content -LiteralPath (Join-Path $stubs $name) -Value $files[$name] -Encoding ascii
}
$stubSources = Get-ChildItem -LiteralPath $stubs -Filter '*.java' | Select-Object -ExpandProperty FullName
$bridgeSources = 'Ss11Bluetooth.java', 'Ss11StpBluetooth.java', 'Ss11GocBt.java', 'Ss11OpenBluetooth.java', 'Ss11BluetoothSettings.java', 'Ss11Controls.java' |
    ForEach-Object { Join-Path $PSScriptRoot $_ }
$bridgeDirectory = Join-Path $classes 'com\shilapi\xcertplay\transport'
if (Test-Path -LiteralPath $bridgeDirectory) {
    Get-ChildItem -LiteralPath $bridgeDirectory -Filter 'Ss11*.class' -File |
        ForEach-Object { Remove-Item -LiteralPath $_.FullName }
}
& "$env:JAVA_HOME\bin\javac.exe" -source 7 -target 7 -bootclasspath $android -encoding UTF-8 -d $classes $stubSources $bridgeSources
if ($LASTEXITCODE -ne 0) { throw "javac failed: $LASTEXITCODE" }
$bridge = Get-ChildItem -LiteralPath $bridgeDirectory -Filter 'Ss11*.class' | Select-Object -ExpandProperty FullName
& $java -cp "$tools\lib\d8.jar" com.android.tools.r8.D8 --min-api 18 --lib $android --classpath $classes --output $dex $bridge
if ($LASTEXITCODE -ne 0) { throw "d8 failed: $LASTEXITCODE" }
& $java -jar $baksmali d --api 18 -j 4 (Join-Path $dex 'classes.dex') -o (Join-Path $build 'classes5')
if ($LASTEXITCODE -ne 0) { throw "baksmali failed: $LASTEXITCODE" }
foreach ($name in 'classes2','classes5') {
    & $java -jar $smali a --api 18 -j 4 (Join-Path $build $name) -o (Join-Path $build "$name.dex")
    if ($LASTEXITCODE -ne 0) { throw "smali failed: $name" }
}
python (Join-Path $PSScriptRoot 'adapt.py') pack $base
if ($LASTEXITCODE -ne 0) { throw "pack failed: $LASTEXITCODE" }
& "$tools/zipalign.exe" -f -p 4 (Join-Path $build 'unsigned.apk') $output
if ($LASTEXITCODE -ne 0) { throw "zipalign failed: $LASTEXITCODE" }
& "$tools/zipalign.exe" -c -p 4 $output
& "$tools/aapt.exe" dump badging $output | Select-String '^package:|^sdkVersion:|^native-code:'
Get-FileHash -LiteralPath $output
