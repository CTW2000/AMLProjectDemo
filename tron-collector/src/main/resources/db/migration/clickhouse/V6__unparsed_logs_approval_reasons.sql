-- unparsed_logs 加两种原因（2026-12-04，解析版本 2）：4 个 topic 的 Approval（一般是 NFT 授权）和格式不对的 Approval。
-- 只在 Enum 末尾加值、已有的值不变，ClickHouse 只改表定义，不重写数据。重复执行结果一样。
ALTER TABLE ${db}.unparsed_logs MODIFY COLUMN reason Enum8('transfer_4_topics' = 1, 'transfer_malformed' = 2, 'blacklist_malformed' = 3, 'usdt_other' = 4, 'approval_4_topics' = 5, 'approval_malformed' = 6);
