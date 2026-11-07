@echo off
rem ============================================================
rem  Start the Nori game backend so its LLM traffic goes through
rem  OUR Java backend instead of the old Node proxy on 4173.
rem
rem  This is the whole point of "dropping 4173":
rem    before:  exe(4174) --OPENAI_BASE_URL--> 4173/nori_proxy.js --> 25503
rem    now   :  exe(4174) --OPENAI_BASE_URL--> 4183/java          --> 25503
rem
rem  Ports in the reference launcher (NoriOSNew\nori_start_all.bat):
rem    4173  node nori_proxy.js   (entry + LLM proxy)  <- no longer needed
rem    4174  Nori.Web.noai.exe    (game backend)      <- PORT=4174
rem
rem  Why Nori.Web.noai.exe and not Nori.Web.exe:
rem    Nori.Web.exe has 41 facts baked into DEFAULT_UNLOCKED_FACTS
rem    (boot.completed / session.ready / arg.* / qfr.* ...). Every JOIN ships
rem    them, so the ColdOpen sentinel is already present and the cutscene is
rem    never picked. noai (= Nori.Web.clean.exe renamed) is the SAME build with
rem    that pool neutered to zzfact00..zzfact40.  Keep using noai.
rem
rem  Why PORT=4174 must be set before starting:
rem    without it the exe defaults to 4173 and will COLLIDE with the old proxy
rem    (or silently become "the thing on 4173"). That collision is why a quick
rem    manual test once made it look like "4173 is the game".
rem
rem  API key: OPENAI_API_KEY here is a PLACEHOLDER, not a real secret.
rem    Our /v1 forwards the header to the persona service on 25503, which does
rem    not validate it. Never put a real key in this file.
rem ============================================================

setlocal

set "BACKEND_PORT=4183"
set "GAME_PORT=4174"

rem Real distribution dir (the copy under NoriOSNew\iso is not the live one).
set "EXE_DIR=C:\Users\sinip\Documents\Nori\Nori.Web-Windows-X64 (1)\Nori.Web-windows-x86_64"
set "EXE_NAME=Nori.Web.noai.exe"

if not exist "%EXE_DIR%\%EXE_NAME%" (
  echo [error] not found: %EXE_DIR%\%EXE_NAME%
  exit /b 1
)

rem ---- 1) the game backend must sit on 4174, not 4173 -------------------
set "PORT=%GAME_PORT%"

rem ---- 2) LLM outlet -> OUR backend (this is what replaces 4173) -------
set "OPENAI_BASE_URL=http://127.0.0.1:%BACKEND_PORT%/v1"
if not defined OPENAI_MODEL set "OPENAI_MODEL=deepseek-flash"
if not defined OPENAI_API_KEY set "OPENAI_API_KEY=local-nori-proxy"

echo [info] game    : http://127.0.0.1:%GAME_PORT%/  (%EXE_NAME%)
echo [info] browser : http://127.0.0.1:%BACKEND_PORT%/  (open THIS, not the game port)
echo [info] llm     : %OPENAI_BASE_URL%  model=%OPENAI_MODEL%
echo.

rem A dead backend means every chat request 502s and the Chat cartridge
rem quietly falls back to its built-in replies - the exact symptom of
rem "she answers but not from the persona". Check before starting.
curl -s -o nul -m 3 "http://127.0.0.1:%BACKEND_PORT%/v1/models"
if errorlevel 1 (
  echo [warn] backend %BACKEND_PORT% is NOT reachable.
  echo        Start the Java backend first, or the Chat cartridge will
  echo        fall back to local replies.
  echo.
)

rem Warn if the old proxy still holds 4173 - it would not break us, but a
rem stale instance makes logs confusing.
netstat -ano -p tcp | findstr "LISTENING" | findstr ":4173 " >nul 2>&1
if not errorlevel 1 (
  echo [warn] something is still listening on 4173 ^(old nori_proxy.js?^).
  echo        Not required anymore. Stop it with: nori_start_all.bat 2
  echo.
)

pushd "%EXE_DIR%"
"%EXE_DIR%\%EXE_NAME%"
popd

endlocal
