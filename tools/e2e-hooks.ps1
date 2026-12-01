# E2E Tarea 2 (fase 2): motor de ganchos. Lanza la fixture con el agente SIN traza, espera a que onResume corra
# Pipeline.run y conecta despues sin START (--no-trace): el HOOK de Steps.render (RET = "HOLA!!!") tiene que salir del
# backlog de ganchos; luego relanza la fixture con el cliente conectado y lo espera en vivo. Ademas, el gancho de prueba a
# un metodo inexistente se anuncia como HOOK_DEF "(no disponible) ..." sin tumbar la app.
# Uso: tools\e2e-hooks.ps1 [-Serial <serie>]  (sin -Serial: presta inspector_2 con emu.ps1) [-Build]
param([string]$Serial = '', [switch]$Build)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
# Sin -Serial se pide el emulador inspector_2 (sin ventana) con `emu.ps1 up`, como el demo, y se suelta al final.
$leased = $false
$owner = "e2e-hooks-$PID"
if (-not $Serial) {
    $o = @(& "$PSScriptRoot\emu.ps1" up -Avd inspector_2 -Owner $owner)
    $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
    if (-not $Serial) { Write-Host "emu.ps1 up no devolvio un serial: $($o -join ' ')"; & "$PSScriptRoot\emu.ps1" down -Avd inspector_2 -Owner $owner | Out-Host; exit 1 }
    $leased = $true
}
$env:ANDROID_SERIAL = $Serial
try {
$res = [ordered]@{}
$appPid = ''

function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }

if ($Build) {
    try {
        & "$root\gradlew.bat" -p $root :app:assembleDebug :fixture:assembleRelease --console=plain | Out-Null
        $res['Compilar :app debug + fixture release'] = ($LASTEXITCODE -eq 0)
    } catch { $res['Compilar :app debug + fixture release'] = $false; Write-Host $_ }
}

try {
    & $adb -s $Serial install -r "$root\app\build\outputs\apk\debug\app-debug.apk" | Out-Null
    $ok1 = ($LASTEXITCODE -eq 0)
    & $adb -s $Serial install -r "$root\fixture\build\outputs\apk\release\fixture-release.apk" | Out-Null
    $res['Instalar inspector debug y fixture release'] = ($ok1 -and $LASTEXITCODE -eq 0)
} catch { $res['Instalar inspector debug y fixture release'] = $false; Write-Host $_ }

try {
    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    if ($uid -notmatch '^\d+$') { throw "uid inesperado: $uid" }
    $cur = Sh "su 0 cat $allow"
    $lines = @($cur -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -notcontains $pkg) { $lines += $pkg }
    $tmp = "$env:TEMP\enabled-apps-$Serial.txt"
    [IO.File]::WriteAllText($tmp, (($lines -join "`n") + "`n"))
    & $adb -s $Serial push $tmp /data/local/tmp/enabled-apps.txt | Out-Null
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    $res['Allowlist con la fixture'] = ((Sh "su 0 cat $allow") -split "`r?`n" -contains $pkg)
} catch { $res['Allowlist con la fixture'] = $false; Write-Host $_ }

try {
    & "$PSScriptRoot\start-daemon.ps1" -Serial $Serial -Force
    $res['inspectord reiniciado'] = ($LASTEXITCODE -eq 0)
} catch { $res['inspectord reiniciado'] = $false; Write-Host $_ }

try {
    & $adb -s $Serial logcat -c | Out-Null
    $out = (& "$PSScriptRoot\ctl.ps1" launch $pkg) -join "`n"   # sin --trace
    Write-Host "ctl launch -> $out"
    if ($out -match '^ok (\d+)') { $appPid = $Matches[1] }
    $res['launch (traza apagada) -> ok <pid>'] = ($appPid -ne '')
} catch { $res['launch (traza apagada) -> ok <pid>'] = $false; Write-Host $_ }

$log = ''
for ($i = 0; $i -lt 120 -and $log -notmatch 'result='; $i++) {
    Start-Sleep -Milliseconds 500
    $log = (& $adb -s $Serial logcat -d -s fixture) -join "`n"
}
$res['logcat contiene result=HOLA!!! (antes de conectar)'] = ($log -match [regex]::Escape('result=HOLA!!!'))

# Conectar sin START (--no-trace) y, con el cliente conectado, devolver la fixture al frente: onResume vuelve a correr
# Pipeline.run y el gancho dispara en vivo.
$dump = ''
if ($appPid) {
    try {
        $f = "$env:TEMP\e2e-hooks-$Serial.txt"
        $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + "dump $appPid 8 --no-trace"
        $p = Start-Process -FilePath $adb -ArgumentList "-s $Serial shell `"su 0 sh -c '$inner'`"" -RedirectStandardOutput $f -NoNewWindow -PassThru
        Start-Sleep -Seconds 3
        Sh 'input keyevent KEYCODE_HOME' | Out-Null
        Start-Sleep -Seconds 1
        Sh "am start -n $pkg/.MainActivity" | Out-Null
        if (-not $p.WaitForExit(30000)) { $p.Kill() }
        $dump = [IO.File]::ReadAllText($f, [Text.Encoding]::UTF8)
        Write-Host "--- salida (--no-trace) ---`n$dump`n-----------------------"
    } catch { Write-Host $_ }
}
$renders = @($dump -split "`r?`n" | Where-Object { $_ -match '^HOOK <- Steps\.render ' -and $_.Contains('"HOLA!!!"') })
$res['HOOK_DEF de Steps.render'] = ($dump -match 'HOOK_DEF \d+ \[prueba\] Steps\.render')
$res['HOOK <- Steps.render = "HOLA!!!" (backlog y en vivo: >= 2)'] = ($renders.Count -ge 2)
$res['HOOK_DEF "(no disponible) String.metodoQueNoExiste"'] = ($dump -match [regex]::Escape('[prueba] (no disponible) String.metodoQueNoExiste'))
$res['Sin HOOK del gancho no disponible'] = -not ($dump -match 'HOOK [-<>]+ \(no disponible\)')
$res['Traza apagada: ningun ENTER/EXIT'] = -not ($dump -match '(?m)^\s*(->|<-) com\.')
$res['THREAD antes del HOOK: el hilo con nombre ([main], no [tid])'] = ($renders.Count -ge 1 -and ($renders | Where-Object { $_ -notmatch 'Steps\.render \[main\] ' }).Count -eq 0)

# Gancho de framework (ByteArrayInputStream.read, clase del boot classpath armada en VMInit), con valores conocidos de
# flow/ByteProbe: entrada {THIS_ID, ARG(2)=len, FIELD pos}, retorno {THIS_ID, RET, RET_BYTES_FROM_ENTRY, ARG_BYTES}.
# La 2a lectura (read(null,...)) sale por excepcion: la 3a tiene que emparejarse con SU entrada (offset 2), no con la
# que quedo colgada. Secuencia esperada por objeto (mismo obj = THIS_ID en entrada y retorno):
$dl = @($dump -split "`r?`n")
$bais = 'HOOK (->|<-) ByteArrayInputStream\.read \[main\] obj=([0-9a-f]+) (.*)$'
$seqOk = 0
foreach ($obj in @($dl | ForEach-Object { if ($_ -match $bais -and $Matches[1] -eq '->' -and $Matches[3] -eq '4, 0') { $Matches[2] } } | Select-Object -Unique)) {
    $mine = @($dl | ForEach-Object { if ($_ -match $bais -and $Matches[2] -eq $obj) { "$($Matches[1]) $($Matches[3])" } })
    $want = @('-> 4, 0', '<- 4, bytes[4] 686f6c61, bytes[4] 686f6c61', '-> 1, 4', '-> 6, 4',
              '<- 6, bytes[6] 206d756e646f, bytes[6] 206d756e646f')
    Write-Host "(bais obj=$obj) $($mine -join ' | ')"
    if (($mine -join '|') -eq ($want -join '|')) { $seqOk++ }
}
$res['ByteArrayInputStream.read: entrada/ARG/FIELD/THIS_ID/RET/RET_BYTES_FROM_ENTRY/ARG_BYTES y profundidad (backlog y en vivo)'] = ($seqOk -ge 2)
$res['HOOK_DEF de ByteArrayInputStream.read (no "(no disponible)")'] = ($dump -match 'HOOK_DEF \d+ \[prueba\] ByteArrayInputStream\.read')
try {
    $blog = (& $adb -s $Serial logcat -d -s fixture) -join "`n"
    $res['logcat de la fixture: bytes=4:6'] = $blog.Contains('bytes=4:6')
} catch { $res['logcat de la fixture: bytes=4:6'] = $false }

try {
    $w = (Sh "getprop wrap.$pkg").Trim()
    $res["wrap.$pkg vacio"] = ($w -eq '')
} catch { $res["wrap.$pkg vacio"] = $false }

try {
    $alive = (Sh "pidof $pkg").Trim()
    $res['Fixture sigue viva (mismo pid)'] = ($appPid -ne '' -and ($alive -split '\s+') -contains $appPid)
} catch { $res['Fixture sigue viva (mismo pid)'] = $false }

try {
    $all = (& $adb -s $Serial logcat -d) -join "`n"
    $fatal = ($all -match "Process: $([regex]::Escape($pkg)), PID: $appPid\b") -or ($all -match "Fatal signal .* pid $appPid \(")
    $res['Sin FATAL EXCEPTION ni Fatal signal del pid'] = ($appPid -ne '' -and -not $fatal)
    $hl = [regex]::Matches($all, 'inspector\s*:\s*(gancho|ganchos)[^\r\n]*')
    foreach ($m in $hl) { Write-Host "(agente) $($m.Value)" }
} catch { $res['Sin FATAL EXCEPTION ni Fatal signal del pid'] = $false }

} finally { if ($leased) { & "$PSScriptRoot\emu.ps1" down -Avd inspector_2 -Owner $owner | Out-Host } }
Write-Host "`n===== RESUMEN e2e-hooks ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
