[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Standalone,
    [Parameter(Mandatory)][string]$Movie,
    [string]$Work,
    [switch]$Capture
)
$ErrorActionPreference='Stop'
$root=(Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$base=(Resolve-Path -LiteralPath $Standalone).Path
$app=Join-Path $base 'QuPath-v0.7.1-Windows/app'
$console=Join-Path $base 'QuPath-v0.7.1-Windows/QuPath-0.7.1 (console).exe'
$version=(Get-Content (Join-Path $root 'version.txt') -Raw).Trim()
if (!$Work) { $Work=Join-Path $root ('build/verify-'+[guid]::NewGuid().ToString('N').Substring(0,8)) }
$workDir=(New-Item -ItemType Directory -Force -Path $Work).FullName
$classes=(New-Item -ItemType Directory -Force -Path (Join-Path $workDir 'test-classes')).FullName
$env:CI_DRIFT_WORK=$workDir
$env:CI_DRIFT_INPUT=(Resolve-Path -LiteralPath $Movie).Path
$env:CI_DRIFT_JAR=(Resolve-Path -LiteralPath "$root/build/libs/qupath-ci-drift-correction-$version.jar").Path
$env:CI_DRIFT_PROFILE=Join-Path $workDir ('profile-'+[guid]::NewGuid().ToString('N').Substring(0,8))
New-Item -ItemType Directory -Path "$env:CI_DRIFT_PROFILE/extensions" -Force | Out-Null
Copy-Item -LiteralPath $env:CI_DRIFT_JAR -Destination "$env:CI_DRIFT_PROFILE/extensions"
$jdkHome=$env:JAVA_HOME
if (!$jdkHome) { throw 'Set JAVA_HOME to JDK 25.' }
$env:JAVA_TOOL_OPTIONS='-Xmx4g -XX:ActiveProcessorCount=4'
$cp="$env:CI_DRIFT_JAR;$app\*"
& "$jdkHome/bin/javac.exe" -encoding UTF-8 -proc:none -cp $cp -d $classes "$root/src/test/java/qupath/ext/cidrift/DriftTest.java"
if ($LASTEXITCODE) {throw 'Test compilation failed.'}
& "$jdkHome/bin/java.exe" -cp "$classes;$cp" qupath.ext.cidrift.DriftTest $workDir *> "$workDir/unit.log"
if ($LASTEXITCODE -or !(Select-String -Quiet -SimpleMatch 'DRIFT_TESTS_OK' "$workDir/unit.log")) {throw "See $workDir/unit.log"}
function Invoke-DriftCheck([string]$Script,[string]$Marker) {
    $log=Join-Path $workDir "$Script.log"
    & $console -q "-Dqupath.prefs.name=io.github.qupath/cidrift-$([guid]::NewGuid().ToString('N').Substring(0,8))" script "$root/tools/$Script.groovy" *> $log
    if ($LASTEXITCODE -or !(Select-String -Quiet -SimpleMatch $Marker $log)) {throw "See $log"}
    Write-Output $Marker
}
Invoke-DriftCheck 'smoke' 'CI_DRIFT_WORKFLOW_OK'
if ($Capture) {Invoke-DriftCheck 'capture' 'CI_DRIFT_SETTINGS_ROUNDTRIP_OK'}
Write-Output "Logs and outputs in $workDir"
