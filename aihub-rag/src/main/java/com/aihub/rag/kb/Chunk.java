package com.aihub.rag.kb;

/** 文档切片：titlePath 为所属标题路径（引用溯源时展示层级上下文） */
public record Chunk(String id, String docId, String kbId, String titlePath, String text) {
}
