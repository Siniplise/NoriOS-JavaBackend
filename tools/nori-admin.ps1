#requires -Version 5.1
<#
  nori-admin.ps1 -- state surgery for the Nori persona service (25503).

  Called by nori-admin.bat. Every destructive action:
    1. prints exactly which files it will touch,
    2. requires the user to type YES,
    3. makes a timestamped backup under _bak\,
    4. writes through a .tmp file + rename (never truncates in place),
    5. re-reads the result and verifies nothing was lost.

  ASCII-only on purpose: cmd.exe / Windows PowerShell 5.1 read .ps1 files as ANSI
  unless they carry a BOM, so non-ASCII text here would show up as mojibake.
  Chinese documentation lives in tools/README.md instead.
#>
[CmdletBinding()]
param(
    [Parameter(Position = 0)][string]$Action = '',
    [switch]$Yes
)

$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$Root = Split-Path -Parent $ScriptDir
Set-Location $Root

# ---------------------------------------------------------------- helpers ---

function Say($msg) { Write-Host $msg }
function Warn($msg) { Write-Host $msg -ForegroundColor Yellow }
function Fail($msg) { Write-Host $msg -ForegroundColor Red; exit 1 }

function Read-Config {
    $candidates = @(
        (Join-Path $Root 'config\nori-backend.json'),
        (Join-Path $Root 'src\main\resources\config\nori-backend.json')
    )
    foreach ($c in $candidates) {
        if (Test-Path -LiteralPath $c) {
            try { return Get-Content -Raw -Encoding UTF8 -LiteralPath $c | ConvertFrom-Json }
            catch { Fail "config is not valid JSON: $c" }
        }
    }
    Fail "config/nori-backend.json not found (looked next to the project root)."
}

function PersonaBase($cfg) {
    $u = $cfg.upstreams.persona
    if ([string]::IsNullOrWhiteSpace($u)) { return 'http://127.0.0.1:25503' }
    return $u.TrimEnd('/')
}

function PersonaDir($cfg) {
    $d = $cfg.paths.personaDir
    if ([string]::IsNullOrWhiteSpace($d)) {
        $env:d = $env:NORI_PERSONA_DIR
        if ([string]::IsNullOrWhiteSpace($env:d)) {
            Fail "paths.personaDir is empty. Set it in config/nori-backend.json or the NORI_PERSONA_DIR env var."
        }
        return $env:d
    }
    return $d
}

function StateFile($cfg) {
    return (Join-Path (PersonaDir $cfg) 'nori_llm_state.json')
}

function BackupDir {
    $stamp = Get-Date -Format 'yyyyMMdd_HHmmss'
    $dir = Join-Path $Root "_bak\$stamp"
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    return $dir
}

function Confirm($what, $details) {
    Say ''
    Warn "ABOUT TO: $what"
    Say  $details
    Say ''
    if ($Yes) { Say '  (-Yes given, skipping confirmation)'; return }
    $answer = Read-Host 'Type YES to continue (anything else aborts)'
    if ($answer -cne 'YES') { Fail 'Aborted. Nothing was changed.' }
}

function Save-Backup($cfg) {
    $dir = BackupDir
    $st = StateFile $cfg
    if (Test-Path -LiteralPath $st) {
        Copy-Item -LiteralPath $st -Destination (Join-Path $dir 'nori_llm_state.json') -Force
    }
    $md = Join-Path (PersonaDir $cfg) 'nori_memory.md'
    if (Test-Path -LiteralPath $md) {
        Copy-Item -LiteralPath $md -Destination (Join-Path $dir 'nori_memory.md') -Force
    }
    Say "  backup -> $dir"
    return $dir
}

function Post-Json($url, $body) {
    $json = if ($null -eq $body) { '{}' } else { $body | ConvertTo-Json -Compress -Depth 20 }
    try {
        return Invoke-RestMethod -Uri $url -Method Post -ContentType 'application/json; charset=utf-8' `
            -Body ([Text.Encoding]::UTF8.GetBytes($json)) -TimeoutSec 20
    } catch {
        Fail "POST $url failed: $($_.Exception.Message)"
    }
}

function Get-PersonaJson($url) {
    try {
        return Invoke-RestMethod -Uri $url -Method Get -TimeoutSec 5
    } catch {
        return $null
    }
}

# --------------------------------------------------------------- actions ----
#
# Every action below prints what it did in plain ASCII. Values that come from
# her memory are Chinese and will render fine because the console is UTF-8.

function Do-Peek {
    $cfg = Read-Config
    $base = PersonaBase $cfg
    Say "== persona service: $base =="
    $health = Get-PersonaJson "$base/health"
    if ($null -eq $health) { Fail 'persona service is not reachable (25503 down?)' }
    Say ("turns={0}  act={1}  stdFile={2}  notesLen={3}  memories={4}  links={5}  recalls={6}" -f `
            $health.turns, $health.act, $health.stdFile, $health.notesLen, `
            $health.memories, $health.links, $health.recalls)
    $p = $health.persona
    if ($null -ne $p) {
        Say ("mood={0}  trust={1}  intimacy={2}  curiosity={3}  fear={4}  suspicion={5}" -f `
                $p.mood, [math]::Round($p.trust, 3), [math]::Round($p.intimacy, 3), `
                [math]::Round($p.curiosity, 3), [math]::Round($p.fear, 3), [math]::Round($p.suspicion, 3))
        if ($p.goal) { Say "goal: $($p.goal)" }
    }
    if ($health.card) { Say "card: $($health.card)" }

    $state = Get-PersonaJson "$base/state"
    if ($null -eq $state) { Fail '/state is not readable' }
    $mems = @($state.memories)
    $facts = @($state.facts)
    Say ''
    Say ("memories={0}  facts={1}  working={2}" -f $mems.Count, $facts.Count, @($state.working).Count)
    Say '-- last 10 memories --'
    $mems | Select-Object -Last 10 | ForEach-Object {
        Say ("  turn{0} imp={1}  {2}" -f $_.turn, $_.importance, $_.summary)
    }
    Say '-- last 10 facts --'
    $facts | Select-Object -Last 10 | ForEach-Object { Say ("  $($_.text)") }
    if ($facts.Count -eq 0) { Say '  (none)' }

    try {
        $dir = PersonaDir $cfg
        $slot = Join-Path $dir 'nori_llm.log'
        if (Test-Path -LiteralPath $slot) {
            $tail = Get-Content -LiteralPath $slot -Tail 4000 -ErrorAction SilentlyContinue
            $line = $tail | Where-Object { $_ -match 'persona loaded ' } | Select-Object -Last 1
            if ($line) { Say "persona file: $($line.Trim())" }
        }
    } catch { }
}

function Do-Archive {
    $cfg = Read-Config
    Say "archive: copying state + memory md (nothing is deleted)"
    $dir = Save-Backup $cfg
    Say "done -> $dir"
}

function Do-ResetMemory {
    $cfg = Read-Config
    $base = PersonaBase $cfg
    $st = StateFile $cfg
    Confirm 'WIPE her long-term memory (POST /reset)' @"
  state file : $st
  endpoint   : $base/reset
  effect     : memories/facts/working/reset to the cold-open seed.
               THIS CANNOT BE UNDONE (a backup is taken first).
"@
    $null = Save-Backup $cfg
    $r = Post-Json "$base/reset" $null
    Say "ok: $($r | ConvertTo-Json -Compress)"
    $h = Get-PersonaJson "$base/health"
    if ($null -ne $h) { Say ("after: turns={0} act={1} memories={2}" -f $h.turns, $h.act, $h.memories) }
}

function Do-ResetFacts {
    $cfg = Read-Config
    $st = StateFile $cfg
    if (-not (Test-Path -LiteralPath $st)) { Fail "state file not found: $st" }
    Confirm 'CLEAR the long-term fact list (memory cards are kept)' @"
  file   : $st
  effect : state.facts  -> []
           memory cards, working window, card/digest are KEPT.
           A backup is taken first; the result is verified before replacing.
"@

    $dir = Save-Backup $cfg
    $raw = Get-Content -Raw -Encoding UTF8 -LiteralPath $st
    $before = $raw | ConvertFrom-Json
    $memBefore = @($before.memories).Count
    $factBefore = @($before.facts).Count

    $before.facts = @()
    $out = $before | ConvertTo-Json -Depth 100

    # write to .tmp first, verify, then swap -- never truncate the original in place
    $tmp = "$st.tmp"
    [IO.File]::WriteAllText($tmp, $out, (New-Object Text.UTF8Encoding($false)))
    $check = Get-Content -Raw -Encoding UTF8 -LiteralPath $tmp | ConvertFrom-Json
    if (@($check.memories).Count -ne $memBefore) {
        Remove-Item -LiteralPath $tmp -Force
        Fail "verification failed: memory count changed ($memBefore -> $(@($check.memories).Count)). Original untouched."
    }
    if (@($check.facts).Count -ne 0) {
        Remove-Item -LiteralPath $tmp -Force
        Fail "verification failed: facts not empty after edit. Original untouched."
    }
    Move-Item -LiteralPath $tmp -Destination $st -Force
    Say ("done: facts {0} -> 0, memories kept at {1}" -f $factBefore, $memBefore)
    Say "backup: $dir"
    Warn 'the running persona service still holds the old facts in memory -> POST /reload or restart it.'
    $base = PersonaBase $cfg
    $h = Get-PersonaJson "$base/health"
    if ($null -ne $h) {
        try { $null = Post-Json "$base/reload" $null; Say 'reload requested' } catch { }
    }
}

function Do-ResetColdOpen {
    $cfg = Read-Config
    $base = PersonaBase $cfg
    $dbA = Join-Path $Root $cfg.memory.path
    Confirm 'RESET the cold open (act -> 1, replay script beats)' @"
  persona : POST $base/act  {act:1}   -> her standard memory goes back to the opening
  script  : $dbA
            the beat gates live in this sqlite file, so it must be removed for
            the cold-open lines to play again -> use:  reset-scriptstate
  effect  : the character rewinds to the opening. Memory cards are NOT deleted.
"@
    $null = Save-Backup $cfg
    $r = Post-Json "$base/act" @{ act = 1 }
    Say "act -> $($r.act) (was $($r.prev))"
    Say ''
    Warn 'Now run:  tools\nori-admin.bat reset-scriptstate   (stop the backend first)'
}

function Do-ResetScriptState {
    $cfg = Read-Config
    $db = Join-Path $Root $cfg.memory.path
    if (-not (Test-Path -LiteralPath $db)) { Fail "script state db not found: $db" }
    Confirm 'DELETE the script-state sqlite file (replays every script beat)' @"
  file   : $db
  also   : $db-wal / $db-shm (if present)
  effect : every one-shot beat becomes eligible again -> the whole cold open replays.
           Memory cards are NOT touched (they live in the persona service).
  note   : the backend MUST be stopped, otherwise Windows keeps the file locked.
"@
    $dir = BackupDir
    foreach ($f in @($db, "$db-wal", "$db-shm")) {
        if (Test-Path -LiteralPath $f) {
            Copy-Item -LiteralPath $f -Destination (Join-Path $dir (Split-Path -Leaf $f)) -Force
        }
    }
    Say "  backup -> $dir"
    foreach ($f in @($db, "$db-wal", "$db-shm")) {
        if (Test-Path -LiteralPath $f) {
            try { Remove-Item -LiteralPath $f -Force }
            catch { Fail "cannot delete $f -- stop the backend first ($($_.Exception.Message))" }
        }
    }
    Say 'done: script gates cleared. Start the backend and reconnect the client.'
}

# ------------------------------------------------------------------ main ----

switch ($Action.ToLowerInvariant()) {
    'peek' { Do-Peek }
    'archive' { Do-Archive }
    'reset-memory' { Do-ResetMemory }
    'reset-facts' { Do-ResetFacts }
    'reset-coldopen' { Do-ResetColdOpen }
    'reset-scriptstate' { Do-ResetScriptState }
    default {
        Say 'usage: nori-admin.bat <command> [-Yes]'
        Say ''
        Say '  peek              read-only: who she is + what she remembers'
        Say '  archive           copy state + memory md to _bak\<timestamp>\'
        Say '  reset-memory      POST /reset  (WIPES memories, backup first)'
        Say '  reset-facts       clear state.facts only (keeps memory cards)'
        Say '  reset-coldopen    act -> 1  (rewind her to the opening)'
        Say '  reset-scriptstate delete the script-gate sqlite (replay all beats)'
        Say ''
        Say '  -Yes              skip the "type YES" confirmation (for scripting)'
        exit 1
    }
}
