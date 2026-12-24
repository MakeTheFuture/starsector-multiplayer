@echo off
title Multiplayer Helper - Fourth Window (Port 19424)
cd /d "%~dp0"
echo Starting Multiplayer Helper for a fourth game window on port 19424...
echo Starsector will automatically find this helper port (19421-19424), or you can set Helper Port to 19424 in Advanced.
echo.
multiplayer-helper.exe --bridge-port 19424 --local-game-port 19427 --identity-file "%~dp0guest4.key" --saves-dir "..\..\..\..\saves" --prefs-file "..\..\..\..\saves\common\prefs.xml"
pause
