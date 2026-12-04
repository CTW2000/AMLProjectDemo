-- ============================================================================
-- 第一层数据表（阶段 2），表结构的第 1 版。schema 命令用 Flyway 执行：库由 Flyway 建，执行过的版本记在
-- 库里的 flyway_schema_history 表，已执行的版本不会再执行。${db} 会被替换成配置里的库名（clickhouse.database，默认 tron）。
--
-- 以后改表结构的规矩（ClickHouse 没有事务，Flyway 在 ClickHouse 上也没有锁，实测见文档）：
--   * 不要改已经执行过的版本文件（Flyway 会校验内容，改了就拒绝启动），改表写新文件 V2__说明.sql、V3__…
--   * 一个新文件只放一条语句。两条语句时第二条失败，第一条的改动会留在库里，要人工清掉再 schema --repair。
--   * 尽量写成能重复执行的（ADD COLUMN IF NOT EXISTS 等）。
--   * 只用 schema 命令迁移，它会先拿写入锁：sync、ingest 在跑时不会同时改表。
--   * 本文件是例外：全是 CREATE … IF NOT EXISTS，中途失败后清掉失败记录重跑也不会出错。
--
-- 写入纪律（详见 store/ClickHouseWriter.java）：
--   1. 一个块的明细（transactions、transfers 及其地址视角、4 张关系表、unparsed_logs）全部写完，
--      最后才写 blocks 的那一行。blocks 里有这一行 = 这个块已完整写入（「提交」）。
--   2. 已提交的块不再重写；没提交的块写之前先删掉它的残留（上次写到一半失败留下的）。
--   3. 日汇总 address_daily 不用物化视图实时累加（重复写入会重复累加，事后去不掉），
--      改成整天写完后从明细重算一遍；重算是「写入这一天的新结果，再删掉这一天更早算出的旧结果」，重跑多少次结果都一样。
--      重算前会核对这一天每个块的明细行数等于 blocks 里记的 tx_count、transfer_count，对不上就拒绝汇总。
--   4. 同一个库同时只能有一个写入进程（store/WriterLock）。两个进程同时写同一个块会留下明细不全的已提交块（实测见文档）。
--
-- 共同约定：
--   * 时间一律 DateTime('UTC')。不写时区时按服务器时区算，服务器在东八区时 toDate() 会把 UTC 16 点以后的块
--     算到第二天（实测见阶段 2 文档）。
--   * 地址一律 Base58（T 开头）。金额一律链上原始整数 UInt256，不换算精度：大多数代币的精度要查合约才知道，
--     换算放到查询和特征层做。
--   * ReplacingMergeTree 的排序键就是去重键：排序键相同的两行只留一行，而且同一条 INSERT 里就会去重。
--     所以排序键必须能唯一确定一行，否则会悄悄丢数据（计划初稿 resource_delegations 的 (receiver, block_number)
--     就有这个问题，同一块里给同一地址的两次代理会只剩一次，已改）。
--   * 这些表都是单机 MergeTree，没有「插入去重」。以后换成 Replicated* 引擎时，必须同时设
--     replicated_deduplication_window = 0，否则「删掉残留再重写」时内容相同的重写会被当成重复而丢弃（实测见文档）。
-- ============================================================================

-- 一行 = 一个已完整写入的块。最后写，是整个块的提交标记。
CREATE TABLE IF NOT EXISTS ${db}.blocks
(
    block_number          UInt64,
    block_hash            FixedString(64),
    parent_hash           FixedString(64),
    block_time            DateTime('UTC'),
    tx_count              UInt32,                    -- 交易数，做「每块入库交易数 = 块里交易数」核对用
    transfer_count        UInt32,                    -- 转账数
    internal_tx_recorded  Bool,                      -- 数据源这个块有没有记录内部交易（false 时内部转账为 0 不代表链上没有）
    source                LowCardinality(String),    -- 数据源（节点地址的主机名，如 api.zan.top），同一个块不会混用两个数据源
    ingested_at           DateTime64(3, 'UTC') DEFAULT now64(3)  -- 提交时间；比日汇总的计算时间晚就说明那天要重算
)
ENGINE = ReplacingMergeTree
ORDER BY block_number;

-- 一行 = 一笔交易及其回执摘要。失败交易只出现在这里。
CREATE TABLE IF NOT EXISTS ${db}.transactions
(
    block_number        UInt64,
    block_time          DateTime('UTC'),
    tx_hash             FixedString(64),
    tx_index            UInt32,
    contract_type       LowCardinality(String),
    owner_address       Nullable(String),
    target_address      Nullable(String),
    success             Bool,
    contract_ret        LowCardinality(Nullable(String)),
    fee_sun             UInt64,
    energy_usage_total  UInt64,
    energy_fee_sun      UInt64,
    net_usage           UInt64,
    net_fee_sun         UInt64,
    raw_params          Nullable(String),          -- 方案 A：会动钱但还没解析成转账的 8 种类型，原样存节点给的参数（JSON）
    raw_receipt         Nullable(String),          -- 方案 A：同样这 8 种，回执里它特有的字段（JSON），如 Bancor 实际换到的数量
    INDEX idx_tx_hash tx_hash TYPE bloom_filter GRANULARITY 4
)
ENGINE = ReplacingMergeTree
PARTITION BY toYYYYMM(block_time)
ORDER BY (block_number, tx_index);

-- 一行 = 一次成功的价值转移（TRX、TRC10、TRC20、内部交易）。
CREATE TABLE IF NOT EXISTS ${db}.transfers
(
    block_number   UInt64,
    block_time     DateTime('UTC'),
    tx_hash        FixedString(64),
    tx_index       UInt32,
    log_index      Int32,      -- TRX/TRC10 主转账为 -1；TRC20 为日志序号；内部交易为该交易里内部交易金额的流水号
    transfer_type  Enum8('trx' = 1, 'trc10' = 2, 'trc20' = 3, 'internal' = 4),
    token          LowCardinality(String),   -- 'TRX'、TRC10 代币 ID 或 TRC20 合约地址
    from_address   String,
    to_address     String,
    amount_raw     UInt256
)
ENGINE = ReplacingMergeTree
PARTITION BY toYYYYMM(block_time)
ORDER BY (block_number, tx_index, transfer_type, log_index);

-- 地址视角：每笔转账两行（转出方 direction = -1，转入方 +1），按地址查流水、对手方、多跳追踪用。
CREATE TABLE IF NOT EXISTS ${db}.address_transfers
(
    address        String,
    direction      Int8,
    counterparty   String,
    token          LowCardinality(String),
    block_number   UInt64,
    block_time     DateTime('UTC'),
    tx_hash        FixedString(64),
    tx_index       UInt32,
    transfer_type  Enum8('trx' = 1, 'trc10' = 2, 'trc20' = 3, 'internal' = 4),
    log_index      Int32,
    amount_raw     UInt256,
    INDEX idx_block block_number TYPE minmax GRANULARITY 1   -- 按块号清理残留时不用扫整个分区
)
ENGINE = ReplacingMergeTree
PARTITION BY toYYYYMM(block_time)
ORDER BY (address, token, block_number, tx_index, transfer_type, log_index, direction);

-- 物化视图 = 插入触发器：往 transfers 写的每一批，自动各写一份到 address_transfers。
-- 注意：只对建好之后的写入生效；删除 transfers 的行不会删掉这里的行（写入程序会两边一起删）。
CREATE MATERIALIZED VIEW IF NOT EXISTS ${db}.mv_transfers_out TO ${db}.address_transfers AS
SELECT from_address AS address, toInt8(-1) AS direction, to_address AS counterparty, token, block_number,
       block_time, tx_hash, tx_index, transfer_type, log_index, amount_raw
FROM ${db}.transfers;

CREATE MATERIALIZED VIEW IF NOT EXISTS ${db}.mv_transfers_in TO ${db}.address_transfers AS
SELECT to_address AS address, toInt8(1) AS direction, from_address AS counterparty, token, block_number,
       block_time, tx_hash, tx_index, transfer_type, log_index, amount_raw
FROM ${db}.transfers;

-- 地址 × 币种 × 天（UTC）的汇总。由 rollup 命令在这一天的块全部写完后从 address_transfers 重算，不用物化视图。
-- 只包含完整的天；当天的数据直接查 address_transfers。
CREATE TABLE IF NOT EXISTS ${db}.address_daily
(
    address          String,
    token            LowCardinality(String),
    day              Date,
    in_count         UInt64,
    out_count        UInt64,
    in_amount_raw    UInt256,   -- 注意：UInt256 求和溢出时会悄悄回绕，只可能发生在金额离谱的垃圾代币上
    out_amount_raw   UInt256,
    counterparties   AggregateFunction(uniq, String),   -- 跨天合并用 uniqMerge(counterparties)
    first_time       DateTime('UTC'),
    last_time        DateTime('UTC'),
    computed_at      DateTime64(3, 'UTC')
)
ENGINE = ReplacingMergeTree(computed_at)
PARTITION BY toYYYYMM(day)
ORDER BY (address, token, day);

-- 每次日汇总重算的记录：哪天、什么时候算的、覆盖哪些块。
CREATE TABLE IF NOT EXISTS ${db}.rollup_log
(
    day          Date,
    computed_at  DateTime64(3, 'UTC'),
    first_block  UInt64,
    last_block   UInt64,
    rows_written UInt64
)
ENGINE = MergeTree
ORDER BY (day, computed_at);

-- 一行 = 一次资源代理或收回（谁替谁付手续费）。量不小：TRON 上这类交易占比很高。
CREATE TABLE IF NOT EXISTS ${db}.resource_delegations
(
    block_number      UInt64,
    block_time        DateTime('UTC'),
    tx_hash           FixedString(64),
    tx_index          UInt32,
    action            Enum8('delegate' = 1, 'undelegate' = 2),
    owner_address     String,     -- 出借方
    receiver_address  String,     -- 借用方
    resource          Enum8('BANDWIDTH' = 0, 'ENERGY' = 1, 'TRON_POWER' = 2),
    balance_sun       UInt64,
    lock              Bool,
    lock_period       UInt64,
    INDEX idx_block block_number TYPE minmax GRANULARITY 1
)
ENGINE = ReplacingMergeTree
PARTITION BY toYYYYMM(block_time)
ORDER BY (receiver_address, block_number, tx_index);

-- 一行 = 一次显式激活（AccountCreateContract）或权限变更（AccountPermissionUpdateContract）。
-- 「第一次收到 TRX 顺带激活」不在这里，从 transfers 取每个地址的第一笔 TRX/TRC10 转入。
CREATE TABLE IF NOT EXISTS ${db}.account_events
(
    block_number      UInt64,
    block_time        DateTime('UTC'),
    tx_hash           FixedString(64),
    tx_index          UInt32,
    event_type        Enum8('create' = 1, 'permission_update' = 2),
    address           String,          -- 被激活 / 被改权限的地址
    actor             String,          -- 激活者 / 改权限的发起方
    owner_keys        Array(String),   -- 改权限后 owner 权限的签名地址；不含 address 本身时，账户已归别人控制
    active_keys       Array(String),
    permissions_json  Nullable(String),
    INDEX idx_block block_number TYPE minmax GRANULARITY 1
)
ENGINE = ReplacingMergeTree
PARTITION BY toYYYYMM(block_time)
ORDER BY (address, block_number, tx_index, event_type);

-- 一行 = 真 USDT 合约发出的一条黑名单事件（Tether 冻结地址的一手记录）。
CREATE TABLE IF NOT EXISTS ${db}.usdt_blacklist_events
(
    block_number  UInt64,
    block_time    DateTime('UTC'),
    tx_hash       FixedString(64),
    tx_index      UInt32,
    log_index     Int32,
    event_type    Enum8('added' = 1, 'removed' = 2, 'destroyed' = 3),
    address       String,
    amount_raw    UInt256,     -- destroyed：被销毁的 USDT（除以 10^6）；销毁不发 Transfer 事件，对账要减去
    INDEX idx_block block_number TYPE minmax GRANULARITY 1
)
ENGINE = ReplacingMergeTree
PARTITION BY toYYYYMM(block_time)
ORDER BY (address, block_number, tx_index, log_index);

-- 一行 = 一条没能解析、原样保存的日志：4 个 topic 的 Transfer（一般是 NFT）、格式不对的 Transfer 或黑名单事件，
-- 以及真 USDT 合约的其他事件（增发、销毁等，授权 Approval 除外）。
CREATE TABLE IF NOT EXISTS ${db}.unparsed_logs
(
    block_number  UInt64,
    block_time    DateTime('UTC'),
    tx_hash       FixedString(64),
    tx_index      UInt32,
    log_index     Int32,
    reason        Enum8('transfer_4_topics' = 1, 'transfer_malformed' = 2, 'blacklist_malformed' = 3, 'usdt_other' = 4),
    contract      Nullable(String),   -- Base58；地址不合法时是节点给的原文
    topics        Array(String),
    data          String
)
ENGINE = ReplacingMergeTree
PARTITION BY toYYYYMM(block_time)
ORDER BY (block_number, tx_index, log_index);
