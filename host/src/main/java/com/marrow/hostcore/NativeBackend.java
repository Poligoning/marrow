package com.marrow.hostcore;

import java.util.Locale;

/**
 * Unified native transport abstraction spanning Java 8..21 (JNI + direct ByteBuffer) and
 * Java 22+/25 (Foreign Function & Memory API via the multi-release JAR overlay).
 *
 * <p>Callers obtain the active implementation through {@link #create()}. Set system property
 * {@code marrow.backend=jni} to force the JNI backend on newer JVMs, or {@code marrow.backend=ffm}
 * to require the FFM backend and fail loudly if unavailable.
 */
public interface NativeBackend {
    /** System property overriding automatic backend selection ({@code "ffm"} or {@code "jni"}). */
    String BACKEND_PROPERTY = "marrow.backend";

    /** Minimum Java feature release eligible for the FFM backend. */
    int FFM_MIN_JAVA_FEATURE = 22;

    /** Short identifier for diagnostics ({@code "ffm-25"} or {@code "jni-8"}). */
    String backendName();

    /** Corresponding {@code HostAbi.HCAP_*} capability bit for this backend. */
    long hostCapBit();

    /** Loads and binds the native Marrow shared library at {@code absDllPath}. */
    boolean bind(String absDllPath);

    /** Returns {@code true} after {@link #bind(String)} succeeds. */
    boolean isBound();

    /**
     * Allocates a zeroed off-heap region of {@code bytes} aligned to {@code align}
     * (must be a positive power of two; use {@link HostAbi#ALIGNMENT} for shared frames and rings).
     */
    OffHeapRegion allocAligned(long bytes, long align);

    default OffHeapRegion allocateAligned(long byteSize, long byteAlignment) {
        return allocAligned(byteSize, byteAlignment);
    }

    int abiVersion();
    int init(long frameAddr, long glLoaderAddr);
    void shutdown();
    int dispatch(long frameAddr, long hookBit);
    int pollControl(long frameAddr);
    void onResize(long frameAddr, int width, int height);
    long mmapClot(long slot, String clotPath);
    int reloadMod(long slot, String dllPath, String shadowDir);
    int setConfig(long flags, String key, String val);

    /**
     * Passes a UTF-8 {@code key} and raw binary {@code val} (pointer and exact byte length,
     * without UTF-8 transcoding or NUL truncation) to {@code marrow_set_config}.
     * Returns {@code -1} when unsupported by the backend or when {@code key} is null or empty.
     */
    default int setConfigBytes(long flags, String key, byte[] val) {
        return -1;
    }

    /** Convenience overload of {@link #setConfigBytes(long, String, byte[])} with {@code flags = 0L}. */
    default int setConfigBytes(String key, byte[] val) {
        return setConfigBytes(0L, key, val);
    }

    long query(long kind, long arg, long outAddr, long outCap);
    int threadEnter();
    void threadLeave();
    int lastTrap();

    /** Makes an empty move world (`marrow_move_new`), or returns {@code 0} when unsupported. */
    default long moveNew() {
        return 0L;
    }

    /** Frees a move world. */
    default void moveFree(long world) {
    }

    /**
     * Adds a collision shape and returns its id, or {@code -1}. {@code cutsAddr} holds the X, Y and
     * Z cuts one after the other; {@code cellsAddr} holds one byte per cell.
     */
    default int moveShape(long world, long cutsAddr, int nx, int ny, int nz, long cellsAddr, int cells) {
        return -1;
    }

    /** Stores {@code count} (4096, or 0 for only air) 16-bit shape ids as one section. */
    default boolean moveSection(long world, int dim, int x, int y, int z, long idsAddr, int count) {
        return false;
    }

    /** Records that one block now has collision shape {@code shape}. */
    default void moveBlock(long world, int dim, int x, int y, int z, int shape) {
    }

    /** Forgets the sections {@code minY..=maxY} of one chunk. */
    default void moveDrop(long world, int dim, int x, int z, int minY, int maxY) {
    }

    /**
     * Works out one move from the {@code 15} doubles at {@code addr}; see
     * {@code packages/runtime/moves.blood}. Returns {@code 0} declined (also the value returned if
     * a native entry traps), {@code 1} done, or {@code 2} section missing.
     */
    default int move(long world, long addr) {
        return 0;
    }

    default int takeLastTrap() {
        return lastTrap();
    }

    /** Ensures all prior reads and writes are ordered before any subsequent writes. */
    void releaseFence();

    /** Ensures all prior reads are ordered before any subsequent reads and writes. */
    void acquireFence();

    /** Loads a 64-bit little-endian integer from aligned raw native address {@code addr} with acquire ordering. */
    long loadLongAcquire(long addr);

    /** Stores a 64-bit little-endian integer to aligned raw native address {@code addr} with release ordering. */
    void storeLongRelease(long addr, long value);

    default long loadLongAcquire(OffHeapRegion region, long offset) {
        return region.loadLongAcquire(offset);
    }

    default void storeLongRelease(OffHeapRegion region, long offset, long value) {
        region.storeLongRelease(offset, value);
    }

    default byte getByte(OffHeapRegion region, long offset) {
        return region.getByte(offset);
    }

    default short getShort(OffHeapRegion region, long offset) {
        return region.getShort(offset);
    }

    default int getInt(OffHeapRegion region, long offset) {
        return region.getInt(offset);
    }

    default long getLong(OffHeapRegion region, long offset) {
        return region.getLong(offset);
    }

    default float getFloat(OffHeapRegion region, long offset) {
        return region.getFloat(offset);
    }

    default double getDouble(OffHeapRegion region, long offset) {
        return region.getDouble(offset);
    }

    default void getBytes(OffHeapRegion region, long offset, byte[] dst, int dstOff, int len) {
        region.getBytes(offset, dst, dstOff, len);
    }

    default void putByte(OffHeapRegion region, long offset, byte value) {
        region.putByte(offset, value);
    }

    default void putShort(OffHeapRegion region, long offset, short value) {
        region.putShort(offset, value);
    }

    default void putInt(OffHeapRegion region, long offset, int value) {
        region.putInt(offset, value);
    }

    default void putLong(OffHeapRegion region, long offset, long value) {
        region.putLong(offset, value);
    }

    default void putFloat(OffHeapRegion region, long offset, float value) {
        region.putFloat(offset, value);
    }

    default void putDouble(OffHeapRegion region, long offset, double value) {
        region.putDouble(offset, value);
    }

    default void putBytes(OffHeapRegion region, long offset, byte[] src, int srcOff, int len) {
        region.putBytes(offset, src, srcOff, len);
    }

    /** Creates the JDK 25 Foreign Function & Memory native backend. */
    static NativeBackend create() {
        String forced = System.getProperty(BACKEND_PROPERTY, "").trim().toLowerCase(Locale.ROOT);
        if (!forced.isEmpty() && !"ffm".equals(forced)) {
            throw new IllegalStateException(
                "Unsupported " + BACKEND_PROPERTY + "=" + forced + "; Marrow requires the JDK 25 FFM backend"
            );
        }
        return new FfmNativeBackend();
    }

    /** Parses the running JVM feature version (for example, {@code 8} for {@code "1.8"}, {@code 25} for {@code "25"}). */
    static int javaFeatureVersion() {
        String spec = System.getProperty("java.specification.version", "1.8").trim();
        if (spec.startsWith("1.") && spec.length() > 2) {
            spec = spec.substring(2);
        }
        int end = 0;
        while (end < spec.length() && Character.isDigit(spec.charAt(end))) {
            end++;
        }
        if (end == 0) {
            throw new IllegalStateException("Unparseable java.specification.version: " + spec);
        }
        return Integer.parseInt(spec.substring(0, end));
    }
}
