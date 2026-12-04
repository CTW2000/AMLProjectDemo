-- 日志目录（2026-12-04 加，解析版本 3）：没进任何表的合约事件日志（Transfer、Approval、白名单事件、USDT 的事件之外的，
-- 含没有 topic 的匿名事件），每条记一行在哪、谁发的、什么事件，不存参数。以后要用白名单外的某种事件时，
-- 按 topic0 / contract 查出交易，只补拉这些回执，不用全链重拉。
-- 不存交易哈希：按 (block_number, tx_index) 在 transactions 里查；估计全链约 10 亿行、5–15 GB。
CREATE TABLE IF NOT EXISTS ${db}.other_logs
(
    block_number  UInt64 CODEC(Delta, ZSTD(3)),
    block_time    DateTime('UTC') CODEC(Delta, ZSTD(3)),
    tx_index      UInt32,
    log_index     Int32,
    contract      String,     -- 发出事件的合约（Base58；地址不合法时原样）
    topic0        String,     -- 事件签名的 Keccak-256，小写不带 0x；匿名事件为空串
    INDEX idx_block block_number TYPE minmax GRANULARITY 1
)
ENGINE = ReplacingMergeTree
PARTITION BY toYYYYMM(block_time)
ORDER BY (topic0, contract, block_number, tx_index, log_index);
