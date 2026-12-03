package com.amlproject.tron.sync;

import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.HistoryCoverage;
import com.amlproject.tron.store.ClickHouseClient;
import com.amlproject.tron.sync.SyncFakes.FakeChain;
import com.amlproject.tron.sync.SyncFakes.FakeTicker;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;

/** 不连真库：ClickHouse 连不上时，sink 的每个方法都要报「库暂时不可用」，sync 才会等一会儿重试而不是直接退出。 */
class ClickHouseSinkTest {

    @Test
    void anUnreachableClickHouseIsReportedAsTemporarilyUnavailable() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort(); // 拿一个空闲端口再关掉：连上去一定被拒
        }
        ClickHouseClient ch = new ClickHouseClient(new ClickHouseClient.Settings("http://127.0.0.1:" + port, "default",
                null, "tron_unreachable", Duration.ofSeconds(2), Duration.ofSeconds(2)));
        FakeChain chain = new FakeChain(new FakeTicker(), 100);
        BlockWithReceipts b = BlockWithReceipts.of(chain.block(100), FakeChain.receipts(100, true));
        PrintStream out = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        try (ClickHouseSink sink = new ClickHouseSink(ch, "test-source", HistoryCoverage.FULL, () -> { }, out)) {
            assertThrows(StoreUnavailableException.class, () -> sink.write(List.of(b)));
            assertThrows(StoreUnavailableException.class, () -> sink.committed(0, 10));
            assertThrows(StoreUnavailableException.class, sink::maxCommitted);
            assertThrows(StoreUnavailableException.class, sink::minCommitted);
        } finally {
            ch.close();
        }
    }
}
