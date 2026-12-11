# Build both demo APKs and publish them to the backend's wwwroot/downloads, so apps already installed show
# "Có phiên bản mới" on their next start and update in place (core AppUpdater).
#   .\publish-update.ps1                         # build + publish
#   .\publish-update.ps1 -Notes "Sửa nút gọi"    # with a line of release notes shown in the dialog
#   .\publish-update.ps1 -SkipBuild              # publish the APKs already built
# Phones update only from APKs signed with the same key: build on the same laptop as the installed APKs (debug key
# in %USERPROFILE%\.android\debug.keystore), otherwise uninstall once and install the new APK by hand.
param(
    [string]$Notes = "",
    [switch]$SkipBuild
)
$ErrorActionPreference = "Stop"
$android = $PSScriptRoot
$downloads = Join-Path $android "..\servio-backend\src\Servio.Api\wwwroot\downloads"

if (-not $SkipBuild) {
    # Gradle needs a short TEMP on this setup ("Unable to establish loopback connection" otherwise).
    New-Item -ItemType Directory -Force "D:\tmp" | Out-Null
    $env:TEMP = "D:\tmp"; $env:TMP = "D:\tmp"
    & (Join-Path $android "gradlew.bat") -p $android assembleDebug --console=plain -q
    if ($LASTEXITCODE -ne 0) { throw "Build failed" }
}

New-Item -ItemType Directory -Force $downloads | Out-Null
$releases = [ordered]@{}
foreach ($module in "customer", "partner") {
    $outDir = Join-Path $android "$module\build\outputs\apk\debug"
    $meta = Get-Content (Join-Path $outDir "output-metadata.json") -Raw -Encoding UTF8 | ConvertFrom-Json
    $element = $meta.elements[0]
    $file = "$($meta.applicationId).apk"
    Copy-Item (Join-Path $outDir $element.outputFile) (Join-Path $downloads $file) -Force
    $releases[$meta.applicationId] = [ordered]@{
        versionCode = $element.versionCode
        versionName = $element.versionName
        file        = $file
        notes       = $Notes
    }
    Write-Host "$module $($element.versionName) -> downloads/$file"
}
# UTF-8 without BOM: the app parses it with kotlinx.serialization.
$json = $releases | ConvertTo-Json -Depth 3
[System.IO.File]::WriteAllText((Join-Path $downloads "version.json"), $json, (New-Object System.Text.UTF8Encoding $false))
Write-Host "Published. Apps check http://<backend>/downloads/version.json on start."
