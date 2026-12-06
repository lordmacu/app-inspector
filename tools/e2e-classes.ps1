# E2E Task A5: inspector_classes de punta a punta (ctl -> app Inspector -> agente JVMTI) con la fixture ofuscada.
#  Escenario `estado-retorno` carga `Repo` (ofuscado, metodo byte[] `leerBytes(i):(I)[B`) y la `MainActivity` (nombre conservado).
#  (1) classes --returns [B --in-app -> lista una clase de la app con un metodo que devuelve byte[] (el Repo ofuscado: sig (I)[B).
#  (2) classes --implements android.view.KeyEvent$Callback --in-app -> nombra la MainActivity real (Activity implementa esa interfaz).
#  (2b) classes --assignable-to android.app.Activity --in-app -> nombra la MainActivity (por superclase del framework).
#  (2c) la misma consulta sin --in-app, paginada con --from scannedTo: nunca lista Landroid/app/Activity; (se excluye a si misma).
#  (3) --in-app recorta: --returns [B sin --in-app tiene total mayor (incluye el framework).
# Uso: tools\e2e-classes.ps1 [-Serial <serie>] [-Build] [-KeepDevice] [-NoPrepare]
#   sin -Serial presta el emulador con emu.ps1; en el Redmi (SERIAL) usar -Serial SERIAL -NoPrepare (nunca pm clear).
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice, [switch]$NoPrepare)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$insp = 'com.lordmacu.inspector'
$pkg = 'com.lordmacu.fixture'
$owner = "e2e-classes-$PID"
$res = [ordered]@{}
$leased = $false
$a11yPrev = $null
$script:Serial = $Serial

function Sh([string]$cmd) { return ((& $adb -s $script:Serial shell $cmd) -join "`n") }
function Ctl([string[]]$parts) { return ((& "$PSScriptRoot\ctl.ps1" @parts) -join "`n") }
function Show([string]$label, [string]$out) { Write-Host ("ctl $label -> " + $out.Substring(0, [Math]::Min(900, $out.Length))); return $out }
function Json([string]$s) { try { $s | ConvertFrom-Json } catch { $null } }
function WaitLog([string]$pattern, [int]$secs) {
    $end = (Get-Date).AddSeconds($secs)
    while ((Get-Date) -lt $end) {
        if ((((& $adb -s $script:Serial logcat -d -s fixture:I) -join "`n")) -match $pattern) { return $true }
        Start-Sleep -Milliseconds 500
    }
    return $false
}
function WaitA11y([int]$secs = 40) {
    for ($t = 0; $t -lt $secs; $t++) { if ((Ctl @('ui', $insp)) -match '"nodes"') { return $true }; Start-Sleep -Seconds 1 }
    return $false
}
# Todos los metodos (de todas las clases) cuya firma JNI case un patron regex.
function MethodSigs($j) { return @($j.classes | ForEach-Object { $_.methods } | ForEach-Object { $_.sig }) }
# En fisico (release) la sesion tarda en quedar viva ("grabando"); se reintenta la consulta hasta que responde JSON (no 'err ... grabando').
function CtlJsonWait([string[]]$parts, [int]$secs = 45) {
    for ($t = 0; $t -lt $secs; $t++) {
        $o = Ctl $parts
        if ($o -match '^\s*\{') { return $o }
        Start-Sleep -Seconds 1
    }
    return (Ctl $parts)
}

try {
    if (-not $Serial) {
        $leased = $true
        $o = @(& "$PSScriptRoot\emu.ps1" up -Owner $owner)
        $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
        if (-not $Serial) { throw 'emu.ps1 up no devolvio un serial' }
        $script:Serial = $Serial
    }
    $env:ANDROID_SERIAL = $Serial
    Write-Host "Dispositivo: $Serial"
    $a11yPrev = (Sh 'settings get secure enabled_accessibility_services').Trim()
    if ($Build) {
        & "$root\gradlew.bat" -p $root :app:assembleDebug :fixture:assembleRelease --console=plain | Out-Null
        $res['Compilar'] = ($LASTEXITCODE -eq 0)
    }
    & $adb -s $Serial install -r "$root\fixture\build\outputs\apk\release\fixture-release.apk" | Out-Null
    $res['Instalar la fixture'] = ($LASTEXITCODE -eq 0)
    if (-not $NoPrepare) {
        Sh "am force-stop $insp" | Out-Null
        Sh "pm clear $insp" | Out-Null
        & "$PSScriptRoot\demo-tarea9.ps1" -Pkg $pkg -Serial $Serial -NoBuild | Out-Host
        $res['Preparar el Inspector (permisos, daemon, accesibilidad)'] = ($LASTEXITCODE -eq 0)
    }
    Sh "am start -W -n $insp/.MainActivity" | Out-Null
    $res['Servicio de accesibilidad atiende consultas'] = (WaitA11y 40)

    # Lanzar la fixture y correr el escenario que carga Repo (byte[]) + MainActivity.
    Sh "am force-stop $pkg" | Out-Null
    $r = Show 'app-launch' (Ctl @('app-launch', $pkg))
    $res['app-launch'] = ($r -match '"started":true')
    & $adb -s $script:Serial logcat -c | Out-Null
    Sh "am start -f 0x10008000 -n $pkg/.MainActivity --es scenario estado-retorno --ei n 20" | Out-Null
    $res['escenario estado-retorno (carga Repo + MainActivity)'] = (WaitLog 'estado retorno listo' 120)

    # (1) --returns [B --in-app: alguna clase de la app con un metodo que devuelve byte[] (Repo.leerBytes = (I)[B, aunque el nombre este ofuscado).
    $jr = Json (Show 'classes --returns [B --in-app' (CtlJsonWait @('classes', $pkg, '--returns', '[B', '--in-app')))
    $res['(1) --returns [B --in-app: total >= 1 y hay un metodo (I)[B'] = ($null -ne $jr -and [int]$jr.total -ge 1 -and (@(MethodSigs $jr) -contains '(I)[B'))

    # (2) --implements android.view.KeyEvent$Callback --in-app: nombra la MainActivity real (nombre conservado por R8).
    $ji = Json (Show 'classes --implements KeyEvent$Callback --in-app' (CtlJsonWait @('classes', $pkg, '--implements', 'android.view.KeyEvent$Callback', '--in-app')))
    $res['(2) --implements KeyEvent$Callback --in-app nombra MainActivity'] = ($null -ne $ji -and (@($ji.classes.class) -contains "Lcom/lordmacu/fixture/MainActivity;"))

    # (2b) --assignable-to android.app.Activity --in-app: por superclase (no interfaz), nombra la MainActivity (Activity es del framework: --in-app la filtra, asi que no se afirma su exclusion; la fixture no tiene base propia con subclase propia).
    $ja = Json (Show 'classes --assignable-to android.app.Activity --in-app' (CtlJsonWait @('classes', $pkg, '--assignable-to', 'android.app.Activity', '--in-app')))
    $res['(2b) --assignable-to android.app.Activity --in-app nombra MainActivity'] = ($null -ne $ja -and (@($ja.classes.class) -contains "Lcom/lordmacu/fixture/MainActivity;"))

    # (2c) Sin --in-app, paginado hasta truncated=false: la propia Activity nunca aparece (se excluye a si misma) y si hay subclases.
    $seen = New-Object System.Collections.Generic.List[string]; $from = 0; $okEnd = $false
    for ($pg = 0; $pg -lt 30; $pg++) {
        $argsA = @('classes', $pkg, '--assignable-to', 'android.app.Activity', '--max', '200')
        if ($from -gt 0) { $argsA += @('--from', "$from") }
        $jp = Json (Show "classes --assignable-to android.app.Activity (pagina $($pg + 1))" (CtlJsonWait $argsA))
        if ($null -eq $jp) { break }
        foreach ($c in @($jp.classes | ForEach-Object { $_.class } | Where-Object { $_ })) { $seen.Add($c) }
        if (-not $jp.truncated) { $okEnd = $true; break }
        $from = [int]$jp.scannedTo
    }
    $res['(2c) --assignable-to sin --in-app (paginado): termina, hay subclases y excluye Landroid/app/Activity;'] = ($okEnd -and $seen.Count -gt 0 -and -not $seen.Contains('Landroid/app/Activity;'))

    # (3) --in-app recorta de verdad: sin el, el total es mayor (incluye clases del framework que devuelven byte[]).
    $jall = Json (Show 'classes --returns [B (sin --in-app)' (CtlJsonWait @('classes', $pkg, '--returns', '[B')))
    $res['(3) --in-app recorta: total sin --in-app > total con --in-app'] = ($null -ne $jall -and [int]$jall.total -gt [int]$jr.total)

    # (4) Paginacion: consulta ancha con --max chico -> truncada; --from <scannedTo> trae la pagina siguiente, NO vacia y disjunta de la 1a.
    $p1 = Json (Show 'classes --returns [B --max 50 (pagina 1)' (CtlJsonWait @('classes', $pkg, '--returns', '[B', '--max', '50')))
    $ok4 = $false
    if ($null -ne $p1 -and $p1.truncated -and @($p1.classes).Count -gt 0) {
        $p2 = Json (Show "classes --returns [B --max 50 --from $($p1.scannedTo) (pagina 2)" (CtlJsonWait @('classes', $pkg, '--returns', '[B', '--max', '50', '--from', "$($p1.scannedTo)")))
        # ForEach+Where {$_} evita el falso positivo de @($null) (Count 1) cuando classes viene vacio.
        $names1 = @($p1.classes | ForEach-Object { $_.class } | Where-Object { $_ })
        $names2 = @($p2.classes | ForEach-Object { $_.class } | Where-Object { $_ })
        $overlap = @($names2 | Where-Object { $names1 -contains $_ })
        $ok4 = ($names2.Count -gt 0 -and $overlap.Count -eq 0)
    }
    $res['(4) paginacion: --from scannedTo trae pagina 2 no vacia y disjunta'] = $ok4

    # (6) Sonda (va ANTES de (5): cualquier --annotated lee las anotaciones de TODAS las clases de la app, case o no): una anotacion con valor enum (@Marca(Modo.A)); ART inicializa el enum al leerla? Se informa, no se afirma.
    $clinitAntes = (((& $adb -s $script:Serial logcat -d -s fixture:I) -join "`n") -match 'Modo clinit')
    $jm = Json (Show 'classes --annotated Marca --in-app' (CtlJsonWait @('classes', $pkg, '--annotated', 'Marca', '--in-app')))
    $clinitDespues = (((& $adb -s $script:Serial logcat -d -s fixture:I) -join "`n") -match 'Modo clinit')
    $res['(6) --annotated Marca: encuentra Marcada (anotacion con enum)'] = (@($jm.classes | Where-Object { $_.class -eq 'Lcom/lordmacu/fixture/api/Marcada;' }).Count -eq 1)
    Write-Host "RESULTADO sonda enum: <clinit> del enum antes del scan = $clinitAntes; despues = $clinitDespues (true = la lectura de la anotacion inicializo codigo de la app)"

    # (5) --annotated Firma --in-app: la fixture (api/Firmada.kt) lleva @Firma("X-Sign") en clase, campo, metodo y parametro.
    $jn = Json (Show 'classes --annotated Firma --in-app' (CtlJsonWait @('classes', $pkg, '--annotated', 'Firma', '--in-app')))
    $fc = @($jn.classes | Where-Object { $_.class -eq 'Lcom/lordmacu/fixture/api/Firmada;' })
    $kinds = @($fc.annotations | ForEach-Object { $_.kind }) | Sort-Object
    $res['(5) --annotated Firma: salen las 4 (class, field, method, parameter) con el valor X-Sign'] = ($fc.Count -eq 1 -and ($kinds -join ',') -eq 'class,field,method,parameter' -and @($fc.annotations | Where-Object { $_.text -notmatch 'X-Sign' }).Count -eq 0)
    $res['(5b) --annotated Firma: methods trae firmar(String) para usarlo en capture'] = ($fc.Count -eq 1 -and @($fc.methods | Where-Object { $_.name -eq 'firmar' }).Count -eq 1)
    $jk = Json (Show 'classes --annotated . --in-app (cualquier anotacion; busca @Keep; ctl.ps1 no deja pasar *)' (CtlJsonWait @('classes', $pkg, '--annotated', '.', '--in-app', '--max', '500')))
    $keepSeen = @($jk.classes | ForEach-Object { $_.annotations } | Where-Object { $_.text -match 'androidx.annotation.Keep' }).Count
    Write-Host "RESULTADO @Keep (retencion CLASS) por reflexion en release: apariciones = $keepSeen (esperado 0)"
    Write-Host ("RESULTADO anotaciones de la fixture con '.': " + (@($jk.classes | ForEach-Object { $_.annotations }).Count) + " en " + @($jk.classes).Count + " clases")
    $sinInApp = Ctl @('classes', $pkg, '--annotated', 'Firma')
    $res['(5c) --annotated sin --in-app: error de uso'] = ($sinInApp -match 'in-app')

}
catch { Write-Host "ERROR: $_"; $res['Sin errores del script'] = $false }
finally {
    try {
        if ($null -ne $a11yPrev) {
            if ($a11yPrev -and $a11yPrev -ne 'null') { Sh "settings put secure enabled_accessibility_services '$a11yPrev'" | Out-Null }
            else { Sh 'settings delete secure enabled_accessibility_services' | Out-Null }
        }
    } catch { }
    if ($leased -and -not $KeepDevice) { try { & "$PSScriptRoot\emu.ps1" down -Owner $owner | Out-Host } catch { Write-Host "emu.ps1 down fallo: $_" } }
}

Write-Host "`n===== RESUMEN e2e classes ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Count -eq 0 -or ($res.Values -contains $false)) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
