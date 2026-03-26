@echo off
chcp 65001 >nul
setlocal EnableDelayedExpansion

:: ════════════════════════════════════════════════════════
::  Claw File Search — 构建脚本 (Windows)
::
::  已自动检测到你机器上的 JDK 和 Maven，通常无需修改。
::
::  如需手动覆盖，取消下方注释并填写路径：
::  【Java 路径】 留空 = 脚本自动选择已安装的 JDK 17/21/23
::  【Maven 路径】留空 = 脚本自动使用系统 mvn
:: ════════════════════════════════════════════════════════

:: ── 手动指定 Java（留空=自动）────────────────────────────
set "JAVA_HOME=D:\Program Files\Java\jdk-23"
:: set "JAVA_HOME=C:\Program Files\Java\jdk-17"
:: set "JAVA_HOME=D:\Program Files\Java\jdk-23"

:: ── 手动指定 Maven（留空=自动）───────────────────────────
set "MAVEN_HOME=D:\apache-maven-3.9.14-bin\apache-maven-3.9.14"
:: set "MAVEN_HOME=D:\apache-maven-3.6.3-bin\apache-maven-3.6.3"

:: ════════════════════════════════════════════════════════
::   以下内容无需修改
:: ════════════════════════════════════════════════════════

set "SCRIPT_DIR=%~dp0"
set "JAR=%SCRIPT_DIR%target\local-file-search-1.0.0.jar"

echo.
echo  ╔══════════════════════════════════════╗
echo  ║  LocalFileSearch — Build Script    ║
echo  ╚══════════════════════════════════════╝
echo.

:: ── Step 1: 自动选择 Java 17+ ────────────────────────────
if "%JAVA_HOME%"=="" (
    :: 优先 JDK 23（最新），其次 JDK 17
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
    :: fallback: 从注册表读取
    if "!JAVA_HOME!"=="" (
        for /f "tokens=2*" %%a in ('reg query "HKLM\SOFTWARE\JavaSoft\JDK" /v CurrentVersion 2^>nul') do (
            set "JDK_VER=%%b"
        )
        if not "!JDK_VER!"=="" (
            for /f "tokens=2*" %%a in ('reg query "HKLM\SOFTWARE\JavaSoft\JDK\!JDK_VER!" /v JavaHome 2^>nul') do (
                set "JAVA_HOME=%%b"
            )
        )
    )
)

if "%JAVA_HOME%"=="" (
    echo [ERROR] 未找到 Java 17+ 请在脚本顶部手动设置 JAVA_HOME
    pause & exit /b 1
)
if not exist "%JAVA_HOME%\bin\java.exe" (
    echo [ERROR] JAVA_HOME 路径无效: %JAVA_HOME%
    pause & exit /b 1
)
set "PATH=%JAVA_HOME%\bin;%PATH%"

for /f "tokens=*" %%v in ('"%JAVA_HOME%\bin\java.exe" -version 2^>^&1 ^| findstr /i "version"') do (
    echo [OK] Java: %JAVA_HOME%
    echo [OK] 版本: %%v
    goto :java_ok
)
:java_ok

:: ── Step 2: 自动选择 Maven ────────────────────────────────
if "%MAVEN_HOME%"=="" (
    :: 先检查系统 PATH 中的 mvn
    where mvn.cmd >nul 2>&1
    if not errorlevel 1 (
        for /f "tokens=*" %%p in ('where mvn.cmd 2^>nul ^| findstr /v "^$"') do (
            if "!MAVEN_HOME!"=="" (
                for %%d in ("%%~dpp\.") do set "MAVEN_HOME=%%~fd"
                :: 去掉最后的 \bin
                set "MAVEN_HOME=!MAVEN_HOME:~0,-4!"
            )
        )
    )
)

if "%MAVEN_HOME%"=="" (
    echo [ERROR] 未找到 Maven，请在脚本顶部设置 MAVEN_HOME
    pause & exit /b 1
)
set "MVN_CMD=%MAVEN_HOME%\bin\mvn.cmd"
if not exist "%MVN_CMD%" set "MVN_CMD=%MAVEN_HOME%\bin\mvn"
if not exist "%MVN_CMD%" (
    echo [ERROR] Maven 路径无效: %MAVEN_HOME%
    pause & exit /b 1
)

for /f "tokens=*" %%v in ('"%MVN_CMD%" --version 2^>^&1 ^| findstr /i "Apache Maven"') do (
    echo [OK] Maven: %%v
    goto :mvn_ok
)
:mvn_ok

:: ── Step 3: 执行构建 ──────────────────────────────────────
echo.
echo [BUILD] 执行 mvn package -DskipTests ...
echo [BUILD] 首次构建会下载 Lucene/Tika 等依赖（约 100MB），请确保网络畅通
echo.

cd /d "%SCRIPT_DIR%"
call "%MVN_CMD%" package -DskipTests

if %ERRORLEVEL% NEQ 0 (
    echo.
    echo [ERROR] 构建失败，请检查上方错误信息
    pause & exit /b 1
)

echo.
echo ══════════════════════════════════════════
echo  [SUCCESS] 构建成功！
echo  [OUTPUT]  %JAR%
echo ══════════════════════════════════════════
echo.
echo  运行方式：
echo    run.bat                         （使用 claw.conf 配置）
echo    run.bat --root D:\docs
echo    run.bat --root D:\docs --doc-only
echo.
pause
