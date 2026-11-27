package com.aihub.rag.ingest;

import java.util.ArrayList;
import java.util.List;

import com.aihub.rag.config.RagProperties;

import org.springframework.stereotype.Component;

/**
 * 结构化切片器：
 * <ul>
 *   <li>识别 Markdown 标题（# ~ ######），维护标题路径作为切片上下文（引用溯源展示用）</li>
 *   <li>按标题分节；单节超过 chunkSizeChars 时滑动窗口切分，窗口间保留 overlap</li>
 *   <li>标题路径从属于文档名作根，保证无标题文档也有稳定溯源路径</li>
 * </ul>
 *
 * <p>父子块（检索子块、回填父块上下文）在当前版本以「标题路径」近似实现，
 * 完整父子结构列为演进项（见 README 实现状态）。
 */
@Component
public class Chunker {

    private final RagProperties properties;

    public Chunker(RagProperties properties) {
        this.properties = properties;
    }

    /** 切片草稿（id 等由入库服务分配） */
    public record ChunkDraft(String titlePath, String text) {
    }

    public List<ChunkDraft> chunk(String docName, String fullText) {
        var rag = properties.effectiveRag();
        int size = Math.max(100, rag.chunkSizeChars());
        int overlap = Math.min(Math.max(0, rag.chunkOverlapChars()), size / 2);

        List<ChunkDraft> drafts = new ArrayList<>();
        String[] headingPath = new String[7]; // 1~6 级标题栈
        String root = docName == null ? "" : docName.strip();

        StringBuilder section = new StringBuilder();
        String sectionTitle = root;

        String[] lines = fullText.replace("\r\n", "\n").split("\n");
        for (String rawLine : lines) {
            String line = rawLine.strip();
            int hashes = headingLevel(line);
            if (hashes > 0) {
                // 标题行：先收尾当前节，再更新标题栈
                emitSection(drafts, sectionTitle, section, size, overlap);
                headingPath[hashes] = line.substring(hashes).strip();
                for (int i = hashes + 1; i <= 6; i++) {
                    headingPath[i] = null;
                }
                sectionTitle = joinPath(root, headingPath, hashes);
            } else {
                if (!line.isEmpty()) {
                    section.append(line).append('\n');
                }
                if (section.length() >= size) {
                    emitSection(drafts, sectionTitle, section, size, overlap);
                }
            }
        }
        emitSection(drafts, sectionTitle, section, size, overlap);
        return drafts;
    }

    /** 单节出片：整节不超限则一片；超限滑动窗口切分（带 overlap） */
    private void emitSection(List<ChunkDraft> drafts, String titlePath,
                             StringBuilder section, int size, int overlap) {
        String text = section.toString().strip();
        section.setLength(0);
        if (text.isEmpty()) {
            return;
        }
        if (text.length() <= size) {
            drafts.add(new ChunkDraft(titlePath, text));
            return;
        }
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(text.length(), start + size);
            drafts.add(new ChunkDraft(titlePath, text.substring(start, end).strip()));
            if (end == text.length()) {
                break;
            }
            start += size - overlap;
        }
    }

    private int headingLevel(String line) {
        if (line.isEmpty() || line.charAt(0) != '#') {
            return 0;
        }
        int h = 0;
        while (h < line.length() && line.charAt(h) == '#') {
            h++;
        }
        // 仅识别 "#+空格+文字" 的 Markdown 标题；##### 全是井号的行不算
        if (h >= 1 && h <= 6 && h < line.length() && line.charAt(h) == ' ') {
            return h;
        }
        return 0;
    }

    private String joinPath(String root, String[] headingPath, int level) {
        StringBuilder sb = new StringBuilder(root == null ? "" : root);
        for (int i = 1; i <= level; i++) {
            if (headingPath[i] != null) {
                if (sb.length() > 0) {
                    sb.append(" > ");
                }
                sb.append(headingPath[i]);
            }
        }
        return sb.toString();
    }
}
