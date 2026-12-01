# Medicion de arranque (Task 10, fase 2): tiempo desde el lanzamiento hasta el primer paquete de respuesta con datos
# (>= MinLen bytes) desde la red del catalogo (por defecto 185.199.0.0/16 = raw.githubusercontent.com, el de Kino).
# El reloj arranca con `date` en el mismo comando de shell que lanza `am start` (sin pasar por el daemon), y el
# paquete lo marca tcpdump en el dispositivo (mismo reloj).
#
# Modos (wrap.<pkg> lo pone este script con su propio guion, sin el daemon):
#   nowrap -> sin wrap (zygote normal)          wrap   -> wrap con exec tal cual (proceso fresco, sin JVMTI)
#   plugin -> wrap + -Xplugin:libopenjdkjvmti   agent  -> wrap + plugin + -agentpath (opciones extra en -Opts)
# -So sube ese libinspector.so como libinspector-<Tag>.so (si no, usa el que ya este subido con ese -Tag): asi se
# pueden intercalar corridas de dos versiones del agente (el ruido del emulador cambia mucho de un minuto a otro).
# Uso: tools\bench-kino.ps1 -Mode agent -Opts 'hooks=0;exc=0' -Runs 5 [-So path\libinspector.so] [-Serial <serie>]  (sin -Serial: presta inspector_2 con emu.ps1)
param(
    [string]$Serial = '',
    [ValidateSet('nowrap', 'wrap', 'plugin', 'agent')][string]$Mode = 'agent',
    [string]$Opts = '',
    [int]$Runs = 5,
    [string]$So = '',
    [string]$Pkg = 'com.arkiv.player.light',
    [string]$Net = '185.199.0.0/16',
    [int]$MinLen = 1000,
    [int]$Timeout = 60,
    [int]$Settle = 3,
    [string]$Tag = 'bench'
)
$ErrorActionPreference = 'Stop'
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$dir = '/data/local/tmp/inspectord'
if ($Tag -notmatch '^[A-Za-z0-9_-]+$') { throw "tag no permitido: $Tag" }
$lib = "$dir/libinspector-$Tag.so"
$script = "$dir/wrap-bench.sh"
$pcap = '/data/local/tmp/bench-kino.pcap'
if ($Opts -notmatch '^[A-Za-z0-9_.=;,]*$') { throw "opciones no permitidas: $Opts" }
$leased = $false
$owner = "bench-kino-$PID"
if (-not $Serial) {
    $o = @(& "$PSScriptRoot/emu.ps1" up -Avd inspector_2 -Owner $owner)
    $Serial = @($o | Where-Object { "$_" -match '^emulator-[0-9]+$' } | Select-Object -Last 1)[0]
    if (-not $Serial) { Write-Host "emu.ps1 up no devolvio un serial: $($o -join ' ')"; & "$PSScriptRoot/emu.ps1" down -Avd inspector_2 -Owner $owner | Out-Host; exit 1 }
    $leased = $true
}

try {
function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }
function Su([string]$cmd) { return ((& $adb -s $Serial shell "su 0 sh -c '$cmd'") -join "`n") }

Su "mkdir -p $dir" | Out-Null
if ($So) {
    & $adb -s $Serial push $So /data/local/tmp/libinspector-bench.so | Out-Null
    Su "cp /data/local/tmp/libinspector-bench.so $lib && chmod 644 $lib" | Out-Null
}
$uid = (Su 'stat -c %u /data/data/com.lordmacu.inspector').Trim()
$comp = ((Sh "cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $Pkg") -split "`r?`n" | Where-Object { $_ -match '/' } | Select-Object -Last 1).Trim()

$body = switch ($Mode) {
    'wrap' { 'exec $cmd "$@"' }
    'plugin' { 'exec $cmd -Xplugin:libopenjdkjvmti.so "$@"' }
    'agent' {
        $o = "uid=$uid;proc=$Pkg;trace=0" + $(if ($Opts) { ";$Opts" } else { '' })
        "exec `$cmd -Xplugin:libopenjdkjvmti.so '-agentpath:$lib=$o' `"`$@`""
    }
    default { '' }
}
# setprop con valor vacio no sobrevive a las comillas de PowerShell -> adb -> su: va en un guion propio.
$clear = "$dir/wrap-bench-clear.sh"
$tmpc = "$env:TEMP\wrap-bench-clear-$Serial.sh"
[IO.File]::WriteAllText($tmpc, "#!/system/bin/sh`nsetprop wrap.$Pkg `"`"`n")
& $adb -s $Serial push $tmpc /data/local/tmp/wrap-bench-clear.sh | Out-Null
Su "cp /data/local/tmp/wrap-bench-clear.sh $clear && chmod 755 $clear" | Out-Null
if ($Mode -ne 'nowrap') {
    $tmp = "$env:TEMP\wrap-bench-$Serial.sh"
    [IO.File]::WriteAllText($tmp, "#!/system/bin/sh`ncmd=`$1`nshift`n$body`n")
    & $adb -s $Serial push $tmp /data/local/tmp/wrap-bench.sh | Out-Null
    Su "cp /data/local/tmp/wrap-bench.sh $script && chmod 755 $script" | Out-Null
}

$times = @()
try {
    for ($r = 1; $r -le $Runs; $r++) {
        Sh "am force-stop $Pkg" | Out-Null
        Su $clear | Out-Null
        if ($Mode -ne 'nowrap') { Su "setprop wrap.$Pkg $script" | Out-Null }
        Start-Sleep -Seconds $Settle
        & $adb -s $Serial logcat -c | Out-Null
        Su "rm -f $pcap" | Out-Null
        $tdPid = (Su "setsid tcpdump -i any -n -U -w $pcap net $Net >/dev/null 2>&1 & echo `$!").Trim()
        Start-Sleep -Milliseconds 1500
        $t0 = [double]((Su "date +%s.%N; am start -n $comp >/dev/null 2>&1") -split "`r?`n")[0].Trim()
        $ms = $null
        for ($i = 0; $i -lt $Timeout -and $null -eq $ms; $i++) {
            Start-Sleep -Seconds 1
            $line = ((Su "tcpdump -r $pcap -n -tt greater $MinLen and src net $Net 2>/dev/null | head -1") -split "`r?`n")[0]
            if ($line -match '^(\d+\.\d+)') { $ms = [int](([double]$Matches[1] - $t0) * 1000) }
        }
        Su "kill $tdPid" | Out-Null
        $log = (& $adb -s $Serial logcat -d -s inspector:I) -join "`n"
        $notes = @($log -split "`r?`n" | Where-Object { $_ -match 'tiempos:|hooksInit|stats:|descartes:|activo pid|eventos de excepciones' } |
            ForEach-Object { ($_ -replace '^.*?inspector\s*:\s*', '') })
        # Con wrap, WrapperInit repite en el proceso el preload del zygote: su tiempo explica buena parte del costo.
        $wl = (& $adb -s $Serial logcat -d -s WrapperInitTiming:V Zygote:I) -join "`n"
        $notes += @($wl -split "`r?`n" | Where-Object { $_ -match 'PreloadClasses took|PreloadResources took|preloaded \d+ classes' } |
            ForEach-Object { ($_ -replace '^.*?(WrapperInitTiming|Zygote)\s*:\s*', 'preload: ') })
        $shown = if ($null -eq $ms) { 'sin paquete' } else { "$ms ms" }
        Write-Host "[$Mode $Tag $Opts] corrida ${r}: $shown"
        foreach ($n in $notes | Select-Object -Last 8) { Write-Host "    $n" }
        if ($null -ne $ms) { $times += $ms }
    }
} finally {
    Su $clear | Out-Null
    Sh "am force-stop $Pkg" | Out-Null
    Write-Host "wrap.$Pkg = [$((Sh "getprop wrap.$Pkg").Trim())]"
}
} finally { if ($leased) { & "$PSScriptRoot/emu.ps1" down -Avd inspector_2 -Owner $owner | Out-Host } }
$sorted = @($times | Sort-Object)
$median = if ($sorted.Count) { $sorted[[int][math]::Floor(($sorted.Count - 1) / 2)] } else { -1 }
Write-Host ("RESULTADO [{0} $Tag {1}] corridas={2} ms: {3} | mediana={4}" -f $Mode, $Opts, $sorted.Count, ($times -join ', '), $median)
