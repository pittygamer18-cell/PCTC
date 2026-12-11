@echo off
title PCTC Server
cd /d "%~dp0"
where py >nul 2>nul && goto py
where python >nul 2>nul && goto python
echo.
echo   Python 3 is not installed yet.
echo   Get it free from https://www.python.org/downloads/
echo   and tick "Add python.exe to PATH" when you install it.
echo.
pause
exit /b
:py
py -3 pctc_server.py
pause
exit /b
:python
python pctc_server.py
pause
