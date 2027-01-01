package eu.kalafatic.evocode.harness.eto;

import eu.kalafatic.evocode.core.eto.EtoClarification;
import eu.kalafatic.evocode.core.eto.EtoRequirement;
import eu.kalafatic.evocode.core.eto.EtoRequirementClass;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Deterministic requirements extraction, classification and ambiguity detection. */
public final class EtoRequirementsEngine {

    public record Result(String workflowId, List<EtoRequirement> requirements,
                         List<EtoClarification> clarifications, List<String> assumptions,
                         List<String> resourceHints, boolean explicitAcceptanceCriteria,
                         List<String> blockingQuestions, List<String> acceptanceCriteria) { }

    private static final Pattern RESOURCE_TOKEN = Pattern.compile(
            "(?i)\\b(?:gpu_vram_mb|gpu_vram_gb|ram_mb|ram_gb|cpu_cores|cpu|disk_mb|tool:[a-z0-9._-]+|gpu_required|gpu_preferred|cpu_fallback)\\s*[:=]?\\s*[0-9a-z._-]*");

    public Result analyze(String workflowId, String assignment, String workspaceId) {
        String text = assignment == null ? "" : assignment;
        List<EtoRequirement> requirements = new ArrayList<>();
        List<EtoClarification> clarifications = new ArrayList<>();
        List<String> assumptions = new ArrayList<>();
        Set<String> hints = new LinkedHashSet<>();
        List<String> blocking = new ArrayList<>();

        extractResourceHints(text, hints);

        // Blocking ambiguity: explicit either/or choice.
        Matcher either = Pattern.compile("(?is)\\b([^.!?\\n]*\\beither\\b[^.!?\\n]*\\bor\\b[^.!?\\n]*)")
                .matcher(text);
        while (either.find()) {
            String fragment = either.group(1).trim();
            addBlocking(workflowId, clarifications, blocking, fragment,
                    "Two alternative interpretations are present; the choice materially changes "
                            + "the implementation.",
                    "Which interpretation should be implemented: \"" + fragment + "\"?");
        }
        // Blocking ambiguity: explicit markers.
        Matcher unclear = Pattern.compile(
                "(?is)\\b(TBD|to be decided|undecided|unclear|ambiguous|not specified|"
                        + "unspecified which|conflicting requirement[s]?|incompatible requirement[s]?)\\b")
                .matcher(text);
        while (unclear.find()) {
            int start = Math.max(0, text.lastIndexOf('\n', unclear.start()));
            int end = text.indexOf('\n', unclear.end());
            String context = text.substring(start, end < 0 ? text.length() : end).trim();
            addBlocking(workflowId, clarifications, blocking, context,
                    "The assignment contains an unresolved ambiguity marker ("
                            + unclear.group(1) + ").",
                    "Clarify the unresolved requirement: \"" + shorten(context, 240) + "\"");
        }
        // Contradictions between requirements.
        String lower = text.toLowerCase(Locale.ROOT);
        String[][] conflicts = {
                {"synchronous", "asynchronous"}, {"read-only", "read-write"},
                {"read-only", "writable"}, {"stateless", "stateful"},
                {"must delete", "must not delete"}, {"must preserve", "must delete"},
                {"enable", "disable"}, {"allow", "forbid"}, {"sync", "async"}
        };
        for (String[] pair : conflicts) {
            if (containsRequirementConstraint(lower, pair[0])
                    && containsRequirementConstraint(lower, pair[1])) {
                addBlocking(workflowId, clarifications, blocking, pair[0] + " / " + pair[1],
                        "Requirements contain conflicting constraints (" + pair[0] + " vs "
                                + pair[1] + ").",
                        "Which behavior is authoritative: " + pair[0] + " or " + pair[1] + "?");
            }
        }
        // Missing explicit target repository for mutating work.
        if ((workspaceId == null || workspaceId.isBlank())
                && Pattern.compile("(?i)\\b(modify|implement|fix|delete|update|change|write|"
                + "refactor|create)\\b").matcher(text).find()) {
            addBlocking(workflowId, clarifications, blocking, "target workspace/repository",
                    "A code-changing assignment has no target workspace/repository.",
                    "Which workspace/repository should this assignment modify?");
        }
        // Destructive scope ambiguity.
        if (Pattern.compile("(?i)\\b(delete|drop|purge|remove all)\\b").matcher(text).find()
                && !Pattern.compile("(?i)\\b(repository|workspace|table|file|directory|path|"
                + "session|task|branch|config)\\b").matcher(text).find()) {
            addBlocking(workflowId, clarifications, blocking, "destructive target",
                    "A destructive operation has no defined target.",
                    "Exactly which target (files, records, environment) may be deleted?");
        }

        // Parse requirements lines/sentences.
        boolean explicitAcceptance = false;
        Pattern acceptanceHeader = Pattern.compile("(?i)^\\s*(?:acceptance criteria|acceptance)\\s*:?\\s*(.*)$");
        List<String> criteria = new ArrayList<>();
        boolean inAcceptance = false;
        List<String> lines = new ArrayList<>();
        for (String raw : text.split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty()) { inAcceptance = false; continue; }
            Matcher header = acceptanceHeader.matcher(line);
            if (header.matches()) {
                explicitAcceptance = true;
                inAcceptance = true;
                if (!header.group(1).isBlank()) criteria.add(header.group(1).trim());
                continue;
            }
            if (inAcceptance) {
                if (line.startsWith("-") || line.startsWith("*") || line.matches("^\\d+[.)].*")) {
                    criteria.add(stripBullet(line));
                    continue;
                }
                inAcceptance = false;
            }
            // Split semicolon clauses into separate requirements where meaningful.
            for (String clause : line.split(";")) {
                String c = stripBullet(clause.trim());
                if (c.length() >= 4) lines.add(c);
            }
        }
        int reqIndex = 1;
        for (String line : lines) {
            String classification = classify(line);
            if (EtoRequirementClass.EXCLUDED.name().equals(classification)) {
                // Excluded constraints are recorded explicitly, never implemented.
            }
            String id = String.format(Locale.ROOT, "REQ-%03d", reqIndex++);
            String criterion = "";
            if (EtoRequirementClass.MANDATORY.name().equals(classification)) {
                for (String explicit : criteria) {
                    if (explicit.length() >= 3 && similarity(line, explicit) > 0.0d) {
                        criterion = explicit;
                        break;
                    }
                }
                if (criterion.isBlank()) {
                    criterion = "Observable check: " + line;
                }
            }
            requirements.add(new EtoRequirement(id, workflowId, line, classification,
                    criterion, "RESOLVED", "", Instant.now()));
        }
        if (requirements.isEmpty()) {
            requirements.add(new EtoRequirement("REQ-001", workflowId,
                    text.isBlank() ? "Complete the requested engineering assignment" : text.trim(),
                    EtoRequirementClass.MANDATORY.name(),
                    "Observable check: the requested deliverables exist and pass verification",
                    "RESOLVED", "", Instant.now()));
        }
        // Attach explicit acceptance criteria to requirements and ensure every mandatory has one.
        boolean mandatoryExists = requirements.stream().anyMatch(r ->
                EtoRequirementClass.MANDATORY.name().equals(r.classification()));
        if (!explicitAcceptance) {
            String assumption = "No explicit acceptance criteria were provided; observable "
                    + "acceptance criteria were derived from mandatory requirements.";
            assumptions.add(assumption);
            addAssumption(workflowId, clarifications, assumption,
                    "Assumption to avoid unnecessary interruption; user may correct it.");
            if (mandatoryExists) {
                explicitAcceptance = false; // distinguishable in report
            }
        } else {
            // merge explicit criteria into requirements lacking specific criterion
            for (String explicit : criteria) {
                boolean matched = false;
                for (EtoRequirement r : requirements) {
                    if (explicit.toLowerCase(Locale.ROOT).contains(
                            r.description().toLowerCase(Locale.ROOT))) {
                        matched = true;
                        break;
                    }
                }
                if (!matched && !requirements.isEmpty()) {
                    // Acceptance criteria are tracked separately; derive traceability later.
                }
            }
        }
        // Non-blocking assumptions for unspecified details.
        if (Pattern.compile("(?i)\\b(internal|class name|naming|formatting|style|"
                + "implementation detail|which library|library version|convention|"
                + "unspecified)\\b").matcher(text).find()) {
            String assumption = "Unspecified internal implementation details follow existing "
                    + "repository conventions; no functional impact.";
            assumptions.add(assumption);
            addAssumption(workflowId, clarifications, assumption,
                    "Non-blocking detail can be chosen from existing project conventions.");
        }
        // Conditional/informational handled by classification; record assumption about defaults.
        assumptions.add("Default technical choices follow the existing EVO-Code architecture "
                + "and conventions.");
        addAssumption(workflowId, clarifications, assumptions.get(assumptions.size() - 1),
                "Non-blocking project convention assumption.");

        // Blocking questions are unique per question to avoid duplicates.
        Set<String> seen = new LinkedHashSet<>();
        List<EtoClarification> filtered = new ArrayList<>();
        for (EtoClarification c : clarifications) {
            if (seen.add(c.question())) filtered.add(c);
        }
        return new Result(workflowId, requirements, filtered, List.copyOf(assumptions),
                List.copyOf(hints), explicitAcceptance, List.copyOf(blocking),
                List.copyOf(criteria));
    }

    private void extractResourceHints(String text, Set<String> hints) {
        Matcher m = RESOURCE_TOKEN.matcher(text);
        while (m.find()) {
            String token = m.group().trim();
            if (token.toLowerCase(Locale.ROOT).startsWith("resource")) continue;
            hints.add(token);
        }
    }

    private static boolean containsRequirementConstraint(String lower, String phrase) {
        return lower.contains(phrase) && (lower.contains("must") || lower.contains("shall")
                || lower.contains("require"));
    }

    private static String classify(String line) {
        String l = line.toLowerCase(Locale.ROOT);
        if (l.contains("out of scope") || l.contains("do not ") || l.contains("must not")
                || l.contains("never ") || l.contains("exclude") || l.contains("not required")
                || l.contains("won't") || l.contains("will not")) {
            return EtoRequirementClass.EXCLUDED.name();
        }
        if (l.contains("optional") || l.contains("nice to have") || l.startsWith("may ")
                || l.contains(" may ") || l.contains("could ")) {
            return EtoRequirementClass.OPTIONAL.name();
        }
        if (l.contains("note:") || l.contains("context:") || l.contains("background")
                || l.contains("informational") || l.contains("for information")) {
            return EtoRequirementClass.INFORMATIONAL.name();
        }
        // A requirement is CONDITIONAL only when the requirement itself is gated by a
        // condition (e.g. "If X then Y", "When X, do Y", "Depending on X ..."). An
        // imperative requirement that merely contains a conditional clause ("Fix X so
        // it returns 0 when start > end") remains MANDATORY; otherwise real defects
        // are misclassified and never planned/verified.
        if (l.startsWith("if ") || l.startsWith("when ") || l.startsWith("whenever ")
                || l.startsWith("unless ") || l.startsWith("provided that ")
                || l.startsWith("only if ") || l.contains(" depending on ")
                || l.contains(" only if ") || l.matches("(?s).*\\bif\\b.*\\bthen\\b.*")) {
            return EtoRequirementClass.CONDITIONAL.name();
        }
        if (Pattern.compile("(?i)\\b(must|shall|should|required|need|support|implement|fix|add|"
                + "create|ensure|return|verify|persist|run|expose|reject|delete|handle|allow|"
                + "prevent|keep|preserve|validate|test|provide|use|manage|allocate|recover|"
                + "report|accept|resume|continue|ask|detect|discover|plan|refactor|compare|record|document|design|review|evaluate|choose|update|modify|change|write|replace|rename|optimize|migrate|integrate|assess|resolve|extract|split|merge|simplify|introduce)\\b").matcher(l).find()
                || line.startsWith("-") || line.startsWith("*") || line.matches("^\\d+[.)].*")) {
            return EtoRequirementClass.MANDATORY.name();
        }
        return EtoRequirementClass.INFORMATIONAL.name();
    }

    private static String stripBullet(String line) {
        return line.replaceFirst("^[-*]\\s*", "").replaceFirst("^\\d+[.)]\\s*", "").trim();
    }

    private void addBlocking(String workflowId, List<EtoClarification> list, List<String> blocking,
                             String subject, String reason, String question) {
        list.add(new EtoClarification(UUID.randomUUID().toString(), workflowId,
                EtoClarification.KIND_QUESTION, true, question, reason, "", EtoClarification.OPEN,
                Instant.now(), null));
        blocking.add(question);
    }

    private void addAssumption(String workflowId, List<EtoClarification> list,
                               String assumption, String reason) {
        if (assumption == null || assumption.isBlank()) return;
        boolean exists = list.stream().anyMatch(c ->
                EtoClarification.KIND_ASSUMPTION.equals(c.kind())
                        && c.question().equals(assumption));
        if (!exists) {
            list.add(new EtoClarification(UUID.randomUUID().toString(), workflowId,
                    EtoClarification.KIND_ASSUMPTION, false, assumption, reason,
                    "Adopted by ETO (non-blocking)", EtoClarification.ANSWERED,
                    Instant.now(), Instant.now()));
        }
    }

    private static double similarity(String a, String b) {
        String la = a.toLowerCase(Locale.ROOT);
        String lb = b.toLowerCase(Locale.ROOT);
        int common = 0;
        for (String token : la.split("\\W+")) {
            if (token.length() > 3 && lb.contains(token)) common++;
        }
        return common;
    }

    private static String shorten(String text, int max) {
        String t = text.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
