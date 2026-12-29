package eu.kalafatic.evocode.core.eto;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Explicit persisted states of an Engineering Task Orchestration (ETO) workflow. */
public enum EtoState {
    RECEIVED,
    REQUIREMENTS_ANALYSIS,
    CLARIFICATION_REQUIRED,
    WAITING_FOR_USER,
    DISCOVERY,
    RESOURCE_PLANNING,
    WAITING_FOR_RESOURCES,
    BUSINESS_ANALYSIS,
    TECHNICAL_DESIGN,
    IMPLEMENTATION_PLANNING,
    TEST_PLANNING,
    READY_FOR_IMPLEMENTATION,
    IMPLEMENTING,
    VERIFYING,
    RECOVERY,
    PAUSED,
    BLOCKED,
    ACCEPTANCE,
    COMPLETED,
    FAILED,
    CANCELLED;

    private static final Map<EtoState, Set<EtoState>> TRANSITIONS = build();

    private static Map<EtoState, Set<EtoState>> build() {
        Map<EtoState, Set<EtoState>> map = new EnumMap<>(EtoState.class);
        map.put(RECEIVED, EnumSet.of(REQUIREMENTS_ANALYSIS, PAUSED, BLOCKED,
                CANCELLED, FAILED));
        map.put(REQUIREMENTS_ANALYSIS, EnumSet.of(CLARIFICATION_REQUIRED, DISCOVERY,
                PAUSED, BLOCKED, CANCELLED, FAILED));
        map.put(CLARIFICATION_REQUIRED, EnumSet.of(WAITING_FOR_USER, REQUIREMENTS_ANALYSIS,
                DISCOVERY, PAUSED, BLOCKED, CANCELLED, FAILED));
        map.put(WAITING_FOR_USER, EnumSet.of(REQUIREMENTS_ANALYSIS, CLARIFICATION_REQUIRED,
                DISCOVERY, RESOURCE_PLANNING, BUSINESS_ANALYSIS, PAUSED, BLOCKED,
                CANCELLED, FAILED));
        map.put(DISCOVERY, EnumSet.of(RESOURCE_PLANNING, WAITING_FOR_RESOURCES,
                BUSINESS_ANALYSIS, TECHNICAL_DESIGN, PAUSED, BLOCKED, CANCELLED, FAILED));
        map.put(RESOURCE_PLANNING, EnumSet.of(WAITING_FOR_RESOURCES, BUSINESS_ANALYSIS,
                TECHNICAL_DESIGN, PAUSED, BLOCKED, CANCELLED, FAILED));
        map.put(WAITING_FOR_RESOURCES, EnumSet.of(RESOURCE_PLANNING, BUSINESS_ANALYSIS,
                TECHNICAL_DESIGN, PAUSED, BLOCKED, CANCELLED, FAILED));
        map.put(BUSINESS_ANALYSIS, EnumSet.of(TECHNICAL_DESIGN, IMPLEMENTATION_PLANNING,
                TEST_PLANNING, PAUSED, BLOCKED, CANCELLED, FAILED));
        map.put(TECHNICAL_DESIGN, EnumSet.of(IMPLEMENTATION_PLANNING, TEST_PLANNING,
                BUSINESS_ANALYSIS, PAUSED, BLOCKED, CANCELLED, FAILED));
        map.put(IMPLEMENTATION_PLANNING, EnumSet.of(TEST_PLANNING,
                READY_FOR_IMPLEMENTATION, TECHNICAL_DESIGN, PAUSED, BLOCKED, CANCELLED,
                FAILED));
        map.put(TEST_PLANNING, EnumSet.of(READY_FOR_IMPLEMENTATION,
                IMPLEMENTATION_PLANNING, PAUSED, BLOCKED, CANCELLED, FAILED));
        map.put(READY_FOR_IMPLEMENTATION, EnumSet.of(IMPLEMENTING, WAITING_FOR_RESOURCES,
                IMPLEMENTATION_PLANNING, TEST_PLANNING, PAUSED, BLOCKED, CANCELLED, FAILED));
        map.put(IMPLEMENTING, EnumSet.of(VERIFYING, RECOVERY, WAITING_FOR_RESOURCES,
                READY_FOR_IMPLEMENTATION, PAUSED, BLOCKED, CANCELLED, FAILED));
        map.put(VERIFYING, EnumSet.of(IMPLEMENTING, RECOVERY, WAITING_FOR_RESOURCES,
                ACCEPTANCE, PAUSED, BLOCKED, CANCELLED, FAILED));
        map.put(RECOVERY, EnumSet.of(IMPLEMENTING, VERIFYING, READY_FOR_IMPLEMENTATION,
                RESOURCE_PLANNING, ACCEPTANCE, PAUSED, BLOCKED, CANCELLED, FAILED));
        map.put(PAUSED, EnumSet.of(REQUIREMENTS_ANALYSIS, CLARIFICATION_REQUIRED,
                WAITING_FOR_USER, DISCOVERY, RESOURCE_PLANNING, WAITING_FOR_RESOURCES,
                BUSINESS_ANALYSIS, TECHNICAL_DESIGN, IMPLEMENTATION_PLANNING, TEST_PLANNING,
                READY_FOR_IMPLEMENTATION, IMPLEMENTING, VERIFYING, RECOVERY, ACCEPTANCE,
                CANCELLED, FAILED));
        map.put(BLOCKED, EnumSet.of(REQUIREMENTS_ANALYSIS, CLARIFICATION_REQUIRED,
                WAITING_FOR_USER, DISCOVERY, RESOURCE_PLANNING, WAITING_FOR_RESOURCES,
                BUSINESS_ANALYSIS, TECHNICAL_DESIGN, IMPLEMENTATION_PLANNING, TEST_PLANNING,
                READY_FOR_IMPLEMENTATION, IMPLEMENTING, VERIFYING, RECOVERY, ACCEPTANCE,
                PAUSED, CANCELLED, FAILED));
        map.put(ACCEPTANCE, EnumSet.of(COMPLETED, IMPLEMENTING, RECOVERY, BLOCKED,
                PAUSED, FAILED, CANCELLED));
        map.put(COMPLETED, EnumSet.noneOf(EtoState.class));
        map.put(FAILED, EnumSet.noneOf(EtoState.class));
        map.put(CANCELLED, EnumSet.noneOf(EtoState.class));
        return map;
    }

    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED || this == CANCELLED;
    }

    public Set<EtoState> allowedNext() {
        return TRANSITIONS.getOrDefault(this, Set.of());
    }

    public boolean canTransitionTo(EtoState next) {
        return next != null && allowedNext().contains(next);
    }

    public static EtoState parse(String value) {
        if (value == null || value.isBlank()) {
            return RECEIVED;
        }
        return valueOf(value.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
    }

    public static boolean isValidTransition(String from, String to) {
        try {
            return parse(from).canTransitionTo(parse(to));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
