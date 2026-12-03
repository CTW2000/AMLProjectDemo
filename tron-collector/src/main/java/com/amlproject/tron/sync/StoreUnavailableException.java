package com.amlproject.tron.sync;

/** 库暂时不可用（连不上、超时、服务端出错）。稍等后用同一批整批重写即可，写到一半的残留由下一次写入清掉。 */
public class StoreUnavailableException extends RuntimeException {

    public StoreUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
