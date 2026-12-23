@echo off
rem Plain-JDK build for Windows (JDK 21+ on PATH)
if exist out rmdir /s /q out
mkdir out
dir /s /b src\main\java\*.java src\test\java\*.java > sources.txt
javac -d out @sources.txt || exit /b 1
del sources.txt
xcopy /s /y /q src\main\resources\* out\ > nul
echo built into .\out
