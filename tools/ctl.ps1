# Ejecuta InspectorCtl como root en el dispositivo: tools\ctl.ps1 launch <pkg> [--trace] | dump <pid> <seg> [...]
# Serie del dispositivo: $env:ANDROID_SERIAL (por defecto emulator-5556).
param([Parameter(ValueFromRemainingArguments = $true)][string[]]$CtlArgs)
$ErrorActionPreference = 'Stop'
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$serial = if ($env:ANDROID_SERIAL) { $env:ANDROID_SERIAL } else { 'emulator-5556' }

foreach ($a in $CtlArgs) { if ($a -notmatch '^[A-Za-z0-9_.:/=,%+-]+$') { Write-Host "argumento no permitido: $a"; exit 2 } }
$inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + ($CtlArgs -join ' ')
& $adb -s $serial shell "su 0 sh -c '$inner'"
exit $LASTEXITCODE
