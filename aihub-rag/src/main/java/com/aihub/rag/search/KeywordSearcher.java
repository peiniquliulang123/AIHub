package com.aihub.rag.search;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.lucene.analysis.cn.smart.SmartChineseAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.SearcherManager;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;

import com.aihub.rag.kb.Chunk;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Component;

/**
 * 关键词检索（BM25）：内嵌 Lucene + SmartCN 中文分词，按知识库维护独立索引。
 *
 * <p>BM25 强项是精确词匹配（设备型号、告警代码等专有名词），与向量语义召回互补。
 * 部署阶段如需分布式/共享索引，切换 Elasticsearch 实现（同为 Lucene BM25 语义），
 * 本类对外方法签名不变。
 */
@Component
public class KeywordSearcher {

    private static final Logger log = LoggerFactory.getLogger(KeywordSearcher.class);

    private final SmartChineseAnalyzer analyzer = new SmartChineseAnalyzer();
    private final Map<String, Kernel> kernels = new ConcurrentHashMap<>();

    /** 按文档原子替换索引（重入库幂等） */
    public void replaceDoc(String kbId, String docId, List<Chunk> chunks, String docName) {
        try {
            Kernel kernel = kernel(kbId);
            synchronized (kernel) {
                kernel.writer().deleteDocuments(new Term("docId", docId));
                for (Chunk chunk : chunks) {
                    Document doc = new Document();
                    doc.add(new StringField("chunkId", chunk.id(), Field.Store.YES));
                    doc.add(new StringField("docId", docId, Field.Store.YES));
                    doc.add(new TextField("text", chunk.text(), Field.Store.YES));
                    doc.add(new StoredField("titlePath", chunk.titlePath()));
                    doc.add(new StoredField("docName", docName == null ? "" : docName));
                    kernel.writer().addDocument(doc);
                }
                kernel.writer().commit();
                kernel.searcherManager().maybeRefreshBlocking();
            }
        } catch (IOException e) {
            throw new IllegalStateException("关键词索引写入失败: " + e.getMessage(), e);
        }
    }

    public void removeDoc(String kbId, String docId) {
        try {
            Kernel kernel = kernels.get(kbId);
            if (kernel == null) {
                return;
            }
            synchronized (kernel) {
                kernel.writer().deleteDocuments(new Term("docId", docId));
                kernel.writer().commit();
                kernel.searcherManager().maybeRefreshBlocking();
            }
        } catch (IOException e) {
            throw new IllegalStateException("关键词索引删除失败: " + e.getMessage(), e);
        }
    }

    /** BM25 检索：查询分词后 OR 组合（SmartCN 对查询与文档同源分词，保证召回一致） */
    public List<ScoredId> search(String kbId, String query, int topK) {
        Kernel kernel = kernels.get(kbId);
        if (kernel == null) {
            return List.of();
        }
        List<String> terms = analyze(query);
        if (terms.isEmpty()) {
            return List.of();
        }
        BooleanQuery.Builder builder = new BooleanQuery.Builder();
        for (String term : terms) {
            builder.add(new TermQuery(new Term("text", term)), BooleanClause.Occur.SHOULD);
        }
        Query q = builder.build();
        try {
            IndexSearcher searcher = kernel.searcherManager().acquire();
            try {
                TopDocs topDocs = searcher.search(q, topK);
                List<ScoredId> out = new ArrayList<>();
                int rank = 1;
                for (ScoreDoc sd : topDocs.scoreDocs) {
                    Document doc = searcher.storedFields().document(sd.doc);
                    out.add(new ScoredId(doc.get("chunkId"), sd.score, rank++));
                }
                return out;
            } finally {
                kernel.searcherManager().release(searcher);
            }
        } catch (IOException e) {
            log.warn("关键词检索失败: {}", e.getMessage());
            return List.of();
        }
    }

    private List<String> analyze(String query) {
        List<String> terms = new ArrayList<>();
        try (var tokenStream = analyzer.tokenStream("", query)) {
            CharTermAttribute attr = tokenStream.addAttribute(CharTermAttribute.class);
            tokenStream.reset();
            while (tokenStream.incrementToken()) {
                terms.add(attr.toString());
            }
            tokenStream.end();
        } catch (IOException e) {
            log.warn("查询分词失败: {}", e.getMessage());
        }
        return dedup(terms);
    }

    private List<String> dedup(List<String> terms) {
        Map<String, Boolean> seen = new HashMap<>();
        List<String> out = new ArrayList<>();
        for (String t : terms) {
            if (t.isBlank()) {
                continue;
            }
            if (seen.putIfAbsent(t, Boolean.TRUE) == null) {
                out.add(t);
            }
        }
        return out;
    }

    private synchronized Kernel kernel(String kbId) {
        return kernels.computeIfAbsent(kbId, k -> {
            try {
                ByteBuffersDirectory dir = new ByteBuffersDirectory();
                IndexWriter writer = new IndexWriter(dir, new IndexWriterConfig(analyzer));
                SearcherManager manager = new SearcherManager(writer, null);
                return new Kernel(dir, writer, manager);
            } catch (IOException e) {
                throw new IllegalStateException("关键词索引初始化失败", e);
            }
        });
    }

    /** 每个知识库一套内核：内存目录 + 写入器 + 查询管理器 */
    private record Kernel(ByteBuffersDirectory directory, IndexWriter writer, SearcherManager searcherManager) {
    }
}
