#!/usr/bin/env bash
# =====================================================================
# 以 aml 身份安装 sync（不用 sudo）。可重复运行。要先跑过 02-install-clickhouse.sh。
#   bash ~/deploy/03-install-sync.sh <JRE 包> <JRE 包的 SHA-256> <tron-collector.jar>
# JRE 包是 Temurin 25 的 Linux x64 JRE（.tar.gz）。服务器连不上 GitHub，所以在 Mac 上下载后拷过来。
#
# 需要这几个环境变量（数据源的实测值，用 coverage 命令在本机节点上测出来）：
#   RECEIPTS_FROM     回执从哪个块开始有
#   INTERNAL_TX_FROM  内部交易从哪个块开始有
#   CANARY_BLOCK      金丝雀块：已知有内部交易、节点上已有的块
#
# 做的事：
#   1. 核对 JRE 包的 SHA-256，解到 ~/jre-25
#   2. 程序放到 ~/tron-collector/tron-collector.jar
#   3. 在 ~/tron-collector/config/local.properties 里写本机节点的地址和上面三个值
#   4. 建表（schema 命令，Flyway 迁移；要在 sync 停着时跑）
#   5. 装成用户级服务 aml-sync，开机自动启动，然后启动
# =====================================================================
set -euo pipefail

JRE_TGZ=${1:?用法: bash 03-install-sync.sh <JRE 包> <SHA-256> <jar>}
JRE_SHA=${2:?缺 JRE 包的 SHA-256}
JAR=${3:?缺 tron-collector.jar}
: "${RECEIPTS_FROM:?缺环境变量 RECEIPTS_FROM}" "${INTERNAL_TX_FROM:?缺环境变量 INTERNAL_TX_FROM}" "${CANARY_BLOCK:?缺环境变量 CANARY_BLOCK}"
APP=$HOME/tron-collector
CONF=$APP/config/local.properties
HERE=$(cd "$(dirname "$0")" && pwd)

die() { echo "✗ $*" >&2; exit 1; }
[[ $(id -un) == aml ]] || die "请以 aml 身份运行"
[[ -s "$CONF" ]] && grep -q '^clickhouse\.password=.' "$CONF" || die "没有 ClickHouse 密码：先跑 02-install-clickhouse.sh"
for v in RECEIPTS_FROM INTERNAL_TX_FROM CANARY_BLOCK; do
    [[ ${!v} =~ ^[0-9]+$ ]] || die "$v 应该是块号（整数）"
done

echo "== 1/5 JRE 25"
echo "$JRE_SHA  $JRE_TGZ" | sha256sum -c - || die "JRE 包的 SHA-256 对不上，没有安装"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
tar -xzf "$JRE_TGZ" -C "$tmp"
top=$(find "$tmp" -mindepth 1 -maxdepth 1 -type d | head -1)
[[ -x "$top/bin/java" ]] || die "包里没找到 bin/java"
rm -rf "$HOME/jre-25.new"
mv "$top" "$HOME/jre-25.new"
rm -rf "$HOME/jre-25"
mv "$HOME/jre-25.new" "$HOME/jre-25"
"$HOME/jre-25/bin/java" -version 2>&1 | head -1

echo "== 2/5 程序"
mkdir -p "$APP"
install -m 644 "$JAR" "$APP/tron-collector.jar.new"
mv -f "$APP/tron-collector.jar.new" "$APP/tron-collector.jar"
ls -l "$APP/tron-collector.jar"

echo "== 3/5 配置（本机节点）"
# 先删掉这几项的旧值，再写新值；密码等其他行不动
keys='node\.http\.full-node-url|node\.http\.solidity-node-url|node\.http\.api-key|node\.history\.receipts-from-block|node\.history\.internal-tx-from-block|sync\.canary\.block'
grep -vE "^($keys)=" "$CONF" > "$CONF.new" || true
cat >> "$CONF.new" <<PROPS
node.http.full-node-url=http://127.0.0.1:8090
node.http.solidity-node-url=http://127.0.0.1:8091
node.http.api-key=
node.history.receipts-from-block=$RECEIPTS_FROM
node.history.internal-tx-from-block=$INTERNAL_TX_FROM
sync.canary.block=$CANARY_BLOCK
PROPS
chmod 600 "$CONF.new"
mv -f "$CONF.new" "$CONF"
grep -E "^($keys)=" "$CONF"

echo "== 4/5 建表"
systemctl --user stop aml-sync.service 2>/dev/null || true
(cd "$APP" && "$HOME/jre-25/bin/java" -jar tron-collector.jar schema)

echo "== 5/5 服务 aml-sync"
mkdir -p "$HOME/.config/systemd/user"
install -m 644 "$HERE/systemd/aml-sync.service" "$HOME/.config/systemd/user/aml-sync.service"
systemctl --user daemon-reload
systemctl --user enable aml-sync.service >/dev/null
systemctl --user reset-failed aml-sync.service 2>/dev/null || true
systemctl --user start aml-sync.service
sleep 20
journalctl --user -u aml-sync -n 20 --no-pager -o cat || true
systemctl --user is-active aml-sync.service
