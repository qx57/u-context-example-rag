CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE documents (
    id uuid PRIMARY KEY,
    title text NOT NULL,
    markdown text NOT NULL,
    source text NOT NULL,
    http_method text,
    api_path text,
    tags jsonb NOT NULL DEFAULT '[]',
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX documents_endpoint_idx ON documents (api_path, http_method);

CREATE TABLE document_chunks (
    document_id uuid NOT NULL REFERENCES documents (id) ON DELETE CASCADE,
    ordinal integer NOT NULL CHECK (ordinal >= 0),
    section text NOT NULL,
    content text NOT NULL,
    search_text tsvector NOT NULL,
    embedding vector(1024) NOT NULL,
    embedding_model text NOT NULL,
    PRIMARY KEY (document_id, ordinal)
);

CREATE INDEX chunks_search_idx ON document_chunks USING gin (search_text);
