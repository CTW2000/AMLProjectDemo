package com.amlproject.tron.extract;

/** 几个需要特别对待的代币。只放一份，免得各处各写一遍、改的时候漏掉。 */
public final class KnownTokens {

    private KnownTokens() {
    }

    /** USDT-TRC20 合约地址（Base58）。只有这个合约发出的 Transfer 事件才是真 USDT。 */
    public static final String USDT = "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t";
    /** 同一个地址在事件日志里的写法：20 字节十六进制，不带 41 前缀。 */
    public static final String USDT_LOG_HEX = "a614f803b6fd780986a42c78ec9c7f77e6ded13c";
    public static final int USDT_DECIMALS = 6;
}
