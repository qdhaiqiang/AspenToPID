# AspenToPID C4 架构文档

更新日期：2026-11-25
基线：当前 `main` 工作树，文档只描述已经能在源码中核对的功能。

## 阅读顺序

| 文档 | C4 层级 | 回答的问题 |
| --- | --- | --- |
| [系统上下文](c4-context.md) | Level 1 · Context | 谁使用系统，系统与哪些外部对象交换信息？ |
| [容器视图](c4-containers.md) | Level 2 · Container | 浏览器、服务端、数据库和本地工具如何组成系统？ |
| [服务端组件视图](c4-components-server.md) | Level 3 · Component | Clojure 单体内哪些模块承担契约、版本、工程规则和交换职责？ |
| [导入到保存](c4-dynamic-import-save.md) | Dynamic | 本地 JSON 如何变成可编辑图册并原子保存为版本？ |
| [DXF 受控往返](c4-dynamic-dxf.md) | Dynamic | DXF 导出、差异检查和审核回写如何保持版本边界？ |
| [当前本地部署](c4-deployment.md) | Level 4 · Deployment | 当前程序实际运行在哪台机器和哪些进程中？ |

Context 与 Container 是理解本项目的主图；Component 图只展开服务端关键职责，Dynamic 图只覆盖两条最重要的跨容器流程。

## 已确认的系统形态

- **单机本地原型**：HTTP 服务默认监听 `127.0.0.1:3188`，不是公网服务。依据：[resources/system.edn:1](../../resources/system.edn#L1)。
- **浏览器工作台 + Clojure 单体**：ClojureScript 前端由同一服务提供静态资源；后端使用 Kit、Undertow、Reitit、Integrant。依据：[src/clj/aspen_to_pid/web.clj:28](../../src/clj/aspen_to_pid/web.clj#L28)、[src/cljs/aspen_to_pid/frontend/app.cljs:537](../../src/cljs/aspen_to_pid/frontend/app.cljs#L537)。
- **SQLite 持久化**：图纸、图例、依据、DXF 审核、重导入与输入源证据保存在本地 SQLite；版本保存使用事务和预期版本号。依据：[src/clj/aspen_to_pid/store.clj:710](../../src/clj/aspen_to_pid/store.clj#L710)。
- **按需本地工具进程**：布局检查和 DXF 交换通过子进程调用 Python/Node 脚本，不提供独立网络服务。依据：[src/clj/aspen_to_pid/pfd_layout.clj:12](../../src/clj/aspen_to_pid/pfd_layout.clj#L12)、[src/clj/aspen_to_pid/dxf.clj:37](../../src/clj/aspen_to_pid/dxf.clj#L37)。
- **可选模型边界**：只有显式配置 `ASPEN_AI_ENDPOINT` 和 `ASPEN_AI_MODEL` 后才调用 OpenAI 兼容接口；模型只返回提案，不直接修改图纸。依据：[src/clj/aspen_to_pid/ai_proposal.clj:15](../../src/clj/aspen_to_pid/ai_proposal.clj#L15)。

## 建模约定

1. **容器不等于微服务**。本项目的 Clojure 名字空间是单体内组件；Python/Node 工具虽为独立进程，但随应用按需启动，不是常驻服务。
2. **外部系统只画黑盒**。不推断 Aspen、AutoCAD 或模型服务内部结构。
3. **人工文件交换不画成 API 集成**。DXF 由用户下载、编辑、回传；当前没有实时 CAD 连接。
4. **未知不补画**。以下内容没有足够实现证据，统一列为待确认或未实现。

## 未知与待确认登记

| 事项 | 当前结论 | 证据或边界 |
| --- | --- | --- |
| Aspen 原生 `.apw` / `.bkp` 解析 | 未实现 | 导入的是项目约定的 JSON/交换格式；见 [src/cljs/aspen_to_pid/frontend/aspen-flowsheet-import.js:1](../../src/cljs/aspen_to_pid/frontend/aspen-flowsheet-import.js#L1)。 |
| 通用 Aspen COM 提取器 | 未实现且未在真实环境验收 | 见 [docs/通用Aspen流程导入.md:21](../通用Aspen流程导入.md#L21)。 |
| 真实多设备连续工艺数据 | 不足，需工程师核对 | 当前连续候选含待确认假设，见 [README.md:38](../../README.md#L38)。 |
| DWG / AutoCAD 原生读写 | 未实现 | 当前只有受控 DXF 路径，见 [src/clj/aspen_to_pid/cad.clj:10](../../src/clj/aspen_to_pid/cad.clj#L10)。 |
| 真实 AutoCAD 往返验收 | 待验证 | 现有实验使用 ezdxf，不是 AutoCAD，见 [README.md:169](../../README.md#L169)。 |
| 客户图例与行业规范符合性 | 待工程审签 | 内置图例和自动布局不等于规范证明，见 [README.md:7](../../README.md#L7)。 |
| 用户认证、权限、租户与多人实时协作 | 未实现 | 当前为单用户本地原型，见 [docs/图纸协作实施边界.md:3](../图纸协作实施边界.md#L3)。 |
| 生产部署拓扑、TLS、备份策略、CI/CD | 未定义 | 仓库未提供生产部署配置；当前仅本机监听。 |
| 模型供应商与生产模型配置 | 由部署方显式配置 | 支持 HTTPS 或本机 HTTP 的 OpenAI 兼容端点；密钥不进入图纸。 |
| 正式审批工作流 | 未实现 | 界面中的修改人、审核人和候选状态均未经身份认证。 |

## 核心不变量

- 图纸与图例历史版本不可变；恢复历史会创建新版本。
- 普通保存使用 `expected_version`；冲突时保留浏览器草稿，不自动合并工艺连接。
- 源文件摘要、字段来源和未知值必须保留；缺失数据标为待定，不以零或猜测补齐。
- 布局检查只是几何初筛；P&ID 是候选；DXF 指纹不是数字签名；这些结果都不替代工程审核。
