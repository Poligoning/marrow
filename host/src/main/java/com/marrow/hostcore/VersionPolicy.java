package com.marrow.hostcore;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Canonical versioning, {@code MMET} v1 {@code .clot} metadata, world {@code pack.lock.json}
 * downgrade protection, and {@code marrow:handshake} ({@code MHS1}) verification.
 *
 * <p>See {@code site/docs/specs/VERSIONING.md}.
 */
public final class VersionPolicy {
    /** Canonical Marrow SemVer string (mirrors {@code wire.MARROW_VERSION}). */
    public static final String MARROW_VERSION = "0.3.6";
    /** Expected {@code .bmod} vtable ABI version (mirrors {@code abi_vtable.ABI_VTABLE_VERSION}). */
    public static final int BMOD_ABI_VERSION = 4;
    /** Multiplayer handshake protocol version (mirrors {@code wire.NET_ABI_VERSION}). */
    public static final int NET_ABI_VERSION = 1;

    /** Little-endian FourCC {@code "MMET"} in {@code SECT_BIN_TABLES}. */
    public static final int FOURCC_MMET = 0x5445_4D4D;
    /** Little-endian FourCC {@code "BMOD"} in {@code SECT_BIN_TABLES}. */
    public static final int FOURCC_BMOD = 0x444F_4D42;
    /** Little-endian FourCC {@code "BWIN"} in {@code SECT_BIN_TABLES} (Windows {@code .bmod}). */
    public static final int FOURCC_BWIN = 0x4E49_5742;
    /** Little-endian FourCC {@code "BMAC"} in {@code SECT_BIN_TABLES} (macOS {@code .bmod}). */
    public static final int FOURCC_BMAC = 0x4341_4D42;
    /** Little-endian FourCC {@code "BLNX"} in {@code SECT_BIN_TABLES} (Linux {@code .bmod}). */
    public static final int FOURCC_BLNX = 0x584E_4C42;
    /**
     * Canonical SDK v3 service/opcode schema fingerprint (mirrors
     * {@code packages/sdk/opcodes_gen.blood} {@code SDK_SCHEMA_HASH}).
     */
    public static final long SDK_SCHEMA_HASH = 0x3D717BA9B4839787L;
    /**
     * Verified additive ABI v4 {@code SDK_SCHEMA_HASH} prefix snapshots (mirrors
     * {@code packages/sdk/opcodes_gen.blood} {@code is_compatible_sdk_schema_hash}).
     */
    private static final long[] COMPATIBLE_SDK_SCHEMA_HASHES = {
        0x3D717BA9B4839787L,
        0x4E4334C41CCFC5A3L,
        0x6FD2F79DE4293254L,
        0x6E2B532A79972E5EL,
        0x04393F27529464E3L,
        0x6B2EB085AE82C46CL,
        0x0169688CC992D764L,
        0xA948C1F3E0C4EE92L,
        0xE9C0C37F0C3634E2L,
        0xF8D420A21541E146L,
        0x67E8573C303F5493L,
        0x50A7C72DFA9E73EAL,
        0xA4A286F2EE2BEE32L,
        0x33065381A59280E0L,
        0xA6D59BC456BDCE2CL,
        0x401F8E54D26B0023L,
        0xF500312FC3B2E8B3L,
        0x73FD4470146AB7CDL,
        0x664D7325EBF454C9L,
        0xFC0840D14B39C34DL,
        0xF774DC41F9F40B9DL,
        0x0779CE308668042AL,
        0xF76265F7C7C80850L,
        0x68FAC8E77D66F1F1L,
        0x6C6BDB50FDEA1EA3L,
        0x57A83DF823EDF11FL,
        0x445ABFAD2B0A9CFAL,
        0x0E35FF827C5260FDL,
        0xD4CB3CDF305D6FB0L,
        0xB0DCC11B2FC9317AL,
        0xADA51886094E9D5DL
    };
    public static final int MMET_FORMAT_VERSION = 1;
    public static final int MMET_HEADER_BYTES = 48;
    public static final int MMET_MAX_VER_BYTES = 64;

    /** Canonical multiplayer handshake channel and {@code "MHS1"} 24-byte frame. */
    public static final String HANDSHAKE_CHANNEL = "marrow:handshake";
    public static final int HANDSHAKE_MAGIC = 0x3153_484D;
    public static final int HANDSHAKE_BYTES = 24;

    /** Default server ticks (10 s at 20 TPS) to wait for a client {@code MHS1} reply when mods are required. */
    public static final int HANDSHAKE_TIMEOUT_TICKS = 200;
    /** Minimum allowed {@code MHS1} reply timeout in server ticks (1 s at 20 TPS). */
    public static final int MIN_HANDSHAKE_TIMEOUT_TICKS = 20;
    /** System property overriding {@link #HANDSHAKE_TIMEOUT_TICKS} (clamped to {@code >= 20}). */
    public static final String PROP_HANDSHAKE_TIMEOUT_TICKS = "marrow.handshakeTimeoutTicks";

    /** System property allowing an explicit world downgrade for manual recovery. */
    public static final String PROP_ALLOW_WORLD_DOWNGRADE = "marrow.allowWorldDowngrade";

    private static final Pattern P_MC_CODE = Pattern.compile("\"mc_code\"\\s*:\\s*(\\d+)");
    private static final Pattern P_DATA_VER = Pattern.compile("\"world_data_version\"\\s*:\\s*(\\d+)");
    private static final Pattern P_REQ_HASH = Pattern.compile("\"required_pack_hash\"\\s*:\\s*\"0x([0-9a-fA-F]{1,16})\"");

    private VersionPolicy() {}

    /** Decoded {@code MMET} v1 subtable from a {@code .clot} image. */
    public record ClotMeta(
        int mcCode,
        int bmodAbiVersion,
        int sdkVersion,
        int netAbiVersion,
        long sdkSchemaHash,
        long requiredPackHash,
        int worldDataVersion,
        String marrowVersion
    ) {}

    /** Structured compatibility check outcome. {@code code == null} means accepted. */
    public record Verdict(String code, String message) {
        public static final Verdict OK = new Verdict(null, "");
        public boolean ok() { return code == null; }
    }

    /** Decoded {@code MHS1} 24-byte multiplayer handshake frame. */
    public record Handshake(int netAbi, int mcCode, int bmodAbi, long requiredPackHash) {}

    /** Returns the known Minecraft {@code DataVersion} for {@code mcCode}, or {@code 0}. */
    public static int dataVersionForMc(int mcCode) {
        return switch (mcCode) {
            case HostAbi.MC_26_4_1 -> 5141;
            case HostAbi.MC_26_1_2 -> 4790;
            case HostAbi.MC_1_21_1 -> 3955;
            default -> 0;
        };
    }

    /** Formats a packed Minecraft version code (for example {@code 260401 -> "26.4.1"}). */
    public static String formatMc(int mcCode) {
        int major = mcCode / 10000;
        int minor = (mcCode / 100) % 100;
        int patch = mcCode % 100;
        return patch == 0 ? (major + "." + minor) : (major + "." + minor + "." + patch);
    }

    /** Formats an unsigned 64-bit hash as {@code 0x} + 16 lowercase hex digits. */
    public static String hex64(long v) {
        return String.format("0x%016x", v);
    }

    /** Decodes an {@code MMET} v1 byte slice, or returns {@code null} if malformed/unsupported. */
    public static ClotMeta decodeMmet(byte[] raw) {
        if (raw == null || raw.length < MMET_HEADER_BYTES) {
            return null;
        }
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        if (bb.getInt(0) != FOURCC_MMET || bb.getInt(4) != MMET_FORMAT_VERSION) {
            return null;
        }
        int mcCode = bb.getInt(8);
        int bmodAbi = bb.getInt(12);
        int sdkVer = bb.getInt(16);
        int netAbi = bb.getInt(20);
        long schemaHash = bb.getLong(24);
        long reqHash = bb.getLong(32);
        int dataVer = bb.getInt(40);
        int verLen = bb.getInt(44);
        if (verLen < 0 || verLen > MMET_MAX_VER_BYTES || MMET_HEADER_BYTES + verLen > raw.length) {
            return null;
        }
        String ver = verLen == 0 ? "" : new String(raw, MMET_HEADER_BYTES, verLen, StandardCharsets.UTF_8);
        return new ClotMeta(mcCode, bmodAbi, sdkVer, netAbi, schemaHash, reqHash, dataVer, ver);
    }

    /** Returns {@code true} when {@code fourcc} is any embedded {@code .bmod} subtable tag ({@code BMOD}/{@code BWIN}/{@code BMAC}/{@code BLNX}). */
    public static boolean isBmodFourcc(int fourcc) {
        return fourcc == FOURCC_BMOD
            || fourcc == FOURCC_BWIN
            || fourcc == FOURCC_BMAC
            || fourcc == FOURCC_BLNX;
    }

    /**
     * Returns {@code true} when {@code hash} equals {@link #SDK_SCHEMA_HASH} or a verified
     * additive ABI v4 prefix snapshot from {@code packages/sdk/opcodes_gen.blood}.
     */
    public static boolean isCompatibleSdkSchemaHash(long hash) {
        if (hash == 0L) {
            return false;
        }
        for (long allowed : COMPATIBLE_SDK_SCHEMA_HASHES) {
            if (allowed == hash) {
                return true;
            }
        }
        return false;
    }

    /** Returns a copy of the compatible ABI v4 {@code SDK_SCHEMA_HASH} table for parity tests. */
    static long[] compatibleSdkSchemaHashes() {
        return COMPATIBLE_SDK_SCHEMA_HASHES.clone();
    }

    /**
     * Validates a {@code .clot}'s {@code MMET} record against the running host, failing closed on
     * missing or malformed metadata, mismatched Minecraft version, and (when {@code hasBmod} is
     * {@code true}) mismatched {@code .bmod} ABI version or incompatible {@code sdkSchemaHash}.
     */
    public static Verdict checkClotCompat(String fileName, ClotMeta meta, int hostMcCode, boolean hasBmod) {
        if (meta == null) {
            String hint = hostMcCode != 0
                ? "Re-fuse with 'marrow fuse --mc " + formatMc(hostMcCode) + "'."
                : "Re-fuse with 'marrow fuse'.";
            return new Verdict(
                "CLOT_MMET_MISSING",
                "Refused " + fileName + ": pack is missing valid MMET metadata. " + hint
            );
        }
        if (hostMcCode != 0 && meta.mcCode() != hostMcCode) {
            String packMc = meta.mcCode() != 0 ? formatMc(meta.mcCode()) : "unknown";
            String hostMc = formatMc(hostMcCode);
            return new Verdict(
                "CLOT_MC_MISMATCH",
                "Refused " + fileName + ": pack was fused for Minecraft " + packMc
                    + ", but this instance runs Minecraft " + hostMc
                    + ". Re-fuse with 'marrow fuse --mc " + hostMc + "' or launch a " + packMc + " instance."
            );
        }
        if (hasBmod) {
            String pver = (meta.marrowVersion() == null || meta.marrowVersion().isEmpty())
                ? "unknown"
                : meta.marrowVersion();
            if (meta.bmodAbiVersion() != BMOD_ABI_VERSION) {
                return new Verdict(
                    "CLOT_ABI_MISMATCH",
                    "Refused " + fileName + ": pack uses Marrow .bmod ABI v" + meta.bmodAbiVersion()
                        + " (Marrow " + pver + "), but this host expects ABI v" + BMOD_ABI_VERSION
                        + " (Marrow " + MARROW_VERSION + "). Rebuild the pack or switch to Marrow " + pver + "."
                );
            }
            if (!isCompatibleSdkSchemaHash(meta.sdkSchemaHash())) {
                return new Verdict(
                    "CLOT_SDK_MISMATCH",
                    "Refused " + fileName + ": pack SDK schema hash " + hex64(meta.sdkSchemaHash())
                        + " (Marrow " + pver + ") is incompatible with host SDK schema "
                        + hex64(SDK_SCHEMA_HASH) + " (Marrow " + MARROW_VERSION
                        + "). Rebuild the pack against a compatible Marrow SDK."
                );
            }
        }
        return Verdict.OK;
    }

    /** Atomically writes {@code <worldDir>/.marrow/pack.lock.json}. */
    public static void writeWorldLock(Path worldDir, int mcCode, long requiredPackHash, List<Path> clots) throws IOException {
        if (worldDir == null) {
            return;
        }
        Path metaDir = worldDir.resolve(".marrow");
        Files.createDirectories(metaDir);
        Path target = metaDir.resolve("pack.lock.json");
        Path tmp = metaDir.resolve("pack.lock.json.tmp");
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\n");
        sb.append("  \"schema\": 1,\n");
        sb.append("  \"mc\": \"").append(formatMc(mcCode)).append("\",\n");
        sb.append("  \"mc_code\": ").append(mcCode).append(",\n");
        sb.append("  \"world_data_version\": ").append(dataVersionForMc(mcCode)).append(",\n");
        sb.append("  \"marrow_version\": \"").append(MARROW_VERSION).append("\",\n");
        sb.append("  \"host_abi\": ").append(HostAbi.ABI_VERSION).append(",\n");
        sb.append("  \"bmod_abi\": ").append(BMOD_ABI_VERSION).append(",\n");
        sb.append("  \"required_pack_hash\": \"").append(hex64(requiredPackHash)).append("\",\n");
        sb.append("  \"clots\": [");
        if (clots != null) {
            for (int i = 0; i < clots.size(); i++) {
                if (i > 0) sb.append(", ");
                Path fn = clots.get(i).getFileName();
                String name = (fn != null ? fn.toString() : clots.get(i).toString())
                    .replace("\\", "\\\\").replace("\"", "\\\"");
                sb.append('"').append(name).append('"');
            }
        }
        sb.append("]\n}\n");
        Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Checks {@code <worldDir>/.marrow/pack.lock.json} on world load.
     *
     * <p>Returns {@code WORLD_DOWNGRADE_REFUSED} (fatal unless overridden),
     * {@code WORLD_UPGRADE_DETECTED} (warning), {@code WORLD_PACK_CHANGED} (warning), or {@link Verdict#OK}.
     */
    public static Verdict checkWorldLock(Path worldDir, int curMcCode, long curRequiredPackHash, HostDiagRing diag) {
        if (worldDir == null) {
            return Verdict.OK;
        }
        Path lock = worldDir.resolve(".marrow").resolve("pack.lock.json");
        if (!Files.isRegularFile(lock)) {
            return Verdict.OK;
        }
        final String raw;
        try {
            raw = Files.readString(lock, StandardCharsets.UTF_8);
        } catch (IOException e) {
            if (diag != null) {
                diag.warn("WORLD_LOCK_READ_FAIL", "Could not read " + lock + ": " + e.getMessage());
            }
            return Verdict.OK;
        }
        int savedMc = parseIntField(P_MC_CODE, raw);
        int savedDv = parseIntField(P_DATA_VER, raw);
        long savedHash = parseHex64Field(P_REQ_HASH, raw);
        int curDv = dataVersionForMc(curMcCode);
        String worldName = worldDir.getFileName() != null ? worldDir.getFileName().toString() : worldDir.toString();

        boolean mcDown = savedMc > 0 && curMcCode > 0 && savedMc > curMcCode;
        boolean dvDown = savedDv > 0 && curDv > 0 && savedDv > curDv;
        if (mcDown || dvDown) {
            String msg = "Refused to open world '" + worldName + "': saved on Minecraft " + formatMc(savedMc)
                + " (DataVersion " + savedDv + "), cannot downgrade to " + formatMc(curMcCode)
                + " (DataVersion " + curDv + "). Open it with a " + formatMc(savedMc)
                + " instance (or pass -D" + PROP_ALLOW_WORLD_DOWNGRADE + "=true after backing up).";
            return new Verdict("WORLD_DOWNGRADE_REFUSED", msg);
        }
        boolean mcUp = savedMc > 0 && curMcCode > 0 && savedMc < curMcCode;
        boolean dvUp = savedDv > 0 && curDv > 0 && savedDv < curDv;
        if ((mcUp || dvUp) && diag != null) {
            diag.warn(
                "WORLD_UPGRADE_DETECTED",
                "World '" + worldName + "' was saved on Minecraft " + formatMc(savedMc)
                    + " (DataVersion " + savedDv + ") and is opening on " + formatMc(curMcCode)
                    + " (DataVersion " + curDv + "). Keep a backup before saving."
            );
        }
        if (savedHash != 0L && curRequiredPackHash != 0L && savedHash != curRequiredPackHash && diag != null) {
            diag.warn(
                "WORLD_PACK_CHANGED",
                "World '" + worldName + "' required modpack hash changed from "
                    + hex64(savedHash) + " to " + hex64(curRequiredPackHash) + "."
            );
        }
        return Verdict.OK;
    }

    /** Encodes a 24-byte little-endian {@code MHS1} handshake frame. */
    public static byte[] encodeHandshake(int mcCode, long requiredPackHash) {
        byte[] out = new byte[HANDSHAKE_BYTES];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0, HANDSHAKE_MAGIC);
        bb.putInt(4, NET_ABI_VERSION);
        bb.putInt(8, mcCode);
        bb.putInt(12, BMOD_ABI_VERSION);
        bb.putLong(16, requiredPackHash);
        return out;
    }

    /** Decodes a 24-byte {@code MHS1} handshake frame, or returns {@code null} if malformed. */
    public static Handshake decodeHandshake(byte[] raw) {
        if (raw == null || raw.length != HANDSHAKE_BYTES) {
            return null;
        }
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        if (bb.getInt(0) != HANDSHAKE_MAGIC) {
            return null;
        }
        return new Handshake(bb.getInt(4), bb.getInt(8), bb.getInt(12), bb.getLong(16));
    }

    /**
     * Verifies a client's {@code MHS1} handshake against the server's required tuple.
     *
     * <p>When {@code serverRequiredPackHash == 0}, the server has no {@code .Both} content mods,
     * so any client on the matching Minecraft version and network ABI is accepted.
     */
    public static Verdict verifyHandshake(int serverMcCode, long serverRequiredPackHash, Handshake client) {
        return verifyHandshake(NET_ABI_VERSION, serverMcCode, serverRequiredPackHash, client);
    }

    /** Verifies a client {@code MHS1} handshake against an explicit server protocol, MC version, and pack hash. */
    public static Verdict verifyHandshake(int serverNetAbi, int serverMcCode, long serverRequiredPackHash, Handshake client) {
        if (client == null) {
            return new Verdict("NET_HANDSHAKE_ABI", "Invalid Marrow handshake packet. Update Marrow to match the server.");
        }
        if (client.mcCode() != serverMcCode) {
            return new Verdict(
                "NET_HANDSHAKE_MC",
                "Incompatible Minecraft version: server is " + formatMc(serverMcCode)
                    + ", client is " + formatMc(client.mcCode()) + "."
            );
        }
        if (client.netAbi() != serverNetAbi) {
            return new Verdict(
                "NET_HANDSHAKE_ABI",
                "Incompatible Marrow network protocol: server is v" + serverNetAbi
                    + ", client is v" + client.netAbi() + ". Update Marrow to match the server."
            );
        }
        if (serverRequiredPackHash != 0L && client.requiredPackHash() != serverRequiredPackHash) {
            return new Verdict(
                "NET_HANDSHAKE_PACK",
                "Incompatible modpack: server requires pack " + hex64(serverRequiredPackHash)
                    + ", client has " + hex64(client.requiredPackHash())
                    + ". Client-only mods are ignored; sync your instance to the server's modpack."
            );
        }
        return Verdict.OK;
    }

    /** Returns the configured {@code MHS1} reply timeout in server ticks (clamped to {@code >= 20}). */
    public static int handshakeTimeoutTicks() {
        int raw = Integer.getInteger(PROP_HANDSHAKE_TIMEOUT_TICKS, HANDSHAKE_TIMEOUT_TICKS);
        return Math.max(MIN_HANDSHAKE_TIMEOUT_TICKS, raw);
    }

    /** Returns {@code true} once {@code nowTick} has reached or passed {@code deadlineTick}. */
    public static boolean isHandshakeExpired(long nowTick, long deadlineTick) {
        return nowTick >= deadlineTick;
    }

    /** Builds the {@code NET_HANDSHAKE_TIMEOUT} disconnect verdict for clients that never reply to {@code MHS1}. */
    public static Verdict handshakeTimeoutVerdict(int serverMcCode, long serverRequiredPackHash) {
        return new Verdict(
            "NET_HANDSHAKE_TIMEOUT",
            "This server requires Marrow " + MARROW_VERSION
                + " (Minecraft " + formatMc(serverMcCode) + ") and modpack "
                + hex64(serverRequiredPackHash)
                + ". Install Marrow from https://marrowmc.com to join."
        );
    }

    private static int parseIntField(Pattern p, String raw) {
        Matcher m = p.matcher(raw);
        if (!m.find()) return 0;
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static long parseHex64Field(Pattern p, String raw) {
        Matcher m = p.matcher(raw);
        if (!m.find()) return 0L;
        try {
            return Long.parseUnsignedLong(m.group(1), 16);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}