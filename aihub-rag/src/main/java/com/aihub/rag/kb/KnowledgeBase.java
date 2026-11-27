package com.aihub.rag.kb;

import java.time.Instant;

/** 知识库 */
public record KnowledgeBase(String id, String name, Instant createdAt) {
}
