# E2E Tarea 4 (fase 3): ganchos dinamicos (HOOKS_ADD y archivo de arranque cfg=).
#  (a) Review Focus 1: `dump --hooks-file` con 3 lineas (Fragment con nombre real, que la fixture ofuscada nunca carga;
#      un metodo inexistente de Activity; una linea mal escrita) -> `[hooks] req=1 estados=1,2,3` y la app viva.
#  (b) `dump --mapping` con el mapping.txt de la fixture y el escenario `screens auto` -> fragment.resume de ListaFragment
#      ("lista") y DetalleFragment ("detalle") ya desofuscados, nav.push "inicio" y "detalle/{id}", nav.pop.
#  (c) meta 9: `ctl plan` -> cfg; `ctl launch --cfg`; escenario; `dump` conectado DESPUES -> el backlog trae el primer
#      fragment.resume de ListaFragment; el cfg viaja en el pedido al daemon: no queda copia en inspectord y nada se
#      escribe en las carpetas del Inspector (files/launch no existe).
# Uso: tools\e2e-dynhooks.ps1 [-Serial <serie>]  (sin -Serial: presta inspector_2 con emu.ps1) [-Build] [-KeepDevice]
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$owner = "e2e-dynhooks-$PID"
$res = [ordered]@{}
$leased = $false

function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }
function Ctl([string]$args1) {
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + $args1
    return ((& $adb -s $Serial shell "su 0 sh -c '$inner'") -join "`n")
}
# dump en segundo plano (salida a archivo); devuelve el proceso.
function StartDump([string]$args1, [string]$file) {
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + $args1
    return Start-Process -FilePath $adb -ArgumentList "-s $Serial shell `"su 0 sh -c '$inner'`"" -RedirectStandardOutput $file -NoNewWindow -PassThru
}
function WaitLog([string]$pattern, [int]$tries, [string]$tag = 'fixture:I') {
    for ($i = 0; $i -lt $tries; $i++) {
        if (((& $adb -s $Serial logcat -d -s $tag) -join "`n") -match $pattern) { return $true }
        Start-Sleep -Milliseconds 500
    }
    return $false
}
function Launch([string]$extra) {
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $out = Ctl "launch $pkg $extra"
    Write-Host "ctl launch $extra -> $out"
    if ($out -match '(?m)^ok (\d+)') { return $Matches[1] }
    return ''
}
function Scenario {
    # SINGLE_TOP: el Intent nuevo entra por onNewIntent y abre ViewsActivity (auto=true: Compose navega y vuelve solo).
    Sh "am start -f 0x20000000 -n $pkg/.MainActivity --es scenario screens --ez auto true" | Out-Null
    $done = WaitLog 'scenario-done' 40
    $pop = WaitLog 'fx-screen pop' 20
    return ($done -and $pop)
}
function Lines([string]$file) { return @([IO.File]::ReadAllText($file, [Text.Encoding]::UTF8) -split "`r?`n") }
function Has($lines, [string]$pattern) { return (@($lines | Where-Object { $_ -match $pattern }).Count -ge 1) }
function Alive([string]$appPid) { return ((Sh "pidof $pkg").Trim() -split '\s+') -contains $appPid }

try {
    if (-not $Serial) {
        $o = @(& "$PSScriptRoot\emu.ps1" up -Avd inspector_2 -Owner $owner)
        $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
        if (-not $Serial) { throw "emu.ps1 up no devolvio un serial: $($o -join ' ')" }
        $leased = $true
    }
    $env:ANDROID_SERIAL = $Serial

    if ($Build) {
        & "$root\gradlew.bat" -p $root :app:assembleDebug :fixture:assembleRelease --console=plain | Out-Null
        $res['Compilar :app debug + fixture release'] = ($LASTEXITCODE -eq 0)
    }
    & $adb -s $Serial install -r "$root\app\build\outputs\apk\debug\app-debug.apk" | Out-Null
    $ok1 = ($LASTEXITCODE -eq 0)
    & $adb -s $Serial install -r "$root\fixture\build\outputs\apk\release\fixture-release.apk" | Out-Null
    $res['Instalar inspector debug y fixture release'] = ($ok1 -and $LASTEXITCODE -eq 0)
    $mapping = "$root\fixture\build\outputs\mapping\release\mapping.txt"
    & $adb -s $Serial push $mapping /data/local/tmp/fx-mapping.txt | Out-Null
    $res['mapping.txt de la fixture en /data/local/tmp/fx-mapping.txt'] = ($LASTEXITCODE -eq 0)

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
    $res['Allowlist con la fixture'] = ((Sh "su 0 cat $allow") -split "`r?`n" -contains $pkg)

    # ---- (a) Review Focus 1: pendiente, no disponible e invalida en un solo HOOKS_ADD ----
    $appPid = Launch ''
    $res['(a) ctl launch -> ok <pid>'] = ($appPid -ne '')
    if (-not $appPid) { throw 'no se pudo lanzar la fixture con el agente' }
    $res['(a) la fixture arranco (result=)'] = (WaitLog 'result=' 180)
    $hooks = "$env:TEMP\e2e-dynhooks-$Serial.txt"
    [IO.File]::WriteAllText($hooks, (@(
        '# Review Focus 1',
        'Landroidx/fragment/app/Fragment;|onResume|()V|screen|fragment.resume|this,this.mTag:Ljava/lang/String;,this.mFragmentId:I|',
        'Landroid/app/Activity;|metodoQueNoExiste|()V|screen|activity.nada|this|',
        'Landroid/app/Activity;|performResume|(ZLjava/lang/String;)V|screen'
    ) -join "`n") + "`n")
    & $adb -s $Serial push $hooks /data/local/tmp/fx-hooks.txt | Out-Null
    $fa = "$env:TEMP\e2e-dynhooks-a-$Serial.txt"
    $p = StartDump "dump $appPid 8 --no-trace --pretty --hooks-file /data/local/tmp/fx-hooks.txt" $fa
    if (-not $p.WaitForExit(30000)) { $p.Kill() }
    $la = Lines $fa
    Write-Host "--- (a) salida ---`n$($la -join "`n")`n------------------"
    $res['(a) [hooks] req=1 estados=1,2,3'] = Has $la '^\[hooks\] req=1 estados=1,2,3$'
    $res['(a) [aviso] gancho pendiente: fragment.resume'] = Has $la '^\[aviso\] gancho pendiente: fragment\.resume$'
    $res['(a) la fixture sigue viva'] = Alive $appPid
    $res['(a) el agente recorrio GetLoadedClasses y lo midio'] = ((Sh "logcat -d -s inspector:I") -match 'ganchos dinamicos: \d+ nuevos, GetLoadedClasses \(\d+ con ganchos\) en \d+ ms')

    # ---- (b) dump --mapping: ganchos de androidx planeados con el mapping, clases desofuscadas ----
    $fb = "$env:TEMP\e2e-dynhooks-b-$Serial.txt"
    & $adb -s $Serial logcat -c | Out-Null
    $p = StartDump "dump $appPid 30 --no-trace --pretty --mapping /data/local/tmp/fx-mapping.txt" $fb
    # El dump parsea el mapping (en el dispositivo) antes de conectar: se espera a que el agente instale los ganchos.
    $res['(b) HOOKS_ADD del plan atendido'] = (WaitLog 'ganchos dinamicos: ' 60 'inspector:I')
    $res['(b) escenario screens auto terminado (scenario-done, pop)'] = Scenario
    if (-not $p.WaitForExit(60000)) { $p.Kill() }
    $lb = Lines $fb
    Write-Host "--- (b) salida ---`n$($lb -join "`n")`n------------------"
    $res['(b) [hooks] estados sin invalidas (3)'] = Has $lb '^\[hooks\] req=1 estados=[0-2](,[0-2])*$'
    $res['(b) fragment.resume ListaFragment@ "lista"'] = Has $lb '^\[screen\] fragment\.resume ListaFragment@[0-9a-f]+ "lista" -?\d+$'
    $res['(b) fragment.resume DetalleFragment@ "detalle"'] = Has $lb '^\[screen\] fragment\.resume DetalleFragment@[0-9a-f]+ "detalle" -?\d+$'
    $res['(b) nav.push "inicio"'] = Has $lb '^\[screen\] nav\.push "inicio" -?\d+$'
    $res['(b) nav.push "detalle/{id}"'] = Has $lb '^\[screen\] nav\.push "detalle/\{id\}" -?\d+$'
    $res['(b) nav.pop'] = Has $lb '^\[screen\] nav\.pop "'
    $res['(b) la fixture sigue viva'] = Alive $appPid

    # ---- (c) meta 9: cfg de arranque, nada se pierde del arranque ----
    $plan = Ctl "plan $pkg --mapping /data/local/tmp/fx-mapping.txt --out /data/local/tmp/fx.cfg"
    Write-Host "ctl plan -> $plan"
    $res['(c) ctl plan -> ok <n> ganchos'] = ($plan -match '(?m)^ok \d+ ganchos')
    Sh "su 0 chmod 644 /data/local/tmp/fx.cfg" | Out-Null
    $cfgPid = Launch '--cfg /data/local/tmp/fx.cfg'
    $res['(c) ctl launch --cfg -> ok <pid>'] = ($cfgPid -ne '')
    if (-not $cfgPid) { throw 'no se pudo lanzar la fixture con el cfg' }
    $res['(c) sin copia del cfg en /data/local/tmp/inspectord'] = ((Sh "su 0 ls /data/local/tmp/inspectord/") -notmatch 'launch-')
    $res['(c) nada en files/launch del Inspector'] = ((Sh "su 0 ls /data/data/$insp/files/launch/ 2>&1") -notmatch '\.cfg')
    $res['(c) el agente leyo el cfg'] = (WaitLog 'cfg: \d+ ganchos' 20 'inspector:I')
    $res['(c) la fixture arranco (result=)'] = (WaitLog 'result=' 180)
    $res['(c) escenario screens auto terminado'] = Scenario
    $fc = "$env:TEMP\e2e-dynhooks-c-$Serial.txt"
    $p = StartDump "dump $cfgPid 6 --no-trace --pretty --mapping /data/local/tmp/fx-mapping.txt" $fc
    if (-not $p.WaitForExit(60000)) { $p.Kill() }
    $lc = Lines $fc
    Write-Host "--- (c) salida (dump conectado despues) ---`n$($lc -join "`n")`n------------------"
    $res['(c) backlog: fragment.resume ListaFragment@ "lista"'] = Has $lc '^\[screen\] fragment\.resume ListaFragment@[0-9a-f]+ "lista" -?\d+$'
    $res['(c) backlog: nav.push "inicio"'] = Has $lc '^\[screen\] nav\.push "inicio" -?\d+$'
    $res['(c) la fixture sigue viva'] = Alive $cfgPid

    $res["wrap.$pkg vacio"] = ((Sh "getprop wrap.$pkg").Trim() -eq '')
    $all = (& $adb -s $Serial logcat -d) -join "`n"
    # logcat se limpio al lanzar (c): (a) y (b) los cubre "sigue viva" (mismo pid).
    $res['Sin FATAL EXCEPTION ni Fatal signal de la fixture (c)'] = (-not (($all -match "Process: $([regex]::Escape($pkg)), PID: $cfgPid\b") -or ($all -match "Fatal signal .* pid $cfgPid \(")))
    foreach ($m in [regex]::Matches($all, 'inspector\s*:\s*(cfg:|ganchos dinamicos|gancho \d+ (fragment|nav)\.)[^\r\n]*')) { Write-Host "(agente) $($m.Value)" }
} catch {
    $res['sin errores del script'] = $false
    Write-Host $_
} finally {
    if ($leased -and -not $KeepDevice) { & "$PSScriptRoot\emu.ps1" down -Avd inspector_2 -Owner $owner | Out-Host }
}
Write-Host "`n===== RESUMEN e2e-dynhooks ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
