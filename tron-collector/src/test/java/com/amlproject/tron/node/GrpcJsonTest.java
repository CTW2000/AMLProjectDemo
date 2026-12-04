package com.amlproject.tron.node;

import com.amlproject.tron.node.model.Transaction;
import com.amlproject.tron.node.model.TransactionInfo;
import com.amlproject.tron.node.model.contract.AccountPermissionUpdateContract;
import com.amlproject.tron.node.model.contract.OtherContract;
import com.amlproject.tron.node.model.contract.TransferContract;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.UnknownFieldSet;
import org.junit.jupiter.api.Test;
import org.tron.api.GrpcAPI.BlockExtention;
import org.tron.api.GrpcAPI.TransactionExtention;
import org.tron.api.GrpcAPI.TransactionInfoList;
import org.tron.protos.Protocol;
import org.tron.protos.Protocol.BlockHeader;
import org.tron.protos.Protocol.Key;
import org.tron.protos.Protocol.Permission;
import org.tron.protos.Protocol.Transaction.Contract.ContractType;
import org.tron.protos.contract.AccountContract;
import org.tron.protos.contract.BalanceContract;
import org.tron.protos.contract.VoteAssetContractOuterClass;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * gRPC 的 protobuf → 节点 HTTP 接口的 JSON。期望值按 java-tron 4.8.2.4 的 JsonFormat / Util.printTransactionToJSON
 * 的规矩手写（字段按编号、默认值不打印、bytes 十六进制、枚举名字）。真节点上的逐字比对用 compare-sources 命令做，
 * 这里管那些随机抽块不一定碰得到的情况。
 */
class GrpcJsonTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final HexFormat HEX = HexFormat.of();
    private static final ByteString OWNER = bytes("41aa00000000000000000000000000000000000001");
    private static final ByteString TO = bytes("41bb00000000000000000000000000000000000002");
    private static final ByteString TXID = bytes("11".repeat(32));

    private static ByteString bytes(String hex) {
        return ByteString.copyFrom(HEX.parseHex(hex));
    }

    private static Protocol.Transaction tx(ContractType type, com.google.protobuf.Message param, int permissionId) {
        return tx(type, Any.pack(param), permissionId);
    }

    private static Protocol.Transaction tx(ContractType type, Any param, int permissionId) {
        return Protocol.Transaction.newBuilder()
                .setRawData(Protocol.Transaction.raw.newBuilder()
                        .setRefBlockBytes(bytes("abcd"))
                        .setRefBlockHash(bytes("0102030405060708"))
                        .setExpiration(1_764_000_000_000L)
                        .addContract(Protocol.Transaction.Contract.newBuilder()
                                .setType(type).setParameter(param).setPermissionId(permissionId))
                        .setTimestamp(1_763_999_990_000L))
                .addSignature(bytes("ee".repeat(65)))
                .addRet(Protocol.Transaction.Result.newBuilder()
                        .setContractRet(Protocol.Transaction.Result.contractResult.SUCCESS))
                .build();
    }

    private static JsonNode json(String text) throws IOException {
        return M.readTree(text);
    }

    @Test
    void transferLooksExactlyLikeTheHttpJson() throws IOException {
        Protocol.Transaction t = tx(ContractType.TransferContract, BalanceContract.TransferContract.newBuilder()
                .setOwnerAddress(OWNER).setToAddress(TO).setAmount(1_000_000).build(), 0);
        ObjectNode o = GrpcJson.transaction(t, TXID);
        String rawHex = HEX.formatHex(t.getRawData().toByteArray());
        // 字段按编号：raw_data(1)、signature(2)、ret(5)；raw_data 里 contract(11) 在原位被换成解开的合约；末尾加 raw_data_hex、txID
        String expected = """
                {"raw_data":{"ref_block_bytes":"abcd","ref_block_hash":"0102030405060708","expiration":1764000000000,
                 "contract":[{"parameter":{"value":{"owner_address":"41aa00000000000000000000000000000000000001",
                   "to_address":"41bb00000000000000000000000000000000000002","amount":1000000},
                   "type_url":"type.googleapis.com/protocol.TransferContract"},"type":"TransferContract"}],
                 "timestamp":1763999990000},
                 "signature":["%s"],"ret":[{"contractRet":"SUCCESS"}],"raw_data_hex":"%s","txID":"%s"}
                """.formatted("ee".repeat(65), rawHex, "11".repeat(32));
        assertEquals(json(expected), o, "树（含数字节点的类型）要和 Jackson 读同样的 JSON 文本得到的一样");
        assertEquals(json(expected).toString(), o.toString(), "文本也一样（字段顺序）");

        Transaction parsed = HttpJsonParser.parseTransaction(o, 7);
        assertEquals(new Transaction("11".repeat(32), 7, "SUCCESS", new TransferContract(
                "41aa00000000000000000000000000000000000001", "41bb00000000000000000000000000000000000002",
                1_000_000)), parsed);
    }

    @Test
    void defaultValuesAreNotPrintedEvenWhenTheyAreOnTheWire() throws IOException {
        // 钱包可以把 amount=0 显式写进字节里；节点解析后 amount 没有「出现」，JsonFormat 不打印。我们必须一样，
        // 否则原样入库的参数 JSON 文本会多一个 "amount":0
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(buf);
        out.writeBytes(1, OWNER);
        out.writeBytes(2, TO);
        out.writeInt64(3, 0);
        out.flush();
        Any param = Any.newBuilder().setTypeUrl("type.googleapis.com/protocol.TransferContract")
                .setValue(ByteString.copyFrom(buf.toByteArray())).build();
        ObjectNode o = GrpcJson.transaction(tx(ContractType.TransferContract, param, 0), TXID);
        JsonNode value = o.at("/raw_data/contract/0/parameter/value");
        assertFalse(value.has("amount"), value.toString());
        assertEquals(2, value.size());
    }

    @Test
    void permissionIdOnlyWhenAboveZero() {
        var p = BalanceContract.TransferContract.newBuilder().setOwnerAddress(OWNER).setToAddress(TO).build();
        assertFalse(GrpcJson.transaction(tx(ContractType.TransferContract, p, 0), TXID)
                .at("/raw_data/contract/0").has("Permission_id"));
        JsonNode c = GrpcJson.transaction(tx(ContractType.TransferContract, p, 2), TXID).at("/raw_data/contract/0");
        // 节点是 put("type")、再 put("Permission_id")：在 type 后面
        List<String> names = new java.util.ArrayList<>();
        c.fieldNames().forEachRemaining(names::add);
        assertEquals(List.of("parameter", "type", "Permission_id"), names);
        assertEquals(2, c.get("Permission_id").intValue());
    }

    @Test
    void typesWithoutAClassOnTheNodeHaveNoValue() {
        // VoteAssetContract 有消息但节点上没有执行器（TransactionFactory 里没登记）：HTTP 只打 type_url
        var vote = VoteAssetContractOuterClass.VoteAssetContract.newBuilder().setOwnerAddress(OWNER).build();
        JsonNode p = GrpcJson.transaction(tx(ContractType.VoteAssetContract, vote, 0), TXID)
                .at("/raw_data/contract/0/parameter");
        assertFalse(p.has("value"));
        assertEquals("type.googleapis.com/protocol.VoteAssetContract", p.get("type_url").asText());
        Transaction parsed = HttpJsonParser.parseTransaction(
                GrpcJson.transaction(tx(ContractType.VoteAssetContract, vote, 0), TXID), 0);
        assertEquals(new OtherContract("VoteAssetContract", null, null), parsed.contract());
    }

    @Test
    void unknownContractTypeNumberFailsLoudly() {
        // 节点自己不认识的类型上不了链（没有执行器）；我们不认识，说明节点比 src/main/protobuf 新。
        // 新节点的 HTTP 会打印类型名和参数，我们打成 UNRECOGNIZED 就悄悄少了一段数据，所以报错
        Protocol.Transaction t = Protocol.Transaction.newBuilder()
                .setRawData(Protocol.Transaction.raw.newBuilder()
                        .addContract(Protocol.Transaction.Contract.newBuilder().setTypeValue(99)
                                .setParameter(Any.pack(BalanceContract.TransferContract.getDefaultInstance()))))
                .build();
        NodeException e = org.junit.jupiter.api.Assertions.assertThrows(NodeException.class,
                () -> GrpcJson.transaction(t, TXID));
        assertTrue(e.getMessage().contains("99"), e.getMessage());
    }

    @Test
    void stringsStopAtUFFFFLikeTheNodesEscapeText() {
        // 节点 JsonFormat.escapeText 用 StringCharacterIterator 遍历，U+FFFF 正好是它的结束标记：
        // HTTP 里这个字符和后面的全都没了（节点源码注释说对 proto string 字段故意保留这个行为）。
        // 权限名任何人都能写，进 account_events.permissions_json
        Permission owner = Permission.newBuilder().setType(Permission.PermissionType.Owner)
                .setPermissionName("own\uFFFFer").setThreshold(1)
                .addKeys(Key.newBuilder().setAddress(OWNER).setWeight(1)).build();
        var update = AccountContract.AccountPermissionUpdateContract.newBuilder()
                .setOwnerAddress(OWNER).setOwner(owner).build();
        JsonNode v = GrpcJson.transaction(tx(ContractType.AccountPermissionUpdateContract, update, 0), TXID)
                .at("/raw_data/contract/0/parameter/value");
        assertEquals("own", v.at("/owner/permission_name").asText());
    }

    @Test
    void contractWhoseParameterDoesNotMatchItsTypeIsDropped() {
        // 节点 Any.unpack 失败时整条合约不打印（catch 后只记 debug 日志）
        var wrong = AccountContract.AccountCreateContract.newBuilder().setOwnerAddress(OWNER).build();
        JsonNode raw = GrpcJson.transaction(tx(ContractType.TransferContract, wrong, 0), TXID).get("raw_data");
        assertEquals(0, raw.get("contract").size());
        Transaction parsed = HttpJsonParser.parseTransaction(GrpcJson.transaction(
                tx(ContractType.TransferContract, wrong, 0), TXID), 0);
        assertEquals("UNKNOWN", parsed.contractType());
    }

    @Test
    void permissionUpdateRawParameterKeepsTheNodesFieldOrder() {
        Permission owner = Permission.newBuilder().setType(Permission.PermissionType.Owner)
                .setPermissionName("owner").setThreshold(2)
                .addKeys(Key.newBuilder().setAddress(OWNER).setWeight(1))
                .addKeys(Key.newBuilder().setAddress(TO).setWeight(1)).build();
        Permission active = Permission.newBuilder().setType(Permission.PermissionType.Active).setId(2)
                .setPermissionName("active").setThreshold(1).setOperations(bytes("7fff1fc0033e"))
                .addKeys(Key.newBuilder().setAddress(TO).setWeight(1)).build();
        var c = AccountContract.AccountPermissionUpdateContract.newBuilder().setOwnerAddress(OWNER)
                .setOwner(owner).addActives(active).build();
        Transaction parsed = HttpJsonParser.parseTransaction(
                GrpcJson.transaction(tx(ContractType.AccountPermissionUpdateContract, c, 0), TXID), 0);
        AccountPermissionUpdateContract p = assertInstanceOf(AccountPermissionUpdateContract.class, parsed.contract());
        // type=Owner 是枚举的 0 号，不打印；Active 打印。原样入库的就是这段文本
        assertEquals("{\"owner_address\":\"41aa00000000000000000000000000000000000001\","
                + "\"owner\":{\"permission_name\":\"owner\",\"threshold\":2,\"keys\":["
                + "{\"address\":\"41aa00000000000000000000000000000000000001\",\"weight\":1},"
                + "{\"address\":\"41bb00000000000000000000000000000000000002\",\"weight\":1}]},"
                + "\"actives\":[{\"type\":\"Active\",\"id\":2,\"permission_name\":\"active\",\"threshold\":1,"
                + "\"operations\":\"7fff1fc0033e\",\"keys\":["
                + "{\"address\":\"41bb00000000000000000000000000000000000002\",\"weight\":1}]}]}", p.rawParameter());
        assertEquals(2, p.owner().keys().size());
        assertEquals("active", p.actives().get(0).name());
    }

    @Test
    void receiptsWithLogsInternalTxsAndMapsLookLikeTheHttpJson() throws IOException {
        Protocol.TransactionInfo info = Protocol.TransactionInfo.newBuilder()
                .setId(TXID)
                .setFee(345_000)
                .setBlockNumber(88_000_000)
                .setBlockTimeStamp(1_764_000_000_000L)
                .addContractResult(ByteString.EMPTY)
                .setContractAddress(bytes("41cc00000000000000000000000000000000000003"))
                .setReceipt(Protocol.ResourceReceipt.newBuilder().setEnergyUsageTotal(130_285)
                        .setResult(Protocol.Transaction.Result.contractResult.SUCCESS))
                .addLog(Protocol.TransactionInfo.Log.newBuilder()
                        .setAddress(bytes("a614f803b6fd780986a42c78ec9c7f77e6ded13c"))
                        .addTopics(bytes("dd".repeat(32))).setData(bytes("00".repeat(31) + "01")))
                .addInternalTransactions(Protocol.InternalTransaction.newBuilder()
                        .setHash(bytes("22".repeat(32))).setCallerAddress(OWNER).setTransferToAddress(TO)
                        .addCallValueInfo(Protocol.InternalTransaction.CallValueInfo.newBuilder().setCallValue(5))
                        .setNote(ByteString.copyFromUtf8("call")))
                .putCancelUnfreezeV2Amount("ENERGY", 7)
                .build();
        JsonNode a = GrpcJson.transactionInfos(TransactionInfoList.newBuilder().addTransactionInfo(info).build());
        String expected = """
                [{"id":"%s","fee":345000,"blockNumber":88000000,"blockTimeStamp":1764000000000,
                  "contractResult":[""],"contract_address":"41cc00000000000000000000000000000000000003",
                  "receipt":{"energy_usage_total":130285,"result":"SUCCESS"},
                  "log":[{"address":"a614f803b6fd780986a42c78ec9c7f77e6ded13c","topics":["%s"],"data":"%s"}],
                  "internal_transactions":[{"hash":"%s","caller_address":"41aa00000000000000000000000000000000000001",
                    "transferTo_address":"41bb00000000000000000000000000000000000002",
                    "callValueInfo":[{"callValue":5}],"note":"63616c6c"}],
                  "cancel_unfreezeV2_amount":[{"key":"ENERGY","value":7}]}]
                """.formatted("11".repeat(32), "dd".repeat(32), "00".repeat(31) + "01", "22".repeat(32));
        assertEquals(json(expected), a);
        assertEquals(json(expected).toString(), a.toString());

        TransactionInfo parsed = HttpJsonParser.parseTransactionInfos(a).get(0);
        assertEquals("call", parsed.internalTransactions().get(0).note());
        assertEquals(130_285, parsed.resources().energyUsageTotal());
        assertFalse(parsed.failed());
        assertEquals("{\"cancel_unfreezeV2_amount\":[{\"key\":\"ENERGY\",\"value\":7}]}", parsed.extraFieldsJson());
    }

    @Test
    void memoAndEveryLogFieldComeThroughForTheSecondLayer() throws IOException {
        // 第二层要存的：交易备注 raw_data.data、每条 log 的 address / 全部 topics / data（Approval 等非 Transfer 事件也要）。
        // 节点不带 visible 时 bytes 一律十六进制；data(10) 按编号排在 contract(11) 前面
        Protocol.Transaction base = tx(ContractType.TransferContract, BalanceContract.TransferContract.newBuilder()
                .setOwnerAddress(OWNER).setToAddress(TO).setAmount(1).build(), 0);
        Protocol.Transaction t = base.toBuilder().setRawData(base.getRawData().toBuilder()
                .setData(ByteString.copyFromUtf8("备注 memo"))).build();
        ObjectNode o = GrpcJson.transaction(t, TXID);
        List<String> names = new java.util.ArrayList<>();
        o.get("raw_data").fieldNames().forEachRemaining(names::add);
        assertEquals(List.of("ref_block_bytes", "ref_block_hash", "expiration", "data", "contract", "timestamp"), names);
        String memoHex = HEX.formatHex("备注 memo".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(memoHex, o.at("/raw_data/data").asText());
        assertEquals(memoHex, HttpJsonParser.parseTransaction(o, 0).memo(), "解析版本 2 的 memo：小写十六进制");
        assertNull(HttpJsonParser.parseTransaction(GrpcJson.transaction(base, TXID), 0).memo(), "没有备注给 null");

        String approval = "8c5be1e5ebec7d5bd14f71427b1e84f3dd0314c0f7b2291e5b200ac8c7c3b925";
        Protocol.TransactionInfo info = Protocol.TransactionInfo.newBuilder().setId(TXID).setBlockNumber(9)
                .addLog(Protocol.TransactionInfo.Log.newBuilder()
                        .setAddress(bytes("a614f803b6fd780986a42c78ec9c7f77e6ded13c"))
                        .addTopics(bytes(approval)).addTopics(bytes("00".repeat(12) + "aa".repeat(20)))
                        .addTopics(bytes("00".repeat(12) + "bb".repeat(20)))
                        .setData(bytes("ff".repeat(32))))
                // 匿名事件：没有 topics；data 为空：不打印
                .addLog(Protocol.TransactionInfo.Log.newBuilder().setAddress(bytes("cc".repeat(20))))
                .build();
        JsonNode a = GrpcJson.transactionInfos(TransactionInfoList.newBuilder().addTransactionInfo(info).build());
        String expected = """
                [{"id":"%s","blockNumber":9,"log":[
                  {"address":"a614f803b6fd780986a42c78ec9c7f77e6ded13c","topics":["%s","%s","%s"],"data":"%s"},
                  {"address":"%s"}]}]
                """.formatted("11".repeat(32), approval, "00".repeat(12) + "aa".repeat(20),
                "00".repeat(12) + "bb".repeat(20), "ff".repeat(32), "cc".repeat(20));
        assertEquals(json(expected).toString(), a.toString());
        List<TransactionInfo.Log> logs = HttpJsonParser.parseTransactionInfos(a).get(0).logs();
        assertEquals(new TransactionInfo.Log("a614f803b6fd780986a42c78ec9c7f77e6ded13c",
                List.of(approval, "00".repeat(12) + "aa".repeat(20), "00".repeat(12) + "bb".repeat(20)),
                "ff".repeat(32)), logs.get(0));
        assertEquals(new TransactionInfo.Log("cc".repeat(20), List.of(), ""), logs.get(1), "data 没有给空串");
    }

    @Test
    void stakeV1ContractsAndTheirReceiptFieldsLookLikeTheHttpJson() throws IOException {
        // 解析版本 3：老式质押。resource 是 BANDWIDTH（枚举第 0 个、默认值）时节点不打印，解析器按 BANDWIDTH 补
        var freeze = BalanceContract.FreezeBalanceContract.newBuilder().setOwnerAddress(OWNER)
                .setFrozenBalance(5_000_000).setFrozenDuration(3).setReceiverAddress(TO).build();
        ObjectNode o = GrpcJson.transaction(tx(ContractType.FreezeBalanceContract, freeze, 0), TXID);
        assertEquals(json("""
                {"owner_address":"41aa00000000000000000000000000000000000001","frozen_balance":5000000,
                 "frozen_duration":3,"receiver_address":"41bb00000000000000000000000000000000000002"}""").toString(),
                o.at("/raw_data/contract/0/parameter/value").toString());
        assertEquals(new com.amlproject.tron.node.model.contract.FreezeBalanceContract(
                        "41aa00000000000000000000000000000000000001", 5_000_000, 3, "BANDWIDTH",
                        "41bb00000000000000000000000000000000000002"),
                HttpJsonParser.parseTransaction(o, 0).contract());
        // ENERGY 才打印，按编号排在 frozen_duration(3) 和 receiver_address(15) 之间
        var energy = freeze.toBuilder().setResource(org.tron.protos.contract.Common.ResourceCode.ENERGY).build();
        List<String> names = new java.util.ArrayList<>();
        GrpcJson.transaction(tx(ContractType.FreezeBalanceContract, energy, 0), TXID)
                .at("/raw_data/contract/0/parameter/value").fieldNames().forEachRemaining(names::add);
        assertEquals(List.of("owner_address", "frozen_balance", "frozen_duration", "resource", "receiver_address"),
                names);
        var unfreeze = BalanceContract.UnfreezeBalanceContract.newBuilder().setOwnerAddress(OWNER)
                .setResource(org.tron.protos.contract.Common.ResourceCode.ENERGY).setReceiverAddress(TO).build();
        assertEquals(new com.amlproject.tron.node.model.contract.UnfreezeBalanceContract(
                        "41aa00000000000000000000000000000000000001", "ENERGY",
                        "41bb00000000000000000000000000000000000002"),
                HttpJsonParser.parseTransaction(GrpcJson.transaction(
                        tx(ContractType.UnfreezeBalanceContract, unfreeze, 0), TXID), 0).contract());

        // 回执：unfreeze_amount 进「特有字段」；合约代执行的代理靠内部交易的 note，rejected 的要跳过
        Protocol.TransactionInfo info = Protocol.TransactionInfo.newBuilder().setId(TXID).setBlockNumber(9)
                .setUnfreezeAmount(7_000_000)
                .addInternalTransactions(Protocol.InternalTransaction.newBuilder()
                        .setHash(bytes("22".repeat(32))).setCallerAddress(OWNER).setTransferToAddress(TO)
                        .addCallValueInfo(Protocol.InternalTransaction.CallValueInfo.newBuilder().setCallValue(5))
                        .setNote(ByteString.copyFromUtf8("unfreezeFor")).setRejected(true))
                .build();
        JsonNode a = GrpcJson.transactionInfos(TransactionInfoList.newBuilder().addTransactionInfo(info).build());
        assertEquals(json("""
                [{"id":"%s","blockNumber":9,"unfreeze_amount":7000000,
                  "internal_transactions":[{"hash":"%s","caller_address":"41aa00000000000000000000000000000000000001",
                    "transferTo_address":"41bb00000000000000000000000000000000000002",
                    "callValueInfo":[{"callValue":5}],"note":"%s","rejected":true}]}]
                """.formatted("11".repeat(32), "22".repeat(32),
                HEX.formatHex("unfreezeFor".getBytes(java.nio.charset.StandardCharsets.UTF_8)))).toString(), a.toString());
        TransactionInfo parsed = HttpJsonParser.parseTransactionInfos(a).get(0);
        assertEquals("{\"unfreeze_amount\":7000000}", parsed.extraFieldsJson());
        assertEquals("unfreezeFor", parsed.internalTransactions().get(0).note());
        assertTrue(parsed.internalTransactions().get(0).rejected());
    }

    @Test
    void numbersBeyondIntAreLongNodesLikeJacksonReadsThem() throws IOException {
        Protocol.TransactionInfo info = Protocol.TransactionInfo.newBuilder().setFee(3_000_000_000L)
                .setBlockNumber(1).build();
        JsonNode a = GrpcJson.transactionInfos(TransactionInfoList.newBuilder().addTransactionInfo(info).build());
        assertEquals(json("[{\"fee\":3000000000,\"blockNumber\":1}]"), a);
        assertTrue(a.get(0).get("fee").isLong());
        assertTrue(a.get(0).get("blockNumber").isInt());
    }

    @Test
    void emptyBlockHasNoTransactionsAndUnknownFieldsAreNotPrinted() throws IOException {
        BlockHeader header = BlockHeader.newBuilder().setRawData(BlockHeader.raw.newBuilder()
                        .setNumber(5).setTimestamp(1_529_891_469_000L)
                        .setParentHash(bytes("33".repeat(32)))
                        .setWitnessAddress(OWNER)
                        .setUnknownFields(UnknownFieldSet.newBuilder()
                                .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1).build()).build()))
                .setWitnessSignature(bytes("44".repeat(65))).build();
        BlockExtention b = BlockExtention.newBuilder().setBlockHeader(header).setBlockid(bytes("55".repeat(32))).build();
        assertEquals(json("""
                {"blockID":"%s","block_header":{"raw_data":{"timestamp":1529891469000,"parentHash":"%s","number":5,
                 "witness_address":"41aa00000000000000000000000000000000000001"},"witness_signature":"%s"}}
                """.formatted("55".repeat(32), "33".repeat(32), "44".repeat(65))), GrpcJson.block(b));
        var parsed = HttpJsonParser.parseBlock(GrpcJson.block(b)).orElseThrow();
        assertEquals(5, parsed.number());
        assertEquals(List.of(), parsed.transactions());
    }

    @Test
    void blockTransactionsUseTheNodesTxid() {
        Protocol.Transaction t = tx(ContractType.TransferContract, BalanceContract.TransferContract.newBuilder()
                .setOwnerAddress(OWNER).setToAddress(TO).setAmount(1).build(), 0);
        BlockExtention b = BlockExtention.newBuilder()
                .setBlockHeader(BlockHeader.newBuilder().setRawData(BlockHeader.raw.newBuilder().setNumber(9)))
                .setBlockid(bytes("55".repeat(32)))
                .addTransactions(TransactionExtention.newBuilder().setTransaction(t).setTxid(TXID))
                .build();
        var parsed = HttpJsonParser.parseBlock(GrpcJson.block(b)).orElseThrow();
        assertEquals("11".repeat(32), parsed.transactions().get(0).txId());
        assertNull(parsed.parentHash(), "没打印的字段解析成 null，和 HTTP 一样");
    }

    @Test
    void everyContractTypeTheNodeKnowsCanBeUnpacked() {
        for (ContractType t : ContractType.values()) {
            if (t == ContractType.UNRECOGNIZED) {
                continue;
            }
            boolean nodeHasClass = !GrpcJson.NO_CLASS_ON_NODE.contains(t);
            if (nodeHasClass) {
                assertTrue(GrpcJson.knowsContract(t), t + " 节点能解开，我们也必须能，否则少一段参数");
            }
        }
        assertTrue(GrpcJson.knowsContract(ContractType.VoteAssetContract), "消息在，只是节点不用");
        assertFalse(GrpcJson.knowsContract(ContractType.CustomContract));
    }
}
