# 部署到服务器 10.1.101.182

数据层（ClickHouse + sync）跑在服务器的独立账号 `aml` 下，不碰 TRON 节点和鲸链。
为什么这样做、每一步做什么，见 Claude Doc「AML 平台」里的部署那一页；这里只列文件和顺序。

| 顺序 | 文件 | 以谁的身份 | 做什么 |
|---|---|---|---|
| 1 | `01-setup-account.sh` | bcds，用 sudo（你本人输密码），只跑一次 | 建账号 aml、数据目录 `/home/bcds/aml-data`、开机自启（linger）、加 Mac 公钥 |
| 2 | `02-install-clickhouse.sh` | aml，不用 sudo | 装 ClickHouse 26.8 LTS（核对 SHA-512），生成配置和密码，装成用户级服务 `aml-clickhouse` |

- `clickhouse/config.xml`：ClickHouse 配置模板。只监听 127.0.0.1；每次写入都先落盘（fsync）；不开 query_log、metric_log 等监控日志表（少写盘）；最多用 32 GiB 内存。
- `systemd/aml-clickhouse.service`：用户级服务。读写硬盘用空闲级（idle），TRON 节点优先。

常用命令（以 aml 登录后）：

```bash
systemctl --user status aml-clickhouse        # 状态
journalctl --user -u aml-clickhouse -n 50     # 服务日志
tail -n 50 /home/bcds/aml-data/clickhouse/log/clickhouse-server.err.log
systemctl --user restart aml-clickhouse       # 重启（数据不会丢）
```

注：连库测试里有两个是给测试环境用的（要求测试库不是 UTC 时区、用 system.query_log 做证据），
在这份生产配置上会失败，属正常；程序本身只用到 system.settings 和 system.tables。
