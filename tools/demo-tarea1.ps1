# Demo Tarea 1: construye e instala el APK, lo lanza, verifica libinspector.so y corre los tests nativos.
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$serial = 'emulator-5556'
$pkg = 'com.lordmacu.inspector'
$res = [ordered]@{}
Set-Location $root

& "$root\gradlew.bat" :app:assembleDebug --console=plain | Out-Null
$res['Compilar APK debug'] = ($LASTEXITCODE -eq 0)

& $adb -s $serial install -r "$root\app\build\outputs\apk\debug\app-debug.apk" | Out-Null
$res['Instalar en emulator-5556'] = ($LASTEXITCODE -eq 0)

& $adb -s $serial shell am force-stop $pkg | Out-Null
& $adb -s $serial shell am start -n "$pkg/.MainActivity" | Out-Null
Start-Sleep -Seconds 3
$pid1 = (& $adb -s $serial shell pidof $pkg) -join ''
$res['App en ejecucion (pidof)'] = ($pid1.Trim() -match '^\d+')

$apkPath = ((& $adb -s $serial shell pm path $pkg) -join '').Trim() -replace '^package:', ''
$tmp = "$env:TEMP\inspector-installed.apk"
& $adb -s $serial pull $apkPath $tmp | Out-Null
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::OpenRead($tmp)
$res['lib/x86_64/libinspector.so en el APK instalado'] = [bool]($zip.Entries | Where-Object FullName -eq 'lib/x86_64/libinspector.so')
$zip.Dispose()

& "$PSScriptRoot\native-test.ps1" | Out-Null
$res['Tests nativos (doctest)'] = ($LASTEXITCODE -eq 0)

Write-Host "`n===== RESUMEN ====="
$ok = $true
foreach ($k in $res.Keys) {
  $s = if ($res[$k]) { 'OK  ' } else { 'FAIL'; $ok = $false }
  Write-Host "[$s] $k"
}
if ($ok) { Write-Host "`nRESULTADO: OK" -ForegroundColor Green; exit 0 }
Write-Host "`nRESULTADO: FAIL" -ForegroundColor Red; exit 1
