# Compila agent_tests con el NDK (x86_64, API 30), lo sube al emulador y lo ejecuta.
$ErrorActionPreference = 'Stop'
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$ndk = "$sdk\ndk\26.1.10909125"
$cmakeBin = "$sdk\cmake\3.22.1\bin"
$adb = "$sdk\platform-tools\adb.exe"
$serial = if ($env:ANDROID_SERIAL) { $env:ANDROID_SERIAL } else { 'emulator-5556' }
$root = Split-Path $PSScriptRoot -Parent
$build = "$root\build\native-test"

& "$cmakeBin\cmake.exe" -S "$root\agent" -B $build -G Ninja "-DCMAKE_MAKE_PROGRAM=$cmakeBin\ninja.exe" `
  "-DCMAKE_TOOLCHAIN_FILE=$ndk\build\cmake\android.toolchain.cmake" -DANDROID_ABI=x86_64 -DANDROID_PLATFORM=android-30 `
  -DINSPECTOR_TESTS=ON -DCMAKE_BUILD_TYPE=Debug
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& "$cmakeBin\cmake.exe" --build $build --target agent_tests
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

& $adb -s $serial push "$build\agent_tests" /data/local/tmp/agent_tests
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& $adb -s $serial shell "rm -rf /data/local/tmp/agent_test_data; mkdir -p /data/local/tmp/agent_test_data"
& $adb -s $serial push "$root/agent/test/data/preset.txt" /data/local/tmp/agent_test_data/preset.txt
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& $adb -s $serial shell "chmod 755 /data/local/tmp/agent_tests; INSPECTOR_TEST_DATA=/data/local/tmp/agent_test_data /data/local/tmp/agent_tests; echo EXIT=`$?"  | Tee-Object -Variable out
$m = [regex]::Match(($out -join "`n"), 'EXIT=(\d+)')
if (-not $m.Success) { exit 1 }
exit [int]$m.Groups[1].Value
