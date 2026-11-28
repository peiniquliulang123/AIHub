package com.aihub.rag.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.aihub.rag.chat.RagChatService;
import com.aihub.rag.store.InMemoryRagStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/** 协议错误也必须是合法 JSON-RPC，不能以随机 id 或服务器异常掩盖错误。 */
class McpServerControllerTest {

    private final ObjectMapper json = new ObjectMapper();
    private final McpServerController controller = new McpServerController(mock(RagChatService.class),
            new InMemoryRagStore(), json);

    @Test
    void malformedJsonReturnsParseErrorWithNullId() throws Exception {
        var response = controller.handle("{");
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        var body = json.readTree(response.getBody());
        assertThat(body.path("id").isNull()).isTrue();
        assertThat(body.path("error").path("code").asInt()).isEqualTo(-32700);
    }

    @Test
    void invalidRequestAndUnknownMethodHaveDistinctErrors() throws Exception {
        var invalid = json.readTree(controller.handle("[]").getBody());
        assertThat(invalid.path("error").path("code").asInt()).isEqualTo(-32600);
        var missing = json.readTree(controller.handle("{\"jsonrpc\":\"2.0\",\"id\":17,\"method\":\"unknown\"}").getBody());
        assertThat(missing.path("id").asInt()).isEqualTo(17);
        assertThat(missing.path("error").path("code").asInt()).isEqualTo(-32601);
    }

    @Test
    void notificationsHaveNoBodyAndExplicitNullRequestIdsRemainNull() throws Exception {
        var notification = controller.handle("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        assertThat(notification.getStatusCode().value()).isEqualTo(202);
        assertThat(notification.getBody()).isNull();
        var ping = json.readTree(controller.handle("{\"jsonrpc\":\"2.0\",\"id\":null,\"method\":\"ping\"}").getBody());
        assertThat(ping.path("id").isNull()).isTrue();
        assertThat(ping.has("result")).isTrue();
    }
}
