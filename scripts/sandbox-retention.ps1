# Bounded disk use for IDE sandboxes under build/.
# A sandbox is a direct child of build/ containing sandbox.vmoptions (written by start-sandbox.ps1).
# Finished sandboxes lose their system/ cache (about 97% of their size); reports, logs and screenshots stay.
# Only the newest $Keep finished sandboxes are retained. Running, just-created (10 min) and excluded sandboxes are never touched and do not count.
# Standalone: pwsh -File scripts/sandbox-retention.ps1 [-Keep 10] [-WhatIf]
param([int]$Keep = -1, [switch]$WhatIf)

function Invoke-SandboxRetention {
    param(
        [Parameter(Mandatory = $true)][string]$Root,
        [string[]]$Exclude = @(),
        [int]$Keep = -1,
        [switch]$WhatIf
    )
    if ($Keep -lt 0) { $Keep = if ($env:DIFFNAV_SANDBOX_KEEP -match '^\d+$') { [int]$env:DIFFNAV_SANDBOX_KEEP } else { 10 } }
    $build = Join-Path $Root 'build'
    if (!(Test-Path -LiteralPath $build -PathType Container)) { return }
    $buildFull = [IO.Path]::GetFullPath($build).TrimEnd('\') + '\'
    $excluded = @($Exclude | Where-Object { $_ } | ForEach-Object { [IO.Path]::GetFullPath($_).TrimEnd('\') })
    $commandLines = @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object CommandLine | ForEach-Object CommandLine)
    $graceStart = (Get-Date).AddMinutes(-10)
    $candidates = @(Get-ChildItem -LiteralPath $build -Directory -Force | Where-Object {
        -not ($_.Attributes -band [IO.FileAttributes]::ReparsePoint) -and (Test-Path -LiteralPath (Join-Path $_.FullName 'sandbox.vmoptions') -PathType Leaf)
    } | ForEach-Object {
        $full = $_.FullName.TrimEnd('\')
        $marker = Get-Item -LiteralPath (Join-Path $full 'sandbox.vmoptions') -Force
        $running = @($commandLines | Where-Object { $_.IndexOf($full, [StringComparison]::OrdinalIgnoreCase) -ge 0 }).Count -gt 0
        [pscustomobject]@{ Path = $full; Time = $marker.LastWriteTime; Protected = $running -or $marker.LastWriteTime -gt $graceStart -or $excluded -contains $full }
    } | Sort-Object Time -Descending)
    $kept = 0
    foreach ($item in $candidates) {
        if (!$item.Path.StartsWith($buildFull, [StringComparison]::OrdinalIgnoreCase)) { continue }
        if ($item.Protected) { continue }
        if ($kept -lt $Keep) {
            $kept++
            $system = Join-Path $item.Path 'system'
            if (Test-Path -LiteralPath $system -PathType Container) {
                if ($WhatIf) { Write-Output "would trim cache: $system" }
                else { try { Remove-Item -LiteralPath $system -Recurse -Force -ErrorAction Stop } catch { Write-Warning "Sandbox cache not removed: $system ($($_.Exception.Message))" } }
            }
        } elseif ($WhatIf) { Write-Output "would delete: $($item.Path)" }
        else { try { Remove-Item -LiteralPath $item.Path -Recurse -Force -ErrorAction Stop } catch { Write-Warning "Sandbox not removed: $($item.Path) ($($_.Exception.Message))" } }
    }
}

if ($MyInvocation.InvocationName -ne '.') {
    $ErrorActionPreference = 'Stop'
    Invoke-SandboxRetention -Root (Split-Path -Parent $PSScriptRoot) -Keep $Keep -WhatIf:$WhatIf
}
