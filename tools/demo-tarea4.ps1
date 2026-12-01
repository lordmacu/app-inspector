# Demo Tarea 4: construye e instala el fixture release, verifica que NO es depurable, lo lanza y revisa logcat.
param([string]$Serial = 'emulator-5556')
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$res = [ordered]@{}
Set-Location $root

try {
    & "$root\gradlew.bat" :fixture:assembleRelease --console=plain | Out-Null
    $res['Compilar fixture release'] = ($LASTEXITCODE -eq 0)
} catch { $res['Compilar fixture release'] = $false }

try {
    & $adb -s $Serial install -r "$root\fixture\build\outputs\apk\release\fixture-release.apk" | Out-Null
    $res["Instalar en $Serial"] = ($LASTEXITCODE -eq 0)
} catch { $res["Instalar en $Serial"] = $false }

try {
    $dump = (& $adb -s $Serial shell dumpsys package $pkg) -join "`n"
    $flags = [regex]::Match($dump, 'pkgFlags=\[([^\]]*)\]').Groups[1].Value
    $res["NO depurable (pkgFlags=[$flags])"] = ($flags -ne '' -and $flags -notmatch 'DEBUGGABLE')
} catch { $res['NO depurable'] = $false }

try {
    & $adb -s $Serial logcat -c | Out-Null
    & $adb -s $Serial shell am force-stop $pkg | Out-Null
    & $adb -s $Serial shell am start -n "$pkg/.MainActivity" | Out-Null
    Start-Sleep -Seconds 3
    $log = (& $adb -s $Serial logcat -d -s fixture) -join "`n"
    $res['logcat contiene result=HOLA!!!'] = ($log -match [regex]::Escape('result=HOLA!!!'))
    $p = ((& $adb -s $Serial shell pidof $pkg) -join '').Trim()
    $res['Proceso vivo'] = ($p -match '^\d+')
} catch { $res['Lanzar y verificar'] = $false }

Write-Host "`n=== Resumen Tarea 4 ==="
foreach ($k in $res.Keys) { Write-Host ("{0,-6} {1}" -f $(if ($res[$k]) { 'OK' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
