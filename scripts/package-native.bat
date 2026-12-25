@echo off
setlocal
cd /d "%~dp0\.."
set TYPE=%~1
if "%TYPE%"=="" set TYPE=exe
where mvn >nul 2>nul || (echo Apache Maven 3.9+ is required & exit /b 1)
where jpackage >nul 2>nul || (echo JDK jpackage tool is required & exit /b 1)
for /f "tokens=2 delims=\"" %%V in ('findstr /c:"VERSION = " engine\src\lt\Engine.java') do set VERSION=%%V
for /f "tokens=2 delims=< >" %%V in ('findstr /c:"<version>" desktop\pom.xml') do if not defined DESKTOP_VERSION set DESKTOP_VERSION=%%V
if not "%VERSION%"=="%DESKTOP_VERSION%" (echo Engine/desktop version mismatch & exit /b 1)
call mvn --batch-mode --no-transfer-progress -f desktop\pom.xml clean package -DskipTests
if errorlevel 1 exit /b 1
if not exist desktop\target\app-input\lib mkdir desktop\target\app-input\lib
copy /y desktop\target\kitsunelink-desktop-%VERSION%.jar desktop\target\app-input\ >nul
if errorlevel 1 exit /b 1
if exist desktop\target\dist rmdir /s /q desktop\target\dist
mkdir desktop\target\dist
if /i "%TYPE%"=="exe" goto windows
if /i "%TYPE%"=="msi" goto windows
if /i "%TYPE%"=="app-image" goto plain
 echo Supported types on Windows: exe, msi, app-image
 exit /b 2
:windows
jpackage --type %TYPE% --name KitsuneLink --app-version %VERSION% --vendor KitsuneLink --description "Secure local-network file transfer and folder synchronization" --input desktop\target\app-input --module-path desktop\target\app-input\lib --add-modules javafx.controls,javafx.media --main-jar kitsunelink-desktop-%VERSION%.jar --main-class lt.fx.LanTransferApp --win-menu --win-menu-group KitsuneLink --win-shortcut --win-dir-chooser --win-per-user-install --dest desktop\target\dist
exit /b %errorlevel%
:plain
jpackage --type app-image --name KitsuneLink --app-version %VERSION% --vendor KitsuneLink --description "Secure local-network file transfer and folder synchronization" --input desktop\target\app-input --module-path desktop\target\app-input\lib --add-modules javafx.controls,javafx.media --main-jar kitsunelink-desktop-%VERSION%.jar --main-class lt.fx.LanTransferApp --dest desktop\target\dist
exit /b %errorlevel%
