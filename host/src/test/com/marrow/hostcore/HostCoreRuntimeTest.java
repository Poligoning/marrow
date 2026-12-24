package com.marrow.hostcore;

import com.marrow.bridge.MarrowBridge;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure Java 8 unit tests for {@link HostCoreRuntime}, {@link ItemDef88}, and
 * {@link ProxyItemFactory} covering N2 cumulative {@code baseDefIndex}, 1.7.10
 * {@code gl_loader == 0} font missing diagnostics and stale-glyph clearing, N8 depth snapshot FBO
 * and shader frame boundary helpers, {@link VanillaRegistryCatalog} publishing and deduplication,
 * and {@code portBusBridge()} / {@code shaderGbufferBridge()} getters.
 */
public final class HostCoreRuntimeTest {
    private static int passed;

    private HostCoreRuntimeTest() {}

    /** Runs all HostCoreRuntime unit tests and exits cleanly on success. */
    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("marrow-hc-rt-test-");
        try {
            testServerTickUpdatesWallTimeAndRespectsStepMode(tmp);
            testIssues20And21S2cPollVanillaEffectsAndWarnOnce(tmp);
            testIssues151And152BlockStateResolverAndCommandNames();
            testIssue266PortMirrorGatingBackpressureAndSyncTracker(tmp);
            testTrackV4TerrainHelpersAndFogEncoding(tmp);
            testOnWorldSaveSyncsWorldDirConfig(tmp);
            testClotSlotLimit256AndOrderIndependentPackHash(tmp);
            testEncodeVcatV1DeterministicAndValidated();
            testIssue155LiveSdkHostBridges(tmp);
            testIssue153CmdNetSendRoutingAndRoundTrip(tmp);
            testIssues172And173RemoteClientAndInventoryMirror(tmp);
            testIssue163AgentBlockStateProbes(tmp);
            testIssue294AgentAssetReload(tmp);
            testIssue341AgentAssetReloadErrors(tmp);
            testIssue193Mem1PlayerNameEncoding();
            testIssue199PlayerInvWritesAndForceRepublish(tmp);
            testIssue200Mem1PlayerVitalsAndEffectsEncoding();
            testIssue228BlockFactsAndToolTableRegions(tmp);
            testIssue338BlockFactsOutlineShapes();
            testIssue255ItemDetailsCodecAndRings(tmp);
            testIssue329EntityExtrasCodecAndSummary(tmp);
            testIssue286ClientRecipesCodecAndRegion(tmp);
            testIssue306RegistryIdsCodecAndRegions(tmp);
            testIssue314WorldMetaAndServerAddress(tmp);
            testIssue351BlockAcksCodecTrackerAndGating(tmp);
            testIssue368WorldIdentityCodecPersistenceAndSpoofBlock(tmp);
            testIssue359LodBridgeCodecRingsAndProps(tmp);
            testIssue369BulkNetSchedulerAndPolicy(tmp);
            testIssue362BlockAppearanceCodecAndGating(tmp);
            testIssue361ChunkSnapshotCodecAndIngestFlags();
            testIssue360AtmosphereMrs2AndSeamMask(tmp);
            testIssue336ClientCommandHookAndIsolation(tmp);
            testIssue195ImmediateC2sDrain(tmp);
            testIssue254LoadFailureDiagnosticsAndNotices(tmp);
            testIssue342ShaderZipErrorDiagnostics(tmp);
            testIssue354ModLogsAndHostWarnOutput(tmp);
            testChunkGenEntityTickAndWorldSeed(tmp);
            testSurvivalBlockInteractAndSaveLifecycle(tmp);
            testComponentSerializerBindingAndEpoch(tmp);
            testPackSyncCodecRoundTripBoundsAndFuzz();
            testHostSpineCompatFfmMountCliAndControls(tmp);
            System.out.println("[HostCoreRuntimeTest] PASS (" + passed + " checks)");
        } finally {
            deleteRecursive(tmp);
        }
    }

    public static final class FakeFontId {
        public final String full;
        private FakeFontId(String full) { this.full = full; }
        public static FakeFontId fromNamespaceAndPath(String ns, String path) { return new FakeFontId(ns + ":" + path); }
    }

    public static final class FakeFontResource {
        private final byte[] data;
        public FakeFontResource(byte[] data) { this.data = data; }
        public InputStream open() { return new ByteArrayInputStream(data); }
    }

    public static final class FakeFontResourceManager {
        public final Map<String, byte[]> entries = new LinkedHashMap<String, byte[]>();
        public Optional<FakeFontResource> getResource(FakeFontId id) {
            byte[] d = id == null ? null : entries.get(id.full);
            return d == null ? Optional.<FakeFontResource>empty() : Optional.of(new FakeFontResource(d));
        }
    }

    public static final class FakeMcClient {
        private final FakeFontResourceManager rm;
        public FakeMcClient(FakeFontResourceManager rm) { this.rm = rm; }
        public FakeFontResourceManager getResourceManager() { return rm; }
    }

    public static final class FakeVcatLoc {
        private final String ns, path;
        public FakeVcatLoc(String ns, String path) { this.ns = ns; this.path = path; }
        public String ns() { return ns; }
        public String path() { return path; }
    }

    public static final class FakeVcatKey {
        private final FakeVcatLoc loc;
        public FakeVcatKey(String path) { this.loc = new FakeVcatLoc("minecraft", path); }
        public FakeVcatLoc loc() { return loc; }
    }

    public static final class FakeVcatComp {
        private final String text;
        public FakeVcatComp(String text) { this.text = text; }
        public String str() { return text; }
    }

    public static final class FakeVcatStack {
        private final FakeVcatItem item;
        public FakeVcatStack(FakeVcatItem item) { this.item = item; }
        public FakeVcatItem item() { return item; }
        public int maxStack() { return item.maxStack; }
        public int maxDmg() { return 0; }
    }

    public static final class FakeVcatItem {
        final int maxStack;
        final String name;
        public FakeVcatItem(int maxStack, String name) { this.maxStack = maxStack; this.name = name; }
        public int maxStack() { return maxStack; }
        public FakeVcatStack defStack() { return new FakeVcatStack(this); }
        public FakeVcatComp desc() { return new FakeVcatComp(name); }
    }

    public static final class FakeVcatFluid {
        final String name;
        public FakeVcatFluid(String name) { this.name = name; }
        public FakeVcatComp desc() { return new FakeVcatComp(name); }
    }

    public static final class FakeVcatReg<T> implements Iterable<T> {
        private final FakeVcatKey key;
        private final LinkedHashMap<FakeVcatLoc, T> map = new LinkedHashMap<FakeVcatLoc, T>();
        public FakeVcatReg(String path) { this.key = new FakeVcatKey(path); }
        public void add(String ns, String path, T val) { map.put(new FakeVcatLoc(ns, path), val); }
        public FakeVcatKey regKey() { return key; }
        public Set<FakeVcatLoc> keys() { return map.keySet(); }
        public Object getVal(FakeVcatLoc loc) { return map.get(loc); }
        @Override public Iterator<T> iterator() { return map.values().iterator(); }
    }

    public static final class FakeVcatBuiltIn {
        public static FakeVcatReg<FakeVcatItem> ITEMS;
        public static FakeVcatReg<FakeVcatFluid> FLUIDS;
    }

    private static byte[] buildMcnt(String[] ids) {
        ByteArrayOutputStream pool = new ByteArrayOutputStream();
        int[] offs = new int[ids.length];
        int[] lens = new int[ids.length];
        for (int i = 0; i < ids.length; i++) {
            byte[] b = ids[i].getBytes(StandardCharsets.UTF_8);
            offs[i] = pool.size();
            lens[i] = b.length;
            pool.write(b, 0, b.length);
        }
        byte[] poolBytes = pool.toByteArray();
        int poolOff = ItemDef88.MCNT_HEADER_AND_DIR_BYTES;
        int itemOff = poolOff + poolBytes.length;
        int total = itemOff + ids.length * ItemDef88.STRIDE;
        byte[] raw = new byte[total];
        Xxh64.putLe32(raw, 0, ItemDef88.MCNT_MAGIC);
        Xxh64.putLe32(raw, 4, ItemDef88.MCNT_VERSION);
        Xxh64.putLe32(raw, 12, ItemDef88.MCNT_TABLE_COUNT);
        HostCoreRuntime.putLe64(raw, 16, total);
        Xxh64.putLe32(raw, 24, poolOff);
        Xxh64.putLe32(raw, 28, poolBytes.length);
        int dirBase = ItemDef88.MCNT_HEADER_BYTES + ItemDef88.TBL_ITEM * ItemDef88.MCNT_DIR_ENTRY_BYTES;
        Xxh64.putLe32(raw, dirBase, itemOff);
        Xxh64.putLe32(raw, dirBase + 4, ids.length);
        Xxh64.putLe32(raw, dirBase + 8, ItemDef88.STRIDE);
        System.arraycopy(poolBytes, 0, raw, poolOff, poolBytes.length);
        for (int i = 0; i < ids.length; i++) {
            ItemDef88 def = new ItemDef88(
                i, ids[i], Xxh64.hash(ids[i]), offs[i], lens[i],
                64, 0, 0, ItemDef88.RARITY_COMMON, ItemDef88.ITEM_PLAIN,
                0, ItemDef88.ARMOR_NONE, 0f, 0f, 0f, 0f, 0f, 0f, 0, 0, 0f, 0, 0L, 0, 0, 0, 0
            );
            def.encodeRecord(raw, itemOff + i * ItemDef88.STRIDE);
        }
        return raw;
    }

    private static byte[] buildClotWithMcnt(byte[] mcnt) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[HostCoreRuntime.CLOT_HEADER_AND_DIR_BYTES]);
        pad64(out);
        int offGran = out.size() >>> 6;
        out.write(mcnt);
        pad64(out);
        byte[] img = out.toByteArray();
        System.arraycopy("CLOTIMG1".getBytes(StandardCharsets.US_ASCII), 0, img, 0, 8);
        Xxh64.putLe32(img, 8, 1);
        Xxh64.putLe32(img, 12, 1);
        HostCoreRuntime.putLe64(img, 16, img.length);
        Xxh64.putLe32(img, 24, 0);
        Xxh64.putLe32(img, 28, HostCoreRuntime.SECT_CONTENT_DEFS + 1);
        int base = HostCoreRuntime.CLOT_HEADER_BYTES + HostCoreRuntime.SECT_CONTENT_DEFS * 16;
        Xxh64.putLe32(img, base, offGran);
        Xxh64.putLe32(img, base + 4, 1);
        HostCoreRuntime.putLe64(img, base + 8, mcnt.length);
        Blake3.Hasher h = new Blake3.Hasher();
        h.update(img, 0, 32);
        h.update(img, HostCoreRuntime.CLOT_HEADER_BYTES, img.length - HostCoreRuntime.CLOT_HEADER_BYTES);
        System.arraycopy(h.digest(), 0, img, 32, 32);
        return img;
    }

    private static void pad64(ByteArrayOutputStream out) {
        int rem = out.size() & 63;
        if (rem != 0) {
            byte[] zeros = new byte[64 - rem];
            out.write(zeros, 0, zeros.length);
        }
    }

    private static final class Rec {
        final long hash;
        final byte[] key, name, desc;
        final int flags;
        Rec(long hash, byte[] key, byte[] name, byte[] desc, int flags) {
            this.hash = hash; this.key = key; this.name = name; this.desc = desc; this.flags = flags;
        }
    }

    public static final class V11Gs17 { public boolean hideGUI; public int guiScale = 1; }
    public static final class V11Prov17 { public int dimensionId = 0; }
    public static final class V11World17 {
        public final V11Prov17 provider = new V11Prov17();
        public final boolean isRemote = false;
        public final List<Object> spawned = new ArrayList<Object>();
        public boolean spawnEntityInWorld(Object e) { spawned.add(e); return true; }
    }
    public static final class V11Chunk17 {
        public final V11World17 worldObj;
        public final int xPosition;
        public final int zPosition;
        public final Object[] storageArrays = new Object[16];
        public int storageReads;
        public V11Chunk17(V11World17 w, int cx, int cz) { this.worldObj = w; this.xPosition = cx; this.zPosition = cz; }
        public Object[] getBlockStorageArray() { storageReads++; return storageArrays; }
    }
    public static final class V11Net17 {
        public double x, y, z; public float yaw, pitch; public int calls;
        public void setPlayerLocation(double x, double y, double z, float yaw, float pitch) {
            this.x = x; this.y = y; this.z = z; this.yaw = yaw; this.pitch = pitch; this.calls++;
        }
    }
    public static final class V11Player17 {
        public final V11World17 worldObj;
        public final V11Net17 playerNetServerHandler = new V11Net17();
        public V11Player17(V11World17 w) { this.worldObj = w; }
        public int getEntityId() { return 7; }
    }
    public static final class V11Cfg17 { public final List<Object> playerEntityList = new ArrayList<Object>(); }
    public static final class V11Srv17 {
        public final V11Cfg17 cfg = new V11Cfg17();
        public V11World17 ow;
        public V11Cfg17 getConfigurationManager() { return cfg; }
        public V11World17 worldServerForDimension(int d) { return d == 0 ? ow : null; }
    }
    public static final class V11Item17 {}
    public static final class V11Stack17 {
        public int stackSize; public int damage; public final V11Item17 item;
        public V11Stack17(V11Item17 item, int count, int dmg) { this.item = item; this.stackSize = count; this.damage = dmg; }
        public V11Stack17(V11Item17 item, int count) { this(item, count, 0); }
        public int getMaxStackSize() { return 64; }
    }
    public static final class V11EntityItem17 {
        public final V11Stack17 stack; public int delayBeforeCanPickup;
        public double motionX, motionY, motionZ;
        public V11EntityItem17(V11World17 w, double x, double y, double z, V11Stack17 s) { this.stack = s; }
    }

    private static final class HeapRegion implements OffHeapRegion {
        private volatile long addr;
        private final byte[] data;
        private final ByteBuffer buf;
        HeapRegion(long addr, int size) {
            this.addr = addr;
            this.data = new byte[size];
            this.buf = ByteBuffer.wrap(this.data).order(ByteOrder.LITTLE_ENDIAN);
        }
        @Override public long address() { return addr; }
        @Override public long byteSize() { return data.length; }
        @Override public synchronized byte getByte(long o) { return buf.get((int) o); }
        @Override public synchronized short getShort(long o) { return buf.getShort((int) o); }
        @Override public synchronized int getInt(long o) { return buf.getInt((int) o); }
        @Override public synchronized long getLong(long o) { return buf.getLong((int) o); }
        @Override public synchronized float getFloat(long o) { return buf.getFloat((int) o); }
        @Override public synchronized double getDouble(long o) { return buf.getDouble((int) o); }
        @Override public synchronized void putByte(long o, byte v) { buf.put((int) o, v); }
        @Override public synchronized void putShort(long o, short v) { buf.putShort((int) o, v); }
        @Override public synchronized void putInt(long o, int v) { buf.putInt((int) o, v); }
        @Override public synchronized void putLong(long o, long v) { buf.putLong((int) o, v); }
        @Override public synchronized void putFloat(long o, float v) { buf.putFloat((int) o, v); }
        @Override public synchronized void putDouble(long o, double v) { buf.putDouble((int) o, v); }
        @Override public synchronized void getBytes(long o, byte[] dst, int dOff, int len) { System.arraycopy(data, (int) o, dst, dOff, len); }
        @Override public synchronized void putBytes(long o, byte[] src, int sOff, int len) { System.arraycopy(src, sOff, data, (int) o, len); }
        @Override public synchronized long loadLongAcquire(long o) { return buf.getLong((int) o); }
        @Override public synchronized void storeLongRelease(long o, long v) { buf.putLong((int) o, v); }
        @Override public synchronized void fillZero(long o, long len) { Arrays.fill(data, (int) o, (int) (o + len), (byte) 0); }
    }

    private static final class MockBackend implements NativeBackend {
        private long nextAddr = 0x20000000L;
        private final Map<Long, HeapRegion> regions = new LinkedHashMap<Long, HeapRegion>();
        final Map<String, String> configs = Collections.synchronizedMap(new LinkedHashMap<String, String>());
        final Map<String, byte[]> configBytes = Collections.synchronizedMap(new LinkedHashMap<String, byte[]>());
        final Map<Long, String> mappedClots = Collections.synchronizedMap(new LinkedHashMap<Long, String>());
        final List<String> configOrder = new CopyOnWriteArrayList<String>();
        final List<Long> dispatchedHooks = new CopyOnWriteArrayList<Long>();
        final AtomicInteger setConfigCalls = new AtomicInteger();
        final AtomicInteger lastTrapCalls = new AtomicInteger();
        final AtomicInteger pollControlCalls = new AtomicInteger();
        volatile int nextDispatchRc;
        volatile int nextTrapCode;
        volatile long hooksMask;
        volatile boolean bound = true;
        volatile byte[] shaderStateResponse;
        final AtomicInteger shaderStateQueries = new AtomicInteger();
        volatile byte[] shaderStageFbosResponse;
        final AtomicInteger shaderStageFbosQueries = new AtomicInteger();
        volatile byte[] shaderPackMetaResponse;
        final AtomicInteger shaderPackMetaQueries = new AtomicInteger();
        volatile byte[] agentProbeBlocksResponse;
        volatile long agentProbeBlocksOverrideStatus = Long.MIN_VALUE;
        final AtomicInteger agentProbeBlocksQueries = new AtomicInteger();
        volatile byte[] agentAssetReloadResponse;
        final AtomicInteger agentAssetReloadQueries = new AtomicInteger();
        volatile byte[] shaderBlockEntityLutResponse;
        volatile long shaderBlockEntityLutOverrideProbe = Long.MIN_VALUE;
        final AtomicInteger shaderBlockEntityLutProbeQueries = new AtomicInteger();
        final AtomicInteger shaderBlockEntityLutCopyQueries = new AtomicInteger();
        volatile RuntimeException dispatchThrow;
        volatile byte[] clotSectionResponse;
        volatile String rejectConfigKey;
        volatile int rejectConfigRc = -2;
        volatile Runnable onDispatch;
        volatile Runnable onInit;
        volatile Runnable onMmapClot;
        volatile Runnable onPollControl;

        @Override public String backendName() { return "mock"; }
        @Override public long hostCapBit() { return HostAbi.HCAP_JNI_8; }
        @Override public boolean bind(String absDllPath) { bound = true; return true; }
        @Override public boolean isBound() { return bound; }
        @Override public synchronized OffHeapRegion allocAligned(long bytes, long align) {
            long rem = nextAddr % align;
            if (rem != 0L) nextAddr += (align - rem);
            long addr = nextAddr;
            nextAddr += ((bytes + align - 1L) / align) * align;
            HeapRegion r = new HeapRegion(addr, (int) bytes);
            regions.put(Long.valueOf(addr), r);
            return r;
        }
        @Override public int abiVersion() { return HostAbi.ABI_VERSION; }
        @Override public synchronized int init(long frameAddr, long glLoaderAddr) {
            HeapRegion f = regions.get(Long.valueOf(frameAddr));
            if (f != null && hooksMask != 0L) {
                f.putLong(HostAbi.HF_ACTIVE_HOOKS_MASK, hooksMask);
            }
            Runnable cb = onInit;
            if (cb != null) {
                cb.run();
            }
            return 0;
        }
        @Override public void shutdown() {}
        @Override public int dispatch(long frameAddr, long hookBit) {
            dispatchedHooks.add(Long.valueOf(hookBit));
            Runnable cb = onDispatch;
            if (cb != null) {
                cb.run();
            }
            RuntimeException ex = dispatchThrow;
            if (ex != null) {
                throw ex;
            }
            return nextDispatchRc;
        }
        @Override public int pollControl(long frameAddr) {
            pollControlCalls.incrementAndGet();
            Runnable cb = onPollControl;
            if (cb != null) {
                cb.run();
            }
            return 0;
        }
        @Override public void onResize(long frameAddr, int width, int height) {}
        @Override public long mmapClot(long slot, String clotPath) {
            mappedClots.put(Long.valueOf(slot), clotPath);
            Runnable cb = onMmapClot;
            if (cb != null) {
                cb.run();
            }
            return 4096L;
        }
        @Override public int reloadMod(long slot, String dllPath, String shadowDir) { return 0; }
        @Override public int setConfig(long flags, String key, String val) {
            setConfigCalls.incrementAndGet();
            configOrder.add(key);
            String rk = rejectConfigKey;
            if (rk != null && rk.equals(key)) {
                return rejectConfigRc;
            }
            configs.put(key, val);
            return 0;
        }
        @Override public int setConfigBytes(long flags, String key, byte[] val) {
            setConfigCalls.incrementAndGet();
            configOrder.add(key);
            String rk = rejectConfigKey;
            if (rk != null && rk.equals(key)) {
                return rejectConfigRc;
            }
            configBytes.put(key, val == null ? new byte[0] : val.clone());
            return 0;
        }
        @Override public synchronized long query(long kind, long arg, long outAddr, long outCap) {
            if (kind == HostCoreRuntime.QUERY_ABI_SCHEMA_HASH) {
                HeapRegion dst = regions.get(Long.valueOf(outAddr));
                if (dst != null && outCap >= 8L) {
                    dst.putLong(0L, HostAbi.ABI_SCHEMA_HASH);
                }
                return 8L;
            }
            if (kind == HostAbi.QUERY_CLOT_SECTION && arg == HostCoreRuntime.SECT_RECIPE_GRAPH) {
                byte[] resp = clotSectionResponse;
                if (resp == null) {
                    return 0L;
                }
                HeapRegion dst = regions.get(Long.valueOf(outAddr));
                if (dst != null && outCap >= resp.length) {
                    dst.putBytes(0L, resp, 0, resp.length);
                }
                return resp.length;
            }
            if (kind == HostAbi.QUERY_SHADER_STATE) {
                shaderStateQueries.incrementAndGet();
                byte[] resp = shaderStateResponse;
                if (resp == null) {
                    return 0L;
                }
                HeapRegion dst = regions.get(Long.valueOf(outAddr));
                if (dst != null && outCap >= resp.length) {
                    dst.putBytes(0L, resp, 0, resp.length);
                }
                return resp.length;
            }
            if (kind == HostAbi.QUERY_SHADER_STAGE_FBOS) {
                shaderStageFbosQueries.incrementAndGet();
                byte[] resp = shaderStageFbosResponse;
                if (resp == null) {
                    return 0L;
                }
                HeapRegion dst = regions.get(Long.valueOf(outAddr));
                if (dst != null && outCap >= resp.length) {
                    dst.putBytes(0L, resp, 0, resp.length);
                }
                return resp.length;
            }
            if (kind == HostCoreRuntime.QUERY_AGENT_ASSET_RELOAD) {
                agentAssetReloadQueries.incrementAndGet();
                byte[] resp = agentAssetReloadResponse;
                if (resp == null) {
                    return 0L;
                }
                if (outAddr != 0L && outCap >= resp.length) {
                    HeapRegion dst = regions.get(Long.valueOf(outAddr));
                    if (dst != null) {
                        dst.putBytes(0L, resp, 0, resp.length);
                        agentAssetReloadResponse = null;
                    }
                }
                return resp.length;
            }
            if (kind == HostCoreRuntime.QUERY_AGENT_PROBE_BLOCKS) {
                agentProbeBlocksQueries.incrementAndGet();
                long ov = agentProbeBlocksOverrideStatus;
                if (ov != Long.MIN_VALUE) {
                    return ov;
                }
                byte[] resp = agentProbeBlocksResponse;
                if (resp == null) {
                    return 0L;
                }
                HeapRegion dst = regions.get(Long.valueOf(outAddr));
                if (dst != null && outCap >= resp.length) {
                    dst.putBytes(0L, resp, 0, resp.length);
                }
                return resp.length;
            }
            if (kind == HostAbi.QUERY_SHADER_PACK_META) {
                shaderPackMetaQueries.incrementAndGet();
                byte[] resp = shaderPackMetaResponse;
                if (resp == null) {
                    return 0L;
                }
                HeapRegion dst = regions.get(Long.valueOf(outAddr));
                if (dst != null && outCap >= resp.length) {
                    dst.putBytes(0L, resp, 0, resp.length);
                }
                return resp.length;
            }
            if (kind == HostAbi.QUERY_SHADER_BLOCK_ENTITY_LUT) {
                long overrideProbe = shaderBlockEntityLutOverrideProbe;
                if (outAddr == 0L && outCap == 0L) {
                    shaderBlockEntityLutProbeQueries.incrementAndGet();
                    if (overrideProbe != Long.MIN_VALUE) {
                        return overrideProbe;
                    }
                    byte[] resp = shaderBlockEntityLutResponse;
                    return resp == null ? 0L : resp.length;
                }
                shaderBlockEntityLutCopyQueries.incrementAndGet();
                byte[] resp = shaderBlockEntityLutResponse;
                if (resp == null) {
                    return 0L;
                }
                if (outCap < resp.length) {
                    return resp.length;
                }
                HeapRegion dst = regions.get(Long.valueOf(outAddr));
                if (dst != null) {
                    dst.putBytes(0L, resp, 0, resp.length);
                }
                return resp.length;
            }
            return -1L;
        }
        @Override public int threadEnter() { return 0; }
        @Override public void threadLeave() {}
        @Override public int lastTrap() {
            lastTrapCalls.incrementAndGet();
            return nextTrapCode;
        }
        @Override public void releaseFence() {}
        @Override public void acquireFence() {}
        @Override public long loadLongAcquire(long addr) { return 0L; }
        @Override public void storeLongRelease(long addr, long value) {}
    }

    private static boolean hasDiag(HostDiagRing ring, HostDiagRing.Severity sev, String code) {
        for (HostDiagRing.Entry e : ring.snapshot()) {
            if (e.severity() == sev && code.equals(e.code())) {
                return true;
            }
        }
        return false;
    }

    private static int countDiag(HostDiagRing ring, String code) {
        int count = 0;
        for (HostDiagRing.Entry e : ring.snapshot()) {
            if (code.equals(e.code())) {
                count++;
            }
        }
        return count;
    }

    private static void expectIllegalArg(Runnable r, String msg) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            passed++;
            return;
        }
        throw new AssertionError("FAIL: " + msg + " (expected IllegalArgumentException)");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkEq(int expected, int actual, String msg) {
        if (expected != actual) throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        passed++;
    }

    private static void checkEq(float expected, float actual, String msg) {
        if (Float.compare(expected, actual) != 0) throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        passed++;
    }

    private static void checkEq(long expected, long actual, String msg) {
        if (expected != actual) throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        passed++;
    }

    private static void checkEq(String expected, String actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " expected='" + expected + "' actual='" + actual + "'");
        }
        passed++;
    }

    // -------------------------------------------------------------------------
    // 10. V13: VesselRuntime lifecycle, HOOK_WORLD_GBUFFER, font include, JEI & PacketArena
    // -------------------------------------------------------------------------

    private static int countHook(MockBackend b, long hookBit) {
        int n = 0;
        for (int i = 0; i < b.dispatchedHooks.size(); i++) {
            if (b.dispatchedHooks.get(i).longValue() == hookBit) {
                n++;
            }
        }
        return n;
    }

    private static void testServerTickUpdatesWallTimeAndRespectsStepMode(Path tmp) throws Exception {
        HostCoreRuntime rt = new HostCoreRuntime(new MockBackend(), tmp.resolve("srv-wall-time"), HostAbi.MC_1_21_1, true, false, true);
        try {
            rt.init(0L);
            checkEq(0L, rt.hostFrame().getLong(HostAbi.HF_WALL_TIME_NS), "HF_WALL_TIME_NS starts at 0 before first server tick");
            long tBefore = System.nanoTime();
            int spins = 0;
            while (System.nanoTime() == tBefore && spins < 10_000_000) {
                spins++;
                Thread.yield();
            }
            rt.onServerTick();
            long t1 = rt.hostFrame().getLong(HostAbi.HF_WALL_TIME_NS);
            check(t1 > 0L, "dedicated server onServerTick populates HF_WALL_TIME_NS");
            long tMid = System.nanoTime();
            spins = 0;
            while (System.nanoTime() == tMid && spins < 10_000_000) {
                spins++;
                Thread.yield();
            }
            rt.onServerTick();
            long t2 = rt.hostFrame().getLong(HostAbi.HF_WALL_TIME_NS);
            check(t2 > t1, "dedicated server onServerTick advances HF_WALL_TIME_NS across ticks");

            rt.hostFrame().putInt(HostAbi.HF_CLOCK_MODE, HostAbi.CLOCK_MODE_STEP);
            rt.hostFrame().putLong(HostAbi.HF_WALL_TIME_NS, 42_000_000L);
            rt.onServerTick();
            checkEq(42_000_000L, rt.hostFrame().getLong(HostAbi.HF_WALL_TIME_NS),
                "onServerTick preserves HF_WALL_TIME_NS in CLOCK_MODE_STEP");
        } finally {
            rt.shutdown();
        }
    }

    private static byte[] buildSignedMrcpSingleShaped(int recipeId, long plankHash, long stickHash) {
        int recOff = 128;
        int outOff = 192;
        int patOff = 256;
        int total = 384;
        byte[] buf = new byte[total];
        ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0, 0x3243524D);
        bb.putInt(4, 2);
        bb.putInt(8, 1);
        bb.putInt(12, 1);
        bb.putLong(16, total);
        bb.putInt(24, 0);
        bb.putInt(28, 1);
        bb.putInt(32, recOff);
        bb.putInt(36, 0);
        bb.putInt(40, outOff);
        bb.putInt(44, patOff);
        bb.putInt(48, 1);
        bb.putInt(recOff, recipeId);
        buf[recOff + 14] = 0; // shaped
        bb.putShort(recOff + 38, (short) 1);
        bb.putInt(recOff + 40, 0);
        bb.putInt(recOff + 44, 0);
        bb.putLong(outOff, stickHash);
        bb.putLong(outOff + 8, 4L);
        buf[patOff] = 1;
        buf[patOff + 1] = 2;
        bb.putLong(patOff + 8, plankHash);
        bb.putLong(patOff + 16, plankHash);
        Blake3.Hasher h = new Blake3.Hasher();
        h.update(buf, 0, 96);
        h.update(buf, 128, total - 128);
        System.arraycopy(h.digest(), 0, buf, 96, Blake3.DIGEST_LEN);
        return buf;
    }

    private static byte[] buildCompactMrcpSingleShapeless(long idHash, long itemHash) {
        // 64 hdr + 56 rec + 8 slot + 16 atom + 16 out + 0 shaped + 4 okOff + 4 ikOff = 168 bytes
        int total = 168;
        byte[] buf = new byte[total];
        ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0, 0x3243524D);
        bb.putInt(4, 2);
        bb.putInt(8, 1); // rn
        bb.putInt(12, 1); // sln
        bb.putInt(16, 1); // an
        bb.putInt(20, 1); // on
        bb.putInt(24, 0); // shn
        bb.putInt(56, 64); // recipesOff
        bb.putInt(60, total); // payloadOff
        int ro = 64;
        bb.putLong(ro, idHash);
        bb.putLong(ro + 8, Xxh64.hash("minecraft:crafting_shapeless"));
        bb.putInt(ro + 16, 0); // inOff
        bb.putInt(ro + 20, 0); // outOff
        bb.putInt(ro + 24, 0xFFFFFFFF); // shapedIdx
        buf[ro + 48] = 1; // shapeless
        buf[ro + 49] = 1; // inLen
        buf[ro + 50] = 1; // outLen
        int so = ro + 56;
        bb.putInt(so, 0); // atomOff
        bb.putShort(so + 4, (short) 1); // atomLen
        buf[so + 6] = 0; // slotIdx
        int ao = so + 8;
        bb.putLong(ao, itemHash);
        buf[ao + 8] = 0; // item atom
        bb.putInt(ao + 12, 2); // count
        int oo = ao + 16;
        bb.putLong(oo, itemHash);
        bb.putInt(oo + 8, 1);
        buf[oo + 14] = 0;
        return buf;
    }

    private static byte[] buildClotWithSection(int sectionId, byte[] payload) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[HostCoreRuntime.CLOT_HEADER_AND_DIR_BYTES]);
        pad64(out);
        int offGran = out.size() >>> 6;
        out.write(payload);
        pad64(out);
        byte[] img = out.toByteArray();
        System.arraycopy("CLOTIMG1".getBytes(StandardCharsets.US_ASCII), 0, img, 0, 8);
        Xxh64.putLe32(img, 8, 1);
        Xxh64.putLe32(img, 12, 1);
        HostCoreRuntime.putLe64(img, 16, img.length);
        Xxh64.putLe32(img, 24, 0);
        Xxh64.putLe32(img, 28, sectionId + 1);
        int base = HostCoreRuntime.CLOT_HEADER_BYTES + sectionId * 16;
        Xxh64.putLe32(img, base, offGran);
        Xxh64.putLe32(img, base + 4, 1);
        HostCoreRuntime.putLe64(img, base + 8, payload.length);
        Blake3.Hasher h = new Blake3.Hasher();
        h.update(img, 0, 32);
        h.update(img, HostCoreRuntime.CLOT_HEADER_BYTES, img.length - HostCoreRuntime.CLOT_HEADER_BYTES);
        System.arraycopy(h.digest(), 0, img, 32, 32);
        return img;
    }

    private static byte[] buildCompactMrcpInvalidSecondRecipe(long firstIdHash, long itemHash) {
        // 64 hdr + 2*56 rec + 8 slot + 16 atom + 16 out + 0 shaped + 4 okOff + 4 ikOff = 224 bytes
        int total = 224;
        byte[] buf = new byte[total];
        ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0, 0x3243524D);
        bb.putInt(4, 2);
        bb.putInt(8, 2); // rn = 2
        bb.putInt(12, 1); // sln = 1
        bb.putInt(16, 1); // an = 1
        bb.putInt(20, 1); // on = 1
        bb.putInt(24, 0); // shn = 0
        bb.putInt(56, 64); // recipesOff
        bb.putInt(60, total); // payloadOff
        int r0 = 64;
        bb.putLong(r0, firstIdHash);
        bb.putLong(r0 + 8, Xxh64.hash("minecraft:crafting_shapeless"));
        bb.putInt(r0 + 16, 0);
        bb.putInt(r0 + 20, 0);
        bb.putInt(r0 + 24, 0xFFFFFFFF);
        buf[r0 + 48] = 1;
        buf[r0 + 49] = 1;
        buf[r0 + 50] = 1;
        int r1 = 64 + 56;
        bb.putLong(r1, Xxh64.hash("bad:second"));
        bb.putLong(r1 + 8, Xxh64.hash("minecraft:crafting_shapeless"));
        bb.putInt(r1 + 16, 99); // OOB inOff triggers IllegalArgumentException on 2nd recipe
        bb.putInt(r1 + 20, 0);
        bb.putInt(r1 + 24, 0xFFFFFFFF);
        buf[r1 + 48] = 1;
        buf[r1 + 49] = 1;
        buf[r1 + 50] = 1;
        int so = 64 + 112;
        bb.putInt(so, 0);
        bb.putShort(so + 4, (short) 1);
        buf[so + 6] = 0;
        int ao = so + 8;
        bb.putLong(ao, itemHash);
        buf[ao + 8] = 0;
        bb.putInt(ao + 12, 3);
        int oo = ao + 16;
        bb.putLong(oo, itemHash);
        bb.putInt(oo + 8, 1);
        return buf;
    }

    private static byte[] encodeStageFbos(int[] fbos) {
        byte[] raw = new byte[HostAbi.SHADER_STAGE_FBOS_BYTES];
        for (int i = 0; i < HostAbi.SHADER_STAGE_FBOS_COUNT; i++) {
            Xxh64.putLe32(raw, i * 4, (fbos != null && i < fbos.length) ? fbos[i] : 0);
        }
        return raw;
    }

    private static byte[] buildMcntWithEffects(String[] ids, long[] hashes) {
        ByteArrayOutputStream pool = new ByteArrayOutputStream();
        int[] offs = new int[ids.length];
        int[] lens = new int[ids.length];
        for (int i = 0; i < ids.length; i++) {
            byte[] b = ids[i].getBytes(StandardCharsets.UTF_8);
            offs[i] = pool.size();
            lens[i] = b.length;
            pool.write(b, 0, b.length);
        }
        byte[] poolBytes = pool.toByteArray();
        int poolOff = McntDefs.MCNT_HEADER_AND_DIR_BYTES;
        int effOff = poolOff + poolBytes.length;
        int total = effOff + ids.length * McntDefs.STRIDE_EFFECT;
        byte[] raw = new byte[total];
        Xxh64.putLe32(raw, 0, McntDefs.MCNT_MAGIC);
        Xxh64.putLe32(raw, 4, McntDefs.MCNT_VERSION);
        Xxh64.putLe32(raw, 12, McntDefs.MCNT_TABLE_COUNT);
        HostCoreRuntime.putLe64(raw, 16, total);
        Xxh64.putLe32(raw, 24, poolOff);
        Xxh64.putLe32(raw, 28, poolBytes.length);
        int dirBase = McntDefs.MCNT_HEADER_BYTES
            + McntDefs.TBL_EFFECT * McntDefs.MCNT_DIR_ENTRY_BYTES;
        Xxh64.putLe32(raw, dirBase, effOff);
        Xxh64.putLe32(raw, dirBase + 4, ids.length);
        Xxh64.putLe32(raw, dirBase + 8, McntDefs.STRIDE_EFFECT);
        System.arraycopy(poolBytes, 0, raw, poolOff, poolBytes.length);
        for (int i = 0; i < ids.length; i++) {
            int at = effOff + i * McntDefs.STRIDE_EFFECT;
            HostCoreRuntime.putLe64(raw, at, hashes[i]);
            Xxh64.putLe32(raw, at + 8, offs[i]);
            Xxh64.putLe32(raw, at + 12, lens[i]);
            Xxh64.putLe32(raw, at + 16, 0xFF3366FF);
            raw[at + 20] = 0;
            raw[at + 21] = 0;
            Xxh64.putLe32(raw, at + 24, 20);
        }
        return raw;
    }

    public static final class FakeLevelRenderer21 {
        public int rebuilds;
        public boolean shouldThrow;

        public void f() {
            if (shouldThrow) {
                throw new IllegalStateException("boom");
            }
            rebuilds++;
        }
    }

    public static final class FakeMc21 {
        public Object r;
        public final FakeLevelRenderer21 f = new FakeLevelRenderer21();
    }

    public static final class FakeRenderGlobal17 {
        public int rebuilds;

        public void a() {
            rebuilds++;
        }
    }

    public static final class FakeMc17 {
        public Object f;
        public final FakeRenderGlobal17 g = new FakeRenderGlobal17();
    }

    private static void testTrackV4TerrainHelpersAndFogEncoding(Path tmp) throws Exception {
        checkEq(0x1F3L, HostAbi.HF_TERRAIN_REQ_PASS_MASK, "HF_TERRAIN_REQ_PASS_MASK == 0x1F3");
        checkEq(0xCE0L, HostAbi.HF_UBO + HostCoreRuntime.UBO_EXTRA_TERRAIN_FOG_COLOR, "fog color at 0xCE0");
        checkEq(0xCF0L, HostAbi.HF_UBO + HostCoreRuntime.UBO_EXTRA_TERRAIN_FOG_RANGE, "fog range at 0xCF0");
        MockBackend b = new MockBackend();
        b.hooksMask = 0L;
        HostCoreRuntime rt = new HostCoreRuntime(b, tmp.resolve("v4-rt"), HostAbi.MC_1_21_1, true, false, false);
        try {
            rt.init(1L);
            check(!rt.isTerrainDrawActive(), "isTerrainDrawActive false when bit 41 clear");
            check(!rt.isTerrainIngestActive(), "isTerrainIngestActive false when hooks and caps clear");
            rt.hostFrame().putInt(HostCoreRuntime.HF_ACTIVE_CAPS_MASK, (int) HostAbi.CAP_WORLD_READ);
            rt.syncHooksMask();
            check(rt.isTerrainIngestActive(), "isTerrainIngestActive true when CAP_WORLD_READ set");
            check(!rt.isTerrainDrawActive(), "isTerrainDrawActive stays false with only CAP_WORLD_READ");
            check(rt.isEntityMirrorActive(), "isEntityMirrorActive true when CAP_WORLD_READ set");
            rt.hostFrame().putInt(HostCoreRuntime.HF_ACTIVE_CAPS_MASK, (int) HostAbi.CAP_WORLD_WRITE);
            rt.syncHooksMask();
            check(!rt.isTerrainIngestActive(), "isTerrainIngestActive false with only CAP_WORLD_WRITE");
            check(rt.isEntityMirrorActive(), "isEntityMirrorActive true when CAP_WORLD_WRITE set");
            rt.hostFrame().putInt(HostCoreRuntime.HF_ACTIVE_CAPS_MASK, 0);
            long perfOnly = HostAbi.HOOK_TERRAIN_REBUILD | HostAbi.HOOK_TERRAIN_DRAW
                | HostAbi.HOOK_ENTITY_CULL | HostAbi.HOOK_HUD_CACHE | HostAbi.HOOK_STATE_DEDUP;
            rt.hostFrame().putLong(HostAbi.HF_ACTIVE_HOOKS_MASK, perfOnly);
            rt.syncHooksMask();
            check(!rt.isTerrainIngestActive(), "isTerrainIngestActive false for perf hooks without CAP_WORLD_READ");
            check(!rt.isEntityMirrorActive(), "isEntityMirrorActive false for perf hooks without world caps");
            check(!rt.isRenderFrameActive(), "isRenderFrameActive false for tick-dispatched perf hooks 40..44");
            rt.hostFrame().putLong(HostAbi.HF_ACTIVE_HOOKS_MASK, HostAbi.HOOK_TERRAIN_DRAW);
            rt.syncHooksMask();
            check(rt.isTerrainDrawActive(), "isTerrainDrawActive true when bit 41 set");

            OffHeapRegion hf = rt.hostFrame();
            hf.putInt(HostAbi.HF_TERRAIN_DRAW_PASS_MASK, 0);
            check(!HostCoreRuntime.didTerrainPassDraw(hf, HostAbi.OUT_CANCEL_EVENT, HostAbi.TERRAIN_PASS_BIT_SOLID),
                "didTerrainPassDraw fails open when draw mask is 0");
            hf.putInt(HostAbi.HF_TERRAIN_DRAW_PASS_MASK, HostAbi.TERRAIN_PASS_BIT_SOLID);
            check(!HostCoreRuntime.didTerrainPassDraw(hf, 0, HostAbi.TERRAIN_PASS_BIT_SOLID),
                "didTerrainPassDraw fails open without OUT_CANCEL_EVENT");
            check(HostCoreRuntime.didTerrainPassDraw(hf, HostAbi.OUT_CANCEL_EVENT, HostAbi.TERRAIN_PASS_BIT_SOLID),
                "didTerrainPassDraw true on matching bit + OUT_CANCEL_EVENT");
            check(!HostCoreRuntime.didTerrainPassDraw(hf, HostAbi.OUT_CANCEL_EVENT, HostAbi.TERRAIN_PASS_BIT_TRANSLUCENT),
                "didTerrainPassDraw false when requested layer bit is absent");
            check(HostCoreRuntime.didTerrainPassDraw(hf, HostAbi.OUT_CANCEL_EVENT,
                HostAbi.TERRAIN_PASS_BIT_SOLID | HostAbi.TERRAIN_PASS_BIT_CUTOUT_MIPPED | HostAbi.TERRAIN_PASS_BIT_CUTOUT),
                "didTerrainPassDraw true for 26.1.2 OPAQUE group when Solid drew");
            check(!HostCoreRuntime.didTerrainPassDraw(hf, HostAbi.OUT_CANCEL_EVENT, 0),
                "didTerrainPassDraw false for passBit 0");
            check(!HostCoreRuntime.didTerrainPassDraw(null, HostAbi.OUT_CANCEL_EVENT, HostAbi.TERRAIN_PASS_BIT_SOLID),
                "didTerrainPassDraw false for null frame");

            HostCoreRuntime.writeTerrainFogParams(hf, -0.5f, 0.25f, 1.8f, 0.9f, 16.0f, 192.0f,
                HostCoreRuntime.TERRAIN_FOG_SHAPE_CYLINDRICAL, true);
            checkEq(0.0f, hf.getFloat(0xCE0L), "fog r clamped to 0");
            checkEq(0.25f, hf.getFloat(0xCE4L), "fog g written");
            checkEq(1.0f, hf.getFloat(0xCE8L), "fog b clamped to 1");
            checkEq(0.9f, hf.getFloat(0xCECL), "fog a written");
            checkEq(16.0f, hf.getFloat(0xCF0L), "fog start written");
            checkEq(192.0f, hf.getFloat(0xCF4L), "fog end written");
            checkEq(HostCoreRuntime.TERRAIN_FOG_SHAPE_CYLINDRICAL, hf.getInt(0xCF8L), "fog shape cylindrical");
            checkEq(1, hf.getInt(0xCFCL), "fog valid = 1");

            HostCoreRuntime.writeTerrainFogParams(hf, 0.1f, 0.2f, 0.3f, 1.0f, -8.0f, 64.0f, 99, true);
            checkEq(HostCoreRuntime.TERRAIN_FOG_SHAPE_SPHERICAL, hf.getInt(0xCF8L), "unknown fog shape normalizes spherical");
            checkEq(1, hf.getInt(0xCFCL), "fog valid = 1 for spherical");

            HostCoreRuntime.writeTerrainFogParams(hf, Float.NaN, 0.2f, 0.3f, 1.0f, 1.0f, 10.0f,
                HostCoreRuntime.TERRAIN_FOG_SHAPE_CYLINDRICAL, true);
            checkEq(0, hf.getInt(0xCFCL), "NaN fog clears valid = 0");
            checkEq(0.0f, hf.getFloat(0xCE4L), "NaN fog clears color");
            HostCoreRuntime.writeTerrainFogParams(hf, 0.1f, 0.2f, 0.3f, 1.0f, 1.0f, 10.0f,
                HostCoreRuntime.TERRAIN_FOG_SHAPE_CYLINDRICAL, false);
            checkEq(0, hf.getInt(0xCFCL), "valid=false clears valid = 0");
            HostCoreRuntime.writeTerrainFogParams(null, 0.1f, 0.2f, 0.3f, 1.0f, 1.0f, 10.0f, 0, true);
        } finally {
            rt.shutdown();
        }
    }

    private static void testIssues20And21S2cPollVanillaEffectsAndWarnOnce(Path tmp) throws Exception {
        MockBackend b = new MockBackend();
        b.hooksMask = HostAbi.HOOK_NET_S2C;
        HostCoreRuntime rt = new HostCoreRuntime(b, tmp.resolve("i2021-sp"), HostAbi.MC_1_21_1, true, false, false);
        try {
            rt.init(0L);
            OffHeapRegion arena = rt.packetArena();
            check(arena != null, "i20: packetArena allocated");
            checkEq(0, countHook(b, HostAbi.HOOK_NET_S2C), "i20: no dispatch when S2C ring empty");
            rt.onClientTick(null, HostAbi.MC_1_21_1);
            checkEq(0, countHook(b, HostAbi.HOOK_NET_S2C), "i20: client tick idle on empty S2C ring");

            // Push packet 1 directly to PACKET_S2C_OFF without setting pendingS2cNotify.
            long ch = Xxh64.hash("demo:sp_raw");
            long base0 = HostAbi.PACKET_S2C_OFF + HostAbi.RING_DATA_OFF;
            arena.putLong(base0, ch);
            arena.putInt(base0 + 8L, 0);
            arena.putInt(base0 + 12L, 3);
            arena.putBytes(base0 + HostAbi.PACKET_HEADER_BYTES, new byte[] { 1, 2, 3 }, 0, 3);
            long step = HostAbi.PACKET_HEADER_BYTES + 8L;
            arena.storeLongRelease(HostAbi.PACKET_S2C_OFF + HostAbi.RING_WRITE_OFF, step);

            rt.onClientTick(null, HostAbi.MC_1_21_1);
            checkEq(1, countHook(b, HostAbi.HOOK_NET_S2C), "i20: raw S2C write triggers HOOK_NET_S2C on client tick");
            rt.onFrameBegin();
            rt.onClientTick(null, HostAbi.MC_1_21_1);
            checkEq(1, countHook(b, HostAbi.HOOK_NET_S2C), "i20: unread S2C packet does not spin HOOK_NET_S2C");

            // Push packet 2 directly to PACKET_S2C_OFF; fires again on next frame.
            long base1 = base0 + step;
            arena.putLong(base1, ch);
            arena.putInt(base1 + 8L, 0);
            arena.putInt(base1 + 12L, 2);
            arena.putBytes(base1 + HostAbi.PACKET_HEADER_BYTES, new byte[] { 4, 5 }, 0, 2);
            arena.storeLongRelease(HostAbi.PACKET_S2C_OFF + HostAbi.RING_WRITE_OFF, step * 2L);
            rt.onFrameBegin();
            checkEq(2, countHook(b, HostAbi.HOOK_NET_S2C), "i20: second raw S2C write triggers HOOK_NET_S2C again");

            check(rt.popNetS2c("demo:sp_raw") != null, "i20: pop packet 1");
            check(rt.popNetS2c("demo:sp_raw") != null, "i20: pop packet 2");
            rt.onClientTick(null, HostAbi.MC_1_21_1);
            checkEq(2, countHook(b, HostAbi.HOOK_NET_S2C), "i20: drained S2C ring does not fire");

            // Unhandled server and client opcodes warn once per opcode (suppressed == 0, not repeated).
            rt.setServerCommandListener(null);
            rt.setClientCommandListener(null);
            byte[] chat = HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_CHAT, 0, new byte[] { 'h', 'i' }, 0, 2);
            byte[] exec = HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_EXEC, 0, new byte[] { 'o', 'k' }, 0, 2);
            rt.rings().serverCmd.tryPush(chat, 0, chat.length);
            rt.rings().serverCmd.tryPush(chat, 0, chat.length);
            rt.rings().serverCmd.tryPush(exec, 0, exec.length);
            rt.drainServerCommands();
            rt.rings().clientCmd.tryPush(chat, 0, chat.length);
            rt.rings().clientCmd.tryPush(chat, 0, chat.length);
            rt.drainClientCommands();

            int srvChatWarn = 0;
            int srvExecWarn = 0;
            int cliChatWarn = 0;
            for (HostDiagRing.Entry e : rt.diagnostics().snapshot()) {
                if ("CMD_SERVER_UNHANDLED".equals(e.code())) {
                    check(e.severity() == HostDiagRing.Severity.WARN, "i21: CMD_SERVER_UNHANDLED severity WARN");
                    checkEq(0L, e.suppressed(), "i21: CMD_SERVER_UNHANDLED logged once per opcode without repeat");
                    if (e.message().contains("opcode=" + HostAbi.CMD_CHAT)) {
                        check(e.message().contains("CMD_CHAT"), "i152: server unhandled includes CMD_CHAT name");
                        srvChatWarn++;
                    } else if (e.message().contains("opcode=" + HostAbi.CMD_EXEC)) {
                        check(e.message().contains("CMD_EXEC"), "i152: server unhandled includes CMD_EXEC name");
                        srvExecWarn++;
                    }
                } else if ("CMD_CLIENT_UNHANDLED".equals(e.code())) {
                    check(e.severity() == HostDiagRing.Severity.WARN, "i21: CMD_CLIENT_UNHANDLED severity WARN");
                    checkEq(0L, e.suppressed(), "i21: CMD_CLIENT_UNHANDLED logged once per opcode without repeat");
                    if (e.message().contains("opcode=" + HostAbi.CMD_CHAT)) {
                        check(e.message().contains("CMD_CHAT"), "i152: client unhandled includes CMD_CHAT name");
                        cliChatWarn++;
                    }
                }
            }
            checkEq(1, srvChatWarn, "i21: server CMD_CHAT unhandled warned once");
            checkEq(1, srvExecWarn, "i21: server CMD_EXEC unhandled warned once");
            checkEq(1, cliChatWarn, "i21: client CMD_CHAT unhandled warned once");

            // Client-only CMD_SYNTH_KEY is rejected on serverCmd with CMD_WRONG_DOMAIN and forwarded on clientCmd.
            final int[] srvSynthKeySeen = { 0 };
            final int[] cliSynthKeySeen = { 0 };
            rt.setServerCommandListener(new HostCoreRuntime.ServerCommandListener() {
                @Override
                public boolean onServerCommand(int op, int fl, byte[] p, int off, int len) {
                    if (op == HostAbi.CMD_SYNTH_KEY) {
                        srvSynthKeySeen[0]++;
                    }
                    return true;
                }
            });
            rt.setClientCommandListener((op, fl, p, off, len) -> {
                if (op == HostAbi.CMD_SYNTH_KEY && len == HostAbi.CMD_SYNTH_KEY_BYTES) {
                    cliSynthKeySeen[0]++;
                    return true;
                }
                return false;
            });
            byte[] skPayload = new byte[HostAbi.CMD_SYNTH_KEY_BYTES];
            skPayload[0] = 69; // 'E'
            skPayload[4] = (byte) HostAbi.SYNTH_KEY_ACTION_DOWN;
            byte[] skRec = HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_SYNTH_KEY, 0, skPayload, 0, skPayload.length);
            check(rt.rings().serverCmd.tryPush(skRec, 0, skRec.length), "push CMD_SYNTH_KEY to serverCmd");
            rt.drainServerCommands();
            checkEq(0, srvSynthKeySeen[0], "CMD_SYNTH_KEY never forwarded to server listener");
            boolean sawWrongDomain = false;
            for (HostDiagRing.Entry e : rt.diagnostics().snapshot()) {
                if ("CMD_WRONG_DOMAIN".equals(e.code()) && e.message().contains("CMD_SYNTH_KEY")) {
                    sawWrongDomain = true;
                }
            }
            check(sawWrongDomain, "CMD_SYNTH_KEY on serverCmd logs CMD_WRONG_DOMAIN");
            check(rt.rings().clientCmd.tryPush(skRec, 0, skRec.length), "push CMD_SYNTH_KEY to clientCmd");
            rt.drainClientCommands();
            checkEq(1, cliSynthKeySeen[0], "CMD_SYNTH_KEY forwarded to client listener");

            // Server-only CMD_ENTITY_SYNC is rejected on clientCmd with CMD_WRONG_DOMAIN.
            final int[] cliEntitySyncSeen = { 0 };
            rt.setClientCommandListener((op, fl, p, off, len) -> {
                if (op == HostAbi.CMD_ENTITY_SYNC) {
                    cliEntitySyncSeen[0]++;
                    return true;
                }
                return false;
            });
            byte[] esPayload = new byte[28];
            esPayload[4] = 0x00;
            esPayload[5] = 0x08; // SYNC_ENTITY_VELOCITY
            byte[] esRec = HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_ENTITY_SYNC, 0, esPayload, 0, esPayload.length);
            check(rt.rings().clientCmd.tryPush(esRec, 0, esRec.length), "push CMD_ENTITY_SYNC to clientCmd");
            rt.drainClientCommands();
            checkEq(0, cliEntitySyncSeen[0], "CMD_ENTITY_SYNC never forwarded to client listener");
            boolean sawEsWrongDomain = false;
            for (HostDiagRing.Entry e : rt.diagnostics().snapshot()) {
                if ("CMD_WRONG_DOMAIN".equals(e.code()) && e.message().contains("opcode=" + HostAbi.CMD_ENTITY_SYNC)) {
                    sawEsWrongDomain = true;
                }
            }
            check(sawEsWrongDomain, "CMD_ENTITY_SYNC on clientCmd logs CMD_WRONG_DOMAIN");
        } finally {
            rt.shutdown();
        }
    }

    private static void testIssues151And152BlockStateResolverAndCommandNames() {
        // Every known opcode in 1..CMD_SYNTH_KEY and CMD_WRAP maps to a distinct CMD_* name.
        for (int op = HostAbi.CMD_SET_BLOCK; op <= HostAbi.CMD_SYNTH_KEY; op++) {
            String name = HostCoreRuntime.commandName(op);
            check(name.startsWith("CMD_") && !"CMD_UNKNOWN".equals(name), "i152: commandName(" + op + ")=" + name);
        }
        check("CMD_BLOCK_BATCH".equals(HostCoreRuntime.commandName(HostAbi.CMD_BLOCK_BATCH)), "i152: CMD_BLOCK_BATCH");
        check("CMD_DROP_ITEMS".equals(HostCoreRuntime.commandName(HostAbi.CMD_DROP_ITEMS)), "i152: CMD_DROP_ITEMS");
        check("CMD_DROP_ITEM".equals(HostCoreRuntime.commandName(HostAbi.CMD_DROP_ITEM)), "i152: CMD_DROP_ITEM");
        check("CMD_STORAGE_TRANSFER".equals(HostCoreRuntime.commandName(HostAbi.CMD_STORAGE_TRANSFER)), "i152: CMD_STORAGE_TRANSFER");
        check("CMD_SOUND".equals(HostCoreRuntime.commandName(HostAbi.CMD_SOUND)), "i152: CMD_SOUND");
        check("CMD_PARTICLE_BATCH".equals(HostCoreRuntime.commandName(HostAbi.CMD_PARTICLE_BATCH)), "i152: CMD_PARTICLE_BATCH");
        check("CMD_CLIPBOARD".equals(HostCoreRuntime.commandName(HostAbi.CMD_CLIPBOARD)), "i152: CMD_CLIPBOARD");
        check("CMD_ACT".equals(HostCoreRuntime.commandName(HostAbi.CMD_ACT)), "i152: CMD_ACT");
        check(HostAbi.CMD_ACT == 41 && HostAbi.CMD_ACT_BYTES == 96, "CMD_ACT opcode and size");
        check(HostAbi.cmdMinPayloadBytes(HostAbi.CMD_ACT) == HostAbi.CMD_ACT_BYTES, "CMD_ACT min payload bytes");
        check((HostAbi.CMD_WIRED_MASK & (1L << HostAbi.CMD_ACT)) != 0L, "CMD_ACT is wired");
        check((HostAbi.CMD_DOMAIN_SERVER_MASK & (1L << HostAbi.CMD_ACT)) != 0L, "CMD_ACT is server domain");
        check((HostAbi.CMD_DOMAIN_CLIENT_MASK & (1L << HostAbi.CMD_ACT)) == 0L, "CMD_ACT is not client domain");
        check("CMD_SYNTH_KEY".equals(HostCoreRuntime.commandName(HostAbi.CMD_SYNTH_KEY)), "CMD_SYNTH_KEY name");
        check(HostAbi.CMD_SYNTH_KEY == 42 && HostAbi.CMD_SYNTH_KEY_BYTES == 16, "CMD_SYNTH_KEY opcode and size");
        check(HostAbi.isCmdWired(HostAbi.CMD_SYNTH_KEY), "CMD_SYNTH_KEY marked Wired");
        check(HostAbi.isCmdWired(HostAbi.CMD_SYNTH_MOUSE), "CMD_SYNTH_MOUSE marked Wired");
        check(HostAbi.isCmdWired(HostAbi.CMD_SELECT_HOTBAR), "CMD_SELECT_HOTBAR marked Wired");
        checkEq(16, HostAbi.cmdMinPayloadBytes(HostAbi.CMD_SYNTH_KEY), "CMD_SYNTH_KEY min payload 16 B");
        check("CMD_WRAP".equals(HostCoreRuntime.commandName(HostAbi.CMD_WRAP)), "i152: CMD_WRAP");
        check("CMD_UNKNOWN".equals(HostCoreRuntime.commandName(0)), "i152: opcode 0 unknown");
        check("CMD_UNKNOWN".equals(HostCoreRuntime.commandName(999)), "i152: opcode 999 unknown");

        // Block state resolver: valid vanilla (including 0 = air) and valid mod-tagged IDs succeed;
        // negative, out-of-range, unmapped-hole, and unregistered mod defIdx fail loud with null.
        String[] vanilla = new String[] { "minecraft:air", "minecraft:stone", null, "minecraft:dirt" };
        Map<Integer, String> modBlocks = new LinkedHashMap<Integer, String>();
        modBlocks.put(0, "demo:machine");
        modBlocks.put(7, "demo:cable");
        HostDiagRing diag = new HostDiagRing(64, 0L);

        check("minecraft:air".equals(HostCoreRuntime.resolveBlockState(
            0, modBlocks::get, vanilla.length, i -> vanilla[i], diag, "test")), "i151: stateId 0 resolves to air");
        check("minecraft:stone".equals(HostCoreRuntime.resolveBlockState(
            1, modBlocks::get, vanilla.length, i -> vanilla[i], diag, "test")), "i151: stateId 1 resolves to stone");
        check("demo:machine".equals(HostCoreRuntime.resolveBlockState(
            HostCoreRuntime.MOD_BLOCK_STATE_BIT | 0, modBlocks::get, vanilla.length, i -> vanilla[i], diag, "test")),
            "i151: mod_block_state(0) resolves to demo:machine");
        check("demo:cable".equals(HostCoreRuntime.resolveBlockState(
            HostCoreRuntime.MOD_BLOCK_STATE_BIT | 7, modBlocks::get, vanilla.length, i -> vanilla[i], diag, "test")),
            "i151: mod_block_state(7) resolves to demo:cable");
        checkEq(0, diag.size(), "i151: valid lookups emit no diagnostics");

        int[] invalid = new int[] {
            -1,
            Integer.MIN_VALUE,
            0xC000_0000, // bit 31 + MOD_BLOCK_STATE_BIT must NOT decode as defIdx 0
            HostCoreRuntime.MOD_BLOCK_STATE_BIT | 1, // unregistered mod defIdx
            HostCoreRuntime.MOD_BLOCK_STATE_BIT | HostCoreRuntime.MOD_BLOCK_STATE_MASK,
            2, // null hole inside registry bounds
            vanilla.length, // exact upper bound
            0x3FFF_FFFF, // max untagged
        };
        for (int bad : invalid) {
            String got = HostCoreRuntime.resolveBlockState(
                bad, modBlocks::get, vanilla.length, i -> vanilla[i], diag, "CMD_SET_BLOCK");
            check(got == null, "i151: invalid stateId=0x" + Integer.toHexString(bad) + " must return null, got " + got);
        }
        int errCount = 0;
        for (HostDiagRing.Entry e : diag.snapshot()) {
            if ("CMD_BLOCK_STATE_UNKNOWN".equals(e.code()) && e.severity() == HostDiagRing.Severity.ERROR) {
                errCount++;
            }
        }
        checkEq(invalid.length, errCount, "i151: every invalid stateId logs CMD_BLOCK_STATE_UNKNOWN ERROR");

        // foldResourceId28 stays in 1..0x0FFFFFFF and never returns 0.
        checkEq(1, HostCoreRuntime.foldResourceId28(0L), "i152: foldResourceId28(0) == 1");
        checkEq(1, HostCoreRuntime.foldResourceId28(0x0000_0000_1000_0001L), "i152: cancelling fold == 1");
        int folded = HostCoreRuntime.foldResourceId28(Xxh64.hash("minecraft:iron_ingot"));
        check(folded > 0 && (folded & ~0x0FFF_FFFF) == 0, "i152: folded iron_ingot fits non-zero 28 bits");
    }

    private static void testIssue266PortMirrorGatingBackpressureAndSyncTracker(Path tmp) throws Exception {
        // 1. Capability gating on both client and dedicated server.
        for (boolean dedicated : new boolean[] { false, true }) {
            MockBackend b = new MockBackend();
            b.hooksMask = 0L;
            HostCoreRuntime rt = new HostCoreRuntime(
                b, tmp.resolve(dedicated ? "i266-srv" : "i266-cli"), HostAbi.MC_26_4_1, true, false, dedicated
            );
            try {
                rt.init(1L);
                check(!rt.isPortMirrorActive(), "i266: port mirror inactive by default (ded=" + dedicated + ")");
                check(rt.portMirrorRingIfAllocated() == null, "i266: ring not allocated while inactive");
                rt.hostFrame().putInt(HostCoreRuntime.HF_ACTIVE_CAPS_MASK, (int) HostAbi.CAP_HUD);
                rt.syncHooksMask();
                check(!rt.isPortMirrorActive(), "i266: CAP_HUD alone does not activate port mirror");
                rt.hostFrame().putInt(HostCoreRuntime.HF_ACTIVE_CAPS_MASK, (int) HostAbi.CAP_WORLD_READ);
                rt.syncHooksMask();
                check(rt.isPortMirrorActive(), "i266: CAP_WORLD_READ activates port mirror");
                rt.hostFrame().putInt(HostCoreRuntime.HF_ACTIVE_CAPS_MASK, (int) HostAbi.CAP_WORLD_WRITE);
                rt.syncHooksMask();
                check(rt.isPortMirrorActive(), "i266: CAP_WORLD_WRITE alone activates port mirror");
                rt.hostFrame().putInt(
                    HostCoreRuntime.HF_ACTIVE_CAPS_MASK,
                    (int) (HostAbi.CAP_WORLD_READ | HostAbi.CAP_WORLD_WRITE)
                );
                rt.syncHooksMask();
                check(rt.isPortMirrorActive(), "i266: CAP_WORLD_READ|WRITE activates port mirror");

                if (!dedicated) {
                    // 2. Publish 27-slot FACE_NONE chest at (0, 5, 120, 3) with 5 diamonds and verify ring framing.
                    long diamondHash = Xxh64.hash("minecraft:diamond");
                    checkEq(0x7D7F_43B6_93A7_FBA7L, diamondHash, "i266: xxh64(minecraft:diamond) matches Blood");
                    PortMirrorContainer.Slot[] chest = new PortMirrorContainer.Slot[27];
                    for (int i = 0; i < 27; i++) {
                        chest[i] = PortMirrorContainer.Slot.item(i, PortMirrorContainer.PORT_DIR_BOTH, 0L, 0L, 64L, 0);
                    }
                    chest[0] = PortMirrorContainer.Slot.item(0, PortMirrorContainer.PORT_DIR_BOTH, diamondHash, 5L, 64L, 0);
                    long pos64 = WorldEventGate.packBlockPos(5, 120, 3);
                    check(rt.tryPublishPortMirrorSync(
                        0, PortMirrorContainer.FACE_NONE, PortMirrorContainer.PORT_KIND_ITEM, pos64, 1L, 0, chest
                    ), "i266: tryPublishPortMirrorSync succeeds");
                    String cfg = b.configs.get(HostCoreRuntime.CFG_PORT_MIRROR_RING);
                    check(cfg != null && cfg.contains(":"), "i266: CFG_PORT_MIRROR_RING published");
                    DualSpscRing ring = rt.portMirrorSpscRing();
                    check(ring != null, "i266: ring allocated");
                    byte[] popped = new byte[1200];
                    int n = ring.tryPop(popped);
                    checkEq(24 + 27 * 40, n, "i266: 27-slot snapshot byte length");
                    ByteBuffer bb = ByteBuffer.wrap(popped, 0, n).order(ByteOrder.LITTLE_ENDIAN);
                    checkEq(0, bb.getInt(0), "i266: dim=0");
                    checkEq(PortMirrorContainer.FACE_NONE, popped[4] & 0xFF, "i266: face=FACE_NONE");
                    checkEq(27, bb.getShort(6) & 0xFFFF, "i266: slot_count=27");
                    checkEq(pos64, bb.getLong(8), "i266: pos64");
                    PortMirrorContainer.Slot s0 = PortMirrorContainer.Slot.decodeLe(popped, 24);
                    checkEq(diamondHash, s0.resourceHash, "i266: slot 0 diamond hash");
                    checkEq(5L, s0.amount, "i266: slot 0 count=5");
                    checkEq(64L, s0.capacity, "i266: slot 0 cap=64");

                    // 3. Backpressure: tryPublishPortMirrorSync returns false without dropping or warning.
                    int pushed = 0;
                    while (rt.tryPublishPortMirrorSync(
                        0, PortMirrorContainer.FACE_NONE, PortMirrorContainer.PORT_KIND_ITEM, pos64, pushed + 2L, 0, chest
                    )) {
                        pushed++;
                    }
                    check(pushed > 200 && pushed < 260, "i266: filled 256 KiB ring cleanly (pushed=" + pushed + ")");
                    checkEq(0L, ring.dropped(), "i266: tryPublishPortMirrorSync does not increment dropped");
                    int fullWarns = 0;
                    for (HostDiagRing.Entry e : rt.diagnostics().snapshot()) {
                        if ("PORT_MIRROR_RING_FULL".equals(e.code())) {
                            fullWarns++;
                        }
                    }
                    checkEq(0, fullWarns, "i266: tryPublishPortMirrorSync does not emit PORT_MIRROR_RING_FULL");

                    // publishPortMirrorSync still warns when full.
                    check(!rt.publishPortMirrorSync(
                        0, PortMirrorContainer.FACE_NONE, PortMirrorContainer.PORT_KIND_ITEM, pos64, 999L, 0, chest
                    ), "i266: publishPortMirrorSync returns false when full");
                    for (HostDiagRing.Entry e : rt.diagnostics().snapshot()) {
                        if ("PORT_MIRROR_RING_FULL".equals(e.code())) {
                            fullWarns++;
                        }
                    }
                    checkEq(1, fullWarns, "i266: publishPortMirrorSync warns once when full");

                    // onBeforeWorldLoad and onServerStop clear unread snapshots.
                    rt.onBeforeWorldLoad();
                    check(ring.isEmpty(), "i266: onBeforeWorldLoad clears portMirrorRing");
                    check(rt.tryPublishPortMirrorSync(
                        0, PortMirrorContainer.FACE_NONE, PortMirrorContainer.PORT_KIND_ITEM, pos64, 1000L,
                        HostCoreRuntime.PORT_SYNC_FLAG_REMOVE, null
                    ), "i266: removal snapshot pushed");
                    check(!ring.isEmpty(), "i266: ring non-empty before onServerStop");
                    rt.onServerStop();
                    check(ring.isEmpty(), "i266: onServerStop clears portMirrorRing");
                }
            } finally {
                rt.shutdown();
            }
        }

        // 4. PortMirrorContainer.SyncTracker lifecycle, late-mount scan, chunk unload, and backpressure.
        checkEq(PortMirrorContainer.FACE_MASK_NONE, PortMirrorContainer.faceBit(PortMirrorContainer.FACE_NONE), "i266: faceBit NONE");
        checkEq(1 << 1, PortMirrorContainer.faceBit(PortMirrorContainer.FACE_UP), "i266: faceBit UP");
        checkEq(0, PortMirrorContainer.faceBit(6), "i266: faceBit invalid 6");
        checkEq(PortMirrorContainer.FACE_NONE, PortMirrorContainer.faceFromBitIndex(6), "i266: faceFromBitIndex 6");

        PortMirrorContainer.SyncTracker tr = new PortMirrorContainer.SyncTracker();
        long pA = WorldEventGate.packBlockPos(5, 120, 3);    // chunk (0, 0)
        long pB = WorldEventGate.packBlockPos(20, 64, -4);   // chunk (1, -1)
        tr.onChunkLoaded(0, 0, 0);
        tr.onChunkLoaded(0, 1, -1);
        check(tr.isChunkLoaded(0, 0, 0) && tr.loadedChunkCount() == 2, "i266: tracks loaded chunks while inactive");
        check(!tr.updateActive(false), "i266: inactive stays no-scan");
        check(tr.updateActive(true), "i266: false->true requests one-time scan");
        check(!tr.updateActive(true), "i266: subsequent active ticks do not rescan");
        checkEq(2, tr.snapshotLoadedChunks().size(), "i266: snapshotLoadedChunks includes pre-loaded chunks");

        // Dirty dedup, publish, same-tick remove+replace, and requeue backpressure.
        check(tr.markDirty(0, pA) && tr.markDirty(0, pA), "i266: markDirty deduplicates");
        checkEq(1, tr.dirtyCount(), "i266: dirtyCount=1");
        PortMirrorContainer.SyncTracker.BlockKey kA = tr.pollDirty();
        check(kA != null && kA.pos64() == pA && !tr.hasPending(), "i266: pollDirty returns pA");
        tr.requeueDirty(kA);
        checkEq(1, tr.dirtyCount(), "i266: requeueDirty restores pA");
        check(tr.pollDirty() != null, "i266: pollDirty again");
        tr.setPublishedMask(0, pA, PortMirrorContainer.FACE_MASK_NONE);
        tr.setPublishedMask(0, pB, PortMirrorContainer.FACE_MASK_SIDED);
        check(tr.isPublished(0, pA) && tr.publishedCount() == 2, "i266: both published");

        tr.markRemoved(0, pA);
        checkEq(1, tr.pendingRemovalCount(), "i266: markRemoved queues published pA");
        tr.markDirty(0, pA);
        checkEq(0, tr.pendingRemovalCount(), "i266: same-tick markDirty cancels pending removal");
        checkEq(1, tr.dirtyCount(), "i266: pA now dirty");
        tr.recordFacePublished(0, pA, PortMirrorContainer.FACE_UP, true);
        checkEq(PortMirrorContainer.FACE_MASK_NONE | (1 << 1), tr.publishedMask(0, pA), "i266: recordFacePublished sets bit");
        tr.recordFacePublished(0, pA, PortMirrorContainer.FACE_NONE, false);
        checkEq(1 << 1, tr.publishedMask(0, pA), "i266: recordFacePublished clears bit");

        // Chunk unload only queues removals for published ports in that chunk.
        tr.onChunkUnloaded(0, 0, 0);
        check(!tr.isChunkLoaded(0, 0, 0), "i266: chunk (0,0) unloaded");
        checkEq(0, tr.dirtyCount(), "i266: unload drops dirty pA");
        checkEq(1, tr.pendingRemovalCount(), "i266: unload queues only pA (not pB)");
        PortMirrorContainer.SyncTracker.BlockKey rmA = tr.pollRemoval();
        check(rmA != null && rmA.pos64() == pA, "i266: pollRemoval returns pA");
        tr.markDirty(0, pA);
        tr.requeueRemoval(rmA);
        checkEq(0, tr.pendingRemovalCount(), "i266: requeueRemoval skipped when re-dirtied");
        tr.setPublishedMask(0, pA, 0);
        check(!tr.isPublished(0, pA) && tr.publishedCount() == 1, "i266: clearing mask removes pA");

        // Deactivation drops dirty and queues removals for remaining published ports; reactivation rescans.
        check(!tr.updateActive(false), "i266: true->false returns false");
        checkEq(0, tr.dirtyCount(), "i266: deactivation clears dirty");
        checkEq(1, tr.pendingRemovalCount(), "i266: deactivation queues pB removal");
        check(tr.updateActive(true), "i266: reactivation requests one-time scan");

        // World load preserves loadedChunks and dirty while clearing published and arming scan.
        tr.markDirty(0, pB);
        tr.requestFullScanAfterWorldLoad();
        checkEq(0, tr.publishedCount(), "i266: world load clears published");
        checkEq(0, tr.pendingRemovalCount(), "i266: world load clears pendingRemovals");
        checkEq(1, tr.dirtyCount(), "i266: world load keeps dirty from loadLevel");
        checkEq(1, tr.loadedChunkCount(), "i266: world load keeps loadedChunks");
        check(tr.updateActive(true), "i266: world load arms one-time scan");

        // drainAllForStop returns immutable snapshot and clears everything.
        tr.setPublishedMask(0, pB, PortMirrorContainer.FACE_MASK_NONE);
        List<Map.Entry<PortMirrorContainer.SyncTracker.BlockKey, Integer>> stopped = tr.drainAllForStop();
        checkEq(1, stopped.size(), "i266: drainAllForStop returns pB");
        checkEq(PortMirrorContainer.FACE_MASK_NONE, stopped.get(0).getValue().intValue(), "i266: stopped mask");
        check(!tr.hasPending() && !tr.hasPublished() && !tr.isActive() && tr.loadedChunkCount() == 0,
            "i266: drainAllForStop resets tracker");
    }

    private static void testOnWorldSaveSyncsWorldDirConfig(Path tmp) throws Exception {
        MockBackend b = new MockBackend();
        b.hooksMask = HostAbi.HOOK_WORLD_SAVE;
        final List<String> worldDirAtSave = new ArrayList<String>();
        b.onDispatch = new Runnable() {
            @Override
            public void run() {
                worldDirAtSave.add(b.configs.get("world_dir"));
            }
        };
        Path dirA = tmp.resolve("save-world-a").toAbsolutePath();
        Path dirB = tmp.resolve("save-world-b").toAbsolutePath();
        Path dirC = tmp.resolve("save-world-c").toAbsolutePath();
        HostCoreRuntime rt = new HostCoreRuntime(b, tmp.resolve("save-game"), HostAbi.MC_26_1_2, true, false, false);
        try {
            check(rt.init(0L), "save sync: init succeeds");
            int callsBefore = b.setConfigCalls.get();

            // Unset worldDir: syncs dirA before dispatching HOOK_WORLD_SAVE.
            rt.onWorldSave(dirA);
            checkEq(dirA.toString(), String.valueOf(rt.worldDir()), "save sync: worldDir updated to dirA");
            checkEq(dirA.toString(), b.configs.get("world_dir"), "save sync: config set to dirA");
            checkEq(1, worldDirAtSave.size(), "save sync: HOOK_WORLD_SAVE dispatched for dirA");
            checkEq(dirA.toString(), worldDirAtSave.get(0), "save sync: dirA visible before HOOK_WORLD_SAVE");
            int callsAfterA = b.setConfigCalls.get();
            checkEq(callsBefore + 1, callsAfterA, "save sync: exactly 1 setConfig call for dirA");

            // Same worldDir or null target: no duplicate world_dir setConfig write.
            rt.onWorldSave(dirA);
            rt.onWorldSave((Path) null);
            checkEq(callsAfterA, b.setConfigCalls.get(), "save sync: repeat/null onWorldSave skips redundant setConfig");
            checkEq(3, worldDirAtSave.size(), "save sync: HOOK_WORLD_SAVE still dispatched for repeat/null");

            // Changed worldDir: syncs dirB before dispatching HOOK_WORLD_SAVE.
            rt.onWorldSave(dirB);
            checkEq(dirB.toString(), String.valueOf(rt.worldDir()), "save sync: worldDir updated to dirB");
            checkEq(dirB.toString(), b.configs.get("world_dir"), "save sync: config set to dirB");
            checkEq(4, worldDirAtSave.size(), "save sync: HOOK_WORLD_SAVE dispatched for dirB");
            checkEq(dirB.toString(), worldDirAtSave.get(3), "save sync: dirB visible before HOOK_WORLD_SAVE");
            int callsAfterB = b.setConfigCalls.get();
            checkEq(callsAfterA + 1, callsAfterB, "save sync: exactly 1 setConfig call for dirB");

            // Unbound backend: updates worldDir without calling setConfig.
            b.bound = false;
            rt.onWorldSave(dirC);
            checkEq(dirC.toString(), String.valueOf(rt.worldDir()), "save sync: unbound backend still updates worldDir");
            checkEq(callsAfterB, b.setConfigCalls.get(), "save sync: unbound backend skips setConfig");
            b.bound = true;
        } finally {
            rt.shutdown();
        }
    }

    private static void testEncodeVcatV1DeterministicAndValidated() {
        byte[] empty = HostCoreRuntime.encodeVcatV1(List.of());
        ByteBuffer eb = ByteBuffer.wrap(empty).order(ByteOrder.LITTLE_ENDIAN);
        checkEq(16, empty.length, "empty VCAT length");
        checkEq(0x54414356, eb.getInt(0), "empty VCAT magic");
        checkEq(1, eb.getShort(4) & 0xFFFF, "empty VCAT version");
        checkEq(0, eb.getShort(6) & 0xFFFF, "empty VCAT flags");
        checkEq(0, eb.getInt(8), "empty VCAT count");
        checkEq(16, eb.getInt(12), "empty VCAT total_bytes");

        List<HostCoreRuntime.VcatEntry> in = List.of(
            new HostCoreRuntime.VcatEntry(HostCoreRuntime.VCAT_KIND_FLUID, 0, -5, "minecraft:water", "Water", ""),
            new HostCoreRuntime.VcatEntry(HostCoreRuntime.VCAT_KIND_ITEM, 1, 1561, "minecraft:diamond_sword", "Diamond Sword", "minecraft:combat"),
            new HostCoreRuntime.VcatEntry(HostCoreRuntime.VCAT_KIND_ITEM, 500, -1, "minecraft:apple", "Apple", null),
            new HostCoreRuntime.VcatEntry((byte) 9, 64, 0, "minecraft:bad_kind", "Bad", ""),
            new HostCoreRuntime.VcatEntry(HostCoreRuntime.VCAT_KIND_ITEM, 64, 0, "", "Empty", "")
        );
        byte[] raw = HostCoreRuntime.encodeVcatV1(in);
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        checkEq(0x54414356, bb.getInt(0), "VCAT magic");
        checkEq(1, bb.getShort(4) & 0xFFFF, "VCAT version");
        checkEq(0, bb.getShort(6) & 0xFFFF, "VCAT flags");
        checkEq(3, bb.getInt(8), "VCAT valid entry count");
        checkEq(raw.length, bb.getInt(12), "VCAT total_bytes");
        // Sorted by (kind, id): apple, diamond_sword, water.
        int p = 16;
        checkEq(0, bb.get(p) & 0xFF, "entry0 kind item");
        checkEq(255, bb.get(p + 1) & 0xFF, "entry0 maxStack clamped to 255");
        int id0 = bb.getShort(p + 2) & 0xFFFF;
        int nm0 = bb.getShort(p + 4) & 0xFFFF;
        int tb0 = bb.getShort(p + 6) & 0xFFFF;
        checkEq(0, bb.getInt(p + 8), "entry0 maxDamage clamped to 0");
        checkEq(Xxh64.hash("minecraft:apple"), bb.getLong(p + 12), "entry0 xxh64");
        checkEq("minecraft:apple", new String(raw, p + 20, id0, StandardCharsets.UTF_8), "entry0 id");
        checkEq("Apple", new String(raw, p + 20 + id0, nm0, StandardCharsets.UTF_8), "entry0 name");
        checkEq(0, tb0, "entry0 empty tab");
        p += 20 + id0 + nm0 + tb0;
        int id1 = bb.getShort(p + 2) & 0xFFFF;
        int nm1 = bb.getShort(p + 4) & 0xFFFF;
        int tb1 = bb.getShort(p + 6) & 0xFFFF;
        checkEq(1561, bb.getInt(p + 8), "entry1 maxDamage");
        checkEq("minecraft:combat", new String(raw, p + 20 + id1 + nm1, tb1, StandardCharsets.UTF_8), "entry1 tab");
        p += 20 + id1 + nm1 + tb1;
        checkEq(1, bb.get(p) & 0xFF, "entry2 kind fluid");
        checkEq(1, bb.get(p + 1) & 0xFF, "entry2 maxStack clamped to 1");
        int id2 = bb.getShort(p + 2) & 0xFFFF;
        int nm2 = bb.getShort(p + 4) & 0xFFFF;
        int tb2 = bb.getShort(p + 6) & 0xFFFF;
        checkEq(raw.length, p + 20 + id2 + nm2 + tb2, "VCAT no trailing bytes");
        checkEq(Xxh64.hash("minecraft:smithing"), HostCoreRuntime.vanillaRecipeCategoryHash(7), "smithing category hash");

        String legacyOre = "{\"type\":\"minecraft:ore\",\"config\":{\"size\":9,\"discard_chance_on_air_exposure\":0.0,"
            + "\"targets\":[{\"target\":{\"predicate_type\":\"minecraft:tag_match\",\"tag\":\"minecraft:stone_ore_replaceables\"},"
            + "\"state\":{\"Name\":\"mekanism:osmium_ore\"}}]}}";
        String translated = new String(
            VirtualPackV2.translateConfiguredFeature264(legacyOre.getBytes(StandardCharsets.UTF_8)),
            StandardCharsets.UTF_8
        );
        check(!translated.contains("\"config\""), "26.4 feature flattens config wrapper");
        check(translated.contains("\"size\":9"), "26.4 feature preserves size");
        check(translated.contains("\"state\":\"mekanism:osmium_ore\""), "26.4 feature collapses bare Name state");
        String withProps = "{\"type\":\"minecraft:ore\",\"state\":{\"Name\":\"minecraft:oak_log\",\"Properties\":{\"axis\":\"y\"}}}";
        String keptProps = new String(
            VirtualPackV2.translateConfiguredFeature264(withProps.getBytes(StandardCharsets.UTF_8)),
            StandardCharsets.UTF_8
        );
        check(keptProps.contains("\"Properties\""), "26.4 feature keeps state with Properties");
    }

    private static byte[] buildClotWithMmet(int mcCode, long requiredPackHash) throws IOException {
        byte[] ver = "0.3.3".getBytes(StandardCharsets.UTF_8);
        ByteBuffer mmet = ByteBuffer.allocate(VersionPolicy.MMET_HEADER_BYTES + ver.length)
            .order(ByteOrder.LITTLE_ENDIAN);
        mmet.putInt(0, VersionPolicy.FOURCC_MMET);
        mmet.putInt(4, VersionPolicy.MMET_FORMAT_VERSION);
        mmet.putInt(8, mcCode);
        mmet.putInt(12, VersionPolicy.BMOD_ABI_VERSION);
        mmet.putInt(16, 3);
        mmet.putInt(20, VersionPolicy.NET_ABI_VERSION);
        mmet.putLong(24, VersionPolicy.SDK_SCHEMA_HASH);
        mmet.putLong(32, requiredPackHash);
        mmet.putInt(40, 5141);
        mmet.putInt(44, ver.length);
        mmet.position(VersionPolicy.MMET_HEADER_BYTES);
        mmet.put(ver);
        byte[] mmetBytes = mmet.array();

        // SECT_BIN_TABLES: 16-byte header (count=1) + 16-byte entry (fourcc, off, len, pad) + payload.
        int entryOff = 32;
        byte[] binSec = new byte[entryOff + mmetBytes.length];
        Xxh64.putLe32(binSec, 0, 1);
        Xxh64.putLe32(binSec, 16, VersionPolicy.FOURCC_MMET);
        Xxh64.putLe32(binSec, 20, entryOff);
        Xxh64.putLe32(binSec, 24, mmetBytes.length);
        System.arraycopy(mmetBytes, 0, binSec, entryOff, mmetBytes.length);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[HostCoreRuntime.CLOT_HEADER_AND_DIR_BYTES]);
        pad64(out);
        int offGran = out.size() >>> 6;
        out.write(binSec);
        pad64(out);
        byte[] img = out.toByteArray();
        System.arraycopy("CLOTIMG1".getBytes(StandardCharsets.US_ASCII), 0, img, 0, 8);
        Xxh64.putLe32(img, 8, 1);
        Xxh64.putLe32(img, 12, 1);
        HostCoreRuntime.putLe64(img, 16, img.length);
        Xxh64.putLe32(img, 24, 0);
        Xxh64.putLe32(img, 28, HostCoreRuntime.CLOT_MIN_SECTIONS);
        int base = HostCoreRuntime.CLOT_HEADER_BYTES + HostCoreRuntime.SECT_BIN_TABLES * 16;
        Xxh64.putLe32(img, base, offGran);
        Xxh64.putLe32(img, base + 4, 1);
        HostCoreRuntime.putLe64(img, base + 8, binSec.length);
        Blake3.Hasher h = new Blake3.Hasher();
        h.update(img, 0, 32);
        h.update(img, HostCoreRuntime.CLOT_HEADER_BYTES, img.length - HostCoreRuntime.CLOT_HEADER_BYTES);
        System.arraycopy(h.digest(), 0, img, 32, 32);
        return img;
    }

    private static void testClotSlotLimit256AndOrderIndependentPackHash(Path tmp) throws Exception {
        checkEq(256, HostCoreRuntime.MAX_CLOT_SLOTS, "MAX_CLOT_SLOTS is 256");
        checkEq(256, VirtualPackV2.MAX_SLOTS, "VirtualPackV2.MAX_SLOTS matches MAX_CLOT_SLOTS");

        Path dir = Files.createDirectories(tmp.resolve("clot-slots-256"));
        byte[] baseClot = buildClotWithMmet(HostAbi.MC_26_4_1, 0L);
        List<Path> all258 = new ArrayList<Path>(258);
        for (int i = 0; i < 258; i++) {
            Path p = dir.resolve(String.format(Locale.ROOT, "mod-%03d.clot", i));
            Files.write(p, baseClot);
            all258.add(p);
        }

        // 1. Mounting 20 (> 16) and 256 .clot files succeeds without dropping any.
        MockBackend b = new MockBackend();
        HostCoreRuntime rt = new HostCoreRuntime(b, dir.resolve("game"), HostAbi.MC_26_4_1, true, false, false);
        try {
            List<Path> first20 = all258.subList(0, 20);
            checkEq(20, rt.mountClots(first20), "mountClots mounts all 20 .clot files");
            checkEq(20, rt.mountedClotCount(), "mountedClotCount == 20");
            checkEq(20, rt.discoveredClotCount(), "discoveredClotCount == 20");
            checkEq(first20.get(0).toAbsolutePath().toString(), b.mappedClots.get(0L), "slot 0 mapped via mmapClot");
            checkEq(first20.get(19).toAbsolutePath().toString(), b.mappedClots.get(19L), "slot 19 mapped via mmapClot");
            check(!b.configs.containsKey("clot_path") && !b.configs.containsKey("clot_path.19"),
                "mountClots skips redundant clot_path[.N] setConfig double-mount");

            List<Path> first256 = all258.subList(0, 256);
            checkEq(256, rt.mountClots(first256), "mountClots mounts all 256 .clot files");
            checkEq(256, rt.mountedClotCount(), "mountedClotCount == 256");
            checkEq(first256.get(255).toAbsolutePath().toString(), b.mappedClots.get(255L), "slot 255 mapped via mmapClot");
            check(!b.configs.containsKey("clot_path.255"), "slot 255 skips clot_path.255 setConfig");
            for (HostDiagRing.Entry e : rt.diagnostics().snapshot()) {
                check(!"CLOT_SLOT_LIMIT".equals(e.code()), "no CLOT_SLOT_LIMIT at <= 256 slots");
            }

            // 2. Mounting 258 (> 256) fails closed with CLOT_SLOT_LIMIT ERROR naming every skipped file.
            java.io.PrintStream prevErr = System.err;
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            IllegalStateException caught = null;
            System.setErr(new java.io.PrintStream(errBuf, true, StandardCharsets.UTF_8));
            try {
                rt.mountClots(all258);
            } catch (IllegalStateException ise) {
                caught = ise;
            } finally {
                System.setErr(prevErr);
            }
            String errText = new String(errBuf.toByteArray(), StandardCharsets.UTF_8);
            check(caught != null, "mountClots(258) throws IllegalStateException");
            check(caught.getMessage().contains("258")
                && caught.getMessage().contains("mod-256.clot")
                && caught.getMessage().contains("mod-257.clot"),
                "exception names total count and both skipped files");
            check(errText.contains("[Marrow] ERROR:")
                && errText.contains("CLOT_SLOT_LIMIT")
                && errText.contains("mod-256.clot")
                && errText.contains("mod-257.clot"),
                "stderr prints [Marrow] ERROR naming both skipped files");
            HostDiagRing.Entry limitEntry = null;
            for (HostDiagRing.Entry e : rt.diagnostics().snapshot()) {
                if ("CLOT_SLOT_LIMIT".equals(e.code())) {
                    limitEntry = e;
                }
            }
            check(limitEntry != null && limitEntry.severity() == HostDiagRing.Severity.ERROR,
                "CLOT_SLOT_LIMIT recorded at ERROR severity");
            check(limitEntry.message().contains("258")
                && limitEntry.message().contains("mod-256.clot")
                && limitEntry.message().contains("mod-257.clot"),
                "CLOT_SLOT_LIMIT diagnostic names total count and both skipped files");
            checkEq(0, rt.mountedClotCount(), "overflow leaves mountedClotCount == 0");
            checkEq(0, rt.discoveredClotCount(), "overflow leaves discoveredClotCount == 0");
            checkEq(0L, rt.requiredPackHash(), "overflow leaves requiredPackHash == 0");

            // 3. requiredPackHash is independent of mount order and distinct for different sets/duplicates.
            long hashA = 0x1111_2222_3333_4444L;
            long hashB = 0xF000_0000_0000_0001L; // high bit set to exercise unsigned sort
            long hashC = 0x0123_4567_89AB_CDEFL;
            Path clotA = dir.resolve("hash-a.clot");
            Path clotB = dir.resolve("hash-b.clot");
            Path clotC = dir.resolve("hash-c.clot");
            Path clotClient = dir.resolve("hash-client.clot");
            Files.write(clotA, buildClotWithMmet(HostAbi.MC_26_4_1, hashA));
            Files.write(clotB, buildClotWithMmet(HostAbi.MC_26_4_1, hashB));
            Files.write(clotC, buildClotWithMmet(HostAbi.MC_26_4_1, hashC));
            Files.write(clotClient, buildClotWithMmet(HostAbi.MC_26_4_1, 0L));

            rt.mountClots(Collections.singletonList(clotA));
            long hA = rt.requiredPackHash();
            checkEq(hashA, hA, "single .clot preserves exact requiredPackHash");

            rt.mountClots(Arrays.asList(clotA, clotB, clotC));
            long hAbc = rt.requiredPackHash();
            rt.mountClots(Arrays.asList(clotC, clotA, clotB));
            long hCab = rt.requiredPackHash();
            rt.mountClots(Arrays.asList(clotB, clotC, clotA));
            long hBca = rt.requiredPackHash();
            rt.mountClots(Arrays.asList(clotB, clotClient, clotA, clotC));
            long hWithClient = rt.requiredPackHash();
            check(hAbc != 0L, "combined requiredPackHash is non-zero");
            checkEq(hAbc, hCab, "requiredPackHash [a,b,c] == [c,a,b]");
            checkEq(hAbc, hBca, "requiredPackHash [a,b,c] == [b,c,a]");
            checkEq(hAbc, hWithClient, "client-only .clot (hash 0) does not alter requiredPackHash");

            rt.mountClots(Arrays.asList(clotA, clotA));
            long hAa = rt.requiredPackHash();
            check(hAa != hA && hAa != 0L, "requiredPackHash [a,a] differs from [a] and is non-zero");

            rt.mountClots(Arrays.asList(clotA, clotB));
            long hAb = rt.requiredPackHash();
            rt.mountClots(Arrays.asList(clotA, clotC));
            long hAc = rt.requiredPackHash();
            check(hAb != hAc, "requiredPackHash [a,b] differs from [a,c]");

            long hAllOnesDup = HostCoreRuntime.combineRequiredPackHashes(new long[] { -1L, -1L }, 2);
            check(hAllOnesDup != 0L && hAllOnesDup != -1L, "[-1L, -1L] does not fold to 0L or -1L");
        } finally {
            rt.shutdown();
        }
    }
    private static void testIssues172And173RemoteClientAndInventoryMirror(Path tmp) throws Exception {
        // 1. Remote server key normalization and path-traversal/Windows-safety.
        String k1 = HostCoreRuntime.remoteServerDirKey("Play.Example.COM", "Srv", false, false);
        String k2 = HostCoreRuntime.remoteServerDirKey("play.example.com:25565", "Other", false, false);
        String k3 = HostCoreRuntime.remoteServerDirKey("  play.example.com.  ", null, false, false);
        String k4 = HostCoreRuntime.remoteServerDirKey("play.example.com:25566", "Srv", false, false);
        checkEq(k1, k2, "remote key: default port 25565 and case normalized");
        checkEq(k1, k3, "remote key: trailing DNS dot and whitespace normalized");
        check(!k1.equals(k4), "remote key: distinct port produces distinct key");

        String v6a = HostCoreRuntime.remoteServerDirKey("[2001:db8::1]", null, false, false);
        String v6b = HostCoreRuntime.remoteServerDirKey("[2001:DB8::1]:25565", null, false, false);
        String v6c = HostCoreRuntime.remoteServerDirKey("2001:db8::1", null, false, false);
        String v6d = HostCoreRuntime.remoteServerDirKey("[2001:db8::1]:25566", null, false, false);
        checkEq(v6a, v6b, "remote key: bracketed IPv6 default port normalized");
        checkEq(v6a, v6c, "remote key: unbracketed IPv6 matches bracketed default port");
        check(!v6a.equals(v6d), "remote key: IPv6 distinct port produces distinct key");
        check(v6a.indexOf(':') < 0, "remote key: IPv6 contains no colons");

        String kLan = HostCoreRuntime.remoteServerDirKey("192.168.1.10:54321", "LAN", true, false);
        String kDed = HostCoreRuntime.remoteServerDirKey("192.168.1.10:54321", "LAN", false, false);
        String kRealm = HostCoreRuntime.remoteServerDirKey("", "My Realm", false, true);
        String kLanFallback = HostCoreRuntime.remoteServerDirKey(null, "My Realm", true, false);
        check(!kLan.equals(kDed), "remote key: LAN scoped separately from dedicated");
        check(!kRealm.equals(kLanFallback), "remote key: Realm scoped separately from LAN");

        Path gameDir = tmp.resolve("remote-game").toAbsolutePath().normalize();
        Path serversRoot = gameDir.resolve(".marrow").resolve("servers").toAbsolutePath().normalize();
        MockBackend b = new MockBackend();
        b.hooksMask = HostAbi.HOOK_WORLD_LOAD | HostAbi.HOOK_WORLD_SAVE;
        final List<String> saveDirs = new ArrayList<String>();
        final List<String> loadDirs = new ArrayList<String>();
        b.onDispatch = new Runnable() {
            @Override
            public void run() {
                int sz = b.dispatchedHooks.size();
                if (sz == 0) {
                    return;
                }
                long hook = b.dispatchedHooks.get(sz - 1).longValue();
                if (hook == HostAbi.HOOK_WORLD_SAVE) {
                    saveDirs.add(b.configs.get("world_dir"));
                } else if (hook == HostAbi.HOOK_WORLD_LOAD) {
                    loadDirs.add(b.configs.get("world_dir"));
                }
            }
        };
        HostCoreRuntime rt = new HostCoreRuntime(b, gameDir, HostAbi.MC_26_4_1, true, false, false);
        try {
            String[] hostile = new String[] {
                "../../etc/passwd",
                "..\\..\\saves\\MyWorld",
                "..",
                ".",
                "CON",
                "NUL.txt",
                "a/b\\c:d*e?f\"g<h>i|j",
                "[::1]:25565",
                "   ",
                null,
                "x".repeat(300) + ":25565"
            };
            for (String h : hostile) {
                String key = HostCoreRuntime.remoteServerDirKey(h, "../fallback", false, false);
                check(key.matches("^[a-z0-9][a-z0-9_-]*-[0-9a-f]{16}$"), "remote key safe pattern: " + key);
                check(!key.contains("..") && key.indexOf('/') < 0 && key.indexOf('\\') < 0 && key.indexOf(':') < 0,
                    "remote key has no traversal or colon: " + key);
                Path resolved = rt.remoteServerWorldDir(h, "../fallback", false, false);
                check(resolved.startsWith(serversRoot) && !resolved.equals(serversRoot),
                    "remoteServerWorldDir stays inside servers root: " + resolved);
                checkEq(serversRoot.toString(), resolved.getParent().toString(),
                    "remoteServerWorldDir is direct child of servers root");
            }

            // 2. SP -> onServerStop -> onDisconnect -> remote A -> onDisconnect -> remote B isolation.
            check(rt.init(0L), "remote lifecycle: init succeeds");
            Path spDir = gameDir.resolve("saves").resolve("sp1").toAbsolutePath();
            Files.createDirectories(spDir);
            rt.onWorldLoad(spDir);
            checkEq(spDir.toString(), String.valueOf(rt.worldDir()), "SP worldDir active");
            checkEq(1, loadDirs.size(), "SP HOOK_WORLD_LOAD fired");

            rt.onServerStop(spDir);
            check(rt.worldDir() == null, "onServerStop clears worldDir");
            checkEq("", b.configs.get("world_dir"), "onServerStop sends empty world_dir");
            checkEq(1, saveDirs.size(), "onServerStop flushes HOOK_WORLD_SAVE once");
            checkEq(spDir.toString(), saveDirs.get(0), "onServerStop flushed while SP world_dir still set");

            // Tail hook on Minecraft.disconnect after SP stop must not double-flush or re-send world_dir.
            int cfgBeforeDisc = b.setConfigCalls.get();
            rt.onDisconnect();
            checkEq(1, saveDirs.size(), "post-SP onDisconnect does not double-flush");
            checkEq(cfgBeforeDisc, b.setConfigCalls.get(), "post-SP onDisconnect skips redundant world_dir clear");

            Path remoteA = rt.remoteServerWorldDir("alpha.example.com:25565", "Alpha", false, false);
            Path remoteB = rt.remoteServerWorldDir("beta.example.com:25565", "Beta", false, false);
            check(!remoteA.equals(spDir) && !remoteA.equals(remoteB), "remote dirs isolated from SP and each other");
            Files.createDirectories(remoteA);
            rt.onWorldLoad(remoteA);
            checkEq(remoteA.toString(), b.configs.get("world_dir"), "remote A world_dir bound");
            checkEq(remoteA.toString(), loadDirs.get(1), "remote A HOOK_WORLD_LOAD saw remote A dir");

            // 3. Local player inventory mirror (HF_PLAYER_INV_ADDR / HF_PLAYER_INV_GEN).
            check(!rt.publishPlayerInventory(null, 0), "publishPlayerInventory rejects null");
            check(!rt.publishPlayerInventory(new byte[100], 0), "publishPlayerInventory rejects short buffer");
            byte[] inv = new byte[PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES];
            check(PlayerInvSync.encodeStackLe(inv, 0, 0xCAFEBABEL, 12, 64, 0), "encode slot 0");
            check(PlayerInvSync.encodeStackLe(inv, 41 * PlayerInvSync.PLAYER_SLOT_BYTES, 0x1234L, 1, 1, 5), "encode carried");
            check(rt.publishPlayerInventory(inv, 0), "first publishPlayerInventory succeeds");
            OffHeapRegion frame = rt.hostFrame();
            long invAddr = frame.loadLongAcquire(HostAbi.HF_PLAYER_INV_ADDR);
            check(invAddr != 0L, "HF_PLAYER_INV_ADDR published");
            checkEq(1, frame.getInt(HostAbi.HF_PLAYER_INV_GEN), "HF_PLAYER_INV_GEN == 1");
            byte[] readBack = new byte[PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES];
            rt.playerInvRegion().getBytes(0L, readBack, 0, readBack.length);
            PlayerInvSync.MirrorStack s0 = PlayerInvSync.decodeStackLe(readBack, 0);
            check(s0.itemHash() == 0xCAFEBABEL && s0.count() == 12 && s0.maxStack() == 64, "slot 0 round-trip");
            PlayerInvSync.MirrorStack s41 = PlayerInvSync.decodeStackLe(readBack, 41 * PlayerInvSync.PLAYER_SLOT_BYTES);
            check(s41.itemHash() == 0x1234L && s41.count() == 1 && s41.metaId() == 5, "carried slot round-trip");

            check(!rt.publishPlayerInventory(inv, 0), "identical inventory deduplicated");
            checkEq(1, frame.getInt(HostAbi.HF_PLAYER_INV_GEN), "HF_PLAYER_INV_GEN unchanged on duplicate");

            check(PlayerInvSync.encodeStackLe(inv, 0, 0xCAFEBABEL, 13, 64, 0), "update slot 0");
            check(rt.publishPlayerInventory(inv, 0), "changed inventory published");
            checkEq(2, frame.getInt(HostAbi.HF_PLAYER_INV_GEN), "HF_PLAYER_INV_GEN bumped to 2");

            // Disconnect from remote A flushes remote A, clears world_dir, and clears inventory mirror.
            rt.onDisconnect();
            check(rt.worldDir() == null, "remote A disconnect clears worldDir");
            checkEq("", b.configs.get("world_dir"), "remote A disconnect sends empty world_dir");
            checkEq(2, saveDirs.size(), "remote A disconnect flushes HOOK_WORLD_SAVE");
            checkEq(remoteA.toString(), saveDirs.get(1), "remote A disconnect flushed remote A dir");
            checkEq(0L, frame.loadLongAcquire(HostAbi.HF_PLAYER_INV_ADDR), "disconnect clears HF_PLAYER_INV_ADDR");
            checkEq(0, frame.getInt(HostAbi.HF_PLAYER_INV_GEN), "disconnect clears HF_PLAYER_INV_GEN");

            // Re-publishing the same snapshot in a new world uses monotonic gen 3 (never collides with 2).
            check(rt.publishPlayerInventory(inv, 0), "re-publish after disconnect succeeds");
            checkEq(3, frame.getInt(HostAbi.HF_PLAYER_INV_GEN), "HF_PLAYER_INV_GEN stays monotonic across worlds");

            // 4. Mc264Hooks registers Minecraft.disconnect tail hook on client only.
            boolean sawDisconnect = false;
            for (ClassFileHooker.Hook hk : Mc264Hooks.hooksFor(Mc264Hooks.CLS_MINECRAFT, false)) {
                if ("disconnect".equals(hk.methodName())
                    && "(Lnet/minecraft/client/gui/screens/Screen;ZZ)V".equals(hk.methodDesc())
                    && "onClientDisconnect".equals(hk.targetName())) {
                    sawDisconnect = true;
                }
            }
            check(sawDisconnect, "Mc264Hooks wires Minecraft.disconnect -> onClientDisconnect on client");
            check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_MINECRAFT, true).isEmpty(),
                "Mc264Hooks skips Minecraft hooks on dedicated server");
        } finally {
            rt.shutdown();
        }
    }

    private static void testIssue199PlayerInvWritesAndForceRepublish(Path tmp) throws Exception {
        check(HostAbi.isCmdWired(HostAbi.CMD_SET_PLAYER_SLOT), "i199: CMD_SET_PLAYER_SLOT marked Wired");
        check(HostAbi.isCmdWired(HostAbi.CMD_SET_CARRIED), "i199: CMD_SET_CARRIED marked Wired");
        checkEq(0x743CD49B553E7CC0L, HostAbi.ABI_SCHEMA_HASH, "i199: ABI_SCHEMA_HASH preserved");

        Path gameDir = tmp.resolve("i199-game").toAbsolutePath().normalize();
        MockBackend b = new MockBackend();
        HostCoreRuntime rt = new HostCoreRuntime(b, gameDir, HostAbi.MC_26_4_1, true, false, false);
        try {
            check(rt.init(0L), "i199: init succeeds");
            long localPid = (1L << 32) | 17L;
            long remotePid = (1L << 32) | 33L;
            long cobbleHash = Xxh64.hash("minecraft:cobblestone");
            long pearlHash = Xxh64.hash("minecraft:ender_pearl");

            OffHeapRegion frame = rt.hostFrame();
            frame.putLong(HostAbi.HF_LOCAL_PLAYER_ENTITY, localPid);

            check(rt.playerInvSync().registerPlayer(localPid), "i199: register local player");
            check(rt.playerInvSync().registerPlayer(remotePid), "i199: register remote player");
            rt.playerInvSync().syncSlot(localPid, 0, cobbleHash, 64, 64, 0);
            rt.playerInvSync().syncSlot(localPid, PlayerInvSync.PLAYER_CARRIED_SLOT, pearlHash, 4, 16, 0);
            rt.playerInvSync().syncSlot(remotePid, 0, cobbleHash, 32, 64, 0);

            byte[] inv = new byte[PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES];
            check(PlayerInvSync.encodeStackLe(inv, 0, cobbleHash, 64, 64, 0), "i199: encode slot 0");
            check(rt.publishPlayerInventory(inv, 0), "i199: initial publish");
            checkEq(1, frame.getInt(HostAbi.HF_PLAYER_INV_GEN), "i199: gen 1");
            check(!rt.publishPlayerInventory(inv, 0), "i199: duplicate suppressed");

            // Explicit force=true bypasses dedup without changing snapshot bytes.
            check(rt.publishPlayerInventory(inv, 0, true), "i199: force publish bypasses dedup");
            checkEq(2, frame.getInt(HostAbi.HF_PLAYER_INV_GEN), "i199: gen 2");
            check(!rt.publishPlayerInventory(inv, 0), "i199: duplicate suppressed after force");

            // invalidatePlayerInventory keeps HF_PLAYER_INV_ADDR mapped and forces next publish.
            long addrBefore = frame.loadLongAcquire(HostAbi.HF_PLAYER_INV_ADDR);
            rt.invalidatePlayerInventory();
            checkEq(addrBefore, frame.loadLongAcquire(HostAbi.HF_PLAYER_INV_ADDR), "i199: addr stays mapped");
            check(rt.publishPlayerInventory(inv, 0), "i199: publish after invalidate succeeds");
            checkEq(3, frame.getInt(HostAbi.HF_PLAYER_INV_GEN), "i199: gen 3");

            final boolean[] accept = new boolean[] { false };
            final List<String> rejected = new ArrayList<String>();
            final List<Integer> appliedOps = new ArrayList<Integer>();
            rt.setServerCommandListener(new HostCoreRuntime.ServerCommandListener() {
                @Override
                public boolean onApplyInventoryCommand(PlayerInvSync.ValidatedCommand command) {
                    appliedOps.add(Integer.valueOf(command.opcode()));
                    return accept[0];
                }

                @Override
                public void onInventoryCommandRejected(int opcode, long playerEntityId) {
                    rejected.add(opcode + ":" + playerEntityId);
                }
            });

            // 1. Validation rejection (META_ID_INVALID) on local player invalidates local dedup & notifies listener.
            byte[] badMeta = PlayerInvSync.encodeSetPlayerSlotCmd(
                0, 32, cobbleHash, localPid, ComponentInternBridge.META_ID_INVALID);
            check(rt.rings().serverCmd.tryPush(
                HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_SET_PLAYER_SLOT, 0, badMeta, 0, badMeta.length)),
                "i199: push badMeta");
            rt.drainServerCommands();
            checkEq(0, appliedOps.size(), "i199: badMeta never reached listener");
            checkEq(1, rejected.size(), "i199: badMeta notified rejection");
            checkEq(HostAbi.CMD_SET_PLAYER_SLOT + ":" + localPid, rejected.get(0), "i199: badMeta reject key");
            checkEq(64, rt.playerInvSync().getSlot(localPid, 0).count(), "i199: badMeta kept mirror");
            check(rt.publishPlayerInventory(inv, 0), "i199: badMeta invalidated local dedup");
            checkEq(4, frame.getInt(HostAbi.HF_PLAYER_INV_GEN), "i199: gen 4");

            // 2. Listener rejection for CMD_SET_PLAYER_SLOT, CMD_SET_CARRIED, and CMD_DROP_ITEM.
            byte[] clearSlot = PlayerInvSync.encodeSetPlayerSlotCmd(0, 0, 0L, localPid, 0);
            check(rt.rings().serverCmd.tryPush(
                HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_SET_PLAYER_SLOT, 0, clearSlot, 0, clearSlot.length)),
                "i199: push clearSlot");
            rt.drainServerCommands();
            checkEq(2, rejected.size(), "i199: rejected set_slot notified");
            checkEq(64, rt.playerInvSync().getSlot(localPid, 0).count(), "i199: rejected set_slot kept mirror");
            check(rt.publishPlayerInventory(inv, 0), "i199: rejected set_slot invalidated local dedup");
            checkEq(5, frame.getInt(HostAbi.HF_PLAYER_INV_GEN), "i199: gen 5");

            byte[] clearCarried = PlayerInvSync.encodeSetCarriedCmd(0, 0, 0L, localPid);
            check(rt.rings().serverCmd.tryPush(
                HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_SET_CARRIED, 0, clearCarried, 0, clearCarried.length)),
                "i199: push clearCarried");
            rt.drainServerCommands();
            checkEq(3, rejected.size(), "i199: rejected set_carried notified");
            checkEq(4, rt.playerInvSync().getCarried(localPid).count(), "i199: rejected set_carried kept mirror");
            check(rt.publishPlayerInventory(inv, 0), "i199: rejected set_carried invalidated local dedup");
            checkEq(6, frame.getInt(HostAbi.HF_PLAYER_INV_GEN), "i199: gen 6");

            byte[] dropCmd = PlayerInvSync.encodeDropItemCmd(1, 0, cobbleHash, localPid);
            check(rt.rings().serverCmd.tryPush(
                HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_DROP_ITEM, 0, dropCmd, 0, dropCmd.length)),
                "i199: push dropCmd");
            rt.drainServerCommands();
            checkEq(4, rejected.size(), "i199: rejected drop notified");
            check(rt.publishPlayerInventory(inv, 0), "i199: rejected drop invalidated local dedup");
            checkEq(7, frame.getInt(HostAbi.HF_PLAYER_INV_GEN), "i199: gen 7");

            // 3. Remote player rejection notifies listener without invalidating local player dedup.
            byte[] remoteClear = PlayerInvSync.encodeSetPlayerSlotCmd(0, 0, 0L, remotePid, 0);
            check(rt.rings().serverCmd.tryPush(
                HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_SET_PLAYER_SLOT, 0, remoteClear, 0, remoteClear.length)),
                "i199: push remoteClear");
            rt.drainServerCommands();
            checkEq(5, rejected.size(), "i199: remote reject notified");
            checkEq(HostAbi.CMD_SET_PLAYER_SLOT + ":" + remotePid, rejected.get(4), "i199: remote reject key");
            checkEq(32, rt.playerInvSync().getSlot(remotePid, 0).count(), "i199: remote mirror untouched");
            check(!rt.publishPlayerInventory(inv, 0), "i199: remote reject did not invalidate local dedup");

            // 4. Out-of-range slot 41 on CMD_SET_PLAYER_SLOT is rejected (41 is carried, not Inventory BODY).
            byte[] badSlot = PlayerInvSync.encodeSetPlayerSlotCmd(41, 1, cobbleHash, localPid, 0);
            check(rt.rings().serverCmd.tryPush(
                HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_SET_PLAYER_SLOT, 0, badSlot, 0, badSlot.length)),
                "i199: push badSlot 41");
            rt.drainServerCommands();
            checkEq(6, rejected.size(), "i199: slot 41 rejected");
            check(rt.publishPlayerInventory(inv, 0), "i199: slot 41 reject invalidated local dedup");
            checkEq(8, frame.getInt(HostAbi.HF_PLAYER_INV_GEN), "i199: gen 8");

            // 5. Accepted CMD_SET_PLAYER_SLOT (empty & offhand slot 40) and CMD_SET_CARRIED commit cleanly.
            accept[0] = true;
            byte[] setOffhand = PlayerInvSync.encodeSetPlayerSlotCmd(40, 8, pearlHash, localPid, 0);
            check(rt.rings().serverCmd.tryPush(
                HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_SET_PLAYER_SLOT, 0, clearSlot, 0, clearSlot.length)),
                "i199: push accepted clearSlot");
            check(rt.rings().serverCmd.tryPush(
                HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_SET_PLAYER_SLOT, 0, setOffhand, 0, setOffhand.length)),
                "i199: push accepted setOffhand");
            check(rt.rings().serverCmd.tryPush(
                HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_SET_CARRIED, 0, clearCarried, 0, clearCarried.length)),
                "i199: push accepted clearCarried");
            rt.drainServerCommands();
            checkEq(6, rejected.size(), "i199: accepted commands did not trigger rejection");
            check(rt.playerInvSync().getSlot(localPid, 0).isEmpty(), "i199: slot 0 cleared");
            checkEq(8, rt.playerInvSync().getSlot(localPid, 40).count(), "i199: offhand slot 40 set");
            checkEq(pearlHash, rt.playerInvSync().getSlot(localPid, 40).itemHash(), "i199: offhand itemHash");
            check(rt.playerInvSync().getCarried(localPid).isEmpty(), "i199: carried cleared");
        } finally {
            rt.shutdown();
        }
    }
    private static void testIssue255ItemDetailsCodecAndRings(Path tmp) throws Exception {
        // 1. Control records and invalid argument rejection.
        byte[] ctrl = new byte[ItemDetailsCodec.MID1_HEADER_BYTES];
        checkEq(0, ItemDetailsCodec.encodeControl(new byte[19], 0, ItemDetailsCodec.OP_CLEAR_ALL, 0L, 0), "i255: short ctrl rejected");
        checkEq(0, ItemDetailsCodec.encodeControl(ctrl, 0, ItemDetailsCodec.OP_SET, 1L, 0), "i255: OP_SET rejected in encodeControl");
        checkEq(0, ItemDetailsCodec.encodeControl(ctrl, 0, ItemDetailsCodec.OP_CLEAR_SLOT, 1L, -1), "i255: negative slot rejected");
        checkEq(20, ItemDetailsCodec.encodeControl(ctrl, 0, ItemDetailsCodec.OP_CLEAR_SLOT, 0x1_0000_0007L, 41), "i255: CLEAR_SLOT 20B");
        checkEq(ItemDetailsCodec.MID1_MAGIC, Xxh64.le32(ctrl, 0), "i255: ctrl magic");
        checkEq(1, ctrl[4] & 0xFF, "i255: ctrl version");
        checkEq(ItemDetailsCodec.OP_CLEAR_SLOT, ctrl[5], "i255: ctrl op");
        checkEq(0x1_0000_0007L, Xxh64.le64(ctrl, 8), "i255: ctrl owner_id");
        checkEq(41, Xxh64.le32(ctrl, 16), "i255: ctrl slot");

        // 2. Full OP_SET encoding: sword/book/potion metadata, exact LE layout, and damage clamping.
        byte[] buf = new byte[ItemDetailsCodec.MID1_MAX_RECORD_BYTES];
        long sharp = Xxh64.hash("minecraft:sharpness");
        long mend = Xxh64.hash("minecraft:mending");
        long pot = Xxh64.hash("minecraft:strong_healing");
        int flags = ItemDetailsCodec.FLAG_CUSTOM_NAME | ItemDetailsCodec.FLAG_UNBREAKABLE | ItemDetailsCodec.FLAG_STORED_ENCHANTS;
        int len = ItemDetailsCodec.encodeSet(
            buf, 0x1_0000_002AL, 3, 1, 9999, 1561, flags | 0x8000, pot,
            new long[] { sharp, mend }, new int[] { 5, 1 }, 2,
            "Dawnbreaker", "Dawnbreaker", "Chronicle", "Alex",
            List.of("Line one", "Line two"), List.of("Page 1", "", "Page 3"),
            false
        );
        int expectedLen = 20 + 40 + 2 * 12 + (2 + 3) * 2 + 11 + 11 + 9 + 4 + 8 + 8 + 6 + 0 + 6;
        checkEq(expectedLen, len, "i255: OP_SET exact byte length");
        checkEq(ItemDetailsCodec.MID1_MAGIC, Xxh64.le32(buf, 0), "i255: set magic");
        checkEq(ItemDetailsCodec.OP_SET, buf[5], "i255: set op");
        checkEq(0x1_0000_002AL, Xxh64.le64(buf, 8), "i255: set owner");
        checkEq(3, Xxh64.le32(buf, 16), "i255: set slot");
        checkEq(1, Xxh64.le32(buf, 20), "i255: max_stack");
        checkEq(1561, Xxh64.le32(buf, 24), "i255: damage clamped to max_damage");
        checkEq(1561, Xxh64.le32(buf, 28), "i255: max_damage");
        checkEq(flags, Xxh64.le32(buf, 32), "i255: unknown flag bits masked off");
        checkEq(pot, Xxh64.le64(buf, 36), "i255: potion_hash");
        checkEq(2, (buf[44] & 0xFF) | ((buf[45] & 0xFF) << 8), "i255: enchant_count");
        checkEq(2, (buf[46] & 0xFF) | ((buf[47] & 0xFF) << 8), "i255: lore_count");
        checkEq(3, (buf[48] & 0xFF) | ((buf[49] & 0xFF) << 8), "i255: page_count");
        checkEq(sharp, Xxh64.le64(buf, 60), "i255: ench[0].hash");
        checkEq(5, Xxh64.le32(buf, 68), "i255: ench[0].level");
        checkEq(mend, Xxh64.le64(buf, 72), "i255: ench[1].hash");
        checkEq(1, Xxh64.le32(buf, 80), "i255: ench[1].level");
        checkEq(0, ItemDetailsCodec.encodeSet(new byte[len - 1], 1L, 0, 1, 0, 0, 0, 0L,
            new long[] { sharp, mend }, new int[] { 5, 1 }, 2,
            "Dawnbreaker", "Dawnbreaker", "Chronicle", "Alex",
            List.of("Line one", "Line two"), List.of("Page 1", "", "Page 3"), false), "i255: short dst rejected");

        // 3. UTF-8 boundary-safe truncation (3-byte CJK + 4-byte surrogate pair) and 100-page malicious book cap.
        String cjk = "\u4E2D".repeat(200); // 600 UTF-8 bytes > MAX_NAME_BYTES (512); 170 * 3 = 510
        String emoji = "\uD83D\uDD25".repeat(200); // 800 UTF-8 bytes > 512; 128 * 4 = 512 (and 256 for title)
        int uLen = ItemDetailsCodec.encodeSet(
            buf, 1L, 0, 1, 0, 0, 0, 0L, null, null, 0,
            cjk, "a" + emoji, emoji, "", List.of(), List.of(), false
        );
        check(uLen > 60 && uLen <= ItemDetailsCodec.MID1_MAX_RECORD_BYTES, "i255: utf8 set encoded");
        checkEq(ItemDetailsCodec.FLAG_HAS_OTHER, Xxh64.le32(buf, 32), "i255: truncation sets FLAG_HAS_OTHER");
        int dispLen = (buf[50] & 0xFF) | ((buf[51] & 0xFF) << 8);
        int custLen = (buf[52] & 0xFF) | ((buf[53] & 0xFF) << 8);
        int titleLen = (buf[54] & 0xFF) | ((buf[55] & 0xFF) << 8);
        checkEq(510, dispLen, "i255: 3-byte UTF-8 floored to 510");
        checkEq(509, custLen, "i255: 1 + 127*4 = 509 does not split 4-byte emoji");
        checkEq(256, titleLen, "i255: title 64*4 = 256");
        java.nio.charset.CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
        dec.decode(ByteBuffer.wrap(buf, 60, dispLen));
        dec.reset().decode(ByteBuffer.wrap(buf, 60 + dispLen, custLen));
        dec.reset().decode(ByteBuffer.wrap(buf, 60 + dispLen + custLen, titleLen));

        ArrayList<String> hugePages = new ArrayList<>();
        String hugePage = "\u4E2D".repeat(12_000); // 36 KiB per page x 120 pages
        for (int i = 0; i < 120; i++) {
            hugePages.add(hugePage);
        }
        int bLen = ItemDetailsCodec.encodeSet(
            buf, 9L, 0, 1, 0, 0, 0, 0L, null, null, 0,
            "Big Book", "", "Big Book", "Evil", List.of(), hugePages, false
        );
        check(bLen > 60 && bLen <= ItemDetailsCodec.MID1_MAX_RECORD_BYTES, "i255: huge book bounded <= 36 KiB");
        checkEq(ItemDetailsCodec.FLAG_HAS_OTHER, Xxh64.le32(buf, 32), "i255: huge book sets FLAG_HAS_OTHER");
        int keptPages = (buf[48] & 0xFF) | ((buf[49] & 0xFF) << 8);
        check(keptPages > 0 && keptPages <= ItemDetailsCodec.MAX_BOOK_PAGES, "i255: keptPages in (0, 100]");
        int textStart = 60 + keptPages * 2;
        int totalText = bLen - textStart;
        check(totalText <= ItemDetailsCodec.MAX_TOTAL_TEXT_BYTES, "i255: totalText <= 32 KiB");
        int pCur = textStart + 8 + 8 + 4;
        for (int i = 0; i < keptPages; i++) {
            int pl = (buf[60 + i * 2] & 0xFF) | ((buf[60 + i * 2 + 1] & 0xFF) << 8);
            check(pl > 0 && pl <= ItemDetailsCodec.MAX_BOOK_PAGE_BYTES, "i255: page len bounded");
            dec.reset().decode(ByteBuffer.wrap(buf, pCur, pl));
            pCur += pl;
        }
        checkEq(bLen, pCur, "i255: huge book exact end offset");

        // 4. Lazy SidebandRing publish, isUiActive/isWorldReadActive, disconnect CLEAR_ALL, shutdown clear.
        for (boolean dedicated : new boolean[] { true, false }) {
            MockBackend be = new MockBackend();
            HostCoreRuntime rt = new HostCoreRuntime(be, tmp.resolve(dedicated ? "i255-srv" : "i255-cli"), HostAbi.MC_26_4_1, true, false, dedicated);
            check(rt.init(0L), "i255: init dedicated=" + dedicated);
            check(!rt.isWorldReadActive() && !rt.isHudMirrorActive(), "i255: caps default false");
            rt.hostFrame().putInt(HostCoreRuntime.HF_ACTIVE_CAPS_MASK, (int) HostAbi.CAP_HUD);
            rt.syncHooksMask();
            check(rt.isHudMirrorActive() == !dedicated && !rt.isWorldReadActive(), "i255: isHudMirrorActive tracks CAP_HUD on client");
            rt.hostFrame().putInt(HostCoreRuntime.HF_ACTIVE_CAPS_MASK, (int) (HostAbi.CAP_HUD | HostAbi.CAP_WORLD_READ));
            rt.syncHooksMask();
            check(rt.isHudMirrorActive() == !dedicated && rt.isWorldReadActive(), "i255: both caps active");

            // Lazy: unallocated before first publish, and disconnect does not allocate.
            checkEq(0L, rt.playerItemDetailsRingAddress(), "i255: player ring lazy");
            checkEq(0L, rt.menuItemDetailsRingAddress(), "i255: menu ring lazy");
            rt.onDisconnect();
            checkEq(0L, rt.playerItemDetailsRingAddress(), "i255: disconnect keeps player ring unallocated");
            check(!rt.publishPlayerItemDetails(new byte[10], 0, 10), "i255: short player record rejected");
            check(!rt.publishMenuItemDetails(new byte[ItemDetailsCodec.MID1_MAX_RECORD_BYTES + 1], 0,
                ItemDetailsCodec.MID1_MAX_RECORD_BYTES + 1), "i255: oversized menu record rejected");

            check(rt.publishPlayerItemDetails(buf, 0, bLen), "i255: publish player MID1");
            check(rt.publishMenuItemDetails(ctrl, 0, 20), "i255: publish menu MID1");
            OffHeapRegion pReg = rt.playerItemDetailsRingForTest();
            OffHeapRegion mReg = rt.menuItemDetailsRingForTest();
            check(pReg != null && mReg != null, "i255: rings allocated");
            check(be.configs.get(HostCoreRuntime.CFG_PLAYER_ITEM_DETAILS_RING).startsWith(Long.toUnsignedString(pReg.address()) + ":"),
                "i255: player ring cfg published");
            check(be.configs.get(HostCoreRuntime.CFG_MENU_ITEM_DETAILS_RING).startsWith(Long.toUnsignedString(mReg.address()) + ":"),
                "i255: menu ring cfg published");

            // Disconnect drops stale queued records and leaves a single 20-byte MID1_OP_CLEAR_ALL.
            rt.onDisconnect();
            DualSpscRing pRing = DualSpscRing.attach(pReg);
            DualSpscRing mRing = DualSpscRing.attach(mReg);
            byte[] popped = new byte[64];
            checkEq(20, pRing.tryPop(popped), "i255: player ring has CLEAR_ALL after disconnect");
            checkEq(ItemDetailsCodec.OP_CLEAR_ALL, popped[5], "i255: player CLEAR_ALL op");
            checkEq(-1, pRing.tryPop(popped), "i255: player ring otherwise empty");
            checkEq(20, mRing.tryPop(popped), "i255: menu ring has CLEAR_ALL after disconnect");
            checkEq(ItemDetailsCodec.OP_CLEAR_ALL, popped[5], "i255: menu CLEAR_ALL op");
            checkEq(-1, mRing.tryPop(popped), "i255: menu ring otherwise empty");

            rt.shutdown();
            checkEq("", be.configs.get(HostCoreRuntime.CFG_PLAYER_ITEM_DETAILS_RING), "i255: player ring cleared on shutdown");
            checkEq("", be.configs.get(HostCoreRuntime.CFG_MENU_ITEM_DETAILS_RING), "i255: menu ring cleared on shutdown");
            check(rt.playerItemDetailsRingForTest() == null && rt.menuItemDetailsRingForTest() == null, "i255: rings released");
        }
        checkEq(0x743CD49B553E7CC0L, HostAbi.ABI_SCHEMA_HASH, "i255: ABI_SCHEMA_HASH preserved");
    }

    private static void testIssue329EntityExtrasCodecAndSummary(Path tmp) throws Exception {
        // 1. Header and remove validation.
        byte[] hdr = new byte[EntityExtrasCodec.HEADER_BYTES];
        checkEq(0, EntityExtrasCodec.encodeHeader(new byte[15], 0, 0, 0, 1), "i329: short header rejected");
        checkEq(0, EntityExtrasCodec.encodeHeader(hdr, 0, 2, 0, 1), "i329: unknown flag rejected");
        checkEq(0, EntityExtrasCodec.encodeHeader(hdr, 0, 0, EntityExtrasCodec.MAX_RECORDS_PER_BATCH + 1, 1),
            "i329: excess record count rejected");
        checkEq(16, EntityExtrasCodec.encodeHeader(hdr, 0, EntityExtrasCodec.FLAG_CLEAR_ALL, 0, 7), "i329: clear header");
        checkEq(EntityExtrasCodec.EEX1_MAGIC, Xxh64.le32(hdr, 0), "i329: EEX1 magic");
        checkEq(EntityExtrasCodec.EEX1_VERSION, hdr[4], "i329: EEX1 version");
        checkEq(EntityExtrasCodec.FLAG_CLEAR_ALL, hdr[5], "i329: EEX1 flags");
        checkEq(7, Xxh64.le32(hdr, 12), "i329: EEX1 tick");

        byte[] rm = new byte[EntityExtrasCodec.RECORD_HEADER_BYTES];
        checkEq(0, EntityExtrasCodec.encodeRemove(rm, 0, 0L), "i329: zero eid remove rejected");
        checkEq(0, EntityExtrasCodec.encodeRemove(new byte[11], 0, 5L), "i329: short remove rejected");
        checkEq(12, EntityExtrasCodec.encodeRemove(rm, 0, 0x1_0000_002AL), "i329: remove 12B");
        checkEq(EntityExtrasCodec.OP_REMOVE, rm[8], "i329: remove op");

        // 2. ItemDetailsCodec.copySummaryFromMid1Set and encodeSummary clamping.
        byte[] mid1 = new byte[ItemDetailsCodec.MID1_MAX_RECORD_BYTES];
        int mLen = ItemDetailsCodec.encodeSet(
            mid1, 0L, 0, 1, 42, 250,
            ItemDetailsCodec.FLAG_CUSTOM_NAME | ItemDetailsCodec.FLAG_UNBREAKABLE,
            0x0102_0304_0506_0708L,
            new long[] { 11L, 22L }, new int[] { 1, 5 }, 2,
            "Blade", "Blade", "", "", java.util.List.of("line1"), java.util.List.of(), false
        );
        check(mLen >= 60, "i329: mid1 encoded");
        byte[] sum = new byte[ItemDetailsCodec.SUMMARY_BYTES];
        checkEq(0, ItemDetailsCodec.copySummaryFromMid1Set(mid1, 59, sum, 0), "i329: short mid1 rejected");
        checkEq(36, ItemDetailsCodec.copySummaryFromMid1Set(mid1, mLen, sum, 0), "i329: summary 36B");
        checkEq(1, Xxh64.le32(sum, 0), "i329: summary maxStack");
        checkEq(42, Xxh64.le32(sum, 4), "i329: summary damage");
        checkEq(250, Xxh64.le32(sum, 8), "i329: summary maxDamage");
        checkEq(ItemDetailsCodec.FLAG_CUSTOM_NAME | ItemDetailsCodec.FLAG_UNBREAKABLE, Xxh64.le32(sum, 12), "i329: summary flags");
        checkEq(0x0506_0708, Xxh64.le32(sum, 16), "i329: summary potion lo");
        checkEq(0x0102_0304, Xxh64.le32(sum, 20), "i329: summary potion hi");
        checkEq(2, Xxh64.le32(sum, 24), "i329: summary ench count");
        checkEq(1, Xxh64.le32(sum, 28), "i329: summary lore lines");
        checkEq(0, Xxh64.le32(sum, 32), "i329: summary book pages");

        byte[] clamped = new byte[ItemDetailsCodec.SUMMARY_BYTES];
        checkEq(36, ItemDetailsCodec.encodeSummary(clamped, 0, 64, 999, 100, 0xFF, 0L, 99, 0, 0), "i329: clamped summary");
        checkEq(100, Xxh64.le32(clamped, 4), "i329: damage clamped");
        checkEq(ItemDetailsCodec.MAX_ENCHANTMENTS, Xxh64.le32(clamped, 24), "i329: ench clamped");
        checkEq(ItemDetailsCodec.FLAG_MASK, Xxh64.le32(clamped, 12), "i329: flags masked + HAS_OTHER");

        // 3. UTF-8 boundary-safe custom name encoding (including surrogate pair at offset 511).
        check(EntityExtrasCodec.encodeCustomName(null) == null, "i329: null custom name stays null");
        checkEq(0, EntityExtrasCodec.encodeCustomName("").length, "i329: empty custom name is 0B");
        String surr = "a".repeat(511) + "\uD83D\uDE00";
        byte[] surrBytes = EntityExtrasCodec.encodeCustomName(surr);
        checkEq(511, surrBytes.length, "i329: surrogate pair at 511 dropped cleanly");
        String threeByte = "\u4E2D".repeat(200); // 600 UTF-8 bytes -> 170 * 3 = 510 bytes
        byte[] tbBytes = EntityExtrasCodec.encodeCustomName(threeByte);
        checkEq(510, tbBytes.length, "i329: 3-byte UTF-8 truncated on boundary");

        // 4. Compact 28B unnamed/empty-handed record + full record with stack & summary.
        byte[] batch = new byte[1024];
        int pos = EntityExtrasCodec.HEADER_BYTES;
        int wCompact = EntityExtrasCodec.encodeSet(
            batch, pos, 0x1_0000_0001L, true, 0x11L, 0x22L, null, null, null, null, null
        );
        checkEq(28, wCompact, "i329: unnamed empty-handed is 28B");
        checkEq(EntityExtrasCodec.HAS_UUID, batch[pos + 9], "i329: compact mask is HAS_UUID only");
        pos += wCompact;

        byte[] stack24 = new byte[PlayerInvSync.PLAYER_SLOT_BYTES];
        check(PlayerInvSync.encodeStackLe(stack24, 0, 0xABCDL, 1, 1, 55), "i329: encodeStackLe");
        checkEq(0, EntityExtrasCodec.encodeSet(batch, pos, 0x1_0000_0002L, false, 0L, 0L, null, stack24, null, null, null),
            "i329: missing summary rejected for non-empty stack");
        int wFull = EntityExtrasCodec.encodeSet(
            batch, pos, 0x1_0000_0002L, true, 0x33L, 0x44L,
            tbBytes, stack24, sum, new byte[24], null
        );
        checkEq(12 + 16 + 60 + 510, wFull, "i329: full record omits empty off-hand");
        checkEq(EntityExtrasCodec.HAS_UUID | EntityExtrasCodec.HAS_CUSTOM_NAME | EntityExtrasCodec.HAS_MAIN_ITEM,
            batch[pos + 9], "i329: full record mask");
        pos += wFull;

        int wEmptyName = EntityExtrasCodec.encodeSet(
            batch, pos, 0x1_0000_0003L, false, 0L, 0L, new byte[0], null, null, null, null
        );
        checkEq(12, wEmptyName, "i329: explicit empty name is 12B");
        checkEq(EntityExtrasCodec.HAS_CUSTOM_NAME, batch[pos + 9], "i329: explicit empty name sets HAS_CUSTOM_NAME");
        pos += wEmptyName;
        checkEq(16, EntityExtrasCodec.encodeHeader(batch, 0, 0, 3, 9), "i329: batch header");

        // 5. Publish onto entity_mirror_ring and verify disconnect clears ring & bumps componentBridgeEpoch.
        MockBackend be = new MockBackend();
        HostCoreRuntime rt = new HostCoreRuntime(be, tmp.resolve("i329-srv"), HostAbi.MC_26_4_1, true, false, true);
        check(rt.init(0L), "i329: init");
        try {
            long ep0 = rt.componentBridgeEpoch();
            check(rt.publishEntityMirrorBatch(batch, 0, pos), "i329: publish EEX1 batch");
            OffHeapRegion reg = rt.entityMirrorRing();
            check(reg != null, "i329: entity mirror ring allocated");
            rt.onDisconnect();
            check(rt.componentBridgeEpoch() > ep0, "i329: disconnect bumps componentBridgeEpoch");
            DualSpscRing ring = DualSpscRing.attach(reg);
            checkEq(-1, ring.tryPop(new byte[64]), "i329: disconnect clears entity mirror ring");
        } finally {
            rt.shutdown();
        }
        checkEq(0x743CD49B553E7CC0L, HostAbi.ABI_SCHEMA_HASH, "i329: ABI_SCHEMA_HASH preserved");
    }
    private static void testIssue306RegistryIdsCodecAndRegions(Path tmp) throws Exception {
        checkEq("marrow.registry_ids_static_region", HostCoreRuntime.CFG_REGISTRY_IDS_STATIC_REGION,
            "i306: static cfg key");
        checkEq("marrow.registry_ids_dynamic_region", HostCoreRuntime.CFG_REGISTRY_IDS_DYNAMIC_REGION,
            "i306: dynamic cfg key");

        // 1. LineBuffer / encodeLines: preserves exact order, enforces caps, rejects invalid IDs.
        byte[] itemLines = RegistryIdsCodec.encodeLines(
            java.util.List.of("minecraft:air", "minecraft:stone", "mekanism:osmium_ingot"),
            4096, 16
        );
        check(itemLines != null, "i306: item lines encoded");
        checkEq("minecraft:air\nminecraft:stone\nmekanism:osmium_ingot\n",
            new String(itemLines, StandardCharsets.UTF_8), "i306: exact order and LF");
        byte[] emptyLines = RegistryIdsCodec.encodeLines(java.util.List.of(), 0, 0);
        check(emptyLines != null && emptyLines.length == 0, "i306: empty registry lines");
        check(RegistryIdsCodec.encodeLines(java.util.List.of("minecraft:air"), 13, 16) == null,
            "i306: byte cap enforced (needs 14 B with LF)");
        check(RegistryIdsCodec.encodeLines(java.util.List.of("minecraft:air"), 14, 16) != null,
            "i306: exact byte cap accepted");
        check(RegistryIdsCodec.encodeLines(java.util.List.of("a:b", "c:d"), 64, 1) == null,
            "i306: entry cap enforced");
        check(RegistryIdsCodec.encodeLines(java.util.List.of(""), 64, 4) == null, "i306: empty id rejected");
        check(RegistryIdsCodec.encodeLines(java.util.List.of("a:b\nc:d"), 64, 4) == null, "i306: LF rejected");
        check(RegistryIdsCodec.encodeLines(java.util.List.of("a:b\r"), 64, 4) == null, "i306: CR rejected");
        check(RegistryIdsCodec.encodeLines(java.util.List.of("a:b\0"), 64, 4) == null, "i306: NUL rejected");
        String hugeId = "m:" + "x".repeat(RegistryIdsCodec.MAX_ID_UTF8_BYTES);
        check(RegistryIdsCodec.encodeLines(java.util.List.of(hugeId), 16_384, 4) == null,
            "i306: oversized id rejected");

        // 2. MRG1 encoding: unsigned u64 sort, binary-search lookup, empty registry, duplicate rejection.
        long hHigh = -2L; // 0xFFFF_FFFF_FFFF_FFFE (unsigned largest)
        long hLow = 5L;
        long hItem = Xxh64.hash(RegistryIdsCodec.REG_ITEM);
        byte[] staticMrg1 = RegistryIdsCodec.encode(java.util.List.of(
            new RegistryIdsCodec.RegistryEntry(hHigh, "mod:z\n".getBytes(StandardCharsets.UTF_8)),
            new RegistryIdsCodec.RegistryEntry(hItem, itemLines),
            new RegistryIdsCodec.RegistryEntry(hLow, new byte[0])
        ));
        check(staticMrg1 != null && RegistryIdsCodec.hasValidHeader(staticMrg1), "i306: static MRG1 valid");
        checkEq(RegistryIdsCodec.MRG1_MAGIC, Xxh64.le32(staticMrg1, 0), "i306: magic");
        checkEq(1, Xxh64.le32(staticMrg1, 4), "i306: version");
        checkEq(3, Xxh64.le32(staticMrg1, 8), "i306: count");
        checkEq(hLow, Xxh64.le64(staticMrg1, 16), "i306: sorted[0] lowest unsigned");
        checkEq(hHigh, Xxh64.le64(staticMrg1, 16 + 2 * 16), "i306: sorted[2] highest unsigned");
        check(Arrays.equals(itemLines, RegistryIdsCodec.findPayload(staticMrg1, hItem)), "i306: find item");
        byte[] foundEmpty = RegistryIdsCodec.findPayload(staticMrg1, hLow);
        check(foundEmpty != null && foundEmpty.length == 0, "i306: find empty registry");
        check(RegistryIdsCodec.findPayload(staticMrg1, 999L) == null, "i306: find missing");
        check(RegistryIdsCodec.encode(java.util.List.of(
            new RegistryIdsCodec.RegistryEntry(hItem, itemLines)
        ), 32) == null, "i306: encode returns null when exceeding maxBytes");

        boolean dupThrew = false;
        try {
            RegistryIdsCodec.encode(java.util.List.of(
                new RegistryIdsCodec.RegistryEntry(hItem, itemLines),
                new RegistryIdsCodec.RegistryEntry(hItem, itemLines)
            ));
        } catch (IllegalArgumentException expected) {
            dupThrew = true;
        }
        check(dupThrew, "i306: duplicate hash throws");

        // 3. Header/directory validation negatives.
        byte[] badMagic = staticMrg1.clone();
        badMagic[0] = 0;
        check(!RegistryIdsCodec.hasValidHeader(badMagic), "i306: bad magic rejected");
        byte[] badVer = staticMrg1.clone();
        Xxh64.putLe32(badVer, 4, 2);
        check(!RegistryIdsCodec.hasValidHeader(badVer), "i306: bad version rejected");
        byte[] badRsv = staticMrg1.clone();
        Xxh64.putLe32(badRsv, 12, 1);
        check(!RegistryIdsCodec.hasValidHeader(badRsv), "i306: non-zero reserved rejected");
        byte[] badTrail = Arrays.copyOf(staticMrg1, staticMrg1.length + 1);
        check(!RegistryIdsCodec.hasValidHeader(badTrail), "i306: trailing byte rejected");
        byte[] badLf = staticMrg1.clone();
        badLf[badLf.length - 1] = (byte) 'x';
        check(!RegistryIdsCodec.hasValidHeader(badLf), "i306: missing trailing LF rejected");
        byte[] badOrder = staticMrg1.clone();
        Xxh64.putLe32(badOrder, 16, -1);
        Xxh64.putLe32(badOrder, 20, -1);
        check(!RegistryIdsCodec.hasValidHeader(badOrder), "i306: unsorted directory rejected");

        // Dynamic cap (4 MiB) rejects a valid >4 MiB MRG1 while static cap (16 MiB) accepts it.
        int overDynPayloadLen = RegistryIdsCodec.MRG1_MAX_DYNAMIC_BYTES;
        byte[] overDynPayload = new byte[overDynPayloadLen];
        Arrays.fill(overDynPayload, (byte) 'a');
        overDynPayload[overDynPayloadLen - 1] = (byte) '\n';
        byte[] overDynMrg1 = RegistryIdsCodec.encode(java.util.List.of(
            new RegistryIdsCodec.RegistryEntry(Xxh64.hash(RegistryIdsCodec.REG_ENCHANTMENT), overDynPayload)
        ), RegistryIdsCodec.MRG1_MAX_BYTES);
        check(overDynMrg1 != null && overDynMrg1.length > RegistryIdsCodec.MRG1_MAX_DYNAMIC_BYTES,
            "i306: >4 MiB MRG1 built");
        check(RegistryIdsCodec.hasValidHeader(overDynMrg1, RegistryIdsCodec.MRG1_MAX_BYTES),
            "i306: >4 MiB accepted under static cap");
        check(!RegistryIdsCodec.hasValidHeader(overDynMrg1, RegistryIdsCodec.MRG1_MAX_DYNAMIC_BYTES),
            "i306: >4 MiB rejected under dynamic cap");

        byte[] dynMrg1 = RegistryIdsCodec.encode(java.util.List.of(
            new RegistryIdsCodec.RegistryEntry(
                Xxh64.hash(RegistryIdsCodec.REG_ENCHANTMENT),
                "minecraft:sharpness\nminecraft:mending\n".getBytes(StandardCharsets.UTF_8)),
            new RegistryIdsCodec.RegistryEntry(
                Xxh64.hash(RegistryIdsCodec.REG_BIOME),
                "minecraft:plains\n".getBytes(StandardCharsets.UTF_8))
        ), RegistryIdsCodec.MRG1_MAX_DYNAMIC_BYTES);
        check(dynMrg1 != null, "i306: dynamic MRG1 built");

        // 4. Both client AND dedicated server publish static + dynamic; disconnect/stop clears only dynamic.
        for (boolean dedicated : new boolean[] { true, false }) {
            MockBackend be = new MockBackend();
            HostCoreRuntime rt = new HostCoreRuntime(
                be, tmp.resolve(dedicated ? "i306-srv" : "i306-cli"), HostAbi.MC_26_4_1, true, false, dedicated
            );
            check(rt.init(0L), "i306: init dedicated=" + dedicated);
            check(!rt.hasRegistryIdsStaticRegion() && !rt.hasRegistryIdsDynamicRegion(), "i306: initially empty");
            check(!rt.publishRegistryIdsStaticRegion(badMagic), "i306: static rejects bad magic");
            check(!rt.publishRegistryIdsDynamicRegion(badMagic), "i306: dynamic rejects bad magic");
            check(!rt.publishRegistryIdsDynamicRegion(overDynMrg1), "i306: dynamic rejects >4 MiB");
            check(rt.publishRegistryIdsStaticRegion(staticMrg1), "i306: static published dedicated=" + dedicated);
            check(rt.publishRegistryIdsDynamicRegion(dynMrg1), "i306: dynamic published dedicated=" + dedicated);
            OffHeapRegion sReg = rt.registryIdsStaticRegionForTest();
            OffHeapRegion dReg = rt.registryIdsDynamicRegionForTest();
            check(sReg != null && dReg != null, "i306: both regions retained");
            checkEq(Long.toUnsignedString(sReg.address()) + ":" + staticMrg1.length,
                be.configs.get(HostCoreRuntime.CFG_REGISTRY_IDS_STATIC_REGION), "i306: static descriptor");
            checkEq(Long.toUnsignedString(dReg.address()) + ":" + dynMrg1.length,
                be.configs.get(HostCoreRuntime.CFG_REGISTRY_IDS_DYNAMIC_REGION), "i306: dynamic descriptor");

            if (dedicated) {
                rt.onServerStop();
            } else {
                rt.onDisconnect();
            }
            check(rt.hasRegistryIdsStaticRegion(), "i306: static survives stop/disconnect");
            check(!rt.hasRegistryIdsDynamicRegion(), "i306: dynamic cleared on stop/disconnect");
            checkEq("", be.configs.get(HostCoreRuntime.CFG_REGISTRY_IDS_DYNAMIC_REGION),
                "i306: dynamic empty cfg on stop/disconnect");

            // Republish dynamic on next world, then verify shutdown clears both.
            check(rt.publishRegistryIdsDynamicRegion(dynMrg1), "i306: dynamic republished");
            rt.shutdown();
            check(!rt.hasRegistryIdsStaticRegion() && !rt.hasRegistryIdsDynamicRegion(),
                "i306: both cleared on shutdown");
            checkEq("", be.configs.get(HostCoreRuntime.CFG_REGISTRY_IDS_STATIC_REGION),
                "i306: static empty cfg on shutdown");
            checkEq("", be.configs.get(HostCoreRuntime.CFG_REGISTRY_IDS_DYNAMIC_REGION),
                "i306: dynamic empty cfg on shutdown");
            check(!rt.publishRegistryIdsStaticRegion(staticMrg1), "i306: static rejected after shutdown");
            check(!rt.publishRegistryIdsDynamicRegion(dynMrg1), "i306: dynamic rejected after shutdown");
        }
        checkEq(0x743CD49B553E7CC0L, HostAbi.ABI_SCHEMA_HASH, "i306: ABI_SCHEMA_HASH preserved");
    }

    private static void testIssue336ClientCommandHookAndIsolation(Path tmp) throws Exception {
        checkEq("marrow.client_command_region", HostCoreRuntime.CFG_CLIENT_COMMAND_REGION, "i336: cfg key");
        checkEq(768, HostCoreRuntime.CLIENT_COMMAND_MAILBOX_BYTES, "i336: mailbox size 4 + 764");
        checkEq(1L << 45, HostAbi.HOOK_CLIENT_COMMAND, "i336: hook bit 45");
        checkEq(46, HostAbi.HOOK_ACTIVE_COUNT, "i336: HOOK_ACTIVE_COUNT");
        check((HostAbi.HOOK_DOMAIN_CLIENT_MASK & HostAbi.HOOK_CLIENT_COMMAND) != 0L, "i336: client domain");
        check((HostAbi.HOOK_DOMAIN_SERVER_MASK & HostAbi.HOOK_CLIENT_COMMAND) == 0L, "i336: not server domain");
        check(HostAbi.isHookWired(45), "i336: wired on 26.4.1");
        checkEq(HostAbi.CAP_INPUT, HostAbi.hookRequiredCaps(45), "i336: requires CAP_INPUT");
        checkEq("ClientCommand", HostAbi.hookName(45), "i336: hookName(45)");

        // 1. Dedicated server never dispatches or allocates the client command mailbox.
        {
            MockBackend be = new MockBackend();
            be.hooksMask = HostAbi.HOOK_CLIENT_COMMAND;
            HostCoreRuntime srv = new HostCoreRuntime(
                be, tmp.resolve("i336-srv"), HostAbi.MC_26_4_1, true, false, true
            );
            check(srv.init(0L), "i336: dedicated init");
            be.nextDispatchRc = HostAbi.OUT_CANCEL_EVENT;
            check(!srv.dispatchClientCommand("mymod list"), "i336: dedicated skips dispatch");
            check(srv.clientCommandRegionForTest() == null, "i336: dedicated never allocates mailbox");
            check(!be.dispatchedHooks.contains(HostAbi.HOOK_CLIENT_COMMAND), "i336: dedicated never calls backend");
            srv.shutdown();
        }

        // 2. Client gating, mailbox reuse, isolation from server HF_STATUS_*, UTF-8 clamping,
        //    double-slash preservation, cancel vs negative rc, suppression, re-entrancy, and shutdown.
        {
            MockBackend be = new MockBackend();
            HostCoreRuntime rt = new HostCoreRuntime(
                be, tmp.resolve("i336-cli"), HostAbi.MC_26_4_1, true, false, false
            );
            check(!rt.dispatchClientCommand("mymod list"), "i336: skipped before init");
            check(rt.init(0L), "i336: client init");

            // Inactive hook: zero overhead, no mailbox allocated, no dispatch.
            check(!rt.dispatchClientCommand("mymod list"), "i336: skipped when hook inactive");
            check(rt.clientCommandRegionForTest() == null, "i336: no mailbox when inactive");
            check(!be.dispatchedHooks.contains(HostAbi.HOOK_CLIENT_COMMAND), "i336: no dispatch when inactive");

            // Activate HOOK_CLIENT_COMMAND and HOOK_COMMAND_EXEC.
            OffHeapRegion frame = rt.hostFrame();
            frame.putLong(HostAbi.HF_ACTIVE_HOOKS_MASK, HostAbi.HOOK_CLIENT_COMMAND | HostAbi.HOOK_COMMAND_EXEC);
            be.hooksMask = HostAbi.HOOK_CLIENT_COMMAND | HostAbi.HOOK_COMMAND_EXEC;
            rt.syncHooksMask();

            // Null/empty commands are ignored.
            check(!rt.dispatchClientCommand(null), "i336: null ignored");
            check(!rt.dispatchClientCommand(""), "i336: empty ignored");
            check(rt.clientCommandRegionForTest() == null, "i336: empty does not allocate mailbox");

            // Rejecting CFG_CLIENT_COMMAND_REGION fails closed without dispatching.
            be.rejectConfigKey = HostCoreRuntime.CFG_CLIENT_COMMAND_REGION;
            be.nextDispatchRc = HostAbi.OUT_CANCEL_EVENT;
            check(!rt.dispatchClientCommand("mymod list"), "i336: rejected cfg fails closed");
            check(rt.clientCommandRegionForTest() == null, "i336: rejected cfg retains nothing");
            check(!be.dispatchedHooks.contains(HostAbi.HOOK_CLIENT_COMMAND), "i336: rejected cfg skips dispatch");
            be.rejectConfigKey = null;

            // Seed server mailbox to prove client dispatch never touches HF_STATUS_* or HF_COMBAT_LOOT_*.
            byte[] srvSentinel = "server secret".getBytes(StandardCharsets.UTF_8);
            frame.putInt(HostAbi.HF_STATUS_LEN, srvSentinel.length);
            frame.putBytes(HostAbi.HF_STATUS_DATA, srvSentinel, 0, srvSentinel.length);
            frame.putLong(HostAbi.HF_COMBAT_LOOT_ACTOR, 0x1122L);
            frame.putLong(HostAbi.HF_COMBAT_LOOT_HASH, 0x3344L);
            frame.putByte(HostAbi.HF_COMBAT_LOOT_FLAGS, (byte) 3);

            final String[] seenText = new String[1];
            final int[] seenSrvLen = new int[1];
            final boolean[] nestedResult = new boolean[1];
            final boolean[] tryReenter = new boolean[1];
            be.onDispatch = () -> {
                long last = be.dispatchedHooks.get(be.dispatchedHooks.size() - 1);
                if (last != HostAbi.HOOK_CLIENT_COMMAND) {
                    return;
                }
                OffHeapRegion mb = rt.clientCommandRegionForTest();
                int len = mb.getInt(0L);
                byte[] buf = new byte[len];
                mb.getBytes(4L, buf, 0, len);
                seenText[0] = new String(buf, StandardCharsets.UTF_8);
                seenSrvLen[0] = frame.getInt(HostAbi.HF_STATUS_LEN);
                if (tryReenter[0]) {
                    nestedResult[0] = rt.dispatchClientCommand("nested loop");
                    checkEq(len, mb.getInt(0L), "i336: re-entry keeps outer mailbox len");
                }
            };

            // Cancelled command.
            be.nextDispatchRc = HostAbi.OUT_CANCEL_EVENT;
            tryReenter[0] = true;
            int beforeCount = be.dispatchedHooks.size();
            check(rt.dispatchClientCommand("mymod list"), "i336: OUT_CANCEL_EVENT vetoes send");
            check(!nestedResult[0], "i336: re-entrant dispatchClientCommand suppressed");
            checkEq(beforeCount + 1, be.dispatchedHooks.size(), "i336: fired exactly once despite re-entry");
            checkEq("mymod list", seenText[0], "i336: mailbox text matches");
            checkEq(srvSentinel.length, seenSrvLen[0], "i336: server HF_STATUS_LEN untouched during dispatch");
            tryReenter[0] = false;

            OffHeapRegion mb = rt.clientCommandRegionForTest();
            check(mb != null, "i336: mailbox retained");
            long firstAddr = mb.address();
            checkEq(Long.toUnsignedString(firstAddr) + ":768",
                be.configs.get(HostCoreRuntime.CFG_CLIENT_COMMAND_REGION), "i336: descriptor published");
            checkEq(0, mb.getInt(0L), "i336: mailbox len cleared in finally");
            byte[] after = new byte[10];
            mb.getBytes(4L, after, 0, after.length);
            for (byte b : after) {
                checkEq(0, b, "i336: mailbox bytes zeroed in finally");
            }
            // Server mailbox untouched after dispatch.
            checkEq(srvSentinel.length, frame.getInt(HostAbi.HF_STATUS_LEN), "i336: server len preserved");
            byte[] srvRead = new byte[srvSentinel.length];
            frame.getBytes(HostAbi.HF_STATUS_DATA, srvRead, 0, srvRead.length);
            checkEq("server secret", new String(srvRead, StandardCharsets.UTF_8), "i336: server data preserved");
            checkEq(0x1122L, frame.getLong(HostAbi.HF_COMBAT_LOOT_ACTOR), "i336: actor preserved");
            checkEq(0x3344L, frame.getLong(HostAbi.HF_COMBAT_LOOT_HASH), "i336: hash preserved");
            checkEq(3, frame.getByte(HostAbi.HF_COMBAT_LOOT_FLAGS), "i336: flags preserved");

            // Uncancelled command and double-slash preservation; reuses same mailbox with no extra setConfig.
            int cfgCallsBefore = be.setConfigCalls.get();
            be.nextDispatchRc = 0;
            check(!rt.dispatchClientCommand("/set stone"), "i336: uncancelled passes through");
            checkEq("/set stone", seenText[0], "i336: double-slash keeps second slash");
            checkEq(firstAddr, rt.clientCommandRegionForTest().address(), "i336: mailbox reused");
            checkEq(cfgCallsBefore, be.setConfigCalls.get(), "i336: no extra setConfig per command");

            // Negative dispatch return (error/re-entrant) never vetoes the player's command.
            be.nextDispatchRc = -1;
            check(!rt.dispatchClientCommand("help"), "i336: negative rc does not cancel");

            // Outer mailbox contents are saved and restored if pre-populated.
            byte[] outer = "outer cmd".getBytes(StandardCharsets.UTF_8);
            mb.putBytes(4L, outer, 0, outer.length);
            mb.putInt(0L, outer.length);
            be.nextDispatchRc = 0;
            check(!rt.dispatchClientCommand("inner"), "i336: inner dispatch");
            checkEq("inner", seenText[0], "i336: inner text seen");
            checkEq(outer.length, mb.getInt(0L), "i336: outer len restored");
            byte[] outerRead = new byte[outer.length];
            mb.getBytes(4L, outerRead, 0, outerRead.length);
            checkEq("outer cmd", new String(outerRead, StandardCharsets.UTF_8), "i336: outer bytes restored");
            mb.putInt(0L, 0);
            mb.fillZero(4L, outer.length);

            // Multi-byte UTF-8 truncation stays on a complete codepoint boundary (763 'a' + 2-byte U+00E9 -> 763).
            String longCmd = "a".repeat(763) + "\u00E9";
            check(!rt.dispatchClientCommand(longCmd), "i336: long utf8 dispatch");
            checkEq(763, seenText[0].getBytes(StandardCharsets.UTF_8).length, "i336: utf8 clamped on boundary");

            // Explicit suppression (used by Ui.send_chat("/...")) skips dispatch and restores on exit.
            be.nextDispatchRc = HostAbi.OUT_CANCEL_EVENT;
            int supBefore = be.dispatchedHooks.size();
            rt.enterClientCommandSuppress();
            try {
                check(!rt.dispatchClientCommand("mymod list"), "i336: suppressed send_chat skips hook");
            } finally {
                rt.exitClientCommandSuppress();
            }
            checkEq(supBefore, be.dispatchedHooks.size(), "i336: suppressed send_chat made 0 dispatches");
            check(rt.dispatchClientCommand("mymod list"), "i336: dispatch resumes after exitClientCommandSuppress");

            // Re-entrant drainClientCommands returns 0 immediately without clobbering clientCmdScratch.
            final int[] nestedCliDrain = new int[1];
            final List<String> cliOrder = new ArrayList<>();
            rt.setClientCommandListener(new HostCoreRuntime.ClientCommandListener() {
                @Override
                public void onOpenScreen(int player, int screenId, int dim, long pos64, boolean open) {}

                @Override
                public boolean onClientCommand(int opcode, int flags, byte[] payload, int offset, int length) {
                    if (opcode == HostAbi.CMD_CHAT) {
                        String before = new String(payload, offset, length, StandardCharsets.UTF_8);
                        nestedCliDrain[0] += rt.drainClientCommands();
                        String afterDrain = new String(payload, offset, length, StandardCharsets.UTF_8);
                        checkEq(before, afterDrain, "i336: clientCmdScratch intact across nested drain");
                        cliOrder.add(before);
                        return true;
                    }
                    return false;
                }
            });
            byte[] c1 = HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_CHAT, 0, "/one".getBytes(StandardCharsets.UTF_8), 0, 4);
            byte[] c2 = HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_CHAT, 0, "/two".getBytes(StandardCharsets.UTF_8), 0, 4);
            check(rt.rings().clientCmd.tryPush(c1, 0, c1.length), "i336: push c1");
            check(rt.rings().clientCmd.tryPush(c2, 0, c2.length), "i336: push c2");
            checkEq(2, rt.drainClientCommands(), "i336: drained both client cmds");
            checkEq(0, nestedCliDrain[0], "i336: nested drainClientCommands returned 0");
            check(cliOrder.equals(List.of("/one", "/two")), "i336: client cmd FIFO preserved");

            // 3. Concurrent server dispatchCommandExec and client dispatchClientCommand never clobber each other.
            frame.putInt(HostAbi.HF_STATUS_LEN, 0);
            be.nextDispatchRc = 0;
            final AtomicInteger srvOk = new AtomicInteger();
            final AtomicInteger cliOk = new AtomicInteger();
            final List<String> raceErrors = new CopyOnWriteArrayList<>();
            be.onDispatch = () -> {
                long last = be.dispatchedHooks.get(be.dispatchedHooks.size() - 1);
                if (last == HostAbi.HOOK_COMMAND_EXEC) {
                    int sl = frame.getInt(HostAbi.HF_STATUS_LEN);
                    byte[] sb = new byte[sl];
                    frame.getBytes(HostAbi.HF_STATUS_DATA, sb, 0, sl);
                    String s = new String(sb, StandardCharsets.UTF_8);
                    if (!s.startsWith("srv-")) {
                        raceErrors.add("server saw: " + s);
                    } else if (frame.getByte(HostAbi.HF_COMBAT_LOOT_FLAGS) != 2) {
                        raceErrors.add("server saw perm level: " + frame.getByte(HostAbi.HF_COMBAT_LOOT_FLAGS));
                    } else if (mb.getInt(0L) != 0) {
                        raceErrors.add("server saw non-empty client mailbox: " + mb.getInt(0L));
                    } else {
                        srvOk.incrementAndGet();
                    }
                } else if (last == HostAbi.HOOK_CLIENT_COMMAND) {
                    int cl = mb.getInt(0L);
                    byte[] cb = new byte[cl];
                    mb.getBytes(4L, cb, 0, cl);
                    String s = new String(cb, StandardCharsets.UTF_8);
                    if (!s.startsWith("cli-")) {
                        raceErrors.add("client saw: " + s);
                    } else if (frame.getInt(HostAbi.HF_STATUS_LEN) != 0) {
                        raceErrors.add("client saw non-empty server mailbox: " + frame.getInt(HostAbi.HF_STATUS_LEN));
                    } else {
                        cliOk.incrementAndGet();
                    }
                }
            };
            final int iters = 100;
            Thread tSrv = new Thread(() -> {
                for (int i = 0; i < iters; i++) {
                    rt.dispatchCommandExec(42L, 2, "/srv-" + i);
                }
            }, "i336-srv-thread");
            Thread tCli = new Thread(() -> {
                for (int i = 0; i < iters; i++) {
                    rt.dispatchClientCommand("cli-" + i);
                }
            }, "i336-cli-thread");
            tSrv.start();
            tCli.start();
            tSrv.join(10_000L);
            tCli.join(10_000L);
            check(!tSrv.isAlive() && !tCli.isAlive(), "i336: concurrent threads finished");
            check(raceErrors.isEmpty(), "i336: no cross-thread mailbox race: " + raceErrors);
            checkEq(iters, srvOk.get(), "i336: all server commands observed cleanly");
            checkEq(iters, cliOk.get(), "i336: all client commands observed cleanly");

            // Shutdown clears and unpublishes the client command mailbox.
            be.onDispatch = null;
            rt.shutdown();
            check(rt.clientCommandRegionForTest() == null, "i336: mailbox cleared on shutdown");
            checkEq("", be.configs.get(HostCoreRuntime.CFG_CLIENT_COMMAND_REGION), "i336: empty cfg on shutdown");
            check(!rt.dispatchClientCommand("mymod list"), "i336: skipped after shutdown");
        }
    }

    private static void testIssue286ClientRecipesCodecAndRegion(Path tmp) throws Exception {
        checkEq("marrow.client_recipes_region", HostCoreRuntime.CFG_CLIENT_RECIPES_REGION, "i286: cfg key");
        checkEq(0x3142_524D, RecipeBookCodec.MRB1_MAGIC, "i286: MRB1 magic");
        checkEq(24, RecipeBookCodec.MRB1_HEADER_BYTES, "i286: MRB1 header bytes");
        checkEq(32, RecipeBookCodec.RECIPE_INFO_BYTES, "i286: RecipeInfo wire bytes");

        // 1. Empty snapshot encodes a valid 24-byte header.
        byte[] empty = RecipeBookCodec.encode(List.of());
        checkEq(24, empty.length, "i286: empty MRB1 length");
        check(RecipeBookCodec.hasValidHeader(empty), "i286: empty MRB1 header valid");
        check(!RecipeBookCodec.hasValidHeader(new byte[23]), "i286: short header rejected");
        byte[] badMagic = empty.clone();
        badMagic[0] ^= 1;
        check(!RecipeBookCodec.hasValidHeader(badMagic), "i286: bad magic rejected");
        byte[] badLen = new byte[25];
        System.arraycopy(empty, 0, badLen, 0, 24);
        check(!RecipeBookCodec.hasValidHeader(badLen), "i286: trailing byte rejected");

        // 2. Large dedup (> 32 entries) skips 0L, preserves first-seen order, and caps cleanly.
        long[] many = new long[100];
        for (int i = 0; i < 100; i++) {
            many[i] = (i % 10 == 0) ? 0L : (long) ((i % 45) + 1);
        }
        long[] dedup = RecipeBookCodec.dedupHashes(many);
        check(dedup.length > 32 && dedup.length <= 45, "i286: large dedup size=" + dedup.length);
        for (int i = 0; i < dedup.length; i++) {
            check(dedup[i] != 0L, "i286: dedup skips 0L");
            for (int j = i + 1; j < dedup.length; j++) {
                check(dedup[i] != dedup[j], "i286: dedup unique");
            }
        }
        checkEq(2L, dedup[0], "i286: dedup first-seen order (i=1 -> 2)");

        // 3. Unsigned ID sorting, duplicate ID drop, invalid entry skip, non-shaped w/h zeroing,
        //    and interning of identical deduplicated ingredient slices.
        long[] planksA = new long[] { 0L, 11L, 22L, 11L };
        long[] planksB = new long[] { 11L, 22L };
        long[] stick = new long[] { 33L };
        byte[] mrb1 = RecipeBookCodec.encode(List.of(
            // Negative signed int -> 0xFFFF_FFFEu32, must sort LAST.
            new RecipeBookCodec.RecipeEntry(-2, RecipeBookCodec.KIND_SMITHING, 9, 9, 900L, 1, 800L,
                new long[][] { new long[] { 44L }, planksB, new long[0] }),
            // Shaped 2x2 with empty cell and duplicate planks.
            new RecipeBookCodec.RecipeEntry(5, RecipeBookCodec.KIND_SHAPED, 2, 2, 500L, 4, 700L,
                new long[][] { planksA, new long[0], stick, planksB }),
            // Duplicate ID 5 (must be ignored).
            new RecipeBookCodec.RecipeEntry(5, RecipeBookCodec.KIND_SHAPELESS, 0, 0, 999L, 1, 700L,
                new long[][] { stick }),
            // Invalid shaped grid mismatch (2x2 != 3) and invalid kind (must be ignored).
            new RecipeBookCodec.RecipeEntry(6, RecipeBookCodec.KIND_SHAPED, 2, 2, 600L, 1, 700L,
                new long[][] { stick, stick, stick }),
            new RecipeBookCodec.RecipeEntry(7, RecipeBookCodec.KIND_COUNT, 0, 0, 600L, 1, 700L,
                new long[][] { stick }),
            // Furnace recipe with ID 2 (must sort FIRST).
            new RecipeBookCodec.RecipeEntry(2, RecipeBookCodec.KIND_FURNACE, 3, 3, 200L, 1, 701L,
                new long[][] { stick })
        ));
        check(RecipeBookCodec.hasValidHeader(mrb1), "i286: encoded MRB1 valid header");
        int rc = Xxh64.le32(mrb1, 8);
        int ic = Xxh64.le32(mrb1, 12);
        int kc = Xxh64.le32(mrb1, 16);
        checkEq(3, rc, "i286: 3 valid unique recipes");
        checkEq(1 + 4 + 3, ic, "i286: 8 total ingredient slots");
        // Interned unique slices: [33] (1) + [11, 22] (2) + [44] (1) = 4 pooled u64s!
        checkEq(4, kc, "i286: identical ingredient slices interned to 4 items");
        checkEq(2, Xxh64.le32(mrb1, 24), "i286: sorted[0].id == 2");
        checkEq(0, mrb1[24 + 5] & 0xFF, "i286: furnace width zeroed");
        checkEq(0, mrb1[24 + 6] & 0xFF, "i286: furnace height zeroed");
        checkEq(5, Xxh64.le32(mrb1, 24 + 32), "i286: sorted[1].id == 5");
        checkEq(500L, Xxh64.le64(mrb1, 24 + 32 + 8), "i286: duplicate id kept first");
        checkEq(2, mrb1[24 + 32 + 5] & 0xFF, "i286: shaped width == 2");
        checkEq(2, mrb1[24 + 32 + 6] & 0xFF, "i286: shaped height == 2");
        checkEq(-2, Xxh64.le32(mrb1, 24 + 64), "i286: sorted[2].id == 0xFFFFFFFE (unsigned last)");
        checkEq(0, mrb1[24 + 64 + 5] & 0xFF, "i286: smithing width zeroed");
        int ingsOff = 24 + rc * 36;
        // Recipe 5 (ing_start=1): slot 0 (planksA) and slot 3 (planksB) and recipe -2 slot 1 share exact item_start!
        int p0Start = Xxh64.le32(mrb1, ingsOff + 1 * 8);
        int p0Len = Xxh64.le32(mrb1, ingsOff + 1 * 8 + 4);
        int p3Start = Xxh64.le32(mrb1, ingsOff + 4 * 8);
        int sm1Start = Xxh64.le32(mrb1, ingsOff + 6 * 8);
        checkEq(2, p0Len, "i286: planks dedup len 2");
        checkEq(p0Start, p3Start, "i286: planks interned within recipe");
        checkEq(p0Start, sm1Start, "i286: planks interned across recipes");
        checkEq(0, Xxh64.le32(mrb1, ingsOff + 2 * 8 + 4), "i286: shaped empty cell len 0");

        // 4. CAP_HUD gating, dedicated-server rejection, disconnect clear, republish, and shutdown clear.
        for (boolean dedicated : new boolean[] { true, false }) {
            MockBackend be = new MockBackend();
            HostCoreRuntime rt = new HostCoreRuntime(
                be, tmp.resolve(dedicated ? "i286-srv" : "i286-cli"), HostAbi.MC_26_4_1, true, false, dedicated
            );
            check(rt.init(0L), "i286: init dedicated=" + dedicated);
            check(!rt.hasClientRecipesRegion(), "i286: unallocated before publish");
            check(!rt.publishClientRecipesRegion(mrb1), "i286: rejected without CAP_HUD");
            rt.hostFrame().putInt(HostCoreRuntime.HF_ACTIVE_CAPS_MASK, (int) HostAbi.CAP_HUD);
            rt.syncHooksMask();
            if (dedicated) {
                check(!rt.publishClientRecipesRegion(mrb1), "i286: rejected on dedicated server");
                check(!rt.hasClientRecipesRegion(), "i286: dedicated server retains nothing");
            } else {
                check(!rt.publishClientRecipesRegion(badMagic), "i286: bad magic rejected");
                check(rt.publishClientRecipesRegion(mrb1), "i286: client publishes MRB1 with CAP_HUD");
                OffHeapRegion reg = rt.clientRecipesRegionForTest();
                check(reg != null && rt.hasClientRecipesRegion(), "i286: region retained");
                checkEq(Long.toUnsignedString(reg.address()) + ":" + mrb1.length,
                    be.configs.get(HostCoreRuntime.CFG_CLIENT_RECIPES_REGION), "i286: descriptor");
                rt.onDisconnect();
                check(!rt.hasClientRecipesRegion(), "i286: cleared on disconnect");
                checkEq("", be.configs.get(HostCoreRuntime.CFG_CLIENT_RECIPES_REGION), "i286: empty cfg on disconnect");
                // Republish after reconnect, then verify shutdown clears cleanly.
                check(rt.publishClientRecipesRegion(mrb1), "i286: republish after reconnect");
                check(rt.hasClientRecipesRegion(), "i286: retained after republish");
            }
            rt.shutdown();
            check(!rt.hasClientRecipesRegion(), "i286: released on shutdown");
            if (!dedicated) {
                checkEq("", be.configs.get(HostCoreRuntime.CFG_CLIENT_RECIPES_REGION), "i286: empty cfg on shutdown");
            }
        }
        checkEq(0x743CD49B553E7CC0L, HostAbi.ABI_SCHEMA_HASH, "i286: ABI_SCHEMA_HASH preserved");
    }

    private static void testIssue338BlockFactsOutlineShapes() {
        float[] cubeA = new float[] { 0.0f, 0.0f, 0.0f, 1.0f, 1.0f, 1.0f };
        float[] cubeB = new float[] { -0.0f, 0.0f, -0.0f, 1.0f, 1.0f, 1.0f };
        float[] slab = new float[] { 0.0f, 0.0f, 0.0f, 1.0f, 0.5f, 1.0f };
        float[] fenceCol = new float[] { 0.375f, 0.0f, 0.375f, 0.625f, 1.5f, 0.625f };
        float[] fenceOut = new float[] { 0.375f, 0.0f, 0.375f, 0.625f, 1.0f, 0.625f };
        float[] grassOut = new float[] { 0.125f, 0.0f, 0.125f, 0.875f, 0.8125f, 0.875f };
        float[] nanOut = new float[] { 0.0f, 0.0f, Float.NaN, 1.0f, 1.0f, 1.0f };
        float[] empty = new float[0];
        List<BlockFactsCodec.StateEntry> states = Arrays.asList(
            new BlockFactsCodec.StateEntry(BlockFactsCodec.BLOCK_KNOWN, 1.5f, 0, cubeA, cubeB, "minecraft:stone", true),
            new BlockFactsCodec.StateEntry(BlockFactsCodec.BLOCK_KNOWN, 2.0f, 1, slab, slab, "minecraft:stone_slab[type=bottom]", true),
            new BlockFactsCodec.StateEntry(BlockFactsCodec.BLOCK_KNOWN, 2.0f, 2, fenceCol, fenceOut, "minecraft:oak_fence", true),
            new BlockFactsCodec.StateEntry(BlockFactsCodec.BLOCK_KNOWN | BlockFactsCodec.BLOCK_SHAPE_VARIES, 0.0f, 3, empty, grassOut, "minecraft:short_grass", true),
            new BlockFactsCodec.StateEntry(BlockFactsCodec.BLOCK_KNOWN | BlockFactsCodec.BLOCK_FLUID_WATER, 100.0f, 4, null, null, "minecraft:water", true),
            new BlockFactsCodec.StateEntry(BlockFactsCodec.BLOCK_KNOWN, 1.0f, 5, cubeA, nanOut, "minecraft:custom_nan_outline", true),
            null
        );
        byte[] mbf1 = BlockFactsCodec.encodeMbf1(6, states, Map.of(Integer.valueOf(2), Integer.valueOf(3)));
        check(mbf1 != null, "i338: MBF1 encoded");
        int sc = Xxh64.le32(mbf1, 12);
        int totalBoxes = Xxh64.le32(mbf1, 20);
        int defCount = Xxh64.le32(mbf1, 24);
        int modCount = Xxh64.le32(mbf1, 28);
        int nameBytes = Xxh64.le32(mbf1, 32);
        int indexCap = Xxh64.le32(mbf1, 36);
        checkEq(7, sc, "i338: state_count");
        checkEq(5, totalBoxes, "i338: shared pool deduplicates cube/slab and stores fenceCol/fenceOut/grassOut");
        checkEq(1, defCount, "i338: default_count for stone_slab");
        checkEq(1, modCount, "i338: mod_count");
        checkEq(BlockFactsCodec.MBF1_FLAG_HAS_OUTLINES, Xxh64.le32(mbf1, 40), "i338: MBF1_FLAG_HAS_OUTLINES");
        checkEq(0, Xxh64.le32(mbf1, 44), "i338: reserved=0");

        int factsOff = BlockFactsCodec.MBF1_HEADER_BYTES;
        int boxesOff = factsOff + sc * 16 + sc * 4;
        int spansOff = boxesOff + totalBoxes * 24;
        int defaultsOff = spansOff + sc * 8;
        int modOff = defaultsOff + defCount * 12;
        int indexOff = modOff + modCount * 8;
        int outlinesOff = indexOff + indexCap * 4;
        int namesOff = outlinesOff + sc * 8;
        checkEq(mbf1.length, namesOff + nameBytes, "i338: exact MBF1 total length with outlines");
        checkEq(0, outlinesOff & 3, "i338: outlines section 4-byte aligned");

        // stone: outline shares box 0 with collision (cubeB -0.0f normalized to cubeA).
        checkEq(0, Xxh64.le32(mbf1, factsOff + 8), "i338: stone col first_box");
        checkEq(1, Xxh64.le32(mbf1, factsOff + 12), "i338: stone col box_count");
        checkEq(0, Xxh64.le32(mbf1, outlinesOff), "i338: stone outline shares box 0");
        checkEq(1, Xxh64.le32(mbf1, outlinesOff + 4), "i338: stone outline box_count");
        // stone_slab: outline shares box 1 with collision.
        checkEq(1, Xxh64.le32(mbf1, outlinesOff + 1 * 8), "i338: slab outline first_box");
        checkEq(1, Xxh64.le32(mbf1, outlinesOff + 1 * 8 + 4), "i338: slab outline box_count");
        // oak_fence: collision box 2 (maxY=1.5), outline box 3 (maxY=1.0).
        checkEq(2, Xxh64.le32(mbf1, factsOff + 2 * 16 + 8), "i338: fence col first_box");
        checkEq(3, Xxh64.le32(mbf1, outlinesOff + 2 * 8), "i338: fence outline first_box");
        checkEq(1, Xxh64.le32(mbf1, outlinesOff + 2 * 8 + 4), "i338: fence outline box_count");
        checkEq(Float.floatToRawIntBits(1.5f), Xxh64.le32(mbf1, boxesOff + 2 * 24 + 16), "i338: fence col maxY=1.5");
        checkEq(Float.floatToRawIntBits(1.0f), Xxh64.le32(mbf1, boxesOff + 3 * 24 + 16), "i338: fence outline maxY=1.0");
        // short_grass: collision empty, outline box 4.
        checkEq(0, Xxh64.le32(mbf1, factsOff + 3 * 16 + 12), "i338: grass col empty");
        checkEq(4, Xxh64.le32(mbf1, outlinesOff + 3 * 8), "i338: grass outline first_box");
        checkEq(1, Xxh64.le32(mbf1, outlinesOff + 3 * 8 + 4), "i338: grass outline box_count");
        // water: both empty.
        checkEq(0, Xxh64.le32(mbf1, outlinesOff + 4 * 8 + 4), "i338: water outline empty");
        // NaN outline: sets BLOCK_SHAPE_VARIES, preserves valid collision box 0, drops outline.
        checkEq(BlockFactsCodec.BLOCK_KNOWN | BlockFactsCodec.BLOCK_SHAPE_VARIES,
            Xxh64.le32(mbf1, factsOff + 5 * 16), "i338: NaN outline sets BLOCK_SHAPE_VARIES");
        checkEq(0, Xxh64.le32(mbf1, factsOff + 5 * 16 + 8), "i338: NaN outline keeps col first_box");
        checkEq(1, Xxh64.le32(mbf1, factsOff + 5 * 16 + 12), "i338: NaN outline keeps col box_count");
        checkEq(0, Xxh64.le32(mbf1, outlinesOff + 5 * 8 + 4), "i338: NaN outline dropped");
        // null state: zero outline span.
        checkEq(0, Xxh64.le32(mbf1, outlinesOff + 6 * 8), "i338: null outline first_box=0");
        checkEq(0, Xxh64.le32(mbf1, outlinesOff + 6 * 8 + 4), "i338: null outline box_count=0");

        // Name pool and Xxh64 name_index remain aligned after outlines section.
        int gOff = Xxh64.le32(mbf1, spansOff + 3 * 8);
        int gLen = Xxh64.le32(mbf1, spansOff + 3 * 8 + 4);
        String gName = new String(mbf1, namesOff + gOff, gLen, java.nio.charset.StandardCharsets.UTF_8);
        checkEq("minecraft:short_grass", gName, "i338: grass name after outlines section");
        long gh = Xxh64.hash(mbf1, namesOff + gOff, gLen, 0L);
        int mask = indexCap - 1;
        int slot = (int) (gh & mask);
        boolean found = false;
        for (int probe = 0; probe < indexCap; probe++) {
            int v = Xxh64.le32(mbf1, indexOff + slot * 4);
            if (v == BlockFactsCodec.MBF1_INDEX_EMPTY) {
                break;
            }
            if (v == 3) {
                found = true;
                break;
            }
            slot = (slot + 1) & mask;
        }
        check(found, "i338: name_index locates short_grass after outlines section");
    }

    private static void testIssue228BlockFactsAndToolTableRegions(Path tmp) throws Exception {
        // 1. MBF1 encoding: box dedup (including -0.0f normalization), non-finite guards,
        // shared-prefix default entries, sorted mod_map filtering, and Xxh64 name index.
        float[] cubeA = new float[] { 0.0f, 0.0f, 0.0f, 1.0f, 1.0f, 1.0f };
        float[] cubeB = new float[] { -0.0f, 0.0f, -0.0f, 1.0f, 1.0f, 1.0f };
        float[] nanBox = new float[] { 0.0f, Float.NaN, 0.0f, 1.0f, 1.0f, 1.0f };
        List<BlockFactsCodec.StateEntry> states = Arrays.asList(
            new BlockFactsCodec.StateEntry(BlockFactsCodec.BLOCK_KNOWN | BlockFactsCodec.BLOCK_REPLACEABLE, 0.0f, 0, null, "minecraft:air", true),
            new BlockFactsCodec.StateEntry(BlockFactsCodec.BLOCK_KNOWN | BlockFactsCodec.BLOCK_NEEDS_TOOL, 1.5f, 1, cubeA, "minecraft:stone", true),
            new BlockFactsCodec.StateEntry(BlockFactsCodec.BLOCK_KNOWN, Float.POSITIVE_INFINITY, 2, cubeB, "minecraft:bedrock", true),
            new BlockFactsCodec.StateEntry(BlockFactsCodec.BLOCK_KNOWN, 2.0f, 3, nanBox, "minecraft:oak_stairs[facing=north,half=bottom]", true),
            null
        );
        Map<Integer, Integer> modMap = new LinkedHashMap<>();
        modMap.put(Integer.valueOf(7), Integer.valueOf(3));
        modMap.put(Integer.valueOf(0), Integer.valueOf(1));
        modMap.put(Integer.valueOf(-1), Integer.valueOf(1)); // rejected
        modMap.put(Integer.valueOf(9), Integer.valueOf(99)); // rejected (out of range)
        byte[] mbf1 = BlockFactsCodec.encodeMbf1(4, states, modMap);
        check(mbf1 != null && mbf1.length >= BlockFactsCodec.MBF1_HEADER_BYTES, "i228: MBF1 encoded");
        checkEq(BlockFactsCodec.MBF1_MAGIC, Xxh64.le32(mbf1, 0), "i228: MBF1 magic");
        checkEq(1, Xxh64.le32(mbf1, 4), "i228: MBF1 version");
        checkEq(mbf1.length, Xxh64.le32(mbf1, 8), "i228: MBF1 total_bytes");
        checkEq(5, Xxh64.le32(mbf1, 12), "i228: MBF1 state_count");
        checkEq(4, Xxh64.le32(mbf1, 16), "i228: MBF1 block_count");
        checkEq(1, Xxh64.le32(mbf1, 20), "i228: MBF1 deduplicates cubeA and cubeB (-0.0f)");
        checkEq(1, Xxh64.le32(mbf1, 24), "i228: MBF1 default_count for oak_stairs");
        checkEq(2, Xxh64.le32(mbf1, 28), "i228: MBF1 mod_map filters invalid entries");
        int indexCap = Xxh64.le32(mbf1, 36);
        check(indexCap >= 10 && (indexCap & (indexCap - 1)) == 0, "i228: MBF1 index_cap power of two");
        checkEq(BlockFactsCodec.MBF1_FLAG_HAS_OUTLINES, Xxh64.le32(mbf1, 40), "i228: MBF1 outline flag set");
        checkEq(0, Xxh64.le32(mbf1, 44), "i228: MBF1 reserved zero");
        // State 2 (+Inf hardness -> -1.0f, shares first_box=0).
        checkEq(Float.floatToRawIntBits(-1.0f), Xxh64.le32(mbf1, 48 + 2 * 16 + 4), "i228: +Inf hardness -> -1.0f");
        checkEq(0, Xxh64.le32(mbf1, 48 + 2 * 16 + 8), "i228: bedrock shares box 0");
        // State 3 (NaN box -> BLOCK_SHAPE_VARIES, box_count=0).
        checkEq(BlockFactsCodec.BLOCK_KNOWN | BlockFactsCodec.BLOCK_SHAPE_VARIES, Xxh64.le32(mbf1, 48 + 3 * 16), "i228: NaN box sets BLOCK_SHAPE_VARIES");
        checkEq(0, Xxh64.le32(mbf1, 48 + 3 * 16 + 12), "i228: NaN box dropped");
        // State 4 (null -> flags=0).
        checkEq(0, Xxh64.le32(mbf1, 48 + 4 * 16), "i228: null state flags=0");
        // mod_map sorted ascending (0 -> 1, 7 -> 3).
        int modOff = 48 + 5 * 16 + 5 * 4 + 1 * 24 + 5 * 8 + 1 * 12;
        checkEq(0, Xxh64.le32(mbf1, modOff), "i228: mod_map[0].defIdx");
        checkEq(1, Xxh64.le32(mbf1, modOff + 4), "i228: mod_map[0].stateId");
        checkEq(7, Xxh64.le32(mbf1, modOff + 8), "i228: mod_map[1].defIdx");
        checkEq(3, Xxh64.le32(mbf1, modOff + 12), "i228: mod_map[1].stateId");

        // 2. MTL1 encoding: unsigned sort, duplicate dedup, bitset dedup + trailing bit mask.
        long hi = 0xF000_0000_0000_0001L;
        long lo = 0x0000_0000_0000_0010L;
        long[] bitsA = new long[] { 0b10L | (1L << 60) }; // bit 60 must be masked off for blockCount=4
        long[] bitsB = new long[] { 0b10L };
        byte[] mtl1 = BlockFactsCodec.encodeMtl1(4, Arrays.asList(
            new BlockFactsCodec.ToolItemEntry(hi, 1.0f, true, List.of(
                new BlockFactsCodec.ToolRuleEntry(bitsA, true, 8.0f, true, true))),
            new BlockFactsCodec.ToolItemEntry(lo, 1.0f, false, List.of(
                new BlockFactsCodec.ToolRuleEntry(bitsB, true, 2.0f, true, false))),
            new BlockFactsCodec.ToolItemEntry(lo, 9.0f, true, List.of()), // duplicate skipped
            new BlockFactsCodec.ToolItemEntry(0L, 1.0f, true, List.of())  // zero hash skipped
        ));
        check(mtl1 != null, "i228: MTL1 encoded");
        checkEq(BlockFactsCodec.MTL1_MAGIC, Xxh64.le32(mtl1, 0), "i228: MTL1 magic");
        checkEq(2, Xxh64.le32(mtl1, 20), "i228: MTL1 item_count");
        checkEq(2, Xxh64.le32(mtl1, 24), "i228: MTL1 rule_count");
        checkEq(1, Xxh64.le32(mtl1, 28), "i228: MTL1 bitset dedup after mask");
        checkEq(lo, Xxh64.le64(mtl1, 32), "i228: MTL1 unsigned sort puts lo first");
        checkEq(hi, Xxh64.le64(mtl1, 56), "i228: MTL1 unsigned sort puts hi second");
        checkEq(0b10L, Xxh64.le64(mtl1, 32 + 2 * 24 + 2 * 12), "i228: MTL1 trailing bits masked");

        // 3. MEM1 player mining encoders.
        byte[] mb = new byte[64];
        checkEq(0, PlayerInvSync.encodePlayerMiningEntryHeader(mb, 0, 1L, Float.NaN, 1.0f, 0), "i228: NaN baseEff rejected");
        checkEq(0, PlayerInvSync.encodePlayerMiningEntryHeader(mb, 0, 1L, 0.0f, 1.0f, 43), "i228: overrideCount>42 rejected");
        checkEq(20, PlayerInvSync.encodePlayerMiningEntryHeader(mb, 0, 42L, 1.5f, 2.0f, 1), "i228: mining header 20B");
        checkEq(0, PlayerInvSync.encodePlayerMiningSlot(mb, 20, 42, 26.0f, 1.0f), "i228: slot 42 rejected");
        checkEq(12, PlayerInvSync.encodePlayerMiningSlot(mb, 20, 3, 26.0f, 1.25f), "i228: mining slot 12B");
        checkEq(42L, Xxh64.le64(mb, 0), "i228: mining eid");
        checkEq(3, mb[20] & 0xFF, "i228: mining slot idx");
        checkEq(Float.floatToRawIntBits(26.0f), Xxh64.le32(mb, 24), "i228: mining slot eff");
        checkEq(Float.floatToRawIntBits(1.25f), Xxh64.le32(mb, 28), "i228: mining slot speed");

        // 4. Publish + republish + shutdown clear on BOTH dedicated server and client runtimes.
        for (boolean dedicated : new boolean[] { true, false }) {
            MockBackend be = new MockBackend();
            HostCoreRuntime rt = new HostCoreRuntime(be, tmp.resolve(dedicated ? "i228-srv" : "i228-cli"), HostAbi.MC_26_4_1, dedicated, false, true);
            check(rt.init(0L), "i228: init dedicated=" + dedicated);
            check(!rt.publishBlockFactsRegion(new byte[16]), "i228: truncated MBF1 rejected");
            check(!rt.publishToolTableRegion(new byte[8]), "i228: truncated MTL1 rejected");
            check(rt.publishBlockFactsRegion(mbf1), "i228: publishBlockFactsRegion dedicated=" + dedicated);
            check(rt.publishToolTableRegion(mtl1), "i228: publishToolTableRegion dedicated=" + dedicated);
            OffHeapRegion bfReg = rt.blockFactsRegionForTest();
            OffHeapRegion ttReg = rt.toolTableRegionForTest();
            check(bfReg != null && ttReg != null, "i228: regions retained");
            checkEq(Long.toUnsignedString(bfReg.address()) + ":" + mbf1.length,
                be.configs.get(HostCoreRuntime.CFG_BLOCK_FACTS_REGION), "i228: MBF1 descriptor");
            checkEq(Long.toUnsignedString(ttReg.address()) + ":" + mtl1.length,
                be.configs.get(HostCoreRuntime.CFG_TOOL_TABLE_REGION), "i228: MTL1 descriptor");
            // Republish replaces region cleanly.
            check(rt.publishToolTableRegion(mtl1), "i228: republish MTL1");
            rt.shutdown();
            checkEq("", be.configs.get(HostCoreRuntime.CFG_BLOCK_FACTS_REGION), "i228: MBF1 cleared on shutdown");
            checkEq("", be.configs.get(HostCoreRuntime.CFG_TOOL_TABLE_REGION), "i228: MTL1 cleared on shutdown");
            check(rt.blockFactsRegionForTest() == null && rt.toolTableRegionForTest() == null, "i228: regions released");
        }
        checkEq(0x743CD49B553E7CC0L, HostAbi.ABI_SCHEMA_HASH, "i228: ABI_SCHEMA_HASH preserved");
    }

    private static void testIssue200Mem1PlayerVitalsAndEffectsEncoding() {
        byte[] buf = new byte[256];
        checkEq(0, PlayerInvSync.encodePlayerVitalsRecord(
            null, 0, 1L, 20f, 20f, 0f, 20, 5f, 300, 300, 0,
            0, 0, 0, 0, 0, 0L, 0, 0, 0, 0, 0, 0, 0, 255, 0L), "vitals null dst rejected");
        checkEq(0, PlayerInvSync.encodePlayerVitalsRecord(
            buf, -1, 1L, 20f, 20f, 0f, 20, 5f, 300, 300, 0,
            0, 0, 0, 0, 0, 0L, 0, 0, 0, 0, 0, 0, 0, 255, 0L), "vitals negative off rejected");
        checkEq(0, PlayerInvSync.encodePlayerVitalsRecord(
            new byte[127], 0, 1L, 20f, 20f, 0f, 20, 5f, 300, 300, 0,
            0, 0, 0, 0, 0, 0L, 0, 0, 0, 0, 0, 0, 0, 255, 0L), "vitals undersized dst rejected");

        long eid = (1L << 32) | 7L;
        long veh = (1L << 32) | 55L;
        long hitEnt = (1L << 32) | 99L;
        int flags = PlayerInvSync.PLAYER_FLAG_ON_GROUND
            | PlayerInvSync.PLAYER_FLAG_SNEAKING
            | PlayerInvSync.PLAYER_FLAG_JUMPING;
        int w = PlayerInvSync.encodePlayerVitalsRecord(
            buf, 4, eid, 14.5f, 20.0f, 2.5f, 17, 3.25f, -15, 300, 12,
            0.25, -0.5, 0.75, flags, 2, veh,
            PlayerInvSync.TARGET_BLOCK, 10.5, 64.0, -3.5, 10, 63, -4, 1, hitEnt);
        checkEq(128, w, "vitals record is 128 bytes");
        checkEq(eid, Xxh64.le64(buf, 4), "vitals entity_id");
        int p = 12;
        checkEq(Float.floatToRawIntBits(14.5f), Xxh64.le32(buf, p), "vitals health");
        checkEq(Float.floatToRawIntBits(20.0f), Xxh64.le32(buf, p + 4), "vitals max_health");
        checkEq(Float.floatToRawIntBits(2.5f), Xxh64.le32(buf, p + 8), "vitals absorption");
        checkEq(17, Xxh64.le32(buf, p + 12), "vitals food");
        checkEq(Float.floatToRawIntBits(3.25f), Xxh64.le32(buf, p + 16), "vitals saturation");
        checkEq(-15, Xxh64.le32(buf, p + 20), "vitals air signed");
        checkEq(300, Xxh64.le32(buf, p + 24), "vitals max_air");
        checkEq(12, Xxh64.le32(buf, p + 28), "vitals armor");
        checkEq(Double.doubleToRawLongBits(0.25), Xxh64.le64(buf, p + 32), "vitals vx");
        checkEq(Double.doubleToRawLongBits(-0.5), Xxh64.le64(buf, p + 40), "vitals vy");
        checkEq(Double.doubleToRawLongBits(0.75), Xxh64.le64(buf, p + 48), "vitals vz");
        checkEq(flags, Xxh64.le32(buf, p + 56), "vitals flags");
        checkEq(2, buf[p + 60] & 0xFF, "vitals game_mode");
        checkEq(PlayerInvSync.TARGET_BLOCK, buf[p + 61] & 0xFF, "vitals target_kind");
        checkEq(1, buf[p + 62] & 0xFF, "vitals target_face");
        checkEq(0, buf[p + 63] & 0xFF, "vitals pad");
        checkEq(veh, Xxh64.le64(buf, p + 64), "vitals vehicle");
        checkEq(Double.doubleToRawLongBits(10.5), Xxh64.le64(buf, p + 72), "vitals target_x");
        checkEq(Double.doubleToRawLongBits(64.0), Xxh64.le64(buf, p + 80), "vitals target_y");
        checkEq(Double.doubleToRawLongBits(-3.5), Xxh64.le64(buf, p + 88), "vitals target_z");
        checkEq(10, Xxh64.le32(buf, p + 96), "vitals target_bx");
        checkEq(63, Xxh64.le32(buf, p + 100), "vitals target_by");
        checkEq(-4, Xxh64.le32(buf, p + 104), "vitals target_bz");
        checkEq(0, Xxh64.le32(buf, p + 108), "vitals pad2");
        checkEq(hitEnt, Xxh64.le64(buf, p + 112), "vitals target_entity");

        // Clamping and normalization of out-of-range fields.
        checkEq(128, PlayerInvSync.encodePlayerVitalsRecord(
            buf, 0, eid, 1f, 20f, 0f, -5, 0f, 0, 300, -3,
            0, 0, 0, 0, 99, 0L, 7, 0, 0, 0, 0, 0, 0, 9, 0L), "vitals norm write");
        checkEq(0, Xxh64.le32(buf, 8 + 12), "negative food clamped to 0");
        checkEq(0, Xxh64.le32(buf, 8 + 28), "negative armor clamped to 0");
        checkEq(PlayerInvSync.GAME_MODE_UNKNOWN, buf[8 + 60] & 0xFF, "unknown game_mode normalized");
        checkEq(PlayerInvSync.TARGET_NONE, buf[8 + 61] & 0xFF, "unknown target_kind normalized");
        checkEq(PlayerInvSync.FACE_NONE, buf[8 + 62] & 0xFF, "unknown target_face normalized");

        // Effects entry header and record encoding.
        checkEq(0, PlayerInvSync.encodePlayerEffectsEntryHeader(buf, 0, eid, -1), "negative eff count rejected");
        checkEq(0, PlayerInvSync.encodePlayerEffectsEntryHeader(buf, 0, eid, 65), "over-cap eff count rejected");
        checkEq(0, PlayerInvSync.encodePlayerEffectsEntryHeader(new byte[11], 0, eid, 0), "undersized eff hdr rejected");
        checkEq(12, PlayerInvSync.encodePlayerEffectsEntryHeader(buf, 0, eid, 64), "max 64 eff hdr ok");
        checkEq(eid, Xxh64.le64(buf, 0), "eff hdr entity_id");
        checkEq(64, (buf[8] & 0xFF) | ((buf[9] & 0xFF) << 8), "eff hdr count");
        checkEq(0, (buf[10] & 0xFF) | ((buf[11] & 0xFF) << 8), "eff hdr pad");

        long speedHash = Xxh64.hash("minecraft:speed", 0L);
        checkEq(0, PlayerInvSync.encodePlayerEffect(new byte[15], 0, speedHash, 0, -1), "undersized eff rejected");
        checkEq(16, PlayerInvSync.encodePlayerEffect(buf, 12, speedHash, -2, -1), "eff encode ok");
        checkEq(speedHash, Xxh64.le64(buf, 12), "eff hash");
        checkEq(0, Xxh64.le32(buf, 20), "negative amplifier clamped to 0");
        checkEq(-1, Xxh64.le32(buf, 24), "infinite duration -1 preserved");
    }

    private static void testIssue193Mem1PlayerNameEncoding() {
        byte[] buf = new byte[128];
        checkEq(0, PlayerInvSync.encodePlayerName("Steve", null, 0), "null dst rejected");
        checkEq(0, PlayerInvSync.encodePlayerName("Steve", buf, -1), "negative off rejected");
        checkEq(0, PlayerInvSync.encodePlayerName("Steve", buf, buf.length), "oob off rejected");
        checkEq(0, PlayerInvSync.encodePlayerName("Steve", new byte[5], 0), "undersized dst rejected");

        checkEq(1, PlayerInvSync.encodePlayerName(null, buf, 0), "null name encodes empty");
        checkEq(0, buf[0] & 0xFF, "null name len is 0");
        checkEq(1, PlayerInvSync.encodePlayerName("", buf, 3), "empty name encodes 1 byte");
        checkEq(0, buf[3] & 0xFF, "empty name len is 0");

        int w = PlayerInvSync.encodePlayerName("Alex_42", buf, 10);
        checkEq(8, w, "ASCII name encodes 1 + 7 bytes");
        checkEq(7, buf[10] & 0xFF, "ASCII name len is 7");
        checkEq("Alex_42", new String(buf, 11, 7, StandardCharsets.UTF_8), "ASCII name round-trip");

        String exact64 = "a".repeat(64);
        checkEq(65, PlayerInvSync.encodePlayerName(exact64, buf, 0), "64-byte name fits exactly");
        checkEq(64, buf[0] & 0xFF, "64-byte name len is 64");
        checkEq(exact64, new String(buf, 1, 64, StandardCharsets.UTF_8), "64-byte name round-trip");

        // 62 ASCII bytes + 4-byte emoji (U+1F525) must clamp cleanly to 62 bytes.
        String overEmoji = "b".repeat(62) + "\uD83D\uDD25";
        checkEq(63, PlayerInvSync.encodePlayerName(overEmoji, buf, 0), "emoji at boundary clamped");
        checkEq(62, buf[0] & 0xFF, "emoji clamped len is 62");
        checkEq("b".repeat(62), new String(buf, 1, 62, StandardCharsets.UTF_8), "emoji clamped prefix intact");

        // Lone UTF-16 surrogates are stripped.
        String lone = "St\uD800eve\uDC00";
        checkEq(6, PlayerInvSync.encodePlayerName(lone, buf, 0), "lone surrogates stripped");
        checkEq("Steve", new String(buf, 1, 5, StandardCharsets.UTF_8), "sanitized name matches");
    }

    private static void testIssue155LiveSdkHostBridges(Path tmp) throws Exception {
        // 1. Host service capability masks for dedicated, remote client-only, and integrated hosts.
        checkEq(0x1079DL, HostCoreRuntime.computeHostServiceCapsMask(true, false), "dedicated server excludes client-only SVC bits");
        checkEq(0x1079DL, HostCoreRuntime.computeHostServiceCapsMask(true, true), "dedicated server ignores hasLocalServer");
        checkEq(0x1FEEFL, HostCoreRuntime.computeHostServiceCapsMask(false, false), "remote client excludes Admin and WorldWrite");
        checkEq(0x1FFFFL, HostCoreRuntime.computeHostServiceCapsMask(false, true), "integrated host advertises SVC_ALL_MASK");

        MockBackend srvBackend = new MockBackend();
        HostCoreRuntime srvRt = new HostCoreRuntime(srvBackend, tmp.resolve("i155-srv"), HostAbi.MC_26_4_1, true, false, true);
        try {
            check(srvRt.init(0L), "i155 dedicated init succeeds");
            checkEq(Long.toUnsignedString(HostCoreRuntime.SVC_DEDICATED_SERVER_MASK),
                srvBackend.configs.get(HostCoreRuntime.CFG_HOST_SVC_CAPS_MASK),
                "dedicated init publishes 0x1079D host_svc_caps_mask");
            int callsBefore = srvBackend.setConfigCalls.get();
            check(srvRt.publishHostServiceCapsMask(HostCoreRuntime.SVC_DEDICATED_SERVER_MASK), "repeat publish returns true");
            checkEq(callsBefore, srvBackend.setConfigCalls.get(), "repeat publish skips redundant setConfig");
            check(!srvRt.publishHostServiceCapsMask(1L << 20), "out-of-range SVC bit rejected");
            check(srvRt.publishHostServiceCapsMask(HostCoreRuntime.SVC_CLIENT_REMOTE_MASK), "mask transition accepted");
            checkEq(Long.toUnsignedString(HostCoreRuntime.SVC_CLIENT_REMOTE_MASK),
                srvBackend.configs.get(HostCoreRuntime.CFG_HOST_SVC_CAPS_MASK),
                "updated mask forwarded to backend");

            // 2. Emitted redstone table clamping, clearing, and MRS1 sideband ring roundtrip.
            checkEq(0, srvRt.getEmittedRedstone(0, 1, 64, 2), "emitted redstone defaults to 0");
            checkEq(0, srvRt.setEmittedRedstone(0, 1, 64, 2, 22), "first set returns prev 0");
            checkEq(15, srvRt.getEmittedRedstone(0, 1, 64, 2), "emitted redstone clamps to 15");
            checkEq(0, srvRt.getEmittedRedstone(-1, 1, 64, 2), "emitted redstone is dimension-scoped");
            checkEq(15, srvRt.setEmittedRedstone(0, 1, 64, 2, 0), "clearing returns prev 15");
            checkEq(0, srvRt.getEmittedRedstone(0, 1, 64, 2), "cleared redstone reads 0");

            OffHeapRegion mirrorReg = srvRt.redstoneMirrorRing();
            OffHeapRegion actionReg = srvRt.redstoneActionRing();
            check(mirrorReg != null && actionReg != null, "redstone sideband rings allocated");
            check(srvBackend.configs.get(HostCoreRuntime.CFG_REDSTONE_MIRROR_RING) != null, "redstone mirror ring cfg published");
            check(srvBackend.configs.get(HostCoreRuntime.CFG_REDSTONE_ACTION_RING) != null, "redstone action ring cfg published");

            // 2b. Audio/Mic MAU1/MAM1 sideband rings, codec, headless guard, and WAV fixture parser (#192).
            check(!AudioBridgeCodec.canUseRealAudioDevice(true, false), "headless blocks real audio device");
            check(!AudioBridgeCodec.canUseRealAudioDevice(false, true), "dedicated server blocks real audio device");
            check(!AudioBridgeCodec.canUseRealAudioDevice(true, true), "headless dedicated blocks real audio device");
            check(AudioBridgeCodec.canUseRealAudioDevice(false, false), "interactive client allows real audio device");
            checkEq(0, Float.compare(2.0f, AudioBridgeCodec.effectiveGain(10.0f, 0.5f)), "effectiveGain clamps and scales by MASTER*VOICE");
            checkEq(0, Float.compare(0.0f, AudioBridgeCodec.effectiveGain(Float.NaN, 1.0f)), "effectiveGain rejects NaN");

            OffHeapRegion amReg = srvRt.audioMirrorRing();
            OffHeapRegion acReg = srvRt.audioCmdRing();
            check(amReg != null && acReg != null, "audio sideband rings allocated");
            check(srvBackend.configs.get(HostCoreRuntime.CFG_AUDIO_MIRROR_RING) != null, "audio mirror ring cfg published");
            check(srvBackend.configs.get(HostCoreRuntime.CFG_AUDIO_CMD_RING) != null, "audio cmd ring cfg published");

            byte[] mbuf = new byte[AudioBridgeCodec.MAM1_MAX_RECORD_BYTES];
            int plen = AudioBridgeCodec.encodeStreamProgress(mbuf, 7, 4800L);
            checkEq(20, plen, "MAM1_OP_STREAM_PROGRESS len");
            check(srvRt.publishAudioMirrorRecord(mbuf, 0, plen), "publish MAM1 stream progress");
            int dlen = AudioBridgeCodec.encodeMicDevices(mbuf, java.util.List.of("Mic A", "Mic B"));
            check(dlen > 12 && srvRt.publishAudioMirrorRecord(mbuf, 0, dlen), "publish MAM1 mic devices");
            short[] samplePcm = new short[] { 100, -200, Short.MAX_VALUE, Short.MIN_VALUE };
            int pcmLen = AudioBridgeCodec.encodeMicPcm(mbuf, samplePcm, 0, samplePcm.length);
            checkEq(20, pcmLen, "MAM1_OP_MIC_PCM len");
            check(srvRt.publishAudioMirrorRecord(mbuf, 0, pcmLen), "publish MAM1 mic pcm");
            DualSpscRing amView = DualSpscRing.attach(amReg);
            byte[] amOut = new byte[128];
            checkEq(20, amView.tryPop(amOut), "pop MAM1 progress");
            checkEq(AudioBridgeCodec.MAM1_MAGIC, AudioBridgeCodec.getLe32(amOut, 0), "MAM1 magic");
            checkEq(7, AudioBridgeCodec.getLe32(amOut, 8), "MAM1 progress streamId");
            checkEq(4800L, AudioBridgeCodec.getLe64(amOut, 12), "MAM1 progress playedTotal");
            checkEq(dlen, amView.tryPop(amOut), "pop MAM1 devices");
            checkEq(2, AudioBridgeCodec.getLe32(amOut, 8), "MAM1 device count");
            checkEq(20, amView.tryPop(amOut), "pop MAM1 pcm");

            DualSpscRing acView = DualSpscRing.attach(acReg);
            byte[] wcmd = new byte[20];
            AudioBridgeCodec.putLe32(wcmd, 0, AudioBridgeCodec.MAU1_MAGIC);
            AudioBridgeCodec.putLe32(wcmd, 4, AudioBridgeCodec.MAU1_OP_STREAM_WRITE);
            AudioBridgeCodec.putLe32(wcmd, 8, 9);
            AudioBridgeCodec.putLe32(wcmd, 12, 2);
            wcmd[16] = (byte) 0x00; wcmd[17] = (byte) 0x80; // -32768
            wcmd[18] = (byte) 0xFF; wcmd[19] = (byte) 0x7F; // 32767
            check(acView.tryPush(wcmd, 0, wcmd.length), "push MAU1 write");
            byte[] acOut = new byte[AudioBridgeCodec.MAU1_MAX_RECORD_BYTES];
            int gotCmd = srvRt.pollAudioCommand(acOut);
            checkEq(20, gotCmd, "poll MAU1 write");
            AudioBridgeCodec.Command dec = AudioBridgeCodec.decodeCommand(acOut, gotCmd);
            check(dec != null && dec.op() == AudioBridgeCodec.MAU1_OP_STREAM_WRITE && dec.streamId() == 9, "decode MAU1 write");
            check(dec.pcm().length == 2 && dec.pcm()[0] == Short.MIN_VALUE && dec.pcm()[1] == Short.MAX_VALUE, "decode MAU1 PCM16");

            byte[] badPlace = new byte[44];
            AudioBridgeCodec.putLe32(badPlace, 0, AudioBridgeCodec.MAU1_MAGIC);
            AudioBridgeCodec.putLe32(badPlace, 4, AudioBridgeCodec.MAU1_OP_STREAM_PLACE);
            AudioBridgeCodec.putLe32(badPlace, 8, 9);
            AudioBridgeCodec.putLe64(badPlace, 12, Double.doubleToRawLongBits(Double.NaN));
            check(AudioBridgeCodec.decodeCommand(badPlace, 44) == null, "MAU1 place rejects NaN");

            byte[] spread = new byte[20];
            AudioBridgeCodec.putLe32(spread, 0, AudioBridgeCodec.MAU1_MAGIC);
            AudioBridgeCodec.putLe32(spread, 4, AudioBridgeCodec.MAU1_OP_STREAM_SPREAD);
            AudioBridgeCodec.putLe32(spread, 8, 9);
            AudioBridgeCodec.putLe32(spread, 12, Float.floatToRawIntBits(500.0f));
            AudioBridgeCodec.Command wide = AudioBridgeCodec.decodeCommand(spread, 16);
            check(wide != null && wide.streamId() == 9 && wide.spread() == AudioBridgeCodec.MAX_SPREAD, "MAU1 spread clamps high");
            AudioBridgeCodec.putLe32(spread, 12, Float.floatToRawIntBits(-10.0f));
            AudioBridgeCodec.Command negSpread = AudioBridgeCodec.decodeCommand(spread, 16);
            check(negSpread != null && Float.floatToRawIntBits(negSpread.spread()) == 0, "MAU1 spread clamps negative to +0.0");
            AudioBridgeCodec.putLe32(spread, 12, Float.floatToRawIntBits(-0.0f));
            AudioBridgeCodec.Command negZero = AudioBridgeCodec.decodeCommand(spread, 16);
            check(negZero != null && Float.floatToRawIntBits(negZero.spread()) == 0, "MAU1 spread normalizes -0.0 to +0.0");
            check(AudioBridgeCodec.decodeCommand(spread, 12) == null, "MAU1 spread rejects a short record");
            check(AudioBridgeCodec.decodeCommand(spread, 20) == null, "MAU1 spread rejects a long record");
            AudioBridgeCodec.putLe32(spread, 8, 0);
            check(AudioBridgeCodec.decodeCommand(spread, 16) == null, "MAU1 spread rejects streamId 0");
            AudioBridgeCodec.putLe32(spread, 8, 9);
            AudioBridgeCodec.putLe32(spread, 12, Float.floatToRawIntBits(Float.NaN));
            check(AudioBridgeCodec.decodeCommand(spread, 16) == null, "MAU1 spread rejects NaN");
            AudioBridgeCodec.putLe32(spread, 12, Float.floatToRawIntBits(Float.POSITIVE_INFINITY));
            check(AudioBridgeCodec.decodeCommand(spread, 16) == null, "MAU1 spread rejects +Inf");
            AudioBridgeCodec.putLe32(spread, 12, Float.floatToRawIntBits(Float.NEGATIVE_INFINITY));
            check(AudioBridgeCodec.decodeCommand(spread, 16) == null, "MAU1 spread rejects -Inf");
            check(AudioBridgeCodec.spreadRadius(0.0f, 5.0) == 0.0f, "no spread is a point");
            check(AudioBridgeCodec.spreadRadius(-10.0f, 5.0) == 0.0f, "negative spread is a point");
            check(AudioBridgeCodec.spreadRadius(Float.NaN, 5.0) == 0.0f, "NaN spread is a point");
            check(AudioBridgeCodec.spreadRadius(Float.POSITIVE_INFINITY, 5.0) == 0.0f, "+Inf spread is a point");
            check(AudioBridgeCodec.spreadRadius(Float.NEGATIVE_INFINITY, 5.0) == 0.0f, "-Inf spread is a point");
            check(AudioBridgeCodec.spreadRadius(120.0f, 0.0) == 0.0f, "zero distance is zero radius");
            check(AudioBridgeCodec.spreadRadius(120.0f, -5.0) == 0.0f, "negative distance is zero radius");
            check(AudioBridgeCodec.spreadRadius(120.0f, Double.NaN) == 0.0f, "NaN distance is zero radius");
            check(AudioBridgeCodec.spreadRadius(120.0f, Double.POSITIVE_INFINITY) == 0.0f, "Inf distance is zero radius");
            check(AudioBridgeCodec.spreadRadius(120.0f, 1.0e100) == Float.MAX_VALUE, "huge finite distance clamps to Float.MAX_VALUE");
            check(Math.abs(AudioBridgeCodec.spreadRadius(60.0f, 5.0) - 2.5f) < 1.0e-4f, "60 degrees is half the distance");
            check(Math.abs(AudioBridgeCodec.spreadRadius(180.0f, 5.0) - 5.0f) < 1.0e-4f, "180 degrees is the whole distance");
            check(Math.abs(AudioBridgeCodec.spreadRadius(500.0f, 5.0) - 5.0f) < 1.0e-4f, "over-180 degrees clamps to whole distance");

            // Minimal 48 kHz mono PCM16 WAV fixture roundtrip (no audio device touched).
            Path wavPath = tmp.resolve("mic-fixture.wav");
            ByteBuffer wav = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN);
            wav.putInt(0x4646_4952).putInt(40).putInt(0x4556_4157);
            wav.putInt(0x2074_6D66).putInt(16).putShort((short) 1).putShort((short) 1)
                .putInt(48_000).putInt(96_000).putShort((short) 2).putShort((short) 16);
            wav.putInt(0x6174_6164).putInt(4).putShort((short) -1234).putShort((short) 5678);
            Files.write(wavPath, wav.array());
            short[] loadedWav = AudioBridgeCodec.readWavMono16At48k(wavPath);
            check(loadedWav.length == 2 && loadedWav[0] == -1234 && loadedWav[1] == 5678, "WAV fixture decoded");
            check(srvRt.publishRedstoneSignal(-1, 10, 64, -5, 19), "publishRedstoneSignal pushes MRS1 record");
            DualSpscRing mirrorView = DualSpscRing.attach(mirrorReg);
            byte[] popped = new byte[HostCoreRuntime.REDSTONE_REC_BYTES];
            checkEq(HostCoreRuntime.REDSTONE_REC_BYTES, mirrorView.tryPop(popped), "MRS1 mirror record length is 20");
            ByteBuffer bb = ByteBuffer.wrap(popped).order(ByteOrder.LITTLE_ENDIAN);
            checkEq(-1, bb.getInt(0), "MRS1 dim");
            checkEq(10, bb.getInt(4), "MRS1 x");
            checkEq(64, bb.getInt(8), "MRS1 y");
            checkEq(-5, bb.getInt(12), "MRS1 z");
            checkEq(HostCoreRuntime.REDSTONE_OP_MIRROR, popped[16], "MRS1 op mirror");
            checkEq(15, popped[17] & 0xFF, "MRS1 power clamped to 15");

            DualSpscRing actionView = DualSpscRing.attach(actionReg);
            byte[] act = new byte[HostCoreRuntime.REDSTONE_REC_BYTES];
            HostCoreRuntime.encodeRedstoneRecord(act, 0, 1, -3, 70, 9, HostCoreRuntime.REDSTONE_OP_SET, 11);
            check(actionView.tryPush(act, 0, act.length), "push MRS1 SET action");
            byte[] actOut = new byte[HostCoreRuntime.REDSTONE_REC_BYTES];
            checkEq(HostCoreRuntime.REDSTONE_REC_BYTES, srvRt.pollRedstoneAction(actOut), "pollRedstoneAction returns 20");
            check(Arrays.equals(act, actOut), "MRS1 SET action roundtrips byte-for-byte");

            // 3. Multi-kind MTAG v1 encoding and publishVanillaTagsMtag.
            Map<Long, long[]> blockTags = Collections.singletonMap(Long.valueOf(0x20L), new long[] { 0x200L, 0x100L, 0x200L });
            Map<Long, long[]> itemTags = Collections.singletonMap(Long.valueOf(0x10L), new long[] { 0xF000_0000_0000_0001L, 0x05L });
            Map<Long, long[]> fluidTags = Collections.singletonMap(Long.valueOf(0x30L), new long[] { 0x300L });
            byte[] mtag = HostCoreRuntime.encodeMtagV1(blockTags, itemTags, fluidTags, null, null);
            ByteBuffer mb = ByteBuffer.wrap(mtag).order(ByteOrder.LITTLE_ENDIAN);
            checkEq(0x4741544D, mb.getInt(0), "MTAG magic");
            checkEq(1, mb.getInt(4), "MTAG version");
            checkEq(3, mb.getInt(8), "MTAG total tag count");
            checkEq(5, mb.getInt(12), "MTAG deduplicated member count");
            checkEq(0, mb.getInt(16), "MTAG kind_offs[0] Block start");
            checkEq(1, mb.getInt(20), "MTAG kind_offs[1] Item start");
            checkEq(2, mb.getInt(24), "MTAG kind_offs[2] Fluid start");
            checkEq(3, mb.getInt(28), "MTAG kind_offs[3] EntityType start");
            checkEq(3, mb.getInt(36), "MTAG kind_offs[5] end");
            // Unsigned sort in Item members: 0x05 before 0xF000_0000_0000_0001L.
            int memBase = 48 + 3 * 16;
            checkEq(0x05L, mb.getLong(memBase + 2 * 8), "MTAG item member[0] unsigned sorted");
            checkEq(0xF000_0000_0000_0001L, mb.getLong(memBase + 3 * 8), "MTAG item member[1] unsigned sorted");
            check(srvRt.publishVanillaTagsMtag(mtag), "publishVanillaTagsMtag succeeds");
            String hex = srvBackend.configs.get(HostCoreRuntime.CFG_VANILLA_TAGS_MTAG_HEX);
            check(hex != null && hex.length() == mtag.length * 2, "published MTAG hex length matches");
            check(!srvRt.publishVanillaTagsMtag(new byte[8]), "truncated MTAG rejected");
        } finally {
            srvRt.shutdown();
        }
        checkEq(0L, srvRt.redstoneMirrorRingAddress(), "redstone mirror ring cleared on shutdown");
        checkEq(0L, srvRt.redstoneActionRingAddress(), "redstone action ring cleared on shutdown");
    }

    private static void pushRawPacketArena(
        OffHeapRegion arena, long halfOff, long chanHash, int senderOrTarget, byte[] body
    ) {
        long dataBytes = HostAbi.PACKET_RING_DATA_BYTES;
        long w = arena.loadLongAcquire(halfOff + HostAbi.RING_WRITE_OFF);
        long dataBase = halfOff + HostAbi.RING_DATA_OFF;
        long pos = Long.remainderUnsigned(w, dataBytes);
        byte[] hdr = new byte[(int) HostAbi.PACKET_HEADER_BYTES];
        ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(0, chanHash)
            .putInt(8, senderOrTarget)
            .putInt(12, body.length);
        for (int i = 0; i < hdr.length; i++) {
            arena.putByte(dataBase + ((pos + i) % dataBytes), hdr[i]);
        }
        long pPos = pos + hdr.length;
        for (int i = 0; i < body.length; i++) {
            arena.putByte(dataBase + ((pPos + i) % dataBytes), body[i]);
        }
        long step = HostAbi.PACKET_HEADER_BYTES + ((body.length + 7L) & ~7L);
        arena.storeLongRelease(halfOff + HostAbi.RING_WRITE_OFF, w + step);
    }

    private static byte[] encodeTrackingPayload(int dim, int cx, int cz) {
        byte[] out = new byte[HostCoreRuntime.NET_SEND_TRACKING_BYTES];
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0, dim)
            .putInt(4, cx)
            .putInt(8, cz);
        return out;
    }

    private static boolean hasDiag(HostCoreRuntime rt, String code, HostDiagRing.Severity sev) {
        for (HostDiagRing.Entry e : rt.diagnostics().snapshot()) {
            if (code.equals(e.code()) && e.severity() == sev) {
                return true;
            }
        }
        return false;
    }

    private static void testIssue153CmdNetSendRoutingAndRoundTrip(Path tmp) throws Exception {
        final class SentS2c {
            final boolean tracking;
            final long playerId;
            final int dim;
            final int cx;
            final int cz;
            final String channel;
            final byte[] data;
            SentS2c(boolean tracking, long playerId, int dim, int cx, int cz, String channel, byte[] data) {
                this.tracking = tracking;
                this.playerId = playerId;
                this.dim = dim;
                this.cx = cx;
                this.cz = cz;
                this.channel = channel;
                this.data = data;
            }
        }
        final class SentC2s {
            final String channel;
            final byte[] data;
            SentC2s(String channel, byte[] data) {
                this.channel = channel;
                this.data = data;
            }
        }

        byte[] empty = new byte[0];
        byte[] bell0 = HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_NET_SEND, 0, empty, 0, 0);

        // 1. Dedicated server S2C + remote client C2S routing and full round-trip framing.
        MockBackend srvB = new MockBackend();
        srvB.hooksMask = HostAbi.HOOK_NET_C2S;
        MockBackend cliB = new MockBackend();
        cliB.hooksMask = HostAbi.HOOK_NET_S2C;
        HostCoreRuntime srv = new HostCoreRuntime(srvB, tmp.resolve("i153-srv"), HostAbi.MC_26_4_1, true, false, true);
        HostCoreRuntime cli = new HostCoreRuntime(cliB, tmp.resolve("i153-cli"), HostAbi.MC_26_4_1, true, false, false);
        try {
            srv.init(0L);
            cli.init(0L);

            // 1a. No sender installed -> ERROR diagnostic and false return (never silently dropped).
            check(!srv.handleServerNetSendCommand(0, empty, 0, 0), "i153: server CMD_NET_SEND without sender returns false");
            check(hasDiag(srv, "NET_S2C_NO_SENDER", HostDiagRing.Severity.ERROR), "i153: NET_S2C_NO_SENDER logged as ERROR");
            check(!cli.handleClientNetSendCommand(0, empty, 0, 0), "i153: client CMD_NET_SEND without sender returns false");
            check(hasDiag(cli, "NET_C2S_NO_SENDER", HostDiagRing.Severity.ERROR), "i153: NET_C2S_NO_SENDER logged as ERROR");

            // 1b. Default sender install/clear does not clobber explicit sender.
            List<SentS2c> s2cSent = new ArrayList<>();
            HostCoreRuntime.NetS2cSender s2cDefault = new HostCoreRuntime.NetS2cSender() {
                @Override
                public boolean sendS2c(long playerEntityId, String channel, byte[] payload, int off, int len) {
                    s2cSent.add(new SentS2c(false, playerEntityId, 0, 0, 0, channel,
                        Arrays.copyOfRange(payload, off, off + len)));
                    return true;
                }
                @Override
                public boolean sendS2cTracking(int dim, int cx, int cz, String channel, byte[] payload, int off, int len) {
                    s2cSent.add(new SentS2c(true, 0L, dim, cx, cz, channel,
                        Arrays.copyOfRange(payload, off, off + len)));
                    return true;
                }
            };
            HostCoreRuntime.NetS2cSender s2cOther = (p, ch, b, o, l) -> true;
            srv.setNetS2cSender(s2cOther);
            srv.installDefaultNetS2cSender(s2cDefault);
            check(srv.netS2cSender() == s2cOther, "i153: installDefaultNetS2cSender preserves explicit sender");
            srv.clearDefaultNetS2cSender(s2cDefault);
            check(srv.netS2cSender() == s2cOther, "i153: clearDefaultNetS2cSender preserves explicit sender");
            srv.setNetS2cSender(null);
            srv.installDefaultNetS2cSender(s2cDefault);
            check(srv.netS2cSender() == s2cDefault, "i153: installDefaultNetS2cSender installs when unset");

            List<SentC2s> c2sSent = new ArrayList<>();
            HostCoreRuntime.NetC2sSender c2sDefault = (channel, payload, off, len) -> {
                c2sSent.add(new SentC2s(channel, Arrays.copyOfRange(payload, off, off + len)));
                return true;
            };
            cli.installDefaultNetC2sSender(c2sDefault);
            check(cli.netC2sSender() == c2sDefault, "i153: installDefaultNetC2sSender installs when unset");

            // 1c. Interleaved S2C: player(7), tracking(-1,12,-34), tracking(1,-5,99), all(0), broadcast(-1), direct channel.
            long chA = Xxh64.hash("demo:alpha");
            long chB = Xxh64.hash("demo:beta");
            long chCt = Xxh64.hash(ContainerTransfer.CHANNEL);
            OffHeapRegion srvArena = srv.packetArena();
            pushRawPacketArena(srvArena, HostAbi.PACKET_S2C_OFF, chA, 7, "p7".getBytes(StandardCharsets.UTF_8));
            pushRawPacketArena(srvArena, HostAbi.PACKET_S2C_OFF, chB, HostCoreRuntime.NET_TARGET_TRACKING, "t1".getBytes(StandardCharsets.UTF_8));
            pushRawPacketArena(srvArena, HostAbi.PACKET_S2C_OFF, chB, HostCoreRuntime.NET_TARGET_TRACKING, "t2".getBytes(StandardCharsets.UTF_8));
            pushRawPacketArena(srvArena, HostAbi.PACKET_S2C_OFF, chA, 0, "all0".getBytes(StandardCharsets.UTF_8));
            pushRawPacketArena(srvArena, HostAbi.PACKET_S2C_OFF, chA, HostCoreRuntime.NET_TARGET_BROADCAST, "allF".getBytes(StandardCharsets.UTF_8));
            pushRawPacketArena(srvArena, HostAbi.PACKET_S2C_OFF, chCt, 9, "ct".getBytes(StandardCharsets.UTF_8));

            byte[] trk1 = encodeTrackingPayload(-1, 12, -34);
            byte[] trk2 = encodeTrackingPayload(1, -5, 99);
            byte[] bellT1 = HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_NET_SEND, HostCoreRuntime.NET_SEND_FLAG_TRACKING, trk1, 0, trk1.length);
            byte[] bellT2 = HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_NET_SEND, HostCoreRuntime.NET_SEND_FLAG_TRACKING, trk2, 0, trk2.length);
            check(srv.rings().serverCmd.tryPush(bell0, 0, bell0.length), "i153: push bell0");
            check(srv.rings().serverCmd.tryPush(bellT1, 0, bellT1.length), "i153: push bellT1");
            check(srv.rings().serverCmd.tryPush(bellT2, 0, bellT2.length), "i153: push bellT2");
            check(srv.rings().serverCmd.tryPush(bell0, 0, bell0.length), "i153: push bell0 (all0)");
            check(srv.rings().serverCmd.tryPush(bell0, 0, bell0.length), "i153: push bell0 (allF)");
            check(srv.rings().serverCmd.tryPush(bell0, 0, bell0.length), "i153: push bell0 (ct)");
            srv.drainServerCommands();

            checkEq(6, s2cSent.size(), "i153: all 6 S2C packets dispatched");
            check(!s2cSent.get(0).tracking && s2cSent.get(0).playerId == 7L
                && HostCoreRuntime.CHANNEL_MARROW_RAW.equals(s2cSent.get(0).channel), "i153: pkt0 player 7 marrow:raw");
            check(s2cSent.get(1).tracking && s2cSent.get(1).dim == -1 && s2cSent.get(1).cx == 12 && s2cSent.get(1).cz == -34,
                "i153: pkt1 tracking (-1, 12, -34)");
            check(s2cSent.get(2).tracking && s2cSent.get(2).dim == 1 && s2cSent.get(2).cx == -5 && s2cSent.get(2).cz == 99,
                "i153: pkt2 tracking (1, -5, 99)");
            check(!s2cSent.get(3).tracking && s2cSent.get(3).playerId == 0L, "i153: pkt3 broadcast 0");
            check(!s2cSent.get(4).tracking && s2cSent.get(4).playerId == 0L, "i153: pkt4 broadcast NET_TARGET_BROADCAST -> 0");
            check(!s2cSent.get(5).tracking && s2cSent.get(5).playerId == 9L
                && ContainerTransfer.CHANNEL.equals(s2cSent.get(5).channel)
                && Arrays.equals("ct".getBytes(StandardCharsets.UTF_8), s2cSent.get(5).data),
                "i153: pkt5 direct ContainerTransfer channel");

            // Round-trip S2C frames into client via decodeAndEnqueueRemotePayload (Mc264Adapter.onClientCustomPayload path).
            for (SentS2c s : s2cSent) {
                check(cli.decodeAndEnqueueRemotePayload(true, 0L, s.channel, s.data), "i153: client decode S2C " + s.channel);
            }
            cli.onClientTick(null, HostAbi.MC_26_4_1);
            checkEq(1, countHook(cliB, HostAbi.HOOK_NET_S2C), "i153: decoded S2C triggers HOOK_NET_S2C");

            long[] meta = new long[3];
            String[] expBodies = { "p7", "t1", "t2", "all0", "allF", "ct" };
            long[] expChans = { chA, chB, chB, chA, chA, chCt };
            long[] expPeers = { 7L, 0L, 0L, 0L, 0L, 0L };
            for (int i = 0; i < expBodies.length; i++) {
                byte[] got = cli.popAnyPacketArena(true, meta);
                check(got != null && Arrays.equals(expBodies[i].getBytes(StandardCharsets.UTF_8), got),
                    "i153: client decoded body #" + i);
                checkEq(expChans[i], meta[2], "i153: client decoded chanHash #" + i);
                checkEq(expPeers[i], meta[0], "i153: client decoded peer #" + i);
            }
            check(cli.popAnyPacketArena(true, meta) == null, "i153: client S2C ring drained");

            // 1d. C2S round-trip with authoritative sender override and 32,767 B wire limit.
            OffHeapRegion cliArena = cli.packetArena();
            pushRawPacketArena(cliArena, HostAbi.PACKET_C2S_OFF, chA, 999, "hello-srv".getBytes(StandardCharsets.UTF_8));
            check(cli.rings().clientCmd.tryPush(bell0, 0, bell0.length), "i153: push client bell0");
            cli.drainClientCommands();
            checkEq(1, c2sSent.size(), "i153: 1 C2S packet sent");
            check(HostCoreRuntime.CHANNEL_MARROW_RAW.equals(c2sSent.get(0).channel), "i153: C2S uses marrow:raw");
            check(srv.decodeAndEnqueueRemotePayload(false, 42L, c2sSent.get(0).channel, c2sSent.get(0).data),
                "i153: server decodes C2S marrow:raw");
            byte[] srvGot = srv.popAnyPacketArena(false, meta);
            check(Arrays.equals("hello-srv".getBytes(StandardCharsets.UTF_8), srvGot), "i153: server decoded C2S body");
            checkEq(chA, meta[2], "i153: server decoded C2S chanHash");
            checkEq(42L, meta[0], "i153: server overwrites spoofed sender 999 with 42");

            // Exact C2S max wire boundary: 32,751 B body + 16 B header = 32,767 B (accepted); 32,752 B body (rejected).
            c2sSent.clear();
            byte[] maxBody = new byte[HostCoreRuntime.MAX_C2S_PAYLOAD_BYTES - (int) HostAbi.PACKET_HEADER_BYTES];
            Arrays.fill(maxBody, (byte) 0x5A);
            pushRawPacketArena(cliArena, HostAbi.PACKET_C2S_OFF, chA, 1, maxBody);
            check(cli.handleClientNetSendCommand(0, empty, 0, 0), "i153: exact 32,767 B C2S wire accepted");
            checkEq(1, c2sSent.size(), "i153: exact max C2S sent");
            checkEq(HostCoreRuntime.MAX_C2S_PAYLOAD_BYTES, c2sSent.get(0).data.length, "i153: exact max C2S wire len");

            c2sSent.clear();
            byte[] overBody = new byte[maxBody.length + 1];
            pushRawPacketArena(cliArena, HostAbi.PACKET_C2S_OFF, chA, 1, overBody);
            check(!cli.handleClientNetSendCommand(0, empty, 0, 0), "i153: 32,768 B C2S wire rejected");
            checkEq(0, c2sSent.size(), "i153: oversized C2S not passed to sender");
            check(hasDiag(cli, "NET_C2S_TOO_LARGE", HostDiagRing.Severity.ERROR), "i153: NET_C2S_TOO_LARGE ERROR");

            // 1e. Malformed CMD_NET_SEND and sender failure diagnostics.
            check(!srv.handleServerNetSendCommand(0x4, empty, 0, 0), "i153: unknown S2C flags rejected");
            check(hasDiag(srv, "NET_S2C_BAD_FLAGS", HostDiagRing.Severity.ERROR), "i153: NET_S2C_BAD_FLAGS ERROR");
            check(!srv.handleServerNetSendCommand(HostCoreRuntime.NET_SEND_FLAG_TRACKING, new byte[8], 0, 8),
                "i153: short tracking payload rejected");
            check(hasDiag(srv, "NET_S2C_BAD_TRACKING", HostDiagRing.Severity.ERROR), "i153: NET_S2C_BAD_TRACKING ERROR");
            check(!srv.handleServerNetSendCommand(HostCoreRuntime.NET_SEND_FLAG_TRACKING, trk1, 0, trk1.length),
                "i153: tracking CMD_NET_SEND without queued packet rejected");
            check(hasDiag(srv, "NET_S2C_TRACKING_MISSING", HostDiagRing.Severity.ERROR), "i153: NET_S2C_TRACKING_MISSING ERROR");
            check(!cli.handleClientNetSendCommand(1, empty, 0, 0), "i153: client non-zero flags rejected");
            check(hasDiag(cli, "NET_C2S_BAD_CMD", HostDiagRing.Severity.ERROR), "i153: NET_C2S_BAD_CMD ERROR");

            srv.setNetS2cSender((p, ch, b, o, l) -> false);
            pushRawPacketArena(srvArena, HostAbi.PACKET_S2C_OFF, chA, 7, "fail".getBytes(StandardCharsets.UTF_8));
            check(!srv.handleServerNetSendCommand(0, empty, 0, 0), "i153: sender returning false returns false");
            check(hasDiag(srv, "NET_S2C_SEND_FAIL", HostDiagRing.Severity.ERROR), "i153: NET_S2C_SEND_FAIL ERROR");

            srv.setNetS2cSender((p, ch, b, o, l) -> { throw new IllegalStateException("boom"); });
            pushRawPacketArena(srvArena, HostAbi.PACKET_S2C_OFF, chA, 7, "boom".getBytes(StandardCharsets.UTF_8));
            check(!srv.handleServerNetSendCommand(0, empty, 0, 0), "i153: throwing sender returns false");
            check(hasDiag(srv, "NET_S2C_SENDER_FAIL", HostDiagRing.Severity.ERROR), "i153: NET_S2C_SENDER_FAIL ERROR");

            cli.clearDefaultNetC2sSender(c2sDefault);
            check(cli.netC2sSender() == null, "i153: clearDefaultNetC2sSender clears default");
        } finally {
            srv.shutdown();
            cli.shutdown();
        }

        // 2. Singleplayer (isLocalOnly == true): no wire send, no double delivery.
        MockBackend spB = new MockBackend();
        spB.hooksMask = HostAbi.HOOK_NET_S2C;
        HostCoreRuntime sp = new HostCoreRuntime(spB, tmp.resolve("i153-sp"), HostAbi.MC_26_4_1, true, false, false);
        try {
            sp.init(0L);
            AtomicInteger wireS2c = new AtomicInteger();
            AtomicInteger wireC2s = new AtomicInteger();
            sp.installDefaultNetS2cSender(new HostCoreRuntime.NetS2cSender() {
                @Override
                public boolean sendS2c(long p, String ch, byte[] b, int o, int l) { wireS2c.incrementAndGet(); return true; }
                @Override
                public boolean isLocalOnly() { return true; }
                @Override
                public boolean sharesLocalPacketArena() { return true; }
            });
            sp.installDefaultNetC2sSender(new HostCoreRuntime.NetC2sSender() {
                @Override
                public boolean sendC2s(String ch, byte[] b, int o, int l) { wireC2s.incrementAndGet(); return true; }
                @Override
                public boolean isLocalOnly() { return true; }
            });
            long ch = Xxh64.hash("demo:sp");
            pushRawPacketArena(sp.packetArena(), HostAbi.PACKET_S2C_OFF, ch, 1, "sp-s2c".getBytes(StandardCharsets.UTF_8));
            check(sp.handleServerNetSendCommand(0, empty, 0, 0), "i153: sp S2C local-only ok");
            checkEq(0, wireS2c.get(), "i153: sp S2C skips wire");
            check(Arrays.equals("sp-s2c".getBytes(StandardCharsets.UTF_8), sp.popNetS2c("demo:sp")), "i153: sp S2C delivered once");
            check(sp.popNetS2c("demo:sp") == null, "i153: sp S2C not duplicated");

            check(sp.sendNetS2c(1L, "demo:sp", "api".getBytes(StandardCharsets.UTF_8)), "i153: sp sendNetS2c local-only ok");
            checkEq(0, wireS2c.get(), "i153: sp sendNetS2c skips wire");
            check(Arrays.equals("api".getBytes(StandardCharsets.UTF_8), sp.popNetS2c("demo:sp")), "i153: sp sendNetS2c delivered once");

            pushRawPacketArena(sp.packetArena(), HostAbi.PACKET_C2S_OFF, ch, 1, "sp-c2s".getBytes(StandardCharsets.UTF_8));
            check(sp.handleClientNetSendCommand(0, empty, 0, 0), "i153: sp C2S local-only ok");
            checkEq(0, wireC2s.get(), "i153: sp C2S skips wire");
            long[] meta = new long[3];
            check(Arrays.equals("sp-c2s".getBytes(StandardCharsets.UTF_8), sp.popAnyPacketArena(false, meta)), "i153: sp C2S delivered once");
            check(sp.popAnyPacketArena(false, meta) == null, "i153: sp C2S not duplicated");

            // 3. Integrated server opened to LAN (sharesLocalPacketArena == true, isLocalOnly == false):
            // forwards each record once without advancing RING_READ_OFF so local client still reads it once.
            List<SentS2c> lanSent = new ArrayList<>();
            sp.setNetS2cSender(new HostCoreRuntime.NetS2cSender() {
                @Override
                public boolean sendS2c(long p, String c, byte[] b, int o, int l) {
                    lanSent.add(new SentS2c(false, p, 0, 0, 0, c, Arrays.copyOfRange(b, o, o + l)));
                    return true;
                }
                @Override
                public boolean sendS2cTracking(int d, int x, int z, String c, byte[] b, int o, int l) {
                    lanSent.add(new SentS2c(true, 0L, d, x, z, c, Arrays.copyOfRange(b, o, o + l)));
                    return true;
                }
                @Override
                public boolean sharesLocalPacketArena() { return true; }
            });
            long rBefore = sp.packetArena().loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_READ_OFF);
            pushRawPacketArena(sp.packetArena(), HostAbi.PACKET_S2C_OFF, ch, 0, "lan1".getBytes(StandardCharsets.UTF_8));
            pushRawPacketArena(sp.packetArena(), HostAbi.PACKET_S2C_OFF, ch, HostCoreRuntime.NET_TARGET_TRACKING, "lan2".getBytes(StandardCharsets.UTF_8));
            byte[] lanTrk = encodeTrackingPayload(0, 4, -8);
            check(sp.handleServerNetSendCommand(0, empty, 0, 0), "i153: lan forward non-tracking");
            check(sp.handleServerNetSendCommand(HostCoreRuntime.NET_SEND_FLAG_TRACKING, lanTrk, 0, lanTrk.length), "i153: lan forward tracking");
            check(sp.handleServerNetSendCommand(0, empty, 0, 0), "i153: lan repeat doorbell no-op");
            checkEq(2, lanSent.size(), "i153: lan forwarded each packet exactly once");
            check(!lanSent.get(0).tracking && lanSent.get(1).tracking && lanSent.get(1).cx == 4 && lanSent.get(1).cz == -8,
                "i153: lan tracking coords preserved");
            long rAfter = sp.packetArena().loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_READ_OFF);
            checkEq(rBefore, rAfter, "i153: lan scan does not advance SPSC RING_READ_OFF");
            check(Arrays.equals("lan1".getBytes(StandardCharsets.UTF_8), sp.popNetS2c("demo:sp")), "i153: lan local reads lan1");
            check(Arrays.equals("lan2".getBytes(StandardCharsets.UTF_8), sp.popNetS2c("demo:sp")), "i153: lan local reads lan2");
            check(sp.popNetS2c("demo:sp") == null, "i153: lan local ring empty");

            long limitOff = HostAbi.PACKET_S2C_OFF + HostAbi.RING_LIMIT_OFF;
            long wOff = HostAbi.PACKET_S2C_OFF + HostAbi.RING_WRITE_OFF;
            long sentTo = sp.packetArena().loadLongAcquire(wOff);
            checkEq(sentTo | 1L, sp.packetArena().loadLongAcquire(limitOff), "lan client may read what was forwarded");
            pushRawPacketArena(sp.packetArena(), HostAbi.PACKET_S2C_OFF, ch, 9, "lan3".getBytes(StandardCharsets.UTF_8));
            checkEq(sentTo | 1L, sp.packetArena().loadLongAcquire(limitOff), "lan client may not read ahead of the forwarder");
            check(sp.handleServerNetSendCommand(0, empty, 0, 0), "lan forward to one guest");
            checkEq(sp.packetArena().loadLongAcquire(wOff) | 1L, sp.packetArena().loadLongAcquire(limitOff), "limit follows the forwarder");
            sp.onServerStop();
            checkEq(0L, sp.packetArena().loadLongAcquire(limitOff), "closing the world lifts the limit");
            sp.packetArena().storeLongRelease(limitOff, 1L);
            check(sp.pushNetS2c("demo:sp", new byte[] {1}, 0, 1), "a packet from a remote server");
            checkEq(0L, sp.packetArena().loadLongAcquire(limitOff), "a remote client has no limit");

            // Real inbound remote S2C path (decodeAndEnqueueRemotePayload -> pushRemotePacketLocked)
            // clears a stale RING_LIMIT_OFF, while inbound C2S leaves a LAN host's limit intact.
            byte[] rawFrame = ByteBuffer.allocate(16 + 2).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(ch).putInt(0).putInt(2).put((byte) 'r').put((byte) 'm').array();
            long curW = sp.packetArena().loadLongAcquire(wOff);
            sp.packetArena().storeLongRelease(limitOff, curW | 1L);
            check(sp.decodeAndEnqueueRemotePayload(false, 9L, HostCoreRuntime.CHANNEL_MARROW_RAW, rawFrame),
                "i222: inbound guest C2S accepted");
            checkEq(curW | 1L, sp.packetArena().loadLongAcquire(limitOff),
                "i222: inbound C2S preserves LAN S2C read limit");
            check(sp.decodeAndEnqueueRemotePayload(true, 0L, HostCoreRuntime.CHANNEL_MARROW_RAW, rawFrame),
                "i222: inbound remote S2C accepted");
            checkEq(0L, sp.packetArena().loadLongAcquire(limitOff),
                "i222: inbound remote S2C clears RING_LIMIT_OFF");
        } finally {
            sp.shutdown();
        }

        // 4. Open-to-LAN transition race, peek arming at offset 0, misaligned w guard,
        //    send_tracking local-owner skip (including wrap boundary), pollPendingNetS2cNotify,
        //    and sendNetS2c alignment with RING_LIMIT_OFF.
        MockBackend lanB = new MockBackend();
        lanB.hooksMask = HostAbi.HOOK_PLAYER_JOIN | HostAbi.HOOK_SERVER_TICK | HostAbi.HOOK_NET_S2C;
        HostCoreRuntime lan = new HostCoreRuntime(lanB, tmp.resolve("i222-lan"), HostAbi.MC_26_4_1, true, false, false);
        try {
            lan.init(0L);
            AtomicBoolean localOnly = new AtomicBoolean(true);
            AtomicBoolean ownerTracking = new AtomicBoolean(true);
            List<SentS2c> sent = new ArrayList<>();
            lan.installDefaultNetS2cSender(new HostCoreRuntime.NetS2cSender() {
                @Override
                public boolean sendS2c(long p, String c, byte[] b, int o, int l) {
                    sent.add(new SentS2c(false, p, 0, 0, 0, c, Arrays.copyOfRange(b, o, o + l)));
                    return true;
                }
                @Override
                public boolean sendS2cTracking(int d, int x, int z, String c, byte[] b, int o, int l) {
                    sent.add(new SentS2c(true, 0L, d, x, z, c, Arrays.copyOfRange(b, o, o + l)));
                    return true;
                }
                @Override
                public boolean isLocalOnly() { return localOnly.get(); }
                @Override
                public boolean sharesLocalPacketArena() { return true; }
                @Override
                public boolean isLocalOwnerTracking(int d, int x, int z) { return ownerTracking.get(); }
            });
            OffHeapRegion arena = lan.packetArena();
            long rOff = HostAbi.PACKET_S2C_OFF + HostAbi.RING_READ_OFF;
            long wOff = HostAbi.PACKET_S2C_OFF + HostAbi.RING_WRITE_OFF;
            long limitOff = HostAbi.PACKET_S2C_OFF + HostAbi.RING_LIMIT_OFF;
            long ch = Xxh64.hash("demo:lan");

            // 4a. While local-only, s2cForwardedWriteOff tracks w so unread pre-LAN packets are not forwarded.
            pushRawPacketArena(arena, HostAbi.PACKET_S2C_OFF, ch, 0, "pre".getBytes(StandardCharsets.UTF_8));
            check(lan.handleServerNetSendCommand(0, empty, 0, 0), "i222: pre-LAN local-only ok");
            checkEq(0L, arena.loadLongAcquire(limitOff), "i222: local-only keeps limit 0");
            long preW = arena.loadLongAcquire(wOff);
            check(lan.pollPendingNetS2cNotify(), "i222: pre-LAN notify fires");

            // 4b. Flip isLocalOnly -> false and dispatch HOOK_PLAYER_JOIN without drainServerCommands():
            //     RING_LIMIT_OFF must already be armed to preW | 1L before the hook runs and pushes join sync.
            localOnly.set(false);
            long[] seenLimit = new long[] { -1L };
            lanB.onDispatch = () -> {
                seenLimit[0] = arena.loadLongAcquire(limitOff);
                pushRawPacketArena(arena, HostAbi.PACKET_S2C_OFF, ch, 9, "join".getBytes(StandardCharsets.UTF_8));
            };
            lan.dispatchIfActive(HostAbi.HOOK_PLAYER_JOIN);
            lanB.onDispatch = null;
            checkEq(preW | 1L, seenLimit[0], "i222: HOOK_PLAYER_JOIN sees RING_LIMIT_OFF armed at preW");
            checkEq(preW | 1L, arena.loadLongAcquire(limitOff), "i222: join packet stays behind limit");

            // A subsequent server hook must not bump RING_LIMIT_OFF past the unforwarded join packet,
            // and pollPendingNetS2cNotify must not wake the client for unforwarded bytes.
            lan.onServerTick();
            checkEq(preW | 1L, arena.loadLongAcquire(limitOff), "i222: onServerTick keeps unforwarded join behind limit");
            check(!lan.pollPendingNetS2cNotify(), "i222: unforwarded packet does not trigger S2C notify");

            // Forward only the join packet (not the unread pre-LAN packet), then notify wakes the client.
            check(lan.handleServerNetSendCommand(0, empty, 0, 0), "i222: forward join packet");
            checkEq(1, sent.size(), "i222: pre-LAN packet not re-forwarded");
            checkEq(9L, sent.get(0).playerId, "i222: forwarded join packet target");
            long afterJoinW = arena.loadLongAcquire(wOff);
            checkEq(afterJoinW | 1L, arena.loadLongAcquire(limitOff), "i222: limit advances past join");
            check(lan.pollPendingNetS2cNotify(), "i222: forwarded packet triggers S2C notify");
            check(Arrays.equals("pre".getBytes(StandardCharsets.UTF_8), lan.popNetS2c("demo:lan")), "i222: pop pre");
            check(Arrays.equals("join".getBytes(StandardCharsets.UTF_8), lan.popNetS2c("demo:lan")), "i222: pop join");
            check(!lan.pollPendingNetS2cNotify(), "i222: empty ring does not notify");

            // 4c. sendNetS2c on LAN advances RING_LIMIT_OFF when caught up (no double send),
            //     and refuses to jump past an unforwarded packet ahead of it.
            sent.clear();
            check(lan.sendNetS2c(0L, "demo:lan", "api1".getBytes(StandardCharsets.UTF_8)), "i222: lan sendNetS2c ok");
            checkEq(1, sent.size(), "i222: lan sendNetS2c sent once on wire");
            long afterApi1W = arena.loadLongAcquire(wOff);
            checkEq(afterApi1W | 1L, arena.loadLongAcquire(limitOff), "i222: lan sendNetS2c advances limit when caught up");
            check(lan.handleServerNetSendCommand(0, empty, 0, 0), "i222: doorbell after sendNetS2c");
            checkEq(1, sent.size(), "i222: lan sendNetS2c not double-forwarded");
            check(Arrays.equals("api1".getBytes(StandardCharsets.UTF_8), lan.popNetS2c("demo:lan")), "i222: pop api1");

            pushRawPacketArena(arena, HostAbi.PACKET_S2C_OFF, ch, 9, "queued".getBytes(StandardCharsets.UTF_8));
            check(lan.sendNetS2c(0L, "demo:lan", "api2".getBytes(StandardCharsets.UTF_8)), "i222: lan sendNetS2c behind queued");
            checkEq(afterApi1W | 1L, arena.loadLongAcquire(limitOff),
                "i222: lan sendNetS2c does not skip unforwarded queued packet");
            check(lan.handleServerNetSendCommand(0, empty, 0, 0), "i222: drain queued + api2");
            check(lan.popNetS2c("demo:lan") != null && lan.popNetS2c("demo:lan") != null, "i222: drain local");

            // 4d. send_tracking marks untracked records NET_TARGET_SKIP_LOCAL before advancing limit,
            //     including when the 16-byte header wraps at PACKET_RING_DATA_BYTES - 8.
            sent.clear();
            byte[] trk = encodeTrackingPayload(0, 10, 20);
            ownerTracking.set(true);
            pushRawPacketArena(arena, HostAbi.PACKET_S2C_OFF, ch, HostCoreRuntime.NET_TARGET_TRACKING,
                "near".getBytes(StandardCharsets.UTF_8));
            check(lan.handleServerNetSendCommand(HostCoreRuntime.NET_SEND_FLAG_TRACKING, trk, 0, trk.length),
                "i222: forward tracked chunk");
            long[] meta = new long[3];
            check(Arrays.equals("near".getBytes(StandardCharsets.UTF_8), lan.popAnyPacketArena(true, meta)),
                "i222: pop tracked");
            checkEq(HostCoreRuntime.NET_TARGET_TRACKING, (int) meta[0], "i222: tracked keeps NET_TARGET_TRACKING");

            ownerTracking.set(false);
            long wrapPos = HostAbi.PACKET_RING_DATA_BYTES - 8L;
            arena.storeLongRelease(rOff, wrapPos);
            arena.storeLongRelease(wOff, wrapPos);
            arena.storeLongRelease(limitOff, wrapPos | 1L);
            pushRawPacketArena(arena, HostAbi.PACKET_S2C_OFF, ch, HostCoreRuntime.NET_TARGET_TRACKING,
                "far".getBytes(StandardCharsets.UTF_8));
            check(lan.handleServerNetSendCommand(HostCoreRuntime.NET_SEND_FLAG_TRACKING, trk, 0, trk.length),
                "i222: forward untracked wrapped chunk");
            checkEq(2, sent.size(), "i222: untracked chunk still forwarded to remote guests");
            checkEq(arena.loadLongAcquire(wOff) | 1L, arena.loadLongAcquire(limitOff),
                "i222: limit advances past wrapped untracked chunk");
            check(Arrays.equals("far".getBytes(StandardCharsets.UTF_8), lan.popAnyPacketArena(true, meta)),
                "i222: pop wrapped untracked");
            checkEq(HostCoreRuntime.NET_TARGET_SKIP_LOCAL, (int) meta[0],
                "i222: wrapped untracked marked NET_TARGET_SKIP_LOCAL");

            // 4e. Corrupt odd/misaligned w must not be masked by w | 1L.
            long goodLimit = arena.loadLongAcquire(limitOff);
            arena.storeLongRelease(wOff, arena.loadLongAcquire(rOff) + 9L);
            check(lan.handleServerNetSendCommand(0, empty, 0, 0), "i222: misaligned w handled safely");
            checkEq(goodLimit, arena.loadLongAcquire(limitOff), "i222: misaligned w does not overwrite limit");
            arena.storeLongRelease(limitOff, 0L);
            lan.syncS2cReadLimitForServer();
            checkEq(0L, arena.loadLongAcquire(limitOff), "i222: sync ignores misaligned w");
        } finally {
            lan.shutdown();
        }

        // 4f. peekOutboundS2cMeta arms RING_LIMIT_OFF even when s2cForwardedWriteOff == r == 0.
        MockBackend zeroB = new MockBackend();
        HostCoreRuntime zero = new HostCoreRuntime(zeroB, tmp.resolve("i222-zero"), HostAbi.MC_26_4_1, true, false, false);
        try {
            zero.init(0L);
            zero.setNetS2cSender(new HostCoreRuntime.NetS2cSender() {
                @Override
                public boolean sendS2c(long p, String c, byte[] b, int o, int l) { return true; }
                @Override
                public boolean sharesLocalPacketArena() { return true; }
            });
            OffHeapRegion arena = zero.packetArena();
            long limitOff = HostAbi.PACKET_S2C_OFF + HostAbi.RING_LIMIT_OFF;
            long ch = Xxh64.hash("demo:zero");
            pushRawPacketArena(arena, HostAbi.PACKET_S2C_OFF, ch, HostCoreRuntime.NET_TARGET_TRACKING,
                "t0".getBytes(StandardCharsets.UTF_8));
            checkEq(0L, arena.loadLongAcquire(limitOff), "i222: starts unarmed at 0");
            // Non-tracking doorbell peeks the tracking record at offset 0 and breaks before reading it.
            check(zero.handleServerNetSendCommand(0, empty, 0, 0), "i222: peek tracking at offset 0");
            checkEq(1L, arena.loadLongAcquire(limitOff), "i222: peek arms RING_LIMIT_OFF to 0 | 1");
            check(!zero.pollPendingNetS2cNotify(), "i222: stalled tracking record does not notify client");
        } finally {
            zero.shutdown();
        }
    }

    private static void testIssue163AgentBlockStateProbes(Path tmp) throws Exception {
        // 1. Coordinate bounds and packed LE decoding.
        check(HostCoreRuntime.isValidProbeCoord(0, -60, 3), "valid overworld coord");
        check(HostCoreRuntime.isValidProbeCoord(30_000_000, 2047, -30_000_000), "valid upper/lower boundary");
        check(HostCoreRuntime.isValidProbeCoord(-30_000_000, -2048, 30_000_000), "valid min-y boundary");
        check(!HostCoreRuntime.isValidProbeCoord(30_000_001, 0, 0), "reject x > 30M");
        check(!HostCoreRuntime.isValidProbeCoord(0, -2049, 0), "reject y < -2048");
        check(!HostCoreRuntime.isValidProbeCoord(0, 2048, 0), "reject y > 2047");
        check(!HostCoreRuntime.isValidProbeCoord(0, 0, -30_000_001), "reject z < -30M");

        check(HostCoreRuntime.decodeAgentProbeBlocks(null) == null, "null payload -> null");
        List<HostCoreRuntime.ProbeBlockPos> emptyDec = HostCoreRuntime.decodeAgentProbeBlocks(new byte[0]);
        check(emptyDec != null && emptyDec.isEmpty(), "empty payload -> empty list");
        check(HostCoreRuntime.decodeAgentProbeBlocks(new byte[15]) == null, "misaligned payload rejected");
        check(HostCoreRuntime.decodeAgentProbeBlocks(new byte[(HostCoreRuntime.MAX_AGENT_PROBE_BLOCKS + 1) * 16]) == null, "oversized payload rejected");

        byte[] badCoord = new byte[16];
        ByteBuffer.wrap(badCoord).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(0).putInt(5000).putInt(0);
        check(HostCoreRuntime.decodeAgentProbeBlocks(badCoord) == null, "out-of-range y payload rejected");

        byte[] two = new byte[32];
        ByteBuffer.wrap(two).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0).putInt(0).putInt(-60).putInt(3)
            .putInt(-1).putInt(-128).putInt(70).putInt(256);

        // 2. Agent-disabled runtime skips querying native backend entirely.
        MockBackend offBackend = new MockBackend();
        HostCoreRuntime offRt = new HostCoreRuntime(offBackend, tmp.resolve("i163-off"), HostAbi.MC_26_4_1, true, false, false);
        try {
            check(offRt.init(0L), "i163 agent-off init succeeds");
            check(offRt.pollAgentProbeBlocks() == null, "agent-off poll returns null");
            checkEq(0, offBackend.agentProbeBlocksQueries.get(), "agent-off issues zero probe queries");
            int offCfg = offBackend.setConfigCalls.get();
            check(!offRt.publishClientStateJson("{\"ready\":true}"), "agent-off skips client state publish");
            check(!offRt.publishServerStateJson("{\"tick\":1}"), "agent-off skips server state publish");
            checkEq(offCfg, offBackend.setConfigCalls.get(), "agent-off issues zero state setConfig calls");
        } finally {
            offRt.shutdown();
        }

        // 3. Agent-enabled runtime distinguishes empty (0), busy (-4), invalid, and valid payloads.
        MockBackend onBackend = new MockBackend();
        HostCoreRuntime onRt = new HostCoreRuntime(onBackend, tmp.resolve("i163-on"), HostAbi.MC_26_4_1, true, true, false);
        try {
            check(onRt.init(0L), "i163 agent-on init succeeds");
            List<HostCoreRuntime.ProbeBlockPos> p0 = onRt.pollAgentProbeBlocks();
            check(p0 != null && p0.isEmpty(), "0-byte query returns empty list");

            onBackend.agentProbeBlocksOverrideStatus = -4L;
            check(onRt.pollAgentProbeBlocks() == null, "re-entrant -4 returns null");
            onBackend.agentProbeBlocksOverrideStatus = 17L;
            check(onRt.pollAgentProbeBlocks() == null, "misaligned probe length returns null");
            onBackend.agentProbeBlocksOverrideStatus = Long.MIN_VALUE;

            onBackend.agentProbeBlocksResponse = two;
            List<HostCoreRuntime.ProbeBlockPos> p2 = onRt.pollAgentProbeBlocks();
            check(p2 != null && p2.size() == 2, "two probe positions decoded");
            check(new HostCoreRuntime.ProbeBlockPos(0, 0, -60, 3).equals(p2.get(0)), "probe[0]");
            check(new HostCoreRuntime.ProbeBlockPos(-1, -128, 70, 256).equals(p2.get(1)), "probe[1]");

            // 4. publishWorldProbeJson deduplicates, handles rejection, and resets on stop/disconnect.
            String snap = "{\"blocks\":[{\"dim\":0,\"pos\":[0,-60,3],\"block\":\"minecraft:stone\"}]}";
            check(onRt.publishWorldProbeJson(snap), "first publish succeeds");
            checkEq(snap, onBackend.configs.get(HostCoreRuntime.CFG_AGENT_WORLD_PROBE_JSON), "config stored");
            int calls = onBackend.setConfigCalls.get();
            check(onRt.publishWorldProbeJson(snap), "duplicate publish returns true");
            checkEq(calls, onBackend.setConfigCalls.get(), "duplicate publish skips setConfig");

            onBackend.rejectConfigKey = HostCoreRuntime.CFG_AGENT_WORLD_PROBE_JSON;
            String snap2 = "{\"blocks\":[{\"dim\":0,\"pos\":[0,-60,3],\"block\":\"minecraft:dirt\"}]}";
            check(!onRt.publishWorldProbeJson(snap2), "rejected publish returns false");
            onBackend.rejectConfigKey = null;
            check(onRt.publishWorldProbeJson(snap2), "retry after rejection forwards and succeeds");
            checkEq(snap2, onBackend.configs.get(HostCoreRuntime.CFG_AGENT_WORLD_PROBE_JSON), "updated config stored");

            onRt.onServerStop();
            int beforeStop = onBackend.setConfigCalls.get();
            check(onRt.publishWorldProbeJson(snap2), "publish after onServerStop succeeds");
            checkEq(beforeStop + 1, onBackend.setConfigCalls.get(), "onServerStop clears dedup cache");

            onRt.onDisconnect();
            int beforeDisc = onBackend.setConfigCalls.get();
            check(onRt.publishWorldProbeJson(snap2), "publish after onDisconnect succeeds");
            checkEq(beforeDisc + 1, onBackend.setConfigCalls.get(), "onDisconnect clears dedup cache");

            // 4b. publishClientStateJson and publishServerStateJson deduplicate and respect rejection / stop.
            String cSnap = "{\"ready\":true,\"synth_queue_len\":0}";
            check(onRt.publishClientStateJson(cSnap), "first client state publish succeeds");
            checkEq(cSnap, onBackend.configs.get(HostCoreRuntime.CFG_AGENT_CLIENT_STATE_JSON), "client state stored");
            int cCalls = onBackend.setConfigCalls.get();
            check(onRt.publishClientStateJson(cSnap), "duplicate client state returns true");
            checkEq(cCalls, onBackend.setConfigCalls.get(), "duplicate client state skips setConfig");

            String sSnap = "{\"level_id\":\"bench264\",\"tick\":1,\"player_count\":0,\"player\":null,\"dropped_items\":[]}";
            check(onRt.publishServerStateJson(sSnap), "first server state publish succeeds");
            checkEq(sSnap, onBackend.configs.get(HostCoreRuntime.CFG_AGENT_SERVER_STATE_JSON), "server state stored");
            int sCalls = onBackend.setConfigCalls.get();
            check(onRt.publishServerStateJson(sSnap), "duplicate server state returns true");
            checkEq(sCalls, onBackend.setConfigCalls.get(), "duplicate server state skips setConfig");
            onRt.onServerStop();
            int afterSrvStop = onBackend.setConfigCalls.get();
            check(onRt.publishServerStateJson(sSnap), "server state republishes after onServerStop");
            checkEq(afterSrvStop + 1, onBackend.setConfigCalls.get(), "onServerStop clears server state dedup cache");
        } finally {
            onRt.shutdown();
        }

        // 5. JSON formatting helpers: prefix, null block fallback, typed props, and escaping.
        StringBuilder sb = new StringBuilder();
        HostCoreRuntime.appendWorldProbeBlockPrefix(sb, -1, 4, 64, 2, "minecraft:furnace");
        sb.append(",\"props\":{\"lit\":");
        HostCoreRuntime.appendWorldProbePropValue(sb, Boolean.TRUE, "true");
        sb.append(",\"age\":");
        HostCoreRuntime.appendWorldProbePropValue(sb, Integer.valueOf(7), "7");
        sb.append(",\"facing\":");
        HostCoreRuntime.appendWorldProbePropValue(sb, "NORTH", "north");
        sb.append(",\"weird\":");
        HostCoreRuntime.appendJsonString(sb, "a\"b\\c\n\u0001");
        sb.append("}}");
        checkEq(
            "{\"dim\":-1,\"pos\":[4,64,2],\"block\":\"minecraft:furnace\",\"props\":{\"lit\":true,\"age\":7,\"facing\":\"north\",\"weird\":\"a\\\"b\\\\c\\n\\u0001\"}}",
            sb.toString(),
            "formatted block probe JSON"
        );
        StringBuilder airSb = new StringBuilder();
        HostCoreRuntime.appendWorldProbeBlockPrefix(airSb, 0, 0, 0, 0, null);
        airSb.append('}');
        checkEq("{\"dim\":0,\"pos\":[0,0,0],\"block\":\"minecraft:air\"}", airSb.toString(), "null block defaults to air");
    }

    private static void testIssue195ImmediateC2sDrain(Path tmp) throws Exception {
        final String chan = "demo:ping";
        final long chanHash = Xxh64.hash(chan);
        final byte[] empty = new byte[0];
        final byte[] bell0 = HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_NET_SEND, 0, empty, 0, 0);

        // 1. Immediate HOOK_NET_C2S + serverCmd drain (reply leaves without onServerTick),
        //    coalescing, re-entrancy guard, no-progress non-spinning, bounded flood yield,
        //    rejected executor recovery, canRun guard, onServerStop invalidation, and shutdown no-op.
        MockBackend b = new MockBackend();
        b.hooksMask = HostAbi.HOOK_NET_C2S;
        HostCoreRuntime rt = new HostCoreRuntime(b, tmp.resolve("i195-srv"), HostAbi.MC_26_4_1, true, false, true);
        try {
            ConcurrentLinkedQueue<Runnable> queue = new ConcurrentLinkedQueue<>();
            AtomicBoolean canRun = new AtomicBoolean(true);

            // Before init: no-op.
            check(!rt.drainPendingNetC2s(), "i195: drainPendingNetC2s before init is no-op");
            check(!rt.scheduleNetC2sDrain(queue::add, canRun::get), "i195: schedule before init is no-op");

            rt.init(0L);
            check(rt.registerNetChannel(chan), "i195: register channel");
            check(!rt.hasPendingNetC2s(), "i195: empty ring not pending");
            check(!rt.drainPendingNetC2s(), "i195: empty drain is no-op");
            check(!rt.scheduleNetC2sDrain(queue::add, canRun::get), "i195: empty schedule is no-op");

            List<String> received = new ArrayList<>();
            AtomicInteger repliesSent = new AtomicInteger();
            AtomicBoolean reentrantResult = new AtomicBoolean(true);
            rt.setNetS2cSender((playerId, ch, payload, off, len) -> {
                repliesSent.incrementAndGet();
                return true;
            });
            b.onDispatch = () -> {
                if (b.dispatchedHooks.get(b.dispatchedHooks.size() - 1).longValue() != HostAbi.HOOK_NET_C2S) {
                    return;
                }
                // Re-entrant drain during HOOK_NET_C2S must be ignored.
                reentrantResult.set(rt.drainPendingNetC2s());
                long[] meta = new long[3];
                byte[] pkt;
                while ((pkt = rt.popAnyPacketArena(false, meta)) != null) {
                    received.add(new String(pkt, StandardCharsets.UTF_8));
                    pushRawPacketArena(rt.packetArena(), HostAbi.PACKET_S2C_OFF, chanHash, (int) meta[1], pkt);
                    rt.rings().serverCmd.tryPush(bell0, 0, bell0.length);
                }
            };

            // 1a. Coalescing: 3 enqueues submit only 1 task, and 1 run drains all 3 + replies.
            for (int i = 0; i < 3; i++) {
                byte[] body = ("m" + i).getBytes(StandardCharsets.UTF_8);
                check(rt.decodeAndEnqueueRemotePayload(false, 7L, chan, body), "i195: enqueue m" + i);
                boolean scheduled = rt.scheduleNetC2sDrain(queue::add, canRun::get);
                check(scheduled == (i == 0), "i195: coalesce enqueue " + i);
            }
            checkEq(1, queue.size(), "i195: exactly one drain task queued");
            checkEq(0, countHook(b, HostAbi.HOOK_NET_C2S), "i195: not dispatched before task runs");

            queue.poll().run();
            check(!reentrantResult.get(), "i195: re-entrant drainPendingNetC2s returned false");
            checkEq(1, countHook(b, HostAbi.HOOK_NET_C2S), "i195: HOOK_NET_C2S dispatched once without tick");
            check(Arrays.asList("m0", "m1", "m2").equals(received),
                "i195: all 3 payloads delivered in order, got " + received);
            checkEq(3, repliesSent.get(), "i195: serverCmd replies drained immediately");
            check(!rt.hasPendingNetC2s(), "i195: ring empty after drain");
            check(queue.isEmpty(), "i195: no extra follow-up task queued when ring is empty");

            // 1b. Bounded flood: producer enqueues inside onDispatch; single task stops at MAX_C2S_DRAIN_PASSES
            //     and re-schedules instead of starving the server thread.
            AtomicInteger floodRemaining = new AtomicInteger(HostCoreRuntime.MAX_C2S_DRAIN_PASSES + 2);
            int hooksBeforeFlood = countHook(b, HostAbi.HOOK_NET_C2S);
            b.onDispatch = () -> {
                long[] meta = new long[3];
                while (rt.popAnyPacketArena(false, meta) != null) {
                    // consume
                }
                if (floodRemaining.decrementAndGet() > 0) {
                    byte[] next = "f".getBytes(StandardCharsets.UTF_8);
                    rt.decodeAndEnqueueRemotePayload(false, 7L, chan, next);
                }
            };
            check(rt.decodeAndEnqueueRemotePayload(false, 7L, chan, "f0".getBytes(StandardCharsets.UTF_8)),
                "i195: enqueue flood seed");
            check(rt.scheduleNetC2sDrain(queue::add, canRun::get), "i195: schedule flood seed");
            queue.poll().run();
            checkEq(hooksBeforeFlood + HostCoreRuntime.MAX_C2S_DRAIN_PASSES,
                countHook(b, HostAbi.HOOK_NET_C2S), "i195: single task bounded to MAX_C2S_DRAIN_PASSES");
            check(rt.hasPendingNetC2s(), "i195: remaining flood packet still pending");
            checkEq(1, queue.size(), "i195: follow-up task re-scheduled after bound");
            queue.poll().run();
            check(!rt.hasPendingNetC2s(), "i195: follow-up task drained remaining flood packets");
            check(queue.isEmpty(), "i195: queue empty after flood finishes");

            // 1c. No-progress guard: mod leaves packet unread -> must not spin-reschedule.
            b.onDispatch = null;
            int hooksBeforeUnread = countHook(b, HostAbi.HOOK_NET_C2S);
            check(rt.decodeAndEnqueueRemotePayload(false, 7L, chan, "stay".getBytes(StandardCharsets.UTF_8)),
                "i195: enqueue unread packet");
            check(rt.scheduleNetC2sDrain(queue::add, canRun::get), "i195: schedule unread packet");
            queue.poll().run();
            checkEq(hooksBeforeUnread + 1, countHook(b, HostAbi.HOOK_NET_C2S),
                "i195: unread packet dispatched once without spinning");
            check(queue.isEmpty(), "i195: unread packet does not re-schedule");
            check(rt.hasPendingNetC2s(), "i195: unread packet retained for safety net");

            // 1d. onServerTick safety net still drains leftover pending C2S packets.
            b.onDispatch = () -> {
                long[] meta = new long[3];
                while (rt.popAnyPacketArena(false, meta) != null) {
                    // consume
                }
            };
            rt.onServerTick();
            check(!rt.hasPendingNetC2s(), "i195: onServerTick safety net drained leftover packet");

            // 1e. Rejected executor clears coalescing flag so a later schedule succeeds.
            check(rt.decodeAndEnqueueRemotePayload(false, 7L, chan, "rej".getBytes(StandardCharsets.UTF_8)),
                "i195: enqueue before reject");
            check(!rt.scheduleNetC2sDrain(r -> { throw new RejectedExecutionException("stop"); }, canRun::get),
                "i195: rejected executor returns false");
            check(rt.scheduleNetC2sDrain(queue::add, canRun::get),
                "i195: schedule succeeds after rejected executor");

            // 1f. canRun == false (e.g. inline execution on wrong thread during stop race) is a no-op
            //     and clears the coalescing flag.
            canRun.set(false);
            int hooksBeforeBlocked = countHook(b, HostAbi.HOOK_NET_C2S);
            queue.poll().run();
            checkEq(hooksBeforeBlocked, countHook(b, HostAbi.HOOK_NET_C2S),
                "i195: canRun=false skips dispatch");
            canRun.set(true);

            // 1g. onServerStop invalidates already-queued task and allows fresh scheduling afterward.
            check(rt.scheduleNetC2sDrain(queue::add, canRun::get), "i195: schedule before onServerStop");
            Runnable staleStopTask = queue.poll();
            rt.onServerStop();
            staleStopTask.run();
            checkEq(hooksBeforeBlocked, countHook(b, HostAbi.HOOK_NET_C2S),
                "i195: stale task from before onServerStop is a no-op");
            check(rt.scheduleNetC2sDrain(queue::add, canRun::get),
                "i195: fresh schedule succeeds after onServerStop");
            queue.poll().run();
            checkEq(hooksBeforeBlocked + 1, countHook(b, HostAbi.HOOK_NET_C2S),
                "i195: fresh task after onServerStop dispatches");
            check(!rt.hasPendingNetC2s(), "i195: ring drained after restart");

            // 1h. Shutdown invalidates queued task and turns schedule/drain into no-ops.
            check(rt.decodeAndEnqueueRemotePayload(false, 7L, chan, "bye".getBytes(StandardCharsets.UTF_8)),
                "i195: enqueue before shutdown");
            check(rt.scheduleNetC2sDrain(queue::add, canRun::get), "i195: schedule before shutdown");
            Runnable staleShutdownTask = queue.poll();
            int hooksBeforeShutdown = countHook(b, HostAbi.HOOK_NET_C2S);
            rt.shutdown();
            staleShutdownTask.run();
            check(!rt.drainPendingNetC2s(), "i195: drainPendingNetC2s after shutdown is no-op");
            check(!rt.scheduleNetC2sDrain(queue::add, canRun::get), "i195: schedule after shutdown is no-op");
            check(!rt.hasPendingNetC2s(), "i195: hasPendingNetC2s after shutdown is false");
            checkEq(hooksBeforeShutdown, countHook(b, HostAbi.HOOK_NET_C2S),
                "i195: no HOOK_NET_C2S dispatched after shutdown");
        } finally {
            rt.shutdown();
        }

        // 2. Inactive HOOK_NET_C2S does not schedule or dispatch.
        MockBackend idleB = new MockBackend();
        idleB.hooksMask = 0L;
        HostCoreRuntime idleRt = new HostCoreRuntime(idleB, tmp.resolve("i195-idle"), HostAbi.MC_26_4_1, true, false, true);
        try {
            idleRt.init(0L);
            check(idleRt.registerNetChannel(chan), "i195-idle: register channel");
            check(idleRt.decodeAndEnqueueRemotePayload(false, 1L, chan, "x".getBytes(StandardCharsets.UTF_8)),
                "i195-idle: enqueue");
            ConcurrentLinkedQueue<Runnable> q = new ConcurrentLinkedQueue<>();
            check(!idleRt.scheduleNetC2sDrain(q::add, () -> true), "i195-idle: no schedule when hook inactive");
            check(!idleRt.drainPendingNetC2s(), "i195-idle: no drain when hook inactive");
            check(q.isEmpty(), "i195-idle: queue stays empty");
        } finally {
            idleRt.shutdown();
        }

        // 3. Concurrent multi-producer stress: no enqueue is stranded without calling onServerTick.
        MockBackend concB = new MockBackend();
        concB.hooksMask = HostAbi.HOOK_NET_C2S;
        HostCoreRuntime concRt = new HostCoreRuntime(concB, tmp.resolve("i195-conc"), HostAbi.MC_26_4_1, true, false, true);
        try {
            concRt.init(0L);
            check(concRt.registerNetChannel(chan), "i195-conc: register channel");
            final int producers = 4;
            final int perProducer = 200;
            final int total = producers * perProducer;
            ConcurrentLinkedQueue<Runnable> srvQueue = new ConcurrentLinkedQueue<>();
            AtomicInteger consumed = new AtomicInteger();
            AtomicInteger enqueued = new AtomicInteger();
            AtomicInteger tasksSubmitted = new AtomicInteger();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(producers);
            concB.onDispatch = () -> {
                long[] meta = new long[3];
                while (concRt.popAnyPacketArena(false, meta) != null) {
                    consumed.incrementAndGet();
                }
            };
            Thread[] threads = new Thread[producers];
            for (int p = 0; p < producers; p++) {
                final int pid = p;
                threads[p] = new Thread(() -> {
                    try {
                        start.await();
                        byte[] payload = new byte[] { (byte) pid, 1, 2, 3 };
                        for (int i = 0; i < perProducer; i++) {
                            while (!concRt.decodeAndEnqueueRemotePayload(false, pid + 1L, chan, payload)) {
                                Thread.onSpinWait();
                            }
                            enqueued.incrementAndGet();
                            if (concRt.scheduleNetC2sDrain(srvQueue::add, () -> true)) {
                                tasksSubmitted.incrementAndGet();
                            }
                        }
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    } finally {
                        done.countDown();
                    }
                }, "i195-prod-" + pid);
                threads[p].start();
            }
            start.countDown();
            long deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while ((done.getCount() > 0 || !srvQueue.isEmpty()) && System.nanoTime() < deadlineNs) {
                Runnable task = srvQueue.poll();
                if (task != null) {
                    task.run();
                } else {
                    Thread.onSpinWait();
                }
            }
            for (Thread t : threads) {
                t.join(2000L);
            }
            check(failure.get() == null, "i195-conc: no producer failure: " + failure.get());
            checkEq(total, enqueued.get(), "i195-conc: all packets enqueued");
            checkEq(total, consumed.get(), "i195-conc: all packets drained without onServerTick");
            check(!concRt.hasPendingNetC2s(), "i195-conc: no stranded C2S packets");
            check(tasksSubmitted.get() > 0 && tasksSubmitted.get() <= total,
                "i195-conc: valid submitted task count " + tasksSubmitted.get());
        } finally {
            concRt.shutdown();
        }
    }
    private static byte[] buildBmodClotWithMmet(int mcCode, int bmodAbi, long sdkSchemaHash, String marrowVer)
        throws IOException {
        byte[] ver = marrowVer.getBytes(StandardCharsets.UTF_8);
        ByteBuffer mmet = ByteBuffer.allocate(VersionPolicy.MMET_HEADER_BYTES + ver.length)
            .order(ByteOrder.LITTLE_ENDIAN);
        mmet.putInt(0, VersionPolicy.FOURCC_MMET);
        mmet.putInt(4, VersionPolicy.MMET_FORMAT_VERSION);
        mmet.putInt(8, mcCode);
        mmet.putInt(12, bmodAbi);
        mmet.putInt(16, 3);
        mmet.putInt(20, VersionPolicy.NET_ABI_VERSION);
        mmet.putLong(24, sdkSchemaHash);
        mmet.putLong(32, 0L);
        mmet.putInt(40, 5141);
        mmet.putInt(44, ver.length);
        mmet.position(VersionPolicy.MMET_HEADER_BYTES);
        mmet.put(ver);
        byte[] mmetBytes = mmet.array();
        byte[] bmodBytes = "fake-bmod".getBytes(StandardCharsets.US_ASCII);

        int mmetOff = 48;
        int bmodOff = mmetOff + mmetBytes.length;
        byte[] binSec = new byte[bmodOff + bmodBytes.length];
        Xxh64.putLe32(binSec, 0, 2);
        Xxh64.putLe32(binSec, 16, VersionPolicy.FOURCC_MMET);
        Xxh64.putLe32(binSec, 20, mmetOff);
        Xxh64.putLe32(binSec, 24, mmetBytes.length);
        Xxh64.putLe32(binSec, 32, VersionPolicy.FOURCC_BMOD);
        Xxh64.putLe32(binSec, 36, bmodOff);
        Xxh64.putLe32(binSec, 40, bmodBytes.length);
        System.arraycopy(mmetBytes, 0, binSec, mmetOff, mmetBytes.length);
        System.arraycopy(bmodBytes, 0, binSec, bmodOff, bmodBytes.length);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[HostCoreRuntime.CLOT_HEADER_AND_DIR_BYTES]);
        pad64(out);
        int offGran = out.size() >>> 6;
        out.write(binSec);
        pad64(out);
        byte[] img = out.toByteArray();
        System.arraycopy("CLOTIMG1".getBytes(StandardCharsets.US_ASCII), 0, img, 0, 8);
        Xxh64.putLe32(img, 8, 1);
        Xxh64.putLe32(img, 12, 1);
        HostCoreRuntime.putLe64(img, 16, img.length);
        Xxh64.putLe32(img, 24, 0);
        Xxh64.putLe32(img, 28, HostCoreRuntime.CLOT_MIN_SECTIONS);
        int base = HostCoreRuntime.CLOT_HEADER_BYTES + HostCoreRuntime.SECT_BIN_TABLES * 16;
        Xxh64.putLe32(img, base, offGran);
        Xxh64.putLe32(img, base + 4, 2);
        HostCoreRuntime.putLe64(img, base + 8, binSec.length);
        Blake3.Hasher h = new Blake3.Hasher();
        h.update(img, 0, 32);
        h.update(img, HostCoreRuntime.CLOT_HEADER_BYTES, img.length - HostCoreRuntime.CLOT_HEADER_BYTES);
        System.arraycopy(h.digest(), 0, img, 32, 32);
        return img;
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static void testIssue254LoadFailureDiagnosticsAndNotices(Path tmp) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("i254"));
        String msgLp = "lightprobe did not start: bmod SDK schema requires Gpu op count 25, host provides 24"
            + " (built with Marrow 0.3.6; this host is Marrow 0.3.5)."
            + " Update Marrow to 0.3.6 or newer, or rebuild the mod for Marrow 0.3.5.";
        String msgOther = "otherprobe did not start: bmod SDK schema requires Ui op count 99, host provides 40.";
        String msgBroken = "broken.bmod.dll did not start: load_bmod_file: msys_dyn_load_slot failed (-3).";

        // 1. Client with agentEnabled=false (-Dmarrow.agent=false): init drains every distinct load failure
        //    to diagRing, stderr (once per distinct failure, no duplicates), and client notice queue.
        MockBackend bOff = new MockBackend();
        HostCoreRuntime rtOff = new HostCoreRuntime(bOff, dir.resolve("client-no-agent"), HostAbi.MC_26_4_1, true, false, false);
        java.io.PrintStream prevErr = System.err;
        try {
            bOff.onInit = () -> {
                rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                    HostDiagRing.Severity.ERROR, 0, "MOD_SDK_MISMATCH", msgLp));
                rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                    HostDiagRing.Severity.ERROR, 0, "MOD_SDK_MISMATCH", msgLp));
                rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                    HostDiagRing.Severity.ERROR, 1, "MOD_SDK_MISMATCH", msgOther));
                rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                    HostDiagRing.Severity.ERROR, -1, "MOD_LOAD_FAILED", msgBroken));
                // Non-load-failure errors keep echo-once-per-code behavior.
                rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                    HostDiagRing.Severity.ERROR, 2, "MOD_OOM", "first oom"));
                rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                    HostDiagRing.Severity.ERROR, 2, "MOD_OOM", "second oom"));
            };
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            System.setErr(new java.io.PrintStream(errBuf, true, StandardCharsets.UTF_8));
            try {
                check(rtOff.init(0L), "i254: init succeeds with agentEnabled=false");
            } finally {
                System.setErr(prevErr);
            }
            String errText = errBuf.toString(StandardCharsets.UTF_8);
            checkEq(2, countDiag(rtOff.diagnostics(), "MOD_SDK_MISMATCH"), "i254: 2 distinct MOD_SDK_MISMATCH, dup dropped");
            checkEq(1, countDiag(rtOff.diagnostics(), "MOD_LOAD_FAILED"), "i254: 1 MOD_LOAD_FAILED");
            check(hasDiag(rtOff.diagnostics(), HostDiagRing.Severity.ERROR, "MOD_SDK_MISMATCH"), "i254: MOD_SDK_MISMATCH ERROR");
            check(hasDiag(rtOff.diagnostics(), HostDiagRing.Severity.ERROR, "MOD_LOAD_FAILED"), "i254: MOD_LOAD_FAILED ERROR");
            checkEq(1, countOccurrences(errText, "[Marrow ERROR] MOD_SDK_MISMATCH: " + msgLp),
                "i254: lightprobe echoed to stderr exactly once: " + errText);
            checkEq(1, countOccurrences(errText, "[Marrow ERROR] MOD_SDK_MISMATCH: " + msgOther),
                "i254: second MOD_SDK_MISMATCH also echoed to stderr once: " + errText);
            checkEq(1, countOccurrences(errText, "[Marrow ERROR] MOD_LOAD_FAILED: " + msgBroken),
                "i254: MOD_LOAD_FAILED echoed to stderr once: " + errText);
            checkEq(1, countOccurrences(errText, "[Marrow ERROR] MOD_OOM:"),
                "i254: non-load-failure ERROR still echoes once per code: " + errText);
            check(!bOff.configs.containsKey(HostCoreRuntime.CFG_HOST_DIAG),
                "i254: host.diag not pushed when agentEnabled=false");

            check(rtOff.hasPendingLoadFailureNotices(), "i254: client notices queued");
            List<String> notices = rtOff.drainPendingLoadFailureNotices();
            check(Arrays.asList(msgLp, msgOther, msgBroken).equals(notices),
                "i254: notices drained in order without duplicates or MOD_OOM, got " + notices);
            check(!rtOff.hasPendingLoadFailureNotices(), "i254: notices flag cleared after drain");
            check(rtOff.drainPendingLoadFailureNotices().isEmpty(), "i254: second drain is empty");
        } finally {
            System.setErr(prevErr);
            rtOff.shutdown();
        }

        // 2. Client with agentEnabled=true: init, post-init mountClots, CLOT_ABI_MISMATCH, and hot reload
        //    all drain immediately and publish host.diag; older ABI 4 prefix schema hash is still accepted.
        Path oldPrefixClot = dir.resolve("older-abi4.clot");
        Files.write(oldPrefixClot, buildBmodClotWithMmet(
            HostAbi.MC_26_4_1, VersionPolicy.BMOD_ABI_VERSION, 0x57A83DF823EDF11FL, "0.3.4"));
        Path oldAbiClot = dir.resolve("jei-abi3.clot");
        Files.write(oldAbiClot, buildBmodClotWithMmet(HostAbi.MC_26_4_1, 3, 0L, "0.3.3"));

        MockBackend bOn = new MockBackend();
        HostCoreRuntime rtOn = new HostCoreRuntime(bOn, dir.resolve("client-agent"), HostAbi.MC_26_4_1, true, true, false);
        try {
            bOn.onInit = () -> rtOn.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                HostDiagRing.Severity.ERROR, 0, "MOD_SDK_MISMATCH", msgLp));
            ByteArrayOutputStream initErr = new ByteArrayOutputStream();
            System.setErr(new java.io.PrintStream(initErr, true, StandardCharsets.UTF_8));
            try {
                check(rtOn.init(0L), "i254-on: init succeeds");
            } finally {
                System.setErr(prevErr);
            }
            String initDiag = String.valueOf(bOn.configs.get(HostCoreRuntime.CFG_HOST_DIAG));
            check(initDiag.contains("\"MOD_SDK_MISMATCH\"") && initDiag.contains("lightprobe"),
                "i254-on: init publishes MOD_SDK_MISMATCH to host.diag before first tick: " + initDiag);
            checkEq(1, rtOn.drainPendingLoadFailureNotices().size(), "i254-on: init notice queued");

            String postMsg = "postprobe did not start: bmod SDK schema hash mismatch: got 1, expected 2.";
            bOn.onMmapClot = () -> rtOn.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                HostDiagRing.Severity.ERROR, 1, "MOD_SDK_MISMATCH", postMsg));
            ByteArrayOutputStream mountErr = new ByteArrayOutputStream();
            System.setErr(new java.io.PrintStream(mountErr, true, StandardCharsets.UTF_8));
            int mounted;
            try {
                mounted = rtOn.mountClots(Arrays.asList(oldPrefixClot, oldAbiClot));
            } finally {
                System.setErr(prevErr);
            }
            checkEq(1, mounted, "i254-on: ABI 4 older-schema clot accepted, ABI 3 clot refused");
            String mountErrText = mountErr.toString(StandardCharsets.UTF_8);
            checkEq(1, countOccurrences(mountErrText, "[Marrow ERROR] MOD_SDK_MISMATCH: " + postMsg),
                "i254-on: mountClots drains post-init MOD_SDK_MISMATCH immediately to stderr: " + mountErrText);
            checkEq(1, countOccurrences(mountErrText, "[Marrow ERROR] CLOT_ABI_MISMATCH:"),
                "i254-on: CLOT_ABI_MISMATCH echoed once: " + mountErrText);
            String mountDiag = String.valueOf(bOn.configs.get(HostCoreRuntime.CFG_HOST_DIAG));
            check(mountDiag.contains("postprobe") && mountDiag.contains("\"CLOT_ABI_MISMATCH\""),
                "i254-on: mountClots publishes host.diag immediately: " + mountDiag);
            List<String> mountNotices = rtOn.drainPendingLoadFailureNotices();
            checkEq(2, mountNotices.size(), "i254-on: both CLOT_ABI_MISMATCH and post-init MOD_SDK_MISMATCH queued");
            check(mountNotices.get(0).contains("jei-abi3.clot") && mountNotices.get(1).equals(postMsg),
                "i254-on: mount notice contents: " + mountNotices);

            // Hot reload failure emitted during pollControl is drained on the same client tick.
            String reloadMsg = "lightprobe reload failed: the mod is stopped, it saved no state: bmod SDK schema requires Gpu op count 26, host provides 25.";
            bOn.onPollControl = () -> rtOn.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                HostDiagRing.Severity.ERROR, 0, "MOD_SDK_MISMATCH", reloadMsg));
            ByteArrayOutputStream reloadErr = new ByteArrayOutputStream();
            System.setErr(new java.io.PrintStream(reloadErr, true, StandardCharsets.UTF_8));
            try {
                rtOn.onClientTick();
            } finally {
                System.setErr(prevErr);
            }
            String reloadErrText = reloadErr.toString(StandardCharsets.UTF_8);
            checkEq(1, countOccurrences(reloadErrText, "[Marrow ERROR] MOD_SDK_MISMATCH: " + reloadMsg),
                "i254-on: hot reload failure echoed once on client tick: " + reloadErrText);
            check(String.valueOf(bOn.configs.get(HostCoreRuntime.CFG_HOST_DIAG)).contains("Gpu op count 26"),
                "i254-on: hot reload failure published to host.diag");
            check(Collections.singletonList(reloadMsg).equals(rtOn.drainPendingLoadFailureNotices()),
                "i254-on: hot reload failure queued as one-time notice");
        } finally {
            System.setErr(prevErr);
            rtOn.shutdown();
        }

        // 3. Dedicated server with agentEnabled=false: drains to diagRing + stderr, never queues client notices.
        MockBackend bSrv = new MockBackend();
        HostCoreRuntime rtSrv = new HostCoreRuntime(bSrv, dir.resolve("ded-srv"), HostAbi.MC_26_4_1, true, false, true);
        try {
            bSrv.onInit = () -> rtSrv.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                HostDiagRing.Severity.ERROR, 0, "MOD_SDK_MISMATCH", msgLp));
            ByteArrayOutputStream srvErr = new ByteArrayOutputStream();
            System.setErr(new java.io.PrintStream(srvErr, true, StandardCharsets.UTF_8));
            try {
                check(rtSrv.init(0L), "i254-srv: init succeeds");
                rtSrv.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                    HostDiagRing.Severity.ERROR, -1, "MOD_LOAD_FAILED", msgBroken));
                rtSrv.onServerTick();
            } finally {
                System.setErr(prevErr);
            }
            String srvErrText = srvErr.toString(StandardCharsets.UTF_8);
            checkEq(1, countOccurrences(srvErrText, "[Marrow ERROR] MOD_SDK_MISMATCH: " + msgLp),
                "i254-srv: init MOD_SDK_MISMATCH echoed once: " + srvErrText);
            checkEq(1, countOccurrences(srvErrText, "[Marrow ERROR] MOD_LOAD_FAILED: " + msgBroken),
                "i254-srv: tick MOD_LOAD_FAILED echoed once: " + srvErrText);
            check(!rtSrv.hasPendingLoadFailureNotices(), "i254-srv: dedicated server skips client notices");
            check(rtSrv.drainPendingLoadFailureNotices().isEmpty(), "i254-srv: drain returns empty");
        } finally {
            System.setErr(prevErr);
            rtSrv.shutdown();
        }
    }

    private static void testIssue342ShaderZipErrorDiagnostics(Path tmp) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("i342"));
        String lowerMsg = "photon-v1-4: core pass 'deferred' failed to lower: "
            + "unsupported interface variable type CloudsParameters on clouds_params";
        String ctrlRaw = "bad-pack: line1 \r\n line2\t\u001b[31mred\u0000mid\u007fend\u0085nel\u2028ls\u2029ps\r\n";
        String ctrlClean = "bad-pack: line1 line2 [31mred mid end nel ls ps";
        String noPackMsg = "zip pack index 1099 out of range (discovered 1)";
        String missingMsg = "DoesNotExist.zip: shaderpack not found: DoesNotExist.zip";
        String oversized = "huge-pack: " + "x".repeat(900);

        // 1. Client with agentEnabled=false (-Dmarrow.agent=false): init, onFrameBegin, and onClientTick
        //    drain SHADER_ZIP_ERROR into diagnostics() and print a single sanitized [bloodstream-zip] ERROR
        //    line to stderr with no [Marrow ERROR] duplicate and no repeated-record spam.
        MockBackend bOff = new MockBackend();
        bOff.hooksMask = HostAbi.HOOK_FRAME_BEGIN;
        HostCoreRuntime rtOff = new HostCoreRuntime(
            bOff, dir.resolve("client-no-agent"), HostAbi.MC_26_4_1, true, false, false);
        java.io.PrintStream prevErr = System.err;
        try {
            bOff.onInit = () -> {
                rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                    HostDiagRing.Severity.ERROR, -1, HostCoreRuntime.DIAG_SHADER_ZIP_ERROR, lowerMsg));
                rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                    HostDiagRing.Severity.ERROR, -1, HostCoreRuntime.DIAG_SHADER_ZIP_ERROR, lowerMsg));
            };
            ByteArrayOutputStream initBuf = new ByteArrayOutputStream();
            System.setErr(new java.io.PrintStream(initBuf, true, StandardCharsets.UTF_8));
            try {
                check(rtOff.init(0L), "i342: init succeeds with agentEnabled=false");
            } finally {
                System.setErr(prevErr);
            }
            String initErr = initBuf.toString(StandardCharsets.UTF_8);
            checkEq(1, countDiag(rtOff.diagnostics(), "SHADER_ZIP_ERROR"), "i342: init records 1, drops dup");
            check(hasDiag(rtOff.diagnostics(), HostDiagRing.Severity.ERROR, "SHADER_ZIP_ERROR"),
                "i342: SHADER_ZIP_ERROR severity ERROR");
            checkEq(1, countOccurrences(initErr, "[bloodstream-zip] ERROR " + lowerMsg),
                "i342: init prints [bloodstream-zip] ERROR once: " + initErr);
            checkEq(0, countOccurrences(initErr, "[Marrow ERROR]"),
                "i342: no redundant [Marrow ERROR] line: " + initErr);
            check(!bOff.configs.containsKey(HostCoreRuntime.CFG_HOST_DIAG),
                "i342: host.diag not pushed when agentEnabled=false");
            check(!rtOff.hasPendingLoadFailureNotices(),
                "i342: shader zip error does not queue mod load failure notice");

            // Frame 1: HOOK_FRAME_BEGIN pushes a message with CR/LF and control chars; drained immediately.
            bOff.onDispatch = () -> {
                rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                    HostDiagRing.Severity.ERROR, -1, "SHADER_ZIP_ERROR", ctrlRaw));
                // Same error after sanitization is also deduplicated.
                rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                    HostDiagRing.Severity.ERROR, -1, "SHADER_ZIP_ERROR", ctrlClean));
            };
            ByteArrayOutputStream frameBuf = new ByteArrayOutputStream();
            System.setErr(new java.io.PrintStream(frameBuf, true, StandardCharsets.UTF_8));
            try {
                rtOff.onFrameBegin();
            } finally {
                System.setErr(prevErr);
                bOff.onDispatch = null;
            }
            String frameErr = frameBuf.toString(StandardCharsets.UTF_8);
            String expectedFrameLine = "[bloodstream-zip] ERROR " + ctrlClean;
            check(frameErr.equals(expectedFrameLine + System.lineSeparator()),
                "i342: onFrameBegin prints exactly one sanitized line, got: " + frameErr);
            checkEq(2, countDiag(rtOff.diagnostics(), "SHADER_ZIP_ERROR"),
                "i342: sanitized duplicate dropped in diagRing");

            // Client tick: empty-pack error, oversized error, and blank/control-only error.
            rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                HostDiagRing.Severity.ERROR, -1, "SHADER_ZIP_ERROR", noPackMsg));
            rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                HostDiagRing.Severity.ERROR, -1, "SHADER_ZIP_ERROR", oversized));
            rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                HostDiagRing.Severity.ERROR, -1, "SHADER_ZIP_ERROR", "\r\n\t  "));
            ByteArrayOutputStream tickBuf = new ByteArrayOutputStream();
            System.setErr(new java.io.PrintStream(tickBuf, true, StandardCharsets.UTF_8));
            try {
                rtOff.onClientTick();
            } finally {
                System.setErr(prevErr);
            }
            String tickErr = tickBuf.toString(StandardCharsets.UTF_8);
            String[] tickLines = tickErr.split("\\R");
            checkEq(3, tickLines.length, "i342: 3 single-line stderr records on tick: " + tickErr);
            check(tickLines[0].equals("[bloodstream-zip] ERROR " + noPackMsg),
                "i342: empty-pack format: " + tickLines[0]);
            String prefix = "[bloodstream-zip] ERROR ";
            check(tickLines[1].startsWith(prefix + "huge-pack: ")
                && tickLines[1].endsWith("...")
                && tickLines[1].length() == prefix.length() + 640,
                "i342: oversized message bounded to 640 chars: len=" + tickLines[1].length());
            check(tickLines[2].equals("[bloodstream-zip] ERROR unknown error"),
                "i342: blank/control-only becomes unknown error: " + tickLines[2]);
            checkEq(0, countOccurrences(tickErr, "[Marrow ERROR]"),
                "i342: no [Marrow ERROR] on tick: " + tickErr);

            // Surrogate-safe truncation and non-truncating trailing whitespace/newlines.
            String exact640 = "a".repeat(640);
            check(HostCoreRuntime.sanitizeShaderZipError(exact640 + "\r\n   ").equals(exact640),
                "i342: trailing CR/LF/spaces do not truncate exact 640-char message");
            String surr = "a".repeat(636) + "\uD83D\uDE00" + "zzzz";
            String surrOut = HostCoreRuntime.sanitizeShaderZipError(surr);
            check(surrOut.equals("a".repeat(636) + "..."),
                "i342: truncation does not split UTF-16 surrogate pair: " + surrOut);
        } finally {
            System.setErr(prevErr);
            rtOff.shutdown();
        }

        // 2. Client with agentEnabled=true: onFrameBegin drains SHADER_ZIP_ERROR and publishes host.diag.
        MockBackend bOn = new MockBackend();
        bOn.hooksMask = HostAbi.HOOK_FRAME_BEGIN;
        HostCoreRuntime rtOn = new HostCoreRuntime(
            bOn, dir.resolve("client-agent"), HostAbi.MC_26_4_1, true, true, false);
        try {
            check(rtOn.init(0L), "i342-on: init succeeds");
            rtOn.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                HostDiagRing.Severity.ERROR, -1, "SHADER_ZIP_ERROR", missingMsg));
            ByteArrayOutputStream onBuf = new ByteArrayOutputStream();
            System.setErr(new java.io.PrintStream(onBuf, true, StandardCharsets.UTF_8));
            try {
                rtOn.onFrameBegin();
            } finally {
                System.setErr(prevErr);
            }
            String onErr = onBuf.toString(StandardCharsets.UTF_8);
            checkEq(1, countOccurrences(onErr, "[bloodstream-zip] ERROR " + missingMsg),
                "i342-on: echoed once on frame begin: " + onErr);
            checkEq(0, countOccurrences(onErr, "[Marrow ERROR]"),
                "i342-on: no [Marrow ERROR] duplicate: " + onErr);
            String hostDiag = String.valueOf(bOn.configs.get(HostCoreRuntime.CFG_HOST_DIAG));
            check(hostDiag.contains("\"SHADER_ZIP_ERROR\"") && hostDiag.contains(missingMsg),
                "i342-on: host.diag published immediately: " + hostDiag);
        } finally {
            System.setErr(prevErr);
            rtOn.shutdown();
        }

        // 3. Dedicated server with agentEnabled=false: drains safely without client notices.
        MockBackend bSrv = new MockBackend();
        HostCoreRuntime rtSrv = new HostCoreRuntime(
            bSrv, dir.resolve("ded-srv"), HostAbi.MC_26_4_1, true, false, true);
        try {
            check(rtSrv.init(0L), "i342-srv: init succeeds");
            rtSrv.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                HostDiagRing.Severity.ERROR, -1, "SHADER_ZIP_ERROR", noPackMsg));
            ByteArrayOutputStream srvBuf = new ByteArrayOutputStream();
            System.setErr(new java.io.PrintStream(srvBuf, true, StandardCharsets.UTF_8));
            try {
                rtSrv.onServerTick();
            } finally {
                System.setErr(prevErr);
            }
            String srvErr = srvBuf.toString(StandardCharsets.UTF_8);
            checkEq(1, countOccurrences(srvErr, "[bloodstream-zip] ERROR " + noPackMsg),
                "i342-srv: echoed once on server tick: " + srvErr);
            check(!rtSrv.hasPendingLoadFailureNotices(), "i342-srv: no client notices queued");
        } finally {
            System.setErr(prevErr);
            rtSrv.shutdown();
        }

        checkEq(0x743CD49B553E7CC0L, HostAbi.ABI_SCHEMA_HASH, "i342: ABI_SCHEMA_HASH preserved");
    }

    private static void testIssue354ModLogsAndHostWarnOutput(Path tmp) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("i354"));
        java.io.PrintStream prevOut = System.out;
        java.io.PrintStream prevErr = System.err;
        String prevLevel = System.getProperty(HostDiagRing.PROP_LOG_LEVEL);
        try {
            System.clearProperty(HostDiagRing.PROP_LOG_LEVEL);

            // 1. Client + integrated server with agentEnabled=false (-Dmarrow.agent=false):
            //    init, onClientTick, onServerTick, onFrameBegin, and shutdown all drain MOD_LOG
            //    without polluting or evicting HostDiagRing (capacity 2).
            MockBackend bOff = new MockBackend();
            HostDiagRing tinyDiag = new HostDiagRing(2, 5_000L);
            HostCoreRuntime rtOff = new HostCoreRuntime(
                bOff, dir.resolve("client-no-agent"), HostAbi.MC_26_4_1, true, false, false,
                65_536L, 65_536L, 16_384L, tinyDiag);
            try {
                bOff.onInit = () -> {
                    rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.INFO, -1, HostCoreRuntime.DIAG_MOD_LOG, "logprobe\tLGP init info"));
                    rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.WARN, -1, HostCoreRuntime.DIAG_MOD_LOG, "logprobe\tLGP init warn"));
                    rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.ERROR, -1, HostCoreRuntime.DIAG_MOD_LOG, "logprobe\tLGP init error"));
                };
                ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
                ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
                System.setOut(new java.io.PrintStream(outBuf, true, StandardCharsets.UTF_8));
                System.setErr(new java.io.PrintStream(errBuf, true, StandardCharsets.UTF_8));
                try {
                    check(rtOff.init(0L), "i354: init succeeds with agentEnabled=false");
                    tinyDiag.warn("ENTITY_MOUNT_FAIL", "vehicle not found");
                    tinyDiag.error("MOD_SDK_MISMATCH", "needs newer SDK");
                    long recBefore = tinyDiag.totalRecorded();

                    rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.INFO, -1, "MOD_LOG", "logprobe\tLGP client info"));
                    rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.WARN, -1, "MOD_LOG", "logprobe\tLGP client warn"));
                    rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.ERROR, -1, "MOD_LOG", "logprobe\tLGP client error"));
                    rtOff.onClientTick();

                    // Integrated server tick drains immediately without waiting for onClientTick.
                    rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.INFO, -1, "MOD_LOG", "logprobe\tLGP server info"));
                    rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.WARN, -1, "MOD_LOG", "logprobe\tLGP server warn"));
                    rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.ERROR, -1, "MOD_LOG", "logprobe\tLGP server error"));
                    rtOff.onServerTick();

                    // onFrameBegin drains too, plus sanitization, truncation, blank skip, and spoof attempts.
                    rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.ERROR, -1, "MOD_LOG",
                        "evil]\r\n[bloodstream-zip\tline1\r\n[bloodstream-zip] ERROR fake\t\u001b[31m\u0000\u007f\u0085\u2028\u2029end"));
                    rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.INFO, -1, "MOD_LOG", "   \t  \r\n\t "));
                    rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.INFO, -1, "MOD_LOG", "no-tab-payload"));
                    rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.INFO, -1, "MOD_LOG", "   \tblank-id"));
                    String longId = "a".repeat(100);
                    String longMsg = "x".repeat(1500);
                    rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.WARN, -1, "MOD_LOG", longId + "\t" + longMsg));
                    rtOff.onFrameBegin();

                    // MOD_LOG never touches or evicts HostDiagRing entries.
                    checkEq(recBefore, tinyDiag.totalRecorded(), "i354: MOD_LOG does not increment totalRecorded");
                    checkEq(0, countDiag(tinyDiag, "MOD_LOG"), "i354: MOD_LOG not stored in HostDiagRing");
                    check(hasDiag(tinyDiag, HostDiagRing.Severity.WARN, "ENTITY_MOUNT_FAIL"),
                        "i354: ENTITY_MOUNT_FAIL not evicted by MOD_LOG");
                    check(hasDiag(tinyDiag, HostDiagRing.Severity.ERROR, "MOD_SDK_MISMATCH"),
                        "i354: MOD_SDK_MISMATCH not evicted by MOD_LOG");

                    // Shutdown drains remaining MOD_LOG.
                    rtOff.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.INFO, -1, "MOD_LOG", "logprobe\tLGP shutdown info"));
                    rtOff.shutdown();
                } finally {
                    System.setOut(prevOut);
                    System.setErr(prevErr);
                }
                String outText = outBuf.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
                String errText = errBuf.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");

                checkEq(1, countOccurrences(outText, "[Marrow/logprobe INFO] LGP init info\n"), "i354: init info");
                checkEq(1, countOccurrences(errText, "[Marrow/logprobe WARN] LGP init warn\n"), "i354: init warn");
                checkEq(1, countOccurrences(errText, "[Marrow/logprobe ERROR] LGP init error\n"), "i354: init error");
                checkEq(1, countOccurrences(outText, "[Marrow/logprobe INFO] LGP client info\n"), "i354: client info");
                checkEq(1, countOccurrences(errText, "[Marrow/logprobe WARN] LGP client warn\n"), "i354: client warn");
                checkEq(1, countOccurrences(errText, "[Marrow/logprobe ERROR] LGP client error\n"), "i354: client error");
                checkEq(1, countOccurrences(outText, "[Marrow/logprobe INFO] LGP server info\n"), "i354: server info");
                checkEq(1, countOccurrences(errText, "[Marrow/logprobe WARN] LGP server warn\n"), "i354: server warn");
                checkEq(1, countOccurrences(errText, "[Marrow/logprobe ERROR] LGP server error\n"), "i354: server error");
                checkEq(1, countOccurrences(outText, "[Marrow/logprobe INFO] LGP shutdown info\n"), "i354: shutdown info");
                checkEq(1, countOccurrences(errText, "[Marrow WARN] ENTITY_MOUNT_FAIL: vehicle not found\n"),
                    "i354: host WARN echoed");
                checkEq(1, countOccurrences(outText, "[Marrow/unknown INFO] no-tab-payload\n"), "i354: missing tab");
                checkEq(1, countOccurrences(outText, "[Marrow/unknown INFO] blank-id\n"), "i354: blank mod_id");
                checkEq(1, countOccurrences(errText,
                    "[Marrow/evil____bloodstream-zip ERROR] line1 [bloodstream-zip] ERROR fake [31m end\n"),
                    "i354: sanitized control chars and mod_id: " + errText);
                String expectedLongPrefix = "[Marrow/" + "a".repeat(HostCoreRuntime.MAX_MOD_LOG_ID_CHARS) + " WARN] ";
                String expectedLongLine = expectedLongPrefix + "x".repeat(HostCoreRuntime.MAX_MOD_LOG_CHARS - 3) + "...\n";
                checkEq(1, countOccurrences(errText, expectedLongLine), "i354: bounded id and 1024-char msg");

                // No line in stdout or stderr may start with [bloodstream-zip], and no blank-only MOD_LOG line.
                for (String ln : (outText + errText).split("\n")) {
                    if (ln.isEmpty()) {
                        continue;
                    }
                    check(!ln.startsWith("[bloodstream-zip]"), "i354: cannot spoof [bloodstream-zip]: " + ln);
                    check(!ln.equals("[Marrow/unknown INFO] "), "i354: blank MOD_LOG skipped");
                    check(ln.indexOf('\r') < 0 && ln.indexOf('\u001b') < 0
                        && ln.indexOf('\u2028') < 0 && ln.indexOf('\u2029') < 0,
                        "i354: no control chars in emitted line");
                }
            } finally {
                rtOff.shutdown();
            }

            // 2. Dedicated server + -Dmarrow.log.level filtering (info/warn/error/off/invalid).
            MockBackend bSrv = new MockBackend();
            HostCoreRuntime rtSrv = new HostCoreRuntime(
                bSrv, dir.resolve("ded-srv"), HostAbi.MC_26_4_1, true, false, true);
            try {
                check(rtSrv.init(0L), "i354-srv: init succeeds");
                String[] levels = new String[] { null, " WARN ", "Error", "OFF", "bogus" };
                boolean[][] expect = new boolean[][] {
                    { true,  true,  true,  true  }, // default -> info (mod I/W/E, host W)
                    { false, true,  true,  true  }, // warn
                    { false, false, true,  false }, // error
                    { false, false, false, false }, // off
                    { true,  true,  true,  true  }, // invalid -> info
                };
                for (int i = 0; i < levels.length; i++) {
                    if (levels[i] == null) {
                        System.clearProperty(HostDiagRing.PROP_LOG_LEVEL);
                    } else {
                        System.setProperty(HostDiagRing.PROP_LOG_LEVEL, levels[i]);
                    }
                    rtSrv.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.INFO, -1, "MOD_LOG", "srvmod\ti-" + i));
                    rtSrv.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.WARN, -1, "MOD_LOG", "srvmod\tw-" + i));
                    rtSrv.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                        HostDiagRing.Severity.ERROR, -1, "MOD_LOG", "srvmod\te-" + i));
                    ByteArrayOutputStream ob = new ByteArrayOutputStream();
                    ByteArrayOutputStream eb = new ByteArrayOutputStream();
                    System.setOut(new java.io.PrintStream(ob, true, StandardCharsets.UTF_8));
                    System.setErr(new java.io.PrintStream(eb, true, StandardCharsets.UTF_8));
                    try {
                        rtSrv.onServerTick();
                        rtSrv.diagnostics().warn("LVL_WARN_" + i, "hw-" + i);
                        if ("OFF".equals(levels[i])) {
                            rtSrv.diagnostics().error("LVL_ERR_OFF", "critical stays visible");
                        }
                    } finally {
                        System.setOut(prevOut);
                        System.setErr(prevErr);
                    }
                    String ot = ob.toString(StandardCharsets.UTF_8);
                    String et = eb.toString(StandardCharsets.UTF_8);
                    checkEq(expect[i][0] ? 1 : 0, countOccurrences(ot, "[Marrow/srvmod INFO] i-" + i),
                        "i354-lvl[" + levels[i] + "] info");
                    checkEq(expect[i][1] ? 1 : 0, countOccurrences(et, "[Marrow/srvmod WARN] w-" + i),
                        "i354-lvl[" + levels[i] + "] warn");
                    checkEq(expect[i][2] ? 1 : 0, countOccurrences(et, "[Marrow/srvmod ERROR] e-" + i),
                        "i354-lvl[" + levels[i] + "] error");
                    checkEq(expect[i][3] ? 1 : 0, countOccurrences(et, "[Marrow WARN] LVL_WARN_" + i + ": hw-" + i),
                        "i354-lvl[" + levels[i] + "] host warn");
                    if ("OFF".equals(levels[i])) {
                        checkEq(1, countOccurrences(et, "[Marrow ERROR] LVL_ERR_OFF: critical stays visible"),
                            "i354-lvl[OFF] host ERROR stays visible");
                    }
                }
                System.clearProperty(HostDiagRing.PROP_LOG_LEVEL);

                // marrow.log.level is host-only (no IGNORED_PROPERTY, not forwarded); typo warns once (no dup).
                java.util.Properties props = new java.util.Properties();
                props.setProperty("marrow.log.level", "warn");
                props.setProperty("marrow.log.levle", "warn");
                ByteArrayOutputStream pb = new ByteArrayOutputStream();
                System.setErr(new java.io.PrintStream(pb, true, StandardCharsets.UTF_8));
                try {
                    rtSrv.forwardSystemProperties(props);
                } finally {
                    System.setErr(prevErr);
                }
                String pt = pb.toString(StandardCharsets.UTF_8);
                check(!bSrv.configs.containsKey("log.level"), "i354: marrow.log.level not forwarded to backend");
                check(!pt.contains("marrow.log.level"), "i354: marrow.log.level does not trigger IGNORED_PROPERTY");
                checkEq(1, countOccurrences(pt, "IGNORED_PROPERTY"),
                    "i354: IGNORED_PROPERTY printed once without duplicate: " + pt);

                // AGENT_PORT_FALLBACK keeps its single [Marrow] WARN: line with no [Marrow WARN] duplicate.
                rtSrv.rings().diag.tryPush(HostCoreRuntime.encodeNativeDiagRecord(
                    HostDiagRing.Severity.WARN, -1, "AGENT_PORT_FALLBACK", "bound to 41234"));
                ByteArrayOutputStream fb = new ByteArrayOutputStream();
                System.setErr(new java.io.PrintStream(fb, true, StandardCharsets.UTF_8));
                try {
                    rtSrv.onServerTick();
                } finally {
                    System.setErr(prevErr);
                }
                String ft = fb.toString(StandardCharsets.UTF_8);
                checkEq(1, countOccurrences(ft, "[Marrow] WARN: AGENT_PORT_FALLBACK: bound to 41234"),
                    "i354: AGENT_PORT_FALLBACK single line: " + ft);
                checkEq(0, countOccurrences(ft, "[Marrow WARN] AGENT_PORT_FALLBACK"),
                    "i354: no duplicate [Marrow WARN] AGENT_PORT_FALLBACK: " + ft);
            } finally {
                rtSrv.shutdown();
            }

            // 3. #343 asset reload log scanner cannot be spoofed by MOD_LOG or redirected STDOUT/STDERR lines.
            String spoofLog =
                "[12:00:00] [Render thread/INFO]: [STDERR]: [Marrow/evil ERROR] Failed to load model devprobe:models/block/cube.json\n"
                + "[12:00:00] [Render thread/ERROR]: [STDERR]: [Marrow/evil ERROR] Failed to load model devprobe:models/block/cube.json\n"
                + "[12:00:00] [Render thread/WARN]: [STDERR]: [Marrow/evil WARN] Invalid Ogg devprobe:sounds/boom.ogg\n"
                + "[12:00:00] [Render thread/WARN]: [STDOUT]: [Marrow/evil INFO] Invalid Ogg devprobe:sounds/boom.ogg\n"
                + "[12:00:00] [Render thread/WARN]: [STDERR]@.(HostCoreRuntime.java:1): [Marrow/evil WARN] Invalid Ogg devprobe:sounds/boom.ogg\n"
                + "[Marrow/evil ERROR] [x]: Failed to load model devprobe:models/block/cube.json\n"
                + "[Marrow WARN] [x]: Failed to load model devprobe:models/block/cube.json\n"
                + "[12:00:00] [Render thread/ERROR]: [Marrow/evil ERROR] Invalid Ogg devprobe:sounds/boom.ogg\n"
                + "[12:00:00] [Worker-Main-1/ERROR]: Failed to load model devprobe:models/block/real.json\n";
            java.util.TreeMap<String, String> hits = HostCoreRuntime.matchAssetReloadLogErrors(
                spoofLog,
                List.of(
                    "assets/devprobe/models/block/cube.json",
                    "assets/devprobe/sounds/boom.ogg",
                    "assets/devprobe/models/block/real.json"
                ),
                Map.of()
            );
            check(!hits.containsKey("assets/devprobe/models/block/cube.json"), "i354: scanner ignores spoofed model error");
            check(!hits.containsKey("assets/devprobe/sounds/boom.ogg"), "i354: scanner ignores spoofed ogg warning");
            check(hits.containsKey("assets/devprobe/models/block/real.json"), "i354: scanner still catches real vanilla error");

            // 4. HostDiagRing WARN per-code rate limiting, suppressed summary, sanitization, and bounded map.
            final long[] nowNs = new long[] { 1_000_000_000L };
            HostDiagRing ring = new HostDiagRing(64, 5_000L, () -> 1_000L, () -> nowNs[0]);
            ByteArrayOutputStream wb = new ByteArrayOutputStream();
            System.setErr(new java.io.PrintStream(wb, true, StandardCharsets.UTF_8));
            try {
                for (int i = 0; i < 12; i++) {
                    ring.warn("ENTITY_MOUNT_FAIL", "rider=" + i + "\r\n\u001b[31m");
                }
                ring.warn("OTHER_WARN", "independent");
                ring.recordWithoutEcho(HostDiagRing.Severity.WARN, "SILENT_WARN", -1, "must not echo");
                // Oversized warning is bounded to MAX_ECHO_WARN_CHARS.
                ring.warn("BIG_WARN", "w".repeat(1400));

                // Advance past 10 s window: summary for 7 suppressed + new warning.
                nowNs[0] += HostDiagRing.WARN_ECHO_WINDOW_NS;
                ring.warn("ENTITY_MOUNT_FAIL", "rider=after");

                // Singular suppressed summary (deduped duplicate inside 5 s window).
                ring.warn("ONE_WARN", "same");
                ring.warn("ONE_WARN", "same");
                nowNs[0] += HostDiagRing.WARN_ECHO_WINDOW_NS;
                ring.warn("ONE_WARN", "same");
            } finally {
                System.setErr(prevErr);
            }
            String wt = wb.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
            for (int i = 0; i < HostDiagRing.WARN_ECHO_MAX_PER_WINDOW; i++) {
                checkEq(1, countOccurrences(wt, "[Marrow WARN] ENTITY_MOUNT_FAIL: rider=" + i + " [31m\n"),
                    "i354-warn: emitted #" + i);
            }
            for (int i = HostDiagRing.WARN_ECHO_MAX_PER_WINDOW; i < 12; i++) {
                checkEq(0, countOccurrences(wt, "rider=" + i + " "), "i354-warn: suppressed #" + i);
            }
            checkEq(1, countOccurrences(wt, "[Marrow WARN] OTHER_WARN: independent\n"), "i354-warn: independent code");
            checkEq(0, countOccurrences(wt, "SILENT_WARN"), "i354-warn: recordWithoutEcho silent");
            checkEq(1, countOccurrences(wt,
                "[Marrow WARN] BIG_WARN: " + "w".repeat(HostDiagRing.MAX_ECHO_WARN_CHARS - 3) + "...\n"),
                "i354-warn: bounded to 1024 chars");
            checkEq(1, countOccurrences(wt,
                "[Marrow WARN] ENTITY_MOUNT_FAIL: (suppressed 7 warnings in the last 10s)\n"),
                "i354-warn: plural suppressed summary: " + wt);
            checkEq(1, countOccurrences(wt, "[Marrow WARN] ENTITY_MOUNT_FAIL: rider=after\n"),
                "i354-warn: post-rollover warning");
            checkEq(1, countOccurrences(wt,
                "[Marrow WARN] ONE_WARN: (suppressed 1 warning in the last 10s)\n"),
                "i354-warn: singular suppressed summary: " + wt);

            // Bounded warning echo map (never exceeds MAX_WARN_ECHO_CODES) and clear() resets it.
            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            System.setErr(new java.io.PrintStream(sink, true, StandardCharsets.UTF_8));
            try {
                for (int i = 0; i < HostDiagRing.MAX_WARN_ECHO_CODES + 150; i++) {
                    ring.warn("CODE_" + i, "m");
                }
            } finally {
                System.setErr(prevErr);
            }
            checkEq(HostDiagRing.MAX_WARN_ECHO_CODES, ring.trackedWarnEchoCodeCount(),
                "i354-warn: tracked code map bounded");
            ring.clear();
            checkEq(0, ring.trackedWarnEchoCodeCount(), "i354-warn: clear resets tracked code map");

            checkEq(0x743CD49B553E7CC0L, HostAbi.ABI_SCHEMA_HASH, "i354: ABI_SCHEMA_HASH preserved");
        } finally {
            System.setOut(prevOut);
            System.setErr(prevErr);
            if (prevLevel == null) {
                System.clearProperty(HostDiagRing.PROP_LOG_LEVEL);
            } else {
                System.setProperty(HostDiagRing.PROP_LOG_LEVEL, prevLevel);
            }
        }
    }

    private static void testChunkGenEntityTickAndWorldSeed(Path tmp) throws Exception {
        Path dir = tmp.resolve("chunkgen-entitytick");
        Files.createDirectories(dir);

        // 1. dispatchChunkGen packs (cx, cz) into HF_COMBAT_LOOT_POS64, sets HF_DIMENSION_ID,
        //    restores both on exit, and drains server commands outside eventContextLock.
        MockBackend b = new MockBackend();
        b.hooksMask = HostAbi.HOOK_CHUNK_GEN | HostAbi.HOOK_SERVER_TICK | HostAbi.HOOK_ENTITY_TICK;
        HostCoreRuntime rt = new HostCoreRuntime(b, dir.resolve("srv"), HostAbi.MC_26_4_1, true, false, true);
        try {
            // Skipped before init.
            checkEq(0, rt.dispatchChunkGen(0, 0, 0), "chunkgen skipped before init");
            checkEq(0, countHook(b, HostAbi.HOOK_CHUNK_GEN), "no HOOK_CHUNK_GEN before init");

            check(rt.init(0L), "chunkgen init");
            b.dispatchedHooks.clear();

            final AtomicInteger seenDim = new AtomicInteger();
            final long[] seenPos64 = new long[1];
            final AtomicInteger drainedCmds = new AtomicInteger();
            rt.setServerCommandListener(new HostCoreRuntime.ServerCommandListener() {
                @Override
                public boolean onServerCommand(int opcode, int flags, byte[] payload, int offset, int length) {
                    if (opcode == HostAbi.CMD_SET_BLOCK) {
                        drainedCmds.incrementAndGet();
                        return true;
                    }
                    return false;
                }
            });

            OffHeapRegion frame = rt.hostFrame();
            frame.putInt(HostAbi.HF_DIMENSION_ID, 77);
            frame.putLong(HostAbi.HF_COMBAT_LOOT_POS64, 0x1122_3344_5566_7788L);
            b.onDispatch = () -> {
                seenDim.set(frame.getInt(HostAbi.HF_DIMENSION_ID));
                seenPos64[0] = frame.getLong(HostAbi.HF_COMBAT_LOOT_POS64);
                byte[] cmd = HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_SET_BLOCK, 0, new byte[20], 0, 20);
                rt.rings().serverCmd.tryPush(cmd);
            };

            // Chunk (0, 0) in Nether (-1).
            rt.dispatchChunkGen(-1, 0, 0);
            checkEq(1, countHook(b, HostAbi.HOOK_CHUNK_GEN), "HOOK_CHUNK_GEN fired for (0, 0)");
            checkEq(-1, seenDim.get(), "HOOK_CHUNK_GEN (0, 0) dim");
            checkEq(0L, seenPos64[0], "HOOK_CHUNK_GEN (0, 0) packed pos64 is 0");
            checkEq(77, frame.getInt(HostAbi.HF_DIMENSION_ID), "HF_DIMENSION_ID restored after (0, 0)");
            checkEq(0x1122_3344_5566_7788L, frame.getLong(HostAbi.HF_COMBAT_LOOT_POS64),
                "HF_COMBAT_LOOT_POS64 restored after (0, 0)");
            checkEq(1, drainedCmds.get(), "dispatchChunkGen drained server command for (0, 0)");

            // Negative cx, positive cz: (-3, 7).
            rt.dispatchChunkGen(0, -3, 7);
            long wantNegPos = (-3 & 0xFFFF_FFFFL) | ((7 & 0xFFFF_FFFFL) << 32);
            checkEq(0, seenDim.get(), "HOOK_CHUNK_GEN (-3, 7) dim");
            checkEq(wantNegPos, seenPos64[0], "HOOK_CHUNK_GEN (-3, 7) packed pos64");
            checkEq(-3, (int) seenPos64[0], "HOOK_CHUNK_GEN (-3, 7) low i32 cx");
            checkEq(7, (int) (seenPos64[0] >>> 32), "HOOK_CHUNK_GEN (-3, 7) high i32 cz");
            checkEq(77, frame.getInt(HostAbi.HF_DIMENSION_ID), "HF_DIMENSION_ID restored after (-3, 7)");
            checkEq(0x1122_3344_5566_7788L, frame.getLong(HostAbi.HF_COMBAT_LOOT_POS64),
                "HF_COMBAT_LOOT_POS64 restored after (-3, 7)");
            checkEq(2, drainedCmds.get(), "dispatchChunkGen drained server command for (-3, 7)");

            // Both negative: (-1, -2) in End (1).
            rt.dispatchChunkGen(1, -1, -2);
            checkEq(-1, (int) seenPos64[0], "HOOK_CHUNK_GEN (-1, -2) low i32 cx");
            checkEq(-2, (int) (seenPos64[0] >>> 32), "HOOK_CHUNK_GEN (-1, -2) high i32 cz");
            checkEq(1, seenDim.get(), "HOOK_CHUNK_GEN (-1, -2) dim");

            // 2. HOOK_ENTITY_TICK fires once per onServerTick strictly after HOOK_SERVER_TICK,
            //    with stale HF_COMBAT_LOOT_* cleared during dispatch and restored afterward.
            b.dispatchedHooks.clear();
            drainedCmds.set(0);
            frame.putLong(HostAbi.HF_COMBAT_LOOT_ACTOR, 999L);
            frame.putLong(HostAbi.HF_COMBAT_LOOT_TARGET, 888L);
            frame.putLong(HostAbi.HF_COMBAT_LOOT_HASH, 777L);
            frame.putLong(HostAbi.HF_COMBAT_LOOT_POS64, 666L);
            frame.putByte(HostAbi.HF_COMBAT_LOOT_FLAGS, (byte) 0x5A);
            final long[] etMailbox = new long[5];
            final AtomicInteger srvTickDrainedBeforeEt = new AtomicInteger(-1);
            b.onDispatch = () -> {
                long last = b.dispatchedHooks.get(b.dispatchedHooks.size() - 1).longValue();
                if (last == HostAbi.HOOK_ENTITY_TICK) {
                    srvTickDrainedBeforeEt.set(drainedCmds.get());
                    etMailbox[0] = frame.getLong(HostAbi.HF_COMBAT_LOOT_ACTOR);
                    etMailbox[1] = frame.getLong(HostAbi.HF_COMBAT_LOOT_TARGET);
                    etMailbox[2] = frame.getLong(HostAbi.HF_COMBAT_LOOT_HASH);
                    etMailbox[3] = frame.getLong(HostAbi.HF_COMBAT_LOOT_POS64);
                    etMailbox[4] = frame.getByte(HostAbi.HF_COMBAT_LOOT_FLAGS) & 0xFFL;
                }
                byte[] cmd = HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_SET_BLOCK, 0, new byte[20], 0, 20);
                rt.rings().serverCmd.tryPush(cmd);
            };
            rt.onServerTick();
            checkEq(2, b.dispatchedHooks.size(), "onServerTick dispatches SERVER_TICK then ENTITY_TICK");
            checkEq(HostAbi.HOOK_SERVER_TICK, b.dispatchedHooks.get(0).longValue(), "first hook is HOOK_SERVER_TICK");
            checkEq(HostAbi.HOOK_ENTITY_TICK, b.dispatchedHooks.get(1).longValue(), "second hook is HOOK_ENTITY_TICK");
            checkEq(1, srvTickDrainedBeforeEt.get(), "SERVER_TICK commands drained before ENTITY_TICK");
            checkEq(2, drainedCmds.get(), "ENTITY_TICK commands drained after ENTITY_TICK");
            for (int i = 0; i < etMailbox.length; i++) {
                checkEq(0L, etMailbox[i], "HOOK_ENTITY_TICK sees cleared combat/loot mailbox slot " + i);
            }
            checkEq(999L, frame.getLong(HostAbi.HF_COMBAT_LOOT_ACTOR), "ACTOR restored after ENTITY_TICK");
            checkEq(888L, frame.getLong(HostAbi.HF_COMBAT_LOOT_TARGET), "TARGET restored after ENTITY_TICK");
            checkEq(777L, frame.getLong(HostAbi.HF_COMBAT_LOOT_HASH), "HASH restored after ENTITY_TICK");
            checkEq(666L, frame.getLong(HostAbi.HF_COMBAT_LOOT_POS64), "POS64 restored after ENTITY_TICK");
            checkEq(0x5A, frame.getByte(HostAbi.HF_COMBAT_LOOT_FLAGS) & 0xFF, "FLAGS restored after ENTITY_TICK");

            // 3. publishWorldSeed works with agentEnabled=false and encodes unsigned decimal u64.
            check(!rt.isAgentEnabled(), "agentEnabled is false");
            check(rt.publishWorldSeed(0L), "publishWorldSeed(0)");
            checkEq("0", b.configs.get(HostCoreRuntime.CFG_WORLD_SEED), "seed 0 encoded as \"0\"");
            check(rt.publishWorldSeed(-1L), "publishWorldSeed(-1L)");
            checkEq("18446744073709551615", b.configs.get(HostCoreRuntime.CFG_WORLD_SEED),
                "seed -1L encoded as unsigned u64 max");
            b.rejectConfigKey = HostCoreRuntime.CFG_WORLD_SEED;
            check(!rt.publishWorldSeed(123L), "publishWorldSeed returns false on rejection");
            b.rejectConfigKey = null;
        } finally {
            rt.shutdown();
        }
        // Skipped after shutdown.
        int afterCount = countHook(b, HostAbi.HOOK_CHUNK_GEN);
        checkEq(0, rt.dispatchChunkGen(0, 1, 2), "dispatchChunkGen skipped after shutdown");
        checkEq(afterCount, countHook(b, HostAbi.HOOK_CHUNK_GEN), "no HOOK_CHUNK_GEN after shutdown");
        check(!rt.publishWorldSeed(42L), "publishWorldSeed returns false after shutdown");

        // 4. Both hooks stay silent when not in activeHooksMask.
        MockBackend bOff = new MockBackend();
        bOff.hooksMask = HostAbi.HOOK_SERVER_TICK;
        HostCoreRuntime rtOff = new HostCoreRuntime(bOff, dir.resolve("srv-off"), HostAbi.MC_26_4_1, true, false, true);
        try {
            check(rtOff.init(0L), "inactive init");
            bOff.dispatchedHooks.clear();
            checkEq(0, rtOff.dispatchChunkGen(0, 0, 0), "dispatchChunkGen skipped when inactive");
            rtOff.onServerTick();
            checkEq(0, countHook(bOff, HostAbi.HOOK_CHUNK_GEN), "no HOOK_CHUNK_GEN when inactive");
            checkEq(0, countHook(bOff, HostAbi.HOOK_ENTITY_TICK), "no HOOK_ENTITY_TICK when inactive");
            checkEq(1, countHook(bOff, HostAbi.HOOK_SERVER_TICK), "HOOK_SERVER_TICK still fires");
        } finally {
            rtOff.shutdown();
        }
    }

    private static void testSurvivalBlockInteractAndSaveLifecycle(Path tmp) throws Exception {
        check(HostAbi.isCmdWired(HostAbi.CMD_DIRTY_CHUNK), "CMD_DIRTY_CHUNK marked Wired");
        check(HostAbi.isCmdWired(HostAbi.CMD_CONSUME_HELD), "CMD_CONSUME_HELD marked Wired");
        check(HostAbi.isCmdWired(HostAbi.CMD_MARK_SECTION_DIRTY), "CMD_MARK_SECTION_DIRTY marked Wired");

        Path dir = tmp.resolve("survival-lifecycle");
        Files.createDirectories(dir);
        MockBackend b = new MockBackend();
        b.hooksMask = HostAbi.HOOK_BLOCK_PLACE
            | HostAbi.HOOK_BLOCK_BREAK
            | HostAbi.HOOK_BLOCK_INTERACT
            | HostAbi.HOOK_ITEM_ACTION
            | HostAbi.HOOK_COMBAT_DAMAGE
            | HostAbi.HOOK_COMMAND_EXEC
            | HostAbi.HOOK_WORLD_SAVE;
        HostCoreRuntime rt = new HostCoreRuntime(b, dir, HostAbi.MC_26_4_1, true, false, false);
        try {
            check(rt.init(0L), "survival: init succeeds");
            OffHeapRegion frame = rt.hostFrame();
            long wrenchHash = Xxh64.hash("laserio:laser_wrench");
            long nodeHash = Xxh64.hash("laserio:laser_node");
            rt.setBlockDefIdResolver(new WorldEventGate.DefIdResolver() {
                @Override public int resolveDefId(Object obj) { return 7; }
                @Override public int resolveStateMeta(Object obj) { return 3; }
            });
            rt.setHeldItemHashResolver(obj -> "wrench".equals(obj) ? wrenchHash : 0L);

            final long[] seenHeld = new long[1];
            final long[] seenActor = new long[1];
            final long[] seenTarget = new long[1];
            final long[] seenPos = new long[1];
            final int[] seenFace = new int[1];
            final int[] seenFlags = new int[1];
            final int[] seenStateMeta = new int[1];
            final int[] seenLevel = new int[1];
            b.onDispatch = () -> {
                seenLevel[0] = frame.getByte(HostAbi.HF_COMBAT_LOOT_FLAGS);
                seenHeld[0] = frame.getLong(HostAbi.HF_HELD_ITEM_HASH);
                seenActor[0] = frame.getLong(HostAbi.HF_COMBAT_LOOT_ACTOR);
                seenTarget[0] = frame.getLong(HostAbi.HF_COMBAT_LOOT_TARGET);
                seenPos[0] = frame.getLong(HostAbi.HF_COMBAT_LOOT_POS64);
                seenFace[0] = frame.getInt(HostAbi.HF_CLICKED_FACE);
                seenFlags[0] = frame.getInt(HostAbi.HF_INTERACT_FLAGS);
                seenStateMeta[0] = frame.getInt(HostAbi.HF_COMBAT_LOOT_DROPS + 4L);
            };

            // 1. Block events write HF_HELD_ITEM_HASH, HF_COMBAT_LOOT_ACTOR, stateMeta, and EV_FLAG_CREATIVE,
            //    and restore previous HF_HELD_ITEM_HASH / HF_COMBAT_LOOT_ACTOR in finally.
            frame.putLong(HostAbi.HF_HELD_ITEM_HASH, 0x1111L);
            frame.putLong(HostAbi.HF_COMBAT_LOOT_ACTOR, 0x2222L);
            int bothExtra = WorldEventGate.EV_FLAG_CREATIVE | WorldEventGate.EV_FLAG_COMMITTED;

            rt.onBlockEvent(false, false, HostAbi.EV_BLOCK_PLACE, 42L, 0, 1, 64, 2, 4, "blk", 0, false, "wrench", bothExtra);
            checkEq(wrenchHash, seenHeld[0], "survival: PLACE writes HF_HELD_ITEM_HASH");
            checkEq(42L, seenActor[0], "survival: PLACE writes HF_COMBAT_LOOT_ACTOR");
            checkEq(4, seenFace[0], "survival: PLACE writes clicked face");
            checkEq(3, seenStateMeta[0], "survival: PLACE writes resolved stateMeta");
            checkEq(WorldEventGate.EV_FLAG_CREATIVE, seenFlags[0], "survival: PLACE keeps creative and strips committed");
            checkEq(0x1111L, frame.getLong(HostAbi.HF_HELD_ITEM_HASH), "survival: PLACE restores HF_HELD_ITEM_HASH");
            checkEq(0x2222L, frame.getLong(HostAbi.HF_COMBAT_LOOT_ACTOR), "survival: PLACE restores HF_COMBAT_LOOT_ACTOR");

            // Empty stack writes 0L (does not leak stale 0x1111L) and restores in finally.
            rt.onBlockEvent(false, false, HostAbi.EV_BLOCK_INTERACT, 43L, 0, 2, 64, 2, 5, "blk", 1, true, "empty", bothExtra);
            checkEq(0L, seenHeld[0], "survival: INTERACT empty stack clears HF_HELD_ITEM_HASH during dispatch");
            checkEq(43L, seenActor[0], "survival: INTERACT writes HF_COMBAT_LOOT_ACTOR");
            checkEq(WorldEventGate.EV_FLAG_SNEAKING | WorldEventGate.EV_FLAG_OFFHAND | WorldEventGate.EV_FLAG_CREATIVE,
                seenFlags[0], "survival: INTERACT keeps sneak/offhand/creative and strips committed");
            checkEq(0x1111L, frame.getLong(HostAbi.HF_HELD_ITEM_HASH), "survival: INTERACT restores HF_HELD_ITEM_HASH");
            checkEq(0x2222L, frame.getLong(HostAbi.HF_COMBAT_LOOT_ACTOR), "survival: INTERACT restores HF_COMBAT_LOOT_ACTOR");

            // Break keeps both creative and committed, and latches OUT_SUPPRESS_VANILLA_DROPS.
            b.nextDispatchRc = HostAbi.OUT_SUPPRESS_VANILLA_DROPS;
            int brkRc = rt.onBlockEvent(false, false, HostAbi.EV_BLOCK_BREAK, 44L, 0, 3, 64, 2, 0, "blk", 0, false, "wrench", bothExtra);
            checkEq(HostAbi.OUT_SUPPRESS_VANILLA_DROPS, brkRc, "survival: BREAK returns OUT_SUPPRESS_VANILLA_DROPS");
            checkEq(wrenchHash, seenHeld[0], "survival: BREAK writes HF_HELD_ITEM_HASH");
            checkEq(44L, seenActor[0], "survival: BREAK writes HF_COMBAT_LOOT_ACTOR");
            checkEq(bothExtra, seenFlags[0], "survival: BREAK keeps creative and committed");
            check(rt.consumeLastBlockBreakSuppressVanillaDrops(), "survival: suppress latch set and consumed");
            check(!rt.consumeLastBlockBreakSuppressVanillaDrops(), "survival: suppress latch is one-shot");
            b.nextDispatchRc = 0;

            // Verify EventRecord.mods on the serverEvent ring matches EV_MOD_CREATIVE / EV_MOD_COMMITTED.
            byte[] evBuf = new byte[(int) HostAbi.EVENT_RECORD_BYTES];
            checkEq(evBuf.length, rt.rings().serverEvent.tryPop(evBuf, 0, evBuf.length), "survival: pop PLACE record");
            int placeMods = (evBuf[2] & 0xFF) | ((evBuf[3] & 0xFF) << 8);
            check((placeMods & HostCoreRuntime.EV_MOD_CREATIVE) != 0 && (placeMods & HostCoreRuntime.EV_MOD_COMMITTED) == 0,
                "survival: PLACE EventRecord.mods has creative only");
            checkEq(evBuf.length, rt.rings().serverEvent.tryPop(evBuf, 0, evBuf.length), "survival: pop INTERACT record");
            int intMods = (evBuf[2] & 0xFF) | ((evBuf[3] & 0xFF) << 8);
            check((intMods & HostCoreRuntime.EV_MOD_CREATIVE) != 0 && (intMods & HostCoreRuntime.EV_MOD_COMMITTED) == 0,
                "survival: INTERACT EventRecord.mods has creative only");
            checkEq(evBuf.length, rt.rings().serverEvent.tryPop(evBuf, 0, evBuf.length), "survival: pop BREAK record");
            int brkMods = (evBuf[2] & 0xFF) | ((evBuf[3] & 0xFF) << 8);
            check((brkMods & HostCoreRuntime.EV_MOD_CREATIVE) != 0 && (brkMods & HostCoreRuntime.EV_MOD_COMMITTED) != 0,
                "survival: BREAK EventRecord.mods has creative and committed");

            // Restores HF_HELD_ITEM_HASH and HF_COMBAT_LOOT_ACTOR even when dispatch throws.
            b.dispatchThrow = new IllegalStateException("boom");
            boolean threw = false;
            try {
                rt.onBlockEvent(false, false, HostAbi.EV_BLOCK_INTERACT, 45L, 0, 4, 64, 2, 1, "blk", 0, false, "wrench", 0);
            } catch (IllegalStateException expected) {
                threw = true;
            } finally {
                b.dispatchThrow = null;
            }
            check(threw || frame.getLong(HostAbi.HF_HELD_ITEM_HASH) == 0x1111L, "survival: throw path completed");
            checkEq(0x1111L, frame.getLong(HostAbi.HF_HELD_ITEM_HASH), "survival: throw restores HF_HELD_ITEM_HASH");
            checkEq(0x2222L, frame.getLong(HostAbi.HF_COMBAT_LOOT_ACTOR), "survival: throw restores HF_COMBAT_LOOT_ACTOR");

            // 2. Scoped playerDestroy drop suppression (one-shot, nested, position- and level-scoped).
            Object lvlA = new Object();
            Object lvlB = new Object();
            long posA = WorldEventGate.packBlockPos(10, 64, 10);
            long posB = WorldEventGate.packBlockPos(11, 64, 10);
            rt.enterPlayerDestroyScope(lvlA, posA, true);
            rt.enterPlayerDestroyScope(lvlA, posB, false);
            check(!rt.shouldSuppressPlayerDestroyDrops(lvlA, posB), "survival: inner non-suppressed scope returns false");
            check(!rt.shouldSuppressPlayerDestroyDrops(lvlB, posA), "survival: wrong level returns false");
            rt.exitPlayerDestroyScope();
            check(rt.shouldSuppressPlayerDestroyDrops(lvlA, posA), "survival: outer suppressed scope returns true once");
            check(!rt.shouldSuppressPlayerDestroyDrops(lvlA, posA), "survival: outer suppressed scope is one-shot");
            rt.exitPlayerDestroyScope();

            // 3. dispatchItemAction targetBlockHash + (0,0,0) + save/restore + combat/command cleanup.
            frame.putLong(HostAbi.HF_COMBAT_LOOT_TARGET, 0x9999L);
            b.nextDispatchRc = HostAbi.OUT_CANCEL_INTERACT;
            check(rt.dispatchItemAction(50L, 0, 0, 0, 0, 1, 12, 0, false, wrenchHash, 1, "wrench", false, true, nodeHash),
                "survival: dispatchItemAction returns true on OUT_CANCEL_INTERACT");
            checkEq(nodeHash, seenTarget[0], "survival: dispatchItemAction writes targetBlockHash");
            checkEq(0L, seenPos[0], "survival: dispatchItemAction packs (0,0,0) as 0L");
            checkEq(1, seenFace[0], "survival: dispatchItemAction keeps face 1 at (0,0,0)");
            checkEq(0x9999L, frame.getLong(HostAbi.HF_COMBAT_LOOT_TARGET), "survival: dispatchItemAction restores prev target");

            b.nextDispatchRc = 0;
            check(!rt.dispatchItemAction(50L, 0, 0, 0, 0, -1, 0, 0, false, wrenchHash, 1, "wrench", true, false, nodeHash),
                "survival: in-air dispatchItemAction returns false when unhandled");
            checkEq(0L, seenTarget[0], "survival: in-air dispatchItemAction zeroes targetBlockHash");
            checkEq(-1, seenFace[0], "survival: in-air dispatchItemAction sets face -1");
            checkEq(0x9999L, frame.getLong(HostAbi.HF_COMBAT_LOOT_TARGET), "survival: in-air restores prev target");

            // 14-arg overload delegates with targetBlockHash = 0L.
            rt.dispatchItemAction(50L, 0, 1, 2, 3, 2, 12, 0, false, wrenchHash, 1, "wrench", false, false);
            checkEq(0L, seenTarget[0], "survival: 14-arg dispatchItemAction defaults targetBlockHash to 0");

            // Untargeted direct dispatch clears HF_COMBAT_LOOT_TARGET.
            rt.dispatch(HostAbi.HOOK_ITEM_ACTION);
            checkEq(0L, seenTarget[0], "survival: untargeted HOOK_ITEM_ACTION clears HF_COMBAT_LOOT_TARGET");
            checkEq(0L, frame.getLong(HostAbi.HF_COMBAT_LOOT_TARGET), "survival: untargeted leaves target 0");

            // dispatchCombatDamage clears ACTOR and TARGET in finally; dispatchCommandExec restores ACTOR, HASH, and FLAGS.
            rt.dispatchCombatDamage(71L, 72L, wrenchHash, 5.0f, 0);
            checkEq(71L, seenActor[0], "survival: combat writes actor");
            checkEq(72L, seenTarget[0], "survival: combat writes target");
            checkEq(0L, frame.getLong(HostAbi.HF_COMBAT_LOOT_ACTOR), "survival: combat clears actor in finally");
            checkEq(0L, frame.getLong(HostAbi.HF_COMBAT_LOOT_TARGET), "survival: combat clears target in finally");

            frame.putLong(HostAbi.HF_COMBAT_LOOT_ACTOR, 0x3333L);
            frame.putLong(HostAbi.HF_COMBAT_LOOT_HASH, 0x4444L);
            frame.putByte(HostAbi.HF_COMBAT_LOOT_FLAGS, (byte) 0x5A);
            while (rt.rings().serverEvent.tryPop(evBuf, 0, evBuf.length) > 0) { }
            rt.dispatchCommandExec(81L, 2, "/marrow test");
            checkEq(81L, seenActor[0], "survival: command writes actor");
            checkEq(2, seenLevel[0], "survival: command writes the sender's permission level");
            checkEq(0x3333L, frame.getLong(HostAbi.HF_COMBAT_LOOT_ACTOR), "survival: command restores actor in finally");
            checkEq(0x4444L, frame.getLong(HostAbi.HF_COMBAT_LOOT_HASH), "survival: command restores hash in finally");
            checkEq(0x5A, frame.getByte(HostAbi.HF_COMBAT_LOOT_FLAGS), "survival: command restores flags in finally");
            check(rt.rings().serverEvent.tryPop(evBuf, 0, evBuf.length) <= 0,
                "survival: a command leaves no record that a later one could be mistaken for");

            // 4. useOn -> use() same-tick / +1-tick consume-once latch.
            rt.recordHandledItemUseOn(10, 0, 100L);
            check(!rt.consumeHandledItemUseOn(10, 1, 100L), "survival: latch isolated by hand");
            check(!rt.consumeHandledItemUseOn(11, 0, 100L), "survival: latch isolated by player");
            check(rt.consumeHandledItemUseOn(10, 0, 100L), "survival: latch suppresses same-tick use()");
            check(!rt.consumeHandledItemUseOn(10, 0, 100L), "survival: latch is consume-once");

            rt.recordHandledItemUseOn(10, 0, 200L);
            check(rt.consumeHandledItemUseOn(10, 0, 201L), "survival: latch suppresses +1-tick boundary use()");

            rt.recordHandledItemUseOn(10, 0, 300L);
            check(!rt.consumeHandledItemUseOn(10, 0, 302L), "survival: latch expires at +2 ticks");

            rt.recordHandledItemUseOn(10, 0, 400L);
            check(!rt.consumeHandledItemUseOn(10, 0, 399L), "survival: latch rejects negative delta");

            rt.recordHandledItemUseOn(10, 0, 500L);
            rt.recordHandledItemUseOn(10, 1, 500L);
            rt.clearHandledItemUseOn(10);
            check(!rt.consumeHandledItemUseOn(10, 0, 500L) && !rt.consumeHandledItemUseOn(10, 1, 500L),
                "survival: clearHandledItemUseOn clears both hands");

            for (int i = 0; i < 300; i++) {
                rt.recordHandledItemUseOn(1000 + i, 0, 600L);
            }
            check(rt.consumeHandledItemUseOn(1299, 0, 600L), "survival: bounded latch keeps newest entry");
            rt.recordHandledItemUseOn(12, 0, 700L);
            rt.onBeforeWorldLoad();
            check(!rt.consumeHandledItemUseOn(12, 0, 700L), "survival: onBeforeWorldLoad clears latches");

            // 5. drainServerCommandsForActor scopes actor ID for CMD_CONSUME_HELD and restores on exit.
            final long[] cmdActor = new long[1];
            final int[] cmdCount = new int[1];
            final int[] cmdHand = new int[1];
            rt.setServerCommandListener(new HostCoreRuntime.ServerCommandListener() {
                @Override
                public boolean onServerCommand(int opcode, int flags, byte[] payload, int offset, int length) {
                    if (opcode == HostAbi.CMD_CONSUME_HELD) {
                        cmdActor[0] = rt.activeServerCommandActor();
                        cmdCount[0] = Xxh64.le32(payload, offset);
                        cmdHand[0] = Xxh64.le32(payload, offset + 4);
                        return true;
                    }
                    return false;
                }
            });
            byte[] consumePayload = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(2).putInt(1).array();
            byte[] consumeBytes = HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_CONSUME_HELD, 0, consumePayload, 0, consumePayload.length);
            check(rt.rings().serverCmd.tryPush(consumeBytes, 0, consumeBytes.length), "survival: push CMD_CONSUME_HELD");
            rt.drainServerCommandsForActor(9001L);
            checkEq(9001L, cmdActor[0], "survival: CMD_CONSUME_HELD sees bound actor");
            checkEq(2, cmdCount[0], "survival: CMD_CONSUME_HELD count");
            checkEq(1, cmdHand[0], "survival: CMD_CONSUME_HELD hand");
            checkEq(0L, rt.activeServerCommandActor(), "survival: activeServerCommandActor restored to 0");

            // 5b. Re-entrant dispatchCommandExec inside CMD_EXEC (mirroring Commands.performCommand
            // HEAD hook) must not reverse FIFO order or clobber serverCmdScratch; commands emitted during
            // the nested hook drain in the same outer loop after previously queued commands.
            final List<String> execOrder = new ArrayList<>();
            final List<String> scratchAfterHook = new ArrayList<>();
            final int[] nestedDrainCounts = new int[2];
            final long[] actorDuringOuter = new long[1];
            final boolean[] emittedFollowUp = new boolean[1];
            Runnable prevOnDispatch = b.onDispatch;
            b.onDispatch = () -> {
                if (!b.dispatchedHooks.isEmpty()
                    && b.dispatchedHooks.get(b.dispatchedHooks.size() - 1).longValue() == HostAbi.HOOK_COMMAND_EXEC
                    && !emittedFollowUp[0]) {
                    emittedFollowUp[0] = true;
                    byte[] dBytes = "/d".getBytes(StandardCharsets.UTF_8);
                    byte[] dRec = HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_EXEC, 0, dBytes, 0, dBytes.length);
                    check(rt.rings().serverCmd.tryPush(dRec, 0, dRec.length), "fifo: push nested /d");
                }
            };
            rt.setServerCommandListener(new HostCoreRuntime.ServerCommandListener() {
                @Override
                public boolean onServerCommand(int opcode, int flags, byte[] payload, int offset, int length) {
                    if (opcode == HostAbi.CMD_EXEC) {
                        String cmd = new String(payload, offset, length, StandardCharsets.UTF_8);
                        // Simulate performCommand HEAD hook firing before the command body runs.
                        rt.dispatchCommandExec(88L, 4, cmd);
                        nestedDrainCounts[0] += rt.drainServerCommands();
                        nestedDrainCounts[1] += rt.drainServerCommandsForActor(99L);
                        // Verify serverCmdScratch still holds this command's bytes (not overwritten by /b or /c).
                        scratchAfterHook.add(new String(payload, offset, length, StandardCharsets.UTF_8));
                        if ("/a".equals(cmd)) {
                            actorDuringOuter[0] = rt.activeServerCommandActor();
                        }
                        execOrder.add(cmd);
                        return true;
                    }
                    return false;
                }
            });
            for (String c : List.of("/a", "/b", "/c")) {
                byte[] cb = c.getBytes(StandardCharsets.UTF_8);
                byte[] rec = HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_EXEC, 0, cb, 0, cb.length);
                check(rt.rings().serverCmd.tryPush(rec, 0, rec.length), "fifo: push " + c);
            }
            int drainedFifo = rt.drainServerCommandsForActor(77L);
            b.onDispatch = prevOnDispatch;
            checkEq(4, drainedFifo, "fifo: outer drain processes /a, /b, /c, and nested /d");
            check(List.of("/a", "/b", "/c", "/d").equals(execOrder),
                "fifo: CMD_EXEC executes in strict FIFO order, got " + execOrder);
            check(List.of("/a", "/b", "/c", "/d").equals(scratchAfterHook),
                "fifo: serverCmdScratch preserved across nested dispatchCommandExec, got " + scratchAfterHook);
            checkEq(0, nestedDrainCounts[0], "fifo: nested drainServerCommands returns 0");
            checkEq(0, nestedDrainCounts[1], "fifo: nested drainServerCommandsForActor returns 0");
            checkEq(77L, actorDuringOuter[0], "fifo: outer activeServerCommandActor preserved across nested hook");
            checkEq(0L, rt.activeServerCommandActor(), "fifo: activeServerCommandActor restored to 0");

            // 6. Single-save shutdown: onWorldSave (from saveAllChunks) -> onServerStop(dir, false) -> onDisconnect.
            AtomicInteger saves = new AtomicInteger();
            b.onDispatch = () -> {
                if (!b.dispatchedHooks.isEmpty()
                    && b.dispatchedHooks.get(b.dispatchedHooks.size() - 1).longValue() == HostAbi.HOOK_WORLD_SAVE) {
                    saves.incrementAndGet();
                }
            };
            Path worldDir = dir.resolve("saves").resolve("w1").toAbsolutePath();
            Files.createDirectories(worldDir);
            rt.onWorldLoad(worldDir);
            rt.onWorldSave(worldDir);
            checkEq(1, saves.get(), "survival: saveAllChunks saves once");
            rt.recordHandledItemUseOn(15, 0, 800L);
            rt.onServerStop(worldDir, false);
            checkEq(1, saves.get(), "survival: onServerStop(dir, false) skips duplicate save");
            check(rt.worldDir() == null, "survival: onServerStop(dir, false) clears worldDir");
            checkEq("", b.configs.get("world_dir"), "survival: onServerStop(dir, false) clears native world_dir");
            check(!rt.consumeHandledItemUseOn(15, 0, 800L), "survival: onServerStop clears useOn latches");
            int cfgAfterStop = b.setConfigCalls.get();
            rt.onServerStop(worldDir, false);
            rt.onDisconnect();
            checkEq(1, saves.get(), "survival: repeat onServerStop and onDisconnect do not save again");
            checkEq(cfgAfterStop, b.setConfigCalls.get(), "survival: repeat stop/disconnect skip redundant world_dir clear");
        } finally {
            rt.shutdown();
        }
    }

    private static void testComponentSerializerBindingAndEpoch(Path tmp) throws Exception {
        Path dir = Files.createDirectory(tmp.resolve("comp-ser-bind"));
        HostCoreRuntime rt = new HostCoreRuntime(
            NativeBackend.create(), dir, HostAbi.MC_26_4_1, true, false, true);
        try {
            check(rt.componentSerializer() == null, "comp-ser: initially null");
            check(!rt.hasModernComponentPatchBridge(), "comp-ser: initially unbound");
            ComponentInternBridge.StackSerializer<String> dummy = new ComponentInternBridge.StackSerializer<String>() {
                @Override
                public byte[] encodeComponents(String stack) {
                    return ComponentInternBridge.emptyPatchBytes();
                }

                @Override
                public String decodeStack(long itemHash, int count, int metaId, byte[] canonicalMcp1) {
                    return "ok";
                }
            };
            rt.setComponentSerializer(dummy);
            check(rt.componentSerializer() == dummy, "comp-ser: installed");
            check(rt.hasModernComponentPatchBridge(), "comp-ser: bound true");
            long e0 = rt.componentBridgeEpoch();
            rt.onDisconnect();
            check(rt.componentBridgeEpoch() > e0, "comp-ser: epoch advances on disconnect");
            rt.setComponentSerializer(null);
            check(rt.componentSerializer() == null, "comp-ser: cleared");
            check(!rt.hasModernComponentPatchBridge(), "comp-ser: bound false after clear");
        } finally {
            rt.shutdown();
        }
    }

    private static byte[] encodeAssetReloadWire(long seq, int flags, List<String> updated, List<String> deleted) {
        int size = 16;
        List<byte[]> uBytes = new ArrayList<byte[]>(updated.size());
        for (String s : updated) {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            uBytes.add(b);
            size += 4 + b.length;
        }
        List<byte[]> dBytes = new ArrayList<byte[]>(deleted.size());
        for (String s : deleted) {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            dBytes.add(b);
            size += 4 + b.length;
        }
        ByteBuffer bb = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt((int) seq);
        bb.putInt(flags);
        bb.putInt(updated.size());
        bb.putInt(deleted.size());
        for (byte[] b : uBytes) {
            bb.putInt(b.length);
            bb.put(b);
        }
        for (byte[] b : dBytes) {
            bb.putInt(b.length);
            bb.put(b);
        }
        return bb.array();
    }

    private static void testIssue294AgentAssetReload(Path tmp) throws Exception {
        // 1. Wire decoder validation.
        check(HostCoreRuntime.decodeAgentAssetReload(null) == null, "i294 null wire rejected");
        check(HostCoreRuntime.decodeAgentAssetReload(new byte[15]) == null, "i294 short wire rejected");
        check(HostCoreRuntime.decodeAgentAssetReload(
            encodeAssetReloadWire(0L, 1, List.of("assets/ember/a.png"), List.of())) == null, "i294 seq 0 rejected");
        check(HostCoreRuntime.decodeAgentAssetReload(
            encodeAssetReloadWire(1L, 2, List.of("assets/ember/a.png"), List.of())) == null, "i294 bad flag rejected");
        check(HostCoreRuntime.decodeAgentAssetReload(
            encodeAssetReloadWire(1L, 1, List.of(), List.of())) == null, "i294 empty request rejected");
        byte[] validWire = encodeAssetReloadWire(
            0xFFFF_FFF0L, 1, List.of("assets/ember/lang/en_us.json"), List.of("assets/ember/lang/old.json"));
        HostCoreRuntime.AssetReloadRequest dec = HostCoreRuntime.decodeAgentAssetReload(validWire);
        check(dec != null && dec.seq() == 0xFFFF_FFF0L && dec.reload(), "i294 unsigned seq and reload flag");
        checkEq(1, dec.updated().size(), "i294 updated count");
        checkEq(1, dec.deleted().size(), "i294 deleted count");
        check(HostCoreRuntime.decodeAgentAssetReload(Arrays.copyOf(validWire, validWire.length + 1)) == null,
            "i294 trailing byte rejected");
        check(HostCoreRuntime.decodeAgentAssetReload(Arrays.copyOf(validWire, validWire.length - 1)) == null,
            "i294 truncated string rejected");
        byte[] badUtf8 = encodeAssetReloadWire(1L, 1, List.of("assets/ember/a.png"), List.of());
        badUtf8[badUtf8.length - 1] = (byte) 0xFF;
        check(HostCoreRuntime.decodeAgentAssetReload(badUtf8) == null, "i294 invalid UTF-8 rejected");

        // 2. Agent-disabled runtime skips querying native backend.
        MockBackend offB = new MockBackend();
        HostCoreRuntime offRt = new HostCoreRuntime(offB, tmp.resolve("i294-off"), HostAbi.MC_26_4_1, true, false, false);
        try {
            check(offRt.init(0L), "i294 off init");
            offRt.servicePendingAssetReloads();
            checkEq(0, offB.agentAssetReloadQueries.get(), "i294 agent-off skips query");
        } finally {
            offRt.shutdown();
        }

        // 3. Dedicated server returns reloaded:false with clear reason and never modifies VirtualPackV2.
        MockBackend srvB = new MockBackend();
        Path srvDir = tmp.resolve("i294-srv");
        HostCoreRuntime srvRt = new HostCoreRuntime(srvB, srvDir, HostAbi.MC_26_4_1, true, true, true);
        try {
            check(srvRt.init(0L), "i294 server init");
            srvB.agentAssetReloadResponse = encodeAssetReloadWire(
                7L, 1, List.of("assets/ember/lang/en_us.json"), List.of());
            srvRt.onServerTick();
            String reply = srvB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            check(reply != null && reply.contains("\"seq\":7") && reply.contains("\"status\":200")
                && reply.contains("\"reloaded\":false") && reply.contains("dedicated server"),
                "i294 dedicated server reports reloaded:false: " + reply);
            checkEq(0, srvRt.getVirtualPack().devAssetOverrideCount(), "i294 dedicated server leaves vpack untouched");
        } finally {
            srvRt.shutdown();
        }

        // 4. Client runtime: stage-only, async reload, delete, not-ready, failure, timeout, traversal, missing, 413, retry.
        MockBackend cliB = new MockBackend();
        Path cliDir = tmp.resolve("i294-cli");
        Path stagedLang = cliDir.resolve(".marrow/dev/assets/ember/lang/en_us.json");
        Files.createDirectories(stagedLang.getParent());
        Files.writeString(stagedLang, "{\"k\":\"v1\"}", StandardCharsets.UTF_8);

        HostCoreRuntime cliRt = new HostCoreRuntime(cliB, cliDir, HostAbi.MC_26_4_1, true, true, false);
        try {
            check(cliRt.init(0L), "i294 client init");
            AtomicInteger reloadCalls = new AtomicInteger();
            final List<java.util.concurrent.CompletableFuture<Void>> futBox =
                new ArrayList<java.util.concurrent.CompletableFuture<Void>>();
            cliRt.setClientResourceReloader(() -> {
                reloadCalls.incrementAndGet();
                return futBox.get(futBox.size() - 1);
            });

            // 4a. reload:false stages override without calling reloader.
            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                1L, 0, List.of("assets/ember/lang/en_us.json"), List.of());
            cliRt.servicePendingAssetReloads(1_000_000_000L);
            String r1 = cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            check(r1 != null && r1.contains("\"seq\":1") && r1.contains("\"staged\":true")
                && r1.contains("\"reloaded\":false"), "i294 stage-only reply: " + r1);
            checkEq(0, reloadCalls.get(), "i294 stage-only skips reloader");
            checkEq("{\"k\":\"v1\"}",
                new String(cliRt.getVirtualPack().getResource("ember", "lang/en_us.json"), StandardCharsets.UTF_8),
                "i294 staged override visible in vpack");

            // 4b. reload:true with async future stays in-flight until completed.
            Files.writeString(stagedLang, "{\"k\":\"v2\"}", StandardCharsets.UTF_8);
            java.util.concurrent.CompletableFuture<Void> f2 = new java.util.concurrent.CompletableFuture<>();
            futBox.add(f2);
            cliB.configs.remove(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                2L, 1, List.of("assets/ember/lang/en_us.json"), List.of());
            cliRt.servicePendingAssetReloads(2_000_000_000L);
            checkEq(1, reloadCalls.get(), "i294 reloader invoked once");
            check(cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT) == null, "i294 still in flight");
            int qBefore = cliB.agentAssetReloadQueries.get();
            cliRt.servicePendingAssetReloads(2_100_000_000L);
            checkEq(qBefore, cliB.agentAssetReloadQueries.get(), "i294 does not poll while reload is in flight");
            f2.complete(null);
            cliRt.servicePendingAssetReloads(2_250_000_000L);
            String r2 = cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            check(r2 != null && r2.contains("\"seq\":2") && r2.contains("\"reloaded\":true")
                && r2.contains("\"ms\":250"), "i294 async reload success: " + r2);
            checkEq("{\"k\":\"v2\"}",
                new String(cliRt.getVirtualPack().getResource("ember", "lang/en_us.json"), StandardCharsets.UTF_8),
                "i294 updated override v2");

            // 4c. Delete removes override and reloads.
            futBox.add(java.util.concurrent.CompletableFuture.completedFuture(null));
            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                3L, 1, List.of(), List.of("assets/ember/lang/en_us.json"));
            cliRt.servicePendingAssetReloads(3_000_000_000L);
            String r3 = cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            check(r3 != null && r3.contains("\"seq\":3") && r3.contains("\"reloaded\":true")
                && r3.contains("\"deleted\":1"), "i294 delete reload: " + r3);
            check(cliRt.getVirtualPack().getResource("ember", "lang/en_us.json") == null, "i294 override deleted");

            // 4d. Reloader failure -> reloaded:false with message.
            futBox.add(java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("atlas boom")));
            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                4L, 1, List.of("assets/ember/lang/en_us.json"), List.of());
            cliRt.servicePendingAssetReloads(4_000_000_000L);
            String r4 = cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            check(r4 != null && r4.contains("\"seq\":4") && r4.contains("\"reloaded\":false")
                && r4.contains("atlas boom"), "i294 reload failure: " + r4);

            // 4e. Reloader timeout -> reloaded:false with timed out reason.
            futBox.add(new java.util.concurrent.CompletableFuture<>());
            cliB.configs.remove(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                5L, 1, List.of("assets/ember/lang/en_us.json"), List.of());
            long t5 = 5_000_000_000L;
            cliRt.servicePendingAssetReloads(t5);
            check(cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT) == null, "i294 pending before timeout");
            cliRt.servicePendingAssetReloads(t5 + HostCoreRuntime.AGENT_ASSET_RELOAD_TIMEOUT_NANOS);
            String r5 = cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            check(r5 != null && r5.contains("\"seq\":5") && r5.contains("\"reloaded\":false")
                && r5.contains("timed out"), "i294 timeout reply: " + r5);

            // 4f. Traversal path -> 400, missing file -> 400, oversized file -> 413.
            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                6L, 1, List.of("assets/ember/../evil.png"), List.of());
            cliRt.servicePendingAssetReloads(40_000_000_000L);
            String r6 = cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            check(r6 != null && r6.contains("\"seq\":6") && r6.contains("\"status\":400")
                && r6.contains("\"reloaded\":false"), "i294 traversal 400: " + r6);

            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                7L, 1, List.of("assets/ember/lang/missing.json"), List.of());
            cliRt.servicePendingAssetReloads(41_000_000_000L);
            String r7 = cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            check(r7 != null && r7.contains("\"seq\":7") && r7.contains("\"status\":400")
                && r7.contains("not found"), "i294 missing 400: " + r7);

            Path big = cliDir.resolve(".marrow/dev/assets/ember/sounds/big.ogg");
            Files.createDirectories(big.getParent());
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(big.toFile(), "rw")) {
                raf.setLength(VirtualPackV2.MAX_DEV_OVERRIDE_FILE_BYTES + 1L);
            }
            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                8L, 1, List.of("assets/ember/sounds/big.ogg"), List.of());
            cliRt.servicePendingAssetReloads(42_000_000_000L);
            String r8 = cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            check(r8 != null && r8.contains("\"seq\":8") && r8.contains("\"status\":413")
                && r8.contains("16 MiB"), "i294 oversized 413: " + r8);
            Files.deleteIfExists(big);

            // 4g. Reloader not installed -> reloaded:false, and transient setConfig rejection retries.
            cliRt.setClientResourceReloader(null);
            cliB.configs.remove(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            cliB.rejectConfigKey = HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT;
            cliB.rejectConfigRc = -4;
            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                9L, 1, List.of("assets/ember/lang/en_us.json"), List.of());
            cliRt.servicePendingAssetReloads(43_000_000_000L);
            check(cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT) == null, "i294 queued on -4");
            cliB.rejectConfigKey = null;
            cliRt.servicePendingAssetReloads(44_000_000_000L);
            String r9 = cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            check(r9 != null && r9.contains("\"seq\":9") && r9.contains("\"reloaded\":false")
                && r9.contains("not ready"), "i294 retried not-ready reply: " + r9);
        } finally {
            cliRt.shutdown();
        }
    }

    private static void testIssue341AgentAssetReloadErrors(Path tmp) throws Exception {
        // 1. AssetReloadResult invariants: sorted, deduplicated, forces reloaded=false, sanitizes/bounds reason.
        String longDirty = "bad\nline\twith\u0000ctrl " + "x".repeat(700);
        HostCoreRuntime.AssetReloadResult res = new HostCoreRuntime.AssetReloadResult(
            1L, 200, true, false, true, 12L, 1, 0, longDirty,
            List.of(
                "assets/devprobe/models/block/z.json",
                "assets/devprobe/models/block/a.json",
                "assets/devprobe/models/block/z.json"
            )
        );
        check(!res.reloaded(), "i341 non-empty failed forces reloaded=false");
        check(res.assetsReloaded(), "i341 preserves assetsReloaded=true");
        check(List.of("assets/devprobe/models/block/a.json", "assets/devprobe/models/block/z.json").equals(res.failed()),
            "i341 failed sorted and deduplicated: " + res.failed());
        check(res.reason().length() <= HostCoreRuntime.MAX_ASSET_RELOAD_REASON_CHARS
            && !res.reason().contains("\n") && !res.reason().contains("\t") && res.reason().indexOf('\0') < 0,
            "i341 reason bounded and control-free: " + res.reason());
        String resJson = res.toJson();
        check(resJson.contains("\"reloaded\":false")
            && resJson.contains("\"assets_reloaded\":true")
            && resJson.contains("\"failed\":[\"assets/devprobe/models/block/a.json\",\"assets/devprobe/models/block/z.json\"]"),
            "i341 toJson encodes failed + assets_reloaded: " + resJson);

        // 2. Direct unit tests for vanilla 26.4.1 reload-time log matcher.
        String sampleLog = String.join("\r\n",
            "[12:00:00] [Render thread/INFO]: [System] [CHAT] [Worker-Main-1/ERROR]: Failed to load model devprobe:models/block/ok.json",
            "[12:00:00] [Worker-Main-1/ERROR]: Failed to load model othermod:models/block/cube.json",
            "[12:00:00] [Worker-Main-1/ERROR]: Failed to load model devprobe:models/block/unchanged.json",
            "[12:00:00] [Worker-Main-1/ERROR]: Failed to load model devprobe:models/block/ok.json.bak",
            "[12:00:00] [Worker-Main-1/WARN]: Missing block model: devprobe:block/ok_top",
            "[12:00:00] [Worker-Main-1/WARN]: Missing block model: mydevprobe:block/ok",
            "[12:00:00] [Worker-Main-1/WARN]: Texture devprobe:block/ok with size 16x16 limits mip level from 4 to 0",
            "[12:00:00] [Worker-Main-1/WARN]: Invalid sounds.json in resourcepack: 'file/other.zip'",
            "[12:00:00] [Worker-Main-1/WARN]: Failed to load translations for en_us from pack file/other.zip",
            "[Worker-Main-2/ERROR]: Failed to load model devprobe:models/block/cube.json",
            "com.google.gson.JsonSyntaxException: Expected elements to be a JsonArray, was \"bad\"",
            "\tat net.minecraft.client.resources.model.ModelManager.load(ModelManager.java:1)",
            "[12:00:01] [Worker-Main-2/WARN]: Missing block model: devprobe:block/cube",
            "[12:00:01] [Worker-Main-2/WARN]: Missing block model: minecraft:block/nope",
            "[12:00:01] [Worker-Main-3/ERROR]: Failed to load blockstate definition devprobe:bad_bs from pack marrow:virtual",
            "[12:00:01] [Worker-Main-3/ERROR]: Couldn't parse item model 'devprobe:items/wand.json' from pack 'marrow:virtual': bad type",
            "[12:00:01] [Worker-Main-3/ERROR]: Using missing texture, unable to load devprobe:block/corrupt",
            "[12:00:01] [Worker-Main-3/ERROR]: Unable to parse metadata from devprobe:block/anim",
            "[12:00:01] [Worker-Main-3/WARN]: Invalid sounds.json in resourcepack: 'marrow:virtual'",
            "[12:00:01] [Worker-Main-3/WARN]: Failed to load translations for en_us from pack marrow:virtual",
            "[12:00:01] [Worker-Main-3/WARN]: Model devprobe:block/loop ignored due to cyclic dependency"
        );
        List<String> changed = List.of(
            "assets/devprobe/models/block/ok.json",
            "assets/devprobe/textures/block/ok.png",
            "assets/devprobe/models/block/cube.json",
            "assets/devprobe/blockstates/cube.json",
            "assets/devprobe/models/block/child.json",
            "assets/devprobe/blockstates/bad_bs.json",
            "assets/devprobe/items/wand.json",
            "assets/devprobe/textures/block/corrupt.png",
            "assets/devprobe/textures/block/anim.png",
            "assets/devprobe/textures/block/anim.png.mcmeta",
            "assets/devprobe/sounds.json",
            "assets/devprobe/lang/en_us.json",
            "assets/devprobe/models/block/loop.json"
        );
        Map<String, List<String>> refs = Map.of(
            "devprobe:block/cube", List.of("assets/devprobe/blockstates/cube.json"),
            "minecraft:block/nope", List.of("assets/devprobe/models/block/child.json")
        );
        java.util.TreeMap<String, String> hits = HostCoreRuntime.matchAssetReloadLogErrors(sampleLog, changed, refs);
        check(!hits.containsKey("assets/devprobe/models/block/ok.json"), "i341 ignores chat spoof and prefix collisions");
        check(!hits.containsKey("assets/devprobe/textures/block/ok.png"), "i341 ignores harmless mipmap warning");
        check(!hits.containsKey("assets/devprobe/blockstates/cube.json"),
            "i341 does not blame blockstate when referenced model itself failed");
        check(!hits.containsKey("assets/devprobe/textures/block/anim.png"),
            "i341 metadata error blames .mcmeta not .png");
        check(hits.get("assets/devprobe/models/block/cube.json") != null
            && hits.get("assets/devprobe/models/block/cube.json").contains("Failed to load model devprobe:models/block/cube.json")
            && hits.get("assets/devprobe/models/block/cube.json").contains("JsonSyntaxException"),
            "i341 captures model error + exception summary: " + hits.get("assets/devprobe/models/block/cube.json"));
        check(hits.containsKey("assets/devprobe/models/block/child.json"), "i341 maps missing parent model to child");
        check(hits.containsKey("assets/devprobe/blockstates/bad_bs.json"), "i341 captures blockstate error");
        check(hits.containsKey("assets/devprobe/items/wand.json"), "i341 captures item model error");
        check(hits.containsKey("assets/devprobe/textures/block/corrupt.png"), "i341 captures corrupt png error");
        check(hits.containsKey("assets/devprobe/textures/block/anim.png.mcmeta"), "i341 captures mcmeta error");
        check(hits.containsKey("assets/devprobe/sounds.json"), "i341 captures marrow:virtual sounds.json error");
        check(hits.containsKey("assets/devprobe/lang/en_us.json"), "i341 captures marrow:virtual lang error");
        check(hits.containsKey("assets/devprobe/models/block/loop.json"), "i341 captures cyclic model error");
        checkEq(9, hits.size(), "i341 exact hit count without unrelated mods");

        // Unrelated pack errors alone do not flag sounds.json or lang/en_us.json.
        String otherPackLog =
            "[12:00:00] [Worker-Main-1/WARN]: Invalid sounds.json in resourcepack: 'file/other.zip'\n"
            + "[12:00:00] [Worker-Main-1/WARN]: Failed to load translations for en_us from pack file/other.zip\n"
            + "[12:00:00] [Worker-Main-1/ERROR]: Failed to load model othermod:models/block/cube.json\n";
        check(HostCoreRuntime.matchAssetReloadLogErrors(
            otherPackLog,
            List.of("assets/devprobe/sounds.json", "assets/devprobe/lang/en_us.json", "assets/devprobe/models/block/cube.json"),
            Map.of()
        ).isEmpty(), "i341 ignores other resourcepack and other mod errors");

        // 3. End-to-end HostCoreRuntime flow: preserve previous good override, mixed batch, logs/latest.log delta.
        MockBackend cliB = new MockBackend();
        Path cliDir = tmp.resolve("i341-cli");
        Path latestLog = cliDir.resolve("logs/latest.log");
        Files.createDirectories(latestLog.getParent());
        // Pre-existing error BEFORE the reload window must be ignored.
        Files.writeString(latestLog,
            "[11:59:59] [Worker-Main-1/ERROR]: Failed to load model devprobe:models/block/cube.json\n",
            StandardCharsets.UTF_8);

        Path cubeFile = cliDir.resolve(".marrow/dev/assets/devprobe/models/block/cube.json");
        Path langFile = cliDir.resolve(".marrow/dev/assets/devprobe/lang/en_us.json");
        Path texFile = cliDir.resolve(".marrow/dev/assets/devprobe/textures/block/cube.png");
        Path metaFile = cliDir.resolve(".marrow/dev/assets/devprobe/textures/block/cube.png.mcmeta");
        Files.createDirectories(cubeFile.getParent());
        Files.createDirectories(langFile.getParent());
        Files.createDirectories(texFile.getParent());

        byte[] goodPng = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBASc4220AAAAASUVORK5CYII="
        );
        String goodCube = "{\"parent\":\"minecraft:block/cube_all\"}";
        Files.writeString(cubeFile, goodCube, StandardCharsets.UTF_8);
        Files.write(texFile, goodPng);

        HostCoreRuntime cliRt = new HostCoreRuntime(cliB, cliDir, HostAbi.MC_26_4_1, true, true, false);
        try {
            check(cliRt.init(0L), "i341 init");
            AtomicInteger reloadCalls = new AtomicInteger();
            final List<java.util.concurrent.CompletableFuture<Void>> futBox =
                new ArrayList<java.util.concurrent.CompletableFuture<Void>>();
            cliRt.setClientResourceReloader(() -> {
                reloadCalls.incrementAndGet();
                return futBox.get(futBox.size() - 1);
            });

            // 3a. Initial valid model + PNG reload succeeds (pre-existing log error before offset is ignored).
            futBox.add(java.util.concurrent.CompletableFuture.completedFuture(null));
            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                1L, 1, List.of("assets/devprobe/models/block/cube.json", "assets/devprobe/textures/block/cube.png"), List.of());
            cliRt.servicePendingAssetReloads(1_000_000_000L);
            String r1 = cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            check(r1 != null && r1.contains("\"reloaded\":true") && !r1.contains("\"failed\""),
                "i341 clean reload ignores prior log error: " + r1);
            checkEq(1, reloadCalls.get(), "i341 reload called once");

            // 3b. Half-saved {"parent": is rejected without overwriting previous good override or calling reloader.
            Files.writeString(cubeFile, "{\"parent\":", StandardCharsets.UTF_8);
            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                2L, 1, List.of("assets/devprobe/models/block/cube.json"), List.of());
            cliRt.servicePendingAssetReloads(2_000_000_000L);
            String r2 = cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            check(r2 != null && r2.contains("\"seq\":2") && r2.contains("\"status\":200")
                && r2.contains("\"reloaded\":false") && r2.contains("\"assets_reloaded\":false")
                && r2.contains("\"failed\":[\"assets/devprobe/models/block/cube.json\"]")
                && r2.contains("invalid JSON in assets/devprobe/models/block/cube.json"),
                "i341 half-saved model rejected: " + r2);
            checkEq(1, reloadCalls.get(), "i341 all-invalid batch skips reloader");
            checkEq(goodCube,
                new String(cliRt.getVirtualPack().getResource("devprobe", "models/block/cube.json"), StandardCharsets.UTF_8),
                "i341 previous good model preserved");

            // 3c. Mixed batch: valid lang + trailing-garbage model + truncated PNG + bad mcmeta.
            Files.writeString(langFile, "{\"block.devprobe.cube\":\"Cube\"}", StandardCharsets.UTF_8);
            Files.writeString(cubeFile, "{} junk", StandardCharsets.UTF_8);
            Files.write(texFile, Arrays.copyOf(goodPng, 16));
            Files.writeString(metaFile, "[]", StandardCharsets.UTF_8);
            futBox.add(java.util.concurrent.CompletableFuture.completedFuture(null));
            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                3L, 1,
                List.of(
                    "assets/devprobe/textures/block/cube.png.mcmeta",
                    "assets/devprobe/lang/en_us.json",
                    "assets/devprobe/textures/block/cube.png",
                    "assets/devprobe/models/block/cube.json"
                ),
                List.of());
            cliRt.servicePendingAssetReloads(3_000_000_000L);
            String r3 = cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            check(r3 != null && r3.contains("\"seq\":3")
                && r3.contains("\"reloaded\":false")
                && r3.contains("\"assets_reloaded\":true")
                && r3.contains("\"applied\":1")
                && r3.contains("\"failed\":[\"assets/devprobe/models/block/cube.json\","
                    + "\"assets/devprobe/textures/block/cube.png\","
                    + "\"assets/devprobe/textures/block/cube.png.mcmeta\"]")
                && r3.contains("(+2 more failed)"),
                "i341 mixed batch reloads valid and lists sorted failed: " + r3);
            checkEq(2, reloadCalls.get(), "i341 mixed batch invokes reloader for valid file");
            checkEq("{\"block.devprobe.cube\":\"Cube\"}",
                new String(cliRt.getVirtualPack().getResource("devprobe", "lang/en_us.json"), StandardCharsets.UTF_8),
                "i341 valid lang applied");
            checkEq(goodCube,
                new String(cliRt.getVirtualPack().getResource("devprobe", "models/block/cube.json"), StandardCharsets.UTF_8),
                "i341 previous good model still preserved");
            check(Arrays.equals(goodPng, cliRt.getVirtualPack().getResource("devprobe", "textures/block/cube.png")),
                "i341 previous good png preserved");
            check(cliRt.getVirtualPack().getResource("devprobe", "textures/block/cube.png.mcmeta") == null,
                "i341 invalid new mcmeta not installed");

            // 3d. Syntactically valid JSON rejected by vanilla during async reload (captured via latest.log delta).
            Files.writeString(cubeFile, "{\"elements\":\"bad\"}", StandardCharsets.UTF_8);
            java.util.concurrent.CompletableFuture<Void> f4 = new java.util.concurrent.CompletableFuture<>();
            futBox.add(f4);
            cliB.configs.remove(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                4L, 1, List.of("assets/devprobe/models/block/cube.json"), List.of());
            cliRt.servicePendingAssetReloads(4_000_000_000L);
            Files.writeString(latestLog,
                "[12:00:04] [Worker-Main-2/ERROR]: Failed to load model othermod:models/block/x.json\n"
                + "[12:00:04] [Worker-Main-2/ERROR]: Failed to load model devprobe:models/block/cube.json\n"
                + "com.google.gson.JsonSyntaxException: Expected elements to be a JsonArray\n",
                StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
            f4.complete(null);
            cliRt.servicePendingAssetReloads(4_500_000_000L);
            String r4 = cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            check(r4 != null && r4.contains("\"seq\":4")
                && r4.contains("\"reloaded\":false")
                && r4.contains("\"assets_reloaded\":false")
                && r4.contains("\"failed\":[\"assets/devprobe/models/block/cube.json\"]")
                && r4.contains("Failed to load model devprobe:models/block/cube.json")
                && r4.contains("JsonSyntaxException"),
                "i341 reload-time log error captured: " + r4);

            // 3e. Missing parent model (implicit minecraft: namespace) mapped back to changed model file.
            Files.writeString(cubeFile, "{\"parent\":\"block/does_not_exist\"}", StandardCharsets.UTF_8);
            java.util.concurrent.CompletableFuture<Void> f5 = new java.util.concurrent.CompletableFuture<>();
            futBox.add(f5);
            cliB.configs.remove(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                5L, 1, List.of("assets/devprobe/models/block/cube.json"), List.of());
            cliRt.servicePendingAssetReloads(5_000_000_000L);
            Files.writeString(latestLog,
                "[12:00:05] [Worker-Main-2/WARN]: Missing block model: minecraft:block/does_not_exist\n",
                StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
            f5.complete(null);
            cliRt.servicePendingAssetReloads(5_200_000_000L);
            String r5 = cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            check(r5 != null && r5.contains("\"reloaded\":false")
                && r5.contains("\"failed\":[\"assets/devprobe/models/block/cube.json\"]")
                && r5.contains("minecraft:block/does_not_exist"),
                "i341 missing parent model captured: " + r5);

            // 3f. Saving a fixed model recovers cleanly even if another mod still logs an error.
            Files.writeString(cubeFile, goodCube, StandardCharsets.UTF_8);
            java.util.concurrent.CompletableFuture<Void> f6 = new java.util.concurrent.CompletableFuture<>();
            futBox.add(f6);
            cliB.configs.remove(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                6L, 1, List.of("assets/devprobe/models/block/cube.json"), List.of());
            cliRt.servicePendingAssetReloads(6_000_000_000L);
            Files.writeString(latestLog,
                "[12:00:06] [Worker-Main-2/ERROR]: Failed to load model othermod:models/block/x.json\n",
                StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
            f6.complete(null);
            cliRt.servicePendingAssetReloads(6_100_000_000L);
            String r6 = cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            check(r6 != null && r6.contains("\"reloaded\":true") && !r6.contains("\"failed\""),
                "i341 fixed model recovers and ignores unrelated mod error: " + r6);

            // 3g. Multi-chunk: chunk 1 stages valid file (reload:false), chunk 2 has only invalid file (reload:true)
            // -> reloader still runs for chunk 1's valid file and reports assets_reloaded:true + chunk 2's failed.
            Files.writeString(langFile, "{\"block.devprobe.cube\":\"Cube v2\"}", StandardCharsets.UTF_8);
            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                7L, 0, List.of("assets/devprobe/lang/en_us.json"), List.of());
            cliRt.servicePendingAssetReloads(7_000_000_000L);
            int callsBefore8 = reloadCalls.get();
            Files.writeString(cubeFile, "{\"parent\":", StandardCharsets.UTF_8);
            futBox.add(java.util.concurrent.CompletableFuture.completedFuture(null));
            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                8L, 1, List.of("assets/devprobe/models/block/cube.json"), List.of());
            cliRt.servicePendingAssetReloads(7_100_000_000L);
            String r8 = cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            checkEq(callsBefore8 + 1, reloadCalls.get(), "i341 multi-chunk reloads staged valid file");
            check(r8 != null && r8.contains("\"reloaded\":false")
                && r8.contains("\"assets_reloaded\":true")
                && r8.contains("\"failed\":[\"assets/devprobe/models/block/cube.json\"]"),
                "i341 multi-chunk mixed result: " + r8);

            // 3h. Log rotation (file shrinks during reload) still captures the new error.
            Files.writeString(cubeFile, "{\"elements\":\"bad\"}", StandardCharsets.UTF_8);
            java.util.concurrent.CompletableFuture<Void> f9 = new java.util.concurrent.CompletableFuture<>();
            futBox.add(f9);
            cliB.configs.remove(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            cliB.agentAssetReloadResponse = encodeAssetReloadWire(
                9L, 1, List.of("assets/devprobe/models/block/cube.json"), List.of());
            cliRt.servicePendingAssetReloads(8_000_000_000L);
            Files.writeString(latestLog,
                "[00:00:01] [Worker-Main-1/ERROR]: Failed to load model devprobe:models/block/cube.json\n",
                StandardCharsets.UTF_8);
            f9.complete(null);
            cliRt.servicePendingAssetReloads(8_100_000_000L);
            String r9 = cliB.configs.get(HostCoreRuntime.CFG_AGENT_ASSET_RELOAD_RESULT);
            check(r9 != null && r9.contains("\"reloaded\":false")
                && r9.contains("\"failed\":[\"assets/devprobe/models/block/cube.json\"]"),
                "i341 rotated log still captured: " + r9);
        } finally {
            cliRt.shutdown();
        }
        checkEq(0x743CD49B553E7CC0L, HostAbi.ABI_SCHEMA_HASH, "i341: ABI_SCHEMA_HASH preserved");
    }

    private static void testIssue314WorldMetaAndServerAddress(Path tmp) throws Exception {
        // 1. HudBridgeCodec.encodeServerAddress (MHD1_OP_SERVER_ADDRESS = 4).
        checkEq(16652, HudBridgeCodec.MHD1_MAX_RECORD_BYTES, "i314: MHD1_MAX_RECORD_BYTES unchanged");
        checkEq(524, HudBridgeCodec.MHD1_SERVER_ADDRESS_MAX_BYTES, "i314: server addr max record 524 B");
        byte[] hbuf = new byte[HudBridgeCodec.MHD1_SERVER_ADDRESS_MAX_BYTES];
        checkEq(0, HudBridgeCodec.encodeServerAddress(new byte[11], 0, ""), "i314: short addr buf rejected");
        int an = HudBridgeCodec.encodeServerAddress(hbuf, 0, "play.example.com:25565");
        checkEq(12 + 22, an, "i314: encoded server address len");
        checkEq(HudBridgeCodec.MHD1_MAGIC, Xxh64.le32(hbuf, 0), "i314: addr magic");
        checkEq(HudBridgeCodec.MHD1_OP_SERVER_ADDRESS, Xxh64.le32(hbuf, 4), "i314: addr op");
        checkEq(22, Xxh64.le32(hbuf, 8), "i314: addr payload len");
        checkEq("play.example.com:25565", new String(hbuf, 12, 22, StandardCharsets.UTF_8), "i314: addr text");
        checkEq(0, HudBridgeCodec.encodeServerAddress(new byte[an - 1], 0, "play.example.com:25565"),
            "i314: 1-byte-short addr buf rejected");
        for (String bad : new String[] { null, "", "a\nb", "a\rb", "a\0b", "a\u007Fb", "a\u0085b" }) {
            int bn = HudBridgeCodec.encodeServerAddress(hbuf, 0, bad);
            checkEq(12, bn, "i314: empty/control addr clears (12 B)");
            checkEq(0, Xxh64.le32(hbuf, 8), "i314: empty/control addr len 0");
        }
        String snow200 = "\u2603".repeat(200);
        int sn = HudBridgeCodec.encodeServerAddress(hbuf, 0, snow200);
        checkEq(12 + 510, sn, "i314: server addr truncated on UTF-8 boundary to 510 B");

        // 2. WorldMetaCodec (MWM1) encoding and sanitization.
        checkEq(4136, WorldMetaCodec.MAX_RECORD_BYTES, "i314: MWM1 max record 4136 B");
        byte[] wbuf = new byte[WorldMetaCodec.MAX_RECORD_BYTES];
        checkEq(0, WorldMetaCodec.encodeWorldInfoSet(new byte[47], 0, 0, 1L, 2L, 0f, 0f, 0, false, -64, 384),
            "i314: short world info rejected");
        checkEq(0, WorldMetaCodec.encodeWorldInfoSet(wbuf, 0, 0, 1L, 2L, 0f, 0f, 0, false, -64, -1),
            "i314: negative height rejected");
        int wn = WorldMetaCodec.encodeWorldInfoSet(
            wbuf, 0, -1, 99_999L, 6_000L, Float.NaN, 2.5f, 99, true, -64, 384
        );
        checkEq(48, wn, "i314: world info set 48 B");
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(wbuf, 0, wn).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        checkEq(WorldMetaCodec.MWM1_MAGIC, bb.getInt(0), "i314: MWM1 magic");
        checkEq(WorldMetaCodec.OP_WORLD_INFO_SET, bb.getInt(4), "i314: OP_WORLD_INFO_SET");
        checkEq(-1, bb.getInt(8), "i314: dim -1");
        checkEq(99_999L, bb.getLong(12), "i314: gameTime");
        checkEq(6_000L, bb.getLong(20), "i314: dayTime");
        check(bb.getFloat(28) == 0.0f, "i314: NaN rain -> 0.0");
        check(bb.getFloat(32) == 1.0f, "i314: >1 thunder -> 1.0");
        checkEq(-64, bb.getInt(36), "i314: minY");
        checkEq(384, bb.getInt(40), "i314: height");
        checkEq(WorldMetaCodec.DIFFICULTY_HARD, bb.get(44) & 0xFF, "i314: difficulty clamped to HARD");
        checkEq(1, bb.get(45) & 0xFF, "i314: hardcore 1");
        check(WorldMetaCodec.clampWeather(Float.POSITIVE_INFINITY) == 0.0f
            && WorldMetaCodec.clampWeather(Float.NEGATIVE_INFINITY) == 0.0f
            && WorldMetaCodec.clampWeather(-0.5f) == 0.0f, "i314: clampWeather non-finite/neg");

        String[] lines = new String[] { "Hello", "", snow200, "hi\uD83D", "Back", null, "", "End" };
        int sLen = WorldMetaCodec.encodeSignSet(wbuf, 0, 0, -1, 64, -17, lines);
        checkEq(40 + 5 + 0 + 510 + 2 + 4 + 0 + 0 + 3, sLen, "i314: sign set total len");
        java.nio.ByteBuffer sb = java.nio.ByteBuffer.wrap(wbuf, 0, sLen).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        checkEq(WorldMetaCodec.OP_SIGN_SET, sb.getInt(4), "i314: OP_SIGN_SET");
        checkEq(5, sb.getShort(24) & 0xFFFF, "i314: line 0 len");
        checkEq(0, sb.getShort(26) & 0xFFFF, "i314: line 1 empty");
        checkEq(510, sb.getShort(28) & 0xFFFF, "i314: line 2 UTF-8 clamped 510");
        checkEq(2, sb.getShort(30) & 0xFFFF, "i314: line 3 trailing high surrogate stripped");
        checkEq(4, sb.getShort(32) & 0xFFFF, "i314: back line 0 len");
        checkEq(3, sb.getShort(38) & 0xFFFF, "i314: back line 3 len");
        checkEq(0, WorldMetaCodec.encodeSignSet(new byte[sLen - 1], 0, 0, 0, 0, 0, lines),
            "i314: short sign buf rejected");
        checkEq(12, WorldMetaCodec.encodeWorldInfoRemove(wbuf, 0, 1), "i314: world info remove 12 B");
        checkEq(24, WorldMetaCodec.encodeSignRemove(wbuf, 0, 0, 1, 2, 3), "i314: sign remove 24 B");
        checkEq(20, WorldMetaCodec.encodeSignClearChunk(wbuf, 0, 0, -1, -2), "i314: sign clear chunk 20 B");
        checkEq(8, WorldMetaCodec.encodeClearAll(wbuf, 0), "i314: clear all 8 B");
        checkEq(8, WorldMetaCodec.encodeSignClearAll(wbuf, 0), "i314: sign clear all 8 B");

        // 3. SignSyncTracker lifecycle, chunk-indexed eviction, and bounds.
        WorldMetaCodec.SignSyncTracker tr = new WorldMetaCodec.SignSyncTracker();
        tr.onChunkLoaded(0, -1, -2);
        tr.onChunkLoaded(0, 0, 0);
        checkEq(2, tr.loadedChunkCount(), "i314: 2 loaded chunks");
        check(tr.updateActive(true) == WorldMetaCodec.SignSyncTracker.ActiveTransition.SCAN,
            "i314: false->true triggers SCAN");
        check(tr.updateActive(true) == WorldMetaCodec.SignSyncTracker.ActiveTransition.NONE,
            "i314: true->true is NONE");
        WorldMetaCodec.SignSyncTracker.BlockKey k1 = new WorldMetaCodec.SignSyncTracker.BlockKey(0, -1, 64, -17);
        WorldMetaCodec.SignSyncTracker.BlockKey k2 = new WorldMetaCodec.SignSyncTracker.BlockKey(0, 2, 64, 3);
        check(tr.markDirty(0, -1, 64, -17), "i314: markDirty k1");
        check(tr.markDirty(0, -2, 64, -18), "i314: markDirty k1b");
        check(tr.canFit(k1, 100), "i314: k1 fits");
        tr.recordPublished(k1, 100, 0x11L);
        tr.recordPublished(k2, 50, 0x22L);
        check(tr.matchesPublished(k1, 100, 0x11L) && !tr.matchesPublished(k1, 100, 0x12L),
            "i314: matchesPublished");
        checkEq(150L, tr.publishedTotalBytes(), "i314: total bytes 150");
        // clearAllBlockEntities drops dirty + published in (-1, -2) and keeps chunk loaded.
        tr.onChunkBlockEntitiesCleared(0, -1, -2);
        check(tr.isChunkLoaded(0, -1, -2), "i314: chunk stays loaded after clearAllBlockEntities");
        checkEq(0, tr.dirtyCount(), "i314: dirty in cleared chunk dropped");
        checkEq(1, tr.publishedCount(), "i314: k1 removed from published");
        checkEq(50L, tr.publishedTotalBytes(), "i314: total bytes 50 after chunk clear");
        checkEq(1, tr.pendingChunkClearCount(), "i314: pending chunk clear queued");
        check(new WorldMetaCodec.SignSyncTracker.ChunkKey(0, -1, -2).equals(tr.pollChunkClear()),
            "i314: polled chunk clear (-1, -2)");
        // Unload (0, 0) removes chunk and queues chunk clear.
        tr.onChunkUnloaded(0, 0, 0);
        check(!tr.isChunkLoaded(0, 0, 0) && tr.publishedCount() == 0 && tr.publishedTotalBytes() == 0L,
            "i314: chunk unload evicts k2");
        check(tr.pollChunkClear() != null, "i314: unload queued chunk clear");
        // 4 MiB byte cap and in-place replacement accounting (1024 * 4096 = 4 MiB).
        for (int i = 0; i < 1024; i++) {
            WorldMetaCodec.SignSyncTracker.BlockKey bk = new WorldMetaCodec.SignSyncTracker.BlockKey(0, i, 0, 0);
            check(tr.canFit(bk, 4096), "i314: 4 KiB sign " + i + " fits");
            tr.recordPublished(bk, 4096, i);
        }
        checkEq((long) WorldMetaCodec.SIGN_MIRROR_MAX_BYTES, tr.publishedTotalBytes(), "i314: exact 4 MiB");
        check(!tr.canFit(new WorldMetaCodec.SignSyncTracker.BlockKey(0, 9999, 0, 0), 1),
            "i314: +1 B past 4 MiB rejected");
        check(tr.canFit(new WorldMetaCodec.SignSyncTracker.BlockKey(0, 0, 0, 0), 4096),
            "i314: in-place same-size update fits at 4 MiB");
        tr.markAllPublishedDirty();
        checkEq(1024, tr.dirtyCount(), "i314: markAllPublishedDirty queues all 1024");
        check(tr.updateActive(false) == WorldMetaCodec.SignSyncTracker.ActiveTransition.DEACTIVATED,
            "i314: deactivation clears tracked signs");
        checkEq(0, tr.publishedCount(), "i314: published 0 after deactivation");
        checkEq(0L, tr.publishedTotalBytes(), "i314: bytes 0 after deactivation");
        check(tr.isChunkLoaded(0, -1, -2), "i314: loadedChunks retained across deactivation");
        // 16,384 sign-count cap and MAX_DIRTY overflow rescan.
        tr.reset();
        checkEq(0, tr.loadedChunkCount(), "i314: reset clears loadedChunks");
        check(tr.updateActive(true) == WorldMetaCodec.SignSyncTracker.ActiveTransition.SCAN, "i314: rescan");
        for (int i = 0; i < WorldMetaCodec.SIGN_MIRROR_MAX_SIGNS; i++) {
            tr.recordPublished(new WorldMetaCodec.SignSyncTracker.BlockKey(0, i, 1, 0), 0, 0L);
        }
        check(!tr.canFit(new WorldMetaCodec.SignSyncTracker.BlockKey(0, 99_999, 1, 0), 0),
            "i314: 16385th sign rejected");
        check(tr.canFit(new WorldMetaCodec.SignSyncTracker.BlockKey(0, 0, 1, 0), 16),
            "i314: in-place update at 16384 signs allowed");
        tr.requestFullScanAfterWorldLoad();
        checkEq(0, tr.publishedCount(), "i314: requestFullScan clears published");
        check(tr.updateActive(true) == WorldMetaCodec.SignSyncTracker.ActiveTransition.SCAN,
            "i314: requestFullScan triggers SCAN");
        for (int i = 0; i < WorldMetaCodec.SignSyncTracker.MAX_DIRTY; i++) {
            check(tr.markDirty(0, i, 2, 0), "i314: dirty " + i);
        }
        check(!tr.markDirty(0, 99_999, 2, 0), "i314: dirty overflow returns false");
        check(tr.updateActive(true) == WorldMetaCodec.SignSyncTracker.ActiveTransition.NONE,
            "i314: overflow waits until dirty drains");
        while (tr.pollDirty() != null) {
            // drain
        }
        check(tr.updateActive(true) == WorldMetaCodec.SignSyncTracker.ActiveTransition.SCAN,
            "i314: overflow triggers SCAN once drained");

        // 4. HostCoreRuntime ring gating, 16 KiB reserve headroom, and clear on world load / disconnect.
        checkEq("marrow.world_meta_ring", HostCoreRuntime.CFG_WORLD_META_RING, "i314: cfg key");
        byte[] wiRec = new byte[WorldMetaCodec.WORLD_INFO_SET_BYTES];
        WorldMetaCodec.encodeWorldInfoSet(wiRec, 0, 0, 10L, 20L, 0.25f, 0.0f, 2, false, -64, 384);
        byte[] addrRec = new byte[64];
        int addrLen = HudBridgeCodec.encodeServerAddress(addrRec, 0, "mc.example.com");
        for (boolean dedicated : new boolean[] { false, true }) {
            MockBackend b = new MockBackend();
            HostCoreRuntime rt = new HostCoreRuntime(
                b, tmp.resolve(dedicated ? "i314-srv" : "i314-cli"), HostAbi.MC_26_4_1, true, false, dedicated
            );
            try {
                rt.init(1L);
                check(!rt.publishWorldMetaRecord(wiRec, 0, wiRec.length), "i314: blocked without CAP_WORLD_READ");
                check(!rt.tryPublishWorldMetaSignRecord(wbuf, 0, sLen), "i314: sign blocked without CAP_WORLD_READ");
                check(!rt.publishHudMirrorRecord(addrRec, 0, addrLen), "i314: addr blocked without CAP_HUD");
                rt.hostFrame().putInt(
                    HostCoreRuntime.HF_ACTIVE_CAPS_MASK,
                    (int) (HostAbi.CAP_WORLD_READ | HostAbi.CAP_HUD)
                );
                rt.syncHooksMask();
                check(rt.publishHudMirrorRecord(addrRec, 0, addrLen) == !dedicated,
                    "i314: addr allowed only on client (ded=" + dedicated + ")");
                check(rt.publishWorldMetaRecord(wiRec, 0, wiRec.length),
                    "i314: world info allowed on both sides (ded=" + dedicated + ")");
                if (!dedicated) {
                    // Fill ring with 4 KiB sign records until reserve stops sign pushes.
                    String full512 = "x".repeat(512);
                    String[] big8 = new String[] { full512, full512, full512, full512, full512, full512, full512, full512 };
                    int bigLen = WorldMetaCodec.encodeSignSet(wbuf, 0, 0, 1, 2, 3, big8);
                    int pushed = 0;
                    while (rt.tryPublishWorldMetaSignRecord(wbuf, 0, bigLen)) {
                        pushed++;
                    }
                    check(pushed > 100 && pushed < 130, "i314: sign burst bounded by ring reserve, pushed=" + pushed);
                    DualSpscRing ring = DualSpscRing.attach(rt.worldMetaRing());
                    check(ring.freeBytes() >= WorldMetaCodec.SIGN_RING_RESERVE_BYTES,
                        "i314: >=16 KiB headroom preserved");
                    // WorldInfo still fits inside the reserved headroom.
                    check(rt.publishWorldMetaRecord(wiRec, 0, wiRec.length),
                        "i314: world info succeeds inside reserved headroom");
                    // onBeforeWorldLoad clears unread records and leaves OP_CLEAR_ALL.
                    rt.onBeforeWorldLoad();
                    byte[] pop = new byte[64];
                    checkEq(8, ring.tryPop(pop), "i314: onBeforeWorldLoad pushes 8 B clear");
                    checkEq(WorldMetaCodec.OP_CLEAR_ALL, Xxh64.le32(pop, 4), "i314: OP_CLEAR_ALL on world load");
                    check(ring.tryPop(pop) < 0, "i314: ring empty after popping clear");
                    // onDisconnect also clears and pushes OP_CLEAR_ALL.
                    check(rt.publishWorldMetaRecord(wiRec, 0, wiRec.length), "i314: push before disconnect");
                    rt.onDisconnect();
                    checkEq(8, ring.tryPop(pop), "i314: onDisconnect pushes 8 B clear");
                    checkEq(WorldMetaCodec.OP_CLEAR_ALL, Xxh64.le32(pop, 4), "i314: OP_CLEAR_ALL on disconnect");
                }
            } finally {
                rt.shutdown();
            }
        }
    }

    private static void testIssue351BlockAcksCodecTrackerAndGating(Path tmp) throws Exception {
        // 1. WorldMetaCodec OP_BLOCK_ACKS_SET (16 B) encoding and bounds.
        checkEq(0x743CD49B553E7CC0L, HostAbi.ABI_SCHEMA_HASH, "i351: ABI_SCHEMA_HASH preserved");
        checkEq(7, WorldMetaCodec.OP_BLOCK_ACKS_SET, "i351: OP_BLOCK_ACKS_SET == 7");
        checkEq(16, WorldMetaCodec.BLOCK_ACKS_SET_BYTES, "i351: BLOCK_ACKS_SET_BYTES == 16");
        checkEq(4136, WorldMetaCodec.MAX_RECORD_BYTES, "i351: MAX_RECORD_BYTES unchanged");
        byte[] buf = new byte[32];
        checkEq(0, WorldMetaCodec.encodeBlockAcksSet(null, 0, 1, 1), "i351: null dst rejected");
        checkEq(0, WorldMetaCodec.encodeBlockAcksSet(buf, -1, 1, 1), "i351: neg off rejected");
        checkEq(0, WorldMetaCodec.encodeBlockAcksSet(new byte[15], 0, 1, 1), "i351: short dst rejected");
        checkEq(0, WorldMetaCodec.encodeBlockAcksSet(buf, 17, 1, 1), "i351: short tail rejected");
        checkEq(16, WorldMetaCodec.encodeBlockAcksSet(buf, 4, 42, 39), "i351: encode 16 B at off 4");
        checkEq(WorldMetaCodec.MWM1_MAGIC, Xxh64.le32(buf, 4), "i351: MWM1 magic");
        checkEq(WorldMetaCodec.OP_BLOCK_ACKS_SET, Xxh64.le32(buf, 8), "i351: OP_BLOCK_ACKS_SET");
        checkEq(42, Xxh64.le32(buf, 12), "i351: sent LE");
        checkEq(39, Xxh64.le32(buf, 16), "i351: confirmed LE");
        checkEq(16, WorldMetaCodec.encodeBlockAcksSet(buf, 0, -5, Integer.MIN_VALUE), "i351: neg clamped");
        checkEq(0, Xxh64.le32(buf, 8), "i351: neg sent -> 0");
        checkEq(0, Xxh64.le32(buf, 12), "i351: neg confirmed -> 0");

        // 2. BlockAckTracker lifecycle, clamping, idle dedup, and weak-reference retention.
        WorldMetaCodec.BlockAckTracker tr = new WorldMetaCodec.BlockAckTracker();
        checkEq(0, tr.sent(), "i351: init sent 0");
        checkEq(0, tr.confirmed(), "i351: init confirmed 0");
        check(!tr.needsPublish() && !tr.hasPublishedNonZero(), "i351: init idle");
        Object lvl1 = new Object();
        Object h1 = new Object();
        check(tr.observeLevel(lvl1), "i351: first level observed");
        check(!tr.observeLevel(lvl1), "i351: same level idempotent");
        check(!tr.needsPublish(), "i351: still idle at (0, 0)");
        tr.bindHandler(lvl1, h1);
        check(tr.handlerFor(lvl1) == h1, "i351: handler bound to lvl1");
        tr.updateSent(lvl1, -3);
        checkEq(0, tr.sent(), "i351: negative sent ignored");
        tr.updateSent(lvl1, 5);
        check(tr.needsPublish() && tr.sent() == 5 && tr.confirmed() == 0, "i351: sent 5 pending");
        tr.recordAck(lvl1, h1, 5, 3);
        tr.recordAck(lvl1, h1, 5, 2); // out-of-order lower ack ignored
        tr.recordAck(lvl1, h1, 5, -1); // negative ack ignored
        checkEq((5L << 32) | 3L, tr.snapshot(), "i351: snapshot (5, 3)");
        tr.markPublished(5, 3);
        check(!tr.needsPublish() && tr.hasPublishedNonZero(), "i351: idle after publish");
        tr.updateSent(lvl1, 5);
        check(!tr.needsPublish(), "i351: no churn when unchanged");

        // Dimension change / new ClientLevel resets to (0, 0) and marks publish needed.
        Object lvl2 = new Object();
        Object h2 = new Object();
        check(tr.observeLevel(lvl2), "i351: new level changes identity");
        check(tr.handlerFor(lvl1) == null && tr.handlerFor(lvl2) == null, "i351: old handler dropped");
        checkEq(0L, tr.snapshot(), "i351: reset to (0, 0) on new level");
        check(tr.needsPublish(), "i351: (0, 0) reset needs publish after (5, 3)");
        tr.markPublished(0, 0);
        check(!tr.needsPublish() && !tr.hasPublishedNonZero(), "i351: idle after (0, 0) publish");

        // Stale ack from previous dimension is clamped to current level's sent.
        tr.recordAck(lvl2, h2, 0, 50);
        checkEq(0L, tr.snapshot(), "i351: stale ack at sent=0 clamped to 0");
        tr.recordAck(lvl2, h2, 1, 50);
        checkEq((1L << 32) | 1L, tr.snapshot(), "i351: stale/merged ack at sent=1 clamped to 1");
        tr.updateSent(lvl2, 2);
        checkEq((2L << 32) | 1L, tr.snapshot(), "i351: next action 2 stays unconfirmed");
        tr.markPublished(2, 1);
        tr.markUnpublished();
        check(tr.needsPublish() && !tr.hasPublishedNonZero(), "i351: markUnpublished triggers republish");
        tr.markPublished(2, 1);
        check(tr.observeLevel(null), "i351: null level resets");
        checkEq(0L, tr.snapshot(), "i351: null level -> (0, 0)");
        check(tr.needsPublish(), "i351: null level needs (0, 0) publish");
        tr.resetAll();
        check(!tr.needsPublish() && !tr.hasPublishedNonZero(), "i351: resetAll clears published");

        // WeakReference does not strongly retain an abandoned level/handler.
        Object ephemeralLevel = new Object();
        Object ephemeralHandler = new Object();
        java.lang.ref.WeakReference<Object> weakLvl = new java.lang.ref.WeakReference<>(ephemeralLevel);
        java.lang.ref.WeakReference<Object> weakHdl = new java.lang.ref.WeakReference<>(ephemeralHandler);
        tr.bindHandler(ephemeralLevel, ephemeralHandler);
        ephemeralLevel = null;
        ephemeralHandler = null;
        for (int i = 0; i < 10 && (weakLvl.get() != null || weakHdl.get() != null); i++) {
            System.gc();
            Thread.sleep(10L);
        }
        check(weakLvl.get() == null && weakHdl.get() == null, "i351: level and handler weakly held");

        // 3. HostCoreRuntime gating: CAP_WORLD_READ-only on client, zero HUD leak, blocked on dedicated server.
        byte[] addrRec = new byte[64];
        int addrLen = HudBridgeCodec.encodeServerAddress(addrRec, 0, "mc.example.com");
        byte[] wiRec = new byte[WorldMetaCodec.WORLD_INFO_SET_BYTES];
        WorldMetaCodec.encodeWorldInfoSet(wiRec, 0, 0, 10L, 20L, 0.0f, 0.0f, 1, false, -64, 384);
        for (boolean dedicated : new boolean[] { false, true }) {
            MockBackend b = new MockBackend();
            HostCoreRuntime rt = new HostCoreRuntime(
                b, tmp.resolve(dedicated ? "i351-srv" : "i351-cli"), HostAbi.MC_26_4_1, true, false, dedicated
            );
            try {
                rt.init(1L);
                check(!rt.isBlockAckMirrorActive(), "i351: inactive without CAP_WORLD_READ");
                check(!rt.publishBlockAcks(1, 0), "i351: publish blocked without CAP_WORLD_READ");
                checkEq(0L, rt.worldMetaRingAddress(), "i351: worldMeta ring unallocated when inactive");
                checkEq(0L, rt.hudMirrorRingAddress(), "i351: hudMirror ring unallocated when inactive");
                check(rt.clearBlockAcksMirror() == !dedicated, "i351: clear no-op when unallocated on client");
                checkEq(0L, rt.worldMetaRingAddress(), "i351: clear does not allocate ring");

                // Grant CAP_WORLD_READ ONLY (no CAP_HUD).
                rt.hostFrame().putInt(HostCoreRuntime.HF_ACTIVE_CAPS_MASK, (int) HostAbi.CAP_WORLD_READ);
                rt.syncHooksMask();
                check(!rt.isHudMirrorActive(), "i351: HUD mirror stays off for .WorldRead-only");
                check(!rt.publishHudMirrorRecord(addrRec, 0, addrLen), "i351: HUD record blocked without CAP_HUD");
                checkEq(0L, rt.hudMirrorRingAddress(), "i351: no HUD ring allocated for .WorldRead-only");
                if (dedicated) {
                    check(!rt.isBlockAckMirrorActive(), "i351: inactive on dedicated server");
                    check(!rt.publishBlockAcks(7, 4), "i351: blocked on dedicated server");
                    check(!rt.clearBlockAcksMirror(), "i351: clear blocked on dedicated server");
                    checkEq(0L, rt.worldMetaRingAddress(), "i351: no ring allocated on dedicated server");
                } else {
                    check(rt.isBlockAckMirrorActive(), "i351: active on client with CAP_WORLD_READ");
                    check(rt.publishBlockAcks(7, 4), "i351: publish (7, 4)");
                    checkEq(0L, rt.hudMirrorRingAddress(), "i351: HUD ring still unallocated after publish");
                    DualSpscRing ring = DualSpscRing.attach(rt.worldMetaRing());
                    byte[] pop = new byte[64];
                    checkEq(16, ring.tryPop(pop), "i351: popped 16 B record");
                    checkEq(WorldMetaCodec.MWM1_MAGIC, Xxh64.le32(pop, 0), "i351: ring magic");
                    checkEq(WorldMetaCodec.OP_BLOCK_ACKS_SET, Xxh64.le32(pop, 4), "i351: ring op");
                    checkEq(7, Xxh64.le32(pop, 8), "i351: ring sent");
                    checkEq(4, Xxh64.le32(pop, 12), "i351: ring confirmed");

                    // clearBlockAcksMirror keeps unread WorldInfo intact and works even after CAP_WORLD_READ drops.
                    check(rt.publishWorldMetaRecord(wiRec, 0, wiRec.length), "i351: push WorldInfo");
                    rt.hostFrame().putInt(HostCoreRuntime.HF_ACTIVE_CAPS_MASK, 0);
                    rt.syncHooksMask();
                    check(!rt.publishBlockAcks(8, 8), "i351: publish blocked after cap drop");
                    check(rt.clearBlockAcksMirror(), "i351: clearBlockAcksMirror works after cap drop");
                    checkEq(WorldMetaCodec.WORLD_INFO_SET_BYTES, ring.tryPop(pop), "i351: WorldInfo preserved");
                    checkEq(16, ring.tryPop(pop), "i351: clear (0, 0) popped");
                    checkEq(WorldMetaCodec.OP_BLOCK_ACKS_SET, Xxh64.le32(pop, 4), "i351: clear op");
                    checkEq(0, Xxh64.le32(pop, 8), "i351: clear sent 0");
                    checkEq(0, Xxh64.le32(pop, 12), "i351: clear confirmed 0");

                    // Sign bursts cannot starve OP_BLOCK_ACKS_SET (16 KiB headroom).
                    rt.hostFrame().putInt(HostCoreRuntime.HF_ACTIVE_CAPS_MASK, (int) HostAbi.CAP_WORLD_READ);
                    rt.syncHooksMask();
                    byte[] sbuf = new byte[WorldMetaCodec.MAX_RECORD_BYTES];
                    String full512 = "y".repeat(512);
                    String[] big8 = new String[] { full512, full512, full512, full512, full512, full512, full512, full512 };
                    int bigLen = WorldMetaCodec.encodeSignSet(sbuf, 0, 0, 1, 2, 3, big8);
                    while (rt.tryPublishWorldMetaSignRecord(sbuf, 0, bigLen)) {
                        // fill until reserve stops sign pushes
                    }
                    check(rt.publishBlockAcks(9, 9), "i351: block acks fit inside reserved headroom");

                    // Disconnect clears ring and pushes OP_CLEAR_ALL.
                    rt.onDisconnect();
                    checkEq(8, ring.tryPop(pop), "i351: onDisconnect pushes 8 B clear");
                    checkEq(WorldMetaCodec.OP_CLEAR_ALL, Xxh64.le32(pop, 4), "i351: OP_CLEAR_ALL");
                }
            } finally {
                rt.shutdown();
            }
        }
    }

    private static void testIssue362BlockAppearanceCodecAndGating(Path tmp) throws Exception {
        // 1. ARGB -> RGBA conversion and sRGB <-> linear round-trip.
        checkEq(0x1234_56AB, BlockAppearanceCodec.argbToRgba(0xAB12_3456), "i362: argbToRgba");
        for (int c = 0; c < 256; c++) {
            int rt = BlockAppearanceCodec.linearToSrgbByte(BlockAppearanceCodec.srgbToLinear(c));
            checkEq(c, rt, "i362: sRGB round-trip " + c);
        }

        // 2. Alpha-weighted linear-RGB UV sub-rect averaging (50% black + 50% white -> ~188 sRGB, NOT 128).
        int[] bw = new int[] {
            0x0000_00FF, 0xFFFF_FFFF,
            0xFF00_0000, 0x00FF_00FF, // transparent red must NOT bleed into opaque green!
        };
        BlockAppearanceCodec.SpriteThumb thumb = new BlockAppearanceCodec.SpriteThumb(2, 2, bw, false);
        int topHalf = BlockAppearanceCodec.averageUvRectRgba(thumb, 0.0f, 0.0f, 1.0f, 0.5f);
        int topR = (topHalf >>> 24) & 0xFF;
        check(topR >= 187 && topR <= 189, "i362: linear-RGB 50/50 black+white is ~188, got " + topR);
        checkEq(0xFF, topHalf & 0xFF, "i362: top half opaque alpha");

        int botHalf = BlockAppearanceCodec.averageUvRectRgba(thumb, 0.0f, 0.5f, 1.0f, 1.0f);
        checkEq(0x00, (botHalf >>> 24) & 0xFF, "i362: transparent red ignored (R=0)");
        checkEq(0xFF, (botHalf >>> 16) & 0xFF, "i362: opaque green preserved (G=255)");
        checkEq(0x00, (botHalf >>> 8) & 0xFF, "i362: B=0");
        checkEq(128, botHalf & 0xFF, "i362: 50% coverage alpha=128");

        // Inverted UV rect and fully transparent sub-rect.
        checkEq(topHalf, BlockAppearanceCodec.averageUvRectRgba(thumb, 1.0f, 0.5f, 0.0f, 0.0f), "i362: inverted UV");
        checkEq(0, BlockAppearanceCodec.averageUvRectRgba(thumb, 0.0f, 0.5f, 0.5f, 1.0f), "i362: transparent texel -> 0");

        // Downsample 32x32 ARGB -> 16x16 thumbnail.
        BlockAppearanceCodec.SpriteThumb ds = BlockAppearanceCodec.captureThumbFromArgb(
            32, 32, (x, y) -> (y < 16) ? 0xFFFF_0000 : 0x8000_00FF, true
        );
        check(ds != null && ds.width == 16 && ds.height == 16 && ds.animated, "i362: 32x32 -> 16x16 thumb");
        checkEq(0xFF00_00FF, ds.rgba[0], "i362: top row red RGBA");
        checkEq(0x0000_FF80, ds.rgba[15 * 16], "i362: bottom row half-alpha blue RGBA");

        // 3. 4-sentinel tint classification + 2-pass collision guard for constant tints.
        checkEq(BlockAppearanceCodec.TINT_GRASS, BlockAppearanceCodec.classifyTint(BlockAppearanceCodec.SENTINEL_GRASS), "i362: grass sentinel");
        checkEq(BlockAppearanceCodec.TINT_FOLIAGE, BlockAppearanceCodec.classifyTint(BlockAppearanceCodec.SENTINEL_FOLIAGE), "i362: foliage sentinel");
        checkEq(BlockAppearanceCodec.TINT_DRY_FOLIAGE, BlockAppearanceCodec.classifyTint(BlockAppearanceCodec.SENTINEL_DRY_FOLIAGE), "i362: dry foliage sentinel");
        checkEq(BlockAppearanceCodec.TINT_WATER, BlockAppearanceCodec.classifyTint(BlockAppearanceCodec.SENTINEL_WATER), "i362: water sentinel");
        checkEq(BlockAppearanceCodec.TINT_NONE, BlockAppearanceCodec.classifyTint(0xFF80_A755), "i362: birch constant");
        checkEq(BlockAppearanceCodec.TINT_NONE, BlockAppearanceCodec.classifyTint(0xFF61_9961), "i362: spruce constant");
        checkEq(BlockAppearanceCodec.TINT_NONE, BlockAppearanceCodec.classifyTint(0xFF20_8030), "i362: lily pad constant");
        checkEq(BlockAppearanceCodec.TINT_GRASS,
            BlockAppearanceCodec.classifyTintConfirmed(BlockAppearanceCodec.SENTINEL_GRASS, BlockAppearanceCodec.SENTINEL_GRASS_ALT),
            "i362: confirmed grass");
        checkEq(BlockAppearanceCodec.TINT_NONE,
            BlockAppearanceCodec.classifyTintConfirmed(BlockAppearanceCodec.SENTINEL_GRASS, BlockAppearanceCodec.SENTINEL_GRASS),
            "i362: colliding constant rejected by alt probe");

        // 4. FaceAccumulator separates grass-side dirt base + 25% overlay.
        BlockAppearanceCodec.FaceAccumulator fa = new BlockAppearanceCodec.FaceAccumulator();
        fa.addBase(1.0, BlockAppearanceCodec.srgbToLinear(0x86), BlockAppearanceCodec.srgbToLinear(0x60), BlockAppearanceCodec.srgbToLinear(0x43), 1.0);
        fa.addTinted(BlockAppearanceCodec.TINT_GRASS, 1.0, 1.0, 1.0, 1.0, 0.25);
        checkEq(0x8660_43FF, fa.baseRgba(), "i362: face base dirt");
        checkEq(BlockAppearanceCodec.TINT_GRASS, fa.dominantTintKind(), "i362: face tint kind grass");
        checkEq(0xFFFF_FF40, fa.tintRgba(BlockAppearanceCodec.TINT_GRASS), "i362: face overlay 25% alpha");
        check(Math.abs(fa.effectiveAlpha() - 1.0) < 1e-9, "i362: effective alpha 1.0");

        // 5. MBA1 (64 B records + sorted mod_map) and MBT1 (24 B records) round-trip + header checks.
        BlockAppearanceCodec.StateAppearance s0 = new BlockAppearanceCodec.StateAppearance();
        BlockAppearanceCodec.StateAppearance s1 = new BlockAppearanceCodec.StateAppearance();
        for (int f = 0; f < 6; f++) {
            s1.faceRgba[f] = 0x1020_30FF + (f << 24);
            s1.faceTintRgba[f] = (f == 1) ? 0x9494_94FF : 0;
            s1.faceTintKind[f] = (byte) ((f == 1) ? BlockAppearanceCodec.TINT_GRASS : BlockAppearanceCodec.TINT_NONE);
        }
        s1.renderKind = BlockAppearanceCodec.RENDER_SOLID;
        s1.shapeKind = BlockAppearanceCodec.SHAPE_SLAB_TOP;
        s1.lightEmission = 14;
        s1.lightBlock = 7;
        s1.opacity = 255;
        s1.yMin16 = 8;
        s1.yMax16 = 16;
        s1.flags = BlockAppearanceCodec.FLAG_MASK | 0xE000; // upper reserved bits masked off
        Map<Integer, Integer> modMap = new java.util.HashMap<>();
        modMap.put(9, 1);
        modMap.put(2, 0);
        modMap.put(-1, 0); // filtered
        modMap.put(5, 99); // filtered (OOB)
        modMap.put(HostCoreRuntime.MOD_BLOCK_STATE_BIT, 0); // filtered (bit 30)
        check(BlockAppearanceCodec.encodeMba1(0L, List.of(s0, s1), modMap) == null, "i362: epoch 0 rejected");
        byte[] mba1 = BlockAppearanceCodec.encodeMba1(7L, List.of(s0, s1), modMap);
        check(mba1 != null && BlockAppearanceCodec.hasValidMba1Header(mba1), "i362: MBA1 valid");
        checkEq(32 + 2 * 64 + 2 * 8, mba1.length, "i362: exact MBA1 size");
        checkEq(0x3141_424D, Xxh64.le32(mba1, 0), "i362: MBA1 magic");
        checkEq(7L, Xxh64.le64(mba1, 24), "i362: MBA1 epoch");
        BlockAppearanceCodec.StateAppearance d1 = BlockAppearanceCodec.decodeAppearance(mba1, 32 + 64);
        checkEq(s1.faceRgba[5], d1.faceRgba[5], "i362: faceRgba[E]");
        checkEq(0x9494_94FF, d1.faceTintRgba[1], "i362: faceTintRgba[U]");
        checkEq(BlockAppearanceCodec.TINT_GRASS, d1.faceTintKind[1] & 0xFF, "i362: faceTintKind[U]");
        checkEq(BlockAppearanceCodec.SHAPE_SLAB_TOP, d1.shapeKind, "i362: shapeKind");
        checkEq(14, d1.lightEmission, "i362: lightEmission");
        checkEq(7, d1.lightBlock, "i362: lightBlock");
        checkEq(8, d1.yMin16, "i362: yMin16");
        checkEq(16, d1.yMax16, "i362: yMax16");
        checkEq(BlockAppearanceCodec.FLAG_MASK, d1.flags, "i362: flags masked");
        checkEq(2, Xxh64.le32(mba1, 32 + 128), "i362: mod_map sorted [0].def");
        checkEq(9, Xxh64.le32(mba1, 32 + 136), "i362: mod_map sorted [1].def");
        checkEq(1, Xxh64.le32(mba1, 32 + 140), "i362: mod_map sorted [1].sid");

        byte[] mbt1 = BlockAppearanceCodec.encodeMbt1(8L, List.of(
            new BlockAppearanceCodec.BiomeTintEntry(5, 0xFF6A_7039, 0xFF4C_763C, 0x006A_7039, 0x007B_5334, 0x0061_7B64),
            new BlockAppearanceCodec.BiomeTintEntry(0, 0x0091_BD59, 0x0091_BD59, 0x0077_AB2F, 0x00A3_7546, 0x003F_76E4),
            new BlockAppearanceCodec.BiomeTintEntry(5, 0xFF6A_7039, 0xFF4C_763C, 0x0011_2233, 0x007B_5334, 0x0061_7B64)
        ));
        check(mbt1 != null && BlockAppearanceCodec.hasValidMbt1Header(mbt1), "i362: MBT1 valid");
        checkEq(32 + 2 * 24, mbt1.length, "i362: exact MBT1 size (deduped)");
        checkEq(0x3154_424D, Xxh64.le32(mbt1, 0), "i362: MBT1 magic");
        BlockAppearanceCodec.BiomeTintEntry bt0 = BlockAppearanceCodec.decodeBiomeTint(mbt1, 32);
        BlockAppearanceCodec.BiomeTintEntry bt1 = BlockAppearanceCodec.decodeBiomeTint(mbt1, 56);
        checkEq(0, bt0.biomeId(), "i362: MBT1 sorted [0]");
        checkEq(5, bt1.biomeId(), "i362: MBT1 sorted [1]");
        checkEq(0x006A_7039, bt1.grassRgb(), "i362: MBT1 alpha stripped");
        checkEq(0x004C_763C, bt1.grassAltRgb(), "i362: MBT1 swamp alt");
        checkEq(0x0011_2233, bt1.foliageRgb(), "i362: MBT1 dedup keeps last");
        check(!BlockAppearanceCodec.hasValidMba1Header(Arrays.copyOf(mba1, mba1.length - 1)), "i362: truncated MBA1");
        check(!BlockAppearanceCodec.hasValidMbt1Header(Arrays.copyOf(mbt1, mbt1.length - 1)), "i362: truncated MBT1");

        // 6. HostCoreRuntime gating: client-only + CAP_WORLD_READ required + shutdown clear.
        for (boolean dedicated : new boolean[] { false, true }) {
            MockBackend b = new MockBackend();
            HostCoreRuntime rt = new HostCoreRuntime(
                b, tmp.resolve(dedicated ? "i362-srv" : "i362-cli"), HostAbi.MC_26_4_1, true, false, dedicated
            );
            try {
                check(rt.init(1L), "i362: init dedicated=" + dedicated);
                check(!rt.isBlockAppearanceActive(), "i362: inactive without CAP_WORLD_READ");
                check(!rt.publishBlockAppearanceRegion(mba1), "i362: MBA1 blocked without CAP_WORLD_READ");
                check(!rt.publishBiomeTintsRegion(mbt1), "i362: MBT1 blocked without CAP_WORLD_READ");

                rt.hostFrame().putInt(HostCoreRuntime.HF_ACTIVE_CAPS_MASK, (int) HostAbi.CAP_WORLD_READ);
                rt.syncHooksMask();
                if (dedicated) {
                    check(!rt.isBlockAppearanceActive(), "i362: inactive on dedicated server");
                    check(!rt.publishBlockAppearanceRegion(mba1), "i362: MBA1 blocked on dedicated server");
                    check(!rt.publishBiomeTintsRegion(mbt1), "i362: MBT1 blocked on dedicated server");
                    check(!rt.hasBlockAppearanceRegion() && !rt.hasBiomeTintsRegion(), "i362: no regions on server");
                } else {
                    check(rt.isBlockAppearanceActive(), "i362: active on client with CAP_WORLD_READ");
                    check(!rt.publishBlockAppearanceRegion(new byte[16]), "i362: bad MBA1 rejected");
                    check(!rt.publishBiomeTintsRegion(new byte[16]), "i362: bad MBT1 rejected");
                    check(rt.publishBlockAppearanceRegion(mba1), "i362: publish MBA1");
                    check(rt.publishBiomeTintsRegion(mbt1), "i362: publish MBT1");
                    OffHeapRegion ar = rt.blockAppearanceRegionForTest();
                    OffHeapRegion tr = rt.biomeTintsRegionForTest();
                    check(ar != null && tr != null, "i362: regions retained");
                    checkEq(Long.toUnsignedString(ar.address()) + ":" + mba1.length,
                        b.configs.get(HostCoreRuntime.CFG_BLOCK_APPEARANCE_REGION), "i362: MBA1 descriptor");
                    checkEq(Long.toUnsignedString(tr.address()) + ":" + mbt1.length,
                        b.configs.get(HostCoreRuntime.CFG_BIOME_TINTS_REGION), "i362: MBT1 descriptor");
                    // Republish and explicit clear of biome tints keeps MBA1.
                    byte[] mba2 = BlockAppearanceCodec.encodeMba1(9L, List.of(s0, s1), modMap);
                    check(rt.publishBlockAppearanceRegion(mba2), "i362: republish MBA1");
                    rt.clearBiomeTintsRegion();
                    check(!rt.hasBiomeTintsRegion() && rt.hasBlockAppearanceRegion(), "i362: clear MBT1 keeps MBA1");
                    checkEq("", b.configs.get(HostCoreRuntime.CFG_BIOME_TINTS_REGION), "i362: MBT1 cleared");
                }
            } finally {
                rt.shutdown();
            }
            if (!dedicated) {
                checkEq("", b.configs.get(HostCoreRuntime.CFG_BLOCK_APPEARANCE_REGION), "i362: MBA1 cleared on shutdown");
                check(!rt.hasBlockAppearanceRegion() && !rt.hasBiomeTintsRegion(), "i362: released on shutdown");
            }
        }
        checkEq(0x743CD49B553E7CC0L, HostAbi.ABI_SCHEMA_HASH, "i362: ABI_SCHEMA_HASH preserved");
    }
    private static void testIssue368WorldIdentityCodecPersistenceAndSpoofBlock(Path tmp) throws Exception {
        // 1. ABI invariant, MWM1 ops 8..10, and dimensionId collision guard.
        checkEq(0x743CD49B553E7CC0L, HostAbi.ABI_SCHEMA_HASH, "i368: ABI_SCHEMA_HASH preserved");
        checkEq(8, WorldMetaCodec.OP_WORLD_IDENTITY_SET, "i368: OP_WORLD_IDENTITY_SET == 8");
        checkEq(9, WorldMetaCodec.OP_DIM_NAME_SET, "i368: OP_DIM_NAME_SET == 9");
        checkEq(10, WorldMetaCodec.OP_DIM_NAME_CLEAR, "i368: OP_DIM_NAME_CLEAR == 10");
        checkEq(56, WorldMetaCodec.WORLD_IDENTITY_WIRE_BYTES, "i368: WorldIdentity wire 56 B");
        checkEq(64, WorldMetaCodec.WORLD_IDENTITY_SET_BYTES, "i368: OP_WORLD_IDENTITY_SET 64 B");
        checkEq(4136, WorldMetaCodec.MAX_RECORD_BYTES, "i368: MAX_RECORD_BYTES unchanged");
        check(McntDefs.DEFAULT_CHANNELS.contains(WorldIdentity.CHANNEL), "i368: marrow:world_id in DEFAULT_CHANNELS");
        checkEq(24, VersionPolicy.HANDSHAKE_BYTES, "i368: MHS1 remains strictly 24 B");

        checkEq(0, WorldIdentity.dimensionIdForKey("minecraft:overworld"), "i368: overworld == 0");
        checkEq(-1, WorldIdentity.dimensionIdForKey("minecraft:the_nether"), "i368: nether == -1");
        checkEq(1, WorldIdentity.dimensionIdForKey("minecraft:the_end"), "i368: end == 1");
        checkEq(-1 ^ 0x4000_0000, WorldIdentity.guardCustomDimensionId(-1), "i368: guard -1");
        checkEq(0x4000_0000, WorldIdentity.guardCustomDimensionId(0), "i368: guard 0");
        checkEq(0x4000_0001, WorldIdentity.guardCustomDimensionId(1), "i368: guard 1");
        checkEq(42, WorldIdentity.guardCustomDimensionId(42), "i368: guard passthrough");
        // "polygenelubricants".hashCode() == Integer.MIN_VALUE; verify non-colliding custom IDs stay exact,
        // and verify a real String whose hashCode() == 0 ("ARcZGUv" or computed) gets XOR-guarded.
        String zeroHashStr = findStringWithHash(0);
        checkEq(0, zeroHashStr.hashCode(), "i368: zeroHashStr.hashCode() == 0");
        checkEq(0x4000_0000, WorldIdentity.dimensionIdForKey(zeroHashStr), "i368: custom hash 0 guarded");
        String oneHashStr = findStringWithHash(1);
        checkEq(0x4000_0001, WorldIdentity.dimensionIdForKey(oneHashStr), "i368: custom hash 1 guarded");
        String negOneHashStr = findStringWithHash(-1);
        checkEq(-1 ^ 0x4000_0000, WorldIdentity.dimensionIdForKey(negOneHashStr), "i368: custom hash -1 guarded");
        checkEq("mymod:aether".hashCode(), WorldIdentity.dimensionIdForKey("mymod:aether"), "i368: custom dim hash");

        // 2. MWM1 encodeWorldIdentitySet, encodeDimNameSet, encodeDimNameClear + bounds/validation.
        byte[] sampleId = new byte[16];
        for (int i = 0; i < 16; i++) sampleId[i] = (byte) (0xA0 + i);
        byte[] rec = new byte[600];
        checkEq(0, WorldMetaCodec.encodeWorldIdentitySet(null, 0, sampleId, 1L, 2L, 3L, 4L, 0, 1, 2, 0), "i368: null dst");
        checkEq(0, WorldMetaCodec.encodeWorldIdentitySet(new byte[63], 0, sampleId, 1L, 2L, 3L, 4L, 0, 1, 2, 0), "i368: short dst");
        checkEq(0, WorldMetaCodec.encodeWorldIdentitySet(rec, 0, new byte[15], 1L, 2L, 3L, 4L, 0, 1, 2, 0), "i368: short id");
        checkEq(0, WorldMetaCodec.encodeWorldIdentitySet(rec, 0, sampleId, 1L, 2L, 3L, 4L, 0, 7, 2, 0), "i368: bad source");
        checkEq(0, WorldMetaCodec.encodeWorldIdentitySet(rec, 0, sampleId, 1L, 2L, 3L, 4L, 0, 1, 3, 0), "i368: bad conf");
        checkEq(0, WorldMetaCodec.encodeWorldIdentitySet(rec, 0, sampleId, 1L, 2L, 3L, 4L, 0, 1, 2, 8), "i368: bad flags");
        long dkh = Xxh64.hash("minecraft:the_nether");
        long dth = Xxh64.hash("minecraft:the_nether");
        checkEq(64, WorldMetaCodec.encodeWorldIdentitySet(rec, 4, sampleId, dkh, dth, 11L, 22L, -1,
            WorldIdentity.SOURCE_REMOTE_MARROW, WorldIdentity.CONFIDENCE_AUTHORITATIVE,
            WorldIdentity.FLAG_IS_FLAT | WorldIdentity.FLAG_HARDCORE), "i368: encode 64 B at off 4");
        checkEq(WorldMetaCodec.MWM1_MAGIC, Xxh64.le32(rec, 4), "i368: MWM1 magic");
        checkEq(WorldMetaCodec.OP_WORLD_IDENTITY_SET, Xxh64.le32(rec, 8), "i368: op 8");
        check(Arrays.equals(sampleId, Arrays.copyOfRange(rec, 12, 28)), "i368: world_id bytes");
        checkEq(dkh, Xxh64.le64(rec, 28), "i368: dim_key_hash");
        checkEq(dth, Xxh64.le64(rec, 36), "i368: dim_type_hash");
        checkEq(11L, Xxh64.le64(rec, 44), "i368: world_epoch");
        checkEq(22L, Xxh64.le64(rec, 52), "i368: dim_epoch");
        checkEq(-1, Xxh64.le32(rec, 60), "i368: dim");
        checkEq(WorldIdentity.SOURCE_REMOTE_MARROW, rec[64] & 0xFF, "i368: source");
        checkEq(WorldIdentity.CONFIDENCE_AUTHORITATIVE, rec[65] & 0xFF, "i368: confidence");
        checkEq(WorldIdentity.FLAG_IS_FLAT | WorldIdentity.FLAG_HARDCORE,
            (rec[66] & 0xFF) | ((rec[67] & 0xFF) << 8), "i368: flags");

        checkEq(0, WorldMetaCodec.encodeDimNameSet(rec, 0, 0, ""), "i368: empty dim name rejected");
        checkEq(0, WorldMetaCodec.encodeDimNameSet(rec, 0, 0, "bad\nname"), "i368: ctrl dim name rejected");
        checkEq(0, WorldMetaCodec.encodeDimNameSet(rec, 0, 0, "a".repeat(513)), "i368: >512 dim name rejected");
        int dnLen = WorldMetaCodec.encodeDimNameSet(rec, 0, -1, "minecraft:the_nether");
        checkEq(16 + "minecraft:the_nether".length(), dnLen, "i368: dim name len");
        checkEq(WorldMetaCodec.OP_DIM_NAME_SET, Xxh64.le32(rec, 4), "i368: op 9");
        checkEq(-1, Xxh64.le32(rec, 8), "i368: dim name dim");
        checkEq("minecraft:the_nether".length(), Xxh64.le32(rec, 12), "i368: dim name u32 len");
        checkEq(8, WorldMetaCodec.encodeDimNameClear(rec, 0), "i368: dim name clear len");
        checkEq(WorldMetaCodec.OP_DIM_NAME_CLEAR, Xxh64.le32(rec, 4), "i368: op 10");

        // 3. MWI1 encode/decode and strict validation.
        java.util.UUID u1 = java.util.UUID.fromString("12345678-9abc-4def-8123-456789abcdef");
        java.util.UUID u2 = java.util.UUID.fromString("fedcba98-7654-4321-8fed-cba987654321");
        check(WorldIdentity.encodeMwi1(null, 0) == null, "i368: MWI1 null rejected");
        check(WorldIdentity.encodeMwi1(new java.util.UUID(0L, 0L), 0) == null, "i368: MWI1 nil rejected");
        check(WorldIdentity.encodeMwi1(u1, 1) == null, "i368: MWI1 nonzero flags rejected");
        byte[] mwi = WorldIdentity.encodeMwi1(u1, 0);
        checkEq(24, mwi.length, "i368: MWI1 24 B");
        checkEq(0x3149_574D, Xxh64.le32(mwi, 0), "i368: MWI1 magic");
        WorldIdentity.Mwi1Frame dec = WorldIdentity.decodeMwi1(mwi);
        check(dec != null && dec.version() == 1 && dec.flags() == 0 && u1.equals(dec.uuid()), "i368: MWI1 roundtrip");
        check(WorldIdentity.decodeMwi1(Arrays.copyOf(mwi, 23)) == null, "i368: MWI1 short rejected");
        check(WorldIdentity.decodeMwi1(Arrays.copyOf(mwi, 25)) == null, "i368: MWI1 long rejected");
        byte[] badVer = mwi.clone(); badVer[4] = 2;
        check(WorldIdentity.decodeMwi1(badVer) == null, "i368: MWI1 bad ver rejected");
        byte[] badFlags = mwi.clone(); badFlags[6] = 1;
        check(WorldIdentity.decodeMwi1(badFlags) == null, "i368: MWI1 bad flags rejected");
        byte[] badMagic = mwi.clone(); badMagic[0] ^= 1;
        check(WorldIdentity.decodeMwi1(badMagic) == null, "i368: MWI1 bad magic rejected");
        byte[] nilFrame = mwi.clone(); Arrays.fill(nilFrame, 8, 24, (byte) 0);
        check(WorldIdentity.decodeMwi1(nilFrame) == null, "i368: MWI1 nil decode rejected");

        // 4. Domain-separated BLAKE3 derivation (no spoofing, proxy backends distinct, vanilla order-independent).
        String keyA = HostCoreRuntime.remoteServerDirKey("play.alpha.example:25565", "Alpha", false, false);
        String keyB = HostCoreRuntime.remoteServerDirKey("play.beta.example:25565", "Beta", false, false);
        byte[] rawLocal = WorldIdentity.uuidToBytes(u1);
        byte[] remA1 = WorldIdentity.deriveRemoteMarrowId(keyA, u1);
        byte[] remB1 = WorldIdentity.deriveRemoteMarrowId(keyB, u1);
        byte[] remA2 = WorldIdentity.deriveRemoteMarrowId(keyA, u2);
        check(!Arrays.equals(rawLocal, remA1), "i368: remote cannot spoof local UUID");
        check(!Arrays.equals(remA1, remB1), "i368: server B cannot spoof server A with same UUID");
        check(!Arrays.equals(remA1, remA2), "i368: proxy backend / reset behind same address differs");
        check(Arrays.equals(remA1, WorldIdentity.deriveRemoteMarrowId(keyA, u1)), "i368: remote derivation deterministic");

        byte[] van1 = WorldIdentity.deriveRemoteVanillaId(
            keyA, List.of("minecraft:the_end", "minecraft:overworld", "minecraft:the_nether"), false, false, 63);
        byte[] van1Reordered = WorldIdentity.deriveRemoteVanillaId(
            keyA, List.of("minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"), false, false, 63);
        byte[] vanHc = WorldIdentity.deriveRemoteVanillaId(
            keyA, List.of("minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"), true, false, 63);
        byte[] vanFlat = WorldIdentity.deriveRemoteVanillaId(
            keyA, List.of("minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"), false, true, 63);
        byte[] vanSea = WorldIdentity.deriveRemoteVanillaId(
            keyA, List.of("minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"), false, false, -60);
        byte[] vanB = WorldIdentity.deriveRemoteVanillaId(
            keyB, List.of("minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"), false, false, 63);
        check(Arrays.equals(van1, van1Reordered), "i368: vanilla derivation sorts levels");
        check(!Arrays.equals(van1, vanHc), "i368: vanilla differs on hardcore");
        check(!Arrays.equals(van1, vanFlat), "i368: vanilla differs on isFlat");
        check(!Arrays.equals(van1, vanSea), "i368: vanilla differs on seaLevel");
        check(!Arrays.equals(van1, vanB), "i368: vanilla differs on server key");
        check(!Arrays.equals(van1, remA1), "i368: vanilla vs marrow domain separated");

        // 5. Local .marrow/world_id persistence: trailing '.', copy vs rename, path traversal, non-regular file.
        Path saves = tmp.resolve("i368-saves");
        Path orig = saves.resolve("Alpha");
        Files.createDirectories(orig);
        // Simulate Minecraft's LevelResource.ROOT returning "<dir>/.".
        java.util.UUID origId = WorldIdentity.loadOrCreateLocalId(orig.resolve("."), null);
        checkEq(4, origId.version(), "i368: minted UUIDv4");
        check(origId.equals(WorldIdentity.loadOrCreateLocalId(orig, null)), "i368: reopen keeps UUID");
        String persisted = Files.readString(orig.resolve(".marrow").resolve("world_id"), StandardCharsets.UTF_8);
        check(persisted.contains("last_folder=Alpha\n"), "i368: last_folder normalized without dot");

        // Copy Alpha -> AlphaCopy while Alpha still exists with same UUID => mints fresh UUID!
        Path copy = saves.resolve("AlphaCopy");
        Files.createDirectories(copy.resolve(".marrow"));
        Files.copy(orig.resolve(".marrow").resolve("world_id"), copy.resolve(".marrow").resolve("world_id"));
        java.util.UUID copyId = WorldIdentity.loadOrCreateLocalId(copy, null);
        check(!copyId.equals(origId), "i368: copied world mints new UUID");
        check(origId.equals(WorldIdentity.loadOrCreateLocalId(orig, null)), "i368: original keeps UUID after copy");
        check(copyId.equals(WorldIdentity.loadOrCreateLocalId(copy, null)), "i368: copy keeps its new UUID on reopen");

        // Rename Alpha -> AlphaRenamed (sibling Alpha gone) => keeps UUID and updates last_folder!
        Path renamed = saves.resolve("AlphaRenamed");
        Files.move(orig, renamed);
        java.util.UUID renamedId = WorldIdentity.loadOrCreateLocalId(renamed, null);
        check(renamedId.equals(origId), "i368: renamed world keeps UUID");
        String renamedText = Files.readString(renamed.resolve(".marrow").resolve("world_id"), StandardCharsets.UTF_8);
        check(renamedText.contains("last_folder=AlphaRenamed\n"), "i368: rename updates last_folder");

        // Copy into a folder whose last_folder tries path traversal ("../AlphaRenamed") => ignored, not traversed.
        Path trav = saves.resolve("Trav");
        Files.createDirectories(trav.resolve(".marrow"));
        Files.writeString(trav.resolve(".marrow").resolve("world_id"),
            "version=1\nuuid=" + origId + "\nlast_folder=../AlphaRenamed\n", StandardCharsets.UTF_8);
        check(origId.equals(WorldIdentity.loadOrCreateLocalId(trav, null)), "i368: traversal last_folder ignored");
        check(!WorldIdentity.isSafeSingleFolderName(".."), "i368: .. rejected");
        check(!WorldIdentity.isSafeSingleFolderName("a/b"), "i368: slash rejected");
        check(!WorldIdentity.isSafeSingleFolderName("a\\b"), "i368: backslash rejected");
        check(!WorldIdentity.isSafeSingleFolderName("C:foo"), "i368: colon rejected");

        // Non-regular world_id (directory) is refused without crashing or deleting it.
        Path dirTrap = saves.resolve("DirTrap");
        Files.createDirectories(dirTrap.resolve(".marrow").resolve("world_id"));
        java.util.UUID trapId = WorldIdentity.loadOrCreateLocalId(dirTrap, null);
        check(trapId != null && Files.isDirectory(dirTrap.resolve(".marrow").resolve("world_id")),
            "i368: non-regular world_id left untouched");

        // 6. Tracker lifecycle: HANDSHAKE_PENDING 40-tick timeout, MWI1 upgrade, respawn, singleplayer, monotonic epochs.
        WorldIdentity.Tracker tr = new WorldIdentity.Tracker();
        check(!tr.snapshot().isConnected(), "i368: initially disconnected");
        Object lis1 = new Object();
        Object lvl1 = new Object();
        Object lvl2 = new Object();
        WorldIdentity.Snapshot s1 = tr.onRemoteClientLogin(
            lis1, lvl1, keyA, false, false,
            "minecraft:overworld", "minecraft:overworld",
            List.of("minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"),
            false, false, 63);
        checkEq(WorldIdentity.SOURCE_REMOTE_VANILLA, s1.source(), "i368: remote vanilla before MWI1");
        checkEq(WorldIdentity.CONFIDENCE_HEURISTIC, s1.confidence(), "i368: heuristic before MWI1");
        checkEq(WorldIdentity.FLAG_HANDSHAKE_PENDING, s1.flags(), "i368: HANDSHAKE_PENDING set");
        checkEq(1L, s1.worldEpoch(), "i368: world_epoch 1");
        checkEq(1L, s1.dimEpoch(), "i368: dim_epoch 1");
        for (int t = 1; t < WorldIdentity.HANDSHAKE_TIMEOUT_TICKS; t++) {
            check(!tr.tickClientHandshake(), "i368: still pending at tick " + t);
            check((tr.snapshot().flags() & WorldIdentity.FLAG_HANDSHAKE_PENDING) != 0, "i368: flag set at tick " + t);
        }
        check(tr.tickClientHandshake(), "i368: expires at tick 40");
        WorldIdentity.Snapshot s1Timeout = tr.snapshot();
        checkEq(0, s1Timeout.flags() & WorldIdentity.FLAG_HANDSHAKE_PENDING, "i368: flag cleared at tick 40");
        checkEq(WorldIdentity.CONFIDENCE_HEURISTIC, s1Timeout.confidence(), "i368: still heuristic after timeout");
        checkEq(1L, s1Timeout.worldEpoch(), "i368: timeout does not bump world_epoch");
        check(!tr.tickClientHandshake(), "i368: tick 41 is no-op");

        // Same-dim same-level respawn does not bump dim_epoch; cross-dim / new ClientLevel does.
        check(!tr.onClientRespawn(lvl1, "minecraft:overworld", "minecraft:overworld", false), "i368: same-level respawn noop");
        check(tr.onClientRespawn(lvl2, "minecraft:the_nether", "minecraft:the_nether", false), "i368: cross-dim respawn");
        checkEq(-1, tr.snapshot().dim(), "i368: respawn dim -1");
        checkEq(2L, tr.snapshot().dimEpoch(), "i368: dim_epoch bumped to 2");
        checkEq(1L, tr.snapshot().worldEpoch(), "i368: world_epoch unchanged on respawn");

        // LAN login + MWI1 upgrade (before timeout) + duplicate ignore + proxy backend swap.
        Object lis2 = new Object();
        WorldIdentity.Snapshot s2 = tr.onRemoteClientLogin(
            lis2, new Object(), keyA, true, false,
            "minecraft:overworld", "minecraft:overworld",
            List.of("minecraft:overworld"), true, true, 0);
        checkEq(WorldIdentity.SOURCE_LAN_VANILLA, s2.source(), "i368: LAN vanilla");
        checkEq(2L, s2.worldEpoch(), "i368: world_epoch 2");
        checkEq(WorldIdentity.FLAG_HANDSHAKE_PENDING | WorldIdentity.FLAG_IS_FLAT | WorldIdentity.FLAG_HARDCORE,
            s2.flags(), "i368: LAN flags");
        check(!tr.onClientMwi1(lis2, badVer), "i368: malformed MWI1 ignored");
        check(tr.onClientMwi1(lis2, WorldIdentity.encodeMwi1(u1, 0)), "i368: MWI1 upgrades");
        WorldIdentity.Snapshot s2Up = tr.snapshot();
        checkEq(WorldIdentity.SOURCE_LAN_MARROW, s2Up.source(), "i368: upgraded to LAN_MARROW");
        checkEq(WorldIdentity.CONFIDENCE_AUTHORITATIVE, s2Up.confidence(), "i368: upgraded to AUTHORITATIVE");
        checkEq(WorldIdentity.FLAG_IS_FLAT | WorldIdentity.FLAG_HARDCORE, s2Up.flags(), "i368: pending cleared, other flags kept");
        checkEq(3L, s2Up.worldEpoch(), "i368: MWI1 bumped world_epoch to 3");
        check(Arrays.equals(remA1, s2Up.worldId()), "i368: MWI1 domain-separated ID");
        check(!tr.onClientMwi1(lis2, WorldIdentity.encodeMwi1(u1, 0)), "i368: duplicate MWI1 ignored");
        checkEq(3L, tr.snapshot().worldEpoch(), "i368: duplicate does not bump epoch");
        check(tr.onClientMwi1(lis2, WorldIdentity.encodeMwi1(u2, 0)), "i368: proxy swap MWI1 applied");
        checkEq(4L, tr.snapshot().worldEpoch(), "i368: proxy swap bumped world_epoch to 4");
        check(Arrays.equals(remA2, tr.snapshot().worldId()), "i368: proxy swap new ID");

        // Early MWI1 arriving before handleLogin for a new listener is buffered and applied on login.
        Object lis3 = new Object();
        check(!tr.onClientMwi1(lis3, WorldIdentity.encodeMwi1(u1, 0)), "i368: early MWI1 buffered");
        WorldIdentity.Snapshot s3 = tr.onRemoteClientLogin(
            lis3, new Object(), keyB, false, false,
            "minecraft:overworld", "minecraft:overworld", List.of("minecraft:overworld"), false, false, 63);
        checkEq(WorldIdentity.SOURCE_REMOTE_MARROW, s3.source(), "i368: buffered MWI1 -> REMOTE_MARROW");
        checkEq(WorldIdentity.CONFIDENCE_AUTHORITATIVE, s3.confidence(), "i368: buffered MWI1 -> AUTHORITATIVE");
        checkEq(0, s3.flags(), "i368: buffered MWI1 has no pending flag");
        check(Arrays.equals(remB1, s3.worldId()), "i368: buffered MWI1 uses keyB");

        // Local server + integrated client login does not double-bump world_epoch, and ignores MWI1.
        tr.clear();
        check(!tr.snapshot().isConnected(), "i368: cleared");
        WorldIdentity.Snapshot sl = tr.onLocalServerLoad(
            u1, "minecraft:overworld", "minecraft:overworld",
            List.of("minecraft:overworld", "minecraft:the_nether"), false, false);
        checkEq(WorldIdentity.SOURCE_LOCAL, sl.source(), "i368: local source");
        check(sl.worldEpoch() > s3.worldEpoch(), "i368: epoch monotonic across disconnect");
        WorldIdentity.Snapshot slc = tr.onLocalClientLogin(
            new Object(), new Object(), null, "minecraft:the_nether", "minecraft:the_nether",
            List.of("minecraft:overworld", "minecraft:the_nether"), false, false);
        checkEq(sl.worldEpoch(), slc.worldEpoch(), "i368: integrated login keeps world_epoch");
        checkEq(sl.dimEpoch() + 1L, slc.dimEpoch(), "i368: integrated login in nether bumps dim_epoch");
        check(!tr.onClientMwi1(new Object(), WorldIdentity.encodeMwi1(u2, 0)), "i368: local ignores MWI1");

        // 7. HostCoreRuntime: publishWorldIdentityRecord (works without CAP_WORLD_READ, rejects other ops),
        //    auto-republish after clearWorldMetaMirror, and marrow:world_id spoof blocking.
        MockBackend b = new MockBackend();
        HostCoreRuntime rt = new HostCoreRuntime(b, tmp.resolve("i368-rt"), HostAbi.MC_26_4_1, true, false, false);
        try {
            rt.init(1L);
            // Spoof prevention on reserved channel marrow:world_id.
            check(!rt.registerNetChannel(WorldIdentity.CHANNEL), "i368: registerNetChannel blocks marrow:world_id");
            check(!rt.isNetChannelAllowed(WorldIdentity.CHANNEL), "i368: isNetChannelAllowed blocks marrow:world_id");
            check(!rt.sendNetS2c(0L, WorldIdentity.CHANNEL, mwi), "i368: sendNetS2c blocks marrow:world_id");
            check(!rt.decodeAndEnqueueRemotePayload(true, 0L, WorldIdentity.CHANNEL, mwi),
                "i368: direct S2C marrow:world_id blocked from PacketArena");
            check(!rt.decodeAndEnqueueRemotePayload(false, 1L, WorldIdentity.CHANNEL, mwi),
                "i368: direct C2S marrow:world_id blocked from PacketArena");
            byte[] rawSpoof = HostCoreRuntime.encodeMarrowRawFrame(WorldIdentity.CHANNEL_HASH, 0, mwi);
            check(!rt.decodeAndEnqueueRemotePayload(true, 0L, HostCoreRuntime.CHANNEL_MARROW_RAW, rawSpoof),
                "i368: marrow:raw spoofed S2C marrow:world_id hash blocked");
            check(!rt.decodeAndEnqueueRemotePayload(false, 1L, HostCoreRuntime.CHANNEL_MARROW_RAW, rawSpoof),
                "i368: marrow:raw spoofed C2S marrow:world_id hash blocked");
            checkEq(HostCoreRuntime.CHANNEL_MARROW_RAW,
                HostCoreRuntime.resolvePacketChannelName(WorldIdentity.CHANNEL_HASH),
                "i368: resolvePacketChannelName never maps to marrow:world_id");

            // publishWorldIdentityRecord rejects non-identity MWM1 ops (e.g. OP_WORLD_INFO_SET).
            byte[] wiRec = new byte[WorldMetaCodec.WORLD_INFO_SET_BYTES];
            WorldMetaCodec.encodeWorldInfoSet(wiRec, 0, 0, 1L, 2L, 0f, 0f, 1, false, -64, 384);
            check(!rt.publishWorldIdentityRecord(wiRec, 0, wiRec.length), "i368: rejects OP_WORLD_INFO_SET");
            checkEq(0L, rt.worldMetaRingAddress(), "i368: rejected push does not allocate ring");

            // Publishes even with activeCapsMask == 0 so runtime keeps world_identity internally (for Cache).
            check(tr.flush(rt), "i368: tracker flushes without CAP_WORLD_READ");
            check(!tr.isDirty(), "i368: tracker clean after flush");
            DualSpscRing ring = DualSpscRing.attach(rt.worldMetaRing());
            byte[] pop = new byte[128];
            checkEq(8, ring.tryPop(pop), "i368: pop OP_DIM_NAME_CLEAR");
            checkEq(WorldMetaCodec.OP_DIM_NAME_CLEAR, Xxh64.le32(pop, 4), "i368: op 10 popped");
            check(ring.tryPop(pop) > 16 && Xxh64.le32(pop, 4) == WorldMetaCodec.OP_DIM_NAME_SET
                && Xxh64.le32(pop, 8) == -1, "i368: sorted dim -1 first");
            check(ring.tryPop(pop) > 16 && Xxh64.le32(pop, 4) == WorldMetaCodec.OP_DIM_NAME_SET
                && Xxh64.le32(pop, 8) == 0, "i368: sorted dim 0 second");
            checkEq(64, ring.tryPop(pop), "i368: pop OP_WORLD_IDENTITY_SET");
            checkEq(WorldMetaCodec.OP_WORLD_IDENTITY_SET, Xxh64.le32(pop, 4), "i368: op 8 popped");
            check(ring.tryPop(pop) < 0, "i368: ring drained");

            // clearWorldMetaMirror advances worldMetaClearSeq -> next flush auto-republishes.
            long seq0 = rt.worldMetaClearSeq();
            rt.clearWorldMetaMirror();
            check(rt.worldMetaClearSeq() == seq0 + 1L, "i368: clearSeq incremented");
            checkEq(8, ring.tryPop(pop), "i368: pop OP_CLEAR_ALL");
            check(tr.flush(rt), "i368: auto-republish after clear");
            checkEq(8, ring.tryPop(pop), "i368: republished OP_DIM_NAME_CLEAR");
            while (ring.tryPop(pop) >= 0) {
                // drain remaining republished records
            }

            // clearAndPublish pushes OP_DIM_NAME_CLEAR + zeroed OP_WORLD_IDENTITY_SET.
            tr.clearAndPublish(rt);
            checkEq(8, ring.tryPop(pop), "i368: clearAndPublish dim clear");
            checkEq(WorldMetaCodec.OP_DIM_NAME_CLEAR, Xxh64.le32(pop, 4), "i368: clear op 10");
            checkEq(64, ring.tryPop(pop), "i368: clearAndPublish zero id");
            checkEq(WorldIdentity.SOURCE_NONE, pop[60] & 0xFF, "i368: cleared source NONE");
            check(WorldIdentity.isAllZero(Arrays.copyOfRange(pop, 8, 24)), "i368: cleared world_id zero");
        } finally {
            rt.shutdown();
        }
    }

    /** Constructs a 7-char ASCII String whose {@link String#hashCode()} equals {@code target} (31^7 > 2^32). */
    private static String findStringWithHash(int target) {
        long base = 0L;
        for (int i = 0; i < 7; i++) base = (base * 31L + '0') & 0xFFFF_FFFFL;
        long rem = (Integer.toUnsignedLong(target) - base) & 0xFFFF_FFFFL;
        char[] chars = new char[7];
        for (int i = 6; i >= 0; i--) {
            chars[i] = (char) ('0' + (int) (rem % 31L));
            rem /= 31L;
        }
        String s = new String(chars);
        if (s.hashCode() != target) {
            throw new AssertionError("findStringWithHash failed for " + target + ": got " + s.hashCode());
        }
        return s;
    }

    private static void testIssue360AtmosphereMrs2AndSeamMask(Path tmp) throws Exception {
        checkEq(0x743CD49B553E7CC0L, HostAbi.ABI_SCHEMA_HASH, "i360: ABI_SCHEMA_HASH preserved");
        checkEq(0x3253_524D, LodBridgeCodec.MRS2_MAGIC, "i360: MRS2 magic");
        check(LodBridgeCodec.MRS2_MAGIC != 0x3153_524D, "i360: MRS2 != MRS1 redstone");
        checkEq(64, LodBridgeCodec.MRS2_HEADER_BYTES, "i360: MRS2 hdr 64 B");
        checkEq(131_072, LodBridgeCodec.MRS2_DATA_BYTES, "i360: MRS2 data 128 KiB");
        checkEq(131_136, LodBridgeCodec.MRS2_TOTAL_BYTES, "i360: MRS2 total 131136 B");
        checkEq(131_072, LodBridgeCodec.SEAM_TEX_BYTES, "i360: seam tex 128 KiB");
        checkEq(108, LodBridgeCodec.MGM1_ATMOSPHERE_INFO_BYTES, "i360: MGM1 op 2 108 B");
        checkEq(36, LodBridgeCodec.MGM1_RENDERED_SECTIONS_EPOCH_BYTES, "i360: MGM1 op 3 36 B");
        checkEq(22, LodBridgeCodec.MRHI_RES_FAR_PLANE, "i360: subop 22");
        checkEq(23, LodBridgeCodec.MRHI_RES_FOG_OVERRIDE, "i360: subop 23");
        checkEq(24, LodBridgeCodec.MRHI_RES_CLOUD_RANGE, "i360: subop 24");

        // 1. Validation & clamping.
        check(LodBridgeCodec.isValidFarPlane(0.0f) && LodBridgeCodec.isValidFarPlane(32768.0f), "i360: far bounds ok");
        check(!LodBridgeCodec.isValidFarPlane(-0.1f) && !LodBridgeCodec.isValidFarPlane(32768.1f), "i360: far oob");
        check(!LodBridgeCodec.isValidFarPlane(Float.NaN) && !LodBridgeCodec.isValidFarPlane(Float.POSITIVE_INFINITY), "i360: far non-finite");
        checkEq(0, LodBridgeCodec.clampCloudRange(0), "i360: cloud 0");
        checkEq(64, LodBridgeCodec.clampCloudRange(64), "i360: cloud 64");
        checkEq(128, LodBridgeCodec.clampCloudRange(129), "i360: cloud 129 -> 128");
        checkEq(128, LodBridgeCodec.clampCloudRange(-1), "i360: unsigned 0xFFFFFFFF -> 128");

        // 2. MGM1 op 2 (108 B) and op 3 (36 B) encoding + MRHI_RES_FOG_OVERRIDE decode.
        byte[] ab = new byte[LodBridgeCodec.MGM1_ATMOSPHERE_INFO_BYTES];
        checkEq(108, LodBridgeCodec.encodeAtmosphereInfo(
            ab, 0,
            0.75f, 0.84f, 1.0f, 1.0f,
            0.47f, 0.65f, 1.0f, 1.25f,
            0.95f, 0.45f, 0.2f, 0.5f,
            16f, 160f, 172f, 192f,
            192f, 2048f, 192.33f, 0.75f,
            768f, 8192f,
            0xCCFF_EEAA, 12, 48,
            LodBridgeCodec.FOG_TYPE_WATER,
            LodBridgeCodec.ATMO_FLAG_IMPROVED_FOG | LodBridgeCodec.ATMO_FLAG_OIT
        ), "i360: encodeAtmosphereInfo");
        checkEq(LodBridgeCodec.MGM1_MAGIC, LodBridgeCodec.getIntLE(ab, 0), "i360: atmo magic");
        checkEq(LodBridgeCodec.MGM1_OP_ATMOSPHERE_INFO, LodBridgeCodec.getIntLE(ab, 4), "i360: atmo op");
        check(Float.intBitsToFloat(LodBridgeCodec.getIntLE(ab, 8 + 80)) == 768f, "i360: vanilla far off 80");
        check(Float.intBitsToFloat(LodBridgeCodec.getIntLE(ab, 8 + 84)) == 8192f, "i360: active far off 84");
        checkEq(0xCCFF_EEAA, LodBridgeCodec.getIntLE(ab, 8 + 88), "i360: cloud argb off 88");
        checkEq(12, LodBridgeCodec.getShortLE(ab, 8 + 92), "i360: rd off 92");
        checkEq(48, LodBridgeCodec.getShortLE(ab, 8 + 94), "i360: cloud range off 94");
        checkEq(LodBridgeCodec.FOG_TYPE_WATER, ab[8 + 96] & 0xFF, "i360: fogType off 96");
        checkEq(3, ab[8 + 97] & 0xFF, "i360: flags off 97");
        checkEq(0, LodBridgeCodec.getShortLE(ab, 8 + 98), "i360: reserved off 98");

        byte[] eb = new byte[LodBridgeCodec.MGM1_RENDERED_SECTIONS_EPOCH_BYTES];
        checkEq(36, LodBridgeCodec.encodeRenderedSectionsEpoch(eb, 0, 77L, -1, 100, -200, -4, 24, 63), "i360: encode epoch");
        LodBridgeCodec.RenderedSectionsMeta em = LodBridgeCodec.decodeRenderedSectionsEpoch(eb, 0, 36);
        check(em != null && em.epoch() == 77L && em.dim() == -1 && em.centerCx() == 100 && em.centerCz() == -200
            && em.minSectionY() == -4 && em.sectionCount() == 24 && em.radius() == 63 && em.written() == 0,
            "i360: decode epoch");
        check(LodBridgeCodec.decodeRenderedSectionsEpoch(eb, 0, 35) == null, "i360: truncated epoch rejected");

        java.nio.ByteBuffer fb = java.nio.ByteBuffer.allocate(56).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        fb.putInt(0, LodBridgeCodec.MRHI_RES_FOG_OVERRIDE);
        fb.putInt(4, 0);
        fb.putInt(8, LodBridgeCodec.FOG_FLAG_RD_RANGE | LodBridgeCodec.FOG_FLAG_INCLUDE_FLUID);
        fb.putFloat(12, 100f);
        fb.putFloat(16, 2000f);
        fb.putFloat(52, 0.5f);
        LodBridgeCodec.FogOverrideSpec fov = LodBridgeCodec.decodeMrhiFogOverride(fb);
        check(fov != null && fov.fluidMask() == LodBridgeCodec.FOG_FLAG_RD_RANGE && fov.rdEnd() == 2000f,
            "i360: decodeMrhiFogOverride expands INCLUDE_FLUID when flags=0");
        fb.putFloat(12, 3000f); // start > end
        check(LodBridgeCodec.decodeMrhiFogOverride(fb) == null, "i360: inverted RD rejected");
        fb.putFloat(12, 100f);
        fb.putFloat(52, 1.5f); // color_blend > 1
        check(LodBridgeCodec.decodeMrhiFogOverride(fb) == null, "i360: color_blend > 1 rejected");

        // 3. 128x256 RGBA8_UNORM 64-bit texel encoding (every single bit 0..63 across all 8 bytes/2 rows + all 256 byte values).
        long[] masks = new long[LodBridgeCodec.MRS2_GRID_SIZE * LodBridgeCodec.MRS2_GRID_SIZE];
        long patA = 0x8040_2010_0804_0201L;
        long patB = 0xFEDC_BA98_7654_3210L;
        long patC = 0xFFFF_FFFF_FFFF_FFFFL;
        masks[0] = patA;
        masks[64 * 128 + 64] = patB;
        masks[127 * 128 + 127] = patC;
        for (int v = 0; v < 256; v++) {
            masks[10 * 128 + (v & 127)] |= ((long) v) << ((v >= 128) ? 32 : 0);
        }
        java.nio.ByteBuffer tex = java.nio.ByteBuffer.allocate(LodBridgeCodec.SEAM_TEX_BYTES);
        LodBridgeCodec.packSeamMaskRgba8(masks, tex);
        checkEq(LodBridgeCodec.SEAM_TEX_BYTES, tex.remaining(), "i360: packed tex 128 KiB");
        for (int bit = 0; bit < 64; bit++) {
            check(LodBridgeCodec.sampleSeamMaskRgba8(tex, 0, 0, bit) == (((patA >>> bit) & 1L) != 0L), "i360: patA bit " + bit);
            check(LodBridgeCodec.sampleSeamMaskRgba8(tex, 64, 64, bit) == (((patB >>> bit) & 1L) != 0L), "i360: patB bit " + bit);
            check(LodBridgeCodec.sampleSeamMaskRgba8(tex, 127, 127, bit), "i360: patC bit " + bit);
            check(!LodBridgeCodec.sampleSeamMaskRgba8(tex, 1, 0, bit), "i360: zero col bit " + bit);
        }
        for (int v = 0; v < 256; v++) {
            int gx = v & 127;
            int baseBit = v >= 128 ? 32 : 0;
            for (int b = 0; b < 8; b++) {
                check(LodBridgeCodec.sampleSeamMaskRgba8(tex, gx, 10, baseBit + b) == (((v >>> b) & 1) != 0),
                    "i360: UNORM exact byte " + v + " bit " + b);
            }
        }

        // 4. MRS2 RetainedRegion in-place seqlock reuse (zero extra allocs) + dedicated-server denial.
        byte[] snap = new byte[LodBridgeCodec.MRS2_TOTAL_BYTES];
        check(LodBridgeCodec.encodeMrs2Snapshot(snap, 0L, 1L, 0, 10, -20, -4, 24, 12, masks), "i360: encode MRS2");
        for (boolean dedicated : new boolean[] { false, true }) {
            MockBackend b = new MockBackend();
            HostCoreRuntime rt = new HostCoreRuntime(
                b, tmp.resolve(dedicated ? "i360-srv" : "i360-cli"), HostAbi.MC_26_4_1, true, false, dedicated
            );
            try {
                rt.init(1L);
                check(rt.renderedSectionsRegionForTest() == null, "i360: MRS2 lazy at init");
                if (dedicated) {
                    check(!rt.publishRenderedSectionsRegion(snap), "i360: dedicated server rejects MRS2");
                    check(rt.renderedSectionsRegionForTest() == null, "i360: dedicated server stays null");
                } else {
                    check(rt.publishRenderedSectionsRegion(snap), "i360: first MRS2 publish");
                    OffHeapRegion r1 = rt.renderedSectionsRegionForTest();
                    check(r1 != null && r1.address() != 0L, "i360: MRS2 allocated");
                    checkEq(2L, r1.loadLongAcquire(LodBridgeCodec.MRS2_OFF_SEQ), "i360: initial even seq=2");
                    checkEq(1L, r1.getLong(16L), "i360: epoch 1");
                    checkEq(patB, r1.getLong(64L + (64L * 128L + 64L) * 8L), "i360: center mask");
                    check(b.configs.get(HostCoreRuntime.CFG_RENDERED_SECTIONS_REGION) != null, "i360: cfg published");

                    // Second publish reuses the exact same OffHeapRegion and advances seqlock 2 -> 4!
                    masks[64 * 128 + 64] = 0x1122_3344_5566_7788L;
                    check(LodBridgeCodec.encodeMrs2Snapshot(snap, 2L, 2L, 0, 11, -20, -4, 24, 12, masks), "i360: encode MRS2 #2");
                    check(rt.publishRenderedSectionsRegion(snap), "i360: second MRS2 publish in-place");
                    OffHeapRegion r2 = rt.renderedSectionsRegionForTest();
                    check(r1 == r2 && r1.address() == r2.address(), "i360: MRS2 reused same region (no leak)");
                    checkEq(4L, r2.loadLongAcquire(LodBridgeCodec.MRS2_OFF_SEQ), "i360: seq=4");
                    checkEq(2L, r2.getLong(16L), "i360: epoch 2");
                    checkEq(11, r2.getInt(28L), "i360: centerCx 11");
                    checkEq(0x1122_3344_5566_7788L, r2.getLong(64L + (64L * 128L + 64L) * 8L), "i360: updated mask");

                    // Clear zeroes epoch/radius in-place and advances seqlock 4 -> 6.
                    rt.clearRenderedSectionsRegion();
                    checkEq(6L, r2.loadLongAcquire(LodBridgeCodec.MRS2_OFF_SEQ), "i360: seq=6 after clear");
                    checkEq(0L, r2.getLong(16L), "i360: epoch 0 after clear");
                    checkEq(LodBridgeCodec.MRS2_MAGIC, r2.getInt(0L), "i360: magic preserved after clear");
                }
            } finally {
                rt.shutdown();
            }
            if (!dedicated) {
                checkEq("", b.configs.get(HostCoreRuntime.CFG_RENDERED_SECTIONS_REGION), "i360: cfg cleared on shutdown");
            }
        }
    }
    private static void testIssue359LodBridgeCodecRingsAndProps(Path tmp) throws Exception {
        checkEq(0x743CD49B553E7CC0L, HostAbi.ABI_SCHEMA_HASH, "i359: ABI_SCHEMA_HASH preserved");
        checkEq(0x3144_4C4D, LodBridgeCodec.MLD1_MAGIC, "i359: MLD1 magic");
        checkEq(0x314D_474D, LodBridgeCodec.MGM1_MAGIC, "i359: MGM1 magic");
        checkEq(80, LodBridgeCodec.DESC_BYTES, "i359: desc 80 B");
        checkEq(96, LodBridgeCodec.UPSERT_HEADER_BYTES, "i359: upsert hdr 96 B");
        checkEq(84, LodBridgeCodec.MEM_INFO_WIRE_BYTES, "i359: mem info 84 B");
        checkEq(100, LodBridgeCodec.MGM1_MEM_INFO_BYTES, "i359: MGM1 mem info 100 B");

        // 1. MLD1 round-trips and validation.
        LodBridgeCodec.RegionDesc d = new LodBridgeCodec.RegionDesc(
            0xDEAD_BEEF_0000_0001L, -1,
            LodBridgeCodec.PASS_TRANSLUCENT, LodBridgeCodec.FMT_QUAD_V16, 7,
            LodBridgeCodec.FLAG_HIDDEN | LodBridgeCodec.FLAG_AUTO_SEAM_MASK | LodBridgeCodec.FLAG_DOUBLE_SIDED,
            29_999_990.5, -64.0, -29_999_980.25,
            2.0f, 0.5f, -1.0f, 0.0f, -2.0f, 256.0f, 384.0f, 256.0f, 64.0f, 4096.0f
        );
        byte[] verts = new byte[64];
        for (int i = 0; i < verts.length; i++) verts[i] = (byte) (i * 3 + 1);
        byte[] buf = new byte[256];
        int upLen = LodBridgeCodec.encodeUpsert(buf, 0, 5, d, verts, 0, verts.length);
        checkEq(160, upLen, "i359: upsert len");
        check(LodBridgeCodec.hasValidMld1Header(buf, 0, upLen), "i359: valid MLD1 header");
        checkEq(LodBridgeCodec.OP_UPSERT, LodBridgeCodec.getIntLE(buf, 4), "i359: op upsert");
        checkEq(5, LodBridgeCodec.getIntLE(buf, 8), "i359: mod slot");
        checkEq(64, LodBridgeCodec.getIntLE(buf, 12), "i359: vert bytes");
        check(d.equals(LodBridgeCodec.decodeDesc(buf, LodBridgeCodec.MLD1_HEADER_BYTES)), "i359: desc round-trip");
        check(LodBridgeCodec.isValidUpsert(d, 64), "i359: valid quad upsert");
        check(LodBridgeCodec.isValidUpsert(d, LodBridgeCodec.MAX_UPSERT_BYTES), "i359: max 16 MiB quad");
        check(!LodBridgeCodec.isValidUpsert(d, 0), "i359: empty rejected");
        check(!LodBridgeCodec.isValidUpsert(d, 48), "i359: 48 B rejected for quad");
        check(!LodBridgeCodec.isValidUpsert(d, LodBridgeCodec.MAX_UPSERT_BYTES + 64), "i359: >16 MiB rejected");

        LodBridgeCodec.RegionDesc dTri = new LodBridgeCodec.RegionDesc(
            0L, 0, 0, LodBridgeCodec.FMT_TRI_V16, 0, 0, 0, 0, 0, 1f, 1f, 0, 0, 0, 1, 1, 1, 0f, 0f);
        check(LodBridgeCodec.isValidUpsert(dTri, 48), "i359: id=0 tri 48 B valid");
        check(!LodBridgeCodec.isValidUpsert(dTri, 64), "i359: tri 64 B rejected");
        LodBridgeCodec.RegionDesc dBad = new LodBridgeCodec.RegionDesc(
            0L, 0, 0, 0, 0, 8, Double.NaN, 0, 0, 1f, 1f, 0, 0, 0, 1, 1, 1, 0f, 0f);
        check(!LodBridgeCodec.isValidUpsert(dBad, 64), "i359: bad flag/NaN rejected");
        checkEq(-1, LodBridgeCodec.encodeUpsert(new byte[159], 0, 0, d, verts, 0, 64), "i359: short dst");

        checkEq(24, LodBridgeCodec.encodeRemove(buf, 0, 3, 99L), "i359: remove len");
        checkEq(99L, LodBridgeCodec.getLongLE(buf, 16), "i359: remove id");
        checkEq(32, LodBridgeCodec.encodeSetVisible(buf, 0, 3, 99L, true, 0.25f), "i359: setVisible len");
        checkEq(1, LodBridgeCodec.getIntLE(buf, 12), "i359: setVisible flag");
        check(Float.intBitsToFloat(LodBridgeCodec.getIntLE(buf, 24)) == 0.25f, "i359: setVisible fade");
        checkEq(16, LodBridgeCodec.encodeClearMod(buf, 0, 7), "i359: clearMod len");
        checkEq(16, LodBridgeCodec.encodeClearAll(buf, 0), "i359: clearAll len");
        checkEq(LodBridgeCodec.ALL_SLOTS, LodBridgeCodec.getIntLE(buf, 8), "i359: clearAll sentinel");

        // 2. MGM1 MEM_INFO round-trip.
        byte[] mb = new byte[LodBridgeCodec.MGM1_MEM_INFO_BYTES];
        checkEq(100, LodBridgeCodec.encodeMemInfo(
            mb, 0, 4, 16L << 30, 3L << 30, 2L << 30, 1234L, 567L, 64L << 20, 8192L,
            16 << 20, 42, 30, 9_876_543_210L,
            LodBridgeCodec.GPU_MEM_FLAG_OS_BUDGET | LodBridgeCodec.GPU_MEM_FLAG_UNIFIED
        ), "i359: encodeMemInfo");
        LodBridgeCodec.MemInfo mi = LodBridgeCodec.decodeMemInfo(mb, 0, 100);
        check(mi != null && mi.worldEpoch() == 4 && mi.deviceBudgetBytes() == (16L << 30)
            && mi.lodTrisDrawn() == 9_876_543_210L && mi.flags() == 3 && mi.reserved() == 0,
            "i359: decodeMemInfo");
        check(LodBridgeCodec.decodeMemInfo(mb, 0, 99) == null, "i359: truncated MGM1 rejected");

        // 3. Budget calculation & property parsing.
        checkEq(512L << 20, LodBridgeCodec.computeLodBudgetBytes(0L, null), "i359: fallback 512 MiB");
        checkEq(1L << 30, LodBridgeCodec.computeLodBudgetBytes(2L << 30, null), "i359: half of 2 GiB");
        checkEq(2L << 30, LodBridgeCodec.computeLodBudgetBytes(16L << 30, null), "i359: capped at 2 GiB");
        checkEq(1024L << 20, LodBridgeCodec.computeLodBudgetBytes(16L << 30, "1024"), "i359: override 1024 MiB");
        checkEq(16L << 20, LodBridgeCodec.computeLodBudgetBytes(16L << 30, "4"), "i359: override clamped min 16 MiB");
        checkEq(2L << 30, LodBridgeCodec.computeLodBudgetBytes(16L << 30, "bad"), "i359: invalid override ignored");
        checkEq(16 << 20, LodBridgeCodec.parseUploadBudgetBytes(null), "i359: default upload 16 MiB");
        checkEq(32 << 20, LodBridgeCodec.parseUploadBudgetBytes("32"), "i359: upload 32 MiB");
        checkEq(16 << 20, LodBridgeCodec.parseUploadBudgetBytes("-5"), "i359: invalid upload ignored");

        // 4. HostCoreRuntime lazy rings, dedicated-server gating, and known host-only properties.
        for (boolean dedicated : new boolean[] { false, true }) {
            MockBackend b = new MockBackend();
            HostCoreRuntime rt = new HostCoreRuntime(
                b, tmp.resolve(dedicated ? "i359-srv" : "i359-cli"), HostAbi.MC_26_4_1, true, false, dedicated
            );
            try {
                rt.init(1L);
                checkEq(0L, rt.lodCmdRingAddress(), "i359: lodCmd lazy (unallocated at init)");
                checkEq(0L, rt.gpuMetaRingAddress(), "i359: gpuMeta lazy (unallocated at init)");
                checkEq(-1, rt.peekLodCommandLength(), "i359: peek empty when unallocated");
                checkEq(0L, rt.lodCmdRingUsedBytes(), "i359: used 0 when unallocated");
                check(!rt.isRenderCapActive(), "i359: render cap off initially");

                rt.hostFrame().putInt(HostCoreRuntime.HF_ACTIVE_CAPS_MASK, (int) HostAbi.CAP_RENDER);
                rt.syncHooksMask();
                if (dedicated) {
                    check(!rt.isRenderCapActive(), "i359: render cap false on dedicated server");
                    check(rt.lodCmdRing() == null, "i359: lodCmd null on dedicated server");
                    check(rt.gpuMetaRing() == null, "i359: gpuMeta null on dedicated server");
                    check(!rt.publishGpuMetaRecord(mb, 0, mb.length), "i359: publishGpuMeta blocked on server");
                } else {
                    check(rt.isRenderCapActive(), "i359: render cap active on client");
                    OffHeapRegion cmdReg = rt.lodCmdRing();
                    OffHeapRegion metaReg = rt.gpuMetaRing();
                    check(cmdReg != null && cmdReg.byteSize() == DualSpscRing.totalBytesForCapacity(32L << 20),
                        "i359: lodCmd 32 MiB");
                    check(metaReg != null && metaReg.byteSize() == DualSpscRing.totalBytesForCapacity(64L << 10),
                        "i359: gpuMeta 64 KiB");
                    check(b.configs.containsKey(HostCoreRuntime.CFG_LOD_CMD_RING), "i359: lodCmd published");
                    check(b.configs.containsKey(HostCoreRuntime.CFG_GPU_META_RING), "i359: gpuMeta published");

                    DualSpscRing cmdRing = DualSpscRing.attach(cmdReg);
                    byte[] clr = new byte[16];
                    LodBridgeCodec.encodeClearMod(clr, 0, 2);
                    check(cmdRing.tryPush(clr), "i359: push MLD1");
                    checkEq(16, rt.peekLodCommandLength(), "i359: peek 16 B");
                    checkEq(20L, rt.lodCmdRingUsedBytes(), "i359: used 20 B (4+16)");
                    byte[] out = new byte[64];
                    checkEq(16, rt.pollLodCommand(out), "i359: poll 16 B");
                    checkEq(LodBridgeCodec.OP_CLEAR_MOD, LodBridgeCodec.getIntLE(out, 4), "i359: polled op");
                    checkEq(-1, rt.peekLodCommandLength(), "i359: empty after poll");

                    check(rt.publishGpuMetaRecord(mb, 0, mb.length), "i359: publish MGM1");
                    DualSpscRing metaRing = DualSpscRing.attach(metaReg);
                    byte[] mp = new byte[128];
                    checkEq(100, metaRing.tryPop(mp), "i359: pop MGM1");
                    check(LodBridgeCodec.decodeMemInfo(mp, 0, 100) != null, "i359: popped MGM1 valid");

                    // Known host-only marrow.lod.* properties stay silent and are not forwarded; typo warns.
                    java.util.Properties props = new java.util.Properties();
                    props.setProperty(LodBridgeCodec.PROP_MAX_VRAM_MB, "1024");
                    props.setProperty(LodBridgeCodec.PROP_UPLOAD_BUDGET_MB, "8");
                    props.setProperty("marrow.lod.max_vram_bm", "512");
                    ByteArrayOutputStream pb = new ByteArrayOutputStream();
                    java.io.PrintStream prevErr = System.err;
                    System.setErr(new java.io.PrintStream(pb, true, StandardCharsets.UTF_8));
                    try {
                        rt.forwardSystemProperties(props);
                    } finally {
                        System.setErr(prevErr);
                    }
                    String pt = pb.toString(StandardCharsets.UTF_8);
                    check(!b.configs.containsKey("lod.max_vram_mb"), "i359: max_vram_mb not forwarded");
                    check(!b.configs.containsKey("lod.upload_budget_mb"), "i359: upload_budget_mb not forwarded");
                    check(!pt.contains("marrow.lod.max_vram_mb"), "i359: max_vram_mb no IGNORED_PROPERTY");
                    check(!pt.contains("marrow.lod.upload_budget_mb"), "i359: upload_budget_mb no IGNORED_PROPERTY");
                    check(pt.contains("marrow.lod.max_vram_bm"), "i359: typo warns");
                }
            } finally {
                rt.shutdown();
            }
        }
    }

    private static void testIssue369BulkNetSchedulerAndPolicy(Path tmp) throws Exception {
        checkEq(0x743CD49B553E7CC0L, HostAbi.ABI_SCHEMA_HASH, "i369: ABI_SCHEMA_HASH preserved");
        checkEq(0x314C_424D, BulkNetScheduler.MBL1_MAGIC, "i369: MBL1 magic");
        checkEq(0x314E_424D, BulkNetScheduler.MBN1_MAGIC, "i369: MBN1 magic");
        checkEq("marrow:bulk", BulkNetScheduler.CHANNEL, "i369: channel name");
        checkEq("marrow.bulk_net_tx_ring", HostCoreRuntime.CFG_BULK_NET_TX_RING, "i369: tx cfg key");
        checkEq("marrow.bulk_net_rx_ring", HostCoreRuntime.CFG_BULK_NET_RX_RING, "i369: rx cfg key");
        checkEq(8L * 1024L * 1024L, HostCoreRuntime.BULK_NET_RING_CAPACITY, "i369: 8 MiB ring cap");
        check(McntDefs.DEFAULT_CHANNELS.contains(BulkNetScheduler.CHANNEL), "i369: marrow:bulk in DEFAULT_CHANNELS");

        // 1. HostCoreRuntime: lazy rings, known properties, anti-spoofing, and reset epoch.
        MockBackend be = new MockBackend();
        HostCoreRuntime rt = new HostCoreRuntime(be, tmp.resolve("i369-rt"), HostAbi.MC_26_4_1, true, false, true);
        try {
            check(!rt.isBulkNetAllocated(), "i369: bulk rings are lazy");
            checkEq(0L, rt.bulkNetTxRingAddress(), "i369: tx addr 0 before ensure");
            checkEq(0L, rt.bulkNetRxRingAddress(), "i369: rx addr 0 before ensure");

            java.util.Properties props = new java.util.Properties();
            props.setProperty("marrow.net.bulk.enabled", "true");
            props.setProperty("marrow.net.bulk.player_kbps", "1024");
            props.setProperty("marrow.net.bulk.server_kbps", "4096");
            props.setProperty("marrow.net.bulk.c2s_kbps", "128");
            props.setProperty("marrow.net.bulk.mod.horizon.enabled", "true");
            props.setProperty("marrow.net.bulk.mod.horizon.player_kbps", "512");
            props.setProperty("marrow.net.bulk.mod.blocked.enabled", "false");
            props.setProperty("marrow.share.enabled", "true");
            props.setProperty("marrow.share.max_radius_chunks", "64");
            props.setProperty("marrow.share.denied_dims", "minecraft:the_nether, 1, mymod:secret");
            props.setProperty("marrow.share.denied_rects", "minecraft:overworld:10,20,5,15; *:100,100,105,105");
            props.setProperty("marrow.net.bulk.enabeld_typo", "true");
            rt.forwardSystemProperties(props);
            int ignoredCount = 0;
            boolean sawTypo = false;
            for (HostDiagRing.Entry e : rt.diagnostics().snapshot()) {
                if ("IGNORED_PROPERTY".equals(e.code())) {
                    ignoredCount++;
                    if (e.message().contains("enabeld_typo")) {
                        sawTypo = true;
                    }
                }
            }
            checkEq(1, ignoredCount, "i369: only typo property triggers IGNORED_PROPERTY");
            check(sawTypo, "i369: typo property flagged");

            BulkNetScheduler.Policy pol = rt.bulkNetPolicy();
            check(pol.bulkEnabled && pol.shareEnabled, "i369: policy flags enabled");
            checkEq(1024L * 1024L, pol.playerBps, "i369: playerBps");
            checkEq(4096L * 1024L, pol.serverBps, "i369: serverBps");
            checkEq(128L * 1024L, pol.c2sBps, "i369: c2sBps");
            checkEq(64, pol.maxShareRadiusChunks, "i369: maxShareRadiusChunks");
            checkEq(512L * 1024L, pol.effectiveModPlayerBps(Xxh64.hash("horizon")), "i369: per-mod playerBps");
            check(!pol.isModEnabled(Xxh64.hash("blocked")), "i369: blocked mod disabled");
            check(pol.isShareAllowed(0, 0, 0, 0, 64, -64), "i369: share within radius");
            check(!pol.isShareAllowed(0, 0, 0, 0, 65, 0), "i369: share beyond radius");
            check(!pol.isShareAllowed(0, 0, 0, 0, 7, 17), "i369: share inside swapped denied rect");
            check(!pol.isShareAllowed(42, 100, 100, 42, 102, 105), "i369: share inside wildcard denied rect");
            check(!pol.isShareAllowed(-1, 0, 0, -1, 0, 0), "i369: nether denied by name");
            check(!pol.isShareAllowed(1, 0, 0, 1, 0, 0), "i369: end denied by id");
            check(!pol.isShareAllowed("mymod:secret".hashCode(), 0, 0, "mymod:secret".hashCode(), 0, 0), "i369: custom dim denied");
            check(!pol.isShareAllowed(0, 0, 0, 2, 0, 0), "i369: cross-dim denied");
            check(!pol.isShareAllowed(0, Integer.MIN_VALUE, 0, 0, Integer.MAX_VALUE, 0), "i369: i32 overflow safe");

            // Anti-spoofing.
            check(!rt.registerNetChannel(BulkNetScheduler.CHANNEL), "i369: cannot register marrow:bulk");
            check(!rt.isNetChannelAllowed(BulkNetScheduler.CHANNEL), "i369: marrow:bulk not a raw mod channel");
            check(!rt.decodeAndEnqueueRemotePayload(false, 1L, BulkNetScheduler.CHANNEL, new byte[] { 1 }), "i369: direct marrow:bulk rejected");
            byte[] spoofRaw = HostCoreRuntime.encodeMarrowRawFrame(BulkNetScheduler.CHANNEL_HASH, 1, new byte[] { 1, 2 });
            check(!rt.decodeAndEnqueueRemotePayload(false, 1L, HostCoreRuntime.CHANNEL_MARROW_RAW, spoofRaw), "i369: spoofed hash in marrow:raw rejected");

            // Lazy ring allocation, TX pollAlloc, RX push reserve, and clearBulkNetRings.
            rt.ensureBulkNetRings();
            check(rt.isBulkNetAllocated(), "i369: rings allocated after ensure");
            DualSpscRing tx = DualSpscRing.attach(rt.bulkNetTxRing());
            DualSpscRing rx = DualSpscRing.attach(rt.bulkNetRxRing());
            checkEq(HostCoreRuntime.BULK_NET_RING_CAPACITY, tx.capacity(), "i369: tx 8 MiB");
            checkEq(HostCoreRuntime.BULK_NET_RING_CAPACITY, rx.capacity(), "i369: rx 8 MiB");
            check(rt.pollBulkNetTx() == null, "i369: empty tx returns null");
            byte[] sample = BulkNetScheduler.encodeMbn1Reset(BulkNetScheduler.SIDE_SERVER);
            check(tx.tryPush(sample), "i369: push sample tx");
            byte[] popped = rt.pollBulkNetTx();
            check(Arrays.equals(sample, popped), "i369: pollBulkNetTx exact");
            // Two 4 MiB data records cannot both fit because of 64 KiB control reserve.
            byte[] fourMib = new byte[4 * 1024 * 1024];
            check(rt.tryPushBulkNetRx(fourMib, true), "i369: first 4 MiB rx fits");
            check(!rt.tryPushBulkNetRx(fourMib, true), "i369: second 4 MiB rx blocked by control reserve");
            check(rt.tryPushBulkNetRx(sample, false), "i369: control record still fits in reserve");
            long ep0 = rt.bulkNetResetEpoch();
            rt.clearBulkNetRings();
            check(rt.bulkNetResetEpoch() == ep0 + 1L, "i369: reset epoch incremented");
            byte[] rst = rx.tryPop();
            check(rst != null && rst.length == 8 && (rst[5] & 0xFF) == BulkNetScheduler.MBN1_RX_RESET
                && (rst[6] & 0xFF) == BulkNetScheduler.SIDE_BOTH, "i369: clear emits RX_RESET(SIDE_BOTH)");
        } finally {
            rt.shutdown();
        }

        // 2. S2C 4 MiB (128 x 32 KiB) & C2S 256 KiB (16 x 16 KiB) fragmentation + reassembly + 0-byte + vanilla untouched.
        long modA = Xxh64.hash("horizon");
        long modB = Xxh64.hash("atlas");
        BulkNetScheduler.Policy fastPol = new BulkNetScheduler.Policy(
            true, true, 16L * 1024L * 1024L, 64L * 1024L * 1024L, 256L * 1024L,
            BulkNetScheduler.S2C_MAX_MSG_BYTES, BulkNetScheduler.C2S_MAX_MSG_BYTES, 256,
            Map.of(), new int[0], List.of());
        BulkNetScheduler srv = new BulkNetScheduler(true, fastPol);
        BulkNetScheduler cli = new BulkNetScheduler(false, BulkNetScheduler.Policy.defaults());
        BulkNetScheduler.LinkState wide = new BulkNetScheduler.LinkState(true, true, 64L * 1024L * 1024L, false);

        // Vanilla peer (never sent MHS1/HELLO): zero frames sent, enqueue returns PEER_MISSING.
        srv.updatePlayerPos(99, 0, 0, 0);
        checkEq(BulkNetScheduler.STATUS_PEER_MISSING, srv.enqueueTx(1L, modA, 99, 1, 0, 0, new byte[10]), "i369: vanilla peer missing");
        List<byte[]> vanillaOut = new ArrayList<>();
        srv.drainTick(1_000_000_000L, 10.0, pid -> wide, (pid, f) -> { if (pid == 99) vanillaOut.add(f); return true; });
        checkEq(0, vanillaOut.size(), "i369: vanilla peer receives zero frames");

        // Handshake between srv (peer 1) and cli (peer 0).
        check(srv.subscribe(modA, 1, true), "i369: srv sub");
        check(cli.subscribe(modA, 1, true), "i369: cli sub");
        srv.onMarrowPeerReady(1, false);
        cli.onMarrowPeerReady(0, false);
        long t = 2_000_000_000L;
        final long tHs = t;
        srv.drainTick(tHs, 10.0, pid -> wide, (pid, f) -> {
            if (pid == 1) check(cli.onInboundFrame(0, f, tHs, false) == BulkNetScheduler.InboundResult.ACCEPTED, "i369: cli accepts srv ctrl");
            return true;
        });
        cli.drainTick(tHs, 0.0, pid -> wide, (pid, f) -> {
            check(srv.onInboundFrame(1, f, tHs, false) == BulkNetScheduler.InboundResult.ACCEPTED, "i369: srv accepts cli hello");
            return true;
        });
        check(srv.peerHasChannel(1, modA, 1) && cli.peerHasChannel(0, modA, 1), "i369: mutual subscription");
        check(!srv.peerHasChannel(1, modA, 2), "i369: unsubscribed channel false");

        // 4 MiB S2C + 0-byte S2C; > 4 MiB rejected.
        byte[] s2cBig = new byte[BulkNetScheduler.S2C_MAX_MSG_BYTES];
        for (int i = 0; i < s2cBig.length; i += 4093) s2cBig[i] = (byte) (i * 31 + 7);
        s2cBig[s2cBig.length - 1] = (byte) 0xAB;
        checkEq(BulkNetScheduler.STATUS_OVER_LIMIT, srv.enqueueTx(2L, modA, 1, 1, 0, 0, new byte[BulkNetScheduler.S2C_MAX_MSG_BYTES + 1]), "i369: >4 MiB rejected");
        checkEq(BulkNetScheduler.STATUS_OK, srv.enqueueTx(3L, modA, 1, 1, 0, 0, s2cBig), "i369: 4 MiB queued");
        checkEq(BulkNetScheduler.STATUS_OK, srv.enqueueTx(4L, modA, 1, 1, 10, 0, new byte[0]), "i369: 0-byte queued");
        int[] s2cDataFrames = new int[1];
        t += 1_000_000_000L;
        final long tS2c = t;
        long sentS2c = srv.drainTick(tS2c, 10.0, pid -> wide, (pid, f) -> {
            if ((f[5] & 0xFF) == BulkNetScheduler.MBL1_OP_DATA) {
                s2cDataFrames[0]++;
                int flen = BulkNetScheduler.le32(f, 36);
                check(flen <= BulkNetScheduler.S2C_FRAG_BYTES, "i369: S2C frag <= 32 KiB");
                check(cli.onInboundFrame(0, f, tS2c, false) == BulkNetScheduler.InboundResult.ACCEPTED, "i369: cli accepts S2C frag");
            }
            return true;
        });
        checkEq((long) s2cBig.length, sentS2c, "i369: all 4 MiB sent");
        checkEq(129, s2cDataFrames[0], "i369: 128 x 32 KiB + 1 empty frame");
        List<byte[]> cliRxData = new ArrayList<>();
        cli.flushRx(new BulkNetScheduler.RxSink() {
            @Override public boolean pushControl(byte[] r) { return true; }
            @Override public boolean pushData(byte[] r) { cliRxData.add(r); return true; }
        });
        checkEq(2, cliRxData.size(), "i369: cli reassembled 2 messages");
        check(Arrays.equals(s2cBig, Arrays.copyOfRange(cliRxData.get(0), 32, cliRxData.get(0).length)), "i369: 4 MiB byte-exact");
        checkEq(32, cliRxData.get(1).length, "i369: 0-byte message delivered");

        // 256 KiB C2S (16 x 16 KiB, every frame < 32,767 B).
        byte[] c2sBig = new byte[BulkNetScheduler.C2S_MAX_MSG_BYTES];
        Arrays.fill(c2sBig, (byte) 0x3C);
        checkEq(BulkNetScheduler.STATUS_OVER_LIMIT, cli.enqueueTx(5L, modA, 0, 1, 0, 0, new byte[BulkNetScheduler.C2S_MAX_MSG_BYTES + 1]), "i369: >256 KiB C2S rejected");
        checkEq(BulkNetScheduler.STATUS_OK, cli.enqueueTx(6L, modA, 0, 1, 0, 0, c2sBig), "i369: 256 KiB C2S queued");
        int[] c2sFrames = new int[1];
        t += 1_000_000_000L;
        final long tC2s = t;
        long sentC2s = cli.drainTick(tC2s, 0.0, pid -> wide, (pid, f) -> {
            if ((f[5] & 0xFF) == BulkNetScheduler.MBL1_OP_DATA) {
                c2sFrames[0]++;
                check(f.length < HostCoreRuntime.MAX_C2S_PAYLOAD_BYTES, "i369: C2S frame < 32,767 B");
                check(BulkNetScheduler.le32(f, 36) == BulkNetScheduler.C2S_FRAG_BYTES, "i369: C2S frag 16 KiB");
                check(srv.onInboundFrame(1, f, tC2s, false) == BulkNetScheduler.InboundResult.ACCEPTED, "i369: srv accepts C2S frag");
            }
            return true;
        });
        checkEq((long) c2sBig.length, sentC2s, "i369: 256 KiB C2S sent");
        checkEq(16, c2sFrames[0], "i369: 16 x 16 KiB C2S frames");
        // Next C2S byte in the same second is rejected by c2s_kbps=256 flood defense!
        byte[] extraC2s = BulkNetScheduler.encodeData(77L, modA, 1, 16, 0, new byte[16], 0, 16);
        check(srv.onInboundFrame(1, extraC2s, tC2s, false) == BulkNetScheduler.InboundResult.REJECTED_RATE_LIMIT, "i369: C2S rate limit enforced");

        // 3. Backpressure, memory-local bypass, token buckets, queue cap, MSPT guard.
        BulkNetScheduler.Policy pacePol = new BulkNetScheduler.Policy(
            true, true, 128L * 1024L, 128L * 1024L, 256L * 1024L,
            BulkNetScheduler.S2C_MAX_MSG_BYTES, BulkNetScheduler.C2S_MAX_MSG_BYTES, 256,
            Map.of(
                modB, new BulkNetScheduler.ModPolicy("atlas", modB, true, true, 32L * 1024L),
                Xxh64.hash("dead"), new BulkNetScheduler.ModPolicy("dead", Xxh64.hash("dead"), false, false, 0L)
            ),
            new int[0], List.of());
        BulkNetScheduler ps = new BulkNetScheduler(true, pacePol);
        byte[] helloAB = BulkNetScheduler.encodeHello(BulkNetScheduler.HELLO_FLAG_RESET,
            List.of(new BulkNetScheduler.SubKey(modA, 1), new BulkNetScheduler.SubKey(modB, 1),
                new BulkNetScheduler.SubKey(Xxh64.hash("dead"), 1)), 0, 3);
        check(ps.onInboundFrame(1, helloAB, 10_000_000_000L, false) == BulkNetScheduler.InboundResult.ACCEPTED, "i369: helloAB");
        checkEq(BulkNetScheduler.STATUS_POLICY_DENIED, ps.enqueueTx(1L, Xxh64.hash("dead"), 1, 1, 0, 0, new byte[8]), "i369: mod kill-switch");
        // 8192 KiB queue cap.
        checkEq(BulkNetScheduler.STATUS_OK, ps.enqueueTx(10L, modA, 1, 1, 0, 0, new byte[4 * 1024 * 1024]), "i369: q 4 MiB");
        checkEq(BulkNetScheduler.STATUS_OK, ps.enqueueTx(11L, modA, 1, 1, 0, 0, new byte[4 * 1024 * 1024]), "i369: q 8 MiB");
        checkEq(BulkNetScheduler.STATUS_OVER_LIMIT, ps.enqueueTx(12L, modA, 1, 1, 0, 0, new byte[1]), "i369: q > 8192 KiB rejected");
        check(ps.cancel(modA, 11L), "i369: cancel 11");

        // Unwritable and exact 16 KiB headroom send 0 bytes.
        checkEq(0L, ps.drainTick(10_000_000_000L, 10.0, pid -> new BulkNetScheduler.LinkState(true, false, 65536L, false), (p, f) -> true), "i369: unwritable 0");
        checkEq(0L, ps.drainTick(11_000_000_000L, 10.0, pid -> new BulkNetScheduler.LinkState(true, true, 16384L, false), (p, f) -> true), "i369: 16 KiB headroom 0");
        // MSPT > 55 pauses; 45 < MSPT <= 55 halves (bucket is full at 128 KiB -> 64 KiB).
        checkEq(0L, ps.drainTick(11_050_000_000L, 60.0, pid -> wide, (p, f) -> true), "i369: MSPT 60 paused");
        checkEq(64L * 1024L, ps.drainTick(11_050_000_000L, 50.0, pid -> wide, (p, f) -> true), "i369: MSPT 50 halved");
        // Remaining 64 KiB, constrained by 48 KiB headroom (48 - 16 = 32 KiB) when mock does not decrement mid-tick.
        long capped = ps.drainTick(11_050_000_000L, 45.0, pid -> new BulkNetScheduler.LinkState(true, true, 48L * 1024L, false), (p, f) -> true);
        checkEq(32L * 1024L, capped, "i369: headroom stops at 16 KiB reserve");
        // Cancel started stream emits MBL1_CANCEL even while MSPT is paused.
        check(ps.cancel(modA, 10L), "i369: cancel started 10");
        boolean[] sawCancel = new boolean[1];
        ps.drainTick(11_050_000_000L, 80.0, pid -> wide, (p, f) -> {
            if ((f[5] & 0xFF) == BulkNetScheduler.MBL1_OP_CANCEL && BulkNetScheduler.le64(f, 8) == 10L) sawCancel[0] = true;
            return true;
        });
        check(sawCancel[0], "i369: MBL1_CANCEL sent for started stream");

        // Per-mod rate limit (32 KiB/s) enforced below player 128 KiB/s.
        checkEq(BulkNetScheduler.STATUS_OK, ps.enqueueTx(20L, modB, 1, 1, 0, 0, new byte[128 * 1024]), "i369: modB queued");
        long modB0 = ps.drainTick(12_000_000_000L, 10.0, pid -> wide, (p, f) -> true);
        check(modB0 <= 32L * 1024L / 20L, "i369: modB initial 1-tick cap");
        long modB1 = ps.drainTick(13_000_000_000L, 10.0, pid -> wide, (p, f) -> true);
        checkEq(32L * 1024L, modB1, "i369: modB 32 KiB/s cap");

        // Memory-local bypasses 128 KiB/s bucket and watermark.
        check(ps.cancel(modB, 0L), "i369: cancel modB");
        checkEq(BulkNetScheduler.STATUS_OK, ps.enqueueTx(21L, modA, 1, 1, 0, 0, new byte[512 * 1024]), "i369: mem queued");
        long memSent = ps.drainTick(13_000_000_000L, 10.0, pid -> new BulkNetScheduler.LinkState(true, true, 0L, true), (p, f) -> true);
        checkEq(512L * 1024L, memSent, "i369: memory-local bypasses rate & watermark");

        // 4. Fair round-robin across players and mods + priority (0..255) within a mod + CANCEL_ON_DIM + disconnect.
        BulkNetScheduler rr = new BulkNetScheduler(true, fastPol);
        rr.onInboundFrame(1, helloAB, 1_000_000_000L, false);
        rr.onInboundFrame(2, helloAB, 1_000_000_000L, false);
        rr.drainTick(1_000_000_000L, 10.0, pid -> wide, (p, f) -> true);
        rr.enqueueTx(100L, modA, 1, 1, 200, 0, new byte[64 * 1024]);
        rr.enqueueTx(101L, modA, 1, 1, 0, 0, new byte[32 * 1024]); // higher priority
        rr.enqueueTx(102L, modB, 1, 1, 50, 0, new byte[64 * 1024]);
        rr.enqueueTx(200L, modA, 2, 1, 10, 0, new byte[64 * 1024]);
        List<String> order = new ArrayList<>();
        rr.drainTick(2_000_000_000L, 10.0, pid -> wide, (p, f) -> {
            if ((f[5] & 0xFF) == BulkNetScheduler.MBL1_OP_DATA) {
                order.add(p + ":" + BulkNetScheduler.le64(f, 8));
            }
            return true;
        });
        // First 4 frames: peer1 modA prio0 (101), peer2 modA (200), peer1 modB (102), peer2 modA (200), then peer1 modA prio200 (100).
        checkEq("1:101", order.get(0), "i369: rr[0] p1 modA high prio");
        checkEq("2:200", order.get(1), "i369: rr[1] p2 modA");
        checkEq("1:102", order.get(2), "i369: rr[2] p1 modB");
        checkEq("2:200", order.get(3), "i369: rr[3] p2 modA");
        checkEq("1:100", order.get(4), "i369: rr[4] p1 modA low prio");

        // CANCEL_ON_DIM + cross-mod cancel + disconnect + modReset + resetWorld.
        rr.updatePlayerPos(1, 0, 0, 0);
        rr.enqueueTx(300L, modA, 1, 1, 0, BulkNetScheduler.BULK_FLAG_CANCEL_ON_DIM, new byte[100]);
        rr.enqueueTx(301L, modA, 1, 1, 0, 0, new byte[100]);
        check(!rr.cancel(modB, 300L), "i369: cross-mod cancel blocked");
        rr.updatePlayerPos(1, -1, 0, 0);
        checkEq(100L, rr.peerQueuedTxBytes(1), "i369: CANCEL_ON_DIM dropped only flagged stream");
        rr.onPeerDisconnect(1);
        checkEq(0L, rr.peerQueuedTxBytes(1), "i369: disconnect clears peer");
        check(rr.subscribe(modA, 9, true), "i369: rr sub");
        rr.resetWorld();
        checkEq(1, rr.localSubscriptionCount(), "i369: resetWorld keeps local subs");
        List<Integer> rxOps = new ArrayList<>();
        rr.flushRx(new BulkNetScheduler.RxSink() {
            @Override public boolean pushControl(byte[] r) { rxOps.add(r[5] & 0xFF); return true; }
            @Override public boolean pushData(byte[] r) { return true; }
        });
        checkEq(BulkNetScheduler.MBN1_RX_RESET, rxOps.get(0).intValue(), "i369: RX_RESET flushed before RX_POLICY");
        checkEq(BulkNetScheduler.MBN1_RX_POLICY, rxOps.get(1).intValue(), "i369: RX_POLICY follows RX_RESET");
        rr.onModReset(modA);
        checkEq(0, rr.localSubscriptionCount(), "i369: onModReset drops mod subs");

        // 5. C2S flood defense: max streams (8), max reassembly (512 KiB), 30s expiry, malformed/dup/oob/mismatch, HELLO bounds.
        BulkNetScheduler.Policy floodPol = new BulkNetScheduler.Policy(
            true, true, 1024L * 1024L, 4096L * 1024L, 16L * 1024L * 1024L,
            BulkNetScheduler.S2C_MAX_MSG_BYTES, BulkNetScheduler.C2S_MAX_MSG_BYTES, 256,
            Map.of(), new int[0], List.of());
        BulkNetScheduler fs = new BulkNetScheduler(true, floodPol);
        fs.subscribe(modA, 1, true);
        long ft = 100_000_000_000L;
        check(fs.onInboundFrame(5, new byte[] { 1, 2, 3 }, ft, false) == BulkNetScheduler.InboundResult.REJECTED_MALFORMED, "i369: short frame");
        check(fs.onInboundFrame(5, BulkNetScheduler.encodePolicy(floodPol), ft, false) == BulkNetScheduler.InboundResult.REJECTED_POLICY, "i369: C2S POLICY rejected");
        check(fs.onInboundFrame(0, helloAB, ft, false) == BulkNetScheduler.InboundResult.REJECTED_UNKNOWN_PEER, "i369: peer 0 rejected on server");
        // 8 concurrent streams OK, 9th rejected.
        for (int i = 1; i <= 8; i++) {
            byte[] f = BulkNetScheduler.encodeData(i, modA, 1, 4096, 0, new byte[1024], 0, 1024);
            check(fs.onInboundFrame(5, f, ft, false) == BulkNetScheduler.InboundResult.ACCEPTED, "i369: stream " + i);
        }
        check(fs.onInboundFrame(5, BulkNetScheduler.encodeData(9, modA, 1, 4096, 0, new byte[1024], 0, 1024), ft, false)
            == BulkNetScheduler.InboundResult.REJECTED_LIMIT, "i369: 9th C2S stream rejected");
        // Duplicate, out-of-bounds, mismatched total_len, and gap.
        check(fs.onInboundFrame(5, BulkNetScheduler.encodeData(1, modA, 1, 4096, 0, new byte[1024], 0, 1024), ft, false)
            == BulkNetScheduler.InboundResult.REJECTED_DUPLICATE, "i369: duplicate frag rejected");
        check(fs.onInboundFrame(5, BulkNetScheduler.encodeData(1, modA, 1, 4096, 4000, new byte[200], 0, 200), ft, false)
            == BulkNetScheduler.InboundResult.REJECTED_SEQUENCE, "i369: oob frag rejected");
        check(fs.onInboundFrame(5, BulkNetScheduler.encodeData(1, modA, 1, 8192, 1024, new byte[1024], 0, 1024), ft, false)
            == BulkNetScheduler.InboundResult.REJECTED_SEQUENCE, "i369: mismatched total_len rejected");
        check(fs.onInboundFrame(5, BulkNetScheduler.encodeData(2, modA, 1, 4096, 2048, new byte[1024], 0, 1024), ft, false)
            == BulkNetScheduler.InboundResult.REJECTED_SEQUENCE, "i369: gap frag rejected");
        // MBL1_CANCEL frees stream 3.
        check(fs.onInboundFrame(5, BulkNetScheduler.encodeCancel(3, false), ft, false) == BulkNetScheduler.InboundResult.ACCEPTED, "i369: cancel rx");
        checkEq(5, fs.peerInFlightRxCount(5), "i369: 5 streams remain");
        // 30 s stale-stream expiry frees remaining 5.
        ft += BulkNetScheduler.STALE_STREAM_TIMEOUT_NANOS;
        fs.drainTick(ft, 10.0, pid -> wide, (p, f) -> true);
        checkEq(0, fs.peerInFlightRxCount(5), "i369: stale streams expired");
        checkEq(0L, fs.peerInFlightRxBytes(5), "i369: stale reassembly bytes freed");
        // Reassembly cap: 2 x 200 KiB = 400 KiB OK, 3rd 200 KiB (600 KiB > 512 KiB) rejected.
        check(fs.onInboundFrame(5, BulkNetScheduler.encodeData(50, modA, 1, 200 * 1024, 0, new byte[1024], 0, 1024), ft, false) == BulkNetScheduler.InboundResult.ACCEPTED, "i369: r1");
        check(fs.onInboundFrame(5, BulkNetScheduler.encodeData(51, modA, 1, 200 * 1024, 0, new byte[1024], 0, 1024), ft, false) == BulkNetScheduler.InboundResult.ACCEPTED, "i369: r2");
        check(fs.onInboundFrame(5, BulkNetScheduler.encodeData(52, modA, 1, 200 * 1024, 0, new byte[1024], 0, 1024), ft, false) == BulkNetScheduler.InboundResult.REJECTED_LIMIT, "i369: >512 KiB reassembly rejected");
        // HELLO > 256/mod rejected atomically; > 4096/peer rejected.
        List<BulkNetScheduler.SubKey> tooManyMod = new ArrayList<>();
        for (int i = 0; i < 257; i++) tooManyMod.add(new BulkNetScheduler.SubKey(modA, i));
        check(fs.onInboundFrame(6, BulkNetScheduler.encodeHello(BulkNetScheduler.HELLO_FLAG_RESET, tooManyMod, 0, 257), ft, false)
            == BulkNetScheduler.InboundResult.REJECTED_LIMIT, "i369: HELLO >256/mod rejected");
        check(!fs.peerHasChannel(6, modA, 0), "i369: rejected HELLO did not mutate state");
        for (int batch = 0; batch < 4; batch++) {
            List<BulkNetScheduler.SubKey> chunk = new ArrayList<>();
            for (int m = 0; m < 4; m++) {
                long mh = 1000L + batch * 4 + m;
                for (int c = 0; c < 256; c++) chunk.add(new BulkNetScheduler.SubKey(mh, c));
            }
            int fl = batch == 0 ? BulkNetScheduler.HELLO_FLAG_RESET : 0;
            check(fs.onInboundFrame(6, BulkNetScheduler.encodeHello(fl, chunk, 0, 1024), ft, false)
                == BulkNetScheduler.InboundResult.ACCEPTED, "i369: HELLO batch " + batch);
        }
        check(fs.onInboundFrame(6, BulkNetScheduler.encodeHello(0, List.of(new BulkNetScheduler.SubKey(9999L, 0)), 0, 1), ft, false)
            == BulkNetScheduler.InboundResult.REJECTED_LIMIT, "i369: HELLO >4096/peer rejected");
    }

    private static void testIssue361ChunkSnapshotCodecAndIngestFlags() {
        checkEq(0x743CD49B553E7CC0L, HostAbi.ABI_SCHEMA_HASH, "i361: ABI_SCHEMA_HASH preserved");
        checkEq(0x3153_434D, ChunkSnapshotCodec.MAGIC, "i361: MCS1 magic");
        checkEq(32, ChunkSnapshotCodec.HEADER_BYTES, "i361: MCS1 header bytes");
        checkEq(8, ChunkSnapshotCodec.SECTION_HEADER_BYTES, "i361: MCS1 section header bytes");
        checkEq(10, ChunkSnapshotCodec.STATUS_FULL, "i361: MC 26.4.1 ChunkStatus.FULL index");

        int[] pal4 = new int[4096];
        for (int i = 0; i < 4096; i++) pal4[i] = 70_000 + (i % 5);
        int[] pal8 = new int[4096];
        for (int i = 0; i < 4096; i++) pal8[i] = 100_000 + (i % 20);
        int[] pal16 = new int[4096];
        for (int i = 0; i < 4096; i++) pal16[i] = 200_000 + (i % 300);
        int[] raw32 = new int[4096];
        for (int i = 0; i < 4096; i++) raw32[i] = 0x8000_0000 + i;

        byte[] skyMix = new byte[2048];
        skyMix[0] = 0x35;
        skyMix[1] = (byte) 0xF0;
        byte[] blkUni = new byte[2048];
        Arrays.fill(blkUni, (byte) 0x77);
        int[] bioUni = new int[64];
        Arrays.fill(bioUni, 42);
        int[] bioMix = new int[64];
        for (int i = 0; i < 64; i++) bioMix[i] = 500 + i;

        ChunkSnapshotCodec.Encoder enc = new ChunkSnapshotCodec.Encoder();
        byte[] encoded = enc.encodeColumn(
            ChunkSnapshotCodec.FLAG_FROM_LOADED | ChunkSnapshotCodec.FLAG_LIGHT_CORRECT,
            -1, -7, 12, (short) -4,
            ChunkSnapshotCodec.STATUS_FULL,
            ChunkSnapshotCodec.ACCURACY_SAVED_DISK,
            99,
            new ChunkSnapshotCodec.SectionData[] {
                ChunkSnapshotCodec.SectionData.uniform((short) -4, 0x0002_3456, 15, null, 0, blkUni, bioUni),
                ChunkSnapshotCodec.SectionData.ofStates((short) -2, pal4, 0, skyMix, 3, null, bioMix),
                ChunkSnapshotCodec.SectionData.ofStates((short) 0, pal8, 0, null, 0, null, null),
                ChunkSnapshotCodec.SectionData.ofStates((short) 5, pal16, 12, null, 1, null, bioUni),
                ChunkSnapshotCodec.SectionData.ofStates((short) 19, raw32, 15, null, 0, null, null),
            }
        );
        ChunkSnapshotCodec.Header hdr = ChunkSnapshotCodec.validate(encoded, 0, encoded.length);
        checkEq(1, hdr.version(), "i361: version");
        checkEq(-1, hdr.dim(), "i361: dim");
        checkEq(-7, hdr.cx(), "i361: cx");
        checkEq(12, hdr.cz(), "i361: cz");
        checkEq(-4, hdr.minSectionY(), "i361: minSectionY");
        checkEq(5, hdr.sectionCount(), "i361: sectionCount");
        checkEq(99, hdr.generation(), "i361: generation");
        // Verify section 0 collapsed uniform blkUni (0x77 -> blockFill=7) and uniform biome.
        checkEq(ChunkSnapshotCodec.MODE_UNIFORM, encoded[34] & 0xFF, "i361: s0 mode UNIFORM");
        checkEq(ChunkSnapshotCodec.SEC_HAS_BIOMES | ChunkSnapshotCodec.SEC_UNIFORM_BIOME, encoded[35] & 0xFF, "i361: s0 secFlags");
        checkEq(7, encoded[37] & 0xFF, "i361: s0 blockFill collapsed");
        // Verify section 1 is PAL4 at offset 32 + 16 = 48.
        checkEq(ChunkSnapshotCodec.MODE_PAL4, encoded[48 + 2] & 0xFF, "i361: s1 mode PAL4");

        // Reject truncation, trailing byte, bad magic, and OOB PAL4 index.
        boolean rejected = false;
        try { ChunkSnapshotCodec.validate(encoded, 0, encoded.length - 1); } catch (IllegalArgumentException e) { rejected = true; }
        check(rejected, "i361: rejects truncated MCS1");

        byte[] trail = Arrays.copyOf(encoded, encoded.length + 1);
        rejected = false;
        try { ChunkSnapshotCodec.validate(trail, 0, trail.length); } catch (IllegalArgumentException e) { rejected = true; }
        check(rejected, "i361: rejects trailing byte");

        byte[] badMagic = encoded.clone();
        badMagic[0] ^= 1;
        rejected = false;
        try { ChunkSnapshotCodec.validate(badMagic, 0, badMagic.length); } catch (IllegalArgumentException e) { rejected = true; }
        check(rejected, "i361: rejects bad magic");

        byte[] badPal4 = encoded.clone();
        badPal4[48 + 8 + 5 * 4] = 0x05;
        rejected = false;
        try { ChunkSnapshotCodec.validate(badPal4, 0, badPal4.length); } catch (IllegalArgumentException e) { rejected = true; }
        check(rejected, "i361: rejects OOB PAL4 index");

        // Verify packFlags rejects bits outside FLAG_META_MASK and accepts bits 13..15.
        int packed = ChunkIngestBridge.packFlags(
            false, false, false, 15, 0, false,
            ChunkIngestBridge.FLAG_REASON_LIGHT_ONLY | ChunkIngestBridge.FLAG_REASON_BIOME_ONLY | ChunkIngestBridge.FLAG_COLUMN_END
        );
        checkEq(ChunkIngestBridge.FLAG_META_MASK, packed & ChunkIngestBridge.FLAG_META_MASK, "i361: packFlags meta bits");
        rejected = false;
        try { ChunkIngestBridge.packFlags(false, false, false, 0, 0, false, ChunkIngestBridge.FLAG_PLAYER_EDIT); }
        catch (IllegalArgumentException e) { rejected = true; }
        check(rejected, "i361: packFlags rejects non-meta extraFlags");
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    private static void checkThrowsIae(Runnable r, String msg) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            passed++;
            return;
        }
        throw new AssertionError("FAIL (expected IllegalArgumentException): " + msg);
    }

    private static byte[] buildBmodClotWithFourcc(
        int bmodFourcc, int mcCode, int bmodAbi, long sdkSchemaHash, String marrowVer
    ) throws IOException {
        byte[] ver = marrowVer.getBytes(StandardCharsets.UTF_8);
        ByteBuffer mmet = ByteBuffer.allocate(VersionPolicy.MMET_HEADER_BYTES + ver.length)
            .order(ByteOrder.LITTLE_ENDIAN);
        mmet.putInt(0, VersionPolicy.FOURCC_MMET);
        mmet.putInt(4, VersionPolicy.MMET_FORMAT_VERSION);
        mmet.putInt(8, mcCode);
        mmet.putInt(12, bmodAbi);
        mmet.putInt(16, 3);
        mmet.putInt(20, VersionPolicy.NET_ABI_VERSION);
        mmet.putLong(24, sdkSchemaHash);
        mmet.putLong(32, 0L);
        mmet.putInt(40, VersionPolicy.dataVersionForMc(mcCode));
        mmet.putInt(44, ver.length);
        mmet.position(VersionPolicy.MMET_HEADER_BYTES);
        mmet.put(ver);
        byte[] mmetBytes = mmet.array();
        byte[] bmodBytes = "fake-bmod".getBytes(StandardCharsets.US_ASCII);

        int mmetOff = 48;
        int bmodOff = mmetOff + mmetBytes.length;
        byte[] binSec = new byte[bmodOff + bmodBytes.length];
        Xxh64.putLe32(binSec, 0, 2);
        Xxh64.putLe32(binSec, 16, VersionPolicy.FOURCC_MMET);
        Xxh64.putLe32(binSec, 20, mmetOff);
        Xxh64.putLe32(binSec, 24, mmetBytes.length);
        Xxh64.putLe32(binSec, 32, bmodFourcc);
        Xxh64.putLe32(binSec, 36, bmodOff);
        Xxh64.putLe32(binSec, 40, bmodBytes.length);
        System.arraycopy(mmetBytes, 0, binSec, mmetOff, mmetBytes.length);
        System.arraycopy(bmodBytes, 0, binSec, bmodOff, bmodBytes.length);
        return wrapBinAndOptionalMcntClot(binSec, null);
    }

    private static byte[] wrapBinAndOptionalMcntClot(byte[] binSec, byte[] mcnt) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[HostCoreRuntime.CLOT_HEADER_AND_DIR_BYTES]);
        pad64(out);
        int binOffGran = 0;
        if (binSec != null) {
            binOffGran = out.size() >>> 6;
            out.write(binSec);
            pad64(out);
        }
        int mcntOffGran = 0;
        if (mcnt != null) {
            mcntOffGran = out.size() >>> 6;
            out.write(mcnt);
            pad64(out);
        }
        byte[] img = out.toByteArray();
        System.arraycopy("CLOTIMG1".getBytes(StandardCharsets.US_ASCII), 0, img, 0, 8);
        Xxh64.putLe32(img, 8, 1);
        Xxh64.putLe32(img, 12, 1);
        HostCoreRuntime.putLe64(img, 16, img.length);
        Xxh64.putLe32(img, 24, 0);
        int sectCount = mcnt != null ? (HostCoreRuntime.SECT_CONTENT_DEFS + 1) : HostCoreRuntime.CLOT_MIN_SECTIONS;
        Xxh64.putLe32(img, 28, sectCount);
        if (binSec != null) {
            int base = HostCoreRuntime.CLOT_HEADER_BYTES + HostCoreRuntime.SECT_BIN_TABLES * 16;
            Xxh64.putLe32(img, base, binOffGran);
            Xxh64.putLe32(img, base + 4, 1);
            HostCoreRuntime.putLe64(img, base + 8, binSec.length);
        }
        if (mcnt != null) {
            int base = HostCoreRuntime.CLOT_HEADER_BYTES + HostCoreRuntime.SECT_CONTENT_DEFS * 16;
            Xxh64.putLe32(img, base, mcntOffGran);
            Xxh64.putLe32(img, base + 4, 1);
            HostCoreRuntime.putLe64(img, base + 8, mcnt.length);
        }
        Blake3.Hasher h = new Blake3.Hasher();
        h.update(img, 0, 32);
        h.update(img, HostCoreRuntime.CLOT_HEADER_BYTES, img.length - HostCoreRuntime.CLOT_HEADER_BYTES);
        System.arraycopy(h.digest(), 0, img, 32, 32);
        return img;
    }

    private static byte[] buildMmetBinSection(int mcCode, long reqHash) {
        byte[] ver = VersionPolicy.MARROW_VERSION.getBytes(StandardCharsets.UTF_8);
        ByteBuffer mmet = ByteBuffer.allocate(VersionPolicy.MMET_HEADER_BYTES + ver.length)
            .order(ByteOrder.LITTLE_ENDIAN);
        mmet.putInt(0, VersionPolicy.FOURCC_MMET);
        mmet.putInt(4, VersionPolicy.MMET_FORMAT_VERSION);
        mmet.putInt(8, mcCode);
        mmet.putInt(12, VersionPolicy.BMOD_ABI_VERSION);
        mmet.putInt(16, 3);
        mmet.putInt(20, VersionPolicy.NET_ABI_VERSION);
        mmet.putLong(24, VersionPolicy.SDK_SCHEMA_HASH);
        mmet.putLong(32, reqHash);
        mmet.putInt(40, VersionPolicy.dataVersionForMc(mcCode));
        mmet.putInt(44, ver.length);
        mmet.position(VersionPolicy.MMET_HEADER_BYTES);
        mmet.put(ver);
        byte[] mb = mmet.array();
        byte[] bin = new byte[32 + mb.length];
        Xxh64.putLe32(bin, 0, 1);
        Xxh64.putLe32(bin, 16, VersionPolicy.FOURCC_MMET);
        Xxh64.putLe32(bin, 20, 32);
        Xxh64.putLe32(bin, 24, mb.length);
        System.arraycopy(mb, 0, bin, 32, mb.length);
        return bin;
    }

    private static byte[] rawOfferFrame(byte[] jsonBytes, int declaredLen) {
        byte[] out = new byte[PackSyncCodec.MPS1_OFFER_FIXED_BYTES + jsonBytes.length];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0, PackSyncCodec.MPS1_MAGIC);
        bb.putShort(4, (short) PackSyncCodec.MPS1_PROTO_VER);
        bb.put(6, (byte) PackSyncCodec.MPS1_MSG_OFFER);
        bb.put(7, (byte) 0);
        bb.putInt(8, 7);
        bb.putInt(12, HostAbi.MC_26_4_1);
        bb.putInt(16, VersionPolicy.BMOD_ABI_VERSION);
        bb.putInt(52, declaredLen);
        System.arraycopy(jsonBytes, 0, out, PackSyncCodec.MPS1_OFFER_FIXED_BYTES, jsonBytes.length);
        return out;
    }

    private static void mountSingleVfsEntry(VirtualPackV2 vp, int slot, String path, String content) {
        byte[] p = path.getBytes(StandardCharsets.UTF_8);
        byte[] d = content.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream arenaOut = new ByteArrayOutputStream();
        arenaOut.write(p, 0, p.length);
        arenaOut.write(d, 0, d.length);
        pad64(arenaOut);
        byte[] vfs = new byte[VirtualPackV2.ASSET_ENTRY_STRIDE];
        HostCoreRuntime.putLe64(vfs, 0, Xxh64.hash(p, 0, p.length, 0L));
        Xxh64.putLe32(vfs, 8, 0);
        Xxh64.putLe32(vfs, 12, p.length);
        HostCoreRuntime.putLe64(vfs, 16, p.length);
        Xxh64.putLe32(vfs, 24, d.length);
        Xxh64.putLe32(vfs, 28, 0);
        vp.mountSlot(slot, vfs, arenaOut.toByteArray());
    }

    private static void testPackSyncCodecRoundTripBoundsAndFuzz() {
        // 1. DEFAULT_CHANNELS membership, uniqueness, and validity.
        check(McntDefs.DEFAULT_CHANNELS.contains("marrow:pack_sync"), "DEFAULT_CHANNELS has marrow:pack_sync");
        check(McntDefs.DEFAULT_CHANNELS.contains("marrow:cfg_sync"), "DEFAULT_CHANNELS has marrow:cfg_sync");
        check(McntDefs.DEFAULT_CHANNELS.contains("marrow:xray"), "DEFAULT_CHANNELS has marrow:xray");
        checkEq(McntDefs.DEFAULT_CHANNELS.size(), Set.copyOf(McntDefs.DEFAULT_CHANNELS).size(),
            "DEFAULT_CHANNELS has no duplicates");
        for (String ch : McntDefs.DEFAULT_CHANNELS) {
            check(McntDefs.isValidChannelId(ch), "valid channel id: " + ch);
        }
        checkEq(0x3153_504D, PackSyncCodec.MPS1_MAGIC, "MPS1 magic");
        checkEq(0x3153_434D, PackSyncCodec.MCS1_CFG_MAGIC, "MCS1 magic");
        checkEq(0x3152_584D, PackSyncCodec.MXR1_MAGIC, "MXR1 magic");
        checkEq(32_792, PackSyncCodec.MXR1_MAX_SNAPSHOT_BYTES, "MXR1 max snapshot bytes == 32,792");

        // 2. MPS1 round-trips and exact byte offsets.
        String hex64A = "a".repeat(64);
        String hex64B = "0123456789abcdef".repeat(4);
        String hex16 = "deadbeef01020304";
        Map<String, String> targets = new LinkedHashMap<>();
        targets.put("windows-x86_64", hex64A);
        targets.put("linux-x86_64", hex64B);
        PackSyncCodec.OfferManifest manifest = new PackSyncCodec.OfferManifest(
            1,
            "Example SMP",
            "optional-pack-id",
            "0.1.0-beta.1+build.01",
            List.of(
                PackSyncCodec.ManifestEntry.registry("enderio", "0.0.5", targets),
                PackSyncCodec.ManifestEntry.dataOnly("smp-decor", "1.0.0", hex64B, 1_048_576),
                PackSyncCodec.ManifestEntry.unlistedBinary("private-mod", "0.1.0", hex16)
            )
        );
        String manifestJson = PackSyncCodec.encodeManifestJson(manifest);
        byte[] offerRaw = PackSyncCodec.encodeOffer(
            0xAABBCCDD, HostAbi.MC_26_4_1, 4,
            0x1111_2222_3333_4444L, 0x5555_6666_7777_8888L,
            0x9999_AAAA_BBBB_CCCCL, VersionPolicy.SDK_SCHEMA_HASH, manifestJson
        );
        checkEq(56 + manifestJson.getBytes(StandardCharsets.UTF_8).length, offerRaw.length, "OFFER exact length");
        check(offerRaw[0] == 'M' && offerRaw[1] == 'P' && offerRaw[2] == 'S' && offerRaw[3] == '1', "OFFER LE magic");
        PackSyncCodec.Offer offer = (PackSyncCodec.Offer) PackSyncCodec.decodeMps1(offerRaw, false);
        checkEq(0xAABBCCDD, offer.nonce(), "OFFER nonce");
        checkEq(HostAbi.MC_26_4_1, offer.mcCode(), "OFFER mcCode");
        checkEq(4, offer.bmodAbi(), "OFFER bmodAbi");
        checkEq(0x1111_2222_3333_4444L, offer.requiredPackHash(), "OFFER requiredPackHash");
        checkEq(0x5555_6666_7777_8888L, offer.canonicalContentHash(), "OFFER canonicalContentHash");
        checkEq(0x9999_AAAA_BBBB_CCCCL, offer.registryIdDigest(), "OFFER registryIdDigest");
        checkEq(VersionPolicy.SDK_SCHEMA_HASH, offer.sdkSchemaHash(), "OFFER sdkSchemaHash");
        checkEq(manifest, offer.manifest(), "OFFER manifest round-trip");
        checkThrowsIae(() -> PackSyncCodec.decodeMps1(offerRaw, true), "OFFER rejected as C2S");

        byte[] helloRaw = PackSyncCodec.encodeHello(42, HostAbi.MC_26_4_1, 4,
            PackSyncCodec.HELLO_FLAG_SUPPORTS_DATA_ONLY | PackSyncCodec.HELLO_FLAG_ALLOW_SOURCE_MODS,
            "windows-x86_64");
        checkEq(25 + 14, helloRaw.length, "HELLO exact length");
        PackSyncCodec.Hello hello = (PackSyncCodec.Hello) PackSyncCodec.decodeMps1(helloRaw, true);
        check(hello.nonce() == 42 && hello.supportsDataOnly() && hello.allowSourceMods()
            && "windows-x86_64".equals(hello.target()), "HELLO round-trip");
        checkThrowsIae(() -> PackSyncCodec.decodeMps1(helloRaw, false), "HELLO rejected as S2C");

        byte[] progRaw = PackSyncCodec.encodeProgress(42, PackSyncCodec.PHASE_DOWNLOADING, 100);
        checkEq(14, progRaw.length, "PROGRESS exact 14 B");
        checkEq(new PackSyncCodec.Progress(42, 3, 100), PackSyncCodec.decodeMps1(progRaw, true), "PROGRESS round-trip");

        byte[] readyRaw = PackSyncCodec.encodeReady(42, 1L, 2L, 3L);
        checkEq(36, readyRaw.length, "READY exact 36 B");
        checkEq(new PackSyncCodec.Ready(42, 1L, 2L, 3L), PackSyncCodec.decodeMps1(readyRaw, true), "READY round-trip");

        byte[] declRaw = PackSyncCodec.encodeDecline(42, PackSyncCodec.DECLINE_ID_MISMATCH, "mismatch");
        checkEq(24, declRaw.length, "DECLINE exact length");
        checkEq(new PackSyncCodec.Decline(42, 5, "mismatch"), PackSyncCodec.decodeMps1(declRaw, true), "DECLINE round-trip");
        byte[] declEmpty = PackSyncCodec.encodeDecline(42, PackSyncCodec.DECLINE_USER_CANCEL, "");
        checkEq(16, declEmpty.length, "DECLINE empty exact 16 B");
        checkEq("", ((PackSyncCodec.Decline) PackSyncCodec.decodeMps1(declEmpty, true)).message(), "DECLINE empty msg");

        byte[] reqRaw = PackSyncCodec.encodeDataReq(42, 255, PackSyncCodec.MPS1_MAX_DATA_ENTRY_BYTES - 1);
        checkEq(18, reqRaw.length, "DATA_REQ exact 18 B");
        checkEq(new PackSyncCodec.DataReq(42, 255, PackSyncCodec.MPS1_MAX_DATA_ENTRY_BYTES - 1),
            PackSyncCodec.decodeMps1(reqRaw, true), "DATA_REQ round-trip");

        byte[] chunkPayload = new byte[] { 0x00, (byte) 0xFF, 0x11, 0x22, 0x33 };
        byte[] chunkRaw = PackSyncCodec.encodeDataChunk(42, 1, 100, 105, chunkPayload);
        checkEq(26 + 5, chunkRaw.length, "DATA_CHUNK exact length");
        PackSyncCodec.DataChunk chunk = (PackSyncCodec.DataChunk) PackSyncCodec.decodeMps1(chunkRaw, false);
        check(chunk.offset() == 100 && chunk.totalSize() == 105 && Arrays.equals(chunkPayload, chunk.bytes()),
            "DATA_CHUNK round-trip");
        byte[] mutated = chunk.bytes();
        mutated[0] = 0x77;
        check(chunk.bytes()[0] == 0x00, "DATA_CHUNK bytes() returns defensive copy");
        checkThrowsIae(() -> PackSyncCodec.decodeMps1(chunkRaw, true), "DATA_CHUNK rejected as C2S");

        // 3. OFFER manifest URL/registry key & schema rejection (including Unicode escapes).
        String[] badManifests = {
            "{\"schema\":1,\"url\":\"https://evil.example\",\"entries\":[]}",
            "{\"schema\":1,\"urls\":[\"https://evil.example\"],\"entries\":[]}",
            "{\"schema\":1,\"URL\":\"https://evil.example\",\"entries\":[]}",
            "{\"schema\":1,\"registry\":\"https://evil.example\",\"entries\":[]}",
            "{\"schema\":1,\"registry_url\":\"https://evil.example\",\"entries\":[]}",
            "{\"schema\":1,\"base_url\":\"https://evil.example\",\"entries\":[]}",
            "{\"schema\":1,\"download_url\":\"https://evil.example\",\"entries\":[]}",
            "{\"schema\":1,\"uri\":\"https://evil.example\",\"entries\":[]}",
            "{\"schema\":1,\"href\":\"https://evil.example\",\"entries\":[]}",
            "{\"schema\":1,\"endpoint\":\"https://evil.example\",\"entries\":[]}",
            "{\"schema\":1,\"mirror\":\"https://evil.example\",\"entries\":[]}",
            "{\"schema\":1,\"\\u0075rl\":\"https://evil.example\",\"entries\":[]}",
            "{\"schema\":1,\"\\u0072egistry\":\"https://evil.example\",\"entries\":[]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"registry\",\"id\":\"enderio\",\"version\":\"0.0.5\",\"url\":\"https://evil.example\"}]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"registry\",\"id\":\"enderio\",\"version\":\"0.0.5\",\"target_blake3\":{\"url\":\"" + hex64A + "\"}}]}",
            "{\"schema\":1,\"schema\":1,\"entries\":[]}",
            "{\"schema\":2,\"entries\":[]}",
            "{\"schema\":1.0,\"entries\":[]}",
            "{\"schema\":1,\"extra\":true,\"entries\":[]}",
            "{\"schema\":1,\"entries\":[]} trailing",
            "{\"schema\":1,\"server_name\":\"bad\\u0000name\",\"entries\":[]}",
            "{\"schema\":1,\"server_name\":\"bad\\uD800\",\"entries\":[]}",
            "{\"schema\":1,\"server_name\":\"bad\\nline\",\"entries\":[]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"registry\",\"id\":\"A\",\"version\":\"1.0.0\"}]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"registry\",\"id\":\"a\",\"version\":\"1.0.0\"}]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"registry\",\"id\":\"1bad\",\"version\":\"1.0.0\"}]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"registry\",\"id\":\"ok\",\"version\":\"v1.0.0\"}]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"registry\",\"id\":\"ok\",\"version\":\"01.0.0\"}]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"registry\",\"id\":\"ok\",\"version\":\"1.0\"}]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"registry\",\"id\":\"ok\",\"version\":\"1.0.0-01\"}]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"registry\",\"id\":\"ok\",\"version\":\"1.0.0+\"}]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"registry\",\"id\":\"ok\",\"version\":\"1.0.0\"},{\"kind\":\"registry\",\"id\":\"ok\",\"version\":\"1.0.1\"}]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"data_only\",\"id\":\"dp\",\"version\":\"1.0.0\",\"blake3\":\"" + hex64A + "\",\"size\":0}]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"data_only\",\"id\":\"dp\",\"version\":\"1.0.0\",\"blake3\":\"" + hex64A + "\",\"size\":-5}]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"data_only\",\"id\":\"dp\",\"version\":\"1.0.0\",\"blake3\":\"" + hex64A + "\",\"size\":33554433}]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"data_only\",\"id\":\"d1\",\"version\":\"1.0.0\",\"blake3\":\"" + hex64A + "\",\"size\":33554432},"
                + "{\"kind\":\"data_only\",\"id\":\"d2\",\"version\":\"1.0.0\",\"blake3\":\"" + hex64A + "\",\"size\":33554432},"
                + "{\"kind\":\"data_only\",\"id\":\"d3\",\"version\":\"1.0.0\",\"blake3\":\"" + hex64A + "\",\"size\":1}]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"data_only\",\"id\":\"dp\",\"version\":\"1.0.0\",\"blake3\":\"xyz\",\"size\":10}]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"unlisted_binary\",\"id\":\"ub\",\"version\":\"1.0.0\",\"required_pack_hash\":\"0x" + hex16 + "\"}]}",
            "{\"schema\":1,\"entries\":[{\"kind\":\"source\",\"id\":\"src\",\"version\":\"1.0.0\"}]}",
            "[".repeat(32) + "]".repeat(32),
            "{\"a\":".repeat(20) + "1" + "}".repeat(20),
            "{\"schema\":1,\"entries\":[{\"kind\":\"data_only\",\"id\":\"dp\",\"version\":\"1.0.0\",\"blake3\":\"" + hex64A + "\",\"size\":99999999999999999999999}]}"
        };
        for (int i = 0; i < badManifests.length; i++) {
            final String bm = badManifests[i];
            byte[] jb = bm.getBytes(StandardCharsets.UTF_8);
            checkThrowsIae(() -> PackSyncCodec.decodeMps1(rawOfferFrame(jb, jb.length)), "bad manifest #" + i);
        }
        // > 256 entries rejected.
        StringBuilder many = new StringBuilder("{\"schema\":1,\"entries\":[");
        for (int i = 0; i < 257; i++) {
            if (i > 0) many.append(',');
            many.append("{\"kind\":\"registry\",\"id\":\"mod-").append(i).append("\",\"version\":\"1.0.0\"}");
        }
        many.append("]}");
        checkThrowsIae(() -> PackSyncCodec.parseManifestJson(many.toString()), "manifest > 256 entries rejected");
        // OFFER json_len > 256 KiB and negative/overflowing u32 rejected.
        byte[] okJb = "{\"schema\":1,\"entries\":[]}".getBytes(StandardCharsets.UTF_8);
        checkThrowsIae(() -> PackSyncCodec.decodeMps1(rawOfferFrame(okJb, -1)), "OFFER json_len=0xFFFFFFFF");
        checkThrowsIae(() -> PackSyncCodec.decodeMps1(rawOfferFrame(okJb, Integer.MIN_VALUE)), "OFFER json_len=0x80000000");
        checkThrowsIae(() -> PackSyncCodec.decodeMps1(rawOfferFrame(okJb, Integer.MAX_VALUE)), "OFFER json_len=0x7FFFFFFF");
        checkThrowsIae(() -> PackSyncCodec.decodeMps1(rawOfferFrame(okJb, 262_145)), "OFFER json_len=262145");
        String paddedBig = "{\"schema\":1,\"entries\":[]}" + " ".repeat(PackSyncCodec.MPS1_MAX_MANIFEST_JSON_BYTES);
        checkThrowsIae(() -> PackSyncCodec.encodeOffer(1, HostAbi.MC_26_4_1, 4, 0, 0, 0, 0, paddedBig),
            "OFFER encode > 256 KiB rejected");

        // 4. MPS1 truncation, trailing junk, bad magic/ver/flags, overflow, invalid UTF-8.
        for (byte[] sample : List.of(offerRaw, helloRaw, progRaw, readyRaw, declRaw, reqRaw, chunkRaw)) {
            for (int cut = 0; cut < sample.length; cut++) {
                byte[] trunc = Arrays.copyOf(sample, cut);
                checkThrowsIae(() -> PackSyncCodec.decodeMps1(trunc), "MPS1 trunc len=" + cut);
            }
            byte[] trail = Arrays.copyOf(sample, sample.length + 1);
            checkThrowsIae(() -> PackSyncCodec.decodeMps1(trail), "MPS1 trailing byte");
            byte[] badMagic = sample.clone();
            badMagic[0] ^= 1;
            checkThrowsIae(() -> PackSyncCodec.decodeMps1(badMagic), "MPS1 bad magic");
            byte[] badVer = sample.clone();
            badVer[4] = 2;
            checkThrowsIae(() -> PackSyncCodec.decodeMps1(badVer), "MPS1 bad proto_ver");
            byte[] badFlags = sample.clone();
            badFlags[7] = 1;
            checkThrowsIae(() -> PackSyncCodec.decodeMps1(badFlags), "MPS1 non-zero flags");
        }
        // DATA_CHUNK offset + chunk_len overflow & negative u32.
        byte[] badChunk = chunkRaw.clone();
        Xxh64.putLe32(badChunk, 14, 0xFFFF_FFFE);
        checkThrowsIae(() -> PackSyncCodec.decodeMps1(badChunk), "DATA_CHUNK offset overflow");
        byte[] badChunk2 = chunkRaw.clone();
        Xxh64.putLe32(badChunk2, 18, PackSyncCodec.MPS1_MAX_DATA_ENTRY_BYTES + 1);
        checkThrowsIae(() -> PackSyncCodec.decodeMps1(badChunk2), "DATA_CHUNK total_size > 32 MiB");
        byte[] badChunk3 = chunkRaw.clone();
        Xxh64.putLe32(badChunk3, 22, -1);
        checkThrowsIae(() -> PackSyncCodec.decodeMps1(badChunk3), "DATA_CHUNK chunk_len = 0xFFFFFFFF");
        byte[] badChunk4 = chunkRaw.clone();
        Xxh64.putLe32(badChunk4, 14, 102); // 102 + 5 > 105
        checkThrowsIae(() -> PackSyncCodec.decodeMps1(badChunk4), "DATA_CHUNK offset+len > total_size");
        checkThrowsIae(() -> PackSyncCodec.encodeDataChunk(1, 0, 0, 1_000_000, new byte[PackSyncCodec.MPS1_MAX_DATA_CHUNK_BYTES + 1]),
            "DATA_CHUNK > 512 KiB rejected");
        checkThrowsIae(() -> PackSyncCodec.encodeProgress(1, 0, 50), "PROGRESS phase 0");
        checkThrowsIae(() -> PackSyncCodec.encodeProgress(1, 8, 50), "PROGRESS phase 8");
        checkThrowsIae(() -> PackSyncCodec.encodeProgress(1, 1, 101), "PROGRESS pct 101");
        checkThrowsIae(() -> PackSyncCodec.encodeDecline(1, 9, "x"), "DECLINE reason 9");
        checkThrowsIae(() -> PackSyncCodec.encodeDecline(1, 1, "x".repeat(513)), "DECLINE msg > 512 B");
        checkThrowsIae(() -> PackSyncCodec.encodeHello(1, 260401, 4, 4, "linux-x86_64"), "HELLO bad flags");
        checkThrowsIae(() -> PackSyncCodec.encodeHello(1, 260401, 4, 0, "bad\uD800"), "HELLO lone surrogate");

        byte[][] invalidUtf8 = {
            { (byte) 0xFF },
            { (byte) 0x80 },
            { (byte) 0xC0, (byte) 0xAF },
            { (byte) 0xE2, (byte) 0x82 },
            { (byte) 0xED, (byte) 0xA0, (byte) 0x80 }
        };
        for (int i = 0; i < invalidUtf8.length; i++) {
            byte[] bad = invalidUtf8[i];
            byte[] bh = new byte[25 + bad.length];
            System.arraycopy(helloRaw, 0, bh, 0, 24);
            bh[24] = (byte) bad.length;
            System.arraycopy(bad, 0, bh, 25, bad.length);
            checkThrowsIae(() -> PackSyncCodec.decodeMps1(bh), "HELLO invalid UTF-8 #" + i);

            byte[] bd = new byte[16 + bad.length];
            System.arraycopy(declEmpty, 0, bd, 0, 14);
            bd[14] = (byte) bad.length;
            bd[15] = 0;
            System.arraycopy(bad, 0, bd, 16, bad.length);
            checkThrowsIae(() -> PackSyncCodec.decodeMps1(bd), "DECLINE invalid UTF-8 #" + i);

            byte[] bo = new byte[bad.length + 2];
            bo[0] = '{';
            System.arraycopy(bad, 0, bo, 1, bad.length);
            bo[bo.length - 1] = '}';
            checkThrowsIae(() -> PackSyncCodec.decodeMps1(rawOfferFrame(bo, bo.length)), "OFFER invalid UTF-8 #" + i);
        }

        // 5. MCS1 round-trip & bounds.
        List<PackSyncCodec.Mcs1Entry> sets = List.of(
            new PackSyncCodec.Mcs1Entry("enderio.rate", "64"),
            new PackSyncCodec.Mcs1Entry("enderio.label", "caf\u00E9"),
            new PackSyncCodec.Mcs1Entry("enderio.empty", "")
        );
        List<String> unsets = List.of("enderio.old_key");
        byte[] mcsSnap = PackSyncCodec.encodeMcs1(
            PackSyncCodec.MCS1_CFG_MSG_SNAPSHOT, PackSyncCodec.MCS1_CFG_FLAG_FIRE_RELOAD, 9, sets, unsets
        );
        PackSyncCodec.Mcs1Frame decSnap = PackSyncCodec.decodeMcs1(mcsSnap);
        check(decSnap.msgType() == PackSyncCodec.MCS1_CFG_MSG_SNAPSHOT && decSnap.fireReload()
            && decSnap.gen() == 9 && decSnap.sets().equals(sets) && decSnap.unsets().equals(unsets),
            "MCS1 SNAPSHOT round-trip");
        checkThrowsIae(() -> PackSyncCodec.decodeMcs1(Arrays.copyOf(mcsSnap, mcsSnap.length + 1)), "MCS1 trailing byte");
        checkThrowsIae(() -> PackSyncCodec.decodeMcs1(Arrays.copyOf(mcsSnap, mcsSnap.length - 1)), "MCS1 truncated");
        byte[] mcsBadFlag = mcsSnap.clone();
        mcsBadFlag[7] = 2;
        checkThrowsIae(() -> PackSyncCodec.decodeMcs1(mcsBadFlag), "MCS1 unknown flag");
        checkThrowsIae(() -> PackSyncCodec.encodeMcs1(1, 0, 1, List.of(new PackSyncCodec.Mcs1Entry("a\nb", "1")), List.of()),
            "MCS1 LF in key");
        checkThrowsIae(() -> PackSyncCodec.encodeMcs1(1, 0, 1, List.of(new PackSyncCodec.Mcs1Entry("a\rb", "1")), List.of()),
            "MCS1 CR in key");
        checkThrowsIae(() -> PackSyncCodec.encodeMcs1(1, 0, 1, List.of(new PackSyncCodec.Mcs1Entry("a\0b", "1")), List.of()),
            "MCS1 NUL in key");
        checkThrowsIae(() -> PackSyncCodec.encodeMcs1(1, 0, 1, List.of(new PackSyncCodec.Mcs1Entry("a.b", "1\0002")), List.of()),
            "MCS1 NUL in val");
        checkThrowsIae(() -> PackSyncCodec.encodeMcs1(1, 0, 1, List.of(new PackSyncCodec.Mcs1Entry("k".repeat(257), "1")), List.of()),
            "MCS1 key > 256 B");
        checkThrowsIae(() -> PackSyncCodec.encodeMcs1(1, 0, 1, List.of(new PackSyncCodec.Mcs1Entry("a.b", "v".repeat(16_385))), List.of()),
            "MCS1 val > 16 KiB");
        // DELTA > 256 KiB rejected while SNAPSHOT of ~272 KiB succeeds.
        List<PackSyncCodec.Mcs1Entry> bigSets = new ArrayList<>();
        String v16k = "x".repeat(16_384);
        for (int i = 0; i < 17; i++) {
            bigSets.add(new PackSyncCodec.Mcs1Entry("mod.k" + i, v16k));
        }
        byte[] bigSnap = PackSyncCodec.encodeMcs1(PackSyncCodec.MCS1_CFG_MSG_SNAPSHOT, 0, 1, bigSets, List.of());
        check(bigSnap.length > PackSyncCodec.MCS1_CFG_MAX_DELTA_BYTES, "big SNAPSHOT > 256 KiB");
        checkEq(17, PackSyncCodec.decodeMcs1(bigSnap).sets().size(), "big SNAPSHOT decodes");
        checkThrowsIae(() -> PackSyncCodec.encodeMcs1(PackSyncCodec.MCS1_CFG_MSG_DELTA, 0, 1, bigSets, List.of()),
            "DELTA encode > 256 KiB rejected");
        byte[] bigAsDelta = bigSnap.clone();
        bigAsDelta[6] = (byte) PackSyncCodec.MCS1_CFG_MSG_DELTA;
        checkThrowsIae(() -> PackSyncCodec.decodeMcs1(bigAsDelta), "DELTA decode > 256 KiB rejected");
        // MCS1 invalid UTF-8 in key.
        byte[] mcsBadUtf8 = new byte[16 + 4 + 1];
        ByteBuffer mbb = ByteBuffer.wrap(mcsBadUtf8).order(ByteOrder.LITTLE_ENDIAN);
        mbb.putInt(0, PackSyncCodec.MCS1_CFG_MAGIC);
        mbb.putShort(4, (short) 1);
        mbb.put(6, (byte) 2);
        mbb.putShort(12, (short) 1);
        mbb.putShort(16, (short) 1);
        mbb.putShort(18, (short) 0);
        mcsBadUtf8[20] = (byte) 0xFF;
        checkThrowsIae(() -> PackSyncCodec.decodeMcs1(mcsBadUtf8), "MCS1 invalid UTF-8 key");
        // MCS1 bogus count in tiny frame rejected before allocation.
        byte[] mcsHugeCount = new byte[16];
        ByteBuffer hbb = ByteBuffer.wrap(mcsHugeCount).order(ByteOrder.LITTLE_ENDIAN);
        hbb.putInt(0, PackSyncCodec.MCS1_CFG_MAGIC);
        hbb.putShort(4, (short) 1);
        hbb.put(6, (byte) 1);
        hbb.putShort(12, (short) 4096);
        checkThrowsIae(() -> PackSyncCodec.decodeMcs1(mcsHugeCount), "MCS1 truncated declared count");
        hbb.putShort(12, (short) 4097);
        checkThrowsIae(() -> PackSyncCodec.decodeMcs1(mcsHugeCount), "MCS1 set_count > 4096");

        // 6. MXR1 round-trip & bounds.
        byte[] subRaw = PackSyncCodec.encodeXraySubscribe(true, 128, 0x0F);
        checkEq(12, subRaw.length, "MXR1 SUBSCRIBE exact 12 B");
        PackSyncCodec.XraySubscribe sub = (PackSyncCodec.XraySubscribe) PackSyncCodec.decodeMxr1(subRaw, true);
        check(sub.enabled() && sub.radius() == 128 && sub.domainMask() == 0x0F, "MXR1 SUBSCRIBE round-trip");
        checkEq(48, PackSyncCodec.clampServerRadius(sub.radius()), "MXR1 clampServerRadius high");
        checkEq(8, PackSyncCodec.clampServerRadius(0), "MXR1 clampServerRadius low");
        checkThrowsIae(() -> PackSyncCodec.decodeMxr1(subRaw, false), "MXR1 SUBSCRIBE rejected as S2C");
        byte[] subBadEn = subRaw.clone();
        subBadEn[7] = 2;
        checkThrowsIae(() -> PackSyncCodec.decodeMxr1(subBadEn), "MXR1 SUBSCRIBE enabled=2");
        checkThrowsIae(() -> PackSyncCodec.encodeXraySubscribe(true, 16, 0x10), "MXR1 SUBSCRIBE domain_mask=0x10");

        byte[] denRaw = PackSyncCodec.encodeXrayDenied(PackSyncCodec.MXR1_DENIED_REQUIRES_OP);
        checkEq(8, denRaw.length, "MXR1 DENIED exact 8 B");
        checkEq(new PackSyncCodec.XrayDenied(1), PackSyncCodec.decodeMxr1(denRaw, false), "MXR1 DENIED round-trip");
        checkThrowsIae(() -> PackSyncCodec.decodeMxr1(denRaw, true), "MXR1 DENIED rejected as C2S");
        byte[] denBad = denRaw.clone();
        denBad[7] = 2;
        checkThrowsIae(() -> PackSyncCodec.decodeMxr1(denBad), "MXR1 DENIED reason=2");

        List<PackSyncCodec.XrayPort> maxPorts = new ArrayList<>(512);
        List<PackSyncCodec.XrayEdge> maxEdges = new ArrayList<>(512);
        for (int i = 0; i < 512; i++) {
            maxPorts.add(new PackSyncCodec.XrayPort(
                -100 + i, 64, 200, (i == 0 ? 255 : i % 6), (i == 1 ? 255 : i % 4),
                i % 5, (i & 7), i, i, 0xFFFF_FFFF, i * 10, 0x1234_5678 ^ i
            ));
            maxEdges.add(new PackSyncCodec.XrayEdge(
                i, 64, 0, i + 1, 64, 0, i % 6, 255, i % 4, i % 5, 0x8000_0000 | i
            ));
        }
        byte[] xrMax = PackSyncCodec.encodeXraySnapshot(0x0102_0304_0506_0708L, -1, maxPorts, maxEdges);
        checkEq(32_792, xrMax.length, "MXR1 512+512 SNAPSHOT exact 32,792 B");
        PackSyncCodec.XraySnapshot xrDec = (PackSyncCodec.XraySnapshot) PackSyncCodec.decodeMxr1(xrMax, false);
        check(xrDec.serverTick() == 0x0102_0304_0506_0708L && xrDec.dim() == -1
            && xrDec.ports().equals(maxPorts) && xrDec.edges().equals(maxEdges), "MXR1 max SNAPSHOT round-trip");
        checkThrowsIae(() -> PackSyncCodec.decodeMxr1(Arrays.copyOf(xrMax, xrMax.length + 1)), "MXR1 SNAPSHOT > 32,792");
        List<PackSyncCodec.XrayPort> tooManyPorts = new ArrayList<>(maxPorts);
        tooManyPorts.add(maxPorts.get(0));
        checkThrowsIae(() -> PackSyncCodec.encodeXraySnapshot(1L, 0, tooManyPorts, List.of()), "MXR1 513 ports rejected");
        checkThrowsIae(() -> PackSyncCodec.encodeXraySnapshot(1L, 0,
            List.of(new PackSyncCodec.XrayPort(0, 0, 0, 0, 0, 0, 0, 1001, 0, 0, 0, 0)), List.of()),
            "MXR1 fill_permille 1001");
        checkThrowsIae(() -> PackSyncCodec.encodeXraySnapshot(1L, 0,
            List.of(new PackSyncCodec.XrayPort(0, 0, 0, 6, 0, 0, 0, 0, 0, 0, 0, 0)), List.of()),
            "MXR1 face 6");
        checkThrowsIae(() -> PackSyncCodec.encodeXraySnapshot(1L, 0,
            List.of(new PackSyncCodec.XrayPort(0, 0, 0, 0, 4, 0, 0, 0, 0, 0, 0, 0)), List.of()),
            "MXR1 domain 4");
        checkThrowsIae(() -> PackSyncCodec.encodeXraySnapshot(1L, 0,
            List.of(new PackSyncCodec.XrayPort(0, 0, 0, 0, 0, 5, 0, 0, 0, 0, 0, 0)), List.of()),
            "MXR1 state 5");
        checkThrowsIae(() -> PackSyncCodec.encodeXraySnapshot(1L, 0,
            List.of(new PackSyncCodec.XrayPort(0, 0, 0, 0, 0, 0, 8, 0, 0, 0, 0, 0)), List.of()),
            "MXR1 port flags 8");

        // 7. Deterministic fuzz: random + header-guided + mutated valid frames must only succeed or throw IAE.
        java.util.SplittableRandom rng = new java.util.SplittableRandom(0x6D6172726F77L);
        byte[][] seeds = { offerRaw, helloRaw, progRaw, readyRaw, declRaw, reqRaw, chunkRaw, mcsSnap, subRaw, denRaw,
            PackSyncCodec.encodeXraySnapshot(1L, 0, maxPorts.subList(0, 2), maxEdges.subList(0, 2)) };
        int[] magics = { PackSyncCodec.MPS1_MAGIC, PackSyncCodec.MCS1_CFG_MAGIC, PackSyncCodec.MXR1_MAGIC };
        for (int i = 0; i < 2_000; i++) {
            byte[] buf;
            if ((i & 1) == 0) {
                byte[] base = seeds[rng.nextInt(seeds.length)];
                int newLen = Math.max(0, base.length + rng.nextInt(-8, 9));
                buf = Arrays.copyOf(base, newLen);
                if (buf.length > 0) {
                    int flips = 1 + rng.nextInt(4);
                    for (int f = 0; f < flips; f++) {
                        buf[rng.nextInt(buf.length)] = (byte) rng.nextInt(256);
                    }
                }
            } else {
                buf = new byte[rng.nextInt(128)];
                rng.nextBytes(buf);
                if (buf.length >= 8 && rng.nextBoolean()) {
                    Xxh64.putLe32(buf, 0, magics[rng.nextInt(magics.length)]);
                    buf[4] = 1;
                    buf[5] = 0;
                    buf[6] = (byte) (1 + rng.nextInt(8));
                    buf[7] = 0;
                }
            }
            try { PackSyncCodec.decodeMps1(buf); } catch (IllegalArgumentException ignored) {}
            try { PackSyncCodec.decodeMcs1(buf); } catch (IllegalArgumentException ignored) {}
            try { PackSyncCodec.decodeMxr1(buf); } catch (IllegalArgumentException ignored) {}
            try {
                PackSyncCodec.parseManifestJson(new String(buf, StandardCharsets.ISO_8859_1));
            } catch (IllegalArgumentException ignored) {}
        }
        check(true, "PackSyncCodec 2,000-iteration fuzz threw only IllegalArgumentException");
    }

    private static final class FfmBytesRecorder {
        final AtomicInteger calls = new AtomicInteger();
        volatile long lastFlags;
        volatile long lastP2;
        volatile long lastLen2;
        volatile byte[] lastKey;
        volatile byte[] lastVal;
        volatile Runnable onCall;

        static int abi() { return HostAbi.ABI_VERSION; }
        static void shutdown() {}
        static int dispatch(long f, long h) { return 0; }
        static int poll(long f) { return 0; }
        static long mmap(long s, long p, long l) { return 0L; }
        static long query(long k, long a, long p, long c) { return 0L; }
        static int lastTrap() { return 0; }

        int setCfg(long flags, long p1, long len1, long p2, long len2) {
            calls.incrementAndGet();
            lastFlags = flags;
            lastP2 = p2;
            lastLen2 = len2;
            lastKey = FfmNativeBackend.copyNativeForTest(p1, (int) len1);
            lastVal = FfmNativeBackend.copyNativeForTest(p2, (int) len2);
            Runnable r = onCall;
            if (r != null) {
                onCall = null;
                r.run();
            }
            return 0;
        }
    }

    private static void testHostSpineCompatFfmMountCliAndControls(Path tmp) throws Exception {
        // 1. VersionPolicy FourCCs + exact parity with packages/sdk/opcodes_gen.blood + strict checkClotCompat.
        checkEq(0x444F_4D42, VersionPolicy.FOURCC_BMOD, "FOURCC_BMOD");
        checkEq(0x4E49_5742, VersionPolicy.FOURCC_BWIN, "FOURCC_BWIN");
        checkEq(0x4341_4D42, VersionPolicy.FOURCC_BMAC, "FOURCC_BMAC");
        checkEq(0x584E_4C42, VersionPolicy.FOURCC_BLNX, "FOURCC_BLNX");
        check(VersionPolicy.isBmodFourcc(VersionPolicy.FOURCC_BMOD), "isBmodFourcc BMOD");
        check(VersionPolicy.isBmodFourcc(VersionPolicy.FOURCC_BWIN), "isBmodFourcc BWIN");
        check(VersionPolicy.isBmodFourcc(VersionPolicy.FOURCC_BMAC), "isBmodFourcc BMAC");
        check(VersionPolicy.isBmodFourcc(VersionPolicy.FOURCC_BLNX), "isBmodFourcc BLNX");
        check(!VersionPolicy.isBmodFourcc(VersionPolicy.FOURCC_MMET), "isBmodFourcc rejects MMET");

        Path opcodesPath = Path.of("packages", "sdk", "opcodes_gen.blood");
        if (Files.isRegularFile(opcodesPath)) {
            String src = Files.readString(opcodesPath, StandardCharsets.UTF_8);
            java.util.regex.Matcher headM = java.util.regex.Pattern
                .compile("pub const SDK_SCHEMA_HASH:\\s*u64\\s*=\\s*0x([0-9A-Fa-f_]+)u64")
                .matcher(src);
            check(headM.find(), "opcodes_gen.blood defines SDK_SCHEMA_HASH");
            long bloodHead = Long.parseUnsignedLong(headM.group(1).replace("_", ""), 16);
            checkEq(bloodHead, VersionPolicy.SDK_SCHEMA_HASH, "VersionPolicy.SDK_SCHEMA_HASH matches opcodes_gen.blood");

            int fnIdx = src.indexOf("pub fn is_compatible_sdk_schema_hash");
            int fnEnd = src.indexOf("_ => false", fnIdx);
            check(fnIdx > 0 && fnEnd > fnIdx, "found is_compatible_sdk_schema_hash body");
            java.util.regex.Matcher armM = java.util.regex.Pattern
                .compile("0x([0-9A-Fa-f_]+)u64\\s*=>\\s*true")
                .matcher(src.substring(fnIdx, fnEnd));
            List<Long> bloodHashes = new ArrayList<>();
            while (armM.find()) {
                bloodHashes.add(Long.parseUnsignedLong(armM.group(1).replace("_", ""), 16));
            }
            long[] javaHashes = VersionPolicy.compatibleSdkSchemaHashes();
            checkEq(bloodHashes.size(), javaHashes.length, "compatible SDK hash count matches opcodes_gen.blood");
            for (int i = 0; i < javaHashes.length; i++) {
                checkEq(bloodHashes.get(i).longValue(), javaHashes[i], "compatible SDK hash[" + i + "] matches");
            }
        }

        checkEq("CLOT_MMET_MISSING", VersionPolicy.checkClotCompat("a.clot", null, HostAbi.MC_26_4_1, true).code(),
            "checkClotCompat fails closed on null meta (bmod)");
        checkEq("CLOT_MMET_MISSING", VersionPolicy.checkClotCompat("a.clot", null, HostAbi.MC_26_4_1, false).code(),
            "checkClotCompat fails closed on null meta (data-only)");
        checkEq("CLOT_MC_MISMATCH", VersionPolicy.checkClotCompat("a.clot",
            new VersionPolicy.ClotMeta(0, 4, 3, 1, VersionPolicy.SDK_SCHEMA_HASH, 0L, 0, "0.3.6"),
            HostAbi.MC_26_4_1, false).code(), "checkClotCompat rejects mcCode=0");
        checkEq("CLOT_ABI_MISMATCH", VersionPolicy.checkClotCompat("a.clot",
            new VersionPolicy.ClotMeta(HostAbi.MC_26_4_1, 0, 3, 1, VersionPolicy.SDK_SCHEMA_HASH, 0L, 5141, "0.3.6"),
            HostAbi.MC_26_4_1, true).code(), "checkClotCompat rejects bmodAbi=0 for bmod");
        checkEq("CLOT_SDK_MISMATCH", VersionPolicy.checkClotCompat("a.clot",
            new VersionPolicy.ClotMeta(HostAbi.MC_26_4_1, 4, 3, 1, 0L, 0L, 5141, "0.3.6"),
            HostAbi.MC_26_4_1, true).code(), "checkClotCompat rejects sdkSchemaHash=0 for bmod");
        checkEq("CLOT_SDK_MISMATCH", VersionPolicy.checkClotCompat("a.clot",
            new VersionPolicy.ClotMeta(HostAbi.MC_26_4_1, 4, 3, 1, 0x8609CD4896C848AFL, 0L, 5141, "0.3.1"),
            HostAbi.MC_26_4_1, true).code(), "checkClotCompat rejects pre-ABI-v4 hash");
        check(VersionPolicy.checkClotCompat("a.clot",
            new VersionPolicy.ClotMeta(HostAbi.MC_26_4_1, 4, 3, 1, 0xE9C0C37F0C3634E2L, 0L, 5141, "0.3.6"),
            HostAbi.MC_26_4_1, true).ok(), "checkClotCompat accepts v0.3.6 additive prefix");
        check(VersionPolicy.checkClotCompat("a.clot",
            new VersionPolicy.ClotMeta(HostAbi.MC_26_4_1, 4, 3, 1, 0xADA51886094E9D5DL, 0L, 5141, "0.3.4"),
            HostAbi.MC_26_4_1, true).ok(), "checkClotCompat accepts oldest ABI v4 prefix");
        check(VersionPolicy.checkClotCompat("data.clot",
            new VersionPolicy.ClotMeta(HostAbi.MC_26_4_1, 0, 0, 1, 0L, 0L, 5141, "0.3.6"),
            HostAbi.MC_26_4_1, false).ok(), "data-only clot ignores bmodAbi/sdkSchemaHash");

        // 2. FfmNativeBackend.setConfigBytes binary safety (NULs, invalid UTF-8, scratch, spill, reentrant).
        java.lang.invoke.MethodHandles.Lookup lk = java.lang.invoke.MethodHandles.lookup();
        FfmBytesRecorder rec = new FfmBytesRecorder();
        java.lang.invoke.MethodHandle mhSetCfg = lk.findVirtual(
            FfmBytesRecorder.class, "setCfg",
            java.lang.invoke.MethodType.methodType(int.class, long.class, long.class, long.class, long.class, long.class)
        ).bindTo(rec);
        FfmNativeBackend ffm = FfmNativeBackend.forTest(
            lk.findStatic(FfmBytesRecorder.class, "abi", java.lang.invoke.MethodType.methodType(int.class)),
            lk.findStatic(FfmBytesRecorder.class, "shutdown", java.lang.invoke.MethodType.methodType(void.class)),
            lk.findStatic(FfmBytesRecorder.class, "dispatch", java.lang.invoke.MethodType.methodType(int.class, long.class, long.class)),
            lk.findStatic(FfmBytesRecorder.class, "poll", java.lang.invoke.MethodType.methodType(int.class, long.class)),
            lk.findStatic(FfmBytesRecorder.class, "mmap", java.lang.invoke.MethodType.methodType(long.class, long.class, long.class, long.class)),
            mhSetCfg,
            lk.findStatic(FfmBytesRecorder.class, "query", java.lang.invoke.MethodType.methodType(long.class, long.class, long.class, long.class, long.class)),
            mhSetCfg,
            lk.findStatic(FfmBytesRecorder.class, "lastTrap", java.lang.invoke.MethodType.methodType(int.class))
        );
        checkEq(-1, ffm.setConfigBytes(null, new byte[] { 1 }), "FFM setConfigBytes null key");
        checkEq(-1, ffm.setConfigBytes("", new byte[] { 1 }), "FFM setConfigBytes empty key");
        checkEq(0, rec.calls.get(), "FFM setConfigBytes invalid keys skipped downcall");

        byte[] rawBin = { 0x00, (byte) 0xFF, (byte) 0xFE, 0x00, (byte) 0x80, (byte) 0xC0, (byte) 0xAF, (byte) 0xED, (byte) 0xA0, (byte) 0x80, 0x00 };
        checkEq(0, ffm.setConfigBytes("marrow.ctl.cfg.server_apply", rawBin), "FFM setConfigBytes 2-arg");
        checkEq(0L, rec.lastFlags, "FFM setConfigBytes 2-arg flags=0");
        check(Arrays.equals("marrow.ctl.cfg.server_apply".getBytes(StandardCharsets.UTF_8), rec.lastKey), "FFM key exact");
        check(Arrays.equals(rawBin, rec.lastVal), "FFM binary payload exact (no UTF-8 mangling or NUL truncation)");

        checkEq(0, ffm.setConfigBytes(0x7L, "marrow.ctl.cfg.server_clear", null), "FFM setConfigBytes null val");
        check(rec.lastFlags == 0x7L && rec.lastP2 == 0L && rec.lastLen2 == 0L, "FFM null val passes (0, 0)");
        checkEq(0, ffm.setConfigBytes(0L, "marrow.ctl.cfg.server_clear", new byte[0]), "FFM setConfigBytes empty val");
        check(rec.lastP2 == 0L && rec.lastLen2 == 0L, "FFM empty val passes (0, 0)");

        // Exact 8 KiB scratch boundary + 16 KiB spill + non-ASCII key + reentrant call.
        byte[] exact8k = new byte[8191];
        for (int i = 0; i < exact8k.length; i++) exact8k[i] = (byte) (i & 0xFF);
        checkEq(0, ffm.setConfigBytes(0L, "k", exact8k), "FFM setConfigBytes exact 8 KiB");
        check(Arrays.equals(exact8k, rec.lastVal), "FFM exact 8 KiB bytes preserved");

        byte[] spill16k = new byte[16_384];
        for (int i = 0; i < spill16k.length; i++) spill16k[i] = (byte) ((i * 31) & 0xFF);
        checkEq(0, ffm.setConfigBytes(0L, "k", spill16k), "FFM setConfigBytes 16 KiB spill");
        check(Arrays.equals(spill16k, rec.lastVal), "FFM 16 KiB spill bytes preserved");

        checkEq(0, ffm.setConfigBytes(0L, "k.\u00E9", rawBin), "FFM setConfigBytes non-ASCII key");
        check(Arrays.equals("k.\u00E9".getBytes(StandardCharsets.UTF_8), rec.lastKey) && Arrays.equals(rawBin, rec.lastVal),
            "FFM non-ASCII key + binary val preserved");

        byte[] innerBin = { 0x00, (byte) 0xAB, 0x00 };
        AtomicReference<byte[]> innerSeen = new AtomicReference<>();
        rec.onCall = () -> {
            ffm.setConfigBytes(0L, "inner", innerBin);
            innerSeen.set(rec.lastVal);
        };
        checkEq(0, ffm.setConfigBytes(0L, "outer", rawBin), "FFM reentrant setConfigBytes");
        check(Arrays.equals(innerBin, innerSeen.get()), "FFM reentrant inner bytes preserved");
        ffm.shutdown();
        checkEq(-1, ffm.setConfigBytes("k", rawBin), "FFM setConfigBytes after shutdown returns -1");

        // 3. QUERY_* 22..31 constants.
        checkEq(22L, HostCoreRuntime.QUERY_CDYLIB_BUDGET, "QUERY_CDYLIB_BUDGET");
        checkEq(23L, HostCoreRuntime.QUERY_PACK_SWAP_STATUS_JSON, "QUERY_PACK_SWAP_STATUS_JSON");
        checkEq(24L, HostCoreRuntime.QUERY_CLOT_SLOT_MCNT, "QUERY_CLOT_SLOT_MCNT");
        checkEq(25L, HostCoreRuntime.QUERY_XRAY_JSON, "QUERY_XRAY_JSON");
        checkEq(26L, HostCoreRuntime.QUERY_XRAY_SNAP, "QUERY_XRAY_SNAP");
        checkEq(27L, HostCoreRuntime.QUERY_TIMELINE_JSON, "QUERY_TIMELINE_JSON");
        checkEq(28L, HostCoreRuntime.QUERY_TIMELINE_ACTION, "QUERY_TIMELINE_ACTION");
        checkEq(29L, HostCoreRuntime.QUERY_AGENT_PACK_LOAD, "QUERY_AGENT_PACK_LOAD");
        checkEq(30L, HostCoreRuntime.QUERY_CLIENT_NOTICE, "QUERY_CLIENT_NOTICE");
        checkEq(31L, HostCoreRuntime.QUERY_PORT_BUS_JSON, "QUERY_PORT_BUS_JSON");

        // 4. mountClots 4 bugfixes + localBaselineClots + packEpoch + reserved channels + VirtualPackV2 digest.
        Path dir = Files.createDirectories(tmp.resolve("host-spine"));
        int[] fourccs = { VersionPolicy.FOURCC_BMOD, VersionPolicy.FOURCC_BWIN, VersionPolicy.FOURCC_BMAC, VersionPolicy.FOURCC_BLNX };
        MockBackend b = new MockBackend();
        HostCoreRuntime rt = new HostCoreRuntime(b, dir.resolve("game"), HostAbi.MC_26_4_1, true, false, false);
        try {
            check(!rt.hasLocalBaselineClots(), "baseline unset before first mountClots");
            checkEq(0L, rt.packEpoch(), "initial packEpoch is 0");
            check(rt.init(0L), "init succeeds");
            checkEq("dev=0;auto_confirm=0", b.configs.get(HostCoreRuntime.CTL_DEV_FLAGS), "default dev_flags sent on init");

            // First mount with empty list pins empty 0-mod baseline!
            checkEq(0, rt.mountClots(List.of()), "empty mountClots returns 0");
            check(rt.hasLocalBaselineClots() && rt.localBaselineClots().isEmpty(), "empty baseline pinned");
            long ep1 = rt.packEpoch();
            check(ep1 == 1L, "packEpoch bumped to 1");

            // All 4 BMOD/BWIN/BMAC/BLNX fourccs enforce ABI and sdkSchemaHash.
            java.io.PrintStream prevErr = System.err;
            System.setErr(new java.io.PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
            try {
                for (int fc : fourccs) {
                    Path badAbi = dir.resolve("bad-abi-" + Integer.toHexString(fc) + ".clot");
                    Files.write(badAbi, buildBmodClotWithFourcc(fc, HostAbi.MC_26_4_1, 3, VersionPolicy.SDK_SCHEMA_HASH, "0.3.3"));
                    checkEq(0, rt.mountClots(List.of(badAbi)), "bad ABI refused for fourcc 0x" + Integer.toHexString(fc));

                    Path badSdk = dir.resolve("bad-sdk-" + Integer.toHexString(fc) + ".clot");
                    Files.write(badSdk, buildBmodClotWithFourcc(fc, HostAbi.MC_26_4_1, 4, 0xDEAD_BEEF_CAFE_BABEL, "0.3.6"));
                    checkEq(0, rt.mountClots(List.of(badSdk)), "bad SDK hash refused for fourcc 0x" + Integer.toHexString(fc));

                    Path good = dir.resolve("good-" + Integer.toHexString(fc) + ".clot");
                    Files.write(good, buildBmodClotWithFourcc(fc, HostAbi.MC_26_4_1, 4, VersionPolicy.SDK_SCHEMA_HASH, "0.3.6"));
                    b.configs.remove("clot_path");
                    checkEq(1, rt.mountClots(List.of(good)), "valid clot accepted for fourcc 0x" + Integer.toHexString(fc));
                    check(!b.configs.containsKey("clot_path"), "post-init mountClots does not double-mount via clot_path");
                }

                // Corrupt/truncated .clot -> CLOT_MMET_READ_FAIL (fail closed).
                Path corrupt = dir.resolve("corrupt.clot");
                Files.write(corrupt, "not-a-clot".getBytes(StandardCharsets.US_ASCII));
                checkEq(0, rt.mountClots(List.of(corrupt)), "corrupt clot refused");
                check(rt.diagnostics().snapshot().stream().anyMatch(e -> "CLOT_MMET_READ_FAIL".equals(e.code())),
                    "CLOT_MMET_READ_FAIL recorded");

                // Missing MMET -> CLOT_MMET_MISSING (fail closed).
                Path noMmet = dir.resolve("no-mmet.clot");
                Files.write(noMmet, wrapBinAndOptionalMcntClot(null, buildMcnt(new String[] { "demo:x" })));
                checkEq(0, rt.mountClots(List.of(noMmet)), "missing MMET clot refused");
                check(rt.diagnostics().snapshot().stream().anyMatch(e -> "CLOT_MMET_MISSING".equals(e.code())),
                    "CLOT_MMET_MISSING recorded");

                // Malformed MMET (bad format version) -> CLOT_MMET_MISSING (fail closed).
                byte[] badMmetBin = buildMmetBinSection(HostAbi.MC_26_4_1, 0L);
                Xxh64.putLe32(badMmetBin, 36, 99);
                Path badMmet = dir.resolve("bad-mmet.clot");
                Files.write(badMmet, wrapBinAndOptionalMcntClot(badMmetBin, null));
                checkEq(0, rt.mountClots(List.of(badMmet)), "malformed MMET clot refused");

                // Malformed SECT_BIN_TABLES directory count -> CLOT_MMET_READ_FAIL (fail closed).
                byte[] badDir = new byte[16];
                Xxh64.putLe32(badDir, 0, 999);
                Path badDirClot = dir.resolve("bad-dir.clot");
                Files.write(badDirClot, wrapBinAndOptionalMcntClot(badDir, null));
                checkEq(0, rt.mountClots(List.of(badDirClot)), "malformed SECT_BIN_TABLES refused");
            } finally {
                System.setErr(prevErr);
            }

            // Clearing *Defs + McntDefs.clearItemDefs() when remounting a pack with no MCNT.
            Path withMcnt = dir.resolve("with-mcnt.clot");
            Files.write(withMcnt, wrapBinAndOptionalMcntClot(
                buildMmetBinSection(HostAbi.MC_26_4_1, 0x1234L),
                buildMcnt(new String[] { "demo:widget" })
            ));
            checkEq(1, rt.mountClots(List.of(withMcnt)), "mounted MCNT clot");
            check(rt.ensureContentLoaded() && rt.itemDefs().length == 1, "MCNT item loaded");
            check(McntDefs.getItemDef(0) != null, "McntDefs.ITEM_DEFS populated");
            String digestWithReq = rt.getVirtualPack().serverDataDigestHex();
            check(!"00000000000000000000000000000000".equals(digestWithReq), "mountClots updates VirtualPackV2 digest");

            Path noMcnt = dir.resolve("no-mcnt.clot");
            Files.write(noMcnt, wrapBinAndOptionalMcntClot(buildMmetBinSection(HostAbi.MC_26_4_1, 0L), null));
            checkEq(1, rt.mountClots(List.of(noMcnt)), "mounted no-MCNT clot");
            check(!rt.ensureContentLoaded() && !rt.hasContentDefs(), "no-MCNT clears hasContentDefs");
            checkEq(0, rt.itemDefs().length, "no-MCNT clears itemDefs");
            checkEq(0, rt.blockDefs().length, "no-MCNT clears blockDefs");
            checkEq(0, rt.entityDefs().length, "no-MCNT clears entityDefs");
            checkEq(0, rt.effectDefs().length, "no-MCNT clears effectDefs");
            checkEq(0, rt.soundDefs().length, "no-MCNT clears soundDefs");
            checkEq(0, rt.creativeTabDefs().length, "no-MCNT clears creativeTabDefs");
            check(McntDefs.getItemDef(0) == null, "no-MCNT clears McntDefs.ITEM_DEFS");
            check(rt.localBaselineClots().isEmpty(), "baseline stayed empty across subsequent mounts");
            long epBefore = rt.packEpoch();
            checkEq(epBefore + 1L, rt.bumpPackEpoch(), "bumpPackEpoch is strictly monotonic");
            checkEq(epBefore + 1L, rt.packEpoch(), "packEpoch matches bumpPackEpoch");

            // Also test loadContentDefsFromMountedClots clearing pre-existing effects when no MCNT present.
            rt.loadContentDefs(buildMcntWithEffects(new String[] { "demo:glow" }, new long[] { Xxh64.hash("demo:glow") }));
            checkEq(1, rt.effectDefs().length, "effect loaded");
            rt.loadContentDefsFromMountedClots();
            checkEq(0, rt.effectDefs().length, "loadContentDefsFromMountedClots clears stale effectDefs when no MCNT");

            // Non-empty baseline recorded on fresh runtime and kept immutable.
            HostCoreRuntime rtBase = new HostCoreRuntime(new MockBackend(), dir.resolve("game2"), HostAbi.MC_26_4_1, true, false, false);
            try {
                checkEq(1, rtBase.mountClots(List.of(withMcnt)), "rtBase initial mount");
                checkEq(List.of(withMcnt.toAbsolutePath()), rtBase.localBaselineClots(), "non-empty baseline recorded");
                rtBase.mountClots(List.of(noMcnt));
                checkEq(List.of(withMcnt.toAbsolutePath()), rtBase.localBaselineClots(), "non-empty baseline preserved");
            } finally {
                rtBase.shutdown();
            }

            // Reserved host channels blocked from mod registration/send/spoofing.
            for (String ch : List.of(PackSyncCodec.CHANNEL_PACK_SYNC, PackSyncCodec.CHANNEL_CFG_SYNC, PackSyncCodec.CHANNEL_XRAY)) {
                check(!rt.registerNetChannel(ch), "registerNetChannel blocks " + ch);
                check(!rt.isNetChannelAllowed(ch), "isNetChannelAllowed blocks " + ch);
                check(!rt.sendNetS2c(1L, ch, new byte[] { 1 }, 0, 1), "sendNetS2c blocks " + ch);
                check(!rt.decodeAndEnqueueRemotePayload(false, 1L, ch, new byte[] { 1 }), "decodeAndEnqueue blocks direct " + ch);
                byte[] spoofRaw = new byte[(int) HostAbi.PACKET_HEADER_BYTES + 1];
                HostCoreRuntime.putLe64(spoofRaw, 0, Xxh64.hash(ch));
                Xxh64.putLe32(spoofRaw, 12, 1);
                check(!rt.decodeAndEnqueueRemotePayload(false, 1L, McntDefs.CHANNEL_MARROW_RAW, spoofRaw),
                    "decodeAndEnqueue blocks marrow:raw spoof of " + ch);
            }

            // setControl / setControlBytes.
            checkThrowsIae(() -> rt.setControl("marrow.xray", "1"), "setControl rejects non-ctl key");
            checkThrowsIae(() -> rt.setControl("marrow.ctl.", "1"), "setControl rejects bare prefix");
            checkThrowsIae(() -> rt.setControlBytes("marrow.ctl.cfg.server_apply", new byte[HostCoreRuntime.MAX_CONTROL_BYTES + 1]),
                "setControlBytes rejects > 1 MiB");
            checkEq(0, rt.setControl("marrow.ctl.pack.swap_abort", ""), "setControl forwards");
            checkEq("", b.configs.get("marrow.ctl.pack.swap_abort"), "setControl value recorded");
            checkEq(0, rt.setControlBytes("marrow.ctl.cfg.server_apply", rawBin), "setControlBytes forwards");
            check(Arrays.equals(rawBin, b.configBytes.get("marrow.ctl.cfg.server_apply")), "setControlBytes raw bytes preserved");

            // session_state forwarding, dedup, mutual exclusion, reset on disconnect, and graceful unsupported.
            check(rt.publishSessionState(true, false), "session_state local_sp=1");
            checkEq("local_sp=1;remote=0", b.configs.get(HostCoreRuntime.CTL_SESSION_STATE), "session_state SP format");
            check(rt.isLocalSingleplayerSession() && !rt.isRemoteSession(), "session_state SP getters");
            int calls = b.setConfigCalls.get();
            check(rt.publishSessionState(true, false), "session_state dedup ok");
            checkEq(calls, b.setConfigCalls.get(), "session_state dedup skips setConfig");
            check(rt.publishSessionState(true, true), "session_state remote forces local_sp=0");
            checkEq("local_sp=0;remote=1", b.configs.get(HostCoreRuntime.CTL_SESSION_STATE), "session_state remote format");
            check(!rt.isLocalSingleplayerSession() && rt.isRemoteSession(), "session_state remote getters");
            rt.onDisconnect();
            checkEq("local_sp=0;remote=0", b.configs.get(HostCoreRuntime.CTL_SESSION_STATE), "onDisconnect clears session_state");
            b.rejectConfigKey = HostCoreRuntime.CTL_SESSION_STATE;
            b.rejectConfigRc = -2;
            check(!rt.publishSessionState(true, false), "unsupported session_state returns false without throwing");
            b.rejectConfigKey = null;
            check(rt.publishSessionState(true, false), "session_state retries cleanly after rejection clears");

            // VirtualPackV2.serverDataDigestHex() behavior.
            VirtualPackV2 vp = new VirtualPackV2(HostAbi.MC_26_4_1);
            String d0 = vp.serverDataDigestHex();
            checkEq("00000000000000000000000000000000", d0, "empty vpack digest");
            mountSingleVfsEntry(vp, 0, "data/demo/tags/item/a.json", "{\"values\":[]}");
            String d1 = vp.serverDataDigestHex();
            check(!d1.equals(d0), "data/ changes digest");
            check(d1 == vp.serverDataDigestHex(), "digest cached on IndexSnapshot");
            mountSingleVfsEntry(vp, 1, "assets/demo/lang/en_us.json", "{\"a\":\"b\"}");
            checkEq(d1, vp.serverDataDigestHex(), "assets/ does not change serverDataDigestHex");
            mountSingleVfsEntry(vp, 0, "data/demo/tags/item/a.json", "{\"values\":[\"minecraft:stone\"]}");
            check(!d1.equals(vp.serverDataDigestHex()), "modified data/ changes digest");
        } finally {
            rt.shutdown();
        }
        checkEq(-1, rt.setControl("marrow.ctl.pack.swap_abort", ""), "setControl after shutdown returns -1");
        checkEq(-1, rt.setControlBytes("marrow.ctl.cfg.server_apply", rawBin), "setControlBytes after shutdown returns -1");

        // 5. Immutable -Dmarrow.dev and -Dmarrow.dev.auto_confirm + host-only property blocking + older mock rc < 0.
        String prevDev = System.getProperty(HostCoreRuntime.PROP_DEV);
        String prevAuto = System.getProperty(HostCoreRuntime.PROP_DEV_AUTO_CONFIRM);
        try {
            System.setProperty(HostCoreRuntime.PROP_DEV, "true");
            System.setProperty(HostCoreRuntime.PROP_DEV_AUTO_CONFIRM, "1");
            MockBackend bDev = new MockBackend();
            HostCoreRuntime rtDev = new HostCoreRuntime(bDev, dir.resolve("dev-game"), HostAbi.MC_26_4_1, true, false, false);
            try {
                // Mutating system properties after construction must NOT affect rtDev.
                System.setProperty(HostCoreRuntime.PROP_DEV, "false");
                System.clearProperty(HostCoreRuntime.PROP_DEV_AUTO_CONFIRM);
                check(rtDev.isDevMode() && rtDev.isDevAutoConfirm(), "dev flags immutable after startup");
                check(rtDev.init(0L), "dev runtime init");
                checkEq("dev=1;auto_confirm=1", bDev.configs.get(HostCoreRuntime.CTL_DEV_FLAGS),
                    "forwarded dev_flags reflects startup values");
                int before = bDev.setConfigCalls.get();
                check(rtDev.publishDevFlags(), "publishDevFlags idempotent");
                checkEq(before, bDev.setConfigCalls.get(), "publishDevFlags sends only once");

                java.util.Properties props = new java.util.Properties();
                props.setProperty("marrow.dev", "true");
                props.setProperty("marrow.dev.auto_confirm", "true");
                props.setProperty("marrow.cli", dir.resolve("marrow.exe").toString());
                props.setProperty("marrow.registry", "https://marrowmc.com/registry/v1");
                props.setProperty("marrow.allow-source-mods", "false");
                props.setProperty("marrow.packsync.auto", "decline");
                props.setProperty("marrow.server.manifest", "manifest.json");
                props.setProperty("marrow.ctl.dev_flags", "dev=1;auto_confirm=1");
                java.io.PrintStream pe = System.err;
                ByteArrayOutputStream eb = new ByteArrayOutputStream();
                System.setErr(new java.io.PrintStream(eb, true, StandardCharsets.UTF_8));
                try {
                    rtDev.forwardSystemProperties(props);
                } finally {
                    System.setErr(pe);
                }
                String warnText = eb.toString(StandardCharsets.UTF_8);
                check(!bDev.configs.containsKey("dev") && !bDev.configs.containsKey("dev.auto_confirm")
                    && !bDev.configs.containsKey("ctl.dev_flags") && !bDev.configs.containsKey("cli"),
                    "host-only dev/ctl/cli props never forwarded");
                checkEq(1, countOccurrences(warnText, "IGNORED_PROPERTY"),
                    "only marrow.ctl.dev_flags triggers IGNORED_PROPERTY: " + warnText);
                check(warnText.contains("marrow.ctl.dev_flags"), "IGNORED_PROPERTY names marrow.ctl.dev_flags");
            } finally {
                rtDev.shutdown();
            }

            // Older mock rejecting marrow.ctl.dev_flags does not fail init().
            System.clearProperty(HostCoreRuntime.PROP_DEV);
            System.clearProperty(HostCoreRuntime.PROP_DEV_AUTO_CONFIRM);
            MockBackend bOld = new MockBackend();
            bOld.rejectConfigKey = HostCoreRuntime.CTL_DEV_FLAGS;
            bOld.rejectConfigRc = -2;
            HostCoreRuntime rtOld = new HostCoreRuntime(bOld, dir.resolve("old-game"), HostAbi.MC_26_4_1, true, false, true);
            try {
                System.setProperty(HostCoreRuntime.PROP_DEV, "true");
                check(!rtOld.isDevMode(), "false dev flag cannot be flipped true after startup");
                check(rtOld.init(0L), "init succeeds when older mock rejects dev_flags");
                check(rtOld.publishSessionState(true, true), "dedicated server accepts session_state");
                checkEq("local_sp=0;remote=0", bOld.configs.get(HostCoreRuntime.CTL_SESSION_STATE),
                    "dedicated server forces local_sp=0;remote=0");
            } finally {
                rtOld.shutdown();
            }
        } finally {
            if (prevDev != null) System.setProperty(HostCoreRuntime.PROP_DEV, prevDev);
            else System.clearProperty(HostCoreRuntime.PROP_DEV);
            if (prevAuto != null) System.setProperty(HostCoreRuntime.PROP_DEV_AUTO_CONFIRM, prevAuto);
            else System.clearProperty(HostCoreRuntime.PROP_DEV_AUTO_CONFIRM);
        }

        // 6. resolveMarrowCli: -Dmarrow.cli -> <dllDir>/marrow(.exe) -> <dllDir>/../bin/marrow(.exe) -> null.
        Path cliRoot = Files.createDirectories(dir.resolve("cli-root"));
        Path libDir = Files.createDirectories(cliRoot.resolve("lib"));
        Path binDir = Files.createDirectories(cliRoot.resolve("bin"));
        Path gameDir = Files.createDirectories(dir.resolve("cli-game"));
        Path dll = Files.writeString(libDir.resolve("marrow.dll"), "dll");
        Path gameDecoyWin = Files.writeString(gameDir.resolve("marrow.exe"), "decoy");
        Path gameDecoyUnix = Files.writeString(gameDir.resolve("marrow"), "decoy");
        gameDecoyWin.toFile().setExecutable(true);
        gameDecoyUnix.toFile().setExecutable(true);

        check(HostCoreRuntime.resolveMarrowCli(null, null, true) == null, "CLI null when no prop and no dll");
        check(HostCoreRuntime.resolveMarrowCli(null, dll, true) == null, "CLI null when absent (never PATH/gameDir)");
        check(HostCoreRuntime.resolveMarrowCli(null, dll, false) == null, "CLI unix null when absent");

        // ../bin candidate.
        Path binWin = Files.writeString(binDir.resolve("marrow.exe"), "bin");
        Path binUnix = Files.writeString(binDir.resolve("marrow"), "bin");
        binUnix.toFile().setExecutable(true);
        checkEq(binWin.toAbsolutePath().normalize(), HostCoreRuntime.resolveMarrowCli(null, dll, true), "CLI ../bin win");
        checkEq(binUnix.toAbsolutePath().normalize(), HostCoreRuntime.resolveMarrowCli(null, dll, false), "CLI ../bin unix");

        // Sibling beats ../bin.
        Path sibWin = Files.writeString(libDir.resolve("marrow.exe"), "sib");
        Path sibUnix = Files.writeString(libDir.resolve("marrow"), "sib");
        sibUnix.toFile().setExecutable(true);
        checkEq(sibWin.toAbsolutePath().normalize(), HostCoreRuntime.resolveMarrowCli(null, dll, true), "CLI sibling win");
        checkEq(sibUnix.toAbsolutePath().normalize(), HostCoreRuntime.resolveMarrowCli(null, dll, false), "CLI sibling unix");

        // Explicit -Dmarrow.cli beats sibling; missing, directory, or relative fails closed (no fallback!).
        Path explicit = Files.writeString(dir.resolve("custom-marrow.exe"), "exp");
        explicit.toFile().setExecutable(true);
        checkEq(explicit.toAbsolutePath().normalize(),
            HostCoreRuntime.resolveMarrowCli(explicit.toAbsolutePath().toString(), dll, true), "CLI explicit wins");
        check(HostCoreRuntime.resolveMarrowCli(dir.resolve("missing.exe").toAbsolutePath().toString(), dll, true) == null,
            "CLI explicit missing fails closed");
        check(HostCoreRuntime.resolveMarrowCli(libDir.toAbsolutePath().toString(), dll, true) == null,
            "CLI explicit directory fails closed");
        check(HostCoreRuntime.resolveMarrowCli("marrow.exe", dll, true) == null,
            "CLI explicit relative path fails closed");

        // Instance resolveMarrowCli ignores gameDir decoy.
        String prevCli = System.getProperty(HostCoreRuntime.PROP_CLI);
        System.clearProperty(HostCoreRuntime.PROP_CLI);
        HostCoreRuntime rtCli = new HostCoreRuntime(new MockBackend(), gameDir, HostAbi.MC_26_4_1, true, false, false);
        try {
            check(rtCli.resolveMarrowCli() == null, "instance resolveMarrowCli ignores gameDir decoy");
            rtCli.setNativeLibraryPath(dll);
            Path resolved = rtCli.resolveMarrowCli();
            check(resolved != null && resolved.getParent().equals(libDir.toAbsolutePath().normalize()),
                "instance resolveMarrowCli finds sibling of bound native library");
        } finally {
            rtCli.shutdown();
            if (prevCli != null) System.setProperty(HostCoreRuntime.PROP_CLI, prevCli);
        }
    }

    private static void deleteRecursive(Path root) throws IOException {
        if (root == null || !Files.exists(root)) return;
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }
            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}