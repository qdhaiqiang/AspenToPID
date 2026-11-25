# Web CAD 组件验证记录

日期：2026-11-20。目的：评估组件能否保留项目受控 DXF 中用于回写的身份信息；本记录不是供应商产品认证或 AutoCAD/DWG 验收。

## MLightCAD data-model 1.15.30

- 安装来源：npm 官方仓库 `@mlightcad/data-model@1.15.30`，npm 元数据标明 MIT；本实验只安装此包及其依赖，安装时禁用生命周期脚本，未安装 DWG 转换器。生产使用仍须检查实际锁定依赖和许可证。
- 输入：项目已有合成基线 `artifacts/cad-poc/baseline.dxf`，包含 3 个带 OID/TAG 属性的设备块和 1 条带 XDATA 的管线。用数据模型的 `AcDbDatabase.read` 加载、`dxfOut` 原样写出，未调用编辑操作；输出再用本项目 `scripts/cad_roundtrip.py` 的 `read_snapshot` 和 ezdxf 读取。
- 观察：读取和写出均未报错，文件约由 38,405 字节变为 32,385 字节；三台设备块的几何插入位置仍被读取，但三组 OID/TAG 全部为空，项目检查器报告 3 个缺失对象 ID。该样本中管线 ID、两端标识和折点保留。
- 判断：**该固定版本和这条读写路径不满足当前受控设备块往返要求**。这只是一个无编辑的合成样本，不证明其他版本、其他 API、浏览器编辑器、全部 DXF 或 DWG 均有相同问题；后续应定位属性丢失发生在读取还是写出，再验证中文、嵌套块、扩展数据、图纸空间和实际客户样本。不要把输出作为工程回写输入。

复现（在项目根目录，输出目录须为空或使用新文件名）：

```sh
task_probe_dir=$(mktemp -d)
npm install --prefix "$task_probe_dir" --ignore-scripts --no-audit --no-fund @mlightcad/data-model@1.15.30
node scripts/evaluate_mlightcad.mjs "$task_probe_dir" artifacts/cad-poc/baseline.dxf "$task_probe_dir/out.dxf"
TASK_PROBE_DIR="$task_probe_dir" .venv/bin/python - <<'PY'
import os
from scripts.cad_roundtrip import read_snapshot
for path in ['artifacts/cad-poc/baseline.dxf', os.path.join(os.environ['TASK_PROBE_DIR'], 'out.dxf')]:
    print(path, read_snapshot(path))
PY
```

## ODA Drawings inWEB

[ODA 官方产品说明](https://www.opendesign.com/products/inweb)将其定位为浏览器 DWG 访问和编辑 SDK。[官方发布说明](https://www.opendesign.com/blog/2024/october/drawings-inweb-sdk-oda)描述了 JavaScript API 和 WebAssembly。当前没有 SDK 包及授权，因此没有运行试验，也没有验证费用、部署、支持对象、图块属性或实际 DWG 往返。

如后续取得试用授权，应使用与上面相同的基线和项目导出文件，检查 OID/TAG、XDATA、图块定义、中文、图层、端点几何、模型/图纸空间及真实 AutoCAD 保存恢复；以可复现结果和实际许可条款决定是否接入。

## ACadSharp 3.8.35：受控合成样本

- 来源：[NuGet 固定版本 3.8.35](https://www.nuget.org/packages/ACadSharp/3.8.35)；该包元数据声明 MIT，`net8.0` 目标组无额外包依赖。实验在隔离目录恢复包，使用 .NET SDK 8.0.128、macOS 26.5 x64。包和依赖的最终分发条件仍需按实际产品配置核查；本测试没有把 .NET 加入产品技术栈。
- 官方文档声明可读写 DWG/DXF，但各版本能力表存在版本差异，应以固定包的说明和实测为准；见 [项目说明](https://github.com/DomCR/ACadSharp)。此处只测试无编辑读取、直接写 DXF、写 DWG 再由同一库读取并写回 DXF。
- 旧合成基线 `artifacts/cad-poc/baseline.dxf`：输入 3 个 INSERT 各有 OID/TAG；读取后 `Insert.Attributes` 均为 0，输出有 3 个 INSERT 和 6 个独立 ATTRIB。OID/TAG 文本仍存在，但不再与相应块关联，本项目检查器报告 3 个身份缺失。单条物流的 XDATA 与端点在此样本中保留。
- 项目受控导出基线：[合成测试文件](../artifacts/cad-compatibility/acadsharp-3.8.35-20261120/baseline.dxf)含 6 个 INSERT（3 台设备、3 个边界）及 12 个关联 OID/NAME 属性。读取时 6 个 `Insert.Attributes` 均为 0；直接 DXF 和 DWG 往返 DXF 都变成 12 个独立 ATTRIB。项目检查器对两种输出均报 6 个重复或缺失身份、12 个不支持图元、3 个图块定义变化、6 个对象缺失，并阻断采纳；原始基线无差异。读取还报告 ACAD_VISUALSTYLE 字典项警告。
- 对第一台设备的实体检查：原始 INSERT 句柄 `A3` 的属性 owner 为 `A3`；直接输出中的相应属性 owner 为模型空间 `17`，且 INSERT 未保留属性跟随标志。这解释了该输出中属性为何不再作为块属性被 ezdxf 和当前检查器识别；不是所有转换路径都会如此的证据。
- [测试输入快照](../artifacts/cad-compatibility/acadsharp-3.8.35-20261120/snapshot.json)、[直接输出 DXF](../artifacts/cad-compatibility/acadsharp-3.8.35-20261120/direct.dxf)、[中间 DWG](../artifacts/cad-compatibility/acadsharp-3.8.35-20261120/intermediate.dwg)和[往返 DXF](../artifacts/cad-compatibility/acadsharp-3.8.35-20261120/roundtrip.dxf)均为合成数据。相应 SHA-256 依次为 `ad95e8594a9945d6405e3640a994a60f028114473d29876c836774d6486ebe5a`、`a294007b116fb0c8aa0f9c69166134416626e3e86dcdac7a4cb7dd3f8c3119d4`、`da74a2d990018b5ec8e67a505d95cb88bd61f063b6603bae5529a7a9ca469d8d`、`f1232c20b29aaafea07e588448a6c14b1c72166b947483452f57ce836fd74c14`；基线 DXF 为 `25bf595a9c75d6b09de3aa77be45a49a75db585e03c2888e5c96406228e10dca`。
- 结论：**当前版本和本次默认 API 路径不满足项目受控回写要求**。中间 DWG 只由 ACadSharp 自己重读，没有经 AutoCAD 打开或审计；本结果不能推广到其他版本、配置、输入文件或所有图元。不能通过猜测把脱离的属性重新挂到设备；必须先证明稳定映射，再做真实软件测试。

可在项目根目录用隔离目录复现，不覆盖已有文件；`dotnet run` 会从 NuGet 恢复固定包：

```sh
task_probe_dir=$(mktemp -d)
cp scripts/acadsharp-probe/AcadSharpProbe.csproj scripts/acadsharp-probe/Program.cs "$task_probe_dir/"
DOTNET_CLI_HOME="$task_probe_dir/dotnet-home" NUGET_PACKAGES="$task_probe_dir/packages" \
  DOTNET_SKIP_FIRST_TIME_EXPERIENCE=1 DOTNET_GENERATE_ASPNET_CERTIFICATE=false \
  dotnet run --project "$task_probe_dir" -- "$PWD/artifacts/cad-compatibility/acadsharp-3.8.35-20261120/baseline.dxf" "$task_probe_dir/out"
TASK_PROBE_DIR="$task_probe_dir" .venv/bin/python - <<'PY'
from collections import Counter
from pathlib import Path
import json, os, sys
sys.path.insert(0, 'scripts')
import dxf_exchange as exchange
root = Path('artifacts/cad-compatibility/acadsharp-3.8.35-20261120')
snapshot = json.loads((root / 'snapshot.json').read_text())
for name in ['direct.dxf', 'roundtrip.dxf']:
    raw = (Path(os.environ['TASK_PROBE_DIR']) / 'out' / name).read_bytes()
    report = exchange.inspect(snapshot, 'b441dde8-2c2e-457c-a4a3-944af29d3283', 2, raw)
    print(name, 'blocked:', report['blocked'], Counter(item['type'] for item in report['items']))
PY
```

## 其他路线的当前证据

- [Autodesk AutoCAD Automation API](https://aps.autodesk.com/automation-apis)提供云端运行 AutoCAD 脚本和插件处理 DWG 的能力；需进一步核实账号、费用、数据出境/传输、版本和部署约束，当前未连接或试用。
- [GNU LibreDWG 文档](https://github.com/LibreDWG/libredwg/blob/master/doc/LibreDWG.texi)标明 GPLv3+，并列出若干版本写入及校验限制。它可作为研究候选，不能依据“支持 DWG”推断受控属性或 AutoCAD 兼容；本机未安装、未实测。
- ODA 的[产品资料](https://www.opendesign.com/files/white-papers/ODA%20Drawings%20SDK.pdf)描述 DWG 读写及对象操作；实际授权、SDK 版本和项目图元兼容性仍须试用核实。

## 实施建议

当前继续使用 X6 和项目自己的工艺对象模型；把 CAD 引擎隔离为可替换的查看/交换适配器。DXF 自动采纳仍由现有受控差异检查决定，不能以任何第三方“打开成功”替代身份、连接和工程审核。

## X6 路由中间点服务端复算试验

使用项目锁定的 `@antv/x6` 3.1.8，实验脚本 `scripts/poc-x6-route.cjs` 在模拟节点包围框、端口中心和障碍物模型后调用相同的 Manhattan 路由及当前 18/5 间距回退逻辑。`node --test test-js/x6-route-probe.test.mjs` 使用 `test-js/fixtures/synthetic-x6-route-graph.json` 中的合成图验证：九条自动物流的中间路由点与隔离浏览器内 X6 `routePoints` 一致；其中进料物流追加两个手工控制点后，六个中间点也一致。

同一实验还使用样本中显式登记的固定端点样式（半径 3 的圆形端口、矩形边界及其描边偏移）复算端点；九条自动物流与双折点物流均和浏览器所记录的端点一致。它拒绝未知的样式和边界形状，这些样式参数是实验输入，不是对任意 X6 图形的自动识别。

这只是一组可复现实验，模拟 DOM 和节点视图并不构成安全沙箱，不能接收不可信数据或用于生产导出。还未覆盖不同图例与线宽、全部障碍和回退分支、标注及跳线装饰，也未证明历史版本在依赖和运行环境变化时可复算，更未验证 CAD 回传。当前 DXF 功能仍明确标记路径不保证一致；正式实现必须解决这些差异并验证完整往返。

### 合成 DXF 的折点重放反例（2026-11-23）

以项目图例的合成连续精馏图为输入，使用 ezdxf 创建临时 DXF 多段线，分别模拟移动一段正交线路及只移动一个折点导致斜线，重开文件后把中间坐标交给网页 X6 作为控制点。正交例的中间点保持不变；斜线例在 `(715,150)` 与 `(690,290)` 之间增加 `(715,290)`，变为正交线路。两例均与实验服务端复算一致，各有 0 项布局错误和 4 项提示，图面已查看。该实验只证明固定样本的行为，不调用产品 DXF 导出或采纳接口，也未使用 AutoCAD；它说明中间控制点与最终显示路径不能直接等同，不能用该实验承诺往返保真。

复现：`ASPEN_TEST_URL=http://127.0.0.1:3230 ASPEN_REAL_SYMBOLS=1 ASPEN_CAD_REPLAY=1 ASPEN_CAD_REPLAY_ONLY=1 node scripts/verify-x6-route-differential.mjs`。辅助文件 `scripts/route-replay-dxf-fixture.py` 在临时目录生成并删除合成 DXF。

### 多场景浏览器差异与布局反例（2026-11-23）

使用 `scripts/verify-x6-route-differential.mjs` 启动隔离 Chrome，依次构造八份矩形合成图；每份均将浏览器 X6 运行得到的九条物流端点与中间路径，和同一合成输入的实验服务端复算比较，最大坐标差均为 0。覆盖基准、两个手工折点、移动障碍物、移动边界、移动端口、拥挤节点、折点落入节点，以及组合移动。期间出现 X6 Manhattan 路由失败后回退正交路径的日志；坐标一致并不能证明该备用路线避开障碍。脚本保存截图至 `/tmp/aspen-route-diff-*.png`，本次已逐张查看。

同次运行使用当前布局检查器，前五组分别为 0 错误与 5、5、6、5、5 项提示；拥挤节点、折点落入节点、组合移动分别为 4 错误 7 提示、1 错误 5 提示、3 错误 6 提示。后三组刻意制造重叠或穿越，不能用于工程交付；即使前五组也只是无错误的合成矩形，不等于经过图例、拓扑和工程审核的工艺图。

复现：启动本项目隔离测试服务，然后执行 `ASPEN_TEST_URL=http://127.0.0.1:测试端口 node scripts/verify-x6-route-differential.mjs`。脚本要求本机 Chrome、锁定的 X6 依赖及可用的布局检查接口。该实验未捕获生产画布实际图例，不处理任意端点样式、历史依赖固化、标注或 CAD 往返，不接入 DXF；模拟 DOM 不是安全沙箱，不能处理不可信输入。

### 使用项目图例的合成画面与端口引线反例

增加 `ASPEN_REAL_SYMBOLS=1`，以项目图形生成代码、预置塔体/换热器/泵/容器和合成连续精馏样本构图，并运行现有标注自动避让；浏览器和实验复算的九组场景各九条线路，端点与中间点最大坐标差均为 0。这验证了本次锁定环境的合成输入，不能证明任意客户图例或历史版本可复算。服务端布局检查：基准、移动障碍、移动边界、按模型重建端口均为 0 错误、4 提示；双折点、拥挤节点、折点进入设备、组合移动分别为 2 错误 4 提示、8 错误 7 提示、1 错误 4 提示、6 错误 4 提示。检查和截图不构成工程审核。

人为只更改 X6 端口坐标而保留旧引线时，画面出现断开，但原服务端包围框检查给出 0 错误、4 提示。现由浏览器检查项目预置工程图例的端口位置、引线元数据及当前节点路径数据，面板报告设备端口与引线不一致并定位到设备；正例按模型重算端口及引线，不出现该错误。图元数据变动后旧检查结果失效。该附加检查不送入服务端几何报告，不验证未知/自定义图例、全部 SVG 渲染情况或实际工艺连接；必须查看图面并进行工程审核。浏览器脚本自动验证反例、正例和面板状态，截图位于 `/tmp/aspen-route-diff-symbol-*.png`。

复现：`ASPEN_REAL_SYMBOLS=1 ASPEN_TEST_URL=http://127.0.0.1:测试端口 node scripts/verify-x6-route-differential.mjs`。

## ACadSharp 显式句柄关系复测（2026-11-23，实验，不接入产品）

针对上述固定项目合成 DXF，先用 ezdxf 读取源文件中 INSERT 与 ATTRIB **明确记载的句柄和 owner 关系**，再将 ACadSharp 读取后脱离的 ATTRIB 按该关系重新挂回对应 INSERT；缺失、重复、额外属性及已有附着均拒绝，不从文本或几何猜测。使用固定版 ACadSharp 3.8.35 写出实际 DWG 并由同一库读回，六个 INSERT 均保留两个属性；`file` 将实验文件识别为 AutoCAD 2010/2011/2012 DWG。旧合成基线的三个 INSERT 也均保留两个属性。它们没有通过独立 DWG 实现或 AutoCAD 检验。

现有项目检查器对项目样本回转后的 DXF 仍报告 3 项图块定义变化，因此阻断采纳。对比显示本样本的差别包括转换器显式写出默认颜色、挤出方向、文字样式等字段。在**单独的实验副本**中仅去除脚本列明的默认值后，检查器不再报差异；将一个图块颜色改成非默认值后，归一化结果仍阻断并报告该图块变化。这是对一个受控样本的诊断，不证明所有 DXF 默认值、字体/图层、几何及元数据都等价，生产差异检查未放宽，实际产品未提供 DWG 导出。

复现（使用隔离目录和已安装的 .NET 8、项目 Python 依赖；首次运行需能恢复 NuGet 包）：

```sh
task_dwg_probe=$(mktemp -d)
.venv/bin/python scripts/acadsharp-ownership-probe/owners.py \
  artifacts/cad-compatibility/acadsharp-3.8.35-20261120/baseline.dxf "$task_dwg_probe/owners.json"
dotnet run --project scripts/acadsharp-ownership-probe/AcadSharpOwnershipProbe.csproj -- \
  artifacts/cad-compatibility/acadsharp-3.8.35-20261120/baseline.dxf "$task_dwg_probe/owners.json" "$task_dwg_probe/out"
.venv/bin/python scripts/acadsharp-ownership-probe/compare_fixture.py "$task_dwg_probe/out/roundtrip.dxf"
```

下一步须覆盖多种图例和属性、中文显示、不同 CAD 版本、XDATA、图层、异常输入，以及独立 DWG 软件和真实 AutoCAD；还须解决网页和 DXF 线路不一致。当前转换试验不能作为可交付 DWG 或正式 CAD 回传依据。
