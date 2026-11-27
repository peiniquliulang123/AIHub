package com.aihub.rag.ingest;

import java.io.InputStream;

import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.Parser;
import org.apache.tika.sax.BodyContentHandler;

import org.springframework.stereotype.Component;

/**
 * 文档解析门面：Tika 自动探测格式（PDF/Word/Markdown/TXT 等），统一抽取纯文本。
 */
@Component
public class DocumentParser {

    private static final int MAX_TEXT_CHARS = 20 * 1024 * 1024; // 20MB 文本上限

    private final AutoDetectParser parser = new AutoDetectParser();

    public String parse(InputStream in) {
        BodyContentHandler handler = new BodyContentHandler(MAX_TEXT_CHARS);
        Metadata metadata = new Metadata();
        ParseContext context = new ParseContext();
        context.set(Parser.class, parser);
        try {
            parser.parse(in, handler, metadata, context);
            return handler.toString();
        } catch (Exception e) {
            throw new IllegalStateException("文档解析失败: " + e.getMessage(), e);
        }
    }
}
