# AMLProjectDemo

自建 AML（反洗钱）系统。从 TRON 链上的原始数据开始，一层层往上搭：

| 层 | 内容 | 状态 |
|---|---|---|
| 第一层（L1+L2） | 从节点拉区块和回执 → 解析成转账记录 → 写入 ClickHouse | **进行中** |
| 第二层（L3） | 按地址计算特征：账龄、快进快出、对手方集中度、N 跳风险暴露…… | 未开始 |
| 第三层及以上 | 标签、规则、评分、KYT 接口、告警、调查画布 | 未开始 |

## 目录

```
tron-collector/     第一层的采集程序（Java 25 + Maven）
  src/main/java/    程序代码
  src/test/java/    单元测试
  config/           本地配置模板（你的 API Key 放这里，不提交）
```

## 当前进度：第一层分 5 个阶段

| 阶段 | 内容 | 状态 |
|---|---|---|
| 0 | 工程骨架、取块接口、HTTP 节点实现、`probe` 体检命令 | 完成（ZAN 实测通过） |
| 1 | 解析：TRX、TRC10、TRC20（USDT 等）、内部交易 → 统一转账记录；真实交易逐笔对照 Tronscan | 待你审阅 |
| 2 | ClickHouse 建表与写入，保证每个块只写一次；4 张关系表；日汇总重算 | 待你审阅 |
| 3 | 实时追尾最新固化块 + 回填最近 N 天；限流、重试、断点续跑 | 未开始 |
| 4 | 数据质量：块号连续性、USDT 余额对账、监控 | 未开始 |

现阶段数据来自第三方节点服务商 ZAN（免费版）；自建节点就绪后改配置即可切换。

## 快速开始

需要：JDK 25、Maven 3.9.12 以上（更早的 3.9 在 JDK 25 上会多打印一条 sun.misc.Unsafe 警告，不影响结果）。

```bash
cd tron-collector
cp config/local.properties.example config/local.properties   # 然后编辑它，填入服务商地址和 Key
mvn package                                                   # 编译 + 跑单元测试 + 打包
java -jar target/tron-collector.jar                           # 列出所有命令；<命令> --help 看这个命令的参数
java -jar target/tron-collector.jar probe                     # 体检：连节点、取块、取回执
java -jar target/tron-collector.jar parse                     # 解析最新固化块，打印转账统计和样例
```

写进 ClickHouse（阶段 2）：先起一个 ClickHouse，再建表、入库、算日汇总。

```bash
docker run -d --name ch -p 8123:8123 -e CLICKHOUSE_PASSWORD=<密码> -e TZ=Asia/Shanghai clickhouse/clickhouse-server:26.8
# 在 config/local.properties 里填 clickhouse.password=<密码>
java -jar target/tron-collector.jar schema                    # 建库，把表结构迁移到最新版本（重复执行没有副作用）
java -jar target/tron-collector.jar ingest --count 20         # 取最新 20 个固化块写进去（每块 2 次节点请求）
java -jar target/tron-collector.jar rollup                    # 重算已写全的天的日汇总
```

持续同步（阶段 3）：一直跑，跟新块写库；空闲时按每日额度从新往旧补库里的缺口，每小时算日汇总。Ctrl-C 停。
回填读的老块也压在节点的硬盘上，所以有两种自动刹车（超过上限暂停，回到一半以内再继续，跟新块照常）：节点的最新固化块
比现在晚超过 10 分钟（`sync.backfill.max-node-lag-ms`，0 = 不看），或者硬盘压力（Linux PSI 的 full avg10）超过
`sync.backfill.max-io-pressure`（默认 0 = 不看）。`sync.backfill.parallel-requests` 设回填同时发几个请求（取块和取回执合计：一批的块和它们的回执一起取，回执不用等块）。
状态行里有回填每批平均用时（取块 / 块和回执都到 / 写库），看瓶颈在哪一步。
退出码：0 = 正常停下；1 = 暂时性的（节点、库暂时连不上，写库重试用完），过一会儿重启接着跑；
3 = 要人看（数据源不记内部交易了、金丝雀块配置错），继续写会写出错的数据，不要自动重启。

```bash
java -jar target/tron-collector.jar sync --dry-run --max-minutes 10   # 先试：只取数、解析，不写库
java -jar target/tron-collector.jar sync                              # 正式跑：补库里已有范围内的缺口
java -jar target/tron-collector.jar sync --backfill-from 88000000     # 同时往回补到这个块
```

按地址查 USDT 余额：只用库里的流水（转入 − 转出 − 被 Tether 销毁的黑名单资金，加上创建者的初始发行），
从 USDT 上线的块 8,418,292 到要查的块缺一个就拒绝，不给猜出来的数。只读，可以和 sync 同时跑。

```bash
java -jar target/tron-collector.jar balance --address T…                                   # 库里最新的块
java -jar target/tron-collector.jar balance --address T… --at 2026-12-01T08:00:00+08:00    # 某一刻（要带时区）
java -jar target/tron-collector.jar balance --address T… --block 88,460,767                # 某个块执行完之后
java -jar target/tron-collector.jar balance --address T… --from 2026-11-01 --to 2026-11-30 # 每天收盘（UTC）
java -jar target/tron-collector.jar balance --check-destroyed      # 对账：每次销毁的金额 = 算出的销毁前余额
```

连 ClickHouse 的测试默认跳过（会打印一段提示）；写入纪律只有它们在测，改了 store 包就要设置环境变量跑一次
（每个测试用随机库名，测完删掉）：
`CLICKHOUSE_URL=http://localhost:8123 CLICKHOUSE_PASSWORD=<密码> mvn test`
测试用的 ClickHouse 不能是 UTC 时区（上面命令里的 `TZ=Asia/Shanghai`），否则「按 UTC 切天」写错了也测不出来，
有一条测试会直接失败提醒。

改表结构用 Flyway：在 `tron-collector/src/main/resources/db/migration/clickhouse/` 下加新文件
`V2__说明.sql`、`V3__…`，再运行 `schema`。执行过的版本记在库里的 `flyway_schema_history` 表。ClickHouse 没有事务，
Flyway 在 ClickHouse 上也没有锁，所以要守几条规矩（第一条 Flyway 自己会拦，第二条 `SchemaTest` 会检查）：
- 已经执行过的文件不要改（改了 `schema` 会报校验错误），要改就写新版本；
- 新文件一个只放一条语句，尽量写成能重复执行的（`ADD COLUMN IF NOT EXISTS` 等）；
- 只用 `schema` 命令迁移，它会先拿写入锁，sync、ingest 在跑时会被拒绝；
- 某个版本执行失败时，先人工清掉它做了一半的改动，再 `schema --repair` 去掉失败记录，然后重新 `schema`。

入库后直接查 transfers、address_transfers 等明细表时，只看 blocks 里有的块：写到一半失败的块，
明细可能已经在表里、但还没提交（下次写同一段块时会被清掉）。

解析版本 2（2026-12-04）新增：
- `token_approvals`：TRC20 授权（Approval 事件，谁允许谁花自己哪个代币、额度多少；额度 0 是撤销授权）。
  4 个 topic 的（NFT 的 TRC721 授权）和格式不对的照旧原样进 `unparsed_logs`。
- `transactions.memo`：交易备注（`raw_data.data`），按节点给的十六进制原样存（小写、不带 0x），
  不一定是文本，要看文字用 `unhex(memo)`。
- `contract_events`：白名单里的合约事件原样存（跨链桥 LayerZero 的 PacketSent / OFTSent、JustLend 能量租赁、
  USDC 的黑名单）。只按 topic0 认事件、不认合约，所以同名事件谁发的都会存，用 `contract` 列筛。
  白名单在代码里（`ContractEvents.ALLOWLIST`），改它也算改解析规则。
- `blocks.extractor_version`：写这个块时的解析版本。加这一列之前写的块是 1。

解析版本 3（2026-12-04）新增：
- `resource_delegations` 多了两种来源：老式质押（Stake 1.0 的 FreezeBalance / UnfreezeBalance 带接收方，
  收回的数量取回执的 `unfreeze_amount`），和合约执行时代理（内部交易 delegateResourceOf*、unDelegateResourceOf*、
  freezeFor*、unfreezeFor*，出借方是合约）。新列 `seq`（0 = 交易本身，k = 第 k 条内部交易，进排序键）、
  `via_contract`、`stake_version`（1 = 老式，2 = Stake 2.0）。
- `other_logs`（日志目录）：上面哪张表都没进的日志（含匿名事件）各一行，只记块号、交易序号、日志序号、合约、topic0，
  不存参数和交易哈希。以后要用白名单外的事件时，按它查出交易、只补拉这些回执。

`ExtractorVersionGuardTest` 对全部真实样本的解析输出算指纹：改了规则忘了升 `BlockExtractor.VERSION` 会变红。

解析规则一改（输出会变的改动：新表、新列、新白名单、改解析），就把 `BlockExtractor.VERSION` 加 1，
上线后用 `refresh` 把按旧规则写的块变回「没写过」，回填会把它们当缺口按新规则重写：

```bash
java -jar target/tron-collector.jar refresh --dry-run            # 只列出解析版本低于当前版本的块：多少个、哪几段
java -jar target/tron-collector.jar refresh                      # 撤销这些块的提交，删掉它们的旧明细
java -jar target/tron-collector.jar refresh --from 80000000 --to 88000000   # 只处理这一段块号
```

库里的块全都过时、又没给 `--from`/`--to` 时，`refresh` 直接 TRUNCATE 清空 blocks 和明细表（汇总表不动，
日汇总会在这些天重写完后重算），不按段删：轻量删除只打删除标记，删掉的行要等后台合并才腾出盘，
在慢盘上还要给每个分片落几次盘。ClickHouse 默认不许清空 50 GB 以上的表，`refresh` 在语句里关掉了这个上限。

`refresh` 要先停 sync（它也拿写入锁），也要先停每日快照：快照赶上删到一半的时候，拍到的是半截数据。
重写完之前这些块查不到；如果库里所有块都是旧版本，`refresh` 之后库是空的，sync 会从最新块开始跟，
旧块靠回填（`--backfill-from`）补回来。

每个阶段做了什么、要懂的概念、怎么验证的、独立审查发现了什么，都整理在一份文档里：
[AML 平台：阶段 0–1 汇总](https://claude.ai/artifact/RvyFhbWhUyQZzfuzw5vmnJ)（claude.ai 上的私有文档）。
仓库里不再单独放学习笔记和审查记录，以后的阶段也加到这份文档里。
