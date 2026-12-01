package io.github.qx57.rag;

import java.util.List;

interface Embeddings {
    int DIMENSIONS = 1_024;

    String model();

    List<float[]> embed(List<String> texts);
}
