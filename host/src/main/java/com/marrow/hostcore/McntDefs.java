package com.marrow.hostcore;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure-data {@code MCNT} v1 table constants, entity/enchantment/effect decoders, enchantment JSON
 * synthesis, and shared resource/channel ID helpers. Zero bytecode emission and zero reflection.
 */
public final class McntDefs {
    public static final int TBL_BLOCK = 0;
    public static final int STRIDE_BLOCK = 48;
    public static final int RENDER_SOLID = 0;
    public static final int RENDER_CUTOUT = 1;
    public static final int RENDER_TRANSLUCENT = 2;
    public static final int BLK_REQUIRES_TOOL = 1 << 0;
    public static final int BLK_OPAQUE = 1 << 1;
    public static final int BLK_TICKLESS = 1 << 2;
    public static final int BLK_REPLACEABLE = 1 << 3;
    public static final int BLK_WATERLOGGABLE = 1 << 4;
    public static final int BLK_SUB_BOX_SHAPE = 1 << 5;
    public static final int BLK_EMITS_REDSTONE = 1 << 6;
    public static final int BLK_FACE_CLICKED = 1 << 7;
    public static final int BLK_NO_COLLISION = 1 << 8;
    /** {@code BlockDef.stateBits} flags matching {@code packages/game/content/defs.blood}. */
    public static final int STATE_FACING = 1 << 0;
    public static final int STATE_LIT = 1 << 1;
    public static final int STATE_TIER = 1 << 2;
    public static final int STATE_AXIS = 1 << 3;
    public static final int STATE_OPEN = 1 << 4;
    public static final int STATE_POWERED = 1 << 5;
    public static final int STATE_WATERLOGGED = 1 << 6;
    public static final int STATE_ACTIVE = 1 << 7;
    public static final int STATE_FACING_6 = 1 << 8;
    /** Table directory index for {@code FluidDef} records (2); its {@code +12} slot points to {@code MBLB}. */
    public static final int TBL_FLUID = 2;
    /** {@code MCNT} header flag indicating an optional trailing {@code MBLB} vanilla block-base table. */
    public static final int MCNT_FLAG_BLOCK_BASES = 1 << 4;
    /** Little-endian {@code "MBLB"} magic word ({@code 0x424C424D}). */
    public static final int MBLB_MAGIC = 0x424C424D;
    /** {@code MBLB} format version ({@code 1}). */
    public static final int MBLB_VERSION = 1;
    /** Fixed {@code MBLB} header size in bytes ({@code 16}). */
    public static final int MBLB_HEADER_BYTES = 16;
    /** Fixed {@code MBLB} record stride in bytes ({@code 16}). */
    public static final int STRIDE_BLOCK_BASE = 16;
    /** Byte offset of the {@code MBLB} extension offset field inside {@code MCNT} ({@code 0x6C}). */
    public static final int MCNT_MBLB_DIR_EXT_OFF =
        ItemDef88.MCNT_HEADER_BYTES + TBL_FLUID * ItemDef88.MCNT_DIR_ENTRY_BYTES + 12;

    /** {@code MBLB} vanilla block-base kind IDs matching {@code packages/game/content/defs.blood}. */
    public static final int BLOCK_BASE_NONE = 0;
    public static final int BLOCK_BASE_STAIRS = 1;
    public static final int BLOCK_BASE_SLAB = 2;
    public static final int BLOCK_BASE_WALL = 3;
    public static final int BLOCK_BASE_FENCE = 4;
    public static final int BLOCK_BASE_FENCE_GATE = 5;
    public static final int BLOCK_BASE_PANE = 6;
    public static final int BLOCK_BASE_DOOR = 7;
    public static final int BLOCK_BASE_TRAPDOOR = 8;
    public static final int BLOCK_BASE_BUTTON = 9;
    public static final int BLOCK_BASE_PRESSURE_PLATE = 10;
    public static final int BLOCK_BASE_PILLAR = 11;
    public static final int BLOCK_BASE_MAX = 11;
    /** {@code MBLB} flag omitting a block from synthesized default {@code minecraft:*} tags. */
    public static final int BLOCK_BASE_FLAG_NO_DEFAULT_TAGS = 1 << 0;
    /** Bitmask of all defined {@code MBLB} flags. */
    public static final int BLOCK_BASE_FLAGS_MASK = BLOCK_BASE_FLAG_NO_DEFAULT_TAGS;

    private static final int MAX_BLOCKS = 1_000_000;

    /** Optional vanilla block behaviour attached to a {@link BlockDef} via trailing {@code MBLB}. */
    public record BlockBase(int kind, int flags, String of) {
        /** Default standalone {@code MarrowBlock} (no {@code MBLB} entry). */
        public static final BlockBase NONE = new BlockBase(BLOCK_BASE_NONE, 0, "");

        public BlockBase {
            of = of == null ? "" : of;
        }

        /** Returns {@code true} when this block uses the default standalone {@code MarrowBlock}. */
        public boolean isNone() {
            return kind == BLOCK_BASE_NONE;
        }

        /** Returns {@code true} when the mod opted out of default {@code minecraft:*} tags. */
        public boolean noDefaultTags() {
            return (flags & BLOCK_BASE_FLAG_NO_DEFAULT_TAGS) != 0;
        }
    }

    /** Decoded 48-byte {@code MCNT} {@code TBL_BLOCK} record plus optional {@code MBLB} {@link BlockBase}. */
    public record BlockDef(
        int defId,
        String id,
        long idHash,
        float hardness,
        float blastRes,
        int lightLevel,
        int minToolTier,
        int renderLayer,
        int toolKindMask,
        int stateBits,
        int flags,
        int modelId,
        int lootTableId,
        int mapColor,
        BlockBase base
    ) {
        public BlockDef {
            base = base == null ? BlockBase.NONE : base;
        }

        public BlockDef(
            int defId,
            String id,
            long idHash,
            float hardness,
            float blastRes,
            int lightLevel,
            int minToolTier,
            int renderLayer,
            int toolKindMask,
            int stateBits,
            int flags,
            int modelId,
            int lootTableId,
            int mapColor
        ) {
            this(defId, id, idHash, hardness, blastRes, lightLevel, minToolTier,
                renderLayer, toolKindMask, stateBits, flags, modelId, lootTableId, mapColor, BlockBase.NONE);
        }

        /** Returns {@code true} when the block is axe-effective and not pickaxe-effective (wood-like). */
        public boolean isWoodLike() {
            return (toolKindMask & TOOL_AXE) != 0 && (toolKindMask & TOOL_PICKAXE) == 0;
        }

        BlockDef withBase(BlockBase newBase) {
            return new BlockDef(
                defId, id, idHash, hardness, blastRes, lightLevel, minToolTier,
                renderLayer, toolKindMask, stateBits, flags, modelId, lootTableId, mapColor, newBase
            );
        }
    }

    /**
     * Decodes {@code TBL_BLOCK} records and any optional trailing {@code MBLB} block-base table
     * from a raw {@code MCNT} v1 section, assigning {@code defId = baseDefIndex + i}. Rejects
     * malformed headers, strides, bounds, unknown base kinds/flags, invalid/missing/self
     * {@code Stairs} targets, and non-zero {@code stateBits} on vanilla-base blocks.
     */
    public static BlockDef[] decodeBlocksFromMcnt(byte[] mcnt, int baseDefIndex) {
        if (baseDefIndex < 0) {
            throw new IllegalArgumentException("baseDefIndex must be non-negative: " + baseDefIndex);
        }
        if (mcnt == null || mcnt.length < ItemDef88.MCNT_HEADER_AND_DIR_BYTES) {
            throw new IllegalArgumentException("MCNT too short for header and directory");
        }
        if (Xxh64.le32(mcnt, 0) != ItemDef88.MCNT_MAGIC) {
            throw new IllegalArgumentException("bad MCNT magic");
        }
        int hdrFlags = Xxh64.le32(mcnt, 8);
        long total = Xxh64.le64(mcnt, 16);
        if (total < ItemDef88.MCNT_HEADER_AND_DIR_BYTES || total > mcnt.length) {
            throw new IllegalArgumentException("bad MCNT total length: " + total);
        }
        long poolOff = Integer.toUnsignedLong(Xxh64.le32(mcnt, 24));
        long poolLen = Integer.toUnsignedLong(Xxh64.le32(mcnt, 28));
        boolean poolValid = poolLen == 0L
            ? (poolOff == 0L || (poolOff >= ItemDef88.MCNT_HEADER_AND_DIR_BYTES && poolOff <= total))
            : (poolOff >= ItemDef88.MCNT_HEADER_AND_DIR_BYTES && poolOff <= total && poolLen <= total - poolOff);
        if (!poolValid) {
            throw new IllegalArgumentException("MCNT string pool out of bounds");
        }
        int dirBase = ItemDef88.MCNT_HEADER_BYTES + TBL_BLOCK * ItemDef88.MCNT_DIR_ENTRY_BYTES;
        long blkOff = Integer.toUnsignedLong(Xxh64.le32(mcnt, dirBase));
        long blkCnt = Integer.toUnsignedLong(Xxh64.le32(mcnt, dirBase + 4));
        int stride = Xxh64.le32(mcnt, dirBase + 8);
        java.nio.charset.CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
        if (blkCnt == 0L) {
            if (stride != 0 && stride != STRIDE_BLOCK) {
                throw new IllegalArgumentException("bad TBL_BLOCK stride: " + stride);
            }
            BlockDef[] empty = new BlockDef[0];
            if ((hdrFlags & MCNT_FLAG_BLOCK_BASES) != 0) {
                applyBlockBases(mcnt, total, poolOff, poolLen, empty, decoder);
            }
            return empty;
        }
        if (stride != STRIDE_BLOCK || blkCnt > MAX_BLOCKS || blkCnt > Integer.MAX_VALUE - baseDefIndex) {
            throw new IllegalArgumentException("bad TBL_BLOCK stride/count: " + stride + "/" + blkCnt);
        }
        long byteLen = blkCnt * STRIDE_BLOCK;
        if (blkOff < ItemDef88.MCNT_HEADER_AND_DIR_BYTES || blkOff > total || byteLen > total - blkOff) {
            throw new IllegalArgumentException("TBL_BLOCK out of bounds");
        }
        int count = (int) blkCnt;
        int base = (int) blkOff;
        int po = (int) poolOff;
        BlockDef[] out = new BlockDef[count];
        for (int i = 0; i < count; i++) {
            int at = base + i * STRIDE_BLOCK;
            long idHash = Xxh64.le64(mcnt, at);
            long nameOff = Integer.toUnsignedLong(Xxh64.le32(mcnt, at + 8));
            long nameLen = Integer.toUnsignedLong(Xxh64.le32(mcnt, at + 12));
            String id = "";
            if (nameLen > 0L && nameOff <= poolLen && nameLen <= poolLen - nameOff) {
                try {
                    id = decoder.reset().decode(java.nio.ByteBuffer.wrap(mcnt, po + (int) nameOff, (int) nameLen)).toString();
                } catch (java.nio.charset.CharacterCodingException ignored) {
                    id = "";
                }
            }
            float hardness = Float.intBitsToFloat(Xxh64.le32(mcnt, at + 16));
            float blastRes = Float.intBitsToFloat(Xxh64.le32(mcnt, at + 20));
            int lightLevel = mcnt[at + 24] & 0xFF;
            int minToolTier = mcnt[at + 25] & 0xFF;
            int renderLayer = mcnt[at + 26] & 0xFF;
            int toolKindMask = (mcnt[at + 28] & 0xFF) | ((mcnt[at + 29] & 0xFF) << 8);
            int stateBits = (mcnt[at + 30] & 0xFF) | ((mcnt[at + 31] & 0xFF) << 8);
            int flags = Xxh64.le32(mcnt, at + 32);
            int modelId = Xxh64.le32(mcnt, at + 36);
            int lootTableId = Xxh64.le32(mcnt, at + 40);
            int mapColor = Xxh64.le32(mcnt, at + 44);
            out[i] = new BlockDef(
                baseDefIndex + i, id, idHash, hardness, blastRes, lightLevel, minToolTier,
                renderLayer, toolKindMask, stateBits, flags, modelId, lootTableId, mapColor
            );
        }
        if ((hdrFlags & MCNT_FLAG_BLOCK_BASES) != 0) {
            applyBlockBases(mcnt, total, poolOff, poolLen, out, decoder);
        }
        return out;
    }

    private static void applyBlockBases(
        byte[] mcnt,
        long total,
        long poolOff,
        long poolLen,
        BlockDef[] blocks,
        java.nio.charset.CharsetDecoder decoder
    ) {
        long maxEnd = ItemDef88.MCNT_HEADER_AND_DIR_BYTES;
        if (poolLen > 0L && poolOff + poolLen > maxEnd) {
            maxEnd = poolOff + poolLen;
        }
        for (int t = 0; t < ItemDef88.MCNT_TABLE_COUNT; t++) {
            int db = ItemDef88.MCNT_HEADER_BYTES + t * ItemDef88.MCNT_DIR_ENTRY_BYTES;
            long tOff = Integer.toUnsignedLong(Xxh64.le32(mcnt, db));
            long tCnt = Integer.toUnsignedLong(Xxh64.le32(mcnt, db + 4));
            long tStr = Integer.toUnsignedLong(Xxh64.le32(mcnt, db + 8));
            if (tCnt > 0L && tStr > 0L && tOff <= total && tCnt <= (total - tOff) / tStr) {
                long end = tOff + tCnt * tStr;
                if (end > maxEnd) {
                    maxEnd = end;
                }
            }
        }
        long extOff = Integer.toUnsignedLong(Xxh64.le32(mcnt, MCNT_MBLB_DIR_EXT_OFF));
        if (extOff < maxEnd || (extOff & 7L) != 0L || extOff > total || MBLB_HEADER_BYTES > total - extOff) {
            throw new IllegalArgumentException("MBLB table offset out of bounds or unaligned: " + extOff);
        }
        int eo = (int) extOff;
        if (Xxh64.le32(mcnt, eo) != MBLB_MAGIC) {
            throw new IllegalArgumentException("bad MBLB magic");
        }
        long entryCount = Integer.toUnsignedLong(Xxh64.le32(mcnt, eo + 4));
        int stride = Xxh64.le32(mcnt, eo + 8);
        int version = Xxh64.le32(mcnt, eo + 12);
        if (stride != STRIDE_BLOCK_BASE) {
            throw new IllegalArgumentException("bad MBLB stride: " + stride);
        }
        if (version != MBLB_VERSION) {
            throw new IllegalArgumentException("unsupported MBLB version: " + version);
        }
        long rem = total - extOff - MBLB_HEADER_BYTES;
        if (entryCount > blocks.length || entryCount > rem / STRIDE_BLOCK_BASE) {
            throw new IllegalArgumentException("MBLB entry count out of bounds: " + entryCount);
        }
        int entriesOff = eo + MBLB_HEADER_BYTES;
        int po = (int) poolOff;
        int prevIdx = -1;
        boolean hasStairs = false;
        for (int i = 0; i < (int) entryCount; i++) {
            int rec = entriesOff + i * STRIDE_BLOCK_BASE;
            long blkIdxL = Integer.toUnsignedLong(Xxh64.le32(mcnt, rec));
            if (blkIdxL >= blocks.length || (int) blkIdxL <= prevIdx) {
                throw new IllegalArgumentException("MBLB block_idx out of bounds or unsorted: " + blkIdxL);
            }
            int blkIdx = (int) blkIdxL;
            int kind = mcnt[rec + 4] & 0xFF;
            int flags = mcnt[rec + 5] & 0xFF;
            int reserved = (mcnt[rec + 6] & 0xFF) | ((mcnt[rec + 7] & 0xFF) << 8);
            long ofOff = Integer.toUnsignedLong(Xxh64.le32(mcnt, rec + 8));
            long ofLen = Integer.toUnsignedLong(Xxh64.le32(mcnt, rec + 12));
            if (kind < BLOCK_BASE_STAIRS || kind > BLOCK_BASE_MAX) {
                throw new IllegalArgumentException("unknown MBLB block base kind: " + kind);
            }
            if ((flags & ~BLOCK_BASE_FLAGS_MASK) != 0) {
                throw new IllegalArgumentException("unknown MBLB block base flags: 0x" + Integer.toHexString(flags));
            }
            if (reserved != 0) {
                throw new IllegalArgumentException("non-zero MBLB reserved field: " + reserved);
            }
            BlockDef bd = blocks[blkIdx];
            if (bd.stateBits() != 0) {
                throw new IllegalArgumentException(
                    "block '" + bd.id() + "' cannot combine vanilla block base " + kind
                        + " with custom stateBits=0x" + Integer.toHexString(bd.stateBits()));
            }
            String of = "";
            if (kind == BLOCK_BASE_STAIRS) {
                if (ofLen == 0L || ofOff > poolLen || ofLen > poolLen - ofOff) {
                    throw new IllegalArgumentException("MBLB stairs '" + bd.id() + "' has missing or out-of-bounds 'of' block");
                }
                try {
                    of = decoder.reset().decode(java.nio.ByteBuffer.wrap(mcnt, po + (int) ofOff, (int) ofLen)).toString();
                } catch (java.nio.charset.CharacterCodingException e) {
                    throw new IllegalArgumentException("MBLB stairs '" + bd.id() + "' has invalid UTF-8 'of' block", e);
                }
                if (!isValidChannelId(of)) {
                    throw new IllegalArgumentException("MBLB stairs '" + bd.id() + "' has invalid 'of' block ID: " + of);
                }
                if (of.equals(bd.id())) {
                    throw new IllegalArgumentException("MBLB stairs '" + bd.id() + "' cannot reference itself");
                }
                hasStairs = true;
            } else if (ofOff != 0L || ofLen != 0L) {
                throw new IllegalArgumentException("MBLB non-stairs block '" + bd.id() + "' must not specify 'of'");
            }
            blocks[blkIdx] = bd.withBase(new BlockBase(kind, flags, of));
            prevIdx = blkIdx;
        }
        if (hasStairs) {
            java.util.HashMap<String, BlockDef> byId = new java.util.HashMap<>(Math.max(16, blocks.length * 2));
            for (BlockDef bd : blocks) {
                if (!bd.id().isEmpty()) {
                    byId.put(bd.id(), bd);
                }
            }
            for (BlockDef bd : blocks) {
                if (bd.base().kind() == BLOCK_BASE_STAIRS) {
                    String of = bd.base().of();
                    if (!of.startsWith("minecraft:")) {
                        BlockDef target = byId.get(of);
                        if (target == null) {
                            throw new IllegalArgumentException("MBLB stairs '" + bd.id() + "' references missing block '" + of + "'");
                        }
                        if (target.base().kind() == BLOCK_BASE_STAIRS) {
                            throw new IllegalArgumentException("MBLB stairs '" + bd.id() + "' cannot reference stairs block '" + of + "'");
                        }
                    }
                }
            }
        }
    }
    public static final String FIELD_DEF_ID = "marrowDefId";
    public static final String CHANNEL_MARROW_RAW = "marrow:raw";
    public static final int MAX_CHANNELS = 256;
    public static final List<String> DEFAULT_CHANNELS = List.of(
        CHANNEL_MARROW_RAW,
        ContainerTransfer.CHANNEL,
        VersionPolicy.HANDSHAKE_CHANNEL,
        WorldIdentity.CHANNEL,
        BulkNetScheduler.CHANNEL,
        PackSyncCodec.CHANNEL_PACK_SYNC,
        PackSyncCodec.CHANNEL_CFG_SYNC,
        PackSyncCodec.CHANNEL_XRAY
    );

    private static final ConcurrentHashMap<Integer, ItemDef88> ITEM_DEFS = new ConcurrentHashMap<>();

    private McntDefs() {}

    private static int clamp(int v, int lo, int hi) { return Math.clamp(v, lo, hi); }
    private static String hex2(int v) { return "" + HEX[(v >>> 4) & 0xF] + HEX[v & 0xF]; }
    private static boolean isNamespaceChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.';
    }
    private static float requireFiniteNonNeg(float v, String name) {
        if (!Float.isFinite(v) || v < 0.0f) {
            throw new IllegalArgumentException("invalid " + name + ": " + v);
        }
        return v;
    }

    public static void clearItemDefs() { ITEM_DEFS.clear(); }
    public static void registerItemDef(ItemDef88 def) {
        if (def != null) {
            ITEM_DEFS.put(def.defId, def);
        }
    }
    public static ItemDef88 getItemDef(int defId) { return ITEM_DEFS.get(defId); }

    public static int oppositeFace(int face) {
        return (face >= 0 && face < 6) ? (face ^ 1) : face;
    }

    /** Validates a lowercase {@code namespace:path} Minecraft identifier / channel ID. */
    public static boolean isValidChannelId(String id) {
        if (id == null) return false;
        int len = id.length();
        int colon = id.indexOf(':');
        if (colon <= 0 || colon >= len - 1) return false;
        for (int i = 0; i < colon; i++) {
            char c = id.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.')) {
                return false;
            }
        }
        for (int i = colon + 1; i < len; i++) {
            char c = id.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.' || c == '/')) {
                return false;
            }
        }
        return true;
    }

    /** MCNT v1 header magic word ({@code 0x4D434E54}, written little-endian). */
    public static final int MCNT_MAGIC = ItemDef88.MCNT_MAGIC;
    /** MCNT v1 format version (1). */
    public static final int MCNT_VERSION = ItemDef88.MCNT_VERSION;
    /** MCNT v1 fixed header size (64 bytes). */
    public static final int MCNT_HEADER_BYTES = ItemDef88.MCNT_HEADER_BYTES;
    /** MCNT v1 table directory entry size (16 bytes). */
    public static final int MCNT_DIR_ENTRY_BYTES = ItemDef88.MCNT_DIR_ENTRY_BYTES;
    /** MCNT v1 table directory count (16 tables). */
    public static final int MCNT_TABLE_COUNT = ItemDef88.MCNT_TABLE_COUNT;
    /** Combined MCNT v1 header + directory byte length (320 bytes). */
    public static final int MCNT_HEADER_AND_DIR_BYTES = ItemDef88.MCNT_HEADER_AND_DIR_BYTES;

    /** Table directory index for {@code EntityDef} records (4). */
    public static final int TBL_ENTITY = 4;
    /** Table directory index for {@code EnchantmentDef} records (5). */
    public static final int TBL_ENCHANTMENT = 5;
    /** Table directory index for {@code EffectDef} records (6). */
    public static final int TBL_EFFECT = 6;
    /** Table directory index for {@code SoundDef} records (8). */
    public static final int TBL_SOUND = 8;
    /** Table directory index for {@code CreativeTabDef} records (12). */
    public static final int TBL_CREATIVE_TAB = 12;

    /** Fixed serialized byte stride of one {@code EntityDef} record (56 bytes). */
    public static final int STRIDE_ENTITY = 56;
    /** Fixed serialized byte stride of one {@code EnchantmentDef} record (40 bytes). */
    public static final int STRIDE_ENCHANTMENT = 40;
    /** Fixed serialized byte stride of one {@code EffectDef} record (32 bytes). */
    public static final int STRIDE_EFFECT = 32;
    /** Fixed serialized byte stride of one {@code SoundDef} record (40 bytes). */
    public static final int STRIDE_SOUND = 40;
    /** Fixed serialized byte stride of one {@code CreativeTabDef} record (32 bytes). */
    public static final int STRIDE_CREATIVE_TAB = 32;

    /** {@code SoundDef.flags}: stream audio from disk instead of buffering in memory. */
    public static final int SOUND_FLAG_STREAMING = 1 << 0;
    /** {@code SoundDef.flags}: use {@link SoundDef#range()} as a fixed attenuation distance. */
    public static final int SOUND_FLAG_FIXED_RANGE = 1 << 1;
    /** {@code SoundDef.flags}: preload audio buffers during resource reload. */
    public static final int SOUND_FLAG_PRELOAD = 1 << 2;
    /** First column index used for Marrow creative tabs, after vanilla columns {@code 0..6}. */
    public static final int CREATIVE_TAB_FIRST_MOD_COLUMN = 7;
    /** Resource ID of the default creative tab holding unassigned mod items. */
    public static final String DEFAULT_CREATIVE_TAB_ID = "marrow:mods";
    /** {@code ItemDef.tab_id} sentinel: unassigned item, routed to {@link #DEFAULT_CREATIVE_TAB_ID}. */
    public static final int CREATIVE_TAB_UNASSIGNED = 0xFFFF_FFFF;
    /** {@code ItemDef.tab_id} sentinel: intentionally hidden from all creative tabs. */
    public static final int CREATIVE_TAB_HIDDEN = 0xFFFF_FFFE;
    /** {@code CreativeTabDef.icon_item_id} sentinel: no explicit icon item; use first tab item. */
    public static final int CREATIVE_TAB_ICON_NONE = 0xFFFF_FFFF;

    /** Base Marrow wire ID for custom {@code TBL_EFFECT} entries ({@code 1000 + mcntIndex}). */
    public static final int EFFECT_WIRE_ID_BASE = 1000;
    /** Maximum unsigned 16-bit effect wire ID supported by {@code CMD_EFFECT_SYNC}. */
    public static final int EFFECT_WIRE_ID_MAX = 0xFFFF;

    /** First reserved 1.7.10 {@code EntityList} numeric ID for Marrow entities (inclusive). */
    public static final int ENTITY_17_MIN_ID = 201;
    /** Last 1.7.10 {@code EntityList} numeric ID fitting in vanilla unsigned-byte mob packets (inclusive). */
    public static final int ENTITY_17_MAX_ID = 255;

    /** First free vanilla 1.7.10 {@code Potion} registry array slot (inclusive). */
    public static final int POTION_17_MIN_SLOT = 24;
    /** Last free vanilla 1.7.10 {@code Potion} registry array slot (inclusive). */
    public static final int POTION_17_MAX_SLOT = 31;

    /** First reserved 1.7.10 {@code Enchantment} registry array slot for Marrow (inclusive). */
    public static final int ENCHANT_17_MIN_SLOT = 100;
    /** Last reserved 1.7.10 {@code Enchantment} registry array slot for Marrow (inclusive). */
    public static final int ENCHANT_17_MAX_SLOT = 255;

    /** Default {@code KnownPack} namespace for Marrow's virtual pack ({@code isVanilla()} requires {@code "minecraft"}). */
    public static final String KNOWN_PACK_NAMESPACE = "minecraft";
    /** Default {@code KnownPack} identifier for Marrow's virtual pack (distinct from {@code "core"}). */
    public static final String KNOWN_PACK_ID = "marrow_virtual";
    /** Default {@code KnownPack} version for Marrow's virtual pack. */
    public static final String KNOWN_PACK_VERSION = "1.0";

    /** {@code EntityDef.spawnGroup}: hostile monster. */
    public static final int SPAWN_MONSTER = 0;
    /** {@code EntityDef.spawnGroup}: passive creature. */
    public static final int SPAWN_CREATURE = 1;
    /** {@code EntityDef.spawnGroup}: ambient mob. */
    public static final int SPAWN_AMBIENT = 2;
    /** {@code EntityDef.spawnGroup}: aquatic creature. */
    public static final int SPAWN_WATER = 3;
    /** {@code EntityDef.spawnGroup}: non-living or miscellaneous entity. */
    public static final int SPAWN_MISC = 4;

    /** {@code EntityDef.flags}: immune to fire damage. */
    public static final int ENT_FIRE_IMMUNE = 1 << 0;
    /** {@code EntityDef.flags}: pushable by collisions. */
    public static final int ENT_PUSHABLE = 1 << 1;
    /** {@code EntityDef.flags}: accepts passengers. */
    public static final int ENT_RIDEABLE = 1 << 2;
    /** {@code EntityDef.flags}: summonable via command. */
    public static final int ENT_SUMMONABLE = 1 << 3;
    /** {@code EntityDef.flags}: persisted in chunk saves. */
    public static final int ENT_SAVEABLE = 1 << 4;
    /** {@code EntityDef.flags}: sneaking does not dismount seated players. */
    public static final int ENT_NO_SNEAK_DISMOUNT = 1 << 5;
    /** {@code EntityDef.flags}: gravity does not pull this entity down. */
    public static final int ENT_NO_GRAVITY = 1 << 6;

    /** MCNT v1 header flag bit indicating an optional trailing {@code MSET} entity seat table is present. */
    public static final int MCNT_FLAG_ENTITY_SEATS = 1 << 5;
    /** Little-endian 4-byte magic word ({@code "MSET"}, {@code 0x5445534D}). */
    public static final int MSET_MAGIC = 0x5445534D;
    /** Fixed header size in bytes of the optional trailing {@code MSET} table (16 bytes). */
    public static final int MSET_HEADER_BYTES = 16;
    /** Fixed byte stride of one sparse {@code MSET} entity entry (8 bytes). */
    public static final int STRIDE_MSET_ENTRY = 8;
    /** Fixed byte stride of one {@code MSET} seat offset (12 bytes: {@code x, y, z} as {@code f32}). */
    public static final int STRIDE_MSET_SEAT = 12;
    /** {@code MSET} per-entity flag bit 0: sneaking does not dismount seated players. */
    public static final int MSET_FLAG_NO_SNEAK_DISMOUNT = 1;
    /** Maximum number of passenger seats one {@code EntityDef} may declare (16). */
    public static final int MAX_ENTITY_SEATS = 16;
    /** Maximum total seat offsets one {@code MSET} table can hold ({@code u16} {@code seat_start}). */
    public static final int MSET_MAX_TOTAL_SEATS = 65535;

    /** Immutable local-space passenger seat offset in blocks (rotated by entity yaw on attachment). */
    public record EntitySeat(float x, float y, float z) {
        /** Validates that all three seat coordinates are finite. */
        public EntitySeat {
            if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
                throw new IllegalArgumentException("EntitySeat coordinates must be finite: " + x + ", " + y + ", " + z);
            }
        }
    }

    /** {@code EffectDef.category}: beneficial status effect. */
    public static final int EFF_BENEFICIAL = 0;
    /** {@code EffectDef.category}: harmful status effect. */
    public static final int EFF_HARMFUL = 1;
    /** {@code EffectDef.category}: neutral status effect. */
    public static final int EFF_NEUTRAL = 2;

    /** Tool kind bitmask values matching {@code packages/game/content/defs.blood}. */
    public static final int TOOL_PICKAXE = 1 << 0;
    public static final int TOOL_AXE = 1 << 1;
    public static final int TOOL_SHOVEL = 1 << 2;
    public static final int TOOL_HOE = 1 << 3;
    public static final int TOOL_SHEARS = 1 << 4;
    public static final int TOOL_SWORD = 1 << 5;

    private static final String GENERATED_TAG_PREFIX = "#marrow:";
    private static final String GENERATED_TAG_PATH_PREFIX = "enchantable/mask_";

    private static final int MAX_RECORDS = 1_000_000;
    private static final int MAX_DIAGNOSTICS = 256;
    private static final int ENCHANT_MIN_WEIGHT = 1;
    private static final int ENCHANT_MAX_WEIGHT = 1024;
    private static final int ENCHANT_MIN_LEVEL = 1;
    private static final int ENCHANT_MAX_LEVEL = 255;
    private static final int MINING_LOOT_MASK = TOOL_PICKAXE | TOOL_AXE | TOOL_SHOVEL | TOOL_HOE;
    private static final int MINING_TOOL_MASK = MINING_LOOT_MASK | TOOL_SHEARS;
    private static final int ALL_TOOL_MASK = MINING_TOOL_MASK | TOOL_SWORD;
    private static final char[] HEX = "0123456789abcdef".toCharArray();


    /**
     * Synthesizes a vanilla {@code fire_aspect.json}-compatible
     * {@code data/<ns>/enchantment/<path>.json} payload for 1.21.1 or 26.1.2 with empty
     * {@code "effects": {}} and strict RFC 8259 JSON escaping on all string fields.
     */
    public static String synthesizeEnchantmentJson(EnchantmentDef def, int mcVersion, String id) {
        Objects.requireNonNull(def, "def");
        requireModernMcCode(mcVersion);
        if (id == null || id.isEmpty()) {
            throw new IllegalArgumentException("enchantment id must be non-empty");
        }
        int colon = id.indexOf(':');
        String ns;
        String path;
        if (colon >= 0) {
            ns = id.substring(0, colon);
            path = id.substring(colon + 1);
            if (ns.isEmpty() || path.isEmpty()) {
                throw new IllegalArgumentException("enchantment id must have non-empty namespace and path");
            }
        } else {
            ns = "minecraft";
            path = id;
        }
        String translateKey = "enchantment." + ns + "." + path.replace('/', '.');
        String supportedItems = supportedItemsTag(def.targetMask, mcVersion);
        int weight = clamp(def.weight, ENCHANT_MIN_WEIGHT, ENCHANT_MAX_WEIGHT);
        int maxLevel = clamp(def.maxLevel, ENCHANT_MIN_LEVEL, ENCHANT_MAX_LEVEL);
        int anvilCost = Math.max(0, def.anvilCost);

        StringBuilder sb = new StringBuilder(256);
        sb.append("{\n");
        sb.append("  \"anvil_cost\": ").append(anvilCost).append(",\n");
        sb.append("  \"description\": {\n");
        sb.append("    \"translate\": ");
        appendJsonString(sb, translateKey);
        sb.append("\n  },\n");
        sb.append("  \"effects\": {},\n");
        sb.append("  \"max_cost\": {\n");
        sb.append("    \"base\": ").append(def.maxCostBase).append(",\n");
        sb.append("    \"per_level_above_first\": ").append(def.maxCostPerLvl).append("\n");
        sb.append("  },\n");
        sb.append("  \"max_level\": ").append(maxLevel).append(",\n");
        sb.append("  \"min_cost\": {\n");
        sb.append("    \"base\": ").append(def.minCostBase).append(",\n");
        sb.append("    \"per_level_above_first\": ").append(def.minCostPerLvl).append("\n");
        sb.append("  },\n");
        sb.append("  \"slots\": [\n");
        sb.append("    \"mainhand\"\n");
        sb.append("  ],\n");
        sb.append("  \"supported_items\": ");
        appendJsonString(sb, supportedItems);
        sb.append(",\n");
        sb.append("  \"weight\": ").append(weight).append("\n");
        sb.append("}\n");
        return sb.toString();
    }

    /**
     * Maps an {@link EnchantmentDef#targetMask} bitmask to an exact item tag for {@code mcVersion}.
     *
     * <p>Uses vanilla tags only when their item set matches the mask exactly (for example
     * {@code #minecraft:swords} and {@code #minecraft:pickaxes} on both 1.21.1 and 26.1.2, and
     * {@code #minecraft:enchantable/sharp_weapon} only on 1.21.1 where it excludes spears). Masks
     * without an exact vanilla tag return a deterministic {@code #marrow:enchantable/mask_XX} tag;
     * emit its JSON with {@link #synthesizeSupportedItemsTagJson(int, int)} at
     * {@link #supportedItemsTagResourcePath(int, int)}.
     */
    public static String supportedItemsTag(int targetMask, int mcVersion) {
        requireModernMcCode(mcVersion);
        int raw = targetMask & 0xFFFF;
        int mask = raw & ALL_TOOL_MASK;
        if (raw == 0 || mask == TOOL_SWORD) {
            return "#minecraft:swords";
        }
        if (mask == 0) {
            return "#minecraft:enchantable/durability";
        }
        switch (mask) {
            case TOOL_PICKAXE:
                return "#minecraft:pickaxes";
            case TOOL_AXE:
                return "#minecraft:axes";
            case TOOL_SHOVEL:
                return "#minecraft:shovels";
            case TOOL_HOE:
                return "#minecraft:hoes";
            case MINING_LOOT_MASK:
                return "#minecraft:enchantable/mining_loot";
            case MINING_TOOL_MASK:
                return "#minecraft:enchantable/mining";
            case TOOL_SWORD | TOOL_AXE:
                if (mcVersion == HostAbi.MC_1_21_1) {
                    return "#minecraft:enchantable/sharp_weapon";
                }
                break;
            default:
                break;
        }
        return GENERATED_TAG_PREFIX + GENERATED_TAG_PATH_PREFIX + hex2(mask);
    }

    /**
     * Returns the data-pack resource path ({@code data/marrow/tags/item/enchantable/mask_XX.json})
     * when {@link #supportedItemsTag(int, int)} requires a generated exact-union tag, or
     * {@link Optional#empty()} when a vanilla tag matches directly.
     */
    public static Optional<String> supportedItemsTagResourcePath(int targetMask, int mcVersion) {
        String tag = supportedItemsTag(targetMask, mcVersion);
        if (!tag.startsWith(GENERATED_TAG_PREFIX)) {
            return Optional.empty();
        }
        return Optional.of("data/marrow/tags/item/" + tag.substring(GENERATED_TAG_PREFIX.length()) + ".json");
    }

    /**
     * Synthesizes the JSON payload for a generated {@code #marrow:enchantable/mask_XX} item tag
     * containing the exact union of tool classes in {@code targetMask}, or {@link Optional#empty()}
     * when {@link #supportedItemsTag(int, int)} resolves to a vanilla tag.
     */
    public static Optional<String> synthesizeSupportedItemsTagJson(int targetMask, int mcVersion) {
        String tag = supportedItemsTag(targetMask, mcVersion);
        if (!tag.startsWith(GENERATED_TAG_PREFIX)) {
            return Optional.empty();
        }
        int mask = targetMask & ALL_TOOL_MASK;
        List<String> values = new ArrayList<String>(6);
        if ((mask & TOOL_PICKAXE) != 0) {
            values.add("#minecraft:pickaxes");
        }
        if ((mask & TOOL_AXE) != 0) {
            values.add("#minecraft:axes");
        }
        if ((mask & TOOL_SHOVEL) != 0) {
            values.add("#minecraft:shovels");
        }
        if ((mask & TOOL_HOE) != 0) {
            values.add("#minecraft:hoes");
        }
        if ((mask & TOOL_SHEARS) != 0) {
            values.add("minecraft:shears");
        }
        if ((mask & TOOL_SWORD) != 0) {
            values.add("#minecraft:swords");
        }
        StringBuilder sb = new StringBuilder(160);
        sb.append("{\n");
        sb.append("  \"replace\": false,\n");
        sb.append("  \"values\": [\n");
        for (int i = 0; i < values.size(); i++) {
            sb.append("    ");
            appendJsonString(sb, values.get(i));
            if (i + 1 < values.size()) {
                sb.append(',');
            }
            sb.append('\n');
        }
        sb.append("  ]\n");
        sb.append("}\n");
        return Optional.of(sb.toString());
    }

    /**
     * Synthesizes all deduplicated {@code data/marrow/tags/item/enchantable/mask_XX.json} entries
     * needed by {@code defs} for {@code mcVersion}.
     */
    public static Map<String, String> synthesizeSupportedItemsTags(List<EnchantmentDef> defs, int mcVersion) {
        requireModernMcCode(mcVersion);
        if (defs == null || defs.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (int i = 0; i < defs.size(); i++) {
            EnchantmentDef def = defs.get(i);
            if (def == null) {
                continue;
            }
            Optional<String> path = supportedItemsTagResourcePath(def.targetMask, mcVersion);
            if (path.isPresent() && !out.containsKey(path.get())) {
                Optional<String> json = synthesizeSupportedItemsTagJson(def.targetMask, mcVersion);
                if (json.isPresent()) {
                    out.put(path.get(), json.get());
                }
            }
        }
        return Collections.unmodifiableMap(out);
    }

    /**
     * Validates a {@code ns:path} enchantment identifier and returns its pack path
     * {@code data/<ns>/enchantment/<path>.json}.
     */
    public static String enchantmentResourcePath(String id) {
        if (id == null) {
            throw new IllegalArgumentException("enchantment id must not be null");
        }
        int colon = id.indexOf(':');
        if (colon <= 0 || colon == id.length() - 1 || id.indexOf(':', colon + 1) >= 0) {
            throw new IllegalArgumentException("invalid enchantment resource id: " + id);
        }
        String ns = id.substring(0, colon);
        String path = id.substring(colon + 1);
        for (int i = 0; i < ns.length(); i++) {
            char c = ns.charAt(i);
            if (!isNamespaceChar(c)) {
                throw new IllegalArgumentException("invalid enchantment namespace: " + ns);
            }
        }
        if (path.startsWith("/") || path.endsWith("/") || path.contains("//")) {
            throw new IllegalArgumentException("invalid enchantment path: " + path);
        }
        int segStart = 0;
        for (int i = 0; i <= path.length(); i++) {
            if (i == path.length() || path.charAt(i) == '/') {
                String seg = path.substring(segStart, i);
                if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                    throw new IllegalArgumentException("invalid enchantment path segment: " + path);
                }
                segStart = i + 1;
            } else if (!isPathChar(path.charAt(i))) {
                throw new IllegalArgumentException("invalid enchantment path: " + path);
            }
        }
        return "data/" + ns + "/enchantment/" + path + ".json";
    }

    /** Parses {@code TBL_ENTITY} (table 4, stride 56) from an {@code MCNT} v1 image. */
    public static EntityDef[] parseEntities(byte[] mcntRaw) {
        return parseEntities(mcntRaw, 0);
    }

    /**
     * Parses {@code TBL_ENTITY} (table 4, stride 56) from an {@code MCNT} v1 image, assigning
     * sequential {@link EntityDef#defId} values starting at {@code baseDefIndex}.
     */
    public static EntityDef[] parseEntities(byte[] mcntRaw, int baseDefIndex) {
        TableSlice slice = resolveTable(mcntRaw, TBL_ENTITY, STRIDE_ENTITY, "TBL_ENTITY", baseDefIndex);
        EntityDef[] out = new EntityDef[slice.count];
        for (int i = 0; i < slice.count; i++) {
            int at = slice.offset + i * STRIDE_ENTITY;
            String id = readUtf8Checked(mcntRaw, slice.poolOffset, slice.poolLength, le32(mcntRaw, at + 8),
                    le32(mcntRaw, at + 12));
            out[i] = decodeEntityRecord(mcntRaw, at, baseDefIndex + i, id);
        }
        int headerFlags = le32(mcntRaw, 8);
        if ((headerFlags & MCNT_FLAG_ENTITY_SEATS) != 0) {
            applyEntitySeatsTable(mcntRaw, out);
        }
        return out;
    }

    private static void applyEntitySeatsTable(byte[] raw, EntityDef[] entities) {
        long total = le64(raw, 16);
        int dirExtOff = MCNT_HEADER_BYTES + TBL_ENTITY * MCNT_DIR_ENTRY_BYTES + 12;
        long extOff = Integer.toUnsignedLong(le32(raw, dirExtOff));
        if (extOff < MCNT_HEADER_AND_DIR_BYTES || (extOff & 7L) != 0L
                || extOff > total || MSET_HEADER_BYTES > total - extOff) {
            throw new IllegalArgumentException("invalid MCNT: MSET header out of bounds or unaligned");
        }
        int base = (int) extOff;
        if (le32(raw, base) != MSET_MAGIC) {
            throw new IllegalArgumentException("invalid MCNT: bad MSET magic");
        }
        long entryCount = Integer.toUnsignedLong(le32(raw, base + 4));
        int stride = le32(raw, base + 8);
        long seatCount = Integer.toUnsignedLong(le32(raw, base + 12));
        if (stride != STRIDE_MSET_ENTRY) {
            throw new IllegalArgumentException("invalid MCNT: bad MSET entry stride " + stride);
        }
        if (entryCount > entities.length || seatCount > MSET_MAX_TOTAL_SEATS) {
            throw new IllegalArgumentException("invalid MCNT: MSET count out of bounds");
        }
        long msetLen = MSET_HEADER_BYTES + entryCount * STRIDE_MSET_ENTRY + seatCount * STRIDE_MSET_SEAT;
        if (msetLen > total - extOff) {
            throw new IllegalArgumentException("invalid MCNT: MSET body out of bounds");
        }
        int entriesOff = base + MSET_HEADER_BYTES;
        int poolOff = entriesOff + (int) (entryCount * STRIDE_MSET_ENTRY);
        int prevEnt = -1;
        long nextSeat = 0L;
        for (int i = 0; i < (int) entryCount; i++) {
            int rec = entriesOff + i * STRIDE_MSET_ENTRY;
            long entIdxL = Integer.toUnsignedLong(le32(raw, rec));
            if (entIdxL >= entities.length || (int) entIdxL <= prevEnt) {
                throw new IllegalArgumentException("invalid MCNT: MSET entity index not strictly ascending");
            }
            int entIdx = (int) entIdxL;
            int sStart = le16u(raw, rec + 4);
            int sCnt = raw[rec + 6] & 0xFF;
            int sFlags = raw[rec + 7] & 0xFF;
            if (sCnt > MAX_ENTITY_SEATS || (sFlags & ~MSET_FLAG_NO_SNEAK_DISMOUNT) != 0) {
                throw new IllegalArgumentException("invalid MCNT: MSET seat count or reserved flags");
            }
            long expectedStart = sCnt == 0 ? 0L : nextSeat;
            if (sStart != expectedStart || sCnt > seatCount - nextSeat) {
                throw new IllegalArgumentException("invalid MCNT: MSET seat pool span not contiguous");
            }
            List<EntitySeat> seats;
            if (sCnt == 0) {
                seats = List.of();
            } else {
                EntitySeat[] arr = new EntitySeat[sCnt];
                for (int si = 0; si < sCnt; si++) {
                    int at = poolOff + (sStart + si) * STRIDE_MSET_SEAT;
                    float sx = Float.intBitsToFloat(le32(raw, at));
                    float sy = Float.intBitsToFloat(le32(raw, at + 4));
                    float sz = Float.intBitsToFloat(le32(raw, at + 8));
                    arr[si] = new EntitySeat(sx, sy, sz);
                }
                seats = List.of(arr);
            }
            EntityDef prev = entities[entIdx];
            boolean noSneak = prev.noSneakDismount || (sFlags & MSET_FLAG_NO_SNEAK_DISMOUNT) != 0;
            entities[entIdx] = prev.withSeats(seats, noSneak);
            nextSeat += sCnt;
            prevEnt = entIdx;
        }
        if (nextSeat != seatCount) {
            throw new IllegalArgumentException("invalid MCNT: MSET trailing unused seats");
        }
    }

    /** Decodes one 56-byte {@code EntityDef} record with strict bounds and finite float checks. */
    public static EntityDef decodeEntityRecord(byte[] raw, int offset, int defId, String id) {
        if (raw == null || offset < 0 || raw.length < STRIDE_ENTITY || offset > raw.length - STRIDE_ENTITY) {
            throw new IllegalArgumentException("EntityDef buffer out of bounds");
        }
        return new EntityDef(
                defId,
                id,
                le64(raw, offset),
                le32(raw, offset + 8),
                le32(raw, offset + 12),
                Float.intBitsToFloat(le32(raw, offset + 16)),
                Float.intBitsToFloat(le32(raw, offset + 20)),
                Float.intBitsToFloat(le32(raw, offset + 24)),
                Float.intBitsToFloat(le32(raw, offset + 28)),
                Float.intBitsToFloat(le32(raw, offset + 32)),
                Float.intBitsToFloat(le32(raw, offset + 36)),
                Float.intBitsToFloat(le32(raw, offset + 40)),
                le16u(raw, offset + 44),
                raw[offset + 46] & 0xFF,
                raw[offset + 47] & 0xFF,
                le32(raw, offset + 48),
                le32(raw, offset + 52));
    }

    /** Parses {@code TBL_ENCHANTMENT} (table 5, stride 40) from an {@code MCNT} v1 image. */
    public static EnchantmentDef[] parseEnchantments(byte[] mcntRaw) {
        return parseEnchantments(mcntRaw, 0);
    }

    /**
     * Parses {@code TBL_ENCHANTMENT} (table 5, stride 40) from an {@code MCNT} v1 image, assigning
     * sequential {@link EnchantmentDef#defId} values starting at {@code baseDefIndex}.
     */
    public static EnchantmentDef[] parseEnchantments(byte[] mcntRaw, int baseDefIndex) {
        TableSlice slice = resolveTable(mcntRaw, TBL_ENCHANTMENT, STRIDE_ENCHANTMENT, "TBL_ENCHANTMENT", baseDefIndex);
        EnchantmentDef[] out = new EnchantmentDef[slice.count];
        for (int i = 0; i < slice.count; i++) {
            int at = slice.offset + i * STRIDE_ENCHANTMENT;
            String id = readUtf8Checked(mcntRaw, slice.poolOffset, slice.poolLength, le32(mcntRaw, at + 8),
                    le32(mcntRaw, at + 12));
            out[i] = decodeEnchantmentRecord(mcntRaw, at, baseDefIndex + i, id);
        }
        return out;
    }

    /** Decodes one 40-byte {@code EnchantmentDef} record with strict bounds checks. */
    public static EnchantmentDef decodeEnchantmentRecord(byte[] raw, int offset, int defId, String id) {
        if (raw == null || offset < 0 || raw.length < STRIDE_ENCHANTMENT
                || offset > raw.length - STRIDE_ENCHANTMENT) {
            throw new IllegalArgumentException("EnchantmentDef buffer out of bounds");
        }
        return new EnchantmentDef(
                defId,
                id,
                le64(raw, offset),
                le32(raw, offset + 8),
                le32(raw, offset + 12),
                raw[offset + 16] & 0xFF,
                raw[offset + 17] & 0xFF,
                le16u(raw, offset + 18),
                le16u(raw, offset + 20),
                le16u(raw, offset + 22),
                le16u(raw, offset + 24),
                le16u(raw, offset + 26),
                le16u(raw, offset + 28),
                le16u(raw, offset + 30),
                le32(raw, offset + 32),
                le32(raw, offset + 36));
    }

    /** Parses {@code TBL_EFFECT} (table 6, stride 32) from an {@code MCNT} v1 image. */
    public static EffectDef[] parseEffects(byte[] mcntRaw) {
        return parseEffects(mcntRaw, 0);
    }

    /**
     * Parses {@code TBL_EFFECT} (table 6, stride 32) from an {@code MCNT} v1 image, assigning
     * sequential {@link EffectDef#defId} values starting at {@code baseDefIndex}.
     */
    public static EffectDef[] parseEffects(byte[] mcntRaw, int baseDefIndex) {
        TableSlice slice = resolveTable(mcntRaw, TBL_EFFECT, STRIDE_EFFECT, "TBL_EFFECT", baseDefIndex);
        EffectDef[] out = new EffectDef[slice.count];
        for (int i = 0; i < slice.count; i++) {
            int at = slice.offset + i * STRIDE_EFFECT;
            String id = readUtf8Checked(mcntRaw, slice.poolOffset, slice.poolLength, le32(mcntRaw, at + 8),
                    le32(mcntRaw, at + 12));
            out[i] = decodeEffectRecord(mcntRaw, at, baseDefIndex + i, id);
        }
        return out;
    }

    /** Decodes one 32-byte {@code EffectDef} record with strict bounds checks. */
    public static EffectDef decodeEffectRecord(byte[] raw, int offset, int defId, String id) {
        if (raw == null || offset < 0 || raw.length < STRIDE_EFFECT || offset > raw.length - STRIDE_EFFECT) {
            throw new IllegalArgumentException("EffectDef buffer out of bounds");
        }
        return new EffectDef(
                defId,
                id,
                le64(raw, offset),
                le32(raw, offset + 8),
                le32(raw, offset + 12),
                le32(raw, offset + 16),
                raw[offset + 20] & 0xFF,
                raw[offset + 21] != 0,
                le32(raw, offset + 24),
                le32(raw, offset + 28));
    }

    /** Decoded 40-byte {@code MCNT} v1 {@code SoundDef} record ({@code TBL_SOUND = 8}). */
    public record SoundDef(
        int defId,
        String id,
        long idHash,
        String subtitle,
        float volume,
        float pitch,
        float range,
        int flags
    ) {
        public SoundDef {
            id = id == null ? "" : id;
            subtitle = subtitle == null ? "" : subtitle;
            if (!Float.isFinite(volume) || volume < 0.0f) {
                throw new IllegalArgumentException("SoundDef volume must be finite and non-negative: " + volume);
            }
            if (!Float.isFinite(pitch) || pitch < 0.0f) {
                throw new IllegalArgumentException("SoundDef pitch must be finite and non-negative: " + pitch);
            }
            if (!Float.isFinite(range) || range < 0.0f) {
                throw new IllegalArgumentException("SoundDef range must be finite and non-negative: " + range);
            }
        }

        /** Returns {@code true} when this sound declares a positive fixed attenuation range. */
        public boolean isFixedRange() {
            return (flags & SOUND_FLAG_FIXED_RANGE) != 0 && range > 0.0f;
        }
    }

    /** Decoded 32-byte {@code MCNT} v1 {@code CreativeTabDef} record ({@code TBL_CREATIVE_TAB = 12}). */
    public record CreativeTabDef(
        int defId,
        String id,
        long idHash,
        String title,
        int iconItemId,
        int sortOrder,
        int flags
    ) {
        public CreativeTabDef {
            id = id == null ? "" : id;
            title = title == null ? "" : title;
        }

        /** Returns a copy of this record with {@link #iconItemId()} set to {@code newIconItemId}. */
        public CreativeTabDef withIconItemId(int newIconItemId) {
            if (this.iconItemId == newIconItemId) {
                return this;
            }
            return new CreativeTabDef(defId, id, idHash, title, newIconItemId, sortOrder, flags);
        }
    }

    /**
     * Deterministic display ordering for mod creative tabs: grouped by {@code namespace}, then
     * ascending {@link CreativeTabDef#sortOrder()}, then full {@code id} (and {@code defId} tie-break).
     */
    public static final Comparator<CreativeTabDef> CREATIVE_TAB_ORDER = Comparator
        .comparing((CreativeTabDef td) -> namespaceOf(td.id()))
        .thenComparingInt(CreativeTabDef::sortOrder)
        .thenComparing(CreativeTabDef::id)
        .thenComparingInt(CreativeTabDef::defId);

    /** Returns the {@code namespace} prefix of a {@code namespace:path} ID, or {@code ""} if absent. */
    public static String namespaceOf(String id) {
        if (id == null) {
            return "";
        }
        int colon = id.indexOf(':');
        return colon > 0 ? id.substring(0, colon) : "";
    }

    /** Parses {@code TBL_SOUND} (table 8, stride 40) from an {@code MCNT} v1 image. */
    public static SoundDef[] parseSounds(byte[] mcntRaw) {
        return parseSounds(mcntRaw, 0);
    }

    /**
     * Parses {@code TBL_SOUND} (table 8, stride 40) from an {@code MCNT} v1 image, assigning
     * sequential {@link SoundDef#defId()} values starting at {@code baseDefIndex}.
     */
    public static SoundDef[] parseSounds(byte[] mcntRaw, int baseDefIndex) {
        TableSlice slice = resolveTable(mcntRaw, TBL_SOUND, STRIDE_SOUND, "TBL_SOUND", baseDefIndex);
        SoundDef[] out = new SoundDef[slice.count];
        for (int i = 0; i < slice.count; i++) {
            int at = slice.offset + i * STRIDE_SOUND;
            String id = readUtf8Checked(mcntRaw, slice.poolOffset, slice.poolLength,
                    le32(mcntRaw, at + 8), le32(mcntRaw, at + 12));
            String subtitle = readUtf8Checked(mcntRaw, slice.poolOffset, slice.poolLength,
                    le32(mcntRaw, at + 16), le32(mcntRaw, at + 20));
            out[i] = new SoundDef(
                    baseDefIndex + i,
                    id,
                    le64(mcntRaw, at),
                    subtitle,
                    Float.intBitsToFloat(le32(mcntRaw, at + 24)),
                    Float.intBitsToFloat(le32(mcntRaw, at + 28)),
                    Float.intBitsToFloat(le32(mcntRaw, at + 32)),
                    le32(mcntRaw, at + 36));
        }
        return out;
    }

    /** Parses {@code TBL_CREATIVE_TAB} (table 12, stride 32) from an {@code MCNT} v1 image. */
    public static CreativeTabDef[] parseCreativeTabs(byte[] mcntRaw) {
        return parseCreativeTabs(mcntRaw, 0);
    }

    /**
     * Parses {@code TBL_CREATIVE_TAB} (table 12, stride 32) from an {@code MCNT} v1 image,
     * assigning sequential {@link CreativeTabDef#defId()} values starting at {@code baseDefIndex}.
     */
    public static CreativeTabDef[] parseCreativeTabs(byte[] mcntRaw, int baseDefIndex) {
        TableSlice slice = resolveTable(mcntRaw, TBL_CREATIVE_TAB, STRIDE_CREATIVE_TAB, "TBL_CREATIVE_TAB", baseDefIndex);
        CreativeTabDef[] out = new CreativeTabDef[slice.count];
        for (int i = 0; i < slice.count; i++) {
            int at = slice.offset + i * STRIDE_CREATIVE_TAB;
            String id = readUtf8Checked(mcntRaw, slice.poolOffset, slice.poolLength,
                    le32(mcntRaw, at + 8), le32(mcntRaw, at + 12));
            String title = readUtf8Checked(mcntRaw, slice.poolOffset, slice.poolLength,
                    le32(mcntRaw, at + 16), le32(mcntRaw, at + 20));
            out[i] = new CreativeTabDef(
                    baseDefIndex + i,
                    id,
                    le64(mcntRaw, at),
                    title,
                    le32(mcntRaw, at + 24),
                    le16u(mcntRaw, at + 28),
                    le16u(mcntRaw, at + 30));
        }
        return out;
    }

    /**
     * Resolves which declared {@link CreativeTabDef} owns an item with {@code itemId} and
     * {@code tabId}, or returns {@code null} when {@code tabId} is {@link #CREATIVE_TAB_UNASSIGNED},
     * {@link #CREATIVE_TAB_HIDDEN}, or does not match any declared tab.
     *
     * <p>{@code tabId} is a canonical zero-based {@link CreativeTabDef#defId()} (including
     * {@code 0} for cross-namespace items explicitly assigned to tab {@code 0}). Callers must check
     * {@code tabId == CREATIVE_TAB_HIDDEN} before routing {@code null} into
     * {@link #DEFAULT_CREATIVE_TAB_ID}.
     */
    public static CreativeTabDef resolveCreativeTab(
            String itemId, int tabId, Map<Integer, CreativeTabDef> tabsByDefId) {
        if (tabId < 0 || tabsByDefId == null || tabsByDefId.isEmpty()) {
            return null;
        }
        return tabsByDefId.get(Integer.valueOf(tabId));
    }

    /**
     * Rebases a pack-local {@code ItemDef.tab_id} into a concatenated multi-pack tab table starting
     * at {@code baseTabIndex}, preserving {@link #CREATIVE_TAB_HIDDEN} and mapping out-of-range or
     * unassigned values (including {@code 0} in a zero-tab pack) to {@link #CREATIVE_TAB_UNASSIGNED}.
     */
    public static int rebaseCreativeTabId(int tabId, int packTabCount, int baseTabIndex) {
        if (tabId == CREATIVE_TAB_HIDDEN) {
            return CREATIVE_TAB_HIDDEN;
        }
        if (tabId >= 0 && tabId < packTabCount) {
            return baseTabIndex + tabId;
        }
        return CREATIVE_TAB_UNASSIGNED;
    }

    /**
     * Rebases a pack-local {@code CreativeTabDef.icon_item_id} into a concatenated multi-pack item
     * table starting at {@code baseItemIndex}, mapping out-of-range or unset values to
     * {@link #CREATIVE_TAB_ICON_NONE}.
     */
    public static int rebaseCreativeTabIconId(int iconItemId, int packItemCount, int baseItemIndex) {
        if (iconItemId >= 0 && iconItemId < packItemCount) {
            return baseItemIndex + iconItemId;
        }
        return CREATIVE_TAB_ICON_NONE;
    }

    /**
     * Packs a creative tab {@code (rowOrdinal, column)} slot into one 64-bit key for duplicate
     * checks matching {@code CreativeModeTabs.validate()}.
     */
    public static long packCreativeTabSlot(int rowOrdinal, int column) {
        return (((long) rowOrdinal) << 32) | (column & 0xFFFFFFFFL);
    }

    /**
     * Allocates the next unoccupied {@code (rowOrdinal, column)} slot (alternating row {@code 0}
     * and row {@code 1} starting at {@link #CREATIVE_TAB_FIRST_MOD_COLUMN}), records it in
     * {@code occupied}, and returns the packed key from {@link #packCreativeTabSlot(int, int)}.
     */
    public static long allocateCreativeTabSlot(Set<Long> occupied) {
        Objects.requireNonNull(occupied, "occupied");
        for (int col = CREATIVE_TAB_FIRST_MOD_COLUMN; col < Integer.MAX_VALUE; col++) {
            for (int row = 0; row < 2; row++) {
                long packed = packCreativeTabSlot(row, col);
                if (occupied.add(Long.valueOf(packed))) {
                    return packed;
                }
            }
        }
        throw new IllegalStateException("exhausted creative tab (row, column) slots");
    }

    /** Immutable 56-byte {@code MCNT} v1 {@code EntityDef} record ({@code TBL_ENTITY = 4}). */
    public static final class EntityDef {
        public final int defId;
        public final String id;
        public final long idHash;
        public final int nameOff;
        public final int nameLen;
        public final float width;
        public final float height;
        public final float eyeHeight;
        public final float maxHp;
        public final float moveSpeed;
        public final float attackDmg;
        public final float armor;
        public final int trackingRange;
        public final int updateInterval;
        public final int spawnGroup;
        public final int flags;
        public final int modelId;
        public final List<EntitySeat> seats;
        public final boolean noSneakDismount;

        /** Constructs an immutable {@code EntityDef} with no declared seats. */
        public EntityDef(
                int defId,
                String id,
                long idHash,
                int nameOff,
                int nameLen,
                float width,
                float height,
                float eyeHeight,
                float maxHp,
                float moveSpeed,
                float attackDmg,
                float armor,
                int trackingRange,
                int updateInterval,
                int spawnGroup,
                int flags,
                int modelId) {
            this(defId, id, idHash, nameOff, nameLen, width, height, eyeHeight, maxHp, moveSpeed,
                    attackDmg, armor, trackingRange, updateInterval, spawnGroup, flags, modelId,
                    List.of(), (flags & ENT_NO_SNEAK_DISMOUNT) != 0);
        }

        /** Constructs an immutable {@code EntityDef} with optional declared seats and dismount policy. */
        public EntityDef(
                int defId,
                String id,
                long idHash,
                int nameOff,
                int nameLen,
                float width,
                float height,
                float eyeHeight,
                float maxHp,
                float moveSpeed,
                float attackDmg,
                float armor,
                int trackingRange,
                int updateInterval,
                int spawnGroup,
                int flags,
                int modelId,
                List<EntitySeat> seats,
                boolean noSneakDismount) {
            this.defId = defId;
            this.id = id == null ? "" : id;
            this.idHash = idHash;
            this.nameOff = nameOff;
            this.nameLen = nameLen;
            this.width = requireFiniteNonNeg(width, "width");
            this.height = requireFiniteNonNeg(height, "height");
            this.eyeHeight = requireFiniteNonNeg(eyeHeight, "eyeHeight");
            this.maxHp = requireFiniteNonNeg(maxHp, "maxHp");
            this.moveSpeed = requireFiniteNonNeg(moveSpeed, "moveSpeed");
            this.attackDmg = requireFiniteNonNeg(attackDmg, "attackDmg");
            this.armor = requireFiniteNonNeg(armor, "armor");
            this.trackingRange = trackingRange & 0xFFFF;
            this.updateInterval = updateInterval & 0xFF;
            this.spawnGroup = spawnGroup & 0xFF;
            this.flags = flags;
            this.modelId = modelId;
            List<EntitySeat> copy = seats == null ? List.of() : List.copyOf(seats);
            if (copy.size() > MAX_ENTITY_SEATS) {
                throw new IllegalArgumentException("EntityDef exceeds MAX_ENTITY_SEATS: " + copy.size());
            }
            this.seats = copy;
            this.noSneakDismount = noSneakDismount || (flags & ENT_NO_SNEAK_DISMOUNT) != 0;
        }

        /** Returns a copy of this {@code EntityDef} with {@code seats} and {@code noSneakDismount} attached. */
        public EntityDef withSeats(List<EntitySeat> newSeats, boolean newNoSneakDismount) {
            return new EntityDef(
                    defId, id, idHash, nameOff, nameLen, width, height, eyeHeight, maxHp, moveSpeed,
                    attackDmg, armor, trackingRange, updateInterval, spawnGroup, flags, modelId,
                    newSeats, newNoSneakDismount);
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof EntityDef)) {
                return false;
            }
            EntityDef o = (EntityDef) obj;
            return defId == o.defId
                    && id.equals(o.id)
                    && idHash == o.idHash
                    && nameOff == o.nameOff
                    && nameLen == o.nameLen
                    && Float.floatToRawIntBits(width) == Float.floatToRawIntBits(o.width)
                    && Float.floatToRawIntBits(height) == Float.floatToRawIntBits(o.height)
                    && Float.floatToRawIntBits(eyeHeight) == Float.floatToRawIntBits(o.eyeHeight)
                    && Float.floatToRawIntBits(maxHp) == Float.floatToRawIntBits(o.maxHp)
                    && Float.floatToRawIntBits(moveSpeed) == Float.floatToRawIntBits(o.moveSpeed)
                    && Float.floatToRawIntBits(attackDmg) == Float.floatToRawIntBits(o.attackDmg)
                    && Float.floatToRawIntBits(armor) == Float.floatToRawIntBits(o.armor)
                    && trackingRange == o.trackingRange
                    && updateInterval == o.updateInterval
                    && spawnGroup == o.spawnGroup
                    && flags == o.flags
                    && modelId == o.modelId
                    && seats.equals(o.seats)
                    && noSneakDismount == o.noSneakDismount;
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                    Integer.valueOf(defId), id, Long.valueOf(idHash),
                    Integer.valueOf(nameOff), Integer.valueOf(nameLen),
                    Integer.valueOf(Float.floatToRawIntBits(width)),
                    Integer.valueOf(Float.floatToRawIntBits(height)),
                    Integer.valueOf(Float.floatToRawIntBits(eyeHeight)),
                    Integer.valueOf(Float.floatToRawIntBits(maxHp)),
                    Integer.valueOf(Float.floatToRawIntBits(moveSpeed)),
                    Integer.valueOf(Float.floatToRawIntBits(attackDmg)),
                    Integer.valueOf(Float.floatToRawIntBits(armor)),
                    Integer.valueOf(trackingRange), Integer.valueOf(updateInterval),
                    Integer.valueOf(spawnGroup), Integer.valueOf(flags), Integer.valueOf(modelId),
                    seats, Boolean.valueOf(noSneakDismount));
        }

        @Override
        public String toString() {
            return "EntityDef(defId=" + defId + ", id=" + id + ", size=" + width + "x" + height
                    + ", hp=" + maxHp + ", group=" + spawnGroup + ")";
        }
    }

    /** Immutable 40-byte {@code MCNT} v1 {@code EnchantmentDef} record ({@code TBL_ENCHANTMENT = 5}). */
    public static final class EnchantmentDef {
        public final int defId;
        public final String id;
        public final long idHash;
        public final int nameOff;
        public final int nameLen;
        public final int minLevel;
        public final int maxLevel;
        public final int weight;
        public final int minCostBase;
        public final int minCostPerLvl;
        public final int maxCostBase;
        public final int maxCostPerLvl;
        public final int anvilCost;
        public final int targetMask;
        public final int flags;
        public final int exclusiveGroup;

        /** Constructs an immutable {@code EnchantmentDef}. */
        public EnchantmentDef(
                int defId,
                String id,
                long idHash,
                int nameOff,
                int nameLen,
                int minLevel,
                int maxLevel,
                int weight,
                int minCostBase,
                int minCostPerLvl,
                int maxCostBase,
                int maxCostPerLvl,
                int anvilCost,
                int targetMask,
                int flags,
                int exclusiveGroup) {
            this.defId = defId;
            this.id = id == null ? "" : id;
            this.idHash = idHash;
            this.nameOff = nameOff;
            this.nameLen = nameLen;
            this.minLevel = minLevel & 0xFF;
            this.maxLevel = maxLevel & 0xFF;
            this.weight = weight & 0xFFFF;
            this.minCostBase = minCostBase & 0xFFFF;
            this.minCostPerLvl = minCostPerLvl & 0xFFFF;
            this.maxCostBase = maxCostBase & 0xFFFF;
            this.maxCostPerLvl = maxCostPerLvl & 0xFFFF;
            this.anvilCost = anvilCost & 0xFFFF;
            this.targetMask = targetMask & 0xFFFF;
            this.flags = flags;
            this.exclusiveGroup = exclusiveGroup;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof EnchantmentDef)) {
                return false;
            }
            EnchantmentDef o = (EnchantmentDef) obj;
            return defId == o.defId
                    && id.equals(o.id)
                    && idHash == o.idHash
                    && nameOff == o.nameOff
                    && nameLen == o.nameLen
                    && minLevel == o.minLevel
                    && maxLevel == o.maxLevel
                    && weight == o.weight
                    && minCostBase == o.minCostBase
                    && minCostPerLvl == o.minCostPerLvl
                    && maxCostBase == o.maxCostBase
                    && maxCostPerLvl == o.maxCostPerLvl
                    && anvilCost == o.anvilCost
                    && targetMask == o.targetMask
                    && flags == o.flags
                    && exclusiveGroup == o.exclusiveGroup;
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                    Integer.valueOf(defId), id, Long.valueOf(idHash),
                    Integer.valueOf(nameOff), Integer.valueOf(nameLen),
                    Integer.valueOf(minLevel), Integer.valueOf(maxLevel),
                    Integer.valueOf(weight), Integer.valueOf(minCostBase),
                    Integer.valueOf(minCostPerLvl), Integer.valueOf(maxCostBase),
                    Integer.valueOf(maxCostPerLvl), Integer.valueOf(anvilCost),
                    Integer.valueOf(targetMask), Integer.valueOf(flags),
                    Integer.valueOf(exclusiveGroup));
        }

        @Override
        public String toString() {
            return "EnchantmentDef(defId=" + defId + ", id=" + id + ", levels=" + minLevel + ".."
                    + maxLevel + ", weight=" + weight + ", mask=0x" + Integer.toHexString(targetMask) + ")";
        }
    }

    /** Immutable 32-byte {@code MCNT} v1 {@code EffectDef} record ({@code TBL_EFFECT = 6}). */
    public static final class EffectDef {
        public final int defId;
        public final String id;
        public final long idHash;
        public final int nameOff;
        public final int nameLen;
        public final int colorRgba;
        public final int category;
        public final boolean isInstant;
        public final int tickInterval;
        public final int flags;

        /** Constructs an immutable {@code EffectDef}. */
        public EffectDef(
                int defId,
                String id,
                long idHash,
                int nameOff,
                int nameLen,
                int colorRgba,
                int category,
                boolean isInstant,
                int tickInterval,
                int flags) {
            this.defId = defId;
            this.id = id == null ? "" : id;
            this.idHash = idHash;
            this.nameOff = nameOff;
            this.nameLen = nameLen;
            this.colorRgba = colorRgba;
            this.category = category & 0xFF;
            this.isInstant = isInstant;
            this.tickInterval = tickInterval;
            this.flags = flags;
        }

        /** Returns the 24-bit RGB color ({@code colorRgba >>> 8}) expected by Minecraft. */
        public int colorRgb() {
            return colorRgba >>> 8;
        }

        /** Returns {@code true} when {@link #category} is {@link #EFF_HARMFUL}. */
        public boolean isHarmful() {
            return category == EFF_HARMFUL;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof EffectDef)) {
                return false;
            }
            EffectDef o = (EffectDef) obj;
            return defId == o.defId
                    && id.equals(o.id)
                    && idHash == o.idHash
                    && nameOff == o.nameOff
                    && nameLen == o.nameLen
                    && colorRgba == o.colorRgba
                    && category == o.category
                    && isInstant == o.isInstant
                    && tickInterval == o.tickInterval
                    && flags == o.flags;
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                    Integer.valueOf(defId), id, Long.valueOf(idHash),
                    Integer.valueOf(nameOff), Integer.valueOf(nameLen),
                    Integer.valueOf(colorRgba), Integer.valueOf(category),
                    Boolean.valueOf(isInstant), Integer.valueOf(tickInterval),
                    Integer.valueOf(flags));
        }

        @Override
        public String toString() {
            return "EffectDef(defId=" + defId + ", id=" + id + ", color=0x"
                    + Integer.toHexString(colorRgba) + ", cat=" + category + ", instant=" + isInstant + ")";
        }
    }

    private static final class TableSlice {
        final int offset;
        final int count;
        final int poolOffset;
        final int poolLength;

        TableSlice(int offset, int count, int poolOffset, int poolLength) {
            this.offset = offset;
            this.count = count;
            this.poolOffset = poolOffset;
            this.poolLength = poolLength;
        }
    }

    private static TableSlice resolveTable(
            byte[] raw, int tableIdx, int expectedStride, String tableName, int baseDefIndex) {
        if (baseDefIndex < 0) {
            throw new IllegalArgumentException("invalid MCNT: negative baseDefIndex " + baseDefIndex);
        }
        if (raw == null || raw.length < MCNT_HEADER_AND_DIR_BYTES) {
            throw new IllegalArgumentException("invalid MCNT: truncated header");
        }
        if (le32(raw, 0) != MCNT_MAGIC) {
            throw new IllegalArgumentException("invalid MCNT: bad magic");
        }
        if (le32(raw, 4) != MCNT_VERSION) {
            throw new IllegalArgumentException("invalid MCNT: unsupported version");
        }
        if (le32(raw, 12) != MCNT_TABLE_COUNT) {
            throw new IllegalArgumentException("invalid MCNT: bad table count");
        }
        long total = le64(raw, 16);
        if (total < MCNT_HEADER_AND_DIR_BYTES || total > raw.length) {
            throw new IllegalArgumentException("invalid MCNT: bad total length");
        }
        long poolOff = Integer.toUnsignedLong(le32(raw, 24));
        long poolLen = Integer.toUnsignedLong(le32(raw, 28));
        checkRange(poolOff, poolLen, total, "string pool");

        int dirBase = MCNT_HEADER_BYTES + tableIdx * MCNT_DIR_ENTRY_BYTES;
        long off = Integer.toUnsignedLong(le32(raw, dirBase));
        long cnt = Integer.toUnsignedLong(le32(raw, dirBase + 4));
        int stride = le32(raw, dirBase + 8);
        if (stride != expectedStride) {
            throw new IllegalArgumentException("invalid MCNT: bad " + tableName + " stride " + stride);
        }
        if (cnt > MAX_RECORDS) {
            throw new IllegalArgumentException("invalid MCNT: " + tableName + " too large " + cnt);
        }
        if ((long) baseDefIndex + cnt > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "invalid MCNT: defId overflow for baseDefIndex=" + baseDefIndex + " count=" + cnt);
        }
        if (cnt > total / expectedStride) {
            throw new IllegalArgumentException("invalid MCNT: " + tableName + " size overflow");
        }
        checkRange(off, cnt * expectedStride, total, tableName);
        return new TableSlice((int) off, (int) cnt, (int) poolOff, (int) poolLen);
    }

    private static void validateMcCode(int mcCode) {
        if (mcCode != HostAbi.MC_1_7_10
            && mcCode != HostAbi.MC_1_21_1
            && mcCode != HostAbi.MC_26_1_2
            && mcCode != HostAbi.MC_26_4_1) {
            throw new IllegalArgumentException("unsupported Minecraft version code: " + mcCode);
        }
    }

    private static void requireModernMcCode(int mcCode) {
        if (mcCode != HostAbi.MC_1_21_1 && mcCode < HostAbi.MC_26_1_2) {
            throw new IllegalArgumentException(
                    "expected modern Minecraft version (1.21.1 or 26.1.2), got: " + mcCode);
        }
    }


    private static boolean isPathChar(char c) {
        return isNamespaceChar(c);
    }

    private static void appendJsonString(StringBuilder sb, String value) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20 || c == '\u2028' || c == '\u2029') {
                        sb.append("\\u")
                                .append(HEX[(c >>> 12) & 0xF])
                                .append(HEX[(c >>> 8) & 0xF])
                                .append(HEX[(c >>> 4) & 0xF])
                                .append(HEX[c & 0xF]);
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        sb.append('"');
    }

    private static void checkRange(long off, long len, long total, String name) {
        if ((len > 0L && (off < MCNT_HEADER_AND_DIR_BYTES || off > total || len > total - off))
                || (len == 0L && off != 0L && (off < MCNT_HEADER_AND_DIR_BYTES || off > total))) {
            throw new IllegalArgumentException("invalid MCNT: " + name + " out of bounds");
        }
    }

    private static String readUtf8Checked(byte[] buf, int poolOff, int poolLen, int off, int len) {
        if (len == 0) {
            return "";
        }
        long o = Integer.toUnsignedLong(off);
        long l = Integer.toUnsignedLong(len);
        if (o > poolLen || l > poolLen - o) {
            throw new IllegalArgumentException("invalid MCNT: string pool slice out of bounds");
        }
        int start = poolOff + (int) o;
        int n = (int) l;
        if (!isValidUtf8(buf, start, n)) {
            throw new IllegalArgumentException("invalid MCNT: invalid UTF-8 in string pool");
        }
        return new String(buf, start, n, StandardCharsets.UTF_8);
    }

    private static boolean isValidUtf8(byte[] buf, int off, int len) {
        int i = off;
        int end = off + len;
        while (i < end) {
            int b0 = buf[i] & 0xFF;
            if (b0 < 0x80) {
                i++;
            } else if (b0 >= 0xC2 && b0 <= 0xDF) {
                if (i + 1 >= end || (buf[i + 1] & 0xC0) != 0x80) {
                    return false;
                }
                i += 2;
            } else if (b0 == 0xE0) {
                if (i + 2 >= end) {
                    return false;
                }
                int b1 = buf[i + 1] & 0xFF;
                if (b1 < 0xA0 || b1 > 0xBF || (buf[i + 2] & 0xC0) != 0x80) {
                    return false;
                }
                i += 3;
            } else if ((b0 >= 0xE1 && b0 <= 0xEC) || (b0 >= 0xEE && b0 <= 0xEF)) {
                if (i + 2 >= end || (buf[i + 1] & 0xC0) != 0x80 || (buf[i + 2] & 0xC0) != 0x80) {
                    return false;
                }
                i += 3;
            } else if (b0 == 0xED) {
                if (i + 2 >= end) {
                    return false;
                }
                int b1 = buf[i + 1] & 0xFF;
                if (b1 < 0x80 || b1 > 0x9F || (buf[i + 2] & 0xC0) != 0x80) {
                    return false;
                }
                i += 3;
            } else if (b0 == 0xF0) {
                if (i + 3 >= end) {
                    return false;
                }
                int b1 = buf[i + 1] & 0xFF;
                if (b1 < 0x90 || b1 > 0xBF || (buf[i + 2] & 0xC0) != 0x80 || (buf[i + 3] & 0xC0) != 0x80) {
                    return false;
                }
                i += 4;
            } else if (b0 >= 0xF1 && b0 <= 0xF3) {
                if (i + 3 >= end || (buf[i + 1] & 0xC0) != 0x80
                        || (buf[i + 2] & 0xC0) != 0x80 || (buf[i + 3] & 0xC0) != 0x80) {
                    return false;
                }
                i += 4;
            } else if (b0 == 0xF4) {
                if (i + 3 >= end) {
                    return false;
                }
                int b1 = buf[i + 1] & 0xFF;
                if (b1 < 0x80 || b1 > 0x8F || (buf[i + 2] & 0xC0) != 0x80 || (buf[i + 3] & 0xC0) != 0x80) {
                    return false;
                }
                i += 4;
            } else {
                return false;
            }
        }
        return true;
    }

    private static int le16u(byte[] d, int i) {
        return (d[i] & 0xFF) | ((d[i + 1] & 0xFF) << 8);
    }

    private static int le32(byte[] d, int i) {
        return (d[i] & 0xFF)
                | ((d[i + 1] & 0xFF) << 8)
                | ((d[i + 2] & 0xFF) << 16)
                | ((d[i + 3] & 0xFF) << 24);
    }

    private static long le64(byte[] d, int i) {
        return (le32(d, i) & 0xFFFFFFFFL) | ((le32(d, i + 4) & 0xFFFFFFFFL) << 32);
    }
}
