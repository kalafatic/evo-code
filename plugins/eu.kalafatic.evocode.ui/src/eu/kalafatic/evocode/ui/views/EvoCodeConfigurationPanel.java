package eu.kalafatic.evocode.ui.views;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.kalafatic.evocode.client.EvoCodeApiClient;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.ScrolledComposite;
import org.eclipse.swt.graphics.GC;
import org.eclipse.swt.graphics.Image;
import org.eclipse.swt.graphics.ImageLoader;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.FileDialog;
import org.eclipse.swt.widgets.Group;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.TabFolder;
import org.eclipse.swt.widgets.TabItem;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.swt.widgets.Text;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Native Eclipse SWT/JFace EVO-Code configuration view. Uses the same backend
 * configuration service as the EVO-Code Web configuration UI (through the shared
 * EVO-Code API client) and keeps EVO-Code settings independent from ENR.
 */
public final class EvoCodeConfigurationPanel {

    private static final String[] TABS = {
            "overview", "providers", "models", "agents", "context", "permissions",
            "orchestration", "profiles", "diagnostics", "configuration"
    };
    private static final String[] TAB_TITLES = {
            "Overview", "Providers", "Models", "Agents", "Context", "Permissions",
            "Orchestration", "Profiles", "Diagnostics", "Configuration"
    };

    private final ObjectMapper mapper = new ObjectMapper();
    private final EvoCodeApiClient explicitClient;
    private Composite root;
    private TabFolder tabFolder;
    private final Map<String, Composite> bodies = new LinkedHashMap<>();
    private ObjectNode snapshot;
    private ObjectNode working;
    private ObjectNode clean;
    private JsonNode validation;
    private JsonNode diagnostics;
    private JsonNode negotiation;
    private String agentSelection;
    private String profileSelection;
    private Label revisionLabel;
    private Label dirtyLabel;
    private Label statusLabel;
    private String statusMessage = "Ready";
    private volatile boolean loaded;

    public EvoCodeConfigurationPanel(EvoCodeApiClient client) {
        this.explicitClient = client;
    }

    private EvoCodeApiClient client() {
        return explicitClient;
    }

    private void async(Runnable runnable) {
        if (root == null || root.isDisposed()) {
            return;
        }
        root.getDisplay().asyncExec(() -> {
            if (root != null && !root.isDisposed()) {
                runnable.run();
            }
        });
    }

    public void createPartControl(Composite parent) {
        root = new Composite(parent, SWT.NONE);
        root.setLayout(new GridLayout(1, false));
        if (parent instanceof Shell) {
            root.setLayoutData(new GridData(GridData.FILL_BOTH));
        }
        createToolbar();
        createTabs();
        statusLabel = new Label(root, SWT.BORDER);
        statusLabel.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        statusLabel.setText(statusMessage);
        load();
    }

    private void createToolbar() {
        Composite bar = new Composite(root, SWT.NONE);
        bar.setLayout(new GridLayout(8, false));
        bar.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        Label title = new Label(bar, SWT.NONE);
        title.setText("EVO-Code Configuration (independent EVO-Code-owned settings)");
        title.setFont(org.eclipse.jface.resource.JFaceResources.getFontRegistry()
                .getBold(org.eclipse.jface.resource.JFaceResources.DEFAULT_FONT));
        revisionLabel = new Label(bar, SWT.NONE);
        revisionLabel.setText("revision —");
        dirtyLabel = new Label(bar, SWT.NONE);
        dirtyLabel.setText("saved");
        Button validate = new Button(bar, SWT.PUSH);
        validate.setText("Validate");
        validate.addListener(SWT.Selection, e -> validateConfig());
        Button save = new Button(bar, SWT.PUSH);
        save.setText("Save && Apply");
        save.addListener(SWT.Selection, e -> saveConfig());
        Button reload = new Button(bar, SWT.PUSH);
        reload.setText("Reload");
        reload.addListener(SWT.Selection, e -> {
            if (isDirty() && !MessageDialog.openQuestion(root.getShell(), "Reload EVO-Code configuration",
                    "Discard unsaved EVO-Code configuration changes and reload from disk?")) return;
            load();
        });
        Button reset = new Button(bar, SWT.PUSH);
        reset.setText("Restore Defaults");
        reset.addListener(SWT.Selection, e -> resetDefaults());
        Label spacer = new Label(bar, SWT.NONE);
        spacer.setLayoutData(new GridData(GridData.GRAB_HORIZONTAL | GridData.FILL_HORIZONTAL));
    }

    private void createTabs() {
        tabFolder = new TabFolder(root, SWT.TOP);
        tabFolder.setLayoutData(new GridData(GridData.FILL_BOTH));
        for (int i = 0; i < TABS.length; i++) {
            TabItem item = new TabItem(tabFolder, SWT.NONE);
            item.setText(TAB_TITLES[i]);
            ScrolledComposite scroll = new ScrolledComposite(tabFolder, SWT.V_SCROLL | SWT.H_SCROLL);
            Composite body = new Composite(scroll, SWT.NONE);
            body.setLayout(new GridLayout(1, false));
            scroll.setContent(body);
            scroll.setExpandHorizontal(true);
            scroll.setExpandVertical(true);
            scroll.setMinSize(new Point(950, 600));
            item.setControl(scroll);
            bodies.put(TABS[i], body);
        }
        tabFolder.addListener(SWT.Selection, e -> renderSelectedTab());
    }

    private void load() {
        if (client() == null) {
            statusMessage = "EVO-Code backend not connected";
            refreshToolbar();
            return;
        }
        client().configurationSnapshot().whenComplete((snap, err) -> async(() -> {
            if (err != null) {
                statusMessage = "Cannot load EVO-Code configuration: " + rootMessage(err);
                refreshToolbar();
                return;
            }
            applySnapshot(snap);
            statusMessage = "Loaded EVO-Code configuration revision " + working.path("revision").asLong(0);
            loaded = true;
            renderSelectedTab();
        }));
    }

    private static String rootMessage(Throwable err) {
        Throwable t = err;
        while (t.getCause() != null) t = t.getCause();
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }

    private void applySnapshot(JsonNode snap) {
        if (!(snap instanceof ObjectNode obj)) return;
        snapshot = obj;
        clean = stripDerived(obj);
        working = clean.deepCopy();
        validation = obj.get("validation");
        diagnostics = obj.get("diagnostics");
    }

    private ObjectNode stripDerived(ObjectNode s) {
        ObjectNode c = s.deepCopy();
        for (String k : List.of("defaults", "effective", "diagnostics", "validation",
                "configDirectory", "configFile")) {
            c.remove(k);
        }
        return c;
    }

    private boolean isDirty() {
        return working != null && clean != null && !working.equals(clean);
    }

    private void refreshToolbar() {
        if (dirtyLabel == null || dirtyLabel.isDisposed()) return;
        revisionLabel.setText("revision " + (working == null ? "—" : working.path("revision").asLong(0)));
        dirtyLabel.setText(isDirty() ? "unsaved changes" : "saved");
        statusLabel.setText(statusMessage);
    }

    private void renderSelectedTab() {
        if (working == null || tabFolder == null || root == null) return;
        int idx = tabFolder.getSelectionIndex();
        if (idx < 0) idx = 0;
        String key = TABS[idx];
        Composite body = bodies.get(key);
        if (body == null) return;
        body.setRedraw(false);
        for (var child : body.getChildren()) child.dispose();
        switch (key) {
            case "overview" -> renderOverview(body);
            case "providers" -> renderProviders(body);
            case "models" -> renderModels(body);
            case "agents" -> renderAgents(body);
            case "context" -> renderContext(body);
            case "permissions" -> renderFormSection(body, "Permissions", "permissions");
            case "orchestration" -> renderFormSection(body, "Orchestration", "orchestration");
            case "profiles" -> renderProfiles(body);
            case "diagnostics" -> renderDiagnostics(body);
            case "configuration" -> renderConfiguration(body);
            default -> { }
        }
        body.layout(true, true);
        Composite parent = body.getParent();
        if (parent instanceof ScrolledComposite sc) sc.setMinSize(body.computeSize(SWT.DEFAULT, SWT.DEFAULT));
        body.setRedraw(true);
        refreshToolbar();
    }

    // ------------------------------------------------------------ forms

    private void renderForm(Composite parent, ObjectNode object, List<Object> path) {
        for (Iterator<String> it = object.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            JsonNode value = object.get(key);
            List<Object> child = new ArrayList<>(path);
            child.add(key);
            if (value instanceof ObjectNode obj) {
                Group group = group(parent, human(key));
                renderForm(group, obj, child);
            } else if (value instanceof ArrayNode arr && isScalarArray(arr)) {
                addField(parent, key, scalarArrayText(arr), child, "array");
            } else if (value instanceof ArrayNode arr) {
                Group group = group(parent, human(key) + " (items)");
                for (int i = 0; i < arr.size(); i++) {
                    JsonNode item = arr.get(i);
                    List<Object> itemPath = new ArrayList<>(child);
                    itemPath.add(i);
                    if (item instanceof ObjectNode obj) {
                        Group sub = group(group, "Item " + (i + 1));
                        renderForm(sub, obj, itemPath);
                    } else {
                        addField(group, "Item " + (i + 1), item.asText(), itemPath, "string");
                    }
                }
            } else if (value == null || value.isNull()) {
                addField(parent, key, "", child, "string");
            } else if (value.isBoolean()) {
                addField(parent, key, String.valueOf(value.asBoolean()), child, "boolean");
            } else if (value.isNumber()) {
                addField(parent, key, value.asText(), child, "number");
            } else {
                addField(parent, key, value.asText(), child, "string");
            }
        }
    }

    private void addField(Composite parent, String key, String text, List<Object> path, String type) {
        Composite row = new Composite(parent, SWT.NONE);
        row.setLayout(new GridLayout(2, false));
        row.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        Label label = new Label(row, SWT.NONE);
        label.setText(human(key));
        GridData ld = new GridData();
        ld.widthHint = 280;
        label.setLayoutData(ld);
        if ("boolean".equals(type)) {
            Button box = new Button(row, SWT.CHECK);
            box.setSelection(Boolean.parseBoolean(text));
            box.addListener(SWT.Selection, e -> { setPath(working, path, mapper.getNodeFactory().booleanNode(box.getSelection())); markDirty(); });
        } else {
            Text input = new Text(row, SWT.BORDER);
            input.setText(text == null ? "" : text);
            input.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
            input.addListener(SWT.Modify, e -> {
                String v = input.getText();
                if ("number".equals(type)) {
                    try { setPath(working, path, mapper.getNodeFactory().numberNode(Long.parseLong(v.trim()))); }
                    catch (NumberFormatException nfe) {
                        try { setPath(working, path, mapper.getNodeFactory().numberNode(Double.parseDouble(v.trim()))); }
                        catch (NumberFormatException ignored) { setPath(working, path, mapper.getNodeFactory().numberNode(0)); }
                    }
                } else if ("array".equals(type)) {
                    ArrayNode arr = mapper.createArrayNode();
                    for (String part : v.split(",")) {
                        String s = part.trim();
                        if (!s.isEmpty()) arr.add(s);
                    }
                    setPath(working, path, arr);
                } else {
                    setPath(working, path, mapper.getNodeFactory().textNode(v));
                }
                markDirty();
            });
        }
    }

    private static boolean isScalarArray(ArrayNode arr) {
        for (JsonNode v : arr) if (v.isObject() || v.isArray()) return false;
        return true;
    }
    private static String scalarArrayText(ArrayNode arr) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(arr.get(i).asText());
        }
        return sb.toString();
    }
    private static String human(String key) {
        String s = key.replaceAll("([a-z0-9])([A-Z])", "$1 $2").replace('_', ' ').replace('-', ' ');
        return s.isEmpty() ? key : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
    private static void setPath(ObjectNode root, List<Object> path, JsonNode value) {
        Object cur = root;
        for (int i = 0; i < path.size() - 1; i++) {
            Object p = path.get(i);
            if (cur instanceof ObjectNode o) cur = o.get(String.valueOf(p));
            else if (cur instanceof ArrayNode a) cur = a.get((Integer) p);
            else return;
        }
        Object last = path.get(path.size() - 1);
        if (cur instanceof ObjectNode o) {
            o.set(String.valueOf(last), value);
        } else if (cur instanceof ArrayNode a && last instanceof Integer idx) {
            a.set(idx, value);
        }
    }

    private void markDirty() { refreshToolbar(); }

    private void renderFormSection(Composite parent, String title, String sectionKey) {
        Group g = group(parent, title);
        if (working.path(sectionKey).isObject()) {
            renderForm(g, (ObjectNode) working.path(sectionKey), List.of(sectionKey));
        }
    }

    private void renderOverview(Composite parent) {
        Group runtime = group(parent, "Harness");
        label(runtime, "Owner: EVO-CODE");
        label(runtime, "Config file: " + snapshot.path("configFile").asText("—"));
        label(runtime, "Active profile: " + working.path("activeProfile").asText("DEFAULT"));
        label(runtime, "Default provider: " + working.path("models").path("defaultProvider").asText("—"));
        label(runtime, "Default model alias: " + working.path("models").path("defaultModelAlias").asText("—"));
        label(runtime, "ENR negotiation endpoint: " + diagnostics.path("enrEndpoint").asText(
                working.path("providers").path("enr").path("endpoint").asText("—")));
        Group agents = group(parent, "Effective agent configuration");
        ObjectNode ag = working.path("agents").isObject() ? (ObjectNode) working.path("agents") : mapper.createObjectNode();
        List<String[]> rows = new ArrayList<>();
        for (Iterator<String> it = ag.fieldNames(); it.hasNext(); ) {
            String role = it.next();
            ObjectNode a = (ObjectNode) ag.get(role);
            ObjectNode p = (ObjectNode) a.path("permissions");
            rows.add(new String[]{role, a.path("model").asText(), String.valueOf(a.path("contextTokens").asInt()),
                    String.valueOf(a.path("outputBudget").asInt()), p.path("write").asBoolean() ? "read/write" : "read-only",
                    p.path("shell").asBoolean() ? "shell" : "no shell", p.path("osWorkspaceIsolation").asText("—")});
        }
        addTable(agents, new String[]{"Agent", "Model", "Context", "Output", "Access", "Shell", "Isolation"}, rows);
    }

    private void renderProviders(Composite parent) {
        renderFormSection(parent, "Providers (EVO-Code-owned)", "providers");
        Button test = new Button(parent, SWT.PUSH);
        test.setText("Test provider connectivity");
        test.addListener(SWT.Selection, e -> testProviders());
    }

    private void renderModels(Composite parent) {
        renderFormSection(parent, "Model routing", "models");
        Group g = group(parent, "Routing matrix");
        ObjectNode models = (ObjectNode) working.path("models");
        ObjectNode aliases = models.path("aliases").isObject() ? (ObjectNode) models.path("aliases") : mapper.createObjectNode();
        List<String[]> rows = new ArrayList<>();
        for (Iterator<String> it = aliases.fieldNames(); it.hasNext(); ) {
            String alias = it.next();
            ObjectNode route = models.path("routes").path(alias).isObject() ? (ObjectNode) models.path("routes").path(alias) : mapper.createObjectNode();
            rows.add(new String[]{alias, aliases.path(alias).asText(),
                    models.path("modelToProvider").path(alias).asText("—"),
                    String.valueOf(route.path("requiredContext").asInt(0)),
                    String.valueOf(route.path("reservedOutput").asInt(0)),
                    route.path("requiredCapabilities").toString()});
        }
        addTable(g, new String[]{"Alias", "Model", "Provider", "Required context", "Reserved output", "Capabilities"}, rows);
    }

    private void renderAgents(Composite parent) {
        ObjectNode agents = (ObjectNode) working.path("agents");
        List<String> roles = new ArrayList<>();
        agents.fieldNames().forEachRemaining(roles::add);
        if (agentSelection == null || !roles.contains(agentSelection)) {
            agentSelection = roles.contains("ARCHITECT") ? "ARCHITECT" : (roles.isEmpty() ? null : roles.get(0));
        }
        Composite bar = new Composite(parent, SWT.NONE);
        bar.setLayout(new GridLayout(4, false));
        new Label(bar, SWT.NONE).setText("Agent");
        Combo sel = new Combo(bar, SWT.READ_ONLY);
        for (String r : roles) sel.add(r);
        sel.setText(agentSelection == null ? "" : agentSelection);
        sel.addListener(SWT.Selection, e -> { agentSelection = sel.getText(); renderSelectedTab(); });
        Button add = new Button(bar, SWT.PUSH);
        add.setText("Add agent");
        add.addListener(SWT.Selection, e -> {
            String id = "CUSTOM_" + System.currentTimeMillis();
            ObjectNode base = agents.path("BUILD").isObject() ? (ObjectNode) agents.path("BUILD") : mapper.createObjectNode();
            agents.set(id, base.deepCopy());
            agentSelection = id;
            markDirty(); renderSelectedTab();
        });
        Button del = new Button(bar, SWT.PUSH);
        del.setText("Delete agent");
        del.addListener(SWT.Selection, e -> {
            if (agentSelection == null || List.of("ARCHITECT", "BUILD", "TESTER", "REVIEWER").contains(agentSelection)) return;
            agents.remove(agentSelection);
            agentSelection = null; markDirty(); renderSelectedTab();
        });
        if (agentSelection != null && agents.path(agentSelection).isObject()) {
            Group g = group(parent, "Agent: " + agentSelection);
            renderForm(g, (ObjectNode) agents.path(agentSelection), List.of("agents", agentSelection));
        }
    }

    private void renderContext(Composite parent) {
        renderFormSection(parent, "Context", "context");
        Group test = group(parent, "Runtime negotiation with ENR (ENR owns allocation)");
        Composite bar = new Composite(test, SWT.NONE);
        bar.setLayout(new GridLayout(7, false));
        new Label(bar, SWT.NONE).setText("Model alias");
        Combo combo = new Combo(bar, SWT.READ_ONLY);
        JsonNode aliases = working.path("models").path("aliases");
        if (aliases.isObject()) aliases.fieldNames().forEachRemaining(combo::add);
        if (working.path("models").path("defaultModelAlias").isTextual()) {
            combo.setText(working.path("models").path("defaultModelAlias").asText());
        } else if (combo.getItemCount() > 0) combo.select(0);
        new Label(bar, SWT.NONE).setText("Required context");
        Text ctx = new Text(bar, SWT.BORDER);
        ctx.setText(String.valueOf(working.path("context").path("maxHarnessContextTokens").asInt(32768)));
        ctx.setLayoutData(new GridData(100, SWT.DEFAULT));
        new Label(bar, SWT.NONE).setText("Reserved output");
        Text out = new Text(bar, SWT.BORDER);
        out.setText(String.valueOf(working.path("context").path("outputReservationTokens").asInt(4096)));
        out.setLayoutData(new GridData(90, SWT.DEFAULT));
        Button go = new Button(bar, SWT.PUSH);
        go.setText("Negotiate");
        Text result = new Text(test, SWT.BORDER | SWT.MULTI | SWT.V_SCROLL | SWT.READ_ONLY);
        GridData rd = new GridData(GridData.FILL_HORIZONTAL);
        rd.heightHint = 180;
        result.setLayoutData(rd);
        go.addListener(SWT.Selection, e -> {
            ObjectNode req = mapper.createObjectNode();
            req.put("model", combo.getText());
            try { req.put("requiredContext", Integer.parseInt(ctx.getText().trim())); } catch (Exception ignored) { }
            try { req.put("reservedOutput", Integer.parseInt(out.getText().trim())); } catch (Exception ignored) { }
            ArrayNode caps = req.putArray("requiredCapabilities");
            caps.add("chat").add("streaming").add("tool_calling");
            client().negotiateConfiguration(req).whenComplete((res, err) -> async(() -> {
                if (err != null) { result.setText("Negotiation failed: " + rootMessage(err)); return; }
                negotiation = res;
                result.setText(res.toPrettyString());
            }));
        });
        if (negotiation != null) result.setText(negotiation.toPrettyString());
    }

    private void renderProfiles(Composite parent) {
        ObjectNode profiles = (ObjectNode) working.path("profiles");
        List<String> keys = new ArrayList<>();
        profiles.fieldNames().forEachRemaining(keys::add);
        if (profileSelection == null || !keys.contains(profileSelection)) {
            profileSelection = working.path("activeProfile").asText("DEFAULT");
            if (!keys.contains(profileSelection)) profileSelection = keys.isEmpty() ? null : keys.get(0);
        }
        Composite bar = new Composite(parent, SWT.NONE);
        bar.setLayout(new GridLayout(7, false));
        new Label(bar, SWT.NONE).setText("Active profile");
        Combo active = new Combo(bar, SWT.READ_ONLY);
        keys.forEach(active::add);
        active.setText(working.path("activeProfile").asText("DEFAULT"));
        active.addListener(SWT.Selection, e -> { working.put("activeProfile", active.getText()); markDirty(); });
        new Label(bar, SWT.NONE).setText("Edit profile");
        Combo edit = new Combo(bar, SWT.READ_ONLY);
        keys.forEach(edit::add);
        edit.setText(profileSelection == null ? "" : profileSelection);
        edit.addListener(SWT.Selection, e -> { profileSelection = edit.getText(); renderSelectedTab(); });
        Button add = new Button(bar, SWT.PUSH);
        add.setText("Add profile");
        add.addListener(SWT.Selection, e -> {
            String id = "PROFILE_" + System.currentTimeMillis();
            ObjectNode p = mapper.createObjectNode();
            p.put("description", "");
            p.put("builtIn", false);
            p.putObject("overrides");
            profiles.set(id, p);
            profileSelection = id; markDirty(); renderSelectedTab();
        });
        Button del = new Button(bar, SWT.PUSH);
        del.setText("Delete profile");
        del.addListener(SWT.Selection, e -> {
            if (profileSelection == null || profiles.path(profileSelection).path("builtIn").asBoolean(false)
                    || profileSelection.equals(working.path("activeProfile").asText(""))) return;
            profiles.remove(profileSelection);
            profileSelection = null; markDirty(); renderSelectedTab();
        });
        if (profileSelection != null && profiles.path(profileSelection).isObject()) {
            Group g = group(parent, "Profile: " + profileSelection);
            renderForm(g, (ObjectNode) profiles.path(profileSelection), List.of("profiles", profileSelection));
        }
    }

    private void renderDiagnostics(Composite parent) {
        Group v = group(parent, "Validation");
        Text vt = new Text(v, SWT.BORDER | SWT.MULTI | SWT.V_SCROLL | SWT.READ_ONLY);
        vt.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        ((GridData) vt.getLayoutData()).heightHint = 120;
        vt.setText(validation == null ? "Not validated." : validation.toPrettyString());
        Group eff = group(parent, "Harness effective settings");
        Text et = new Text(eff, SWT.BORDER | SWT.MULTI | SWT.V_SCROLL | SWT.READ_ONLY);
        et.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        ((GridData) et.getLayoutData()).heightHint = 220;
        et.setText(diagnostics == null ? "No diagnostics." : diagnostics.path("effective").toPrettyString());
        Group neg = group(parent, "ENR runtime negotiation");
        Text nt = new Text(neg, SWT.BORDER | SWT.MULTI | SWT.V_SCROLL | SWT.READ_ONLY);
        nt.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        ((GridData) nt.getLayoutData()).heightHint = 180;
        JsonNode n = negotiation != null ? negotiation : diagnostics == null ? null : diagnostics.get("lastNegotiation");
        nt.setText(n == null || n.isMissingNode() ? "No negotiation yet." : n.toPrettyString());
        Button refresh = new Button(parent, SWT.PUSH);
        refresh.setText("Refresh diagnostics");
        refresh.addListener(SWT.Selection, e -> refreshDiagnostics());
    }

    private void renderConfiguration(Composite parent) {
        Group info = group(parent, "EVO-Code-owned persistence");
        label(info, "Config directory: " + snapshot.path("configDirectory").asText("—"));
        label(info, "Config file: " + snapshot.path("configFile").asText("—"));
        label(info, "Owner: EVO-CODE · schemaVersion " + working.path("schemaVersion").asInt()
                + " · revision " + working.path("revision").asLong());
        Composite actions = new Composite(parent, SWT.NONE);
        actions.setLayout(new GridLayout(3, false));
        Button export = new Button(actions, SWT.PUSH);
        export.setText("Export JSON…");
        export.addListener(SWT.Selection, e -> exportConfig());
        Button imp = new Button(actions, SWT.PUSH);
        imp.setText("Import JSON…");
        imp.addListener(SWT.Selection, e -> importConfig());
        Button reset = new Button(actions, SWT.PUSH);
        reset.setText("Restore Defaults");
        reset.addListener(SWT.Selection, e -> resetDefaults());
        Group backups = group(parent, "Backups and rollback");
        Combo backupCombo = new Combo(backups, SWT.READ_ONLY);
        backupCombo.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        JsonNode arr = diagnostics == null ? null : diagnostics.path("backups");
        if (arr != null && arr.isArray()) {
            for (JsonNode b : arr) backupCombo.add(b.path("id").asText(""));
        }
        Button rollback = new Button(backups, SWT.PUSH);
        rollback.setText("Rollback selected backup");
        rollback.addListener(SWT.Selection, e -> {
            String id = backupCombo.getText();
            if (id.isBlank()) return;
            client().rollbackConfiguration(id).whenComplete((res, err) -> async(() -> {
                if (err != null) { statusMessage = "Rollback failed: " + rootMessage(err); refreshToolbar(); return; }
                statusMessage = "Rolled back to " + id;
                load();
            }));
        });
    }

    // ------------------------------------------------------------ operations

    private void validateConfig() {
        if (working == null) return;
        client().validateConfiguration(working).whenComplete((res, err) -> async(() -> {
            if (err != null) { statusMessage = "Validation failed: " + rootMessage(err); refreshToolbar(); return; }
            validation = res;
            statusMessage = res.path("valid").asBoolean() ? "Validation passed" : "Validation failed";
            renderSelectedTab();
        }));
    }

    private void saveConfig() {
        if (working == null) return;
        client().saveConfiguration(working, clean.path("revision").asLong(1)).whenComplete((res, err) -> async(() -> {
            if (err != null) {
                statusMessage = "Save failed: " + rootMessage(err);
                refreshToolbar();
                MessageDialog.openError(root.getShell(), "Save failed", rootMessage(err));
                return;
            }
            if (!res.path("saved").asBoolean(false)) {
                validation = res.get("validation");
                statusMessage = "Not saved: validation failed";
                renderSelectedTab();
                return;
            }
            JsonNode life = res.path("lifecycle");
            statusMessage = "Saved revision " + res.path("revision").asLong(0) + " — "
                    + life.path("message").asText("saved")
                    + (life.path("requiresServiceRestart").asBoolean() ? " · service restart required" : "");
            applySnapshot(res.get("configuration"));
            renderSelectedTab();
        }));
    }

    private void resetDefaults() {
        if (clean == null) return;
        if (!MessageDialog.openQuestion(root.getShell(), "Restore EVO-Code defaults",
                "Restore built-in EVO-Code DEFAULT configuration? A backup is created first.")) return;
        client().resetConfiguration(clean.path("revision").asLong(1)).whenComplete((res, err) -> async(() -> {
            if (err != null) { statusMessage = "Reset failed: " + rootMessage(err); refreshToolbar(); return; }
            applySnapshot(res.get("configuration"));
            statusMessage = "Built-in EVO-Code defaults restored";
            renderSelectedTab();
        }));
    }

    private void refreshDiagnostics() {
        client().configurationDiagnostics().whenComplete((res, err) -> async(() -> {
            if (err != null) { statusMessage = "Diagnostics failed: " + rootMessage(err); refreshToolbar(); return; }
            diagnostics = res.get("diagnostics");
            validation = res.get("validation");
            statusMessage = "Diagnostics refreshed";
            renderSelectedTab();
        }));
    }

    private void testProviders() {
        client().providers().whenComplete((res, err) -> async(() -> {
            if (err != null) { MessageDialog.openError(root.getShell(), "Provider test", rootMessage(err)); return; }
            List<String> ids = new ArrayList<>();
            if (res.isArray()) {
                for (JsonNode p : res) ids.add(p.path("id").asText(p.path("providerId").asText("")));
            } else if (res.isObject()) {
                res.fieldNames().forEachRemaining(k -> {
                    if ("providers".equals(k) && res.path(k).isArray()) {
                        for (JsonNode p : res.path(k)) ids.add(p.path("id").asText(p.path("providerId").asText("")));
                    } else if (res.path(k).isObject()) ids.add(k);
                });
            }
            if (ids.isEmpty()) ids.addAll(java.util.Arrays.asList("enr", "ollama"));
            StringBuilder out = new StringBuilder();
            for (String id : ids) {
                if (id == null || id.isBlank()) continue;
                try { out.append(id).append(": ").append(client().testProvider(id).get().toString()).append("\n"); }
                catch (Exception ex) { out.append(id).append(": FAILED ").append(rootMessage(ex)).append("\n"); }
            }
            MessageDialog.openInformation(root.getShell(), "Provider connectivity", out.toString());
        }));
    }

    private void exportConfig() {
        client().exportConfiguration().whenComplete((exp, err) -> async(() -> {
            if (err != null) { MessageDialog.openError(root.getShell(), "Export failed", rootMessage(err)); return; }
            FileDialog dlg = new FileDialog(root.getShell(), SWT.SAVE);
            dlg.setFileName("evo-code-config-export.json");
            String file = dlg.open();
            if (file == null) return;
            try {
                Files.writeString(Path.of(file), exp.toPrettyString(), StandardCharsets.UTF_8);
                statusMessage = "Exported EVO-Code configuration to " + file;
                refreshToolbar();
            } catch (Exception ex) { MessageDialog.openError(root.getShell(), "Export failed", ex.getMessage()); }
        }));
    }

    private void importConfig() {
        FileDialog dlg = new FileDialog(root.getShell(), SWT.OPEN);
        dlg.setFilterExtensions(new String[]{"*.json"});
        String file = dlg.open();
        if (file == null) return;
        try {
            JsonNode imported = mapper.readTree(Files.readString(Path.of(file), StandardCharsets.UTF_8));
            if (imported instanceof ObjectNode copy) {
                for (String k : List.of("exportedAt", "exportMetadata", "defaults", "effective",
                        "diagnostics", "validation", "configDirectory", "configFile", "owner")) copy.remove(k);
                client().importConfiguration(copy, clean.path("revision").asLong(1)).whenComplete((res, err) -> async(() -> {
                    if (err != null) { MessageDialog.openError(root.getShell(), "Import failed", rootMessage(err)); return; }
                    if (res.path("saved").asBoolean(false)) { statusMessage = "Imported configuration"; load(); }
                    else { validation = res.get("validation"); statusMessage = "Import validation failed"; renderSelectedTab(); }
                }));
            }
        } catch (Exception ex) { MessageDialog.openError(root.getShell(), "Import failed", ex.getMessage()); }
    }

    // ------------------------------------------------------------ helpers

    private Group group(Composite parent, String title) {
        Group g = new Group(parent, SWT.NONE);
        g.setText(title);
        g.setLayout(new GridLayout(1, false));
        g.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        return g;
    }
    private Label label(Composite parent, String text) {
        Label l = new Label(parent, SWT.WRAP);
        l.setText(text);
        GridData gd = new GridData(GridData.FILL_HORIZONTAL);
        gd.widthHint = 900;
        l.setLayoutData(gd);
        return l;
    }
    private void addTable(Composite parent, String[] headers, List<String[]> rows) {
        Table table = new Table(parent, SWT.BORDER | SWT.FULL_SELECTION | SWT.V_SCROLL | SWT.H_SCROLL);
        table.setHeaderVisible(true);
        table.setLinesVisible(true);
        for (String h : headers) {
            TableColumn col = new TableColumn(table, SWT.NONE);
            col.setText(h);
            col.setWidth(130);
        }
        for (String[] row : rows) {
            TableItem item = new TableItem(table, SWT.NONE);
            item.setText(row);
        }
        GridData gd = new GridData(GridData.FILL_HORIZONTAL);
        gd.heightHint = Math.min(260, 28 + rows.size() * 22);
        table.setLayoutData(gd);
    }

    public void refreshContent() {
        load();
    }

    public void setFocus() {
        if (root != null && !root.isDisposed()) root.setFocus();
    }

    public boolean isLoaded() {
        return loaded;
    }

    /** Number of configuration tabs (for UI smoke/screenshot tests). */
    public int tabCount() {
        return tabFolder == null ? 0 : tabFolder.getItemCount();
    }

    /** Selects one configuration tab by index and renders it. */
    public void selectTab(int index) {
        if (tabFolder == null || index < 0 || index >= tabFolder.getItemCount()) return;
        tabFolder.setSelection(index);
        renderSelectedTab();
    }

    /** Captures the current shell to a PNG (automated UI evidence helper). */
    public void captureTo(Path file) throws Exception {
        Shell shell = root.getShell();
        Display display = shell.getDisplay();
        Rectangle bounds = shell.getBounds();
        Image image = new Image(display, bounds.width, bounds.height);
        GC gc = new GC(image);
        try {
            shell.print(gc);
            ImageLoader loader = new ImageLoader();
            loader.data = new org.eclipse.swt.graphics.ImageData[]{image.getImageData()};
            Files.createDirectories(file.getParent());
            loader.save(file.toString(), SWT.IMAGE_PNG);
        } finally {
            gc.dispose();
            image.dispose();
        }
    }

    /** Standalone SWT screenshot launcher for automated RCP UI evidence (does not replace the Eclipse view registration). */
    public static void main(String[] args) throws Exception {
        String base = args.length > 0 ? args[0] : "http://127.0.0.1:29790";
        Path outDir = args.length > 1 ? Path.of(args[1]) : Path.of("/tmp/evocode-rcp-screenshots");
        EvoCodeApiClient client = new EvoCodeApiClient(base);
        Display display = new Display();
        Shell shell = new Shell(display);
        shell.setText("EVO-Code RCP Configuration");
        shell.setLayout(new GridLayout(1, false));
        shell.setSize(1400, 920);
        EvoCodeConfigurationPanel view = new EvoCodeConfigurationPanel(client);
        view.createPartControl(shell);
        shell.open();
        shell.moveAbove(null);
        shell.setBounds(0, 0, 1400, 920);
        shell.forceActive();
        long deadline = System.currentTimeMillis() + 10000;
        while (!view.isLoaded() && System.currentTimeMillis() < deadline) {
            if (!display.readAndDispatch()) {
                try { Thread.sleep(20); } catch (InterruptedException e) { break; }
            }
        }
        shell.forceActive();
        long raiseUntil = System.currentTimeMillis() + 400;
        while (System.currentTimeMillis() < raiseUntil) {
            if (!display.readAndDispatch()) {
                try { Thread.sleep(15); } catch (InterruptedException ignored) { }
            }
        }
        for (int i = 0; i < TAB_COUNT; i++) {
            view.selectTab(i);
            long end = System.currentTimeMillis() + 300;
            while (System.currentTimeMillis() < end) {
                if (!display.readAndDispatch()) {
                    try { Thread.sleep(15); } catch (InterruptedException ignored) { }
                }
            }
            view.captureTo(outDir.resolve("evocode-rcp-" + String.format("%02d", i + 1) + "-" + TABS[i] + ".png"));
        }
        shell.close();
        display.dispose();
    }

    private static final int TAB_COUNT = 10;
}
