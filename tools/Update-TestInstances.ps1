param(
    [string]$InstancesRoot = (Join-Path $env:USERPROFILE 'curseforge/minecraft/Instances'),
    [ValidateSet('20.1', '21', '26.1.2', '26.3')]
    [string[]]$Instance = @('20.1', '21', '26.1.2', '26.3')
)

$ErrorActionPreference = 'Stop'
$project = Split-Path $PSScriptRoot -Parent
$version = (Get-Content -LiteralPath (Join-Path $project 'version.properties') -Raw |
    ConvertFrom-StringData).mod_version
$ports = @{
    '20.1' = 'forge-1.20.1'
    '21' = 'neoforge-1.21.1'
    '26.1.2' = 'neoforge-26.1.2'
    '26.3' = 'neoforge-26.3'
}
$modJarPattern = '^gashs_dedicated_on_lan-(forge|neoforge)-[0-9.]+-[0-9.]+(?:-[a-z0-9.]+)?\.jar$'

$updates = foreach ($name in ($Instance | Select-Object -Unique)) {
    $port = $ports[$name]
    $loader, $gameVersion = $port -split '-', 2
    $profilePath = Join-Path $InstancesRoot $name
    $profile = Get-Content -LiteralPath (Join-Path $profilePath 'minecraftinstance.json') -Raw | ConvertFrom-Json
    if ($profile.gameVersion -ne $gameVersion -or $profile.baseModLoader.name -notlike "$loader-*") {
        throw "CurseForge instance '$name' does not match $port"
    }
    $fileName = "gashs_dedicated_on_lan-$port-$version.jar"
    $jar = Get-Item -LiteralPath (Join-Path $project "$port/build/libs/$fileName")
    [pscustomobject]@{
        Mods = (Get-Item -LiteralPath (Join-Path $profilePath 'mods')).FullName
        Backups = Join-Path $profilePath 'gash-dedicated/jar-backups'
        Jar = $jar
        Hash = (Get-FileHash -LiteralPath $jar.FullName -Algorithm SHA256).Hash
    }
}

foreach ($update in $updates) {
    $installed = Join-Path $update.Mods $update.Jar.Name
    $alreadyInstalled = (Test-Path -LiteralPath $installed -PathType Leaf) -and
        ((Get-FileHash -LiteralPath $installed -Algorithm SHA256).Hash -eq $update.Hash)
    $previous = @(Get-ChildItem -LiteralPath $update.Mods -File | Where-Object {
        $_.Name -match $modJarPattern -and (-not $alreadyInstalled -or $_.Name -ne $update.Jar.Name)
    })

    if (-not $alreadyInstalled -or $previous.Count -gt 0) {
        $stamp = (Get-Date -Format 'yyyyMMdd-HHmmss') + '-' + [guid]::NewGuid().ToString('N')
        $stash = New-Item -ItemType Directory -Path (Join-Path $update.Backups $stamp) -Force
        $incoming = Join-Path $stash.FullName 'incoming.tmp'
        if (-not $alreadyInstalled) {
            Copy-Item -LiteralPath $update.Jar.FullName -Destination $incoming
            if ((Get-FileHash -LiteralPath $incoming -Algorithm SHA256).Hash -ne $update.Hash) {
                throw "Could not copy and verify $($update.Jar.Name)"
            }
        }
        try {
            foreach ($old in $previous) {
                Move-Item -LiteralPath $old.FullName -Destination $stash.FullName
            }
            if (-not $alreadyInstalled) {
                Move-Item -LiteralPath $incoming -Destination $installed
            }
        } catch {
            foreach ($old in $previous) {
                $backup = Join-Path $stash.FullName $old.Name
                if (Test-Path -LiteralPath $backup -PathType Leaf) {
                    Move-Item -LiteralPath $backup -Destination $old.FullName
                }
            }
            throw
        }
        if ($previous.Count -eq 0) {
            Remove-Item -LiteralPath $stash.FullName
        }
    }

    if ((Get-FileHash -LiteralPath $installed -Algorithm SHA256).Hash -ne $update.Hash) {
        throw "Installed JAR failed verification: $installed"
    }
    Write-Output $installed
}
