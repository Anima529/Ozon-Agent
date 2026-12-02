package com.ozonagent.reasoning;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NervGateReasoningClientTest {
    /**
     * 让本地供应商收到请求后保持连接，验证 SDK 使用配置的超时，且工作台能区分超时和连接中断。
     *
     * @throws IOException 本机测试端口无法监听
     */
    @Test
    void reportsConfiguredTimeoutWhileWaitingForReply() throws IOException {
        HttpServer provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CountDownLatch releaseResponse = new CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        provider.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                requests.incrementAndGet();
                releaseResponse.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        provider.start();

        try {
            String baseUrl = "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1";
            NervGateReasoningClient client = new NervGateReasoningClient(baseUrl, "fixture", "local", 1);
            ResponseStatusException failure = assertThrows(ResponseStatusException.class,
                    () -> client.complete("成图质检", "审核成图", "测试素材", List.of()));

            assertEquals(HttpStatus.GATEWAY_TIMEOUT, failure.getStatusCode());
            assertTrue(failure.getReason().contains("成图质检结果超时（本地超时设置 1 秒）"));
            assertEquals(1, requests.get());
        } finally {
            releaseResponse.countDown();
            provider.stop(0);
        }
    }
}
