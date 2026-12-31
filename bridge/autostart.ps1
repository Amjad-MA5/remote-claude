# Runs the bridge without a window whenever you are signed in to Windows. Used by autostart-on.cmd and autostart-off.cmd.
param([Parameter(Mandatory)][ValidateSet('on', 'off')][string]$Turn, [int]$Port = 8765)
$ErrorActionPreference = 'Stop'
$name = if ($Port -eq 8765) { 'Tether bridge' } else { "Tether bridge $Port" }

function Get-Listener { Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1 }
function Wait-Until([scriptblock]$Check, [int]$Seconds) {
    foreach ($i in 1..($Seconds * 2)) { if (& $Check) { return $true }; Start-Sleep -Milliseconds 500 }
    return $false
}

if ($Turn -eq 'off') {
    $task = Get-ScheduledTask -TaskName $name -ErrorAction SilentlyContinue
    if ($task) {
        Stop-ScheduledTask -TaskName $name
        Unregister-ScheduledTask -TaskName $name -Confirm:$false
    }
    # Stopping the task ends only the hidden console, not the bridge inside it.
    $hidden = @(Get-CimInstance Win32_Process -Filter "Name='node.exe'" | Where-Object CommandLine -match "src/index\.ts --background --port $Port\b")
    $hidden | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
    if (-not $task -and -not $hidden) { 'It was not set to start by itself.'; exit 0 }
    if (Wait-Until { -not (Get-Listener) } 10) { 'Off. The bridge has stopped and will not start by itself.'; exit 0 }
    "The hidden bridge is off. Something else still runs on port $Port, probably the bridge in a window."; exit 0
}

$inWindow = -not (Get-ScheduledTask -TaskName $name -ErrorAction SilentlyContinue) -and (Get-Listener)
$node = (Get-Command node.exe).Source
if (-not (Test-Path "$PSScriptRoot\node_modules")) { Push-Location $PSScriptRoot; npm install; Pop-Location }

$me = [Security.Principal.WindowsIdentity]::GetCurrent().Name
# conhost --headless gives the bridge a console without showing it.
$action = New-ScheduledTaskAction -Execute "$env:SystemRoot\System32\conhost.exe" -Argument "--headless `"$node`" src/index.ts --background --port $Port" -WorkingDirectory $PSScriptRoot
$triggers = @(
    New-ScheduledTaskTrigger -AtLogOn -User $me
    # Tried again every two minutes, which does nothing while it runs and brings it back if it stopped.
    New-ScheduledTaskTrigger -Once -At (Get-Date) -RepetitionInterval (New-TimeSpan -Minutes 2)
)
$settings = New-ScheduledTaskSettingsSet -MultipleInstances IgnoreNew -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit ([TimeSpan]::Zero) -Priority 4
$principal = New-ScheduledTaskPrincipal -UserId $me -LogonType Interactive -RunLevel Limited
Register-ScheduledTask -TaskName $name -Action $action -Trigger $triggers -Settings $settings -Principal $principal -Description 'Lets the Tether app reach Claude Code on this computer.' -Force | Out-Null
if ($inWindow) {
    'On, from the next time you sign in. The bridge is open in a window now; close it and the hidden one takes over in about two minutes.'; exit 0
}
Start-ScheduledTask -TaskName $name

if (Wait-Until { Get-Listener } 20) { 'On. The bridge is running without a window and starts when you sign in.'; exit 0 }
"The bridge did not start. See $HOME\.tether\bridge.log"; exit 1
