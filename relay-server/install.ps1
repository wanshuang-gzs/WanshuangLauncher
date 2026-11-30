# 晚霜联机中继服务器 · Windows 一键安装
# 以管理员身份打开 PowerShell 运行：
# irm https://raw.githubusercontent.com/wanshuang-gzs/WanshuangLauncher/main/relay-server/install.ps1 | iex
# 安装过程中会提示输入旧版短信 API Key，可跳过；账号登录/绑定只需要服务地址。

$ErrorActionPreference = 'Stop'

$Raw = if ($env:WSL_RELAY_RAW) { $env:WSL_RELAY_RAW } else { 'https://raw.githubusercontent.com/wanshuang-gzs/WanshuangLauncher/main/relay-server' }
$Dir = if ($env:WSL_RELAY_DIR) { $env:WSL_RELAY_DIR } else { Join-Path $env:ProgramData 'WanshuangRelay' }
$HttpPort = if ($env:WSL_RELAY_HTTP_PORT) { $env:WSL_RELAY_HTTP_PORT } else { '6666' }
$TcpPort = if ($env:WSL_RELAY_TCP_PORT) { $env:WSL_RELAY_TCP_PORT } else { '6667' }
$SmsUrl = if ($env:WSL_SMS_URL) { $env:WSL_SMS_URL } else { 'http://43.108.54.93:6666' }
$SmsKey = $env:WSL_SMS_API_KEY
$TaskName = 'WanshuangRelay'

$isAdmin = ([Security.Principal.WindowsPrincipal] [Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) {
  Write-Host '请以管理员身份运行 PowerShell 后再执行本脚本。' -ForegroundColor Red
  exit 1
}

if (-not $SmsKey) {
  try {
    $secure = Read-Host '请输入旧版短信 API Key（账号绑定不需要，直接回车跳过）' -AsSecureString
    if ($secure.Length -gt 0) {
      $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
      try { $SmsKey = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr) }
      finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr) }
    }
  } catch { $SmsKey = $null }
}

Write-Host '==> 检查 Node.js ...'
$nodeCmd = Get-Command node -ErrorAction SilentlyContinue
$needNode = $true
if ($nodeCmd) {
  $major = & node -p "process.versions.node.split('.')[0]"
  if ([int]$major -ge 18) { $needNode = $false }
}
if ($needNode) {
  Write-Host '==> 未检测到 Node.js 18+，尝试通过 winget 安装 ...'
  if (Get-Command winget -ErrorAction SilentlyContinue) {
    winget install --id OpenJS.NodeJS.LTS -e --accept-source-agreements --accept-package-agreements
    $env:Path = [System.Environment]::GetEnvironmentVariable('Path', 'Machine') + ';' + [System.Environment]::GetEnvironmentVariable('Path', 'User')
    $nodeCmd = Get-Command node -ErrorAction SilentlyContinue
  }
  if (-not $nodeCmd) {
    Write-Host '无法自动安装 Node.js，请先从 https://nodejs.org 安装 Node.js 18+ 后重试。' -ForegroundColor Red
    exit 1
  }
}
$nodePath = (Get-Command node).Source
Write-Host "==> Node.js: $(& node -v)"

Write-Host '==> 安装服务端程序 ...'
New-Item -ItemType Directory -Force -Path (Join-Path $Dir 'data') | Out-Null
$localServer = if ($PSScriptRoot) { Join-Path $PSScriptRoot 'server.js' } else { '' }
if ($localServer -and (Test-Path $localServer)) {
  Copy-Item $localServer (Join-Path $Dir 'server.js') -Force
} else {
  Invoke-WebRequest -Uri "$Raw/server.js" -OutFile (Join-Path $Dir 'server.js') -UseBasicParsing
}

Write-Host '==> 注册开机自启任务 ...'
$cmdFile = Join-Path $Dir 'start-relay.cmd'
$keyFile = Join-Path $Dir 'data\sms.key'
if ($SmsKey) {
  Set-Content -Path $keyFile -Value $SmsKey -NoNewline -Encoding ASCII
  icacls $keyFile /inheritance:r /grant:r '*S-1-5-18:(R)' '*S-1-5-32-544:(R)' | Out-Null
}
$cmdLines = @(
  '@echo off',
  "set WSL_RELAY_DATA=$Dir\data",
  "set WSL_RELAY_HTTP_PORT=$HttpPort",
  "set WSL_RELAY_TCP_PORT=$TcpPort",
  "set WSL_SMS_URL=$SmsUrl"
)
if (Test-Path $keyFile) { $cmdLines += 'for /f "usebackq delims=" %%a in ("' + $keyFile + '") do set "WSL_SMS_API_KEY=%%a"' }
$cmdLines += "`"$nodePath`" `"$(Join-Path $Dir 'server.js')`""
Set-Content -Path $cmdFile -Value $cmdLines -Encoding ASCII
$action = New-ScheduledTaskAction -Execute 'cmd.exe' -Argument "/c `"$cmdFile`"" -WorkingDirectory $Dir
$trigger = New-ScheduledTaskTrigger -AtStartup
$principal = New-ScheduledTaskPrincipal -UserId 'SYSTEM' -LogonType ServiceAccount -RunLevel Highest
Register-ScheduledTask -TaskName $TaskName -Action $action -Trigger $trigger -Principal $principal -Force | Out-Null

Write-Host '==> 放行防火墙端口 ...'
foreach ($p in @($HttpPort, $TcpPort)) {
  New-NetFirewallRule -DisplayName "Wanshuang Relay $p" -Direction Inbound -Protocol TCP -LocalPort $p -Action Allow -ErrorAction SilentlyContinue | Out-Null
}

Stop-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue
Start-ScheduledTask -TaskName $TaskName
Start-Sleep -Seconds 3

$logFile = Join-Path $Dir 'data\startup.log'
Write-Host ''
Write-Host '==> 部署完成！服务器信息：'
if (Test-Path $logFile) {
  Get-Content $logFile -Tail 20
} else {
  Write-Host '启动日志暂未生成，请稍候查看：' $logFile
}

Write-Host ''
Write-Host "管理后台：http://本机IP:$HttpPort"
Write-Host "短信服务：$SmsUrl"
if (Test-Path $keyFile) {
  Write-Host "短信 Key：已写入 $keyFile（仅 SYSTEM/管理员可读）"
} else {
  Write-Host '短信 Key：未配置，验证码将打印在服务日志中'
}
Write-Host "请确保防火墙/安全组已放行 TCP $HttpPort 与 TCP $TcpPort。"
Write-Host "忘记临时密码可执行：node `"$Dir\server.js`" --reset-password"
