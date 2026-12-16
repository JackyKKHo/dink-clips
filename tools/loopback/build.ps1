# Builds dink-loopback.exe with the C# compiler that ships with Windows (.NET Framework 4) and copies it
# into the plugin's resources. Run after changing Loopback.cs.
$ErrorActionPreference = 'Stop'
$csc = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$out = Join-Path $here '..\..\src\main\resources\dinkplugin\clip\dink-loopback.exe'
New-Item -ItemType Directory -Force (Split-Path $out) | Out-Null
& $csc /nologo /optimize+ /platform:x64 /target:exe "/out:$out" (Join-Path $here 'Loopback.cs')
if ($LASTEXITCODE -ne 0) { throw "csc failed" }
Get-Item $out | Select-Object Name, Length
