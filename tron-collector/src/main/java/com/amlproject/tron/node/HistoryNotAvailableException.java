package com.amlproject.tron.node;

/**
 * 数据源<b>永远</b>给不了这段数据：比如服务商没有某段历史的回执，或者创世块本来就没有回执。
 *
 * <p>和 {@link IncompleteDataException} 正相反：那个是「稍后重试就会有」，这个是「重试多少次都没有」。
 * 分开是为了回填时不会在这种块上无限重试卡死，而是停下来告诉人：这段历史要换数据源。
 */
public class HistoryNotAvailableException extends NodeException {
    public HistoryNotAvailableException(String message) {
        super(message);
    }
}
