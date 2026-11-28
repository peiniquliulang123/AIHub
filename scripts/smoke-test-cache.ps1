# 已启动 gateway/RAG 并配置百炼 Key 后运行；会产生一次真实问答。
param(
    [string]$BaseUrl = 'http://localhost:18081',
    [string]$ApiKey = $env:AIHUB_RAG_API_KEY,
    [Parameter(Mandatory = $true)][string]$KbId,
    [string]$Question = 'E203 告警怎么处理？'
)
$ErrorActionPreference = 'Stop'
$base = $BaseUrl.TrimEnd('/')
$headers = @{}
if ($ApiKey) { $headers.Authorization = "Bearer $ApiKey" }
$utf8 = New-Object System.Text.UTF8Encoding($false)
function Stats {
    return Invoke-RestMethod "$base/v1/cache/stats" -Headers $headers -TimeoutSec 10
}
function Ask([string]$question) {
    $body = $utf8.GetBytes((@{ question = $question; stream = $false } | ConvertTo-Json))
    return Invoke-RestMethod -Method Post "$base/v1/kb/$KbId/chat" -Headers $headers `
        -ContentType 'application/json; charset=utf-8' -Body $body -TimeoutSec 180
}
$before = Stats
if (-not $before.enabled) { throw '语义缓存未启用，请设置 AIHUB_CACHE_ENABLED=true 后重启 RAG' }
$first = Ask $Question
if ([string]::IsNullOrWhiteSpace($first.answer)) { throw '首个答案为空' }
$warm = Stats
$second = Ask ("  " + $Question + "  ")
$after = Stats
if ($first.answer -ne $second.answer) { throw '精确缓存命中的答案与首次答案不一致' }
if ($after.exactHits -le $warm.exactHits) { throw '第二次问答没有增加精确命中计数' }
if (($first.sources | ConvertTo-Json -Depth 10 -Compress) -ne ($second.sources | ConvertTo-Json -Depth 10 -Compress)) {
    throw '命中缓存时丢失或更改了引用来源'
}
Write-Host '[PASS] 问答归一化精确缓存命中，答案与引用保留一致'
$after | Format-List | Out-Host
Write-Host '语义近似命中、资料变更失效、TTL 与容量由离线回归验证；真实语义阈值需结合语料校准。'
