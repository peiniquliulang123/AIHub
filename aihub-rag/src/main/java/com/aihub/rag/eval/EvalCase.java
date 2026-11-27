package com.aihub.rag.eval;

import java.util.List;

/**
 * 单条评测用例：goldenChunkIds 为标注的应命中切片（生成问题时记录来源切片）。
 */
public record EvalCase(String id, String question, List<String> goldenChunkIds,
                       List<String> goldenDocIds, String tag, String goldenAnswer) {
}
