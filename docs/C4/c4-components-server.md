# C4 Level 3：服务端组件视图

## 目的

展开 Clojure 单体内部的关键职责。以下都是同一 HTTP 应用中的逻辑组件，不是独立部署的微服务。

## 组件图

```mermaid
C4Component
  title Component Diagram - AspenToPID Server

  Container(spa, "Web 工作台", "ClojureScript", "浏览器 UI 与 API 客户端")
  ContainerDb(sqlite, "项目数据库", "SQLite", "版本与证据")
  Container(tools, "本地工具进程", "Python / Node.js", "布局与 DXF 执行器")

  Container_Boundary(backend, "本地 HTTP 应用（Clojure 单体）") {
    Component(http, "HTTP 路由与边界", "Reitit / Ring", "同源、JSON、大小与错误映射")
    Component(assets, "图纸与图例 API", "Clojure", "创建、读取、保存、恢复与冲突")
    Component(contracts, "契约与绘图依据", "Clojure", "快照校验、来源、门禁与差异")
    Component(versions, "版本事务", "next.jdbc", "不可变版本与原子提交")
    Component(repository, "SQL 仓储", "HugSQL / next.jdbc", "参数化访问资产与证据")
    Component(structure, "共享模型与支路操作", "Clojure", "显式预览、影响检查与专用提交")
    Component(reimport, "重导入与来源证据", "Clojure", "差异预览、逐项审计与原文件")
    Component(pid, "P&ID 候选", "Clojure", "占位候选与审核状态")
    Component(tables, "表格投影", "Clojure / POI", "按冻结版本生成 CSV / XLSX")
    Component(dxf, "DXF 受控交换", "Clojure / Python / Node", "导出、差异与审核回写")
    Component(layout, "布局检查", "Clojure / Python", "几何初筛，不修改图纸")
    Component(ai, "AI 提案", "Java HTTP", "可选模型请求与严格验证")
  }

  Rel(spa, http, "调用同源 API", "JSON / HTTP")
  Rel(http, assets, "分发资产请求")
  Rel(http, layout, "分发布局检查请求")
  Rel(http, ai, "分发提案请求")
  Rel(assets, contracts, "校验并生成绘图依据")
  Rel(assets, versions, "创建、保存与恢复版本")
  Rel(assets, structure, "预览和提交结构操作")
  Rel(assets, reimport, "预览和提交重导入")
  Rel(assets, pid, "生成和读取候选")
  Rel(assets, tables, "请求版本表格")
  Rel(assets, dxf, "请求受控交换")
  Rel(versions, contracts, "校验转换并冻结依据")
  Rel(versions, structure, "执行共享模型与支路事务")
  Rel(versions, reimport, "保存重导入审计")
  Rel(versions, repository, "事务读写")
  Rel(pid, versions, "读取已保存版本")
  Rel(tables, versions, "读取冻结快照")
  Rel(dxf, versions, "读取基线并保存审核版本")
  Rel(repository, sqlite, "读写版本与证据", "JDBC / SQLite")
  Rel(dxf, tools, "运行 DXF 工作进程", "stdin / stdout")
  Rel(layout, tools, "运行布局检查器", "stdin / stdout")
```

## 组件职责与边界

| 组件 | 主要职责 | 明确不做的事 |
| --- | --- | --- |
| HTTP 路由与边界 | 路由、同源/JSON/大小/UTF-8 检查、统一错误响应 | 不把浏览器校验当作信任边界 |
| 图纸与图例 API | 资产 CRUD、版本保存/恢复、能力查询 | 不直接拼 SQL，不自动合并冲突 |
| 契约与绘图依据 | 快照/P&ID 契约、来源与规则门禁、版本差异 | 不证明来源真实性或工程审批 |
| 版本事务 | `expected_version`、不可变版本、恢复为新版本 | 不覆盖历史，不静默接受旧基线 |
| SQL 仓储 | HugSQL/next.jdbc 参数化访问 | 不承载工程规则 |
| 共享模型与支路操作 | 显式分组、结构预览、跨页影响、专用提交 | 不推断跨页身份或工艺连接 |
| 重导入与来源证据 | 源文件重解析、差异预览、逐项审计 | 不用新文件中的待定值静默清空旧值 |
| P&ID 候选 | 生成阀门/测点占位候选、审核状态转换 | 不做选型、规范校验或正式 P&ID |
| 表格投影 | 从冻结版本生成设备/物流/候选表和 CSV/XLSX | 不把操作工况当设计条件 |
| DXF 受控交换 | 基线导出、差异检查、审核决定回写 | 不支持 DWG，不静默修改工程语义 |
| 布局检查 | 调用几何检查器并返回问题 | 不检查设备内件、规范或工程安全 |
| AI 提案 | 可选模型调用、有限上下文、严格响应验证 | 不直接保存或审批图纸 |

## 重要调用规则

- **所有持久化写入汇聚到版本事务**：普通保存、恢复、DXF 回写、重导入和结构操作都必须保持版本、依据和审计记录一致。
- **服务端重新校验**：浏览器完成即时反馈，但保存时仍由 `contract`、`store` 和领域操作再次检查。
- **工具输出是数据，不是执行指令**：布局检查器和 DXF 工作进程返回 JSON；AI 模型返回候选 JSON，均由应用验证后决定是否采用。
- **共享模型和支路使用专用路径**：普通旧客户端保存不能绕过连接点、身份和跨页影响检查。

## 源码证据

| 结论 | 来源 |
| --- | --- |
| 路由与 API 边界 | [src/clj/aspen_to_pid/web.clj:28](../../src/clj/aspen_to_pid/web.clj#L28)、[src/clj/aspen_to_pid/api.clj:34](../../src/clj/aspen_to_pid/api.clj#L34) |
| 资产版本 API | [src/clj/aspen_to_pid/api.clj:884](../../src/clj/aspen_to_pid/api.clj#L884) |
| 服务端契约 | [src/clj/aspen_to_pid/contract.clj:1](../../src/clj/aspen_to_pid/contract.clj#L1) |
| 依据与门禁 | [src/clj/aspen_to_pid/evidence.clj:1](../../src/clj/aspen_to_pid/evidence.clj#L1) |
| 版本事务 | [src/clj/aspen_to_pid/store.clj:710](../../src/clj/aspen_to_pid/store.clj#L710) |
| 共享模型 | [src/clj/aspen_to_pid/shared_model.clj:1](../../src/clj/aspen_to_pid/shared_model.clj#L1) |
| 重导入源解析 | [src/clj/aspen_to_pid/reimport_source.clj:1](../../src/clj/aspen_to_pid/reimport_source.clj#L1) |
| P&ID 候选 | [src/clj/aspen_to_pid/pid.clj:6](../../src/clj/aspen_to_pid/pid.clj#L6) |
| 表格投影 | [src/clj/aspen_to_pid/tables.clj:134](../../src/clj/aspen_to_pid/tables.clj#L134) |
| DXF 交换 | [src/clj/aspen_to_pid/dxf.clj:58](../../src/clj/aspen_to_pid/dxf.clj#L58) |
| 布局检查 | [src/clj/aspen_to_pid/pfd_layout.clj:32](../../src/clj/aspen_to_pid/pfd_layout.clj#L32) |
| AI 提案 | [src/clj/aspen_to_pid/ai_proposal.clj:397](../../src/clj/aspen_to_pid/ai_proposal.clj#L397) |
