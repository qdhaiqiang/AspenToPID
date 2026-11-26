# C4 Level 1：系统上下文

## 目的

界定 AspenToPID 的产品边界：它接收用户整理的工艺数据，在本地工作台中生成和编辑 PFD/P&ID 候选，保存不可变版本，并提供受控 DXF 交换。它不是 Aspen、热力学求解器、AutoCAD 或工程审批系统。

## 系统上下文图

```mermaid
C4Context
  title System Context - AspenToPID

  Person(engineer, "工艺/图纸工程师", "导入、编辑、核查、保存和导出")

  System(app, "AspenToPID", "本机 PFD/P&ID 原型工作台")
  System_Ext(aspen, "Aspen Plus / 模拟源", "提供约定 JSON；无原生文件直连")
  System_Ext(cad, "CAD 工作站", "AutoCAD 等；DWG 未实现")
  System_Ext(ai, "OpenAI 兼容模型服务", "可选改图提案服务")

  Rel(aspen, engineer, "提供模拟结果供人工整理", "文件")
  Rel(engineer, app, "导入、编辑、审核和保存")
  Rel(engineer, app, "请求布局检查与版本导出")
  Rel(app, cad, "通过用户中转导出 DXF", "文件")
  Rel(cad, app, "通过用户中转回传 DXF", "文件")
  Rel(app, ai, "请求有限改图提案", "HTTPS / 本机 HTTP")
```

## 关系说明

- **模拟源到工程师，而不是模拟源直接到应用**：当前没有 APW/BKP/COM 直连。用户先把结果整理为项目约定 JSON，再由浏览器导入。
- **CAD 是人工文件交换**：应用返回 DXF，用户下载并在 CAD 中编辑，再回传进行差异检查。图中双向关系不代表实时 API 或 DWG 同步。
- **模型服务是可选的**：未配置时系统仍可用本地规则完成受支持的提案；配置后也只发送有限意图、对象标识和连接拓扑，不发送工况、组成或模型元数据。
- **审核角色未独立建模为第二个 Person**：当前没有可信身份、权限或审批流，工艺确认、图例核对和交换决定都由同一本地使用者完成。

## 图中未表达的能力

- Aspen 原生文件解析、热力学计算、设备选型或机械计算。
- 正式 P&ID、行业规范符合性证明、电子签署或工程审批。
- DWG 读写、AutoCAD 验收、云端 CAD 服务。
- 多用户、租户隔离、远程协作或公网访问。

## 源码证据

| 结论 | 来源 |
| --- | --- |
| 产品定位与安全边界 | [README.md:3](../../README.md#L3)、[README.md:11](../../README.md#L11) |
| 当前仅本机运行 | [README.md:15](../../README.md#L15) |
| 导入格式不是 Aspen 原生解析器 | [src/cljs/aspen_to_pid/frontend/aspen-flowsheet-import.js:1](../../src/cljs/aspen_to_pid/frontend/aspen-flowsheet-import.js#L1) |
| CAD 适配器默认不可用 | [src/clj/aspen_to_pid/cad.clj:10](../../src/clj/aspen_to_pid/cad.clj#L10) |
| 可选模型配置与数据最小化 | [src/clj/aspen_to_pid/ai_proposal.clj:15](../../src/clj/aspen_to_pid/ai_proposal.clj#L15)、[src/clj/aspen_to_pid/ai_proposal.clj:61](../../src/clj/aspen_to_pid/ai_proposal.clj#L61) |
| 单用户本地原型边界 | [docs/图纸协作实施边界.md:3](../图纸协作实施边界.md#L3) |
