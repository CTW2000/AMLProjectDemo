package com.amlproject.tron.node;

/** 访问节点失败（重试用尽后抛出），消息里说明原因和可能的处理办法。 */
public class NodeException extends RuntimeException {
    public NodeException(String message) {
        super(message);
    }

    public NodeException(String message, Throwable cause) {
        super(message, cause);
    }
}
