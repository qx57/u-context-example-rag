package io.github.qx57.rag;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;

@Service
class KnowledgeBase {
    private static final int MAX_CHUNKS_PER_DOCUMENT = 256;
    private final MarkdownChunker chunker;
    private final Embeddings embeddings;
    private final DocumentStore store;

    KnowledgeBase(MarkdownChunker chunker, Embeddings embeddings, DocumentStore store) {
        this.chunker = chunker;
        this.embeddings = embeddings;
        this.store = store;
    }

    Document create(UUID id, Document.Content content) {
        if (id == null) {
            id = UUID.randomUUID();
        } else {
            var existing = store.find(id);
            if (existing.isPresent()) {
                return DocumentStore.checkCreateRetry(existing.get(), content);
            }
        }
        return store.create(id, content, embeddings.model(), index(content));
    }

    Document get(UUID id) {
        return store.get(id);
    }

    Document update(UUID id, long version, Document.Content content) {
        long currentVersion = store.get(id).version();
        if (currentVersion != version) {
            throw new RagException("version_conflict", "Document version changed; fetch the current version");
        }
        return store.update(id, version, content, embeddings.model(), index(content));
    }

    void delete(UUID id, long version) {
        store.delete(id, version);
    }

    List<Search.Hit> search(Search.Query query) {
        return store.search(query, embeddings.model(), embeddings.embed(List.of(query.query())).getFirst());
    }

    private List<DocumentStore.IndexedChunk> index(Document.Content document) {
        List<MarkdownChunker.Chunk> chunks = chunker.split(document.title(), document.markdown());
        if (chunks.size() > MAX_CHUNKS_PER_DOCUMENT) {
            throw RagException.invalid("Split the Markdown into documents with at most " + MAX_CHUNKS_PER_DOCUMENT
                    + " indexed fragments each");
        }
        List<String> texts = chunks.stream().map(chunk -> searchableText(document, chunk)).toList();
        List<float[]> vectors = embeddings.embed(texts);
        List<DocumentStore.IndexedChunk> indexed = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            MarkdownChunker.Chunk chunk = chunks.get(i);
            indexed.add(new DocumentStore.IndexedChunk(chunk.section(), chunk.content(), texts.get(i), vectors.get(i)));
        }
        return indexed;
    }

    private static String searchableText(Document.Content document, MarkdownChunker.Chunk chunk) {
        return document.title() + "\n" + chunk.section() + "\n" + chunk.content();
    }
}
