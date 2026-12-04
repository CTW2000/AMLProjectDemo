package com.amlproject.tron.extract;

/**
 * 一笔交易及其回执的摘要，对应方案附录 D 的 transactions 表。失败的交易只出现在这里，不产生转账。
 *
 * @param blockNumber      块号
 * @param blockTimeMs      出块时间（毫秒）
 * @param txHash           交易哈希
 * @param txIndex          在块中的序号
 * @param contractType     交易类型，如 TransferContract
 * @param ownerAddress     发起方（Base58）；节点没给时为 null
 * @param targetAddress    操作对象（Base58）：转账的收款人、被调用的合约、资源的接收方、被激活的地址；没有时为 null
 * @param success          是否成功
 * @param contractRet      节点给的执行结果，如 SUCCESS、REVERT、OUT_OF_ENERGY
 * @param feeSun           实际烧掉的 TRX 手续费，单位 sun
 * @param energyUsageTotal 消耗的能量
 * @param energyFeeSun     为能量烧掉的 TRX，单位 sun
 * @param netUsage         消耗的带宽
 * @param netFeeSun        为带宽烧掉的 TRX，单位 sun
 * @param rawParams        节点给的原始参数（JSON 文本）。只有「会动钱、但还没解析成转账」的类型才有
 *                         （{@link BlockExtractor#UNPARSED_TYPES_THAT_MOVE_VALUE}，方案 A），其余为 null
 * @param rawReceipt       同样只给这几种类型：回执里它特有的字段（JSON 文本），比如 Bancor 实际换到的数量只在这里；
 *                         回执里没有特有字段时为 null
 * @param memo             交易备注（raw_data.data）的十六进制原文；没有时为 null。失败的交易也有
 */
public record TxSummary(
        long blockNumber,
        long blockTimeMs,
        String txHash,
        int txIndex,
        String contractType,
        String ownerAddress,
        String targetAddress,
        boolean success,
        String contractRet,
        long feeSun,
        long energyUsageTotal,
        long energyFeeSun,
        long netUsage,
        long netFeeSun,
        String rawParams,
        String rawReceipt,
        String memo) {

    /** 没有备注的摘要（测试用）。 */
    public TxSummary(long blockNumber, long blockTimeMs, String txHash, int txIndex, String contractType,
                     String ownerAddress, String targetAddress, boolean success, String contractRet, long feeSun,
                     long energyUsageTotal, long energyFeeSun, long netUsage, long netFeeSun, String rawParams,
                     String rawReceipt) {
        this(blockNumber, blockTimeMs, txHash, txIndex, contractType, ownerAddress, targetAddress, success,
                contractRet, feeSun, energyUsageTotal, energyFeeSun, netUsage, netFeeSun, rawParams, rawReceipt, null);
    }
}
