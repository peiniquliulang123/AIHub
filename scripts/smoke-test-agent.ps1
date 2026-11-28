# W7 Agent 真实服务验收：先启动 gateway/RAG，配置百炼 Key 与自托管 MCP 专用 Key。
# Windows: powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test-agent.ps1
# macOS/Linux: pwsh -NoProfile -File scripts/smoke-test-agent.ps1
param(
    [string]$BaseUrl = 'http://127.0.0.1:18081',
    [string]$ApiKey = $env:AIHUB_RAG_API_KEY,
    [string]$KbId,
    [ValidateRange(30, 900)][int]$TimeoutSec = 180,
    [string]$ReportPath
)

$ErrorActionPreference = 'Stop'
$BaseUrl = $BaseUrl.TrimEnd('/')
$root = Split-Path -Parent $PSScriptRoot
$utf8 = New-Object System.Text.UTF8Encoding($false)
$headers = @{}
if (-not [string]::IsNullOrWhiteSpace($ApiKey)) { $headers.Authorization = "Bearer $ApiKey" }

function Assert-True([bool]$ok, [string]$message) {
    if (-not $ok) { throw $message }
}

function Post-Json([string]$path, $body) {
    $bytes = $utf8.GetBytes(($body | ConvertTo-Json -Depth 20 -Compress))
    return Invoke-RestMethod -Method Post -Uri ($BaseUrl + $path) -Headers $headers `
        -ContentType 'application/json; charset=utf-8' -Body $bytes -TimeoutSec $TimeoutSec
}

$health = Invoke-RestMethod -Uri "$BaseUrl/actuator/health" -TimeoutSec 5
Assert-True ($health.status -eq 'UP') 'RAG 未启动'

if ([string]::IsNullOrWhiteSpace($KbId)) {
    $kb = Post-Json '/v1/kb' @{ name = 'Agent 验收知识库' }
    $KbId = $kb.id
    Assert-True (-not [string]::IsNullOrWhiteSpace($KbId)) '建库失败'
    $sample = Join-Path $root 'docs/sample/运维知识样例.md'
    $doc = Post-Json "/v1/kb/$KbId/documents/text" @{
        title = '运维知识样例.md'; content = [System.IO.File]::ReadAllText($sample)
    }
    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSec)
    do {
        $state = Invoke-RestMethod -Uri "$BaseUrl/v1/kb/$KbId/documents/$($doc.id)" -Headers $headers -TimeoutSec 10
        if ($state.status -eq 'FAILED') { throw "入库失败: $($state.error)" }
        if ($state.status -eq 'READY') { break }
        Start-Sleep -Milliseconds 500
    } while ([DateTime]::UtcNow -lt $deadline)
    Assert-True ($state.status -eq 'READY') '文档入库超时'
    Write-Host '[PASS] 知识库样例已入库'
}

$tools = Post-Json '/mcp' @{ jsonrpc = '2.0'; id = 1; method = 'tools/list'; params = @{} }
Assert-True (-not $tools.error) 'MCP 工具发现失败'
Assert-True (@($tools.result.tools | Where-Object { $_.name -eq 'kb_search' }).Count -eq 1) 'MCP 未暴露 kb_search'

$marker = 'AGENT-' + [guid]::NewGuid().ToString('N').Substring(0, 12)
$first = Post-Json '/v1/agent/chat' @{
    kbId = $KbId
    question = "本轮会话标记是 $marker，请记住。请先调用 kb_search 检索 E203 告警的处理规程，再调用 count_kb_documents 统计当前知识库文档数，结合工具结果回答。"
    stream = $false
}
Assert-True (-not [string]::IsNullOrWhiteSpace($first.conversationId)) '缺少 conversationId'
Assert-True (-not [string]::IsNullOrWhiteSpace($first.answer)) 'Agent 没有最终答案'
Assert-True (@($first.trace | Where-Object { $_.tool -eq 'kb_search' }).Count -gt 0) '模型没有调用 kb_search，请检查 MCP 配置与 trace'
Assert-True (@($first.trace | Where-Object { $_.tool -eq 'count_kb_documents' }).Count -gt 0) '模型没有调用内置文档统计工具'
foreach ($step in $first.trace) {
    Assert-True ($step.resultPreview -notmatch '^工具执行失败') "工具失败: $($step.tool) $($step.resultPreview)"
}
Write-Host '[PASS] Agent 调用 MCP 检索与内置工具，并返回 trace'

$second = Post-Json '/v1/agent/chat' @{
    kbId = $KbId; conversationId = $first.conversationId
    question = '上一轮我给出的会话标记是什么？请原样返回。'; stream = $false
}
Assert-True ($second.conversationId -eq $first.conversationId) '会话 ID 未持续'
Assert-True ($second.answer.Contains($marker)) '多轮记忆未保留上一轮的会话标记'
Write-Host '[PASS] 多轮对话保留会话 ID 和上一轮用户事实'

$streamBody = $utf8.GetBytes((@{
    kbId = $KbId; question = '请调用 kb_search 检索冷却水泵的维护规程，然后回答。'; stream = $true
} | ConvertTo-Json -Compress))
$stream = Invoke-WebRequest -UseBasicParsing -Method Post -Uri "$BaseUrl/v1/agent/chat" -Headers $headers `
    -ContentType 'application/json; charset=utf-8' -Body $streamBody -TimeoutSec $TimeoutSec
$streamText = $stream.Content
if ($streamText -is [byte[]]) { $streamText = $utf8.GetString($streamText) }
foreach ($required in @('event:tool_call', 'event:tool_result', 'event:answer', '[DONE]')) {
    Assert-True ($streamText.Contains($required)) "Agent SSE 缺少 $required"
}
Write-Host '[PASS] Agent SSE 工具轨迹、答案和结束标记齐备'

if (-not $ReportPath) {
    $ReportPath = Join-Path $root ('logs/agent-report-' + [guid]::NewGuid().ToString('N') + '.json')
}
$ReportPath = [System.IO.Path]::GetFullPath($ReportPath)
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $ReportPath) | Out-Null
$report = @{ generatedAt = [DateTime]::UtcNow.ToString('o'); kbId = $KbId; first = $first; followUp = $second; stream = $streamText }
[System.IO.File]::WriteAllText($ReportPath, ($report | ConvertTo-Json -Depth 30), $utf8)
Write-Host "[PASS] Agent 验收完成，报告: $ReportPath"
Write-Host '本脚本会调用模型并创建验收知识库，服务由调用者管理；静态巡检工具仅为演示数据。'
