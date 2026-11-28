package com.aihub.rag.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.aihub.rag.config.RagProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

/** HTTP 200 + 正文片段不等于完整流，必须观察到上游终止标记。 */
class GatewayStreamTest {
    @Test
    void eofWithoutDoneCannotBeReportedAsSuccessfulAnswer() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            boolean complete = exchange.getRequestHeaders().getFirst("Authorization").endsWith("complete");
            String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"正文\"}}]}\n\n"
                    + (complete ? "data: [DONE]\n\n" : "");
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            List<String> deltas = new ArrayList<>();
            var incomplete = new GatewayChatClient(new RagProperties(null,
                    new RagProperties.Gateway(url, "truncated", "qwen-plus"), null, null, null), new ObjectMapper());
            assertThrows(IllegalStateException.class, () -> incomplete.streaming(Map.of(), deltas::add));
            assertThat(deltas).hasSize(1);
            var complete = new GatewayChatClient(new RagProperties(null,
                    new RagProperties.Gateway(url, "complete", "qwen-plus"), null, null, null), new ObjectMapper());
            deltas.clear();
            complete.streaming(Map.of(), deltas::add);
            assertThat(deltas).hasSize(1);
        } finally {
            server.stop(0);
        }
    }
}
