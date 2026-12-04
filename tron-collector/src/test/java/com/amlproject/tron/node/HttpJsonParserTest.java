package com.amlproject.tron.node;

import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.TransactionInfo;
import com.amlproject.tron.node.model.contract.AccountCreateContract;
import com.amlproject.tron.node.model.contract.CreateSmartContract;
import com.amlproject.tron.node.model.contract.DelegateResourceContract;
import com.amlproject.tron.node.model.contract.OtherContract;
import com.amlproject.tron.node.model.contract.TransferAssetContract;
import com.amlproject.tron.node.model.contract.TransferContract;
import com.amlproject.tron.node.model.contract.TriggerSmartContract;
import com.amlproject.tron.node.model.contract.UnDelegateResourceContract;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HttpJsonParserTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    static JsonNode fixture(String name) throws IOException {
        try (InputStream in = HttpJsonParserTest.class.getResourceAsStream("/fixtures/" + name)) {
            return MAPPER.readTree(in);
        }
    }

    @Test
    void parsesBlockHeaderAndTransactionsInOrder() throws IOException {
        Block b = HttpJsonParser.parseBlock(fixture("block-two-txs.json")).orElseThrow();
        assertEquals(78124999L, b.number());
        assertEquals(1764655200000L, b.timestampMs());
        assertEquals("41a2726afbecbd8e936000ed684cef5e2f5cf43008", b.witnessAddress());
        assertEquals(2, b.transactions().size());

        var trx = b.transactions().get(0);
        assertEquals(0, trx.indexInBlock());
        assertEquals("TransferContract", trx.contractType());
        assertEquals("SUCCESS", trx.contractRet());
        var transfer = assertInstanceOf(TransferContract.class, trx.contract());
        assertEquals(1500000L, transfer.amount());
        assertEquals("41f44c6939d38b42e0ecee6c2ae0aef4468167a771", transfer.ownerAddress());
        assertEquals("4160076f9fa39ed01a0ead2b129835558de4cdc7cc", transfer.toAddress());

        var call = b.transactions().get(1);
        assertEquals(1, call.indexInBlock());
        assertEquals("TriggerSmartContract", call.contractType());
        assertEquals("REVERT", call.contractRet());
        var trigger = assertInstanceOf(TriggerSmartContract.class, call.contract());
        assertEquals("41a614f803b6fd780986a42c78ec9c7f77e6ded13c", trigger.contractAddress());
        assertEquals(0L, trigger.callValue(), "call_value 缺失 = 0");
        assertTrue(trigger.data().startsWith("a9059cbb"), "transfer(address,uint256) 的方法签名");
    }

    @Test
    void emptyObjectMeansNoBlock() throws IOException {
        assertTrue(HttpJsonParser.parseBlock(MAPPER.readTree("{}")).isEmpty());
    }

    @Test
    void genesisBlockWithoutNumberFieldIsBlockZero() throws IOException {
        // protobuf 的 JSON 会省略等于默认值的字段，所以 0 号块没有 number 字段
        JsonNode genesis = MAPPER.readTree("""
                {"blockID":"g","block_header":{"raw_data":{"timestamp":1529891469000}}}""");
        Block b = HttpJsonParser.parseBlock(genesis).orElseThrow();
        assertEquals(0L, b.number());
        assertTrue(b.transactions().isEmpty());
        assertNull(b.parentHash());
    }

    @Test
    void parsesReceiptsWithLogsAndInternalTransactions() throws IOException {
        List<TransactionInfo> infos = HttpJsonParser.parseTransactionInfos(fixture("txinfos-two.json"));
        assertEquals(2, infos.size());

        TransactionInfo plain = infos.get(0);
        assertEquals(0L, plain.feeSun(), "没有 fee 字段 = 手续费为 0（只用了免费带宽）");
        assertFalse(plain.failed());
        assertNull(plain.receiptResult());
        assertTrue(plain.logs().isEmpty());
        assertTrue(plain.internalTransactions().isEmpty());

        TransactionInfo usdt = infos.get(1);
        assertEquals(13844850L, usdt.feeSun());
        assertEquals("SUCCESS", usdt.receiptResult());
        assertEquals(1, usdt.logs().size());
        assertEquals("a614f803b6fd780986a42c78ec9c7f77e6ded13c", usdt.logs().get(0).address());
        assertEquals(3, usdt.logs().get(0).topics().size());

        assertEquals(1, usdt.internalTransactions().size());
        var it = usdt.internalTransactions().get(0);
        assertEquals("41a614f803b6fd780986a42c78ec9c7f77e6ded13c", it.callerAddress());
        assertEquals(2, it.callValues().size());
        assertEquals(2000000L, it.callValues().get(0).amount());
        assertNull(it.callValues().get(0).tokenId(), "没有 tokenId = TRX");
        assertEquals(0L, it.callValues().get(1).amount(), "空对象 {} = 金额 0");
        assertFalse(it.rejected());
        assertEquals("call", it.note(), "note 在 JSON 里是十六进制，解析时还原成文字");
    }

    @Test
    void decodesFeaturedInternalTransactionNotes() throws IOException {
        TransactionInfo info = HttpJsonParser.parseTransactionInfos(MAPPER.readTree("""
                [{"id":"x","blockNumber":5,"internal_transactions":[
                  {"hash":"h","caller_address":"41aa","transferTo_address":"41bb",
                   "callValueInfo":[{"callValue":1000}],"note":"64656c65676174655265736f757263654f66456e65726779"}]}]""")).get(0);
        assertEquals("delegateResourceOfEnergy", info.internalTransactions().get(0).note());
    }

    @Test
    void parsesCallValueOfAContractDeployment() throws IOException {
        // call_value 在 new_contract 里面，call_token_value 和 token_id 在外层，这是 protobuf 定义决定的
        var c = assertInstanceOf(CreateSmartContract.class, HttpJsonParser.parseContract("CreateSmartContract",
                MAPPER.readTree("""
                        {"owner_address": "41f44c6939d38b42e0ecee6c2ae0aef4468167a771",
                         "new_contract": {"bytecode": "6080", "call_value": 7000000, "name": "X"},
                         "call_token_value": 40, "token_id": 1002000}""")));
        assertEquals("41f44c6939d38b42e0ecee6c2ae0aef4468167a771", c.ownerAddress());
        assertEquals(7_000_000L, c.callValue());
        assertEquals(40L, c.callTokenValue());
        assertEquals(1_002_000L, c.tokenId());
        var plain = assertInstanceOf(CreateSmartContract.class, HttpJsonParser.parseContract("CreateSmartContract",
                MAPPER.readTree("{\"owner_address\": \"41aa\", \"new_contract\": {\"bytecode\": \"6080\"}}")));
        assertEquals(0L, plain.callValue(), "省略 = 0");
    }

    @Test
    void failedReceiptIsFlagged() throws IOException {
        List<TransactionInfo> infos = HttpJsonParser.parseTransactionInfos(MAPPER.readTree("""
                [{"id":"x","blockNumber":5,"result":"FAILED","receipt":{"result":"OUT_OF_ENERGY"}}]"""));
        assertTrue(infos.get(0).failed());
        assertEquals("OUT_OF_ENERGY", infos.get(0).receiptResult());
    }

    @Test
    void emptyBlockReceiptsMayComeBackAsObject() throws IOException {
        assertTrue(HttpJsonParser.parseTransactionInfos(MAPPER.readTree("{}")).isEmpty());
        assertTrue(HttpJsonParser.parseTransactionInfos(MAPPER.readTree("[]")).isEmpty());
    }

    @Test
    void parsesReceiptResources() throws IOException {
        TransactionInfo usdt = HttpJsonParser.parseTransactionInfos(fixture("txinfos-two.json")).get(1);
        assertEquals(64285L, usdt.resources().energyUsageTotal());
        assertEquals(13499850L, usdt.resources().energyFeeSun());
        assertEquals(345000L, usdt.resources().netFeeSun());
        TransactionInfo plain = HttpJsonParser.parseTransactionInfos(fixture("txinfos-two.json")).get(0);
        assertEquals(268L, plain.resources().netUsage());
        assertEquals(0L, plain.resources().energyUsageTotal());
    }

    @Test
    void parsesTrc10TransferAndDecodesAssetId() throws IOException {
        var c = HttpJsonParser.parseContract("TransferAssetContract", MAPPER.readTree("""
                {"amount": 5000, "asset_name": "31303032303030",
                 "owner_address": "41f44c6939d38b42e0ecee6c2ae0aef4468167a771",
                 "to_address": "4160076f9fa39ed01a0ead2b129835558de4cdc7cc"}"""));
        var t = assertInstanceOf(TransferAssetContract.class, c);
        assertEquals("1002000", t.assetId(), "asset_name 是代币 ID 字符串的十六进制");
        assertEquals(5000L, t.amount());
    }

    @Test
    void resourceDefaultsToBandwidthWhenOmitted() throws IOException {
        var d = assertInstanceOf(DelegateResourceContract.class, HttpJsonParser.parseContract("DelegateResourceContract",
                MAPPER.readTree("""
                        {"owner_address": "41f44c6939d38b42e0ecee6c2ae0aef4468167a771",
                         "receiver_address": "4160076f9fa39ed01a0ead2b129835558de4cdc7cc", "balance": 1000000}""")));
        assertEquals("BANDWIDTH", d.resource(), "protobuf 枚举的第 0 个值是 BANDWIDTH，等于默认值时被省略");
        assertFalse(d.lock());
        var u = assertInstanceOf(UnDelegateResourceContract.class, HttpJsonParser.parseContract(
                "UnDelegateResourceContract", MAPPER.readTree("""
                        {"owner_address": "41f44c6939d38b42e0ecee6c2ae0aef4468167a771",
                         "receiver_address": "4160076f9fa39ed01a0ead2b129835558de4cdc7cc",
                         "balance": 1000000, "resource": "ENERGY"}""")));
        assertEquals("ENERGY", u.resource());
    }

    @Test
    void unknownTypesKeepTypeAndOwner() throws IOException {
        var o = assertInstanceOf(OtherContract.class, HttpJsonParser.parseContract("VoteWitnessContract",
                MAPPER.readTree("{\"owner_address\": \"41f44c6939d38b42e0ecee6c2ae0aef4468167a771\"}")));
        assertEquals("VoteWitnessContract", o.type());
        assertEquals("41f44c6939d38b42e0ecee6c2ae0aef4468167a771", o.ownerAddress());
        var a = assertInstanceOf(AccountCreateContract.class, HttpJsonParser.parseContract("AccountCreateContract",
                MAPPER.readTree("{\"owner_address\": \"41aa\", \"account_address\": \"41bb\"}")));
        assertEquals("41bb", a.accountAddress());
    }

    // ===================== 交易备注 raw_data.data =====================

    static com.amlproject.tron.node.model.Transaction txWithData(String data) throws IOException {
        String raw = data == null ? "{\"contract\":[{\"type\":\"TransferContract\",\"parameter\":{\"value\":{}}}]}"
                : "{\"data\":\"" + data + "\",\"contract\":[{\"type\":\"TransferContract\",\"parameter\":{\"value\":{}}}]}";
        return HttpJsonParser.parseTransaction(MAPPER.readTree("{\"txID\":\"ab\",\"raw_data\":" + raw + "}"), 0);
    }

    @Test
    void memoIsTheHexOfRawDataData() throws IOException {
        assertEquals("3d3a6f3a", txWithData("3d3a6f3a").memo());
        assertEquals("ff00", txWithData("FF00").memo(), "统一成小写");
        assertEquals("ff00", txWithData("0xff00").memo(), "去掉 0x");
    }

    @Test
    void noMemoOrAnEmptyMemoIsNull() throws IOException {
        assertNull(txWithData(null).memo());
        assertNull(txWithData("").memo());
    }

    /** 不是十六进制说明节点换了编码（比如变成了文本），按十六进制存会存错：报错，让这个块重试并被人看到。 */
    @Test
    void aMemoThatIsNotHexIsRejected() {
        assertThrows(NodeException.class, () -> txWithData("hello"));
        assertThrows(NodeException.class, () -> txWithData("abc"), "奇数位");
    }
}
