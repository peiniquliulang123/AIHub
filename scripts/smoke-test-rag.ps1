# AIHub RAG 端到端冒烟测试
# 用法（在仓库根目录执行）：
#   powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test-rag.ps1 -ApiKey sk-你的百炼Key
# 前置：mvn -B -ntp package -DskipTests
# 流程：启动网关(18080) + RAG(18081) -> 建知识库 -> 文档入库(解析/切片/向量化/索引) ->
#       非流式问答（校验答案内容 + 引用溯源） -> 流式问答（校验 sources 事件 + [DONE]）

param(
    [Parameter(Mandatory = $true)][string]$ApiKey,
    [string]$GatewayPort = '18080',
    [string]$RagPort = '18081'
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
$utf8 = New-Object System.Text.UTF8Encoding($false)

function Find-Jar([string]$module) {
    return Get-ChildItem (Join-Path $repoRoot ($module + '/target/' + $module + '-*.jar')) |
        Where-Object { $_.Name -notlike '*.original' } | Select-Object -First 1
}

$gatewayJar = Find-Jar 'aihub-gateway'
$ragJar = Find-Jar 'aihub-rag'
if (-not $gatewayJar -or -not $ragJar) { throw 'jar 缺失，请先执行: mvn -B -ntp package -DskipTests' }

$java = 'java'
if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
    $java = Join-Path $env:JAVA_HOME 'bin\java.exe'
}

# 1. 启动两个进程（API Key 只存在于本进程环境）
$env:DASHSCOPE_API_KEY = $ApiKey
$env:AIHUB_API_KEY = 'sk-aihub-local-dev'
$gw = Start-Process -FilePath $java -ArgumentList @('-jar', $gatewayJar.FullName, "--server.port=$GatewayPort") -PassThru -WindowStyle Hidden
$rag = Start-Process -FilePath $java -ArgumentList @('-jar', $ragJar.FullName, "--server.port=$RagPort") -PassThru -WindowStyle Hidden

$gwBase = "http://localhost:$GatewayPort"
$ragBase = "http://localhost:$RagPort"

function Wait-Healthy([string]$name, [string]$base) {
    for ($i = 0; $i -lt 40; $i++) {
        Start-Sleep -Seconds 2
        try {
            $h = Invoke-RestMethod ($base + '/actuator/health') -TimeoutSec 3
            if ($h.status -eq 'UP') { Write-Host "[PASS] $name 启动: $base"; return $true }
        } catch { }
    }
    Write-Host "[FAIL] $name 80s 内未启动"
    return $false
}

function Post-Json([string]$url, [string]$jsonBody) {
    $f = Join-Path $env:TEMP ('aihub-req-' + [guid]::NewGuid().ToString('N') + '.json')
    [System.IO.File]::WriteAllText($f, $jsonBody, $utf8)
    try {
        return curl.exe -s -X POST $url -H "Content-Type: application/json" --data-binary "@$f"
    } finally {
        Remove-Item $f -ErrorAction SilentlyContinue
    }
}

try {
    $gwUp = Wait-Healthy '网关' $gwBase
    $ragUp = Wait-Healthy 'RAG' $ragBase
    if (-not ($gwUp -and $ragUp)) { throw '服务启动失败' }

    # 2. 创建知识库
    $kbJson = Post-Json "$ragBase/v1/kb" '{"name":"冒烟测试知识库"}' | ConvertFrom-Json
    $kbId = $kbJson.id
    Write-Host "[PASS] 知识库创建: $kbId"

    # 3. 文档入库（读仓库样例文档）
    $samplePath = Join-Path $repoRoot 'docs/sample/运维知识样例.md'
    $content = [System.IO.File]::ReadAllText($samplePath)
    $reqObj = @{ title = '运维知识样例.md'; content = $content }
    $docJson = Post-Json "$ragBase/v1/kb/$kbId/documents/text" ($reqObj | ConvertTo-Json) | ConvertFrom-Json
    $docId = $docJson.id
    Write-Host "文档入库中: $docId"

    # 4. 轮询状态直到 READY（上限 120s）
    $ready = $false
    for ($i = 0; $i -lt 40; $i++) {
        Start-Sleep -Seconds 3
        $d = Invoke-RestMethod "$ragBase/v1/kb/$kbId/documents/$docId" -TimeoutSec 5
        Write-Host ("  状态: " + $d.status)
        if ($d.status -eq 'READY') { $ready = $true; break }
        if ($d.status -eq 'FAILED') { throw ("入库失败: " + $d.error) }
    }
    if (-not $ready) { throw '入库 120s 未完成' }
    Write-Host ("[PASS] 文档入库完成, 切片数: " + $d.chunkCount)

    # 5. 非流式问答（校验答案 + 引用溯源）
    $chatReqObj = @{ question = 'E203 告警表示什么问题？应该怎么处理？'; stream = $false }
    $ans = Post-Json "$ragBase/v1/kb/$kbId/chat" ($chatReqObj | ConvertTo-Json) | ConvertFrom-Json
    $answerText = $ans.answer
    $srcCount = @($ans.sources).Count
    Write-Host ('答案: ' + $answerText)
    Write-Host ('引用数: ' + $srcCount + ' | 首引用: ' + $ans.sources[0].docName + ' | ' + $ans.sources[0].titlePath)
    if ($answerText -match '冷却水泵' -and $srcCount -ge 1) {
        Write-Host '[PASS] RAG 非流式问答: 命中样例事实且带引用'
    } else {
        Write-Host '[FAIL] RAG 非流式问答: 答案或引用不符合预期'
    }

    # 6. 流式问答（校验 sources 事件 + [DONE]）
    $streamReqObj = @{ question = '传感器离线了怎么办？'; stream = $true }
    $sf = Join-Path $env:TEMP ('aihub-chat-' + [guid]::NewGuid().ToString('N') + '.json')
    [System.IO.File]::WriteAllText($sf, ($streamReqObj | ConvertTo-Json), $utf8)
    $out = curl.exe -N -s -X POST "$ragBase/v1/kb/$kbId/chat" -H "Content-Type: application/json" --data-binary "@$sf"
    Remove-Item $sf -ErrorAction SilentlyContinue
    $hasSources = [bool]($out | Where-Object { $_ -match '^event:resources$|^event:sources$' })
    $chunkCount = @($out | Where-Object { $_ -match '^data:' -and $_ -notmatch '\[DONE\]' }).Count
    $hasDone = [bool]($out | Where-Object { $_ -match '\[DONE\]' })
    Write-Host ("流式: sources事件=" + $hasSources + " chunks=" + $chunkCount + " done=" + $hasDone)
    if ($hasSources -and $chunkCount -gt 0 -and $hasDone) {
        Write-Host '[PASS] RAG 流式问答: sources 事件 + 正文流 + [DONE] 齐备'
    } else {
        Write-Host '[FAIL] RAG 流式问答: SSE 事件结构不完整'
    }
}
finally {
    foreach ($p in @($gw, $rag)) {
        if ($p -and -not $p.HasExited) { Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue }
    }
    Get-ChildItem "$env:TEMP\aihub-req-*.json", "$env:TEMP\aihub-chat-*.json" -ErrorAction SilentlyContinue |
        Remove-Item -ErrorAction SilentlyContinue
}
