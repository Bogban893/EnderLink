param(
    [Parameter(Mandatory = $true)][string]$Address,
    [int]$Port = 25571,
    [string]$Prefix = '100.120.0.0/24',
    [string]$Adapter = 'EnderLinkTest'
)
$ErrorActionPreference = 'Stop'
$exe = Join-Path $PSScriptRoot 'enderlink-network.exe'
if (-not (Test-Path -LiteralPath $exe)) { throw 'Use the script from the built Windows package.' }
$rulePrefix = 'EnderLink-Probe-' + [guid]::NewGuid().ToString()
try {
    foreach ($protocol in @('TCP', 'UDP')) {
        New-NetFirewallRule -Name ($rulePrefix + '-' + $protocol) -DisplayName 'EnderLink prototype probe' `
            -Direction Inbound -Action Allow -Program $exe -Protocol $protocol -LocalPort $Port `
            -RemoteAddress $Prefix -InterfaceAlias $Adapter -Profile Any | Out-Null
    }
    & $exe probe-server --bind ('{0}:{1}' -f $Address, $Port)
    $result = $LASTEXITCODE
} finally {
    Get-NetFirewallRule -Name ($rulePrefix + '-*') -ErrorAction SilentlyContinue | Remove-NetFirewallRule
}
exit $result
