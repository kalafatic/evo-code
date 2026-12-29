package eu.kalafatic.evocode.core.eto;

/** The thirteen ETO engineering stages. */
public enum EtoStage {
    REQUIREMENTS,
    CLARIFICATION,
    DISCOVERY,
    RESOURCE_PLANNING,
    BUSINESS_ANALYSIS,
    TECHNICAL_DESIGN,
    IMPLEMENTATION_PLANNING,
    TEST_PLANNING,
    IMPLEMENTATION,
    VERIFICATION,
    ITERATION,
    ACCEPTANCE,
    DELIVERY;

    public static EtoStage parse(String value) {
        if (value == null || value.isBlank()) {
            return REQUIREMENTS;
        }
        return valueOf(value.trim().toUpperCase(java.util.Locale.ROOT).replace('-', '_'));
    }
}
