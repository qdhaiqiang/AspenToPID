# C4 Dynamic：DXF 受控往返

## 目的

说明 DXF 如何从不可变图纸版本导出，经用户文件交换后在 CAD 中编辑，再回到应用进行差异检查和审核回写。该流程只支持受控 DXF，不是 DWG 或实时 CAD 同步。

## 动态图

```mermaid
C4Dynamic
  title Dynamic Diagram - Controlled DXF Round Trip

  Person(engineer, "工艺/图纸工程师", "导出、审核并决定是否采纳")

  Container_Boundary(workbench, "浏览器工作台") {
    Component(dxfUi, "DXF 交换界面", "ClojureScript", "下载、回传与逐项审核")
  }

  Container_Boundary(server, "本地 HTTP 应用") {
    Component(http, "HTTP 边界", "Reitit / Ring", "请求校验与错误映射")
    Component(dxf, "DXF 交换服务", "Clojure", "基线、差异与审核事务")
    Component(versions, "版本事务", "next.jdbc", "不可变版本与冲突控制")
    Component(repo, "SQL 仓储", "HugSQL / next.jdbc", "版本与审核记录")
  }

  ContainerDb(sqlite, "项目数据库", "SQLite", "图纸版本与 DXF 审核")
  Container(tools, "DXF 工具进程", "Python / Node.js / ezdxf", "重算基线、布局、差异与候选")
  System_Ext(cad, "CAD 工作站", "AutoCAD 等；由用户中转文件")

  Rel(engineer, dxfUi, "1. 选择版本并导出或回传")
  Rel(dxfUi, http, "2. 调用 export / inspect / apply", "JSON / HTTP")
  Rel(http, dxf, "3. 校验并路由请求")
  Rel(dxf, versions, "4. 读取基线并核对当前版本")
  Rel(versions, repo, "5. 查询不可变版本")
  Rel(repo, sqlite, "6. 读取版本快照", "JDBC / SQLite")
  Rel(dxf, tools, "7. 发送快照或 DXF 与审核决定", "stdin / stdout")
  Rel(tools, dxf, "8. 返回 DXF、差异或候选快照", "stdout")
  Rel(dxfUi, cad, "用户下载并编辑 DXF", "文件")
  Rel(cad, dxfUi, "用户回传修改后的 DXF", "文件")
  Rel(dxf, versions, "9. apply 时提交预期版本与审核")
  Rel(versions, repo, "10. 原子写版本与审核记录")
  Rel(repo, sqlite, "11. 提交新版本和 dxf_reviews", "JDBC / SQLite")
  Rel(versions, dxf, "12. 返回保存结果")
  Rel(dxf, http, "13. 返回受控结果")
  Rel(http, dxfUi, "14. 返回文件、差异或冲突", "HTTP")
  Rel(dxfUi, engineer, "15. 展示结果供人工决定")
```

## 阶段说明

### 导出

- 用户必须选择已保存版本；DXF 服务拒绝未知模型版本、连接点候选、非 PFD 活动页和不支持的图例路径。
- Clojure 将不可变快照发送给 Python 工作进程；Python 调用 Node 布局脚本，使用保存版本中的节点坐标和布局数据生成 DXF。
- 返回的 DXF 携带基线几何和图块定义指纹。该指纹用于发现基线不一致，不是数字签名。

### 检查

- 用户回传 DXF 后，`inspect` 重新解析并重算差异，不修改图纸。
- 设备/边界纯平移、受控折点等可列为自动采纳项；名称变化和可唯一识别的重连需要人工审核。
- 未知图元、重复标识、图块异常、无法唯一判断的重连或基线不符会被阻断或只能保留服务器内容。

### 应用

- `apply` 不直接信任上一次 `inspect` 的客户端结果，而是重新解析文件、重算差异并检查基线。
- 如果图纸已有更新版本，返回冲突，要求基于新版本重新导出。
- 审核通过后，新快照、逐项决定、审核人、文件 SHA-256 和基线版本在同一事务中保存；原始上传 DXF 不存入数据库。

## 安全与工程边界

- 文件大小、编码、进程超时和返回大小均有限制。
- 模型连接只能来自明确审核的候选；位置变化不会自动推断为重连。
- DXF 不包含管线绑定阀门或仪表、P&ID 候选、屏幕标题块和人工批注；部分固定客户矢量快照可导出，字体、线宽及 CAD 兼容性仍须核对。
- 当前实验由 ezdxf 完成，尚未经过真实 AutoCAD 保存/回读验收，DWG 未实现。

## 源码证据

| 结论 | 来源 |
| --- | --- |
| DXF 请求版本与拓扑限制 | [src/clj/aspen_to_pid/dxf.clj:13](../../src/clj/aspen_to_pid/dxf.clj#L13) |
| 工作进程与超时 | [src/clj/aspen_to_pid/dxf.clj:37](../../src/clj/aspen_to_pid/dxf.clj#L37) |
| 导出与检查 | [src/clj/aspen_to_pid/dxf.clj:68](../../src/clj/aspen_to_pid/dxf.clj#L68) |
| 应用与冲突检查 | [src/clj/aspen_to_pid/dxf.clj:86](../../src/clj/aspen_to_pid/dxf.clj#L86) |
| Python/Node 布局协作 | [scripts/dxf_exchange.py:27](../../scripts/dxf_exchange.py#L27)、[scripts/dxf_layout.cjs:1](../../scripts/dxf_layout.cjs#L1) |
| DXF 审核表 | [resources/migrations/202611180002-create-dxf-reviews.up.sql:1](../../resources/migrations/202611180002-create-dxf-reviews.up.sql#L1) |
| 当前 DXF 能力边界 | [README.md:134](../../README.md#L134) |
