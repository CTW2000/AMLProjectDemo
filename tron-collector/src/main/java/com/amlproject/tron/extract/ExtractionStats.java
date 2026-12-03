package com.amlproject.tron.extract;

import java.util.Map;

/**
 * 解析一个块时的统计，用来发现「没解析到的东西」，而不是悄悄丢掉。
 *
 * @param transfersByType        各类转账的条数
 * @param failedTransactions     失败交易数（只记摘要，不产生转账）
 * @param nonFungibleTransferLogs 带 4 个 topic 的 Transfer 事件数。一般是 TRC721（NFT）的转账（第 3 个参数是 NFT 编号，不是金额），
 *                               暂不入转账表。只看 topic 个数是推断：把金额也标成 indexed 的同质化代币也会落在这里，要抽查
 * @param malformedTransferLogs  长得像 Transfer 事件、但格式不对解析不了的日志数。正常应为 0，不为 0 要人工看
 * @param unparsedContractTypes  还没单独解析的交易类型 → 笔数（见 OtherContract）
 * @param nonTransferInternalTx  不是转账的内部操作（质押、代理、投票等）→ 条数，见 BlockExtractor.NON_TRANSFER_NOTE_PREFIXES
 */
public record ExtractionStats(
        Map<TransferType, Integer> transfersByType,
        int failedTransactions,
        int nonFungibleTransferLogs,
        int malformedTransferLogs,
        Map<String, Integer> unparsedContractTypes,
        Map<String, Integer> nonTransferInternalTx) {

    public ExtractionStats {
        transfersByType = Map.copyOf(transfersByType);
        unparsedContractTypes = Map.copyOf(unparsedContractTypes);
        nonTransferInternalTx = Map.copyOf(nonTransferInternalTx);
    }
}
