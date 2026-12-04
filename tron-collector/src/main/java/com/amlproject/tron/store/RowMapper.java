package com.amlproject.tron.store;

import com.amlproject.tron.extract.AccountEvent;
import com.amlproject.tron.extract.BlacklistEvent;
import com.amlproject.tron.extract.BlockExtraction;
import com.amlproject.tron.extract.BlockExtractor;
import com.amlproject.tron.extract.ContractEvent;
import com.amlproject.tron.extract.OtherLog;
import com.amlproject.tron.extract.ResourceDelegation;
import com.amlproject.tron.extract.TokenApproval;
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
            "resource_delegations", "account_events", "usdt_blacklist_events", "unparsed_logs", "token_approvals",
            "contract_events", "other_logs");

    /** 写入程序直接写的明细表，按这个顺序写；blocks 最后写。 */
    static final List<String> INSERT_ORDER = List.of("transactions", "transfers", "resource_delegations",
            "account_events", "usdt_blacklist_events", "unparsed_logs", "token_approvals", "contract_events",
            "other_logs");

    /**
     * 程序直接写的每张表的排序键（列名，顺序同迁移脚本 V1__init.sql 的 ORDER BY）。写入前按它查重；
     * 连库测试拿它和 system.tables.sorting_key 逐表比对，改了表的排序键忘了改这里会变红。
     * address_transfers 不在这里：它由物化视图从 transfers 生成，键是 transfers 的键加地址和方向。
     */
    static final Map<String, List<String>> SORT_KEYS = Map.ofEntries(
            Map.entry("blocks", List.of("block_number")),
            Map.entry("transactions", List.of("block_number", "tx_index")),
            Map.entry("transfers", List.of("block_number", "tx_index", "transfer_type", "log_index")),
            Map.entry("resource_delegations", List.of("receiver_address", "block_number", "tx_index", "seq")),
            Map.entry("account_events", List.of("address", "block_number", "tx_index", "event_type")),
            Map.entry("usdt_blacklist_events", List.of("address", "block_number", "tx_index", "log_index")),
            Map.entry("unparsed_logs", List.of("block_number", "tx_index", "log_index")),
            Map.entry("token_approvals", List.of("owner", "token", "block_number", "tx_index", "log_index")),
            Map.entry("contract_events", List.of("topic0", "contract", "block_number", "tx_index", "log_index")),
            Map.entry("other_logs", List.of("topic0", "contract", "block_number", "tx_index", "log_index")));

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
        for (BlockExtraction b : batch) {
            long n = b.blockNumber();
            long time = seconds(b.blockTimeMs(), n);
            for (TxSummary t : b.transactions()) {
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
                        .put("raw_params", t.rawParams())
                        .put("raw_receipt", t.rawReceipt())
                        .put("memo", t.memo()));
            }
            for (Transfer t : b.transfers()) {
                detail.get("transfers").add(locate(n, time, t.txHash(), t.txIndex())
                        .put("log_index", t.logIndex())
                        .put("transfer_type", t.type().dbName())
                        .put("token", t.token())
                        .put("from_address", t.fromAddress())
                        .put("to_address", t.toAddress())
                        .put("amount_raw", t.amountRaw().toString()));
            }
            for (ResourceDelegation d : b.delegations()) {
                detail.get("resource_delegations").add(locate(n, time, d.txHash(), d.txIndex())
                        .put("action", d.delegate() ? "delegate" : "undelegate")
                        .put("owner_address", d.ownerAddress())
                        .put("receiver_address", d.receiverAddress())
                        .put("resource", d.resource())
                        .put("balance_sun", d.balanceSun())
                        .put("lock", d.lock())
                        .put("lock_period", d.lockPeriod())
                        .put("seq", d.seq())
                        .put("via_contract", d.viaContract())
                        .put("stake_version", d.stakeVersion()));
            }
            for (AccountEvent e : b.accountEvents()) {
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
                detail.get("usdt_blacklist_events").add(locate(n, time, e.txHash(), e.txIndex())
                        .put("log_index", e.logIndex())
                        .put("event_type", e.kind().dbName())
                        .put("address", e.address())
                        .put("amount_raw", e.amountRaw().toString()));
            }
            for (UnparsedLog l : b.unparsedLogs()) {
                ObjectNode row = locate(n, time, l.txHash(), l.txIndex())
                        .put("log_index", l.logIndex())
                        .put("reason", l.reason().dbName())
                        .put("contract", l.contract());
                row.set("topics", strings(l.topics()));
                row.put("data", l.data());
                detail.get("unparsed_logs").add(row);
            }
            for (TokenApproval a : b.approvals()) {
                detail.get("token_approvals").add(locate(n, time, a.txHash(), a.txIndex())
                        .put("log_index", a.logIndex())
                        .put("token", a.token())
                        .put("owner", a.owner())
                        .put("spender", a.spender())
                        .put("amount_raw", a.amountRaw().toString()));
            }
            for (ContractEvent e : b.contractEvents()) {
                ObjectNode row = locate(n, time, e.txHash(), e.txIndex())
                        .put("log_index", e.logIndex())
                        .put("contract", e.contract())
                        .put("event", e.event())
                        .put("topic0", hash(e.topic0(), "事件 topic0", n));
                row.set("topics", strings(e.topics()));
                row.put("data", e.data());
                detail.get("contract_events").add(row);
            }
            for (OtherLog l : b.otherLogs()) {
                if (l.txIndex() < 0 || l.logIndex() < 0) {
                    throw new IllegalStateException("块 " + n + " 日志目录的序号是负数");
                }
                if (!l.topic0().isEmpty()) {
                    hash(l.topic0(), "事件 topic0", n);
                }
                // 不存交易哈希：按块号和交易序号能在 transactions 里查到，十亿行能省几十 GB
                detail.get("other_logs").add(F.objectNode()
                        .put("block_number", n)
                        .put("block_time", time)
                        .put("tx_index", l.txIndex())
                        .put("log_index", l.logIndex())
                        .put("contract", l.contract())
                        .put("topic0", l.topic0()));
            }
            blocks.add(F.objectNode()
                    .put("block_number", n)
                    .put("block_hash", hash(b.blockHash(), "块哈希", n))
                    .put("parent_hash", hash(b.parentHash(), "父块哈希", n))
                    .put("block_time", time)
                    .put("tx_count", b.transactions().size())
                    .put("transfer_count", b.transfers().size())
                    .put("internal_tx_recorded", b.internalTxRecorded())
                    .put("source", source)
                    .put("extractor_version", BlockExtractor.VERSION));
        }
        requireUniqueSortKeys("blocks", blocks); // 先查块：同一个块出现两次时，报这个比报它的交易重复更直接
        for (Map.Entry<String, List<ObjectNode>> e : detail.entrySet()) {
            requireUniqueSortKeys(e.getKey(), e.getValue());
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
    /** DateTime 是 32 位无符号秒数，超出会被 JSON 悄悄回绕。 */
    private static final long MAX_SECONDS = (1L << 32) - 1;

    /**
     * 出块时间（毫秒）→ 秒。时间决定分区，清残留也按它筛：块号大于 0 却没有时间（节点漏给时间戳会解析成 0），
     * 这份数据会落进 1970 年的分区，以后同一个块按正确时间重写时清不掉它。所以拦下，整批失败。
     */
    private static long seconds(long ms, long block) {
        if (ms < 0 || (ms == 0 && block > 0)) {
            throw new IllegalStateException("块 " + block + " 出块时间不对: " + ms + "（节点没给时间戳？）");
        }
        if (ms / 1000 > MAX_SECONDS) {
            throw new IllegalStateException("块 " + block + " 出块时间超出范围: " + ms);
        }
        return ms / 1000;
    }

    private static String hash(String h, String what, long block) {
        if (h == null || !HASH.matcher(h).matches()) {
            throw new IllegalStateException("块 " + block + " 的" + what + "不是 64 位小写十六进制: " + h);
        }
        return h;
    }

    /** 按 {@link #SORT_KEYS} 从真正要写的行里取键：查的就是数据库会拿来合并的那几列，不是另抄一份。 */
    private static void requireUniqueSortKeys(String table, List<ObjectNode> rows) {
        List<String> columns = SORT_KEYS.get(table);
        if (columns == null) {
            throw new IllegalStateException("表 " + table + " 没有登记排序键（RowMapper.SORT_KEYS）");
        }
        Set<List<String>> seen = new HashSet<>();
        for (ObjectNode row : rows) {
            List<String> key = new ArrayList<>(columns.size());
            for (String c : columns) {
                if (!row.has(c)) {
                    throw new IllegalStateException("表 " + table + " 的行里没有排序键列 " + c);
                }
                key.add(row.get(c).asText());
            }
            if (!seen.add(key)) {
                throw new IllegalStateException("块 " + row.get("block_number").asLong() + " 在表 " + table
                        + " 里有两行的排序键相同（" + String.join(", ", columns) + " = " + String.join(", ", key)
                        + "），写进去会被当成同一行、悄悄少一行。这是解析层的问题，宁可整块失败");
            }
        }
    }

    private static ArrayNode strings(List<String> values) {
        ArrayNode a = F.arrayNode();
        values.forEach(a::add);
        return a;
    }
}
