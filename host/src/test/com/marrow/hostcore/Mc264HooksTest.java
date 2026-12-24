package com.marrow.hostcore;

import com.marrow.bridge.MarrowBridge;
import java.io.File;
import java.io.InputStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.attribute.ConstantValueAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Verifies {@link Mc264Hooks} target-set invariants and, when a Minecraft {@code 26.4.1}
 * {@code client.jar} is supplied via {@code MARROW_MC264_JAR} or {@code host/build/mc-cache/26.4.1/client.jar},
 * patches and runs JDK 25 {@code ClassFile.verify} on every targeted class.
 */
public final class Mc264HooksTest {
    private static int checks;

    private Mc264HooksTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static void testVersionPolicy() throws Exception {
        byte[] ver = "0.3.1".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocate(VersionPolicy.MMET_HEADER_BYTES + ver.length)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0, VersionPolicy.FOURCC_MMET);
        bb.putInt(4, VersionPolicy.MMET_FORMAT_VERSION);
        bb.putInt(8, HostAbi.MC_26_4_1);
        bb.putInt(12, VersionPolicy.BMOD_ABI_VERSION);
        bb.putInt(16, 3);
        bb.putInt(20, VersionPolicy.NET_ABI_VERSION);
        bb.putLong(24, VersionPolicy.SDK_SCHEMA_HASH);
        bb.putLong(32, 0xCAFEBABE12345678L);
        bb.putInt(40, 5141);
        bb.putInt(44, ver.length);
        bb.position(VersionPolicy.MMET_HEADER_BYTES);
        bb.put(ver);
        VersionPolicy.ClotMeta meta = VersionPolicy.decodeMmet(bb.array());
        check(meta != null && meta.mcCode() == 260401 && "0.3.1".equals(meta.marrowVersion()), "MMET decode");
        check(meta.requiredPackHash() == 0xCAFEBABE12345678L && meta.worldDataVersion() == 5141, "MMET hashes/dv");
        check(VersionPolicy.checkClotCompat("pack.clot", meta, HostAbi.MC_26_4_1, true).ok(), "MMET matching ok");
        VersionPolicy.Verdict mcBad = VersionPolicy.checkClotCompat("pack.clot", meta, HostAbi.MC_26_1_2, true);
        check("CLOT_MC_MISMATCH".equals(mcBad.code()) && mcBad.message().contains("26.4.1"), "CLOT_MC_MISMATCH");
        VersionPolicy.ClotMeta oldAbi = new VersionPolicy.ClotMeta(260401, 1, 2, 1, 0L, 0L, 5141, "0.2.0");
        check("CLOT_ABI_MISMATCH".equals(VersionPolicy.checkClotCompat("old.clot", oldAbi, 260401, true).code()), "CLOT_ABI_MISMATCH");
        check(VersionPolicy.checkClotCompat("assets.clot", oldAbi, 260401, false).ok(), "asset-only clot ignores bmod abi");

        // World lock downgrade refusal & upgrade/pack-change warnings
        Path wd = java.nio.file.Files.createTempDirectory("marrow-wlock-");
        try {
            HostDiagRing diag = new HostDiagRing();
            VersionPolicy.writeWorldLock(wd, HostAbi.MC_26_4_1, 0x1111L, java.util.List.of(Path.of("pack.clot")));
            check(VersionPolicy.checkWorldLock(wd, HostAbi.MC_26_4_1, 0x1111L, diag).ok(), "same world lock ok");
            VersionPolicy.Verdict down = VersionPolicy.checkWorldLock(wd, HostAbi.MC_26_1_2, 0x1111L, diag);
            check("WORLD_DOWNGRADE_REFUSED".equals(down.code()) && down.message().contains("5141"), "WORLD_DOWNGRADE_REFUSED");
            check(VersionPolicy.checkWorldLock(wd, HostAbi.MC_26_4_1, 0x2222L, diag).ok(), "pack change warns only");
            check(diag.snapshot().stream().anyMatch(e -> "WORLD_PACK_CHANGED".equals(e.code())), "WORLD_PACK_CHANGED logged");
        } finally {
            java.nio.file.Files.deleteIfExists(wd.resolve(".marrow").resolve("pack.lock.json"));
            java.nio.file.Files.deleteIfExists(wd.resolve(".marrow"));
            java.nio.file.Files.deleteIfExists(wd);
        }

        // MHS1 handshake
        byte[] frame = VersionPolicy.encodeHandshake(HostAbi.MC_26_4_1, 0xABCDL);
        VersionPolicy.Handshake hs = VersionPolicy.decodeHandshake(frame);
        check(VersionPolicy.verifyHandshake(HostAbi.MC_26_4_1, 0xABCDL, hs).ok(), "MHS1 exact ok");
        check(VersionPolicy.verifyHandshake(HostAbi.MC_26_4_1, 0L, hs).ok(), "MHS1 server-only allows client mods");
        check("NET_HANDSHAKE_MC".equals(VersionPolicy.verifyHandshake(HostAbi.MC_26_1_2, 0xABCDL, hs).code()), "NET_HANDSHAKE_MC");
        check("NET_HANDSHAKE_PACK".equals(VersionPolicy.verifyHandshake(HostAbi.MC_26_4_1, 0x9999L, hs).code()), "NET_HANDSHAKE_PACK");
        check("NET_HANDSHAKE_ABI".equals(VersionPolicy.verifyHandshake(HostAbi.MC_26_4_1, 0xABCDL,
            new VersionPolicy.Handshake(99, HostAbi.MC_26_4_1, 3, 0xABCDL)).code()), "NET_HANDSHAKE_ABI");
        check("NET_HANDSHAKE_ABI".equals(VersionPolicy.verifyHandshake(2, HostAbi.MC_26_4_1, 0xABCDL, hs).code()),
            "NET_HANDSHAKE_ABI server newer");
        check(VersionPolicy.handshakeTimeoutTicks() == VersionPolicy.HANDSHAKE_TIMEOUT_TICKS, "default handshake timeout");
        System.setProperty(VersionPolicy.PROP_HANDSHAKE_TIMEOUT_TICKS, "0");
        try {
            check(VersionPolicy.handshakeTimeoutTicks() == VersionPolicy.MIN_HANDSHAKE_TIMEOUT_TICKS, "handshake timeout clamped");
        } finally {
            System.clearProperty(VersionPolicy.PROP_HANDSHAKE_TIMEOUT_TICKS);
        }
        check(!VersionPolicy.isHandshakeExpired(199L, 200L) && VersionPolicy.isHandshakeExpired(200L, 200L), "handshake expiry");
        VersionPolicy.Verdict to = VersionPolicy.handshakeTimeoutVerdict(HostAbi.MC_26_4_1, 0xABCDL);
        check("NET_HANDSHAKE_TIMEOUT".equals(to.code()) && to.message().contains("26.4.1") && to.message().contains("0x000000000000abcd"),
            "NET_HANDSHAKE_TIMEOUT verdict");
    }

    private static void testDecodeEntitySeatsFromMcnt() {
        byte[] n0 = "ride:skiff".getBytes(StandardCharsets.UTF_8);
        byte[] n1 = "ride:plain".getBytes(StandardCharsets.UTF_8);
        int entOff = ItemDef88.MCNT_HEADER_AND_DIR_BYTES;
        int poolOff = entOff + 2 * McntDefs.STRIDE_ENTITY;
        int poolLen = n0.length + n1.length;
        int msetOff = (poolOff + poolLen + 7) & ~7;
        int msetLen = McntDefs.MSET_HEADER_BYTES + McntDefs.STRIDE_MSET_ENTRY + 2 * McntDefs.STRIDE_MSET_SEAT;
        int total = msetOff + msetLen;
        ByteBuffer buf = ByteBuffer.allocate(total).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        buf.putInt(0, ItemDef88.MCNT_MAGIC);
        buf.putInt(4, ItemDef88.MCNT_VERSION);
        buf.putInt(8, McntDefs.MCNT_FLAG_ENTITY_SEATS);
        buf.putInt(12, ItemDef88.MCNT_TABLE_COUNT);
        buf.putLong(16, total);
        buf.putInt(24, poolOff);
        buf.putInt(28, poolLen);
        int dEnt = ItemDef88.MCNT_HEADER_BYTES + McntDefs.TBL_ENTITY * ItemDef88.MCNT_DIR_ENTRY_BYTES;
        buf.putInt(dEnt, entOff);
        buf.putInt(dEnt + 4, 2);
        buf.putInt(dEnt + 8, McntDefs.STRIDE_ENTITY);
        buf.putInt(dEnt + 12, msetOff);
        // Entity 0: ride:skiff
        buf.putLong(entOff, Xxh64.hash("ride:skiff"));
        buf.putInt(entOff + 8, 0);
        buf.putInt(entOff + 12, n0.length);
        buf.putFloat(entOff + 16, 1.4f);
        buf.putFloat(entOff + 20, 0.8f);
        buf.putFloat(entOff + 28, 20.0f);
        buf.putInt(entOff + 48, McntDefs.ENT_RIDEABLE | McntDefs.ENT_SAVEABLE);
        // Entity 1: ride:plain
        int e1 = entOff + McntDefs.STRIDE_ENTITY;
        buf.putLong(e1, Xxh64.hash("ride:plain"));
        buf.putInt(e1 + 8, n0.length);
        buf.putInt(e1 + 12, n1.length);
        buf.putFloat(e1 + 16, 0.6f);
        buf.putFloat(e1 + 20, 1.8f);
        buf.putFloat(e1 + 28, 10.0f);
        buf.putInt(e1 + 48, McntDefs.ENT_PUSHABLE | McntDefs.ENT_NO_GRAVITY);
        buf.position(poolOff);
        buf.put(n0);
        buf.put(n1);
        // MSET header + 1 entry (entity 0, 2 seats, no_sneak_dismount) + 2 seats
        buf.putInt(msetOff, McntDefs.MSET_MAGIC);
        buf.putInt(msetOff + 4, 1);
        buf.putInt(msetOff + 8, McntDefs.STRIDE_MSET_ENTRY);
        buf.putInt(msetOff + 12, 2);
        int rec = msetOff + McntDefs.MSET_HEADER_BYTES;
        buf.putInt(rec, 0);
        buf.putShort(rec + 4, (short) 0);
        buf.put(rec + 6, (byte) 2);
        buf.put(rec + 7, (byte) McntDefs.MSET_FLAG_NO_SNEAK_DISMOUNT);
        int s0 = rec + McntDefs.STRIDE_MSET_ENTRY;
        buf.putFloat(s0, 0.0f);
        buf.putFloat(s0 + 4, 0.5f);
        buf.putFloat(s0 + 8, 0.4f);
        buf.putFloat(s0 + 12, 0.0f);
        buf.putFloat(s0 + 16, 0.5f);
        buf.putFloat(s0 + 20, -0.6f);

        McntDefs.EntityDef[] defs = McntDefs.parseEntities(buf.array(), 5);
        check(defs.length == 2, "MSET entity count");
        check(defs[0].defId == 5 && defs[0].seats.size() == 2 && defs[0].noSneakDismount, "MSET skiff seats + noSneak");
        check(defs[0].seats.get(0).equals(new McntDefs.EntitySeat(0.0f, 0.5f, 0.4f)), "MSET seat 0");
        check(defs[0].seats.get(1).equals(new McntDefs.EntitySeat(0.0f, 0.5f, -0.6f)), "MSET seat 1");
        check(defs[1].defId == 6 && defs[1].seats.isEmpty() && !defs[1].noSneakDismount, "MSET plain empty");
        check(defs[1].flags == (McntDefs.ENT_PUSHABLE | McntDefs.ENT_NO_GRAVITY)
            && McntDefs.ENT_NO_GRAVITY == (1 << 6), "EntityDef keeps PUSHABLE and NO_GRAVITY flags");

        // Reject non-finite seat coordinate and reserved flag bit.
        byte[] badNan = buf.array().clone();
        Xxh64.putLe32(badNan, s0, Float.floatToRawIntBits(Float.NaN));
        boolean threwNan = false;
        try {
            McntDefs.parseEntities(badNan, 0);
        } catch (IllegalArgumentException expected) {
            threwNan = true;
        }
        check(threwNan, "MSET rejects NaN seat coordinate");

        byte[] badFlag = buf.array().clone();
        badFlag[rec + 7] = (byte) 0x02;
        boolean threwFlag = false;
        try {
            McntDefs.parseEntities(badFlag, 0);
        } catch (IllegalArgumentException expected) {
            threwFlag = true;
        }
        check(threwFlag, "MSET rejects reserved flag bit");

        // Non-ENT_SAVEABLE seated entity (ENT_SUMMONABLE only) retains its declared MSET seats.
        byte[] nonSaveable = buf.array().clone();
        Xxh64.putLe32(nonSaveable, entOff + 48, McntDefs.ENT_SUMMONABLE);
        McntDefs.EntityDef[] nsDefs = McntDefs.parseEntities(nonSaveable, 0);
        check((nsDefs[0].flags & McntDefs.ENT_SAVEABLE) == 0 && nsDefs[0].seats.size() == 2,
            "non-ENT_SAVEABLE entity retains declared MSET seats");

        // Backward compatibility: clearing MCNT_FLAG_ENTITY_SEATS ignores trailing bytes.
        byte[] legacy = buf.array().clone();
        Xxh64.putLe32(legacy, 8, 0);
        McntDefs.EntityDef[] legDefs = McntDefs.parseEntities(legacy, 0);
        check(legDefs[0].seats.isEmpty() && !legDefs[0].noSneakDismount, "legacy MCNT without MSET flag");
    }

    private static void testDecodeBlocksFromMcnt() {
        byte[] name = "ember:forge".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int blkOff = ItemDef88.MCNT_HEADER_AND_DIR_BYTES;
        int poolOff = blkOff + McntDefs.STRIDE_BLOCK;
        int total = poolOff + name.length;
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(total).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        buf.putInt(0, ItemDef88.MCNT_MAGIC);
        buf.putInt(4, ItemDef88.MCNT_VERSION);
        buf.putLong(16, total);
        buf.putInt(24, poolOff);
        buf.putInt(28, name.length);
        int dir = ItemDef88.MCNT_HEADER_BYTES + McntDefs.TBL_BLOCK * ItemDef88.MCNT_DIR_ENTRY_BYTES;
        buf.putInt(dir, blkOff);
        buf.putInt(dir + 4, 1);
        buf.putInt(dir + 8, McntDefs.STRIDE_BLOCK);
        buf.putLong(blkOff, 0x1122334455667788L);
        buf.putInt(blkOff + 8, 0);
        buf.putInt(blkOff + 12, name.length);
        buf.putFloat(blkOff + 16, 3.5f);
        buf.putFloat(blkOff + 20, 6.0f);
        buf.put(blkOff + 24, (byte) 13);
        buf.put(blkOff + 25, (byte) 2);
        buf.put(blkOff + 26, (byte) McntDefs.RENDER_CUTOUT);
        buf.putShort(blkOff + 28, (short) 1);
        buf.putShort(blkOff + 30, (short) 4);
        check(McntDefs.BLK_FACE_CLICKED == (1 << 7), "BLK_FACE_CLICKED is bit 7");
        check(McntDefs.BLK_NO_COLLISION == (1 << 8), "BLK_NO_COLLISION is bit 8");
        int expectedFlags = McntDefs.BLK_REQUIRES_TOOL | McntDefs.BLK_EMITS_REDSTONE
            | McntDefs.BLK_FACE_CLICKED | McntDefs.BLK_NO_COLLISION;
        buf.putInt(blkOff + 32, expectedFlags);
        buf.putInt(blkOff + 36, 7);
        buf.putInt(blkOff + 40, 8);
        buf.putInt(blkOff + 44, 0xFF884422);
        buf.position(poolOff);
        buf.put(name);
        McntDefs.BlockDef[] defs = McntDefs.decodeBlocksFromMcnt(buf.array(), 5);
        check(defs.length == 1, "decoded 1 block");
        McntDefs.BlockDef d = defs[0];
        check(d.defId() == 5 && "ember:forge".equals(d.id()) && d.idHash() == 0x1122334455667788L, "block identity");
        check(d.hardness() == 3.5f && d.blastRes() == 6.0f && d.lightLevel() == 13, "block strength/light");
        check(d.minToolTier() == 2 && d.renderLayer() == McntDefs.RENDER_CUTOUT && d.toolKindMask() == 1, "block tool/layer");
        check(d.stateBits() == 4 && d.flags() == expectedFlags, "block flags");
        check(d.modelId() == 7 && d.lootTableId() == 8 && d.mapColor() == 0xFF884422, "block ids/color");
        check(d.base().isNone(), "legacy MCNT without MBLB defaults to BlockBase.NONE");
        testDecodeBlockBasesFromMcnt();
    }

    private static byte[] buildMcntWithBases(
        String[] ids,
        int[] stateBits,
        int[][] bases, // { blockIdx, kind, flags, reserved, ofIdxOrNeg1 }
        String[] extraStrings,
        int mblbVersion
    ) {
        java.io.ByteArrayOutputStream pool = new java.io.ByteArrayOutputStream();
        int[] nameOff = new int[ids.length];
        int[] nameLen = new int[ids.length];
        for (int i = 0; i < ids.length; i++) {
            byte[] b = ids[i].getBytes(StandardCharsets.UTF_8);
            nameOff[i] = pool.size();
            nameLen[i] = b.length;
            pool.write(b, 0, b.length);
        }
        int[] extOff = new int[extraStrings.length];
        int[] extLen = new int[extraStrings.length];
        for (int i = 0; i < extraStrings.length; i++) {
            byte[] b = extraStrings[i].getBytes(StandardCharsets.UTF_8);
            extOff[i] = pool.size();
            extLen[i] = b.length;
            pool.write(b, 0, b.length);
        }
        byte[] poolBytes = pool.toByteArray();
        int blkOff = ItemDef88.MCNT_HEADER_AND_DIR_BYTES;
        int poolStart = blkOff + ids.length * McntDefs.STRIDE_BLOCK;
        int mblbStart = (poolStart + poolBytes.length + 7) & ~7;
        int total = mblbStart + McntDefs.MBLB_HEADER_BYTES + bases.length * McntDefs.STRIDE_BLOCK_BASE;
        ByteBuffer buf = ByteBuffer.allocate(total).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        buf.putInt(0, ItemDef88.MCNT_MAGIC);
        buf.putInt(4, ItemDef88.MCNT_VERSION);
        buf.putInt(8, McntDefs.MCNT_FLAG_BLOCK_BASES);
        buf.putInt(12, ItemDef88.MCNT_TABLE_COUNT);
        buf.putLong(16, total);
        buf.putInt(24, poolStart);
        buf.putInt(28, poolBytes.length);
        int dir = ItemDef88.MCNT_HEADER_BYTES + McntDefs.TBL_BLOCK * ItemDef88.MCNT_DIR_ENTRY_BYTES;
        buf.putInt(dir, blkOff);
        buf.putInt(dir + 4, ids.length);
        buf.putInt(dir + 8, McntDefs.STRIDE_BLOCK);
        buf.putInt(McntDefs.MCNT_MBLB_DIR_EXT_OFF, mblbStart);
        for (int i = 0; i < ids.length; i++) {
            int at = blkOff + i * McntDefs.STRIDE_BLOCK;
            buf.putLong(at, i + 1L);
            buf.putInt(at + 8, nameOff[i]);
            buf.putInt(at + 12, nameLen[i]);
            buf.putFloat(at + 16, 1.5f);
            buf.putFloat(at + 20, 6.0f);
            buf.putShort(at + 28, (short) McntDefs.TOOL_PICKAXE);
            buf.putShort(at + 30, (short) stateBits[i]);
        }
        buf.position(poolStart);
        buf.put(poolBytes);
        buf.putInt(mblbStart, McntDefs.MBLB_MAGIC);
        buf.putInt(mblbStart + 4, bases.length);
        buf.putInt(mblbStart + 8, McntDefs.STRIDE_BLOCK_BASE);
        buf.putInt(mblbStart + 12, mblbVersion);
        for (int i = 0; i < bases.length; i++) {
            int rec = mblbStart + McntDefs.MBLB_HEADER_BYTES + i * McntDefs.STRIDE_BLOCK_BASE;
            buf.putInt(rec, bases[i][0]);
            buf.put(rec + 4, (byte) bases[i][1]);
            buf.put(rec + 5, (byte) bases[i][2]);
            buf.putShort(rec + 6, (short) bases[i][3]);
            int oi = bases[i][4];
            if (oi >= 0) {
                buf.putInt(rec + 8, extOff[oi]);
                buf.putInt(rec + 12, extLen[oi]);
            }
        }
        return buf.array();
    }

    private static void expectBadMblb(byte[] mcnt, String label) {
        try {
            McntDefs.decodeBlocksFromMcnt(mcnt, 0);
            check(false, "expected IllegalArgumentException for " + label);
        } catch (IllegalArgumentException expected) {
            check(true, "rejected " + label);
        }
    }

    private static void testDecodeBlockBasesFromMcnt() {
        String[] ids = { "m:marble", "m:marble_stairs", "m:stone_stairs", "m:marble_slab" };
        int[] sb = { 0, 0, 0, 0 };
        int[][] bases = {
            { 1, McntDefs.BLOCK_BASE_STAIRS, 0, 0, 0 },
            { 2, McntDefs.BLOCK_BASE_STAIRS, 0, 0, 1 },
            { 3, McntDefs.BLOCK_BASE_SLAB, McntDefs.BLOCK_BASE_FLAG_NO_DEFAULT_TAGS, 0, -1 },
        };
        byte[] ok = buildMcntWithBases(ids, sb, bases, new String[] { "m:marble", "minecraft:stone" }, 1);
        McntDefs.BlockDef[] decoded = McntDefs.decodeBlocksFromMcnt(ok, 10);
        check(decoded.length == 4, "MBLB decoded 4 blocks");
        check(decoded[0].base().isNone(), "marble has no base");
        check(decoded[1].base().kind() == McntDefs.BLOCK_BASE_STAIRS && "m:marble".equals(decoded[1].base().of()), "marble_stairs of");
        check(decoded[2].base().kind() == McntDefs.BLOCK_BASE_STAIRS && "minecraft:stone".equals(decoded[2].base().of()), "stone_stairs of");
        check(decoded[3].base().kind() == McntDefs.BLOCK_BASE_SLAB && decoded[3].base().noDefaultTags(), "marble_slab opt-out");

        // Reject unknown kind, kind 0, unknown flag, non-zero reserved, bad version, unsorted, stateBits, bad stairs `of`.
        expectBadMblb(buildMcntWithBases(new String[] { "m:a" }, new int[] { 0 }, new int[][] { { 0, 99, 0, 0, -1 } }, new String[0], 1), "unknown kind");
        expectBadMblb(buildMcntWithBases(new String[] { "m:a" }, new int[] { 0 }, new int[][] { { 0, 0, 0, 0, -1 } }, new String[0], 1), "kind NONE in MBLB");
        expectBadMblb(buildMcntWithBases(new String[] { "m:a" }, new int[] { 0 }, new int[][] { { 0, 2, 0x40, 0, -1 } }, new String[0], 1), "unknown flag");
        expectBadMblb(buildMcntWithBases(new String[] { "m:a" }, new int[] { 0 }, new int[][] { { 0, 2, 0, 1, -1 } }, new String[0], 1), "non-zero reserved");
        expectBadMblb(buildMcntWithBases(new String[] { "m:a" }, new int[] { 0 }, new int[][] { { 0, 2, 0, 0, -1 } }, new String[0], 2), "bad version");
        expectBadMblb(buildMcntWithBases(new String[] { "m:a", "m:b" }, new int[] { 0, 0 }, new int[][] { { 1, 2, 0, 0, -1 }, { 0, 3, 0, 0, -1 } }, new String[0], 1), "unsorted block_idx");
        expectBadMblb(buildMcntWithBases(new String[] { "m:a" }, new int[] { McntDefs.STATE_FACING }, new int[][] { { 0, 2, 0, 0, -1 } }, new String[0], 1), "conflicting stateBits");
        expectBadMblb(buildMcntWithBases(new String[] { "m:s" }, new int[] { 0 }, new int[][] { { 0, 1, 0, 0, -1 } }, new String[0], 1), "stairs empty of");
        expectBadMblb(buildMcntWithBases(new String[] { "m:s" }, new int[] { 0 }, new int[][] { { 0, 1, 0, 0, 0 } }, new String[] { "Bad:Id" }, 1), "stairs invalid of");
        expectBadMblb(buildMcntWithBases(new String[] { "m:s" }, new int[] { 0 }, new int[][] { { 0, 1, 0, 0, 0 } }, new String[] { "m:s" }, 1), "stairs self of");
        expectBadMblb(buildMcntWithBases(new String[] { "m:s" }, new int[] { 0 }, new int[][] { { 0, 1, 0, 0, 0 } }, new String[] { "m:nope" }, 1), "stairs missing of");
        expectBadMblb(buildMcntWithBases(new String[] { "m:b", "m:s1", "m:s2" }, new int[] { 0, 0, 0 },
            new int[][] { { 1, 1, 0, 0, 0 }, { 2, 1, 0, 0, 1 } }, new String[] { "m:b", "m:s1" }, 1), "stairs of stairs");
        expectBadMblb(buildMcntWithBases(new String[] { "m:a" }, new int[] { 0 }, new int[][] { { 0, 2, 0, 0, 0 } }, new String[] { "minecraft:stone" }, 1), "non-stairs with of");
    }

    private static final class IsolatedSdlLoader extends ClassLoader {
        private final Map<String, byte[]> classes;

        IsolatedSdlLoader(ClassLoader parent, Map<String, byte[]> classes) {
            super(parent);
            this.classes = classes;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> existing = findLoadedClass(name);
                if (existing == null) {
                    byte[] bytes = classes.get(name);
                    if (bytes != null) {
                        existing = defineClass(name, bytes, 0, bytes.length);
                    } else {
                        return super.loadClass(name, resolve);
                    }
                }
                if (resolve) {
                    resolveClass(existing);
                }
                return existing;
            }
        }
    }

    private static void emitIncCalls(ClassBuilder cb, ClassDesc owner, String name, String desc, char retKind) {
        int pubStatic = ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC;
        cb.withMethodBody(name, MethodTypeDesc.ofDescriptor(desc), pubStatic, code -> {
            code.getstatic(owner, "calls", ConstantDescs.CD_int);
            code.iconst_1();
            code.iadd();
            code.putstatic(owner, "calls", ConstantDescs.CD_int);
            switch (retKind) {
                case 'V' -> code.return_();
                case 'Z' -> {
                    code.iconst_0();
                    code.ireturn();
                }
                case 'J' -> {
                    code.loadConstant(0xDEADL);
                    code.lreturn();
                }
                case 'S' -> {
                    code.loadConstant("OS_CLIPBOARD_LEAK");
                    code.areturn();
                }
                default -> throw new IllegalArgumentException("Unexpected retKind: " + retKind);
            }
        });
    }

    private static byte[] buildEmptyStub(String internalName) {
        return ClassFile.of().build(ClassDesc.ofInternalName(internalName), cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC);
            cb.withVersion(ClassFile.JAVA_8_VERSION, 0);
        });
    }

    private static byte[] buildSyntheticSdlProperties() {
        ClassDesc owner = ClassDesc.ofInternalName("org/lwjgl/sdl/SDLProperties");
        ClassDesc cdMap = ClassDesc.ofInternalName("java/util/Map");
        ClassDesc cdHashMap = ClassDesc.ofInternalName("java/util/HashMap");
        int pubStatic = ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC;
        return ClassFile.of().build(owner, cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC);
            cb.withVersion(ClassFile.JAVA_8_VERSION, 0);
            cb.withField("calls", ConstantDescs.CD_int, pubStatic);
            cb.withField("lastPropsId", ConstantDescs.CD_int, pubStatic);
            cb.withField("recorded", cdMap, pubStatic);
            cb.withMethodBody("<clinit>", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_STATIC, code -> {
                code.new_(cdHashMap);
                code.dup();
                code.invokespecial(cdHashMap, "<init>", MethodTypeDesc.ofDescriptor("()V"));
                code.putstatic(owner, "recorded", cdMap);
                code.return_();
            });
            cb.withMethodBody(
                "SDL_SetBooleanProperty",
                MethodTypeDesc.ofDescriptor("(ILjava/lang/CharSequence;Z)Z"),
                pubStatic,
                code -> {
                    code.getstatic(owner, "calls", ConstantDescs.CD_int);
                    code.iconst_1();
                    code.iadd();
                    code.putstatic(owner, "calls", ConstantDescs.CD_int);
                    code.iload(0);
                    code.putstatic(owner, "lastPropsId", ConstantDescs.CD_int);
                    code.getstatic(owner, "recorded", cdMap);
                    code.aload(1);
                    code.invokevirtual(ConstantDescs.CD_Object, "toString", MethodTypeDesc.ofDescriptor("()Ljava/lang/String;"));
                    code.iload(2);
                    code.invokestatic(ConstantDescs.CD_Boolean, "valueOf", MethodTypeDesc.ofDescriptor("(Z)Ljava/lang/Boolean;"));
                    code.invokeinterface(cdMap, "put", MethodTypeDesc.ofDescriptor("(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"));
                    code.pop();
                    code.iconst_1();
                    code.ireturn();
                });
        });
    }

    private static byte[] buildSyntheticSdlVideo(boolean includeShow) {
        ClassDesc owner = ClassDesc.ofInternalName(HostCoreAgent.SDL_VIDEO_INTERNAL_NAME);
        int pubStatic = ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC;
        return ClassFile.of().build(owner, cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC);
            cb.withVersion(ClassFile.JAVA_8_VERSION, 0);
            cb.withField("calls", ConstantDescs.CD_int, pubStatic);
            cb.withField("lastFlags", ConstantDescs.CD_long, pubStatic);
            cb.withField("lastProps", ConstantDescs.CD_int, pubStatic);
            for (String desc : new String[] { "(Ljava/lang/CharSequence;IIJ)J", "(Ljava/nio/ByteBuffer;IIJ)J" }) {
                cb.withMethodBody("SDL_CreateWindow", MethodTypeDesc.ofDescriptor(desc), pubStatic, code -> {
                    code.lload(3);
                    code.putstatic(owner, "lastFlags", ConstantDescs.CD_long);
                    code.loadConstant(101L);
                    code.lreturn();
                });
            }
            cb.withMethodBody("nSDL_CreateWindow", MethodTypeDesc.ofDescriptor("(JIIJ)J"), pubStatic, code -> {
                code.lload(4);
                code.putstatic(owner, "lastFlags", ConstantDescs.CD_long);
                code.loadConstant(102L);
                code.lreturn();
            });
            cb.withMethodBody("SDL_CreateWindowWithProperties", MethodTypeDesc.ofDescriptor("(I)J"), pubStatic, code -> {
                code.iload(0);
                code.putstatic(owner, "lastProps", ConstantDescs.CD_int);
                code.loadConstant(103L);
                code.lreturn();
            });
            if (includeShow) {
                emitIncCalls(cb, owner, "SDL_ShowWindow", "(J)Z", 'Z');
            }
            emitIncCalls(cb, owner, "SDL_RaiseWindow", "(J)Z", 'Z');
            emitIncCalls(cb, owner, "SDL_RestoreWindow", "(J)Z", 'Z');
            emitIncCalls(cb, owner, "SDL_MaximizeWindow", "(J)Z", 'Z');
            emitIncCalls(cb, owner, "SDL_FlashWindow", "(JI)Z", 'Z');
            emitIncCalls(cb, owner, "SDL_SetWindowMouseGrab", "(JZ)Z", 'Z');
            emitIncCalls(cb, owner, "SDL_SetWindowKeyboardGrab", "(JZ)Z", 'Z');
            emitIncCalls(cb, owner, "SDL_SetWindowFullscreen", "(JZ)Z", 'Z');
            emitIncCalls(cb, owner, "SDL_SetWindowFullscreenMode", "(JLorg/lwjgl/sdl/SDL_DisplayMode;)Z", 'Z');
            emitIncCalls(cb, owner, "nSDL_SetWindowFullscreenMode", "(JJ)Z", 'Z');
            emitIncCalls(cb, owner, "SDL_SetWindowFocusable", "(JZ)Z", 'Z');
            emitIncCalls(cb, owner, "SDL_SetWindowAlwaysOnTop", "(JZ)Z", 'Z');
            emitIncCalls(cb, owner, "SDL_ShowWindowSystemMenu", "(JII)Z", 'Z');
        });
    }

    private static byte[] buildSyntheticSdlMouse(boolean includeWarp) {
        ClassDesc owner = ClassDesc.ofInternalName(HostCoreAgent.SDL_MOUSE_INTERNAL_NAME);
        int pubStatic = ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC;
        return ClassFile.of().build(owner, cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC);
            cb.withVersion(ClassFile.JAVA_8_VERSION, 0);
            cb.withField("calls", ConstantDescs.CD_int, pubStatic);
            if (includeWarp) {
                emitIncCalls(cb, owner, "SDL_WarpMouseInWindow", "(JFF)V", 'V');
            }
            emitIncCalls(cb, owner, "SDL_WarpMouseGlobal", "(FF)Z", 'Z');
            emitIncCalls(cb, owner, "SDL_SetWindowRelativeMouseMode", "(JZ)Z", 'Z');
            emitIncCalls(cb, owner, "SDL_CaptureMouse", "(Z)Z", 'Z');
            emitIncCalls(cb, owner, "SDL_HideCursor", "()Z", 'Z');
            emitIncCalls(cb, owner, "SDL_ShowCursor", "()Z", 'Z');
            emitIncCalls(cb, owner, "SDL_SetCursor", "(J)Z", 'Z');
            cb.withMethodBody("SDL_GetWindowRelativeMouseMode", MethodTypeDesc.ofDescriptor("(J)Z"), pubStatic, code -> {
                code.iconst_0();
                code.ireturn();
            });
        });
    }

    private static byte[] buildSyntheticSdlClipboard() {
        ClassDesc owner = ClassDesc.ofInternalName(HostCoreAgent.SDL_CLIPBOARD_INTERNAL_NAME);
        int pubStatic = ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC;
        return ClassFile.of().build(owner, cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC);
            cb.withVersion(ClassFile.JAVA_8_VERSION, 0);
            cb.withField("calls", ConstantDescs.CD_int, pubStatic);
            emitIncCalls(cb, owner, "SDL_SetClipboardText", "(Ljava/nio/ByteBuffer;)Z", 'Z');
            emitIncCalls(cb, owner, "SDL_SetClipboardText", "(Ljava/lang/CharSequence;)Z", 'Z');
            emitIncCalls(cb, owner, "SDL_GetClipboardText", "()Ljava/lang/String;", 'S');
            emitIncCalls(cb, owner, "SDL_HasClipboardText", "()Z", 'Z');
            emitIncCalls(cb, owner, "SDL_ClearClipboardData", "()Z", 'Z');
            emitIncCalls(cb, owner, "nSDL_SetClipboardText", "(J)Z", 'Z');
            emitIncCalls(cb, owner, "nSDL_GetClipboardText", "()J", 'J');
        });
    }

    private static byte[] buildSyntheticSdlMisc() {
        ClassDesc owner = ClassDesc.ofInternalName(HostCoreAgent.SDL_MISC_INTERNAL_NAME);
        int pubStatic = ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC;
        return ClassFile.of().build(owner, cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC);
            cb.withVersion(ClassFile.JAVA_8_VERSION, 0);
            cb.withField("calls", ConstantDescs.CD_int, pubStatic);
            emitIncCalls(cb, owner, "SDL_OpenURL", "(Ljava/lang/CharSequence;)Z", 'Z');
            emitIncCalls(cb, owner, "SDL_OpenURL", "(Ljava/nio/ByteBuffer;)Z", 'Z');
            emitIncCalls(cb, owner, "nSDL_OpenURL", "(J)Z", 'Z');
        });
    }

    private static void checkThrowsIse(Runnable action, String msg) {
        boolean threw = false;
        try {
            action.run();
        } catch (IllegalStateException e) {
            threw = e.getMessage() != null && e.getMessage().contains("[Marrow]");
        }
        check(threw, msg);
    }

    private static void testHeadlessSdl3Synthetic() throws Exception {
        HostDiagRing diag = new HostDiagRing(64, 0L);
        HostCoreAgent.CoreClassTransformer tx = new HostCoreAgent.CoreClassTransformer(true, false, diag);
        HostCoreAgent.CoreClassTransformer nonHeadless = new HostCoreAgent.CoreClassTransformer(false, false, diag);
        HostCoreAgent.CoreClassTransformer dedServer = new HostCoreAgent.CoreClassTransformer(true, true, diag);

        for (String name : new String[] {
            HostCoreAgent.SDL_VIDEO_INTERNAL_NAME,
            HostCoreAgent.SDL_MOUSE_INTERNAL_NAME,
            HostCoreAgent.SDL_CLIPBOARD_INTERNAL_NAME,
            HostCoreAgent.SDL_MISC_INTERNAL_NAME,
            HostCoreAgent.GLFW_INTERNAL_NAME
        }) {
            check(tx.mayTransformClass(name), "headless mayTransformClass(" + name + ")");
            check(!nonHeadless.mayTransformClass(name), "non-headless skips " + name);
        }

        // Fail-closed before any windowing class is patched.
        check(!tx.isWindowingPatched(), "windowing initially unpatched");
        check(!tx.isMousePatched(), "mouse initially unpatched");
        checkThrowsIse(tx::requireHeadlessWindowingPatched, "unpatched headless client fails closed");
        checkThrowsIse(tx::requireHeadlessMousePatched, "unpatched headless mouse fails closed");
        dedServer.requireHeadlessWindowingPatched();
        dedServer.requireHeadlessMousePatched();
        nonHeadless.requireHeadlessWindowingPatched();
        nonHeadless.requireHeadlessMousePatched();
        HostCoreAgent.Boot.shutdown();
        checkThrowsIse(
            () -> HostCoreAgent.Boot.requireHeadlessWindowingPatched(true, false),
            "Boot.requireHeadlessWindowingPatched fails closed without active transformer");
        checkThrowsIse(
            () -> HostCoreAgent.Boot.requireHeadlessMousePatched(true, false),
            "Boot.requireHeadlessMousePatched fails closed without active transformer");
        HostCoreAgent.Boot.requireHeadlessWindowingPatched(true, true);
        HostCoreAgent.Boot.requireHeadlessWindowingPatched(false, false);
        HostCoreAgent.Boot.requireHeadlessMousePatched(true, true);
        HostCoreAgent.Boot.requireHeadlessMousePatched(false, false);

        byte[] rawVideo = buildSyntheticSdlVideo(true);
        byte[] rawMouse = buildSyntheticSdlMouse(true);
        byte[] rawClip = buildSyntheticSdlClipboard();
        byte[] rawMisc = buildSyntheticSdlMisc();
        check(nonHeadless.transform(null, HostCoreAgent.SDL_VIDEO_INTERNAL_NAME, null, null, rawVideo) == null,
            "non-headless transform returns null");

        byte[] patVideo = tx.transform(null, HostCoreAgent.SDL_VIDEO_INTERNAL_NAME, null, null, rawVideo);
        byte[] patMouse = tx.transform(null, HostCoreAgent.SDL_MOUSE_INTERNAL_NAME, null, null, rawMouse);
        byte[] patClip = tx.transform(null, HostCoreAgent.SDL_CLIPBOARD_INTERNAL_NAME, null, null, rawClip);
        byte[] patMisc = tx.transform(null, HostCoreAgent.SDL_MISC_INTERNAL_NAME, null, null, rawMisc);
        check(patVideo != null && patMouse != null && patClip != null && patMisc != null, "all 4 SDL3 stubs patched");
        check(tx.isWindowingPatched(), "windowingPatched set after SDLVideo transform");
        check(tx.isMousePatched(), "mousePatched set after SDLMouse transform");
        check(tx.headlessPatchFailure() == null, "no headlessPatchFailure after valid SDL3 transforms");
        tx.requireHeadlessWindowingPatched();
        tx.requireHeadlessMousePatched();

        ClassHierarchyResolver resolver = ClassFileHooker.offlineResolver(null);
        check(ClassFileHooker.verify(patVideo, resolver).isEmpty(), "synthetic SDLVideo verifies with 0 errors");
        check(ClassFileHooker.verify(patMouse, resolver).isEmpty(), "synthetic SDLMouse verifies with 0 errors");
        check(ClassFileHooker.verify(patClip, resolver).isEmpty(), "synthetic SDLClipboard verifies with 0 errors");
        check(ClassFileHooker.verify(patMisc, resolver).isEmpty(), "synthetic SDLMisc verifies with 0 errors");

        Map<String, byte[]> defs = new HashMap<>();
        defs.put("org.lwjgl.sdl.SDL_DisplayMode", buildEmptyStub("org/lwjgl/sdl/SDL_DisplayMode"));
        defs.put("org.lwjgl.sdl.SDLProperties", buildSyntheticSdlProperties());
        defs.put("org.lwjgl.sdl.SDLVideo", patVideo);
        defs.put("org.lwjgl.sdl.SDLMouse", patMouse);
        defs.put("org.lwjgl.sdl.SDLClipboard", patClip);
        defs.put("org.lwjgl.sdl.SDLMisc", patMisc);
        IsolatedSdlLoader loader = new IsolatedSdlLoader(Mc264HooksTest.class.getClassLoader(), defs);

        Class<?> clsMode = loader.loadClass("org.lwjgl.sdl.SDL_DisplayMode");
        Class<?> clsProps = loader.loadClass("org.lwjgl.sdl.SDLProperties");
        Class<?> clsVideo = loader.loadClass("org.lwjgl.sdl.SDLVideo");
        Class<?> clsMouse = loader.loadClass("org.lwjgl.sdl.SDLMouse");
        Class<?> clsClip = loader.loadClass("org.lwjgl.sdl.SDLClipboard");
        Class<?> clsMisc = loader.loadClass("org.lwjgl.sdl.SDLMisc");

        // SDLVideo creation flags: preserve Vulkan bit, set HIDDEN | BORDERLESS | NOT_FOCUSABLE, clear fullscreen/resizable/grab/etc.
        long vulkanBit = 0x10000000L;
        long inputFlags = vulkanBit | HostCoreAgent.SDL_WINDOW_HEADLESS_CLEAR_MASK;
        long expectedFlags = vulkanBit | HostCoreAgent.SDL_WINDOW_HEADLESS_SET_MASK;
        check(Long.valueOf(101L).equals(clsVideo.getMethod("SDL_CreateWindow", CharSequence.class, int.class, int.class, long.class)
            .invoke(null, "MC", 854, 480, inputFlags)), "SDL_CreateWindow(CharSequence) returns handle");
        check(clsVideo.getField("lastFlags").getLong(null) == expectedFlags,
            "SDL_CreateWindow(CharSequence) forces hidden+not-focusable and clears intrusive flags");
        clsVideo.getField("lastFlags").setLong(null, 0L);
        check(Long.valueOf(101L).equals(clsVideo.getMethod("SDL_CreateWindow", ByteBuffer.class, int.class, int.class, long.class)
            .invoke(null, ByteBuffer.allocate(1), 854, 480, inputFlags)), "SDL_CreateWindow(ByteBuffer) returns handle");
        check(clsVideo.getField("lastFlags").getLong(null) == expectedFlags,
            "SDL_CreateWindow(ByteBuffer) forces hidden+not-focusable");
        clsVideo.getField("lastFlags").setLong(null, 0L);
        check(Long.valueOf(102L).equals(clsVideo.getMethod("nSDL_CreateWindow", long.class, int.class, int.class, long.class)
            .invoke(null, 0L, 854, 480, inputFlags)), "nSDL_CreateWindow returns handle");
        check(clsVideo.getField("lastFlags").getLong(null) == expectedFlags,
            "nSDL_CreateWindow forces hidden+not-focusable");

        // SDL_CreateWindowWithProperties: skips props == 0, sets headless properties when non-zero.
        clsVideo.getMethod("SDL_CreateWindowWithProperties", int.class).invoke(null, 0);
        check(clsProps.getField("calls").getInt(null) == 0, "SDL_CreateWindowWithProperties(0) skips SDLProperties");
        check(Long.valueOf(103L).equals(clsVideo.getMethod("SDL_CreateWindowWithProperties", int.class).invoke(null, 42)),
            "SDL_CreateWindowWithProperties(42) returns handle");
        check(clsProps.getField("lastPropsId").getInt(null) == 42, "SDLProperties received props id 42");
        @SuppressWarnings("unchecked")
        Map<String, Boolean> rec = (Map<String, Boolean>) clsProps.getField("recorded").get(null);
        check(Boolean.TRUE.equals(rec.get("SDL.window.create.hidden")), "prop hidden=true");
        check(Boolean.FALSE.equals(rec.get("SDL.window.create.focusable")), "prop focusable=false");
        check(Boolean.FALSE.equals(rec.get("SDL.window.create.fullscreen")), "prop fullscreen=false");
        check(Boolean.FALSE.equals(rec.get("SDL.window.create.maximized")), "prop maximized=false");
        check(Boolean.FALSE.equals(rec.get("SDL.window.create.mouse_grabbed")), "prop mouse_grabbed=false");

        // SDLVideo suppressed methods return true and never execute underlying body.
        for (String m : new String[] { "SDL_ShowWindow", "SDL_RaiseWindow", "SDL_RestoreWindow", "SDL_MaximizeWindow" }) {
            check(Boolean.TRUE.equals(clsVideo.getMethod(m, long.class).invoke(null, 1L)), m + " returns true");
        }
        check(Boolean.TRUE.equals(clsVideo.getMethod("SDL_FlashWindow", long.class, int.class).invoke(null, 1L, 1)),
            "SDL_FlashWindow returns true");
        for (String m : new String[] {
            "SDL_SetWindowMouseGrab", "SDL_SetWindowKeyboardGrab", "SDL_SetWindowFullscreen",
            "SDL_SetWindowFocusable", "SDL_SetWindowAlwaysOnTop"
        }) {
            check(Boolean.TRUE.equals(clsVideo.getMethod(m, long.class, boolean.class).invoke(null, 1L, true)),
                m + " returns true");
        }
        check(Boolean.TRUE.equals(clsVideo.getMethod("SDL_SetWindowFullscreenMode", long.class, clsMode).invoke(null, 1L, null)),
            "SDL_SetWindowFullscreenMode returns true");
        check(Boolean.TRUE.equals(clsVideo.getMethod("nSDL_SetWindowFullscreenMode", long.class, long.class).invoke(null, 1L, 0L)),
            "nSDL_SetWindowFullscreenMode returns true");
        check(Boolean.TRUE.equals(clsVideo.getMethod("SDL_ShowWindowSystemMenu", long.class, int.class, int.class).invoke(null, 1L, 0, 0)),
            "SDL_ShowWindowSystemMenu returns true");
        check(clsVideo.getField("calls").getInt(null) == 0, "no suppressed SDLVideo body executed");

        // SDLMouse suppressed methods.
        clsMouse.getMethod("SDL_WarpMouseInWindow", long.class, float.class, float.class).invoke(null, 1L, 100f, 200f);
        check(Boolean.TRUE.equals(clsMouse.getMethod("SDL_WarpMouseGlobal", float.class, float.class).invoke(null, 10f, 20f)),
            "SDL_WarpMouseGlobal returns true");
        check(Boolean.TRUE.equals(clsMouse.getMethod("SDL_SetWindowRelativeMouseMode", long.class, boolean.class).invoke(null, 1L, true)),
            "SDL_SetWindowRelativeMouseMode returns true");
        check(Boolean.TRUE.equals(clsMouse.getMethod("SDL_CaptureMouse", boolean.class).invoke(null, true)),
            "SDL_CaptureMouse returns true");
        check(Boolean.TRUE.equals(clsMouse.getMethod("SDL_HideCursor").invoke(null)), "SDL_HideCursor returns true");
        check(Boolean.TRUE.equals(clsMouse.getMethod("SDL_ShowCursor").invoke(null)), "SDL_ShowCursor returns true");
        check(Boolean.TRUE.equals(clsMouse.getMethod("SDL_SetCursor", long.class).invoke(null, 7L)), "SDL_SetCursor returns true");
        check(Boolean.FALSE.equals(clsMouse.getMethod("SDL_GetWindowRelativeMouseMode", long.class).invoke(null, 1L)),
            "SDL_GetWindowRelativeMouseMode untouched");
        check(clsMouse.getField("calls").getInt(null) == 0, "no suppressed SDLMouse body executed");

        // SDLClipboard stays strictly in-memory via MarrowBridge.
        MarrowBridge.clearHeadlessClipboardData();
        try {
            Method getClip = clsClip.getMethod("SDL_GetClipboardText");
            Method hasClip = clsClip.getMethod("SDL_HasClipboardText");
            Method setCs = clsClip.getMethod("SDL_SetClipboardText", CharSequence.class);
            Method setBb = clsClip.getMethod("SDL_SetClipboardText", ByteBuffer.class);
            Method clearClip = clsClip.getMethod("SDL_ClearClipboardData");

            check("".equals(getClip.invoke(null)), "initial headless clipboard is empty string");
            check(Boolean.FALSE.equals(hasClip.invoke(null)), "initial headless clipboard has=false");
            check(Boolean.TRUE.equals(setCs.invoke(null, "hello marrow")), "setClipboard(CharSequence) ok");
            check("hello marrow".equals(getClip.invoke(null)), "getClipboard matches CharSequence");
            check(Boolean.TRUE.equals(hasClip.invoke(null)), "hasClipboard true after set");

            byte[] utf8 = "caf\u00e9\0TRAILING".getBytes(StandardCharsets.UTF_8);
            ByteBuffer direct = ByteBuffer.allocateDirect(utf8.length + 2);
            direct.put((byte) 'X');
            direct.put((byte) 'Y');
            direct.put(utf8);
            direct.position(2);
            check(Boolean.TRUE.equals(setBb.invoke(null, direct)), "setClipboard(ByteBuffer) ok");
            check(direct.position() == 2, "setClipboard(ByteBuffer) preserves caller position");
            check("caf\u00e9".equals(getClip.invoke(null)), "getClipboard stops at NUL and decodes UTF-8");

            check(Boolean.TRUE.equals(clearClip.invoke(null)), "clearClipboard ok");
            check("".equals(getClip.invoke(null)) && Boolean.FALSE.equals(hasClip.invoke(null)), "clipboard cleared");
            check(Boolean.TRUE.equals(clsClip.getMethod("nSDL_SetClipboardText", long.class).invoke(null, 0L)),
                "nSDL_SetClipboardText suppressed");
            check(Long.valueOf(0L).equals(clsClip.getMethod("nSDL_GetClipboardText").invoke(null)),
                "nSDL_GetClipboardText returns 0L");
            check(clsClip.getField("calls").getInt(null) == 0, "no native SDLClipboard body executed");
        } finally {
            MarrowBridge.clearHeadlessClipboardData();
        }

        // SDLMisc.SDL_OpenURL suppressed.
        check(Boolean.TRUE.equals(clsMisc.getMethod("SDL_OpenURL", CharSequence.class).invoke(null, "https://example.invalid")),
            "SDL_OpenURL(CharSequence) returns true");
        ByteBuffer urlBuf = ByteBuffer.wrap("https://example.invalid/bb\0".getBytes(StandardCharsets.UTF_8));
        check(Boolean.TRUE.equals(clsMisc.getMethod("SDL_OpenURL", ByteBuffer.class).invoke(null, urlBuf)),
            "SDL_OpenURL(ByteBuffer) returns true");
        check(urlBuf.position() == 0, "SDL_OpenURL(ByteBuffer) preserves caller position");
        check(Boolean.TRUE.equals(clsMisc.getMethod("nSDL_OpenURL", long.class).invoke(null, 0L)),
            "nSDL_OpenURL returns true");
        check(clsMisc.getField("calls").getInt(null) == 0, "no native SDLMisc body executed");

        // Fail-closed on missing required SDLVideo method and corrupt bytecode.
        HostCoreAgent.CoreClassTransformer badVideoTx = new HostCoreAgent.CoreClassTransformer(true, false, new HostDiagRing(16, 0L));
        byte[] incompleteVideo = buildSyntheticSdlVideo(false);
        checkThrowsIse(
            () -> badVideoTx.transform(null, HostCoreAgent.SDL_VIDEO_INTERNAL_NAME, null, null, incompleteVideo),
            "incomplete SDLVideo throws IllegalStateException");
        check(!badVideoTx.isWindowingPatched(), "incomplete SDLVideo does not mark windowingPatched");
        check(badVideoTx.headlessPatchFailure() != null, "incomplete SDLVideo records headlessPatchFailure");
        checkThrowsIse(badVideoTx::requireHeadlessWindowingPatched, "requireHeadlessWindowingPatched fails after bad SDLVideo");

        HostCoreAgent.CoreClassTransformer corruptTx = new HostCoreAgent.CoreClassTransformer(true, false, new HostDiagRing(16, 0L));
        checkThrowsIse(
            () -> corruptTx.transform(null, HostCoreAgent.SDL_VIDEO_INTERNAL_NAME, null, null, new byte[] { 1, 2, 3 }),
            "corrupt SDLVideo throws IllegalStateException");
        checkThrowsIse(corruptTx::requireHeadlessWindowingPatched, "requireHeadlessWindowingPatched fails after corrupt SDLVideo");

        // Fail-closed if SDLMouse fails to patch even after SDLVideo succeeded.
        byte[] incompleteMouse = buildSyntheticSdlMouse(false);
        checkThrowsIse(
            () -> tx.transform(null, HostCoreAgent.SDL_MOUSE_INTERNAL_NAME, null, null, incompleteMouse),
            "incomplete SDLMouse throws IllegalStateException");
        checkThrowsIse(tx::requireHeadlessWindowingPatched, "requireHeadlessWindowingPatched fails after bad SDLMouse");
        checkThrowsIse(tx::requireHeadlessMousePatched, "requireHeadlessMousePatched fails after bad SDLMouse");

        // Already-loaded SDLVideo: fails closed if retransform unsupported, retransforms if supported.
        HostCoreAgent.CoreClassTransformer rtTx = new HostCoreAgent.CoreClassTransformer(true, false, new HostDiagRing(16, 0L));
        List<Class<?>> retransformed = new ArrayList<>();
        Instrumentation mockInst = (Instrumentation) Proxy.newProxyInstance(
            Mc264HooksTest.class.getClassLoader(),
            new Class<?>[] { Instrumentation.class },
            (proxy, method, mArgs) -> switch (method.getName()) {
                case "getAllLoadedClasses" -> new Class<?>[] { String.class, clsVideo };
                case "isModifiableClass" -> Boolean.TRUE;
                case "retransformClasses" -> {
                    for (Class<?> c : (Class<?>[]) mArgs[0]) {
                        retransformed.add(c);
                    }
                    yield null;
                }
                default -> method.getReturnType() == boolean.class ? Boolean.FALSE : null;
            });
        checkThrowsIse(
            () -> HostCoreAgent.Boot.retransformLoadedHeadlessClasses(mockInst, rtTx, false, null),
            "already-loaded SDLVideo fails closed when retransform unsupported");
        HostCoreAgent.Boot.retransformLoadedHeadlessClasses(mockInst, rtTx, true, null);
        check(retransformed.size() == 1 && retransformed.get(0) == clsVideo,
            "already-loaded SDLVideo passed to retransformClasses when supported");
    }

    private static Path findJarByName(String envKey, String filePrefix, Path mcJar) {
        String env = System.getenv(envKey);
        if (env != null && !env.isBlank()) {
            Path p = Path.of(env.trim());
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        String cp = System.getenv("MARROW_MC264_CP");
        if (cp != null && !cp.isBlank()) {
            for (String entry : cp.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
                if (entry.isBlank()) {
                    continue;
                }
                Path p = Path.of(entry.trim());
                String fn = p.getFileName() != null ? p.getFileName().toString() : "";
                if (fn.startsWith(filePrefix) && fn.endsWith(".jar") && !fn.contains("natives") && Files.isRegularFile(p)) {
                    if ("lwjgl".equals(filePrefix) && !fn.equals("lwjgl.jar") && !fn.matches("lwjgl-[0-9].*")) {
                        continue;
                    }
                    return p;
                }
            }
        }
        if (mcJar != null && mcJar.getParent() != null) {
            Path sibling = mcJar.getParent().resolve("libs").resolve(filePrefix + ".jar");
            if (Files.isRegularFile(sibling)) {
                return sibling;
            }
        }
        Path cached = Path.of("host", "build", "mc-cache", "26.4.1", "libs", filePrefix + ".jar");
        return Files.isRegularFile(cached) ? cached : null;
    }

    private static int testHeadlessSdl3RealJar(Path mcJar) throws Exception {
        Path sdlJarPath = findJarByName("MARROW_LWJGL_SDL_JAR", "lwjgl-sdl", mcJar);
        if (sdlJarPath == null) {
            return 0;
        }
        Path lwjglJarPath = findJarByName("MARROW_LWJGL_JAR", "lwjgl", mcJar);
        HostCoreAgent.CoreClassTransformer tx = new HostCoreAgent.CoreClassTransformer(true, false, new HostDiagRing(64, 0L));
        String[] targets = {
            HostCoreAgent.SDL_VIDEO_INTERNAL_NAME,
            HostCoreAgent.SDL_MOUSE_INTERNAL_NAME,
            HostCoreAgent.SDL_CLIPBOARD_INTERNAL_NAME,
            HostCoreAgent.SDL_MISC_INTERNAL_NAME
        };
        int verified = 0;
        try (JarFile sdlJar = new JarFile(sdlJarPath.toFile());
             JarFile lwjglJar = lwjglJarPath != null ? new JarFile(lwjglJarPath.toFile()) : null) {
            ClassHierarchyResolver resolver = ClassFileHooker.resolverForJar(sdlJar);
            if (lwjglJar != null) {
                resolver = resolver.orElse(ClassFileHooker.resolverForJar(lwjglJar));
            }
            resolver = ClassFileHooker.offlineResolver(resolver);

            // Verify SDL_WINDOW_* constants match the real lwjgl-sdl.jar.
            JarEntry vidEntry = sdlJar.getJarEntry(HostCoreAgent.SDL_VIDEO_INTERNAL_NAME + ".class");
            check(vidEntry != null, "lwjgl-sdl.jar contains SDLVideo");
            byte[] vidRaw;
            try (InputStream in = sdlJar.getInputStream(vidEntry)) {
                vidRaw = in.readAllBytes();
            }
            ClassModel vidModel = ClassFile.of().parse(vidRaw);
            Map<String, Long> realConsts = new HashMap<>();
            for (FieldModel fm : vidModel.fields()) {
                ConstantValueAttribute cv = fm.findAttribute(Attributes.constantValue()).orElse(null);
                if (cv != null && cv.constant().constantValue() instanceof Long lv) {
                    realConsts.put(fm.fieldName().stringValue(), lv);
                }
            }
            check(Long.valueOf(HostCoreAgent.SDL_WINDOW_HIDDEN).equals(realConsts.get("SDL_WINDOW_HIDDEN")),
                "SDL_WINDOW_HIDDEN matches lwjgl-sdl.jar");
            check(Long.valueOf(HostCoreAgent.SDL_WINDOW_BORDERLESS).equals(realConsts.get("SDL_WINDOW_BORDERLESS")),
                "SDL_WINDOW_BORDERLESS matches lwjgl-sdl.jar");
            check(Long.valueOf(HostCoreAgent.SDL_WINDOW_RESIZABLE).equals(realConsts.get("SDL_WINDOW_RESIZABLE")),
                "SDL_WINDOW_RESIZABLE matches lwjgl-sdl.jar");
            check(Long.valueOf(HostCoreAgent.SDL_WINDOW_NOT_FOCUSABLE).equals(realConsts.get("SDL_WINDOW_NOT_FOCUSABLE")),
                "SDL_WINDOW_NOT_FOCUSABLE matches lwjgl-sdl.jar");
            check(Long.valueOf(HostCoreAgent.SDL_WINDOW_FULLSCREEN).equals(realConsts.get("SDL_WINDOW_FULLSCREEN")),
                "SDL_WINDOW_FULLSCREEN matches lwjgl-sdl.jar");
            check(Long.valueOf(HostCoreAgent.SDL_WINDOW_MAXIMIZED).equals(realConsts.get("SDL_WINDOW_MAXIMIZED")),
                "SDL_WINDOW_MAXIMIZED matches lwjgl-sdl.jar");
            check(Long.valueOf(HostCoreAgent.SDL_WINDOW_MOUSE_GRABBED).equals(realConsts.get("SDL_WINDOW_MOUSE_GRABBED")),
                "SDL_WINDOW_MOUSE_GRABBED matches lwjgl-sdl.jar");
            check(Long.valueOf(HostCoreAgent.SDL_WINDOW_KEYBOARD_GRABBED).equals(realConsts.get("SDL_WINDOW_KEYBOARD_GRABBED")),
                "SDL_WINDOW_KEYBOARD_GRABBED matches lwjgl-sdl.jar");
            check(Long.valueOf(HostCoreAgent.SDL_WINDOW_ALWAYS_ON_TOP).equals(realConsts.get("SDL_WINDOW_ALWAYS_ON_TOP")),
                "SDL_WINDOW_ALWAYS_ON_TOP matches lwjgl-sdl.jar");

            for (String internal : targets) {
                JarEntry entry = sdlJar.getJarEntry(internal + ".class");
                check(entry != null, "lwjgl-sdl.jar contains " + internal);
                byte[] raw;
                try (InputStream in = sdlJar.getInputStream(entry)) {
                    raw = in.readAllBytes();
                }
                byte[] patched = tx.transform(null, internal, null, null, raw);
                check(patched != null && patched.length > 0, "patched real " + internal);
                List<VerifyError> errs = ClassFileHooker.verify(patched, resolver);
                check(errs.isEmpty(), "ClassFile.verify returned errors for real " + internal + ": " + errs);
                verified++;
            }
        }
        check(tx.isWindowingPatched() && tx.isMousePatched() && tx.headlessPatchFailure() == null, "real SDL3 patch state healthy");
        tx.requireHeadlessWindowingPatched();
        tx.requireHeadlessMousePatched();
        return verified;
    }

    private static int align8(int n) {
        return (n + 7) & ~7;
    }

    private static byte[] buildSingleEntryMsh2(int blockIdx, int stateKey, int channel, short[] boxOrNull) {
        int boxCount = boxOrNull == null ? 0 : 1;
        int poolOff = Msh2ShapeReader.HEADER_BYTES + Msh2ShapeReader.INDEX_ENTRY_BYTES;
        int crcOff = poolOff + boxCount * Msh2ShapeReader.BOX_BYTES;
        ByteBuffer b = ByteBuffer.allocate(crcOff + Msh2ShapeReader.CRC_BYTES).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.putInt(0, Msh2ShapeReader.MAGIC);
        b.putShort(4, (short) Msh2ShapeReader.VERSION);
        b.putShort(6, (short) 0);
        b.putInt(8, 1);
        b.putInt(12, boxCount);
        b.putInt(16, blockIdx);
        b.putShort(20, (short) stateKey);
        b.put(22, (byte) channel);
        b.put(23, (byte) 0);
        b.putInt(24, 0);
        b.putInt(28, boxCount);
        if (boxOrNull != null) {
            for (int i = 0; i < 6; i++) {
                b.putShort(poolOff + i * 2, boxOrNull[i]);
            }
        }
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(b.array(), 0, crcOff);
        b.putInt(crcOff, (int) crc.getValue());
        return b.array();
    }

    private static byte[] buildMcntWithBlocksSoundsTabs(
        String[] blockIds,
        int[] mshpBlockIdxs,
        long[] mshpPacked,
        byte[] msh2Raw,
        String soundId,
        String soundSub,
        float soundRange,
        int soundFlags,
        String tabId,
        String tabTitle,
        int tabIcon,
        int tabSort
    ) {
        java.io.ByteArrayOutputStream pool = new java.io.ByteArrayOutputStream();
        int[] bOff = new int[blockIds.length];
        int[] bLen = new int[blockIds.length];
        for (int i = 0; i < blockIds.length; i++) {
            byte[] raw = blockIds[i].getBytes(StandardCharsets.UTF_8);
            bOff[i] = pool.size();
            bLen[i] = raw.length;
            pool.writeBytes(raw);
        }
        int sIdOff = 0, sIdLen = 0, sSubOff = 0, sSubLen = 0;
        if (soundId != null) {
            byte[] raw = soundId.getBytes(StandardCharsets.UTF_8);
            sIdOff = pool.size();
            sIdLen = raw.length;
            pool.writeBytes(raw);
            if (soundSub != null && !soundSub.isEmpty()) {
                byte[] sr = soundSub.getBytes(StandardCharsets.UTF_8);
                sSubOff = pool.size();
                sSubLen = sr.length;
                pool.writeBytes(sr);
            }
        }
        int tIdOff = 0, tIdLen = 0, tTitleOff = 0, tTitleLen = 0;
        if (tabId != null) {
            byte[] raw = tabId.getBytes(StandardCharsets.UTF_8);
            tIdOff = pool.size();
            tIdLen = raw.length;
            pool.writeBytes(raw);
            if (tabTitle != null && !tabTitle.isEmpty()) {
                byte[] tr = tabTitle.getBytes(StandardCharsets.UTF_8);
                tTitleOff = pool.size();
                tTitleLen = tr.length;
                pool.writeBytes(tr);
            }
        }
        byte[] poolBytes = pool.toByteArray();
        int cur = ItemDef88.MCNT_HEADER_AND_DIR_BYTES;
        int blkOff = cur;
        cur = align8(cur + blockIds.length * McntDefs.STRIDE_BLOCK);
        int sndCnt = soundId != null ? 1 : 0;
        int sndOff = cur;
        cur = align8(cur + sndCnt * McntDefs.STRIDE_SOUND);
        int tabCnt = tabId != null ? 1 : 0;
        int tabOff = cur;
        cur = align8(cur + tabCnt * McntDefs.STRIDE_CREATIVE_TAB);
        int poolOff = cur;
        cur = align8(cur + poolBytes.length);
        int flags = 0;
        int mshpOff = 0;
        if (mshpBlockIdxs != null) {
            flags |= Msh2ShapeReader.MCNT_FLAG_BLOCK_SHAPES;
            mshpOff = cur;
            cur = align8(cur + Msh2ShapeReader.MSHP_HEADER_BYTES + mshpBlockIdxs.length * Msh2ShapeReader.MSHP_ENTRY_BYTES);
        }
        int msh2Off = 0;
        if (msh2Raw != null) {
            flags |= Msh2ShapeReader.MCNT_FLAG_BLOCK_SHAPES_V2;
            msh2Off = cur;
            cur = align8(cur + msh2Raw.length);
        }
        int total = cur;
        ByteBuffer mb = ByteBuffer.allocate(total).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        mb.putInt(0, ItemDef88.MCNT_MAGIC);
        mb.putInt(4, ItemDef88.MCNT_VERSION);
        mb.putInt(8, flags);
        mb.putInt(12, ItemDef88.MCNT_TABLE_COUNT);
        mb.putLong(16, total);
        mb.putInt(24, poolOff);
        mb.putInt(28, poolBytes.length);

        int dBlk = ItemDef88.MCNT_HEADER_BYTES + McntDefs.TBL_BLOCK * ItemDef88.MCNT_DIR_ENTRY_BYTES;
        mb.putInt(dBlk, blockIds.length > 0 ? blkOff : 0);
        mb.putInt(dBlk + 4, blockIds.length);
        mb.putInt(dBlk + 8, McntDefs.STRIDE_BLOCK);
        mb.putInt(dBlk + 12, mshpOff);

        int dItm = ItemDef88.MCNT_HEADER_BYTES + ItemDef88.TBL_ITEM * ItemDef88.MCNT_DIR_ENTRY_BYTES;
        mb.putInt(dItm + 8, ItemDef88.STRIDE);
        mb.putInt(dItm + 12, msh2Off);

        int dEnt = ItemDef88.MCNT_HEADER_BYTES + McntDefs.TBL_ENTITY * ItemDef88.MCNT_DIR_ENTRY_BYTES;
        mb.putInt(dEnt + 8, McntDefs.STRIDE_ENTITY);
        int dEff = ItemDef88.MCNT_HEADER_BYTES + McntDefs.TBL_EFFECT * ItemDef88.MCNT_DIR_ENTRY_BYTES;
        mb.putInt(dEff + 8, McntDefs.STRIDE_EFFECT);

        int dSnd = ItemDef88.MCNT_HEADER_BYTES + McntDefs.TBL_SOUND * ItemDef88.MCNT_DIR_ENTRY_BYTES;
        mb.putInt(dSnd, sndCnt > 0 ? sndOff : 0);
        mb.putInt(dSnd + 4, sndCnt);
        mb.putInt(dSnd + 8, McntDefs.STRIDE_SOUND);

        int dTab = ItemDef88.MCNT_HEADER_BYTES + McntDefs.TBL_CREATIVE_TAB * ItemDef88.MCNT_DIR_ENTRY_BYTES;
        mb.putInt(dTab, tabCnt > 0 ? tabOff : 0);
        mb.putInt(dTab + 4, tabCnt);
        mb.putInt(dTab + 8, McntDefs.STRIDE_CREATIVE_TAB);

        for (int i = 0; i < blockIds.length; i++) {
            int at = blkOff + i * McntDefs.STRIDE_BLOCK;
            mb.putLong(at, Xxh64.hash(blockIds[i]));
            mb.putInt(at + 8, bOff[i]);
            mb.putInt(at + 12, bLen[i]);
            mb.putFloat(at + 16, 2.0f);
            mb.putFloat(at + 20, 6.0f);
        }
        if (soundId != null) {
            mb.putLong(sndOff, Xxh64.hash(soundId));
            mb.putInt(sndOff + 8, sIdOff);
            mb.putInt(sndOff + 12, sIdLen);
            mb.putInt(sndOff + 16, sSubOff);
            mb.putInt(sndOff + 20, sSubLen);
            mb.putFloat(sndOff + 24, 0.8f);
            mb.putFloat(sndOff + 28, 1.25f);
            mb.putFloat(sndOff + 32, soundRange);
            mb.putInt(sndOff + 36, soundFlags);
        }
        if (tabId != null) {
            mb.putLong(tabOff, Xxh64.hash(tabId));
            mb.putInt(tabOff + 8, tIdOff);
            mb.putInt(tabOff + 12, tIdLen);
            mb.putInt(tabOff + 16, tTitleOff);
            mb.putInt(tabOff + 20, tTitleLen);
            mb.putInt(tabOff + 24, tabIcon);
            mb.putShort(tabOff + 28, (short) tabSort);
            mb.putShort(tabOff + 30, (short) 3);
        }
        mb.position(poolOff);
        mb.put(poolBytes);
        if (mshpBlockIdxs != null) {
            mb.putInt(mshpOff, Msh2ShapeReader.MSHP_MAGIC);
            mb.putInt(mshpOff + 4, mshpBlockIdxs.length);
            mb.putInt(mshpOff + 8, Msh2ShapeReader.MSHP_ENTRY_BYTES);
            mb.putInt(mshpOff + 12, 0);
            for (int i = 0; i < mshpBlockIdxs.length; i++) {
                int rec = mshpOff + Msh2ShapeReader.MSHP_HEADER_BYTES + i * Msh2ShapeReader.MSHP_ENTRY_BYTES;
                mb.putInt(rec, mshpBlockIdxs[i]);
                mb.putInt(rec + 4, 0);
                mb.putLong(rec + 8, mshpPacked[i]);
            }
        }
        if (msh2Raw != null) {
            mb.position(msh2Off);
            mb.put(msh2Raw);
        }
        return mb.array();
    }

    private static void expectIae(Runnable r, String msg) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            checks++;
            return;
        }
        throw new AssertionError("FAIL (expected IllegalArgumentException): " + msg);
    }

    private static void testShapesSoundsTabsAndMultiClot() throws Exception {
        // 1. MSHP single-box (3..13) and empty box (0..0 -> insets 16,16,16) + MSH2 collision override.
        long nodePacked = 0x0000_0303_0303_0303L;
        long emptyPacked = 0x0000_1010_1000_0000L;
        byte[] msh2Override = buildSingleEntryMsh2(
            0, Msh2ShapeReader.STATE_DEFAULT, Msh2ShapeReader.OUTLINE,
            new short[] { 8, 0, 8, 56, 32, 56 });
        byte[] sec0 = buildMcntWithBlocksSoundsTabs(
            new String[] { "moda:node", "moda:ghost" },
            new int[] { 0, 1 },
            new long[] { nodePacked, emptyPacked },
            null,
            "moda:hum", "subtitles.moda.hum", 24.0f, McntDefs.SOUND_FLAG_FIXED_RANGE,
            "moda:main", "itemGroup.moda.main", 0, 40000);
        check(Msh2ShapeReader.parseFromMcnt(sec0) == null, "MSHP-only MCNT returns null from parseFromMcnt");
        Msh2ShapeReader mshpOnly = Msh2ShapeReader.parseMshpFromMcnt(sec0);
        check(mshpOnly != null && mshpOnly.entryCount() == 2 && mshpOnly.boxCount() == 1, "MSHP parsed 2 entries, 1 box");
        double[][] nodeBox = mshpOnly.lookupOutline(0, Msh2ShapeReader.STATE_DEFAULT);
        check(nodeBox != null && nodeBox.length == 1
            && nodeBox[0][0] == 3.0 / 16.0 && nodeBox[0][3] == 13.0 / 16.0, "MSHP node box 3..13 px");
        double[][] ghostBox = mshpOnly.lookupOutline(1, Msh2ShapeReader.STATE_DEFAULT);
        check(ghostBox != null && ghostBox.length == 0, "MSHP empty box decoded as explicit 0-box");
        check(!mshpOnly.hasPerStateShape(0) && mshpOnly.hasAnyShape(1) && !mshpOnly.hasAnyShape(2),
            "MSHP hasAnyShape / hasPerStateShape");

        // MSH2 takes precedence over MSHP on identical (block, STATE_DEFAULT, OUTLINE).
        byte[] both = buildMcntWithBlocksSoundsTabs(
            new String[] { "moda:node", "moda:ghost" },
            new int[] { 0, 1 },
            new long[] { nodePacked, emptyPacked },
            msh2Override,
            null, null, 0.0f, 0,
            null, null, 0, 0);
        Msh2ShapeReader combined = Msh2ShapeReader.parseAllFromMcnt(both);
        double[][] overBox = combined.lookupOutline(0, Msh2ShapeReader.STATE_DEFAULT);
        check(overBox != null && overBox.length == 1 && overBox[0][0] == 8.0 / 64.0 && overBox[0][4] == 0.5,
            "MSH2 overrides MSHP on matching key");
        check(combined.lookupOutline(1, Msh2ShapeReader.STATE_DEFAULT).length == 0,
            "MSHP retained for sibling block without MSH2");

        // Malformed MSHP rejected.
        byte[] badMshpMagic = sec0.clone();
        int mshpOff = Xxh64.le32(badMshpMagic, ItemDef88.MCNT_HEADER_BYTES + 12);
        Xxh64.putLe32(badMshpMagic, mshpOff, 0xDEADBEEF);
        expectIae(() -> Msh2ShapeReader.parseMshpFromMcnt(badMshpMagic), "bad MSHP magic");
        byte[] badMshpStride = sec0.clone();
        Xxh64.putLe32(badMshpStride, mshpOff + 8, 8);
        expectIae(() -> Msh2ShapeReader.parseMshpFromMcnt(badMshpStride), "bad MSHP stride");
        byte[] badMshpUnaligned = sec0.clone();
        Xxh64.putLe32(badMshpUnaligned, ItemDef88.MCNT_HEADER_BYTES + 12, mshpOff + 4);
        expectIae(() -> Msh2ShapeReader.parseMshpFromMcnt(badMshpUnaligned), "unaligned MSHP offset");
        byte[] badMshpUnsorted = sec0.clone();
        Xxh64.putLe32(badMshpUnsorted, mshpOff + Msh2ShapeReader.MSHP_HEADER_BYTES, 1);
        expectIae(() -> Msh2ShapeReader.parseMshpFromMcnt(badMshpUnsorted), "unsorted MSHP block_idx");

        // 2. TBL_SOUND and TBL_CREATIVE_TAB parsing + validation.
        McntDefs.SoundDef[] snds = McntDefs.parseSounds(sec0, 3);
        check(snds.length == 1 && snds[0].defId() == 3 && "moda:hum".equals(snds[0].id())
            && "subtitles.moda.hum".equals(snds[0].subtitle())
            && snds[0].volume() == 0.8f && snds[0].pitch() == 1.25f && snds[0].range() == 24.0f
            && snds[0].isFixedRange(), "parseSounds fixed-range record");
        expectIae(() -> new McntDefs.SoundDef(0, "a:b", 1L, "", Float.NaN, 1.0f, 16.0f, 0), "NaN sound volume");
        expectIae(() -> new McntDefs.SoundDef(0, "a:b", 1L, "", 1.0f, 1.0f, -1.0f, 0), "negative sound range");
        check(!new McntDefs.SoundDef(0, "a:b", 1L, "", 1.0f, 1.0f, 0.0f, McntDefs.SOUND_FLAG_FIXED_RANGE).isFixedRange(),
            "zero range is not fixed-range");
        check(!new McntDefs.SoundDef(0, "a:b", 1L, "", 1.0f, 1.0f, 16.0f, 0).isFixedRange(),
            "variable-range flag clear");

        McntDefs.CreativeTabDef[] tabs = McntDefs.parseCreativeTabs(sec0, 2);
        check(tabs.length == 1 && tabs[0].defId() == 2 && "moda:main".equals(tabs[0].id())
            && "itemGroup.moda.main".equals(tabs[0].title())
            && tabs[0].iconItemId() == 0 && tabs[0].sortOrder() == 40000 && tabs[0].flags() == 3,
            "parseCreativeTabs unsigned sortOrder and fields");

        // 3. Creative tab assignment, sentinels, (namespace, sortOrder, id) sorting & slot allocation.
        McntDefs.CreativeTabDef t0 = new McntDefs.CreativeTabDef(0, "moda:main", 1L, "t0", 0, 0, 0);
        McntDefs.CreativeTabDef t1 = new McntDefs.CreativeTabDef(1, "modb:tools", 2L, "t1", 0, 1, 0);
        Map<Integer, McntDefs.CreativeTabDef> byDef = Map.of(0, t0, 1, t1);
        check(McntDefs.resolveCreativeTab("moda:wrench", 0, byDef) == t0, "tabId 0 matches same-namespace tab 0");
        check(McntDefs.resolveCreativeTab("modc:gear", 0, byDef) == t0, "tabId 0 matches cross-namespace tab 0");
        check(McntDefs.resolveCreativeTab("modc:gear", McntDefs.CREATIVE_TAB_UNASSIGNED, byDef) == null,
            "CREATIVE_TAB_UNASSIGNED goes to default tab");
        check(McntDefs.resolveCreativeTab("modc:icon", McntDefs.CREATIVE_TAB_HIDDEN, byDef) == null,
            "CREATIVE_TAB_HIDDEN resolves to null");
        check(McntDefs.resolveCreativeTab("modc:hammer", 1, byDef) == t1, "explicit tabId 1 matches tab 1");
        check(McntDefs.resolveCreativeTab("moda:misc", 99, byDef) == null, "unknown tabId goes to default tab");
        check(McntDefs.resolveCreativeTab("moda:misc", 0, Map.of()) == null, "empty tab map goes to default tab");

        McntDefs.CreativeTabDef[] unsortedTabs = new McntDefs.CreativeTabDef[] {
            new McntDefs.CreativeTabDef(0, "mekanism:tools", 1L, "", 0, 0, 0),
            new McntDefs.CreativeTabDef(1, "enderio:gear", 2L, "", 0, 2, 0),
            new McntDefs.CreativeTabDef(2, "refinedstorage:general", 3L, "", 0, 0, 0),
            new McntDefs.CreativeTabDef(3, "enderio:main", 4L, "", 0, 0, 0),
            new McntDefs.CreativeTabDef(4, "enderio:blocks", 5L, "", 0, 0, 0),
            new McntDefs.CreativeTabDef(5, "mekanism:mekanism", 6L, "", 0, 0, 0),
            new McntDefs.CreativeTabDef(6, "laserio:laserio", 7L, "", 0, 5, 0),
            new McntDefs.CreativeTabDef(7, "mekanismgenerators:mekanismgenerators", 8L, "", 0, 0, 0),
        };
        java.util.Arrays.sort(unsortedTabs, McntDefs.CREATIVE_TAB_ORDER);
        List<String> sortedIds = java.util.Arrays.stream(unsortedTabs).map(McntDefs.CreativeTabDef::id).toList();
        check(sortedIds.equals(List.of(
            "enderio:blocks",
            "enderio:main",
            "enderio:gear",
            "laserio:laserio",
            "mekanism:mekanism",
            "mekanism:tools",
            "mekanismgenerators:mekanismgenerators",
            "refinedstorage:general"
        )), "CREATIVE_TAB_ORDER groups by (namespace, sortOrder, id): " + sortedIds);

        check(McntDefs.rebaseCreativeTabId(0, 0, 3) == McntDefs.CREATIVE_TAB_UNASSIGNED,
            "rebaseCreativeTabId maps 0-tab pack tabId 0 to unassigned");
        check(McntDefs.rebaseCreativeTabId(1, 2, 3) == 4, "rebaseCreativeTabId shifts valid index");
        check(McntDefs.rebaseCreativeTabId(2, 2, 3) == McntDefs.CREATIVE_TAB_UNASSIGNED,
            "rebaseCreativeTabId maps out-of-range tabId to unassigned");
        check(McntDefs.rebaseCreativeTabId(McntDefs.CREATIVE_TAB_HIDDEN, 2, 3) == McntDefs.CREATIVE_TAB_HIDDEN,
            "rebaseCreativeTabId preserves CREATIVE_TAB_HIDDEN");
        check(McntDefs.rebaseCreativeTabId(McntDefs.CREATIVE_TAB_HIDDEN, 0, 0) == McntDefs.CREATIVE_TAB_HIDDEN,
            "rebaseCreativeTabId preserves CREATIVE_TAB_HIDDEN in 0-tab pack");
        check(McntDefs.rebaseCreativeTabIconId(2, 5, 10) == 12, "rebaseCreativeTabIconId shifts valid index");
        check(McntDefs.rebaseCreativeTabIconId(5, 5, 10) == McntDefs.CREATIVE_TAB_ICON_NONE,
            "rebaseCreativeTabIconId maps out-of-range icon to ICON_NONE");
        check(McntDefs.rebaseCreativeTabIconId(McntDefs.CREATIVE_TAB_ICON_NONE, 5, 10) == McntDefs.CREATIVE_TAB_ICON_NONE,
            "rebaseCreativeTabIconId preserves ICON_NONE");

        Set<Long> occupied = new java.util.HashSet<>();
        for (int c = 0; c <= 6; c++) {
            occupied.add(McntDefs.packCreativeTabSlot(0, c));
            occupied.add(McntDefs.packCreativeTabSlot(1, c));
        }
        occupied.add(McntDefs.packCreativeTabSlot(0, 7)); // simulate pre-occupied TOP:7
        long s1 = McntDefs.allocateCreativeTabSlot(occupied);
        long s2 = McntDefs.allocateCreativeTabSlot(occupied);
        long s3 = McntDefs.allocateCreativeTabSlot(occupied);
        check(s1 == McntDefs.packCreativeTabSlot(1, 7), "first free slot is BOTTOM:7");
        check(s2 == McntDefs.packCreativeTabSlot(0, 8), "second free slot is TOP:8");
        check(s3 == McntDefs.packCreativeTabSlot(1, 8), "third free slot is BOTTOM:8");

        // 4. Multi-.clot HostCoreRuntime loading with 0 items in slot 0 and rebased MSH2 in slot 1.
        byte[] msh2Slot1 = buildSingleEntryMsh2(
            0, Msh2ShapeReader.FACE_EAST, Msh2ShapeReader.OUTLINE,
            new short[] { 32, 16, 16, 64, 48, 48 });
        byte[] sec1 = buildMcntWithBlocksSoundsTabs(
            new String[] { "modb:connector" },
            null, null,
            msh2Slot1,
            "modb:click", "", 16.0f, 0,
            "modb:tab", "itemGroup.modb.tab", 0, 10);
        Path tmp = Files.createTempDirectory("marrow-mc264-multi-");
        HostCoreRuntime rt = new HostCoreRuntime(new FfmNativeBackend(), tmp, HostAbi.MC_26_4_1, true, false, false);
        try {
            int nextBase = rt.loadContentDefs(sec0, 0, true);
            check(nextBase == 0, "0-item clot keeps item nextBase == 0");
            nextBase = rt.loadContentDefs(sec1, nextBase, false);
            check(nextBase == 0, "second 0-item clot keeps item nextBase == 0");
            check(rt.blockDefs().length == 3
                && "moda:node".equals(rt.blockDefs()[0].id())
                && "moda:ghost".equals(rt.blockDefs()[1].id())
                && "modb:connector".equals(rt.blockDefs()[2].id())
                && rt.blockDefs()[2].defId() == 2, "multi-clot preserves slot 0 blocks and appends slot 1");
            check(rt.soundDefs().length == 2
                && "moda:hum".equals(rt.soundDefs()[0].id())
                && "modb:click".equals(rt.soundDefs()[1].id())
                && rt.soundDefs()[1].defId() == 1
                && !rt.soundDefs()[1].isFixedRange(), "multi-clot preserves and appends sounds");
            check(rt.creativeTabDefs().length == 2
                && "moda:main".equals(rt.creativeTabDefs()[0].id())
                && "modb:tab".equals(rt.creativeTabDefs()[1].id())
                && rt.creativeTabDefs()[1].defId() == 1, "multi-clot preserves and appends creative tabs");
            Msh2ShapeReader sr = rt.shapeReader();
            check(sr.lookupOutline(0, Msh2ShapeReader.STATE_DEFAULT) != null
                && sr.lookupOutline(0, Msh2ShapeReader.STATE_DEFAULT)[0][0] == 3.0 / 16.0,
                "multi-clot keeps slot 0 block 0 MSHP shape");
            check(sr.lookupOutline(1, Msh2ShapeReader.STATE_DEFAULT) != null
                && sr.lookupOutline(1, Msh2ShapeReader.STATE_DEFAULT).length == 0,
                "multi-clot keeps slot 0 block 1 empty MSHP shape");
            check(sr.hasPerStateShape(2), "multi-clot rebases slot 1 per-state MSH2 to defId 2");
            check(sr.lookupExact(2, Msh2ShapeReader.FACE_EAST, Msh2ShapeReader.OUTLINE) != null
                && sr.lookupExact(2, Msh2ShapeReader.FACE_EAST, Msh2ShapeReader.OUTLINE)[0][0] == 0.5,
                "multi-clot rebased FACE_EAST shape matches");
            check(sr.lookupExact(2, Msh2ShapeReader.FACE_WEST, Msh2ShapeReader.OUTLINE) == null,
                "lookupExact does not fall back");
            int[] keys = sr.stateKeysForBlock(2);
            check(keys.length == 1 && keys[0] == Msh2ShapeReader.FACE_EAST, "stateKeysForBlock returns [FACE_EAST]");

            // Replace resets prior tables and shapes cleanly.
            byte[] emptySec = buildMcntWithBlocksSoundsTabs(
                new String[0], null, null, null, null, null, 0.0f, 0, null, null, 0, 0);
            rt.loadContentDefs(emptySec, 0);
            check(rt.blockDefs().length == 0 && rt.soundDefs().length == 0
                && rt.creativeTabDefs().length == 0 && rt.shapeReader().entryCount() == 0,
                "loadContentDefs(..., 0) resets blocks, sounds, tabs, and shapes");
        } finally {
            rt.shutdown();
            Files.walk(tmp).sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (java.io.IOException ignored) {}
            });
        }
        expectIae(() -> Msh2ShapeReader.merge(mshpOnly, mshpOnly, -1), "negative merge offset");
        Msh2ShapeReader hi = Msh2ShapeReader.parse(buildSingleEntryMsh2(0xFFFFFFFF, 0, 0, null));
        expectIae(() -> Msh2ShapeReader.merge(Msh2ShapeReader.empty(), hi, 1), "merge block_idx overflow");
    }
    private static byte[] buildMcntWithItemsAndTabs(
        String[] itemIds,
        int[] itemTabIds,
        String[] tabIds,
        int[] tabIconIds
    ) {
        java.io.ByteArrayOutputStream pool = new java.io.ByteArrayOutputStream();
        int[] iOff = new int[itemIds.length];
        int[] iLen = new int[itemIds.length];
        for (int i = 0; i < itemIds.length; i++) {
            byte[] raw = itemIds[i].getBytes(StandardCharsets.UTF_8);
            iOff[i] = pool.size();
            iLen[i] = raw.length;
            pool.writeBytes(raw);
        }
        int[] tOff = new int[tabIds.length];
        int[] tLen = new int[tabIds.length];
        for (int i = 0; i < tabIds.length; i++) {
            byte[] raw = tabIds[i].getBytes(StandardCharsets.UTF_8);
            tOff[i] = pool.size();
            tLen[i] = raw.length;
            pool.writeBytes(raw);
        }
        byte[] poolBytes = pool.toByteArray();
        int cur = ItemDef88.MCNT_HEADER_AND_DIR_BYTES;
        int itemOff = cur;
        cur = align8(cur + itemIds.length * ItemDef88.STRIDE);
        int tabOff = cur;
        cur = align8(cur + tabIds.length * McntDefs.STRIDE_CREATIVE_TAB);
        int poolOff = cur;
        cur = align8(cur + poolBytes.length);
        ByteBuffer mb = ByteBuffer.allocate(cur).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        mb.putInt(0, ItemDef88.MCNT_MAGIC);
        mb.putInt(4, ItemDef88.MCNT_VERSION);
        mb.putInt(8, 0);
        mb.putInt(12, ItemDef88.MCNT_TABLE_COUNT);
        mb.putLong(16, cur);
        mb.putInt(24, poolOff);
        mb.putInt(28, poolBytes.length);
        int dItem = ItemDef88.MCNT_HEADER_BYTES + ItemDef88.TBL_ITEM * ItemDef88.MCNT_DIR_ENTRY_BYTES;
        mb.putInt(dItem, itemIds.length > 0 ? itemOff : 0);
        mb.putInt(dItem + 4, itemIds.length);
        mb.putInt(dItem + 8, ItemDef88.STRIDE);
        int dTab = ItemDef88.MCNT_HEADER_BYTES + McntDefs.TBL_CREATIVE_TAB * ItemDef88.MCNT_DIR_ENTRY_BYTES;
        mb.putInt(dTab, tabIds.length > 0 ? tabOff : 0);
        mb.putInt(dTab + 4, tabIds.length);
        mb.putInt(dTab + 8, McntDefs.STRIDE_CREATIVE_TAB);
        for (int i = 0; i < itemIds.length; i++) {
            int at = itemOff + i * ItemDef88.STRIDE;
            mb.putLong(at + ItemDef88.OFF_ID_HASH, Xxh64.hash(itemIds[i]));
            mb.putInt(at + ItemDef88.OFF_NAME_OFF, iOff[i]);
            mb.putInt(at + ItemDef88.OFF_NAME_LEN, iLen[i]);
            mb.putShort(at + ItemDef88.OFF_MAX_STACK, (short) 64);
            mb.putInt(at + ItemDef88.OFF_TAB_ID, itemTabIds[i]);
        }
        for (int i = 0; i < tabIds.length; i++) {
            int at = tabOff + i * McntDefs.STRIDE_CREATIVE_TAB;
            mb.putLong(at, Xxh64.hash(tabIds[i]));
            mb.putInt(at + 8, tOff[i]);
            mb.putInt(at + 12, tLen[i]);
            mb.putInt(at + 24, tabIconIds[i]);
            mb.putShort(at + 28, (short) i);
        }
        System.arraycopy(poolBytes, 0, mb.array(), poolOff, poolBytes.length);
        return mb.array();
    }

    private static void testCreativeTabPageLayoutAndMultiClotRebase() throws Exception {
        // 1. Page counts and clamping.
        check(CreativeTabPageLayout.pageCount(0) == 1, "0 mod tabs -> 1 page");
        check(CreativeTabPageLayout.pageCount(-3) == 1, "negative mod tabs -> 1 page");
        check(CreativeTabPageLayout.pageCount(1) == 2, "1 mod tab -> 2 pages");
        check(CreativeTabPageLayout.pageCount(9) == 2, "9 mod tabs -> 2 pages");
        check(CreativeTabPageLayout.pageCount(10) == 2, "10 mod tabs -> 2 pages");
        check(CreativeTabPageLayout.pageCount(11) == 3, "11 mod tabs -> 3 pages");
        check(CreativeTabPageLayout.pageCount(20) == 3, "20 mod tabs -> 3 pages");
        check(CreativeTabPageLayout.pageCount(21) == 4, "21 mod tabs -> 4 pages");
        check(CreativeTabPageLayout.clampPage(-1, 2) == 0, "clampPage lower bound");
        check(CreativeTabPageLayout.clampPage(5, 2) == 1, "clampPage upper bound");
        check(CreativeTabPageLayout.clampPage(0, 1) == 0, "clampPage single page");
        check("1 / 2".equals(CreativeTabPageLayout.pageLabel(0, 2)), "pageLabel 1 / 2");
        check("2 / 2".equals(CreativeTabPageLayout.pageLabel(1, 2)), "pageLabel 2 / 2");
        expectIae(() -> CreativeTabPageLayout.modTabPage(-1), "negative modTabPage");
        expectIae(() -> CreativeTabPageLayout.modTabRow(-1), "negative modTabRow");
        expectIae(() -> CreativeTabPageLayout.modTabColumn(-1), "negative modTabColumn");

        // 2. Button geometry strictly inside [leftPos, leftPos + imageWidth], 2 px above tabBarTop.
        int top240 = (240 - 136) / 2; // 52
        int top360 = (360 - 136) / 2; // 112
        int top180 = (180 - 136) / 2; // 22
        check(CreativeTabPageLayout.buttonY(top240) == 2, "buttonY at height=240 is 2");
        check(CreativeTabPageLayout.buttonY(top240) + CreativeTabPageLayout.BUTTON_SIZE + 2 == top240 - 28,
            "2 px gap above tabBarTop at height=240");
        check(CreativeTabPageLayout.buttonY(top360) == 62, "buttonY at height=360 is 62");
        check(CreativeTabPageLayout.buttonY(top180) == 2, "buttonY clamps to 2 on short viewport");
        int leftPos = 100;
        int imageWidth = 195;
        check(CreativeTabPageLayout.prevButtonX(leftPos) == 100, "prevButtonX flush left");
        check(CreativeTabPageLayout.nextButtonX(leftPos, imageWidth) == 275, "nextButtonX flush right");
        check(CreativeTabPageLayout.nextButtonX(leftPos, imageWidth) + CreativeTabPageLayout.BUTTON_SIZE == leftPos + imageWidth,
            "nextButton stays inside imageWidth");
        check(CreativeTabPageLayout.labelCenterX(leftPos, imageWidth) == 197, "labelCenterX centered");
        check(CreativeTabPageLayout.containsPoint(100, 62, 20, 20, 100.0, 62.0), "containsPoint top-left inclusive");
        check(!CreativeTabPageLayout.containsPoint(100, 62, 20, 20, 120.0, 62.0), "containsPoint right exclusive");
        check(!CreativeTabPageLayout.containsPoint(100, 62, 20, 20, 100.0, 82.0), "containsPoint bottom exclusive");

        // 3. Partitioning: 10 vanilla + 4 pinned + {0, 9, 10, 11} mod tabs.
        record FakeTab(String id, boolean pinned, boolean vanilla, int regId) {}
        List<FakeTab> base = new ArrayList<>();
        List<FakeTab> pinned = List.of(
            new FakeTab("minecraft:hotbar", true, true, 5),
            new FakeTab("minecraft:search", true, true, 6),
            new FakeTab("minecraft:op_blocks", true, true, 12),
            new FakeTab("minecraft:inventory", true, true, 13)
        );
        for (int i = 0; i < 5; i++) {
            base.add(new FakeTab("minecraft:top_" + i, false, true, i));
        }
        base.add(pinned.get(0));
        base.add(pinned.get(1));
        for (int i = 0; i < 5; i++) {
            base.add(new FakeTab("minecraft:bot_" + i, false, true, 7 + i));
        }
        base.add(pinned.get(2));
        base.add(pinned.get(3));

        for (int modCount : new int[] { 0, 9, 10, 11 }) {
            List<FakeTab> all = new ArrayList<>(base);
            List<FakeTab> mods = new ArrayList<>();
            for (int i = 0; i < modCount; i++) {
                mods.add(new FakeTab("mod:tab_" + i, false, false, 100 + i));
            }
            // Insert reversed to verify modOrder restores deterministic registration order.
            for (int i = modCount - 1; i >= 0; i--) {
                all.add(mods.get(i));
            }
            CreativeTabPageLayout.Plan<FakeTab> plan = CreativeTabPageLayout.partition(
                all, FakeTab::pinned, FakeTab::vanilla, java.util.Comparator.comparingInt(FakeTab::regId));
            int wantPages = modCount == 0 ? 1 : (modCount <= 10 ? 2 : 3);
            check(plan.pageCount() == wantPages, "plan pageCount for " + modCount + " mod tabs");
            check(plan.visibleForPage(0).equals(base), "page 0 keeps exact vanilla + pinned order for " + modCount);
            for (FakeTab p : pinned) {
                check(plan.pageOf(p) == -1 && plan.modSlot(p) == null, "pinned tab unpaged: " + p.id());
            }
            for (FakeTab v : base) {
                if (!v.pinned()) {
                    check(plan.pageOf(v) == 0 && plan.modSlot(v) == null, "vanilla tab on page 0: " + v.id());
                }
            }
            for (int pg = 1; pg < wantPages; pg++) {
                List<FakeTab> vis = plan.visibleForPage(pg);
                int start = (pg - 1) * 10;
                int end = Math.min(modCount, start + 10);
                check(vis.size() == (end - start) + pinned.size(),
                    "page " + pg + " visible count for " + modCount);
                check(vis.subList(0, end - start).equals(mods.subList(start, end)),
                    "page " + pg + " mod tab order for " + modCount);
                check(vis.subList(end - start, vis.size()).equals(pinned),
                    "page " + pg + " contains all pinned tabs for " + modCount);
            }
            for (int i = 0; i < modCount; i++) {
                CreativeTabPageLayout.Slot s = plan.modSlot(mods.get(i));
                int wantRow = (i % 10) < 5 ? CreativeTabPageLayout.ROW_TOP : CreativeTabPageLayout.ROW_BOTTOM;
                int wantCol = (i % 10) % 5;
                int wantPage = 1 + (i / 10);
                check(s != null && s.page() == wantPage && s.row() == wantRow && s.column() == wantCol,
                    "mod slot " + i + " of " + modCount + " -> " + s);
                check(plan.pageOf(mods.get(i)) == wantPage, "pageOf mod " + i);
            }
            if (modCount == 9) {
                long topCnt = mods.stream().filter(m -> plan.modSlot(m).row() == CreativeTabPageLayout.ROW_TOP).count();
                long botCnt = mods.stream().filter(m -> plan.modSlot(m).row() == CreativeTabPageLayout.ROW_BOTTOM).count();
                check(topCnt == 5 && botCnt == 4, "9 mod tabs split 5 top + 4 bottom");

                // 3b. Initial page sync against vanilla's static selectedTab (no init re-entry).
                FakeTab defaultTab = base.get(0);
                FakeTab opBlocks = pinned.get(2);
                FakeTab searchTab = pinned.get(1);
                FakeTab page2ModTab = mods.get(3);
                // Repro A: after reset() sets currentPage=0, stale static selectedTab on page 2 (index 1)
                // resolves directly to page 1 on the first init() pass.
                check(plan.resolvePage(0, false, page2ModTab, true, defaultTab, FakeTab::pinned) == 1,
                    "resolvePage syncs to stale static selectedTab on page 2 after reset");
                // Repro B: pinned OP_BLOCKS selected on page 2, then disabled (shouldDisplay=false),
                // falls back to defaultTab on page 0 on the first init() pass.
                check(plan.resolvePage(1, false, opBlocks, false, defaultTab, FakeTab::pinned) == 0,
                    "resolvePage falls back to page 0 when pinned OP_BLOCKS is hidden");
                // Displayable pinned tab preserves currentPage; hidden mod tab or null falls back to page 0.
                check(plan.resolvePage(1, false, searchTab, true, defaultTab, FakeTab::pinned) == 1,
                    "resolvePage keeps currentPage for displayable pinned tab");
                check(plan.resolvePage(1, false, page2ModTab, false, defaultTab, FakeTab::pinned) == 0,
                    "resolvePage falls back to page 0 when mod selectedTab is hidden");
                check(plan.resolvePage(1, false, null, false, defaultTab, FakeTab::pinned) == 0,
                    "resolvePage falls back to page 0 when selectedTab is null");
                // Explicit page flip ignores old selectedTab and clamps to valid bounds.
                check(plan.resolvePage(1, true, defaultTab, true, defaultTab, FakeTab::pinned) == 1,
                    "resolvePage preserves pending page flip");
                check(plan.resolvePage(9, true, defaultTab, true, defaultTab, FakeTab::pinned) == 1,
                    "resolvePage clamps pending page flip");
            }
        }

        // 4. Multi-.clot HostCoreRuntime.loadContentDefs rebases tabId and iconItemId.
        byte[] pack0 = buildMcntWithItemsAndTabs(
            new String[] { "moda:icon", "moda:wrench" },
            new int[] { McntDefs.CREATIVE_TAB_HIDDEN, 0 },
            new String[] { "moda:main" },
            new int[] { 0 });
        byte[] pack1 = buildMcntWithItemsAndTabs(
            new String[] { "modb:a", "modb:b", "modb:c", "modb:d" },
            new int[] { 1, 0, 99, McntDefs.CREATIVE_TAB_HIDDEN },
            new String[] { "modb:t0", "modb:t1" },
            new int[] { 1, 42 });
        byte[] pack2 = buildMcntWithItemsAndTabs(
            new String[] { "modc:plain", "modc:hidden" },
            new int[] { 0, McntDefs.CREATIVE_TAB_HIDDEN },
            new String[0],
            new int[0]);
        Path tmp = Files.createTempDirectory("marrow-mc264-tab-rebase-");
        HostCoreRuntime rt = new HostCoreRuntime(new FfmNativeBackend(), tmp, HostAbi.MC_26_4_1, true, false, false);
        try {
            int baseIdx = rt.loadContentDefs(pack0, 0, true);
            baseIdx = rt.loadContentDefs(pack1, baseIdx, false);
            baseIdx = rt.loadContentDefs(pack2, baseIdx, false);
            check(baseIdx == 8, "multi-clot total item count == 8");
            ItemDef88[] items = rt.itemDefs();
            McntDefs.CreativeTabDef[] tabs = rt.creativeTabDefs();
            check(tabs.length == 3, "multi-clot total tab count == 3");
            check(tabs[0].iconItemId() == 0, "pack0 tab0 iconItemId == 0");
            check(tabs[1].iconItemId() == 3, "pack1 tab0 iconItemId rebased 1 + 2 == 3");
            check(tabs[2].iconItemId() == McntDefs.CREATIVE_TAB_ICON_NONE, "pack1 tab1 out-of-range icon -> ICON_NONE");
            check(items[0].tabId == McntDefs.CREATIVE_TAB_HIDDEN, "pack0 hidden item preserved");
            check(items[1].tabId == 0, "pack0 item tabId == 0");
            check(items[2].tabId == 2, "pack1 item0 tabId rebased 1 + 1 == 2");
            check(items[3].tabId == 1, "pack1 item1 tabId rebased 0 + 1 == 1");
            check(items[4].tabId == McntDefs.CREATIVE_TAB_UNASSIGNED, "pack1 out-of-range tabId -> UNASSIGNED");
            check(items[5].tabId == McntDefs.CREATIVE_TAB_HIDDEN, "pack1 hidden item preserved");
            check(items[6].tabId == McntDefs.CREATIVE_TAB_UNASSIGNED, "pack2 0-tab default tabId 0 -> UNASSIGNED");
            check(items[7].tabId == McntDefs.CREATIVE_TAB_HIDDEN, "pack2 0-tab hidden item preserved");
        } finally {
            rt.shutdown();
            try (java.util.stream.Stream<Path> walk = Files.walk(tmp)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (java.io.IOException ignored) {}
                });
            }
        }
    }

    private static void testMetalPrimitiveTopology(Path metalDeviceClass) throws Exception {
        check(Files.isRegularFile(metalDeviceClass),
            "MetalBackend$MetalDeviceBackend.class compiled alongside Mc264Adapter");
        ClassModel dm = ClassFile.of().parse(Files.readAllBytes(metalDeviceClass));
        boolean callsMapTopology = false;
        for (java.lang.classfile.MethodModel mm : dm.methods()) {
            if (!"compilePipeline".equals(mm.methodName().stringValue()) || mm.code().isEmpty()) {
                continue;
            }
            for (java.lang.classfile.CodeElement el : mm.code().get()) {
                if (el instanceof java.lang.classfile.instruction.InvokeInstruction inv
                    && "com/marrow/mc264/metal/MetalBackend".equals(inv.owner().asInternalName())
                    && "mapTopology".equals(inv.name().stringValue())
                    && "(Lcom/mojang/renderpearl/api/pipeline/PrimitiveTopology;)I"
                        .equals(inv.typeSymbol().descriptorString())) {
                    callsMapTopology = true;
                }
            }
        }
        check(callsMapTopology,
            "MetalBackend$MetalDeviceBackend.compilePipeline delegates topology mapping to MetalBackend.mapTopology");

        String cp = System.getenv("MARROW_MC264_CP");
        if (cp == null || cp.isBlank()) {
            return;
        }
        List<java.net.URL> urls = new ArrayList<>();
        Path agentJar = Path.of("host", "build", "marrow-agent-core.jar");
        check(Files.isRegularFile(agentJar), "marrow-agent-core.jar exists for Metal topology test");
        urls.add(agentJar.toUri().toURL());
        for (String part : cp.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            if (!part.isBlank()) {
                Path p = Path.of(part.trim());
                if (Files.exists(p)) {
                    urls.add(p.toUri().toURL());
                }
            }
        }
        try (java.net.URLClassLoader cl = new java.net.URLClassLoader(
            urls.toArray(java.net.URL[]::new), ClassLoader.getPlatformClassLoader())) {
            Class<?> topoCls = Class.forName(
                "com.mojang.renderpearl.api.pipeline.PrimitiveTopology", true, cl);
            Class<?> vkConstCls = Class.forName(
                "com.mojang.renderpearl.backend.vulkan.VulkanConst", true, cl);
            Class<?> metalCls = Class.forName(
                "com.marrow.mc264.metal.MetalBackend", true, cl);
            java.lang.reflect.Method toVk = vkConstCls.getMethod("toVk", topoCls);
            java.lang.reflect.Method mapTopology = metalCls.getMethod("mapTopology", topoCls);
            java.lang.reflect.Method indexCount = topoCls.getMethod("indexCount", int.class);

            Object[] values = topoCls.getEnumConstants();
            check(values != null && values.length == 8,
                "expected 8 PrimitiveTopology variants in 26.4.1, got " + (values == null ? 0 : values.length));
            Map<String, Integer> expectedByName = Map.of(
                "LINES", 0,
                "DEBUG_LINES", 2,
                "DEBUG_LINE_STRIP", 3,
                "POINTS", 4,
                "TRIANGLES", 0,
                "TRIANGLE_STRIP", 1,
                "TRIANGLE_FAN", 5,
                "QUADS", 0
            );
            for (Object v : values) {
                String name = ((Enum<?>) v).name();
                int vk = (Integer) toVk.invoke(null, v);
                // VkPrimitiveTopology -> MsysMtlPipelineDesc.topology (metal_dispatch.h).
                int expectedFromVk = switch (vk) {
                    case 0 -> 4; // VK_PRIMITIVE_TOPOLOGY_POINT_LIST -> Points
                    case 1 -> 2; // VK_PRIMITIVE_TOPOLOGY_LINE_LIST -> Lines
                    case 2 -> 3; // VK_PRIMITIVE_TOPOLOGY_LINE_STRIP -> LineStrip
                    case 3 -> 0; // VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST -> Triangles
                    case 4 -> 1; // VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP -> TriangleStrip
                    case 5 -> 5; // VK_PRIMITIVE_TOPOLOGY_TRIANGLE_FAN -> TriangleFan
                    default -> throw new AssertionError("Unexpected VkPrimitiveTopology " + vk + " for " + name);
                };
                int actual = (Integer) mapTopology.invoke(null, v);
                check(actual == expectedFromVk,
                    "MetalBackend.mapTopology(" + name + ")=" + actual
                        + " must match VulkanConst.toVk=" + vk + " (expected Metal " + expectedFromVk + ")");
                Integer expectedNamed = expectedByName.get(name);
                check(expectedNamed != null && actual == expectedNamed,
                    "MetalBackend.mapTopology(" + name + ")=" + actual + " expected " + expectedNamed);
                if ("LINES".equals(name) || "QUADS".equals(name)) {
                    int idx4 = (Integer) indexCount.invoke(v, 4);
                    check(idx4 == 6 && actual == 0,
                        name + " expands 4 vertices to 6 triangle indices (got " + idx4 + ", topo=" + actual + ")");
                }
            }
            boolean threwNpe = false;
            try {
                mapTopology.invoke(null, new Object[] { null });
            } catch (java.lang.reflect.InvocationTargetException ite) {
                threwNpe = ite.getCause() instanceof NullPointerException;
            }
            check(threwNpe, "MetalBackend.mapTopology(null) throws NullPointerException");
        }
    }

    private static void testRenderpearlWorldBridgeSamplers(Path bridgeClass) throws Exception {
        check(Files.isRegularFile(bridgeClass), "RenderpearlWorldBridge.class compiled alongside Mc264Adapter");
        ClassModel bm = ClassFile.of().parse(Files.readAllBytes(bridgeClass));
        String owner = "com/marrow/mc264/RenderpearlWorldBridge";
        String addrOwner = "com/mojang/renderpearl/api/textures/AddressMode";
        String filtOwner = "com/mojang/renderpearl/api/textures/FilterMode";

        Map<String, Long> handles = new HashMap<>();
        Map<Long, String> seenValues = new HashMap<>();
        for (FieldModel fm : bm.fields()) {
            String name = fm.fieldName().stringValue();
            if (!name.startsWith("HANDLE_")) {
                continue;
            }
            ConstantValueAttribute cv = fm.findAttribute(Attributes.constantValue()).orElse(null);
            if (cv != null && cv.constant().constantValue() instanceof Long lv) {
                handles.put(name, lv);
                String prev = seenValues.put(lv, name);
                check(prev == null, "RenderpearlWorldBridge handle collision between " + prev + " and " + name + ": " + lv);
            }
        }
        check(Long.valueOf(4L).equals(handles.get("HANDLE_SAMPLER_NEAREST")), "HANDLE_SAMPLER_NEAREST == 4");
        check(Long.valueOf(5L).equals(handles.get("HANDLE_SAMPLER_LINEAR")), "HANDLE_SAMPLER_LINEAR == 5");
        check(Long.valueOf(0x4000_0007L).equals(handles.get("HANDLE_SAMPLER_NEAREST_REPEAT")),
            "HANDLE_SAMPLER_NEAREST_REPEAT == 0x4000_0007");
        check(Long.valueOf(0x4000_0008L).equals(handles.get("HANDLE_SAMPLER_LINEAR_REPEAT")),
            "HANDLE_SAMPLER_LINEAR_REPEAT == 0x4000_0008");

        Set<String> samplerFields = Set.of(
            "nearestSampler", "linearSampler", "nearestRepeatSampler", "linearRepeatSampler");
        Map<String, String> created = new HashMap<>();
        Map<Long, String> dispatched = new HashMap<>();
        Set<String> closedFields = new java.util.HashSet<>();
        Set<String> clearedFields = new java.util.HashSet<>();
        boolean regGuarded = false;
        boolean destroyGuarded = false;

        for (java.lang.classfile.MethodModel mm : bm.methods()) {
            if (mm.code().isEmpty()) {
                continue;
            }
            String mname = mm.methodName().stringValue();
            if ("ensureBuiltins".equals(mname)) {
                List<String> enums = new ArrayList<>();
                String pendingSpec = null;
                for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                    if (ce instanceof java.lang.classfile.instruction.FieldInstruction fi) {
                        String fo = fi.owner().asInternalName();
                        String fn = fi.name().stringValue();
                        if (fi.opcode() == java.lang.classfile.Opcode.GETSTATIC
                            && (addrOwner.equals(fo) || filtOwner.equals(fo))) {
                            enums.add(fn);
                        } else if (fi.opcode() == java.lang.classfile.Opcode.PUTFIELD
                            && owner.equals(fo) && pendingSpec != null) {
                            created.put(fn, pendingSpec);
                            pendingSpec = null;
                        }
                    } else if (ce instanceof java.lang.classfile.instruction.InvokeInstruction ii
                        && "createSampler".equals(ii.name().stringValue())) {
                        check(enums.size() >= 4, "createSampler preceded by 4 AddressMode/FilterMode constants");
                        int sz = enums.size();
                        pendingSpec = String.join(",", enums.subList(sz - 4, sz));
                        enums.clear();
                    }
                }
            } else if ("sampler".equals(mname)) {
                Long lastConst = null;
                for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                    if (ce instanceof java.lang.classfile.instruction.ConstantInstruction ci
                        && ci.constantValue() instanceof Long lv) {
                        lastConst = lv;
                    } else if (ce instanceof java.lang.classfile.instruction.FieldInstruction fi
                        && fi.opcode() == java.lang.classfile.Opcode.GETFIELD
                        && owner.equals(fi.owner().asInternalName())
                        && samplerFields.contains(fi.name().stringValue())
                        && lastConst != null) {
                        dispatched.put(lastConst, fi.name().stringValue());
                        lastConst = null;
                    }
                }
            } else if ("close".equals(mname)) {
                String lastField = null;
                for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                    if (ce instanceof java.lang.classfile.instruction.FieldInstruction fi
                        && owner.equals(fi.owner().asInternalName())
                        && samplerFields.contains(fi.name().stringValue())) {
                        if (fi.opcode() == java.lang.classfile.Opcode.GETFIELD) {
                            lastField = fi.name().stringValue();
                        } else if (fi.opcode() == java.lang.classfile.Opcode.PUTFIELD) {
                            clearedFields.add(fi.name().stringValue());
                            lastField = null;
                        }
                    } else if (ce instanceof java.lang.classfile.instruction.InvokeInstruction ii
                        && "close".equals(ii.name().stringValue())
                        && "com/mojang/renderpearl/api/textures/GpuSampler".equals(ii.owner().asInternalName())
                        && lastField != null) {
                        closedFields.add(lastField);
                        lastField = null;
                    }
                }
            } else if ("registerSampler".equals(mname) || "destroySampler".equals(mname)) {
                for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                    if (ce instanceof java.lang.classfile.instruction.InvokeInstruction ii
                        && owner.equals(ii.owner().asInternalName())
                        && "isBuiltinRepeatSampler".equals(ii.name().stringValue())) {
                        if ("registerSampler".equals(mname)) {
                            regGuarded = true;
                        } else {
                            destroyGuarded = true;
                        }
                    }
                }
            }
        }

        check("CLAMP_TO_EDGE,CLAMP_TO_EDGE,NEAREST,NEAREST".equals(created.get("nearestSampler")),
            "nearestSampler is clamp + nearest: " + created);
        check("CLAMP_TO_EDGE,CLAMP_TO_EDGE,LINEAR,LINEAR".equals(created.get("linearSampler")),
            "linearSampler is clamp + linear: " + created);
        check("REPEAT,REPEAT,NEAREST,NEAREST".equals(created.get("nearestRepeatSampler")),
            "nearestRepeatSampler is repeat + nearest: " + created);
        check("REPEAT,REPEAT,LINEAR,LINEAR".equals(created.get("linearRepeatSampler")),
            "linearRepeatSampler is repeat + linear: " + created);

        check("nearestSampler".equals(dispatched.get(4L)), "sampler(4) -> nearestSampler");
        check("linearSampler".equals(dispatched.get(5L)), "sampler(5) -> linearSampler");
        check("nearestRepeatSampler".equals(dispatched.get(0x4000_0007L)),
            "sampler(0x4000_0007) -> nearestRepeatSampler");
        check("linearRepeatSampler".equals(dispatched.get(0x4000_0008L)),
            "sampler(0x4000_0008) -> linearRepeatSampler");

        check(closedFields.equals(samplerFields), "close() closes all 4 built-in samplers: " + closedFields);
        check(clearedFields.equals(samplerFields), "close() clears all 4 built-in sampler fields: " + clearedFields);
        check(regGuarded && destroyGuarded, "registerSampler and destroySampler guard built-in repeat samplers");

        check(Long.valueOf(0x4000_0009L).equals(handles.get("HANDLE_PIPE_V32_CUTOUT")),
            "HANDLE_PIPE_V32_CUTOUT == 0x4000_0009");
        check(Long.valueOf(0x4000_000AL).equals(handles.get("HANDLE_PIPE_V32_TRANSLUCENT")),
            "HANDLE_PIPE_V32_TRANSLUCENT == 0x4000_000A");

        Path builtinClass = bridgeClass.resolveSibling("RenderpearlBuiltinPipelines.class");
        check(Files.isRegularFile(builtinClass), "RenderpearlBuiltinPipelines.class compiled alongside bridge");
        ClassModel pm = ClassFile.of().parse(Files.readAllBytes(builtinClass));
        Integer v32PushBytes = null;
        for (FieldModel fm : pm.fields()) {
            if ("V32_PUSH_BYTES".equals(fm.fieldName().stringValue())) {
                ConstantValueAttribute cv = fm.findAttribute(Attributes.constantValue()).orElse(null);
                if (cv != null && cv.constant().constantValue() instanceof Integer iv) {
                    v32PushBytes = iv;
                }
            }
        }
        check(Integer.valueOf(112).equals(v32PushBytes), "V32_PUSH_BYTES == 112 (got " + v32PushBytes + ")");

        Set<String> v32PipeFields = Set.of("pipeV32Opaque", "pipeV32Cutout", "pipeV32Translucent");
        Map<Long, String> v32Dispatched = new HashMap<>();
        Set<String> v32Closed = new java.util.HashSet<>();
        Set<String> v32Cleared = new java.util.HashSet<>();
        boolean pipeRegGuarded = false;
        boolean pipeDestroyGuarded = false;
        boolean reservedCallsV32 = false;
        Set<Long> reservedConsts = new java.util.HashSet<>();
        boolean vfxGuardedBeforeCompile = false;
        boolean postGuardedBeforeCompile = false;
        for (java.lang.classfile.MethodModel mm : bm.methods()) {
            if (mm.code().isEmpty()) {
                continue;
            }
            String mname = mm.methodName().stringValue();
            if ("pipeline".equals(mname)) {
                Long lastConst = null;
                for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                    if (ce instanceof java.lang.classfile.instruction.ConstantInstruction ci
                        && ci.constantValue() instanceof Long lv) {
                        lastConst = lv;
                    } else if (ce instanceof java.lang.classfile.instruction.FieldInstruction fi
                        && fi.opcode() == java.lang.classfile.Opcode.GETFIELD
                        && owner.equals(fi.owner().asInternalName())
                        && v32PipeFields.contains(fi.name().stringValue())
                        && lastConst != null) {
                        v32Dispatched.putIfAbsent(lastConst, fi.name().stringValue());
                        lastConst = null;
                    }
                }
            } else if ("closeBuiltinPipelines".equals(mname)) {
                String lastField = null;
                for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                    if (ce instanceof java.lang.classfile.instruction.FieldInstruction fi
                        && owner.equals(fi.owner().asInternalName())
                        && v32PipeFields.contains(fi.name().stringValue())) {
                        if (fi.opcode() == java.lang.classfile.Opcode.GETFIELD) {
                            lastField = fi.name().stringValue();
                        } else if (fi.opcode() == java.lang.classfile.Opcode.PUTFIELD) {
                            v32Cleared.add(fi.name().stringValue());
                            lastField = null;
                        }
                    } else if (ce instanceof java.lang.classfile.instruction.InvokeInstruction ii
                        && "close".equals(ii.name().stringValue())
                        && "com/mojang/renderpearl/api/pipeline/CompiledRenderPipeline".equals(ii.owner().asInternalName())
                        && lastField != null) {
                        v32Closed.add(lastField);
                        lastField = null;
                    }
                }
            } else if ("isReservedBuiltinPipeline".equals(mname)) {
                for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                    if (ce instanceof java.lang.classfile.instruction.ConstantInstruction ci
                        && ci.constantValue() instanceof Long lv) {
                        reservedConsts.add(lv);
                    } else if (ce instanceof java.lang.classfile.instruction.InvokeInstruction ii
                        && owner.equals(ii.owner().asInternalName())
                        && "isBuiltinV32Pipeline".equals(ii.name().stringValue())) {
                        reservedCallsV32 = true;
                    }
                }
            } else if ("registerPipeline".equals(mname) || "destroyPipeline".equals(mname)) {
                for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                    if (ce instanceof java.lang.classfile.instruction.InvokeInstruction ii
                        && owner.equals(ii.owner().asInternalName())
                        && "isReservedBuiltinPipeline".equals(ii.name().stringValue())) {
                        if ("registerPipeline".equals(mname)) {
                            pipeRegGuarded = true;
                        } else {
                            pipeDestroyGuarded = true;
                        }
                    }
                }
            } else if ("drainResourceCommands".equals(mname)) {
                int guardsSinceCompile = 0;
                for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                    if (ce instanceof java.lang.classfile.instruction.InvokeInstruction ii) {
                        String iname = ii.name().stringValue();
                        String iowner = ii.owner().asInternalName();
                        if (owner.equals(iowner) && "isReservedBuiltinPipeline".equals(iname)) {
                            guardsSinceCompile++;
                        } else if ("com/marrow/mc264/RenderpearlBuiltinPipelines".equals(iowner)) {
                            if ("compileCustomVfx".equals(iname)) {
                                vfxGuardedBeforeCompile = guardsSinceCompile > 0;
                                guardsSinceCompile = 0;
                            } else if ("compilePostPass".equals(iname)) {
                                postGuardedBeforeCompile = guardsSinceCompile > 0;
                                guardsSinceCompile = 0;
                            }
                        }
                    }
                }
            }
        }
        check("pipeV32Opaque".equals(v32Dispatched.get(8L)), "pipeline(8) -> pipeV32Opaque");
        check("pipeV32Cutout".equals(v32Dispatched.get(0x4000_0009L)),
            "pipeline(0x4000_0009) -> pipeV32Cutout");
        check("pipeV32Translucent".equals(v32Dispatched.get(0x4000_000AL)),
            "pipeline(0x4000_000A) -> pipeV32Translucent");
        check(v32Closed.equals(v32PipeFields), "closeBuiltinPipelines() closes all 3 V32 pipelines: " + v32Closed);
        check(v32Cleared.equals(v32PipeFields), "closeBuiltinPipelines() clears all 3 V32 pipelines: " + v32Cleared);
        check(reservedCallsV32 && reservedConsts.containsAll(Set.of(16L, 0x4000_0001L, 0x4000_0005L)),
            "isReservedBuiltinPipeline checks FIRST_USER_HANDLE, V32, UI48, and LOOK_GRADE: " + reservedConsts);
        check(pipeRegGuarded && pipeDestroyGuarded, "registerPipeline and destroyPipeline guard reserved built-in pipelines");
        check(vfxGuardedBeforeCompile && postGuardedBeforeCompile,
            "drainResourceCommands checks isReservedBuiltinPipeline before compileCustomVfx and compilePostPass");

        Path bakerClass = bridgeClass.resolveSibling("RenderpearlItemIconBaker.class");
        check(Files.isRegularFile(bakerClass), "RenderpearlItemIconBaker.class compiled alongside bridge");
        ClassModel icm = ClassFile.of().parse(Files.readAllBytes(bakerClass));
        Integer maxSlots = null;
        Integer maxBakes = null;
        boolean usesPendingBakeQueue = false;
        boolean usesUnboundedClq = false;
        for (FieldModel fm : icm.fields()) {
            String fn = fm.fieldName().stringValue();
            String desc = fm.fieldTypeSymbol().descriptorString();
            if ("pending".equals(fn) && "Lcom/marrow/hostcore/PendingBakeQueue;".equals(desc)) {
                usesPendingBakeQueue = true;
            }
            if (desc.contains("ConcurrentLinkedQueue")) {
                usesUnboundedClq = true;
            }
            ConstantValueAttribute cv = fm.findAttribute(Attributes.constantValue()).orElse(null);
            if (cv != null && cv.constant().constantValue() instanceof Integer iv) {
                if ("MAX_SLOTS".equals(fn)) maxSlots = iv;
                if ("MAX_BAKES_PER_FRAME".equals(fn)) maxBakes = iv;
            }
        }
        check(Integer.valueOf(4096).equals(maxSlots), "RenderpearlItemIconBaker.MAX_SLOTS == 4096 (got " + maxSlots + ")");
        check(Integer.valueOf(64).equals(maxBakes), "RenderpearlItemIconBaker.MAX_BAKES_PER_FRAME == 64 (got " + maxBakes + ")");
        check(usesPendingBakeQueue && !usesUnboundedClq, "RenderpearlItemIconBaker uses bounded PendingBakeQueue");
    }

    private static void testPendingBakeQueue() throws Exception {
        expectIae(() -> new PendingBakeQueue(0), "PendingBakeQueue(0)");
        expectIae(() -> new PendingBakeQueue(-4), "PendingBakeQueue(-4)");

        PendingBakeQueue q = new PendingBakeQueue(4096);
        check(q.maxSlots() == 4096 && q.isEmpty() && q.size() == 0 && q.poll() == null,
            "fresh PendingBakeQueue is empty");

        // Reject out-of-range slots and zero item keys.
        check(!q.enqueue(-1, 10L), "reject negative slot");
        check(!q.enqueue(4096, 10L), "reject slot == maxSlots");
        check(!q.enqueue(Integer.MAX_VALUE, 10L), "reject slot == MAX_VALUE");
        check(!q.enqueue(0, 0L), "reject zero itemKey");
        check(q.isEmpty() && q.size() == 0, "rejected enqueues leave queue empty");

        // Coalescing replaces stale itemKey in place while preserving FIFO order.
        check(q.enqueue(5, 0xA1L), "enqueue slot 5");
        check(q.enqueue(2, 0xB1L), "enqueue slot 2");
        check(q.enqueue(9, 0xC1L), "enqueue slot 9");
        check(q.enqueue(5, 0xA2L), "coalesce slot 5");
        check(q.enqueue(2, 0xB2L), "coalesce slot 2");
        check(q.size() == 3 && !q.isEmpty(), "coalesced queue keeps 3 distinct slots");

        check(new PendingBakeQueue.BakeReq(5, 0xA2L).equals(q.poll()), "slot 5 stays first with latest key");
        // Re-enqueueing a polled slot appends it to the tail.
        check(q.enqueue(5, 0xA3L), "re-enqueue polled slot 5");
        check(new PendingBakeQueue.BakeReq(2, 0xB2L).equals(q.poll()), "slot 2 second with latest key");
        check(new PendingBakeQueue.BakeReq(9, 0xC1L).equals(q.poll()), "slot 9 third");
        check(new PendingBakeQueue.BakeReq(5, 0xA3L).equals(q.poll()), "re-enqueued slot 5 at tail");
        check(q.isEmpty() && q.poll() == null, "queue drained");

        // Rapid scrolling across 20,000 requests stays strictly bounded at 4,096 and retains latest key per slot.
        long[] expected = new long[4096];
        for (int i = 0; i < 20_000; i++) {
            int slot = i & 4095;
            long key = 0x1_0000L + i;
            expected[slot] = key;
            if (!q.enqueue(slot, key)) {
                throw new AssertionError("scroll enqueue rejected at " + i);
            }
            if (q.size() > 4096) {
                throw new AssertionError("PendingBakeQueue exceeded cap: " + q.size());
            }
        }
        check(q.size() == 4096, "20,000 wrapping enqueues coalesce to exactly 4,096");
        for (int s = 0; s < 4096; s++) {
            PendingBakeQueue.BakeReq req = q.poll();
            if (req == null || req.slot() != s || req.itemKey() != expected[s]) {
                throw new AssertionError("unexpected poll at " + s + ": " + req + " want key=" + expected[s]);
            }
        }
        check(q.isEmpty() && q.size() == 0, "all 4,096 coalesced entries drained in FIFO order");

        // remove() drops a single queued slot without disturbing remaining FIFO entries.
        check(!q.remove(-1) && !q.remove(4096) && !q.remove(3), "remove ignores invalid or absent slot");
        check(q.enqueue(3, 30L) && q.enqueue(4, 40L) && q.enqueue(5, 50L), "enqueue before remove");
        check(q.remove(4) && !q.remove(4) && q.size() == 2, "remove cancels queued slot once");
        check(new PendingBakeQueue.BakeReq(3, 30L).equals(q.poll()), "slot 3 remains first after remove");
        check(new PendingBakeQueue.BakeReq(5, 50L).equals(q.poll()), "slot 5 remains second after remove");
        check(q.isEmpty(), "queue empty after draining remaining slots");

        // clear() resets entries and volatile size.
        check(q.enqueue(1, 7L) && q.enqueue(4095, 8L), "enqueue before clear");
        q.clear();
        check(q.isEmpty() && q.size() == 0 && q.poll() == null, "clear empties queue");

        // Concurrent producer/consumer preserves cap and terminates cleanly with no corrupt entries.
        PendingBakeQueue cq = new PendingBakeQueue(64);
        java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicInteger maxSeen = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger bad = new java.util.concurrent.atomic.AtomicInteger(0);
        Thread producer = new Thread(() -> {
            for (int i = 1; i <= 10_000; i++) {
                cq.enqueue(i & 63, i);
                maxSeen.accumulateAndGet(cq.size(), Math::max);
            }
            done.set(true);
        });
        Thread consumer = new Thread(() -> {
            while (!done.get() || !cq.isEmpty()) {
                PendingBakeQueue.BakeReq r = cq.poll();
                if (r != null && (r.slot() < 0 || r.slot() >= 64 || r.itemKey() == 0L)) {
                    bad.incrementAndGet();
                }
            }
        });
        producer.start();
        consumer.start();
        producer.join(10_000L);
        consumer.join(10_000L);
        check(!producer.isAlive() && !consumer.isAlive(), "concurrent PendingBakeQueue threads finished");
        check(maxSeen.get() <= 64 && bad.get() == 0 && cq.isEmpty(),
            "concurrent PendingBakeQueue stayed bounded (maxSeen=" + maxSeen.get() + ", bad=" + bad.get() + ")");
    }

    private static void testMc264AdapterRegistrationContract(Path adapterClass, ClassModel am) throws Exception {
        // #170: onRegisterEntityRenderers must not use a deduplicated invokedynamic method reference.
        boolean foundOnReg = false;
        boolean sawIndy = false;
        boolean sawFactoryCall = false;
        Set<String> allRefs = new java.util.HashSet<>();
        for (java.lang.classfile.MethodModel mm : am.methods()) {
            boolean isOnReg = "onRegisterEntityRenderers".equals(mm.methodName().stringValue());
            if (isOnReg) {
                foundOnReg = true;
            }
            if (mm.code().isPresent()) {
                for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                    if (isOnReg && ce instanceof java.lang.classfile.instruction.InvokeDynamicInstruction) {
                        sawIndy = true;
                    }
                    if (ce instanceof java.lang.classfile.instruction.InvokeInstruction ii) {
                        String ref = ii.owner().asInternalName() + "." + ii.name().stringValue();
                        allRefs.add(ref);
                        if (isOnReg && "newNoopEntityRendererProvider".equals(ii.name().stringValue())) {
                            sawFactoryCall = true;
                        }
                    } else if (ce instanceof java.lang.classfile.instruction.FieldInstruction fi) {
                        allRefs.add(fi.owner().asInternalName() + "." + fi.name().stringValue());
                    }
                }
            }
        }
        check(foundOnReg && !sawIndy && sawFactoryCall,
            "onRegisterEntityRenderers allocates via newNoopEntityRendererProvider with zero invokedynamic");
        // #161 and #162 wiring checks on compiled Mc264Adapter bytecode.
        check(allRefs.contains("com/marrow/mc264/MarrowBlock.toVoxelShape"), "Mc264Adapter calls MarrowBlock.toVoxelShape");
        check(allRefs.contains("net/minecraft/core/registries/BuiltInRegistries.SOUND_EVENT"),
            "Mc264Adapter accesses BuiltInRegistries.SOUND_EVENT");
        check(allRefs.contains("net/minecraft/sounds/SoundEvent.createVariableRangeEvent"),
            "Mc264Adapter calls SoundEvent.createVariableRangeEvent");
        check(allRefs.contains("net/minecraft/sounds/SoundEvent.createFixedRangeEvent"),
            "Mc264Adapter calls SoundEvent.createFixedRangeEvent");
        check(allRefs.contains("net/minecraft/core/registries/BuiltInRegistries.CREATIVE_MODE_TAB"),
            "Mc264Adapter accesses BuiltInRegistries.CREATIVE_MODE_TAB");
        check(allRefs.contains("net/minecraft/world/item/CreativeModeTab.builder"),
            "Mc264Adapter calls CreativeModeTab.builder");
        check(allRefs.contains("com/marrow/hostcore/McntDefs.CREATIVE_TAB_ORDER"),
            "Mc264Adapter sorts creative tabs with McntDefs.CREATIVE_TAB_ORDER");
        byte[] adapterBytes = Files.readAllBytes(adapterClass);
        Set<String> buildTabInv = methodInvokes(adapterBytes, "onBuildCreativeTabContents",
            "(Lnet/minecraft/world/item/CreativeModeTab;Lnet/minecraft/world/item/CreativeModeTab$ItemDisplayParameters;)V");
        check(buildTabInv.contains("net/minecraft/world/item/ItemStack.copy"),
            "Mc264Adapter.onBuildCreativeTabContents copies ItemStack for search tab");
        check(allRefs.contains("com/marrow/mc264/Mc264Adapter.sortItemsByRegistryId"),
            "Mc264Adapter sorts mod creative-tab items via sortItemsByRegistryId");
        Set<String> sortTabInv = methodInvokes(adapterBytes, "sortItemsByRegistryId",
            "(Ljava/util/Collection;)Ljava/util/List;");
        check(sortTabInv.contains("java/util/ArrayList.sort")
                && sortTabInv.contains("java/util/Comparator.comparing"),
            "Mc264Adapter.sortItemsByRegistryId sorts deterministically with Comparator.comparing");
        Set<String> blockChgInv = methodInvokes(adapterBytes, "onLevelChunkBlockChanged",
            "(Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/core/BlockPos;)V");
        check(blockChgInv.contains("com/marrow/mc264/Mc264Adapter.isVanillaWorldlyContainerHolder"),
            "Mc264Adapter.onLevelChunkBlockChanged gates WorldlyContainerHolder via isVanillaWorldlyContainerHolder");
        Set<String> resolvePortInv = methodInvokes(adapterBytes, "resolveBlockContainerForSync",
            "(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/world/Container;");
        check(resolvePortInv.contains("com/marrow/mc264/Mc264Adapter.isVanillaWorldlyContainerHolder"),
            "Mc264Adapter.resolveBlockContainerForSync gates WorldlyContainerHolder via isVanillaWorldlyContainerHolder");
        Set<String> contChgInv = methodInvokes(adapterBytes, "onContainerBlockEntityChanged",
            Mc264Hooks.DESC_CONTAINER_CHANGED);
        check(contChgInv.contains("com/marrow/mc264/Mc264Adapter.shouldTrackContainerPorts")
                && contChgInv.contains("net/minecraft/world/level/block/entity/BlockEntity.isRemoved")
                && contChgInv.contains("net/minecraft/world/level/block/entity/BlockEntity.getLevel")
                && contChgInv.contains("net/minecraft/world/level/Level.isClientSide")
                && contChgInv.contains("net/minecraft/world/level/block/entity/BlockEntity.getBlockPos")
                && contChgInv.contains("com/marrow/mc264/Mc264Adapter.markContainerPortDirty"),
            "Mc264Adapter.onContainerBlockEntityChanged guards active/removed/level/side/pos and marks port dirty");
        check(contChgInv.stream().noneMatch(inv ->
                inv.endsWith(".setChanged")
                    || inv.endsWith(".blockEntityChanged")
                    || inv.endsWith(".updateNeighbourForOutputSignal")),
            "Mc264Adapter.onContainerBlockEntityChanged never invokes vanilla setChanged/comparator updates");
        Set<String> beLoadedInv = methodInvokes(adapterBytes, "onBlockEntityLoaded",
            "(Lnet/minecraft/world/level/block/entity/BlockEntity;)V");
        check(beLoadedInv.contains("com/marrow/mc264/Mc264Adapter.onContainerBlockEntityChanged"),
            "Mc264Adapter.onBlockEntityLoaded forwards Container block entities to onContainerBlockEntityChanged");
        boolean checksWch = false;
        boolean excludesMarrowBlockRef = false;
        for (java.lang.classfile.MethodModel mm : am.methods()) {
            if (!"isVanillaWorldlyContainerHolder".equals(mm.methodName().stringValue()) || mm.code().isEmpty()) {
                continue;
            }
            for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                if (ce instanceof java.lang.classfile.instruction.TypeCheckInstruction tc
                    && tc.opcode() == java.lang.classfile.Opcode.INSTANCEOF) {
                    String tn = tc.type().asInternalName();
                    if ("net/minecraft/world/WorldlyContainerHolder".equals(tn)) checksWch = true;
                    if ("com/marrow/mc264/MarrowBlockBases$MarrowBlockRef".equals(tn)) excludesMarrowBlockRef = true;
                }
            }
        }
        check(checksWch && excludesMarrowBlockRef,
            "Mc264Adapter.isVanillaWorldlyContainerHolder checks WorldlyContainerHolder and excludes MarrowBlockRef");
        Set<String> srvCmdInv = methodInvokes(adapterBytes, "onServerCommand", "(II[BII)Z");
        check(srvCmdInv.contains("net/minecraft/server/MinecraftServer.isDedicatedServer")
                && srvCmdInv.contains("net/minecraft/server/MinecraftServer.saveEverything"),
            "Mc264Adapter.onServerCommand runs saveEverything directly for save-all on IntegratedServer");

        // #265: non-ENT_SAVEABLE seated entities stay noSave() and fail loudly on mount rejection.
        check(allRefs.contains("net/minecraft/world/entity/EntityType$Builder.noSave"),
            "Mc264Adapter keeps EntityType.Builder.noSave() for non-ENT_SAVEABLE entities");
        check(allRefs.contains("com/marrow/mc264/MarrowEntity.isSaveable"),
            "Mc264Adapter checks MarrowEntity.isSaveable");
        check(allRefs.contains("com/marrow/mc264/MarrowEntity.describeMountFailure"),
            "Mc264Adapter logs MarrowEntity.describeMountFailure on rejected mount");
        check(allRefs.contains("net/minecraft/world/entity/Entity.saveAsPassenger"),
            "Mc264Adapter preserves saveable passengers via Entity.saveAsPassenger");
        boolean sawMountFailDiag = false;
        boolean onPlayerLeaveStopsRiding = false;
        boolean onServerCmdSetsNeedsSync = false;
        boolean onServerCmdSetsSyncVelocity = false;
        for (java.lang.classfile.MethodModel mm : am.methods()) {
            if (mm.code().isEmpty()) {
                continue;
            }
            String mn = mm.methodName().stringValue();
            boolean isLeave = "onPlayerLeave".equals(mn);
            boolean isSrvCmd = "onServerCommand".equals(mn);
            for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                if (ce instanceof java.lang.classfile.instruction.ConstantInstruction ci
                    && "ENTITY_MOUNT_FAIL".equals(ci.constantValue())) {
                    sawMountFailDiag = true;
                }
                if (isLeave && ce instanceof java.lang.classfile.instruction.InvokeInstruction ii
                    && "stopRiding".equals(ii.name().stringValue())) {
                    onPlayerLeaveStopsRiding = true;
                }
                if (isSrvCmd && ce instanceof java.lang.classfile.instruction.FieldInstruction fi
                    && fi.opcode() == java.lang.classfile.Opcode.PUTFIELD
                    && "net/minecraft/world/entity/Entity".equals(fi.owner().asInternalName())) {
                    if ("needsSync".equals(fi.name().stringValue())) {
                        onServerCmdSetsNeedsSync = true;
                    } else if ("syncVelocity".equals(fi.name().stringValue())) {
                        onServerCmdSetsSyncVelocity = true;
                    }
                }
            }
        }
        check(sawMountFailDiag, "Mc264Adapter emits ENTITY_MOUNT_FAIL diagnostic");
        check(onPlayerLeaveStopsRiding, "Mc264Adapter.onPlayerLeave dismounts non-saveable MarrowEntity riders");
        check(onServerCmdSetsNeedsSync && onServerCmdSetsSyncVelocity,
            "Mc264Adapter.onServerCommand marks Entity.needsSync and Entity.syncVelocity for SYNC_ENTITY_VELOCITY");

        Path entityClass = adapterClass.resolveSibling("MarrowEntity.class");
        if (Files.isRegularFile(entityClass)) {
            byte[] meBytes = Files.readAllBytes(entityClass);
            ClassModel em = ClassFile.of().parse(meBytes);
            Set<String> names = new java.util.HashSet<>();
            for (java.lang.classfile.MethodModel mm : em.methods()) {
                names.add(mm.methodName().stringValue());
            }
            check(names.contains("isSaveable") && names.contains("save")
                    && names.contains("saveAsPassenger") && names.contains("hasExactlyOnePlayerPassenger")
                    && names.contains("describeMountFailure"),
                "MarrowEntity defines isSaveable, save, saveAsPassenger, hasExactlyOnePlayerPassenger, describeMountFailure");
            check(!names.contains("shouldBeSaved"),
                "MarrowEntity inherits Entity.shouldBeSaved so chunk unload still evicts non-saveable entities");
            testNonSaveableMarrowEntityBehavior(meBytes, am);
        }

        // Survival block-break, interaction, placement, DFU, and section-dirty wiring checks.
        check(allRefs.contains("com/marrow/hostcore/HostCoreRuntime.setHeldItemHashResolver"),
            "Mc264Adapter installs heldItemHashResolver");
        check(allRefs.contains("com/marrow/hostcore/HostCoreRuntime.enterPlayerDestroyScope")
                && allRefs.contains("com/marrow/hostcore/HostCoreRuntime.exitPlayerDestroyScope")
                && allRefs.contains("com/marrow/hostcore/HostCoreRuntime.consumeLastBlockBreakSuppressVanillaDrops"),
            "Mc264Adapter brackets destroyBlock with player destroy drop-suppression scope");
        check(allRefs.contains("net/minecraft/network/protocol/game/ClientboundBlockUpdatePacket.<init>"),
            "Mc264Adapter resends ClientboundBlockUpdatePacket on cancelled block break");
        check(allRefs.contains("net/minecraft/world/level/material/PushReaction.IMMOVEABLE"),
            "Mc264Adapter sets PushReaction.IMMOVEABLE on non-BLK_TICKLESS MarrowBlocks");
        check(allRefs.contains("net/minecraft/world/level/block/state/BlockBehaviour$Properties.replaceable"),
            "Mc264Adapter honors BLK_REPLACEABLE");
        check(allRefs.contains("net/minecraft/world/level/block/state/BlockBehaviour$Properties.noCollision"),
            "Mc264Adapter honors BLK_NO_COLLISION");
        check(allRefs.contains("com/marrow/mc264/MarrowBlock.ACTIVE"),
            "Mc264Adapter honors STATE_ACTIVE in lightLevel");
        check(allRefs.contains("net/minecraft/SharedConstants.CHECK_DATA_FIXER_SCHEMA"),
            "Mc264Adapter suppresses CHECK_DATA_FIXER_SCHEMA around EntityType.Builder.build");
        check(allRefs.contains("net/minecraft/client/multiplayer/ClientLevel.setSectionRangeDirty"),
            "Mc264Adapter wires CMD_MARK_SECTION_DIRTY and CMD_DIRTY_CHUNK to ClientLevel.setSectionRangeDirty");
        check(allRefs.contains("net/minecraft/world/entity/player/Inventory.placeItemBackInInventory"),
            "Mc264Adapter returns carried inventoryMenu stack on leave/death");

        // A new world can be drawn before its first client tick, so the frame must publish the local player first.
        int idxFramePlayer = -1;
        int idxFrameHooks = -1;
        for (java.lang.classfile.MethodModel mm : am.methods()) {
            if (!"onFrameBegin".equals(mm.methodName().stringValue()) || mm.code().isEmpty()) {
                continue;
            }
            int pos = 0;
            for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                if (ce instanceof java.lang.classfile.instruction.InvokeInstruction ii) {
                    String n = ii.name().stringValue();
                    if ("syncLocalPlayerId".equals(n) && idxFramePlayer < 0) idxFramePlayer = pos;
                    if ("onFrameBegin".equals(n) && idxFrameHooks < 0) idxFrameHooks = pos;
                    pos++;
                }
            }
        }
        check(idxFramePlayer >= 0 && idxFrameHooks > idxFramePlayer,
            "Mc264Adapter.onFrameBegin publishes the local player before frame hooks run");

        // Verify onPlayerLeave dispatches HOOK_PLAYER_LEAVE and drains server commands BEFORE removePlayer.
        int idxDispatchLeave = -1;
        int idxDrainLeave = -1;
        int idxReturnCarried = -1;
        int idxRemovePlayer = -1;
        for (java.lang.classfile.MethodModel mm : am.methods()) {
            if (!"onPlayerLeave".equals(mm.methodName().stringValue()) || mm.code().isEmpty()) {
                continue;
            }
            int pos = 0;
            for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                if (ce instanceof java.lang.classfile.instruction.InvokeInstruction ii) {
                    String n = ii.name().stringValue();
                    if ("dispatchIfActive".equals(n) && idxDispatchLeave < 0) idxDispatchLeave = pos;
                    if ("drainServerCommandsForActor".equals(n) && idxDrainLeave < 0) idxDrainLeave = pos;
                    if ("returnCarriedInventoryMenuItem".equals(n) && idxReturnCarried < 0) idxReturnCarried = pos;
                    if ("removePlayer".equals(n) && "com/marrow/hostcore/PlayerInvSync".equals(ii.owner().asInternalName())) {
                        idxRemovePlayer = pos;
                    }
                    pos++;
                }
            }
        }
        check(idxDispatchLeave >= 0 && idxDrainLeave > idxDispatchLeave
                && idxReturnCarried > idxDrainLeave && idxRemovePlayer > idxReturnCarried,
            "Mc264Adapter.onPlayerLeave runs dispatchIfActive -> drainServerCommandsForActor -> returnCarried -> removePlayer");

        // Verify #283 chunk-gen flush runs in onBeforeServerStop (pre-save) while drop warnings/reset run in onServerStop,
        // onBeforeDestroyBlock discards the shared suppress latch (no nested-break poisoning), and onServerPlayerDie syncs.
        Set<String> beforeStopInv = new java.util.HashSet<>();
        Set<String> stopInv = new java.util.HashSet<>();
        Set<String> stopConsts = new java.util.HashSet<>();
        Set<String> dieInv = new java.util.HashSet<>();
        int consumeLatchCalls = 0;
        int consumeLatchPopped = 0;
        for (java.lang.classfile.MethodModel mm : am.methods()) {
            if (mm.code().isEmpty()) continue;
            String mn = mm.methodName().stringValue();
            boolean prevWasConsume = false;
            for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                if ("onBeforeDestroyBlock".equals(mn)) {
                    if (prevWasConsume && ce instanceof java.lang.classfile.Instruction ins) {
                        if (ins.opcode() == java.lang.classfile.Opcode.POP) {
                            consumeLatchPopped++;
                        }
                        prevWasConsume = false;
                    }
                    if (ce instanceof java.lang.classfile.instruction.InvokeInstruction ii
                        && "consumeLastBlockBreakSuppressVanillaDrops".equals(ii.name().stringValue())) {
                        consumeLatchCalls++;
                        prevWasConsume = true;
                    }
                }
                if (ce instanceof java.lang.classfile.instruction.InvokeInstruction ii) {
                    if ("onBeforeServerStop".equals(mn)) beforeStopInv.add(ii.name().stringValue());
                    if ("onServerStop".equals(mn)) stopInv.add(ii.name().stringValue());
                    if ("onServerPlayerDie".equals(mn)) dieInv.add(ii.name().stringValue());
                } else if ("onServerStop".equals(mn)
                    && ce instanceof java.lang.classfile.instruction.ConstantInstruction ci
                    && ci.constantValue() instanceof String s) {
                    stopConsts.add(s);
                }
            }
        }
        check(beforeStopInv.contains("flushPendingChunkGen") && beforeStopInv.contains("drainDeferredChunkGenWrites"),
            "Mc264Adapter.onBeforeServerStop flushes deferred chunk-gen before saveAllChunks");
        check(!stopInv.contains("flushPendingChunkGen") && !stopInv.contains("drainDeferredChunkGenWrites")
                && stopInv.contains("resetChunkGenState")
                && stopConsts.contains("CHUNK_GEN_DROPPED") && stopConsts.contains("CHUNK_GEN_WRITES_DROPPED"),
            "Mc264Adapter.onServerStop warns and resets chunk-gen state at exit");
        check(consumeLatchCalls == 2 && consumeLatchPopped == 2,
            "Mc264Adapter.onBeforeDestroyBlock only clears shared suppress latch without ORing it into suppress");
        check(dieInv.contains("broadcastChanges") && dieInv.contains("forceRepublishServerPlayerInventory"),
            "Mc264Adapter.onServerPlayerDie broadcasts and republishes inventory when returning carried item");

        Path blockClass = adapterClass.resolveSibling("MarrowBlock.class");
        if (Files.isRegularFile(blockClass)) {
            ClassModel bm = ClassFile.of().parse(Files.readAllBytes(blockClass));
            Set<String> names = new java.util.HashSet<>();
            Set<String> blockRefs = new java.util.HashSet<>();
            boolean stateKeyReadsWaterlogged = false;
            for (java.lang.classfile.MethodModel mm : bm.methods()) {
                String mn = mm.methodName().stringValue();
                names.add(mn);
                if (mm.code().isPresent()) {
                    for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                        if (ce instanceof java.lang.classfile.instruction.InvokeInstruction ii) {
                            blockRefs.add(ii.owner().asInternalName() + "." + ii.name().stringValue());
                        } else if (ce instanceof java.lang.classfile.instruction.FieldInstruction fi) {
                            String ref = fi.owner().asInternalName() + "." + fi.name().stringValue();
                            blockRefs.add(ref);
                            if ("stateKeyFor".equals(mn) && ref.endsWith(".WATERLOGGED")) {
                                stateKeyReadsWaterlogged = true;
                            }
                        }
                    }
                }
            }
            check(names.contains("getShape") && names.contains("getCollisionShape") && names.contains("getOcclusionShape"),
                "MarrowBlock overrides getShape, getCollisionShape, and getOcclusionShape");
            check(names.contains("playerDestroy") && names.contains("rotate") && names.contains("mirror"),
                "MarrowBlock overrides playerDestroy, rotate, and mirror");
            check(blockRefs.contains("com/marrow/hostcore/HostCoreRuntime.shouldSuppressPlayerDestroyDrops")
                    && blockRefs.contains("net/minecraft/stats/Stats.BLOCK_MINED")
                    && blockRefs.contains("net/minecraft/server/level/ServerPlayer.causeFoodExhaustion"),
                "MarrowBlock.playerDestroy suppresses drops while keeping stats and exhaustion");
            check(!stateKeyReadsWaterlogged,
                "MarrowBlock.stateKeyFor excludes STATE_WATERLOGGED to avoid MSH2 connection-arm collisions");
        }

        Path blockItemClass = adapterClass.resolveSibling("MarrowBlockItem.class");
        if (Files.isRegularFile(blockItemClass)) {
            ClassModel bim = ClassFile.of().parse(Files.readAllBytes(blockItemClass));
            Set<String> names = new java.util.HashSet<>();
            for (java.lang.classfile.MethodModel mm : bim.methods()) {
                names.add(mm.methodName().stringValue());
            }
            check(names.contains("place") && names.contains("consumePendingClickedFace"),
                "MarrowBlockItem captures clicked face in place()");
        }

        Path itemClass = adapterClass.resolveSibling("MarrowItem.class");
        if (Files.isRegularFile(itemClass)) {
            ClassModel im = ClassFile.of().parse(Files.readAllBytes(itemClass));
            Set<String> itemRefs = new java.util.HashSet<>();
            for (java.lang.classfile.MethodModel mm : im.methods()) {
                mm.code().ifPresent(code -> {
                    for (java.lang.classfile.CodeElement ce : code) {
                        if (ce instanceof java.lang.classfile.instruction.InvokeInstruction ii) {
                            itemRefs.add(ii.name().stringValue());
                        }
                    }
                });
            }
            check(itemRefs.contains("recordHandledItemUseOn") && itemRefs.contains("consumeHandledItemUseOn"),
                "MarrowItem latches handled useOn and suppresses duplicate use()");
        }

        // Verify newNoopEntityRendererProvider executes a fresh `new MarrowNoopRendererProvider()`
        // (no cached singleton field and no invokedynamic).
        boolean factoryAllocatesFresh = false;
        boolean factoryReadsStaticOrIndy = false;
        for (java.lang.classfile.MethodModel mm : am.methods()) {
            if ("newNoopEntityRendererProvider".equals(mm.methodName().stringValue()) && mm.code().isPresent()) {
                for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                    if (ce instanceof java.lang.classfile.instruction.NewObjectInstruction noi
                        && "com/marrow/mc264/Mc264Adapter$MarrowNoopRendererProvider"
                            .equals(noi.className().asInternalName())) {
                        factoryAllocatesFresh = true;
                    } else if (ce instanceof java.lang.classfile.instruction.FieldInstruction
                        || ce instanceof java.lang.classfile.instruction.InvokeDynamicInstruction) {
                        factoryReadsStaticOrIndy = true;
                    }
                }
            }
        }
        check(factoryAllocatesFresh && !factoryReadsStaticOrIndy,
            "newNoopEntityRendererProvider allocates a fresh MarrowNoopRendererProvider with no static cache");

        // #170 runtime identity check: instantiate the real provider class twice against 26.4.1's
        // EntityRendererProvider interface without triggering unrelated Mc264Adapter.<clinit> deps.
        String cp = System.getenv("MARROW_MC264_CP");
        if (cp != null && !cp.isBlank()) {
            List<java.net.URL> urls = new ArrayList<>();
            Path agentJar = Path.of("host", "build", "marrow-agent-core.jar");
            if (Files.isRegularFile(agentJar)) {
                urls.add(agentJar.toUri().toURL());
            }
            for (String part : cp.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
                if (!part.isBlank()) {
                    Path p = Path.of(part.trim());
                    if (Files.exists(p)) {
                        urls.add(p.toUri().toURL());
                    }
                }
            }
            try (java.net.URLClassLoader cl = new java.net.URLClassLoader(
                urls.toArray(java.net.URL[]::new), ClassLoader.getPlatformClassLoader())) {
                Class<?> iface = Class.forName(
                    "net.minecraft.client.renderer.entity.EntityRendererProvider", true, cl);
                Class<?> provCls = Class.forName(
                    "com.marrow.mc264.Mc264Adapter$MarrowNoopRendererProvider", true, cl);
                java.lang.reflect.Constructor<?> ctor = provCls.getDeclaredConstructor();
                ctor.setAccessible(true);
                Object p1 = ctor.newInstance();
                Object p2 = ctor.newInstance();
                check(iface.isInstance(p1) && iface.isInstance(p2) && p1 != p2,
                    "MarrowNoopRendererProvider produces distinct EntityRendererProvider instances (p1 != p2)");
            }
        }
    }

    private static final class ByteMapClassLoader extends ClassLoader {
        private final Map<String, byte[]> classes;

        ByteMapClassLoader(Map<String, byte[]> classes, ClassLoader parent) {
            super(parent);
            this.classes = classes;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) {
                    byte[] raw = classes.get(name);
                    if (raw != null) {
                        loaded = defineClass(name, raw, 0, raw.length);
                    } else {
                        loaded = super.loadClass(name, false);
                    }
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }
    }

    private static Map<String, byte[]> buildNonSaveableMountStubs() {
        int pub = ClassFile.ACC_PUBLIC;
        int pubStatic = ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC;
        int iface = ClassFile.ACC_PUBLIC | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT;
        ClassDesc cdEntityType = ClassDesc.ofInternalName(Mc264Hooks.CLS_ENTITY_TYPE);
        ClassDesc cdEntity = ClassDesc.ofInternalName(Mc264Hooks.CLS_ENTITY);
        ClassDesc cdPathfinder = ClassDesc.ofInternalName("net/minecraft/world/entity/PathfinderMob");
        ClassDesc cdPlayer = ClassDesc.ofInternalName(Mc264Hooks.CLS_PLAYER);
        ClassDesc cdServerPlayer = ClassDesc.ofInternalName(Mc264Hooks.CLS_SERVER_PLAYER);
        ClassDesc cdLevel = ClassDesc.ofInternalName("net/minecraft/world/level/Level");
        ClassDesc cdValueOut = ClassDesc.ofInternalName("net/minecraft/world/level/storage/ValueOutput");
        ClassDesc cdTagValueOut = ClassDesc.ofInternalName("net/minecraft/world/level/storage/TagValueOutput");
        ClassDesc cdProblem = ClassDesc.ofInternalName("net/minecraft/util/ProblemReporter");
        ClassDesc cdHolderProv = ClassDesc.ofInternalName("net/minecraft/core/HolderGetter$Provider");
        ClassDesc cdRegAccess = ClassDesc.ofInternalName("net/minecraft/core/RegistryAccess");
        ClassDesc cdTag = ClassDesc.ofInternalName("net/minecraft/nbt/Tag");
        ClassDesc cdCompound = ClassDesc.ofInternalName("net/minecraft/nbt/CompoundTag");
        ClassDesc cdListTag = ClassDesc.ofInternalName("net/minecraft/nbt/ListTag");
        ClassDesc cdChunkEntities = ClassDesc.ofInternalName("net/minecraft/world/level/entity/ChunkEntities");
        ClassDesc cdEntityStorage = ClassDesc.ofInternalName(Mc264Hooks.CLS_ENTITY_STORAGE);
        ClassDesc cdIntResult = ClassDesc.ofInternalName("net/minecraft/world/InteractionResult");
        ClassDesc cdIntSuccess = ClassDesc.ofInternalName("net/minecraft/world/InteractionResult$Success");
        ClassDesc cdList = ClassDesc.of("java.util.List");
        ClassDesc cdArrayList = ClassDesc.of("java.util.ArrayList");
        ClassDesc cdHashMap = ClassDesc.of("java.util.HashMap");
        ClassDesc cdStream = ClassDesc.of("java.util.stream.Stream");
        ClassDesc cdUuid = ClassDesc.of("java.util.UUID");

        ClassFile cf = ClassFile.of();
        Map<String, byte[]> map = new HashMap<>();

        map.put("net.minecraft.world.level.Level", cf.build(cdLevel, cb -> {
            cb.withFlags(pub);
            cb.withField("clientSide", ConstantDescs.CD_boolean, pub);
            cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("(Z)V"), pub, c -> {
                c.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", MethodTypeDesc.ofDescriptor("()V"));
                c.aload(0).iload(1).putfield(cdLevel, "clientSide", ConstantDescs.CD_boolean);
                c.return_();
            });
            cb.withMethodBody("isClientSide", MethodTypeDesc.ofDescriptor("()Z"), pub, c ->
                c.aload(0).getfield(cdLevel, "clientSide", ConstantDescs.CD_boolean).ireturn());
        }));

        map.put("net.minecraft.world.entity.EntityType", cf.build(cdEntityType, cb -> {
            cb.withFlags(pub);
            cb.withField("serialize", ConstantDescs.CD_boolean, pub);
            cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("(Z)V"), pub, c -> {
                c.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", MethodTypeDesc.ofDescriptor("()V"));
                c.aload(0).iload(1).putfield(cdEntityType, "serialize", ConstantDescs.CD_boolean);
                c.return_();
            });
            cb.withMethodBody("canSerialize", MethodTypeDesc.ofDescriptor("()Z"), pub, c ->
                c.aload(0).getfield(cdEntityType, "serialize", ConstantDescs.CD_boolean).ireturn());
        }));

        map.put("net.minecraft.core.HolderGetter$Provider", cf.build(cdHolderProv, cb -> cb.withFlags(iface)));
        map.put("net.minecraft.core.RegistryAccess", cf.build(cdRegAccess, cb -> {
            cb.withFlags(iface);
            cb.withInterfaceSymbols(cdHolderProv);
        }));
        map.put("net.minecraft.util.ProblemReporter", cf.build(cdProblem, cb -> {
            cb.withFlags(iface);
            cb.withField("DISCARDING", cdProblem, pubStatic | ClassFile.ACC_FINAL);
        }));
        map.put("net.minecraft.world.InteractionResult", cf.build(cdIntResult, cb -> {
            cb.withFlags(iface);
            cb.withField("SUCCESS", cdIntSuccess, pubStatic | ClassFile.ACC_FINAL);
        }));
        map.put("net.minecraft.world.InteractionResult$Success", cf.build(cdIntSuccess, cb -> {
            cb.withFlags(pub);
            cb.withInterfaceSymbols(cdIntResult);
        }));
        for (String emptyCls : List.of(
            "net/minecraft/world/entity/EntityDimensions",
            "net/minecraft/world/phys/Vec3",
            "net/minecraft/world/InteractionHand"
        )) {
            map.put(emptyCls.replace('/', '.'), cf.build(ClassDesc.ofInternalName(emptyCls), cb -> cb.withFlags(pub)));
        }
        map.put("net.minecraft.world.level.storage.ValueInput", cf.build(
            ClassDesc.ofInternalName("net/minecraft/world/level/storage/ValueInput"), cb -> cb.withFlags(iface)));
        map.put("net.minecraft.nbt.Tag", cf.build(cdTag, cb -> cb.withFlags(iface)));
        map.put("net.minecraft.nbt.CompoundTag", cf.build(cdCompound, cb -> {
            cb.withFlags(pub);
            cb.withInterfaceSymbols(cdTag);
            cb.withField("id", ConstantDescs.CD_String, pub);
            cb.withField("entries", cdHashMap, pub);
            cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), pub, c -> {
                c.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", MethodTypeDesc.ofDescriptor("()V"));
                c.aload(0).new_(cdHashMap).dup()
                    .invokespecial(cdHashMap, "<init>", MethodTypeDesc.ofDescriptor("()V"))
                    .putfield(cdCompound, "entries", cdHashMap);
                c.return_();
            });
            cb.withMethodBody("put", MethodTypeDesc.of(cdTag, ConstantDescs.CD_String, cdTag), pub, c ->
                c.aload(0).getfield(cdCompound, "entries", cdHashMap)
                    .aload(1).aload(2)
                    .invokevirtual(cdHashMap, "put",
                        MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_Object, ConstantDescs.CD_Object))
                    .checkcast(cdTag).areturn());
        }));
        map.put("net.minecraft.nbt.ListTag", cf.build(cdListTag, cb -> {
            cb.withFlags(pub);
            cb.withSuperclass(cdArrayList);
            cb.withInterfaceSymbols(cdTag);
            cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), pub, c ->
                c.aload(0).invokespecial(cdArrayList, "<init>", MethodTypeDesc.ofDescriptor("()V")).return_());
        }));
        map.put("net.minecraft.world.level.storage.ValueOutput", cf.build(cdValueOut, cb -> cb.withFlags(iface)));
        map.put("net.minecraft.world.level.storage.TagValueOutput", cf.build(cdTagValueOut, cb -> {
            cb.withFlags(pub);
            cb.withInterfaceSymbols(cdValueOut);
            cb.withField("tag", cdCompound, pub);
            cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), pub, c -> {
                c.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", MethodTypeDesc.ofDescriptor("()V"));
                c.aload(0).new_(cdCompound).dup()
                    .invokespecial(cdCompound, "<init>", MethodTypeDesc.ofDescriptor("()V"))
                    .putfield(cdTagValueOut, "tag", cdCompound);
                c.return_();
            });
            cb.withMethodBody("createWithContext",
                MethodTypeDesc.of(cdTagValueOut, cdProblem, cdHolderProv), pubStatic, c ->
                    c.new_(cdTagValueOut).dup()
                        .invokespecial(cdTagValueOut, "<init>", MethodTypeDesc.ofDescriptor("()V"))
                        .areturn());
            cb.withMethodBody("buildResult", MethodTypeDesc.of(cdCompound), pub, c ->
                c.aload(0).getfield(cdTagValueOut, "tag", cdCompound).areturn());
        }));
        map.put("net.minecraft.world.level.entity.ChunkEntities", cf.build(cdChunkEntities, cb -> {
            cb.withFlags(pub);
            cb.withField("entities", cdList, pub);
            cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void, cdList), pub, c -> {
                c.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", MethodTypeDesc.ofDescriptor("()V"));
                c.aload(0).aload(1).putfield(cdChunkEntities, "entities", cdList);
                c.return_();
            });
            cb.withMethodBody("getEntities", MethodTypeDesc.of(cdStream), pub, c ->
                c.aload(0).getfield(cdChunkEntities, "entities", cdList)
                    .invokeinterface(cdList, "stream", MethodTypeDesc.of(cdStream)).areturn());
        }));

        // Synthetic Entity matching the 26.4.1 startRiding / save / shouldBeSaved / passenger contract.
        map.put("net.minecraft.world.entity.Entity", cf.build(cdEntity, cb -> {
            cb.withFlags(pub);
            cb.withField("nextId", ConstantDescs.CD_int, pubStatic);
            cb.withField("id", ConstantDescs.CD_int, pub);
            cb.withField("label", ConstantDescs.CD_String, pub);
            cb.withField("type", cdEntityType, pub);
            cb.withField("level", cdLevel, pub);
            cb.withField("vehicle", cdEntity, pub);
            cb.withField("passengers", cdArrayList, pub);
            cb.withField("removed", ConstantDescs.CD_boolean, pub);
            cb.withField("sneaking", ConstantDescs.CD_boolean, pub);
            cb.withField("saveCalls", ConstantDescs.CD_int, pub);
            cb.withField("stopRidingCalls", ConstantDescs.CD_int, pub);
            cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void, cdEntityType, cdLevel), pub, c -> {
                c.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", MethodTypeDesc.ofDescriptor("()V"));
                c.getstatic(cdEntity, "nextId", ConstantDescs.CD_int).iconst_1().iadd().dup()
                    .putstatic(cdEntity, "nextId", ConstantDescs.CD_int).istore(3);
                c.aload(0).iload(3).putfield(cdEntity, "id", ConstantDescs.CD_int);
                c.aload(0).aload(1).putfield(cdEntity, "type", cdEntityType);
                c.aload(0).aload(2).putfield(cdEntity, "level", cdLevel);
                c.aload(0).new_(cdArrayList).dup()
                    .invokespecial(cdArrayList, "<init>", MethodTypeDesc.ofDescriptor("()V"))
                    .putfield(cdEntity, "passengers", cdArrayList);
                c.return_();
            });
            cb.withMethodBody("getId", MethodTypeDesc.ofDescriptor("()I"), pub, c ->
                c.aload(0).getfield(cdEntity, "id", ConstantDescs.CD_int).ireturn());
            cb.withMethodBody("getUUID", MethodTypeDesc.of(cdUuid), pub, c -> c.aconst_null().areturn());
            cb.withMethodBody("getVehicle", MethodTypeDesc.of(cdEntity), pub, c ->
                c.aload(0).getfield(cdEntity, "vehicle", cdEntity).areturn());
            cb.withMethodBody("getPassengers", MethodTypeDesc.of(cdList), pub, c ->
                c.aload(0).getfield(cdEntity, "passengers", cdArrayList).areturn());
            cb.withMethodBody("isVehicle", MethodTypeDesc.ofDescriptor("()Z"), pub, c -> {
                var nonEmpty = c.newLabel();
                c.aload(0).getfield(cdEntity, "passengers", cdArrayList)
                    .invokevirtual(cdArrayList, "isEmpty", MethodTypeDesc.ofDescriptor("()Z"))
                    .ifeq(nonEmpty).iconst_0().ireturn().labelBinding(nonEmpty).iconst_1().ireturn();
            });
            cb.withMethodBody("isPassenger", MethodTypeDesc.ofDescriptor("()Z"), pub, c -> {
                var yes = c.newLabel();
                c.aload(0).getfield(cdEntity, "vehicle", cdEntity)
                    .ifnonnull(yes).iconst_0().ireturn().labelBinding(yes).iconst_1().ireturn();
            });
            cb.withMethodBody("isRemoved", MethodTypeDesc.ofDescriptor("()Z"), pub, c ->
                c.aload(0).getfield(cdEntity, "removed", ConstantDescs.CD_boolean).ireturn());
            cb.withMethodBody("isShiftKeyDown", MethodTypeDesc.ofDescriptor("()Z"), pub, c ->
                c.aload(0).getfield(cdEntity, "sneaking", ConstantDescs.CD_boolean).ireturn());
            cb.withMethodBody("level", MethodTypeDesc.of(cdLevel), pub, c ->
                c.aload(0).getfield(cdEntity, "level", cdLevel).areturn());
            cb.withMethodBody("registryAccess", MethodTypeDesc.of(cdRegAccess), pub, c -> c.aconst_null().areturn());
            cb.withMethodBody("positionRider", MethodTypeDesc.of(ConstantDescs.CD_void, cdEntity), pub, c -> c.return_());
            cb.withMethodBody("canAddPassenger", MethodTypeDesc.of(ConstantDescs.CD_boolean, cdEntity),
                ClassFile.ACC_PROTECTED, c -> c.iconst_1().ireturn());
            cb.withMethodBody("addPassenger", MethodTypeDesc.of(ConstantDescs.CD_void, cdEntity),
                ClassFile.ACC_PROTECTED, c ->
                    c.aload(0).getfield(cdEntity, "passengers", cdArrayList).aload(1)
                        .invokevirtual(cdArrayList, "add", MethodTypeDesc.ofDescriptor("(Ljava/lang/Object;)Z"))
                        .pop().return_());
            cb.withMethodBody("removePassenger", MethodTypeDesc.of(ConstantDescs.CD_void, cdEntity),
                ClassFile.ACC_PROTECTED, c ->
                    c.aload(0).getfield(cdEntity, "passengers", cdArrayList).aload(1)
                        .invokevirtual(cdArrayList, "remove", MethodTypeDesc.ofDescriptor("(Ljava/lang/Object;)Z"))
                        .pop().return_());
            cb.withMethodBody("stopRiding", MethodTypeDesc.ofDescriptor("()V"), pub, c -> {
                var done = c.newLabel();
                c.aload(0).dup().getfield(cdEntity, "stopRidingCalls", ConstantDescs.CD_int)
                    .iconst_1().iadd().putfield(cdEntity, "stopRidingCalls", ConstantDescs.CD_int);
                c.aload(0).getfield(cdEntity, "vehicle", cdEntity).astore(1);
                c.aload(1).ifnull(done);
                c.aload(0).aconst_null().putfield(cdEntity, "vehicle", cdEntity);
                c.aload(1).aload(0).invokevirtual(cdEntity, "removePassenger",
                    MethodTypeDesc.of(ConstantDescs.CD_void, cdEntity));
                c.labelBinding(done).return_();
            });
            cb.withMethodBody("startRiding",
                MethodTypeDesc.of(ConstantDescs.CD_boolean, cdEntity, ConstantDescs.CD_boolean, ConstantDescs.CD_boolean),
                pub, c -> {
                    var okSer = c.newLabel();
                    var okGate = c.newLabel();
                    var fail = c.newLabel();
                    var notRiding = c.newLabel();
                    // Mirrors 26.4.1: if (!this.level().isClientSide() && !vehicle.type.canSerialize()) return false;
                    c.aload(0).invokevirtual(cdEntity, "level", MethodTypeDesc.of(cdLevel))
                        .invokevirtual(cdLevel, "isClientSide", MethodTypeDesc.ofDescriptor("()Z"))
                        .ifne(okSer);
                    c.aload(1).getfield(cdEntity, "type", cdEntityType)
                        .invokevirtual(cdEntityType, "canSerialize", MethodTypeDesc.ofDescriptor("()Z"))
                        .ifne(okSer);
                    c.iconst_0().ireturn();
                    c.labelBinding(okSer);
                    c.iload(2).ifne(okGate);
                    c.aload(0).invokevirtual(cdEntity, "isShiftKeyDown", MethodTypeDesc.ofDescriptor("()Z"))
                        .ifne(fail);
                    c.aload(1).aload(0).invokevirtual(cdEntity, "canAddPassenger",
                        MethodTypeDesc.of(ConstantDescs.CD_boolean, cdEntity)).ifne(okGate);
                    c.labelBinding(fail).iconst_0().ireturn();
                    c.labelBinding(okGate);
                    c.aload(0).invokevirtual(cdEntity, "isPassenger", MethodTypeDesc.ofDescriptor("()Z"))
                        .ifeq(notRiding);
                    c.aload(0).invokevirtual(cdEntity, "stopRiding", MethodTypeDesc.ofDescriptor("()V"));
                    c.labelBinding(notRiding);
                    c.aload(0).aload(1).putfield(cdEntity, "vehicle", cdEntity);
                    c.aload(1).aload(0).invokevirtual(cdEntity, "addPassenger",
                        MethodTypeDesc.of(ConstantDescs.CD_void, cdEntity));
                    c.iconst_1().ireturn();
                });
            cb.withMethodBody("saveAsPassenger", MethodTypeDesc.of(ConstantDescs.CD_boolean, cdValueOut), pub, c -> {
                var no = c.newLabel();
                var skipTag = c.newLabel();
                c.aload(0).dup().getfield(cdEntity, "saveCalls", ConstantDescs.CD_int)
                    .iconst_1().iadd().putfield(cdEntity, "saveCalls", ConstantDescs.CD_int);
                c.aload(0).getfield(cdEntity, "removed", ConstantDescs.CD_boolean).ifne(no);
                c.aload(0).getfield(cdEntity, "type", cdEntityType)
                    .invokevirtual(cdEntityType, "canSerialize", MethodTypeDesc.ofDescriptor("()Z")).ifeq(no);
                c.aload(1).instanceOf(cdTagValueOut).ifeq(skipTag);
                c.aload(1).checkcast(cdTagValueOut).getfield(cdTagValueOut, "tag", cdCompound)
                    .aload(0).getfield(cdEntity, "label", ConstantDescs.CD_String)
                    .putfield(cdCompound, "id", ConstantDescs.CD_String);
                c.labelBinding(skipTag).iconst_1().ireturn();
                c.labelBinding(no).iconst_0().ireturn();
            });
            cb.withMethodBody("save", MethodTypeDesc.of(ConstantDescs.CD_boolean, cdValueOut), pub, c -> {
                var notPass = c.newLabel();
                c.aload(0).invokevirtual(cdEntity, "isPassenger", MethodTypeDesc.ofDescriptor("()Z")).ifeq(notPass);
                c.iconst_0().ireturn();
                c.labelBinding(notPass).aload(0).aload(1)
                    .invokevirtual(cdEntity, "saveAsPassenger", MethodTypeDesc.of(ConstantDescs.CD_boolean, cdValueOut))
                    .ireturn();
            });
            cb.withMethodBody("hasExactlyOnePlayerPassenger", MethodTypeDesc.ofDescriptor("()Z"), pub, c -> {
                var loop = c.newLabel();
                var next = c.newLabel();
                var done = c.newLabel();
                var yes = c.newLabel();
                c.iconst_0().istore(1); // count
                c.iconst_0().istore(2); // i
                c.labelBinding(loop);
                c.iload(2).aload(0).getfield(cdEntity, "passengers", cdArrayList)
                    .invokevirtual(cdArrayList, "size", MethodTypeDesc.ofDescriptor("()I")).if_icmpge(done);
                c.aload(0).getfield(cdEntity, "passengers", cdArrayList).iload(2)
                    .invokevirtual(cdArrayList, "get", MethodTypeDesc.ofDescriptor("(I)Ljava/lang/Object;"))
                    .instanceOf(cdPlayer).ifeq(next);
                c.iinc(1, 1);
                c.labelBinding(next).iinc(2, 1).goto_(loop);
                c.labelBinding(done).iload(1).iconst_1().if_icmpeq(yes).iconst_0().ireturn();
                c.labelBinding(yes).iconst_1().ireturn();
            });
            cb.withMethodBody("shouldBeSaved", MethodTypeDesc.ofDescriptor("()Z"), pub, c -> {
                var no = c.newLabel();
                var yes = c.newLabel();
                c.aload(0).getfield(cdEntity, "removed", ConstantDescs.CD_boolean).ifne(no);
                c.aload(0).invokevirtual(cdEntity, "isPassenger", MethodTypeDesc.ofDescriptor("()Z")).ifne(no);
                c.aload(0).invokevirtual(cdEntity, "isVehicle", MethodTypeDesc.ofDescriptor("()Z")).ifeq(yes);
                c.aload(0).invokevirtual(cdEntity, "hasExactlyOnePlayerPassenger", MethodTypeDesc.ofDescriptor("()Z"))
                    .ifne(no);
                c.labelBinding(yes).iconst_1().ireturn();
                c.labelBinding(no).iconst_0().ireturn();
            });
            ClassDesc cdVec3 = ClassDesc.of("net.minecraft.world.phys.Vec3");
            cb.withMethodBody("collide", MethodTypeDesc.of(cdVec3, cdVec3), ClassFile.ACC_PRIVATE, c ->
                c.aload(1).areturn());
        }));

        map.put("net.minecraft.world.entity.PathfinderMob", cf.build(cdPathfinder, cb -> {
            cb.withFlags(pub);
            cb.withSuperclass(cdEntity);
            cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void, cdEntityType, cdLevel), pub, c ->
                c.aload(0).aload(1).aload(2)
                    .invokespecial(cdEntity, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void, cdEntityType, cdLevel))
                    .return_());
        }));
        map.put("net.minecraft.world.entity.player.Player", cf.build(cdPlayer, cb -> {
            cb.withFlags(pub);
            cb.withSuperclass(cdEntity);
            cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void, cdEntityType, cdLevel), pub, c ->
                c.aload(0).aload(1).aload(2)
                    .invokespecial(cdEntity, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void, cdEntityType, cdLevel))
                    .return_());
        }));
        map.put("net.minecraft.server.level.ServerPlayer", cf.build(cdServerPlayer, cb -> {
            cb.withFlags(pub);
            cb.withSuperclass(cdPlayer);
            cb.withField("rootVehicleWrites", ConstantDescs.CD_int, pub);
            cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void, cdEntityType, cdLevel), pub, c ->
                c.aload(0).aload(1).aload(2)
                    .invokespecial(cdPlayer, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void, cdEntityType, cdLevel))
                    .return_());
            cb.withMethodBody("saveParentVehicle", MethodTypeDesc.of(ConstantDescs.CD_void, cdValueOut),
                ClassFile.ACC_PRIVATE, c ->
                    c.aload(0).dup().getfield(cdServerPlayer, "rootVehicleWrites", ConstantDescs.CD_int)
                        .iconst_1().iadd().putfield(cdServerPlayer, "rootVehicleWrites", ConstantDescs.CD_int)
                        .return_());
            cb.withMethodBody("die",
                MethodTypeDesc.ofDescriptor("(Lnet/minecraft/world/damagesource/DamageSource;)V"),
                pub, c -> c.return_());
        }));
        ClassDesc cdDamageSource = ClassDesc.ofInternalName("net/minecraft/world/damagesource/DamageSource");
        map.put("net.minecraft.world.damagesource.DamageSource", cf.build(cdDamageSource, cb -> {
            cb.withFlags(pub);
            cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), pub, c ->
                c.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", MethodTypeDesc.ofDescriptor("()V")).return_());
        }));
        map.put("net.minecraft.world.level.chunk.storage.EntityStorage", cf.build(cdEntityStorage, cb -> {
            cb.withFlags(pub);
            cb.withField("lastRoot", cdCompound, pub);
            cb.withField("seedList", cdListTag, pub);
            cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), pub, c ->
                c.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", MethodTypeDesc.ofDescriptor("()V")).return_());
            cb.withMethodBody("storeEntities", MethodTypeDesc.of(ConstantDescs.CD_void, cdChunkEntities), pub, c -> {
                c.new_(cdCompound).dup().invokespecial(cdCompound, "<init>", MethodTypeDesc.ofDescriptor("()V")).astore(2);
                c.aload(2).loadConstant("Entities").aload(0).getfield(cdEntityStorage, "seedList", cdListTag)
                    .invokevirtual(cdCompound, "put", MethodTypeDesc.of(cdTag, ConstantDescs.CD_String, cdTag)).pop();
                c.aload(0).aload(2).putfield(cdEntityStorage, "lastRoot", cdCompound);
                c.return_();
            });
        }));
        return map;
    }

    private static ClassHierarchyResolver resolverForByteMap(Map<String, byte[]> map) {
        ClassHierarchyResolver fromMap = ClassHierarchyResolver.ofResourceParsing(cd -> {
            String d = cd.descriptorString();
            if (!d.startsWith("L") || !d.endsWith(";")) {
                return null;
            }
            byte[] raw = map.get(d.substring(1, d.length() - 1).replace('/', '.'));
            return raw != null ? new java.io.ByteArrayInputStream(raw) : null;
        });
        return ClassFileHooker.offlineResolver(fromMap.orElse(ClassHierarchyResolver.defaultResolver()));
    }

    private static void patchNonSaveableMountStubs(Map<String, byte[]> map, boolean dedicatedServer) {
        ClassHierarchyResolver resolver = resolverForByteMap(map);
        for (String internal : List.of(Mc264Hooks.CLS_ENTITY, Mc264Hooks.CLS_SERVER_PLAYER, Mc264Hooks.CLS_ENTITY_STORAGE)) {
            String name = internal.replace('/', '.');
            byte[] patched = Mc264Hooks.patchClass(internal, map.get(name), dedicatedServer, resolver);
            check(patched != null && patched.length > 0, "patched synthetic " + internal + " ded=" + dedicatedServer);
            List<VerifyError> errs = ClassFileHooker.verify(patched, resolver);
            check(errs.isEmpty(), "verified synthetic " + internal + " ded=" + dedicatedServer + ": " + errs);
            map.put(name, patched);
        }
    }

    private static void testNonSaveableMountHooksSynthetic() throws Exception {
        for (boolean ded : new boolean[] { true, false }) {
            Map<String, byte[]> map = buildNonSaveableMountStubs();
            patchNonSaveableMountStubs(map, ded);
            if (!ded) {
                continue;
            }
            // Minimal recording Mc264Adapter stub so hook wiring runs even without MARROW_MC264_CP.
            int pubStatic = ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC;
            ClassDesc cdAd = ClassDesc.ofInternalName(Mc264Hooks.ADAPTER);
            ClassDesc cdEt = ClassDesc.ofInternalName(Mc264Hooks.CLS_ENTITY_TYPE);
            ClassDesc cdEnt = ClassDesc.ofInternalName(Mc264Hooks.CLS_ENTITY);
            ClassDesc cdSp = ClassDesc.ofInternalName(Mc264Hooks.CLS_SERVER_PLAYER);
            ClassDesc cdTag = ClassDesc.ofInternalName("net/minecraft/nbt/Tag");
            ClassDesc cdCmp = ClassDesc.ofInternalName("net/minecraft/nbt/CompoundTag");
            ClassDesc cdCe = ClassDesc.ofInternalName("net/minecraft/world/level/entity/ChunkEntities");
            map.put("com.marrow.mc264.Mc264Adapter", ClassFile.of().build(cdAd, cb -> {
                cb.withFlags(ClassFile.ACC_PUBLIC);
                cb.withField("allowRide", ConstantDescs.CD_boolean, pubStatic);
                cb.withField("skipSave", ConstantDescs.CD_boolean, pubStatic);
                cb.withField("lastType", cdEt, pubStatic);
                cb.withField("lastVehicle", cdEnt, pubStatic);
                cb.withField("lastChunkEntities", cdCe, pubStatic);
                cb.withMethodBody("canEntityAcceptServerRider",
                    MethodTypeDesc.of(ConstantDescs.CD_boolean, cdEt, cdEnt), pubStatic, c -> {
                        c.aload(0).putstatic(cdAd, "lastType", cdEt);
                        c.aload(1).putstatic(cdAd, "lastVehicle", cdEnt);
                        c.getstatic(cdAd, "allowRide", ConstantDescs.CD_boolean).ireturn();
                    });
                cb.withField("lastDiedPlayer", cdSp, pubStatic);
                cb.withMethodBody("shouldSkipSaveParentVehicle",
                    MethodTypeDesc.of(ConstantDescs.CD_boolean, cdSp), pubStatic, c ->
                        c.getstatic(cdAd, "skipSave", ConstantDescs.CD_boolean).ireturn());
                cb.withMethodBody("onServerPlayerDie",
                    MethodTypeDesc.of(ConstantDescs.CD_void, cdSp), pubStatic, c ->
                        c.aload(0).putstatic(cdAd, "lastDiedPlayer", cdSp).return_());
                cb.withMethodBody("onStoreChunkEntities",
                    MethodTypeDesc.of(cdTag, cdCmp, ConstantDescs.CD_String, cdTag, cdCe), pubStatic, c -> {
                        c.aload(3).putstatic(cdAd, "lastChunkEntities", cdCe);
                        c.aload(0).aload(1).aload(2)
                            .invokevirtual(cdCmp, "put", MethodTypeDesc.of(cdTag, ConstantDescs.CD_String, cdTag))
                            .areturn();
                    });
            }));

            ClassLoader cl = new ByteMapClassLoader(map, Mc264HooksTest.class.getClassLoader());
            Class<?> lvlCls = cl.loadClass("net.minecraft.world.level.Level");
            Class<?> etCls = cl.loadClass("net.minecraft.world.entity.EntityType");
            Class<?> entCls = cl.loadClass("net.minecraft.world.entity.Entity");
            Class<?> spCls = cl.loadClass("net.minecraft.server.level.ServerPlayer");
            Class<?> esCls = cl.loadClass("net.minecraft.world.level.chunk.storage.EntityStorage");
            Class<?> ceCls = cl.loadClass("net.minecraft.world.level.entity.ChunkEntities");
            Class<?> ltCls = cl.loadClass("net.minecraft.nbt.ListTag");
            Class<?> voCls = cl.loadClass("net.minecraft.world.level.storage.ValueOutput");
            Class<?> adCls = cl.loadClass("com.marrow.mc264.Mc264Adapter");

            Object srvLevel = lvlCls.getConstructor(boolean.class).newInstance(false);
            Object noSaveType = etCls.getConstructor(boolean.class).newInstance(false);
            Object rider = spCls.getConstructor(etCls, lvlCls).newInstance(noSaveType, srvLevel);
            Object vehicle = entCls.getConstructor(etCls, lvlCls).newInstance(noSaveType, srvLevel);
            Method startRiding = entCls.getMethod("startRiding", entCls, boolean.class, boolean.class);

            adCls.getField("allowRide").setBoolean(null, false);
            check(Boolean.FALSE.equals(startRiding.invoke(rider, vehicle, false, true)),
                "synthetic startRiding rejects when adapter denies");
            check(adCls.getField("lastType").get(null) == noSaveType
                    && adCls.getField("lastVehicle").get(null) == vehicle,
                "synthetic startRiding passes (vehicle.type, vehicle) to canEntityAcceptServerRider");

            adCls.getField("allowRide").setBoolean(null, true);
            check(Boolean.TRUE.equals(startRiding.invoke(rider, vehicle, false, true)),
                "synthetic startRiding allows non-serializable vehicle when adapter approves");

            Method saveParent = spCls.getDeclaredMethod("saveParentVehicle", voCls);
            saveParent.setAccessible(true);
            adCls.getField("skipSave").setBoolean(null, true);
            saveParent.invoke(rider, new Object[] { null });
            check(spCls.getField("rootVehicleWrites").getInt(rider) == 0,
                "synthetic saveParentVehicle vetoed when shouldSkipSaveParentVehicle returns true");
            adCls.getField("skipSave").setBoolean(null, false);
            saveParent.invoke(rider, new Object[] { null });
            check(spCls.getField("rootVehicleWrites").getInt(rider) == 1,
                "synthetic saveParentVehicle runs when shouldSkipSaveParentVehicle returns false");

            Class<?> dsCls = cl.loadClass("net.minecraft.world.damagesource.DamageSource");
            spCls.getMethod("die", dsCls).invoke(rider, new Object[] { null });
            check(adCls.getField("lastDiedPlayer").get(null) == rider,
                "synthetic ServerPlayer.die invokes onServerPlayerDie");

            Object storage = esCls.getConstructor().newInstance();
            Object listTag = ltCls.getConstructor().newInstance();
            esCls.getField("seedList").set(storage, listTag);
            Object ce = ceCls.getConstructor(List.class).newInstance(List.of(vehicle));
            esCls.getMethod("storeEntities", ceCls).invoke(storage, ce);
            check(adCls.getField("lastChunkEntities").get(null) == ce,
                "synthetic EntityStorage.storeEntities passes ChunkEntities to onStoreChunkEntities");
        }
    }

    private static List<String> storedTagIds(Object listTag) throws Exception {
        List<?> items = (List<?>) listTag;
        List<String> ids = new ArrayList<>(items.size());
        for (Object item : items) {
            ids.add((String) item.getClass().getField("id").get(item));
        }
        return ids;
    }

    /**
     * Executes the real compiled {@code MarrowEntity.class} and the real riding/persistence hook
     * methods sliced from {@code Mc264Adapter.class} against {@link Mc264Hooks}-patched synthetic
     * {@code 26.4.1} entity/storage classes (no live Minecraft window or registry bootstrap).
     */
    private static void testNonSaveableMarrowEntityBehavior(byte[] meBytes, ClassModel am) throws Exception {
        Map<String, byte[]> map = buildNonSaveableMountStubs();
        patchNonSaveableMountStubs(map, true);
        map.put("com.marrow.mc264.MarrowEntity", meBytes);

        Set<String> keepMethods = Set.of(
            "canEntityAcceptServerRider",
            "shouldSkipSaveParentVehicle",
            "onStoreChunkEntities",
            "isNonSaveableMarrowEntity",
            "hasNonSaveableMarrowVehicle",
            "appendOrphanedSaveablePassengers",
            "onPlayerLeave"
        );
        ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolverForByteMap(map)));
        byte[] slicedAdapter = cf.transformClass(am, (builder, el) -> {
            if (el instanceof java.lang.classfile.MethodModel mm) {
                if (keepMethods.contains(mm.methodName().stringValue())) {
                    builder.with(mm);
                }
                return;
            }
            if (el instanceof java.lang.classfile.Interfaces) {
                return;
            }
            builder.with(el);
        });
        map.put("com.marrow.mc264.Mc264Adapter", slicedAdapter);

        ClassLoader cl = new ByteMapClassLoader(map, Mc264HooksTest.class.getClassLoader());
        Class<?> lvlCls = cl.loadClass("net.minecraft.world.level.Level");
        Class<?> etCls = cl.loadClass("net.minecraft.world.entity.EntityType");
        Class<?> entCls = cl.loadClass("net.minecraft.world.entity.Entity");
        Class<?> spCls = cl.loadClass("net.minecraft.server.level.ServerPlayer");
        Class<?> meCls = cl.loadClass("com.marrow.mc264.MarrowEntity");
        Class<?> adCls = cl.loadClass("com.marrow.mc264.Mc264Adapter");
        Class<?> voCls = cl.loadClass("net.minecraft.world.level.storage.ValueOutput");
        Class<?> tvoCls = cl.loadClass("net.minecraft.world.level.storage.TagValueOutput");
        Class<?> esCls = cl.loadClass("net.minecraft.world.level.chunk.storage.EntityStorage");
        Class<?> ceCls = cl.loadClass("net.minecraft.world.level.entity.ChunkEntities");
        Class<?> ltCls = cl.loadClass("net.minecraft.nbt.ListTag");
        Class<?> cmpCls = cl.loadClass("net.minecraft.nbt.CompoundTag");

        Object srvLevel = lvlCls.getConstructor(boolean.class).newInstance(false);
        Object noSaveType = etCls.getConstructor(boolean.class).newInstance(false);
        Object saveType = etCls.getConstructor(boolean.class).newInstance(true);
        java.lang.reflect.Constructor<?> meCtor = meCls.getConstructor(
            etCls, lvlCls, int.class, long.class, List.class, boolean.class, int.class);
        List<McntDefs.EntitySeat> twoSeats = List.of(
            new McntDefs.EntitySeat(0.0f, 0.5f, 0.4f),
            new McntDefs.EntitySeat(0.0f, 0.5f, -0.4f));
        List<McntDefs.EntitySeat> threeSeats = List.of(
            new McntDefs.EntitySeat(0.0f, 0.5f, 0.6f),
            new McntDefs.EntitySeat(0.0f, 0.5f, 0.0f),
            new McntDefs.EntitySeat(0.0f, 0.5f, -0.6f));

        Method isSaveable = meCls.getMethod("isSaveable");
        Method mountInSeat = meCls.getMethod("mountInSeat", entCls, int.class);
        Method describeFail = meCls.getDeclaredMethod("describeMountFailure", entCls, int.class);
        describeFail.setAccessible(true);
        Method save = entCls.getMethod("save", voCls);
        Method saveAsPass = entCls.getMethod("saveAsPassenger", voCls);
        Method hasOnePlayer = entCls.getMethod("hasExactlyOnePlayerPassenger");
        Method shouldBeSaved = entCls.getMethod("shouldBeSaved");
        Method startRiding = entCls.getMethod("startRiding", entCls, boolean.class, boolean.class);
        Method stopRiding = entCls.getMethod("stopRiding");
        Method getVehicle = entCls.getMethod("getVehicle");
        Method saveParent = spCls.getDeclaredMethod("saveParentVehicle", voCls);
        saveParent.setAccessible(true);
        Method canAccept = adCls.getMethod("canEntityAcceptServerRider", etCls, entCls);
        Method onPlayerLeave = adCls.getMethod("onPlayerLeave", spCls);
        Method storeEntities = esCls.getMethod("storeEntities", ceCls);

        // 1. Non-saveable seated MarrowEntity: rideable, never saved, evicted on chunk unload.
        Object tempSkiff = meCtor.newInstance(noSaveType, srvLevel, 0, 11L, twoSeats, false, 0);
        entCls.getField("label").set(tempSkiff, "ride:temp_skiff");
        Object player = spCls.getConstructor(etCls, lvlCls).newInstance(noSaveType, srvLevel);
        entCls.getField("label").set(player, "minecraft:player");
        Object wolf = entCls.getConstructor(etCls, lvlCls).newInstance(saveType, srvLevel);
        entCls.getField("label").set(wolf, "minecraft:wolf");

        check(Boolean.FALSE.equals(isSaveable.invoke(tempSkiff)), "tempSkiff.isSaveable() == false");
        check(Boolean.TRUE.equals(canAccept.invoke(null, noSaveType, tempSkiff)),
            "canEntityAcceptServerRider allows seated non-saveable MarrowEntity");
        check(Boolean.TRUE.equals(mountInSeat.invoke(tempSkiff, player, 0)),
            "player mounts seat 0 of non-saveable MarrowEntity");
        check(getVehicle.invoke(player) == tempSkiff, "player.getVehicle() is tempSkiff");
        check(Boolean.FALSE.equals(mountInSeat.invoke(tempSkiff, wolf, 0)), "occupied seat 0 rejected");
        check(String.valueOf(describeFail.invoke(tempSkiff, wolf, 0)).contains("occupied"),
            "describeMountFailure reports occupied seat");
        check(Boolean.TRUE.equals(mountInSeat.invoke(tempSkiff, wolf, 1)),
            "wolf mounts seat 1 of non-saveable MarrowEntity");
        check(Boolean.FALSE.equals(mountInSeat.invoke(tempSkiff, wolf, 2)), "out-of-range seat 2 rejected");
        check(String.valueOf(describeFail.invoke(tempSkiff, wolf, 2)).contains("out of range"),
            "describeMountFailure reports out-of-range seat");
        check(Boolean.FALSE.equals(mountInSeat.invoke(tempSkiff, tempSkiff, 0)), "self-mount rejected");
        check(String.valueOf(describeFail.invoke(tempSkiff, tempSkiff, 0)).contains("self-mount"),
            "describeMountFailure reports self-mount");

        Object out = tvoCls.getConstructor().newInstance();
        check(Boolean.FALSE.equals(save.invoke(tempSkiff, out)), "tempSkiff.save returns false");
        check(Boolean.FALSE.equals(saveAsPass.invoke(tempSkiff, out)), "tempSkiff.saveAsPassenger returns false");
        check(entCls.getField("saveCalls").getInt(tempSkiff) == 0, "tempSkiff never invokes super.saveAsPassenger");
        check(Boolean.FALSE.equals(hasOnePlayer.invoke(tempSkiff)),
            "tempSkiff.hasExactlyOnePlayerPassenger returns false so RootVehicle and UNLOADED_WITH_PLAYER are skipped");
        check(Boolean.TRUE.equals(shouldBeSaved.invoke(tempSkiff)),
            "tempSkiff.shouldBeSaved stays true so chunk unload evicts it and chunk save rescues mob passengers");

        // 2. Non-saveable seatless MarrowEntity and vanilla non-saveable Entity stay non-rideable.
        Object seatless = meCtor.newInstance(noSaveType, srvLevel, 1, 12L, List.of(), false, 0);
        check(Boolean.FALSE.equals(canAccept.invoke(null, noSaveType, seatless)),
            "canEntityAcceptServerRider rejects seatless non-saveable MarrowEntity");
        check(Boolean.FALSE.equals(mountInSeat.invoke(seatless, wolf, 0)), "seatless mountInSeat returns false");
        check(String.valueOf(describeFail.invoke(seatless, wolf, 0)).contains("no seats"),
            "describeMountFailure reports no seats");
        Object vanillaNoSave = entCls.getConstructor(etCls, lvlCls).newInstance(noSaveType, srvLevel);
        check(Boolean.FALSE.equals(canAccept.invoke(null, noSaveType, vanillaNoSave)),
            "canEntityAcceptServerRider rejects vanilla non-saveable entity");
        check(Boolean.FALSE.equals(startRiding.invoke(wolf, vanillaNoSave, false, true)),
            "vanilla non-saveable entity cannot be ridden");

        // 3. Mismatched ENT_SAVEABLE with noSave() EntityType fails closed; ENT_SAVEABLE + canSerialize=true works.
        Object mismatch = meCtor.newInstance(noSaveType, srvLevel, 2, 13L, twoSeats, false, McntDefs.ENT_SAVEABLE);
        check(Boolean.FALSE.equals(isSaveable.invoke(mismatch)), "ENT_SAVEABLE with noSave type fails closed");
        Object savedSkiff = meCtor.newInstance(saveType, srvLevel, 3, 14L, twoSeats, false, McntDefs.ENT_SAVEABLE);
        entCls.getField("label").set(savedSkiff, "ride:saved_skiff");
        check(Boolean.TRUE.equals(isSaveable.invoke(savedSkiff)), "savedSkiff.isSaveable() == true");
        check(Boolean.TRUE.equals(save.invoke(savedSkiff, tvoCls.getConstructor().newInstance())),
            "savedSkiff.save returns true");

        Method isPushable = meCls.getMethod("isPushable");
        Method isNoGravity = meCls.getMethod("isNoGravity");
        check(Boolean.FALSE.equals(isPushable.invoke(savedSkiff)), "without ENT_PUSHABLE isPushable() == false");
        Object drone = meCtor.newInstance(saveType, srvLevel, 7, 18L, List.of(), false, McntDefs.ENT_NO_GRAVITY);
        check(Boolean.TRUE.equals(isNoGravity.invoke(drone)), "with ENT_NO_GRAVITY isNoGravity() == true");

        // 4. ServerPlayer.saveParentVehicle skips RootVehicle for M<-P, B<-M<-P, and M<-B<-P, keeps it for S<-P.
        saveParent.invoke(player, out);
        check(spCls.getField("rootVehicleWrites").getInt(player) == 0, "RootVehicle skipped for M<-P");

        Object boat = entCls.getConstructor(etCls, lvlCls).newInstance(saveType, srvLevel);
        entCls.getField("label").set(boat, "minecraft:boat");
        check(Boolean.TRUE.equals(startRiding.invoke(tempSkiff, boat, false, true)), "tempSkiff rides boat");
        saveParent.invoke(player, out);
        check(spCls.getField("rootVehicleWrites").getInt(player) == 0, "RootVehicle skipped for B<-M<-P");

        // 5. onPlayerLeave dismounts player riding B<-M<-P (leaving wolf intact), does not dismount S<-P.
        onPlayerLeave.invoke(null, player);
        check(getVehicle.invoke(player) == null, "onPlayerLeave dismounts player from B<-M<-P");
        check(getVehicle.invoke(wolf) == tempSkiff, "onPlayerLeave keeps wolf seated on tempSkiff");
        stopRiding.invoke(tempSkiff);

        Object player2 = spCls.getConstructor(etCls, lvlCls).newInstance(noSaveType, srvLevel);
        check(Boolean.TRUE.equals(mountInSeat.invoke(savedSkiff, player2, 0)), "player2 mounts savedSkiff");
        check(Boolean.TRUE.equals(hasOnePlayer.invoke(savedSkiff)), "savedSkiff.hasExactlyOnePlayerPassenger == true");
        saveParent.invoke(player2, out);
        check(spCls.getField("rootVehicleWrites").getInt(player2) == 1, "RootVehicle kept for saveable MarrowEntity");
        onPlayerLeave.invoke(null, player2);
        check(getVehicle.invoke(player2) == savedSkiff, "onPlayerLeave leaves player on saveable MarrowEntity");

        // M<-B<-P also skips RootVehicle.
        Object boat2 = entCls.getConstructor(etCls, lvlCls).newInstance(saveType, srvLevel);
        entCls.getField("label").set(boat2, "minecraft:boat2");
        check(Boolean.TRUE.equals(mountInSeat.invoke(tempSkiff, boat2, 0)), "boat2 mounts tempSkiff");
        check(Boolean.TRUE.equals(startRiding.invoke(player, boat2, false, true)), "player mounts boat2");
        saveParent.invoke(player, out);
        check(spCls.getField("rootVehicleWrites").getInt(player) == 0, "RootVehicle skipped for M<-B<-P");
        stopRiding.invoke(player);
        stopRiding.invoke(boat2);

        // 6. EntityStorage.storeEntities rescues saveable non-player passengers without saving M or duplicating.
        Object bus = meCtor.newInstance(noSaveType, srvLevel, 4, 15L, threeSeats, false, 0);
        Object cat = entCls.getConstructor(etCls, lvlCls).newInstance(saveType, srvLevel);
        entCls.getField("label").set(cat, "minecraft:cat");
        Object deadPig = entCls.getConstructor(etCls, lvlCls).newInstance(saveType, srvLevel);
        entCls.getField("label").set(deadPig, "minecraft:pig");
        check(Boolean.TRUE.equals(mountInSeat.invoke(bus, player, 0)), "player on bus");
        check(Boolean.TRUE.equals(mountInSeat.invoke(bus, cat, 1)), "cat on bus");
        check(Boolean.TRUE.equals(mountInSeat.invoke(bus, deadPig, 2)), "pig on bus");
        entCls.getField("removed").setBoolean(deadPig, true);

        Object storage = esCls.getConstructor().newInstance();
        Object list1 = ltCls.getConstructor().newInstance();
        esCls.getField("seedList").set(storage, list1);
        storeEntities.invoke(storage, ceCls.getConstructor(List.class).newInstance(List.of(bus)));
        check(storedTagIds(list1).equals(List.of("minecraft:cat")),
            "storeEntities rescues only live saveable mob passengers (got " + storedTagIds(list1) + ")");

        // Nested M1 <- M2 <- wolf and M1 <- boat <- sheep (sheep must not be duplicated).
        Object m1 = meCtor.newInstance(noSaveType, srvLevel, 5, 16L, twoSeats, false, 0);
        Object m2 = meCtor.newInstance(noSaveType, srvLevel, 6, 17L, twoSeats, false, 0);
        Object sheep = entCls.getConstructor(etCls, lvlCls).newInstance(saveType, srvLevel);
        entCls.getField("label").set(sheep, "minecraft:sheep");
        check(Boolean.TRUE.equals(mountInSeat.invoke(m2, wolf, 0)), "wolf on m2");
        check(Boolean.TRUE.equals(mountInSeat.invoke(m1, m2, 0)), "m2 on m1");
        check(Boolean.TRUE.equals(startRiding.invoke(sheep, boat2, false, true)), "sheep on boat2");
        check(Boolean.TRUE.equals(mountInSeat.invoke(m1, boat2, 1)), "boat2 on m1");
        Object list2 = ltCls.getConstructor().newInstance();
        esCls.getField("seedList").set(storage, list2);
        storeEntities.invoke(storage, ceCls.getConstructor(List.class).newInstance(List.of(m1)));
        check(storedTagIds(list2).equals(List.of("minecraft:wolf", "minecraft:boat2")),
            "storeEntities unwraps nested non-saveable M2 and does not duplicate boat2's sheep (got "
                + storedTagIds(list2) + ")");

        // Saveable root boat <- non-saveable m2 <- wolf, plus saveable MarrowEntity <- cat (no duplicate).
        stopRiding.invoke(m2);
        check(Boolean.TRUE.equals(startRiding.invoke(m2, boat, false, true)), "m2 on boat");
        check(Boolean.TRUE.equals(mountInSeat.invoke(savedSkiff, cat, 1)), "cat on savedSkiff");
        Object list3 = ltCls.getConstructor().newInstance();
        Object boatTag = cmpCls.getConstructor().newInstance();
        cmpCls.getField("id").set(boatTag, "minecraft:boat");
        Object savedTag = cmpCls.getConstructor().newInstance();
        cmpCls.getField("id").set(savedTag, "ride:saved_skiff");
        ltCls.getMethod("add", Object.class).invoke(list3, boatTag);
        ltCls.getMethod("add", Object.class).invoke(list3, savedTag);
        esCls.getField("seedList").set(storage, list3);
        storeEntities.invoke(storage, ceCls.getConstructor(List.class).newInstance(List.of(boat, savedSkiff)));
        check(storedTagIds(list3).equals(List.of("minecraft:boat", "ride:saved_skiff", "minecraft:wolf")),
            "storeEntities rescues wolf under B<-M2<-wolf and skips savedSkiff's cat (got "
                + storedTagIds(list3) + ")");
    }

    private static Set<String> methodInvokes(byte[] classBytes, String methodName, String methodDesc) {
        Set<String> out = new java.util.HashSet<>();
        ClassModel cm = ClassFile.of().parse(classBytes);
        for (java.lang.classfile.MethodModel mm : cm.methods()) {
            if (methodName.equals(mm.methodName().stringValue())
                && methodDesc.equals(mm.methodType().stringValue())
                && mm.code().isPresent()) {
                for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                    if (ce instanceof java.lang.classfile.instruction.InvokeInstruction ii) {
                        out.add(ii.owner().asInternalName() + "." + ii.name().stringValue());
                    }
                }
            }
        }
        return out;
    }

    private static Path findMc264Jar() {
        String env = System.getenv("MARROW_MC264_JAR");
        if (env != null && !env.isBlank()) {
            Path p = Path.of(env.trim());
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        Path cached = Path.of("host", "build", "mc-cache", "26.4.1", "client.jar");
        if (Files.isRegularFile(cached)) {
            return cached;
        }
        return null;
    }

    private static String stripCommentsAndStrings(String src, boolean allowBlockComments) {
        StringBuilder out = new StringBuilder(src.length());
        int n = src.length();
        int i = 0;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                i += 2;
                while (i < n && src.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            if (allowBlockComments && c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) {
                    if (src.charAt(i) == '\n') {
                        out.append('\n');
                    }
                    i++;
                }
                i = Math.min(n, i + 2);
                out.append(' ');
                continue;
            }
            if (c == '"') {
                out.append("\"\"");
                i++;
                while (i < n) {
                    char sc = src.charAt(i);
                    if (sc == '\\' && i + 1 < n) {
                        i += 2;
                        continue;
                    }
                    i++;
                    if (sc == '"') {
                        break;
                    }
                }
                continue;
            }
            if (c == '\'') {
                out.append("''");
                i++;
                while (i < n) {
                    char cc = src.charAt(i);
                    if (cc == '\\' && i + 1 < n) {
                        i += 2;
                        continue;
                    }
                    i++;
                    if (cc == '\'') {
                        break;
                    }
                }
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static int findMatchingBrace(String src, int openBraceIdx) {
        int depth = 0;
        for (int i = openBraceIdx; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static String extractBraceBody(String stripped, String marker) {
        int idx = stripped.indexOf(marker);
        check(idx >= 0, "expected marker in source: " + marker);
        int open = stripped.indexOf('{', idx + marker.length());
        check(open >= 0, "expected opening brace after: " + marker);
        int close = findMatchingBrace(stripped, open);
        check(close > open, "expected matching closing brace after: " + marker);
        return stripped.substring(open + 1, close);
    }

    private static String removeBraceBlock(String stripped, String marker) {
        int idx = stripped.indexOf(marker);
        if (idx < 0) {
            return stripped;
        }
        int open = stripped.indexOf('{', idx + marker.length());
        check(open >= 0, "expected opening brace after: " + marker);
        int close = findMatchingBrace(stripped, open);
        check(close > open, "expected matching closing brace after: " + marker);
        return stripped.substring(0, idx) + stripped.substring(close + 1);
    }

    private static void collectDirectCmdMatches(
        String body,
        Map<String, Integer> cmdByName,
        Set<Integer> out
    ) {
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
            "(?:\\bcase\\s+|\\bopcode\\s*==\\s*)HostAbi\\.(CMD_[A-Z0-9_]+)\\b"
        );
        java.util.regex.Matcher m = p.matcher(body);
        while (m.find()) {
            Integer op = cmdByName.get(m.group(1));
            if (op != null) {
                out.add(op);
            }
        }
    }

    private static void collectDelegatedCmdMatches(
        String body,
        Path mainDir,
        Path mc264Dir,
        Map<String, Integer> cmdByName,
        Set<Integer> out
    ) throws Exception {
        java.util.regex.Pattern call = java.util.regex.Pattern.compile(
            "\\b([A-Z][A-Za-z0-9_]*)\\.([a-z][A-Za-z0-9_]*)\\s*\\(\\s*opcode\\b"
        );
        java.util.regex.Matcher m = call.matcher(body);
        while (m.find()) {
            String cls = m.group(1);
            String method = m.group(2);
            if ("HostAbi".equals(cls)) {
                continue;
            }
            Path candidate = mainDir.resolve("com/marrow/hostcore/" + cls + ".java");
            if (!Files.isRegularFile(candidate)) {
                candidate = mc264Dir.resolve("com/marrow/mc264/" + cls + ".java");
            }
            if (!Files.isRegularFile(candidate)) {
                continue;
            }
            String helperSrc = stripCommentsAndStrings(Files.readString(candidate, StandardCharsets.UTF_8), true);
            String marker = " " + method + "(";
            if (helperSrc.contains(marker)) {
                collectDirectCmdMatches(extractBraceBody(helperSrc, marker), cmdByName, out);
            }
        }
    }

    private static void collectInternalRuntimeCmdHandlers(
        String dispatchBody,
        Map<String, Integer> cmdByName,
        Set<Integer> out
    ) {
        if (dispatchBody.contains("opcode == HostAbi.CMD_WRAP")) {
            out.add(HostAbi.CMD_WRAP);
        }
        // Collect switch arms that invoke an internal handle*Command helper directly.
        // Excludes handlePlayerInventoryCommand (delegates to ServerCommandListener.onApplyInventoryCommand),
        // listener forwarding (forwardToServerCommandListener / onServerCommand / onClientCommand), and
        // CMD_WRONG_DOMAIN warnings.
        java.util.regex.Pattern caseLine = java.util.regex.Pattern.compile(
            "\\bcase\\s+HostAbi\\.(CMD_[A-Z0-9_]+)\\s*:"
        );
        java.util.regex.Pattern handlerCall = java.util.regex.Pattern.compile(
            "\\b(handle[A-Za-z0-9_]+Command)\\s*\\("
        );
        List<Integer> pending = new ArrayList<>();
        String[] lines = dispatchBody.split("\\R");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            java.util.regex.Matcher cm = caseLine.matcher(line);
            if (cm.find()) {
                Integer op = cmdByName.get(cm.group(1));
                if (op != null) {
                    pending.add(op);
                }
                continue;
            }
            if (line.startsWith("default:")) {
                pending.clear();
                continue;
            }
            if (!pending.isEmpty()) {
                java.util.regex.Matcher hm = handlerCall.matcher(line);
                if (hm.find()) {
                    String fn = hm.group(1);
                    if (!"handlePlayerInventoryCommand".equals(fn)) {
                        out.addAll(pending);
                    }
                }
                if (line.equals("break;") || line.startsWith("return")) {
                    pending.clear();
                }
            }
        }
    }

    /**
     * Verifies bidirectionally that every {@code HOOK_*} and {@code CMD_*} {@code HostStatus}
     * emitted from {@code packages/core/wire/abi_schema.blood} into {@link HostAbi} matches
     * the actual Minecraft {@code 26.4.1} host and native runtime dispatch/handler sites.
     * Runs without {@code client.jar} so CI always enforces it, and additionally cross-checks
     * compiled {@code Mc264Adapter.onServerCommand} switch bytecode when present.
     */
    private static void testHostWiringMatchesSchema(Path adapterClass) throws Exception {
        check(HostAbi.ABI_SCHEMA_HASH == 0x743CD49B553E7CC0L, "ABI_SCHEMA_HASH preserved");
        check(HostAbi.MC_LATEST == HostAbi.MC_26_4_1, "MC_LATEST is MC_26_4_1");
        check(HostAbi.HOST_STATUS_MC_VERSION == HostAbi.MC_LATEST,
            "HOST_STATUS_MC_VERSION matches MC_LATEST (" + HostAbi.MC_LATEST + ")");
        check(HostAbi.hasHostHookTable(HostAbi.MC_LATEST), "MC_LATEST has explicit hook-status table");
        check(HostAbi.hasHostHookTable(HostAbi.MC_26_4_1), "MC_26_4_1 has explicit hook-status table");
        check(!HostAbi.hasHostHookTable(0), "mcCode 0 has no hook-status table");
        check(!HostAbi.hasHostHookTable(260500), "future mcCode 260500 has no hook-status table");
        check((HostAbi.HOOK_WIRED_MASK & ~HostAbi.HOOK_VALID_MASK) == 0L,
            "HOOK_WIRED_MASK is a subset of HOOK_VALID_MASK");

        Path repo = Path.of("").toAbsolutePath().normalize();
        Path mainDir = repo.resolve("host/src/main/java");
        Path mc264Dir = repo.resolve("host/src/mc264/java");
        Path rtDir = repo.resolve("packages/runtime");
        Path capsPath = repo.resolve("packages/core/manifest/caps.blood");
        check(Files.isDirectory(mainDir) && Files.isDirectory(mc264Dir) && Files.isDirectory(rtDir),
            "repo source directories present under " + repo);
        String capsSrc = stripCommentsAndStrings(Files.readString(capsPath, StandardCharsets.UTF_8), false);
        check(capsSrc.contains("mc_code == wire.MC_26_4_1"),
            "manifest/caps.blood has explicit wire.MC_26_4_1 hook-table entry");
        check(capsSrc.contains("wire.canonical_hook_wired_mask()"),
            "manifest/caps.blood drives 26.4.1 hook mask from wire.canonical_hook_wired_mask()");

        // Map canonical HOOK_* names <-> bit indices and CMD_* names <-> opcodes from HostAbi.
        Map<String, Integer> hookByName = new HashMap<>();
        Map<Integer, String> hookNameByBit = new java.util.TreeMap<>();
        Map<String, Integer> cmdByName = new HashMap<>();
        Map<Integer, String> cmdNameByOp = new java.util.TreeMap<>();
        Map<String, Integer> evByName = new HashMap<>();
        for (java.lang.reflect.Field f : HostAbi.class.getFields()) {
            int mods = f.getModifiers();
            if (!java.lang.reflect.Modifier.isStatic(mods) || !java.lang.reflect.Modifier.isFinal(mods)) {
                continue;
            }
            String name = f.getName();
            if (name.startsWith("HOOK_") && f.getType() == long.class
                && !name.endsWith("_MASK") && !name.startsWith("HOOK_VESSEL_")) {
                long val = f.getLong(null);
                if (Long.bitCount(val) == 1) {
                    int bit = Long.numberOfTrailingZeros(val);
                    hookByName.put(name, bit);
                    hookNameByBit.put(bit, name);
                }
            } else if (name.startsWith("CMD_") && f.getType() == int.class
                && !name.endsWith("_BYTES") && !name.contains("_OFF_")) {
                int op = f.getInt(null);
                if (op > 0) {
                    cmdByName.put(name, op);
                    cmdNameByOp.put(op, name);
                }
            } else if (name.startsWith("EV_") && f.getType() == int.class) {
                evByName.put(name, f.getInt(null));
            }
        }
        check(hookNameByBit.size() == HostAbi.HOOK_ACTIVE_COUNT,
            "discovered all " + HostAbi.HOOK_ACTIVE_COUNT + " canonical HOOK_* constants, got " + hookNameByBit.size());
        check(cmdNameByOp.size() >= 41,
            "discovered canonical + additive CMD_* opcodes, got " + cmdNameByOp.size());

        // Ensure Mc264Hooks does not route into legacy MarrowBridge hook callbacks
        // (only wrapPackSources, clampTooltipScreenWidth, and clampToastRightX).
        String mc264HooksRaw = Files.readString(
            mainDir.resolve("com/marrow/hostcore/Mc264Hooks.java"), StandardCharsets.UTF_8);
        check(!mc264HooksRaw.contains("\"onWorldPre\"")
                && !mc264HooksRaw.contains("\"onRegisterContent\"")
                && !mc264HooksRaw.contains("\"onRegisterBlocks\"")
                && !mc264HooksRaw.contains("\"onRegisterItems\"")
                && !mc264HooksRaw.contains("\"onChunkLoad\"")
                && !mc264HooksRaw.contains("\"onChunkUnload\""),
            "Mc264Hooks does not invoke legacy BridgeAdapter hook callbacks");

        // 1. Scan real 26.4.1 HOOK_* dispatch sites (Java + native runtime).
        Set<Integer> dispatchedHooks = new java.util.TreeSet<>();
        java.util.regex.Pattern javaDispatch = java.util.regex.Pattern.compile(
            "\\b(?:dispatchIfActive|dispatchClientHookWithDimension)\\s*\\(\\s*HostAbi\\.(HOOK_[A-Z0-9_]+)\\s*\\)"
        );
        java.util.regex.Pattern mc264EvRef = java.util.regex.Pattern.compile(
            "\\bHostAbi\\.(EV_[A-Z0-9_]+)\\b"
        );
        boolean mc264CallsInit = false;
        boolean mc264CallsResize = false;

        for (Path dir : List.of(mainDir, mc264Dir)) {
            boolean isMc264 = dir.equals(mc264Dir);
            List<Path> files;
            try (java.util.stream.Stream<Path> st = Files.walk(dir)) {
                files = st.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".java"))
                    .sorted()
                    .toList();
            }
            for (Path p : files) {
                String fileName = p.getFileName().toString();
                if ("HostAbi.java".equals(fileName)) {
                    continue;
                }
                String stripped = stripCommentsAndStrings(Files.readString(p, StandardCharsets.UTF_8), true);
                if ("HostCoreRuntime.java".equals(fileName)) {
                    // Exclude legacy MarrowBridge.Hooks17/Dispatcher sink; 26.4.1 uses Mc264Adapter directly.
                    stripped = removeBraceBlock(stripped, "private static final class BridgeAdapter");
                }
                java.util.regex.Matcher dm = javaDispatch.matcher(stripped);
                while (dm.find()) {
                    Integer bit = hookByName.get(dm.group(1));
                    if (bit != null) {
                        dispatchedHooks.add(bit);
                    }
                }
                if (isMc264) {
                    if (stripped.contains("runtime.init(")) {
                        mc264CallsInit = true;
                    }
                    if (stripped.contains("runtime.onResize(")) {
                        mc264CallsResize = true;
                    }
                    if (stripped.contains("onBlockEvent(")) {
                        java.util.regex.Matcher em = mc264EvRef.matcher(stripped);
                        while (em.find()) {
                            Integer evKind = evByName.get(em.group(1));
                            if (evKind != null) {
                                long hb = WorldEventGate.hookBitForEvent(evKind);
                                if (hb != 0L && Long.bitCount(hb) == 1) {
                                    dispatchedHooks.add(Long.numberOfTrailingZeros(hb));
                                }
                            }
                        }
                    }
                }
            }
        }

        // Native runtime self-dispatched hooks (excluding tests).
        java.util.regex.Pattern rtDirectDispatch = java.util.regex.Pattern.compile(
            "\\bdispatch_dynamic_mods(?:_with)?\\s*\\([^)]*\\bwire\\.(HOOK_[A-Z0-9_]+)\\b"
        );
        boolean rtCallsBmodInit = false;
        boolean rtDispatchesConfigReload = false;
        List<Path> rtFiles;
        try (java.util.stream.Stream<Path> st = Files.walk(rtDir)) {
            rtFiles = st.filter(p -> Files.isRegularFile(p)
                    && p.toString().endsWith(".blood")
                    && !p.getFileName().toString().contains("test"))
                .sorted()
                .toList();
        }
        for (Path p : rtFiles) {
            String stripped = stripCommentsAndStrings(Files.readString(p, StandardCharsets.UTF_8), false);
            java.util.regex.Matcher rm = rtDirectDispatch.matcher(stripped);
            while (rm.find()) {
                String hname = rm.group(1);
                if ("HOOK_RESIZE".equals(hname) && !mc264CallsResize) {
                    continue;
                }
                Integer bit = hookByName.get(hname);
                if (bit != null) {
                    dispatchedHooks.add(bit);
                }
            }
            if (stripped.contains("wire.BMOD_OP_INIT") && stripped.contains("LoaderDyn.call(")) {
                rtCallsBmodInit = true;
            }
            if (stripped.contains("let hook_bit: u64 = wire.HOOK_CONFIG_RELOAD")
                && stripped.contains("rt_dispatch_config_reload_with")
                && stripped.contains("loader_dispatch_target(")) {
                rtDispatchesConfigReload = true;
            }
        }
        if (mc264CallsInit && rtCallsBmodInit) {
            dispatchedHooks.add(hookByName.get("HOOK_INIT"));
        }
        if (rtDispatchesConfigReload) {
            dispatchedHooks.add(hookByName.get("HOOK_CONFIG_RELOAD"));
        }

        for (Map.Entry<Integer, String> e : hookNameByBit.entrySet()) {
            int bit = e.getKey();
            String name = e.getValue();
            boolean wired = HostAbi.isHookWired(bit);
            boolean dispatched = dispatchedHooks.contains(bit);
            check(wired == dispatched,
                "hook wiring drift for " + name + " (bit " + bit + "): schema="
                    + (wired ? "Wired" : "SimOnly") + " actual="
                    + (dispatched ? "dispatched" : "no 26.4.1 dispatch site"));
        }

        // 2. Scan real 26.4.1 CMD_* handlers in Mc264Adapter and HostCoreRuntime.
        String adapterSrc = stripCommentsAndStrings(
            Files.readString(mc264Dir.resolve("com/marrow/mc264/Mc264Adapter.java"), StandardCharsets.UTF_8), true);
        String hcrSrc = stripCommentsAndStrings(
            Files.readString(mainDir.resolve("com/marrow/hostcore/HostCoreRuntime.java"), StandardCharsets.UTF_8), true);

        Set<Integer> serverHandled = new java.util.TreeSet<>();
        Set<Integer> clientHandled = new java.util.TreeSet<>();
        Set<Integer> adapterServerCases = new java.util.TreeSet<>();

        String onServerBody = extractBraceBody(adapterSrc, "public boolean onServerCommand(");
        String onClientBody = extractBraceBody(adapterSrc, "public boolean onClientCommand(");
        collectDirectCmdMatches(onServerBody, cmdByName, adapterServerCases);
        serverHandled.addAll(adapterServerCases);
        collectDelegatedCmdMatches(onServerBody, mainDir, mc264Dir, cmdByName, serverHandled);
        collectDirectCmdMatches(onClientBody, cmdByName, clientHandled);
        collectDelegatedCmdMatches(onClientBody, mainDir, mc264Dir, cmdByName, clientHandled);

        for (String invSig : new String[] {
            "public boolean onApplyInventoryCommand(",
            "public void onValidatedInventoryCommand("
        }) {
            if (!adapterSrc.contains(invSig)) {
                continue;
            }
            String invBody = extractBraceBody(adapterSrc, invSig);
            if (invBody.contains("CMD_SET_PLAYER_SLOT")) {
                serverHandled.add(HostAbi.CMD_SET_PLAYER_SLOT);
            }
            if (invBody.contains("CMD_SET_CARRIED")) {
                serverHandled.add(HostAbi.CMD_SET_CARRIED);
            }
            if (invBody.contains("CMD_DROP_ITEM")) {
                serverHandled.add(HostAbi.CMD_DROP_ITEM);
            }
        }

        String hcrServerBody = extractBraceBody(hcrSrc, "private void dispatchServerCommandRecord(");
        String hcrClientBody = extractBraceBody(hcrSrc, "private void dispatchClientCommandRecord(");
        collectInternalRuntimeCmdHandlers(hcrServerBody, cmdByName, serverHandled);
        collectInternalRuntimeCmdHandlers(hcrClientBody, cmdByName, clientHandled);

        // Cross-check compiled Mc264Adapter.onServerCommand switch cases when built with MARROW_MC264_CP.
        if (adapterClass != null && Files.isRegularFile(adapterClass)) {
            ClassModel am = ClassFile.of().parse(Files.readAllBytes(adapterClass));
            Set<Integer> bytecodeCases = new java.util.TreeSet<>();
            for (java.lang.classfile.MethodModel mm : am.methods()) {
                if (!"onServerCommand".equals(mm.methodName().stringValue())) {
                    continue;
                }
                mm.code().ifPresent(code -> {
                    for (java.lang.classfile.CodeElement el : code) {
                        if (el instanceof java.lang.classfile.instruction.LookupSwitchInstruction ls) {
                            for (java.lang.classfile.instruction.SwitchCase sc : ls.cases()) {
                                bytecodeCases.add(sc.caseValue());
                            }
                        } else if (el instanceof java.lang.classfile.instruction.TableSwitchInstruction ts) {
                            for (java.lang.classfile.instruction.SwitchCase sc : ts.cases()) {
                                bytecodeCases.add(sc.caseValue());
                            }
                        }
                    }
                });
            }
            check(bytecodeCases.equals(adapterServerCases),
                "Mc264Adapter.onServerCommand bytecode switch cases " + bytecodeCases
                    + " match source scan " + adapterServerCases);
        }

        for (Map.Entry<Integer, String> e : cmdNameByOp.entrySet()) {
            int op = e.getKey();
            String name = e.getValue();
            boolean handled;
            String domainLabel;
            if (op == HostAbi.CMD_WRAP) {
                domainLabel = "Shared";
                handled = serverHandled.contains(op) && clientHandled.contains(op);
            } else {
                long bit = 1L << op;
                if ((HostAbi.CMD_DOMAIN_SHARED_MASK & bit) != 0L) {
                    domainLabel = "Shared";
                    handled = serverHandled.contains(op) && clientHandled.contains(op);
                } else if ((HostAbi.CMD_DOMAIN_CLIENT_MASK & bit) != 0L) {
                    domainLabel = "Client";
                    handled = clientHandled.contains(op);
                } else if ((HostAbi.CMD_DOMAIN_SERVER_MASK & bit) != 0L) {
                    domainLabel = "Server";
                    handled = serverHandled.contains(op);
                } else {
                    throw new AssertionError("FAIL: command " + name + " (opcode " + op + ") missing from CMD_DOMAIN_*_MASK");
                }
            }
            boolean wired = HostAbi.isCmdWired(op);
            check(wired == handled,
                "command wiring drift for " + name + " (opcode " + op + ", domain " + domainLabel + "): schema="
                    + (wired ? "Wired" : "SimOnly") + " actual="
                    + (handled ? "handled" : "unhandled"));
        }
    }
    private static void testChunkIngestEncoderAndQueue() throws Exception {
        FfmNativeBackend backend = new FfmNativeBackend();
        ChunkIngestBridge.SectionEncoder enc = new ChunkIngestBridge.SectionEncoder();
        ChunkIngestBridge.SectionRecord rec = ChunkIngestBridge.SectionRecord.preallocated();
        short[] states = new short[ChunkIngestBridge.SECTION_VOLUME];
        short[] unpacked = new short[ChunkIngestBridge.SECTION_VOLUME];

        // uniformNibble checks.
        byte[] nib = new byte[ChunkIngestBridge.LIGHT_ARRAY_BYTES];
        check(ChunkIngestBridge.uniformNibble(nib, nib.length) == 0, "uniformNibble all-zero");
        java.util.Arrays.fill(nib, (byte) 0xFF);
        check(ChunkIngestBridge.uniformNibble(nib, nib.length) == 15, "uniformNibble all-15");
        java.util.Arrays.fill(nib, (byte) 0x77);
        check(ChunkIngestBridge.uniformNibble(nib, 128) == 7, "uniformNibble slice all-7");
        nib[0] = (byte) 0x78;
        check(ChunkIngestBridge.uniformNibble(nib, nib.length) == -1, "uniformNibble split nibble");
        nib[0] = (byte) 0x77;
        nib[2047] = (byte) 0x66;
        check(ChunkIngestBridge.uniformNibble(nib, nib.length) == -1, "uniformNibble tail mismatch");
        check(ChunkIngestBridge.uniformNibble(null, 0) == -1, "uniformNibble null");

        // SectionEncoder round-trips across UNIFORM, INDIRECT (bpe 1..8), and DIRECT (bpe 16).
        OffHeapRegion ring = ChunkIngestBridge.allocateRing(backend, 65536L);
        byte[] sky = new byte[ChunkIngestBridge.LIGHT_ARRAY_BYTES];
        byte[] blk = new byte[ChunkIngestBridge.LIGHT_ARRAY_BYTES];
        int[] biomes = new int[ChunkIngestBridge.BIOME_COUNT];
        for (int i = 0; i < sky.length; i++) {
            sky[i] = (byte) ((i * 3) & 0xFF);
            blk[i] = (byte) ((i * 5 + 1) & 0xFF);
        }
        for (int by = 0; by < 4; by++) {
            for (int bz = 0; bz < 4; bz++) {
                for (int bx = 0; bx < 4; bx++) {
                    biomes[(by << 4) | (bz << 2) | bx] = 100 + by * 16 + bz * 4 + bx;
                }
            }
        }

        // Uniform high u16 state (0xFEDC) + uniform light fills + biomes.
        java.util.Arrays.fill(states, (short) 0xFEDC);
        check(enc.encodeAndWriteIfFits(ring, -1, 2, -4, -3, 1, false, states, 15, 3, null, null, biomes),
            "encode uniform high u16");
        check(ChunkIngestBridge.readSection(ring, rec), "read uniform high u16");
        check(rec.opMode == ChunkIngestBridge.OP_UNIFORM && rec.bpe == 0, "uniform opMode/bpe");
        check(rec.dim == -1 && rec.sx == 2 && rec.sy == -4 && rec.sz == -3, "uniform coords");
        check(!rec.hasSkyArray() && rec.skyFill() == 15 && !rec.hasBlockArray() && rec.blockFill() == 3,
            "uniform light fills");
        check(rec.hasBiomes64() && java.util.Arrays.equals(rec.biomes, biomes), "uniform biomes round-trip");
        check(ChunkIngestBridge.unpackStates(rec, unpacked) == ChunkIngestBridge.SECTION_VOLUME, "uniform non-air count");
        check(java.util.Arrays.equals(states, unpacked), "uniform states round-trip");

        // Indirect paletted across bpe boundaries (2->1, 3->2, 5->3, 16->4, 17->5, 256->8).
        int[] palCounts = { 2, 3, 5, 16, 17, 256 };
        int[] expectedBpe = { 1, 2, 3, 4, 5, 8 };
        for (int c = 0; c < palCounts.length; c++) {
            int n = palCounts[c];
            for (int i = 0; i < states.length; i++) {
                int p = i % n;
                states[i] = (short) (p == 0 ? 0 : (0x8000 + p * 7));
            }
            check(enc.encodeAndWriteIfFits(ring, 0, c, 1, -c, 10 + c, c == 0, states, 0, 0, sky, blk, biomes),
                "encode indirect n=" + n);
            check(ChunkIngestBridge.readSection(ring, rec), "read indirect n=" + n);
            check(rec.opMode == ChunkIngestBridge.OP_INDIRECT_PALETTED && rec.bpe == expectedBpe[c],
                "indirect opMode/bpe n=" + n + " got bpe=" + rec.bpe);
            check(rec.paletteLen == n && rec.isPlayerEdit() == (c == 0), "indirect paletteLen/playerEdit n=" + n);
            check(rec.hasSkyArray() && java.util.Arrays.equals(rec.skyLight, sky), "indirect sky n=" + n);
            check(rec.hasBlockArray() && java.util.Arrays.equals(rec.blockLight, blk), "indirect blk n=" + n);
            ChunkIngestBridge.unpackStates(rec, unpacked);
            check(java.util.Arrays.equals(states, unpacked), "indirect states round-trip n=" + n);
        }

        // Direct global (257 and 300 distinct states, including 0xFFFF).
        for (int n : new int[] { 257, 300 }) {
            for (int i = 0; i < states.length; i++) {
                int p = i % n;
                states[i] = (short) (p == n - 1 ? 0xFFFF : p * 13);
            }
            check(enc.encodeAndWriteIfFits(ring, 1, 0, 5, 0, 50 + n, true, states, 12, 0, null, blk, biomes),
                "encode direct n=" + n);
            check(ChunkIngestBridge.readSection(ring, rec), "read direct n=" + n);
            check(rec.opMode == ChunkIngestBridge.OP_DIRECT_GLOBAL && rec.bpe == 16 && rec.longCount == 1024,
                "direct opMode/bpe/longCount n=" + n);
            ChunkIngestBridge.unpackStates(rec, unpacked);
            check(java.util.Arrays.equals(states, unpacked), "direct states round-trip n=" + n);
        }
        check(ChunkIngestBridge.dropped(ring) == 0L, "zero drops on encoder round-trips");

        // hasSpace wrap-around and full-ring backpressure without incrementing dropped.
        // A uniform record without optional arrays is 32 + 8 = 40 bytes.
        OffHeapRegion tiny = ChunkIngestBridge.allocateRing(backend, 128L);
        check(!ChunkIngestBridge.hasSpace(tiny, 136), "hasSpace rejects record larger than cap");
        check(ChunkIngestBridge.hasSpace(tiny, 40), "hasSpace empty ring");
        ChunkIngestQueue q = new ChunkIngestQueue(64, 16);
        check(q.enqueueColumnLoad(0, 3, 4, -2, 2), "enqueue 5-section column");
        check(q.pendingSectionCount() == 5 && q.loadedColumnCount() == 1, "5 pending sections, 1 loaded column");
        // Ignore out-of-range padding section and unknown column; deduplicate in-range section.
        check(!q.enqueueSection(0, 3, -3, 4, false), "ignore below minSy");
        check(!q.enqueueSection(0, 3, 3, 4, false), "ignore above maxSy");
        check(!q.enqueueSection(0, 99, 0, 99, true), "ignore unloaded column");
        check(q.enqueueSection(0, 3, 0, 4, false), "dedup bulk section");
        check(q.pendingSectionCount() == 5, "dedup keeps count 5");
        // Promote sy=2 to priority via playerEdit=true.
        check(q.enqueueSection(0, 3, 2, 4, true), "promote priority section");
        check(q.pendingSectionCount() == 5, "promotion keeps count 5");

        ChunkIngestQueue.SectionWriter uniformWriter = (r, dim, sx, sy, sz, gen, edit) ->
            enc.writeUniformIfFits(r, dim, sx, sy, sz, gen, edit, sy + 100, 15, 0, null, null, null)
                ? ChunkIngestQueue.WriteOutcome.WRITTEN
                : ChunkIngestQueue.WriteOutcome.RING_FULL;

        // 128 B ring fits 3 x 40 B = 120 B; 4th section must stay queued with dropped == 0.
        int w1 = q.drain(tiny, 16, 16, uniformWriter);
        check(w1 == 3, "first drain wrote 3 of 5 sections, got " + w1);
        check(q.pendingSectionCount() == 2, "2 sections remain queued after ring-full");
        check(q.emittedColumnCount() == 1, "column marked emitted");
        check(ChunkIngestBridge.dropped(tiny) == 0L, "ring-full backpressure does not increment dropped");

        // Verify priority section sy=2 came out first with FLAG_PLAYER_EDIT, followed by -2, -1.
        check(ChunkIngestBridge.readSection(tiny, rec) && rec.sy == 2 && rec.isPlayerEdit(), "priority sy=2 first");
        check(ChunkIngestBridge.readSection(tiny, rec) && rec.sy == -2 && !rec.isPlayerEdit(), "bulk sy=-2 second");
        check(ChunkIngestBridge.readSection(tiny, rec) && rec.sy == -1 && !rec.isPlayerEdit(), "bulk sy=-1 third");
        check(!ChunkIngestBridge.readSection(tiny, rec), "tiny ring empty after 3 reads");

        // Now head=120 (8 B tail left), so next 40 B record wraps to offset 0 and drains remaining 2 (sy=0, 1).
        int w2 = q.drain(tiny, 16, 16, uniformWriter);
        check(w2 == 2 && q.isIdle(), "second drain writes remaining 2 sections across wrap");
        check(ChunkIngestBridge.readSection(tiny, rec) && rec.sy == 0, "wrapped sy=0");
        check(ChunkIngestBridge.readSection(tiny, rec) && rec.sy == 1, "wrapped sy=1");
        check(ChunkIngestBridge.dropped(tiny) == 0L, "zero drops across wrap");

        // Unload before emit cancels pending sections without queueing OP_UNLOAD_COLUMN.
        check(q.enqueueColumnLoad(0, 7, 8, 0, 1), "enqueue unemitted column");
        q.enqueueColumnUnload(0, 7, 8);
        check(q.pendingSectionCount() == 0 && q.pendingUnloadCount() == 0, "unemitted unload emits nothing");

        // Unload then reload an emitted column: OP_UNLOAD_COLUMN must drain strictly before new loads.
        q.enqueueColumnUnload(0, 3, 4);
        check(q.pendingUnloadCount() == 1 && q.emittedColumnCount() == 0, "emitted unload queued");
        check(q.enqueueColumnLoad(0, 3, 4, 0, 0), "reload column before drain");
        // Fill ring so unload cannot fit; verify load does not jump ahead of unload.
        ChunkIngestBridge.resetRing(tiny);
        check(enc.writeUniformIfFits(tiny, 0, 0, 0, 0, 1, false, 1, 0, 0, null, null, null), "fill 1");
        check(enc.writeUniformIfFits(tiny, 0, 0, 0, 0, 2, false, 1, 0, 0, null, null, null), "fill 2");
        check(enc.writeUniformIfFits(tiny, 0, 0, 0, 0, 3, false, 1, 0, 0, null, null, null), "fill 3");
        check(q.drain(tiny, 16, 16, uniformWriter) == 0, "blocked unload prevents load from jumping ahead");
        check(q.pendingUnloadCount() == 1 && q.pendingSectionCount() == 1, "both unload and load retained");
        ChunkIngestBridge.resetRing(tiny);
        check(q.drain(tiny, 16, 16, uniformWriter) == 2, "unload + reload both drained");
        check(ChunkIngestBridge.readSection(tiny, rec)
            && rec.opMode == ChunkIngestBridge.OP_UNLOAD_COLUMN && rec.sx == 3 && rec.sy == 0 && rec.sz == 4,
            "OP_UNLOAD_COLUMN emitted before reload");
        check(ChunkIngestBridge.readSection(tiny, rec)
            && rec.opMode == ChunkIngestBridge.OP_UNIFORM && rec.sx == 3 && rec.sy == 0 && rec.sz == 4,
            "reloaded section emitted after OP_UNLOAD_COLUMN");

        // pruneColumns affects only the requested dimension.
        ChunkIngestBridge.resetRing(tiny);
        check(q.enqueueColumnLoad(-1, 1, 1, 0, 0), "enqueue nether column");
        check(q.drain(tiny, 16, 16, uniformWriter) == 1, "drain nether column");
        check(ChunkIngestBridge.readSection(tiny, rec) && rec.dim == -1, "read nether column");
        check(q.pruneColumns(0, (cx, cz) -> false) == 1, "prune overworld column only");
        check(q.loadedColumnCount() == 1 && q.pendingUnloadCount() == 1, "nether column kept, overworld unload queued");

        // unloadAllTracked preserves existing pending unloads and adds remaining emitted columns.
        check(q.enqueueColumnLoad(-1, 2, 2, 0, 1), "enqueue unemitted nether column");
        q.unloadAllTracked();
        check(q.loadedColumnCount() == 0 && q.emittedColumnCount() == 0
            && q.pendingSectionCount() == 0 && q.pendingUnloadCount() == 2,
            "unloadAllTracked clears pending loads and queues all emitted unloads");
        ChunkIngestBridge.resetRing(tiny);
        check(q.drainUnloadsOnly(tiny, 16) == 2 && q.isIdle(), "drainUnloadsOnly drains both unloads");

        // Bounded overflow tracking and reset.
        ChunkIngestQueue bounded = new ChunkIngestQueue(2, 1);
        check(!bounded.enqueueColumnLoad(0, 0, 0, 0, 3), "bounded queue reports overflow");
        check(bounded.pendingSectionCount() == 2 && bounded.overflowedSections() == 2L, "bounded queue cap enforced");
        bounded.reset();
        check(bounded.isIdle() && bounded.loadedColumnCount() == 0 && bounded.emittedColumnCount() == 0, "reset clears all");

        // Default caps cover full vanilla RD 32 (65 * 65 * 24 = 101,400 sections) and match world_mirror.MAX_SECTIONS.
        check(ChunkIngestQueue.DEFAULT_MAX_PENDING_SECTIONS == 131_072, "default max pending sections == 131,072");
        check(ChunkIngestQueue.DEFAULT_MAX_MIRROR_SECTIONS == 131_072, "default max mirror sections == 131,072");

        // Mirror budget: fill to cap, move away until start area is evicted, move back with NO block edits,
        // and verify every start-area section is re-sent and readable again without ever exceeding the cap.
        OffHeapRegion budgetRing = ChunkIngestBridge.allocateRing(backend, 65_536L);
        ChunkIngestQueue bq = new ChunkIngestQueue(128, 32, 4); // 2 columns of 2 sections each
        ChunkIngestQueue.SectionWriter stateByCoordWriter = (r, dim, sx, sy, sz, gen, edit) -> {
            int stateId = 1000 + (dim == -1 ? 5000 : 0) + sx * 10 + sy;
            return enc.writeUniformIfFits(r, dim, sx, sy, sz, gen, edit, stateId, 15, 0, null, null, null)
                ? ChunkIngestQueue.WriteOutcome.WRITTEN
                : ChunkIngestQueue.WriteOutcome.RING_FULL;
        };
        java.util.HashMap<ChunkIngestQueue.SectionKey, Integer> mirrorView = new java.util.HashMap<>();
        Runnable applyBudgetRing = () -> {
            while (ChunkIngestBridge.readSection(budgetRing, rec)) {
                if (rec.opMode == ChunkIngestBridge.OP_UNLOAD_COLUMN) {
                    int ud = rec.dim;
                    int ux = rec.sx;
                    int uz = rec.sz;
                    mirrorView.keySet().removeIf(k -> k.dim() == ud && k.sx() == ux && k.sz() == uz);
                } else {
                    check(rec.opMode == ChunkIngestBridge.OP_UNIFORM, "budget record is uniform");
                    mirrorView.put(
                        new ChunkIngestQueue.SectionKey(rec.dim, rec.sx, rec.sy, rec.sz),
                        rec.palette[0] & 0xFFFF
                    );
                    check(mirrorView.size() <= 4, "mirror never exceeds 4-section cap (got " + mirrorView.size() + ")");
                }
            }
        };

        check(bq.enqueueColumnLoad(0, 0, 0, 0, 1), "budget enqueue A(0,0)");
        check(bq.enqueueColumnLoad(0, 1, 0, 0, 1), "budget enqueue B(1,0)");
        check(!bq.needsAnchors(), "below/at budget needs no anchors");
        check(bq.drain(budgetRing, 32, 32, java.util.List.of(new ChunkIngestQueue.Anchor(0, 0, 0)), stateByCoordWriter) == 4,
            "budget drains A and B");
        applyBudgetRing.run();
        check(bq.emittedColumnCount() == 2 && bq.emittedSectionCount() == 4 && bq.deferredColumnCount() == 0,
            "budget holds A and B (4 sections)");
        check(Integer.valueOf(1000).equals(mirrorView.get(new ChunkIngestQueue.SectionKey(0, 0, 0, 0)))
            && Integer.valueOf(1011).equals(mirrorView.get(new ChunkIngestQueue.SectionKey(0, 1, 1, 0))),
            "start area A and B readable");

        // Farther incoming column E(500,0) is deferred without evicting A or B.
        check(bq.enqueueColumnLoad(0, 500, 0, 0, 1), "budget enqueue far E(500,0)");
        check(bq.needsAnchors(), "over budget requests anchors");
        check(bq.drain(budgetRing, 32, 32, java.util.List.of(new ChunkIngestQueue.Anchor(0, 0, 0)), stateByCoordWriter) == 0,
            "far column E deferred without writes");
        check(bq.deferredColumnCount() == 1 && bq.evictedColumns() == 0L && bq.deferredEvents() == 1L,
            "far column E tracked as deferred");
        check(bq.enqueueSection(0, 500, 0, 0, true) && bq.pendingSectionCount() == 0,
            "edit on deferred column stays coalesced until re-admission");

        // Player moves to (100,0) and loads C(100,0) and D(101,0): A and B are unloaded ahead of C and D.
        check(bq.enqueueColumnLoad(0, 100, 0, 0, 1), "budget enqueue C(100,0)");
        check(bq.enqueueColumnLoad(0, 101, 0, 0, 1), "budget enqueue D(101,0)");
        check(bq.drain(budgetRing, 32, 32, java.util.List.of(new ChunkIngestQueue.Anchor(0, 100, 0)), stateByCoordWriter) == 6,
            "budget writes 2 unloads + 4 sections for C and D");
        applyBudgetRing.run();
        check(bq.evictedColumns() == 2L && bq.deferredColumnCount() == 3 && bq.emittedSectionCount() == 4,
            "A and B evicted to deferred alongside E");
        check(!mirrorView.containsKey(new ChunkIngestQueue.SectionKey(0, 0, 0, 0))
            && !mirrorView.containsKey(new ChunkIngestQueue.SectionKey(0, 1, 0, 0)),
            "start area A and B evicted after moving away");
        check(Integer.valueOf(2000).equals(mirrorView.get(new ChunkIngestQueue.SectionKey(0, 100, 0, 0)))
            && Integer.valueOf(2011).equals(mirrorView.get(new ChunkIngestQueue.SectionKey(0, 101, 1, 0))),
            "destination C and D readable");

        // Player moves back to (0,0) with NO block changes and NO new enqueueColumnLoad: A and B are re-sent.
        check(bq.drain(budgetRing, 32, 32, java.util.List.of(new ChunkIngestQueue.Anchor(0, 0, 0)), stateByCoordWriter) == 6,
            "returning player re-sends A and B after unloading C and D");
        applyBudgetRing.run();
        check(Integer.valueOf(1000).equals(mirrorView.get(new ChunkIngestQueue.SectionKey(0, 0, 0, 0)))
            && Integer.valueOf(1001).equals(mirrorView.get(new ChunkIngestQueue.SectionKey(0, 0, 1, 0)))
            && Integer.valueOf(1010).equals(mirrorView.get(new ChunkIngestQueue.SectionKey(0, 1, 0, 0)))
            && Integer.valueOf(1011).equals(mirrorView.get(new ChunkIngestQueue.SectionKey(0, 1, 1, 0))),
            "start area A and B readable again on return with zero block changes");
        check(!mirrorView.containsKey(new ChunkIngestQueue.SectionKey(0, 100, 0, 0))
            && !mirrorView.containsKey(new ChunkIngestQueue.SectionKey(0, 101, 0, 0)),
            "far C and D evicted on return");

        // Cross-dimension teleport to Nether (-1, 0, 0) evicts Overworld column first.
        check(bq.enqueueColumnLoad(-1, 0, 0, 0, 1), "budget enqueue Nether N(0,0)");
        check(bq.drain(budgetRing, 32, 32, java.util.List.of(new ChunkIngestQueue.Anchor(-1, 0, 0)), stateByCoordWriter) == 3,
            "Nether load evicts 1 Overworld column and writes 2 sections");
        applyBudgetRing.run();
        check(Integer.valueOf(6000).equals(mirrorView.get(new ChunkIngestQueue.SectionKey(-1, 0, 0, 0)))
            && Integer.valueOf(6001).equals(mirrorView.get(new ChunkIngestQueue.SectionKey(-1, 0, 1, 0))),
            "Nether section readable after cross-dim eviction");

        // Unloading Nether frees room so the evicted start-area column is re-admitted without evicting.
        long evBefore = bq.evictedColumns();
        bq.enqueueColumnUnload(-1, 0, 0);
        check(bq.drain(budgetRing, 32, 32, java.util.List.of(new ChunkIngestQueue.Anchor(0, 0, 0)), stateByCoordWriter) == 3,
            "unloading Nether frees room and re-admits closest deferred Overworld column");
        applyBudgetRing.run();
        check(bq.evictedColumns() == evBefore && bq.emittedSectionCount() == 4, "no extra eviction when room freed");
        check(mirrorView.containsKey(new ChunkIngestQueue.SectionKey(0, 0, 0, 0))
            && mirrorView.containsKey(new ChunkIngestQueue.SectionKey(0, 1, 0, 0)),
            "both A and B restored once Nether unloads");

        // Pending-queue burst overflow of a new column still reports overflow and re-queues once drained.
        ChunkIngestQueue burst = new ChunkIngestQueue(2, 8, 8);
        check(burst.enqueueColumnLoad(0, 0, 0, 0, 1), "burst enqueue col 0");
        check(!burst.enqueueColumnLoad(0, 1, 0, 0, 1), "burst col 1 reports pending overflow");
        check(burst.overflowedSections() == 2L && burst.deferredColumnCount() == 1, "overflowed col 1 held in deferred");
        check(burst.drain(budgetRing, 8, 8, uniformWriter) == 2, "burst drains col 0");
        check(burst.drain(budgetRing, 8, 8, uniformWriter) == 2, "burst re-admits and drains overflowed col 1");
        check(burst.deferredColumnCount() == 0 && burst.emittedColumnCount() == 2, "burst both columns emitted");

        // writeColumnNow writes directly under drainLock, flushes a pending unload for the same
        // column first, drops written sections from pending queues, and returns false on RING_FULL.
        ChunkIngestQueue syncQ = new ChunkIngestQueue(64, 16, 64);
        OffHeapRegion syncRing = ChunkIngestBridge.allocateRing(backend, 4096L);
        check(syncQ.enqueueColumnLoad(0, -3, 7, 0, 1), "syncQ enqueue (-3, 7)");
        check(syncQ.writeColumnNow(syncRing, 0, -3, 7, 0, 1, uniformWriter), "writeColumnNow succeeds");
        check(syncQ.pendingSectionCount() == 0 && syncQ.emittedColumnCount() == 1,
            "writeColumnNow clears pending sections and marks column emitted");
        syncQ.enqueueColumnUnload(0, -3, 7);
        check(syncQ.pendingUnloadCount() == 1, "syncQ queues unload for (-3, 7)");
        check(syncQ.enqueueColumnLoad(0, -3, 7, 0, 1), "syncQ re-enqueues (-3, 7)");
        check(syncQ.writeColumnNow(syncRing, 0, -3, 7, 0, 1, uniformWriter),
            "writeColumnNow drains prior unload before writing sections");
        check(syncQ.pendingUnloadCount() == 0 && syncQ.pendingSectionCount() == 0,
            "syncQ unload and pending sections both cleared");
        // Return false immediately when the ring refuses a section, leaving unwritten section queued.
        check(syncQ.enqueueColumnLoad(0, 0, 0, 0, 2), "syncQ enqueue (0, 0)");
        ChunkIngestQueue.SectionWriter failAtSy1 = (r, d, sx, sy, sz, gen, pe) ->
            sy == 1 ? ChunkIngestQueue.WriteOutcome.RING_FULL : uniformWriter.write(r, d, sx, sy, sz, gen, pe);
        check(!syncQ.writeColumnNow(syncRing, 0, 0, 0, 0, 2, failAtSy1),
            "writeColumnNow returns false on RING_FULL");
        check(syncQ.pendingSectionCount() == 2, "writeColumnNow keeps unwritten sections queued on RING_FULL");

        // #361: reason flags (bits 13..15), COLUMN_END, transient load+unload preservation, and flushAndUnloadColumn.
        OffHeapRegion fRing = ChunkIngestBridge.allocateRing(backend, 16384L);
        ChunkIngestQueue fq = new ChunkIngestQueue(256, 128, 256);
        ChunkIngestQueue.FlaggedSectionWriter flaggedWriter = (r, d, sx, sy, sz, gen, pe, extra) ->
            enc.writeUniformIfFits(r, d, sx, sy, sz, gen, pe, sy + 200, 15, 0, null, null, null, extra)
                ? ChunkIngestQueue.WriteOutcome.WRITTEN
                : ChunkIngestQueue.WriteOutcome.RING_FULL;
        check(!fq.enqueueColumnBiomes(0, 50, 50, 0, 1), "enqueueColumnBiomes ignores unloaded column");
        check(fq.enqueueColumnLoad(0, 1, 1, 0, 2), "fq load (1,1)");
        check(fq.drainFlagged(fRing, 16, 16, List.of(), flaggedWriter) == 3, "fq drains 3 sections");
        check(ChunkIngestBridge.readSection(fRing, rec) && rec.sy == 0 && !rec.isColumnEnd(), "sy=0 not COLUMN_END");
        check(ChunkIngestBridge.readSection(fRing, rec) && rec.sy == 1 && !rec.isColumnEnd(), "sy=1 not COLUMN_END");
        check(ChunkIngestBridge.readSection(fRing, rec) && rec.sy == 2 && rec.isColumnEnd()
            && !rec.isReasonLightOnly() && !rec.isReasonBiomeOnly(), "sy=2 has COLUMN_END only");

        // Light-only, biome-only, light+biome coalesced, and block-edit dominance.
        check(fq.enqueueSection(0, 1, 0, 1, false, ChunkIngestQueue.REASON_LIGHT), "enqueue light sy=0");
        check(fq.enqueueSection(0, 1, 0, 1, false, ChunkIngestQueue.REASON_BIOME), "merge biome sy=0");
        check(fq.enqueueSection(0, 1, 1, 1, false, ChunkIngestQueue.REASON_LIGHT), "enqueue light sy=1");
        check(fq.enqueueSection(0, 1, 1, 1, true), "block edit dominates light sy=1");
        check(fq.enqueueColumnBiomes(0, 1, 1, 2, 2), "enqueueColumnBiomes sy=2");
        check(fq.drainFlagged(fRing, 16, 16, List.of(), flaggedWriter) == 3, "fq drains 3 tagged updates");
        check(ChunkIngestBridge.readSection(fRing, rec) && rec.sy == 1 && rec.isPlayerEdit()
            && !rec.isReasonLightOnly() && !rec.isReasonBiomeOnly(), "block edit clears light-only");
        check(ChunkIngestBridge.readSection(fRing, rec) && rec.sy == 0
            && rec.isReasonLightOnly() && rec.isReasonBiomeOnly() && !rec.isColumnEnd(), "sy=0 light+biome");
        check(ChunkIngestBridge.readSection(fRing, rec) && rec.sy == 2
            && !rec.isReasonLightOnly() && rec.isReasonBiomeOnly() && rec.isColumnEnd(), "sy=2 biome+COLUMN_END");

        // Same-tick load+unload with preserveTransient=true drains sections then OP_UNLOAD_COLUMN.
        check(fq.enqueueColumnLoad(0, 2, 2, 0, 1), "fq load transient (2,2)");
        fq.enqueueColumnUnload(0, 2, 2, true);
        check(fq.transientColumnCount() == 1 && fq.pendingSectionCount() == 2, "transient column preserved");
        check(fq.drainFlagged(fRing, 16, 16, List.of(), flaggedWriter) == 3, "transient drains 2 secs + unload");
        check(ChunkIngestBridge.readSection(fRing, rec) && rec.opMode == ChunkIngestBridge.OP_UNIFORM && rec.sy == 0, "tr sy=0");
        check(ChunkIngestBridge.readSection(fRing, rec) && rec.opMode == ChunkIngestBridge.OP_UNIFORM && rec.sy == 1 && rec.isColumnEnd(), "tr sy=1 end");
        check(ChunkIngestBridge.readSection(fRing, rec) && rec.opMode == ChunkIngestBridge.OP_UNLOAD_COLUMN && rec.sx == 2 && rec.sz == 2, "tr unload");
        check(fq.transientColumnCount() == 0 && fq.emittedColumnCount() == 1, "transient cleaned up");

        // flushAndUnloadColumn writes live pending sections + OP_UNLOAD_COLUMN synchronously.
        check(fq.enqueueColumnLoad(0, 3, 3, 0, 1), "fq load (3,3)");
        check(fq.flushAndUnloadColumn(fRing, 0, 3, 3, 0, 1, flaggedWriter), "flushAndUnloadColumn succeeds");
        check(ChunkIngestBridge.readSection(fRing, rec) && rec.sx == 3 && rec.sy == 0 && !rec.isColumnEnd(), "flush sy=0");
        check(ChunkIngestBridge.readSection(fRing, rec) && rec.sx == 3 && rec.sy == 1 && rec.isColumnEnd(), "flush sy=1 end");
        check(ChunkIngestBridge.readSection(fRing, rec) && rec.opMode == ChunkIngestBridge.OP_UNLOAD_COLUMN && rec.sx == 3, "flush unload");
        check(!fq.hasPendingColumnSections(0, 3, 3) && fq.pendingUnloadCount() == 0, "flush leaves no ghost");

        // flushAndUnloadColumn partial RING_FULL still queues OP_UNLOAD_COLUMN for written sections.
        check(fq.enqueueColumnLoad(0, 4, 4, 0, 1), "fq load (4,4)");
        ChunkIngestQueue.FlaggedSectionWriter failSecond = (r, d, sx, sy, sz, gen, pe, extra) ->
            sy == 1 ? ChunkIngestQueue.WriteOutcome.RING_FULL : flaggedWriter.write(r, d, sx, sy, sz, gen, pe, extra);
        check(!fq.flushAndUnloadColumn(fRing, 0, 4, 4, 0, 1, failSecond), "partial flush returns false");
        check(fq.pendingUnloadCount() == 1 && !fq.hasPendingColumnSections(0, 4, 4), "partial flush queues unload");
        check(ChunkIngestBridge.readSection(fRing, rec) && rec.sx == 4 && rec.sy == 0, "partial flush wrote sy=0");
        check(fq.drainUnloadsOnly(fRing, 8) == 1, "partial flush unload drains");
        check(ChunkIngestBridge.readSection(fRing, rec) && rec.opMode == ChunkIngestBridge.OP_UNLOAD_COLUMN && rec.sx == 4, "partial unload rec");

        // 64-column transient preservation bound.
        ChunkIngestQueue capQ = new ChunkIngestQueue(512, 256, 512);
        for (int i = 0; i < 70; i++) {
            capQ.enqueueColumnLoad(0, i, 0, 0, 0);
            capQ.enqueueColumnUnload(0, i, 0, true);
        }
        check(capQ.transientColumnCount() == ChunkIngestQueue.DEFAULT_MAX_TRANSIENT_COLUMNS,
            "transientColumnCount capped at 64");

        // HostCoreRuntime publishes HF_MAIN_CHUNK_BUF_ADDR and reads queued records back.
        Path tmp = Files.createTempDirectory("marrow-chunk-ingest-test-");
        HostCoreRuntime rt = new HostCoreRuntime(backend, tmp, HostAbi.MC_26_4_1, true, false, false);
        try {
            OffHeapRegion rtRing = rt.chunkIngestRing();
            check(rt.hostFrame().loadLongAcquire(HostAbi.HF_MAIN_CHUNK_BUF_ADDR) == rtRing.address(),
                "HF_MAIN_CHUNK_BUF_ADDR published");
            q.enqueueColumnLoad(0, -1, 2, 4, 4);
            check(q.drain(rtRing, 8, 8, uniformWriter) == 1, "drain into HostCoreRuntime ring");
            check(rt.readChunkSection(rec) && rec.sx == -1 && rec.sy == 4 && rec.sz == 2,
                "HostCoreRuntime.readChunkSection matches drained record");
        } finally {
            rt.shutdown();
            Files.walk(tmp).sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (java.io.IOException ignored) {}
            });
        }
    }

    private static void testHudAndBlockChangeMirrors() throws Exception {
        check("marrow.hud_mirror_ring".equals(HostCoreRuntime.CFG_HUD_MIRROR_RING), "hud mirror config key");
        check(HostCoreRuntime.HUD_MIRROR_RING_CAPACITY == 128L * 1024L, "hud mirror ring capacity is 128 KiB");
        check("marrow.block_change_ring".equals(HostCoreRuntime.CFG_BLOCK_CHANGE_RING), "block change config key");
        check(HostCoreRuntime.BLOCK_CHANGE_RING_CAPACITY == 256L * 1024L, "block change ring capacity is 256 KiB");
        check(HudBridgeCodec.MHD1_MAX_RECORD_BYTES == 16652, "MHD1_MAX_RECORD_BYTES == 16652");
        check(HudBridgeCodec.MBC1_CHANGE_BYTES == 36, "MBC1_CHANGE_BYTES == 36");

        // UTF-8 boundary truncation never splits a 3-byte sequence ("a" + U+2603 + "b").
        byte[] sample = "a\u2603b".getBytes(StandardCharsets.UTF_8);
        check(sample.length == 5, "sample UTF-8 len 5");
        check(HudBridgeCodec.utf8TruncateLen(sample, 4) == 4, "utf8TruncateLen keeps full U+2603");
        check(HudBridgeCodec.utf8TruncateLen(sample, 3) == 1, "utf8TruncateLen drops split U+2603 at 3");
        check(HudBridgeCodec.utf8TruncateLen(sample, 2) == 1, "utf8TruncateLen drops split U+2603 at 2");
        check(HudBridgeCodec.utf8TruncateLen(sample, 0) == 0, "utf8TruncateLen 0");

        // Message encoding zeroes sender UUID for non-chat kinds and clamps oversized UTF-8.
        byte[] buf = new byte[HudBridgeCodec.MHD1_MAX_RECORD_BYTES];
        int mn = HudBridgeCodec.encodeMessage(buf, 0, 7L, HudBridgeCodec.MSG_KIND_SYSTEM, 0x11L, 0x22L, "hi");
        check(mn == 42, "encodeMessage system len");
        ByteBuffer bb = ByteBuffer.wrap(buf, 0, mn).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        check(bb.getInt(0) == HudBridgeCodec.MHD1_MAGIC && bb.getInt(4) == HudBridgeCodec.MHD1_OP_MESSAGE, "MHD1 msg header");
        check(bb.getLong(8) == 7L && bb.getLong(16) == 0L && bb.getLong(24) == 0L, "system zeroes sender UUID");
        check(bb.getInt(32) == 2 && bb.get(36) == HudBridgeCodec.MSG_KIND_SYSTEM, "MHD1 msg len/kind");
        String manySnowmen = "\u2603".repeat(2000); // 6000 UTF-8 bytes -> 4095 (1365 * 3)
        int bigN = HudBridgeCodec.encodeMessage(buf, 0, 8L, HudBridgeCodec.MSG_KIND_CHAT, 1L, 2L, manySnowmen);
        check(bigN == 40 + 4095, "encodeMessage clamps on UTF-8 boundary to 4095, got " + (bigN - 40));
        check(HudBridgeCodec.encodeMessage(buf, 0, 0L, HudBridgeCodec.MSG_KIND_CHAT, 0L, 0L, "x") == 0, "seq 0 rejected");
        check(HudBridgeCodec.encodeMessage(buf, 0, 1L, HudBridgeCodec.MSG_KIND_COUNT, 0L, 0L, "x") == 0, "bad kind rejected");

        // Boss bar & sidebar snapshot encoding (clamping progress, capping counts).
        int bn = HudBridgeCodec.encodeBossBars(buf, 0, List.of(
            new HudBridgeCodec.BossBarEntry("Dragon", 1.5f, 5),
            new HudBridgeCodec.BossBarEntry("Wither", Float.NaN, 99)
        ));
        ByteBuffer bbb = ByteBuffer.wrap(buf, 0, bn).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        check(bbb.getInt(0) == HudBridgeCodec.MHD1_MAGIC && bbb.getInt(4) == HudBridgeCodec.MHD1_OP_BOSS_BARS, "MHD1 boss header");
        check(bbb.getInt(8) == 2 && bbb.getFloat(12) == 1.0f && bbb.get(16) == 5 && bbb.getShort(18) == 6, "boss bar 0 clamped");
        check(bbb.getFloat(26) == 0.0f && bbb.get(30) == 0 && bbb.getShort(32) == 6, "boss bar 1 NaN/color clamped");

        ArrayList<HudBridgeCodec.SidebarEntry> lines = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            lines.add(new HudBridgeCodec.SidebarEntry("L" + i, i == 0 ? 0 : 20 - i));
        }
        int sn = HudBridgeCodec.encodeSidebar(buf, 0, lines);
        ByteBuffer sbb = ByteBuffer.wrap(buf, 0, sn).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        check(sbb.getInt(4) == HudBridgeCodec.MHD1_OP_SIDEBAR && sbb.getInt(8) == 16, "sidebar capped at 16 lines");

        // HostCoreRuntime capability gating, dedicated-server gating, seq gap on full, and OP_CLEAR on disconnect.
        Path tmp = Files.createTempDirectory("marrow-hud-244-");
        try {
            HostCoreRuntime cli = new HostCoreRuntime(new FfmNativeBackend(), tmp.resolve("cli"), HostAbi.MC_26_4_1, true, false, false);
            try {
                check(!cli.isHudMirrorActive() && !cli.isWorldReadActive(), "caps inactive by default");
                check(cli.recordClientMessage(HudBridgeCodec.MSG_KIND_CHAT, 1L, 2L, "ignored") == 0L, "msg skipped without CAP_HUD");
                check(cli.recordBlockChange(0, 1, 2, 3, 4) == 0L, "block change skipped without CAP_WORLD_READ");
                check(cli.hudMirrorRingAddress() == 0L && cli.blockChangeRingAddress() == 0L, "rings stay unallocated when inactive");

                cli.hostFrame().putInt(HostCoreRuntime.HF_ACTIVE_CAPS_MASK, (int) (HostAbi.CAP_HUD | HostAbi.CAP_WORLD_READ));
                cli.syncHooksMask();
                check(cli.isHudMirrorActive() && cli.isWorldReadActive(), "caps active after syncHooksMask");
                check(cli.recordClientMessage(HudBridgeCodec.MSG_KIND_CHAT, 0xAAL, 0xBBL, "hello") == 1L, "msg seq 1");
                check(cli.recordBlockChange(-1, 10, 64, -5, 42) == 1L, "block change seq 1");

                DualSpscRing hr = DualSpscRing.attach(cli.hudMirrorRing());
                DualSpscRing br = DualSpscRing.attach(cli.blockChangeRing());
                byte[] pop = new byte[HudBridgeCodec.MHD1_MSG_MAX_BYTES];
                int p1 = hr.tryPop(pop);
                check(p1 == 45, "popped MHD1 message len 45, got " + p1);
                ByteBuffer pbb = ByteBuffer.wrap(pop, 0, p1).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                check(pbb.getLong(8) == 1L && pbb.getLong(16) == 0xAAL && pbb.getLong(24) == 0xBBL, "popped chat seq/sender");
                int bp1 = br.tryPop(pop);
                check(bp1 == 36, "popped MBC1 change len 36, got " + bp1);
                ByteBuffer bcbb = ByteBuffer.wrap(pop, 0, bp1).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                check(bcbb.getLong(8) == 1L && bcbb.getInt(16) == -1 && bcbb.getInt(20) == 10
                    && bcbb.getInt(24) == 64 && bcbb.getInt(28) == -5 && bcbb.getInt(32) == 42, "popped MBC1 fields");

                // Overflowing the 128 KiB HUD ring consumes seq numbers so the next record shows a gap.
                String filler = "x".repeat(4000);
                long lastSeq = 1L;
                for (int i = 0; i < 40; i++) {
                    lastSeq = cli.recordClientMessage(HudBridgeCodec.MSG_KIND_SYSTEM, 0L, 0L, filler);
                }
                check(lastSeq == 41L, "40 pushes advance seq to 41");
                long maxPopped = 0L;
                while (hr.tryPop(pop) > 0) {
                    maxPopped = ByteBuffer.wrap(pop, 8, 8).order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong();
                }
                check(maxPopped < 41L, "some records dropped when 128 KiB ring filled (maxPopped=" + maxPopped + ")");
                check(cli.recordClientMessage(HudBridgeCodec.MSG_KIND_SYSTEM, 0L, 0L, "after") == 42L, "post-overflow seq 42");
                check(hr.tryPop(pop) == 45, "post-overflow popped");
                long afterSeq = ByteBuffer.wrap(pop, 8, 8).order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong();
                check(afterSeq == 42L && afterSeq > maxPopped + 1L, "seq gap signals overflow");

                // onDisconnect drops unread records and writes OP_CLEAR while keeping seq monotonic.
                check(cli.recordClientMessage(HudBridgeCodec.MSG_KIND_TITLE, 0L, 0L, "stale") == 43L, "stale msg seq 43");
                check(cli.recordBlockChange(0, 0, 0, 0, 1) == 2L, "stale bc seq 2");
                cli.onDisconnect();
                check(hr.tryPop(pop) == 8 && ByteBuffer.wrap(pop, 0, 8).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(4) == HudBridgeCodec.MHD1_OP_CLEAR,
                    "onDisconnect emits MHD1_OP_CLEAR");
                check(hr.tryPop(pop) < 0, "no stale MHD1 record after clear");
                check(br.tryPop(pop) == 8 && ByteBuffer.wrap(pop, 0, 8).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(4) == HudBridgeCodec.MBC1_OP_CLEAR,
                    "onDisconnect emits MBC1_OP_CLEAR");
                check(br.tryPop(pop) < 0, "no stale MBC1 record after clear");
                check(cli.recordClientMessage(HudBridgeCodec.MSG_KIND_SYSTEM, 0L, 0L, "fresh") == 44L, "seq monotonic after disconnect");
                check(cli.recordBlockChange(0, 0, 0, 0, 2) == 3L, "bc seq monotonic after disconnect");
                while (hr.tryPop(pop) > 0) { }
                // CAP_INPUT_WRITE alone activates screen-editor mirror without enabling HUD chat mirror.
                cli.hostFrame().putInt(HostCoreRuntime.HF_ACTIVE_CAPS_MASK, (int) HostAbi.CAP_INPUT_WRITE);
                cli.syncHooksMask();
                check(!cli.isHudMirrorActive() && cli.isScreenEditorMirrorActive(), "CAP_INPUT_WRITE enables screen editor mirror only");
                check(cli.recordClientMessage(HudBridgeCodec.MSG_KIND_CHAT, 0L, 0L, "no") == 0L, "chat still gated on CAP_HUD");
                byte[] edRec = new byte[HudBridgeCodec.MHD1_SCREEN_EDITOR_BYTES];
                check(HudBridgeCodec.encodeScreenEditor(edRec, 0, HudBridgeCodec.SCREEN_EDITOR_SIGN, 5L, 1, 2, 3, false) == 32, "encode edRec");
                check(cli.publishScreenEditorRecord(edRec, 0, 32), "publishScreenEditorRecord with CAP_INPUT_WRITE");
                check(!cli.publishScreenEditorRecord(edRec, 0, 8), "publishScreenEditorRecord rejects wrong len");
                check(hr.tryPop(pop) == 32 && ByteBuffer.wrap(pop, 0, 32).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(4) == HudBridgeCodec.MHD1_OP_SCREEN_EDITOR,
                    "popped MHD1_OP_SCREEN_EDITOR");
                byte[] fakeMsg = edRec.clone();
                fakeMsg[4] = (byte) HudBridgeCodec.MHD1_OP_MESSAGE;
                check(!cli.publishScreenEditorRecord(fakeMsg, 0, 32), "publishScreenEditorRecord rejects non-editor op");
            } finally {
                cli.shutdown();
            }

            // Dedicated server never records HUD messages even if CAP_HUD bit is set, but records block changes.
            HostCoreRuntime srv = new HostCoreRuntime(new FfmNativeBackend(), tmp.resolve("srv"), HostAbi.MC_26_4_1, true, false, true);
            try {
                srv.hostFrame().putInt(HostCoreRuntime.HF_ACTIVE_CAPS_MASK, (int) (HostAbi.CAP_HUD | HostAbi.CAP_WORLD_READ));
                srv.syncHooksMask();
                check(!srv.isHudMirrorActive() && !srv.isScreenEditorMirrorActive(), "dedicated server HUD/editor mirror is false");
                byte[] srvEd = new byte[HudBridgeCodec.MHD1_SCREEN_EDITOR_BYTES];
                HudBridgeCodec.encodeScreenEditor(srvEd, 0, HudBridgeCodec.SCREEN_EDITOR_BOOK, 1L, 0, 0, 0, false);
                check(!srv.publishScreenEditorRecord(srvEd, 0, 32), "dedicated server skips screen editor record");
                check(srv.recordClientMessage(HudBridgeCodec.MSG_KIND_CHAT, 0L, 0L, "nope") == 0L, "dedicated server skips HUD msg");
                check(srv.isWorldReadActive() && srv.recordBlockChange(0, 2, 3, 4, 5) == 1L, "dedicated server records block change");
            } finally {
                srv.shutdown();
            }
        } finally {
            Files.deleteIfExists(tmp.resolve("cli"));
            Files.deleteIfExists(tmp.resolve("srv"));
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * Verifies {@link ClassFileHooker.Hook#exit} ({@link ClassFileHooker.Point#FINALLY}) runs on
     * every normal return and uncaught exception (preserving {@code this} and rethrowing the exact
     * exception), preserves inner typed {@code catch} handlers, is skipped when {@code HEAD_VETO}
     * returns early, and does not re-enter itself when the exit hook throws.
     */
    private static void testFinallyHookRunsOnReturnAndThrowNotVeto() throws Exception {
        boolean rejectedNonVoid = false;
        try {
            ClassFileHooker.Hook.exit("run", "(I)Z", "com/marrow/test/FinallySink", "bad", "()Z");
        } catch (IllegalArgumentException expected) {
            rejectedNonVoid = true;
        }
        check(rejectedNonVoid, "Hook.exit rejects non-void target descriptor");

        int pub = ClassFile.ACC_PUBLIC;
        int pubStatic = pub | ClassFile.ACC_STATIC;
        ClassDesc cdTarget = ClassDesc.ofInternalName("com/marrow/test/FinallyTarget");
        ClassDesc cdSink = ClassDesc.ofInternalName("com/marrow/test/FinallySink");
        ClassDesc cdIae = ClassDesc.ofInternalName("java/lang/IllegalArgumentException");
        ClassDesc cdIse = ClassDesc.ofInternalName("java/lang/IllegalStateException");
        ClassDesc cdUoe = ClassDesc.ofInternalName("java/lang/UnsupportedOperationException");
        ClassFile cf = ClassFile.of();

        byte[] sinkBytes = cf.build(cdSink, cb -> {
            cb.withFlags(pub);
            cb.withField("veto", ConstantDescs.CD_boolean, pubStatic);
            cb.withField("throwInExit", ConstantDescs.CD_boolean, pubStatic);
            cb.withField("beforeCount", ConstantDescs.CD_int, pubStatic);
            cb.withField("exitCount", ConstantDescs.CD_int, pubStatic);
            cb.withField("lastSelf", ConstantDescs.CD_Object, pubStatic);
            cb.withMethodBody("before", MethodTypeDesc.of(ConstantDescs.CD_boolean, cdTarget), pubStatic, c -> {
                c.getstatic(cdSink, "beforeCount", ConstantDescs.CD_int).iconst_1().iadd()
                    .putstatic(cdSink, "beforeCount", ConstantDescs.CD_int);
                c.getstatic(cdSink, "veto", ConstantDescs.CD_boolean).ireturn();
            });
            cb.withMethodBody("after", MethodTypeDesc.of(ConstantDescs.CD_void, cdTarget), pubStatic, c -> {
                c.getstatic(cdSink, "exitCount", ConstantDescs.CD_int).iconst_1().iadd()
                    .putstatic(cdSink, "exitCount", ConstantDescs.CD_int);
                c.aload(0).putstatic(cdSink, "lastSelf", ConstantDescs.CD_Object);
                java.lang.classfile.Label ok = c.newLabel();
                c.getstatic(cdSink, "throwInExit", ConstantDescs.CD_boolean).ifeq(ok);
                c.new_(cdUoe).dup().loadConstant("exit-boom")
                    .invokespecial(cdUoe, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String))
                    .athrow();
                c.labelBinding(ok).return_();
            });
        });

        // mode 0 -> return true; mode 1 -> early return false; mode 2 -> throw & catch IAE -> return true;
        // mode 3 -> throw uncaught ISE("body-boom").
        byte[] targetRaw = cf.build(cdTarget, cb -> {
            cb.withFlags(pub);
            cb.withField("bodyRuns", ConstantDescs.CD_int, pub);
            cb.withMethodBody("<init>", MethodTypeDesc.ofDescriptor("()V"), pub, c ->
                c.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", MethodTypeDesc.ofDescriptor("()V")).return_());
            cb.withMethodBody("run", MethodTypeDesc.ofDescriptor("(I)Z"), pub, c -> {
                c.aload(0).dup().getfield(cdTarget, "bodyRuns", ConstantDescs.CD_int).iconst_1().iadd()
                    .putfield(cdTarget, "bodyRuns", ConstantDescs.CD_int);
                java.lang.classfile.Label not1 = c.newLabel();
                java.lang.classfile.Label not2 = c.newLabel();
                java.lang.classfile.Label not3 = c.newLabel();
                c.iload(1).iconst_1().if_icmpne(not1);
                c.iconst_0().ireturn();
                c.labelBinding(not1);
                c.iload(1).iconst_2().if_icmpne(not2);
                java.lang.classfile.Label ts = c.newLabel();
                java.lang.classfile.Label te = c.newLabel();
                java.lang.classfile.Label th = c.newLabel();
                c.labelBinding(ts);
                c.new_(cdIae).dup().loadConstant("caught")
                    .invokespecial(cdIae, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String))
                    .athrow();
                c.labelBinding(te);
                c.labelBinding(th);
                c.pop().iconst_1().ireturn();
                c.exceptionCatch(ts, te, th, cdIae);
                c.labelBinding(not2);
                c.iload(1).iconst_3().if_icmpne(not3);
                c.new_(cdIse).dup().loadConstant("body-boom")
                    .invokespecial(cdIse, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String))
                    .athrow();
                c.labelBinding(not3);
                c.iconst_1().ireturn();
            });
        });

        Map<String, byte[]> map = new HashMap<>();
        map.put("com.marrow.test.FinallySink", sinkBytes);
        map.put("com.marrow.test.FinallyTarget", targetRaw);
        ClassHierarchyResolver resolver = resolverForByteMap(map);
        byte[] patched = ClassFileHooker.apply(targetRaw, List.of(
            ClassFileHooker.Hook.headVeto("run", "(I)Z",
                "com/marrow/test/FinallySink", "before", "(Lcom/marrow/test/FinallyTarget;)Z",
                ClassFileHooker.Arg.THIS),
            ClassFileHooker.Hook.exit("run", "(I)Z",
                "com/marrow/test/FinallySink", "after", "(Lcom/marrow/test/FinallyTarget;)V",
                ClassFileHooker.Arg.THIS)
        ), List.of(), resolver);
        check(patched != null && ClassFileHooker.verify(patched, resolver).isEmpty(),
            "synthetic FINALLY-patched class verifies cleanly");
        map.put("com.marrow.test.FinallyTarget", patched);

        ClassLoader cl = new ByteMapClassLoader(map, Mc264HooksTest.class.getClassLoader());
        Class<?> sinkCls = cl.loadClass("com.marrow.test.FinallySink");
        Class<?> tgtCls = cl.loadClass("com.marrow.test.FinallyTarget");
        Object tgt = tgtCls.getConstructor().newInstance();
        Method run = tgtCls.getMethod("run", int.class);

        // 1. HEAD_VETO returns early -> FINALLY does NOT run.
        sinkCls.getField("veto").setBoolean(null, true);
        check(Boolean.FALSE.equals(run.invoke(tgt, 0)), "FINALLY: veto returns false");
        check(sinkCls.getField("beforeCount").getInt(null) == 1
                && sinkCls.getField("exitCount").getInt(null) == 0
                && tgtCls.getField("bodyRuns").getInt(tgt) == 0,
            "FINALLY: skipped on HEAD_VETO early return");

        // 2. Normal return (mode 0) and early return (mode 1) -> FINALLY runs once each.
        sinkCls.getField("veto").setBoolean(null, false);
        check(Boolean.TRUE.equals(run.invoke(tgt, 0)), "FINALLY: mode 0 returns true");
        check(sinkCls.getField("exitCount").getInt(null) == 1
                && sinkCls.getField("lastSelf").get(null) == tgt,
            "FINALLY: ran once on normal return with this");
        check(Boolean.FALSE.equals(run.invoke(tgt, 1)), "FINALLY: mode 1 returns false");
        check(sinkCls.getField("exitCount").getInt(null) == 2,
            "FINALLY: ran once on early return");

        // 3. Internally caught exception (mode 2) -> inner catch wins, FINALLY runs once.
        check(Boolean.TRUE.equals(run.invoke(tgt, 2)), "FINALLY: mode 2 inner catch returns true");
        check(sinkCls.getField("exitCount").getInt(null) == 3,
            "FINALLY: ran once when inner catch handled exception");

        // 4. Uncaught exception (mode 3) -> FINALLY runs once and rethrows original exception.
        sinkCls.getField("lastSelf").set(null, null);
        Throwable caught = null;
        try {
            run.invoke(tgt, 3);
        } catch (java.lang.reflect.InvocationTargetException ite) {
            caught = ite.getCause();
        }
        check(caught instanceof IllegalStateException && "body-boom".equals(caught.getMessage()),
            "FINALLY: rethrows original uncaught exception");
        check(sinkCls.getField("exitCount").getInt(null) == 4
                && sinkCls.getField("lastSelf").get(null) == tgt,
            "FINALLY: ran once on uncaught exception with this");

        // 5. Exit hook throwing on normal return is NOT re-entered by catch-all.
        sinkCls.getField("throwInExit").setBoolean(null, true);
        Throwable exitCaught = null;
        try {
            run.invoke(tgt, 0);
        } catch (java.lang.reflect.InvocationTargetException ite) {
            exitCaught = ite.getCause();
        }
        check(exitCaught instanceof UnsupportedOperationException && "exit-boom".equals(exitCaught.getMessage()),
            "FINALLY: propagates exit-hook exception");
        check(sinkCls.getField("exitCount").getInt(null) == 5,
            "FINALLY: throwing exit hook is not invoked twice");
    }

    /** Typed invocation handle for patched tooltip positioner probes (zero java.lang.reflect calls). */
    public interface TooltipClampProbe {
        long position(int screenWidth, int screenHeight, int x, int y, int tooltipWidth, int tooltipHeight);
    }

    private static void putJomlVector2iStubs(Map<String, byte[]> map) {
        ClassDesc cdVec2ic = ClassDesc.of("org.joml.Vector2ic");
        ClassDesc cdVec2i = ClassDesc.of("org.joml.Vector2i");
        MethodTypeDesc mtdInt = MethodTypeDesc.of(ConstantDescs.CD_int);
        MethodTypeDesc mtdInit2 = MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_int, ConstantDescs.CD_int);
        MethodTypeDesc mtdAdd = MethodTypeDesc.of(cdVec2i, ConstantDescs.CD_int, ConstantDescs.CD_int);
        byte[] vec2ic = ClassFile.of().build(cdVec2ic, cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT);
            cb.withMethod("x", mtdInt, ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT, mb -> {});
            cb.withMethod("y", mtdInt, ClassFile.ACC_PUBLIC | ClassFile.ACC_ABSTRACT, mb -> {});
        });
        byte[] vec2i = ClassFile.of().build(cdVec2i, cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC);
            cb.withInterfaceSymbols(cdVec2ic);
            cb.withField("x", ConstantDescs.CD_int, ClassFile.ACC_PUBLIC);
            cb.withField("y", ConstantDescs.CD_int, ClassFile.ACC_PUBLIC);
            cb.withMethodBody("<init>", mtdInit2, ClassFile.ACC_PUBLIC, c ->
                c.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", ConstantDescs.MTD_void)
                    .aload(0).iload(1).putfield(cdVec2i, "x", ConstantDescs.CD_int)
                    .aload(0).iload(2).putfield(cdVec2i, "y", ConstantDescs.CD_int)
                    .return_());
            cb.withMethodBody("add", mtdAdd, ClassFile.ACC_PUBLIC, c ->
                c.aload(0).dup().getfield(cdVec2i, "x", ConstantDescs.CD_int).iload(1).iadd()
                    .putfield(cdVec2i, "x", ConstantDescs.CD_int)
                    .aload(0).dup().getfield(cdVec2i, "y", ConstantDescs.CD_int).iload(2).iadd()
                    .putfield(cdVec2i, "y", ConstantDescs.CD_int)
                    .aload(0).areturn());
            cb.withMethodBody("x", mtdInt, ClassFile.ACC_PUBLIC, c ->
                c.aload(0).getfield(cdVec2i, "x", ConstantDescs.CD_int).ireturn());
            cb.withMethodBody("y", mtdInt, ClassFile.ACC_PUBLIC, c ->
                c.aload(0).getfield(cdVec2i, "y", ConstantDescs.CD_int).ireturn());
        });
        map.put("org.joml.Vector2ic", vec2ic);
        map.put("org.joml.Vector2i", vec2i);
    }

    private static TooltipClampProbe instantiateTooltipProbe(ClassLoader cl, String binaryName) throws Exception {
        Class<?> cls = cl.loadClass(binaryName);
        try {
            java.lang.invoke.MethodHandle ctor = java.lang.invoke.MethodHandles.publicLookup()
                .findConstructor(cls, java.lang.invoke.MethodType.methodType(void.class));
            return (TooltipClampProbe) ctor.invoke();
        } catch (Exception | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new AssertionError("failed to instantiate " + binaryName, t);
        }
    }

    private static boolean startsWithTooltipWidthClamp(byte[] classBytes) {
        ClassModel cm = ClassFile.of().parse(classBytes);
        for (java.lang.classfile.MethodModel mm : cm.methods()) {
            if (!"positionTooltip".equals(mm.methodName().stringValue())
                || !Mc264Hooks.DESC_POSITION_TOOLTIP.equals(mm.methodType().stringValue())
                || mm.code().isEmpty()) {
                continue;
            }
            List<java.lang.classfile.Instruction> insns = new ArrayList<>();
            for (java.lang.classfile.CodeElement el : mm.code().get()) {
                if (el instanceof java.lang.classfile.Instruction insn) {
                    insns.add(insn);
                    if (insns.size() == 3) {
                        break;
                    }
                }
            }
            if (insns.size() < 3) {
                return false;
            }
            return insns.get(0) instanceof java.lang.classfile.instruction.LoadInstruction ld
                && ld.slot() == 1
                && insns.get(1) instanceof java.lang.classfile.instruction.InvokeInstruction inv
                && Mc264Hooks.BRIDGE.equals(inv.owner().asInternalName())
                && "clampTooltipScreenWidth".equals(inv.name().stringValue())
                && "(I)I".equals(inv.type().stringValue())
                && insns.get(2) instanceof java.lang.classfile.instruction.StoreInstruction st
                && st.slot() == 1;
        }
        return false;
    }

    private static void testTooltipScreenWidthClampHooks() throws Exception {
        ClassDesc cdVec2ic = ClassDesc.of("org.joml.Vector2ic");
        ClassDesc cdVec2i = ClassDesc.of("org.joml.Vector2i");
        ClassDesc cdProbe = ClassDesc.ofInternalName("com/marrow/hostcore/Mc264HooksTest$TooltipClampProbe");
        MethodTypeDesc mtdInt = MethodTypeDesc.of(ConstantDescs.CD_int);
        MethodTypeDesc mtdInit2 = MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_int, ConstantDescs.CD_int);
        MethodTypeDesc mtdPos = MethodTypeDesc.ofDescriptor(Mc264Hooks.DESC_POSITION_TOOLTIP);
        MethodTypeDesc mtdProbe = MethodTypeDesc.ofDescriptor("(IIIIII)J");

        Map<String, byte[]> map = new HashMap<>();
        putJomlVector2iStubs(map);
        List<String> targets = List.of(
            Mc264Hooks.CLS_DEFAULT_TOOLTIP_POSITIONER,
            Mc264Hooks.CLS_MENU_TOOLTIP_POSITIONER
        );
        for (String internal : targets) {
            ClassDesc cdSelf = ClassDesc.ofInternalName(internal);
            byte[] raw = ClassFile.of().build(cdSelf, cb -> {
                cb.withFlags(ClassFile.ACC_PUBLIC);
                cb.withInterfaceSymbols(cdProbe);
                cb.withMethodBody("<init>", ConstantDescs.MTD_void, ClassFile.ACC_PUBLIC, c ->
                    c.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", ConstantDescs.MTD_void).return_());
                // Returns Vector2i(observedScreenWidth, mix(screenHeight, x, y, tooltipWidth, tooltipHeight)).
                cb.withMethodBody("positionTooltip", mtdPos, ClassFile.ACC_PUBLIC, c ->
                    c.new_(cdVec2i).dup()
                        .iload(1)
                        .iload(2).bipush(31).imul().iload(3).iadd()
                        .bipush(31).imul().iload(4).iadd()
                        .bipush(31).imul().iload(5).iadd()
                        .bipush(31).imul().iload(6).iadd()
                        .invokespecial(cdVec2i, "<init>", mtdInit2)
                        .areturn());
                cb.withMethodBody("position", mtdProbe, ClassFile.ACC_PUBLIC, c ->
                    c.aload(0).iload(1).iload(2).iload(3).iload(4).iload(5).iload(6)
                        .invokevirtual(cdSelf, "positionTooltip", mtdPos)
                        .astore(7)
                        .aload(7).invokeinterface(cdVec2ic, "x", mtdInt).i2l().bipush(32).lshl()
                        .aload(7).invokeinterface(cdVec2ic, "y", mtdInt).i2l().loadConstant(0xFFFFFFFFL).land()
                        .lor().lreturn());
            });
            map.put(internal.replace('/', '.'), raw);
        }

        ClassHierarchyResolver resolver = resolverForByteMap(map);
        for (String internal : targets) {
            String binary = internal.replace('/', '.');
            byte[] raw = map.get(binary);
            check(Mc264Hooks.patchClass(internal, raw, true, resolver) == null,
                "dedicated server does not patch " + internal);
            byte[] patched = Mc264Hooks.patchClass(internal, raw, false, false, false, resolver);
            check(patched != null && patched.length > 0, "base client (agent=false) patches " + internal);
            List<VerifyError> errs = ClassFileHooker.verify(patched, resolver);
            check(errs.isEmpty(), "synthetic tooltip clamp verifies for " + internal + ": " + errs);
            check(startsWithTooltipWidthClamp(patched),
                "synthetic " + internal + ".positionTooltip starts with slot-1 clampTooltipScreenWidth");
            map.put(binary, patched);
        }

        int prevExcl = MarrowBridge.rightExclusionX;
        int expectedMix = (((360 * 31 + 400) * 31 + 100) * 31 + 120) * 31 + 24;
        int[][] cases = {
            { 0, 640 },
            { -5, 640 },
            { 10, 640 },   // lim = 4 (not > 4) -> unchanged
            { 11, 5 },     // lim = 5 (> 4 and < 640) -> clamped
            { 480, 474 },  // lim = 474 -> clamped
            { 640, 634 },  // lim = 634 -> clamped
            { 700, 640 },  // lim = 694 (>= 640) -> unchanged
        };
        try {
            ClassLoader cl = new ByteMapClassLoader(map, Mc264HooksTest.class.getClassLoader());
            for (String internal : targets) {
                TooltipClampProbe probe = instantiateTooltipProbe(cl, internal.replace('/', '.'));
                for (int[] tc : cases) {
                    MarrowBridge.setRightExclusionX(tc[0]);
                    long packed = probe.position(640, 360, 400, 100, 120, 24);
                    int gotW = (int) (packed >> 32);
                    int gotMix = (int) packed;
                    check(gotW == tc[1],
                        internal + " excl=" + tc[0] + " expected width " + tc[1] + ", got " + gotW);
                    check(gotMix == expectedMix,
                        internal + " excl=" + tc[0] + " preserved remaining args");
                }
            }
        } finally {
            MarrowBridge.setRightExclusionX(prevExcl);
        }
    }

    private static void testRealDefaultTooltipPositionerClamp(JarFile jar, byte[] patchedDefault) throws Exception {
        String ifaceInternal = "net/minecraft/client/gui/screens/inventory/tooltip/ClientTooltipPositioner";
        JarEntry ifaceEntry = jar.getJarEntry(ifaceInternal + ".class");
        check(ifaceEntry != null, "26.4.1 JAR contains " + ifaceInternal);
        byte[] ifaceBytes;
        try (InputStream in = jar.getInputStream(ifaceEntry)) {
            ifaceBytes = in.readAllBytes();
        }
        Map<String, byte[]> map = new HashMap<>();
        putJomlVector2iStubs(map);
        map.put(ifaceInternal.replace('/', '.'), ifaceBytes);
        map.put(Mc264Hooks.CLS_DEFAULT_TOOLTIP_POSITIONER.replace('/', '.'), patchedDefault);

        ClassDesc cdCaller = ClassDesc.of("com.marrow.test.RealDefaultTooltipCaller");
        ClassDesc cdProbe = ClassDesc.ofInternalName("com/marrow/hostcore/Mc264HooksTest$TooltipClampProbe");
        ClassDesc cdDef = ClassDesc.ofInternalName(Mc264Hooks.CLS_DEFAULT_TOOLTIP_POSITIONER);
        ClassDesc cdIface = ClassDesc.ofInternalName(ifaceInternal);
        ClassDesc cdVec2ic = ClassDesc.of("org.joml.Vector2ic");
        MethodTypeDesc mtdInt = MethodTypeDesc.of(ConstantDescs.CD_int);
        MethodTypeDesc mtdPos = MethodTypeDesc.ofDescriptor(Mc264Hooks.DESC_POSITION_TOOLTIP);
        byte[] caller = ClassFile.of().build(cdCaller, cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC);
            cb.withInterfaceSymbols(cdProbe);
            cb.withMethodBody("<init>", ConstantDescs.MTD_void, ClassFile.ACC_PUBLIC, c ->
                c.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", ConstantDescs.MTD_void).return_());
            cb.withMethodBody("position", MethodTypeDesc.ofDescriptor("(IIIIII)J"), ClassFile.ACC_PUBLIC, c ->
                c.getstatic(cdDef, "INSTANCE", cdIface)
                    .iload(1).iload(2).iload(3).iload(4).iload(5).iload(6)
                    .invokeinterface(cdIface, "positionTooltip", mtdPos)
                    .astore(7)
                    .aload(7).invokeinterface(cdVec2ic, "x", mtdInt).i2l().bipush(32).lshl()
                    .aload(7).invokeinterface(cdVec2ic, "y", mtdInt).i2l().loadConstant(0xFFFFFFFFL).land()
                    .lor().lreturn());
        });
        map.put("com.marrow.test.RealDefaultTooltipCaller", caller);

        int prevExcl = MarrowBridge.rightExclusionX;
        try {
            ClassLoader cl = new ByteMapClassLoader(map, Mc264HooksTest.class.getClassLoader());
            TooltipClampProbe probe = instantiateTooltipProbe(cl, "com.marrow.test.RealDefaultTooltipCaller");
            // { excl, mouseX, mouseY, tooltipW, tooltipH, expectedX, expectedY }
            int[][] cases = {
                { 0, 400, 100, 100, 20, 412, 88 },    // disabled: stays right of cursor
                { 480, 400, 100, 100, 20, 288, 88 },  // 412 + 100 > 474: flips left of overlay
                { 480, 200, 100, 100, 20, 212, 88 },  // 212 + 100 <= 474: stays right of cursor
                { 480, 490, 100, 100, 20, 378, 88 },  // mouseX >= excl: flips left of cursor
                { 200, 100, 100, 250, 20, 4, 88 },    // tooltipWidth > lim: clamped to x >= 4
                { 10, 400, 100, 100, 20, 412, 88 },   // lim = 4 (not > 4): unclamped
                { 700, 400, 355, 100, 20, 412, 337 }, // lim >= 640: unclamped X, bottom Y clamp intact
            };
            for (int[] tc : cases) {
                MarrowBridge.setRightExclusionX(tc[0]);
                long packed = probe.position(640, 360, tc[1], tc[2], tc[3], tc[4]);
                int gotX = (int) (packed >> 32);
                int gotY = (int) packed;
                check(gotX == tc[5] && gotY == tc[6],
                    "real DefaultTooltipPositioner excl=" + tc[0] + " mouseX=" + tc[1] + " tw=" + tc[3]
                        + " expected (" + tc[5] + "," + tc[6] + "), got (" + gotX + "," + gotY + ")");
            }
        } finally {
            MarrowBridge.setRightExclusionX(prevExcl);
        }
    }

    /** Probe interface implemented by the synthetic {@code ToastManager} test class. */
    public interface ToastClampProbe {
        int observedWidth(int guiWidth);
    }

    private static boolean clampsToastGuiWidth(byte[] classBytes) {
        ClassModel cm = ClassFile.of().parse(classBytes);
        for (java.lang.classfile.MethodModel mm : cm.methods()) {
            if (!"extractRenderState".equals(mm.methodName().stringValue())
                || !Mc264Hooks.DESC_TOAST_EXTRACT.equals(mm.methodType().stringValue())
                || mm.code().isEmpty()) {
                continue;
            }
            java.lang.classfile.Instruction prev = null;
            for (java.lang.classfile.CodeElement el : mm.code().get()) {
                if (!(el instanceof java.lang.classfile.Instruction insn)) {
                    continue;
                }
                if (prev instanceof java.lang.classfile.instruction.InvokeInstruction pInv
                    && Mc264Hooks.CLS_GUI_GRAPHICS_EXTRACTOR.equals(pInv.owner().asInternalName())
                    && "guiWidth".equals(pInv.name().stringValue())
                    && "()I".equals(pInv.type().stringValue())) {
                    return insn instanceof java.lang.classfile.instruction.InvokeInstruction inv
                        && Mc264Hooks.BRIDGE.equals(inv.owner().asInternalName())
                        && "clampToastRightX".equals(inv.name().stringValue())
                        && "(I)I".equals(inv.type().stringValue());
                }
                prev = insn;
            }
        }
        return false;
    }

    private static void testToastManagerRightXClampHook() throws Exception {
        ClassDesc cdGfx = ClassDesc.ofInternalName(Mc264Hooks.CLS_GUI_GRAPHICS_EXTRACTOR);
        ClassDesc cdTm = ClassDesc.ofInternalName(Mc264Hooks.CLS_TOAST_MANAGER);
        ClassDesc cdProbe = ClassDesc.ofInternalName("com/marrow/hostcore/Mc264HooksTest$ToastClampProbe");
        MethodTypeDesc mtdInitInt = MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_int);
        MethodTypeDesc mtdInt = MethodTypeDesc.of(ConstantDescs.CD_int);
        MethodTypeDesc mtdExtract = MethodTypeDesc.ofDescriptor(Mc264Hooks.DESC_TOAST_EXTRACT);
        MethodTypeDesc mtdProbe = MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_int);

        byte[] gfxRaw = ClassFile.of().build(cdGfx, cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC);
            cb.withField("w", ConstantDescs.CD_int, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
            cb.withMethodBody("<init>", mtdInitInt, ClassFile.ACC_PUBLIC, c ->
                c.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", ConstantDescs.MTD_void)
                    .aload(0).iload(1).putfield(cdGfx, "w", ConstantDescs.CD_int)
                    .return_());
            cb.withMethodBody("guiWidth", mtdInt, ClassFile.ACC_PUBLIC, c ->
                c.aload(0).getfield(cdGfx, "w", ConstantDescs.CD_int).ireturn());
        });
        byte[] tmRaw = ClassFile.of().build(cdTm, cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC);
            cb.withInterfaceSymbols(cdProbe);
            cb.withField("lastWidth", ConstantDescs.CD_int, ClassFile.ACC_PRIVATE);
            cb.withMethodBody("<init>", ConstantDescs.MTD_void, ClassFile.ACC_PUBLIC, c ->
                c.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", ConstantDescs.MTD_void).return_());
            cb.withMethodBody("extractRenderState", mtdExtract, ClassFile.ACC_PUBLIC, c ->
                c.aload(1).invokevirtual(cdGfx, "guiWidth", mtdInt).istore(2)
                    .aload(0).iload(2).putfield(cdTm, "lastWidth", ConstantDescs.CD_int)
                    .return_());
            cb.withMethodBody("observedWidth", mtdProbe, ClassFile.ACC_PUBLIC, c ->
                c.aload(0).new_(cdGfx).dup().iload(1).invokespecial(cdGfx, "<init>", mtdInitInt)
                    .invokevirtual(cdTm, "extractRenderState", mtdExtract)
                    .aload(0).getfield(cdTm, "lastWidth", ConstantDescs.CD_int).ireturn());
        });

        Map<String, byte[]> map = new HashMap<>();
        map.put(Mc264Hooks.CLS_GUI_GRAPHICS_EXTRACTOR.replace('/', '.'), gfxRaw);
        String tmBin = Mc264Hooks.CLS_TOAST_MANAGER.replace('/', '.');
        map.put(tmBin, tmRaw);

        ClassHierarchyResolver resolver = resolverForByteMap(map);
        check(Mc264Hooks.patchClass(Mc264Hooks.CLS_TOAST_MANAGER, tmRaw, true, resolver) == null,
            "dedicated server does not patch ToastManager");
        byte[] patched = Mc264Hooks.patchClass(Mc264Hooks.CLS_TOAST_MANAGER, tmRaw, false, false, false, resolver);
        check(patched != null && patched.length > 0, "base client (agent=false) patches ToastManager");
        List<VerifyError> errs = ClassFileHooker.verify(patched, resolver);
        check(errs.isEmpty(), "synthetic ToastManager clamp verifies: " + errs);
        check(clampsToastGuiWidth(patched),
            "synthetic ToastManager.extractRenderState filters guiWidth() through clampToastRightX");
        map.put(tmBin, patched);

        int prevExcl = MarrowBridge.rightExclusionX;
        int[][] cases = {
            { 640, 0, 640 },
            { 640, -5, 640 },
            { 640, 169, 640 }, // lim = 163 (< 164) -> unchanged, never clips 160px toast off left edge
            { 640, 170, 164 }, // lim = 164 -> clamped (toast x = 4..164)
            { 640, 422, 416 }, // lim = 416 -> clamped (toast x = 256..416, clear of right overlay)
            { 640, 640, 634 }, // lim = 634 -> clamped
            { 640, 700, 640 }, // lim = 694 (>= 640) -> unchanged
            { 320, 160, 320 }, // narrow window, lim = 154 (< 164) -> unchanged
        };
        try {
            ClassLoader cl = new ByteMapClassLoader(map, Mc264HooksTest.class.getClassLoader());
            Class<?> cls = Class.forName(tmBin, true, cl);
            java.lang.invoke.MethodHandle ctor = java.lang.invoke.MethodHandles.publicLookup()
                .findConstructor(cls, java.lang.invoke.MethodType.methodType(void.class));
            ToastClampProbe probe;
            try {
                probe = (ToastClampProbe) ctor.invoke();
            } catch (Throwable t) {
                throw new AssertionError("failed to instantiate " + tmBin, t);
            }
            for (int[] tc : cases) {
                MarrowBridge.setRightExclusionX(tc[1]);
                int got = probe.observedWidth(tc[0]);
                check(got == tc[2],
                    "ToastManager w=" + tc[0] + " excl=" + tc[1] + " expected " + tc[2] + ", got " + got);
            }
        } finally {
            MarrowBridge.setRightExclusionX(prevExcl);
        }
    }

    private static final Map<String, List<String[]>> CONTAINER_MIRROR_HOOKS = Map.ofEntries(
        Map.entry(Mc264Hooks.CLS_BASE_CONTAINER_BLOCK_ENTITY, List.of(
            new String[] { "removeItemNoUpdate", "(I)Lnet/minecraft/world/item/ItemStack;" },
            new String[] { "clearContent", "()V" }
        )),
        Map.entry(Mc264Hooks.CLS_ABSTRACT_FURNACE_BLOCK_ENTITY, List.<String[]>of(
            new String[] { "setItem", "(ILnet/minecraft/world/item/ItemStack;)V" }
        )),
        Map.entry(Mc264Hooks.CLS_HOPPER_BLOCK_ENTITY, List.of(
            new String[] { "setItem", "(ILnet/minecraft/world/item/ItemStack;)V" },
            new String[] { "removeItem", "(II)Lnet/minecraft/world/item/ItemStack;" }
        )),
        Map.entry(Mc264Hooks.CLS_DISPENSER_BLOCK_ENTITY, List.<String[]>of(
            new String[] { "insertItem", "(Lnet/minecraft/world/item/ItemStack;)Lnet/minecraft/world/item/ItemStack;" }
        )),
        Map.entry(Mc264Hooks.CLS_CHISELED_BOOKSHELF_BLOCK_ENTITY, List.of(
            new String[] { "setItem", "(ILnet/minecraft/world/item/ItemStack;)V" },
            new String[] { "removeItem", "(II)Lnet/minecraft/world/item/ItemStack;" }
        )),
        Map.entry(Mc264Hooks.CLS_LIST_BACKED_CONTAINER, List.of(
            new String[] { "setItemNoUpdate", "(ILnet/minecraft/world/item/ItemStack;)V" },
            new String[] { "removeItemNoUpdate", "(I)Lnet/minecraft/world/item/ItemStack;" },
            new String[] { "clearContent", "()V" }
        )),
        Map.entry(Mc264Hooks.CLS_DECORATED_POT_BLOCK_ENTITY, List.of(
            new String[] { "setTheItem", "(Lnet/minecraft/world/item/ItemStack;)V" },
            new String[] { "splitTheItem", "(I)Lnet/minecraft/world/item/ItemStack;" }
        )),
        Map.entry(Mc264Hooks.CLS_JUKEBOX_BLOCK_ENTITY, List.<String[]>of(
            new String[] { "setTheItem", "(Lnet/minecraft/world/item/ItemStack;)V" }
        ))
    );

    private static int countMethodCallsNamed(byte[] classBytes, String methodName, String methodDesc, String callee) {
        int count = 0;
        for (java.lang.classfile.MethodModel mm : ClassFile.of().parse(classBytes).methods()) {
            if (!methodName.equals(mm.methodName().stringValue())
                || !methodDesc.equals(mm.methodType().stringValue())
                || mm.code().isEmpty()) {
                continue;
            }
            for (java.lang.classfile.CodeElement el : mm.code().get()) {
                if (el instanceof java.lang.classfile.instruction.InvokeInstruction ii
                    && callee.equals(ii.name().stringValue())) {
                    count++;
                }
            }
        }
        return count;
    }

    /**
     * Verifies every return instruction in {@code methodName+methodDesc} is immediately preceded by
     * {@code aload_0; invokestatic Mc264Adapter.onContainerBlockEntityChanged(Container)} with no
     * intervening branch {@code LabelTarget}, and that vanilla {@code setChanged} call counts are unchanged.
     */
    private static void verifyContainerDirtyTail(
        String internal, byte[] raw, byte[] patched, String methodName, String methodDesc
    ) {
        int rawSetChanged = countMethodCallsNamed(raw, methodName, methodDesc, "setChanged");
        int patchedSetChanged = countMethodCallsNamed(patched, methodName, methodDesc, "setChanged");
        check(patchedSetChanged == rawSetChanged,
            "patched " + internal + "." + methodName + " preserves vanilla setChanged count ("
                + rawSetChanged + " vs " + patchedSetChanged + ")");
        boolean found = false;
        int returns = 0;
        for (java.lang.classfile.MethodModel mm : ClassFile.of().parse(patched).methods()) {
            if (!methodName.equals(mm.methodName().stringValue())
                || !methodDesc.equals(mm.methodType().stringValue())
                || mm.code().isEmpty()) {
                continue;
            }
            found = true;
            java.lang.classfile.CodeElement prev2 = null;
            java.lang.classfile.CodeElement prev1 = null;
            for (java.lang.classfile.CodeElement el : mm.code().get()) {
                if (!(el instanceof java.lang.classfile.Instruction)
                    && !(el instanceof java.lang.classfile.instruction.LabelTarget)) {
                    continue;
                }
                if (el instanceof java.lang.classfile.instruction.ReturnInstruction) {
                    returns++;
                    boolean okInvoke = prev1 instanceof java.lang.classfile.instruction.InvokeInstruction ii
                        && Mc264Hooks.ADAPTER.equals(ii.owner().asInternalName())
                        && "onContainerBlockEntityChanged".equals(ii.name().stringValue())
                        && Mc264Hooks.DESC_CONTAINER_CHANGED.equals(ii.type().stringValue());
                    boolean okLoadThis = prev2 instanceof java.lang.classfile.instruction.LoadInstruction li
                        && li.slot() == 0;
                    check(okInvoke && okLoadThis,
                        "patched " + internal + "." + methodName + methodDesc
                            + " calls onContainerBlockEntityChanged(this) directly before every return (no bypass label)");
                }
                prev2 = prev1;
                prev1 = el;
            }
        }
        check(found && returns > 0,
            "patched " + internal + "." + methodName + methodDesc + " exists and has >=1 return");
    }

    private static Map<String, byte[]> buildContainerMirrorBaseStubs() {
        int pub = ClassFile.ACC_PUBLIC;
        int pubStatic = pub | ClassFile.ACC_STATIC;
        ClassFile cf = ClassFile.of();
        ClassDesc cdCont = ClassDesc.ofInternalName("net/minecraft/world/Container");
        ClassDesc cdLvl = ClassDesc.ofInternalName("net/minecraft/world/level/Level");
        ClassDesc cdSrvLvl = ClassDesc.ofInternalName("net/minecraft/server/level/ServerLevel");
        ClassDesc cdStack = ClassDesc.ofInternalName("net/minecraft/world/item/ItemStack");
        ClassDesc cdNnl = ClassDesc.ofInternalName("net/minecraft/core/NonNullList");
        ClassDesc cdBe = ClassDesc.ofInternalName(Mc264Hooks.CLS_BLOCK_ENTITY);
        ClassDesc cdAd = ClassDesc.ofInternalName(Mc264Hooks.ADAPTER);
        ClassDesc cdArrList = ClassDesc.of("java.util.ArrayList");
        Map<String, byte[]> map = new HashMap<>();

        map.put("net.minecraft.world.Container", cf.build(cdCont, cb ->
            cb.withFlags(pub | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT)));
        map.put("net.minecraft.world.level.Level", cf.build(cdLvl, cb -> {
            cb.withFlags(pub);
            cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void), pub, c ->
                c.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void)).return_());
        }));
        map.put("net.minecraft.server.level.ServerLevel", cf.build(cdSrvLvl, cb -> {
            cb.withFlags(pub).withSuperclass(cdLvl);
            cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void), pub, c ->
                c.aload(0).invokespecial(cdLvl, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void)).return_());
        }));
        map.put("net.minecraft.core.NonNullList", cf.build(cdNnl, cb -> {
            cb.withFlags(pub).withSuperclass(cdArrList);
            cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void), pub, c ->
                c.aload(0).invokespecial(cdArrList, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void)).return_());
        }));
        map.put("net.minecraft.world.item.ItemStack", cf.build(cdStack, cb -> {
            cb.withFlags(pub);
            cb.withField("id", ConstantDescs.CD_int, pub);
            cb.withField("count", ConstantDescs.CD_int, pub);
            cb.withMethodBody("<init>",
                MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_int, ConstantDescs.CD_int), pub, c -> {
                    c.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void));
                    c.aload(0).iload(1).putfield(cdStack, "id", ConstantDescs.CD_int);
                    c.aload(0).iload(2).putfield(cdStack, "count", ConstantDescs.CD_int);
                    c.return_();
                });
            cb.withMethodBody("isEmpty", MethodTypeDesc.of(ConstantDescs.CD_boolean), pub, c -> {
                java.lang.classfile.Label yes = c.newLabel();
                c.aload(0).getfield(cdStack, "id", ConstantDescs.CD_int).ifeq(yes);
                c.aload(0).getfield(cdStack, "count", ConstantDescs.CD_int).ifle(yes);
                c.iconst_0().ireturn();
                c.labelBinding(yes).iconst_1().ireturn();
            });
            cb.withMethodBody("isSameItemSameComponents",
                MethodTypeDesc.of(ConstantDescs.CD_boolean, cdStack, cdStack), pubStatic, c -> {
                    java.lang.classfile.Label no = c.newLabel();
                    c.aload(0).getfield(cdStack, "id", ConstantDescs.CD_int);
                    c.aload(1).getfield(cdStack, "id", ConstantDescs.CD_int);
                    c.if_icmpne(no);
                    c.iconst_1().ireturn();
                    c.labelBinding(no).iconst_0().ireturn();
                });
            cb.withMethodBody("limitSize", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_int), pub, c -> {
                java.lang.classfile.Label ok = c.newLabel();
                c.aload(0).getfield(cdStack, "count", ConstantDescs.CD_int).iload(1).if_icmple(ok);
                c.aload(0).iload(1).putfield(cdStack, "count", ConstantDescs.CD_int);
                c.labelBinding(ok).return_();
            });
        }));
        map.put(Mc264Hooks.CLS_BLOCK_ENTITY.replace('/', '.'), cf.build(cdBe, cb -> {
            cb.withFlags(pub);
            cb.withField("level", cdLvl, pub);
            cb.withField("setChangedCalls", ConstantDescs.CD_int, pub);
            cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void), pub, c ->
                c.aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void)).return_());
            cb.withMethodBody("setChanged", MethodTypeDesc.of(ConstantDescs.CD_void), pub, c -> {
                c.aload(0).aload(0).getfield(cdBe, "setChangedCalls", ConstantDescs.CD_int)
                    .iconst_1().iadd().putfield(cdBe, "setChangedCalls", ConstantDescs.CD_int);
                c.return_();
            });
        }));
        map.put("com.marrow.mc264.Mc264Adapter", cf.build(cdAd, cb -> {
            cb.withFlags(pub);
            cb.withField("dirtyCalls", ConstantDescs.CD_int, pubStatic);
            cb.withField("lastContainer", cdCont, pubStatic);
            cb.withMethodBody("onContainerBlockEntityChanged",
                MethodTypeDesc.of(ConstantDescs.CD_void, cdCont), pubStatic, c -> {
                    c.getstatic(cdAd, "dirtyCalls", ConstantDescs.CD_int).iconst_1().iadd()
                        .putstatic(cdAd, "dirtyCalls", ConstantDescs.CD_int);
                    c.aload(0).putstatic(cdAd, "lastContainer", cdCont);
                    c.return_();
                });
        }));
        return map;
    }

    private static void exerciseFurnaceSetItem(ClassLoader cl, String label) throws Exception {
        Class<?> stackCls = cl.loadClass("net.minecraft.world.item.ItemStack");
        Class<?> srvLvlCls = cl.loadClass("net.minecraft.server.level.ServerLevel");
        Class<?> nnlCls = cl.loadClass("net.minecraft.core.NonNullList");
        Class<?> furnCls = cl.loadClass(Mc264Hooks.CLS_ABSTRACT_FURNACE_BLOCK_ENTITY.replace('/', '.'));
        Class<?> adCls = cl.loadClass("com.marrow.mc264.Mc264Adapter");
        var stackCtor = stackCls.getConstructor(int.class, int.class);
        Object empty = stackCtor.newInstance(0, 0);
        Object ironOre1 = stackCtor.newInstance(1, 1);
        Object ironOre8 = stackCtor.newInstance(1, 8);
        Object coal4 = stackCtor.newInstance(2, 4);
        Object ironIngot4 = stackCtor.newInstance(3, 4);
        Object goldOre1 = stackCtor.newInstance(4, 1);

        Object furnace = furnCls.getConstructor().newInstance();
        @SuppressWarnings("unchecked")
        List<Object> items = (List<Object>) nnlCls.getConstructor().newInstance();
        items.add(empty);
        items.add(empty);
        items.add(empty);
        furnCls.getField("items").set(furnace, items);
        furnCls.getField("level").set(furnace, srvLvlCls.getConstructor().newInstance());

        Method setItem = furnCls.getMethod("setItem", int.class, stackCls);
        var dirtyField = adCls.getField("dirtyCalls");
        var lastField = adCls.getField("lastContainer");
        var vanillaField = furnCls.getField("setChangedCalls");
        dirtyField.setInt(null, 0);
        lastField.set(null, null);

        // Slot 0 new item: vanilla calls setChanged() once, hook also fires once (deduped in SyncTracker).
        setItem.invoke(furnace, 0, ironOre1);
        check(vanillaField.getInt(furnace) == 1 && dirtyField.getInt(null) == 1 && lastField.get(null) == furnace,
            label + " furnace slot 0 new item fires hook and vanilla setChanged");
        // Slot 0 same-item count change: vanilla skips setChanged(), hook MUST still fire.
        setItem.invoke(furnace, 0, ironOre8);
        check(vanillaField.getInt(furnace) == 1 && dirtyField.getInt(null) == 2 && items.get(0) == ironOre8,
            label + " furnace slot 0 same-item count change fires hook without calling vanilla setChanged");
        // Slot 1 (fuel): vanilla skips setChanged(), hook MUST still fire.
        setItem.invoke(furnace, 1, coal4);
        check(vanillaField.getInt(furnace) == 1 && dirtyField.getInt(null) == 3 && items.get(1) == coal4,
            label + " furnace slot 1 (fuel) fires hook without calling vanilla setChanged");
        // Slot 2 (output): vanilla skips setChanged(), hook MUST still fire.
        setItem.invoke(furnace, 2, ironIngot4);
        check(vanillaField.getInt(furnace) == 1 && dirtyField.getInt(null) == 4 && items.get(2) == ironIngot4,
            label + " furnace slot 2 (output) fires hook without calling vanilla setChanged");
        // Slot 0 cleared to empty: vanilla calls setChanged(), hook fires.
        setItem.invoke(furnace, 0, empty);
        check(vanillaField.getInt(furnace) == 2 && dirtyField.getInt(null) == 5 && items.get(0) == empty,
            label + " furnace slot 0 clear fires hook and vanilla setChanged");
        // Detached furnace (level == null): vanilla skips setChanged(), hook fires without throwing.
        furnCls.getField("level").set(furnace, null);
        setItem.invoke(furnace, 0, goldOre1);
        check(vanillaField.getInt(furnace) == 2 && dirtyField.getInt(null) == 6 && items.get(0) == goldOre1,
            label + " furnace slot 0 with null level fires hook safely without calling vanilla setChanged");
    }

    private static void testRealFurnaceSetItemExecution(byte[] patchedFurnace, String label) throws Exception {
        java.lang.classfile.MethodModel realSetItem = null;
        for (java.lang.classfile.MethodModel mm : ClassFile.of().parse(patchedFurnace).methods()) {
            if ("setItem".equals(mm.methodName().stringValue())
                && "(ILnet/minecraft/world/item/ItemStack;)V".equals(mm.methodType().stringValue())) {
                realSetItem = mm;
                break;
            }
        }
        check(realSetItem != null, label + " patched 26.4.1 AbstractFurnaceBlockEntity has setItem");
        final java.lang.classfile.MethodModel setItemModel = realSetItem;

        int pub = ClassFile.ACC_PUBLIC;
        Map<String, byte[]> map = buildContainerMirrorBaseStubs();
        ClassDesc cdCont = ClassDesc.ofInternalName("net/minecraft/world/Container");
        ClassDesc cdBe = ClassDesc.ofInternalName(Mc264Hooks.CLS_BLOCK_ENTITY);
        ClassDesc cdFurn = ClassDesc.ofInternalName(Mc264Hooks.CLS_ABSTRACT_FURNACE_BLOCK_ENTITY);
        ClassDesc cdNnl = ClassDesc.ofInternalName("net/minecraft/core/NonNullList");
        ClassDesc cdStack = ClassDesc.ofInternalName("net/minecraft/world/item/ItemStack");
        ClassDesc cdSrvLvl = ClassDesc.ofInternalName("net/minecraft/server/level/ServerLevel");
        ClassHierarchyResolver resolver = resolverForByteMap(map);
        ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));
        byte[] harness = cf.build(cdFurn, cb -> {
            cb.withFlags(pub).withSuperclass(cdBe).withInterfaceSymbols(cdCont);
            cb.withField("items", cdNnl, pub);
            cb.withField("cookingTotalTime", ConstantDescs.CD_int, pub);
            cb.withField("cookingTimer", ConstantDescs.CD_int, pub);
            cb.withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void), pub, c ->
                c.aload(0).invokespecial(cdBe, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void)).return_());
            cb.withMethodBody("getMaxStackSize", MethodTypeDesc.of(ConstantDescs.CD_int, cdStack), pub, c ->
                c.bipush(64).ireturn());
            cb.withMethodBody("getTotalCookTime",
                MethodTypeDesc.of(ConstantDescs.CD_int, cdSrvLvl, cdFurn),
                pub | ClassFile.ACC_STATIC, c -> c.sipush(200).ireturn());
            cb.transformMethod(setItemModel, java.lang.classfile.MethodTransform.ACCEPT_ALL);
        });
        map.put(Mc264Hooks.CLS_ABSTRACT_FURNACE_BLOCK_ENTITY.replace('/', '.'), harness);
        ClassLoader cl = new ByteMapClassLoader(map, Mc264HooksTest.class.getClassLoader());
        exerciseFurnaceSetItem(cl, label);
    }

    private static void testContainerMirrorHooksSynthetic() throws Exception {
        int pub = ClassFile.ACC_PUBLIC;
        ClassDesc cdCont = ClassDesc.ofInternalName("net/minecraft/world/Container");
        ClassDesc cdBe = ClassDesc.ofInternalName(Mc264Hooks.CLS_BLOCK_ENTITY);
        ClassDesc cdBase = ClassDesc.ofInternalName(Mc264Hooks.CLS_BASE_CONTAINER_BLOCK_ENTITY);
        ClassDesc cdFurn = ClassDesc.ofInternalName(Mc264Hooks.CLS_ABSTRACT_FURNACE_BLOCK_ENTITY);
        ClassDesc cdHop = ClassDesc.ofInternalName(Mc264Hooks.CLS_HOPPER_BLOCK_ENTITY);
        ClassDesc cdDisp = ClassDesc.ofInternalName(Mc264Hooks.CLS_DISPENSER_BLOCK_ENTITY);
        ClassDesc cdBook = ClassDesc.ofInternalName(Mc264Hooks.CLS_CHISELED_BOOKSHELF_BLOCK_ENTITY);
        ClassDesc cdLbc = ClassDesc.ofInternalName(Mc264Hooks.CLS_LIST_BACKED_CONTAINER);
        ClassDesc cdShelf = ClassDesc.ofInternalName("net/minecraft/world/level/block/entity/ShelfStub");
        ClassDesc cdPot = ClassDesc.ofInternalName(Mc264Hooks.CLS_DECORATED_POT_BLOCK_ENTITY);
        ClassDesc cdJuke = ClassDesc.ofInternalName(Mc264Hooks.CLS_JUKEBOX_BLOCK_ENTITY);
        ClassDesc cdStack = ClassDesc.ofInternalName("net/minecraft/world/item/ItemStack");
        ClassDesc cdNnl = ClassDesc.ofInternalName("net/minecraft/core/NonNullList");
        ClassDesc cdLvl = ClassDesc.ofInternalName("net/minecraft/world/level/Level");
        ClassDesc cdSrvLvl = ClassDesc.ofInternalName("net/minecraft/server/level/ServerLevel");
        MethodTypeDesc mVoid = MethodTypeDesc.of(ConstantDescs.CD_void);
        MethodTypeDesc mSetItem = MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_int, cdStack);
        MethodTypeDesc mRem1 = MethodTypeDesc.of(cdStack, ConstantDescs.CD_int);
        MethodTypeDesc mRem2 = MethodTypeDesc.of(cdStack, ConstantDescs.CD_int, ConstantDescs.CD_int);
        MethodTypeDesc mSetOne = MethodTypeDesc.of(ConstantDescs.CD_void, cdStack);
        MethodTypeDesc mInsert = MethodTypeDesc.of(cdStack, cdStack);

        for (boolean ded : new boolean[] { true, false }) {
            Map<String, byte[]> map = buildContainerMirrorBaseStubs();
            ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolverForByteMap(map)));

            map.put(Mc264Hooks.CLS_BASE_CONTAINER_BLOCK_ENTITY.replace('/', '.'), cf.build(cdBase, cb -> {
                cb.withFlags(pub).withSuperclass(cdBe).withInterfaceSymbols(cdCont);
                cb.withField("held", cdStack, pub);
                cb.withMethodBody("<init>", mVoid, pub, c -> c.aload(0).invokespecial(cdBe, "<init>", mVoid).return_());
                cb.withMethodBody("removeItemNoUpdate", mRem1, pub, c ->
                    c.aload(0).getfield(cdBase, "held", cdStack).areturn());
                cb.withMethodBody("clearContent", mVoid, pub, c ->
                    c.aload(0).aconst_null().putfield(cdBase, "held", cdStack).return_());
            }));
            // Mirrors 26.4.1 AbstractFurnaceBlockEntity.setItem: calls setChanged() only when
            // slot == 0 && !(non-empty && sameItem) && level instanceof ServerLevel.
            map.put(Mc264Hooks.CLS_ABSTRACT_FURNACE_BLOCK_ENTITY.replace('/', '.'), cf.build(cdFurn, cb -> {
                cb.withFlags(pub).withSuperclass(cdBase);
                cb.withField("items", cdNnl, pub);
                cb.withMethodBody("<init>", mVoid, pub, c -> c.aload(0).invokespecial(cdBase, "<init>", mVoid).return_());
                cb.withMethodBody("setItem", mSetItem, pub, c -> {
                    java.lang.classfile.Label notSame = c.newLabel();
                    java.lang.classfile.Label afterSame = c.newLabel();
                    java.lang.classfile.Label done = c.newLabel();
                    c.aload(0).getfield(cdFurn, "items", cdNnl).iload(1)
                        .invokevirtual(cdNnl, "get", MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_int))
                        .checkcast(cdStack).astore(3);
                    c.aload(2).invokevirtual(cdStack, "isEmpty", MethodTypeDesc.of(ConstantDescs.CD_boolean)).ifne(notSame);
                    c.aload(3).aload(2).invokestatic(cdStack, "isSameItemSameComponents",
                        MethodTypeDesc.of(ConstantDescs.CD_boolean, cdStack, cdStack)).ifeq(notSame);
                    c.iconst_1().goto_(afterSame);
                    c.labelBinding(notSame).iconst_0();
                    c.labelBinding(afterSame).istore(4);
                    c.aload(0).getfield(cdFurn, "items", cdNnl).iload(1).aload(2)
                        .invokevirtual(cdNnl, "set",
                            MethodTypeDesc.of(ConstantDescs.CD_Object, ConstantDescs.CD_int, ConstantDescs.CD_Object))
                        .pop();
                    c.iload(1).ifne(done);
                    c.iload(4).ifne(done);
                    c.aload(0).getfield(cdBe, "level", cdLvl).instanceOf(cdSrvLvl).ifeq(done);
                    c.aload(0).invokevirtual(cdFurn, "setChanged", mVoid);
                    c.labelBinding(done).return_();
                });
            }));
            map.put(Mc264Hooks.CLS_HOPPER_BLOCK_ENTITY.replace('/', '.'), cf.build(cdHop, cb -> {
                cb.withFlags(pub).withSuperclass(cdBase);
                cb.withMethodBody("<init>", mVoid, pub, c -> c.aload(0).invokespecial(cdBase, "<init>", mVoid).return_());
                cb.withMethodBody("setItem", mSetItem, pub, c ->
                    c.aload(0).aload(2).putfield(cdBase, "held", cdStack).return_());
                cb.withMethodBody("removeItem", mRem2, pub, c ->
                    c.aload(0).getfield(cdBase, "held", cdStack).areturn());
            }));
            map.put(Mc264Hooks.CLS_DISPENSER_BLOCK_ENTITY.replace('/', '.'), cf.build(cdDisp, cb -> {
                cb.withFlags(pub).withSuperclass(cdBase);
                cb.withMethodBody("<init>", mVoid, pub, c -> c.aload(0).invokespecial(cdBase, "<init>", mVoid).return_());
                cb.withMethodBody("insertItem", mInsert, pub, c -> c.aload(1).areturn());
            }));
            map.put(Mc264Hooks.CLS_LIST_BACKED_CONTAINER.replace('/', '.'), cf.build(cdLbc, cb -> {
                cb.withFlags(pub | ClassFile.ACC_INTERFACE | ClassFile.ACC_ABSTRACT).withInterfaceSymbols(cdCont);
                cb.withMethod("peek", MethodTypeDesc.of(cdStack), pub | ClassFile.ACC_ABSTRACT, mb -> {});
                cb.withMethodBody("setItemNoUpdate", mSetItem, pub, c -> c.return_());
                cb.withMethodBody("removeItemNoUpdate", mRem1, pub, c ->
                    c.aload(0).invokeinterface(cdLbc, "peek", MethodTypeDesc.of(cdStack)).areturn());
                cb.withMethodBody("clearContent", mVoid, pub, c -> c.return_());
            }));
            map.put("net.minecraft.world.level.block.entity.ShelfStub", cf.build(cdShelf, cb -> {
                cb.withFlags(pub).withSuperclass(cdBe).withInterfaceSymbols(cdLbc);
                cb.withField("held", cdStack, pub);
                cb.withMethodBody("<init>", mVoid, pub, c -> c.aload(0).invokespecial(cdBe, "<init>", mVoid).return_());
                cb.withMethodBody("peek", MethodTypeDesc.of(cdStack), pub, c ->
                    c.aload(0).getfield(cdShelf, "held", cdStack).areturn());
            }));
            map.put(Mc264Hooks.CLS_CHISELED_BOOKSHELF_BLOCK_ENTITY.replace('/', '.'), cf.build(cdBook, cb -> {
                cb.withFlags(pub).withSuperclass(cdBe).withInterfaceSymbols(cdLbc);
                cb.withField("held", cdStack, pub);
                cb.withMethodBody("<init>", mVoid, pub, c -> c.aload(0).invokespecial(cdBe, "<init>", mVoid).return_());
                cb.withMethodBody("peek", MethodTypeDesc.of(cdStack), pub, c ->
                    c.aload(0).getfield(cdBook, "held", cdStack).areturn());
                cb.withMethodBody("setItem", mSetItem, pub, c ->
                    c.aload(0).aload(2).putfield(cdBook, "held", cdStack).return_());
                cb.withMethodBody("removeItem", mRem2, pub, c ->
                    c.aload(0).getfield(cdBook, "held", cdStack).areturn());
            }));
            map.put(Mc264Hooks.CLS_DECORATED_POT_BLOCK_ENTITY.replace('/', '.'), cf.build(cdPot, cb -> {
                cb.withFlags(pub).withSuperclass(cdBe).withInterfaceSymbols(cdCont);
                cb.withField("held", cdStack, pub);
                cb.withMethodBody("<init>", mVoid, pub, c -> c.aload(0).invokespecial(cdBe, "<init>", mVoid).return_());
                cb.withMethodBody("setTheItem", mSetOne, pub, c ->
                    c.aload(0).aload(1).putfield(cdPot, "held", cdStack).return_());
                cb.withMethodBody("splitTheItem", mRem1, pub, c ->
                    c.aload(0).getfield(cdPot, "held", cdStack).areturn());
            }));
            map.put(Mc264Hooks.CLS_JUKEBOX_BLOCK_ENTITY.replace('/', '.'), cf.build(cdJuke, cb -> {
                cb.withFlags(pub).withSuperclass(cdBe).withInterfaceSymbols(cdCont);
                cb.withField("held", cdStack, pub);
                cb.withMethodBody("<init>", mVoid, pub, c -> c.aload(0).invokespecial(cdBe, "<init>", mVoid).return_());
                cb.withMethodBody("setTheItem", mSetOne, pub, c ->
                    c.aload(0).aload(1).putfield(cdJuke, "held", cdStack).return_());
            }));

            ClassHierarchyResolver resolver = resolverForByteMap(map);
            for (var entry : CONTAINER_MIRROR_HOOKS.entrySet()) {
                String internal = entry.getKey();
                String name = internal.replace('/', '.');
                byte[] raw = map.get(name);
                byte[] patched = Mc264Hooks.patchClass(internal, raw, ded, resolver);
                check(patched != null && patched.length > 0, "patched synthetic " + internal + " ded=" + ded);
                List<VerifyError> errs = ClassFileHooker.verify(patched, resolver);
                check(errs.isEmpty(), "verified synthetic " + internal + " ded=" + ded + ": " + errs);
                for (String[] sig : entry.getValue()) {
                    verifyContainerDirtyTail(internal, raw, patched, sig[0], sig[1]);
                }
                map.put(name, patched);
            }

            ClassLoader cl = new ByteMapClassLoader(map, Mc264HooksTest.class.getClassLoader());
            exerciseFurnaceSetItem(cl, "synthetic(ded=" + ded + ")");

            Class<?> stackCls = cl.loadClass("net.minecraft.world.item.ItemStack");
            Class<?> adCls = cl.loadClass("com.marrow.mc264.Mc264Adapter");
            var dirtyField = adCls.getField("dirtyCalls");
            var lastField = adCls.getField("lastContainer");
            Object sample = stackCls.getConstructor(int.class, int.class).newInstance(9, 3);
            dirtyField.setInt(null, 0);
            int expected = 0;

            Class<?> baseCls = cl.loadClass(Mc264Hooks.CLS_BASE_CONTAINER_BLOCK_ENTITY.replace('/', '.'));
            Object base = baseCls.getConstructor().newInstance();
            baseCls.getField("held").set(base, sample);
            check(baseCls.getMethod("removeItemNoUpdate", int.class).invoke(base, 0) == sample
                    && dirtyField.getInt(null) == ++expected && lastField.get(null) == base,
                "BaseContainerBlockEntity.removeItemNoUpdate fires hook and preserves return value");
            baseCls.getMethod("clearContent").invoke(base);
            check(dirtyField.getInt(null) == ++expected && lastField.get(null) == base
                    && baseCls.getField("setChangedCalls").getInt(base) == 0,
                "BaseContainerBlockEntity.clearContent fires hook without vanilla setChanged");

            Class<?> hopCls = cl.loadClass(Mc264Hooks.CLS_HOPPER_BLOCK_ENTITY.replace('/', '.'));
            Object hop = hopCls.getConstructor().newInstance();
            hopCls.getMethod("setItem", int.class, stackCls).invoke(hop, 0, sample);
            check(dirtyField.getInt(null) == ++expected && lastField.get(null) == hop,
                "HopperBlockEntity.setItem fires hook");
            check(hopCls.getMethod("removeItem", int.class, int.class).invoke(hop, 0, 1) == sample
                    && dirtyField.getInt(null) == ++expected && lastField.get(null) == hop
                    && hopCls.getField("setChangedCalls").getInt(hop) == 0,
                "HopperBlockEntity.removeItem fires hook and preserves return value");

            Class<?> dispCls = cl.loadClass(Mc264Hooks.CLS_DISPENSER_BLOCK_ENTITY.replace('/', '.'));
            Object disp = dispCls.getConstructor().newInstance();
            check(dispCls.getMethod("insertItem", stackCls).invoke(disp, sample) == sample
                    && dirtyField.getInt(null) == ++expected && lastField.get(null) == disp
                    && dispCls.getField("setChangedCalls").getInt(disp) == 0,
                "DispenserBlockEntity.insertItem fires hook and preserves return value");

            Class<?> bookCls = cl.loadClass(Mc264Hooks.CLS_CHISELED_BOOKSHELF_BLOCK_ENTITY.replace('/', '.'));
            Object book = bookCls.getConstructor().newInstance();
            bookCls.getMethod("setItem", int.class, stackCls).invoke(book, 2, sample);
            check(dirtyField.getInt(null) == ++expected && lastField.get(null) == book,
                "ChiseledBookShelfBlockEntity.setItem fires hook");
            check(bookCls.getMethod("removeItem", int.class, int.class).invoke(book, 2, 1) == sample
                    && dirtyField.getInt(null) == ++expected && lastField.get(null) == book
                    && bookCls.getField("setChangedCalls").getInt(book) == 0,
                "ChiseledBookShelfBlockEntity.removeItem fires hook and preserves return value");

            Class<?> shelfCls = cl.loadClass("net.minecraft.world.level.block.entity.ShelfStub");
            Object shelf = shelfCls.getConstructor().newInstance();
            shelfCls.getField("held").set(shelf, sample);
            shelfCls.getMethod("setItemNoUpdate", int.class, stackCls).invoke(shelf, 0, sample);
            check(dirtyField.getInt(null) == ++expected && lastField.get(null) == shelf,
                "ListBackedContainer.setItemNoUpdate fires hook");
            check(shelfCls.getMethod("removeItemNoUpdate", int.class).invoke(shelf, 0) == sample
                    && dirtyField.getInt(null) == ++expected && lastField.get(null) == shelf,
                "ListBackedContainer.removeItemNoUpdate fires hook and preserves return value");
            shelfCls.getMethod("clearContent").invoke(shelf);
            check(dirtyField.getInt(null) == ++expected && lastField.get(null) == shelf
                    && shelfCls.getField("setChangedCalls").getInt(shelf) == 0,
                "ListBackedContainer.clearContent fires hook without vanilla setChanged");

            Class<?> potCls = cl.loadClass(Mc264Hooks.CLS_DECORATED_POT_BLOCK_ENTITY.replace('/', '.'));
            Object pot = potCls.getConstructor().newInstance();
            potCls.getMethod("setTheItem", stackCls).invoke(pot, sample);
            check(dirtyField.getInt(null) == ++expected && lastField.get(null) == pot,
                "DecoratedPotBlockEntity.setTheItem fires hook");
            check(potCls.getMethod("splitTheItem", int.class).invoke(pot, 1) == sample
                    && dirtyField.getInt(null) == ++expected && lastField.get(null) == pot
                    && potCls.getField("setChangedCalls").getInt(pot) == 0,
                "DecoratedPotBlockEntity.splitTheItem fires hook and preserves return value");

            Class<?> jukeCls = cl.loadClass(Mc264Hooks.CLS_JUKEBOX_BLOCK_ENTITY.replace('/', '.'));
            Object juke = jukeCls.getConstructor().newInstance();
            jukeCls.getMethod("setTheItem", stackCls).invoke(juke, sample);
            check(dirtyField.getInt(null) == ++expected && lastField.get(null) == juke
                    && jukeCls.getField("setChangedCalls").getInt(juke) == 0,
                "JukeboxBlockEntity.setTheItem fires hook without vanilla setChanged");
        }
    }

    public static void main(String[] args) throws Exception {
        Set<String> serverTargets = Mc264Hooks.targetClasses(true);
        Set<String> clientTargets = Mc264Hooks.targetClasses(false);
        check(serverTargets.size() == 32, "expected 32 dedicated-server target classes, got " + serverTargets.size());
        check(Mc264Hooks.targetClasses(false, false, false).size() == 64,
            "expected 64 base client target classes when agent=false");
        check(Mc264Hooks.targetClasses(false, true, false).size() == 65,
            "expected 65 client target classes when agent=true, headless=false");
        check(clientTargets.size() == 66, "expected 66 client target classes, got " + clientTargets.size());
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_FOG_RENDERER, false), "client targets FogRenderer");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_FOG_RENDERER, true), "dedicated server skips FogRenderer");
        for (String cls : List.of(
            Mc264Hooks.CLS_ENTITY,
            Mc264Hooks.CLS_SERVER_PLAYER,
            Mc264Hooks.CLS_SERVER_PLAYER_GAME_MODE,
            Mc264Hooks.CLS_ENTITY_STORAGE,
            Mc264Hooks.CLS_SERVER_ENTITY_CALLBACKS,
            Mc264Hooks.CLS_ORE_FEATURE
        )) {
            check(Mc264Hooks.isTargetClass(cls, true), "server targets " + cls);
            check(Mc264Hooks.isTargetClass(cls, false), "client targets " + cls);
        }
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_HUD, false), "client targets Hud");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_HUD, true), "dedicated server skips Hud");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CHAT_COMPONENT, false), "client targets ChatComponent");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CHAT_COMPONENT, true), "dedicated server skips ChatComponent");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CHAT_LISTENER, false), "client targets ChatListener");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CHAT_LISTENER, true), "dedicated server skips ChatListener");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_BOSS_HEALTH_OVERLAY, false), "client targets BossHealthOverlay");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_BOSS_HEALTH_OVERLAY, true), "dedicated server skips BossHealthOverlay");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CLIENT_RECIPE_BOOK, false), "client targets ClientRecipeBook");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CLIENT_RECIPE_BOOK, true), "dedicated server skips ClientRecipeBook");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CLIENT_PACKET_LISTENER, false), "client targets ClientPacketListener");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CLIENT_PACKET_LISTENER, true), "dedicated server skips ClientPacketListener");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_CLIENT_RECIPE_BOOK, false).stream().anyMatch(hook ->
            hook.methodName().equals("rebuildCollections")
                && hook.point() == ClassFileHooker.Point.TAIL
                && hook.targetName().equals("onClientRecipeBookChanged")),
            "client hooks ClientRecipeBook.rebuildCollections tail");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_CLIENT_PACKET_LISTENER, false).stream().anyMatch(hook ->
            hook.methodName().equals("sendCommand")
                && hook.methodDesc().equals("(Ljava/lang/String;)V")
                && hook.point() == ClassFileHooker.Point.HEAD_VETO
                && hook.targetName().equals("onClientSendCommand")
                && hook.targetDesc().equals("(Ljava/lang/String;)Z")),
            "client hooks ClientPacketListener.sendCommand headVeto");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_CLIENT_PACKET_LISTENER, false).stream().noneMatch(hook ->
            hook.methodName().equals("sendUnattendedCommand")),
            "client does not hook sendUnattendedCommand before vanilla confirmation");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_CLIENT_PACKET_LISTENER, true).isEmpty(),
            "dedicated server has no ClientPacketListener hooks");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_CLIENT_PACKET_LISTENER, false).stream().anyMatch(hook ->
            hook.methodName().equals("handleUpdateTags")
                && hook.point() == ClassFileHooker.Point.TAIL
                && hook.targetName().equals("onClientTagsUpdated")),
            "client hooks ClientPacketListener.handleUpdateTags tail");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_CLIENT_PACKET_LISTENER, false).stream().anyMatch(hook ->
            hook.methodName().equals("handleLogin")
                && hook.methodDesc().equals("(Lnet/minecraft/network/protocol/game/ClientboundLoginPacket;)V")
                && hook.point() == ClassFileHooker.Point.TAIL
                && hook.targetOwner().equals(Mc264Hooks.WORLD_IDENTITY_CLIENT)
                && hook.targetName().equals("onClientLogin")),
            "client hooks ClientPacketListener.handleLogin tail");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_CLIENT_PACKET_LISTENER, false).stream().anyMatch(hook ->
            hook.methodName().equals("handleRespawn")
                && hook.methodDesc().equals("(Lnet/minecraft/network/protocol/game/ClientboundRespawnPacket;)V")
                && hook.point() == ClassFileHooker.Point.TAIL
                && hook.targetOwner().equals(Mc264Hooks.WORLD_IDENTITY_CLIENT)
                && hook.targetName().equals("onClientRespawn")),
            "client hooks ClientPacketListener.handleRespawn tail");
        testHudAndBlockChangeMirrors();
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_LEVEL_RENDERER, false), "client targets LevelRenderer");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_LEVEL_RENDERER, true), "dedicated server skips LevelRenderer");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_LEVEL_EXTRACTOR, false), "client targets LevelExtractor");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_LEVEL_EXTRACTOR, true), "dedicated server skips LevelExtractor");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_RENDER_SYSTEM, false), "client targets RenderSystem");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_RENDER_SYSTEM, true), "dedicated server skips RenderSystem");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_TEXTURE_ATLAS, false), "client targets TextureAtlas");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_TEXTURE_ATLAS, true), "dedicated server skips TextureAtlas");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_SPRITE_CONTENTS, false), "client targets SpriteContents");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_SPRITE_CONTENTS, true), "dedicated server skips SpriteContents");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_MODEL_MANAGER, false), "client targets ModelManager");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_MODEL_MANAGER, true), "dedicated server skips ModelManager");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_SPRITE_CONTENTS, false).stream().anyMatch(hook ->
            hook.methodName().equals("uploadFirstFrame")
                && hook.methodDesc().equals("(Lcom/mojang/renderpearl/api/textures/GpuTexture;I)V")
                && hook.point() == ClassFileHooker.Point.HEAD
                && hook.targetOwner().equals(Mc264Hooks.BLOCK_APPEARANCE)
                && hook.targetName().equals("onSpriteUploadFirstFrame")),
            "client hooks SpriteContents.uploadFirstFrame head");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_SPRITE_CONTENTS, false).stream().anyMatch(hook ->
            hook.methodName().equals("createAnimationState")
                && hook.methodDesc().equals("(Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;I)Lnet/minecraft/client/renderer/texture/SpriteContents$AnimationState;")
                && hook.point() == ClassFileHooker.Point.HEAD
                && hook.targetOwner().equals(Mc264Hooks.BLOCK_APPEARANCE)
                && hook.targetName().equals("onSpriteCreateAnimationState")),
            "client hooks SpriteContents.createAnimationState head");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_MODEL_MANAGER, false).stream().anyMatch(hook ->
            hook.methodName().equals("apply")
                && hook.methodDesc().equals("(Lnet/minecraft/client/resources/model/ModelManager$ReloadState;)V")
                && hook.point() == ClassFileHooker.Point.TAIL
                && hook.targetOwner().equals(Mc264Hooks.BLOCK_APPEARANCE)
                && hook.targetName().equals("onModelManagerApply")),
            "client hooks ModelManager.apply tail");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_MINECRAFT, false).stream().anyMatch(hook ->
            hook.methodName().equals("onResourceLoadFinished")
                && hook.methodDesc().equals("(Lnet/minecraft/client/GameLoadCookie;)V")
                && hook.point() == ClassFileHooker.Point.TAIL
                && hook.targetOwner().equals(Mc264Hooks.BLOCK_APPEARANCE)
                && hook.targetName().equals("onResourceLoadFinished")),
            "client hooks Minecraft.onResourceLoadFinished tail");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_SERVER_GAME_NET, true), "server targets ServerGamePacketListenerImpl");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_SERVER_GAME_NET, false), "client targets ServerGamePacketListenerImpl");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CREATIVE_MODE_TAB, true), "server targets CreativeModeTab");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CREATIVE_MODE_TAB, false), "client targets CreativeModeTab");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CREATIVE_SCREEN, false), "client targets CreativeModeInventoryScreen");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CREATIVE_SCREEN, true), "dedicated server skips CreativeModeInventoryScreen");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_DYNAMIC_ATLAS_ALLOCATOR, false), "client targets DynamicAtlasAllocator");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_DYNAMIC_ATLAS_ALLOCATOR, true), "dedicated server skips DynamicAtlasAllocator");
        for (String ttCls : List.of(
            Mc264Hooks.CLS_DEFAULT_TOOLTIP_POSITIONER,
            Mc264Hooks.CLS_MENU_TOOLTIP_POSITIONER
        )) {
            check(Mc264Hooks.isTargetClass(ttCls, false, false, false), "base client targets " + ttCls);
            check(!Mc264Hooks.isTargetClass(ttCls, true), "dedicated server skips " + ttCls);
            check(Mc264Hooks.hooksFor(ttCls, false, false, false).stream().anyMatch(h ->
                h.methodName().equals("positionTooltip")
                    && h.methodDesc().equals(Mc264Hooks.DESC_POSITION_TOOLTIP)
                    && h.point() == ClassFileHooker.Point.HEAD_FILTER_INT_ARG0
                    && h.targetOwner().equals(Mc264Hooks.BRIDGE)
                    && h.targetName().equals("clampTooltipScreenWidth")
                    && h.targetDesc().equals("(I)I")),
                "client hooks " + ttCls + ".positionTooltip with clampTooltipScreenWidth");
        }
        testTooltipScreenWidthClampHooks();
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_TOAST_MANAGER, false, false, false),
            "base client targets ToastManager");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_TOAST_MANAGER, true),
            "dedicated server skips ToastManager");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_TOAST_MANAGER, false, false, false).stream().anyMatch(h ->
            h.methodName().equals("extractRenderState")
                && h.methodDesc().equals(Mc264Hooks.DESC_TOAST_EXTRACT)
                && h.point() == ClassFileHooker.Point.AFTER_INVOKE
                && h.targetOwner().equals(Mc264Hooks.BRIDGE)
                && h.targetName().equals("clampToastRightX")
                && h.targetDesc().equals("(I)I")),
            "client hooks ToastManager.extractRenderState guiWidth() with clampToastRightX");
        testToastManagerRightXClampHook();
        for (String internal : serverTargets) {
            for (ClassFileHooker.Hook h : Mc264Hooks.hooksFor(internal, true)) {
                check(!Mc264Hooks.CREATIVE_TAB_PAGES.equals(h.targetOwner()),
                    "dedicated server hook must not target CreativeTabPages: " + internal + "." + h.methodName());
                check(!Mc264Hooks.SCREEN_TEXT.equals(h.targetOwner()),
                    "dedicated server hook must not target Mc264ScreenText: " + internal + "." + h.methodName());
                check(!"clampTooltipScreenWidth".equals(h.targetName()),
                    "dedicated server hook must not target clampTooltipScreenWidth: " + internal + "." + h.methodName());
                check(!"clampToastRightX".equals(h.targetName()),
                    "dedicated server hook must not target clampToastRightX: " + internal + "." + h.methodName());
            }
        }
        testCreativeTabPageLayoutAndMultiClotRebase();
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_PLAYER, true), "server targets Player");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_PLAYER, false), "client targets Player");
        check(HostCoreRuntime.EV_FLAG_ENTITY_INTERACT == (1 << 5), "EV_FLAG_ENTITY_INTERACT is bit 5");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_LEVEL_CHUNK, true), "server targets LevelChunk");
        for (boolean dedi : new boolean[] { true, false }) {
            List<ClassFileHooker.Hook> lcHooks = Mc264Hooks.hooksFor(Mc264Hooks.CLS_LEVEL_CHUNK, dedi);
            check(lcHooks.stream().anyMatch(h ->
                h.methodName().equals("<init>")
                    && h.methodDesc().equals("(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ProtoChunk;Lnet/minecraft/world/level/chunk/LevelChunk$PostLoadProcessor;)V")
                    && h.point() == ClassFileHooker.Point.TAIL
                    && h.targetName().equals("onLevelChunkPromoted")),
                "LevelChunk ProtoChunk <init> tail hook present (dedi=" + dedi + ")");
            check(lcHooks.stream().anyMatch(h ->
                h.methodName().equals("setUnsavedListener")
                    && h.methodDesc().equals("(Lnet/minecraft/world/level/chunk/LevelChunk$UnsavedListener;)V")
                    && h.point() == ClassFileHooker.Point.TAIL
                    && h.targetName().equals("onLevelChunkUnsavedListenerSet")),
                "LevelChunk.setUnsavedListener tail hook present (dedi=" + dedi + ")");
            check(lcHooks.stream().anyMatch(h ->
                h.methodName().equals("setBlockState")
                    && h.point() == ClassFileHooker.Point.AFTER_INVOKE
                    && h.targetName().equals("onBlockSet")),
                "LevelChunk.setBlockState reports the block right after the section (dedi=" + dedi + ")");
        }
        check(HostAbi.isHookWired(Long.numberOfTrailingZeros(HostAbi.HOOK_CHUNK_GEN)), "HOOK_CHUNK_GEN marked wired");
        check(HostAbi.isHookWired(Long.numberOfTrailingZeros(HostAbi.HOOK_ENTITY_TICK)), "HOOK_ENTITY_TICK marked wired");
        check("marrow.world_seed".equals(HostCoreRuntime.CFG_WORLD_SEED), "world seed config key");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_BLOCK_ENTITY, true), "server targets BlockEntity");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_BLOCK_ENTITY, false), "client targets BlockEntity");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_LEVEL_CHUNK, true).stream().anyMatch(hook ->
            hook.methodName().equals("setBlockEntity")
                && hook.point() == ClassFileHooker.Point.AFTER_INVOKE
                && hook.targetName().equals("onLevelChunkSetBlockEntity")),
            "server hooks LevelChunk.setBlockEntity after Map.put");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_LEVEL_CHUNK, true).stream().anyMatch(hook ->
            hook.methodName().equals("removeBlockEntity")
                && hook.point() == ClassFileHooker.Point.TAIL
                && hook.targetName().equals("onLevelChunkRemoveBlockEntity")),
            "server hooks LevelChunk.removeBlockEntity tail");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_BLOCK_ENTITY, true).stream().anyMatch(hook ->
            hook.methodName().equals("setChanged")
                && hook.methodDesc().equals("(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)V")
                && hook.point() == ClassFileHooker.Point.TAIL
                && hook.targetName().equals("onBlockEntityChanged")),
            "server hooks static BlockEntity.setChanged(Level, BlockPos, BlockState) tail");
        for (boolean ded : new boolean[] { true, false }) {
            check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_LEVEL_CHUNK, ded).stream().anyMatch(hook ->
                hook.methodName().equals("clearAllBlockEntities")
                    && hook.methodDesc().equals("()V")
                    && hook.point() == ClassFileHooker.Point.TAIL
                    && hook.targetName().equals("onLevelChunkClearBlockEntities")),
                "hooks LevelChunk.clearAllBlockEntities tail (ded=" + ded + ")");
            check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_BLOCK_ENTITY, ded).stream().anyMatch(hook ->
                hook.methodName().equals("loadWithComponents")
                    && hook.methodDesc().equals("(Lnet/minecraft/world/level/storage/ValueInput;)V")
                    && hook.point() == ClassFileHooker.Point.TAIL
                    && hook.targetName().equals("onBlockEntityLoaded")),
                "hooks BlockEntity.loadWithComponents tail (ded=" + ded + ")");
            for (var entry : CONTAINER_MIRROR_HOOKS.entrySet()) {
                String cls = entry.getKey();
                check(Mc264Hooks.isTargetClass(cls, ded), "targets " + cls + " (ded=" + ded + ")");
                List<ClassFileHooker.Hook> hooks = Mc264Hooks.hooksFor(cls, ded);
                for (String[] sig : entry.getValue()) {
                    check(hooks.stream().anyMatch(hook ->
                        hook.methodName().equals(sig[0])
                            && hook.methodDesc().equals(sig[1])
                            && hook.point() == ClassFileHooker.Point.TAIL
                            && hook.targetOwner().equals(Mc264Hooks.ADAPTER)
                            && hook.targetName().equals("onContainerBlockEntityChanged")
                            && hook.targetDesc().equals(Mc264Hooks.DESC_CONTAINER_CHANGED)),
                        "hooks " + cls + "." + sig[0] + sig[1] + " tail (ded=" + ded + ")");
                }
            }
        }
        testContainerMirrorHooksSynthetic();
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_SERVER_PLAYER_GAME_MODE, true).stream().anyMatch(hook ->
            hook.methodName().equals("destroyBlock")
                && hook.point() == ClassFileHooker.Point.HEAD_VETO
                && hook.targetName().equals("onBeforeDestroyBlock")),
            "server hooks ServerPlayerGameMode.destroyBlock headVeto");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_SERVER_PLAYER_GAME_MODE, true).stream().anyMatch(hook ->
            hook.methodName().equals("destroyBlock")
                && hook.point() == ClassFileHooker.Point.FINALLY
                && hook.targetName().equals("onAfterDestroyBlock")),
            "server hooks ServerPlayerGameMode.destroyBlock exit (FINALLY)");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_SERVER_PLAYER, true).stream().anyMatch(hook ->
            hook.methodName().equals("die")
                && hook.point() == ClassFileHooker.Point.HEAD
                && hook.targetName().equals("onServerPlayerDie")),
            "server hooks ServerPlayer.die head");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_SERVER, true).stream().anyMatch(hook ->
            hook.methodName().equals("stopServer")
                && hook.point() == ClassFileHooker.Point.HEAD
                && hook.targetName().equals("onBeforeServerStop")),
            "server hooks MinecraftServer.stopServer head with onBeforeServerStop");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_SERVER, true).stream().anyMatch(hook ->
            hook.methodName().equals("stopServer")
                && hook.point() == ClassFileHooker.Point.FINALLY
                && hook.targetName().equals("onServerStop")),
            "server hooks MinecraftServer.stopServer exit (FINALLY) with onServerStop");
        testFinallyHookRunsOnReturnAndThrowNotVeto();
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_SERVER_CHUNK_CACHE, true), "server targets ServerChunkCache");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CHUNK_MAP, true), "server targets ChunkMap");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CLIENT_LEVEL, false), "client targets ClientLevel");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CLIENT_LEVEL, true), "dedicated server skips ClientLevel");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_CLIENT_LEVEL, false, false, false).size() == 5,
            "ClientLevel has 5 client hooks (incl. block-ack prediction hooks)");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_CLIENT_LEVEL, true, false, false).isEmpty(),
            "dedicated server has 0 ClientLevel hooks");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CLIENT_CHUNK_CACHE, false), "client targets ClientChunkCache");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CLIENT_CHUNK_CACHE, true), "dedicated server skips ClientChunkCache");
        for (String method : List.of("updateViewRadius", "updateViewCenter")) {
            check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_CLIENT_CHUNK_CACHE, false).stream().anyMatch(hook ->
                hook.methodName().equals(method)
                    && hook.point() == ClassFileHooker.Point.TAIL
                    && hook.targetName().equals("onClientViewChanged")),
                "client looks for lost chunks after " + method);
        }
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_CLIENT_CHUNK_CACHE, false).stream().anyMatch(hook ->
            hook.methodName().equals("replaceBiomes")
                && hook.methodDesc().equals("(IILnet/minecraft/network/FriendlyByteBuf;)V")
                && hook.point() == ClassFileHooker.Point.TAIL
                && hook.targetName().equals("onClientBiomesReplaced")),
            "client hooks ClientChunkCache.replaceBiomes tail");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_CHUNK_MAP, true).stream().anyMatch(hook ->
            hook.methodName().equals("resendBiomesForChunks")
                && hook.methodDesc().equals("(Ljava/util/List;)V")
                && hook.point() == ClassFileHooker.Point.TAIL
                && hook.targetName().equals("onServerBiomesChanged")),
            "server hooks ChunkMap.resendBiomesForChunks tail");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_COMMANDS, true).stream()
            .map(ClassFileHooker.Hook::methodName).toList().equals(List.of("performCommand")),
            "commands are caught once, where typed, console and command block commands meet");
        testChunkIngestEncoderAndQueue();
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_ABSTRACT_CONTAINER_MENU, false), "client targets AbstractContainerMenu");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_ABSTRACT_CONTAINER_MENU, true), "dedicated server skips AbstractContainerMenu");
        check("marrow.menu_mirror_ring".equals(HostCoreRuntime.CFG_MENU_MIRROR_RING), "menu mirror config key");
        check(HostCoreRuntime.MENU_MIRROR_RING_CAPACITY == 64L * 1024L, "menu mirror ring capacity is 64 KiB");
        check("marrow.menu_action_ring".equals(HostCoreRuntime.CFG_MENU_ACTION_RING), "menu action config key");
        check(HostCoreRuntime.MENU_ACTION_RING_CAPACITY == 16L * 1024L, "menu action ring capacity is 16 KiB");
        check(HostAbi.CAP_MENU_WRITE == (1L << 11), "CAP_MENU_WRITE is bit 11");
        check((HostAbi.CAP_ENGINE_MASK & HostAbi.CAP_MENU_WRITE) != 0L, "CAP_ENGINE_MASK includes CAP_MENU_WRITE");
        check(HostAbi.CAP_AUDIO == (1L << 13), "CAP_AUDIO is bit 13");
        check(HostAbi.CAP_MIC == (1L << 14), "CAP_MIC is bit 14");
        check(HostAbi.CAP_FILES == (1L << 15), "CAP_FILES is bit 15");
        check((HostAbi.CAP_ENGINE_MASK & HostAbi.CAP_AUDIO) != 0L, "CAP_ENGINE_MASK includes CAP_AUDIO");
        check((HostAbi.CAP_ENGINE_MASK & HostAbi.CAP_MIC) != 0L, "CAP_ENGINE_MASK includes CAP_MIC");
        check((HostAbi.CAP_ENGINE_MASK & HostAbi.CAP_FILES) != 0L, "CAP_ENGINE_MASK includes CAP_FILES");
        check(HostAbi.CAP_CACHE == (1L << 19), "CAP_CACHE is bit 19");
        check((HostAbi.CAP_ENGINE_MASK & HostAbi.CAP_CACHE) != 0L, "CAP_ENGINE_MASK includes CAP_CACHE");
        check((HostAbi.CAP_HOST_MASK & HostAbi.CAP_CACHE) == 0L, "CAP_HOST_MASK excludes CAP_CACHE");
        check("marrow.audio_mirror_ring".equals(HostCoreRuntime.CFG_AUDIO_MIRROR_RING), "audio mirror config key");
        check("marrow.audio_cmd_ring".equals(HostCoreRuntime.CFG_AUDIO_CMD_RING), "audio cmd config key");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_WINDOW, false), "client targets Window");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_WINDOW, true), "dedicated server skips Window");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_INPUT_CONSTANTS, false), "client full set targets InputConstants");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_INPUT_CONSTANTS, true), "dedicated server skips InputConstants");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_TEXT_INPUT_MANAGER, false), "client full set targets TextInputManager");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_TEXT_INPUT_MANAGER, true), "dedicated server skips TextInputManager");
        // Agent-off runs must not install any agent-only or headless-agent hooks (zero overhead).
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_TEXT_INPUT_MANAGER, false, false, false), "agent=false skips TextInputManager");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_TEXT_INPUT_MANAGER, false, false, true), "agent=false headless=true skips TextInputManager");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_INPUT_CONSTANTS, false, false, true), "agent=false skips InputConstants");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_WINDOW, false, false, true).stream()
            .noneMatch(h -> "isFocused".equals(h.methodName())), "agent=false skips Window.isFocused");
        // Non-headless agent runs track TextInputManager only, never faking focus or isKeyDown.
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_TEXT_INPUT_MANAGER, false, true, false), "agent=true targets TextInputManager");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_INPUT_CONSTANTS, false, true, false), "headless=false skips InputConstants");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_WINDOW, false, true, false).stream()
            .noneMatch(h -> "isFocused".equals(h.methodName())), "headless=false skips Window.isFocused");
        // Headless agent runs install Window.isFocused (vetoReturnTrue), InputConstants.isKeyDown (vetoReturnTrue), and TextInputManager.
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_WINDOW, false, true, true).stream()
            .anyMatch(h -> "isFocused".equals(h.methodName()) && h.vetoReturnTrue() && !h.invertVeto()),
            "headless+agent hooks Window.isFocused returning true");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_INPUT_CONSTANTS, false, true, true).stream()
            .anyMatch(h -> "isKeyDown".equals(h.methodName()) && h.vetoReturnTrue() && !h.invertVeto()),
            "headless+agent hooks InputConstants.isKeyDown returning true");
        check(Mc264Hooks.hooksFor(Mc264Hooks.CLS_TEXT_INPUT_MANAGER, false, true, true).size() == 2,
            "agent hooks TextInputManager startTextInput(Object) and stopTextInput()");
        check(clientTargets.containsAll(serverTargets), "client targets include all server targets");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_DEFAULT_ATTRIBUTES, true), "server targets DefaultAttributes");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_ENTITY_RENDERERS, false), "client targets EntityRenderers");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_ENTITY_RENDERERS, true), "dedicated server skips EntityRenderers");
        check("marrow.entity_mirror_ring".equals(HostCoreRuntime.CFG_ENTITY_MIRROR_RING), "entity mirror config key");
        check(HostCoreRuntime.ENTITY_MIRROR_RING_CAPACITY == 512L * 1024L, "entity mirror ring capacity is 512 KiB");
        check("minecraft:speed".equals(HostCoreRuntime.canonicalVanillaEffectId(1)), "canonicalVanillaEffectId(1)");
        check(HostCoreRuntime.canonicalVanillaEffectId(0) == null, "canonicalVanillaEffectId(0) is null");
        McntDefs.EnchantmentDef enc = new McntDefs.EnchantmentDef(0, "marrow:test", 1L, 0, 11, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0);
        check(McntDefs.synthesizeEnchantmentJson(enc, HostAbi.MC_26_4_1, "marrow:test") != null, "McntDefs accepts MC_26_4_1");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_PLAYER_LIST, true), "server targets PlayerList");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CONNECTION, true), "server targets Connection");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_CONNECTION, false), "client targets Connection");
        check("marrow.bulk_net_tx_ring".equals(HostCoreRuntime.CFG_BULK_NET_TX_RING), "bulk net tx config key");
        check("marrow.bulk_net_rx_ring".equals(HostCoreRuntime.CFG_BULK_NET_RX_RING), "bulk net rx config key");
        check(HostCoreRuntime.BULK_NET_RING_CAPACITY == 8L * 1024L * 1024L, "bulk net ring capacity is 8 MiB");
        check(!Mc264Hooks.isTargetClass(Mc264Hooks.CLS_MINECRAFT, true), "dedicated server skips Minecraft client");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_MINECRAFT, false), "client targets Minecraft");
        check(Mc264Hooks.isTargetClass(Mc264Hooks.CLS_REGISTRY_BUILDER, true), "server targets BuiltinRegistryBuilder");
        check(Mc264Hooks.patchClass("java/lang/Object", new byte[0], false, null) == null, "untargeted returns null");
        check(HostCoreAgent.parseMcVersion("26.4.1") == HostAbi.MC_26_4_1, "parseMcVersion(26.4.1) == MC_26_4_1");
        check(HostAbi.MC_26_4_1 == 260401, "MC_26_4_1 == 260401");
        testDecodeBlocksFromMcnt();
        testDecodeEntitySeatsFromMcnt();
        testShapesSoundsTabsAndMultiClot();
        testVersionPolicy();
        testHeadlessSdl3Synthetic();
        testNonSaveableMountHooksSynthetic();
        Path tmpGame = Files.createTempDirectory("marrow-mc264-test-");
        HostCoreRuntime rt = new HostCoreRuntime(new FfmNativeBackend(), tmpGame, HostAbi.MC_26_4_1, true, false, false);
        try {
            byte[] eName = "marrow:drone".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] fName = "marrow:haste".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            int entOff = ItemDef88.MCNT_HEADER_AND_DIR_BYTES;
            int effOff = entOff + McntDefs.STRIDE_ENTITY;
            int poolOff = effOff + McntDefs.STRIDE_EFFECT;
            int total = poolOff + eName.length + fName.length;
            java.nio.ByteBuffer mb = java.nio.ByteBuffer.allocate(total).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            mb.putInt(0, ItemDef88.MCNT_MAGIC);
            mb.putInt(4, ItemDef88.MCNT_VERSION);
            mb.putInt(12, ItemDef88.MCNT_TABLE_COUNT);
            mb.putLong(16, total);
            mb.putInt(24, poolOff);
            mb.putInt(28, eName.length + fName.length);
            int dEnt = ItemDef88.MCNT_HEADER_BYTES + McntDefs.TBL_ENTITY * ItemDef88.MCNT_DIR_ENTRY_BYTES;
            mb.putInt(dEnt, entOff);
            mb.putInt(dEnt + 4, 1);
            mb.putInt(dEnt + 8, McntDefs.STRIDE_ENTITY);
            mb.putLong(entOff, Xxh64.hash("marrow:drone"));
            mb.putInt(entOff + 8, 0);
            mb.putInt(entOff + 12, eName.length);
            mb.putFloat(entOff + 16, 0.8f);
            mb.putFloat(entOff + 20, 0.8f);
            mb.putFloat(entOff + 24, 0.4f);
            mb.putFloat(entOff + 28, 30.0f);
            mb.putFloat(entOff + 32, 0.25f);
            mb.putFloat(entOff + 36, 4.0f);
            mb.putFloat(entOff + 40, 2.0f);
            int dEff = ItemDef88.MCNT_HEADER_BYTES + McntDefs.TBL_EFFECT * ItemDef88.MCNT_DIR_ENTRY_BYTES;
            mb.putInt(dEff, effOff);
            mb.putInt(dEff + 4, 1);
            mb.putInt(dEff + 8, McntDefs.STRIDE_EFFECT);
            mb.putLong(effOff, Xxh64.hash("marrow:haste"));
            mb.putInt(effOff + 8, eName.length);
            mb.putInt(effOff + 12, fName.length);
            mb.position(poolOff);
            mb.put(eName);
            mb.put(fName);
            rt.loadContentDefs(mb.array());
            McntDefs.EntityDef[] eds = rt.entityDefs();
            McntDefs.EffectDef[] fds = rt.effectDefs();
            check(eds.length == 1 && "marrow:drone".equals(eds[0].id) && eds[0].maxHp == 30.0f, "loadContentDefs parsed EntityDef");
            check(fds.length == 1 && "marrow:haste".equals(fds[0].id), "loadContentDefs parsed EffectDef");
            byte[] mem1 = new byte[16];
            mem1[0] = 'M'; mem1[1] = 'E'; mem1[2] = 'M'; mem1[3] = '1';
            check(rt.publishEntityMirrorBatch(mem1, 0, mem1.length), "publishEntityMirrorBatch enqueued");
            check(rt.entityMirrorRing() != null, "entityMirrorRing allocated");
            byte[] mmn1 = new byte[40];
            mmn1[0] = 'M'; mmn1[1] = 'M'; mmn1[2] = 'N'; mmn1[3] = '1';
            check(rt.publishMenuMirrorSnapshot(mmn1, 0, mmn1.length), "publishMenuMirrorSnapshot enqueued");
            OffHeapRegion mmRegion = rt.menuMirrorRing();
            check(mmRegion != null, "menuMirrorRing allocated");
            int mmn1MaxBytes = 64 + 512 * 24 + 256 * 4 + 128 * 104;
            check(mmn1MaxBytes == 26688 && mmn1MaxBytes * 2L < HostCoreRuntime.MENU_MIRROR_RING_CAPACITY,
                "max MMN1 snapshot (with 128 offers) fits twice inside 64 KiB ring");
            byte[] mmn1Max = new byte[mmn1MaxBytes];
            mmn1Max[0] = 'M'; mmn1Max[1] = 'M'; mmn1Max[2] = 'N'; mmn1Max[3] = '1';
            mmn1Max[4] = 1; // MMN1_FLAG_OPEN
            mmn1Max[36] = (byte) 128; // offer_count = 128
            check(rt.publishMenuMirrorSnapshot(mmn1Max, 0, mmn1Max.length), "publishMenuMirrorSnapshot max-size enqueued");
            DualSpscRing mmRing = DualSpscRing.attach(mmRegion);
            byte[] mmPop = new byte[mmn1MaxBytes];
            check(mmRing.tryPop(mmPop) == 40, "menuMirrorRing pops 40 B closed MMN1");
            check(mmRing.tryPop(mmPop) == mmn1MaxBytes && (mmPop[36] & 0xFF) == 128,
                "menuMirrorRing pops 26688 B max MMN1 with offer_count=128");
            OffHeapRegion maRegion = rt.menuActionRing();
            check(maRegion != null, "menuActionRing allocated");
            DualSpscRing maRing = DualSpscRing.attach(maRegion);
            byte[] mma1 = new byte[24];
            mma1[0] = 'M'; mma1[1] = 'M'; mma1[2] = 'A'; mma1[3] = '1';
            mma1[4] = 2; // MMA1_OP_BUTTON
            mma1[8] = 7; // container_id
            mma1[12] = 3; // button
            check(maRing.tryPush(mma1), "menuActionRing push");
            byte[] mma1Trade = new byte[24];
            mma1Trade[0] = 'M'; mma1Trade[1] = 'M'; mma1Trade[2] = 'A'; mma1Trade[3] = '1';
            mma1Trade[4] = 4; // MMA1_OP_SELECT_TRADE
            mma1Trade[8] = 9; // container_id
            mma1Trade[20] = 5; // offer_index
            check(maRing.tryPush(mma1Trade), "menuActionRing push select_trade");
            byte[] popped = new byte[24];
            check(rt.pollMenuAction(popped) == 24 && popped[4] == 2 && popped[8] == 7 && popped[12] == 3, "pollMenuAction FIFO");
            check(rt.pollMenuAction(popped) == 24 && popped[4] == 4 && popped[8] == 9 && popped[20] == 5, "pollMenuAction FIFO select_trade");
            check(rt.pollMenuAction(popped) == -1, "pollMenuAction empty");
            check(maRing.tryPush(mma1), "menuActionRing push before clear");
            rt.clearMenuActionRing();
            check(rt.pollMenuAction(popped) == -1, "clearMenuActionRing discards unread");
        } finally {
            rt.shutdown();
            Files.walk(tmpGame).sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (java.io.IOException ignored) {}
            });
        }

        Path jarPath = findMc264Jar();
        int verified = 0;
        if (jarPath != null) {
            try (JarFile jar = new JarFile(jarPath.toFile())) {
                ClassHierarchyResolver resolver = ClassFileHooker.offlineResolver(ClassFileHooker.resolverForJar(jar));
                for (String internal : clientTargets) {
                    JarEntry entry = jar.getJarEntry(internal + ".class");
                    check(entry != null, "26.4.1 JAR contains " + internal);
                    byte[] raw;
                    try (InputStream in = jar.getInputStream(entry)) {
                        raw = in.readAllBytes();
                    }
                    byte[] patched = Mc264Hooks.patchClass(internal, raw, false, resolver);
                    check(patched != null && patched.length > 0, "patched " + internal);
                    Set<String> baseline = new java.util.HashSet<>();
                    for (VerifyError e : ClassFileHooker.verify(raw, resolver)) {
                        baseline.add(String.valueOf(e.getMessage()).replaceAll(" @\\d+", " @*"));
                    }
                    List<VerifyError> newErrs = ClassFileHooker.verify(patched, resolver).stream()
                        .filter(e -> !baseline.contains(String.valueOf(e.getMessage()).replaceAll(" @\\d+", " @*")))
                        .toList();
                    check(newErrs.isEmpty(), "ClassFile.verify introduced errors in " + internal + ": " + newErrs);
                    if (Mc264Hooks.CLS_LEVEL_RENDERER.equals(internal)) {
                        List<String> seq = new ArrayList<>();
                        ClassModel lrm = ClassFile.of().parse(patched);
                        for (java.lang.classfile.MethodModel mm : lrm.methods()) {
                            if ("lambda$addMainPass$0".equals(mm.methodName().stringValue()) && mm.code().isPresent()) {
                                for (java.lang.classfile.CodeElement el : mm.code().get()) {
                                    if (el instanceof java.lang.classfile.instruction.InvokeInstruction inv) {
                                        String n = inv.name().stringValue();
                                        if (Set.of(
                                            "onLodPrepare", "onBloodstreamMainPass", "getImprovedFogTextures",
                                            "executeSolid", "onLodRenderOpaque", "blitSky",
                                            "onLodRenderTranslucent", "executeClassicTransparency",
                                            "onLodRenderTranslucentOit", "executeOit", "executeOutline"
                                        ).contains(n)) {
                                            seq.add(n);
                                        }
                                    }
                                }
                            }
                        }
                        List<String> expected = List.of(
                            "onLodPrepare", "onBloodstreamMainPass", "getImprovedFogTextures",
                            "executeSolid", "onLodRenderOpaque", "blitSky",
                            "onLodRenderTranslucent", "executeClassicTransparency",
                            "onLodRenderTranslucentOit", "executeOit", "executeOutline"
                        );
                        check(expected.equals(seq),
                            "patched 26.4.1 LevelRenderer.lambda$addMainPass$0 LOD hook order: " + seq);
                        check(Mc264Hooks.patchLevelRendererMainPass(patched, resolver) == null,
                            "patchLevelRendererMainPass is idempotent");
                    }
                    if (Mc264Hooks.CLS_CAMERA.equals(internal)) {
                        Set<String> inv = methodInvokes(patched, "update", "(Lnet/minecraft/client/DeltaTracker;)V");
                        check(inv.contains(Mc264Hooks.ADAPTER + ".onCameraDepthFar")
                            && !inv.contains("java/lang/Math.max"),
                            "patched 26.4.1 Camera.update redirects Math.max -> onCameraDepthFar: " + inv);
                    }
                    if (Mc264Hooks.CLS_FOG_RENDERER.equals(internal)) {
                        Set<String> inv = methodInvokes(patched, "updateBuffer", Mc264Hooks.DESC_FOG_UPDATE_BUFFER);
                        check(inv.contains(Mc264Hooks.ADAPTER + ".onFogUpdateBuffer"),
                            "patched 26.4.1 FogRenderer.updateBuffer invokes onFogUpdateBuffer: " + inv);
                    }
                    if (Mc264Hooks.CLS_ENTITY.equals(internal)) {
                        Set<String> inv = methodInvokes(patched, "startRiding", "(Lnet/minecraft/world/entity/Entity;ZZ)Z");
                        check(inv.contains(Mc264Hooks.ADAPTER + ".canEntityAcceptServerRider")
                                && !inv.contains(Mc264Hooks.CLS_ENTITY_TYPE + ".canSerialize"),
                            "patched 26.4.1 Entity.startRiding redirects EntityType.canSerialize");
                        check(methodInvokes(patched, "collide",
                                "(Lnet/minecraft/world/phys/Vec3;)Lnet/minecraft/world/phys/Vec3;")
                                .contains(Mc264Hooks.ENTITY_MOVES + ".collide"),
                            "patched 26.4.1 Entity.collide asks EntityMoves first");
                    } else if (Mc264Hooks.CLS_SERVER_ENTITY_CALLBACKS.equals(internal)) {
                        for (String name : List.of("onTrackingStart", "onTrackingEnd")) {
                            check(methodInvokes(patched, name, "(Lnet/minecraft/world/entity/Entity;)V")
                                    .contains(Mc264Hooks.ENTITY_MOVES + "." + name),
                                "patched 26.4.1 ServerLevel.EntityCallbacks." + name + " calls EntityMoves");
                        }
                    } else if (Mc264Hooks.CLS_CONNECTION.equals(internal)) {
                        check(methodInvokes(patched, "channelActive", "(Lio/netty/channel/ChannelHandlerContext;)V")
                                .contains(Mc264Hooks.BULK_NET + ".onChannelActive"),
                            "patched 26.4.1 Connection.channelActive calls Mc264BulkNet.onChannelActive");
                        check(methodInvokes(patched, "channelInactive", "(Lio/netty/channel/ChannelHandlerContext;)V")
                                .contains(Mc264Hooks.BULK_NET + ".onChannelInactive"),
                            "patched 26.4.1 Connection.channelInactive calls Mc264BulkNet.onChannelInactive");
                    } else if (Mc264Hooks.CLS_PLAYER_LIST.equals(internal)) {
                        Set<String> inv = methodInvokes(patched, "placeNewPlayer",
                            "(Lnet/minecraft/network/Connection;Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/server/network/CommonListenerCookie;)V");
                        check(inv.contains(Mc264Hooks.BULK_NET + ".onPlaceNewPlayer")
                                && inv.contains(Mc264Hooks.ADAPTER + ".onPlayerJoin"),
                            "patched 26.4.1 PlayerList.placeNewPlayer calls Mc264BulkNet.onPlaceNewPlayer and onPlayerJoin");
                    } else if (Mc264Hooks.CLS_ORE_FEATURE.equals(internal)) {
                        check(methodInvokes(patched, "place",
                                "(Lnet/minecraft/world/level/WorldGenLevel;Lnet/minecraft/world/level/chunk/ChunkGenerator;Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;)Z")
                                .contains(Mc264Hooks.ENTITY_MOVES + ".onOrePlace"),
                            "patched 26.4.1 OreFeature.place calls EntityMoves");
                    } else if (Mc264Hooks.CLS_SERVER_PLAYER.equals(internal)) {
                        Set<String> inv = methodInvokes(patched, "saveParentVehicle",
                            "(Lnet/minecraft/world/level/storage/ValueOutput;)V");
                        check(inv.contains(Mc264Hooks.ADAPTER + ".shouldSkipSaveParentVehicle"),
                            "patched 26.4.1 ServerPlayer.saveParentVehicle calls shouldSkipSaveParentVehicle");
                        Set<String> dieInv = methodInvokes(patched, "die",
                            "(Lnet/minecraft/world/damagesource/DamageSource;)V");
                        check(dieInv.contains(Mc264Hooks.ADAPTER + ".onServerPlayerDie"),
                            "patched 26.4.1 ServerPlayer.die calls onServerPlayerDie");
                    } else if (Mc264Hooks.CLS_SERVER_PLAYER_GAME_MODE.equals(internal)) {
                        Set<String> inv = methodInvokes(patched, "destroyBlock", "(Lnet/minecraft/core/BlockPos;)Z");
                        check(inv.contains(Mc264Hooks.ADAPTER + ".onBeforeDestroyBlock")
                                && inv.contains(Mc264Hooks.ADAPTER + ".onAfterDestroyBlock"),
                            "patched 26.4.1 ServerPlayerGameMode.destroyBlock brackets with onBefore/onAfterDestroyBlock");
                        boolean hasCatchAll = false;
                        for (java.lang.classfile.MethodModel mm : ClassFile.of().parse(patched).methods()) {
                            if ("destroyBlock".equals(mm.methodName().stringValue()) && mm.code().isPresent()) {
                                hasCatchAll = mm.code().get().exceptionHandlers().stream()
                                    .anyMatch(eh -> eh.catchType().isEmpty());
                            }
                        }
                        check(hasCatchAll, "patched 26.4.1 destroyBlock installs catch-all FINALLY handler");
                    } else if (Mc264Hooks.CLS_SERVER.equals(internal)) {
                        ClassModel sm = ClassFile.of().parse(patched);
                        int iBefore = -1, iSave = -1, iStop = -1, stopCalls = 0;
                        boolean sawTypedBeforeCatchAll = false;
                        boolean hasCatchAll = false;
                        for (java.lang.classfile.MethodModel mm : sm.methods()) {
                            if (!"stopServer".equals(mm.methodName().stringValue()) || mm.code().isEmpty()) continue;
                            int k = 0;
                            for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                                if (ce instanceof java.lang.classfile.instruction.InvokeInstruction ii) {
                                    String n = ii.name().stringValue();
                                    if ("onBeforeServerStop".equals(n) && iBefore < 0) iBefore = k;
                                    if ("saveAllChunks".equals(n)) iSave = k;
                                    if ("onServerStop".equals(n)) {
                                        if (iStop < 0) iStop = k;
                                        stopCalls++;
                                    }
                                    k++;
                                }
                            }
                            int lastTyped = -1, firstCatchAll = -1, ei = 0;
                            for (java.lang.classfile.instruction.ExceptionCatch eh : mm.code().get().exceptionHandlers()) {
                                if (eh.catchType().isPresent()) {
                                    lastTyped = ei;
                                } else if (firstCatchAll < 0) {
                                    firstCatchAll = ei;
                                }
                                ei++;
                            }
                            hasCatchAll = firstCatchAll >= 0;
                            sawTypedBeforeCatchAll = hasCatchAll && (lastTyped < 0 || lastTyped < firstCatchAll);
                        }
                        check(iBefore >= 0 && iSave > iBefore && iStop > iSave && stopCalls >= 2,
                            "patched 26.4.1 stopServer orders onBeforeServerStop < saveAllChunks < onServerStop (return + finally)");
                        check(hasCatchAll && sawTypedBeforeCatchAll,
                            "patched 26.4.1 stopServer places catch-all FINALLY after original typed handlers");
                    } else if (Mc264Hooks.CLS_ENTITY_STORAGE.equals(internal)) {
                        Set<String> inv = methodInvokes(patched, "storeEntities",
                            "(Lnet/minecraft/world/level/entity/ChunkEntities;)V");
                        check(inv.contains(Mc264Hooks.ADAPTER + ".onStoreChunkEntities")
                                && !inv.contains("net/minecraft/nbt/CompoundTag.put"),
                            "patched 26.4.1 EntityStorage.storeEntities redirects CompoundTag.put");
                    } else if (Mc264Hooks.CLS_LEVEL_CHUNK.equals(internal)) {
                        java.lang.classfile.ClassModel lcm = java.lang.classfile.ClassFile.of().parse(patched);
                        int promotedCalls = 0;
                        int unsavedCalls = 0;
                        int otherInitPromotedCalls = 0;
                        String promoDesc = "(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ProtoChunk;Lnet/minecraft/world/level/chunk/LevelChunk$PostLoadProcessor;)V";
                        for (java.lang.classfile.MethodModel mm : lcm.methods()) {
                            if (mm.code().isEmpty()) {
                                continue;
                            }
                            String mn = mm.methodName().stringValue();
                            String md = mm.methodType().stringValue();
                            for (java.lang.classfile.CodeElement el : mm.code().get()) {
                                if (el instanceof java.lang.classfile.instruction.InvokeInstruction inv
                                    && "com/marrow/mc264/Mc264Adapter".equals(inv.owner().asInternalName())) {
                                    if ("onLevelChunkPromoted".equals(inv.name().stringValue())) {
                                        if ("<init>".equals(mn) && promoDesc.equals(md)) {
                                            promotedCalls++;
                                        } else {
                                            otherInitPromotedCalls++;
                                        }
                                    } else if ("onLevelChunkUnsavedListenerSet".equals(inv.name().stringValue())
                                        && "setUnsavedListener".equals(mn)) {
                                        unsavedCalls++;
                                    }
                                }
                            }
                        }
                        check(promotedCalls == 1, "patched LevelChunk ProtoChunk <init> calls onLevelChunkPromoted once, got " + promotedCalls);
                        check(otherInitPromotedCalls == 0, "other LevelChunk constructors skip onLevelChunkPromoted, got " + otherInitPromotedCalls);
                        check(unsavedCalls == 1, "patched LevelChunk.setUnsavedListener calls onLevelChunkUnsavedListenerSet once, got " + unsavedCalls);
                    } else if (Mc264Hooks.CLS_CREATIVE_SCREEN.equals(internal)) {
                        Set<String> initInv = methodInvokes(patched, "init", "()V");
                        check(initInv.contains(Mc264Hooks.CREATIVE_TAB_PAGES + ".visibleTabs")
                                && !initInv.contains(Mc264Hooks.CLS_CREATIVE_MODE_TABS + ".tabs"),
                            "patched 26.4.1 CreativeModeInventoryScreen.init redirects CreativeModeTabs.tabs");
                        boolean sawSelectedTabIntoVisibleTabs = false;
                        for (java.lang.classfile.MethodModel mm : ClassFile.of().parse(patched).methods()) {
                            if ("init".equals(mm.methodName().stringValue())
                                && "()V".equals(mm.methodType().stringValue())
                                && mm.code().isPresent()) {
                                java.lang.classfile.CodeElement prev = null;
                                for (java.lang.classfile.CodeElement el : mm.code().get()) {
                                    if (el instanceof java.lang.classfile.instruction.InvokeInstruction ii
                                        && Mc264Hooks.CREATIVE_TAB_PAGES.equals(ii.owner().asInternalName())
                                        && "visibleTabs".equals(ii.name().stringValue())
                                        && "(Lnet/minecraft/world/item/CreativeModeTab;)Ljava/util/List;".equals(ii.type().stringValue())
                                        && prev instanceof java.lang.classfile.instruction.FieldInstruction fi
                                        && fi.opcode() == java.lang.classfile.Opcode.GETSTATIC
                                        && Mc264Hooks.CLS_CREATIVE_SCREEN.equals(fi.owner().asInternalName())
                                        && "selectedTab".equals(fi.name().stringValue())) {
                                        sawSelectedTabIntoVisibleTabs = true;
                                    }
                                    if (el instanceof java.lang.classfile.Instruction) {
                                        prev = el;
                                    }
                                }
                            }
                        }
                        check(sawSelectedTabIntoVisibleTabs,
                            "patched 26.4.1 CreativeModeInventoryScreen.init passes getstatic selectedTab to visibleTabs");
                        check(initInv.contains(Mc264Hooks.CREATIVE_TAB_PAGES + ".displayRow")
                                && !initInv.contains(Mc264Hooks.CLS_CREATIVE_MODE_TAB + ".row"),
                            "patched 26.4.1 CreativeModeInventoryScreen.init redirects CreativeModeTab.row");
                        check(initInv.contains(Mc264Hooks.CREATIVE_TAB_PAGES + ".displayColumn")
                                && !initInv.contains(Mc264Hooks.CLS_CREATIVE_MODE_TAB + ".column"),
                            "patched 26.4.1 CreativeModeInventoryScreen.init redirects CreativeModeTab.column");
                        check(initInv.contains(Mc264Hooks.CREATIVE_TAB_PAGES + ".onAfterInit"),
                            "patched 26.4.1 CreativeModeInventoryScreen.init calls onAfterInit");
                        Set<String> bgInv = methodInvokes(patched, "extractBackground",
                            "(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V");
                        check(bgInv.contains(Mc264Hooks.CREATIVE_TAB_PAGES + ".displayRow")
                                && !bgInv.contains(Mc264Hooks.CLS_CREATIVE_MODE_TAB + ".row"),
                            "patched 26.4.1 CreativeModeInventoryScreen.extractBackground redirects CreativeModeTab.row");
                        check(methodInvokes(patched, "showTab", "(Lnet/minecraft/world/item/CreativeModeTab;)V")
                                .contains(Mc264Hooks.CREATIVE_TAB_PAGES + ".onShowTab"),
                            "patched 26.4.1 CreativeModeInventoryScreen.showTab calls onShowTab");
                        check(methodInvokes(patched, "selectTab", "(Lnet/minecraft/world/item/CreativeModeTab;)V")
                                .contains(Mc264Hooks.CREATIVE_TAB_PAGES + ".onSelectTab"),
                            "patched 26.4.1 CreativeModeInventoryScreen.selectTab calls onSelectTab");
                        check(methodInvokes(patched, "extractRenderState", "(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V")
                                .contains(Mc264Hooks.CREATIVE_TAB_PAGES + ".onExtractRenderState"),
                            "patched 26.4.1 CreativeModeInventoryScreen.extractRenderState calls onExtractRenderState");
                        check(methodInvokes(patched, "mouseClicked", "(Lnet/minecraft/client/input/MouseButtonEvent;Z)Z")
                                .contains(Mc264Hooks.CREATIVE_TAB_PAGES + ".onMouseClicked"),
                            "patched 26.4.1 CreativeModeInventoryScreen.mouseClicked calls onMouseClicked");
                        check(methodInvokes(patched, "hasClickedOutside", "(DD)Z")
                                .contains(Mc264Hooks.CREATIVE_TAB_PAGES + ".isTabBarOrPageButtonOver"),
                            "patched 26.4.1 CreativeModeInventoryScreen.hasClickedOutside calls isTabBarOrPageButtonOver");
                        check(methodInvokes(patched, "removed", "()V")
                                .contains(Mc264Hooks.CREATIVE_TAB_PAGES + ".onRemoved"),
                            "patched 26.4.1 CreativeModeInventoryScreen.removed calls onRemoved");
                    } else if (Mc264Hooks.CLS_CLIENT_PACKET_LISTENER.equals(internal)) {
                        for (String[] spec : new String[][] {
                            { "handleLogin", "(Lnet/minecraft/network/protocol/game/ClientboundLoginPacket;)V", "onClientLogin" },
                            { "handleRespawn", "(Lnet/minecraft/network/protocol/game/ClientboundRespawnPacket;)V", "onClientRespawn" },
                        }) {
                            java.util.List<String> order = new java.util.ArrayList<>();
                            for (java.lang.classfile.MethodModel mm : java.lang.classfile.ClassFile.of().parse(patched).methods()) {
                                if (spec[0].equals(mm.methodName().stringValue())
                                    && spec[1].equals(mm.methodType().stringValue())
                                    && mm.code().isPresent()) {
                                    for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                                        if (ce instanceof java.lang.classfile.instruction.InvokeInstruction inv) {
                                            order.add(inv.owner().asInternalName() + "." + inv.name().stringValue());
                                        }
                                    }
                                }
                            }
                            int setLvlIdx = order.indexOf("net/minecraft/client/Minecraft.setLevel");
                            int hookIdx = order.indexOf(Mc264Hooks.WORLD_IDENTITY_CLIENT + "." + spec[2]);
                            check(setLvlIdx >= 0 && hookIdx > setLvlIdx,
                                "patched 26.4.1 ClientPacketListener." + spec[0] + " calls " + spec[2]
                                    + " after Minecraft.setLevel: " + order);
                        }
                        check(Mc264Hooks.patchClass(internal, raw, true, resolver) == null,
                            "dedicated server skips patching 26.4.1 ClientPacketListener");
                    } else if (Mc264Hooks.CLS_TEXTURE_ATLAS.equals(internal)) {
                        var inv = methodInvokes(patched, "upload",
                            "(Lnet/minecraft/client/renderer/texture/SpriteLoader$Preparations;)V");
                        check(inv.contains(Mc264Hooks.BLOCK_APPEARANCE + ".onTextureAtlasUploadHead"),
                            "patched 26.4.1 TextureAtlas.upload calls onTextureAtlasUploadHead");
                        check(inv.contains(Mc264Hooks.ADAPTER + ".onTextureAtlasUpload"),
                            "patched 26.4.1 TextureAtlas.upload keeps onTextureAtlasUpload tail");
                        check(Mc264Hooks.patchClass(internal, raw, true, resolver) == null,
                            "dedicated server skips patching 26.4.1 TextureAtlas");
                    } else if (Mc264Hooks.CLS_SPRITE_CONTENTS.equals(internal)) {
                        check(methodInvokes(patched, "uploadFirstFrame",
                                "(Lcom/mojang/renderpearl/api/textures/GpuTexture;I)V")
                                .contains(Mc264Hooks.BLOCK_APPEARANCE + ".onSpriteUploadFirstFrame"),
                            "patched 26.4.1 SpriteContents.uploadFirstFrame calls onSpriteUploadFirstFrame");
                        check(methodInvokes(patched, "createAnimationState",
                                "(Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;I)Lnet/minecraft/client/renderer/texture/SpriteContents$AnimationState;")
                                .contains(Mc264Hooks.BLOCK_APPEARANCE + ".onSpriteCreateAnimationState"),
                            "patched 26.4.1 SpriteContents.createAnimationState calls onSpriteCreateAnimationState");
                        boolean readsOriginal = false;
                        for (java.lang.classfile.MethodModel mm : java.lang.classfile.ClassFile.of().parse(patched).methods()) {
                            if ("uploadFirstFrame".equals(mm.methodName().stringValue()) && mm.code().isPresent()) {
                                for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                                    if (ce instanceof java.lang.classfile.instruction.FieldInstruction fi
                                        && "originalImage".equals(fi.name().stringValue())
                                        && "Lcom/mojang/blaze3d/platform/NativeImage;".equals(fi.type().stringValue())) {
                                        readsOriginal = true;
                                    }
                                }
                            }
                        }
                        check(readsOriginal, "patched 26.4.1 SpriteContents.uploadFirstFrame reads originalImage");
                        check(Mc264Hooks.patchClass(internal, raw, true, resolver) == null,
                            "dedicated server skips patching 26.4.1 SpriteContents");
                    } else if (Mc264Hooks.CLS_MODEL_MANAGER.equals(internal)) {
                        check(methodInvokes(patched, "apply",
                                "(Lnet/minecraft/client/resources/model/ModelManager$ReloadState;)V")
                                .contains(Mc264Hooks.BLOCK_APPEARANCE + ".onModelManagerApply"),
                            "patched 26.4.1 ModelManager.apply calls onModelManagerApply");
                        check(Mc264Hooks.patchClass(internal, raw, true, resolver) == null,
                            "dedicated server skips patching 26.4.1 ModelManager");
                    } else if (Mc264Hooks.CLS_MINECRAFT.equals(internal)) {
                        check(methodInvokes(patched, "onResourceLoadFinished",
                                "(Lnet/minecraft/client/GameLoadCookie;)V")
                                .contains(Mc264Hooks.BLOCK_APPEARANCE + ".onResourceLoadFinished"),
                            "patched 26.4.1 Minecraft.onResourceLoadFinished calls onResourceLoadFinished");
                        check(Mc264Hooks.patchClass(internal, raw, true, resolver) == null,
                            "dedicated server skips patching 26.4.1 Minecraft");
                    } else if (Mc264Hooks.CLS_CLIENT_LEVEL.equals(internal)) {
                        check(methodInvokes(patched, "getBlockStatePredictionHandler",
                                "()Lnet/minecraft/client/multiplayer/prediction/BlockStatePredictionHandler;")
                                .contains(Mc264Hooks.ADAPTER + ".onClientPredictionHandler"),
                            "patched 26.4.1 ClientLevel.getBlockStatePredictionHandler calls onClientPredictionHandler");
                        java.util.List<String> ackOrder = new java.util.ArrayList<>();
                        for (java.lang.classfile.MethodModel mm : java.lang.classfile.ClassFile.of().parse(patched).methods()) {
                            if ("handleBlockChangedAck".equals(mm.methodName().stringValue())
                                && "(I)V".equals(mm.methodType().stringValue())
                                && mm.code().isPresent()) {
                                for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                                    if (ce instanceof java.lang.classfile.instruction.InvokeInstruction inv) {
                                        ackOrder.add(inv.owner().asInternalName() + "." + inv.name().stringValue());
                                    }
                                }
                            }
                        }
                        int endIdx = ackOrder.indexOf(
                            "net/minecraft/client/multiplayer/prediction/BlockStatePredictionHandler.endPredictionsUpTo");
                        int hookIdx = ackOrder.indexOf(Mc264Hooks.ADAPTER + ".onClientBlockChangedAck");
                        check(endIdx >= 0 && hookIdx > endIdx,
                            "patched 26.4.1 ClientLevel.handleBlockChangedAck calls onClientBlockChangedAck after endPredictionsUpTo: "
                                + ackOrder);
                        check(Mc264Hooks.patchClass(internal, raw, true, resolver) == null,
                            "dedicated server skips patching 26.4.1 ClientLevel");
                    } else if (Mc264Hooks.CLS_CLIENT_CHUNK_CACHE.equals(internal)) {
                        java.util.List<String> bioOrder = new java.util.ArrayList<>();
                        for (java.lang.classfile.MethodModel mm : java.lang.classfile.ClassFile.of().parse(patched).methods()) {
                            if ("replaceBiomes".equals(mm.methodName().stringValue())
                                && "(IILnet/minecraft/network/FriendlyByteBuf;)V".equals(mm.methodType().stringValue())
                                && mm.code().isPresent()) {
                                for (java.lang.classfile.CodeElement ce : mm.code().get()) {
                                    if (ce instanceof java.lang.classfile.instruction.InvokeInstruction inv) {
                                        bioOrder.add(inv.owner().asInternalName() + "." + inv.name().stringValue());
                                    }
                                }
                            }
                        }
                        int lcIdx = bioOrder.indexOf("net/minecraft/world/level/chunk/LevelChunk.replaceBiomes");
                        int hookIdx = bioOrder.lastIndexOf(Mc264Hooks.ADAPTER + ".onClientBiomesReplaced");
                        check(lcIdx >= 0 && hookIdx > lcIdx,
                            "patched 26.4.1 ClientChunkCache.replaceBiomes calls onClientBiomesReplaced after LevelChunk.replaceBiomes: "
                                + bioOrder);
                        check(Mc264Hooks.patchClass(internal, raw, true, resolver) == null,
                            "dedicated server skips patching 26.4.1 ClientChunkCache");
                    } else if (Mc264Hooks.CLS_ABSTRACT_SIGN_EDIT_SCREEN.equals(internal)) {
                        check(methodInvokes(patched, "init", "()V")
                                .contains(Mc264Hooks.SCREEN_TEXT + ".onSignEditInit"),
                            "patched 26.4.1 AbstractSignEditScreen.init calls onSignEditInit");
                        check(methodInvokes(patched, "removed", "()V")
                                .contains(Mc264Hooks.SCREEN_TEXT + ".onSignEditRemoved"),
                            "patched 26.4.1 AbstractSignEditScreen.removed calls onSignEditRemoved");
                        check(Mc264Hooks.patchClass(internal, raw, true, resolver) == null,
                            "dedicated server skips patching 26.4.1 AbstractSignEditScreen");
                    } else if (Mc264Hooks.CLS_BOOK_EDIT_SCREEN.equals(internal)) {
                        check(methodInvokes(patched, "updatePageContent", "()V")
                                .contains(Mc264Hooks.SCREEN_TEXT + ".onBookPageUpdated"),
                            "patched 26.4.1 BookEditScreen.updatePageContent calls onBookPageUpdated");
                        check(Mc264Hooks.patchClass(internal, raw, true, resolver) == null,
                            "dedicated server skips patching 26.4.1 BookEditScreen");
                    } else if (Mc264Hooks.CLS_DYNAMIC_ATLAS_ALLOCATOR.equals(internal)) {
                        check(methodInvokes(patched, "reclaimSpaceFor", "(Ljava/util/Set;)Z")
                                .contains(Mc264Hooks.CREATIVE_TAB_PAGES + ".filterReclaimSpaceFor"),
                            "patched 26.4.1 DynamicAtlasAllocator.reclaimSpaceFor calls filterReclaimSpaceFor");
                    } else if (Mc264Hooks.CLS_DEFAULT_TOOLTIP_POSITIONER.equals(internal)
                        || Mc264Hooks.CLS_MENU_TOOLTIP_POSITIONER.equals(internal)) {
                        check(methodInvokes(patched, "positionTooltip", Mc264Hooks.DESC_POSITION_TOOLTIP)
                                .contains(Mc264Hooks.BRIDGE + ".clampTooltipScreenWidth"),
                            "patched 26.4.1 " + internal + ".positionTooltip calls clampTooltipScreenWidth");
                        check(startsWithTooltipWidthClamp(patched),
                            "patched 26.4.1 " + internal + ".positionTooltip filters slot 1 at HEAD");
                        check(Mc264Hooks.patchClass(internal, raw, true, resolver) == null,
                            "dedicated server skips patching 26.4.1 " + internal);
                        if (Mc264Hooks.CLS_DEFAULT_TOOLTIP_POSITIONER.equals(internal)) {
                            testRealDefaultTooltipPositionerClamp(jar, patched);
                        }
                    } else if (Mc264Hooks.CLS_TOAST_MANAGER.equals(internal)) {
                        check(methodInvokes(patched, "extractRenderState", Mc264Hooks.DESC_TOAST_EXTRACT)
                                .contains(Mc264Hooks.BRIDGE + ".clampToastRightX"),
                            "patched 26.4.1 ToastManager.extractRenderState calls clampToastRightX");
                        check(clampsToastGuiWidth(patched),
                            "patched 26.4.1 ToastManager.extractRenderState filters guiWidth() immediately");
                        check(Mc264Hooks.patchClass(internal, raw, true, resolver) == null,
                            "dedicated server skips patching 26.4.1 ToastManager");
                    }
                    List<String[]> containerSigs = CONTAINER_MIRROR_HOOKS.get(internal);
                    if (containerSigs != null) {
                        for (String[] sig : containerSigs) {
                            verifyContainerDirtyTail(internal, raw, patched, sig[0], sig[1]);
                        }
                        if (Mc264Hooks.CLS_ABSTRACT_FURNACE_BLOCK_ENTITY.equals(internal)) {
                            testRealFurnaceSetItemExecution(patched, "real-26.4.1(client)");
                        }
                    }
                    if (Mc264Hooks.CLS_ENTITY.equals(internal)
                        || Mc264Hooks.CLS_SERVER_PLAYER.equals(internal)
                        || Mc264Hooks.CLS_SERVER_PLAYER_GAME_MODE.equals(internal)
                        || Mc264Hooks.CLS_SERVER.equals(internal)
                        || Mc264Hooks.CLS_ENTITY_STORAGE.equals(internal)
                        || Mc264Hooks.CLS_LEVEL_CHUNK.equals(internal)
                        || Mc264Hooks.CLS_BLOCK_ENTITY.equals(internal)
                        || containerSigs != null
                        || Mc264Hooks.CLS_SERVER_ENTITY_CALLBACKS.equals(internal)
                        || Mc264Hooks.CLS_ORE_FEATURE.equals(internal)) {
                        byte[] srvPatched = Mc264Hooks.patchClass(internal, raw, true, resolver);
                        check(srvPatched != null && srvPatched.length > 0, "server-patched " + internal);
                        List<VerifyError> srvErrs = ClassFileHooker.verify(srvPatched, resolver).stream()
                            .filter(e -> !baseline.contains(String.valueOf(e.getMessage()).replaceAll(" @\\d+", " @*")))
                            .toList();
                        check(srvErrs.isEmpty(), "server ClassFile.verify introduced errors in " + internal + ": " + srvErrs);
                        if (containerSigs != null) {
                            for (String[] sig : containerSigs) {
                                verifyContainerDirtyTail(internal, raw, srvPatched, sig[0], sig[1]);
                            }
                            if (Mc264Hooks.CLS_ABSTRACT_FURNACE_BLOCK_ENTITY.equals(internal)) {
                                testRealFurnaceSetItemExecution(srvPatched, "real-26.4.1(server)");
                            }
                        }
                    }
                    verified++;
                }
            }
        }
        Path classesRoot = Path.of("host", "build", "core-classes-agent");
        Path adapterClass = classesRoot.resolve("com/marrow/mc264/Mc264Adapter.class");
        if (!Files.isRegularFile(adapterClass)) {
            classesRoot = Path.of("host", "build", "core-classes-mc264");
            adapterClass = classesRoot.resolve("com/marrow/mc264/Mc264Adapter.class");
        }
        if (Files.isRegularFile(adapterClass)) {
            java.lang.classfile.ClassModel am = java.lang.classfile.ClassFile.of().parse(Files.readAllBytes(adapterClass));
            Map<String, Set<String>> exportedByOwner = new HashMap<>();
            for (String internal : clientTargets) {
                for (ClassFileHooker.Hook h : Mc264Hooks.hooksFor(internal, false)) {
                    String owner = h.targetOwner();
                    Set<String> exported = exportedByOwner.get(owner);
                    if (exported == null) {
                        Path ownerClass = classesRoot.resolve(owner + ".class");
                        if (!Files.isRegularFile(ownerClass) && Mc264Hooks.BRIDGE.equals(owner)) {
                            ownerClass = Path.of("host", "build", "core-classes-bridge").resolve(owner + ".class");
                        }
                        check(Files.isRegularFile(ownerClass), "compiled hook target class exists: " + owner);
                        java.lang.classfile.ClassModel om = java.lang.classfile.ClassFile.of()
                            .parse(Files.readAllBytes(ownerClass));
                        check(om.flags().has(java.lang.reflect.AccessFlag.PUBLIC),
                            "hook target class is public: " + owner);
                        exported = new java.util.HashSet<>();
                        for (java.lang.classfile.MethodModel mm : om.methods()) {
                            if (mm.flags().has(java.lang.reflect.AccessFlag.PUBLIC)
                                && mm.flags().has(java.lang.reflect.AccessFlag.STATIC)) {
                                exported.add(mm.methodName().stringValue() + mm.methodType().stringValue());
                            }
                        }
                        exportedByOwner.put(owner, exported);
                    }
                    String sig = h.targetName() + h.targetDesc();
                    check(exported.contains(sig), owner + " exports public static " + sig);
                }
            }
            Set<String> adapterExported = exportedByOwner.getOrDefault("com/marrow/mc264/Mc264Adapter", Set.of());
            check(adapterExported.contains("onBloodstreamMainPass" + Mc264Hooks.DESC_BS_MAIN_PASS),
                "Mc264Adapter exports public static onBloodstreamMainPass" + Mc264Hooks.DESC_BS_MAIN_PASS);
            check(adapterExported.contains("onBloodstreamRedirectPipeline" + Mc264Hooks.DESC_BS_REDIRECT_PIPELINE),
                "Mc264Adapter exports public static onBloodstreamRedirectPipeline" + Mc264Hooks.DESC_BS_REDIRECT_PIPELINE);
            check(adapterExported.contains("onLodPrepare" + Mc264Hooks.DESC_LOD_PREPARE),
                "Mc264Adapter exports public static onLodPrepare" + Mc264Hooks.DESC_LOD_PREPARE);
            check(adapterExported.contains("onLodRenderOpaque" + Mc264Hooks.DESC_LOD_RENDER_PASS),
                "Mc264Adapter exports public static onLodRenderOpaque" + Mc264Hooks.DESC_LOD_RENDER_PASS);
            check(adapterExported.contains("onLodRenderTranslucent" + Mc264Hooks.DESC_LOD_RENDER_PASS),
                "Mc264Adapter exports public static onLodRenderTranslucent" + Mc264Hooks.DESC_LOD_RENDER_PASS);
            check(adapterExported.contains("onLodRenderTranslucentOit" + Mc264Hooks.DESC_LOD_RENDER_OIT),
                "Mc264Adapter exports public static onLodRenderTranslucentOit" + Mc264Hooks.DESC_LOD_RENDER_OIT);
            check(adapterExported.contains("onCameraDepthFar(FF)F"),
                "Mc264Adapter exports public static onCameraDepthFar(FF)F");
            check(adapterExported.contains("onFogUpdateBuffer" + Mc264Hooks.DESC_FOG_UPDATE_BUFFER),
                "Mc264Adapter exports public static onFogUpdateBuffer" + Mc264Hooks.DESC_FOG_UPDATE_BUFFER);
            testMc264AdapterRegistrationContract(adapterClass, am);
            // Deferred HOOK_CHUNK_GEN writes must never invoke Level/ServerLevel.setBlock (cascading worldgen).
            boolean sawDeferredApply = false;
            boolean sawDeferredSetBlockState = false;
            boolean sawDeferredBoundsCheck = false;
            boolean sawApplyBoundsCheck = false;
            for (java.lang.classfile.MethodModel mm : am.methods()) {
                if (mm.code().isEmpty()) {
                    continue;
                }
                String mn = mm.methodName().stringValue();
                boolean isDeferred = "drainDeferredChunkGenWrites".equals(mn)
                    || "flushDeferredChunkGenWritesForChunk".equals(mn)
                    || "applyDeferredWritesToChunk".equals(mn);
                if (!isDeferred && !"applyServerBlockWrite".equals(mn)) {
                    continue;
                }
                if ("applyDeferredWritesToChunk".equals(mn)) {
                    sawDeferredApply = true;
                }
                for (java.lang.classfile.CodeElement el : mm.code().get()) {
                    if (el instanceof java.lang.classfile.instruction.InvokeInstruction inv) {
                        String owner = inv.owner().asInternalName();
                        String name = inv.name().stringValue();
                        if (isDeferred) {
                            check(!"setBlock".equals(name),
                                "Mc264Adapter." + mn + " must not call " + owner + ".setBlock");
                            if ("applyDeferredWritesToChunk".equals(mn)) {
                                if (Mc264Hooks.CLS_LEVEL_CHUNK.equals(owner) && "setBlockState".equals(name)) {
                                    sawDeferredSetBlockState = true;
                                }
                                if ("isInValidBounds".equals(name)) {
                                    sawDeferredBoundsCheck = true;
                                }
                            }
                        } else if ("isInValidBounds".equals(name)) {
                            sawApplyBoundsCheck = true;
                        }
                    }
                }
            }
            check(sawDeferredApply && sawDeferredSetBlockState && sawDeferredBoundsCheck,
                "applyDeferredWritesToChunk checks isInValidBounds and writes via LevelChunk.setBlockState");
            check(sawApplyBoundsCheck, "applyServerBlockWrite checks isInValidBounds during HOOK_CHUNK_GEN");
            testRenderpearlWorldBridgeSamplers(adapterClass.resolveSibling("RenderpearlWorldBridge.class"));
            testMetalPrimitiveTopology(
                adapterClass.resolveSibling("metal").resolve("MetalBackend$MetalDeviceBackend.class"));
        }
        testPendingBakeQueue();
        testHostWiringMatchesSchema(adapterClass);
        int sdlVerified = testHeadlessSdl3RealJar(jarPath);
        System.out.println("[Mc264HooksTest] PASS (" + checks + " checks, real264ClassesVerified=" + verified + ", realSdlClassesVerified=" + sdlVerified + ")");
    }
}
