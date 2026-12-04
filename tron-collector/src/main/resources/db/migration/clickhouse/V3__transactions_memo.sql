-- 交易备注 raw_data.data（2026-12-04 加，解析版本 2）。存节点给的十六进制原文：备注是任意字节，不一定是合法 UTF-8，
-- 而写入走 JSON，没法原样带非 UTF-8 的字节。查文字用 unhex(memo)。旧块（解析版本 1）这一列是 NULL，不代表没有备注。
ALTER TABLE ${db}.transactions ADD COLUMN IF NOT EXISTS memo Nullable(String) CODEC(ZSTD(3));
