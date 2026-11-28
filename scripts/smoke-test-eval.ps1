# AIHub W5 评测验收：真实模型调用会消耗百炼额度。
# 前置：mvn -B -ntp verify；DASHSCOPE_API_KEY 环境变量。
# Windows PS 5.1 / PowerShell 7：
#   powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test-eval.ps1
#   pwsh -NoProfile -File scripts/smoke-test-eval.ps1
param(
    [string]$ApiKey = $env:DASHSCOPE_API_KEY,
    [ValidateRange(1024, 65535)][int]$GatewayPort = 18080,
    [ValidateRange(1024, 65535)][int]$RagPort = 18081,
    [ValidateRange(1, 3)][int]$QuestionsPerChunk = 1,
    [ValidateRange(30, 7200)][int]$TimeoutSec = 1800,
    [switch]$NoJudge,
    [string]$ReportPath,
    [string]$DashscopeBaseUrl = 'https://dashscope.aliyuncs.com'
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
$utf8 = New-Object System.Text.UTF8Encoding($false)
$gwBase = "http://127.0.0.1:$GatewayPort"
$ragBase = "http://127.0.0.1:$RagPort"
$runTag = [guid]::NewGuid().ToString('N')
$localKey = 'sk-eval-' + $runTag
$headers = @{ Authorization = "Bearer $localKey" }
$processes = @()
$oldEnvironment = @{}
$modes = @('FULL', 'NO_RERANK', 'VECTOR_ONLY', 'BM25_ONLY')

function Assert-True([bool]$ok, [string]$message) {
    if (-not $ok) { throw $message }
}

function Find-Jar([string]$module) {
    $jar = Get-ChildItem (Join-Path $repoRoot "$module/target/$module-*.jar") |
        Where-Object { $_.Name -notlike '*.original' } | Select-Object -First 1
    if (-not $jar) { throw "缺少 $module jar，请先运行 mvn -B -ntp verify" }
    return $jar.FullName
}

function Assert-PortFree([int]$port) {
    $listener = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Loopback, $port)
    try { $listener.Start() }
    catch { throw "端口 $port 已被占用，请使用 -GatewayPort / -RagPort 指定空闲端口" }
    finally { $listener.Stop() }
}

function Post-Json([string]$path, $body) {
    # 使用 UTF-8 字节，避开 PS 5.1 原生命令的引号剥离与中文编码问题。
    $bytes = $utf8.GetBytes(($body | ConvertTo-Json -Depth 20 -Compress))
    return Invoke-RestMethod -Method Post -Uri ($ragBase + $path) -Headers $headers `
        -ContentType 'application/json; charset=utf-8' -Body $bytes -TimeoutSec 30
}

function Wait-Healthy([string]$name, [string]$base, $process) {
    $deadline = [DateTime]::UtcNow.AddSeconds(90)
    do {
        $process.Refresh()
        if ($process.HasExited) { throw "$name 启动进程已退出，请检查 logs/eval-$runTag-*" }
        try {
            $health = Invoke-RestMethod -Uri "$base/actuator/health" -TimeoutSec 3
            if ($health.status -eq 'UP') { Write-Host "[PASS] $name 启动"; return }
        } catch { }
        Start-Sleep -Milliseconds 500
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "$name 启动超时，请检查 logs/eval-$runTag-*"
}

function Wait-Status([string]$path, [string]$success) {
    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSec)
    do {
        $state = Invoke-RestMethod -Uri ($ragBase + $path) -Headers $headers -TimeoutSec 30
        if ($state.status -eq 'FAILED') { throw "异步任务失败: $($state.error)" }
        if ($state.status -eq $success) { return $state }
        Start-Sleep -Seconds 1
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "异步任务超时: $path（最后状态 $($state.status)）"
}

try {
    Assert-True (-not [string]::IsNullOrWhiteSpace($ApiKey)) '请先设置 DASHSCOPE_API_KEY 或传入 -ApiKey'
    Assert-True ($GatewayPort -ne $RagPort) '网关与 RAG 端口必须不同'
    Assert-PortFree $GatewayPort
    Assert-PortFree $RagPort
    $gatewayJar = Find-Jar 'aihub-gateway'
    $ragJar = Find-Jar 'aihub-rag'
    $java = 'java'
    if ($env:JAVA_HOME) {
        $binary = 'java'
        if ($env:OS -eq 'Windows_NT') { $binary = 'java.exe' }
        $candidate = Join-Path $env:JAVA_HOME "bin/$binary"
        if (Test-Path $candidate) { $java = $candidate }
    }

    $logs = Join-Path $repoRoot 'logs'
    New-Item -ItemType Directory -Path $logs -Force | Out-Null
    if (-not $ReportPath) { $ReportPath = Join-Path $logs "eval-report-$runTag.json" }
    $ReportPath = [System.IO.Path]::GetFullPath($ReportPath)
    New-Item -ItemType Directory -Path (Split-Path -Parent $ReportPath) -Force | Out-Null

    $environment = @{
        DASHSCOPE_API_KEY = $ApiKey
        AIHUB_API_KEY = $localKey
        AIHUB_GATEWAY_API_KEY = $localKey
        AIHUB_RAG_API_KEY = $localKey
        AIHUB_GATEWAY_URL = $gwBase
    }
    foreach ($key in $environment.Keys) {
        $oldEnvironment[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
        [Environment]::SetEnvironmentVariable($key, $environment[$key], 'Process')
    }

    $providerBase = $DashscopeBaseUrl.TrimEnd('/')
    $gatewayArgs = @('-jar', ('"{0}"' -f $gatewayJar), "--server.port=$GatewayPort", '--server.address=127.0.0.1',
        "--aihub.gateway.providers.dashscope.base-url=$providerBase/compatible-mode/v1")
    $ragArgs = @('-jar', ('"{0}"' -f $ragJar), "--server.port=$RagPort", '--server.address=127.0.0.1',
        "--aihub.rag.dashscope.base-url=$providerBase",
        "--aihub.rag.dashscope.rerank-base-url=$providerBase/api/v1/services/rerank/text-rerank/text-rerank")
    foreach ($module in @('gateway', 'rag')) {
        $arguments = $gatewayArgs
        if ($module -eq 'rag') { $arguments = $ragArgs }
        $options = @{
            FilePath = $java; ArgumentList = $arguments; PassThru = $true; WorkingDirectory = $repoRoot
            RedirectStandardOutput = (Join-Path $logs "eval-$runTag-$module.out.log")
            RedirectStandardError = (Join-Path $logs "eval-$runTag-$module.err.log")
        }
        if ($env:OS -eq 'Windows_NT') { $options.WindowStyle = 'Hidden' }
        $processes += Start-Process @options
    }
    Wait-Healthy '网关' $gwBase $processes[0]
    Wait-Healthy 'RAG' $ragBase $processes[1]

    $kb = Post-Json '/v1/kb' @{ name = "W5 评测验收 $runTag" }
    Assert-True (-not [string]::IsNullOrWhiteSpace($kb.id)) '创建知识库未返回 id'
    $kbPath = "/v1/kb/$($kb.id)"
    $samples = @(Get-ChildItem (Join-Path $repoRoot 'docs/sample/*.md') | Sort-Object Name)
    Assert-True ($samples.Count -ge 3) '至少需要三份样例文档'
    foreach ($sample in $samples) {
        $doc = Post-Json "$kbPath/documents/text" @{
            title = $sample.Name; content = [System.IO.File]::ReadAllText($sample.FullName)
        }
        $ready = Wait-Status "$kbPath/documents/$($doc.id)" 'READY'
        Assert-True ($ready.chunkCount -gt 0) "文档没有切片: $($sample.Name)"
        Write-Host "[PASS] 入库 $($sample.Name): $($ready.chunkCount) 切片"
    }

    $null = Post-Json "$kbPath/eval/dataset/generate" @{ questionsPerChunk = $QuestionsPerChunk }
    $dataset = Wait-Status "$kbPath/eval/dataset" 'READY'
    $caseCount = @($dataset.cases).Count
    Assert-True ($caseCount -gt 0) '评测集为空'
    foreach ($case in $dataset.cases) {
        Assert-True (-not [string]::IsNullOrWhiteSpace($case.question)) '评测问题为空'
        Assert-True (-not [string]::IsNullOrWhiteSpace($case.goldenAnswer)) '标准答案为空'
        Assert-True (@($case.goldenChunkIds).Count -gt 0) '评测用例缺少 golden chunk'
    }
    Write-Host "[PASS] 评测集 READY: $caseCount / $($dataset.targetSize) 条"

    $run = Post-Json "$kbPath/eval/run" @{ modes = $modes; judge = (-not $NoJudge) }
    $result = Wait-Status "$kbPath/eval/runs/$($run.runId)" 'FINISHED'
    # 先保存原始产物，即便下方断言失败也能检查该次生成的问题与报告。
    $artifact = [ordered]@{
        generatedAt = [DateTime]::UtcNow.ToString('o')
        providerBaseUrl = $providerBase
        model = 'qwen-plus'
        corpus = @($samples | ForEach-Object { $_.Name })
        dataset = $dataset
        run = $result
    }
    [System.IO.File]::WriteAllText($ReportPath, ($artifact | ConvertTo-Json -Depth 30), $utf8)
    Assert-True ($result.datasetSize -eq $caseCount) '报告与数据集条数不一致'
    foreach ($mode in $modes) {
        $metrics = $result.report.$mode
        Assert-True ($null -ne $metrics) "缺少模式报告: $mode"
        Assert-True ($metrics.caseCount -eq $caseCount) "$mode 用例计数不一致"
        foreach ($field in @('recallAt5', 'mrr10')) {
            Assert-True ($null -ne $metrics.$field -and $metrics.$field -ge 0 -and $metrics.$field -le 1) "$mode.$field 越界或缺失"
        }
        if ($mode -eq 'FULL' -and -not $NoJudge) {
            Assert-True ($null -ne $metrics.answerAccuracy -and $metrics.answerAccuracy -ge 0 -and $metrics.answerAccuracy -le 1) 'FULL 裁判分数缺失或越界'
        } else {
            Assert-True ($null -eq $metrics.answerAccuracy) "$mode 不应报告未经测量的正确率"
        }
    }
    $modes | ForEach-Object { $result.report.$_ } |
        Format-Table mode, recallAt5, mrr10, answerAccuracy, caseCount, rerankAppliedCount | Out-Host
    if ($result.report.FULL.rerankAppliedCount -lt $caseCount) {
        Write-Warning 'FULL 存在精排降级，本报告不能证明纯精排模式的收益；请检查模型开通与服务日志。'
    }
    Write-Host "[PASS] 四模式评测流程验收完成，原始数据集及报告: $ReportPath"
    Write-Host '质量结论请结合样本量、人工抽检和实际精排生效次数判断，不预设 FULL 必然优于单路。'
}
finally {
    foreach ($process in $processes) {
        if (-not $process.HasExited) { Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue }
    }
    foreach ($key in $oldEnvironment.Keys) {
        [Environment]::SetEnvironmentVariable($key, $oldEnvironment[$key], 'Process')
    }
}
