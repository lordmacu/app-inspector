# Ejecuta InspectorCtl como root en el dispositivo: tools\ctl.ps1 launch <pkg> [--trace] | dump <pid> <seg> [...]
# Memoria: captures <pkg> [--text t [--before id] | --after id] pagina con el `next` de la respuesta (con texto: --before; sin texto: --after).
# Serie del dispositivo: $env:ANDROID_SERIAL; sin ella, el único conectado (con varios, error con la lista).
# `snapshot <pkg> --png <archivo-en-la-PC>`: ctl deja la imagen en un temporal privado del dispositivo; aquí se baja y se borra.
# -OutFile con alias 'out': sin él, PowerShell tomaría `--out` por una abreviatura ambigua de -OutVariable/-OutBuffer.
[CmdletBinding(PositionalBinding = $false)]
param([Alias('out')][string]$OutFile, [Parameter(ValueFromRemainingArguments = $true)][string[]]$CtlArgs)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\device.ps1"
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$serial = Resolve-DeviceSerial $null

# El aviso va por la PC (no por stderr del dispositivo, que PowerShell trata como error y ensucia el JSON).
if ($CtlArgs.Count -ge 1 -and $CtlArgs[0] -eq 'alloc') { Write-Host 'Aviso: mientras se graban asignaciones la app va unas 3× más lenta (máx. 60 s).' }

$pcPng = $null
if ($CtlArgs.Count -ge 1 -and $CtlArgs[0] -eq 'snapshot') {
    $i = [array]::IndexOf($CtlArgs, '--png')
    if ($i -ge 0) {
        if ($i + 1 -ge $CtlArgs.Count) { Write-Host 'falta la ruta de --png'; exit 2 }
        $pcPng = $CtlArgs[$i + 1]
        $CtlArgs = @($CtlArgs | Select-Object -First ($i + 1)) + @($CtlArgs | Select-Object -Skip ($i + 2))
    }
}
# `pcap|pdump ... --out <archivo-en-la-PC>`: el servidor deja el archivo en el dispositivo ({devicePath,...}); aquí se baja (sin borrarlo allá).
$pcOut = $null
if ($CtlArgs.Count -ge 1 -and $CtlArgs[0] -in 'pcap', 'pdump') { $pcOut = $OutFile }
elseif ($OutFile) { Write-Host '--out solo existe en pcap y pdump'; exit 2 }
# Memoria: el texto libre (patrón de heap-text, --sig y --text de capture/captures) viaja codificado %XX (UTF-8) por el socket,
# porque la línea se parte por espacios y admite pocos caracteres; el servidor lo decodifica.  El resto de argumentos va tal cual.
function ConvertTo-PctText([string]$t) {
    -join ([Text.Encoding]::UTF8.GetBytes($t) | ForEach-Object { if (($_ -ge 48 -and $_ -le 57) -or ($_ -ge 65 -and $_ -le 90) -or ($_ -ge 97 -and $_ -le 122) -or $_ -eq 46 -or $_ -eq 45 -or $_ -eq 95) { [string][char]$_ } else { '%{0:X2}' -f $_ } })
}
if ($CtlArgs.Count -ge 2 -and $CtlArgs[0] -eq 'heap-text') {
    if ($CtlArgs.Count -lt 3 -or [string]::IsNullOrWhiteSpace($CtlArgs[2])) { Write-Host 'Escribe qué buscar'; exit 2 }
    if ($CtlArgs[2].Length -gt 128) { Write-Host 'Texto demasiado largo (máx. 128)'; exit 2 }
    $CtlArgs[2] = ConvertTo-PctText $CtlArgs[2]
}
if ($CtlArgs.Count -ge 4 -and $CtlArgs[0] -eq 'find-value') {
    if ([string]::IsNullOrWhiteSpace($CtlArgs[3])) { Write-Host 'Escribe qué buscar'; exit 2 }
    if ($CtlArgs[3].Length -gt 128) { Write-Host 'Texto demasiado largo (máx. 128)'; exit 2 }
    $CtlArgs[3] = ConvertTo-PctText $CtlArgs[3]
}
# Clases de arreglo ([I, [Ljava/lang/String;): '[' y ';' no pasan al sh interno (glob y separador de comandos), así que van %XX; el servidor las decodifica.
if ($CtlArgs.Count -ge 3 -and $CtlArgs[0] -in 'heap', 'statics', 'object' -and $CtlArgs[2] -match '[\[;]') {
    $at = $CtlArgs[2].LastIndexOf('@')
    if ($at -ge 0) { $CtlArgs[2] = (ConvertTo-PctText $CtlArgs[2].Substring(0, $at)) + $CtlArgs[2].Substring($at) }
    else { $CtlArgs[2] = ConvertTo-PctText $CtlArgs[2] }
}
if ($CtlArgs.Count -ge 1 -and $CtlArgs[0] -in 'capture', 'captures') {
    for ($i = 2; $i -lt $CtlArgs.Count - 1; $i++) { if ($CtlArgs[$i] -in '--sig', '--text') { $CtlArgs[$i + 1] = ConvertTo-PctText $CtlArgs[$i + 1]; $i++ } }
}
# net-capture-rule <pkg> <patrón>|list|clear [patrón]: el patrón de URL (con /, :, *) viaja %XX; el servidor lo decodifica.
if ($CtlArgs.Count -ge 3 -and $CtlArgs[0] -eq 'net-capture-rule') {
    if ($CtlArgs[2] -cnotin @('list', 'clear')) { $CtlArgs[2] = ConvertTo-PctText $CtlArgs[2] }
    elseif ($CtlArgs[2] -eq 'clear' -and $CtlArgs.Count -ge 4) { $CtlArgs[3] = ConvertTo-PctText $CtlArgs[3] }
}
# Textos libres que el servidor decodifica %XX: native-find --text (el patrón), ui-input --text, trace --match/--match-re, state-search <texto>
# y los ids/--sig/--class de state*.  Siempre se codifica (un %XX ya escrito se tomaría por literal: '%' -> %25), igual que heap-text/find-value.
if ($CtlArgs.Count -ge 3 -and $CtlArgs[0] -eq 'native-find' -and @($CtlArgs | Select-Object -Skip 3) -contains '--text') { $CtlArgs[2] = ConvertTo-PctText $CtlArgs[2] }
$pctOpts = switch ($CtlArgs[0]) { 'ui-input' { '--text' } 'trace' { '--match', '--match-re' } 'state' { '--sig', '--class' } default { @() } }
for ($i = 2; $i -lt $CtlArgs.Count - 1; $i++) { if ($CtlArgs[$i] -in $pctOpts) { $CtlArgs[$i + 1] = ConvertTo-PctText $CtlArgs[$i + 1]; $i++ } }
# Solo lectura del data dir: la ruta de read-file, la de la base y el SQL de sqlite viajan %XX (el servidor los decodifica).
if ($CtlArgs.Count -ge 3 -and $CtlArgs[0] -in 'read-file', 'sqlite') { $CtlArgs[2] = ConvertTo-PctText $CtlArgs[2] }
if ($CtlArgs.Count -ge 4 -and $CtlArgs[0] -eq 'sqlite') { $CtlArgs[3] = ConvertTo-PctText $CtlArgs[3] }
if ($CtlArgs.Count -ge 4 -and $CtlArgs[0] -eq 'state-search') { $CtlArgs[3] = ConvertTo-PctText $CtlArgs[3] }
if ($CtlArgs.Count -ge 4 -and $CtlArgs[0] -eq 'state-history') { $CtlArgs[3] = ConvertTo-PctText $CtlArgs[3] }
if ($CtlArgs.Count -ge 4 -and $CtlArgs[0] -eq 'state' -and $CtlArgs[2] -in 'watch', 'unwatch') { $CtlArgs[3] = ConvertTo-PctText $CtlArgs[3] }
# API (fase 9): `get <pkg> <objetivo>` y `call <pkg> <Clase.metodo> <args JSON> [--on ..] [--sig ..]`: los argumentos con caracteres que el sh interno
# no admite ([ ] " # espacios...) viajan %XX; InspectorCtl los decodifica y los cita para el socket.
if ($CtlArgs.Count -ge 3 -and $CtlArgs[0] -eq 'get') { $CtlArgs[2] = ConvertTo-PctText $CtlArgs[2] }
if ($CtlArgs.Count -ge 3 -and $CtlArgs[0] -eq 'call') {
    if ($CtlArgs.Count -ge 4 -and -not $CtlArgs[3].StartsWith('--')) { $CtlArgs[3] = ConvertTo-PctText $CtlArgs[3] }
    for ($i = 3; $i -lt $CtlArgs.Count - 1; $i++) { if ($CtlArgs[$i] -in '--on', '--sig') { $CtlArgs[$i + 1] = ConvertTo-PctText $CtlArgs[$i + 1]; $i++ } }
}
# native-hook set ... --dump x0+0xc10->+0:256 (o x2=>+12:16): "->" sería una redirección y "=" ensucia el sh; el valor viaja %XX y InspectorCtl lo decodifica.
if ($CtlArgs.Count -ge 1 -and $CtlArgs[0] -eq 'native-hook') {
    for ($i = 0; $i -lt $CtlArgs.Count - 1; $i++) { if ($CtlArgs[$i] -eq '--dump') { $CtlArgs[$i + 1] = ConvertTo-PctText $CtlArgs[$i + 1]; $i++ } }
}
# '[' y ']' permitidos para el retorno JNI de `classes --returns` (p. ej. [B, [I); un '[' sin cerrar queda literal en el sh interno.
# shortcut: un retorno de objeto con ';' (Ljava/lang/String;) rompe el sh de este CLI humano; usar la ruta MCP para esos. Ampliar con %XX si hace falta.
foreach ($a in $CtlArgs) { if ($a -notmatch '^[A-Za-z0-9_.:/=,@%+$\[\]-]+$') { Write-Host "argumento no permitido: $a"; exit 2 } }
# '$' (p. ej. a.b$C.m en --method) se escapa para que el sh interno no lo expanda; el sh externo lo lee entre comillas simples.
$inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + (($CtlArgs | ForEach-Object { $_.Replace('$', '\$') }) -join ' ')
# avd: idéntico a antes (su 0 sh -c). magisk (teléfono físico): como script temporal para esquivar el quoting de su -c.
if (-not $pcPng -and -not $pcOut) {
    Invoke-RootScript $serial $inner 'inspector-ctl.sh'
    exit $LASTEXITCODE
}
$out = @(Invoke-RootScript $serial $inner 'inspector-ctl.sh')
$code = $LASTEXITCODE
if ($pcOut) {
    $out
    $m = [regex]::Match(($out -join "`n"), '"devicePath":"(/[A-Za-z0-9_./-]+)"')
    if ($code -eq 0 -and $m.Success) {
        $full = [IO.Path]::GetFullPath($pcOut)
        # El daemon deja el archivo legible por todos: adb pull (como el MCP), sin pasar por `su -c` (que en MIUI maltrata las comillas).
        & $adb -s $serial pull $m.Groups[1].Value $full | Out-Null
        $code = $LASTEXITCODE
        if ($code -eq 0) { Write-Host "archivo -> $full ($((Get-Item $full).Length) bytes)" }
    } elseif ($code -eq 0) { Write-Host 'el servidor no devolvió devicePath: nada que bajar'; $code = 1 }
    exit $code
}
$devRe = '^png (/data/local/tmp/inspector-shot-[0-9a-f-]+\.png)$'
$out | Where-Object { $_ -notmatch $devRe }
$dev = @($out | Where-Object { $_ -match $devRe } | ForEach-Object { $Matches[1] })[0]
if ($code -eq 0 -and $dev) {
    $full = [IO.Path]::GetFullPath($pcPng)
    # exec-out es binario-seguro solo si no pasa por la tubería de PowerShell: se redirige con cmd.
    cmd /c "`"$adb`" -s $serial exec-out $(Get-RootCommand (Get-DeviceProfile $serial) "cat $dev") > `"$full`""
    $code = $LASTEXITCODE
    if ($code -eq 0) { Write-Host "png -> $full ($((Get-Item $full).Length) bytes)" }
}
if ($dev) { Invoke-Root $serial "rm -f $dev" | Out-Null }
exit $code
