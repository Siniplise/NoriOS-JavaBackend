# start.ps1 — Nori 后端启动器（Windows PowerShell 5.1 / PowerShell 7）
# 功能：
#   1) 检查 Java/JDK：开发版（Gradle bootRun）需要 JDK 25，运行 release jar 需要 JDK 21+；缺失时给出下载引导
#   2) 读写 config/nori-backend.json 与 .env（DeepSeek / Inworld TTS / 阿里云百炼 TTS / 端口），修改前自动备份
#   3) 启动开发版（gradlew.bat --offline bootRun）或正式版（release jar）
# 本文件以 UTF-8 + BOM 保存，兼容 Windows PowerShell 5.1 读取中文。
# 注意：本脚本与 start.sh 的功能一一对应；Linux/macOS 请用 ./start.sh。

$ErrorActionPreference = 'Stop'
$script:Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$script:ConfigFile = Join-Path $script:Root 'config\nori-backend.json'
$script:DefaultConfig = Join-Path $script:Root 'src\main\resources\config\nori-backend.json'
$script:EnvFile = Join-Path $script:Root '.env'
$script:BackupDir = Join-Path $script:Root 'backups'

# ---------- 输出辅助 ----------
function Write-Ok([string]$msg) { Write-Host $msg -ForegroundColor Green }
function Write-WarnMsg([string]$msg) { Write-Host $msg -ForegroundColor Yellow }
function Write-ErrMsg([string]$msg) { Write-Host $msg -ForegroundColor Red }
function Write-InfoMsg([string]$msg) { Write-Host $msg -ForegroundColor Cyan }
function Write-DimMsg([string]$msg) { Write-Host $msg -ForegroundColor DarkGray }
function Show-Header([string]$title) {
  Write-Host ''
  Write-Host ('═' * 3 + ' ' + $title + ' ' + '═' * 3) -ForegroundColor Cyan
  Write-Host ''
}
function Pause-Menu {
  $null = Read-Host -Prompt '回车继续'
}

# ---------- JSON 配置（深合并 + 原子写） ----------
function ConvertTo-HashDeep($obj) {
  if ($null -eq $obj) { return $null }
  if ($obj -is [System.Collections.IDictionary]) {
    $h = @{}
    foreach ($k in @($obj.Keys)) { $h[[string]$k] = ConvertTo-HashDeep $obj[$k] }
    return $h
  }
  if ($obj -is [System.Management.Automation.PSCustomObject]) {
    $h = @{}
    foreach ($p in $obj.PSObject.Properties) { $h[$p.Name] = ConvertTo-HashDeep $p.Value }
    return $h
  }
  return $obj
}

function Read-JsonFile([string]$path) {
  if (-not (Test-Path -LiteralPath $path)) { return $null }
  $raw = [System.IO.File]::ReadAllText($path, [System.Text.Encoding]::UTF8)
  if ([string]::IsNullOrWhiteSpace($raw)) { return $null }
  try { $obj = $raw | ConvertFrom-Json } catch { Write-WarnMsg "读取 JSON 失败：$($path)：$($_.Exception.Message)"; return $null }
  return ConvertTo-HashDeep $obj
}

function Merge-Hash([System.Collections.IDictionary]$base, [System.Collections.IDictionary]$over) {
  foreach ($k in @($over.Keys)) {
    if ($over[$k] -is [System.Collections.IDictionary]) {
      if (-not ($base[$k] -is [System.Collections.IDictionary])) { $base[$k] = @{} }
      Merge-Hash $base[$k] $over[$k]
    } else {
      $base[$k] = $over[$k]
    }
  }
}

function Get-Config {
  $cfg = Read-JsonFile $script:DefaultConfig
  if ($null -eq $cfg) { $cfg = @{} }
  $local = Read-JsonFile $script:ConfigFile
  if ($null -ne $local) { Merge-Hash $cfg $local }
  return $cfg
}

function Save-Config([System.Collections.IDictionary]$cfg) {
  $dir = Split-Path -Parent $script:ConfigFile
  if (-not (Test-Path -LiteralPath $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
  if (Test-Path -LiteralPath $script:ConfigFile) {
    $bdir = Join-Path $script:BackupDir 'config'
    if (-not (Test-Path -LiteralPath $bdir)) { New-Item -ItemType Directory -Force -Path $bdir | Out-Null }
    $stamp = (Get-Date).ToString('yyyyMMdd-HHmmss')
    $bak = Join-Path $bdir ("nori-backend.json.before-launcher-" + $stamp)
    Copy-Item -LiteralPath $script:ConfigFile -Destination $bak -Force
    Write-DimMsg "  已备份: $bak"
  }
  $json = $cfg | ConvertTo-Json -Depth 20
  $tmp = $script:ConfigFile + '.tmp'
  [System.IO.File]::WriteAllText($tmp, $json, (New-Object System.Text.UTF8Encoding($false)))
  Move-Item -LiteralPath $tmp -Destination $script:ConfigFile -Force
}

function Get-Deep($obj, [string]$path) {
  $cur = $obj
  foreach ($seg in $path.Split('.')) {
    if ($cur -is [System.Collections.IDictionary]) {
      if (-not $cur.Contains($seg)) { return $null }
      $cur = $cur[$seg]
    } else {
      return $null
    }
  }
  return $cur
}

function Set-Deep($obj, [string]$path, $value) {
  $segs = $path.Split('.')
  $cur = $obj
  for ($i = 0; $i -lt $segs.Count - 1; $i++) {
    $s = $segs[$i]
    if (-not ($cur -is [System.Collections.IDictionary]) -or -not ($cur[$s] -is [System.Collections.IDictionary])) { $cur[$s] = @{} }
    $cur = $cur[$s]
  }
  $cur[$segs[$segs.Count - 1]] = $value
}

function Get-CfgValue([string]$path) {
  $v = Get-Deep (Get-Config) $path
  if ($null -eq $v) { return '' }
  return [string]$v
}

$script:IntFields = @{ 'ports.game' = $true; 'ports.admin' = $true }
$script:FloatFields = @('tts.inworld.speakingRate', 'tts.inworld.temperature', 'tts.bailian.rate', 'tts.bailian.pitch', 'tts.bailian.volume')

function Set-ConfigValue([string]$path, [string]$raw) {
  $raw = $raw.Trim()
  $val = $raw
  if ($script:IntFields.ContainsKey($path)) {
    $n = 0
    if (-not [int]::TryParse($raw, [ref]$n) -or $n -lt 1 -or $n -gt 65535) {
      Write-ErrMsg '保存失败：端口需要在 1-65535 之间'
      return
    }
    $val = [int]$n
  } elseif ($script:FloatFields -contains $path) {
    $d = 0.0
    if (-not [double]::TryParse($raw, [ref]$d)) {
      Write-ErrMsg '保存失败：需要一个数字'
      return
    }
    $val = [double]$d
  }
  $cfg = Get-Config
  Set-Deep $cfg $path $val
  try { Save-Config $cfg } catch { Write-ErrMsg "保存失败：$($_.Exception.Message)"; return }
  if ($val -is [string] -and $val -eq '') { Write-OkMsg "已保存：$($path) = （空）" } else { Write-OkMsg "已保存：$($path) = $($val)" }
}
function Write-OkMsg([string]$m) { Write-Ok $m }

# ---------- .env 操作 ----------
function Read-EnvLines {
  if (-not (Test-Path -LiteralPath $script:EnvFile)) { return @() }
  return @([System.IO.File]::ReadAllLines($script:EnvFile, [System.Text.Encoding]::UTF8))
}

function Get-EnvFromFile([string]$key) {
  foreach ($line in (Read-EnvLines)) {
    if ($line -match ('^\s*' + [regex]::Escape($key) + '\s*=(.*)$')) { return $Matches[1].Trim() }
  }
  return $null
}

function Test-EnvPresent([string]$key) {
  $v = [Environment]::GetEnvironmentVariable($key)
  if (-not [string]::IsNullOrEmpty($v)) { return $true }
  $f = Get-EnvFromFile $key
  return (-not [string]::IsNullOrEmpty($f))
}

function Backup-EnvFile {
  if (-not (Test-Path -LiteralPath $script:EnvFile)) { return }
  if (-not (Test-Path -LiteralPath $script:BackupDir)) { New-Item -ItemType Directory -Force -Path $script:BackupDir | Out-Null }
  $stamp = (Get-Date).ToString('yyyyMMdd-HHmmss')
  $bak = Join-Path $script:BackupDir ('.env.before-launcher-' + $stamp)
  Copy-Item -LiteralPath $script:EnvFile -Destination $bak -Force
  Write-DimMsg "  已备份: $bak"
}

function Set-EnvFileValue([string]$key, [string]$val) {
  if ($val -match '[\r\n]') { Write-ErrMsg '保存失败：值不能包含换行'; return $false }
  $lines = @(Read-EnvLines)
  if (Test-Path -LiteralPath $script:EnvFile) { Backup-EnvFile }
  $found = $false
  $out = New-Object System.Collections.ArrayList
  foreach ($line in $lines) {
    if ($line -match ('^\s*' + [regex]::Escape($key) + '\s*=')) {
      [void]$out.Add($key + '=' + $val)
      $found = $true
    } else {
      [void]$out.Add($line)
    }
  }
  if (-not $found) { [void]$out.Add($key + '=' + $val) }
  $text = (@($out) -join [string][char]10) + [string][char]10
  $tmp = $script:EnvFile + '.tmp'
  [System.IO.File]::WriteAllText($tmp, $text, (New-Object System.Text.UTF8Encoding($false)))
  Move-Item -LiteralPath $tmp -Destination $script:EnvFile -Force
  return $true
}

function Import-DotEnv {
  foreach ($line in (Read-EnvLines)) {
    if ($line -match '^\s*#') { continue }
    if ($line -match '^\s*$') { continue }
    if ($line -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=(.*)$') {
      $k = $Matches[1]
      $v = $Matches[2].Trim()
      if ($v.Length -ge 2) {
        if (($v.StartsWith('"') -and $v.EndsWith('"')) -or ($v.StartsWith("'") -and $v.EndsWith("'"))) { $v = $v.Substring(1, $v.Length - 2) }
      }
      $v = $v.Replace('$PROJECT_DIR$', $script:Root)
      if ([string]::IsNullOrEmpty([Environment]::GetEnvironmentVariable($k))) { [Environment]::SetEnvironmentVariable($k, $v, 'Process') }
    }
  }
}

function Get-KeyEnvName([string]$path, [string]$defaultName) {
  $n = Get-CfgValue $path
  if ([string]::IsNullOrWhiteSpace($n)) { return $defaultName }
  return $n
}

function Set-Secret([string]$keyName, [string]$label) {
  $st = if (Test-EnvPresent $keyName) { '已设置' } else { '未设置' }
  Write-Host "  当前 $($keyName)：$($st)"
  $sec = Read-Host -Prompt "输入 $($label)（不回显，直接回车跳过）" -AsSecureString
  if ($null -eq $sec) { Write-WarnMsg '  已跳过'; return }
  $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($sec)
  try { $val = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr) } finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr) }
  if ([string]::IsNullOrEmpty($val)) { Write-WarnMsg '  已跳过（没有输入）'; return }
  if (Set-EnvFileValue $keyName $val) {
    [Environment]::SetEnvironmentVariable($keyName, $val, 'Process')
    Write-Ok "  已写入 .env：$($keyName)"
  }
}

function Edit-Text([string]$label, [string]$path, [string]$current) {
  $curTxt = if ([string]::IsNullOrEmpty($current)) { '（空）' } else { $current }
  Write-Host "  当前 $($label)：$($curTxt)"
  $answer = Read-Host -Prompt "新的 $($label)（回车保留，输入 - 清空）"
  if ([string]::IsNullOrEmpty($answer)) { Write-DimMsg '  已保留'; return }
  if ($answer -eq '-') { $answer = '' }
  Set-ConfigValue $path $answer
}

# ---------- Java / JDK 检测 ----------
function Get-JavaMajorFromExe([string]$exe) {
  $ErrorActionPreference = 'Continue'
  try { $out = (& $exe -version 2>&1 | Out-String) } catch { return 0 }
  $m = [regex]::Match($out, 'version "(\d+)(?:\.(\d+))?')
  if (-not $m.Success) { return 0 }
  $maj = [int]$m.Groups[1].Value
  if ($maj -eq 1 -and $m.Groups[2].Success) { $maj = [int]$m.Groups[2].Value }
  return $maj
}

function Find-Jdk25Home {
  $pats = New-Object System.Collections.ArrayList
  if ($env:JAVA_HOME) { [void]$pats.Add($env:JAVA_HOME) }
  $homeDir = $env:USERPROFILE
  if ($homeDir) {
    foreach ($p in @(
        (Join-Path $homeDir '.jdks\jdk-25*'),
        (Join-Path $homeDir '.jdks\25*'),
        (Join-Path $homeDir 'sdkman\candidates\java\25*'),
        (Join-Path $homeDir 'sdkman\candidates\java\*-25*')
      )) { [void]$pats.Add($p) }
  }
  $pf = [Environment]::GetFolderPath('ProgramFiles')
  if ($pf) {
    foreach ($p in @(
        (Join-Path $pf 'Java\jdk-25*'),
        (Join-Path $pf 'Eclipse Adoptium\jdk-25*'),
        (Join-Path $pf 'Microsoft\jdk-25*'),
        (Join-Path $pf 'Zulu\zulu-25*')
      )) { [void]$pats.Add($p) }
  }
  $lad = $env:LOCALAPPDATA
  if ($lad) {
    foreach ($p in @(
        (Join-Path $lad 'Programs\Eclipse Adoptium\jdk-25*'),
        (Join-Path $lad 'Programs\Microsoft\jdk-25*')
      )) { [void]$pats.Add($p) }
  }
  foreach ($pat in $pats) {
    $dirs = @()
    if ($pat -match '[\*\?]') {
      $dirs = @(Get-ChildItem -Path $pat -Directory -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName })
    } elseif (Test-Path -LiteralPath $pat) {
      $dirs = @($pat)
    }
    foreach ($d in $dirs) {
      $exe = Join-Path $d 'bin\java.exe'
      if (Test-Path -LiteralPath $exe) {
        if ((Get-JavaMajorFromExe $exe) -eq 25) { return $d }
      }
    }
  }
  return ''
}

function Update-JavaInfo {
  $script:JavaMajor = 0
  $script:JavaExe = ''
  $script:Jdk25Home = ''
  $cmd = Get-Command java -ErrorAction SilentlyContinue
  if ($cmd) {
    $script:JavaExe = $cmd.Source
    $script:JavaMajor = Get-JavaMajorFromExe $script:JavaExe
  }
  if ($script:JavaMajor -eq 0 -and $env:JAVA_HOME) {
    $exe = Join-Path $env:JAVA_HOME 'bin\java.exe'
    if (Test-Path -LiteralPath $exe) {
      $m = Get-JavaMajorFromExe $exe
      if ($m -gt 0) { $script:JavaMajor = $m; $script:JavaExe = $exe }
    }
  }
  $j = Find-Jdk25Home
  if ($j) { $script:Jdk25Home = $j }
}

function Show-JavaStatus {
  if ($script:JavaMajor -gt 0) {
    Write-Host "  Java：$($script:JavaExe)（版本 $($script:JavaMajor)）"
  } else {
    Write-WarnMsg '  Java：未检测到（PATH 与 JAVA_HOME 都没有 java）'
  }
  if ($script:Jdk25Home) {
    Write-Host "  JDK 25 工具链：$($script:Jdk25Home)（开发版会用这个 JAVA_HOME 启动 Gradle）"
  } else {
    Write-WarnMsg '  JDK 25 工具链：未找到（开发版需要 JDK 25）'
  }
}

function Show-JdkGuide {
  Clear-Host
  Show-Header 'JDK 安装引导（Windows）'
  $osName = [System.Environment]::OSVersion.VersionString
  Write-Host "  系统：$($osName)   架构：$($env:PROCESSOR_ARCHITECTURE)"
  Write-Host ''
  Write-Host '  1) Adoptium Temurin（推荐，开源免费）：'
  Write-Host '       https://adoptium.net/temurin/releases/?version=25'
  Write-Host '       选择 OS=Windows、Architecture=x64、Package Type=JDK、Version=25，下载 .msi'
  Write-Host '       安装时勾选 "Set JAVA_HOME variable" 与 "Add to PATH"'
  Write-Host ''
  Write-Host '  2) 或用 winget（有管理员权限时）：'
  Write-Host '       winget install EclipseAdoptium.Temurin.25.JDK'
  Write-Host '     （弹出 UAC 时点「是」；没有管理员权限就用解压版放到自己的目录，见下）'
  Write-Host ''
  Write-Host '  3) 没有管理员权限时：下载 .zip 版，解压到 %USERPROFILE%\.jdks\jdk-25（本脚本会自动找到它）'
  Write-Host '       然后在当前 PowerShell 临时设置：'
  Write-Host '         $env:JAVA_HOME = "$env:USERPROFILE\.jdks\jdk-25"'
  Write-Host '         $env:Path = "$env:JAVA_HOME\bin;" + $env:Path'
  Write-Host ''
  Write-Host '  4) 备选：Microsoft OpenJDK'
  Write-Host '       https://learn.microsoft.com/java/openjdk/download'
  Write-Host ''
  Write-Host '  装完请重开终端（或重新运行 start.bat），再回到本脚本菜单 7 启动开发版。'
  Write-Host '  验证：java -version 应显示 25.x（run release jar 需要 21+）。'
  Write-Host ''
  Pause-Menu
}

# ---------- 菜单 ----------
function Show-LLMMenu {
  while ($true) {
    Clear-Host
    $keyname = Get-KeyEnvName 'secrets.deepseekKeyEnv' 'DEEPSEEK_API_KEY'
    Show-Header '配置 LLM（DeepSeek 等 OpenAI 兼容接口）'
    Write-Host "  BaseURL : $(Get-CfgValue 'llm.baseUrl')"
    Write-Host "  模型    : $(Get-CfgValue 'llm.model')"
    Write-Host "  API Key : $(if (Test-EnvPresent $keyname) { '已设置' } else { '未设置' })（.env 变量 $($keyname)，不显示值）"
    Write-Host ''
    Write-Host '  1) 修改 BaseURL（例如 https://api.deepseek.com）'
    Write-Host '  2) 修改模型名（例如 deepseek-chat）'
    Write-Host '  3) 设置 API Key（写入 .env）'
    Write-Host '  0) 返回（输入 - 可清空某个文本字段）'
    Write-Host ''
    $c = Read-Host -Prompt '请选择'
    switch ($c) {
      '1' { Edit-Text 'BaseURL' 'llm.baseUrl' (Get-CfgValue 'llm.baseUrl') }
      '2' { Edit-Text '模型名' 'llm.model' (Get-CfgValue 'llm.model') }
      '3' { Set-Secret $keyname 'DeepSeek / LLM API Key' }
      '0' { return }
      default { Write-WarnMsg "  无效选择：$($c)" }
    }
    Pause-Menu
  }
}

function Show-InworldMenu {
  while ($true) {
    Clear-Host
    $keyname = Get-KeyEnvName 'tts.inworld.keyEnv' 'INWORLD_API_KEY'
    Show-Header '配置 Inworld TTS'
    Write-Host "  BaseURL   : $(Get-CfgValue 'tts.inworld.baseUrl')"
    Write-Host "  模型      : $(Get-CfgValue 'tts.inworld.model')"
    Write-Host "  音色      : $(Get-CfgValue 'tts.inworld.voice')"
    Write-Host "  语言      : $(Get-CfgValue 'tts.inworld.language')"
    Write-Host "  投递模式  : $(Get-CfgValue 'tts.inworld.deliveryMode')"
    Write-Host "  语速      : $(Get-CfgValue 'tts.inworld.speakingRate')"
    Write-Host "  API Key   : $(if (Test-EnvPresent $keyname) { '已设置' } else { '未设置' })（.env 变量 $($keyname)，不显示值）"
    Write-Host ''
    Write-Host '  1) 修改 BaseURL'
    Write-Host '  2) 修改模型'
    Write-Host '  3) 修改音色 voice'
    Write-Host '  4) 修改语言'
    Write-Host '  5) 修改投递模式 deliveryMode（BALANCED / ...）'
    Write-Host '  6) 修改语速 speakingRate（数字）'
    Write-Host '  7) 设置 API Key（写入 .env）'
    Write-Host '  0) 返回（输入 - 可清空某个文本字段）'
    Write-Host ''
    $c = Read-Host -Prompt '请选择'
    switch ($c) {
      '1' { Edit-Text 'BaseURL' 'tts.inworld.baseUrl' (Get-CfgValue 'tts.inworld.baseUrl') }
      '2' { Edit-Text '模型' 'tts.inworld.model' (Get-CfgValue 'tts.inworld.model') }
      '3' { Edit-Text '音色' 'tts.inworld.voice' (Get-CfgValue 'tts.inworld.voice') }
      '4' { Edit-Text '语言' 'tts.inworld.language' (Get-CfgValue 'tts.inworld.language') }
      '5' { Edit-Text '投递模式' 'tts.inworld.deliveryMode' (Get-CfgValue 'tts.inworld.deliveryMode') }
      '6' { Edit-Text '语速' 'tts.inworld.speakingRate' (Get-CfgValue 'tts.inworld.speakingRate') }
      '7' { Set-Secret $keyname 'Inworld API Key' }
      '0' { return }
      default { Write-WarnMsg "  无效选择：$($c)" }
    }
    Pause-Menu
  }
}

function Show-BailianMenu {
  while ($true) {
    Clear-Host
    $keyname = Get-KeyEnvName 'tts.bailian.keyEnv' 'DASHSCOPE_API_KEY'
    Show-Header '配置阿里云百炼 TTS（DashScope）'
    Write-Host "  BaseURL   : $(Get-CfgValue 'tts.bailian.baseUrl')"
    Write-Host "  Workspace : $(Get-CfgValue 'tts.bailian.workspace')"
    Write-Host "  模型      : $(Get-CfgValue 'tts.bailian.model')"
    Write-Host "  音色      : $(Get-CfgValue 'tts.bailian.voice')"
    Write-Host "  语言      : $(Get-CfgValue 'tts.bailian.language')"
    Write-Host "  语速      : $(Get-CfgValue 'tts.bailian.rate')"
    Write-Host "  API Key   : $(if (Test-EnvPresent $keyname) { '已设置' } else { '未设置' })（.env 变量 $($keyname)，不显示值）"
    Write-Host ''
    Write-Host '  1) 修改 BaseURL（可留空；留空时按 workspace 推导）'
    Write-Host '  2) 修改 Workspace（业务空间 id；BaseURL 留空时必填）'
    Write-Host '  3) 修改模型（例如 qwen-audio-3.1-tts-plus）'
    Write-Host '  4) 修改音色 voice'
    Write-Host '  5) 修改语言（例如 zh）'
    Write-Host '  6) 修改语速 rate（数字）'
    Write-Host '  7) 设置 API Key（写入 .env）'
    Write-Host '  0) 返回（输入 - 可清空某个文本字段）'
    Write-Host ''
    Write-Host '  BaseURL 留空且 Workspace 为空会报「百炼 TTS 未配置 baseUrl/workspace」。'
    Write-Host '  更多参数（pitch / volume / instruction 等）可在管理页 /admin 或 config 文件里改。'
    Write-Host ''
    $c = Read-Host -Prompt '请选择'
    switch ($c) {
      '1' { Edit-Text 'BaseURL' 'tts.bailian.baseUrl' (Get-CfgValue 'tts.bailian.baseUrl') }
      '2' { Edit-Text 'Workspace' 'tts.bailian.workspace' (Get-CfgValue 'tts.bailian.workspace') }
      '3' { Edit-Text '模型' 'tts.bailian.model' (Get-CfgValue 'tts.bailian.model') }
      '4' { Edit-Text '音色' 'tts.bailian.voice' (Get-CfgValue 'tts.bailian.voice') }
      '5' { Edit-Text '语言' 'tts.bailian.language' (Get-CfgValue 'tts.bailian.language') }
      '6' { Edit-Text '语速 rate' 'tts.bailian.rate' (Get-CfgValue 'tts.bailian.rate') }
      '7' { Set-Secret $keyname '百炼（DashScope）API Key' }
      '0' { return }
      default { Write-WarnMsg "  无效选择：$($c)" }
    }
    Pause-Menu
  }
}

function Show-ProviderMenu {
  Clear-Host
  Show-Header '切换 TTS 服务商'
  Write-Host "  当前服务商：$(Get-CfgValue 'tts.provider')"
  Write-Host ''
  Write-Host '  1) inworld  （Inworld TTS）'
  Write-Host '  2) bailian  （阿里云百炼 / DashScope）'
  Write-Host '  0) 返回'
  Write-Host ''
  $c = Read-Host -Prompt '请选择'
  switch ($c) {
    '1' { Set-ConfigValue 'tts.provider' 'inworld' }
    '2' { Set-ConfigValue 'tts.provider' 'bailian' }
    '0' { return }
    default { Write-WarnMsg "  无效选择：$($c)" }
  }
  Pause-Menu
}

function Show-PortsMenu {
  Clear-Host
  Show-Header '配置服务端口'
  Write-Host "  game 端口（主站）  : $(Get-CfgValue 'ports.game')"
  Write-Host "  admin 端口（管理页）: $(Get-CfgValue 'ports.admin')"
  Write-Host ''
  Write-Host '  1) 修改 game 端口'
  Write-Host '  2) 修改 admin 端口'
  Write-Host '  0) 返回'
  Write-Host ''
  $c = Read-Host -Prompt '请选择'
  switch ($c) {
    '1' { Edit-Text 'game 端口' 'ports.game' (Get-CfgValue 'ports.game') }
    '2' { Edit-Text 'admin 端口' 'ports.admin' (Get-CfgValue 'ports.admin') }
    '0' { return }
    default { Write-WarnMsg "  无效选择：$($c)" }
  }
  Pause-Menu
}

function Show-ViewMenu {
  Clear-Host
  Show-Header '查看配置（脱敏：Key 只显示是否已设置）'
  $k_llm = Get-KeyEnvName 'secrets.deepseekKeyEnv' 'DEEPSEEK_API_KEY'
  $k_inw = Get-KeyEnvName 'tts.inworld.keyEnv' 'INWORLD_API_KEY'
  $k_bai = Get-KeyEnvName 'tts.bailian.keyEnv' 'DASHSCOPE_API_KEY'
  Write-Host "  LLM baseUrl=$(Get-CfgValue 'llm.baseUrl')  model=$(Get-CfgValue 'llm.model')"
  Write-Host "  TTS provider=$(Get-CfgValue 'tts.provider')"
  Write-Host "  Inworld  baseUrl=$(Get-CfgValue 'tts.inworld.baseUrl')  model=$(Get-CfgValue 'tts.inworld.model')  voice=$(Get-CfgValue 'tts.inworld.voice')  language=$(Get-CfgValue 'tts.inworld.language')  deliveryMode=$(Get-CfgValue 'tts.inworld.deliveryMode')  speakingRate=$(Get-CfgValue 'tts.inworld.speakingRate')"
  Write-Host "  百炼     baseUrl=$(Get-CfgValue 'tts.bailian.baseUrl')  workspace=$(Get-CfgValue 'tts.bailian.workspace')  model=$(Get-CfgValue 'tts.bailian.model')  voice=$(Get-CfgValue 'tts.bailian.voice')  language=$(Get-CfgValue 'tts.bailian.language')  rate=$(Get-CfgValue 'tts.bailian.rate')"
  Write-Host "  端口     game=$(Get-CfgValue 'ports.game')  admin=$(Get-CfgValue 'ports.admin')"
  Write-Host ''
  Write-Host "  API Key 状态：$($k_llm)=$(if (Test-EnvPresent $k_llm) { '已设置' } else { '未设置' })  $($k_inw)=$(if (Test-EnvPresent $k_inw) { '已设置' } else { '未设置' })  $($k_bai)=$(if (Test-EnvPresent $k_bai) { '已设置' } else { '未设置' })"
  Write-Host ''
  Write-Host "  配置文件：$($script:ConfigFile)"
  Write-Host "  .env   ：$($script:EnvFile)"
  Write-Host ''
  if (Test-Path -LiteralPath $script:ConfigFile) {
    Write-Host '  ---- config/nori-backend.json（原文；密钥永不写入此文件）----'
    Write-Host ([System.IO.File]::ReadAllText($script:ConfigFile, [System.Text.Encoding]::UTF8))
  } else {
    Write-DimMsg '  （还没有本地 config/nori-backend.json，当前显示的是出厂默认值；第一次保存时会自动创建并备份）'
  }
  Write-Host ''
  Pause-Menu
}

function Test-PortInUse([int]$port) {
  try {
    $c = Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction Stop
    return ($null -ne $c)
  } catch {
    return $false
  }
}

function Find-ReleaseJar {
  $cands = New-Object System.Collections.ArrayList
  if ($env:NORI_JAR -and (Test-Path -LiteralPath $env:NORI_JAR)) { [void]$cands.Add($env:NORI_JAR) }
  foreach ($pat in @(
      (Join-Path $script:Root '*.jar'),
      (Join-Path $script:Root 'release\*.jar'),
      (Join-Path $script:Root 'build\libs\nori-backend-*.jar')
    )) {
    foreach ($f in @(Get-ChildItem -Path $pat -File -ErrorAction SilentlyContinue)) {
      if ($f.Name -match '(-plain|-sources|-javadoc)\.jar$') { continue }
      [void]$cands.Add($f.FullName)
    }
  }
  if ($cands.Count -gt 0) { return $cands[0] }
  return ''
}

function Start-Dev {
  Clear-Host
  Show-Header '启动（开发版 · Gradle bootRun）'
  Write-WarnMsg '这是开发版：从源码构建并启动（Gradle bootRun）。正式版要等 release 的 jar 包。'
  Write-Host ''
  Update-JavaInfo
  $answer = ''
  if ($script:Jdk25Home) {
    $env:JAVA_HOME = $script:Jdk25Home
    $env:Path = (Join-Path $script:Jdk25Home 'bin') + ';' + $env:Path
    Write-Ok "开发版使用 JDK 25：$($script:Jdk25Home)"
  } elseif ($script:JavaMajor -eq 0 -or $script:JavaMajor -lt 21) {
    Write-ErrMsg '未检测到可用的 Java（开发版构建需要 JDK 25；最低 21）。'
    Write-Host ''
    $answer = Read-Host -Prompt '查看 JDK 下载引导？[Y/n]'
    if ($answer -notmatch '^[nN]$') { Show-JdkGuide }
    return
  } else {
    Write-WarnMsg "没有找到 JDK 25（开发版 Gradle 工具链要求 25；当前 java 是 $($script:JavaMajor)）。"
    Write-Host '  Gradle 找不到 JDK 25 会报 No matching toolchains found ...'
    $answer = Read-Host -Prompt '先看 JDK 安装引导？[Y/n]'
    if ($answer -notmatch '^[nN]$') { Show-JdkGuide }
    $answer = Read-Host -Prompt '仍然尝试用当前 Java 启动吗？[y/N]'
    if ($answer -notmatch '^[yY]$') { return }
  }

  Import-DotEnv
  Write-Host ''
  Write-Host 'API Key 状态：'
  $n = Get-KeyEnvName 'secrets.deepseekKeyEnv' 'DEEPSEEK_API_KEY'
  Write-Host ("  {0,-22} {1}" -f $n, $(if (Test-EnvPresent $n) { '已设置' } else { '未设置' }))
  $n = Get-KeyEnvName 'tts.inworld.keyEnv' 'INWORLD_API_KEY'
  Write-Host ("  {0,-22} {1}" -f $n, $(if (Test-EnvPresent $n) { '已设置' } else { '未设置' }))
  $n = Get-KeyEnvName 'tts.bailian.keyEnv' 'DASHSCOPE_API_KEY'
  Write-Host ("  {0,-22} {1}" -f $n, $(if (Test-EnvPresent $n) { '已设置' } else { '未设置' }))
  Write-Host ''

  $port = Get-CfgValue 'ports.game'
  $pnum = 0
  if ([int]::TryParse($port, [ref]$pnum)) {
    if (Test-PortInUse $pnum) {
      Write-WarnMsg "端口 $($pnum) 已被占用（可能已有后端正跑着）。启动会报 Address already in use。"
      Write-Host ''
    }
  }

  $gradlew = Join-Path $script:Root 'gradlew.bat'
  if (-not (Test-Path -LiteralPath $gradlew)) {
    Write-ErrMsg "找不到 $($gradlew)。请在项目根目录运行本脚本，或用 git 重新克隆完整仓库。"
    Write-Host ''
    Pause-Menu
    return
  }

  $answer = Read-Host -Prompt '离线模式？[Y/n]（已缓存依赖选 Y；首次构建要下载依赖选 n）'
  $gradleArgs = @()
  if ($answer -notmatch '^[nN]$') { $gradleArgs += '--offline' }
  $gradleArgs += 'bootRun'
  Write-Host ''
  Write-InfoMsg ("运行：" + $gradlew + ' ' + ($gradleArgs -join ' '))
  Write-Host '（按 Ctrl+C 可停止后端；停止后回到本菜单）'
  Write-Host ''
  Push-Location $script:Root
  $rc = 0
  $ErrorActionPreference = 'Continue'
  try { & $gradlew @gradleArgs; $rc = $LASTEXITCODE } finally { Pop-Location }
  Write-Host ''
  if ($rc -eq 0) { Write-Ok '后端已退出（正常）' } else { Write-ErrMsg "后端退出码 $($rc)（非 0：看上面的报错）" }
  Write-Host '  常见问题：'
  Write-Host '  - 缺 JDK 25（No matching toolchains found）→ 菜单 9 看安装引导'
  Write-Host '  - 端口被占用（Address already in use）→ 先停掉占用端口的旧进程'
  Write-Host '  - 依赖没缓存（--offline 失败）→ 重新启动时选联网（离线模式选 n）'
  Write-Host '  - API Key 未设置 → 回到菜单 1/2/3 配置'
  Pause-Menu
}

function Start-Release {
  Clear-Host
  Show-Header '启动（正式版 · release jar）'
  Write-Host '正式版 = release 发布的 jar 包（java -jar 启动，不经过 Gradle）。'
  Write-Host ''
  $jar = Find-ReleaseJar
  if ([string]::IsNullOrEmpty($jar)) {
    Write-WarnMsg '没有找到 release jar 包。'
    Write-Host '  正式版要等 release 发布（GitHub / Gitee Releases）。发布后把 jar 放到：'
    Write-Host '    - 项目根目录：nori-backend*.jar'
    Write-Host '    - 或 release\ 目录'
    Write-Host '  也可以设置环境变量 NORI_JAR=C:\path\to\nori-backend.jar'
    Write-Host ''
    Write-Host '  目前请先用菜单「启动（开发版 · Gradle bootRun）」（从源码启动）。'
    Write-Host ''
    Pause-Menu
    return
  }
  Write-Host "找到 jar：$($jar)"
  Update-JavaInfo
  if ($script:JavaMajor -eq 0 -or $script:JavaMajor -lt 21) {
    Write-ErrMsg '运行 release jar 需要 JDK 21+，当前没有可用的 Java。'
    Write-Host ''
    $answer = Read-Host -Prompt '查看 JDK 下载引导？[Y/n]'
    if ($answer -notmatch '^[nN]$') { Show-JdkGuide }
    return
  }
  Import-DotEnv
  Write-Host ''
  Write-InfoMsg "运行：$($script:JavaExe) -jar $($jar)"
  Write-Host ''
  $rc = 0
  $ErrorActionPreference = 'Continue'
  & $script:JavaExe -jar $jar
  $rc = $LASTEXITCODE
  Write-Host ''
  if ($rc -eq 0) { Write-Ok '后端已退出（正常）' } else { Write-ErrMsg "后端退出码 $($rc)（非 0：看上面的报错）" }
  Pause-Menu
}

# ---------- 主菜单 ----------
Update-JavaInfo
while ($true) {
  Update-JavaInfo
  Clear-Host
  Write-Host ''
  Write-Host '  NoriOS 全 Java 后端 · 启动器' -ForegroundColor Cyan
  Write-Host ''
  Write-Host "  项目目录：$($script:Root)"
  Show-JavaStatus
  Write-Host ''
  Write-Host '  1) 配置 LLM（BaseURL / 模型 / API Key）'
  Write-Host '  2) 配置 Inworld TTS（BaseURL / 模型 / 音色 / 语速 / API Key）'
  Write-Host '  3) 配置阿里云百炼 TTS（BaseURL / Workspace / 模型 / 音色 / API Key）'
  Write-Host "  4) 切换当前 TTS 服务商（当前：$(Get-CfgValue 'tts.provider')）"
  Write-Host "  5) 配置服务端口（当前 game=$(Get-CfgValue 'ports.game') admin=$(Get-CfgValue 'ports.admin')）"
  Write-Host '  6) 查看当前配置（脱敏）'
  Write-Host '  7) 启动（开发版 · Gradle bootRun）'
  Write-Host '  8) 启动（正式版 · release jar）'
  Write-Host '  9) 查看 JDK 安装引导（下载对应版本）'
  Write-Host '  0) 退出'
  Write-Host ''
  $c = Read-Host -Prompt '请选择'
  switch ($c) {
    '1' { Show-LLMMenu }
    '2' { Show-InworldMenu }
    '3' { Show-BailianMenu }
    '4' { Show-ProviderMenu }
    '5' { Show-PortsMenu }
    '6' { Show-ViewMenu }
    '7' { Start-Dev }
    '8' { Start-Release }
    '9' { Show-JdkGuide }
    '0' { Write-Host ''; Write-Host '已退出。'; break }
    default { Write-WarnMsg "  无效选择：$($c)"; Start-Sleep -Milliseconds 600 }
  }
  if ($c -eq '0') { break }
}
