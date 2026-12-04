# 部署到服务器 10.1.101.182

数据层（ClickHouse + sync）跑在服务器的独立账号 `aml` 下，不碰 TRON 节点和鲸链。
为什么这样做、每一步做什么，见 Claude Doc「AML 平台」里的部署那一页；这里只列文件和顺序。

| 顺序 | 文件 | 以谁的身份 | 做什么 |
|---|---|---|---|
| 1 | `01-setup-account.sh` | bcds，用 sudo（你本人输密码），只跑一次 | 建账号 aml、数据目录 `/home/bcds/aml-data`、开机自启（linger）、加 Mac 公钥 |
| 2 | `02-install-clickhouse.sh` | aml，不用 sudo | 装 ClickHouse 26.8 LTS（核对 SHA-512），生成配置和密码，装成用户级服务 `aml-clickhouse` |
| 3 | `03-install-sync.sh` | aml，不用 sudo | 装 JRE 25（Mac 上下载的 Temurin 包，核对 SHA-256）和程序，写本机节点的配置，建表，装成用户级服务 `aml-sync` |
| 4 | `04-backup.sh` | aml，不用 sudo，定时器每天跑 | 备份 tron 库：每 7 天一次全量，其余天增量；备份时先停 sync 和合并，记下每张表行数；留最近 2 次全量 |
| 5 | `05-restore-check.sh` | aml，不用 sudo，手动跑 | 恢复演练：把备份恢复成 `tron_restore_check`，逐表比对行数，比完删掉 |

- `clickhouse/config.xml`：ClickHouse 配置模板。只监听 127.0.0.1；每次写入都先落盘（fsync）；不开 query_log、metric_log 等监控日志表（少写盘）；最多用 32 GiB 内存。
- `systemd/aml-clickhouse.service`：用户级服务。读写硬盘用空闲级（idle），TRON 节点优先。
- `systemd/aml-sync.service`：用户级服务，从本机节点（127.0.0.1:8090/8091，只读）取块写进 ClickHouse。
  1 小时内失败重启超过 5 次就停下等人看（例如内部交易报警不该无限重启）。
- `systemd/aml-backup.service` + `aml-backup.timer`：每天 UTC 19:30（北京时间 3:30）左右跑 `04-backup.sh`；
  机器关着错过了，开机后补做。不管成功失败，都会恢复合并、把备份前停掉的 sync 启动回来。

装每日备份（第 4 步，装完 sync 以后）：

```bash
cp ~/deploy/systemd/aml-backup.service ~/deploy/systemd/aml-backup.timer ~/.config/systemd/user/
systemctl --user daemon-reload && systemctl --user enable --now aml-backup.timer
systemctl --user list-timers aml-backup.timer   # 看下次什么时候跑
```

常用命令（以 aml 登录后）：

```bash
systemctl --user status aml-clickhouse        # 状态
journalctl --user -u aml-clickhouse -n 50     # 服务日志
tail -n 50 /home/bcds/aml-data/clickhouse/log/clickhouse-server.err.log
systemctl --user restart aml-clickhouse       # 重启（数据不会丢）
journalctl --user -u aml-sync -f              # sync 的实时输出（每分钟一段状态）
systemctl --user stop aml-sync                # 先停 sync，再跑 schema 等要写入锁的命令
systemctl --user start aml-backup            # 立刻备份一次（结果看 /home/bcds/aml-data/backups/backups.log）
bash ~/deploy/05-restore-check.sh             # 恢复演练
```

这台服务器的硬盘很慢（2026-12-04 实测：一次写要等 2.5–9 秒，每秒只能完成 0–25 次读写），
所以 sync 不按默认每 3 秒写一小批，改成每 5 分钟写一批、每批最多 100 个块，写库次数少几十倍。
第 3 步之前在 `~/tron-collector/config/local.properties` 里加两行（03 脚本不会动它们）：

```properties
sync.tail.poll-interval-ms=300000
sync.tail.batch-blocks=100
```

回填（补历史）：节点和我们的库在同一块硬盘上，回填读老块会和节点追块抢硬盘。sync 自带保护：节点的最新固化块
比现在晚超过 10 分钟就暂停回填，回到 5 分钟以内再继续（日志里有「回填暂停」「回填继续」，状态行写着暂停原因）。
开回填要改 `sync.backfill.from-block` 和 `sync.backfill.requests-per-day` 并重启 aml-sync：先经用户和同事同意
（老块的读压力在节点上），两个会话说好了再动，先短时间试跑、看 iostat 和节点落后，再定速度。

注：连库测试里有两个是给测试环境用的（要求测试库不是 UTC 时区、用 system.query_log 做证据），
在这份生产配置上会失败，属正常；程序本身只用到 system.settings 和 system.tables。
