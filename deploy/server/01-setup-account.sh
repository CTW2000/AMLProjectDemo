#!/usr/bin/env bash
# =====================================================================
# 一次性准备（要 root）：给 AML 数据层建独立账号 aml。
#
# 在服务器上以 bcds 运行，会问 bcds 的 sudo 密码，只由你本人输入：
#   sudo bash ~/aml-setup/01-setup-account.sh ~/aml-setup/mac.pub
# 参数是你 Mac 的公钥文件（~/.ssh/id_ed25519.pub 的副本，公钥不是机密）。
#
# 只做下面 6 件事。不碰 TRON 节点、不碰鲸链、不开端口、不改防火墙和 SSH 设置，
# 也不装 Java（JDK 25 之后以 aml 身份放在 /home/aml 里，系统默认的 java 仍是 Java 8）：
#   1. 用 apt 装 acl（一个设置文件权限的小工具，第 4 步要用）。
#   2. 建账号 aml：家目录 /home/aml（系统卷，放程序和配置）。不设密码，只能用密钥登录。
#   3. 建数据目录 /home/bcds/aml-data（12 TB 的数据卷），只有 aml 能读写。
#   4. 让 aml 能「穿过」/home/bcds 进到自己的数据目录。只给穿过权限：
#      aml 列不出、也读不了 bcds 的任何文件。
#   5. 打开 aml 的 linger：服务器重启后 aml 的服务自动起来，不需要有人登录。
#   6. 把你 Mac 的公钥加给 aml。之后装 ClickHouse、启停服务、备份都以 aml 身份做，不用 sudo。
#
# 可以重复运行：已经做过的步骤会跳过。
#
# 想全部撤销时（以 root 运行；会删掉 aml 的所有数据）：
#   loginctl disable-linger aml; pkill -u aml; userdel -r aml
#   rm -rf /home/bcds/aml-data; setfacl -x u:aml /home/bcds
#   apt-get remove acl
# =====================================================================
set -euo pipefail

PUBKEY_FILE=${1:-}
DATA_DIR=/home/bcds/aml-data

die() { echo "✗ $*" >&2; exit 1; }

[[ $EUID -eq 0 ]] || die "要用 sudo 运行：sudo bash $0 <公钥文件>"
[[ -n "$PUBKEY_FILE" && -r "$PUBKEY_FILE" ]] || die "用法：sudo bash $0 <公钥文件>"
[[ $(grep -c . "$PUBKEY_FILE") -eq 1 ]] || die "公钥文件应该只有一行"
grep -qE '^(ssh-ed25519|ecdsa-sha2-nistp[0-9]+|ssh-rsa) [A-Za-z0-9+/=]+( .*)?$' "$PUBKEY_FILE" \
    || die "这不像一个 SSH 公钥（应以 ssh-ed25519 开头）。注意不要给私钥。"
[[ -d /home/bcds ]] || die "没有 /home/bcds"

echo "== 1/6 装 acl"
if command -v setfacl >/dev/null; then
    echo "   已有，跳过"
else
    apt-get -o DPkg::Lock::Timeout=600 update -q
    DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=600 install -y -q --no-install-recommends acl
fi

echo "== 2/6 账号 aml"
if id aml >/dev/null 2>&1; then
    echo "   已存在，跳过"
else
    useradd --create-home --home-dir /home/aml --shell /bin/bash --comment "AML data layer" aml
    echo "   已建（没有密码，只能用密钥登录）"
fi

echo "== 3/6 数据目录 $DATA_DIR"
install -d -o aml -g aml -m 750 "$DATA_DIR"
ls -ld "$DATA_DIR"

echo "== 4/6 让 aml 只能穿过 /home/bcds"
setfacl -m u:aml:--x /home/bcds
getfacl -p /home/bcds 2>/dev/null | grep -E '^user:aml:'

echo "== 5/6 开机自动启动 aml 的服务（linger）"
loginctl enable-linger aml
loginctl show-user aml -p Linger

echo "== 6/6 加公钥"
install -d -o aml -g aml -m 700 /home/aml/.ssh
touch /home/aml/.ssh/authorized_keys
chown aml:aml /home/aml/.ssh/authorized_keys
chmod 600 /home/aml/.ssh/authorized_keys
key=$(head -1 "$PUBKEY_FILE")
if grep -qxF "$key" /home/aml/.ssh/authorized_keys; then
    echo "   已有这把公钥，跳过"
else
    printf '%s\n' "$key" >> /home/aml/.ssh/authorized_keys
    echo "   已加：$(ssh-keygen -lf "$PUBKEY_FILE" 2>/dev/null || echo "${key:0:30}…")"
fi

echo
echo "✓ 完成。从 Mac 上验证：ssh -o BatchMode=yes aml@$(hostname -I | awk '{print $1}') 'whoami'"
