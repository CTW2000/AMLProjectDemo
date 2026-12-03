package com.amlproject.tron.store;

/**
 * ClickHouse 执行失败：连不上、SQL 报错、写入被拒。
 *
 * <p>注意：一条 INSERT 失败时，ClickHouse 可能已经提交了其中一部分（数据被切成多个块或跨了分区时，前面的块先落盘；
 * 实测见阶段 2 文档）。所以调用方不能假设「失败 = 什么都没写」，要靠 {@link ClickHouseWriter} 的清理步骤兜底。
 */
public class ClickHouseException extends RuntimeException {

    private final int code;

    /** @param code ClickHouse 的错误码（响应头 X-ClickHouse-Exception-Code）；连不上等没有错误码时为 0 */
    public ClickHouseException(String message, int code, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public ClickHouseException(String message, int code) {
        this(message, code, null);
    }

    public int code() {
        return code;
    }
}
