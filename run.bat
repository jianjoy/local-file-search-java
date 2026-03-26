@echo off
chcp 65001 >nul
setlocal EnableDelayedExpansion

:: ════════════════════════════════════════════════════════
::  Claw File Search — 启动脚本 (Windows)
::
::  用法:
::    run.bat                          使用 claw.conf 中的目录
::    run.bat --root D:\docs           指定目录
::    run.bat --root D:\docs --doc-only  只索引文档类型
::    run.bat --no-index               不重建索引，直接启动
::
::  如需手动指定 Java，取消下方注释：
:: ════════════════════════════════════════════════════════

:: ── 手动指定 Java（留空=自动）────────────────────────────
set "JAVA_HOME=D:\Program Files\Java\jdk-23"
:: set "JAVA_HOME=C:\Program Files\Java\jdk-17"
:: set "JAVA_HOME=D:\Program Files\Java\jdk-23"

:: ════════════════════════════════════════════════════════

set "SCRIPT_DIR=%~dp0"
set "JAR=%SCRIPT_DIR%target\local-file-search-1.0.0.jar"
set "LIB=%SCRIPT_DIR%target\lib"
set "PORT=18080"
:: --add-opens: Lucene 9 MMapDirectory 在 Java 21+ 需要访问 java.nio 内部
set "JVM_OPTS=-Xmx1024m -Xms256m -Xss512k -XX:HeapBaseMinAddress=6g --add-opens java.base/java.nio=ALL-UNNAMED --add-opens java.base/sun.nio.ch=ALL-UNNAMED"

:: ── 自动选择 Java 17+ ─────────────────────────────────────
if "%JAVA_HOME%"=="" (
    for %%j in (
        "D:\Program Files\Java\jdk-23"
        "C:\Program Files\Java\jdk-23"
        "C:\Program Files\Java\jdk-21"
        "C:\Program Files\Java\jdk-17"
        "D:\Program Files\Java\jdk-17"
    ) do (
        if "!JAVA_HOME!"=="" (
            if exist %%j\bin\java.exe (
                set "JAVA_HOME=%%~j"
            )
        )
    )
    if "!JAVA_HOME!"=="" (
        for /f "tokens=2*" %%a in ('reg query "HKLM\SOFTWARE\JavaSoft\JDK" /v CurrentVersion 2^>nul') do set "JDK_VER=%%b"
        if not "!JDK_VER!"=="" (
            for /f "tokens=2*" %%a in ('reg query "HKLM\SOFTWARE\JavaSoft\JDK\!JDK_VER!" /v JavaHome 2^>nul') do set "JAVA_HOME=%%b"
        )
    )
)

if "%JAVA_HOME%"=="" (
    echo [ERROR] 未找到 Java 17+，请在脚本顶部设置 JAVA_HOME
    pause & exit /b 1
)
set "PATH=%JAVA_HOME%\bin;%PATH%"

:: ── 检查 JAR ─────────────────────────────────────────────
if not exist "%JAR%" (
    echo [ERROR] 未找到 JAR: %JAR%
    echo         请先运行 build.bat 构建项目
    pause & exit /b 1
)

echo.
echo  [Java]  %JAVA_HOME%
echo  [启动]  LocalFileSearch 启动中...
echo  [地址]  http://localhost:%PORT%
echo  [停止]  按 Ctrl+C
echo.

cd /d "%SCRIPT_DIR%"
java %JVM_OPTS% -cp "%JAR%;%LIB%\*" com.claw.server.ClawServer %*
