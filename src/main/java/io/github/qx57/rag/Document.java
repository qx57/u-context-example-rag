package io.github.qx57.rag;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
record Document(UUID id, String title, String markdown, String source, String httpMethod, String apiPath,
                List<String> tags, long version, Instant updatedAt) {

    record Content(String title, String markdown, String source, String httpMethod, String apiPath,
                   List<String> tags) {
        Content {
            title = required(title, "title", 200).strip();
            markdown = required(markdown, "markdown", 65_536);
            source = required(source, "source", 1_000).strip();
            httpMethod = apiMethod(httpMethod);
            apiPath = path(apiPath);
            tags = normalizedTags(tags);
        }
    }

    static String apiMethod(String value) {
        if (value == null) {
            return null;
        }
        String method = value.strip().toUpperCase(Locale.ROOT);
        if (!method.matches("[A-Z][A-Z0-9-]{0,19}")) {
            throw RagException.invalid("httpMethod must be a valid HTTP method token");
        }
        return method;
    }

    static String path(String value) {
        if (value == null) {
            return null;
        }
        String path = required(value, "apiPath", 300).strip();
        if (!path.startsWith("/") || path.chars().anyMatch(Character::isWhitespace)
                || path.contains("?") || path.contains("#")) {
            throw RagException.invalid("apiPath must start with / and have no whitespace, query, or fragment");
        }
        return path;
    }

    static List<String> normalizedTags(List<String> tags) {
        if (tags == null) {
            return List.of();
        }
        if (tags.size() > 20) {
            throw RagException.invalid("Provide at most 20 tags");
        }
        return tags.stream()
                .map(tag -> required(tag, "tag", 80).strip().toLowerCase(Locale.ROOT))
                .distinct()
                .toList();
    }

    static String required(String value, String field, int maxLength) {
        if (value == null || value.isBlank() || value.length() > maxLength || value.indexOf(0) >= 0) {
            throw RagException.invalid(field + " must be non-blank and at most " + maxLength
                    + " characters, without NUL");
        }
        return value;
    }
}
