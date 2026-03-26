# OnlyOffice Document Server — Claw 集成部署说明

## 前提条件

- 安装 [Docker Desktop for Windows](https://www.docker.com/products/docker-desktop/)
- Docker Desktop 已启动运行

## 快速启动

```bat
onlyoffice\start.bat
```

首次运行会自动拉取镜像（约 1-2 GB），之后启动只需几秒。

启动成功后访问 http://localhost:8088 可看到 OnlyOffice 欢迎页。

## 在 Claw 中配置

在 Claw 设置页 → "OnlyOffice 服务地址" 填入：

```
http://localhost:8088
```

保存后，搜索结果中的 `.docx` / `.xlsx` / `.pptx` 文件将显示 **📝 编辑** 按钮，
点击后在弹窗中用 OnlyOffice 完整编辑器打开。

## 端口冲突

默认端口 **8088**，如需修改，编辑 `start.bat` 中的：

```bat
set OO_PORT=8088
```

同时在 Claw 设置页更新 OnlyOffice 地址。

## 停止 / 重启

```bat
onlyoffice\stop.bat   # 停止
onlyoffice\start.bat  # 再次启动（不会重新拉镜像）
```

---

## 常见问题排错

### 问题：弹出"这份文件无法保存，请检查连接设置或联系您的管理员"

**根因：OnlyOffice 私有 IP 安全限制**

OnlyOffice 出于防 SSRF（服务端请求伪造）考虑，默认拒绝向私有 IP 地址（`127.0.0.1`、`192.168.x.x`、`10.x.x.x` 等）发起回调请求。  
当它保存文档时需要回调 Claw 的 `/api/file/oo-callback` 端点，而默认回调地址是 `http://localhost:18080`，localhost 解析到 `127.0.0.1`，被 OnlyOffice 容器拦截并报错：

```
Error: DNS lookup 127.0.0.1(family:4, host:localhost) is not allowed.
       Because, It is private IP address.
```

**解决方案 A（推荐，已内置）：开启允许私有 IP 回调**

`start.bat` 默认已加入 `-e ALLOW_PRIVATE_IP_ADDRESS=true`，适用于所有本地/内网部署场景。

如果你**之前**用老版本 `start.bat` 创建的容器不含此变量，重新运行 `start.bat` 会自动检测并重建容器（数据卷不受影响）。

也可以手动重建：

```bat
docker stop claw-onlyoffice
docker rm   claw-onlyoffice
onlyoffice\start.bat
```

**解决方案 B：填写宿主机真实 LAN IP**

适用于无法修改容器环境变量的情况。在 Claw 设置页 → **"Claw 外部地址"** 填入宿主机的局域网 IP：

```
http://192.168.1.100:18080
```

这样 OnlyOffice 回调时访问的是真实 LAN IP，不经过 localhost，绕开私有 IP 限制。  
查看宿主机 IP：打开 PowerShell → `ipconfig` → 找 "以太网适配器" 或 "WLAN" 下的 IPv4 地址。

> 两种方案可同时使用，方案 A 更简单，方案 B 适合需要严格安全配置的场景。

---

## 技术说明

### 工作流程

```
浏览器打开 Claw（:18080）→ 点击"📝 编辑"
  → Claw 后端生成编辑器页面，iframe 加载 OnlyOffice JS
  → OnlyOffice Server（:8088）拉取文件（GET /api/file/download）
  → 用户编辑
  → 用户保存/关闭 → OnlyOffice 回调（POST /api/file/oo-callback）
  → Claw 下载最新版本并覆盖写入本地文件
```

### 环境变量说明

| 变量 | 默认值 | 说明 |
|------|--------|------|
| `JWT_ENABLED` | `false` | 关闭 JWT 鉴权，适合本地内网 |
| `ALLOW_PRIVATE_IP_ADDRESS` | `true` | 允许向私有 IP 发起回调，**本地部署必须开启** |

### 安全说明

- `JWT_ENABLED=false`：关闭 JWT 鉴权，适合本地内网使用
- `ALLOW_PRIVATE_IP_ADDRESS=true`：允许私有 IP 回调，生产环境建议改用真实域名/IP 后关闭
- 只允许操作已配置索引根目录下的文件（Claw 服务端安全校验）
- 如需生产环境使用，建议开启 JWT 并配置密钥

### 数据持久化

容器数据挂载在 `onlyoffice/data/` 目录下，包括日志、临时文件等。
重启容器、重建容器数据均不会丢失。
