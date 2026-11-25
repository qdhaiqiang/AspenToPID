# AutoCAD / DWG 无插件往返测试准备

状态：**真实 AutoCAD 测试待执行**。当前环境没有发现 AutoCAD。运行准备脚本不会启动 AutoCAD、不会生成 DWG，也不会把测试标记为通过。

2026-11-19 补充：macOS 上使用 CADCraft 0.20.1 完成了合成测试文件 DXF → DWG → 重开 → DXF。生成 DWG 的文件头为 AC1024；对比器识别到三台受控设备和一条受控物流，未检测到其标识、位号、位置或管线元数据/顶点变化。记录为 `artifacts/autocad-tests/20261118T065502153240Z/cadcraft-evidence.json`。这只是第三方软件的有限兼容性实验，不是 AutoCAD 验收，未完成真实图纸视觉、全部实体、字体、外部引用或工程拓扑检查；原清单七项 AutoCAD 测试仍为 NOT_RUN。

## 1. 创建独立测试包

```bash
.venv/bin/python scripts/prepare_autocad_test.py
```

输出到 `artifacts/autocad-tests/<UTC时间>/`。`baseline.dxf` 是对比基线；每个测试从单独的 DXF 副本开始；`manifest.json` 记录基线 SHA-256 和每项 `NOT_RUN` 状态。脚本每次新建目录，不覆盖之前的测试。

使用前记录 AutoCAD 完整版本、系统、打开/保存 DXF 和 DWG 的版本、是否使用外部参照及相关设置。测试文件只是示意几何，不是工程图纸。

## 2. 测试操作

| 文件 | 操作 | 预期需检查 | 当前状态 |
|---|---|---|---|
| `01-open-save.dxf` | 打开后原样另存为新 DXF | 图块、层、OID/TAG、管线 XData 和几何是否保留 | 待执行 |
| `02-move.dxf` | 移动 T-101 图块，另存 | OID 保留、位置变化；检查图块属性文字是否随块移动 | 待执行 |
| `03-tag.dxf` | 修改 T-101 的 TAG 为 T-102，另存 | OID 保留、TAG 改变、其他对象不变 | 待执行 |
| `04-copy.dxf` | 复制 T-101，另存 | 检查是否出现重复 OID；必须识别冲突 | 待执行 |
| `05-explode.dxf` | 分解 T-101，另存 | 对比能发现基线对象缺失，但不能把它自动当作删除 | 待执行 |
| `06-line-edit.dxf` | 改动管线顶点或连接，另存 | 比较坐标和 XData；人工确认元数据与图形是否一致 | 待执行 |
| `07-dwg-roundtrip.dxf` | 另存为 DWG、关闭重开，再另存为 DXF | DWG 能被目标 AutoCAD 正常打开；DXF 比较上述属性、几何与 XData | 待执行 |

每项保留 AutoCAD 编辑后的原始 DWG（若有）、DXF、操作记录和截图；不覆盖基线。下列命令仅对两个 **DXF** 做受控对象的候选差异比较：

```bash
TEST_PACKAGE="artifacts/autocad-tests/实际目录"
.venv/bin/python scripts/cad_roundtrip.py --compare \
  "$TEST_PACKAGE/baseline.dxf" \
  "$TEST_PACKAGE/03-tag-edited.dxf"
```

请先把 `实际目录` 改成准备脚本输出的目录名，并使用实际另存的 DXF 文件名。

比较结果始终为 `needs-review`。脚本不解析 DWG、不验证任意对象和外部引用、不证明管线拓扑正确，也不自动更新 Web 数据或表格。生产双向同步还需真实样本、指定 DWG SDK/服务、许可和三方合并实现。

## 3. 记录结果

在 `manifest.json` 的副本或独立测试报告中逐项记录实际操作、输入/输出 SHA-256、设备版本、现象、预期与偏差；附差异 JSON 和截图。只有在真实 AutoCAD 完成测试并由测试人员核实后才可把单项改为通过或失败。任何元数据丢失、重复、对象缺失、交叉连接歧义都应保留证据并标记待处理。

可以用下列命令生成不覆盖原文件的证据记录；程序名称和操作步骤由操作人填写，脚本不证明这些声明属实，也不解析 DWG：

```bash
.venv/bin/python scripts/capture_autocad_evidence.py \
  --baseline /path/baseline.dxf --edited-dxf /path/reopened.dxf --dwg /path/roundtrip.dwg \
  --application 'AutoCAD 具体版本和系统' --operator-notes '实际操作步骤及现象' \
  --output /path/new-evidence.json
```

报告始终为 `NEEDS_HUMAN_REVIEW`；文件头检查不能证明 DWG 内容有效。
