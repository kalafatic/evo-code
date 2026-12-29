package eu.kalafatic.evocode.harness.eto;

import eu.kalafatic.evocode.core.eto.EtoAcceptanceCriterion;
import eu.kalafatic.evocode.core.eto.EtoClarification;
import eu.kalafatic.evocode.core.eto.EtoRequirement;
import eu.kalafatic.evocode.core.eto.EtoResourceLease;
import eu.kalafatic.evocode.core.eto.EtoTask;
import eu.kalafatic.evocode.core.eto.EtoTestPlanItem;
import eu.kalafatic.evocode.core.eto.EtoWorkflow;

import java.util.List;

/** Builds the final evidence-based ETO delivery report exclusively from persisted state. */
public final class EtoReportBuilder {

    public String build(EtoWorkflow wf, String completionStatus,
                        List<EtoRequirement> requirements,
                        List<EtoClarification> clarifications,
                        List<EtoTask> tasks, List<EtoTestPlanItem> tests,
                        List<EtoAcceptanceCriterion> acceptance,
                        List<EtoResourceLease> leases, List<String> events) {
        StringBuilder out = new StringBuilder();
        out.append("# ETO Delivery Report — ").append(wf.title()).append("\n\n");
        out.append("- Workflow ID: `").append(wf.id()).append("`\n");
        out.append("- Final state: **").append(wf.state()).append("**\n");
        out.append("- Completion status: **").append(completionStatus).append("**\n");
        out.append("- Stage: ").append(wf.stage()).append("\n");
        out.append("- Generated from persisted workflow evidence at ")
                .append(java.time.Instant.now()).append("\n\n");
        out.append("## 1. Original objective\n").append(wf.assignment()).append("\n\n");
        out.append("## 2. Requirements summary\n");
        for (EtoRequirement r : requirements) {
            out.append("- **").append(r.id()).append("** [").append(r.classification())
                    .append("] ").append(r.description()).append("\n");
            if (!r.acceptanceCriterion().isBlank()) {
                out.append("  - Acceptance: ").append(r.acceptanceCriterion()).append("\n");
            }
            if (!r.traceability().isBlank()) {
                out.append("  - Traceability: ").append(r.traceability()).append("\n");
            }
        }
        out.append("\n## 3. Clarifications and assumptions\n");
        if (clarifications.isEmpty()) out.append("- None recorded.\n");
        for (EtoClarification c : clarifications) {
            out.append("- [").append(c.kind()).append(c.blocking() ? ", BLOCKING" : ", non-blocking")
                    .append("] ").append(c.question());
            if (!c.answer().isBlank()) out.append(" -> ").append(c.answer());
            out.append(" (").append(c.status()).append(")\n");
        }
        out.append("\n## 4. Discovery findings\n```json\n")
                .append(wf.discoveryJson().length() > 6000
                        ? wf.discoveryJson().substring(0, 6000) + "…" : wf.discoveryJson())
                .append("\n```\n\n");
        out.append("## 5. Business analysis\n").append(wf.businessAnalysis()).append("\n\n");
        out.append("## 6. Technical design\n").append(wf.technicalDesign()).append("\n\n");
        out.append("## 7. Implementation plan and execution\n");
        for (EtoTask t : tasks) {
            out.append("- **").append(t.id()).append("** [").append(t.status()).append("] ")
                    .append(t.title()).append(" (attempts=").append(t.attempts())
                    .append(", deps=").append(t.dependencies())
                    .append(", reqs=").append(t.requirementIds()).append(")\n");
            if (!t.error().isBlank()) out.append("  - Error: ").append(shorten(t.error(), 300))
                    .append("\n");
            if (!t.evidence().isBlank()) out.append("  - Evidence: ")
                    .append(shorten(t.evidence(), 500)).append("\n");
        }
        out.append("\n## 8. Verification and test results\n");
        for (EtoTestPlanItem t : tests) {
            out.append("- **").append(t.id()).append("** [").append(t.status()).append("] ")
                    .append(t.description()).append(" (req=").append(t.requirementId())
                    .append(", task=").append(t.taskId()).append(", command=`")
                    .append(t.command()).append("`)\n");
            if (!t.evidence().isBlank()) out.append("  - Evidence: ")
                    .append(shorten(t.evidence(), 500)).append("\n");
        }
        out.append("\n## 9. Acceptance criteria and evidence\n");
        for (EtoAcceptanceCriterion a : acceptance) {
            out.append("- **").append(a.id()).append("** [").append(a.status()).append("] ")
                    .append(a.criterion()).append(" (mandatory=").append(a.mandatory())
                    .append(", req=").append(a.requirementId()).append(")\n");
            if (!a.evidence().isBlank()) out.append("  - Evidence: ")
                    .append(shorten(a.evidence(), 400)).append("\n");
        }
        out.append("\n## 10. Resource usage\n");
        if (leases.isEmpty()) out.append("- No resource leases recorded.\n");
        for (EtoResourceLease l : leases) {
            out.append("- ").append(l.resourceType()).append(" requested=")
                    .append(l.requested()).append(" granted=").append(l.granted())
                    .append(" ").append(l.unit()).append(" state=").append(l.state())
                    .append(" task=").append(l.taskId());
            if (!l.details().isBlank()) out.append(" — ").append(l.details());
            out.append("\n");
        }
        out.append("\n## 11. Failures and recovery\n");
        boolean anyRecovery = false;
        for (String e : events) {
            if (e.contains("RECOVERY") || e.contains("FAILURE") || e.contains("INTERRUPTED")
                    || e.contains("RECOVERED")) {
                out.append("- ").append(shorten(e, 500)).append("\n");
                anyRecovery = true;
            }
        }
        if (!anyRecovery) out.append("- No failures or recovery actions recorded.\n");
        out.append("\n## 12. Delivery status and outstanding work\n");
        out.append("- Workflow state: ").append(wf.state()).append("\n");
        out.append("- Completion status: ").append(completionStatus).append("\n");
        if (!wf.blocker().isBlank()) out.append("- Blocker: ").append(wf.blocker()).append("\n");
        if (!wf.lastError().isBlank()) out.append("- Last error: ")
                .append(shorten(wf.lastError(), 500)).append("\n");
        out.append("\n### Status classification\n");
        for (EtoTask t : tasks) {
            String cls = switch (t.status()) {
                case "COMPLETED" -> "IMPLEMENTED (see verification evidence)";
                case "FAILED", "BLOCKED" -> "BLOCKED/FAILED";
                case "RUNNING", "PENDING" -> "PLANNED BUT NOT IMPLEMENTED";
                default -> t.status();
            };
            out.append("- ").append(t.id()).append(": ").append(cls).append("\n");
        }
        out.append("\n### Recommended next action\n");
        if ("COMPLETED".equals(completionStatus)) {
            out.append("Deliver and archive the verified implementation.\n");
        } else if (!wf.blocker().isBlank()) {
            out.append("Resolve the blocker and resume the workflow.\n");
        } else {
            out.append("Review outstanding requirements/tests and resume implementation or "
                    + "supply missing verification evidence.\n");
        }
        return out.toString();
    }

    private static String shorten(String text, int max) {
        if (text == null) return "";
        String s = text.replace('\n', ' ');
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
