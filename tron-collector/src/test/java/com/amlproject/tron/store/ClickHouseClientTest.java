package com.amlproject.tron.store;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 不连真库：官方客户端的默认值里，有我们必须改掉的。 */
class ClickHouseClientTest {

    /**
     * 服务器收下了请求、却没回应就断开（等同于「服务器已经执行完，回应在路上丢了」）。官方客户端默认会自动再发 3 次，
     * 一条 INSERT 就可能写进 4 份（实测）。我们关掉了自动重发：只能看到 1 次连接，并且报错交给上一层处理。
     */
    @Test
    void aRequestWhoseReplyIsLostIsNotResentAutomatically() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        try (ServerSocket server = new ServerSocket(0)) {
            Thread t = Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try (Socket s = server.accept()) {
                        InputStream in = s.getInputStream();
                        in.read(new byte[8192]);       // 收下请求
                        requests.incrementAndGet();
                    } catch (Exception e) {
                        return;                       // 关服务器时 accept 抛异常，结束
                    }                                 // 不回应，直接断开
                }
            });
            try (ClickHouseClient ch = new ClickHouseClient(new ClickHouseClient.Settings(
                    "http://127.0.0.1:" + server.getLocalPort(), "default", null, "tron_test",
                    Duration.ofSeconds(2), Duration.ofSeconds(5)))) {
                ClickHouseException e = assertThrows(ClickHouseException.class, () -> ch.execute("SELECT 1"));
                assertEquals(0, e.code(), "没有服务器错误码：连接问题");
            }
            server.close();
            t.join(2000);
        }
        assertEquals(1, requests.get(), "只发了 1 次，没有自动重发");
    }
}
