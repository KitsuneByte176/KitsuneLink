@echo off

rem Starts KitsuneLink (JavaFX desktop + Java engine).

cd /d "%~dp0"

if not exist engine\lantransfer-engine.jar call engine\build.bat

if errorlevel 1 exit /b 1

cd /d "%~dp0"

where mvn >nul 2>nul

if errorlevel 1 (

  echo Apache Maven 3.9+ is required to build/run the JavaFX desktop. Install Maven and try again.

  pause

  exit /b 1

)

cd desktop

call mvn -q compile javafx:run

if errorlevel 1 pause

