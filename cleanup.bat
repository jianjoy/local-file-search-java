@echo off
setlocal EnableDelayedExpansion
chcp 65001 >nul 2>&1
set "BASE=%~dp0"
set "BASE=%BASE:~0,-1%"

echo ============================================================
echo  LocalFileSearch 项目清理脚本 (Windows)
echo  目录: %BASE%
echo ============================================================
echo.

set /a TOTAL=0
set /a BYTES=0

:: ──────────────────────────────────────────────────────────────
:: 步骤 1：logback 归档日志（保留当前 claw.log / claw-large-files.log / claw-parse-errors.log）
:: ──────────────────────────────────────────────────────────────
echo [1/4] 清理 logback 归档日志...
set "STEP1=0"
for %%F in (
    "%BASE%\claw.2026-*.log"
    "%BASE%\claw-large-files.2026-*.log"
    "%BASE%\claw-parse-errors.2026-*.log"
    "%BASE%\claw-index-errors.log"
) do (
    if exist %%F (
        for %%G in (%%F) do (
            set /a BYTES+=%%~zG
            echo   删除: %%~nxG
            del /f /q "%%G" 2>nul
            set /a STEP1+=1
            set /a TOTAL+=1
        )
    )
)
:: 通配符需单独展开
for %%F in ("%BASE%\claw.2026-*.log") do (
    if exist "%%F" (
        set /a BYTES+=%%~zF
        echo   删除: %%~nxF
        del /f /q "%%F" 2>nul
        set /a STEP1+=1
        set /a TOTAL+=1
    )
)
for %%F in ("%BASE%\claw-large-files.2026-*.log") do (
    if exist "%%F" (
        set /a BYTES+=%%~zF
        echo   删除: %%~nxF
        del /f /q "%%F" 2>nul
        set /a STEP1+=1
        set /a TOTAL+=1
    )
)
for %%F in ("%BASE%\claw-parse-errors.2026-*.log") do (
    if exist "%%F" (
        set /a BYTES+=%%~zF
        echo   删除: %%~nxF
        del /f /q "%%F" 2>nul
        set /a STEP1+=1
        set /a TOTAL+=1
    )
)
if exist "%BASE%\claw-index-errors.log" (
    for %%F in ("%BASE%\claw-index-errors.log") do set /a BYTES+=%%~zF
    echo   删除: claw-index-errors.log
    del /f /q "%BASE%\claw-index-errors.log" 2>nul
    set /a TOTAL+=1
)
echo   完成 (已处理 %TOTAL% 个文件)

:: ──────────────────────────────────────────────────────────────
:: 步骤 2：构建临时输出文件
:: ──────────────────────────────────────────────────────────────
echo.
echo [2/4] 清理构建临时输出文件...
set "STEP2=0"
for %%F in ("%BASE%\build_out.txt" "%BASE%\build_out*.txt") do (
    if exist "%%F" (
        for %%G in ("%%~F") do (
            set /a BYTES+=%%~zG
            echo   删除: %%~nxG
            del /f /q "%%G" 2>nul
            set /a STEP2+=1
            set /a TOTAL+=1
        )
    )
)
echo   完成

:: ──────────────────────────────────────────────────────────────
:: 步骤 3：OnlyOffice 日志
:: ──────────────────────────────────────────────────────────────
echo.
echo [3/4] 清理 OnlyOffice 日志...
set "OO_LOG=%BASE%\onlyoffice\data\logs"
if exist "%OO_LOG%" (
    for /r "%OO_LOG%" %%F in (*.log) do (
        set /a BYTES+=%%~zF
        echo   删除: %%~nxF
        del /f /q "%%F" 2>nul
        set /a TOTAL+=1
    )
    echo   完成
) else (
    echo   (onlyoffice\data\logs 不存在，跳过)
)

:: ──────────────────────────────────────────────────────────────
:: 步骤 4：target\ 构建产物（单独询问）
:: ──────────────────────────────────────────────────────────────
echo.
echo [4/4] target\ 构建产物...
if exist "%BASE%\target" (
    echo   target\ 目录存在，是否删除？(约 100MB)
    set /p "DELTARGET=  输入 Y 删除 / 回车跳过: "
    if /i "!DELTARGET!"=="Y" (
        echo   正在删除 target\...
        rmdir /s /q "%BASE%\target" 2>nul
        echo   target\ 已删除
        set /a TOTAL+=1
    ) else (
        echo   跳过 target\
    )
) else (
    echo   (target\ 不存在，跳过)
)

:: ──────────────────────────────────────────────────────────────
:: 汇总
:: ──────────────────────────────────────────────────────────────
echo.
echo ============================================================
set /a KB=%BYTES%/1024
set /a MB=%KB%/1024
echo  清理完成：共删除 %TOTAL% 个文件，释放约 %MB% MB (%BYTES% bytes)
echo ============================================================
echo.
pause
