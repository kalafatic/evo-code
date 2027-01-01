package eu.kalafatic.evocode.harness.desktop;

import eu.kalafatic.evocode.harness.desktop.DesktopModels.AccessibleNode;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.Bounds;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.DesktopException;
import eu.kalafatic.evocode.harness.desktop.DesktopModels.ElementInfo;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Linux AT-SPI2 accessibility provider implemented natively with Java 25 FFM against the
 * system {@code libatspi.so.0}, {@code libgobject-2.0.so.0} and {@code libglib-2.0.so.0}.
 * Accessibility is optional: if the library or bus is unavailable the provider reports
 * the exact reason and no semantic tree is fabricated.
 *
 * <p>Element references use a locator (application process + name, child-index path from
 * the application root) plus a snapshot (role/name/description). Every operation resolves
 * and validates the locator; if the UI changed and the element no longer matches the
 * snapshot, the operation fails with {@code STALE_ELEMENT_REFERENCE} instead of silently
 * resolving another element.</p>
 */
public final class AtspiAccessibilityProvider implements AutoCloseable {

    private static final Linker LINKER = Linker.nativeLinker();

    // AT-SPI state enum values (at-spi2-core stable wire enum).
    private static final int STATE_ACTIVE = 1;
    private static final int STATE_CHECKED = 4;
    private static final int STATE_COLLAPSED = 5;
    private static final int STATE_DEFUNCT = 6;
    private static final int STATE_EDITABLE = 7;
    private static final int STATE_ENABLED = 8;
    private static final int STATE_EXPANDABLE = 9;
    private static final int STATE_EXPANDED = 10;
    private static final int STATE_FOCUSABLE = 11;
    private static final int STATE_FOCUSED = 12;
    private static final int STATE_HAS_TOOLTIP = 13;
    private static final int STATE_HORIZONTAL = 14;
    private static final int STATE_ICONIFIED = 15;
    private static final int STATE_MODAL = 16;
    private static final int STATE_MULTI_LINE = 17;
    private static final int STATE_MULTISELECTABLE = 18;
    private static final int STATE_OPAQUE = 19;
    private static final int STATE_PRESSED = 20;
    private static final int STATE_RESIZABLE = 21;
    private static final int STATE_SELECTABLE = 22;
    private static final int STATE_SELECTED = 23;
    private static final int STATE_SENSITIVE = 24;
    private static final int STATE_SHOWING = 25;
    private static final int STATE_SINGLE_LINE = 26;
    private static final int STATE_STALE = 27;
    private static final int STATE_TRANSIENT = 28;
    private static final int STATE_VERTICAL = 29;
    private static final int STATE_VISIBLE = 30;
    private static final int STATE_MANAGES_DESCENDANTS = 31;
    private static final int STATE_INDETERMINATE = 32;
    private static final int STATE_REQUIRED = 33;
    private static final int STATE_TRUNCATED = 34;
    private static final int STATE_ANIMATED = 35;
    private static final int STATE_INVALID_ENTRY = 36;
    private static final int STATE_SUPPORTS_AUTOCOMPLETION = 37;
    private static final int STATE_SELECTABLE_TEXT = 38;
    private static final int STATE_IS_DEFAULT = 39;
    private static final int STATE_VISITED = 40;
    private static final int STATE_CHECKABLE = 41;
    private static final int STATE_HAS_POPUP = 42;
    private static final int STATE_READ_ONLY = 43;

    private static final Map<Integer, String> STATE_NAMES = new LinkedHashMap<>();

    static {
        STATE_NAMES.put(STATE_ACTIVE, "active");
        STATE_NAMES.put(STATE_CHECKED, "checked");
        STATE_NAMES.put(STATE_COLLAPSED, "collapsed");
        STATE_NAMES.put(STATE_DEFUNCT, "defunct");
        STATE_NAMES.put(STATE_EDITABLE, "editable");
        STATE_NAMES.put(STATE_ENABLED, "enabled");
        STATE_NAMES.put(STATE_EXPANDABLE, "expandable");
        STATE_NAMES.put(STATE_EXPANDED, "expanded");
        STATE_NAMES.put(STATE_FOCUSABLE, "focusable");
        STATE_NAMES.put(STATE_FOCUSED, "focused");
        STATE_NAMES.put(STATE_HAS_TOOLTIP, "has-tooltip");
        STATE_NAMES.put(STATE_HORIZONTAL, "horizontal");
        STATE_NAMES.put(STATE_ICONIFIED, "iconified");
        STATE_NAMES.put(STATE_MODAL, "modal");
        STATE_NAMES.put(STATE_MULTI_LINE, "multi-line");
        STATE_NAMES.put(STATE_MULTISELECTABLE, "multiselectable");
        STATE_NAMES.put(STATE_OPAQUE, "opaque");
        STATE_NAMES.put(STATE_PRESSED, "pressed");
        STATE_NAMES.put(STATE_RESIZABLE, "resizable");
        STATE_NAMES.put(STATE_SELECTABLE, "selectable");
        STATE_NAMES.put(STATE_SELECTED, "selected");
        STATE_NAMES.put(STATE_SENSITIVE, "sensitive");
        STATE_NAMES.put(STATE_SHOWING, "showing");
        STATE_NAMES.put(STATE_SINGLE_LINE, "single-line");
        STATE_NAMES.put(STATE_STALE, "stale");
        STATE_NAMES.put(STATE_TRANSIENT, "transient");
        STATE_NAMES.put(STATE_VERTICAL, "vertical");
        STATE_NAMES.put(STATE_VISIBLE, "visible");
        STATE_NAMES.put(STATE_MANAGES_DESCENDANTS, "manages-descendants");
        STATE_NAMES.put(STATE_INDETERMINATE, "indeterminate");
        STATE_NAMES.put(STATE_REQUIRED, "required");
        STATE_NAMES.put(STATE_TRUNCATED, "truncated");
        STATE_NAMES.put(STATE_ANIMATED, "animated");
        STATE_NAMES.put(STATE_INVALID_ENTRY, "invalid-entry");
        STATE_NAMES.put(STATE_SUPPORTS_AUTOCOMPLETION, "supports-autocompletion");
        STATE_NAMES.put(STATE_SELECTABLE_TEXT, "selectable-text");
        STATE_NAMES.put(STATE_IS_DEFAULT, "is-default");
        STATE_NAMES.put(STATE_VISITED, "visited");
        STATE_NAMES.put(STATE_CHECKABLE, "checkable");
        STATE_NAMES.put(STATE_HAS_POPUP, "has-popup");
        STATE_NAMES.put(STATE_READ_ONLY, "read-only");
    }

    /** Scope selector used to locate the accessibility root (window/application). */
    public record ScopeSelector(String windowId, String application, Integer pid, String title) {
        public static ScopeSelector active() {
            return new ScopeSelector(null, null, null, null);
        }
    }

    public record ApplicationInfo(String name, int pid) {
    }

    public record Locator(int appPid, String appName, List<Integer> path, String role,
                          String name, String description) {
        public Locator {
            path = path == null ? List.of() : List.copyOf(path);
            role = role == null ? "" : role;
            name = name == null ? "" : name;
            description = description == null ? "" : description;
        }
    }

    public record ScopeInfo(String application, int pid, String windowId, String rootRole,
                            String rootName, Locator rootLocator, boolean windowMatched) {
    }

    public record ElementData(ElementInfo element, Locator locator) {
    }

    public record TreeData(ScopeInfo scope, ElementInfo root, List<TreeNode> nodes,
                           boolean truncated, int nodeCount, long elapsedMs) {
        public record TreeNode(ElementInfo element, Locator locator, int depth) {
        }
    }

    public record ElementQuery(String role, String name, String nameContains,
                               String descriptionContains,
                               Set<String> requiredStates, Set<String> forbiddenStates,
                               Boolean enabled, Boolean checked, Boolean selected,
                               Boolean expanded, Boolean focused, Boolean showing,
                               Integer maxDepth, Integer maxNodes) {
        public ElementQuery {
            requiredStates = requiredStates == null ? Set.of() : Set.copyOf(requiredStates);
            forbiddenStates = forbiddenStates == null ? Set.of() : Set.copyOf(forbiddenStates);
        }
    }

    public record ElementValue(boolean hasValue, String text, Double numericValue,
                               boolean redacted, boolean editable) {
    }

    private volatile boolean initialized = false;
    private boolean available;
    private String unavailableReason = "AT-SPI provider not initialized yet";
    private final Object lock = new Object();
    // native handles (null when unavailable)
    private MethodHandle atspiInit;
    private MethodHandle atspiExit;
    private MethodHandle getDesktop;
    private MethodHandle getDesktopCount;
    private MethodHandle getName;
    private MethodHandle getRoleName;
    private MethodHandle getDescription;
    private MethodHandle getChildCount;
    private MethodHandle getChildAtIndex;
    private MethodHandle getParent;
    private MethodHandle getIndexInParent;
    private MethodHandle getProcessId;
    private MethodHandle getStateSet;
    private MethodHandle stateSetContains;
    private MethodHandle getActionIface;
    private MethodHandle actionCount;
    private MethodHandle actionName;
    private MethodHandle doAction;
    private MethodHandle getTextIface;
    private MethodHandle textCharCount;
    private MethodHandle textGetText;
    private MethodHandle getComponentIface;
    private MethodHandle componentExtents;
    private MethodHandle componentGrabFocus;
    private MethodHandle getValueIface;
    private MethodHandle valueCurrent;
    private MethodHandle valueText;
    private MethodHandle setCurrentValue;
    private MethodHandle getEditableTextIface;
    private MethodHandle setTextContents;
    private MethodHandle getSelectionIface;
    private MethodHandle selectionNSelected;
    private MethodHandle selectionSelectChild;
    private MethodHandle selectionIsChildSelected;
    private MethodHandle gFree;
    private MethodHandle gObjectUnref;

    public AtspiAccessibilityProvider() {
        // Native AT-SPI loading is lazy; see ensureLoaded().
    }

    private synchronized void ensureLoaded() {
        if (initialized) {
            return;
        }
        initialized = true;
        MethodHandle mInit = null;
        MethodHandle mExit = null;
        MethodHandle mGetDesktop = null;
        MethodHandle mGetDesktopCount = null;
        MethodHandle mGetName = null;
        MethodHandle mGetRoleName = null;
        MethodHandle mGetDescription = null;
        MethodHandle mGetChildCount = null;
        MethodHandle mGetChildAtIndex = null;
        MethodHandle mGetParent = null;
        MethodHandle mGetIndexInParent = null;
        MethodHandle mGetProcessId = null;
        MethodHandle mGetStateSet = null;
        MethodHandle mStateContains = null;
        MethodHandle mGetAction = null;
        MethodHandle mActionCount = null;
        MethodHandle mActionName = null;
        MethodHandle mDoAction = null;
        MethodHandle mGetText = null;
        MethodHandle mTextCount = null;
        MethodHandle mTextGet = null;
        MethodHandle mGetComponent = null;
        MethodHandle mComponentExtents = null;
        MethodHandle mComponentGrabFocus = null;
        MethodHandle mGetValue = null;
        MethodHandle mValueCurrent = null;
        MethodHandle mValueText = null;
        MethodHandle mSetCurrentValue = null;
        MethodHandle mGetEditable = null;
        MethodHandle mSetTextContents = null;
        MethodHandle mGetSelection = null;
        MethodHandle mSelectionN = null;
        MethodHandle mSelectionSelect = null;
        MethodHandle mSelectionIsSelected = null;
        MethodHandle mGFree = null;
        MethodHandle mUnref = null;
        boolean ok = false;
        String reason = "AT-SPI native libraries unavailable";
        try {
            SymbolLookup atspi = SymbolLookup.libraryLookup("libatspi.so.0", Arena.global());
            SymbolLookup glib = SymbolLookup.libraryLookup("libglib-2.0.so.0", Arena.global());
            SymbolLookup gobj = SymbolLookup.libraryLookup("libgobject-2.0.so.0", Arena.global());
            mInit = handle(atspi, "atspi_init", FunctionDescriptor.ofVoid());
            mExit = handle(atspi, "atspi_exit", FunctionDescriptor.ofVoid());
            mGetDesktop = handle(atspi, "atspi_get_desktop",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
            mGetDesktopCount = handle(atspi, "atspi_get_desktop_count",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT));
            mGetName = handle(atspi, "atspi_accessible_get_name",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS));
            mGetRoleName = handle(atspi, "atspi_accessible_get_role_name",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS));
            mGetDescription = handle(atspi, "atspi_accessible_get_description",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS));
            mGetChildCount = handle(atspi, "atspi_accessible_get_child_count",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS));
            mGetChildAtIndex = handle(atspi, "atspi_accessible_get_child_at_index",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
            mGetParent = handle(atspi, "atspi_accessible_get_parent",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            mGetIndexInParent = handle(atspi, "atspi_accessible_get_index_in_parent",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS));
            mGetProcessId = handle(atspi, "atspi_accessible_get_process_id",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS));
            mGetStateSet = handle(atspi, "atspi_accessible_get_state_set",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            mStateContains = handle(atspi, "atspi_state_set_contains",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT));
            mGetAction = handle(atspi, "atspi_accessible_get_action_iface",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            mActionCount = handle(atspi, "atspi_action_get_n_actions",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS));
            mActionName = handle(atspi, "atspi_action_get_action_name",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
            mDoAction = handle(atspi, "atspi_action_do_action",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
            mGetText = handle(atspi, "atspi_accessible_get_text_iface",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            mTextCount = handle(atspi, "atspi_text_get_character_count",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS));
            mTextGet = handle(atspi, "atspi_text_get_text",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS));
            mGetComponent = handle(atspi, "atspi_accessible_get_component_iface",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            mComponentExtents = handle(atspi, "atspi_component_get_extents",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
            mComponentGrabFocus = handle(atspi, "atspi_component_grab_focus",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS));
            mGetValue = handle(atspi, "atspi_accessible_get_value_iface",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            mValueCurrent = handle(atspi, "atspi_value_get_current_value",
                    FunctionDescriptor.of(ValueLayout.JAVA_DOUBLE, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS));
            mValueText = handle(atspi, "atspi_value_get_text",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS));
            mSetCurrentValue = handle(atspi, "atspi_value_set_current_value",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_DOUBLE, ValueLayout.ADDRESS));
            mGetEditable = handle(atspi, "atspi_accessible_get_editable_text_iface",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            mSetTextContents = handle(atspi, "atspi_editable_text_set_text_contents",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            mGetSelection = handle(atspi, "atspi_accessible_get_selection_iface",
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            mSelectionN = handle(atspi, "atspi_selection_get_n_selected_children",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS));
            mSelectionSelect = handle(atspi, "atspi_selection_select_child",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
            mSelectionIsSelected = handle(atspi, "atspi_selection_is_child_selected",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
            mGFree = handle(glib, "g_free",
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
            mUnref = handle(gobj, "g_object_unref",
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
            // AT-SPI2 client queries (atspi_get_desktop/child enumeration) work without the
            // process-global atspi_init(). Calling atspi_init() inside an Eclipse RCP/SWT
            // process enables the ATK bridge event source in the GTK main loop; with
            // Eclipse 2026-12 SWT this crashes natively in gtk_widget_is_sensitive()
            // during gtk_main_iteration_do(). Leave process-global init disabled.
            int desktops = (int) mGetDesktopCount.invokeExact();
            if (desktops < 0) {
                throw new IllegalStateException("AT-SPI desktop count unavailable");
            }
            MemorySegment desktop = (MemorySegment) mGetDesktop.invokeExact(0);
            if (desktop == null || desktop.address() == 0) {
                throw new IllegalStateException("AT-SPI desktop unavailable (no accessibility bus)");
            }
            int children = (int) mGetChildCount.invokeExact(desktop, MemorySegment.NULL);
            mUnref.invokeExact(desktop);
            if (children < 0) {
                throw new IllegalStateException("AT-SPI desktop child count failed");
            }
            ok = true;
        } catch (Throwable t) {
            ok = false;
            reason = "AT-SPI unavailable: " + (t.getMessage() == null
                    ? t.getClass().getSimpleName() : t.getMessage());
        }
        this.available = ok;
        this.unavailableReason = ok ? "" : reason;
        this.atspiInit = mInit;
        this.atspiExit = mExit;
        this.getDesktop = mGetDesktop;
        this.getDesktopCount = mGetDesktopCount;
        this.getName = mGetName;
        this.getRoleName = mGetRoleName;
        this.getDescription = mGetDescription;
        this.getChildCount = mGetChildCount;
        this.getChildAtIndex = mGetChildAtIndex;
        this.getParent = mGetParent;
        this.getIndexInParent = mGetIndexInParent;
        this.getProcessId = mGetProcessId;
        this.getStateSet = mGetStateSet;
        this.stateSetContains = mStateContains;
        this.getActionIface = mGetAction;
        this.actionCount = mActionCount;
        this.actionName = mActionName;
        this.doAction = mDoAction;
        this.getTextIface = mGetText;
        this.textCharCount = mTextCount;
        this.textGetText = mTextGet;
        this.getComponentIface = mGetComponent;
        this.componentExtents = mComponentExtents;
        this.componentGrabFocus = mComponentGrabFocus;
        this.getValueIface = mGetValue;
        this.valueCurrent = mValueCurrent;
        this.valueText = mValueText;
        this.setCurrentValue = mSetCurrentValue;
        this.getEditableTextIface = mGetEditable;
        this.setTextContents = mSetTextContents;
        this.getSelectionIface = mGetSelection;
        this.selectionNSelected = mSelectionN;
        this.selectionSelectChild = mSelectionSelect;
        this.selectionIsChildSelected = mSelectionIsSelected;
        this.gFree = mGFree;
        this.gObjectUnref = mUnref;
    }

    private static MethodHandle handle(SymbolLookup lookup, String name,
                                       FunctionDescriptor descriptor) {
        return LINKER.downcallHandle(lookup.find(name).orElseThrow(
                () -> new IllegalStateException("Missing AT-SPI symbol: " + name)), descriptor);
    }

    public boolean available() {
        ensureLoaded();
        return available;
    }

    public String unavailableReason() {
        ensureLoaded();
        return unavailableReason;
    }

    @Override
    public void close() {
        // AT-SPI initialization is process-wide and shared by every provider instance in
        // this JVM (tools, server views, tests). Do not call atspi_exit() here because a
        // later service/provider in the same process must still be able to query AT-SPI;
        // the library cleans up when the JVM exits.
    }

    public List<ApplicationInfo> applications() {
        requireAvailable();
        synchronized (lock) {
            List<ApplicationInfo> result = new ArrayList<>();
            MemorySegment desktop = null;
            try {
                desktop = (MemorySegment) getDesktop.invokeExact(0);
                if (desktop == null || desktop.address() == 0) {
                    return result;
                }
                int count = childCount(desktop);
                for (int i = 0; i < Math.min(count, 256); i++) {
                    MemorySegment app = childAt(desktop, i);
                    if (app == null) {
                        continue;
                    }
                    try {
                        String name = string(getName, app);
                        int pid = processId(app);
                        result.add(new ApplicationInfo(name == null ? "" : name, pid));
                    } finally {
                        unref(app);
                    }
                }
            } catch (Throwable t) {
                throw error("ACCESSIBILITY_ERROR", "Cannot enumerate AT-SPI applications", t);
            } finally {
                unref(desktop);
            }
            return result;
        }
    }

    /** Returns a bounded accessibility tree for the requested window/application scope. */
    public TreeData tree(ScopeSelector selector, int maxDepth, int maxNodes,
                         int maxValueChars) {
        requireAvailable();
        int depthLimit = Math.max(0, Math.min(20, maxDepth));
        int nodeLimit = Math.max(1, Math.min(5000, maxNodes));
        int valueLimit = Math.max(0, Math.min(20000, maxValueChars));
        long started = System.nanoTime();
        synchronized (lock) {
            MemorySegment desktop = null;
            MemorySegment root = null;
            List<TreeData.TreeNode> nodes = new ArrayList<>();
            boolean[] truncated = {false};
            try {
                ScopeResolution scope = resolveScope(selector);
                desktop = scope.desktop();
                root = scope.root();
                String windowId = selector == null ? null : selector.windowId();
                ElementInfo rootInfo = readElement(root, scope.rootPath(), valueLimit, false);
                MemorySegment rootPtr = root;
                root = null; // ownership transferred to walkTree
                walkTree(rootPtr, scope.rootPath(), rootInfo, 0, depthLimit, nodeLimit,
                        valueLimit, scope, nodes, truncated);
                int nodeCount = nodes.size() + 1;
                ScopeInfo scopeInfo = new ScopeInfo(scope.appName(), scope.appPid(),
                        windowId, rootInfo.role(), rootInfo.name(),
                        locator(scope, scope.rootPath(), rootInfo), scope.windowMatched());
                return new TreeData(scopeInfo, rootInfo, List.copyOf(nodes),
                        truncated[0], nodeCount, (System.nanoTime() - started) / 1_000_000L);
            } catch (DesktopException e) {
                throw e;
            } catch (Throwable t) {
                throw error("ACCESSIBILITY_ERROR", "Accessibility tree retrieval failed", t);
            } finally {
                unref(desktop);
            }
        }
    }

    private void walkTree(MemorySegment node, List<Integer> path, ElementInfo info,
                          int depth, int maxDepth, int maxNodes, int valueLimit,
                          ScopeResolution scope, List<TreeData.TreeNode> out,
                          boolean[] truncated) {
        try {
            if (depth > 0) {
                if (out.size() >= maxNodes) {
                    truncated[0] = true;
                    return;
                }
                out.add(new TreeData.TreeNode(info, locator(scope, path, info), depth));
            }
            if (depth >= maxDepth) {
                if (info.childCount() > 0) {
                    truncated[0] = true;
                }
                return;
            }
            int count = info.childCount();
            int limit = Math.min(count, 200);
            if (count > limit) {
                truncated[0] = true;
            }
            for (int i = 0; i < limit; i++) {
                if (out.size() >= maxNodes) {
                    truncated[0] = true;
                    break;
                }
                MemorySegment child = childAt(node, i);
                if (child == null) {
                    continue;
                }
                List<Integer> childPath = new ArrayList<>(path);
                childPath.add(i);
                ElementInfo childInfo;
                try {
                    childInfo = readElement(child, childPath, valueLimit, false);
                } catch (RuntimeException e) {
                    unref(child);
                    continue;
                }
                walkTree(child, childPath, childInfo, depth + 1, maxDepth, maxNodes,
                        valueLimit, scope, out, truncated);
                if (out.size() >= maxNodes) {
                    break;
                }
            }
        } finally {
            unref(node);
        }
    }

    /** Finds elements matching query in the requested scope (bounded DFS). */
    public List<ElementData> find(ScopeSelector selector, ElementQuery query, int maxResults) {
        requireAvailable();
        int limit = Math.max(1, Math.min(50, maxResults));
        int maxNodes = query == null || query.maxNodes() == null ? 1500
                : Math.max(1, Math.min(5000, query.maxNodes()));
        int maxDepth = query == null || query.maxDepth() == null ? 20
                : Math.max(0, Math.min(20, query.maxDepth()));
        ElementQuery effective = query == null
                ? new ElementQuery(null, null, null, null, Set.of(), Set.of(), null, null,
                null, null, null, null, null, null) : query;
        synchronized (lock) {
            MemorySegment desktop = null;
            MemorySegment root = null;
            try {
                ScopeResolution scope = resolveScope(selector);
                desktop = scope.desktop();
                root = scope.root();
                List<ElementData> matches = new ArrayList<>();
                int[] visited = {0};
                MemorySegment rootPtr = root;
                root = null;
                search(rootPtr, scope.rootPath(), 0, maxDepth, maxNodes, visited,
                        effective, scope, matches, limit);
                return matches;
            } catch (DesktopException e) {
                throw e;
            } catch (Throwable t) {
                throw error("ACCESSIBILITY_ERROR", "Accessibility search failed", t);
            } finally {
                unref(desktop);
            }
        }
    }

    private void search(MemorySegment node, List<Integer> path, int depth, int maxDepth,
                        int maxNodes, int[] visited, ElementQuery query,
                        ScopeResolution scope, List<ElementData> matches, int limit) {
        try {
            if (matches.size() >= limit || visited[0] >= maxNodes) {
                return;
            }
            visited[0]++;
            ElementInfo info = readElement(node, path, 1000, false);
            if (matches(info, query)) {
                matches.add(new ElementData(info, locator(scope, path, info)));
                if (matches.size() >= limit) {
                    return;
                }
            }
            if (depth >= maxDepth) {
                return;
            }
            int count = Math.min(info.childCount(), 200);
            for (int i = 0; i < count; i++) {
                if (matches.size() >= limit || visited[0] >= maxNodes) {
                    return;
                }
                MemorySegment child = childAt(node, i);
                if (child == null) {
                    continue;
                }
                List<Integer> childPath = new ArrayList<>(path);
                childPath.add(i);
                search(child, childPath, depth + 1, maxDepth, maxNodes, visited, query,
                        scope, matches, limit);
            }
        } finally {
            unref(node);
        }
    }

    private static boolean matches(ElementInfo info, ElementQuery query) {
        if (query == null) {
            return true;
        }
        if (query.role() != null && !query.role().isBlank()
                && !info.role().equalsIgnoreCase(query.role().strip())) {
            return false;
        }
        if (query.name() != null && !query.name().isBlank()
                && !info.name().equals(query.name())) {
            return false;
        }
        if (query.nameContains() != null && !query.nameContains().isBlank()
                && (info.name() == null || !info.name().toLowerCase(Locale.ROOT)
                .contains(query.nameContains().toLowerCase(Locale.ROOT)))) {
            return false;
        }
        if (query.descriptionContains() != null && !query.descriptionContains().isBlank()
                && (info.description() == null || !info.description().toLowerCase(Locale.ROOT)
                .contains(query.descriptionContains().toLowerCase(Locale.ROOT)))) {
            return false;
        }
        if (query.enabled() != null && info.states().contains("enabled")
                != query.enabled()) {
            return false;
        }
        if (query.checked() != null && info.states().contains("checked")
                != query.checked()) {
            return false;
        }
        if (query.selected() != null && info.states().contains("selected")
                != query.selected()) {
            return false;
        }
        if (query.expanded() != null && info.states().contains("expanded")
                != query.expanded()) {
            return false;
        }
        if (query.focused() != null && info.states().contains("focused")
                != query.focused()) {
            return false;
        }
        if (query.showing() != null && info.states().contains("showing")
                != query.showing()) {
            return false;
        }
        if (query.requiredStates() != null) {
            for (String state : query.requiredStates()) {
                if (!info.states().contains(state.toLowerCase(Locale.ROOT))) {
                    return false;
                }
            }
        }
        if (query.forbiddenStates() != null) {
            for (String state : query.forbiddenStates()) {
                if (info.states().contains(state.toLowerCase(Locale.ROOT))) {
                    return false;
                }
            }
        }
        return true;
    }

    public ElementInfo properties(Locator locator, int maxValueChars) {
        requireAvailable();
        synchronized (lock) {
            MemorySegment resolved = null;
            try {
                Resolved resolvedElement = resolveLocator(locator);
                resolved = resolvedElement.pointer();
                ElementInfo info = readElement(resolved, locator.path(),
                        Math.max(0, Math.min(20000, maxValueChars)), false);
                return new ElementInfo(info.refId(), info.role(), info.name(),
                        info.description(), info.value(), info.states(), info.actions(),
                        info.bounds(), resolvedElement.windowId(), locator.appName(),
                        info.childCount());
            } catch (DesktopException e) {
                throw e;
            } catch (Throwable t) {
                throw error("ACCESSIBILITY_ERROR", "Cannot read element properties", t);
            } finally {
                unref(resolved);
            }
        }
    }

    public ElementValue value(Locator locator) {
        requireAvailable();
        synchronized (lock) {
            MemorySegment resolved = null;
            try {
                Resolved resolvedElement = resolveLocator(locator);
                resolved = resolvedElement.pointer();
                return readValue(resolved, locator.role());
            } catch (DesktopException e) {
                throw e;
            } catch (Throwable t) {
                throw error("ACCESSIBILITY_ERROR", "Cannot read element value", t);
            } finally {
                unref(resolved);
            }
        }
    }

    public void focus(Locator locator) {
        requireAvailable();
        synchronized (lock) {
            MemorySegment resolved = null;
            try {
                Resolved resolvedElement = resolveLocator(locator);
                resolved = resolvedElement.pointer();
                MemorySegment component = (MemorySegment) getComponentIface.invokeExact(resolved);
                if (component == null || component.address() == 0) {
                    throw new DesktopException("ACTION_NOT_SUPPORTED",
                            "Element has no component interface (cannot focus): "
                                    + locator.role() + " " + locator.name());
                }
                int ok = (int) componentGrabFocus.invokeExact(component, MemorySegment.NULL);
                if (ok == 0) {
                    // Some toolkits (notably GTK) return false from grab_focus when the
                    // control is already focused or cannot take global focus. Confirm the
                    // accessible focused state before reporting a failure.
                    Set<String> states = readStates(resolved);
                    if (!states.contains("focused")) {
                        throw new DesktopException("ACTION_NOT_SUPPORTED",
                                "Element rejected focus request: " + locator.role() + " "
                                        + locator.name());
                    }
                }
            } catch (DesktopException e) {
                throw e;
            } catch (Throwable t) {
                throw error("ACCESSIBILITY_ERROR", "Focus failed", t);
            } finally {
                unref(resolved);
            }
        }
    }

    public List<String> actions(Locator locator) {
        requireAvailable();
        synchronized (lock) {
            MemorySegment resolved = null;
            try {
                Resolved resolvedElement = resolveLocator(locator);
                resolved = resolvedElement.pointer();
                return readActions(resolved);
            } catch (DesktopException e) {
                throw e;
            } catch (Throwable t) {
                throw error("ACCESSIBILITY_ERROR", "Cannot read element actions", t);
            } finally {
                unref(resolved);
            }
        }
    }

    public boolean performAction(Locator locator, String requestedAction) {
        requireAvailable();
        synchronized (lock) {
            MemorySegment resolved = null;
            try {
                Resolved resolvedElement = resolveLocator(locator);
                resolved = resolvedElement.pointer();
                ElementInfo current = readElement(resolved, locator.path(), 0, false);
                MemorySegment actionIface = (MemorySegment) getActionIface.invokeExact(resolved);
                if (actionIface == null || actionIface.address() == 0) {
                    throw new DesktopException("ACTION_NOT_SUPPORTED",
                            "Element exposes no accessibility actions: " + locator.role()
                                    + " " + locator.name());
                }
                int count = (int) actionCount.invokeExact(actionIface, MemorySegment.NULL);
                if (count <= 0) {
                    throw new DesktopException("ACTION_NOT_SUPPORTED",
                            "Element has no accessibility actions: " + locator.role()
                                    + " " + locator.name());
                }
                List<String> names = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    String name = string(actionName, actionIface, i);
                    names.add(name == null ? "" : name);
                }
                int chosen = -1;
                if (requestedAction != null && !requestedAction.isBlank()) {
                    for (int i = 0; i < names.size(); i++) {
                        if (names.get(i).equalsIgnoreCase(requestedAction.strip())) {
                            chosen = i;
                            break;
                        }
                    }
                    if (chosen < 0) {
                        throw new DesktopException("ACTION_NOT_SUPPORTED",
                                "Action '" + requestedAction + "' is not supported; available: "
                                        + names);
                    }
                } else {
                    for (String preferred : List.of("click", "press", "activate", "toggle",
                            "select", "open", "expand or contract")) {
                        for (int i = 0; i < names.size(); i++) {
                            if (names.get(i).equalsIgnoreCase(preferred)) {
                                chosen = i;
                                break;
                            }
                        }
                        if (chosen >= 0) {
                            break;
                        }
                    }
                    if (chosen < 0) {
                        chosen = 0;
                    }
                }
                int ok = (int) doAction.invokeExact(actionIface, chosen,
                        MemorySegment.NULL);
                if (ok == 0) {
                    throw new DesktopException("ACTION_FAILED",
                            "Accessibility action '" + names.get(chosen)
                                    + "' was rejected by the application");
                }
                return true;
            } catch (DesktopException e) {
                throw e;
            } catch (Throwable t) {
                throw error("ACCESSIBILITY_ERROR", "Accessibility action failed", t);
            } finally {
                unref(resolved);
            }
        }
    }

    public void setValue(Locator locator, String value) {
        requireAvailable();
        synchronized (lock) {
            MemorySegment resolved = null;
            try {
                Resolved resolvedElement = resolveLocator(locator);
                resolved = resolvedElement.pointer();
                if (value == null) {
                    throw new DesktopException("INVALID_ARGUMENT", "Value is required");
                }
                MemorySegment editable = (MemorySegment) getEditableTextIface.invokeExact(
                        resolved);
                boolean attempted = false;
                if (editable != null && editable.address() != 0) {
                    try (Arena arena = Arena.ofConfined()) {
                        MemorySegment cValue = arena.allocateFrom(value,
                                StandardCharsets.UTF_8);
                        int ok = (int) setTextContents.invokeExact(editable, cValue,
                                MemorySegment.NULL);
                        if (ok == 0) {
                            throw new DesktopException("ACTION_FAILED",
                                    "Editable text rejected value");
                        }
                        attempted = true;
                    }
                }
                if (!attempted) {
                    MemorySegment valueIface = (MemorySegment) getValueIface.invokeExact(
                            resolved);
                    if (valueIface != null && valueIface.address() != 0) {
                        double numeric;
                        try {
                            numeric = Double.parseDouble(value.strip());
                        } catch (NumberFormatException e) {
                            throw new DesktopException("ACTION_NOT_SUPPORTED",
                                    "Element only supports numeric values: " + locator.role()
                                            + " " + locator.name());
                        }
                        int ok = (int) setCurrentValue.invokeExact(valueIface, numeric,
                                MemorySegment.NULL);
                        if (ok == 0) {
                            throw new DesktopException("ACTION_FAILED",
                                    "Value interface rejected value");
                        }
                        attempted = true;
                    }
                }
                if (!attempted) {
                    throw new DesktopException("ACTION_NOT_SUPPORTED",
                            "Element does not support setValue: " + locator.role() + " "
                                    + locator.name());
                }
            } catch (DesktopException e) {
                throw e;
            } catch (Throwable t) {
                throw error("ACCESSIBILITY_ERROR", "setValue failed", t);
            } finally {
                unref(resolved);
            }
        }
    }

    public void select(Locator locator) {
        requireAvailable();
        synchronized (lock) {
            MemorySegment resolved = null;
            MemorySegment parent = null;
            MemorySegment current = null;
            try {
                Resolved resolvedElement = resolveLocator(locator);
                resolved = resolvedElement.pointer();
                current = resolved;
                // The selectable container is typically an ancestor (table/tree table/list).
                // Walk up the parent chain and select the direct child under the first ancestor
                // exposing the Selection interface (row index under a tree table, item index
                // under a list).
                for (int depth = 0; depth < 12; depth++) {
                    MemorySegment nextParent = (MemorySegment) getParent.invokeExact(current);
                    if (nextParent == null || nextParent.address() == 0) {
                        break;
                    }
                    parent = nextParent;
                    MemorySegment selection = (MemorySegment) getSelectionIface.invokeExact(
                            parent);
                    if (selection != null && selection.address() != 0) {
                        int index = (int) getIndexInParent.invokeExact(current,
                                MemorySegment.NULL);
                        if (index >= 0) {
                            int ok = (int) selectionSelectChild.invokeExact(selection, index,
                                    MemorySegment.NULL);
                            if (ok != 0) {
                                return;
                            }
                        }
                    }
                    if (current != resolved) {
                        unref(current);
                    }
                    current = parent;
                    parent = null;
                }
                // Fallback: activate/click action on the element itself (some controls
                // select on activation).
                MemorySegment actionIface = (MemorySegment) getActionIface.invokeExact(
                        resolved);
                if (actionIface != null && actionIface.address() != 0) {
                    int count = (int) actionCount.invokeExact(actionIface, MemorySegment.NULL);
                    for (int i = 0; i < count; i++) {
                        String action = string(actionName, actionIface, i);
                        if (action != null && (action.equalsIgnoreCase("select")
                                || action.equalsIgnoreCase("activate")
                                || action.equalsIgnoreCase("click"))) {
                            int ok = (int) doAction.invokeExact(actionIface, i,
                                    MemorySegment.NULL);
                            if (ok != 0) {
                                return;
                            }
                        }
                    }
                }
                throw new DesktopException("ACTION_NOT_SUPPORTED",
                        "Selection is not supported for element: " + locator.role() + " "
                                + locator.name());
            } catch (DesktopException e) {
                throw e;
            } catch (Throwable t) {
                throw error("ACCESSIBILITY_ERROR", "select failed", t);
            } finally {
                if (current != null && current.address() != 0
                        && current.address() != resolvedAddress(resolved)) {
                    unref(current);
                }
                unref(parent);
                unref(resolved);
            }
        }
    }

    private static long resolvedAddress(MemorySegment resolved) {
        return resolved == null ? 0L : resolved.address();
    }

    public void toggle(Locator locator) {
        requireAvailable();
        synchronized (lock) {
            MemorySegment resolved = null;
            try {
                Resolved resolvedElement = resolveLocator(locator);
                resolved = resolvedElement.pointer();
                ElementInfo info = readElement(resolved, locator.path(), 0, false);
                if (!info.states().contains("checkable")
                        && !info.states().contains("checked")
                        && !locator.role().toLowerCase(Locale.ROOT).contains("check")
                        && !locator.role().toLowerCase(Locale.ROOT).contains("radio")
                        && !locator.role().toLowerCase(Locale.ROOT).contains("toggle")) {
                    throw new DesktopException("ACTION_NOT_SUPPORTED",
                            "Element is not a toggle/check/radio control: " + locator.role()
                                    + " " + locator.name());
                }
                MemorySegment actionIface = (MemorySegment) getActionIface.invokeExact(
                        resolved);
                if (actionIface != null && actionIface.address() != 0) {
                    int count = (int) actionCount.invokeExact(actionIface, MemorySegment.NULL);
                    int chosen = -1;
                    for (int i = 0; i < count; i++) {
                        String action = string(actionName, actionIface, i);
                        if (action != null && (action.equalsIgnoreCase("click")
                                || action.equalsIgnoreCase("toggle")
                                || action.equalsIgnoreCase("press")
                                || action.equalsIgnoreCase("check"))) {
                            chosen = i;
                            break;
                        }
                    }
                    if (chosen < 0 && count > 0) {
                        chosen = 0;
                    }
                    if (chosen >= 0) {
                        int ok = (int) doAction.invokeExact(actionIface, chosen,
                                MemorySegment.NULL);
                        if (ok == 0) {
                            throw new DesktopException("ACTION_FAILED",
                                    "Toggle action was rejected by the application");
                        }
                        return;
                    }
                }
                throw new DesktopException("ACTION_NOT_SUPPORTED",
                        "Toggle action not supported for element: " + locator.role() + " "
                                + locator.name());
            } catch (DesktopException e) {
                throw e;
            } catch (Throwable t) {
                throw error("ACCESSIBILITY_ERROR", "toggle failed", t);
            } finally {
                unref(resolved);
            }
        }
    }

    public void expand(Locator locator, boolean expand) {
        requireAvailable();
        synchronized (lock) {
            MemorySegment resolved = null;
            try {
                Resolved resolvedElement = resolveLocator(locator);
                resolved = resolvedElement.pointer();
                ElementInfo info = readElement(resolved, locator.path(), 0, false);
                boolean expanded = info.states().contains("expanded");
                if (expanded == expand) {
                    return;
                }
                MemorySegment actionIface = (MemorySegment) getActionIface.invokeExact(
                        resolved);
                if (actionIface == null || actionIface.address() == 0) {
                    throw new DesktopException("ACTION_NOT_SUPPORTED",
                            "Element exposes no expand/collapse action: " + locator.role()
                                    + " " + locator.name());
                }
                int count = (int) actionCount.invokeExact(actionIface, MemorySegment.NULL);
                String preferred = expand ? "expand" : "contract";
                for (int i = 0; i < count; i++) {
                    String action = string(actionName, actionIface, i);
                    String lower = action == null ? "" : action.toLowerCase(Locale.ROOT);
                    boolean matches = lower.contains(preferred)
                            || (expand && lower.contains("expand"))
                            || (!expand && (lower.contains("collapse")
                            || lower.contains("contract")));
                    if (matches) {
                        int ok = (int) doAction.invokeExact(actionIface, i,
                                MemorySegment.NULL);
                        if (ok == 0) {
                            throw new DesktopException("ACTION_FAILED",
                                    "Expand/collapse action was rejected");
                        }
                        return;
                    }
                }
                throw new DesktopException("ACTION_NOT_SUPPORTED",
                        "No expand/collapse action available: " + locator.role() + " "
                                + locator.name());
            } catch (DesktopException e) {
                throw e;
            } catch (Throwable t) {
                throw error("ACCESSIBILITY_ERROR", "expand/collapse failed", t);
            } finally {
                unref(resolved);
            }
        }
    }

    // ------------------------------------------------------------ scopes

    private record ScopeResolution(MemorySegment desktop, MemorySegment root,
                                   int appPid, String appName, String windowId,
                                   List<Integer> rootPath, boolean windowMatched) {
    }

    private ScopeResolution resolveScope(ScopeSelector selector) {
        ScopeSelector sel = selector == null ? ScopeSelector.active() : selector;
        MemorySegment desktop = null;
        try {
            desktop = (MemorySegment) getDesktop.invokeExact(0);
            if (desktop == null || desktop.address() == 0) {
                throw new DesktopException("ACCESSIBILITY_UNAVAILABLE",
                        "AT-SPI desktop unavailable");
            }
            int appCount = childCount(desktop);
            for (int appIndex = 0; appIndex < Math.min(appCount, 256); appIndex++) {
                MemorySegment app = childAt(desktop, appIndex);
                if (app == null) {
                    continue;
                }
                boolean transfer = false;
                try {
                    int pid = processId(app);
                    String appName = nullToEmpty(string(getName, app));
                    boolean appMatches = true;
                    if (sel.pid() != null && sel.pid() > 0 && pid > 0 && pid != sel.pid()) {
                        appMatches = false;
                    }
                    if (sel.application() != null && !sel.application().isBlank()
                            && !appName.toLowerCase(Locale.ROOT)
                            .contains(sel.application().toLowerCase(Locale.ROOT))) {
                        appMatches = false;
                    }
                    if (!appMatches) {
                        continue;
                    }
                    boolean titleFilter = sel.title() != null && !sel.title().isBlank();
                    boolean windowFilter = sel.windowId() != null && !sel.windowId().isBlank();
                    if (!titleFilter && !windowFilter) {
                        transfer = true;
                        return new ScopeResolution(desktop, app, pid, appName,
                                sel.windowId(), List.of(), false);
                    }
                    int frameCount = childCount(app);
                    for (int frameIndex = 0; frameIndex < Math.min(frameCount, 128);
                            frameIndex++) {
                        MemorySegment frame = childAt(app, frameIndex);
                        if (frame == null) {
                            continue;
                        }
                        String frameName = nullToEmpty(string(getName, frame));
                        String frameRole = nullToEmpty(string(getRoleName, frame));
                        boolean titleMatches = !titleFilter
                                || frameName.equals(sel.title())
                                || frameName.toLowerCase(Locale.ROOT)
                                .contains(sel.title().toLowerCase(Locale.ROOT));
                        boolean roleMatches = "frame".equalsIgnoreCase(frameRole)
                                || "dialog".equalsIgnoreCase(frameRole)
                                || "window".equalsIgnoreCase(frameRole);
                        if (titleMatches && (roleMatches || titleFilter)) {
                            unref(app);
                            transfer = true;
                            return new ScopeResolution(desktop, frame, pid, appName,
                                    sel.windowId(), List.of(frameIndex), true);
                        }
                        unref(frame);
                    }
                    if (!titleFilter) {
                        // windowId filter unavailable in AT-SPI: fallback to app root only
                        // when explicitly not matching is acceptable? No: avoid silently
                        // resolving a different window; keep searching other apps.
                    }
                } finally {
                    if (!transfer) {
                        unref(app);
                    }
                }
            }
            throw new DesktopException("WINDOW_NOT_FOUND",
                    "No accessible application/window matched selector: application="
                            + sel.application() + " pid=" + sel.pid() + " title="
                            + sel.title());
        } catch (DesktopException e) {
            unref(desktop);
            throw e;
        } catch (Throwable t) {
            unref(desktop);
            throw error("ACCESSIBILITY_ERROR", "Cannot resolve accessibility scope", t);
        }
    }

    private record Resolved(MemorySegment pointer, String windowId) {
    }

    private Resolved resolveLocator(Locator locator) {
        if (locator == null) {
            throw new DesktopException("ELEMENT_NOT_FOUND", "Element reference is required");
        }
        MemorySegment desktop = null;
        MemorySegment current = null;
        try {
            desktop = (MemorySegment) getDesktop.invokeExact(0);
            if (desktop == null || desktop.address() == 0) {
                throw new DesktopException("ACCESSIBILITY_UNAVAILABLE",
                        "AT-SPI desktop unavailable");
            }
            int appCount = childCount(desktop);
            MemorySegment app = null;
            for (int i = 0; i < Math.min(appCount, 256); i++) {
                MemorySegment candidate = childAt(desktop, i);
                if (candidate == null) {
                    continue;
                }
                boolean keep = false;
                try {
                    int pid = processId(candidate);
                    String name = nullToEmpty(string(getName, candidate));
                    boolean pidMatch = locator.appPid() > 0 && pid == locator.appPid();
                    boolean nameMatch = !locator.appName().isBlank()
                            && name.equals(locator.appName());
                    if (pidMatch || (locator.appPid() <= 0 && nameMatch)) {
                        app = candidate;
                        keep = true;
                        break;
                    }
                } catch (RuntimeException ignored) {
                    // skip broken application
                } finally {
                    if (!keep && candidate != app) {
                        unref(candidate);
                    }
                }
            }
            if (app == null) {
                throw new DesktopException("STALE_ELEMENT_REFERENCE",
                        "Application for element reference is no longer available: "
                                + locator.appName() + " (pid " + locator.appPid() + ")");
            }
            current = app;
            for (Integer index : locator.path()) {
                if (index == null || index < 0) {
                    throw new DesktopException("STALE_ELEMENT_REFERENCE",
                            "Invalid element locator path");
                }
                MemorySegment next = childAt(current, index);
                if (next == null) {
                    throw new DesktopException("STALE_ELEMENT_REFERENCE",
                            "Element path no longer resolves (child " + index + " missing)");
                }
                unref(current);
                current = next;
            }
            String role = nullToEmpty(string(getRoleName, current));
            String name = nullToEmpty(string(getName, current));
            String description = nullToEmpty(string(getDescription, current));
            if (!role.equals(locator.role()) || !name.equals(locator.name())
                    || !description.equals(locator.description())) {
                throw new DesktopException("STALE_ELEMENT_REFERENCE",
                        "Element identity changed (expected " + locator.role() + " '"
                                + locator.name() + "', found " + role + " '" + name + "')");
            }
            MemorySegment result = current;
            current = null;
            return new Resolved(result, null);
        } catch (DesktopException e) {
            throw e;
        } catch (Throwable t) {
            throw error("ACCESSIBILITY_ERROR", "Cannot resolve element reference", t);
        } finally {
            unref(current);
            unref(desktop);
        }
    }

    // ------------------------------------------------------------ reading

    private ElementInfo readElement(MemorySegment ptr, List<Integer> path, int valueChars,
                                    boolean redacted) {
        String role = nullToEmpty(string(getRoleName, ptr));
        String name = nullToEmpty(string(getName, ptr));
        String description = nullToEmpty(string(getDescription, ptr));
        int childCount = childCount(ptr);
        List<String> actions = readActions(ptr);
        Set<String> states = readStates(ptr);
        Bounds bounds = readBounds(ptr);
        boolean password = role.toLowerCase(Locale.ROOT).contains("password");
        ElementValue value = readValue(ptr, role);
        String valueText = value.hasValue() ? value.text() : null;
        if (password) {
            valueText = valueText == null ? null : "[redacted]";
        } else if (valueChars > 0 && valueText != null && valueText.length() > valueChars) {
            valueText = valueText.substring(0, valueChars) + "…[truncated]";
        }
        return new ElementInfo(null, role, name, description, valueText,
                states, actions, bounds, null, null, childCount);
    }

    private Set<String> readStates(MemorySegment ptr) {
        MemorySegment set = null;
        try {
            set = (MemorySegment) getStateSet.invokeExact(ptr);
            if (set == null || set.address() == 0) {
                return Set.of();
            }
            Set<String> states = new LinkedHashSet<>();
            for (Map.Entry<Integer, String> entry : STATE_NAMES.entrySet()) {
                int present = (int) stateSetContains.invokeExact(set, (int) entry.getKey());
                if (present != 0) {
                    states.add(entry.getValue());
                }
            }
            return Set.copyOf(states);
        } catch (Throwable t) {
            return Set.of();
        } finally {
            unref(set);
        }
    }

    private List<String> readActions(MemorySegment ptr) {
        MemorySegment action = null;
        try {
            action = (MemorySegment) getActionIface.invokeExact(ptr);
            if (action == null || action.address() == 0) {
                return List.of();
            }
            int count = (int) actionCount.invokeExact(action, MemorySegment.NULL);
            if (count <= 0) {
                return List.of();
            }
            List<String> names = new ArrayList<>();
            for (int i = 0; i < Math.min(count, 32); i++) {
                names.add(nullToEmpty(string(actionName, action, i)));
            }
            return List.copyOf(names);
        } catch (Throwable t) {
            return List.of();
        }
    }

    private Bounds readBounds(MemorySegment ptr) {
        MemorySegment component = null;
        MemorySegment rect = null;
        try {
            component = (MemorySegment) getComponentIface.invokeExact(ptr);
            if (component == null || component.address() == 0) {
                return null;
            }
            rect = (MemorySegment) componentExtents.invokeExact(component,
                    (int) 0, (MemorySegment) MemorySegment.NULL);
            if (rect == null || rect.address() == 0) {
                return null;
            }
            MemorySegment r = rect.reinterpret(16);
            int x = r.get(ValueLayout.JAVA_INT_UNALIGNED, 0);
            int y = r.get(ValueLayout.JAVA_INT_UNALIGNED, 4);
            int width = r.get(ValueLayout.JAVA_INT_UNALIGNED, 8);
            int height = r.get(ValueLayout.JAVA_INT_UNALIGNED, 12);
            if (width <= 0 || height <= 0) {
                return null;
            }
            return new Bounds(x, y, width, height);
        } catch (Throwable t) {
            return null;
        } finally {
            if (rect != null && rect.address() != 0) {
                try {
                    gFree.invokeExact(rect);
                } catch (Throwable ignored) {
                    // best effort free AtspiRect
                }
            }
        }
    }

    private ElementValue readValue(MemorySegment ptr, String role) {
        boolean redacted = role != null
                && role.toLowerCase(Locale.ROOT).contains("password");
        MemorySegment textIface = null;
        try {
            textIface = (MemorySegment) getTextIface.invokeExact(ptr);
            if (textIface != null && textIface.address() != 0) {
                int count = (int) textCharCount.invokeExact(textIface, MemorySegment.NULL);
                if (count >= 0) {
                    int end = Math.min(count, 4000);
                    String text = count == 0 ? "" : string(textGetText, textIface, 0, end);
                    boolean editable = readStates(ptr).contains("editable");
                    return new ElementValue(true,
                            redacted ? (text == null || text.isEmpty() ? "" : "[redacted]")
                                    : (text == null ? "" : text),
                            null, redacted, editable);
                }
            }
        } catch (Throwable ignored) {
            // fall through to value interface
        }
        MemorySegment valueIface = null;
        try {
            valueIface = (MemorySegment) getValueIface.invokeExact(ptr);
            if (valueIface != null && valueIface.address() != 0) {
                String text = redacted ? "[redacted]"
                        : nullToEmpty(string(valueText, valueIface));
                double current = (double) valueCurrent.invokeExact(valueIface,
                        MemorySegment.NULL);
                if (text.isBlank()) {
                    text = formatNumber(current);
                }
                return new ElementValue(true, text, current, redacted, false);
            }
        } catch (Throwable ignored) {
            // no value
        }
        return new ElementValue(false, null, null, redacted, false);
    }

    private static String formatNumber(double value) {
        if (value == Math.rint(value) && !Double.isInfinite(value)) {
            return Long.toString((long) value);
        }
        return Double.toString(value);
    }

    private Locator locator(ScopeResolution scope, List<Integer> path, ElementInfo info) {
        return new Locator(scope.appPid(), scope.appName(), path, info.role(),
                info.name(), info.description());
    }

    // ----------------------------------------------------------- native helpers

    private void requireAvailable() {
        ensureLoaded();
        if (!available) {
            throw new DesktopException("ACCESSIBILITY_UNAVAILABLE", unavailableReason);
        }
    }

    private int childCount(MemorySegment ptr) {
        try {
            int count = (int) getChildCount.invokeExact(ptr, MemorySegment.NULL);
            return Math.max(0, count);
        } catch (Throwable t) {
            return 0;
        }
    }

    private MemorySegment childAt(MemorySegment ptr, int index) {
        try {
            MemorySegment child = (MemorySegment) getChildAtIndex.invokeExact(ptr, index,
                    MemorySegment.NULL);
            if (child == null || child.address() == 0) {
                return null;
            }
            return child;
        } catch (Throwable t) {
            return null;
        }
    }

    private int processId(MemorySegment ptr) {
        try {
            return (int) getProcessId.invokeExact(ptr, MemorySegment.NULL);
        } catch (Throwable t) {
            return -1;
        }
    }

    private String string(MethodHandle function, Object... args) {
        MemorySegment ptr = null;
        try {
            Object[] full = new Object[args.length + 1];
            System.arraycopy(args, 0, full, 0, args.length);
            full[args.length] = (MemorySegment) MemorySegment.NULL;
            ptr = (MemorySegment) function.invokeWithArguments(full);
            if (ptr == null || ptr.address() == 0) {
                return "";
            }
            String value = ptr.reinterpret(1L << 20).getString(0);
            return value == null ? "" : value;
        } catch (Throwable t) {
            return "";
        } finally {
            if (ptr != null && ptr.address() != 0) {
                try {
                    gFree.invokeExact(ptr);
                } catch (Throwable ignored) {
                    // best effort free
                }
            }
        }
    }

    private void unref(MemorySegment ptr) {
        if (ptr != null && ptr.address() != 0) {
            try {
                gObjectUnref.invokeExact(ptr);
            } catch (Throwable ignored) {
                // best effort unref
            }
        }
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static DesktopException error(String code, String message, Throwable cause) {
        return new DesktopException(code,
                message + (cause == null || cause.getMessage() == null ? ""
                        : ": " + cause.getMessage()), cause);
    }
}
