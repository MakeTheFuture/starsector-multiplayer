@echo off
setlocal
title Starsector + Multiplayer Helper - Fourth Window (Port 19424)
set "SCRIPT_DIR=%~dp0"
for %%I in ("%SCRIPT_DIR%..\..\..\..") do set "GAME_DIR=%%~fI"
set "LOG_NAME=saves\common\Multiplayer\logs\window-4"
set "LOG_DIR=%GAME_DIR%\%LOG_NAME%"
if not exist "%LOG_DIR%" mkdir "%LOG_DIR%"

echo Starting Multiplayer Helper (Fourth Window, port 19424)...
start "" "%SCRIPT_DIR%start-multiplayer-helper-fourth-window.bat"
timeout /t 1 /nobreak >nul

echo Launching Starsector with isolated logs in "%LOG_DIR%"...
if exist "%GAME_DIR%\jre\bin\java.exe" if exist "%GAME_DIR%\vmparams" (
    powershell -NoProfile -ExecutionPolicy Bypass -Command "$g = $env:GAME_DIR; $l = $env:LOG_NAME; $v = (Get-Content -Raw (Join-Path $g 'vmparams')).Trim() -replace '^\s*java\.exe\s+','' -replace '\\\\','\'; if ($v -match '-Dcom\.fs\.starfarer\.settings\.paths\.logs=\S+') { $v = $v -replace '-Dcom\.fs\.starfarer\.settings\.paths\.logs=\S+', ('-Dcom.fs.starfarer.settings.paths.logs=..\' + $l) } else { $v = ('-Dcom.fs.starfarer.settings.paths.logs=..\' + $l + ' ') + $v }; Start-Process -FilePath (Join-Path $g 'jre\bin\java.exe') -ArgumentList $v -WorkingDirectory (Join-Path $g 'starsector-core')"
    exit /b 0
)

if exist "%GAME_DIR%\starsector.exe" (
    start "" /D "%GAME_DIR%" "%GAME_DIR%\starsector.exe"
    exit /b 0
)

echo Could not find Starsector executable in "%GAME_DIR%".
pause
