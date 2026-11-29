package com.aihub.rag.support;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.aihub.rag.memory.ContextAssembler;
import com.aihub.rag.memory.ConversationMemory;
import com.fasterxml.jackson.databind.ObjectMapper;

/** State-machine fixtures isolate memory providers; integration tests exercise the actual SQL owner. */
public final class TestMemory {
    private TestMemory() { }

    public static ConversationMemory empty() {
        ConversationMemory memory = mock(ConversationMemory.class);
        when(memory.context(anyString(), anyString(), anyString()))
                .thenReturn(ConversationMemory.Context.empty());
        return memory;
    }

    public static ContextAssembler contexts(ObjectMapper mapper) {
        return new ContextAssembler(mapper, 32768, 4096, 4000);
    }
}
