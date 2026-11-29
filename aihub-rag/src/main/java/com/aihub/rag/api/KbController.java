package com.aihub.rag.api;

import java.util.List;
import java.util.Map;

import com.aihub.rag.ingest.IngestionService;
import com.aihub.rag.kb.Document;
import com.aihub.rag.kb.KnowledgeBase;
import com.aihub.rag.store.RagStore;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 知识库管理 API：
 * <pre>
 *   POST /v1/kb                          创建知识库
 *   GET  /v1/kb/{kbId}                   知识库详情（含文档列表）
 *   POST /v1/kb/{kbId}/documents/text    纯文本文档入库（异步）
 *   POST /v1/kb/{kbId}/documents         文件入库（multipart，PDF/Word/TXT/MD）
 *   GET  /v1/kb/{kbId}/documents/{docId} 文档入库状态
 *   POST /v1/kb/{kbId}/documents/{docId}/retry 使用持久化原始资料重试
 * </pre>
 */
@RestController
@RequestMapping("/v1/kb")
public class KbController {

    private final RagStore store;
    private final IngestionService ingestionService;

    public KbController(RagStore store, IngestionService ingestionService) {
        this.store = store;
        this.ingestionService = ingestionService;
    }

    public record KbView(String id, String name, List<DocView> documents) {
    }

    public record DocView(String id, String name, String status, String error, int chunkCount) {
    }

    @GetMapping
    public List<KnowledgeBase> list() {
        return store.knowledgeBases();
    }

    @PostMapping
    public KnowledgeBase create(@RequestBody CreateKbReq req) {
        return store.createKb(req.name());
    }

    @GetMapping("/{kbId}")
    public KbView detail(@PathVariable String kbId) {
        KnowledgeBase kb = store.kb(kbId)
                .orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + kbId));
        List<DocView> docs = store.docsOfKb(kbId).stream()
                .map(KbController::toView)
                .toList();
        return new KbView(kb.id(), kb.name(), docs);
    }

    @PostMapping("/{kbId}/documents/text")
    public DocView addText(@PathVariable String kbId, @RequestBody AddDocTextReq req) {
        requireKb(kbId);
        if (req.content() == null || req.content().isBlank()) {
            throw new IllegalArgumentException("content 不能为空");
        }
        Document doc = store.createDoc(kbId,
                req.title() == null || req.title().isBlank() ? "未命名文档" : req.title());
        ingestionService.submitText(doc, req.content());
        return toView(doc);
    }

    @PostMapping(value = "/{kbId}/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public DocView addFile(@PathVariable String kbId,
                           @RequestParam("file") MultipartFile file) throws java.io.IOException {
        requireKb(kbId);
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("文件不能为空");
        }
        Document doc = store.createDoc(kbId, file.getOriginalFilename());
        ingestionService.submitFile(doc, file.getBytes());
        return toView(doc);
    }

    @GetMapping("/{kbId}/documents/{docId}")
    public DocView docStatus(@PathVariable String kbId, @PathVariable String docId) {
        Document doc = store.doc(docId)
                .filter(d -> d.kbId().equals(kbId))
                .orElseThrow(() -> new IllegalArgumentException("文档不存在: " + docId));
        return toView(doc);
    }

    @PostMapping("/{kbId}/documents/{docId}/retry")
    public DocView retry(@PathVariable String kbId, @PathVariable String docId) {
        Document doc = store.doc(docId).filter(d -> d.kbId().equals(kbId))
                .orElseThrow(() -> new IllegalArgumentException("文档不存在: " + docId));
        ingestionService.retry(doc);
        return toView(store.doc(docId).orElseThrow());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Object> invalid(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(Map.of("error", error.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Object> conflict(IllegalStateException error) {
        return ResponseEntity.status(409).body(Map.of("error", error.getMessage()));
    }

    private void requireKb(String kbId) {
        store.kb(kbId).orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + kbId));
    }

    private static DocView toView(Document doc) {
        return new DocView(doc.id(), doc.name(), doc.status().name(), doc.error(), doc.chunkCount());
    }
}
