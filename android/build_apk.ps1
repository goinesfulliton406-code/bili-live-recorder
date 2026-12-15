param(
    [string]$GradleBin = $(if ($env:GRADLE_BIN) { $env:GRADLE_BIN } else { "gradle" }),
    [string]$OutApk = ""
)

$ErrorActionPreference = 'Stop'
$ProjDir = Split-Path -Parent $MyInvocation.MyCommand.Path

if (-not $env:ANDROID_HOME -and -not $env:ANDROID_SDK_ROOT) {
    Write-Warning "ANDROID_HOME / ANDROID_SDK_ROOT is not set; Gradle will rely on local.properties if present."
}

$gradleCmd = Get-Command $GradleBin -ErrorAction SilentlyContinue
if (-not $gradleCmd -and -not (Test-Path -LiteralPath $GradleBin)) {
    throw "Gradle executable not found: '$GradleBin'. Install Gradle 8.10.2+ or pass -GradleBin <path-to-gradle.bat>."
}

Push-Location -LiteralPath $ProjDir
try {
    & $GradleBin --no-daemon testReleaseUnitTest assembleRelease
    if ($LASTEXITCODE -ne 0) {
        throw "Gradle build failed (exit code $LASTEXITCODE)"
    }
} finally {
    Pop-Location
}

$signedApk = Join-Path $ProjDir 'app\build\outputs\apk\release\app-release.apk'
$unsignedApk = Join-Path $ProjDir 'app\build\outputs\apk\release\app-release-unsigned.apk'
$builtApk = if (Test-Path -LiteralPath $signedApk) { $signedApk } elseif (Test-Path -LiteralPath $unsignedApk) { $unsignedApk } else { $null }

if (-not $builtApk) {
    throw "Release APK not found under app\build\outputs\apk\release\"
}

if (-not [string]::IsNullOrWhiteSpace($OutApk)) {
    Copy-Item -LiteralPath $builtApk -Destination $OutApk -Force
    Write-Host "Build succeeded: $OutApk"
} else {
    Write-Host "Build succeeded: $builtApk"
}
