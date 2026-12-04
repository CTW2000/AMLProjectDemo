-- 授权事件：任何合约发出的 TRC20 Approval(owner, spender, value)，假币也存（2026-12-04 加，解析版本 2）。
-- 用途：授权盗币。受害人授权给盗币者后被 transferFrom 转走，转账里看不出是谁动的手，授权记录说明谁有权动这笔钱。
-- 按授权人排序：查「某地址授权过谁」最快；查「谁授权给了某地址」靠 spender 的布隆过滤索引跳过大部分数据块。
CREATE TABLE IF NOT EXISTS ${db}.token_approvals
(
    block_number  UInt64,
    block_time    DateTime('UTC'),
    tx_hash       FixedString(64),
    tx_index      UInt32,
    log_index     Int32,
    token         LowCardinality(String),   -- 发出事件的合约（Base58）
    owner         String,                   -- 授权人
    spender       String,                   -- 被授权人
    amount_raw    UInt256,                  -- 授权额度，链上原始整数；0 = 撤销，2^256-1 = 常见的无限授权
    INDEX idx_block block_number TYPE minmax GRANULARITY 1,      -- 按块号清理残留时不用扫整个分区
    INDEX idx_spender spender TYPE bloom_filter GRANULARITY 4
)
ENGINE = ReplacingMergeTree
PARTITION BY toYYYYMM(block_time)
ORDER BY (owner, token, block_number, tx_index, log_index);
