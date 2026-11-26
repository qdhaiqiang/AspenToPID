# C4 Level 2：容器视图

## 目的

展示可运行单元及其通信方式。本项目不是微服务架构：一个 Clojure HTTP 应用承担服务端职责，Python/Node 脚本是同机按需工具，不是常驻服务。

## 容器图

```mermaid
C4Container
  title Container Diagram - AspenToPID

  Person(engineer, "工艺/图纸工程师", "使用浏览器工作台")

  System_Boundary(system, "AspenToPID") {
    Container(spa, "Web 工作台", "ClojureScript, Reagent, React, X6, ELK", "导入、绘图、审核、版本与交换界面")
    Container(backend, "本地 HTTP 应用", "Clojure 1.12, Kit, Undertow, Reitit", "路由、契约、版本与工程规则")
    ContainerDb(sqlite, "项目数据库", "SQLite", "不可变版本、依据与源文件证据")
    Container(tools, "本地工具进程", "Python 3, Node.js, ezdxf", "按请求执行布局检查和 DXF 交换")
    ContainerDb(browserStore, "浏览器本地存储", "localStorage / IndexedDB", "图例草稿与未保存图纸恢复")
  }

  System_Ext(aspen, "Aspen Plus / 模拟源", "无直接集成；用户整理为 JSON")
  System_Ext(cad, "CAD 工作站", "用户下载并回传 DXF")
  System_Ext(ai, "OpenAI 兼容模型服务", "可选；HTTPS 或本机 HTTP")

  Rel(engineer, aspen, "整理模拟结果为约定 JSON", "人工文件流程")
  Rel(engineer, spa, "导入、编辑、核查和保存")
  Rel(spa, backend, "读取静态资源并调用 API", "同源 HTTP")
  Rel(spa, browserStore, "暂存图例和恢复草稿", "localStorage / IndexedDB")
  Rel(backend, sqlite, "读写版本、依据和证据", "JDBC / SQLite")
  Rel(backend, tools, "启动工具并传递 JSON", "子进程 stdin / stdout")
  Rel(backend, ai, "请求改图提案", "HTTPS / 本机 HTTP")
  Rel(spa, cad, "下载 DXF", "用户文件交换")
  Rel(cad, spa, "回传 DXF", "用户文件交换")
```

## 容器职责

### Web 工作台

- 浏览器内读取本地 JSON，计算 SHA-256，执行严格 JSON、Schema、端口方向、单位和组成校验。
- 使用 re-frame 保存当前会话状态；X6/ELK 负责图面与布局。
- 使用 localStorage 缓存图例草稿，使用 IndexedDB 保存未提交图纸和源字节，支持多标签页冲突保护。
- 通过同源 `/api/...` 调用服务端，不直接访问 SQLite。

### 本地 HTTP 应用

- 由 Integrant 装配数据库、CAD 适配器和 HTTP handler。
- 提供静态工作台、健康检查、资产版本、依据、共享模型、重导入、P&ID、表格、布局检查、AI 提案和 DXF 路由。
- 对请求执行同源、Content-Type、大小、UTF-8、严格 JSON 和错误码边界检查。
- 所有写版本路径最终进入服务端事务；浏览器校验不能替代服务端契约。

### 项目数据库

- 默认文件为 `data/aspen-p0.sqlite`，可由 `ASPEN_P0_DB_PATH` 覆盖。
- 核心表包括 `assets`、`asset_versions`、`drawing_evidence`、`dxf_reviews`、`input_source_evidence`、`reimport_evidence`、共享模型/迁移计划和支路预览记录。
- 数据库保存输入源证据字节和摘要，但不上传原始 DXF；浏览器本地草稿也不等于服务端版本。

### 本地工具进程

- 布局检查：Clojure 启动 `scripts/pfd_layout_worker.py`，后者调用仓库内固定版本 Equinor 检查器。
- DXF：Clojure 启动 `scripts/dxf_exchange.py`，Python 使用 ezdxf，并按需调用 `scripts/dxf_layout.cjs` 复用前端布局逻辑。
- 工具通过 stdin/stdout 交换 JSON，有超时和大小限制；没有监听端口，不作为 API 服务。

## 关键通信边界

| 调用方 | 被调用方 | 协议 | 说明 |
| --- | --- | --- | --- |
| Web 工作台 | HTTP 应用 | 同源 HTTP/JSON | 版本、依据、表格、提案和交换 |
| Web 工作台 | 浏览器本地存储 | IndexedDB/localStorage | 仅当前浏览器 origin |
| HTTP 应用 | SQLite | JDBC/SQLite | 版本事务与不可变证据 |
| HTTP 应用 | Python/Node 工具 | 子进程 stdin/stdout | 布局与 DXF，不跨网络 |
| HTTP 应用 | 模型服务 | HTTPS 或本机 HTTP | 可选；严格校验模型返回 |
| Web 工作台 | CAD 工作站 | 人工文件交换 | DXF 下载/回传，不是 API |

## 源码证据

| 结论 | 来源 |
| --- | --- |
| Clojure 与 ClojureScript 技术栈 | [deps.edn:1](../../deps.edn#L1)、[package.json:17](../../package.json#L17) |
| 前端浏览器构建入口 | [shadow-cljs.edn:5](../../shadow-cljs.edn#L5) |
| 服务装配与本机端口 | [resources/system.edn:1](../../resources/system.edn#L1)、[src/clj/aspen_to_pid/core.clj:8](../../src/clj/aspen_to_pid/core.clj#L8) |
| HTTP 路由集合 | [src/clj/aspen_to_pid/web.clj:28](../../src/clj/aspen_to_pid/web.clj#L28) |
| 浏览器 API 客户端 | [src/cljs/aspen_to_pid/frontend/remote.cljs:55](../../src/cljs/aspen_to_pid/frontend/remote.cljs#L55) |
| IndexedDB 草稿冲突保护 | [src/cljs/aspen_to_pid/frontend/draft-recovery.js:24](../../src/cljs/aspen_to_pid/frontend/draft-recovery.js#L24) |
| SQLite 打开与迁移 | [src/clj/aspen_to_pid/store.clj:26](../../src/clj/aspen_to_pid/store.clj#L26) |
| 资产与版本表 | [resources/migrations/202611180001-create-versions.up.sql:1](../../resources/migrations/202611180001-create-versions.up.sql#L1) |
| 输入源证据表 | [resources/migrations/202611230003-create-input-source-evidence.up.sql:1](../../resources/migrations/202611230003-create-input-source-evidence.up.sql#L1) |
| 本地工具进程 | [src/clj/aspen_to_pid/pfd_layout.clj:12](../../src/clj/aspen_to_pid/pfd_layout.clj#L12)、[src/clj/aspen_to_pid/dxf.clj:37](../../src/clj/aspen_to_pid/dxf.clj#L37) |
