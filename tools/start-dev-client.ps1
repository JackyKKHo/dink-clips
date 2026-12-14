# One-click RuneLite dev client with Dink clips.
#
# Builds the plugin + RuneLite into one jar, copies it to its own folder, and starts it.
# The client runs from that copy, never from the project's build folder, so rebuilding or
# testing the plugin can't affect a client you're playing on. Each launch gets its own copy
# (a running client keeps its file locked); old copies are cleaned up when no longer in use.
#
# Started by the "RuneLite dev (Dink clips)" shortcut. Log: ~/.runelite/dink-clips/dev-client/last-start.log
param([switch]$NoLaunch)

$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$dest = Join-Path $env:USERPROFILE '.runelite\dink-clips\dev-client'
New-Item -ItemType Directory -Force $dest | Out-Null
$log = Join-Path $dest 'last-start.log'

function Fail($msg) {
    Add-Type -AssemblyName PresentationFramework
    [System.Windows.MessageBox]::Show("$msg`n`nDetails: $log", 'Dink clips dev client', 'OK', 'Error') | Out-Null
    exit 1
}

# 1. build (Gradle skips everything that's up to date)
"Building at $(Get-Date)" | Out-File $log -Encoding utf8
$ErrorActionPreference = 'Continue' # Gradle writes progress to stderr; only its exit code matters
$out = & (Join-Path $project 'gradlew.bat') -p $project shadowJar --console=plain 2>&1
$code = $LASTEXITCODE
$ErrorActionPreference = 'Stop'
$out | ForEach-Object { "$_" } | Out-File $log -Append -Encoding utf8
if ($code -ne 0) { Fail 'The plugin failed to build.' }

$jar = Get-ChildItem (Join-Path $project 'build\libs') -Filter '*-all.jar' | Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (-not $jar) { Fail 'The build produced no client jar.' }

# 2. a fresh copy for this launch; remove older copies that aren't in use
$copy = Join-Path $dest ("dink-clips-dev-{0:yyyyMMdd-HHmmss}.jar" -f (Get-Date))
Copy-Item $jar.FullName $copy
Get-ChildItem $dest -Filter 'dink-clips-dev-*.jar' | Where-Object { $_.FullName -ne $copy } | ForEach-Object {
    try { Remove-Item $_.FullName -ErrorAction Stop } catch { } # locked = a client is still running from it
}
"Copied to $copy" | Out-File $log -Append -Encoding utf8
if ($NoLaunch) { Write-Output $copy; exit 0 }

# 3. start it without a console window (-ea: RuneLite's developer mode needs assertions on)
$java = (Get-Command java -ErrorAction SilentlyContinue).Source
if (-not $java) { Fail 'Java 17 was not found on PATH.' }
$javaw = Join-Path (Split-Path $java) 'javaw.exe'
if (-not (Test-Path $javaw)) { $javaw = $java }
Start-Process -FilePath $javaw -ArgumentList @('-ea', '-jar', "`"$copy`"", '--developer-mode') -WorkingDirectory $dest
"Started $javaw at $(Get-Date)" | Out-File $log -Append -Encoding utf8
