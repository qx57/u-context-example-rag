package io.github.qx57.rag;

import java.util.ArrayList;
import java.util.List;

import org.commonmark.node.Heading;
import org.commonmark.node.Node;
import org.commonmark.parser.IncludeSourceSpans;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.text.TextContentRenderer;
import org.springframework.stereotype.Component;

@Component
class MarkdownChunker {
    static final int MAX_CHUNK_LENGTH = 1_600;
    private static final int MAX_SECTION_LENGTH = 200;
    private static final int MIN_BOUNDARY = MAX_CHUNK_LENGTH / 2;
    private final Parser parser = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS).build();
    private final TextContentRenderer headings = TextContentRenderer.builder().build();

    record Chunk(String section, String content) {}

    List<Chunk> split(String title, String markdown) {
        String normalized = markdown.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n", -1);
        int[] offsets = new int[lines.length];
        for (int i = 1; i < lines.length; i++) {
            offsets[i] = offsets[i - 1] + lines[i - 1].length() + 1;
        }

        List<Chunk> chunks = new ArrayList<>();
        int start = 0;
        String section = title;
        for (Node node = parser.parse(normalized).getFirstChild(); node != null; node = node.getNext()) {
            if (node instanceof Heading heading && !heading.getSourceSpans().isEmpty()) {
                int nextStart = offsets[heading.getSourceSpans().getFirst().getLineIndex()];
                addChunks(chunks, section, normalized.substring(start, nextStart));
                start = nextStart;
                String label = headings.render(heading).strip();
                int length = Math.min(label.codePointCount(0, label.length()), MAX_SECTION_LENGTH);
                section = label.isEmpty() ? title : label.substring(0, label.offsetByCodePoints(0, length));
            }
        }
        addChunks(chunks, section, normalized.substring(start));
        return List.copyOf(chunks);
    }

    private static void addChunks(List<Chunk> chunks, String section, String markdown) {
        String remaining = markdown.strip();
        while (remaining.length() > MAX_CHUNK_LENGTH) {
            int end = remaining.lastIndexOf("\n\n", MAX_CHUNK_LENGTH);
            if (end < MIN_BOUNDARY) {
                end = remaining.lastIndexOf('\n', MAX_CHUNK_LENGTH);
            }
            if (end < MIN_BOUNDARY) {
                end = remaining.lastIndexOf(' ', MAX_CHUNK_LENGTH);
            }
            if (end < MIN_BOUNDARY) {
                end = Character.isLowSurrogate(remaining.charAt(MAX_CHUNK_LENGTH))
                        ? MAX_CHUNK_LENGTH - 1 : MAX_CHUNK_LENGTH;
            }
            chunks.add(new Chunk(section, remaining.substring(0, end).stripTrailing()));
            remaining = remaining.substring(end).stripLeading();
        }
        if (!remaining.isEmpty()) {
            chunks.add(new Chunk(section, remaining));
        }
    }
}
