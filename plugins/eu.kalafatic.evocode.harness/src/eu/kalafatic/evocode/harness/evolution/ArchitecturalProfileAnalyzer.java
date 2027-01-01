package eu.kalafatic.evocode.harness.evolution;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic architectural-profile extraction and comparison over candidate artifacts.
 * It is intentionally lightweight and explainable: significant architectural vocabulary and
 * component identifiers are grouped into dimensions (components, responsibilities,
 * dependencies, interfaces, state ownership, execution model, persistence, failure handling,
 * extension points, security, decisions, trade-offs) so two differently worded descriptions
 * of the same architecture can be recognized as equivalent, while materially different
 * component/dependency/decision structures remain distinguishable.
 */
public final class ArchitecturalProfileAnalyzer {

    private static final Pattern COMPONENT_NAME = Pattern.compile(
            "\\b[A-Z][A-Za-z0-9]{2,}(?:Service|Manager|Engine|Store|Repository|Adapter|Policy|"
                    + "Executor|Handler|Provider|Controller|Module|Bundle|Runtime|Session|Tool|"
                    + "Verifier|Orchestrator|Queue|Worker|Coordinator|Registry|Evaluator|Component|"
                    + "Gateway|Router|Scheduler|Planner|Client|API|Api)\\b");
    private static final Pattern HEADING = Pattern.compile("(?m)^#{1,4}\\s+(.{2,100})$");
    private static final Pattern WORD = Pattern.compile("[a-z][a-z0-9-]{2,}");

    private static final Map<String, List<String>> DIMENSION_VOCABULARY = new LinkedHashMap<>();
    static {
        DIMENSION_VOCABULARY.put("executionModel", List.of(
                "synchronous", "async", "asynchronous", "queue", "worker", "lease", "leases",
                "parallel", "sequential", "event-driven", "transaction", "thread", "process",
                "streaming", "batch", "scheduler", "orchestration"));
        DIMENSION_VOCABULARY.put("persistence", List.of(
                "sqlite", "wal", "table", "schema", "migration", "transaction", "event-sourcing",
                "event-sourced", "outbox", "durable", "lease", "journal", "snapshot", "database",
                "persistence", "repository"));
        DIMENSION_VOCABULARY.put("failureHandling", List.of(
                "retry", "recover", "recovery", "fallback", "idempotent", "lease", "timeout",
                "checkpoint", "dead-letter", "circuit-breaker", "rollback", "cancellation",
                "resume", "restart", "quarantine", "failure"));
        DIMENSION_VOCABULARY.put("extensionPoints", List.of(
                "extension", "spi", "plugin", "handler", "capability", "osgi-service",
                "registry", "adapter", "policy", "hook", "provider", "extensible", "modular"));
        DIMENSION_VOCABULARY.put("security", List.of(
                "tenant", "isolation", "permission", "sandbox", "role", "encryption", "secret",
                "authentication", "authorization", "boundary", "landlock", "security"));
        DIMENSION_VOCABULARY.put("decisions", List.of(
                "selected", "chosen", "rejected", "trade-off", "tradeoff", "constraint",
                "alternative", "option", "decision", "rationale", "mandatory", "preference",
                "risk", "migration", "compatibility"));
        DIMENSION_VOCABULARY.put("tradeoffs", List.of(
                "latency", "throughput", "complexity", "cost", "reliability", "scalability",
                "maintainability", "operability", "coupling", "simplicity", "performance",
                "memory", "operational"));
        DIMENSION_VOCABULARY.put("stateOwnership", List.of(
                "state", "ownership", "owner", "source-of-truth", "database", "sqlite",
                "transaction", "lease", "queue", "outbox", "event-sourcing", "session",
                "memory", "persisted", "persistence"));
        DIMENSION_VOCABULARY.put("interfaces", List.of(
                "api", "interface", "contract", "dto", "endpoint", "rest", "event", "command",
                "handler", "spi", "service", "boundary"));
        DIMENSION_VOCABULARY.put("responsibilities", List.of(
                "responsible", "owns", "ownership", "handles", "manages", "provides",
                "verification", "verifier", "orchestration", "scheduling", "execution",
                "persistence", "recovery", "security", "observability", "memory", "planning"));
    }

    private static final List<String> COMPONENT_KEYWORDS = List.of(
            "harness", "core", "session", "tool", "provider", "persistence", "storage", "queue",
            "worker", "scheduler", "verifier", "orchestrator", "memory", "experience", "api",
            "adapter", "gateway", "policy", "registry", "event", "evolution", "recovery",
            "security", "tenant", "job", "task", "executor", "engine", "controller", "service");

    public record Profile(Map<String, List<String>> dimensions, String digest) {
        public Profile {
            Map<String, List<String>> copy = new LinkedHashMap<>();
            if (dimensions != null) {
                for (Map.Entry<String, List<String>> e : dimensions.entrySet()) {
                    copy.put(e.getKey(), e.getValue() == null ? List.of()
                            : List.copyOf(e.getValue()));
                }
            }
            dimensions = Map.copyOf(copy);
            digest = digest == null ? "" : digest;
        }

        public List<String> terms(String dimension) {
            return dimensions.getOrDefault(dimension, List.of());
        }
    }

    private ArchitecturalProfileAnalyzer() {
    }

    public static Profile analyze(CandidateDiversityAnalyzer.Snapshot snapshot) {
        if (snapshot == null) {
            return new Profile(Map.of(), "");
        }
        StringBuilder raw = new StringBuilder();
        for (Map.Entry<String, String> e : snapshot.rawFiles().entrySet()) {
            raw.append('\n').append(e.getKey()).append('\n').append(e.getValue());
        }
        String text = raw.toString();
        String lower = text.toLowerCase(Locale.ROOT);
        Map<String, List<String>> dims = new LinkedHashMap<>();

        Set<String> components = new TreeSet<>();
        Matcher cm = COMPONENT_NAME.matcher(text);
        while (cm.find()) {
            components.add(cm.group().toLowerCase(Locale.ROOT));
        }
        Matcher hm = HEADING.matcher(text);
        while (hm.find()) {
            String heading = hm.group(1);
            Matcher wm = WORD.matcher(heading.toLowerCase(Locale.ROOT));
            while (wm.find()) {
                String word = wm.group();
                if (word.length() >= 4 && !isStop(word)) {
                    components.add(word);
                }
            }
        }
        for (String keyword : COMPONENT_KEYWORDS) {
            if (lower.matches("(?s).*\\b" + Pattern.quote(keyword) + "s?\\b.*")) {
                components.add(keyword);
            }
        }
        dims.put("components", List.copyOf(components));

        for (Map.Entry<String, List<String>> e : DIMENSION_VOCABULARY.entrySet()) {
            Set<String> found = new TreeSet<>();
            for (String term : e.getValue()) {
                if (lower.matches("(?s).*\\b" + Pattern.quote(term) + "\\b.*")) {
                    found.add(canonical(term));
                }
            }
            dims.put(e.getKey(), List.copyOf(found));
        }
        // Dependencies: explicit dependency vocabulary plus structural direction/coupling terms.
        Set<String> dependencies = new TreeSet<>();
        for (String term : List.of("dependency", "dependencies", "depends", "circular",
                "direction", "layered", "layer", "coupling", "coupled", "uses", "calls",
                "communicates", "talks", "interacts", "invokes", "publishes", "subscribes",
                "injects", "downward", "upward", "no-circular")) {
            if (lower.matches("(?s).*\\b" + Pattern.quote(term) + "\\b.*")) {
                dependencies.add(canonical(term));
            }
        }
        for (String component : components) {
            if (lower.matches("(?s).*\\b" + Pattern.quote(component) + "\\b.*depends.*")
                    || lower.matches("(?s).*depends.*\\b" + Pattern.quote(component) + "\\b.*")) {
                dependencies.add("depends:" + component);
            }
        }
        dims.put("dependencies", List.copyOf(dependencies));

        // Ensure deterministic immutable map order is not relied upon by similarity.
        Map<String, List<String>> ordered = new LinkedHashMap<>();
        for (String key : List.of("components", "responsibilities", "dependencies", "interfaces",
                "stateOwnership", "executionModel", "persistence", "failureHandling",
                "extensionPoints", "security", "decisions", "tradeoffs")) {
            ordered.put(key, dims.getOrDefault(key, List.of()));
        }
        StringBuilder material = new StringBuilder();
        for (Map.Entry<String, List<String>> e : ordered.entrySet()) {
            material.append(e.getKey()).append('=').append(String.join(",", e.getValue()))
                    .append('\n');
        }
        return new Profile(ordered, sha(material.toString()));
    }

    /**
     * Canonicalizes vocabulary synonyms so equivalent designs expressed with different
     * wording (for example "owns" / "responsible", "communicates" / "talks to") produce the
     * same architectural profile terms.
     */
    private static String canonical(String term) {
        return switch (term) {
            case "owns", "owner", "responsible", "handles", "manages", "management" ->
                    "ownership";
            case "communicates", "talks", "calls", "interacts", "invokes", "publishes",
                 "subscribes" -> "integration-link";
            case "dependency", "dependencies", "depends", "coupling", "coupled", "uses" ->
                    "dependency";
            default -> term;
        };
    }

    private static boolean isStop(String word) {
        return switch (word) {
            case "the", "and", "for", "with", "from", "into", "that", "this", "must", "should",
                 "will", "have", "when", "what", "where", "which", "over", "under", "only",
                 "each", "also", "then", "than", "other", "same", "such", "more" -> true;
            default -> false;
        };
    }

    public static double similarity(Profile first, Profile second, String dimension) {
        if (first == null || second == null) {
            return 0.0;
        }
        Set<String> left = new LinkedHashSet<>(first.terms(dimension));
        Set<String> right = new LinkedHashSet<>(second.terms(dimension));
        if (left.isEmpty() && right.isEmpty()) {
            return 1.0;
        }
        Set<String> inter = new LinkedHashSet<>(left);
        inter.retainAll(right);
        Set<String> union = new LinkedHashSet<>(left);
        union.addAll(right);
        return union.isEmpty() ? 0.0 : (double) inter.size() / union.size();
    }

    public static double componentSimilarity(Profile a, Profile b) {
        return similarity(a, b, "components");
    }

    public static double dependencySimilarity(Profile a, Profile b) {
        return similarity(a, b, "dependencies");
    }

    public static double responsibilitySimilarity(Profile a, Profile b) {
        return similarity(a, b, "responsibilities");
    }

    public static double decisionSimilarity(Profile a, Profile b) {
        return similarity(a, b, "decisions");
    }

    public static double overallSimilarity(Profile a, Profile b) {
        if (a == null || b == null) {
            return 0.0;
        }
        if (a.digest().equals(b.digest())) {
            return 1.0;
        }
        Map<String, Double> weights = Map.ofEntries(
                Map.entry("components", 0.22), Map.entry("responsibilities", 0.14),
                Map.entry("dependencies", 0.16), Map.entry("interfaces", 0.08),
                Map.entry("stateOwnership", 0.08), Map.entry("executionModel", 0.08),
                Map.entry("persistence", 0.07), Map.entry("failureHandling", 0.07),
                Map.entry("extensionPoints", 0.04), Map.entry("security", 0.03),
                Map.entry("decisions", 0.03));
        double total = 0.0;
        double weightSum = 0.0;
        for (Map.Entry<String, Double> e : weights.entrySet()) {
            double s = similarity(a, b, e.getKey());
            total += s * e.getValue();
            weightSum += e.getValue();
        }
        return weightSum == 0 ? 0.0 : total / weightSum;
    }

    /**
     * True when profiles represent the same architecture even if wording differs: component
     * boundaries, dependency relationships, responsibilities and decisions all align.
     */
    public static boolean equivalentArchitecture(Profile a, Profile b) {
        if (a == null || b == null) {
            return false;
        }
        boolean hasContent = hasArchitectureContent(a) && hasArchitectureContent(b);
        if (!hasContent) {
            // Plain source snippets with no architectural vocabulary must not be treated as
            // "equivalent architectures" merely because both profiles are empty.
            return false;
        }
        if (a.digest().equals(b.digest())) {
            return true;
        }
        boolean hasStructure = !a.terms("components").isEmpty()
                && !b.terms("components").isEmpty();
        if (!hasStructure) {
            return false;
        }
        return componentSimilarity(a, b) >= 0.90
                && dependencySimilarity(a, b) >= 0.85
                && responsibilitySimilarity(a, b) >= 0.85
                && decisionSimilarity(a, b) >= 0.80
                && overallSimilarity(a, b) >= 0.88;
    }

    private static boolean hasArchitectureContent(Profile profile) {
        for (String dimension : List.of("components", "responsibilities", "dependencies",
                "interfaces", "stateOwnership", "executionModel", "persistence",
                "failureHandling", "extensionPoints", "security", "decisions")) {
            if (!profile.terms(dimension).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** Compact JSON-ready map of the profile for persistence in fitness/experiment evidence. */
    public static Map<String, Object> summary(Profile profile, Profile comparedTo,
                                              CandidateDiversityAnalyzer.Snapshot snapshot) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (profile == null) {
            return out;
        }
        out.put("digest", profile.digest());
        out.put("componentCount", profile.terms("components").size());
        out.put("components", profile.terms("components").stream().limit(30).toList());
        Map<String, Object> dimensions = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : profile.dimensions().entrySet()) {
            dimensions.put(e.getKey(), e.getValue().stream().limit(30).toList());
        }
        out.put("dimensions", dimensions);
        if (comparedTo != null) {
            Map<String, Object> sim = new LinkedHashMap<>();
            sim.put("overall", round(overallSimilarity(profile, comparedTo)));
            sim.put("components", round(componentSimilarity(profile, comparedTo)));
            sim.put("dependencies", round(dependencySimilarity(profile, comparedTo)));
            sim.put("responsibilities", round(responsibilitySimilarity(profile, comparedTo)));
            sim.put("decisions", round(decisionSimilarity(profile, comparedTo)));
            out.put("similarityToParent", sim);
        }
        if (snapshot != null) {
            out.put("changedFiles", snapshot.changedPaths());
            out.put("semanticSignature", snapshot.signature());
        }
        return out;
    }

    private static double round(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }

    private static String sha(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(
                    digest.digest(value.getBytes(StandardCharsets.UTF_8))).substring(0, 24);
        } catch (Exception e) {
            return Integer.toHexString(value.hashCode());
        }
    }
}
