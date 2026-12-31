@echo off
rem Double-click to run the Tether bridge.
cd /d "%~dp0"
if not exist node_modules call npm install
call npm start
pause
