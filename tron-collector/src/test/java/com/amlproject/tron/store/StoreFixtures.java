package com.amlproject.tron.store;

import com.amlproject.tron.extract.AccountEvent;
import com.amlproject.tron.extract.BlacklistEvent;
import com.amlproject.tron.extract.BlockExtraction;
import com.amlproject.tron.extract.ContractEvent;
import com.amlproject.tron.extract.OtherLog;
import com.amlproject.tron.extract.TokenApproval;
import com.amlproject.tron.extract.BlockExtractor;
import com.amlproject.tron.extract.ExtractionStats;
import com.amlproject.tron.extract.ResourceDelegation;
import com.amlproject.tron.extract.Transfer;
import com.amlproject.tron.extract.TransferType;
import com.amlproject.tron.extract.TxSummary;
import com.amlproject.tron.extract.UnparsedLog;
import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.HistoryCoverage;
import com.amlproject.tron.node.HttpJsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** 写入测试用的数据：真实样例块（阶段 1 的 21 个 + 黑名单 6 个），以及手写的合成块。 */
final class StoreFixtures {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern BLOCK_FILE = Pattern.compile("block-(\\d+)\\.json");

    static final String A = "TYEwQzpP3pL756LJMw99ohEmV4ATDBy3j2";
    static final String B = com.amlproject.tron.address.TronAddress.hexToBase58("4160076f9fa39ed01a0ead2b129835558de4cdc7cc");
    static final String C = "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t";

    private StoreFixtures() {
    }

    /** 全部真实样例块，按块号排序。用和线上一样的流程：解析 JSON → 配对回执 → 抽取。 */
    static List<BlockExtraction> realBlocks() throws Exception {
        List<BlockExtraction> out = new ArrayList<>();
        Path real = dir("/fixtures/real");
        JsonNode source = MAPPER.readTree(real.resolve("source.json").toFile());
        HistoryCoverage zan = new HistoryCoverage(source.path("receipts_from_block").asLong(),
                source.path("internal_tx_from_block").asLong());
        out.addAll(load(real, zan));
        out.addAll(load(dir("/fixtures/usdt-blacklist"), HistoryCoverage.FULL));
        out.sort((x, y) -> Long.compare(x.blockNumber(), y.blockNumber()));
        return out;
    }

    private static List<BlockExtraction> load(Path dir, HistoryCoverage coverage) throws Exception {
        List<BlockExtraction> out = new ArrayList<>();
        List<Path> files;
        try (Stream<Path> s = Files.list(dir)) {
            files = s.filter(p -> BLOCK_FILE.matcher(p.getFileName().toString()).matches()).sorted().toList();
        }
        for (Path f : files) {
            Matcher m = BLOCK_FILE.matcher(f.getFileName().toString());
            m.matches();
            long n = Long.parseLong(m.group(1));
            var block = HttpJsonParser.parseBlock(MAPPER.readTree(f.toFile())).orElseThrow();
            var infos = HttpJsonParser.parseTransactionInfos(MAPPER.readTree(dir.resolve("txinfos-" + n + ".json").toFile()));
            out.add(new BlockExtractor(coverage).extract(BlockWithReceipts.of(block, infos, coverage)));
        }
        return out;
    }

    private static Path dir(String resource) throws Exception {
        return Path.of(StoreFixtures.class.getResource(resource).toURI());
    }

    static String hash(long seed) {
        return String.format("%064x", seed);
    }

    /** 一个合成块：只有转账，每笔转账一笔交易。 */
    static BlockExtraction block(long number, long timeMs, List<Transfer> transfers) {
        return block(number, timeMs, transfers, List.of());
    }

    /** 一个合成块：转账和 USDT 黑名单事件，用到的每个交易序号一笔交易。 */
    static BlockExtraction block(long number, long timeMs, List<Transfer> transfers, List<BlacklistEvent> blacklist) {
        List<TxSummary> txs = new ArrayList<>();
        for (Transfer t : transfers) {
            if (txs.stream().noneMatch(s -> s.txIndex() == t.txIndex())) {
                txs.add(new TxSummary(number, timeMs, t.txHash(), t.txIndex(), "TransferContract", t.fromAddress(),
                        t.toAddress(), true, "SUCCESS", 0, 0, 0, 0, 0, null, null));
            }
        }
        for (BlacklistEvent e : blacklist) {
            if (txs.stream().noneMatch(s -> s.txIndex() == e.txIndex())) {
                txs.add(new TxSummary(number, timeMs, e.txHash(), e.txIndex(), "TriggerSmartContract", A, C, true,
                        "SUCCESS", 0, 0, 0, 0, 0, null, null));
            }
        }
        txs.sort((x, y) -> Integer.compare(x.txIndex(), y.txIndex()));
        return new BlockExtraction(number, hash(number), hash(number - 1), timeMs, txs, transfers, List.of(),
                List.of(), blacklist, List.of(), true, emptyStats());
    }

    /** 一笔 TRC20 转账，交易哈希由块号和交易序号决定（同一笔交易里的几条日志共用一个哈希）。 */
    static Transfer trc20(long block, long timeMs, int txIndex, int logIndex, String token, String from, String to,
                          long amount) {
        return new Transfer(block, timeMs, hash(block * 1000 + txIndex), txIndex, logIndex, TransferType.TRC20, token,
                from, to, BigInteger.valueOf(amount));
    }

    /** 一条「销毁黑名单地址的 USDT」事件。 */
    static BlacklistEvent destroyed(long block, long timeMs, int txIndex, int logIndex, String address, long amount) {
        return new BlacklistEvent(block, timeMs, hash(block * 1000 + txIndex), txIndex, logIndex,
                BlacklistEvent.Kind.DESTROYED, address, BigInteger.valueOf(amount));
    }

    static Transfer trx(long block, long timeMs, int txIndex, String from, String to, BigInteger amount) {
        return new Transfer(block, timeMs, hash(block * 1000 + txIndex), txIndex, -1, TransferType.TRX, "TRX", from, to,
                amount);
    }

    /** 每张表至少一行的合成块：改权限、代理、没解析的日志、存了原始参数的交易都有。 */
    static BlockExtraction everyTable(long number, long timeMs) {
        String tx0 = hash(number * 1000);
        String tx1 = hash(number * 1000 + 1);
        String tx2 = hash(number * 1000 + 2);
        List<TxSummary> txs = List.of(
                new TxSummary(number, timeMs, tx0, 0, "AccountPermissionUpdateContract", A, null, true, "SUCCESS",
                        100_000_000, 0, 0, 300, 0, null, null, "3d3a6f3aff"),
                new TxSummary(number, timeMs, tx1, 1, "DelegateResourceContract", A, B, true, "SUCCESS", 0, 0, 0, 280,
                        0, null, null),
                new TxSummary(number, timeMs, tx2, 2, "ExchangeTransactionContract", B, null, true, null, 0, 0, 0, 0, 0,
                        "{\"exchange_id\":7}", "{\"exchange_received_amount\":12345}"));
        return new BlockExtraction(number, hash(number), hash(number - 1), timeMs, txs,
                List.of(new Transfer(number, timeMs, tx2, 2, 3, TransferType.TRC20, C, A, B, BigInteger.TWO.pow(200))),
                List.of(new ResourceDelegation(number, timeMs, tx1, 1, true, A, B, "ENERGY", 5_000_000, true, 100)),
                List.of(new AccountEvent(number, timeMs, tx0, 0, AccountEvent.Kind.PERMISSION_UPDATE, A, A, List.of(B),
                        List.of(B, A), "{\"owner\":{}}")),
                List.of(new BlacklistEvent(number, timeMs, tx2, 2, 5,
                        BlacklistEvent.Kind.DESTROYED, B, BigInteger.valueOf(19_481_470_513L))),
                List.of(new UnparsedLog(number, timeMs, tx2, 2, 4, UnparsedLog.Reason.TRANSFER_4_TOPICS, C,
                        List.of("ddf252ad", "00", "01", "07"), ""),
                        new UnparsedLog(number, timeMs, tx2, 2, 6, UnparsedLog.Reason.APPROVAL_4_TOPICS, C,
                                List.of("8c5be1e5", "00", "01", "07"), "")),
                List.of(new TokenApproval(number, timeMs, tx2, 2, 1, C, A, B, BigInteger.TWO.pow(256).subtract(BigInteger.ONE))),
                List.of(new ContractEvent(number, timeMs, tx2, 2, 7, C, "OFTSent",
                        "85496b760a4b7f8d66384b9df21b381f5d1b1e79f229a47aaf4c232edc2fe59a",
                        List.of("85496b760a4b7f8d66384b9df21b381f5d1b1e79f229a47aaf4c232edc2fe59a", "ab"), "0123")),
                List.of(new OtherLog(number, timeMs, 2, 8, C,
                        "1ab700d4ced0c005b164c0f789fd09fcbb0156d4c2041b8a3bfbcd961cd15600")),
                true, emptyStats());
    }

    static ExtractionStats emptyStats() {
        return new ExtractionStats(Map.of(), 0, 0, 0, Map.of(), Map.of());
    }
}
