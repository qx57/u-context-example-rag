package io.github.qx57.rag;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class OllamaStub implements AutoCloseable {
    private final JsonMapper json = JsonMapper.builder().build();
    private final HttpServer server;

    OllamaStub() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        server.createContext("/api/embed", this::embed);
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void embed(HttpExchange exchange) throws IOException {
        try (exchange) {
            JsonNode request = json.readTree(exchange.getRequestBody());
            if (!"POST".equals(exchange.getRequestMethod()) || !request.path("input").isArray()
                    || request.path("model").asString().isBlank() || request.path("truncate").asBoolean(true)) {
                send(exchange, 400, "{\"error\":\"unexpected embedding request\"}");
                return;
            }
            List<float[]> vectors = new ArrayList<>();
            for (JsonNode input : request.path("input")) {
                String text = input.asString().toLowerCase(Locale.ROOT);
                if (text.contains("fixture-embedding-error")) {
                    send(exchange, 503, "{\"error\":\"fixture outage\"}");
                    return;
                }
                float[] vector = new float[Embeddings.DIMENSIONS];
                if (text.contains("fixture-bad-dimensions")) {
                    vector = new float[3];
                }
                vector[0] = text.contains("invoice") || text.contains("посмотреть счёт") ? 1 : 0;
                vector[1] = text.contains("shipment") || text.contains("посылк") ? 1 : 0;
                vector[2] = vector[0] == 0 && vector[1] == 0 ? 1 : 0;
                vectors.add(vector);
            }
            send(exchange, 200, json.writeValueAsString(Map.of("embeddings", vectors)));
        }
    }

    private static void send(HttpExchange exchange, int status, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
