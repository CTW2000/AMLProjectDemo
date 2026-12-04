#!/usr/bin/env bash
# =====================================================================
# 以 aml 身份安装并启动 ClickHouse（不用 sudo）。可重复运行。
#   bash ~/deploy/02-install-clickhouse.sh
#
# 做的事：
#   1. 从 ClickHouse 官方软件源下载 26.8 LTS 的程序包，核对 SHA-512 后解出程序
#      → ~/clickhouse/bin/clickhouse
#   2. 生成配置 ~/clickhouse/config.xml（模板见 clickhouse/config.xml）
#      数据放 /home/bcds/aml-data/clickhouse，备份放 /home/bcds/aml-data/backups
#   3. 第一次运行时生成随机密码：只把它的 SHA-256 写进 ~/clickhouse/users.xml，
#      明文只写进 ~/tron-collector/config/local.properties（权限 600），不打印。
#   4. 装成 aml 的用户级 systemd 服务 aml-clickhouse，开机自动启动，然后启动它
#   5. 等它能连上，打印版本号
# =====================================================================
set -euo pipefail

CH_VERSION=${CH_VERSION:-26.8.54.12}
CH_URL=${CH_URL:-https://packages.clickhouse.com/tgz/lts}
CH_HOME=$HOME/clickhouse
DATA=/home/bcds/aml-data/clickhouse
BACKUPS=/home/bcds/aml-data/backups
APP_CONF=$HOME/tron-collector/config/local.properties
HERE=$(cd "$(dirname "$0")" && pwd)

die() { echo "✗ $*" >&2; exit 1; }
[[ $(id -un) == aml ]] || die "请以 aml 身份运行"
[[ -d /home/bcds/aml-data && -w /home/bcds/aml-data ]] || die "/home/bcds/aml-data 不存在或不可写：先以 sudo 运行 01-setup-account.sh"
umask 077

echo "== 1/5 程序 ClickHouse $CH_VERSION"
mkdir -p "$CH_HOME/bin"
if [[ -x "$CH_HOME/bin/clickhouse" ]] && "$CH_HOME/bin/clickhouse" server --version 2>/dev/null | grep -qF "$CH_VERSION"; then
    echo "   已装，跳过"
else
    tmp=$(mktemp -d)
    trap 'rm -rf "$tmp"' EXIT
    pkg=clickhouse-common-static-$CH_VERSION-amd64.tgz
    curl -fsS --retry 3 -o "$tmp/$pkg" "$CH_URL/$pkg"
    curl -fsS --retry 3 -o "$tmp/$pkg.sha512" "$CH_URL/$pkg.sha512"
    (cd "$tmp" && sha512sum -c "$pkg.sha512") || die "SHA-512 对不上，没有安装"
    tar -xzf "$tmp/$pkg" -C "$tmp"
    bin=$(find "$tmp" -path '*/usr/bin/clickhouse' -type f | head -1)
    [[ -n "$bin" ]] || die "包里没找到 usr/bin/clickhouse"
    install -m 755 "$bin" "$CH_HOME/bin/clickhouse.new"
    mv -f "$CH_HOME/bin/clickhouse.new" "$CH_HOME/bin/clickhouse"
    echo "   $("$CH_HOME/bin/clickhouse" server --version)"
fi

echo "== 2/5 配置"
mkdir -p "$DATA" "$BACKUPS"
chmod 750 "$DATA" "$BACKUPS"
sed -e "s|@DATA@|$DATA|g" -e "s|@BACKUPS@|$BACKUPS|g" "$HERE/clickhouse/config.xml" > "$CH_HOME/config.xml"
echo "   $CH_HOME/config.xml（数据 $DATA，备份 $BACKUPS）"

echo "== 3/5 密码"
mkdir -p "$(dirname "$APP_CONF")"
touch "$APP_CONF"
chmod 600 "$APP_CONF"
if ! grep -q '^clickhouse\.password=.' "$APP_CONF"; then
    pw=$(head -c 24 /dev/urandom | base64 | tr -d '/+=' | head -c 32)
    printf 'clickhouse.password=%s\n' "$pw" >> "$APP_CONF"
    unset pw
    echo "   已生成，写在 $APP_CONF（不打印）"
else
    echo "   已有，沿用"
fi
hash=$(sed -n 's/^clickhouse\.password=//p' "$APP_CONF" | tail -1 | tr -d '\n' | sha256sum | cut -d' ' -f1)
[[ $hash != e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855 ]] || die "密码是空的"
cat > "$CH_HOME/users.xml" <<XML
<clickhouse>
    <profiles><default/></profiles>
    <users>
        <default>
            <password_sha256_hex>$hash</password_sha256_hex>
            <networks><ip>127.0.0.1</ip><ip>::1</ip></networks>
            <profile>default</profile>
            <quota>default</quota>
        </default>
    </users>
    <quotas><default/></quotas>
</clickhouse>
XML
unset hash

echo "== 4/5 服务 aml-clickhouse"
mkdir -p "$HOME/.config/systemd/user"
umask 022
install -m 644 "$HERE/systemd/aml-clickhouse.service" "$HOME/.config/systemd/user/aml-clickhouse.service"
systemctl --user daemon-reload
systemctl --user enable aml-clickhouse.service >/dev/null
systemctl --user restart aml-clickhouse.service

echo "== 5/5 等它起来"
for _ in $(seq 1 60); do
    if curl -fsS --max-time 2 http://127.0.0.1:8123/ping >/dev/null 2>&1; then break; fi
    sleep 1
done
curl -fsS --max-time 2 http://127.0.0.1:8123/ping >/dev/null 2>&1 || {
    journalctl --user -u aml-clickhouse -n 30 --no-pager || true
    die "60 秒内没起来，日志见 $DATA/log/clickhouse-server.err.log"
}
pw=$(sed -n 's/^clickhouse\.password=//p' "$APP_CONF" | tail -1)
# 密码经标准输入交给 curl（-K -），不出现在命令行参数里
ver=$(printf 'user = "default:%s"\n' "$pw" | curl -fsS --max-time 10 -K - http://127.0.0.1:8123/ --data-binary 'SELECT version()')
unset pw
echo "✓ ClickHouse $ver 在 127.0.0.1:8123 运行，开机自动启动"
