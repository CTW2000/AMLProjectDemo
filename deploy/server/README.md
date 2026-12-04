# 部署到服务器 10.1.101.182

数据层（ClickHouse + sync）跑在服务器的独立账号 `aml` 下，不碰 TRON 节点和鲸链。
为什么这样做、每一步做什么，见 Claude Doc「AML 平台」里的部署那一页；这里只列文件和顺序。

| 顺序 | 文件 | 以谁的身份 | 做什么 |
|---|---|---|---|
| 1 | `01-setup-account.sh` | bcds，用 sudo（你本人输密码），只跑一次 | 建账号 aml、数据目录 `/home/bcds/aml-data`、开机自启（linger）、加 Mac 公钥 |
| 2 | `02-install-clickhouse.sh` | aml，不用 sudo | 装 ClickHouse 26.8 LTS（核对 SHA-512），生成配置和密码，装成用户级服务 `aml-clickhouse` |
| 3 | `03-install-sync.sh` | aml，不用 sudo | 装 JRE 25（Mac 上下载的 Temurin 包，核对 SHA-256）和程序，写本机节点的配置，建表，装成用户级服务 `aml-sync` |
| 4 | `04-backup.sh` | aml，不用 sudo，定时器每天跑 | 给 tron 库拍快照（FREEZE，硬链接，不复制数据、不停 sync）；先冻 blocks 再冻明细；记下每张表行数和建表语句；留最近 7 份 |
| 5 | `05-restore-check.sh` | aml，不用 sudo，手动跑 | 恢复演练：把快照恢复成 `tron_restore_check`，逐表比对行数（`--deep` 再查已提交的块明细齐不齐），比完删掉 |

- `clickhouse/config.xml`：ClickHouse 配置模板。只监听 127.0.0.1；每次写入都先落盘（fsync）；不开 query_log、metric_log 等监控日志表（少写盘）；最多用 32 GiB 内存。
- `systemd/aml-clickhouse.service`：用户级服务。读写硬盘用空闲级（idle），TRON 节点优先。
- `systemd/aml-sync.service`：用户级服务，从本机节点（127.0.0.1:8090/8091，只读）取块写进 ClickHouse。
  暂时性的失败（节点维护、开机时节点还没起来、ClickHouse 重启）每 2 分钟重试，不设上限；
  退出码 3（内部交易报警、金丝雀报警或配置错）不重试，服务停在 failed 等人看。正常停止的退出码 143 记成成功。
- `systemd/aml-backup.service` + `aml-backup.timer`：每天 UTC 19:30（北京时间 3:30）左右跑 `04-backup.sh`；
  机器关着错过了，开机后补做。
- 快照在 `/home/bcds/aml-data/clickhouse/shadow/snap_*`，和数据在同一块盘上：防误删、写错，防不了整块盘坏。
  刚拍完几乎不占空间；后台合并换掉旧零件后，只剩快照还在用的旧零件才占空间（日志里的「额外占」）。
  早先按整库复制做的备份（`backups/full-*`、`inc-*`）已经不用，可以删。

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
systemctl --user start aml-backup            # 立刻拍一份快照（结果看 /home/bcds/aml-data/backups/backups.log）
bash ~/deploy/05-restore-check.sh --deep      # 恢复演练
```

从快照恢复（例如表被误删、误改；以 aml 登录）：

```bash
systemctl --user stop aml-sync
bash ~/deploy/05-restore-check.sh --swap snap_...   # 恢复成 tron_restore_check、核对行数，再把所有表和 tron 对调
# 整个 tron 库都没了：先跑 schema 命令按迁移重建空表，再跑上面这行
# 原来的数据留在 tron_restore_check，确认不要了：DROP DATABASE tron_restore_check
systemctl --user start aml-sync                     # 快照之后的块，sync 会接着补
```

一定是所有表一起换回快照时的样子：只换一张，会和 blocks 里的提交记录对不上。

这台服务器的硬盘很慢（2026-12-04 实测：一次写要等 2.5–9 秒，每秒只能完成 0–25 次读写），
所以 sync 不按默认每 3 秒写一小批，改成每 5 分钟写一批、每批最多 100 个块，写库次数少几十倍。
第 3 步之前在 `~/tron-collector/config/local.properties` 里加两行（03 脚本不会动它们）：

```properties
sync.tail.poll-interval-ms=300000
sync.tail.batch-blocks=100
```

回填（补历史）：节点和我们的库在同一块硬盘上，回填读老块会和节点追块抢硬盘。用户和同事同意（2026-12-04）
回填和节点追块一起跑，用硬盘剩下的余量，尽量快。sync 里两种自动刹车，都是超过上限就暂停、回到一半以内再继续，跟块照常：

- 节点落后：`sync.backfill.max-node-lag-ms`。节点在追块（落后好几天）时要设成 0，否则回填一直停着；节点追上以后可以再打开。
- 硬盘压力：`sync.backfill.max-io-pressure`（百分比，0 = 不看）。读 `sync.backfill.io-pressure-file` 里 full 那一行的 avg10。
  这台服务器上用节点自己的 cgroup：`/sys/fs/cgroup/system.slice/tron-fullnode.service/io.pressure`（aml 读得到），
  它高说明节点的进程全都卡在等硬盘。第一次暂停打一行日志，之后的次数和时长在状态行里。

速度：`sync.backfill.parallel-requests` 回填同时发几个请求（取块和取回执合计，默认 1；大于 1 时一批的块和回执一起取），总速度还受 `node.http.max-requests-per-second`
（默认 10，这台要调高）和 `sync.backfill.requests-per-day`（0 = 不限）限制。改这些都要重启 aml-sync，
两个会话说好了再动；先试跑、看节点每分钟追多少块、iostat、PSI，再定档位和刹车门槛。

注：连库测试里有两个是给测试环境用的（要求测试库不是 UTC 时区、用 system.query_log 做证据），
在这份生产配置上会失败，属正常；程序本身只用到 system.settings 和 system.tables。
