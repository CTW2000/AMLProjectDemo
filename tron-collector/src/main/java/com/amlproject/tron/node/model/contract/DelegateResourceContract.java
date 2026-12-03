package com.amlproject.tron.node.model.contract;

/**
 * 把自己质押得到的能量或带宽「借」给别的地址用（资源代理）。能量租赁平台大量使用，
 * 对反洗钱有用：可以看出谁在替谁付手续费。
 *
 * @param ownerAddress    出借方
 * @param receiverAddress 借用方
 * @param resource        ENERGY 或 BANDWIDTH
 * @param balance         对应的质押 TRX 数量，单位 sun
 * @param lock            是否锁定（锁定期内不能收回）
 * @param lockPeriod      锁定时长，单位是块（约 3 秒一个）；不锁定时为 0
 */
public record DelegateResourceContract(String ownerAddress, String receiverAddress, String resource,
                                       long balance, boolean lock, long lockPeriod) implements Contract {
    @Override
    public String type() {
        return "DelegateResourceContract";
    }
}
