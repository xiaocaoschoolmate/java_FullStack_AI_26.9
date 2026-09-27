<#
.SYNOPSIS
    压测「进行中」的指标采样器 —— 补齐 before/after 快照抓不到峰值的盲区。

.DESCRIPTION
    为什么必须有它：
      Hikari 的 active/pending、Tomcat 的 busy 线程数都是**瞬时值**。
      压测前/后各采一次只会得到「0」——因为那时负载已经结束。
      首版压测就踩了这个坑：快照显示 hikari_pending=0，
      但实际上池子可能已经排满。必须**在高负载期间**连续采样。

    采样内容：Hikari(active/pending/idle/timeout) + Tomcat(busy/current) +
              JVM(线程/CPU) + Redis(连接数/命令数)。

.EXAMPLE
    # 后台起采样 20 秒，同时跑压测
    Start-Job { pwsh -File tools/loadtest/sample-during.ps1 -Seconds 20 -Out tools/loadtest/result/during.csv }
#>
param(
    [int]$Seconds = 20,
    [string]$Out = 'tools/loadtest/result/during.csv',
    [int]$IntervalMs = 200,
    [string]$BaseUrl = 'http://localhost:8080'
)

$redisCli = 'E:\Redis\Redis-x64-3.2.100\redis-cli.exe'
$rows = New-Object System.Collections.Generic.List[object]
$deadline = (Get-Date).AddSeconds($Seconds)

function M($name) {
    try {
        $r = Invoke-RestMethod -Uri "$BaseUrl/actuator/metrics/$name" -TimeoutSec 2
        if ($r.measurements.Count -gt 0) { return [double]$r.measurements[0].value }
    } catch { }
    return -1
}

while ((Get-Date) -lt $deadline) {
    $info = & $redisCli info clients 2>$null
    $rows.Add([pscustomobject]@{
        ts             = (Get-Date).ToString('HH:mm:ss.fff')
        hikari_active  = M 'hikaricp.connections.active'
        hikari_pending = M 'hikaricp.connections.pending'
        hikari_idle    = M 'hikaricp.connections.idle'
        hikari_timeout = M 'hikaricp.connections.timeout'
        tomcat_busy    = M 'tomcat.threads.busy'
        tomcat_current = M 'tomcat.threads.current'
        jvm_threads    = M 'jvm.threads.live'
        redis_clients  = (($info | Select-String '^connected_clients:') -replace '.*:','').Trim()
    })
    Start-Sleep -Milliseconds $IntervalMs
}

$dir = Split-Path $Out -Parent
if ($dir -and -not (Test-Path $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
$rows | Export-Csv -Path $Out -NoTypeInformation -Encoding UTF8

# 汇总峰值，直接给结论用
$h = $rows | Where-Object { $_.hikari_active -ge 0 }
if ($h) {
    Write-Host "采样 $($rows.Count) 点（间隔 ${IntervalMs}ms）:"
    Write-Host ("  Hikari active 峰值 = {0}" -f ($h.hikari_active | Measure-Object -Maximum).Maximum)
    Write-Host ("  Hikari pending 峰值 = {0}" -f ($h.hikari_pending | Measure-Object -Maximum).Maximum)
    Write-Host ("  Hikari idle 最小值 = {0}" -f ($h.hikari_idle | Measure-Object -Minimum).Minimum)
    Write-Host ("  Tomcat busy 峰值 = {0}" -f ($h.tomcat_busy | Measure-Object -Maximum).Maximum)
    Write-Host ("  Tomcat current 峰值 = {0}" -f ($h.tomcat_current | Measure-Object -Maximum).Maximum)
    Write-Host ("  Redis clients 峰值 = {0}" -f (($rows.redis_clients | Where-Object { $_ }) | Measure-Object -Maximum).Maximum)
}