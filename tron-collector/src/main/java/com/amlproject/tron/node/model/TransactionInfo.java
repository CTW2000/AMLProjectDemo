package com.amlproject.tron.node.model;

import java.util.List;

/**
 * 交易回执：节点执行交易后生成的结果。USDT 等 TRC20 转账的收款人和金额要从这里的事件日志读。
 *
 * @param txId                 交易哈希，和 {@link Transaction#txId()} 对应
 * @param blockNumber          所在块号
 * @param blockTimestampMs     所在块时间（毫秒）
 * @param feeSun               实际花费的 TRX 手续费，单位 sun（1 TRX = 1,000,000 sun）
 * @param failed               交易是否失败（回执 result = FAILED）
 * @param receiptResult        智能合约执行结果，如 SUCCESS、REVERT；普通转账一般为 null
 * @param contractAddress      被调用的合约地址（41 开头十六进制），非合约调用时为 null
 * @param logs                 事件日志，TRC20 Transfer 事件就在这里
 * @param internalTransactions 内部交易：合约执行中的调用和资金移动，按 note 区分。节点没开启 vm.saveInternalTx 时永远为空，
 *                             所以空列表不一定代表「没有内部转账」，见 {@link com.amlproject.tron.node.HistoryCoverage}
 * @param resources            这笔交易消耗的能量和带宽
 * @param extraFieldsJson      回执里各类交易特有的字段（JSON 对象文本），比如 Bancor 实际换到的数量
 *                             exchange_received_amount、领奖励的 withdraw_amount；没有时为 null。
 *                             上面已经单独解析的通用字段（手续费、资源、日志、内部交易等）不在里面
 */
public record TransactionInfo(
        String txId,
        long blockNumber,
        long blockTimestampMs,
        long feeSun,
        boolean failed,
        String receiptResult,
        String contractAddress,
        List<Log> logs,
        List<InternalTransaction> internalTransactions,
        Resources resources,
        String extraFieldsJson) {

    public TransactionInfo {
        logs = List.copyOf(logs);
        internalTransactions = List.copyOf(internalTransactions);
        resources = resources == null ? Resources.NONE : resources;
    }

    /** 没有特有字段时用。 */
    public TransactionInfo(String txId, long blockNumber, long blockTimestampMs, long feeSun, boolean failed,
                           String receiptResult, String contractAddress, List<Log> logs,
                           List<InternalTransaction> internalTransactions, Resources resources) {
        this(txId, blockNumber, blockTimestampMs, feeSun, failed, receiptResult, contractAddress, logs,
                internalTransactions, resources, null);
    }

    /** 不关心资源消耗时用（测试里常用）。 */
    public TransactionInfo(String txId, long blockNumber, long blockTimestampMs, long feeSun, boolean failed,
                           String receiptResult, String contractAddress, List<Log> logs,
                           List<InternalTransaction> internalTransactions) {
        this(txId, blockNumber, blockTimestampMs, feeSun, failed, receiptResult, contractAddress, logs,
                internalTransactions, Resources.NONE);
    }

    /**
     * 资源消耗。TRON 的手续费不是固定的：调用合约要消耗「能量」，每笔交易要消耗「带宽」。
     * 用自己质押或别人代理来的资源就不花 TRX；不够时烧 TRX 抵扣，烧掉的部分就是下面的 fee。
     *
     * @param energyUsageTotal 一共消耗的能量（含合约开发者承担的部分）
     * @param energyFeeSun     为能量烧掉的 TRX，单位 sun
     * @param netUsage         用自己（或代理来）的带宽数量
     * @param netFeeSun        为带宽烧掉的 TRX，单位 sun
     */
    public record Resources(long energyUsageTotal, long energyFeeSun, long netUsage, long netFeeSun) {
        public static final Resources NONE = new Resources(0, 0, 0, 0);
    }

    /**
     * 一条事件日志。
     *
     * @param address 发出事件的合约地址：20 字节十六进制，<b>不带</b> 41 前缀
     * @param topics  topics[0] 是事件签名的哈希；其余是带 indexed 标记的参数
     * @param data    其余参数，十六进制
     */
    public record Log(String address, List<String> topics, String data) {
        public Log {
            topics = List.copyOf(topics);
        }
    }

    /**
     * 一笔内部交易。
     *
     * @param hash              内部交易哈希
     * @param callerAddress     发起方（41 开头十六进制）
     * @param transferToAddress 接收方（41 开头十六进制）
     * @param callValues        转移的金额，每项是一种币（tokenId 为 null 表示 TRX，单位 sun）
     * @param note              这条记录是什么操作（已从十六进制解码）：call、create、suicide 是真正的转账；
     *                          节点开启 vm.saveFeaturedInternalTx 后还会出现 delegateResourceOfEnergy、freezeBalanceV2ForEnergy
     *                          等资源操作，它们的金额是质押或代理的数量，不是转账。可能为 null
     * @param rejected          是否被回滚
     */
    public record InternalTransaction(
            String hash,
            String callerAddress,
            String transferToAddress,
            List<CallValue> callValues,
            String note,
            boolean rejected) {
        public InternalTransaction {
            callValues = List.copyOf(callValues);
        }
    }

    /** 内部交易里转移的一种币和金额。 */
    public record CallValue(long amount, String tokenId) {
    }
}
