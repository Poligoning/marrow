package com.marrow.hostcore;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.lang.ref.Reference;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Java 25 multi-release {@link NativeBackend} using the Foreign Function & Memory API.
 *
 * <p>Package-private so {@code META-INF/versions/25/com/marrow/hostcore/FfmNativeBackend.class}
 * passes {@code jar --validate} without adding a new public entry outside the base release.
 * Instantiated by {@link NativeBackend#create()} on Java 22+.
 *
 * <p>All native library mappings and long-lived off-heap allocations live in {@link Arena#global()}
 * so the runtime library is never unloaded during JVM teardown (preserving {@code BLD-001}
 * safety). Short-lived string marshaling reuses an 8 KiB per-thread direct scratch segment with a
 * zero-allocation ASCII fast path and spills to a temporary {@link Arena#ofConfined()} only when
 * the encoded payload exceeds {@value #SCRATCH_BYTES} bytes or a call re-enters on the same thread.
 * Atomic 64-bit cursor loads/stores use a 64-bit-aligned little-endian {@link VarHandle} with
 * {@code getAcquire} and {@code setRelease} (emitting {@code ldar}/{@code stlr} on ARM64).
 */
final class FfmNativeBackend implements NativeBackend {
    static final int SCRATCH_BYTES = 8 * 1024;
    private static final byte[] EMPTY_BYTES = new byte[0];

    private static final ValueLayout.OfShort SHORT_LE =
        ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfInt INT_LE =
        ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE =
        ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfFloat FLOAT_LE =
        ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfDouble DOUBLE_LE =
        ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    // 8-byte aligned layout required by VarHandle getAcquire/setRelease atomic access modes.
    private static final VarHandle VH_LONG_ALIGNED_LE =
        ValueLayout.JAVA_LONG.withOrder(ByteOrder.LITTLE_ENDIAN).varHandle();

    // Thread-local 8 KiB scratch buffer reclaimed automatically when the owning thread exits.
    // Covers hot config payloads such as "hud.hidden" and "shader.msfu_hex" (15 + 1,984 B)
    // with zero per-call heap allocation or Arena.ofConfined() churn.
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private static final class Scratch {
        final MemorySegment seg = Arena.ofAuto().allocate(SCRATCH_BYTES, 8L);
        boolean inUse;
    }

    // Lazy holder so the single restricted reinterpret(Long.MAX_VALUE) call runs at most once
    // and only when raw-address cursor access is invoked, avoiding per-call segment allocation.
    private static final class AllMemory {
        @SuppressWarnings("restricted")
        static final MemorySegment SEGMENT = MemorySegment.NULL.reinterpret(Long.MAX_VALUE);

        private AllMemory() {}
    }

    // Immutable handle bundle published once per bind() so hot downcalls perform a single volatile
    // read and never observe partially initialized handles during bind() failure or shutdown().
    private record Handles(
        MethodHandle abi,
        MethodHandle init,
        MethodHandle shutdown,
        MethodHandle dispatch,
        MethodHandle resize,
        MethodHandle poll,
        MethodHandle reload,
        MethodHandle mmap,
        MethodHandle query,
        MethodHandle setCfg,
        MethodHandle threadEnter,
        MethodHandle threadLeave,
        MethodHandle lastTrap
    ) {}

    // Bound together or not at all, so a runtime without them reads as "no move worlds".
    private record MoveHandles(
        MethodHandle create,
        MethodHandle free,
        MethodHandle shape,
        MethodHandle section,
        MethodHandle block,
        MethodHandle drop,
        MethodHandle move
    ) {}

    private final AtomicBoolean bound = new AtomicBoolean();
    private final AtomicBoolean warnedMissingTls = new AtomicBoolean();
    private volatile Handles handles;
    private volatile MoveHandles moves;

    FfmNativeBackend() {}

    static FfmNativeBackend forTest(
        MethodHandle abi,
        MethodHandle shutdown,
        MethodHandle dispatch,
        MethodHandle poll,
        MethodHandle mmap,
        MethodHandle reload,
        MethodHandle query,
        MethodHandle setCfg,
        MethodHandle lastTrap
    ) {
        FfmNativeBackend backend = new FfmNativeBackend();
        backend.handles = new Handles(
            abi, null, shutdown, dispatch, null, poll, reload, mmap, query, setCfg, null, null, lastTrap
        );
        backend.bound.set(true);
        return backend;
    }

    static byte[] copyNativeForTest(long addr, int len) {
        if (len == 0) {
            return EMPTY_BYTES;
        }
        if (addr <= 0L || len < 0 || addr > Long.MAX_VALUE - len) {
            throw new IllegalArgumentException(
                "Invalid native test slice: addr=0x" + Long.toHexString(addr) + " len=" + len
            );
        }
        byte[] out = new byte[len];
        MemorySegment.copy(AllMemory.SEGMENT, JAVA_BYTE, addr, out, 0, len);
        return out;
    }

    @Override
    public String backendName() {
        return "ffm-25";
    }

    @Override
    public long hostCapBit() {
        return HostAbi.HCAP_FFM_25;
    }

    @Override
    @SuppressWarnings("restricted")
    public synchronized boolean bind(String absDllPath) {
        if (bound.get()) {
            return true;
        }
        if (absDllPath == null || absDllPath.isEmpty()) {
            System.err.println("[Marrow] FFM bind skipped: native library path is empty");
            return false;
        }
        try {
            Path path = Path.of(absDllPath).toAbsolutePath();
            SymbolLookup lib = SymbolLookup.libraryLookup(path, Arena.global());
            Linker linker = Linker.nativeLinker();

            // critical(false) is applied strictly to short, lock-free leaf calls with no I/O or
            // upcalls: marrow_abi_version here, plus marrow_move and marrow_move_block in bindMoves.
            // marrow_dispatch and all other marrow_* downcalls intentionally stay non-critical:
            // marrow_dispatch acquires runtime reentrancy/state locks, invokes OpenGL drivers,
            // performs filesystem or clock calls, and executes mod/shader hooks that can run longer
            // than a microsecond leaf call and must allow JVM GC safepoints without stalling threads.
            MethodHandle fnAbi = linker.downcallHandle(
                lib.findOrThrow("marrow_abi_version"),
                FunctionDescriptor.of(JAVA_INT),
                Linker.Option.critical(false)
            );
            MethodHandle fnInit = linker.downcallHandle(
                lib.findOrThrow("marrow_init"),
                FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG)
            );
            MethodHandle fnShutdown = linker.downcallHandle(
                lib.findOrThrow("marrow_shutdown"),
                FunctionDescriptor.ofVoid()
            );
            MethodHandle fnDispatch = linker.downcallHandle(
                lib.findOrThrow("marrow_dispatch"),
                FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG)
            );
            MethodHandle fnResize = linker.downcallHandle(
                lib.findOrThrow("marrow_on_resize"),
                FunctionDescriptor.ofVoid(JAVA_LONG, JAVA_INT, JAVA_INT)
            );
            MethodHandle fnPoll = linker.downcallHandle(
                lib.findOrThrow("marrow_poll_control"),
                FunctionDescriptor.of(JAVA_INT, JAVA_LONG)
            );
            MethodHandle fnReload = linker.downcallHandle(
                lib.findOrThrow("marrow_reload_mod"),
                FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG)
            );
            MethodHandle fnMmap = linker.downcallHandle(
                lib.findOrThrow("marrow_mmap_clot"),
                FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG)
            );
            MethodHandle fnQuery = linker.downcallHandle(
                lib.findOrThrow("marrow_query"),
                FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG)
            );
            MethodHandle fnSetCfg = linker.downcallHandle(
                lib.findOrThrow("marrow_set_config"),
                FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG)
            );

            // Optional Blood runtime TLS/trap hooks stay non-critical to remain safepoint-safe.
            MethodHandle fnThreadEnter = bindOptional(
                linker, lib.find("blood_thread_enter"), FunctionDescriptor.of(JAVA_INT)
            );
            MethodHandle fnThreadLeave = bindOptional(
                linker, lib.find("blood_thread_leave"), FunctionDescriptor.ofVoid()
            );
            Optional<MemorySegment> trapSym = lib.find("blood_cdylib_last_trap")
                .or(() -> lib.find("blood_take_last_trap"));
            MethodHandle fnLastTrap = bindOptional(linker, trapSym, FunctionDescriptor.of(JAVA_INT));
            if ((fnThreadEnter == null || fnThreadLeave == null || fnLastTrap == null)
                && warnedMissingTls.compareAndSet(false, true)) {
                System.err.println(
                    "[Marrow] FFM note: optional Blood TLS/trap symbols missing from " + path.getFileName()
                );
            }

            MoveHandles fnMoves = bindMoves(linker, lib);
            this.handles = new Handles(
                fnAbi, fnInit, fnShutdown, fnDispatch, fnResize, fnPoll,
                fnReload, fnMmap, fnQuery, fnSetCfg, fnThreadEnter, fnThreadLeave, fnLastTrap
            );
            this.moves = fnMoves;
            this.bound.set(true);
            return true;
        } catch (Throwable t) {
            handleError("bind(" + absDllPath + ")", t);
            return false;
        }
    }

    @SuppressWarnings("restricted")
    private static MethodHandle bindOptional(
        Linker linker, Optional<MemorySegment> sym, FunctionDescriptor desc
    ) {
        return sym.map(s -> linker.downcallHandle(s, desc)).orElse(null);
    }

    @SuppressWarnings("restricted")
    private static MoveHandles bindMoves(Linker linker, SymbolLookup lib) {
        if (lib.find("marrow_move").isEmpty()) {
            return null;
        }
        // One move, or one block, is a short leaf call: no locks, I/O or upcalls. Those two run many
        // thousands of times a tick, so they skip the thread state change. The others may allocate.
        Linker.Option leaf = Linker.Option.critical(false);
        return new MoveHandles(
            linker.downcallHandle(lib.findOrThrow("marrow_move_new"), FunctionDescriptor.of(JAVA_LONG)),
            linker.downcallHandle(lib.findOrThrow("marrow_move_free"), FunctionDescriptor.ofVoid(JAVA_LONG)),
            linker.downcallHandle(lib.findOrThrow("marrow_move_shape"), FunctionDescriptor.of(
                JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG,
                JAVA_LONG, JAVA_LONG)),
            linker.downcallHandle(lib.findOrThrow("marrow_move_section"), FunctionDescriptor.of(
                JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG)),
            linker.downcallHandle(lib.findOrThrow("marrow_move_block"), FunctionDescriptor.ofVoid(
                JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT), leaf),
            linker.downcallHandle(lib.findOrThrow("marrow_move_drop"), FunctionDescriptor.ofVoid(
                JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT)),
            linker.downcallHandle(lib.findOrThrow("marrow_move"), FunctionDescriptor.of(
                JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_LONG), leaf)
        );
    }

    @Override
    public long moveNew() {
        MoveHandles h = this.moves;
        if (h == null) {
            return 0L;
        }
        try {
            return (long) h.create.invokeExact();
        } catch (Throwable t) {
            handleError("moveNew", t);
            return 0L;
        }
    }

    @Override
    public void moveFree(long world) {
        MoveHandles h = this.moves;
        if (h == null) {
            return;
        }
        try {
            h.free.invokeExact(world);
        } catch (Throwable t) {
            handleError("moveFree", t);
        }
    }

    @Override
    public int moveShape(long world, long cutsAddr, int nx, int ny, int nz, long cellsAddr, int cells) {
        MoveHandles h = this.moves;
        if (h == null || world == 0L || cutsAddr == 0L || cellsAddr == 0L
            || nx < 2 || ny < 2 || nz < 2 || cells <= 0) {
            return -1;
        }
        long ys = cutsAddr + 8L * nx;
        long zs = ys + 8L * ny;
        try {
            int rc = (int) h.shape.invokeExact(
                world, cutsAddr, (long) nx, ys, (long) ny, zs, (long) nz, cellsAddr, (long) cells);
            return rc >= 2 ? rc : -1;
        } catch (Throwable t) {
            handleError("moveShape", t);
            return -1;
        }
    }

    @Override
    public boolean moveSection(long world, int dim, int x, int y, int z, long idsAddr, int count) {
        MoveHandles h = this.moves;
        if (h == null || world == 0L || count < 0 || (count > 0 && idsAddr == 0L)) {
            return false;
        }
        try {
            return (int) h.section.invokeExact(
                world, (long) dim, (long) x, (long) y, (long) z, idsAddr, (long) count) == 1;
        } catch (Throwable t) {
            handleError("moveSection", t);
            return false;
        }
    }

    @Override
    public void moveBlock(long world, int dim, int x, int y, int z, int shape) {
        MoveHandles h = this.moves;
        if (h == null) {
            return;
        }
        try {
            h.block.invokeExact(world, dim, x, y, z, shape);
        } catch (Throwable t) {
            handleError("moveBlock", t);
        }
    }

    @Override
    public void moveDrop(long world, int dim, int x, int z, int minY, int maxY) {
        MoveHandles h = this.moves;
        if (h == null) {
            return;
        }
        try {
            h.drop.invokeExact(world, dim, x, z, minY, maxY);
        } catch (Throwable t) {
            handleError("moveDrop", t);
        }
    }

    @Override
    public int move(long world, long addr) {
        MoveHandles h = this.moves;
        if (h == null || world == 0L || addr == 0L) {
            return 0;
        }
        try {
            return (int) h.move.invokeExact(world, addr, 15L);
        } catch (Throwable t) {
            handleError("move", t);
            return 0;
        }
    }

    @Override
    public boolean isBound() {
        return bound.get();
    }

    @Override
    public OffHeapRegion allocAligned(long bytes, long align) {
        if (bytes <= 0L) {
            throw new IllegalArgumentException("bytes must be > 0, got " + bytes);
        }
        if (align <= 0L || (align & (align - 1L)) != 0L) {
            throw new IllegalArgumentException("align must be a positive power of two, got " + align);
        }
        // Arena.global().allocate(long, long) is specified to return zero-initialized native memory
        // and never closes, matching BLD-001 teardown safety.
        MemorySegment seg = Arena.global().allocate(bytes, align);
        return new FfmOffHeapRegion(seg);
    }

    @Override
    public int abiVersion() {
        Handles h = this.handles;
        if (h == null) {
            return -1;
        }
        try {
            return (int) h.abi.invokeExact();
        } catch (Throwable t) {
            handleError("abiVersion", t);
            return -1;
        }
    }

    @Override
    public int init(long frameAddr, long glLoaderAddr) {
        Handles h = this.handles;
        if (h == null) {
            return -1;
        }
        try {
            return (int) h.init.invokeExact(frameAddr, glLoaderAddr);
        } catch (Throwable t) {
            handleError("init", t);
            return -1;
        }
    }

    @Override
    public synchronized void shutdown() {
        if (!bound.compareAndSet(true, false)) {
            return;
        }
        Handles h = this.handles;
        this.handles = null;
        this.moves = null;
        if (h == null || h.shutdown == null) {
            return;
        }
        try {
            h.shutdown.invokeExact();
        } catch (Throwable t) {
            handleError("shutdown", t);
        }
    }

    @Override
    public int dispatch(long frameAddr, long hookBit) {
        Handles h = this.handles;
        if (h == null) {
            return 0;
        }
        try {
            return (int) h.dispatch.invokeExact(frameAddr, hookBit);
        } catch (Throwable t) {
            handleError("dispatch", t);
            return 0;
        }
    }

    @Override
    public int pollControl(long frameAddr) {
        Handles h = this.handles;
        if (h == null) {
            return -1;
        }
        try {
            return (int) h.poll.invokeExact(frameAddr);
        } catch (Throwable t) {
            handleError("pollControl", t);
            return -1;
        }
    }

    @Override
    public void onResize(long frameAddr, int width, int height) {
        Handles h = this.handles;
        if (h == null) {
            return;
        }
        try {
            h.resize.invokeExact(frameAddr, width, height);
        } catch (Throwable t) {
            handleError("onResize", t);
        }
    }

    @Override
    public long mmapClot(long slot, String clotPath) {
        Handles h = this.handles;
        if (h == null || slot < 0L || clotPath == null || clotPath.isEmpty()) {
            return -1L;
        }
        try {
            if (clotPath.length() <= SCRATCH_BYTES) {
                Scratch buf = SCRATCH.get();
                if (!buf.inUse) {
                    buf.inUse = true;
                    MemorySegment seg = buf.seg;
                    try {
                        int len = tryWriteAscii(clotPath, seg, 0L);
                        if (len >= 0) {
                            return (long) h.mmap.invokeExact(slot, seg.address(), (long) len);
                        }
                        byte[] utf8 = clotPath.getBytes(StandardCharsets.UTF_8);
                        if (utf8.length <= SCRATCH_BYTES) {
                            MemorySegment.copy(utf8, 0, seg, JAVA_BYTE, 0L, utf8.length);
                            return (long) h.mmap.invokeExact(slot, seg.address(), (long) utf8.length);
                        }
                        return invokeOneUtf8Spill(h.mmap, slot, utf8);
                    } finally {
                        buf.inUse = false;
                        Reference.reachabilityFence(seg);
                    }
                }
            }
            return invokeOneUtf8Spill(h.mmap, slot, clotPath.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            handleError("mmapClot", t);
            return -1L;
        }
    }

    private static long invokeOneUtf8Spill(MethodHandle fn, long slot, byte[] utf8) throws Throwable {
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment seg = tmp.allocateFrom(JAVA_BYTE, utf8);
            return (long) fn.invokeExact(slot, seg.address(), (long) utf8.length);
        }
    }

    @Override
    public int reloadMod(long slot, String dllPath, String shadowDir) {
        Handles h = this.handles;
        if (h == null || slot < 0L || dllPath == null || dllPath.isEmpty()) {
            return -1;
        }
        return invokeTwoUtf8("reloadMod", h.reload, slot, dllPath, shadowDir);
    }

    @Override
    public int setConfig(long flags, String key, String val) {
        Handles h = this.handles;
        if (h == null || key == null || key.isEmpty()) {
            return -1;
        }
        return invokeTwoUtf8("setConfig", h.setCfg, flags, key, val);
    }

    @Override
    public int setConfigBytes(long flags, String key, byte[] val) {
        Handles h = this.handles;
        if (h == null || key == null || key.isEmpty()) {
            return -1;
        }
        byte[] b2 = (val == null || val.length == 0) ? EMPTY_BYTES : val;
        try {
            if ((long) key.length() + (long) b2.length <= SCRATCH_BYTES) {
                Scratch buf = SCRATCH.get();
                if (!buf.inUse) {
                    buf.inUse = true;
                    MemorySegment seg = buf.seg;
                    try {
                        int len1 = tryWriteAscii(key, seg, 0L);
                        if (len1 >= 0) {
                            long base = seg.address();
                            long p1 = len1 == 0 ? 0L : base;
                            long p2 = b2.length == 0 ? 0L : base + len1;
                            if (b2.length > 0) {
                                MemorySegment.copy(b2, 0, seg, JAVA_BYTE, len1, b2.length);
                            }
                            return (int) h.setCfg.invokeExact(flags, p1, (long) len1, p2, (long) b2.length);
                        }
                        byte[] b1 = key.getBytes(StandardCharsets.UTF_8);
                        if ((long) b1.length + (long) b2.length <= SCRATCH_BYTES) {
                            long base = seg.address();
                            long p1 = b1.length == 0 ? 0L : base;
                            long p2 = b2.length == 0 ? 0L : base + b1.length;
                            if (b1.length > 0) {
                                MemorySegment.copy(b1, 0, seg, JAVA_BYTE, 0L, b1.length);
                            }
                            if (b2.length > 0) {
                                MemorySegment.copy(b2, 0, seg, JAVA_BYTE, b1.length, b2.length);
                            }
                            return (int) h.setCfg.invokeExact(flags, p1, (long) b1.length, p2, (long) b2.length);
                        }
                        return invokeTwoUtf8Spill(h.setCfg, flags, b1, b2);
                    } finally {
                        buf.inUse = false;
                        Reference.reachabilityFence(seg);
                    }
                }
            }
            return invokeTwoUtf8Spill(h.setCfg, flags, key.getBytes(StandardCharsets.UTF_8), b2);
        } catch (Throwable t) {
            handleError("setConfigBytes", t);
            return -1;
        }
    }

    private static int invokeTwoUtf8(String op, MethodHandle fn, long first, String s1, String s2) {
        int n1 = s1.length();
        int n2 = (s2 == null) ? 0 : s2.length();
        try {
            if ((long) n1 + (long) n2 <= SCRATCH_BYTES) {
                Scratch buf = SCRATCH.get();
                if (!buf.inUse) {
                    buf.inUse = true;
                    MemorySegment seg = buf.seg;
                    try {
                        int len1 = tryWriteAscii(s1, seg, 0L);
                        if (len1 >= 0) {
                            int len2 = (n2 == 0) ? 0 : tryWriteAscii(s2, seg, len1);
                            if (len2 >= 0) {
                                long base = seg.address();
                                long p1 = len1 == 0 ? 0L : base;
                                long p2 = len2 == 0 ? 0L : base + len1;
                                return (int) fn.invokeExact(first, p1, (long) len1, p2, (long) len2);
                            }
                        }
                        byte[] b1 = s1.getBytes(StandardCharsets.UTF_8);
                        byte[] b2 = (n2 == 0) ? EMPTY_BYTES : s2.getBytes(StandardCharsets.UTF_8);
                        long need = (long) b1.length + (long) b2.length;
                        if (need <= SCRATCH_BYTES) {
                            long base = seg.address();
                            long p1 = b1.length == 0 ? 0L : base;
                            long p2 = b2.length == 0 ? 0L : base + b1.length;
                            if (b1.length > 0) {
                                MemorySegment.copy(b1, 0, seg, JAVA_BYTE, 0L, b1.length);
                            }
                            if (b2.length > 0) {
                                MemorySegment.copy(b2, 0, seg, JAVA_BYTE, b1.length, b2.length);
                            }
                            return (int) fn.invokeExact(first, p1, (long) b1.length, p2, (long) b2.length);
                        }
                        return invokeTwoUtf8Spill(fn, first, b1, b2);
                    } finally {
                        buf.inUse = false;
                        Reference.reachabilityFence(seg);
                    }
                }
            }
            byte[] b1 = s1.getBytes(StandardCharsets.UTF_8);
            byte[] b2 = (n2 == 0) ? EMPTY_BYTES : s2.getBytes(StandardCharsets.UTF_8);
            return invokeTwoUtf8Spill(fn, first, b1, b2);
        } catch (Throwable t) {
            handleError(op, t);
            return -1;
        }
    }

    private static int invokeTwoUtf8Spill(MethodHandle fn, long first, byte[] b1, byte[] b2) throws Throwable {
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment m1 = b1.length == 0 ? MemorySegment.NULL : tmp.allocateFrom(JAVA_BYTE, b1);
            MemorySegment m2 = b2.length == 0 ? MemorySegment.NULL : tmp.allocateFrom(JAVA_BYTE, b2);
            return (int) fn.invokeExact(first, m1.address(), (long) b1.length, m2.address(), (long) b2.length);
        }
    }

    // Writes 7-bit ASCII characters directly into dst with zero allocation, or returns -1 on any
    // non-ASCII code unit so callers fall back to StandardCharsets.UTF_8 (preserving surrogate rules).
    private static int tryWriteAscii(String s, MemorySegment dst, long offset) {
        int n = s.length();
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (c > 0x7F) {
                return -1;
            }
            dst.set(JAVA_BYTE, offset + i, (byte) c);
        }
        return n;
    }

    @Override
    public long query(long kind, long arg, long outAddr, long outCap) {
        Handles h = this.handles;
        if (h == null) {
            return -1L;
        }
        try {
            return (long) h.query.invokeExact(kind, arg, outAddr, outCap);
        } catch (Throwable t) {
            handleError("query", t);
            return -1L;
        }
    }

    @Override
    public int threadEnter() {
        Handles h = this.handles;
        if (h == null || h.threadEnter == null) {
            return 0;
        }
        try {
            return (int) h.threadEnter.invokeExact();
        } catch (Throwable t) {
            handleError("threadEnter", t);
            return -1;
        }
    }

    @Override
    public void threadLeave() {
        Handles h = this.handles;
        if (h == null || h.threadLeave == null) {
            return;
        }
        try {
            h.threadLeave.invokeExact();
        } catch (Throwable t) {
            handleError("threadLeave", t);
        }
    }

    @Override
    public int lastTrap() {
        Handles h = this.handles;
        if (h == null || h.lastTrap == null) {
            return 0;
        }
        try {
            return (int) h.lastTrap.invokeExact();
        } catch (Throwable t) {
            handleError("lastTrap", t);
            return -1;
        }
    }

    @Override
    public void releaseFence() {
        VarHandle.releaseFence();
    }

    @Override
    public void acquireFence() {
        VarHandle.acquireFence();
    }

    @Override
    public long loadLongAcquire(long addr) {
        checkAlignedNativeAddr(addr);
        return (long) VH_LONG_ALIGNED_LE.getAcquire(AllMemory.SEGMENT, addr);
    }

    @Override
    public void storeLongRelease(long addr, long value) {
        checkAlignedNativeAddr(addr);
        VH_LONG_ALIGNED_LE.setRelease(AllMemory.SEGMENT, addr, value);
    }

    private static void checkAlignedNativeAddr(long addr) {
        if (addr <= 0L || addr > Long.MAX_VALUE - Long.BYTES || (addr & 7L) != 0L) {
            throw new IllegalArgumentException(
                "Native cursor address must be in (0, Long.MAX_VALUE - 8] and 8-byte aligned: 0x"
                    + Long.toHexString(addr)
            );
        }
    }

    private static void handleError(String op, Throwable t) {
        if (t instanceof VirtualMachineError err) {
            throw err;
        }
        System.err.println("[Marrow] FFM " + op + " failed: " + t);
    }

    private static final class FfmOffHeapRegion implements OffHeapRegion {
        private final MemorySegment seg;

        FfmOffHeapRegion(MemorySegment seg) {
            this.seg = seg;
        }

        private void checkBounds(long offset, long len) {
            long size = seg.byteSize();
            if (offset < 0L || len < 0L || offset > size || len > (size - offset)) {
                throw new IndexOutOfBoundsException(
                    "OffHeapRegion bounds exceeded: offset=" + offset + " len=" + len + " size=" + size
                );
            }
        }

        private static void checkArrayBounds(byte[] arr, int off, int len) {
            if (arr == null || off < 0 || len < 0 || off > arr.length - len) {
                throw new IndexOutOfBoundsException("Byte array bounds exceeded: off=" + off + " len=" + len);
            }
        }

        @Override
        public long address() {
            return seg.address();
        }

        @Override
        public long byteSize() {
            return seg.byteSize();
        }

        @Override
        public byte getByte(long offset) {
            return seg.get(JAVA_BYTE, offset);
        }

        @Override
        public short getShort(long offset) {
            return seg.get(SHORT_LE, offset);
        }

        @Override
        public int getInt(long offset) {
            return seg.get(INT_LE, offset);
        }

        @Override
        public long getLong(long offset) {
            return seg.get(LONG_LE, offset);
        }

        @Override
        public float getFloat(long offset) {
            return seg.get(FLOAT_LE, offset);
        }

        @Override
        public double getDouble(long offset) {
            return seg.get(DOUBLE_LE, offset);
        }

        @Override
        public void putByte(long offset, byte value) {
            seg.set(JAVA_BYTE, offset, value);
        }

        @Override
        public void putShort(long offset, short value) {
            seg.set(SHORT_LE, offset, value);
        }

        @Override
        public void putInt(long offset, int value) {
            seg.set(INT_LE, offset, value);
        }

        @Override
        public void putLong(long offset, long value) {
            seg.set(LONG_LE, offset, value);
        }

        @Override
        public void putFloat(long offset, float value) {
            seg.set(FLOAT_LE, offset, value);
        }

        @Override
        public void putDouble(long offset, double value) {
            seg.set(DOUBLE_LE, offset, value);
        }

        @Override
        public void getBytes(long offset, byte[] dst, int dstOff, int len) {
            checkArrayBounds(dst, dstOff, len);
            checkBounds(offset, len);
            if (len > 0) {
                MemorySegment.copy(seg, JAVA_BYTE, offset, dst, dstOff, len);
            }
        }

        @Override
        public void putBytes(long offset, byte[] src, int srcOff, int len) {
            checkArrayBounds(src, srcOff, len);
            checkBounds(offset, len);
            if (len > 0) {
                MemorySegment.copy(src, srcOff, seg, JAVA_BYTE, offset, len);
            }
        }

        @Override
        public long loadLongAcquire(long offset) {
            checkBounds(offset, Long.BYTES);
            if ((offset & 7L) != 0L) {
                throw new IllegalArgumentException("loadLongAcquire offset must be 8-byte aligned: " + offset);
            }
            return (long) VH_LONG_ALIGNED_LE.getAcquire(seg, offset);
        }

        @Override
        public void storeLongRelease(long offset, long value) {
            checkBounds(offset, Long.BYTES);
            if ((offset & 7L) != 0L) {
                throw new IllegalArgumentException("storeLongRelease offset must be 8-byte aligned: " + offset);
            }
            VH_LONG_ALIGNED_LE.setRelease(seg, offset, value);
        }

        @Override
        public void fillZero(long offset, long len) {
            checkBounds(offset, len);
            if (len == 0L) {
                return;
            }
            if (offset == 0L && len == seg.byteSize()) {
                seg.fill((byte) 0);
            } else {
                seg.asSlice(offset, len).fill((byte) 0);
            }
        }
    }
}
