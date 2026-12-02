# E2E Task 3 (fase 5): heap a pedido con InspectorCtl mem (histograma, instancias, objetos, retenido por y estaticos).
#  (1) histo: Lcom/lordmacu/fixture/mem/Entrada; con 3 objetos y la pausa en ms.
#  (2) find Entrada -> 3 objetos clave="k1".."k3", valor=1..3.
#  (3) find Cache + open field=entradas -> ArrayList; open field=elementData -> 3 OBJECT de Entrada (+ null de relleno).
#  (4) refs de una Entrada -> referente [Ljava/lang/Object; via [0], [1] o [2].
#  Review Focus 1: los recorridos corren con traza y ganchos (cfg) encendidos y la fixture asignando (alloc, memory-leak);
#      despues `ctl dump <pid>` sigue mostrando traza y ganchos y la app vive.
#  (5) Review Focus 2: memory-leak, find Fuga max=1, sleep mientras el script lanza memory-free, open -> status 3.
#  (6) escenario statics: Config MODO="prueba" NIVEL=7; Cache.INSTANCIA -> Cache con entradas; ConfigTardia "sin
#      inicializar" y sin clinit-tardia en logcat (Review Focus 8); open MODO -> status 6. (7) classes Lno/Existe; -> 3.
#  -CheckJni: la fixture corre con CheckJNI (setprop dalvik.vm.checkjni true antes del launch: la VM nueva de app_process
#      del wrap la lee; los flags de zygote no cruzan el exec) y ademas se corren pedidos grandes (checkjni-steps.txt):
#      sin abortos de JNI y la app viva. La propiedad vuelve a false en el finally.
# Uso: tools\e2e-heap.ps1 [-Serial <serie>]  (sin -Serial: presta el emulador con emu.ps1) [-Build] [-KeepDevice] [-CheckJni]
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice, [switch]$CheckJni)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$owner = "e2e-heap-$PID"
$mem = 'Lcom/lordmacu/fixture/mem'
$res = [ordered]@{}
$leased = $false

function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }
function Ctl([string]$args1) {
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + $args1
    return ((& $adb -s $Serial shell "su 0 sh -c '$inner'") -join "`n")
}
function StartCtl([string]$args1, [string]$file) {
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + $args1
    return Start-Process -FilePath $adb -ArgumentList "-s $Serial shell `"su 0 sh -c '$inner'`"" -RedirectStandardOutput $file -NoNewWindow -PassThru
}
function Log { return ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") }
function WaitLog([string]$pattern, [int]$tries) {
    for ($i = 0; $i -lt $tries; $i++) { if ((Log) -match $pattern) { return $true }; Start-Sleep -Milliseconds 500 }
    return $false
}
function Scenario([string]$sc, [string]$done) {
    Sh "am start -f 0x20000000 -n $pkg/.MainActivity --es scenario $sc" | Out-Null
    return (WaitLog $done 40)
}
# Lee un archivo que otro proceso sigue escribiendo (la salida de un ctl en segundo plano).
function Peek([string]$file) {
    try {
        $fs = [IO.File]::Open($file, 'Open', 'Read', 'ReadWrite')
        try { return (New-Object IO.StreamReader($fs)).ReadToEnd() } finally { $fs.Close() }
    } catch { return '' }
}
# Lanza un escenario sin esperar su *-done (asigna en segundo plano mientras se recorre el heap).
function Fire([string]$sc) { Sh "am start -f 0x20000000 -n $pkg/.MainActivity --es scenario $sc" | Out-Null }
function Lines([string]$file) { return @([IO.File]::ReadAllText($file, [Text.Encoding]::UTF8) -split "`r?`n") }
function Has($lines, [string]$pattern) { return (@($lines | Where-Object { $_ -match $pattern }).Count -ge 1) }
function Count($lines, [string]$pattern) { return @($lines | Where-Object { $_ -match $pattern }).Count }
function Alive([string]$appPid) { return ((Sh "pidof $pkg").Trim() -split '\s+') -contains $appPid }
function Q([string]$s) { return [regex]::Escape($s) }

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
    & "$PSScriptRoot\start-daemon.ps1" -Serial $Serial
    $res['inspectord en ejecucion'] = ($LASTEXITCODE -eq 0)
    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    if ($uid -notmatch '^\d+$') { throw "uid inesperado: $uid" }
    $lines = @((Sh "su 0 cat $allow") -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -notcontains $pkg) { $lines += $pkg }
    $tmp = "$env:TEMP\enabled-apps-$Serial.txt"
    [IO.File]::WriteAllText($tmp, (($lines -join "`n") + "`n"))
    & $adb -s $Serial push $tmp /data/local/tmp/enabled-apps.txt | Out-Null
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    $res['Allowlist con la fixture'] = ((Sh "su 0 cat $allow") -split "`r?`n" -contains $pkg)
    foreach ($f in 'heap-steps.txt', 'statics-steps.txt', 'checkjni-steps.txt') {
        & $adb -s $Serial push "$PSScriptRoot\e2e-data\$f" "/data/local/tmp/fx-$f" | Out-Null
        Sh "chmod 644 /data/local/tmp/fx-$f" | Out-Null
    }
    # Gancho desde el arranque (archivo de arranque): los recorridos corren con traza Y ganchos encendidos (RF1).
    $cfg = "$env:TEMP\e2e-heap-cfg-$Serial.txt"
    [IO.File]::WriteAllText($cfg, "hook $mem/Fuga;|<init>|(I)V|prueba|mem.fuga|arg0|`n")
    & $adb -s $Serial push $cfg /data/local/tmp/fx-heap.cfg | Out-Null
    Sh "chmod 644 /data/local/tmp/fx-heap.cfg" | Out-Null

    if ($CheckJni) { Sh "su 0 setprop dalvik.vm.checkjni true" | Out-Null }
    # ---- lanzar con traza desde el arranque ----
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $out = Ctl "launch $pkg --trace --include com.lordmacu.fixture. --cfg /data/local/tmp/fx-heap.cfg"
    Write-Host "ctl launch -> $out"
    $appPid = if ($out -match '(?m)^ok (\d+)') { $Matches[1] } else { '' }
    $res['ctl launch --trace -> ok <pid>'] = ($appPid -ne '')
    if (-not $appPid) { throw 'no se pudo lanzar la fixture con el agente' }
    $res['la fixture arranco (result=)'] = (WaitLog 'result=' 180)
    if ($CheckJni) { $res['(CheckJNI) CheckJNI is ON en el proceso de la fixture'] = (((& $adb -s $Serial logcat -d "--pid=$appPid") -join "`n") -match 'CheckJNI is ON') }
    $res['escenario memory'] = (Scenario 'memory' 'memory-done')
    $res['escenario memory-leak'] = (Scenario 'memory-leak' 'memory-leak-done total=')

    # ---- (1)-(5) heap-steps: la fixture asigna (alloc: 20 000 objetos en 2 s; memory-leak con su gancho) mientras se
    # recorre el heap (RF1); el script lanza memory-free mientras el paso 8 duerme ----
    $fh = "$env:TEMP\e2e-heap-a-$Serial.txt"
    Fire 'alloc'
    Fire 'memory-leak'
    $p = StartCtl "mem $appPid --steps /data/local/tmp/fx-heap-steps.txt" $fh
    $freed = $false
    $again = $false
    for ($i = 0; $i -lt 240 -and -not $p.HasExited; $i++) {
        Start-Sleep -Milliseconds 250
        $now = if (Test-Path $fh) { Peek $fh } else { '' }
        if (-not $again -and $now -match '\[mem\] paso [45]:') { Fire 'alloc'; Fire 'memory-leak'; $again = $true }  # durante refs (paso 6)
        if ($now -match '\[mem\] paso 8: sleep') {
            $freed = Scenario 'memory-free' 'memory-free-done'
            break
        }
    }
    if (-not $p.WaitForExit(120000)) { $p.Kill() }
    $la = Lines $fh
    Write-Host "--- mem heap-steps ---`n$($la -join "`n")`n----------------------"
    $res['(1) histo con la pausa en ms'] = Has $la '^\[mem\] histo pausa=\d+\.\d ms objetos=\d+ bytes=\d+'
    $res['(1) histo: Entrada con 3 objetos'] = Has $la ('^\[mem\]   ' + (Q "$mem/Entrada;") + ' objetos=3 bytes=\d+$')
    foreach ($k in 1..3) {
        $res["(2) obj Entrada clave=`"k$k`" valor=$k"] = Has $la ('^\[mem\] obj #\d+ ' + (Q "$mem/Entrada;") + '(?=.* clave="k' + $k + '")(?=.* valor=' + $k + '(\s|$))')
    }
    $res['(2) find Entrada: status 0 count=3'] = Has $la '^\[mem\] status 0 ok count=3 .* req=2 '
    $res['(3) open entradas -> ArrayList'] = Has $la '^\[mem\] obj #\d+ Ljava/util/ArrayList; '
    $arr = @($la | Where-Object { $_ -match '^\[mem\] obj #\d+ \[Ljava/lang/Object; largo=\d+ desde=0 ' })
    $res['(3) elementData: 3 OBJECT de Entrada y null de relleno'] = ($arr.Count -ge 1 -and ([regex]::Matches($arr[0], ' \[\d+\]=' + (Q "$mem/Entrada;") + '@')).Count -eq 3 -and $arr[0] -match ' \[3\]=null')
    $res['(4) refs: [Ljava/lang/Object; via [0], [1] o [2]'] = Has $la '^\[mem\]   ref tipo=0 #\d+ \[Ljava/lang/Object;@[0-9a-f]+ v.a=\[[012]\]$'
    $res['(4) refs cierra con REPLY_STATUS y la pausa'] = Has $la '^\[mem\] status 0 ok count=1 pausa=\d+\.\d ms req=6 '
    $res['(RF1) la fixture asigno durante los recorridos (alloc-done)'] = (WaitLog 'alloc-done ms=' 20)
    $res['(5) find Fuga max=1 -> un objeto'] = Has $la ('^\[mem\] obj #\d+ ' + (Q "$mem/Fuga;"))
    $res['(5) memory-free durante el sleep'] = $freed
    $res['(5) open del Fuga liberado -> status 3'] = Has $la '^\[mem\] status 3 no existe .* req=9 '
    $res['(1-5) la fixture sigue viva'] = Alive $appPid

    # ---- Review Focus 1: traza y ganchos siguen llegando ----
    $fd = "$env:TEMP\e2e-heap-dump-$Serial.txt"
    & $adb -s $Serial logcat -c | Out-Null  # el memory-leak-done de antes no cuenta; "sigue viva" cubre lo anterior
    $p = StartCtl "dump $appPid 8 --include com.lordmacu.fixture." $fd
    Start-Sleep -Seconds 3
    $res['(RF1) escenario memory-leak durante el dump'] = (Scenario 'memory-leak' 'memory-leak-done total=')
    if (-not $p.WaitForExit(60000)) { $p.Kill() }
    $ld = Lines $fd
    Write-Host "--- dump (primeras 15 lineas de $($ld.Count)) ---`n$(($ld | Select-Object -First 15) -join "`n")`n----------------------"
    $res['(RF1) dump: traza de la fixture'] = Has $ld '-> com\.lordmacu\.fixture\.mem\.MemScenario\.leak'
    $res['(RF1) dump: ganchos (mem.fuga)'] = Has $ld '^HOOK -> mem\.fuga '
    $res['(RF1) la fixture sigue viva'] = Alive $appPid

    # ---- (6)-(7) estaticos ----
    $res['escenario statics'] = (Scenario 'statics' 'statics-done')
    $fs = "$env:TEMP\e2e-heap-s-$Serial.txt"
    $p = StartCtl "mem $appPid --steps /data/local/tmp/fx-statics-steps.txt" $fs
    if (-not $p.WaitForExit(120000)) { $p.Kill() }
    $ls = Lines $fs
    Write-Host "--- mem statics-steps ---`n$($ls -join "`n")`n----------------------"
    $res['(6) Config: MODO="prueba" NIVEL=7'] = Has $ls ('^\[mem\] est.ticos ' + (Q "$mem/Config;") + '(?=.* MODO="prueba")(?=.* NIVEL=7(\s|$))')
    $res['(6) Cache.INSTANCIA -> Cache con entradas'] = Has $ls ('^\[mem\] obj #\d+ ' + (Q "$mem/Cache;") + ' .*entradas=Ljava/util/ArrayList;@')
    $res['(6) ConfigTardia sin inicializar'] = Has $ls ('^\[mem\] est.ticos ' + (Q "$mem/ConfigTardia;") + ' sin inicializar$')
    $res['(6) sin clinit-tardia en logcat'] = -not ((Log) -match 'clinit-tardia')
    $res['(6) open MODO -> status 6'] = Has $ls '^\[mem\] status 6 .* req=5 '
    $res['(7) classes Lno/Existe; -> status 3'] = Has $ls '^\[mem\] status 3 no existe .* req=6 '
    $res['(6-7) la fixture sigue viva'] = Alive $appPid

    if ($CheckJni) {
        # ---- pedidos grandes bajo CheckJNI: ~50 000 HEAP_OBJECT, estaticos de clases con muchos campos, refs ----
        $fj = "$env:TEMP\e2e-heap-jni-$Serial.txt"
        $p = StartCtl "mem $appPid --steps /data/local/tmp/fx-checkjni-steps.txt" $fj
        if (-not $p.WaitForExit(300000)) { $p.Kill() }
        $lj = Lines $fj
        Write-Host "--- mem checkjni-steps (sin las lineas obj) ---`n$(($lj | Where-Object { $_ -notmatch '^\[mem\] obj #' }) -join "`n")`n$((Count $lj '^\[mem\] obj #')) objetos`n----------------------"
        $res['(CheckJNI) find HashMap$Node max=20000'] = Has $lj '^\[mem\] status [05] .* req=1 '
        $res['(CheckJNI) find Object sub max=30000'] = Has $lj '^\[mem\] status [05] .* req=2 '
        $res['(CheckJNI) mas de 45 000 objetos enviados'] = ((Count $lj '^\[mem\] obj #') -gt 45000)
        $res['(CheckJNI) estaticos de Character'] = Has $lj '^\[mem\] est.ticos Ljava/lang/Character; '
        $res['(CheckJNI) estaticos de KeyEvent'] = Has $lj '^\[mem\] est.ticos Landroid/view/KeyEvent; '
        $res['(CheckJNI) refs cierra con REPLY_STATUS'] = Has $lj '^\[mem\] status [05] .* req=6 '
        $jni = (& $adb -s $Serial logcat -d "--pid=$appPid") -join "`n"
        $res['(CheckJNI) sin JNI DETECTED ERROR ni abort'] = -not ($jni -match 'JNI DETECTED ERROR|Abort message|Fatal signal')
        $res['(CheckJNI) la fixture sigue viva'] = Alive $appPid
    }
    $res["wrap.$pkg vacio"] = ((Sh "getprop wrap.$pkg").Trim() -eq '')
    $all = (& $adb -s $Serial logcat -d) -join "`n"
    $res['Sin FATAL EXCEPTION ni Fatal signal de la fixture'] = (-not (($all -match "Process: $([regex]::Escape($pkg)), PID: $appPid\b") -or ($all -match "Fatal signal .* pid $appPid \(")))
} catch {
    $res['sin errores del script'] = $false
    Write-Host $_
} finally {
    if ($CheckJni -and $Serial) { & $adb -s $Serial shell "su 0 setprop dalvik.vm.checkjni false" | Out-Null }
    if ($leased -and -not $KeepDevice) { & "$PSScriptRoot\emu.ps1" down -Avd inspector_2 -Owner $owner | Out-Host }
}
Write-Host "`n===== RESUMEN e2e-heap ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
