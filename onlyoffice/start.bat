@echo off
setlocal enabledelayedexpansion

echo ============================================================
echo   OnlyOffice Document Server  ^|  Claw 集成启动脚本
echo ============================================================
echo.

rem ---- 配置区 ----
set OO_PORT=8088
set OO_CONTAINER=claw-onlyoffice
set OO_IMAGE=onlyoffice/documentserver-ee:9.0.4.1
set OO_DATA=%~dp0data

rem ALLOW_PRIVATE_IP_ADDRESS=true
rem   OnlyOffice 默认禁止回调私有 IP（127.0.0.1 / 192.168.x.x 等）以防 SSRF 攻击。
rem   在本地/内网部署场景下必须开启，否则保存文件时 OnlyOffice 报
rem   "DNS lookup is not allowed. Because, It is private IP address."
rem   并弹出"这份文件无法保存"。
rem   如需关闭，将下方改为 false（仅限 OnlyOffice 可访问外网地址时）。
set OO_ALLOW_PRIVATE=true

rem ---- 检查 Docker ----
docker info >nul 2>&1
if errorlevel 1 (
    echo [错误] Docker 未运行，请先启动 Docker Desktop
    pause
    exit /b 1
)

rem ---- 检查容器是否已存在 ----
docker inspect %OO_CONTAINER% >nul 2>&1
if not errorlevel 1 (
    rem 检查已有容器是否携带 ALLOW_PRIVATE_IP_ADDRESS 变量（旧版容器不含此变量）
    docker inspect --format "{{range .Config.Env}}{{println .}}{{end}}" %OO_CONTAINER% 2>nul | findstr "ALLOW_PRIVATE_IP_ADDRESS=true" >nul 2>&1
    if errorlevel 1 (
        echo [升级] 检测到旧版容器缺少 ALLOW_PRIVATE_IP_ADDRESS 环境变量。
        echo [升级] 自动重建容器以修复"文件无法保存"问题，数据卷不受影响...
        echo.
        docker stop %OO_CONTAINER% >nul 2>&1
        docker rm   %OO_CONTAINER% >nul 2>&1
        goto :create_container
    )
    echo [信息] 容器 %OO_CONTAINER% 已存在，正在启动...
    docker start %OO_CONTAINER%
    goto :check_running
)

rem ---- 创建数据目录 ----
if not exist "%OO_DATA%" mkdir "%OO_DATA%"

echo [信息] 首次启动，拉取镜像（约 1-2 GB，请耐心等待）...
echo [信息] OnlyOffice 将监听端口: %OO_PORT%
echo.

:create_container
docker run -d ^
  --name %OO_CONTAINER% ^
  --restart=unless-stopped ^
  -p %OO_PORT%:80 ^
  -v "%OO_DATA%\logs:/var/log/onlyoffice" ^
  -v "%OO_DATA%\data:/var/www/onlyoffice/Data" ^
  -v "%OO_DATA%\lib:/var/lib/onlyoffice" ^
  -v "%OO_DATA%\db:/var/lib/postgresql" ^
  -e JWT_ENABLED=false ^
  -e ALLOW_PRIVATE_IP_ADDRESS=%OO_ALLOW_PRIVATE% ^
  %OO_IMAGE%

if errorlevel 1 (
    echo [错误] 容器启动失败，请检查 Docker 日志
    pause
    exit /b 1
)

:check_running
echo.
echo [等待] OnlyOffice 启动中（首次约 30-60 秒）...
set /a cnt=0

:wait_loop
set /a cnt+=1
if %cnt% gtr 30 goto :timeout_label
timeout /t 2 /nobreak >nul
docker exec %OO_CONTAINER% curl -sf http://localhost/healthcheck >nul 2>&1
if not errorlevel 1 goto :ready_label
goto :wait_loop

:timeout_label
echo [警告] 等待超时，服务可能仍在启动，请稍后访问
goto :done_label

:ready_label
echo [成功] OnlyOffice Document Server 已就绪！
echo.

:done_label
echo ============================================================
echo   访问地址:  http://localhost:%OO_PORT%
echo   健康检查:  http://localhost:%OO_PORT%/healthcheck
echo   Claw 集成: 在 Claw 设置页中填写 OnlyOffice 地址
echo              http://localhost:%OO_PORT%
echo.
echo   私有 IP 回调: ALLOW_PRIVATE_IP_ADDRESS=%OO_ALLOW_PRIVATE%
echo   （本地/内网部署必要设置，防止"文件无法保存"弹窗）
echo ============================================================
echo.
echo 提示: 关闭本窗口不会停止服务（容器后台运行）
echo 停止服务请运行: stop.bat
echo.
pause
