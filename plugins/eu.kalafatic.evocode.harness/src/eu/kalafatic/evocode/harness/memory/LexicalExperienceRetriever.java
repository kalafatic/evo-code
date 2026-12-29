package eu.kalafatic.evocode.harness.memory;

import eu.kalafatic.evocode.core.model.Experience;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Deterministic lexical retriever: ranks candidates by token overlap with the query, with
 * verified items preferred on ties. This is the baseline fallback that never requires a
 * model or network.
 */
public final class LexicalExperienceRetriever implements ExperienceRetriever {

    @Override
    public List<Ranked> retrieve(String query, List<Experience> candidates, int limit) {
        Set<String> tokens = tokens(query);
        List<Ranked> ranked = new ArrayList<>();
        for (Experience item : candidates) {
            int score = overlap(tokens, item);
            if (score > 0) {
                ranked.add(new Ranked(item, score));
            }
        }
        ranked.sort((a, b) -> {
            int byScore = Double.compare(b.score(), a.score());
            if (byScore != 0) {
                return byScore;
            }
            int byVerified = Boolean.compare(b.experience().verified(),
                    a.experience().verified());
            if (byVerified != 0) {
                return byVerified;
            }
            return Boolean.compare(b.experience().success(), a.experience().success());
        });
        return ranked.subList(0, Math.min(limit, ranked.size()));
    }

    static int overlap(Set<String> tokens, Experience item) {
        String haystack = (item.key() + " " + item.content()).toLowerCase(Locale.ROOT);
        int score = 0;
        for (String token : tokens) {
            if (haystack.contains(token)) {
                score++;
            }
        }
        return score;
    }

    static Set<String> tokens(String text) {
        Set<String> result = new HashSet<>();
        if (text == null) {
            return result;
        }
        for (String part : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (part.length() >= 3) {
                result.add(part);
            }
        }
        return result;
    }
}
