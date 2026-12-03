package com.amlproject.tron.extract;

/** 转账的四种来源，和方案附录 D 里 transfers 表的 transfer_type 一一对应。 */
public enum TransferType {
    /** TRX 转账：TransferContract，或调用合约时附带的 TRX（call_value）。 */
    TRX("trx"),
    /** TRC10 转账：TransferAssetContract，或调用合约时附带的 TRC10（call_token_value）。 */
    TRC10("trc10"),
    /** TRC20 转账：回执事件日志里的 Transfer 事件（USDT 就是这一类）。 */
    TRC20("trc20"),
    /** 内部交易：智能合约在执行中转出的 TRX 或 TRC10。 */
    INTERNAL("internal");

    private final String dbName;

    TransferType(String dbName) {
        this.dbName = dbName;
    }

    /** 写入 ClickHouse 时用的名字。 */
    public String dbName() {
        return dbName;
    }
}
