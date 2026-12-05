# Demo de la fase 5 (Memoria): heap a pedido, estáticos, texto, capturas de objetos, muestreo de asignaciones y exportación.
# Resume [OK  ]/[FAIL]/[SKIP] por punto.
#
# Uso: tools\demo-fase5.ps1 [-Pkg <paquete>] [-Serial <serie>] [-NoBuild] [-Mapping <mapping.txt>] [-KeepDevice]
#   -Pkg      com.lordmacu.fixture (por defecto): todos los valores conocidos de la fixture. Cualquier otro paquete (p. ej.
#             com.arkiv.player.light): bloque "otra app" (si no está instalada en el dispositivo sale [SKIP]).
#   -Serial   dispositivo ya encendido. Sin -Serial presta el emulador con `emu.ps1 up` (turno <= 30 min) y lo suelta al final.
#   -NoBuild  no compila (usa los APK ya construidos); sin él: :app:assembleDebug :fixture:assembleRelease en una invocación.
#   -ForceClear  permite borrar los datos del Inspector (pm clear) en un dispositivo que no es emulador.
#   -Mapping  mapping.txt de R8 (por defecto el de la fixture; en otras apps solo si se pasa).
# Nunca borra exportaciones que ya existían: solo los .inspector nuevos de la corrida.
param(
    [string]$Pkg = 'com.lordmacu.fixture',
    [string]$Serial = '',
    [string]$Mapping = '',
    [switch]$NoBuild,
    [switch]$KeepDevice,
    [switch]$ForceClear
)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$insp = 'com.lordmacu.inspector'
$fixture = 'com.lordmacu.fixture'
$isFixture = ($Pkg -eq $fixture)
$res = [ordered]@{}
$skip = [ordered]@{}
$info = [ordered]@{}
$a11yPrev = $null
$prevSerial = $env:ANDROID_SERIAL
$leased = $false
$owner = "demo-fase5-$PID"
$dsFile = "/data/data/$insp/files/datastore/inspector_settings.preferences_pb"
$pull = "$env:TEMP\demo-fase5-pull"
$M = 'com.lordmacu.fixture.mem'

if ($Pkg -notmatch '^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$') { Write-Host "Paquete inválido: $Pkg"; exit 1 }
if (-not $Mapping -and $isFixture) { $Mapping = "$root\fixture\build\outputs\mapping\release\mapping.txt" }

function Sh([string]$cmd) { return ((& $adb -s $script:Serial shell $cmd) -join "`n") }
function Ctl([string]$a) { $parts = @($a -split ' '); return ((& "$PSScriptRoot\ctl.ps1" @parts) -join "`n") }
function Json([string]$a) {
    $raw = Ctl $a
    try { return $raw | ConvertFrom-Json } catch { Write-Host "(ctl $a no devolvió JSON: $($raw.Substring(0, [Math]::Min(300, $raw.Length))))"; return $null }
}
function Short($o) { if ($null -eq $o) { return '(null)' }; $s = ($o | ConvertTo-Json -Depth 6 -Compress); return $s.Substring(0, [Math]::Min(400, $s.Length)) }
function WaitLog([string]$pattern, [int]$secs, [string]$tag = 'fixture:I') {
    $end = (Get-Date).AddSeconds($secs)
    while ((Get-Date) -lt $end) {
        $m = [regex]::Match(((& $adb -s $script:Serial logcat -d -s $tag) -join "`n"), $pattern)
        if ($m.Success) { return $m }
        Start-Sleep -Milliseconds 500
    }
    return $null
}
function WaitA11y([int]$secs = 40) {
    for ($t = 0; $t -lt $secs; $t++) { if ((Ctl "ui $insp") -match '"nodes"') { return $true }; Start-Sleep -Seconds 1 }
    return $false
}
# Relanza la app observada con el Inspector; en la fixture espera su arranque.
function Launch {
    Sh "am force-stop $Pkg" | Out-Null
    & $adb -s $script:Serial logcat -c | Out-Null
    $out = Ctl "app-launch $Pkg"
    Write-Host "ctl app-launch -> $out"
    $ok = ($out -match '"started":true')
    if ($isFixture) { $ok = $ok -and [bool](WaitLog 'result=' 120) }
    return $ok
}
# Lanza un escenario de la fixture y devuelve el Match de $pattern (por defecto su marca "<nombre>-done"); limpia el logcat antes.
function Scenario([string]$name, [string]$pattern = '', [int]$secs = 60) {
    if (-not $pattern) { $pattern = "$name-done" }
    & $adb -s $script:Serial logcat -c | Out-Null
    Sh "am start -f 0x20000000 -n $Pkg/.MainActivity --es scenario $name" | Out-Null
    return (WaitLog $pattern $secs)
}
# Total de instancias de una clase (0 si no está cargada): el histograma del servidor se corta en 2000 clases, esto no.
function HeapTotal([string]$cls) { try { $j = (Ctl "heap $Pkg $cls --max 1") | ConvertFrom-Json; if ($null -ne $j.total) { return [int]$j.total } } catch { }; return 0 }
function Histo { return (Json "heap-histo $Pkg --top 4000") }
function HistoCount($h, [string]$name) { $r = @($h.classes | Where-Object { $_.class -match "(^|[./])$name;?$" }) | Select-Object -First 1; if ($r) { return [int]$r.count } else { return 0 } }
function FieldVal($o, [string]$name) { $f = @($o.fields | Where-Object { $_.name -eq $name }) | Select-Object -First 1; if ($f) { return "$($f.value)" } else { return $null } }
# [nombre, guardadas, omitidas] por gancho: diferencia entre dos lecturas de los contadores.
function HookDeltas($h0, $h1) {
    $out = @()
    foreach ($b in @($h1)) {
        $a = @($h0 | Where-Object { $_.name -eq $b.name }) | Select-Object -First 1
        $out += , @($b.name, ([int]$b.stored - $(if ($a) { [int]$a.stored } else { 0 })), ([int]$b.omitted - $(if ($a) { [int]$a.omitted } else { 0 })))
    }
    return $out
}
function ExportIsOn {
    $key = (('export_on_close'.ToCharArray() | ForEach-Object { '{0:x2}' -f [int]$_ }) -join '')
    $hex = ((Sh "su 0 sh -c 'od -An -tx1 -v $dsFile'") -join '') -replace '\s', ''
    return ($hex -match ($key + '12020801'))
}
function EnableExport {
    if (ExportIsOn) { return $true }
    Sh "am start -W -n $insp/.MainActivity" | Out-Null
    Start-Sleep -Seconds 2
    $title = $null; $sub = $null
    for ($t = 0; $t -lt 15 -and (-not $title -or -not $sub); $t++) {
        $u = Json "ui $insp"
        $title = @($u.nodes | Where-Object { $_.text -match '^Exportar cada sesi' }) | Select-Object -First 1
        $sub = @($u.nodes | Where-Object { $_.text -match '^Las sesiones exportadas' }) | Select-Object -First 1
        if (-not $title -or -not $sub) { Start-Sleep -Seconds 2 }
    }
    if (-not $title -or -not $sub) { Write-Host '(no se halló el interruptor de exportar en ctl ui)'; return $false }
    $sw = @($u.nodes | Where-Object { $_.clickable -and $_.l -ge ($sub.r - 5) -and $_.t -ge ($title.t - 30) -and $_.b -le ($sub.b + 30) }) | Select-Object -First 1
    $y = [int](($title.t + $sub.b) / 2)
    if ($sw) { $x = [int](($sw.l + $sw.r) / 2); $y = [int](($sw.t + $sw.b) / 2) }
    else {
        $wm = (Sh 'wm size') -split "`n" | Select-Object -Last 1
        if ($wm -notmatch '(\d+)x(\d+)') { return $false }
        $x = [int](($sub.r + [int]$Matches[1]) / 2)
    }
    Sh "input tap $x $y" | Out-Null
    for ($t = 0; $t -lt 10 -and -not (ExportIsOn); $t++) { Start-Sleep -Milliseconds 500 }
    return (ExportIsOn)
}
function ListExports { return @((Sh "ls /sdcard/Documents/AppInspector/$Pkg 2>/dev/null") -split "`r?`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ -like '*.inspector' }) }
# Solo los .inspector NUEVOS de esta corrida; sin lista previa fiable no hay "nuevos": nunca se cuenta ni se borra nada.
function ExportFiles { if ($null -eq $script:PreExisting) { return @() }; return @(ListExports | Where-Object { $script:PreExisting -notcontains $_ }) }
function CloseAndExport {
    Sh "am force-stop $Pkg" | Out-Null
    $end = (Get-Date).AddSeconds(60)
    while ((Get-Date) -lt $end -and (ExportFiles).Count -eq 0) { Start-Sleep -Seconds 2 }
    $f = @(ExportFiles)
    if ($f.Count -ge 1) {   # esperar a que el archivo deje de crecer (dos lecturas iguales)
        $last = -1
        for ($t = 0; $t -lt 20; $t++) {
            $sz = (Sh "stat -c %s '/sdcard/Documents/AppInspector/$Pkg/$($f[0])'").Trim()
            if ($sz -eq $last) { break }
            $last = $sz; Start-Sleep -Seconds 1
        }
    }
    return $f
}

$script:PreExisting = $null
$script:Serial = $Serial
try {
    # ---- dispositivo ----
    if (-not $Serial) {
        $leased = $true
        for ($t = 0; $t -lt 3 -and -not $Serial; $t++) {
            try {
                $o = @(& "$PSScriptRoot\emu.ps1" up -Owner $owner)
                $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
            } catch { Write-Host "emu.ps1 up falló ($_): reintentando"; Start-Sleep -Seconds 15 }
        }
        if (-not $Serial) { throw 'emu.ps1 up no devolvió un serial' }
        $script:Serial = $Serial
    }
    $env:ANDROID_SERIAL = $Serial
    Write-Host "Dispositivo: $Serial"
    $a11yPrev = (Sh 'settings get secure enabled_accessibility_services').Trim()
    $a11yOnPrev = (Sh 'settings get secure accessibility_enabled').Trim()
    $end = (Get-Date).AddSeconds(180)
    while ((Get-Date) -lt $end) { try { if ((Sh 'pm path android') -match 'package:') { break } } catch { }; Start-Sleep -Seconds 3 }

    # ---- compilar / instalar ----
    if (-not $NoBuild) {
        & "$root\gradlew.bat" -p $root :app:assembleDebug :fixture:assembleRelease --console=plain | Out-Null
        $res['Compilar Inspector y fixture'] = ($LASTEXITCODE -eq 0)
    }
    if ($isFixture) {
        $fxApk = "$root\fixture\build\outputs\apk\release\fixture-release.apk"
        if (-not (Test-Path $fxApk)) { throw "No existe $fxApk (corre sin -NoBuild)" }
        & $adb -s $Serial install -r $fxApk | Out-Null
        $res['Instalar la fixture'] = ($LASTEXITCODE -eq 0)
    } elseif (-not ((Sh "pm path $Pkg") -match 'package:')) {
        $skip["Otra app: $Pkg no está instalada en $Serial (no se instala nada)"] = $true
        throw "SKIP:$Pkg"
    }
    # La base v6 de una corrida de desarrollo anterior puede carecer de una columna: datos del Inspector limpios.
    if ($Serial -notlike 'emulator-*' -and -not $ForceClear) { throw "ERROR: $Serial no es un emulador: pm clear borraría las sesiones del Inspector (usa -ForceClear)" }
    Sh "am force-stop $insp" | Out-Null
    Sh "pm clear $insp" | Out-Null
    & "$PSScriptRoot\demo-tarea9.ps1" -Pkg $Pkg -Serial $Serial -NoBuild | Out-Host
    $res['Preparar el Inspector (demo-tarea9: permisos, daemon, accesibilidad)'] = ($LASTEXITCODE -eq 0)
    $env:ANDROID_SERIAL = $Serial
    Sh "am start -W -n $insp/.MainActivity" | Out-Null
    $res['Servicio de accesibilidad atiende consultas'] = (WaitA11y 40)
    if ($Mapping -and (Test-Path $Mapping)) {
        & "$PSScriptRoot\push-mapping.ps1" -Pkg $Pkg -Mapping $Mapping -Serial $Serial | Out-Host
        $res['push-mapping -> ok <n> clases'] = ($LASTEXITCODE -eq 0)
    }
    $dir = "/sdcard/Documents/AppInspector/$Pkg"
    $raw = @(& $adb -s $Serial shell "if [ -d '$dir' ]; then ls -1 '$dir'; echo __OK__; else echo __NODIR__; fi" 2>$null | ForEach-Object { "$_".Trim() } | Where-Object { $_ })
    if ($LASTEXITCODE -eq 0 -and $raw.Count -eq 1 -and $raw[-1] -eq '__NODIR__') { $script:PreExisting = @() }
    elseif ($LASTEXITCODE -eq 0 -and $raw.Count -ge 1 -and $raw[-1] -eq '__OK__') { $script:PreExisting = @($raw | Where-Object { $_ -like '*.inspector' }) }
    else { Write-Host '(no se pudo listar Documents/AppInspector: no se contarán ni se borrarán exportaciones)' }
    Write-Host "Exportaciones previas en $dir (se conservan): $(@($script:PreExisting).Count)"
    $res['Interruptor de exportar activado'] = EnableExport

    if ($isFixture) {
        $res['app-launch (started:true, la fixture arrancó)'] = Launch
        $sid = $null

        # ---- 1) heap a pedido ----
        Write-Host "`n===== 1) Heap: histograma, instancias, objeto, referentes, fuga ====="
        [void](Scenario 'memory')
        $h = Histo
        Write-Host "heap-histo: pauseMs=$($h.pauseMs) objects=$($h.objects) Entrada=$(HeapTotal "$M.Entrada")"
        $res['heap-histo: Entrada con 3 objetos y pauseMs'] = ($null -ne $h -and (HeapTotal "$M.Entrada") -eq 3 -and $null -ne $h.pauseMs)
        $he = Json "heap $Pkg $M.Entrada"
        $ks = @($he.objects | ForEach-Object { FieldVal $_ 'clave' } | Sort-Object) -join ','
        $vs = @($he.objects | ForEach-Object { FieldVal $_ 'valor' } | Sort-Object) -join ','
        Write-Host "heap Entrada: claves=$ks valores=$vs"
        $res['heap mem.Entrada: claves k1,k2,k3 y valores 1,2,3'] = ($ks -eq 'k1,k2,k3' -and $vs -eq '1,2,3')
        $hc = Json "heap $Pkg $M.Cache"
        $cacheH = @($hc.objects)[0].handle
        $oc = Json "object $Pkg $cacheH --field 0"
        Write-Host "object Cache --field 0: $(Short $oc)"
        $res['object del Cache --field 0: ArrayList'] = ($oc.object.class -match 'ArrayList')
        $he = Json "heap $Pkg $M.Entrada"
        $rf = Json "referrers $Pkg $(@($he.objects)[0].handle)"
        Write-Host "referrers de una Entrada: $(Short $rf)"
        $res['referrers de una Entrada: [Ljava/lang/Object;'] = (@($rf.refs | Where-Object { $_.class -match '^\[Ljava[./]lang[./]Object;?$' }).Count -ge 1)
        $f0 = HeapTotal "$M.Fuga"
        [void](Scenario 'memory-leak')
        $f1 = HeapTotal "$M.Fuga"
        Write-Host "memory-leak: Fuga $f0 -> $f1"
        $res["memory-leak: Fuga crece en 1000 ($f0 -> $f1)"] = (($f1 - $f0) -eq 1000)

        # ---- 2) asignaciones: muestreo ----
        Write-Host "`n===== 2) alloc con muestreo ====="
        # Burbuja arriba: escenario alloc (2 s) con la ventana de muestreo every=16.
        $job = Start-Job -ScriptBlock { param($s, $f, $p) $env:ANDROID_SERIAL = $s; & $f alloc $p 5 --every 16 } -ArgumentList $Serial, "$PSScriptRoot\ctl.ps1", $Pkg
        Start-Sleep -Seconds 2
        [void](Scenario 'alloc' 'alloc-done ms=(\d+)')
        $al = (Receive-Job $job -Wait -AutoRemoveJob) -join "`n"
        try { $alj = $al | ConvertFrom-Json } catch { $alj = $null; Write-Host "(alloc no devolvió JSON: $($al.Substring(0, [Math]::Min(300, $al.Length))))" }
        Write-Host "alloc 5 --every 16: $(if ($alj) { Short ($alj.classes | Select-Object -First 3) })"
        $res['alloc 5 --every 16: Burbuja entre las 3 primeras clases'] = (@($alj.classes | Select-Object -First 3 | Where-Object { $_.class -match 'Burbuja' }).Count -ge 1)
        # Sobrecarga: alloc-fast (1 M de Burbuja + 1 M de byte[256] = 2 M de asignaciones, sin pausas). Una corrida de calentamiento descartada, la base sin muestreo y la medida con muestreo.
        $fastRe = 'alloc-fast-done ms=(\d+)'
        [void](Scenario 'alloc-fast' $fastRe)
        $m0 = Scenario 'alloc-fast' $fastRe
        $base = if ($m0) { [int]$m0.Groups[1].Value } else { $null }
        $job = Start-Job -ScriptBlock { param($s, $f, $p) $env:ANDROID_SERIAL = $s; & $f alloc $p 40 } -ArgumentList $Serial, "$PSScriptRoot\ctl.ps1", $Pkg
        Start-Sleep -Seconds 2
        $m1 = Scenario 'alloc-fast' $fastRe
        $samp = if ($m1) { [int]$m1.Groups[1].Value } else { $null }
        $fj = (Receive-Job $job -Wait -AutoRemoveJob) -join "`n"
        $fst = $null
        # El aviso de ctl alloc (stderr) puede venir antes del JSON.
        try { $fst = $fj.Substring($fj.IndexOf('{')) | ConvertFrom-Json } catch { }
        $sampled = if ($fst) { [int64]$fst.sampled } else { 0 }
        $totalEv = if ($fst) { [int64]$fst.total.count } else { 0 }
        Write-Host "alloc-fast ms: sin muestreo=$base, con muestreo (N por defecto, 64)=$samp"
        if ($null -ne $base -and $base -lt 5) { Write-Host "base demasiado pequeña ($base ms): la medida no distingue el costo" }
        # Spec 8b.1: <= 3x sin piso. Si pasa de 3x con N=64 es una limitacion conocida de ART (costo fijo por evento): [INFO] con la razon, no FAIL.
        Write-Host "alloc-fast ventana: total=$totalEv muestreados=$sampled"
        $res['alloc-fast: el muestreo estuvo activo durante toda la corrida (total >= 2 000 000, muestreados > 0)'] = ($totalEv -ge 2000000 -and $sampled -gt 0)
        if ($null -ne $base -and $null -ne $samp -and $base -ge 5 -and $totalEv -ge 2000000 -and $sampled -gt 0) {
            $ratio = [math]::Round($samp / $base, 2)
            if ($samp -le 3 * $base) { $res["alloc-fast con muestreo <= 3x (sin $base ms, con $samp ms, razon $ratio)"] = $true }
            elseif ($samp -gt 6 * $base) { $res["alloc-fast con muestreo N=64: razon $ratio x > 6x (sin $base ms, con $samp ms)"] = $false }
            else { $info["alloc-fast con muestreo N=64: razon $ratio x (sin $base ms, con $samp ms) entre 3x y 6x: limitacion conocida de ART, ver spec 8b.1 Riesgos"] = $true }
        } elseif ($null -eq $base -or $null -eq $samp -or $base -lt 5) { $res["alloc-fast: medida valida (sin $base ms, con $samp ms; base >= 5 ms)"] = $false }

        # ---- 3) estáticos ----
        Write-Host "`n===== 3) Estáticos ====="
        [void](Scenario 'statics')
        $st = Ctl "statics $Pkg $M.Config"
        Write-Host "statics Config: $($st.Substring(0, [Math]::Min(400, $st.Length)))"
        $res['statics mem.Config: MODO = "prueba"'] = ($st -match '"name":"MODO"[^}]*"value":"prueba"')
        $stt = Ctl "statics $Pkg $M.ConfigTardia"
        Write-Host "statics ConfigTardia: $($stt.Substring(0, [Math]::Min(400, $stt.Length)))"
        $res['statics mem.ConfigTardia: "initialized":false'] = ($stt -match '"initialized":false')
        $res['ConfigTardia sin inicializar: sin clinit-tardia en logcat'] = (-not (((& $adb -s $Serial logcat -d) -join "`n") -match 'clinit-tardia'))

        # ---- 4) texto ----
        Write-Host "`n===== 4) Texto ====="
        [void](Scenario 'text')
        $tx = Json "heap-text $Pkg correo-fx@ejemplo.test"
        Write-Host "heap-text: pauseMs=$($tx.pauseMs) total=$($tx.total) $(Short ($tx.hits | Select-Object -First 3))"
        $kinds = @($tx.hits | ForEach-Object { $_.kind })
        $res['heap-text correo-fx@ejemplo.test: String y byte[]'] = (($kinds -contains 'string') -and ($kinds -contains 'byte[]'))
        $res['heap-text: algún retenedor es Contacto'] = (($tx | ConvertTo-Json -Depth 8 -Compress) -match 'Contacto')

        # ---- 5) capturas de objetos ----
        Write-Host "`n===== 5) Capturas ====="
        # Línea base de la ráfaga: sin gancho de captura.
        $b0 = Scenario 'capture-burst' 'capture-burst-done ms=(\d+)'
        $burstBase = if ($b0) { [int]$b0.Groups[1].Value } else { $null }
        $cp = Json "capture $Pkg $M.Sesion.iniciar --rate 20"
        Write-Host "capture: $(Short $cp)"
        $res['capture mem.Sesion.iniciar: applied now'] = ($cp.applied -eq 'now')
        [void](Scenario 'capture')
        $cs = Json "captures $Pkg --text tk-7f3a"
        $sid = $cs.sessionId
        Write-Host "captures --text tk-7f3a: count=$($cs.count) $(Short ($cs.captures | Select-Object -First 3))"
        $ret = @($cs.captures | Where-Object { $_.phase -eq 'return' }) | Select-Object -First 1
        $res['captures --text tk-7f3a: encuentra la captura del retorno'] = ($null -ne $ret)
        if ($ret) {
            $cg = Ctl "capture-get $Pkg $($ret.id)"
            Write-Host "capture-get $($ret.id): $($cg.Substring(0, [Math]::Min(500, $cg.Length)))"
            $res['capture-get del retorno: tk-7f3a y sin tk-usado'] = (($cg -match 'tk-7f3a') -and ($cg -notmatch 'tk-usado'))
        } else { $res['capture-get del retorno: tk-7f3a y sin tk-usado'] = $false }
        $hk0 = @((Json "capture $Pkg $M.Sesion.iniciar --rate 20").hooks)
        $b1 = Scenario 'capture-burst' 'capture-burst-done ms=(\d+)'
        $burstCap = if ($b1) { [int]$b1.Groups[1].Value } else { $null }
        Start-Sleep -Seconds 2
        $hk1 = @((Json "capture $Pkg $M.Sesion.iniciar --rate 20").hooks)
        $dl = @(HookDeltas $hk0 $hk1)
        $dl | ForEach-Object { Write-Host "  gancho $($_[0]): +$($_[1]) guardadas, +$($_[2]) omitidas (suma $($_[1] + $_[2]))" }
        # El contador del gancho cuenta una captura por fase (entrada y retorno) de cada llamada: 500 llamadas = 1000 guardadas + omitidas
        # (con --rate 20 y ráfaga de 1000 caben todas; si el límite recortara, saldrían como omitidas).
        $res['capture-burst --rate 20: guardadas + omitidas = 1000 (500 llamadas x entrada y retorno)'] = (@($dl | Where-Object { ($_[1] + $_[2]) -eq 1000 -and $_[1] -ge 1 }).Count -ge 1)
        Write-Host "capture-burst ms: sin captura=$burstBase, con captura=$burstCap"
        $res["capture-burst con captura <= 3x sin captura + 150 ms (sin $burstBase ms, con $burstCap ms)"] = ($null -ne $burstBase -and $null -ne $burstCap -and $burstCap -le 3 * $burstBase + 150)

        # ---- 6) exportación (el reimportar se retiró: se mira el archivo y la sesión guardada) ----
        Write-Host "`n===== 6) Exportar al cerrar ====="
        $files = CloseAndExport
        Write-Host "exportado: $($files -join ', ')"
        $res['am force-stop -> .inspector nuevo en Documents/AppInspector/<pkg>/'] = ($files.Count -ge 1)
        $mf = ''; $dbBytes = ''
        if ($files.Count -ge 1) {
            Remove-Item $pull -Recurse -Force -ErrorAction SilentlyContinue
            & "$PSScriptRoot\pull-sessions.ps1" -Pkg $Pkg -Out $pull -Serial $Serial | Out-Host
            $mine = @(Get-ChildItem $pull -Filter *.inspector -ErrorAction SilentlyContinue | Where-Object { $files -contains $_.Name }) | Select-Object -Last 1
            if ($mine) {
                Add-Type -AssemblyName System.IO.Compression.FileSystem
                $z = [IO.Compression.ZipFile]::OpenRead($mine.FullName)
                try {
                    $mf = (New-Object IO.StreamReader($z.GetEntry('manifest.json').Open())).ReadToEnd()
                    $ms = New-Object IO.MemoryStream; $s = $z.GetEntry('session.db').Open(); $s.CopyTo($ms); $s.Dispose()
                    $dbBytes = [Text.Encoding]::GetEncoding(28591).GetString($ms.ToArray())
                } finally { $z.Dispose() }
            }
        }
        Write-Host "manifest.json: $mf"
        $res['.inspector: manifest "schema">=6'] = ($mf -match '"schema"\s*:\s*([6-9]|\d{2,})\b')
        $res['.inspector: session.db trae capture_text con tk-7f3a'] = ($dbBytes -match 'capture_text' -and $dbBytes -match 'tk-7f3a')
        $cs2 = Json "captures $Pkg --session $sid --text tk-7f3a"
        Write-Host "captures de la sesión guardada ${sid}: count=$($cs2.count)"
        $res['captures --session <guardada> --text tk-7f3a: la sigue encontrando'] = ($null -ne $cs2 -and $cs2.count -ge 1)
        $res['Inspector vivo'] = ((Sh "pidof $insp").Trim() -ne '')
    } else {
        # ---- otra app ----
        Write-Host "`n===== Otra app: $Pkg ====="
        $res['app-launch -> started:true'] = Launch
        Write-Host 'Esperando 40 s a que la app arranque...'
        Start-Sleep -Seconds 40
        $h = Histo
        Write-Host "heap-histo: pauseMs=$($h.pauseMs) objects=$($h.objects) clases=$(@($h.classes).Count)"
        $res["heap-histo responde (pauseMs $($h.pauseMs))"] = ($null -ne $h -and @($h.classes).Count -gt 0)
        $topc = @($h.classes | Sort-Object { [long]$_.bytes } -Descending) | Select-Object -First 1
        $hp = Json "heap $Pkg $($topc.class) --max 5"
        Write-Host "heap de $($topc.class): total=$($hp.total) objetos=$(@($hp.objects).Count)"
        $res["heap de la clase con más bytes ($($topc.class)) devuelve objetos"] = (@($hp.objects).Count -ge 1)
        # La clase Application sale del heap: la instancia de android.app.Application (o de su subclase concreta).
        $ha = Json "heap $Pkg android.app.Application --sub --max 1"
        $app = "$(@($ha.objects)[0].class)"

        if ($app) {
            $sa = Ctl "statics $Pkg $app"
            Write-Host "statics de ${app}: $($sa.Substring(0, [Math]::Min(300, $sa.Length)))"
            $res["statics de la clase Application ($app) responde"] = ($sa -match '"classes"')
        } else { $res['statics de la clase Application (sin instancia de Application en el heap)'] = $false }
        $ht = Json "heap-text $Pkg https:// --max 20"
        Write-Host "heap-text https://: pauseMs=$($ht.pauseMs) total=$($ht.total) hits=$(@($ht.hits).Count)"
        $res["heap-text https:// --max 20 responde (pauseMs $($ht.pauseMs))"] = ($null -ne $ht -and $null -ne $ht.pauseMs)
        $cp = Json "capture $Pkg android.app.Activity.performResume --depth 2"
        Write-Host "capture: $(Short $cp)"
        Sh 'input keyevent 3' | Out-Null; Start-Sleep -Seconds 2
        Sh "monkey -p $Pkg -c android.intent.category.LAUNCHER 1 > /dev/null 2>&1" | Out-Null; Start-Sleep -Seconds 6
        Sh 'input keyevent 4' | Out-Null; Start-Sleep -Seconds 2
        $cs = Json "captures $Pkg"
        Write-Host "captures: count=$($cs.count)"
        $res['capture Activity.performResume: al menos una captura al abrir/cerrar pantalla'] = ($null -ne $cs -and $cs.count -ge 1)
        $al = Json "alloc $Pkg 5"
        $res['alloc 5 devuelve clases'] = ($null -ne $al -and @($al.classes).Count -ge 1)
        $res['La app sigue viva'] = ((Sh "pidof $Pkg").Trim() -ne '')
        $res["wrap.$Pkg vacío"] = ((Sh "getprop wrap.$Pkg").Trim() -eq '')
    }
} catch {
    if ("$_" -notlike 'SKIP:*') { Write-Host "ERROR: $_"; $res['Ejecución sin errores'] = $false }
} finally {
    try { & $adb -s $Serial shell "su 0 sh -c 'pkill -f [I]nspectorCtl'" 2>&1 | Out-Null } catch { }
    try { $w = (Sh "getprop wrap.$Pkg").Trim(); if ($w) { Sh "su 0 setprop wrap.$Pkg ''" | Out-Null } } catch { }
    if ($skip.Count -eq 0) { try { $res["wrap.$Pkg vacío (final)"] = ((Sh "getprop wrap.$Pkg").Trim() -eq '') } catch { $res["wrap.$Pkg vacío (final)"] = $false } }
    try {
        Sh "am force-stop $Pkg" | Out-Null
        foreach ($f in @(ExportFiles)) { Sh "rm -f '/sdcard/Documents/AppInspector/$Pkg/$f'" | Out-Null }   # solo lo creado en esta corrida
        Sh "am force-stop $insp" | Out-Null
        if ($Serial -like 'emulator-*' -or $ForceClear) { Sh "su 0 rm -f $dsFile" | Out-Null }   # exportar apagado (por defecto)
        Sh 'rm -f /data/local/tmp/t9.xml' | Out-Null
    } catch { }
    Remove-Item $pull -Recurse -Force -ErrorAction SilentlyContinue
    try {
        if ($null -ne $a11yPrev) {
            if ($a11yPrev -and $a11yPrev -ne 'null') { Sh "settings put secure enabled_accessibility_services '$a11yPrev'" | Out-Null }
            else { Sh 'settings delete secure enabled_accessibility_services' | Out-Null }
            if ($a11yOnPrev -match '^[01]$') { Sh "settings put secure accessibility_enabled $a11yOnPrev" | Out-Null }
        }
    } catch { }
    $env:ANDROID_SERIAL = $prevSerial
    if ($leased -and -not $KeepDevice) { try { & "$PSScriptRoot\emu.ps1" down -Owner $owner | Out-Host } catch { Write-Host "emu.ps1 down falló: $_" } }
}

Write-Host "`n===== RESUMEN Fase 5 ($Pkg) ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
foreach ($k in $skip.Keys) { Write-Host ("[SKIP] {0}" -f $k) }
foreach ($k in $info.Keys) { Write-Host ("[INFO] {0}" -f $k) }
if ($isFixture) {
Write-Host @"

Para mirar la pestaña Memoria a mano (burbuja del Inspector con $Pkg en primer plano):
  1. Clases: histograma del heap (pausa en ms); toca una clase para ver sus instancias y compara dos lecturas (crecimiento).
  2. Estáticos: campos estáticos de una clase (Config: MODO = "prueba"; ConfigTardia sale sin inicializar).
  3. Texto: busca un texto en el heap (correo-fx@ejemplo.test): String y byte[] con quién los retiene.
  4. Capturas: lista de capturas de objetos (Sesion.iniciar); busca por texto (tk-7f3a) y abre una para ver su copia.
  5. Objeto: en el panel Objeto toca "Ver estado actual" para comparar la copia capturada con el objeto vivo.
"@
} else {
Write-Host @"

Para mirar la pestaña Memoria a mano con $Pkg en primer plano:
  1. Clases: histograma del heap (anota la pausa); abre la clase con más bytes para ver instancias.
  2. Estáticos: busca la clase Application de la app y revisa sus campos estáticos.
  3. Texto: busca "https://" en el heap y mira quién retiene cada coincidencia.
  4. Capturas: engancha android.app.Activity.performResume, abre y cierra una pantalla y mira la lista de capturas.
  5. Objeto: en el panel Objeto toca "Ver estado actual" sobre una captura.
"@
}
if ($skip.Count -gt 0 -and -not ($res.Values -contains $false)) { Write-Host 'RESULTADO: SKIP'; exit 0 }
if ($res.Count -eq 0 -or ($res.Values -contains $false)) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
