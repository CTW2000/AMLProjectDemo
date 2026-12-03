package com.amlproject.tron.extract;

import java.util.List;

/**
 * 一次账户激活或权限变更，对应 account_events 表的一行。只记成功的交易。
 *
 * <p>激活只记显式的 AccountCreateContract。第一次收到 TRX、TRC10 时链也会顺带激活地址，那种激活不单独记：
 * 节点数据里没有「这笔转账激活了谁」的字段，靠手续费去猜不可靠；需要时从转账表取每个地址的第一笔 TRX/TRC10 转入。
 *
 * @param blockNumber     块号
 * @param blockTimeMs     出块时间（毫秒）
 * @param txHash          交易哈希
 * @param txIndex         交易在块中的序号
 * @param kind            激活还是改权限
 * @param address         被激活的地址 / 被改权限的地址（Base58）
 * @param actor           激活者 / 改权限交易的发起方（Base58）。改权限时就是 address 本身
 * @param ownerKeys       改权限后 owner 权限的签名地址（Base58）；激活时为空
 * @param activeKeys      改权限后所有 active 权限的签名地址，去重（Base58）；激活时为空
 * @param permissionsJson 改权限时节点给的原始参数（含门槛、权重、可做的操作）；激活时为 null
 */
public record AccountEvent(
        long blockNumber,
        long blockTimeMs,
        String txHash,
        int txIndex,
        Kind kind,
        String address,
        String actor,
        List<String> ownerKeys,
        List<String> activeKeys,
        String permissionsJson) {

    public AccountEvent {
        ownerKeys = List.copyOf(ownerKeys);
        activeKeys = List.copyOf(activeKeys);
    }

    public enum Kind {
        CREATE("create"),
        PERMISSION_UPDATE("permission_update");

        private final String dbName;

        Kind(String dbName) {
            this.dbName = dbName;
        }

        public String dbName() {
            return dbName;
        }
    }
}
