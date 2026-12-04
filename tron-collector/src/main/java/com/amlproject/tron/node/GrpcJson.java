package com.amlproject.tron.node;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors.EnumValueDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.MessageOrBuilder;
import org.tron.api.GrpcAPI.BlockExtention;
import org.tron.api.GrpcAPI.TransactionExtention;
import org.tron.api.GrpcAPI.TransactionInfoList;
import org.tron.protos.Protocol.Transaction;
import org.tron.protos.Protocol.Transaction.Contract.ContractType;
import org.tron.protos.Protocol.TransactionInfo;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把节点 gRPC 返回的 protobuf 消息，转成和<b>同一台节点的 HTTP 接口</b>一模一样的 JSON 树，再交给 {@link HttpJsonParser}。
 *
 * <p>为什么这样做：两条路共用一个解析器，「JSON → 数据模型」的规则只有一份；切换前比对时，
 * 可以拿两边的 JSON 原文逐字比较，连我们没解析的字段、字段顺序（原样入库的参数 JSON 文本会受顺序影响）都能比到。
 *
 * <p>对照的是节点版本 java-tron GreatVoyage-v4.8.2.4 的源码（HTTP 接口不带 visible，即 visible=false）：
 * <ul>
 *   <li>{@code JsonFormat.print}：字段按编号从小到大；只打印「有值」的字段（{@code getAllFields}：0、空串、false、
 *       空列表都不打印）；bytes 打成小写十六进制；枚举打名字；整数打数字（不加引号）；repeated 打数组；
 *       map 打成 {@code [{"key":…,"value":…}]}；不认识的字段不打印。</li>
 *   <li>{@code Util.printBlockToJSON}：{@code {"blockID", "block_header", "transactions"}}，没有交易时没有 transactions。</li>
 *   <li>{@code Util.printTransactionToJSON}：在上面的结果里把 raw_data.contract 换成解开的合约
 *       {@code [{"parameter":{"value":…,"type_url":…},"type":…,"Permission_id"?}]}，末尾加 raw_data_hex、txID。
 *       合约类型在节点里没有对应的类（见 {@link #NO_CLASS_ON_NODE}）时没有 value；解不开时整条合约丢掉。</li>
 *   <li>节点把 JsonFormat 的文本用 Jackson 读成树再写出来，我们再读一遍：整数在 int 范围内是 IntNode，否则 LongNode。
 *       这里直接造同样类型的节点，两边的树可以直接 equals。</li>
 * </ul>
 *
 * <p>唯一没复刻的：CreateSmartContract 交易上 HTTP 多一个 contract_address（节点用交易哈希算的新合约地址，要 Keccak）。
 * 解析器不读它（新合约地址取自回执），比对时去掉，见 {@link #HTTP_ONLY_TX_FIELD}。
 *
 * <p>节点升级后这些规则可能变：要重新复制 .proto，并用 compare-sources 比一遍。
 */
public final class GrpcJson {

    private GrpcJson() {
    }

    private static final JsonNodeFactory F = JsonNodeFactory.instance;
    private static final HexFormat HEX = HexFormat.of();

    /** HTTP 有、gRPC 这边不复刻的交易字段（见类说明）。 */
    public static final String HTTP_ONLY_TX_FIELD = "contract_address";

    /**
     * 节点 4.8.2.4 的 TransactionFactory 里没有登记类的合约类型：HTTP 打印时没有 parameter.value。
     * CustomContract、GetContract 连 protobuf 消息都没有；VoteAssetContract 有消息但没有执行器（从没在主网启用）。
     */
    static final Set<ContractType> NO_CLASS_ON_NODE = Set.of(
            ContractType.VoteAssetContract, ContractType.CustomContract, ContractType.GetContract);

    /** 合约类型 → 参数的消息类型。消息名和类型名相同（对照节点源码逐个核对过，测试里也查）。 */
    private static final Map<String, Message> CONTRACT_PROTOTYPES = contractPrototypes();

    /**
     * getnowblock、getblockbynum 的 HTTP 返回。节点上没有这个块时 HTTP 回 {}；gRPC 这时节点代码对 null 调 onNext，
     * 本机实测（grpc-java 1.86 服务端）客户端收到的是一个空消息。空消息也转成 {}，解析出来是「没有这个块」，和 HTTP 一样。
     */
    public static ObjectNode block(BlockExtention b) {
        ObjectNode o = F.objectNode();
        if (b.equals(BlockExtention.getDefaultInstance())) {
            return o;
        }
        o.put("blockID", hex(b.getBlockid()));
        o.set("block_header", message(b.getBlockHeader()));
        if (b.getTransactionsCount() > 0) {
            ArrayNode txs = o.putArray("transactions");
            for (TransactionExtention t : b.getTransactionsList()) {
                txs.add(transaction(t.getTransaction(), t.getTxid()));
            }
        }
        return o;
    }

    /** gettransactioninfobyblocknum 的 HTTP 返回：数组。 */
    public static ArrayNode transactionInfos(TransactionInfoList list) {
        ArrayNode a = F.arrayNode();
        for (TransactionInfo info : list.getTransactionInfoList()) {
            a.add(message(info));
        }
        return a;
    }

    /** 一笔交易，对应 Util.printTransactionToJSON。txid 用节点算好的（和 HTTP 的 txID 是同一个算法：raw_data 的 SHA-256）。 */
    static ObjectNode transaction(Transaction tx, ByteString txid) {
        if (!tx.hasRawData()) {
            // 节点的 HTTP 接口这时自己会空指针、返回报错；我们也当作节点错误
            throw new NodeException("交易 " + hex(txid) + " 没有 raw_data");
        }
        ObjectNode o = message(tx);
        ArrayNode contracts = F.arrayNode();
        for (Transaction.Contract c : tx.getRawData().getContractList()) {
            Any parameter = c.getParameter();
            JsonNode value;
            try {
                value = contractValue(c, parameter);
            } catch (InvalidProtocolBufferException e) {
                continue; // 节点也是这样：解不开的合约整条不打印
            }
            ObjectNode p = F.objectNode();
            if (value != null) {
                p.set("value", value);
            }
            p.put("type_url", parameter.getTypeUrl());
            ObjectNode jc = F.objectNode();
            jc.set("parameter", p);
            jc.put("type", c.getType().name());
            if (c.getPermissionId() > 0) {
                jc.put("Permission_id", c.getPermissionId());
            }
            contracts.add(jc);
        }
        ((ObjectNode) o.get("raw_data")).set("contract", contracts);
        o.put("raw_data_hex", hex(tx.getRawData().toByteString()));
        o.put("txID", hex(txid));
        return o;
    }

    /** 合约参数解成具体类型后打印；节点上没有对应类的类型返回 null。类型网址对不上时抛异常（Any.unpack 的规矩）。 */
    private static JsonNode contractValue(Transaction.Contract c, Any parameter) throws InvalidProtocolBufferException {
        ContractType type = c.getType();
        if (type == ContractType.UNRECOGNIZED) {
            // 节点自己不认识的类型上不了链（没有执行器），所以这只会是节点比我们的 .proto 新。
            // 新节点的 HTTP 会打印类型名和参数；我们打成 UNRECOGNIZED 就悄悄少了一段，宁可报错
            throw new NodeException("不认识合约类型编号 " + c.getTypeValue()
                    + "：节点可能升级了，按 src/main/protobuf/README.md 重新复制 .proto 并跑 compare-sources；"
                    + "在那之前先用 node.type=http");
        }
        if (NO_CLASS_ON_NODE.contains(type)) {
            return null;
        }
        Message prototype = CONTRACT_PROTOTYPES.get(type.name());
        if (prototype == null) {
            // 节点有类、我们没有：.proto 和节点版本不一致。宁可报错，不悄悄少一段数据
            throw new NodeException("不认识合约类型 " + type.name() + "，src/main/protobuf 和节点版本不一致？");
        }
        return message(parameter.unpack(prototype.getClass()));
    }

    /** JsonFormat.print 的复刻：只打印有值的字段，按字段编号排序。 */
    static ObjectNode message(MessageOrBuilder m) {
        ObjectNode o = F.objectNode();
        // getAllFields 在生成的类里本来就按编号排好；动态消息也一样（TreeMap）
        for (Map.Entry<FieldDescriptor, Object> e : m.getAllFields().entrySet()) {
            FieldDescriptor f = e.getKey();
            if (f.isExtension()) {
                throw new NodeException("收到了扩展字段 " + f.getFullName() + "，TRON 的 .proto 里没有这种东西");
            }
            String name = f.getType() == FieldDescriptor.Type.GROUP ? f.getMessageType().getName() : f.getName();
            if (f.isRepeated()) {
                ArrayNode a = o.putArray(name);
                for (Object v : (List<?>) e.getValue()) {
                    a.add(value(f, v));
                }
            } else {
                o.set(name, value(f, e.getValue()));
            }
        }
        return o;
    }

    private static JsonNode value(FieldDescriptor f, Object v) {
        return switch (f.getType()) {
            case INT32, SINT32, SFIXED32 -> F.numberNode((Integer) v);
            case INT64, SINT64, SFIXED64 -> number((Long) v);
            case UINT32, FIXED32 -> number(Integer.toUnsignedLong((Integer) v));
            case UINT64, FIXED64 -> (Long) v >= 0 ? number((Long) v)
                    : F.numberNode(new BigInteger(Long.toUnsignedString((Long) v)));
            case BOOL -> F.booleanNode((Boolean) v);
            case STRING -> F.textNode(upToUFFFF((String) v));
            case BYTES -> F.textNode(hex((ByteString) v));
            case ENUM -> F.textNode(((EnumValueDescriptor) v).getName());
            case MESSAGE, GROUP -> message((Message) v);
            // 区块、交易、回执、合约参数里都没有小数；真出现了说明节点的 .proto 变了，HTTP 那边经过两次 JSON 转换的写法没复刻
            case FLOAT, DOUBLE -> throw new NodeException("收到了小数字段 " + f.getFullName()
                    + "，HTTP 和 gRPC 的 JSON 写法可能不一样，先用 compare-sources 比对");
        };
    }

    /**
     * 节点 JsonFormat.escapeText 用 StringCharacterIterator 遍历字符串，U+FFFF 正好是它的结束标记：
     * HTTP 里这个字符和它后面的都没了（节点源码注释说对 proto string 字段故意保留）。照做，入库的文本才一样。
     */
    private static String upToUFFFF(String s) {
        int i = s.indexOf(Character.MAX_VALUE);
        return i < 0 ? s : s.substring(0, i);
    }

    /** 和 Jackson 读 JSON 数字时一样：int 放得下用 IntNode，否则 LongNode。 */
    private static JsonNode number(long v) {
        return v == (int) v ? F.numberNode((int) v) : F.numberNode(v);
    }

    static String hex(ByteString b) {
        return HEX.formatHex(b.toByteArray());
    }

    /** 所有合约参数消息，按消息名索引（消息名 = 合约类型名）。 */
    private static Map<String, Message> contractPrototypes() {
        Map<String, Message> out = new HashMap<>();
        for (Class<?> outer : List.of(
                org.tron.protos.contract.AccountContract.class,
                org.tron.protos.contract.AssetIssueContractOuterClass.class,
                org.tron.protos.contract.BalanceContract.class,
                org.tron.protos.contract.ExchangeContract.class,
                org.tron.protos.contract.MarketContract.class,
                org.tron.protos.contract.ProposalContract.class,
                org.tron.protos.contract.ShieldContract.class,
                org.tron.protos.contract.SmartContractOuterClass.class,
                org.tron.protos.contract.StorageContract.class,
                org.tron.protos.contract.VoteAssetContractOuterClass.class,
                org.tron.protos.contract.WitnessContract.class)) {
            for (Class<?> c : outer.getDeclaredClasses()) {
                if (Message.class.isAssignableFrom(c)) {
                    try {
                        Message m = (Message) c.getMethod("getDefaultInstance").invoke(null);
                        out.put(m.getDescriptorForType().getName(), m);
                    } catch (ReflectiveOperationException e) {
                        throw new IllegalStateException("生成的 protobuf 类 " + c.getName() + " 没有 getDefaultInstance", e);
                    }
                }
            }
        }
        return Map.copyOf(out);
    }

    /** 测试用：这个合约类型能不能解开。 */
    static boolean knowsContract(ContractType type) {
        return CONTRACT_PROTOTYPES.containsKey(type.name());
    }
}
