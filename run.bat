@echo off
call build.bat || exit /b 1
set ENABLE_EVAL=1
if "%WEBHOOK_SECRET%"=="" set WEBHOOK_SECRET=whsec_aiopen_r2_test
java -cp out tomato.Main
