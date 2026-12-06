Set-Location "C:\Users\user\AndroidStudioProjects\Android_Telemetry\android"
$ErrorActionPreference='Stop'
$root='C:\DriveTelemetry\Chipsee\GyroBridge'
$cc='C:\Users\user\AppData\Local\Android\Sdk\ndk\27.2.12479018\toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android24-clang.cmd'
& $cc -std=c11 -O2 -Wall -Wextra -Werror -fstack-protector-strong -o "$root\bin\gyrobridge" "$root\src\gyrobridge.c"
if($LASTEXITCODE -ne 0){throw 'NATIVE_BUILD_FAILED'}
Write-Output 'BUILD_OK'
$adb='C:\Users\user\AppData\Local\Android\Sdk\platform-tools\adb.exe'
& $adb -s 192.168.1.50:5555 push "$root\bin\gyrobridge" /data/local/tmp/dt_gyrobridge
& $adb -s 192.168.1.50:5555 shell chmod 700 /data/local/tmp/dt_gyrobridge
