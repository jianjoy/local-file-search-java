# 🔍 LocalFileSearch — 本地全文检索工具（Java + Lucene）

> 基于 **Apache Lucene 9** 的高性能本地文件全文搜索工具  
> 支持多核并发索引 · 文档内容提取 · 拼音检索 · 语义标签分类

---

## ✨ 特性

| 特性 | 说明 |
|------|------|
| ⚡ 多核并发索引 | Walker 线程 + N 个 Parser 线程，充分利用 CPU 所有核心 |
| 📄 文档内容提取 | 集成 Apache Tika，支持 PDF / Word / Excel / PPT / 代码 / 纯文本 |
| 🔍 全文搜索 | Lucene 标准分词，搜索文件名 + 路径 + 文档内容，按相关度排序 |
| 🀄 拼音检索 | 支持拼音首字母缩写或全拼搜索中文文件名（如 `bb` → 报表.xlsx） |
| 🏷 语义标签 | 自动识别业务分类（财务/合同/代码等）和软件厂商标签 |
| 📦 **文档过滤** | `--doc-only` 或界面按钮，一键屏蔽 exe/dll/zip/图片/视频等 |
| 🔄 近实时刷新 | `SearcherManager` NRT，索引完成后无需重启即可搜索新内容 |
| 🌐 内嵌 HTTP 服务 | 基于 JDK `com.sun.net.httpserver`，零外部依赖 |
| 📝 在线编辑 | Monaco Editor 代码编辑 + OnlyOffice 集成（Office 文档在线编辑） |
| 🎨 现代 Web 界面 | 深色主题，侧边栏分类/目录树，实时索引进度，排序筛选 |

---

## 🚀 快速开始

### 环境要求

- Java 17+（推荐 Java 21/23）
- Maven 3.6+

### 构建

```bash
# Linux / macOS
./build.sh

# Windows
build.bat
```

构建完成后生成 `target/local-file-search-1.0.0.jar`。

### 配置

编辑 `claw.conf`，填写要索引的目录：

```
# claw.conf
/home/user/Documents
/data/projects
```

### 启动

```bash
# Linux / macOS
chmod +x run.sh
./run.sh

# 指定参数
./run.sh --root /data --port 8080 --doc-only
```

```bat
:: Windows
run.bat

:: 指定参数
run.bat --root D:\docs --port 8080 --doc-only
```

启动后访问 **http://localhost:18080**

---

## ⚙️ 命令行参数

| 参数 | 默认值 | 说明 |
|------|--------|------|
| `--root <dir>` | 必填（或 claw.conf） | 要索引的根目录，可重复 |
| `--index-dir <dir>` | `./claw-index` | Lucene 索引存储位置 |
| `--web-dir <dir>` | `./src/main/web` | 静态前端文件目录 |
| `--port <n>` | `18080` | HTTP 服务端口 |
| `--workers <n>` | CPU 核数 | 索引并发线程数 |
| `--doc-only` | 关 | **只索引文档类型文件** |
| `--skip-ext <exts>` | 空 | 额外跳过的扩展名，逗号分隔 |
| `--no-index` | 关 | 启动时不重建索引（使用已有索引） |
| `--reindex-only` | 关 | 只建索引，不启动 HTTP 服务 |

---

## 📄 文件类型过滤说明

### `--doc-only` 模式（推荐）

只索引以下类型（可在 `FileTypeFilter.java` 自定义）：

- **文档**：pdf, doc, docx, xls, xlsx, ppt, pptx, odt, epub, rtf
- **文本**：txt, md, csv, log, rst
- **代码**：java, py, js, ts, go, rs, c, cpp, cs, rb, php, swift, kt, vue, svelte…
- **配置**：json, yaml, toml, ini, xml, html, css, sql, sh, bat…

### 默认模式

索引所有文件，但跳过已知无文本内容的二进制类型：

- ❌ 跳过：exe, dll, zip, tar, gz, 7z, rar, jar, war, iso
- ❌ 跳过：jpg, png, gif, mp3, mp4, avi, mkv
- ❌ 跳过：db, sqlite, class, pyc, o, obj, ttf…

---

## 🔌 REST API

| 接口 | 方法 | 说明 |
|------|------|------|
| `/api/search` | GET | 全文搜索 |
| `/api/browse` | GET | 浏览目录 |
| `/api/tree` | GET | 目录树 facet |
| `/api/tags/semantic` | GET | 语义标签分组 |
| `/api/index` | POST | 触发索引（增量/重建） |
| `/api/index/progress` | GET | 轻量进度轮询 |
| `/api/index/cancel` | POST | 终止索引 |
| `/api/index/delete` | POST | 删除指定目录索引 |
| `/api/index/rebuild` | POST | 重建指定目录索引 |
| `/api/status` | GET | 查看状态 + 索引历史 |
| `/api/config` | GET/POST | 读写配置 |
| `/api/file/read` | GET | 读取文本文件（限 5MB） |
| `/api/file/save` | POST | 保存文本文件 |
| `/api/file/download` | GET | 下载/预览文件 |
| `/api/oo/editor` | GET | OnlyOffice 编辑器页面 |

### 搜索参数

```
GET /api/search?q=关键词&page=0&size=20&ext=pdf&dir=/data&semanticTag=财务&sort=mtime&mode=all
```

| 参数 | 类型 | 说明 |
|------|------|------|
| `q` | string | 搜索关键词 |
| `page` | int | 页码，0-based |
| `size` | int | 每页条数（最大 200） |
| `docOnly` | 0/1 | 只返回文档类型 |
| `ext` | string | 扩展名过滤（逗号分隔） |
| `dir` | string | 目录前缀过滤 |
| `semanticTag` | string | 语义标签过滤（逗号分隔） |
| `sort` | string | `score`/`mtime`/`size`/`name` |
| `mode` | string | `all`/`filename`/`content` |

---

## 🏗️ 工程结构

```
local-file-search-java/
├── pom.xml                          # Maven 配置（Lucene + Tika + Jackson + pinyin4j）
├── claw.conf                        # 根目录配置
├── build.bat / build.sh             # 构建脚本
├── run.bat / run.sh                 # 启动脚本
└── src/main/
    ├── java/com/claw/
    │   ├── db/
    │   │   └── ClawDB.java          # SQLite 状态持久化（索引历史/命中统计）
    │   ├── model/
    │   │   ├── FileDoc.java
    │   │   ├── SearchItem.java      # 单条结果（含 semanticTags/nameOnly）
    │   │   └── SearchResult.java
    │   ├── filter/
    │   │   └── FileTypeFilter.java  # 文件类型三层策略：DOC全文/BINARY名称/SKIP
    │   ├── indexer/
    │   │   └── ClawIndexer.java     # 多线程索引构建器（Walker + N Parser）
    │   ├── searcher/
    │   │   └── ClawSearcher.java    # SearcherManager NRT 搜索器
    │   ├── tagger/
    │   │   └── SemanticTagger.java  # 语义标签分类器
    │   ├── stats/
    │   │   └── ClawStats.java       # 命中统计（委托 ClawDB）
    │   ├── util/
    │   │   └── PinyinUtil.java      # 拼音索引工具
    │   └── server/
    │       ├── ClawConfig.java      # 配置持久化（JSON）
    │       ├── ClawHttpServer.java  # 内嵌 HTTP 服务 + 所有 API 端点
    │       └── ClawServer.java      # 主入口
    ├── resources/
    │   └── logback.xml             # 日志配置
    └── web/
        └── index.html              # 前端单页应用
```

---

## 🔧 性能调优

```bash
# 增大 JVM 堆（推荐机器内存的一半）
./run.sh -Xmx4g --root /data

# 只索引文档（大幅减少索引体积和时间）
./run.sh --root /data --doc-only

# 指定工作线程数（建议 = CPU 核数）
./run.sh --root /data --workers 16
```

---

## 📊 与 Python 版本对比

| 项目 | Python + SQLite FTS5 | **Java + Lucene** |
|------|---------------------|-------------------|
| 索引引擎 | SQLite FTS5 (trigram) | Apache Lucene 9 |
| 多核索引 | 单进程为主 | **原生多线程，充分利用所有核心** |
| 内容提取 | 仅纯文本 | **Tika 提取 PDF/Word/Excel 等** |
| 搜索性能 | 百万级有瓶颈 | **倒排索引，亿级毫秒响应** |
| 拼音检索 | ❌ | **✅ 首字母 + 全拼** |
| 语义分类 | ❌ | **✅ 自动标签（财务/代码/厂商等）** |
| 在线编辑 | ❌ | **✅ Monaco + OnlyOffice** |
| 非文档过滤 | 需手动配置 | **✅ 一键 --doc-only** |
| 状态持久化 | ❌ | **✅ SQLite（索引历史/统计）** |
| 部署 | Python 环境 | **单 JAR，Java 17+ 即可** |

---

## 📝 许可

MIT License
