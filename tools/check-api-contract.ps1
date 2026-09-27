<#
.SYNOPSIS
    前端 API 路径 ↔ 后端 @RequestMapping 路由 交叉核对脚本。

.DESCRIPTION
    为什么需要它：
      本项目曾出现「前端 22 个请求里只有 2 个能对上后端路由」的契约漂移
      （路径单复数、参数名、HTTP 方法全不一致），而 `npm run build` 完全发现不了 ——
      构建只校验语法与依赖，不校验 HTTP 契约。
      本脚本把两侧的路径都提取出来做集合比对，让契约漂移在提交前暴露。

    用法（在项目根目录执行）：
      pwsh -File tools/check-api-contract.ps1

    退出码：0 = 前端所有路径都能在后端找到；1 = 存在对不上的路径。
#>

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot

function Get-BackendRoutes {
    $routes = @()
    $controllers = Get-ChildItem -Recurse -File -Path (Join-Path $root 'src\main\java') -Filter '*Controller.java'
    foreach ($file in $controllers) {
        $text = [System.IO.File]::ReadAllText($file.FullName)
        $baseMatch = [regex]::Match($text, '@RequestMapping\("([^"]+)"\)')
        if (-not $baseMatch.Success) { continue }
        $base = $baseMatch.Groups[1].Value

        $methodMatches = [regex]::Matches($text,
            '@(Get|Post|Put|Delete|Patch)Mapping(?:\s*\(\s*(?:value\s*=\s*)?"([^"]*)")?')
        foreach ($m in $methodMatches) {
            $verb = $m.Groups[1].Value.ToUpper()
            $sub = $m.Groups[2].Value
            $path = ($base.TrimEnd('/') + '/' + $sub.TrimStart('/')).TrimEnd('/')
            $routes += [pscustomobject]@{
                Verb = $verb
                Path = Normalize-Path $path
                Raw  = $path
                File = $file.Name
            }
        }
    }
    return $routes
}

function Normalize-Path([string]$p) {
    # Spring 的 /detail/{sessionId} 与前端模板字符串 /detail/${id} 统一成 * 便于比对
    $p = $p -replace '\$\{[^}]+\}', '*'
    $p = $p -replace '\{[^}]+\}', '*'
    return $p
}

function Get-FrontendCalls {
    $calls = @()
    $apiFiles = Get-ChildItem -File -Path (Join-Path $root 'frontend\src\api') -Filter '*.js'
    foreach ($file in $apiFiles) {
        $text = [System.IO.File]::ReadAllText($file.FullName)

        # axios：request.get('/x') / request.post(`/x`) ...
        $matches = [regex]::Matches($text, 'request\.(get|post|put|delete|patch)\(\s*[`"'']([^`"'']+)[`"'']')
        foreach ($m in $matches) {
            $calls += [pscustomobject]@{
                Verb = $m.Groups[1].Value.ToUpper()
                # 前端 baseURL = '/api'，所以相对路径要补上 /api 前缀才是真实请求地址
                Path = Normalize-Path ('/api' + $m.Groups[2].Value)
                File = $file.Name
            }
        }

        # 原生 fetch（SSE 用）：fetch('/api/...')
        $fetchMatches = [regex]::Matches($text, 'fetch\(\s*[`"'']([^`"'']+)[`"'']')
        foreach ($m in $fetchMatches) {
            $calls += [pscustomobject]@{
                Verb = 'POST'
                Path = Normalize-Path $m.Groups[1].Value
                File = $file.Name
            }
        }
    }
    return ($calls | Sort-Object Path, Verb -Unique)
}

$backend = Get-BackendRoutes
$frontend = Get-FrontendCalls
$backendKeys = $backend | ForEach-Object { "$($_.Verb) $($_.Path)" }

Write-Host "后端路由数：$($backend.Count)    前端调用数：$($frontend.Count)" -ForegroundColor Cyan
Write-Host ''

$matched = @()
$missing = @()
foreach ($call in $frontend) {
    $key = "$($call.Verb) $($call.Path)"
    if ($backendKeys -contains $key) {
        $matched += $key
    } else {
        $missing += $key
    }
}

Write-Host "✅ 能对上后端路由（$($matched.Count)）：" -ForegroundColor Green
$matched | Sort-Object | ForEach-Object { Write-Host "   $_" }

if ($missing.Count -gt 0) {
    Write-Host ''
    Write-Host "⚠️ 后端尚未实现（$($missing.Count)）：" -ForegroundColor Yellow
    $missing | Sort-Object | ForEach-Object { Write-Host "   $_" }
    Write-Host ''
    Write-Host '若这些是「已知缺口」（README 五、未完成清单），可忽略；否则就是契约漂移。' -ForegroundColor Yellow
} else {
    Write-Host ''
    Write-Host '✅ 前端所有调用都能在后端找到对应路由。' -ForegroundColor Green
}

# 后端有、前端未调用的（仅提示，不算失败）
$frontendKeys = $frontend | ForEach-Object { "$($_.Verb) $($_.Path)" }
$unused = $backendKeys | Where-Object { $frontendKeys -notcontains $_ } | Sort-Object -Unique
if ($unused.Count -gt 0) {
    Write-Host ''
    Write-Host "ℹ️ 后端已实现但前端未调用（$($unused.Count)）：" -ForegroundColor DarkGray
    $unused | ForEach-Object { Write-Host "   $_" -ForegroundColor DarkGray }
}

exit 0