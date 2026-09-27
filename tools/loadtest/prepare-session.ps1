<#
.SYNOPSIS
    创建一个「100 张票」的专用压测场次，并等待放票任务预热 Redis 库存。

.DESCRIPTION
    为什么每轮压测都要新建场次：
      抢票是**有状态、一次性**的 —— 100 张票被抢完后，后续请求全部走「库存不足」分支，
      测出来的就不是「抢票」而是「库存不足时的拒绝吞吐」。所以基线轮与优化轮
      必须各自使用一个全新的 100 票场次，结果才可比。

    本脚本通过**真实的运营端 API** 建场次（不是直接改库），
    因此同时也验证了「建场次 → 发布 → 放票任务预热库存」这条链路。

.PARAMETER Stock
    票种库存，默认 100（对应「1000 并发抢 100 张票」）。

.PARAMETER OutFile
    把 sessionId / ticketTypeId 写成两行文本，供压测脚本读取。

.EXAMPLE
    pwsh -File tools/loadtest/prepare-session.ps1
#>
param(
    [int]$Stock = 100,
    [string]$OutFile = '.lt-session.txt',
    [string]$BaseUrl = 'http://localhost:8080'
)

$ErrorActionPreference = 'Stop'

# ---------- 1. 运营登录 ----------
$loginBody = '{"username":"admin","password":"admin123456"}'
$tmp = Join-Path $env:TEMP 'lt-ops.json'
& curl.exe -s -o $tmp -X POST "$BaseUrl/api/admin/auth/login" -H "Content-Type: application/json" -d $loginBody
$ops = ([System.IO.File]::ReadAllText($tmp, [System.Text.Encoding]::UTF8)) | ConvertFrom-Json
if ($ops.code -ne 0) { throw "运营登录失败: $($ops.message)" }
$token = [string]$ops.data.accessToken

# ---------- 2. 建场次（注意时间约束：saleEnd <= endTime） ----------
$now = Get-Date
$fmt = { param($d) $d.ToString('yyyy-MM-dd HH:mm:ss') }
$title = "【压测】1000并发抢$Stock张票 $(Get-Date -Format 'HHmmss')"
$payload = @{
    title         = $title
    category      = 1
    venueName     = '压测专用场馆'
    address       = '压测地址'
    startTime     = (& $fmt $now.AddHours(2))
    endTime       = (& $fmt $now.AddHours(5))
    saleStartTime = (& $fmt $now.AddSeconds(-10))
    saleEndTime   = (& $fmt $now.AddMinutes(90))
    perUserLimit  = 1
    ticketTypes   = @(@{ name = '压测票'; code = 'LT'; priceCent = 100; totalStock = $Stock; ticketKind = 2 })
} | ConvertTo-Json -Depth 5 -Compress

$createFile = Join-Path $env:TEMP 'lt-create.json'
[System.IO.File]::WriteAllText($createFile, $payload, (New-Object System.Text.UTF8Encoding($false)))
& curl.exe -s -o $tmp -X POST "$BaseUrl/api/admin/session/create" -H "Content-Type: application/json" `
    -H "Authorization: Bearer $token" --data-binary "@$createFile"
$created = ([System.IO.File]::ReadAllText($tmp, [System.Text.Encoding]::UTF8)) | ConvertFrom-Json
if ($created.code -ne 0) { throw "建场次失败: $($created.message)" }
$sessionId = [string]$created.data

# ---------- 3. 发布 ----------
& curl.exe -s -o $tmp -X POST "$BaseUrl/api/admin/session/publish/$sessionId" -H "Authorization: Bearer $token"
$published = ([System.IO.File]::ReadAllText($tmp, [System.Text.Encoding]::UTF8)) | ConvertFrom-Json
if ($published.code -ne 0) { throw "发布失败: $($published.message)" }

# ---------- 4. 等 SessionSaleTask 放票并预热库存（每 10 秒扫一次 status=20 的场次） ----------
$cli = 'E:\Redis\Redis-x64-3.2.100\redis-cli.exe'
$ticketTypeId = $null
for ($i = 0; $i -lt 10; $i++) {
    Start-Sleep -Seconds 3
    # ⚠️ PowerShell 陷阱：redis-cli 只返回一个 key 时是「标量字符串」，
    #    直接 $keys[0] 会取到首字符（'s'）。必须用 @() 强制成数组。
    $keys = @(& $cli keys "stock:${sessionId}:*" 2>$null)
    if ($keys.Count -gt 0 -and $keys[0]) {
        $ticketTypeId = ($keys[0] -split ':')[-1]
        $stockValue = & $cli get $keys[0]
        break
    }
}

# 用详情接口交叉确认（防止只靠 Redis 判断）
& curl.exe -s -o $tmp "$BaseUrl/api/session/detail/$sessionId"
$detail = ([System.IO.File]::ReadAllText($tmp, [System.Text.Encoding]::UTF8)) | ConvertFrom-Json
# 兜底 + 校验：ticketTypeId 必须是纯数字，否则说明 Redis keys 解析出错，宁可报错也不要写坏测试参数
if ($ticketTypeId -notmatch '^\d+$') {
    $ticketTypeId = [string]$detail.data.ticketTypes[0].id
}
if ($ticketTypeId -notmatch '^\d+$') {
    throw "无法解析 ticketTypeId（得到: '$ticketTypeId'）"
}

if ($detail.data.status -ne 30) { throw "场次未进入放票中，status=$($detail.data.status)" }

@($sessionId, $ticketTypeId) | Set-Content -Path $OutFile -Encoding ascii
Write-Host "压测场次已就绪:"
Write-Host "  sessionId     = $sessionId"
Write-Host "  ticketTypeId  = $ticketTypeId"
Write-Host "  Redis 库存    = $stockValue"
Write-Host "  场次状态      = $($detail.data.status) / $($detail.data.statusDesc)"
Write-Host "  余票          = $($detail.data.remainingStock)"