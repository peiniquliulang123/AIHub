# W6 工作流验收：对已启动的 RAG 服务执行，不额外启动进程。
# powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test-workflow.ps1 -ApiKey <RAG入站Key>
# pwsh -NoProfile -File scripts/smoke-test-workflow.ps1 -BaseUrl http://127.0.0.1:18081 -KbId <已入库知识库ID>
# 需可用 embedding / 对话上游；真实服务会产生模型调用。未提供 KbId 时自动上传运维样例。
param(
    [string]$BaseUrl = 'http://127.0.0.1:18081',
    [string]$ApiKey = $env:AIHUB_RAG_API_KEY,
    [string]$KbId,
    [ValidateRange(10, 1800)][int]$TimeoutSec = 180
)

$ErrorActionPreference = 'Stop'
$BaseUrl = $BaseUrl.TrimEnd('/')
$headers = @{}
if ($ApiKey) { $headers.Authorization = "Bearer $ApiKey" }
$utf8 = New-Object System.Text.UTF8Encoding($false)

function Assert-True([bool]$condition, [string]$message) {
    if (-not $condition) { throw $message }
}

function Post-Json([string]$path, $body) {
    return Invoke-RestMethod -Method Post -Uri ($BaseUrl + $path) -Headers $headers `
        -ContentType 'application/json; charset=utf-8' -Body $utf8.GetBytes(($body | ConvertTo-Json -Depth 30)) -TimeoutSec 30
}

function Wait-Status([string]$path, [string]$success) {
    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSec)
    do {
        $state = Invoke-RestMethod -Uri ($BaseUrl + $path) -Headers $headers -TimeoutSec 15
        if ($state.status -eq 'FAILED') { throw "任务失败: $($state.error)" }
        if ($state.status -eq $success) { return $state }
        Start-Sleep -Milliseconds 300
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "任务超时: $path"
}

if (-not $KbId) {
    $kb = Post-Json '/v1/kb' @{ name = '工作流验收知识库' }
    $KbId = $kb.id
    Assert-True (-not [string]::IsNullOrWhiteSpace($KbId)) '创建知识库未返回 id'
    $sample = Join-Path (Split-Path -Parent $PSScriptRoot) 'docs/sample/运维知识样例.md'
    $doc = Post-Json "/v1/kb/$KbId/documents/text" @{
        title = '运维知识样例.md'; content = [System.IO.File]::ReadAllText($sample)
    }
    $null = Wait-Status "/v1/kb/$KbId/documents/$($doc.id)" 'READY'
    Write-Host '[PASS] 工作流样例入库'
}

$dsl = @{
    version = '1.0'
    nodes = @(
        @{ id = 'start'; type = 'start' },
        @{ id = 'retrieve'; type = 'knowledge_retrieval'; config = @{ kb_id = $KbId; query_ref = '{{start.output}}'; top_n = 3 } },
        @{ id = 'llm'; type = 'llm'; config = @{ prompt_template = '根据资料回答 E203 告警如何处理，附来源编号：{{retrieve.output}}' }; retry = @{ max_attempts = 2; timeout_ms = 120000 } },
        @{ id = 'cond'; type = 'condition'; config = @{ left = '{{start.output}}'; op = 'contains'; right = '告警'; trueTarget = 'yes'; falseTarget = 'no' } },
        @{ id = 'yes'; type = 'template'; config = @{ template = '处理建议：{{llm.output}}' } },
        @{ id = 'no'; type = 'template'; config = @{ template = '不应执行的分支' } },
        @{ id = 'join'; type = 'template'; config = @{ template = '{{yes.output}}|{{no.output}}' } }
    )
    edges = @(
        @{ from = 'start'; to = 'retrieve' }, @{ from = 'retrieve'; to = 'llm' },
        @{ from = 'llm'; to = 'cond' }, @{ from = 'cond'; to = 'yes' }, @{ from = 'cond'; to = 'no' },
        @{ from = 'yes'; to = 'join' }, @{ from = 'no'; to = 'join' }
    )
}
$validation = Post-Json '/v1/workflow/validate' @{ dsl = $dsl }
Assert-True ($validation.valid -eq $true) "DSL 校验失败: $($validation.errors)"
Write-Host '[PASS] DSL 静态校验'

$invalid = Post-Json '/v1/workflow/validate' @{ dsl = @{
    nodes = @(@{ id = 'start'; type = 'start' }, @{ id = 'bad'; type = 'template'; config = @{ template = '{{absent}}' } })
    edges = @(@{ from = 'start'; to = 'bad' })
} }
Assert-True ($invalid.valid -eq $false) '不存在的上游变量没有被静态校验拒绝'
Write-Host '[PASS] 非法变量引用被拒绝'

$submitted = Post-Json '/v1/workflow/run' @{ dsl = $dsl; inputs = @{ query = 'E203 告警怎么处理？' } }
Assert-True (-not [string]::IsNullOrWhiteSpace($submitted.runId)) '提交运行未返回 runId'
$run = Wait-Status "/v1/workflow/runs/$($submitted.runId)" 'SUCCEEDED'
Assert-True ($run.id -eq $submitted.runId) '运行 ID 不一致'
Assert-True (-not [string]::IsNullOrWhiteSpace($run.nodeRuns.retrieve.output)) '检索节点未返回资料'
Assert-True (-not [string]::IsNullOrWhiteSpace($run.nodeRuns.llm.output)) 'LLM 节点未返回回答'
Assert-True ($run.nodeRuns.yes.status -eq 'SUCCEEDED') '选中分支没有执行'
Assert-True ($run.nodeRuns.no.status -eq 'SKIPPED' -and $run.nodeRuns.no.attempt -eq 0) '未选中分支没有跳过'
Assert-True ($run.nodeRuns.join.output -like '处理建议：*|') '汇聚节点输出不正确'
Write-Host '[PASS] 检索 -> LLM -> 条件分支 -> 汇聚完整执行'

$events = Invoke-WebRequest -UseBasicParsing -Uri "$BaseUrl/v1/workflow/runs/$($run.id)/events" -Headers $headers -TimeoutSec 30
Assert-True ($events.Content -match 'event:node_started' -and $events.Content -match 'event:node_finished' `
    -and $events.Content -match 'event:run_finished' -and $events.Content.Contains('[DONE]')) '节点执行事件不完整'
Write-Host '[PASS] SSE 历史事件重放与结束标记'

$resumed = Post-Json "/v1/workflow/runs/$($run.id)/resume" @{}
Assert-True ($resumed.status -eq 'SUCCEEDED' -and $resumed.nodeRuns.llm.attempt -eq $run.nodeRuns.llm.attempt) '成功运行重复恢复不应重跑模型'
Write-Host '[PASS] 成功运行恢复幂等'
Write-Host "工作流验收完成: $($run.id)；失败后续跑由离线 HTTP 集成测试验证，重启后恢复仍需持久化。"
