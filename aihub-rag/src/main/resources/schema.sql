CREATE TABLE IF NOT EXISTS knowledge_base (
    id VARCHAR(64) PRIMARY KEY,
    name TEXT,
    created_at_ms BIGINT NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS document (
    id VARCHAR(64) PRIMARY KEY,
    kb_id VARCHAR(64) NOT NULL,
    name TEXT,
    status VARCHAR(32) NOT NULL,
    error_message TEXT,
    chunk_count INT NOT NULL DEFAULT 0,
    created_at_ms BIGINT NOT NULL,
    updated_at_ms BIGINT NOT NULL,
    FOREIGN KEY (kb_id) REFERENCES knowledge_base(id)
);

CREATE TABLE IF NOT EXISTS document_source (
    doc_id VARCHAR(64) PRIMARY KEY,
    source_type VARCHAR(8) NOT NULL,
    content LONGBLOB NOT NULL,
    FOREIGN KEY (doc_id) REFERENCES document(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS chunk (
    id VARCHAR(64) PRIMARY KEY,
    doc_id VARCHAR(64) NOT NULL,
    kb_id VARCHAR(64) NOT NULL,
    chunk_order INT NOT NULL,
    title_path TEXT,
    content LONGTEXT NOT NULL,
    FOREIGN KEY (doc_id) REFERENCES document(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS chunk_vector (
    chunk_id VARCHAR(64) PRIMARY KEY,
    embedding LONGTEXT NOT NULL,
    FOREIGN KEY (chunk_id) REFERENCES chunk(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS ticket (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    idempotency_key VARCHAR(64) UNIQUE,
    title TEXT NOT NULL,
    detail LONGTEXT NOT NULL,
    severity VARCHAR(16) NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at_ms BIGINT NOT NULL
);

-- Execution aggregates retain their existing JSON contracts, committed as one row.
CREATE TABLE IF NOT EXISTS aihub_record (
    record_type VARCHAR(32) NOT NULL,
    record_id VARCHAR(128) NOT NULL,
    payload LONGTEXT NOT NULL,
    PRIMARY KEY (record_type, record_id)
);
