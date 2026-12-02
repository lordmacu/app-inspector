# Un solo emulador compartido por turnos (pedido del dueño, 2026-12-01): kino_phone -> emulator-5556.
#
#   emu.ps1 up     -Owner t4 [-Shared]  -> enciende si hace falta, espera SU TURNO y escribe el serial
#                                          (-Shared: sin turno, solo para pruebas nativas que no instalan ni lanzan apps)
#   emu.ps1 down   -Owner t4            -> suelta préstamo y turno; si nadie lo usa, se apaga tras 5 min sin uso
#   emu.ps1 status                      -> qué está encendido, de quién es el turno y quién espera
#   emu.ps1 reap   [-AfterSec N]        -> (tras N s) apaga si no hay préstamos; borra préstamos de >6 h
#
# -Avd se acepta por compatibilidad: cualquier valor usa kino_phone. inspector_2 ya no se enciende.
# Tras encender: espera sys.boot_completed y pone SELinux en Permissive (lo necesita el script de wrap).
# Al recibir el turno: reinstala lo tuyo y no supongas estado de otro carril (otra app de prueba, otro Inspector).
param(
    [Parameter(Position = 0, Mandatory)][ValidateSet('up', 'down', 'status', 'reap')][string]$Cmd,
    [string]$Avd = 'kino_phone',
    [string]$Owner = $env:USERNAME,
    [switch]$Shared,
    [int]$AfterSec = 0,
    [int]$WaitMin = 45
)
$ErrorActionPreference = 'Stop'
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$emulator = "$sdk\emulator\emulator.exe"
$leaseRoot = Join-Path $env:LOCALAPPDATA 'emu-leases'
$A = 'kino_phone'
$serial = 'emulator-5556'
$emuArgs = @('-avd', $A, '-port', 5556, '-writable-system', '-no-snapshot-load')
$turnFile = Join-Path $leaseRoot "$A.turn"
$StaleTurnMin = 30   # un turno dura como máximo 30 min desde que se tomó; repetir `up` no lo alarga

function Write-EmuLog([string]$what) {
    # bitácora para saber quién encendió/apagó el emulador (se investigaron reinicios inesperados)
    try { Add-Content -Path (Join-Path $leaseRoot 'emu.log') -Value "$(Get-Date -Format o) [$Owner] pid=$PID $what" -Encoding utf8 } catch {}
}
function Test-Online([string]$s) { ((& $adb devices) -match "^$s\s+device$").Count -gt 0 }
function Get-LeaseDir([string]$name) { $d = Join-Path $leaseRoot $name; New-Item -ItemType Directory -Force $d | Out-Null; $d }
function Get-Leases([string]$name) { @(Get-ChildItem (Get-LeaseDir $name) -File -ErrorAction SilentlyContinue) }
function Read-Turn { if (Test-Path $turnFile) { (Get-Content $turnFile -Encoding UTF8 -ErrorAction SilentlyContinue | Select-Object -First 1) } }

function Start-Detached([string]$commandLine) {
    # Win32_Process.Create crea el proceso fuera del job del llamador (su padre es WmiPrvSE)
    $hidden = New-CimInstance -ClassName Win32_ProcessStartup -ClientOnly -Property @{ ShowWindow = [uint16]0 }
    $r = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine = "cmd.exe /c `"$commandLine`""; ProcessStartupInformation = $hidden }
    if ($r.ReturnValue -ne 0) { throw "No se pudo lanzar (WMI $($r.ReturnValue)): $commandLine" }
}

function Test-EmuProcess {
    # ya hay un qemu de este AVD (arrancando o encendido): no lanzar otro (FATAL "multiple emulators with the same AVD")
    @(Get-CimInstance Win32_Process -Filter "Name LIKE 'qemu-system%'" -ErrorAction SilentlyContinue | Where-Object { $_.CommandLine -match "-avd\s+$A(\s|$)" }).Count -gt 0
}

function Start-Emu {
    if (Test-Online $serial) { return }
    $log = Join-Path $env:TEMP "emu-$A.log"
    # candado de arranque: dos `up` a la vez no lanzan dos emuladores
    $startLock = Join-Path $leaseRoot "$A.starting"
    $mine = $false
    try {
        try { $fs = [IO.File]::Open($startLock, 'CreateNew', 'Write', 'None'); $fs.Close(); $mine = $true }
        catch [IO.IOException] { if (((Get-Date) - (Get-Item $startLock).LastWriteTime).TotalMinutes -gt 6) { Remove-Item $startLock -ErrorAction SilentlyContinue } }
        if ($mine -and -not (Test-EmuProcess)) {
            Write-EmuLog "arranca el emulador"
            # Lanzado vía WMI para que NO sea hijo de quien lo pide: si el comando del agente termina o
            # se corta, el árbol de procesos muere y con Start-Process el emulador moría con él.
            Start-Detached "`"$emulator`" $($emuArgs -join ' ') > `"$log`" 2> `"$log.err`""
        }
        Wait-Boot $log
    } finally { if ($mine) { Remove-Item $startLock -ErrorAction SilentlyContinue } }
}

function Wait-Boot([string]$log) {
    $deadline = (Get-Date).AddMinutes(4)
    while ((Get-Date) -lt $deadline) {
        if (Test-Online $serial) {
            $boot = (& $adb -s $serial shell getprop sys.boot_completed 2>$null) -join ''
            if ($boot.Trim() -eq '1') { & $adb -s $serial shell su 0 setenforce 0 2>$null | Out-Null; return }
        }
        Start-Sleep -Seconds 3
    }
    throw "El emulador $A no terminó de arrancar en 4 minutos (ver $log)"
}

function Enter-Turn {
    $deadline = (Get-Date).AddMinutes($WaitMin)
    $said = $false
    while ($true) {
        try {
            $fs = [IO.File]::Open($turnFile, 'CreateNew', 'Write', 'None')
            $b = [Text.Encoding]::UTF8.GetBytes("$Owner`n$(Get-Date -Format o)")
            $fs.Write($b, 0, $b.Length); $fs.Close(); return
        } catch [IO.IOException] {
            $holder = Read-Turn
            if ($holder -eq $Owner) { return }   # ya es mío (up repetido)
            $age = ((Get-Date) - (Get-Item $turnFile -ErrorAction SilentlyContinue).LastWriteTime).TotalMinutes
            $holderLease = Join-Path (Get-LeaseDir $A) "$holder"
            if ($age -gt $StaleTurnMin -or -not (Test-Path $holderLease)) {
                # turno vencido (30 min) o abandonado (su dueño ya no tiene préstamo)
                Remove-Item $turnFile -ErrorAction SilentlyContinue; continue
            }
            if ((Get-Date) -gt $deadline) { throw "No llegó el turno del emulador en $WaitMin min: lo tiene '$holder' desde hace $([int]$age) min" }
            if (-not $said) { Write-Host "Esperando turno del emulador (lo tiene '$holder')..."; $said = $true }
            Start-Sleep -Seconds 10
        }
    }
}

switch ($Cmd) {
    'up' {
        Write-EmuLog "up$(if ($Shared) {' -Shared'})"
        if ($Avd -ne $A) { Write-Host "Aviso: se usa $A (un solo emulador compartido), no $Avd." }
        Set-Content -Path (Join-Path (Get-LeaseDir $A) $Owner) -Value (Get-Date -Format o) -Encoding utf8
        if (-not $Shared) { Enter-Turn }
        Start-Emu
        Write-Output $serial
    }
    'down' {
        Write-EmuLog 'down'
        foreach ($avdName in @($A, 'inspector_2')) { Remove-Item (Join-Path (Get-LeaseDir $avdName) $Owner) -ErrorAction SilentlyContinue }
        if ((Read-Turn) -eq $Owner) { Remove-Item $turnFile -ErrorAction SilentlyContinue }
        # inspector_2 (legado): apagarlo cuando ya nadie lo use
        if ((Get-Leases 'inspector_2').Count -eq 0 -and (Test-Online 'emulator-5558')) { & $adb -s emulator-5558 emu kill 2>$null | Out-Null }
        $left = Get-Leases $A
        if ($left.Count -eq 0) {
            Start-Detached "powershell -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$PSCommandPath`" reap -AfterSec 300 -Owner reap-diferido"
            "Sin préstamos: $A se apagará en 5 min si nadie lo pide"
        } else { "Sigue encendido ${A}: lo usan $($left.Name -join ', ')" }
    }
    'status' {
        $on = if (Test-Online $serial) { 'encendido' } elseif (Test-EmuProcess) { 'arrancando' } else { 'apagado' }
        $who = (Get-Leases $A).Name -join ', '
        '{0,-12} {1,-15} {2,-10} turno: {3}  préstamos: {4}' -f $A, $serial, $on, ($(if (Read-Turn) { Read-Turn } else { '-' })), ($(if ($who) { $who } else { '-' }))
        if (Test-Online 'emulator-5558') { "inspector_2  emulator-5558   encendido (legado; se apaga al soltarlo: $((Get-Leases 'inspector_2').Name -join ', '))" }
    }
    'reap' {
        if ($AfterSec -gt 0) { Start-Sleep -Seconds $AfterSec }
        foreach ($avdName in @($A, 'inspector_2')) {
            Get-Leases $avdName | Where-Object { $_.LastWriteTime -lt (Get-Date).AddHours(-6) } | Remove-Item
        }
        if ((Get-Leases $A).Count -eq 0) {
            Remove-Item $turnFile -ErrorAction SilentlyContinue
            if (Test-Online $serial) { Write-EmuLog "reap: apaga (sin préstamos)"; & $adb -s $serial emu kill 2>$null | Out-Null; "Apagado $A (sin préstamos)" }
        }
        if ((Get-Leases 'inspector_2').Count -eq 0 -and (Test-Online 'emulator-5558')) { & $adb -s emulator-5558 emu kill 2>$null | Out-Null; "Apagado inspector_2 (legado)" }
    }
}
