#!/usr/bin/env bash
# =====================================================================
# 恢复演练（aml 身份，不用 sudo）：把一份快照恢复成另一个库 tron_restore_check，
# 逐表比对行数和拍快照时记下的是否一样，比完删掉这个库。不碰正在用的 tron 库。
#   bash ~/deploy/05-restore-check.sh                 # 用最近一份快照
#   bash ~/deploy/05-restore-check.sh snap_...        # 指定某份快照
#   加 --deep：再核对「blocks 里记的交易数、转账数」和明细表实际行数一致（要扫明细表，数据大时慢）
#   加 --keep：比完不删 tron_restore_check
#   加 --swap：比对通过后，把 tron 的每张表和 tron_restore_check 里的对调（真要恢复时用，要先停 sync）。
#             对调后 tron 就是快照时的样子，原来的数据留在 tron_restore_check 里，看完再删。
#             一定是所有表一起换：只换一张，会和 blocks 里的提交记录对不上
# 做法：按 tron 的表结构建空表，停掉这些表的合并，把快照里的零件硬链接进 detached/ 再 ATTACH。
#       硬链接不复制数据，几乎不占空间；停合并是为了比对时零件和快照里一模一样
#       （ReplacingMergeTree 合并会去重，行数会变）。
# =====================================================================
set -euo pipefail

CONF=$HOME/tron-collector/config/local.properties
DATA=${CH_DATA:-/home/bcds/aml-data/clickhouse}
SHADOW=$DATA/shadow
B=${BACKUP_DIR:-/home/bcds/aml-data/backups}
DB=tron
CHK=tron_restore_check

die() { echo "✗ $*" >&2; exit 1; }
PW=$(sed -n 's/^clickhouse\.password=//p' "$CONF" | tail -1)
[[ -n "$PW" ]] || die "没有 ClickHouse 密码"
ch() { printf 'user = "default:%s"\n' "$PW" | curl -sS --fail-with-body --max-time 43200 -K - http://127.0.0.1:8123/ --data-binary "$1"; }

deep=no; keep=no; swap=no; name=
for a in "$@"; do
    case $a in
        --deep) deep=yes ;;
        --keep) keep=yes ;;
        --swap) keep=yes; swap=yes ;;
        -*) die "不认识的参数 $a" ;;
        *) name=$(basename "$a") ;;
    esac
done

if [[ $swap == yes ]]; then
    state=$(systemctl --user show -p ActiveState --value aml-sync.service 2>/dev/null || true)
    [[ $state != active && $state != activating ]] || die "要先停 sync：systemctl --user stop aml-sync"
fi

mkdir -p "$B"
exec 9>"$B/.lock"
flock -n 9 || die "另一个快照或恢复演练正在跑"

if [[ -z $name ]]; then
    name=$(for d in "$SHADOW"/snap_*; do if [[ -e $d/counts.tsv ]]; then basename "$d"; fi; done | sort | tail -1)
fi
snap=$SHADOW/$name
[[ -n $name && -s $snap/counts.tsv ]] || die "没有找到拍完的快照 ${name:-（一份都没有）}"

echo "== 从 $name 恢复成 $CHK"
ch "DROP DATABASE IF EXISTS $CHK SYNC"
[[ $keep == yes ]] || trap 'ch "DROP DATABASE IF EXISTS $CHK SYNC" >/dev/null 2>&1 || true' EXIT
ch "CREATE DATABASE $CHK"
t0=$(date +%s)
while IFS=$'\t' read -r t _; do
    uuid=$(ch "SELECT toString(uuid) FROM system.tables WHERE database = '$DB' AND name = '$t'")
    [[ -n $uuid ]] || die "tron 里没有表 $t（整张表被删时，先用 schema 命令按迁移重建表结构）"
    ch "CREATE TABLE $CHK.\`$t\` AS $DB.\`$t\`"
    ch "SYSTEM STOP MERGES $CHK.\`$t\`"
    src=$snap/store/${uuid:0:3}/$uuid
    [[ -d $src ]] || continue                     # 拍快照时这张表是空的
    dst=$(ch "SELECT data_paths[1] FROM system.tables WHERE database = '$CHK' AND name = '$t'")detached
    declare -A pids=()
    for p in "$src"/*/; do
        p=${p%/}
        cp -al "$p" "$dst/"
        pids[${p##*/}]=1
    done
    # 零件名是「分区ID_最小块号_最大块号_层级」，按分区一次 ATTACH 整个分区
    for pid in $(printf '%s\n' "${!pids[@]}" | sed 's/_.*//' | sort -u); do
        ch "ALTER TABLE $CHK.\`$t\` ATTACH PARTITION ID '$pid'"
    done
    unset pids
done < "$snap/counts.tsv"
echo "   用时 $(( $(date +%s) - t0 )) 秒"

got=$(ch "SELECT name, total_rows FROM system.tables WHERE database = '$CHK' AND total_rows IS NOT NULL ORDER BY name FORMAT TSV")
if ! diff "$snap/counts.tsv" <(printf '%s\n' "$got") >/dev/null; then
    echo "✗ 行数对不上（< 是拍快照时，> 是恢复后）："
    diff "$snap/counts.tsv" <(printf '%s\n' "$got") || true
    exit 1
fi
echo "✓ $(wc -l < "$snap/counts.tsv") 张表的行数和拍快照时完全一样"

if [[ $deep == yes ]]; then
    r=$(ch "SELECT (SELECT sum(tx_count) FROM $CHK.blocks),
                   (SELECT count() FROM $CHK.transactions WHERE block_number IN (SELECT block_number FROM $CHK.blocks)),
                   (SELECT sum(transfer_count) FROM $CHK.blocks),
                   (SELECT count() FROM $CHK.transfers WHERE block_number IN (SELECT block_number FROM $CHK.blocks))
            FORMAT TSV")
    read -r tx_want tx_got tr_want tr_got <<< "$r"
    if [[ $tx_want == "$tx_got" && $tr_want == "$tr_got" ]]; then
        echo "✓ 已提交的块：交易 $tx_got 行、转账 $tr_got 行，和 blocks 里记的一样（快照里没有缺明细的块）"
    else
        echo "✗ 已提交的块明细对不上：交易 记 $tx_want / 实际 $tx_got，转账 记 $tr_want / 实际 $tr_got"
        exit 1
    fi
fi

if [[ $keep == yes ]]; then
    for t in $(cut -f1 "$snap/counts.tsv"); do ch "SYSTEM START MERGES $CHK.\`$t\`"; done
    if [[ $swap == yes ]]; then
        for t in $(cut -f1 "$snap/counts.tsv"); do ch "EXCHANGE TABLES $DB.\`$t\` AND $CHK.\`$t\`"; done
        echo "✓ 已把 $DB 换成 $name 时的样子；原来的数据在 $CHK 里，确认不要了再 DROP DATABASE $CHK"
        echo "   然后 systemctl --user start aml-sync，快照之后的块 sync 会接着补"
    else
        echo "   $CHK 保留着（合并已恢复）；不用了记得 DROP DATABASE $CHK"
    fi
else
    echo "   $CHK 已删掉"
fi
