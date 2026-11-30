param([string]$Config = (Join-Path $PSScriptRoot 'config.json'))
$ErrorActionPreference = 'Stop'
$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$principal = New-Object Security.Principal.WindowsPrincipal($identity)
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    throw 'Run this prototype helper in an Administrator PowerShell. Keep Desktop running normally.'
}
$exe = Join-Path $PSScriptRoot 'enderlink-network.exe'
if (-not (Test-Path -LiteralPath $exe)) { throw 'Use the script from the built Windows package.' }
$resolved = (Resolve-Path -LiteralPath $Config).Path
& $exe run --config $resolved
exit $LASTEXITCODE
