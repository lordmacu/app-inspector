# Perfil de dispositivo para las herramientas de la PC (dot-source: . "$PSScriptRoot\device.ps1").
#   avd    -> emulador: root con "su 0 sh -c '...'"
#   magisk -> teléfono real con Magisk: "su -c '...'"
# $env:INSPECTOR_PROFILE (avd|magisk) fuerza el perfil.
# Turno del Redmi SERIAL: Enter-DeviceLock / Exit-DeviceLock (candado compartido con otra sesión).
# Invocar ctl.ps1/start-daemon.ps1 con & o -File (no con dot-source: se perdería el estado del turno).
# Los scripts de turno (e2e-redmi.ps1, demo-fase8.ps1 -Redmi, Task 8) DEBEN llamar Test-DeviceTurn
# entre pasos y parar si devuelve $false (ya soltó el candado); y Exit-DeviceLock desde finally.
if ($null -eq $script:ProfileCache) { $script:ProfileCache = @{} }   # sobreviven a un nuevo dot-source
$script:DeviceLockDir = 'C:/Users/User/.claude'   # las pruebas lo apuntan a una carpeta temporal
$script:DeviceLockSerial = 'SERIAL'
$script:DeviceLockPollSeconds = 5
$script:DeviceLockStaleMinutes = 25
if ($null -eq $script:DeviceLockMine) { $script:DeviceLockMine = @{} }
if ($null -eq $script:DeviceLockExpired) { $script:DeviceLockExpired = @{} }
$script:DeviceNow = { Get-Date }                  # reloj inyectable para pruebas
$script:DeviceSuTimeoutSeconds = 10

function Get-AdbPath {
    $sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
    return "$sdk\platform-tools\adb.exe"
}

# Serial a usar: el pedido, $env:ANDROID_SERIAL o el único dispositivo listo de `adb devices` (misma regla que el CLI de Node).
function Resolve-DeviceSerial([string]$Serial) {
    if ($Serial) { return $Serial }
    if ($env:ANDROID_SERIAL) { return $env:ANDROID_SERIAL }
    $ready = @(& (Get-AdbPath) devices | Select-Object -Skip 1 | ForEach-Object { if ($_ -match '^(\S+)\s+device\s*$') { $Matches[1] } })
    if ($ready.Count -eq 1) { return $ready[0] }
    if ($ready.Count -eq 0) { throw 'no hay ningún dispositivo conectado (adb devices)' }
    throw "hay varios dispositivos conectados: $($ready -join ', '); usa `$env:ANDROID_SERIAL (o -Serial en start-daemon.ps1)"
}

function Get-DeviceProfile([string]$Serial) {
    $ErrorActionPreference = 'Continue'   # el stderr de un nativo no debe lanzar en PS 5.1
    if ($env:INSPECTOR_PROFILE) {
        if ($env:INSPECTOR_PROFILE -notin 'avd', 'magisk') { throw "INSPECTOR_PROFILE inválido: '$($env:INSPECTOR_PROFILE)' (use avd o magisk)" }
        return $env:INSPECTOR_PROFILE
    }
    if ($Serial -like 'emulator-*') { return 'avd' }
    if ($script:ProfileCache.ContainsKey($Serial)) { return $script:ProfileCache[$Serial] }
    $adb = Get-AdbPath
    $st = ("$(& $adb -s $Serial get-state 2>$null)").Trim()
    if ($st -ne 'device') { throw "el dispositivo $Serial no está listo (adb get-state = '$st'); no se adivina el perfil" }
    $p = 'avd'
    if ((("$(& $adb -s $Serial shell getprop ro.kernel.qemu 2>$null)").Trim()) -eq '1') { $p = 'avd' }
    else {
        $v = ("$(& $adb -s $Serial shell magisk -v 2>$null)").Trim()
        if ($LASTEXITCODE -eq 0 -and $v) { $p = 'magisk' }
        else {
            # su -c id puede quedarse esperando el diálogo de Magisk en el teléfono: con tiempo límite
            $psi = New-Object Diagnostics.ProcessStartInfo $adb, "-s $Serial shell su -c id"
            $psi.UseShellExecute = $false; $psi.RedirectStandardOutput = $true; $psi.RedirectStandardError = $true; $psi.CreateNoWindow = $true
            $proc = [Diagnostics.Process]::Start($psi)
            $outTask = $proc.StandardOutput.ReadToEndAsync(); [void]$proc.StandardError.ReadToEndAsync()
            if (-not $proc.WaitForExit($script:DeviceSuTimeoutSeconds * 1000)) {
                try { $proc.Kill() } catch { }
                throw "su -c id no respondió en $($script:DeviceSuTimeoutSeconds) s: ¿Magisk pide confirmación en el teléfono? Acéptela o pare."
            }
            $o = $outTask.Result
            if ($o -match 'uid=0') { $p = 'magisk' }
        }
    }
    $script:ProfileCache[$Serial] = $p
    return $p
}

function Get-RootCommand([string]$Profile, [string]$Inner) {
    if ($Profile -eq 'magisk') { return "su -c '$Inner'" }
    return "su 0 sh -c '$Inner'"
}

function Invoke-Root([string]$Serial, [string]$Inner) {
    $cmd = Get-RootCommand (Get-DeviceProfile $Serial) $Inner
    & (Get-AdbPath) -s $Serial shell $cmd
}

# Ejecuta $Inner como root. En avd es IDÉNTICO a Invoke-Root (el flujo del emulador no cambia).
# En magisk el `su -c '...'` de MIUI/HyperOS maltrata las comillas y $(...)/&/redirecciones anidadas: se empuja el
# comando como script a /data/local/tmp (world-writable, sin root) y se mueve con root (su -c mv) antes de correrlo.
function Invoke-RootScript([string]$Serial, [string]$Inner, [string]$Name = 'inspector-cmd.sh') {
    if ((Get-DeviceProfile $Serial) -ne 'magisk') { return Invoke-Root $Serial $Inner }
    $adb = Get-AdbPath
    $localSuffix = [guid]::NewGuid().ToString('N').Substring(0, 8)   # dos ctl.ps1 en paralelo no se pisan el script
    $local = Join-Path ([IO.Path]::GetTempPath()) "$Name.$localSuffix"
    [IO.File]::WriteAllText($local, ("#!/system/bin/sh`n$Inner`n" -replace "`r`n", "`n"))
    # Nombre único en /data/local/tmp (world-writable): evita que otro proceso shell plante un symlink con ese nombre.
    $rand = [guid]::NewGuid().ToString('N').Substring(0, 8)
    $staged = "/data/local/tmp/$Name.$rand"
    $final = "/data/local/tmp/inspectord/$Name"   # carpeta de root: mover ahí antes de ejecutar
    # adb push escribe "1 file pushed" por stderr; bajo $ErrorActionPreference='Stop' (lo fijan los e2e) PS 5.1 lo vuelve
    # error terminante. Se corre por cmd con ambos flujos a nul y se chequea el exit code (mismo patrón que ctl.ps1 con exec-out).
    cmd /c "`"$adb`" -s $Serial push `"$local`" `"$staged`" >nul 2>nul"
    if ($LASTEXITCODE -ne 0) { throw "adb push a $staged falló (exit $LASTEXITCODE)" }
    & $adb -s $Serial shell "su -c 'mkdir -p /data/local/tmp/inspectord && mv $staged $final && chmod 755 $final && $final'"
}

function Enter-DeviceLock([string]$Serial, [string]$What, [int]$WaitMinutes = 30) {
    if ($Serial -ne $script:DeviceLockSerial) { return }
    $file = Join-Path $script:DeviceLockDir "redmi-$Serial.lock"
    New-Item -ItemType Directory -Force -Path $script:DeviceLockDir | Out-Null
    $token = [guid]::NewGuid().ToString('N')
    $limit = (& $script:DeviceNow).AddMinutes($WaitMinutes)
    $fallos = 0
    while ($true) {
        $now = & $script:DeviceNow
        $line = "App Inspector · $What · $($now.ToString('HH:mm')) · pid $PID · $token"
        try {
            $fs = [IO.File]::Open($file, 'CreateNew', 'Write', 'None')
            try { $b = (New-Object Text.UTF8Encoding($false)).GetBytes($line); $fs.Write($b, 0, $b.Length) } finally { $fs.Dispose() }
            $script:DeviceLockExpired.Remove($Serial)
            $script:DeviceLockMine[$Serial] = @{ Token = $token; Start = $now; Warned = $false }
            return
        } catch [IO.IOException] {
            if (-not (Test-Path $file)) {   # lo soltaron entre medias, o error persistente (carpeta mala): pocos reintentos
                if (++$fallos -gt 50) { throw "no se pudo crear el candado ${file}: $_" }
                Start-Sleep -Milliseconds 100; continue
            }
            $info = (Get-Content $file -Encoding UTF8 -ErrorAction SilentlyContinue) -join ' '
            $age = ($now - (Get-Item $file).LastWriteTime).TotalMinutes
            if ($age -gt $script:DeviceLockStaleMinutes) {
                throw "candado obsoleto de hace $([int]$age) min en ${file}: '$info'. No se roba solo; si esa sesión ya no existe, bórrelo a mano."
            }
            if ($now -ge $limit) { throw "el Redmi $Serial sigue ocupado ($file): $info" }
            Write-Host 'Redmi ocupado por otra sesión; esperando...'
            Start-Sleep -Seconds $script:DeviceLockPollSeconds
        }
    }
}

# $true mientras el turno sigue vigente; avisa a los 18 min; pasados 20 min suelta el candado y devuelve $false.
function Test-DeviceTurn([string]$Serial, [int]$LimitMinutes = 20) {
    $mine = $script:DeviceLockMine[$Serial]
    if ($script:DeviceLockExpired[$Serial]) { return $false }   # ya se soltó por pasarse: sigue siendo $false
    if (-not $mine) { return $true }
    $min = ((& $script:DeviceNow) - $mine.Start).TotalMinutes
    if ($min -gt $LimitMinutes) {
        Write-Host "Turno del Redmi pasado de $LimitMinutes min: se suelta el candado."
        Exit-DeviceLock $Serial
        $script:DeviceLockExpired[$Serial] = $true
        return $false
    }
    if ($min -ge ($LimitMinutes - 2) -and -not $mine.Warned) { $mine.Warned = $true; Write-Host "Aviso: el turno del Redmi lleva $([int]$min) min (límite $LimitMinutes)." }
    return $true
}

function Exit-DeviceLock([string]$Serial) {
    $ErrorActionPreference = 'Continue'
    $mine = $script:DeviceLockMine[$Serial]
    if (-not $mine) { return }   # no es nuestro: no se toca nada (ni el teléfono)
    $file = Join-Path $script:DeviceLockDir "redmi-$Serial.lock"
    try {
        $adb = Get-AdbPath
        foreach ($c in @('input keyevent KEYCODE_HOME', 'settings put system accelerometer_rotation 1', 'wm density reset')) {
            try { & $adb -s $Serial shell $c 2>$null | Out-Null } catch { Write-Host "aviso: falló '$c': $_" }
        }
    } finally {
        try {
            if ((Test-Path $file) -and ([IO.File]::ReadAllText($file).Contains($mine.Token))) { Remove-Item $file -Force }
        } finally { $script:DeviceLockMine.Remove($Serial) }
    }
}
