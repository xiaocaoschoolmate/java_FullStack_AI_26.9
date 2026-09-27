<#
.SYNOPSIS
    采集一次「压测关注指标」快照，用于压测前/后对比。

.DESCRIPTION
    采集来源三类（都是运行时真实读数，不是估算）：
      1. Redis   —— INFO stats/clients/memory + 慢查询条数（redis-cli）
      2. MySQL   —— SHOW GLOBAL STATUS 里的关键计数器（连接/查询/行锁/InnoDB 读写）
      3. 应用    —— Spring Boot Actuator 指标（Hikari 连接池、JVM 线程、GC）

.PARAMETER Label
    快照标签，作为文件名一部分，如 before / after。

.EXAMPLE
    pwsh -File tools/loadtest/snapshot.ps1 -Label before
#>
param(
    [Parameter(Mandatory = $true)][string]$Label,
    [string]$BaseUrl = 'http://localhost:8080',
    [string]$OutDir = 'tools/loadtest/result'
)

$ErrorActionPreference = 'Stop'
if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Force -Path $OutDir | Out-Null }

$redisCli = 'E:\Redis\Redis-x64-3.2.100\redis-cli.exe'
$mysqlCli = 'E:\MySQL\mysql\mysql-8.0.34-winx64\mysql-8.0.34-winx64\bin\mysql.exe'
$snap = [ordered]@{ label = $Label; collectedAt = (Get-Date).ToString('yyyy-MM-dd HH:mm:ss') }

# ---------- Redis ----------
$redisInfo = & $redisCli info 2>$null
$snap.redis = [ordered]@{
    ops_per_sec          = (($redisInfo | Select-String '^instantaneous_ops_per_sec:') -replace '.*:','').Trim()
    total_commands       = (($redisInfo | Select-String '^total_commands_processed:') -replace '.*:','').Trim()
    keyspace_hits        = (($redisInfo | Select-String '^keyspace_hits:') -replace '.*:','').Trim()
    keyspace_misses      = (($redisInfo | Select-String '^keyspace_misses:') -replace '.*:','').Trim()
    connected_clients    = (($redisInfo | Select-String '^connected_clients:') -replace '.*:','').Trim()
    used_memory_human    = (($redisInfo | Select-String '^used_memory_human:') -replace '.*:','').Trim()
    evicted_keys         = (($redisInfo | Select-String '^evicted_keys:') -replace '.*:','').Trim()
    rejected_connections = (($redisInfo | Select-String '^rejected_connections:') -replace '.*:','').Trim()
    slowlog_len          = (& $redisCli slowlog len 2>$null)
}

# ---------- MySQL ----------
$myStatus = & $mysqlCli -uroot -p123456 -N -e "SHOW GLOBAL STATUS WHERE Variable_name IN ('Questions','Queries','Threads_connected','Threads_running','Max_used_connections','Innodb_row_lock_waits','Innodb_row_lock_time_avg','Innodb_rows_read','Innodb_rows_inserted','Innodb_rows_updated','Slow_queries','Com_insert','Com_update','Com_select','Aborted_connects');" 2>$null |
    Where-Object { $_ -notmatch 'Warning' }
$my = [ordered]@{}
foreach ($line in $myStatus) {
    $parts = $line -split "`t"
    if ($parts.Count -ge 2) { $my[$parts[0]] = $parts[1] }
}
$snap.mysql = $my

# ---------- 应用（Actuator） ----------
function Get-Metric($name) {
    try {
        $resp = Invoke-RestMethod -Uri "$BaseUrl/actuator/metrics/$name" -TimeoutSec 5
        if ($null -ne $resp.measurements -and $resp.measurements.Count -gt 0) {
            return ($resp.measurements | ForEach-Object { $_.value } | Measure-Object -Sum).Sum
        }
        return $null
    } catch { return $null }
}
$snap.app = [ordered]@{
    hikari_active    = Get-Metric 'hikaricp.connections.active'
    hikari_pending   = Get-Metric 'hikaricp.connections.pending'
    hikari_idle      = Get-Metric 'hikaricp.connections.idle'
    hikari_max       = Get-Metric 'hikaricp.connections.max'
    hikari_acquire   = Get-Metric 'hikaricp.connections.acquire'
    tomcat_busy      = Get-Metric 'tomcat.threads.busy'
    tomcat_current   = Get-Metric 'tomcat.threads.current'
    jvm_threads_live = Get-Metric 'jvm.threads.live'
    gc_pause_count   = Get-Metric 'jvm.gc.pause'
    process_cpu      = Get-Metric 'process.cpu.usage'
}

$file = Join-Path $OutDir "snapshot-$Label.json"
$snap | ConvertTo-Json -Depth 6 | Set-Content -Path $file -Encoding UTF8
Write-Host "快照已写入 $file"
$snap | ConvertTo-Json -Depth 6