package com.aihub.rag.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.aihub.rag.store.JdbcRecordStore;

import org.springframework.stereotype.Component;

/**
 * 多轮对话记忆：conversationId -> 消息列表（窗口截断）。
 *
 * <p>消息窗口保存在 SQL 中，按用户轮次截窗，保留 system 首条及最近完整轮次。
 * 超窗摘要压缩（滚动 summary）与长期向量记忆为演进项（见 README 实现状态）。
 */
@Component
public class ConversationStore {

    private static final int WINDOW = 14; // 除 system 外保留的最近消息数
    private static final String RECORD_TYPE = "conversation";

    private record Conversation(String kbId, List<Map<String, Object>> messages) { }

    private final JdbcRecordStore records;

    public ConversationStore(JdbcRecordStore records) {
        this.records = records;
    }

    /** 载入会话并追加新用户消息；新会话自动初始化 system 提示词 */
    public List<Map<String, Object>> load(String conversationId, String kbId, String userMessage) {
        List<Map<String, Object>> messages = new ArrayList<>();
        if (conversationId != null) {
            Conversation existing = records.find(RECORD_TYPE, conversationId, Conversation.class).orElse(null);
            if (existing != null) {
                if (!existing.kbId().equals(kbId)) {
                    throw new IllegalArgumentException("conversationId 属于其他知识库，请创建新会话");
                }
                messages.addAll(existing.messages());
            }
        }
        if (messages.isEmpty()) {
            messages.add(Map.of("role", "system", "content", systemPrompt(kbId)));
        }
        messages.add(Map.of("role", "user", "content", userMessage));
        return trim(messages);
    }

    /** 回写会话（截窗后保存） */
    public void save(String conversationId, String kbId, List<Map<String, Object>> messages) {
        Conversation conversation = new Conversation(kbId, trim(new ArrayList<>(messages)));
        if (records.insertIfAbsent(RECORD_TYPE, conversationId, conversation)) {
            return;
        }
        Conversation existing = records.find(RECORD_TYPE, conversationId, Conversation.class).orElseThrow();
        if (!existing.kbId().equals(kbId)) {
            throw new IllegalArgumentException("conversationId 属于其他知识库，请创建新会话");
        }
        records.put(RECORD_TYPE, conversationId, conversation);
    }

    public String newConversationId() {
        return UUID.randomUUID().toString();
    }

    private List<Map<String, Object>> trim(List<Map<String, Object>> messages) {
        if (messages.size() <= WINDOW + 1) {
            return messages;
        }
        int cutoff = messages.size() - WINDOW;
        int lastUser = 1;
        for (int i = 1; i < messages.size(); i++) {
            if ("user".equals(messages.get(i).get("role"))) {
                lastUser = i;
                if (i >= cutoff) {
                    break;
                }
            }
        }
        // 从 user 边界裁剪，避免把 tool 结果留在窗口开头、丢掉对应的 assistant.tool_calls。
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(messages.get(0));
        out.addAll(messages.subList(lastUser, messages.size()));
        return out;
    }

    private String systemPrompt(String kbId) {
        return "你是企业运维智能助手。你可以调用工具获取信息："
                + "kb_search 用于检索企业知识库（设备手册、安全规程、备件与巡检规范等），"
                + "get_today_inspection 仅提供静态巡检演示数据，不能据此推断实时状态；"
                + "count_kb_documents 用于统计知识库文档。"
                + "当前知识库 ID 为 " + kbId + "。"
                + "回答时：先调用工具获取事实，再组织回答；回答需简明、可执行；"
                + "引用知识库内容时注明来源小节。不要编造工具未返回的信息。";
    }
}
