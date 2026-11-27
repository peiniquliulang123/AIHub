# AIHub 网关端到端冒烟测试
# 用法（在仓库根目录执行，PowerShell 5.1 / 7 均兼容）：
#   powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test.ps1 -ApiKey sk-你的百炼Key
# 前置：先构建 jar：mvn -pl aihub-gateway package -DskipTests
# 流程：启动网关 -> 鉴权 401 测试 -> SSE 流式测试 -> 非流式测试 -> 自动关闭

param(
    [Parameter(Mandatory = $true)][string]$ApiKey,
    [string]$Port = '18080'
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot

# 1. 定位 fat jar
$jar = Get-ChildItem (Join-Path $repoRoot 'aihub-gateway/target/aihub-gateway-*.jar') |
    Where-Object { $_.Name -notlike '*.original' } | Select-Object -First 1
if (-not $jar) { throw '未找到 jar，请先执行: mvn -pl aihub-gateway package -DskipTests' }

# 2. 准备环境变量（API Key 只存在于本进程环境，不落盘、不进 Git）
$env:DASHSCOPE_API_KEY = $ApiKey
$env:AIHUB_API_KEY = 'sk-aihub-local-dev'

# 3. 启动网关（优先 JAVA_HOME，PATH 里的 java 可能是 1.8）
$java = 'java'
if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
    $java = Join-Path $env:JAVA_HOME 'bin\java.exe'
}
$proc = Start-Process -FilePath $java `
    -ArgumentList @('-jar', $jar.FullName, "--server.port=$Port") `
    -PassThru -WindowStyle Hidden

$base = "http://localhost:$Port"
$utf8 = New-Object System.Text.UTF8Encoding($false)

function New-Body([string]$json) {
    $p = Join-Path $env:TEMP ('aihub-body-' + [guid]::NewGuid().ToString('N') + '.json')
    [System.IO.File]::WriteAllText($p, $json, $utf8)
    return $p
}

try {
    # 4. 等待健康检查
    $up = $false
    for ($i = 0; $i -lt 30; $i++) {
        Start-Sleep -Seconds 2
        try {
            $h = Invoke-RestMethod "$base/actuator/health" -TimeoutSec 3
            if ($h.status -eq 'UP') { $up = $true; break }
        } catch { }
    }
    if (-not $up) { throw '网关 60s 内未启动' }
    Write-Host "[PASS] 网关启动: $base"

    # 5. 测试 A：无 Authorization -> 401
    $codeA = try {
        (Invoke-WebRequest "$base/v1/chat/completions" -Method Post -ContentType 'application/json' `
            -Body '{}' -UseBasicParsing).StatusCode
    } catch { [int]$_.Exception.Response.StatusCode }
    if ($codeA -eq 401) { Write-Host '[PASS] 鉴权拦截: 未带 key 返回 401' }
    else { Write-Host "[FAIL] 鉴权拦截: 期望 401 实际 $codeA" }

    # 6. 测试 B：SSE 流式（逐 chunk 解析，拼接 delta.content）
    $streamBodyFile = New-Body '{"model":"qwen-plus","stream":true,"max_tokens":64,"messages":[{"role":"user","content":"用一句话介绍你自己"}]}'
    $out = curl.exe -N -s -X POST "$base/v1/chat/completions" `
        -H 'Content-Type: application/json' -H 'Authorization: Bearer sk-aihub-local-dev' `
        --data-binary "@$streamBodyFile"
    $chunks = @($out | Where-Object { $_ -match '^data:' -and $_ -notmatch '\[DONE\]' })
    $done = [bool]($out | Where-Object { $_ -match '\[DONE\]' })
    $content = ''
    foreach ($c in $chunks) {
        $json = ($c -replace '^data:\s*', '') | ConvertFrom-Json
        if ($json.choices -and $json.choices[0].delta.content) {
            $content += $json.choices[0].delta.content
        }
    }
    if ($chunks.Count -gt 0 -and $done) {
        Write-Host "[PASS] SSE 流式: $($chunks.Count) 个 chunk + [DONE]，回答: $content"
    } else {
        Write-Host "[FAIL] SSE 流式: chunks=$($chunks.Count) done=$done 原始输出如下"
        $out | Select-Object -First 5
    }

    # 7. 测试 C：非流式
    $syncBodyFile = New-Body '{"model":"qwen-plus","stream":false,"max_tokens":64,"messages":[{"role":"user","content":"用一句话介绍你自己"}]}'
    $resp = curl.exe -s -X POST "$base/v1/chat/completions" `
        -H 'Content-Type: application/json' -H 'Authorization: Bearer sk-aihub-local-dev' `
        --data-binary "@$syncBodyFile" | ConvertFrom-Json
    if ($resp.choices) {
        Write-Host "[PASS] 非流式: 回答=$($resp.choices[0].message.content) usage=in:$($resp.usage.prompt_tokens)/out:$($resp.usage.completion_tokens) model=$($resp.model)"
    } else {
        Write-Host "[FAIL] 非流式: 响应=$($resp | ConvertTo-Json -Depth 5 -Compress)"
    }
}
finally {
    if ($proc -and -not $proc.HasExited) { Stop-Process -Id $proc.Id -Force }
    Get-ChildItem "$env:TEMP\aihub-body-*.json" -ErrorAction SilentlyContinue | Remove-Item -ErrorAction SilentlyContinue
}
