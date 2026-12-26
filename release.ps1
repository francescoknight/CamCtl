# Pubblica una nuova versione: i telefoni la propongono all'avvio dell'app.
# Prima aumenta versionCode e versionName in AndroidManifest.xml e fai il commit. Uso: .\release.ps1 "Novita' della versione"
param([Parameter(Mandatory = $true)][string]$Notes)
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

function Check($what) { if ($LASTEXITCODE -ne 0) { throw "$what non riuscito (codice $LASTEXITCODE)" } }

if (git status --porcelain) { throw "Ci sono modifiche non salvate: fai prima il commit" }
$version = ([xml](Get-Content AndroidManifest.xml -Raw)).manifest.versionName
$tag = "v$version"
if (git tag --list $tag) { throw "$tag esiste gia': aumenta versionCode e versionName in AndroidManifest.xml" }

& "$PSScriptRoot\build.ps1"
git push origin HEAD
Check "push"
gh release create $tag CamCtl.apk --target (git rev-parse HEAD) --title "CamCtl $version" --notes $Notes
Check "release"
git fetch --tags --quiet
