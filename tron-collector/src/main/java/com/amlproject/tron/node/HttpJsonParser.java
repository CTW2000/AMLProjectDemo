package com.amlproject.tron.node;

import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.Transaction;
import com.amlproject.tron.node.model.TransactionInfo;
import com.amlproject.tron.node.model.TransactionInfo.CallValue;
import com.amlproject.tron.node.model.TransactionInfo.InternalTransaction;
import com.amlproject.tron.node.model.TransactionInfo.Log;
import com.amlproject.tron.node.model.contract.AccountCreateContract;
import com.amlproject.tron.node.model.contract.AccountPermissionUpdateContract;
import com.amlproject.tron.node.model.contract.Contract;
import com.amlproject.tron.node.model.contract.CreateSmartContract;
import com.amlproject.tron.node.model.contract.DelegateResourceContract;
import com.amlproject.tron.node.model.contract.FreezeBalanceV2Contract;
import com.amlproject.tron.node.model.contract.OtherContract;
import com.amlproject.tron.node.model.contract.TransferAssetContract;
import com.amlproject.tron.node.model.contract.TransferContract;
import com.amlproject.tron.node.model.contract.TriggerSmartContract;
import com.amlproject.tron.node.model.contract.UnDelegateResourceContract;
import com.amlproject.tron.node.model.contract.FreezeBalanceContract;
import com.amlproject.tron.node.model.contract.UnfreezeBalanceContract;
import com.amlproject.tron.node.model.contract.UnfreezeBalanceV2Contract;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.Optional;

/**
 * 把 java-tron HTTP 接口返回的 JSON 转成我们自己的数据模型。
 *
 * <p>注意一个 protobuf 的习惯：值等于默认值（0、空串、false）的字段在 JSON 里会被省略。
 * 例如创世块（0 号块）的 JSON 里没有 number 字段，手续费为 0 的回执里没有 fee 字段。
 * 所以这里读数字一律用「缺省按 0 处理」。
 */
public final class HttpJsonParser {

    private HttpJsonParser() {
    }

    /** getnowblock、getblockbynum 的正常返回：一个块，或 {}（节点上没有这个块）。 */
    public static boolean isBlockOrEmpty(JsonNode node) {
        return node != null && node.isObject() && (node.isEmpty() || node.has("block_header"));
    }

    /** getblockbylimitnext 的正常返回：{"block": [...]}，或 {}（这一段一个块都没有）。 */
    public static boolean isBlockListOrEmpty(JsonNode node) {
        return node != null && node.isObject() && (node.isEmpty() || node.path("block").isArray());
    }

    /** gettransactioninfobyblocknum 的正常返回：数组，或 {}（没有回执）。 */
    public static boolean isTransactionInfoListOrEmpty(JsonNode node) {
        return node != null && (node.isArray() || (node.isObject() && node.isEmpty()));
    }

    /**
     * 解析一个区块；节点对不存在的块返回 {}，此时得到 empty。
     * 只有 {} 算「没有这个块」，其他看不懂的形状一律报错，不能当成「块还没到」去等（和回执用同一个规矩）。
     */
    public static Optional<Block> parseBlock(JsonNode node) {
        if (!isBlockOrEmpty(node)) {
            throw new NodeException("区块接口返回了意外的格式: " + shapeOf(node));
        }
        if (node.isEmpty()) {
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
        String type = text(contract, "type");
        return new Transaction(
                text(tx, "txID"),
                index,
                text(ret, "contractRet"),
                parseContract(type == null ? "UNKNOWN" : type, contract.path("parameter").path("value")),
                memo(text(tx.path("raw_data"), "data")));
    }

    /**
     * 交易备注 raw_data.data：HTTP 接口（visible=false）把字节字段写成十六进制。统一成小写、去掉 0x；空串当作没有。
     * 不是十六进制就报错：那说明节点换了编码方式（例如 visible=true 时有的字段会变成文本），按十六进制存会存错。
     */
    static String memo(String raw) {
        if (raw == null) {
            return null;
        }
        String hex = raw.startsWith("0x") || raw.startsWith("0X") ? raw.substring(2) : raw;
        if (hex.isEmpty()) {
            return null;
        }
        if ((hex.length() & 1) != 0 || !hex.chars().allMatch(c -> Character.digit(c, 16) >= 0)) {
            throw new NodeException("交易备注 raw_data.data 不是十六进制（长度 " + hex.length() + "）");
        }
        return hex.toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * 按交易类型解析参数。字段名来自 java-tron 的 protobuf 定义（core/contract/*.proto）。
     * 再提醒一次：值为默认值的字段会被省略，所以 amount 缺失就是 0，resource 缺失就是 BANDWIDTH（枚举的第 0 个值）。
     */
    static Contract parseContract(String type, JsonNode v) {
        String owner = text(v, "owner_address");
        return switch (type) {
            case "TransferContract" -> new TransferContract(owner, text(v, "to_address"), v.path("amount").asLong(0));
            case "TransferAssetContract" -> new TransferAssetContract(owner, text(v, "to_address"),
                    decodeAssetName(text(v, "asset_name")), v.path("amount").asLong(0));
            case "TriggerSmartContract" -> new TriggerSmartContract(owner, text(v, "contract_address"),
                    text(v, "data"), v.path("call_value").asLong(0), v.path("call_token_value").asLong(0),
                    v.path("token_id").asLong(0));
            case "CreateSmartContract" -> new CreateSmartContract(owner,
                    v.path("new_contract").path("call_value").asLong(0), v.path("call_token_value").asLong(0),
                    v.path("token_id").asLong(0));
            case "DelegateResourceContract" -> new DelegateResourceContract(owner, text(v, "receiver_address"),
                    resource(v), v.path("balance").asLong(0), v.path("lock").asBoolean(false),
                    v.path("lock_period").asLong(0));
            case "UnDelegateResourceContract" -> new UnDelegateResourceContract(owner, text(v, "receiver_address"),
                    resource(v), v.path("balance").asLong(0));
            case "AccountCreateContract" -> new AccountCreateContract(owner, text(v, "account_address"));
            case "FreezeBalanceV2Contract" -> new FreezeBalanceV2Contract(owner, v.path("frozen_balance").asLong(0),
                    resource(v));
            case "UnfreezeBalanceV2Contract" -> new UnfreezeBalanceV2Contract(owner,
                    v.path("unfreeze_balance").asLong(0), resource(v));
            case "FreezeBalanceContract" -> new FreezeBalanceContract(owner, v.path("frozen_balance").asLong(0),
                    v.path("frozen_duration").asLong(0), resource(v), text(v, "receiver_address"));
            case "UnfreezeBalanceContract" -> new UnfreezeBalanceContract(owner, resource(v),
                    text(v, "receiver_address"));
            case "AccountPermissionUpdateContract" -> new AccountPermissionUpdateContract(owner,
                    v.has("owner") ? permission(v.get("owner")) : null, permissions(v.path("actives")), v.toString());
            default -> new OtherContract(type, owner, v.isMissingNode() ? null : v.toString());
        };
    }

    /** 一组权限：{"permission_name","threshold","keys":[{"address","weight"}]}；缺省的数字按 0。 */
    private static AccountPermissionUpdateContract.Permission permission(JsonNode p) {
        List<AccountPermissionUpdateContract.Key> keys = new ArrayList<>();
        for (JsonNode k : p.path("keys")) {
            keys.add(new AccountPermissionUpdateContract.Key(text(k, "address"), k.path("weight").asLong(0)));
        }
        return new AccountPermissionUpdateContract.Permission(text(p, "permission_name"),
                p.path("threshold").asLong(0), keys);
    }

    private static List<AccountPermissionUpdateContract.Permission> permissions(JsonNode array) {
        List<AccountPermissionUpdateContract.Permission> list = new ArrayList<>();
        for (JsonNode p : array) {
            list.add(permission(p));
        }
        return list;
    }

    private static String resource(JsonNode v) {
        String r = text(v, "resource");
        return r == null ? "BANDWIDTH" : r;
    }

    /**
     * TRC10 的 asset_name 在 JSON 里是十六进制编码的字节，内容是代币 ID 的字符串。
     * 例如 "31303032303030" 解码后是 "1002000"。解不开（不是合法十六进制）时原样返回，交给上层统计异常。
     */
    static String decodeAssetName(String hex) {
        return decodeHexText(hex);
    }

    /** 十六进制编码的 UTF-8 文本解码；不是合法十六进制时原样返回。 */
    static String decodeHexText(String hex) {
        if (hex == null) {
            return null;
        }
        try {
            return new String(java.util.HexFormat.of().parseHex(hex), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return hex;
        }
    }

    /** 一个 JSON 值的形状，例如「对象，字段 [error, path, status, timestamp]」，不含任何值。 */
    static String shapeOf(JsonNode node) {
        if (node == null || node.isMissingNode()) {
            return "空";
        }
        if (!node.isObject()) {
            return node.getNodeType().name();
        }
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(n -> names.add(n.length() <= 40 ? n : n.substring(0, 40) + "…"));
        Collections.sort(names);
        return "对象，字段 " + (names.size() <= 10 ? names : names.subList(0, 10) + " 等 " + names.size() + " 个");
    }

    /**
     * 解析 gettransactioninfobyblocknum 的返回：一个数组。没有回执时节点返回 [] 或 {}。
     *
     * <p>注意：空列表既可能是「空块」，也可能是「这台节点上还没有这个块」（服务商后端有多台节点，高度略有差异）。
     * 光看回执区分不了，所以要和块里的交易数对账，见 {@link BlockWithReceipts}。
     * 其他形状（例如 {"code":"SERVER_BUSY"}）一律当错误，不能当成「没有数据」静默吞掉。
     */
    public static List<TransactionInfo> parseTransactionInfos(JsonNode node) {
        List<TransactionInfo> list = new ArrayList<>();
        if (!isTransactionInfoListOrEmpty(node)) {
            // 只说形状（类型和字段名），不带内容：内容来自服务商，可能回显了带 Key 的请求地址
            throw new NodeException("回执接口返回了意外的格式: " + shapeOf(node));
        }
        if (node.isObject()) {
            return list; // {}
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
                    decodeHexText(text(it, "note")), // "63616c6c" → "call"
                    it.path("rejected").asBoolean(false)));
        }

        JsonNode receipt = info.path("receipt");
        return new TransactionInfo(
                text(info, "id"),
                info.path("blockNumber").asLong(0),
                info.path("blockTimeStamp").asLong(0),
                info.path("fee").asLong(0),
                "FAILED".equals(text(info, "result")),
                text(receipt, "result"),
                text(info, "contract_address"),
                logs,
                internals,
                new TransactionInfo.Resources(
                        receipt.path("energy_usage_total").asLong(0),
                        receipt.path("energy_fee").asLong(0),
                        receipt.path("net_usage").asLong(0),
                        receipt.path("net_fee").asLong(0)),
                extraFields(info));
    }

    /** 回执里的通用字段：上面已经单独解析，或者没有分析用途。其余字段都算「这类交易特有的」，原样保留。 */
    private static final Set<String> COMMON_RECEIPT_FIELDS = Set.of("id", "fee", "blockNumber", "blockTimeStamp",
            "contractResult", "contract_address", "receipt", "log", "result", "resMessage", "internal_transactions",
            "packingFee");

    /** 回执里各类交易特有的字段，原样拼成一个 JSON 对象；没有时为 null。不用列字段名，新类型的字段也不会漏。 */
    private static String extraFields(JsonNode info) {
        if (!info.isObject()) {
            return null;
        }
        com.fasterxml.jackson.databind.node.ObjectNode extra = null;
        for (var it = info.fields(); it.hasNext(); ) {
            var e = it.next();
            if (!COMMON_RECEIPT_FIELDS.contains(e.getKey())) {
                if (extra == null) {
                    extra = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
                }
                extra.set(e.getKey(), e.getValue());
            }
        }
        return extra == null ? null : extra.toString();
    }

    /** 读文本字段；字段不存在时返回 null（而不是 Jackson 默认的空串），便于区分「没有」和「空」。 */
    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return (v == null || v.isNull()) ? null : v.asText();
    }
}
