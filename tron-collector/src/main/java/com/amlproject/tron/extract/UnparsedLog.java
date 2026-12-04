package com.amlproject.tron.extract;

import java.util.List;

/**
 * 看起来重要、但没能解析成结构化数据的事件日志，原样保存，对应 unparsed_logs 表的一行。不丢、不猜，以后能重新解析。
 *
 * @param blockNumber 块号
 * @param blockTimeMs 出块时间（毫秒）
 * @param txHash      交易哈希
 * @param txIndex     交易在块中的序号
 * @param logIndex    日志在回执里的序号
 * @param reason      为什么没解析
 * @param contract    发出日志的合约（Base58）；地址不合法时是节点给的原文（不以 T 开头）；节点没给时为 null
 * @param topics      原样的 topics
 * @param data        原样的 data（十六进制）
 */
public record UnparsedLog(
        long blockNumber,
        long blockTimeMs,
        String txHash,
        int txIndex,
        int logIndex,
        Reason reason,
        String contract,
        List<String> topics,
        String data) {

    public UnparsedLog {
        topics = List.copyOf(topics);
    }

    public enum Reason {
        /**
         * Transfer 事件带 4 个 topic：一般是 TRC721（NFT），第 3 个参数是 NFT 编号；
         * 但把金额也标成 indexed 的同质化代币长得一样，只看日志分不出来，所以原样存，以后按合约判断。
         */
        TRANSFER_4_TOPICS("transfer_4_topics"),
        /** 签名是 Transfer，但参数个数或长度不对。正常应为 0。 */
        TRANSFER_MALFORMED("transfer_malformed"),
        /** 真 USDT 合约发出的黑名单事件，但格式和已知的不一样（合约升级过？）。正常应为 0。 */
        BLACKLIST_MALFORMED("blacklist_malformed"),
        /** 真 USDT 合约发出的其他事件（增发、销毁、暂停等，授权 Approval 除外）。增发不一定发 Transfer，对账要用。 */
        USDT_OTHER("usdt_other"),
        /** Approval 事件带 4 个 topic：一般是 TRC721（NFT）的授权，第 3 个参数是 NFT 编号，不是额度。 */
        APPROVAL_4_TOPICS("approval_4_topics"),
        /** 签名是 Approval，但参数个数或长度不对、地址不合法。 */
        APPROVAL_MALFORMED("approval_malformed");

        private final String dbName;

        Reason(String dbName) {
            this.dbName = dbName;
        }

        public String dbName() {
            return dbName;
        }
    }
}
