package com.amlproject.tron.extract;

import com.amlproject.tron.address.TronAddress;
import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.HistoryCoverage;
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
import com.amlproject.tron.node.model.contract.FreezeBalanceContract;
import com.amlproject.tron.node.model.contract.FreezeBalanceV2Contract;
import com.amlproject.tron.node.model.contract.UnfreezeBalanceContract;
import com.amlproject.tron.node.model.contract.OtherContract;
import com.amlproject.tron.node.model.contract.TransferAssetContract;
import com.amlproject.tron.node.model.contract.TransferContract;
import com.amlproject.tron.node.model.contract.TriggerSmartContract;
import com.amlproject.tron.node.model.contract.UnDelegateResourceContract;
import com.amlproject.tron.node.model.contract.UnfreezeBalanceV2Contract;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 把「块 + 回执」解析成交易摘要和转账。这是第一层数据的核心逻辑，规则如下：
 *
 * <ol>
 *   <li><b>只有成功的交易才产生转账。</b>失败交易（回执 result=FAILED，或 contractRet 不是 SUCCESS）只记摘要。</li>
 *   <li><b>TRX：</b>TransferContract 的 amount；以及调用或部署合约时附带的 call_value（调用方 → 合约）。</li>
 *   <li><b>TRC10：</b>TransferAssetContract；以及调用或部署合约时附带的 call_token_value（调用方 → 合约）。</li>
 *   <li><b>TRC20：</b>回执日志里的 Transfer(from, to, value) 事件。代币就是<b>发出事件的合约</b>，
 *       所以假 USDT 合约发的事件不会被当成真 USDT。金额为 0 的也保留：零金额转账是「地址投毒」诈骗的典型手法。</li>
 *   <li><b>内部交易：</b>合约执行中转出的 TRX/TRC10，只认 note 为 call、create、suicide 的（真正的转账），
 *       跳过被回滚的（rejected）和金额为 0 的（只是调用，没转钱）。质押、代理等资源操作也会以内部交易的形式出现
 *       （节点开了 vm.saveFeaturedInternalTx 时），它们的金额不是转账，只计数。</li>
 *   <li><b>关系数据</b>（也只来自成功的交易）：资源代理和收回、账户激活（AccountCreateContract）和权限变更、
 *       真 USDT 合约发出的黑名单事件。资源代理有三种来源：Stake 2.0 的代理交易、老式质押（FreezeBalance /
 *       UnfreezeBalance 带接收方，收回的数量在回执的 unfreeze_amount），以及合约执行时代理（内部交易
 *       delegateResourceOf*、unDelegateResourceOf*、freezeFor*、unfreezeFor*，出借方是合约）。</li>
 *   <li><b>授权：</b>任何合约发出的 Approval(owner, spender, value) 进 {@link TokenApproval}，额度为 0（撤销）的也保留。</li>
 *   <li><b>白名单事件</b>（跨链桥、USDC 冻结等，见 {@link ContractEvents}）原样进 {@link ContractEvent}。</li>
 *   <li><b>交易备注</b>（raw_data.data）原样进交易摘要，失败的交易也带。</li>
 *   <li><b>日志目录：</b>上面哪张表都没进的日志（含没有 topic 的匿名事件），各记一行位置和事件签名，进 {@link OtherLog}。</li>
 *   <li><b>没解析的日志原样保存：</b>4 个 topic 的 Transfer 或 Approval（一般是 NFT）、格式不对的 Transfer、Approval
 *       或黑名单事件，进 {@link UnparsedLog}，以后能重新解析。</li>
 * </ol>
 *
 * <p>解析不了的东西不丢、不猜，记进 {@link ExtractionStats}。数据本身自相矛盾时（如 TRX 转账没有收款人）直接抛异常，
 * 让这个块失败重试，而不是写入一条残缺的数据。
 */
public final class BlockExtractor {

    /**
     * 解析规则的版本号，写进 blocks.extractor_version。同一个块，版本号相同，解析出来的行就一样。
     * <b>改了会改变输出的规则（多存一类数据、白名单变了、字段含义变了）就加 1</b>，之后用 refresh 命令把旧版本的块
     * 撤销提交，回填会按新规则重写它们。
     * 1 = 2026-12-04 之前（库里这一列的默认值）；2 = 加了授权事件、交易备注、白名单事件；
     * 3 = 加了老式质押代理、合约执行时的代理、日志目录。
     */
    public static final int VERSION = 3;

    /** Transfer(address,address,uint256) 事件签名的 Keccak-256 哈希，所有 TRC20/ERC20 代币都一样。 */
    public static final String TRANSFER_TOPIC = "ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef";

    /** ERC20/TRC20 的 Approval(address,address,uint256)。TRC721 的授权签名一样，但带 4 个 topic。 */
    public static final String APPROVAL_TOPIC = "8c5be1e5ebec7d5bd14f71427d1e84f3dd0314c0f7b2291e5b200ac8c7c3b925";

    /** 内部交易里真正转移了钱的操作（java-tron 默认只保存这几种）。suicide 是合约自毁时把余额转给继承人。 */
    static final Set<String> TRANSFER_NOTES = Set.of("call", "create", "suicide",
            "withdrawExpireUnfreezeWhileSuiciding");

    /**
     * 不是转账的内部操作（java-tron Program.java 里的质押、代理、投票、领奖励），金额是质押或代理的数量。
     * 按前缀匹配，如 delegateResourceOfEnergy、freezeBalanceV2ForBandwidth。
     */
    static final List<String> NON_TRANSFER_NOTE_PREFIXES = List.of("freezeFor", "unfreezeFor", "freezeBalanceV2For",
            "unfreezeBalanceV2For", "delegateResourceOf", "unDelegateResourceOf", "withdrawExpireUnfreeze",
            "cancelAllUnfreezeV2", "voteWitness", "withdrawReward");

    /**
     * 会动钱、但还没解析成转账的系统交易类型（2018–2020 年较多）。parse 遇到时会提醒，以后回填那段历史前要补上。
     * 参与 TRC10 发行（买币）、Bancor 交易所、链上挂单、匿名转账。
     */
    public static final Set<String> UNPARSED_TYPES_THAT_MOVE_VALUE = Set.of("ParticipateAssetIssueContract",
            "ExchangeCreateContract", "ExchangeInjectContract", "ExchangeWithdrawContract",
            "ExchangeTransactionContract", "MarketSellAssetContract", "MarketCancelOrderContract",
            "ShieldedTransferContract");

    /**
     * USDT 合约的黑名单事件签名（Keccak-256）→ 种类。TRON 上的 USDT 把地址声明成 indexed（和以太坊版不同），
     * 所以地址在 topics[1]，DestroyedBlackFunds 被销毁的余额在 data（2026-12-03 用 6 笔真实交易核对过）：
     * AddedBlackList(address indexed _user)、RemovedBlackList(address indexed _user)、
     * DestroyedBlackFunds(address indexed _blackListedUser, uint256 _balance)。
     */
    static final Map<String, BlacklistEvent.Kind> BLACKLIST_TOPICS = Map.of(
            "42e160154868087d6bfdc0ca23d96a1c1cfa32f1b72ba9ba27b69b98a0d819dc", BlacklistEvent.Kind.ADDED,
            "d7e9ec6e6ecd65492dce6bf513cd6867560d49544421d0783ddf06e76c24470c", BlacklistEvent.Kind.REMOVED,
            "61e6e66b0d6339b2980aecc6ccc0039736791f0ccde9ed512e789a7fbdd698c6", BlacklistEvent.Kind.DESTROYED);

    private static final Comparator<Transfer> ORDER = Comparator.comparingInt(Transfer::txIndex)
            .thenComparing(Transfer::type)
            .thenComparingInt(Transfer::logIndex);

    private final HistoryCoverage coverage;

    /** 认为数据源从创世块起什么都有（测试、自建节点）。 */
    public BlockExtractor() {
        this(HistoryCoverage.FULL);
    }

    /** @param coverage 数据源的历史从哪个块开始完整，用来标记「这个块的内部交易拿不到」 */
    public BlockExtractor(HistoryCoverage coverage) {
        this.coverage = coverage;
    }

    public BlockExtraction extract(BlockWithReceipts input) {
        Block block = input.block();
        List<Transaction> txs = block.transactions();
        List<TransactionInfo> receipts = input.receipts();

        List<TxSummary> summaries = new ArrayList<>(txs.size());
        List<Transfer> transfers = new ArrayList<>();
        Relations rel = new Relations();
        Map<String, Integer> unparsed = new TreeMap<>();
        int failed = 0;
        int[] logProblems = new int[2]; // [0] NFT 转账，[1] 格式不对
        Map<String, Integer> nonTransferInternals = new TreeMap<>();

        for (int i = 0; i < txs.size(); i++) {
            Transaction tx = txs.get(i);
            TransactionInfo info = receipts.get(i);
            Ctx ctx = new Ctx(block.number(), block.timestampMs(), tx.txId(), tx.indexInBlock());
            boolean success = isSuccess(tx, info);
            summaries.add(summary(ctx, tx, info, success));
            if (tx.contract() instanceof OtherContract other) {
                unparsed.merge(other.type(), 1, Integer::sum);
            }
            if (!success) {
                failed++;
                continue;
            }
            mainTransfers(ctx, tx.contract(), info, transfers);
            logs(ctx, info.logs(), transfers, rel, logProblems);
            internalTransfers(ctx, info.internalTransactions(), transfers, nonTransferInternals);
            relations(ctx, tx.contract(), info, rel);
            contractDelegations(ctx, info.internalTransactions(), rel);
        }

        transfers.sort(ORDER);
        Map<TransferType, Integer> byType = new EnumMap<>(TransferType.class);
        for (TransferType t : TransferType.values()) {
            byType.put(t, 0);
        }
        for (Transfer t : transfers) {
            byType.merge(t.type(), 1, Integer::sum);
        }
        return new BlockExtraction(block.number(), block.blockId(), block.parentHash(), block.timestampMs(),
                summaries, transfers, rel.delegations, rel.accountEvents, rel.blacklistEvents, rel.unparsedLogs,
                rel.approvals, rel.contractEvents, rel.otherLogs, coverage.hasInternalTx(block.number()),
                new ExtractionStats(byType, failed, logProblems[0], logProblems[1], unparsed, nonTransferInternals));
    }

    /** 一个块里除转账以外的结构化数据，按块内顺序收集。 */
    private static final class Relations {
        final List<ResourceDelegation> delegations = new ArrayList<>();
        final List<AccountEvent> accountEvents = new ArrayList<>();
        final List<BlacklistEvent> blacklistEvents = new ArrayList<>();
        final List<UnparsedLog> unparsedLogs = new ArrayList<>();
        final List<TokenApproval> approvals = new ArrayList<>();
        final List<ContractEvent> contractEvents = new ArrayList<>();
        final List<OtherLog> otherLogs = new ArrayList<>();
    }

    /** 一笔交易的定位信息，生成转账时每条都要带上。 */
    private record Ctx(long blockNumber, long blockTimeMs, String txHash, int txIndex) {
        Transfer transfer(int logIndex, TransferType type, String token, String from, String to, BigInteger amount) {
            return new Transfer(blockNumber, blockTimeMs, txHash, txIndex, logIndex, type, token, from, to, amount);
        }

        String where() {
            return "块 " + blockNumber + " 交易 " + txHash;
        }
    }

    /**
     * 成功的判断：回执说失败就是失败；否则看 contractRet。
     * 系统合约（转账、代理等）能进块就说明执行成功了，老块里 contractRet 可能缺失或是 DEFAULT，也算成功。
     */
    static boolean isSuccess(Transaction tx, TransactionInfo info) {
        if (info.failed()) {
            return false;
        }
        String ret = tx.contractRet();
        return ret == null || "SUCCESS".equals(ret) || "DEFAULT".equals(ret);
    }

    private static void mainTransfers(Ctx ctx, Contract contract, TransactionInfo info, List<Transfer> out) {
        switch (contract) {
            case TransferContract c -> out.add(ctx.transfer(-1, TransferType.TRX, Transfer.TRX,
                    required(c.ownerAddress(), "付款人", ctx), required(c.toAddress(), "收款人", ctx),
                    amount(c.amount(), ctx)));
            case TransferAssetContract c -> out.add(ctx.transfer(-1, TransferType.TRC10, trc10Id(c.assetId(), ctx),
                    required(c.ownerAddress(), "付款人", ctx), required(c.toAddress(), "收款人", ctx),
                    amount(c.amount(), ctx)));
            // 调用合约时可以顺带转 TRX 或 TRC10 给合约，比如往 DEX 里存 TRX
            case TriggerSmartContract c -> callValueTransfers(ctx, c.ownerAddress(), c.contractAddress(),
                    c.callValue(), c.callTokenValue(), c.tokenId(), out);
            // 部署合约时也可以顺带转钱；新合约的地址在回执里
            case CreateSmartContract c -> callValueTransfers(ctx, c.ownerAddress(), info.contractAddress(),
                    c.callValue(), c.callTokenValue(), c.tokenId(), out);
            case DelegateResourceContract c -> { }
            case UnDelegateResourceContract c -> { }
            case AccountCreateContract c -> { }
            case FreezeBalanceV2Contract c -> { }
            case UnfreezeBalanceV2Contract c -> { }
            case FreezeBalanceContract c -> { }
            case UnfreezeBalanceContract c -> { }
            case AccountPermissionUpdateContract c -> { }
            case OtherContract c -> { }
        }
    }

    /** 资源代理、激活、改权限：交易本体里就有；只有老式解除质押收回多少要看回执。 */
    private static void relations(Ctx ctx, Contract contract, TransactionInfo info, Relations out) {
        switch (contract) {
            // 老式质押带接收方 = 代理。不带接收方（或接收方就是自己）是给自己质押，不是关系数据
            case FreezeBalanceContract c when isDelegation(c.ownerAddress(), c.receiverAddress()) ->
                    out.delegations.add(new ResourceDelegation(ctx.blockNumber(), ctx.blockTimeMs(), ctx.txHash(),
                            ctx.txIndex(), true, required(c.ownerAddress(), "出借方", ctx),
                            required(c.receiverAddress(), "借用方", ctx), c.resource(),
                            nonNegative(c.frozenBalance(), ctx), false, 0, 0, false, 1));
            case UnfreezeBalanceContract c when isDelegation(c.ownerAddress(), c.receiverAddress()) ->
                    out.delegations.add(new ResourceDelegation(ctx.blockNumber(), ctx.blockTimeMs(), ctx.txHash(),
                            ctx.txIndex(), false, required(c.ownerAddress(), "出借方", ctx),
                            required(c.receiverAddress(), "借用方", ctx), c.resource(), unfreezeAmount(info, ctx),
                            false, 0, 0, false, 1));
            case DelegateResourceContract c -> out.delegations.add(new ResourceDelegation(ctx.blockNumber(),
                    ctx.blockTimeMs(), ctx.txHash(), ctx.txIndex(), true, required(c.ownerAddress(), "出借方", ctx),
                    required(c.receiverAddress(), "借用方", ctx), c.resource(), nonNegative(c.balance(), ctx),
                    c.lock(), nonNegative(c.lockPeriod(), ctx)));
            case UnDelegateResourceContract c -> out.delegations.add(new ResourceDelegation(ctx.blockNumber(),
                    ctx.blockTimeMs(), ctx.txHash(), ctx.txIndex(), false, required(c.ownerAddress(), "出借方", ctx),
                    required(c.receiverAddress(), "借用方", ctx), c.resource(), nonNegative(c.balance(), ctx),
                    false, 0));
            case AccountCreateContract c -> out.accountEvents.add(new AccountEvent(ctx.blockNumber(),
                    ctx.blockTimeMs(), ctx.txHash(), ctx.txIndex(), AccountEvent.Kind.CREATE,
                    required(c.accountAddress(), "被激活", ctx), required(c.ownerAddress(), "激活者", ctx),
                    List.of(), List.of(), null));
            case AccountPermissionUpdateContract c -> {
                String owner = required(c.ownerAddress(), "改权限的账户", ctx);
                List<String> ownerKeys = c.owner() == null ? List.of() : keys(List.of(c.owner()), ctx);
                out.accountEvents.add(new AccountEvent(ctx.blockNumber(), ctx.blockTimeMs(), ctx.txHash(),
                        ctx.txIndex(), AccountEvent.Kind.PERMISSION_UPDATE, owner, owner, ownerKeys,
                        keys(c.actives(), ctx), c.rawParameter()));
            }
            default -> { }
        }
    }

    /** 一组权限里所有签名地址（Base58），去重、保持顺序。 */
    private static List<String> keys(List<AccountPermissionUpdateContract.Permission> permissions, Ctx ctx) {
        Set<String> out = new LinkedHashSet<>();
        for (AccountPermissionUpdateContract.Permission p : permissions) {
            for (AccountPermissionUpdateContract.Key k : p.keys()) {
                out.add(required(k.address(), "权限里的签名", ctx));
            }
        }
        return List.copyOf(out);
    }

    private static long nonNegative(long value, Ctx ctx) {
        if (value < 0) {
            throw new IllegalStateException(ctx.where() + "：数量是负数: " + value);
        }
        return value;
    }

    private static void callValueTransfers(Ctx ctx, String caller, String contract, long callValue,
                                           long callTokenValue, long tokenId, List<Transfer> out) {
        if (callValue < 0 || callTokenValue < 0) {
            throw new IllegalStateException(ctx.where() + "：调用合约附带的金额是负数");
        }
        if (callValue > 0) {
            out.add(ctx.transfer(-1, TransferType.TRX, Transfer.TRX,
                    required(caller, "调用方", ctx), required(contract, "合约", ctx), BigInteger.valueOf(callValue)));
        }
        if (callTokenValue > 0) {
            if (tokenId <= 0) {
                throw new IllegalStateException(ctx.where() + "：附带了 " + callTokenValue + " 个 TRC10 代币，却没有代币 ID");
            }
            out.add(ctx.transfer(-1, TransferType.TRC10, String.valueOf(tokenId),
                    required(caller, "调用方", ctx), required(contract, "合约", ctx),
                    BigInteger.valueOf(callTokenValue)));
        }
    }

    /** 主转账的金额不能是负数（创世块里有 Long.MIN_VALUE 这样的初始分配，不能当成转账）。 */
    private static BigInteger amount(long value, Ctx ctx) {
        if (value < 0) {
            throw new IllegalStateException(ctx.where() + "：转账金额是负数: " + value);
        }
        return BigInteger.valueOf(value);
    }

    /**
     * TRC10 代币 ID 必须是数字。ALLOW_SAME_TOKEN_NAME 提案生效之前（大约 2019 年），asset_name 里装的是代币<b>名字</b>，
     * 不是 ID；那段历史要先按名字查出 ID 才能入库，这里宁可报错也不把名字当 ID 存。
     */
    private static String trc10Id(String assetId, Ctx ctx) {
        if (assetId == null || assetId.isEmpty()) {
            throw new IllegalStateException(ctx.where() + "：TRC10 转账缺少代币 ID");
        }
        if (!assetId.chars().allMatch(Character::isDigit)) {
            throw new IllegalStateException(ctx.where() + "：TRC10 代币标识「" + assetId
                    + "」不是数字 ID，是提案生效前的代币名，需要先按名字查 ID");
        }
        return assetId;
    }

    /**
     * 回执日志：TRC20 Transfer 事件 → 转账；Approval → 授权表；白名单事件 → 原样存；真 USDT 合约的黑名单事件 → 黑名单表；
     * 真 USDT 合约的其他事件（增发、销毁等）→ 原样存，阶段 4 对账用；别的合约的其他日志不关心。
     * 这几类的 topic0 互不相同，一条日志只会进其中一处。
     */
    private static void logs(Ctx ctx, List<Log> logs, List<Transfer> transfers, Relations rel, int[] problems) {
        for (int i = 0; i < logs.size(); i++) {
            Log log = logs.get(i);
            List<String> topics = log.topics();
            if (topics.isEmpty()) {
                otherLog(ctx, i, log, "", rel); // 匿名事件（LOG0）：没有签名可认
                continue;
            }
            String topic0 = strip0x(topics.get(0)).toLowerCase(Locale.ROOT);
            if (TRANSFER_TOPIC.equals(topic0)) {
                trc20Transfer(ctx, i, log, transfers, rel, problems);
            } else if (APPROVAL_TOPIC.equals(topic0)) {
                approval(ctx, i, log, rel);
            } else if (ContractEvents.ALLOWLIST.containsKey(topic0)) {
                String contract = lenientBase58(log.address());
                rel.contractEvents.add(new ContractEvent(ctx.blockNumber(), ctx.blockTimeMs(), ctx.txHash(),
                        ctx.txIndex(), i, contract != null ? contract : (log.address() == null ? "" : log.address()),
                        ContractEvents.ALLOWLIST.get(topic0), topic0, topics, log.data() == null ? "" : log.data()));
            } else if (KnownTokens.USDT.equals(lenientBase58(log.address()))) {
                if (BLACKLIST_TOPICS.containsKey(topic0)) {
                    blacklistEvent(ctx, i, log, BLACKLIST_TOPICS.get(topic0), rel);
                } else if (!APPROVAL_TOPIC.equals(topic0)) {
                    rel.unparsedLogs.add(unparsed(ctx, i, log, UnparsedLog.Reason.USDT_OTHER));
                }
            } else {
                otherLog(ctx, i, log, topic0, rel);
            }
        }
    }

    private static void otherLog(Ctx ctx, int i, Log log, String topic0, Relations rel) {
        String contract = lenientBase58(log.address());
        rel.otherLogs.add(new OtherLog(ctx.blockNumber(), ctx.blockTimeMs(), ctx.txIndex(), i,
                contract != null ? contract : (log.address() == null ? "" : log.address()), topic0));
    }

    private static void trc20Transfer(Ctx ctx, int i, Log log, List<Transfer> out, Relations rel, int[] problems) {
        List<String> topics = log.topics();
        String data = strip0x(log.data() == null ? "" : log.data());
        try {
            String from;
            String to;
            String value;
            if (topics.size() == 3 && data.length() == 64) {
                // 标准写法：from、to 带 indexed，放在 topics 里；金额放在 data
                from = TronAddress.fromTopic(topics.get(1));
                to = TronAddress.fromTopic(topics.get(2));
                value = data;
            } else if (topics.size() == 1 && data.length() == 192) {
                // 少数老代币三个参数都没加 indexed，全部挤在 data 里
                from = TronAddress.fromTopic(data.substring(0, 64));
                to = TronAddress.fromTopic(data.substring(64, 128));
                value = data.substring(128);
            } else if (topics.size() == 4) {
                // 一般是 TRC721（NFT）的 Transfer：第 3 个 indexed 参数是 tokenId，不是金额。原样存，不猜
                problems[0]++;
                rel.unparsedLogs.add(unparsed(ctx, i, log, UnparsedLog.Reason.TRANSFER_4_TOPICS));
                return;
            } else {
                problems[1]++;
                rel.unparsedLogs.add(unparsed(ctx, i, log, UnparsedLog.Reason.TRANSFER_MALFORMED));
                return;
            }
            if (log.address() == null) {
                problems[1]++;
                rel.unparsedLogs.add(unparsed(ctx, i, log, UnparsedLog.Reason.TRANSFER_MALFORMED));
                return;
            }
            String token = TronAddress.hexToBase58(log.address());
            out.add(ctx.transfer(i, TransferType.TRC20, token, from, to, new BigInteger(value, 16)));
        } catch (IllegalArgumentException e) {
            problems[1]++;
            rel.unparsedLogs.add(unparsed(ctx, i, log, UnparsedLog.Reason.TRANSFER_MALFORMED));
        }
    }

    /**
     * 授权事件 Approval(owner, spender, value)。和 Transfer 一样有两种写法：标准的 owner、spender 带 indexed（3 个 topic，
     * 额度在 data）；少数老代币三个参数都在 data 里（1 个 topic，data 192 位）。4 个 topic 一般是 NFT 的授权（第 3 个是
     * NFT 编号，不是额度），格式对不上或地址不合法的，都原样进 unparsed_logs，不猜。
     */
    private static void approval(Ctx ctx, int i, Log log, Relations rel) {
        List<String> topics = log.topics();
        String data = strip0x(log.data() == null ? "" : log.data());
        if (topics.size() == 4) {
            rel.unparsedLogs.add(unparsed(ctx, i, log, UnparsedLog.Reason.APPROVAL_4_TOPICS));
            return;
        }
        try {
            String owner;
            String spender;
            String value;
            if (topics.size() == 3 && data.length() == 64) {
                owner = TronAddress.fromTopic(topics.get(1));
                spender = TronAddress.fromTopic(topics.get(2));
                value = data;
            } else if (topics.size() == 1 && data.length() == 192) {
                owner = TronAddress.fromTopic(data.substring(0, 64));
                spender = TronAddress.fromTopic(data.substring(64, 128));
                value = data.substring(128);
            } else {
                throw new IllegalArgumentException("参数个数或长度不对");
            }
            if (log.address() == null) {
                throw new IllegalArgumentException("没有发出事件的合约");
            }
            rel.approvals.add(new TokenApproval(ctx.blockNumber(), ctx.blockTimeMs(), ctx.txHash(), ctx.txIndex(), i,
                    TronAddress.hexToBase58(log.address()), owner, spender, new BigInteger(value, 16)));
        } catch (IllegalArgumentException e) {
            rel.unparsedLogs.add(unparsed(ctx, i, log, UnparsedLog.Reason.APPROVAL_MALFORMED));
        }
    }

    /**
     * USDT 黑名单事件：地址是 indexed 参数，在 topics[1]；DestroyedBlackFunds 的 data 是被销毁的余额（32 字节），
     * 另两种没有 data。格式和这个不一样（比如以太坊版那种地址放在 data 里的写法）就原样存，不猜。
     */
    private static void blacklistEvent(Ctx ctx, int i, Log log, BlacklistEvent.Kind kind, Relations rel) {
        String data = strip0x(log.data() == null ? "" : log.data());
        int expectedData = kind == BlacklistEvent.Kind.DESTROYED ? 64 : 0;
        try {
            if (log.topics().size() != 2 || data.length() != expectedData) {
                throw new IllegalArgumentException("格式不对");
            }
            String address = TronAddress.fromTopic(log.topics().get(1));
            BigInteger amount = kind == BlacklistEvent.Kind.DESTROYED ? new BigInteger(data, 16) : BigInteger.ZERO;
            rel.blacklistEvents.add(new BlacklistEvent(ctx.blockNumber(), ctx.blockTimeMs(), ctx.txHash(),
                    ctx.txIndex(), i, kind, address, amount));
        } catch (IllegalArgumentException e) {
            rel.unparsedLogs.add(unparsed(ctx, i, log, UnparsedLog.Reason.BLACKLIST_MALFORMED));
        }
    }

    private static UnparsedLog unparsed(Ctx ctx, int i, Log log, UnparsedLog.Reason reason) {
        String base58 = lenientBase58(log.address());
        return new UnparsedLog(ctx.blockNumber(), ctx.blockTimeMs(), ctx.txHash(), ctx.txIndex(), i, reason,
                base58 != null ? base58 : log.address(), log.topics(), log.data() == null ? "" : log.data());
    }

    /**
     * 内部转账。log_index = 这笔交易里全部内部交易金额的流水号：按回执 internal_transactions 的顺序，把每条内部交易的
     * 每个金额（同一条可以同时转 TRX 和多种 TRC10）依次编号，被回滚的、金额为 0 的、不算转账的也照样占号。
     * 这样以后过滤规则变了，同一笔金额的编号也不变；而且没有上限：合约自毁时会把它持有的每种 TRC10 都列进
     * 同一条内部交易，以前用「下标 × 10 + 金额序号」，超过 10 种就只能整块报错。
     */
    private static void internalTransfers(Ctx ctx, List<InternalTransaction> internals, List<Transfer> out,
                                          Map<String, Integer> nonTransfer) {
        int firstNumber = 0;
        for (int i = 0; i < internals.size(); i++) {
            InternalTransaction it = internals.get(i);
            int base = firstNumber;
            firstNumber += it.callValues().size(); // 先占号，下面任何 continue 都不影响后面的编号
            if (it.rejected()) {
                continue;
            }
            List<CallValue> values = it.callValues();
            boolean hasValue = values.stream().anyMatch(cv -> cv.amount() != 0);
            String note = it.note();
            if (note == null || !TRANSFER_NOTES.contains(note)) {
                if (note != null && NON_TRANSFER_NOTE_PREFIXES.stream().anyMatch(note::startsWith)) {
                    nonTransfer.merge(note, 1, Integer::sum);
                    continue;
                }
                if (!hasValue) {
                    continue; // 不认识的操作，但没有动钱
                }
                throw new IllegalStateException(ctx.where() + "：第 " + i + " 条内部交易的类型「" + note
                        + "」不认识，又带着金额，不知道是不是转账。宁可整块失败也不猜");
            }
            for (int j = 0; j < values.size(); j++) {
                CallValue cv = values.get(j);
                if (cv.amount() < 0) {
                    throw new IllegalStateException(ctx.where() + "：第 " + i + " 条内部交易金额是负数");
                }
                if (cv.amount() == 0) {
                    continue;
                }
                String token = (cv.tokenId() == null || cv.tokenId().isEmpty()) ? Transfer.TRX : trc10Id(cv.tokenId(), ctx);
                out.add(ctx.transfer(base + j, TransferType.INTERNAL, token,
                        required(it.callerAddress(), "内部交易发起方", ctx),
                        required(it.transferToAddress(), "内部交易接收方", ctx),
                        BigInteger.valueOf(cv.amount())));
            }
        }
    }

    private static TxSummary summary(Ctx ctx, Transaction tx, TransactionInfo info, boolean success) {
        Contract c = tx.contract();
        String target = switch (c) {
            case TransferContract t -> t.toAddress();
            case TransferAssetContract t -> t.toAddress();
            case TriggerSmartContract t -> t.contractAddress();
            case CreateSmartContract t -> info.contractAddress();
            case DelegateResourceContract t -> t.receiverAddress();
            case UnDelegateResourceContract t -> t.receiverAddress();
            case AccountCreateContract t -> t.accountAddress();
            case FreezeBalanceV2Contract t -> null;
            case FreezeBalanceContract t -> t.receiverAddress();
            case UnfreezeBalanceContract t -> t.receiverAddress();
            case UnfreezeBalanceV2Contract t -> null;
            case AccountPermissionUpdateContract t -> null;
            case OtherContract t -> null;
        };
        boolean schemeA = c instanceof OtherContract o && UNPARSED_TYPES_THAT_MOVE_VALUE.contains(o.type());
        String rawParams = schemeA ? ((OtherContract) c).rawParameter() : null;
        String rawReceipt = schemeA ? info.extraFieldsJson() : null;
        TransactionInfo.Resources r = info.resources();
        return new TxSummary(ctx.blockNumber(), ctx.blockTimeMs(), ctx.txHash(), ctx.txIndex(), c.type(),
                lenientBase58(c.ownerAddress()), lenientBase58(target), success, tx.contractRet(),
                info.feeSun(), r.energyUsageTotal(), r.energyFeeSun(), r.netUsage(), r.netFeeSun(), rawParams, rawReceipt,
                tx.memo());
    }

    /** 转账里的地址必须存在且合法，否则这条数据有问题，宁可让整块失败重试，也不写残缺数据。 */
    /** 有接收方、而且不是自己：这次质押或解除是代理给别人的。地址格式不对时交给 required 报错。 */
    private static boolean isDelegation(String ownerHex, String receiverHex) {
        if (receiverHex == null || receiverHex.isEmpty()) {
            return false;
        }
        String owner = lenientBase58(ownerHex);
        String receiver = lenientBase58(receiverHex);
        return owner == null || receiver == null || !owner.equals(receiver);
    }

    /**
     * 老式解除质押收回的数量：交易里没有，只在回执的 unfreeze_amount。成功的收回一定大于 0；
     * 缺了就让这个块失败重试，不写一个猜出来的 0。
     */
    private static long unfreezeAmount(TransactionInfo info, Ctx ctx) {
        long amount = 0;
        if (info.extraFieldsJson() != null) {
            try {
                amount = EXTRA_READER.readTree(info.extraFieldsJson()).path("unfreeze_amount").asLong(0);
            } catch (java.io.IOException e) {
                throw new IllegalStateException(ctx.where() + "：回执的特有字段不是 JSON", e);
            }
        }
        if (amount <= 0) {
            throw new IllegalStateException(ctx.where() + "：老式解除代理成功了，回执里却没有收回数量 unfreeze_amount");
        }
        return amount;
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper EXTRA_READER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** 合约执行时代理的一种内部交易：是代理还是收回、属于哪一版质押。 */
    record DelegationNote(boolean delegate, int stakeVersion) {
    }

    /** 合约执行时代理的内部交易：note 前缀 → 种类。后缀是资源名，见 {@link #CONTRACT_RESOURCES}。前缀互不包含。 */
    static final Map<String, DelegationNote> CONTRACT_DELEGATION_NOTES = Map.of(
            "delegateResourceOf", new DelegationNote(true, 2),
            "unDelegateResourceOf", new DelegationNote(false, 2),
            "freezeFor", new DelegationNote(true, 1),
            "unfreezeFor", new DelegationNote(false, 1));

    /** java-tron Program.convertResourceToString 的输出 → 表里的资源名。TronPower 只能给自己质押，成功的代理里不会出现。 */
    static final Map<String, String> CONTRACT_RESOURCES = Map.of("Energy", "ENERGY", "Bandwidth", "BANDWIDTH");

    /**
     * 合约执行时代理（java-tron Program.java 的 delegateResource、unDelegateResource、freeze、unfreeze）。
     * 内部交易的 caller 是合约自己（出借方），transferTo 是借用方，金额是代理或收回的质押数量
     * （unfreezeFor 是执行后实际收回的数量）。执行失败的会标成 rejected，跳过。
     * freezeFor / unfreezeFor 的接收方就是合约自己时是给自己质押，不算代理。
     * seq = 在回执内部交易列表里的下标 + 1（被跳过的也占号），同一笔交易里的多条代理靠它区分。
     */
    private static void contractDelegations(Ctx ctx, List<InternalTransaction> internals, Relations out) {
        for (int i = 0; i < internals.size(); i++) {
            InternalTransaction it = internals.get(i);
            String note = it.note();
            if (it.rejected() || note == null) {
                continue;
            }
            for (Map.Entry<String, DelegationNote> e : CONTRACT_DELEGATION_NOTES.entrySet()) {
                if (!note.startsWith(e.getKey())) {
                    continue;
                }
                String resource = CONTRACT_RESOURCES.get(note.substring(e.getKey().length()));
                if (resource == null) {
                    throw new IllegalStateException(ctx.where() + "：第 " + i + " 条内部交易「" + note
                            + "」成功了，资源类型却不认识");
                }
                String owner = required(it.callerAddress(), "代理的合约", ctx);
                String receiver = required(it.transferToAddress(), "借用方", ctx);
                DelegationNote kind = e.getValue();
                if (kind.stakeVersion() == 1 && owner.equals(receiver)) {
                    break; // 合约给自己质押
                }
                long amount = 0;
                for (CallValue cv : it.callValues()) {
                    if (cv.tokenId() == null || cv.tokenId().isEmpty()) {
                        amount += nonNegative(cv.amount(), ctx);
                    }
                }
                out.delegations.add(new ResourceDelegation(ctx.blockNumber(), ctx.blockTimeMs(), ctx.txHash(),
                        ctx.txIndex(), kind.delegate(), owner, receiver, resource, amount, false, 0, i + 1, true,
                        kind.stakeVersion()));
                break;
            }
        }
    }

    private static String required(String hex, String what, Ctx ctx) {
        if (hex == null) {
            throw new IllegalStateException(ctx.where() + "：缺少" + what + "地址");
        }
        try {
            return TronAddress.hexToBase58(hex);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(ctx.where() + "：" + what + "地址不合法: " + hex, e);
        }
    }

    /** 摘要里的地址只用于展示和统计，不合法时记为 null，不影响整块。 */
    private static String lenientBase58(String hex) {
        if (hex == null) {
            return null;
        }
        try {
            return TronAddress.hexToBase58(hex);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String strip0x(String s) {
        return s.startsWith("0x") || s.startsWith("0X") ? s.substring(2) : s;
    }
}
