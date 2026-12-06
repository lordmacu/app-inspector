# E2E inspector_dex_dump: dex en memoria de punta a punta (CLI Node -> app Inspector -> agente JVMTI) con la fixture.
#  Escenario `dexmem`: carga assets/payload.dex con InMemoryDexClassLoader (ByteBuffer directo) y llama a un metodo.
#  (1) dex-scan halla un dex con el tamano del asset y version 38; se imprime su region (verifica si ART deja [anon:dalvik-DEX data]).
#  (2) inspector dex-dump --out baja los dex y uno tiene sha256 == sha256 del asset.
#  (3) una segunda llamada no pisa lo bajado (skipped exists, archivos intactos).
# Uso: tools\e2e-dexdump.ps1 [-Serial emulator-5556] [-Build]   (necesita tools\inspector-cli\node_modules; nunca el Redmi)
param([string]$Serial = 'emulator-5556', [switch]$Build)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$res = [ordered]@{}
function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }
function Json([string]$s) { try { $s | ConvertFrom-Json } catch { $null } }
$env:ANDROID_SERIAL = $Serial
$outName = "e2e-dexdump-$PID"
$outDir = Join-Path $root $outName
try {
    if ($Build) {
        & "$root\gradlew.bat" -p $root :app:assembleDebug :fixture:assembleRelease --console=plain | Out-Null
        $res['Compilar'] = ($LASTEXITCODE -eq 0)
    }
    & $adb -s $Serial install -r "$root\app\build\outputs\apk\debug\app-debug.apk" | Out-Null
    $ok1 = ($LASTEXITCODE -eq 0)
    & $adb -s $Serial install -r "$root\fixture\build\outputs\apk\release\fixture-release.apk" | Out-Null
    $res['Instalar inspector debug y fixture release'] = ($ok1 -and $LASTEXITCODE -eq 0)
    & "$PSScriptRoot\start-daemon.ps1" -Serial $Serial -Force
    $res['inspectord reiniciado'] = ($LASTEXITCODE -eq 0)
    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    if ($uid -notmatch '^\d+$') { throw "uid inesperado: $uid" }
    $lines = @((Sh "su 0 cat $allow") -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -notcontains $pkg) { $lines += $pkg }
    $tmp = "$env:TEMP\enabled-apps-$Serial.txt"
    [IO.File]::WriteAllText($tmp, (($lines -join "`n") + "`n"))
    & $adb -s $Serial push $tmp /data/local/tmp/enabled-apps.txt | Out-Null
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    Sh "su 0 sh -c 'kill `$(pidof $insp)'" | Out-Null
    Start-Sleep -Seconds 10
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $out = (& "$PSScriptRoot\ctl.ps1" app-launch $pkg --trace) -join "`n"
    Write-Host "ctl app-launch -> $out"
    $up = $false
    for ($i = 0; $i -lt 180 -and -not $up; $i++) {
        Start-Sleep -Milliseconds 500
        $up = ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") -match 'result='
    }
    $res['la fixture arranco (result=)'] = $up
    Start-Sleep -Seconds 15
    Sh "am start -f 0x10008000 -n $pkg/.MainActivity --es scenario dexmem" | Out-Null
    $loaded = $false
    for ($i = 0; $i -lt 120 -and -not $loaded; $i++) {
        Start-Sleep -Milliseconds 500
        $loaded = ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") -match 'dexmem listo DEXDUMP_MARKER_7f3a91'
    }
    $res['escenario dexmem cargo el payload y llamo a su metodo'] = $loaded

    $asset = Join-Path $root 'fixture\src\main\assets\payload.dex'
    $want = (Get-FileHash $asset -Algorithm SHA256).Hash.ToLower()
    $size = (Get-Item $asset).Length

    # (1) dex-scan crudo (agente): un dex del tamano del asset, version 38
    $scanRaw = $null
    for ($i = 0; $i -lt 30; $i++) { $scanRaw = (& "$PSScriptRoot\ctl.ps1" dex-scan $pkg) -join "`n"; if ($scanRaw -match '^\s*\{') { break }; Start-Sleep -Seconds 1 }
    Write-Host "dex-scan -> $($scanRaw.Substring(0, [Math]::Min(1500, $scanRaw.Length)))"
    $scan = Json $scanRaw
    $mine = @($scan.dex | Where-Object { $_.size -eq $size -and $_.version -eq 38 })
    $res['(1) dex-scan halla un dex de tamano y version del asset'] = ($mine.Count -ge 1)
    foreach ($m in $mine) { Write-Host "  region de $($m.address): $($m.region) fileBacked=$($m.fileBacked) checksumOk=$($m.checksumOk)" }

    # (2) dex-dump (CLI de Node): la sha256 de un archivo bajado == la del asset
    Push-Location $root
    try {
        $j1 = Json ((& node "$PSScriptRoot\inspector-cli\bin\inspector.js" --serial $Serial --no-verify-peer dex-dump $pkg --out $outName) -join "`n")
        $j2 = Json ((& node "$PSScriptRoot\inspector-cli\bin\inspector.js" --serial $Serial --no-verify-peer dex-dump $pkg --out $outName) -join "`n")
    } finally { Pop-Location }
    Write-Host ("dex-dump #1 -> {0} archivos, skipped {1}, truncated {2}" -f @($j1.files).Count, @($j1.skipped).Count, $j1.truncated)
    $hit = @($j1.files | Where-Object { $_.sha256 -eq $want })
    $res['(2) un dex bajado tiene sha256 == sha256 del asset payload.dex'] = ($hit.Count -ge 1 -and (Test-Path $hit[0].path) -and ((Get-FileHash $hit[0].path -Algorithm SHA256).Hash.ToLower() -eq $want))
    # (3) la segunda llamada no pisa: los archivos de la 1a siguen igual y salen skipped (exists); puede haber otros nuevos (copias en el heap cambian)
    $same = $true
    foreach ($f in @($j1.files)) { if ((Get-FileHash $f.path -Algorithm SHA256).Hash.ToLower() -ne $f.sha256) { $same = $false } }
    $res['(3) segunda llamada: no pisa (skipped exists, archivos intactos)'] = ($null -ne $j2 -and $same -and @($j2.skipped | Where-Object { $_.reason -eq 'exists' }).Count -ge 1)
}
catch { Write-Host "ERROR: $_"; $res['Sin errores del script'] = $false }
finally { Remove-Item -Recurse -Force $outDir -ErrorAction SilentlyContinue }

Write-Host "`n===== RESUMEN e2e dexdump ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Count -eq 0 -or ($res.Values -contains $false)) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
