#!/usr/bin/env bash
# =====================================================================
# 恢复演练（aml 身份，不用 sudo）：把一次备份恢复成另一个库 tron_restore_check，
# 逐表比对行数和备份时记下的是否一样，比完删掉这个库。不碰正在用的 tron 库。
#   bash ~/deploy/05-restore-check.sh            # 用最近一次做完的备份
#   bash ~/deploy/05-restore-check.sh inc-...    # 指定某次备份
# 做法：先只恢复表结构，停掉这些表的后台合并，再恢复数据。这样比对时的数据零件和备份里一模一样，
#       不会因为 ReplacingMergeTree 合并去重让行数变少、误报「对不上」。
# 注意：恢复会把整个库复制一份，要占和数据一样多的空间和硬盘读写。
# =====================================================================
set -euo pipefail

CONF=$HOME/tron-collector/config/local.properties
B=${BACKUP_DIR:-/home/bcds/aml-data/backups}
DB=tron
CHECK_DB=tron_restore_check

die() { echo "✗ $*" >&2; exit 1; }
PW=$(sed -n 's/^clickhouse\.password=//p' "$CONF" | tail -1)
[[ -n "$PW" ]] || die "没有 ClickHouse 密码"
ch() { printf 'user = "default:%s"\n' "$PW" | curl -sS --fail-with-body --max-time 43200 -K - http://127.0.0.1:8123/ --data-binary "$1"; }

exec 9>"$B/.lock"
flock -n 9 || die "另一个备份或恢复演练正在跑"

if [[ -n "${1:-}" ]]; then
    name=$(basename "$1")
else
    # 只看做完的（有 counts.tsv 的），按时间取最新
    name=$(for f in "$B"/full-*.counts.tsv "$B"/inc-*.counts.tsv; do if [[ -e $f ]]; then basename "${f%.counts.tsv}"; fi; done \
           | sed -E 's/^(full|inc)-(.*)$/\2 \1-\2/' | sort | tail -1 | cut -d' ' -f2)
fi
[[ -n "$name" && -d "$B/$name" ]] || die "没有找到备份 $name"
[[ -s "$B/$name.counts.tsv" ]] || die "备份 $name 没有行数记录（可能没做完）"

echo "== 从 $name 恢复成 $CHECK_DB"
ch "DROP DATABASE IF EXISTS $CHECK_DB SYNC"
trap 'ch "DROP DATABASE IF EXISTS $CHECK_DB SYNC" >/dev/null 2>&1 || true' EXIT
t0=$(date +%s)
ch "RESTORE DATABASE $DB AS $CHECK_DB FROM File('$B/$name') SETTINGS structure_only = 1" >/dev/null
for t in $(ch "SELECT name FROM system.tables WHERE database = '$CHECK_DB' AND engine LIKE '%MergeTree' FORMAT TSV"); do
    ch "SYSTEM STOP MERGES $CHECK_DB.\`$t\`" >/dev/null
done
ch "RESTORE DATABASE $DB AS $CHECK_DB FROM File('$B/$name') SETTINGS create_database = 'must-exist', create_table = 'must-exist'" >/dev/null
echo "   用时 $(( $(date +%s) - t0 )) 秒"

got=$(ch "SELECT name, total_rows FROM system.tables WHERE database = '$CHECK_DB' AND total_rows IS NOT NULL ORDER BY name FORMAT TSV")
if diff "$B/$name.counts.tsv" <(printf '%s\n' "$got") >/dev/null; then
    echo "✓ $(wc -l < "$B/$name.counts.tsv") 张表的行数和备份时完全一样；$CHECK_DB 已删掉"
else
    echo "✗ 行数对不上（< 是备份时，> 是恢复后）："
    diff "$B/$name.counts.tsv" <(printf '%s\n' "$got") || true
    exit 1
fi
