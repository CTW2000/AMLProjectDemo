package com.amlproject.tron.node;

import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.Transaction;
import com.amlproject.tron.node.model.TransactionInfo;
import com.amlproject.tron.node.model.TransactionInfo.CallValue;
import com.amlproject.tron.node.model.TransactionInfo.InternalTransaction;
import com.amlproject.tron.node.model.TransactionInfo.Log;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 把 java-tron HTTP 接口返回的 JSON 转成我们自己的数据模型。
 *
 * <p>注意一个 protobuf 的习惯：值等于默认值（0、空串、false）的字段在 JSON 里会被省略。
 * 例如创世块（0 号块）的 JSON 里没有 number 字段，手续费为 0 的回执里没有 fee 字段。
 * 所以这里读数字一律用「缺省按 0 处理」。
 */
final class HttpJsonParser {

    private HttpJsonParser() {
    }

    /** 解析一个区块；节点对不存在的块返回 {}，此时得到 empty。 */
    static Optional<Block> parseBlock(JsonNode node) {
        if (node == null || !node.isObject() || !node.has("block_header")) {
            return Optional.empty();
        }
        JsonNode raw = node.path("block_header").path("raw_data");
        List<Transaction> txs = new ArrayList<>();
        JsonNode txArray = node.path("transactions");
        for (int i = 0; i < txArray.size(); i++) {
            txs.add(parseTransaction(txArray.get(i), i));
        }
        return Optional.of(new Block(
                raw.path("number").asLong(0),
                text(node, "blockID"),
                text(raw, "parentHash"),
                raw.path("timestamp").asLong(0),
                text(raw, "witness_address"),
                txs));
    }

    /** 解析 getblockbylimitnext 的返回：{"block": [...]}。 */
    static List<Block> parseBlockList(JsonNode node) {
        List<Block> blocks = new ArrayList<>();
        for (JsonNode b : node.path("block")) {
            parseBlock(b).ifPresent(blocks::add);
        }
        return blocks;
    }

    static Transaction parseTransaction(JsonNode tx, int index) {
        JsonNode contract = tx.path("raw_data").path("contract").path(0);
        JsonNode ret = tx.path("ret").path(0);
        JsonNode parameter = contract.path("parameter").path("value");
        return new Transaction(
                text(tx, "txID"),
                index,
                text(contract, "type"),
                text(ret, "contractRet"),
                parameter.isMissingNode() ? null : parameter);
    }

    /**
     * 解析 gettransactioninfobyblocknum 的返回：一个数组。没有回执时节点返回 [] 或 {}。
     *
     * <p>注意：空列表既可能是「空块」，也可能是「这台节点上还没有这个块」（服务商后端有多台节点，高度略有差异）。
     * 光看回执区分不了，所以要和块里的交易数对账，见 {@link BlockWithReceipts}。
     * 其他形状（例如 {"code":"SERVER_BUSY"}）一律当错误，不能当成「没有数据」静默吞掉。
     */
    static List<TransactionInfo> parseTransactionInfos(JsonNode node) {
        List<TransactionInfo> list = new ArrayList<>();
        if (node != null && node.isObject() && node.isEmpty()) {
            return list;
        }
        if (node == null || !node.isArray()) {
            throw new NodeException("回执接口返回了意外的格式: "
                    + HttpTronNodeClient.snippet(String.valueOf(node)));
        }
        for (JsonNode info : node) {
            list.add(parseTransactionInfo(info));
        }
        return list;
    }

    static TransactionInfo parseTransactionInfo(JsonNode info) {
        List<Log> logs = new ArrayList<>();
        for (JsonNode log : info.path("log")) {
            List<String> topics = new ArrayList<>();
            for (JsonNode t : log.path("topics")) {
                topics.add(t.asText());
            }
            logs.add(new Log(text(log, "address"), topics, log.path("data").asText("")));
        }

        List<InternalTransaction> internals = new ArrayList<>();
        for (JsonNode it : info.path("internal_transactions")) {
            List<CallValue> values = new ArrayList<>();
            for (JsonNode cv : it.path("callValueInfo")) {
                values.add(new CallValue(cv.path("callValue").asLong(0), text(cv, "tokenId")));
            }
            internals.add(new InternalTransaction(
                    text(it, "hash"),
                    text(it, "caller_address"),
                    text(it, "transferTo_address"),
                    values,
                    text(it, "note"),
                    it.path("rejected").asBoolean(false)));
        }

        return new TransactionInfo(
                text(info, "id"),
                info.path("blockNumber").asLong(0),
                info.path("blockTimeStamp").asLong(0),
                info.path("fee").asLong(0),
                "FAILED".equals(text(info, "result")),
                text(info.path("receipt"), "result"),
                text(info, "contract_address"),
                logs,
                internals);
    }

    /** 读文本字段；字段不存在时返回 null（而不是 Jackson 默认的空串），便于区分「没有」和「空」。 */
    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return (v == null || v.isNull()) ? null : v.asText();
    }
}
