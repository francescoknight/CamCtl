# Compila e firma CamCtl.apk. Uso: .\build.ps1 [-Install] [-Serial <seriale adb>]
# Servono JDK 17+, Android SDK (platform 33, build-tools 33.0.2) e, accanto a questo file e fuori da git:
#   camctl.keystore  chiave di firma     keystore.pass  la sua password
param(
    [string]$Sdk = $(if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:TEMP\opencode\android-sdk" }),
    [string]$Serial,
    [switch]$Install
)
$ErrorActionPreference = "Stop"
$bt = "$Sdk\build-tools\33.0.2"
$androidJar = "$Sdk\platforms\android-33\android.jar"
$out = Join-Path $env:TEMP "camctl-build"
$key = "$PSScriptRoot\camctl.keystore"
$pass = "$PSScriptRoot\keystore.pass"

function Check($what) { if ($LASTEXITCODE -ne 0) { throw "$what non riuscito (codice $LASTEXITCODE)" } }

foreach ($f in $key, $pass, $androidJar) { if (-not (Test-Path $f)) { throw "Manca $f" } }
if (Test-Path $out) { Remove-Item -Recurse -Force $out }
New-Item -ItemType Directory -Force "$out\cls", "$out\dex" | Out-Null

$src = Get-ChildItem "$PSScriptRoot\*.java" -Exclude HarnessActivity.java | ForEach-Object { $_.FullName }
javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -cp $androidJar -d "$out\cls" $src
Check "javac"
jar cf "$out\cls.jar" -C "$out\cls" .
Check "jar"
java -cp "$bt\lib\d8.jar" com.android.tools.r8.D8 --release --min-api 29 --lib $androidJar --output "$out\dex" "$out\cls.jar"
Check "d8"
& "$bt\aapt.exe" package -f -M "$PSScriptRoot\AndroidManifest.xml" -I $androidJar -F "$out\base.apk"
Check "aapt"
jar uf "$out\base.apk" -C "$out\dex" classes.dex
Check "aggiunta classes.dex"
& "$bt\zipalign.exe" -f 4 "$out\base.apk" "$out\aligned.apk"
Check "zipalign"
java -jar "$bt\lib\apksigner.jar" sign --ks $key --ks-pass "file:$pass" --v4-signing-enabled false --out "$PSScriptRoot\CamCtl.apk" "$out\aligned.apk"
Check "firma"
Get-Item "$PSScriptRoot\CamCtl.apk" | Select-Object FullName, Length

if ($Install) {
    $adb = "$Sdk\platform-tools\adb.exe"
    $dev = if ($Serial) { @("-s", $Serial) } else { @() }
    & $adb @dev install -r "$PSScriptRoot\CamCtl.apk"
    Check "installazione"
    & $adb @dev shell am force-stop com.example.camctl
    & $adb @dev shell am start -n com.example.camctl/.MainActivity
}
