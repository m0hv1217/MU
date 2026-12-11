# 目-MU · 查看手机（电脑侧入口）
# 由「查看手机.cmd」调用；也可以单独运行：
#   powershell -NoProfile -ExecutionPolicy Bypass -File 工具-查看手机.ps1
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$configPath = Join-Path $here '手机地址.txt'

function Read-SavedAddress {
    if (Test-Path $configPath) {
        $line = (Get-Content $configPath -Encoding UTF8 | Where-Object { $_.Trim() } | Select-Object -First 1)
        if ($line) { return $line.Trim() }
    }
    return $null
}

function Save-Address($address) {
    try { Set-Content -Path $configPath -Value $address -Encoding UTF8 } catch { }
}

$address = Read-SavedAddress
if (-not $address) {
    Write-Host '第一次使用，请填一次手机的共享地址。' -ForegroundColor Cyan
    Write-Host '在手机 App 的「互联」页能看到，例如：http://192.168.x.x:8899'
    $input = Read-Host '手机地址'
    if (-not $input) { Write-Host '没填地址，退出。' -ForegroundColor Yellow; exit 1 }
    $address = $input.Trim()
    Save-Address $address
}

if ($address -notmatch '^https?://') { $address = "http://$address" }
$helloUrl = ($address.TrimEnd('/')) + '/api/v1/hello'

Write-Host ''
Write-Host "正在连接 $helloUrl …" -ForegroundColor DarkGray
try {
    $resp = Invoke-WebRequest -Uri $helloUrl -TimeoutSec 8 -UseBasicParsing
} catch {
    Write-Host ''
    Write-Host '连不上这台手机。常见原因：' -ForegroundColor Yellow
    Write-Host '  1) 手机上的「共享」开关没开（互联页里打开）'
    Write-Host '  2) 手机和电脑不在同一个 Wi-Fi'
    Write-Host '  3) 地址或端口变了（共享关掉再开会换端口）'
    Write-Host ''
    Write-Host '想换地址：删掉本文件夹里的「手机地址.txt」再运行一次。'
    exit 1
}

$json = $resp.Content | ConvertFrom-Json

function YesNo($v) { if ($v) { '有' } else { '没有' } }

Write-Host ''
Write-Host '=========== 手机状态 ===========' -ForegroundColor Green
Write-Host ("设备        : {0}   （编号 {1}）" -f $json.name, $json.id)
$ai = $json.caps.ai
if ($ai) {
    $modeText = switch ($ai.captureMode) {
        'vision' { '只看（不带声音）' }
        'audio'  { '只听（不拍画面）' }
        default  { '视听（画面 + 声音）' }
    }
    Write-Host ("采集模式    : {0}" -f $modeText)
    Write-Host ("智能分析    : {0}" -f $(if ($ai.aiEnabled) { '开' } else { '关' }))
    Write-Host ("模型        : 人数 {0} · 人脸 {1} · 声纹 {2}" -f (YesNo $ai.models.yolo), (YesNo $ai.models.face), (YesNo $ai.models.voiceprint))
    Write-Host ("白名单      : 人脸 {0} 人 · 声音 {1} 人" -f $ai.whitelist.faces, $ai.whitelist.voices)
    $providesZh = @()
    foreach ($p in $ai.provides) {
        $providesZh += switch ($p) {
            'video'        { '录像' }
            'audio'        { '录音' }
            'personCount'  { '数人' }
            'faceCount'    { '数脸' }
            'faceName'     { '认人' }
            'speakerPrint' { '声纹特征' }
            'speakerName'  { '认声音' }
            default        { $p }
        }
    }
    Write-Host ("能提供      : {0}" -f ($providesZh -join '、'))
    if ($null -ne $ai.events) { Write-Host ("已有记录    : {0} 条" -f $ai.events) }
} else {
    Write-Host '这台手机的版本较旧，没有能力声明（升级到新版就能看到）。' -ForegroundColor Yellow
}

$free = [double]$json.caps.storage.freeBytes
if ($free -gt 0) {
    $unit = 'GB'
    $value = $free / 1GB
    if ($value -lt 1) { $unit = 'MB'; $value = $free / 1MB }
    Write-Host ("剩余空间    : {0:N1} {1}" -f $value, $unit)
}
$res = $json.caps.camera.resolutions
if ($res) { Write-Host ("摄像头档位  : {0} 种（最大 {1}×{2}）" -f $res.Count, $res[0].w, $res[0].h) }
Write-Host ("网页共享    : {0}" -f $address)
Write-Host '================================' -ForegroundColor Green
Write-Host ''
Write-Host '想在浏览器里下载手机录的东西：把上面的共享地址粘到浏览器，手机屏幕上会显示配对码。'
Write-Host '这个窗口可以直接关掉。'
