@echo off
chcp 65001 >nul
setlocal EnableExtensions
cd /d "%~dp0"

rem ============================================================
rem  Запуск приложения без Eclipse.
rem  При необходимости поправьте пути к JDK 25 и JavaFX 25 ниже
rem  (или задайте переменные среды JAVA_HOME и JAVAFX_HOME).
rem
rem  Обычный запуск:      run.bat
rem  Диагностика (консоль): run.bat console
rem  Только сборка:       run.bat build
rem ============================================================

if not defined JAVA_HOME set "JAVA_HOME=C:\Program Files\Java\jdk-25_windows-x64_bin\jdk-25.0.2"
if not defined JAVAFX_HOME set "JAVAFX_HOME=C:\Program Files\Java\javafx-sdk-25.0.2"

if not exist "%JAVA_HOME%\bin\javac.exe" (
    echo [ОШИБКА] Не найден JDK 25: "%JAVA_HOME%"
    echo Укажите правильный путь в JAVA_HOME в начале run.bat.
    pause
    exit /b 1
)

if not exist "%JAVAFX_HOME%\lib\javafx.controls.jar" (
    echo [ОШИБКА] Не найден JavaFX SDK: "%JAVAFX_HOME%"
    echo Укажите правильный путь в JAVAFX_HOME в начале run.bat.
    pause
    exit /b 1
)

if not exist "bin" mkdir "bin"

echo Сборка проекта...
"%JAVA_HOME%\bin\javac.exe" -encoding UTF-8 -cp "libs\*;%JAVAFX_HOME%\lib\*" -d bin src\aaaStart1COnRemoteComp\*.java
if errorlevel 1 (
    echo.
    echo [ОШИБКА] Сборка не удалась.
    echo Проверьте, что JAVA_HOME указывает на JDK 25, а JAVAFX_HOME — на JavaFX 25.
    pause
    exit /b 1
)

rem javac не копирует ресурсы (MainLayout.fxml и т.п.) — копируем их сами.
if not exist "bin\aaaStart1COnRemoteComp" mkdir "bin\aaaStart1COnRemoteComp"
for %%f in ("src\aaaStart1COnRemoteComp\*.*") do (
    if /I not "%%~xf"==".java" copy /Y "%%~f" "bin\aaaStart1COnRemoteComp\" >nul
)

if /i "%~1"=="build" (
    echo Сборка завершена.
    exit /b 0
)

set "JAVA_EXE=%JAVA_HOME%\bin\javaw.exe"
if /i "%~1"=="console" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"

if /i "%~1"=="console" (
    echo Запуск в режиме диагностики...
    "%JAVA_EXE%" --module-path "%JAVAFX_HOME%\lib" --add-modules javafx.controls,javafx.fxml --enable-native-access=javafx.graphics -cp "bin;libs\*" aaaStart1COnRemoteComp.MainApp
    echo.
    echo Приложение завершилось. Код возврата: %ERRORLEVEL%
    pause
) else (
    start "" "%JAVA_EXE%" --module-path "%JAVAFX_HOME%\lib" --add-modules javafx.controls,javafx.fxml --enable-native-access=javafx.graphics -cp "bin;libs\*" aaaStart1COnRemoteComp.MainApp
)

endlocal
