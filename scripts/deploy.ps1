<#
.SYNOPSIS
    Build the Agent Status Lamp app and put it on a USB-connected phone.

.DESCRIPTION
    Finds a JDK 17 and the Android SDK (environment variables first, then the common
    install locations), builds the debug APK with the project's Gradle wrapper, installs
    it over adb, re-establishes the USB tunnel the plugin uses, and launches the app.

    The phone must have USB debugging enabled and be authorized (`adb devices` shows
    "device").

.PARAMETER SkipBuild
    Install the APK that is already built instead of rebuilding.

.PARAMETER NoInstall
    Build only; do not touch the phone.

.PARAMETER Shot
    Also save a screenshot to this path after launching.

.EXAMPLE
    ./scripts/deploy.ps1

.EXAMPLE
    ./scripts/deploy.ps1 -SkipBuild -Shot shot.png
#>
param(
    [switch]$SkipBuild,
    [switch]$NoInstall,
    [string]$Shot = "",
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$AndroidHome = $env:ANDROID_HOME,
    [int]$Port = 8791
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$androidDir = Join-Path $root "android"
$apk = Join-Path $androidDir "app\build\outputs\apk\debug\app-debug.apk"

function Find-JavaHome {
    param([string]$Hint)
    $candidates = @($Hint)
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    $candidates += @(
        "C:\Program Files\Android\Android Studio\jbr",
        "C:\Program Files\Java\jdk-17",
        "D:\DEV\tools\jdk\jdk-17.0.21.1+2"
    )
    foreach ($c in $candidates) {
        if ($c -and (Test-Path (Join-Path $c "bin\java.exe"))) { return $c }
    }
    throw "No JDK found. Pass -JavaHome <dir> or set JAVA_HOME."
}

function Find-AndroidHome {
    param([string]$Hint)
    $candidates = @($Hint)
    if ($env:ANDROID_HOME) { $candidates += $env:ANDROID_HOME }
    if ($env:ANDROID_SDK_ROOT) { $candidates += $env:ANDROID_SDK_ROOT }
    $candidates += @(
        (Join-Path $env:LOCALAPPDATA "Android\Sdk"),
        "C:\Android\Sdk",
        "D:\DEV\tools\android-sdk"
    )
    foreach ($c in $candidates) {
        if ($c -and (Test-Path (Join-Path $c "platform-tools\adb.exe"))) { return $c }
    }
    throw "No Android SDK found. Pass -AndroidHome <dir> or set ANDROID_HOME."
}

$JavaHome = Find-JavaHome $JavaHome
$AndroidHome = Find-AndroidHome $AndroidHome
$adb = Join-Path $AndroidHome "platform-tools\adb.exe"
$env:JAVA_HOME = $JavaHome
$env:ANDROID_HOME = $AndroidHome
$env:ANDROID_SDK_ROOT = $AndroidHome

Write-Host "JDK         : $JavaHome"
Write-Host "Android SDK : $AndroidHome"

if (-not $SkipBuild) {
    $gradlew = Join-Path $androidDir "gradlew.bat"
    if (Test-Path $gradlew) {
        Push-Location $androidDir
        try {
            & $gradlew assembleDebug --console=plain
            if ($LASTEXITCODE -ne 0) { throw "Gradle build failed" }
        } finally {
            Pop-Location
        }
    } else {
        throw "gradlew.bat missing; open the android/ project with Android Studio once, or run 'gradle wrapper'."
    }
}

if ($NoInstall) { Write-Host "Built: $apk"; return }

if (-not (Test-Path $apk)) { throw "APK not found: $apk (run without -SkipBuild)" }

function Get-Focus {
    (& $adb shell dumpsys window 2>&1 | Select-String "mCurrentFocus" | Select-Object -First 1) -as [string]
}

& $adb install -r $apk | Select-Object -Last 1
& $adb reverse "tcp:$Port" "tcp:$Port" | Out-Null

& $adb shell am force-stop com.vibelight.app | Out-Null
& $adb shell am start -n com.vibelight.app/.MainActivity | Out-Null
Start-Sleep -Seconds 3

# The package installer on some vendors (EMUI, ColorOS) pops a success screen that steals
# focus. Press BACK only when the installer is actually in front; never tap blindly.
for ($i = 0; $i -lt 6; $i++) {
    $focus = Get-Focus
    if ($focus -match "com\.vibelight\.app") { break }
    Write-Host "focus was: $focus"
    if ($focus -match "installer|InstallDist|appgallery|permissioncontroller") {
        & $adb shell input keyevent KEYCODE_BACK
        Start-Sleep -Milliseconds 700
    }
    & $adb shell am start -n com.vibelight.app/.MainActivity | Out-Null
    Start-Sleep -Milliseconds 1200
}
Write-Host ("focus: " + (Get-Focus))

if ($Shot) {
    Start-Sleep -Milliseconds 900
    $full = [System.IO.Path]::GetFullPath((Join-Path $root $Shot))
    & cmd /c "`"$adb`" exec-out screencap -p > `"$full`""
    Write-Host "screenshot: $full"
}
