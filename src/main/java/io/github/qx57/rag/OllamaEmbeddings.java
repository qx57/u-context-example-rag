package io.github.qx57.rag;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Component
class OllamaEmbeddings implements Embeddings {
    private static final int BATCH_SIZE = 16;
    private final RestClient client;
    private final String model;

    @ConfigurationProperties("rag.embeddings")
    record Settings(String url, String model) {}

    private record Request(String model, List<String> input, boolean truncate) {}
    private record Response(List<float[]> embeddings) {}

    OllamaEmbeddings(Settings settings) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(java.net.http.HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build());
        factory.setReadTimeout(Duration.ofSeconds(60));
        this.client = RestClient.builder().baseUrl(settings.url()).requestFactory(factory).build();
        this.model = Document.required(settings.model(), "embedding model", 200);
    }

    @Override
    public String model() {
        return model;
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        List<float[]> vectors = new ArrayList<>(texts.size());
        try {
            for (int start = 0; start < texts.size(); start += BATCH_SIZE) {
                List<String> batch = texts.subList(start, Math.min(start + BATCH_SIZE, texts.size()));
                Response response = client.post().uri("/api/embed").body(new Request(model, batch, false))
                        .retrieve().body(Response.class);
                if (response == null || response.embeddings() == null || response.embeddings().size() != batch.size()) {
                    throw new RagException("embedding_unavailable", "Ollama returned an unexpected number of embeddings");
                }
                for (float[] vector : response.embeddings()) {
                    validate(vector);
                    vectors.add(vector);
                }
            }
        } catch (RestClientException exception) {
            throw new RagException("embedding_unavailable", "Could not obtain embeddings from Ollama", exception);
        }
        return List.copyOf(vectors);
    }

    private static void validate(float[] vector) {
        if (vector == null || vector.length != DIMENSIONS) {
            throw new RagException("embedding_unavailable", "The embedding model must return " + DIMENSIONS + " dimensions");
        }
        boolean nonZero = false;
        for (float value : vector) {
            if (!Float.isFinite(value)) {
                throw new RagException("embedding_unavailable", "Ollama returned a non-finite embedding");
            }
            nonZero |= value != 0;
        }
        if (!nonZero) {
            throw new RagException("embedding_unavailable", "Ollama returned a zero embedding");
        }
    }
}
