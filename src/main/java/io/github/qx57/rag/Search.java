package io.github.qx57.rag;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.fasterxml.jackson.annotation.JsonInclude;

final class Search {
    // An explicit path in a query is matched as a whole, so /users never boosts /users/archive.
    private static final Pattern PATH = Pattern.compile("(?<![\\p{L}\\p{N}_/])/[\\p{L}\\p{N}._~%+{}:@/-]*");

    private Search() {}

    record Query(String query, String httpMethod, String apiPath, List<String> tags, int limit) {
        Query {
            query = Document.required(query, "query", 1_000).strip();
            httpMethod = Document.apiMethod(httpMethod);
            apiPath = Document.path(apiPath);
            tags = Document.normalizedTags(tags);
            if (limit < 1 || limit > 20) {
                throw RagException.invalid("limit must be between 1 and 20");
            }
        }

        List<String> queryPaths() {
            return PATH.matcher(query).results()
                    .flatMap(match -> {
                        String path = match.group();
                        if (path.equals(query)) {
                            return Stream.of(path);
                        }
                        return Stream.of(path, path.replaceFirst("[.:]+$", ""));
                    })
                    .distinct()
                    .toList();
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Hit(UUID documentId, String title, String source, String section, String content,
               String httpMethod, String apiPath, List<String> tags, long version, Instant updatedAt,
               boolean exactPath, double score) {}
}
