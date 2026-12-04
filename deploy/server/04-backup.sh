#!/usr/bin/env bash
# =====================================================================
# 以 aml 身份给 tron 库拍一份快照（不用 sudo）。由 aml-backup.timer 每天自动跑一次。
#   bash ~/deploy/04-backup.sh
#
# 做法：ClickHouse 的 ALTER TABLE ... FREEZE。它给每张表当前的数据零件做「硬链接」，几秒就完，
# 不复制数据，刚拍完不多占空间；以后后台合并把旧零件换掉时，快照还留着旧零件，才开始多占空间。
#   - 不停 sync、不停合并。先冻 blocks（提交记录），再冻明细表：快照里标成已提交的块，
#     它的明细在更早就写完了，一定也在快照里；明细表里多出来的「还没提交的块」，恢复后 sync 会清掉重写。
#   - 每张表快照里有多少行，直接数零件里的 count.txt（精确），写进 counts.tsv；恢复演练拿它比对。
#   - 同时存一份建表语句 schema.sql。counts.tsv 最后写，有它才算拍完。
#   - 只留最近 KEEP_SNAPSHOTS 份（默认 7），更早的和没拍完的删掉。
#   - 日志里记行数、快照额外占的空间（被合并换掉、只剩快照还在用的零件）和数据盘剩余空间。
# 快照和数据在同一块盘上：防误删、写错（DROP、DELETE、程序写坏），防不了整块盘坏；防盘坏要再拷到别的机器。
# =====================================================================
set -euo pipefail

CONF=$HOME/tron-collector/config/local.properties
DATA=${CH_DATA:-/home/bcds/aml-data/clickhouse}
SHADOW=$DATA/shadow
B=${BACKUP_DIR:-/home/bcds/aml-data/backups}   # 日志和锁
DB=tron
KEEP=${KEEP_SNAPSHOTS:-7}

die() { echo "✗ $*" >&2; exit 1; }
PW=$(sed -n 's/^clickhouse\.password=//p' "$CONF" | tail -1)
[[ -n "$PW" ]] || die "没有 ClickHouse 密码"
# 密码从标准输入交给 curl，不出现在命令行里
ch() { printf 'user = "default:%s"\n' "$PW" | curl -sS --fail-with-body --max-time 3600 -K - http://127.0.0.1:8123/ --data-binary "$1"; }
[[ $KEEP =~ ^[1-9][0-9]*$ ]] || die "KEEP_SNAPSHOTS 应该是正整数"

# 拍快照和恢复演练不能同时跑
mkdir -p "$B"
exec 9>"$B/.lock"
flock -n 9 || die "另一个快照或恢复演练正在跑"

# 名字里只用字母、数字和下划线：ClickHouse 会把「-」之类的字符转义成 %2D 再当目录名
name=snap_$(date -u +%Y%m%d_%H%M%S)
snap=$SHADOW/$name
trap '[[ -e "$snap/counts.tsv" ]] || { rm -rf -- "$snap"; echo "✗ $name 没拍完，已删掉" >&2; }' EXIT

# blocks 排第一个
mapfile -t tables < <(ch "SELECT name, toString(uuid) FROM system.tables WHERE database = '$DB' AND engine LIKE '%MergeTree'
                          ORDER BY name != 'blocks', name FORMAT TSV")
(( ${#tables[@]} > 0 )) || die "库 $DB 里没有表"
t0=$(date +%s)
for row in "${tables[@]}"; do
    ch "ALTER TABLE $DB.\`${row%%$'\t'*}\` FREEZE WITH NAME '$name'" >/dev/null
done
t1=$(date +%s)
# 防止「快照目录没生成、行数全记成 0」却当成拍好了
live=$(ch "SELECT sum(total_rows) FROM system.tables WHERE database = '$DB' AND engine LIKE '%MergeTree'")
[[ $live == 0 || -d $snap/store ]] || die "FREEZE 之后没找到 $snap/store"

# 表一张零件都没有时 FREEZE 不建目录，这时行数记 0
mkdir -p "$snap"
ch "SELECT create_table_query || ';' FROM system.tables WHERE database = '$DB' ORDER BY name FORMAT TSVRaw" > "$snap/schema.sql"
lines=()
for row in "${tables[@]}"; do
    t=${row%%$'\t'*}; uuid=${row#*$'\t'}
    n=0
    for f in "$snap/store/${uuid:0:3}/$uuid"/*/count.txt; do
        if [[ -e $f ]]; then n=$((n + $(<"$f"))); fi
    done
    lines+=("$t"$'\t'"$n")
done
printf '%s\n' "${lines[@]}" | sort > "$snap/counts.tsv.new"
mv "$snap/counts.tsv.new" "$snap/counts.tsv"
trap - EXIT
total=$(awk -F'\t' '{s += $2} END {print s + 0}' "$snap/counts.tsv")

# 只留最近 KEEP 份拍完的；没拍完的（没有 counts.tsv）也删
mapfile -t keep < <(for d in "$SHADOW"/snap_*; do if [[ -e $d/counts.tsv ]]; then echo "$d"; fi; done | sort | tail -n "$KEEP")
declare -A kept=()
for d in "${keep[@]}"; do kept[$d]=1; done
for d in "$SHADOW"/snap_*; do
    [[ -d $d && -z ${kept[$d]:-} ]] || continue
    rm -rf -- "$d"
    echo "   删掉旧快照 $(basename "$d")"
done

# du 对硬链接只算一次：先数 store，shadow 那一行就只剩「只有快照还在用」的零件
extra=$(du -sh "$DATA/store" "$SHADOW" 2>/dev/null | tail -1 | cut -f1)
free=$(df -h --output=avail "$DATA" | tail -1 | tr -d ' ')
echo "$(date -u '+%F %T') $name ${#tables[@]} 张表 $total 行，冻结用时 $((t1 - t0)) 秒；留 ${#keep[@]} 份快照，额外占 $extra；数据盘剩 $free" \
    | tee -a "$B/backups.log"
