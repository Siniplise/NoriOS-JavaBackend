@echo off
rem ============================================================
rem  nori-admin.bat -- persona state housekeeping (reset / archive)
rem
rem    nori-admin.bat                     list commands
rem    nori-admin.bat peek                read-only: who she is + what she remembers
rem    nori-admin.bat archive             copy state + memory md to _bak\<timestamp>\
rem    nori-admin.bat reset-memory        WIPES her memories (backup first)
rem    nori-admin.bat reset-facts         clear only the long-term fact list
rem    nori-admin.bat reset-coldopen      act -> 1, rewind her to the opening
rem    nori-admin.bat reset-scriptstate   delete script-gate sqlite (stop backend first)
rem
rem  Add -Yes to skip the "type YES" prompt.
rem
rem  ASCII-only on purpose: cmd.exe reads .bat as the system ANSI codepage,
rem  so Chinese text here would print as garbage. See tools/README.md.
rem ============================================================
chcp 65001 >nul
setlocal
set "PS1=%~dp0nori-admin.ps1"
if not exist "%PS1%" (
  echo [error] nori-admin.ps1 is missing next to this file.
  exit /b 1
)
powershell -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %*
set "RC=%ERRORLEVEL%"
if "%~1"=="" pause
exit /b %RC%
