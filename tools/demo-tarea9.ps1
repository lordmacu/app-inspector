# Demo Tarea 9: compila e instala el Inspector, concede lo que adb puede conceder (overlay, notificaciones,
# servicio de accesibilidad), arranca inspectord, habilita -Pkg desde la pantalla Apps y abre el Inspector.
# Uso: tools\demo-tarea9.ps1 [-Pkg com.lordmacu.fixture] [-Serial emulator-5556] [-NoBuild]
param([string]$Pkg = 'com.lordmacu.fixture', [string]$Serial = 'emulator-5556', [switch]$NoBuild)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$root = Split-Path $PSScriptRoot -Parent
$insp = 'com.lordmacu.inspector'
$a11y = "$insp/$insp.service.ForegroundWatcher"
$apk = "$root\app\build\outputs\apk\debug\app-debug.apk"
$res = [ordered]@{}

if ($Pkg -notmatch '^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$') { Write-Host "Paquete invalido: $Pkg"; exit 1 }

function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }

# Vuelca la jerarquia de la pantalla (uiautomator) y devuelve los nodos como XmlElement.
function Get-Nodes {
    Sh 'uiautomator dump /data/local/tmp/t9.xml' | Out-Null
    [xml]$x = Sh 'cat /data/local/tmp/t9.xml'
    return @($x.SelectNodes('//node'))
}

function Tap-Node($n) {
    if ($n.bounds -notmatch '\[(\d+),(\d+)\]\[(\d+),(\d+)\]') { throw "bounds inesperados: $($n.bounds)" }
    $x = [int](([int]$Matches[1] + [int]$Matches[3]) / 2); $y = [int](([int]$Matches[2] + [int]$Matches[4]) / 2)
    Sh "input tap $x $y" | Out-Null
}

if (-not $NoBuild) {
    try {
        Push-Location $root
        & "$root\gradlew.bat" :app:assembleDebug -q
        $res['Compilar :app:assembleDebug'] = ($LASTEXITCODE -eq 0)
    } catch { $res['Compilar :app:assembleDebug'] = $false; Write-Host $_ } finally { Pop-Location }
}

try {
    & $adb -s $Serial install -r $apk | Out-Null
    $res['Instalar Inspector'] = ($LASTEXITCODE -eq 0)
} catch { $res['Instalar Inspector'] = $false; Write-Host $_ }

try {
    $res["App $Pkg instalada"] = ((Sh "pm path $Pkg") -match 'package:')
} catch { $res["App $Pkg instalada"] = $false; Write-Host $_ }

try {
    Sh "appops set $insp SYSTEM_ALERT_WINDOW allow" | Out-Null
    $res['Permiso de superposicion (overlay)'] = ((Sh "appops get $insp SYSTEM_ALERT_WINDOW") -match 'allow')
} catch { $res['Permiso de superposicion (overlay)'] = $false; Write-Host $_ }

try {
    Sh "pm grant $insp android.permission.POST_NOTIFICATIONS" | Out-Null
    $res['Permiso de notificaciones'] = ((Sh "dumpsys package $insp") -match 'POST_NOTIFICATIONS: granted=true')
} catch { $res['Permiso de notificaciones'] = $false; Write-Host $_ }

try {
    # Tras reinstalar, el daemon viejo apunta al APK anterior: se reinicia.
    & "$PSScriptRoot\start-daemon.ps1" -Serial $Serial -Force
    $res['inspectord en ejecucion'] = ($LASTEXITCODE -eq 0)
} catch { $res['inspectord en ejecucion'] = $false; Write-Host $_ }

try {
    # Habilitar desde la pantalla Apps (asi se actualizan los ajustes de la app y enabled-apps.txt del daemon).
    Sh "am force-stop $insp" | Out-Null
    Sh "am start -W -n $insp/.MainActivity" | Out-Null
    Start-Sleep -Seconds 2
    $search = Get-Nodes | Where-Object { $_.text -eq 'Buscar app' -or ($_.class -match 'EditText') } | Select-Object -First 1
    if (-not $search) { throw 'no se encontro el campo "Buscar app"' }
    Tap-Node $search
    Start-Sleep -Milliseconds 500
    Sh "input text $Pkg" | Out-Null
    Sh 'input keyevent 111' | Out-Null   # ESC: oculta el teclado
    Start-Sleep -Seconds 1
    $nodes = Get-Nodes
    if (-not ($nodes | Where-Object { $_.text -eq $Pkg })) { throw "$Pkg no aparece en la lista de apps con launcher" }
    # El interruptor de la fila cuyo texto es Habilitar/Habilitada (no el de exportar al cerrar ni otra tarjeta).
    function B([string]$bounds) { if ($bounds -match '\[(\d+),(\d+)\]\[(\d+),(\d+)\]') { return @([int]$Matches[1], [int]$Matches[2], [int]$Matches[3], [int]$Matches[4]) }; return $null }
    $label = $nodes | Where-Object { $_.text -match '^Habilitad[ao]$|^Habilitar$' } | Select-Object -First 1
    if (-not $label) { throw 'no se encontro la fila Habilitar' }
    $lb = B $label.bounds
    $sw = $nodes | Where-Object { $_.checkable -eq 'true' -and $_.'resource-id' -eq '' } | Where-Object {
        $b = B $_.bounds; $b -and $b[1] -lt $lb[3] -and $b[3] -gt $lb[1] -and $b[0] -ge $lb[0]   # misma fila (solapa en vertical), a la derecha del texto
    } | Select-Object -First 1
    if (-not $sw) { throw 'no se encontro el interruptor Habilitar' }
    if ($sw.checked -ne 'true') { Tap-Node $sw; Start-Sleep -Seconds 1 }
    $ok = $false
    for ($i = 0; $i -lt 10 -and -not $ok; $i++) {
        $ok = ((Sh "su 0 cat /data/data/$insp/files/enabled-apps.txt") -split "`r?`n" -contains $Pkg)
        if (-not $ok) { Start-Sleep -Milliseconds 500 }
    }
    $res["$Pkg habilitada (enabled-apps.txt)"] = $ok
} catch { $res["$Pkg habilitada (enabled-apps.txt)"] = $false; Write-Host $_ }

try {
    # Despues de 'am force-stop' del Inspector: forzar la parada quita su servicio de accesibilidad.
    $cur = (Sh 'settings get secure enabled_accessibility_services').Trim()
    $list = @($cur -split ':' | Where-Object { $_ -and $_ -ne 'null' -and $_ -ne $a11y })
    $list += $a11y
    Sh ("settings put secure enabled_accessibility_services " + ($list -join ':')) | Out-Null
    Sh 'settings put secure accessibility_enabled 1' | Out-Null
    $res['Servicio de accesibilidad ForegroundWatcher'] = ((Sh 'settings get secure enabled_accessibility_services') -match [regex]::Escape($a11y))
    Sh 'input keyevent 3' | Out-Null   # HOME + volver: onResume refresca los avisos de permisos
    Start-Sleep -Seconds 1
    Sh "am start -W -n $insp/.MainActivity" | Out-Null
    Start-Sleep -Seconds 2
} catch { $res['Servicio de accesibilidad ForegroundWatcher'] = $false; Write-Host $_ }

try {
    $st = (Get-Nodes | Where-Object { $_.text -match 'inspectord' } | Select-Object -First 1).text
    Write-Host "Pantalla Apps: $st"
    $res['Pantalla Apps: inspectord responde'] = ($st -match 'responde \(root listo\)')
    $warn = @(Get-Nodes | Where-Object { $_.text -match '^Falta|^Activa el servicio' })
    $res['Pantalla Apps: sin avisos de permisos'] = ($warn.Count -eq 0)
} catch { $res['Pantalla Apps: inspectord responde'] = $false; Write-Host $_ }

Write-Host "`n===== RESUMEN Tarea 9 ($Pkg) ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
Write-Host @"

Siguiente, en el emulador ($Serial):
  1. En el Inspector (pantalla Apps), en la tarjeta de $Pkg deja marcada "capturar desde el arranque"
     y toca "Lanzar con inspector". En modo wrap el arranque tarda ~30 s.
  2. Cuando $Pkg este en primer plano aparece la burbuja (punto rojo = capturando). Tocala: el panel
     Traza muestra Pipeline.run("hola") y siguientes. Desliza hacia arriba para dejar de seguir; "Seguir" vuelve.
  3. "Pausar" detiene la captura (el contador deja de crecer); "Grabar" la reanuda.
  4. Mantener pulsada una fila -> "Silenciar <paquete>": sus filas dejan de llegar.
  5. Abre otra app no habilitada (p. ej. Chrome): la burbuja desaparece.
"@
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
