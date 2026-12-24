@echo off
title Multiplayer Helper - Third Window (Port 19423)
cd /d "%~dp0"
echo Starting Multiplayer Helper for a third game window on port 19423...
echo Starsector will automatically find this helper port (19421-19424), or you can set Helper Port to 19423 in Advanced.
echo.
multiplayer-helper.exe --bridge-port 19423 --local-game-port 19426 --identity-file "%~dp0guest3.key" --saves-dir "..\..\..\..\saves" --prefs-file "..\..\..\..\saves\common\prefs.xml"
pause
