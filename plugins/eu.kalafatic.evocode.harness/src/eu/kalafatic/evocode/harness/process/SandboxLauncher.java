package eu.kalafatic.evocode.harness.process;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Small OS-level sandbox launcher using Linux Landlock (unprivileged LSM).
 *
 * <p>This is not a second execution engine: it is a narrow helper process spawned by the
 * single {@link ExecutionService}. It creates a Landlock ruleset that grants read-only
 * access to explicitly listed system/runtime paths, read-write access only to the
 * workspace and a private temporary directory, denies all other filesystem access and
 * denies TCP bind/connect, then applies the ruleset to itself and runs the requested
 * command. Restrictions are inherited by descendants and cannot be relaxed.</p>
 *
 * <p>No external XML/JSON content is interpreted here; arguments are a private,
 * internal contract with {@link ProcessSandbox}.</p>
 */
public final class SandboxLauncher {

    private static final long SYS_LANDLOCK_CREATE_RULESET = 444;
    private static final long SYS_LANDLOCK_ADD_RULE = 445;
    private static final long SYS_LANDLOCK_RESTRICT_SELF = 446;
    private static final long SYS_PRCTL = 157;
    private static final long PR_SET_NO_NEW_PRIVS = 38;
    private static final long LANDLOCK_CREATE_RULESET_VERSION = 1;
    private static final long LANDLOCK_RULE_PATH_BENEATH = 1;
    private static final int O_PATH = 0x200000;
    private static final int O_CLOEXEC = 0x80000;
    private static final int AT_FDCWD = -100;
    private static final long SYS_OPENAT = 257;

    private static final long FS_EXECUTE = 1L;
    private static final long FS_WRITE_FILE = 1L << 1;
    private static final long FS_READ_FILE = 1L << 2;
    private static final long FS_READ_DIR = 1L << 3;
    private static final long FS_ALL = (1L << 15) - 1;
    private static final long FS_READ_ONLY = FS_EXECUTE | FS_READ_FILE | FS_READ_DIR;
    private static final long FS_DEVICE = FS_READ_FILE | FS_WRITE_FILE | FS_READ_DIR;
    private static final long NET_BIND_TCP = 1L;
    private static final long NET_CONNECT_TCP = 1L << 1;
    private static final int UNAVAILABLE_EXIT = 125;

    private static final MethodHandle SYSCALL = resolveSyscall();

    private SandboxLauncher() {
    }

    private static MethodHandle resolveSyscall() {
        try {
            Linker linker = Linker.nativeLinker();
            SymbolLookup libc = linker.defaultLookup();
            return linker.downcallHandle(libc.find("syscall").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                            ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                            ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                            ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG),
                    Linker.Option.firstVariadicArg(1));
        } catch (Throwable t) {
            return null;
        }
    }

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Throwable t) {
            System.err.println("EVO_CODE_SANDBOX_UNAVAILABLE: " + t.getMessage());
            System.exit(UNAVAILABLE_EXIT);
        }
    }

    private static void run(String[] args) throws Exception {
        List<String> readOnly = new ArrayList<>();
        List<String> readWrite = new ArrayList<>();
        List<String> restoreEnv = new ArrayList<>();
        List<String> command = new ArrayList<>();
        String cwd = null;
        boolean probe = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--probe" -> probe = true;
                case "--ro" -> readOnly.add(args[++i]);
                case "--rw" -> readWrite.add(args[++i]);
                case "--cwd" -> cwd = args[++i];
                case "--restore" -> restoreEnv.add(args[++i]);
                case "--" -> {
                    for (int j = i + 1; j < args.length; j++) {
                        command.add(args[j]);
                    }
                    i = args.length;
                }
                default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
            }
        }
        long abi = syscall(SYS_LANDLOCK_CREATE_RULESET, 0, 0,
                LANDLOCK_CREATE_RULESET_VERSION, 0, 0);
        if (probe) {
            System.exit(abi >= 4 ? 0 : 2);
        }
        if (SYSCALL == null || abi < 4) {
            System.err.println("EVO_CODE_SANDBOX_UNAVAILABLE: Landlock ABI " + abi
                    + " (ABI >= 4 required for filesystem + TCP isolation)");
            System.exit(UNAVAILABLE_EXIT);
        }
        applyRules(readOnly, readWrite);
        if (command.isEmpty()) {
            throw new IllegalArgumentException("No command supplied");
        }
        ProcessBuilder builder = new ProcessBuilder(command);
        if (cwd != null && !cwd.isBlank()) {
            builder.directory(Path.of(cwd).toFile());
        }
        Map<String, String> environment = builder.environment();
        for (String entry : restoreEnv) {
            int separator = entry.indexOf('=');
            if (separator > 0) {
                environment.put(entry.substring(0, separator), entry.substring(separator + 1));
            }
        }
        builder.inheritIO();
        Process process = builder.start();
        System.exit(process.waitFor());
    }

    private static void applyRules(List<String> readOnly, List<String> readWrite) throws Exception {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment attr = arena.allocate(16);
            long handledFs = FS_ALL;
            long handledNet = NET_BIND_TCP | NET_CONNECT_TCP;
            attr.set(ValueLayout.JAVA_LONG_UNALIGNED, 0, handledFs);
            attr.set(ValueLayout.JAVA_LONG_UNALIGNED, 8, handledNet);
            int ruleset = (int) syscall(SYS_LANDLOCK_CREATE_RULESET, attr.address(), 16, 0,
                    0, 0);
            if (ruleset < 0) {
                throw new IllegalStateException("landlock_create_ruleset failed");
            }
            for (String path : readOnly) {
                addPathRule(arena, ruleset, path, FS_READ_ONLY);
            }
            for (String path : readWrite) {
                addPathRule(arena, ruleset, path, FS_ALL);
            }
            addPathRule(arena, ruleset, "/dev", FS_DEVICE);
            long prctl = syscall(SYS_PRCTL, PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0);
            if (prctl != 0) {
                throw new IllegalStateException("prctl(PR_SET_NO_NEW_PRIVS) failed");
            }
            long restricted = syscall(SYS_LANDLOCK_RESTRICT_SELF, ruleset, 0, 0, 0, 0);
            if (restricted != 0) {
                throw new IllegalStateException("landlock_restrict_self failed");
            }
        }
    }

    private static void addPathRule(Arena arena, int ruleset, String path, long access)
            throws Exception {
        if (path == null || path.isBlank() || !Files.exists(Path.of(path))) {
            return;
        }
        try (Arena local = Arena.ofConfined()) {
            MemorySegment cpath = local.allocateFrom(path);
            int fd = (int) syscall(SYS_OPENAT, AT_FDCWD, cpath.address(),
                    O_PATH | O_CLOEXEC, 0, 0);
            if (fd < 0) {
                return;
            }
            MemorySegment rule = arena.allocate(16);
            rule.set(ValueLayout.JAVA_LONG_UNALIGNED, 0, access);
            rule.set(ValueLayout.JAVA_INT_UNALIGNED, 8, fd);
            long added = syscall(SYS_LANDLOCK_ADD_RULE, ruleset,
                    LANDLOCK_RULE_PATH_BENEATH, rule.address(), 0, 0);
            if (added != 0) {
                throw new IllegalStateException("landlock_add_rule failed for " + path);
            }
        }
    }

    private static long syscall(long... args) {
        if (SYSCALL == null) {
            return -1;
        }
        try {
            long[] padded = new long[6];
            System.arraycopy(args, 0, padded, 0, Math.min(args.length, 6));
            return (long) SYSCALL.invokeExact(padded[0], padded[1], padded[2], padded[3],
                    padded[4], padded[5]);
        } catch (Throwable t) {
            throw new IllegalStateException("syscall failed: " + t.getMessage(), t);
        }
    }
}
