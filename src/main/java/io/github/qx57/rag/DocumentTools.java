package io.github.qx57.rag;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpTool.McpAnnotations;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Component
class DocumentTools {
    private static final Logger LOG = LoggerFactory.getLogger(DocumentTools.class);
    private static final Pattern UUID_FORMAT = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private final KnowledgeBase knowledgeBase;
    private final JsonMapper json;

    DocumentTools(KnowledgeBase knowledgeBase, JsonMapper json) {
        this.knowledgeBase = knowledgeBase;
        this.json = json;
    }

    @McpTool(name = "search_documents",
            description = "Find relevant REST API testing fragments. Cite the source and section in your answer.",
            annotations = @McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public CallToolResult search(
            @McpToolParam(description = "Natural-language query or API method and path") String query,
            @McpToolParam(required = false, description = "Exact HTTP method filter") String httpMethod,
            @McpToolParam(required = false, description = "Exact case-sensitive API path filter") String apiPath,
            @McpToolParam(required = false, description = "Require all of these tags") List<String> tags,
            @McpToolParam(required = false, description = "Number of fragments, 1 to 20 (default: 5)") Integer limit) {
        return execute(() -> Map.of("hits", knowledgeBase.search(new Search.Query(
                query, httpMethod, apiPath, tags, limit == null ? 5 : limit))));
    }

    @McpTool(name = "get_document",
            description = "Read the full Markdown and current version of a testing document by ID.",
            annotations = @McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public CallToolResult get(@McpToolParam(description = "Document UUID") String id) {
        return execute(() -> knowledgeBase.get(uuid(id)));
    }

    @McpTool(name = "create_document",
            description = "Store a new REST API testing document and index its Markdown.",
            annotations = @McpAnnotations(destructiveHint = false, idempotentHint = false, openWorldHint = false))
    public CallToolResult create(
            @McpToolParam(description = "Document title") String title,
            @McpToolParam(description = "Full Markdown content") String markdown,
            @McpToolParam(description = "Source for citations, such as a repository path or URL") String source,
            @McpToolParam(required = false, description = "Optional client-chosen UUID for safely retrying a create") String id,
            @McpToolParam(required = false, description = "HTTP method covered by the document") String httpMethod,
            @McpToolParam(required = false, description = "API path or route template") String apiPath,
            @McpToolParam(required = false, description = "Up to 20 tags") List<String> tags) {
        return execute(() -> knowledgeBase.create(id == null ? null : uuid(id),
                new Document.Content(title, markdown, source, httpMethod, apiPath, tags)));
    }

    @McpTool(name = "update_document",
            description = "Replace all Markdown and metadata for a testing document using its current version.",
            annotations = @McpAnnotations(destructiveHint = true, idempotentHint = true, openWorldHint = false))
    public CallToolResult update(
            @McpToolParam(description = "Document UUID") String id,
            @McpToolParam(description = "Current positive version from get_document") Long version,
            @McpToolParam(description = "Replacement document title") String title,
            @McpToolParam(description = "Replacement full Markdown content") String markdown,
            @McpToolParam(description = "Replacement source for citations") String source,
            @McpToolParam(required = false, description = "Replacement HTTP method") String httpMethod,
            @McpToolParam(required = false, description = "Replacement API path or route template") String apiPath,
            @McpToolParam(required = false, description = "Replacement tags, up to 20") List<String> tags) {
        return execute(() -> knowledgeBase.update(uuid(id), version(version),
                new Document.Content(title, markdown, source, httpMethod, apiPath, tags)));
    }

    @McpTool(name = "delete_document",
            description = "Permanently delete a testing document and its indexed fragments using its current version.",
            annotations = @McpAnnotations(destructiveHint = true, idempotentHint = true, openWorldHint = false))
    public CallToolResult delete(
            @McpToolParam(description = "Document UUID") String id,
            @McpToolParam(description = "Current positive version from get_document") Long version) {
        return execute(() -> {
            UUID documentId = uuid(id);
            knowledgeBase.delete(documentId, version(version));
            return Map.of("id", documentId, "deleted", true);
        });
    }

    private CallToolResult execute(Supplier<?> operation) {
        try {
            return result(json.convertValue(operation.get(), OBJECT), false);
        } catch (RagException exception) {
            return result(Map.of("code", exception.code(), "message", exception.getMessage()), true);
        } catch (DataAccessException | TransactionException exception) {
            LOG.warn("Knowledge store operation failed ({})", exception.getMostSpecificCause().getClass().getSimpleName());
            return result(Map.of("code", "storage_error", "message", "The knowledge store operation failed"), true);
        }
    }

    private CallToolResult result(Map<String, Object> content, boolean error) {
        return CallToolResult.builder().structuredContent(content).addTextContent(json.writeValueAsString(content))
                .isError(error).build();
    }

    private static UUID uuid(String id) {
        if (id == null || !UUID_FORMAT.matcher(id).matches()) {
            throw RagException.invalid("id must be a UUID");
        }
        return UUID.fromString(id);
    }

    private static long version(Long version) {
        if (version == null || version < 1) {
            throw RagException.invalid("version must be a positive integer");
        }
        return version;
    }
}
