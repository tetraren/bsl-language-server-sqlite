param([int]$TargetProcessId)
$ErrorActionPreference = 'Stop'
$p = Get-Process -Id $TargetProcessId
while (-not $p.HasExited) {
  try {
    $p.Refresh()
    if ($p.HasExited) {break}
    $stamp = [DateTimeOffset]::UtcNow.ToUniversalTime().ToString('o')
    $ws = $p.WorkingSet64
    $peak = $p.PeakWorkingSet64
    $private = $p.PrivateMemorySize64
    $cpu = $p.TotalProcessorTime.TotalMilliseconds
    [Console]::WriteLine(('{0},{1},{2},{3},{4}' -f $stamp,$ws,$peak,$private,$cpu.ToString([Globalization.CultureInfo]::InvariantCulture)))
  } catch {
    if ($p.HasExited) { break }
    throw
  }
  Start-Sleep -Milliseconds 100
}
