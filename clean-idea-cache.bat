@echo off
chcp 65001 >nul
echo ==========================================
echo  清理 IDEA 缓存并重新编译
echo ==========================================
echo.

echo [1/4] 停止所有 Java 进程...
taskkill /F /IM java.exe 2>nul
taskkill /F /IM javaw.exe 2>nul

echo [2/4] 删除编译输出和 IDEA 缓存...
rd /S /Q "target" 2>nul
rd /S /Q ".idea\compiler.xml" 2>nul
rd /S /Q ".idea\workspace.xml" 2>nul

echo [3/4] 重新编译（下载新版本的 Lombok）...
cd /d "%~dp0"
set "JAVA_HOME=E:\Java\jdk\jdk-21.0.2"
"E:\Maven\apache-maven-3.9.4-bin\apache-maven-3.9.4\bin\mvn.cmd" clean compile -q

if %ERRORLEVEL% equ 0 (
    echo [4/4] 编译成功！
    echo.
    echo 请现在回到 IDEA，执行以下操作：
    echo   1. 右键 pom.xml -^> Maven -^> Reload Project
    echo   2. Build -^> Rebuild Project
) else (
    echo [4/4] 编译失败，请检查错误信息
)

echo.
pause
