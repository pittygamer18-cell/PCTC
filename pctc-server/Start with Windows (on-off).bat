@echo off
title PCTC Server - start with Windows
cd /d "%~dp0"
where py >nul 2>nul && goto py
python pctc_server.py --autostart toggle
pause
exit /b
:py
py -3 pctc_server.py --autostart toggle
pause
