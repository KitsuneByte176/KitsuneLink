@echo off
rem Builds lantransfer-engine.jar (needs a JDK, version 17 or newer)
cd /d "%~dp0"
if exist build rmdir /s /q build
mkdir build\classes
dir /s /b src\*.java > build\sources.txt
javac --release 17 -d build\classes @build\sources.txt
if errorlevel 1 exit /b 1
echo Main-Class: lt.Main> build\manifest.txt
jar cfm lantransfer-engine.jar build\manifest.txt -C build\classes .
echo Built lantransfer-engine.jar
