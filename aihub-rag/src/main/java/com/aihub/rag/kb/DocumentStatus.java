package com.aihub.rag.kb;

/** 文档状态机：UPLOADED -> PARSING -> CHUNKING -> EMBEDDING -> INDEXING -> READY / FAILED */
public enum DocumentStatus {
    UPLOADED, PARSING, CHUNKING, EMBEDDING, INDEXING, READY, FAILED
}
