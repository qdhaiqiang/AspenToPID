# C4 Dynamic：从本地 JSON 导入到版本保存

## 目的

说明最重要的数据闭环：用户选择本地 JSON，浏览器严格解析并映射为工艺模型，编辑形成完整图册快照，服务端重新校验后原子保存。该流程同时覆盖首次创建 V1 和基于 `expected_version` 保存新版本。

## 动态图

```mermaid
C4Dynamic
  title Dynamic Diagram - Import and Save Drawing Version

  Person(engineer, "工艺/图纸工程师", "选择文件并保存图纸")

  Container_Boundary(workbench, "浏览器工作台") {
    Component(fileReader, "文件读取与摘要", "Web Crypto / JS", "严格读取不超过 2 MB 的 JSON")
    Component(mapper, "映射与校验", "JS / Ajv", "检查格式、端口、单位和引用")
    Component(editor, "编辑状态", "ClojureScript / re-frame", "图册、画布、候选与来源")
    Component(remote, "版本客户端", "fetch", "组装快照与预期版本号")
  }

  ContainerDb(browserStore, "浏览器恢复草稿", "IndexedDB", "未保存快照与源字节")

  Container_Boundary(server, "本地 HTTP 应用") {
    Component(http, "HTTP 边界", "Reitit / Ring", "同源、JSON、大小与错误映射")
    Component(contracts, "服务端契约", "Clojure", "重新校验快照与转换")
    Component(versions, "版本事务", "next.jdbc", "不可变版本与冲突控制")
    Component(evidence, "绘图依据", "Clojure", "冻结来源、门禁与差异")
    Component(repo, "SQL 仓储", "HugSQL / next.jdbc", "写入版本与证据")
  }

  ContainerDb(sqlite, "项目数据库", "SQLite", "图纸、图例与证据")

  Rel(engineer, fileReader, "1. 选择本地 JSON")
  Rel(fileReader, mapper, "2. 严格解析并计算 SHA-256")
  Rel(mapper, editor, "3. 校验通过后载入候选")
  Rel(editor, browserStore, "4. 暂存未保存草稿", "IndexedDB")
  Rel(engineer, remote, "5. 请求保存图纸")
  Rel(remote, http, "6. 创建版本或提交 expected_version", "JSON / HTTP")
  Rel(http, contracts, "7. 校验请求与快照")
  Rel(contracts, versions, "8. 进入版本事务")
  Rel(versions, evidence, "9. 冻结依据、门禁和差异")
  Rel(versions, repo, "10. 原子写入版本与证据")
  Rel(repo, sqlite, "11. 提交不可变记录", "JDBC / SQLite")
  Rel(versions, http, "12. 返回版本或冲突")
  Rel(http, remote, "13. 返回 JSON 状态", "HTTP")
  Rel(remote, editor, "14. 更新已保存基线或保留草稿")
```

## 流程说明

1. **读取与摘要**：限制 JSON 不超过 2 MB，使用严格 UTF-8/JSON 解析；对实际读取字节计算 SHA-256。结构化交换格式还会映射为内部 `0.2.0` 模型，并保留字段来源。
2. **浏览器校验**：检查 ID/位号唯一性、端口方向、端口占用、单位换算、质量分数和合成样例平衡；缺失工况保持待定。
3. **草稿恢复**：编辑状态可写入当前浏览器 origin 的 IndexedDB。多标签页通过 revision/owner 比较避免静默覆盖。
4. **保存请求**：首次创建携带名称、快照、客户端图纸 ID、输入源页和源字节；后续保存携带 `expected_version`。
5. **服务端边界**：再次执行同源、Content-Type、大小、UTF-8 和严格 JSON 检查，不信任浏览器解析结果。
6. **版本事务**：服务端校验快照、图册/P&ID 转换、身份历史和共享模型约束；冻结绘图依据；在一个 SQLite 事务中推进资产头版本并写入不可变版本与证据。
7. **冲突处理**：若预期版本过期，返回 409，不覆盖现有版本，也不自动合并；浏览器保留当前草稿供另存或重新核对。
8. **成功处理**：更新已保存基线，刷新图纸和版本列表，并尝试清理已经归档的本地恢复副本。

## 数据与信任边界

| 边界 | 校验者 | 失败时行为 |
| --- | --- | --- |
| 本地文件 → 工艺模型 | 浏览器映射器 + Ajv | 不载入候选，显示可定位错误 |
| 浏览器草稿 → IndexedDB | 摘要、页绑定和 revision | 拒绝覆盖其他标签页草稿 |
| 浏览器 → HTTP API | Ring/API 边界 | 422/413/409/503 等安全错误 |
| 快照 → 新版本 | Clojure 契约与领域事务 | 不写库，保留当前版本和草稿 |

## 图中未表达的能力

- 任意 Aspen 原生文件解析。
- 服务端多人会话、身份认证或自动冲突合并。
- 热力学求解、设备选型或工程审批。
- 浏览器本地草稿的跨设备同步。

## 源码证据

| 结论 | 来源 |
| --- | --- |
| 文件读取、摘要与格式识别 | [src/cljs/aspen_to_pid/frontend/input-loader.js:6](../../src/cljs/aspen_to_pid/frontend/input-loader.js#L6) |
| 结构化交换映射 | [src/cljs/aspen_to_pid/frontend/aspen-flowsheet-import.js:3](../../src/cljs/aspen_to_pid/frontend/aspen-flowsheet-import.js#L3) |
| Schema 与引用校验 | [src/cljs/aspen_to_pid/frontend/validation.js:18](../../src/cljs/aspen_to_pid/frontend/validation.js#L18) |
| 导入事件与编辑状态 | [src/cljs/aspen_to_pid/frontend/state.cljs:110](../../src/cljs/aspen_to_pid/frontend/state.cljs#L110)、[src/cljs/aspen_to_pid/frontend/state.cljs:225](../../src/cljs/aspen_to_pid/frontend/state.cljs#L225) |
| IndexedDB 冲突保护 | [src/cljs/aspen_to_pid/frontend/draft-recovery.js:24](../../src/cljs/aspen_to_pid/frontend/draft-recovery.js#L24) |
| 保存请求与 `expected_version` | [src/cljs/aspen_to_pid/frontend/remote.cljs:163](../../src/cljs/aspen_to_pid/frontend/remote.cljs#L163) |
| 首次创建与源字节 | [src/clj/aspen_to_pid/api.clj:865](../../src/clj/aspen_to_pid/api.clj#L865) |
| 服务端请求边界 | [src/clj/aspen_to_pid/api.clj:34](../../src/clj/aspen_to_pid/api.clj#L34) |
| 原子版本保存 | [src/clj/aspen_to_pid/store.clj:710](../../src/clj/aspen_to_pid/store.clj#L710) |
| 版本与依据冻结 | [src/clj/aspen_to_pid/store.clj:512](../../src/clj/aspen_to_pid/store.clj#L512) |
