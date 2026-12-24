package com.marrow.hostcore;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Strict, bounded, zero-reflection little-endian wire codecs for Marrow's reserved host channels:
 * {@code marrow:pack_sync} ({@code MPS1}), {@code marrow:cfg_sync} ({@code MCS1}), and
 * {@code marrow:xray} ({@code MXR1}).
 *
 * <p>All decoders validate magic, protocol version, reserved flags, exact frame length (rejecting
 * truncation, trailing bytes, and integer overflow), field bounds, and strict UTF-8 (rejecting
 * malformed sequences and lone surrogates) before allocating variable-length outputs.
 * {@code MPS1} {@code OFFER} manifests are parsed with a bounded RFC 8259 parser that rejects
 * duplicate keys, unknown keys, and any URL or registry key (including Unicode-escaped keys).
 */
public final class PackSyncCodec {
    /** Reserved host channel carrying {@code MPS1} pack-sync frames. */
    public static final String CHANNEL_PACK_SYNC = "marrow:pack_sync";
    /** {@code xxh64("marrow:pack_sync", 0)} used to block spoofed mod frames. */
    public static final long CHANNEL_PACK_SYNC_HASH = Xxh64.hash(CHANNEL_PACK_SYNC);

    /** Reserved S2C-only host channel carrying {@code MCS1} server config overlay frames. */
    public static final String CHANNEL_CFG_SYNC = "marrow:cfg_sync";
    /** {@code xxh64("marrow:cfg_sync", 0)} used to block spoofed mod frames. */
    public static final long CHANNEL_CFG_SYNC_HASH = Xxh64.hash(CHANNEL_CFG_SYNC);

    /** Reserved host channel carrying {@code MXR1} X-Ray telemetry frames. */
    public static final String CHANNEL_XRAY = "marrow:xray";
    /** {@code xxh64("marrow:xray", 0)} used to block spoofed mod frames. */
    public static final long CHANNEL_XRAY_HASH = Xxh64.hash(CHANNEL_XRAY);

    /** Maximum S2C custom-payload frame length (1 MiB). */
    public static final int MAX_S2C_FRAME_BYTES = 1_048_576;
    /** Maximum C2S custom-payload frame length (32,767 B). */
    public static final int MAX_C2S_FRAME_BYTES = 32_767;

    // --- MPS1 (marrow:pack_sync) ---

    /** Little-endian magic {@code "MPS1"}. */
    public static final int MPS1_MAGIC = 0x3153_504D;
    /** Current {@code MPS1} protocol version. */
    public static final int MPS1_PROTO_VER = 1;
    /** Fixed {@code MPS1} header size in bytes. */
    public static final int MPS1_HEADER_BYTES = 8;

    public static final int MPS1_MSG_OFFER = 1;
    public static final int MPS1_MSG_HELLO = 2;
    public static final int MPS1_MSG_PROGRESS = 3;
    public static final int MPS1_MSG_READY = 4;
    public static final int MPS1_MSG_DECLINE = 5;
    public static final int MPS1_MSG_DATA_REQ = 6;
    public static final int MPS1_MSG_DATA_CHUNK = 7;

    public static final int MPS1_OFFER_FIXED_BYTES = 56;
    public static final int MPS1_HELLO_FIXED_BYTES = 25;
    public static final int MPS1_PROGRESS_BYTES = 14;
    public static final int MPS1_READY_BYTES = 36;
    public static final int MPS1_DECLINE_FIXED_BYTES = 16;
    public static final int MPS1_DATA_REQ_BYTES = 18;
    public static final int MPS1_DATA_CHUNK_FIXED_BYTES = 26;

    public static final int MPS1_MAX_MANIFEST_JSON_BYTES = 262_144;
    public static final int MPS1_MAX_ENTRIES = 256;
    public static final int MPS1_MAX_TARGET_BYTES = 255;
    public static final int MPS1_MAX_TARGETS_PER_ENTRY = 32;
    public static final int MPS1_MAX_SERVER_NAME_CHARS = 128;
    public static final int MPS1_MAX_SEMVER_CHARS = 64;
    public static final int MPS1_MAX_DECLINE_MSG_BYTES = 512;
    public static final int MPS1_MAX_DATA_ENTRY_BYTES = 33_554_432;
    public static final long MPS1_MAX_DATA_TOTAL_BYTES = 67_108_864L;
    public static final int MPS1_MAX_DATA_CHUNK_BYTES = 524_288;
    public static final long MPS1_MAX_PATH_A_LAYER_BYTES = 134_217_728L;
    public static final long MPS1_MAX_PATH_A_TOTAL_BYTES = 536_870_912L;
    public static final int MPS1_MANIFEST_SCHEMA = 1;

    public static final int HELLO_FLAG_SUPPORTS_DATA_ONLY = 1 << 0;
    public static final int HELLO_FLAG_ALLOW_SOURCE_MODS = 1 << 1;
    public static final int HELLO_FLAGS_MASK = HELLO_FLAG_SUPPORTS_DATA_ONLY | HELLO_FLAG_ALLOW_SOURCE_MODS;

    public static final int PHASE_PROMPT = 1;
    public static final int PHASE_PLANNING = 2;
    public static final int PHASE_DOWNLOADING = 3;
    public static final int PHASE_VERIFYING = 4;
    public static final int PHASE_SWAPPING = 5;
    public static final int PHASE_RELOADING = 6;
    public static final int PHASE_COMPILING = 7;

    public static final int DECLINE_USER_CANCEL = 1;
    public static final int DECLINE_POLICY_REJECT = 2;
    public static final int DECLINE_FETCH_FAIL = 3;
    public static final int DECLINE_VERIFY_FAIL = 4;
    public static final int DECLINE_ID_MISMATCH = 5;
    public static final int DECLINE_CDYLIB_BUDGET = 6;
    public static final int DECLINE_NO_CLI = 7;
    public static final int DECLINE_INCOMPATIBLE = 8;

    public static final String ENTRY_KIND_REGISTRY = "registry";
    public static final String ENTRY_KIND_DATA_ONLY = "data_only";
    public static final String ENTRY_KIND_UNLISTED_BINARY = "unlisted_binary";

    // --- MCS1 (marrow:cfg_sync) ---
    // Prefixed MCS1_CFG_* to mirror wire/lib.blood and stay distinct from ChunkSnapshotCodec
    // (bulk chunk-column snapshots), which shares the "MCS1" FourCC on a separate surface.

    /** Little-endian magic {@code "MCS1"} for {@code marrow:cfg_sync} (distinct from {@link ChunkSnapshotCodec#MAGIC}). */
    public static final int MCS1_CFG_MAGIC = 0x3153_434D;
    /** Current {@code MCS1} protocol version. */
    public static final int MCS1_CFG_PROTO_VER = 1;
    /** Fixed {@code MCS1} header size in bytes. */
    public static final int MCS1_CFG_HEADER_BYTES = 16;

    public static final int MCS1_CFG_MSG_SNAPSHOT = 1;
    public static final int MCS1_CFG_MSG_DELTA = 2;
    public static final int MCS1_CFG_FLAG_FIRE_RELOAD = 1 << 0;

    public static final int MCS1_CFG_MAX_SNAPSHOT_BYTES = 1_048_576;
    public static final int MCS1_CFG_MAX_DELTA_BYTES = 262_144;
    public static final int MCS1_CFG_MAX_KEYS = 4_096;
    public static final int MCS1_CFG_MAX_KEY_BYTES = 256;
    public static final int MCS1_CFG_MAX_VAL_BYTES = 16_384;
    public static final int MCS1_CFG_MAX_TOTAL_UTF8_BYTES = 1_048_576;

    // --- MXR1 (marrow:xray) ---

    /** Little-endian magic {@code "MXR1"}. */
    public static final int MXR1_MAGIC = 0x3152_584D;
    /** Current {@code MXR1} protocol version. */
    public static final int MXR1_PROTO_VER = 1;

    public static final int MXR1_MSG_SUBSCRIBE = 1;
    public static final int MXR1_MSG_SNAPSHOT = 2;
    public static final int MXR1_MSG_DENIED = 3;

    public static final int MXR1_SUBSCRIBE_BYTES = 12;
    public static final int MXR1_SNAPSHOT_HEADER_BYTES = 24;
    public static final int MXR1_PORT_RECORD_BYTES = 32;
    public static final int MXR1_EDGE_RECORD_BYTES = 32;
    public static final int MXR1_DENIED_BYTES = 8;
    public static final int MXR1_MAX_PORTS = 512;
    public static final int MXR1_MAX_EDGES = 512;
    public static final int MXR1_MAX_SNAPSHOT_BYTES =
        MXR1_SNAPSHOT_HEADER_BYTES
            + MXR1_MAX_PORTS * MXR1_PORT_RECORD_BYTES
            + MXR1_MAX_EDGES * MXR1_EDGE_RECORD_BYTES;

    public static final int MXR1_MIN_RADIUS = 8;
    public static final int MXR1_MAX_SERVER_RADIUS = 48;
    public static final int MXR1_DOMAIN_MASK_ALL = 0x0F;
    public static final int MXR1_DOMAIN_CUSTOM = 0xFF;
    public static final int MXR1_FACE_NONE = PortMirrorContainer.FACE_NONE;

    public static final int MXR1_STATE_IDLE = 0;
    public static final int MXR1_STATE_FLOWING = 1;
    public static final int MXR1_STATE_STARVED = 2;
    public static final int MXR1_STATE_BACKSTUFFED = 3;
    public static final int MXR1_STATE_QUARANTINED = 4;

    public static final int MXR1_PORT_FLAG_VANILLA = 1 << 0;
    public static final int MXR1_PORT_FLAG_ACCESS_SHIFT = 1;
    public static final int MXR1_PORT_FLAG_ACCESS_MASK = 0x06;
    public static final int MXR1_PORT_FLAGS_MASK = MXR1_PORT_FLAG_VANILLA | MXR1_PORT_FLAG_ACCESS_MASK;
    public static final int MXR1_MAX_FILL_PERMILLE = 1_000;

    public static final int MXR1_DENIED_REQUIRES_OP = 1;

    private static final int MAX_JSON_DEPTH = 16;
    private static final int MAX_JSON_OBJECT_KEYS = 512;
    private static final byte[] EMPTY_BYTES = new byte[0];

    private PackSyncCodec() {}

    /** Returns {@code true} when {@code channel} is one of the three reserved host-only channels. */
    public static boolean isReservedChannel(String channel) {
        return CHANNEL_PACK_SYNC.equals(channel)
            || CHANNEL_CFG_SYNC.equals(channel)
            || CHANNEL_XRAY.equals(channel);
    }

    /** Returns {@code true} when {@code chanHash} matches one of the three reserved host-only channels. */
    public static boolean isReservedChannelHash(long chanHash) {
        return chanHash == CHANNEL_PACK_SYNC_HASH
            || chanHash == CHANNEL_CFG_SYNC_HASH
            || chanHash == CHANNEL_XRAY_HASH;
    }

    // --- Typed MPS1 records ---

    /** Validated {@code OFFER.manifest_json} entry. */
    public record ManifestEntry(
        String kind,
        String id,
        String version,
        Map<String, String> targetBlake3,
        String blake3,
        int size,
        String requiredPackHash
    ) {
        public ManifestEntry {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(version, "version");
            if (targetBlake3 == null || targetBlake3.isEmpty()) {
                targetBlake3 = Map.of();
            } else {
                targetBlake3 = Collections.unmodifiableMap(new LinkedHashMap<>(targetBlake3));
            }
        }

        public static ManifestEntry registry(String id, String version, Map<String, String> targetBlake3) {
            return new ManifestEntry(ENTRY_KIND_REGISTRY, id, version, targetBlake3, null, 0, null);
        }

        public static ManifestEntry dataOnly(String id, String version, String blake3, int size) {
            return new ManifestEntry(ENTRY_KIND_DATA_ONLY, id, version, Map.of(), blake3, size, null);
        }

        public static ManifestEntry unlistedBinary(String id, String version, String requiredPackHash) {
            return new ManifestEntry(ENTRY_KIND_UNLISTED_BINARY, id, version, Map.of(), null, 0, requiredPackHash);
        }
    }

    /** Validated {@code OFFER.manifest_json} document. */
    public record OfferManifest(
        int schema,
        String serverName,
        String packId,
        String packVersion,
        List<ManifestEntry> entries
    ) {
        public OfferManifest {
            serverName = serverName != null ? serverName : "";
            packId = packId != null ? packId : "";
            packVersion = packVersion != null ? packVersion : "";
            entries = entries != null ? List.copyOf(entries) : List.of();
        }
    }

    /** Decoded {@code MPS1} message. */
    public sealed interface Mps1Message permits Offer, Hello, Progress, Ready, Decline, DataReq, DataChunk {
        int msgType();
        int nonce();
        boolean isClientToServer();
    }

    /** S2C {@code MPS1} {@code OFFER} (type 1). */
    public record Offer(
        int nonce,
        int mcCode,
        int bmodAbi,
        long requiredPackHash,
        long canonicalContentHash,
        long registryIdDigest,
        long sdkSchemaHash,
        String manifestJson,
        OfferManifest manifest
    ) implements Mps1Message {
        @Override public int msgType() { return MPS1_MSG_OFFER; }
        @Override public boolean isClientToServer() { return false; }
    }

    /** C2S {@code MPS1} {@code HELLO} (type 2). */
    public record Hello(
        int nonce,
        int mcCode,
        int bmodAbi,
        int clientFlags,
        String target
    ) implements Mps1Message {
        @Override public int msgType() { return MPS1_MSG_HELLO; }
        @Override public boolean isClientToServer() { return true; }
        public boolean supportsDataOnly() { return (clientFlags & HELLO_FLAG_SUPPORTS_DATA_ONLY) != 0; }
        public boolean allowSourceMods() { return (clientFlags & HELLO_FLAG_ALLOW_SOURCE_MODS) != 0; }
    }

    /** C2S {@code MPS1} {@code PROGRESS} (type 3). */
    public record Progress(int nonce, int phase, int pct) implements Mps1Message {
        @Override public int msgType() { return MPS1_MSG_PROGRESS; }
        @Override public boolean isClientToServer() { return true; }
    }

    /** C2S {@code MPS1} {@code READY} (type 4). */
    public record Ready(
        int nonce,
        long requiredPackHash,
        long canonicalContentHash,
        long registryIdDigest
    ) implements Mps1Message {
        @Override public int msgType() { return MPS1_MSG_READY; }
        @Override public boolean isClientToServer() { return true; }
    }

    /** C2S {@code MPS1} {@code DECLINE} (type 5). */
    public record Decline(int nonce, int reasonCode, String message) implements Mps1Message {
        @Override public int msgType() { return MPS1_MSG_DECLINE; }
        @Override public boolean isClientToServer() { return true; }
    }

    /** C2S {@code MPS1} {@code DATA_REQ} (type 6). */
    public record DataReq(int nonce, int entryIdx, int offset) implements Mps1Message {
        @Override public int msgType() { return MPS1_MSG_DATA_REQ; }
        @Override public boolean isClientToServer() { return true; }
    }

    /** S2C {@code MPS1} {@code DATA_CHUNK} (type 7). */
    public record DataChunk(int nonce, int entryIdx, int offset, int totalSize, byte[] bytes) implements Mps1Message {
        public DataChunk {
            Objects.requireNonNull(bytes, "bytes");
            bytes = bytes.length == 0 ? EMPTY_BYTES : bytes.clone();
        }

        @Override
        public byte[] bytes() {
            return bytes.length == 0 ? EMPTY_BYTES : bytes.clone();
        }

        /** Returns the chunk byte length without cloning {@link #bytes()}. */
        public int chunkLength() {
            return bytes.length;
        }

        @Override public int msgType() { return MPS1_MSG_DATA_CHUNK; }
        @Override public boolean isClientToServer() { return false; }

        @Override
        public boolean equals(Object o) {
            return o instanceof DataChunk other
                && nonce == other.nonce
                && entryIdx == other.entryIdx
                && offset == other.offset
                && totalSize == other.totalSize
                && Arrays.equals(bytes, other.bytes);
        }

        @Override
        public int hashCode() {
            int h = Objects.hash(nonce, entryIdx, offset, totalSize);
            return 31 * h + Arrays.hashCode(bytes);
        }

        @Override
        public String toString() {
            return "DataChunk[nonce=" + Integer.toUnsignedString(nonce)
                + ", entryIdx=" + entryIdx
                + ", offset=" + offset
                + ", totalSize=" + totalSize
                + ", chunkLen=" + bytes.length + "]";
        }
    }

    // --- Typed MCS1 records ---

    /** One key/value entry inside an {@code MCS1} frame. */
    public record Mcs1Entry(String key, String value) {
        public Mcs1Entry {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(value, "value");
        }
    }

    /** Decoded {@code MCS1} S2C config-sync frame ({@code SNAPSHOT} or {@code DELTA}). */
    public record Mcs1Frame(
        int msgType,
        int flags,
        int gen,
        List<Mcs1Entry> sets,
        List<String> unsets
    ) {
        public Mcs1Frame {
            sets = sets != null ? List.copyOf(sets) : List.of();
            unsets = unsets != null ? List.copyOf(unsets) : List.of();
        }

        public boolean fireReload() {
            return (flags & MCS1_CFG_FLAG_FIRE_RELOAD) != 0;
        }
    }

    // --- Typed MXR1 records ---

    /** Decoded {@code MXR1} message. */
    public sealed interface Mxr1Message permits XraySubscribe, XraySnapshot, XrayDenied {
        int msgType();
        boolean isClientToServer();
    }

    /** C2S {@code MXR1} {@code SUBSCRIBE} (type 1, 12 B). */
    public record XraySubscribe(boolean enabled, int radius, int domainMask) implements Mxr1Message {
        @Override public int msgType() { return MXR1_MSG_SUBSCRIBE; }
        @Override public boolean isClientToServer() { return true; }
    }

    /** One 32-byte port record inside an {@code MXR1} {@code SNAPSHOT}. */
    public record XrayPort(
        int x,
        int y,
        int z,
        int face,
        int domain,
        int state,
        int flags,
        int fillPermille,
        int ownerSlot,
        int inRatePerS,
        int outRatePerS,
        int resHashLo
    ) {
        public boolean isVanilla() { return (flags & MXR1_PORT_FLAG_VANILLA) != 0; }
        public int access() { return (flags & MXR1_PORT_FLAG_ACCESS_MASK) >>> MXR1_PORT_FLAG_ACCESS_SHIFT; }
    }

    /** One 32-byte edge record inside an {@code MXR1} {@code SNAPSHOT}. */
    public record XrayEdge(
        int sx,
        int sy,
        int sz,
        int dx,
        int dy,
        int dz,
        int sface,
        int dface,
        int domain,
        int state,
        int ratePerS
    ) {}

    /** S2C {@code MXR1} {@code SNAPSHOT} (type 2, 24 B + P*32 + E*32). */
    public record XraySnapshot(
        long serverTick,
        int dim,
        List<XrayPort> ports,
        List<XrayEdge> edges
    ) implements Mxr1Message {
        public XraySnapshot {
            ports = ports != null ? List.copyOf(ports) : List.of();
            edges = edges != null ? List.copyOf(edges) : List.of();
        }

        @Override public int msgType() { return MXR1_MSG_SNAPSHOT; }
        @Override public boolean isClientToServer() { return false; }
    }

    /** S2C {@code MXR1} {@code DENIED} (type 3, 8 B). */
    public record XrayDenied(int reason) implements Mxr1Message {
        @Override public int msgType() { return MXR1_MSG_DENIED; }
        @Override public boolean isClientToServer() { return false; }
    }

    // --- MPS1 encode ---

    /** Encodes an S2C {@code MPS1} {@code OFFER} frame after validating {@code manifestJson}. */
    public static byte[] encodeOffer(
        int nonce,
        int mcCode,
        int bmodAbi,
        long requiredPackHash,
        long canonicalContentHash,
        long registryIdDigest,
        long sdkSchemaHash,
        String manifestJson
    ) {
        if (manifestJson == null) {
            throw new IllegalArgumentException("MPS1 OFFER manifestJson is null");
        }
        byte[] jsonBytes = encodeUtf8Strict(manifestJson, "MPS1 OFFER manifestJson");
        if (jsonBytes.length > MPS1_MAX_MANIFEST_JSON_BYTES) {
            throw new IllegalArgumentException("MPS1 OFFER manifestJson exceeds " + MPS1_MAX_MANIFEST_JSON_BYTES + " bytes");
        }
        parseManifestJson(manifestJson);
        byte[] out = new byte[MPS1_OFFER_FIXED_BYTES + jsonBytes.length];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        writeMps1Header(bb, MPS1_MSG_OFFER, 0);
        bb.putInt(8, nonce);
        bb.putInt(12, mcCode);
        bb.putInt(16, bmodAbi);
        bb.putLong(20, requiredPackHash);
        bb.putLong(28, canonicalContentHash);
        bb.putLong(36, registryIdDigest);
        bb.putLong(44, sdkSchemaHash);
        bb.putInt(52, jsonBytes.length);
        System.arraycopy(jsonBytes, 0, out, MPS1_OFFER_FIXED_BYTES, jsonBytes.length);
        return out;
    }

    /** Encodes a C2S {@code MPS1} {@code HELLO} frame. */
    public static byte[] encodeHello(int nonce, int mcCode, int bmodAbi, int clientFlags, String target) {
        if ((clientFlags & ~HELLO_FLAGS_MASK) != 0) {
            throw new IllegalArgumentException("MPS1 HELLO has unknown clientFlags: 0x" + Integer.toHexString(clientFlags));
        }
        if (target == null || target.isEmpty()) {
            throw new IllegalArgumentException("MPS1 HELLO target is empty");
        }
        if (hasControlChar(target)) {
            throw new IllegalArgumentException("MPS1 HELLO target contains control characters");
        }
        byte[] tb = encodeUtf8Strict(target, "MPS1 HELLO target");
        if (tb.length == 0 || tb.length > MPS1_MAX_TARGET_BYTES) {
            throw new IllegalArgumentException("MPS1 HELLO target byte length out of range: " + tb.length);
        }
        byte[] out = new byte[MPS1_HELLO_FIXED_BYTES + tb.length];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        writeMps1Header(bb, MPS1_MSG_HELLO, 0);
        bb.putInt(8, nonce);
        bb.putInt(12, mcCode);
        bb.putInt(16, bmodAbi);
        bb.putInt(20, clientFlags);
        bb.put(24, (byte) tb.length);
        System.arraycopy(tb, 0, out, MPS1_HELLO_FIXED_BYTES, tb.length);
        return out;
    }

    /** Encodes a C2S {@code MPS1} {@code PROGRESS} frame (14 B). */
    public static byte[] encodeProgress(int nonce, int phase, int pct) {
        if (phase < PHASE_PROMPT || phase > PHASE_COMPILING) {
            throw new IllegalArgumentException("MPS1 PROGRESS invalid phase: " + phase);
        }
        if (pct < 0 || pct > 100) {
            throw new IllegalArgumentException("MPS1 PROGRESS invalid pct: " + pct);
        }
        byte[] out = new byte[MPS1_PROGRESS_BYTES];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        writeMps1Header(bb, MPS1_MSG_PROGRESS, 0);
        bb.putInt(8, nonce);
        bb.put(12, (byte) phase);
        bb.put(13, (byte) pct);
        return out;
    }

    /** Encodes a C2S {@code MPS1} {@code READY} frame (36 B). */
    public static byte[] encodeReady(
        int nonce,
        long requiredPackHash,
        long canonicalContentHash,
        long registryIdDigest
    ) {
        byte[] out = new byte[MPS1_READY_BYTES];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        writeMps1Header(bb, MPS1_MSG_READY, 0);
        bb.putInt(8, nonce);
        bb.putLong(12, requiredPackHash);
        bb.putLong(20, canonicalContentHash);
        bb.putLong(28, registryIdDigest);
        return out;
    }

    /** Encodes a C2S {@code MPS1} {@code DECLINE} frame. */
    public static byte[] encodeDecline(int nonce, int reasonCode, String message) {
        if (reasonCode < DECLINE_USER_CANCEL || reasonCode > DECLINE_INCOMPATIBLE) {
            throw new IllegalArgumentException("MPS1 DECLINE invalid reasonCode: " + reasonCode);
        }
        String safe = message != null ? message : "";
        if (hasControlChar(safe)) {
            throw new IllegalArgumentException("MPS1 DECLINE message contains control characters");
        }
        byte[] mb = safe.isEmpty() ? EMPTY_BYTES : encodeUtf8Strict(safe, "MPS1 DECLINE message");
        if (mb.length > MPS1_MAX_DECLINE_MSG_BYTES) {
            throw new IllegalArgumentException("MPS1 DECLINE message exceeds " + MPS1_MAX_DECLINE_MSG_BYTES + " bytes");
        }
        byte[] out = new byte[MPS1_DECLINE_FIXED_BYTES + mb.length];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        writeMps1Header(bb, MPS1_MSG_DECLINE, 0);
        bb.putInt(8, nonce);
        bb.putShort(12, (short) reasonCode);
        bb.putShort(14, (short) mb.length);
        if (mb.length > 0) {
            System.arraycopy(mb, 0, out, MPS1_DECLINE_FIXED_BYTES, mb.length);
        }
        return out;
    }

    /** Encodes a C2S {@code MPS1} {@code DATA_REQ} frame (18 B). */
    public static byte[] encodeDataReq(int nonce, int entryIdx, int offset) {
        if (entryIdx < 0 || entryIdx >= MPS1_MAX_ENTRIES) {
            throw new IllegalArgumentException("MPS1 DATA_REQ entryIdx out of range: " + entryIdx);
        }
        if (offset < 0 || offset >= MPS1_MAX_DATA_ENTRY_BYTES) {
            throw new IllegalArgumentException("MPS1 DATA_REQ offset out of range: " + offset);
        }
        byte[] out = new byte[MPS1_DATA_REQ_BYTES];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        writeMps1Header(bb, MPS1_MSG_DATA_REQ, 0);
        bb.putInt(8, nonce);
        bb.putShort(12, (short) entryIdx);
        bb.putInt(14, offset);
        return out;
    }

    /** Encodes an S2C {@code MPS1} {@code DATA_CHUNK} frame. */
    public static byte[] encodeDataChunk(int nonce, int entryIdx, int offset, int totalSize, byte[] src, int srcOff, int chunkLen) {
        if (entryIdx < 0 || entryIdx >= MPS1_MAX_ENTRIES) {
            throw new IllegalArgumentException("MPS1 DATA_CHUNK entryIdx out of range: " + entryIdx);
        }
        if (totalSize < 1 || totalSize > MPS1_MAX_DATA_ENTRY_BYTES) {
            throw new IllegalArgumentException("MPS1 DATA_CHUNK totalSize out of range: " + totalSize);
        }
        if (offset < 0 || offset > totalSize) {
            throw new IllegalArgumentException("MPS1 DATA_CHUNK offset out of range: " + offset);
        }
        if (src == null || srcOff < 0 || chunkLen < 0 || srcOff > src.length - chunkLen) {
            throw new IllegalArgumentException("MPS1 DATA_CHUNK source slice out of bounds");
        }
        if (chunkLen > MPS1_MAX_DATA_CHUNK_BYTES || chunkLen > totalSize - offset) {
            throw new IllegalArgumentException("MPS1 DATA_CHUNK chunkLen out of range: " + chunkLen);
        }
        byte[] out = new byte[MPS1_DATA_CHUNK_FIXED_BYTES + chunkLen];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        writeMps1Header(bb, MPS1_MSG_DATA_CHUNK, 0);
        bb.putInt(8, nonce);
        bb.putShort(12, (short) entryIdx);
        bb.putInt(14, offset);
        bb.putInt(18, totalSize);
        bb.putInt(22, chunkLen);
        if (chunkLen > 0) {
            System.arraycopy(src, srcOff, out, MPS1_DATA_CHUNK_FIXED_BYTES, chunkLen);
        }
        return out;
    }

    /** Encodes an S2C {@code MPS1} {@code DATA_CHUNK} frame from a full chunk array. */
    public static byte[] encodeDataChunk(int nonce, int entryIdx, int offset, int totalSize, byte[] chunk) {
        if (chunk == null) {
            throw new IllegalArgumentException("MPS1 DATA_CHUNK chunk is null");
        }
        return encodeDataChunk(nonce, entryIdx, offset, totalSize, chunk, 0, chunk.length);
    }

    private static void writeMps1Header(ByteBuffer bb, int msgType, int flags) {
        bb.putInt(0, MPS1_MAGIC);
        bb.putShort(4, (short) MPS1_PROTO_VER);
        bb.put(6, (byte) msgType);
        bb.put(7, (byte) flags);
    }

    // --- MPS1 decode ---

    /**
     * Decodes and strictly validates an {@code MPS1} frame of either direction.
     *
     * @throws IllegalArgumentException if the frame is null, malformed, oversized, or out of bounds.
     */
    public static Mps1Message decodeMps1(byte[] raw) {
        return decodeMps1Internal(raw, false, false);
    }

    /**
     * Decodes and strictly validates an {@code MPS1} frame, enforcing wire direction and the
     * {@code 32,767}-byte C2S cap when {@code fromClient} is {@code true}.
     *
     * @throws IllegalArgumentException if the frame is invalid or sent in the wrong direction.
     */
    public static Mps1Message decodeMps1(byte[] raw, boolean fromClient) {
        return decodeMps1Internal(raw, true, fromClient);
    }

    private static Mps1Message decodeMps1Internal(byte[] raw, boolean checkDir, boolean fromClient) {
        if (raw == null || raw.length < MPS1_HEADER_BYTES) {
            throw new IllegalArgumentException("MPS1 frame truncated");
        }
        int maxFrame = (checkDir && fromClient) ? MAX_C2S_FRAME_BYTES : MAX_S2C_FRAME_BYTES;
        if (raw.length > maxFrame) {
            throw new IllegalArgumentException("MPS1 frame exceeds " + maxFrame + " bytes: " + raw.length);
        }
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        int magic = bb.getInt(0);
        if (magic != MPS1_MAGIC) {
            throw new IllegalArgumentException("MPS1 bad magic: 0x" + Integer.toHexString(magic));
        }
        int ver = Short.toUnsignedInt(bb.getShort(4));
        if (ver != MPS1_PROTO_VER) {
            throw new IllegalArgumentException("MPS1 unsupported proto_ver: " + ver);
        }
        int msgType = Byte.toUnsignedInt(bb.get(6));
        int flags = Byte.toUnsignedInt(bb.get(7));
        if (flags != 0) {
            throw new IllegalArgumentException("MPS1 non-zero reserved flags: 0x" + Integer.toHexString(flags));
        }
        if (checkDir) {
            boolean isC2s = msgType == MPS1_MSG_HELLO
                || msgType == MPS1_MSG_PROGRESS
                || msgType == MPS1_MSG_READY
                || msgType == MPS1_MSG_DECLINE
                || msgType == MPS1_MSG_DATA_REQ;
            boolean isS2c = msgType == MPS1_MSG_OFFER || msgType == MPS1_MSG_DATA_CHUNK;
            if ((fromClient && !isC2s) || (!fromClient && !isS2c)) {
                throw new IllegalArgumentException("MPS1 msg_type " + msgType + " disallowed for direction");
            }
        }
        return switch (msgType) {
            case MPS1_MSG_OFFER -> decodeOffer(raw, bb);
            case MPS1_MSG_HELLO -> decodeHello(raw, bb);
            case MPS1_MSG_PROGRESS -> decodeProgress(raw, bb);
            case MPS1_MSG_READY -> decodeReady(raw, bb);
            case MPS1_MSG_DECLINE -> decodeDecline(raw, bb);
            case MPS1_MSG_DATA_REQ -> decodeDataReq(raw, bb);
            case MPS1_MSG_DATA_CHUNK -> decodeDataChunk(raw, bb);
            default -> throw new IllegalArgumentException("MPS1 unknown msg_type: " + msgType);
        };
    }

    private static Offer decodeOffer(byte[] raw, ByteBuffer bb) {
        if (raw.length < MPS1_OFFER_FIXED_BYTES) {
            throw new IllegalArgumentException("MPS1 OFFER truncated: " + raw.length);
        }
        int nonce = bb.getInt(8);
        int mcCode = bb.getInt(12);
        int bmodAbi = bb.getInt(16);
        long reqHash = bb.getLong(20);
        long canonHash = bb.getLong(28);
        long regDigest = bb.getLong(36);
        long sdkHash = bb.getLong(44);
        long jsonLen = Integer.toUnsignedLong(bb.getInt(52));
        if (jsonLen < 2L || jsonLen > MPS1_MAX_MANIFEST_JSON_BYTES) {
            throw new IllegalArgumentException("MPS1 OFFER json_len out of range: " + jsonLen);
        }
        if ((long) MPS1_OFFER_FIXED_BYTES + jsonLen != raw.length) {
            throw new IllegalArgumentException("MPS1 OFFER length mismatch: json_len=" + jsonLen + " frame=" + raw.length);
        }
        int len = (int) jsonLen;
        if (containsNulByte(raw, MPS1_OFFER_FIXED_BYTES, len)) {
            throw new IllegalArgumentException("MPS1 OFFER manifest_json contains NUL byte");
        }
        String json = decodeUtf8Strict(raw, MPS1_OFFER_FIXED_BYTES, len, "MPS1 OFFER manifest_json");
        OfferManifest manifest = parseManifestJson(json);
        return new Offer(nonce, mcCode, bmodAbi, reqHash, canonHash, regDigest, sdkHash, json, manifest);
    }

    private static Hello decodeHello(byte[] raw, ByteBuffer bb) {
        if (raw.length < MPS1_HELLO_FIXED_BYTES) {
            throw new IllegalArgumentException("MPS1 HELLO truncated: " + raw.length);
        }
        int nonce = bb.getInt(8);
        int mcCode = bb.getInt(12);
        int bmodAbi = bb.getInt(16);
        int clientFlags = bb.getInt(20);
        if ((clientFlags & ~HELLO_FLAGS_MASK) != 0) {
            throw new IllegalArgumentException("MPS1 HELLO unknown client_flags: 0x" + Integer.toHexString(clientFlags));
        }
        int targetLen = Byte.toUnsignedInt(bb.get(24));
        if (targetLen == 0 || MPS1_HELLO_FIXED_BYTES + targetLen != raw.length) {
            throw new IllegalArgumentException("MPS1 HELLO length mismatch: target_len=" + targetLen + " frame=" + raw.length);
        }
        String target = decodeUtf8Strict(raw, MPS1_HELLO_FIXED_BYTES, targetLen, "MPS1 HELLO target");
        if (hasControlChar(target)) {
            throw new IllegalArgumentException("MPS1 HELLO target contains control characters");
        }
        return new Hello(nonce, mcCode, bmodAbi, clientFlags, target);
    }

    private static Progress decodeProgress(byte[] raw, ByteBuffer bb) {
        if (raw.length != MPS1_PROGRESS_BYTES) {
            throw new IllegalArgumentException("MPS1 PROGRESS wrong length: " + raw.length);
        }
        int nonce = bb.getInt(8);
        int phase = Byte.toUnsignedInt(bb.get(12));
        int pct = Byte.toUnsignedInt(bb.get(13));
        if (phase < PHASE_PROMPT || phase > PHASE_COMPILING) {
            throw new IllegalArgumentException("MPS1 PROGRESS invalid phase: " + phase);
        }
        if (pct > 100) {
            throw new IllegalArgumentException("MPS1 PROGRESS invalid pct: " + pct);
        }
        return new Progress(nonce, phase, pct);
    }

    private static Ready decodeReady(byte[] raw, ByteBuffer bb) {
        if (raw.length != MPS1_READY_BYTES) {
            throw new IllegalArgumentException("MPS1 READY wrong length: " + raw.length);
        }
        return new Ready(bb.getInt(8), bb.getLong(12), bb.getLong(20), bb.getLong(28));
    }

    private static Decline decodeDecline(byte[] raw, ByteBuffer bb) {
        if (raw.length < MPS1_DECLINE_FIXED_BYTES) {
            throw new IllegalArgumentException("MPS1 DECLINE truncated: " + raw.length);
        }
        int nonce = bb.getInt(8);
        int reason = Short.toUnsignedInt(bb.getShort(12));
        int msgLen = Short.toUnsignedInt(bb.getShort(14));
        if (reason < DECLINE_USER_CANCEL || reason > DECLINE_INCOMPATIBLE) {
            throw new IllegalArgumentException("MPS1 DECLINE invalid reason_code: " + reason);
        }
        if (msgLen > MPS1_MAX_DECLINE_MSG_BYTES || MPS1_DECLINE_FIXED_BYTES + msgLen != raw.length) {
            throw new IllegalArgumentException("MPS1 DECLINE length mismatch: msg_len=" + msgLen + " frame=" + raw.length);
        }
        String msg = msgLen == 0 ? "" : decodeUtf8Strict(raw, MPS1_DECLINE_FIXED_BYTES, msgLen, "MPS1 DECLINE msg");
        if (hasControlChar(msg)) {
            throw new IllegalArgumentException("MPS1 DECLINE msg contains control characters");
        }
        return new Decline(nonce, reason, msg);
    }

    private static DataReq decodeDataReq(byte[] raw, ByteBuffer bb) {
        if (raw.length != MPS1_DATA_REQ_BYTES) {
            throw new IllegalArgumentException("MPS1 DATA_REQ wrong length: " + raw.length);
        }
        int nonce = bb.getInt(8);
        int entryIdx = Short.toUnsignedInt(bb.getShort(12));
        long offset = Integer.toUnsignedLong(bb.getInt(14));
        if (entryIdx >= MPS1_MAX_ENTRIES) {
            throw new IllegalArgumentException("MPS1 DATA_REQ entry_idx out of range: " + entryIdx);
        }
        if (offset >= MPS1_MAX_DATA_ENTRY_BYTES) {
            throw new IllegalArgumentException("MPS1 DATA_REQ offset out of range: " + offset);
        }
        return new DataReq(nonce, entryIdx, (int) offset);
    }

    private static DataChunk decodeDataChunk(byte[] raw, ByteBuffer bb) {
        if (raw.length < MPS1_DATA_CHUNK_FIXED_BYTES) {
            throw new IllegalArgumentException("MPS1 DATA_CHUNK truncated: " + raw.length);
        }
        int nonce = bb.getInt(8);
        int entryIdx = Short.toUnsignedInt(bb.getShort(12));
        long offset = Integer.toUnsignedLong(bb.getInt(14));
        long totalSize = Integer.toUnsignedLong(bb.getInt(18));
        long chunkLen = Integer.toUnsignedLong(bb.getInt(22));
        if (entryIdx >= MPS1_MAX_ENTRIES) {
            throw new IllegalArgumentException("MPS1 DATA_CHUNK entry_idx out of range: " + entryIdx);
        }
        if (totalSize < 1L || totalSize > MPS1_MAX_DATA_ENTRY_BYTES) {
            throw new IllegalArgumentException("MPS1 DATA_CHUNK total_size out of range: " + totalSize);
        }
        if (offset > totalSize) {
            throw new IllegalArgumentException("MPS1 DATA_CHUNK offset exceeds total_size");
        }
        if (chunkLen > MPS1_MAX_DATA_CHUNK_BYTES || chunkLen > totalSize - offset) {
            throw new IllegalArgumentException("MPS1 DATA_CHUNK chunk_len out of range: " + chunkLen);
        }
        if ((long) MPS1_DATA_CHUNK_FIXED_BYTES + chunkLen != raw.length) {
            throw new IllegalArgumentException("MPS1 DATA_CHUNK length mismatch: chunk_len=" + chunkLen + " frame=" + raw.length);
        }
        int len = (int) chunkLen;
        byte[] slice = len == 0 ? EMPTY_BYTES : Arrays.copyOfRange(raw, MPS1_DATA_CHUNK_FIXED_BYTES, MPS1_DATA_CHUNK_FIXED_BYTES + len);
        return new DataChunk(nonce, entryIdx, (int) offset, (int) totalSize, slice);
    }

    // --- OFFER manifest JSON parse / validate / encode ---

    /**
     * Returns {@code true} if a JSON object key represents a URL, URI, mirror, endpoint, or
     * registry location (case-insensitive).
     */
    public static boolean isForbiddenUrlKey(String key) {
        if (key == null) {
            return true;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        return lower.contains("url")
            || lower.contains("registry")
            || "uri".equals(lower)
            || "uris".equals(lower)
            || "href".equals(lower)
            || "endpoint".equals(lower)
            || "endpoints".equals(lower)
            || "mirror".equals(lower)
            || "mirrors".equals(lower)
            || "download".equals(lower)
            || "origin".equals(lower)
            || "host".equals(lower);
    }

    /** Validates a mod/pack ID against {@code [a-z][a-z0-9_-]{1,62}}. */
    public static boolean isValidModId(String id) {
        if (id == null || id.length() < 2 || id.length() > 63) {
            return false;
        }
        char first = id.charAt(0);
        if (first < 'a' || first > 'z') {
            return false;
        }
        for (int i = 1; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /** Validates a strict SemVer 2.0.0 string in linear time (bounded to 64 chars). */
    public static boolean isValidSemVer(String v) {
        if (v == null || v.isEmpty() || v.length() > MPS1_MAX_SEMVER_CHARS) {
            return false;
        }
        int plus = v.indexOf('+');
        String beforeBuild = plus >= 0 ? v.substring(0, plus) : v;
        if (plus >= 0) {
            String build = v.substring(plus + 1);
            if (!isValidSemVerIdentList(build, false)) {
                return false;
            }
        }
        int dash = beforeBuild.indexOf('-');
        String core = dash >= 0 ? beforeBuild.substring(0, dash) : beforeBuild;
        if (dash >= 0) {
            String pre = beforeBuild.substring(dash + 1);
            if (!isValidSemVerIdentList(pre, true)) {
                return false;
            }
        }
        int d1 = core.indexOf('.');
        if (d1 <= 0) {
            return false;
        }
        int d2 = core.indexOf('.', d1 + 1);
        if (d2 <= d1 + 1 || d2 >= core.length() - 1) {
            return false;
        }
        return isValidSemVerNumeric(core, 0, d1)
            && isValidSemVerNumeric(core, d1 + 1, d2)
            && isValidSemVerNumeric(core, d2 + 1, core.length());
    }

    private static boolean isValidSemVerNumeric(String s, int start, int end) {
        int len = end - start;
        if (len <= 0) {
            return false;
        }
        if (len > 1 && s.charAt(start) == '0') {
            return false;
        }
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidSemVerIdentList(String s, boolean forbidNumericLeadingZero) {
        if (s.isEmpty()) {
            return false;
        }
        int start = 0;
        int n = s.length();
        while (true) {
            int dot = s.indexOf('.', start);
            int end = dot >= 0 ? dot : n;
            if (end <= start) {
                return false;
            }
            boolean allDigits = true;
            for (int i = start; i < end; i++) {
                char c = s.charAt(i);
                boolean digit = c >= '0' && c <= '9';
                boolean alpha = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '-';
                if (!digit && !alpha) {
                    return false;
                }
                if (!digit) {
                    allDigits = false;
                }
            }
            if (forbidNumericLeadingZero && allDigits && end - start > 1 && s.charAt(start) == '0') {
                return false;
            }
            if (dot < 0) {
                return true;
            }
            start = dot + 1;
        }
    }

    private static boolean isHexOfLength(String s, int exactLen) {
        if (s == null || s.length() != exactLen) {
            return false;
        }
        for (int i = 0; i < exactLen; i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /**
     * Parses and strictly validates an {@code MPS1} {@code OFFER.manifest_json} document.
     *
     * @throws IllegalArgumentException on invalid JSON, forbidden URL/registry keys, unknown keys,
     *                                  duplicate keys, or out-of-range fields.
     */
    public static OfferManifest parseManifestJson(String json) {
        if (json == null || json.isEmpty()) {
            throw new IllegalArgumentException("Manifest JSON is empty");
        }
        if (json.length() > MPS1_MAX_MANIFEST_JSON_BYTES
            || (json.length() > MPS1_MAX_MANIFEST_JSON_BYTES / 3
                && encodeUtf8Strict(json, "Manifest JSON").length > MPS1_MAX_MANIFEST_JSON_BYTES)) {
            throw new IllegalArgumentException("Manifest JSON exceeds " + MPS1_MAX_MANIFEST_JSON_BYTES + " bytes");
        }
        if (json.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Manifest JSON contains NUL");
        }
        JsonParser parser = new JsonParser(json);
        Object rootObj = parser.parseRoot();
        if (!(rootObj instanceof Map<?, ?> root)) {
            throw new IllegalArgumentException("Manifest JSON root must be an object");
        }
        for (Object k : root.keySet()) {
            String key = (String) k;
            if (!"schema".equals(key)
                && !"server_name".equals(key)
                && !"pack_id".equals(key)
                && !"pack_version".equals(key)
                && !"entries".equals(key)) {
                throw new IllegalArgumentException("Unknown manifest root key: " + key);
            }
        }
        long schema = requireLong(root, "schema");
        if (schema != MPS1_MANIFEST_SCHEMA) {
            throw new IllegalArgumentException("Unsupported manifest schema: " + schema);
        }
        String serverName = optionalString(root, "server_name");
        if (serverName.length() > MPS1_MAX_SERVER_NAME_CHARS || hasControlChar(serverName)) {
            throw new IllegalArgumentException("Invalid manifest server_name");
        }
        String packId = optionalString(root, "pack_id");
        if (!packId.isEmpty() && !isValidModId(packId)) {
            throw new IllegalArgumentException("Invalid manifest pack_id: " + packId);
        }
        String packVersion = optionalString(root, "pack_version");
        if (!packVersion.isEmpty() && !isValidSemVer(packVersion)) {
            throw new IllegalArgumentException("Invalid manifest pack_version: " + packVersion);
        }
        Object rawEntries = root.get("entries");
        if (!(rawEntries instanceof List<?> list)) {
            throw new IllegalArgumentException("Manifest entries must be an array");
        }
        if (list.size() > MPS1_MAX_ENTRIES) {
            throw new IllegalArgumentException("Manifest entries exceed " + MPS1_MAX_ENTRIES);
        }
        List<ManifestEntry> entries = new ArrayList<>(list.size());
        Set<String> seenIds = new HashSet<>(list.size() * 2 + 1);
        long totalDataBytes = 0L;
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (!(item instanceof Map<?, ?> em)) {
                throw new IllegalArgumentException("Manifest entry " + i + " must be an object");
            }
            String kind = requireString(em, "kind");
            String id = requireString(em, "id");
            if (!isValidModId(id)) {
                throw new IllegalArgumentException("Manifest entry " + i + " has invalid id");
            }
            if (!seenIds.add(id)) {
                throw new IllegalArgumentException("Manifest contains duplicate entry id: " + id);
            }
            String version = requireString(em, "version");
            if (!isValidSemVer(version)) {
                throw new IllegalArgumentException("Manifest entry '" + id + "' has invalid SemVer version");
            }
            switch (kind) {
                case ENTRY_KIND_REGISTRY -> {
                    for (Object k : em.keySet()) {
                        String key = (String) k;
                        if (!"kind".equals(key) && !"id".equals(key) && !"version".equals(key) && !"target_blake3".equals(key)) {
                            throw new IllegalArgumentException("Unknown registry entry key: " + key);
                        }
                    }
                    Map<String, String> targets = Map.of();
                    if (em.containsKey("target_blake3")) {
                        Object rawTargets = em.get("target_blake3");
                        if (!(rawTargets instanceof Map<?, ?> tm)) {
                            throw new IllegalArgumentException("target_blake3 must be an object");
                        }
                        if (tm.size() > MPS1_MAX_TARGETS_PER_ENTRY) {
                            throw new IllegalArgumentException("target_blake3 exceeds " + MPS1_MAX_TARGETS_PER_ENTRY + " entries");
                        }
                        LinkedHashMap<String, String> copy = new LinkedHashMap<>(tm.size() * 2 + 1);
                        for (Map.Entry<?, ?> te : tm.entrySet()) {
                            String tk = (String) te.getKey();
                            if (!isValidModId(tk)) {
                                throw new IllegalArgumentException("Invalid target_blake3 key: " + tk);
                            }
                            if (!(te.getValue() instanceof String tv) || !isHexOfLength(tv, 64)) {
                                throw new IllegalArgumentException("Invalid target_blake3 digest for " + tk);
                            }
                            copy.put(tk, tv.toLowerCase(Locale.ROOT));
                        }
                        targets = copy;
                    }
                    entries.add(ManifestEntry.registry(id, version, targets));
                }
                case ENTRY_KIND_DATA_ONLY -> {
                    for (Object k : em.keySet()) {
                        String key = (String) k;
                        if (!"kind".equals(key) && !"id".equals(key) && !"version".equals(key)
                            && !"blake3".equals(key) && !"size".equals(key)) {
                            throw new IllegalArgumentException("Unknown data_only entry key: " + key);
                        }
                    }
                    String blake3 = requireString(em, "blake3");
                    if (!isHexOfLength(blake3, 64)) {
                        throw new IllegalArgumentException("Invalid data_only blake3 for '" + id + "'");
                    }
                    long size = requireLong(em, "size");
                    if (size < 1L || size > MPS1_MAX_DATA_ENTRY_BYTES) {
                        throw new IllegalArgumentException("data_only size out of range for '" + id + "': " + size);
                    }
                    if (size > MPS1_MAX_DATA_TOTAL_BYTES - totalDataBytes) {
                        throw new IllegalArgumentException("Total data_only size exceeds " + MPS1_MAX_DATA_TOTAL_BYTES + " bytes");
                    }
                    totalDataBytes += size;
                    entries.add(ManifestEntry.dataOnly(id, version, blake3.toLowerCase(Locale.ROOT), (int) size));
                }
                case ENTRY_KIND_UNLISTED_BINARY -> {
                    for (Object k : em.keySet()) {
                        String key = (String) k;
                        if (!"kind".equals(key) && !"id".equals(key) && !"version".equals(key)
                            && !"required_pack_hash".equals(key)) {
                            throw new IllegalArgumentException("Unknown unlisted_binary entry key: " + key);
                        }
                    }
                    String reqHash = requireString(em, "required_pack_hash");
                    if (!isHexOfLength(reqHash, 16)) {
                        throw new IllegalArgumentException("Invalid unlisted_binary required_pack_hash for '" + id + "'");
                    }
                    entries.add(ManifestEntry.unlistedBinary(id, version, reqHash.toLowerCase(Locale.ROOT)));
                }
                default -> throw new IllegalArgumentException("Unsupported manifest entry kind: " + kind);
            }
        }
        return new OfferManifest((int) schema, serverName, packId, packVersion, entries);
    }

    /** Serializes and validates an {@link OfferManifest} to compact UTF-8 JSON. */
    public static String encodeManifestJson(OfferManifest manifest) {
        Objects.requireNonNull(manifest, "manifest");
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"schema\":").append(manifest.schema());
        if (!manifest.serverName().isEmpty()) {
            sb.append(",\"server_name\":");
            appendJsonString(sb, manifest.serverName());
        }
        if (!manifest.packId().isEmpty()) {
            sb.append(",\"pack_id\":");
            appendJsonString(sb, manifest.packId());
        }
        if (!manifest.packVersion().isEmpty()) {
            sb.append(",\"pack_version\":");
            appendJsonString(sb, manifest.packVersion());
        }
        sb.append(",\"entries\":[");
        List<ManifestEntry> entries = manifest.entries();
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            ManifestEntry e = entries.get(i);
            sb.append("{\"kind\":");
            appendJsonString(sb, e.kind());
            sb.append(",\"id\":");
            appendJsonString(sb, e.id());
            sb.append(",\"version\":");
            appendJsonString(sb, e.version());
            switch (e.kind()) {
                case ENTRY_KIND_REGISTRY -> {
                    if (!e.targetBlake3().isEmpty()) {
                        sb.append(",\"target_blake3\":{");
                        boolean first = true;
                        for (Map.Entry<String, String> te : e.targetBlake3().entrySet()) {
                            if (!first) {
                                sb.append(',');
                            }
                            first = false;
                            appendJsonString(sb, te.getKey());
                            sb.append(':');
                            appendJsonString(sb, te.getValue());
                        }
                        sb.append('}');
                    }
                }
                case ENTRY_KIND_DATA_ONLY -> {
                    sb.append(",\"blake3\":");
                    appendJsonString(sb, e.blake3());
                    sb.append(",\"size\":").append(e.size());
                }
                case ENTRY_KIND_UNLISTED_BINARY -> {
                    sb.append(",\"required_pack_hash\":");
                    appendJsonString(sb, e.requiredPackHash());
                }
                default -> throw new IllegalArgumentException("Unsupported manifest entry kind: " + e.kind());
            }
            sb.append('}');
        }
        sb.append("]}");
        String out = sb.toString();
        byte[] utf8 = encodeUtf8Strict(out, "manifest JSON");
        if (utf8.length > MPS1_MAX_MANIFEST_JSON_BYTES) {
            throw new IllegalArgumentException("Manifest JSON exceeds " + MPS1_MAX_MANIFEST_JSON_BYTES + " bytes");
        }
        parseManifestJson(out);
        return out;
    }

    private static void appendJsonString(StringBuilder sb, String s) {
        if (s == null) {
            throw new IllegalArgumentException("Manifest JSON string value is null");
        }
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException("Manifest JSON string contains control character");
            }
            if (c == '"' || c == '\\') {
                sb.append('\\');
            }
            sb.append(c);
        }
        sb.append('"');
    }

    private static String requireString(Map<?, ?> map, String key) {
        Object v = map.get(key);
        if (!(v instanceof String s)) {
            throw new IllegalArgumentException("Manifest missing or non-string field: " + key);
        }
        return s;
    }

    private static String optionalString(Map<?, ?> map, String key) {
        if (!map.containsKey(key)) {
            return "";
        }
        Object v = map.get(key);
        if (!(v instanceof String s)) {
            throw new IllegalArgumentException("Manifest field must be a string: " + key);
        }
        return s;
    }

    private static long requireLong(Map<?, ?> map, String key) {
        Object v = map.get(key);
        if (!(v instanceof Long n)) {
            throw new IllegalArgumentException("Manifest missing or non-integer field: " + key);
        }
        return n.longValue();
    }

    // --- MCS1 encode / decode ---

    /** Encodes an S2C {@code MCS1} {@code SNAPSHOT} or {@code DELTA} frame. */
    public static byte[] encodeMcs1(int msgType, int flags, int gen, List<Mcs1Entry> sets, List<String> unsets) {
        int maxFrame = mcs1MaxFrameBytes(msgType);
        if ((flags & ~MCS1_CFG_FLAG_FIRE_RELOAD) != 0) {
            throw new IllegalArgumentException("MCS1 unknown flags: 0x" + Integer.toHexString(flags));
        }
        List<Mcs1Entry> setList = sets != null ? sets : List.of();
        List<String> unsetList = unsets != null ? unsets : List.of();
        if (setList.size() > MCS1_CFG_MAX_KEYS || unsetList.size() > MCS1_CFG_MAX_KEYS) {
            throw new IllegalArgumentException("MCS1 key count exceeds " + MCS1_CFG_MAX_KEYS);
        }
        byte[][] setKeys = new byte[setList.size()][];
        byte[][] setVals = new byte[setList.size()][];
        byte[][] unsetKeys = new byte[unsetList.size()][];
        long totalFrame = MCS1_CFG_HEADER_BYTES;
        long totalUtf8 = 0L;
        for (int i = 0; i < setList.size(); i++) {
            Mcs1Entry e = setList.get(i);
            if (e == null) {
                throw new IllegalArgumentException("MCS1 set entry is null");
            }
            validateMcs1KeyString(e.key());
            validateMcs1ValString(e.value());
            byte[] kb = encodeUtf8Strict(e.key(), "MCS1 key");
            byte[] vb = e.value().isEmpty() ? EMPTY_BYTES : encodeUtf8Strict(e.value(), "MCS1 value");
            if (kb.length < 1 || kb.length > MCS1_CFG_MAX_KEY_BYTES) {
                throw new IllegalArgumentException("MCS1 key byte length out of range: " + kb.length);
            }
            if (vb.length > MCS1_CFG_MAX_VAL_BYTES) {
                throw new IllegalArgumentException("MCS1 value byte length out of range: " + vb.length);
            }
            totalUtf8 += (long) kb.length + vb.length;
            totalFrame += 4L + kb.length + vb.length;
            if (totalUtf8 > MCS1_CFG_MAX_TOTAL_UTF8_BYTES || totalFrame > maxFrame) {
                throw new IllegalArgumentException("MCS1 frame exceeds " + maxFrame + " bytes");
            }
            setKeys[i] = kb;
            setVals[i] = vb;
        }
        for (int i = 0; i < unsetList.size(); i++) {
            String k = unsetList.get(i);
            if (k == null) {
                throw new IllegalArgumentException("MCS1 unset key is null");
            }
            validateMcs1KeyString(k);
            byte[] kb = encodeUtf8Strict(k, "MCS1 unset key");
            if (kb.length < 1 || kb.length > MCS1_CFG_MAX_KEY_BYTES) {
                throw new IllegalArgumentException("MCS1 unset key byte length out of range: " + kb.length);
            }
            totalUtf8 += kb.length;
            totalFrame += 2L + kb.length;
            if (totalUtf8 > MCS1_CFG_MAX_TOTAL_UTF8_BYTES || totalFrame > maxFrame) {
                throw new IllegalArgumentException("MCS1 frame exceeds " + maxFrame + " bytes");
            }
            unsetKeys[i] = kb;
        }
        byte[] out = new byte[(int) totalFrame];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0, MCS1_CFG_MAGIC);
        bb.putShort(4, (short) MCS1_CFG_PROTO_VER);
        bb.put(6, (byte) msgType);
        bb.put(7, (byte) flags);
        bb.putInt(8, gen);
        bb.putShort(12, (short) setList.size());
        bb.putShort(14, (short) unsetList.size());
        int pos = MCS1_CFG_HEADER_BYTES;
        for (int i = 0; i < setKeys.length; i++) {
            byte[] kb = setKeys[i];
            byte[] vb = setVals[i];
            bb.putShort(pos, (short) kb.length);
            bb.putShort(pos + 2, (short) vb.length);
            pos += 4;
            System.arraycopy(kb, 0, out, pos, kb.length);
            pos += kb.length;
            if (vb.length > 0) {
                System.arraycopy(vb, 0, out, pos, vb.length);
                pos += vb.length;
            }
        }
        for (int i = 0; i < unsetKeys.length; i++) {
            byte[] kb = unsetKeys[i];
            bb.putShort(pos, (short) kb.length);
            pos += 2;
            System.arraycopy(kb, 0, out, pos, kb.length);
            pos += kb.length;
        }
        return out;
    }

    /**
     * Decodes and strictly validates an S2C {@code MCS1} frame.
     *
     * @throws IllegalArgumentException if the frame is null, malformed, oversized, or out of bounds.
     */
    public static Mcs1Frame decodeMcs1(byte[] raw) {
        if (raw == null || raw.length < MCS1_CFG_HEADER_BYTES) {
            throw new IllegalArgumentException("MCS1 frame truncated");
        }
        if (raw.length > MCS1_CFG_MAX_SNAPSHOT_BYTES) {
            throw new IllegalArgumentException("MCS1 frame exceeds " + MCS1_CFG_MAX_SNAPSHOT_BYTES + " bytes: " + raw.length);
        }
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        int magic = bb.getInt(0);
        if (magic != MCS1_CFG_MAGIC) {
            throw new IllegalArgumentException("MCS1 bad magic: 0x" + Integer.toHexString(magic));
        }
        int ver = Short.toUnsignedInt(bb.getShort(4));
        if (ver != MCS1_CFG_PROTO_VER) {
            throw new IllegalArgumentException("MCS1 unsupported proto_ver: " + ver);
        }
        int msgType = Byte.toUnsignedInt(bb.get(6));
        int maxFrame = mcs1MaxFrameBytes(msgType);
        if (raw.length > maxFrame) {
            throw new IllegalArgumentException("MCS1 msg_type " + msgType + " exceeds " + maxFrame + " bytes: " + raw.length);
        }
        int flags = Byte.toUnsignedInt(bb.get(7));
        if ((flags & ~MCS1_CFG_FLAG_FIRE_RELOAD) != 0) {
            throw new IllegalArgumentException("MCS1 unknown flags: 0x" + Integer.toHexString(flags));
        }
        int gen = bb.getInt(8);
        int setCount = Short.toUnsignedInt(bb.getShort(12));
        int unsetCount = Short.toUnsignedInt(bb.getShort(14));
        if (setCount > MCS1_CFG_MAX_KEYS || unsetCount > MCS1_CFG_MAX_KEYS) {
            throw new IllegalArgumentException("MCS1 key count exceeds " + MCS1_CFG_MAX_KEYS);
        }
        // Each set record needs at least 4 B header + 1 B key; each unset needs 2 B header + 1 B key.
        long minBody = setCount * 5L + unsetCount * 3L;
        if (minBody > raw.length - MCS1_CFG_HEADER_BYTES) {
            throw new IllegalArgumentException("MCS1 frame truncated for declared record counts");
        }
        List<Mcs1Entry> sets = new ArrayList<>(setCount);
        List<String> unsets = new ArrayList<>(unsetCount);
        int pos = MCS1_CFG_HEADER_BYTES;
        long totalUtf8 = 0L;
        for (int i = 0; i < setCount; i++) {
            if (raw.length - pos < 4) {
                throw new IllegalArgumentException("MCS1 set record truncated at " + i);
            }
            int klen = Short.toUnsignedInt(bb.getShort(pos));
            int vlen = Short.toUnsignedInt(bb.getShort(pos + 2));
            pos += 4;
            if (klen < 1 || klen > MCS1_CFG_MAX_KEY_BYTES) {
                throw new IllegalArgumentException("MCS1 set klen out of range: " + klen);
            }
            if (vlen > MCS1_CFG_MAX_VAL_BYTES) {
                throw new IllegalArgumentException("MCS1 set vlen out of range: " + vlen);
            }
            if ((long) klen + vlen > raw.length - pos) {
                throw new IllegalArgumentException("MCS1 set payload truncated at " + i);
            }
            totalUtf8 += (long) klen + vlen;
            if (totalUtf8 > MCS1_CFG_MAX_TOTAL_UTF8_BYTES) {
                throw new IllegalArgumentException("MCS1 total UTF-8 bytes exceed " + MCS1_CFG_MAX_TOTAL_UTF8_BYTES);
            }
            String key = decodeUtf8Strict(raw, pos, klen, "MCS1 key");
            pos += klen;
            String val = vlen == 0 ? "" : decodeUtf8Strict(raw, pos, vlen, "MCS1 value");
            pos += vlen;
            validateMcs1KeyString(key);
            validateMcs1ValString(val);
            sets.add(new Mcs1Entry(key, val));
        }
        for (int i = 0; i < unsetCount; i++) {
            if (raw.length - pos < 2) {
                throw new IllegalArgumentException("MCS1 unset record truncated at " + i);
            }
            int klen = Short.toUnsignedInt(bb.getShort(pos));
            pos += 2;
            if (klen < 1 || klen > MCS1_CFG_MAX_KEY_BYTES) {
                throw new IllegalArgumentException("MCS1 unset klen out of range: " + klen);
            }
            if (klen > raw.length - pos) {
                throw new IllegalArgumentException("MCS1 unset key truncated at " + i);
            }
            totalUtf8 += klen;
            if (totalUtf8 > MCS1_CFG_MAX_TOTAL_UTF8_BYTES) {
                throw new IllegalArgumentException("MCS1 total UTF-8 bytes exceed " + MCS1_CFG_MAX_TOTAL_UTF8_BYTES);
            }
            String key = decodeUtf8Strict(raw, pos, klen, "MCS1 unset key");
            pos += klen;
            validateMcs1KeyString(key);
            unsets.add(key);
        }
        if (pos != raw.length) {
            throw new IllegalArgumentException("MCS1 trailing bytes: " + (raw.length - pos));
        }
        return new Mcs1Frame(msgType, flags, gen, sets, unsets);
    }

    private static int mcs1MaxFrameBytes(int msgType) {
        return switch (msgType) {
            case MCS1_CFG_MSG_SNAPSHOT -> MCS1_CFG_MAX_SNAPSHOT_BYTES;
            case MCS1_CFG_MSG_DELTA -> MCS1_CFG_MAX_DELTA_BYTES;
            default -> throw new IllegalArgumentException("MCS1 unknown msg_type: " + msgType);
        };
    }

    private static void validateMcs1KeyString(String key) {
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c == '\0' || c == '\r' || c == '\n') {
                throw new IllegalArgumentException("MCS1 key contains forbidden NUL/CR/LF");
            }
        }
    }

    private static void validateMcs1ValString(String val) {
        if (val.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("MCS1 value contains forbidden NUL");
        }
    }

    // --- MXR1 encode / decode ---

    /** Clamps a client-requested X-Ray subscription radius to the server's {@code 8..48} bound. */
    public static int clampServerRadius(int radius) {
        return Math.clamp(radius, MXR1_MIN_RADIUS, MXR1_MAX_SERVER_RADIUS);
    }

    /** Encodes a C2S {@code MXR1} {@code SUBSCRIBE} frame (12 B). */
    public static byte[] encodeXraySubscribe(boolean enabled, int radius, int domainMask) {
        if (radius < 0 || radius > 0xFFFF) {
            throw new IllegalArgumentException("MXR1 SUBSCRIBE radius out of u16 range: " + radius);
        }
        if ((domainMask & ~MXR1_DOMAIN_MASK_ALL) != 0) {
            throw new IllegalArgumentException("MXR1 SUBSCRIBE invalid domain_mask: 0x" + Integer.toHexString(domainMask));
        }
        byte[] out = new byte[MXR1_SUBSCRIBE_BYTES];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0, MXR1_MAGIC);
        bb.putShort(4, (short) MXR1_PROTO_VER);
        bb.put(6, (byte) MXR1_MSG_SUBSCRIBE);
        bb.put(7, (byte) (enabled ? 1 : 0));
        bb.putShort(8, (short) radius);
        bb.putShort(10, (short) domainMask);
        return out;
    }

    /** Encodes an S2C {@code MXR1} {@code SNAPSHOT} frame (max 32,792 B). */
    public static byte[] encodeXraySnapshot(long serverTick, int dim, List<XrayPort> ports, List<XrayEdge> edges) {
        List<XrayPort> portList = ports != null ? ports : List.of();
        List<XrayEdge> edgeList = edges != null ? edges : List.of();
        if (portList.size() > MXR1_MAX_PORTS) {
            throw new IllegalArgumentException("MXR1 SNAPSHOT port_count exceeds " + MXR1_MAX_PORTS);
        }
        if (edgeList.size() > MXR1_MAX_EDGES) {
            throw new IllegalArgumentException("MXR1 SNAPSHOT edge_count exceeds " + MXR1_MAX_EDGES);
        }
        int total = MXR1_SNAPSHOT_HEADER_BYTES
            + portList.size() * MXR1_PORT_RECORD_BYTES
            + edgeList.size() * MXR1_EDGE_RECORD_BYTES;
        byte[] out = new byte[total];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0, MXR1_MAGIC);
        bb.putShort(4, (short) MXR1_PROTO_VER);
        bb.put(6, (byte) MXR1_MSG_SNAPSHOT);
        bb.put(7, (byte) 0);
        bb.putLong(8, serverTick);
        bb.putInt(16, dim);
        bb.putShort(20, (short) portList.size());
        bb.putShort(22, (short) edgeList.size());
        int pos = MXR1_SNAPSHOT_HEADER_BYTES;
        for (int i = 0; i < portList.size(); i++) {
            XrayPort p = portList.get(i);
            if (p == null) {
                throw new IllegalArgumentException("MXR1 port record is null");
            }
            validateXrayPort(p.face(), p.domain(), p.state(), p.flags(), p.fillPermille(), p.ownerSlot());
            bb.putInt(pos, p.x());
            bb.putInt(pos + 4, p.y());
            bb.putInt(pos + 8, p.z());
            bb.put(pos + 12, (byte) p.face());
            bb.put(pos + 13, (byte) p.domain());
            bb.put(pos + 14, (byte) p.state());
            bb.put(pos + 15, (byte) p.flags());
            bb.putShort(pos + 16, (short) p.fillPermille());
            bb.putShort(pos + 18, (short) p.ownerSlot());
            bb.putInt(pos + 20, p.inRatePerS());
            bb.putInt(pos + 24, p.outRatePerS());
            bb.putInt(pos + 28, p.resHashLo());
            pos += MXR1_PORT_RECORD_BYTES;
        }
        for (int i = 0; i < edgeList.size(); i++) {
            XrayEdge e = edgeList.get(i);
            if (e == null) {
                throw new IllegalArgumentException("MXR1 edge record is null");
            }
            validateXrayEdge(e.sface(), e.dface(), e.domain(), e.state());
            bb.putInt(pos, e.sx());
            bb.putInt(pos + 4, e.sy());
            bb.putInt(pos + 8, e.sz());
            bb.putInt(pos + 12, e.dx());
            bb.putInt(pos + 16, e.dy());
            bb.putInt(pos + 20, e.dz());
            bb.put(pos + 24, (byte) e.sface());
            bb.put(pos + 25, (byte) e.dface());
            bb.put(pos + 26, (byte) e.domain());
            bb.put(pos + 27, (byte) e.state());
            bb.putInt(pos + 28, e.ratePerS());
            pos += MXR1_EDGE_RECORD_BYTES;
        }
        return out;
    }

    /** Encodes an S2C {@code MXR1} {@code DENIED} frame (8 B). */
    public static byte[] encodeXrayDenied(int reason) {
        if (reason != MXR1_DENIED_REQUIRES_OP) {
            throw new IllegalArgumentException("MXR1 DENIED invalid reason: " + reason);
        }
        byte[] out = new byte[MXR1_DENIED_BYTES];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0, MXR1_MAGIC);
        bb.putShort(4, (short) MXR1_PROTO_VER);
        bb.put(6, (byte) MXR1_MSG_DENIED);
        bb.put(7, (byte) reason);
        return out;
    }

    /** Decodes and strictly validates an {@code MXR1} frame of either direction. */
    public static Mxr1Message decodeMxr1(byte[] raw) {
        return decodeMxr1Internal(raw, false, false);
    }

    /** Decodes and strictly validates an {@code MXR1} frame, enforcing wire direction. */
    public static Mxr1Message decodeMxr1(byte[] raw, boolean fromClient) {
        return decodeMxr1Internal(raw, true, fromClient);
    }

    private static Mxr1Message decodeMxr1Internal(byte[] raw, boolean checkDir, boolean fromClient) {
        if (raw == null || raw.length < MXR1_DENIED_BYTES) {
            throw new IllegalArgumentException("MXR1 frame truncated");
        }
        int maxFrame = (checkDir && fromClient) ? MXR1_SUBSCRIBE_BYTES : MXR1_MAX_SNAPSHOT_BYTES;
        if (raw.length > maxFrame) {
            throw new IllegalArgumentException("MXR1 frame exceeds " + maxFrame + " bytes: " + raw.length);
        }
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        int magic = bb.getInt(0);
        if (magic != MXR1_MAGIC) {
            throw new IllegalArgumentException("MXR1 bad magic: 0x" + Integer.toHexString(magic));
        }
        int ver = Short.toUnsignedInt(bb.getShort(4));
        if (ver != MXR1_PROTO_VER) {
            throw new IllegalArgumentException("MXR1 unsupported proto_ver: " + ver);
        }
        int msgType = Byte.toUnsignedInt(bb.get(6));
        if (checkDir) {
            boolean isC2s = msgType == MXR1_MSG_SUBSCRIBE;
            boolean isS2c = msgType == MXR1_MSG_SNAPSHOT || msgType == MXR1_MSG_DENIED;
            if ((fromClient && !isC2s) || (!fromClient && !isS2c)) {
                throw new IllegalArgumentException("MXR1 msg_type " + msgType + " disallowed for direction");
            }
        }
        return switch (msgType) {
            case MXR1_MSG_SUBSCRIBE -> {
                if (raw.length != MXR1_SUBSCRIBE_BYTES) {
                    throw new IllegalArgumentException("MXR1 SUBSCRIBE wrong length: " + raw.length);
                }
                int enabled = Byte.toUnsignedInt(bb.get(7));
                if (enabled != 0 && enabled != 1) {
                    throw new IllegalArgumentException("MXR1 SUBSCRIBE invalid enabled byte: " + enabled);
                }
                int radius = Short.toUnsignedInt(bb.getShort(8));
                int domainMask = Short.toUnsignedInt(bb.getShort(10));
                if ((domainMask & ~MXR1_DOMAIN_MASK_ALL) != 0) {
                    throw new IllegalArgumentException("MXR1 SUBSCRIBE invalid domain_mask: 0x" + Integer.toHexString(domainMask));
                }
                yield new XraySubscribe(enabled == 1, radius, domainMask);
            }
            case MXR1_MSG_SNAPSHOT -> {
                if (raw.length < MXR1_SNAPSHOT_HEADER_BYTES) {
                    throw new IllegalArgumentException("MXR1 SNAPSHOT truncated: " + raw.length);
                }
                int flags = Byte.toUnsignedInt(bb.get(7));
                if (flags != 0) {
                    throw new IllegalArgumentException("MXR1 SNAPSHOT non-zero reserved flags: 0x" + Integer.toHexString(flags));
                }
                long serverTick = bb.getLong(8);
                int dim = bb.getInt(16);
                int portCount = Short.toUnsignedInt(bb.getShort(20));
                int edgeCount = Short.toUnsignedInt(bb.getShort(22));
                if (portCount > MXR1_MAX_PORTS || edgeCount > MXR1_MAX_EDGES) {
                    throw new IllegalArgumentException("MXR1 SNAPSHOT counts out of range: ports=" + portCount + " edges=" + edgeCount);
                }
                int expected = MXR1_SNAPSHOT_HEADER_BYTES
                    + portCount * MXR1_PORT_RECORD_BYTES
                    + edgeCount * MXR1_EDGE_RECORD_BYTES;
                if (raw.length != expected) {
                    throw new IllegalArgumentException("MXR1 SNAPSHOT length mismatch: expected=" + expected + " actual=" + raw.length);
                }
                List<XrayPort> ports = new ArrayList<>(portCount);
                int pos = MXR1_SNAPSHOT_HEADER_BYTES;
                for (int i = 0; i < portCount; i++) {
                    int x = bb.getInt(pos);
                    int y = bb.getInt(pos + 4);
                    int z = bb.getInt(pos + 8);
                    int face = Byte.toUnsignedInt(bb.get(pos + 12));
                    int domain = Byte.toUnsignedInt(bb.get(pos + 13));
                    int state = Byte.toUnsignedInt(bb.get(pos + 14));
                    int pflags = Byte.toUnsignedInt(bb.get(pos + 15));
                    int fill = Short.toUnsignedInt(bb.getShort(pos + 16));
                    int owner = Short.toUnsignedInt(bb.getShort(pos + 18));
                    int inRate = bb.getInt(pos + 20);
                    int outRate = bb.getInt(pos + 24);
                    int resLo = bb.getInt(pos + 28);
                    validateXrayPort(face, domain, state, pflags, fill, owner);
                    ports.add(new XrayPort(x, y, z, face, domain, state, pflags, fill, owner, inRate, outRate, resLo));
                    pos += MXR1_PORT_RECORD_BYTES;
                }
                List<XrayEdge> edges = new ArrayList<>(edgeCount);
                for (int i = 0; i < edgeCount; i++) {
                    int sx = bb.getInt(pos);
                    int sy = bb.getInt(pos + 4);
                    int sz = bb.getInt(pos + 8);
                    int dx = bb.getInt(pos + 12);
                    int dy = bb.getInt(pos + 16);
                    int dz = bb.getInt(pos + 20);
                    int sface = Byte.toUnsignedInt(bb.get(pos + 24));
                    int dface = Byte.toUnsignedInt(bb.get(pos + 25));
                    int domain = Byte.toUnsignedInt(bb.get(pos + 26));
                    int state = Byte.toUnsignedInt(bb.get(pos + 27));
                    int rate = bb.getInt(pos + 28);
                    validateXrayEdge(sface, dface, domain, state);
                    edges.add(new XrayEdge(sx, sy, sz, dx, dy, dz, sface, dface, domain, state, rate));
                    pos += MXR1_EDGE_RECORD_BYTES;
                }
                yield new XraySnapshot(serverTick, dim, ports, edges);
            }
            case MXR1_MSG_DENIED -> {
                if (raw.length != MXR1_DENIED_BYTES) {
                    throw new IllegalArgumentException("MXR1 DENIED wrong length: " + raw.length);
                }
                int reason = Byte.toUnsignedInt(bb.get(7));
                if (reason != MXR1_DENIED_REQUIRES_OP) {
                    throw new IllegalArgumentException("MXR1 DENIED invalid reason: " + reason);
                }
                yield new XrayDenied(reason);
            }
            default -> throw new IllegalArgumentException("MXR1 unknown msg_type: " + msgType);
        };
    }

    private static void validateXrayPort(int face, int domain, int state, int flags, int fillPermille, int ownerSlot) {
        if (!isValidFace(face)) {
            throw new IllegalArgumentException("MXR1 port invalid face: " + face);
        }
        if (!isValidDomain(domain)) {
            throw new IllegalArgumentException("MXR1 port invalid domain: " + domain);
        }
        if (state < MXR1_STATE_IDLE || state > MXR1_STATE_QUARANTINED) {
            throw new IllegalArgumentException("MXR1 port invalid state: " + state);
        }
        if ((flags & ~MXR1_PORT_FLAGS_MASK) != 0) {
            throw new IllegalArgumentException("MXR1 port invalid flags: 0x" + Integer.toHexString(flags));
        }
        if (fillPermille < 0 || fillPermille > MXR1_MAX_FILL_PERMILLE) {
            throw new IllegalArgumentException("MXR1 port fill_permille out of range: " + fillPermille);
        }
        if (ownerSlot < 0 || ownerSlot > 0xFFFF) {
            throw new IllegalArgumentException("MXR1 port owner_slot out of range: " + ownerSlot);
        }
    }

    private static void validateXrayEdge(int sface, int dface, int domain, int state) {
        if (!isValidFace(sface) || !isValidFace(dface)) {
            throw new IllegalArgumentException("MXR1 edge invalid face: " + sface + " -> " + dface);
        }
        if (!isValidDomain(domain)) {
            throw new IllegalArgumentException("MXR1 edge invalid domain: " + domain);
        }
        if (state < MXR1_STATE_IDLE || state > MXR1_STATE_QUARANTINED) {
            throw new IllegalArgumentException("MXR1 edge invalid state: " + state);
        }
    }

    private static boolean isValidFace(int face) {
        return (face >= 0 && face <= 5) || face == MXR1_FACE_NONE;
    }

    private static boolean isValidDomain(int domain) {
        return (domain >= 0 && domain <= 3) || domain == MXR1_DOMAIN_CUSTOM;
    }

    // --- Strict UTF-8 and byte helpers ---

    private static String decodeUtf8Strict(byte[] src, int off, int len, String label) {
        CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return dec.decode(ByteBuffer.wrap(src, off, len)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException(label + " is not valid UTF-8", e);
        }
    }

    private static byte[] encodeUtf8Strict(String s, String label) {
        CharsetEncoder enc = StandardCharsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            ByteBuffer bb = enc.encode(CharBuffer.wrap(s));
            byte[] out = new byte[bb.remaining()];
            bb.get(out);
            return out;
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException(label + " contains invalid UTF-16 sequence", e);
        }
    }

    private static boolean containsNulByte(byte[] src, int off, int len) {
        int end = off + len;
        for (int i = off; i < end; i++) {
            if (src[i] == 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasControlChar(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return true;
            }
        }
        return false;
    }

    // --- Minimal strict RFC 8259 JSON parser (bounded depth, no duplicate/URL keys) ---

    private static final class JsonParser {
        private final String s;
        private final int len;
        private int pos;

        JsonParser(String s) {
            this.s = s;
            this.len = s.length();
        }

        Object parseRoot() {
            skipWs();
            Object v = parseValue(0);
            skipWs();
            if (pos != len) {
                throw new IllegalArgumentException("Trailing content in manifest JSON at offset " + pos);
            }
            return v;
        }

        private Object parseValue(int depth) {
            if (depth > MAX_JSON_DEPTH) {
                throw new IllegalArgumentException("Manifest JSON exceeds max nesting depth " + MAX_JSON_DEPTH);
            }
            skipWs();
            if (pos >= len) {
                throw new IllegalArgumentException("Unexpected end of manifest JSON");
            }
            char c = s.charAt(pos);
            return switch (c) {
                case '{' -> parseObject(depth + 1);
                case '[' -> parseArray(depth + 1);
                case '"' -> parseString();
                case 't' -> parseLiteral("true", Boolean.TRUE);
                case 'f' -> parseLiteral("false", Boolean.FALSE);
                case 'n' -> parseLiteral("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield parseNumber();
                    }
                    throw new IllegalArgumentException("Unexpected character in manifest JSON at offset " + pos);
                }
            };
        }

        private Map<String, Object> parseObject(int depth) {
            if (depth > MAX_JSON_DEPTH) {
                throw new IllegalArgumentException("Manifest JSON exceeds max nesting depth " + MAX_JSON_DEPTH);
            }
            pos++; // '{'
            skipWs();
            LinkedHashMap<String, Object> map = new LinkedHashMap<>();
            if (pos < len && s.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                if (pos >= len || s.charAt(pos) != '"') {
                    throw new IllegalArgumentException("Expected JSON object key at offset " + pos);
                }
                String key = parseString();
                if (isForbiddenUrlKey(key)) {
                    throw new IllegalArgumentException("Forbidden URL/registry key in manifest JSON: " + key);
                }
                if (map.containsKey(key)) {
                    throw new IllegalArgumentException("Duplicate key in manifest JSON: " + key);
                }
                if (map.size() >= MAX_JSON_OBJECT_KEYS) {
                    throw new IllegalArgumentException("Manifest JSON object exceeds key limit");
                }
                skipWs();
                if (pos >= len || s.charAt(pos) != ':') {
                    throw new IllegalArgumentException("Expected ':' in manifest JSON at offset " + pos);
                }
                pos++;
                Object val = parseValue(depth);
                map.put(key, val);
                skipWs();
                if (pos >= len) {
                    throw new IllegalArgumentException("Unterminated JSON object");
                }
                char sep = s.charAt(pos++);
                if (sep == '}') {
                    return map;
                }
                if (sep != ',') {
                    throw new IllegalArgumentException("Expected ',' or '}' in manifest JSON at offset " + (pos - 1));
                }
            }
        }

        private List<Object> parseArray(int depth) {
            if (depth > MAX_JSON_DEPTH) {
                throw new IllegalArgumentException("Manifest JSON exceeds max nesting depth " + MAX_JSON_DEPTH);
            }
            pos++; // '['
            skipWs();
            ArrayList<Object> list = new ArrayList<>();
            if (pos < len && s.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                if (list.size() >= MPS1_MAX_ENTRIES) {
                    throw new IllegalArgumentException("Manifest JSON array exceeds " + MPS1_MAX_ENTRIES + " elements");
                }
                list.add(parseValue(depth));
                skipWs();
                if (pos >= len) {
                    throw new IllegalArgumentException("Unterminated JSON array");
                }
                char sep = s.charAt(pos++);
                if (sep == ']') {
                    return list;
                }
                if (sep != ',') {
                    throw new IllegalArgumentException("Expected ',' or ']' in manifest JSON at offset " + (pos - 1));
                }
            }
        }

        private String parseString() {
            pos++; // '"'
            StringBuilder sb = new StringBuilder();
            while (pos < len) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c < 0x20) {
                    throw new IllegalArgumentException("Unescaped control character in manifest JSON string");
                }
                if (c == '\\') {
                    if (pos >= len) {
                        throw new IllegalArgumentException("Unterminated escape in manifest JSON string");
                    }
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            char u = parseHex4();
                            if (u == '\0') {
                                throw new IllegalArgumentException("Escaped NUL in manifest JSON string");
                            }
                            if (Character.isHighSurrogate(u)) {
                                if (pos + 2 > len || s.charAt(pos) != '\\' || s.charAt(pos + 1) != 'u') {
                                    throw new IllegalArgumentException("Lone high surrogate in manifest JSON string");
                                }
                                pos += 2;
                                char lo = parseHex4();
                                if (!Character.isLowSurrogate(lo)) {
                                    throw new IllegalArgumentException("Invalid surrogate pair in manifest JSON string");
                                }
                                sb.append(u).append(lo);
                            } else if (Character.isLowSurrogate(u)) {
                                throw new IllegalArgumentException("Lone low surrogate in manifest JSON string");
                            } else {
                                sb.append(u);
                            }
                        }
                        default -> throw new IllegalArgumentException("Invalid escape in manifest JSON string");
                    }
                } else {
                    if (Character.isHighSurrogate(c)) {
                        if (pos >= len || !Character.isLowSurrogate(s.charAt(pos))) {
                            throw new IllegalArgumentException("Lone high surrogate in manifest JSON string");
                        }
                        sb.append(c).append(s.charAt(pos++));
                    } else if (Character.isLowSurrogate(c)) {
                        throw new IllegalArgumentException("Lone low surrogate in manifest JSON string");
                    } else {
                        sb.append(c);
                    }
                }
            }
            throw new IllegalArgumentException("Unterminated manifest JSON string");
        }

        private char parseHex4() {
            if (pos + 4 > len) {
                throw new IllegalArgumentException("Truncated unicode escape in manifest JSON string");
            }
            int v = 0;
            for (int i = 0; i < 4; i++) {
                char c = s.charAt(pos++);
                int d;
                if (c >= '0' && c <= '9') {
                    d = c - '0';
                } else if (c >= 'a' && c <= 'f') {
                    d = 10 + (c - 'a');
                } else if (c >= 'A' && c <= 'F') {
                    d = 10 + (c - 'A');
                } else {
                    throw new IllegalArgumentException("Invalid hex digit in unicode escape");
                }
                v = (v << 4) | d;
            }
            return (char) v;
        }

        private Object parseNumber() {
            int start = pos;
            if (s.charAt(pos) == '-') {
                pos++;
            }
            if (pos >= len) {
                throw new IllegalArgumentException("Invalid number in manifest JSON");
            }
            char first = s.charAt(pos);
            if (first == '0') {
                pos++;
                if (pos < len && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    throw new IllegalArgumentException("Leading zero in manifest JSON number");
                }
            } else if (first >= '1' && first <= '9') {
                pos++;
                while (pos < len && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
            } else {
                throw new IllegalArgumentException("Invalid number in manifest JSON");
            }
            boolean isFloat = false;
            if (pos < len && s.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                int fracStart = pos;
                while (pos < len && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
                if (pos == fracStart) {
                    throw new IllegalArgumentException("Invalid fractional number in manifest JSON");
                }
            }
            if (pos < len && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < len && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) {
                    pos++;
                }
                int expStart = pos;
                while (pos < len && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
                if (pos == expStart) {
                    throw new IllegalArgumentException("Invalid exponent in manifest JSON");
                }
            }
            if (isFloat) {
                throw new IllegalArgumentException("Non-integer number disallowed in manifest JSON");
            }
            try {
                return Long.valueOf(Long.parseLong(s, start, pos, 10));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Integer overflow in manifest JSON", e);
            }
        }

        private Object parseLiteral(String lit, Object value) {
            if (!s.startsWith(lit, pos)) {
                throw new IllegalArgumentException("Invalid literal in manifest JSON at offset " + pos);
            }
            pos += lit.length();
            return value;
        }

        private void skipWs() {
            while (pos < len) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }
    }
}
