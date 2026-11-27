package com.aihub.rag.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.aihub.rag.config.RagProperties;

/**
 * 结构化切片验证：标题路径、分节数量、滑动窗口尺寸约束。
 */
class ChunkerTest {

    private final Chunker chunker = new Chunker(new RagProperties(null, null, null, null, null)); // 默认参数

    @Test
    void markdownHeadingsBecomeTitlePaths() {
        String doc = """
                # 工厂设备运维手册

                ## 告警代码速查

                E203 是冷却水泵过流告警，处理时先查进水口。

                ### E203 处理步骤

                1. HMI 确认告警级别
                2. 检查水泵进水口
                3. 测量电机三相电流

                ## 工单规范

                运维工单必须在告警确认后 15 分钟内创建。
                """;
        List<Chunker.ChunkDraft> drafts = chunker.chunk("设备运维样例", doc);

        assertTrue(drafts.size() >= 3, "至少按节切成 3 片，实际 " + drafts.size());
        assertTrue(drafts.get(0).titlePath().startsWith("设备运维样例"), "标题路径应以文档名为根");
        assertTrue(drafts.stream().anyMatch(d -> d.titlePath().contains("告警代码速查")));
        assertTrue(drafts.stream().anyMatch(d -> d.titlePath().contains("E203 处理步骤")
                && d.titlePath().contains("告警代码速查")), "子标题路径应包含父级");
        assertTrue(drafts.stream().allMatch(d -> !d.text().isBlank()));
    }

    @Test
    void longSectionSlidesWithOverlap() {
        StringBuilder longText = new StringBuilder("## 很长的章节\n\n");
        for (int i = 0; i < 200; i++) {
            longText.append("这是第").append(i).append("句测试内容，用于把这一节撑到超过切片上限。");
        }
        List<Chunker.ChunkDraft> drafts = chunker.chunk("长文档", longText.toString());

        assertTrue(drafts.size() > 1, "超长节应切成多片");
        for (Chunker.ChunkDraft d : drafts) {
            assertTrue(d.text().length() <= 600, "切片不应超过 chunkSizeChars，实际 " + d.text().length());
        }
        // 相邻窗口应保留 overlap：第 2 片开头应出现在第 1 片尾部之前的内容里
        String first = drafts.get(0).text();
        String second = drafts.get(1).text();
        String overlapHead = second.substring(0, Math.min(30, second.length()));
        assertTrue(first.contains(overlapHead) || second.length() < 30,
                "相邻切片应有重叠区域");
    }

    @Test
    void plainTextWithoutHeadingsUsesDocName() {
        List<Chunker.ChunkDraft> drafts = chunker.chunk("纯文本", "只有一段没有标题的内容。");
        assertEquals(1, drafts.size());
        assertEquals("纯文本", drafts.get(0).titlePath());
    }
}
