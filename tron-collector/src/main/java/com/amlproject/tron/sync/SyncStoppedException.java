package com.amlproject.tron.sync;

/** sync 主动停下：继续跑会写出错的数据，或者重试已经没用，需要人看。消息里写清原因和下一步。 */
public class SyncStoppedException extends RuntimeException {

    public SyncStoppedException(String message) {
        super(message);
    }

    public SyncStoppedException(String message, Throwable cause) {
        super(message, cause);
    }
}
