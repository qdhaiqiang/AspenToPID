# C4 Level 4：当前本地部署

## 目的

描述代码当前支持的运行形态，而不是虚构生产架构。仓库没有提供容器编排、云部署、反向代理、身份服务或 CI/CD 配置，因此本图只覆盖工程师工作站上的本地运行。

## 部署图

```mermaid
C4Deployment
  title Deployment Diagram - Current Local Runtime

  Deployment_Node(workstation, "工程师工作站", "本地开发环境") {
    Deployment_Node(browser, "浏览器", "Chrome / Edge 等") {
      Container(spa, "Web 工作台", "ClojureScript / React", "静态资源与浏览器状态")
      ContainerDb(browserStore, "浏览器本地存储", "IndexedDB / localStorage", "草稿与图例缓存")
    }

    Deployment_Node(runtime, "本地运行时", "JDK 21 + Clojure CLI") {
      Container(backend, "本地 HTTP 应用", "Clojure / Undertow", "监听 127.0.0.1:3188")
      Container(tools, "按需工具进程", "Python 3 / Node.js", "布局检查与 DXF")
    }

    Deployment_Node(dataDir, "项目数据目录", "文件系统") {
      ContainerDb(sqlite, "项目数据库", "SQLite", "data/aspen-p0.sqlite")
    }
  }

  Deployment_Node(aiHost, "可选模型主机", "本机或远程 HTTPS") {
    Container_Ext(ai, "OpenAI 兼容模型服务", "HTTP API", "改图提案")
  }

  Deployment_Node(cadHost, "CAD 工作站", "AutoCAD 等") {
    Container_Ext(cad, "CAD 应用", "DXF 文件", "用户编辑并回传")
  }

  Rel(spa, backend, "加载页面并调用 API", "127.0.0.1:3188 / HTTP")
  Rel(spa, browserStore, "保存恢复草稿", "浏览器存储")
  Rel(backend, sqlite, "读写项目版本", "JDBC / SQLite 文件")
  Rel(backend, tools, "启动子进程", "stdin / stdout")
  Rel(backend, ai, "可选提案请求", "HTTPS / 本机 HTTP")
  Rel(spa, cad, "人工下载和回传 DXF", "文件")
```

## 当前启动链

1. `npm ci` 安装前端依赖，Python 虚拟环境安装 `requirements-poc.txt`。
2. 生成 fixture/资源并编译 ClojureScript 浏览器构建。
3. `python3 scripts/start_app.py` 解析本机模型配置后，通过 `clojure -M:run` 启动服务。
4. Integrant 打开 SQLite、执行迁移、装配 CAD 适配器与 HTTP handler。
5. Undertow 仅监听 `127.0.0.1:3188`；浏览器访问本地页面。
6. 布局检查或 DXF 请求到达时，服务端按需启动 Python/Node 子进程。

## 配置与密钥边界

| 配置 | 用途 | 存储位置 |
| --- | --- | --- |
| `ASPEN_P0_DB_PATH` | 覆盖 SQLite 文件路径 | 进程环境 |
| `ASPEN_P0_PYTHON` | 指定布局/DXF Python 可执行文件 | 进程环境 |
| `ASPEN_AI_ENDPOINT` | 模型服务地址 | 进程环境或本机配置 |
| `ASPEN_AI_MODEL` | 模型名称 | 进程环境或本机配置 |
| `ASPEN_AI_API_KEY` | 可选 Bearer 密钥 | 仅进程环境/本机配置，不返回客户端 |
| `ASPEN_AI_PROFILE_FILE` | 指向本机 provider profile | 进程环境或本机 `.env` |

模型端点只允许 HTTPS，或 `localhost`/`127.0.0.1`/`::1` 的本机 HTTP；凭据不能出现在 URL 中。

## 生产部署未知项

以下内容在当前仓库中没有实现证据，部署前必须另行设计：

- 公网入口、TLS、反向代理、防火墙和速率限制。
- 可信身份、项目/图纸权限、租户隔离和审计签署。
- 多用户数据库选型、迁移、备份保留、加密和恢复演练。
- 密钥管理、模型供应商白名单和数据出境策略。
- 容器镜像、编排、CI/CD、监控、日志脱敏和可用性目标。
- 真实 Aspen 与 AutoCAD 所在环境的受控集成和验收。

## 源码证据

| 结论 | 来源 |
| --- | --- |
| 本机端口和数据库路径 | [resources/system.edn:1](../../resources/system.edn#L1) |
| 启动入口 | [src/clj/aspen_to_pid/core.clj:8](../../src/clj/aspen_to_pid/core.clj#L8) |
| 启动器与模型配置 | [scripts/start_app.py:40](../../scripts/start_app.py#L40) |
| 环境变量示例 | [.env.example:1](../../.env.example#L1) |
| 当前运行环境说明 | [README.md:15](../../README.md#L15) |
| SQLite 快照与恢复边界 | [scripts/sqlite_snapshot.py:13](../../scripts/sqlite_snapshot.py#L13) |
| 无生产部署与多用户能力 | [docs/正式交付待办清单.md:57](../正式交付待办清单.md#L57) |
