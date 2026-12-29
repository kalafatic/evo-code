package eu.kalafatic.evocode.harness.desktop;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Small immutable data model shared by desktop discovery, backends, accessibility and
 * tools. These records are serialization-friendly (Jackson) and contain no native
 * handles; native pointers live only inside provider implementations.
 */
public final class DesktopModels {

    private DesktopModels() {
    }

    /** Screen rectangle in the documented virtual-desktop coordinate system. */
    public record Bounds(int x, int y, int width, int height) {
        public Bounds {
            width = Math.max(0, width);
            height = Math.max(0, height);
        }

        public int centerX() {
            return x + width / 2;
        }

        public int centerY() {
            return y + height / 2;
        }

        public boolean contains(int px, int py) {
            return px >= x && py >= y && px < x + width && py < y + height;
        }
    }

    public record DisplayInfo(
            String id,
            boolean primary,
            Bounds bounds,
            double scaleX,
            double scaleY
    ) {
    }

    /**
     * One visible/top-level desktop window. {@code id} is the stable backend window
     * identifier for the lifetime of that window (X11 window id on X11).
     */
    public record WindowInfo(
            String id,
            String title,
            String application,
            String className,
            int pid,
            String role,
            Bounds bounds,
            boolean active,
            boolean minimized,
            boolean maximized,
            boolean visible,
            int desktop,
            long stackOrder
    ) {
    }

    /** Actual detected desktop capabilities; never claims unsupported operations. */
    public record Capabilities(
            String os,
            String desktopEnvironment,
            String sessionType,
            String backend,
            String backendDetail,
            boolean enabled,
            boolean desktopAvailable,
            boolean screenshotAvailable,
            boolean inputAvailable,
            boolean windowManagementAvailable,
            boolean accessibilityAvailable,
            boolean clipboardAvailable,
            boolean permissionsSufficient,
            int displayCount,
            List<String> limitations,
            Map<String, Object> details
    ) {
    }

    /** One semantic/screen element returned by accessibility or visual inspection. */
    public record ElementInfo(
            String refId,
            String role,
            String name,
            String description,
            String value,
            Set<String> states,
            List<String> actions,
            Bounds bounds,
            String windowId,
            String application,
            int childCount
    ) {
    }

    /** Bounded accessibility tree node. Children may be empty when limits truncate. */
    public record AccessibleNode(
            String refId,
            String role,
            String name,
            String description,
            String value,
            Set<String> states,
            List<String> actions,
            Bounds bounds,
            int childCount,
            List<AccessibleNode> children
    ) {
    }

    /**
     * Result of one desktop operation. {@code strategy} explicitly identifies how the
     * action was attempted ({@code read_only}, {@code semantic}, {@code
     * visual_coordinate}, {@code backend}); it is never fabricated as semantic when
     * coordinates were used.
     */
    public record DesktopResult(
            boolean success,
            String operation,
            String code,
            String strategy,
            String message,
            String error,
            String verification,
            Map<String, Object> data
    ) {
        public static DesktopResult ok(String operation, String strategy, String message,
                                       Map<String, Object> data) {
            return new DesktopResult(true, operation, "OK", strategy, message, "",
                    String.valueOf(data == null ? "" : data.getOrDefault("verification", "none")),
                    data == null ? Map.of() : data);
        }

        public static DesktopResult failure(String operation, String code, String strategy,
                                            String error, Map<String, Object> data) {
            return new DesktopResult(false, operation, code == null ? "ERROR" : code,
                    strategy, "", error == null ? "Desktop operation failed" : error,
                    "failed", data == null ? Map.of() : data);
        }
    }

    /** Structured exception with a stable machine-readable code. */
    public static final class DesktopException extends RuntimeException {
        private final String code;

        public DesktopException(String code, String message) {
            super(message);
            this.code = code == null || code.isBlank() ? "DESKTOP_ERROR" : code;
        }

        public DesktopException(String code, String message, Throwable cause) {
            super(message, cause);
            this.code = code == null || code.isBlank() ? "DESKTOP_ERROR" : code;
        }

        public String code() {
            return code;
        }
    }
}
