-- 解析版本 3（2026-12-04）：资源代理多了两种来源，老式质押（Stake 1.0）和合约执行时代理（内部交易）。
--   seq           在交易里的序号：0 = 交易本身，k = 回执里第 k 条内部交易。一个合约一次调用能代理给好几个地址，
--                 原来的排序键 (receiver_address, block_number, tx_index) 会把它们合并成一条，所以加进排序键
--   via_contract  true = 合约执行时代理的（出借方是合约）
--   stake_version 1 = 老式质押，2 = Stake 2.0。加列之前的行都是 Stake 2.0 的代理交易，默认 2 正好
-- 只改元数据（25.8、26.8 实测 0 个 mutation，重复执行不报错）。注意：加进排序键的新列不能带 DEFAULT，
-- ClickHouse 会拒绝整条 ALTER；不写 DEFAULT 时 UInt32 本来就是 0。
ALTER TABLE ${db}.resource_delegations
    ADD COLUMN IF NOT EXISTS seq UInt32,
    ADD COLUMN IF NOT EXISTS via_contract Bool DEFAULT false,
    ADD COLUMN IF NOT EXISTS stake_version UInt8 DEFAULT 2,
    MODIFY ORDER BY (receiver_address, block_number, tx_index, seq);
