@echo off
title Multiplayer Helper - Second Window (Port 19422)
cd /d "%~dp0"
echo Starting Multiplayer Helper for a second game window on port 19422...
echo Starsector will automatically find this helper port (19421-19424), or you can set Helper Port to 19422 in Advanced.
echo.
multiplayer-helper.exe --bridge-port 19422 --local-game-port 19425 --identity-file "%~dp0guest.key" --saves-dir "..\..\..\..\saves" --prefs-file "..\..\..\..\saves\common\prefs.xml"
pause
