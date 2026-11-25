# 本地 SQLite 快照与恢复（当前原型）

适用当前本地 SQLite 数据库和脚本固定支持的迁移版本。图纸、版本、源文件字节、重导入证据和支路草稿存入数据库；此快照不包含 `.env`、密钥、软件、客户模板、日志或任何数据库外文件。项目数据可能敏感，应按项目权限保存和传递；脚本创建的文件仅当前系统用户可读写，不提供加密或签名。来源摘要用于发现对应内容损坏，不是防篡改证明。

创建一个不存在的快照文件（目录需预先存在）：

```sh
python3 scripts/sqlite_snapshot.py data/aspen-p0.sqlite /安全目录/aspen-backup.sqlite
```

脚本使用 SQLite 在线备份接口，包括未检查点的 WAL 数据；验证数据库完整性、外键、支持的迁移、资产当前版本、归档来源、T101 映射证据和支路草稿的摘要。目标及其 SQLite 附属文件不能存在，脚本不会覆盖已有文件。复制到其他介质后应再次验证并执行恢复演练；脚本对全部业务语义及外部依赖不作保证。项目新增迁移时，测试会提示先审核新增表及完整性要求，再更新快照工具的支持列表。

恢复到一个不存在的新文件：

```sh
python3 scripts/sqlite_snapshot.py /安全目录/aspen-backup.sqlite /隔离目录/aspen-restored.sqlite
```

先在隔离环境用该文件启动相同版本程序，核对图纸、历史版本、源文件、证据和表格。切换真实工作库前必须停止相关服务并制定回退方案，不能替换正在使用的 SQLite 文件。较新或较旧迁移版本会被此工具拒绝，需先评估兼容性并更新工具；备份和恢复应包含对应版本的应用程序及其依赖。该原型没有自动调度、异地副本、密钥管理、备份轮转、长期兼容或生产故障恢复验收。

本地回归：`python3 -m unittest test-js/sqlite_snapshot_test.py`。`scripts/verify-restored-drawing.mjs` 可对照两个隔离服务的合成图纸，参数依次为原服务 URL、恢复服务 URL、具有三个版本的图纸 ID、合成源文件路径。额外传入 `--write-restored` 会向恢复服务写入 V4，并核对源服务仍为 V3；仅对可丢弃的隔离合成数据库使用。

补充演练覆盖实际接口生成的合成共享模型重导入源文件、差异及未采用项、支路草稿和五个图纸版本。`scripts/prepare-backup-fixture.mjs` 与 `scripts/verify-rich-restore.mjs` 仅用于明确指定的本机隔离合成服务，并要求 `--synthetic-only`；不要在真实工作库上运行。恢复网页检查使用 `scripts/verify-rich-restore-browser.mjs`，以 `ASPEN_BACKUP_FIXTURE` 指定夹具结果路径。
