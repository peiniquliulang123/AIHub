package com.aihub.rag.kb;

import java.time.Instant;

/** 知识库文档（含入库状态） */
public record Document(String id, String kbId, String name, DocumentStatus status,
                       String error, int chunkCount, Instant createdAt, Instant updatedAt) {
}
