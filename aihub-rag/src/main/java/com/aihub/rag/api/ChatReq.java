package com.aihub.rag.api;

/** 知识库对话请求 */
public record ChatReq(String question, Boolean stream) {

    public boolean streamOrDefault() {
        return Boolean.TRUE.equals(stream);
    }
}
