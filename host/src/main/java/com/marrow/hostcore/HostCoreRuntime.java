package com.marrow.hostcore;

import com.marrow.bridge.MarrowBridge;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.ref.WeakReference;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Unified lifecycle manager for all Marrow {@code hostcore} components across
 * Minecraft 1.7.10, 1.21.1, and 26.1.2 (Java 8..21 JNI and Java 22+ FFM).
 *
 * <p>Owns the 4096-byte, 128-byte-aligned {@code HostFrame}, five disjoint
 * cache-line-padded SPSC rings ({@link DualSpscRing.DualDomainRings}), the
 * rate-limited {@link HostDiagRing}, mappings, declarative {@code MCPT1} patch
 * table, persistent {@link TransformCache}, and all host-side gameplay/render
 * synchronization helpers. Client/render commands and server commands are
 * drained exclusively on their respective domain rings without cross-thread
 * contention.
 */
public final class HostCoreRuntime {
    /** Maximum number of mounted {@code .clot} image slots ({@code 0..255}). */
    public static final int MAX_CLOT_SLOTS = 256;

    /** Maximum byte size for streamed Minecraft font PNG textures (2 MiB, supporting HD 512x512 packs). */
    public static final int MAX_FONT_PNG_BYTES = 2_097_152;

    /** Maximum byte size for streamed Minecraft {@code default.json} font provider descriptors (512 KiB). */
    public static final int MAX_FONT_JSON_BYTES = 524_288;

    /** Native config key carrying lowercase hex of {@code assets/minecraft/textures/font/ascii.png}. */
    public static final String CFG_MC_FONT_ASCII_HEX = "ui.mc_font_ascii_hex";

    /** Native config key carrying lowercase hex of {@code assets/minecraft/textures/font/nonlatin_european.png}. */
    public static final String CFG_MC_FONT_NONLATIN_HEX = "ui.mc_font_nonlatin_hex";

    /** Native config key carrying lowercase hex of {@code assets/minecraft/font/default.json}. */
    public static final String CFG_MC_FONT_DEFAULT_JSON_HEX = "ui.mc_font_default_json_hex";

    /** Native config key carrying lowercase hex of {@code assets/minecraft/font/include/default.json}. */
    public static final String CFG_MC_FONT_INCLUDE_DEFAULT_JSON_HEX = "ui.mc_font_include_default_json_hex";

    /** Native config key carrying the absolute path of the running {@code minecraft-*.jar}. */
    public static final String CFG_MC_JAR_PATH = "ui.mc_jar_path";

    /** Config key carrying {@link HostDiagRing#problemsJson} to the runtime, which serves it as {@code host_diag} in {@code GET /state}. */
    static final String CFG_HOST_DIAG = "host.diag";
    private static final int MAX_PUBLISHED_DIAG_CODES = 16;
    private static final int MAX_PENDING_LOAD_FAILURE_NOTICES = 64;

    /** Native config key toggling vanilla directional block shading bypass ({@code "1"} = disabled). */
    public static final String CFG_SHADER_OLD_LIGHTING_DISABLED = "shader.old_lighting_disabled";

    static final String CHANNEL_MARROW_RAW = "marrow:raw";
    static final int NET_TARGET_BROADCAST = 0xFFFFFFFF;
    static final int NET_TARGET_TRACKING = 0x80000000;
    /**
     * Sentinel written onto a shared-arena {@link #NET_TARGET_TRACKING} record before advancing
     * {@link HostAbi#RING_LIMIT_OFF} when the local singleplayer owner does not track that chunk.
     */
    static final int NET_TARGET_SKIP_LOCAL = 0x80000001;
    /** {@code CMD_NET_SEND} flag bit carrying a 12-byte {@code (dim, cx, cz)} chunk-tracking target. */
    public static final int NET_SEND_FLAG_TRACKING = 1;
    /** Byte length of the little-endian {@code (dim: i32, cx: i32, cz: i32)} tracking payload. */
    public static final int NET_SEND_TRACKING_BYTES = 12;
    /** Maximum wire byte length of a Minecraft 26.4.1 {@code ServerboundCustomPayloadPacket} payload. */
    public static final int MAX_C2S_PAYLOAD_BYTES = 32_767;
    /** Maximum wire byte length of a Minecraft 26.4.1 {@code ClientboundCustomPayloadPacket} payload. */
    public static final int MAX_S2C_PAYLOAD_BYTES = 1024 * 1024;
    private static final int MAX_NET_DRAIN_PER_CMD = 8192;

    /** Setting (config key or system property) that lets native terrain draw into an active shader pack's G-buffer. */
    static final String CFG_TERRAIN_SHADED_MDI = "terrain.shaded_mdi";
    /** System property that stops vanilla from meshing sections the native terrain renderer draws (used by {@code bench-ab}). */
    static final String PROP_PERF_ENABLED = "marrow.perf.enabled";

    /** Relative byte offset of {@code BloodUbo.extra[22]} ({@code [r, g, b, a]: f32[4]}, host {@code 0xCE0..0xCEF}). */
    static final long UBO_EXTRA_TERRAIN_FOG_COLOR = 1760L;

    /** Relative byte offset of {@code BloodUbo.extra[23]} ({@code [start: f32, end: f32, shape: i32, valid: u32]}, host {@code 0xCF0..0xCFF}). */
    static final long UBO_EXTRA_TERRAIN_FOG_RANGE = 1776L;

    /** Spherical terrain linear fog shape ({@code gpu.TERRAIN_FOG_SHAPE_SPHERICAL}). */
    static final int TERRAIN_FOG_SHAPE_SPHERICAL = 0;

    /** Cylindrical terrain linear fog shape ({@code gpu.TERRAIN_FOG_SHAPE_CYLINDRICAL}). */
    static final int TERRAIN_FOG_SHAPE_CYLINDRICAL = 1;

    /**
     * Native config key publishing the off-heap {@code MCD1} component delta {@link DualSpscRing}
     * descriptor formatted as {@code "<addr>:<len>"} (unsigned decimal byte address and total
     * mapped region byte length).
     */
    public static final String CFG_COMPONENT_DELTA_RING = "marrow.component_delta_ring";

    /** Circular data byte capacity of the off-heap {@code MCD1} component delta ring ({@code 256 KiB}). */
    public static final long COMPONENT_DELTA_RING_CAPACITY = 256L * 1024L;

    /**
     * Native config key publishing the off-heap vanilla-container {@link HostAbi#CMD_PORT_MIRROR_SYNC}
     * {@link DualSpscRing} descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_PORT_MIRROR_RING = "marrow.port_mirror_ring";

    /** Circular data byte capacity of the off-heap vanilla port mirror ring ({@code 256 KiB}). */
    public static final long PORT_MIRROR_RING_CAPACITY = 256L * 1024L;

    /**
     * Native config key publishing the off-heap live entity/player mirror ({@code MEM1})
     * {@link DualSpscRing} descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_ENTITY_MIRROR_RING = "marrow.entity_mirror_ring";

    /** Circular data byte capacity of the off-heap live entity mirror ring ({@code 512 KiB}). */
    public static final long ENTITY_MIRROR_RING_CAPACITY = 512L * 1024L;

    /**
     * Native config key publishing the off-heap open client menu mirror ({@code MMN1})
     * {@link DualSpscRing} descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_MENU_MIRROR_RING = "marrow.menu_mirror_ring";

    /** Circular data byte capacity of the off-heap open client menu mirror ring ({@code 64 KiB}). */
    public static final long MENU_MIRROR_RING_CAPACITY = 64L * 1024L;

    /**
     * Native config key publishing the off-heap queued client menu action ({@code MMA1})
     * {@link DualSpscRing} descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_MENU_ACTION_RING = "marrow.menu_action_ring";

    /** Circular data byte capacity of the off-heap queued client menu action ring ({@code 16 KiB}). */
    public static final long MENU_ACTION_RING_CAPACITY = 16L * 1024L;

    /**
     * Native config key publishing the off-heap player item-stack details ({@code MID1})
     * {@link DualSpscRing} descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_PLAYER_ITEM_DETAILS_RING = "marrow.player_item_details_ring";

    /** Circular data byte capacity of the off-heap player item-details ring ({@code 512 KiB}). */
    public static final long PLAYER_ITEM_DETAILS_RING_CAPACITY = 512L * 1024L;

    /**
     * Native config key publishing the off-heap open-menu item-stack details ({@code MID1})
     * {@link DualSpscRing} descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_MENU_ITEM_DETAILS_RING = "marrow.menu_item_details_ring";

    /** Circular data byte capacity of the off-heap open-menu item-details ring ({@code 512 KiB}). */
    public static final long MENU_ITEM_DETAILS_RING_CAPACITY = 512L * 1024L;

    /**
     * Native config key publishing the off-heap live redstone signal mirror ({@code MRS1})
     * {@link DualSpscRing} descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_REDSTONE_MIRROR_RING = "marrow.redstone_mirror_ring";

    /** Circular data byte capacity of the off-heap live redstone mirror ring ({@code 64 KiB}). */
    public static final long REDSTONE_MIRROR_RING_CAPACITY = 64L * 1024L;

    /**
     * Native config key publishing the off-heap live redstone action ({@code MRS1})
     * {@link DualSpscRing} descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_REDSTONE_ACTION_RING = "marrow.redstone_action_ring";

    /** Circular data byte capacity of the off-heap live redstone action ring ({@code 64 KiB}). */
    public static final long REDSTONE_ACTION_RING_CAPACITY = 64L * 1024L;

    /** Fixed byte length of one {@code MRS1} redstone sideband ring record. */
    public static final int REDSTONE_REC_BYTES = 20;

    /** {@code MRS1} opcode: host-to-native mirrored redstone signal ({@code 0..15}). */
    public static final byte REDSTONE_OP_MIRROR = 0;

    /** {@code MRS1} opcode: native-to-host emitted redstone signal ({@code 0..15}). */
    public static final byte REDSTONE_OP_SET = 1;

    /** {@code MRS1} opcode: native-to-host watch subscription for a queried block position. */
    public static final byte REDSTONE_OP_WATCH = 2;

    /**
     * Native config key publishing the off-heap client audio/mic mirror ({@code MAM1})
     * {@link DualSpscRing} descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_AUDIO_MIRROR_RING = "marrow.audio_mirror_ring";

    /** Circular data byte capacity of the off-heap client audio/mic mirror ring ({@code 256 KiB}). */
    public static final long AUDIO_MIRROR_RING_CAPACITY = 256L * 1024L;

    /**
     * Native config key publishing the off-heap client audio/mic command ({@code MAU1})
     * {@link DualSpscRing} descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_AUDIO_CMD_RING = "marrow.audio_cmd_ring";

    /** Circular data byte capacity of the off-heap client audio/mic command ring ({@code 512 KiB}). */
    public static final long AUDIO_CMD_RING_CAPACITY = 512L * 1024L;

    /**
     * Native config key publishing the off-heap client HUD mirror ({@code MHD1})
     * {@link DualSpscRing} descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_HUD_MIRROR_RING = "marrow.hud_mirror_ring";

    /** Circular data byte capacity of the off-heap client HUD mirror ring ({@code 128 KiB}). */
    public static final long HUD_MIRROR_RING_CAPACITY = 128L * 1024L;

    /**
     * Native config key publishing the off-heap mirrored block-change ({@code MBC1})
     * {@link DualSpscRing} descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_BLOCK_CHANGE_RING = "marrow.block_change_ring";

    /** Circular data byte capacity of the off-heap block-change mirror ring ({@code 256 KiB}). */
    public static final long BLOCK_CHANGE_RING_CAPACITY = 256L * 1024L;

    /**
     * Native config key publishing the off-heap world metadata and sign mirror ({@code MWM1})
     * {@link DualSpscRing} descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_WORLD_META_RING = "marrow.world_meta_ring";

    /** Circular data byte capacity of the off-heap world metadata and sign mirror ring ({@code 512 KiB}). */
    public static final long WORLD_META_RING_CAPACITY = 512L * 1024L;

    /**
     * Native config key publishing the lazy off-heap distant-terrain LOD command ({@code MLD1})
     * {@link DualSpscRing} descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_LOD_CMD_RING = "marrow.lod_cmd_ring";

    /** Circular data byte capacity of the off-heap LOD command ring ({@code 32 MiB}). */
    public static final long LOD_CMD_RING_CAPACITY = 32L * 1024L * 1024L;

    /**
     * Native config key publishing the lazy off-heap GPU metadata mirror ({@code MGM1})
     * {@link DualSpscRing} descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_GPU_META_RING = "marrow.gpu_meta_ring";

    /** Circular data byte capacity of the off-heap GPU metadata mirror ring ({@code 64 KiB}). */
    public static final long GPU_META_RING_CAPACITY = 64L * 1024L;

    /**
     * Native config key publishing the lazy off-heap bulk-net outbound ({@code MBN1}, native to JVM)
     * {@link DualSpscRing} descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_BULK_NET_TX_RING = "marrow.bulk_net_tx_ring";

    /**
     * Native config key publishing the lazy off-heap bulk-net inbound ({@code MBN1}, JVM to native)
     * {@link DualSpscRing} descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_BULK_NET_RX_RING = "marrow.bulk_net_rx_ring";

    /** Circular data byte capacity of each lazy off-heap bulk-net ring ({@code 8 MiB}). */
    public static final long BULK_NET_RING_CAPACITY = 8L * 1024L * 1024L;

    /**
     * Native config key publishing the lazy off-heap compiled-section seam-mask ({@code MRS2})
     * retained region descriptor formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_RENDERED_SECTIONS_REGION = "marrow.rendered_sections_region";

    /**
     * Native config key carrying the unsigned decimal {@code abi_vtable.SVC_BIT_*} mask
     * advertised by {@code Core.host_caps_mask}.
     */
    public static final String CFG_HOST_SVC_CAPS_MASK = "marrow.host_svc_caps_mask";

    /**
     * Native config key carrying the unsigned decimal server world seed returned by
     * {@code Core.rng_seed()} (empty resets to the canonical default seed).
     */
    public static final String CFG_WORLD_SEED = "marrow.world_seed";

    /** Bitmask covering all 17 {@code abi_vtable.SVC_BIT_*} service groups ({@code 0x1FFFF}). */
    public static final long SVC_ALL_MASK = 0x1FFFFL;

    /** Client-only {@code abi_vtable.SVC_BIT_*} bits ({@code Input|Ui|Gpu|InputWrite|MenuWrite|Audio|Mic|Files}). */
    public static final long SVC_CLIENT_ONLY_BITS =
        (1L << 1) | (1L << 5) | (1L << 6) | (1L << 11) | (1L << 12) | (1L << 13) | (1L << 14) | (1L << 15);

    /** Server-only {@code abi_vtable.SVC_BIT_*} bits ({@code Admin|WorldWrite}). */
    public static final long SVC_SERVER_ONLY_BITS = (1L << 4) | (1L << 8);

    /** {@code Core.host_caps_mask} advertised on a dedicated server ({@code 0x1079D}). */
    public static final long SVC_DEDICATED_SERVER_MASK = SVC_ALL_MASK & ~SVC_CLIENT_ONLY_BITS;

    /** {@code Core.host_caps_mask} advertised on a remote client-only session ({@code 0x1FEEF}). */
    public static final long SVC_CLIENT_REMOTE_MASK = SVC_ALL_MASK & ~SVC_SERVER_ONLY_BITS;

    /** Maximum raw byte length accepted for {@link #CFG_VANILLA_TAGS_MTAG_HEX} before hex encoding. */
    public static final int MAX_VANILLA_TAGS_MTAG_BYTES = 5_242_880 / 2;

    /** Immutable dimension-scoped block coordinate key for live redstone state. */
    public record RedstonePos(int dim, int x, int y, int z) {}

    /**
     * Native config key publishing the retained dense UTF-8 LF-delimited
     * {@code Block.BLOCK_STATE_REGISTRY} off-heap region formatted as {@code "<addr>:<len>"}.
     */
    public static final String CFG_SHADER_BLOCK_STATES_REGION = "shader.block_states_region";

    /** Native config key carrying {@code "<addr>:<len>"} of the retained {@code MBF1} v1 block-state registry region. */
    public static final String CFG_BLOCK_FACTS_REGION = "marrow.block_facts_region";

    /** Native config key carrying {@code "<addr>:<len>"} of the retained client-only {@code MBA1} v1 block-appearance region. */
    public static final String CFG_BLOCK_APPEARANCE_REGION = "marrow.block_appearance_region";

    /** Native config key carrying {@code "<addr>:<len>"} of the retained client-only {@code MBT1} v1 biome-tint region. */
    public static final String CFG_BIOME_TINTS_REGION = "marrow.biome_tints_region";

    /** Native config key carrying {@code "<addr>:<len>"} of the retained {@code MTL1} v1 item tool-rule region. */
    public static final String CFG_TOOL_TABLE_REGION = "marrow.tool_table_region";

    /** Native config key carrying {@code "<addr>:<len>"} of the retained {@code MRB1} v1 client recipe book region. */
    public static final String CFG_CLIENT_RECIPES_REGION = "marrow.client_recipes_region";

    /** Native config key carrying {@code "<addr>:<len>"} of the reusable client command mailbox region. */
    public static final String CFG_CLIENT_COMMAND_REGION = "marrow.client_command_region";

    /** Exact byte size of the client command mailbox: 4-byte LE UTF-8 length + {@link HostAbi#STATUS_MAX_BYTES}. */
    public static final int CLIENT_COMMAND_MAILBOX_BYTES = 4 + (int) HostAbi.STATUS_MAX_BYTES;

    /** Native config key carrying {@code "<addr>:<len>"} of the retained static {@code MRG1} v1 registry ID region. */
    public static final String CFG_REGISTRY_IDS_STATIC_REGION = "marrow.registry_ids_static_region";

    /** Native config key carrying {@code "<addr>:<len>"} of the retained dynamic {@code MRG1} v1 registry ID region. */
    public static final String CFG_REGISTRY_IDS_DYNAMIC_REGION = "marrow.registry_ids_dynamic_region";

    /** Native config key carrying lowercase hex of the host-exported vanilla {@code VCAT} v1 registry catalog. */
    public static final String CFG_VANILLA_CATALOG_VCAT_HEX = "ui.vanilla_catalog_vcat_hex";

    /** Native config key carrying lowercase hex of host-exported vanilla {@code MRC2} recipes. */
    public static final String CFG_VANILLA_RECIPES_MRC2_HEX = "ui.vanilla_recipes_mrc2_hex";

    /** {@code VCAT} v1 entry kind for registered items. */
    public static final byte VCAT_KIND_ITEM = 0;
    /** {@code VCAT} v1 entry kind for registered source fluids. */
    public static final byte VCAT_KIND_FLUID = 1;
    private static final int VCAT_V1_MAGIC = 0x54414356;
    private static final int VCAT_V1_HEADER_BYTES = 16;
    private static final int VCAT_V1_ENTRY_BYTES = 20;

    /** Immutable host-extracted item or fluid entry for {@code VCAT} v1 encoding. */
    public record VcatEntry(byte kind, int maxStack, int maxDamage, String id, String displayName, String tabId) {}

    /** Native config key carrying lowercase hex of host-exported vanilla {@code MTAG} item tags. */
    public static final String CFG_VANILLA_TAGS_MTAG_HEX = "ui.vanilla_tags_mtag_hex";

    private static final String FONT_ASCII_REL_PATH = "textures/font/ascii.png";
    private static final String FONT_ASCII_FULL_PATH = "assets/minecraft/" + FONT_ASCII_REL_PATH;
    private static final String FONT_NONLATIN_REL_PATH = "textures/font/nonlatin_european.png";
    private static final String FONT_DEFAULT_JSON_REL_PATH = "font/default.json";
    private static final String FONT_INCLUDE_DEFAULT_JSON_REL_PATH = "font/include/default.json";
    private static final String MOJANG_MINECRAFT = "net/minecraft/client/Minecraft";
    private static final String MOJANG_LEVEL_RENDERER = "net/minecraft/client/renderer/LevelRenderer";
    private static final String MOJANG_RENDER_GLOBAL = "net/minecraft/client/renderer/RenderGlobal";
    private static final String MOJANG_IDENTIFIER = "net/minecraft/resources/Identifier";
    private static final String MOJANG_RESOURCE_LOCATION = "net/minecraft/resources/ResourceLocation";
    private static final String MOJANG_RESOURCE_MANAGER = "net/minecraft/server/packs/resources/ResourceManager";
    private static final String MOJANG_RESOURCE_PROVIDER = "net/minecraft/server/packs/resources/ResourceProvider";
    private static final String MOJANG_RESOURCE = "net/minecraft/server/packs/resources/Resource";
    private static final String MOJANG_LEGACY_RESOURCE_LOCATION = "net/minecraft/util/ResourceLocation";
    private static final String MOJANG_IRESOURCE_MANAGER = "net/minecraft/client/resources/IResourceManager";
    private static final String MOJANG_IRESOURCE = "net/minecraft/client/resources/IResource";
    private static final char[] HEX_LOWER = "0123456789abcdef".toCharArray();

    /** Maximum number of {@code .clot} sections in the fixed 256-byte directory. */
    public static final int CLOT_MAX_SECTIONS = 16;

    /** Minimum canonical {@code .clot} section count. */
    public static final int CLOT_MIN_SECTIONS = 10;

    /** {@code .clot} header byte size ({@code 0x000..0x03F}). */
    public static final int CLOT_HEADER_BYTES = 64;

    /** {@code .clot} combined header + directory byte size ({@code 0x000..0x13F}). */
    public static final int CLOT_HEADER_AND_DIR_BYTES = 320;

    /** Additive {@code HostFrame} offset ({@code 0x1FC..0x1FF}) publishing active {@code HostAbi.CAP_*} bits. */
    static final long HF_ACTIVE_CAPS_MASK = 0x1FCL;

    /** Bit 30 tag on {@code CMD_SET_BLOCK}/{@code CMD_BLOCK_BATCH} state IDs targeting a 0-based {@code MCNT} block def index. */
    public static final int MOD_BLOCK_STATE_BIT = 0x40000000;

    /** Low 30-bit mask extracting the 0-based {@code MCNT} block definition index when {@link #MOD_BLOCK_STATE_BIT} is set. */
    public static final int MOD_BLOCK_STATE_MASK = 0x3FFFFFFF;

    /** Fixed header byte length of {@link HostAbi#CMD_STORAGE_TRANSFER} payloads (40 bytes). */
    public static final int CMD_STORAGE_TRANSFER_HEADER_BYTES = 40;

    /** {@link HostAbi#CMD_STORAGE_TRANSFER} mode flag requesting dry-run simulation with zero mutations. */
    public static final int STORAGE_FLAG_SIMULATE = 1 << 0;

    /** {@link HostAbi#CMD_STORAGE_TRANSFER} mode flag requiring strict {@code (itemId, metaId)} matching. */
    public static final int STORAGE_FLAG_EXACT_META = 1 << 1;

    /**
     * Resolves a wire {@code stateId} (from {@code CMD_SET_BLOCK} or {@code CMD_BLOCK_BATCH})
     * without ever silently falling back to air on an unknown or out-of-range ID.
     *
     * <p>Negative values (bit 31 set) are always rejected, even when {@link #MOD_BLOCK_STATE_BIT}
     * is also set. When {@link #MOD_BLOCK_STATE_BIT} is set, {@code stateId & MOD_BLOCK_STATE_MASK}
     * is looked up via {@code modBlockLookup}. Otherwise {@code stateId} must satisfy
     * {@code 0 <= stateId < vanillaStateCount} and {@code vanillaStateLookup} must return a
     * non-null state. On failure, records an {@code ERROR} diagnostic on {@code diag} (when
     * non-null) and returns {@code null} so callers never overwrite blocks with air.
     */
    public static <S> S resolveBlockState(
        int stateId,
        java.util.function.IntFunction<S> modBlockLookup,
        int vanillaStateCount,
        java.util.function.IntFunction<S> vanillaStateLookup,
        HostDiagRing diag,
        String context
    ) {
        String ctx = (context == null || context.isEmpty()) ? "block state" : context;
        if (stateId < 0) {
            if (diag != null) {
                diag.error(
                    "CMD_BLOCK_STATE_UNKNOWN",
                    ctx + " rejected negative stateId=0x" + Integer.toHexString(stateId) + " (refusing to place air)"
                );
            }
            return null;
        }
        if ((stateId & MOD_BLOCK_STATE_BIT) != 0) {
            int defIdx = stateId & MOD_BLOCK_STATE_MASK;
            S state = modBlockLookup != null ? modBlockLookup.apply(defIdx) : null;
            if (state == null && diag != null) {
                diag.error(
                    "CMD_BLOCK_STATE_UNKNOWN",
                    ctx + " rejected unregistered mod block defIdx=" + defIdx
                        + " (stateId=0x" + Integer.toHexString(stateId) + "; refusing to place air)"
                );
            }
            return state;
        }
        if (stateId >= vanillaStateCount) {
            if (diag != null) {
                diag.error(
                    "CMD_BLOCK_STATE_UNKNOWN",
                    ctx + " rejected out-of-range stateId=" + stateId
                        + " (registrySize=" + vanillaStateCount + "; refusing to place air)"
                );
            }
            return null;
        }
        S state = vanillaStateLookup != null ? vanillaStateLookup.apply(stateId) : null;
        if (state == null && diag != null) {
            diag.error(
                "CMD_BLOCK_STATE_UNKNOWN",
                ctx + " rejected unmapped stateId=" + stateId + " (refusing to place air)"
            );
        }
        return state;
    }

    /**
     * Folds a 64-bit {@code XXH64("ns:path", 0)} item hash into a non-zero 28-bit
     * {@code resource.ResourceKey} identifier.
     */
    public static int foldResourceId28(long idHash) {
        int raw = (int) ((idHash ^ (idHash >>> 28)) & 0x0FFF_FFFFL);
        return raw == 0 ? 1 : raw;
    }

    /** {@code .clot} section index for tagged binary registry subtables. */
    public static final int SECT_BIN_TABLES = 5;

    /** {@code .clot} section index for SoA class-patch table. */
    public static final int SECT_CLASS_PATCHES = 6;

    /** {@code .clot} section index for immutable 64-byte-padded data arena. */
    public static final int SECT_DATA_ARENA = 9;

    /** {@code .clot} section index for declarative content definitions ({@code MCNT}/{@code MTAG}). */
    public static final int SECT_CONTENT_DEFS = 10;

    /** {@code .clot} section index for compiled recipe graphs ({@code MRCP} v2 / {@code MRC2}). */
    public static final int SECT_RECIPE_GRAPH = 11;

    /** Little-endian FourCC for embedded {@code MVMAP} v1 symbol table ({@code "MMAP"}). */
    public static final int FOURCC_MMAP = 0x50414D4D;

    /** Canonical class-patch key storing the compiled {@code MCPT1} patch table. */
    public static final String MCPT1_PATCH_ENTRY_NAME = "marrow/mcpt1";

    /** Optional {@code marrow_query} kind probing the 8-byte native ABI schema hash. */
    public static final long QUERY_ABI_SCHEMA_HASH = 13L;

    /** Compiled ABI schema hash fingerprint verified against {@link HostAbi#ABI_SCHEMA_HASH}. */
    public static final long COMPILED_ABI_SCHEMA_HASH = 0x743CD49B553E7CC0L;

    /** Fixed 24-byte payload header length for {@link HostAbi#CMD_PORT_MIRROR_SYNC}. */
    public static final int CMD_PORT_MIRROR_HEADER_BYTES = 24;

    /** Fixed 16-byte payload header length for {@link HostAbi#CMD_COMPONENT_INTERN}. */
    public static final int CMD_COMPONENT_INTERN_HEADER_BYTES = 16;

    /** Fixed 16-byte payload length for {@link HostAbi#CMD_OPEN_SCREEN}: player:u16, screen:u16, dim:i32, pos64:u64. */
    public static final int CMD_OPEN_SCREEN_BYTES = 16;

    /** Fixed 16-byte payload length for {@link HostAbi#CMD_EFFECT_SYNC}. */
    public static final int CMD_EFFECT_SYNC_BYTES = 16;

    /** Flag bit on {@link HostAbi#CMD_OPEN_SCREEN} selecting open ({@code 1}) vs close ({@code 0}). */
    public static final int OPEN_SCREEN_FLAG_OPEN = 1 << 0;
    /** Flag bit on a closing {@link HostAbi#CMD_OPEN_SCREEN}: also close the vanilla container screen. */
    public static final int OPEN_SCREEN_FLAG_CLOSE_CONTAINER = 1 << 1;
    /** Flag bit on a {@link HostAbi#CMD_OPEN_SCREEN} without the open bit: press the death screen respawn button. */
    public static final int OPEN_SCREEN_FLAG_RESPAWN = 1 << 2;
    /** Flag bit on a {@link HostAbi#CMD_OPEN_SCREEN} without the open bit: press the sleeping screen Leave Bed button. */
    public static final int OPEN_SCREEN_FLAG_LEAVE_BED = 1 << 3;
    /** Flag bit on a {@link HostAbi#CMD_OPEN_SCREEN} without the open bit: queued vanilla sign/book editor text action. */
    public static final int OPEN_SCREEN_FLAG_TEXT = 1 << 4;

    /** Returns the screen button flags a {@link HostAbi#CMD_OPEN_SCREEN} asks to press, or {@code 0}. */
    public static int pressedScreenButtons(int flags) {
        if ((flags & (OPEN_SCREEN_FLAG_OPEN | OPEN_SCREEN_FLAG_TEXT)) != 0) {
            return 0;
        }
        return flags & (OPEN_SCREEN_FLAG_RESPAWN | OPEN_SCREEN_FLAG_LEAVE_BED);
    }

    /** Returns {@code true} when a {@link HostAbi#CMD_OPEN_SCREEN} carries a sign/book editor text action. */
    public static boolean isScreenTextCommand(int flags) {
        int mask = OPEN_SCREEN_FLAG_OPEN | OPEN_SCREEN_FLAG_CLOSE_CONTAINER
            | OPEN_SCREEN_FLAG_RESPAWN | OPEN_SCREEN_FLAG_LEAVE_BED | OPEN_SCREEN_FLAG_TEXT;
        return (flags & mask) == OPEN_SCREEN_FLAG_TEXT;
    }

    /** Returns {@link HostAbi#HF_MC_SCREEN_OPEN} bit 3 (active respawn button) and bit 4 (active Leave Bed button). */
    public static int screenButtonBits(boolean respawn, boolean leaveBed) {
        return (respawn ? (1 << 3) : 0) | (leaveBed ? (1 << 4) : 0);
    }

    /** Whether a {@link HostAbi#CMD_OPEN_SCREEN} with these flags asks to close the vanilla container screen. */
    public static boolean closesContainerScreen(int flags) {
        int mask = OPEN_SCREEN_FLAG_OPEN | OPEN_SCREEN_FLAG_CLOSE_CONTAINER
            | OPEN_SCREEN_FLAG_RESPAWN | OPEN_SCREEN_FLAG_LEAVE_BED | OPEN_SCREEN_FLAG_TEXT;
        return (flags & mask) == OPEN_SCREEN_FLAG_CLOSE_CONTAINER;
    }

    /** The {@link HostAbi#HF_MC_SCREEN_OPEN} word: bit 0 any screen, bit 1 vanilla container, bit 2 Marrow screen. */
    public static int screenOpenWord(boolean vanillaScreen, boolean vanillaContainer, boolean marrowScreen) {
        return (vanillaScreen || marrowScreen ? 1 : 0) | (vanillaContainer ? 2 : 0) | (marrowScreen ? 4 : 0);
    }

    /** Flag bit on {@link HostAbi#CMD_PORT_MIRROR_SYNC} requesting removal when {@code slot_count == 0}. */
    public static final int PORT_SYNC_FLAG_REMOVE = 1 << 0;

    /** Elapsed HUD silence threshold (500 ms) before {@link #onClientTick} falls back to {@code pollControl} when minimized. */
    public static final long HUD_POLL_FALLBACK_NANOS = 500_000_000L;

    /** Extended HUD silence threshold (5 s) before {@link #onClientTick} falls back to {@code pollControl} on a visible framebuffer. */
    public static final long HUD_POLL_ACTIVE_FALLBACK_NANOS = 5_000_000_000L;
    private static final long MAX_QUERY_BYTES = 64L * 1024L * 1024L;
    private static final long MAX_BLOCK_ENTITY_LUT_BYTES = 16L * 1024L * 1024L;
    private static final int MAX_DRAIN_PER_CALL = 1024;
    private static final int SCRATCH_CMD_BYTES = 65536;
    private static final int NATIVE_DIAG_HEADER_BYTES = 8;
    private static final byte[] CLOT_MAGIC = { 'C', 'L', 'O', 'T', 'I', 'M', 'G', '1' };
    private static final int CLOT_PATCH_STRIDE = 28;
    private static final int CLOT_FORMAT_VERSION = 1;
    private static final int CLOT_MAX_BIN_ENTRIES = 1024;

    /** Resolves the full 32-bit interned {@code meta_id} for a host item stack ({@code 0} when null or empty). */
    @FunctionalInterface
    public interface HeldStackMetaResolver {
        /** Returns the interned {@code meta_id} for {@code stack}, or {@code 0} when null or without metadata. */
        int resolveStackMetaId(Object stack);
    }

    /** Observer receiving validated inventory mutations and host-executed server commands. */
    public interface ServerCommandListener {
        /** Called when an inventory command on {@code serverCmd} passes player/meta_id validation. */
        default void onValidatedInventoryCommand(PlayerInvSync.ValidatedCommand command) {}

        /**
         * Validates and applies an inventory command on the host side before {@link HostCoreRuntime}
         * commits {@link HostAbi#CMD_SET_PLAYER_SLOT} or {@link HostAbi#CMD_SET_CARRIED} to the
         * {@link PlayerInvSync} mirror.
         *
         * <p>Return {@code true} only when the host explicitly accepted and applied the mutation
         * without syncing the mirror itself so {@link HostCoreRuntime} commits it afterward. Return
         * {@code false} when the host rejected the mutation (unknown item, missing player, out of
         * bounds slot, or deferred/self-synced adapter execution) so the mirror is never
         * transiently overwritten before validation.
         */
        default boolean onApplyInventoryCommand(PlayerInvSync.ValidatedCommand command) {
            onValidatedInventoryCommand(command);
            return false;
        }

        /**
         * Called when {@link HostAbi#CMD_SET_PLAYER_SLOT}, {@link HostAbi#CMD_SET_CARRIED}, or
         * {@link HostAbi#CMD_DROP_ITEM} fails validation or is rejected by
         * {@link #onApplyInventoryCommand(PlayerInvSync.ValidatedCommand)}, so the host adapter can
         * force-republish the player's authoritative inventory mirror and snap any optimistic
         * runtime mirror back to real game state.
         */
        default void onInventoryCommandRejected(int opcode, long playerEntityId) {}

        /**
         * Called for other server-domain commands not handled internally by {@link HostCoreRuntime}.
         * Return {@code true} if handled.
         */
        default boolean onServerCommand(int opcode, int flags, byte[] payload, int offset, int length) {
            return false;
        }
    }

    /** Observer receiving host-executed client-domain commands. */
    public interface ClientCommandListener {
        /**
         * Called when a validated {@link HostAbi#CMD_OPEN_SCREEN} command arrives on {@code clientCmd}.
         *
         * @param player   unsigned 16-bit player index from payload bytes {@code 0..1}.
         * @param screenId unsigned 16-bit screen identifier from payload bytes {@code 2..3}.
         * @param dim      signed 32-bit dimension identifier from payload bytes {@code 4..7}.
         * @param pos64    64-bit packed block position from payload bytes {@code 8..15}.
         * @param open     {@code true} when opening ({@code (flags & 1) != 0}), {@code false} when closing.
         */
        default void onOpenScreen(int player, int screenId, int dim, long pos64, boolean open) {}

        /**
         * Called for client-domain commands not handled internally by {@link HostCoreRuntime}.
         * Return {@code true} if handled.
         */
        boolean onClientCommand(int opcode, int flags, byte[] payload, int offset, int length);
    }

    /** Immutable host-extracted vanilla recipe descriptor for compact {@code MRC2} encoding. */
    public static final class ExportedRecipe {
        public final long recipeIdHash;
        public final long typeHash;
        public final int kind;
        public final int width;
        public final int height;
        public final int durationTicks;
        public final float experience;
        public final long[][] slotAtomHashes;
        public final int[] patternCells;
        public final long outputItemHash;
        public final int outputCount;

        public ExportedRecipe(
            long recipeIdHash,
            long typeHash,
            int kind,
            int width,
            int height,
            int durationTicks,
            float experience,
            long[][] slotAtomHashes,
            int[] patternCells,
            long outputItemHash,
            int outputCount
        ) {
            this.recipeIdHash = recipeIdHash;
            this.typeHash = typeHash;
            this.kind = kind;
            this.width = width;
            this.height = height;
            this.durationTicks = durationTicks;
            this.experience = experience;
            this.slotAtomHashes = slotAtomHashes;
            this.patternCells = patternCells;
            this.outputItemHash = outputItemHash;
            this.outputCount = outputCount;
        }
    }

    /** Host-side transport delivering server-to-client custom payloads to connected players. */
    public interface NetS2cSender {
        /**
         * Sends a custom payload to {@code playerEntityId}, or broadcasts to all connected players
         * when {@code playerEntityId == 0L}.
         */
        boolean sendS2c(long playerEntityId, String channel, byte[] payload, int off, int len);

        /**
         * Sends a custom payload only to players currently tracking chunk {@code (cx, cz)} in
         * dimension {@code dim}.
         */
        default boolean sendS2cTracking(int dim, int cx, int cz, String channel, byte[] payload, int off, int len) {
            return false;
        }

        /**
         * Returns {@code true} when the server is an unpublished integrated server sharing this
         * JVM's {@code PacketArena} with its sole local client, so outbound S2C records remain in
         * {@code PacketArena} without network round-tripping or double delivery.
         */
        default boolean isLocalOnly() {
            return false;
        }

        /**
         * Returns {@code true} when a local client in this JVM also consumes {@code PACKET_S2C_OFF}
         * directly (for example an integrated server opened to LAN). Outbound forwarding then scans
         * without advancing {@code RING_READ_OFF} so the SPSC consumer stays single-threaded and
         * the local owner is not double-delivered.
         */
        default boolean sharesLocalPacketArena() {
            return false;
        }

        /**
         * Returns {@code true} when the local singleplayer owner sharing this JVM's
         * {@code PacketArena} currently tracks chunk {@code (cx, cz)} in dimension {@code dim}.
         * Used when forwarding {@code Net.send_tracking} on a LAN host so untracked records are
         * marked {@link #NET_TARGET_SKIP_LOCAL} before {@link HostAbi#RING_LIMIT_OFF} advances.
         */
        default boolean isLocalOwnerTracking(int dim, int cx, int cz) {
            return true;
        }
    }

    /** Host-side transport delivering client-to-server custom payloads to the connected server. */
    public interface NetC2sSender {
        /** Sends a custom payload from the local client to the connected server. */
        boolean sendC2s(String channel, byte[] payload, int off, int len);

        /**
         * Returns {@code true} when the client is connected to an integrated server in the same JVM
         * sharing {@code PacketArena}, so outbound C2S records stay in {@code PacketArena} without
         * network round-tripping or double delivery.
         */
        default boolean isLocalOnly() {
            return false;
        }
    }

    private final NativeBackend backend;
    private final Path gameDir;
    private final int mcVersion;
    private final boolean headless;
    private final boolean agentEnabled;
    private final boolean dedicatedServer;
    private final long startNs;
    private final long eventRingCap;
    private final long cmdRingCap;
    private final long diagRingCap;
    private volatile OffHeapRegion hostFrame;
    private final Object ringRebindLock = new Object();
    private volatile DualSpscRing.DualDomainRings rings;
    private static final int MAX_LOCAL_S2C_QUEUE = 1024;
    private static final class LocalS2cPacket {
        final long chanHash;
        final int targetOrPlayerId;
        final byte[] body;
        LocalS2cPacket(long chanHash, int targetOrPlayerId, byte[] body) {
            this.chanHash = chanHash;
            this.targetOrPlayerId = targetOrPlayerId;
            this.body = body;
        }
    }
    private final Object packetArenaLock = new Object();
    private volatile OffHeapRegion packetArena;
    private final ArrayDeque<LocalS2cPacket> localS2cQueue = new ArrayDeque<LocalS2cPacket>();
    private volatile boolean pendingS2cNotify;
    private volatile long lastNotifiedS2cWriteOff = -1L;
    private long s2cForwardedWriteOff;
    static final int MAX_C2S_DRAIN_PASSES = 4;
    private final AtomicBoolean c2sDrainScheduled = new AtomicBoolean();
    private final AtomicLong c2sDrainEpoch = new AtomicLong();
    private boolean drainingNetC2s;
    private volatile long warnedUnhandledServerOpcodes;
    private volatile long warnedUnhandledClientOpcodes;
    private final Object queryLock = new Object();
    private volatile OffHeapRegion queryBuf;
    private volatile boolean offHeapAddressesReady;
    private volatile boolean offHeapRebindFailed;
    private final HostDiagRing diagRing;

    private final WorldEventGate worldEventGate;
    private final ComponentInternBridge componentBridge;
    private final AtomicLong componentBridgeEpoch = new AtomicLong();
    private final Object componentDeltaPublishLock = new Object();
    private final Object componentDeltaLock = new Object();
    private volatile DualSpscRing componentDeltaRing;
    private volatile boolean componentDeltaPublishPending;
    private long componentDeltaPublishedAddr;
    private long componentDeltaPublishedLen;
    private final Object portMirrorPublishLock = new Object();
    private final Object portMirrorLock = new Object();
    private volatile DualSpscRing portMirrorRing;
    private volatile boolean portMirrorPublishPending;
    private long portMirrorPublishedAddr;
    private long portMirrorPublishedLen;
    private final Object entityMirrorPublishLock = new Object();
    private final Object entityMirrorLock = new Object();
    private volatile DualSpscRing entityMirrorRing;
    private volatile boolean entityMirrorPublishPending;
    private long entityMirrorPublishedAddr;
    private long entityMirrorPublishedLen;
    private boolean entityMirrorFullWarned;
    private final Object playerInvLock = new Object();
    private volatile OffHeapRegion playerInvRegion;
    private int playerInvGen;
    private boolean hasLastPlayerInv;
    private final byte[] lastPlayerInvSnapshot = new byte[PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES];
    private final SidebandRing menuMirror =
        new SidebandRing(CFG_MENU_MIRROR_RING, "MENU_MIRROR", MENU_MIRROR_RING_CAPACITY);
    private final SidebandRing menuAction =
        new SidebandRing(CFG_MENU_ACTION_RING, "MENU_ACTION", MENU_ACTION_RING_CAPACITY);
    private final SidebandRing playerItemDetails =
        new SidebandRing(CFG_PLAYER_ITEM_DETAILS_RING, "PLAYER_ITEM_DETAILS", PLAYER_ITEM_DETAILS_RING_CAPACITY);
    private final SidebandRing menuItemDetails =
        new SidebandRing(CFG_MENU_ITEM_DETAILS_RING, "MENU_ITEM_DETAILS", MENU_ITEM_DETAILS_RING_CAPACITY);
    private final SidebandRing redstoneMirror =
        new SidebandRing(CFG_REDSTONE_MIRROR_RING, "REDSTONE_MIRROR", REDSTONE_MIRROR_RING_CAPACITY);
    private final SidebandRing redstoneAction =
        new SidebandRing(CFG_REDSTONE_ACTION_RING, "REDSTONE_ACTION", REDSTONE_ACTION_RING_CAPACITY);
    private final SidebandRing audioMirror =
        new SidebandRing(CFG_AUDIO_MIRROR_RING, "AUDIO_MIRROR", AUDIO_MIRROR_RING_CAPACITY);
    private final SidebandRing audioCmd =
        new SidebandRing(CFG_AUDIO_CMD_RING, "AUDIO_CMD", AUDIO_CMD_RING_CAPACITY);
    private final SidebandRing hudMirror =
        new SidebandRing(CFG_HUD_MIRROR_RING, "HUD_MIRROR", HUD_MIRROR_RING_CAPACITY);
    private final SidebandRing blockChangeMirror =
        new SidebandRing(CFG_BLOCK_CHANGE_RING, "BLOCK_CHANGE", BLOCK_CHANGE_RING_CAPACITY);
    private final SidebandRing worldMetaMirror =
        new SidebandRing(CFG_WORLD_META_RING, "WORLD_META", WORLD_META_RING_CAPACITY);
    private final SidebandRing lodCmd =
        new SidebandRing(CFG_LOD_CMD_RING, "LOD_CMD", LOD_CMD_RING_CAPACITY);
    private final SidebandRing gpuMetaMirror =
        new SidebandRing(CFG_GPU_META_RING, "GPU_META", GPU_META_RING_CAPACITY);
    private final SidebandRing bulkNetTx =
        new SidebandRing(CFG_BULK_NET_TX_RING, "BULK_NET_TX", BULK_NET_RING_CAPACITY);
    private final SidebandRing bulkNetRx =
        new SidebandRing(CFG_BULK_NET_RX_RING, "BULK_NET_RX", BULK_NET_RING_CAPACITY);
    private final AtomicLong bulkNetResetEpoch = new AtomicLong();
    private volatile BulkNetScheduler.Policy bulkNetPolicy =
        BulkNetScheduler.Policy.fromProperties(System.getProperties(), null);
    private final Object worldMetaLock = new Object();
    private volatile long worldMetaClearSeq;
    private final byte[] blockAcksScratch = new byte[WorldMetaCodec.BLOCK_ACKS_SET_BYTES];
    private final Object hudMsgSeqLock = new Object();
    private long hudMsgSeq;
    private byte[] hudMsgScratch;
    private final Object blockChangeSeqLock = new Object();
    private long blockChangeSeq;
    private final byte[] blockChangeScratch = new byte[HudBridgeCodec.MBC1_CHANGE_BYTES];
    private final ConcurrentHashMap<RedstonePos, Integer> emittedRedstone =
        new ConcurrentHashMap<RedstonePos, Integer>();
    private volatile long publishedHostSvcCapsMask = -1L;
    private final Object blockStatesRegionLock = new Object();
    private OffHeapRegion blockStatesRegion;
    private long blockStatesPublishedAddr;
    private int blockStatesPublishedLen;
    private boolean blockStatesPublished;
    private final RetainedRegion blockFactsRegion = new RetainedRegion(CFG_BLOCK_FACTS_REGION, "BLOCK_FACTS");
    private final RetainedRegion blockAppearanceRegion = new RetainedRegion(CFG_BLOCK_APPEARANCE_REGION, "BLOCK_APPEARANCE");
    private final RetainedRegion biomeTintsRegion = new RetainedRegion(CFG_BIOME_TINTS_REGION, "BIOME_TINTS");
    private final RetainedRegion toolTableRegion = new RetainedRegion(CFG_TOOL_TABLE_REGION, "TOOL_TABLE");
    private final RetainedRegion clientRecipesRegion = new RetainedRegion(CFG_CLIENT_RECIPES_REGION, "CLIENT_RECIPES");
    private final RetainedRegion clientCommandRegion = new RetainedRegion(CFG_CLIENT_COMMAND_REGION, "CLIENT_COMMAND");
    private final ThreadLocal<int[]> clientCommandGuard = ThreadLocal.withInitial(() -> new int[1]);
    private final RetainedRegion registryIdsStaticRegion = new RetainedRegion(CFG_REGISTRY_IDS_STATIC_REGION, "REGISTRY_IDS_STATIC");
    private final RetainedRegion registryIdsDynamicRegion = new RetainedRegion(CFG_REGISTRY_IDS_DYNAMIC_REGION, "REGISTRY_IDS_DYNAMIC");
    private final RetainedRegion renderedSectionsRegion = new RetainedRegion(CFG_RENDERED_SECTIONS_REGION, "RENDERED_SECTIONS");
    private final ComponentInternBridge.DeltaSink componentDeltaSink =
        new ComponentInternBridge.DeltaSink() {
            @Override
            public boolean onDelta(long channelHash, int metaId, byte[] frame, int offset, int length) {
                return enqueueComponentDelta(metaId, frame, offset, length);
            }
        };
    private final PlayerInvSync playerInvSync;
    private final PortMirrorContainer.Store portStore;
    private final InputDpiNormalizer inputNormalizer;
    private final RenderFrameSync renderFrameSync;
    private volatile int gbufferShadowFbo;
    private volatile int gbufferMainColorTex;
    private volatile int gbufferMainDepthTex;
    private volatile int gbufferDepthTex1;
    private long lastNativeShaderSyncFrame = Long.MIN_VALUE;
    private final byte[] shaderStageFbosBytesScratch = new byte[HostAbi.SHADER_STAGE_FBOS_BYTES];
    private final int[] shaderStageFbosScratch = new int[HostAbi.SHADER_STAGE_FBOS_COUNT];
    private final int[] lastShaderStageFbos = new int[HostAbi.SHADER_STAGE_FBOS_COUNT];
    private boolean hasShaderStageFbos;
    static final long QUERY_SHADER_SHADOW_CFG = 18L;
    static final int SHADER_SHADOW_CFG_BYTES = 12;
    /** Additive {@code marrow_query} opcode returning requested agent block-probe positions. */
    public static final long QUERY_AGENT_PROBE_BLOCKS = 19L;
    /** Additive {@code marrow_query} opcode returning the frame's {@code Gpu.light_draw} lights ({@code runtime.QUERY_LIGHTS}). */
    public static final long QUERY_LIGHTS = 20L;
    /** Additive {@code marrow_query} opcode claiming the next queued {@code POST /assets/reload} request. */
    public static final long QUERY_AGENT_ASSET_RELOAD = 21L;
    /** Additive {@code marrow_query} opcode returning the 16-byte LE {@code cdylib} TLS/FLS budget tuple. */
    public static final long QUERY_CDYLIB_BUDGET = 22L;
    /** Additive {@code marrow_query} opcode returning live pack-swap status as UTF-8 JSON. */
    public static final long QUERY_PACK_SWAP_STATUS_JSON = 23L;
    /** Additive {@code marrow_query} opcode returning raw {@code SECT_CONTENT_DEFS} for one {@code clot_slot}. */
    public static final long QUERY_CLOT_SLOT_MCNT = 24L;
    /** Additive {@code marrow_query} opcode returning live X-Ray telemetry summary as UTF-8 JSON. */
    public static final long QUERY_XRAY_JSON = 25L;
    /** Additive {@code marrow_query} opcode returning the cached raw {@code MXR1} snapshot (max 32,800 B). */
    public static final long QUERY_XRAY_SNAP = 26L;
    /** Additive {@code marrow_query} opcode returning timeline/catch-up state as UTF-8 JSON. */
    public static final long QUERY_TIMELINE_JSON = 27L;
    /** Additive {@code marrow_query} opcode claiming the next queued timeline UI action as UTF-8 JSON. */
    public static final long QUERY_TIMELINE_ACTION = 28L;
    /** Additive {@code marrow_query} opcode claiming the next parked {@code /pack/*} request as UTF-8 JSON. */
    public static final long QUERY_AGENT_PACK_LOAD = 29L;
    /** Additive {@code marrow_query} opcode claiming the next queued local client system-chat notice. */
    public static final long QUERY_CLIENT_NOTICE = 30L;
    /** Additive {@code marrow_query} opcode returning live {@code PortBus} endpoints as UTF-8 JSON. */
    public static final long QUERY_PORT_BUS_JSON = 31L;

    /** Host-only control-key prefix dispatched via {@code marrow_set_config}. */
    public static final String CTL_PREFIX = "marrow.ctl.";
    /** Immutable startup dev-mode control key ({@code "dev=0|1;auto_confirm=0|1"}). */
    public static final String CTL_DEV_FLAGS = "marrow.ctl.dev_flags";
    /** Live session-kind control key ({@code "local_sp=0|1;remote=0|1"}). */
    public static final String CTL_SESSION_STATE = "marrow.ctl.session_state";
    /** Maximum byte length accepted for one {@code marrow.ctl.*} payload (1 MiB, mirrors {@code MAX_ABI_STR_BYTES}). */
    public static final int MAX_CONTROL_BYTES = 1024 * 1024;
    /** System property pointing at an explicit absolute {@code marrow} CLI binary path. */
    public static final String PROP_CLI = "marrow.cli";
    /** Startup-only system property enabling local singleplayer developer mode. */
    public static final String PROP_DEV = "marrow.dev";
    /** Startup-only system property skipping the per-session workbench agent confirmation prompt. */
    public static final String PROP_DEV_AUTO_CONFIRM = "marrow.dev.auto_confirm";
    /** Native runtime return code when {@code mrt_try_enter()} detects re-entry (mirrors {@code RT_ERR_REENTRANT}). */
    private static final int RT_ERR_REENTRANT = -8;
    /** Config key used to report a completed {@code POST /assets/reload} outcome back to the agent. */
    public static final String CFG_AGENT_ASSET_RELOAD_RESULT = "agent.asset_reload_result";
    /** Maximum combined {@code updated} + {@code deleted} entries in one {@code POST /assets/reload} request. */
    public static final int MAX_AGENT_ASSET_RELOAD_ENTRIES = 512;
    /** Maximum byte length accepted for one {@link #QUERY_AGENT_ASSET_RELOAD} payload. */
    public static final int MAX_AGENT_ASSET_RELOAD_QUERY_BYTES = 1024 * 1024;
    /** Host-side timeout (25 s) before an unfinished client resource reload reports {@code reloaded: false}. */
    public static final long AGENT_ASSET_RELOAD_TIMEOUT_NANOS = 25_000_000_000L;
    /** Maximum single-line character length of {@link AssetReloadResult#reason()}. */
    public static final int MAX_ASSET_RELOAD_REASON_CHARS = 512;
    /** Maximum {@code logs/latest.log} delta bytes scanned per client resource reload (4 MiB). */
    private static final int MAX_ASSET_RELOAD_LOG_DELTA_BYTES = 4 * 1024 * 1024;
    /** Maximum serialized JSON byte budget for the {@code failed} array in {@link AssetReloadResult#toJson()}. */
    private static final int MAX_ASSET_RELOAD_FAILED_JSON_BYTES = 48_000;
    /** Maximum staged {@code reload:false} asset paths tracked across chunks for log matching. */
    private static final int MAX_PENDING_STAGED_ASSET_PATHS = 4096;
    /** Pack ID reported by {@code MarrowPackResources} in vanilla resource-reload logs. */
    private static final String VIRTUAL_PACK_LOG_ID = "marrow:virtual";

    /** Decoded {@code POST /assets/reload} request claimed from {@link #QUERY_AGENT_ASSET_RELOAD}. */
    public record AssetReloadRequest(long seq, boolean reload, List<String> updated, List<String> deleted) {}

    /** Outcome reported to the native agent via {@link #CFG_AGENT_ASSET_RELOAD_RESULT}. */
    public record AssetReloadResult(
        long seq,
        int status,
        boolean reloaded,
        boolean staged,
        boolean assetsReloaded,
        long ms,
        int applied,
        int deleted,
        String reason,
        List<String> failed
    ) {
        /** Normalizes {@code failed} (sorted, deduplicated), forces {@code reloaded=false} on failure, and sanitizes {@code reason}. */
        public AssetReloadResult {
            if (failed == null || failed.isEmpty()) {
                failed = List.of();
            } else {
                java.util.TreeSet<String> sorted = new java.util.TreeSet<String>();
                for (String p : failed) {
                    if (p != null && VirtualPackV2.isSafeDevAssetPath(p)) {
                        sorted.add(p);
                    }
                }
                failed = sorted.isEmpty() ? List.of() : List.copyOf(sorted);
            }
            if (!failed.isEmpty()) {
                reloaded = false;
            }
            reason = sanitizeAssetReloadReason(reason);
        }

        /** Convenience constructor for outcomes without per-file {@code failed} entries. */
        public AssetReloadResult(
            long seq,
            int status,
            boolean reloaded,
            boolean staged,
            long ms,
            int applied,
            int deleted,
            String reason
        ) {
            this(seq, status, reloaded, staged, reloaded, ms, applied, deleted, reason, List.of());
        }

        /** Encodes this outcome as a compact JSON object matching {@code agent.resolve_asset_reload_result}. */
        public String toJson() {
            StringBuilder sb = new StringBuilder(160);
            sb.append("{\"seq\":").append(seq)
                .append(",\"status\":").append(status)
                .append(",\"reloaded\":").append(reloaded)
                .append(",\"staged\":").append(staged);
            if (assetsReloaded || !failed.isEmpty()) {
                sb.append(",\"assets_reloaded\":").append(assetsReloaded);
            }
            sb.append(",\"ms\":").append(ms)
                .append(",\"applied\":").append(applied)
                .append(",\"deleted\":").append(deleted);
            if (!failed.isEmpty()) {
                sb.append(",\"failed\":[");
                int emitted = 0;
                int usedBytes = 0;
                for (String p : failed) {
                    if (emitted >= MAX_AGENT_ASSET_RELOAD_ENTRIES) {
                        break;
                    }
                    StringBuilder entry = new StringBuilder(p.length() + 4);
                    appendJsonString(entry, p);
                    int entryBytes = entry.toString().getBytes(StandardCharsets.UTF_8).length + (emitted > 0 ? 1 : 0);
                    if (emitted > 0 && usedBytes + entryBytes > MAX_ASSET_RELOAD_FAILED_JSON_BYTES) {
                        break;
                    }
                    if (emitted > 0) {
                        sb.append(',');
                    }
                    sb.append(entry);
                    usedBytes += entryBytes;
                    emitted++;
                }
                sb.append(']');
            }
            sb.append(",\"reason\":");
            appendJsonString(sb, reason);
            sb.append('}');
            return sb.toString();
        }
    }

    private record AssetReloadLogCursor(Path path, long startOffset) {}

    private static final class InFlightAssetReload {
        final long seq;
        final long startedNanos;
        final int applied;
        final int deleted;
        final int totalDeleted;
        final List<String> changedUpdated;
        final Map<String, List<String>> modelRefs;
        final java.util.TreeMap<String, String> preFailures;
        final List<AssetReloadLogCursor> logCursors;
        final java.util.concurrent.CompletableFuture<Void> future;

        InFlightAssetReload(
            long seq,
            long startedNanos,
            int applied,
            int deleted,
            int totalDeleted,
            List<String> changedUpdated,
            Map<String, List<String>> modelRefs,
            java.util.TreeMap<String, String> preFailures,
            List<AssetReloadLogCursor> logCursors,
            java.util.concurrent.CompletableFuture<Void> future
        ) {
            this.seq = seq;
            this.startedNanos = startedNanos;
            this.applied = applied;
            this.deleted = deleted;
            this.totalDeleted = totalDeleted;
            this.changedUpdated = changedUpdated;
            this.modelRefs = modelRefs;
            this.preFailures = preFailures;
            this.logCursors = logCursors;
            this.future = future;
        }
    }

    private static final class QueuedAssetReloadResult {
        final String json;
        int attempts;

        QueuedAssetReloadResult(String json) {
            this.json = json;
        }
    }

    private final Object assetReloadLock = new Object();
    private final ArrayDeque<QueuedAssetReloadResult> pendingAssetReloadResults =
        new ArrayDeque<QueuedAssetReloadResult>();
    private final java.util.LinkedHashSet<String> pendingStagedAssetPaths =
        new java.util.LinkedHashSet<String>();
    private final Map<String, List<String>> pendingStagedModelRefs =
        new HashMap<String, List<String>>();
    private int pendingStagedDeletedCount;
    private boolean pendingStagedHasChanges;
    private InFlightAssetReload inFlightAssetReload;
    private volatile java.util.function.Supplier<java.util.concurrent.CompletableFuture<Void>> clientResourceReloader;
    /** Maximum unique block positions accepted by {@code POST /probe} and decoded by the host. */
    public static final int MAX_AGENT_PROBE_BLOCKS = 256;
    /** Byte size of one packed little-endian {@link ProbeBlockPos} ({@code dim, x, y, z} as {@code i32}). */
    public static final int AGENT_PROBE_BLOCK_BYTES = 16;
    /** Maximum absolute horizontal block coordinate ({@code x} or {@code z}) accepted for probing. */
    public static final int PROBE_MAX_HORIZ = 30_000_000;
    /** Minimum block {@code y} coordinate accepted for probing. */
    public static final int PROBE_MIN_Y = -2048;
    /** Maximum block {@code y} coordinate accepted for probing. */
    public static final int PROBE_MAX_Y = 2047;
    /** Config key used to publish live sampled world-probe JSON into the agent's {@code GET /state}. */
    public static final String CFG_AGENT_WORLD_PROBE_JSON = "agent.world_probe_json";
    /** Config key used to publish live client telemetry JSON into the agent's {@code GET /state}. */
    public static final String CFG_AGENT_CLIENT_STATE_JSON = "agent.client_state_json";
    /** Config key used to publish live server telemetry JSON into the agent's {@code GET /state}. */
    public static final String CFG_AGENT_SERVER_STATE_JSON = "agent.server_state_json";
    /** Config key enabling host-driven synthetic input routing for {@code POST /act}. */
    public static final String CFG_AGENT_HOST_SYNTH_INPUT = "agent.host_synth_input";
    private volatile String lastPublishedWorldProbeJson;
    private volatile String lastPublishedClientStateJson;
    private volatile String lastPublishedServerStateJson;

    /** One requested {@code (dim, x, y, z)} block position sampled for the agent's {@code GET /state}. */
    public record ProbeBlockPos(int dim, int x, int y, int z) {}
    static final String CFG_SHADER_MSFU_REGION = "shader.msfu_region";
    static final int MSFU_REGION_HEADER_BYTES = 8;
    private OffHeapRegion shaderMsfuRegion;
    private boolean shaderMsfuRegionPublished;
    private long shaderMsfuRegionSeq;
    private final byte[] shaderPackMetaBytesScratch = new byte[HostAbi.SHADER_PACK_META_BYTES];
    private final byte[] shaderShadowCfgBytesScratch = new byte[SHADER_SHADOW_CFG_BYTES];
    private long lastShaderPackMetaApplyCount = Long.MIN_VALUE;
    private boolean hasShaderPackMeta;
    private volatile int packWaterEntityId;
    private volatile int packLavaEntityId;
    private volatile int blockMapEpoch;
    private volatile int packBlockRuleCount;
    private boolean blockEntityLutQueried;
    private int blockEntityLutQueriedEpoch;
    private volatile boolean hasBlockEntityLut;
    private volatile int blockEntityLutEpoch;
    private volatile short[] cachedBlockEntityLut;
    private byte[] blockEntityLutBytesScratch;
    private short[] blockEntityLutScratch;
    private volatile BlockEntityLutListener blockEntityLutListener;
    private volatile Thread shaderRenderThread;
    private volatile boolean pendingShaderDisable;
    private volatile boolean pendingShaderDisableResetGl;
    private volatile boolean pendingShaderDisableClearFrame;
    private volatile boolean worldGbufferDispatchedThisFrame;
    private volatile boolean worldDeferredDispatchedThisFrame;
    private volatile boolean explicitShaderFogRange;
    private volatile Runnable shaderDisableListener;
    private volatile ShadowPass121Hook shadowPass121Hook;
    private final VirtualPackV2 virtualPack;
    private static final long CHUNK_INGEST_DRAIN_HOOKS =
        HostAbi.HOOK_FRAME_BEGIN
        | HostAbi.HOOK_CLIENT_TICK
        | HostAbi.HOOK_SERVER_TICK
        | HostAbi.HOOK_WORLD_LOAD;
    /**
     * Serializes all {@code ChunkIngestRing} consumers (native draining hooks,
     * {@link #readChunkSection}, {@link #discardPendingChunkIngestRecords}, and shutdown cleanup).
     * Lock order: {@code eventContextLock} / {@code this} -> {@code chunkIngestConsumerLock} -> {@code chunkIngestLock}.
     */
    private final Object chunkIngestConsumerLock = new Object();
    private final Object chunkIngestLock = new Object();
    private volatile OffHeapRegion chunkIngestRing;
    private volatile boolean pendingWorldLoadChunkIngest;
    private final Set<String> registeredNetChannels =
        Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private static final class DestroyDropGuard {
        static final int MAX_DEPTH = 8;
        final Object[] levels = new Object[MAX_DEPTH];
        final long[] pos64s = new long[MAX_DEPTH];
        final boolean[] suppress = new boolean[MAX_DEPTH];
        int depth;
        int overflowDepth;
    }

    private final ThreadLocal<DestroyDropGuard> destroyDropGuard = new ThreadLocal<DestroyDropGuard>() {
        @Override
        protected DestroyDropGuard initialValue() {
            return new DestroyDropGuard();
        }
    };
    private volatile boolean modernPatchBridgeBound;
    private volatile ComponentInternBridge.StackSerializer<?> componentSerializer;

    // Reusable thread-confined scratch buffers (zero allocation on hot paths).
    private final byte[] clientFrameScratch = new byte[(int) HostAbi.HOST_FRAME_BYTES];
    private final ByteBuffer clientFrameBuf =
        ByteBuffer.wrap(clientFrameScratch).order(ByteOrder.LITTLE_ENDIAN);
    private final byte[] clientCmdScratch = new byte[SCRATCH_CMD_BYTES];
    private final byte[] serverCmdScratch = new byte[SCRATCH_CMD_BYTES];
    private final Set<Integer> batchRejectedMetaIds = new HashSet<Integer>();
    private boolean batchCorruptComponentIntern;
    private volatile boolean batchMetaPoisonCarryOver;
    private volatile boolean pendingClearBatchMetaPoison;
    private DualSpscRing batchMetaPoisonRing;
    private long batchMetaPoisonUntilHead;
    private int serverCmdDrainDepth;
    private int clientCmdDrainDepth;
    private final PlayerInvSync.IntMetaPredicate batchPoisonedMetaPredicate =
        new PlayerInvSync.IntMetaPredicate() {
            @Override
            public boolean test(int metaId) {
                return isMetaIdPoisonedInBatch(metaId);
            }
        };
    private final byte[] serverEventScratch = new byte[(int) HostAbi.EVENT_RECORD_BYTES];
    private final Object diagDrainLock = new Object();
    private final byte[] diagScratch = new byte[4096];

    private final Path[] mountedClots = new Path[MAX_CLOT_SLOTS];
    private final Path[] discoveredClots = new Path[MAX_CLOT_SLOTS];
    private final List<String> forwardedConfigKeys = new ArrayList<String>();

    private final boolean devMode;
    private final boolean devAutoConfirm;
    private final AtomicLong packEpoch = new AtomicLong(0L);
    private volatile Path nativeLibraryPath;
    private volatile List<Path> localBaselineClots;
    private volatile boolean devFlagsPublished;
    private volatile boolean warnedDevFlagsUnsupported;
    private volatile int publishedSessionState = -1;
    private volatile boolean warnedSessionStateUnsupported;
    private volatile int mountedClotCount;
    private volatile int discoveredClotCount;
    private volatile Msh2ShapeReader shapeReader;
    private volatile long requiredPackHash;
    private volatile McntDefs.BlockDef[] blockDefs = new McntDefs.BlockDef[0];
    private volatile ItemDef88[] itemDefs = new ItemDef88[0];
    private volatile McntDefs.EntityDef[] entityDefs = new McntDefs.EntityDef[0];
    private volatile McntDefs.EffectDef[] effectDefs = new McntDefs.EffectDef[0];
    private volatile McntDefs.SoundDef[] soundDefs = new McntDefs.SoundDef[0];
    private volatile McntDefs.CreativeTabDef[] creativeTabDefs = new McntDefs.CreativeTabDef[0];
    private volatile Map<Long, ItemDef88> itemDefsByHash = Collections.emptyMap();

    private volatile Path worldDir;

    /** EventContext.flags / HF_INTERACT_FLAGS bit 3 for committed block-break events. */
    static final int EV_FLAG_COMMITTED = 1 << 3;
    /** {@code EventContext.flags} bit 5 marking an entity-interact {@link HostAbi#HOOK_ITEM_ACTION}. */
    public static final int EV_FLAG_ENTITY_INTERACT = 1 << 5;
    /** EventRecord.mods bit 5 (after face:3 | hand:1 | sneaking:1) for creative-mode EV_BLOCK_BREAK. */
    static final int EV_MOD_CREATIVE = 1 << 5;
    /** EventRecord.mods bit 6 (after EV_MOD_CREATIVE) for committed EV_BLOCK_BREAK. */
    static final int EV_MOD_COMMITTED = 1 << 6;

    private static final Object OLD_LIGHTING_LOCK = new Object();
    private static int oldLightingDisableOwners;

    private final Object eventContextLock = new Object();
    private volatile int clientDimensionId;
    private volatile boolean clientDimensionSet;
    private volatile int serverDimensionId;
    private boolean serverDimensionDispatchActive;
    private final ThreadLocal<ItemActionSnapshot> pendingItemActionSnapshot =
        new ThreadLocal<ItemActionSnapshot>();
    private boolean syncingNativeShaderState;
    private boolean oldLightingDisabledByConfig;
    private volatile boolean oldLightingDisabledByStateFlag;
    private volatile boolean oldLightingDisabled;
    private final AtomicBoolean pendingOldLightingChunkRebuild = new AtomicBoolean();
    private volatile Runnable chunkRebuildListener;
    private final AtomicBoolean lastBlockBreakSuppressVanillaDrops = new AtomicBoolean();
    private static final int MAX_HANDLED_USE_ON_LATCHES = 256;
    private final ConcurrentHashMap<Long, Long> handledUseOnTicks = new ConcurrentHashMap<>();
    private final ThreadLocal<Long> activeServerCommandActor = new ThreadLocal<>();

    private volatile long lastHudPollNanos;
    private volatile boolean hudActive;
    private volatile boolean framebufferMinimized;
    private volatile boolean contentLoaded;
    private volatile boolean hasContentDefs;

    private volatile long activeHooksMask;
    private volatile long activeCapsMask;
    private volatile boolean initialized;
    private volatile boolean shutdownDone;
    private volatile boolean strictSchemaHash;
    private volatile boolean schemaHashVerified;
    private volatile boolean resourceReloadActive;
    private volatile boolean shadedTerrainEnabled = parseSwitch(System.getProperty(CFG_TERRAIN_SHADED_MDI), true);
    private final float[] shaderMvScratch = new float[16];
    private final float[] shaderProjScratch = new float[16];
    private final float[] shaderLightmapMatScratch = new float[16];
    private final float[] shaderMatProbeScratch = new float[16];
    private volatile boolean bridgeInstalled;
    private volatile long clientTickCount;
    private long publishedDiagCount;
    private String publishedDiagJson = "[]";
    private final ArrayList<String> pendingLoadFailureNotices = new ArrayList<String>();
    private volatile boolean hasPendingLoadFailureNotices;
    private volatile long serverTickCount;
    private volatile long frameCount;
    private long lastFrameBeginNs;
    private volatile int lastOutFlags;

    private volatile WorldEventGate.DefIdResolver blockDefIdResolver;
    private volatile HeldStackMetaResolver heldStackMetaResolver;
    private volatile ToLongFunction<Object> heldItemHashResolver;
    private volatile PlayerInvSync.ItemMaxStackResolver itemMaxStackResolverOverride;
    private volatile ServerCommandListener serverCommandListener;
    private volatile ClientCommandListener clientCommandListener;
    private volatile boolean defaultSoundBindAttempted;
    private volatile boolean defaultSoundBoundWithMc;
    private volatile Object lastClientInstance;
    private volatile Object bridgeAdapter;
    private volatile long lastInitGlLoaderAddr;
    private volatile boolean mcFontsAttemptedWithClient;
    private final Object fontStreamLock = new Object();
    private boolean hasAsciiFontHash;
    private long lastAsciiFontHash;
    private boolean hasNonlatinFontHash;
    private long lastNonlatinFontHash;
    private boolean hasDefaultFontJsonHash;
    private long lastDefaultFontJsonHash;
    private boolean hasIncludeDefaultFontJsonHash;
    private long lastIncludeDefaultFontJsonHash;
    private String lastMcJarPathSent;
    private final Object vcatPublishLock = new Object();
    private boolean hasPublishedVcat;
    private int lastVcatEntryCount;
    private long lastVcatHash;
    private final Object portBusLock = new Object();
    private volatile ClassLoader portBusBoundLoader;
    private volatile ComponentInternBridge.StackSerializer<Object> portBusStackSerializer;
    private volatile ComponentInternBridge.StackSerializer<Object> portBusBoundSerializer;
    private volatile NetS2cSender netS2cSender;
    private volatile NetS2cSender adapterDefaultNetS2cSender;
    private volatile NetC2sSender netC2sSender;
    private volatile NetC2sSender adapterDefaultNetC2sSender;
    private String cachedMrcpSourceKey;
    private byte[] cachedMrcpDigest;

    private volatile int activeScreenPlayer;
    private volatile int activeScreenId;
    private volatile int activeScreenDim;
    private volatile long activeScreenPos64;
    private volatile boolean activeScreenOpen;

    private final PlayerInvSync.ItemMaxStackResolver effectiveMaxStackResolver =
        new PlayerInvSync.ItemMaxStackResolver() {
            @Override
            public int maxStackForItem(long itemHash) {
                PlayerInvSync.ItemMaxStackResolver override = itemMaxStackResolverOverride;
                if (override != null) {
                    return override.maxStackForItem(itemHash);
                }
                ItemDef88 def = itemDefsByHash.get(Long.valueOf(itemHash));
                return def != null && def.maxStack > 0 ? def.maxStack : PlayerInvSync.DEFAULT_MAX_STACK;
            }
        };

    private final WorldEventGate.EventSink blockEventSink = new WorldEventGate.EventSink() {
        @Override
        public int onEvent(
            long serverTick,
            int eventKind,
            long hookBit,
            long playerEntityId,
            int dimId,
            long blockPos64,
            int face,
            int handOrdinal,
            boolean sneaking,
            int defId,
            int stateMeta,
            Object heldStack
        ) {
            return onEvent(
                serverTick, eventKind, hookBit, playerEntityId, dimId, blockPos64,
                face, handOrdinal, sneaking, defId, stateMeta, heldStack,
                WorldEventGate.packEventFlags(eventKind, handOrdinal, sneaking, 0)
            );
        }

        @Override
        public int onEvent(
            long serverTick,
            int eventKind,
            long hookBit,
            long playerEntityId,
            int dimId,
            long blockPos64,
            int face,
            int handOrdinal,
            boolean sneaking,
            int defId,
            int stateMeta,
            Object heldStack,
            int eventFlags
        ) {
            int interactFlags = WorldEventGate.packEventFlags(eventKind, handOrdinal, sneaking, eventFlags);
            int mods = WorldEventGate.packInteractMods(face, handOrdinal, sneaking);
            if (eventKind == HostAbi.EV_BLOCK_BREAK
                || eventKind == HostAbi.EV_BLOCK_PLACE
                || eventKind == HostAbi.EV_BLOCK_INTERACT) {
                if ((eventFlags & WorldEventGate.EV_FLAG_CREATIVE) != 0) {
                    interactFlags |= WorldEventGate.EV_FLAG_CREATIVE;
                    mods |= EV_MOD_CREATIVE;
                }
                if (eventKind == HostAbi.EV_BLOCK_BREAK && (eventFlags & EV_FLAG_COMMITTED) != 0) {
                    interactFlags |= EV_FLAG_COMMITTED;
                    mods |= EV_MOD_COMMITTED;
                }
            }
            int lo = (int) blockPos64;
            int hi = (int) (blockPos64 >>> 32);
            int payload = eventKind == HostAbi.EV_NEIGHBOR_CHANGED
                ? WorldEventGate.packNeighborPayload(stateMeta & 0x0F, face, defId)
                : WorldEventGate.packStatePayload(defId, stateMeta);
            encodeEventRecord(serverEventScratch, 0, eventKind, mods, lo, hi, payload);
            if (!tryPushEventRing(false, serverEventScratch, 0, serverEventScratch.length)) {
                diagRing.warn(
                    "SERVER_EVENT_RING_FULL",
                    "Dropped server event kind=" + eventKind + " pos64=0x" + Long.toHexString(blockPos64)
                        + " dropped=" + rings.serverEvent.dropped()
                );
            }
            if (dedicatedServer && !initialized) {
                ensureServerInitialized();
            }
            if (hookBit != 0L) {
                boolean carryStackMeta = eventKind == HostAbi.EV_BLOCK_PLACE
                    || eventKind == HostAbi.EV_BLOCK_INTERACT
                    || eventKind == HostAbi.EV_BLOCK_BREAK;
                int stackMetaId = carryStackMeta ? resolveHeldStackMeta(heldStack) : 0;
                long heldItemHash = carryStackMeta ? resolveHeldItemHash(heldStack) : 0L;
                int out;
                synchronized (eventContextLock) {
                    serverDimensionId = dimId;
                    boolean prevActive = serverDimensionDispatchActive;
                    int prevDim = hostFrame.getInt(HostAbi.HF_DIMENSION_ID);
                    long prevPos64 = carryStackMeta ? hostFrame.getLong(HostAbi.HF_COMBAT_LOOT_POS64) : 0L;
                    long prevHeldItemHash = carryStackMeta ? hostFrame.getLong(HostAbi.HF_HELD_ITEM_HASH) : 0L;
                    long prevActor = carryStackMeta ? hostFrame.getLong(HostAbi.HF_COMBAT_LOOT_ACTOR) : 0L;
                    serverDimensionDispatchActive = true;
                    try {
                        hostFrame.putInt(HostAbi.HF_DIMENSION_ID, dimId);
                        hostFrame.putInt(HostAbi.HF_CLICKED_FACE, face);
                        hostFrame.putInt(HostAbi.HF_INTERACT_FLAGS, interactFlags);
                        if (carryStackMeta) {
                            hostFrame.putLong(HostAbi.HF_HELD_ITEM_HASH, heldItemHash);
                            hostFrame.putLong(HostAbi.HF_COMBAT_LOOT_ACTOR, playerEntityId);
                            hostFrame.putLong(HostAbi.HF_COMBAT_LOOT_POS64, blockPos64);
                            hostFrame.putByte(HostAbi.HF_COMBAT_LOOT_DROP_COUNT, stackMetaId != 0 ? (byte) 1 : (byte) 0);
                            hostFrame.putInt(HostAbi.HF_COMBAT_LOOT_DROPS, stackMetaId);
                            hostFrame.putInt(HostAbi.HF_COMBAT_LOOT_DROPS + 4L, stateMeta & 0x0FFF);
                        }
                        out = dispatchIfActive(hookBit);
                    } finally {
                        if (carryStackMeta) {
                            hostFrame.putByte(HostAbi.HF_COMBAT_LOOT_DROP_COUNT, (byte) 0);
                            hostFrame.putInt(HostAbi.HF_COMBAT_LOOT_DROPS, 0);
                            hostFrame.putInt(HostAbi.HF_COMBAT_LOOT_DROPS + 4L, 0);
                            hostFrame.putLong(HostAbi.HF_COMBAT_LOOT_POS64, prevPos64);
                            hostFrame.putLong(HostAbi.HF_COMBAT_LOOT_ACTOR, prevActor);
                            hostFrame.putLong(HostAbi.HF_HELD_ITEM_HASH, prevHeldItemHash);
                        }
                        serverDimensionDispatchActive = prevActive;
                        if (prevActive || !dedicatedServer) {
                            int restoreDim = (!prevActive && clientDimensionSet) ? clientDimensionId : prevDim;
                            hostFrame.putInt(HostAbi.HF_DIMENSION_ID, restoreDim);
                        }
                    }
                }
                if (eventKind == HostAbi.EV_BLOCK_BREAK) {
                    lastBlockBreakSuppressVanillaDrops.set((out & HostAbi.OUT_SUPPRESS_VANILLA_DROPS) != 0);
                }
                drainServerCommandsForActor(playerEntityId);
                return out;
            }
            if (eventKind == HostAbi.EV_BLOCK_BREAK) {
                lastBlockBreakSuppressVanillaDrops.set(false);
            }
            setServerDimension(dimId);
            return 0;
        }
    };

    /** Creates a runtime with default ring sizes (64 KiB event/cmd, 16 KiB diag) and a new {@link HostDiagRing}. */
    public HostCoreRuntime(
        NativeBackend backend,
        Path gameDir,
        int mcVersion,
        boolean headless,
        boolean agentEnabled,
        boolean dedicatedServer
    ) {
        this(
            backend,
            gameDir,
            mcVersion,
            headless,
            agentEnabled,
            dedicatedServer,
            DualSpscRing.DualDomainRings.DEFAULT_EVENT_CAP,
            DualSpscRing.DualDomainRings.DEFAULT_CMD_CAP,
            DualSpscRing.DualDomainRings.DEFAULT_DIAG_CAP,
            new HostDiagRing()
        );
    }

    /** Creates a runtime with explicit ring capacities and diagnostic ring (useful for deterministic testing). */
    public HostCoreRuntime(
        NativeBackend backend,
        Path gameDir,
        int mcVersion,
        boolean headless,
        boolean agentEnabled,
        boolean dedicatedServer,
        long eventRingCap,
        long cmdRingCap,
        long diagRingCap,
        HostDiagRing diagRing
    ) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.gameDir = Objects.requireNonNull(gameDir, "gameDir").toAbsolutePath();
        this.mcVersion = mcVersion;
        this.headless = headless;
        this.agentEnabled = agentEnabled;
        this.dedicatedServer = dedicatedServer;
        this.devMode = parseBoolProperty(System.getProperty(PROP_DEV));
        this.devAutoConfirm = parseBoolProperty(System.getProperty(PROP_DEV_AUTO_CONFIRM));
        this.diagRing = Objects.requireNonNull(diagRing, "diagRing");
        this.startNs = System.nanoTime();

        // Confirm compiled HostAbi matches this runtime's expected schema hash.
        HostAbi.verifySchemaHash(COMPILED_ABI_SCHEMA_HASH);

        this.eventRingCap = eventRingCap;
        this.cmdRingCap = cmdRingCap;
        this.diagRingCap = diagRingCap;
        this.hostFrame = backend.allocAligned(HostAbi.HOST_FRAME_BYTES, HostAbi.ALIGNMENT);
        this.rings = DualSpscRing.DualDomainRings.allocate(backend, eventRingCap, cmdRingCap, diagRingCap);
        this.queryBuf = backend.allocAligned(4096L, HostAbi.ALIGNMENT);
        this.offHeapAddressesReady =
            this.hostFrame.address() != 0L
                && this.queryBuf.address() != 0L
                && !hasZeroRingAddress(this.rings);

        this.worldEventGate = new WorldEventGate();
        this.componentBridge = new ComponentInternBridge();
        this.componentBridge.setDeltaSink(this.componentDeltaSink);
        this.playerInvSync = new PlayerInvSync();
        this.shapeReader = Msh2ShapeReader.empty();
        this.portStore = new PortMirrorContainer.Store();
        this.inputNormalizer = new InputDpiNormalizer();
        this.renderFrameSync = new RenderFrameSync();
        this.virtualPack = new VirtualPackV2(mcVersion);
        this.virtualPack.setGameDir(this.gameDir);
        initializeHostFrameHeader();
    }

    private void initializeHostFrameHeader() {
        hostFrame.putInt(HostAbi.HF_MAGIC, HostAbi.FRAME_MAGIC);
        hostFrame.putInt(HostAbi.HF_ABI_VERSION, HostAbi.ABI_VERSION);
        hostFrame.putInt(HostAbi.HF_MC_VERSION_ID, mcVersion);
        composeHostFlagsAndCaps();
        hostFrame.putFloat(HostAbi.HF_OUT_FOV_SCALE, 1.0f);
        hostFrame.putShort(HostAbi.HF_BAKE_ICON_CAP, (short) HostAbi.BAKE_ICON_CAP);
        rings.bindToHostFrame(hostFrame);
        hostFrame.storeLongRelease(HostAbi.HF_MAIN_CHUNK_BUF_ADDR, chunkIngestRingAddress());
    }

    private void composeHostFlagsAndCaps() {
        int existingFlags = hostFrame.getInt(HostAbi.HF_HOST_FLAGS);
        long existingCaps = hostFrame.getLong(HostAbi.HF_HOST_CAPS_MASK);
        hostFrame.putInt(HostAbi.HF_HOST_FLAGS, existingFlags | computeHostFlags());
        hostFrame.putLong(HostAbi.HF_HOST_CAPS_MASK, existingCaps | computeHostCaps());
    }

    private int computeHostFlags() {
        int flags = 0;
        if (headless) {
            flags |= HostAbi.HOST_FLAG_HEADLESS;
        }
        if (agentEnabled) {
            flags |= HostAbi.HOST_FLAG_AGENT;
        }
        if (dedicatedServer) {
            flags |= HostAbi.HOST_FLAG_SERVER;
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("mac")) {
            flags |= HostAbi.HOST_FLAG_MACOS;
        }
        return flags;
    }

    private long computeHostCaps() {
        return backend.hostCapBit() | HostAbi.HCAP_PLAYER_INV | HostAbi.HCAP_SOUND_OPENAL;
    }

    /** Enables or disables failing startup if the native backend does not implement {@link #QUERY_ABI_SCHEMA_HASH}. */
    public void setStrictSchemaHash(boolean strict) {
        this.strictSchemaHash = strict;
    }

    /** Returns {@code true} when startup fails if {@link #QUERY_ABI_SCHEMA_HASH} is unavailable. */
    public boolean isStrictSchemaHash() {
        return strictSchemaHash;
    }

    /** Returns {@code true} after the native backend's {@link #QUERY_ABI_SCHEMA_HASH} matches {@link HostAbi#ABI_SCHEMA_HASH}. */
    public boolean isSchemaHashVerified() {
        return schemaHashVerified;
    }

    /** Sets the optional block defId resolver used by {@link WorldEventGate}. */
    public void setBlockDefIdResolver(WorldEventGate.DefIdResolver resolver) {
        this.blockDefIdResolver = resolver;
    }

    WorldEventGate.DefIdResolver blockDefIdResolver() {
        return this.blockDefIdResolver;
    }

    /** Sets the optional held-stack 32-bit {@code meta_id} resolver used on block events. */
    public void setHeldStackMetaResolver(HeldStackMetaResolver resolver) {
        this.heldStackMetaResolver = resolver;
    }

    HeldStackMetaResolver heldStackMetaResolver() {
        return this.heldStackMetaResolver;
    }

    private int resolveHeldStackMeta(Object heldStack) {
        if (heldStack == null) {
            return ComponentInternBridge.META_ID_EMPTY;
        }
        HeldStackMetaResolver resolver = this.heldStackMetaResolver;
        if (resolver == null) {
            return ComponentInternBridge.META_ID_EMPTY;
        }
        try {
            int resolved = resolver.resolveStackMetaId(heldStack);
            return resolved == ComponentInternBridge.META_ID_INVALID
                ? ComponentInternBridge.META_ID_EMPTY : resolved;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            diagRing.warn("HELD_STACK_META_FAIL", "HeldStackMetaResolver failed: " + t);
            return ComponentInternBridge.META_ID_EMPTY;
        }
    }

    /** Sets the optional held-stack XXH64 item-ID hash resolver used to populate {@link HostAbi#HF_HELD_ITEM_HASH} on block events. */
    public void setHeldItemHashResolver(ToLongFunction<Object> resolver) {
        this.heldItemHashResolver = resolver;
    }

    ToLongFunction<Object> heldItemHashResolver() {
        return this.heldItemHashResolver;
    }

    private long resolveHeldItemHash(Object heldStack) {
        if (heldStack == null) {
            return 0L;
        }
        ToLongFunction<Object> resolver = this.heldItemHashResolver;
        if (resolver == null) {
            return 0L;
        }
        try {
            return resolver.applyAsLong(heldStack);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            diagRing.warn("HELD_ITEM_HASH_FAIL", "heldItemHashResolver failed: " + t);
            return 0L;
        }
    }

    /** Overrides per-item max stack size resolution for {@link PlayerInvSync} command validation. */
    public void setItemMaxStackResolver(PlayerInvSync.ItemMaxStackResolver resolver) {
        this.itemMaxStackResolverOverride = resolver;
    }

    /** Sets the listener receiving validated inventory mutations and server-domain commands. */
    private volatile java.util.function.UnaryOperator<Object[]> packSourceWrapper;

    /** Installs a version-specific {@code PackRepository} source wrapper invoked by {@link MarrowBridge#wrapPackSources}. */
    public void setPackSourceWrapper(java.util.function.UnaryOperator<Object[]> wrapper) {
        this.packSourceWrapper = wrapper;
    }

    public void setServerCommandListener(ServerCommandListener listener) {
        this.serverCommandListener = listener;
    }

    /** Sets the listener receiving non-sound client-domain commands. */
    public void setClientCommandListener(ClientCommandListener listener) {
        this.clientCommandListener = listener;
    }

    private final Object netS2cLock = new Object();

    /** Sets the host-side S2C transport for custom-payload responses. */
    public void setNetS2cSender(NetS2cSender sender) {
        synchronized (netS2cLock) {
            this.netS2cSender = sender;
        }
    }

    /** Installs the adapter's default S2C transport without overriding an explicit caller sender. */
    public void installDefaultNetS2cSender(NetS2cSender sender) {
        if (sender == null) {
            return;
        }
        synchronized (netS2cLock) {
            this.adapterDefaultNetS2cSender = sender;
            if (this.netS2cSender == null) {
                this.netS2cSender = sender;
            }
        }
    }

    /** Clears the adapter's default S2C transport if it is still the registered instance. */
    public void clearDefaultNetS2cSender(NetS2cSender sender) {
        if (sender == null) {
            return;
        }
        synchronized (netS2cLock) {
            if (this.adapterDefaultNetS2cSender == sender) {
                this.adapterDefaultNetS2cSender = null;
            }
            if (this.netS2cSender == sender) {
                this.netS2cSender = null;
            }
        }
    }

    /** Returns the installed host-side S2C transport, or {@code null} when unset. */
    public NetS2cSender netS2cSender() {
        return netS2cSender;
    }

    /** Sets the host-side C2S transport for outbound client custom payloads. */
    public void setNetC2sSender(NetC2sSender sender) {
        synchronized (netS2cLock) {
            this.netC2sSender = sender;
        }
    }

    /** Installs the adapter's default C2S transport without overriding an explicit caller sender. */
    public void installDefaultNetC2sSender(NetC2sSender sender) {
        if (sender == null) {
            return;
        }
        synchronized (netS2cLock) {
            this.adapterDefaultNetC2sSender = sender;
            if (this.netC2sSender == null) {
                this.netC2sSender = sender;
            }
        }
    }

    /** Clears the adapter's default C2S transport if it is still the registered instance. */
    public void clearDefaultNetC2sSender(NetC2sSender sender) {
        if (sender == null) {
            return;
        }
        synchronized (netS2cLock) {
            if (this.adapterDefaultNetC2sSender == sender) {
                this.adapterDefaultNetC2sSender = null;
            }
            if (this.netC2sSender == sender) {
                this.netC2sSender = null;
            }
        }
    }

    /** Returns the installed host-side C2S transport, or {@code null} when unset. */
    public NetC2sSender netC2sSender() {
        return netC2sSender;
    }

    /**
     * Verifies that the bound native backend reports {@code abiVersion() == 1} and matches
     * {@link HostAbi#ABI_SCHEMA_HASH} when queried.
     *
     * @throws IllegalStateException if the backend is not bound or reports a mismatched ABI/schema.
     */
    private static boolean hasZeroRingAddress(DualSpscRing.DualDomainRings r) {
        return r == null
            || r.clientEvent.address() == 0L
            || r.serverEvent.address() == 0L
            || r.clientCmd.address() == 0L
            || r.serverCmd.address() == 0L
            || r.diag.address() == 0L;
    }

    /**
     * Re-allocates any off-heap regions ({@code queryBuf}, {@code hostFrame},
     * {@code DualDomainRings}, and any already-allocated {@code chunkIngestRing}) whose native
     * address resolved to {@code 0} prior to {@link NativeBackend#bind(String)} (for example on
     * Java 16..21 JNI boots where {@code sun.nio.ch.DirectBuffer} is encapsulated before the native
     * library loads {@code MarrowNative.directBufferAddress}). Preserves all existing
     * {@code hostFrame} header bytes and re-binds ring pointers and bridge addresses.
     */
    public synchronized void ensureOffHeapAddressesBound() {
        if (offHeapAddressesReady || offHeapRebindFailed || shutdownDone || !backend.isBound()) {
            return;
        }
        boolean reboundAny = false;
        boolean allNonZero = true;

        // Probe queryBuf first so mock backends that always return 0L do not churn hostFrame/rings.
        synchronized (queryLock) {
            if (queryBuf.address() == 0L) {
                OffHeapRegion fresh = backend.allocAligned(queryBuf.byteSize(), HostAbi.ALIGNMENT);
                if (fresh.address() != 0L) {
                    queryBuf = fresh;
                    reboundAny = true;
                } else {
                    allNonZero = false;
                }
            }
        }
        if (!allNonZero) {
            offHeapRebindFailed = true;
            return;
        }

        OffHeapRegion curFrame = this.hostFrame;
        if (curFrame.address() == 0L) {
            OffHeapRegion freshFrame = backend.allocAligned(HostAbi.HOST_FRAME_BYTES, HostAbi.ALIGNMENT);
            if (freshFrame.address() != 0L) {
                byte[] copy = new byte[(int) HostAbi.HOST_FRAME_BYTES];
                curFrame.getBytes(0L, copy, 0, copy.length);
                freshFrame.putBytes(0L, copy, 0, copy.length);
                this.hostFrame = freshFrame;
                curFrame = freshFrame;
                reboundAny = true;
            } else {
                allNonZero = false;
            }
        }

        DualSpscRing.DualDomainRings curRings = this.rings;
        if (hasZeroRingAddress(curRings)) {
            DualSpscRing.DualDomainRings freshRings = DualSpscRing.DualDomainRings.allocate(
                backend, eventRingCap, cmdRingCap, diagRingCap
            );
            if (!hasZeroRingAddress(freshRings)) {
                synchronized (ringRebindLock) {
                    DualSpscRing.DualDomainRings oldRings = this.rings;
                    if (hasZeroRingAddress(oldRings)) {
                        migrateRingRecords(oldRings.clientEvent, freshRings.clientEvent);
                        migrateRingRecords(oldRings.serverEvent, freshRings.serverEvent);
                        migrateRingRecords(oldRings.clientCmd, freshRings.clientCmd);
                        migrateRingRecords(oldRings.serverCmd, freshRings.serverCmd);
                        migrateRingRecords(oldRings.diag, freshRings.diag);
                        this.rings = freshRings;
                        curRings = freshRings;
                        reboundAny = true;
                    } else {
                        curRings = oldRings;
                    }
                }
            } else {
                allNonZero = false;
            }
        }

        synchronized (ringRebindLock) {
            synchronized (packetArenaLock) {
                OffHeapRegion curArena = this.packetArena;
                if (curArena != null && curArena.address() == 0L) {
                    OffHeapRegion freshArena = backend.allocAligned(HostAbi.PACKET_ARENA_BYTES, HostAbi.ALIGNMENT);
                    if (freshArena.address() != 0L) {
                        byte[] copy = new byte[(int) HostAbi.PACKET_ARENA_BYTES];
                        curArena.getBytes(0L, copy, 0, copy.length);
                        freshArena.putBytes(0L, copy, 0, copy.length);
                        this.packetArena = freshArena;
                        reboundAny = true;
                    } else {
                        allNonZero = false;
                    }
                }
                // Always publish after resolution so in-place JNI address fills do not leave 0 in HostFrame.
                curFrame.storeLongRelease(HostAbi.HF_PACKET_ARENA_ADDR, packetArenaAddress());
            }
            synchronized (componentDeltaLock) {
                DualSpscRing curDelta = this.componentDeltaRing;
                if (curDelta != null && curDelta.address() == 0L) {
                    DualSpscRing freshDelta = allocateComponentDeltaRing();
                    if (freshDelta != null && freshDelta.address() != 0L) {
                        migrateRingRecords(curDelta, freshDelta);
                        this.componentDeltaRing = freshDelta;
                        this.componentDeltaPublishPending = true;
                        reboundAny = true;
                    } else {
                        allNonZero = false;
                    }
                }
            }
            synchronized (portMirrorLock) {
                DualSpscRing curPort = this.portMirrorRing;
                if (curPort != null && curPort.address() == 0L) {
                    DualSpscRing freshPort = allocatePortMirrorRing();
                    if (freshPort != null && freshPort.address() != 0L) {
                        migrateRingRecords(curPort, freshPort);
                        this.portMirrorRing = freshPort;
                        this.portMirrorPublishPending = true;
                        reboundAny = true;
                    } else {
                        allNonZero = false;
                    }
                }
            }
            synchronized (entityMirrorLock) {
                DualSpscRing curEntity = this.entityMirrorRing;
                if (curEntity != null && curEntity.address() == 0L) {
                    DualSpscRing freshEntity = allocateEntityMirrorRing();
                    if (freshEntity != null && freshEntity.address() != 0L) {
                        migrateRingRecords(curEntity, freshEntity);
                        this.entityMirrorRing = freshEntity;
                        this.entityMirrorPublishPending = true;
                        reboundAny = true;
                    } else {
                        allNonZero = false;
                    }
                }
            }
            synchronized (playerInvLock) {
                OffHeapRegion curInv = this.playerInvRegion;
                if (curInv != null && curInv.address() == 0L) {
                    OffHeapRegion freshInv = backend.allocAligned(
                        PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES, HostAbi.ALIGNMENT);
                    if (freshInv != null
                        && freshInv.byteSize() >= PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES
                        && freshInv.address() != 0L) {
                        if (hasLastPlayerInv) {
                            freshInv.putBytes(0L, lastPlayerInvSnapshot, 0, PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES);
                        } else {
                            freshInv.fillZero(0L, PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES);
                        }
                        this.playerInvRegion = freshInv;
                        if (hasLastPlayerInv && hostFrame != null) {
                            hostFrame.storeLongRelease(HostAbi.HF_PLAYER_INV_ADDR, freshInv.address());
                            hostFrame.putInt(HostAbi.HF_PLAYER_INV_GEN, playerInvGen);
                        }
                        reboundAny = true;
                    } else {
                        allNonZero = false;
                    }
                }
            }
            int mmRb = menuMirror.rebindIfZeroLocked();
            if (mmRb > 0) { reboundAny = true; } else if (mmRb < 0) { allNonZero = false; }
            int maRb = menuAction.rebindIfZeroLocked();
            if (maRb > 0) { reboundAny = true; } else if (maRb < 0) { allNonZero = false; }
            int pidRb = playerItemDetails.rebindIfZeroLocked();
            if (pidRb > 0) { reboundAny = true; } else if (pidRb < 0) { allNonZero = false; }
            int midRb = menuItemDetails.rebindIfZeroLocked();
            if (midRb > 0) { reboundAny = true; } else if (midRb < 0) { allNonZero = false; }
            int rmRb = redstoneMirror.rebindIfZeroLocked();
            if (rmRb > 0) { reboundAny = true; } else if (rmRb < 0) { allNonZero = false; }
            int raRb = redstoneAction.rebindIfZeroLocked();
            if (raRb > 0) { reboundAny = true; } else if (raRb < 0) { allNonZero = false; }
            int amRb = audioMirror.rebindIfZeroLocked();
            if (amRb > 0) { reboundAny = true; } else if (amRb < 0) { allNonZero = false; }
            int acRb = audioCmd.rebindIfZeroLocked();
            if (acRb > 0) { reboundAny = true; } else if (acRb < 0) { allNonZero = false; }
            int hmRb = hudMirror.rebindIfZeroLocked();
            if (hmRb > 0) { reboundAny = true; } else if (hmRb < 0) { allNonZero = false; }
            int bcRb = blockChangeMirror.rebindIfZeroLocked();
            if (bcRb > 0) { reboundAny = true; } else if (bcRb < 0) { allNonZero = false; }
            int wmRb = worldMetaMirror.rebindIfZeroLocked();
            if (wmRb > 0) { reboundAny = true; } else if (wmRb < 0) { allNonZero = false; }
            int lcRb = lodCmd.rebindIfZeroLocked();
            if (lcRb > 0) { reboundAny = true; } else if (lcRb < 0) { allNonZero = false; }
            int gmRb = gpuMetaMirror.rebindIfZeroLocked();
            if (gmRb > 0) { reboundAny = true; } else if (gmRb < 0) { allNonZero = false; }
            int bntRb = bulkNetTx.rebindIfZeroLocked();
            if (bntRb > 0) { reboundAny = true; } else if (bntRb < 0) { allNonZero = false; }
            int bnrRb = bulkNetRx.rebindIfZeroLocked();
            if (bnrRb > 0) { reboundAny = true; } else if (bnrRb < 0) { allNonZero = false; }
        }

        synchronized (chunkIngestLock) {
            OffHeapRegion curChunk = this.chunkIngestRing;
            if (curChunk != null && curChunk.address() == 0L) {
                long cap = ChunkIngestBridge.capacity(curChunk);
                OffHeapRegion freshChunk = ChunkIngestBridge.allocateRing(backend, cap);
                if (freshChunk.address() != 0L) {
                    this.chunkIngestRing = freshChunk;
                    reboundAny = true;
                } else {
                    allNonZero = false;
                }
            }
            curFrame.storeLongRelease(HostAbi.HF_MAIN_CHUNK_BUF_ADDR, chunkIngestRingAddress());
        }

        curRings.bindToHostFrame(curFrame);
        if (bridgeInstalled) {
            publishBridgeAddresses();
        }
        if (reboundAny) {
            diagRing.info(
                "OFFHEAP_REBOUND",
                "Re-resolved off-heap addresses after native bind: frame=0x"
                    + Long.toHexString(curFrame.address())
                    + " query=0x" + Long.toHexString(queryBuf.address())
            );
        }
        if (allNonZero) {
            offHeapAddressesReady = true;
        } else {
            offHeapRebindFailed = true;
        }
        if (initialized && this.componentDeltaRing != null) {
            publishComponentDeltaRingIfNeeded();
        }
        if (initialized && this.portMirrorRing != null) {
            publishPortMirrorRingIfNeeded();
        }
        if (initialized && this.entityMirrorRing != null) {
            publishEntityMirrorRingIfNeeded();
        }
        if (initialized && menuMirror.isAllocated()) {
            menuMirror.publishIfNeeded();
        }
        if (initialized && menuAction.isAllocated()) {
            menuAction.publishIfNeeded();
        }
        if (initialized && playerItemDetails.isAllocated()) {
            playerItemDetails.publishIfNeeded();
        }
        if (initialized && menuItemDetails.isAllocated()) {
            menuItemDetails.publishIfNeeded();
        }
        if (initialized && redstoneMirror.isAllocated()) {
            redstoneMirror.publishIfNeeded();
        }
        if (initialized && redstoneAction.isAllocated()) {
            redstoneAction.publishIfNeeded();
        }
        if (initialized && audioMirror.isAllocated()) {
            audioMirror.publishIfNeeded();
        }
        if (initialized && audioCmd.isAllocated()) {
            audioCmd.publishIfNeeded();
        }
        if (initialized && hudMirror.isAllocated()) {
            hudMirror.publishIfNeeded();
        }
        if (initialized && blockChangeMirror.isAllocated()) {
            blockChangeMirror.publishIfNeeded();
        }
        if (initialized && worldMetaMirror.isAllocated()) {
            worldMetaMirror.publishIfNeeded();
        }
        if (initialized && bulkNetTx.isAllocated()) {
            bulkNetTx.publishIfNeeded();
        }
        if (initialized && bulkNetRx.isAllocated()) {
            bulkNetRx.publishIfNeeded();
        }
    }

    private void migrateRingRecords(DualSpscRing src, DualSpscRing dst) {
        if (src == null || dst == null || src == dst) {
            return;
        }
        long srcDropped = src.dropped();
        byte[] scratch = null;
        int migrated = 0;
        try {
            while (src.usedBytes() > 0L) {
                int len = src.peekLength();
                if (len < 0) {
                    break;
                }
                if (scratch == null || scratch.length < len) {
                    scratch = new byte[Math.max(len, 64)];
                }
                int got = src.tryPop(scratch, 0, len);
                if (got != len) {
                    break;
                }
                if (dst.tryPush(scratch, 0, len)) {
                    migrated++;
                }
                // DualSpscRing.tryPush already increments dst.dropped() when returning false.
            }
        } catch (IllegalStateException e) {
            diagRing.warn("RING_MIGRATE_CORRUPT", "Stopped migrating pre-bind ring after corrupt record: " + e.getMessage());
        }
        if (srcDropped > 0L) {
            dst.region().storeLongRelease(DualSpscRing.RING_OFF_DROPPED, dst.dropped() + srcDropped);
        }
        if (migrated > 0) {
            diagRing.info("RING_MIGRATED", "Migrated " + migrated + " pre-bind ring record(s) after native bind");
        }
    }

    boolean tryPushServerEvent(byte[] buf, int off, int len) {
        return tryPushEventRing(false, buf, off, len);
    }

    private boolean tryPushEventRing(boolean client, byte[] buf, int off, int len) {
        if (!offHeapAddressesReady && !offHeapRebindFailed) {
            synchronized (ringRebindLock) {
                DualSpscRing.DualDomainRings cur = this.rings;
                return (client ? cur.clientEvent : cur.serverEvent).tryPush(buf, off, len);
            }
        }
        DualSpscRing.DualDomainRings cur = this.rings;
        return (client ? cur.clientEvent : cur.serverEvent).tryPush(buf, off, len);
    }

    public void verifyNativeAbi() {
        if (!backend.isBound()) {
            throw new IllegalStateException("Cannot verify native ABI: backend is not bound");
        }
        ensureOffHeapAddressesBound();
        int magic = hostFrame.getInt(HostAbi.HF_MAGIC);
        if (magic != HostAbi.FRAME_MAGIC) {
            throw new IllegalStateException("HostFrame magic corrupted: 0x" + Integer.toHexString(magic));
        }
        int nativeAbi = backend.abiVersion();
        if (nativeAbi != HostAbi.ABI_VERSION) {
            String msg = "Marrow ABI version mismatch: java=" + HostAbi.ABI_VERSION + " native=" + nativeAbi;
            diagRing.error("ABI_VERSION_MISMATCH", msg);
            throw new IllegalStateException(msg);
        }
        synchronized (queryLock) {
            if (queryBuf.address() == 0L) {
                if (strictSchemaHash) {
                    throw new IllegalStateException("Cannot query native ABI schema hash: scratch address is 0");
                }
                diagRing.warn("ABI_SCHEMA_QUERY_SKIPPED", "Skipping native schema hash query (scratch address is 0)");
                return;
            }
            schemaHashVerified = false;
            long got = backend.query(QUERY_ABI_SCHEMA_HASH, 0L, queryBuf.address(), 8L);
            if (got == 8L) {
                long nativeHash = queryBuf.getLong(0L);
                verifySchemaHash(nativeHash);
                schemaHashVerified = true;
            } else if (got >= 0L) {
                String msg = "Unexpected native ABI schema hash byte length: " + got;
                diagRing.error("ABI_SCHEMA_BAD_LEN", msg);
                throw new IllegalStateException(msg);
            } else if (strictSchemaHash) {
                String msg = "Native backend does not report ABI schema hash (query returned " + got + ")";
                diagRing.error("ABI_SCHEMA_UNAVAILABLE", msg);
                throw new IllegalStateException(msg);
            } else {
                diagRing.warn(
                    "ABI_SCHEMA_UNAVAILABLE",
                    "Native backend returned " + got + " for ABI schema hash query; verified abiVersion=1 only"
                );
            }
        }
    }

    /**
     * Verifies an explicit native schema hash via {@link HostAbi#verifySchemaHash(long)},
     * recording an error to {@link HostDiagRing} before throwing on mismatch.
     */
    public void verifySchemaHash(long nativeSchemaHash) {
        try {
            HostAbi.verifySchemaHash(nativeSchemaHash);
        } catch (IllegalStateException mismatch) {
            schemaHashVerified = false;
            diagRing.error("ABI_SCHEMA_MISMATCH", mismatch.getMessage());
            throw mismatch;
        }
    }

    /** Initializes the native runtime against {@link #hostFrame()} with {@code glLoaderAddr = 0}. */
    public synchronized boolean init() {
        return init(0L);
    }

    /**
     * Verifies the native ABI (and schema hash if supported) and calls {@code backend.init}.
     *
     * @throws IllegalStateException on ABI version or schema hash mismatch, or if the backend rejects init.
     */
    public synchronized boolean init(long glLoaderAddr) {
        return initInternal(glLoaderAddr, false, 0L);
    }

    /**
     * Verifies the native ABI and an explicit {@code nativeSchemaHash} before calling {@code backend.init}.
     *
     * @throws IllegalStateException on ABI version or schema hash mismatch, or if the backend rejects init.
     */
    public synchronized boolean init(long glLoaderAddr, long nativeSchemaHash) {
        return initInternal(glLoaderAddr, true, nativeSchemaHash);
    }

    /**
     * Ensures the native runtime is initialized before the first server lifecycle event
     * (idempotent and thread-safe).
     *
     * <p>Dedicated servers skip client initialization hooks, leaving {@code activeHooksMask}
     * at zero until {@link #init(long)} runs with {@code glLoaderAddr = 0L}. Returns
     * {@code true} when initialized (or already initialized), and {@code false} if the
     * runtime has already shut down or the native backend is unbound.
     */
    public boolean ensureServerInitialized() {
        if (initialized) {
            return true;
        }
        if (shutdownDone || !backend.isBound()) {
            return false;
        }
        synchronized (this) {
            if (initialized) {
                return true;
            }
            if (shutdownDone || !backend.isBound()) {
                return false;
            }
            return init(0L);
        }
    }

    private boolean initInternal(long glLoaderAddr, boolean hasExplicitHash, long explicitHash) {
        if (shutdownDone) {
            throw new IllegalStateException("HostCoreRuntime has already been shut down");
        }
        if (initialized) {
            return true;
        }
        if (hasExplicitHash) {
            verifySchemaHash(explicitHash);
        }
        if (!backend.isBound()) {
            diagRing.warn("INIT_UNBOUND", "HostCoreRuntime.init called while native backend is unbound");
            return false;
        }
        ensureOffHeapAddressesBound();
        verifyNativeAbi();
        composeHostFlagsAndCaps();
        rings.bindToHostFrame(hostFrame);
        ensurePacketArena();
        synchronized (chunkIngestLock) {
            hostFrame.storeLongRelease(HostAbi.HF_MAIN_CHUNK_BUF_ADDR, chunkIngestRingAddress());
        }
        publishBridgeAddresses();
        publishHostServiceCapsMask(computeHostServiceCapsMask(dedicatedServer, true));
        publishDevFlags();

        int rc = backend.init(hostFrame.address(), glLoaderAddr);
        if (rc != 0) {
            String msg = "Native backend init failed with code " + rc;
            diagRing.error("NATIVE_INIT_FAILED", msg);
            throw new IllegalStateException(msg);
        }
        long bootUs = Math.max(1L, (System.nanoTime() - startNs) / 1000L);
        if (hostFrame.getLong(HostAbi.HF_BOOT_US) == 0L) {
            hostFrame.putLong(HostAbi.HF_BOOT_US, bootUs);
        }
        this.lastInitGlLoaderAddr = glLoaderAddr;
        initialized = true;
        if (this.componentDeltaRing != null) {
            publishComponentDeltaRingIfNeeded();
        }
        if (this.portMirrorRing != null) {
            publishPortMirrorRingIfNeeded();
        }
        if (this.entityMirrorRing != null) {
            publishEntityMirrorRingIfNeeded();
        }
        if (menuMirror.isAllocated()) {
            menuMirror.publishIfNeeded();
        }
        if (menuAction.isAllocated()) {
            menuAction.publishIfNeeded();
        }
        if (playerItemDetails.isAllocated()) {
            playerItemDetails.publishIfNeeded();
        }
        if (menuItemDetails.isAllocated()) {
            menuItemDetails.publishIfNeeded();
        }
        if (redstoneMirror.isAllocated()) {
            redstoneMirror.publishIfNeeded();
        }
        if (redstoneAction.isAllocated()) {
            redstoneAction.publishIfNeeded();
        }
        if (audioMirror.isAllocated()) {
            audioMirror.publishIfNeeded();
        }
        if (audioCmd.isAllocated()) {
            audioCmd.publishIfNeeded();
        }
        if (hudMirror.isAllocated()) {
            hudMirror.publishIfNeeded();
        }
        if (blockChangeMirror.isAllocated()) {
            blockChangeMirror.publishIfNeeded();
        }
        if (worldMetaMirror.isAllocated()) {
            worldMetaMirror.publishIfNeeded();
        }
        if (lodCmd.isAllocated()) {
            lodCmd.publishIfNeeded();
        }
        if (gpuMetaMirror.isAllocated()) {
            gpuMetaMirror.publishIfNeeded();
        }
        if (bulkNetTx.isAllocated()) {
            bulkNetTx.publishIfNeeded();
        }
        if (bulkNetRx.isAllocated()) {
            bulkNetRx.publishIfNeeded();
        }
        if (!hasContentDefs) {
            contentLoaded = false;
        }
        syncHooksMask();
        drainNativeDiag();
        diagRing.info(
            "RUNTIME_INIT",
            "Initialized backend=" + backend.backendName()
                + " mc=" + mcVersion
                + " clots=" + mountedClotCount
                + " hooks=0x" + Long.toHexString(activeHooksMask)
        );
        publishDiagnostics();
        Object initClient = this.lastClientInstance;
        if (!dedicatedServer && (glLoaderAddr != 0L || initClient != null)) {
            if (initClient != null) {
                this.mcFontsAttemptedWithClient = true;
            }
            streamMinecraftFontsFromContext(initClient, true);
        }
        return true;
    }

    private static final Set<String> KNOWN_HOST_ONLY_PROPERTIES = Set.of(
        "marrow.abi.strict",
        "marrow.allow-source-mods",
        "marrow.allowWorldDowngrade",
        "marrow.backend",
        PROP_CLI,
        "marrow.clot",
        PROP_DEV,
        PROP_DEV_AUTO_CONFIRM,
        "marrow.dll",
        "marrow.gamedir",
        "marrow.handshakeTimeoutTicks",
        "marrow.home",
        LodBridgeCodec.PROP_MAX_VRAM_MB,
        LodBridgeCodec.PROP_UPLOAD_BUDGET_MB,
        "marrow.log.level",
        "marrow.mc",
        "marrow.mcpt",
        "marrow.metal",
        "marrow.metal.dylib",
        "marrow.mvmap",
        "marrow.packsync.auto",
        "marrow.probe.headless",
        "marrow.probe.terrainPending",
        "marrow.registry",
        "marrow.server",
        "marrow.server.manifest"
    );

    /**
     * Forwards {@code game_dir} and Marrow JVM system properties ({@code marrow.perf.*},
     * {@code marrow.bloodstream.*}, {@code marrow.vessel.*}, {@code marrow.cache.max_mb},
     * {@code marrow.cache.mod.<id>.max_mb}, {@code marrow.agent},
     * {@code marrow.agent.port} as {@code agent_port}, {@code marrow.headless},
     * {@code marrow.world_dir}) to {@code backend.setConfig}.
     *
     * @return number of configuration entries forwarded to the backend.
     */
    public int forwardSystemProperties() {
        return forwardSystemProperties(System.getProperties());
    }

    /**
     * Forwards {@code game_dir} and Marrow configuration keys from {@code props} to
     * {@code backend.setConfig} in deterministic sorted key order.
     */
    public synchronized int forwardSystemProperties(Properties props) {
        Objects.requireNonNull(props, "props");
        String wd = props.getProperty("marrow.world_dir");
        if (wd != null && !wd.trim().isEmpty()) {
            try {
                this.worldDir = Paths.get(wd.trim()).toAbsolutePath();
            } catch (InvalidPathException e) {
                diagRing.warn("CONFIG_BAD_WORLD_DIR", "Invalid marrow.world_dir '" + wd + "': " + e.getMessage());
            }
        }
        List<String> keys = new ArrayList<String>();
        List<String> ignored = new ArrayList<String>();
        for (String name : props.stringPropertyNames()) {
            if (!name.startsWith("marrow.")) {
                continue;
            }
            if (shouldForwardProperty(name)) {
                keys.add(name);
            } else if (!KNOWN_HOST_ONLY_PROPERTIES.contains(name)
                    && !BulkNetScheduler.isKnownProperty(name)) {
                ignored.add(name);
            }
        }
        this.bulkNetPolicy = BulkNetScheduler.Policy.fromProperties(
            props, msg -> diagRing.warn("BULK_NET_POLICY", msg));
        Collections.sort(ignored);
        for (int i = 0; i < ignored.size(); i++) {
            String propName = ignored.get(i);
            String msg = "Ignoring unrecognized or blocked system property '" + propName + "'";
            diagRing.recordWithoutEcho(HostDiagRing.Severity.WARN, "IGNORED_PROPERTY", HostDiagRing.NO_MOD_SLOT, msg);
            System.err.println("[Marrow] WARN: IGNORED_PROPERTY: " + msg);
        }
        int validatedAgentPort = -1;
        String rawAgentPort = props.getProperty("marrow.agent.port");
        if (rawAgentPort != null) {
            validatedAgentPort = parseAgentPort(rawAgentPort);
            if (validatedAgentPort < 0) {
                String msg = "Invalid marrow.agent.port '" + rawAgentPort + "': expected integer in 0..65535";
                diagRing.error("CONFIG_BAD_AGENT_PORT", msg);
                System.err.println("[Marrow] ERROR: CONFIG_BAD_AGENT_PORT: " + msg);
            }
        }
        if (!backend.isBound()) {
            return 0;
        }
        int sent = 0;
        long flags = computeHostFlags() & 0xFFFFFFFFL;
        if (sendConfig(flags, "game_dir", gameDir.toString())) {
            sent++;
        }
        String marrowHome = resolveDefaultMarrowHome(props);
        if (marrowHome != null && !marrowHome.isEmpty() && sendConfig(0L, "marrow_home", marrowHome)) {
            sent++;
        }
        Collections.sort(keys);
        for (int i = 0; i < keys.size(); i++) {
            String propName = keys.get(i);
            String val = props.getProperty(propName);
            if (val == null) {
                continue;
            }
            String configKey;
            String configVal = val;
            if ("marrow.agent.port".equals(propName)) {
                if (validatedAgentPort < 0) {
                    continue;
                }
                configKey = "agent_port";
                configVal = Integer.toString(validatedAgentPort);
            } else {
                configKey = propName.substring("marrow.".length());
            }
            if (sendConfig(0L, configKey, configVal)) {
                sent++;
            }
        }
        return sent;
    }

    private static int parseAgentPort(String raw) {
        String s = raw.trim();
        if (s.isEmpty()) {
            return -1;
        }
        int value = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            value = value * 10 + (c - '0');
            if (value > 65535) {
                return -1;
            }
        }
        return value;
    }

    private static boolean shouldForwardProperty(String name) {
        if (name == null || !name.startsWith("marrow.")) {
            return false;
        }
        // Keep legacy top-level flags and explicit agent port required by runtime/integration contract.
        if ("marrow.agent".equals(name)
            || "marrow.agent.port".equals(name)
            || "marrow.headless".equals(name)
            || "marrow.world_dir".equals(name)
            || isCacheQuotaProperty(name)) {
            return true;
        }
        int nsStart = "marrow.".length();
        int dot = name.indexOf('.', nsStart);
        if (dot <= nsStart || dot + 1 >= name.length() || name.charAt(dot + 1) == '.' || name.endsWith(".")) {
            return false;
        }
        for (int i = nsStart; i < dot; i++) {
            char c = name.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) {
                return false;
            }
        }
        if (name.startsWith("marrow.net.bulk.") || name.startsWith("marrow.share.")) {
            return false;
        }
        String ns = name.substring(nsStart, dot);
        return !isHostOnlyPropertyNamespace(ns);
    }

    private static boolean isCacheQuotaProperty(String name) {
        if ("marrow.cache.max_mb".equals(name)) {
            return true;
        }
        final String prefix = "marrow.cache.mod.";
        final String suffix = ".max_mb";
        if (!name.startsWith(prefix) || !name.endsWith(suffix)) {
            return false;
        }
        int start = prefix.length();
        int end = name.length() - suffix.length();
        int len = end - start;
        if (len < 1 || len > 64 || name.charAt(start) == '-') {
            return false;
        }
        for (int i = start; i < end; i++) {
            char c = name.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return !"marrow".equals(name.substring(start, end));
    }

    private static boolean isHostOnlyPropertyNamespace(String ns) {
        return "agent".equals(ns)
            || "clot".equals(ns)
            || "dll".equals(ns)
            || "mvmap".equals(ns)
            || "mcpt".equals(ns)
            || "headless".equals(ns)
            || "token".equals(ns)
            || "mc".equals(ns)
            || "backend".equals(ns)
            || "abi".equals(ns)
            || "server".equals(ns)
            || "gamedir".equals(ns)
            || "game_dir".equals(ns)
            || "marrow_home".equals(ns)
            || "world_dir".equals(ns)
            || "cache_dir".equals(ns)
            || "cache".equals(ns)
            || "host".equals(ns)
            || "bridge".equals(ns)
            || "cli".equals(ns)
            || "ctl".equals(ns)
            || "dev".equals(ns)
            || "lod".equals(ns)
            || "log".equals(ns)
            || "packsync".equals(ns)
            || "registry".equals(ns)
            || "java".equals(ns);
    }

    private static String resolveDefaultMarrowHome(Properties props) {
        String prop = props.getProperty("marrow.home");
        if (prop != null && !prop.trim().isEmpty()) {
            return prop.trim();
        }
        String env = System.getenv("MARROW_HOME");
        if (env != null && !env.trim().isEmpty()) {
            return env.trim();
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            String la = System.getenv("LOCALAPPDATA");
            return (la != null && !la.trim().isEmpty()) ? la.trim() + "\\marrow" : null;
        }
        String home = System.getProperty("user.home", "");
        if (os.contains("mac")) {
            return home.isEmpty() ? null : home + "/Library/Application Support/marrow";
        }
        String xdg = System.getenv("XDG_DATA_HOME");
        if (xdg != null && !xdg.trim().isEmpty()) {
            return xdg.trim() + "/marrow";
        }
        return home.isEmpty() ? null : home + "/.local/share/marrow";
    }

    /** Applies a configuration entry to the host and, when bound, the native backend. */
    public int setConfig(String key, String value) {
        return setConfig(0L, key, value);
    }

    /** Applies a flagged configuration entry to the host and, when bound, the native backend. */
    public int setConfig(long flags, String key, String value) {
        Objects.requireNonNull(key, "key");
        String safeVal = value != null ? value : "";
        applyHostConfig(key, safeVal);
        if (!backend.isBound()) {
            return -1;
        }
        int rc = backend.setConfig(flags, key, safeVal);
        if (rc < 0) {
            diagRing.warn("CONFIG_REJECTED", "setConfig rejected key='" + key + "' rc=" + rc);
        } else if (initialized && !shutdownDone && hostFrame != null) {
            syncHooksMask();
        }
        return rc;
    }

    private static boolean parseBoolProperty(String raw) {
        if (raw == null) {
            return false;
        }
        String s = raw.trim();
        return "true".equalsIgnoreCase(s) || "1".equals(s);
    }

    private static void requireControlKey(String key) {
        if (key == null || !key.startsWith(CTL_PREFIX) || key.length() <= CTL_PREFIX.length()) {
            throw new IllegalArgumentException("Control key must start with '" + CTL_PREFIX + "': " + key);
        }
    }

    /**
     * Sends a UTF-8 host-only {@code marrow.ctl.*} control command through {@code marrow_set_config}
     * without invoking {@code applyHostConfig}. Returns the native status code, or {@code -1} when
     * unbound or shut down.
     */
    public int setControl(String key, String value) {
        requireControlKey(key);
        String safeVal = value != null ? value : "";
        if (safeVal.length() > MAX_CONTROL_BYTES
            || (safeVal.length() > MAX_CONTROL_BYTES / 3
                && safeVal.getBytes(StandardCharsets.UTF_8).length > MAX_CONTROL_BYTES)) {
            throw new IllegalArgumentException("Control payload exceeds " + MAX_CONTROL_BYTES + " bytes for " + key);
        }
        if (shutdownDone || !backend.isBound()) {
            return -1;
        }
        int rc = backend.setConfig(0L, key, safeVal);
        if (rc >= 0 && initialized && !shutdownDone && hostFrame != null) {
            syncHooksMask();
        }
        return rc;
    }

    /**
     * Sends a binary-safe host-only {@code marrow.ctl.*} control command through
     * {@link NativeBackend#setConfigBytes(long, String, byte[])} (no UTF-8 transcoding or NUL
     * truncation). Returns the native status code, or {@code -1} when unbound, shut down, or
     * unsupported by the backend.
     */
    public int setControlBytes(String key, byte[] value) {
        requireControlKey(key);
        if (value != null && value.length > MAX_CONTROL_BYTES) {
            throw new IllegalArgumentException("Control payload exceeds " + MAX_CONTROL_BYTES + " bytes for " + key);
        }
        if (shutdownDone || !backend.isBound()) {
            return -1;
        }
        int rc = backend.setConfigBytes(0L, key, value);
        if (rc >= 0 && initialized && !shutdownDone && hostFrame != null) {
            syncHooksMask();
        }
        return rc;
    }

    /**
     * Forwards the immutable startup {@code -Dmarrow.dev} and {@code -Dmarrow.dev.auto_confirm}
     * flags once via {@value #CTL_DEV_FLAGS}. Gracefully ignores negative return codes from older
     * runtimes or mocks that do not yet implement {@code marrow.ctl.*}.
     */
    public synchronized boolean publishDevFlags() {
        if (devFlagsPublished) {
            return true;
        }
        if (shutdownDone || !backend.isBound()) {
            return false;
        }
        String payload = "dev=" + (devMode ? '1' : '0') + ";auto_confirm=" + (devAutoConfirm ? '1' : '0');
        int rc = backend.setConfig(0L, CTL_DEV_FLAGS, payload);
        if (rc == 0) {
            devFlagsPublished = true;
            return true;
        }
        if (rc == -3) {
            devFlagsPublished = true;
            return false;
        }
        if (rc != RT_ERR_REENTRANT && !warnedDevFlagsUnsupported) {
            warnedDevFlagsUnsupported = true;
            String msg = "Native backend did not accept " + CTL_DEV_FLAGS + " (rc=" + rc + ")";
            if (devMode) {
                diagRing.warn("CTL_DEV_FLAGS_UNSUPPORTED", msg);
            } else {
                diagRing.info("CTL_DEV_FLAGS_UNSUPPORTED", msg);
            }
        }
        return false;
    }

    /**
     * Publishes {@value #CTL_SESSION_STATE} ({@code "local_sp=0|1;remote=0|1"}) when the session
     * state changes. Dedicated servers and remote sessions always force {@code local_sp=0}.
     * Gracefully handles older runtimes or mocks that reject {@code marrow.ctl.*}.
     */
    public boolean publishSessionState(boolean localSingleplayer, boolean remote) {
        if (shutdownDone || !backend.isBound()) {
            return false;
        }
        boolean effectiveRemote = !dedicatedServer && remote;
        boolean effectiveLocalSp = !dedicatedServer && !effectiveRemote && localSingleplayer;
        int code = (effectiveLocalSp ? 1 : 0) | (effectiveRemote ? 2 : 0);
        if (code == publishedSessionState) {
            return true;
        }
        String payload = "local_sp=" + (effectiveLocalSp ? '1' : '0') + ";remote=" + (effectiveRemote ? '1' : '0');
        int rc = backend.setConfig(0L, CTL_SESSION_STATE, payload);
        if (rc == 0) {
            publishedSessionState = code;
            if (initialized && !shutdownDone && hostFrame != null) {
                syncHooksMask();
            }
            return true;
        }
        if (rc != RT_ERR_REENTRANT && !warnedSessionStateUnsupported) {
            warnedSessionStateUnsupported = true;
            diagRing.info(
                "CTL_SESSION_STATE_UNSUPPORTED",
                "Native backend did not accept " + CTL_SESSION_STATE + " (rc=" + rc + ")"
            );
        }
        return false;
    }

    /** Returns {@code true} when the last accepted {@value #CTL_SESSION_STATE} was local unpublished singleplayer. */
    public boolean isLocalSingleplayerSession() {
        int s = publishedSessionState;
        return s >= 0 && (s & 1) != 0;
    }

    /** Returns {@code true} when the last accepted {@value #CTL_SESSION_STATE} was a remote server session. */
    public boolean isRemoteSession() {
        int s = publishedSessionState;
        return s >= 0 && (s & 2) != 0;
    }

    /** Records the bound native {@code marrow} shared-library path for {@link #resolveMarrowCli()}. */
    public void setNativeLibraryPath(Path dllPath) {
        this.nativeLibraryPath = dllPath != null ? dllPath.toAbsolutePath().normalize() : null;
    }

    /** Returns the bound native {@code marrow} shared-library path, or {@code null} when unset. */
    public Path nativeLibraryPath() {
        return this.nativeLibraryPath;
    }

    /**
     * Resolves the trusted {@code marrow} CLI binary strictly in order:
     * {@code -Dmarrow.cli} (must be absolute and valid; fails closed if set and unusable),
     * {@code <dllDir>/marrow(.exe)}, then {@code <dllDir>/../bin/marrow(.exe)}.
     * Never searches {@code gameDir} or {@code PATH}. Returns {@code null} when absent.
     */
    public Path resolveMarrowCli() {
        return resolveMarrowCli(System.getProperty(PROP_CLI), this.nativeLibraryPath);
    }

    /** Resolves the trusted {@code marrow} CLI binary without searching {@code gameDir} or {@code PATH}. */
    public static Path resolveMarrowCli(String cliProp, Path nativeLibPath) {
        boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        return resolveMarrowCli(cliProp, nativeLibPath, isWindows);
    }

    static Path resolveMarrowCli(String cliProp, Path nativeLibPath, boolean isWindows) {
        if (cliProp != null && !cliProp.trim().isEmpty()) {
            final Path explicit;
            try {
                explicit = Paths.get(cliProp.trim());
            } catch (InvalidPathException e) {
                return null;
            }
            if (!explicit.isAbsolute()) {
                return null;
            }
            Path norm = explicit.normalize();
            return isUsableCliBinary(norm, isWindows) ? norm : null;
        }
        if (nativeLibPath == null) {
            return null;
        }
        Path dllAbs = nativeLibPath.toAbsolutePath().normalize();
        Path dllDir = Files.isDirectory(dllAbs) ? dllAbs : dllAbs.getParent();
        if (dllDir == null) {
            return null;
        }
        String exeName = isWindows ? "marrow.exe" : "marrow";
        Path sibling = dllDir.resolve(exeName).normalize();
        if (isUsableCliBinary(sibling, isWindows)) {
            return sibling;
        }
        Path parent = dllDir.getParent();
        if (parent != null) {
            Path binCandidate = parent.resolve("bin").resolve(exeName).normalize();
            if (isUsableCliBinary(binCandidate, isWindows)) {
                return binCandidate;
            }
        }
        return null;
    }

    private static boolean isUsableCliBinary(Path candidate, boolean isWindows) {
        return Files.isRegularFile(candidate) && (isWindows || Files.isExecutable(candidate));
    }

    private boolean sendConfig(long flags, String key, String val) {
        applyHostConfig(key, val);
        int rc = backend.setConfig(flags, key, val);
        if (rc < 0) {
            diagRing.warn("CONFIG_REJECTED", "setConfig rejected key='" + key + "' rc=" + rc);
            return false;
        }
        forwardedConfigKeys.add(key);
        return true;
    }

    /** Applies the few settings the host itself reads; every other key only goes to the backend. */
    private void applyHostConfig(String key, String value) {
        if (CFG_SHADER_OLD_LIGHTING_DISABLED.equals(key)) {
            applyOldLightingConfig("1".equals(value));
        } else if (CFG_TERRAIN_SHADED_MDI.equals(key)) {
            this.shadedTerrainEnabled = parseSwitch(value, this.shadedTerrainEnabled);
        }
    }

    private void applyOldLightingConfig(boolean disable) {
        if (shutdownDone && disable) {
            return;
        }
        synchronized (OLD_LIGHTING_LOCK) {
            if (shutdownDone && disable) {
                return;
            }
            this.oldLightingDisabledByConfig = disable;
            syncOldLightingOwnershipLocked();
        }
    }

    private void clearShaderMsfuRegionOnShutdown() {
        if (this.shaderMsfuRegionPublished && backend != null && backend.isBound()) {
            try {
                backend.setConfig(0L, CFG_SHADER_MSFU_REGION, "");
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                diagRing.warn("SHADER_MSFU_REGION_CLEAR_FAIL", "Failed clearing shader.msfu_region: " + t);
            }
        }
        this.shaderMsfuRegionPublished = false;
        this.shaderMsfuRegionSeq = 0L;
        this.shaderMsfuRegion = null;
    }

    OffHeapRegion shaderMsfuRegionForTest() {
        return this.shaderMsfuRegion;
    }

    private void applyOldLightingStateFlag(boolean disable) {
        if (shutdownDone && disable) {
            return;
        }
        if (!disable && !this.oldLightingDisabledByStateFlag && !this.oldLightingDisabled) {
            return;
        }
        synchronized (OLD_LIGHTING_LOCK) {
            if (shutdownDone && disable) {
                return;
            }
            if (this.oldLightingDisabledByStateFlag == disable) {
                return;
            }
            this.oldLightingDisabledByStateFlag = disable;
            syncOldLightingOwnershipLocked();
        }
    }

    private void syncOldLightingOwnershipLocked() {
        boolean want = !shutdownDone && (this.oldLightingDisabledByConfig || this.oldLightingDisabledByStateFlag);
        boolean changed = false;
        if (want) {
            if (!this.oldLightingDisabled) {
                this.oldLightingDisabled = true;
                oldLightingDisableOwners++;
                changed = true;
            }
            BridgeAdapter.setShaderDisableOldLighting(true);
        } else {
            if (this.oldLightingDisabled) {
                this.oldLightingDisabled = false;
                changed = true;
                if (oldLightingDisableOwners > 0) {
                    oldLightingDisableOwners--;
                }
            }
            if (oldLightingDisableOwners == 0) {
                BridgeAdapter.setShaderDisableOldLighting(false);
            }
        }
        if (changed && !shutdownDone && !dedicatedServer) {
            this.pendingOldLightingChunkRebuild.set(true);
        }
    }

    private void clearOldLightingOwnership() {
        synchronized (OLD_LIGHTING_LOCK) {
            this.oldLightingDisabledByConfig = false;
            this.oldLightingDisabledByStateFlag = false;
            if (this.oldLightingDisabled) {
                this.oldLightingDisabled = false;
                if (oldLightingDisableOwners > 0) {
                    oldLightingDisableOwners--;
                }
                if (oldLightingDisableOwners == 0) {
                    BridgeAdapter.setShaderDisableOldLighting(false);
                }
                if (!shutdownDone && !dedicatedServer) {
                    this.pendingOldLightingChunkRebuild.set(true);
                }
            }
            if (shutdownDone) {
                this.pendingOldLightingChunkRebuild.set(false);
            }
        }
    }

    void setChunkRebuildListener(Runnable listener) {
        this.chunkRebuildListener = listener;
    }

    boolean hasPendingOldLightingChunkRebuild() {
        return this.pendingOldLightingChunkRebuild.get();
    }

    /** Latches a single client chunk-mesh reload flushed on the next client tick or frame begin. */
    void requestClientChunkRebuild() {
        if (!shutdownDone && !dedicatedServer) {
            this.pendingOldLightingChunkRebuild.set(true);
        }
    }

    /**
     * Triggers a client chunk-mesh reload on the render/client thread once after
     * {@code oldLightingDisabled} flips while in-world so already-meshed chunks drop stale
     * {@code ClientLevel.getShade} vertex colors (or restore them when shaders disable).
     */
    private void flushPendingOldLightingChunkRebuild(Object mc) {
        if (!pendingOldLightingChunkRebuild.get()) {
            return;
        }
        if (shutdownDone || dedicatedServer) {
            pendingOldLightingChunkRebuild.set(false);
            return;
        }
        if (!pendingOldLightingChunkRebuild.compareAndSet(true, false)) {
            return;
        }
        Runnable listener = this.chunkRebuildListener;
        if (listener != null) {
            try {
                listener.run();
            } catch (Throwable t) {
                rethrowIfVmError(t);
                diagRing.warn("OLD_LIGHTING_CHUNK_REBUILD_FAIL", "Chunk rebuild listener failed: " + t);
            }
            return;
        }
        Object mcRef = mc != null ? mc : this.lastClientInstance;
        if (mcRef == null) {
            return;
        }
    }

    private static boolean parseBoolConfig(String value) {
        if (value == null) {
            return false;
        }
        String trimmed = value.trim();
        return "true".equalsIgnoreCase(trimmed) || "1".equals(trimmed);
    }

    /** Parses an on/off setting; a missing or unknown value keeps {@code current}. */
    private static boolean parseSwitch(String value, boolean current) {
        switch (value == null ? "" : value.trim().toLowerCase(Locale.ROOT)) {
            case "1":
            case "true":
            case "on":
            case "yes":
                return true;
            case "0":
            case "false":
            case "off":
            case "no":
                return false;
            default:
                return current;
        }
    }

    /** Returns an immutable list of config keys successfully forwarded via {@link #forwardSystemProperties}. */
    public synchronized List<String> forwardedConfigKeys() {
        return Collections.unmodifiableList(new ArrayList<String>(forwardedConfigKeys));
    }
    // -------------------------------------------------------------------------
    // Minecraft bitmap font & JAR asset streaming (1.7.10 / 1.21.1 / 26.1.2)
    // -------------------------------------------------------------------------

    /**
     * Records the active client {@code Minecraft} instance and, on initialized non-dedicated
     * clients, streams Minecraft's active bitmap fonts and JAR path into the native backend so
     * resource-pack font overrides take effect immediately.
     */
    public void setClientInstance(Object mc) {
        this.lastClientInstance = mc;
        if (mc != null && !dedicatedServer && initialized && backend.isBound() && !shutdownDone) {
            this.mcFontsAttemptedWithClient = true;
            streamMinecraftFontsFromContext(mc, shouldLogMissingAsciiFont(mc));
        }
    }

    private boolean shouldLogMissingAsciiFont(Object mc) {
        return !dedicatedServer && (lastInitGlLoaderAddr != 0L || mc != null || this.lastClientInstance != null);
    }

    private static ClassLoader resolveClientClassLoader(Object mc) {
        if (mc != null && mc.getClass().getClassLoader() != null) {
            return mc.getClass().getClassLoader();
        }
        return resolveDefaultSoundClassLoader();
    }

    /**
     * Locates the running {@code minecraft-*.jar} from {@code mcInstance}'s code source, the
     * mapped {@code net/minecraft/client/Minecraft} class on {@code loader}, or a {@code jar:} URL
     * for {@code assets/minecraft/textures/font/ascii.png}. Returns {@code null} if no regular
     * {@code .jar} file can be resolved.
     */
    public Path discoverMcJarPath(ClassLoader loader, Object mcInstance) {
        if (mcInstance != null) {
            Path p = jarPathFromClass(mcInstance.getClass());
            if (p != null) {
                return p;
            }
        }
        ClassLoader cl = loader != null ? loader : resolveDefaultSoundClassLoader();
        if (cl != null) {
            String rtMc = MOJANG_MINECRAFT;
            if (true) {
                try {
                    Class<?> mcCls = Class.forName(rtMc.replace('/', '.'), false, cl);
                    Path p = jarPathFromClass(mcCls);
                    if (p != null) {
                        return p;
                    }
                } catch (ClassNotFoundException | LinkageError | SecurityException e) {
                    diagRing.info("MC_JAR_CLASS_MISS", "Could not inspect " + rtMc + " for JAR path: " + e.getMessage());
                }
            }
        }
        URL resUrl = cl != null ? cl.getResource(FONT_ASCII_FULL_PATH) : null;
        if (resUrl == null) {
            resUrl = ClassLoader.getSystemResource(FONT_ASCII_FULL_PATH);
        }
        return jarPathFromResourceUrl(resUrl);
    }

    /**
     * Streams active vanilla or resource-pack {@code ascii.png}, {@code nonlatin_european.png},
     * {@code default.json}, and {@code ui.mc_jar_path} into the native backend via
     * {@code setConfig(0L, ...)}. Reads from {@code resourceManager} first (so active resource
     * packs override vanilla fonts), then falls back to {@code loader}, the system
     * {@link ClassLoader}, and {@code mcJarPath}. Deduplicates uploads by content {@link Xxh64}.
     *
     * <p>When {@code default.json} references {@code minecraft:include/default} or
     * {@code minecraft:include/space}, also streams {@code assets/minecraft/font/include/default.json}
     * additively before {@code default.json} without altering the returned count.
     *
     * @return number of primary config entries uploaded on this call
     */
    public int streamMinecraftFonts(ClassLoader loader, Object resourceManager, Path mcJarPath) {
        return streamMinecraftFontsInternal(loader, resourceManager, mcJarPath, shouldLogMissingAsciiFont(null));
    }

    private int streamMinecraftFontsFromContext(Object mc, boolean logMissingAscii) {
        Object mcRef = mc != null ? mc : this.lastClientInstance;
        ClassLoader cl = resolveClientClassLoader(mcRef);
        Object rm = null;
        Path jar = discoverMcJarPath(cl, mcRef);
        return streamMinecraftFontsInternal(cl, rm, jar, logMissingAscii && !dedicatedServer);
    }

    private int streamMinecraftFontsInternal(
        ClassLoader loader, Object resourceManager, Path mcJarPath, boolean logMissingAscii
    ) {
        if (!backend.isBound() || shutdownDone) {
            return 0;
        }
        Path resolvedJar = mcJarPath != null ? mcJarPath : discoverMcJarPath(loader, this.lastClientInstance);
        synchronized (fontStreamLock) {
            if (!backend.isBound() || shutdownDone) {
                return 0;
            }
            int sent = 0;
            byte[] ascii = readMinecraftAsset(loader, resourceManager, resolvedJar, FONT_ASCII_REL_PATH, MAX_FONT_PNG_BYTES);
            if (ascii != null) {
                long h = Xxh64.hash(ascii, 0, ascii.length, 0L);
                if (!hasAsciiFontHash || h != lastAsciiFontHash) {
                    int rc = backend.setConfig(0L, CFG_MC_FONT_ASCII_HEX, toLowerHex(ascii));
                    if (rc == 0) {
                        lastAsciiFontHash = h;
                        hasAsciiFontHash = true;
                        sent++;
                    } else if (rc < 0) {
                        diagRing.warn(
                            "MC_FONT_CONFIG_REJECTED",
                            "setConfig rejected key='" + CFG_MC_FONT_ASCII_HEX + "' len=" + ascii.length + " rc=" + rc
                        );
                    }
                }
            } else {
                boolean wasLoaded = hasAsciiFontHash;
                if (wasLoaded) {
                    hasAsciiFontHash = false;
                    lastAsciiFontHash = 0L;
                    if (clearFontConfigKey(CFG_MC_FONT_ASCII_HEX)) {
                        sent++;
                    }
                }
                if (logMissingAscii || wasLoaded) {
                    String msg = (wasLoaded ? "Previously loaded " : "Failed to load ")
                        + FONT_ASCII_FULL_PATH
                        + (wasLoaded ? " is now missing from " : " from ")
                        + "resourceManager, ClassLoader, or mcJarPath=" + resolvedJar
                        + "; UI will fall back to built-in bitmap font";
                    // 1.7.10 passes gl_loader=0 on live LWJGL 2 clients (native wgl/glX/dlsym);
                    // modern versions with gl_loader=0 are headless/pre-GL, so log at WARN there.
                    if (lastInitGlLoaderAddr != 0L || mcVersion == HostAbi.MC_1_7_10) {
                        diagRing.error("MC_FONT_MISSING", msg);
                    } else {
                        diagRing.warn("MC_FONT_MISSING", msg);
                    }
                }
            }

            byte[] nonlatin = readMinecraftAsset(
                loader, resourceManager, resolvedJar, FONT_NONLATIN_REL_PATH, MAX_FONT_PNG_BYTES
            );
            if (nonlatin != null) {
                long h = Xxh64.hash(nonlatin, 0, nonlatin.length, 0L);
                if (!hasNonlatinFontHash || h != lastNonlatinFontHash) {
                    int rc = backend.setConfig(0L, CFG_MC_FONT_NONLATIN_HEX, toLowerHex(nonlatin));
                    if (rc == 0) {
                        lastNonlatinFontHash = h;
                        hasNonlatinFontHash = true;
                        sent++;
                    } else if (rc < 0) {
                        diagRing.warn(
                            "MC_FONT_CONFIG_REJECTED",
                            "setConfig rejected key='" + CFG_MC_FONT_NONLATIN_HEX + "' len=" + nonlatin.length + " rc=" + rc
                        );
                    }
                }
            } else if (hasNonlatinFontHash) {
                hasNonlatinFontHash = false;
                lastNonlatinFontHash = 0L;
                if (clearFontConfigKey(CFG_MC_FONT_NONLATIN_HEX)) {
                    sent++;
                }
                diagRing.warn(
                    "MC_FONT_MISSING",
                    "Previously loaded assets/minecraft/" + FONT_NONLATIN_REL_PATH
                        + " is now missing; cleared stale font hash and config"
                );
            }

            byte[] defJson = readMinecraftAsset(
                loader, resourceManager, resolvedJar, FONT_DEFAULT_JSON_REL_PATH, MAX_FONT_JSON_BYTES
            );
            if (defJson != null) {
                boolean includeChanged = false;
                if (referencesIncludeDefaultOrSpace(defJson)) {
                    byte[] incJson = readMinecraftAsset(
                        loader, resourceManager, resolvedJar, FONT_INCLUDE_DEFAULT_JSON_REL_PATH, MAX_FONT_JSON_BYTES
                    );
                    if (incJson != null) {
                        long ih = Xxh64.hash(incJson, 0, incJson.length, 0L);
                        if (!hasIncludeDefaultFontJsonHash || ih != lastIncludeDefaultFontJsonHash) {
                            int rc = backend.setConfig(0L, CFG_MC_FONT_INCLUDE_DEFAULT_JSON_HEX, toLowerHex(incJson));
                            if (rc == 0) {
                                lastIncludeDefaultFontJsonHash = ih;
                                hasIncludeDefaultFontJsonHash = true;
                                includeChanged = true;
                            } else if (rc < 0) {
                                diagRing.warn(
                                    "MC_FONT_CONFIG_REJECTED",
                                    "setConfig rejected key='" + CFG_MC_FONT_INCLUDE_DEFAULT_JSON_HEX
                                        + "' len=" + incJson.length + " rc=" + rc
                                );
                            }
                        }
                    } else if (hasIncludeDefaultFontJsonHash
                        && clearFontConfigKey(CFG_MC_FONT_INCLUDE_DEFAULT_JSON_HEX)) {
                        hasIncludeDefaultFontJsonHash = false;
                        lastIncludeDefaultFontJsonHash = 0L;
                        includeChanged = true;
                    }
                } else if (hasIncludeDefaultFontJsonHash
                    && clearFontConfigKey(CFG_MC_FONT_INCLUDE_DEFAULT_JSON_HEX)) {
                    hasIncludeDefaultFontJsonHash = false;
                    lastIncludeDefaultFontJsonHash = 0L;
                    includeChanged = true;
                }
                long h = Xxh64.hash(defJson, 0, defJson.length, 0L);
                if (!hasDefaultFontJsonHash || h != lastDefaultFontJsonHash || includeChanged) {
                    int rc = backend.setConfig(0L, CFG_MC_FONT_DEFAULT_JSON_HEX, toLowerHex(defJson));
                    if (rc == 0) {
                        lastDefaultFontJsonHash = h;
                        hasDefaultFontJsonHash = true;
                        sent++;
                    } else {
                        if (rc < 0) {
                            diagRing.warn(
                                "MC_FONT_CONFIG_REJECTED",
                                "setConfig rejected key='" + CFG_MC_FONT_DEFAULT_JSON_HEX + "' len=" + defJson.length + " rc=" + rc
                            );
                        }
                        if (includeChanged) {
                            // Force retry of default.json provider re-resolution on the next reload.
                            hasDefaultFontJsonHash = false;
                            lastDefaultFontJsonHash = 0L;
                        }
                    }
                }
            } else {
                if (hasIncludeDefaultFontJsonHash
                    && clearFontConfigKey(CFG_MC_FONT_INCLUDE_DEFAULT_JSON_HEX)) {
                    hasIncludeDefaultFontJsonHash = false;
                    lastIncludeDefaultFontJsonHash = 0L;
                }
                if (hasDefaultFontJsonHash && clearFontConfigKey(CFG_MC_FONT_DEFAULT_JSON_HEX)) {
                    hasDefaultFontJsonHash = false;
                    lastDefaultFontJsonHash = 0L;
                    sent++;
                    diagRing.warn(
                        "MC_FONT_MISSING",
                        "Previously loaded assets/minecraft/" + FONT_DEFAULT_JSON_REL_PATH
                            + " is now missing; cleared stale font hash and config"
                    );
                }
            }

            if (resolvedJar != null && Files.isRegularFile(resolvedJar)) {
                String abs = resolvedJar.toAbsolutePath().toString();
                if (abs.toLowerCase(Locale.ROOT).endsWith(".jar") && !abs.equals(lastMcJarPathSent)) {
                    int rc = backend.setConfig(0L, CFG_MC_JAR_PATH, abs);
                    if (rc == 0) {
                        lastMcJarPathSent = abs;
                        sent++;
                    } else if (rc < 0) {
                        diagRing.warn(
                            "MC_FONT_CONFIG_REJECTED",
                            "setConfig rejected key='" + CFG_MC_JAR_PATH + "' rc=" + rc
                        );
                    }
                }
            }
            return sent;
        }
    }

    private static boolean referencesIncludeDefaultOrSpace(byte[] defJson) {
        String text = new String(defJson, StandardCharsets.UTF_8);
        return text.indexOf("\"minecraft:include/default\"") >= 0
            || text.indexOf("\"include/default\"") >= 0
            || text.indexOf("\"minecraft:include/space\"") >= 0
            || text.indexOf("\"include/space\"") >= 0;
    }

    private boolean clearFontConfigKey(String key) {
        int rc = backend.setConfig(0L, key, "");
        if (rc == 0) {
            return true;
        }
        if (rc < 0) {
            diagRing.info(
                "MC_FONT_CLEAR_REJECTED",
                "setConfig clear returned rc=" + rc + " for key='" + key + "'"
            );
        }
        return false;
    }

    private byte[] readMinecraftAsset(
        ClassLoader loader, Object resourceManager, Path mcJarPath, String relPath, int maxBytes
    ) {
        String fullPath = "assets/minecraft/" + relPath;
        if (loader != null) {
            byte[] fromLoader = readAssetFromClassLoader(loader, fullPath, maxBytes);
            if (fromLoader != null) {
                return fromLoader;
            }
        }
        ClassLoader sysLoader = ClassLoader.getSystemClassLoader();
        if (sysLoader != null && sysLoader != loader) {
            byte[] fromSys = readAssetFromClassLoader(sysLoader, fullPath, maxBytes);
            if (fromSys != null) {
                return fromSys;
            }
        }
        if (mcJarPath != null && Files.isRegularFile(mcJarPath)) {
            return readAssetFromJar(mcJarPath, fullPath, maxBytes);
        }
        return null;
    }

    private static Field tryGetInstanceField(Class<?> cls, String name) {
        for (Class<?> cur = cls; cur != null; cur = cur.getSuperclass()) {
            try {
                Field f = cur.getDeclaredField(name);
                if (!Modifier.isStatic(f.getModifiers())) {
                    if (!Modifier.isPublic(f.getModifiers()) || !Modifier.isPublic(cur.getModifiers())) {
                        f.setAccessible(true);
                    }
                    return f;
                }
            } catch (NoSuchFieldException | LinkageError | RuntimeException absent) {
                // Continue walking superclasses when the field is absent or inaccessible.
            }
        }
        return null;
    }

    private static Method tryGetMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            return cls.getMethod(name, params);
        } catch (NoSuchMethodException | SecurityException | LinkageError absent) {
            return null;
        }
    }

    private static Method findUniqueMethod0Returning(Class<?> cls, Class<?> retType) {
        Method match = null;
        Method[] methods = cls.getMethods();
        for (int i = 0; i < methods.length; i++) {
            Method m = methods[i];
            if (!Modifier.isStatic(m.getModifiers()) && m.getParameterCount() == 0 && m.getReturnType() == retType) {
                if (match != null && !match.getName().equals(m.getName())) {
                    return null;
                }
                match = m;
            }
        }
        return match;
    }

    private static Method findUniqueMethod1Returning(Class<?> cls, Class<?> paramType, Class<?> retType) {
        Method match = null;
        Method[] methods = cls.getMethods();
        for (int i = 0; i < methods.length; i++) {
            Method m = methods[i];
            if (!Modifier.isStatic(m.getModifiers()) && m.getParameterCount() == 1
                && m.getParameterTypes()[0] == paramType && retType.isAssignableFrom(m.getReturnType())) {
                if (match != null && !match.getName().equals(m.getName())) {
                    return null;
                }
                match = m;
            }
        }
        return match;
    }

    private byte[] readAssetFromClassLoader(ClassLoader cl, String fullPath, int maxBytes) {
        try (InputStream in = cl.getResourceAsStream(fullPath)) {
            if (in != null) {
                return readBoundedStream(in, maxBytes);
            }
        } catch (IOException | RuntimeException e) {
            diagRing.warn("MC_FONT_CL_READ_WARN", "ClassLoader failed reading '" + fullPath + "': " + e.getMessage());
        }
        return null;
    }

    private byte[] readAssetFromJar(Path jarPath, String fullPath, int maxBytes) {
        try (ZipFile zf = new ZipFile(jarPath.toFile())) {
            ZipEntry ze = zf.getEntry(fullPath);
            if (ze == null || ze.isDirectory()) {
                return null;
            }
            long sz = ze.getSize();
            if (sz > maxBytes) {
                diagRing.warn("MC_FONT_TOO_LARGE", "JAR asset '" + fullPath + "' exceeds cap (" + sz + " > " + maxBytes + ")");
                return null;
            }
            try (InputStream in = zf.getInputStream(ze)) {
                return readBoundedStream(in, maxBytes);
            }
        } catch (IOException | RuntimeException e) {
            diagRing.warn("MC_FONT_JAR_READ_WARN", "JAR failed reading '" + fullPath + "' from " + jarPath + ": " + e.getMessage());
            return null;
        }
    }

    private static byte[] readBoundedStream(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (n == 0) {
                continue;
            }
            total += n;
            if (total > maxBytes) {
                return null;
            }
            out.write(buf, 0, n);
        }
        return total > 0 ? out.toByteArray() : null;
    }

    private static Path jarPathFromClass(Class<?> cls) {
        try {
            ProtectionDomain pd = cls.getProtectionDomain();
            CodeSource cs = pd != null ? pd.getCodeSource() : null;
            URL loc = cs != null ? cs.getLocation() : null;
            return jarPathFromFileUrl(loc);
        } catch (SecurityException e) {
            return null;
        }
    }

    private static Path jarPathFromResourceUrl(URL url) {
        if (url == null) {
            return null;
        }
        String proto = url.getProtocol();
        if ("jar".equalsIgnoreCase(proto)) {
            String spec = url.getFile();
            int bang = spec != null ? spec.indexOf("!/") : -1;
            if (bang > 0) {
                try {
                    return jarPathFromFileUrl(java.net.URI.create(spec.substring(0, bang)).toURL());
                } catch (IOException | IllegalArgumentException e) {
                    return null;
                }
            }
        }
        return null;
    }

    private static Path jarPathFromFileUrl(URL url) {
        if (url == null || !"file".equalsIgnoreCase(url.getProtocol())) {
            return null;
        }
        try {
            Path p = Paths.get(url.toURI()).toAbsolutePath();
            if (Files.isRegularFile(p) && p.toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
                return p;
            }
        } catch (URISyntaxException | IllegalArgumentException | SecurityException e) {
            return null;
        }
        return null;
    }

    private static String toLowerHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX_LOWER[v >>> 4];
            out[i * 2 + 1] = HEX_LOWER[v & 0x0F];
        }
        return new String(out);
    }

    private static void rethrowIfVmError(Throwable t) {
        if (t instanceof VirtualMachineError) {
            throw (VirtualMachineError) t;
        }
    }

    /**
     * Parses a {@link File#pathSeparator}-delimited {@code -Dmarrow.clot} property (up to 256 slots),
     * falling back to {@code gameDir/pack.clot} or {@code gameDir/.marrow/pack.clot} when blank,
     * and mounts each file into the native backend if bound.
     *
     * @return number of {@code .clot} images mounted (when bound) or discovered on disk (when unbound).
     * @throws IllegalStateException if more than {@link #MAX_CLOT_SLOTS} existing {@code .clot} files are supplied.
     */
    public synchronized int mountClots(String clotProp) {
        return mountClots(resolveClotPaths(clotProp));
    }

    /**
     * Mounts up to {@link #MAX_CLOT_SLOTS} (256) {@code .clot} files in slot order {@code 0..255}.
     * Fails closed with {@link IllegalStateException} and records {@code CLOT_SLOT_LIMIT} naming
     * every skipped file when more than {@link #MAX_CLOT_SLOTS} existing files are supplied.
     */
    public synchronized int mountClots(List<Path> paths) {
        Arrays.fill(mountedClots, null);
        Arrays.fill(discoveredClots, null);
        mountedClotCount = 0;
        discoveredClotCount = 0;
        requiredPackHash = 0L;
        clearContentDefs();
        virtualPack.clear();
        if (paths == null || paths.isEmpty()) {
            if (localBaselineClots == null) {
                localBaselineClots = List.of();
            }
            bumpPackEpoch();
            return 0;
        }
        long t0 = System.nanoTime();
        List<Path> existing = new ArrayList<Path>(paths.size());
        for (int i = 0; i < paths.size(); i++) {
            Path p = paths.get(i);
            if (p == null) {
                continue;
            }
            Path abs = p.toAbsolutePath();
            if (!Files.isRegularFile(abs)) {
                diagRing.warn("CLOT_MISSING", "Clot file not found: " + abs);
                continue;
            }
            existing.add(abs);
        }
        if (existing.size() > MAX_CLOT_SLOTS) {
            int skippedCount = existing.size() - MAX_CLOT_SLOTS;
            StringBuilder sb = new StringBuilder();
            sb.append("Pack has ").append(existing.size())
                .append(" .clot files, exceeding the ").append(MAX_CLOT_SLOTS)
                .append("-slot limit; refusing to start with ").append(skippedCount)
                .append(" skipped file(s): ");
            for (int i = MAX_CLOT_SLOTS; i < existing.size(); i++) {
                if (i > MAX_CLOT_SLOTS) {
                    sb.append(", ");
                }
                sb.append(existing.get(i));
            }
            String msg = sb.toString();
            diagRing.error("CLOT_SLOT_LIMIT", msg);
            System.err.println("[Marrow] ERROR: CLOT_SLOT_LIMIT: " + msg);
            throw new IllegalStateException(msg);
        }
        int disc = 0;
        int mounted = 0;
        long[] reqHashes = new long[existing.size()];
        int reqHashCount = 0;
        for (int i = 0; i < existing.size(); i++) {
            Path abs = existing.get(i);
            long clotReqHash;
            try {
                ClotReader.ClotCompatInfo info = ClotReader.inspectCompat(abs);
                VersionPolicy.ClotMeta meta = VersionPolicy.decodeMmet(info.mmetRaw());
                String fn = abs.getFileName() != null ? abs.getFileName().toString() : abs.toString();
                VersionPolicy.Verdict v = VersionPolicy.checkClotCompat(fn, meta, this.mcVersion, info.hasBmod());
                if (!v.ok()) {
                    recordLoadFailure(v.code(), HostDiagRing.NO_MOD_SLOT, v.message());
                    continue;
                }
                clotReqHash = meta.requiredPackHash();
            } catch (IOException | IllegalArgumentException e) {
                recordLoadFailure(
                    "CLOT_MMET_READ_FAIL",
                    HostDiagRing.NO_MOD_SLOT,
                    "Refused " + abs + ": could not read MMET: " + e.getMessage()
                );
                continue;
            }
            int discSlot = disc++;
            discoveredClots[discSlot] = abs;
            if (backend.isBound()) {
                // marrow_mmap_clot records core.clot_paths[slot] directly; do not also emit
                // setConfig("clot_path[.N]"), which triggers a second native mount post-init.
                long mapped = backend.mmapClot(mounted, abs.toString());
                if (mapped > 0L) {
                    int slot = mounted;
                    mountedClots[mounted++] = abs;
                    if (clotReqHash != 0L) {
                        reqHashes[reqHashCount++] = clotReqHash;
                    }
                    mountVirtualPackSlot(slot, abs);
                } else {
                    recordLoadFailure(
                        "CLOT_MOUNT_FAIL",
                        HostDiagRing.NO_MOD_SLOT,
                        "Failed to mount clot slot " + mounted + ": " + abs + " rc=" + mapped
                    );
                }
            } else {
                if (clotReqHash != 0L) {
                    reqHashes[reqHashCount++] = clotReqHash;
                }
                mountVirtualPackSlot(discSlot, abs);
            }
        }
        requiredPackHash = combineRequiredPackHashes(reqHashes, reqHashCount);
        virtualPack.setRequiredPackHash(requiredPackHash);
        discoveredClotCount = disc;
        mountedClotCount = mounted;
        if (localBaselineClots == null) {
            int baseCount = backend.isBound() ? mounted : disc;
            Path[] baseSrc = backend.isBound() ? mountedClots : discoveredClots;
            localBaselineClots = baseCount == 0
                ? List.of()
                : List.copyOf(Arrays.asList(Arrays.copyOf(baseSrc, baseCount)));
        }
        bumpPackEpoch();
        if (mounted > 0) {
            hostFrame.putLong(HostAbi.HF_CLOT_MMAP_US, Math.max(1L, (System.nanoTime() - t0) / 1000L));
            syncHooksMask();
        }
        if (backend.isBound()) {
            drainNativeDiag();
            publishDiagnostics();
        }
        return backend.isBound() ? mounted : disc;
    }

    /**
     * Combines non-zero per-{@code .clot} {@code required_pack_hash} values independently of mount
     * order by sorting {@code hashes[0..count)} with {@link Long#compareUnsigned(long, long)}
     * before folding. Preserves the exact value for a single {@code .clot} and never folds a
     * non-empty set down to {@code 0L} (which disables the multiplayer pack check).
     */
    static long combineRequiredPackHashes(long[] hashes, int count) {
        if (count <= 0) {
            return 0L;
        }
        if (count == 1) {
            return hashes[0];
        }
        for (int i = 1; i < count; i++) {
            long key = hashes[i];
            int j = i - 1;
            while (j >= 0 && Long.compareUnsigned(hashes[j], key) > 0) {
                hashes[j + 1] = hashes[j];
                j--;
            }
            hashes[j + 1] = key;
        }
        long combined = 0L;
        for (int i = 0; i < count; i++) {
            combined = Long.rotateLeft(combined, 13) ^ hashes[i];
        }
        return combined == 0L ? 1L : combined;
    }

    private void mountVirtualPackSlot(int slot, Path clotPath) {
        try {
            virtualPack.mountClotFile(slot, clotPath);
        } catch (IOException | IllegalArgumentException e) {
            diagRing.warn(
                "VPACK_MOUNT_FAIL",
                "Failed mounting clot slot " + slot + " (" + clotPath + ") into VirtualPackV2: " + e.getMessage()
            );
        }
    }

    private List<Path> resolveClotPaths(String clotProp) {
        if (clotProp == null || clotProp.trim().isEmpty()) {
            Path p0 = gameDir.resolve("pack.clot");
            if (Files.isRegularFile(p0)) {
                return Collections.singletonList(p0);
            }
            Path p1 = gameDir.resolve(".marrow").resolve("pack.clot");
            if (Files.isRegularFile(p1)) {
                return Collections.singletonList(p1);
            }
            return Collections.emptyList();
        }
        List<String> raw = splitClotPaths(clotProp, File.pathSeparator);
        List<Path> out = new ArrayList<Path>(raw.size());
        for (int i = 0; i < raw.size(); i++) {
            String seg = raw.get(i);
            try {
                out.add(Paths.get(seg));
            } catch (InvalidPathException e) {
                diagRing.warn("CLOT_BAD_PATH", "Invalid clot path '" + seg + "': " + e.getMessage());
            }
        }
        return out;
    }

    /** Splits a path-separated clot list into trimmed non-empty segments (preserving entries beyond {@link #MAX_CLOT_SLOTS} so callers can report every skipped file). */
    public static List<String> splitClotPaths(String prop, String sep) {
        if (prop == null || prop.trim().isEmpty() || sep == null || sep.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<String>();
        for (int i = 0, j; i <= prop.length(); i = j + sep.length()) {
            j = prop.indexOf(sep, i);
            if (j < 0) {
                j = prop.length();
            }
            String seg = prop.substring(i, j).trim();
            if (!seg.isEmpty()) {
                out.add(seg);
            }
        }
        return Collections.unmodifiableList(out);
    }

    /** Returns an immutable list of active {@code .clot} paths discovered on disk (in slot order). */
    public synchronized List<Path> activeClotPaths() {
        int n = discoveredClotCount;
        if (n == 0) {
            return Collections.emptyList();
        }
        List<Path> out = new ArrayList<Path>(n);
        for (int i = 0; i < n; i++) {
            out.add(discoveredClots[i]);
        }
        return Collections.unmodifiableList(out);
    }

    private byte[] readMountedMvmap(Path clot, boolean onlyClot) {
        if (onlyClot) {
            // The backend verified this image when it mounted it, so asking it skips a second full hash.
            byte[] raw = queryBytes(HostAbi.QUERY_BIN_SUBTABLE, Integer.toUnsignedLong(FOURCC_MMAP));
            if (raw != null && raw.length > 0) {
                return raw;
            }
        }
        try {
            return ClotReader.readBinSubtable(clot, FOURCC_MMAP);
        } catch (IOException | IllegalArgumentException e) {
            diagRing.warn("CLOT_MVMAP_READ_FAIL", "Failed reading MVMAP from " + clot + ": " + e.getMessage());
            return null;
        }
    }

    /** Loads {@link ItemDef88} records and optional {@link Msh2ShapeReader} shapes from an {@code MCNT} section at base index {@code 0}. */
    public void loadContentDefs(byte[] mcntRaw) {
        loadContentDefs(mcntRaw, 0);
    }

    /**
     * Loads {@link ItemDef88} records and optional {@link Msh2ShapeReader} shapes from an
     * {@code MCNT} section, assigning item {@code defId} values starting at {@code baseDefIndex}.
     * When {@code baseDefIndex == 0}, replaces prior item definitions; when
     * {@code baseDefIndex > 0}, appends to the existing definitions without clearing prior entries.
     *
     * @return the next cumulative definition index ({@code baseDefIndex + decodedCount}), or
     *         {@code baseDefIndex} if the section was empty, invalid, or failed to parse.
     */
    public int loadContentDefs(byte[] mcntRaw, int baseDefIndex) {
        return loadContentDefs(mcntRaw, baseDefIndex, baseDefIndex == 0);
    }

    /**
     * Loads content tables and optional {@code MSH2}/{@code MSHP} block shapes from one
     * {@code MCNT} section, keeping {@code replaceExisting} independent of {@code baseDefIndex}
     * so an earlier {@code .clot} with zero items does not get wiped by the next {@code .clot}.
     */
    int loadContentDefs(byte[] mcntRaw, int baseDefIndex, boolean replaceExisting) {
        if (baseDefIndex < 0) {
            throw new IllegalArgumentException("baseDefIndex must be non-negative: " + baseDefIndex);
        }
        if (mcntRaw == null || mcntRaw.length < ItemDef88.MCNT_HEADER_BYTES) {
            return baseDefIndex;
        }
        if (Xxh64.le32(mcntRaw, 0) != ItemDef88.MCNT_MAGIC) {
            return baseDefIndex;
        }
        if (replaceExisting) {
            this.blockDefs = new McntDefs.BlockDef[0];
            this.entityDefs = new McntDefs.EntityDef[0];
            this.effectDefs = new McntDefs.EffectDef[0];
            this.soundDefs = new McntDefs.SoundDef[0];
            this.creativeTabDefs = new McntDefs.CreativeTabDef[0];
            this.shapeReader = Msh2ShapeReader.empty();
        }
        int nextBase = baseDefIndex;
        int blockBase = this.blockDefs.length;
        boolean blocksParsed = false;
        try {
            McntDefs.BlockDef[] prevBlocks = this.blockDefs;
            McntDefs.BlockDef[] decodedBlocks = McntDefs.decodeBlocksFromMcnt(mcntRaw, prevBlocks.length);
            if (prevBlocks.length == 0) {
                this.blockDefs = decodedBlocks;
            } else if (decodedBlocks.length > 0) {
                McntDefs.BlockDef[] merged = java.util.Arrays.copyOf(prevBlocks, prevBlocks.length + decodedBlocks.length);
                System.arraycopy(decodedBlocks, 0, merged, prevBlocks.length, decodedBlocks.length);
                this.blockDefs = merged;
            }
            blocksParsed = true;
        } catch (IllegalArgumentException e) {
            diagRing.warn("MCNT_BLOCK_PARSE_FAIL", "Failed parsing MCNT block table: " + e.getMessage());
        }
        ItemDef88[] decodedItems = null;
        try {
            decodedItems = ItemDef88.decodeTableFromMcnt(mcntRaw, baseDefIndex);
        } catch (IllegalArgumentException e) {
            if (replaceExisting) {
                installItemDefs(null, true);
            }
            diagRing.warn("MCNT_ITEM_PARSE_FAIL", "Failed parsing MCNT item table: " + e.getMessage());
        }
        McntDefs.CreativeTabDef[] prevTabs = this.creativeTabDefs;
        McntDefs.CreativeTabDef[] decodedTabs = null;
        try {
            decodedTabs = McntDefs.parseCreativeTabs(mcntRaw, prevTabs.length);
        } catch (IllegalArgumentException e) {
            diagRing.warn("MCNT_CREATIVE_TAB_PARSE_FAIL", "Failed parsing MCNT creative tab table: " + e.getMessage());
        }
        int packItemCount = decodedItems != null ? decodedItems.length : 0;
        int packTabCount = decodedTabs != null ? decodedTabs.length : 0;
        if (decodedItems != null) {
            for (int i = 0; i < decodedItems.length; i++) {
                ItemDef88 it = decodedItems[i];
                decodedItems[i] = it.withTabId(
                    McntDefs.rebaseCreativeTabId(it.tabId, packTabCount, prevTabs.length));
            }
            installItemDefs(decodedItems, replaceExisting);
            nextBase = baseDefIndex + decodedItems.length;
        }
        try {
            McntDefs.EntityDef[] prevEntities = this.entityDefs;
            McntDefs.EntityDef[] decodedEntities = McntDefs.parseEntities(mcntRaw, prevEntities.length);
            if (prevEntities.length == 0) {
                this.entityDefs = decodedEntities;
            } else if (decodedEntities.length > 0) {
                McntDefs.EntityDef[] merged = java.util.Arrays.copyOf(prevEntities, prevEntities.length + decodedEntities.length);
                System.arraycopy(decodedEntities, 0, merged, prevEntities.length, decodedEntities.length);
                this.entityDefs = merged;
            }
        } catch (IllegalArgumentException e) {
            diagRing.warn("MCNT_ENTITY_PARSE_FAIL", "Failed parsing MCNT entity table: " + e.getMessage());
        }
        try {
            McntDefs.EffectDef[] prevEffects = this.effectDefs;
            McntDefs.EffectDef[] decodedEffects = McntDefs.parseEffects(mcntRaw, prevEffects.length);
            if (prevEffects.length == 0) {
                this.effectDefs = decodedEffects;
            } else if (decodedEffects.length > 0) {
                McntDefs.EffectDef[] merged = java.util.Arrays.copyOf(prevEffects, prevEffects.length + decodedEffects.length);
                System.arraycopy(decodedEffects, 0, merged, prevEffects.length, decodedEffects.length);
                this.effectDefs = merged;
            }
        } catch (IllegalArgumentException e) {
            diagRing.warn("MCNT_EFFECT_PARSE_FAIL", "Failed parsing MCNT effect table: " + e.getMessage());
        }
        try {
            McntDefs.SoundDef[] prevSounds = this.soundDefs;
            McntDefs.SoundDef[] decodedSounds = McntDefs.parseSounds(mcntRaw, prevSounds.length);
            if (prevSounds.length == 0) {
                this.soundDefs = decodedSounds;
            } else if (decodedSounds.length > 0) {
                McntDefs.SoundDef[] merged = java.util.Arrays.copyOf(prevSounds, prevSounds.length + decodedSounds.length);
                System.arraycopy(decodedSounds, 0, merged, prevSounds.length, decodedSounds.length);
                this.soundDefs = merged;
            }
        } catch (IllegalArgumentException e) {
            diagRing.warn("MCNT_SOUND_PARSE_FAIL", "Failed parsing MCNT sound table: " + e.getMessage());
        }
        if (decodedTabs != null) {
            for (int i = 0; i < decodedTabs.length; i++) {
                McntDefs.CreativeTabDef td = decodedTabs[i];
                decodedTabs[i] = td.withIconItemId(
                    McntDefs.rebaseCreativeTabIconId(td.iconItemId(), packItemCount, baseDefIndex));
            }
            if (prevTabs.length == 0) {
                this.creativeTabDefs = decodedTabs;
            } else if (decodedTabs.length > 0) {
                McntDefs.CreativeTabDef[] merged = java.util.Arrays.copyOf(prevTabs, prevTabs.length + decodedTabs.length);
                System.arraycopy(decodedTabs, 0, merged, prevTabs.length, decodedTabs.length);
                this.creativeTabDefs = merged;
            }
        }
        if (blocksParsed) {
            try {
                Msh2ShapeReader shapes = Msh2ShapeReader.parseAllFromMcnt(mcntRaw);
                if (shapes != null) {
                    this.shapeReader = Msh2ShapeReader.merge(this.shapeReader, shapes, blockBase);
                }
            } catch (IllegalArgumentException e) {
                diagRing.warn("MCNT_SHAPE_PARSE_FAIL", "Failed parsing MCNT shapes: " + e.getMessage());
            }
        }
        this.hasContentDefs = true;
        this.contentLoaded = true;
        return nextBase;
    }

    /**
     * Ensures mounted {@code .clot} {@code MCNT} content definitions are parsed and published
     * to {@link ProxyBlockFactory} and {@link ProxyItemFactory}, even before client
     * initialization populates {@code activeHooksMask} (for example, prior to
     * {@code BuiltInRegistries.freeze()}).
     *
     * <p>Idempotent and thread-safe. Returns {@code true} when an {@code MCNT} section is loaded.
     */
    public boolean ensureContentLoaded() {
        if (contentLoaded) {
            return hasContentDefs;
        }
        synchronized (this) {
            if (contentLoaded) {
                return hasContentDefs;
            }
            loadContentDefsFromMountedClots();
            contentLoaded = true;
            if (hasContentDefs) {
                syncProxyFactories();
            }
            return hasContentDefs;
        }
    }

    /** Clears all decoded {@code MCNT} content tables, block shapes, and {@link McntDefs} item definitions. */
    public synchronized void clearContentDefs() {
        this.blockDefs = new McntDefs.BlockDef[0];
        this.itemDefs = new ItemDef88[0];
        this.itemDefsByHash = Collections.emptyMap();
        this.entityDefs = new McntDefs.EntityDef[0];
        this.effectDefs = new McntDefs.EffectDef[0];
        this.soundDefs = new McntDefs.SoundDef[0];
        this.creativeTabDefs = new McntDefs.CreativeTabDef[0];
        this.shapeReader = Msh2ShapeReader.empty();
        this.contentLoaded = false;
        this.hasContentDefs = false;
        McntDefs.clearItemDefs();
    }

    /**
     * Loads optional {@code MCNT} content definitions from the merged native query section when
     * available, or from every mounted {@code .clot} containing {@code MCNT} using cumulative
     * {@code baseDefIndex} offsets so later sections do not overwrite index {@code 0}.
     */
    public void loadContentDefsFromMountedClots() {
        byte[] raw = queryBytes(HostAbi.QUERY_CLOT_SECTION, SECT_CONTENT_DEFS);
        if (raw != null && raw.length > 0) {
            if (raw.length >= ItemDef88.MCNT_HEADER_BYTES && Xxh64.le32(raw, 0) == ItemDef88.MCNT_MAGIC) {
                loadContentDefs(raw, 0);
            } else {
                clearContentDefs();
            }
            return;
        }
        List<Path> clots = activeClotPaths();
        int nextBase = 0;
        boolean replace = true;
        for (int i = 0; i < clots.size(); i++) {
            Path clot = clots.get(i);
            try {
                byte[] sec = ClotReader.readSection(clot, SECT_CONTENT_DEFS);
                if (sec != null && sec.length >= ItemDef88.MCNT_HEADER_BYTES
                    && Xxh64.le32(sec, 0) == ItemDef88.MCNT_MAGIC) {
                    nextBase = loadContentDefs(sec, nextBase, replace);
                    replace = false;
                }
            } catch (IOException | IllegalArgumentException e) {
                diagRing.warn("CLOT_MCNT_READ_FAIL", "Failed reading MCNT from " + clot + ": " + e.getMessage());
            }
        }
        if (replace) {
            clearContentDefs();
        }
    }

    /** Installs decoded {@link ItemDef88} metadata for max-stack validation and content queries. */
    public void loadItemDefs(ItemDef88[] defs) {
        installItemDefs(defs, true);
    }

    /**
     * Installs decoded {@link ItemDef88} metadata with a cumulative {@code baseDefIndex} offset.
     * When {@code baseDefIndex == 0}, replaces prior entries verbatim; when
     * {@code baseDefIndex > 0}, shifts each entry's {@code defId} by {@code baseDefIndex} and
     * appends without clearing existing entries.
     *
     * @return {@code baseDefIndex + (defs == null ? 0 : defs.length)}.
     */
    public int loadItemDefs(ItemDef88[] defs, int baseDefIndex) {
        if (baseDefIndex < 0) {
            throw new IllegalArgumentException("baseDefIndex must be non-negative: " + baseDefIndex);
        }
        if (defs == null || defs.length == 0) {
            if (baseDefIndex == 0) {
                installItemDefs(null, true);
            }
            return baseDefIndex;
        }
        long next = (long) baseDefIndex + defs.length;
        if (next > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                "defId overflow for baseDefIndex=" + baseDefIndex + " count=" + defs.length);
        }
        if (baseDefIndex == 0) {
            installItemDefs(defs, true);
            return defs.length;
        }
        ItemDef88[] rebased = new ItemDef88[defs.length];
        for (int i = 0; i < defs.length; i++) {
            ItemDef88 d = defs[i];
            if (d == null) {
                continue;
            }
            int shifted;
            if (d.defId < 0) {
                shifted = baseDefIndex + i;
            } else {
                long target = (long) d.defId + baseDefIndex;
                if (target > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException(
                        "defId overflow for defId=" + d.defId + " baseDefIndex=" + baseDefIndex);
                }
                shifted = (int) target;
            }
            rebased[i] = d.withDefId(shifted);
        }
        installItemDefs(rebased, false);
        return (int) next;
    }

    private synchronized void installItemDefs(ItemDef88[] defs, boolean clearExisting) {
        if (clearExisting) {
            McntDefs.clearItemDefs();
            if (defs == null || defs.length == 0) {
                this.itemDefs = new ItemDef88[0];
                this.itemDefsByHash = Collections.emptyMap();
                return;
            }
            ItemDef88[] copy = defs.clone();
            Map<Long, ItemDef88> map = new HashMap<Long, ItemDef88>(copy.length * 2);
            for (int i = 0; i < copy.length; i++) {
                ItemDef88 d = copy[i];
                if (d != null) {
                    map.put(Long.valueOf(d.idHash), d);
                    McntDefs.registerItemDef(d);
                }
            }
            this.itemDefs = copy;
            this.itemDefsByHash = Collections.unmodifiableMap(map);
            return;
        }
        if (defs == null || defs.length == 0) {
            return;
        }
        ItemDef88[] prev = this.itemDefs;
        ItemDef88[] combined = Arrays.copyOf(prev, prev.length + defs.length);
        System.arraycopy(defs, 0, combined, prev.length, defs.length);
        Map<Long, ItemDef88> map = new HashMap<Long, ItemDef88>(this.itemDefsByHash);
        for (int i = 0; i < defs.length; i++) {
            ItemDef88 d = defs[i];
            if (d != null) {
                Long key = Long.valueOf(d.idHash);
                if (!map.containsKey(key)) {
                    map.put(key, d);
                }
                McntDefs.registerItemDef(d);
            }
        }
        this.itemDefs = combined;
        this.itemDefsByHash = Collections.unmodifiableMap(map);
    }

    /** Parses and installs an {@code MSH2} block-shape table. */
    public Msh2ShapeReader loadShapes(byte[] msh2Raw) {
        if (msh2Raw == null || msh2Raw.length == 0) {
            this.shapeReader = Msh2ShapeReader.empty();
            return this.shapeReader;
        }
        try {
            Msh2ShapeReader parsed = Msh2ShapeReader.parse(msh2Raw);
            this.shapeReader = parsed;
            return parsed;
        } catch (IllegalArgumentException e) {
            diagRing.error("MSH2_INVALID", "Failed to parse MSH2 shape table: " + e.getMessage());
            throw e;
        }
    }

    /** Publishes this runtime's shape reader, port store, and item definitions into {@link ProxyBlockFactory} and {@link ProxyItemFactory}. */
    public synchronized void syncProxyFactories() {
        ItemDef88[] defs = itemDefs;
        McntDefs.clearItemDefs();
        for (int i = 0; i < defs.length; i++) {
            ItemDef88 d = defs[i];
            if (d != null) {
                McntDefs.registerItemDef(d);
            }
        }
    }

    /**
     * Builds an unambiguous {@link TransformCache} lookup name scoped by transformer stage,
     * {@code headless}, and {@code dedicatedServer} flags so even callers sharing a single
     * {@link TransformCache} instance across modes or stages never collide.
     */
    public static String cacheKey(String stage, boolean headless, boolean dedicatedServer, String internalName) {
        String s = stage != null ? stage : "";
        String n = internalName != null ? internalName : "";
        return s.length() + ":" + s + "|h=" + (headless ? '1' : '0') + "|s=" + (dedicatedServer ? '1' : '0') + "|" + n;
    }

    /** Runs one fixed-rate client game tick on the client thread. */
    public int onClientTick() {
        return onClientTick(null, mcVersion);
    }

    /**
     * Records the client's active dimension ID and publishes it to {@code HF_DIMENSION_ID}
     * under {@code eventContextLock} so a concurrent server block event dispatch cannot
     * observe a clobbered dimension.
     */
    public void setClientDimension(int dimId) {
        synchronized (eventContextLock) {
            this.clientDimensionId = dimId;
            this.clientDimensionSet = true;
            if (!serverDimensionDispatchActive) {
                hostFrame.putInt(HostAbi.HF_DIMENSION_ID, dimId);
            }
        }
    }

    /**
     * Records the server's active dimension ID without overwriting the client dimension
     * tracked for client ticks and render passes. On a dedicated server, publishes the
     * dimension to {@code HF_DIMENSION_ID} when no server event dispatch is active.
     */
    public void setServerDimension(int dimId) {
        synchronized (eventContextLock) {
            this.serverDimensionId = dimId;
            if (dedicatedServer && !serverDimensionDispatchActive) {
                hostFrame.putInt(HostAbi.HF_DIMENSION_ID, dimId);
            }
        }
    }

    /** Returns {@code true} when {@link #onClientTick} may invoke {@code backend.pollControl}. */
    private boolean shouldPollControlOnClientTick() {
        return shouldPollControlOnClientTick(System.nanoTime());
    }

    boolean shouldPollControlOnClientTick(long nowNanos) {
        if (dedicatedServer) {
            return true;
        }
        if (!hudActive) {
            return true;
        }
        if (mcVersion == HostAbi.MC_1_7_10) {
            return false;
        }
        long elapsed = nowNanos - lastHudPollNanos;
        if (elapsed <= HUD_POLL_FALLBACK_NANOS) {
            return false;
        }
        if (isFramebufferMinimizedForHudPoll()) {
            return true;
        }
        return elapsed > HUD_POLL_ACTIVE_FALLBACK_NANOS;
    }

    private boolean isFramebufferMinimizedForHudPoll() {
        if (framebufferMinimized) {
            return true;
        }
        OffHeapRegion frame = this.hostFrame;
        return frame == null
            || frame.address() == 0L
            || frame.getInt(HostAbi.HF_FB_WIDTH) <= 0
            || frame.getInt(HostAbi.HF_FB_HEIGHT) <= 0;
    }

    private int dispatchClientHookWithDimension(long hookBit) {
        if ((activeHooksMask & hookBit) == 0L) {
            return 0;
        }
        synchronized (eventContextLock) {
            if (clientDimensionSet) {
                hostFrame.putInt(HostAbi.HF_DIMENSION_ID, clientDimensionId);
            }
            return dispatchIfActive(hookBit);
        }
    }

    /** Runs one fixed-rate client game tick on the client thread. */
    public int onClientTick(Object mc, int versionTag) {
        if (mc != null) {
            boolean changed = (this.lastClientInstance != mc);
            this.lastClientInstance = mc;
            if ((changed || !mcFontsAttemptedWithClient) && !dedicatedServer && initialized && backend.isBound() && !shutdownDone) {
                this.mcFontsAttemptedWithClient = true;
                streamMinecraftFontsFromContext(mc, shouldLogMissingAsciiFont(mc));
            }
        }
        flushPendingOldLightingChunkRebuild(mc);
        clientTickCount++;
        hostFrame.putLong(HostAbi.HF_WALL_TIME_NS, System.nanoTime() - startNs);
        int out = dispatchClientHookWithDimension(HostAbi.HOOK_CLIENT_TICK);
        syncClientOutputs(out);
        if (initialized && agentEnabled && shouldPollControlOnClientTick()) {
            int rc = backend.pollControl(hostFrame.address());
            if (rc < 0) {
                diagRing.warn("POLL_CONTROL_FAIL", "pollControl returned " + rc);
            }
            syncHooksMask();
        }
        if (initialized && agentEnabled) {
            servicePendingAssetReloads();
        }
        if (pollPendingNetS2cNotify()) {
            dispatchClientHookWithDimension(HostAbi.HOOK_NET_S2C);
        }
        drainClientCommands();
        drainNativeDiag();
        publishDiagnostics();
        return out;
    }

    /** Runs one fixed-rate server tick on the server thread. */
    public int onServerTick() {
        return onServerTick(null);
    }

    /** Runs one fixed-rate server tick on the server thread. */
    public int onServerTick(Object server) {
        if (dedicatedServer && !initialized) {
            ensureServerInitialized();
        }
        clearPendingWorldLoadChunkIngest();
        resetPlayerDestroyScopesOnTick();
        long tick = serverTickCount + 1L;
        serverTickCount = tick;
        hostFrame.putLong(HostAbi.HF_SERVER_TICK, tick);
        if (hostFrame.getInt(HostAbi.HF_CLOCK_MODE) != HostAbi.CLOCK_MODE_STEP) {
            hostFrame.putLong(HostAbi.HF_WALL_TIME_NS, System.nanoTime() - startNs);
        }
        syncS2cReadLimitForServer();
        int out = dispatchIfActive(HostAbi.HOOK_SERVER_TICK);
        drainServerCommands();
        if ((activeHooksMask & HostAbi.HOOK_ENTITY_TICK) != 0L) {
            synchronized (eventContextLock) {
                OffHeapRegion frame = this.hostFrame;
                if (frame != null && !shutdownDone) {
                    long prevActor = frame.getLong(HostAbi.HF_COMBAT_LOOT_ACTOR);
                    long prevTarget = frame.getLong(HostAbi.HF_COMBAT_LOOT_TARGET);
                    long prevHash = frame.getLong(HostAbi.HF_COMBAT_LOOT_HASH);
                    long prevPos64 = frame.getLong(HostAbi.HF_COMBAT_LOOT_POS64);
                    byte prevFlags = frame.getByte(HostAbi.HF_COMBAT_LOOT_FLAGS);
                    try {
                        frame.putLong(HostAbi.HF_COMBAT_LOOT_ACTOR, 0L);
                        frame.putLong(HostAbi.HF_COMBAT_LOOT_TARGET, 0L);
                        frame.putLong(HostAbi.HF_COMBAT_LOOT_HASH, 0L);
                        frame.putLong(HostAbi.HF_COMBAT_LOOT_POS64, 0L);
                        frame.putByte(HostAbi.HF_COMBAT_LOOT_FLAGS, (byte) 0);
                        out |= dispatchIfActive(HostAbi.HOOK_ENTITY_TICK);
                    } finally {
                        frame.putLong(HostAbi.HF_COMBAT_LOOT_ACTOR, prevActor);
                        frame.putLong(HostAbi.HF_COMBAT_LOOT_TARGET, prevTarget);
                        frame.putLong(HostAbi.HF_COMBAT_LOOT_HASH, prevHash);
                        frame.putLong(HostAbi.HF_COMBAT_LOOT_POS64, prevPos64);
                        frame.putByte(HostAbi.HF_COMBAT_LOOT_FLAGS, prevFlags);
                    }
                }
            }
            drainServerCommands();
        }
        drainPendingNetC2s();
        if (dedicatedServer) {
            if (initialized && agentEnabled) {
                servicePendingAssetReloads();
            }
            drainNativeDiag();
            publishDiagnostics();
        } else {
            // Drain integrated-server MOD_LOG and diagnostic records promptly; the client
            // thread's onClientTick() publishes any newly recorded host_diag entries.
            drainNativeDiag();
        }
        return out;
    }

    /** Runs the start-of-frame render hook on the client/render thread. */
    public int onFrameBegin() {
        return onFrameBegin(null);
    }

    /** Runs the start-of-frame render hook on the client/render thread. */
    public int onFrameBegin(Object mc) {
        if (mc != null) {
            boolean changed = (this.lastClientInstance != mc);
            this.lastClientInstance = mc;
            if ((changed || !mcFontsAttemptedWithClient) && !dedicatedServer && initialized && backend.isBound() && !shutdownDone) {
                this.mcFontsAttemptedWithClient = true;
                streamMinecraftFontsFromContext(mc, shouldLogMissingAsciiFont(mc));
            }
        }
        flushPendingOldLightingChunkRebuild(mc);
        inputNormalizer.beginFrame();
        long nowFrameNs = System.nanoTime();
        long prevNs = lastFrameBeginNs;
        lastFrameBeginNs = nowFrameNs;
        float dtSec = (prevNs != 0L && nowFrameNs > prevNs)
            ? Math.min(1.0f, (float) ((nowFrameNs - prevNs) * 1.0e-9))
            : 0.0f;
        long frameIdx = frameCount + 1L;
        frameCount = frameIdx;
        hostFrame.putLong(HostAbi.HF_FRAME_INDEX, frameIdx);
        hostFrame.putLong(HostAbi.HF_WALL_TIME_NS, nowFrameNs - startNs);
        hostFrame.putFloat(HostAbi.HF_DT_SEC, dtSec);
        boolean renderActive = isRenderFrameActive() || agentEnabled;
        if (renderActive || (activeHooksMask & HostAbi.HOOK_INPUT) != 0L) {
            flushInputToHostFrame();
        }
        if (renderActive) {
            flushRenderToHostFrame();
        }
        int out = 0;
        if ((activeHooksMask & HostAbi.HOOK_FRAME_BEGIN) != 0L) {
            out = dispatchClientHookWithDimension(HostAbi.HOOK_FRAME_BEGIN);
            syncClientOutputs(out);
        }
        if (pollPendingNetS2cNotify()) {
            dispatchClientHookWithDimension(HostAbi.HOOK_NET_S2C);
        }
        drainClientCommands();
        if (drainNativeDiag() > 0) {
            publishDiagnostics();
        }
        return out;
    }

    /** Runs the post-world 3D render hook on the client/render thread. */
    public int onWorldPost() {
        return onWorldPost(null, null, null, mcVersion);
    }

    /** Runs the post-world 3D render hook on the client/render thread. */
    public int onWorldPost(Object target, Object mv, Object proj, int versionTag) {
        return onWorldPost(true);
    }

    /**
     * Runs the post-world 3D render hook on the client/render thread, optionally skipping
     * {@link #flushRenderToHostFrame()} when the caller just flushed the current camera state.
     */
    public int onWorldPost(boolean flushRender) {
        if ((activeHooksMask & HostAbi.HOOK_WORLD_POST) == 0L) {
            return 0;
        }
        if (flushRender) {
            flushRenderToHostFrame();
        }
        int out = dispatchClientHookWithDimension(HostAbi.HOOK_WORLD_POST);
        syncClientOutputs(out);
        return out;
    }

    /** Runs the 2D HUD render hook on the client/render thread. */
    public int onHud2d(float partialTick) {
        return onHud2d(null, partialTick, mcVersion);
    }

    /** Runs the 2D HUD render hook on the client/render thread. */
    public int onHud2d(Object target, float partialTick, int versionTag) {
        renderFrameSync.setPartialTick(partialTick);
        hostFrame.putFloat(HostAbi.HF_PARTIAL_TICK, partialTick);
        if ((activeHooksMask & HostAbi.HOOK_HUD_2D) == 0L) {
            return 0;
        }
        boolean hudDispatched;
        int out;
        synchronized (eventContextLock) {
            if (clientDimensionSet) {
                hostFrame.putInt(HostAbi.HF_DIMENSION_ID, clientDimensionId);
            }
            hudDispatched = initialized && (activeHooksMask & HostAbi.HOOK_HUD_2D) != 0L;
            out = dispatchIfActive(HostAbi.HOOK_HUD_2D);
        }
        if (hudDispatched) {
            lastHudPollNanos = System.nanoTime();
            hudActive = true;
        }
        syncClientOutputs(out);
        return out;
    }

    /** Runs the end-of-frame render hook on the client/render thread. */
    public int onFrameEnd(Object mc) {
        if ((activeHooksMask & HostAbi.HOOK_FRAME_END) == 0L) {
            return 0;
        }
        int out = dispatchIfActive(HostAbi.HOOK_FRAME_END);
        syncClientOutputs(out);
        return out;
    }

    /** Notifies the runtime and native backend of a framebuffer resize on the client/render thread. */
    public void onResize(Object target, int width, int height) {
        boolean minimized = (width <= 0 || height <= 0);
        framebufferMinimized = minimized;
        if (!minimized) {
            hostFrame.putInt(HostAbi.HF_FB_WIDTH, width);
            hostFrame.putInt(HostAbi.HF_FB_HEIGHT, height);
        }
        if (initialized) {
            backend.onResize(hostFrame.address(), width, height);
            syncHooksMask();
        }
    }

    /**
     * Authoritative single-fire block event entry point gated through {@link WorldEventGate}.
     * Client-side events, passive removals nested inside a player destroy, and duplicate
     * {@code (serverTick, eventKind, playerEntityId, blockPos64)} tuples are dropped cleanly.
     */
    public int onBlockEvent(
        boolean isClientSide,
        boolean fromPassiveRemoval,
        int eventKind,
        long playerEntityId,
        int dimId,
        int x,
        int y,
        int z,
        int face,
        Object blockStateOrBlock,
        int handOrdinal,
        boolean sneaking,
        Object heldStack
    ) {
        return onBlockEvent(
            isClientSide, fromPassiveRemoval, eventKind, playerEntityId, dimId,
            x, y, z, face, blockStateOrBlock, handOrdinal, sneaking, heldStack, 0
        );
    }

    /** Overload of {@link #onBlockEvent} forwarding {@code extraFlags} (such as {@link WorldEventGate#EV_FLAG_CREATIVE}). */
    public int onBlockEvent(
        boolean isClientSide,
        boolean fromPassiveRemoval,
        int eventKind,
        long playerEntityId,
        int dimId,
        int x,
        int y,
        int z,
        int face,
        Object blockStateOrBlock,
        int handOrdinal,
        boolean sneaking,
        Object heldStack,
        int extraFlags
    ) {
        return worldEventGate.fireAt(
            blockEventSink,
            blockDefIdResolver,
            isClientSide,
            fromPassiveRemoval,
            serverTickCount,
            eventKind,
            playerEntityId,
            dimId,
            x,
            y,
            z,
            face,
            blockStateOrBlock,
            handOrdinal,
            sneaking,
            heldStack,
            extraFlags
        );
    }

    /** Authoritative single-fire block event entry point when the caller already holds {@code (defId, stateMeta)}. */
    public int onBlockEvent(
        boolean isClientSide,
        boolean fromPassiveRemoval,
        int eventKind,
        long playerEntityId,
        int dimId,
        long blockPos64,
        int face,
        int defId,
        int stateMeta,
        int handOrdinal,
        boolean sneaking,
        Object heldStack
    ) {
        return onBlockEvent(
            isClientSide, fromPassiveRemoval, eventKind, playerEntityId, dimId,
            blockPos64, face, defId, stateMeta, handOrdinal, sneaking, heldStack, 0
        );
    }

    /** Overload of {@link #onBlockEvent} with explicit {@code (defId, stateMeta)} and {@code extraFlags}. */
    public int onBlockEvent(
        boolean isClientSide,
        boolean fromPassiveRemoval,
        int eventKind,
        long playerEntityId,
        int dimId,
        long blockPos64,
        int face,
        int defId,
        int stateMeta,
        int handOrdinal,
        boolean sneaking,
        Object heldStack,
        int extraFlags
    ) {
        return worldEventGate.fireWithDefId(
            blockEventSink,
            isClientSide,
            fromPassiveRemoval,
            serverTickCount,
            eventKind,
            playerEntityId,
            dimId,
            blockPos64,
            face,
            defId,
            stateMeta,
            handOrdinal,
            sneaking,
            heldStack,
            extraFlags
        );
    }

    /**
     * Discards unread {@code ChunkIngestRing} records immediately before a new world starts loading
     * so stale sections from a prior world never leak while spawn chunks published during
     * {@code loadLevel} remain intact.
     */
    public void onBeforeWorldLoad() {
        discardPendingChunkIngestRecords(true);
        clearPortMirrorRing();
        clearWorldMetaMirror();
        clearAllHandledItemUseOn();
    }

    /** Handles world load and dispatches {@code HOOK_WORLD_LOAD}. */
    public int onWorldLoad(Path newWorldDir) {
        if (dedicatedServer && !initialized) {
            ensureServerInitialized();
        }
        if (newWorldDir != null) {
            Path abs = newWorldDir.toAbsolutePath();
            VersionPolicy.Verdict wv = VersionPolicy.checkWorldLock(abs, this.mcVersion, this.requiredPackHash, diagRing);
            if (!wv.ok()) {
                if (Boolean.getBoolean(VersionPolicy.PROP_ALLOW_WORLD_DOWNGRADE)) {
                    diagRing.warn(wv.code(), "Override active (-D" + VersionPolicy.PROP_ALLOW_WORLD_DOWNGRADE + "=true): " + wv.message());
                } else {
                    diagRing.error(wv.code(), wv.message());
                    throw new IllegalStateException(wv.message());
                }
            }
            Path prevWorldDir = this.worldDir;
            this.worldDir = abs;
            if (prevWorldDir != null && !abs.equals(prevWorldDir)) {
                clearComponentInterns();
            }
            if (backend.isBound()) {
                sendConfig(0L, "world_dir", abs.toString());
            }
        }
        worldEventGate.reset();
        lastBlockBreakSuppressVanillaDrops.set(false);
        resetPlayerDestroyScopesOnTick();
        clearAllHandledItemUseOn();
        if (initialized && backend.isBound() && !shutdownDone) {
            ensureComponentDeltaRing();
            publishComponentDeltaRingIfNeeded();
            if (this.portMirrorRing != null) {
                publishPortMirrorRingIfNeeded();
            }
            if (this.entityMirrorRing != null) {
                publishEntityMirrorRingIfNeeded();
            }
            if (menuMirror.isAllocated()) {
                menuMirror.publishIfNeeded();
            }
            if (menuAction.isAllocated()) {
                menuAction.publishIfNeeded();
            }
            if (playerItemDetails.isAllocated()) {
                playerItemDetails.publishIfNeeded();
            }
            if (menuItemDetails.isAllocated()) {
                menuItemDetails.publishIfNeeded();
            }
            if (redstoneMirror.isAllocated()) {
                redstoneMirror.publishIfNeeded();
            }
            if (redstoneAction.isAllocated()) {
                redstoneAction.publishIfNeeded();
            }
            if (audioMirror.isAllocated()) {
                audioMirror.publishIfNeeded();
            }
            if (audioCmd.isAllocated()) {
                audioCmd.publishIfNeeded();
            }
            if (hudMirror.isAllocated()) {
                hudMirror.publishIfNeeded();
            }
            if (blockChangeMirror.isAllocated()) {
                blockChangeMirror.publishIfNeeded();
            }
            if (worldMetaMirror.isAllocated()) {
                worldMetaMirror.publishIfNeeded();
            }
            if (lodCmd.isAllocated()) {
                lodCmd.publishIfNeeded();
            }
            if (gpuMetaMirror.isAllocated()) {
                gpuMetaMirror.publishIfNeeded();
            }
            if (bulkNetTx.isAllocated()) {
                bulkNetTx.publishIfNeeded();
            }
            if (bulkNetRx.isAllocated()) {
                bulkNetRx.publishIfNeeded();
            }
        }
        // Do not discard unread ChunkIngestRing records at loadLevel completion: spawn chunks
        // published during loadLevel must survive for the first tick (stale records from a prior
        // world are discarded in onBeforeWorldLoad, onServerStop, and onDisconnect). Temporarily
        // hide HF_MAIN_CHUNK_BUF_ADDR across HOOK_WORLD_LOAD so native completion handling does
        // not discard those spawn chunks either.
        int out;
        synchronized (chunkIngestConsumerLock) {
            OffHeapRegion frame = this.hostFrame;
            OffHeapRegion ring;
            long addr = 0L;
            boolean unpublished = false;
            synchronized (chunkIngestLock) {
                this.pendingWorldLoadChunkIngest = false;
                ring = this.chunkIngestRing;
                if (ring != null && frame != null && !shutdownDone) {
                    addr = ring.address();
                    if (addr != 0L && frame.loadLongAcquire(HostAbi.HF_MAIN_CHUNK_BUF_ADDR) == addr) {
                        frame.storeLongRelease(HostAbi.HF_MAIN_CHUNK_BUF_ADDR, 0L);
                        unpublished = true;
                    }
                }
            }
            try {
                out = dispatchIfActive(HostAbi.HOOK_WORLD_LOAD);
            } finally {
                if (unpublished) {
                    synchronized (chunkIngestLock) {
                        if (!shutdownDone && this.chunkIngestRing == ring && this.hostFrame == frame) {
                            frame.storeLongRelease(HostAbi.HF_MAIN_CHUNK_BUF_ADDR, addr);
                        }
                    }
                }
            }
        }
        drainServerCommands();
        return out;
    }

    /** Handles world load using the previously configured {@code worldDir}. */
    public int onWorldLoad(Object server) {
        return onWorldLoad(this.worldDir);
    }

    /** Handles world save and dispatches {@code HOOK_WORLD_SAVE}. */
    public int onWorldSave(Path targetWorldDir) {
        if (dedicatedServer && !initialized) {
            ensureServerInitialized();
        }
        clearPendingWorldLoadChunkIngest();
        Path prev = this.worldDir;
        Path dir = targetWorldDir != null ? targetWorldDir.toAbsolutePath() : prev;
        if (dir != null) {
            this.worldDir = dir;
            if (!dir.equals(prev) && backend.isBound()) {
                sendConfig(0L, "world_dir", dir.toString());
            }
        }
        int out = dispatchIfActive(HostAbi.HOOK_WORLD_SAVE);
        drainServerCommands();
        if (dir != null && Files.isDirectory(dir)) {
            try {
                VersionPolicy.writeWorldLock(dir, this.mcVersion, this.requiredPackHash, activeClotPaths());
            } catch (IOException e) {
                diagRing.warn("WORLD_LOCK_WRITE_FAIL", "Failed writing .marrow/pack.lock.json in " + dir + ": " + e.getMessage());
            }
        }
        return out;
    }

    /** Handles world save using the previously configured {@code worldDir}. */
    public int onWorldSave() {
        return onWorldSave(this.worldDir);
    }

    /** Returns {@code true} while a resource-reload deduplication window is currently open. */
    public boolean isResourceReloadActive() {
        return resourceReloadActive;
    }

    /** Opens a resource-reload deduplication window and invalidates the virtual pack index. */
    public void beginResourceReload() {
        resourceReloadActive = true;
        virtualPack.invalidateIndex();
    }

    /** Closes the resource-reload deduplication window and refreshes streamed fonts. */
    public void endResourceReload() {
        resourceReloadActive = false;
        if (!dedicatedServer && initialized && backend.isBound() && !shutdownDone) {
            Object mc = this.lastClientInstance;
            streamMinecraftFontsFromContext(mc, shouldLogMissingAsciiFont(mc));
        }
    }

    /** Notifies the runtime that a resource reload has finished; delegates to {@link #endResourceReload()}. */
    public void onResourceReloadComplete() {
        endResourceReload();
    }

    /**
     * Flushes and clears {@code world_dir}, world-scoped component intern entries, mirrored local
     * player inventory, and queued local broadcast packets on full server stop (not per-dimension
     * {@link #onWorldUnload()}).
     */
    public void onServerStop() {
        stopServerInternal(true, null, true);
    }

    /**
     * Flushes {@code targetWorldDir} (or the currently active {@code world_dir} when {@code null})
     * once, then clears {@code world_dir} and all world-scoped host state on full server stop.
     */
    public void onServerStop(Path targetWorldDir) {
        stopServerInternal(true, targetWorldDir, true);
    }

    /**
     * Clears {@code world_dir} and all world-scoped host state on full server stop, optionally
     * flushing {@code HOOK_WORLD_SAVE} first when {@code saveAllChunks} did not already save
     * during shutdown.
     */
    public void onServerStop(Path targetWorldDir, boolean flushSave) {
        stopServerInternal(true, targetWorldDir, flushSave);
    }

    /**
     * Flushes and clears {@code world_dir}, world-scoped component intern entries, mirrored local
     * player inventory, and queued local broadcast packets when the client disconnects from a world
     * or remote server.
     */
    public void onDisconnect() {
        this.pendingOldLightingChunkRebuild.set(false);
        stopServerInternal(false, null, true);
    }

    private void flushAndClearWorldDir(Path targetWorldDir, boolean flushSave) {
        Path prev = this.worldDir;
        Path flushDir = targetWorldDir != null ? targetWorldDir.toAbsolutePath() : prev;
        if (flushSave && flushDir != null && initialized && backend.isBound() && !shutdownDone) {
            try {
                onWorldSave(flushDir);
            } catch (Throwable t) {
                rethrowIfVmError(t);
                diagRing.warn("WORLD_SAVE_ON_CLEAR_FAIL",
                    "Failed flushing world save before clearing world_dir: " + t);
            }
        }
        boolean hadDir = this.worldDir != null || prev != null || (flushSave && flushDir != null);
        this.worldDir = null;
        if (hadDir && backend.isBound() && !shutdownDone) {
            sendConfig(0L, "world_dir", "");
        }
    }

    private void stopServerInternal(boolean preservePendingWorldLoadChunks, Path targetWorldDir, boolean flushSave) {
        resetNetC2sDrainSchedule();
        flushAndClearWorldDir(targetWorldDir, flushSave);
        if (publishedSessionState > 0) {
            publishSessionState(false, false);
        }
        lastPublishedWorldProbeJson = null;
        lastPublishedServerStateJson = null;
        lastBlockBreakSuppressVanillaDrops.set(false);
        resetPlayerDestroyScopesOnTick();
        clearAllHandledItemUseOn();
        synchronized (packetArenaLock) {
            localS2cQueue.clear();
            pendingS2cNotify = false;
            lastNotifiedS2cWriteOff = -1L;
            s2cForwardedWriteOff = 0L;
            clearS2cReadLimit();
        }
        clearComponentInterns();
        boolean skipChunkDiscard = false;
        if (preservePendingWorldLoadChunks && this.pendingWorldLoadChunkIngest) {
            synchronized (chunkIngestLock) {
                if (this.pendingWorldLoadChunkIngest) {
                    this.pendingWorldLoadChunkIngest = false;
                    skipChunkDiscard = true;
                }
            }
        }
        if (!skipChunkDiscard) {
            discardPendingChunkIngestRecords(false);
        }
    }

    private void clearPendingWorldLoadChunkIngest() {
        if (this.pendingWorldLoadChunkIngest) {
            synchronized (chunkIngestLock) {
                this.pendingWorldLoadChunkIngest = false;
            }
        }
    }

    private void clearComponentInterns() {
        if (componentBridge != null) {
            componentBridge.clear();
        }
        clearComponentDeltaRing();
        clearPortMirrorRing();
        clearEntityMirrorRing();
        clearPlayerInventory();
        menuMirror.clear();
        menuAction.clear();
        clearItemDetailsRingAndNotify(playerItemDetails);
        clearItemDetailsRingAndNotify(menuItemDetails);
        redstoneMirror.clear();
        redstoneAction.clear();
        audioMirror.clear();
        audioCmd.clear();
        clearHudMirror();
        clearClientRecipesRegion();
        clearRegistryIdsDynamicRegion();
        clearBlockChangeMirror();
        clearWorldMetaMirror();
        lodCmd.clear();
        gpuMetaMirror.clear();
        clearBulkNetRings();
        clearRenderedSectionsRegion();
        emittedRedstone.clear();
        if (this.batchMetaPoisonCarryOver) {
            this.pendingClearBatchMetaPoison = true;
        }
        componentBridgeEpoch.incrementAndGet();
    }

    /** Returns the monotonic epoch incremented whenever {@link #componentBridge()} is cleared. */
    public long componentBridgeEpoch() {
        return componentBridgeEpoch.get();
    }

    /** Drops state scoped to the current dimension when it unloads. */
    public void onWorldUnload() {
        lastBlockBreakSuppressVanillaDrops.set(false);
        resetPlayerDestroyScopesOnTick();
    }

    /** Shuts down the runtime cleanly (idempotent). */
    public synchronized void shutdown() {
        synchronized (assetReloadLock) {
            inFlightAssetReload = null;
            pendingAssetReloadResults.clear();
            clearPendingStagedAssetsLocked();
        }
        clientResourceReloader = null;
        if (shutdownDone) {
            return;
        }
        shutdownDone = true;
        resetNetC2sDrainSchedule();
        this.lastPublishedWorldProbeJson = null;
        this.lastPublishedClientStateJson = null;
        this.lastPublishedServerStateJson = null;
        this.blockEntityLutListener = null;
        this.blockEntityLutBytesScratch = null;
        this.blockEntityLutScratch = null;
        clearOldLightingOwnership();
        this.chunkRebuildListener = null;
        lastBlockBreakSuppressVanillaDrops.set(false);
        resetPlayerDestroyScopesOnTick();
        destroyDropGuard.remove();
        clearAllHandledItemUseOn();
        activeServerCommandActor.remove();
        registeredNetChannels.clear();
        pendingItemActionSnapshot.remove();
        this.lastNativeShaderSyncFrame = Long.MIN_VALUE;
        if (!this.pendingShaderDisable) {
            this.shaderDisableListener = null;
        }
        this.shadowPass121Hook = null;
        if (resourceReloadActive) {
            resourceReloadActive = false;
        }
        virtualPack.clear();
        synchronized (packetArenaLock) {
            hostFrame.storeLongRelease(HostAbi.HF_PACKET_ARENA_ADDR, 0L);
            if (packetArena != null) {
                packetArena.fillZero(HostAbi.PACKET_C2S_OFF, HostAbi.RING_DATA_OFF);
                packetArena.fillZero(HostAbi.PACKET_S2C_OFF, HostAbi.RING_DATA_OFF);
                packetArena = null;
            }
            localS2cQueue.clear();
            pendingS2cNotify = false;
            lastNotifiedS2cWriteOff = -1L;
            s2cForwardedWriteOff = 0L;
        }
        clearComponentDeltaRingOnShutdown();
        clearPortMirrorRingOnShutdown();
        clearEntityMirrorRingOnShutdown();
        clearPlayerInventoryOnShutdown();
        menuMirror.clearOnShutdown();
        menuAction.clearOnShutdown();
        playerItemDetails.clearOnShutdown();
        menuItemDetails.clearOnShutdown();
        redstoneMirror.clearOnShutdown();
        redstoneAction.clearOnShutdown();
        audioMirror.clearOnShutdown();
        audioCmd.clearOnShutdown();
        hudMirror.clearOnShutdown();
        blockChangeMirror.clearOnShutdown();
        worldMetaMirror.clearOnShutdown();
        lodCmd.clearOnShutdown();
        gpuMetaMirror.clearOnShutdown();
        bulkNetTx.clearOnShutdown();
        bulkNetRx.clearOnShutdown();
        renderedSectionsRegion.clearOnShutdown();
        emittedRedstone.clear();
        publishedHostSvcCapsMask = -1L;
        blockFactsRegion.clearOnShutdown();
        blockAppearanceRegion.clearOnShutdown();
        biomeTintsRegion.clearOnShutdown();
        toolTableRegion.clearOnShutdown();
        clientRecipesRegion.clearOnShutdown();
        clientCommandRegion.clearOnShutdown();
        registryIdsStaticRegion.clearOnShutdown();
        registryIdsDynamicRegion.clearOnShutdown();
        clearShaderBlockStatesRegionOnShutdown();
        clearShaderMsfuRegionOnShutdown();
        synchronized (chunkIngestConsumerLock) {
            synchronized (chunkIngestLock) {
                this.pendingWorldLoadChunkIngest = false;
                hostFrame.storeLongRelease(HostAbi.HF_MAIN_CHUNK_BUF_ADDR, 0L);
                if (chunkIngestRing != null) {
                    ChunkIngestBridge.resetRing(chunkIngestRing);
                    chunkIngestRing = null;
                }
            }
        }
        if (initialized) {
            try {
                dispatchIfActive(HostAbi.HOOK_SHUTDOWN);
            } catch (Throwable t) {
                diagRing.error("SHUTDOWN_HOOK_FAIL", "Shutdown hook threw: " + t);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
            }
            initialized = false;
        }
        activeHooksMask = 0L;
        activeCapsMask = 0L;
        warnedUnhandledServerOpcodes = 0L;
        warnedUnhandledClientOpcodes = 0L;
        hudActive = false;
        lastHudPollNanos = 0L;
        framebufferMinimized = false;
        activeScreenOpen = false;
        activeScreenPlayer = 0;
        activeScreenId = 0;
        activeScreenDim = 0;
        activeScreenPos64 = 0L;
        lastClientInstance = null;
        lastInitGlLoaderAddr = 0L;
        mcFontsAttemptedWithClient = false;
        synchronized (fontStreamLock) {
            hasAsciiFontHash = false;
            lastAsciiFontHash = 0L;
            hasNonlatinFontHash = false;
            lastNonlatinFontHash = 0L;
            hasDefaultFontJsonHash = false;
            lastDefaultFontJsonHash = 0L;
            hasIncludeDefaultFontJsonHash = false;
            lastIncludeDefaultFontJsonHash = 0L;
            lastMcJarPathSent = null;
        }
        synchronized (vcatPublishLock) {
            hasPublishedVcat = false;
            lastVcatEntryCount = 0;
            lastVcatHash = 0L;
        }
        if (componentBridge != null) {
            componentBridge.clear();
        }
        if (this.batchMetaPoisonCarryOver) {
            this.pendingClearBatchMetaPoison = true;
        }
        componentBridgeEpoch.incrementAndGet();
        drainNativeDiag();
        if (bridgeInstalled) {
            uninstallFromBridge();
        }
        try {
            backend.shutdown();
        } catch (Throwable t) {
            diagRing.error("BACKEND_SHUTDOWN_FAIL", "Backend shutdown threw: " + t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
        }
        drainNativeDiag();
    }

    /** Dispatches one hook bit directly if the runtime is initialized. */
    public int dispatch(long hookBit) {
        if (hookBit == HostAbi.HOOK_ITEM_ACTION) {
            ItemActionSnapshot snap = pendingItemActionSnapshot.get();
            if (snap != null) {
                pendingItemActionSnapshot.remove();
            }
            synchronized (eventContextLock) {
                OffHeapRegion frame = this.hostFrame;
                if (frame != null && !shutdownDone) {
                    if (snap != null) {
                        applyItemActionSnapshotLocked(frame, snap);
                    } else {
                        clearUntargetedItemActionMailboxLocked(frame);
                    }
                }
                return dispatchCore(hookBit);
            }
        }
        return dispatchCore(hookBit);
    }

    private static final long RENDER_GL_HOOKS_MASK =
        HostAbi.HOOK_FRAME_BEGIN
        | HostAbi.HOOK_TERRAIN_DRAW
        | HostAbi.HOOK_WORLD_SHADOW
        | HostAbi.HOOK_WORLD_GBUFFER
        | HostAbi.HOOK_WORLD_DEFERRED
        | HostAbi.HOOK_WORLD_TRANSLUCENT
        | HostAbi.HOOK_WORLD_RENDER_INSTANCED
        | HostAbi.HOOK_WORLD_POST
        | HostAbi.HOOK_HUD_CACHE
        | HostAbi.HOOK_HUD_2D;

    private volatile Runnable preGlDispatchHook;

    public void setPreGlDispatchHook(Runnable hook) {
        this.preGlDispatchHook = hook;
    }

    private int dispatchCore(long hookBit) {
        boolean serializeIngest = ((hookBit & CHUNK_INGEST_DRAIN_HOOKS) != 0L
                && (chunkIngestRing != null || isTerrainIngestActive()))
            || ((activeCapsMask & HostAbi.CAP_WORLD_READ) != 0L
                && (!isTerrainDrawActive() || hookBit == HostAbi.HOOK_CHUNK_GEN)
                && chunkIngestRing != null
                && (hookBit & RENDER_GL_HOOKS_MASK) == 0L
                && hookBit != HostAbi.HOOK_FRAME_END
                && hookBit != HostAbi.HOOK_SHUTDOWN
                && hookBit != HostAbi.HOOK_INIT
                && hookBit != HostAbi.HOOK_RESIZE
                && hookBit != HostAbi.HOOK_WORLD_SAVE);
        if (serializeIngest) {
            synchronized (chunkIngestConsumerLock) {
                return dispatchCoreLocked(hookBit);
            }
        }
        return dispatchCoreLocked(hookBit);
    }

    private int dispatchCoreLocked(long hookBit) {
        if (!initialized) {
            return 0;
        }
        if ((hookBit & HostAbi.HOOK_DOMAIN_SERVER_MASK) != 0L) {
            syncS2cReadLimitForServer();
        }
        if (componentDeltaPublishPending && hookBit != HostAbi.HOOK_SHUTDOWN) {
            publishComponentDeltaRingIfNeeded();
        }
        if (portMirrorPublishPending && hookBit != HostAbi.HOOK_SHUTDOWN) {
            publishPortMirrorRingIfNeeded();
        }
        if (entityMirrorPublishPending && hookBit != HostAbi.HOOK_SHUTDOWN) {
            publishEntityMirrorRingIfNeeded();
        }
        if (menuMirror.isPublishPending() && hookBit != HostAbi.HOOK_SHUTDOWN) {
            menuMirror.publishIfNeeded();
        }
        if (menuAction.isPublishPending() && hookBit != HostAbi.HOOK_SHUTDOWN) {
            menuAction.publishIfNeeded();
        }
        if (playerItemDetails.isPublishPending() && hookBit != HostAbi.HOOK_SHUTDOWN) {
            playerItemDetails.publishIfNeeded();
        }
        if (menuItemDetails.isPublishPending() && hookBit != HostAbi.HOOK_SHUTDOWN) {
            menuItemDetails.publishIfNeeded();
        }
        if (redstoneMirror.isPublishPending() && hookBit != HostAbi.HOOK_SHUTDOWN) {
            redstoneMirror.publishIfNeeded();
        }
        if (redstoneAction.isPublishPending() && hookBit != HostAbi.HOOK_SHUTDOWN) {
            redstoneAction.publishIfNeeded();
        }
        if (audioMirror.isPublishPending() && hookBit != HostAbi.HOOK_SHUTDOWN) {
            audioMirror.publishIfNeeded();
        }
        if (audioCmd.isPublishPending() && hookBit != HostAbi.HOOK_SHUTDOWN) {
            audioCmd.publishIfNeeded();
        }
        if (hudMirror.isPublishPending() && hookBit != HostAbi.HOOK_SHUTDOWN) {
            hudMirror.publishIfNeeded();
        }
        if (blockChangeMirror.isPublishPending() && hookBit != HostAbi.HOOK_SHUTDOWN) {
            blockChangeMirror.publishIfNeeded();
        }
        if (worldMetaMirror.isPublishPending() && hookBit != HostAbi.HOOK_SHUTDOWN) {
            worldMetaMirror.publishIfNeeded();
        }
        if (lodCmd.isPublishPending() && hookBit != HostAbi.HOOK_SHUTDOWN) {
            lodCmd.publishIfNeeded();
        }
        if (gpuMetaMirror.isPublishPending() && hookBit != HostAbi.HOOK_SHUTDOWN) {
            gpuMetaMirror.publishIfNeeded();
        }
        if (bulkNetTx.isPublishPending() && hookBit != HostAbi.HOOK_SHUTDOWN) {
            bulkNetTx.publishIfNeeded();
        }
        if (bulkNetRx.isPublishPending() && hookBit != HostAbi.HOOK_SHUTDOWN) {
            bulkNetRx.publishIfNeeded();
        }
        if (hookBit == HostAbi.HOOK_WORLD_GBUFFER) {
            worldGbufferDispatchedThisFrame = true;
        }
        Runnable preGl = this.preGlDispatchHook;
        if (preGl != null && (hookBit & RENDER_GL_HOOKS_MASK) != 0L) {
            preGl.run();
        }
        int out = backend.dispatch(hostFrame.address(), hookBit);
        if (out < 0) {
            int trap = backend.lastTrap();
            if (trap != 0) {
                diagRing.error(
                    "NATIVE_TRAP",
                    "Mod trap during hook=0x" + Long.toHexString(hookBit) + " trapCode=" + trap
                );
            }
        }
        syncHooksMask();
        return out;
    }

    /** Dispatches {@code hookBit} only when set in {@code activeHooksMask}. */
    public int dispatchIfActive(long hookBit) {
        if (hookBit == HostAbi.HOOK_REGISTER_CONTENT) {
            ensureContentLoaded();
            if (dedicatedServer && !initialized) {
                ensureServerInitialized();
            }
        }
        if ((activeHooksMask & hookBit) == 0L) {
            if (hookBit == HostAbi.HOOK_ITEM_ACTION) {
                pendingItemActionSnapshot.remove();
            }
            return 0;
        }
        return dispatch(hookBit);
    }

    /**
     * Dispatches {@link HostAbi#HOOK_COMMAND_EXEC} after stripping an optional leading {@code '/'},
     * clamping the UTF-8 payload to {@link HostAbi#STATUS_MAX_BYTES} on a complete codepoint
     * boundary, populating {@code HF_COMBAT_LOOT_ACTOR}, {@code HF_COMBAT_LOOT_HASH},
     * {@code HF_COMBAT_LOOT_FLAGS} (the permission level), {@code HF_STATUS_LEN}, and {@code HF_STATUS_DATA},
     * restoring the mailbox in {@code finally}, and draining server commands. Sender, level, and text share one
     * mailbox under {@code eventContextLock}, so a command can never run with the rights of another one.
     *
     * @param senderEntityId the sending entity, or {@code 0} for the console and command blocks
     * @param permissionLevel the sender's vanilla permission level, {@code 0} for everyone to {@code 4} for owners
     * @return {@code true} when {@link HostAbi#OUT_CANCEL_EVENT} is set on the dispatch output
     */
    public boolean dispatchCommandExec(long senderEntityId, int permissionLevel, String rawCommand) {
        return (dispatchCommandExecRaw(senderEntityId, permissionLevel, rawCommand) & HostAbi.OUT_CANCEL_EVENT) != 0;
    }

    int dispatchCommandExecRaw(long senderEntityId, int permissionLevel, String rawCommand) {
        if (shutdownDone) {
            return 0;
        }
        if (dedicatedServer && !initialized) {
            ensureServerInitialized();
        }
        String text = rawCommand != null ? rawCommand : "";
        if (!text.isEmpty() && text.charAt(0) == '/') {
            text = text.substring(1);
        }
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        int n = clampUtf8Boundary(utf8, (int) HostAbi.STATUS_MAX_BYTES);
        long cmdHash = Xxh64.hash(utf8, 0, n, 0L);
        int out;
        synchronized (eventContextLock) {
            OffHeapRegion frame = this.hostFrame;
            if (frame == null) {
                return 0;
            }
            long prevActor = frame.getLong(HostAbi.HF_COMBAT_LOOT_ACTOR);
            long prevHash = frame.getLong(HostAbi.HF_COMBAT_LOOT_HASH);
            byte prevFlags = frame.getByte(HostAbi.HF_COMBAT_LOOT_FLAGS);
            try {
                frame.putLong(HostAbi.HF_COMBAT_LOOT_ACTOR, senderEntityId);
                frame.putLong(HostAbi.HF_COMBAT_LOOT_HASH, cmdHash);
                frame.putByte(HostAbi.HF_COMBAT_LOOT_FLAGS, (byte) permissionLevel);
                frame.putInt(HostAbi.HF_STATUS_LEN, n);
                if (n > 0) {
                    frame.putBytes(HostAbi.HF_STATUS_DATA, utf8, 0, n);
                }
                out = dispatchIfActive(HostAbi.HOOK_COMMAND_EXEC);
            } finally {
                frame.putInt(HostAbi.HF_STATUS_LEN, 0);
                frame.putByte(HostAbi.HF_COMBAT_LOOT_FLAGS, prevFlags);
                frame.putLong(HostAbi.HF_COMBAT_LOOT_HASH, prevHash);
                frame.putLong(HostAbi.HF_COMBAT_LOOT_ACTOR, prevActor);
            }
        }
        drainServerCommandsForActor(senderEntityId);
        return out;
    }

    /**
     * Suppresses {@link #dispatchClientCommand(String)} on the calling thread while a mod-issued
     * {@code Ui.send_chat("/...")} call runs {@code ClientPacketListener.sendCommand(String)}.
     * Always pair with {@link #exitClientCommandSuppress()} in a {@code finally} block.
     */
    public void enterClientCommandSuppress() {
        clientCommandGuard.get()[0]++;
    }

    /** Leaves a {@link #enterClientCommandSuppress()} scope on the calling thread. */
    public void exitClientCommandSuppress() {
        int[] depth = clientCommandGuard.get();
        if (depth[0] > 0) {
            depth[0]--;
        }
    }

    /**
     * Dispatches client-only {@link HostAbi#HOOK_CLIENT_COMMAND} before a player-typed command is
     * sent to the server. Expects {@code command} without the leading {@code '/'} (matching
     * {@code ClientPacketListener.sendCommand(String)}), so a double-slash command such as
     * {@code //set} keeps its second {@code '/'}.
     *
     * <p>Uses a dedicated off-heap mailbox published under {@value #CFG_CLIENT_COMMAND_REGION}
     * instead of {@code HF_STATUS_LEN}/{@code HF_STATUS_DATA} or {@code HF_COMBAT_LOOT_*}, so
     * concurrent server {@link #dispatchCommandExec} and client {@code dispatchClientCommand} calls
     * in singleplayer never overwrite each other. Returns {@code false} immediately on dedicated
     * servers, when no mod subscribes to {@link HostAbi#HOOK_CLIENT_COMMAND}, when {@code command}
     * is empty, or on same-thread re-entry / {@link #enterClientCommandSuppress()}.
     *
     * @return {@code true} when a subscribed mod cancelled the command ({@link HostAbi#OUT_CANCEL_EVENT})
     */
    public boolean dispatchClientCommand(String command) {
        int out = dispatchClientCommandRaw(command);
        return out > 0 && (out & HostAbi.OUT_CANCEL_EVENT) != 0;
    }

    int dispatchClientCommandRaw(String command) {
        if (shutdownDone || dedicatedServer || !initialized || command == null || command.isEmpty()
            || (activeHooksMask & HostAbi.HOOK_CLIENT_COMMAND) == 0L) {
            return 0;
        }
        int[] depth = clientCommandGuard.get();
        if (depth[0] > 0) {
            return 0;
        }
        byte[] utf8 = command.getBytes(StandardCharsets.UTF_8);
        int n = clampUtf8Boundary(utf8, (int) HostAbi.STATUS_MAX_BYTES);
        if (n <= 0) {
            return 0;
        }
        depth[0]++;
        try {
            synchronized (eventContextLock) {
                if (shutdownDone || !initialized || this.hostFrame == null
                    || (activeHooksMask & HostAbi.HOOK_CLIENT_COMMAND) == 0L) {
                    return 0;
                }
                OffHeapRegion mailbox = ensureClientCommandRegion();
                if (mailbox == null) {
                    return 0;
                }
                int prevLen = Math.max(0, Math.min(mailbox.getInt(0L), (int) HostAbi.STATUS_MAX_BYTES));
                byte[] prevBytes = null;
                if (prevLen > 0) {
                    prevBytes = new byte[prevLen];
                    mailbox.getBytes(4L, prevBytes, 0, prevLen);
                }
                try {
                    mailbox.putBytes(4L, utf8, 0, n);
                    if (prevLen > n) {
                        mailbox.fillZero(4L + n, prevLen - n);
                    }
                    backend.releaseFence();
                    mailbox.putInt(0L, n);
                    backend.releaseFence();
                    if (clientDimensionSet) {
                        hostFrame.putInt(HostAbi.HF_DIMENSION_ID, clientDimensionId);
                    }
                    return dispatchIfActive(HostAbi.HOOK_CLIENT_COMMAND);
                } finally {
                    if (prevBytes != null) {
                        mailbox.putBytes(4L, prevBytes, 0, prevLen);
                        if (n > prevLen) {
                            mailbox.fillZero(4L + prevLen, n - prevLen);
                        }
                        backend.releaseFence();
                        mailbox.putInt(0L, prevLen);
                    } else {
                        mailbox.putInt(0L, 0);
                        mailbox.fillZero(4L, n);
                    }
                    backend.releaseFence();
                }
            }
        } finally {
            depth[0]--;
        }
    }

    private OffHeapRegion ensureClientCommandRegion() {
        OffHeapRegion existing = clientCommandRegion.current();
        if (existing != null) {
            return existing;
        }
        if (!clientCommandRegion.publish(
            new byte[CLIENT_COMMAND_MAILBOX_BYTES],
            CLIENT_COMMAND_MAILBOX_BYTES,
            CLIENT_COMMAND_MAILBOX_BYTES
        )) {
            return null;
        }
        return clientCommandRegion.current();
    }

    OffHeapRegion clientCommandRegionForTest() {
        return clientCommandRegion.current();
    }

    /**
     * Dispatches {@link HostAbi#HOOK_COMBAT_DAMAGE} under {@code eventContextLock} after populating
     * the combat/loot mailbox header ({@code HF_COMBAT_LOOT_ACTOR}, {@code HF_COMBAT_LOOT_TARGET},
     * {@code HF_COMBAT_LOOT_HASH}, {@code HF_COMBAT_LOOT_IN_AMT}, {@code HF_COMBAT_LOOT_OUT_AMT},
     * and the single-byte {@code HF_COMBAT_LOOT_FLAGS} field at {@code 0x56A} so adjacent
     * {@code drop_count} and {@code ticks_held} bytes stay intact), then drains server commands
     * outside the lock.
     *
     * @return {@code true} when {@link HostAbi#OUT_CANCEL_EVENT} is set on the dispatch output
     */
    public boolean dispatchCombatDamage(
        long attackerId,
        long victimId,
        long weaponHash,
        float amount,
        int flags
    ) {
        return (dispatchCombatDamageRaw(attackerId, victimId, weaponHash, amount, flags)
            & HostAbi.OUT_CANCEL_EVENT) != 0;
    }

    int dispatchCombatDamageRaw(
        long attackerId,
        long victimId,
        long weaponHash,
        float amount,
        int flags
    ) {
        if (shutdownDone) {
            return 0;
        }
        if (dedicatedServer && !initialized) {
            ensureServerInitialized();
        }
        float safeAmount = Float.isFinite(amount) ? amount : 0.0f;
        int out;
        synchronized (eventContextLock) {
            OffHeapRegion frame = this.hostFrame;
            if (frame == null) {
                return 0;
            }
            try {
                frame.putLong(HostAbi.HF_COMBAT_LOOT_ACTOR, attackerId);
                frame.putLong(HostAbi.HF_COMBAT_LOOT_TARGET, victimId);
                frame.putLong(HostAbi.HF_COMBAT_LOOT_HASH, weaponHash);
                frame.putFloat(HostAbi.HF_COMBAT_LOOT_IN_AMT, safeAmount);
                frame.putFloat(HostAbi.HF_COMBAT_LOOT_OUT_AMT, safeAmount);
                frame.putByte(HostAbi.HF_COMBAT_LOOT_FLAGS, (byte) (flags & 0xFF));
                out = dispatchIfActive(HostAbi.HOOK_COMBAT_DAMAGE);
            } finally {
                frame.putLong(HostAbi.HF_COMBAT_LOOT_ACTOR, 0L);
                frame.putLong(HostAbi.HF_COMBAT_LOOT_TARGET, 0L);
            }
        }
        drainServerCommandsForActor(attackerId);
        return out;
    }

    /**
     * Dispatches a cancellable player-uses-entity interaction on {@link HostAbi#HOOK_ITEM_ACTION}
     * with {@link #EV_FLAG_ENTITY_INTERACT} set in {@code HF_INTERACT_FLAGS}, populating
     * {@code HF_COMBAT_LOOT_ACTOR} (player), {@code HF_COMBAT_LOOT_TARGET} (entity),
     * {@code HF_COMBAT_LOOT_HASH} (held item), {@code HF_COMBAT_LOOT_POS64} (entity block pos),
     * {@code HF_DIMENSION_ID}, and {@code HF_TARGET_BLOCK_ID} (entity {@code defId}).
     *
     * @return {@code true} when {@link HostAbi#OUT_CANCEL_EVENT} or
     *     {@link HostAbi#OUT_CANCEL_INTERACT} is set on the dispatch output
     */
    public boolean dispatchEntityInteract(
        long playerEntityId,
        long targetEntityId,
        int dimId,
        long pos64,
        int handOrdinal,
        boolean sneaking,
        long heldItemHash,
        int entityDefId
    ) {
        int out = dispatchEntityInteractRaw(
            playerEntityId, targetEntityId, dimId, pos64, handOrdinal, sneaking, heldItemHash, entityDefId
        );
        return (out & (HostAbi.OUT_CANCEL_EVENT | HostAbi.OUT_CANCEL_INTERACT)) != 0;
    }

    int dispatchEntityInteractRaw(
        long playerEntityId,
        long targetEntityId,
        int dimId,
        long pos64,
        int handOrdinal,
        boolean sneaking,
        long heldItemHash,
        int entityDefId
    ) {
        if (shutdownDone) {
            return 0;
        }
        if (dedicatedServer && !initialized) {
            ensureServerInitialized();
        }
        if ((activeHooksMask & HostAbi.HOOK_ITEM_ACTION) == 0L) {
            return 0;
        }
        int interactFlags = EV_FLAG_ENTITY_INTERACT
            | (sneaking ? WorldEventGate.EV_FLAG_SNEAKING : 0)
            | ((handOrdinal & 1) != 0 ? WorldEventGate.EV_FLAG_OFFHAND : 0);
        int out;
        synchronized (eventContextLock) {
            OffHeapRegion frame = this.hostFrame;
            if (frame == null || shutdownDone) {
                return 0;
            }
            int prevDim = frame.getInt(HostAbi.HF_DIMENSION_ID);
            int prevTargetBlock = frame.getInt(HostAbi.HF_TARGET_BLOCK_ID);
            int prevFlags = frame.getInt(HostAbi.HF_INTERACT_FLAGS);
            int prevFace = frame.getInt(HostAbi.HF_CLICKED_FACE);
            try {
                frame.putLong(HostAbi.HF_COMBAT_LOOT_ACTOR, playerEntityId);
                frame.putLong(HostAbi.HF_COMBAT_LOOT_TARGET, targetEntityId);
                frame.putLong(HostAbi.HF_COMBAT_LOOT_HASH, heldItemHash);
                frame.putLong(HostAbi.HF_COMBAT_LOOT_POS64, pos64);
                frame.putInt(HostAbi.HF_DIMENSION_ID, dimId);
                frame.putInt(HostAbi.HF_TARGET_BLOCK_ID, entityDefId);
                frame.putInt(HostAbi.HF_CLICKED_FACE, -1);
                frame.putInt(HostAbi.HF_INTERACT_FLAGS, interactFlags);
                out = dispatchCore(HostAbi.HOOK_ITEM_ACTION);
            } finally {
                frame.putLong(HostAbi.HF_COMBAT_LOOT_ACTOR, 0L);
                frame.putLong(HostAbi.HF_COMBAT_LOOT_TARGET, 0L);
                frame.putLong(HostAbi.HF_COMBAT_LOOT_HASH, 0L);
                frame.putLong(HostAbi.HF_COMBAT_LOOT_POS64, 0L);
                frame.putInt(HostAbi.HF_DIMENSION_ID, prevDim);
                frame.putInt(HostAbi.HF_TARGET_BLOCK_ID, prevTargetBlock);
                frame.putInt(HostAbi.HF_CLICKED_FACE, prevFace);
                frame.putInt(HostAbi.HF_INTERACT_FLAGS, prevFlags);
            }
        }
        drainServerCommandsForActor(playerEntityId);
        return out;
    }

    /**
     * Dispatches an authoritative server-side {@link HostAbi#HOOK_CHUNK_LOAD} or
     * {@link HostAbi#HOOK_CHUNK_UNLOAD} event with an {@link HostAbi#EV_CHUNK_LOAD} /
     * {@link HostAbi#EV_CHUNK_UNLOAD} record ({@code a=cx, b=cz, c=dimId}) on the server event ring.
     */
    public void onChunkLoadEvent(int dimId, int cx, int cz, boolean loaded) {
        if (shutdownDone || !initialized) {
            return;
        }
        long hookBit = loaded ? HostAbi.HOOK_CHUNK_LOAD : HostAbi.HOOK_CHUNK_UNLOAD;
        if ((activeHooksMask & hookBit) == 0L) {
            return;
        }
        int evKind = loaded ? HostAbi.EV_CHUNK_LOAD : HostAbi.EV_CHUNK_UNLOAD;
        byte[] rec = new byte[serverEventScratch.length];
        encodeEventRecord(rec, 0, evKind, 0, cx, cz, dimId);
        synchronized (eventContextLock) {
            OffHeapRegion frame = this.hostFrame;
            if (frame == null || shutdownDone) {
                return;
            }
            if (!tryPushEventRing(false, rec, 0, rec.length)) {
                diagRing.warn(
                    "SERVER_EVENT_RING_FULL",
                    "Dropped chunk event kind=" + evKind + " dim=" + dimId + " cx=" + cx + " cz=" + cz
                );
                return;
            }
            int prevDim = frame.getInt(HostAbi.HF_DIMENSION_ID);
            boolean prevActive = serverDimensionDispatchActive;
            serverDimensionId = dimId;
            serverDimensionDispatchActive = true;
            try {
                frame.putInt(HostAbi.HF_DIMENSION_ID, dimId);
                if (loaded) {
                    dispatchIfActive(HostAbi.HOOK_CHUNK_LOAD);
                } else {
                    dispatchIfActive(HostAbi.HOOK_CHUNK_UNLOAD);
                }
            } finally {
                serverDimensionDispatchActive = prevActive;
                frame.putInt(HostAbi.HF_DIMENSION_ID, prevDim);
            }
        }
        drainServerCommands();
    }

    /**
     * Dispatches an authoritative server-side {@link HostAbi#HOOK_CHUNK_GEN} event for a newly
     * promoted chunk column, packing {@code (cx, cz)} into the low and high 32-bit halves of
     * {@link HostAbi#HF_COMBAT_LOOT_POS64} and setting {@link HostAbi#HF_DIMENSION_ID}.
     *
     * @return {@code HostAbi.OUT_*} flags returned by native dispatch, or {@code 0} when skipped.
     */
    public int dispatchChunkGen(int dimId, int cx, int cz) {
        if (shutdownDone || !initialized || (activeHooksMask & HostAbi.HOOK_CHUNK_GEN) == 0L) {
            return 0;
        }
        long packedChunkPos = (cx & 0xFFFF_FFFFL) | ((cz & 0xFFFF_FFFFL) << 32);
        int out;
        synchronized (eventContextLock) {
            OffHeapRegion frame = this.hostFrame;
            if (frame == null || shutdownDone) {
                return 0;
            }
            int prevDim = frame.getInt(HostAbi.HF_DIMENSION_ID);
            long prevPos64 = frame.getLong(HostAbi.HF_COMBAT_LOOT_POS64);
            boolean prevActive = serverDimensionDispatchActive;
            serverDimensionId = dimId;
            serverDimensionDispatchActive = true;
            try {
                frame.putInt(HostAbi.HF_DIMENSION_ID, dimId);
                frame.putLong(HostAbi.HF_COMBAT_LOOT_POS64, packedChunkPos);
                out = dispatchIfActive(HostAbi.HOOK_CHUNK_GEN);
            } finally {
                serverDimensionDispatchActive = prevActive;
                frame.putLong(HostAbi.HF_COMBAT_LOOT_POS64, prevPos64);
                frame.putInt(HostAbi.HF_DIMENSION_ID, prevDim);
            }
        }
        drainServerCommands();
        return out;
    }

    /**
     * Dispatches a cancellable server-side held-item use ({@code useOn} block or {@code use} in air)
     * on {@link HostAbi#HOOK_ITEM_ACTION}, populating the combat/loot mailbox and {@code HF_HELD_STACK}.
     *
     * @return {@code true} when a mod sets {@link HostAbi#OUT_CANCEL_EVENT} or
     *     {@link HostAbi#OUT_CANCEL_INTERACT}
     */
    public boolean dispatchItemAction(
        long playerEntityId,
        int dimId,
        int x,
        int y,
        int z,
        int face,
        int blockStateId,
        int handOrdinal,
        boolean sneaking,
        long heldItemHash,
        int count,
        Object heldStack,
        boolean inAir
    ) {
        return dispatchItemAction(
            playerEntityId, dimId, x, y, z, face, blockStateId,
            handOrdinal, sneaking, heldItemHash, count, heldStack, inAir, false
        );
    }

    /**
     * Dispatches {@link HostAbi#HOOK_ITEM_ACTION} including the player's creative-mode flag
     * ({@link WorldEventGate#EV_FLAG_CREATIVE}) so mods do not consume items in Creative mode.
     */
    public boolean dispatchItemAction(
        long playerEntityId,
        int dimId,
        int x,
        int y,
        int z,
        int face,
        int blockStateId,
        int handOrdinal,
        boolean sneaking,
        long heldItemHash,
        int count,
        Object heldStack,
        boolean inAir,
        boolean creative
    ) {
        return dispatchItemAction(
            playerEntityId, dimId, x, y, z, face, blockStateId,
            handOrdinal, sneaking, heldItemHash, count, heldStack, inAir, creative, 0L
        );
    }

    /**
     * Dispatches {@link HostAbi#HOOK_ITEM_ACTION} including the player's creative-mode flag and
     * the clicked block's XXH64 registry-ID hash ({@code targetBlockHash}, stored in
     * {@link HostAbi#HF_COMBAT_LOOT_TARGET} for block-targeted {@code useOn} calls and restored in
     * {@code finally}).
     */
    public boolean dispatchItemAction(
        long playerEntityId,
        int dimId,
        int x,
        int y,
        int z,
        int face,
        int blockStateId,
        int handOrdinal,
        boolean sneaking,
        long heldItemHash,
        int count,
        Object heldStack,
        boolean inAir,
        boolean creative,
        long targetBlockHash
    ) {
        if (shutdownDone) {
            return false;
        }
        if (dedicatedServer && !initialized) {
            ensureServerInitialized();
        }
        if ((activeHooksMask & HostAbi.HOOK_ITEM_ACTION) == 0L) {
            return false;
        }
        int interactFlags = (sneaking ? WorldEventGate.EV_FLAG_SNEAKING : 0)
            | ((handOrdinal & 1) != 0 ? WorldEventGate.EV_FLAG_OFFHAND : 0)
            | (creative ? WorldEventGate.EV_FLAG_CREATIVE : 0);
        int metaId = resolveHeldStackMeta(heldStack);
        long pos64 = inAir ? 0L : WorldEventGate.packBlockPos(x, y, z);
        int clampedFace = (!inAir && face >= 0 && face <= 5) ? face : -1;
        int out;
        synchronized (eventContextLock) {
            OffHeapRegion frame = this.hostFrame;
            if (frame == null || shutdownDone) {
                return false;
            }
            int prevDim = frame.getInt(HostAbi.HF_DIMENSION_ID);
            int prevTargetBlock = frame.getInt(HostAbi.HF_TARGET_BLOCK_ID);
            byte prevTargetFace = frame.getByte(HostAbi.HF_TARGET_BLOCK_FACE);
            int prevFace = frame.getInt(HostAbi.HF_CLICKED_FACE);
            int prevFlags = frame.getInt(HostAbi.HF_INTERACT_FLAGS);
            long prevTargetHash = frame.getLong(HostAbi.HF_COMBAT_LOOT_TARGET);
            long prevHeldHash = frame.getLong(HostAbi.HF_HELD_STACK);
            int prevHeldCount = frame.getInt(HostAbi.HF_HELD_STACK + 8L);
            int prevHeldMeta = frame.getInt(HostAbi.HF_HELD_STACK + 12L);
            try {
                frame.putInt(HostAbi.HF_DIMENSION_ID, dimId);
                frame.putInt(HostAbi.HF_TARGET_BLOCK_ID, inAir ? 0 : blockStateId);
                frame.putByte(HostAbi.HF_TARGET_BLOCK_FACE, inAir ? (byte) 255 : (byte) (clampedFace & 0xFF));
                writeUseOnTarget(
                    playerEntityId, heldItemHash, pos64, clampedFace, interactFlags, count, metaId,
                    inAir ? 0L : targetBlockHash
                );
                out = dispatchIfActive(HostAbi.HOOK_ITEM_ACTION);
            } finally {
                pendingItemActionSnapshot.remove();
                clearUntargetedItemActionMailboxLocked(frame);
                frame.putLong(HostAbi.HF_COMBAT_LOOT_TARGET, prevTargetHash);
                frame.putInt(HostAbi.HF_DIMENSION_ID, prevDim);
                frame.putInt(HostAbi.HF_TARGET_BLOCK_ID, prevTargetBlock);
                frame.putByte(HostAbi.HF_TARGET_BLOCK_FACE, prevTargetFace);
                frame.putInt(HostAbi.HF_CLICKED_FACE, prevFace);
                frame.putInt(HostAbi.HF_INTERACT_FLAGS, prevFlags);
                frame.putLong(HostAbi.HF_HELD_STACK, prevHeldHash);
                frame.putInt(HostAbi.HF_HELD_STACK + 8L, prevHeldCount);
                frame.putInt(HostAbi.HF_HELD_STACK + 12L, prevHeldMeta);
            }
        }
        drainServerCommandsForActor(playerEntityId);
        return (out & (HostAbi.OUT_CANCEL_EVENT | HostAbi.OUT_CANCEL_INTERACT)) != 0;
    }

    private static final class ItemActionSnapshot {
        final long actorId;
        final long itemHash;
        final long pos64;
        final int face;
        final int interactFlags;
        final int count;
        final int metaId;
        final long targetBlockHash;

        ItemActionSnapshot(
            long actorId, long itemHash, long pos64, int face, int interactFlags, int count, int metaId,
            long targetBlockHash
        ) {
            this.actorId = actorId;
            this.itemHash = itemHash;
            this.pos64 = pos64;
            this.face = face;
            this.interactFlags = interactFlags;
            this.count = count;
            this.metaId = metaId;
            this.targetBlockHash = targetBlockHash;
        }
    }

    /**
     * Stages a {@link ProxyItemFactory.UseOnTarget} snapshot on the calling thread; it is copied
     * into {@code HostFrame} under {@code eventContextLock} immediately before
     * {@link HostAbi#HOOK_ITEM_ACTION} dispatches so concurrent item hooks cannot clear each other.
     */
    void writeUseOnTarget(
        long actorId,
        long itemHash,
        long pos64,
        int face,
        int interactFlags,
        int count,
        int metaId
    ) {
        writeUseOnTarget(actorId, itemHash, pos64, face, interactFlags, count, metaId, 0L);
    }

    void writeUseOnTarget(
        long actorId,
        long itemHash,
        long pos64,
        int face,
        int interactFlags,
        int count,
        int metaId,
        long targetBlockHash
    ) {
        if (shutdownDone) {
            pendingItemActionSnapshot.remove();
            return;
        }
        int clampedFace = (face >= 0 && face <= 5) ? face : -1;
        int clampedFlags = interactFlags & (WorldEventGate.EV_FLAG_SNEAKING | WorldEventGate.EV_FLAG_OFFHAND | WorldEventGate.EV_FLAG_CREATIVE);
        pendingItemActionSnapshot.set(new ItemActionSnapshot(
            actorId, itemHash, pos64, clampedFace, clampedFlags, Math.max(0, count), metaId, targetBlockHash
        ));
    }

    /**
     * Stages an untargeted item-action snapshot with zero interaction flags right before
     * {@link HostAbi#HOOK_ITEM_ACTION}.
     */
    void writeUntargetedItemAction(long actorId, long itemHash, int count, int metaId) {
        writeUntargetedItemAction(actorId, itemHash, 0, count, metaId);
    }

    /**
     * Stages an untargeted item-action snapshot right before {@link HostAbi#HOOK_ITEM_ACTION},
     * clearing stale block-hit fields ({@code pos64}, {@code clickedFace}) while forwarding masked
     * {@code interactFlags} ({@code sneaking} and {@code offhand}).
     */
    void writeUntargetedItemAction(long actorId, long itemHash, int interactFlags, int count, int metaId) {
        writeUseOnTarget(actorId, itemHash, 0L, -1, interactFlags, count, metaId);
    }

    private static void applyItemActionSnapshotLocked(OffHeapRegion frame, ItemActionSnapshot snap) {
        frame.putLong(HostAbi.HF_COMBAT_LOOT_ACTOR, snap.actorId);
        frame.putLong(HostAbi.HF_COMBAT_LOOT_TARGET, snap.targetBlockHash);
        frame.putLong(HostAbi.HF_COMBAT_LOOT_HASH, snap.itemHash);
        frame.putLong(HostAbi.HF_COMBAT_LOOT_POS64, snap.pos64);
        frame.putInt(HostAbi.HF_CLICKED_FACE, snap.face);
        frame.putInt(HostAbi.HF_INTERACT_FLAGS, snap.interactFlags);
        frame.putLong(HostAbi.HF_HELD_STACK, snap.itemHash);
        frame.putInt(HostAbi.HF_HELD_STACK + 8L, snap.count);
        frame.putInt(HostAbi.HF_HELD_STACK + 12L, snap.metaId);
    }

    private static void clearUntargetedItemActionMailboxLocked(OffHeapRegion frame) {
        frame.putLong(HostAbi.HF_COMBAT_LOOT_ACTOR, 0L);
        frame.putLong(HostAbi.HF_COMBAT_LOOT_TARGET, 0L);
        frame.putLong(HostAbi.HF_COMBAT_LOOT_HASH, 0L);
        frame.putLong(HostAbi.HF_COMBAT_LOOT_POS64, 0L);
        frame.putInt(HostAbi.HF_CLICKED_FACE, -1);
        frame.putInt(HostAbi.HF_INTERACT_FLAGS, 0);
        frame.putLong(HostAbi.HF_HELD_STACK, 0L);
        frame.putInt(HostAbi.HF_HELD_STACK + 8L, 0);
        frame.putInt(HostAbi.HF_HELD_STACK + 12L, ComponentInternBridge.META_ID_EMPTY);
    }

    /** Returns the largest byte prefix length {@code <= maxLen} ending on a complete UTF-8 codepoint boundary. */
    static int clampUtf8Boundary(byte[] bytes, int maxLen) {
        if (bytes == null || bytes.length == 0 || maxLen <= 0) {
            return 0;
        }
        if (bytes.length <= maxLen) {
            return bytes.length;
        }
        int end = maxLen;
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
            end--;
        }
        return end;
    }

    /** Pushes a 16-byte client-domain event record into {@code rings.clientEvent} (client thread only). */
    public boolean pushClientEvent(int kind, int mods, int a, int b, int c) {
        byte[] rec = new byte[(int) HostAbi.EVENT_RECORD_BYTES];
        encodeEventRecord(rec, 0, kind, mods, a, b, c);
        if (!tryPushEventRing(true, rec, 0, rec.length)) {
            diagRing.warn("CLIENT_EVENT_RING_FULL", "Dropped client event kind=" + kind);
            return false;
        }
        return true;
    }

    /** Pushes a pre-encoded 16-byte client-domain event record (for example from {@link InputDpiNormalizer}). */
    public boolean pushClientEventBytes(byte[] record, int off, int len) {
        if (len != HostAbi.EVENT_RECORD_BYTES) {
            diagRing.warn("CLIENT_EVENT_BAD_LEN", "Expected 16-byte EventRecord, got " + len);
            return false;
        }
        if (!tryPushEventRing(true, record, off, len)) {
            diagRing.warn("CLIENT_EVENT_RING_FULL", "Dropped client event record");
            return false;
        }
        return true;
    }

    /**
     * Drains pending commands from {@code rings.serverCmd} in strict FIFO order (server thread only).
     *
     * <p>Re-entrant calls (for example from {@link #dispatchCommandExec} fired by the {@code HEAD}
     * hook of {@code Commands.performCommand} while handling {@link HostAbi#CMD_EXEC}, or
     * from {@code onWorldSave} during {@code save-all}) return {@code 0} immediately so the active
     * outer loop drains remaining and newly enqueued records in FIFO order without reversing
     * execution or overwriting {@code serverCmdScratch}.
     */
    public int drainServerCommands() {
        if (serverCmdDrainDepth > 0) {
            return 0;
        }
        int processed = 0;
        boolean rootDrain = true;
        serverCmdDrainDepth++;
        if (rootDrain) {
            if (this.pendingClearBatchMetaPoison) {
                this.pendingClearBatchMetaPoison = false;
                clearBatchMetaPoison();
            } else if (!this.batchMetaPoisonCarryOver) {
                clearBatchMetaPoison();
            }
        }
        boolean drainedToEmpty = false;
        try {
            while (processed < MAX_DRAIN_PER_CALL) {
                DualSpscRing cmdRing = rings.serverCmd;
                if (batchMetaPoisonCarryOver && batchMetaPoisonRing != cmdRing) {
                    clearBatchMetaPoison();
                }
                int peek = cmdRing.peekLength();
                if (peek < 0) {
                    drainedToEmpty = true;
                    break;
                }
                if (batchMetaPoisonCarryOver && (batchMetaPoisonUntilHead - cmdRing.tail()) <= 0L) {
                    clearBatchMetaPoison();
                }
                byte[] buf = peek <= serverCmdScratch.length ? serverCmdScratch : new byte[peek];
                int len = cmdRing.tryPop(buf, 0, buf.length);
                if (len < 0) {
                    drainedToEmpty = true;
                    break;
                }
                processed++;
                dispatchServerCommandRecord(buf, len);
            }
            if (!drainedToEmpty && hasBatchMetaPoison() && rings.serverCmd.peekLength() < 0) {
                drainedToEmpty = true;
            }
        } finally {
            serverCmdDrainDepth--;
            if (rootDrain) {
                DualSpscRing endRing = rings.serverCmd;
                if (drainedToEmpty
                    || this.pendingClearBatchMetaPoison
                    || !hasBatchMetaPoison()
                    || batchMetaPoisonRing != endRing
                    || (batchMetaPoisonUntilHead - endRing.tail()) <= 0L) {
                    this.pendingClearBatchMetaPoison = false;
                    clearBatchMetaPoison();
                } else {
                    batchMetaPoisonCarryOver = true;
                }
            }
        }
        return processed;
    }

    private void clearBatchMetaPoison() {
        batchCorruptComponentIntern = false;
        batchMetaPoisonCarryOver = false;
        batchMetaPoisonRing = null;
        batchMetaPoisonUntilHead = 0L;
        if (!batchRejectedMetaIds.isEmpty()) {
            batchRejectedMetaIds.clear();
        }
    }

    private void recordBatchMetaPoisonBoundary() {
        DualSpscRing cmdRing = this.rings.serverCmd;
        long head = cmdRing.head();
        if (this.batchMetaPoisonRing != cmdRing || (head - this.batchMetaPoisonUntilHead) > 0L) {
            this.batchMetaPoisonRing = cmdRing;
            this.batchMetaPoisonUntilHead = head;
        }
    }

    private void poisonAllBatchMetaIds() {
        batchCorruptComponentIntern = true;
        recordBatchMetaPoisonBoundary();
    }

    private void poisonBatchMetaId(int metaId) {
        if (metaId != ComponentInternBridge.META_ID_EMPTY) {
            batchRejectedMetaIds.add(Integer.valueOf(metaId));
            recordBatchMetaPoisonBoundary();
        }
    }

    private void poisonShortComponentIntern(byte[] buf, int payloadOff, int availableBytes) {
        if (availableBytes < 4) {
            poisonAllBatchMetaIds();
        } else {
            poisonBatchMetaId(Xxh64.le32(buf, payloadOff));
        }
    }

    private boolean hasBatchMetaPoison() {
        return batchCorruptComponentIntern || !batchRejectedMetaIds.isEmpty();
    }

    boolean isMetaIdPoisonedInBatch(int metaId) {
        return metaId != ComponentInternBridge.META_ID_EMPTY
            && (batchCorruptComponentIntern
                || (!batchRejectedMetaIds.isEmpty() && batchRejectedMetaIds.contains(Integer.valueOf(metaId))));
    }

    /**
     * Drains pending commands from {@code rings.clientCmd} in strict FIFO order (client/render
     * thread only). Re-entrant calls return {@code 0} immediately so the active outer loop keeps
     * FIFO order without overwriting {@code clientCmdScratch}.
     */
    public int drainClientCommands() {
        if (clientCmdDrainDepth > 0) {
            return 0;
        }
        int processed = 0;
        clientCmdDrainDepth++;
        try {
            while (processed < MAX_DRAIN_PER_CALL) {
                int peek = rings.clientCmd.peekLength();
                if (peek < 0) {
                    break;
                }
                byte[] buf = peek <= clientCmdScratch.length ? clientCmdScratch : new byte[peek];
                int len = rings.clientCmd.tryPop(buf, 0, buf.length);
                if (len < 0) {
                    break;
                }
                processed++;
                dispatchClientCommandRecord(buf, len);
            }
        } finally {
            clientCmdDrainDepth--;
        }
        return processed;
    }

    private void dispatchServerCommandRecord(byte[] buf, int len) {
        if (len < HostAbi.CMD_HEADER_BYTES) {
            if (len < 2 || readU16Le(buf, 0) == HostAbi.CMD_COMPONENT_INTERN) {
                poisonAllBatchMetaIds();
            }
            diagRing.warn("CMD_TRUNCATED", "Server command record truncated: len=" + len);
            return;
        }
        int opcode = readU16Le(buf, 0);
        int flags = readU16Le(buf, 2);
        long payloadLenLong = Integer.toUnsignedLong(Xxh64.le32(buf, 4));
        if (opcode == HostAbi.CMD_WRAP) {
            return;
        }
        int payloadOff = (int) HostAbi.CMD_HEADER_BYTES;
        int availablePayload = len - payloadOff;
        if (payloadLenLong > availablePayload) {
            if (opcode == HostAbi.CMD_COMPONENT_INTERN) {
                poisonShortComponentIntern(buf, payloadOff, availablePayload);
            }
            diagRing.warn(
                "CMD_BAD_LENGTH",
                "Server command opcode=" + opcode + " declared payload=" + payloadLenLong
                    + " but record only has " + availablePayload + " bytes"
            );
            return;
        }
        int payloadLen = (int) payloadLenLong;
        int minBytes = HostAbi.cmdMinPayloadBytes(opcode);
        if (payloadLen < minBytes) {
            if (opcode == HostAbi.CMD_COMPONENT_INTERN) {
                poisonShortComponentIntern(buf, payloadOff, payloadLen);
            }
            diagRing.warn(
                "CMD_SHORT_PAYLOAD",
                "Server command opcode=" + opcode + " payload=" + payloadLen + " < min=" + minBytes
            );
            return;
        }

        try {
            switch (opcode) {
                case HostAbi.CMD_SET_PLAYER_SLOT:
                case HostAbi.CMD_SET_CARRIED:
                case HostAbi.CMD_DROP_ITEM:
                    handlePlayerInventoryCommand(opcode, buf, payloadOff, payloadLen);
                    break;
                case HostAbi.CMD_COMPONENT_INTERN:
                    handleComponentInternCommand(buf, payloadOff, payloadLen);
                    break;
                case HostAbi.CMD_PORT_MIRROR_SYNC:
                    handlePortMirrorSyncCommand(flags, buf, payloadOff, payloadLen);
                    break;
                case HostAbi.CMD_DROP_ITEMS:
                    forwardToServerCommandListener(opcode, flags, buf, payloadOff, payloadLen);
                    break;
                case HostAbi.CMD_STORAGE_TRANSFER:
                    if (hasBatchMetaPoison()
                        && payloadLen >= 24) {
                        int metaId = Xxh64.le32(buf, payloadOff + 20);
                        if (isMetaIdPoisonedInBatch(metaId)) {
                            diagRing.warn(
                                "CMD_STORAGE_TRANSFER_POISONED_META",
                                "Rejected CMD_STORAGE_TRANSFER metaId=0x" + Integer.toHexString(metaId)
                            );
                            break;
                        }
                    }
                    forwardToServerCommandListener(opcode, flags, buf, payloadOff, payloadLen);
                    break;
                case HostAbi.CMD_NET_SEND:
                    handleServerNetSendCommand(flags, buf, payloadOff, payloadLen);
                    break;
                case HostAbi.CMD_SOUND:
                case HostAbi.CMD_PLAY_SOUND_OGG:
                    diagRing.warn(
                        "CMD_WRONG_DOMAIN",
                        "Client-only sound opcode=" + opcode + " arrived on serverCmd ring"
                    );
                    break;
                case HostAbi.CMD_SYNTH_MOUSE:
                    diagRing.warn(
                        "CMD_WRONG_DOMAIN",
                        "Client-only CMD_SYNTH_MOUSE arrived on serverCmd ring"
                    );
                    break;
                case HostAbi.CMD_MRHI_SUBMIT:
                    diagRing.warn(
                        "CMD_WRONG_DOMAIN",
                        "Client-only CMD_MRHI_SUBMIT arrived on serverCmd ring"
                    );
                    break;
                case HostAbi.CMD_MRHI_RESOURCE:
                    diagRing.warn(
                        "CMD_WRONG_DOMAIN",
                        "Client-only CMD_MRHI_RESOURCE arrived on serverCmd ring"
                    );
                    break;
                case HostAbi.CMD_INPUT_WRITE:
                    diagRing.warn(
                        "CMD_WRONG_DOMAIN",
                        "Client-only CMD_INPUT_WRITE arrived on serverCmd ring"
                    );
                    break;
                case HostAbi.CMD_SYNTH_KEY:
                    diagRing.warn(
                        "CMD_WRONG_DOMAIN",
                        "Client-only CMD_SYNTH_KEY arrived on serverCmd ring"
                    );
                    break;
                default:
                    if (isKnownCommandOpcode(opcode)) {
                        forwardToServerCommandListener(opcode, flags, buf, payloadOff, payloadLen);
                    } else {
                        diagRing.warn("CMD_UNKNOWN_OPCODE", "Unknown server command opcode=" + opcode);
                    }
                    break;
            }
        } catch (Throwable t) {
            diagRing.error("CMD_SERVER_ERROR", "Server command opcode=" + opcode + " failed: " + t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
        }
    }

    private boolean markUnhandledOpcodeWarned(boolean server, int opcode) {
        if (opcode < 0 || opcode >= 64) {
            return true;
        }
        long bit = 1L << opcode;
        if (server) {
            if ((warnedUnhandledServerOpcodes & bit) != 0L) {
                return false;
            }
            warnedUnhandledServerOpcodes |= bit;
            return true;
        }
        if ((warnedUnhandledClientOpcodes & bit) != 0L) {
            return false;
        }
        warnedUnhandledClientOpcodes |= bit;
        return true;
    }

    private void forwardToServerCommandListener(int opcode, int flags, byte[] buf, int payloadOff, int payloadLen) {
        ServerCommandListener listener = serverCommandListener;
        if (listener == null || !listener.onServerCommand(opcode, flags, buf, payloadOff, payloadLen)) {
            if (markUnhandledOpcodeWarned(true, opcode)) {
                diagRing.warn(
                    "CMD_SERVER_UNHANDLED",
                    "Unhandled server command " + commandName(opcode) + " (opcode=" + opcode + ")"
                );
            }
        }
    }

    private void handlePlayerInventoryCommand(int opcode, byte[] buf, int off, int len) {
        int expectedLen = opcode == HostAbi.CMD_SET_PLAYER_SLOT
            ? PlayerInvSync.CMD_SET_PLAYER_SLOT_BYTES
            : (opcode == HostAbi.CMD_SET_CARRIED
                ? PlayerInvSync.CMD_SET_CARRIED_BYTES
                : PlayerInvSync.CMD_DROP_ITEM_BYTES);
        if (len != expectedLen) {
            diagRing.warn("CMD_INV_REJECTED", "opcode=" + opcode + " reason=INVALID_PAYLOAD_LENGTH");
            return;
        }
        long cmdPlayerId = Xxh64.le64(buf, off + 16);
        PlayerInvSync.ValidatedCommand validated = playerInvSync.validateCommandForTrackedPlayer(
            opcode,
            cmdPlayerId,
            buf,
            off,
            len,
            componentBridge,
            effectiveMaxStackResolver,
            hasBatchMetaPoison() ? batchPoisonedMetaPredicate : null
        );
        if (!validated.isAccepted()) {
            diagRing.warn(
                "CMD_INV_REJECTED",
                "opcode=" + opcode + " player=" + cmdPlayerId + " reason=" + validated.rejectReason()
            );
            notifyInventoryCommandRejected(opcode, cmdPlayerId);
            return;
        }
        boolean isMirrorMutation = (opcode == HostAbi.CMD_SET_PLAYER_SLOT || opcode == HostAbi.CMD_SET_CARRIED);
        ServerCommandListener listener = serverCommandListener;
        if (listener == null) {
            if (isMirrorMutation) {
                playerInvSync.applyCommandToMirror(validated);
            }
            return;
        }
        boolean accepted = listener.onApplyInventoryCommand(validated);
        if (accepted) {
            if (isMirrorMutation) {
                playerInvSync.applyCommandToMirror(validated);
            }
        } else {
            notifyInventoryCommandRejected(opcode, cmdPlayerId);
        }
    }

    private void notifyInventoryCommandRejected(int opcode, long playerEntityId) {
        if (playerEntityId == 0L) {
            return;
        }
        if (!isDedicatedServer()) {
            OffHeapRegion frame = this.hostFrame;
            long localEid = (frame != null && frame.address() != 0L)
                ? frame.getLong(HostAbi.HF_LOCAL_PLAYER_ENTITY)
                : 0L;
            if (localEid == 0L || localEid == playerEntityId) {
                invalidatePlayerInventory();
            }
        }
        ServerCommandListener listener = serverCommandListener;
        if (listener != null) {
            listener.onInventoryCommandRejected(opcode, playerEntityId);
        }
    }

    private void handleComponentInternCommand(byte[] buf, int off, int len) {
        if (len < 4) {
            poisonAllBatchMetaIds();
            diagRing.warn("CMD_COMPONENT_BAD_LEN", "CMD_COMPONENT_INTERN too short: " + len);
            return;
        }
        int metaId = Xxh64.le32(buf, off);
        if (len < CMD_COMPONENT_INTERN_HEADER_BYTES) {
            poisonBatchMetaId(metaId);
            diagRing.warn("CMD_COMPONENT_BAD_LEN", "CMD_COMPONENT_INTERN too short: " + len);
            return;
        }
        int codecFlags = Xxh64.le32(buf, off + 4);
        long expectedHash = Xxh64.le64(buf, off + 8);
        if (codecFlags != 0) {
            poisonBatchMetaId(metaId);
            diagRing.warn("CMD_COMPONENT_BAD_FLAGS", "Unsupported codec_flags=0x" + Integer.toHexString(codecFlags));
            return;
        }
        int compOff = off + CMD_COMPONENT_INTERN_HEADER_BYTES;
        int compLen = len - CMD_COMPONENT_INTERN_HEADER_BYTES;
        long actualHash = Xxh64.hash(buf, compOff, compLen, 0L);
        if (actualHash != expectedHash) {
            poisonBatchMetaId(metaId);
            diagRing.warn(
                "CMD_COMPONENT_HASH_MISMATCH",
                "metaId=0x" + Integer.toHexString(metaId)
                    + " expected=0x" + Long.toHexString(expectedHash)
                    + " actual=0x" + Long.toHexString(actualHash)
            );
            return;
        }
        if (metaId == ComponentInternBridge.META_ID_EMPTY || metaId == ComponentInternBridge.META_ID_INVALID) {
            poisonBatchMetaId(metaId);
            diagRing.warn(
                "CMD_COMPONENT_INTERN_REJECTED",
                "ComponentInternBridge rejected metaId=0x" + Integer.toHexString(metaId) + " len=" + compLen
            );
            return;
        }
        boolean inserted = false;
        try {
            inserted = componentBridge.insertWithId(metaId, buf, compOff, compLen);
        } finally {
            if (!inserted) {
                poisonBatchMetaId(metaId);
            }
        }
        if (!inserted) {
            diagRing.warn(
                "CMD_COMPONENT_INTERN_REJECTED",
                "ComponentInternBridge rejected metaId=0x" + Integer.toHexString(metaId) + " len=" + compLen
            );
        }
    }

    private void handlePortMirrorSyncCommand(int flags, byte[] buf, int off, int len) {
        if (len < CMD_PORT_MIRROR_HEADER_BYTES) {
            diagRing.warn("CMD_PORT_MIRROR_BAD_LEN", "CMD_PORT_MIRROR_SYNC too short: " + len);
            return;
        }
        int dim = Xxh64.le32(buf, off);
        int face = buf[off + 4] & 0xFF;
        int slotCount = readU16Le(buf, off + 6);
        long pos64 = Xxh64.le64(buf, off + 8);
        int x = WorldEventGate.unpackX(pos64);
        int y = WorldEventGate.unpackY(pos64);
        int z = WorldEventGate.unpackZ(pos64);
        int rem = len - CMD_PORT_MIRROR_HEADER_BYTES;
        long expected = (long) slotCount * PortMirrorContainer.PORT_SLOT_LE_BYTES;
        if (slotCount > PortMirrorContainer.MAX_SLOTS_PER_PORT || rem != expected) {
            diagRing.warn(
                "CMD_PORT_MIRROR_BAD_LEN",
                "dim=" + dim + " face=" + face + " slotCount=" + slotCount
                    + " expectedBytes=" + expected + " got=" + rem
            );
            return;
        }
        if (!PortMirrorContainer.isValidSide(face)) {
            diagRing.warn("CMD_PORT_MIRROR_BAD_SIDE", "Invalid port side=" + face);
            return;
        }
        if (slotCount == 0 && (flags & PORT_SYNC_FLAG_REMOVE) != 0) {
            portStore.removePort(dim, x, y, z, face);
            return;
        }
        if (hasBatchMetaPoison()) {
            int slotsBase = off + CMD_PORT_MIRROR_HEADER_BYTES;
            for (int i = 0; i < slotCount; i++) {
                int slotOff = slotsBase + i * PortMirrorContainer.PORT_SLOT_LE_BYTES;
                int slotFlags = Xxh64.le32(buf, slotOff + 4);
                long amount = Xxh64.le64(buf, slotOff + 16);
                boolean filtered = (slotFlags & PortMirrorContainer.PORT_SLOT_FILTERED) != 0;
                if (amount > 0L || filtered) {
                    int metaId = Xxh64.le32(buf, slotOff + 32);
                    if (isMetaIdPoisonedInBatch(metaId)) {
                        diagRing.warn(
                            "CMD_PORT_MIRROR_POISONED_META",
                            "dim=" + dim + " face=" + face + " slot=" + i
                                + " metaId=0x" + Integer.toHexString(metaId)
                        );
                        return;
                    }
                }
            }
        }
        PortMirrorContainer updated = portStore.syncPortFromLe(
            dim, x, y, z, face, 0, buf, off + CMD_PORT_MIRROR_HEADER_BYTES, slotCount
        );
        if (updated == null) {
            diagRing.warn("CMD_PORT_MIRROR_FAIL", "PortMirrorContainer.Store rejected port update at dim=" + dim);
        }
    }

    private void dispatchClientCommandRecord(byte[] buf, int len) {
        if (len < HostAbi.CMD_HEADER_BYTES) {
            diagRing.warn("CMD_TRUNCATED", "Client command record truncated: len=" + len);
            return;
        }
        int opcode = readU16Le(buf, 0);
        int flags = readU16Le(buf, 2);
        long payloadLenLong = Integer.toUnsignedLong(Xxh64.le32(buf, 4));
        if (opcode == HostAbi.CMD_WRAP) {
            return;
        }
        if (payloadLenLong > len - HostAbi.CMD_HEADER_BYTES) {
            diagRing.warn(
                "CMD_BAD_LENGTH",
                "Client command opcode=" + opcode + " declared payload=" + payloadLenLong
                    + " but record only has " + (len - HostAbi.CMD_HEADER_BYTES) + " bytes"
            );
            return;
        }
        int payloadOff = (int) HostAbi.CMD_HEADER_BYTES;
        int payloadLen = (int) payloadLenLong;
        int minBytes = HostAbi.cmdMinPayloadBytes(opcode);
        if (payloadLen < minBytes) {
            diagRing.warn(
                "CMD_SHORT_PAYLOAD",
                "Client command opcode=" + opcode + " payload=" + payloadLen + " < min=" + minBytes
            );
            return;
        }

        try {
            switch (opcode) {
                case HostAbi.CMD_OPEN_SCREEN:
                    handleOpenScreenCommand(flags, buf, payloadOff, payloadLen);
                    break;
                case HostAbi.CMD_NET_SEND:
                    handleClientNetSendCommand(flags, buf, payloadOff, payloadLen);
                    break;
                case HostAbi.CMD_SET_PLAYER_SLOT:
                case HostAbi.CMD_SET_CARRIED:
                case HostAbi.CMD_DROP_ITEM:
                case HostAbi.CMD_COMPONENT_INTERN:
                case HostAbi.CMD_PORT_MIRROR_SYNC:
                case HostAbi.CMD_ENTITY_SYNC:
                case HostAbi.CMD_ACT:
                    diagRing.warn(
                        "CMD_WRONG_DOMAIN",
                        "Server-only opcode=" + opcode + " arrived on clientCmd ring"
                    );
                    break;
                default:
                    if (isKnownCommandOpcode(opcode)) {
                        ClientCommandListener listener = clientCommandListener;
                        if (listener == null || !listener.onClientCommand(opcode, flags, buf, payloadOff, payloadLen)) {
                            if (markUnhandledOpcodeWarned(false, opcode)) {
                                diagRing.warn(
                                    "CMD_CLIENT_UNHANDLED",
                                    "Unhandled client command " + commandName(opcode) + " (opcode=" + opcode + ")"
                                );
                            }
                        }
                    } else {
                        diagRing.warn("CMD_UNKNOWN_OPCODE", "Unknown client command opcode=" + opcode);
                    }
                    break;
            }
        } catch (Throwable t) {
            diagRing.error("CMD_CLIENT_ERROR", "Client command opcode=" + opcode + " failed: " + t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
        }
    }

    private void handleOpenScreenCommand(int flags, byte[] buf, int off, int len) {
        if (len < CMD_OPEN_SCREEN_BYTES) {
            diagRing.warn(
                "CMD_SHORT_PAYLOAD",
                "CMD_OPEN_SCREEN payload=" + len + " < min=" + CMD_OPEN_SCREEN_BYTES
            );
            return;
        }
        if ((flags & OPEN_SCREEN_FLAG_TEXT) != 0 && (flags & OPEN_SCREEN_FLAG_OPEN) == 0) {
            if (!isScreenTextCommand(flags)) {
                diagRing.warn("CMD_BAD_FLAGS", "Dropped CMD_OPEN_SCREEN with conflicting text flags=" + flags);
                return;
            }
            // A sign/book editor text action does not open or close host-tracked Marrow screens.
            ClientCommandListener textListener = clientCommandListener;
            if (textListener != null) {
                textListener.onClientCommand(HostAbi.CMD_OPEN_SCREEN, flags, buf, off, len);
            }
            return;
        }
        if (pressedScreenButtons(flags) != 0) {
            // A screen button press does not open or close host-tracked Marrow screens.
            ClientCommandListener pressListener = clientCommandListener;
            if (pressListener != null) {
                pressListener.onClientCommand(HostAbi.CMD_OPEN_SCREEN, flags, buf, off, len);
            }
            return;
        }
        int player = readU16Le(buf, off);
        int screenId = readU16Le(buf, off + 2);
        int dim = Xxh64.le32(buf, off + 4);
        long pos64 = Xxh64.le64(buf, off + 8);
        boolean open = (flags & OPEN_SCREEN_FLAG_OPEN) != 0;
        if (open) {
            this.activeScreenPlayer = player;
            this.activeScreenId = screenId;
            this.activeScreenDim = dim;
            this.activeScreenPos64 = pos64;
            this.activeScreenOpen = true;
        } else {
            this.activeScreenOpen = false;
            this.activeScreenPlayer = 0;
            this.activeScreenId = 0;
            this.activeScreenDim = 0;
            this.activeScreenPos64 = 0L;
        }
        ClientCommandListener listener = clientCommandListener;
        if (listener != null) {
            listener.onOpenScreen(player, screenId, dim, pos64, open);
            // Also forward to legacy onClientCommand handlers that predate onOpenScreen.
            listener.onClientCommand(HostAbi.CMD_OPEN_SCREEN, flags, buf, off, len);
        }
    }

    private static ClassLoader resolveDefaultSoundClassLoader() {
        ClassLoader ctx = Thread.currentThread().getContextClassLoader();
        return ctx != null ? ctx : HostCoreRuntime.class.getClassLoader();
    }

    /** Returns {@code true} for diagnostic codes representing a refused or failed pack or mod load. */
    static boolean isModLoadFailureCode(String code) {
        return "MOD_SDK_MISMATCH".equals(code)
            || "MOD_LOAD_FAILED".equals(code)
            || "CLOT_ABI_MISMATCH".equals(code)
            || "CLOT_MC_MISMATCH".equals(code)
            || "CLOT_MOUNT_FAIL".equals(code);
    }

    /** Native diagnostic code emitted when a Blood-side {@code .zip} shaderpack fails to load or lower. */
    static final String DIAG_SHADER_ZIP_ERROR = "SHADER_ZIP_ERROR";
    private static final int MAX_SHADER_ZIP_ERROR_CHARS = 640;

    /** Native diagnostic code carrying a forwarded {@code Core.log} line ({@code <mod_id>\t<msg>}). */
    static final String DIAG_MOD_LOG = "MOD_LOG";
    static final int MAX_MOD_LOG_ID_CHARS = 64;
    static final int MAX_MOD_LOG_CHARS = 1024;

    /** Sanitizes a native {@code SHADER_ZIP_ERROR} message into one bounded, control-free line. */
    static String sanitizeShaderZipError(String raw) {
        return HostDiagRing.sanitizeLogLine(raw, MAX_SHADER_ZIP_ERROR_CHARS, "unknown error");
    }

    /** Sanitizes a mod identifier for the {@code [Marrow/<mod_id> LEVEL]} log prefix. */
    static String sanitizeModLogId(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "unknown";
        }
        int len = raw.length();
        StringBuilder sb = new StringBuilder(Math.min(len, MAX_MOD_LOG_ID_CHARS));
        boolean hasAlnum = false;
        for (int i = 0; i < len && sb.length() < MAX_MOD_LOG_ID_CHARS; ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            boolean isAlnum = (cp >= 'a' && cp <= 'z')
                || (cp >= 'A' && cp <= 'Z')
                || (cp >= '0' && cp <= '9');
            if (isAlnum || cp == '_' || cp == '-' || cp == '.') {
                sb.append((char) cp);
                if (isAlnum) {
                    hasAlnum = true;
                }
            } else {
                sb.append('_');
            }
        }
        return hasAlnum ? sb.toString() : "unknown";
    }

    /**
     * Emits one forwarded {@code MOD_LOG} record directly to {@code System.out} (INFO) or
     * {@code System.err} (WARN/ERROR) via {@code println(String)} so Minecraft 26.4.1's
     * {@code Bootstrap.wrapStreams()} {@code LoggedPrintStream} writes it to {@code logs/latest.log}
     * and console output without occupying or evicting {@link #diagnostics()} slots.
     */
    private static void emitModLog(HostDiagRing.Severity sev, String payload) {
        if (sev.level() < HostDiagRing.configuredLogLevel()) {
            return;
        }
        int sep = payload.indexOf('\t');
        String modId = sanitizeModLogId(sep >= 0 ? payload.substring(0, sep) : "");
        String rawBody = sep >= 0 ? payload.substring(sep + 1) : payload;
        String body = HostDiagRing.sanitizeLogLine(rawBody, MAX_MOD_LOG_CHARS, "");
        if (body.isEmpty()) {
            return;
        }
        java.io.PrintStream target = sev == HostDiagRing.Severity.INFO ? System.out : System.err;
        if (target != null) {
            target.println("[Marrow/" + modId + " " + sev.name() + "] " + body);
        }
    }

    private void recordShaderZipError(int modSlot, String message) {
        String clean = sanitizeShaderZipError(message);
        boolean inserted = diagRing.recordWithoutEcho(
            HostDiagRing.Severity.ERROR, DIAG_SHADER_ZIP_ERROR, modSlot, clean);
        if (inserted) {
            java.io.PrintStream err = System.err;
            if (err != null) {
                err.println("[bloodstream-zip] ERROR " + clean);
            }
        }
    }

    private void recordLoadFailure(String code, int modSlot, String message) {
        boolean inserted = diagRing.record(HostDiagRing.Severity.ERROR, code, modSlot, message, true);
        if (inserted && !dedicatedServer) {
            enqueueLoadFailureNotice(message);
        }
    }

    private void enqueueLoadFailureNotice(String message) {
        if (message == null || message.isEmpty()) {
            return;
        }
        String line = HostDiagRing.toSingleLine(message);
        synchronized (pendingLoadFailureNotices) {
            if (pendingLoadFailureNotices.size() >= MAX_PENDING_LOAD_FAILURE_NOTICES
                || pendingLoadFailureNotices.contains(line)) {
                return;
            }
            pendingLoadFailureNotices.add(line);
            hasPendingLoadFailureNotices = true;
        }
    }

    /** Returns {@code true} when at least one unshown mod or pack load failure notice is queued for the client player. */
    public boolean hasPendingLoadFailureNotices() {
        return hasPendingLoadFailureNotices;
    }

    /** Drains and returns queued client-side mod or pack load failure notices once, oldest first. */
    public List<String> drainPendingLoadFailureNotices() {
        if (!hasPendingLoadFailureNotices) {
            return Collections.emptyList();
        }
        synchronized (pendingLoadFailureNotices) {
            if (pendingLoadFailureNotices.isEmpty()) {
                hasPendingLoadFailureNotices = false;
                return Collections.emptyList();
            }
            List<String> out = new ArrayList<String>(pendingLoadFailureNotices);
            pendingLoadFailureNotices.clear();
            hasPendingLoadFailureNotices = false;
            return Collections.unmodifiableList(out);
        }
    }

    private void publishDiagnostics() {
        synchronized (diagDrainLock) {
            long recorded = diagRing.totalRecorded();
            if (!initialized || !agentEnabled || recorded == publishedDiagCount) {
                return;
            }
            String json = diagRing.problemsJson(MAX_PUBLISHED_DIAG_CODES);
            // A busy runtime rejects the call; the count stays behind so the next tick tries again.
            if (json.equals(publishedDiagJson) || backend.setConfig(0L, CFG_HOST_DIAG, json) == 0) {
                publishedDiagCount = recorded;
                publishedDiagJson = json;
            }
        }
    }

    /** Drains structured diagnostic records emitted by native code into {@link #diagnostics()}. */
    public int drainNativeDiag() {
        synchronized (diagDrainLock) {
            int count = 0;
            while (count < MAX_DRAIN_PER_CALL) {
                int peek = rings.diag.peekLength();
                if (peek < 0) {
                    break;
                }
                byte[] buf = peek <= diagScratch.length ? diagScratch : new byte[peek];
                int len = rings.diag.tryPop(buf, 0, buf.length);
                if (len < 0) {
                    break;
                }
                count++;
                if (len >= NATIVE_DIAG_HEADER_BYTES && buf[1] == 0) {
                    int sevRaw = buf[0] & 0xFF;
                    int modSlot = (short) readU16Le(buf, 2);
                    int codeLen = readU16Le(buf, 4);
                    int msgLen = readU16Le(buf, 6);
                    if (sevRaw <= 2 && NATIVE_DIAG_HEADER_BYTES + codeLen + msgLen == len) {
                        HostDiagRing.Severity sev = sevRaw == 0
                            ? HostDiagRing.Severity.INFO
                            : (sevRaw == 1 ? HostDiagRing.Severity.WARN : HostDiagRing.Severity.ERROR);
                        String code = new String(buf, NATIVE_DIAG_HEADER_BYTES, codeLen, StandardCharsets.UTF_8);
                        String msg = new String(buf, NATIVE_DIAG_HEADER_BYTES + codeLen, msgLen, StandardCharsets.UTF_8);
                        if (DIAG_MOD_LOG.equals(code)) {
                            emitModLog(sev, msg);
                        } else if (sev == HostDiagRing.Severity.ERROR && isModLoadFailureCode(code)) {
                            recordLoadFailure(code, modSlot, msg);
                        } else if (sev == HostDiagRing.Severity.ERROR && DIAG_SHADER_ZIP_ERROR.equals(code)) {
                            recordShaderZipError(modSlot, msg);
                        } else if (sev == HostDiagRing.Severity.WARN && "AGENT_PORT_FALLBACK".equals(code)) {
                            if (diagRing.recordWithoutEcho(sev, code, modSlot, msg)) {
                                java.io.PrintStream err = System.err;
                                if (err != null) {
                                    err.println("[Marrow] WARN: " + code + ": "
                                        + HostDiagRing.sanitizeLogLine(msg, MAX_MOD_LOG_CHARS, ""));
                                }
                            }
                        } else {
                            diagRing.record(sev, code, modSlot, msg);
                        }
                        continue;
                    }
                }
                diagRing.warn("NATIVE_DIAG", new String(buf, 0, len, StandardCharsets.UTF_8));
            }
            return count;
        }
    }

    /** Copies normalized viewport, mouse, and modifier fields into {@code hostFrame} (client thread only). */
    public void flushInputToHostFrame() {
        inputNormalizer.writeToHostFrame(clientFrameBuf, 0);
        copyScratchToHostFrame(InputDpiNormalizer.HF_FB_WIDTH, 20);
        copyScratchToHostFrame(InputDpiNormalizer.HF_MOUSE_X, 16);
        hostFrame.putByte(InputDpiNormalizer.HF_KEY_MODS_MASK, clientFrameScratch[InputDpiNormalizer.HF_KEY_MODS_MASK]);
    }

    /** Copies active render/camera fields and matrices into {@code hostFrame} (client thread only). */
    public void flushRenderToHostFrame() {
        renderFrameSync.writeToHostFrame(clientFrameBuf, 0);
        hostFrame.putFloat(RenderFrameSync.HF_PARTIAL_TICK, renderFrameSync.getPartialTick());
        hostFrame.putFloat(RenderFrameSync.HF_FOV_DEG, renderFrameSync.getFovDeg());
        hostFrame.putInt(RenderFrameSync.HF_MAIN_FBO_ID, renderFrameSync.getMainFboId());
        copyScratchToHostFrame(RenderFrameSync.HF_LIGHTMAP_TEX_ID, 8);
        copyScratchToHostFrame(RenderFrameSync.HF_CAM_POS, 56);
        hostFrame.putInt(RenderFrameSync.HF_EYE_IN_WATER, renderFrameSync.getEyeInWater());
        hostFrame.putFloat(RenderFrameSync.HF_DEPTH_FAR, renderFrameSync.getDepthFar());
        hostFrame.putFloat(RenderFrameSync.HF_RENDER_DISTANCE, renderFrameSync.getRenderDistanceBlocks());
        copyScratchToHostFrame(RenderFrameSync.HF_GBUFFER_MV, 128);
        copyScratchToHostFrame(RenderFrameSync.UBO_CAM_POS, 12);
        copyScratchToHostFrame(RenderFrameSync.UBO_NEAR_PLANE, 8);
    }

    private void copyScratchToHostFrame(int offset, int length) {
        hostFrame.putBytes(offset, clientFrameScratch, offset, length);
    }

    /** Reads native client-domain output flags (including {@code OUT_CAMERA_OVERRIDE}) from {@code hostFrame}. */
    public void syncClientOutputs(int dispatchOutFlags) {
        int frameOut = hostFrame.getInt(HostAbi.HF_OUT_FLAGS);
        int combined = dispatchOutFlags | frameOut;
        lastOutFlags = combined;
        boolean wantCam = (combined & HostAbi.OUT_CAMERA_OVERRIDE) != 0;
        if (wantCam || renderFrameSync.isCameraOverrideActive()) {
            hostFrame.getBytes(0L, clientFrameScratch, 0, RenderFrameSync.MIN_HOST_FRAME_READ_BYTES);
            Xxh64.putLe32(clientFrameScratch, RenderFrameSync.HF_OUT_FLAGS, combined);
            renderFrameSync.applyOverridesFromHostFrame(clientFrameBuf, 0);
        }
        if (bridgeInstalled) {
            BridgeAdapter.syncFogAndMask(hostFrame.getInt(HostAbi.HF_OUT_FOG_RGBA), activeHooksMask);
            boolean mcScreenOpen = hostFrame.getInt(HostAbi.HF_MC_SCREEN_OPEN) != 0;
            boolean drawerOpen = hostFrame.getInt(HostAbi.HF_DRAWER_OPEN) != 0;
            int rightExcl = (mcScreenOpen || drawerOpen)
                ? Math.max(0, hostFrame.getInt(HostAbi.HF_OUT_RIGHT_EXCL_X))
                : 0;
            BridgeAdapter.setRightExclusionX(rightExcl);
        }
    }

    /** Synchronizes {@code activeHooksMask} and {@code activeCapsMask} from {@code hostFrame} into this runtime and {@code MarrowBridge}. */
    public void syncHooksMask() {
        long mask = hostFrame.getLong(HostAbi.HF_ACTIVE_HOOKS_MASK);
        long caps = Integer.toUnsignedLong(hostFrame.getInt(HF_ACTIVE_CAPS_MASK));
        this.activeHooksMask = mask;
        this.activeCapsMask = caps;
        if (bridgeInstalled) {
            BridgeAdapter.syncMask(mask);
        }
    }

    /** Executes a two-step {@code marrow_query} probe and copies the returned bytes, or returns {@code null}. */
    public byte[] queryBytes(long kind, long arg) {
        if (!backend.isBound()) {
            return null;
        }
        if (kind == HostAbi.QUERY_CLOT_SECTION && (arg < 0L || arg >= CLOT_MAX_SECTIONS)) {
            return null;
        }
        if (!offHeapAddressesReady && !offHeapRebindFailed) {
            ensureOffHeapAddressesBound();
        }
        synchronized (queryLock) {
            long need = backend.query(kind, arg, 0L, 0L);
            if (need <= 0L || need > MAX_QUERY_BYTES) {
                return null;
            }
            if (queryBuf.byteSize() < need) {
                long cap = queryBuf.byteSize();
                while (cap < need && cap < MAX_QUERY_BYTES) {
                    cap = Math.min(MAX_QUERY_BYTES, cap * 2L);
                }
                if (cap < need) {
                    cap = need;
                }
                queryBuf = backend.allocAligned(cap, HostAbi.ALIGNMENT);
            }
            if (queryBuf.address() == 0L) {
                return null;
            }
            long got = backend.query(kind, arg, queryBuf.address(), need);
            if (got != need) {
                return null;
            }
            byte[] out = new byte[(int) need];
            queryBuf.getBytes(0L, out, 0, out.length);
            return out;
        }
    }

    /**
     * Copies the answer to a {@code marrow_query} into {@code out} with one native call and no
     * allocation, for queries of every frame. Returns its length, or {@code 0} when there is none or
     * {@code out} is too small for it.
     */
    public int queryInto(long kind, long arg, byte[] out) {
        if (!initialized || !backend.isBound() || out == null || out.length == 0 || out.length > MAX_QUERY_BYTES) {
            return 0;
        }
        if (kind == HostAbi.QUERY_CLOT_SECTION && (arg < 0L || arg >= CLOT_MAX_SECTIONS)) {
            return 0;
        }
        if (!offHeapAddressesReady && !offHeapRebindFailed) {
            ensureOffHeapAddressesBound();
        }
        synchronized (queryLock) {
            if (queryBuf.byteSize() < out.length) {
                queryBuf = backend.allocAligned(out.length, HostAbi.ALIGNMENT);
            }
            if (queryBuf.address() == 0L) {
                return 0;
            }
            long got = backend.query(kind, arg, queryBuf.address(), out.length);
            if (got <= 0L || got > out.length) {
                return 0;
            }
            queryBuf.getBytes(0L, out, 0, (int) got);
            return (int) got;
        }
    }

    /** Returns {@code true} when {@code (x, y, z)} lies within supported Minecraft block-probe bounds. */
    public static boolean isValidProbeCoord(int x, int y, int z) {
        return x >= -PROBE_MAX_HORIZ && x <= PROBE_MAX_HORIZ
            && y >= PROBE_MIN_Y && y <= PROBE_MAX_Y
            && z >= -PROBE_MAX_HORIZ && z <= PROBE_MAX_HORIZ;
    }

    /**
     * Decodes a packed little-endian {@link #QUERY_AGENT_PROBE_BLOCKS} buffer into validated
     * {@link ProbeBlockPos} entries. Returns {@code null} when {@code raw} is {@code null},
     * misaligned, exceeds {@link #MAX_AGENT_PROBE_BLOCKS}, or contains an out-of-range coordinate.
     */
    public static java.util.List<ProbeBlockPos> decodeAgentProbeBlocks(byte[] raw) {
        if (raw == null) {
            return null;
        }
        if (raw.length == 0) {
            return java.util.List.of();
        }
        if ((raw.length % AGENT_PROBE_BLOCK_BYTES) != 0) {
            return null;
        }
        int count = raw.length / AGENT_PROBE_BLOCK_BYTES;
        if (count > MAX_AGENT_PROBE_BLOCKS) {
            return null;
        }
        java.util.ArrayList<ProbeBlockPos> out = new java.util.ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int off = i * AGENT_PROBE_BLOCK_BYTES;
            int dim = readLe32(raw, off);
            int x = readLe32(raw, off + 4);
            int y = readLe32(raw, off + 8);
            int z = readLe32(raw, off + 12);
            if (!isValidProbeCoord(x, y, z)) {
                return null;
            }
            out.add(new ProbeBlockPos(dim, x, y, z));
        }
        return out;
    }

    private static int readLe32(byte[] raw, int off) {
        return (raw[off] & 0xFF)
            | ((raw[off + 1] & 0xFF) << 8)
            | ((raw[off + 2] & 0xFF) << 16)
            | ((raw[off + 3] & 0xFF) << 24);
    }

    /**
     * Polls the native agent's currently registered {@code POST /probe} block positions.
     *
     * <p>Returns an empty list when zero positions are registered, or {@code null} when the agent
     * is disabled, the runtime is unbound/uninitialized, the query is transiently busy
     * (negative status such as re-entrant lock), or the payload is invalid.
     */
    public java.util.List<ProbeBlockPos> pollAgentProbeBlocks() {
        if (!agentEnabled || !initialized || !backend.isBound()) {
            return null;
        }
        if (!offHeapAddressesReady && !offHeapRebindFailed) {
            ensureOffHeapAddressesBound();
        }
        final long maxBytes = (long) MAX_AGENT_PROBE_BLOCKS * AGENT_PROBE_BLOCK_BYTES;
        byte[] raw;
        synchronized (queryLock) {
            long need = backend.query(QUERY_AGENT_PROBE_BLOCKS, 0L, 0L, 0L);
            if (need == 0L) {
                return java.util.List.of();
            }
            if (need < 0L || need > maxBytes || (need % AGENT_PROBE_BLOCK_BYTES) != 0L) {
                return null;
            }
            if (queryBuf.byteSize() < need) {
                long cap = queryBuf.byteSize();
                while (cap < need && cap < MAX_QUERY_BYTES) {
                    cap = Math.min(MAX_QUERY_BYTES, cap * 2L);
                }
                if (cap < need) {
                    cap = need;
                }
                queryBuf = backend.allocAligned(cap, HostAbi.ALIGNMENT);
            }
            if (queryBuf.address() == 0L) {
                return null;
            }
            long got = backend.query(QUERY_AGENT_PROBE_BLOCKS, 0L, queryBuf.address(), need);
            if (got != need) {
                return null;
            }
            raw = new byte[(int) need];
            queryBuf.getBytes(0L, raw, 0, raw.length);
        }
        return decodeAgentProbeBlocks(raw);
    }

    /**
     * Publishes a world-probe JSON snapshot (or {@code ""} to clear) via
     * {@value #CFG_AGENT_WORLD_PROBE_JSON}, skipping redundant {@code setConfig} calls when the
     * snapshot matches the last accepted payload.
     */
    public boolean publishWorldProbeJson(String json) {
        String safe = json != null ? json : "";
        if (!backend.isBound()) {
            return false;
        }
        if (safe.equals(lastPublishedWorldProbeJson)) {
            return true;
        }
        if (setConfig(CFG_AGENT_WORLD_PROBE_JSON, safe) == 0) {
            lastPublishedWorldProbeJson = safe;
            return true;
        }
        return false;
    }

    /**
     * Publishes a client telemetry JSON object (or {@code ""} to clear) via
     * {@value #CFG_AGENT_CLIENT_STATE_JSON}, gated on {@link #isAgentEnabled()} and deduplicated.
     */
    public boolean publishClientStateJson(String json) {
        if (!agentEnabled || !backend.isBound()) {
            return false;
        }
        String safe = json != null ? json : "";
        if (safe.equals(lastPublishedClientStateJson)) {
            return true;
        }
        if (setConfig(CFG_AGENT_CLIENT_STATE_JSON, safe) == 0) {
            lastPublishedClientStateJson = safe;
            return true;
        }
        return false;
    }

    /**
     * Publishes a server telemetry JSON object (or {@code ""} to clear) via
     * {@value #CFG_AGENT_SERVER_STATE_JSON}, gated on {@link #isAgentEnabled()} and deduplicated.
     */
    public boolean publishServerStateJson(String json) {
        if (!agentEnabled || !backend.isBound()) {
            return false;
        }
        String safe = json != null ? json : "";
        if (safe.equals(lastPublishedServerStateJson)) {
            return true;
        }
        if (setConfig(CFG_AGENT_SERVER_STATE_JSON, safe) == 0) {
            lastPublishedServerStateJson = safe;
            return true;
        }
        return false;
    }

    /**
     * Installs the client-side callback that schedules {@code Minecraft.reloadResourcePacks()} on
     * the render thread (never installed on a dedicated server).
     */
    public void setClientResourceReloader(
        java.util.function.Supplier<java.util.concurrent.CompletableFuture<Void>> reloader
    ) {
        this.clientResourceReloader = reloader;
    }

    /**
     * Decodes a packed little-endian {@link #QUERY_AGENT_ASSET_RELOAD} payload into a validated
     * {@link AssetReloadRequest}, or returns {@code null} on malformed framing or invalid UTF-8.
     */
    public static AssetReloadRequest decodeAgentAssetReload(byte[] raw) {
        if (raw == null || raw.length < 16 || raw.length > MAX_AGENT_ASSET_RELOAD_QUERY_BYTES) {
            return null;
        }
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        long seq = Integer.toUnsignedLong(bb.getInt());
        int flags = bb.getInt();
        long updatedCount = Integer.toUnsignedLong(bb.getInt());
        long deletedCount = Integer.toUnsignedLong(bb.getInt());
        if (seq == 0L || (flags & ~1) != 0) {
            return null;
        }
        long totalCount = updatedCount + deletedCount;
        if (totalCount == 0L || totalCount > MAX_AGENT_ASSET_RELOAD_ENTRIES) {
            return null;
        }
        java.nio.charset.CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
        List<String> updated = new ArrayList<String>((int) updatedCount);
        for (int i = 0; i < (int) updatedCount; i++) {
            String p = readAssetReloadString(bb, raw, dec);
            if (p == null) {
                return null;
            }
            updated.add(p);
        }
        List<String> deleted = new ArrayList<String>((int) deletedCount);
        for (int i = 0; i < (int) deletedCount; i++) {
            String p = readAssetReloadString(bb, raw, dec);
            if (p == null) {
                return null;
            }
            deleted.add(p);
        }
        if (bb.hasRemaining()) {
            return null;
        }
        return new AssetReloadRequest(
            seq,
            (flags & 1) != 0,
            Collections.unmodifiableList(updated),
            Collections.unmodifiableList(deleted)
        );
    }

    private static String readAssetReloadString(
        ByteBuffer bb,
        byte[] raw,
        java.nio.charset.CharsetDecoder dec
    ) {
        if (bb.remaining() < 4) {
            return null;
        }
        long len = Integer.toUnsignedLong(bb.getInt());
        if (len == 0L || len > VirtualPackV2.MAX_PATH_BYTES || len > bb.remaining()) {
            return null;
        }
        int pos = bb.position();
        int n = (int) len;
        bb.position(pos + n);
        dec.reset();
        try {
            return dec.decode(ByteBuffer.wrap(raw, pos, n)).toString();
        } catch (java.nio.charset.CharacterCodingException ex) {
            return null;
        }
    }

    /**
     * Polls and claims the next queued {@code POST /assets/reload} request from the native agent,
     * or returns {@code null} when none is queued or the agent is unavailable.
     */
    public AssetReloadRequest pollAgentAssetReload() {
        if (!agentEnabled || !initialized || !backend.isBound()) {
            return null;
        }
        if (!offHeapAddressesReady && !offHeapRebindFailed) {
            ensureOffHeapAddressesBound();
        }
        byte[] raw;
        synchronized (queryLock) {
            long need = backend.query(QUERY_AGENT_ASSET_RELOAD, 0L, 0L, 0L);
            if (need <= 0L || need > MAX_AGENT_ASSET_RELOAD_QUERY_BYTES) {
                return null;
            }
            if (queryBuf.byteSize() < need) {
                long cap = queryBuf.byteSize();
                while (cap < need && cap < MAX_QUERY_BYTES) {
                    cap = Math.min(MAX_QUERY_BYTES, cap * 2L);
                }
                if (cap < need) {
                    cap = need;
                }
                queryBuf = backend.allocAligned(cap, HostAbi.ALIGNMENT);
            }
            if (queryBuf.address() == 0L) {
                return null;
            }
            long got = backend.query(QUERY_AGENT_ASSET_RELOAD, 0L, queryBuf.address(), need);
            if (got != need) {
                return null;
            }
            raw = new byte[(int) need];
            queryBuf.getBytes(0L, raw, 0, raw.length);
        }
        return decodeAgentAssetReload(raw);
    }

    /**
     * Advances any in-flight {@code POST /assets/reload} request, flushes completed replies back to
     * the native agent, and starts the next queued request if idle.
     */
    public void servicePendingAssetReloads() {
        servicePendingAssetReloads(System.nanoTime());
    }

    void servicePendingAssetReloads(long nowNanos) {
        if (!agentEnabled || !initialized || !backend.isBound() || shutdownDone) {
            return;
        }
        if (!offHeapAddressesReady && !offHeapRebindFailed) {
            ensureOffHeapAddressesBound();
        }
        synchronized (assetReloadLock) {
            flushPendingAssetReloadResultsLocked();
            InFlightAssetReload active = this.inFlightAssetReload;
            if (active != null) {
                if (active.future.isDone()) {
                    this.inFlightAssetReload = null;
                    enqueueAssetReloadResultLocked(finishInFlightAssetReload(active, nowNanos));
                    flushPendingAssetReloadResultsLocked();
                } else if (nowNanos - active.startedNanos >= AGENT_ASSET_RELOAD_TIMEOUT_NANOS) {
                    this.inFlightAssetReload = null;
                    long ms = Math.max(0L, (nowNanos - active.startedNanos) / 1_000_000L);
                    String timeoutMsg = "resource reload timed out (or failed and rolled back in Minecraft; check game logs)";
                    if (!active.preFailures.isEmpty()) {
                        timeoutMsg = timeoutMsg + "; " + summarizeAssetFailures(active.preFailures);
                    }
                    enqueueAssetReloadResultLocked(new AssetReloadResult(
                        active.seq,
                        200,
                        false,
                        false,
                        false,
                        ms,
                        active.applied,
                        active.deleted,
                        timeoutMsg,
                        new ArrayList<String>(active.preFailures.keySet())
                    ));
                    flushPendingAssetReloadResultsLocked();
                } else {
                    return;
                }
            }
            AssetReloadRequest req = pollAgentAssetReload();
            if (req == null) {
                return;
            }
            startAssetReloadLocked(req, nowNanos);
            flushPendingAssetReloadResultsLocked();
        }
    }

    private void enqueueAssetReloadResultLocked(AssetReloadResult result) {
        pendingAssetReloadResults.addLast(new QueuedAssetReloadResult(result.toJson()));
    }

    private void flushPendingAssetReloadResultsLocked() {
        while (!pendingAssetReloadResults.isEmpty() && backend.isBound() && !shutdownDone) {
            QueuedAssetReloadResult head = pendingAssetReloadResults.peekFirst();
            int rc = setConfig(CFG_AGENT_ASSET_RELOAD_RESULT, head.json);
            if (rc == 0) {
                pendingAssetReloadResults.removeFirst();
            } else if (++head.attempts >= 20) {
                pendingAssetReloadResults.removeFirst();
                diagRing.warn("ASSET_RELOAD_REPLY_DROP", "Dropped asset reload reply after rc=" + rc);
            } else {
                break;
            }
        }
    }

    private void clearPendingStagedAssetsLocked() {
        pendingStagedAssetPaths.clear();
        pendingStagedModelRefs.clear();
        pendingStagedDeletedCount = 0;
        pendingStagedHasChanges = false;
    }

    private static AssetReloadResult finishInFlightAssetReload(InFlightAssetReload active, long nowNanos) {
        long ms = Math.max(0L, (nowNanos - active.startedNanos) / 1_000_000L);
        java.util.TreeMap<String, String> failures = new java.util.TreeMap<String, String>(active.preFailures);
        try {
            active.future.getNow(null);
        } catch (Throwable t) {
            Throwable cause = t;
            while ((cause instanceof java.util.concurrent.CompletionException
                || cause instanceof java.util.concurrent.ExecutionException)
                && cause.getCause() != null) {
                cause = cause.getCause();
            }
            String msg = cause.getMessage();
            String reason = (msg != null && !msg.isBlank())
                ? msg
                : ("resource reload failed: " + cause.getClass().getSimpleName());
            if (!failures.isEmpty()) {
                reason = reason + "; " + summarizeAssetFailures(failures);
            }
            return new AssetReloadResult(
                active.seq, 200, false, false, false, ms, active.applied, active.deleted,
                reason, new ArrayList<String>(failures.keySet())
            );
        }
        if (!active.changedUpdated.isEmpty() && !active.logCursors.isEmpty()) {
            for (AssetReloadLogCursor cursor : active.logCursors) {
                String delta = readAssetReloadLogDelta(cursor);
                if (!delta.isEmpty()) {
                    Map<String, String> logHits = matchAssetReloadLogErrors(
                        delta, active.changedUpdated, active.modelRefs
                    );
                    for (Map.Entry<String, String> e : logHits.entrySet()) {
                        failures.putIfAbsent(e.getKey(), e.getValue());
                    }
                }
            }
        }
        if (failures.isEmpty()) {
            return new AssetReloadResult(active.seq, 200, true, false, true, ms, active.applied, active.deleted, "", List.of());
        }
        boolean anyValidReloaded = active.totalDeleted > 0;
        if (!anyValidReloaded) {
            for (String p : active.changedUpdated) {
                if (!failures.containsKey(p)) {
                    anyValidReloaded = true;
                    break;
                }
            }
        }
        return new AssetReloadResult(
            active.seq, 200, false, false, anyValidReloaded, ms, active.applied, active.deleted,
            summarizeAssetFailures(failures), new ArrayList<String>(failures.keySet())
        );
    }

    private void startAssetReloadLocked(AssetReloadRequest req, long nowNanos) {
        if (dedicatedServer) {
            enqueueAssetReloadResultLocked(new AssetReloadResult(
                req.seq(), 200, false, false, 0L, 0, 0, "dedicated server does not load client assets"
            ));
            return;
        }
        Set<String> updatedSet = new HashSet<String>(req.updated().size() * 2 + 1);
        for (String p : req.updated()) {
            if (!VirtualPackV2.isSafeDevAssetPath(p)) {
                enqueueAssetReloadResultLocked(new AssetReloadResult(
                    req.seq(), 400, false, false, 0L, 0, 0, "invalid dev asset path: " + p
                ));
                return;
            }
            updatedSet.add(p);
        }
        for (String p : req.deleted()) {
            if (!VirtualPackV2.isSafeDevAssetPath(p)) {
                enqueueAssetReloadResultLocked(new AssetReloadResult(
                    req.seq(), 400, false, false, 0L, 0, 0, "invalid dev asset path: " + p
                ));
                return;
            }
            if (updatedSet.contains(p)) {
                enqueueAssetReloadResultLocked(new AssetReloadResult(
                    req.seq(), 400, false, false, 0L, 0, 0, "path listed in both updated and deleted: " + p
                ));
                return;
            }
        }
        Path base = this.gameDir;
        if (base == null && !req.updated().isEmpty()) {
            enqueueAssetReloadResultLocked(new AssetReloadResult(
                req.seq(), 400, false, false, 0L, 0, 0, "game directory is not configured"
            ));
            return;
        }
        if (base != null) {
            for (String p : req.deleted()) {
                if (!isConfinedDevAssetNoSymlink(base, p, false)) {
                    enqueueAssetReloadResultLocked(new AssetReloadResult(
                        req.seq(), 403, false, false, 0L, 0, 0, "refusing symlinked dev asset path: " + p
                    ));
                    return;
                }
            }
        }
        Map<String, byte[]> loaded = new LinkedHashMap<String, byte[]>();
        Map<String, List<String>> loadedModelRefs = new HashMap<String, List<String>>();
        java.util.TreeMap<String, String> preFailures = new java.util.TreeMap<String, String>();
        long batchBytes = 0L;
        for (String p : req.updated()) {
            if (loaded.containsKey(p) || preFailures.containsKey(p)) {
                continue;
            }
            if (!isConfinedDevAssetNoSymlink(base, p, true)) {
                Path probe = base.resolve(".marrow").resolve("dev").resolve(p);
                boolean missing = !Files.exists(probe, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && isConfinedDevAssetNoSymlink(base, p, false);
                enqueueAssetReloadResultLocked(new AssetReloadResult(
                    req.seq(),
                    missing ? 400 : 403,
                    false,
                    false,
                    0L,
                    0,
                    0,
                    missing ? ("staged asset not found: " + p) : ("refusing symlinked or non-regular dev asset: " + p)
                ));
                return;
            }
            Path file = base.resolve(".marrow").resolve("dev").resolve(p).normalize();
            Path devRoot = base.resolve(".marrow").resolve("dev").normalize();
            if (!file.startsWith(devRoot)) {
                enqueueAssetReloadResultLocked(new AssetReloadResult(
                    req.seq(), 400, false, false, 0L, 0, 0, "dev asset path escapes staging root: " + p
                ));
                return;
            }
            byte[] bytes;
            try {
                java.nio.file.attribute.BasicFileAttributes attrs = Files.readAttributes(
                    file,
                    java.nio.file.attribute.BasicFileAttributes.class,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS
                );
                if (!attrs.isRegularFile() || attrs.isSymbolicLink()) {
                    enqueueAssetReloadResultLocked(new AssetReloadResult(
                        req.seq(), 403, false, false, 0L, 0, 0, "refusing non-regular dev asset: " + p
                    ));
                    return;
                }
                if (attrs.size() > VirtualPackV2.MAX_DEV_OVERRIDE_FILE_BYTES) {
                    enqueueAssetReloadResultLocked(new AssetReloadResult(
                        req.seq(), 413, false, false, 0L, 0, 0, "asset exceeds 16 MiB limit: " + p
                    ));
                    return;
                }
                if (batchBytes + attrs.size() > VirtualPackV2.MAX_DEV_OVERRIDE_TOTAL_BYTES) {
                    enqueueAssetReloadResultLocked(new AssetReloadResult(
                        req.seq(), 413, false, false, 0L, 0, 0, "asset batch exceeds 64 MiB limit"
                    ));
                    return;
                }
                bytes = readBoundedFile(file, VirtualPackV2.MAX_DEV_OVERRIDE_FILE_BYTES);
            } catch (VirtualPackV2.DevAssetLimitException ex) {
                enqueueAssetReloadResultLocked(new AssetReloadResult(
                    req.seq(), 413, false, false, 0L, 0, 0, "asset exceeds 16 MiB limit: " + p
                ));
                return;
            } catch (IOException ex) {
                enqueueAssetReloadResultLocked(new AssetReloadResult(
                    req.seq(), 400, false, false, 0L, 0, 0, "failed to read staged asset " + p + ": " + ex.getMessage()
                ));
                return;
            }
            batchBytes += bytes.length;
            if (batchBytes > VirtualPackV2.MAX_DEV_OVERRIDE_TOTAL_BYTES) {
                enqueueAssetReloadResultLocked(new AssetReloadResult(
                    req.seq(), 413, false, false, 0L, 0, 0, "asset batch exceeds 64 MiB limit"
                ));
                return;
            }
            VirtualPackV2.DevAssetInspection inspection = VirtualPackV2.inspectDevAsset(p, bytes);
            if (inspection.error != null) {
                preFailures.put(p, inspection.error);
                continue;
            }
            loaded.put(p, bytes);
            if (!inspection.referencedModels.isEmpty()) {
                loadedModelRefs.put(p, inspection.referencedModels);
            }
        }
        if (!loaded.isEmpty() || !req.deleted().isEmpty()) {
            try {
                virtualPack.applyDevAssetOverrides(loaded, req.deleted());
            } catch (VirtualPackV2.DevAssetLimitException ex) {
                enqueueAssetReloadResultLocked(new AssetReloadResult(
                    req.seq(), 413, false, false, 0L, 0, 0, ex.getMessage()
                ));
                return;
            } catch (IllegalArgumentException ex) {
                enqueueAssetReloadResultLocked(new AssetReloadResult(
                    req.seq(), 400, false, false, 0L, 0, 0, ex.getMessage()
                ));
                return;
            }
        }
        int appliedCount = loaded.size();
        int deletedCount = req.deleted().size();
        for (String del : req.deleted()) {
            pendingStagedAssetPaths.remove(del);
            pendingStagedModelRefs.remove(del);
        }
        if (!req.reload()) {
            for (String p : loaded.keySet()) {
                if (pendingStagedAssetPaths.size() < MAX_PENDING_STAGED_ASSET_PATHS) {
                    pendingStagedAssetPaths.add(p);
                }
                List<String> refs = loadedModelRefs.get(p);
                if (refs != null && pendingStagedModelRefs.size() < MAX_PENDING_STAGED_ASSET_PATHS) {
                    pendingStagedModelRefs.put(p, refs);
                } else if (refs == null) {
                    pendingStagedModelRefs.remove(p);
                }
            }
            pendingStagedDeletedCount = (int) Math.min(
                (long) Integer.MAX_VALUE, (long) pendingStagedDeletedCount + deletedCount
            );
            if (appliedCount > 0 || deletedCount > 0) {
                pendingStagedHasChanges = true;
            }
            String stageReason = preFailures.isEmpty() ? "staged" : summarizeAssetFailures(preFailures);
            enqueueAssetReloadResultLocked(new AssetReloadResult(
                req.seq(), 200, false, true, false, 0L, appliedCount, deletedCount,
                stageReason, new ArrayList<String>(preFailures.keySet())
            ));
            return;
        }
        boolean hasChangesToReload = appliedCount > 0 || deletedCount > 0 || pendingStagedHasChanges;
        if (!hasChangesToReload) {
            clearPendingStagedAssetsLocked();
            String reason = preFailures.isEmpty() ? "no valid asset changes to reload" : summarizeAssetFailures(preFailures);
            enqueueAssetReloadResultLocked(new AssetReloadResult(
                req.seq(), 200, false, false, false, 0L, 0, 0,
                reason, new ArrayList<String>(preFailures.keySet())
            ));
            return;
        }
        java.util.LinkedHashSet<String> allChangedUpdated =
            new java.util.LinkedHashSet<String>(pendingStagedAssetPaths);
        allChangedUpdated.addAll(loaded.keySet());
        Map<String, List<String>> refsByOwner = new HashMap<String, List<String>>(pendingStagedModelRefs);
        for (String p : loaded.keySet()) {
            List<String> refs = loadedModelRefs.get(p);
            if (refs != null) {
                refsByOwner.put(p, refs);
            } else {
                refsByOwner.remove(p);
            }
        }
        Map<String, List<String>> ownersByModelRef = invertModelRefs(refsByOwner);
        int totalDeleted = (int) Math.min(
            (long) Integer.MAX_VALUE, (long) pendingStagedDeletedCount + deletedCount
        );
        clearPendingStagedAssetsLocked();

        java.util.function.Supplier<java.util.concurrent.CompletableFuture<Void>> reloader =
            this.clientResourceReloader;
        if (reloader == null) {
            String reason = "client resource reloader is not ready";
            if (!preFailures.isEmpty()) {
                reason = reason + "; " + summarizeAssetFailures(preFailures);
            }
            enqueueAssetReloadResultLocked(new AssetReloadResult(
                req.seq(), 200, false, false, false, 0L, appliedCount, deletedCount,
                reason, new ArrayList<String>(preFailures.keySet())
            ));
            return;
        }
        List<AssetReloadLogCursor> logCursors = snapshotAssetReloadLogs(base);
        java.util.concurrent.CompletableFuture<Void> fut;
        try {
            fut = reloader.get();
        } catch (Throwable t) {
            String msg = t.getMessage();
            String reason = (msg != null && !msg.isBlank())
                ? msg
                : ("resource reload failed: " + t.getClass().getSimpleName());
            if (!preFailures.isEmpty()) {
                reason = reason + "; " + summarizeAssetFailures(preFailures);
            }
            enqueueAssetReloadResultLocked(new AssetReloadResult(
                req.seq(), 200, false, false, false, 0L, appliedCount, deletedCount,
                reason, new ArrayList<String>(preFailures.keySet())
            ));
            return;
        }
        if (fut == null) {
            String reason = "client resource reloader returned no future";
            if (!preFailures.isEmpty()) {
                reason = reason + "; " + summarizeAssetFailures(preFailures);
            }
            enqueueAssetReloadResultLocked(new AssetReloadResult(
                req.seq(), 200, false, false, false, 0L, appliedCount, deletedCount,
                reason, new ArrayList<String>(preFailures.keySet())
            ));
            return;
        }
        InFlightAssetReload active = new InFlightAssetReload(
            req.seq(), nowNanos, appliedCount, deletedCount, totalDeleted,
            new ArrayList<String>(allChangedUpdated), ownersByModelRef, preFailures, logCursors, fut
        );
        if (fut.isDone()) {
            enqueueAssetReloadResultLocked(finishInFlightAssetReload(active, nowNanos));
        } else {
            this.inFlightAssetReload = active;
        }
    }

    private static Map<String, List<String>> invertModelRefs(Map<String, List<String>> refsByOwner) {
        if (refsByOwner.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, List<String>> out = new HashMap<String, List<String>>();
        for (Map.Entry<String, List<String>> e : refsByOwner.entrySet()) {
            String owner = e.getKey();
            for (String ref : e.getValue()) {
                out.computeIfAbsent(ref, k -> new ArrayList<String>(2)).add(owner);
            }
        }
        return out;
    }

    private static String summarizeAssetFailures(java.util.TreeMap<String, String> failures) {
        if (failures == null || failures.isEmpty()) {
            return "";
        }
        String first = sanitizeAssetReloadReason(failures.firstEntry().getValue());
        int extra = failures.size() - 1;
        if (extra <= 0) {
            return first;
        }
        String suffix = " (+" + extra + " more failed)";
        int maxFirst = Math.max(16, MAX_ASSET_RELOAD_REASON_CHARS - suffix.length());
        if (first.length() > maxFirst) {
            first = truncateUtf16Safe(first, maxFirst - 3) + "...";
        }
        return first + suffix;
    }

    /** Sanitizes an asset-reload reason into a single bounded line with no control characters. */
    static String sanitizeAssetReloadReason(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_ASSET_RELOAD_REASON_CHARS));
        boolean prevSpace = true;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean isCtrlOrWs = c <= 0x20 || c == 0x7F || (c >= 0x80 && c <= 0x9F)
                || c == '\u2028' || c == '\u2029';
            if (isCtrlOrWs) {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(c);
                prevSpace = false;
            }
            if (sb.length() > MAX_ASSET_RELOAD_REASON_CHARS + 8) {
                break;
            }
        }
        int end = sb.length();
        while (end > 0 && sb.charAt(end - 1) == ' ') {
            end--;
        }
        String clean = sb.substring(0, end);
        if (clean.length() > MAX_ASSET_RELOAD_REASON_CHARS) {
            return truncateUtf16Safe(clean, MAX_ASSET_RELOAD_REASON_CHARS - 3) + "...";
        }
        return clean;
    }

    private static String truncateUtf16Safe(String s, int maxChars) {
        if (maxChars <= 0) {
            return "";
        }
        if (s.length() <= maxChars) {
            return s;
        }
        int cut = maxChars;
        if (Character.isHighSurrogate(s.charAt(cut - 1))) {
            cut--;
        }
        return s.substring(0, cut);
    }

    private static List<AssetReloadLogCursor> snapshotAssetReloadLogs(Path gameDir) {
        List<Path> candidates = new ArrayList<Path>(2);
        if (gameDir != null) {
            candidates.add(gameDir.resolve("logs").resolve("latest.log").toAbsolutePath().normalize());
        }
        try {
            Path cwdLog = Paths.get("logs", "latest.log").toAbsolutePath().normalize();
            if (!candidates.contains(cwdLog)) {
                candidates.add(cwdLog);
            }
        } catch (InvalidPathException ignored) {
            // Skip if user.dir cannot produce a valid path.
        }
        List<AssetReloadLogCursor> cursors = new ArrayList<AssetReloadLogCursor>(candidates.size());
        for (Path p : candidates) {
            long offset = 0L;
            if (isSafeRegularLogFile(p)) {
                try {
                    offset = Math.max(0L, Files.size(p));
                } catch (IOException ignored) {
                    offset = 0L;
                }
            }
            cursors.add(new AssetReloadLogCursor(p, offset));
        }
        return cursors;
    }

    private static boolean isSafeRegularLogFile(Path logFile) {
        Path parent = logFile.getParent();
        return parent != null && lstatKind(parent) == 2 && lstatKind(logFile) == 3;
    }

    private static String readAssetReloadLogDelta(AssetReloadLogCursor cursor) {
        if (cursor == null || !isSafeRegularLogFile(cursor.path())) {
            return "";
        }
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(
            cursor.path(), java.nio.file.StandardOpenOption.READ
        )) {
            long size = ch.size();
            long start = cursor.startOffset();
            if (size < start) {
                // Log rotated or was truncated during the reload window.
                start = 0L;
            }
            if (size <= start) {
                return "";
            }
            int toRead = (int) Math.min(size - start, (long) MAX_ASSET_RELOAD_LOG_DELTA_BYTES);
            byte[] buf = new byte[toRead];
            ByteBuffer bb = ByteBuffer.wrap(buf);
            ch.position(start);
            while (bb.hasRemaining()) {
                int n = ch.read(bb);
                if (n < 0) {
                    break;
                }
            }
            return new String(buf, 0, bb.position(), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            return "";
        }
    }

    private enum DevAssetKind {
        MODEL, BLOCKSTATE, ITEM, TEXTURE_PNG, MCMETA, LANG, SOUNDS_JSON, SOUND_OGG,
        ATLAS, FONT, PARTICLE, SHADER, POST_EFFECT, OTHER
    }

    private static final class ChangedAssetTarget {
        final String path;
        final String ns;
        final String fullId;
        final String shortId;
        final String baseFullId;
        final String langCode;
        final DevAssetKind kind;

        ChangedAssetTarget(String path) {
            this.path = path;
            int nsSlash = path.indexOf('/', 7);
            this.ns = path.substring(7, nsSlash);
            String rel = path.substring(nsSlash + 1);
            this.fullId = ns + ":" + rel;
            if (rel.endsWith(".mcmeta")) {
                this.kind = DevAssetKind.MCMETA;
                String base = rel.substring(0, rel.length() - 7);
                this.baseFullId = ns + ":" + base;
                this.shortId = (base.startsWith("textures/") && base.endsWith(".png"))
                    ? (ns + ":" + base.substring(9, base.length() - 4))
                    : null;
                this.langCode = null;
            } else if (rel.startsWith("models/") && rel.endsWith(".json")) {
                this.kind = DevAssetKind.MODEL;
                this.shortId = ns + ":" + rel.substring(7, rel.length() - 5);
                this.baseFullId = null;
                this.langCode = null;
            } else if (rel.startsWith("blockstates/") && rel.endsWith(".json")) {
                this.kind = DevAssetKind.BLOCKSTATE;
                this.shortId = ns + ":" + rel.substring(12, rel.length() - 5);
                this.baseFullId = null;
                this.langCode = null;
            } else if (rel.startsWith("items/") && rel.endsWith(".json")) {
                this.kind = DevAssetKind.ITEM;
                this.shortId = ns + ":" + rel.substring(6, rel.length() - 5);
                this.baseFullId = null;
                this.langCode = null;
            } else if (rel.startsWith("textures/") && rel.endsWith(".png")) {
                this.kind = DevAssetKind.TEXTURE_PNG;
                this.shortId = ns + ":" + rel.substring(9, rel.length() - 4);
                this.baseFullId = null;
                this.langCode = null;
            } else if (rel.startsWith("lang/") && rel.endsWith(".json")) {
                this.kind = DevAssetKind.LANG;
                this.langCode = rel.substring(5, rel.length() - 5);
                this.shortId = null;
                this.baseFullId = null;
            } else if (rel.equals("sounds.json")) {
                this.kind = DevAssetKind.SOUNDS_JSON;
                this.shortId = null;
                this.baseFullId = null;
                this.langCode = null;
            } else if (rel.startsWith("sounds/") && rel.endsWith(".ogg")) {
                this.kind = DevAssetKind.SOUND_OGG;
                this.shortId = ns + ":" + rel.substring(7, rel.length() - 4);
                this.baseFullId = null;
                this.langCode = null;
            } else if (rel.startsWith("atlases/") && rel.endsWith(".json")) {
                this.kind = DevAssetKind.ATLAS;
                this.shortId = ns + ":" + rel.substring(8, rel.length() - 5);
                this.baseFullId = null;
                this.langCode = null;
            } else if (rel.startsWith("font/") && rel.endsWith(".json")) {
                this.kind = DevAssetKind.FONT;
                this.shortId = ns + ":" + rel.substring(5, rel.length() - 5);
                this.baseFullId = null;
                this.langCode = null;
            } else if (rel.startsWith("particles/") && rel.endsWith(".json")) {
                this.kind = DevAssetKind.PARTICLE;
                this.shortId = ns + ":" + rel.substring(10, rel.length() - 5);
                this.baseFullId = null;
                this.langCode = null;
            } else if (rel.startsWith("shaders/")) {
                this.kind = DevAssetKind.SHADER;
                this.shortId = null;
                this.baseFullId = null;
                this.langCode = null;
            } else if (rel.startsWith("post_effect/") && rel.endsWith(".json")) {
                this.kind = DevAssetKind.POST_EFFECT;
                this.shortId = ns + ":" + rel.substring(12, rel.length() - 5);
                this.baseFullId = null;
                this.langCode = null;
            } else {
                this.kind = DevAssetKind.OTHER;
                this.shortId = null;
                this.baseFullId = null;
                this.langCode = null;
            }
        }
    }

    /**
     * Scans vanilla Minecraft 26.4.1 log lines captured during a {@code reloadResourcePacks()}
     * window and returns a sorted map of {@code assets/<ns>/<rel> -> reason} for errors matching
     * the changed assets in {@code changedUpdated} (ignoring unrelated mods and unchanged files).
     */
    static java.util.TreeMap<String, String> matchAssetReloadLogErrors(
        String logDelta,
        java.util.Collection<String> changedUpdated,
        Map<String, List<String>> ownersByModelRef
    ) {
        java.util.TreeMap<String, String> failures = new java.util.TreeMap<String, String>();
        if (logDelta == null || logDelta.isEmpty() || changedUpdated == null || changedUpdated.isEmpty()) {
            return failures;
        }
        List<ChangedAssetTarget> targets = new ArrayList<ChangedAssetTarget>(changedUpdated.size());
        for (String p : changedUpdated) {
            if (VirtualPackV2.isSafeDevAssetPath(p)) {
                targets.add(new ChangedAssetTarget(p));
            }
        }
        if (targets.isEmpty()) {
            return failures;
        }
        List<String> missingModelIds = new ArrayList<String>();
        String[] lines = logDelta.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            if (!raw.isEmpty() && raw.charAt(raw.length() - 1) == '\r') {
                raw = raw.substring(0, raw.length() - 1);
            }
            if (raw.isEmpty() || raw.charAt(0) != '[') {
                continue;
            }
            int[] meta = parseLogHeader(raw);
            if (meta == null) {
                continue;
            }
            boolean isError = meta[0] == 2;
            String msg = raw.substring(meta[1]).trim();
            if (msg.isEmpty() || isRedirectedOrMarrowMessage(msg)) {
                continue;
            }
            String detail = null;
            if (i + 1 < lines.length) {
                detail = extractExceptionSummaryLine(lines[i + 1]);
            }
            String formatted = detail != null ? (msg + ": " + detail) : msg;
            if (msg.startsWith("Missing block model: ")) {
                String missingId = msg.substring("Missing block model: ".length()).trim();
                if (!missingId.isEmpty()) {
                    missingModelIds.add(missingId);
                }
            }
            for (ChangedAssetTarget t : targets) {
                if (failures.containsKey(t.path)) {
                    continue;
                }
                if (matchesChangedAssetLog(t, msg, isError)) {
                    failures.put(t.path, sanitizeAssetReloadReason(formatted));
                }
            }
        }
        if (!missingModelIds.isEmpty() && ownersByModelRef != null && !ownersByModelRef.isEmpty()) {
            for (String missingId : missingModelIds) {
                String targetPath = modelIdToAssetPath(missingId);
                if (targetPath != null && failures.containsKey(targetPath)) {
                    continue;
                }
                List<String> owners = ownersByModelRef.get(missingId);
                if (owners == null) {
                    continue;
                }
                for (String owner : owners) {
                    if (!failures.containsKey(owner)) {
                        failures.put(
                            owner,
                            sanitizeAssetReloadReason(
                                "Missing block model: " + missingId + " (referenced by " + owner + ")"
                            )
                        );
                    }
                }
            }
        }
        return failures;
    }

    /**
     * Parses a Log4j2 {@code [HH:mm:ss] [thread/LEVEL]: msg} (or {@code [thread/LEVEL]: msg}) header.
     * Returns {@code {severity, msgStart}} where severity is {@code 1} for WARN and {@code 2} for
     * ERROR/FATAL, or {@code null} for INFO/DEBUG/non-header lines (preventing chat-line spoofing).
     */
    private static int[] parseLogHeader(String line) {
        int n = line.length();
        int pos = 0;
        int severity = 0;
        int brackets = 0;
        while (pos < n && line.charAt(pos) == '[' && brackets < 4) {
            int close = line.indexOf(']', pos + 1);
            if (close < 0) {
                return null;
            }
            String inside = line.substring(pos + 1, close);
            if (isRedirectedOrMarrowBracket(inside)) {
                return null;
            }
            if (severity == 0) {
                int lvl = classifyLogLevelBracket(inside);
                if (lvl < 0) {
                    return null;
                }
                severity = lvl;
            }
            brackets++;
            pos = close + 1;
            if (pos + 1 < n && line.charAt(pos) == ':' && line.charAt(pos + 1) == ' ') {
                return severity > 0 ? new int[] { severity, pos + 2 } : null;
            }
            if (pos < n && line.charAt(pos) == ' ') {
                pos++;
            } else {
                return null;
            }
        }
        return null;
    }

    private static boolean isRedirectedOrMarrowBracket(String inside) {
        return inside.equals("STDOUT")
            || inside.equals("STDERR")
            || inside.startsWith("Marrow/")
            || inside.equals("Marrow")
            || inside.equals("Marrow WARN")
            || inside.equals("Marrow ERROR")
            || inside.equals("bloodstream-zip");
    }

    private static boolean isRedirectedOrMarrowMessage(String msg) {
        return msg.startsWith("[STDOUT]")
            || msg.startsWith("[STDERR]")
            || msg.startsWith("[Marrow/")
            || msg.startsWith("[Marrow ")
            || msg.startsWith("[Marrow]")
            || msg.startsWith("[bloodstream-zip]");
    }

    /** Returns 2 for ERROR/FATAL, 1 for WARN, -1 for INFO/DEBUG/TRACE, and 0 for non-level brackets. */
    private static int classifyLogLevelBracket(String inside) {
        if (inside.equals("ERROR") || inside.equals("FATAL")
            || inside.endsWith("/ERROR") || inside.endsWith("/FATAL")
            || inside.endsWith(" ERROR") || inside.endsWith(" FATAL")) {
            return 2;
        }
        if (inside.equals("WARN") || inside.endsWith("/WARN") || inside.endsWith(" WARN")) {
            return 1;
        }
        if (inside.equals("INFO") || inside.equals("DEBUG") || inside.equals("TRACE")
            || inside.endsWith("/INFO") || inside.endsWith("/DEBUG") || inside.endsWith("/TRACE")
            || inside.endsWith(" INFO") || inside.endsWith(" DEBUG") || inside.endsWith(" TRACE")) {
            return -1;
        }
        return 0;
    }

    private static String extractExceptionSummaryLine(String nextRaw) {
        if (nextRaw == null || nextRaw.isEmpty()) {
            return null;
        }
        String s = nextRaw.charAt(nextRaw.length() - 1) == '\r'
            ? nextRaw.substring(0, nextRaw.length() - 1)
            : nextRaw;
        if (s.isEmpty() || s.charAt(0) == '[' || s.charAt(0) == '\t' || s.charAt(0) == ' '
            || s.startsWith("at ") || s.startsWith("Caused by:") || s.startsWith("... ")) {
            return null;
        }
        int colon = s.indexOf(':');
        String cls = colon >= 0 ? s.substring(0, colon) : s;
        if (cls.indexOf(' ') >= 0 || (!cls.endsWith("Exception") && !cls.endsWith("Error"))) {
            return null;
        }
        int dot = cls.lastIndexOf('.');
        String simple = dot >= 0 ? cls.substring(dot + 1) : cls;
        return colon >= 0 ? (simple + s.substring(colon)) : simple;
    }

    private static boolean matchesChangedAssetLog(ChangedAssetTarget t, String msg, boolean isError) {
        switch (t.kind) {
            case MODEL -> {
                if (msg.startsWith("Failed to load model ") && containsIdToken(msg, t.fullId)) {
                    return true;
                }
                if (msg.startsWith("Model ") && msg.contains("ignored due to cyclic dependency")
                    && containsIdToken(msg, t.shortId)) {
                    return true;
                }
                if (msg.startsWith("Missing block model: ") && containsIdToken(msg, t.shortId)) {
                    return true;
                }
                if ((msg.startsWith("Unresolved texture references in ")
                    || msg.startsWith("Missing texture references in model ")
                    || msg.startsWith("Missing textures in model "))
                    && containsIdToken(msg, t.shortId)) {
                    return true;
                }
                if ((msg.startsWith("Unable to bake model: ") || msg.startsWith("Unable to bake item model: "))
                    && containsIdToken(msg, t.shortId)) {
                    return true;
                }
            }
            case BLOCKSTATE -> {
                if (msg.startsWith("Failed to load blockstate definition ")
                    && (containsIdToken(msg, t.shortId) || containsIdToken(msg, t.fullId))) {
                    return true;
                }
                if ((msg.startsWith("Missing model for variant: ") || msg.startsWith("Unable to bake model: "))
                    && containsIdToken(msg, t.shortId)) {
                    return true;
                }
            }
            case ITEM -> {
                if ((msg.startsWith("Failed to open item model ")
                    || msg.startsWith("Couldn't parse item model ")
                    || msg.startsWith("Unable to bake item model: "))
                    && (containsIdToken(msg, t.fullId) || containsIdToken(msg, t.shortId))) {
                    return true;
                }
            }
            case TEXTURE_PNG -> {
                if ((msg.startsWith("Using missing texture, unable to load ")
                    || msg.startsWith("Couldn't load texture ")
                    || msg.startsWith("Failed to load palette image ")
                    || msg.startsWith("Unable to find texture ")
                    || msg.startsWith("Missing sprite: "))
                    && (containsIdToken(msg, t.shortId) || containsIdToken(msg, t.fullId))) {
                    return true;
                }
                if (msg.startsWith("Image ") && msg.contains(" is not multiple of frame size ")
                    && (containsIdToken(msg, t.shortId) || containsIdToken(msg, t.fullId))) {
                    return true;
                }
            }
            case MCMETA -> {
                if (msg.startsWith("Unable to parse metadata from ")
                    && ((t.shortId != null && containsIdToken(msg, t.shortId))
                        || containsIdToken(msg, t.baseFullId)
                        || containsIdToken(msg, t.fullId))) {
                    return true;
                }
                if (t.shortId != null && msg.startsWith("Image ")
                    && msg.contains(" is not multiple of frame size ")
                    && containsIdToken(msg, t.shortId)) {
                    return true;
                }
            }
            case LANG -> {
                if (msg.equals("Failed to load translations for " + t.langCode + " from pack " + VIRTUAL_PACK_LOG_ID)) {
                    return true;
                }
                if (msg.startsWith("Couldn't read strings from ")
                    && (containsIdToken(msg, t.fullId) || containsIdToken(msg, t.path))) {
                    return true;
                }
            }
            case SOUNDS_JSON -> {
                if (msg.equals("Invalid sounds.json in resourcepack: '" + VIRTUAL_PACK_LOG_ID + "'")) {
                    return true;
                }
                int evIdx = msg.indexOf(" does not exist, cannot add it to event ");
                if (msg.startsWith("File ") && evIdx > 0) {
                    String ev = msg.substring(evIdx + " does not exist, cannot add it to event ".length()).trim();
                    if (ev.startsWith(t.ns + ":")) {
                        return true;
                    }
                }
            }
            case SOUND_OGG -> {
                if (msg.startsWith("File ") && msg.contains(" does not exist")
                    && containsIdToken(msg, t.fullId)) {
                    return true;
                }
                if ((msg.contains("Invalid Ogg") || msg.contains("Ogg stream")
                    || msg.contains("Corrupt or missing data in bitstream")
                    || msg.startsWith("Failed to ") || msg.startsWith("Unable to ")
                    || msg.startsWith("Couldn't "))
                    && (containsIdToken(msg, t.fullId) || containsIdToken(msg, t.path))) {
                    return true;
                }
            }
            case ATLAS -> {
                if (msg.startsWith("Failed to parse atlas definition ")
                    && (containsIdToken(msg, t.fullId) || containsIdToken(msg, t.shortId))) {
                    return true;
                }
            }
            case FONT -> {
                if ((msg.startsWith("Unable to load font ") || msg.startsWith("Failed to load builder "))
                    && (containsIdToken(msg, t.shortId) || containsIdToken(msg, t.fullId))) {
                    return true;
                }
            }
            case PARTICLE -> {
                if (msg.startsWith("Missing particle sprites: ") && containsIdToken(msg, t.shortId)) {
                    return true;
                }
            }
            case SHADER -> {
                if ((msg.startsWith("Failed to load shader source at ")
                    || msg.startsWith("Couldn't read shader file "))
                    && containsIdToken(msg, t.fullId)) {
                    return true;
                }
            }
            case POST_EFFECT -> {
                if ((msg.startsWith("Failed to parse post chain at ")
                    || msg.startsWith("Failed to load post chain: "))
                    && (containsIdToken(msg, t.fullId) || containsIdToken(msg, t.shortId))) {
                    return true;
                }
            }
            case OTHER -> {
                // Handled by the exact full-ID check below.
            }
        }
        if (t.kind == DevAssetKind.TEXTURE_PNG && msg.startsWith("Unable to parse metadata from ")) {
            return false;
        }
        if (msg.startsWith("Couldn't parse data file ") && containsIdToken(msg, t.fullId)) {
            return true;
        }
        return isError && (containsIdToken(msg, t.fullId) || containsIdToken(msg, t.path));
    }

    private static boolean containsIdToken(String text, String token) {
        if (token == null || token.isEmpty()) {
            return false;
        }
        int from = 0;
        int tlen = token.length();
        int n = text.length();
        while (from <= n - tlen) {
            int idx = text.indexOf(token, from);
            if (idx < 0) {
                return false;
            }
            boolean leftOk = idx == 0 || !isIdChar(text.charAt(idx - 1), true);
            int end = idx + tlen;
            boolean rightOk = end == n || !isIdChar(text.charAt(end), false);
            if (leftOk && rightOk) {
                return true;
            }
            from = idx + 1;
        }
        return false;
    }

    private static boolean isIdChar(char c, boolean includeColon) {
        return (c >= 'a' && c <= 'z')
            || (c >= 'A' && c <= 'Z')
            || (c >= '0' && c <= '9')
            || c == '_' || c == '.' || c == '/' || c == '-'
            || (includeColon && c == ':');
    }

    private static String modelIdToAssetPath(String modelId) {
        int colon = modelId.indexOf(':');
        if (colon <= 0 || colon + 1 >= modelId.length()) {
            return null;
        }
        String candidate = "assets/" + modelId.substring(0, colon) + "/models/" + modelId.substring(colon + 1) + ".json";
        return VirtualPackV2.isSafeDevAssetPath(candidate) ? candidate : null;
    }

    private static boolean isConfinedDevAssetNoSymlink(Path gameDir, String rel, boolean requireExistingFile) {
        if (gameDir == null || !VirtualPackV2.isSafeDevAssetPath(rel)) {
            return false;
        }
        Path cur = gameDir.resolve(".marrow");
        int k0 = lstatKind(cur);
        if (k0 == 1) return !requireExistingFile;
        if (k0 != 2) return false;
        cur = cur.resolve("dev");
        int k1 = lstatKind(cur);
        if (k1 == 1) return !requireExistingFile;
        if (k1 != 2) return false;
        int start = 0;
        int len = rel.length();
        while (start <= len) {
            int slash = rel.indexOf('/', start);
            boolean last = slash < 0;
            String seg = last ? rel.substring(start) : rel.substring(start, slash);
            cur = cur.resolve(seg);
            int k = lstatKind(cur);
            if (k == 1) {
                return !requireExistingFile;
            }
            if (last) {
                return k == 3;
            }
            if (k != 2) {
                return false;
            }
            start = slash + 1;
        }
        return !requireExistingFile;
    }

    private static int lstatKind(Path p) {
        try {
            java.nio.file.attribute.BasicFileAttributes a = Files.readAttributes(
                p,
                java.nio.file.attribute.BasicFileAttributes.class,
                java.nio.file.LinkOption.NOFOLLOW_LINKS
            );
            if (a.isSymbolicLink() || a.isOther()) {
                return 4;
            }
            if (a.isDirectory()) {
                return 2;
            }
            if (a.isRegularFile()) {
                return 3;
            }
            return 4;
        } catch (java.nio.file.NoSuchFileException ex) {
            return 1;
        } catch (IOException ex) {
            return 0;
        }
    }

    private static byte[] readBoundedFile(Path file, int maxBytes) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > maxBytes - total) {
                    throw new VirtualPackV2.DevAssetLimitException("asset exceeds limit");
                }
                out.write(buf, 0, n);
                total += n;
            }
            return out.toByteArray();
        }
    }

    /** Appends {@code value} as a properly escaped JSON string literal (including quotes). */
    public static void appendJsonString(StringBuilder sb, String value) {
        sb.append('"');
        if (value != null) {
            for (int i = 0; i < value.length(); i++) {
                char ch = value.charAt(i);
                switch (ch) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\b' -> sb.append("\\b");
                    case '\f' -> sb.append("\\f");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (ch < 0x20) {
                            sb.append("\\u00");
                            final String hex = "0123456789abcdef";
                            sb.append(hex.charAt((ch >> 4) & 0xF));
                            sb.append(hex.charAt(ch & 0xF));
                        } else {
                            sb.append(ch);
                        }
                    }
                }
            }
        }
        sb.append('"');
    }

    /**
     * Appends the opening fields of one {@code blocks} entry (without the closing {@code '}'}) so
     * callers can optionally append {@code ,"props":{...}} before closing the object.
     */
    public static void appendWorldProbeBlockPrefix(
        StringBuilder sb,
        int dim,
        int x,
        int y,
        int z,
        String blockId
    ) {
        sb.append("{\"dim\":").append(dim)
          .append(",\"pos\":[").append(x).append(',').append(y).append(',').append(z)
          .append("],\"block\":");
        appendJsonString(sb, blockId != null && !blockId.isEmpty() ? blockId : "minecraft:air");
    }

    /**
     * Appends one typed JSON block-state property value: JSON boolean for {@link Boolean}, JSON
     * integer for {@link Integer}, and an escaped JSON string using {@code fallbackName} otherwise.
     */
    public static void appendWorldProbePropValue(StringBuilder sb, Object value, String fallbackName) {
        if (value instanceof Boolean b) {
            sb.append(b.booleanValue() ? "true" : "false");
        } else if (value instanceof Integer n) {
            sb.append(n.intValue());
        } else {
            appendJsonString(sb, fallbackName != null ? fallbackName : String.valueOf(value));
        }
    }

    /** Wires this runtime's shared addresses, error sink, and hook callbacks into {@code com.marrow.bridge.MarrowBridge}. */
    public synchronized void installIntoBridge() {
        if (backend.isBound() && !offHeapAddressesReady && !offHeapRebindFailed) {
            ensureOffHeapAddressesBound();
        }
        syncProxyFactories();
        BridgeAdapter adapter = new BridgeAdapter(this);
        this.bridgeAdapter = adapter;
        this.bridgeInstalled = true;
        adapter.install();
        publishBridgeAddresses();
    }

    /** Detaches this runtime from {@code com.marrow.bridge.MarrowBridge}. */
    public synchronized void uninstallFromBridge() {
        if (!bridgeInstalled) {
            return;
        }
        bridgeInstalled = false;
        Object adapter = this.bridgeAdapter;
        this.bridgeAdapter = null;
        if (adapter instanceof BridgeAdapter) {
            ((BridgeAdapter) adapter).uninstall();
        }
    }

    private void publishBridgeAddresses() {
        if (bridgeInstalled) {
            BridgeAdapter.publishAddresses(hostFrame.address(), rings, packetArenaAddress(), activeHooksMask);
        }
    }

    private static float clampColor01(float v) {
        if (!Float.isFinite(v) || v <= 0.0f) {
            return 0.0f;
        }
        return v >= 1.0f ? 1.0f : v;
    }

    private static float sanitizeFiniteFloat(float v) {
        if (!Float.isFinite(v) || v == 0.0f) {
            return 0.0f;
        }
        return v;
    }

    private void clearShaderStageFbosLocked() {
        if (hasShaderStageFbos) {
            Arrays.fill(lastShaderStageFbos, 0);
            hasShaderStageFbos = false;
        }
    }

    int packWaterEntityId() { return packWaterEntityId; }
    void setPackWaterEntityId(int id) {
        int next = Math.max(0, id);
        this.packWaterEntityId = next;
    }
    int packLavaEntityId() { return packLavaEntityId; }
    void setPackLavaEntityId(int id) { this.packLavaEntityId = Math.max(0, id); }
    int blockMapEpoch() { return blockMapEpoch; }
    void setBlockMapEpoch(int epoch) { this.blockMapEpoch = epoch; }
    int packBlockRuleCount() { return packBlockRuleCount; }

    private void pollBlockEntityLutLocked(int epoch) {
        if (shutdownDone || !backend.isBound()) {
            clearBlockEntityLutLocked();
            return;
        }
        int byteLen = 0;
        byte[] raw = null;
        boolean clearLut = false;
        boolean markQueried = false;
        String badLengthMsg = null;
        synchronized (queryLock) {
            long need = backend.query(HostAbi.QUERY_SHADER_BLOCK_ENTITY_LUT, 0L, 0L, 0L);
            if (need <= 0L) {
                markQueried = true;
                clearLut = true;
            } else if ((need & 1L) != 0L || need > MAX_BLOCK_ENTITY_LUT_BYTES) {
                badLengthMsg = "QUERY_SHADER_BLOCK_ENTITY_LUT returned invalid byte length " + need;
                markQueried = true;
                clearLut = true;
            } else {
                if (queryBuf.byteSize() < need) {
                    long cap = Math.max(4096L, queryBuf.byteSize());
                    while (cap < need && cap < MAX_BLOCK_ENTITY_LUT_BYTES) {
                        cap = Math.min(MAX_BLOCK_ENTITY_LUT_BYTES, cap * 2L);
                    }
                    if (cap < need) {
                        cap = need;
                    }
                    OffHeapRegion grown = backend.allocAligned(cap, HostAbi.ALIGNMENT);
                    if (grown != null) {
                        queryBuf = grown;
                    }
                }
                if (queryBuf == null || queryBuf.address() == 0L || queryBuf.byteSize() < need) {
                    blockEntityLutQueried = false;
                    return;
                }
                long got = backend.query(HostAbi.QUERY_SHADER_BLOCK_ENTITY_LUT, 0L, queryBuf.address(), need);
                if (got <= 0L) {
                    markQueried = true;
                    clearLut = true;
                } else if (got != need) {
                    badLengthMsg = "QUERY_SHADER_BLOCK_ENTITY_LUT returned " + got
                        + " bytes (expected " + need + ")";
                    clearLut = true;
                } else {
                    backend.acquireFence();
                    byteLen = (int) need;
                    raw = this.blockEntityLutBytesScratch;
                    if (raw == null || raw.length < byteLen) {
                        raw = new byte[byteLen];
                        this.blockEntityLutBytesScratch = raw;
                    }
                    queryBuf.getBytes(0L, raw, 0, byteLen);
                }
            }
        }
        if (badLengthMsg != null) {
            diagRing.warn("SHADER_BLOCK_ENTITY_LUT_BAD_LENGTH", badLengthMsg);
        }
        if (markQueried) {
            blockEntityLutQueried = true;
            blockEntityLutQueriedEpoch = epoch;
        }
        if (clearLut) {
            if (!markQueried) {
                blockEntityLutQueried = false;
            }
            clearBlockEntityLutLocked();
            return;
        }
        int count = byteLen >>> 1;
        short[] lut = this.blockEntityLutScratch;
        if (lut == null || lut.length != count) {
            lut = new short[count];
            this.blockEntityLutScratch = lut;
        }
        boolean anyNonZero = false;
        for (int i = 0; i < count; i++) {
            int lo = raw[i << 1] & 0xFF;
            int hi = raw[(i << 1) + 1] & 0xFF;
            short v = (short) ((hi << 8) | lo);
            lut[i] = v;
            if (v != 0) {
                anyNonZero = true;
            }
        }
        blockEntityLutQueried = true;
        blockEntityLutQueriedEpoch = epoch;
        if (!anyNonZero) {
            clearBlockEntityLutLocked();
            return;
        }
        boolean wasNonEmpty = this.hasBlockEntityLut;
        int prevPublishedEpoch = this.blockEntityLutEpoch;
        short[] prevSnap = this.cachedBlockEntityLut;
        boolean epochChanged = !wasNonEmpty || prevPublishedEpoch != epoch;
        boolean contentChanged = !wasNonEmpty || prevSnap == null || !Arrays.equals(prevSnap, lut);
        if (!epochChanged && !contentChanged) {
            return;
        }
        short[] snapshot = lut.clone();
        this.cachedBlockEntityLut = snapshot;
        this.blockEntityLutEpoch = epoch;
        this.hasBlockEntityLut = true;
        BlockEntityLutListener listener = this.blockEntityLutListener;
        if (listener != null) {
            notifyBlockEntityLutListener(listener, epoch, snapshot);
        }
        requestClientChunkRebuild();
    }

    private void clearBlockEntityLutLocked() {
        boolean wasNonEmpty = this.hasBlockEntityLut;
        this.hasBlockEntityLut = false;
        this.blockEntityLutEpoch = 0;
        this.cachedBlockEntityLut = null;
        if (!wasNonEmpty) {
            return;
        }
        BlockEntityLutListener listener = this.blockEntityLutListener;
        if (listener != null) {
            notifyBlockEntityLutListener(listener, 0, null);
        }
        requestClientChunkRebuild();
    }

    private void notifyBlockEntityLutListener(BlockEntityLutListener listener, int epoch, short[] lut) {
        try {
            listener.onBlockEntityLutChanged(epoch, lut);
        } catch (Throwable t) {
            rethrowIfVmError(t);
            diagRing.warn("BLOCK_ENTITY_LUT_LISTENER_FAIL", "Block entity LUT listener failed: " + t);
        }
    }

    /** Returns {@code true} when {@code m} is 16 finite floats that are neither all-zero nor identity. */
    static boolean isPopulatedProjectionMatrix(float[] m) {
        return isNonZeroFiniteMatrix(m) && !isIdentityMatrix(m);
    }

    private static boolean isNonZeroFiniteMatrix(float[] m) {
        if (m == null || m.length < 16) {
            return false;
        }
        boolean anyNonZero = false;
        for (int i = 0; i < 16; i++) {
            float v = m[i];
            if (!Float.isFinite(v)) {
                return false;
            }
            if (v != 0.0f) {
                anyNonZero = true;
            }
        }
        return anyNonZero;
    }

    private static boolean isIdentityMatrix(float[] m) {
        for (int i = 0; i < 16; i++) {
            float expected = (i % 5 == 0) ? 1.0f : 0.0f;
            if (Math.abs(m[i] - expected) > 1.0e-6f) {
                return false;
            }
        }
        return true;
    }

    private static void readMat4FromHostFrame(OffHeapRegion frame, long off, float[] dst) {
        for (int i = 0; i < 16; i++) {
            dst[i] = frame.getFloat(off + (long) i * 4L);
        }
    }

    /** Delegates a patched {@code glBindFramebuffer} call to {@link ShaderGbufferBridge#interceptBindFramebuffer(int, int)}. */
    public int onGlBindFramebuffer(int target, int fbo) {
        if (shutdownDone) {
            return fbo;
        }
        return fbo;
    }

    /** Syncs {@code MarrowBridge.gbufferInterceptActive} strictly to active in-stage/shadow state. */
    void syncGbufferInterceptActive() {
        BridgeAdapter.setGbufferInterceptActive(false);
    }

    interface ShadowPass121Hook {
        void onBeforeTerrainDraw(
            Object levelRenderer,
            Object renderType,
            double camX,
            double camY,
            double camZ,
            Object modelView,
            Object projection
        );
    }

    int gbufferShadowFbo() {
        return gbufferShadowFbo;
    }

    void setShaderDisableListener(Runnable listener) {
        this.shaderDisableListener = listener;
    }

    void setShadowPass121Hook(ShadowPass121Hook hook) {
        this.shadowPass121Hook = hook;
    }

    /** Listener notified when the decoded {@code u16} {@code mc_Entity} block-state LUT changes or clears. */
    interface BlockEntityLutListener {
        void onBlockEntityLutChanged(int epoch, short[] lut);
    }

    void setBlockEntityLutListener(BlockEntityLutListener listener) {
        int epoch = 0;
        short[] snapshot = null;
        synchronized (this) {
            this.blockEntityLutListener = listener;
            if (!shutdownDone && listener != null && this.hasBlockEntityLut
                    && this.cachedBlockEntityLut != null && this.cachedBlockEntityLut.length > 0) {
                epoch = this.blockEntityLutEpoch;
                snapshot = this.cachedBlockEntityLut;
            }
        }
        if (listener != null && snapshot != null) {
            notifyBlockEntityLutListener(listener, epoch, snapshot);
        }
    }

    boolean hasBlockEntityLut() { return this.hasBlockEntityLut; }
    int blockEntityLutEpoch() { return this.blockEntityLutEpoch; }
    short[] blockEntityLutSnapshot() {
        short[] snap = this.cachedBlockEntityLut;
        return snap != null ? snap.clone() : null;
    }

    void setLastHudPollNanosForTest(long nanos) {
        this.lastHudPollNanos = nanos;
    }

    private void syncGbufferBridgeListener(boolean enabled) {
        Object adapter = this.bridgeAdapter;
        if (bridgeInstalled && adapter instanceof BridgeAdapter) {
            ((BridgeAdapter) adapter).setGbufferEnabled(enabled);
        }
    }

    /** Serializes a compact RFC 8259 JSON snapshot of this runtime's state. */
    public String toStatusJson() {
        StringBuilder sb = new StringBuilder(384);
        sb.append("{\"ok\":true")
            .append(",\"abiVersion\":").append(HostAbi.ABI_VERSION)
            .append(",\"abiSchemaHash\":\"0x").append(Long.toHexString(HostAbi.ABI_SCHEMA_HASH)).append('"')
            .append(",\"javaFeature\":").append(NativeBackend.javaFeatureVersion())
            .append(",\"backend\":");
        HostDiagRing.appendJsonString(sb, backend.backendName());
        sb.append(",\"bound\":").append(backend.isBound())
            .append(",\"initialized\":").append(initialized)
            .append(",\"mcVersion\":").append(mcVersion)
            .append(",\"headless\":").append(headless)
            .append(",\"agent\":").append(agentEnabled)
            .append(",\"server\":").append(dedicatedServer)
            .append(",\"frameBytes\":").append(hostFrame.byteSize())
            .append(",\"mountedClots\":").append(mountedClotCount)
            .append(",\"discoveredClots\":").append(discoveredClotCount)
            .append(",\"mappingEntries\":0")
            .append(",\"identityMappings\":true")
            .append(",\"mcptEntries\":0")
            .append(",\"itemDefs\":").append(itemDefs.length)
            .append(",\"shapeEntries\":").append(shapeReader.entryCount())
            .append(",\"diagSize\":").append(diagRing.size())
            .append(",\"activeHooksMask\":\"0x").append(Long.toHexString(activeHooksMask)).append('"')
            .append('}');
        return sb.toString();
    }

    private static boolean isKnownCommandOpcode(int opcode) {
        return opcode >= HostAbi.CMD_SET_BLOCK && opcode <= HostAbi.CMD_SYNTH_KEY;
    }

    /** Returns the canonical {@code CMD_*} name for a {@link HostAbi} command opcode, or {@code "CMD_UNKNOWN"}. */
    public static String commandName(int opcode) {
        return switch (opcode) {
            case HostAbi.CMD_SET_BLOCK -> "CMD_SET_BLOCK";
            case HostAbi.CMD_CHAT -> "CMD_CHAT";
            case HostAbi.CMD_SOUND -> "CMD_SOUND";
            case HostAbi.CMD_TELEPORT -> "CMD_TELEPORT";
            case HostAbi.CMD_EXEC -> "CMD_EXEC";
            case HostAbi.CMD_CURSOR -> "CMD_CURSOR";
            case HostAbi.CMD_NET_SEND -> "CMD_NET_SEND";
            case HostAbi.CMD_BLOCK_BATCH -> "CMD_BLOCK_BATCH";
            case HostAbi.CMD_INVENTORY_DELTA -> "CMD_INVENTORY_DELTA";
            case HostAbi.CMD_DROP_ITEMS -> "CMD_DROP_ITEMS";
            case HostAbi.CMD_OPEN_SCREEN -> "CMD_OPEN_SCREEN";
            case HostAbi.CMD_PARTICLE_BATCH -> "CMD_PARTICLE_BATCH";
            case HostAbi.CMD_DIRTY_CHUNK -> "CMD_DIRTY_CHUNK";
            case HostAbi.CMD_BAKE_ICON -> "CMD_BAKE_ICON";
            case HostAbi.CMD_CLIPBOARD -> "CMD_CLIPBOARD";
            case HostAbi.CMD_ENTITY_SPAWN -> "CMD_ENTITY_SPAWN";
            case HostAbi.CMD_ENTITY_DESPAWN -> "CMD_ENTITY_DESPAWN";
            case HostAbi.CMD_ENTITY_SYNC -> "CMD_ENTITY_SYNC";
            case HostAbi.CMD_APPLY_DAMAGE -> "CMD_APPLY_DAMAGE";
            case HostAbi.CMD_EFFECT_SYNC -> "CMD_EFFECT_SYNC";
            case HostAbi.CMD_STACK_MUTATE -> "CMD_STACK_MUTATE";
            case HostAbi.CMD_GRANT_ADVANCEMENT -> "CMD_GRANT_ADVANCEMENT";
            case HostAbi.CMD_ADD_STAT -> "CMD_ADD_STAT";
            case HostAbi.CMD_STORAGE_TRANSFER -> "CMD_STORAGE_TRANSFER";
            case HostAbi.CMD_SELECT_HOTBAR -> "CMD_SELECT_HOTBAR";
            case HostAbi.CMD_SET_PLAYER_SLOT -> "CMD_SET_PLAYER_SLOT";
            case HostAbi.CMD_SET_CARRIED -> "CMD_SET_CARRIED";
            case HostAbi.CMD_CONSUME_HELD -> "CMD_CONSUME_HELD";
            case HostAbi.CMD_DROP_ITEM -> "CMD_DROP_ITEM";
            case HostAbi.CMD_SPAWN_WORLD_ITEM -> "CMD_SPAWN_WORLD_ITEM";
            case HostAbi.CMD_MARK_SECTION_DIRTY -> "CMD_MARK_SECTION_DIRTY";
            case HostAbi.CMD_PLAY_SOUND_OGG -> "CMD_PLAY_SOUND_OGG";
            case HostAbi.CMD_WORLD_MIRROR_SYNC -> "CMD_WORLD_MIRROR_SYNC";
            case HostAbi.CMD_COMPONENT_INTERN -> "CMD_COMPONENT_INTERN";
            case HostAbi.CMD_PORT_MIRROR_SYNC -> "CMD_PORT_MIRROR_SYNC";
            case HostAbi.CMD_SYNTH_MOUSE -> "CMD_SYNTH_MOUSE";
            case HostAbi.CMD_CHUNK_FORCE -> "CMD_CHUNK_FORCE";
            case HostAbi.CMD_MRHI_SUBMIT -> "CMD_MRHI_SUBMIT";
            case HostAbi.CMD_MRHI_RESOURCE -> "CMD_MRHI_RESOURCE";
            case HostAbi.CMD_INPUT_WRITE -> "CMD_INPUT_WRITE";
            case HostAbi.CMD_ACT -> "CMD_ACT";
            case HostAbi.CMD_SYNTH_KEY -> "CMD_SYNTH_KEY";
            case HostAbi.CMD_WRAP -> "CMD_WRAP";
            default -> "CMD_UNKNOWN";
        };
    }

    /** Encodes one 8-byte {@code CmdHeader} followed by its raw payload bytes for {@link DualSpscRing}. */
    public static byte[] encodeCommandRecord(int opcode, int flags, byte[] payload, int off, int len) {
        if (len < 0) {
            throw new IllegalArgumentException("Negative payload length: " + len);
        }
        if (len > 0 && (payload == null || off < 0 || off > payload.length - len)) {
            throw new IndexOutOfBoundsException("Invalid payload slice: off=" + off + " len=" + len);
        }
        byte[] out = new byte[(int) HostAbi.CMD_HEADER_BYTES + len];
        putU16Le(out, 0, opcode);
        putU16Le(out, 2, flags);
        Xxh64.putLe32(out, 4, len);
        if (len > 0) {
            System.arraycopy(payload, off, out, (int) HostAbi.CMD_HEADER_BYTES, len);
        }
        return out;
    }

    /** Encodes one 24-byte header + {@code slots.length * 40}-byte {@link HostAbi#CMD_PORT_MIRROR_SYNC} payload. */
    public static byte[] encodePortMirrorSyncPayload(
        int dim, int face, int kind, long pos64, long generation, PortMirrorContainer.Slot[] slots
    ) {
        int count = slots == null ? 0 : slots.length;
        byte[] out = new byte[CMD_PORT_MIRROR_HEADER_BYTES + count * PortMirrorContainer.PORT_SLOT_LE_BYTES];
        Xxh64.putLe32(out, 0, dim);
        out[4] = (byte) face;
        out[5] = (byte) kind;
        putU16Le(out, 6, count);
        putLe64(out, 8, pos64);
        putLe64(out, 16, generation);
        for (int i = 0; i < count; i++) {
            PortMirrorContainer.Slot s = slots[i] != null ? slots[i] : PortMirrorContainer.Slot.EMPTY;
            s.encodeLe(out, CMD_PORT_MIRROR_HEADER_BYTES + i * PortMirrorContainer.PORT_SLOT_LE_BYTES);
        }
        return out;
    }

    /** Encodes one 16-byte {@link HostAbi#CMD_OPEN_SCREEN} payload: player:u16, screen:u16, dim:i32, pos64:u64. */
    public static byte[] encodeOpenScreenPayload(int player, int screenId, int dim, long pos64) {
        byte[] out = new byte[CMD_OPEN_SCREEN_BYTES];
        putU16Le(out, 0, player);
        putU16Le(out, 2, screenId);
        Xxh64.putLe32(out, 4, dim);
        putLe64(out, 8, pos64);
        return out;
    }

    /** Encodes one 16-byte header + canonical component bytes for {@link HostAbi#CMD_COMPONENT_INTERN}. */
    public static byte[] encodeComponentInternPayload(int metaId, int codecFlags, byte[] canonical) {
        int len = canonical == null ? 0 : canonical.length;
        byte[] out = new byte[CMD_COMPONENT_INTERN_HEADER_BYTES + len];
        Xxh64.putLe32(out, 0, metaId);
        Xxh64.putLe32(out, 4, codecFlags);
        long hash = len == 0 ? Xxh64.hash(new byte[0], 0L) : Xxh64.hash(canonical, 0L);
        putLe64(out, 8, hash);
        if (len > 0) {
            System.arraycopy(canonical, 0, out, CMD_COMPONENT_INTERN_HEADER_BYTES, len);
        }
        return out;
    }

    /** Encodes one structured diagnostic record for {@code rings.diag}. */
    public static byte[] encodeNativeDiagRecord(HostDiagRing.Severity severity, int modSlot, String code, String message) {
        byte[] codeBytes = (code == null ? "" : code).getBytes(StandardCharsets.UTF_8);
        byte[] msgBytes = (message == null ? "" : message).getBytes(StandardCharsets.UTF_8);
        int cLen = Math.min(codeBytes.length, 0xFFFF);
        int mLen = Math.min(msgBytes.length, 0xFFFF);
        byte[] out = new byte[NATIVE_DIAG_HEADER_BYTES + cLen + mLen];
        out[0] = (byte) (severity == null ? 0 : severity.level());
        out[1] = 0;
        putU16Le(out, 2, modSlot);
        putU16Le(out, 4, cLen);
        putU16Le(out, 6, mLen);
        System.arraycopy(codeBytes, 0, out, NATIVE_DIAG_HEADER_BYTES, cLen);
        System.arraycopy(msgBytes, 0, out, NATIVE_DIAG_HEADER_BYTES + cLen, mLen);
        return out;
    }

    /** Encodes one 16-byte {@code EventRecord} into {@code dst[off .. off + 16)}. */
    public static void encodeEventRecord(byte[] dst, int off, int kind, int mods, int a, int b, int c) {
        putU16Le(dst, off, kind);
        putU16Le(dst, off + 2, mods);
        Xxh64.putLe32(dst, off + 4, a);
        Xxh64.putLe32(dst, off + 8, b);
        Xxh64.putLe32(dst, off + 12, c);
    }

    static int readU16Le(byte[] d, int i) {
        return (d[i] & 0xFF) | ((d[i + 1] & 0xFF) << 8);
    }

    static void putU16Le(byte[] d, int i, int v) {
        d[i] = (byte) v;
        d[i + 1] = (byte) (v >>> 8);
    }

    static void putLe64(byte[] d, int i, long v) {
        Xxh64.putLe32(d, i, (int) v);
        Xxh64.putLe32(d, i + 4, (int) (v >>> 32));
    }

    // Accessors for all owned components and state.
    public NativeBackend backend() { return backend; }
    public Path gameDir() { return gameDir; }

    public Path worldDir() { return worldDir; }
    public int mcVersion() { return mcVersion; }
    public boolean isHeadless() { return headless; }
    public boolean isAgentEnabled() { return agentEnabled; }
    public boolean isDedicatedServer() { return dedicatedServer; }
    /** Returns the immutable startup {@code -Dmarrow.dev} flag (captured once at construction). */
    public boolean isDevMode() { return devMode; }
    /** Returns the immutable startup {@code -Dmarrow.dev.auto_confirm} flag (captured once at construction). */
    public boolean isDevAutoConfirm() { return devAutoConfirm; }
    /** Returns the immutable list of {@code .clot} paths recorded on the first {@link #mountClots} call. */
    public List<Path> localBaselineClots() {
        List<Path> base = localBaselineClots;
        return base != null ? base : List.of();
    }
    /** Returns {@code true} once the initial local baseline {@code .clot} list has been recorded. */
    public boolean hasLocalBaselineClots() { return localBaselineClots != null; }
    /** Returns the monotonic pack epoch incremented on every pack mount or swap. */
    public long packEpoch() { return packEpoch.get(); }
    /** Atomically increments and returns the monotonic pack epoch. */
    public long bumpPackEpoch() { return packEpoch.incrementAndGet(); }
    public boolean isInitialized() { return initialized; }
    public boolean isShutdown() { return shutdownDone; }
    public boolean isHudActive() { return hudActive; }
    public long lastHudPollNanos() { return lastHudPollNanos; }
    public boolean isContentLoaded() { return contentLoaded; }
    public boolean hasContentDefs() { return hasContentDefs; }
    public int clientDimension() { return clientDimensionId; }
    public int serverDimension() { return serverDimensionId; }
    public boolean isBridgeInstalled() { return bridgeInstalled; }
    // Perf hooks 40..44 (terrain rebuild/draw, entity cull, HUD cache, state dedup) are dispatched
    // on the 20 Hz client tick rather than per rendered frame, so they stay out of this mask.
    private static final long RENDER_FRAME_HOOKS_MASK =
        HostAbi.HOOK_FRAME_BEGIN
            | HostAbi.HOOK_WORLD_SHADOW
            | HostAbi.HOOK_WORLD_GBUFFER
            | HostAbi.HOOK_WORLD_DEFERRED
            | HostAbi.HOOK_WORLD_TRANSLUCENT
            | HostAbi.HOOK_WORLD_RENDER_INSTANCED
            | HostAbi.HOOK_WORLD_POST
            | HostAbi.HOOK_HUD_2D
            | HostAbi.HOOK_FRAME_END;

    public long activeHooksMask() { return activeHooksMask; }

    /** Returns the cached union of active engine capability bits ({@code HostAbi.CAP_*}) published by native. */
    public long activeCapsMask() { return activeCapsMask; }

    /** Returns {@code true} when any enabled, non-quarantined mod holds {@link HostAbi#CAP_WORLD_READ}. */
    public boolean isWorldReadActive() {
        return (activeCapsMask & HostAbi.CAP_WORLD_READ) != 0L;
    }

    /** Returns {@code true} when any enabled, non-quarantined mod holds {@link HostAbi#CAP_NET}. */
    public boolean isNetActive() {
        return (activeCapsMask & HostAbi.CAP_NET) != 0L;
    }

    /** Returns {@code true} on a client when any enabled, non-quarantined mod holds {@link HostAbi#CAP_WORLD_READ}. */
    public boolean isBlockAckMirrorActive() {
        return !isDedicatedServer() && isWorldReadActive();
    }

    /** Returns {@code true} on a client when any enabled, non-quarantined mod holds {@link HostAbi#CAP_WORLD_READ}. */
    public boolean isBlockAppearanceActive() {
        return !isDedicatedServer() && isWorldReadActive();
    }

    /**
     * Returns {@code true} when any enabled, non-quarantined mod holds {@link HostAbi#CAP_WORLD_READ}
     * or {@link HostAbi#CAP_WORLD_WRITE}, so vanilla container ports must be mirrored.
     */
    public boolean isPortMirrorActive() {
        return (activeCapsMask & (HostAbi.CAP_WORLD_READ | HostAbi.CAP_WORLD_WRITE)) != 0L;
    }

    /** Returns {@code true} on a client when any enabled, non-quarantined mod holds {@link HostAbi#CAP_HUD}. */
    public boolean isHudMirrorActive() {
        return !isDedicatedServer() && (activeCapsMask & HostAbi.CAP_HUD) != 0L;
    }

    /**
     * Returns {@code true} on a client when any enabled, non-quarantined mod holds
     * {@link HostAbi#CAP_HUD} or {@link HostAbi#CAP_INPUT_WRITE}, so vanilla sign/book editor
     * state is mirrored even for {@code .InputWrite}-only mods.
     */
    public boolean isScreenEditorMirrorActive() {
        return !isDedicatedServer()
            && (activeCapsMask & (HostAbi.CAP_HUD | HostAbi.CAP_INPUT_WRITE)) != 0L;
    }

    /** Returns {@code true} when any active mod holds {@link HostAbi#CAP_WORLD_READ} or {@link HostAbi#CAP_WORLD_WRITE}. */
    public boolean isEntityMirrorActive() {
        return (activeCapsMask & (HostAbi.CAP_WORLD_READ | HostAbi.CAP_WORLD_WRITE)) != 0L;
    }

    /** Returns {@code true} when any per-frame render, HUD, or frame-lifecycle hook is currently active. */
    public boolean isRenderFrameActive() {
        return (activeHooksMask & RENDER_FRAME_HOOKS_MASK) != 0L;
    }

    /** Returns {@code true} on a client when any enabled, non-quarantined mod holds {@link HostAbi#CAP_RENDER}. */
    public boolean isRenderCapActive() {
        return !isDedicatedServer() && (activeCapsMask & HostAbi.CAP_RENDER) != 0L;
    }

    /** Returns {@code true} when native terrain draw dispatch ({@link HostAbi#HOOK_TERRAIN_DRAW}) is active. */
    boolean isTerrainDrawActive() {
        return (activeHooksMask & HostAbi.HOOK_TERRAIN_DRAW) != 0L;
    }

    /** Returns {@code true} when a mod holds {@link HostAbi#CAP_WORLD_READ}, so changed chunk sections must be ingested. */
    public boolean isTerrainIngestActive() {
        return (activeCapsMask & HostAbi.CAP_WORLD_READ) != 0L;
    }

    /** Returns whether terrain keeps its native draw path while a shader pack is active ({@value #CFG_TERRAIN_SHADED_MDI}, on by default). */
    boolean isShadedTerrainEnabled() {
        return shadedTerrainEnabled;
    }

    /** Shader packs may still draw vanilla sections, so the G-buffer must be free. */
    private boolean nativeTerrainReplacesVanilla() {
        return isTerrainDrawActive()
            && MarrowBridge.gbufferListener == null
            && MarrowBridge.gbufferDrawListener == null;
    }

    /**
     * Returns {@code true} only when native terrain dispatch requested cancellation and reported
     * at least one matching pass bit in {@link HostAbi#HF_TERRAIN_DRAW_PASS_MASK}.
     * Always fails open ({@code false}) otherwise so vanilla terrain cannot disappear.
     */
    static boolean didTerrainPassDraw(OffHeapRegion frame, int outFlags, int passBit) {
        if (passBit == 0
            || (outFlags & HostAbi.OUT_CANCEL_EVENT) == 0
            || frame == null
            || frame.byteSize() < HostAbi.HF_TERRAIN_DRAW_PASS_MASK + 4L) {
            return false;
        }
        return (frame.getInt(HostAbi.HF_TERRAIN_DRAW_PASS_MASK) & passBit) != 0;
    }

    /**
     * Encodes live linear terrain fog into {@code BloodUbo.extra[22..23]} ({@code 0xCE0..0xCFF})
     * matching {@code rt_decode_terrain_fog_params}. Writes {@code fog_valid = 0} (clearing all
     * fields) when {@code valid} is {@code false} or any float argument is non-finite.
     */
    static void writeTerrainFogParams(
        OffHeapRegion frame,
        float r,
        float g,
        float b,
        float a,
        float start,
        float end,
        int shape,
        boolean valid
    ) {
        long colOff = HostAbi.HF_UBO + UBO_EXTRA_TERRAIN_FOG_COLOR;
        long rngOff = HostAbi.HF_UBO + UBO_EXTRA_TERRAIN_FOG_RANGE;
        if (frame == null || frame.byteSize() < rngOff + 16L) {
            return;
        }
        boolean ok = valid
            && Float.isFinite(r)
            && Float.isFinite(g)
            && Float.isFinite(b)
            && Float.isFinite(a)
            && Float.isFinite(start)
            && Float.isFinite(end);
        if (!ok) {
            frame.putFloat(colOff, 0.0f);
            frame.putFloat(colOff + 4L, 0.0f);
            frame.putFloat(colOff + 8L, 0.0f);
            frame.putFloat(colOff + 12L, 0.0f);
            frame.putFloat(rngOff, 0.0f);
            frame.putFloat(rngOff + 4L, 0.0f);
            frame.putInt(rngOff + 8L, TERRAIN_FOG_SHAPE_SPHERICAL);
            frame.putInt(rngOff + 12L, 0);
            return;
        }
        frame.putFloat(colOff, Math.max(0.0f, Math.min(1.0f, r)));
        frame.putFloat(colOff + 4L, Math.max(0.0f, Math.min(1.0f, g)));
        frame.putFloat(colOff + 8L, Math.max(0.0f, Math.min(1.0f, b)));
        frame.putFloat(colOff + 12L, Math.max(0.0f, Math.min(1.0f, a)));
        frame.putFloat(rngOff, start);
        frame.putFloat(rngOff + 4L, end);
        frame.putInt(rngOff + 8L, shape == TERRAIN_FOG_SHAPE_CYLINDRICAL
            ? TERRAIN_FOG_SHAPE_CYLINDRICAL : TERRAIN_FOG_SHAPE_SPHERICAL);
        frame.putInt(rngOff + 12L, 1);
    }
    public int lastOutFlags() { return lastOutFlags; }

    /**
     * Returns whether the most recent authoritative {@link HostAbi#EV_BLOCK_BREAK} dispatch set
     * {@link HostAbi#OUT_SUPPRESS_VANILLA_DROPS}, and atomically clears the latched flag.
     */
    public boolean consumeLastBlockBreakSuppressVanillaDrops() {
        return lastBlockBreakSuppressVanillaDrops.getAndSet(false);
    }

    /**
     * Pushes a thread-local scoped block-destroy drop-suppression guard for {@code (level, pos64)}.
     * Always pair with {@link #exitPlayerDestroyScope()} on every return path.
     */
    public void enterPlayerDestroyScope(Object level, long pos64, boolean suppressVanillaDrops) {
        DestroyDropGuard g = destroyDropGuard.get();
        if (g.depth < DestroyDropGuard.MAX_DEPTH) {
            int i = g.depth++;
            g.levels[i] = level;
            g.pos64s[i] = pos64;
            g.suppress[i] = level != null && suppressVanillaDrops;
        } else {
            g.overflowDepth++;
        }
    }

    /**
     * Returns {@code true} and consumes the suppression flag (one-shot) when the innermost active
     * player-destroy scope on the current thread matches {@code (level, pos64)} and requested
     * {@link HostAbi#OUT_SUPPRESS_VANILLA_DROPS}.
     */
    public boolean shouldSuppressPlayerDestroyDrops(Object level, long pos64) {
        if (level == null) {
            return false;
        }
        DestroyDropGuard g = destroyDropGuard.get();
        for (int i = g.depth - 1; i >= 0; i--) {
            if (g.levels[i] == level && g.pos64s[i] == pos64) {
                if (g.suppress[i]) {
                    g.suppress[i] = false;
                    return true;
                }
                return false;
            }
        }
        return false;
    }

    /** Pops the innermost scoped block-destroy guard on the current thread (no-op if empty). */
    public void exitPlayerDestroyScope() {
        DestroyDropGuard g = destroyDropGuard.get();
        if (g.overflowDepth > 0) {
            g.overflowDepth--;
        } else if (g.depth > 0) {
            int i = --g.depth;
            g.levels[i] = null;
            g.suppress[i] = false;
        }
    }

    /** Clears all scoped block-destroy guards on the current thread at a tick or world boundary. */
    public void resetPlayerDestroyScopesOnTick() {
        DestroyDropGuard g = destroyDropGuard.get();
        if (g.depth > 0) {
            Arrays.fill(g.levels, 0, g.depth, null);
            Arrays.fill(g.suppress, 0, g.depth, false);
            g.depth = 0;
        }
        g.overflowDepth = 0;
    }
    private static long useOnLatchKey(int playerId, int handOrdinal) {
        return (Integer.toUnsignedLong(playerId) << 1) | (handOrdinal & 1L);
    }

    /**
     * Records a server-handled block {@code useOn} (or block {@code useItemOn}) for
     * {@code (playerId, handOrdinal)} at {@code gameTime} so the client's back-to-back fallback
     * {@code ServerboundUseItemPacket} (sent when client-side {@code useOn} returns {@code PASS})
     * is suppressed once within {@code 0..1} ticks (inside Minecraft's 4-tick {@code rightClickDelay}).
     */
    public void recordHandledItemUseOn(int playerId, int handOrdinal, long gameTime) {
        if (shutdownDone) {
            return;
        }
        if (handledUseOnTicks.size() >= MAX_HANDLED_USE_ON_LATCHES) {
            handledUseOnTicks.entrySet().removeIf(e -> {
                long dt = gameTime - e.getValue().longValue();
                return dt < 0L || dt > 1L;
            });
            if (handledUseOnTicks.size() >= MAX_HANDLED_USE_ON_LATCHES) {
                handledUseOnTicks.clear();
            }
        }
        handledUseOnTicks.put(Long.valueOf(useOnLatchKey(playerId, handOrdinal)), Long.valueOf(gameTime));
    }

    /**
     * Atomically consumes a pending {@link #recordHandledItemUseOn} latch for
     * {@code (playerId, handOrdinal)} and returns {@code true} when {@code 0 <= gameTime - lastTick <= 1}.
     */
    public boolean consumeHandledItemUseOn(int playerId, int handOrdinal, long gameTime) {
        Long prev = handledUseOnTicks.remove(Long.valueOf(useOnLatchKey(playerId, handOrdinal)));
        if (prev == null) {
            return false;
        }
        long dt = gameTime - prev.longValue();
        return dt >= 0L && dt <= 1L;
    }

    /** Clears any pending {@code useOn} suppression latches for {@code playerId} (both hands). */
    public void clearHandledItemUseOn(int playerId) {
        handledUseOnTicks.remove(Long.valueOf(useOnLatchKey(playerId, 0)));
        handledUseOnTicks.remove(Long.valueOf(useOnLatchKey(playerId, 1)));
    }

    /** Clears all pending {@code useOn} suppression latches across all players. */
    public void clearAllHandledItemUseOn() {
        handledUseOnTicks.clear();
    }

    /**
     * Returns the acting entity ID bound to the current thread's {@link #drainServerCommandsForActor(long)}
     * call, or {@code 0L} when draining outside a player-scoped event dispatch.
     */
    public long activeServerCommandActor() {
        Long v = activeServerCommandActor.get();
        return v != null ? v.longValue() : 0L;
    }

    /**
     * Drains queued server commands while binding {@code actorEntityId} on the current thread so
     * actor-less legacy commands such as {@link HostAbi#CMD_CONSUME_HELD} target the triggering player.
     *
     * <p>When called re-entrantly while {@link #drainServerCommands()} is already active, returns
     * {@code 0} and defers queued records to the outer drain loop (preserving strict FIFO order and
     * the outer drain's actor binding).
     */
    public int drainServerCommandsForActor(long actorEntityId) {
        if (serverCmdDrainDepth > 0) {
            return 0;
        }
        Long prev = activeServerCommandActor.get();
        if (actorEntityId != 0L) {
            activeServerCommandActor.set(Long.valueOf(actorEntityId));
        } else {
            activeServerCommandActor.remove();
        }
        try {
            return drainServerCommands();
        } finally {
            if (prev != null) {
                activeServerCommandActor.set(prev);
            } else {
                activeServerCommandActor.remove();
            }
        }
    }

    public long clientTickCount() { return clientTickCount; }
    public long serverTickCount() { return serverTickCount; }
    public long frameCount() { return frameCount; }
    public int mountedClotCount() { return mountedClotCount; }
    public int discoveredClotCount() { return discoveredClotCount; }
    public OffHeapRegion hostFrame() { return hostFrame; }
    public DualSpscRing.DualDomainRings rings() { return rings; }
    public HostDiagRing diagnostics() { return diagRing; }
    public WorldEventGate worldEventGate() { return worldEventGate; }
    public ComponentInternBridge componentBridge() { return componentBridge; }
    public PlayerInvSync playerInvSync() { return playerInvSync; }
    public Msh2ShapeReader shapeReader() { return shapeReader; }
    /** Combined {@code required_pack_hash} across mounted {@code .clot} {@code MMET} records (excludes client-only mods). */
    public long requiredPackHash() { return requiredPackHash; }
    public McntDefs.BlockDef[] blockDefs() { return blockDefs.clone(); }
    public ItemDef88[] itemDefs() { return itemDefs.clone(); }
    public McntDefs.EntityDef[] entityDefs() { return entityDefs.clone(); }
    public McntDefs.EffectDef[] effectDefs() { return effectDefs.clone(); }
    public McntDefs.SoundDef[] soundDefs() { return soundDefs.clone(); }
    public McntDefs.CreativeTabDef[] creativeTabDefs() { return creativeTabDefs.clone(); }
    public PortMirrorContainer.Store portStore() { return portStore; }
    public InputDpiNormalizer inputNormalizer() { return inputNormalizer; }
    public RenderFrameSync renderFrameSync() { return renderFrameSync; }

    /** Returns the raw-stack serializer installed for {@link #portBusBridge()}, or {@code null} when unset. */
    public ComponentInternBridge.StackSerializer<Object> portBusStackSerializer() {
        return this.portBusStackSerializer;
    }

    /**
     * Returns the off-heap {@code MCD1} component delta ring region ({@link DualSpscRing} with
     * {@value #COMPONENT_DELTA_RING_CAPACITY} bytes of circular data capacity), lazily allocating
     * it, or {@code null} after shutdown.
     */
    public OffHeapRegion componentDeltaRing() {
        DualSpscRing ring = ensureComponentDeltaRing();
        if (ring != null && initialized && backend.isBound()) {
            publishComponentDeltaRingIfNeeded();
        }
        return ring != null ? ring.region() : null;
    }

    /** Returns the current native address of the {@code MCD1} component delta ring, or {@code 0L} when unallocated or unpinned. */
    public long componentDeltaRingAddress() {
        DualSpscRing ring = this.componentDeltaRing;
        return ring != null ? ring.address() : 0L;
    }

    OffHeapRegion componentDeltaRingIfAllocated() {
        DualSpscRing ring = this.componentDeltaRing;
        return ring != null ? ring.region() : null;
    }

    DualSpscRing componentDeltaSpscRing() {
        return this.componentDeltaRing;
    }

    private DualSpscRing ensureComponentDeltaRing() {
        if (shutdownDone) {
            return null;
        }
        if (offHeapAddressesReady || offHeapRebindFailed) {
            DualSpscRing existing = this.componentDeltaRing;
            if (existing != null) {
                return existing;
            }
            synchronized (componentDeltaLock) {
                return ensureComponentDeltaRingLocked();
            }
        }
        synchronized (ringRebindLock) {
            synchronized (componentDeltaLock) {
                return ensureComponentDeltaRingLocked();
            }
        }
    }

    private DualSpscRing ensureComponentDeltaRingLocked() {
        if (shutdownDone) {
            return null;
        }
        DualSpscRing existing = this.componentDeltaRing;
        if (existing != null) {
            return existing;
        }
        DualSpscRing created = allocateComponentDeltaRing();
        if (created != null) {
            this.componentDeltaRing = created;
            this.componentDeltaPublishPending = true;
        }
        return created;
    }

    private DualSpscRing allocateComponentDeltaRing() {
        long total = DualSpscRing.totalBytesForCapacity(COMPONENT_DELTA_RING_CAPACITY);
        OffHeapRegion region = backend.allocAligned(total, HostAbi.ALIGNMENT);
        if (region == null || region.byteSize() < total) {
            diagRing.warn("COMPONENT_DELTA_ALLOC_FAIL", "Failed allocating MCD1 delta ring bytes=" + total);
            return null;
        }
        return DualSpscRing.initialize(region, COMPONENT_DELTA_RING_CAPACITY);
    }

    private boolean enqueueComponentDelta(int metaId, byte[] frame, int offset, int length) {
        if (shutdownDone
            || frame == null
            || length < ComponentInternBridge.DELTA_HEADER_BYTES
            || offset < 0
            || offset > frame.length - length) {
            return false;
        }
        if (!offHeapAddressesReady && !offHeapRebindFailed) {
            synchronized (ringRebindLock) {
                return enqueueComponentDeltaLocked(metaId, frame, offset, length);
            }
        }
        return enqueueComponentDeltaLocked(metaId, frame, offset, length);
    }

    private boolean enqueueComponentDeltaLocked(int metaId, byte[] frame, int offset, int length) {
        synchronized (componentDeltaLock) {
            if (shutdownDone) {
                return false;
            }
            DualSpscRing ring = ensureComponentDeltaRingLocked();
            if (ring == null) {
                return false;
            }
            boolean pushed = ring.tryPush(frame, offset, length);
            if (!pushed) {
                diagRing.warn(
                    "COMPONENT_DELTA_RING_FULL",
                    "Rejected MCD1 delta metaId=0x" + Integer.toHexString(metaId) + " len=" + length
                );
            }
            return pushed;
        }
    }

    /** Publishes {@value #CFG_COMPONENT_DELTA_RING} once per non-zero {@code (addr, len)} binding. */
    private void publishComponentDeltaRingIfNeeded() {
        if (shutdownDone || !initialized || !backend.isBound()) {
            return;
        }
        synchronized (componentDeltaPublishLock) {
            if (shutdownDone || !initialized || !backend.isBound()) {
                return;
            }
            DualSpscRing ring = this.componentDeltaRing;
            if (ring == null) {
                this.componentDeltaPublishPending = false;
                return;
            }
            long addr = ring.address();
            long len = ring.region().byteSize();
            if (addr == 0L || len <= 0L) {
                if (offHeapRebindFailed) {
                    this.componentDeltaPublishPending = false;
                }
                return;
            }
            synchronized (componentDeltaLock) {
                if (shutdownDone || this.componentDeltaRing != ring) {
                    return;
                }
                if (this.componentDeltaPublishedAddr == addr && this.componentDeltaPublishedLen == len) {
                    this.componentDeltaPublishPending = false;
                    return;
                }
            }
            this.componentDeltaPublishPending = false;
            String descriptor = Long.toUnsignedString(addr) + ":" + Long.toUnsignedString(len);
            int rc;
            try {
                rc = backend.setConfig(0L, CFG_COMPONENT_DELTA_RING, descriptor);
            } catch (Throwable t) {
                rethrowIfVmError(t);
                diagRing.warn("COMPONENT_DELTA_PUBLISH_FAIL", "Failed publishing " + CFG_COMPONENT_DELTA_RING + ": " + t);
                return;
            }
            if (rc < 0) {
                diagRing.warn("COMPONENT_DELTA_PUBLISH_FAIL", "setConfig rejected " + CFG_COMPONENT_DELTA_RING + " rc=" + rc);
                return;
            }
            synchronized (componentDeltaLock) {
                if (!shutdownDone && this.componentDeltaRing == ring) {
                    this.componentDeltaPublishedAddr = addr;
                    this.componentDeltaPublishedLen = len;
                }
            }
        }
    }

    private void clearComponentDeltaRing() {
        synchronized (componentDeltaLock) {
            DualSpscRing ring = this.componentDeltaRing;
            if (ring == null) {
                return;
            }
            OffHeapRegion region = ring.region();
            long cap = ring.capacity();
            long head = region.loadLongAcquire(DualSpscRing.RING_OFF_HEAD);
            long tail = region.loadLongAcquire(DualSpscRing.RING_OFF_TAIL);
            long used = head - tail;
            if (used != 0L && Long.compareUnsigned(used, cap) <= 0) {
                region.storeLongRelease(DualSpscRing.RING_OFF_TAIL, head);
            } else if (Long.compareUnsigned(used, cap) > 0) {
                ring.reset();
            }
        }
    }

    private void clearComponentDeltaRingOnShutdown() {
        DualSpscRing prev;
        synchronized (componentDeltaPublishLock) {
            if (componentBridge != null) {
                componentBridge.setDeltaSink(null);
            }
            boolean wasPublished;
            synchronized (componentDeltaLock) {
                prev = this.componentDeltaRing;
                wasPublished = (this.componentDeltaPublishedAddr != 0L);
                this.componentDeltaRing = null;
                this.componentDeltaPublishPending = false;
                this.componentDeltaPublishedAddr = 0L;
                this.componentDeltaPublishedLen = 0L;
            }
            if (wasPublished && backend.isBound()) {
                try {
                    backend.setConfig(0L, CFG_COMPONENT_DELTA_RING, "");
                } catch (Throwable t) {
                    rethrowIfVmError(t);
                    diagRing.warn(
                        "COMPONENT_DELTA_CLEAR_CONFIG_FAIL",
                        "Failed clearing " + CFG_COMPONENT_DELTA_RING + ": " + t
                    );
                }
            }
        }
        if (prev != null) {
            prev.reset();
        }
    }

    /**
     * Returns the off-heap vanilla-container {@link HostAbi#CMD_PORT_MIRROR_SYNC}
     * {@link DualSpscRing} backing region ({@value #PORT_MIRROR_RING_CAPACITY} bytes of circular
     * data capacity), lazily allocating it, or {@code null} after shutdown.
     */
    public OffHeapRegion portMirrorRing() {
        DualSpscRing ring = ensurePortMirrorRing();
        if (ring != null && initialized && backend.isBound()) {
            publishPortMirrorRingIfNeeded();
        }
        return ring != null ? ring.region() : null;
    }

    /** Returns the native address of the vanilla port mirror ring, or {@code 0L} when unallocated or unpinned. */
    public long portMirrorRingAddress() {
        DualSpscRing ring = this.portMirrorRing;
        return ring != null ? ring.address() : 0L;
    }

    OffHeapRegion portMirrorRingIfAllocated() {
        DualSpscRing ring = this.portMirrorRing;
        return ring != null ? ring.region() : null;
    }

    DualSpscRing portMirrorSpscRing() {
        return this.portMirrorRing;
    }

    /**
     * Encodes and pushes one raw {@code CMD_PORT_MIRROR_SYNC} payload ({@code 24 B} header plus
     * {@code slot_count * 40 B} {@code PortSlotDesc} records; {@code slot_count == 0} removes the
     * mirrored port) into the off-heap {@value #CFG_PORT_MIRROR_RING} ring for native
     * {@code world_mirror.ports} ingestion.
     */
    public boolean publishPortMirrorSync(
        int dim, int face, int kind, long pos64, long generation, int flags, PortMirrorContainer.Slot[] slots
    ) {
        return publishPortMirrorSyncInternal(dim, face, kind, pos64, generation, flags, slots, true);
    }

    /**
     * Backpressure-friendly variant of {@link #publishPortMirrorSync} for callers that retain and
     * retry unpushed entries. Returns {@code false} without incrementing the ring drop counter or
     * emitting {@code PORT_MIRROR_RING_FULL} when the ring currently lacks free space.
     */
    public boolean tryPublishPortMirrorSync(
        int dim, int face, int kind, long pos64, long generation, int flags, PortMirrorContainer.Slot[] slots
    ) {
        return publishPortMirrorSyncInternal(dim, face, kind, pos64, generation, flags, slots, false);
    }

    private boolean publishPortMirrorSyncInternal(
        int dim, int face, int kind, long pos64, long generation, int flags,
        PortMirrorContainer.Slot[] slots, boolean warnOnFull
    ) {
        if (shutdownDone || !PortMirrorContainer.isValidSide(face)) {
            return false;
        }
        int count = (flags & PORT_SYNC_FLAG_REMOVE) != 0 ? 0 : (slots == null ? 0 : slots.length);
        if (count > PortMirrorContainer.MAX_SLOTS_PER_PORT) {
            return false;
        }
        PortMirrorContainer.Slot[] effective = count == 0 ? new PortMirrorContainer.Slot[0] : slots;
        byte[] payload = encodePortMirrorSyncPayload(dim, face, kind, pos64, generation, effective);
        boolean pushed;
        if (!offHeapAddressesReady && !offHeapRebindFailed) {
            synchronized (ringRebindLock) {
                pushed = enqueuePortMirrorLocked(payload, warnOnFull);
            }
        } else {
            pushed = enqueuePortMirrorLocked(payload, warnOnFull);
        }
        if (pushed && initialized && backend.isBound() && portMirrorPublishPending) {
            publishPortMirrorRingIfNeeded();
        }
        return pushed;
    }

    private DualSpscRing ensurePortMirrorRing() {
        if (shutdownDone) {
            return null;
        }
        if (offHeapAddressesReady || offHeapRebindFailed) {
            DualSpscRing existing = this.portMirrorRing;
            if (existing != null) {
                return existing;
            }
            synchronized (portMirrorLock) {
                return ensurePortMirrorRingLocked();
            }
        }
        synchronized (ringRebindLock) {
            synchronized (portMirrorLock) {
                return ensurePortMirrorRingLocked();
            }
        }
    }

    private DualSpscRing ensurePortMirrorRingLocked() {
        if (shutdownDone) {
            return null;
        }
        DualSpscRing existing = this.portMirrorRing;
        if (existing != null) {
            return existing;
        }
        DualSpscRing created = allocatePortMirrorRing();
        if (created != null) {
            this.portMirrorRing = created;
            this.portMirrorPublishPending = true;
        }
        return created;
    }

    private DualSpscRing allocatePortMirrorRing() {
        long total = DualSpscRing.totalBytesForCapacity(PORT_MIRROR_RING_CAPACITY);
        OffHeapRegion region = backend.allocAligned(total, HostAbi.ALIGNMENT);
        if (region == null || region.byteSize() < total) {
            diagRing.warn("PORT_MIRROR_RING_ALLOC_FAIL", "Failed allocating port mirror ring bytes=" + total);
            return null;
        }
        return DualSpscRing.initialize(region, PORT_MIRROR_RING_CAPACITY);
    }

    private boolean enqueuePortMirrorLocked(byte[] record, boolean warnOnFull) {
        synchronized (portMirrorLock) {
            if (shutdownDone) {
                return false;
            }
            DualSpscRing ring = ensurePortMirrorRingLocked();
            if (ring == null) {
                return false;
            }
            if (!warnOnFull) {
                long needed = (long) DualSpscRing.RECORD_PREFIX_BYTES + (long) record.length;
                if (ring.freeBytes() < needed) {
                    return false;
                }
            }
            boolean pushed = ring.tryPush(record, 0, record.length);
            if (!pushed && warnOnFull) {
                diagRing.warn("PORT_MIRROR_RING_FULL", "Dropped CMD_PORT_MIRROR_SYNC snapshot len=" + record.length);
            }
            return pushed;
        }
    }

    private void publishPortMirrorRingIfNeeded() {
        if (shutdownDone || !initialized || !backend.isBound()) {
            return;
        }
        synchronized (portMirrorPublishLock) {
            if (shutdownDone || !initialized || !backend.isBound()) {
                return;
            }
            DualSpscRing ring = this.portMirrorRing;
            if (ring == null) {
                this.portMirrorPublishPending = false;
                return;
            }
            long addr = ring.address();
            long len = ring.region().byteSize();
            if (addr == 0L || len <= 0L) {
                if (offHeapRebindFailed) {
                    this.portMirrorPublishPending = false;
                }
                return;
            }
            boolean hadDifferentPublished;
            synchronized (portMirrorLock) {
                if (shutdownDone || this.portMirrorRing != ring) {
                    return;
                }
                if (this.portMirrorPublishedAddr == addr && this.portMirrorPublishedLen == len) {
                    this.portMirrorPublishPending = false;
                    return;
                }
                hadDifferentPublished = (this.portMirrorPublishedAddr != 0L);
            }
            this.portMirrorPublishPending = false;
            if (hadDifferentPublished) {
                try {
                    backend.setConfig(0L, CFG_PORT_MIRROR_RING, "");
                } catch (Throwable t) {
                    rethrowIfVmError(t);
                    diagRing.warn("PORT_MIRROR_CLEAR_CONFIG_FAIL",
                        "Failed clearing " + CFG_PORT_MIRROR_RING + " before rebind: " + t);
                }
            }
            String descriptor = Long.toUnsignedString(addr) + ":" + Long.toUnsignedString(len);
            int rc;
            try {
                rc = backend.setConfig(0L, CFG_PORT_MIRROR_RING, descriptor);
            } catch (Throwable t) {
                rethrowIfVmError(t);
                diagRing.warn("PORT_MIRROR_PUBLISH_FAIL", "Failed publishing " + CFG_PORT_MIRROR_RING + ": " + t);
                return;
            }
            if (rc < 0) {
                diagRing.warn("PORT_MIRROR_PUBLISH_FAIL", "setConfig rejected " + CFG_PORT_MIRROR_RING + " rc=" + rc);
                return;
            }
            synchronized (portMirrorLock) {
                if (!shutdownDone && this.portMirrorRing == ring) {
                    this.portMirrorPublishedAddr = addr;
                    this.portMirrorPublishedLen = len;
                }
            }
        }
    }

    private void clearPortMirrorRing() {
        synchronized (portMirrorLock) {
            DualSpscRing ring = this.portMirrorRing;
            if (ring == null) {
                return;
            }
            OffHeapRegion region = ring.region();
            long cap = ring.capacity();
            long head = region.loadLongAcquire(DualSpscRing.RING_OFF_HEAD);
            long tail = region.loadLongAcquire(DualSpscRing.RING_OFF_TAIL);
            long used = head - tail;
            if (used != 0L && Long.compareUnsigned(used, cap) <= 0) {
                region.storeLongRelease(DualSpscRing.RING_OFF_TAIL, head);
            } else if (Long.compareUnsigned(used, cap) > 0) {
                ring.reset();
            }
        }
    }

    private void clearPortMirrorRingOnShutdown() {
        DualSpscRing prev;
        synchronized (portMirrorPublishLock) {
            boolean wasPublished;
            synchronized (portMirrorLock) {
                prev = this.portMirrorRing;
                wasPublished = (this.portMirrorPublishedAddr != 0L);
                this.portMirrorRing = null;
                this.portMirrorPublishPending = false;
                this.portMirrorPublishedAddr = 0L;
                this.portMirrorPublishedLen = 0L;
            }
            if (wasPublished && backend.isBound()) {
                try {
                    backend.setConfig(0L, CFG_PORT_MIRROR_RING, "");
                } catch (Throwable t) {
                    rethrowIfVmError(t);
                    diagRing.warn(
                        "PORT_MIRROR_CLEAR_CONFIG_FAIL",
                        "Failed clearing " + CFG_PORT_MIRROR_RING + ": " + t
                    );
                }
            }
        }
        if (prev != null) {
            prev.reset();
        }
    }

    /**
     * Returns the off-heap live entity/player mirror ({@code MEM1}) {@link DualSpscRing}
     * backing region ({@value #ENTITY_MIRROR_RING_CAPACITY} bytes of circular data capacity),
     * lazily allocating it, or {@code null} after shutdown.
     */
    public OffHeapRegion entityMirrorRing() {
        DualSpscRing ring = ensureEntityMirrorRing();
        if (ring != null && initialized && backend.isBound()) {
            publishEntityMirrorRingIfNeeded();
        }
        return ring != null ? ring.region() : null;
    }

    /** Returns the native address of the live entity mirror ring, or {@code 0L} when unallocated. */
    public long entityMirrorRingAddress() {
        DualSpscRing ring = this.entityMirrorRing;
        return ring != null ? ring.address() : 0L;
    }

    /**
     * Publishes a 42-slot ({@value PlayerInvSync#PLAYER_INV_SNAPSHOT_BYTES}-byte) local player
     * inventory snapshot into the off-heap buffer referenced by {@link HostAbi#HF_PLAYER_INV_ADDR}
     * and bumps {@link HostAbi#HF_PLAYER_INV_GEN} when any byte changed.
     *
     * @return {@code true} when a new snapshot was written and the generation was bumped
     */
    public boolean publishPlayerInventory(byte[] buf, int off) {
        return publishPlayerInventory(buf, off, false);
    }

    /**
     * Publishes a 42-slot ({@value PlayerInvSync#PLAYER_INV_SNAPSHOT_BYTES}-byte) local player
     * inventory snapshot into the off-heap buffer referenced by {@link HostAbi#HF_PLAYER_INV_ADDR}
     * and bumps {@link HostAbi#HF_PLAYER_INV_GEN}. When {@code force} is {@code true}, bypasses
     * the unchanged-snapshot deduplication check so a rejected optimistic write snaps back.
     *
     * @return {@code true} when a snapshot was written and the generation was bumped
     */
    public boolean publishPlayerInventory(byte[] buf, int off, boolean force) {
        int len = PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES;
        if (shutdownDone || buf == null || off < 0 || off > buf.length - len) {
            return false;
        }
        synchronized (playerInvLock) {
            if (shutdownDone) {
                return false;
            }
            if (!force
                && hasLastPlayerInv
                && Arrays.equals(lastPlayerInvSnapshot, 0, len, buf, off, off + len)) {
                return false;
            }
            OffHeapRegion region = this.playerInvRegion;
            if (region == null) {
                region = backend.allocAligned(len, HostAbi.ALIGNMENT);
                if (region == null || region.byteSize() < len) {
                    diagRing.warn("PLAYER_INV_ALLOC_FAIL", "Failed allocating player inventory mirror bytes=" + len);
                    return false;
                }
                this.playerInvRegion = region;
            }
            System.arraycopy(buf, off, lastPlayerInvSnapshot, 0, len);
            hasLastPlayerInv = true;
            region.putBytes(0L, buf, off, len);
            int nextGen = PlayerInvSync.nextInvGen(this.playerInvGen);
            this.playerInvGen = nextGen;
            OffHeapRegion frame = this.hostFrame;
            if (frame != null) {
                long addr = region.address();
                frame.storeLongRelease(HostAbi.HF_PLAYER_INV_ADDR, addr);
                if (addr != 0L) {
                    frame.putInt(HostAbi.HF_PLAYER_INV_GEN, nextGen);
                }
            }
            return true;
        }
    }

    /** Returns the off-heap local player inventory mirror region, or {@code null} if unallocated. */
    public OffHeapRegion playerInvRegion() {
        return this.playerInvRegion;
    }

    /** Returns the most recently published local player inventory generation (0 before first publish). */
    public int playerInvGen() {
        synchronized (playerInvLock) {
            return this.playerInvGen;
        }
    }

    /**
     * Clears the local player inventory deduplication flag while keeping the currently published
     * off-heap snapshot mapped, so the next {@link #publishPlayerInventory(byte[], int)} call
     * always writes and bumps {@link HostAbi#HF_PLAYER_INV_GEN} even when bytes are unchanged.
     */
    public void invalidatePlayerInventory() {
        synchronized (playerInvLock) {
            hasLastPlayerInv = false;
        }
    }

    /**
     * Unpublishes the local player inventory mirror from {@code HostFrame} and clears the cached
     * deduplication snapshot so the next world or server never sees stale items. Keeps the
     * monotonic generation counter so the next publish is always distinct from the previous one.
     */
    public void clearPlayerInventory() {
        synchronized (playerInvLock) {
            hasLastPlayerInv = false;
            Arrays.fill(lastPlayerInvSnapshot, (byte) 0);
            OffHeapRegion frame = this.hostFrame;
            if (frame != null) {
                frame.storeLongRelease(HostAbi.HF_PLAYER_INV_ADDR, 0L);
                frame.putInt(HostAbi.HF_PLAYER_INV_GEN, 0);
            }
            OffHeapRegion region = this.playerInvRegion;
            if (region != null) {
                region.fillZero(0L, PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES);
            }
        }
    }

    private void clearPlayerInventoryOnShutdown() {
        synchronized (playerInvLock) {
            clearPlayerInventory();
            this.playerInvRegion = null;
            this.playerInvGen = 0;
        }
    }

    private static final int DEFAULT_MC_PORT = 25565;
    private static final int REMOTE_SERVER_LABEL_MAX = 48;

    /**
     * Computes a deterministic, filesystem-safe, path-traversal-proof directory name for a remote
     * server under {@code <game_dir>/.marrow/servers/}.
     *
     * <p>Normalizes {@code rawAddress} (trim, lowercase, trailing DNS dot removed, default port
     * {@code 25565} appended, IPv6 bracketed), prefixes {@code realm:} or {@code lan:} when
     * applicable, strips every character outside {@code [a-z0-9-]} (so {@code ..}, {@code /},
     * {@code \}, and {@code :} can never appear), and appends a 16-hex-digit {@link Xxh64} digest
     * of the canonical key.
     */
    public static String remoteServerDirKey(
        String rawAddress,
        String fallbackName,
        boolean isLan,
        boolean isRealm
    ) {
        String addr = rawAddress != null ? rawAddress.trim() : "";
        String body;
        if (!addr.isEmpty()) {
            body = normalizeRemoteServerAddress(addr);
        } else {
            String name = fallbackName != null ? fallbackName.trim().toLowerCase(Locale.ROOT) : "";
            body = name.isEmpty() ? "unknown" : name;
        }
        String canonical;
        if (isRealm) {
            canonical = "realm:" + body;
        } else if (isLan) {
            canonical = "lan:" + body;
        } else if (addr.isEmpty()) {
            canonical = "remote:" + body;
        } else {
            canonical = body;
        }
        long hash = Xxh64.hash(canonical);
        StringBuilder label = new StringBuilder(REMOTE_SERVER_LABEL_MAX);
        boolean prevUnderscore = true;
        for (int i = 0; i < canonical.length() && label.length() < REMOTE_SERVER_LABEL_MAX; i++) {
            char c = canonical.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                label.append(c);
                prevUnderscore = false;
            } else if (c == '-' && label.length() > 0 && !prevUnderscore) {
                label.append('-');
                prevUnderscore = false;
            } else if (!prevUnderscore) {
                label.append('_');
                prevUnderscore = true;
            }
        }
        while (label.length() > 0) {
            char last = label.charAt(label.length() - 1);
            if (last == '_' || last == '-') {
                label.setLength(label.length() - 1);
            } else {
                break;
            }
        }
        String prefix = label.length() == 0 ? "server" : label.toString();
        return prefix + "-" + String.format(Locale.ROOT, "%016x", hash);
    }

    private static String normalizeRemoteServerAddress(String trimmed) {
        String lower = trimmed.toLowerCase(Locale.ROOT);
        String host;
        String portStr = "";
        if (lower.startsWith("[")) {
            int close = lower.indexOf(']');
            if (close > 1) {
                host = lower.substring(1, close);
                String rest = lower.substring(close + 1);
                if (rest.startsWith(":")) {
                    portStr = rest.substring(1).trim();
                } else if (!rest.isEmpty()) {
                    return lower;
                }
                return "[" + host + "]:" + normalizePort(portStr);
            }
            return lower;
        }
        int firstColon = lower.indexOf(':');
        int lastColon = lower.lastIndexOf(':');
        if (firstColon >= 0 && firstColon != lastColon) {
            // Unbracketed IPv6 literal.
            return "[" + lower + "]:" + DEFAULT_MC_PORT;
        }
        if (firstColon >= 0) {
            host = lower.substring(0, firstColon).trim();
            portStr = lower.substring(firstColon + 1).trim();
        } else {
            host = lower;
        }
        while (host.length() > 1 && host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        return host + ":" + normalizePort(portStr);
    }

    private static String normalizePort(String rawPort) {
        if (rawPort == null || rawPort.isEmpty()) {
            return Integer.toString(DEFAULT_MC_PORT);
        }
        boolean allDigits = true;
        for (int i = 0; i < rawPort.length(); i++) {
            char c = rawPort.charAt(i);
            if (c < '0' || c > '9') {
                allDigits = false;
                break;
            }
        }
        if (allDigits && rawPort.length() <= 5) {
            int p = Integer.parseInt(rawPort);
            if (p >= 1 && p <= 65535) {
                return Integer.toString(p);
            }
        }
        return rawPort;
    }

    /**
     * Resolves the isolated per-server save directory
     * {@code <game_dir>/.marrow/servers/<sanitized-key>-<xxh64>/} and verifies it stays strictly
     * inside {@code <game_dir>/.marrow/servers/}.
     */
    public Path remoteServerWorldDir(
        String rawAddress,
        String fallbackName,
        boolean isLan,
        boolean isRealm
    ) {
        Path serversRoot = this.gameDir.resolve(".marrow").resolve("servers").toAbsolutePath().normalize();
        String key = remoteServerDirKey(rawAddress, fallbackName, isLan, isRealm);
        Path target = serversRoot.resolve(key).normalize();
        if (!target.startsWith(serversRoot) || target.equals(serversRoot)) {
            throw new IllegalArgumentException("Remote server directory escaped servers root: " + key);
        }
        return target;
    }

    /**
     * Pushes one raw {@code MEM1} entity/player-pose batch frame into the off-heap
     * {@value #CFG_ENTITY_MIRROR_RING} ring for native {@code world_mirror} ingestion.
     */
    public boolean publishEntityMirrorBatch(byte[] buf, int off, int len) {
        if (shutdownDone || buf == null || off < 0 || len <= 0 || off > buf.length - len) {
            return false;
        }
        boolean pushed;
        if (!offHeapAddressesReady && !offHeapRebindFailed) {
            synchronized (ringRebindLock) {
                pushed = enqueueEntityMirrorLocked(buf, off, len);
            }
        } else {
            pushed = enqueueEntityMirrorLocked(buf, off, len);
        }
        if (pushed && initialized && backend.isBound() && entityMirrorPublishPending) {
            publishEntityMirrorRingIfNeeded();
        }
        return pushed;
    }

    private DualSpscRing ensureEntityMirrorRing() {
        if (shutdownDone) {
            return null;
        }
        if (offHeapAddressesReady || offHeapRebindFailed) {
            DualSpscRing existing = this.entityMirrorRing;
            if (existing != null) {
                return existing;
            }
            synchronized (entityMirrorLock) {
                return ensureEntityMirrorRingLocked();
            }
        }
        synchronized (ringRebindLock) {
            synchronized (entityMirrorLock) {
                return ensureEntityMirrorRingLocked();
            }
        }
    }

    private DualSpscRing ensureEntityMirrorRingLocked() {
        if (shutdownDone) {
            return null;
        }
        DualSpscRing existing = this.entityMirrorRing;
        if (existing != null) {
            return existing;
        }
        DualSpscRing created = allocateEntityMirrorRing();
        if (created != null) {
            this.entityMirrorRing = created;
            this.entityMirrorPublishPending = true;
        }
        return created;
    }

    private DualSpscRing allocateEntityMirrorRing() {
        long total = DualSpscRing.totalBytesForCapacity(ENTITY_MIRROR_RING_CAPACITY);
        OffHeapRegion region = backend.allocAligned(total, HostAbi.ALIGNMENT);
        if (region == null || region.byteSize() < total) {
            diagRing.warn("ENTITY_MIRROR_RING_ALLOC_FAIL", "Failed allocating entity mirror ring bytes=" + total);
            return null;
        }
        return DualSpscRing.initialize(region, ENTITY_MIRROR_RING_CAPACITY);
    }

    private boolean enqueueEntityMirrorLocked(byte[] buf, int off, int len) {
        synchronized (entityMirrorLock) {
            if (shutdownDone) {
                return false;
            }
            DualSpscRing ring = ensureEntityMirrorRingLocked();
            if (ring == null) {
                return false;
            }
            boolean pushed = ring.tryPush(buf, off, len);
            if (!pushed) {
                if (!entityMirrorFullWarned) {
                    entityMirrorFullWarned = true;
                    diagRing.warn("ENTITY_MIRROR_RING_FULL", "Dropped MEM1 entity mirror batch len=" + len);
                }
            } else {
                entityMirrorFullWarned = false;
            }
            return pushed;
        }
    }

    private void publishEntityMirrorRingIfNeeded() {
        if (shutdownDone || !initialized || !backend.isBound()) {
            return;
        }
        synchronized (entityMirrorPublishLock) {
            if (shutdownDone || !initialized || !backend.isBound()) {
                return;
            }
            DualSpscRing ring = this.entityMirrorRing;
            if (ring == null) {
                this.entityMirrorPublishPending = false;
                return;
            }
            long addr = ring.address();
            long len = ring.region().byteSize();
            if (addr == 0L || len <= 0L) {
                if (offHeapRebindFailed) {
                    this.entityMirrorPublishPending = false;
                }
                return;
            }
            boolean hadDifferentPublished;
            synchronized (entityMirrorLock) {
                if (shutdownDone || this.entityMirrorRing != ring) {
                    return;
                }
                if (this.entityMirrorPublishedAddr == addr && this.entityMirrorPublishedLen == len) {
                    this.entityMirrorPublishPending = false;
                    return;
                }
                hadDifferentPublished = (this.entityMirrorPublishedAddr != 0L);
            }
            this.entityMirrorPublishPending = false;
            if (hadDifferentPublished) {
                try {
                    backend.setConfig(0L, CFG_ENTITY_MIRROR_RING, "");
                } catch (Throwable t) {
                    rethrowIfVmError(t);
                    diagRing.warn("ENTITY_MIRROR_CLEAR_CONFIG_FAIL",
                        "Failed clearing " + CFG_ENTITY_MIRROR_RING + " before rebind: " + t);
                }
            }
            String descriptor = Long.toUnsignedString(addr) + ":" + Long.toUnsignedString(len);
            int rc;
            try {
                rc = backend.setConfig(0L, CFG_ENTITY_MIRROR_RING, descriptor);
            } catch (Throwable t) {
                rethrowIfVmError(t);
                diagRing.warn("ENTITY_MIRROR_PUBLISH_FAIL", "Failed publishing " + CFG_ENTITY_MIRROR_RING + ": " + t);
                return;
            }
            if (rc < 0) {
                diagRing.warn("ENTITY_MIRROR_PUBLISH_FAIL", "setConfig rejected " + CFG_ENTITY_MIRROR_RING + " rc=" + rc);
                return;
            }
            synchronized (entityMirrorLock) {
                if (!shutdownDone && this.entityMirrorRing == ring) {
                    this.entityMirrorPublishedAddr = addr;
                    this.entityMirrorPublishedLen = len;
                }
            }
        }
    }

    private void clearEntityMirrorRing() {
        synchronized (entityMirrorLock) {
            entityMirrorFullWarned = false;
            DualSpscRing ring = this.entityMirrorRing;
            if (ring == null) {
                return;
            }
            OffHeapRegion region = ring.region();
            long cap = ring.capacity();
            long head = region.loadLongAcquire(DualSpscRing.RING_OFF_HEAD);
            long tail = region.loadLongAcquire(DualSpscRing.RING_OFF_TAIL);
            long used = head - tail;
            if (used != 0L && Long.compareUnsigned(used, cap) <= 0) {
                region.storeLongRelease(DualSpscRing.RING_OFF_TAIL, head);
            } else if (Long.compareUnsigned(used, cap) > 0) {
                ring.reset();
            }
        }
    }

    private void clearEntityMirrorRingOnShutdown() {
        DualSpscRing prev;
        synchronized (entityMirrorPublishLock) {
            boolean wasPublished;
            synchronized (entityMirrorLock) {
                prev = this.entityMirrorRing;
                wasPublished = (this.entityMirrorPublishedAddr != 0L);
                this.entityMirrorRing = null;
                this.entityMirrorPublishPending = false;
                this.entityMirrorPublishedAddr = 0L;
                this.entityMirrorPublishedLen = 0L;
                this.entityMirrorFullWarned = false;
            }
            if (wasPublished && backend.isBound()) {
                try {
                    backend.setConfig(0L, CFG_ENTITY_MIRROR_RING, "");
                } catch (Throwable t) {
                    rethrowIfVmError(t);
                    diagRing.warn(
                        "ENTITY_MIRROR_CLEAR_CONFIG_FAIL",
                        "Failed clearing " + CFG_ENTITY_MIRROR_RING + ": " + t
                    );
                }
            }
        }
        if (prev != null) {
            prev.reset();
        }
    }

    /**
     * Returns the off-heap open client menu mirror ({@code MMN1}) {@link DualSpscRing}
     * backing region ({@value #MENU_MIRROR_RING_CAPACITY} bytes of circular data capacity),
     * lazily allocating it, or {@code null} after shutdown.
     */
    public OffHeapRegion menuMirrorRing() {
        DualSpscRing ring = menuMirror.ensure();
        if (ring != null && initialized && backend.isBound()) {
            menuMirror.publishIfNeeded();
        }
        return ring != null ? ring.region() : null;
    }

    /** Returns the native address of the menu mirror ring, or {@code 0L} when unallocated. */
    public long menuMirrorRingAddress() {
        return menuMirror.address();
    }

    /**
     * Pushes one raw {@code MMN1} open-menu snapshot record into the off-heap
     * {@value #CFG_MENU_MIRROR_RING} ring for native runtime ingestion.
     */
    public boolean publishMenuMirrorSnapshot(byte[] buf, int off, int len) {
        return menuMirror.push(buf, off, len);
    }

    /** Returns the native address of the player item-details ({@code MID1}) ring, or {@code 0L} when unallocated. */
    public long playerItemDetailsRingAddress() {
        return playerItemDetails.address();
    }

    /** Returns the native address of the open-menu item-details ({@code MID1}) ring, or {@code 0L} when unallocated. */
    public long menuItemDetailsRingAddress() {
        return menuItemDetails.address();
    }

    /**
     * Pushes one bounded {@code MID1} v1 player item-details record into
     * {@value #CFG_PLAYER_ITEM_DETAILS_RING}, lazily allocating the ring on first use.
     */
    public boolean publishPlayerItemDetails(byte[] buf, int off, int len) {
        if (len < ItemDetailsCodec.MID1_HEADER_BYTES || len > ItemDetailsCodec.MID1_MAX_RECORD_BYTES) {
            return false;
        }
        return playerItemDetails.push(buf, off, len);
    }

    /**
     * Pushes one bounded {@code MID1} v1 open-menu item-details record into
     * {@value #CFG_MENU_ITEM_DETAILS_RING}, lazily allocating the ring on first use.
     */
    public boolean publishMenuItemDetails(byte[] buf, int off, int len) {
        if (len < ItemDetailsCodec.MID1_HEADER_BYTES || len > ItemDetailsCodec.MID1_MAX_RECORD_BYTES) {
            return false;
        }
        return menuItemDetails.push(buf, off, len);
    }

    OffHeapRegion playerItemDetailsRingForTest() {
        DualSpscRing r = playerItemDetails.ring;
        return r != null ? r.region() : null;
    }

    OffHeapRegion menuItemDetailsRingForTest() {
        DualSpscRing r = menuItemDetails.ring;
        return r != null ? r.region() : null;
    }

    private void clearItemDetailsRingAndNotify(SidebandRing ring) {
        if (!ring.isAllocated()) {
            return;
        }
        ring.clear();
        if (!shutdownDone) {
            byte[] clr = new byte[ItemDetailsCodec.MID1_HEADER_BYTES];
            int n = ItemDetailsCodec.encodeControl(clr, 0, ItemDetailsCodec.OP_CLEAR_ALL, 0L, 0);
            if (n > 0) {
                ring.push(clr, 0, n);
            }
        }
    }

    /**
     * Returns the off-heap queued client menu action ({@code MMA1}) {@link DualSpscRing}
     * backing region ({@value #MENU_ACTION_RING_CAPACITY} bytes of circular data capacity),
     * lazily allocating it, or {@code null} after shutdown.
     */
    public OffHeapRegion menuActionRing() {
        DualSpscRing ring = menuAction.ensure();
        if (ring != null && initialized && backend.isBound()) {
            menuAction.publishIfNeeded();
        }
        return ring != null ? ring.region() : null;
    }

    /** Returns the native address of the menu action ring, or {@code 0L} when unallocated. */
    public long menuActionRingAddress() {
        return menuAction.address();
    }

    /**
     * Pops one raw {@code MMA1} menu action record from {@value #CFG_MENU_ACTION_RING} into
     * {@code dst} (client thread only), returning the original record length or {@code -1} when
     * empty or unallocated.
     */
    public int pollMenuAction(byte[] dst) {
        return menuAction.poll(dst);
    }

    /** Discards all unread {@code MMA1} records from {@value #CFG_MENU_ACTION_RING}. */
    public void clearMenuActionRing() {
        menuAction.clear();
    }

    /**
     * Returns the {@code abi_vtable.SVC_BIT_*} mask supported for a host side and local-server
     * availability: dedicated servers exclude client-only services ({@code 0x1079D}), remote
     * client-only sessions exclude server-only services ({@code 0x1FEEF}), and integrated hosts
     * advertise {@link #SVC_ALL_MASK} ({@code 0x1FFFF}).
     */
    public static long computeHostServiceCapsMask(boolean dedicatedServer, boolean hasLocalServer) {
        if (dedicatedServer) {
            return SVC_DEDICATED_SERVER_MASK;
        }
        return hasLocalServer ? SVC_ALL_MASK : SVC_CLIENT_REMOTE_MASK;
    }

    /**
     * Publishes the active {@code abi_vtable.SVC_BIT_*} mask to native runtime via
     * {@value #CFG_HOST_SVC_CAPS_MASK}, skipping redundant writes when unchanged.
     * Returns {@code true} when accepted or already published.
     */
    public boolean publishHostServiceCapsMask(long mask) {
        if (shutdownDone || (mask & ~SVC_ALL_MASK) != 0L) {
            return false;
        }
        if (mask == publishedHostSvcCapsMask) {
            return true;
        }
        if (!backend.isBound()) {
            return false;
        }
        int rc = backend.setConfig(0L, CFG_HOST_SVC_CAPS_MASK, Long.toUnsignedString(mask));
        if (rc == 0) {
            publishedHostSvcCapsMask = mask;
            return true;
        }
        diagRing.warn("HOST_SVC_CAPS_REJECTED", "setConfig rejected " + CFG_HOST_SVC_CAPS_MASK + " rc=" + rc);
        return false;
    }

    /** Returns the last {@code abi_vtable.SVC_BIT_*} mask published to native, or {@code -1L} if none. */
    public long publishedHostServiceCapsMask() {
        return publishedHostSvcCapsMask;
    }

    /**
     * Publishes the active server level seed to native runtime via {@value #CFG_WORLD_SEED} as an
     * unsigned decimal {@code u64} (for {@code Core.rng_seed()}). Works regardless of whether the
     * control agent is enabled.
     *
     * @return {@code true} when accepted by the native backend.
     */
    public boolean publishWorldSeed(long seed) {
        if (shutdownDone || !backend.isBound()) {
            return false;
        }
        int rc = backend.setConfig(0L, CFG_WORLD_SEED, Long.toUnsignedString(seed));
        if (rc == 0) {
            return true;
        }
        diagRing.warn("WORLD_SEED_REJECTED", "setConfig rejected " + CFG_WORLD_SEED + " rc=" + rc);
        return false;
    }

    /**
     * Returns the off-heap live redstone signal mirror ({@code MRS1}) {@link DualSpscRing}
     * backing region, lazily allocating it, or {@code null} after shutdown.
     */
    public OffHeapRegion redstoneMirrorRing() {
        DualSpscRing ring = redstoneMirror.ensure();
        if (ring != null && initialized && backend.isBound()) {
            redstoneMirror.publishIfNeeded();
        }
        return ring != null ? ring.region() : null;
    }

    /** Returns the native address of the redstone mirror ring, or {@code 0L} when unallocated. */
    public long redstoneMirrorRingAddress() {
        return redstoneMirror.address();
    }

    /**
     * Encodes and pushes one {@code 20 B} {@code MRS1} mirrored redstone signal record
     * ({@code power} clamped to {@code 0..15}) into {@value #CFG_REDSTONE_MIRROR_RING}.
     */
    public boolean publishRedstoneSignal(int dim, int x, int y, int z, int power) {
        byte[] rec = new byte[REDSTONE_REC_BYTES];
        encodeRedstoneRecord(rec, 0, dim, x, y, z, REDSTONE_OP_MIRROR, power);
        return redstoneMirror.push(rec, 0, REDSTONE_REC_BYTES);
    }

    /** Encodes one {@code 20 B} little-endian {@code MRS1} record into {@code dst} at {@code off}. */
    public static void encodeRedstoneRecord(
        byte[] dst, int off, int dim, int x, int y, int z, byte op, int power
    ) {
        int clamped = power < 0 ? 0 : Math.min(15, power);
        Xxh64.putLe32(dst, off, dim);
        Xxh64.putLe32(dst, off + 4, x);
        Xxh64.putLe32(dst, off + 8, y);
        Xxh64.putLe32(dst, off + 12, z);
        dst[off + 16] = op;
        dst[off + 17] = (byte) clamped;
        dst[off + 18] = 0;
        dst[off + 19] = 0;
    }

    /**
     * Returns the off-heap live redstone action ({@code MRS1}) {@link DualSpscRing}
     * backing region, lazily allocating it, or {@code null} after shutdown.
     */
    public OffHeapRegion redstoneActionRing() {
        DualSpscRing ring = redstoneAction.ensure();
        if (ring != null && initialized && backend.isBound()) {
            redstoneAction.publishIfNeeded();
        }
        return ring != null ? ring.region() : null;
    }

    /** Returns the native address of the redstone action ring, or {@code 0L} when unallocated. */
    public long redstoneActionRingAddress() {
        return redstoneAction.address();
    }

    /**
     * Pops one raw {@code MRS1} redstone action record from {@value #CFG_REDSTONE_ACTION_RING}
     * into {@code dst}, returning the record length or {@code -1} when empty or unallocated.
     */
    public int pollRedstoneAction(byte[] dst) {
        return redstoneAction.poll(dst);
    }

    /**
     * Returns the off-heap client audio/mic mirror ({@code MAM1}) {@link DualSpscRing}
     * backing region, lazily allocating it, or {@code null} after shutdown.
     */
    public OffHeapRegion audioMirrorRing() {
        DualSpscRing ring = audioMirror.ensure();
        if (ring != null && initialized && backend.isBound()) {
            audioMirror.publishIfNeeded();
        }
        return ring != null ? ring.region() : null;
    }

    /** Returns the native address of the audio mirror ring, or {@code 0L} when unallocated. */
    public long audioMirrorRingAddress() {
        return audioMirror.address();
    }

    /** Pushes one raw {@code MAM1} mirror record into {@value #CFG_AUDIO_MIRROR_RING}. */
    public boolean publishAudioMirrorRecord(byte[] buf, int off, int len) {
        return audioMirror.push(buf, off, len);
    }

    /**
     * Returns the off-heap client audio/mic command ({@code MAU1}) {@link DualSpscRing}
     * backing region, lazily allocating it, or {@code null} after shutdown.
     */
    public OffHeapRegion audioCmdRing() {
        DualSpscRing ring = audioCmd.ensure();
        if (ring != null && initialized && backend.isBound()) {
            audioCmd.publishIfNeeded();
        }
        return ring != null ? ring.region() : null;
    }

    /** Returns the native address of the audio command ring, or {@code 0L} when unallocated. */
    public long audioCmdRingAddress() {
        return audioCmd.address();
    }

    /**
     * Pops one raw {@code MAU1} command record from {@value #CFG_AUDIO_CMD_RING} into {@code dst}
     * (client thread only), returning the record length or {@code -1} when empty or unallocated.
     */
    public int pollAudioCommand(byte[] dst) {
        return audioCmd.poll(dst);
    }

    /** Discards all unread {@code MAU1} records from {@value #CFG_AUDIO_CMD_RING}. */
    public void clearAudioCmdRing() {
        audioCmd.clear();
    }

    /**
     * Returns the off-heap LOD command ({@code MLD1}) {@link DualSpscRing} backing region,
     * lazily allocating it (32 MiB, {@code Arena.global()}), or {@code null} on a dedicated
     * server or after shutdown.
     */
    public OffHeapRegion lodCmdRing() {
        if (dedicatedServer) {
            return null;
        }
        DualSpscRing ring = lodCmd.ensure();
        if (ring != null && initialized && backend.isBound()) {
            lodCmd.publishIfNeeded();
        }
        return ring != null ? ring.region() : null;
    }

    /** Returns the native address of the LOD command ring, or {@code 0L} when unallocated. */
    public long lodCmdRingAddress() {
        return lodCmd.address();
    }

    /** Returns the next queued {@code MLD1} record length without consuming it, or {@code -1}. */
    public int peekLodCommandLength() {
        return lodCmd.peekLength();
    }

    /** Returns queued unread bytes in {@value #CFG_LOD_CMD_RING}, or {@code 0L} when unallocated. */
    public long lodCmdRingUsedBytes() {
        return lodCmd.usedBytes();
    }

    /**
     * Pops one raw {@code MLD1} command record from {@value #CFG_LOD_CMD_RING} into {@code dst}
     * (render thread only), returning the original record length or {@code -1} when empty.
     */
    public int pollLodCommand(byte[] dst) {
        return lodCmd.poll(dst);
    }

    /** Discards all unread {@code MLD1} records from {@value #CFG_LOD_CMD_RING}. */
    public void clearLodCmdRing() {
        lodCmd.clear();
    }

    /**
     * Returns the off-heap GPU metadata mirror ({@code MGM1}) {@link DualSpscRing} backing region,
     * lazily allocating it (64 KiB, {@code Arena.global()}), or {@code null} on a dedicated
     * server or after shutdown.
     */
    public OffHeapRegion gpuMetaRing() {
        if (dedicatedServer) {
            return null;
        }
        DualSpscRing ring = gpuMetaMirror.ensure();
        if (ring != null && initialized && backend.isBound()) {
            gpuMetaMirror.publishIfNeeded();
        }
        return ring != null ? ring.region() : null;
    }

    /** Returns the native address of the GPU metadata mirror ring, or {@code 0L} when unallocated. */
    public long gpuMetaRingAddress() {
        return gpuMetaMirror.address();
    }

    /** Pushes one raw {@code MGM1} record into {@value #CFG_GPU_META_RING} (client only). */
    public boolean publishGpuMetaRecord(byte[] buf, int off, int len) {
        if (shutdownDone || dedicatedServer) {
            return false;
        }
        return gpuMetaMirror.tryPush(buf, off, len, 0L);
    }

    /** Discards all unread {@code MGM1} records from {@value #CFG_GPU_META_RING}. */
    public void clearGpuMetaRing() {
        gpuMetaMirror.clear();
    }

    /**
     * Publishes or updates in-place the fixed {@code 131,136}-byte {@code MRS2} compiled-section
     * seam-mask region under {@value #CFG_RENDERED_SECTIONS_REGION} using a 64-bit seqlock at
     * offset {@link LodBridgeCodec#MRS2_OFF_SEQ} (allocates once; zero {@code Arena.global()} leak).
     */
    public boolean publishRenderedSectionsRegion(byte[] mrs2Bytes) {
        if (shutdownDone || dedicatedServer || mrs2Bytes == null
            || mrs2Bytes.length != LodBridgeCodec.MRS2_TOTAL_BYTES) {
            return false;
        }
        return renderedSectionsRegion.publishInPlaceSeqlock(
            mrs2Bytes, LodBridgeCodec.MRS2_TOTAL_BYTES, LodBridgeCodec.MRS2_OFF_SEQ);
    }

    /** Resets the {@code MRS2} header epoch/radius in-place without leaking the retained buffer. */
    public void clearRenderedSectionsRegion() {
        renderedSectionsRegion.zeroBodyInPlaceSeqlock(
            LodBridgeCodec.MRS2_OFF_SEQ, 16L, LodBridgeCodec.MRS2_HEADER_BYTES - 16L);
    }

    /** Returns the retained {@code MRS2} region for tests, or {@code null} when unallocated. */
    OffHeapRegion renderedSectionsRegionForTest() {
        return renderedSectionsRegion.current();
    }

    /**
     * Returns the off-heap client HUD mirror ({@code MHD1}) {@link DualSpscRing} backing region,
     * lazily allocating it, or {@code null} after shutdown.
     */
    public OffHeapRegion hudMirrorRing() {
        DualSpscRing ring = hudMirror.ensure();
        if (ring != null && initialized && backend.isBound()) {
            hudMirror.publishIfNeeded();
        }
        return ring != null ? ring.region() : null;
    }

    /** Returns the native address of the HUD mirror ring, or {@code 0L} when unallocated. */
    public long hudMirrorRingAddress() {
        return hudMirror.address();
    }

    /**
     * Pushes one raw {@code MHD1} record into {@value #CFG_HUD_MIRROR_RING}.
     * Returns {@code false} on a dedicated server or when no active mod holds {@link HostAbi#CAP_HUD}.
     */
    public boolean publishHudMirrorRecord(byte[] buf, int off, int len) {
        if (shutdownDone || !isHudMirrorActive()) {
            return false;
        }
        synchronized (hudMsgSeqLock) {
            return hudMirror.push(buf, off, len);
        }
    }

    /**
     * Pushes one 32-byte {@link HudBridgeCodec#MHD1_OP_SCREEN_EDITOR} record into
     * {@value #CFG_HUD_MIRROR_RING}. Returns {@code false} on a dedicated server or when no active
     * mod holds {@link HostAbi#CAP_HUD} or {@link HostAbi#CAP_INPUT_WRITE}.
     */
    public boolean publishScreenEditorRecord(byte[] buf, int off, int len) {
        if (shutdownDone || !isScreenEditorMirrorActive()
            || buf == null || off < 0 || len != HudBridgeCodec.MHD1_SCREEN_EDITOR_BYTES
            || off > buf.length - len
            || Xxh64.le32(buf, off) != HudBridgeCodec.MHD1_MAGIC
            || Xxh64.le32(buf, off + 4) != HudBridgeCodec.MHD1_OP_SCREEN_EDITOR) {
            return false;
        }
        synchronized (hudMsgSeqLock) {
            return hudMirror.push(buf, off, len);
        }
    }

    /**
     * Assigns a strictly increasing 1-based sequence number and enqueues one displayed client
     * message into {@value #CFG_HUD_MIRROR_RING} while {@link #isHudMirrorActive()} is {@code true}.
     * If the ring is full, the sequence number is still consumed so readers observe a gap.
     * Returns the assigned sequence number, or {@code 0L} when skipped or invalid.
     */
    public long recordClientMessage(int kind, long senderHi, long senderLo, String text) {
        if (shutdownDone || !isHudMirrorActive() || !HudBridgeCodec.isValidMsgKind(kind)) {
            return 0L;
        }
        synchronized (hudMsgSeqLock) {
            if (hudMsgScratch == null) {
                hudMsgScratch = new byte[HudBridgeCodec.MHD1_MSG_MAX_BYTES];
            }
            long seq = ++hudMsgSeq;
            int len = HudBridgeCodec.encodeMessage(hudMsgScratch, 0, seq, kind, senderHi, senderLo, text);
            if (len <= 0) {
                return 0L;
            }
            hudMirror.push(hudMsgScratch, 0, len);
            return seq;
        }
    }

    /**
     * Drops unread {@code MHD1} records and enqueues an {@link HudBridgeCodec#MHD1_OP_CLEAR}
     * marker when the HUD mirror ring has been allocated, keeping sequence numbers monotonic.
     */
    public void clearHudMirror() {
        synchronized (hudMsgSeqLock) {
            if (!hudMirror.isAllocated()) {
                return;
            }
            hudMirror.clear();
            if (!shutdownDone) {
                byte[] clr = new byte[HudBridgeCodec.MHD1_HEADER_BYTES];
                HudBridgeCodec.encodeHudClear(clr, 0);
                hudMirror.push(clr, 0, clr.length);
            }
        }
    }

    /**
     * Returns the off-heap block-change mirror ({@code MBC1}) {@link DualSpscRing} backing region,
     * lazily allocating it, or {@code null} after shutdown.
     */
    public OffHeapRegion blockChangeRing() {
        DualSpscRing ring = blockChangeMirror.ensure();
        if (ring != null && initialized && backend.isBound()) {
            blockChangeMirror.publishIfNeeded();
        }
        return ring != null ? ring.region() : null;
    }

    /** Returns the native address of the block-change mirror ring, or {@code 0L} when unallocated. */
    public long blockChangeRingAddress() {
        return blockChangeMirror.address();
    }

    /**
     * Assigns a strictly increasing 1-based sequence number and enqueues one mirrored block change
     * into {@value #CFG_BLOCK_CHANGE_RING} while {@link #isWorldReadActive()} is {@code true}.
     * If the ring is full, the sequence number is still consumed so readers observe a gap.
     * Returns the assigned sequence number, or {@code 0L} when skipped.
     */
    public long recordBlockChange(int dim, int x, int y, int z, int stateId) {
        if (shutdownDone || !isWorldReadActive()) {
            return 0L;
        }
        synchronized (blockChangeSeqLock) {
            long seq = ++blockChangeSeq;
            HudBridgeCodec.encodeBlockChange(blockChangeScratch, 0, seq, dim, x, y, z, stateId);
            blockChangeMirror.push(blockChangeScratch, 0, HudBridgeCodec.MBC1_CHANGE_BYTES);
            return seq;
        }
    }

    /**
     * Drops unread {@code MBC1} records and enqueues an {@link HudBridgeCodec#MBC1_OP_CLEAR}
     * marker when the block-change ring has been allocated, keeping sequence numbers monotonic.
     */
    public void clearBlockChangeMirror() {
        synchronized (blockChangeSeqLock) {
            if (!blockChangeMirror.isAllocated()) {
                return;
            }
            blockChangeMirror.clear();
            if (!shutdownDone) {
                byte[] clr = new byte[HudBridgeCodec.MBC1_HEADER_BYTES];
                HudBridgeCodec.encodeBlockChangeClear(clr, 0);
                blockChangeMirror.push(clr, 0, clr.length);
            }
        }
    }

    /**
     * Returns the off-heap world metadata and sign mirror ({@code MWM1}) {@link DualSpscRing}
     * backing region, lazily allocating it, or {@code null} after shutdown.
     */
    public OffHeapRegion worldMetaRing() {
        DualSpscRing ring = worldMetaMirror.ensure();
        if (ring != null && initialized && backend.isBound()) {
            worldMetaMirror.publishIfNeeded();
        }
        return ring != null ? ring.region() : null;
    }

    /** Returns the native address of the world metadata mirror ring, or {@code 0L} when unallocated. */
    public long worldMetaRingAddress() {
        return worldMetaMirror.address();
    }

    /**
     * Pushes one {@code MWM1} {@code WorldInfo} or control record into {@value #CFG_WORLD_META_RING}.
     * Returns {@code false} after shutdown or when no active mod holds {@link HostAbi#CAP_WORLD_READ}.
     */
    public boolean publishWorldMetaRecord(byte[] buf, int off, int len) {
        if (shutdownDone || !isWorldReadActive()) {
            return false;
        }
        synchronized (worldMetaLock) {
            return worldMetaMirror.push(buf, off, len);
        }
    }

    /**
     * Pushes one {@code MWM1} world-identity or dimension-name record (ops {@code 8..10}) into
     * {@value #CFG_WORLD_META_RING} without requiring {@link HostAbi#CAP_WORLD_READ}, so the
     * native runtime can keep {@code WorldIdentity} available internally (for example to
     * world-scoped caches) while {@code WorldRead} still enforces {@link HostAbi#CAP_WORLD_READ}.
     */
    public boolean publishWorldIdentityRecord(byte[] buf, int off, int len) {
        if (shutdownDone || buf == null || off < 0 || len < WorldMetaCodec.MWM1_HEADER_BYTES
            || len > buf.length - off) {
            return false;
        }
        int op = Xxh64.le32(buf, off + 4);
        if (Xxh64.le32(buf, off) != WorldMetaCodec.MWM1_MAGIC
            || (op != WorldMetaCodec.OP_WORLD_IDENTITY_SET
                && op != WorldMetaCodec.OP_DIM_NAME_SET
                && op != WorldMetaCodec.OP_DIM_NAME_CLEAR)) {
            return false;
        }
        synchronized (worldMetaLock) {
            return worldMetaMirror.push(buf, off, len);
        }
    }

    /** Returns the monotonic count of {@link #clearWorldMetaMirror()} calls on this runtime. */
    public long worldMetaClearSeq() {
        return worldMetaClearSeq;
    }

    /**
     * Pushes one 16-byte {@link WorldMetaCodec#OP_BLOCK_ACKS_SET} record into
     * {@value #CFG_WORLD_META_RING} without touching {@value #CFG_HUD_MIRROR_RING}.
     * Returns {@code false} after shutdown, on a dedicated server, or when no active mod holds
     * {@link HostAbi#CAP_WORLD_READ}.
     */
    public boolean publishBlockAcks(int sent, int confirmed) {
        if (shutdownDone || !isBlockAckMirrorActive()) {
            return false;
        }
        synchronized (worldMetaLock) {
            int len = WorldMetaCodec.encodeBlockAcksSet(blockAcksScratch, 0, sent, confirmed);
            return len > 0 && worldMetaMirror.push(blockAcksScratch, 0, len);
        }
    }

    /**
     * Enqueues {@code OP_BLOCK_ACKS_SET(0, 0)} on {@value #CFG_WORLD_META_RING} when the ring is
     * already allocated, without wiping mirrored {@code WorldInfo} or signs (for example on a
     * singleplayer dimension change or when {@link HostAbi#CAP_WORLD_READ} is released).
     * Returns {@code false} after shutdown, on a dedicated server, or if the ring rejected the push.
     */
    public boolean clearBlockAcksMirror() {
        if (shutdownDone || isDedicatedServer()) {
            return false;
        }
        synchronized (worldMetaLock) {
            if (!worldMetaMirror.isAllocated()) {
                return true;
            }
            int len = WorldMetaCodec.encodeBlockAcksSet(blockAcksScratch, 0, 0, 0);
            return len > 0 && worldMetaMirror.push(blockAcksScratch, 0, len);
        }
    }

    /**
     * Backpressure-friendly push for {@code MWM1} sign records into {@value #CFG_WORLD_META_RING}.
     * Keeps {@link WorldMetaCodec#SIGN_RING_RESERVE_BYTES} free so sign bursts cannot starve
     * {@code WorldInfo} updates, and returns {@code false} without logging a drop warning when full.
     */
    public boolean tryPublishWorldMetaSignRecord(byte[] buf, int off, int len) {
        if (shutdownDone || !isWorldReadActive()) {
            return false;
        }
        synchronized (worldMetaLock) {
            return worldMetaMirror.tryPush(buf, off, len, WorldMetaCodec.SIGN_RING_RESERVE_BYTES);
        }
    }

    /**
     * Drops unread {@code MWM1} records and enqueues a {@link WorldMetaCodec#OP_CLEAR_ALL} marker
     * when the world metadata mirror ring has been allocated.
     */
    public void clearWorldMetaMirror() {
        synchronized (worldMetaLock) {
            worldMetaClearSeq++;
            if (!worldMetaMirror.isAllocated()) {
                return;
            }
            worldMetaMirror.clear();
            if (!shutdownDone) {
                byte[] clr = new byte[WorldMetaCodec.MWM1_HEADER_BYTES];
                WorldMetaCodec.encodeClearAll(clr, 0);
                worldMetaMirror.push(clr, 0, clr.length);
            }
        }
    }

    /** Returns the active operator {@link BulkNetScheduler.Policy} parsed from system properties. */
    public BulkNetScheduler.Policy bulkNetPolicy() {
        return bulkNetPolicy;
    }

    /** Replaces the active operator {@link BulkNetScheduler.Policy}. */
    public void setBulkNetPolicy(BulkNetScheduler.Policy policy) {
        this.bulkNetPolicy = Objects.requireNonNull(policy, "policy");
    }

    /** Returns the monotonic epoch incremented whenever the bulk-net sideband rings are cleared. */
    public long bulkNetResetEpoch() {
        return bulkNetResetEpoch.get();
    }

    /** Returns {@code true} when either lazy {@code MBN1} bulk-net ring has been allocated. */
    public boolean isBulkNetAllocated() {
        return bulkNetTx.isAllocated() || bulkNetRx.isAllocated();
    }

    /** Lazily allocates and publishes both {@code 8 MiB} {@code MBN1} bulk-net rings. */
    public void ensureBulkNetRings() {
        bulkNetTxRing();
        bulkNetRxRing();
    }

    /** Returns the lazy {@code 8 MiB} {@value #CFG_BULK_NET_TX_RING} region, or {@code null} after shutdown. */
    public OffHeapRegion bulkNetTxRing() {
        DualSpscRing ring = bulkNetTx.ensure();
        if (ring != null && initialized && backend.isBound()) {
            bulkNetTx.publishIfNeeded();
        }
        return ring != null ? ring.region() : null;
    }

    /** Returns the lazy {@code 8 MiB} {@value #CFG_BULK_NET_RX_RING} region, or {@code null} after shutdown. */
    public OffHeapRegion bulkNetRxRing() {
        DualSpscRing ring = bulkNetRx.ensure();
        if (ring != null && initialized && backend.isBound()) {
            bulkNetRx.publishIfNeeded();
        }
        return ring != null ? ring.region() : null;
    }

    /** Returns the native address of {@value #CFG_BULK_NET_TX_RING}, or {@code 0L} when unallocated. */
    public long bulkNetTxRingAddress() {
        return bulkNetTx.address();
    }

    /** Returns the native address of {@value #CFG_BULK_NET_RX_RING}, or {@code 0L} when unallocated. */
    public long bulkNetRxRingAddress() {
        return bulkNetRx.address();
    }

    /** Pops the next exact-sized {@code MBN1} TX record from {@value #CFG_BULK_NET_TX_RING}, or {@code null}. */
    public byte[] pollBulkNetTx() {
        return bulkNetTx.pollAlloc(BulkNetScheduler.MAX_MBN1_TX_RECORD_BYTES);
    }

    /**
     * Attempts to push one {@code MBN1} RX record into {@value #CFG_BULK_NET_RX_RING} without
     * dropping on full; data records leave {@link BulkNetScheduler#RX_RING_CONTROL_RESERVE_BYTES}
     * free so small control records are never starved.
     */
    public boolean tryPushBulkNetRx(byte[] rec, boolean isData) {
        if (rec == null || rec.length == 0) {
            return false;
        }
        long reserve = isData ? BulkNetScheduler.RX_RING_CONTROL_RESERVE_BYTES : 0L;
        return bulkNetRx.tryPush(rec, 0, rec.length, reserve);
    }

    /** Clears unread {@code MBN1} bulk-net ring records when allocated and emits a reset marker. */
    public void clearBulkNetRings() {
        if (bulkNetTx.isAllocated()) {
            bulkNetTx.clear();
        }
        if (bulkNetRx.isAllocated()) {
            bulkNetRx.clear();
            if (!shutdownDone) {
                byte[] rst = BulkNetScheduler.encodeMbn1Reset(BulkNetScheduler.SIDE_BOTH);
                bulkNetRx.push(rst, 0, rst.length);
            }
        }
        bulkNetResetEpoch.incrementAndGet();
    }

    /**
     * Stores or clears ({@code power <= 0}) the mod-emitted redstone signal ({@code 0..15}) at
     * {@code (dim, x, y, z)} and returns the previous emitted power ({@code 0} if unset).
     */
    public int setEmittedRedstone(int dim, int x, int y, int z, int power) {
        int clamped = power < 0 ? 0 : Math.min(15, power);
        RedstonePos key = new RedstonePos(dim, x, y, z);
        Integer prev = clamped == 0 ? emittedRedstone.remove(key) : emittedRedstone.put(key, Integer.valueOf(clamped));
        return prev != null ? prev.intValue() : 0;
    }

    /** Returns the mod-emitted redstone signal ({@code 0..15}) at {@code (dim, x, y, z)}. */
    public int getEmittedRedstone(int dim, int x, int y, int z) {
        if (emittedRedstone.isEmpty()) {
            return 0;
        }
        Integer v = emittedRedstone.get(new RedstonePos(dim, x, y, z));
        return v != null ? v.intValue() : 0;
    }

    /** Clears all stored mod-emitted redstone signals (called on server stop and shutdown). */
    public void clearEmittedRedstone() {
        emittedRedstone.clear();
    }

    /**
     * Publishes a compiled {@code MTAG} v1 CSR byte buffer to native runtime via
     * {@value #CFG_VANILLA_TAGS_MTAG_HEX}. Rejects {@code null}, empty, or oversized payloads.
     */
    public boolean publishVanillaTagsMtag(byte[] mtag) {
        if (shutdownDone || mtag == null || mtag.length < MTAG_V1_HEADER_BYTES) {
            return false;
        }
        if (mtag.length > MAX_VANILLA_TAGS_MTAG_BYTES) {
            diagRing.warn("VANILLA_TAGS_TOO_LARGE", "Skipped MTAG publish bytes=" + mtag.length);
            return false;
        }
        if (!backend.isBound()) {
            return false;
        }
        return setConfig(0L, CFG_VANILLA_TAGS_MTAG_HEX, toLowerHex(mtag)) == 0;
    }

    /**
     * Publishes a {@code VCAT} v1 vanilla registry catalog to {@value #CFG_VANILLA_CATALOG_VCAT_HEX},
     * deduplicating identical payloads across client and integrated-server startup.
     */
    public boolean publishVanillaCatalogVcat(byte[] vcat) {
        if (shutdownDone || vcat == null || vcat.length < VCAT_V1_HEADER_BYTES) {
            return false;
        }
        if (vcat.length > MAX_VANILLA_TAGS_MTAG_BYTES) {
            diagRing.warn("VANILLA_VCAT_TOO_LARGE", "Skipped VCAT publish bytes=" + vcat.length);
            return false;
        }
        if (!backend.isBound()) {
            return false;
        }
        long digest = Xxh64.hash(vcat, 0, vcat.length, 0L);
        int count = (vcat[8] & 0xFF) | ((vcat[9] & 0xFF) << 8) | ((vcat[10] & 0xFF) << 16) | ((vcat[11] & 0xFF) << 24);
        synchronized (vcatPublishLock) {
            if (hasPublishedVcat && lastVcatEntryCount == count && lastVcatHash == digest) {
                return true;
            }
            if (setConfig(0L, CFG_VANILLA_CATALOG_VCAT_HEX, toLowerHex(vcat)) != 0) {
                return false;
            }
            hasPublishedVcat = true;
            lastVcatEntryCount = count;
            lastVcatHash = digest;
            return true;
        }
    }

    /**
     * Publishes a compact {@code MRC2} v2 vanilla recipe graph to {@value #CFG_VANILLA_RECIPES_MRC2_HEX}.
     */
    public boolean publishVanillaRecipesMrc2(byte[] mrc2) {
        if (shutdownDone || mrc2 == null || mrc2.length < MRCP2_COMPACT_MIN) {
            return false;
        }
        if (mrc2.length > MAX_VANILLA_TAGS_MTAG_BYTES) {
            diagRing.warn("VANILLA_RECIPES_TOO_LARGE", "Skipped MRC2 publish bytes=" + mrc2.length);
            return false;
        }
        if (!backend.isBound()) {
            return false;
        }
        return setConfig(0L, CFG_VANILLA_RECIPES_MRC2_HEX, toLowerHex(mrc2)) == 0;
    }

    /**
     * Encodes {@code entries} into the deterministic little-endian {@code VCAT} v1 wire format
     * consumed by {@code packages/runtime/world.blood} and JEI.
     */
    public static byte[] encodeVcatV1(List<VcatEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            byte[] empty = new byte[VCAT_V1_HEADER_BYTES];
            Xxh64.putLe32(empty, 0, VCAT_V1_MAGIC);
            empty[4] = 1;
            Xxh64.putLe32(empty, 12, VCAT_V1_HEADER_BYTES);
            return empty;
        }
        record Enc(byte kind, byte maxStack, int maxDamage, long hash, byte[] id, byte[] name, byte[] tab, String idStr) {}
        List<Enc> valid = new ArrayList<>(entries.size());
        long total = VCAT_V1_HEADER_BYTES;
        for (VcatEntry e : entries) {
            if (e == null || (e.kind() != VCAT_KIND_ITEM && e.kind() != VCAT_KIND_FLUID) || e.id() == null || e.id().isEmpty()) {
                continue;
            }
            byte[] idb = e.id().getBytes(StandardCharsets.UTF_8);
            byte[] nameb = (e.displayName() != null ? e.displayName() : "").getBytes(StandardCharsets.UTF_8);
            byte[] tabb = (e.tabId() != null ? e.tabId() : "").getBytes(StandardCharsets.UTF_8);
            if (idb.length == 0 || idb.length > 0xFFFF || nameb.length > 0xFFFF || tabb.length > 0xFFFF) {
                continue;
            }
            long h = Xxh64.hash(idb, 0, idb.length, 0L);
            if (h == 0L) {
                continue;
            }
            long next = total + VCAT_V1_ENTRY_BYTES + idb.length + nameb.length + tabb.length;
            if (next > MAX_VANILLA_TAGS_MTAG_BYTES) {
                break;
            }
            int ms = Math.max(1, Math.min(255, e.maxStack()));
            int md = Math.max(0, e.maxDamage());
            valid.add(new Enc(e.kind(), (byte) ms, md, h, idb, nameb, tabb, e.id()));
            total = next;
        }
        valid.sort(Comparator.comparingInt(Enc::kind).thenComparing(Enc::idStr));
        byte[] out = new byte[(int) total];
        Xxh64.putLe32(out, 0, VCAT_V1_MAGIC);
        out[4] = 1;
        out[5] = 0;
        out[6] = 0;
        out[7] = 0;
        Xxh64.putLe32(out, 8, valid.size());
        Xxh64.putLe32(out, 12, (int) total);
        int p = VCAT_V1_HEADER_BYTES;
        for (Enc e : valid) {
            out[p] = e.kind();
            out[p + 1] = e.maxStack();
            out[p + 2] = (byte) (e.id().length & 0xFF);
            out[p + 3] = (byte) ((e.id().length >>> 8) & 0xFF);
            out[p + 4] = (byte) (e.name().length & 0xFF);
            out[p + 5] = (byte) ((e.name().length >>> 8) & 0xFF);
            out[p + 6] = (byte) (e.tab().length & 0xFF);
            out[p + 7] = (byte) ((e.tab().length >>> 8) & 0xFF);
            Xxh64.putLe32(out, p + 8, e.maxDamage());
            putLe64(out, p + 12, e.hash());
            p += VCAT_V1_ENTRY_BYTES;
            System.arraycopy(e.id(), 0, out, p, e.id().length); p += e.id().length;
            System.arraycopy(e.name(), 0, out, p, e.name().length); p += e.name().length;
            System.arraycopy(e.tab(), 0, out, p, e.tab().length); p += e.tab().length;
        }
        return out;
    }

    private final class SidebandRing {
        private final String cfgKey;
        private final String tag;
        private final long capacity;
        private final Object publishLock = new Object();
        private final Object lock = new Object();
        private volatile DualSpscRing ring;
        private volatile boolean publishPending;
        private long publishedAddr;
        private long publishedLen;
        private boolean fullWarned;

        SidebandRing(String cfgKey, String tag, long capacity) {
            this.cfgKey = cfgKey;
            this.tag = tag;
            this.capacity = capacity;
        }

        boolean isAllocated() {
            return this.ring != null;
        }

        boolean isPublishPending() {
            return this.publishPending;
        }

        long address() {
            DualSpscRing r = this.ring;
            return r != null ? r.address() : 0L;
        }

        /** Returns {@code 1} if rebound, {@code 0} if unchanged, {@code -1} if rebind failed. */
        int rebindIfZeroLocked() {
            synchronized (lock) {
                DualSpscRing cur = this.ring;
                if (cur != null && cur.address() == 0L) {
                    DualSpscRing fresh = allocate();
                    if (fresh != null && fresh.address() != 0L) {
                        migrateRingRecords(cur, fresh);
                        this.ring = fresh;
                        this.publishPending = true;
                        return 1;
                    }
                    return -1;
                }
                return 0;
            }
        }

        DualSpscRing ensure() {
            if (shutdownDone) {
                return null;
            }
            if (offHeapAddressesReady || offHeapRebindFailed) {
                DualSpscRing existing = this.ring;
                if (existing != null) {
                    return existing;
                }
                synchronized (lock) {
                    return ensureLocked();
                }
            }
            synchronized (ringRebindLock) {
                synchronized (lock) {
                    return ensureLocked();
                }
            }
        }

        private DualSpscRing ensureLocked() {
            if (shutdownDone) {
                return null;
            }
            DualSpscRing existing = this.ring;
            if (existing != null) {
                return existing;
            }
            DualSpscRing created = allocate();
            if (created != null) {
                this.ring = created;
                this.publishPending = true;
            }
            return created;
        }

        private DualSpscRing allocate() {
            long total = DualSpscRing.totalBytesForCapacity(capacity);
            OffHeapRegion region = backend.allocAligned(total, HostAbi.ALIGNMENT);
            if (region == null || region.byteSize() < total) {
                diagRing.warn(tag + "_RING_ALLOC_FAIL", "Failed allocating " + cfgKey + " bytes=" + total);
                return null;
            }
            return DualSpscRing.initialize(region, capacity);
        }

        boolean push(byte[] buf, int off, int len) {
            return pushInternal(buf, off, len, 0L, true);
        }

        boolean tryPush(byte[] buf, int off, int len, long reserveBytes) {
            return pushInternal(buf, off, len, Math.max(0L, reserveBytes), false);
        }

        private boolean pushInternal(byte[] buf, int off, int len, long reserveBytes, boolean warnOnFull) {
            if (shutdownDone || buf == null || off < 0 || len <= 0 || off > buf.length - len) {
                return false;
            }
            boolean pushed;
            if (!offHeapAddressesReady && !offHeapRebindFailed) {
                synchronized (ringRebindLock) {
                    pushed = pushLocked(buf, off, len, reserveBytes, warnOnFull);
                }
            } else {
                pushed = pushLocked(buf, off, len, reserveBytes, warnOnFull);
            }
            if (pushed && initialized && backend.isBound() && publishPending) {
                publishIfNeeded();
            }
            return pushed;
        }

        private boolean pushLocked(byte[] buf, int off, int len, long reserveBytes, boolean warnOnFull) {
            synchronized (lock) {
                if (shutdownDone) {
                    return false;
                }
                DualSpscRing r = ensureLocked();
                if (r == null) {
                    return false;
                }
                if (!warnOnFull || reserveBytes > 0L) {
                    long needed = (long) DualSpscRing.RECORD_PREFIX_BYTES + (long) len + reserveBytes;
                    if (r.freeBytes() < needed) {
                        return false;
                    }
                }
                boolean pushed = r.tryPush(buf, off, len);
                if (!pushed) {
                    if (warnOnFull && !fullWarned) {
                        fullWarned = true;
                        diagRing.warn(tag + "_RING_FULL", "Dropped " + cfgKey + " record len=" + len);
                    }
                } else {
                    fullWarned = false;
                }
                return pushed;
            }
        }

        int peekLength() {
            if (shutdownDone) {
                return -1;
            }
            synchronized (lock) {
                DualSpscRing r = this.ring;
                if (r == null) {
                    return -1;
                }
                try {
                    return r.peekLength();
                } catch (IllegalStateException ex) {
                    diagRing.warn(tag + "_RING_CORRUPT", "Resetting corrupt " + cfgKey + ": " + ex.getMessage());
                    r.reset();
                    return -1;
                }
            }
        }

        long usedBytes() {
            DualSpscRing r = this.ring;
            if (r == null || shutdownDone) {
                return 0L;
            }
            long used = r.usedBytes();
            return Long.compareUnsigned(used, r.capacity()) > 0 ? 0L : used;
        }

        int poll(byte[] dst) {
            if (shutdownDone || dst == null) {
                return -1;
            }
            synchronized (lock) {
                DualSpscRing r = this.ring;
                if (r == null) {
                    return -1;
                }
                try {
                    return r.tryPop(dst);
                } catch (IllegalStateException ex) {
                    diagRing.warn(tag + "_RING_CORRUPT", "Resetting corrupt " + cfgKey + ": " + ex.getMessage());
                    r.reset();
                    return -1;
                }
            }
        }

        byte[] pollAlloc(int maxBytes) {
            if (shutdownDone) {
                return null;
            }
            synchronized (lock) {
                DualSpscRing r = this.ring;
                if (r == null) {
                    return null;
                }
                try {
                    int len = r.peekLength();
                    if (len < 0) {
                        return null;
                    }
                    if (len > maxBytes) {
                        r.tryPop(new byte[0], 0, 0);
                        diagRing.warn(tag + "_RING_OVERSIZE", "Dropped oversized " + cfgKey + " record len=" + len);
                        return null;
                    }
                    return r.tryPop();
                } catch (IllegalStateException ex) {
                    diagRing.warn(tag + "_RING_CORRUPT", "Resetting corrupt " + cfgKey + ": " + ex.getMessage());
                    r.reset();
                    return null;
                }
            }
        }

        void publishIfNeeded() {
            if (shutdownDone || !initialized || !backend.isBound()) {
                return;
            }
            synchronized (publishLock) {
                if (shutdownDone || !initialized || !backend.isBound()) {
                    return;
                }
                DualSpscRing r = this.ring;
                if (r == null) {
                    this.publishPending = false;
                    return;
                }
                long addr = r.address();
                long len = r.region().byteSize();
                if (addr == 0L || len <= 0L) {
                    if (offHeapRebindFailed) {
                        this.publishPending = false;
                    }
                    return;
                }
                boolean hadDifferent;
                synchronized (lock) {
                    if (shutdownDone || this.ring != r) {
                        return;
                    }
                    if (this.publishedAddr == addr && this.publishedLen == len) {
                        this.publishPending = false;
                        return;
                    }
                    hadDifferent = (this.publishedAddr != 0L);
                }
                this.publishPending = false;
                if (hadDifferent) {
                    try {
                        backend.setConfig(0L, cfgKey, "");
                    } catch (Throwable t) {
                        rethrowIfVmError(t);
                        diagRing.warn(tag + "_CLEAR_CONFIG_FAIL", "Failed clearing " + cfgKey + " before rebind: " + t);
                    }
                }
                String descriptor = Long.toUnsignedString(addr) + ":" + Long.toUnsignedString(len);
                int rc;
                try {
                    rc = backend.setConfig(0L, cfgKey, descriptor);
                } catch (Throwable t) {
                    rethrowIfVmError(t);
                    diagRing.warn(tag + "_PUBLISH_FAIL", "Failed publishing " + cfgKey + ": " + t);
                    return;
                }
                if (rc < 0) {
                    diagRing.warn(tag + "_PUBLISH_FAIL", "setConfig rejected " + cfgKey + " rc=" + rc);
                    return;
                }
                synchronized (lock) {
                    if (!shutdownDone && this.ring == r) {
                        this.publishedAddr = addr;
                        this.publishedLen = len;
                    }
                }
            }
        }

        void clear() {
            synchronized (lock) {
                fullWarned = false;
                DualSpscRing r = this.ring;
                if (r == null) {
                    return;
                }
                OffHeapRegion region = r.region();
                long cap = r.capacity();
                long head = region.loadLongAcquire(DualSpscRing.RING_OFF_HEAD);
                long tail = region.loadLongAcquire(DualSpscRing.RING_OFF_TAIL);
                long used = head - tail;
                if (used != 0L && Long.compareUnsigned(used, cap) <= 0) {
                    region.storeLongRelease(DualSpscRing.RING_OFF_TAIL, head);
                } else if (Long.compareUnsigned(used, cap) > 0) {
                    r.reset();
                }
            }
        }

        void clearOnShutdown() {
            DualSpscRing prev;
            synchronized (publishLock) {
                boolean wasPublished;
                synchronized (lock) {
                    prev = this.ring;
                    wasPublished = (this.publishedAddr != 0L);
                    this.ring = null;
                    this.publishPending = false;
                    this.publishedAddr = 0L;
                    this.publishedLen = 0L;
                    this.fullWarned = false;
                }
                if (wasPublished && backend.isBound()) {
                    try {
                        backend.setConfig(0L, cfgKey, "");
                    } catch (Throwable t) {
                        rethrowIfVmError(t);
                        diagRing.warn(tag + "_CLEAR_CONFIG_FAIL", "Failed clearing " + cfgKey + ": " + t);
                    }
                }
            }
            if (prev != null) {
                prev.reset();
            }
        }
    }

    /**
     * Copies a validated {@code MBF1} v1 block-state registry snapshot into a retained off-heap
     * region and publishes {@code "<addr>:<len>"} under {@value #CFG_BLOCK_FACTS_REGION} on both
     * client and dedicated-server runtimes.
     */
    public boolean publishBlockFactsRegion(byte[] mbf1Bytes) {
        return blockFactsRegion.publish(mbf1Bytes, BlockFactsCodec.MBF1_HEADER_BYTES, BlockFactsCodec.MBF1_MAX_BYTES);
    }

    /**
     * Copies a validated {@code MBA1} v1 client-only block-appearance snapshot into a retained
     * off-heap region and publishes {@code "<addr>:<len>"} under
     * {@value #CFG_BLOCK_APPEARANCE_REGION}. Returns {@code false} on a dedicated server, after
     * shutdown, when no active mod holds {@link HostAbi#CAP_WORLD_READ}, or when the header is invalid.
     */
    public boolean publishBlockAppearanceRegion(byte[] mba1Bytes) {
        if (shutdownDone || !isBlockAppearanceActive() || !BlockAppearanceCodec.hasValidMba1Header(mba1Bytes)) {
            return false;
        }
        return blockAppearanceRegion.publish(
            mba1Bytes, BlockAppearanceCodec.MBA1_HEADER_BYTES, BlockAppearanceCodec.MBA1_MAX_BYTES
        );
    }

    /** Clears and retires any published {@code MBA1} v1 block-appearance region. */
    public void clearBlockAppearanceRegion() {
        blockAppearanceRegion.clearOnShutdown();
    }

    /** Returns {@code true} while an {@code MBA1} block-appearance region is retained. */
    public boolean hasBlockAppearanceRegion() {
        return blockAppearanceRegion.current() != null;
    }

    /**
     * Copies a validated {@code MBT1} v1 client-only biome-tint snapshot into a retained off-heap
     * region and publishes {@code "<addr>:<len>"} under {@value #CFG_BIOME_TINTS_REGION}. Returns
     * {@code false} on a dedicated server, after shutdown, when no active mod holds
     * {@link HostAbi#CAP_WORLD_READ}, or when the header is invalid.
     */
    public boolean publishBiomeTintsRegion(byte[] mbt1Bytes) {
        if (shutdownDone || !isBlockAppearanceActive() || !BlockAppearanceCodec.hasValidMbt1Header(mbt1Bytes)) {
            return false;
        }
        return biomeTintsRegion.publish(
            mbt1Bytes, BlockAppearanceCodec.MBT1_HEADER_BYTES, BlockAppearanceCodec.MBT1_MAX_BYTES
        );
    }

    /** Clears and retires any published {@code MBT1} v1 biome-tint region. */
    public void clearBiomeTintsRegion() {
        biomeTintsRegion.clearOnShutdown();
    }

    /** Returns {@code true} while an {@code MBT1} biome-tint region is retained. */
    public boolean hasBiomeTintsRegion() {
        return biomeTintsRegion.current() != null;
    }

    /**
     * Copies a validated {@code MTL1} v1 item tool-rule snapshot into a retained off-heap
     * region and publishes {@code "<addr>:<len>"} under {@value #CFG_TOOL_TABLE_REGION} on both
     * client and dedicated-server runtimes.
     */
    public boolean publishToolTableRegion(byte[] mtl1Bytes) {
        return toolTableRegion.publish(mtl1Bytes, BlockFactsCodec.MTL1_HEADER_BYTES, BlockFactsCodec.MTL1_MAX_BYTES);
    }

    /**
     * Copies a validated {@code MRB1} v1 client recipe book snapshot into a retained off-heap
     * region and publishes {@code "<addr>:<len>"} under {@value #CFG_CLIENT_RECIPES_REGION}.
     * Returns {@code false} on a dedicated server, after shutdown, when no active mod holds
     * {@link HostAbi#CAP_HUD}, or when the {@code MRB1} header is invalid.
     */
    public boolean publishClientRecipesRegion(byte[] mrb1Bytes) {
        if (shutdownDone || !isHudMirrorActive() || !RecipeBookCodec.hasValidHeader(mrb1Bytes)) {
            return false;
        }
        return clientRecipesRegion.publish(mrb1Bytes, RecipeBookCodec.MRB1_HEADER_BYTES, RecipeBookCodec.MRB1_MAX_BYTES);
    }

    /**
     * Clears and retires any published {@code MRB1} v1 client recipe book region, notifying the
     * native runtime with an empty {@value #CFG_CLIENT_RECIPES_REGION} descriptor when bound.
     */
    public void clearClientRecipesRegion() {
        clientRecipesRegion.clearOnShutdown();
    }

    /** Returns {@code true} while a client recipe book ({@code MRB1}) region is currently retained. */
    public boolean hasClientRecipesRegion() {
        return clientRecipesRegion.current() != null;
    }

    /**
     * Copies a validated {@code MRG1} v1 static built-in registry ID snapshot into a retained
     * off-heap region and publishes {@code "<addr>:<len>"} under
     * {@value #CFG_REGISTRY_IDS_STATIC_REGION} on both client and dedicated-server runtimes.
     */
    public boolean publishRegistryIdsStaticRegion(byte[] mrg1Bytes) {
        if (shutdownDone || !RegistryIdsCodec.hasValidHeader(mrg1Bytes, RegistryIdsCodec.MRG1_MAX_BYTES)) {
            return false;
        }
        return registryIdsStaticRegion.publish(
            mrg1Bytes, RegistryIdsCodec.MRG1_HEADER_BYTES, RegistryIdsCodec.MRG1_MAX_BYTES
        );
    }

    /**
     * Copies a validated {@code MRG1} v1 dynamic world registry ID snapshot into a retained
     * off-heap region and publishes {@code "<addr>:<len>"} under
     * {@value #CFG_REGISTRY_IDS_DYNAMIC_REGION} on both client and dedicated-server runtimes.
     */
    public boolean publishRegistryIdsDynamicRegion(byte[] mrg1Bytes) {
        if (shutdownDone || !RegistryIdsCodec.hasValidHeader(mrg1Bytes, RegistryIdsCodec.MRG1_MAX_DYNAMIC_BYTES)) {
            return false;
        }
        return registryIdsDynamicRegion.publish(
            mrg1Bytes, RegistryIdsCodec.MRG1_HEADER_BYTES, RegistryIdsCodec.MRG1_MAX_DYNAMIC_BYTES
        );
    }

    /**
     * Clears and retires any published {@code MRG1} v1 dynamic world registry ID region, notifying
     * the native runtime with an empty {@value #CFG_REGISTRY_IDS_DYNAMIC_REGION} descriptor when
     * bound. Leaves the static built-in registry ID region intact.
     */
    public void clearRegistryIdsDynamicRegion() {
        registryIdsDynamicRegion.clearOnShutdown();
    }

    /** Returns {@code true} while a static built-in registry ID ({@code MRG1}) region is retained. */
    public boolean hasRegistryIdsStaticRegion() {
        return registryIdsStaticRegion.current() != null;
    }

    /** Returns {@code true} while a dynamic world registry ID ({@code MRG1}) region is retained. */
    public boolean hasRegistryIdsDynamicRegion() {
        return registryIdsDynamicRegion.current() != null;
    }

    OffHeapRegion registryIdsStaticRegionForTest() {
        return registryIdsStaticRegion.current();
    }

    OffHeapRegion registryIdsDynamicRegionForTest() {
        return registryIdsDynamicRegion.current();
    }

    OffHeapRegion clientRecipesRegionForTest() {
        return clientRecipesRegion.current();
    }

    OffHeapRegion blockFactsRegionForTest() {
        return blockFactsRegion.current();
    }

    OffHeapRegion blockAppearanceRegionForTest() {
        return blockAppearanceRegion.current();
    }

    OffHeapRegion biomeTintsRegionForTest() {
        return biomeTintsRegion.current();
    }

    OffHeapRegion toolTableRegionForTest() {
        return toolTableRegion.current();
    }

    private final class RetainedRegion {
        private final String cfgKey;
        private final String tag;
        private OffHeapRegion region;
        private long publishedAddr;
        private boolean published;

        RetainedRegion(String cfgKey, String tag) {
            this.cfgKey = cfgKey;
            this.tag = tag;
        }

        synchronized OffHeapRegion current() {
            return this.region;
        }

        synchronized boolean publish(byte[] bytes, int minBytes, int maxBytes) {
            if (shutdownDone || bytes == null || bytes.length < minBytes || bytes.length > maxBytes
                    || backend == null || !backend.isBound()) {
                return false;
            }
            int len = bytes.length;
            OffHeapRegion prev = this.region;
            OffHeapRegion allocated = backend.allocAligned((long) len, HostAbi.ALIGNMENT);
            if (allocated == null || allocated.address() == 0L || allocated.byteSize() < (long) len) {
                retireOffHeapRegion(allocated, tag + "_RETIRE_FAIL");
                diagRing.warn(tag + "_ALLOC_FAIL", "Failed allocating " + cfgKey + " len=" + len);
                return false;
            }
            allocated.putBytes(0L, bytes, 0, len);
            backend.releaseFence();
            long addr = allocated.address();
            String descriptor = Long.toUnsignedString(addr) + ":" + Integer.toUnsignedString(len);
            int rc;
            try {
                rc = backend.setConfig(0L, cfgKey, descriptor);
            } catch (Throwable t) {
                rethrowIfVmError(t);
                retireOffHeapRegion(allocated, tag + "_RETIRE_FAIL");
                diagRing.warn(tag + "_PUBLISH_FAIL", "Failed publishing " + cfgKey + ": " + t);
                return false;
            }
            if (rc < 0) {
                retireOffHeapRegion(allocated, tag + "_RETIRE_FAIL");
                diagRing.warn(tag + "_PUBLISH_FAIL", "setConfig rejected " + cfgKey + " rc=" + rc);
                return false;
            }
            this.region = allocated;
            this.publishedAddr = addr;
            this.published = true;
            if (prev != null && prev != allocated) {
                retireOffHeapRegion(prev, tag + "_RETIRE_FAIL");
            }
            return true;
        }

        synchronized boolean publishInPlaceSeqlock(byte[] bytes, int exactLen, long seqOff) {
            if (shutdownDone || bytes == null || bytes.length != exactLen
                    || backend == null || !backend.isBound()) {
                return false;
            }
            OffHeapRegion cur = this.region;
            if (cur != null && this.published && cur.address() != 0L && cur.byteSize() >= (long) exactLen) {
                long prevSeq = cur.loadLongAcquire(seqOff);
                long odd = (prevSeq & ~1L) + 1L;
                cur.storeLongRelease(seqOff, odd);
                int afterSeq = (int) seqOff + 8;
                if (seqOff > 0L) {
                    cur.putBytes(0L, bytes, 0, (int) seqOff);
                }
                cur.putBytes((long) afterSeq, bytes, afterSeq, exactLen - afterSeq);
                long nextEven = odd + 1L;
                cur.storeLongRelease(seqOff, nextEven == 0L ? 2L : nextEven);
                return true;
            }
            // Ensure initial snapshot carries a non-zero even seqlock.
            long initSeq = LodBridgeCodec.getLongLE(bytes, (int) seqOff);
            if (initSeq == 0L || (initSeq & 1L) != 0L) {
                LodBridgeCodec.putLongLE(bytes, (int) seqOff, 2L);
            }
            return publish(bytes, exactLen, exactLen);
        }

        synchronized void zeroBodyInPlaceSeqlock(long seqOff, long zeroOff, long zeroLen) {
            OffHeapRegion cur = this.region;
            if (cur == null || cur.byteSize() < zeroOff + zeroLen) {
                return;
            }
            long prevSeq = cur.loadLongAcquire(seqOff);
            long odd = (prevSeq & ~1L) + 1L;
            cur.storeLongRelease(seqOff, odd);
            cur.fillZero(zeroOff, zeroLen);
            long nextEven = odd + 1L;
            cur.storeLongRelease(seqOff, nextEven == 0L ? 2L : nextEven);
        }

        synchronized void clearOnShutdown() {
            OffHeapRegion prev = this.region;
            boolean wasPublished = this.published || this.publishedAddr != 0L;
            this.region = null;
            this.publishedAddr = 0L;
            this.published = false;
            if (wasPublished && backend != null && backend.isBound()) {
                try {
                    backend.setConfig(0L, cfgKey, "");
                } catch (Throwable t) {
                    rethrowIfVmError(t);
                    diagRing.warn(tag + "_CLEAR_FAIL", "Failed clearing " + cfgKey + ": " + t);
                }
            }
            if (prev != null) {
                retireOffHeapRegion(prev, tag + "_RETIRE_FAIL");
            }
        }
    }

    /**
     * Copies UTF-8 LF-delimited {@code Block.BLOCK_STATE_REGISTRY} state strings into a retained
     * off-heap buffer and publishes {@code "<addr>:<len>"} under
     * {@value #CFG_SHADER_BLOCK_STATES_REGION} on client runtimes.
     */
    public boolean publishShaderBlockStatesRegion(byte[] utf8LfBytes) {
        if (dedicatedServer || shutdownDone || utf8LfBytes == null || utf8LfBytes.length == 0
                || backend == null || !backend.isBound()) {
            return false;
        }
        synchronized (blockStatesRegionLock) {
            if (dedicatedServer || shutdownDone || !backend.isBound()) {
                return false;
            }
            int len = utf8LfBytes.length;
            OffHeapRegion prev = this.blockStatesRegion;
            OffHeapRegion allocated = backend.allocAligned((long) len, HostAbi.ALIGNMENT);
            if (allocated == null || allocated.address() == 0L || allocated.byteSize() < (long) len) {
                retireOffHeapRegion(allocated, "SHADER_BLOCK_STATES_RETIRE_FAIL");
                diagRing.warn("SHADER_BLOCK_STATES_ALLOC_FAIL", "Failed allocating block states region len=" + len);
                return false;
            }
            allocated.putBytes(0L, utf8LfBytes, 0, len);
            backend.releaseFence();
            long addr = allocated.address();
            String descriptor = Long.toUnsignedString(addr) + ":" + Integer.toUnsignedString(len);
            int rc;
            try {
                rc = backend.setConfig(0L, CFG_SHADER_BLOCK_STATES_REGION, descriptor);
            } catch (Throwable t) {
                rethrowIfVmError(t);
                retireOffHeapRegion(allocated, "SHADER_BLOCK_STATES_RETIRE_FAIL");
                diagRing.warn("SHADER_BLOCK_STATES_PUBLISH_FAIL",
                    "Failed publishing " + CFG_SHADER_BLOCK_STATES_REGION + ": " + t);
                return false;
            }
            if (rc < 0) {
                retireOffHeapRegion(allocated, "SHADER_BLOCK_STATES_RETIRE_FAIL");
                diagRing.warn("SHADER_BLOCK_STATES_PUBLISH_FAIL",
                    "setConfig rejected " + CFG_SHADER_BLOCK_STATES_REGION + " rc=" + rc);
                return false;
            }
            this.blockStatesRegion = allocated;
            this.blockStatesPublishedAddr = addr;
            this.blockStatesPublishedLen = len;
            this.blockStatesPublished = true;
            if (prev != null && prev != allocated) {
                retireOffHeapRegion(prev, "SHADER_BLOCK_STATES_RETIRE_FAIL");
            }
            return true;
        }
    }

    private void retireOffHeapRegion(OffHeapRegion region, String diagCode) {
        if (region == null) {
            return;
        }
        try {
            if (region instanceof AutoCloseable) {
                ((AutoCloseable) region).close();
            }
        } catch (Throwable t) {
            rethrowIfVmError(t);
            diagRing.warn(diagCode, "Failed retiring off-heap region: " + t);
        }
    }

    OffHeapRegion shaderBlockStatesRegionForTest() {
        synchronized (blockStatesRegionLock) {
            return this.blockStatesRegion;
        }
    }

    private void clearShaderBlockStatesRegionOnShutdown() {
        synchronized (blockStatesRegionLock) {
            OffHeapRegion prev = this.blockStatesRegion;
            boolean wasPublished = this.blockStatesPublished || this.blockStatesPublishedAddr != 0L;
            this.blockStatesRegion = null;
            this.blockStatesPublishedAddr = 0L;
            this.blockStatesPublishedLen = 0;
            this.blockStatesPublished = false;
            if (wasPublished && backend != null && backend.isBound()) {
                try {
                    backend.setConfig(0L, CFG_SHADER_BLOCK_STATES_REGION, "");
                } catch (Throwable t) {
                    rethrowIfVmError(t);
                    diagRing.warn("SHADER_BLOCK_STATES_CLEAR_FAIL",
                        "Failed clearing " + CFG_SHADER_BLOCK_STATES_REGION + ": " + t);
                }
            }
            if (prev != null) {
                retireOffHeapRegion(prev, "SHADER_BLOCK_STATES_RETIRE_FAIL");
            }
        }
    }

    private static byte[] blake3Digest(byte[] data) {
        Blake3.Hasher h = new Blake3.Hasher();
        h.update(data, 0, data.length);
        return h.digest();
    }

    private static final int MTAG_V1_MAGIC = 0x4741544D;
    private static final int MTAG_V1_VERSION = 1;
    private static final int MTAG_V1_HEADER_BYTES = 48;
    private static final int MTAG_V1_DEF_BYTES = 16;

    /**
     * Encodes {@code recipes} into the compact 64-byte-header {@code MRC2} v2 format matching
     * {@code packages/game/datapack/recipes.blood} and {@link MrcpJeiIndex}.
     */
    public static byte[] encodeCompactMrcp2(int mcCode, List<ExportedRecipe> recipes) {
        List<ExportedRecipe> sorted = new ArrayList<ExportedRecipe>();
        if (recipes != null) {
            for (int i = 0; i < recipes.size(); i++) {
                ExportedRecipe r = recipes.get(i);
                if (r == null || r.recipeIdHash == 0L || r.outputItemHash == 0L || r.outputCount <= 0
                        || r.kind < 0 || r.kind > 9 || r.slotAtomHashes == null) {
                    continue;
                }
                if (r.kind == 0) {
                    if (r.width < 1 || r.width > 3 || r.height < 1 || r.height > 3
                            || r.patternCells == null || r.patternCells.length < r.width * r.height) {
                        continue;
                    }
                }
                if (r.slotAtomHashes.length > 255) {
                    continue;
                }
                sorted.add(r);
            }
        }
        Collections.sort(sorted, new Comparator<ExportedRecipe>() {
            @Override
            public int compare(ExportedRecipe a, ExportedRecipe b) {
                return Long.compareUnsigned(a.recipeIdHash, b.recipeIdHash);
            }
        });
        List<ExportedRecipe> deduped = new ArrayList<ExportedRecipe>(sorted.size());
        for (int i = 0; i < sorted.size(); i++) {
            ExportedRecipe r = sorted.get(i);
            if (!deduped.isEmpty() && deduped.get(deduped.size() - 1).recipeIdHash == r.recipeIdHash) {
                continue;
            }
            deduped.add(r);
        }

        int rn = deduped.size();
        int[] recInOff = new int[rn];
        int[] recInLen = new int[rn];
        int[] recOutOff = new int[rn];
        int[] recShapedIdx = new int[rn];

        List<long[]> flatSlots = new ArrayList<long[]>();
        List<Integer> flatSlotIndex = new ArrayList<Integer>();
        List<Long> flatAtoms = new ArrayList<Long>();
        List<int[]> flatShaped = new ArrayList<int[]>();

        Map<Long, List<Integer>> outCsr = new HashMap<Long, List<Integer>>();
        Map<Long, List<Integer>> inCsr = new HashMap<Long, List<Integer>>();

        for (int ri = 0; ri < rn; ri++) {
            ExportedRecipe r = deduped.get(ri);
            int inOff = flatSlots.size();
            int localCount = 0;
            int[] remap = new int[r.slotAtomHashes.length];
            for (int si = 0; si < r.slotAtomHashes.length; si++) {
                long[] atoms = r.slotAtomHashes[si];
                if (atoms == null || atoms.length == 0) {
                    remap[si] = MRCP2_NO_PATTERN;
                    continue;
                }
                int aOff = flatAtoms.size();
                int aLen = 0;
                for (int ai = 0; ai < atoms.length && aLen < 65535; ai++) {
                    long ah = atoms[ai];
                    if (ah == 0L) {
                        continue;
                    }
                    boolean dup = false;
                    for (int prev = 0; prev < aLen; prev++) {
                        if (flatAtoms.get(aOff + prev).longValue() == ah) {
                            dup = true;
                            break;
                        }
                    }
                    if (!dup) {
                        flatAtoms.add(Long.valueOf(ah));
                        addCsrEdge(inCsr, ah, ri);
                        aLen++;
                    }
                }
                if (aLen == 0) {
                    remap[si] = MRCP2_NO_PATTERN;
                    continue;
                }
                remap[si] = localCount++;
                flatSlots.add(new long[] { aOff, aLen });
                flatSlotIndex.add(Integer.valueOf(r.kind == 0 ? (localCount - 1) : si));
            }
            recInOff[ri] = inOff;
            recInLen[ri] = localCount;
            recOutOff[ri] = ri;
            addCsrEdge(outCsr, r.outputItemHash, ri);
            if (r.kind == 0) {
                int[] pat = new int[11];
                pat[0] = r.width;
                pat[1] = r.height;
                Arrays.fill(pat, 2, 11, MRCP2_NO_PATTERN);
                int cells = r.width * r.height;
                for (int c = 0; c < cells; c++) {
                    int orig = r.patternCells[c];
                    pat[2 + c] = (orig >= 0 && orig < remap.length) ? remap[orig] : MRCP2_NO_PATTERN;
                }
                recShapedIdx[ri] = flatShaped.size();
                flatShaped.add(pat);
            } else {
                recShapedIdx[ri] = MRCP2_NO_PATTERN;
            }
        }

        List<Long> okKeys = sortedUnsignedKeys(outCsr);
        int okn = okKeys.size();
        int oen = countCsrEdges(outCsr, okKeys);
        List<Long> ikKeys = sortedUnsignedKeys(inCsr);
        int ikn = ikKeys.size();
        int ien = countCsrEdges(inCsr, ikKeys);

        int sln = flatSlots.size();
        int an = flatAtoms.size();
        int on = rn;
        int shn = flatShaped.size();

        long payloadOffL = (long) MRCP2_COMPACT_HDR
            + (long) rn * MRCP2_COMPACT_REC_STRIDE
            + (long) sln * MRCP2_COMPACT_SLOT_STRIDE
            + (long) an * MRCP2_COMPACT_ATOM_STRIDE
            + (long) on * MRCP2_COMPACT_OUT_STRIDE
            + (long) shn * MRCP2_COMPACT_SHAPED_STRIDE
            + (long) okn * 8L
            + (long) (okn + 1) * 4L
            + (long) oen * 4L
            + (long) ikn * 8L
            + (long) (ikn + 1) * 4L
            + (long) ien * 4L;
        if (payloadOffL > 64L * 1024L * 1024L) {
            return new byte[0];
        }
        int total = (int) payloadOffL;
        byte[] out = new byte[total];
        int p = 0;
        Xxh64.putLe32(out, p, MRCP2_MAGIC); p += 4;
        Xxh64.putLe32(out, p, MRCP2_VERSION); p += 4;
        Xxh64.putLe32(out, p, rn); p += 4;
        Xxh64.putLe32(out, p, sln); p += 4;
        Xxh64.putLe32(out, p, an); p += 4;
        Xxh64.putLe32(out, p, on); p += 4;
        Xxh64.putLe32(out, p, shn); p += 4;
        Xxh64.putLe32(out, p, okn); p += 4;
        Xxh64.putLe32(out, p, oen); p += 4;
        Xxh64.putLe32(out, p, ikn); p += 4;
        Xxh64.putLe32(out, p, ien); p += 4;
        Xxh64.putLe32(out, p, 0); p += 4;
        Xxh64.putLe32(out, p, 0); p += 4;
        Xxh64.putLe32(out, p, mcCode); p += 4;
        Xxh64.putLe32(out, p, MRCP2_COMPACT_HDR); p += 4;
        Xxh64.putLe32(out, p, total); p += 4;

        for (int ri = 0; ri < rn; ri++) {
            ExportedRecipe r = deduped.get(ri);
            putLe64(out, p, r.recipeIdHash); p += 8;
            putLe64(out, p, r.typeHash); p += 8;
            Xxh64.putLe32(out, p, recInOff[ri]); p += 4;
            Xxh64.putLe32(out, p, recOutOff[ri]); p += 4;
            Xxh64.putLe32(out, p, recShapedIdx[ri]); p += 4;
            Xxh64.putLe32(out, p, Math.max(0, r.durationTicks)); p += 4;
            Xxh64.putLe32(out, p, 0); p += 4;
            Xxh64.putLe32(out, p, Float.floatToRawIntBits(r.experience)); p += 4;
            Xxh64.putLe32(out, p, 0); p += 4;
            Xxh64.putLe32(out, p, 0); p += 4;
            out[p++] = (byte) r.kind;
            out[p++] = (byte) recInLen[ri];
            out[p++] = (byte) 1;
            out[p++] = (byte) 0;
            Xxh64.putLe32(out, p, 0); p += 4;
        }
        for (int si = 0; si < sln; si++) {
            long[] sl = flatSlots.get(si);
            Xxh64.putLe32(out, p, (int) sl[0]); p += 4;
            putU16Le(out, p, (int) sl[1]); p += 2;
            out[p++] = (byte) (flatSlotIndex.get(si).intValue() & 0xFF);
            out[p++] = (byte) 0;
        }
        for (int ai = 0; ai < an; ai++) {
            putLe64(out, p, flatAtoms.get(ai).longValue()); p += 8;
            out[p++] = (byte) MRCP2_COMPACT_ATOM_ITEM;
            out[p++] = (byte) 0;
            putU16Le(out, p, 0); p += 2;
            Xxh64.putLe32(out, p, 1); p += 4;
        }
        for (int ri = 0; ri < rn; ri++) {
            ExportedRecipe r = deduped.get(ri);
            putLe64(out, p, r.outputItemHash); p += 8;
            Xxh64.putLe32(out, p, r.outputCount); p += 4;
            putU16Le(out, p, 0xFFFF); p += 2;
            out[p++] = (byte) MRCP2_COMPACT_ATOM_ITEM;
            out[p++] = (byte) 0;
        }
        for (int pi = 0; pi < shn; pi++) {
            int[] pat = flatShaped.get(pi);
            out[p++] = (byte) pat[0];
            out[p++] = (byte) pat[1];
            putU16Le(out, p, 0); p += 2;
            for (int c = 0; c < 9; c++) {
                Xxh64.putLe32(out, p, pat[2 + c]); p += 4;
            }
        }
        p = writeCsr(out, p, okKeys, outCsr);
        writeCsr(out, p, ikKeys, inCsr);
        return out;
    }

    private static void addCsrEdge(Map<Long, List<Integer>> csr, long key, int recIdx) {
        Long k = Long.valueOf(key);
        List<Integer> list = csr.get(k);
        if (list == null) {
            list = new ArrayList<Integer>(2);
            csr.put(k, list);
            list.add(Integer.valueOf(recIdx));
        } else if (list.get(list.size() - 1).intValue() != recIdx) {
            list.add(Integer.valueOf(recIdx));
        }
    }

    private static List<Long> sortedUnsignedKeys(Map<Long, List<Integer>> csr) {
        List<Long> keys = new ArrayList<Long>(csr.keySet());
        Collections.sort(keys, new Comparator<Long>() {
            @Override
            public int compare(Long a, Long b) {
                return Long.compareUnsigned(a.longValue(), b.longValue());
            }
        });
        return keys;
    }

    private static int countCsrEdges(Map<Long, List<Integer>> csr, List<Long> keys) {
        int total = 0;
        for (int i = 0; i < keys.size(); i++) {
            total += csr.get(keys.get(i)).size();
        }
        return total;
    }

    private static int writeCsr(byte[] out, int p, List<Long> keys, Map<Long, List<Integer>> csr) {
        for (int i = 0; i < keys.size(); i++) {
            putLe64(out, p, keys.get(i).longValue()); p += 8;
        }
        int off = 0;
        Xxh64.putLe32(out, p, 0); p += 4;
        for (int i = 0; i < keys.size(); i++) {
            off += csr.get(keys.get(i)).size();
            Xxh64.putLe32(out, p, off); p += 4;
        }
        for (int i = 0; i < keys.size(); i++) {
            List<Integer> edges = csr.get(keys.get(i));
            for (int j = 0; j < edges.size(); j++) {
                Xxh64.putLe32(out, p, edges.get(j).intValue()); p += 4;
            }
        }
        return p;
    }

    /**
     * Encodes item tags ({@code tagHash -> memberItemHashes}) into the {@code MTAG} v1 CSR format
     * matching {@code packages/game/datapack/tags.blood} ({@code TagRegistryKind.Item = 1}).
     */
    public static byte[] encodeMtagV1(Map<Long, long[]> itemTags) {
        return encodeMtagV1(null, itemTags, null, null, null);
    }

    /**
     * Encodes all 5 standard tag registry kinds ({@code Block=0}, {@code Item=1}, {@code Fluid=2},
     * {@code EntityType=3}, {@code Biome=4}) into the {@code MTAG} v1 CSR format matching
     * {@code packages/game/datapack/tags.blood}. Any kind map may be {@code null} or empty.
     */
    public static byte[] encodeMtagV1(
        Map<Long, long[]> blockTags,
        Map<Long, long[]> itemTags,
        Map<Long, long[]> fluidTags,
        Map<Long, long[]> entityTypeTags,
        Map<Long, long[]> biomeTags
    ) {
        List<Map<Long, long[]>> kinds = Arrays.asList(blockTags, itemTags, fluidTags, entityTypeTags, biomeTags);
        int[] kindOffs = new int[6];
        List<Long> allTagKeys = new ArrayList<Long>();
        List<Integer> allMemOffs = new ArrayList<Integer>();
        List<Integer> allMemLens = new ArrayList<Integer>();
        List<Long> allMembers = new ArrayList<Long>();
        Comparator<Long> unsignedCmp = Long::compareUnsigned;
        for (int k = 0; k < 5; k++) {
            kindOffs[k] = allTagKeys.size();
            Map<Long, long[]> map = kinds.get(k);
            if (map == null || map.isEmpty()) {
                continue;
            }
            List<Long> tagKeys = new ArrayList<Long>(map.size());
            for (Long key : map.keySet()) {
                if (key != null && key.longValue() != 0L) {
                    tagKeys.add(key);
                }
            }
            Collections.sort(tagKeys, unsignedCmp);
            for (int i = 0; i < tagKeys.size(); i++) {
                Long tk = tagKeys.get(i);
                allTagKeys.add(tk);
                allMemOffs.add(Integer.valueOf(allMembers.size()));
                long[] raw = map.get(tk);
                if (raw == null || raw.length == 0) {
                    allMemLens.add(Integer.valueOf(0));
                    continue;
                }
                Long[] boxed = new Long[raw.length];
                int n = 0;
                for (int j = 0; j < raw.length; j++) {
                    if (raw[j] != 0L) {
                        boxed[n++] = Long.valueOf(raw[j]);
                    }
                }
                Arrays.sort(boxed, 0, n, unsignedCmp);
                int kept = 0;
                for (int j = 0; j < n; j++) {
                    if (kept > 0 && allMembers.get(allMembers.size() - 1).longValue() == boxed[j].longValue()) {
                        continue;
                    }
                    allMembers.add(boxed[j]);
                    kept++;
                }
                allMemLens.add(Integer.valueOf(kept));
            }
        }
        int tagN = allTagKeys.size();
        kindOffs[5] = tagN;
        int memN = allMembers.size();
        byte[] out = new byte[MTAG_V1_HEADER_BYTES + tagN * MTAG_V1_DEF_BYTES + memN * 8];
        int p = 0;
        Xxh64.putLe32(out, p, MTAG_V1_MAGIC); p += 4;
        Xxh64.putLe32(out, p, MTAG_V1_VERSION); p += 4;
        Xxh64.putLe32(out, p, tagN); p += 4;
        Xxh64.putLe32(out, p, memN); p += 4;
        for (int k = 0; k < 6; k++) {
            Xxh64.putLe32(out, p, kindOffs[k]); p += 4;
        }
        Xxh64.putLe32(out, p, 0); p += 4;
        Xxh64.putLe32(out, p, 0); p += 4;
        for (int i = 0; i < tagN; i++) {
            putLe64(out, p, allTagKeys.get(i).longValue()); p += 8;
            Xxh64.putLe32(out, p, allMemOffs.get(i).intValue()); p += 4;
            Xxh64.putLe32(out, p, allMemLens.get(i).intValue()); p += 4;
        }
        for (int i = 0; i < memN; i++) {
            putLe64(out, p, allMembers.get(i).longValue()); p += 8;
        }
        return out;
    }

    /** Returns the canonical category hash for compact {@code MRC2} recipe kind {@code 0..6}. */
    public static long vanillaRecipeCategoryHash(int mrcpKind) {
        switch (mrcpKind) {
            case 0:
            case 1:
                return Xxh64.hash("minecraft:crafting");
            case 2:
                return Xxh64.hash("minecraft:smelting");
            case 3:
                return Xxh64.hash("minecraft:blasting");
            case 4:
                return Xxh64.hash("minecraft:smoking");
            case 5:
                return Xxh64.hash("minecraft:campfire_cooking");
            case 6:
                return Xxh64.hash("minecraft:stonecutting");
            case 7:
            case 8:
                return Xxh64.hash("minecraft:smithing");
            default:
                return 0L;
        }
    }

    /** Returns the lazily allocated 256 KiB {@code PacketArena}, or {@code null} after {@link #shutdown()}. */
    public OffHeapRegion packetArena() {
        return ensurePacketArena();
    }

    /** Returns the current native address of {@code PacketArena}, or {@code 0L} when not allocated. */
    public long packetArenaAddress() {
        OffHeapRegion arena = this.packetArena;
        return arena != null ? arena.address() : 0L;
    }

    private OffHeapRegion ensurePacketArena() {
        if (shutdownDone) {
            return null;
        }
        if (offHeapAddressesReady || offHeapRebindFailed) {
            OffHeapRegion existing = this.packetArena;
            if (existing != null) {
                return existing;
            }
            synchronized (packetArenaLock) {
                return ensurePacketArenaLocked();
            }
        }
        synchronized (ringRebindLock) {
            synchronized (packetArenaLock) {
                return ensurePacketArenaLocked();
            }
        }
    }

    private OffHeapRegion ensurePacketArenaLocked() {
        if (shutdownDone) {
            return null;
        }
        OffHeapRegion existing = this.packetArena;
        if (existing != null) {
            return existing;
        }
        OffHeapRegion created = backend.allocAligned(HostAbi.PACKET_ARENA_BYTES, HostAbi.ALIGNMENT);
        created.fillZero(HostAbi.PACKET_C2S_OFF, HostAbi.RING_DATA_OFF);
        created.fillZero(HostAbi.PACKET_S2C_OFF, HostAbi.RING_DATA_OFF);
        this.lastNotifiedS2cWriteOff = -1L;
        this.packetArena = created;
        OffHeapRegion frame = this.hostFrame;
        if (frame != null) {
            frame.storeLongRelease(HostAbi.HF_PACKET_ARENA_ADDR, created.address());
        }
        if (bridgeInstalled) {
            publishBridgeAddresses();
        }
        return created;
    }

    private boolean pushPacketArenaGuarded(
        long halfOff, long chanHash, int senderId, byte[] payload, int off, int len
    ) {
        if (!offHeapAddressesReady && !offHeapRebindFailed) {
            synchronized (ringRebindLock) {
                return pushPacketArenaLocked(halfOff, chanHash, senderId, payload, off, len);
            }
        }
        return pushPacketArenaLocked(halfOff, chanHash, senderId, payload, off, len);
    }

    private boolean pushPacketArenaLocked(
        long halfOff, long chanHash, int senderId, byte[] payload, int off, int len
    ) {
        synchronized (packetArenaLock) {
            OffHeapRegion cur = ensurePacketArenaLocked();
            if (cur == null) {
                return false;
            }
            return tryPushPacketArena(cur, halfOff, chanHash, senderId, payload, off, len);
        }
    }

    private byte[] popPacketArenaGuarded(long halfOff, long wantChanHash, long[] metaOut) {
        if (!offHeapAddressesReady && !offHeapRebindFailed) {
            synchronized (ringRebindLock) {
                return popPacketArenaLocked(halfOff, wantChanHash, metaOut);
            }
        }
        if (this.packetArena == null) {
            return null;
        }
        return popPacketArenaLocked(halfOff, wantChanHash, metaOut);
    }

    private byte[] popPacketArenaLocked(long halfOff, long wantChanHash, long[] metaOut) {
        synchronized (packetArenaLock) {
            OffHeapRegion cur = this.packetArena;
            if (cur == null) {
                return null;
            }
            return tryPopPacketArena(cur, halfOff, wantChanHash, metaOut);
        }
    }

    boolean enqueueNetS2cLocal(long playerEntityId, String channel, byte[] payload, int off, int len) {
        return enqueueNetS2cLocal(playerEntityId, channel, payload, off, len, false, false);
    }

    private boolean enqueueNetS2cLocal(
        long playerEntityId, String channel, byte[] payload, int off, int len,
        boolean localOnly, boolean sharedLocal
    ) {
        if (shutdownDone || dedicatedServer || channel == null || channel.isEmpty() || payload == null) {
            return false;
        }
        if (off < 0 || len < 0 || off > payload.length - len || (long) len > HostAbi.PACKET_MAX_PAYLOAD_BYTES) {
            diagRing.warn("NET_S2C_BAD_SLICE", "Rejected S2C slice channel='" + channel + "' len=" + len);
            return false;
        }
        long chanHash = Xxh64.hash(channel);
        boolean ok;
        if (!offHeapAddressesReady && !offHeapRebindFailed) {
            synchronized (ringRebindLock) {
                ok = pushLocalS2cLocked(chanHash, (int) playerEntityId, payload, off, len, localOnly, sharedLocal);
            }
        } else {
            ok = pushLocalS2cLocked(chanHash, (int) playerEntityId, payload, off, len, localOnly, sharedLocal);
        }
        if (ok) {
            return true;
        }
        diagRing.warn("NET_S2C_RING_FULL", "Dropped S2C packet channel='" + channel + "' len=" + len);
        return false;
    }

    private boolean pushLocalS2cLocked(
        long chanHash, int targetId, byte[] payload, int off, int len,
        boolean localOnly, boolean sharedLocal
    ) {
        synchronized (packetArenaLock) {
            OffHeapRegion cur = ensurePacketArenaLocked();
            if (cur == null) {
                return false;
            }
            long rBefore = cur.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_READ_OFF);
            long wBefore = cur.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_WRITE_OFF);
            boolean caughtUp = (s2cForwardedWriteOff == wBefore || rBefore == wBefore);
            if (!localOnly && sharedLocal && caughtUp
                && cur.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_LIMIT_OFF) == 0L) {
                setS2cForwarded(cur, wBefore);
            }
            if (!tryPushPacketArena(cur, HostAbi.PACKET_S2C_OFF, chanHash, targetId, payload, off, len)) {
                return false;
            }
            long wAfter = cur.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_WRITE_OFF);
            if (localOnly) {
                if ((wAfter & 7L) == 0L) {
                    s2cForwardedWriteOff = wAfter;
                }
                cur.storeLongRelease(HostAbi.PACKET_S2C_OFF + HostAbi.RING_LIMIT_OFF, 0L);
                this.pendingS2cNotify = true;
            } else if (sharedLocal) {
                // sendNetS2c already sent this packet on the wire. Release it to the local client
                // only when no unforwarded records precede it so queued mod packets are not skipped
                // and the next CMD_NET_SEND does not forward it a second time.
                if (caughtUp) {
                    setS2cForwarded(cur, wAfter);
                    this.pendingS2cNotify = true;
                }
            } else {
                this.pendingS2cNotify = true;
            }
            return true;
        }
    }

    /** Delivers a server-to-client custom payload over the installed {@link NetS2cSender} and S2C {@code PacketArena}. */
    public boolean sendNetS2c(long playerEntityId, String channel, byte[] payload) {
        if (payload == null) {
            return false;
        }
        return sendNetS2c(playerEntityId, channel, payload, 0, payload.length);
    }

    /** Delivers a server-to-client custom payload slice over the installed {@link NetS2cSender} and S2C {@code PacketArena}. */
    public boolean sendNetS2c(long playerEntityId, String channel, byte[] payload, int off, int len) {
        if (shutdownDone || channel == null || channel.isEmpty() || payload == null) {
            return false;
        }
        if (WorldIdentity.isReservedChannel(channel) || PackSyncCodec.isReservedChannel(channel)) {
            diagRing.warn("NET_RESERVED_CHANNEL", "Rejected mod S2C send on reserved channel='" + channel + "'");
            return false;
        }
        if (off < 0 || len < 0 || off > payload.length - len || (long) len > HostAbi.PACKET_MAX_PAYLOAD_BYTES) {
            diagRing.warn("NET_S2C_BAD_SLICE", "Rejected S2C slice channel='" + channel + "' len=" + len);
            return false;
        }
        boolean delivered = false;
        NetS2cSender sender = this.netS2cSender;
        boolean isAdapterDefault = (sender != null && sender == this.adapterDefaultNetS2cSender);
        boolean localOnly = (sender != null && sender.isLocalOnly());
        boolean sharedLocal = (sender != null && sender.sharesLocalPacketArena());
        if (sender != null && !localOnly) {
            try {
                delivered = sender.sendS2c(playerEntityId, channel, payload, off, len);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                diagRing.error("NET_S2C_SENDER_FAIL", "NetS2cSender threw for channel='" + channel + "': " + t);
            }
        } else if (sender == null && dedicatedServer) {
            diagRing.error(
                "NET_S2C_NO_SENDER",
                "Dropped S2C packet on dedicated server (no NetS2cSender) channel='" + channel
                    + "' player=" + playerEntityId + " len=" + len
            );
        }
        if (!dedicatedServer && (!isAdapterDefault || localOnly || sharedLocal)) {
            if (enqueueNetS2cLocal(playerEntityId, channel, payload, off, len, localOnly, sharedLocal)) {
                delivered = true;
            }
        }
        return delivered;
    }

    /**
     * Handles a server-domain {@code CMD_NET_SEND} doorbell, draining (or scanning when sharing
     * {@code PacketArena} with a local client) queued S2C records and routing them through the
     * installed {@link NetS2cSender}. Logs an error diagnostic and returns {@code false} when
     * malformed, oversized, unhandled, or rejected by the sender.
     */
    boolean handleServerNetSendCommand(int flags, byte[] buf, int payloadOff, int payloadLen) {
        if (shutdownDone) {
            return false;
        }
        if ((flags & ~NET_SEND_FLAG_TRACKING) != 0) {
            diagRing.error(
                "NET_S2C_BAD_FLAGS",
                "Rejected server CMD_NET_SEND with unknown flags=0x" + Integer.toHexString(flags)
            );
            return false;
        }
        boolean isTracking = (flags & NET_SEND_FLAG_TRACKING) != 0;
        int dim = 0;
        int cx = 0;
        int cz = 0;
        if (isTracking) {
            if (buf == null || payloadLen != NET_SEND_TRACKING_BYTES
                || payloadOff < 0 || payloadOff > buf.length - payloadLen) {
                diagRing.error(
                    "NET_S2C_BAD_TRACKING",
                    "Rejected tracking CMD_NET_SEND payloadLen=" + payloadLen
                        + " expected=" + NET_SEND_TRACKING_BYTES
                );
                return false;
            }
            dim = Xxh64.le32(buf, payloadOff);
            cx = Xxh64.le32(buf, payloadOff + 4);
            cz = Xxh64.le32(buf, payloadOff + 8);
        } else if (payloadLen != 0) {
            diagRing.error(
                "NET_S2C_BAD_PAYLOAD",
                "Rejected non-tracking server CMD_NET_SEND payloadLen=" + payloadLen + " expected=0"
            );
            return false;
        }

        NetS2cSender sender = this.netS2cSender;
        if (sender == null) {
            ServerCommandListener listener = this.serverCommandListener;
            if (listener != null && listener.onServerCommand(HostAbi.CMD_NET_SEND, flags, buf, payloadOff, payloadLen)) {
                return true;
            }
            diagRing.error(
                "NET_S2C_NO_SENDER",
                "Unhandled server CMD_NET_SEND (no NetS2cSender installed) flags=0x"
                    + Integer.toHexString(flags) + " dedicated=" + dedicatedServer
            );
            return false;
        }
        if (sender.isLocalOnly()) {
            syncLocalOnlyS2cCursor();
            notifyNetS2cPending();
            return true;
        }

        boolean sharedLocal = !dedicatedServer && sender.sharesLocalPacketArena();
        long[] meta = new long[3];
        boolean allOk = true;
        boolean sentTracking = false;
        int drained = 0;
        while (drained < MAX_NET_DRAIN_PER_CMD) {
            if (!peekOutboundS2cMeta(sharedLocal, meta)) {
                break;
            }
            int target = (int) meta[0];
            if (target == NET_TARGET_TRACKING && !isTracking) {
                // Leave the tracking record at the head for its paired CMD_NET_SEND(dim, cx, cz).
                break;
            }
            boolean skipLocal = false;
            if (sharedLocal && target == NET_TARGET_TRACKING) {
                try {
                    skipLocal = !sender.isLocalOwnerTracking(dim, cx, cz);
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) {
                        throw (VirtualMachineError) t;
                    }
                    diagRing.error(
                        "NET_S2C_SENDER_FAIL",
                        "NetS2cSender.isLocalOwnerTracking threw dim=" + dim
                            + " cx=" + cx + " cz=" + cz + ": " + t
                    );
                }
            }
            byte[] body = readOutboundS2c(sharedLocal, meta, skipLocal);
            if (body == null) {
                break;
            }
            drained++;
            target = (int) meta[0];
            long chanHash = meta[2];
            if (WorldIdentity.isReservedChannelHash(chanHash) || PackSyncCodec.isReservedChannelHash(chanHash)) {
                diagRing.warn("NET_RESERVED_CHANNEL", "Dropped mod S2C packet targeting reserved host channel");
                allOk = false;
                if (target == NET_TARGET_TRACKING) { sentTracking = true; break; }
                continue;
            }
            boolean pktTracking = (target == NET_TARGET_TRACKING);
            if (chanHash == BulkNetScheduler.CHANNEL_HASH) {
                diagRing.warn("NET_BULK_SPOOF", "Blocked outbound S2C Net.send_* targeting reserved marrow:bulk");
                allOk = false;
                if (pktTracking) {
                    sentTracking = true;
                    break;
                }
                continue;
            }
            String wireChannel = resolvePacketChannelName(chanHash);
            int wirePeer = (pktTracking || target == NET_TARGET_BROADCAST) ? 0 : target;
            byte[] wireBytes = CHANNEL_MARROW_RAW.equals(wireChannel)
                ? encodeMarrowRawFrame(chanHash, wirePeer, body)
                : body;
            if (wireBytes == null || wireBytes.length > MAX_S2C_PAYLOAD_BYTES) {
                diagRing.error(
                    "NET_S2C_TOO_LARGE",
                    "Dropped oversized S2C packet channel='" + wireChannel
                        + "' wireLen=" + (wireBytes != null ? wireBytes.length : -1)
                        + " max=" + MAX_S2C_PAYLOAD_BYTES
                );
                allOk = false;
                if (pktTracking) {
                    sentTracking = true;
                    break;
                }
                continue;
            }
            boolean ok = false;
            try {
                if (pktTracking) {
                    ok = sender.sendS2cTracking(dim, cx, cz, wireChannel, wireBytes, 0, wireBytes.length);
                } else {
                    long playerArg = (target == NET_TARGET_BROADCAST) ? 0L : Integer.toUnsignedLong(target);
                    ok = sender.sendS2c(playerArg, wireChannel, wireBytes, 0, wireBytes.length);
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                diagRing.error(
                    "NET_S2C_SENDER_FAIL",
                    "NetS2cSender threw for channel='" + wireChannel + "': " + t
                );
                allOk = false;
                if (pktTracking) {
                    sentTracking = true;
                    break;
                }
                continue;
            }
            if (!ok) {
                diagRing.error(
                    "NET_S2C_SEND_FAIL",
                    pktTracking
                        ? "Failed to send tracking S2C packet channel='" + wireChannel
                            + "' dim=" + dim + " cx=" + cx + " cz=" + cz + " len=" + wireBytes.length
                        : "Failed to send S2C packet channel='" + wireChannel
                            + "' target=" + Integer.toUnsignedLong(target) + " len=" + wireBytes.length
                );
                allOk = false;
            }
            if (pktTracking) {
                sentTracking = true;
                break;
            }
        }
        if (sharedLocal) {
            if (drained > 0) {
                notifyNetS2cPending();
            }
        } else if (isTracking && !sentTracking) {
            diagRing.error(
                "NET_S2C_TRACKING_MISSING",
                "Tracking CMD_NET_SEND had no queued NET_TARGET_TRACKING packet dim="
                    + dim + " cx=" + cx + " cz=" + cz
            );
            return false;
        }
        return allOk;
    }

    /**
     * Handles a client-domain {@code CMD_NET_SEND} doorbell, draining queued C2S records from
     * {@code PacketArena} and sending them through the installed {@link NetC2sSender}. Logs an
     * error diagnostic and returns {@code false} when malformed, oversized, unhandled, or rejected.
     */
    boolean handleClientNetSendCommand(int flags, byte[] buf, int payloadOff, int payloadLen) {
        if (shutdownDone) {
            return false;
        }
        if (flags != 0 || payloadLen != 0) {
            diagRing.error(
                "NET_C2S_BAD_CMD",
                "Rejected client CMD_NET_SEND flags=0x" + Integer.toHexString(flags)
                    + " payloadLen=" + payloadLen
            );
            return false;
        }
        NetC2sSender sender = this.netC2sSender;
        if (sender == null) {
            ClientCommandListener listener = this.clientCommandListener;
            if (listener != null && listener.onClientCommand(HostAbi.CMD_NET_SEND, flags, buf, payloadOff, payloadLen)) {
                return true;
            }
            diagRing.error(
                "NET_C2S_NO_SENDER",
                "Unhandled client CMD_NET_SEND (no NetC2sSender installed)"
            );
            return false;
        }
        if (sender.isLocalOnly()) {
            return true;
        }

        long[] meta = new long[3];
        boolean allOk = true;
        int drained = 0;
        while (drained < MAX_NET_DRAIN_PER_CMD) {
            byte[] body = popAnyPacketArena(false, meta);
            if (body == null) {
                break;
            }
            drained++;
            int senderId = (int) meta[0];
            long chanHash = meta[2];
            if (WorldIdentity.isReservedChannelHash(chanHash) || PackSyncCodec.isReservedChannelHash(chanHash)) {
                diagRing.warn("NET_RESERVED_CHANNEL", "Dropped mod C2S packet targeting reserved host channel");
                allOk = false;
                continue;
            }
            if (chanHash == BulkNetScheduler.CHANNEL_HASH) {
                diagRing.warn("NET_BULK_SPOOF", "Blocked outbound C2S Net.send_* targeting reserved marrow:bulk");
                allOk = false;
                continue;
            }
            String wireChannel = resolvePacketChannelName(chanHash);
            byte[] wireBytes = CHANNEL_MARROW_RAW.equals(wireChannel)
                ? encodeMarrowRawFrame(chanHash, senderId, body)
                : body;
            if (wireBytes == null || wireBytes.length > MAX_C2S_PAYLOAD_BYTES) {
                diagRing.error(
                    "NET_C2S_TOO_LARGE",
                    "Dropped oversized C2S packet channel='" + wireChannel
                        + "' wireLen=" + (wireBytes != null ? wireBytes.length : -1)
                        + " max=" + MAX_C2S_PAYLOAD_BYTES
                );
                allOk = false;
                continue;
            }
            boolean ok = false;
            try {
                ok = sender.sendC2s(wireChannel, wireBytes, 0, wireBytes.length);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                diagRing.error(
                    "NET_C2S_SENDER_FAIL",
                    "NetC2sSender threw for channel='" + wireChannel + "': " + t
                );
                allOk = false;
                continue;
            }
            if (!ok) {
                diagRing.error(
                    "NET_C2S_SEND_FAIL",
                    "Failed to send C2S packet channel='" + wireChannel + "' len=" + wireBytes.length
                );
                allOk = false;
            }
        }
        return allOk;
    }

    /**
     * Moves the scan cursor of a shared arena and lets the local client read up to it. The client may
     * shift packets it reads past, but only below this limit, so the cursor always sits on a record.
     * Ignores misaligned offsets so an odd corrupt cursor cannot be masked by {@code writeOff | 1L}.
     */
    private void setS2cForwarded(OffHeapRegion arena, long writeOff) {
        if ((writeOff & 7L) != 0L) {
            return;
        }
        s2cForwardedWriteOff = writeOff;
        arena.storeLongRelease(HostAbi.PACKET_S2C_OFF + HostAbi.RING_LIMIT_OFF, writeOff | 1L);
    }

    /** Lets the local client read every packet: nothing else forwards from its ring. */
    private void clearS2cReadLimit() {
        synchronized (packetArenaLock) {
            OffHeapRegion cur = this.packetArena;
            if (cur != null) {
                cur.storeLongRelease(HostAbi.PACKET_S2C_OFF + HostAbi.RING_LIMIT_OFF, 0L);
            }
        }
    }

    /** Clears the S2C read limit and keeps {@link #s2cForwardedWriteOff} aligned with {@code w} while local-only. */
    private void syncLocalOnlyS2cCursor() {
        synchronized (packetArenaLock) {
            OffHeapRegion cur = this.packetArena;
            if (cur == null) {
                return;
            }
            long w = cur.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_WRITE_OFF);
            if ((w & 7L) == 0L) {
                s2cForwardedWriteOff = w;
            }
            if (cur.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_LIMIT_OFF) != 0L) {
                cur.storeLongRelease(HostAbi.PACKET_S2C_OFF + HostAbi.RING_LIMIT_OFF, 0L);
            }
        }
    }

    /**
     * Keeps the shared S2C read limit aligned with the installed {@link NetS2cSender} before server
     * hooks push new packets. While local-only, tracks {@code RING_WRITE_OFF} and leaves the limit
     * clear so pre-LAN packets are not re-forwarded. Once {@link NetS2cSender#isLocalOnly()} flips
     * to {@code false} (open to LAN), arms {@link HostAbi#RING_LIMIT_OFF} at the current
     * {@code RING_WRITE_OFF | 1L} before any hook writes guest-bound packets.
     */
    void syncS2cReadLimitForServer() {
        if (dedicatedServer || shutdownDone) {
            return;
        }
        NetS2cSender sender = this.netS2cSender;
        if (sender == null || !sender.sharesLocalPacketArena()) {
            return;
        }
        if (sender.isLocalOnly()) {
            syncLocalOnlyS2cCursor();
            return;
        }
        synchronized (packetArenaLock) {
            OffHeapRegion cur = this.packetArena;
            if (cur == null) {
                return;
            }
            if (cur.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_LIMIT_OFF) == 0L) {
                long w = cur.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_WRITE_OFF);
                setS2cForwarded(cur, w);
            }
        }
    }

    private boolean peekOutboundS2cMeta(boolean sharedLocal, long[] metaOut) {
        if (!sharedLocal) {
            return peekPacketArenaMeta(true, metaOut);
        }
        synchronized (packetArenaLock) {
            OffHeapRegion cur = this.packetArena;
            if (cur == null) {
                return false;
            }
            long r = cur.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_READ_OFF);
            long w = cur.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_WRITE_OFF);
            if ((r & 7L) != 0L || (w & 7L) != 0L || Long.compareUnsigned(w, r) < 0) {
                return false;
            }
            if (w == r) {
                setS2cForwarded(cur, w);
                return false;
            }
            if (Long.compareUnsigned(s2cForwardedWriteOff, r) < 0
                || Long.compareUnsigned(s2cForwardedWriteOff, w) > 0
                || (s2cForwardedWriteOff & 7L) != 0L) {
                setS2cForwarded(cur, r);
            } else if (cur.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_LIMIT_OFF) == 0L) {
                setS2cForwarded(cur, s2cForwardedWriteOff);
            }
            return peekPacketArenaMetaAt(cur, HostAbi.PACKET_S2C_OFF, s2cForwardedWriteOff, w, metaOut);
        }
    }

    private byte[] readOutboundS2c(boolean sharedLocal, long[] metaOut, boolean skipLocal) {
        if (!sharedLocal) {
            return popAnyPacketArena(true, metaOut);
        }
        synchronized (packetArenaLock) {
            OffHeapRegion cur = this.packetArena;
            if (cur == null) {
                return null;
            }
            long r = cur.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_READ_OFF);
            long w = cur.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_WRITE_OFF);
            if ((r & 7L) != 0L || (w & 7L) != 0L || Long.compareUnsigned(w, r) < 0) {
                return null;
            }
            if (w == r) {
                setS2cForwarded(cur, w);
                return null;
            }
            if (Long.compareUnsigned(s2cForwardedWriteOff, r) < 0
                || Long.compareUnsigned(s2cForwardedWriteOff, w) > 0
                || (s2cForwardedWriteOff & 7L) != 0L) {
                setS2cForwarded(cur, r);
            } else if (cur.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_LIMIT_OFF) == 0L) {
                setS2cForwarded(cur, s2cForwardedWriteOff);
            }
            long pos = s2cForwardedWriteOff;
            if (!peekPacketArenaMetaAt(cur, HostAbi.PACKET_S2C_OFF, pos, w, metaOut)) {
                return null;
            }
            long dataBytes = HostAbi.PACKET_RING_DATA_BYTES;
            long dataBase = HostAbi.PACKET_S2C_OFF + HostAbi.RING_DATA_OFF;
            int plen = (int) metaOut[1];
            byte[] out = new byte[plen];
            if (plen > 0) {
                long payloadPos = Long.remainderUnsigned(pos + HostAbi.PACKET_HEADER_BYTES, dataBytes);
                ringReadBytes(cur, dataBase, dataBytes, payloadPos, out, 0, plen);
            }
            if (skipLocal && (int) metaOut[0] == NET_TARGET_TRACKING) {
                // Mark the record before the release store on RING_LIMIT_OFF exposes it to the client.
                long rPos = Long.remainderUnsigned(pos, dataBytes);
                long secondOff = (rPos + 8L == dataBytes) ? 0L : (rPos + 8L);
                cur.putInt(dataBase + secondOff, NET_TARGET_SKIP_LOCAL);
            }
            long step = HostAbi.PACKET_HEADER_BYTES + ((Integer.toUnsignedLong(plen) + 7L) & ~7L);
            setS2cForwarded(cur, pos + step);
            return out;
        }
    }

    /** Registers a validated {@code namespace:path} custom network channel for codec synthesis. */
    public boolean registerNetChannel(String channelId) {
        if (shutdownDone || !McntDefs.isValidChannelId(channelId)
                || WorldIdentity.isReservedChannel(channelId)
                || PackSyncCodec.isReservedChannel(channelId)
                || BulkNetScheduler.CHANNEL.equals(channelId)) {
            return false;
        }
        if (McntDefs.DEFAULT_CHANNELS.contains(channelId)
                || registeredNetChannels.contains(channelId)) {
            return true;
        }
        synchronized (registeredNetChannels) {
            if (shutdownDone) {
                return false;
            }
            if (registeredNetChannels.contains(channelId)) {
                return true;
            }
            if (registeredNetChannels.size() + McntDefs.DEFAULT_CHANNELS.size()
                    >= McntDefs.MAX_CHANNELS) {
                return false;
            }
            registeredNetChannels.add(channelId);
            return true;
        }
    }

    /** Returns {@code true} when {@code channelId} is a built-in or registered custom channel. */
    public boolean isNetChannelAllowed(String channelId) {
        if (channelId == null || !McntDefs.isValidChannelId(channelId)
                || WorldIdentity.isReservedChannel(channelId)
                || PackSyncCodec.isReservedChannel(channelId)
                || BulkNetScheduler.CHANNEL.equals(channelId)) {
            return false;
        }
        return McntDefs.DEFAULT_CHANNELS.contains(channelId)
            || registeredNetChannels.contains(channelId);
    }

    /** Returns a snapshot of dynamically registered custom network channels. */
    List<String> snapshotRegisteredNetChannels() {
        if (registeredNetChannels.isEmpty()) {
            return Collections.emptyList();
        }
        return new ArrayList<String>(registeredNetChannels);
    }

    /**
     * Validates an inbound remote custom payload (either a 16-byte framed {@code marrow:raw}
     * envelope or a direct registered channel body) and enqueues it into the matching
     * {@code PacketArena} half-ring. On C2S packets, {@code authSenderEntityId} overrides any
     * wire-supplied peer identifier so clients cannot spoof sender identity.
     */
    public boolean decodeAndEnqueueRemotePayload(
        boolean serverToClient, long authSenderEntityId, String channel, byte[] wireData
    ) {
        if (shutdownDone || channel == null || channel.isEmpty() || wireData == null) {
            return false;
        }
        if ((serverToClient && dedicatedServer)
                || BulkNetScheduler.CHANNEL.equals(channel)
                || PackSyncCodec.isReservedChannel(channel)) {
            return false;
        }
        final long chanHash;
        final int peerOrTarget;
        final int bodyOff;
        final int bodyLen;
        if (CHANNEL_MARROW_RAW.equals(channel)) {
            int hdr = (int) HostAbi.PACKET_HEADER_BYTES;
            if (wireData.length < hdr) {
                diagRing.warn("NET_RAW_FRAME_SHORT", "Rejected truncated marrow:raw frame len=" + wireData.length);
                return false;
            }
            chanHash = Xxh64.le64(wireData, 0);
            if (WorldIdentity.isReservedChannelHash(chanHash) || PackSyncCodec.isReservedChannelHash(chanHash)) {
                diagRing.warn("NET_RESERVED_CHANNEL", "Rejected inbound marrow:raw frame for reserved host channel");
                return false;
            }
            if (chanHash == BulkNetScheduler.CHANNEL_HASH) {
                diagRing.warn("NET_BULK_SPOOF", "Rejected reserved marrow:bulk channel hash in marrow:raw");
                return false;
            }
            int wirePeer = Xxh64.le32(wireData, 8);
            bodyLen = Xxh64.le32(wireData, 12);
            if (bodyLen < 0 || bodyLen != wireData.length - hdr
                    || (long) bodyLen > HostAbi.PACKET_MAX_PAYLOAD_BYTES) {
                diagRing.warn(
                    "NET_RAW_FRAME_BAD_LEN",
                    "Rejected marrow:raw frame bodyLen=" + bodyLen + " wireLen=" + wireData.length);
                return false;
            }
            peerOrTarget = serverToClient ? wirePeer : (int) authSenderEntityId;
            bodyOff = hdr;
        } else {
            if (!isNetChannelAllowed(channel)) {
                return false;
            }
            if ((long) wireData.length > HostAbi.PACKET_MAX_PAYLOAD_BYTES) {
                diagRing.warn(
                    "NET_REMOTE_BAD_LEN",
                    "Rejected remote payload channel='" + channel + "' len=" + wireData.length);
                return false;
            }
            chanHash = Xxh64.hash(channel);
            peerOrTarget = serverToClient ? 0 : (int) authSenderEntityId;
            bodyOff = 0;
            bodyLen = wireData.length;
        }
        long halfOff = serverToClient ? HostAbi.PACKET_S2C_OFF : HostAbi.PACKET_C2S_OFF;
        if (!offHeapAddressesReady && !offHeapRebindFailed) {
            synchronized (ringRebindLock) {
                return pushRemotePacketLocked(serverToClient, halfOff, chanHash, peerOrTarget, wireData, bodyOff, bodyLen);
            }
        }
        return pushRemotePacketLocked(serverToClient, halfOff, chanHash, peerOrTarget, wireData, bodyOff, bodyLen);
    }

    private boolean pushRemotePacketLocked(
        boolean serverToClient, long halfOff, long chanHash, int peerOrTarget,
        byte[] wireData, int bodyOff, int bodyLen
    ) {
        synchronized (packetArenaLock) {
            if (shutdownDone) {
                return false;
            }
            OffHeapRegion cur = ensurePacketArenaLocked();
            if (cur == null) {
                return false;
            }
            if (serverToClient) {
                clearS2cReadLimit();
            }
            boolean ok = tryPushPacketArena(cur, halfOff, chanHash, peerOrTarget, wireData, bodyOff, bodyLen);
            if (ok && serverToClient) {
                this.pendingS2cNotify = true;
            }
            return ok;
        }
    }

    /** Enqueues a client-to-server custom payload slice into the C2S {@code PacketArena} half-ring. */
    public boolean pushNetC2s(long senderPlayerId, String channel, byte[] payload, int off, int len) {
        if (shutdownDone || channel == null || channel.isEmpty() || payload == null) {
            return false;
        }
        if (off < 0 || len < 0 || off > payload.length - len || (long) len > HostAbi.PACKET_MAX_PAYLOAD_BYTES) {
            return false;
        }
        long chanHash = Xxh64.hash(channel);
        return pushPacketArenaGuarded(HostAbi.PACKET_C2S_OFF, chanHash, (int) senderPlayerId, payload, off, len);
    }

    /** Enqueues an incoming server-to-client custom payload into the shared S2C packet ring. */
    public boolean pushNetS2c(String channel, byte[] payload, int off, int len) {
        if (shutdownDone || channel == null || channel.isEmpty() || payload == null) {
            return false;
        }
        if (off < 0 || len < 0 || off > payload.length - len || (long) len > HostAbi.PACKET_MAX_PAYLOAD_BYTES) {
            return false;
        }
        long chanHash = Xxh64.hash(channel);
        clearS2cReadLimit();
        if (pushPacketArenaGuarded(HostAbi.PACKET_S2C_OFF, chanHash, 0, payload, off, len)) {
            this.pendingS2cNotify = true;
            return true;
        }
        return false;
    }

    /** Pops the head local or S2C {@code PacketArena} record when its channel matches {@code channel}, or returns {@code null}. */
    public byte[] popNetS2c(String channel) {
        if (channel == null || channel.isEmpty()) {
            return null;
        }
        long wantHash = Xxh64.hash(channel);
        synchronized (packetArenaLock) {
            LocalS2cPacket head = localS2cQueue.peekFirst();
            if (head != null && head.chanHash == wantHash) {
                localS2cQueue.removeFirst();
                return head.body;
            }
        }
        return popPacketArenaGuarded(HostAbi.PACKET_S2C_OFF, wantHash, null);
    }

    /**
     * Enqueues a local-client copy of a fanned-out S2C broadcast into a separate inbound queue so
     * outbound {@code PacketArena} drains never revisit or resend it to remote guests.
     */
    boolean enqueueNetS2cLocalRaw(long chanHash, int targetOrPlayerId, byte[] body) {
        if (shutdownDone || dedicatedServer || body == null) {
            return false;
        }
        if ((long) body.length > HostAbi.PACKET_MAX_PAYLOAD_BYTES) {
            return false;
        }
        byte[] copy = Arrays.copyOf(body, body.length);
        synchronized (packetArenaLock) {
            if (shutdownDone) {
                return false;
            }
            if (localS2cQueue.size() >= MAX_LOCAL_S2C_QUEUE) {
                diagRing.warn("NET_S2C_LOCAL_QUEUE_FULL", "Dropped local S2C packet len=" + copy.length);
                return false;
            }
            localS2cQueue.addLast(new LocalS2cPacket(chanHash, targetOrPlayerId, copy));
            this.pendingS2cNotify = true;
            return true;
        }
    }

    boolean peekPacketArenaMeta(boolean serverToClient, long[] metaOut) {
        if (shutdownDone || metaOut == null || metaOut.length < 3) {
            return false;
        }
        long halfOff = serverToClient ? HostAbi.PACKET_S2C_OFF : HostAbi.PACKET_C2S_OFF;
        if (!offHeapAddressesReady && !offHeapRebindFailed) {
            synchronized (ringRebindLock) {
                return peekPacketArenaMetaLocked(halfOff, metaOut);
            }
        }
        return peekPacketArenaMetaLocked(halfOff, metaOut);
    }

    private boolean peekPacketArenaMetaLocked(long halfOff, long[] metaOut) {
        synchronized (packetArenaLock) {
            OffHeapRegion cur = this.packetArena;
            return cur != null && peekPacketArenaMeta(cur, halfOff, metaOut);
        }
    }

    byte[] popAnyPacketArena(boolean serverToClient, long[] metaOut) {
        if (shutdownDone) {
            return null;
        }
        long halfOff = serverToClient ? HostAbi.PACKET_S2C_OFF : HostAbi.PACKET_C2S_OFF;
        if (!offHeapAddressesReady && !offHeapRebindFailed) {
            synchronized (ringRebindLock) {
                return popAnyPacketArenaLocked(halfOff, metaOut);
            }
        }
        return popAnyPacketArenaLocked(halfOff, metaOut);
    }

    private byte[] popAnyPacketArenaLocked(long halfOff, long[] metaOut) {
        synchronized (packetArenaLock) {
            OffHeapRegion cur = this.packetArena;
            if (cur == null) {
                return null;
            }
            long[] head = new long[3];
            if (!peekPacketArenaMeta(cur, halfOff, head)) {
                return null;
            }
            long headChan = head[2];
            byte[] payload = tryPopPacketArena(cur, halfOff, headChan, metaOut);
            if (payload != null && metaOut != null && metaOut.length >= 3) {
                metaOut[0] = Integer.toUnsignedLong((int) metaOut[0]);
                metaOut[2] = headChan;
            }
            return payload;
        }
    }

    static final long CHANNEL_HASH_CONTAINER_TRANSFER = Xxh64.hash(ContainerTransfer.CHANNEL);

    static String resolvePacketChannelName(long chanHash) {
        if (chanHash == CHANNEL_HASH_CONTAINER_TRANSFER) {
            return ContainerTransfer.CHANNEL;
        }
        return CHANNEL_MARROW_RAW;
    }

    static byte[] encodeMarrowRawFrame(long chanHash, int peerOrTarget, byte[] body) {
        int len = body != null ? body.length : 0;
        if ((long) len > HostAbi.PACKET_MAX_PAYLOAD_BYTES) {
            return null;
        }
        byte[] frame = new byte[(int) HostAbi.PACKET_HEADER_BYTES + len];
        putLe64(frame, 0, chanHash);
        Xxh64.putLe32(frame, 8, peerOrTarget);
        Xxh64.putLe32(frame, 12, len);
        if (len > 0) {
            System.arraycopy(body, 0, frame, (int) HostAbi.PACKET_HEADER_BYTES, len);
        }
        return frame;
    }

    /** Returns {@code true} when unread C2S payloads are queued in {@code PacketArena}. */
    public boolean hasPendingNetC2s() {
        if (shutdownDone) {
            return false;
        }
        OffHeapRegion arena = this.packetArena;
        if (arena == null) {
            return false;
        }
        long r = arena.loadLongAcquire(HostAbi.PACKET_C2S_OFF + HostAbi.RING_READ_OFF);
        long w = arena.loadLongAcquire(HostAbi.PACKET_C2S_OFF + HostAbi.RING_WRITE_OFF);
        return r != w;
    }

    /**
     * Dispatches {@link HostAbi#HOOK_NET_C2S} and drains {@code serverCmd} when pending C2S
     * packets are queued and the runtime is active (server thread only). Re-entrant calls are
     * ignored so nested dispatches cannot occur.
     *
     * @return {@code true} when {@link HostAbi#HOOK_NET_C2S} was dispatched
     */
    public boolean drainPendingNetC2s() {
        if (shutdownDone || !initialized || drainingNetC2s) {
            return false;
        }
        if ((activeHooksMask & HostAbi.HOOK_NET_C2S) == 0L || !hasPendingNetC2s()) {
            return false;
        }
        drainingNetC2s = true;
        try {
            dispatchIfActive(HostAbi.HOOK_NET_C2S);
            if (!shutdownDone) {
                drainServerCommands();
            }
            return true;
        } finally {
            drainingNetC2s = false;
        }
    }

    /**
     * Coalesces and schedules a server-thread {@link #drainPendingNetC2s()} task on
     * {@code serverExecutor} when C2S packets are pending and no drain is already scheduled.
     *
     * <p>The scheduled task clears the coalescing flag before draining so concurrent producers
     * are never stranded, runs at most {@value #MAX_C2S_DRAIN_PASSES} passes while the ring makes
     * progress, and re-schedules if packets remain after the bound so a flood cannot starve the
     * server thread. {@link #onServerTick(Object)} remains the safety net.
     *
     * @return {@code true} when a new drain task was submitted to {@code serverExecutor}
     */
    public boolean scheduleNetC2sDrain(Executor serverExecutor, BooleanSupplier canRun) {
        if (serverExecutor == null || shutdownDone || !initialized) {
            return false;
        }
        if ((activeHooksMask & HostAbi.HOOK_NET_C2S) == 0L || !hasPendingNetC2s()) {
            return false;
        }
        final long epoch = c2sDrainEpoch.get();
        if (!c2sDrainScheduled.compareAndSet(false, true)) {
            return false;
        }
        if (shutdownDone || !initialized || c2sDrainEpoch.get() != epoch) {
            c2sDrainScheduled.set(false);
            return false;
        }
        try {
            serverExecutor.execute(() -> runScheduledNetC2sDrain(epoch, serverExecutor, canRun));
            return true;
        } catch (Throwable t) {
            if (c2sDrainEpoch.get() == epoch) {
                c2sDrainScheduled.set(false);
            }
            rethrowIfVmError(t);
            return false;
        }
    }

    /** Invalidates any queued C2S drain task and clears the coalescing flag. */
    public void resetNetC2sDrainSchedule() {
        c2sDrainEpoch.incrementAndGet();
        c2sDrainScheduled.set(false);
    }

    private void runScheduledNetC2sDrain(long epoch, Executor serverExecutor, BooleanSupplier canRun) {
        if (c2sDrainEpoch.get() != epoch) {
            return;
        }
        c2sDrainScheduled.set(false);
        if (shutdownDone || !initialized || drainingNetC2s) {
            return;
        }
        if (canRun != null && !canRun.getAsBoolean()) {
            return;
        }
        boolean madeProgress = false;
        for (int pass = 0; pass < MAX_C2S_DRAIN_PASSES; pass++) {
            if (shutdownDone || !initialized || c2sDrainEpoch.get() != epoch) {
                return;
            }
            if (canRun != null && !canRun.getAsBoolean()) {
                return;
            }
            OffHeapRegion arena = this.packetArena;
            if (arena == null) {
                return;
            }
            long rBefore = arena.loadLongAcquire(HostAbi.PACKET_C2S_OFF + HostAbi.RING_READ_OFF);
            long wBefore = arena.loadLongAcquire(HostAbi.PACKET_C2S_OFF + HostAbi.RING_WRITE_OFF);
            if (rBefore == wBefore) {
                return;
            }
            if (!drainPendingNetC2s()) {
                return;
            }
            OffHeapRegion afterArena = this.packetArena;
            if (afterArena == null || afterArena != arena) {
                return;
            }
            long rAfter = afterArena.loadLongAcquire(HostAbi.PACKET_C2S_OFF + HostAbi.RING_READ_OFF);
            long wAfter = afterArena.loadLongAcquire(HostAbi.PACKET_C2S_OFF + HostAbi.RING_WRITE_OFF);
            if (rAfter == wAfter) {
                return;
            }
            madeProgress = (rAfter != rBefore) || (wAfter != wBefore);
            if (!madeProgress) {
                // Hook left the ring untouched and no new packet arrived; avoid spinning.
                return;
            }
        }
        if (madeProgress && !shutdownDone && initialized && c2sDrainEpoch.get() == epoch
            && (canRun == null || canRun.getAsBoolean()) && hasPendingNetC2s()) {
            scheduleNetC2sDrain(serverExecutor, canRun);
        }
    }

    void notifyNetS2cPending() {
        this.pendingS2cNotify = true;
    }

    boolean pollPendingNetS2cNotify() {
        if (shutdownDone) {
            return false;
        }
        boolean notify = this.pendingS2cNotify;
        if (notify) {
            this.pendingS2cNotify = false;
        }
        if (!dedicatedServer) {
            OffHeapRegion arena = this.packetArena;
            if (arena != null) {
                long r = arena.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_READ_OFF);
                long w = readableS2cEnd(arena);
                if (Long.compareUnsigned(w, r) <= 0) {
                    this.lastNotifiedS2cWriteOff = -1L;
                } else if (notify) {
                    this.lastNotifiedS2cWriteOff = w;
                } else if (w != this.lastNotifiedS2cWriteOff) {
                    this.lastNotifiedS2cWriteOff = w;
                    notify = true;
                }
            }
        }
        return notify;
    }

    private static long readableS2cEnd(OffHeapRegion arena) {
        long limit = arena.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_LIMIT_OFF);
        long w = arena.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_WRITE_OFF);
        if (limit == 0L) {
            limit = arena.loadLongAcquire(HostAbi.PACKET_S2C_OFF + HostAbi.RING_LIMIT_OFF);
        }
        if (limit == 0L) {
            return w;
        }
        long cap = limit - 1L;
        return Long.compareUnsigned(cap, w) > 0 ? w : cap;
    }

    private boolean peekJeiC2sHeadLocked(long[] metaOut) {
        synchronized (packetArenaLock) {
            OffHeapRegion cur = this.packetArena;
            return cur != null && peekPacketArenaMeta(cur, HostAbi.PACKET_C2S_OFF, metaOut);
        }
    }

    private static void ringWriteBytes(
        OffHeapRegion arena, long dataBase, long dataBytes, long pos, byte[] src, int srcOff, int len
    ) {
        if (len <= 0) {
            return;
        }
        int first = (int) Math.min((long) len, dataBytes - pos);
        arena.putBytes(dataBase + pos, src, srcOff, first);
        int rem = len - first;
        if (rem > 0) {
            arena.putBytes(dataBase, src, srcOff + first, rem);
        }
    }

    private static void ringReadBytes(
        OffHeapRegion arena, long dataBase, long dataBytes, long pos, byte[] dst, int dstOff, int len
    ) {
        if (len <= 0) {
            return;
        }
        int first = (int) Math.min((long) len, dataBytes - pos);
        arena.getBytes(dataBase + pos, dst, dstOff, first);
        int rem = len - first;
        if (rem > 0) {
            arena.getBytes(dataBase, dst, dstOff + first, rem);
        }
    }

    private static void ringZeroBytes(OffHeapRegion arena, long dataBase, long dataBytes, long pos, long len) {
        if (len <= 0L) {
            return;
        }
        long first = Math.min(len, dataBytes - pos);
        arena.fillZero(dataBase + pos, first);
        long rem = len - first;
        if (rem > 0L) {
            arena.fillZero(dataBase, rem);
        }
    }

    private static boolean tryPushPacketArena(
        OffHeapRegion arena, long halfOff, long chanHash, int senderId, byte[] payload, int off, int len
    ) {
        if (len < 0 || (long) len > HostAbi.PACKET_MAX_PAYLOAD_BYTES) {
            return false;
        }
        long dataBytes = HostAbi.PACKET_RING_DATA_BYTES;
        long w = arena.loadLongAcquire(halfOff + HostAbi.RING_WRITE_OFF);
        long r = arena.loadLongAcquire(halfOff + HostAbi.RING_READ_OFF);
        if ((w & 7L) != 0L || (r & 7L) != 0L || Long.compareUnsigned(w, r) < 0) {
            return false;
        }
        long used = w - r;
        if (Long.compareUnsigned(used, dataBytes) > 0) {
            return false;
        }
        long padded = (((long) len) + 7L) & ~7L;
        long step = HostAbi.PACKET_HEADER_BYTES + padded;
        if (dataBytes - used < step || Long.compareUnsigned(step, -1L - w) > 0) {
            return false;
        }
        long dataBase = halfOff + HostAbi.RING_DATA_OFF;
        long wPos = Long.remainderUnsigned(w, dataBytes);
        // wPos and dataBytes are 8-byte aligned, so a 16-byte header wraps only at dataBytes - 8.
        long secondOff = (wPos + 8L == dataBytes) ? 0L : (wPos + 8L);
        arena.putLong(dataBase + wPos, chanHash);
        arena.putInt(dataBase + secondOff, senderId);
        arena.putInt(dataBase + secondOff + 4L, len);
        long payloadPos = (secondOff + 8L == dataBytes) ? 0L : (secondOff + 8L);
        if (len > 0) {
            ringWriteBytes(arena, dataBase, dataBytes, payloadPos, payload, off, len);
        }
        long pad = padded - (long) len;
        if (pad > 0L) {
            long padPos = (payloadPos + (long) len) % dataBytes;
            ringZeroBytes(arena, dataBase, dataBytes, padPos, pad);
        }
        arena.storeLongRelease(halfOff + HostAbi.RING_WRITE_OFF, w + step);
        return true;
    }

    private static boolean peekPacketArenaMeta(OffHeapRegion arena, long halfOff, long[] metaOut) {
        long r = arena.loadLongAcquire(halfOff + HostAbi.RING_READ_OFF);
        long w = arena.loadLongAcquire(halfOff + HostAbi.RING_WRITE_OFF);
        return peekPacketArenaMetaAt(arena, halfOff, r, w, metaOut);
    }

    private static boolean peekPacketArenaMetaAt(
        OffHeapRegion arena, long halfOff, long r, long w, long[] metaOut
    ) {
        long dataBytes = HostAbi.PACKET_RING_DATA_BYTES;
        if ((r & 7L) != 0L || (w & 7L) != 0L || Long.compareUnsigned(w, r) <= 0) {
            return false;
        }
        long avail = w - r;
        if (Long.compareUnsigned(avail, dataBytes) > 0 || avail < HostAbi.PACKET_HEADER_BYTES) {
            return false;
        }
        long dataBase = halfOff + HostAbi.RING_DATA_OFF;
        long rPos = Long.remainderUnsigned(r, dataBytes);
        long secondOff = (rPos + 8L == dataBytes) ? 0L : (rPos + 8L);
        long ch = arena.getLong(dataBase + rPos);
        int sender = arena.getInt(dataBase + secondOff);
        int plen = arena.getInt(dataBase + secondOff + 4L);
        long plenU = Integer.toUnsignedLong(plen);
        if (plenU > HostAbi.PACKET_MAX_PAYLOAD_BYTES) {
            return false;
        }
        long step = HostAbi.PACKET_HEADER_BYTES + ((plenU + 7L) & ~7L);
        if (step > avail) {
            return false;
        }
        if (metaOut != null && metaOut.length >= 3) {
            metaOut[0] = Integer.toUnsignedLong(sender);
            metaOut[1] = plenU;
            metaOut[2] = ch;
        }
        return true;
    }

    private static long peekPacketArenaChannel(OffHeapRegion arena, long halfOff) {
        long[] meta = new long[3];
        return peekPacketArenaMeta(arena, halfOff, meta) ? meta[2] : 0L;
    }

    private static byte[] tryPopPacketArena(OffHeapRegion arena, long halfOff, long wantChanHash, long[] metaOut) {
        long dataBytes = HostAbi.PACKET_RING_DATA_BYTES;
        long r = arena.loadLongAcquire(halfOff + HostAbi.RING_READ_OFF);
        long w = arena.loadLongAcquire(halfOff + HostAbi.RING_WRITE_OFF);
        if ((r & 7L) != 0L || (w & 7L) != 0L || Long.compareUnsigned(w, r) <= 0) {
            return null;
        }
        long avail = w - r;
        if (Long.compareUnsigned(avail, dataBytes) > 0 || avail < HostAbi.PACKET_HEADER_BYTES) {
            return null;
        }
        long dataBase = halfOff + HostAbi.RING_DATA_OFF;
        long rPos = Long.remainderUnsigned(r, dataBytes);
        long secondOff = (rPos + 8L == dataBytes) ? 0L : (rPos + 8L);
        long ch = arena.getLong(dataBase + rPos);
        int sender = arena.getInt(dataBase + secondOff);
        int plen = arena.getInt(dataBase + secondOff + 4L);
        long plenU = Integer.toUnsignedLong(plen);
        if (plenU > HostAbi.PACKET_MAX_PAYLOAD_BYTES) {
            return null;
        }
        long step = HostAbi.PACKET_HEADER_BYTES + ((plenU + 7L) & ~7L);
        if (step > avail) {
            return null;
        }
        if (ch != wantChanHash) {
            return null;
        }
        byte[] out = new byte[plen];
        if (plen > 0) {
            long payloadPos = (secondOff + 8L == dataBytes) ? 0L : (secondOff + 8L);
            ringReadBytes(arena, dataBase, dataBytes, payloadPos, out, 0, plen);
        }
        arena.storeLongRelease(halfOff + HostAbi.RING_READ_OFF, r + step);
        if (metaOut != null && metaOut.length >= 2) {
            metaOut[0] = sender;
            metaOut[1] = plenU;
        }
        return out;
    }

    private static void addUniqueMrcpSection(List<byte[]> sections, List<byte[]> digests, byte[] sec) {
        if (sec == null || sec.length < 4 || Xxh64.le32(sec, 0) != MRCP2_MAGIC) {
            return;
        }
        byte[] dig = blake3Digest(sec);
        for (int i = 0; i < digests.size(); i++) {
            if (Blake3.constantTimeEquals(digests.get(i), 0, dig, 0, Blake3.DIGEST_LEN)) {
                return;
            }
        }
        digests.add(dig);
        sections.add(sec);
    }

    private static final int MRCP2_MAGIC = 0x3243524D;
    private static final int MRCP2_VERSION = 2;
    private static final int MRCP2_SIGNED_HDR = 128;
    private static final int MRCP2_ALIGN = 64;
    private static final int MRCP2_DIGEST_OFF = 96;
    private static final int MRCP2_FLAG_BLAKE3 = 1;
    private static final int MRCP2_REC_STRIDE = 64;
    private static final int MRCP2_ING_STRIDE = 32;
    private static final int MRCP2_OUT_STRIDE = 24;
    private static final int MRCP2_PAT_STRIDE = 80;
    private static final int MRCP2_NO_PATTERN = 0xFFFFFFFF;
    private static final int MRCP2_ING_FLAG_IS_TAG = 1;
    private static final int MRCP2_SLOT_ANY = 0xFF;
    private static final int MRCP2_COMPACT_HDR = 64;
    private static final int MRCP2_COMPACT_MIN = 72;
    private static final int MRCP2_COMPACT_REC_STRIDE = 56;
    private static final int MRCP2_COMPACT_SLOT_STRIDE = 8;
    private static final int MRCP2_COMPACT_ATOM_STRIDE = 16;
    private static final int MRCP2_COMPACT_OUT_STRIDE = 16;
    private static final int MRCP2_COMPACT_SHAPED_STRIDE = 40;
    private static final int MRCP2_COMPACT_ATOM_ITEM = 0;

    /** Extracts raw bytes from a custom payload object ({@code byte[]}, {@code ByteBuffer}, or Netty {@code ByteBuf}). */
    static byte[] extractRawPayloadBytes(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof byte[]) {
            return (byte[]) raw;
        }
        if (raw instanceof ByteBuffer) {
            ByteBuffer bb = ((ByteBuffer) raw).duplicate();
            byte[] out = new byte[bb.remaining()];
            bb.get(out);
            return out;
        }
        Class<?> cls = raw.getClass();
        String name = cls.getName();
        if (name.startsWith("io.netty.buffer.")) {
            try {
                Method mReadable = cls.getMethod("readableBytes");
                Method mReaderIdx = cls.getMethod("readerIndex");
                Method mGetBytes = cls.getMethod("getBytes", int.class, byte[].class);
                int n = ((Integer) mReadable.invoke(raw)).intValue();
                if (n < 0 || (long) n > HostAbi.PACKET_MAX_PAYLOAD_BYTES) {
                    return null;
                }
                int idx = ((Integer) mReaderIdx.invoke(raw)).intValue();
                byte[] out = new byte[n];
                if (n > 0) {
                    mGetBytes.invoke(raw, Integer.valueOf(idx), out);
                }
                return out;
            } catch (Exception | LinkageError e) {
                return null;
            }
        }
        return null;
    }
    public int activeScreenPlayer() { return activeScreenPlayer; }
    public int activeScreenId() { return activeScreenId; }
    public int activeScreenDim() { return activeScreenDim; }
    public long activeScreenPos64() { return activeScreenPos64; }
    public boolean isActiveScreenOpen() { return activeScreenOpen; }
    public VirtualPackV2 getVirtualPack() { return virtualPack; }

    /** Installs or clears the active host {@link ComponentInternBridge.StackSerializer}. */
    public void setComponentSerializer(ComponentInternBridge.StackSerializer<?> serializer) {
        this.componentSerializer = serializer;
        this.modernPatchBridgeBound = (serializer != null);
    }

    /** Returns the active host {@link ComponentInternBridge.StackSerializer}, or {@code null} when unset. */
    public ComponentInternBridge.StackSerializer<?> componentSerializer() {
        return this.componentSerializer;
    }

    /** Returns {@code true} when a live host component {@link ComponentInternBridge.StackSerializer} is bound. */
    public boolean hasModernComponentPatchBridge() {
        return modernPatchBridgeBound;
    }

    /** Returns the off-heap {@code ChunkIngestRing}, lazily allocating the default 8 MiB ring via {@link ChunkIngestBridge}. */
    public OffHeapRegion chunkIngestRing() {
        OffHeapRegion ring = chunkIngestRing;
        if (ring != null) {
            return ring;
        }
        return initChunkIngestRing(ChunkIngestBridge.DEFAULT_RING_CAPACITY);
    }

    /** Alias for {@link #chunkIngestRing()}. */
    public OffHeapRegion getChunkIngestRing() {
        return chunkIngestRing();
    }

    /** Allocates and initializes the off-heap {@code ChunkIngestRing} with {@code dataCapacity} bytes if not yet allocated. */
    public OffHeapRegion initChunkIngestRing(long dataCapacity) {
        synchronized (chunkIngestLock) {
            if (shutdownDone) {
                throw new IllegalStateException("HostCoreRuntime has already been shut down");
            }
            if (chunkIngestRing != null) {
                long existingCap = ChunkIngestBridge.capacity(chunkIngestRing);
                if (existingCap != dataCapacity) {
                    throw new IllegalStateException(
                        "ChunkIngestRing already allocated with capacity=" + existingCap + ", requested=" + dataCapacity
                    );
                }
                return chunkIngestRing;
            }
            OffHeapRegion allocated = ChunkIngestBridge.allocateRing(backend, dataCapacity);
            chunkIngestRing = allocated;
            hostFrame.storeLongRelease(HostAbi.HF_MAIN_CHUNK_BUF_ADDR, allocated.address());
            return allocated;
        }
    }

    /** Returns the {@code ChunkIngestRing} if already allocated, or {@code null} without allocating. */
    public OffHeapRegion chunkIngestRingIfAllocated() {
        return chunkIngestRing;
    }

    /** Returns the native base address of the {@code ChunkIngestRing}, or {@code 0L} when unallocated or unpinned. */
    public long chunkIngestRingAddress() {
        OffHeapRegion ring = chunkIngestRing;
        return ring != null ? ring.address() : 0L;
    }

    /** Resets the {@code ChunkIngestRing} cursors when allocated. */
    public void resetChunkIngestRing() {
        synchronized (chunkIngestConsumerLock) {
            OffHeapRegion ring = chunkIngestRing;
            if (ring != null) {
                ChunkIngestBridge.resetRing(ring);
            }
        }
    }

    /**
     * Discards unread {@code ChunkIngestRing} records at a world boundary by temporarily
     * unpublishing {@code HF_MAIN_CHUNK_BUF_ADDR} and advancing {@code TAIL} to the published
     * {@code HEAD} without modifying producer-owned {@code HEAD} or {@code DROPPED}. Serialized
     * with all chunk-ingest consumers via {@link #chunkIngestConsumerLock} so an in-flight drain
     * cannot overwrite the advanced {@code TAIL} with an earlier per-record cursor.
     */
    private void discardPendingChunkIngestRecords(boolean markPendingWorldLoad) {
        synchronized (chunkIngestConsumerLock) {
            synchronized (chunkIngestLock) {
                OffHeapRegion ring = this.chunkIngestRing;
                if (ring != null) {
                    OffHeapRegion frame = this.hostFrame;
                    long addr = ring.address();
                    boolean unpublished = false;
                    if (frame != null && addr != 0L && !shutdownDone
                            && frame.loadLongAcquire(HostAbi.HF_MAIN_CHUNK_BUF_ADDR) == addr) {
                        frame.storeLongRelease(HostAbi.HF_MAIN_CHUNK_BUF_ADDR, 0L);
                        unpublished = true;
                    }
                    try {
                        long cap = ChunkIngestBridge.capacity(ring);
                        long head = ring.loadLongAcquire(ChunkIngestBridge.RING_OFF_HEAD);
                        long tail = ring.loadLongAcquire(ChunkIngestBridge.RING_OFF_TAIL);
                        long used = head - tail;
                        if (used != 0L
                                && (head & 7L) == 0L
                                && (tail & 7L) == 0L
                                && Long.compareUnsigned(used, cap) <= 0) {
                            ring.storeLongRelease(ChunkIngestBridge.RING_OFF_TAIL, head);
                        }
                    } finally {
                        if (unpublished && !shutdownDone && this.chunkIngestRing == ring && this.hostFrame == frame) {
                            frame.storeLongRelease(HostAbi.HF_MAIN_CHUNK_BUF_ADDR, addr);
                        }
                    }
                }
                this.pendingWorldLoadChunkIngest = markPendingWorldLoad && !shutdownDone;
            }
        }
    }

    /** Reads the next {@link ChunkIngestBridge.SectionRecord} if the ring is allocated and non-empty. */
    public boolean readChunkSection(ChunkIngestBridge.SectionRecord out) {
        synchronized (chunkIngestConsumerLock) {
            OffHeapRegion ring = chunkIngestRing;
            return ring != null && ChunkIngestBridge.readSection(ring, out);
        }
    }

    private static final String[] CANONICAL_VANILLA_EFFECTS = new String[] {
        null,
        "minecraft:speed",
        "minecraft:slowness",
        "minecraft:haste",
        "minecraft:mining_fatigue",
        "minecraft:strength",
        "minecraft:instant_health",
        "minecraft:instant_damage",
        "minecraft:jump_boost",
        "minecraft:nausea",
        "minecraft:regeneration",
        "minecraft:resistance",
        "minecraft:fire_resistance",
        "minecraft:water_breathing",
        "minecraft:invisibility",
        "minecraft:blindness",
        "minecraft:night_vision",
        "minecraft:hunger",
        "minecraft:weakness",
        "minecraft:poison",
        "minecraft:wither",
        "minecraft:health_boost",
        "minecraft:absorption",
        "minecraft:saturation",
        "minecraft:glowing",
        "minecraft:levitation",
        "minecraft:luck",
        "minecraft:unluck",
        "minecraft:slow_falling",
        "minecraft:conduit_power",
        "minecraft:dolphins_grace",
        "minecraft:bad_omen",
        "minecraft:hero_of_the_village",
        "minecraft:darkness",
        "minecraft:wind_charged",
        "minecraft:weaving",
        "minecraft:oozing",
        "minecraft:infested",
        "minecraft:raid_omen",
        "minecraft:trial_omen"
    };

    /**
     * Translates a canonical 1-based status effect ID from {@code combat.EFFECT_*} into its
     * vanilla resource key (for example {@code 1 -> "minecraft:speed"}). Returns {@code null} for
     * {@code EFFECT_NONE} ({@code 0}) and any unknown or out-of-range ID.
     */
    public static String canonicalVanillaEffectId(int effectId) {
        if (effectId <= 0 || effectId >= CANONICAL_VANILLA_EFFECTS.length) {
            return null;
        }
        return CANONICAL_VANILLA_EFFECTS[effectId];
    }

    static boolean mcntTableNonEmpty(byte[] sec, int tableIdx) {
        if (sec == null || tableIdx < 0 || tableIdx >= McntDefs.MCNT_TABLE_COUNT
            || sec.length < McntDefs.MCNT_HEADER_AND_DIR_BYTES) {
            return false;
        }
        int dirBase = McntDefs.MCNT_HEADER_BYTES + tableIdx * McntDefs.MCNT_DIR_ENTRY_BYTES;
        return Xxh64.le32(sec, dirBase + 4) != 0;
    }

    static String normalizeContentId(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.indexOf(':') >= 0 ? trimmed : ("minecraft:" + trimmed);
    }

    static List<McntDefs.EntityDef> mergeMcntEntities(
        List<byte[]> validMcnts, HostDiagRing diag, String errCode
    ) {
        if (validMcnts == null || validMcnts.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, McntDefs.EntityDef> merged = new LinkedHashMap<String, McntDefs.EntityDef>();
        int offset = 0;
        for (int i = 0; i < validMcnts.size(); i++) {
            byte[] sec = validMcnts.get(i);
            if (!mcntTableNonEmpty(sec, McntDefs.TBL_ENTITY)) {
                continue;
            }
            try {
                McntDefs.EntityDef[] part = McntDefs.parseEntities(sec, offset);
                for (int j = 0; j < part.length; j++) {
                    McntDefs.EntityDef d = part[j];
                    if (d == null || d.id == null || d.id.isEmpty()) {
                        continue;
                    }
                    String key = normalizeContentId(d.id);
                    if (key == null) {
                        key = d.id;
                    }
                    if (!merged.containsKey(key)) {
                        merged.put(key, d);
                    }
                }
                offset += part.length;
            } catch (IllegalArgumentException e) {
                if (diag != null) {
                    diag.warn(errCode, "Invalid MCNT entity table: " + e.getMessage());
                }
            }
        }
        return merged.isEmpty()
            ? Collections.<McntDefs.EntityDef>emptyList()
            : new ArrayList<McntDefs.EntityDef>(merged.values());
    }

    static List<McntDefs.EnchantmentDef> mergeMcntEnchantments(
        List<byte[]> validMcnts, HostDiagRing diag, String errCode
    ) {
        if (validMcnts == null || validMcnts.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, McntDefs.EnchantmentDef> merged =
            new LinkedHashMap<String, McntDefs.EnchantmentDef>();
        int offset = 0;
        for (int i = 0; i < validMcnts.size(); i++) {
            byte[] sec = validMcnts.get(i);
            if (!mcntTableNonEmpty(sec, McntDefs.TBL_ENCHANTMENT)) {
                continue;
            }
            try {
                McntDefs.EnchantmentDef[] part = McntDefs.parseEnchantments(sec, offset);
                for (int j = 0; j < part.length; j++) {
                    McntDefs.EnchantmentDef d = part[j];
                    if (d == null || d.id == null || d.id.isEmpty()) {
                        continue;
                    }
                    String key = normalizeContentId(d.id);
                    if (key == null) {
                        key = d.id;
                    }
                    if (!merged.containsKey(key)) {
                        merged.put(key, d);
                    }
                }
                offset += part.length;
            } catch (IllegalArgumentException e) {
                if (diag != null) {
                    diag.warn(errCode, "Invalid MCNT enchantment table: " + e.getMessage());
                }
            }
        }
        return merged.isEmpty()
            ? Collections.<McntDefs.EnchantmentDef>emptyList()
            : new ArrayList<McntDefs.EnchantmentDef>(merged.values());
    }

    /**
     * Collects custom {@code TBL_EFFECT} entries across mounted {@code MCNT} sections in the exact
     * order used by {@code rtw_resolve_mcnt_effect_id}: exact table index order when a single pack
     * declares effects, or deduplicated unsigned {@code idHash} ascending order when multiple packs
     * declare effects.
     */
    static List<McntDefs.EffectDef> mergeMcntEffectsInRuntimeOrder(
        List<byte[]> validMcnts, HostDiagRing diag, String errCode
    ) {
        if (validMcnts == null || validMcnts.isEmpty()) {
            return Collections.emptyList();
        }
        int nonEmptyPacks = 0;
        McntDefs.EffectDef[] singlePack = null;
        List<McntDefs.EffectDef> all = null;
        for (int i = 0; i < validMcnts.size(); i++) {
            byte[] sec = validMcnts.get(i);
            if (!mcntTableNonEmpty(sec, McntDefs.TBL_EFFECT)) {
                continue;
            }
            McntDefs.EffectDef[] part;
            try {
                part = McntDefs.parseEffects(sec, 0);
            } catch (IllegalArgumentException e) {
                if (diag != null) {
                    diag.warn(errCode, "Invalid MCNT effect table: " + e.getMessage());
                }
                continue;
            }
            if (part.length == 0) {
                continue;
            }
            nonEmptyPacks++;
            if (nonEmptyPacks == 1) {
                singlePack = part;
            } else {
                if (all == null) {
                    all = new ArrayList<McntDefs.EffectDef>(singlePack.length + part.length);
                    for (int j = 0; j < singlePack.length; j++) {
                        all.add(singlePack[j]);
                    }
                }
                for (int j = 0; j < part.length; j++) {
                    all.add(part[j]);
                }
            }
        }
        if (nonEmptyPacks == 0) {
            return Collections.emptyList();
        }
        if (nonEmptyPacks == 1) {
            List<McntDefs.EffectDef> out =
                new ArrayList<McntDefs.EffectDef>(singlePack.length);
            for (int i = 0; i < singlePack.length; i++) {
                out.add(singlePack[i]);
            }
            return out;
        }
        Collections.sort(all, new Comparator<McntDefs.EffectDef>() {
            @Override
            public int compare(McntDefs.EffectDef a, McntDefs.EffectDef b) {
                if (a == null && b == null) {
                    return 0;
                }
                if (a == null) {
                    return 1;
                }
                if (b == null) {
                    return -1;
                }
                return Long.compareUnsigned(a.idHash, b.idHash);
            }
        });
        List<McntDefs.EffectDef> deduped = new ArrayList<McntDefs.EffectDef>(all.size());
        Set<Long> seenHashes = new HashSet<Long>(all.size() * 2);
        for (int i = 0; i < all.size(); i++) {
            McntDefs.EffectDef d = all.get(i);
            if (d != null && seenHashes.add(Long.valueOf(d.idHash))) {
                deduped.add(d);
            }
        }
        return deduped;
    }

    private static final ClassValue<Optional<Field>> PROXY_DEF_ID_FIELDS = new ClassValue<Optional<Field>>() {
        @Override
        protected Optional<Field> computeValue(Class<?> type) {
            try {
                Field f = type.getField(McntDefs.FIELD_DEF_ID);
                if (f.getType() == int.class && !Modifier.isStatic(f.getModifiers())) {
                    f.setAccessible(true);
                    return Optional.of(f);
                }
            } catch (NoSuchFieldException | SecurityException e) {
                return Optional.empty();
            }
            return Optional.empty();
        }
    };

    /** Reads a generated proxy block's public 0-based {@code int marrowDefId} field, or {@code -1} if absent. */
    static int readProxyDefIdField(Object blockOrState) {
        if (blockOrState == null) {
            return -1;
        }
        Optional<Field> opt = PROXY_DEF_ID_FIELDS.get(blockOrState.getClass());
        if (!opt.isPresent()) {
            return -1;
        }
        try {
            int val = opt.get().getInt(blockOrState);
            return val >= 0 ? val : -1;
        } catch (IllegalAccessException e) {
            return -1;
        }
    }

    private static final class BridgeAdapter
        implements MarrowBridge.Dispatcher, MarrowBridge.Hooks17, MarrowBridge.GbufferListener, MarrowBridge.ErrorSink {
        private final HostCoreRuntime rt;

        BridgeAdapter(HostCoreRuntime rt) {
            this.rt = rt;
        }

        @Override
        public Object[] wrapPackSources(Object[] sources, int tag) {
            java.util.function.UnaryOperator<Object[]> w = rt.packSourceWrapper;
            return w != null ? w.apply(sources) : sources;
        }

        void install() {
            MarrowBridge.errorSink = this;
            MarrowBridge.dispatcher = this;
            MarrowBridge.hooks17 = this;
            setGbufferInterceptActive(false);
        }

        void setGbufferEnabled(boolean enabled) {
            if (enabled) {
                MarrowBridge.setGbufferListener(this);
            } else {
                setGbufferInterceptActive(false);
                if (MarrowBridge.gbufferListener == this) {
                    MarrowBridge.setGbufferListener(null);
                }
            }
        }

        void uninstall() {
            MarrowBridge.gbufferInterceptActive = false;
            if (MarrowBridge.gbufferListener == this) {
                MarrowBridge.setGbufferListener(null);
            }
            if (MarrowBridge.dispatcher == this) {
                MarrowBridge.dispatcher = null;
            }
            if (MarrowBridge.hooks17 == this) {
                MarrowBridge.hooks17 = null;
            }
            if (MarrowBridge.errorSink == this) {
                MarrowBridge.errorSink = null;
            }
            MarrowBridge.packetArenaAddr = 0L;
            MarrowBridge.activeHooksMask = 0L;
            MarrowBridge.suppressVanillaClouds = false;
            MarrowBridge.setRightExclusionX(0);
        }

        static void setSuppressVanillaClouds(boolean suppress) {
            if (MarrowBridge.suppressVanillaClouds != suppress) {
                MarrowBridge.suppressVanillaClouds = suppress;
            }
        }

        static void setShaderDisableOldLighting(boolean disable) {
            if (MarrowBridge.isShaderDisableOldLighting() != disable) {
                MarrowBridge.setShaderDisableOldLighting(disable);
            }
        }

        static boolean isSuppressVanillaClouds() {
            return MarrowBridge.suppressVanillaClouds;
        }

        static void setGbufferInterceptActive(boolean active) {
            if (MarrowBridge.gbufferInterceptActive != active) {
                MarrowBridge.gbufferInterceptActive = active;
            }
        }

        @Override public void onGbufferPhase(int stage, boolean enter) {}
        @Override public void onGbufferRenderType(Object renderTypeOrName, boolean enter) {}
        @Override public void onShadowPass121(Object lr, Object rt, double cx, double cy, double cz, Object mv, Object proj) {}
        @Override public int onGlUseProgram(int program) { return program; }
        @Override public int onGlBindFramebuffer(int target, int fbo) { return fbo; }

        @Override
        public void onModelReloadBegin() {
            rt.beginResourceReload();
        }

        static void publishAddresses(
            long frameAddr, DualSpscRing.DualDomainRings rings, long packetArenaAddr, long activeMask
        ) {
            MarrowBridge.frameAddr = frameAddr;
            MarrowBridge.eventRingAddr = 0L;
            MarrowBridge.cmdRingAddr = 0L;
            MarrowBridge.clientEventRingAddr = rings.clientEvent.address();
            MarrowBridge.serverEventRingAddr = rings.serverEvent.address();
            MarrowBridge.clientCmdRingAddr = rings.clientCmd.address();
            MarrowBridge.serverCmdRingAddr = rings.serverCmd.address();
            MarrowBridge.diagRingAddr = rings.diag.address();
            MarrowBridge.packetArenaAddr = packetArenaAddr;
            MarrowBridge.activeHooksMask = activeMask;
        }

        static void syncMask(long mask) {
            MarrowBridge.activeHooksMask = mask;
        }

        static void syncFogAndMask(int fogRgba, long mask) {
            MarrowBridge.fogOverrideRgba = fogRgba;
            MarrowBridge.activeHooksMask = mask;
        }

        static void setRightExclusionX(int x) {
            MarrowBridge.setRightExclusionX(x);
        }

        @Override
        public void onHookError(String hook, Throwable error) {
            rt.diagRing.error("BRIDGE_" + (hook == null ? "UNKNOWN" : hook), String.valueOf(error));
        }

        @Override
        public int onHook(long hookBit) {
            return rt.dispatchIfActive(hookBit);
        }

        @Override
        public void onInit(Object mc, int versionTag) {
            if (mc != null) {
                rt.lastClientInstance = mc;
            }
            if (rt.backend.isBound() && !rt.initialized) {
                rt.init(0L);
            }
        }

        @Override
        public void onTick(Object mc, int versionTag) {
            rt.onClientTick(mc, versionTag);
        }

        @Override
        public void onShutdown(Object mc) {
            rt.shutdown();
        }

        @Override
        public void onResize(Object target, int w, int h) {
            rt.onResize(target, w, h);
        }

        @Override
        public void onFrameBegin(Object mc) {
            rt.onFrameBegin(mc);
        }

        @Override
        public void onFrameEnd(Object mc) {
            rt.onFrameEnd(mc);
        }

        @Override
        public void onWorldPost(Object target, Object mv, Object proj, int versionTag) {
            rt.onWorldPost(target, mv, proj, versionTag);
        }

        @Override
        public void onHud(Object target, float partialTick, int versionTag) {
            rt.onHud2d(target, partialTick, versionTag);
        }

        @Override
        public void onServerTick(Object server) {
            rt.onServerTick(server);
        }

        private void ensureServerReady() {
            if (rt.dedicatedServer && !rt.initialized) {
                rt.ensureServerInitialized();
            }
        }

        @Override
        public void onPlayerJoin(Object player) {
            ensureServerReady();
            rt.dispatchIfActive(HostAbi.HOOK_PLAYER_JOIN);
        }

        @Override
        public void onPlayerLeave(Object player) {
            ensureServerReady();
            rt.dispatchIfActive(HostAbi.HOOK_PLAYER_LEAVE);
        }

        @Override
        public void onNetC2S(Object packet) {
            ensureServerReady();
            rt.dispatchIfActive(HostAbi.HOOK_NET_C2S);
        }

        @Override
        public void onDestroyBlockTail(int versionTag) {
            rt.exitPlayerDestroyScope();
        }

        @Override
        public void onBeforeWorldLoad(Object server, int versionTag) {
            rt.onBeforeWorldLoad();
        }

        @Override
        public void onRegisterContent(int tag) {
            rt.ensureContentLoaded();
            ensureServerReady();
            rt.dispatchIfActive(HostAbi.HOOK_REGISTER_CONTENT);
        }

        @Override
        public boolean onCommandExecVeto(Object source, String command) {
            ensureServerReady();
            return rt.dispatchCommandExec(0L, 0, command);
        }

        @Override
        public void onWorldEvent(int hookBitIdx, Object server, int tag) {
            if (hookBitIdx == 25) {
                rt.onWorldLoad(server);
            } else if (hookBitIdx == 26) {
                rt.onWorldSave();
            } else {
                ensureServerReady();
                rt.dispatchIfActive(1L << (hookBitIdx & 63));
            }
        }

        @Override
        public byte[] queryAsset(long pathHash) {
            return rt.queryBytes(HostAbi.QUERY_ASSET_BYTES, pathHash);
        }

        @Override
        public byte[] queryClotSection(long sectionId) {
            return rt.queryBytes(HostAbi.QUERY_CLOT_SECTION, sectionId);
        }

        @Override
        public double[] getBlockShapeBox(int defId) {
            double[][] boxes = rt.shapeReader.lookupOutline(defId, Msh2ShapeReader.STATE_DEFAULT);
            if (boxes != null && boxes.length > 0 && boxes[0] != null && boxes[0].length >= 6) {
                double[] b = boxes[0];
                return new double[] {
                    b[0] * 16.0d, b[1] * 16.0d, b[2] * 16.0d,
                    b[3] * 16.0d, b[4] * 16.0d, b[5] * 16.0d
                };
            }
            return null;
        }

        @Override
        public void onReloadResources(Object resourceManager, Object packList) {
            rt.endResourceReload();
        }

        @Override
        public void onRegisterBlocks(ClassLoader loader) {
            rt.ensureContentLoaded();
            ensureServerReady();
            rt.dispatchIfActive(HostAbi.HOOK_REGISTER_CONTENT);
        }

        @Override
        public void onRegisterItems(ClassLoader loader) {
            rt.ensureContentLoaded();
            ensureServerReady();
            rt.dispatchIfActive(HostAbi.HOOK_REGISTER_CONTENT);
        }

        @Override
        public void onWorldPre(Object entityRenderer, float partialTick) {
            rt.dispatchIfActive(HostAbi.HOOK_WORLD_GBUFFER);
        }

        @Override
        public void onFogColor(Object entityRenderer, int rgba) {
            // Fog override color is published directly to MarrowBridge.fogOverrideRgba.
        }

        @Override
        public void onBeforeDisplayCreate() {
            rt.diagRing.info("MC17_DISPLAY", "Before 1.7.10 Display.create");
        }

        @Override
        public void onChunkLoad(Object chunk) {
            ensureServerReady();
            rt.dispatchIfActive(HostAbi.HOOK_CHUNK_LOAD);
        }

        @Override
        public void onChunkUnload(Object chunk) {
            ensureServerReady();
            rt.dispatchIfActive(HostAbi.HOOK_CHUNK_UNLOAD);
        }

        @Override
        public int onBlockInteract(Object player, Object world, Object stack, int x, int y, int z, int face) {
            return rt.onBlockEvent(
                false, false, WorldEventGate.EV_BLOCK_INTERACT, 0L, 0, x, y, z, face, null, 0, false, stack
            );
        }
    }

    /**
     * Pure Java 8 streaming reader and BLAKE3-256 verifier for {@code .clot} v1 images,
     * matching {@code packages/core/pack/lib.blood}.
     */
    static final class ClotReader {
        private ClotReader() {}

        static final class SectionBound {
            final long offset;
            final long elemCount;
            final long byteLen;

            SectionBound(long offset, long elemCount, long byteLen) {
                this.offset = offset;
                this.elemCount = elemCount;
                this.byteLen = byteLen;
            }
        }

        static byte[] readSection(Path clotPath, int sectIdx) throws IOException {
            if (sectIdx < 0 || sectIdx >= CLOT_MAX_SECTIONS) {
                throw new IllegalArgumentException("Invalid clot section index: " + sectIdx);
            }
            try (RandomAccessFile raf = new RandomAccessFile(clotPath.toFile(), "r")) {
                byte[] hdr = readAndVerifyHeader(raf);
                SectionBound bound = sectionBound(hdr, sectIdx);
                if (bound == null) {
                    return null;
                }
                if (bound.byteLen > MAX_QUERY_BYTES) {
                    throw new IllegalArgumentException("Clot section " + sectIdx + " exceeds 64 MiB: " + bound.byteLen);
                }
                return readFullyAt(raf, bound.offset, (int) bound.byteLen);
            }
        }

        record ClotCompatInfo(byte[] mmetRaw, boolean hasBmod) {}

        /**
         * Verifies the {@code .clot} header and BLAKE3 digest once, extracts the {@code MMET}
         * subtable (if present), and checks whether any {@code BMOD}/{@code BWIN}/{@code BMAC}/{@code BLNX}
         * subtable is listed in {@code SECT_BIN_TABLES} without loading native module bytes into heap.
         */
        static ClotCompatInfo inspectCompat(Path clotPath) throws IOException {
            try (RandomAccessFile raf = new RandomAccessFile(clotPath.toFile(), "r")) {
                byte[] hdr = readAndVerifyHeader(raf);
                SectionBound bound = sectionBound(hdr, SECT_BIN_TABLES);
                if (bound == null) {
                    return new ClotCompatInfo(null, false);
                }
                if (bound.byteLen < 16L) {
                    throw new IllegalArgumentException("Truncated SECT_BIN_TABLES header: " + bound.byteLen);
                }
                byte[] head16 = readFullyAt(raf, bound.offset, 16);
                long count = Integer.toUnsignedLong(Xxh64.le32(head16, 0));
                if (count > CLOT_MAX_BIN_ENTRIES || count * 16L > bound.byteLen - 16L) {
                    throw new IllegalArgumentException("Malformed SECT_BIN_TABLES entry count: " + count);
                }
                if (count == 0L) {
                    return new ClotCompatInfo(null, false);
                }
                byte[] dir = readFullyAt(raf, bound.offset + 16L, (int) (count * 16L));
                byte[] mmetRaw = null;
                boolean hasBmod = false;
                for (int i = 0; i < (int) count; i++) {
                    int e = i * 16;
                    int fourcc = Xxh64.le32(dir, e);
                    if (VersionPolicy.isBmodFourcc(fourcc)) {
                        hasBmod = true;
                    } else if (fourcc == VersionPolicy.FOURCC_MMET && mmetRaw == null) {
                        long off = Integer.toUnsignedLong(Xxh64.le32(dir, e + 4));
                        long len = Integer.toUnsignedLong(Xxh64.le32(dir, e + 8));
                        if (off > bound.byteLen || len > bound.byteLen - off || len > 4096L) {
                            throw new IllegalArgumentException("MMET subtable slice out of bounds");
                        }
                        mmetRaw = readFullyAt(raf, bound.offset + off, (int) len);
                    }
                }
                return new ClotCompatInfo(mmetRaw, hasBmod);
            }
        }

        static byte[] readBinSubtable(Path clotPath, int fourcc) throws IOException {
            try (RandomAccessFile raf = new RandomAccessFile(clotPath.toFile(), "r")) {
                byte[] hdr = readAndVerifyHeader(raf);
                SectionBound bound = sectionBound(hdr, SECT_BIN_TABLES);
                if (bound == null || bound.byteLen < 16L) {
                    return null;
                }
                byte[] head16 = readFullyAt(raf, bound.offset, 16);
                long count = Integer.toUnsignedLong(Xxh64.le32(head16, 0));
                if (count == 0L || count > CLOT_MAX_BIN_ENTRIES || count * 16L > bound.byteLen - 16L) {
                    return null;
                }
                byte[] dir = readFullyAt(raf, bound.offset + 16L, (int) (count * 16L));
                for (int i = 0; i < (int) count; i++) {
                    int e = i * 16;
                    if (Xxh64.le32(dir, e) == fourcc) {
                        long off = Integer.toUnsignedLong(Xxh64.le32(dir, e + 4));
                        long len = Integer.toUnsignedLong(Xxh64.le32(dir, e + 8));
                        if (off <= bound.byteLen && len <= bound.byteLen - off && len <= MAX_QUERY_BYTES) {
                            return readFullyAt(raf, bound.offset + off, (int) len);
                        }
                        return null;
                    }
                }
                return null;
            }
        }

        static byte[] readClassPatch(Path clotPath, String entryName) throws IOException {
            long targetHash = Xxh64.hash(entryName, 0L);
            try (RandomAccessFile raf = new RandomAccessFile(clotPath.toFile(), "r")) {
                byte[] hdr = readAndVerifyHeader(raf);
                SectionBound patchBound = sectionBound(hdr, SECT_CLASS_PATCHES);
                SectionBound arenaBound = sectionBound(hdr, SECT_DATA_ARENA);
                if (patchBound == null || arenaBound == null || patchBound.elemCount == 0L) {
                    return null;
                }
                long n = patchBound.elemCount;
                if (n > Integer.MAX_VALUE / CLOT_PATCH_STRIDE || n * CLOT_PATCH_STRIDE != patchBound.byteLen) {
                    throw new IllegalArgumentException("Malformed SECT_CLASS_PATCHES size");
                }
                if (patchBound.byteLen > MAX_QUERY_BYTES) {
                    throw new IllegalArgumentException("SECT_CLASS_PATCHES exceeds 64 MiB");
                }
                byte[] sec = readFullyAt(raf, patchBound.offset, (int) patchBound.byteLen);
                int count = (int) n;
                int lo = 0;
                int hi = count;
                while (lo < hi) {
                    int mid = lo + ((hi - lo) >>> 1);
                    long h = Xxh64.le64(sec, mid * 8);
                    if (Long.compareUnsigned(h, targetHash) < 0) {
                        lo = mid + 1;
                    } else {
                        hi = mid;
                    }
                }
                if (lo >= count || Xxh64.le64(sec, lo * 8) != targetHash) {
                    return null;
                }
                long dataOff = Xxh64.le64(sec, 8 * count + lo * 8);
                long dataLen = Integer.toUnsignedLong(Xxh64.le32(sec, 24 * count + lo * 4));
                if (Long.compareUnsigned(dataOff, arenaBound.byteLen) > 0
                    || Long.compareUnsigned(dataLen, arenaBound.byteLen - dataOff) > 0
                    || dataLen > MAX_QUERY_BYTES) {
                    throw new IllegalArgumentException("Class patch arena slice out of bounds");
                }
                return readFullyAt(raf, arenaBound.offset + dataOff, (int) dataLen);
            }
        }

        private static byte[] readAndVerifyHeader(RandomAccessFile raf) throws IOException {
            long fileLen = raf.length();
            if (fileLen < CLOT_HEADER_AND_DIR_BYTES) {
                throw new IllegalArgumentException("Clot truncated: " + fileLen + " bytes");
            }
            byte[] hdr = readFullyAt(raf, 0L, CLOT_HEADER_AND_DIR_BYTES);
            for (int i = 0; i < CLOT_MAGIC.length; i++) {
                if (hdr[i] != CLOT_MAGIC[i]) {
                    throw new IllegalArgumentException("Clot bad magic at byte " + i);
                }
            }
            int version = Xxh64.le32(hdr, 8);
            if (version != CLOT_FORMAT_VERSION) {
                throw new IllegalArgumentException("Clot unsupported version: " + version);
            }
            long total = Xxh64.le64(hdr, 16);
            if (total < CLOT_HEADER_AND_DIR_BYTES || (total & 63L) != 0L || total > fileLen) {
                throw new IllegalArgumentException("Clot invalid total length: " + total + " (file=" + fileLen + ")");
            }
            int sectCount = Xxh64.le32(hdr, 28);
            if (sectCount < CLOT_MIN_SECTIONS || sectCount > CLOT_MAX_SECTIONS) {
                throw new IllegalArgumentException("Clot invalid section count: " + sectCount);
            }
            Blake3.Hasher hasher = new Blake3.Hasher();
            hasher.update(hdr, 0, 32);
            hasher.update(hdr, CLOT_HEADER_BYTES, CLOT_HEADER_AND_DIR_BYTES - CLOT_HEADER_BYTES);
            long remaining = total - CLOT_HEADER_AND_DIR_BYTES;
            byte[] buf = new byte[16384];
            while (remaining > 0L) {
                int want = (int) Math.min(buf.length, remaining);
                raf.readFully(buf, 0, want);
                hasher.update(buf, 0, want);
                remaining -= want;
            }
            byte[] digest = hasher.digest();
            if (!Blake3.constantTimeEquals(digest, 0, hdr, 32, Blake3.DIGEST_LEN)) {
                throw new IllegalArgumentException("Clot BLAKE3-256 digest mismatch");
            }
            return hdr;
        }

        private static SectionBound sectionBound(byte[] hdr, int sectIdx) {
            int sectCount = Xxh64.le32(hdr, 28);
            if (sectIdx < 0 || sectIdx >= sectCount) {
                return null;
            }
            long total = Xxh64.le64(hdr, 16);
            int base = CLOT_HEADER_BYTES + sectIdx * 16;
            long offGranules = Integer.toUnsignedLong(Xxh64.le32(hdr, base));
            long elemCount = Integer.toUnsignedLong(Xxh64.le32(hdr, base + 4));
            long byteLen = Xxh64.le64(hdr, base + 8);
            if (byteLen == 0L) {
                return null;
            }
            long off = offGranules << 6;
            if (off < CLOT_HEADER_AND_DIR_BYTES || off > total || Long.compareUnsigned(byteLen, total - off) > 0) {
                throw new IllegalArgumentException("Clot section " + sectIdx + " out of bounds");
            }
            return new SectionBound(off, elemCount, byteLen);
        }

        private static byte[] readFullyAt(RandomAccessFile raf, long offset, int len) throws IOException {
            byte[] out = new byte[len];
            if (len > 0) {
                raf.seek(offset);
                raf.readFully(out, 0, len);
            }
            return out;
        }
    }
}