-- 白名单合约事件原文（2026-12-04 加，解析版本 2）：跨链桥（LayerZero PacketSent、OFTSent）、USDC 冻结和解冻等，
-- 白名单在代码里（extract/ContractEvents.java），改白名单要升解析版本号。只按 topic0 筛、不按合约筛，
-- 假合约发的同名事件也在这里，用的时候按 contract 过滤。
CREATE TABLE IF NOT EXISTS ${db}.contract_events
(
    block_number  UInt64,
    block_time    DateTime('UTC'),
    tx_hash       FixedString(64),
    tx_index      UInt32,
    log_index     Int32,
    contract      String,                   -- 发出事件的合约（Base58）
    event         LowCardinality(String),   -- 事件名，如 OFTSent（以 topic0 为准）
    topic0        FixedString(64),          -- 事件签名的 Keccak-256
    topics        Array(String),            -- 节点给的全部 topics 原文（含 topic0）
    data          String,                   -- 节点给的 data 原文（十六进制）
    INDEX idx_block block_number TYPE minmax GRANULARITY 1
)
ENGINE = ReplacingMergeTree
PARTITION BY toYYYYMM(block_time)
ORDER BY (topic0, contract, block_number, tx_index, log_index);
