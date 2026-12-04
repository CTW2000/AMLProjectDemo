-- 解析规则的版本号（2026-12-04 加）。加这一列之前写进去的块都是版本 1（默认值），之后写的是程序里的
-- BlockExtractor.VERSION。规则一改就升版本，用 refresh 命令找出旧版本的块撤销提交，回填按新规则重写。
ALTER TABLE ${db}.blocks ADD COLUMN IF NOT EXISTS extractor_version UInt16 DEFAULT 1;
