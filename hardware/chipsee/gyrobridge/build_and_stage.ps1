Set-Location "C:\Users\user\AndroidStudioProjects\Android_Telemetry\android"
$ErrorActionPreference='Stop'
$root="C:\DriveTelemetry\Chipsee\GyroBridge"
$ndk="C:\Users\user\AppData\Local\Android\Sdk\ndk\27.2.12479018"
$cc="$ndk\toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android24-clang.cmd"
if(-not(Test-Path $cc)){throw "NDK_NOT_INSTALLED $cc"}
$dir="$root\bin"
New-Item -ItemType Directory -Path $dir -Force | Out-Null
& $cc -std=c11 -O2 -Wall -Wextra -Werror -fstack-protector-strong -D_FORTIFY_SOURCE=2 -o "$dir\gyroprobe" "$root\src\gyroprobe.c"
if($LASTEXITCODE -ne 0){throw "BUILD_FAILED"}
Write-Output "BUILD_SUCCESS"
Get-Item "$dir\gyroprobe" | Select-Object FullName,Length
$adb='C:\Users\user\AppData\Local\Android\Sdk\platform-tools\adb.exe'
& $adb -s 192.168.1.50:5555 push "$dir\gyroprobe" /data/local/tmp/dt_gyroprobe
& $adb -s 192.168.1.50:5555 shell chmod 700 /data/local/tmp/dt_gyroprobe
Write-Output 'PROBE_INSTALLED_ON_DEVICE'
