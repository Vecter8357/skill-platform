package com.melon.skill.retrieval;

import java.util.List;

/** Validated bilingual query features returned by the query model. */
public record QueryUnderstanding(String language, String domain, List<Concept> concepts,
                                 List<String> protectedTerms, List<String> excludedTerms) {
    public record Concept(String zh, String en) {}
    public static QueryUnderstanding empty() {
        return new QueryUnderstanding("unknown", "", List.of(), List.of(), List.of());
    }
}
