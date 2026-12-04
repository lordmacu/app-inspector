# Emuladores compartidos por turnos (pedido del dueño 2026-12-02: "si hay espacio en RAM abre otro emulador").
# Dos puestos: kino_phone -> emulator-5556 (tiene Kino) e inspector_2 -> emulator-5558.
#
#   emu.ps1 up     -Owner t4 [-Avd kino_phone|inspector_2] [-Shared]
#        -> toma el turno del primer puesto libre (o del pedido con -Avd), lo enciende si hace falta y escribe SU serial.
#           Usa SIEMPRE el serial que devuelve (puede ser 5556 o 5558). -Shared: sin turno, solo pruebas nativas.
#   emu.ps1 down   -Owner t4            -> suelta préstamo y turno; un puesto sin préstamos se apaga tras 5 min
#   emu.ps1 status                      -> estado, turno y préstamos de cada puesto
#   emu.ps1 reap   [-AfterSec N]        -> (tras N s) apaga puestos sin préstamos; borra préstamos de >6 h
#
# Tras encender: espera sys.boot_completed y pone SELinux en Permissive (lo necesita el script de wrap).
# Al recibir el turno: reinstala lo tuyo y no supongas estado de otro carril (otra app de prueba, otro Inspector).
# Kino (com.arkiv.player.light) solo está en kino_phone: las demos con Kino piden -Avd kino_phone.
param(
    [Parameter(Position = 0, Mandatory)][ValidateSet('up', 'down', 'status', 'reap')][string]$Cmd,
    [string]$Avd = '',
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
New-Item -ItemType Directory -Force $leaseRoot | Out-Null
$Slots = @(
    @{ Name = 'kino_phone'; Port = 5556; Serial = 'emulator-5556' },
    @{ Name = 'inspector_2'; Port = 5558; Serial = 'emulator-5558' }
)
$StaleTurnMin = 30   # un turno dura como máximo 30 min desde que se tomó; repetir `up` no lo alarga

function Write-EmuLog([string]$what) {
    try { Add-Content -Path (Join-Path $leaseRoot 'emu.log') -Value "$(Get-Date -Format o) [$Owner] pid=$PID $what" -Encoding utf8 } catch {}
}
function Test-Online([string]$s) { ((& $adb devices) -match "^$s\s+device$").Count -gt 0 }
function Get-LeaseDir([string]$name) { $d = Join-Path $leaseRoot $name; New-Item -ItemType Directory -Force $d | Out-Null; $d }
function Get-Leases([string]$name) { @(Get-ChildItem (Get-LeaseDir $name) -File -ErrorAction SilentlyContinue) }
function Get-TurnFile($slot) { Join-Path $leaseRoot "$($slot.Name).turn" }
function Read-Turn($slot) { $f = Get-TurnFile $slot; if (Test-Path $f) { (Get-Content $f -Encoding UTF8 -ErrorAction SilentlyContinue | Select-Object -First 1) } }

function Start-Detached([string]$commandLine) {
    # Win32_Process.Create crea el proceso fuera del job del llamador (su padre es WmiPrvSE)
    $hidden = New-CimInstance -ClassName Win32_ProcessStartup -ClientOnly -Property @{ ShowWindow = [uint16]0 }
    $r = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine = "cmd.exe /c `"$commandLine`""; ProcessStartupInformation = $hidden }
    if ($r.ReturnValue -ne 0) { throw "No se pudo lanzar (WMI $($r.ReturnValue)): $commandLine" }
}

function Test-EmuProcess($slot) {
    @(Get-CimInstance Win32_Process -Filter "Name LIKE 'qemu-system%'" -ErrorAction SilentlyContinue | Where-Object { $_.CommandLine -match "-avd\s+$($slot.Name)(\s|$)" }).Count -gt 0
}

function Start-Emu($slot) {
    if (Test-Online $slot.Serial) { return }
    $log = Join-Path $env:TEMP "emu-$($slot.Name).log"
    $startLock = Join-Path $leaseRoot "$($slot.Name).starting"
    $mine = $false
    try {
        try { $fs = [IO.File]::Open($startLock, 'CreateNew', 'Write', 'None'); $fs.Close(); $mine = $true }
        catch [IO.IOException] { if (((Get-Date) - (Get-Item $startLock).LastWriteTime).TotalMinutes -gt 6) { Remove-Item $startLock -ErrorAction SilentlyContinue } }
        if ($mine -and -not (Test-EmuProcess $slot)) {
            Write-EmuLog "arranca $($slot.Name)"
            # un volcado de un fallo anterior abre un diálogo de "enviar reporte" que, con la ventana oculta, deja el arranque colgado
            Get-ChildItem (Join-Path $env:TEMP 'AndroidEmulator') -Filter 'emu-crash*' -ErrorAction SilentlyContinue | Remove-Item -Recurse -Force -ErrorAction SilentlyContinue
            Remove-Item (Join-Path $env:USERPROFILE ".android\avd\$($slot.Name).avd\*.lock") -Recurse -Force -ErrorAction SilentlyContinue
            # Lanzado vía WMI para que NO sea hijo de quien lo pide (si el comando del agente termina, no muere con él).
            Start-Detached "`"$emulator`" -avd $($slot.Name) -port $($slot.Port) -writable-system -no-snapshot-load > `"$log`" 2> `"$log.err`""
        }
        Wait-Boot $slot $log
    } finally { if ($mine) { Remove-Item $startLock -ErrorAction SilentlyContinue } }
}

function Wait-Boot($slot, [string]$log) {
    $deadline = (Get-Date).AddMinutes(4)
    while ((Get-Date) -lt $deadline) {
        if (Test-Online $slot.Serial) {
            $boot = (& $adb -s $slot.Serial shell getprop sys.boot_completed 2>$null) -join ''
            if ($boot.Trim() -eq '1') { & $adb -s $slot.Serial shell su 0 setenforce 0 2>$null | Out-Null; return }
        }
        Start-Sleep -Seconds 3
    }
    throw "El emulador $($slot.Name) no terminó de arrancar en 4 minutos (ver $log)"
}

function Try-Turn($slot) {
    # $true si el turno de este puesto es (o pasa a ser) de $Owner
    $f = Get-TurnFile $slot
    try {
        $fs = [IO.File]::Open($f, 'CreateNew', 'Write', 'None')
        $b = [Text.Encoding]::UTF8.GetBytes("$Owner`n$(Get-Date -Format o)")
        $fs.Write($b, 0, $b.Length); $fs.Close(); return $true
    } catch [IO.IOException] {
        $holder = Read-Turn $slot
        if ($holder -eq $Owner) { return $true }
        $age = ((Get-Date) - (Get-Item $f -ErrorAction SilentlyContinue).LastWriteTime).TotalMinutes
        if ($age -gt $StaleTurnMin -or -not (Test-Path (Join-Path (Get-LeaseDir $slot.Name) "$holder"))) {
            Remove-Item $f -ErrorAction SilentlyContinue   # turno vencido o abandonado
            return (Try-Turn $slot)
        }
        return $false
    }
}

function Enter-Turn($candidates) {
    $deadline = (Get-Date).AddMinutes($WaitMin)
    $said = $false
    while ($true) {
        # si ya tengo un turno, ese; si no, primero los puestos encendidos (no gasta un arranque)
        foreach ($s in $Slots) { if ((Read-Turn $s) -eq $Owner -and $candidates.Name -contains $s.Name) { return $s } }
        $ordered = @($candidates | Sort-Object { if (Test-Online $_.Serial) { 0 } else { 1 } })
        foreach ($s in $ordered) { if (Try-Turn $s) { return $s } }
        if ((Get-Date) -gt $deadline) { throw "No llegó turno de emulador en $WaitMin min ($(($candidates | ForEach-Object { "$($_.Name): $(Read-Turn $_)" }) -join ', '))" }
        if (-not $said) { Write-Host "Esperando turno de emulador ($(($candidates | ForEach-Object { "$($_.Name) lo tiene $(Read-Turn $_)" }) -join '; '))..."; $said = $true }
        Start-Sleep -Seconds 10
    }
}

function Stop-IfIdle($slot) {
    if ((Get-Leases $slot.Name).Count -eq 0) {
        Remove-Item (Get-TurnFile $slot) -ErrorAction SilentlyContinue
        if (Test-Online $slot.Serial) { Write-EmuLog "reap: apaga $($slot.Name) (sin préstamos)"; & $adb -s $slot.Serial emu kill 2>$null | Out-Null; "Apagado $($slot.Name) (sin préstamos)" }
    }
}

switch ($Cmd) {
    'up' {
        $cands = @(if ($Avd) { $Slots | Where-Object { $_.Name -eq $Avd } } else { $Slots })  # @(...) fuera: un if devuelve un solo puesto desenrollado (hashtable), y $cands[0] seria $null
        if ($cands.Count -eq 0) { throw "AVD desconocido: $Avd (usa kino_phone o inspector_2)" }
        Write-EmuLog "up$(if ($Shared) {' -Shared'})$(if ($Avd) {" -Avd $Avd"})"
        if ($Shared) {
            # pruebas nativas: cualquier puesto encendido, sin turno (no instalan ni lanzan apps)
            $slot = @($cands | Where-Object { Test-Online $_.Serial })[0]
            if (-not $slot) { $slot = $cands[0] }
        } else {
            foreach ($s in $cands) { Set-Content -Path (Join-Path (Get-LeaseDir $s.Name) $Owner) -Value (Get-Date -Format o) -Encoding utf8 }
            $slot = Enter-Turn $cands
            # el préstamo queda solo en el puesto que me tocó
            foreach ($s in $Slots) { if ($s.Name -ne $slot.Name) { Remove-Item (Join-Path (Get-LeaseDir $s.Name) $Owner) -ErrorAction SilentlyContinue } }
        }
        Set-Content -Path (Join-Path (Get-LeaseDir $slot.Name) $Owner) -Value (Get-Date -Format o) -Encoding utf8
        Write-EmuLog "turno en $($slot.Name)"
        Start-Emu $slot
        Write-Output $slot.Serial
    }
    'down' {
        Write-EmuLog 'down'
        foreach ($s in $Slots) {
            Remove-Item (Join-Path (Get-LeaseDir $s.Name) $Owner) -ErrorAction SilentlyContinue
            if ((Read-Turn $s) -eq $Owner) { Remove-Item (Get-TurnFile $s) -ErrorAction SilentlyContinue }
        }
        $idle = @($Slots | Where-Object { (Get-Leases $_.Name).Count -eq 0 -and (Test-Online $_.Serial) })
        if ($idle.Count -gt 0) {
            Start-Detached "powershell -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$PSCommandPath`" reap -AfterSec 300 -Owner reap-diferido"
            "Sin préstamos: $(($idle.Name) -join ', ') se apagará(n) en 5 min si nadie lo(s) pide"
        } else { 'Préstamo soltado' }
    }
    'status' {
        foreach ($s in $Slots) {
            $on = if (Test-Online $s.Serial) { 'encendido' } elseif (Test-EmuProcess $s) { 'arrancando' } else { 'apagado' }
            $who = (Get-Leases $s.Name).Name -join ', '
            $t = Read-Turn $s
            '{0,-12} {1,-15} {2,-10} turno: {3}  préstamos: {4}' -f $s.Name, $s.Serial, $on, ($(if ($t) { $t } else { '-' })), ($(if ($who) { $who } else { '-' }))
        }
    }
    'reap' {
        if ($AfterSec -gt 0) { Start-Sleep -Seconds $AfterSec }
        foreach ($s in $Slots) {
            Get-Leases $s.Name | Where-Object { $_.LastWriteTime -lt (Get-Date).AddHours(-6) } | Remove-Item
            Stop-IfIdle $s
        }
    }
}
