package com.aihub.rag.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * 多轮对话记忆：conversationId -> 消息列表（窗口截断）。
 *
 * <p>当前实现：内存 + 滑动窗口（保留 system 首条 + 最近 N 条）。
 * 超窗摘要压缩（滚动 summary）与长期向量记忆为演进项（见 README 实现状态）。
 */
@Component
public class ConversationStore {

    private static final int WINDOW = 14; // 除 system 外保留的最近消息数

    private final Map<String, List<Map<String, Object>>> conversations = new ConcurrentHashMap<>();

    /** 载入会话并追加新用户消息；新会话自动初始化 system 提示词 */
    public List<Map<String, Object>> load(String conversationId, String kbId, String userMessage) {
        List<Map<String, Object>> messages = new ArrayList<>();
        if (conversationId != null) {
            List<Map<String, Object>> existing = conversations.get(conversationId);
            if (existing != null) {
                messages.addAll(existing);
            }
        }
        if (messages.isEmpty()) {
            messages.add(Map.of("role", "system", "content", systemPrompt(kbId)));
        }
        messages.add(Map.of("role", "user", "content", userMessage));
        return trim(messages);
    }

    /** 回写会话（截窗后保存） */
    public void save(String conversationId, List<Map<String, Object>> messages) {
        conversations.put(conversationId, trim(new ArrayList<>(messages)));
    }

    public String newConversationId() {
        return UUID.randomUUID().toString();
    }

    private List<Map<String, Object>> trim(List<Map<String, Object>> messages) {
        if (messages.size() <= WINDOW + 1) {
            return messages;
        }
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(messages.get(0)); // system 常驻
        out.addAll(messages.subList(messages.size() - WINDOW, messages.size()));
        return out;
    }

    private String systemPrompt(String kbId) {
        return "你是企业运维智能助手。你可以调用工具获取信息："
                + "kb_search 用于检索企业知识库（设备手册、安全规程、备件与巡检规范等），"
                + "get_today_inspection 用于查询今日巡检情况，count_kb_documents 用于统计知识库文档。"
                + "当前知识库 ID 为 " + kbId + "。"
                + "回答时：先调用工具获取事实，再组织回答；回答需简明、可执行；"
                + "引用知识库内容时注明来源小节。不要编造工具未返回的信息。";
    }
}
