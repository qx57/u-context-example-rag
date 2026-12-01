package io.github.qx57.rag;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Repository
class DocumentStore {
    private static final TypeReference<List<String>> TAGS = new TypeReference<>() {};

    private static final String SEARCH_SQL = """
            WITH params AS (
                SELECT websearch_to_tsquery('simple', :query) AS terms,
                       CAST(:vector AS vector) AS embedding,
                       CAST(:method AS text) AS http_method,
                       CAST(:path AS text) AS api_path,
                       CAST(:tags AS jsonb) AS tags,
                       CAST(:queryPaths AS jsonb) AS query_paths
            ),
            eligible AS NOT MATERIALIZED (
                SELECT c.document_id, c.ordinal, c.search_text, c.embedding, c.embedding_model, p.terms,
                       COALESCE(jsonb_exists(p.query_paths, d.api_path), false) AS exact_path
                FROM document_chunks c
                JOIN documents d ON d.id = c.document_id
                CROSS JOIN params p
                WHERE (p.http_method IS NULL OR d.http_method = p.http_method)
                  AND (p.api_path IS NULL OR d.api_path = p.api_path)
                  AND d.tags @> p.tags
            ),
            lexical AS (
                SELECT document_id, ordinal, exact_path, row_number() OVER (
                    ORDER BY exact_path DESC, ts_rank_cd(search_text, terms) DESC, document_id, ordinal
                ) AS rank
                FROM eligible
                WHERE exact_path OR search_text @@ terms
                ORDER BY rank
                LIMIT :candidates
            ),
            semantic AS (
                SELECT document_id, ordinal, row_number() OVER (
                    ORDER BY eligible.embedding <=> params.embedding, document_id, ordinal
                ) AS rank
                FROM eligible CROSS JOIN params
                WHERE eligible.embedding_model = :model
                ORDER BY rank
                LIMIT :candidates
            ),
            ranked AS (
                SELECT document_id, ordinal, COALESCE(exact_path, false) AS exact_path,
                       COALESCE(1.0 / (60 + lexical.rank), 0)
                           + COALESCE(1.0 / (60 + semantic.rank), 0) AS score
                FROM lexical FULL JOIN semantic USING (document_id, ordinal)
            )
            SELECT d.id, d.title, d.source, d.http_method, d.api_path, d.tags, d.version, d.updated_at,
                   c.section, c.content, r.exact_path, r.score
            FROM ranked r
            JOIN documents d ON d.id = r.document_id
            JOIN document_chunks c ON c.document_id = r.document_id AND c.ordinal = r.ordinal
            ORDER BY r.exact_path DESC, r.score DESC, r.document_id, r.ordinal
            LIMIT :limit
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final JsonMapper json;

    record IndexedChunk(String section, String content, String searchText, float[] embedding) {}

    DocumentStore(NamedParameterJdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    Optional<Document> find(UUID id) {
        return jdbc.query("SELECT * FROM documents WHERE id = :id", id(id), this::document).stream().findFirst();
    }

    @Transactional
    Document create(UUID id, Document.Content content, String model, List<IndexedChunk> chunks) {
        Optional<Document> inserted = jdbc.query("""
                INSERT INTO documents (id, title, markdown, source, http_method, api_path, tags)
                VALUES (:id, :title, :markdown, :source, :method, :path, CAST(:tags AS jsonb))
                ON CONFLICT (id) DO NOTHING
                RETURNING *
                """, parameters(id, content), this::document).stream().findFirst();
        if (inserted.isEmpty()) {
            return checkCreateRetry(get(id), content);
        }
        writeChunks(id, model, chunks);
        return inserted.get();
    }

    @Transactional
    Document update(UUID id, long version, Document.Content content, String model, List<IndexedChunk> chunks) {
        MapSqlParameterSource params = parameters(id, content).addValue("version", version);
        Document updated = jdbc.query("""
                UPDATE documents SET title = :title, markdown = :markdown, source = :source,
                    http_method = :method, api_path = :path, tags = CAST(:tags AS jsonb),
                    version = version + 1, updated_at = now()
                WHERE id = :id AND version = :version
                RETURNING *
                """, params, this::document).stream().findFirst().orElseThrow(() -> writeFailure(id));
        jdbc.update("DELETE FROM document_chunks WHERE document_id = :id", id(id));
        writeChunks(id, model, chunks);
        return updated;
    }

    @Transactional
    void delete(UUID id, long version) {
        int deleted = jdbc.update("DELETE FROM documents WHERE id = :id AND version = :version",
                id(id).addValue("version", version));
        if (deleted == 0) {
            throw writeFailure(id);
        }
    }

    Document get(UUID id) {
        return find(id).orElseThrow(() -> new RagException("not_found", "Document was not found"));
    }

    static Document checkCreateRetry(Document existing, Document.Content content) {
        Document.Content indexed = new Document.Content(existing.title(), existing.markdown(), existing.source(),
                existing.httpMethod(), existing.apiPath(), existing.tags());
        if (existing.version() != 1 || !indexed.equals(content)) {
            throw new RagException("version_conflict", "This document ID already belongs to a different revision");
        }
        return existing;
    }

    List<Search.Hit> search(Search.Query query, String model, float[] embedding) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("query", query.query())
                .addValue("vector", Arrays.toString(embedding))
                .addValue("model", model)
                .addValue("method", query.httpMethod())
                .addValue("path", query.apiPath())
                .addValue("tags", json.writeValueAsString(query.tags()))
                .addValue("queryPaths", json.writeValueAsString(query.queryPaths()))
                .addValue("candidates", Math.max(40, query.limit() * 4))
                .addValue("limit", query.limit());

        return jdbc.query(SEARCH_SQL, params, (result, row) -> new Search.Hit(
                result.getObject("id", UUID.class),
                result.getString("title"), result.getString("source"), result.getString("section"),
                result.getString("content"), result.getString("http_method"), result.getString("api_path"),
                tags(result), result.getLong("version"), result.getObject("updated_at", OffsetDateTime.class).toInstant(),
                result.getBoolean("exact_path"), result.getDouble("score")));
    }

    private void writeChunks(UUID id, String model, List<IndexedChunk> chunks) {
        SqlParameterSource[] rows = new SqlParameterSource[chunks.size()];
        for (int i = 0; i < chunks.size(); i++) {
            IndexedChunk chunk = chunks.get(i);
            rows[i] = id(id).addValue("ordinal", i)
                    .addValue("section", chunk.section())
                    .addValue("content", chunk.content())
                    .addValue("searchText", chunk.searchText())
                    .addValue("embedding", Arrays.toString(chunk.embedding()))
                    .addValue("model", model);
        }
        jdbc.batchUpdate("""
                INSERT INTO document_chunks (document_id, ordinal, section, content, search_text, embedding, embedding_model)
                VALUES (:id, :ordinal, :section, :content, to_tsvector('simple', :searchText),
                        CAST(:embedding AS vector), :model)
                """, rows);
    }

    private RagException writeFailure(UUID id) {
        return find(id).isEmpty()
                ? new RagException("not_found", "Document was not found")
                : new RagException("version_conflict", "Document version changed; fetch the current version");
    }

    private MapSqlParameterSource parameters(UUID id, Document.Content content) {
        return id(id).addValue("title", content.title()).addValue("markdown", content.markdown())
                .addValue("source", content.source()).addValue("method", content.httpMethod())
                .addValue("path", content.apiPath()).addValue("tags", json.writeValueAsString(content.tags()));
    }

    private static MapSqlParameterSource id(UUID id) {
        return new MapSqlParameterSource("id", id);
    }

    private Document document(ResultSet result, int row) throws SQLException {
        return new Document(result.getObject("id", UUID.class), result.getString("title"),
                result.getString("markdown"), result.getString("source"), result.getString("http_method"),
                result.getString("api_path"), tags(result), result.getLong("version"),
                result.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private List<String> tags(ResultSet result) throws SQLException {
        return json.readValue(result.getString("tags"), TAGS);
    }
}
