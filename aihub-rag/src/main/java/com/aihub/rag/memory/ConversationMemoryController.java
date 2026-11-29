package com.aihub.rag.memory;

import java.util.List;
import java.util.Map;

import com.aihub.rag.store.RagStore;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Memory management uses the same /v1 API-key interceptor as the Agent and Runtime. */
@RestController
@RequestMapping("/v1/conversations/{conversationId}")
public class ConversationMemoryController {
    private final ConversationMemory memory;
    private final RagStore store;

    public ConversationMemoryController(ConversationMemory memory, RagStore store) {
        this.memory = memory;
        this.store = store;
    }

    public record PutMemory(String value) { }

    @GetMapping
    public ConversationMemory.Status status(@PathVariable String conversationId, @RequestParam String kbId) {
        requireKb(kbId);
        return memory.status(kbId, conversationId);
    }

    @GetMapping("/turns")
    public List<ConversationMemory.Turn> turns(@PathVariable String conversationId, @RequestParam String kbId,
                                              @RequestParam(defaultValue = "0") long afterSequence,
                                              @RequestParam(defaultValue = "20") int limit) {
        requireKb(kbId);
        return memory.turns(kbId, conversationId, afterSequence, limit);
    }

    @GetMapping("/memories")
    public List<ConversationMemory.Fact> facts(@PathVariable String conversationId, @RequestParam String kbId) {
        requireKb(kbId);
        return memory.facts(kbId, conversationId);
    }

    @PutMapping("/memories/{key}")
    public ConversationMemory.Fact put(@PathVariable String conversationId, @RequestParam String kbId,
                                       @PathVariable String key, @RequestBody PutMemory request) {
        requireKb(kbId);
        return memory.putFact(kbId, conversationId, key, request.value());
    }

    @DeleteMapping("/memories/{key}")
    public ResponseEntity<Void> delete(@PathVariable String conversationId, @RequestParam String kbId,
                                       @PathVariable String key) {
        requireKb(kbId);
        memory.deleteFact(kbId, conversationId, key);
        return ResponseEntity.noContent().build();
    }

    /** An explicit retry performs at most one bounded model call, just like a new completed turn. */
    @PostMapping("/maintenance")
    public ConversationMemory.Status maintain(@PathVariable String conversationId, @RequestParam String kbId) {
        requireKb(kbId);
        memory.maintain(kbId, conversationId);
        return memory.status(kbId, conversationId);
    }

    private void requireKb(String kbId) {
        store.kb(kbId).orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + kbId));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalidRequest(IllegalArgumentException failure) {
        return ResponseEntity.badRequest().body(Map.of("error", failure.getMessage()));
    }
}
