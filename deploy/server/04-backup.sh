#!/usr/bin/env bash
# =====================================================================
# 以 aml 身份备份 ClickHouse 的 tron 库（不用 sudo）。由 aml-backup.timer 每天自动跑一次。
#   bash ~/deploy/04-backup.sh            # 做一次备份
#   bash ~/deploy/04-backup.sh --finish   # 只做收尾：恢复合并、把 sync 启动回来（服务的 ExecStopPost 会调）
#
# 规则：
#   - 7 天内没有做完的全量备份就做全量（full-时间），否则做增量（inc-时间，只存和最近一次全量相比变了的部分）
#   - 只有写出了 <备份名>.counts.tsv 的才算做完；做到一半中断的目录不会被当成增量的基础，下次运行时清掉
#   - 备份期间先停 sync，再停 tron 各表的后台合并：
#       停 sync：各张表是同一时刻的样子，「先明细、后提交记录」的顺序不会被拆开
#       停合并：ReplacingMergeTree 合并时会去掉重复行、行数会变；停住后记下的行数和备份里的完全一致
#   - 做完、出错、被停掉都会恢复合并、把 sync 启动回来；脚本万一被强杀，服务的 ExecStopPost 再兜一次底
#   - 备份读盘限速 50 MB/s（BACKUP_MBPS 可改），少和节点抢盘
#   - 只保留最近 2 次全量和它们之后的增量，更早的删掉
# 备份和数据在同一块物理盘上：能防误删、写错，防不了整块盘坏。
# =====================================================================
set -euo pipefail

CONF=$HOME/tron-collector/config/local.properties
B=${BACKUP_DIR:-/home/bcds/aml-data/backups}
DB=tron
FULL_EVERY_DAYS=7
KEEP_FULL=2
# 备份读盘限速（MB/s）：节点和我们共用一块机械盘，全量备份不限速会长时间占满磁盘
BACKUP_MBPS=${BACKUP_MBPS:-50}
FLAG=$B/.sync-stopped-by-backup

die() { echo "✗ $*" >&2; exit 1; }
PW=$(sed -n 's/^clickhouse\.password=//p' "$CONF" | tail -1)
[[ -n "$PW" ]] || die "没有 ClickHouse 密码"
# 密码从标准输入交给 curl，不出现在命令行里
ch() { printf 'user = "default:%s"\n' "$PW" | curl -sS --fail-with-body --max-time 43200 -K - "http://127.0.0.1:8123/?${2:-}" --data-binary "$1"; }
stamp() { basename "${1%.counts.tsv}" | sed -E 's/^(full|inc)-//'; }
epoch() { local s=$1; date -u -d "${s:0:8} ${s:9:2}:${s:11:2}:${s:13:2}" +%s; }
done_backups() { local f; for f in "$B"/"$1"-*.counts.tsv; do if [[ -e $f ]]; then echo "${f%.counts.tsv}"; fi; done | sort; }
merge_tables() { ch "SELECT name FROM system.tables WHERE database = '$DB' AND engine LIKE '%MergeTree' ORDER BY name FORMAT TSV"; }

finish() {
    local t ok=yes
    for t in $(merge_tables 2>/dev/null); do ch "SYSTEM START MERGES $DB.\`$t\`" >/dev/null 2>&1 || ok=no; done
    [[ $ok == yes ]] || echo "⚠ 有表没能恢复合并，请手动执行 SYSTEM START MERGES" >&2
    if [[ -e $FLAG ]]; then
        rm -f -- "$FLAG"
        systemctl --user start aml-sync.service || echo "⚠ 没能启动 aml-sync" >&2
    fi
}
if [[ ${1:-} == --finish ]]; then finish; exit 0; fi

# 备份和恢复演练不能同时跑
exec 9>"$B/.lock"
flock -n 9 || die "另一个备份或恢复演练正在跑"

# 上一次被打断的备份可能还在服务器上跑：那就这次跳过，sync 和合并都不动
[[ $(ch "SELECT count() FROM system.backups WHERE status = 'CREATING_BACKUP'") == 0 ]] \
    || die "服务器上还有一个备份没跑完，这次跳过"
# 清掉以前没做完的半成品（没有 counts.tsv 的目录）
for d in "$B"/full-* "$B"/inc-*; do
    [[ -d $d && ! -e $d.counts.tsv ]] || continue
    rm -rf -- "$d"
    echo "   清掉没做完的 $(basename "$d")"
done

now=$(date -u +%Y%m%d-%H%M%S)
latest_full=$(done_backups full | tail -1)
# 定时器有随机延迟，留 6 小时余量，免得「差几分钟满 7 天」又拖一天
if [[ -z $latest_full ]] || (( $(date +%s) - $(epoch "$(stamp "$latest_full")") >= FULL_EVERY_DAYS * 86400 - 6 * 3600 )); then
    name=full-$now; settings=""
else
    name=inc-$now; settings=" SETTINGS base_backup = File('$latest_full')"
fi
qid=aml-backup-$name

# 没做完就退出时：不当场删目录（ClickHouse 里的 BACKUP 一旦开始，KILL QUERY 也停不下来，
# 可能还在往里写），只是不写 counts.tsv，它就不会被当成可用备份；下次运行时再清掉。
on_exit() {
    local rc=$?
    [[ -e "$B/$name.counts.tsv" ]] || echo "✗ $name 没做完，不算可用备份，下次运行时清掉" >&2
    finish
    exit "$rc"
}
trap on_exit EXIT
trap 'exit 143' TERM INT HUP

# sync 正在跑或者正在等自动重启，都先停掉；本来就停着（或已失败）的不去动它
state=$(systemctl --user show -p ActiveState --value aml-sync.service 2>/dev/null || true)
if [[ $state == active || $state == activating || $state == reloading ]]; then
    touch "$FLAG"
    systemctl --user stop aml-sync.service
fi
for t in $(merge_tables); do ch "SYSTEM STOP MERGES $DB.\`$t\`" >/dev/null; done

t0=$(date +%s)
counts=$(ch "SELECT name, total_rows FROM system.tables WHERE database = '$DB' AND total_rows IS NOT NULL ORDER BY name FORMAT TSV")
ch "BACKUP DATABASE $DB TO File('$B/$name')$settings" "query_id=$qid&max_backup_bandwidth=$((BACKUP_MBPS * 1000000))" >/dev/null
printf '%s\n' "$counts" > "$B/$name.counts.tsv"
t1=$(date +%s)
trap - EXIT TERM INT HUP
finish

size=$(du -sh "$B/$name" | cut -f1)
echo "$(date -u '+%F %T') $name 大小 $size 用时 $((t1 - t0)) 秒（sync 停了这么久）" | tee -a "$B/backups.log"

# 只留最近 KEEP_FULL 次做完的全量，以及它们之后的增量；更早的（包括没做完的半成品）删掉
mapfile -t fulls < <(done_backups full)
if (( ${#fulls[@]} > KEEP_FULL )); then
    cutoff=$(stamp "${fulls[${#fulls[@]} - KEEP_FULL]}")
    for d in "$B"/full-* "$B"/inc-*; do
        [[ -e "$d" ]] || continue
        if [[ "$(stamp "$d")" < "$cutoff" ]]; then
            rm -rf -- "$d"
            echo "   删掉旧备份 $(basename "$d")"
        fi
    done
fi
