package com.amlproject.tron.store;

import com.amlproject.tron.extract.AccountEvent;
import com.amlproject.tron.extract.BlacklistEvent;
import com.amlproject.tron.extract.BlockExtraction;
import com.amlproject.tron.extract.ResourceDelegation;
import com.amlproject.tron.extract.Transfer;
import com.amlproject.tron.extract.TxSummary;
import com.amlproject.tron.extract.UnparsedLog;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 把解析结果变成要写进各张表的行（JSON 对象，字段名 = 列名）。纯函数，不连数据库，可以单独测试。
 *
 * <p>这里做两件「宁可整块失败也不写错数据」的检查：
 * <ul>
 *   <li><b>哈希必须是 64 位小写十六进制。</b>FixedString(64) 遇到短了的值会悄悄补 \0，大小写不一致以后按哈希查会查不到。</li>
 *   <li><b>每张表里排序键不能重复。</b>ReplacingMergeTree 把排序键相同的行当成同一行，同一条 INSERT 里就只留一条
 *       （实测见阶段 2 文档）。所以解析层万一产出两条键相同的记录，写进去就会悄悄少一条；这里先拦下来报错。</li>
 * </ul>
 */
final class RowMapper {

    /** 一个块的所有明细都在这些表里（address_transfers 由物化视图从 transfers 生成）。清理残留时逐张删。 */
    static final List<String> DETAIL_TABLES = List.of("transactions", "transfers", "address_transfers",
            "resource_delegations", "account_events", "usdt_blacklist_events", "unparsed_logs");

    /** 写入程序直接写的明细表，按这个顺序写；blocks 最后写。 */
    static final List<String> INSERT_ORDER = List.of("transactions", "transfers", "resource_delegations",
            "account_events", "usdt_blacklist_events", "unparsed_logs");

    private static final JsonNodeFactory F = JsonNodeFactory.instance;
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");

    private RowMapper() {
    }

    /**
     * @param detail 表名 → 行，按 {@link #INSERT_ORDER}
     * @param blocks blocks 表的行（提交标记）
     */
    record Rows(Map<String, List<ObjectNode>> detail, List<ObjectNode> blocks) {
        int detailRowCount() {
            return detail.values().stream().mapToInt(List::size).sum();
        }
    }

    static Rows map(List<BlockExtraction> batch, String source) {
        Map<String, List<ObjectNode>> detail = new LinkedHashMap<>();
        for (String t : INSERT_ORDER) {
            detail.put(t, new ArrayList<>());
        }
        List<ObjectNode> blocks = new ArrayList<>();
        Map<String, Set<String>> keys = new LinkedHashMap<>();
        for (BlockExtraction b : batch) {
            long n = b.blockNumber();
            long time = seconds(b.blockTimeMs(), n);
            unique(keys, "blocks", n + "", n);
            for (TxSummary t : b.transactions()) {
                unique(keys, "transactions", t.txIndex() + "", n);
                detail.get("transactions").add(locate(n, time, t.txHash(), t.txIndex())
                        .put("contract_type", t.contractType())
                        .put("owner_address", t.ownerAddress())
                        .put("target_address", t.targetAddress())
                        .put("success", t.success())
                        .put("contract_ret", t.contractRet())
                        .put("fee_sun", t.feeSun())
                        .put("energy_usage_total", t.energyUsageTotal())
                        .put("energy_fee_sun", t.energyFeeSun())
                        .put("net_usage", t.netUsage())
                        .put("net_fee_sun", t.netFeeSun())
                        .put("raw_params", t.rawParams()));
            }
            for (Transfer t : b.transfers()) {
                unique(keys, "transfers", t.txIndex() + "/" + t.type() + "/" + t.logIndex(), n);
                detail.get("transfers").add(locate(n, time, t.txHash(), t.txIndex())
                        .put("log_index", t.logIndex())
                        .put("transfer_type", t.type().dbName())
                        .put("token", t.token())
                        .put("from_address", t.fromAddress())
                        .put("to_address", t.toAddress())
                        .put("amount_raw", t.amountRaw().toString()));
            }
            for (ResourceDelegation d : b.delegations()) {
                unique(keys, "resource_delegations", d.receiverAddress() + "/" + d.txIndex(), n);
                detail.get("resource_delegations").add(locate(n, time, d.txHash(), d.txIndex())
                        .put("action", d.delegate() ? "delegate" : "undelegate")
                        .put("owner_address", d.ownerAddress())
                        .put("receiver_address", d.receiverAddress())
                        .put("resource", d.resource())
                        .put("balance_sun", d.balanceSun())
                        .put("lock", d.lock())
                        .put("lock_period", d.lockPeriod()));
            }
            for (AccountEvent e : b.accountEvents()) {
                unique(keys, "account_events", e.address() + "/" + e.txIndex() + "/" + e.kind(), n);
                ObjectNode row = locate(n, time, e.txHash(), e.txIndex())
                        .put("event_type", e.kind().dbName())
                        .put("address", e.address())
                        .put("actor", e.actor());
                row.set("owner_keys", strings(e.ownerKeys()));
                row.set("active_keys", strings(e.activeKeys()));
                row.put("permissions_json", e.permissionsJson());
                detail.get("account_events").add(row);
            }
            for (BlacklistEvent e : b.blacklistEvents()) {
                unique(keys, "usdt_blacklist_events", e.address() + "/" + e.txIndex() + "/" + e.logIndex(), n);
                detail.get("usdt_blacklist_events").add(locate(n, time, e.txHash(), e.txIndex())
                        .put("log_index", e.logIndex())
                        .put("event_type", e.kind().dbName())
                        .put("address", e.address())
                        .put("amount_raw", e.amountRaw().toString()));
            }
            for (UnparsedLog l : b.unparsedLogs()) {
                unique(keys, "unparsed_logs", l.txIndex() + "/" + l.logIndex(), n);
                ObjectNode row = locate(n, time, l.txHash(), l.txIndex())
                        .put("log_index", l.logIndex())
                        .put("reason", l.reason().dbName())
                        .put("contract", l.contract());
                row.set("topics", strings(l.topics()));
                row.put("data", l.data());
                detail.get("unparsed_logs").add(row);
            }
            blocks.add(F.objectNode()
                    .put("block_number", n)
                    .put("block_hash", hash(b.blockHash(), "块哈希", n))
                    .put("parent_hash", hash(b.parentHash(), "父块哈希", n))
                    .put("block_time", time)
                    .put("tx_count", b.transactions().size())
                    .put("transfer_count", b.transfers().size())
                    .put("internal_tx_recorded", b.internalTxRecorded())
                    .put("source", source));
        }
        return new Rows(detail, blocks);
    }

    /** 每张明细表都有的 4 列：块号、出块时间、交易哈希、交易序号。 */
    private static ObjectNode locate(long block, long time, String txHash, int txIndex) {
        if (txIndex < 0) {
            throw new IllegalStateException("块 " + block + " 交易序号是负数: " + txIndex);
        }
        return F.objectNode()
                .put("block_number", block)
                .put("block_time", time)
                .put("tx_hash", hash(txHash, "交易哈希", block))
                .put("tx_index", txIndex);
    }

    /** 出块时间毫秒 → 秒（Unix 时间戳）。按数字写进 DateTime('UTC') 列，和服务器时区无关。 */
    private static long seconds(long ms, long block) {
        if (ms < 0) {
            throw new IllegalStateException("块 " + block + " 出块时间是负数: " + ms);
        }
        return ms / 1000;
    }

    private static String hash(String h, String what, long block) {
        if (h == null || !HASH.matcher(h).matches()) {
            throw new IllegalStateException("块 " + block + " 的" + what + "不是 64 位小写十六进制: " + h);
        }
        return h;
    }

    private static void unique(Map<String, Set<String>> keys, String table, String key, long block) {
        if (!keys.computeIfAbsent(table, k -> new HashSet<>()).add(block + "/" + key)) {
            throw new IllegalStateException("块 " + block + " 在表 " + table + " 里有两行的排序键相同（" + key
                    + "），写进去会被当成同一行、悄悄少一行。这是解析层的问题，宁可整块失败");
        }
    }

    private static ArrayNode strings(List<String> values) {
        ArrayNode a = F.arrayNode();
        values.forEach(a::add);
        return a;
    }
}
