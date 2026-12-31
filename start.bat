@echo off
setlocal
title Nori Backend Launcher
cd /d "%~dp0"
chcp 65001 >nul

rem Thin wrapper: all logic lives in start.ps1 (Windows PowerShell 5.1 or PowerShell 7+).
where pwsh >nul 2>nul
if %errorlevel%==0 (
  pwsh -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0start.ps1"
  set RC=%errorlevel%
  goto :done
)
where powershell >nul 2>nul
if %errorlevel%==0 (
  powershell -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0start.ps1"
  set RC=%errorlevel%
  goto :done
)
echo.
echo PowerShell was not found on this machine.
echo Windows 10/11 ships with Windows PowerShell 5.1; check that it is enabled.
echo You can still start the backend manually:
echo     gradlew.bat --offline bootRun
echo.
set RC=1
:done
if not "%RC%"=="0" (
  echo.
  echo Launcher exited with code %RC%.
  pause
)
exit /b %RC%
