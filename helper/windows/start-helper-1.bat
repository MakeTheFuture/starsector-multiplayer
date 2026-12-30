@echo off
title Multiplayer Helper (Port 19421)
cd /d "%~dp0"
echo Starting Multiplayer Helper on port 19421...
echo Starsector will automatically find this helper port (19421-19424). Keep this window open while playing.
echo.
multiplayer-helper.exe --bridge-port 19421 --saves-dir "..\..\..\..\saves" --prefs-file "..\..\..\..\saves\common\prefs.xml"
pause
