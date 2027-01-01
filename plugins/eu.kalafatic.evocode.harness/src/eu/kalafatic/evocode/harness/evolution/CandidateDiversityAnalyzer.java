package eu.kalafatic.evocode.harness.evolution;

import eu.kalafatic.evocode.core.model.ChangeSet;
import eu.kalafatic.evocode.core.model.FileChange;
import eu.kalafatic.evocode.core.model.Workspace;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Lightweight, deterministic semantic-diversity analysis over changed files. It avoids a
 * heavyweight semantic analysis platform: source comments/whitespace are normalized and
 * token sets are compared per changed file set. Candidates with the same changed files and
 * near-identical normalized token sets are rejected as duplicates rather than counted as
 * independent alternatives.
 */
public final class CandidateDiversityAnalyzer {

    public static final double DEFAULT_DUPLICATE_THRESHOLD = 0.97;

    private static final Pattern COMMENTS = Pattern.compile("(?s)/\\*.*?\\*/|//[^\\n]*");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern TOKENS = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*|\\d+|[^\\s]");

    public record Snapshot(String signature, Map<String, String> normalizedFiles,
                           Map<String, String> rawFiles, List<String> changedPaths,
                           int tokenCount) {
        public Snapshot {
            normalizedFiles = normalizedFiles == null
                    ? Map.of() : Map.copyOf(normalizedFiles);
            rawFiles = rawFiles == null ? Map.of() : Map.copyOf(rawFiles);
            changedPaths = changedPaths == null ? List.of() : List.copyOf(changedPaths);
        }

        /** Backward-compatible constructor without raw file contents. */
        public Snapshot(String signature, Map<String, String> normalizedFiles,
                        List<String> changedPaths, int tokenCount) {
            this(signature, normalizedFiles, normalizedFiles, changedPaths, tokenCount);
        }
    }

    private CandidateDiversityAnalyzer() {
    }

    /** Captures a normalized snapshot of the candidate's changed files. */
    public static Snapshot snapshot(Workspace workspace, List<ChangeSet> changes) {
        Map<String, String> files = new LinkedHashMap<>();
        Map<String, String> raw = new LinkedHashMap<>();
        if (workspace != null && workspace.rootPath() != null && changes != null) {
            Path root = Path.of(workspace.rootPath());
            for (ChangeSet changeSet : changes) {
                for (FileChange file : changeSet.files()) {
                    if (files.containsKey(file.path())) {
                        continue;
                    }
                    String content = "";
                    try {
                        Path target = root.resolve(file.path());
                        if (Files.isRegularFile(target)) {
                            content = Files.readString(target, StandardCharsets.UTF_8);
                        } else {
                            content = file.diff() == null ? "" : file.diff();
                        }
                    } catch (Exception ignored) {
                        content = file.diff() == null ? "" : file.diff();
                    }
                    raw.put(file.path(), content);
                    files.put(file.path(), normalize(content));
                }
            }
        }
        List<String> paths = new ArrayList<>(files.keySet());
        paths.sort(String::compareTo);
        Map<String, String> sorted = new LinkedHashMap<>();
        Map<String, String> sortedRaw = new LinkedHashMap<>();
        int tokens = 0;
        for (String path : paths) {
            String content = files.get(path);
            sorted.put(path, content);
            sortedRaw.put(path, raw.getOrDefault(path, content));
            tokens += tokenize(content).size();
        }
        return new Snapshot(digest(sorted), sorted, sortedRaw, paths, tokens);
    }

    /** True when two snapshots represent the same changed file set and equivalent tokens. */
    public static boolean isDuplicate(Snapshot first, Snapshot second,
                                      double threshold) {
        if (first == null || second == null) {
            return false;
        }
        if (first.changedPaths().isEmpty() && second.changedPaths().isEmpty()) {
            return true;
        }
        if (!first.changedPaths().equals(second.changedPaths())) {
            return false;
        }
        if (first.signature().equals(second.signature())) {
            return true;
        }
        return similarity(first, second) >= threshold;
    }

    public static boolean isDuplicate(Snapshot first, Snapshot second) {
        return isDuplicate(first, second, DEFAULT_DUPLICATE_THRESHOLD);
    }

    /** Token-set Jaccard similarity of the normalized changed source (0..1). */
    public static double similarity(Snapshot first, Snapshot second) {
        if (first == null || second == null) {
            return 0.0;
        }
        if (!first.changedPaths().equals(second.changedPaths())) {
            return 0.0;
        }
        Set<String> left = tokens(first.normalizedFiles().values());
        Set<String> right = tokens(second.normalizedFiles().values());
        if (left.isEmpty() && right.isEmpty()) {
            return 1.0;
        }
        Set<String> intersection = new HashSet<>(left);
        intersection.retainAll(right);
        Set<String> union = new HashSet<>(left);
        union.addAll(right);
        return union.isEmpty() ? 0.0 : (double) intersection.size() / (double) union.size();
    }

    private static Set<String> tokens(Iterable<String> files) {
        Set<String> out = new HashSet<>();
        for (String content : files) {
            out.addAll(tokenize(content));
        }
        return out;
    }

    private static List<String> tokenize(String content) {
        List<String> out = new ArrayList<>();
        if (content == null || content.isEmpty()) {
            return out;
        }
        var matcher = TOKENS.matcher(content);
        while (matcher.find()) {
            out.add(matcher.group());
        }
        return out;
    }

    static String normalize(String source) {
        if (source == null) {
            return "";
        }
        String withoutComments = COMMENTS.matcher(source).replaceAll(" ");
        return WHITESPACE.matcher(withoutComments).replaceAll(" ").trim();
    }

    private static String digest(Map<String, String> files) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Map.Entry<String, String> entry : files.entrySet()) {
                digest.update(entry.getKey().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(entry.getValue().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return java.util.HexFormat.of().formatHex(digest.digest()).substring(0, 24);
        } catch (Exception e) {
            return Integer.toHexString(files.hashCode());
        }
    }
}
