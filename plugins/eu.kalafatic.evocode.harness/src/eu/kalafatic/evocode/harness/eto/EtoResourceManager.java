package eu.kalafatic.evocode.harness.eto;

import eu.kalafatic.evocode.core.eto.EtoResourceLease;
import eu.kalafatic.evocode.core.eto.EtoTask;
import eu.kalafatic.evocode.core.eto.EtoWorkflow;
import eu.kalafatic.evocode.core.service.EtoWorkflowService;
import eu.kalafatic.evocode.harness.process.ExecutionService;
import eu.kalafatic.evocode.harness.tool.ToolRegistry;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Resource discovery, estimation, allocation and lease management for ETO.
 * Uses real OS/JVM measurements and the existing ToolRegistry/ExecutionService; it never
 * grants a GPU when no measured GPU memory is available.
 */
public final class EtoResourceManager {

    private final EtoWorkflowService store;
    private final Supplier<ToolRegistry> toolRegistry;
    private final Supplier<ExecutionService> executionService;
    private final Path dataDir;
    private final long defaultLeaseSeconds;

    public EtoResourceManager(EtoWorkflowService store, Supplier<ToolRegistry> toolRegistry,
                              Supplier<ExecutionService> executionService, Path dataDir,
                              long defaultLeaseSeconds) {
        this.store = store;
        this.toolRegistry = toolRegistry == null ? () -> null : toolRegistry;
        this.executionService = executionService == null ? () -> null : executionService;
        this.dataDir = dataDir == null ? Path.of(System.getProperty("java.io.tmpdir"))
                : dataDir;
        this.defaultLeaseSeconds = defaultLeaseSeconds <= 0 ? 900 : defaultLeaseSeconds;
    }

    public record GpuDevice(int index, String name, long totalMb, long freeMb, long usedMb,
                            int utilizationPercent) { }

    private final com.fasterxml.jackson.databind.ObjectMapper mapper =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** JSON snapshot of measured resources for persisted resource planning/audit. */
    public String discoverJson() {
        Snapshot s = discover();
        try {
            var root = mapper.createObjectNode();
            root.put("capturedAt", s.capturedAt());
            root.put("cpuCores", s.cpuCores());
            root.put("ramTotalMb", s.ramTotalMb());
            root.put("ramFreeMb", s.ramFreeMb());
            root.put("diskTotalMb", s.diskTotalMb());
            root.put("diskFreeMb", s.diskFreeMb());
            root.put("osName", s.osName());
            root.put("osVersion", s.osVersion());
            root.put("javaVersion", s.javaVersion());
            var gpus = root.putArray("gpus");
            for (GpuDevice g : s.gpus()) {
                var n = gpus.addObject();
                n.put("index", g.index());
                n.put("name", g.name());
                n.put("totalMb", g.totalMb());
                n.put("freeMb", g.freeMb());
                n.put("usedMb", g.usedMb());
                n.put("utilizationPercent", g.utilizationPercent());
            }
            root.set("tools", mapper.valueToTree(s.tools()));
            root.set("executables", mapper.valueToTree(s.executables()));
            return root.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    public record Snapshot(int cpuCores, long ramTotalMb, long ramFreeMb,
                           long diskTotalMb, long diskFreeMb, List<GpuDevice> gpus,
                           List<String> tools, Map<String, Boolean> executables,
                           String osName, String osVersion, String javaVersion,
                           String capturedAt) { }

    public record AllocationResult(boolean granted, List<EtoResourceLease> leases,
                                   String error) { }

    /** Measures actual resources available on this machine (no assumptions). */
    public Snapshot discover() {
        int cpu = Math.max(1, Runtime.getRuntime().availableProcessors());
        long ramTotal = 0;
        long ramFree = 0;
        try {
            java.lang.management.OperatingSystemMXBean bean =
                    ManagementFactory.getOperatingSystemMXBean();
            if (bean instanceof com.sun.management.OperatingSystemMXBean sun) {
                ramTotal = Math.max(0, sun.getTotalMemorySize() / (1024L * 1024L));
                ramFree = Math.max(0, sun.getFreeMemorySize() / (1024L * 1024L));
            }
        } catch (Throwable ignored) {
            ramTotal = Math.max(0, Runtime.getRuntime().maxMemory() / (1024L * 1024L));
            ramFree = Math.max(0, Runtime.getRuntime().freeMemory() / (1024L * 1024L));
        }
        long diskTotal = 0;
        long diskFree = 0;
        try {
            Path probe = Files.isDirectory(dataDir) ? dataDir : dataDir.toAbsolutePath().getParent();
            if (probe != null) {
                FileStore fs = Files.getFileStore(probe);
                diskTotal = fs.getTotalSpace() / (1024L * 1024L);
                diskFree = fs.getUsableSpace() / (1024L * 1024L);
            }
        } catch (Exception ignored) {
            // disk metrics remain 0 when unavailable
        }
        List<GpuDevice> gpus = queryGpus();
        List<String> tools = new ArrayList<>();
        ToolRegistry registry = toolRegistry.get();
        if (registry != null) {
            registry.definitions().stream().map(d -> d.name()).sorted().forEach(tools::add);
        }
        Map<String, Boolean> executables = new LinkedHashMap<>();
        for (String cmd : List.of("javac", "java", "mvn", "git", "nvidia-smi", "bash")) {
            executables.put(cmd, executableAvailable(cmd));
        }
        return new Snapshot(cpu, ramTotal, ramFree, diskTotal, diskFree, gpus, tools,
                executables, System.getProperty("os.name", ""),
                System.getProperty("os.version", ""),
                System.getProperty("java.version", ""), Instant.now().toString());
    }

    private boolean executableAvailable(String name) {
        String path = System.getenv("PATH");
        if (path == null) return false;
        for (String dir : path.split(java.io.File.pathSeparator)) {
            try {
                Path candidate = Path.of(dir, name);
                if (Files.isExecutable(candidate)) return true;
            } catch (Exception ignored) {
            }
        }
        if ("javac".equals(name)) {
            String home = System.getProperty("java.home");
            return home != null && Files.isExecutable(Path.of(home, "bin", "javac"));
        }
        return false;
    }

    private List<GpuDevice> queryGpus() {
        ExecutionService executions = executionService.get();
        if (executions == null || !executableAvailable("nvidia-smi")) {
            return List.of();
        }
        try {
            Path cwd = Files.isDirectory(dataDir) ? dataDir : dataDir.toAbsolutePath();
            ExecutionService.Execution execution = executions.start(
                    new ExecutionService.ExecutionSpec(
                            List.of("nvidia-smi",
                                    "--query-gpu=index,name,memory.total,memory.free,memory.used,utilization.gpu",
                                    "--format=csv,noheader,nounits"),
                            cwd, Map.of(), 6L, "eto-resource", null, null,
                            "eto-resource-discovery", () -> false, cwd, true));
            ExecutionService.AwaitResult result = execution.await();
            if (!result.ok()) return List.of();
            List<GpuDevice> gpus = new ArrayList<>();
            for (String line : execution.output().split("\\R")) {
                String[] p = line.split(",");
                if (p.length < 6) continue;
                try {
                    gpus.add(new GpuDevice(Integer.parseInt(p[0].trim()), p[1].trim(),
                            Long.parseLong(p[2].trim()), Long.parseLong(p[3].trim()),
                            Long.parseLong(p[4].trim()), Integer.parseInt(p[5].trim())));
                } catch (NumberFormatException ignored) {
                }
            }
            return gpus;
        } catch (IOException | RuntimeException e) {
            return List.of();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }
    }

    /** Parses resource requirement tokens such as gpu_vram_mb:4096, ram_mb:512, tool:shell. */
    public static List<String> normalizeRequirements(List<String> raw) {
        Set<String> result = new LinkedHashSet<>();
        if (raw != null) {
            for (String item : raw) {
                if (item == null) continue;
                for (String part : item.split(",")) {
                    String trimmed = part.trim();
                    if (!trimmed.isBlank()) result.add(trimmed);
                }
            }
        }
        return List.copyOf(result);
    }

    /** Allocates resource leases for a workflow task from actual available capacity. */
    public synchronized AllocationResult allocate(EtoWorkflow workflow, EtoTask task,
                                                  List<String> rawRequirements) {
        List<String> requirements = normalizeRequirements(rawRequirements);
        if (requirements.isEmpty()) {
            return new AllocationResult(true, List.of(), "");
        }
        Snapshot snapshot = discover();
        List<EtoResourceLease> active = store.activeLeases();
        Map<String, Double> used = new LinkedHashMap<>();
        for (EtoResourceLease lease : active) {
            used.merge(lease.resourceType(), lease.granted(), Double::sum);
        }
        Map<String, Double> need = new LinkedHashMap<>();
        Set<String> toolsNeeded = new LinkedHashSet<>();
        boolean gpuRequired = false;
        boolean gpuVm = false;
        boolean cpuFallback = false;
        for (String req : requirements) {
            String lower = req.toLowerCase(Locale.ROOT);
            if (lower.equals("gpu_required") || lower.equals("gpu")) {
                gpuRequired = true;
                continue;
            }
            if (lower.equals("gpu_preferred")) continue;
            if (lower.equals("cpu_fallback")) { cpuFallback = true; continue; }
            if (lower.startsWith("tool:")) {
                toolsNeeded.add(req.substring(req.indexOf(':') + 1).trim());
                continue;
            }
            String key = lower;
            String value = "";
            int sep = lower.indexOf(':');
            if (sep < 0) sep = lower.indexOf('=');
            if (sep > 0) {
                key = lower.substring(0, sep).trim();
                value = lower.substring(sep + 1).trim();
            }
            try {
                if (value.isBlank()) throw new NumberFormatException();
                double amount = Double.parseDouble(value);
                if (amount < 0) throw new NumberFormatException();
                switch (key) {
                    case "cpu", "cpu_cores" -> need.merge("cpu_cores", amount, Double::sum);
                    case "ram_mb", "memory_mb" -> need.merge("ram_mb", amount, Double::sum);
                    case "ram_gb", "memory_gb" -> need.merge("ram_mb", amount * 1024d, Double::sum);
                    case "gpu_vram_mb", "vram_mb" -> {
                        need.merge("gpu_vram_mb", amount, Double::sum);
                        gpuVm = true;
                    }
                    case "gpu_vram_gb", "vram_gb" -> {
                        need.merge("gpu_vram_mb", amount * 1024d, Double::sum);
                        gpuVm = true;
                    }
                    case "disk_mb", "disk" -> need.merge("disk_mb", amount, Double::sum);
                    default -> throw new IllegalArgumentException("Unsupported resource requirement: "
                            + req);
                }
            } catch (IllegalArgumentException e) {
                return deny(workflow, task, key, 0, "invalid resource requirement: " + req);
            }
        }
        // Check tools first
        ToolRegistry registry = toolRegistry.get();
        for (String tool : toolsNeeded) {
            boolean available = registry != null && registry.find(tool).isPresent();
            if (!available && !executableAvailable(tool)) {
                return deny(workflow, task, "tool", 0,
                        "required tool unavailable: " + tool);
            }
        }
        long gpuFree = snapshot.gpus().stream().mapToLong(GpuDevice::freeMb).sum();
        long gpuTotal = snapshot.gpus().stream().mapToLong(GpuDevice::totalMb).sum();
        if (gpuRequired || gpuVm) {
            double requested = need.getOrDefault("gpu_vram_mb", 0d);
            double usedGpu = used.getOrDefault("gpu_vram_mb", 0d);
            if (snapshot.gpus().isEmpty()) {
                if (cpuFallback && !gpuRequired) {
                    need.remove("gpu_vram_mb");
                } else {
                    return deny(workflow, task, "gpu_vram_mb", requested,
                            "no GPU device available (requested " + (long) requested + " MB VRAM)");
                }
            } else if (requested > 0
                    && (requested > gpuFree || usedGpu + requested > gpuTotal)) {
                return deny(workflow, task, "gpu_vram_mb", requested,
                        "insufficient GPU VRAM: requested " + (long) requested
                                + " MB, measured free " + gpuFree + " MB, leased "
                                + (long) usedGpu + " MB");
            }
        }
        double needCpu = need.getOrDefault("cpu_cores", 0d);
        if (needCpu > snapshot.cpuCores()) {
            return deny(workflow, task, "cpu_cores", needCpu, "insufficient CPU cores: requested "
                    + (long) needCpu + ", available " + snapshot.cpuCores());
        }
        if (used.getOrDefault("cpu_cores", 0d) + needCpu > snapshot.cpuCores()) {
            return deny(workflow, task, "cpu_cores", needCpu,
                    "CPU cores already leased by other ETO tasks");
        }
        double needRam = need.getOrDefault("ram_mb", 0d);
        long ramBase = snapshot.ramFreeMb() > 0 ? snapshot.ramFreeMb()
                : Math.max(0, Runtime.getRuntime().maxMemory() / (1024L * 1024L));
        if (needRam > ramBase) {
            return deny(workflow, task, "ram_mb", needRam, "insufficient RAM: requested "
                    + (long) needRam + " MB, measured free " + ramBase + " MB");
        }
        if (used.getOrDefault("ram_mb", 0d) + needRam > ramBase) {
            return deny(workflow, task, "ram_mb", needRam,
                    "RAM already leased by other ETO tasks");
        }
        double needDisk = need.getOrDefault("disk_mb", 0d);
        if (needDisk > snapshot.diskFreeMb()) {
            return deny(workflow, task, "disk_mb", needDisk, "insufficient disk: requested "
                    + (long) needDisk + " MB, measured free " + snapshot.diskFreeMb() + " MB");
        }
        if (used.getOrDefault("disk_mb", 0d) + needDisk > snapshot.diskFreeMb()) {
            return deny(workflow, task, "disk_mb", needDisk,
                    "disk space already leased by other ETO tasks");
        }
        if (need.isEmpty()) {
            // tool-only requirement: record an audit lease for the tool reservation
            if (toolsNeeded.isEmpty()) {
                return new AllocationResult(true, List.of(), "");
            }
            List<EtoResourceLease> leases = new ArrayList<>();
            Instant expires = Instant.now().plusSeconds(defaultLeaseSeconds);
            for (String tool : toolsNeeded) {
                EtoResourceLease lease = new EtoResourceLease(UUID.randomUUID().toString(),
                        workflow.id(), task.id(), "tool", 1, 1, tool,
                        EtoResourceLease.ACTIVE, expires, Instant.now(), null,
                        "tool reservation");
                store.recordLease(lease);
                leases.add(lease);
            }
            return new AllocationResult(true, leases, "");
        }
        List<EtoResourceLease> leases = new ArrayList<>();
        Instant expires = Instant.now().plusSeconds(defaultLeaseSeconds);
        for (Map.Entry<String, Double> entry : need.entrySet()) {
            String unit = switch (entry.getKey()) {
                case "cpu_cores" -> "cores";
                case "ram_mb", "gpu_vram_mb", "disk_mb" -> "MB";
                default -> "";
            };
            EtoResourceLease lease = new EtoResourceLease(UUID.randomUUID().toString(),
                    workflow.id(), task.id(), entry.getKey(), entry.getValue(),
                    entry.getValue(), unit, EtoResourceLease.ACTIVE, expires,
                    Instant.now(), null,
                    "granted by ETO resource manager (" + snapshot.cpuCores() + " cores, "
                            + snapshot.ramFreeMb() + " MB free RAM, " + gpuFree
                            + " MB free VRAM)");
            store.recordLease(lease);
            leases.add(lease);
        }
        return new AllocationResult(true, leases, "");
    }

    private AllocationResult deny(EtoWorkflow workflow, EtoTask task, String type,
                                  double requested, String reason) {
        EtoResourceLease denied = new EtoResourceLease(UUID.randomUUID().toString(),
                workflow.id(), task == null ? "" : task.id(), type, requested, 0,
                type.endsWith("_mb") ? "MB" : type.equals("cpu_cores") ? "cores" : "",
                EtoResourceLease.DENIED, Instant.now().plusSeconds(defaultLeaseSeconds),
                Instant.now(), null, reason);
        store.recordLease(denied);
        return new AllocationResult(false, List.of(denied), reason);
    }

    public void releaseTaskLeases(String workflowId, String taskId) {
        for (EtoResourceLease lease : store.activeLeases()) {
            if (lease.workflowId().equals(workflowId)
                    && (taskId == null || taskId.isBlank() || lease.taskId().equals(taskId))) {
                store.updateLease(new EtoResourceLease(lease.id(), lease.workflowId(),
                        lease.taskId(), lease.resourceType(), lease.requested(),
                        lease.granted(), lease.unit(), EtoResourceLease.RELEASED,
                        lease.leaseExpiresAt(), lease.createdAt(), Instant.now(),
                        lease.details() + " (released)"));
            }
        }
    }

    public int recoverExpiredLeases() {
        int count = 0;
        Instant now = Instant.now();
        for (EtoResourceLease lease : store.activeLeases()) {
            if (lease.leaseExpiresAt() != null && lease.leaseExpiresAt().isBefore(now)) {
                store.updateLease(new EtoResourceLease(lease.id(), lease.workflowId(),
                        lease.taskId(), lease.resourceType(), lease.requested(),
                        lease.granted(), lease.unit(), EtoResourceLease.EXPIRED,
                        lease.leaseExpiresAt(), lease.createdAt(), now,
                        lease.details() + " (lease expired)"));
                count++;
            }
        }
        return count;
    }

    public Optional<ExecutionService> executionService() {
        return Optional.ofNullable(executionService.get());
    }

    public ToolRegistry toolRegistry() {
        return toolRegistry.get();
    }
}
