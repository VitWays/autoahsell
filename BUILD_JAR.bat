@echo off
cd /d "%~dp0"
set "JDK21=C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot"
if exist "%JDK21%\bin\javac.exe" (
    set "JAVA_HOME=%JDK21%"
)
if not defined JAVA_HOME (
    echo [LOI] Khong tim thay JAVA_HOME / JDK 21.
    echo Hay kiem tra lai cai dat Eclipse Adoptium JDK 21.
    pause
    exit /b 1
)
echo ===============================================
echo   AutoAhMod 1.21.11 - Tu dong Build file .jar
echo ===============================================
echo JAVA_HOME: %JAVA_HOME%
echo.
echo Dang tai thu vien va bien dich (lan dau mat 2-5 phut, can co mang)...
echo.
call "%~dp0gradlew.bat" build
if %ERRORLEVEL% NEQ 0 (
    echo.
    echo [LOI] Build that bai! Chup man hinh doan loi phia tren gui lai nhe.
    pause
    exit /b %ERRORLEVEL%
)
echo.
echo ===============================================
echo   BUILD THANH CONG!
echo ===============================================
echo File mod cua ban nam tai: %~dp0build\libs\autoah-1.0.0.jar
echo Chi copy file autoah-1.0.0.jar (KHONG copy file -sources.jar) vao thu muc mods.
if exist "%~dp0build\libs" explorer "%~dp0build\libs"
pause
