# Ejecuta InspectorCtl como root en el dispositivo: tools\ctl.ps1 launch <pkg> [--trace] | dump <pid> <seg> [...]
# Serie del dispositivo: $env:ANDROID_SERIAL (por defecto emulator-5556).
# `snapshot <pkg> --png <archivo-en-la-PC>`: ctl deja la imagen en un temporal privado del dispositivo; aquí se baja y se borra.
param([Parameter(ValueFromRemainingArguments = $true)][string[]]$CtlArgs)
$ErrorActionPreference = 'Stop'
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$serial = if ($env:ANDROID_SERIAL) { $env:ANDROID_SERIAL } else { 'emulator-5556' }

$pcPng = $null
if ($CtlArgs.Count -ge 1 -and $CtlArgs[0] -eq 'snapshot') {
    $i = [array]::IndexOf($CtlArgs, '--png')
    if ($i -ge 0) {
        if ($i + 1 -ge $CtlArgs.Count) { Write-Host 'falta la ruta de --png'; exit 2 }
        $pcPng = $CtlArgs[$i + 1]
        $CtlArgs = @($CtlArgs | Select-Object -First ($i + 1)) + @($CtlArgs | Select-Object -Skip ($i + 2))
    }
}
foreach ($a in $CtlArgs) { if ($a -notmatch '^[A-Za-z0-9_.:/=,%+$-]+$') { Write-Host "argumento no permitido: $a"; exit 2 } }
# '$' (p. ej. a.b$C.m en --method) se escapa para que el sh interno no lo expanda; el sh externo lo lee entre comillas simples.
$inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + (($CtlArgs | ForEach-Object { $_.Replace('$', '\$') }) -join ' ')
if (-not $pcPng) {
    & $adb -s $serial shell "su 0 sh -c '$inner'"
    exit $LASTEXITCODE
}
$out = @(& $adb -s $serial shell "su 0 sh -c '$inner'")
$code = $LASTEXITCODE
$devRe = '^png (/data/local/tmp/inspector-shot-[0-9a-f-]+\.png)$'
$out | Where-Object { $_ -notmatch $devRe }
$dev = @($out | Where-Object { $_ -match $devRe } | ForEach-Object { $Matches[1] })[0]
if ($code -eq 0 -and $dev) {
    $full = [IO.Path]::GetFullPath($pcPng)
    # exec-out es binario-seguro solo si no pasa por la tubería de PowerShell: se redirige con cmd.
    cmd /c "`"$adb`" -s $serial exec-out su 0 cat $dev > `"$full`""
    $code = $LASTEXITCODE
    if ($code -eq 0) { Write-Host "png -> $full ($((Get-Item $full).Length) bytes)" }
}
if ($dev) { & $adb -s $serial shell "su 0 rm -f $dev" | Out-Null }
exit $code
