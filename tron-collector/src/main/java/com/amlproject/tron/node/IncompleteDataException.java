package com.amlproject.tron.node;

/**
 * 节点返回的数据不完整：块还不在这台节点上、批量取块少了块、回执数和交易数对不上……
 *
 * <p>和一般的 {@link NodeException} 分开，是因为它通常是暂时的（服务商后端有多台节点，高度略有差异），
 * 调用方应该等一会儿重试这个块，而<b>绝不能</b>把它当成「这个块没有数据」写进数据库，否则就是静默丢账。
 *
 * <p>已知「永远不会有」的情况（数据源没有这段历史、创世块）抛的是 {@link HistoryNotAvailableException}，不是这个。
 * 回填时同一个块重试多次仍是这个异常，也应该停下来告警，而不是无限重试。
 */
public class IncompleteDataException extends NodeException {
    public IncompleteDataException(String message) {
        super(message);
    }
}
