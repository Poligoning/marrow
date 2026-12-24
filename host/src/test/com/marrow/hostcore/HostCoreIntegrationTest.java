package com.marrow.hostcore;

import com.marrow.bridge.MarrowBridge;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Array;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * End-to-end pure Java 8 integration test exercising {@link HostCoreRuntime} and
 * {@link HostCoreAgent} alongside all {@code hostcore} components against a mock
 * {@link NativeBackend}.
 */
public final class HostCoreIntegrationTest {
    private static int checks;

    private HostCoreIntegrationTest() {}

    /** Public static hook sink invoked by bytecode transformed via {@link HostCoreAgent.CoreClassTransformer}. */
    public static final class HookSink {
        public static final AtomicInteger headCalls = new AtomicInteger();
        public static final AtomicInteger tailCalls = new AtomicInteger();
        public static final AtomicInteger lastArg = new AtomicInteger();
        public static volatile boolean vetoNext;

        public static void reset() {
            headCalls.set(0);
            tailCalls.set(0);
            lastArg.set(0);
            vetoNext = false;
        }

        public static void onHead(Object self, int x) {
            headCalls.incrementAndGet();
            lastArg.set(x);
        }

        public static boolean onVeto(Object self, int x) {
            return vetoNext;
        }

        public static void onTail(Object self, int x) {
            tailCalls.incrementAndGet();
        }
    }

    public static void main(String[] args) throws Exception {
        Path tmpRoot = Files.createTempDirectory("marrow-hostcore-it-");
        try {
            testParseMcVersion();
            testAbiAndSchemaVerification(tmpRoot);
            testSystemPropertyForwarding(tmpRoot);
            testNativeDiagRing(tmpRoot);
            testDiagnosticsReachAgentState(tmpRoot);
            testWorldEventGateAndBlockEvents(tmpRoot);
            testInputRenderAndCameraOverride(tmpRoot);
            testBridgeWiringAndShutdown(tmpRoot);
            testConcurrentDualDomainRings(tmpRoot);
            testAgentSelfTest();
            testClientTickPollControlGating(tmpRoot);
            testEnsureServerInitializedAndContentLoaded(tmpRoot);
            testHostFlagsAndCapsComposition(tmpRoot);
            testBlockEventDimensionIsolation(tmpRoot);
            testCmdOpenScreenRoutingAndValidation(tmpRoot);
            testInventoryMirrorNoPreCommitOnReject(tmpRoot);
            testPlayerInvHighBitMetaIdAndPortListener();
            testMarrowBridgeAdditiveTrampolines();
            System.out.println("[HostCoreIntegrationTest] ALL PASS (" + checks + " checks)");
        } finally {
            deleteRecursive(tmpRoot);
        }
    }

    private static void testParseMcVersion() {
        checkEq(HostAbi.MC_1_7_10, HostCoreAgent.parseMcVersion("1.7.10"), "mc 1.7.10");
        checkEq(HostAbi.MC_1_21_1, HostCoreAgent.parseMcVersion("1.21.1"), "mc 1.21.1");
        checkEq(HostAbi.MC_26_1_2, HostCoreAgent.parseMcVersion("26.1.2"), "mc 26.1.2");
        checkEq(HostAbi.MC_26_4_1, HostCoreAgent.parseMcVersion(null), "mc null default");
        checkEq(12004, HostCoreAgent.parseMcVersion("1.20.4"), "mc 1.20.4");
        checkEq(260100, HostCoreAgent.parseMcVersion("260100"), "mc numeric");
        expectThrows(IllegalArgumentException.class, "bad mc", new ThrowingRunnable() {
            @Override public void run() { HostCoreAgent.parseMcVersion("not-a-version"); }
        });
    }

    private static void testAbiAndSchemaVerification(Path tmp) {
        // 1. Mismatched ABI version fails loudly.
        MockBackend badAbi = new MockBackend();
        badAbi.abiVer = 2;
        final HostCoreRuntime rtBadAbi = new HostCoreRuntime(badAbi, tmp.resolve("g1"), HostAbi.MC_1_21_1, true, false, false);
        expectThrows(IllegalStateException.class, "abi mismatch", new ThrowingRunnable() {
            @Override public void run() { rtBadAbi.init(); }
        });
        check(hasDiagCode(rtBadAbi.diagnostics(), "ABI_VERSION_MISMATCH"), "diag ABI_VERSION_MISMATCH");
        check(!rtBadAbi.isInitialized(), "not initialized after abi mismatch");
        rtBadAbi.shutdown();

        // 2. Mismatched native schema hash fails loudly.
        MockBackend badHash = new MockBackend();
        badHash.schemaHash = HostAbi.ABI_SCHEMA_HASH ^ 0xFFL;
        final HostCoreRuntime rtBadHash = new HostCoreRuntime(badHash, tmp.resolve("g2"), HostAbi.MC_26_1_2, true, false, false);
        expectThrows(IllegalStateException.class, "schema hash mismatch", new ThrowingRunnable() {
            @Override public void run() { rtBadHash.init(); }
        });
        check(hasDiagCode(rtBadHash.diagnostics(), "ABI_SCHEMA_MISMATCH"), "diag ABI_SCHEMA_MISMATCH");
        rtBadHash.shutdown();

        // 3. Explicit schema hash mismatch fails loudly.
        MockBackend good = new MockBackend();
        final HostCoreRuntime rtExp = new HostCoreRuntime(good, tmp.resolve("g3"), HostAbi.MC_26_1_2, true, false, false);
        expectThrows(IllegalStateException.class, "explicit schema mismatch", new ThrowingRunnable() {
            @Override public void run() { rtExp.init(0L, HostAbi.ABI_SCHEMA_HASH ^ 1L); }
        });
        rtExp.shutdown();

        // 4. Unavailable schema query fails when strict=true, warns when strict=false.
        MockBackend noQuery = new MockBackend();
        noQuery.reportSchemaHash = false;
        final HostCoreRuntime rtStrict = new HostCoreRuntime(noQuery, tmp.resolve("g4"), HostAbi.MC_26_1_2, true, false, false);
        rtStrict.setStrictSchemaHash(true);
        expectThrows(IllegalStateException.class, "strict missing schema query", new ThrowingRunnable() {
            @Override public void run() { rtStrict.init(); }
        });
        rtStrict.shutdown();

        MockBackend noQueryRelaxed = new MockBackend();
        noQueryRelaxed.reportSchemaHash = false;
        HostCoreRuntime rtRelaxed = new HostCoreRuntime(noQueryRelaxed, tmp.resolve("g5"), HostAbi.MC_26_1_2, true, false, false);
        check(rtRelaxed.init(), "relaxed init succeeds");
        check(hasDiagCode(rtRelaxed.diagnostics(), "ABI_SCHEMA_UNAVAILABLE"), "diag ABI_SCHEMA_UNAVAILABLE");
        rtRelaxed.shutdown();

        // 5. Valid ABI + matching schema hash populates HostFrame and 5 rings.
        MockBackend ok = new MockBackend();
        HostCoreRuntime rt = new HostCoreRuntime(ok, tmp.resolve("g6"), HostAbi.MC_1_21_1, true, true, false);
        checkEq(HostAbi.HOST_FRAME_BYTES, rt.hostFrame().byteSize(), "hostFrame 4096 B");
        checkEq(0L, rt.hostFrame().address() & (HostAbi.ALIGNMENT - 1L), "hostFrame 128-byte aligned");
        checkEq(HostAbi.FRAME_MAGIC, rt.hostFrame().getInt(HostAbi.HF_MAGIC), "MRW1 magic");
        checkEq(HostAbi.ABI_VERSION, rt.hostFrame().getInt(HostAbi.HF_ABI_VERSION), "abi_version");
        checkEq(HostAbi.MC_1_21_1, rt.hostFrame().getInt(HostAbi.HF_MC_VERSION_ID), "mc_version");
        checkEq(rt.rings().clientEvent.address(), rt.hostFrame().getLong(HostAbi.HF_CLIENT_EVENT_RING_ADDR), "ce addr");
        checkEq(rt.rings().serverEvent.address(), rt.hostFrame().getLong(HostAbi.HF_SERVER_EVENT_RING_ADDR), "se addr");
        checkEq(rt.rings().clientCmd.address(), rt.hostFrame().getLong(HostAbi.HF_CLIENT_CMD_RING_ADDR), "cc addr");
        checkEq(rt.rings().serverCmd.address(), rt.hostFrame().getLong(HostAbi.HF_SERVER_CMD_RING_ADDR), "sc addr");
        checkEq(rt.rings().diag.address(), rt.hostFrame().getLong(HostAbi.HF_DIAG_RING_ADDR), "dg addr");
        check(rt.init(0x1234L), "valid init");
        checkEq(0x1234L, ok.lastGlLoader, "glLoader forwarded");
        rt.shutdown();
    }

    private static void testSystemPropertyForwarding(Path tmp) {
        MockBackend backend = new MockBackend();
        Path gameDir = tmp.resolve("game-cfg");
        Path worldDir = tmp.resolve("world-cfg");
        HostCoreRuntime rt = new HostCoreRuntime(backend, gameDir, HostAbi.MC_26_1_2, true, true, false);
        Properties props = new Properties();
        props.setProperty("marrow.perf.enabled", "true");
        props.setProperty("marrow.perf.idle", "false");
        props.setProperty("marrow.bloodstream.pack", "0");
        props.setProperty("marrow.vessel.lazy_dfu", "true");
        props.setProperty("marrow.agent", "true");
        props.setProperty("marrow.agent.port", "3870");
        props.setProperty("marrow.agent.prot", "3871");
        props.setProperty("marrow.headless", "true");
        props.setProperty("marrow.world_dir", worldDir.toString());
        props.setProperty("marrow.untracked", "skip-me");
        props.setProperty("other.prop", "skip-me-too");

        PrintStream origErr = System.err;
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int sent;
        System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
        try {
            sent = rt.forwardSystemProperties(props);
        } finally {
            System.setErr(origErr);
        }
        String errText = errBuf.toString(StandardCharsets.UTF_8);
        int expectedSent = backend.configs.containsKey("marrow_home") ? 10 : 9;
        checkEq(expectedSent, sent, "forwarded config keys (game_dir + optional marrow_home + 8 marrow.*)");
        checkEq(gameDir.toAbsolutePath().toString(), backend.configs.get("game_dir"), "game_dir");
        checkEq("true", backend.configs.get("perf.enabled"), "perf.enabled");
        checkEq("false", backend.configs.get("perf.idle"), "perf.idle");
        checkEq("0", backend.configs.get("bloodstream.pack"), "bloodstream.pack");
        checkEq("true", backend.configs.get("vessel.lazy_dfu"), "vessel.lazy_dfu");
        checkEq("true", backend.configs.get("agent"), "agent");
        checkEq("3870", backend.configs.get("agent_port"), "marrow.agent.port mapped to agent_port");
        check(!backend.configs.containsKey("agent.port"), "agent.port not forwarded directly");
        check(!backend.configs.containsKey("agent.prot"), "agent.prot typo not forwarded");
        checkEq("true", backend.configs.get("headless"), "headless");
        checkEq(worldDir.toString(), backend.configs.get("world_dir"), "world_dir");
        check(!backend.configs.containsKey("untracked"), "untracked not forwarded");
        check(hasDiagCode(rt.diagnostics(), "IGNORED_PROPERTY"), "IGNORED_PROPERTY recorded");
        check(errText.contains("[Marrow] WARN: IGNORED_PROPERTY:") && errText.contains("marrow.agent.prot"),
            "stderr warns on marrow.agent.prot: " + errText);
        check(errText.contains("marrow.untracked"), "stderr warns on marrow.untracked: " + errText);
        check(!errText.contains("other.prop"), "stderr ignores non-marrow property: " + errText);
        checkEq(worldDir.toAbsolutePath(), rt.worldDir(), "runtime worldDir updated");
        rt.shutdown();

        // Boundary valid agent ports: 0 (ephemeral), 65535, and trimmed whitespace.
        String[][] validPorts = new String[][] { { "0", "0" }, { "65535", "65535" }, { " 4000 ", "4000" } };
        for (int i = 0; i < validPorts.length; i++) {
            MockBackend b = new MockBackend();
            HostCoreRuntime r = new HostCoreRuntime(b, tmp.resolve("game-port-ok-" + i), HostAbi.MC_26_4_1, true, true, false);
            Properties p = new Properties();
            p.setProperty("marrow.agent.port", validPorts[i][0]);
            r.forwardSystemProperties(p);
            checkEq(validPorts[i][1], b.configs.get("agent_port"), "valid agent_port " + validPorts[i][0]);
            check(!hasDiagCode(r.diagnostics(), "CONFIG_BAD_AGENT_PORT"), "no CONFIG_BAD_AGENT_PORT for " + validPorts[i][0]);
            check(!hasDiagCode(r.diagnostics(), "IGNORED_PROPERTY"), "no IGNORED_PROPERTY for " + validPorts[i][0]);
            r.shutdown();
        }

        // Invalid agent ports are rejected loudly and never forwarded.
        String[] badPorts = new String[] { "", "   ", "-1", "+80", "65536", "999999999999", "abc", "80a" };
        for (int i = 0; i < badPorts.length; i++) {
            MockBackend b = new MockBackend();
            HostCoreRuntime r = new HostCoreRuntime(b, tmp.resolve("game-port-bad-" + i), HostAbi.MC_26_4_1, true, true, false);
            Properties p = new Properties();
            p.setProperty("marrow.agent.port", badPorts[i]);
            ByteArrayOutputStream badErr = new ByteArrayOutputStream();
            System.setErr(new PrintStream(badErr, true, StandardCharsets.UTF_8));
            try {
                r.forwardSystemProperties(p);
            } finally {
                System.setErr(origErr);
            }
            String badText = badErr.toString(StandardCharsets.UTF_8);
            check(!b.configs.containsKey("agent_port"), "invalid agent_port rejected: " + badPorts[i]);
            check(!b.configs.containsKey("agent.port"), "invalid agent.port not forwarded: " + badPorts[i]);
            check(hasDiagCode(r.diagnostics(), "CONFIG_BAD_AGENT_PORT"), "CONFIG_BAD_AGENT_PORT for " + badPorts[i]);
            check(!hasDiagCode(r.diagnostics(), "IGNORED_PROPERTY"), "no IGNORED_PROPERTY for invalid port " + badPorts[i]);
            check(badText.contains("[Marrow] ERROR: CONFIG_BAD_AGENT_PORT:"), "stderr error for " + badPorts[i]);
            r.shutdown();
        }

        // Known host-only marrow.* properties must not emit IGNORED_PROPERTY warnings.
        MockBackend hostOnlyBackend = new MockBackend();
        HostCoreRuntime hostOnlyRt = new HostCoreRuntime(hostOnlyBackend, tmp.resolve("game-host-only"), HostAbi.MC_26_4_1, true, true, false);
        Properties hostOnly = new Properties();
        hostOnly.setProperty("marrow.abi.strict", "true");
        hostOnly.setProperty("marrow.allowWorldDowngrade", "false");
        hostOnly.setProperty("marrow.backend", "ffm");
        hostOnly.setProperty("marrow.clot", "pack.clot");
        hostOnly.setProperty("marrow.dll", "marrow.dll");
        hostOnly.setProperty("marrow.gamedir", gameDir.toString());
        hostOnly.setProperty("marrow.handshakeTimeoutTicks", "200");
        hostOnly.setProperty("marrow.home", tmp.resolve("mh").toString());
        hostOnly.setProperty("marrow.log.level", "warn");
        hostOnly.setProperty("marrow.mc", "26.4.1");
        hostOnly.setProperty("marrow.mcpt", "a.mcpt");
        hostOnly.setProperty("marrow.metal", "false");
        hostOnly.setProperty("marrow.mvmap", "a.mvmap");
        hostOnly.setProperty("marrow.server", "false");
        ByteArrayOutputStream hoErr = new ByteArrayOutputStream();
        System.setErr(new PrintStream(hoErr, true, StandardCharsets.UTF_8));
        try {
            hostOnlyRt.forwardSystemProperties(hostOnly);
        } finally {
            System.setErr(origErr);
        }
        check(!hasDiagCode(hostOnlyRt.diagnostics(), "IGNORED_PROPERTY"), "known host-only props stay quiet");
        check(!hoErr.toString(StandardCharsets.UTF_8).contains("[Marrow] WARN:"), "no stderr warn for known host-only props");
        hostOnlyRt.shutdown();

        // marrow.cache.max_mb and marrow.cache.mod.<id>.max_mb forward cleanly; invalid/unknown cache.* stay blocked.
        MockBackend cacheBackend = new MockBackend();
        HostCoreRuntime cacheRt = new HostCoreRuntime(cacheBackend, tmp.resolve("game-cache-cfg"), HostAbi.MC_26_4_1, true, true, false);
        Properties cacheProps = new Properties();
        cacheProps.setProperty("marrow.cache.max_mb", "8192");
        cacheProps.setProperty("marrow.cache.mod.distant_lod-1.max_mb", "2048");
        cacheProps.setProperty("marrow.cache.dir", "/tmp/evil");
        cacheProps.setProperty("marrow.cache.mod.BadId.max_mb", "10");
        cacheProps.setProperty("marrow.cache.mod.marrow.max_mb", "10");
        ByteArrayOutputStream cErr = new ByteArrayOutputStream();
        System.setErr(new PrintStream(cErr, true, StandardCharsets.UTF_8));
        try {
            cacheRt.forwardSystemProperties(cacheProps);
        } finally {
            System.setErr(origErr);
        }
        String cErrText = cErr.toString(StandardCharsets.UTF_8);
        checkEq("8192", cacheBackend.configs.get("cache.max_mb"), "marrow.cache.max_mb forwarded");
        checkEq("2048", cacheBackend.configs.get("cache.mod.distant_lod-1.max_mb"), "per-mod cache quota forwarded");
        check(!cacheBackend.configs.containsKey("cache.dir"), "marrow.cache.dir blocked");
        check(!cacheBackend.configs.containsKey("cache.mod.BadId.max_mb"), "invalid mod id blocked");
        check(!cacheBackend.configs.containsKey("cache.mod.marrow.max_mb"), "reserved marrow mod id blocked");
        check(!cErrText.contains("marrow.cache.max_mb"), "no warning for marrow.cache.max_mb");
        check(!cErrText.contains("distant_lod-1"), "no warning for valid per-mod cache quota");
        check(cErrText.contains("marrow.cache.dir"), "warning for blocked marrow.cache.dir");
        cacheRt.shutdown();

        // AGENT_PORT_FALLBACK pushed into the native diag ring is drained during init and echoed to stderr.
        MockBackend fbBackend = new MockBackend();
        HostCoreRuntime fbRt = new HostCoreRuntime(fbBackend, tmp.resolve("game-port-fb"), HostAbi.MC_26_4_1, true, true, false);
        byte[] fbRec = HostCoreRuntime.encodeNativeDiagRecord(
            HostDiagRing.Severity.WARN,
            -1,
            "AGENT_PORT_FALLBACK",
            "requested agent port 127.0.0.1:3870 was unavailable; bound to 127.0.0.1:41234 instead"
        );
        check(fbRt.rings().diag.tryPush(fbRec), "push AGENT_PORT_FALLBACK diag");
        ByteArrayOutputStream fbErr = new ByteArrayOutputStream();
        System.setErr(new PrintStream(fbErr, true, StandardCharsets.UTF_8));
        try {
            check(fbRt.init(), "init drains AGENT_PORT_FALLBACK");
        } finally {
            System.setErr(origErr);
        }
        String fbText = fbErr.toString(StandardCharsets.UTF_8);
        check(hasDiagCode(fbRt.diagnostics(), "AGENT_PORT_FALLBACK"), "AGENT_PORT_FALLBACK drained on init");
        check(fbText.contains("[Marrow] WARN: AGENT_PORT_FALLBACK:") && fbText.contains("3870") && fbText.contains("41234"),
            "AGENT_PORT_FALLBACK echoed to stderr: " + fbText);
        fbRt.shutdown();
    }

    private static void testNativeDiagRing(Path tmp) {
        MockBackend backend = new MockBackend();
        HostCoreRuntime rt = new HostCoreRuntime(backend, tmp.resolve("diag"), HostAbi.MC_26_1_2, true, false, false);
        byte[] structured = HostCoreRuntime.encodeNativeDiagRecord(HostDiagRing.Severity.ERROR, 3, "MOD_OOM", "arena full");
        byte[] raw = "plain native notice".getBytes(StandardCharsets.UTF_8);
        check(rt.rings().diag.tryPush(structured), "push structured diag");
        check(rt.rings().diag.tryPush(raw), "push raw diag");
        rt.onClientTick();
        check(hasDiagCode(rt.diagnostics(), "MOD_OOM"), "structured native diag drained");
        check(hasDiagCode(rt.diagnostics(), "NATIVE_DIAG"), "raw native diag drained");
        check(rt.diagnostics().toJson().contains("\"MOD_OOM\""), "diag JSON contains code");
        rt.shutdown();
    }

    private static void testDiagnosticsReachAgentState(Path tmp) {
        MockBackend backend = new MockBackend();
        HostCoreRuntime rt = new HostCoreRuntime(backend, tmp.resolve("diag-state"), HostAbi.MC_26_1_2, true, true, false);
        rt.init();
        rt.diagnostics().info("QUIET", "routine detail");
        rt.diagnostics().warn("CLOT_MISSING", "first \"pack\"");
        rt.diagnostics().warn("CLOT_MISSING", "second pack");
        check(rt.rings().diag.tryPush(
            HostCoreRuntime.encodeNativeDiagRecord(HostDiagRing.Severity.ERROR, 3, "MOD_OOM", "arena full")
        ), "push native diag");
        rt.onClientTick();

        String published = String.valueOf(backend.configs.get("host.diag"));
        check(published.startsWith("[{\"severity\":\"ERROR\",\"code\":\"MOD_OOM\",\"mod_slot\":3,\"message\":\"arena full\"},"
            + "{\"severity\":\"WARN\",\"code\":\"CLOT_MISSING\",\"mod_slot\":-1,\"message\":\"second pack\"}"),
            "newest problem first, one per code: " + published);
        check(!published.contains("QUIET"), "INFO entries stay in the ring: " + published);

        backend.configs.remove("host.diag");
        rt.onClientTick();
        check(!backend.configs.containsKey("host.diag"), "an unchanged ring is not published again");
        rt.shutdown();
    }

    private static void testWorldEventGateAndBlockEvents(Path tmp) {
        MockBackend backend = new MockBackend();
        backend.hooksMask = HostAbi.HOOK_BLOCK_INTERACT | HostAbi.HOOK_BLOCK_BREAK;
        backend.nextOutFlags = HostAbi.OUT_CANCEL_INTERACT;
        HostCoreRuntime rt = new HostCoreRuntime(backend, tmp.resolve("evt"), HostAbi.MC_1_21_1, true, false, false);
        rt.init();

        // Client-side dropped.
        int cOut = rt.onBlockEvent(true, false, WorldEventGate.EV_BLOCK_INTERACT, 1L, 0, 1, 2, 3, 1, null, 0, false, null);
        checkEq(0, cOut, "client block event returns 0");
        checkEq(1L, rt.worldEventGate().droppedClientCount(), "client dropped count");
        check(rt.rings().serverEvent.isEmpty(), "no event pushed for client");

        // Server-side accepted and dispatched.
        int sOut = rt.onBlockEvent(false, false, WorldEventGate.EV_BLOCK_INTERACT, 1L, 0,
            WorldEventGate.packBlockPos(1, 2, 3), 1, 77, 2, 0, true, null);
        checkEq(HostAbi.OUT_CANCEL_INTERACT, sOut, "server block event returns veto");
        check(!rt.rings().serverEvent.isEmpty(), "server event pushed");
        check(rt.rings().clientEvent.isEmpty(), "client event ring untouched");
        byte[] ev = rt.rings().serverEvent.tryPop();
        checkEq(16, ev.length, "16-byte EventRecord");
        checkEq(WorldEventGate.EV_BLOCK_INTERACT, HostCoreRuntime.readU16Le(ev, 0), "EV_BLOCK_INTERACT kind");

        // Duplicate in same tick suppressed.
        int dup = rt.onBlockEvent(false, false, WorldEventGate.EV_BLOCK_INTERACT, 1L, 0,
            WorldEventGate.packBlockPos(1, 2, 3), 1, 77, 2, 0, true, null);
        checkEq(0, dup, "duplicate returns 0");
        checkEq(1L, rt.worldEventGate().droppedDedupCount(), "dedup dropped count");

        // Passive removal inside player destroy suppressed.
        rt.worldEventGate().enterPlayerDestroy();
        rt.onBlockEvent(false, true, WorldEventGate.EV_BLOCK_BREAK, 1L, 0,
            WorldEventGate.packBlockPos(4, 5, 6), 0, 77, 0, 0, false, null);
        rt.worldEventGate().exitPlayerDestroy();
        checkEq(1L, rt.worldEventGate().droppedPassiveCount(), "passive dropped count");

        // Next server tick accepts again.
        rt.onServerTick();
        int nextOut = rt.onBlockEvent(false, false, WorldEventGate.EV_BLOCK_INTERACT, 1L, 0,
            WorldEventGate.packBlockPos(1, 2, 3), 1, 77, 2, 0, true, null);
        checkEq(HostAbi.OUT_CANCEL_INTERACT, nextOut, "next tick accepted");
        rt.shutdown();
    }

    private static void testInputRenderAndCameraOverride(Path tmp) {
        MockBackend backend = new MockBackend();
        backend.hooksMask = HostAbi.HOOK_FRAME_BEGIN | HostAbi.HOOK_WORLD_POST | HostAbi.HOOK_HUD_2D;
        HostCoreRuntime rt = new HostCoreRuntime(backend, tmp.resolve("ren"), HostAbi.MC_26_1_2, true, false, false);
        rt.init();

        rt.inputNormalizer().updateGlfwViewport(2560, 1440, 1280, 720, 0);
        rt.inputNormalizer().updateGlfwMouse(640.0, 360.0);
        rt.inputNormalizer().setKeyMods(true, false, false, false);
        rt.renderFrameSync().setTargets(3, 11, 12);
        rt.renderFrameSync().setCamera(10.0, 64.0, -30.0, 90.0f, 0.0f);

        backend.onDispatch = new MockBackend.DispatchCallback() {
            @Override
            public int onDispatch(OffHeapRegion frame, long hookBit) {
                if (hookBit == HostAbi.HOOK_FRAME_BEGIN) {
                    frame.putInt(HostAbi.HF_OUT_FREECAM_ACTIVE, 1);
                    frame.putFloat(HostAbi.HF_OUT_FOV_SCALE, 0.5f);
                    frame.putDouble(HostAbi.HF_OUT_FREECAM_POS, 100.0);
                    frame.putDouble(HostAbi.HF_OUT_FREECAM_POS + 8, 75.0);
                    frame.putDouble(HostAbi.HF_OUT_FREECAM_POS + 16, -200.0);
                    frame.putFloat(HostAbi.HF_OUT_FREECAM_YAW_PITCH, 45.0f);
                    frame.putFloat(HostAbi.HF_OUT_FREECAM_YAW_PITCH + 4, -15.0f);
                    return HostAbi.OUT_CAMERA_OVERRIDE;
                }
                if (hookBit == HostAbi.HOOK_WORLD_POST) {
                    frame.putInt(HostAbi.HF_OUT_FLAGS, 0);
                    frame.putInt(HostAbi.HF_OUT_FREECAM_ACTIVE, 0);
                }
                return 0;
            }
        };

        rt.onFrameBegin();
        checkEq(2560, rt.hostFrame().getInt(HostAbi.HF_FB_WIDTH), "fb_width flushed");
        checkEq(1280.0f, rt.hostFrame().getFloat(HostAbi.HF_MOUSE_X), "mouse_x scaled to physical");
        check(rt.renderFrameSync().isCameraOverrideActive(), "camera override active");
        checkEq(100.0, rt.renderFrameSync().getCamX(), "freecam x");
        checkEq(75.0, rt.renderFrameSync().getCamY(), "freecam y");
        checkEq(-200.0, rt.renderFrameSync().getCamZ(), "freecam z");
        checkEq(0.5f, rt.renderFrameSync().getFovScale(), "fov scale");

        rt.onWorldPost();
        check(!rt.renderFrameSync().isCameraOverrideActive(), "camera override cleared");

        rt.onHud2d(0.75f);
        checkEq(0.75f, rt.hostFrame().getFloat(HostAbi.HF_PARTIAL_TICK), "partialTick written");
        rt.shutdown();
    }

    private static void testBridgeWiringAndShutdown(Path tmp) {
        MockBackend backend = new MockBackend();
        backend.hooksMask = HostAbi.HOOK_CLIENT_TICK | HostAbi.HOOK_SERVER_TICK | HostAbi.HOOK_SHUTDOWN;
        HostCoreRuntime rt = new HostCoreRuntime(backend, tmp.resolve("bridge"), HostAbi.MC_26_1_2, true, false, false);
        rt.installIntoBridge();
        rt.init();

        checkEq(rt.hostFrame().address(), MarrowBridge.frameAddr, "bridge frameAddr");
        checkEq(rt.rings().serverCmd.address(), MarrowBridge.serverCmdRingAddr, "bridge serverCmdRingAddr");
        checkEq(backend.hooksMask, MarrowBridge.activeHooksMask, "bridge activeHooksMask");

        MarrowBridge.onTick(null, HostAbi.MC_26_1_2);
        MarrowBridge.onServerTick(null);
        checkEq(1L, rt.clientTickCount(), "bridge onTick routed");
        checkEq(1L, rt.serverTickCount(), "bridge onServerTick routed");

        rt.shutdown();
        rt.shutdown(); // idempotent
        checkEq(1, backend.shutdownCalls.get(), "shutdown called once");
        check(MarrowBridge.dispatcher == null, "bridge dispatcher cleared");
        checkEq(0L, MarrowBridge.activeHooksMask, "bridge mask cleared");
    }

    private static void testConcurrentDualDomainRings(Path tmp) throws Exception {
        MockBackend backend = new MockBackend();
        final HostCoreRuntime rt = new HostCoreRuntime(backend, tmp.resolve("conc"), HostAbi.MC_26_1_2, true, false, false);
        rt.init();

        final int total = 2000;
        final AtomicInteger clientSeen = new AtomicInteger();
        final AtomicInteger serverSeen = new AtomicInteger();
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(2);

        rt.setClientCommandListener(new HostCoreRuntime.ClientCommandListener() {
            @Override
            public boolean onClientCommand(int opcode, int flags, byte[] payload, int offset, int length) {
                if (opcode == HostAbi.CMD_CHAT) {
                    clientSeen.incrementAndGet();
                    return true;
                }
                return false;
            }
        });
        rt.setServerCommandListener(new HostCoreRuntime.ServerCommandListener() {
            @Override
            public boolean onServerCommand(int opcode, int flags, byte[] payload, int offset, int length) {
                if (opcode == HostAbi.CMD_EXEC) {
                    serverSeen.incrementAndGet();
                    return true;
                }
                return false;
            }
        });

        Thread clientProd = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    start.await();
                    byte[] msg = HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_CHAT, 0, new byte[] { 65 }, 0, 1);
                    int pushed = 0;
                    while (pushed < total) {
                        if (rt.rings().clientCmd.tryPush(msg)) {
                            pushed++;
                        } else {
                            Thread.yield();
                        }
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            }
        });
        Thread serverProd = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    start.await();
                    byte[] msg = HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_EXEC, 0, new byte[] { 66 }, 0, 1);
                    int pushed = 0;
                    while (pushed < total) {
                        if (rt.rings().serverCmd.tryPush(msg)) {
                            pushed++;
                        } else {
                            Thread.yield();
                        }
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            }
        });

        clientProd.start();
        serverProd.start();
        start.countDown();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while ((clientSeen.get() < total || serverSeen.get() < total) && System.nanoTime() < deadline) {
            rt.drainClientCommands();
            rt.drainServerCommands();
            if (failure.get() != null) {
                break;
            }
        }
        check(done.await(5, TimeUnit.SECONDS), "producers finished");
        if (failure.get() != null) {
            throw new AssertionError("Producer failed", failure.get());
        }
        checkEq(total, clientSeen.get(), "all client cmds delivered");
        checkEq(total, serverSeen.get(), "all server cmds delivered");
        rt.shutdown();
    }

    private static void testAgentSelfTest() {
        String json = HostCoreAgent.Boot.runSelfTest();
        check(json != null && json.contains("\"ok\":true"), "self-test JSON ok");
        check(json.contains("\"abiVersion\":1"), "self-test JSON abiVersion");
        check(json.contains("\"frameBytes\":4096"), "self-test JSON frameBytes");
    }

    /** Synthetic {@code DefaultAttributes} holder with a {@code static final} immutable map. */
    public static final class FakeEagerDefaultAttributes {
        public static final Map<Object, Object> SUPPLIERS =
            Collections.<Object, Object>singletonMap("vanilla:pig", "pig_attrs");
    }

    private static byte[] readOwnClassBytes(Class<?> cls) throws IOException {
        String resource = cls.getName().replace('.', '/') + ".class";
        InputStream in = cls.getClassLoader().getResourceAsStream(resource);
        if (in == null) {
            throw new IOException("Missing class resource: " + resource);
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    private static Instrumentation recordingInstrumentation(
        final List<ClassFileTransformer> added,
        final List<ClassFileTransformer> removed,
        final int failAtAddIndex
    ) {
        return (Instrumentation) Proxy.newProxyInstance(
            Instrumentation.class.getClassLoader(),
            new Class<?>[] { Instrumentation.class },
            new InvocationHandler() {
                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    if ("addTransformer".equals(name) && args != null && args.length >= 1) {
                        if (failAtAddIndex >= 0 && added.size() == failAtAddIndex) {
                            throw new IllegalStateException("injected addTransformer failure at " + failAtAddIndex);
                        }
                        added.add((ClassFileTransformer) args[0]);
                        return null;
                    }
                    if ("removeTransformer".equals(name) && args != null && args.length == 1) {
                        removed.add((ClassFileTransformer) args[0]);
                        return Boolean.TRUE;
                    }
                    Class<?> ret = method.getReturnType();
                    if (ret == boolean.class) {
                        return Boolean.FALSE;
                    }
                    if (ret == int.class) {
                        return Integer.valueOf(0);
                    }
                    if (ret == long.class) {
                        return Long.valueOf(0L);
                    }
                    return null;
                }
            }
        );
    }

    private static void testClientTickPollControlGating(Path tmp) throws InterruptedException {
        // 1.7.10 client: polls pre-HUD, then skips permanently once onHud2d dispatches HOOK_HUD_2D.
        MockBackend b17 = new MockBackend();
        b17.hooksMask = HostAbi.HOOK_CLIENT_TICK | HostAbi.HOOK_HUD_2D;
        HostCoreRuntime rt17 = new HostCoreRuntime(b17, tmp.resolve("pc-17"), HostAbi.MC_1_7_10, true, true, false);
        rt17.init();
        check(!rt17.isHudActive(), "1.7.10 hudActive false before onHud2d");
        rt17.onClientTick();
        checkEq(1, b17.pollControlCalls.get(), "1.7.10 pre-HUD tick polls control");
        rt17.onHud2d(0.5f);
        check(rt17.isHudActive(), "1.7.10 hudActive true after onHud2d");
        for (int i = 0; i < 10; i++) {
            rt17.onClientTick();
        }
        checkEq(1, b17.pollControlCalls.get(), "1.7.10 skips pollControl on tick once hudActive");

        // 1.21.1 client: polls pre-HUD, skips immediately after onHud2d, falls back after 500 ms.
        MockBackend b21 = new MockBackend();
        b21.hooksMask = HostAbi.HOOK_CLIENT_TICK | HostAbi.HOOK_HUD_2D;
        HostCoreRuntime rt21 = new HostCoreRuntime(b21, tmp.resolve("pc-21"), HostAbi.MC_1_21_1, true, true, false);
        rt21.init();
        rt21.onClientTick();
        checkEq(1, b21.pollControlCalls.get(), "1.21.1 pre-HUD tick polls control");
        rt21.onHud2d(0.5f);
        rt21.onClientTick();
        checkEq(1, b21.pollControlCalls.get(), "1.21.1 skips pollControl right after onHud2d");

        long waitStart = System.nanoTime();
        while (System.nanoTime() - waitStart <= HostCoreRuntime.HUD_POLL_FALLBACK_NANOS + 25_000_000L) {
            Thread.sleep(25L);
        }
        rt21.onClientTick();
        checkEq(2, b21.pollControlCalls.get(), "1.21.1 falls back to pollControl after 500 ms HUD silence");
        rt17.onClientTick();
        checkEq(1, b17.pollControlCalls.get(), "1.7.10 still skips pollControl after 500 ms once hudActive");

        // 1.7.10 client without HOOK_HUD_2D in mask keeps polling on tick.
        MockBackend bNoHud = new MockBackend();
        bNoHud.hooksMask = HostAbi.HOOK_CLIENT_TICK;
        HostCoreRuntime rtNoHud = new HostCoreRuntime(bNoHud, tmp.resolve("pc-nohud"), HostAbi.MC_1_7_10, true, true, false);
        rtNoHud.init();
        rtNoHud.onHud2d(0.5f);
        check(!rtNoHud.isHudActive(), "hudActive stays false when HOOK_HUD_2D is inactive");
        rtNoHud.onClientTick();
        checkEq(1, bNoHud.pollControlCalls.get(), "tick still polls control when HOOK_HUD_2D is inactive");

        // Dedicated server always allows pollControl on tick.
        MockBackend bSrv = new MockBackend();
        bSrv.hooksMask = HostAbi.HOOK_CLIENT_TICK | HostAbi.HOOK_HUD_2D;
        HostCoreRuntime rtSrv = new HostCoreRuntime(bSrv, tmp.resolve("pc-srv"), HostAbi.MC_1_7_10, true, true, true);
        rtSrv.init();
        rtSrv.onHud2d(0.5f);
        rtSrv.onClientTick();
        checkEq(1, bSrv.pollControlCalls.get(), "dedicated server still polls control after onHud2d");

        rt17.shutdown();
        check(!rt17.isHudActive(), "shutdown clears hudActive");
        rt21.shutdown();
        rtNoHud.shutdown();
        rtSrv.shutdown();
    }

    private static void testEnsureServerInitializedAndContentLoaded(Path tmp) throws Exception {
        // 1. Unbound backend returns false.
        MockBackend unbound = new MockBackend();
        unbound.bound = false;
        HostCoreRuntime rtUnbound = new HostCoreRuntime(unbound, tmp.resolve("srv-unbound"), HostAbi.MC_1_21_1, true, false, true);
        check(!rtUnbound.ensureServerInitialized(), "ensureServerInitialized returns false when unbound");
        checkEq(0, unbound.initCalls.get(), "unbound backend init not called");
        rtUnbound.shutdown();

        // 2. Concurrent ensureServerInitialized is thread-safe and idempotent.
        MockBackend bConc = new MockBackend();
        bConc.hooksMask = HostAbi.HOOK_SERVER_TICK | HostAbi.HOOK_WORLD_LOAD;
        bConc.lastGlLoader = -1L;
        final HostCoreRuntime rtConc = new HostCoreRuntime(bConc, tmp.resolve("srv-conc"), HostAbi.MC_1_21_1, true, false, true);
        int threads = 12;
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicInteger okCount = new AtomicInteger();
        final AtomicReference<Throwable> err = new AtomicReference<Throwable>();
        for (int i = 0; i < threads; i++) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        start.await();
                        if (rtConc.ensureServerInitialized()) {
                            okCount.incrementAndGet();
                        }
                    } catch (Throwable t) {
                        err.compareAndSet(null, t);
                    } finally {
                        done.countDown();
                    }
                }
            }).start();
        }
        start.countDown();
        check(done.await(5, TimeUnit.SECONDS), "concurrent ensureServerInitialized finished");
        if (err.get() != null) {
            throw new AssertionError("ensureServerInitialized threw", err.get());
        }
        checkEq(threads, okCount.get(), "all callers saw true");
        checkEq(1, bConc.initCalls.get(), "backend.init invoked exactly once");
        checkEq(0L, bConc.lastGlLoader, "server init passes glLoaderAddr=0");
        checkEq(bConc.hooksMask, rtConc.activeHooksMask(), "activeHooksMask synced after server init");
        check(rtConc.ensureServerInitialized(), "repeat ensureServerInitialized returns true");
        checkEq(1, bConc.initCalls.get(), "repeat ensureServerInitialized does not re-init");
        rtConc.shutdown();
        check(!rtConc.ensureServerInitialized(), "ensureServerInitialized returns false after shutdown");

        // 3. Dedicated server auto-initializes before first onServerTick.
        MockBackend bTick = new MockBackend();
        bTick.hooksMask = HostAbi.HOOK_SERVER_TICK;
        final AtomicInteger tickDispatches = new AtomicInteger();
        bTick.onDispatch = new MockBackend.DispatchCallback() {
            @Override
            public int onDispatch(OffHeapRegion frame, long hookBit) {
                if (hookBit == HostAbi.HOOK_SERVER_TICK) {
                    tickDispatches.incrementAndGet();
                }
                return 0;
            }
        };
        HostCoreRuntime rtTick = new HostCoreRuntime(bTick, tmp.resolve("srv-tick"), HostAbi.MC_26_1_2, true, false, true);
        check(!rtTick.isInitialized(), "dedicated server starts uninitialized");
        rtTick.onServerTick();
        check(rtTick.isInitialized(), "onServerTick initialized dedicated server");
        checkEq(1, tickDispatches.get(), "first server tick dispatched after auto-init");
        rtTick.shutdown();

        // 4. ensureContentLoaded parses mounted .clot MCNT before init() while activeHooksMask == 0.
        Path contentDir = tmp.resolve("srv-content");
        Files.createDirectories(contentDir);
        byte[] mcnt = buildSingleItemMcnt("marrow:test_ingot", 32);
        Path clotFile = contentDir.resolve("content.clot");
        Files.write(clotFile, buildClotWithMcnt(null, null, mcnt));

        MockBackend bEmpty = new MockBackend();
        HostCoreRuntime rtEmpty = new HostCoreRuntime(bEmpty, tmp.resolve("srv-empty"), HostAbi.MC_26_1_2, true, false, false);
        check(!rtEmpty.ensureContentLoaded(), "ensureContentLoaded returns false without mounted clots");
        rtEmpty.shutdown();

        MockBackend bContent = new MockBackend();
        bContent.hooksMask = 0L;
        HostCoreRuntime rtContent = new HostCoreRuntime(bContent, contentDir, HostAbi.MC_26_1_2, true, false, false);
        checkEq(1, rtContent.mountClots(clotFile.toString()), "mounted content clot");
        check(!rtContent.isInitialized(), "runtime not initialized yet");
        checkEq(0L, rtContent.activeHooksMask(), "activeHooksMask still 0");
        // Calling dispatchIfActive(HOOK_REGISTER_CONTENT) before init still loads MCNT.
        rtContent.dispatchIfActive(HostAbi.HOOK_REGISTER_CONTENT);
        check(rtContent.isContentLoaded() && rtContent.hasContentDefs(), "MCNT loaded before init with mask 0");
        ItemDef88[] defs = rtContent.itemDefs();
        checkEq(1, defs.length, "1 item def parsed from MCNT");
        checkEq("marrow:test_ingot", defs[0].id, "parsed item id");
        checkEq(32, defs[0].maxStack, "parsed item maxStack");
        check(rtContent.ensureContentLoaded(), "ensureContentLoaded stays true idempotently");
        rtContent.shutdown();
    }

    private static void testHostFlagsAndCapsComposition(Path tmp) {
        MockBackend backend = new MockBackend();
        HostCoreRuntime rt = new HostCoreRuntime(backend, tmp.resolve("flags"), HostAbi.MC_26_1_2, true, true, false);
        OffHeapRegion frame = rt.hostFrame();
        frame.putInt(HostAbi.HF_HOST_FLAGS, frame.getInt(HostAbi.HF_HOST_FLAGS) | HostAbi.HOST_FLAG_CORE_GL);
        frame.putLong(
            HostAbi.HF_HOST_CAPS_MASK,
            frame.getLong(HostAbi.HF_HOST_CAPS_MASK) | HostAbi.HCAP_TERRAIN_HOOK | HostAbi.HCAP_MULTIPLAYER
        );

        check(rt.init(0x1234L), "init succeeded");
        int expectedFlags = HostAbi.HOST_FLAG_CORE_GL | HostAbi.HOST_FLAG_HEADLESS | HostAbi.HOST_FLAG_AGENT;
        checkEq(expectedFlags, backend.initFlagsObserved & expectedFlags, "adapter flags preserved on init");
        long expectedCaps = HostAbi.HCAP_TERRAIN_HOOK | HostAbi.HCAP_MULTIPLAYER
            | HostAbi.HCAP_JNI_8 | HostAbi.HCAP_PLAYER_INV | HostAbi.HCAP_SOUND_OPENAL;
        checkEq(expectedCaps, backend.initCapsObserved & expectedCaps, "adapter caps preserved on init");

        rt.shutdown();
    }

    private static void testBlockEventDimensionIsolation(Path tmp) throws Exception {
        MockBackend backend = new MockBackend();
        backend.hooksMask = HostAbi.HOOK_BLOCK_INTERACT | HostAbi.HOOK_CLIENT_TICK;
        final HostCoreRuntime rt = new HostCoreRuntime(backend, tmp.resolve("dim"), HostAbi.MC_1_21_1, true, false, false);
        rt.init();
        rt.setClientDimension(0);
        checkEq(0, rt.clientDimension(), "client dim starts at 0");
        checkEq(0, rt.hostFrame().getInt(HostAbi.HF_DIMENSION_ID), "HF_DIMENSION_ID starts at 0");

        final CountDownLatch blockEntered = new CountDownLatch(1);
        final CountDownLatch allowBlockExit = new CountDownLatch(1);
        final CountDownLatch clientDone = new CountDownLatch(1);
        final AtomicInteger blockDimStart = new AtomicInteger(999);
        final AtomicInteger blockDimEnd = new AtomicInteger(999);
        final AtomicInteger clientTickDim = new AtomicInteger(999);
        final AtomicBoolean clientUpdatedWhileInside = new AtomicBoolean();
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();

        backend.onDispatch = new MockBackend.DispatchCallback() {
            @Override
            public int onDispatch(OffHeapRegion frame, long hookBit) {
                if (hookBit == HostAbi.HOOK_BLOCK_INTERACT) {
                    blockDimStart.set(frame.getInt(HostAbi.HF_DIMENSION_ID));
                    blockEntered.countDown();
                    try {
                        allowBlockExit.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        failure.compareAndSet(null, ie);
                    }
                    blockDimEnd.set(frame.getInt(HostAbi.HF_DIMENSION_ID));
                    return 0;
                }
                if (hookBit == HostAbi.HOOK_CLIENT_TICK) {
                    clientTickDim.set(frame.getInt(HostAbi.HF_DIMENSION_ID));
                }
                return 0;
            }
        };

        Thread serverThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    rt.onBlockEvent(
                        false, false, WorldEventGate.EV_BLOCK_INTERACT, 1L, -1,
                        WorldEventGate.packBlockPos(10, 64, 10), 1, 5, 0, 0, false, null
                    );
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }
        }, "test-server-dim");

        Thread clientThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!blockEntered.await(5, TimeUnit.SECONDS)) {
                        failure.compareAndSet(null, new AssertionError("timed out waiting for block dispatch"));
                        return;
                    }
                    rt.setClientDimension(1);
                    clientUpdatedWhileInside.set(allowBlockExit.getCount() > 0L);
                    rt.onClientTick();
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    clientDone.countDown();
                }
            }
        }, "test-client-dim");

        serverThread.start();
        clientThread.start();
        check(blockEntered.await(5, TimeUnit.SECONDS), "server entered block dispatch");
        // Wait briefly so clientThread reaches setClientDimension and blocks on eventContextLock.
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
        while (clientThread.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.yield();
        }
        checkEq(-1, rt.hostFrame().getInt(HostAbi.HF_DIMENSION_ID), "HF_DIMENSION_ID stays -1 during block dispatch");
        allowBlockExit.countDown();

        serverThread.join(5000L);
        check(clientDone.await(5, TimeUnit.SECONDS), "client thread completed after release");
        if (failure.get() != null) {
            throw new AssertionError("dimension isolation thread failed", failure.get());
        }
        check(!clientUpdatedWhileInside.get(), "client setClientDimension blocked until block dispatch exited");
        checkEq(-1, blockDimStart.get(), "block dispatch entered with dim -1");
        checkEq(-1, blockDimEnd.get(), "block dispatch exited with dim -1");
        checkEq(1, clientTickDim.get(), "client tick observed dim 1");
        checkEq(1, rt.clientDimension(), "clientDimension tracked as 1");
        checkEq(-1, rt.serverDimension(), "serverDimension tracked as -1");
        checkEq(1, rt.hostFrame().getInt(HostAbi.HF_DIMENSION_ID), "HF_DIMENSION_ID settled at client dim 1");
        rt.shutdown();

        // Dedicated server updates HF_DIMENSION_ID directly via setServerDimension and block events.
        MockBackend bSrv = new MockBackend();
        bSrv.hooksMask = HostAbi.HOOK_BLOCK_INTERACT;
        HostCoreRuntime rtSrv = new HostCoreRuntime(bSrv, tmp.resolve("dim-srv"), HostAbi.MC_1_21_1, true, false, true);
        rtSrv.init();
        rtSrv.setServerDimension(1);
        checkEq(1, rtSrv.hostFrame().getInt(HostAbi.HF_DIMENSION_ID), "dedicated server publishes server dim");
        rtSrv.onBlockEvent(
            false, false, WorldEventGate.EV_BLOCK_INTERACT, 2L, -1,
            WorldEventGate.packBlockPos(1, 64, 1), 0, 5, 0, 0, false, null
        );
        checkEq(-1, rtSrv.serverDimension(), "dedicated server updates serverDimension on block event");
        checkEq(-1, rtSrv.hostFrame().getInt(HostAbi.HF_DIMENSION_ID), "dedicated server keeps block event dim");
        rtSrv.shutdown();
    }

    private static void testCmdOpenScreenRoutingAndValidation(Path tmp) {
        MockBackend backend = new MockBackend();
        HostCoreRuntime rt = new HostCoreRuntime(backend, tmp.resolve("screen"), HostAbi.MC_26_1_2, true, false, false);
        try {
            check(HostCoreRuntime.closesContainerScreen(2), "a close with bit 1 closes the container screen");
            check(!HostCoreRuntime.closesContainerScreen(0), "a plain close leaves vanilla screens");
            check(!HostCoreRuntime.closesContainerScreen(3), "an open never closes a screen");
            checkEq(0, HostCoreRuntime.screenOpenWord(false, false, false), "no screen");
            checkEq(1, HostCoreRuntime.screenOpenWord(true, false, false), "pause, chat or death screen");
            checkEq(3, HostCoreRuntime.screenOpenWord(true, true, false), "container screen");
            checkEq(5, HostCoreRuntime.screenOpenWord(false, false, true), "Marrow screen");
            check(!rt.isActiveScreenOpen(), "initial activeScreenOpen false");
            checkEq(0, rt.activeScreenPlayer(), "initial activeScreenPlayer 0");
            checkEq(0, rt.activeScreenId(), "initial activeScreenId 0");
            checkEq(0, rt.activeScreenDim(), "initial activeScreenDim 0");
            checkEq(0L, rt.activeScreenPos64(), "initial activeScreenPos64 0");

            final List<String> events = new ArrayList<String>();
            final AtomicInteger legacyCalls = new AtomicInteger();
            rt.setClientCommandListener(new HostCoreRuntime.ClientCommandListener() {
                @Override
                public void onOpenScreen(int player, int screenId, int dim, long pos64, boolean open) {
                    events.add(player + ":" + screenId + ":" + dim + ":" + pos64 + ":" + open);
                }

                @Override
                public boolean onClientCommand(int opcode, int flags, byte[] payload, int offset, int length) {
                    if (opcode == HostAbi.CMD_OPEN_SCREEN) {
                        legacyCalls.incrementAndGet();
                    }
                    return false;
                }
            });

            // 1. Open screen with flags bit 0 = 1.
            long pos1 = WorldEventGate.packBlockPos(-100, 64, 512);
            byte[] open1 = HostCoreRuntime.encodeOpenScreenPayload(42, 0x1234, -1, pos1);
            check(rt.rings().clientCmd.tryPush(HostCoreRuntime.encodeCommandRecord(
                HostAbi.CMD_OPEN_SCREEN, HostCoreRuntime.OPEN_SCREEN_FLAG_OPEN, open1, 0, open1.length)),
                "push open screen 1");
            checkEq(1, rt.drainClientCommands(), "drained 1 open screen cmd");
            check(rt.isActiveScreenOpen(), "activeScreenOpen true after open");
            checkEq(42, rt.activeScreenPlayer(), "activeScreenPlayer == 42");
            checkEq(0x1234, rt.activeScreenId(), "activeScreenId == 0x1234");
            checkEq(-1, rt.activeScreenDim(), "activeScreenDim == -1");
            checkEq(pos1, rt.activeScreenPos64(), "activeScreenPos64 matches");
            checkEq(1, events.size(), "onOpenScreen fired once");
            checkEq("42:4660:-1:" + pos1 + ":true", events.get(0), "onOpenScreen open payload matches");
            checkEq(1, legacyCalls.get(), "legacy onClientCommand still forwarded");
            check(!hasDiagCode(rt.diagnostics(), "CMD_CLIENT_UNHANDLED"),
                "CMD_OPEN_SCREEN does not emit CMD_CLIENT_UNHANDLED");

            // 2. Unsigned u16 high bits + extra flag bits (bit 0 still 1 -> open).
            long pos2 = 0xCAFEBABE12345678L;
            byte[] open2 = HostCoreRuntime.encodeOpenScreenPayload(0xFFFF, 0xBEEF, 1, pos2);
            check(rt.rings().clientCmd.tryPush(HostCoreRuntime.encodeCommandRecord(
                HostAbi.CMD_OPEN_SCREEN, 0x0003, open2, 0, open2.length)), "push open screen u16 max");
            checkEq(1, rt.drainClientCommands(), "drained u16 max open");
            check(rt.isActiveScreenOpen(), "still open");
            checkEq(65535, rt.activeScreenPlayer(), "player decoded unsigned u16");
            checkEq(48879, rt.activeScreenId(), "screen decoded unsigned u16");
            checkEq(1, rt.activeScreenDim(), "dim == 1");
            checkEq(pos2, rt.activeScreenPos64(), "pos64 full 64-bit preserved");
            checkEq("65535:48879:1:" + pos2 + ":true", events.get(1), "onOpenScreen u16 max event");

            // 3. Malformed short payloads (< 16 B) and declared-length overrun are rejected without mutating state.
            int[] badLens = { 0, 1, 4, 15 };
            for (int i = 0; i < badLens.length; i++) {
                byte[] shortPayload = new byte[badLens[i]];
                check(rt.rings().clientCmd.tryPush(HostCoreRuntime.encodeCommandRecord(
                    HostAbi.CMD_OPEN_SCREEN, 0, shortPayload, 0, shortPayload.length)),
                    "push short len=" + badLens[i]);
            }
            byte[] truncated = HostCoreRuntime.encodeCommandRecord(
                HostAbi.CMD_OPEN_SCREEN, 0, new byte[16], 0, 16);
            byte[] truncatedSlice = Arrays.copyOf(truncated, 16); // header declares 16, only 8 follow
            check(rt.rings().clientCmd.tryPush(truncatedSlice), "push declared overrun");
            checkEq(5, rt.drainClientCommands(), "drained 5 malformed records");
            checkEq(2, events.size(), "malformed records did not fire onOpenScreen");
            check(rt.isActiveScreenOpen(), "malformed records did not close active screen");
            checkEq(48879, rt.activeScreenId(), "malformed records kept activeScreenId");
            check(hasDiagCode(rt.diagnostics(), "CMD_SHORT_PAYLOAD"), "diag CMD_SHORT_PAYLOAD recorded");
            check(hasDiagCode(rt.diagnostics(), "CMD_BAD_LENGTH"), "diag CMD_BAD_LENGTH recorded");

            // 4. Close screen with flags = 0.
            byte[] close1 = HostCoreRuntime.encodeOpenScreenPayload(42, 0, 0, 0L);
            check(rt.rings().clientCmd.tryPush(HostCoreRuntime.encodeCommandRecord(
                HostAbi.CMD_OPEN_SCREEN, 0, close1, 0, close1.length)), "push close screen");
            checkEq(1, rt.drainClientCommands(), "drained close screen");
            check(!rt.isActiveScreenOpen(), "activeScreenOpen false after close");
            checkEq(0, rt.activeScreenPlayer(), "activeScreenPlayer cleared on close");
            checkEq(0, rt.activeScreenId(), "activeScreenId cleared on close");
            checkEq(0, rt.activeScreenDim(), "activeScreenDim cleared on close");
            checkEq(0L, rt.activeScreenPos64(), "activeScreenPos64 cleared on close");
            checkEq("42:0:0:0:false", events.get(2), "onOpenScreen close event");

            // 5. Close with non-zero higher flag bits (bit 0 = 0 -> close).
            check(rt.rings().clientCmd.tryPush(HostCoreRuntime.encodeCommandRecord(
                HostAbi.CMD_OPEN_SCREEN, 1, open1, 0, open1.length)), "re-open screen");
            check(rt.rings().clientCmd.tryPush(HostCoreRuntime.encodeCommandRecord(
                HostAbi.CMD_OPEN_SCREEN, 0x0002, open1, 0, open1.length)), "close with flag bit 1 only");
            checkEq(2, rt.drainClientCommands(), "drained reopen + close");
            check(!rt.isActiveScreenOpen(), "bit 0 = 0 closes even when bit 1 set");
            checkEq("42:4660:-1:" + pos1 + ":false", events.get(4), "close preserves decoded wire args for listener");

            // 5b. Screen button presses (bits 2 and 3 without bit 0) leave active screen state untouched
            //     (including screenId 0) and forward only to onClientCommand.
            byte[] openZero = HostCoreRuntime.encodeOpenScreenPayload(42, 0, 0, 0L);
            check(rt.rings().clientCmd.tryPush(HostCoreRuntime.encodeCommandRecord(
                HostAbi.CMD_OPEN_SCREEN, HostCoreRuntime.OPEN_SCREEN_FLAG_OPEN, openZero, 0, openZero.length)),
                "open screen 0 before button press");
            checkEq(1, rt.drainClientCommands(), "drained open screen 0 before press");
            check(rt.isActiveScreenOpen() && rt.activeScreenId() == 0, "screen 0 active before press");
            int screenEvents = events.size();
            int commands = legacyCalls.get();
            check(rt.rings().clientCmd.tryPush(HostCoreRuntime.encodeCommandRecord(
                HostAbi.CMD_OPEN_SCREEN, HostCoreRuntime.OPEN_SCREEN_FLAG_RESPAWN, close1, 0, close1.length)),
                "push respawn press");
            check(rt.rings().clientCmd.tryPush(HostCoreRuntime.encodeCommandRecord(
                HostAbi.CMD_OPEN_SCREEN, HostCoreRuntime.OPEN_SCREEN_FLAG_LEAVE_BED, close1, 0, close1.length)),
                "push leave bed press");
            check(rt.rings().clientCmd.tryPush(HostCoreRuntime.encodeCommandRecord(
                HostAbi.CMD_OPEN_SCREEN,
                HostCoreRuntime.OPEN_SCREEN_FLAG_CLOSE_CONTAINER | HostCoreRuntime.OPEN_SCREEN_FLAG_RESPAWN,
                close1, 0, close1.length)),
                "push combined close-container + respawn press");
            checkEq(3, rt.drainClientCommands(), "drained screen button presses");
            check(rt.isActiveScreenOpen() && rt.activeScreenId() == 0, "a button press closes no screen");
            checkEq(screenEvents, events.size(), "a button press emits no onOpenScreen event");
            checkEq(commands + 3, legacyCalls.get(), "button presses reach onClientCommand");
            checkEq(4, HostCoreRuntime.pressedScreenButtons(4), "respawn press");
            checkEq(8, HostCoreRuntime.pressedScreenButtons(8), "leave bed press");
            checkEq(12, HostCoreRuntime.pressedScreenButtons(12), "both presses");
            checkEq(4, HostCoreRuntime.pressedScreenButtons(6), "combined flag still returns respawn press");
            checkEq(0, HostCoreRuntime.pressedScreenButtons(5), "open + respawn never presses");
            checkEq(0, HostCoreRuntime.pressedScreenButtons(9), "open + leave bed never presses");
            checkEq(0, HostCoreRuntime.pressedScreenButtons(2), "container close never presses");
            checkEq(0, HostCoreRuntime.pressedScreenButtons(0), "plain close never presses");
            check(!HostCoreRuntime.closesContainerScreen(4), "respawn press closes no container");
            check(!HostCoreRuntime.closesContainerScreen(8), "leave bed press closes no container");
            check(!HostCoreRuntime.closesContainerScreen(6), "combined respawn + bit 1 closes no container");
            check(!HostCoreRuntime.closesContainerScreen(10), "combined leave bed + bit 1 closes no container");
            checkEq(0, HostCoreRuntime.screenButtonBits(false, false), "no button");
            checkEq(8, HostCoreRuntime.screenButtonBits(true, false), "death screen button bit");
            checkEq(16, HostCoreRuntime.screenButtonBits(false, true), "sleeping screen button bit");
            checkEq(24, HostCoreRuntime.screenButtonBits(true, true), "both button bits");
            int deathWord = HostCoreRuntime.screenOpenWord(true, false, false)
                | HostCoreRuntime.screenButtonBits(true, false);
            int bedWord = HostCoreRuntime.screenOpenWord(true, false, false)
                | HostCoreRuntime.screenButtonBits(false, true);
            checkEq(1, deathWord & 5, "death screen preserves vanilla-only (word & 5) == 1");
            checkEq(1, bedWord & 5, "sleeping screen preserves vanilla-only (word & 5) == 1");
            checkEq(0, deathWord & 2, "death screen is not a container screen");
            checkEq(0, bedWord & 2, "sleeping screen is not a container screen");
            // Short press payload is rejected and does not reach the listener.
            check(rt.rings().clientCmd.tryPush(HostCoreRuntime.encodeCommandRecord(
                HostAbi.CMD_OPEN_SCREEN, HostCoreRuntime.OPEN_SCREEN_FLAG_RESPAWN, new byte[8], 0, 8)),
                "push short respawn press");
            checkEq(1, rt.drainClientCommands(), "drained short respawn press");
            checkEq(commands + 3, legacyCalls.get(), "short press payload dropped");

            // 5c. Screen text actions (bit 4 without bit 0) leave active screen state untouched
            // and reject conflicting flag combinations.
            check(HostCoreRuntime.isScreenTextCommand(16), "text flag alone is screen text command");
            check(!HostCoreRuntime.isScreenTextCommand(0), "plain close is not screen text");
            check(!HostCoreRuntime.isScreenTextCommand(17), "open + text is not screen text");
            check(!HostCoreRuntime.isScreenTextCommand(18), "close-container + text is not screen text");
            check(!HostCoreRuntime.isScreenTextCommand(20), "respawn + text is not screen text");
            check(!HostCoreRuntime.isScreenTextCommand(24), "leave bed + text is not screen text");
            checkEq(0, HostCoreRuntime.pressedScreenButtons(16), "text flag never presses button");
            checkEq(0, HostCoreRuntime.pressedScreenButtons(20), "text + respawn never presses button");
            checkEq(0, HostCoreRuntime.pressedScreenButtons(24), "text + leave bed never presses button");
            check(!HostCoreRuntime.closesContainerScreen(16), "text flag closes no container");
            check(!HostCoreRuntime.closesContainerScreen(18), "text + bit 1 closes no container");

            byte[] signLine = HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_SIGN_SET_LINE, 2, 0x1122_3344_5566_7788L, "Hello");
            check(signLine != null && signLine.length == 21, "encode sign_set_line 21 B");
            HudBridgeCodec.ScreenTextAction decSign = HudBridgeCodec.decodeScreenTextAction(signLine, 0, signLine.length);
            check(decSign != null && decSign.op() == HudBridgeCodec.SCREEN_TEXT_OP_SIGN_SET_LINE
                && decSign.index() == 2 && decSign.screenGen() == 0x1122_3344_5566_7788L
                && "Hello".equals(decSign.text()), "decode sign_set_line round-trip");
            byte[] signDone = HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_SIGN_DONE, 0, 9L, "");
            check(signDone != null && signDone.length == 16, "encode sign_done 16 B");
            byte[] bookPage = HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_BOOK_SET_PAGE, 99, 10L, "line1\nline2");
            check(bookPage != null && "line1\nline2".equals(
                HudBridgeCodec.decodeScreenTextAction(bookPage, 0, bookPage.length).text()), "book_set_page newline");
            byte[] bookSave = HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_BOOK_DONE, 0, 10L, "");
            check(bookSave != null && bookSave.length == 16, "book_done empty saves unsigned");
            byte[] bookSign = HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_BOOK_DONE, 0, 10L, "A".repeat(15));
            check(bookSign != null, "book_done 15-char title allowed");
            check(HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_BOOK_DONE, 0, 10L, "A".repeat(16)) == null, "book_done 16-char rejected");
            check(HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_BOOK_DONE, 0, 10L, "   ") == null, "book_done blank rejected");
            check(HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_BOOK_DONE, 0, 10L, "\u3000") == null, "book_done ideographic space rejected");
            check(HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_SIGN_SET_LINE, 4, 1L, "x") == null, "sign line 4 rejected");
            check(HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_SIGN_SET_LINE, 0, 1L, "a\nb") == null, "sign newline rejected");
            check(HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_SIGN_SET_LINE, 0, 1L, "a\u00a7b") == null, "sign section sign rejected");
            check(HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_SIGN_SET_LINE, 0, 0L, "a") == null, "gen 0 rejected");
            check(HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_SIGN_SET_LINE, 0, 1L, "a".repeat(385)) == null, "sign 385 chars rejected");
            check(HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_SIGN_DONE, 1, 1L, "") == null, "sign_done nonzero index rejected");
            check(HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_SIGN_DONE, 0, 1L, "x") == null, "sign_done nonempty text rejected");
            check(HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_BOOK_SET_PAGE, 100, 1L, "x") == null, "book page 100 rejected");
            check(HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_BOOK_SET_PAGE, 0, 1L, "a".repeat(1024)) != null, "book 1024 chars ok");
            check(HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_BOOK_SET_PAGE, 0, 1L, "a".repeat(1025)) == null, "book 1025 chars rejected");
            check(HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_BOOK_SET_PAGE, 0, 1L, "\n".repeat(13)) != null, "book 14 lines ok");
            check(HudBridgeCodec.encodeScreenTextAction(
                HudBridgeCodec.SCREEN_TEXT_OP_BOOK_SET_PAGE, 0, 1L, "\n".repeat(14)) == null, "book 15 lines rejected");
            byte[] badUtf8 = signLine.clone();
            badUtf8[16] = (byte) 0xFF;
            check(HudBridgeCodec.decodeScreenTextAction(badUtf8, 0, badUtf8.length) == null, "invalid UTF-8 rejected");
            check(HudBridgeCodec.decodeScreenTextAction(signLine, 0, signLine.length - 1) == null, "truncated text rejected");

            // Anvil rename strict UTF-8 and UTF-16 length checks (including surrogate pairs).
            check("".equals(HudBridgeCodec.decodeAnvilRename(new byte[0], 0, 0)), "empty anvil rename ok");
            byte[] name50 = "x".repeat(50).getBytes(StandardCharsets.UTF_8);
            check("x".repeat(50).equals(HudBridgeCodec.decodeAnvilRename(name50, 0, name50.length)), "50-char anvil ok");
            byte[] name51 = "x".repeat(51).getBytes(StandardCharsets.UTF_8);
            check(HudBridgeCodec.decodeAnvilRename(name51, 0, name51.length) == null, "51-char anvil rejected");
            byte[] emoji25 = "\uD83D\uDE00".repeat(25).getBytes(StandardCharsets.UTF_8);
            check(HudBridgeCodec.decodeAnvilRename(emoji25, 0, emoji25.length) != null, "25 surrogate pairs (50 UTF-16) ok");
            byte[] emoji26 = "\uD83D\uDE00".repeat(26).getBytes(StandardCharsets.UTF_8);
            check(HudBridgeCodec.decodeAnvilRename(emoji26, 0, emoji26.length) == null, "26 surrogate pairs (52 UTF-16) rejected");
            byte[] badSec = "a\u00a7b".getBytes(StandardCharsets.UTF_8);
            check(HudBridgeCodec.decodeAnvilRename(badSec, 0, badSec.length) == null, "anvil section sign rejected");
            check(HudBridgeCodec.decodeAnvilRename(new byte[] { (byte) 0xC3, 0x28 }, 0, 2) == null, "anvil bad UTF-8 rejected");

            // MHD1_OP_SCREEN_EDITOR encode + capability gating (CAP_INPUT_WRITE alone allowed, dedicated server denied).
            byte[] edBuf = new byte[HudBridgeCodec.MHD1_SCREEN_EDITOR_BYTES];
            checkEq(0, HudBridgeCodec.encodeScreenEditor(new byte[31], 0, 0, 0L, 0, 0, 0, false), "short editor buf");
            checkEq(0, HudBridgeCodec.encodeScreenEditor(edBuf, 0, HudBridgeCodec.SCREEN_EDITOR_NONE, 1L, 0, 0, 0, false), "none with gen!=0");
            checkEq(0, HudBridgeCodec.encodeScreenEditor(edBuf, 0, HudBridgeCodec.SCREEN_EDITOR_SIGN, 0L, 1, 2, 3, true), "sign with gen==0");
            checkEq(0, HudBridgeCodec.encodeScreenEditor(edBuf, 0, 3, 1L, 0, 0, 0, false), "bad editor kind");
            checkEq(32, HudBridgeCodec.encodeScreenEditor(edBuf, 0, HudBridgeCodec.SCREEN_EDITOR_SIGN, 77L, -10, 64, 123, true), "sign editor 32 B");
            checkEq(HudBridgeCodec.MHD1_MAGIC, Xxh64.le32(edBuf, 0), "editor magic");
            checkEq(HudBridgeCodec.MHD1_OP_SCREEN_EDITOR, Xxh64.le32(edBuf, 4), "editor op");
            checkEq(77L, Xxh64.le64(edBuf, 8), "editor gen");
            checkEq(-10, Xxh64.le32(edBuf, 16), "editor x");
            checkEq(64, Xxh64.le32(edBuf, 20), "editor y");
            checkEq(123, Xxh64.le32(edBuf, 24), "editor z");
            checkEq(HudBridgeCodec.SCREEN_EDITOR_SIGN, edBuf[28] & 0xFF, "editor kind sign");
            checkEq(HudBridgeCodec.SCREEN_EDITOR_FLAG_FRONT, edBuf[29] & 0xFF, "editor front flag");
            checkEq(32, HudBridgeCodec.encodeScreenEditor(edBuf, 0, HudBridgeCodec.SCREEN_EDITOR_BOOK, 78L, 9, 9, 9, true), "book editor 32 B");
            checkEq(0, Xxh64.le32(edBuf, 16), "book editor zeros x");
            checkEq(0, edBuf[29] & 0xFF, "book editor zeros flags");

            // Route valid screen-text command and drop conflicting-flag command.
            int beforeText = legacyCalls.get();
            check(rt.rings().clientCmd.tryPush(HostCoreRuntime.encodeCommandRecord(
                HostAbi.CMD_OPEN_SCREEN, HostCoreRuntime.OPEN_SCREEN_FLAG_TEXT, signLine, 0, signLine.length)),
                "push screen text command");
            check(rt.rings().clientCmd.tryPush(HostCoreRuntime.encodeCommandRecord(
                HostAbi.CMD_OPEN_SCREEN,
                HostCoreRuntime.OPEN_SCREEN_FLAG_TEXT | HostCoreRuntime.OPEN_SCREEN_FLAG_RESPAWN,
                signLine, 0, signLine.length)),
                "push conflicting text+respawn command");
            checkEq(2, rt.drainClientCommands(), "drained screen text commands");
            checkEq(beforeText + 1, legacyCalls.get(), "only clean screen text command reaches listener");
            check(rt.isActiveScreenOpen() && rt.activeScreenId() == 0, "screen text closes no screen");
            checkEq(screenEvents, events.size(), "screen text emits no onOpenScreen event");

            // 6. Works with null listener and clears state on shutdown.
            rt.setClientCommandListener(null);
            check(rt.rings().clientCmd.tryPush(HostCoreRuntime.encodeCommandRecord(
                HostAbi.CMD_OPEN_SCREEN, 1, open1, 0, open1.length)), "open without listener");
            checkEq(1, rt.drainClientCommands(), "drained open without listener");
            check(rt.isActiveScreenOpen() && rt.activeScreenId() == 0x1234, "state updated with null listener");
        } finally {
            rt.shutdown();
        }
        check(!rt.isActiveScreenOpen() && rt.activeScreenId() == 0, "shutdown resets active screen state");
    }

    // Fake Minecraft 1.21.1 / 26.1.2 Creative tab hierarchy (mapped via SymbolTable, zero hardcoded obfuscated names).
    public static final class FakeCreativeModern {
        public interface FakeItemLike {}
        public static class FakeItem implements FakeItemLike {
            public final String name;
            public final int marrowDefId;
            public FakeItem(String name, int defId) { this.name = name; this.marrowDefId = defId; }
            public FakeStack defaultStack() { return new FakeStack(this); }
        }
        public static final class FakeBlockItem extends FakeItem {
            public FakeBlockItem(String name, int defId) { super(name, defId); }
        }
        public static final class FakeStack {
            public static final FakeStack EMPTY = new FakeStack(null);
            public final FakeItem item;
            public FakeStack(FakeItem item) { this.item = item; }
            public FakeItem itemOf() { return item; }
            public boolean empty() { return item == null; }
        }
        public static final class FakeId {
            public final String value;
            public FakeId(String value) { this.value = value; }
            @Override public String toString() { return value; }
        }
        public static final class FakeResourceKey {
            public final FakeId id;
            public FakeResourceKey(String id) { this.id = new FakeId(id); }
            public FakeId loc() { return id; }
        }
        public static final class FakeRegistry implements Iterable<FakeTab> {
            private final FakeResourceKey key;
            private final LinkedHashMap<String, FakeTab> entries = new LinkedHashMap<String, FakeTab>();
            private final java.util.IdentityHashMap<Object, FakeId> reverse =
                new java.util.IdentityHashMap<Object, FakeId>();
            public FakeRegistry(String key) { this.key = new FakeResourceKey(key); }
            public void put(String id, FakeTab tab) {
                entries.put(id, tab);
                reverse.put(tab, new FakeId(id));
            }
            public FakeResourceKey regKey() { return key; }
            public FakeId keyOf(Object value) { return reverse.get(value); }
            @Override public java.util.Iterator<FakeTab> iterator() { return entries.values().iterator(); }
        }
        public enum FakeVis { PARENT_AND_SEARCH_TABS, PARENT_TAB_ONLY, SEARCH_TAB_ONLY }
        public static final class FakeParams {}
        public interface FakeOutput {
            void emit(FakeStack stack, FakeVis vis);
        }
        public interface FakeGenerator {
            void generate(FakeParams params, FakeOutput output);
        }
        public static final class FakeBuilder implements FakeOutput {
            public final Collection<FakeStack> tabContents = new ArrayList<FakeStack>();
            public final java.util.Set<FakeStack> searchContents = new java.util.LinkedHashSet<FakeStack>();
            @Override
            public void emit(FakeStack stack, FakeVis vis) {
                for (FakeStack existing : tabContents) {
                    if (existing.item == stack.item) {
                        throw new IllegalStateException("Duplicate stack in tab: " + stack.item.name);
                    }
                }
                tabContents.add(stack);
                if (vis != FakeVis.PARENT_TAB_ONLY) {
                    searchContents.add(stack);
                }
            }
        }
        public static final class FakeTab {
            public Collection<FakeStack> items = new ArrayList<FakeStack>();
            public java.util.Set<FakeStack> searchItems = new java.util.LinkedHashSet<FakeStack>();
            private final FakeGenerator generator;
            public FakeTab(FakeGenerator generator) { this.generator = generator; }
            public FakeGenerator generator() { return generator; }
            public void rebuild(FakeParams params) {
                FakeBuilder b = new FakeBuilder();
                generator.generate(params, b);
                this.items = b.tabContents;
                this.searchItems = b.searchContents;
            }
        }
        public static final class FakeBuiltIn {
            public static FakeRegistry OTHER = new FakeRegistry("minecraft:sound_event");
            public static FakeRegistry TABS;
        }
        public static final class FakeTabs {
            public static FakeParams CACHED;
            public static FakeTab SEARCH;
            public static FakeTab getSearch() { return SEARCH; }
        }
        public static final class FakeHolders {}
        public static final class FakeSearchTrees {
            public int tooltipUpdates;
            public int tagUpdates;
            public List<?> lastTooltipList;
            public List<?> lastTagList;
            public void updateTags(List<FakeStack> list) { tagUpdates++; lastTagList = list; }
            public void updateTooltips(FakeHolders holders, List<FakeStack> list) { tooltipUpdates++; lastTooltipList = list; }
        }
        public static final class FakeConn {
            public final FakeHolders holders = new FakeHolders();
            public final FakeSearchTrees trees = new FakeSearchTrees();
            public FakeHolders holders() { return holders; }
        }
        public static final class FakeMinecraft {
            public static FakeMinecraft INSTANCE;
            public FakeConn conn;
            public static FakeMinecraft get() { return INSTANCE; }
            public FakeConn connection() { return conn; }
        }
    }

    // Fake Minecraft 1.7.10 CreativeTabs hierarchy.
    public static final class FakeCreativeLegacy {
        public static final class FakeTabs17 {
            public static final FakeTabs17 BLOCKS = new FakeTabs17("buildingBlocks");
            public static final FakeTabs17 MISC = new FakeTabs17("misc");
            public final String label;
            private FakeTabs17(String label) { this.label = label; }
        }
        public static class FakeItem17 {
            public final int marrowDefId;
            public FakeTabs17 tab;
            public FakeItem17(int defId) { this.marrowDefId = defId; }
            public FakeItem17 assignTab(FakeTabs17 t) { this.tab = t; return this; }
            public FakeTabs17 currentTab() { return this.tab; }
        }
        public static final class FakeItemBlock17 extends FakeItem17 {
            public FakeItemBlock17(int defId) { super(defId); }
        }
        public static final class FakeBlock17 {
            public FakeTabs17 tab;
            public FakeBlock17 assignTab(FakeTabs17 t) { this.tab = t; return this; }
            public FakeTabs17 currentTab() { return this.tab; }
        }
    }

    private static boolean containsFakeItem(Collection<FakeCreativeModern.FakeStack> col, FakeCreativeModern.FakeItem target) {
        int hits = 0;
        for (FakeCreativeModern.FakeStack s : col) {
            if (s != null && s.item == target) {
                hits++;
            }
        }
        return hits == 1;
    }


    public static final class FakeFontId {
        public final String full;
        private FakeFontId(String full) { this.full = full; }
        public static FakeFontId fromNamespaceAndPath(String ns, String path) { return new FakeFontId(ns + ":" + path); }
    }

    public static final class FakeFontResource {
        private final byte[] data;
        public FakeFontResource(byte[] data) { this.data = data; }
        public java.io.InputStream open() { return new java.io.ByteArrayInputStream(data); }
    }

    public static final class FakeFontResourceManager {
        public final Map<String, byte[]> entries = new LinkedHashMap<String, byte[]>();
        public java.util.Optional<FakeFontResource> getResource(FakeFontId id) {
            byte[] d = id == null ? null : entries.get(id.full);
            return d == null ? java.util.Optional.<FakeFontResource>empty() : java.util.Optional.of(new FakeFontResource(d));
        }
    }

    public static final class FakeMinecraftClientForFonts {
        private final FakeFontResourceManager rm;
        public FakeMinecraftClientForFonts(FakeFontResourceManager rm) { this.rm = rm; }
        public FakeFontResourceManager getResourceManager() { return rm; }
    }

    private static void testInventoryMirrorNoPreCommitOnReject(Path tmp) {
        MockBackend backend = new MockBackend();
        final HostCoreRuntime rt = new HostCoreRuntime(backend, tmp.resolve("inv-reject"), HostAbi.MC_26_1_2, true, false, false);
        rt.init();
        final long pid = 77L;
        final long stoneHash = Xxh64.hash("minecraft:stone");
        final long dirtHash = Xxh64.hash("minecraft:dirt");
        final long unknownHash = Xxh64.hash("mod:missing_item");
        check(rt.playerInvSync().registerPlayer(pid), "register player for mirror reject test");
        rt.playerInvSync().syncSlot(pid, 1, stoneHash, 10, 64, 0);
        rt.playerInvSync().syncSlot(pid, PlayerInvSync.PLAYER_CARRIED_SLOT, stoneHash, 4, 64, 0);

        // 1. Listener returning false leaves mirror untouched (never pre-committed).
        final AtomicBoolean sawOldInside = new AtomicBoolean();
        rt.setServerCommandListener(new HostCoreRuntime.ServerCommandListener() {
            @Override
            public boolean onApplyInventoryCommand(PlayerInvSync.ValidatedCommand command) {
                sawOldInside.set(rt.playerInvSync().getSlot(pid, command.slot()).itemHash() == stoneHash);
                return false;
            }
        });
        byte[] badSlot = PlayerInvSync.encodeSetPlayerSlotCmd(1, 5, unknownHash, pid, 0);
        rt.rings().serverCmd.tryPush(HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_SET_PLAYER_SLOT, 0, badSlot, 0, badSlot.length));
        rt.drainServerCommands();
        check(sawOldInside.get(), "listener observed pre-mutation mirror slot inside callback");
        checkEq(stoneHash, rt.playerInvSync().getSlot(pid, 1).itemHash(), "rejected CMD_SET_PLAYER_SLOT left mirror untouched");
        checkEq(10, rt.playerInvSync().getSlot(pid, 1).count(), "rejected CMD_SET_PLAYER_SLOT kept prior count");

        byte[] badCarried = PlayerInvSync.encodeSetCarriedCmd(2, 0, unknownHash, pid);
        rt.rings().serverCmd.tryPush(HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_SET_CARRIED, 0, badCarried, 0, badCarried.length));
        rt.drainServerCommands();
        checkEq(stoneHash, rt.playerInvSync().getCarried(pid).itemHash(), "rejected CMD_SET_CARRIED left mirror untouched");

        // 2. Listener throwing RuntimeException leaves mirror untouched.
        rt.setServerCommandListener(new HostCoreRuntime.ServerCommandListener() {
            @Override
            public boolean onApplyInventoryCommand(PlayerInvSync.ValidatedCommand command) {
                throw new IllegalStateException("simulated host failure");
            }
        });
        byte[] goodSlot = PlayerInvSync.encodeSetPlayerSlotCmd(1, 3, dirtHash, pid, 0);
        rt.rings().serverCmd.tryPush(HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_SET_PLAYER_SLOT, 0, goodSlot, 0, goodSlot.length));
        rt.drainServerCommands();
        checkEq(stoneHash, rt.playerInvSync().getSlot(pid, 1).itemHash(), "throwing listener left mirror untouched");

        // 3. Legacy void onValidatedInventoryCommand listener returning early (e.g. missing player) leaves mirror untouched.
        final AtomicInteger legacyCalls = new AtomicInteger();
        rt.setServerCommandListener(new HostCoreRuntime.ServerCommandListener() {
            @Override
            public void onValidatedInventoryCommand(PlayerInvSync.ValidatedCommand command) {
                legacyCalls.incrementAndGet();
            }
        });
        rt.rings().serverCmd.tryPush(HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_SET_PLAYER_SLOT, 0, goodSlot, 0, goodSlot.length));
        rt.drainServerCommands();
        checkEq(1, legacyCalls.get(), "legacy listener invoked");
        checkEq(stoneHash, rt.playerInvSync().getSlot(pid, 1).itemHash(), "legacy void listener did not force mirror commit");

        // 4. Listener returning true commits mirror AFTER callback returns (not before).
        sawOldInside.set(false);
        rt.setServerCommandListener(new HostCoreRuntime.ServerCommandListener() {
            @Override
            public boolean onApplyInventoryCommand(PlayerInvSync.ValidatedCommand command) {
                sawOldInside.set(rt.playerInvSync().getSlot(pid, 1).itemHash() == stoneHash);
                return true;
            }
        });
        rt.rings().serverCmd.tryPush(HostCoreRuntime.encodeCommandRecord(HostAbi.CMD_SET_PLAYER_SLOT, 0, goodSlot, 0, goodSlot.length));
        rt.drainServerCommands();
        check(sawOldInside.get(), "accepted listener still observed old mirror before returning true");
        checkEq(dirtHash, rt.playerInvSync().getSlot(pid, 1).itemHash(), "accepted CMD_SET_PLAYER_SLOT committed after return");
        checkEq(3, rt.playerInvSync().getSlot(pid, 1).count(), "accepted CMD_SET_PLAYER_SLOT updated count");
        rt.shutdown();
    }

    private static void putSpan(byte[] dst, int off, ByteArrayOutputStream pool, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        if (b.length == 0) {
            Xxh64.putLe32(dst, off, 0);
            Xxh64.putLe32(dst, off + 4, 0);
            return;
        }
        Xxh64.putLe32(dst, off, pool.size());
        Xxh64.putLe32(dst, off + 4, b.length);
        pool.write(b, 0, b.length);
    }

    private static byte[] buildClot(byte[] mvmap, byte[] mcpt) {
        return buildClotWithMcnt(mvmap, mcpt, null);
    }

    private static byte[] buildSingleItemMcnt(String id, int maxStack) {
        byte[] idBytes = id.getBytes(StandardCharsets.UTF_8);
        int poolOff = ItemDef88.MCNT_HEADER_AND_DIR_BYTES;
        int itemOff = poolOff + idBytes.length;
        int total = itemOff + ItemDef88.STRIDE;
        byte[] raw = new byte[total];
        Xxh64.putLe32(raw, 0, ItemDef88.MCNT_MAGIC);
        Xxh64.putLe32(raw, 4, ItemDef88.MCNT_VERSION);
        Xxh64.putLe32(raw, 12, ItemDef88.MCNT_TABLE_COUNT);
        HostCoreRuntime.putLe64(raw, 16, total);
        Xxh64.putLe32(raw, 24, poolOff);
        Xxh64.putLe32(raw, 28, idBytes.length);
        int dirBase = ItemDef88.MCNT_HEADER_BYTES + ItemDef88.TBL_ITEM * ItemDef88.MCNT_DIR_ENTRY_BYTES;
        Xxh64.putLe32(raw, dirBase, itemOff);
        Xxh64.putLe32(raw, dirBase + 4, 1);
        Xxh64.putLe32(raw, dirBase + 8, ItemDef88.STRIDE);
        System.arraycopy(idBytes, 0, raw, poolOff, idBytes.length);
        ItemDef88 def = new ItemDef88(
            0, id, Xxh64.hash(id), 0, idBytes.length,
            maxStack, 0, 0, ItemDef88.RARITY_COMMON, ItemDef88.ITEM_PLAIN,
            0, ItemDef88.ARMOR_NONE, 0f, 0f, 0f, 0f, 0f, 0f, 0, 0, 0f, 0, 0L, 0, 0, 0, 0
        );
        def.encodeRecord(raw, itemOff);
        return raw;
    }

    private static byte[] buildVoidMethodCallingDisplayCreate(String internalName, String methodName) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(bos);
        d.writeInt(0xCAFEBABE);
        d.writeShort(0);
        d.writeShort(50); // Java 6 classfile (1.7.10)
        d.writeShort(16); // 15 CP entries (1..15)
        // 1: Utf8 internalName
        d.writeByte(1); d.writeUTF(internalName);
        // 2: Class #1
        d.writeByte(7); d.writeShort(1);
        // 3: Utf8 java/lang/Object
        d.writeByte(1); d.writeUTF("java/lang/Object");
        // 4: Class #3
        d.writeByte(7); d.writeShort(3);
        // 5: Utf8 <init>
        d.writeByte(1); d.writeUTF("<init>");
        // 6: Utf8 ()V
        d.writeByte(1); d.writeUTF("()V");
        // 7: NameAndType #5 #6
        d.writeByte(12); d.writeShort(5); d.writeShort(6);
        // 8: Methodref #4 #7
        d.writeByte(10); d.writeShort(4); d.writeShort(7);
        // 9: Utf8 methodName
        d.writeByte(1); d.writeUTF(methodName);
        // 10: Utf8 Code
        d.writeByte(1); d.writeUTF("Code");
        // 11: Utf8 org/lwjgl/opengl/Display
        d.writeByte(1); d.writeUTF("org/lwjgl/opengl/Display");
        // 12: Class #11
        d.writeByte(7); d.writeShort(11);
        // 13: Utf8 create
        d.writeByte(1); d.writeUTF("create");
        // 14: NameAndType #13 #6
        d.writeByte(12); d.writeShort(13); d.writeShort(6);
        // 15: Methodref #12 #14
        d.writeByte(10); d.writeShort(12); d.writeShort(14);

        d.writeShort(0x0021); // public super
        d.writeShort(2);
        d.writeShort(4);
        d.writeShort(0); // interfaces
        d.writeShort(0); // fields
        d.writeShort(2); // methods

        // <init>()V
        d.writeShort(0x0001);
        d.writeShort(5);
        d.writeShort(6);
        d.writeShort(1);
        d.writeShort(10);
        d.writeInt(17);
        d.writeShort(1);
        d.writeShort(1);
        d.writeInt(5);
        d.writeByte(0x2A);
        d.writeByte(0xB7); d.writeShort(8);
        d.writeByte(0xB1);
        d.writeShort(0);
        d.writeShort(0);

        // methodName()V: invokestatic Display.create()V; return
        d.writeShort(0x0001);
        d.writeShort(9);
        d.writeShort(6);
        d.writeShort(1);
        d.writeShort(10);
        d.writeInt(16);
        d.writeShort(0);
        d.writeShort(1);
        d.writeInt(4);
        d.writeByte(0xB8); d.writeShort(15);
        d.writeByte(0xB1);
        d.writeShort(0);
        d.writeShort(0);

        d.writeShort(0); // class attributes
        d.flush();
        return bos.toByteArray();
    }

    private static byte[] buildClotWithMcnt(byte[] mvmap, byte[] mcpt, byte[] mcnt) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] header = new byte[HostCoreRuntime.CLOT_HEADER_AND_DIR_BYTES];
        out.write(header, 0, header.length);
        int[] offGran = new int[16];
        int[] elems = new int[16];
        long[] lens = new long[16];

        if (mvmap != null || mcnt != null) {
            byte[] ver = VersionPolicy.MARROW_VERSION.getBytes(StandardCharsets.UTF_8);
            ByteBuffer mmet = ByteBuffer.allocate(VersionPolicy.MMET_HEADER_BYTES + ver.length)
                .order(ByteOrder.LITTLE_ENDIAN);
            mmet.putInt(0, VersionPolicy.FOURCC_MMET);
            mmet.putInt(4, VersionPolicy.MMET_FORMAT_VERSION);
            mmet.putInt(8, HostAbi.MC_26_1_2);
            mmet.putInt(12, VersionPolicy.BMOD_ABI_VERSION);
            mmet.putInt(16, 3);
            mmet.putInt(20, VersionPolicy.NET_ABI_VERSION);
            mmet.putLong(24, VersionPolicy.SDK_SCHEMA_HASH);
            mmet.putLong(32, 0L);
            mmet.putInt(40, VersionPolicy.dataVersionForMc(HostAbi.MC_26_1_2));
            mmet.putInt(44, ver.length);
            mmet.position(VersionPolicy.MMET_HEADER_BYTES);
            mmet.put(ver);
            byte[] mmetBytes = mmet.array();
            int entries = mvmap != null ? 2 : 1;
            int mmetOff = 16 + entries * 16;
            int mvOff = mmetOff + mmetBytes.length;
            byte[] bin = new byte[mvOff + (mvmap != null ? mvmap.length : 0)];
            Xxh64.putLe32(bin, 0, entries);
            Xxh64.putLe32(bin, 16, VersionPolicy.FOURCC_MMET);
            Xxh64.putLe32(bin, 20, mmetOff);
            Xxh64.putLe32(bin, 24, mmetBytes.length);
            System.arraycopy(mmetBytes, 0, bin, mmetOff, mmetBytes.length);
            if (mvmap != null) {
                Xxh64.putLe32(bin, 32, HostCoreRuntime.FOURCC_MMAP);
                Xxh64.putLe32(bin, 36, mvOff);
                Xxh64.putLe32(bin, 40, mvmap.length);
                System.arraycopy(mvmap, 0, bin, mvOff, mvmap.length);
            }
            pad64(out);
            offGran[HostCoreRuntime.SECT_BIN_TABLES] = out.size() >>> 6;
            elems[HostCoreRuntime.SECT_BIN_TABLES] = entries;
            lens[HostCoreRuntime.SECT_BIN_TABLES] = bin.length;
            out.write(bin, 0, bin.length);
        }
        if (mcpt != null) {
            byte[] patchSec = new byte[28];
            HostCoreRuntime.putLe64(patchSec, 0, Xxh64.hash(HostCoreRuntime.MCPT1_PATCH_ENTRY_NAME, 0L));
            HostCoreRuntime.putLe64(patchSec, 8, 0L);
            HostCoreRuntime.putLe64(patchSec, 16, Xxh64.hash(mcpt, 0L));
            Xxh64.putLe32(patchSec, 24, mcpt.length);
            pad64(out);
            offGran[HostCoreRuntime.SECT_CLASS_PATCHES] = out.size() >>> 6;
            elems[HostCoreRuntime.SECT_CLASS_PATCHES] = 1;
            lens[HostCoreRuntime.SECT_CLASS_PATCHES] = patchSec.length;
            out.write(patchSec, 0, patchSec.length);

            pad64(out);
            offGran[HostCoreRuntime.SECT_DATA_ARENA] = out.size() >>> 6;
            elems[HostCoreRuntime.SECT_DATA_ARENA] = mcpt.length;
            lens[HostCoreRuntime.SECT_DATA_ARENA] = mcpt.length;
            out.write(mcpt, 0, mcpt.length);
        }
        if (mcnt != null) {
            pad64(out);
            offGran[HostCoreRuntime.SECT_CONTENT_DEFS] = out.size() >>> 6;
            elems[HostCoreRuntime.SECT_CONTENT_DEFS] = 1;
            lens[HostCoreRuntime.SECT_CONTENT_DEFS] = mcnt.length;
            out.write(mcnt, 0, mcnt.length);
        }
        pad64(out);
        byte[] img = out.toByteArray();
        byte[] magic = "CLOTIMG1".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, img, 0, 8);
        Xxh64.putLe32(img, 8, 1);
        Xxh64.putLe32(img, 12, 1);
        HostCoreRuntime.putLe64(img, 16, img.length);
        Xxh64.putLe32(img, 24, 0);
        int sectCount = mcnt != null ? (HostCoreRuntime.SECT_CONTENT_DEFS + 1) : HostCoreRuntime.CLOT_MIN_SECTIONS;
        Xxh64.putLe32(img, 28, sectCount);
        for (int i = 0; i < 16; i++) {
            int base = HostCoreRuntime.CLOT_HEADER_BYTES + i * 16;
            Xxh64.putLe32(img, base, offGran[i]);
            Xxh64.putLe32(img, base + 4, elems[i]);
            HostCoreRuntime.putLe64(img, base + 8, lens[i]);
        }
        Blake3.Hasher h = new Blake3.Hasher();
        h.update(img, 0, 32);
        h.update(img, HostCoreRuntime.CLOT_HEADER_BYTES, img.length - HostCoreRuntime.CLOT_HEADER_BYTES);
        byte[] digest = h.digest();
        System.arraycopy(digest, 0, img, 32, 32);
        return img;
    }

    private static void pad64(ByteArrayOutputStream out) {
        int rem = out.size() & 63;
        if (rem != 0) {
            byte[] zeros = new byte[64 - rem];
            out.write(zeros, 0, zeros.length);
        }
    }

    /** Emits a minimal valid Java 8 class {@code public class <internalName> { public <init>(); public int <method>(int x) { return x + 10; } }}. */
    private static byte[] buildSampleClassBytes(String internalName, String methodName) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(bos);
        d.writeInt(0xCAFEBABE);
        d.writeShort(0);
        d.writeShort(52); // Java 8
        d.writeShort(13); // 12 CP entries (1..12)
        // 1: Utf8 internalName
        d.writeByte(1); d.writeUTF(internalName);
        // 2: Class #1
        d.writeByte(7); d.writeShort(1);
        // 3: Utf8 java/lang/Object
        d.writeByte(1); d.writeUTF("java/lang/Object");
        // 4: Class #3
        d.writeByte(7); d.writeShort(3);
        // 5: Utf8 <init>
        d.writeByte(1); d.writeUTF("<init>");
        // 6: Utf8 ()V
        d.writeByte(1); d.writeUTF("()V");
        // 7: NameAndType #5:#6
        d.writeByte(12); d.writeShort(5); d.writeShort(6);
        // 8: Methodref #4.#7
        d.writeByte(10); d.writeShort(4); d.writeShort(7);
        // 9: Utf8 methodName
        d.writeByte(1); d.writeUTF(methodName);
        // 10: Utf8 (I)I
        d.writeByte(1); d.writeUTF("(I)I");
        // 11: Utf8 Code
        d.writeByte(1); d.writeUTF("Code");
        // 12: Utf8 StackMapTable (unused placeholder)
        d.writeByte(1); d.writeUTF("SourceFile");

        d.writeShort(0x0021); // public super
        d.writeShort(2); // this
        d.writeShort(4); // super
        d.writeShort(0); // interfaces
        d.writeShort(0); // fields
        d.writeShort(2); // methods

        // Method 1: public <init>()V -> aload_0; invokespecial #8; return
        d.writeShort(0x0001); d.writeShort(5); d.writeShort(6); d.writeShort(1);
        d.writeShort(11); d.writeInt(17);
        d.writeShort(1); d.writeShort(1); d.writeInt(5);
        d.writeByte(0x2A); d.writeByte(0xB7); d.writeShort(8); d.writeByte(0xB1);
        d.writeShort(0); d.writeShort(0);

        // Method 2: public int a(int) -> iload_1; bipush 10; iadd; ireturn
        d.writeShort(0x0001); d.writeShort(9); d.writeShort(10); d.writeShort(1);
        d.writeShort(11); d.writeInt(17);
        d.writeShort(2); d.writeShort(2); d.writeInt(5);
        d.writeByte(0x1B); d.writeByte(0x10); d.writeByte(10); d.writeByte(0x60); d.writeByte(0xAC);
        d.writeShort(0); d.writeShort(0);

        d.writeShort(0); // class attributes
        d.flush();
        return bos.toByteArray();
    }

    private static final class ByteArrayClassLoader extends ClassLoader {
        ByteArrayClassLoader(ClassLoader parent) {
            super(parent);
        }
        Class<?> define(String binaryName, byte[] bytes) {
            return defineClass(binaryName, bytes, 0, bytes.length);
        }
    }

    // --- Mock NativeBackend & OffHeapRegion ---

    private static final class HeapRegion implements OffHeapRegion {
        private final long addr;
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

    private static class MockBackend implements NativeBackend {
        interface DispatchCallback {
            int onDispatch(OffHeapRegion frame, long hookBit);
        }

        private long nextAddr = 0x10000000L;
        private final Map<Long, HeapRegion> regions = new LinkedHashMap<Long, HeapRegion>();
        final Map<String, String> configs = Collections.synchronizedMap(new LinkedHashMap<String, String>());
        final List<String> mountedClots = new CopyOnWriteArrayList<String>();
        final AtomicInteger initCalls = new AtomicInteger();
        final AtomicInteger pollControlCalls = new AtomicInteger();
        final AtomicInteger shutdownCalls = new AtomicInteger();
        volatile int initFlagsObserved;
        volatile long initCapsObserved;

        boolean bound = true;
        int abiVer = HostAbi.ABI_VERSION;
        boolean reportSchemaHash = true;
        long schemaHash = HostAbi.ABI_SCHEMA_HASH;
        long hooksMask;
        int nextOutFlags;
        long lastGlLoader;
        DispatchCallback onDispatch;

        @Override public String backendName() { return "mock"; }
        @Override public long hostCapBit() { return HostAbi.HCAP_JNI_8; }
        @Override public boolean bind(String absDllPath) { bound = true; return true; }
        @Override public boolean isBound() { return bound; }

        @Override
        public synchronized OffHeapRegion allocAligned(long bytes, long align) {
            long rem = nextAddr % align;
            if (rem != 0L) {
                nextAddr += (align - rem);
            }
            long addr = nextAddr;
            nextAddr += ((bytes + align - 1L) / align) * align;
            HeapRegion r = new HeapRegion(addr, (int) bytes);
            regions.put(Long.valueOf(addr), r);
            return r;
        }

        private synchronized HeapRegion findRegion(long addr) {
            return regions.get(Long.valueOf(addr));
        }

        @Override public int abiVersion() { return abiVer; }

        @Override
        public int init(long frameAddr, long glLoaderAddr) {
            initCalls.incrementAndGet();
            this.lastGlLoader = glLoaderAddr;
            HeapRegion frame = findRegion(frameAddr);
            if (frame == null) {
                return -1;
            }
            this.initFlagsObserved = frame.getInt(HostAbi.HF_HOST_FLAGS);
            this.initCapsObserved = frame.getLong(HostAbi.HF_HOST_CAPS_MASK);
            frame.putLong(HostAbi.HF_ACTIVE_HOOKS_MASK, hooksMask);
            return 0;
        }

        @Override public void shutdown() { shutdownCalls.incrementAndGet(); }

        @Override
        public int dispatch(long frameAddr, long hookBit) {
            HeapRegion frame = findRegion(frameAddr);
            if (onDispatch != null && frame != null) {
                return onDispatch.onDispatch(frame, hookBit);
            }
            return nextOutFlags;
        }

        @Override public int pollControl(long frameAddr) { pollControlCalls.incrementAndGet(); return 0; }
        @Override public void onResize(long frameAddr, int width, int height) {}

        @Override
        public long mmapClot(long slot, String clotPath) {
            mountedClots.add(clotPath);
            return 4096L;
        }

        @Override public int reloadMod(long slot, String dllPath, String shadowDir) { return 0; }

        @Override
        public int setConfig(long flags, String key, String val) {
            configs.put(key, val);
            return 0;
        }

        @Override
        public long query(long kind, long arg, long outAddr, long outCap) {
            if (kind == HostCoreRuntime.QUERY_ABI_SCHEMA_HASH) {
                if (!reportSchemaHash) {
                    return -1L;
                }
                if (outAddr != 0L && outCap >= 8L) {
                    HeapRegion dst = findRegion(outAddr);
                    if (dst != null) {
                        dst.putLong(0L, schemaHash);
                    }
                }
                return 8L;
            }
            return -1L;
        }

        @Override public int threadEnter() { return 0; }
        @Override public void threadLeave() {}
        @Override public int lastTrap() { return 0; }
        @Override public void releaseFence() {}
        @Override public void acquireFence() {}
        @Override public long loadLongAcquire(long addr) { return 0L; }
        @Override public void storeLongRelease(long addr, long value) {}
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static boolean hasDiagCode(HostDiagRing ring, String code) {
        return findDiag(ring, code) != null;
    }

    private static HostDiagRing.Entry findDiag(HostDiagRing ring, String code) {
        List<HostDiagRing.Entry> entries = ring.snapshot();
        for (int i = 0; i < entries.size(); i++) {
            if (code.equals(entries.get(i).code())) {
                return entries.get(i);
            }
        }
        return null;
    }

    private static void expectThrows(Class<? extends Throwable> expected, String label, ThrowingRunnable r) {
        messageOf(expected, label, r);
    }

    private static String messageOf(Class<? extends Throwable> expected, String label, ThrowingRunnable r) {
        checks++;
        try {
            r.run();
        } catch (Throwable t) {
            if (expected.isInstance(t)) {
                return String.valueOf(t.getMessage());
            }
            throw new AssertionError(label + ": expected " + expected.getName() + ", got " + t, t);
        }
        throw new AssertionError(label + ": expected " + expected.getName() + " but nothing was thrown");
    }

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static void checkEq(long expected, long actual, String msg) {
        checks++;
        if (expected != actual) {
            throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void checkEq(double expected, double actual, String msg) {
        checks++;
        if (Double.compare(expected, actual) != 0) {
            throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void testPlayerInvHighBitMetaIdAndPortListener() {
        checkEq(1008, PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES, "42 * 24 == 1008");
        PlayerInvSync sync = new PlayerInvSync();
        check(sync.registerPlayer(42L), "register player 42");
        int highMeta = 0x80000001;
        check(sync.syncSlot(42L, 41, 0x1122334455667788L, 12, 64, highMeta), "sync carried high-bit meta");
        byte[] snap = new byte[PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES];
        checkEq(1008, sync.encodeInventorySnapshot(42L, snap, 0), "encodeInventorySnapshot 1008 B");
        PlayerInvSync.MirrorStack decoded = PlayerInvSync.decodeStackLe(snap, 41 * PlayerInvSync.PLAYER_SLOT_BYTES);
        checkEq(Integer.toUnsignedLong(highMeta), Integer.toUnsignedLong(decoded.metaId()), "high-bit meta_id preserved");
        checkEq(12, decoded.count(), "count preserved");
        // Negative count and zero itemHash normalize to empty with metaId == 0.
        check(sync.syncSlot(42L, 41, 0x1122334455667788L, -5, 64, highMeta), "negative count clears slot");
        PlayerInvSync.MirrorStack cleared = sync.getCarried(42L);
        check(cleared.isEmpty() && cleared.metaId() == 0 && cleared.count() == 0 && cleared.itemHash() == 0L,
            "negative count normalized to empty");

        PortMirrorContainer.Store store = new PortMirrorContainer.Store();
        final AtomicInteger changes = new AtomicInteger();
        PortMirrorContainer c1 = store.setPort(0, 1, 2, 3, PortMirrorContainer.FACE_UP, 7, new PortMirrorContainer.Slot[] { PortMirrorContainer.Slot.EMPTY });
        store.setChangeListener(new PortMirrorContainer.ChangeListener() {
            @Override public void onSlotChanged(PortMirrorContainer container, int localIdx, PortMirrorContainer.Slot slot) {
                changes.incrementAndGet();
            }
            @Override public void onPortReplaced(PortMirrorContainer container) {
                changes.incrementAndGet();
            }
        });
        PortMirrorContainer c2 = store.setPort(0, 4, 5, 6, PortMirrorContainer.FACE_DOWN, 7, new PortMirrorContainer.Slot[] { PortMirrorContainer.Slot.EMPTY });
        c1.setSlot(0, PortMirrorContainer.Slot.item(0, PortMirrorContainer.PORT_DIR_BOTH, 99L, 1L, 64L, 0));
        c2.setSlot(0, PortMirrorContainer.Slot.item(0, PortMirrorContainer.PORT_DIR_BOTH, 99L, 1L, 64L, 0));
        checkEq(2, changes.get(), "listener fires for existing and newly created ports");
    }

    private static class NoOpBridgeDispatcher implements MarrowBridge.Dispatcher {
        @Override public int onHook(long hookBit) { return 0; }
        @Override public void onInit(Object mc, int versionTag) {}
        @Override public void onTick(Object mc, int versionTag) {}
        @Override public void onShutdown(Object mc) {}
        @Override public void onResize(Object target, int w, int h) {}
        @Override public void onFrameBegin(Object mc) {}
        @Override public void onFrameEnd(Object mc) {}
        @Override public void onWorldPost(Object target, Object mv, Object proj, int versionTag) {}
        @Override public void onHud(Object target, float partialTick, int versionTag) {}
        @Override public void onServerTick(Object server) {}
        @Override public void onPlayerJoin(Object player) {}
        @Override public void onPlayerLeave(Object player) {}
        @Override public void onNetC2S(Object packet) {}
    }

    private static void testMarrowBridgeAdditiveTrampolines() {
        final long prevMask = MarrowBridge.activeHooksMask;
        final MarrowBridge.Dispatcher prevDispatcher = MarrowBridge.dispatcher;
        final MarrowBridge.ErrorSink prevErrorSink = MarrowBridge.errorSink;
        final boolean prevDisableOldLighting = MarrowBridge.isShaderDisableOldLighting();

        final Object src = new Object();
        final Object victim = new Object();
        final Object level = new Object();
        final Object dmgSrc = new Object();
        final Object handler = new Object();
        final Object pkt = new Object();

        try {
            MarrowBridge.resetErrorsForTest();

            // 1. Canonical hook bit parity with HostAbi.
            checkEq(HostAbi.HOOK_COMBAT_DAMAGE, MarrowBridge.HOOK_COMBAT_DAMAGE_BIT,
                "HOOK_COMBAT_DAMAGE_BIT matches HostAbi");
            checkEq(1L << 34, MarrowBridge.HOOK_COMBAT_DAMAGE_BIT,
                "HOOK_COMBAT_DAMAGE_BIT equals bit 34");
            checkEq(HostAbi.HOOK_COMMAND_EXEC, MarrowBridge.HOOK_COMMAND_EXEC_BIT,
                "HOOK_COMMAND_EXEC_BIT matches HostAbi");
            checkEq(1L << 39, MarrowBridge.HOOK_COMMAND_EXEC_BIT,
                "HOOK_COMMAND_EXEC_BIT equals bit 39");

            // 2. Null-dispatcher fast path with bits set.
            MarrowBridge.dispatcher = null;
            MarrowBridge.activeHooksMask = MarrowBridge.HOOK_COMMAND_EXEC_BIT
                | MarrowBridge.HOOK_COMBAT_DAMAGE_BIT
                | HostAbi.HOOK_NET_C2S
                | HostAbi.HOOK_NET_S2C;
            check(!MarrowBridge.onCommandExecVeto(src, "/ping"), "null dispatcher onCommandExecVeto -> false");
            check(!MarrowBridge.onCombatDamage(victim, dmgSrc, 4.0f), "null dispatcher onCombatDamage -> false");
            check(!MarrowBridge.onCombatDamageServer(victim, level, dmgSrc, 6.0f),
                "null dispatcher onCombatDamageServer -> false");
            MarrowBridge.onCustomPayloadC2sWithHandler(handler, pkt);
            MarrowBridge.onCustomPayloadS2c17(handler, pkt);
            checkEq(0L, MarrowBridge.errorCount(), "null dispatcher trampolines emit zero errors");

            // 3. Mask gating for command-exec (bit 39) and combat-damage (bit 34).
            final AtomicInteger cmdCalls = new AtomicInteger();
            final AtomicInteger dmgCalls = new AtomicInteger();
            final AtomicInteger dmgSrvCalls = new AtomicInteger();
            MarrowBridge.dispatcher = new NoOpBridgeDispatcher() {
                @Override public boolean onCommandExecVeto(Object s, String c) {
                    cmdCalls.incrementAndGet();
                    return true;
                }
                @Override public boolean onCombatDamage(Object v, Object ds, float amt) {
                    dmgCalls.incrementAndGet();
                    return true;
                }
                @Override public boolean onCombatDamageServer(Object v, Object lvl, Object ds, float amt) {
                    dmgSrvCalls.incrementAndGet();
                    return true;
                }
            };
            MarrowBridge.activeHooksMask = 0L;
            check(!MarrowBridge.onCommandExecVeto(src, "/ping"), "mask 0 skips onCommandExecVeto");
            check(!MarrowBridge.onCombatDamage(victim, dmgSrc, 1.0f), "mask 0 skips onCombatDamage");
            check(!MarrowBridge.onCombatDamageServer(victim, level, dmgSrc, 2.0f),
                "mask 0 skips onCombatDamageServer");
            MarrowBridge.activeHooksMask = ~MarrowBridge.HOOK_COMMAND_EXEC_BIT;
            check(!MarrowBridge.onCommandExecVeto(src, "/ping"), "only bit 39 enables onCommandExecVeto");
            MarrowBridge.activeHooksMask = ~MarrowBridge.HOOK_COMBAT_DAMAGE_BIT;
            check(!MarrowBridge.onCombatDamage(victim, dmgSrc, 1.0f), "only bit 34 enables onCombatDamage");
            check(!MarrowBridge.onCombatDamageServer(victim, level, dmgSrc, 2.0f),
                "only bit 34 enables onCombatDamageServer");
            checkEq(0, cmdCalls.get(), "gated onCommandExecVeto never called dispatcher");
            checkEq(0, dmgCalls.get(), "gated onCombatDamage never called dispatcher");
            checkEq(0, dmgSrvCalls.get(), "gated onCombatDamageServer never called dispatcher");

            // 4. Default and veto returns for onCommandExecVeto.
            final AtomicReference<Object> seenCmdSrc = new AtomicReference<Object>();
            final AtomicReference<String> seenCmd = new AtomicReference<String>();
            final AtomicInteger seenCmdTag = new AtomicInteger(-1);
            MarrowBridge.dispatcher = new NoOpBridgeDispatcher() {
                @Override public void onCommandExec(Object s, String c, int tag) {
                    seenCmdSrc.set(s);
                    seenCmd.set(c);
                    seenCmdTag.set(tag);
                }
            };
            MarrowBridge.activeHooksMask = MarrowBridge.HOOK_COMMAND_EXEC_BIT;
            check(!MarrowBridge.onCommandExecVeto(src, "/marrow status"),
                "default onCommandExecVeto returns false");
            check(seenCmdSrc.get() == src, "default onCommandExecVeto forwarded source");
            checkEq("/marrow status", seenCmd.get(), "default onCommandExecVeto forwarded command");
            checkEq(0, seenCmdTag.get(), "default onCommandExecVeto forwarded tag 0");
            MarrowBridge.onCommandExec(src, "/marrow ping", HostAbi.MC_1_21_1);
            checkEq(HostAbi.MC_1_21_1, seenCmdTag.get(), "existing onCommandExec signature preserved");

            seenCmdSrc.set(null);
            seenCmd.set(null);
            MarrowBridge.dispatcher = new NoOpBridgeDispatcher() {
                @Override public boolean onCommandExecVeto(Object s, String c) {
                    seenCmdSrc.set(s);
                    seenCmd.set(c);
                    return true;
                }
            };
            check(MarrowBridge.onCommandExecVeto(src, "/marrow veto"),
                "overridden onCommandExecVeto returns true");
            check(seenCmdSrc.get() == src, "overridden onCommandExecVeto received source");
            checkEq("/marrow veto", seenCmd.get(), "overridden onCommandExecVeto received command");

            // 5. Default delegation and override for onCombatDamage / onCombatDamageServer.
            MarrowBridge.dispatcher = new NoOpBridgeDispatcher();
            MarrowBridge.activeHooksMask = MarrowBridge.HOOK_COMBAT_DAMAGE_BIT;
            check(!MarrowBridge.onCombatDamage(victim, dmgSrc, 2.0f), "default onCombatDamage returns false");
            check(!MarrowBridge.onCombatDamageServer(victim, level, dmgSrc, 3.0f),
                "default onCombatDamageServer returns false");

            final AtomicReference<Object> seenVictim = new AtomicReference<Object>();
            final AtomicReference<Object> seenLevel = new AtomicReference<Object>();
            final AtomicReference<Object> seenDmgSrc = new AtomicReference<Object>();
            final float[] seenAmt = new float[1];
            MarrowBridge.dispatcher = new NoOpBridgeDispatcher() {
                @Override public boolean onCombatDamage(Object v, Object ds, float amt) {
                    seenVictim.set(v);
                    seenDmgSrc.set(ds);
                    seenAmt[0] = amt;
                    return true;
                }
            };
            check(MarrowBridge.onCombatDamage(victim, dmgSrc, 3.5f), "onCombatDamage returns true");
            check(seenVictim.get() == victim && seenDmgSrc.get() == dmgSrc, "onCombatDamage forwarded args");
            checkEq(3.5d, seenAmt[0], "onCombatDamage forwarded amount");
            seenVictim.set(null);
            seenDmgSrc.set(null);
            seenAmt[0] = 0.0f;
            check(MarrowBridge.onCombatDamageServer(victim, level, dmgSrc, 7.25f),
                "default onCombatDamageServer delegates to onCombatDamage");
            check(seenVictim.get() == victim && seenDmgSrc.get() == dmgSrc,
                "default onCombatDamageServer forwarded victim and source");
            checkEq(7.25d, seenAmt[0], "default onCombatDamageServer forwarded amount");

            seenVictim.set(null);
            seenLevel.set(null);
            seenDmgSrc.set(null);
            seenAmt[0] = 0.0f;
            MarrowBridge.dispatcher = new NoOpBridgeDispatcher() {
                @Override public boolean onCombatDamageServer(Object v, Object lvl, Object ds, float amt) {
                    seenVictim.set(v);
                    seenLevel.set(lvl);
                    seenDmgSrc.set(ds);
                    seenAmt[0] = amt;
                    return true;
                }
            };
            check(!MarrowBridge.onCombatDamage(victim, dmgSrc, 1.5f),
                "onCombatDamage stays false when only server overload overridden");
            check(MarrowBridge.onCombatDamageServer(victim, level, dmgSrc, 9.0f),
                "overridden onCombatDamageServer returns true");
            check(seenVictim.get() == victim && seenLevel.get() == level && seenDmgSrc.get() == dmgSrc,
                "overridden onCombatDamageServer forwarded all refs");
            checkEq(9.0d, seenAmt[0], "overridden onCombatDamageServer forwarded amount");

            // 6. Custom payload forwarding (1.7.10 C17 handler-preserving and S3F client payload).
            final AtomicInteger legacyNetCalls = new AtomicInteger();
            final AtomicReference<Object> seenNetPkt = new AtomicReference<Object>();
            final AtomicReference<Object> seenC2sHandler = new AtomicReference<Object>();
            final AtomicReference<Object> seenC2sPkt = new AtomicReference<Object>();
            final AtomicReference<Object> seenS2cHandler = new AtomicReference<Object>();
            final AtomicReference<Object> seenS2cPkt = new AtomicReference<Object>();
            MarrowBridge.activeHooksMask = 0L;
            MarrowBridge.dispatcher = new NoOpBridgeDispatcher() {
                @Override public void onNetC2S(Object packet) {
                    legacyNetCalls.incrementAndGet();
                    seenNetPkt.set(packet);
                }
            };
            MarrowBridge.onCustomPayloadC2sWithHandler(handler, pkt);
            checkEq(1, legacyNetCalls.get(), "default onCustomPayloadC2sWithHandler forwards to onNetC2S");
            check(seenNetPkt.get() == pkt, "default onCustomPayloadC2sWithHandler forwards exact packet");
            MarrowBridge.onCustomPayloadS2c17(handler, pkt);
            checkEq(0L, MarrowBridge.errorCount(), "default onCustomPayloadS2c17 is a clean no-op");

            legacyNetCalls.set(0);
            MarrowBridge.dispatcher = new NoOpBridgeDispatcher() {
                @Override public void onNetC2S(Object packet) {
                    legacyNetCalls.incrementAndGet();
                }
                @Override public void onCustomPayloadC2sWithHandler(Object h, Object p) {
                    seenC2sHandler.set(h);
                    seenC2sPkt.set(p);
                }
                @Override public void onCustomPayloadS2c17(Object h, Object p) {
                    seenS2cHandler.set(h);
                    seenS2cPkt.set(p);
                }
            };
            MarrowBridge.onCustomPayloadC2sWithHandler(handler, pkt);
            MarrowBridge.onCustomPayloadS2c17(handler, pkt);
            checkEq(0, legacyNetCalls.get(), "overridden onCustomPayloadC2sWithHandler skips 1-arg onNetC2S");
            check(seenC2sHandler.get() == handler && seenC2sPkt.get() == pkt,
                "overridden onCustomPayloadC2sWithHandler forwarded handler and packet");
            check(seenS2cHandler.get() == handler && seenS2cPkt.get() == pkt,
                "overridden onCustomPayloadS2c17 forwarded handler and packet");

            // 7. Non-fatal error routing plus VirtualMachineError and ThreadDeath propagation.
            final List<String> errHooks = new ArrayList<String>();
            final Throwable[] toThrow = new Throwable[1];
            MarrowBridge.errorSink = new MarrowBridge.ErrorSink() {
                @Override public void onHookError(String hook, Throwable error) {
                    errHooks.add(hook);
                }
            };
            MarrowBridge.activeHooksMask = MarrowBridge.HOOK_COMMAND_EXEC_BIT
                | MarrowBridge.HOOK_COMBAT_DAMAGE_BIT;
            MarrowBridge.dispatcher = new NoOpBridgeDispatcher() {
                private void failNow() {
                    Throwable t = toThrow[0];
                    if (t instanceof RuntimeException) {
                        throw (RuntimeException) t;
                    }
                    throw (Error) t;
                }
                @Override public boolean onCommandExecVeto(Object s, String c) { failNow(); return true; }
                @Override public boolean onCombatDamage(Object v, Object ds, float amt) { failNow(); return true; }
                @Override public boolean onCombatDamageServer(Object v, Object lvl, Object ds, float amt) {
                    failNow();
                    return true;
                }
                @Override public void onCustomPayloadC2sWithHandler(Object h, Object p) { failNow(); }
                @Override public void onCustomPayloadS2c17(Object h, Object p) { failNow(); }
            };

            final RuntimeException boomRt = new IllegalStateException("synthetic-hook-failure");
            toThrow[0] = boomRt;
            check(!MarrowBridge.onCommandExecVeto(src, "/boom"), "onCommandExecVeto returns false on error");
            check(!MarrowBridge.onCombatDamage(victim, dmgSrc, 1.0f), "onCombatDamage returns false on error");
            check(!MarrowBridge.onCombatDamageServer(victim, level, dmgSrc, 1.0f),
                "onCombatDamageServer returns false on error");
            MarrowBridge.onCustomPayloadC2sWithHandler(handler, pkt);
            MarrowBridge.onCustomPayloadS2c17(handler, pkt);
            checkEq(5L, MarrowBridge.errorCount(), "5 non-fatal errors counted");
            checkEq(Arrays.asList(
                "onCommandExecVeto",
                "onCombatDamage",
                "onCombatDamageServer",
                "onCustomPayloadC2sWithHandler",
                "onCustomPayloadS2c17"
            ), errHooks, "all 5 hook names routed to errorSink");
            check(MarrowBridge.lastError() == boomRt, "lastError captured latest RuntimeException");

            final Throwable[] fatalErrors = new Throwable[] {
                new InternalError("synthetic-vme")
            };
            for (int f = 0; f < fatalErrors.length; f++) {
                final Throwable fatal = fatalErrors[f];
                toThrow[0] = fatal;
                for (int i = 0; i < 5; i++) {
                    Throwable caught = null;
                    try {
                        switch (i) {
                            case 0: MarrowBridge.onCommandExecVeto(src, "/fatal"); break;
                            case 1: MarrowBridge.onCombatDamage(victim, dmgSrc, 1.0f); break;
                            case 2: MarrowBridge.onCombatDamageServer(victim, level, dmgSrc, 1.0f); break;
                            case 3: MarrowBridge.onCustomPayloadC2sWithHandler(handler, pkt); break;
                            default: MarrowBridge.onCustomPayloadS2c17(handler, pkt); break;
                        }
                    } catch (Throwable t) {
                        caught = t;
                    }
                    check(caught == fatal,
                        "trampoline " + i + " rethrew exact " + fatal.getClass().getSimpleName());
                }
            }
            checkEq(10L, MarrowBridge.errorCount(), "fatal errors reported to errorSink before rethrow");

            // 8. oldLighting bypass fast-path flag toggle and reset.
            check(!prevDisableOldLighting, "shaderDisableOldLighting defaults to false");
            MarrowBridge.setShaderDisableOldLighting(true);
            check(MarrowBridge.isShaderDisableOldLighting(), "shaderDisableOldLighting toggled true");
            MarrowBridge.setShaderDisableOldLighting(false);
            check(!MarrowBridge.isShaderDisableOldLighting(), "shaderDisableOldLighting toggled false");
            MarrowBridge.setShaderDisableOldLighting(true);
        } finally {
            MarrowBridge.activeHooksMask = prevMask;
            MarrowBridge.dispatcher = prevDispatcher;
            MarrowBridge.errorSink = prevErrorSink;
            MarrowBridge.setShaderDisableOldLighting(prevDisableOldLighting);
            MarrowBridge.resetErrorsForTest();
        }
        check(!MarrowBridge.isShaderDisableOldLighting(),
            "shaderDisableOldLighting restored to false in finally");
    }

    private static final String[] MC_1710_VERIFY_LIBS = {
        "org/lwjgl/lwjgl/lwjgl/2.9.4-nightly-20150209/lwjgl-2.9.4-nightly-20150209.jar",
        "org/lwjgl/lwjgl/lwjgl_util/2.9.4-nightly-20150209/lwjgl_util-2.9.4-nightly-20150209.jar",
        "com/google/guava/guava/17.0/guava-17.0.jar",
        "com/google/guava/guava/15.0/guava-15.0.jar",
        "com/google/code/gson/gson/2.2.4/gson-2.2.4.jar",
        "io/netty/netty-all/4.0.10.Final/netty-all-4.0.10.Final.jar",
        "com/mojang/netty/1.8.8/netty-1.8.8.jar",
        "com/mojang/authlib/1.5.21/authlib-1.5.21.jar",
        "com/mojang/realms/1.3.5/realms-1.3.5.jar",
        "org/apache/logging/log4j/log4j-api/2.0-beta9-fixed/log4j-api-2.0-beta9-fixed.jar",
        "org/apache/logging/log4j/log4j-core/2.0-beta9-fixed/log4j-core-2.0-beta9-fixed.jar",
        "commons-io/commons-io/2.4/commons-io-2.4.jar",
        "org/apache/commons/commons-lang3/3.1/commons-lang3-3.1.jar",
        "commons-codec/commons-codec/1.9/commons-codec-1.9.jar",
        "commons-compress/commons-compress/1.8.1/commons-compress-1.8.1.jar",
        "org/apache/commons/commons-compress/1.8.1/commons-compress-1.8.1.jar",
        "net/sf/trove4j/trove4j/3.0.3/trove4j-3.0.3.jar",
        "java3d/vecmath/1.3.1/vecmath-1.3.1.jar",
        "com/ibm/icu/icu4j-core-mojang/51.2/icu4j-core-mojang-51.2.jar",
        "net/sf/jopt-simple/jopt-simple/4.5/jopt-simple-4.5.jar",
        "tv/twitch/twitch/5.16/twitch-5.16.jar",
        "com/paulscode/codecjorbis/20101023/codecjorbis-20101023.jar",
        "com/paulscode/codecwav/20101023/codecwav-20101023.jar",
        "com/paulscode/libraryjavasound/20101123/libraryjavasound-20101123.jar",
        "com/paulscode/librarylwjglopenal/20100824/librarylwjglopenal-20100824.jar",
        "com/paulscode/soundsystem/20120107/soundsystem-20120107.jar"
    };

    private static Class<?> defineOneClass(final String binaryName, final byte[] bytes) throws ClassNotFoundException {
        ClassLoader cl = new ClassLoader(HostCoreIntegrationTest.class.getClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                if (binaryName.equals(name)) {
                    return defineClass(name, bytes, 0, bytes.length);
                }
                return super.findClass(name);
            }
        };
        return cl.loadClass(binaryName);
    }

    private static byte[] buildSynthMc17HookTarget(String internalName) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(bos);
        d.writeInt(0xCAFEBABE);
        d.writeShort(0);
        d.writeShort(52);
        d.writeShort(19);
        d.writeByte(1); d.writeUTF(internalName);                                       // 1
        d.writeByte(7); d.writeShort(1);                                                // 2
        d.writeByte(1); d.writeUTF("java/lang/Object");                                 // 3
        d.writeByte(7); d.writeShort(3);                                                // 4
        d.writeByte(1); d.writeUTF("<init>");                                           // 5
        d.writeByte(1); d.writeUTF("()V");                                              // 6
        d.writeByte(12); d.writeShort(5); d.writeShort(6);                              // 7
        d.writeByte(10); d.writeShort(4); d.writeShort(7);                              // 8
        d.writeByte(1); d.writeUTF("Code");                                             // 9
        d.writeByte(1); d.writeUTF("execCmd");                                          // 10
        d.writeByte(1); d.writeUTF("(Ljava/lang/Object;Ljava/lang/String;)I");          // 11
        d.writeByte(1); d.writeUTF("hurt17");                                           // 12
        d.writeByte(1); d.writeUTF("(Ljava/lang/Object;F)Z");                           // 13
        d.writeByte(1); d.writeUTF("recvC2s");                                          // 14
        d.writeByte(1); d.writeUTF("(Ljava/lang/Object;)V");                            // 15
        d.writeByte(1); d.writeUTF("recvS2c");                                          // 16
        d.writeByte(1); d.writeUTF("unused");                                           // 17
        d.writeByte(1); d.writeUTF("unused2");                                          // 18
        d.writeShort(0x0021); // public super
        d.writeShort(2);
        d.writeShort(4);
        d.writeShort(0); // interfaces
        d.writeShort(0); // fields
        d.writeShort(5); // methods
        writeSimpleMethod(d, 0x0001, 5, 6, 9, 1, 1, new byte[] { 0x2A, (byte) 0xB7, 0x00, 0x08, (byte) 0xB1 });
        writeSimpleMethod(d, 0x0001, 10, 11, 9, 1, 3, new byte[] { 0x10, 42, (byte) 0xAC });
        writeSimpleMethod(d, 0x0001, 12, 13, 9, 1, 3, new byte[] { 0x04, (byte) 0xAC });
        writeSimpleMethod(d, 0x0001, 14, 15, 9, 0, 2, new byte[] { (byte) 0xB1 });
        writeSimpleMethod(d, 0x0001, 16, 15, 9, 0, 2, new byte[] { (byte) 0xB1 });
        d.writeShort(0); // attrs
        d.flush();
        return bos.toByteArray();
    }

    private static void writeSimpleMethod(
        DataOutputStream d,
        int access,
        int nameIdx,
        int descIdx,
        int codeAttrIdx,
        int maxStack,
        int maxLocals,
        byte[] code
    ) throws IOException {
        d.writeShort(access);
        d.writeShort(nameIdx);
        d.writeShort(descIdx);
        d.writeShort(1);
        d.writeShort(codeAttrIdx);
        d.writeInt(12 + code.length);
        d.writeShort(maxStack);
        d.writeShort(maxLocals);
        d.writeInt(code.length);
        d.write(code);
        d.writeShort(0);
        d.writeShort(0);
    }

    private static Path discoverPrismLauncherRoot() {
        String env = System.getenv("MARROW_PRISM_DIR");
        if (env != null && !env.trim().isEmpty()) {
            return Paths.get(env.trim());
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            String appData = System.getenv("APPDATA");
            if (appData != null && !appData.trim().isEmpty()) {
                return Paths.get(appData.trim(), "PrismLauncher");
            }
        } else {
            String home = System.getenv("HOME");
            if (home == null || home.trim().isEmpty()) {
                home = System.getProperty("user.home", "");
            }
            if (!home.trim().isEmpty()) {
                return os.contains("mac")
                    ? Paths.get(home.trim(), "Library", "Application Support", "PrismLauncher")
                    : Paths.get(home.trim(), ".local", "share", "PrismLauncher");
            }
        }
        return null;
    }

    private static String[] extractBloodStrings(String line) {
        List<String> out = new ArrayList<String>(6);
        int n = line.length();
        int i = 0;
        while (i < n) {
            if (line.charAt(i) != '"') {
                i++;
                continue;
            }
            i++;
            StringBuilder sb = new StringBuilder();
            while (i < n && line.charAt(i) != '"') {
                char c = line.charAt(i);
                if (c == '\\' && i + 1 < n) {
                    sb.append(line.charAt(i + 1));
                    i += 2;
                } else {
                    sb.append(c);
                    i++;
                }
            }
            if (i < n && line.charAt(i) == '"') {
                i++;
                out.add(sb.toString().replace("$$", "$"));
            }
        }
        return out.toArray(new String[0]);
    }

    private static byte[] readJarEntryBytes(JarFile jf, String entryName) throws IOException {
        JarEntry je = jf.getJarEntry(entryName);
        if (je == null) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(1024, (int) je.getSize()));
        byte[] buf = new byte[8192];
        try (InputStream in = jf.getInputStream(je)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    private static Set<String> readMethodRefs(byte[] cf) {
        int cpCount = ((cf[8] & 0xFF) << 8) | (cf[9] & 0xFF);
        String[] utf8 = new String[cpCount];
        int[] clsNameIdx = new int[cpCount];
        int[] natNameIdx = new int[cpCount];
        int[] natDescIdx = new int[cpCount];
        int[] refClsIdx = new int[cpCount];
        int[] refNatIdx = new int[cpCount];
        int pos = 10;
        for (int i = 1; i < cpCount; i++) {
            int tag = cf[pos++] & 0xFF;
            switch (tag) {
                case 1: {
                    int len = ((cf[pos] & 0xFF) << 8) | (cf[pos + 1] & 0xFF);
                    pos += 2;
                    utf8[i] = new String(cf, pos, len, StandardCharsets.UTF_8);
                    pos += len;
                    break;
                }
                case 3:
                case 4:
                case 17:
                case 18:
                    pos += 4;
                    break;
                case 5:
                case 6:
                    pos += 8;
                    i++;
                    break;
                case 7:
                    clsNameIdx[i] = ((cf[pos] & 0xFF) << 8) | (cf[pos + 1] & 0xFF);
                    pos += 2;
                    break;
                case 8:
                case 16:
                case 19:
                case 20:
                    pos += 2;
                    break;
                case 9:
                case 11:
                    pos += 4;
                    break;
                case 10:
                    refClsIdx[i] = ((cf[pos] & 0xFF) << 8) | (cf[pos + 1] & 0xFF);
                    refNatIdx[i] = ((cf[pos + 2] & 0xFF) << 8) | (cf[pos + 3] & 0xFF);
                    pos += 4;
                    break;
                case 12:
                    natNameIdx[i] = ((cf[pos] & 0xFF) << 8) | (cf[pos + 1] & 0xFF);
                    natDescIdx[i] = ((cf[pos + 2] & 0xFF) << 8) | (cf[pos + 3] & 0xFF);
                    pos += 4;
                    break;
                case 15:
                    pos += 3;
                    break;
                default:
                    throw new IllegalArgumentException("Unexpected constant pool tag " + tag + " at index " + i);
            }
        }
        Set<String> refs = new HashSet<String>();
        for (int i = 1; i < cpCount; i++) {
            if (refClsIdx[i] != 0 && refNatIdx[i] != 0) {
                String owner = utf8[clsNameIdx[refClsIdx[i]]];
                String name = utf8[natNameIdx[refNatIdx[i]]];
                String desc = utf8[natDescIdx[refNatIdx[i]]];
                if (owner != null && name != null && desc != null) {
                    refs.add(owner + "." + name + desc);
                }
            }
        }
        return refs;
    }

    private static String formatFirstVerifyError(List<VerifyError> errs) {
        if (errs == null || errs.isEmpty()) {
            return "";
        }
        return ": " + errs.get(0);
    }

    private static final class ClassFileVerifier {
        private final Object classFile;
        private final Method verifyMethod;

        private ClassFileVerifier(Object classFile, Method verifyMethod) {
            this.classFile = classFile;
            this.verifyMethod = verifyMethod;
        }

        static ClassFileVerifier create(ClassLoader resolverLoader, boolean fallbackToObject) throws Exception {
            Class<?> cfCls;
            try {
                cfCls = Class.forName("java.lang.classfile.ClassFile");
            } catch (ClassNotFoundException e) {
                String spec = System.getProperty("java.specification.version", "8");
                if (!spec.startsWith("1.") && Integer.parseInt(spec) >= 24) {
                    throw new IllegalStateException("JDK " + spec + " missing ClassFile API", e);
                }
                return null;
            }
            Class<?> chrCls = Class.forName("java.lang.classfile.ClassHierarchyResolver");
            Class<?> optCls = Class.forName("java.lang.classfile.ClassFile$Option");
            Class<?> chrOptCls = Class.forName("java.lang.classfile.ClassFile$ClassHierarchyResolverOption");
            Object resLoader = chrCls.getMethod("ofResourceParsing", ClassLoader.class).invoke(null, resolverLoader);
            Object defRes = chrCls.getMethod("defaultResolver").invoke(null);
            Object combined = chrCls.getMethod("orElse", chrCls).invoke(resLoader, defRes);
            if (fallbackToObject) {
                Class<?> cdCls = Class.forName("java.lang.constant.ClassDesc");
                Class<?> chiCls = Class.forName("java.lang.classfile.ClassHierarchyResolver$ClassHierarchyInfo");
                Object cdObject = cdCls.getMethod("of", String.class).invoke(null, "java.lang.Object");
                final Object objInfo = chiCls.getMethod("ofClass", cdCls).invoke(null, cdObject);
                Object fallback = Proxy.newProxyInstance(
                    chrCls.getClassLoader(),
                    new Class<?>[] { chrCls },
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            if ("getClassInfo".equals(method.getName())) {
                                return objInfo;
                            }
                            return null;
                        }
                    });
                combined = chrCls.getMethod("orElse", chrCls).invoke(combined, fallback);
            }
            Object opt = chrOptCls.getMethod("of", chrCls).invoke(null, combined);
            Object optArr = Array.newInstance(optCls, 1);
            Array.set(optArr, 0, opt);
            Object cf = cfCls.getMethod("of", optArr.getClass()).invoke(null, optArr);
            Method vm = cfCls.getMethod("verify", byte[].class);
            return new ClassFileVerifier(cf, vm);
        }

        @SuppressWarnings("unchecked")
        List<VerifyError> verify(byte[] bytes) throws Exception {
            return (List<VerifyError>) verifyMethod.invoke(classFile, new Object[] { bytes });
        }
    }

    private static void deleteRecursive(Path root) throws IOException {
        if (root == null || !Files.exists(root)) {
            return;
        }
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