package io.github.qx57.rag;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MarkdownChunkerTest {
    private final MarkdownChunker chunker = new MarkdownChunker();

    @Test
    void preservesMarkdownAndIgnoresHeadingsInsideCodeBlocks() {
        var chunks = chunker.split("Документ", """
                Введение

                ## Возврат **401**

                ```text
                # Этот текст находится внутри примера
                ```

                Заголовок Setext
                ----------------
                Содержимое раздела
                """.replace("\n", "\r\n"));

        assertThat(chunks).extracting(MarkdownChunker.Chunk::section)
                .containsExactly("Документ", "Возврат 401", "Заголовок Setext");
        assertThat(chunks.get(1).content()).contains("## Возврат **401**", "# Этот текст находится внутри примера");
    }

    @Test
    void limitsUnbrokenSectionsWithoutDroppingUnicode() {
        String paragraph = "x".repeat(MarkdownChunker.MAX_CHUNK_LENGTH - 1) + "😀" + "y".repeat(900);
        var chunks = chunker.split("Long paragraph", paragraph);

        assertThat(chunks).hasSize(2).allSatisfy(chunk -> assertThat(chunk.content()).hasSizeLessThanOrEqualTo(
                MarkdownChunker.MAX_CHUNK_LENGTH));
        assertThat(chunks.get(0).content() + chunks.get(1).content()).isEqualTo(paragraph);
        assertThat(chunks.get(1).content()).startsWith("😀");
    }
}
