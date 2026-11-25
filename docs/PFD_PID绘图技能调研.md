# PFD / P&ID 绘图技能调查与使用边界

调查日期：2026-11-18。选型以首期连续精馏、Aspen 导出数据和现有 Clojure/ClojureScript + X6 应用为前提。

## 已安装到项目的技能

| 技能 | 作用 | 使用边界 |
| --- | --- | --- |
| [pfd-generator](../.agents/skills/pfd-generator/SKILL.md) | 含可编辑 SVG 的概念图绘制方法、阀门和仪表等图形原语、仪表符号与避让参考，附一幅连续精馏案例。 | 面向概念 PFD / P&ID 草图，非工程审定图，也不是现成的 X6、DXF 或 DWG 图块库。图例和连接必须结合用户样图及适用规范逐项审核；不允许按其示例虚构项目数据。 |
| [neqsim-pfd-layout-review](../.agents/skills/neqsim-pfd-layout-review/SKILL.md) | 提供设备、文字、管线碰撞、连接和可读性等布局审查方法。 | 项目已接入固定版本的检查程序，对当前 X6 画布执行几何初筛；其部分面向油气或 NeqSim 的约定不能直接作为本项目工程规则。 |
| [pfd-engineering-workflow](../.agents/skills/pfd-engineering-workflow/SKILL.md) | 项目内工艺数据来源、设备端口、图例绑定、绘图依据及图面验证工作流。 | 从本项目规则和旧项目经验整理；不包含授权图例、完整规范或工程审批。 |

来源与版本：

- `pfd-generator`：<https://github.com/ScottDuncanAI/claude-manufacturing-skills/tree/e8f66ff5b5d95f3fb26719694811eb158de76039/skills/pfd-generator>，MIT；已保留 [上游许可证](../.agents/skills/pfd-generator/UPSTREAM-LICENSE)。这个项目的实际使用规模较小，样例只能说明方向，不能证明适用于所有专业场景。
- `neqsim-pfd-layout-review`：<https://github.com/equinor/neqsim/tree/5de9a0262670a9b5e0a805925895e81d6f26fc72/.github/skills/neqsim-pfd-layout-review>，Apache-2.0；已保留 [上游许可证](../.agents/skills/neqsim-pfd-layout-review/UPSTREAM-LICENSE)。其配套检查器在同一仓库的 `devtools/pfd_layout_check.py`，不是技能文件的一部分。

技能是给开发助手使用的方法，不是安装到客户 AutoCAD 的插件。项目级新技能可能需要新会话或重启 Codex 才会进入自动发现列表；当前也可按上述路径直接读取。

## 本次实际检查

已查看 `pfd-generator` 附带的连续精馏 SVG 和 PNG：可以辨认细长塔体、塔板示意、塔顶冷凝、回流罐、再沸器、阀门及仪表回路。它仅用于考察表达能力，其中的设备内件、工况和控制方案不能作为客户项目事实。

已查看从用户 DWG 生成的 [最后一幅图预览](../artifacts/reference-t101/t101-pfd-preview.png)。图上明确标为间歇精馏；其塔是细长立式结构，塔体分段与内件细节明显，设备、管线、仪表和位号具有层次。预览用于图面参照，DWG 转换及其全部图块的精确性仍需真实 AutoCAD 验证。首期连续精馏不应照搬该间歇流程的拓扑或内件。

在临时上游源码中，实际用 `pfd_layout_check.py` 检查了上述 SVG。检查器返回 `WARN / NO_STRUCTURE`：该 SVG 没有检查器所需的 `data-tag`、`data-stream` 分组，因此未检查设备或管线碰撞、交叉、流向。额外的页脚提示也需要人工判断。这个结果不代表示例图通过检查，也不代表当前应用已经具备自动审图能力。

对用户截图进行栅格检测的尝试未完成：执行环境缺少 Pillow。即便补齐依赖，截图检查也不能恢复真实图元拓扑或验证工程语义。

## 接入与后续工作

1. 以用户 DWG 图例及已获授权、来源清楚的符号为参考，建立可编辑的设备、管件和仪表图形及其端口，标明适用图种、版本和来源；工程师审核后使用。
2. 已将检查器及许可证放入 `vendor/neqsim`，画布通过 `pfd-review.js` 采集节点包围盒、可见管线、文字包围盒和箭头，并通过服务端受限进程运行检查。曲线路径使用采样，节点使用保守包围盒，屏幕标题块不在检测范围；报告既可能误报也可能漏报，必须目视复核。检查针对当前画布快照，编辑后须重新运行；未绑定或持久化为版本审核结论。
3. 以连续精馏数据构造案例，分别检查塔顶冷凝回流、塔底再沸和产品连接，再进行画面级目视复核和工程审核；缺失参数与控制方案仍标记待定。
4. 连接现有 DXF 导出与导入映射，实测图块、属性、折线和位号；真实 AutoCAD 与 DWG 双向往返仍待验证。

其他候选：ChemE-as-Code 提供工程 P&ID/DEXPI 工作流，但其代码为 AGPL-3.0-or-later，应用到商业云服务前需核实授权义务；它不作为默认生产依赖。AutoCAD MCP 类方案可能依赖客户端脚本或单独授权的图例库，不能宣称符合本项目的免插件要求。

2026-11-23：P&ID 示意画布现可采集浏览器中的节点包围框、X6 线路中心线和文字范围，运行有限几何检查；该路径的结果固定为 `INCOMPLETE`，不核验连接、仪表回路、端口、线型、流向、图框或工程语义。隔离浏览器将候选拖到设备上后能够报告并定位重叠，页面更新使旧结果失效；该合成图报告 36 项错误和 12 项提示，包含人为制造的重叠及可能的包围框误报，不是合格图面。

对相同 X6 SVG，当前固定检查器在没有配套 SVG 模块时无法读取；临时从[同一固定上游提交](https://github.com/equinor/neqsim/blob/5de9a0262670a9b5e0a805925895e81d6f26fc72/devtools/pfd_layout_svg.py)取得解析器后虽能运行，但其识别结果产生大量不适用于 X6 画布的重叠项，不能当作有效 P&ID 几何检查或验收证据，因此未纳入产品。实际客户图纸、图例适用性和工程审核仍需完成。
