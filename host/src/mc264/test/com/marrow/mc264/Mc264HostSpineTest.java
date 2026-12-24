package com.marrow.mc264;

import com.marrow.hostcore.BulkNetScheduler;
import com.marrow.hostcore.ContainerTransfer;
import com.marrow.hostcore.HostAbi;
import com.marrow.hostcore.HostCoreRuntime;
import com.marrow.hostcore.HostDiagRing;
import com.marrow.hostcore.McntDefs;
import com.marrow.hostcore.NativeBackend;
import com.marrow.hostcore.OffHeapRegion;
import com.marrow.hostcore.PackSyncCodec;
import com.marrow.hostcore.VersionPolicy;
import com.marrow.hostcore.VirtualPackV2;
import com.marrow.hostcore.WorldIdentity;
import com.marrow.hostcore.Xxh64;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.resources.Identifier;

/**
 * Direct-typed Minecraft {@code 26.4.1} unit tests for {@link MarrowPayload} pre-allocation caps,
 * {@link Mc264Adapter#wrapPayloadCodec}, {@link MarrowPackResources#knownPackVersion}, and
 * {@link Mc264Adapter#onServerCustomPayload} unauthenticated {@code player == null} filtering.
 *
 * <p>Matches {@link Mc264StackSerializerTest}: when {@code MARROW_MC264_CP} is a compile-only
 * classpath missing {@code netty-codec-base}, the Netty/packet-codec checks report {@code SKIPPED}
 * instead of failing {@code Identifier.<clinit>}. Pass {@code MARROW_MC264_RUNTIME_CP} to run them.
 */
public final class Mc264HostSpineTest {
    private static final String[] REQUIRED_NET_RESOURCES = {
        "io/netty/handler/codec/EncoderException.class",
        "io/netty/handler/codec/DecoderException.class",
        "org/slf4j/LoggerFactory.class",
        "com/mojang/logging/LogUtils.class"
    };

    private static int passed;

    private Mc264HostSpineTest() {}

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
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

    private static boolean hasRuntimeResources(String[] resources) {
        ClassLoader cl = Mc264HostSpineTest.class.getClassLoader();
        for (String res : resources) {
            if (cl.getResource(res) == null) {
                return false;
            }
        }
        return true;
    }

    public static void main(String[] args) throws Exception {
        if (!hasRuntimeResources(REQUIRED_NET_RESOURCES)) {
            System.out.println(
                "[Mc264HostSpineTest] SKIPPED: compile-only MARROW_MC264_CP (set MARROW_MC264_RUNTIME_CP for netty-codec/logging)"
            );
            return;
        }
        Runner.runAll();
        System.out.println("[Mc264HostSpineTest] PASS (" + passed + " checks)");
    }

    /** Isolated holder so {@code main} can skip before verifying/initializing Minecraft classes. */
    private static final class Runner {
        private Runner() {}

        static void runAll() throws Exception {
            testMarrowPayloadCodecBounds();
            testWrapPayloadCodecC2sAndS2c();
            testMarrowPackResourcesKnownPackVersion();
            testOnServerCustomPayloadRejectsNullPlayer();
        }

        private static void testMarrowPayloadCodecBounds() {
            CustomPacketPayload.Type<MarrowPayload> type = MarrowPayload.typeFor(PackSyncCodec.CHANNEL_PACK_SYNC);
            checkThrowsIae(() -> MarrowPayload.codecFor(type, -1), "codecFor rejects negative maxBytes");
            checkThrowsIae(
                () -> MarrowPayload.codecFor(type, MarrowPayload.MAX_PAYLOAD_BYTES + 1),
                "codecFor rejects maxBytes > 1 MiB"
            );

            StreamCodec<FriendlyByteBuf, MarrowPayload> c2s =
                MarrowPayload.codecFor(type, MarrowPayload.MAX_C2S_PAYLOAD_BYTES);

            // Exact 32,767 B succeeds both directions.
            byte[] exact = new byte[MarrowPayload.MAX_C2S_PAYLOAD_BYTES];
            exact[0] = 0x4D;
            exact[exact.length - 1] = 0x7E;
            ByteBuf encRaw = Unpooled.buffer(exact.length);
            try {
                FriendlyByteBuf buf = new FriendlyByteBuf(encRaw);
                c2s.encode(buf, new MarrowPayload(type, exact));
                MarrowPayload dec = c2s.decode(buf);
                check(Arrays.equals(exact, dec.data()), "C2S codec round-trips exact 32,767 B");
            } finally {
                encRaw.release();
            }

            // Oversized frame is rejected BEFORE readBytes/allocation (even at Integer.MAX_VALUE).
            AtomicBoolean readCalled = new AtomicBoolean(false);
            FriendlyByteBuf hugeBuf = new FriendlyByteBuf(Unpooled.EMPTY_BUFFER) {
                @Override
                public int readableBytes() {
                    return Integer.MAX_VALUE;
                }

                @Override
                public FriendlyByteBuf readBytes(byte[] dst) {
                    readCalled.set(true);
                    return this;
                }
            };
            checkThrowsIae(() -> c2s.decode(hugeBuf), "C2S codec rejects Integer.MAX_VALUE before allocating");
            check(!readCalled.get(), "C2S codec did not call readBytes on oversized frame");

            ByteBuf overRaw = Unpooled.wrappedBuffer(new byte[MarrowPayload.MAX_C2S_PAYLOAD_BYTES + 1]);
            try {
                FriendlyByteBuf overBuf = new FriendlyByteBuf(overRaw);
                checkThrowsIae(() -> c2s.decode(overBuf), "C2S codec rejects 32,768 B on decode");
                check(overBuf.readerIndex() == 0, "C2S codec leaves readerIndex at 0 on reject");
            } finally {
                overRaw.release();
            }

            // Encode also enforces maxBytes.
            ByteBuf outRaw = Unpooled.buffer(16);
            try {
                FriendlyByteBuf outBuf = new FriendlyByteBuf(outRaw);
                MarrowPayload over = new MarrowPayload(type, new byte[MarrowPayload.MAX_C2S_PAYLOAD_BYTES + 1]);
                checkThrowsIae(() -> c2s.encode(outBuf, over), "C2S codec rejects 32,768 B on encode");
                check(outBuf.writerIndex() == 0, "C2S codec writes 0 bytes on encode reject");
            } finally {
                outRaw.release();
            }

            // Default (S2C) codec keeps 1 MiB limit and rejects 1 MiB + 1.
            StreamCodec<FriendlyByteBuf, MarrowPayload> s2c = MarrowPayload.codecFor(type);
            byte[] oneMib = new byte[MarrowPayload.MAX_PAYLOAD_BYTES];
            oneMib[oneMib.length - 1] = 0x5A;
            ByteBuf s2cRaw = Unpooled.wrappedBuffer(oneMib);
            try {
                MarrowPayload dec = s2c.decode(new FriendlyByteBuf(s2cRaw));
                check(dec.data().length == MarrowPayload.MAX_PAYLOAD_BYTES && dec.data()[oneMib.length - 1] == 0x5A,
                    "S2C codec accepts 1 MiB");
            } finally {
                s2cRaw.release();
            }
            FriendlyByteBuf s2cOver = new FriendlyByteBuf(Unpooled.EMPTY_BUFFER) {
                @Override
                public int readableBytes() {
                    return MarrowPayload.MAX_PAYLOAD_BYTES + 1;
                }
            };
            checkThrowsIae(() -> s2c.decode(s2cOver), "S2C codec rejects 1 MiB + 1 before allocating");
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        private static void testWrapPayloadCodecC2sAndS2c() {
            CustomPacketPayload.FallbackProvider<FriendlyByteBuf> c2sFallback =
                id -> DiscardedPayload.codec(id, MarrowPayload.MAX_C2S_PAYLOAD_BYTES);
            CustomPacketPayload.FallbackProvider<FriendlyByteBuf> s2cFallback =
                id -> DiscardedPayload.codec(id, MarrowPayload.MAX_PAYLOAD_BYTES);

            StreamCodec c2sWrapped = Mc264Adapter.wrapPayloadCodec(c2sFallback, List.of());
            StreamCodec s2cWrapped = Mc264Adapter.wrapPayloadCodec(s2cFallback, List.of());

            for (String ch : List.of(
                PackSyncCodec.CHANNEL_PACK_SYNC,
                PackSyncCodec.CHANNEL_CFG_SYNC,
                PackSyncCodec.CHANNEL_XRAY,
                McntDefs.CHANNEL_MARROW_RAW
            )) {
                ByteBuf okBuf = Unpooled.buffer();
                try {
                    FriendlyByteBuf fb = new FriendlyByteBuf(okBuf);
                    fb.writeIdentifier(Identifier.parse(ch));
                    fb.writeBytes(new byte[MarrowPayload.MAX_C2S_PAYLOAD_BYTES]);
                    Object decoded = c2sWrapped.decode(fb);
                    check(decoded instanceof MarrowPayload mp && mp.data().length == MarrowPayload.MAX_C2S_PAYLOAD_BYTES,
                        "wrapped C2S codec accepts 32,767 B on " + ch);
                } finally {
                    okBuf.release();
                }

                ByteBuf overBuf = Unpooled.buffer();
                try {
                    FriendlyByteBuf fb = new FriendlyByteBuf(overBuf);
                    fb.writeIdentifier(Identifier.parse(ch));
                    fb.writeBytes(new byte[MarrowPayload.MAX_C2S_PAYLOAD_BYTES + 1]);
                    checkThrowsIae(() -> c2sWrapped.decode(fb), "wrapped C2S codec rejects 32,768 B on " + ch);
                } finally {
                    overBuf.release();
                }
            }

            // Wrapped S2C codec still accepts > 32,767 B (e.g. 64 KiB DATA_CHUNK / OFFER).
            ByteBuf s2cBuf = Unpooled.buffer();
            try {
                FriendlyByteBuf fb = new FriendlyByteBuf(s2cBuf);
                fb.writeIdentifier(Identifier.parse(PackSyncCodec.CHANNEL_PACK_SYNC));
                fb.writeBytes(new byte[65_536]);
                Object decoded = s2cWrapped.decode(fb);
                check(decoded instanceof MarrowPayload mp && mp.data().length == 65_536,
                    "wrapped S2C codec accepts 65,536 B on marrow:pack_sync");
            } finally {
                s2cBuf.release();
            }
        }

        private static void testMarrowPackResourcesKnownPackVersion() {
            VirtualPackV2 vp = new VirtualPackV2(HostAbi.MC_26_4_1);
            String empty = MarrowPackResources.knownPackVersion(vp);
            check(!"1.0".equals(empty), "KnownPack.version is not hardcoded 1.0");
            check("00000000000000000000000000000000".equals(empty), "empty pack digest is 32 zeros");

            vp.setRequiredPackHash(0x1122334455667788L);
            String vA = MarrowPackResources.knownPackVersion(vp);
            check(vA.length() == 32 && !vA.equals(empty), "requiredPackHash updates KnownPack.version");

            vp.setRequiredPackHash(0x8877665544332211L);
            String vB = MarrowPackResources.knownPackVersion(vp);
            check(!vB.equals(vA), "distinct requiredPackHash gives distinct KnownPack.version");

            mountSingleEntry(vp, 0, "data/demo/tags/item/ingots.json", "{\"values\":[\"minecraft:iron_ingot\"]}");
            String vData1 = MarrowPackResources.knownPackVersion(vp);
            check(!vData1.equals(vB), "server data entry updates KnownPack.version");

            mountSingleEntry(vp, 1, "assets/clientonly/lang/en_us.json", "{\"k\":\"v\"}");
            String vWithClient = MarrowPackResources.knownPackVersion(vp);
            check(vData1.equals(vWithClient), "client-only assets do not perturb SERVER_DATA KnownPack.version");

            vp.clear();
            check(empty.equals(MarrowPackResources.knownPackVersion(vp)), "clear() resets KnownPack.version");
        }

        private static void mountSingleEntry(VirtualPackV2 vp, int slot, String path, String content) {
            byte[] p = path.getBytes(StandardCharsets.UTF_8);
            byte[] d = content.getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream arenaOut = new ByteArrayOutputStream();
            arenaOut.write(p, 0, p.length);
            arenaOut.write(d, 0, d.length);
            while ((arenaOut.size() & 63) != 0) {
                arenaOut.write(0);
            }
            byte[] vfs = new byte[VirtualPackV2.ASSET_ENTRY_STRIDE];
            ByteBuffer bb = ByteBuffer.wrap(vfs).order(ByteOrder.LITTLE_ENDIAN);
            bb.putLong(0, Xxh64.hash(p, 0, p.length, 0L));
            bb.putInt(8, 0);
            bb.putInt(12, p.length);
            bb.putLong(16, p.length);
            bb.putInt(24, d.length);
            bb.putInt(28, 0);
            vp.mountSlot(slot, vfs, arenaOut.toByteArray());
        }

        private static void testOnServerCustomPayloadRejectsNullPlayer() throws IOException {
            Path tmp = Files.createTempDirectory("marrow-mc264-spine-");
            HostCoreRuntime rt = new HostCoreRuntime(
                NativeBackend.create(), tmp, HostAbi.MC_26_4_1, true, false, true
            );
            Mc264Adapter adapter = new Mc264Adapter(rt);
            try {
                adapter.install();
                byte[] body = "spoof".getBytes(StandardCharsets.UTF_8);
                byte[] rawFrame = new byte[(int) HostAbi.PACKET_HEADER_BYTES + body.length];
                ByteBuffer bb = ByteBuffer.wrap(rawFrame).order(ByteOrder.LITTLE_ENDIAN);
                bb.putLong(0, Xxh64.hash("demo:chan"));
                bb.putInt(8, 42);
                bb.putInt(12, body.length);
                System.arraycopy(body, 0, rawFrame, (int) HostAbi.PACKET_HEADER_BYTES, body.length);

                for (String ch : List.of(
                    McntDefs.CHANNEL_MARROW_RAW,
                    ContainerTransfer.CHANNEL,
                    BulkNetScheduler.CHANNEL,
                    PackSyncCodec.CHANNEL_XRAY
                )) {
                    int before = countDiag(rt.diagnostics(), "NET_C2S_UNAUTH_DROP");
                    boolean handled = Mc264Adapter.onServerCustomPayload(
                        null,
                        new ServerboundCustomPayloadPacket(new MarrowPayload(MarrowPayload.typeFor(ch), rawFrame))
                    );
                    check(handled, "null-player payload consumed on " + ch);
                    check(countDiag(rt.diagnostics(), "NET_C2S_UNAUTH_DROP") == before + 1,
                        "null-player payload logged NET_C2S_UNAUTH_DROP on " + ch);
                }

                int unauthBefore = countDiag(rt.diagnostics(), "NET_C2S_UNAUTH_DROP");
                for (String ch : List.of(PackSyncCodec.CHANNEL_CFG_SYNC, WorldIdentity.CHANNEL)) {
                    boolean handled = Mc264Adapter.onServerCustomPayload(
                        null,
                        new ServerboundCustomPayloadPacket(new MarrowPayload(MarrowPayload.typeFor(ch), new byte[16]))
                    );
                    check(handled, "S2C-only C2S payload consumed on " + ch);
                }
                check(countDiag(rt.diagnostics(), "NET_C2S_UNAUTH_DROP") == unauthBefore,
                    "S2C-only channels dropped before unauth check");

                byte[] hs = VersionPolicy.encodeHandshake(HostAbi.MC_26_4_1, 0L);
                check(Mc264Adapter.onServerCustomPayload(
                    null,
                    new ServerboundCustomPayloadPacket(new MarrowPayload(MarrowPayload.typeFor(VersionPolicy.HANDSHAKE_CHANNEL), hs))
                ), "marrow:handshake handled with null player");
                byte[] hello = PackSyncCodec.encodeHello(1, HostAbi.MC_26_4_1, VersionPolicy.BMOD_ABI_VERSION, 1, "windows-x86_64");
                check(Mc264Adapter.onServerCustomPayload(
                    null,
                    new ServerboundCustomPayloadPacket(new MarrowPayload(MarrowPayload.typeFor(PackSyncCodec.CHANNEL_PACK_SYNC), hello))
                ), "marrow:pack_sync handled with null player");
                check(countDiag(rt.diagnostics(), "NET_C2S_UNAUTH_DROP") == unauthBefore,
                    "handshake and pack_sync are not blocked by NET_C2S_UNAUTH_DROP");

                byte[] badHs = VersionPolicy.encodeHandshake(HostAbi.MC_26_1_2, 0L);
                Mc264Adapter.onServerCustomPayload(
                    null,
                    new ServerboundCustomPayloadPacket(new MarrowPayload(MarrowPayload.typeFor(VersionPolicy.HANDSHAKE_CHANNEL), badHs))
                );
                check(countDiag(rt.diagnostics(), "NET_HANDSHAKE_MC") == 1,
                    "bad handshake during CONFIGURATION verified by handshake handler");

                int tooLargeBefore = countDiag(rt.diagnostics(), "NET_C2S_TOO_LARGE");
                Mc264Adapter.onServerCustomPayload(
                    null,
                    new ServerboundCustomPayloadPacket(new MarrowPayload(
                        MarrowPayload.typeFor(PackSyncCodec.CHANNEL_PACK_SYNC),
                        new byte[MarrowPayload.MAX_C2S_PAYLOAD_BYTES + 1]
                    ))
                );
                check(countDiag(rt.diagnostics(), "NET_C2S_TOO_LARGE") == tooLargeBefore + 1,
                    "oversized C2S pack_sync rejected with NET_C2S_TOO_LARGE");

                OffHeapRegion arena = rt.packetArena();
                if (arena != null) {
                    long writeOff = arena.loadLongAcquire(HostAbi.PACKET_C2S_OFF + HostAbi.RING_WRITE_OFF);
                    check(writeOff == 0L, "C2S PacketArena received zero unauthenticated bytes");
                } else {
                    check(true, "C2S PacketArena remained unallocated");
                }
            } finally {
                adapter.uninstall();
                rt.shutdown();
                try (Stream<Path> walk = Files.walk(tmp)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException ignored) {
                            // Best-effort temp cleanup.
                        }
                    });
                }
            }
        }

        private static int countDiag(HostDiagRing ring, String code) {
            int n = 0;
            for (HostDiagRing.Entry e : ring.snapshot()) {
                if (code.equals(e.code())) {
                    n++;
                }
            }
            return n;
        }
    }
}
