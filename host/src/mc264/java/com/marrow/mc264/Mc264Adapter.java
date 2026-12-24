package com.marrow.mc264;

import com.marrow.hostcore.BulkNetScheduler;
import com.marrow.hostcore.ChunkIngestBridge;
import com.marrow.hostcore.ChunkIngestQueue;
import com.marrow.hostcore.ClientText;
import com.marrow.hostcore.ComponentInternBridge;
import com.marrow.hostcore.ContainerTransfer;
import com.marrow.hostcore.DualSpscRing;
import com.marrow.hostcore.HostAbi;
import com.marrow.hostcore.HostAdapter;
import com.marrow.hostcore.HostCoreAgent;
import com.marrow.hostcore.HostCoreRuntime;
import com.marrow.hostcore.HostDiagRing;
import com.marrow.hostcore.InputDpiNormalizer;
import com.marrow.hostcore.ItemDef88;
import com.marrow.hostcore.McntDefs;
import com.marrow.hostcore.Msh2ShapeReader;
import com.marrow.hostcore.OffHeapRegion;
import com.marrow.hostcore.PackSyncCodec;
import com.marrow.hostcore.PlayerInvSync;
import com.marrow.hostcore.PortMirrorContainer;
import com.marrow.hostcore.RenderFrameSync;
import com.marrow.hostcore.VersionPolicy;
import com.marrow.hostcore.WorldEventGate;
import com.marrow.hostcore.WorldIdentity;
import com.marrow.hostcore.WorldMetaCodec;
import com.marrow.hostcore.Xxh64;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import org.lwjgl.sdl.SDLKeyboard;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import java.util.WeakHashMap;
import net.minecraft.client.Options;
import java.nio.charset.StandardCharsets;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.gui.screens.InBedChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.MenuAccess;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientCommonPacketListenerImpl;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.prediction.BlockStatePredictionHandler;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.NoopRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
import net.minecraft.core.WritableRegistry;
import net.minecraft.core.particles.ColorParticleOption;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.particles.SimpleParticleType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Prediction;
import net.minecraft.world.Container;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.WorldlyContainer;
import net.minecraft.world.WorldlyContainerHolder;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.SharedConstants;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ServerboundSelectTradePacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.util.ProblemReporter;
import net.minecraft.util.StringUtil;
import net.minecraft.util.Util;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.attributes.DefaultAttributes;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.DataSlot;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.display.RecipeDisplayId;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.GameMasterBlock;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.entity.ChunkEntities;
import net.minecraft.world.level.material.PushReaction;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.joml.Matrix4f;

/**
 * Direct-compiled, zero-reflection Minecraft {@code 26.4.1} host adapter.
 *
 * <p>Static entrypoints are invoked by {@link com.marrow.hostcore.Mc264Hooks}. Minecraft API
 * changes on future releases surface directly as {@code javac} errors instead of runtime
 * {@code MVMAP} or {@code MethodHandle} failures.
 */
public final class Mc264Adapter implements HostCoreRuntime.ServerCommandListener, HostAdapter {
    private static volatile Mc264Adapter active;

    private final HostCoreRuntime runtime;
    /** Null on a dedicated server, whose jar has no renderer to link against. */
    private final RenderpearlWorldBridge worldBridge;
    private final Mc264ClientRecipes clientRecipes;
    // Lazily constructed on the client so dedicated servers never load Renderpearl classes.
    private volatile com.marrow.mc264.bloodstream.BloodstreamEngine bloodstream;
    private volatile Mc264LodRenderer lodRenderer;
    private volatile Mc264Atmosphere atmosphere;
    private final MarrowOpenAlAudio audio;
    private final Mc264StackSerializer stackSerializer;
    private static final int PATCH_META_CACHE_MAX = 2048;
    private static final int FAILED_PATCH_CACHE_MAX = 128;
    private final Object patchMetaCacheLock = new Object();
    private final BoundedLruMap<DataComponentPatch, Integer> patchMetaCache =
        new BoundedLruMap<>(PATCH_META_CACHE_MAX);
    private final BoundedLruMap<DataComponentPatch, Boolean> failedPatchCache =
        new BoundedLruMap<>(FAILED_PATCH_CACHE_MAX);
    private long patchMetaCacheEpoch = -1L;
    private HolderLookup.Provider patchMetaCacheRegistries;
    private boolean warnedInternCapacity;
    private byte[] lightBytes;
    private LightPass lightPass;
    private boolean lightsFailed;
    private volatile Minecraft client;
    private boolean textInputOwned;
    private boolean drawerCursorOwned;
    /** Identity-compared screen active when {@link #textInputOwned} was last synced. */
    private Object textInputScreen;
    private int pubMcPauseScreen = -1;
    private int pubMcContainerScreen = -1;
    private int pubMcCreativeScreen = -1;
    private int pubMcCreativeSearch = -1;
    private int pubMarrowScreenOpen = -1;
    private int pubHudHidden = -1;
    private static final String CFG_UI_MC_PAUSE_SCREEN = "ui.mc_pause_screen";
    private static final String CFG_UI_MC_CONTAINER_SCREEN = "ui.mc_container_screen";
    private static final String CFG_UI_MC_CREATIVE_SCREEN = "ui.mc_creative_screen";
    private static final String CFG_UI_MC_CREATIVE_SEARCH = "ui.mc_creative_search";
    private static final String CFG_UI_MARROW_SCREEN_OPEN = "ui.marrow_screen_open";
    private static final String CFG_HUD_HIDDEN = "hud.hidden";
    private static final String CFG_UI_CLIPBOARD = "ui.clipboard";
    private static final int KEY_V = 'V';
    private static final int MAX_CLIPBOARD_UTF8_BYTES = 16384;
    private volatile MinecraftServer server;
    private static final int MEM1_MAGIC = 0x314D_454D;
    private static final int MEM1_FLAG_BEGIN_TICK_CLEAR = 1 << 0;
    private static final int MEM1_FLAG_COMMIT_PLAYERS = 1 << 1;
    private static final int MEM1_FLAG_HAS_PASSENGERS = 1 << 2;
    private static final int MEM1_FLAG_HAS_PLAYER_XP = 1 << 3;
    private static final int MEM1_FLAG_HAS_PLAYER_INV = 1 << 4;
    private static final int MEM1_FLAG_HAS_PLAYER_NAMES = 1 << 5;
    private static final int MEM1_FLAG_HAS_PLAYER_VITALS = 1 << 6;
    private static final int MEM1_FLAG_HAS_PLAYER_EFFECTS = 1 << 7;
    private static final int MEM1_FLAG_HAS_PLAYER_MINING = 1 << 8;
    private static final int MEM1_FLAG_OWN_PLAYER = 1 << 9;
    private static final int MEM1_PLAYER_VITALS_HEADER_BYTES = 4;
    private static final int MEM1_PLAYER_EFFECTS_HEADER_BYTES = 4;
    private static final int MEM1_PLAYER_MINING_HEADER_BYTES = 4;
    private static final int MEM1_PASSENGER_LINK_BYTES = 16;
    private static final int MEM1_HEADER_BYTES = 16;
    private static final int MEM1_PLAYER_BYTES = 64;
    private static final int MEM1_ENTITY_BYTES = 136;
    private static final int MEM1_PLAYER_XP_BYTES = 12;
    private static final int MEM1_PLAYER_NAME_MAX_RECORD_BYTES = 1 + PlayerInvSync.PLAYER_NAME_MAX_BYTES;
    private static final int MEM1_PLAYER_INV_HEADER_BYTES = 4;
    private static final int MEM1_PLAYER_INV_BYTES = 16 + PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES;
    private static final int MEM1_MAX_PLAYERS = 256;
    private static final int MEM1_MAX_ENTITIES_PER_BATCH = 400;
    private static final int MEM1_MAX_PLAYER_INV_PER_BATCH = 50;
    private static final int MEM1_TARGET_BATCH_BYTES = 61440;
    private static final int REMOTE_AUTOSAVE_INTERVAL_TICKS = 6000;

    private static final int MMN1_MAGIC = 0x314E_4D4D;
    private static final int MMN1_FLAG_OPEN = 1 << 0;
    private static final int MMN1_HEADER_BYTES = 40;
    private static final int MMN1_OPEN_PREFIX_BYTES = 64;
    private static final int MENU_MAX_SLOTS = 512;
    private static final int MENU_MAX_DATA_SLOTS = 256;
    private static final int MENU_MAX_OFFERS = 128;
    private static final int MENU_OFFER_BYTES = 104;
    private static final int MMN1_MAX_RECORD_BYTES =
        MMN1_OPEN_PREFIX_BYTES + MENU_MAX_SLOTS * 24 + MENU_MAX_DATA_SLOTS * 4 + MENU_MAX_OFFERS * MENU_OFFER_BYTES;
    private static final int MMA1_MAGIC = 0x3141_4D4D;
    private static final int MMA1_RECORD_BYTES = 24;
    private static final int MMA1_OP_CLICK = 1;
    private static final int MMA1_OP_BUTTON = 2;
    private static final int MMA1_OP_PLACE_RECIPE = 3;
    private static final int MMA1_OP_SELECT_TRADE = 4;
    private static final int MMA1_OP_RENAME = 5;
    private static final int MMA1_MAX_RECORD_BYTES =
        MMA1_RECORD_BYTES + com.marrow.hostcore.HudBridgeCodec.ANVIL_NAME_MAX_BYTES;
    private static final int MENU_MAX_ACTIONS_PER_TICK = 256;
    /** Loaded lazily so {@code Mc264Adapter.<clinit>} does not initialize Netty codecs during {@code premain}. */
    private static final class ContainerInputs {
        static final ContainerInput[] VALUES = ContainerInput.values();
    }

    private static final int SYNC_ENTITY_MOUNT = 0x0100;
    private static final int SYNC_ENTITY_DISMOUNT = 0x0200;
    private static final int SYNC_ENTITY_POSE = 0x0400;
    private static final int SYNC_ENTITY_VELOCITY = 0x0800;
    private static final int SYNC_PLAYER_LOCOMOTION = 0x4000;
    private static final int MOVE_ALLOW_FLIGHT = 1 << 0;
    private static final int MOVE_FLYING = 1 << 1;
    private static final int MOVE_SET_THRUST = 1 << 2;
    private static final int MOVE_NO_FALL_DAMAGE = 1 << 3;
    private static final int MOVE_ADD_IMPULSE = 1 << 4;
    private static final int MOVE_UPDATE_FLIGHT = 1 << 5;
    private static final float DEFAULT_WALKING_SPEED = 0.1f;
    private static final long TRANSIENT_ENTITY_GEN = 0x8000_0000L;
    private static final long GENERIC_DAMAGE_HASH = Xxh64.hash("minecraft:generic");

    private static final int CMD_BLOCK_BATCH_HEADER_BYTES = 16;
    private static final int CMD_BLOCK_BATCH_ENTRY_BYTES = 16;
    private static final int CMD_DROP_ITEMS_HEADER_BYTES = 16;
    private static final int CMD_DROP_ITEMS_ENTRY_BYTES = 16;
    private static final int MAX_ENTITIES_PER_DROP = 256;
    private static final int CMD_PARTICLE_BATCH_HEADER_BYTES = 8;
    private static final int CMD_PARTICLE_BATCH_ENTRY_BYTES = 16;
    private static final int MAX_PARTICLES_PER_BATCH = 4096;
    private static final int CMD_CLIPBOARD_HEADER_BYTES = 4;
    private static final int CLIPBOARD_OP_TYPE_TEXT = 2;
    private static final int RESOURCE_KIND_ITEM = 0;

    private final ConcurrentHashMap<Integer, Block> registeredBlocksByDefId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Item> registeredItemsByDefId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, EntityType<MarrowEntity>> registeredEntitiesByDefId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<EntityType<?>, McntDefs.EntityDef> registeredEntityDefsByType = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<EntityType<?>, AttributeSupplier> entityAttributes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<CreativeModeTab, List<Item>> creativeTabItems = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Integer> transientToMcId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<EntityType<?>, Long> entityTypeHashes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<MobEffect, Long> mobEffectHashes = new ConcurrentHashMap<>();
    private volatile CrosshairSnapshot localCrosshair = CrosshairSnapshot.NONE;

    private record CrosshairSnapshot(
        long playerEntityId,
        int kind,
        int face,
        double x,
        double y,
        double z,
        int bx,
        int by,
        int bz,
        long entityId
    ) {
        static final CrosshairSnapshot NONE = new CrosshairSnapshot(
            0L, PlayerInvSync.TARGET_NONE, PlayerInvSync.FACE_NONE, 0.0, 0.0, 0.0, 0, 0, 0, 0L
        );
    }
    private final ArrayList<Entity> mirrorEntities = new ArrayList<>(256);
    private long[] mirrorPassengerLinks = new long[64];
    private final byte[] mirrorBatchBuf = new byte[64 * 1024];
    /** Does {@code WorldWrite.act}; server thread only. */
    private final WorldActs acts;
    /** Server-safe {@code marrow:bulk} ({@code MBL1}) bridge with isolated server/client schedulers. */
    private final Mc264BulkNet bulkNet;
    /** What is around the local player on another's server; client thread only. */
    private final SenseFeed clientSenses = new SenseFeed();
    private final byte[] serverInvBuf = new byte[PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES];
    private final byte[] serverInvBatchBuf = new byte[
        MEM1_HEADER_BYTES + MEM1_PLAYER_INV_HEADER_BYTES + MEM1_MAX_PLAYER_INV_PER_BATCH * MEM1_PLAYER_INV_BYTES];
    private final HashMap<Long, Long> serverPlayerInvHashes = new HashMap<>();
    private final HashMap<Long, Integer> serverPlayerInvGens = new HashMap<>();
    private final ArrayList<Player> clientMirrorPlayers = new ArrayList<>(16);
    private final ArrayList<Entity> clientMirrorEntities = new ArrayList<>(256);
    private final byte[] clientMirrorBatchBuf = new byte[64 * 1024];
    private final byte[] clientInvBuf = new byte[PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES];
    private int clientMirrorTick;
    private String activeRemoteServerKey;
    private Path activeRemoteServerDir;
    private int remoteSaveTickCounter;
    private Map<Long, Holder.Reference<DamageType>> damageTypeByHash;
    private volatile Map<Long, Item> itemByHash;
    private volatile Map<Integer, Item> itemById28;
    private volatile int itemIndexRegistrySize = -1;
    private Map<Long, SoundEvent> soundByHash;
    private int soundIndexRegistrySize = -1;
    private Map<Integer, ParticleType<?>> particleByHash32;
    private int particleIndexRegistrySize = -1;
    private final HashMap<Long, SoundInstance> activeSoundVoices = new HashMap<>();
    private static final int MAX_PORT_REMOVALS_PER_DRAIN = 1024;
    private static final int MAX_PORT_SYNCS_PER_DRAIN = 512;
    private long portMirrorGen;
    private final PortMirrorContainer.SyncTracker portSync = new PortMirrorContainer.SyncTracker();
    private static final int MAX_SIGN_CHUNK_CLEARS_PER_DRAIN = 1024;
    private static final int MAX_SIGN_REMOVALS_PER_DRAIN = 1024;
    private static final int MAX_SIGN_SYNCS_PER_DRAIN = 512;
    private final WorldMetaCodec.SignSyncTracker serverSignSync = new WorldMetaCodec.SignSyncTracker();
    private final WorldMetaCodec.SignSyncTracker clientSignSync = new WorldMetaCodec.SignSyncTracker();
    private final WorldMetaCodec.BlockAckTracker clientBlockAcks = new WorldMetaCodec.BlockAckTracker();
    final Mc264WorldIdentity worldIdentity = new Mc264WorldIdentity();
    static Mc264Adapter activeAdapter() { return active; }
    HostCoreRuntime hostRuntime() { return runtime; }
    MinecraftServer activeServer() { return server; }
    Map<Integer, Block> registeredBlocks() { return registeredBlocksByDefId; }
    private final HashMap<Integer, Long> serverWorldInfoHashes = new HashMap<>();
    private final HashSet<Integer> serverWorldInfoSeen = new HashSet<>();
    private boolean serverWorldMetaWasActive;
    private boolean clientWorldMetaWasActive;
    private boolean lastClientWorldInfoSet;
    private int lastClientWorldInfoDim;
    private long lastClientWorldInfoHash;
    private boolean lastClientTextFiltering;
    private boolean warnedSignSyncOverflow;
    private boolean warnedSignBudgetFull;
    private byte[] serverWorldMetaBuf;
    private byte[] clientWorldMetaBuf;
    private final String[] serverSignLinesScratch = new String[WorldMetaCodec.SIGN_TOTAL_LINES];
    private final String[] clientSignLinesScratch = new String[WorldMetaCodec.SIGN_TOTAL_LINES];
    private volatile boolean serverWorldLoaded;
    private volatile boolean serverStopping;
    private volatile boolean serverSavedDuringStop;
    private volatile boolean serverStopped;
    private boolean warnedPortSyncOverflow;
    private int mirrorTick;
    private final HashMap<MenuType<?>, Long> menuTypeHashes = new HashMap<>();
    private final ConcurrentHashMap<Item, Long> itemHashes = new ConcurrentHashMap<>();
    private final WeakHashMap<AbstractContainerMenu, ArrayList<DataSlot>> menuDataSlots = new WeakHashMap<>();
    private final byte[] menuSnapBuf = new byte[MMN1_MAX_RECORD_BYTES];
    private final byte[] menuActionBuf = new byte[MMA1_MAX_RECORD_BYTES];
    private AbstractContainerMenu lastMenuInstance;
    private boolean lastMenuOpen;
    private int lastMenuSnapLen;
    private long lastMenuSnapHash;
    private final Mc264ItemDetails.PlayerTracker serverItemDetails = new Mc264ItemDetails.PlayerTracker();
    private final Mc264ItemDetails.PlayerTracker clientItemDetails = new Mc264ItemDetails.PlayerTracker();
    private final Mc264ItemDetails.MenuTracker menuItemDetails = new Mc264ItemDetails.MenuTracker();
    private final Mc264EntityExtras.Tracker serverEntityExtras = new Mc264EntityExtras.Tracker();
    private final Mc264EntityExtras.Tracker clientEntityExtras = new Mc264EntityExtras.Tracker();

    private static final int BOSS_BAR_TRACK_CAP = 256;
    private static final java.util.Comparator<net.minecraft.world.scores.PlayerScoreEntry> SIDEBAR_SCORE_ORDER =
        java.util.Comparator.comparingInt(net.minecraft.world.scores.PlayerScoreEntry::value)
            .reversed()
            .thenComparing(net.minecraft.world.scores.PlayerScoreEntry::owner, String.CASE_INSENSITIVE_ORDER);

    private static final class TrackedBossBar {
        String name;
        float progress;
        int color;

        TrackedBossBar(String name, float progress, int color) {
            this.name = name;
            this.progress = progress;
            this.color = color;
        }
    }

    private final java.util.LinkedHashMap<java.util.UUID, TrackedBossBar> trackedBossBars =
        new java.util.LinkedHashMap<>();
    private final net.minecraft.network.protocol.game.ClientboundBossEventPacket.Handler bossEventHandler =
        new net.minecraft.network.protocol.game.ClientboundBossEventPacket.Handler() {
            @Override
            public void add(
                java.util.UUID id,
                Component name,
                float progress,
                net.minecraft.world.BossEvent.BossBarColor color,
                net.minecraft.world.BossEvent.BossBarOverlay overlay,
                boolean darkenScreen,
                boolean playMusic,
                boolean createWorldFog
            ) {
                if (id == null) {
                    return;
                }
                if (!trackedBossBars.containsKey(id) && trackedBossBars.size() >= BOSS_BAR_TRACK_CAP) {
                    return;
                }
                trackedBossBars.put(id, new TrackedBossBar(
                    plainHudText(name),
                    com.marrow.hostcore.HudBridgeCodec.clampProgress(progress),
                    color != null ? color.ordinal() : 0
                ));
                bossBarsDirty = true;
            }

            @Override
            public void remove(java.util.UUID id) {
                if (id != null && trackedBossBars.remove(id) != null) {
                    bossBarsDirty = true;
                }
            }

            @Override
            public void updateProgress(java.util.UUID id, float progress) {
                TrackedBossBar bar = id != null ? trackedBossBars.get(id) : null;
                if (bar != null) {
                    float clamped = com.marrow.hostcore.HudBridgeCodec.clampProgress(progress);
                    if (bar.progress != clamped) {
                        bar.progress = clamped;
                        bossBarsDirty = true;
                    }
                }
            }

            @Override
            public void updateName(java.util.UUID id, Component name) {
                TrackedBossBar bar = id != null ? trackedBossBars.get(id) : null;
                if (bar != null) {
                    String plain = plainHudText(name);
                    if (!plain.equals(bar.name)) {
                        bar.name = plain;
                        bossBarsDirty = true;
                    }
                }
            }

            @Override
            public void updateStyle(
                java.util.UUID id,
                net.minecraft.world.BossEvent.BossBarColor color,
                net.minecraft.world.BossEvent.BossBarOverlay overlay
            ) {
                TrackedBossBar bar = id != null ? trackedBossBars.get(id) : null;
                if (bar != null && color != null && bar.color != color.ordinal()) {
                    bar.color = color.ordinal();
                    bossBarsDirty = true;
                }
            }
        };
    private java.util.UUID pendingChatSender;
    private boolean bossBarsDirty;
    private boolean lastBossBarsNonEmpty;
    private int lastBossSnapLen;
    private long lastBossSnapHash;
    private boolean lastSidebarNonEmpty;
    private int lastSidebarSnapLen;
    private long lastSidebarSnapHash;
    private boolean lastServerAddrNonEmpty;
    private int lastServerAddrSnapLen;
    private long lastServerAddrSnapHash;
    private byte[] hudSnapBuf;

    /** Vanilla {@code Entity.turn(double, double)} multiplies both inputs by {@code 0.15f}. */
    private static final double ENTITY_TURN_DEG_PER_UNIT = 0.15d;
    private static final int SDL_SCANCODE_LIMIT = 512;

    private volatile boolean marrowScreenOpen;
    private boolean closingMarrowScreen;
    /** A mod asked to close the container screen; done on the next client tick, outside rendering. */
    private volatile boolean closeContainerPending;
    /** Screen buttons mods asked to press ({@code OPEN_SCREEN_FLAG_*}); pressed on the next client tick. */
    private final AtomicInteger pendingScreenPresses = new AtomicInteger();
    private int lastFbWidth;
    private int lastFbHeight;
    private final String[] cachedActionKeyNames = new String[HostAbi.ACTION_COUNT];
    /** {@code InputConstants.Key} by action, held as {@code Object[]} so a dedicated server never loads that type. */
    private final Object[] cachedActionKeys = new Object[HostAbi.ACTION_COUNT];
    private MemorySegment sdlNumKeysBuf;
    private long sdlKeyStateAddr;
    private int sdlKeyStateLen;
    private MemorySegment sdlKeyStateSeg;
    private int physicalMouseButtons;
    private int lastSentRawActions;
    private int lastSentYawBits;
    private int lastSentPitchBits;
    private boolean hasSentActionState;
    private int desiredModHoldMask;
    private int appliedModHoldMask;
    private int pendingModClickMask;
    private float pendingTurnDyaw;
    private float pendingTurnDpitch;
    private final java.util.concurrent.ConcurrentHashMap<java.util.UUID, Long> pendingHandshakes =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final ChunkIngestQueue chunkIngestQueue = new ChunkIngestQueue();
    // Lock-free fast-path guard: stays false until a chunk event is actually enqueued.
    private volatile boolean chunkIngestTouched;
    // Tracks server-side isTerrainIngestActive() to backfill loaded chunks on false -> true.
    private boolean serverTerrainIngestWasActive;
    // Reusable column-major scratch buffer for HF_GBUFFER_PROJ in onWorldPost (render thread only).
    private final float[] worldProjScratch = new float[16];
    private static final java.util.function.Predicate<BlockState> VANILLA_WORLDLY_CONTAINER_STATE =
        s -> isVanillaWorldlyContainerHolder(s.getBlock());
    private long lastSyncedAccelMask = Long.MIN_VALUE;
    private long lastDispatchedMeshEpoch;
    private long lastDispatchedVisEpoch;
    // Scratch buffers below are only accessed inside chunkIngestQueue.drain (serialized by its drainLock).
    private final ChunkIngestBridge.SectionEncoder chunkEncoder = new ChunkIngestBridge.SectionEncoder();
    private final short[] chunkStatesScratch = new short[ChunkIngestBridge.SECTION_VOLUME];
    private final byte[] chunkSkyScratch = new byte[ChunkIngestBridge.LIGHT_ARRAY_BYTES];
    private final int[] chunkBiomesScratch = new int[ChunkIngestBridge.BIOME_COUNT];
    private volatile ClientLevel lastClientLevel;
    private static final long CHUNK_MIRROR_WARN_COLUMN_INTERVAL = 64L;
    private volatile boolean warnedChunkStateOverflow;
    private volatile boolean warnedChunkQueueOverflow;
    private volatile long lastWarnedMirrorBudgetEvents;
    private static final int MAX_PENDING_CHUNK_GEN = 8_192;
    private static final int MAX_DEFERRED_CHUNK_GEN_WRITES = 65_536;
    private record DeferredBlockWrite(int x, int y, int z, BlockState state) {}
    // Server-thread-only state for HOOK_CHUNK_GEN promotion tracking and deadlock-free writes.
    // WeakHashMap avoids retaining a LevelChunk if runPostLoad() throws before setUnsavedListener
    // (LevelChunk inherits Object identity equals/hashCode).
    private final Set<LevelChunk> newlyPromotedChunks = Collections.newSetFromMap(new WeakHashMap<>());
    private final ArrayList<LevelChunk> pendingSpawnChunkGen = new ArrayList<>();
    private final ArrayList<LevelChunk> deferredChunkGen = new ArrayList<>();
    private final java.util.LinkedHashMap<ChunkIngestQueue.ColumnKey, java.util.ArrayDeque<DeferredBlockWrite>>
        deferredChunkGenWrites = new java.util.LinkedHashMap<>();
    private int deferredChunkGenWriteCount;
    private volatile boolean serverLevelLoading;
    private volatile boolean hasTrackedChunkGen;
    private LevelChunk activeChunkGenTarget;
    private boolean activeChunkGenNotifyClients;
    private boolean hasPublishedWorldSeed;
    private long lastPublishedWorldSeed;
    private boolean warnedChunkGenQueueOverflow;
    private boolean warnedDeferredChunkGenWriteOverflow;
    private boolean warnedDeferredChunkGenDropped;

    public Mc264Adapter(HostCoreRuntime runtime) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.audio = new MarrowOpenAlAudio(this.runtime);
        this.worldBridge = this.runtime.isDedicatedServer() ? null : new RenderpearlWorldBridge();
        this.clientRecipes = this.runtime.isDedicatedServer() ? null : new Mc264ClientRecipes();
        this.acts = new WorldActs(this.runtime);
        this.bulkNet = new Mc264BulkNet(this.runtime);
        this.stackSerializer = new Mc264StackSerializer(
            this::resolveRegistryAccess,
            this::resolveItemByHash,
            this.runtime.diagnostics()
        );
    }

    public static Mc264Adapter active() {
        return active;
    }

    public HostCoreRuntime runtime() {
        return runtime;
    }

    public Mc264BulkNet bulkNet() {
        return bulkNet;
    }

    /** Returns the canonical {@code Renderpearl} / {@code MRHI} world-render bridge, or null on a dedicated server. */
    public RenderpearlWorldBridge worldBridge() {
        return worldBridge;
    }

    public Minecraft client() {
        return client;
    }

    public MinecraftServer server() {
        return server;
    }

    /** Chat, commands and clipboard as the game's own chat box and text fields do them; signing is the game's. */
    private final ClientText.Game clientText = new ClientText.Game() {
        @Override
        public boolean connected() {
            return client != null && client.player != null && client.player.connection != null;
        }

        @Override
        public void chat(String message) {
            client.player.connection.sendChat(StringUtil.trimChatMessage(message));
        }

        @Override
        public void command(String command) {
            // Suppress HOOK_CLIENT_COMMAND so a mod calling Ui.send_chat("/...") cannot loop.
            runtime.enterClientCommandSuppress();
            try {
                client.player.connection.sendCommand(StringUtil.trimChatMessage(command));
            } finally {
                runtime.exitClientCommandSuppress();
            }
        }

        @Override
        public void clipboard(String text) {
            if (client != null) {
                client.keyboardHandler.setClipboard(text);
            }
        }
    };

    @Override
    public void install() {
        runtime.setBlockDefIdResolver(new WorldEventGate.DefIdResolver() {
            @Override
            public int resolveDefId(Object obj) {
                if (obj instanceof MarrowBlockBases.MarrowBlockRef mb) {
                    return mb.wireDefId();
                }
                if (obj instanceof BlockState bs && bs.getBlock() instanceof MarrowBlockBases.MarrowBlockRef mb) {
                    return mb.wireDefId();
                }
                return 0;
            }

            @Override
            public int resolveStateMeta(Object obj) {
                if (obj instanceof BlockState bs && bs.getBlock() instanceof MarrowBlock mb) {
                    int sk = MarrowBlock.stateKeyFor(bs, mb.stateBits());
                    return sk == Msh2ShapeReader.STATE_DEFAULT ? 0 : sk;
                }
                return 0;
            }
        });
        runtime.setHeldItemHashResolver(obj -> {
            if (obj instanceof ItemStack stack && !stack.isEmpty()) {
                Identifier id = BuiltInRegistries.ITEM.getKey(stack.getItem());
                return id != null ? Xxh64.hash(id.toString()) : 0L;
            }
            return 0L;
        });
        if (!runtime.isDedicatedServer()) {
            installClientCommandListener();
            runtime.setClientResourceReloader(this::triggerClientResourceReload);
        }
        runtime.setComponentSerializer(stackSerializer);
        runtime.setHeldStackMetaResolver(obj ->
            obj instanceof ItemStack stack ? internItemStackMeta(stack) : ComponentInternBridge.META_ID_EMPTY);
        runtime.setServerCommandListener(this);
        runtime.installDefaultNetS2cSender(defaultNetS2cSender);
        if (!runtime.isDedicatedServer()) {
            runtime.installDefaultNetC2sSender(defaultNetC2sSender);
        }
        runtime.setPackSourceWrapper(sources -> {
            runtime.ensureContentLoaded();
            return MarrowPackResources.wrapSources(sources, runtime.getVirtualPack());
        });
        runtime.installIntoBridge();
        active = this;
    }

    private void installClientCommandListener() {
        runtime.setClientCommandListener(new HostCoreRuntime.ClientCommandListener() {
            @Override
            public void onOpenScreen(int player, int screenId, int dim, long pos64, boolean open) {
                handleOpenScreen(open);
            }

            @Override
            public boolean onClientCommand(int opcode, int flags, byte[] payload, int offset, int length) {
                if (opcode == HostAbi.CMD_MRHI_SUBMIT) {
                    boolean copyScene = (flags & RenderpearlWorldBridge.SUBMIT_FLAG_COPY_SCENE_COLOR) != 0;
                    boolean postGui = (flags & RenderpearlWorldBridge.SUBMIT_FLAG_POST_GUI) != 0;
                    if ((flags & RenderpearlWorldBridge.SUBMIT_FLAG_ARENA) != 0) {
                        java.lang.foreign.MemorySegment slice = worldBridge.resolveArenaSlice(
                            payload, offset, length, RenderpearlMrhiReplayer.HEADER_BYTES);
                        if (slice == null) {
                            runtime.diagnostics().warn("MRHI_SUBMIT_BAD", "Dropped invalid arena CMD_MRHI_SUBMIT len=" + length);
                            return true;
                        }
                        worldBridge.enqueueStream(slice, copyScene, postGui);
                        return true;
                    }
                    if (payload == null || length < RenderpearlMrhiReplayer.HEADER_BYTES
                        || offset < 0 || offset + length > payload.length) {
                        runtime.diagnostics().warn("MRHI_SUBMIT_BAD", "Dropped malformed CMD_MRHI_SUBMIT len=" + length);
                        return true;
                    }
                    java.nio.ByteBuffer direct = java.nio.ByteBuffer.allocateDirect(length);
                    direct.put(payload, offset, length).flip();
                    worldBridge.enqueueStream(java.lang.foreign.MemorySegment.ofBuffer(direct), copyScene, postGui);
                    return true;
                }
                if (opcode == HostAbi.CMD_MRHI_RESOURCE) {
                    if ((flags & RenderpearlWorldBridge.SUBMIT_FLAG_ARENA) != 0) {
                        java.lang.foreign.MemorySegment slice = worldBridge.resolveArenaSlice(payload, offset, length, 16);
                        if (slice == null) {
                            runtime.diagnostics().warn("MRHI_RES_BAD", "Dropped invalid arena CMD_MRHI_RESOURCE len=" + length);
                            return true;
                        }
                        worldBridge.enqueueResourceSegment(slice);
                        return true;
                    }
                    if (payload == null || length < 16 || offset < 0 || offset + length > payload.length) {
                        runtime.diagnostics().warn("MRHI_RES_BAD", "Dropped malformed CMD_MRHI_RESOURCE len=" + length);
                        return true;
                    }
                    worldBridge.enqueueResourceCommand(java.util.Arrays.copyOfRange(payload, offset, offset + length));
                    return true;
                }
                if (opcode == HostAbi.CMD_INPUT_WRITE) {
                    handleInputWriteCommand(payload, offset, length);
                    return true;
                }
                if (opcode == HostAbi.CMD_SYNTH_MOUSE) {
                    if (runtime.isAgentEnabled()) {
                        Mc264AgentDriver.enqueueMouse(runtime, payload, offset, length);
                    }
                    return true;
                }
                if (opcode == HostAbi.CMD_SYNTH_KEY) {
                    if (runtime.isAgentEnabled()) {
                        Mc264AgentDriver.enqueueKey(runtime, payload, offset, length);
                    }
                    return true;
                }
                if (opcode == HostAbi.CMD_SELECT_HOTBAR) {
                    handleSelectHotbarCommand(payload, offset, length);
                    return true;
                }
                if (ClientText.deliver(opcode, flags, payload, offset, length, clientText, runtime.diagnostics())) {
                    return true;
                }
                if (opcode == HostAbi.CMD_CLIPBOARD) {
                    handleClipboardTypeTextCommand(payload, offset, length);
                    return true;
                }
                if (opcode == HostAbi.CMD_SOUND) {
                    handleSoundCommand(flags, payload, offset, length);
                    return true;
                }
                if (opcode == HostAbi.CMD_PARTICLE_BATCH) {
                    handleParticleBatchCommand(flags, payload, offset, length);
                    return true;
                }
                if (opcode == HostAbi.CMD_OPEN_SCREEN) {
                    if (HostCoreRuntime.isScreenTextCommand(flags)) {
                        if (!runtime.isDedicatedServer()) {
                            Mc264ScreenText.enqueue(payload, offset, length, runtime.diagnostics());
                        }
                        return true;
                    }
                    int presses = HostCoreRuntime.pressedScreenButtons(flags);
                    if (presses != 0) {
                        pendingScreenPresses.accumulateAndGet(presses, (cur, add) -> cur | add);
                    } else if (HostCoreRuntime.closesContainerScreen(flags)) {
                        closeContainerPending = true;
                    }
                    return true;
                }
                if (opcode == HostAbi.CMD_MARK_SECTION_DIRTY) {
                    handleMarkSectionDirtyCommand(flags, payload, offset, length);
                    return true;
                }
                if (opcode == HostAbi.CMD_DIRTY_CHUNK) {
                    handleDirtyChunkCommand(payload, offset, length);
                    return true;
                }
                return false;
            }
        });
    }

    @Override
    public void uninstall() {
        releaseModHolds(this.client, true);
        desiredModHoldMask = 0;
        pendingScreenPresses.set(0);
        physicalMouseButtons = 0;
        hasSentActionState = false;
        runtime.clearDefaultNetS2cSender(defaultNetS2cSender);
        runtime.clearDefaultNetC2sSender(defaultNetC2sSender);
        runtime.setPackSourceWrapper(null);
        runtime.setHeldItemHashResolver(null);
        runtime.clearAllHandledItemUseOn();
        runtime.setComponentSerializer(null);
        runtime.setHeldStackMetaResolver(null);
        clearPatchMetaCache();
        runtime.setClientResourceReloader(null);
        runtime.setServerCommandListener(null);
        runtime.setClientCommandListener(null);
        audio.shutdown();
        bulkNet.shutdown();
        if (!runtime.isDedicatedServer() && runtime.isAgentEnabled()) {
            Mc264AgentDriver.reset(true);
            runtime.inputNormalizer().setKeyModsMask(0);
        }
        closeAtmosphere();
        closeLodRenderer();
        closeBloodstream();
        if (worldBridge != null) {
            worldBridge.close();
        }
        if (!runtime.isDedicatedServer()) {
            CreativeTabPages.reset();
            Mc264ScreenText.reset();
            Mc264BlockAppearance.reset();
        }
        runtime.clearMenuActionRing();
        lastMenuInstance = null;
        marrowScreenOpen = false;
        drawerCursorOwned = false;
        textInputOwned = false;
        textInputScreen = null;
        resetPublishedScreenFlags();
        if (active == this) {
            active = null;
        }
        transientToMcId.clear();
        menuDataSlots.clear();
        lastMenuOpen = false;
        lastMenuSnapLen = 0;
        lastMenuSnapHash = 0L;
        serverItemDetails.resetLocal();
        clientItemDetails.resetLocal();
        menuItemDetails.resetLocal();
        serverEntityExtras.resetLocal();
        clientEntityExtras.resetLocal();
        if (clientRecipes != null) {
            clientRecipes.resetLocal();
        }
        watchedRedstone.clear();
        runtime.clearEmittedRedstone();
        warnedNonMarrowRedstoneSet = false;
        lastTagsServer = null;
        lastTagsClientLevel = null;
        lastToolsServer = null;
        lastToolsClientLevel = null;
        resetClientBlockAcksAndPublish(null);
        clientBlockAcks.resetAll();
        worldIdentity.clear(runtime);
        lastRecipesManager = null;
        clientVcatPublished = false;
        synchronized (blockFactsPublishLock) {
            publishedBlockFactsStates = -1;
            publishedBlockFactsMods = -1;
            publishedBlockFactsFluidTags = false;
        }
        resetRegistryIdsLocal();
        Minecraft mc = this.client;
        if (!activeSoundVoices.isEmpty()) {
            SoundManager sm = mc != null ? mc.getSoundManager() : null;
            for (SoundInstance inst : activeSoundVoices.values()) {
                if (inst instanceof ModLoopingSound mls) {
                    mls.requestStop();
                }
                if (sm != null) {
                    sm.stop(inst);
                }
            }
            activeSoundVoices.clear();
        }
        damageTypeByHash = null;
        itemByHash = null;
        itemById28 = null;
        itemIndexRegistrySize = -1;
        soundByHash = null;
        soundIndexRegistrySize = -1;
        particleByHash32 = null;
        particleIndexRegistrySize = -1;
        resetChunkGenState();
        client = null;
        server = null;
        runtime.resetNetC2sDrainSchedule();
    }

    private java.util.concurrent.CompletableFuture<Void> triggerClientResourceReload() {
        Minecraft mc = this.client;
        if (mc == null || !mc.isGameLoadFinished()) {
            return java.util.concurrent.CompletableFuture.failedFuture(
                new IllegalStateException("Minecraft client is not ready yet")
            );
        }
        java.util.concurrent.CompletableFuture<Void> out = new java.util.concurrent.CompletableFuture<>();
        try {
            mc.execute(() -> {
                try {
                    java.util.concurrent.CompletableFuture<Void> fut = mc.reloadResourcePacks();
                    if (fut == null) {
                        out.completeExceptionally(new IllegalStateException("Minecraft returned no reload future"));
                        return;
                    }
                    fut.whenComplete((ignored, err) -> {
                        if (err != null) {
                            out.completeExceptionally(err);
                        } else {
                            out.complete(null);
                        }
                    });
                } catch (Throwable t) {
                    out.completeExceptionally(t);
                }
            });
        } catch (Throwable t) {
            out.completeExceptionally(t);
        }
        return out;
    }

    private void handleOpenScreen(boolean open) {
        this.marrowScreenOpen = open;
        Minecraft mc = this.client;
        if (mc != null && mc.getRunningThread() != null && Thread.currentThread() != mc.getRunningThread()) {
            syncScreenOpenFlag(mc);
            mc.execute(() -> applyOpenScreen(mc, this.marrowScreenOpen));
            return;
        }
        applyOpenScreen(mc, open);
    }

    private void applyOpenScreen(Minecraft mc, boolean open) {
        if (open) {
            drawerCursorOwned = false;
            releaseModHolds(mc, false);
            physicalMouseButtons = 0;
            // Clear the held mouse button (typically the right-click that opened the block)
            // so it does not register as a click inside the newly opened mod screen.
            OffHeapRegion frame = runtime.hostFrame();
            if (frame != null && frame.address() != 0L) {
                frame.putInt(HostAbi.HF_MOUSE_BUTTONS, 0);
            }
            if (mc != null && mc.gui != null && mc.level != null) {
                if (!MarrowScreen.isInstance(mc.gui.screen())) {
                    if (textInputOwned) {
                        mc.textInputManager().onTextInputFocusChange(this, false);
                    }
                    textInputOwned = false;
                    MarrowScreen.open(mc, this);
                    Window win = mc.getWindow();
                    if (win != null && win.getScreenWidth() > 0 && win.getScreenHeight() > 0) {
                        InputDpiNormalizer.MousePos pos = runtime.inputNormalizer()
                            .updateGlfwMouse(win.getScreenWidth() / 2.0, win.getScreenHeight() / 2.0);
                        if (frame != null && frame.address() != 0L) {
                            frame.putFloat(HostAbi.HF_MOUSE_X, pos.x);
                            frame.putFloat(HostAbi.HF_MOUSE_Y, pos.y);
                        }
                    }
                }
            } else if (mc != null && mc.mouseHandler != null) {
                mc.mouseHandler.releaseMouse();
            }
        } else if (mc != null) {
            if (mc.gui != null && MarrowScreen.isInstance(mc.gui.screen())) {
                textInputOwned = false;
                if (mc.level != null) {
                    closingMarrowScreen = true;
                    try {
                        MarrowScreen.close(mc);
                    } finally {
                        closingMarrowScreen = false;
                    }
                }
            } else if (mc.mouseHandler != null && (mc.gui == null || mc.gui.screen() == null)) {
                mc.mouseHandler.grabMouse();
            }
        }
        syncScreenOpenFlag(mc);
    }

    void onMarrowScreenRemoved() {
        textInputOwned = false;
        if (!closingMarrowScreen) {
            marrowScreenOpen = false;
            syncScreenOpenFlag(this.client);
        }
    }

    private boolean isMarrowScreenActive() {
        if (!marrowScreenOpen) {
            return false;
        }
        Minecraft mc = this.client;
        Screen screen = mc != null && mc.gui != null ? mc.gui.screen() : null;
        return screen == null || MarrowScreen.isInstance(screen);
    }

    private boolean isVanillaScreenAbsent() {
        Minecraft mc = this.client;
        return mc == null || mc.gui == null || mc.gui.screen() == null;
    }

    private boolean isScreenOpen(Minecraft mc) {
        boolean anyScreen = mc != null && mc.gui != null && mc.gui.screen() != null;
        return anyScreen || marrowScreenOpen;
    }

    private void resetPublishedScreenFlags() {
        pubMcPauseScreen = -1;
        pubMcContainerScreen = -1;
        pubMcCreativeScreen = -1;
        pubMcCreativeSearch = -1;
        pubMarrowScreenOpen = -1;
        pubHudHidden = -1;
    }

    private int publishBoolConfig(String key, int cached, boolean value) {
        int want = value ? 1 : 0;
        if (cached == want) {
            return cached;
        }
        return runtime.setConfig(key, want == 1 ? "1" : "0") == 0 ? want : cached;
    }

    private void publishHudHidden(boolean hudHidden) {
        if (runtime.isInitialized() && runtime.backend().isBound()) {
            pubHudHidden = publishBoolConfig(CFG_HUD_HIDDEN, pubHudHidden, hudHidden);
        }
    }

    private void syncScreenOpenFlag(Minecraft mc) {
        Screen screen = mc != null && mc.gui != null ? mc.gui.screen() : null;
        boolean vanillaOpen = screen != null && !MarrowScreen.isInstance(screen);
        boolean onClientThread = mc == null || mc.getRunningThread() == null
            || Thread.currentThread() == mc.getRunningThread();
        int screenFlags = 0;
        if (screen != null) {
            screenFlags = onClientThread
                ? Mc264ScreenFlags.compute(screen, vanillaOpen)
                : (screen instanceof MenuAccess<?> ? Mc264ScreenFlags.FLAG_CONTAINER : 0);
        }
        boolean containerOpen = (screenFlags & Mc264ScreenFlags.FLAG_CONTAINER) != 0;
        boolean marrowOpen = marrowScreenOpen;
        OffHeapRegion frame = runtime.hostFrame();
        if (frame != null && frame.address() != 0L) {
            boolean canPress = onClientThread && vanillaOpen && !marrowOpen
                && mc.player != null && mc.player.connection != null;
            int buttonBits = canPress
                ? HostCoreRuntime.screenButtonBits(
                    screenButton(screen, HostCoreRuntime.OPEN_SCREEN_FLAG_RESPAWN) != null,
                    screenButton(screen, HostCoreRuntime.OPEN_SCREEN_FLAG_LEAVE_BED) != null)
                : 0;
            frame.putInt(HostAbi.HF_MC_SCREEN_OPEN,
                HostCoreRuntime.screenOpenWord(vanillaOpen, containerOpen, marrowOpen) | buttonBits);
            int grabbed = (mc != null && mc.mouseHandler != null && mc.mouseHandler.isMouseGrabbed()) ? 1 : 0;
            frame.putInt(HostAbi.HF_CURSOR_GRABBED, grabbed);
        }
        if (onClientThread && runtime.isInitialized() && runtime.backend().isBound()) {
            pubMcPauseScreen = publishBoolConfig(CFG_UI_MC_PAUSE_SCREEN, pubMcPauseScreen,
                (screenFlags & Mc264ScreenFlags.FLAG_PAUSE) != 0);
            pubMcContainerScreen = publishBoolConfig(CFG_UI_MC_CONTAINER_SCREEN, pubMcContainerScreen,
                containerOpen);
            pubMcCreativeScreen = publishBoolConfig(CFG_UI_MC_CREATIVE_SCREEN, pubMcCreativeScreen,
                (screenFlags & Mc264ScreenFlags.FLAG_CREATIVE) != 0);
            pubMcCreativeSearch = publishBoolConfig(CFG_UI_MC_CREATIVE_SEARCH, pubMcCreativeSearch,
                (screenFlags & Mc264ScreenFlags.FLAG_CREATIVE_SEARCH) != 0);
            pubMarrowScreenOpen = publishBoolConfig(CFG_UI_MARROW_SCREEN_OPEN, pubMarrowScreenOpen,
                marrowOpen);
        }
    }

    /** Returns the active, visible button matching {@code press} on {@code screen}, or {@code null}. */
    private static Button screenButton(Screen screen, int press) {
        if (press == HostCoreRuntime.OPEN_SCREEN_FLAG_RESPAWN && screen instanceof DeathScreen) {
            return activeButton(screen, "deathScreen.respawn", "deathScreen.spectate");
        }
        if (press == HostCoreRuntime.OPEN_SCREEN_FLAG_LEAVE_BED && screen instanceof InBedChatScreen) {
            return activeButton(screen, "multiplayer.stopSleeping", null);
        }
        return null;
    }

    private static Button activeButton(Screen screen, String key, String altKey) {
        for (GuiEventListener child : screen.children()) {
            if (child instanceof Button button && button.isActive()
                && button.getMessage().getContents() instanceof TranslatableContents text) {
                String msgKey = text.getKey();
                if (key.equals(msgKey) || (altKey != null && altKey.equals(msgKey))) {
                    return button;
                }
            }
        }
        return null;
    }

    /** Presses queued screen buttons on the client tick if the matching button is still active. */
    private void pressScreenButtons(Minecraft mc) {
        int presses = pendingScreenPresses.getAndSet(0);
        if (presses == 0 || mc == null || mc.player == null || mc.player.connection == null
            || mc.gui == null || marrowScreenOpen) {
            return;
        }
        Screen screen = mc.gui.screen();
        Button button = screenButton(screen, presses & HostCoreRuntime.OPEN_SCREEN_FLAG_RESPAWN);
        if (button == null) {
            button = screenButton(screen, presses & HostCoreRuntime.OPEN_SCREEN_FLAG_LEAVE_BED);
        }
        if (button != null) {
            // Deliver Enter directly to the button so AbstractButton plays its click sound and invokes
            // onPress. Avoid calling onPress(InputWithModifiers) directly so the bytecode verifier on
            // a dedicated server never has to load InputWithModifiers to check KeyEvent assignability.
            button.keyPressed(new KeyEvent(InputConstants.KEY_RETURN, 0, 0, false));
        }
    }

    /** Closes an open container screen as Escape does: `onClose` tells the server. */
    private void closeContainerScreen(Minecraft mc) {
        if (!closeContainerPending) {
            return;
        }
        closeContainerPending = false;
        Screen screen = mc.gui != null ? mc.gui.screen() : null;
        if (mc.player != null && screen instanceof MenuAccess<?>) {
            screen.onClose();
        }
    }

    private static KeyMapping actionKeyMapping(Options opts, int action) {
        return switch (action) {
            case 0 -> opts.keyUp;
            case 1 -> opts.keyDown;
            case 2 -> opts.keyLeft;
            case 3 -> opts.keyRight;
            case 4 -> opts.keyJump;
            case 5 -> opts.keyShift;
            case 6 -> opts.keySprint;
            case 7 -> opts.keyAttack;
            case 8 -> opts.keyUse;
            case 9, 10, 11, 12, 13, 14, 15, 16, 17 -> opts.keyHotbarSlots[action - 9];
            case 18 -> opts.keyDrop;
            case 19 -> opts.keySwapOffhand;
            case 20 -> opts.keyInventory;
            default -> null;
        };
    }

    private InputConstants.Key resolveBoundKey(int action, KeyMapping km) {
        if (km == null || km.isUnbound()) {
            cachedActionKeyNames[action] = null;
            cachedActionKeys[action] = InputConstants.UNKNOWN;
            return InputConstants.UNKNOWN;
        }
        String name = km.saveString();
        InputConstants.Key cached = (InputConstants.Key) cachedActionKeys[action];
        if (name != null && name.equals(cachedActionKeyNames[action]) && cached != null) {
            return cached;
        }
        InputConstants.Key resolved = name != null ? InputConstants.getKey(name) : InputConstants.UNKNOWN;
        cachedActionKeyNames[action] = name;
        cachedActionKeys[action] = resolved;
        return resolved;
    }

    /**
     * Reads SDL's persistent keyboard-state array via {@code nSDL_GetKeyboardState} into a cached
     * {@link MemorySegment}, avoiding the per-key {@code DirectByteBuffer} wrapper allocated by
     * {@code InputConstants.isKeyDown}.
     */
    @SuppressWarnings("restricted")
    private MemorySegment acquireSdlKeyboardState() {
        MemorySegment numBuf = sdlNumKeysBuf;
        if (numBuf == null) {
            numBuf = Arena.global().allocate(ValueLayout.JAVA_INT);
            sdlNumKeysBuf = numBuf;
        }
        long addr = SDLKeyboard.nSDL_GetKeyboardState(numBuf.address());
        if (addr == 0L) {
            return null;
        }
        int len = numBuf.get(ValueLayout.JAVA_INT, 0L);
        if (len <= 0) {
            return null;
        }
        MemorySegment seg = sdlKeyStateSeg;
        if (seg == null || addr != sdlKeyStateAddr || len != sdlKeyStateLen) {
            seg = MemorySegment.ofAddress(addr).reinterpret(len);
            sdlKeyStateAddr = addr;
            sdlKeyStateLen = len;
            sdlKeyStateSeg = seg;
        }
        return seg;
    }

    private int samplePhysicalActionMask(Minecraft mc) {
        if (mc == null || mc.options == null || mc.player == null || isScreenOpen(mc)) {
            return 0;
        }
        int mask = 0;
        boolean synthKeys = runtime.isAgentEnabled() && runtime.isHeadless();
        MemorySegment keyState = null;
        boolean keyStateFetched = false;
        for (int i = 0; i < HostAbi.ACTION_COUNT; i++) {
            KeyMapping km = actionKeyMapping(mc.options, i);
            InputConstants.Key key = resolveBoundKey(i, km);
            if (key == null || key == InputConstants.UNKNOWN) {
                continue;
            }
            boolean down = false;
            if (key.getType() == InputConstants.Type.KEYBOARD) {
                int code = key.getValue();
                if (code >= 0 && code < SDL_SCANCODE_LIMIT) {
                    if (synthKeys && Mc264AgentDriver.isSynthKeyDown(code)) {
                        down = true;
                    } else {
                        if (!keyStateFetched) {
                            keyState = acquireSdlKeyboardState();
                            keyStateFetched = true;
                        }
                        down = keyState != null && code < sdlKeyStateLen
                            && keyState.get(ValueLayout.JAVA_BYTE, code) != 0;
                    }
                }
            } else if (key.getType() == InputConstants.Type.MOUSE) {
                int btn = key.getValue();
                down = btn >= 0 && btn < 32 && (physicalMouseButtons & (1 << btn)) != 0;
            }
            if (down) {
                mask |= (1 << i);
            }
        }
        return mask & HostAbi.ACTION_VALID_MASK;
    }

    private void syncLogicalInput(Minecraft mc) {
        if (mc == null) {
            return;
        }
        if (isScreenOpen(mc)) {
            physicalMouseButtons = 0;
        }
        int rawMask = samplePhysicalActionMask(mc);
        float yaw = mc.player != null ? mc.player.getYRot() : 0.0f;
        float pitch = mc.player != null ? mc.player.getXRot() : 0.0f;
        int yawBits = Float.floatToRawIntBits(Float.isFinite(yaw) ? yaw : 0.0f);
        int pitchBits = Float.floatToRawIntBits(Float.isFinite(pitch) ? pitch : 0.0f);
        if (!hasSentActionState
            || rawMask != lastSentRawActions
            || yawBits != lastSentYawBits
            || pitchBits != lastSentPitchBits) {
            if (runtime.pushClientEvent(HostAbi.EV_ACTION_STATE, 0, rawMask, yawBits, pitchBits)) {
                lastSentRawActions = rawMask;
                lastSentYawBits = yawBits;
                lastSentPitchBits = pitchBits;
                hasSentActionState = true;
            }
        }
    }

    private void handleInputWriteCommand(byte[] payload, int offset, int length) {
        if (payload == null || length != HostAbi.CMD_INPUT_WRITE_BYTES
            || offset < 0 || offset + length > payload.length) {
            runtime.diagnostics().warn("INPUT_WRITE_BAD", "Dropped malformed CMD_INPUT_WRITE len=" + length);
            return;
        }
        int hold = le32(payload, offset + HostAbi.CMD_INPUT_WRITE_OFF_HOLD_MASK);
        int click = le32(payload, offset + HostAbi.CMD_INPUT_WRITE_OFF_CLICK_MASK);
        float dyaw = Float.intBitsToFloat(le32(payload, offset + HostAbi.CMD_INPUT_WRITE_OFF_DELTA_YAW));
        float dpitch = Float.intBitsToFloat(le32(payload, offset + HostAbi.CMD_INPUT_WRITE_OFF_DELTA_PITCH));
        if ((hold & ~HostAbi.ACTION_VALID_MASK) != 0 || (click & ~HostAbi.ACTION_VALID_MASK) != 0
            || !Float.isFinite(dyaw) || !Float.isFinite(dpitch)) {
            runtime.diagnostics().warn("INPUT_WRITE_BAD", "Dropped out-of-range CMD_INPUT_WRITE payload");
            return;
        }
        desiredModHoldMask = hold;
        pendingModClickMask |= click;
        float ny = pendingTurnDyaw + dyaw;
        float np = pendingTurnDpitch + dpitch;
        if (Float.isFinite(ny) && Float.isFinite(np)) {
            pendingTurnDyaw = ny;
            pendingTurnDpitch = np;
        }
    }

    private static void setKeyMappingDown(KeyMapping km, boolean desired) {
        if (km.isDown() != desired) {
            km.setDown(desired);
            if (km.isDown() != desired) {
                // ToggleKeyMapping in toggle mode ignores setDown(false) and flips on setDown(true).
                km.setDown(true);
            }
        }
    }

    private void releaseModHolds(Minecraft mc, boolean restorePhysical) {
        if (appliedModHoldMask != 0 && mc != null && mc.options != null) {
            int rawMask = restorePhysical ? samplePhysicalActionMask(mc) : 0;
            for (int i = 0; i < HostAbi.ACTION_COUNT; i++) {
                int bit = 1 << i;
                if ((appliedModHoldMask & bit) != 0) {
                    KeyMapping km = actionKeyMapping(mc.options, i);
                    if (km != null) {
                        setKeyMappingDown(km, (rawMask & bit) != 0);
                    }
                }
            }
        }
        appliedModHoldMask = 0;
        pendingModClickMask = 0;
        pendingTurnDyaw = 0.0f;
        pendingTurnDpitch = 0.0f;
    }

    private void applyModInput(Minecraft mc) {
        if (mc == null || mc.options == null || mc.player == null || isScreenOpen(mc)) {
            releaseModHolds(mc, false);
            return;
        }
        int wantMask = desiredModHoldMask & HostAbi.ACTION_VALID_MASK;
        int prevMask = appliedModHoldMask;
        if (wantMask != 0 || prevMask != 0) {
            int rawMask = (prevMask & ~wantMask) != 0 ? samplePhysicalActionMask(mc) : 0;
            for (int i = 0; i < HostAbi.ACTION_COUNT; i++) {
                int bit = 1 << i;
                boolean want = (wantMask & bit) != 0;
                boolean was = (prevMask & bit) != 0;
                if (!want && !was) {
                    continue;
                }
                KeyMapping km = actionKeyMapping(mc.options, i);
                if (km == null) {
                    continue;
                }
                if (want) {
                    setKeyMappingDown(km, true);
                } else {
                    setKeyMappingDown(km, (rawMask & bit) != 0);
                }
            }
            appliedModHoldMask = wantMask;
        }
        int clicks = pendingModClickMask & HostAbi.ACTION_VALID_MASK;
        pendingModClickMask = 0;
        if (clicks != 0) {
            for (int i = 0; i < HostAbi.ACTION_COUNT; i++) {
                if ((clicks & (1 << i)) != 0) {
                    KeyMapping km = actionKeyMapping(mc.options, i);
                    InputConstants.Key key = resolveBoundKey(i, km);
                    if (key != null && key != InputConstants.UNKNOWN) {
                        KeyMapping.click(key);
                    }
                }
            }
        }
        float dyaw = pendingTurnDyaw;
        float dpitch = pendingTurnDpitch;
        pendingTurnDyaw = 0.0f;
        pendingTurnDpitch = 0.0f;
        if ((dyaw != 0.0f || dpitch != 0.0f) && Float.isFinite(dyaw) && Float.isFinite(dpitch)) {
            mc.player.turn((double) dyaw / ENTITY_TURN_DEG_PER_UNIT, (double) dpitch / ENTITY_TURN_DEG_PER_UNIT);
        }
    }

    /** Resolves a live {@link ServerLevel} for Marrow's compact integer dimension ID, or {@code null}. */
    public ServerLevel levelForDim(int dimId) {
        MinecraftServer srv = this.server;
        if (srv == null) {
            return null;
        }
        if (dimId == 0) return srv.overworld();
        if (dimId == -1) return srv.getLevel(Level.NETHER);
        if (dimId == 1) return srv.getLevel(Level.END);
        for (ServerLevel lvl : srv.getAllLevels()) {
            if (dimensionId(lvl) == dimId) {
                return lvl;
            }
        }
        return null;
    }

    /** Returns the runtime {@link BlockState} numeric ID for a namespaced block ID, or {@code 0} if unknown. */
    public static int blockStateIdForName(String id) {
        Identifier parsed = Identifier.tryParse(id);
        if (parsed == null || !BuiltInRegistries.BLOCK.containsKey(parsed)) {
            return 0;
        }
        return Block.getId(BuiltInRegistries.BLOCK.getValue(parsed).defaultBlockState());
    }

    /**
     * Resolves a wire {@code stateId} (untagged global {@link BlockState} ID or
     * {@link HostCoreRuntime#MOD_BLOCK_STATE_BIT}-tagged 0-based {@code MCNT} block def index).
     * Logs an {@code ERROR} diagnostic and returns {@code null} on unknown or out-of-range IDs;
     * never falls back to {@code Blocks.AIR}.
     */
    BlockState resolveBlockState(int stateId, String context) {
        return HostCoreRuntime.resolveBlockState(
            stateId,
            defIdx -> {
                Block block = registeredBlocksByDefId.get(defIdx);
                return block != null ? block.defaultBlockState() : null;
            },
            Block.BLOCK_STATE_REGISTRY.size(),
            Block.BLOCK_STATE_REGISTRY::byId,
            runtime.diagnostics(),
            context
        );
    }

    /**
     * Returns the canonical namespaced block ID for a runtime or mod-tagged {@link BlockState}
     * numeric ID, or {@code null} if the ID is unknown or out of range.
     */
    public static String blockNameForStateId(int stateId) {
        Mc264Adapter adapter = active;
        BlockState state = adapter != null
            ? adapter.resolveBlockState(stateId, "blockNameForStateId")
            : HostCoreRuntime.resolveBlockState(
                stateId,
                null,
                Block.BLOCK_STATE_REGISTRY.size(),
                Block.BLOCK_STATE_REGISTRY::byId,
                null,
                "blockNameForStateId"
            );
        if (state == null) {
            return null;
        }
        Identifier key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        return key != null ? key.toString() : null;
    }

    static long liveEntityId(int mcId) {
        return (1L << 32) | Integer.toUnsignedLong(mcId);
    }

    private static int le16(byte[] b, int i) {
        return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8);
    }

    private static int le32(byte[] b, int i) {
        return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8) | ((b[i + 2] & 0xFF) << 16) | ((b[i + 3] & 0xFF) << 24);
    }

    private static long le64(byte[] b, int i) {
        return (le32(b, i) & 0xFFFF_FFFFL) | ((le32(b, i + 4) & 0xFFFF_FFFFL) << 32);
    }

    private static void putLe16(byte[] b, int i, int v) {
        b[i] = (byte) v;
        b[i + 1] = (byte) (v >>> 8);
    }

    private static void putLe32(byte[] b, int i, int v) {
        b[i] = (byte) v;
        b[i + 1] = (byte) (v >>> 8);
        b[i + 2] = (byte) (v >>> 16);
        b[i + 3] = (byte) (v >>> 24);
    }

    private static void putLe64(byte[] b, int i, long v) {
        putLe32(b, i, (int) v);
        putLe32(b, i + 4, (int) (v >>> 32));
    }

    private static Entity findEntityByMcId(MinecraftServer srv, int mcId) {
        for (ServerLevel lvl : srv.getAllLevels()) {
            Entity e = lvl.getEntity(mcId);
            if (e != null) {
                return e;
            }
        }
        return null;
    }

    private Entity resolveTargetEntity(MinecraftServer srv, long rawIdBits, int lowId) {
        if (srv == null) {
            return null;
        }
        if ((rawIdBits >>> 32) == TRANSIENT_ENTITY_GEN) {
            Integer mapped = transientToMcId.get(rawIdBits);
            if (mapped == null) {
                return null;
            }
            Entity e = findEntityByMcId(srv, mapped);
            if (e == null || e.isRemoved()) {
                transientToMcId.remove(rawIdBits, mapped);
                return null;
            }
            return e;
        }
        return findEntityByMcId(srv, lowId);
    }

    private Map<Long, Holder.Reference<DamageType>> ensureDamageTypes(MinecraftServer srv) {
        Map<Long, Holder.Reference<DamageType>> cached = this.damageTypeByHash;
        if (cached != null) {
            return cached;
        }
        HashMap<Long, Holder.Reference<DamageType>> built = new HashMap<>(64);
        Optional<Registry<DamageType>> regOpt = srv.registryAccess().lookup(Registries.DAMAGE_TYPE);
        if (regOpt.isPresent()) {
            regOpt.get().listElements().forEach(ref ->
                built.put(Xxh64.hash(ref.key().identifier().toString()), ref));
        }
        this.damageTypeByHash = built;
        return built;
    }

    private static void applyPlayerLocomotion(
        Entity target,
        int moveFlags,
        float flySpeed,
        float walkMult,
        float stepH,
        float vx,
        float vy,
        float vz
    ) {
        if (target == null
            || !Float.isFinite(flySpeed)
            || !Float.isFinite(walkMult)
            || !Float.isFinite(stepH)
            || !Float.isFinite(vx)
            || !Float.isFinite(vy)
            || !Float.isFinite(vz)) {
            return;
        }
        if (target instanceof Player player) {
            Abilities ab = player.getAbilities();
            boolean abilitiesChanged = false;
            if ((moveFlags & MOVE_UPDATE_FLIGHT) != 0) {
                boolean allow = (moveFlags & MOVE_ALLOW_FLIGHT) != 0;
                boolean flying = allow && (moveFlags & MOVE_FLYING) != 0;
                if (ab.mayfly != allow || ab.flying != flying) {
                    ab.mayfly = allow;
                    ab.flying = flying;
                    abilitiesChanged = true;
                }
            } else {
                if ((moveFlags & MOVE_ALLOW_FLIGHT) != 0 && !ab.mayfly) {
                    ab.mayfly = true;
                    abilitiesChanged = true;
                }
                if ((moveFlags & MOVE_FLYING) != 0) {
                    if (!ab.mayfly) {
                        ab.mayfly = true;
                        abilitiesChanged = true;
                    }
                    if (!ab.flying) {
                        ab.flying = true;
                        abilitiesChanged = true;
                    }
                }
            }
            if (flySpeed > 0.0f && ab.getFlyingSpeed() != flySpeed) {
                ab.setFlyingSpeed(flySpeed);
                abilitiesChanged = true;
            }
            if (walkMult > 0.0f) {
                float targetWalk = DEFAULT_WALKING_SPEED * walkMult;
                if (ab.getWalkingSpeed() != targetWalk) {
                    ab.setWalkingSpeed(targetWalk);
                    abilitiesChanged = true;
                }
            }
            if (abilitiesChanged) {
                player.onUpdateAbilities();
            }
            if (stepH > 0.0f) {
                AttributeInstance stepAttr = player.getAttribute(Attributes.STEP_HEIGHT);
                if (stepAttr != null) {
                    stepAttr.setBaseValue(stepH);
                }
            }
            if ((moveFlags & MOVE_NO_FALL_DAMAGE) != 0) {
                player.resetFallDistance();
            }
        }
        if ((moveFlags & MOVE_SET_THRUST) != 0) {
            target.setDeltaMovement(vx, vy, vz);
            target.syncVelocity = true;
        } else if ((moveFlags & MOVE_ADD_IMPULSE) != 0) {
            target.push(vx, vy, vz);
            target.syncVelocity = true;
        }
    }

    private static byte packRiderInput(Input in) {
        if (in == null) {
            return 0;
        }
        int bits = (in.forward() ? (1 << 0) : 0)
            | (in.backward() ? (1 << 1) : 0)
            | (in.left() ? (1 << 2) : 0)
            | (in.right() ? (1 << 3) : 0)
            | (in.jump() ? (1 << 4) : 0)
            | (in.shift() ? (1 << 5) : 0)
            | (in.sprint() ? (1 << 6) : 0);
        return (byte) bits;
    }

    private void appendPassengerLink(int linkIdx, long vehicleId, long passengerId) {
        int need = (linkIdx + 1) * 2;
        if (need > mirrorPassengerLinks.length) {
            mirrorPassengerLinks = java.util.Arrays.copyOf(mirrorPassengerLinks, Math.max(need, mirrorPassengerLinks.length * 2));
        }
        mirrorPassengerLinks[linkIdx * 2] = vehicleId;
        mirrorPassengerLinks[linkIdx * 2 + 1] = passengerId;
    }

    private void publishPassengerLinks(byte[] buf, int tick) {
        int linkCount = 0;
        for (int i = 0; i < mirrorEntities.size(); i++) {
            Entity e = mirrorEntities.get(i);
            List<Entity> passengers = e.getPassengers();
            if (passengers.isEmpty()) {
                continue;
            }
            long vid = liveEntityId(e.getId());
            if (e instanceof MarrowEntity me && !me.seats().isEmpty()) {
                int seatCount = me.seats().size();
                for (int s = 0; s < seatCount; s++) {
                    int occ = me.seatOccupantId(s);
                    if (occ != -1) {
                        for (int p = 0; p < passengers.size(); p++) {
                            Entity pe = passengers.get(p);
                            if (pe != null && !pe.isRemoved() && pe.getId() == occ) {
                                appendPassengerLink(linkCount++, vid, liveEntityId(occ));
                                break;
                            }
                        }
                    }
                }
            } else {
                for (int p = 0; p < passengers.size(); p++) {
                    Entity pe = passengers.get(p);
                    if (pe != null && !pe.isRemoved()) {
                        appendPassengerLink(linkCount++, vid, liveEntityId(pe.getId()));
                    }
                }
            }
        }
        if (linkCount == 0) {
            return;
        }
        int maxPerBatch = (MEM1_TARGET_BATCH_BYTES - MEM1_HEADER_BYTES - 4) / MEM1_PASSENGER_LINK_BYTES;
        int cur = 0;
        while (cur < linkCount) {
            int n = Math.min(maxPerBatch, linkCount - cur);
            int totalLen = MEM1_HEADER_BYTES + 4 + n * MEM1_PASSENGER_LINK_BYTES;
            putLe32(buf, 0, MEM1_MAGIC);
            putLe16(buf, 4, MEM1_FLAG_HAS_PASSENGERS);
            putLe16(buf, 6, 0);
            putLe32(buf, 8, 0);
            putLe32(buf, 12, tick);
            putLe32(buf, MEM1_HEADER_BYTES, n);
            int pos = MEM1_HEADER_BYTES + 4;
            for (int i = 0; i < n; i++) {
                int idx = (cur + i) * 2;
                putLe64(buf, pos, mirrorPassengerLinks[idx]);
                putLe64(buf, pos + 8, mirrorPassengerLinks[idx + 1]);
                pos += MEM1_PASSENGER_LINK_BYTES;
            }
            if (!runtime.publishEntityMirrorBatch(buf, 0, totalLen)) {
                break;
            }
            cur += n;
        }
    }

    private long entityTypeHash(EntityType<?> type) {
        if (type == null) {
            return 0L;
        }
        Long cached = entityTypeHashes.get(type);
        if (cached != null) {
            return cached;
        }
        Identifier key = BuiltInRegistries.ENTITY_TYPE.getKey(type);
        long h = key != null ? Xxh64.hash(key.toString()) : 0L;
        entityTypeHashes.put(type, h);
        return h;
    }

    private void streamEntityMirror(MinecraftServer srv) {
        List<ServerPlayer> players = srv.getPlayerList().getPlayers();
        mirrorEntities.clear();
        for (ServerLevel lvl : srv.getAllLevels()) {
            for (Entity e : lvl.getAllEntities()) {
                if (e != null && !e.isRemoved()) {
                    mirrorEntities.add(e);
                }
            }
        }
        int tick = ++mirrorTick;
        CrosshairSnapshot crosshair = runtime.isDedicatedServer() ? CrosshairSnapshot.NONE : this.localCrosshair;
        try {
            publishEntityMirror(players, mirrorEntities, mirrorBatchBuf, tick, null, null, 0);
            publishPlayerVitals(players, mirrorBatchBuf, tick, null, null, false, crosshair, 0);
            publishPlayerEffects(players, mirrorBatchBuf, tick);
            if (serverMiningScratch == null) {
                serverMiningScratch = new Mc264BlockFacts.MiningScratch();
            }
            publishPlayerMining(players, mirrorBatchBuf, serverMiningScratch, tick);
            publishPassengerLinks(mirrorBatchBuf, tick);
            if (runtime.isWorldReadActive()) {
                serverEntityExtras.sync(mirrorEntities, this, runtime, tick);
            } else {
                serverEntityExtras.onInactive(runtime);
            }
        } finally {
            mirrorEntities.clear();
        }
        syncServerPlayerInventories(players, tick);
        if (runtime.isWorldReadActive()) {
            serverItemDetails.syncPlayers(players, runtime);
        } else {
            serverItemDetails.onInactive(runtime);
        }
    }

    private void streamClientEntityMirror(Minecraft mc) {
        if (mc == null || mc.level == null || mc.player == null) {
            return;
        }
        clientMirrorPlayers.clear();
        clientMirrorEntities.clear();
        Player local = asPlayer(mc.player);
        clientMirrorPlayers.add(local);
        List<AbstractClientPlayer> levelPlayers = mc.level.players();
        for (int i = 0; i < levelPlayers.size() && clientMirrorPlayers.size() < MEM1_MAX_PLAYERS; i++) {
            AbstractClientPlayer p = levelPlayers.get(i);
            if (p != null && p != local && p.getId() != local.getId()) {
                clientMirrorPlayers.add(p);
            }
        }
        for (Entity e : mc.level.entitiesForRendering()) {
            if (e != null && !e.isRemoved()) {
                clientMirrorEntities.add(e);
            }
        }
        GameType fallbackMode = mc.gameMode != null ? mc.gameMode.getPlayerMode() : null;
        boolean localJump = jumpHeld(mc);
        CrosshairSnapshot crosshair = this.localCrosshair;
        int tick = ++clientMirrorTick;
        try {
            publishEntityMirror(clientMirrorPlayers, clientMirrorEntities, clientMirrorBatchBuf, tick, local, fallbackMode, 0);
            publishPlayerVitals(clientMirrorPlayers, clientMirrorBatchBuf, tick, local, fallbackMode, localJump, crosshair, 0);
            publishPlayerEffects(clientMirrorPlayers, clientMirrorBatchBuf, tick);
            if (clientMiningScratch == null) {
                clientMiningScratch = new Mc264BlockFacts.MiningScratch();
            }
            publishPlayerMining(clientMirrorPlayers, clientMirrorBatchBuf, clientMiningScratch, tick);
            if (runtime.isWorldReadActive()) {
                clientEntityExtras.sync(clientMirrorEntities, this, runtime, tick);
            } else {
                clientEntityExtras.onInactive(runtime);
            }
        } finally {
            clientMirrorPlayers.clear();
            clientMirrorEntities.clear();
        }
        if (runtime.isWorldReadActive()) {
            clientItemDetails.syncSinglePlayer(local, liveEntityId(local.getId()), true, runtime);
        } else {
            clientItemDetails.onInactive(runtime);
        }
    }

    private static boolean jumpHeld(Minecraft mc) {
        return mc.player.input != null
            && mc.player.input.keyPresses != null
            && mc.player.input.keyPresses.jump();
    }

    /**
     * Client hooks have to see the client's own player: the integrated server's copy lags behind and moves
     * in jumps. Sent on a remote server too, after its snapshot, so that nothing of an earlier world stays.
     */
    private void streamOwnPlayer(Minecraft mc) {
        clientMirrorPlayers.clear();
        clientMirrorEntities.clear();
        Player local = asPlayer(mc.player);
        clientMirrorPlayers.add(local);
        GameType fallbackMode = mc.gameMode != null ? mc.gameMode.getPlayerMode() : null;
        int tick = ++clientMirrorTick;
        try {
            publishEntityMirror(clientMirrorPlayers, clientMirrorEntities, clientMirrorBatchBuf, tick, local,
                fallbackMode, MEM1_FLAG_OWN_PLAYER);
            publishPlayerVitals(clientMirrorPlayers, clientMirrorBatchBuf, tick, local, fallbackMode,
                jumpHeld(mc), this.localCrosshair, MEM1_FLAG_OWN_PLAYER);
        } finally {
            clientMirrorPlayers.clear();
        }
    }

    private void publishEntityMirror(
        List<? extends Player> players,
        ArrayList<Entity> entities,
        byte[] buf,
        int tick,
        Player localPlayer,
        GameType localFallbackMode,
        int sourceFlags
    ) {
        int pCount = Math.min(players.size(), MEM1_MAX_PLAYERS);
        int totalEntities = entities.size();
        int cursor = 0;
        boolean first = true;
        do {
            int pc = first ? pCount : 0;
            int playerBytes = pc * (MEM1_PLAYER_BYTES + MEM1_PLAYER_XP_BYTES + MEM1_PLAYER_NAME_MAX_RECORD_BYTES);
            int maxE = Math.min(
                MEM1_MAX_ENTITIES_PER_BATCH,
                Math.max(0, (MEM1_TARGET_BATCH_BYTES - MEM1_HEADER_BYTES - playerBytes) / MEM1_ENTITY_BYTES)
            );
            int ec = Math.min(maxE, totalEntities - cursor);
            // A batch of the own player replaces no snapshot.
            int batchFlags = sourceFlags != 0 ? sourceFlags
                : first ? (MEM1_FLAG_BEGIN_TICK_CLEAR | MEM1_FLAG_COMMIT_PLAYERS) : 0;
            if (pc > 0) {
                batchFlags |= MEM1_FLAG_HAS_PLAYER_XP | MEM1_FLAG_HAS_PLAYER_NAMES;
            }
            putLe32(buf, 0, MEM1_MAGIC);
            putLe16(buf, 4, batchFlags);
            putLe16(buf, 6, pc);
            putLe32(buf, 8, ec);
            putLe32(buf, 12, tick);
            int pos = MEM1_HEADER_BYTES;
            for (int i = 0; i < pc; i++) {
                Player p = players.get(i);
                UUID uuid = p.getUUID();
                putLe64(buf, pos, liveEntityId(p.getId()));
                putLe64(buf, pos + 8, uuid != null ? uuid.getMostSignificantBits() : 0L);
                putLe64(buf, pos + 16, uuid != null ? uuid.getLeastSignificantBits() : 0L);
                putLe64(buf, pos + 24, Double.doubleToRawLongBits(p.getX()));
                putLe64(buf, pos + 32, Double.doubleToRawLongBits(p.getY()));
                putLe64(buf, pos + 40, Double.doubleToRawLongBits(p.getZ()));
                putLe32(buf, pos + 48, Float.floatToRawIntBits(p.getYRot()));
                putLe32(buf, pos + 52, Float.floatToRawIntBits(p.getXRot()));
                putLe32(buf, pos + 56, dimensionId(p.level()));
                buf[pos + 60] = p.getInventory() != null ? (byte) p.getInventory().getSelectedSlot() : 0;
                GameType gm = p.gameMode();
                if (gm == null && p == localPlayer) {
                    gm = localFallbackMode;
                }
                buf[pos + 61] = gm != null ? (byte) gm.getId() : 0;
                buf[pos + 62] = p instanceof ServerPlayer sp ? packRiderInput(sp.getLastClientInput()) : 0;
                buf[pos + 63] = 0;
                pos += MEM1_PLAYER_BYTES;
            }
            for (int i = 0; i < ec; i++) {
                Entity e = entities.get(cursor + i);
                Vec3 vel = e.getDeltaMovement();
                AABB bb = e.getBoundingBox();
                int eFlags = (e.onGround() ? (1 << 0) : 0)
                    | (e.isCrouching() ? (1 << 1) : 0)
                    | (e.isSprinting() ? (1 << 2) : 0)
                    | (e.isSwimming() ? (1 << 3) : 0)
                    | (e.isInvisible() ? (1 << 4) : 0)
                    | (e.isCurrentlyGlowing() ? (1 << 5) : 0)
                    | (e.isOnFire() ? (1 << 6) : 0)
                    | (!e.isAlive() ? (1 << 7) : 0)
                    | (e instanceof Enemy ? (1 << 8) : 0)
                    | (!(e instanceof Enemy) && e instanceof OwnableEntity pet && pet.getOwnerReference() != null ? (1 << 9) : 0);
                float hp = 0.0f;
                if (e instanceof LivingEntity le) {
                    hp = le.getHealth();
                    eFlags |= le.hurtTime > 0 ? (1 << 10) : 0;
                }
                putLe64(buf, pos, liveEntityId(e.getId()));
                putLe64(buf, pos + 8, entityTypeHash(e.getType()));
                putLe32(buf, pos + 16, dimensionId(e.level()));
                putLe32(buf, pos + 20, eFlags);
                putLe64(buf, pos + 24, Double.doubleToRawLongBits(e.getX()));
                putLe64(buf, pos + 32, Double.doubleToRawLongBits(e.getY()));
                putLe64(buf, pos + 40, Double.doubleToRawLongBits(e.getZ()));
                putLe64(buf, pos + 48, Double.doubleToRawLongBits(vel != null ? vel.x : 0.0));
                putLe64(buf, pos + 56, Double.doubleToRawLongBits(vel != null ? vel.y : 0.0));
                putLe64(buf, pos + 64, Double.doubleToRawLongBits(vel != null ? vel.z : 0.0));
                putLe64(buf, pos + 72, Double.doubleToRawLongBits(bb != null ? bb.minX : e.getX()));
                putLe64(buf, pos + 80, Double.doubleToRawLongBits(bb != null ? bb.minY : e.getY()));
                putLe64(buf, pos + 88, Double.doubleToRawLongBits(bb != null ? bb.minZ : e.getZ()));
                putLe64(buf, pos + 96, Double.doubleToRawLongBits(bb != null ? bb.maxX : e.getX()));
                putLe64(buf, pos + 104, Double.doubleToRawLongBits(bb != null ? bb.maxY : e.getY()));
                putLe64(buf, pos + 112, Double.doubleToRawLongBits(bb != null ? bb.maxZ : e.getZ()));
                putLe32(buf, pos + 120, Float.floatToRawIntBits(e.getYRot()));
                putLe32(buf, pos + 124, Float.floatToRawIntBits(e.getXRot()));
                putLe32(buf, pos + 128, Float.floatToRawIntBits(hp));
                putLe32(buf, pos + 132, 0);
                pos += MEM1_ENTITY_BYTES;
            }
            for (int i = 0; i < pc; i++) {
                Player p = players.get(i);
                putLe32(buf, pos, p.experienceLevel);
                putLe32(buf, pos + 4, Float.floatToRawIntBits(p.experienceProgress));
                putLe32(buf, pos + 8, p.totalExperience);
                pos += MEM1_PLAYER_XP_BYTES;
            }
            for (int i = 0; i < pc; i++) {
                Player p = players.get(i);
                // Player.getScoreboardName() returns getGameProfile().name() (stable profile name, no formatting).
                int written = PlayerInvSync.encodePlayerName(p.getScoreboardName(), buf, pos);
                if (written <= 0) {
                    buf[pos] = 0;
                    written = 1;
                }
                pos += written;
            }
            if (!runtime.publishEntityMirrorBatch(buf, 0, pos)) {
                break;
            }
            cursor += ec;
            first = false;
        } while (cursor < totalEntities);
    }

    private long mobEffectHash(Holder<MobEffect> holder) {
        if (holder == null) {
            return 0L;
        }
        MobEffect eff = holder.value();
        if (eff != null) {
            Long cached = mobEffectHashes.get(eff);
            if (cached != null) {
                return cached.longValue();
            }
        }
        Optional<ResourceKey<MobEffect>> rk = holder.unwrapKey();
        Identifier key = rk.isPresent()
            ? rk.get().identifier()
            : (eff != null ? BuiltInRegistries.MOB_EFFECT.getKey(eff) : null);
        long h = key != null ? Xxh64.hash(key.toString(), 0L) : 0L;
        if (eff != null && h != 0L) {
            mobEffectHashes.put(eff, Long.valueOf(h));
        }
        return h;
    }

    private void syncLocalCrosshair(Minecraft mc) {
        if (mc == null || mc.level == null || mc.player == null) {
            if (this.localCrosshair != CrosshairSnapshot.NONE) {
                this.localCrosshair = CrosshairSnapshot.NONE;
            }
            return;
        }
        HitResult hr = mc.hitResult;
        if (hr == null || hr.getType() == HitResult.Type.MISS) {
            if (this.localCrosshair != CrosshairSnapshot.NONE) {
                this.localCrosshair = CrosshairSnapshot.NONE;
            }
            return;
        }
        long peid = liveEntityId(mc.player.getId());
        Vec3 loc = hr.getLocation();
        double lx = loc != null ? loc.x : 0.0;
        double ly = loc != null ? loc.y : 0.0;
        double lz = loc != null ? loc.z : 0.0;
        if (hr.getType() == HitResult.Type.BLOCK && hr instanceof BlockHitResult bhr) {
            BlockPos bp = bhr.getBlockPos();
            Direction dir = bhr.getDirection();
            int face = dir != null ? dir.get3DDataValue() : PlayerInvSync.FACE_NONE;
            this.localCrosshair = new CrosshairSnapshot(
                peid,
                PlayerInvSync.TARGET_BLOCK,
                face,
                lx, ly, lz,
                bp != null ? bp.getX() : 0,
                bp != null ? bp.getY() : 0,
                bp != null ? bp.getZ() : 0,
                0L
            );
        } else if (hr.getType() == HitResult.Type.ENTITY && hr instanceof EntityHitResult ehr) {
            Entity hitEnt = ehr.getEntity();
            long targetEid = hitEnt != null ? liveEntityId(hitEnt.getId()) : 0L;
            this.localCrosshair = new CrosshairSnapshot(
                peid,
                PlayerInvSync.TARGET_ENTITY,
                PlayerInvSync.FACE_NONE,
                lx, ly, lz,
                0, 0, 0,
                targetEid
            );
        } else if (this.localCrosshair != CrosshairSnapshot.NONE) {
            this.localCrosshair = CrosshairSnapshot.NONE;
        }
    }

    private void publishPlayerVitals(
        List<? extends Player> players,
        byte[] buf,
        int tick,
        Player localPlayer,
        GameType localFallbackMode,
        boolean localJumpInput,
        CrosshairSnapshot crosshair,
        int sourceFlags
    ) {
        int pCount = Math.min(players.size(), MEM1_MAX_PLAYERS);
        if (pCount <= 0) {
            return;
        }
        int maxPerBatch = (MEM1_TARGET_BATCH_BYTES - MEM1_HEADER_BYTES - MEM1_PLAYER_VITALS_HEADER_BYTES)
            / PlayerInvSync.PLAYER_VITALS_RECORD_BYTES;
        if (maxPerBatch <= 0) {
            return;
        }
        int idx = 0;
        while (idx < pCount) {
            int n = Math.min(maxPerBatch, pCount - idx);
            int pos = MEM1_HEADER_BYTES + MEM1_PLAYER_VITALS_HEADER_BYTES;
            int writtenCount = 0;
            for (int i = 0; i < n; i++) {
                Player p = players.get(idx + i);
                if (p == null) {
                    continue;
                }
                long eid = liveEntityId(p.getId());
                FoodData foodData = p.getFoodData();
                Abilities abilities = p.getAbilities();
                Vec3 vel = p.getDeltaMovement();
                Entity vehicle = p.getVehicle();
                boolean jumping = p.isJumping();
                if (!jumping && p == localPlayer && localJumpInput) {
                    jumping = true;
                } else if (!jumping && p instanceof ServerPlayer sp) {
                    Input in = sp.getLastClientInput();
                    if (in != null && in.jump()) {
                        jumping = true;
                    }
                }
                int flags = (p.onGround() ? PlayerInvSync.PLAYER_FLAG_ON_GROUND : 0)
                    | (p.horizontalCollision ? PlayerInvSync.PLAYER_FLAG_HORIZONTAL_COLLISION : 0)
                    | (p.isInWater() ? PlayerInvSync.PLAYER_FLAG_IN_WATER : 0)
                    | (p.isInLava() ? PlayerInvSync.PLAYER_FLAG_IN_LAVA : 0)
                    | (p.isShiftKeyDown() ? PlayerInvSync.PLAYER_FLAG_SNEAKING : 0)
                    | (p.isSprinting() ? PlayerInvSync.PLAYER_FLAG_SPRINTING : 0)
                    | (p.isSwimming() ? PlayerInvSync.PLAYER_FLAG_SWIMMING : 0)
                    | (abilities != null && abilities.flying ? PlayerInvSync.PLAYER_FLAG_FLYING : 0)
                    | (p.isSleeping() ? PlayerInvSync.PLAYER_FLAG_SLEEPING : 0)
                    | (p.isDeadOrDying() ? PlayerInvSync.PLAYER_FLAG_DEAD : 0)
                    | (jumping ? PlayerInvSync.PLAYER_FLAG_JUMPING : 0);
                GameType gm;
                if (p instanceof ServerPlayer sp && sp.gameMode != null) {
                    gm = sp.gameMode.getGameModeForPlayer();
                } else {
                    gm = p.gameMode();
                    if (gm == null && p == localPlayer) {
                        gm = localFallbackMode;
                    }
                }
                int gmCode = gm != null ? gm.getId() : PlayerInvSync.GAME_MODE_UNKNOWN;
                CrosshairSnapshot cs = (crosshair != null && crosshair.playerEntityId() != 0L
                    && crosshair.playerEntityId() == eid) ? crosshair : CrosshairSnapshot.NONE;
                int w = PlayerInvSync.encodePlayerVitalsRecord(
                    buf,
                    pos,
                    eid,
                    p.getHealth(),
                    p.getMaxHealth(),
                    p.getAbsorptionAmount(),
                    foodData != null ? foodData.getFoodLevel() : 0,
                    foodData != null ? foodData.getSaturationLevel() : 0.0f,
                    p.getAirSupply(),
                    p.getMaxAirSupply(),
                    p.getArmorValue(),
                    vel != null ? vel.x : 0.0,
                    vel != null ? vel.y : 0.0,
                    vel != null ? vel.z : 0.0,
                    flags,
                    gmCode,
                    vehicle != null ? liveEntityId(vehicle.getId()) : 0L,
                    cs.kind(),
                    cs.x(),
                    cs.y(),
                    cs.z(),
                    cs.bx(),
                    cs.by(),
                    cs.bz(),
                    cs.face(),
                    cs.entityId()
                );
                if (w > 0) {
                    pos += w;
                    writtenCount++;
                }
            }
            if (writtenCount > 0) {
                putLe32(buf, 0, MEM1_MAGIC);
                putLe16(buf, 4, MEM1_FLAG_HAS_PLAYER_VITALS | sourceFlags);
                putLe16(buf, 6, 0);
                putLe32(buf, 8, 0);
                putLe32(buf, 12, tick);
                putLe16(buf, MEM1_HEADER_BYTES, writtenCount);
                putLe16(buf, MEM1_HEADER_BYTES + 2, 0);
                if (!runtime.publishEntityMirrorBatch(buf, 0, pos)) {
                    break;
                }
            }
            idx += n;
        }
    }

    private void publishPlayerEffects(List<? extends Player> players, byte[] buf, int tick) {
        int pCount = Math.min(players.size(), MEM1_MAX_PLAYERS);
        if (pCount <= 0) {
            return;
        }
        int pos = MEM1_HEADER_BYTES + MEM1_PLAYER_EFFECTS_HEADER_BYTES;
        int queued = 0;
        for (int i = 0; i < pCount; i++) {
            Player p = players.get(i);
            if (p == null) {
                continue;
            }
            Collection<MobEffectInstance> activeEffs = p.getActiveEffects();
            int est = activeEffs != null ? Math.min(activeEffs.size(), PlayerInvSync.PLAYER_MAX_EFFECTS) : 0;
            int maxNeed = PlayerInvSync.PLAYER_EFFECTS_ENTRY_HEADER_BYTES + est * PlayerInvSync.PLAYER_EFFECT_BYTES;
            if (queued > 0 && pos + maxNeed > MEM1_TARGET_BATCH_BYTES) {
                if (!flushPlayerEffectsBatch(buf, pos, queued, tick)) {
                    return;
                }
                pos = MEM1_HEADER_BYTES + MEM1_PLAYER_EFFECTS_HEADER_BYTES;
                queued = 0;
            }
            if (pos + maxNeed > buf.length) {
                continue;
            }
            int entryStart = pos;
            int effPos = entryStart + PlayerInvSync.PLAYER_EFFECTS_ENTRY_HEADER_BYTES;
            int effCount = 0;
            if (activeEffs != null && est > 0) {
                for (MobEffectInstance inst : activeEffs) {
                    if (effCount >= PlayerInvSync.PLAYER_MAX_EFFECTS || effPos + PlayerInvSync.PLAYER_EFFECT_BYTES > buf.length) {
                        break;
                    }
                    if (inst == null) {
                        continue;
                    }
                    long h = mobEffectHash(inst.getEffect());
                    if (h == 0L) {
                        continue;
                    }
                    int dur = inst.isInfiniteDuration() ? -1 : inst.getDuration();
                    int w = PlayerInvSync.encodePlayerEffect(buf, effPos, h, inst.getAmplifier(), dur);
                    if (w > 0) {
                        effPos += w;
                        effCount++;
                    }
                }
            }
            if (PlayerInvSync.encodePlayerEffectsEntryHeader(buf, entryStart, liveEntityId(p.getId()), effCount) > 0) {
                pos = effPos;
                queued++;
            }
        }
        if (queued > 0) {
            flushPlayerEffectsBatch(buf, pos, queued, tick);
        }
    }

    private boolean flushPlayerEffectsBatch(byte[] buf, int totalLen, int playerCount, int tick) {
        putLe32(buf, 0, MEM1_MAGIC);
        putLe16(buf, 4, MEM1_FLAG_HAS_PLAYER_EFFECTS);
        putLe16(buf, 6, 0);
        putLe32(buf, 8, 0);
        putLe32(buf, 12, tick);
        putLe16(buf, MEM1_HEADER_BYTES, playerCount);
        putLe16(buf, MEM1_HEADER_BYTES + 2, 0);
        return runtime.publishEntityMirrorBatch(buf, 0, totalLen);
    }

    private void publishPlayerMining(
        List<? extends Player> players,
        byte[] buf,
        Mc264BlockFacts.MiningScratch scratch,
        int tick
    ) {
        int pCount = Math.min(players.size(), MEM1_MAX_PLAYERS);
        if (pCount == 0) {
            return;
        }
        int maxEntry = PlayerInvSync.PLAYER_MINING_ENTRY_HEADER_BYTES
            + PlayerInvSync.PLAYER_TOTAL_SLOTS * PlayerInvSync.PLAYER_MINING_SLOT_BYTES;
        int pos = MEM1_HEADER_BYTES + MEM1_PLAYER_MINING_HEADER_BYTES;
        int queued = 0;
        for (int i = 0; i < pCount; i++) {
            Player p = players.get(i);
            if (p == null) {
                continue;
            }
            if (queued > 0 && pos + maxEntry > MEM1_TARGET_BATCH_BYTES) {
                flushPlayerMiningBatch(buf, pos, queued, tick);
                pos = MEM1_HEADER_BYTES + MEM1_PLAYER_MINING_HEADER_BYTES;
                queued = 0;
            }
            int w = Mc264BlockFacts.encodePlayerMiningEntry(p, liveEntityId(p.getId()), scratch, buf, pos);
            if (w > 0) {
                pos += w;
                queued++;
            }
        }
        if (queued > 0) {
            flushPlayerMiningBatch(buf, pos, queued, tick);
        }
    }

    private boolean flushPlayerMiningBatch(byte[] buf, int totalLen, int playerCount, int tick) {
        putLe32(buf, 0, MEM1_MAGIC);
        putLe16(buf, 4, MEM1_FLAG_HAS_PLAYER_MINING);
        putLe16(buf, 6, 0);
        putLe32(buf, 8, 0);
        putLe32(buf, 12, tick);
        putLe16(buf, MEM1_HEADER_BYTES, playerCount);
        putLe16(buf, MEM1_HEADER_BYTES + 2, 0);
        return runtime.publishEntityMirrorBatch(buf, 0, totalLen);
    }

    private void syncClientPlayerInventory(Player player) {
        if (player == null) {
            return;
        }
        encodePlayerInventory(player, clientInvBuf, 0);
        runtime.publishPlayerInventory(clientInvBuf, 0);
    }

    private void syncServerPlayerInventories(List<ServerPlayer> players, int tick) {
        OffHeapRegion frame = runtime.hostFrame();
        long localEid = (!runtime.isDedicatedServer() && frame != null && frame.address() != 0L)
            ? frame.getLong(HostAbi.HF_LOCAL_PLAYER_ENTITY)
            : 0L;
        int pCount = Math.min(players.size(), MEM1_MAX_PLAYERS);
        int queued = 0;
        int pos = MEM1_HEADER_BYTES + MEM1_PLAYER_INV_HEADER_BYTES;
        byte[] batch = serverInvBatchBuf;
        for (int i = 0; i < pCount; i++) {
            ServerPlayer sp = players.get(i);
            long eid = liveEntityId(sp.getId());
            runtime.playerInvSync().registerPlayer(eid);
            encodePlayerInventory(sp, serverInvBuf, 0);
            if (localEid != 0L && eid == localEid) {
                runtime.publishPlayerInventory(serverInvBuf, 0);
                continue;
            }
            long snapHash = Xxh64.hash(serverInvBuf, 0, PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES, 0L);
            Long key = Long.valueOf(eid);
            Long prevHash = serverPlayerInvHashes.get(key);
            if (prevHash != null && prevHash.longValue() == snapHash) {
                continue;
            }
            Integer prevGen = serverPlayerInvGens.get(key);
            int nextGen = PlayerInvSync.nextInvGen(prevGen != null ? prevGen.intValue() : 0);
            putLe64(batch, pos, eid);
            putLe32(batch, pos + 8, nextGen);
            putLe32(batch, pos + 12, 0);
            System.arraycopy(serverInvBuf, 0, batch, pos + 16, PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES);
            serverPlayerInvHashes.put(key, Long.valueOf(snapHash));
            serverPlayerInvGens.put(key, Integer.valueOf(nextGen));
            pos += MEM1_PLAYER_INV_BYTES;
            queued++;
            if (queued == MEM1_MAX_PLAYER_INV_PER_BATCH) {
                flushServerPlayerInvBatch(batch, queued, tick);
                queued = 0;
                pos = MEM1_HEADER_BYTES + MEM1_PLAYER_INV_HEADER_BYTES;
            }
        }
        if (queued > 0) {
            flushServerPlayerInvBatch(batch, queued, tick);
        }
    }

    private void flushServerPlayerInvBatch(byte[] batch, int count, int tick) {
        int totalLen = MEM1_HEADER_BYTES + MEM1_PLAYER_INV_HEADER_BYTES + count * MEM1_PLAYER_INV_BYTES;
        putLe32(batch, 0, MEM1_MAGIC);
        putLe16(batch, 4, MEM1_FLAG_HAS_PLAYER_INV);
        putLe16(batch, 6, 0);
        putLe32(batch, 8, 0);
        putLe32(batch, 12, tick);
        putLe16(batch, MEM1_HEADER_BYTES, count);
        putLe16(batch, MEM1_HEADER_BYTES + 2, 0);
        if (!runtime.publishEntityMirrorBatch(batch, 0, totalLen)) {
            // Force retry on the next tick for any player whose batch could not be enqueued.
            int pos = MEM1_HEADER_BYTES + MEM1_PLAYER_INV_HEADER_BYTES;
            for (int i = 0; i < count; i++) {
                long eid = getLe64(batch, pos);
                serverPlayerInvHashes.remove(Long.valueOf(eid));
                pos += MEM1_PLAYER_INV_BYTES;
            }
        }
    }

    private static long getLe64(byte[] buf, int off) {
        return (buf[off] & 0xFFL)
            | ((buf[off + 1] & 0xFFL) << 8)
            | ((buf[off + 2] & 0xFFL) << 16)
            | ((buf[off + 3] & 0xFFL) << 24)
            | ((buf[off + 4] & 0xFFL) << 32)
            | ((buf[off + 5] & 0xFFL) << 40)
            | ((buf[off + 6] & 0xFFL) << 48)
            | ((buf[off + 7] & 0xFFL) << 56);
    }

    private void syncRemoteServerWorldDir(Minecraft mc) {
        ServerData sd = mc.getCurrentServer();
        ClientPacketListener conn = mc.getConnection();
        if (sd == null && conn != null) {
            sd = conn.getServerData();
        }
        String rawAddr = sd != null ? sd.ip : null;
        String fallbackName = sd != null ? sd.name : null;
        boolean isLan = sd != null && sd.isLan();
        boolean isRealm = sd != null && sd.isRealm();
        String key = HostCoreRuntime.remoteServerDirKey(rawAddr, fallbackName, isLan, isRealm);
        if (key.equals(this.activeRemoteServerKey) && this.activeRemoteServerDir != null) {
            return;
        }
        if (this.activeRemoteServerDir != null) {
            leaveRemoteServer();
        }
        Path dir = runtime.remoteServerWorldDir(rawAddr, fallbackName, isLan, isRealm);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            runtime.diagnostics().warn("REMOTE_WORLD_DIR_FAIL",
                "Failed creating remote server save directory " + dir + ": " + e.getMessage());
        }
        this.activeRemoteServerKey = key;
        this.activeRemoteServerDir = dir;
        this.remoteSaveTickCounter = 0;
        runtime.publishSessionState(false, true);
        worldIdentity.republish(runtime);
        runtime.onWorldLoad(dir);
        this.clientEntityExtras.resetLocal();
        this.lastClientWorldInfoSet = false;
        this.lastClientWorldInfoHash = 0L;
        this.clientSignSync.requestFullScanAfterWorldLoad();
        this.clientBlockAcks.markUnpublished();
    }

    private void leaveRemoteServer() {
        boolean hadRemote = this.activeRemoteServerDir != null;
        this.activeRemoteServerKey = null;
        this.activeRemoteServerDir = null;
        this.remoteSaveTickCounter = 0;
        this.clientMirrorPlayers.clear();
        this.clientMirrorEntities.clear();
        this.lastTagsClientLevel = null;
        this.lastToolsClientLevel = null;
        this.clientItemDetails.resetLocal();
        this.menuItemDetails.resetLocal();
        this.clientEntityExtras.resetLocal();
        this.resetClientWorldMetaLocal();
        this.resetClientBlockAcksAndPublish(null);
        if (this.clientRecipes != null) {
            this.clientRecipes.resetLocal();
        }
        if (!hadRemote && this.server != null) {
            // Integrated server is still active or tearing down on its own thread; onServerStop
            // clears this.server only after runtime.onServerStop clears worldDir.
            return;
        }
        clearPatchMetaCache();
        resetDynamicRegistryIdsLocal();
        runtime.onDisconnect();
        this.clientBlockAcks.markUnpublished();
    }

    @Override
    public boolean onServerCommand(int opcode, int flags, byte[] payload, int offset, int length) {
        MinecraftServer srv = this.server;
        if (srv == null || payload == null || offset < 0 || length < 0 || offset > payload.length - length) {
            return false;
        }
        return switch (opcode) {
            case HostAbi.CMD_EXEC -> {
                String cmd = new String(payload, offset, length, java.nio.charset.StandardCharsets.UTF_8);
                if (cmd.isBlank()) {
                    yield true;
                }
                if (!srv.isDedicatedServer()) {
                    // `save-all` is registered only on dedicated servers in 26.4.1; run
                    // MinecraftServer.saveEverything directly on IntegratedServer (its
                    // saveAllChunks call still fires the onServerSave tail hook).
                    String bare = cmd.trim();
                    if (bare.startsWith("/")) {
                        bare = bare.substring(1).trim();
                    }
                    if ("save-all".equals(bare) || "save-all flush".equals(bare)) {
                        boolean flush = "save-all flush".equals(bare);
                        if (!srv.saveEverything(false, flush, true)) {
                            runtime.diagnostics().warn("CMD_EXEC_FAIL", "Command failed (result=0): " + cmd);
                        }
                        yield true;
                    }
                }
                CommandSourceStack src = srv.createCommandSourceStack().withCallback((ok, result) -> {
                    if (!ok) {
                        runtime.diagnostics().warn("CMD_EXEC_FAIL", "Command failed (result=" + result + "): " + cmd);
                    }
                });
                srv.getCommands().performPrefixedCommand(src, cmd);
                yield true;
            }
            case HostAbi.CMD_CHAT -> {
                String msg = new String(payload, offset, length, java.nio.charset.StandardCharsets.UTF_8);
                srv.getPlayerList().broadcastSystemMessage(net.minecraft.network.chat.Component.literal(msg), false);
                yield true;
            }
            case HostAbi.CMD_SET_BLOCK -> {
                int dim;
                int x;
                int y;
                int z;
                int stateId;
                if (length == 20) {
                    dim = le32(payload, offset);
                    x = le32(payload, offset + 4);
                    y = le32(payload, offset + 8);
                    z = le32(payload, offset + 12);
                    stateId = le32(payload, offset + 16);
                } else if (length == 16) {
                    dim = 0;
                    x = le32(payload, offset);
                    y = le32(payload, offset + 4);
                    z = le32(payload, offset + 8);
                    stateId = le32(payload, offset + 12);
                } else {
                    yield false;
                }
                ServerLevel lvl = levelForDim(dim);
                if (lvl == null) {
                    runtime.diagnostics().error("CMD_SET_BLOCK_NO_DIM", "CMD_SET_BLOCK unknown dim=" + dim);
                    yield true;
                }
                BlockState state = resolveBlockState(stateId, "CMD_SET_BLOCK");
                if (state == null) {
                    yield true;
                }
                applyServerBlockWrite(lvl, x, y, z, state);
                yield true;
            }
            case HostAbi.CMD_BLOCK_BATCH -> {
                handleBlockBatchCommand(payload, offset, length);
                yield true;
            }
            case HostAbi.CMD_DROP_ITEMS -> {
                handleDropItemsCommand(payload, offset, length);
                yield true;
            }
            case HostAbi.CMD_STORAGE_TRANSFER -> {
                handleStorageTransferCommand(flags, payload, offset, length);
                yield true;
            }
            case HostAbi.CMD_ENTITY_SPAWN -> {
                if (length < 40) {
                    yield false;
                }
                int wireDefId = le32(payload, offset);
                int dim = le32(payload, offset + 4);
                double x = Double.longBitsToDouble(le64(payload, offset + 8));
                double y = Double.longBitsToDouble(le64(payload, offset + 16));
                double z = Double.longBitsToDouble(le64(payload, offset + 24));
                long transientId = le64(payload, offset + 32);
                if (wireDefId <= 0 || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
                    yield false;
                }
                ServerLevel lvl = levelForDim(dim);
                if (lvl == null) {
                    yield false;
                }
                int defId = wireDefId - 1;
                EntityType<MarrowEntity> type = registeredEntitiesByDefId.get(defId);
                if (type == null) {
                    yield false;
                }
                McntDefs.EntityDef ed = registeredEntityDefsByType.get(type);
                MarrowEntity ent = ed != null
                    ? new MarrowEntity(type, lvl, defId, transientId, ed.seats, ed.noSneakDismount, ed.flags)
                    : new MarrowEntity(type, lvl, defId, transientId);
                ent.setPos(x, y, z);
                if (!lvl.addFreshEntity(ent)) {
                    yield false;
                }
                if (transientId != 0L) {
                    transientToMcId.put(transientId, ent.getId());
                }
                yield true;
            }
            case HostAbi.CMD_ENTITY_SYNC -> {
                if (length < 6) {
                    yield false;
                }
                int mcId = le32(payload, offset);
                int mask = le16(payload, offset + 4);
                if ((mask & SYNC_ENTITY_MOUNT) != 0) {
                    if (length < 28) {
                        yield false;
                    }
                    long riderBits = le64(payload, offset + 8);
                    long vehicleBits = le64(payload, offset + 16);
                    int seat = le32(payload, offset + 24);
                    if (seat < 0 || seat >= McntDefs.MAX_ENTITY_SEATS || riderBits == 0L || vehicleBits == 0L || riderBits == vehicleBits) {
                        runtime.diagnostics().warn("ENTITY_MOUNT_FAIL",
                            "Rejected entity_mount(rider=0x" + Long.toHexString(riderBits)
                                + ", vehicle=0x" + Long.toHexString(vehicleBits)
                                + ", seat=" + seat + "): invalid arguments");
                        yield false;
                    }
                    Entity rider = resolveTargetEntity(srv, riderBits, (int) riderBits);
                    Entity vehicle = resolveTargetEntity(srv, vehicleBits, (int) vehicleBits);
                    if (rider == null || vehicle == null || rider == vehicle || rider.level() != vehicle.level()) {
                        String reason = rider == null ? "rider not found"
                            : vehicle == null ? "vehicle not found"
                            : rider == vehicle ? "self-mount"
                            : "rider and vehicle are in different dimensions";
                        runtime.diagnostics().warn("ENTITY_MOUNT_FAIL",
                            "Rejected entity_mount(rider=0x" + Long.toHexString(riderBits)
                                + ", vehicle=0x" + Long.toHexString(vehicleBits)
                                + ", seat=" + seat + "): " + reason);
                        yield false;
                    }
                    if (vehicle instanceof MarrowEntity me) {
                        boolean mounted = me.mountInSeat(rider, seat);
                        if (!mounted) {
                            runtime.diagnostics().warn("ENTITY_MOUNT_FAIL",
                                "mountInSeat failed for rider=" + rider.getId()
                                    + " vehicle=" + me.getId()
                                    + " defId=" + me.marrowDefId()
                                    + " seat=" + seat + "/" + me.seats().size()
                                    + " saveable=" + me.isSaveable()
                                    + " (" + me.describeMountFailure(rider, seat) + ")");
                        }
                        yield mounted;
                    }
                    boolean mounted = seat == 0 && rider.startRiding(vehicle, false, true);
                    if (!mounted) {
                        runtime.diagnostics().warn("ENTITY_MOUNT_FAIL",
                            "startRiding failed for rider=" + rider.getId()
                                + " vehicle=" + vehicle.getId()
                                + " seat=" + seat
                                + " canSerialize=" + vehicle.getType().canSerialize());
                    }
                    yield mounted;
                }
                if ((mask & SYNC_ENTITY_DISMOUNT) != 0) {
                    if (length < 16) {
                        yield false;
                    }
                    long riderBits = le64(payload, offset + 8);
                    Entity rider = resolveTargetEntity(srv, riderBits, (int) riderBits);
                    if (rider == null || !rider.isPassenger()) {
                        yield false;
                    }
                    rider.stopRiding();
                    yield true;
                }
                if ((mask & SYNC_ENTITY_POSE) != 0) {
                    if (length < 48) {
                        yield false;
                    }
                    long entityBits = le64(payload, offset + 8);
                    double x = Double.longBitsToDouble(le64(payload, offset + 16));
                    double y = Double.longBitsToDouble(le64(payload, offset + 24));
                    double z = Double.longBitsToDouble(le64(payload, offset + 32));
                    float yaw = Float.intBitsToFloat(le32(payload, offset + 40));
                    float pitch = Float.intBitsToFloat(le32(payload, offset + 44));
                    if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                        || !Float.isFinite(yaw) || !Float.isFinite(pitch)) {
                        yield false;
                    }
                    Entity target = resolveTargetEntity(srv, entityBits, (int) entityBits);
                    if (target == null) {
                        yield false;
                    }
                    if (target instanceof ServerPlayer sp) {
                        yield sp.teleportTo(sp.level(), x, y, z, java.util.Set.of(), yaw, pitch, false);
                    }
                    target.setPos(x, y, z);
                    target.setYRot(yaw);
                    target.setXRot(pitch);
                    if (target instanceof LivingEntity le) {
                        le.setYBodyRot(yaw);
                        le.setYHeadRot(yaw);
                    }
                    target.setDeltaMovement(Vec3.ZERO);
                    target.resetFallDistance();
                    for (Entity passenger : target.getPassengers()) {
                        target.positionRider(passenger);
                    }
                    yield true;
                }
                if ((mask & SYNC_ENTITY_VELOCITY) != 0) {
                    if (length < 28) {
                        yield false;
                    }
                    long entityBits = le64(payload, offset + 8);
                    float vx = Float.intBitsToFloat(le32(payload, offset + 16));
                    float vy = Float.intBitsToFloat(le32(payload, offset + 20));
                    float vz = Float.intBitsToFloat(le32(payload, offset + 24));
                    if (entityBits == 0L || !Float.isFinite(vx) || !Float.isFinite(vy) || !Float.isFinite(vz)) {
                        yield false;
                    }
                    Entity target = resolveTargetEntity(srv, entityBits, (int) entityBits);
                    if (target == null || target.isRemoved() || target instanceof ServerPlayer) {
                        yield false;
                    }
                    target.setDeltaMovement(vx, vy, vz);
                    target.needsSync = true;
                    target.syncVelocity = true;
                    yield true;
                }
                if ((mask & SYNC_PLAYER_LOCOMOTION) == 0 || length < 34) {
                    yield false;
                }
                int moveFlags = le32(payload, offset + 6);
                float flySpeed = Float.intBitsToFloat(le32(payload, offset + 10));
                float walkMult = Float.intBitsToFloat(le32(payload, offset + 14));
                float stepH = Float.intBitsToFloat(le32(payload, offset + 18));
                float vx = Float.intBitsToFloat(le32(payload, offset + 22));
                float vy = Float.intBitsToFloat(le32(payload, offset + 26));
                float vz = Float.intBitsToFloat(le32(payload, offset + 30));
                Entity target = resolveTargetEntity(srv, Integer.toUnsignedLong(mcId), mcId);
                if (target == null) {
                    yield false;
                }
                applyPlayerLocomotion(target, moveFlags, flySpeed, walkMult, stepH, vx, vy, vz);
                yield true;
            }
            case HostAbi.CMD_APPLY_DAMAGE -> {
                if (length < 24) {
                    yield false;
                }
                int targetId = le32(payload, offset);
                float amount = Float.intBitsToFloat(le32(payload, offset + 4));
                long damageTypeHash = le64(payload, offset + 8);
                long attackerBits = le64(payload, offset + 16);
                if (!Float.isFinite(amount) || amount <= 0.0f) {
                    yield true;
                }
                Entity target = resolveTargetEntity(srv, Integer.toUnsignedLong(targetId), targetId);
                if (target == null || !(target.level() instanceof ServerLevel lvl)) {
                    yield false;
                }
                Entity attacker = attackerBits != 0L ? resolveTargetEntity(srv, attackerBits, (int) attackerBits) : null;
                Map<Long, Holder.Reference<DamageType>> dtMap = ensureDamageTypes(srv);
                Holder.Reference<DamageType> dt = damageTypeHash != 0L ? dtMap.get(damageTypeHash) : null;
                if (dt == null && attacker != null) {
                    dt = dtMap.get(GENERIC_DAMAGE_HASH);
                }
                DamageSource src = dt != null
                    ? (attacker != null ? new DamageSource(dt, attacker) : new DamageSource(dt))
                    : lvl.damageSources().generic();
                target.hurtServer(lvl, src, amount);
                yield true;
            }
            case HostAbi.CMD_EFFECT_SYNC -> {
                if (length < 16) {
                    yield false;
                }
                int targetId = le32(payload, offset);
                int effectId = le16(payload, offset + 4);
                int amplifier = payload[offset + 6] & 0xFF;
                int effFlags = payload[offset + 7] & 0xFF;
                int duration = le32(payload, offset + 8);
                String idStr;
                if (effectId >= 1 && effectId < McntDefs.EFFECT_WIRE_ID_BASE) {
                    idStr = HostCoreRuntime.canonicalVanillaEffectId(effectId);
                } else if (effectId >= McntDefs.EFFECT_WIRE_ID_BASE) {
                    McntDefs.EffectDef[] effDefs = runtime.effectDefs();
                    int idx = effectId - McntDefs.EFFECT_WIRE_ID_BASE;
                    idStr = (idx >= 0 && idx < effDefs.length) ? effDefs[idx].id : null;
                } else {
                    idStr = null;
                }
                if (idStr == null) {
                    yield false;
                }
                Identifier effIdent = Identifier.tryParse(idStr);
                if (effIdent == null) {
                    yield false;
                }
                Optional<Holder.Reference<MobEffect>> holderOpt = BuiltInRegistries.MOB_EFFECT.get(effIdent);
                if (holderOpt.isEmpty()) {
                    yield false;
                }
                Entity target = resolveTargetEntity(srv, Integer.toUnsignedLong(targetId), targetId);
                if (!(target instanceof LivingEntity living)) {
                    yield false;
                }
                if (duration <= 0) {
                    living.removeEffect(holderOpt.get());
                } else {
                    boolean ambient = (effFlags & 1) != 0;
                    boolean showParticles = (effFlags & 2) != 0;
                    living.addEffect(new MobEffectInstance(holderOpt.get(), duration, amplifier, ambient, showParticles));
                }
                yield true;
            }
            case HostAbi.CMD_TELEPORT -> {
                if (length < 40) {
                    yield false;
                }
                double x = Double.longBitsToDouble(le64(payload, offset));
                double y = Double.longBitsToDouble(le64(payload, offset + 8));
                double z = Double.longBitsToDouble(le64(payload, offset + 16));
                int dim = le32(payload, offset + 24);
                float yaw = Float.intBitsToFloat(le32(payload, offset + 28));
                float pitch = Float.intBitsToFloat(le32(payload, offset + 32));
                int playerId = le32(payload, offset + 36);
                if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                    || !Float.isFinite(yaw) || !Float.isFinite(pitch)) {
                    yield false;
                }
                ServerLevel dst = levelForDim(dim);
                if (dst == null) {
                    yield false;
                }
                for (ServerPlayer sp : srv.getPlayerList().getPlayers()) {
                    if (playerId == 0 || sp.getId() == playerId) {
                        yield sp.teleportTo(dst, x, y, z, java.util.Set.of(), yaw, pitch, false);
                    }
                }
                yield false;
            }
            case HostAbi.CMD_ENTITY_DESPAWN -> {
                if (length < 8) {
                    yield false;
                }
                long rawId = le64(payload, offset);
                Entity target = resolveTargetEntity(srv, rawId, (int) rawId);
                if ((rawId >>> 32) == TRANSIENT_ENTITY_GEN) {
                    transientToMcId.remove(rawId);
                }
                if (target instanceof ServerPlayer) {
                    // Runtime optimistically drops the entity from EntityMirror; resend its EEX1 extras.
                    serverEntityExtras.invalidate(liveEntityId(target.getId()));
                } else if (target != null) {
                    target.discard();
                    yield true;
                }
                yield false;
            }
            case HostAbi.CMD_ACT -> acts.accept(srv, flags, payload, offset, length);
            case HostAbi.CMD_CHUNK_FORCE -> {
                if (length < HostAbi.CMD_CHUNK_FORCE_BYTES) {
                    yield false;
                }
                int dim = le32(payload, offset + HostAbi.CMD_CHUNK_FORCE_OFF_DIM);
                int cx = le32(payload, offset + HostAbi.CMD_CHUNK_FORCE_OFF_CX);
                int cz = le32(payload, offset + HostAbi.CMD_CHUNK_FORCE_OFF_CZ);
                boolean force = payload[offset + HostAbi.CMD_CHUNK_FORCE_OFF_FORCE] != 0;
                ServerLevel lvl = levelForDim(dim);
                if (lvl == null) {
                    yield false;
                }
                lvl.setChunkForced(cx, cz, force);
                yield true;
            }
            case HostAbi.CMD_CONSUME_HELD -> {
                handleConsumeHeldCommand(srv, payload, offset, length);
                yield true;
            }
            default -> false;
        };
    }

    @Override
    public boolean onApplyInventoryCommand(PlayerInvSync.ValidatedCommand command) {
        if (command == null || !command.isAccepted()) {
            return false;
        }
        int opcode = command.opcode();
        String opName = switch (opcode) {
            case HostAbi.CMD_SET_PLAYER_SLOT -> "CMD_SET_PLAYER_SLOT";
            case HostAbi.CMD_SET_CARRIED -> "CMD_SET_CARRIED";
            case HostAbi.CMD_DROP_ITEM -> "CMD_DROP_ITEM";
            default -> null;
        };
        if (opName == null) {
            return false;
        }
        MinecraftServer srv = this.server;
        if (srv == null) {
            runtime.diagnostics().error(opName + "_NO_SERVER", opName + " ignored: no active MinecraftServer");
            return false;
        }
        long pid = command.playerEntityId();
        Entity target = resolveTargetEntity(srv, pid, (int) pid);
        if (!(target instanceof ServerPlayer sp)) {
            runtime.diagnostics().error(opName + "_NO_PLAYER", opName + " unknown playerEntityId=" + pid);
            return false;
        }
        return switch (opcode) {
            case HostAbi.CMD_SET_PLAYER_SLOT -> {
                Inventory inv = sp.getInventory();
                int slot = command.slot();
                if (inv == null || slot < 0 || slot >= PlayerInvSync.PLAYER_INV_SLOTS || slot >= inv.getContainerSize()) {
                    runtime.diagnostics().error(
                        "CMD_SET_PLAYER_SLOT_BAD_SLOT",
                        "CMD_SET_PLAYER_SLOT out-of-range slot=" + slot + " player=" + pid
                    );
                    yield false;
                }
                ItemStack stack = command.isEmptyStack()
                    ? ItemStack.EMPTY
                    : resolveInventoryCommandStack(command, opName);
                if (stack == null) {
                    yield false;
                }
                inv.setItem(slot, stack);
                inv.setChanged();
                AbstractContainerMenu activeMenu = sp.containerMenu;
                if (activeMenu != null) {
                    activeMenu.broadcastChanges();
                }
                AbstractContainerMenu invMenu = sp.inventoryMenu;
                if (invMenu != null && invMenu != activeMenu) {
                    invMenu.broadcastChanges();
                }
                if (!command.isEmptyStack() && stack.getCount() != command.count()) {
                    forceRepublishServerPlayerInventory(sp, liveEntityId(sp.getId()));
                }
                yield true;
            }
            case HostAbi.CMD_SET_CARRIED -> {
                AbstractContainerMenu activeMenu = sp.containerMenu;
                if (activeMenu == null) {
                    runtime.diagnostics().error(
                        "CMD_SET_CARRIED_NO_MENU",
                        "CMD_SET_CARRIED missing containerMenu for player=" + pid
                    );
                    yield false;
                }
                ItemStack stack = command.isEmptyStack()
                    ? ItemStack.EMPTY
                    : resolveInventoryCommandStack(command, opName);
                if (stack == null) {
                    yield false;
                }
                activeMenu.setCarried(stack);
                activeMenu.broadcastChanges();
                if (!command.isEmptyStack() && stack.getCount() != command.count()) {
                    forceRepublishServerPlayerInventory(sp, liveEntityId(sp.getId()));
                }
                yield true;
            }
            case HostAbi.CMD_DROP_ITEM -> {
                if (command.isEmptyStack()) {
                    yield false;
                }
                ItemStack stack = resolveInventoryCommandStack(command, opName);
                if (stack == null) {
                    yield false;
                }
                ItemEntity dropped = sp.drop(stack, false, Prediction.SERVER_ONLY);
                if (dropped == null) {
                    runtime.diagnostics().error(
                        "CMD_DROP_ITEM_SPAWN_FAIL",
                        "CMD_DROP_ITEM failed to spawn ItemEntity for player=" + pid
                    );
                    yield false;
                }
                yield true;
            }
            default -> false;
        };
    }

    @Override
    public void onInventoryCommandRejected(int opcode, long playerEntityId) {
        if (playerEntityId == 0L) {
            return;
        }
        serverPlayerInvHashes.remove(Long.valueOf(playerEntityId));
        MinecraftServer srv = this.server;
        if (srv == null) {
            return;
        }
        Entity target = resolveTargetEntity(srv, playerEntityId, (int) playerEntityId);
        if (target instanceof ServerPlayer sp) {
            forceRepublishServerPlayerInventory(sp, liveEntityId(sp.getId()));
        }
    }

    private void forceRepublishServerPlayerInventory(ServerPlayer sp, long eid) {
        Long key = Long.valueOf(eid);
        serverPlayerInvHashes.remove(key);
        encodePlayerInventory(sp, serverInvBuf, 0);
        OffHeapRegion frame = runtime.hostFrame();
        long localEid = (!runtime.isDedicatedServer() && frame != null && frame.address() != 0L)
            ? frame.getLong(HostAbi.HF_LOCAL_PLAYER_ENTITY)
            : 0L;
        if (runtime.isWorldReadActive()) {
            serverItemDetails.syncSinglePlayer(sp, eid, false, runtime);
        }
        if (localEid != 0L && eid == localEid) {
            runtime.publishPlayerInventory(serverInvBuf, 0, true);
            return;
        }
        long snapHash = Xxh64.hash(serverInvBuf, 0, PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES, 0L);
        Integer prevGen = serverPlayerInvGens.get(key);
        int nextGen = PlayerInvSync.nextInvGen(prevGen != null ? prevGen.intValue() : 0);
        byte[] batch = serverInvBatchBuf;
        int pos = MEM1_HEADER_BYTES + MEM1_PLAYER_INV_HEADER_BYTES;
        putLe64(batch, pos, eid);
        putLe32(batch, pos + 8, nextGen);
        putLe32(batch, pos + 12, 0);
        System.arraycopy(serverInvBuf, 0, batch, pos + 16, PlayerInvSync.PLAYER_INV_SNAPSHOT_BYTES);
        serverPlayerInvHashes.put(key, Long.valueOf(snapHash));
        serverPlayerInvGens.put(key, Integer.valueOf(nextGen));
        flushServerPlayerInvBatch(batch, 1, mirrorTick);
    }

    ItemStack resolveInventoryCommandStack(PlayerInvSync.ValidatedCommand command, String opName) {
        int requested = command.count();
        if (requested <= 0) {
            runtime.diagnostics().error(
                opName + "_BAD_COUNT",
                opName + " rejected non-positive count=" + requested
            );
            return null;
        }
        Item item = resolveItemByHash(command.itemHash());
        if (item == null || item == Items.AIR) {
            runtime.diagnostics().error(
                opName + "_UNKNOWN_ITEM",
                opName + " unknown itemHash=0x" + Long.toHexString(command.itemHash())
            );
            return null;
        }
        ItemStack stack = buildItemStack(item, command.itemHash(), 1, command.metaId(), opName + "_META");
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        int maxStack = Math.max(1, stack.getMaxStackSize());
        if (requested > maxStack) {
            runtime.diagnostics().error(
                opName + "_OVER_MAX_STACK",
                opName + " rejected count=" + requested + " exceeding maxStack=" + maxStack
                    + " for itemHash=0x" + Long.toHexString(command.itemHash())
            );
            return null;
        }
        if (requested != 1) {
            stack.setCount(requested);
        }
        return stack;
    }

    private void ensureItemIndex() {
        int size = BuiltInRegistries.ITEM.size();
        if (itemByHash != null && itemById28 != null && itemIndexRegistrySize == size) {
            return;
        }
        HashMap<Long, Item> byHash = new HashMap<>(Math.max(64, size * 2));
        HashMap<Integer, Item> byId28 = new HashMap<>(Math.max(64, size * 2));
        for (Item item : BuiltInRegistries.ITEM) {
            Identifier key = BuiltInRegistries.ITEM.getKey(item);
            if (key == null) {
                continue;
            }
            long hash = Xxh64.hash(key.toString());
            byHash.put(hash, item);
            byId28.putIfAbsent(HostCoreRuntime.foldResourceId28(hash), item);
        }
        this.itemByHash = byHash;
        this.itemById28 = byId28;
        this.itemIndexRegistrySize = size;
    }

    Item resolveItemByHash(long itemHash) {
        if (itemHash == 0L) {
            return null;
        }
        ensureItemIndex();
        Map<Long, Item> byHash = this.itemByHash;
        return byHash != null ? byHash.get(itemHash) : null;
    }

    /** Resolves a plain {@code Xxh64} item ID hash or packed {@code ResourceKey} for UI icon baking. */
    ItemStack resolveItemStackForIcon(long keyBits) {
        if (keyBits == 0L) {
            return ItemStack.EMPTY;
        }
        ensureItemIndex();
        Item item = itemByHash.get(keyBits);
        if (item != null) {
            return item == Items.AIR ? ItemStack.EMPTY : new ItemStack(item);
        }
        Minecraft mc = this.client;
        ItemStack subtype = Mc264VanillaCatalog.resolveSubtypeIcon(keyBits, mc != null ? asLevel(mc.level) : null);
        if (!subtype.isEmpty()) {
            return subtype;
        }
        int rawKind = (int) (keyBits >>> 60);
        int id28 = (int) ((keyBits >>> 32) & 0x0FFF_FFFFL);
        int metaId = (int) keyBits;
        if (rawKind != RESOURCE_KIND_ITEM || id28 == 0) {
            return ItemStack.EMPTY;
        }
        item = registeredItemsByDefId.get(id28);
        if (item == null) {
            item = itemById28.get(id28);
        }
        if (item == null || item == Items.AIR) {
            return ItemStack.EMPTY;
        }
        if (metaId != ComponentInternBridge.META_ID_EMPTY && metaId != ComponentInternBridge.META_ID_INVALID) {
            Identifier key = BuiltInRegistries.ITEM.getKey(item);
            long itemHash = key != null ? Xxh64.hash(key.toString()) : 0L;
            ItemStack rich = buildItemStack(item, itemHash, 1, metaId, "MRHI_ICON_META");
            if (rich != null && !rich.isEmpty()) {
                return rich;
            }
        }
        return new ItemStack(item);
    }

    private ItemStack buildItemStack(Item item, long itemHash, int count, int metaId, String diagCode) {
        if (item == null || item == Items.AIR || count <= 0) {
            return null;
        }
        if (metaId == ComponentInternBridge.META_ID_EMPTY) {
            return new ItemStack(item, count);
        }
        if (metaId == ComponentInternBridge.META_ID_INVALID) {
            runtime.diagnostics().error(diagCode, "Rejected invalid metaId=0xffffffff");
            return null;
        }
        byte[] mcp1 = runtime.componentBridge().lookupBytes(metaId);
        if (mcp1 == null) {
            runtime.diagnostics().error(diagCode, "Unknown interned metaId=0x" + Integer.toHexString(metaId));
            return null;
        }
        if (Arrays.equals(mcp1, ComponentInternBridge.emptyPatchBytes())) {
            return new ItemStack(item, count);
        }
        ComponentInternBridge.StackSerializer<?> serializer = runtime.componentSerializer();
        if (serializer == null) {
            runtime.diagnostics().error(
                diagCode,
                "Cannot construct ItemStack with non-empty MCP1 metaId=0x" + Integer.toHexString(metaId)
                    + ": no 26.4.1 StackSerializer is installed"
            );
            return null;
        }
        Object decoded = serializer instanceof Mc264StackSerializer mc264Serializer
            ? mc264Serializer.decodeStack(item, count, metaId, mcp1)
            : serializer.decodeStack(itemHash, count, metaId, mcp1);
        if (decoded instanceof ItemStack stack && !stack.isEmpty()) {
            return stack;
        }
        runtime.diagnostics().error(
            diagCode,
            "StackSerializer failed to decode metaId=0x" + Integer.toHexString(metaId)
        );
        return null;
    }

    private void handleBlockBatchCommand(byte[] payload, int offset, int length) {
        if (length < CMD_BLOCK_BATCH_HEADER_BYTES) {
            runtime.diagnostics().error("CMD_BLOCK_BATCH_BAD_LEN", "CMD_BLOCK_BATCH too short: len=" + length);
            return;
        }
        int dim = le32(payload, offset);
        long countLong = Integer.toUnsignedLong(le32(payload, offset + 4));
        int rem = length - CMD_BLOCK_BATCH_HEADER_BYTES;
        if (countLong > rem / CMD_BLOCK_BATCH_ENTRY_BYTES
            || countLong * CMD_BLOCK_BATCH_ENTRY_BYTES != rem) {
            runtime.diagnostics().error(
                "CMD_BLOCK_BATCH_BAD_LEN",
                "CMD_BLOCK_BATCH length mismatch: count=" + countLong + " len=" + length
            );
            return;
        }
        if (countLong == 0L) {
            return;
        }
        ServerLevel lvl = levelForDim(dim);
        if (lvl == null) {
            runtime.diagnostics().error("CMD_BLOCK_BATCH_NO_DIM", "CMD_BLOCK_BATCH unknown dim=" + dim);
            return;
        }
        int count = (int) countLong;
        boolean hasCached = false;
        int cachedStateId = 0;
        BlockState cachedState = null;
        for (int i = 0; i < count; i++) {
            int base = offset + CMD_BLOCK_BATCH_HEADER_BYTES + i * CMD_BLOCK_BATCH_ENTRY_BYTES;
            long pos64 = le64(payload, base);
            int stateId = le32(payload, base + 8);
            BlockState state;
            if (hasCached && stateId == cachedStateId) {
                state = cachedState;
            } else {
                state = resolveBlockState(stateId, "CMD_BLOCK_BATCH");
                hasCached = true;
                cachedStateId = stateId;
                cachedState = state;
            }
            if (state == null) {
                continue;
            }
            int x = WorldEventGate.unpackX(pos64);
            int y = WorldEventGate.unpackY(pos64);
            int z = WorldEventGate.unpackZ(pos64);
            applyServerBlockWrite(lvl, x, y, z, state);
        }
    }

    private void handleDropItemsCommand(byte[] payload, int offset, int length) {
        if (length < CMD_DROP_ITEMS_HEADER_BYTES) {
            runtime.diagnostics().error("CMD_DROP_ITEMS_BAD_LEN", "CMD_DROP_ITEMS too short: len=" + length);
            return;
        }
        int dim = (short) le16(payload, offset);
        int count = le16(payload, offset + 2);
        long pos64 = le64(payload, offset + 8);
        long expected = CMD_DROP_ITEMS_HEADER_BYTES + (long) count * CMD_DROP_ITEMS_ENTRY_BYTES;
        if (length != expected) {
            runtime.diagnostics().error(
                "CMD_DROP_ITEMS_BAD_LEN",
                "CMD_DROP_ITEMS length mismatch: count=" + count + " len=" + length
            );
            return;
        }
        if (count == 0) {
            return;
        }
        ServerLevel lvl = levelForDim(dim);
        if (lvl == null) {
            runtime.diagnostics().error("CMD_DROP_ITEMS_NO_DIM", "CMD_DROP_ITEMS unknown dim=" + dim);
            return;
        }
        List<ItemStack> toSpawn = resolveDropItemsBatch(payload, offset, count);
        if (toSpawn.isEmpty()) {
            return;
        }
        double sx = WorldEventGate.unpackX(pos64) + 0.5d;
        double sy = WorldEventGate.unpackY(pos64) + 0.5d;
        double sz = WorldEventGate.unpackZ(pos64) + 0.5d;
        for (ItemStack stack : toSpawn) {
            ItemEntity entity = new ItemEntity(lvl, sx, sy, sz, stack);
            entity.setDefaultPickUpDelay();
            if (!lvl.addFreshEntity(entity)) {
                runtime.diagnostics().error(
                    "CMD_DROP_ITEMS_SPAWN_FAIL",
                    "CMD_DROP_ITEMS addFreshEntity returned false at dim=" + dim
                        + " pos=(" + sx + "," + sy + "," + sz + ") count=" + stack.getCount()
                );
            }
        }
    }

    /**
     * Resolves and splits the {@code count} entries of a validated {@code CMD_DROP_ITEMS} payload,
     * skipping and logging individual invalid entries instead of aborting the remaining batch.
     */
    List<ItemStack> resolveDropItemsBatch(byte[] payload, int offset, int count) {
        ensureItemIndex();
        Map<Long, Item> byHash = this.itemByHash;
        Map<Integer, Item> byId28 = this.itemById28;
        if (byHash == null || byId28 == null) {
            return List.of();
        }
        ArrayList<ItemStack> toSpawn = new ArrayList<>(Math.min(count, 16));
        for (int i = 0; i < count; i++) {
            int base = offset + CMD_DROP_ITEMS_HEADER_BYTES + i * CMD_DROP_ITEMS_ENTRY_BYTES;
            long keyBits = le64(payload, base);
            long amount = le64(payload, base + 8);
            if (keyBits == 0L || amount <= 0L || amount > Integer.MAX_VALUE) {
                runtime.diagnostics().error(
                    "CMD_DROP_ITEMS_INVALID",
                    "CMD_DROP_ITEMS rejected entry=" + i + " key=0x" + Long.toHexString(keyBits) + " amount=" + amount
                );
                continue;
            }
            Item item = byHash.get(keyBits);
            long itemHash = keyBits;
            int metaId = ComponentInternBridge.META_ID_EMPTY;
            if (item == null) {
                int rawKind = (int) (keyBits >>> 60);
                int id28 = (int) ((keyBits >>> 32) & 0x0FFF_FFFFL);
                metaId = (int) keyBits;
                if (rawKind != RESOURCE_KIND_ITEM || id28 == 0 || metaId == ComponentInternBridge.META_ID_INVALID) {
                    runtime.diagnostics().error(
                        "CMD_DROP_ITEMS_UNKNOWN_ITEM",
                        "CMD_DROP_ITEMS skipped entry=" + i + " unresolved key=0x" + Long.toHexString(keyBits)
                    );
                    continue;
                }
                // Prefer folded 28-bit canonical ResourceKey IDs (packages/runtime/world.blood)
                // so a small 0-based defId cannot shadow a folded hash; fall back to defId.
                item = byId28.get(id28);
                if (item == null) {
                    item = registeredItemsByDefId.get(id28);
                }
                if (item != null) {
                    Identifier key = BuiltInRegistries.ITEM.getKey(item);
                    itemHash = key != null ? Xxh64.hash(key.toString()) : 0L;
                }
            }
            if (item == null || item == Items.AIR) {
                runtime.diagnostics().error(
                    "CMD_DROP_ITEMS_UNKNOWN_ITEM",
                    "CMD_DROP_ITEMS skipped entry=" + i + " unknown item for key=0x" + Long.toHexString(keyBits)
                );
                continue;
            }
            ItemStack template = buildItemStack(item, itemHash, 1, metaId, "CMD_DROP_ITEMS_META");
            if (template == null || template.isEmpty()) {
                continue;
            }
            int maxStack = Math.max(1, template.getMaxStackSize());
            long neededEntities = (amount + maxStack - 1L) / maxStack;
            if (neededEntities > MAX_ENTITIES_PER_DROP - toSpawn.size()) {
                runtime.diagnostics().error(
                    "CMD_DROP_ITEMS_TOO_MANY",
                    "CMD_DROP_ITEMS skipped entry=" + i + " split exceeds cap=" + MAX_ENTITIES_PER_DROP
                        + " (amount=" + amount + " maxStack=" + maxStack + ")"
                );
                continue;
            }
            long rem = amount;
            while (rem > 0L) {
                int chunk = (int) Math.min(rem, maxStack);
                toSpawn.add(template.copyWithCount(chunk));
                rem -= chunk;
            }
        }
        return toSpawn;
    }

    private static int[] accessibleSlots(Container container, Direction dir) {
        if (container instanceof WorldlyContainer wc && dir != null) {
            return wc.getSlotsForFace(dir);
        }
        int n = container.getContainerSize();
        int[] slots = new int[n];
        for (int i = 0; i < n; i++) {
            slots[i] = i;
        }
        return slots;
    }

    private boolean shouldTrackContainerPorts() {
        return runtime.isPortMirrorActive()
            || (!runtime.isInitialized() && !runtime.isShutdown() && runtime.backend().isBound());
    }

    private void markDirtyChecked(int dim, long pos64) {
        if (!portSync.markDirty(dim, pos64) && !warnedPortSyncOverflow) {
            warnedPortSyncOverflow = true;
            runtime.diagnostics().warn(
                "PORT_MIRROR_QUEUE_FULL",
                "Vanilla container port dirty queue reached cap=" + PortMirrorContainer.MAX_PORTS
                    + "; a full rescan is scheduled once queued entries drain"
            );
        }
    }

    private static BlockPos connectedChestPartner(BlockPos pos, BlockState state) {
        if (pos == null || state == null || !(state.getBlock() instanceof ChestBlock)) {
            return null;
        }
        if (!state.hasProperty(ChestBlock.TYPE) || state.getValue(ChestBlock.TYPE) == ChestType.SINGLE) {
            return null;
        }
        return pos.relative(ChestBlock.getConnectedDirection(state));
    }

    private void markContainerPortDirty(int dim, BlockPos pos, BlockState state) {
        if (pos == null) {
            return;
        }
        markDirtyChecked(dim, WorldEventGate.packBlockPos(pos.getX(), pos.getY(), pos.getZ()));
        BlockPos partner = connectedChestPartner(pos, state);
        if (partner != null) {
            markDirtyChecked(dim, WorldEventGate.packBlockPos(partner.getX(), partner.getY(), partner.getZ()));
        }
    }

    private void enqueueChunkContainers(int dim, LevelChunk chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        Map<BlockPos, BlockEntity> bes = chunk.getBlockEntities();
        if (!bes.isEmpty()) {
            for (BlockEntity be : bes.values()) {
                if (be instanceof Container && !be.isRemoved()) {
                    markContainerPortDirty(dim, be.getBlockPos(), be.getBlockState());
                }
            }
        }
        // Vanilla WorldlyContainerHolder blocks without a BlockEntity (such as ComposterBlock)
        // are absent from getBlockEntities(); check each section palette before scanning.
        LevelChunkSection[] sections = chunk.getSections();
        if (sections == null) {
            return;
        }
        ChunkPos cp = chunk.getPos();
        int baseX = cp.x() << 4;
        int baseZ = cp.z() << 4;
        int minSecY = chunk.getMinSectionY();
        for (int si = 0; si < sections.length; si++) {
            LevelChunkSection section = sections[si];
            if (section == null || section.hasOnlyAir() || !section.maybeHas(VANILLA_WORLDLY_CONTAINER_STATE)) {
                continue;
            }
            int baseY = (minSecY + si) << 4;
            for (int ly = 0; ly < 16; ly++) {
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        BlockState st = section.getBlockState(lx, ly, lz);
                        if (isVanillaWorldlyContainerHolder(st.getBlock())) {
                            markDirtyChecked(dim, WorldEventGate.packBlockPos(baseX + lx, baseY + ly, baseZ + lz));
                        }
                    }
                }
            }
        }
    }

    private void enqueueCrossChunkChestPartners(int dim, LevelChunk chunk, int cx, int cz) {
        if (chunk == null || chunk.isEmpty() || !serverWorldLoaded || !shouldTrackContainerPorts()) {
            return;
        }
        Map<BlockPos, BlockEntity> bes = chunk.getBlockEntities();
        if (bes.isEmpty()) {
            return;
        }
        for (BlockEntity be : bes.values()) {
            if (be instanceof ChestBlockEntity) {
                BlockPos partner = connectedChestPartner(be.getBlockPos(), be.getBlockState());
                if (partner != null && ((partner.getX() >> 4) != cx || (partner.getZ() >> 4) != cz)) {
                    markDirtyChecked(dim, WorldEventGate.packBlockPos(partner.getX(), partner.getY(), partner.getZ()));
                }
            }
        }
    }

    private void scanLoadedContainerPorts(MinecraftServer srv) {
        for (PortMirrorContainer.SyncTracker.ChunkKey ck : portSync.snapshotLoadedChunks()) {
            ServerLevel lvl = levelForDim(ck.dim());
            if (lvl == null) {
                continue;
            }
            LevelChunk chunk = lvl.getChunkSource().getChunkNow(ck.cx(), ck.cz());
            if (chunk != null && !chunk.isEmpty()) {
                enqueueChunkContainers(ck.dim(), chunk);
            }
        }
        // Also visit ChunkMap's public ticking/ready iterators in case chunks loaded before adapter attach.
        for (ServerLevel lvl : srv.getAllLevels()) {
            if (lvl == null) {
                continue;
            }
            int dim = dimensionId(lvl);
            ServerChunkCache source = lvl.getChunkSource();
            source.chunkMap.forEachReadyToSendChunk(chunk -> enqueueChunkContainers(dim, chunk));
            source.chunkMap.forEachBlockTickingChunk(chunk -> enqueueChunkContainers(dim, chunk));
        }
    }

    /**
     * Returns {@code true} only for vanilla {@link WorldlyContainerHolder} blocks (such as
     * {@code ComposterBlock}). {@link MarrowBlock} implements {@link WorldlyContainerHolder} for
     * hopper interop, so excluding {@link MarrowBlockBases.MarrowBlockRef} keeps mod blocks (such
     * as generated ores) out of the vanilla container port-mirror dirty queue.
     */
    private static boolean isVanillaWorldlyContainerHolder(Block block) {
        return block instanceof WorldlyContainerHolder && !(block instanceof MarrowBlockBases.MarrowBlockRef);
    }

    private static Container resolveBlockContainerForSync(
        ServerLevel lvl, LevelChunk chunk, BlockPos pos, BlockState state
    ) {
        if (state == null || state.isAir()) {
            return null;
        }
        Block block = state.getBlock();
        if (isVanillaWorldlyContainerHolder(block)) {
            return ((WorldlyContainerHolder) block).getContainer(state, lvl, pos);
        }
        if (!state.hasBlockEntity()) {
            return null;
        }
        BlockEntity be = chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK);
        if (!(be instanceof Container container) || be.isRemoved()) {
            return null;
        }
        // Never call getItem() on an unopened loot container during passive sync:
        // RandomizableContainerBlockEntity.getItem invokes unpackLootTable(null), which loses
        // player luck and skips CriteriaTriggers.GENERATE_LOOT.
        if (be instanceof RandomizableContainer rc && rc.getLootTable() != null) {
            return null;
        }
        if (be instanceof ChestBlockEntity && block instanceof ChestBlock chestBlock) {
            BlockPos partnerPos = connectedChestPartner(pos, state);
            if (partnerPos != null) {
                LevelChunk partnerChunk = lvl.getChunkSource().getChunkNow(
                    partnerPos.getX() >> 4, partnerPos.getZ() >> 4
                );
                if (partnerChunk == null || partnerChunk.isEmpty()) {
                    // Do not force-load an unloaded neighbor chunk; publish this half until it loads.
                    return container;
                }
                BlockEntity partnerBe = partnerChunk.getBlockEntity(partnerPos, LevelChunk.EntityCreationType.CHECK);
                if (partnerBe instanceof RandomizableContainer prc && prc.getLootTable() != null) {
                    return null;
                }
                Container combined = ChestBlock.getContainer(chestBlock, state, lvl, pos, true);
                if (combined != null) {
                    return combined;
                }
            }
        }
        return container;
    }

    private boolean publishPortFace(
        int dim, long pos64, int face, Direction dir, Container container, int[] indices, boolean warnOnFull
    ) {
        if (container == null) {
            long gen = ++portMirrorGen;
            return warnOnFull
                ? runtime.publishPortMirrorSync(
                    dim, face, PortMirrorContainer.PORT_KIND_ITEM, pos64,
                    gen, HostCoreRuntime.PORT_SYNC_FLAG_REMOVE, null)
                : runtime.tryPublishPortMirrorSync(
                    dim, face, PortMirrorContainer.PORT_KIND_ITEM, pos64,
                    gen, HostCoreRuntime.PORT_SYNC_FLAG_REMOVE, null);
        }
        int rawCount = indices != null ? indices.length : container.getContainerSize();
        int count = Math.min(rawCount, PortMirrorContainer.MAX_SLOTS_PER_PORT);
        int emptyCap = Math.min(container.getMaxStackSize(), Item.DEFAULT_MAX_STACK_SIZE);
        PortMirrorContainer.Slot[] snap = new PortMirrorContainer.Slot[count];
        for (int i = 0; i < count; i++) {
            int slotIdx = indices != null ? indices[i] : i;
            ItemStack cur = container.getItem(slotIdx);
            if (cur.isEmpty()) {
                snap[i] = PortMirrorContainer.Slot.item(
                    i, PortMirrorContainer.PORT_DIR_BOTH, 0L, 0L, emptyCap, 0
                );
                continue;
            }
            long hash = itemHash(cur.getItem());
            int cap = Math.min(container.getMaxStackSize(cur), cur.getMaxStackSize());
            boolean hasPatch = !cur.getComponentsPatch().isEmpty();
            int metaId = hasPatch ? ComponentInternBridge.META_ID_INVALID : ComponentInternBridge.META_ID_EMPTY;
            int access = PortMirrorContainer.PORT_DIR_NONE;
            if (!hasPatch) {
                boolean canIn = container.canPlaceItem(slotIdx, cur)
                    && (!(container instanceof WorldlyContainer wc) || dir == null || wc.canPlaceItemThroughFace(slotIdx, cur, dir));
                boolean canOut = !(container instanceof WorldlyContainer wc) || dir == null || wc.canTakeItemThroughFace(slotIdx, cur, dir);
                if (canIn) access |= PortMirrorContainer.PORT_DIR_INSERT;
                if (canOut) access |= PortMirrorContainer.PORT_DIR_EXTRACT;
            }
            snap[i] = PortMirrorContainer.Slot.item(i, access, hash, cur.getCount(), cap, metaId);
        }
        long gen = ++portMirrorGen;
        return warnOnFull
            ? runtime.publishPortMirrorSync(
                dim, face, PortMirrorContainer.PORT_KIND_ITEM, pos64, gen, 0, snap)
            : runtime.tryPublishPortMirrorSync(
                dim, face, PortMirrorContainer.PORT_KIND_ITEM, pos64, gen, 0, snap);
    }

    private boolean removePublishedPortFaces(int dim, long pos64, int mask) {
        if (mask == 0) {
            return true;
        }
        int curMask = mask;
        for (int bit = 0; bit <= PortMirrorContainer.FACE_COUNT; bit++) {
            int flag = 1 << bit;
            if ((curMask & flag) == 0) {
                continue;
            }
            int face = PortMirrorContainer.faceFromBitIndex(bit);
            if (!publishPortFace(dim, pos64, face, null, null, null, false)) {
                portSync.setPublishedMask(dim, pos64, curMask);
                return false;
            }
            curMask &= ~flag;
        }
        portSync.setPublishedMask(dim, pos64, 0);
        return true;
    }

    private static final int PORT_SYNC_OK = 0;
    private static final int PORT_SYNC_RING_FULL = 1;
    private static final int PORT_SYNC_DEFER = 2;

    private int publishContainerPortAt(int dim, long pos64) {
        int prevMask = portSync.publishedMask(dim, pos64);
        ServerLevel lvl = levelForDim(dim);
        if (lvl == null) {
            return removePublishedPortFaces(dim, pos64, prevMask) ? PORT_SYNC_OK : PORT_SYNC_RING_FULL;
        }
        int x = WorldEventGate.unpackX(pos64);
        int y = WorldEventGate.unpackY(pos64);
        int z = WorldEventGate.unpackZ(pos64);
        int cx = x >> 4;
        int cz = z >> 4;
        ServerChunkCache source = lvl.getChunkSource();
        LevelChunk chunk = source.getChunkNow(cx, cz);
        if (chunk == null || chunk.isEmpty()) {
            // A chunk can fire setLoaded(true) right before ChunkMap promotes it into visibleChunkMap.
            if (portSync.isChunkLoaded(dim, cx, cz)
                && source.chunkMap.getUpdatingChunkIfPresent(ChunkPos.pack(cx, cz)) != null) {
                return PORT_SYNC_DEFER;
            }
            return removePublishedPortFaces(dim, pos64, prevMask) ? PORT_SYNC_OK : PORT_SYNC_RING_FULL;
        }
        BlockPos pos = new BlockPos(x, y, z);
        BlockState state = chunk.getBlockState(pos);
        Container container = resolveBlockContainerForSync(lvl, chunk, pos, state);
        if (container == null) {
            return removePublishedPortFaces(dim, pos64, prevMask) ? PORT_SYNC_OK : PORT_SYNC_RING_FULL;
        }
        boolean sided = container instanceof WorldlyContainer;
        int desiredMask = sided ? PortMirrorContainer.FACE_MASK_SIDED : PortMirrorContainer.FACE_MASK_NONE;
        int curMask = prevMask;
        int staleMask = curMask & ~desiredMask;
        if (staleMask != 0) {
            for (int bit = 0; bit <= PortMirrorContainer.FACE_COUNT; bit++) {
                int flag = 1 << bit;
                if ((staleMask & flag) == 0) {
                    continue;
                }
                if (!publishPortFace(dim, pos64, PortMirrorContainer.faceFromBitIndex(bit), null, null, null, false)) {
                    portSync.setPublishedMask(dim, pos64, curMask);
                    return PORT_SYNC_RING_FULL;
                }
                curMask &= ~flag;
            }
        }
        if (sided) {
            WorldlyContainer wc = (WorldlyContainer) container;
            for (int face = 0; face < PortMirrorContainer.FACE_COUNT; face++) {
                Direction dir = Direction.from3DDataValue(face);
                int[] indices = wc.getSlotsForFace(dir);
                int flag = 1 << face;
                if (indices.length == 0) {
                    if ((curMask & flag) != 0) {
                        if (!publishPortFace(dim, pos64, face, null, null, null, false)) {
                            portSync.setPublishedMask(dim, pos64, curMask);
                            return PORT_SYNC_RING_FULL;
                        }
                        curMask &= ~flag;
                    }
                    continue;
                }
                if (!publishPortFace(dim, pos64, face, dir, container, indices, false)) {
                    portSync.setPublishedMask(dim, pos64, curMask);
                    return PORT_SYNC_RING_FULL;
                }
                curMask |= flag;
            }
        } else if (container.getContainerSize() <= 0) {
            if ((curMask & PortMirrorContainer.FACE_MASK_NONE) != 0) {
                if (!publishPortFace(dim, pos64, PortMirrorContainer.FACE_NONE, null, null, null, false)) {
                    portSync.setPublishedMask(dim, pos64, curMask);
                    return PORT_SYNC_RING_FULL;
                }
                curMask &= ~PortMirrorContainer.FACE_MASK_NONE;
            }
        } else {
            if (!publishPortFace(dim, pos64, PortMirrorContainer.FACE_NONE, null, container, null, false)) {
                portSync.setPublishedMask(dim, pos64, curMask);
                return PORT_SYNC_RING_FULL;
            }
            curMask |= PortMirrorContainer.FACE_MASK_NONE;
        }
        portSync.setPublishedMask(dim, pos64, curMask);
        return PORT_SYNC_OK;
    }

    private void drainDirtyContainerPorts(MinecraftServer srv) {
        if (srv == null || !runtime.isInitialized() || runtime.isShutdown() || !serverWorldLoaded) {
            return;
        }
        boolean activeNow = runtime.isPortMirrorActive();
        if (portSync.updateActive(activeNow)) {
            scanLoadedContainerPorts(srv);
        }
        if (!portSync.hasPending()) {
            return;
        }
        int removed = 0;
        while (removed < MAX_PORT_REMOVALS_PER_DRAIN) {
            PortMirrorContainer.SyncTracker.BlockKey bk = portSync.pollRemoval();
            if (bk == null) {
                break;
            }
            int mask = portSync.publishedMask(bk.dim(), bk.pos64());
            if (mask != 0 && !removePublishedPortFaces(bk.dim(), bk.pos64(), mask)) {
                portSync.requeueRemoval(bk);
                return;
            }
            removed++;
        }
        if (!activeNow) {
            return;
        }
        ArrayList<PortMirrorContainer.SyncTracker.BlockKey> deferred = null;
        int synced = 0;
        while (synced < MAX_PORT_SYNCS_PER_DRAIN) {
            PortMirrorContainer.SyncTracker.BlockKey bk = portSync.pollDirty();
            if (bk == null) {
                break;
            }
            int status = publishContainerPortAt(bk.dim(), bk.pos64());
            if (status == PORT_SYNC_RING_FULL) {
                portSync.requeueDirty(bk);
                break;
            }
            if (status == PORT_SYNC_DEFER) {
                if (deferred == null) {
                    deferred = new ArrayList<>();
                }
                deferred.add(bk);
            }
            synced++;
        }
        if (deferred != null) {
            for (PortMirrorContainer.SyncTracker.BlockKey bk : deferred) {
                portSync.requeueDirty(bk);
            }
        }
    }

    private boolean shouldTrackServerSigns() {
        return !runtime.isShutdown() && runtime.backend().isBound() && runtime.isWorldReadActive();
    }

    private boolean shouldTrackClientSigns() {
        return !runtime.isShutdown() && runtime.backend().isBound()
            && runtime.isWorldReadActive() && isClientChunkOwner();
    }

    private byte[] ensureServerWorldMetaBuf() {
        if (serverWorldMetaBuf == null) {
            serverWorldMetaBuf = new byte[WorldMetaCodec.MAX_RECORD_BYTES];
        }
        return serverWorldMetaBuf;
    }

    private byte[] ensureClientWorldMetaBuf() {
        if (clientWorldMetaBuf == null) {
            clientWorldMetaBuf = new byte[WorldMetaCodec.MAX_RECORD_BYTES];
        }
        return clientWorldMetaBuf;
    }

    private void markSignDirtyChecked(WorldMetaCodec.SignSyncTracker tracker, int dim, int x, int y, int z) {
        if (!tracker.markDirty(dim, x, y, z) && !warnedSignSyncOverflow) {
            warnedSignSyncOverflow = true;
            runtime.diagnostics().warn(
                "SIGN_MIRROR_QUEUE_FULL",
                "SignSyncTracker dirty queue reached " + WorldMetaCodec.SignSyncTracker.MAX_DIRTY
                    + "; a rescan will run after draining"
            );
        }
    }

    private void enqueueChunkSigns(WorldMetaCodec.SignSyncTracker tracker, int dim, LevelChunk chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        Map<BlockPos, BlockEntity> bes = chunk.getBlockEntities();
        if (bes == null || bes.isEmpty()) {
            return;
        }
        for (BlockEntity be : bes.values()) {
            if (be instanceof SignBlockEntity && !be.isRemoved()) {
                BlockPos pos = be.getBlockPos();
                if (pos != null) {
                    markSignDirtyChecked(tracker, dim, pos.getX(), pos.getY(), pos.getZ());
                }
            }
        }
    }

    private void scanLoadedServerSigns(MinecraftServer srv) {
        for (WorldMetaCodec.SignSyncTracker.ChunkKey ck : serverSignSync.snapshotLoadedChunks()) {
            ServerLevel lvl = levelForDim(ck.dim());
            if (lvl == null) {
                continue;
            }
            LevelChunk chunk = lvl.getChunkSource().getChunkNow(ck.cx(), ck.cz());
            if (chunk != null && !chunk.isEmpty()) {
                enqueueChunkSigns(serverSignSync, ck.dim(), chunk);
            }
        }
        for (ServerLevel lvl : srv.getAllLevels()) {
            if (lvl == null) {
                continue;
            }
            int dim = dimensionId(lvl);
            ServerChunkCache source = lvl.getChunkSource();
            source.chunkMap.forEachReadyToSendChunk(chunk -> enqueueChunkSigns(serverSignSync, dim, chunk));
            source.chunkMap.forEachBlockTickingChunk(chunk -> enqueueChunkSigns(serverSignSync, dim, chunk));
        }
    }

    private void scanLoadedClientSigns(Level level, int activeDim) {
        for (WorldMetaCodec.SignSyncTracker.ChunkKey ck : clientSignSync.snapshotLoadedChunks()) {
            if (ck.dim() != activeDim) {
                continue;
            }
            LevelChunk chunk = level.getChunkSource().getChunkNow(ck.cx(), ck.cz());
            if (chunk != null && !chunk.isEmpty()) {
                enqueueChunkSigns(clientSignSync, activeDim, chunk);
            }
        }
    }

    private static int encodeWorldInfoForLevel(byte[] buf, Level level, int dim) {
        LevelData data = level.getLevelData();
        long gameTime = data != null ? data.getGameTime() : 0L;
        long dayTime = level.getDefaultClockTime();
        float rain = level.getRainLevel(1.0f);
        float thunder = level.getThunderLevel(1.0f);
        Difficulty diff = data != null ? data.getDifficulty() : null;
        int diffId = diff != null ? diff.getId() : WorldMetaCodec.DIFFICULTY_PEACEFUL;
        boolean hardcore = data != null && data.isHardcore();
        return WorldMetaCodec.encodeWorldInfoSet(
            buf, 0, dim, gameTime, dayTime, rain, thunder, diffId, hardcore, level.getMinY(), level.getHeight()
        );
    }

    private static void extractSignFaceLines(SignText text, boolean filtered, String[] out8, int base) {
        List<Component> msgs = text != null ? text.getMessages(filtered) : null;
        for (int i = 0; i < WorldMetaCodec.SIGN_LINES; i++) {
            Component c = (msgs != null && i < msgs.size()) ? msgs.get(i) : null;
            out8[base + i] = c != null ? c.getString(WorldMetaCodec.SIGN_LINE_MAX_BYTES) : "";
        }
    }

    private static void extractSignLines(SignBlockEntity sign, boolean filtered, String[] out8) {
        extractSignFaceLines(sign.getText(SignTextSlot.FRONT), filtered, out8, 0);
        extractSignFaceLines(sign.getText(SignTextSlot.BACK), filtered, out8, WorldMetaCodec.SIGN_LINES);
    }

    private boolean pushSignRemoveIfPublished(
        WorldMetaCodec.SignSyncTracker tracker,
        byte[] buf,
        WorldMetaCodec.SignSyncTracker.BlockKey bk
    ) {
        if (!tracker.isPublished(bk.dim(), bk.x(), bk.y(), bk.z())) {
            return true;
        }
        int len = WorldMetaCodec.encodeSignRemove(buf, 0, bk.dim(), bk.x(), bk.y(), bk.z());
        if (len <= 0 || !runtime.tryPublishWorldMetaSignRecord(buf, 0, len)) {
            return false;
        }
        tracker.recordRemoved(bk);
        return true;
    }

    private void drainDirtySigns(
        WorldMetaCodec.SignSyncTracker tracker,
        byte[] buf,
        String[] linesScratch,
        MinecraftServer srv,
        Level clientLevel,
        int clientDim,
        boolean filtered
    ) {
        if (!tracker.hasPending()) {
            return;
        }
        int clearedChunks = 0;
        while (clearedChunks < MAX_SIGN_CHUNK_CLEARS_PER_DRAIN) {
            WorldMetaCodec.SignSyncTracker.ChunkKey ck = tracker.pollChunkClear();
            if (ck == null) {
                break;
            }
            int len = WorldMetaCodec.encodeSignClearChunk(buf, 0, ck.dim(), ck.cx(), ck.cz());
            if (len <= 0 || !runtime.tryPublishWorldMetaSignRecord(buf, 0, len)) {
                tracker.requeueChunkClear(ck);
                return;
            }
            clearedChunks++;
        }
        if (tracker.pendingChunkClearCount() > 0) {
            // Keep chunk clears strictly ahead of subsequent SIGN_SET records for reloaded chunks.
            return;
        }
        int removed = 0;
        while (removed < MAX_SIGN_REMOVALS_PER_DRAIN) {
            WorldMetaCodec.SignSyncTracker.BlockKey bk = tracker.pollRemoval();
            if (bk == null) {
                break;
            }
            if (!pushSignRemoveIfPublished(tracker, buf, bk)) {
                tracker.requeueRemoval(bk);
                return;
            }
            removed++;
        }
        ArrayList<WorldMetaCodec.SignSyncTracker.BlockKey> deferred = null;
        int synced = 0;
        while (synced < MAX_SIGN_SYNCS_PER_DRAIN) {
            WorldMetaCodec.SignSyncTracker.BlockKey bk = tracker.pollDirty();
            if (bk == null) {
                break;
            }
            Level lvl = srv != null ? levelForDim(bk.dim()) : (bk.dim() == clientDim ? clientLevel : null);
            if (lvl == null) {
                if (!pushSignRemoveIfPublished(tracker, buf, bk)) {
                    tracker.requeueDirty(bk);
                    break;
                }
                synced++;
                continue;
            }
            int cx = bk.x() >> 4;
            int cz = bk.z() >> 4;
            LevelChunk chunk = lvl.getChunkSource().getChunkNow(cx, cz);
            if (chunk == null || chunk.isEmpty()) {
                if (lvl instanceof ServerLevel sl
                    && tracker.isChunkLoaded(bk.dim(), cx, cz)
                    && sl.getChunkSource().chunkMap.getUpdatingChunkIfPresent(ChunkPos.pack(cx, cz)) != null) {
                    if (deferred == null) {
                        deferred = new ArrayList<>();
                    }
                    deferred.add(bk);
                    synced++;
                    continue;
                }
                if (!pushSignRemoveIfPublished(tracker, buf, bk)) {
                    tracker.requeueDirty(bk);
                    break;
                }
                synced++;
                continue;
            }
            BlockEntity be = chunk.getBlockEntity(
                new BlockPos(bk.x(), bk.y(), bk.z()), LevelChunk.EntityCreationType.CHECK
            );
            if (!(be instanceof SignBlockEntity sign) || sign.isRemoved()) {
                if (!pushSignRemoveIfPublished(tracker, buf, bk)) {
                    tracker.requeueDirty(bk);
                    break;
                }
                synced++;
                continue;
            }
            extractSignLines(sign, filtered, linesScratch);
            int len = WorldMetaCodec.encodeSignSet(buf, 0, bk.dim(), bk.x(), bk.y(), bk.z(), linesScratch);
            Arrays.fill(linesScratch, null);
            if (len <= 0) {
                synced++;
                continue;
            }
            int textBytes = len - WorldMetaCodec.SIGN_SET_HEADER_BYTES;
            long hash = Xxh64.hash(buf, 24, len - 24, 0L);
            if (tracker.matchesPublished(bk, textBytes, hash)) {
                synced++;
                continue;
            }
            if (!tracker.canFit(bk, textBytes)) {
                if (!warnedSignBudgetFull) {
                    warnedSignBudgetFull = true;
                    runtime.diagnostics().warn(
                        "SIGN_MIRROR_BUDGET_FULL",
                        "Sign mirror reached cap (" + WorldMetaCodec.SIGN_MIRROR_MAX_SIGNS + " signs / "
                            + WorldMetaCodec.SIGN_MIRROR_MAX_BYTES + " B); skipping excess sign text"
                    );
                }
                if (!pushSignRemoveIfPublished(tracker, buf, bk)) {
                    tracker.requeueDirty(bk);
                    break;
                }
                synced++;
                continue;
            }
            if (!runtime.tryPublishWorldMetaSignRecord(buf, 0, len)) {
                tracker.requeueDirty(bk);
                break;
            }
            tracker.recordPublished(bk, textBytes, hash);
            synced++;
        }
        if (deferred != null) {
            for (WorldMetaCodec.SignSyncTracker.BlockKey bk : deferred) {
                tracker.requeueDirty(bk);
            }
        }
    }

    private void syncServerWorldInfo(MinecraftServer srv) {
        if (srv == null || !runtime.isInitialized() || runtime.isShutdown() || !runtime.isWorldReadActive()) {
            return;
        }
        byte[] buf = ensureServerWorldMetaBuf();
        serverWorldInfoSeen.clear();
        int count = 0;
        for (ServerLevel lvl : srv.getAllLevels()) {
            if (lvl == null || count >= WorldMetaCodec.WORLD_INFO_MAX_DIMS) {
                continue;
            }
            int dim = dimensionId(lvl);
            Integer dimKey = Integer.valueOf(dim);
            serverWorldInfoSeen.add(dimKey);
            count++;
            int len = encodeWorldInfoForLevel(buf, lvl, dim);
            if (len <= 0) {
                continue;
            }
            long hash = Xxh64.hash(buf, 0, len, 0L);
            Long prev = serverWorldInfoHashes.get(dimKey);
            if (prev == null || prev.longValue() != hash) {
                if (runtime.publishWorldMetaRecord(buf, 0, len)) {
                    serverWorldInfoHashes.put(dimKey, Long.valueOf(hash));
                    serverWorldMetaWasActive = true;
                }
            }
        }
        if (!serverWorldInfoHashes.isEmpty()) {
            java.util.Iterator<Integer> it = serverWorldInfoHashes.keySet().iterator();
            while (it.hasNext()) {
                Integer dimKey = it.next();
                if (!serverWorldInfoSeen.contains(dimKey)) {
                    int len = WorldMetaCodec.encodeWorldInfoRemove(buf, 0, dimKey.intValue());
                    if (len > 0 && runtime.publishWorldMetaRecord(buf, 0, len)) {
                        it.remove();
                    }
                }
            }
        }
        serverWorldInfoSeen.clear();
    }

    private void syncServerWorldMeta(MinecraftServer srv) {
        if (srv == null || !runtime.isInitialized() || runtime.isShutdown() || !serverWorldLoaded) {
            return;
        }
        boolean activeNow = runtime.isWorldReadActive();
        WorldMetaCodec.SignSyncTracker.ActiveTransition tr = serverSignSync.updateActive(activeNow);
        if (!activeNow) {
            if (tr == WorldMetaCodec.SignSyncTracker.ActiveTransition.DEACTIVATED
                || serverWorldMetaWasActive
                || !serverWorldInfoHashes.isEmpty()) {
                serverWorldInfoHashes.clear();
                serverWorldInfoSeen.clear();
                serverWorldMetaWasActive = false;
                warnedSignSyncOverflow = false;
                warnedSignBudgetFull = false;
                runtime.clearWorldMetaMirror();
                clientBlockAcks.markUnpublished();
            }
            return;
        }
        serverWorldMetaWasActive = true;
        syncServerWorldInfo(srv);
        if (tr == WorldMetaCodec.SignSyncTracker.ActiveTransition.SCAN) {
            scanLoadedServerSigns(srv);
        }
        if (serverSignSync.hasPending()) {
            drainDirtySigns(
                serverSignSync, ensureServerWorldMetaBuf(), serverSignLinesScratch, srv, null, 0, false
            );
        }
    }

    private void drainDirtyServerSigns(MinecraftServer srv) {
        if (srv == null || !runtime.isInitialized() || runtime.isShutdown()
            || !serverWorldLoaded || !runtime.isWorldReadActive()) {
            return;
        }
        drainDirtySigns(serverSignSync, ensureServerWorldMetaBuf(), serverSignLinesScratch, srv, null, 0, false);
    }

    private void resetServerWorldMetaLocal() {
        serverSignSync.reset();
        serverWorldInfoHashes.clear();
        serverWorldInfoSeen.clear();
        serverWorldMetaWasActive = false;
        warnedSignSyncOverflow = false;
        warnedSignBudgetFull = false;
    }

    private void clearServerWorldMetaOnStop() {
        resetServerWorldMetaLocal();
        runtime.clearWorldMetaMirror();
        clientBlockAcks.markUnpublished();
    }

    /** Head hook on {@code ClientLevel.getBlockStatePredictionHandler()}; weakly binds the active level's handler. */
    public static void onClientPredictionHandler(ClientLevel level, BlockStatePredictionHandler handler) {
        Mc264Adapter ad = active;
        if (ad == null || level == null || handler == null) {
            return;
        }
        Minecraft mc = ad.client;
        if (mc != null && mc.level != level) {
            return;
        }
        ad.clientBlockAcks.bindHandler(level, handler);
    }

    /**
     * Tail hook on {@code ClientLevel.handleBlockChangedAck(int)}; runs after
     * {@code BlockStatePredictionHandler.endPredictionsUpTo} has applied any predicted block-state
     * reverts to the level (and pushed their {@code block_change_ring} / chunk-ingest updates).
     * Publishing is deferred to {@link #syncClientBlockAcks(Minecraft)} after
     * {@link #drainClientChunkIngest(Level)} on the same client tick so mods never observe an
     * advanced {@code confirmed} sequence before the reverted block state is queued.
     */
    public static void onClientBlockChangedAck(
        ClientLevel level,
        int sequence,
        BlockStatePredictionHandler handler
    ) {
        Mc264Adapter ad = active;
        if (ad == null || level == null) {
            return;
        }
        Minecraft mc = ad.client;
        if (mc != null && mc.level != level) {
            return;
        }
        int curSent = handler != null ? handler.currentSequence() : 0;
        ad.clientBlockAcks.recordAck(level, handler, curSent, sequence);
    }

    private void syncClientBlockAcks(Minecraft mc) {
        if (runtime.isDedicatedServer() || !runtime.isInitialized() || runtime.isShutdown()) {
            return;
        }
        ClientLevel level = mc != null ? mc.level : null;
        if (level == null) {
            clientBlockAcks.reset();
        } else {
            clientBlockAcks.observeLevel(level);
            Object rawHandler = clientBlockAcks.handlerFor(level);
            if (rawHandler != null) {
                BlockStatePredictionHandler handler = (BlockStatePredictionHandler) rawHandler;
                clientBlockAcks.updateSent(level, handler.currentSequence());
            }
        }
        if (!runtime.isBlockAckMirrorActive()) {
            if (clientBlockAcks.hasPublishedNonZero() && runtime.clearBlockAcksMirror()) {
                clientBlockAcks.markUnpublished();
            }
            return;
        }
        if (!clientBlockAcks.needsPublish()) {
            return;
        }
        long snap = clientBlockAcks.snapshot();
        int sent = (int) (snap >>> 32);
        int confirmed = (int) snap;
        if (runtime.publishBlockAcks(sent, confirmed)) {
            clientBlockAcks.markPublished(sent, confirmed);
        }
    }

    private void resetClientBlockAcksAndPublish(Object newLevel) {
        if (newLevel == null) {
            clientBlockAcks.reset();
        } else {
            clientBlockAcks.observeLevel(newLevel);
        }
        if (runtime.isDedicatedServer() || runtime.isShutdown()) {
            clientBlockAcks.markUnpublished();
            return;
        }
        if (clientBlockAcks.hasPublishedNonZero()
            && clientBlockAcks.sent() == 0
            && clientBlockAcks.confirmed() == 0
            && runtime.clearBlockAcksMirror()) {
            clientBlockAcks.markUnpublished();
        }
    }

    private void resetClientWorldMetaLocal() {
        clientSignSync.reset();
        clientWorldMetaWasActive = false;
        lastClientWorldInfoSet = false;
        lastClientWorldInfoDim = 0;
        lastClientWorldInfoHash = 0L;
        lastClientTextFiltering = false;
        warnedSignSyncOverflow = false;
        warnedSignBudgetFull = false;
    }

    private void syncClientWorldMeta(Minecraft mc, Level level) {
        if (mc == null || level == null || !runtime.isInitialized() || runtime.isShutdown()) {
            return;
        }
        boolean activeNow = runtime.isWorldReadActive();
        WorldMetaCodec.SignSyncTracker.ActiveTransition tr = clientSignSync.updateActive(activeNow);
        if (!activeNow) {
            if (tr == WorldMetaCodec.SignSyncTracker.ActiveTransition.DEACTIVATED
                || clientWorldMetaWasActive
                || lastClientWorldInfoSet) {
                clientWorldMetaWasActive = false;
                lastClientWorldInfoSet = false;
                lastClientWorldInfoHash = 0L;
                warnedSignSyncOverflow = false;
                warnedSignBudgetFull = false;
                runtime.clearWorldMetaMirror();
                clientBlockAcks.markUnpublished();
            }
            return;
        }
        clientWorldMetaWasActive = true;
        byte[] buf = ensureClientWorldMetaBuf();
        int dim = dimensionId(level);
        if (lastClientWorldInfoSet && lastClientWorldInfoDim != dim) {
            int rmLen = WorldMetaCodec.encodeWorldInfoRemove(buf, 0, lastClientWorldInfoDim);
            if (rmLen > 0 && runtime.publishWorldMetaRecord(buf, 0, rmLen)) {
                lastClientWorldInfoSet = false;
                lastClientWorldInfoHash = 0L;
            }
        }
        int len = encodeWorldInfoForLevel(buf, level, dim);
        if (len > 0) {
            long hash = Xxh64.hash(buf, 0, len, 0L);
            if (!lastClientWorldInfoSet || lastClientWorldInfoDim != dim || hash != lastClientWorldInfoHash) {
                if (runtime.publishWorldMetaRecord(buf, 0, len)) {
                    lastClientWorldInfoSet = true;
                    lastClientWorldInfoDim = dim;
                    lastClientWorldInfoHash = hash;
                }
            }
        }
        boolean filtered = mc.isTextFilteringEnabled();
        if (filtered != lastClientTextFiltering) {
            lastClientTextFiltering = filtered;
            clientSignSync.markAllPublishedDirty();
        }
        if (tr == WorldMetaCodec.SignSyncTracker.ActiveTransition.SCAN) {
            scanLoadedClientSigns(level, dim);
        }
        if (clientSignSync.hasPending()) {
            drainDirtySigns(clientSignSync, buf, clientSignLinesScratch, null, level, dim, filtered);
        }
    }

    private void clearContainerPortsOnStop() {
        List<Map.Entry<PortMirrorContainer.SyncTracker.BlockKey, Integer>> published = portSync.drainAllForStop();
        warnedPortSyncOverflow = false;
        if (published.isEmpty() || runtime.isShutdown() || runtime.portMirrorRingAddress() == 0L) {
            return;
        }
        for (Map.Entry<PortMirrorContainer.SyncTracker.BlockKey, Integer> entry : published) {
            PortMirrorContainer.SyncTracker.BlockKey bk = entry.getKey();
            int mask = entry.getValue().intValue();
            for (int bit = 0; bit <= PortMirrorContainer.FACE_COUNT; bit++) {
                if ((mask & (1 << bit)) == 0) {
                    continue;
                }
                int face = PortMirrorContainer.faceFromBitIndex(bit);
                if (!publishPortFace(bk.dim(), bk.pos64(), face, null, null, null, false)) {
                    return;
                }
            }
        }
    }

    private void reconcilePortMirror(int dim, int x, int y, int z, int face, Direction dir, Container container) {
        if (!PortMirrorContainer.isValidSide(face)) {
            return;
        }
        long pos64 = WorldEventGate.packBlockPos(x, y, z);
        int[] indices = (container instanceof WorldlyContainer wc && dir != null)
            ? wc.getSlotsForFace(dir)
            : null;
        boolean present = container != null
            && (indices != null ? indices.length : container.getContainerSize()) > 0;
        boolean ok = publishPortFace(dim, pos64, face, dir, present ? container : null, indices, true);
        if (ok) {
            portSync.recordFacePublished(dim, pos64, face, present);
        } else if (present) {
            markDirtyChecked(dim, pos64);
        } else {
            portSync.markRemoved(dim, pos64);
        }
    }

    private void handleStorageTransferCommand(int flags, byte[] payload, int offset, int length) {
        if (length < HostCoreRuntime.CMD_STORAGE_TRANSFER_HEADER_BYTES) {
            runtime.diagnostics().error("CMD_STORAGE_TRANSFER_BAD_LEN", "CMD_STORAGE_TRANSFER too short: len=" + length);
            return;
        }
        int dim = le32(payload, offset);
        int x = le32(payload, offset + 4);
        int y = le32(payload, offset + 8);
        int z = le32(payload, offset + 12);
        int face = payload[offset + 16] & 0xFF;
        int modeFlags = payload[offset + 17] & 0xFF;
        int idLen = le16(payload, offset + 18);
        int metaId = le32(payload, offset + 20);
        long delta = le64(payload, offset + 24);
        if (HostCoreRuntime.CMD_STORAGE_TRANSFER_HEADER_BYTES + idLen != length) {
            runtime.diagnostics().error(
                "CMD_STORAGE_TRANSFER_BAD_LEN",
                "CMD_STORAGE_TRANSFER id_len=" + idLen + " does not match len=" + length
            );
            return;
        }
        if (delta == 0L) {
            return;
        }
        if (!PortMirrorContainer.isValidSide(face)) {
            runtime.diagnostics().error("CMD_STORAGE_TRANSFER_BAD_FACE", "CMD_STORAGE_TRANSFER invalid face=" + face);
            return;
        }
        boolean simulate = ((modeFlags | flags) & HostCoreRuntime.STORAGE_FLAG_SIMULATE) != 0;
        Direction dir = face == PortMirrorContainer.FACE_NONE ? null : Direction.from3DDataValue(face);
        ServerLevel lvl = levelForDim(dim);
        if (lvl == null) {
            runtime.diagnostics().error("CMD_STORAGE_TRANSFER_NO_DIM", "CMD_STORAGE_TRANSFER unknown dim=" + dim);
            return;
        }
        BlockPos pos = new BlockPos(x, y, z);
        if (!lvl.isLoaded(pos)) {
            runtime.diagnostics().error(
                "CMD_STORAGE_TRANSFER_UNLOADED",
                "CMD_STORAGE_TRANSFER target chunk unloaded at (" + dim + "," + x + "," + y + "," + z + ")"
            );
            return;
        }
        Container container = HopperBlockEntity.getContainerAt(lvl, pos);
        if (container == null && lvl.getBlockEntity(pos) instanceof Container beContainer) {
            container = beContainer;
        }
        if (container == null) {
            runtime.diagnostics().error(
                "CMD_STORAGE_TRANSFER_NO_CONTAINER",
                "CMD_STORAGE_TRANSFER no container at (" + dim + "," + x + "," + y + "," + z
                    + ") face=" + face + " delta=" + delta
            );
            if (!simulate) {
                reconcilePortMirror(dim, x, y, z, face, dir, null);
            }
            return;
        }
        String itemId = idLen > 0
            ? new String(payload, offset + HostCoreRuntime.CMD_STORAGE_TRANSFER_HEADER_BYTES, idLen, StandardCharsets.UTF_8)
            : "";
        Identifier ident = itemId.isEmpty() ? null : Identifier.tryParse(itemId);
        Item item = (ident != null && BuiltInRegistries.ITEM.containsKey(ident))
            ? BuiltInRegistries.ITEM.getValue(ident)
            : null;
        if (item == null || item == Items.AIR) {
            runtime.diagnostics().error(
                "CMD_STORAGE_TRANSFER_UNKNOWN_ITEM",
                "CMD_STORAGE_TRANSFER unresolved item='" + itemId + "' at (" + dim + "," + x + "," + y + "," + z + ")"
            );
            if (!simulate) {
                reconcilePortMirror(dim, x, y, z, face, dir, container);
            }
            return;
        }
        ItemStack template = buildItemStack(item, Xxh64.hash(itemId), 1, metaId, "CMD_STORAGE_TRANSFER_META");
        if (template == null || template.isEmpty()) {
            if (!simulate) {
                reconcilePortMirror(dim, x, y, z, face, dir, container);
            }
            return;
        }
        final Container target = container;
        int[] slots = accessibleSlots(target, dir);
        ContainerTransfer.ExternalSlotView view = new ContainerTransfer.ExternalSlotView() {
            @Override
            public boolean isEmpty(int slot) {
                return target.getItem(slot).isEmpty();
            }

            @Override
            public boolean matchesTemplate(int slot) {
                return ItemStack.isSameItemSameComponents(target.getItem(slot), template);
            }

            @Override
            public int count(int slot) {
                return target.getItem(slot).getCount();
            }

            @Override
            public int maxStack(int slot) {
                ItemStack cur = target.getItem(slot);
                ItemStack ref = cur.isEmpty() ? template : cur;
                return Math.min(target.getMaxStackSize(ref), ref.getMaxStackSize());
            }

            @Override
            public boolean canInsert(int slot) {
                if (!target.canPlaceItem(slot, template)) {
                    return false;
                }
                if (target instanceof WorldlyContainer wc && dir != null) {
                    return wc.canPlaceItemThroughFace(slot, template, dir);
                }
                return true;
            }

            @Override
            public boolean canExtract(int slot) {
                if (target instanceof WorldlyContainer wc && dir != null) {
                    return wc.canTakeItemThroughFace(slot, target.getItem(slot), dir);
                }
                return true;
            }

            @Override
            public void grow(int slot, int amount) {
                ItemStack cur = target.getItem(slot);
                cur.grow(amount);
                target.setItem(slot, cur);
            }

            @Override
            public void setTemplate(int slot, int amount) {
                target.setItem(slot, template.copyWithCount(amount));
            }

            @Override
            public int remove(int slot, int amount) {
                return target.removeItem(slot, amount).getCount();
            }

            @Override
            public void markChanged() {
                target.setChanged();
            }
        };
        long moved = ContainerTransfer.applyDelta(view, slots, delta, simulate);
        if (!simulate) {
            if (moved != 0L && runtime.isPortMirrorActive()) {
                markContainerPortDirty(dim, pos, lvl.getBlockState(pos));
            }
            if (moved != delta) {
                runtime.diagnostics().error(
                    "CMD_STORAGE_TRANSFER_MISMATCH",
                    "CMD_STORAGE_TRANSFER diverged at (" + dim + "," + x + "," + y + "," + z
                        + ") face=" + face + " item=" + itemId + " requested=" + delta + " moved=" + moved
                        + "; reconciling port mirror"
                );
                reconcilePortMirror(dim, x, y, z, face, dir, target);
            }
        }
    }

    private static final class ModLoopingSound extends AbstractTickableSoundInstance {
        ModLoopingSound(
            SoundEvent event,
            SoundSource source,
            float volume,
            float pitch,
            boolean relative,
            SoundInstance.Attenuation attenuation,
            double x,
            double y,
            double z
        ) {
            super(event, source, SoundInstance.createUnseededRandom());
            this.looping = true;
            this.delay = 0;
            this.relative = relative;
            this.attenuation = attenuation;
            update(volume, pitch, x, y, z);
        }

        void update(float volume, float pitch, double x, double y, double z) {
            this.volume = volume;
            this.pitch = pitch;
            this.x = this.relative ? 0.0d : x;
            this.y = this.relative ? 0.0d : y;
            this.z = this.relative ? 0.0d : z;
        }

        void requestStop() {
            stop();
        }

        @Override
        public void tick() {
            // Gain, pitch, and position are modulated directly via SOUND_UPDATE commands.
        }
    }

    private SoundEvent resolveSoundByHash(long soundHash) {
        if (soundHash == 0L) {
            return null;
        }
        int size = BuiltInRegistries.SOUND_EVENT.size();
        if (soundByHash == null || soundIndexRegistrySize != size) {
            HashMap<Long, SoundEvent> built = new HashMap<>(Math.max(64, size * 2));
            for (SoundEvent ev : BuiltInRegistries.SOUND_EVENT) {
                Identifier key = BuiltInRegistries.SOUND_EVENT.getKey(ev);
                if (key != null) {
                    built.put(Xxh64.hash(key.toString()), ev);
                }
            }
            this.soundByHash = built;
            this.soundIndexRegistrySize = size;
        }
        return soundByHash.get(soundHash);
    }

    private void handleSoundCommand(int flags, byte[] payload, int offset, int length) {
        if (payload == null || length != HostAbi.CMD_SOUND_BYTES
            || offset < 0 || offset > payload.length - length) {
            runtime.diagnostics().warn("CMD_SOUND_BAD", "Dropped malformed CMD_SOUND len=" + length);
            return;
        }
        long soundHash = le64(payload, offset);
        long voiceId = le64(payload, offset + 8);
        float x = Float.intBitsToFloat(le32(payload, offset + 16));
        float y = Float.intBitsToFloat(le32(payload, offset + 20));
        float z = Float.intBitsToFloat(le32(payload, offset + 24));
        float volume = le16(payload, offset + 28) / 256.0f;
        float pitch = le16(payload, offset + 30) / 256.0f;
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
            runtime.diagnostics().warn("CMD_SOUND_BAD", "Dropped CMD_SOUND with non-finite position");
            return;
        }
        Minecraft mc = this.client;
        SoundManager sm = mc != null ? mc.getSoundManager() : null;
        if (sm == null) {
            runtime.diagnostics().warn("CMD_SOUND_NO_CLIENT", "CMD_SOUND skipped: SoundManager unavailable");
            return;
        }
        if ((flags & HostAbi.SOUND_STOP) != 0) {
            SoundInstance prev = activeSoundVoices.remove(voiceId);
            if (prev instanceof ModLoopingSound mls) {
                mls.requestStop();
            }
            if (prev != null) {
                sm.stop(prev);
            }
            return;
        }
        boolean loop = (flags & HostAbi.SOUND_LOOP) != 0;
        if ((flags & HostAbi.SOUND_UPDATE) != 0) {
            SoundInstance prev = activeSoundVoices.get(voiceId);
            if (prev instanceof ModLoopingSound mls && !mls.isStopped() && sm.isActive(prev)) {
                mls.update(volume, pitch, x, y, z);
                return;
            }
            if (!loop) {
                runtime.diagnostics().warn("CMD_SOUND_NO_VOICE", "CMD_SOUND update for inactive voiceId=" + voiceId);
                return;
            }
        }
        SoundEvent event = resolveSoundByHash(soundHash);
        if (event == null) {
            runtime.diagnostics().warn(
                "CMD_SOUND_UNKNOWN",
                "CMD_SOUND unknown soundHash=0x" + Long.toHexString(soundHash)
            );
            return;
        }
        if (voiceId != 0L) {
            SoundInstance prev = activeSoundVoices.remove(voiceId);
            if (prev instanceof ModLoopingSound mls) {
                mls.requestStop();
            }
            if (prev != null) {
                sm.stop(prev);
            }
        }
        boolean ui2d = (flags & HostAbi.SOUND_UI_2D) != 0;
        SoundSource source = ui2d ? SoundSource.UI : SoundSource.BLOCKS;
        SoundInstance.Attenuation atten = ui2d ? SoundInstance.Attenuation.NONE : SoundInstance.Attenuation.LINEAR;
        // Held as Object so that verifying this method on a dedicated server does not load SoundInstance.
        Object voice;
        if (loop) {
            voice = new ModLoopingSound(event, source, volume, pitch, ui2d, atten, x, y, z);
        } else {
            voice = new SimpleSoundInstance(
                event.location(),
                source,
                volume,
                pitch,
                SoundInstance.createUnseededRandom(),
                false,
                0,
                atten,
                ui2d ? 0.0d : x,
                ui2d ? 0.0d : y,
                ui2d ? 0.0d : z,
                ui2d
            );
        }
        SoundInstance inst = (SoundInstance) voice;
        sm.play(inst);
        if (voiceId != 0L) {
            activeSoundVoices.put(voiceId, inst);
        }
    }

    private ParticleType<?> resolveParticleByHash32(int partId) {
        int size = BuiltInRegistries.PARTICLE_TYPE.size();
        if (particleByHash32 == null || particleIndexRegistrySize != size) {
            HashMap<Integer, ParticleType<?>> built = new HashMap<>(Math.max(64, size * 2));
            for (ParticleType<?> type : BuiltInRegistries.PARTICLE_TYPE) {
                Identifier key = BuiltInRegistries.PARTICLE_TYPE.getKey(type);
                if (key != null) {
                    built.putIfAbsent((int) Xxh64.hash(key.toString()), type);
                }
            }
            this.particleByHash32 = built;
            this.particleIndexRegistrySize = size;
        }
        return particleByHash32.get(partId);
    }

    private static ParticleOptions toParticleOptions(ParticleType<?> type, int rgba) {
        if (type instanceof SimpleParticleType simple) {
            return simple;
        }
        int rgb = (rgba >>> 8) & 0x00FF_FFFF;
        int argb = ((rgba & 0xFF) << 24) | rgb;
        if (type == ParticleTypes.DUST) {
            return new DustParticleOptions(rgb, 1.0f);
        }
        if (type == ParticleTypes.ENTITY_EFFECT) {
            return ColorParticleOption.create(ParticleTypes.ENTITY_EFFECT, argb);
        }
        if (type == ParticleTypes.TINTED_LEAVES) {
            return ColorParticleOption.create(ParticleTypes.TINTED_LEAVES, argb);
        }
        if (type == ParticleTypes.FLASH) {
            return ColorParticleOption.create(ParticleTypes.FLASH, argb);
        }
        return null;
    }

    private void handleParticleBatchCommand(int flags, byte[] payload, int offset, int length) {
        if (payload == null || length < CMD_PARTICLE_BATCH_HEADER_BYTES
            || offset < 0 || offset > payload.length - length) {
            runtime.diagnostics().warn("CMD_PARTICLE_BAD_LEN", "Dropped malformed CMD_PARTICLE_BATCH len=" + length);
            return;
        }
        int partId = le32(payload, offset);
        long countLong = Integer.toUnsignedLong(le32(payload, offset + 4));
        if (countLong == 0L) {
            return;
        }
        int rem = length - CMD_PARTICLE_BATCH_HEADER_BYTES;
        // runtime/world.blood spawn_particle emits a single 16-byte (x,y,z,rgba) entry with count >= 1;
        // abi_schema.blood also permits 8 + count * 16 bytes for explicit per-particle positions.
        boolean singleRepeated = (rem == CMD_PARTICLE_BATCH_ENTRY_BYTES && countLong > 1L);
        if (!singleRepeated && (countLong > rem / CMD_PARTICLE_BATCH_ENTRY_BYTES
            || countLong * CMD_PARTICLE_BATCH_ENTRY_BYTES != rem)) {
            runtime.diagnostics().warn(
                "CMD_PARTICLE_BAD_LEN",
                "CMD_PARTICLE_BATCH length mismatch: count=" + countLong + " len=" + length
            );
            return;
        }
        Minecraft mc = this.client;
        ClientLevel lvl = mc != null ? mc.level : null;
        if (lvl == null) {
            return;
        }
        int targetDim = (short) flags;
        if ((short) dimensionId(asLevel(lvl)) != targetDim) {
            return;
        }
        ParticleType<?> type = resolveParticleByHash32(partId);
        if (type == null) {
            runtime.diagnostics().warn(
                "CMD_PARTICLE_UNKNOWN",
                "CMD_PARTICLE_BATCH unknown partId=0x" + Integer.toHexString(partId)
            );
            return;
        }
        int count = (int) Math.min(countLong, MAX_PARTICLES_PER_BATCH);
        if (singleRepeated) {
            int base = offset + CMD_PARTICLE_BATCH_HEADER_BYTES;
            float x = Float.intBitsToFloat(le32(payload, base));
            float y = Float.intBitsToFloat(le32(payload, base + 4));
            float z = Float.intBitsToFloat(le32(payload, base + 8));
            int rgba = le32(payload, base + 12);
            if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
                return;
            }
            ParticleOptions opts = toParticleOptions(type, rgba);
            if (opts == null) {
                runtime.diagnostics().warn(
                    "CMD_PARTICLE_UNSUPPORTED",
                    "CMD_PARTICLE_BATCH particle type requires extra parameters: " + BuiltInRegistries.PARTICLE_TYPE.getKey(type)
                );
                return;
            }
            for (int i = 0; i < count; i++) {
                lvl.addParticle(opts, x, y, z, 0.0d, 0.0d, 0.0d);
            }
            return;
        }
        for (int i = 0; i < count; i++) {
            int base = offset + CMD_PARTICLE_BATCH_HEADER_BYTES + i * CMD_PARTICLE_BATCH_ENTRY_BYTES;
            float x = Float.intBitsToFloat(le32(payload, base));
            float y = Float.intBitsToFloat(le32(payload, base + 4));
            float z = Float.intBitsToFloat(le32(payload, base + 8));
            int rgba = le32(payload, base + 12);
            if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
                continue;
            }
            ParticleOptions opts = toParticleOptions(type, rgba);
            if (opts == null) {
                runtime.diagnostics().warn(
                    "CMD_PARTICLE_UNSUPPORTED",
                    "CMD_PARTICLE_BATCH particle type requires extra parameters: " + BuiltInRegistries.PARTICLE_TYPE.getKey(type)
                );
                return;
            }
            lvl.addParticle(opts, x, y, z, 0.0d, 0.0d, 0.0d);
        }
    }

    /** Handles {@code CMD_CLIPBOARD} sub-ops not already delivered by {@link ClientText} ({@code op == 2} TypeText). */
    private void handleClipboardTypeTextCommand(byte[] payload, int offset, int length) {
        if (payload == null || length < CMD_CLIPBOARD_HEADER_BYTES
            || offset < 0 || offset > payload.length - length) {
            runtime.diagnostics().warn("CMD_CLIPBOARD_BAD", "Dropped malformed CMD_CLIPBOARD len=" + length);
            return;
        }
        int op = payload[offset] & 0xFF;
        if (op != CLIPBOARD_OP_TYPE_TEXT) {
            runtime.diagnostics().warn("CMD_CLIPBOARD_BAD_OP", "CMD_CLIPBOARD unsupported op=" + op);
            return;
        }
        if (!runtime.isAgentEnabled()) {
            return;
        }
        String text = new String(payload, offset + CMD_CLIPBOARD_HEADER_BYTES, length - CMD_CLIPBOARD_HEADER_BYTES, StandardCharsets.UTF_8);
        Mc264AgentDriver.enqueueTypeText(runtime, text);
    }

    /** Handles {@code CMD_SELECT_HOTBAR} (4 B {@code slot: u32} in {@code 0..8}). */
    private void handleSelectHotbarCommand(byte[] payload, int offset, int length) {
        if (payload == null || length < 4 || offset < 0 || offset > payload.length - length) {
            runtime.diagnostics().warn("CMD_SELECT_HOTBAR_BAD", "Dropped malformed CMD_SELECT_HOTBAR len=" + length);
            return;
        }
        int slot = le32(payload, offset);
        if (slot < 0 || slot > 8) {
            runtime.diagnostics().warn("CMD_SELECT_HOTBAR_BAD", "Dropped out-of-range CMD_SELECT_HOTBAR slot=" + slot);
            return;
        }
        Minecraft mc = this.client;
        if (mc != null && mc.player != null) {
            asPlayer(mc.player).getInventory().setSelectedSlot(slot);
        }
    }

    private void handleMarkSectionDirtyCommand(int flags, byte[] payload, int offset, int length) {
        if (payload == null || length < 12 || offset < 0 || offset > payload.length - length) {
            runtime.diagnostics().warn("CMD_MARK_SECTION_DIRTY_BAD", "Dropped malformed CMD_MARK_SECTION_DIRTY len=" + length);
            return;
        }
        Minecraft mc = this.client;
        ClientLevel lvl = mc != null ? mc.level : null;
        if (lvl == null) {
            return;
        }
        if ((short) dimensionId(asLevel(lvl)) != (short) flags) {
            return;
        }
        int sx = le32(payload, offset);
        int sy = le32(payload, offset + 4);
        int sz = le32(payload, offset + 8);
        lvl.setSectionRangeDirty(sx, sy, sz, sx, sy, sz);
    }

    private void handleDirtyChunkCommand(byte[] payload, int offset, int length) {
        if (payload == null || length < 16 || offset < 0 || offset > payload.length - length) {
            runtime.diagnostics().warn("CMD_DIRTY_CHUNK_BAD", "Dropped malformed CMD_DIRTY_CHUNK len=" + length);
            return;
        }
        Minecraft mc = this.client;
        ClientLevel lvl = mc != null ? mc.level : null;
        if (lvl == null) {
            return;
        }
        int dim = le32(payload, offset);
        if (dimensionId(asLevel(lvl)) != dim) {
            return;
        }
        int sx = le32(payload, offset + 4) >> 4;
        int sy = le32(payload, offset + 8) >> 4;
        int sz = le32(payload, offset + 12) >> 4;
        lvl.setSectionRangeDirty(sx, sy, sz, sx, sy, sz);
    }

    private void handleConsumeHeldCommand(MinecraftServer srv, byte[] payload, int offset, int length) {
        if (length < 8) {
            runtime.diagnostics().warn("CMD_CONSUME_HELD_BAD", "Dropped malformed CMD_CONSUME_HELD len=" + length);
            return;
        }
        int count = le32(payload, offset);
        int hand = le32(payload, offset + 4);
        if (count <= 0 || (hand != 0 && hand != 1)) {
            runtime.diagnostics().warn(
                "CMD_CONSUME_HELD_BAD",
                "Rejected CMD_CONSUME_HELD count=" + count + " hand=" + hand
            );
            return;
        }
        ServerPlayer sp = null;
        long actor = runtime.activeServerCommandActor();
        if (actor != 0L) {
            Entity target = resolveTargetEntity(srv, actor, (int) actor);
            if (target instanceof ServerPlayer found) {
                sp = found;
            }
        } else if (srv.getPlayerList() != null) {
            List<ServerPlayer> players = srv.getPlayerList().getPlayers();
            if (players.size() == 1) {
                sp = players.get(0);
            }
        }
        if (sp == null) {
            runtime.diagnostics().warn(
                "CMD_CONSUME_HELD_NO_PLAYER",
                "Ignored CMD_CONSUME_HELD: no unambiguous target player (actor=" + actor + ")"
            );
            return;
        }
        if (sp.isCreative() || sp.hasInfiniteMaterials()) {
            return;
        }
        InteractionHand ih = hand == 1 ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        ItemStack held = sp.getItemInHand(ih);
        if (held == null || held.isEmpty()) {
            return;
        }
        held.shrink(count);
        if (held.isEmpty()) {
            sp.setItemInHand(ih, ItemStack.EMPTY);
        }
        sp.getInventory().setChanged();
        AbstractContainerMenu activeMenu = sp.containerMenu;
        if (activeMenu != null) {
            activeMenu.broadcastChanges();
        }
        AbstractContainerMenu invMenu = sp.inventoryMenu;
        if (invMenu != null && invMenu != activeMenu) {
            invMenu.broadcastChanges();
        }
        forceRepublishServerPlayerInventory(sp, liveEntityId(sp.getId()));
    }

    /**
     * Widens a client level. Passing a {@code ClientLevel} where a {@link Level} is expected makes the verifier load
     * {@code ClientLevel} together with this class, and a dedicated server does not have it.
     */
    private static Level asLevel(Object level) {
        return (Level) level;
    }

    /** Widens a client player, for the same reason as {@link #asLevel}. */
    private static Player asPlayer(Object player) {
        return (Player) player;
    }

    /** Maps a {@link Level}'s dimension key to Marrow's compact integer dimension ID. */
    public static int dimensionId(Level level) {
        return Mc264WorldIdentity.dimensionId(level);
    }

    /** Registers a typed {@link MarrowBlock} and initializes its {@link BlockState} caches. */
    public MarrowBlock registerBlock(
        int defId,
        String id,
        BlockBehaviour.Properties props,
        boolean signalSource,
        VoxelShape outline,
        VoxelShape collision
    ) {
        return registerBlock(defId, 0, id, props, signalSource, outline, collision);
    }

    /** Registers a typed {@link MarrowBlock} with {@code MCNT} {@code stateBits} properties. */
    public MarrowBlock registerBlock(
        int defId,
        int stateBits,
        String id,
        BlockBehaviour.Properties props,
        boolean signalSource,
        VoxelShape outline,
        VoxelShape collision
    ) {
        ResourceKey<Block> key = ResourceKey.create(Registries.BLOCK, Identifier.parse(id));
        MarrowBlock block = new MarrowBlock(defId, stateBits, props.setId(key), signalSource, outline, collision, runtime);
        return registerBlockInstance(defId, key, block);
    }

    private <T extends Block> T registerBlockInstance(int defId, ResourceKey<Block> key, T block) {
        Registry.register(BuiltInRegistries.BLOCK, key, block);
        for (BlockState state : block.getStateDefinition().getPossibleStates()) {
            if (Block.BLOCK_STATE_REGISTRY.getId(state) == -1) {
                Block.BLOCK_STATE_REGISTRY.add(state);
            }
            state.initCache();
        }
        registeredBlocksByDefId.put(defId, block);
        return block;
    }

    private static BlockBehaviour.Properties buildBlockProperties(McntDefs.BlockDef bd) {
        float hardness = Float.isFinite(bd.hardness()) ? bd.hardness() : 1.5f;
        float blastRes = Float.isFinite(bd.blastRes()) && bd.blastRes() >= 0.0f ? bd.blastRes() : Math.max(0.0f, hardness);
        BlockBehaviour.Properties props = BlockBehaviour.Properties.of().strength(hardness, blastRes);
        int light = Math.clamp(bd.lightLevel(), 0, 15);
        if (light > 0) {
            if (bd.base().isNone() && (bd.stateBits() & McntDefs.STATE_LIT) != 0) {
                props.lightLevel(state -> state.getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.LIT) ? light : 0);
            } else if (bd.base().isNone() && (bd.stateBits() & McntDefs.STATE_ACTIVE) != 0) {
                props.lightLevel(state -> state.getValue(MarrowBlock.ACTIVE) ? light : 0);
            } else {
                props.lightLevel(state -> light);
            }
        }
        if ((bd.flags() & McntDefs.BLK_REQUIRES_TOOL) != 0) {
            props.requiresCorrectToolForDrops();
        }
        if ((bd.flags() & McntDefs.BLK_REPLACEABLE) != 0) {
            props.replaceable();
        }
        if ((bd.flags() & McntDefs.BLK_NO_COLLISION) != 0) {
            props.noCollision();
        }
        if ((bd.flags() & McntDefs.BLK_OPAQUE) == 0
            || bd.renderLayer() != McntDefs.RENDER_SOLID
            || (bd.flags() & McntDefs.BLK_SUB_BOX_SHAPE) != 0) {
            props.noOcclusion();
        }
        if (bd.base().isNone()) {
            if ((bd.flags() & McntDefs.BLK_TICKLESS) == 0) {
                props.pushReaction(PushReaction.IMMOVEABLE);
            }
        } else {
            MarrowBlockBases.applyBaseProperties(bd.base().kind(), props);
        }
        return props;
    }

    /** Registers a typed {@link MarrowItem}. */
    public MarrowItem registerItem(int defId, String id, Item.Properties props) {
        ResourceKey<Item> key = ResourceKey.create(Registries.ITEM, Identifier.parse(id));
        MarrowItem item = new MarrowItem(defId, props.setId(key), runtime);
        MarrowItem reg = Registry.register(BuiltInRegistries.ITEM, key, item);
        registeredItemsByDefId.put(defId, reg);
        return reg;
    }

    /** Registers a typed {@link MarrowBlockItem} paired with an already-registered {@link Block}. */
    public MarrowBlockItem registerBlockItem(int defId, String id, Block block, Item.Properties props) {
        ResourceKey<Item> key = ResourceKey.create(Registries.ITEM, Identifier.parse(id));
        MarrowBlockItem item = new MarrowBlockItem(defId, block, props.setId(key).useBlockDescriptionPrefix());
        MarrowBlockItem reg = Registry.register(BuiltInRegistries.ITEM, key, item);
        reg.registerBlocks(Item.BY_BLOCK, reg);
        registeredItemsByDefId.put(defId, reg);
        return reg;
    }

    // -----------------------------------------------------------------------
    // Static hook entrypoints called by Mc264Hooks
    // -----------------------------------------------------------------------

    private volatile boolean contentRegistered;

    private record RegisteredModItem(ItemDef88 def, Item item) {}

    /**
     * Registers all loaded {@code MCNT} blocks, items, entities, sound events, and creative tabs
     * into {@link BuiltInRegistries} before freeze. Idempotent across repeated calls.
     *
     * @return total number of newly registered registry entries.
     */
    public synchronized int registerLoadedContent() {
        if (contentRegistered) {
            return 0;
        }
        contentRegistered = true;
        McntDefs.BlockDef[] blocks = runtime.blockDefs();
        ItemDef88[] items = runtime.itemDefs();
        Msh2ShapeReader shapes = runtime.shapeReader();
        HashMap<String, Block> byId = new HashMap<>(Math.max(16, blocks.length * 2));
        HashMap<Integer, Block> byDefId = new HashMap<>(Math.max(16, blocks.length * 2));
        int registered = 0;
        // Register non-stair blocks first so Stairs.of resolves regardless of declaration order.
        for (int pass = 0; pass < 2; pass++) {
            boolean stairsPass = pass == 1;
            for (McntDefs.BlockDef bd : blocks) {
                boolean isStairs = bd.base().kind() == McntDefs.BLOCK_BASE_STAIRS;
                if (isStairs != stairsPass) {
                    continue;
                }
                Identifier parsed = Identifier.tryParse(bd.id());
                if (parsed == null) {
                    runtime.diagnostics().warn("MCNT_BLOCK_ID", "Skipping invalid block ID: " + bd.id());
                    continue;
                }
                if (BuiltInRegistries.BLOCK.containsKey(parsed)) {
                    Block existing = BuiltInRegistries.BLOCK.getValue(parsed);
                    byId.put(bd.id(), existing);
                    byDefId.put(bd.defId(), existing);
                    registeredBlocksByDefId.put(bd.defId(), existing);
                    continue;
                }
                BlockBehaviour.Properties props = buildBlockProperties(bd);
                Block blk;
                if (bd.base().isNone()) {
                    boolean signalSource = (bd.flags() & McntDefs.BLK_EMITS_REDSTONE) != 0;
                    VoxelShape outline = Shapes.block();
                    VoxelShape collision = Shapes.block();
                    Msh2ShapeReader blockShapes = null;
                    if (shapes != null && shapes.hasAnyShape(bd.defId())) {
                        blockShapes = shapes;
                        double[][] defOut = shapes.lookupExact(
                            bd.defId(), Msh2ShapeReader.STATE_DEFAULT, Msh2ShapeReader.OUTLINE);
                        double[][] defCol = shapes.lookupExact(
                            bd.defId(), Msh2ShapeReader.STATE_DEFAULT, Msh2ShapeReader.COLLISION);
                        outline = defOut != null ? MarrowBlock.toVoxelShape(defOut) : Shapes.block();
                        collision = defCol != null ? MarrowBlock.toVoxelShape(defCol) : outline;
                        boolean anyNonFull = !Block.isShapeFullBlock(outline) || !Block.isShapeFullBlock(collision);
                        boolean allColEmpty = collision.isEmpty();
                        for (int sk : shapes.stateKeysForBlock(bd.defId())) {
                            if (sk == Msh2ShapeReader.STATE_DEFAULT) {
                                continue;
                            }
                            double[][] skOut = shapes.lookup(bd.defId(), sk, Msh2ShapeReader.OUTLINE);
                            double[][] skCol = shapes.lookup(bd.defId(), sk, Msh2ShapeReader.COLLISION);
                            VoxelShape so = skOut != null ? MarrowBlock.toVoxelShape(skOut) : outline;
                            VoxelShape sc = skCol != null ? MarrowBlock.toVoxelShape(skCol) : so;
                            if (!Block.isShapeFullBlock(so) || !Block.isShapeFullBlock(sc)) {
                                anyNonFull = true;
                            }
                            if (!sc.isEmpty()) {
                                allColEmpty = false;
                            }
                        }
                        if (allColEmpty) {
                            props.noCollision();
                        } else if (anyNonFull) {
                            props.noOcclusion();
                        }
                    }
                    boolean faceClicked = (bd.flags() & McntDefs.BLK_FACE_CLICKED) != 0;
                    if ((bd.flags() & McntDefs.BLK_NO_COLLISION) != 0) {
                        collision = Shapes.empty();
                    }
                    ResourceKey<Block> key = ResourceKey.create(Registries.BLOCK, parsed);
                    MarrowBlock mb = new MarrowBlock(
                        bd.defId(), bd.stateBits(), faceClicked, props.setId(key), signalSource,
                        outline, collision, blockShapes, runtime);
                    blk = registerBlockInstance(bd.defId(), key, mb);
                } else {
                    BlockState stairBase = null;
                    if (isStairs) {
                        String of = bd.base().of();
                        if (of.equals(bd.id())) {
                            throw new IllegalStateException("Stairs block '" + bd.id() + "' cannot reference itself");
                        }
                        Block target = byId.get(of);
                        if (target == null) {
                            Identifier ofId = Identifier.tryParse(of);
                            if (ofId != null && BuiltInRegistries.BLOCK.containsKey(ofId)) {
                                target = BuiltInRegistries.BLOCK.getValue(ofId);
                            }
                        }
                        if (target == null) {
                            throw new IllegalStateException("Stairs block '" + bd.id() + "' references missing base block '" + of + "'");
                        }
                        if (target instanceof net.minecraft.world.level.block.StairBlock) {
                            throw new IllegalStateException("Stairs block '" + bd.id() + "' cannot reference stairs block '" + of + "'");
                        }
                        stairBase = target.defaultBlockState();
                    }
                    ResourceKey<Block> key = ResourceKey.create(Registries.BLOCK, parsed);
                    blk = registerBlockInstance(bd.defId(), key, MarrowBlockBases.create(bd, props.setId(key), stairBase, runtime));
                }
                byId.put(bd.id(), blk);
                byDefId.put(bd.defId(), blk);
                registered++;
            }
        }
        HashMap<Integer, Item> itemsByDefId = new HashMap<>(Math.max(16, items.length * 2));
        ArrayList<RegisteredModItem> registeredModItems = new ArrayList<>(items.length);
        for (ItemDef88 it : items) {
            Identifier parsed = Identifier.tryParse(it.id);
            if (parsed == null) {
                runtime.diagnostics().warn("MCNT_ITEM_ID", "Skipping invalid item ID: " + it.id);
                continue;
            }
            if (BuiltInRegistries.ITEM.containsKey(parsed)) {
                Item existing = BuiltInRegistries.ITEM.getValue(parsed);
                registeredItemsByDefId.put(it.defId, existing);
                itemsByDefId.put(it.defId, existing);
                continue;
            }
            Item.Properties props = Mc264ItemProps.buildItemProperties(it, runtime.diagnostics());
            Block paired = byId.get(it.id);
            if (paired == null && it.category == ItemDef88.ITEM_BLOCK_ITEM) {
                paired = byDefId.get(it.blockId);
            }
            Item regItem;
            if (paired instanceof net.minecraft.world.level.block.DoorBlock) {
                ResourceKey<Item> key = ResourceKey.create(Registries.ITEM, parsed);
                net.minecraft.world.item.DoubleHighBlockItem doorItem =
                    new net.minecraft.world.item.DoubleHighBlockItem(paired, props.setId(key).useBlockDescriptionPrefix());
                net.minecraft.world.item.DoubleHighBlockItem reg = Registry.register(BuiltInRegistries.ITEM, key, doorItem);
                reg.registerBlocks(Item.BY_BLOCK, reg);
                registeredItemsByDefId.put(it.defId, reg);
                regItem = reg;
            } else if (paired != null) {
                regItem = registerBlockItem(it.defId, it.id, paired, props);
            } else {
                regItem = registerItem(it.defId, it.id, props);
            }
            itemsByDefId.put(it.defId, regItem);
            registeredModItems.add(new RegisteredModItem(it, regItem));
            registered++;
        }
        McntDefs.EntityDef[] entities = runtime.entityDefs();
        for (McntDefs.EntityDef ed : entities) {
            Identifier parsed = Identifier.tryParse(ed.id);
            if (parsed == null) {
                runtime.diagnostics().warn("MCNT_ENTITY_ID", "Skipping invalid entity ID: " + ed.id);
                continue;
            }
            if (BuiltInRegistries.ENTITY_TYPE.containsKey(parsed)) {
                continue;
            }
            MobCategory category = switch (ed.spawnGroup) {
                case McntDefs.SPAWN_MONSTER -> MobCategory.MONSTER;
                case McntDefs.SPAWN_CREATURE -> MobCategory.CREATURE;
                case McntDefs.SPAWN_AMBIENT -> MobCategory.AMBIENT;
                case McntDefs.SPAWN_WATER -> MobCategory.WATER_CREATURE;
                default -> MobCategory.MISC;
            };
            float width = Float.isFinite(ed.width) && ed.width > 0.0f ? ed.width : 0.6f;
            float height = Float.isFinite(ed.height) && ed.height > 0.0f ? ed.height : 1.8f;
            int defId = ed.defId;
            List<McntDefs.EntitySeat> seats = ed.seats;
            boolean noSneak = ed.noSneakDismount;
            boolean saveable = (ed.flags & McntDefs.ENT_SAVEABLE) != 0;
            EntityType.Builder<MarrowEntity> builder = EntityType.Builder.<MarrowEntity>of(
                (t, lvl) -> new MarrowEntity(t, lvl, defId, 0L, seats, noSneak, ed.flags), category).sized(width, height);
            if (Float.isFinite(ed.eyeHeight) && ed.eyeHeight > 0.0f) {
                builder.eyeHeight(ed.eyeHeight);
            }
            if (ed.trackingRange > 0) {
                builder.clientTrackingRange(ed.trackingRange);
            }
            if (ed.updateInterval > 0) {
                builder.updateInterval(ed.updateInterval);
            }
            if ((ed.flags & McntDefs.ENT_FIRE_IMMUNE) != 0) {
                builder.fireImmune();
            }
            if ((ed.flags & McntDefs.ENT_SUMMONABLE) == 0) {
                builder.noSummon();
            }
            if (!saveable) {
                builder.noSave();
            }
            ResourceKey<EntityType<?>> key = ResourceKey.create(Registries.ENTITY_TYPE, parsed);
            EntityType<MarrowEntity> built;
            boolean prevCheckDfu = SharedConstants.CHECK_DATA_FIXER_SCHEMA;
            SharedConstants.CHECK_DATA_FIXER_SCHEMA = false;
            try {
                built = builder.build(key);
            } finally {
                SharedConstants.CHECK_DATA_FIXER_SCHEMA = prevCheckDfu;
            }
            EntityType<MarrowEntity> type = Registry.register(BuiltInRegistries.ENTITY_TYPE, key, built);
            registeredEntitiesByDefId.put(defId, type);
            registeredEntityDefsByType.put(type, ed);
            registered++;
        }
        registered += registerLoadedSounds(runtime.soundDefs());
        registered += registerLoadedCreativeTabs(runtime.creativeTabDefs(), itemsByDefId, registeredModItems);
        return registered;
    }

    private int registerLoadedSounds(McntDefs.SoundDef[] sounds) {
        int count = 0;
        for (McntDefs.SoundDef sd : sounds) {
            Identifier parsed = Identifier.tryParse(sd.id());
            if (parsed == null) {
                runtime.diagnostics().warn("MCNT_SOUND_ID", "Skipping invalid sound ID: " + sd.id());
                continue;
            }
            if (BuiltInRegistries.SOUND_EVENT.containsKey(parsed)) {
                continue;
            }
            SoundEvent event = sd.isFixedRange()
                ? SoundEvent.createFixedRangeEvent(parsed, sd.range())
                : SoundEvent.createVariableRangeEvent(parsed);
            ResourceKey<SoundEvent> key = ResourceKey.create(Registries.SOUND_EVENT, parsed);
            Registry.register(BuiltInRegistries.SOUND_EVENT, key, event);
            count++;
        }
        return count;
    }

    private int registerLoadedCreativeTabs(
        McntDefs.CreativeTabDef[] tabs,
        Map<Integer, Item> itemsByDefId,
        List<RegisteredModItem> modItems
    ) {
        if (tabs.length == 0 && modItems.isEmpty()) {
            return 0;
        }
        McntDefs.CreativeTabDef[] sorted = tabs.clone();
        Arrays.sort(sorted, McntDefs.CREATIVE_TAB_ORDER);
        HashMap<Integer, McntDefs.CreativeTabDef> tabsByDefId = new HashMap<>(Math.max(8, sorted.length * 2));
        McntDefs.CreativeTabDef declaredDefault = null;
        for (McntDefs.CreativeTabDef td : sorted) {
            tabsByDefId.put(td.defId(), td);
            if (McntDefs.DEFAULT_CREATIVE_TAB_ID.equals(td.id())) {
                declaredDefault = td;
            }
        }
        HashMap<Integer, LinkedHashSet<Item>> tabItems = new HashMap<>(Math.max(8, sorted.length * 2));
        LinkedHashSet<Item> unassigned = new LinkedHashSet<>();
        for (RegisteredModItem ri : modItems) {
            if (ri.item() == null || ri.item() == Items.AIR) {
                continue;
            }
            if (ri.def().tabId == McntDefs.CREATIVE_TAB_HIDDEN) {
                continue;
            }
            McntDefs.CreativeTabDef target = McntDefs.resolveCreativeTab(ri.def().id, ri.def().tabId, tabsByDefId);
            if (target != null) {
                tabItems.computeIfAbsent(target.defId(), k -> new LinkedHashSet<>()).add(ri.item());
            } else {
                unassigned.add(ri.item());
            }
        }
        if (declaredDefault != null && !unassigned.isEmpty()) {
            tabItems.computeIfAbsent(declaredDefault.defId(), k -> new LinkedHashSet<>()).addAll(unassigned);
            unassigned.clear();
        }
        Set<Long> occupied = new HashSet<>();
        // CREATIVE_MODE_TAB is a non-intrusive MappedRegistry: vanilla Holder.Reference values
        // remain unbound until freeze() (after onBeforeRegistryFreeze), so guard with isBound().
        // Vanilla 26.4.1 tabs occupy TOP/BOTTOM columns 0..6; allocateCreativeTabSlot starts at 7.
        BuiltInRegistries.CREATIVE_MODE_TAB.listElements().forEach(ref -> {
            if (ref.isBound()) {
                CreativeModeTab existing = ref.value();
                occupied.add(McntDefs.packCreativeTabSlot(existing.row().ordinal(), existing.column()));
            }
        });
        for (CreativeModeTab existing : creativeTabItems.keySet()) {
            occupied.add(McntDefs.packCreativeTabSlot(existing.row().ordinal(), existing.column()));
        }
        CreativeModeTab.Row[] rows = CreativeModeTab.Row.values();
        int count = 0;
        for (McntDefs.CreativeTabDef td : sorted) {
            LinkedHashSet<Item> assigned = tabItems.get(td.defId());
            Identifier parsed = Identifier.tryParse(td.id());
            if (parsed == null) {
                runtime.diagnostics().warn("MCNT_CREATIVE_TAB_ID", "Skipping invalid creative tab ID: " + td.id());
                if (assigned != null) {
                    unassigned.addAll(assigned);
                }
                continue;
            }
            if (BuiltInRegistries.CREATIVE_MODE_TAB.containsKey(parsed)) {
                if (assigned != null) {
                    unassigned.addAll(assigned);
                }
                continue;
            }
            List<Item> contents = sortItemsByRegistryId(assigned);
            Item iconCandidate = td.iconItemId() == McntDefs.CREATIVE_TAB_ICON_NONE
                ? null
                : itemsByDefId.get(td.iconItemId());
            Item icon = (iconCandidate != null && iconCandidate != Items.AIR)
                ? iconCandidate
                : (!contents.isEmpty() ? contents.getFirst() : Items.CHEST);
            Component title = td.title().isEmpty()
                ? Component.literal(td.id())
                : Component.translatable(td.title());
            long slot = McntDefs.allocateCreativeTabSlot(occupied);
            CreativeModeTab.Row row = rows[(int) (slot >>> 32)];
            int col = (int) slot;
            CreativeModeTab tab = CreativeModeTab.builder(row, col)
                .title(title)
                .icon(() -> new ItemStack(icon))
                .build();
            if (!contents.isEmpty()) {
                creativeTabItems.put(tab, contents);
            }
            ResourceKey<CreativeModeTab> key = ResourceKey.create(Registries.CREATIVE_MODE_TAB, parsed);
            Registry.register(BuiltInRegistries.CREATIVE_MODE_TAB, key, tab);
            count++;
        }
        if (!unassigned.isEmpty()) {
            Identifier fallbackId = Identifier.parse(McntDefs.DEFAULT_CREATIVE_TAB_ID);
            if (!BuiltInRegistries.CREATIVE_MODE_TAB.containsKey(fallbackId)) {
                List<Item> contents = sortItemsByRegistryId(unassigned);
                Item icon = contents.getFirst();
                long slot = McntDefs.allocateCreativeTabSlot(occupied);
                CreativeModeTab.Row row = rows[(int) (slot >>> 32)];
                int col = (int) slot;
                CreativeModeTab tab = CreativeModeTab.builder(row, col)
                    .title(Component.translatableWithFallback("itemGroup.marrow.mods", "Marrow Mods"))
                    .icon(() -> new ItemStack(icon))
                    .build();
                creativeTabItems.put(tab, contents);
                ResourceKey<CreativeModeTab> key = ResourceKey.create(Registries.CREATIVE_MODE_TAB, fallbackId);
                Registry.register(BuiltInRegistries.CREATIVE_MODE_TAB, key, tab);
                count++;
            }
        }
        return count;
    }

    private static List<Item> sortItemsByRegistryId(Collection<Item> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        ArrayList<Item> ordered = new ArrayList<>(items);
        ordered.sort(Comparator.comparing(item -> BuiltInRegistries.ITEM.getKey(item).toString()));
        return List.copyOf(ordered);
    }

    /**
     * Tail hook for {@code CreativeModeTab.buildContents} populating Marrow-registered tabs and
     * their search-tab item sets. {@code CreativeModeTab.Output} is {@code protected} inside the
     * signed {@code net.minecraft.world.item} package in {@code 26.4.1}, so populating the freshly
     * created {@code ItemStackLinkedSet} collections here avoids both reflection and split-package
     * signer errors.
     */
    public static void onBuildCreativeTabContents(
        CreativeModeTab tab,
        CreativeModeTab.ItemDisplayParameters params
    ) {
        Mc264Adapter ad = active;
        if (ad == null || tab == null || params == null) {
            return;
        }
        List<Item> items = ad.creativeTabItems.get(tab);
        if (items == null || items.isEmpty()) {
            return;
        }
        java.util.Collection<ItemStack> display = tab.getDisplayItems();
        java.util.Collection<ItemStack> search = tab.getSearchTabDisplayItems();
        for (Item item : items) {
            if (item != null && item != Items.AIR && item.isEnabled(params.enabledFeatures())) {
                ItemStack stack = new ItemStack(item);
                display.add(stack);
                search.add(stack.copy());
            }
        }
    }

    private AttributeSupplier attributesFor(EntityType<?> type) {
        AttributeSupplier cached = entityAttributes.get(type);
        if (cached != null) {
            return cached;
        }
        McntDefs.EntityDef ed = registeredEntityDefsByType.get(type);
        if (ed == null) {
            return null;
        }
        AttributeSupplier.Builder builder = Mob.createMobAttributes();
        if (Float.isFinite(ed.maxHp) && ed.maxHp > 0.0f) {
            builder.add(Attributes.MAX_HEALTH, ed.maxHp);
        }
        if (Float.isFinite(ed.moveSpeed) && ed.moveSpeed > 0.0f) {
            builder.add(Attributes.MOVEMENT_SPEED, ed.moveSpeed);
        }
        if (Float.isFinite(ed.attackDmg) && ed.attackDmg > 0.0f) {
            builder.add(Attributes.ATTACK_DAMAGE, ed.attackDmg);
        }
        if (Float.isFinite(ed.armor) && ed.armor > 0.0f) {
            builder.add(Attributes.ARMOR, ed.armor);
        }
        AttributeSupplier built = builder.build();
        AttributeSupplier prev = entityAttributes.putIfAbsent(type, built);
        return prev != null ? prev : built;
    }

    /** Redirect target for {@link DefaultAttributes#getSupplier(EntityType)} inside {@link LivingEntity}. */
    public static AttributeSupplier resolveEntityAttributes(EntityType<? extends LivingEntity> type) {
        Mc264Adapter ad = active;
        if (ad != null && type != null) {
            AttributeSupplier supplier = ad.attributesFor(type);
            if (supplier != null) {
                return supplier;
            }
        }
        return DefaultAttributes.getSupplier(type);
    }

    /** Head-veto target for {@link DefaultAttributes#hasSupplier(EntityType)} returning {@code true} for Marrow entities. */
    public static boolean hasMarrowEntityAttributes(EntityType<?> type) {
        Mc264Adapter ad = active;
        return ad != null && type != null && ad.registeredEntityDefsByType.containsKey(type);
    }

    /**
     * Distinct placeholder renderer provider class. {@code MappedRegistry.register} rejects
     * duplicate value references, so each entity type must receive its own instance instead of a
     * shared non-capturing {@code NoopRenderer::new} method reference.
     */
    private static final class MarrowNoopRendererProvider implements EntityRendererProvider<MarrowEntity> {
        @Override
        public EntityRenderer<MarrowEntity, ?> create(EntityRendererProvider.Context ctx) {
            return new NoopRenderer<>(ctx);
        }
    }

    /** Allocates a fresh placeholder {@link EntityRendererProvider} instance for one entity type. */
    private static MarrowNoopRendererProvider newNoopEntityRendererProvider() {
        return new MarrowNoopRendererProvider();
    }

    /** Tail hook for {@code EntityRenderers.bootstrap} registering placeholder renderers for Marrow entities. */
    public static void onRegisterEntityRenderers(WritableRegistry<EntityRendererProvider<?>> registry) {
        Mc264Adapter ad = active;
        if (ad == null || registry == null) {
            return;
        }
        for (EntityType<MarrowEntity> type : ad.registeredEntitiesByDefId.values()) {
            Identifier key = BuiltInRegistries.ENTITY_TYPE.getKey(type);
            if (key != null && !registry.containsKey(key)) {
                Registry.register(registry, key, newNoopEntityRendererProvider());
            }
        }
    }

    public static void onBeforeRegistryFreeze() {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        ad.runtime.ensureContentLoaded();
        ad.registerLoadedContent();
        if (ad.runtime.isDedicatedServer()) {
            ad.runtime.ensureServerInitialized();
            ad.publishBlockFactsIfNeeded();
        }
    }

    private void syncViewport(Minecraft mc) {
        if (mc == null) return;
        Window win = mc.getWindow();
        if (win == null) return;
        int fbW = win.getWidth();
        int fbH = win.getHeight();
        int winW = win.getScreenWidth();
        int winH = win.getScreenHeight();
        int gs = Math.max(1, win.getGuiScale());
        if (fbW > 0 && fbH > 0) {
            runtime.inputNormalizer().updateGlfwViewport(fbW, fbH, winW > 0 ? winW : fbW, winH > 0 ? winH : fbH, gs);
        }
        if (fbW != lastFbWidth || fbH != lastFbHeight) {
            lastFbWidth = fbW;
            lastFbHeight = fbH;
            runtime.onResize(mc, fbW, fbH);
        }
    }

    /** Fails closed before {@code Window.createWindow} calls {@code SDL_CreateWindow} in headless mode. */
    public static void onBeforeWindowCreate() {
        verifyHeadlessWindowing();
    }

    /** Fails closed before {@code Window.show} calls {@code SDL_ShowWindow} in headless mode. */
    public static void onBeforeWindowShow() {
        verifyHeadlessWindowing();
    }

    /** Head-veto for {@code Window.isFocused()} when {@code headless && agentEnabled}. */
    public static boolean shouldSimulateWindowFocused() {
        Mc264Adapter ad = active;
        if (ad == null || !ad.runtime.isAgentEnabled() || !ad.runtime.isHeadless()) {
            return false;
        }
        return Mc264AgentDriver.isSimFocused();
    }

    /** Head-veto for {@code InputConstants.isKeyDown(int)} when {@code headless && agentEnabled}. */
    public static boolean isSynthKeyDown(int scancode) {
        Mc264Adapter ad = active;
        if (ad == null || !ad.runtime.isAgentEnabled() || !ad.runtime.isHeadless()) {
            return false;
        }
        return Mc264AgentDriver.isSynthKeyDown(scancode);
    }

    /** Tail hook for {@code TextInputManager.startTextInput(Object)} when {@code agentEnabled}. */
    public static void onTextInputStarted() {
        Mc264Adapter ad = active;
        if (ad == null || !ad.runtime.isAgentEnabled()) {
            return;
        }
        Mc264AgentDriver.onTextInputStarted();
    }

    /** Tail hook for {@code TextInputManager.stopTextInput()} when {@code agentEnabled}. */
    public static void onTextInputStopped() {
        Mc264Adapter ad = active;
        if (ad == null || !ad.runtime.isAgentEnabled()) {
            return;
        }
        Mc264AgentDriver.onTextInputStopped();
    }

    private static void verifyHeadlessWindowing() {
        Mc264Adapter ad = active;
        if (ad != null) {
            HostCoreAgent.Boot.requireHeadlessWindowingPatched(
                ad.runtime.isHeadless(), ad.runtime.isDedicatedServer());
            return;
        }
        HostCoreAgent.CoreClassTransformer tx = HostCoreAgent.Boot.activeTransformer();
        if (tx != null) {
            tx.requireHeadlessWindowingPatched();
        }
    }

    public static void onClientInit(Minecraft mc) {
        verifyHeadlessWindowing();
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        ad.client = mc;
        ad.textInputOwned = false;
        ad.textInputScreen = null;
        ad.resetPublishedScreenFlags();
        ad.runtime.setClientInstance(mc);
        ad.syncViewport(mc);
        ad.runtime.flushInputToHostFrame();
        ad.ensureBloodstream();
        ad.ensureAtmosphere();
        if (!ad.runtime.isInitialized() && ad.runtime.backend().isBound()) {
            ad.runtime.init(0L);
            if (ad.runtime.isInitialized()) {
                ad.worldBridge.setItemIconResolver(ad::resolveItemStackForIcon);
                ad.runtime.setConfig(RenderpearlWorldBridge.CFG_MRHI_ARENA_REGION, ad.worldBridge.ensureSharedArenaConfig());
                ad.runtime.setConfig("render.accel.host", "1");
                ad.syncPerfAccelHooks();
            }
        } else if (ad.runtime.isInitialized()) {
            ad.syncPerfAccelHooks();
        }
        if (ad.runtime.isInitialized()) {
            ad.syncScreenOpenFlag(mc);
            ad.publishBlockFactsIfNeeded();
            ad.publishStaticRegistryIdsIfNeeded();
            ad.runtime.setConfig(com.marrow.mc264.bloodstream.BloodstreamEngine.CFG_V2_HOST, "1");
        }
        if (ad.runtime.isAgentEnabled()) {
            Mc264AgentDriver.init(ad.runtime);
        }
    }

    private void syncPerfAccelHooks() {
        long mask = runtime.activeHooksMask();
        if (mask == lastSyncedAccelMask) {
            return;
        }
        lastSyncedAccelMask = mask;
        boolean force = RenderAccelState.FORCE;
        RenderAccelState.syncFromHooksMask(mask);
        RenderpearlTerrainAccel.syncFromHooksMask(mask);
        EntityCullBridge.enabled = force || (mask & HostAbi.HOOK_ENTITY_CULL) != 0L;
        HudCacheBridge.enabled = force || (mask & HostAbi.HOOK_HUD_CACHE) != 0L;
        AnimatedSpriteAccel.enabled = force
            || (mask & (HostAbi.HOOK_STATE_DEDUP | HostAbi.HOOK_TERRAIN_DRAW)) != 0L;
    }

    private void dispatchPerfHooksOnTick() {
        long mask = runtime.activeHooksMask();
        long perfBits = HostAbi.HOOK_TERRAIN_REBUILD | HostAbi.HOOK_TERRAIN_DRAW
            | HostAbi.HOOK_ENTITY_CULL | HostAbi.HOOK_HUD_CACHE | HostAbi.HOOK_STATE_DEDUP;
        if ((mask & perfBits) == 0L || !runtime.isInitialized()) {
            return;
        }
        if (client != null) {
            worldBridge.syncCamera(client, runtime.renderFrameSync());
            runtime.flushRenderToHostFrame();
        }
        long meshEp = RenderpearlTerrainAccel.meshUploadEpoch;
        if (meshEp != lastDispatchedMeshEpoch) {
            lastDispatchedMeshEpoch = meshEp;
            runtime.dispatchIfActive(HostAbi.HOOK_TERRAIN_REBUILD);
        }
        long visEp = RenderpearlTerrainAccel.visibleSectionsEpoch;
        if (visEp != lastDispatchedVisEpoch) {
            lastDispatchedVisEpoch = visEp;
            runtime.dispatchIfActive(HostAbi.HOOK_TERRAIN_DRAW);
        }
        runtime.dispatchIfActive(HostAbi.HOOK_ENTITY_CULL);
        runtime.dispatchIfActive(HostAbi.HOOK_HUD_CACHE);
        runtime.dispatchIfActive(HostAbi.HOOK_STATE_DEDUP);
    }

    public static void onClientTick(Minecraft mc) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        ad.client = mc;
        if (mc.level != null) {
            ad.runtime.setClientDimension(dimensionId(asLevel(mc.level)));
        }
        ad.syncViewport(mc);
        boolean remoteOnly = mc.level != null && !mc.isLocalServer() && !mc.hasSingleplayerServer() && ad.server == null;
        if (ad.runtime.isInitialized()) {
            ad.runtime.publishHostServiceCapsMask(HostCoreRuntime.computeHostServiceCapsMask(false, !remoteOnly));
            ad.syncClientSessionState(mc, mc.level != null);
            if (remoteOnly) {
                ad.syncRemoteServerWorldDir(mc);
            } else if (ad.activeRemoteServerDir != null) {
                ad.leaveRemoteServer();
            }
        }
        ad.closeContainerScreen(mc);
        ad.pressScreenButtons(mc);
        ad.syncScreenOpenFlag(mc);
        ad.syncMenuMirror(mc);
        ad.syncHudMirror(mc);
        if (ad.clientRecipes != null) {
            ad.clientRecipes.sync(mc, ad.runtime, ad::itemHash);
        }
        Mc264BlockAppearance.onClientTick(ad, mc);
        ad.audio.syncBeforeHooks(mc);
        ad.syncLodBeforeHooks();
        ad.syncLocalPlayerId(mc);
        OffHeapRegion frame = ad.runtime.hostFrame();
        if (frame != null && frame.address() != 0L) {
            frame.putLong(HostAbi.HF_WORLD_TIME_TICKS, mc.level != null ? asLevel(mc.level).getDefaultClockTime() : 0L);
            int flags = frame.getInt(HostAbi.HF_HOST_FLAGS);
            if ((flags & HostAbi.HOST_FLAG_SPLASH_DONE) == 0 && mc.isGameLoadFinished()) {
                frame.putInt(HostAbi.HF_HOST_FLAGS, flags | HostAbi.HOST_FLAG_SPLASH_DONE);
            }
            // In 26.4.1, item Holder.Reference components bind on world/registry sync (mc.level != null).
            if (!ad.clientVcatPublished && mc.level != null && mc.isGameLoadFinished() && ad.runtime.isInitialized()) {
                byte[] vcat = Mc264VanillaCatalog.buildVcat();
                if (vcat != null && ad.runtime.publishVanillaCatalogVcat(vcat)) {
                    ad.clientVcatPublished = true;
                }
            }
        }
        if (ad.runtime.isInitialized()) {
            ad.publishBlockFactsIfNeeded();
            ad.publishStaticRegistryIdsIfNeeded();
            if (remoteOnly && mc.level != null) {
                ad.publishClientVanillaTagsIfNeeded(mc.level);
                ad.publishClientToolTableIfNeeded(mc.level);
                Level dynLvl = asLevel(mc.level);
                if (dynLvl != null) {
                    ad.publishDynamicRegistryIdsIfNeeded(dynLvl.registryAccess(), false);
                }
            } else if (mc.level == null && !mc.isLocalServer() && !mc.hasSingleplayerServer()
                && ad.server == null && ad.publishedDynamicHasRegion) {
                ad.clearDynamicRegistryIds();
            }
        }
        ad.syncLocalCrosshair(mc);
        if (ad.runtime.isInitialized() && remoteOnly && mc.player != null) {
            ad.syncClientPlayerInventory(asPlayer(mc.player));
            if (ad.runtime.isEntityMirrorActive()) {
                ad.streamClientEntityMirror(mc);
            } else {
                ad.clientItemDetails.onInactive(ad.runtime);
                ad.clientEntityExtras.onInactive(ad.runtime);
            }
            if (mc.level != null && ad.runtime.isWorldReadActive()) {
                Player local = asPlayer(mc.player);
                ad.clientSenses.around(liveEntityId(local.getId()), local, 0.0f);
                ad.clientSenses.publish(ad.runtime);
            } else {
                ad.clientSenses.clear();
            }
        }
        if (ad.runtime.isInitialized() && mc.level != null && mc.player != null
            && ad.runtime.isEntityMirrorActive()) {
            ad.streamOwnPlayer(mc);
        }
        ad.syncLogicalInput(mc);
        if (ad.runtime.isInitialized()) {
            if (remoteOnly && mc.level != null) {
                ad.syncClientWorldMeta(mc, asLevel(mc.level));
            } else if (ad.clientWorldMetaWasActive || ad.lastClientWorldInfoSet
                || ad.clientSignSync.hasPublished() || ad.clientSignSync.hasPending()
                || ad.clientSignSync.loadedChunkCount() > 0) {
                boolean hadPublished = ad.clientWorldMetaWasActive || ad.lastClientWorldInfoSet
                    || ad.clientSignSync.hasPublished();
                ad.resetClientWorldMetaLocal();
                if (hadPublished && ad.server == null && !mc.isLocalServer() && !mc.hasSingleplayerServer()) {
                    ad.runtime.clearWorldMetaMirror();
                    ad.clientBlockAcks.markUnpublished();
                }
            }
        }
        ad.worldIdentity.onClientTick(ad.runtime);
        if (ad.isClientChunkOwner()) {
            if (mc.level != null) {
                ad.drainClientChunkIngest(asLevel(mc.level));
            } else if (ad.chunkIngestTouched && ad.chunkIngestQueue.pendingUnloadCount() > 0) {
                ad.drainChunkUnloadsOnly();
            }
        }
        // Publish block acks after block_change_ring writes and client chunk-ingest drain so
        // mods seeing confirmed >= sent also observe reverted/updated block state on this tick.
        ad.syncClientBlockAcks(mc);
        ad.syncPerfAccelHooks();
        ad.bulkNet.onClientTickBefore(
            ad.currentClientConnection(),
            mc.level != null,
            mc.level != null ? dimensionId(asLevel(mc.level)) : 0
        );
        int out = ad.runtime.onClientTick(mc, HostAbi.MC_26_4_1);
        ad.dispatchPerfHooksOnTick();
        if (remoteOnly && ad.activeRemoteServerDir != null
            && ++ad.remoteSaveTickCounter >= REMOTE_AUTOSAVE_INTERVAL_TICKS) {
            ad.remoteSaveTickCounter = 0;
            ad.runtime.onWorldSave(ad.activeRemoteServerDir);
        }
        if (((out | ad.runtime.lastOutFlags()) & HostAbi.OUT_QUIT) != 0) {
            mc.stop();
            return;
        }
        if (ad.runtime.hasPendingLoadFailureNotices()) {
            ClientNotices.flushLoadFailures(mc, ad.runtime);
        }
        ad.applyModInput(mc);
        ad.drainMenuActions(mc);
        if (Mc264ScreenText.drain(mc, ad.runtime, ad.marrowScreenOpen) > 0) {
            ad.syncScreenOpenFlag(mc);
            Mc264ScreenText.syncMirror(mc, ad.runtime, ad.marrowScreenOpen);
        }
        ad.audio.drainAfterTick(mc);
        ad.bulkNet.onClientTickAfter(ad.currentClientConnection());
        if (ad.runtime.isInitialized()
            && ad.server == null
            && mc.level != null
            && !mc.isLocalServer()
            && !mc.hasSingleplayerServer()) {
            ad.syncClientWorldProbes(asLevel(mc.level));
        }
        if (mc.player != null && frame != null && frame.address() != 0L
            && ((out | ad.runtime.lastOutFlags()) & HostAbi.OUT_MOVEMENT_OVERRIDE) != 0) {
            int moveFlags = frame.getInt(HostAbi.HF_OUT_MOVE_FLAGS);
            float flySpeed = frame.getFloat(HostAbi.HF_OUT_MOVE_FLY_SPEED);
            float walkMult = frame.getFloat(HostAbi.HF_OUT_MOVE_WALK_MULT);
            float stepH = frame.getFloat(HostAbi.HF_OUT_MOVE_STEP_H);
            if (moveFlags != 0 || flySpeed > 0.0f || walkMult > 0.0f || stepH > 0.0f) {
                float vx = frame.getFloat(HostAbi.HF_OUT_MOVE_THRUST);
                float vy = frame.getFloat(HostAbi.HF_OUT_MOVE_THRUST + 4L);
                float vz = frame.getFloat(HostAbi.HF_OUT_MOVE_THRUST + 8L);
                applyPlayerLocomotion(asPlayer(mc.player), moveFlags, flySpeed, walkMult, stepH, vx, vy, vz);
                frame.putInt(HostAbi.HF_OUT_MOVE_FLAGS, 0);
                frame.putFloat(HostAbi.HF_OUT_MOVE_FLY_SPEED, 0.0f);
                frame.putFloat(HostAbi.HF_OUT_MOVE_WALK_MULT, 0.0f);
                frame.putFloat(HostAbi.HF_OUT_MOVE_STEP_H, 0.0f);
            }
        }
        if (ad.runtime.isAgentEnabled()) {
            Mc264AgentDriver.flush(mc, ad.runtime);
            if (ad.runtime.isInitialized()) {
                Mc264AgentDriver.publishClientState(mc, ad.runtime, ad.marrowScreenOpen);
            }
        }
    }

    /**
     * Client-only helper that prints queued mod/pack load failures once into local chat after
     * the player enters a world. Kept in a nested class with exact-type signatures and no
     * client-class widening so dedicated-server class verification never loads client GUI classes.
     */
    private static final class ClientNotices {
        private ClientNotices() {}

        static void flushLoadFailures(Minecraft mc, HostCoreRuntime runtime) {
            if (mc == null || mc.level == null || mc.player == null || mc.gui == null
                || mc.gui.hud == null || mc.gui.overlay() != null || !mc.isGameLoadFinished()) {
                return;
            }
            net.minecraft.client.gui.components.ChatComponent chat = mc.gui.hud.getChat();
            if (chat == null) {
                return;
            }
            List<String> notices = runtime.drainPendingLoadFailureNotices();
            for (int i = 0; i < notices.size(); i++) {
                Component line = Component.literal("[Marrow] ")
                    .withStyle(net.minecraft.ChatFormatting.RED)
                    .append(Component.literal(notices.get(i)).withStyle(net.minecraft.ChatFormatting.YELLOW));
                chat.addClientSystemMessage(line);
            }
        }
    }

    /**
     * Tail hook on {@code AbstractContainerMenu.addDataSlot(DataSlot)} recording client-thread
     * {@link DataSlot} references with zero reflection so {@code Ui.menu_data} can read live values.
     */
    public static void onMenuAddDataSlot(AbstractContainerMenu menu, DataSlot slot) {
        Mc264Adapter ad = active;
        if (ad == null || menu == null || slot == null) {
            return;
        }
        Minecraft mc = ad.client;
        if (mc == null || !mc.isSameThread()) {
            return;
        }
        ArrayList<DataSlot> list = ad.menuDataSlots.computeIfAbsent(menu, k -> new ArrayList<>(4));
        if (list.size() < MENU_MAX_DATA_SLOTS) {
            list.add(slot);
        }
    }

    private static AbstractContainerMenu openClientMenu(Minecraft mc) {
        if (mc == null || mc.player == null || mc.gui == null) {
            return null;
        }
        if (mc.gui.screen() instanceof AbstractContainerScreen<?> screen) {
            return screen.getMenu();
        }
        return null;
    }

    private long menuTypeHash(AbstractContainerMenu menu) {
        MenuType<?> type;
        try {
            type = menu.getType();
        } catch (UnsupportedOperationException ignored) {
            // Vanilla InventoryMenu and other unregistered menus leave menuType null.
            return 0L;
        }
        if (type == null) {
            return 0L;
        }
        Long cached = menuTypeHashes.get(type);
        if (cached != null) {
            return cached.longValue();
        }
        Identifier key = BuiltInRegistries.MENU.getKey(type);
        long h = key != null ? Xxh64.hash(key.toString()) : 0L;
        menuTypeHashes.put(type, Long.valueOf(h));
        return h;
    }

    private long itemHash(Item item) {
        if (item == null) {
            return 0L;
        }
        Long cached = itemHashes.get(item);
        if (cached != null) {
            return cached.longValue();
        }
        Identifier key = BuiltInRegistries.ITEM.getKey(item);
        long h = key != null ? Xxh64.hash(key.toString()) : 0L;
        itemHashes.put(item, Long.valueOf(h));
        return h;
    }

    private void putStackHandle(byte[] buf, int off, ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            putLe64(buf, off, 0L);
            putLe64(buf, off + 8, 0L);
            putLe64(buf, off + 16, 0L);
            return;
        }
        long h = itemHash(stack.getItem());
        int count = stack.getCount();
        if (h == 0L || count <= 0) {
            putLe64(buf, off, 0L);
            putLe64(buf, off + 8, 0L);
            putLe64(buf, off + 16, 0L);
            return;
        }
        long aux = stack.isDamageableItem() ? Integer.toUnsignedLong(stack.getDamageValue()) : 0L;
        putLe64(buf, off, h);
        putLe64(buf, off + 8, count);
        putLe64(buf, off + 16, aux);
    }

    /**
     * Returns the live {@link HolderLookup.Provider} (server first, then client level when not on a
     * dedicated server), or {@code null} when neither is loaded yet so callers fall back to
     * built-in registries without crashing.
     */
    private HolderLookup.Provider resolveLiveRegistryAccess() {
        MinecraftServer srv = this.server;
        if (srv != null) {
            return srv.registryAccess();
        }
        if (!runtime.isDedicatedServer()) {
            return resolveClientRegistryAccess();
        }
        return null;
    }

    private HolderLookup.Provider resolveRegistryAccess() {
        HolderLookup.Provider live = resolveLiveRegistryAccess();
        return live != null ? live : RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
    }

    private HolderLookup.Provider resolveClientRegistryAccess() {
        Minecraft mc = this.client;
        if (mc == null) {
            return null;
        }
        Level lvl = asLevel(mc.level);
        return lvl != null ? lvl.registryAccess() : null;
    }

    private void clearPatchMetaCache() {
        synchronized (patchMetaCacheLock) {
            patchMetaCache.clear();
            failedPatchCache.clear();
            patchMetaCacheEpoch = -1L;
            patchMetaCacheRegistries = null;
            warnedInternCapacity = false;
        }
    }

    /**
     * Interns {@code stack}'s {@link DataComponentPatch} into {@link HostCoreRuntime#componentBridge()},
     * returning {@link ComponentInternBridge#META_ID_EMPTY} for empty/unpatched stacks and
     * {@link ComponentInternBridge#META_ID_INVALID} when encoding or interning fails closed.
     */
    int internItemStackMeta(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return ComponentInternBridge.META_ID_EMPTY;
        }
        DataComponentPatch patch = stack.getComponentsPatch();
        if (patch.isEmpty()) {
            return ComponentInternBridge.META_ID_EMPTY;
        }
        // Validate item + component invariants before consulting patch-only caches:
        // e.g. damage=100 is valid on a diamond pickaxe but broken on a wooden pickaxe.
        String invalid = Mc264StackSerializer.validateForEncode(stack);
        if (invalid != null) {
            runtime.diagnostics().warn(
                "MCP1_INVALID_STACK",
                "Refusing to intern invalid ItemStack "
                    + BuiltInRegistries.ITEM.getKey(stack.getItem()) + ": " + invalid
            );
            return ComponentInternBridge.META_ID_INVALID;
        }
        ComponentInternBridge bridge = runtime.componentBridge();
        if (bridge == null) {
            return ComponentInternBridge.META_ID_INVALID;
        }
        long epoch = runtime.componentBridgeEpoch();
        HolderLookup.Provider regs = resolveLiveRegistryAccess();
        synchronized (patchMetaCacheLock) {
            if (epoch != patchMetaCacheEpoch || regs != patchMetaCacheRegistries) {
                patchMetaCache.clear();
                failedPatchCache.clear();
                patchMetaCacheEpoch = epoch;
                patchMetaCacheRegistries = regs;
                warnedInternCapacity = false;
            } else {
                Integer cached = patchMetaCache.get(patch);
                if (cached != null) {
                    int id = cached.intValue();
                    int resolved = bridge.resolveCanonicalId(id);
                    if (resolved != ComponentInternBridge.META_ID_INVALID) {
                        if (resolved != id) {
                            patchMetaCache.put(patch, Integer.valueOf(resolved));
                        }
                        return resolved;
                    }
                    patchMetaCache.remove(patch);
                }
                if (failedPatchCache.containsKey(patch)) {
                    return ComponentInternBridge.META_ID_INVALID;
                }
            }
        }
        byte[] raw;
        try {
            raw = stackSerializer.encodePatch(patch);
        } catch (IllegalArgumentException ex) {
            if (recordFailedPatch(patch, epoch, regs)) {
                runtime.diagnostics().warn(
                    "MCP1_ENCODE_FAIL",
                    "Failed encoding ItemStack components for "
                        + BuiltInRegistries.ITEM.getKey(stack.getItem()) + ": " + ex.getMessage()
                );
            }
            return ComponentInternBridge.META_ID_INVALID;
        }
        if (raw.length == 0 || ComponentInternBridge.isEmptyCanonicalPatch(raw, 0, raw.length)) {
            return ComponentInternBridge.META_ID_EMPTY;
        }
        if (bridge.hasDeltaSink() && raw.length > ComponentInternBridge.DELTA_MAX_PAYLOAD_BYTES) {
            if (recordFailedPatch(patch, epoch, regs)) {
                runtime.diagnostics().warn(
                    "MCP1_DELTA_TOO_LARGE",
                    "ItemStack MCP1 patch for " + BuiltInRegistries.ITEM.getKey(stack.getItem())
                        + " exceeds DELTA_MAX_PAYLOAD_BYTES (" + raw.length + " > "
                        + ComponentInternBridge.DELTA_MAX_PAYLOAD_BYTES + ")"
                );
            }
            return ComponentInternBridge.META_ID_INVALID;
        }
        int metaId = bridge.internCanonical(raw, 0, raw.length);
        if (metaId == ComponentInternBridge.META_ID_INVALID) {
            // Keep transient capacity / delta-ring-full failures retryable (do not cache).
            boolean shouldWarn;
            synchronized (patchMetaCacheLock) {
                shouldWarn = !warnedInternCapacity;
                warnedInternCapacity = true;
            }
            if (shouldWarn) {
                runtime.diagnostics().warn(
                    "MCP1_INTERN_REJECTED",
                    "ComponentInternBridge rejected patch for "
                        + BuiltInRegistries.ITEM.getKey(stack.getItem())
                        + " (capacity or delta ring full)"
                );
            }
            return ComponentInternBridge.META_ID_INVALID;
        }
        if (metaId != ComponentInternBridge.META_ID_EMPTY && runtime.componentBridgeEpoch() == epoch) {
            synchronized (patchMetaCacheLock) {
                if (epoch == patchMetaCacheEpoch && regs == patchMetaCacheRegistries) {
                    patchMetaCache.put(patch, Integer.valueOf(metaId));
                }
            }
        }
        return metaId;
    }

    private boolean recordFailedPatch(DataComponentPatch patch, long epoch, HolderLookup.Provider regs) {
        synchronized (patchMetaCacheLock) {
            if (epoch == patchMetaCacheEpoch && regs == patchMetaCacheRegistries) {
                return failedPatchCache.put(patch, Boolean.TRUE) == null;
            }
            return true;
        }
    }

    boolean isPatchCachedAsFailed(DataComponentPatch patch) {
        synchronized (patchMetaCacheLock) {
            return failedPatchCache.containsKey(patch);
        }
    }

    private static final class BoundedLruMap<K, V> extends LinkedHashMap<K, V> {
        private static final long serialVersionUID = 1L;
        private final int maxEntries;

        BoundedLruMap(int maxEntries) {
            super(Math.min(64, maxEntries), 0.75f, true);
            this.maxEntries = maxEntries;
        }

        @Override
        protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
            return size() > maxEntries;
        }
    }

    void putMirrorStack(byte[] buf, int off, ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            PlayerInvSync.encodeStackLe(buf, off, 0L, 0, 0, 0);
            return;
        }
        long h = itemHash(stack.getItem());
        int count = stack.getCount();
        int metaId = internItemStackMeta(stack);
        PlayerInvSync.encodeStackLe(buf, off, h, count, stack.getMaxStackSize(), metaId);
    }

    private void encodePlayerInventory(Player player, byte[] dst, int off) {
        Inventory inv = player != null ? player.getInventory() : null;
        int size = inv != null ? Math.min(PlayerInvSync.PLAYER_INV_SLOTS, inv.getContainerSize()) : 0;
        for (int s = 0; s < PlayerInvSync.PLAYER_INV_SLOTS; s++) {
            ItemStack st = s < size ? inv.getItem(s) : ItemStack.EMPTY;
            putMirrorStack(dst, off + s * PlayerInvSync.PLAYER_SLOT_BYTES, st);
        }
        AbstractContainerMenu menu = player != null ? player.containerMenu : null;
        ItemStack carried = menu != null ? menu.getCarried() : ItemStack.EMPTY;
        putMirrorStack(dst, off + PlayerInvSync.PLAYER_CARRIED_SLOT * PlayerInvSync.PLAYER_SLOT_BYTES, carried);
    }

    private void putMenuOffer(byte[] buf, int off, MerchantOffer offer) {
        if (offer == null) {
            java.util.Arrays.fill(buf, off, off + MENU_OFFER_BYTES, (byte) 0);
            return;
        }
        ItemStack baseCostA = offer.getBaseCostA();
        putStackHandle(buf, off, offer.getCostA());
        putStackHandle(buf, off + 24, offer.getCostB());
        putStackHandle(buf, off + 48, offer.getResult());
        putLe32(buf, off + 72, (baseCostA != null && !baseCostA.isEmpty()) ? Math.max(0, baseCostA.getCount()) : 0);
        putLe32(buf, off + 76, Math.max(0, offer.getUses()));
        putLe32(buf, off + 80, Math.max(0, offer.getMaxUses()));
        putLe32(buf, off + 84, Math.max(0, offer.getXp()));
        putLe32(buf, off + 88, offer.getSpecialPriceDiff());
        putLe32(buf, off + 92, offer.getDemand());
        putLe32(buf, off + 96, Float.floatToRawIntBits(offer.getPriceMultiplier()));
        putLe32(buf, off + 100, offer.isOutOfStock() ? 1 : 0);
    }

    private void pruneMenuDataSlots(AbstractContainerMenu activeMenu, AbstractContainerMenu invMenu) {
        if (menuDataSlots.isEmpty()) {
            return;
        }
        menuDataSlots.keySet().removeIf(k -> k != activeMenu && k != invMenu);
    }

    private static String plainHudText(Component component) {
        if (component == null) {
            return "";
        }
        String plain = net.minecraft.util.StringDecomposer.getPlainText(component);
        return plain != null ? plain : "";
    }

    /** Head hook on {@code ChatListener.showMessageToPlayer}; captures the sender UUID for the upcoming display call. */
    public static void onChatPlayerBegin(net.minecraft.network.chat.PlayerChatMessage message) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        ad.pendingChatSender = (message != null && ad.runtime.isHudMirrorActive()) ? message.sender() : null;
    }

    /** Tail hook on {@code ChatListener.showMessageToPlayer}; clears any unconsumed sender UUID. */
    public static void onChatPlayerEnd() {
        Mc264Adapter ad = active;
        if (ad != null) {
            ad.pendingChatSender = null;
        }
    }

    /** Head hook on {@code ChatComponent.logChatMessage}; fires only after chat settings, blocking, and visibility filters pass. */
    public static void onChatMessageDisplayed(net.minecraft.client.multiplayer.chat.GuiMessage message) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        java.util.UUID sender = ad.pendingChatSender;
        if (message == null || !ad.runtime.isHudMirrorActive()) {
            return;
        }
        boolean isPlayer = message.source() == net.minecraft.client.multiplayer.chat.GuiMessageSource.PLAYER;
        if (isPlayer) {
            ad.pendingChatSender = null;
        }
        int kind = isPlayer
            ? com.marrow.hostcore.HudBridgeCodec.MSG_KIND_CHAT
            : com.marrow.hostcore.HudBridgeCodec.MSG_KIND_SYSTEM;
        long sh = (isPlayer && sender != null) ? sender.getMostSignificantBits() : 0L;
        long sl = (isPlayer && sender != null) ? sender.getLeastSignificantBits() : 0L;
        ad.runtime.recordClientMessage(kind, sh, sl, plainHudText(message.content()));
    }

    /** Tail hook on {@code Hud.setOverlayMessage(Component, boolean)}. */
    public static void onHudOverlayMessage(Component message) {
        Mc264Adapter ad = active;
        if (ad == null || message == null || !ad.runtime.isHudMirrorActive()) {
            return;
        }
        ad.runtime.recordClientMessage(
            com.marrow.hostcore.HudBridgeCodec.MSG_KIND_ACTIONBAR, 0L, 0L, plainHudText(message)
        );
    }

    /** Tail hook on {@code Hud.setTitle(Component)}. */
    public static void onHudTitle(Component title) {
        Mc264Adapter ad = active;
        if (ad == null || title == null || !ad.runtime.isHudMirrorActive()) {
            return;
        }
        ad.runtime.recordClientMessage(
            com.marrow.hostcore.HudBridgeCodec.MSG_KIND_TITLE, 0L, 0L, plainHudText(title)
        );
    }

    /** Tail hook on {@code Hud.setSubtitle(Component)}. */
    public static void onHudSubtitle(Component subtitle) {
        Mc264Adapter ad = active;
        if (ad == null || subtitle == null || !ad.runtime.isHudMirrorActive()) {
            return;
        }
        ad.runtime.recordClientMessage(
            com.marrow.hostcore.HudBridgeCodec.MSG_KIND_SUBTITLE, 0L, 0L, plainHudText(subtitle)
        );
    }

    /** Tail hook on {@code Hud.onDisconnected()}; runs after delayed chat flush and clears mirrored HUD state. */
    public static void onHudDisconnected() {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        ad.resetHudMirrorLocal();
        Mc264ScreenText.reset();
        ad.runtime.clearHudMirror();
        ad.runtime.clearMenuActionRing();
        ad.lastMenuInstance = null;
        if (ad.clientRecipes != null) {
            ad.clientRecipes.clear(ad.runtime);
        }
        if (ad.server == null) {
            ad.clearDynamicRegistryIds();
        }
    }

    /** Tail hook on {@code ClientRecipeBook.rebuildCollections()}; marks the recipe snapshot dirty. */
    public static void onClientRecipeBookChanged() {
        Mc264Adapter ad = active;
        if (ad != null && ad.clientRecipes != null) {
            ad.clientRecipes.markDirty();
        }
    }

    /** Tail hook on {@code ClientPacketListener.handleUpdateTags}; re-resolves tag-backed recipe ingredients. */
    public static void onClientTagsUpdated() {
        Mc264Adapter ad = active;
        if (ad != null) {
            if (ad.clientRecipes != null) {
                ad.clientRecipes.markDirty();
            }
            if (ad.server == null) {
                ad.dynamicRegistryIdsDirty = true;
            }
        }
    }

    /** Tail hook on {@code BossHealthOverlay.update(ClientboundBossEventPacket)}. */
    public static void onBossOverlayUpdate(net.minecraft.network.protocol.game.ClientboundBossEventPacket packet) {
        Mc264Adapter ad = active;
        if (ad == null || packet == null) {
            return;
        }
        if (!ad.runtime.isHudMirrorActive()) {
            if (!ad.trackedBossBars.isEmpty()) {
                ad.trackedBossBars.clear();
                ad.bossBarsDirty = false;
            }
            return;
        }
        packet.dispatch(ad.bossEventHandler);
    }

    /** Tail hook on {@code BossHealthOverlay.reset()}. */
    public static void onBossOverlayReset() {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        if (!ad.trackedBossBars.isEmpty()) {
            ad.trackedBossBars.clear();
            ad.bossBarsDirty = true;
        }
    }

    private void resetHudMirrorLocal() {
        pendingChatSender = null;
        trackedBossBars.clear();
        bossBarsDirty = false;
        lastBossBarsNonEmpty = false;
        lastBossSnapLen = 0;
        lastBossSnapHash = 0L;
        lastSidebarNonEmpty = false;
        lastSidebarSnapLen = 0;
        lastSidebarSnapHash = 0L;
        lastServerAddrNonEmpty = false;
        lastServerAddrSnapLen = 0;
        lastServerAddrSnapHash = 0L;
        if (!runtime.isDedicatedServer()) {
            Mc264ScreenText.resetPublished();
        }
    }

    private byte[] ensureHudSnapBuf() {
        if (hudSnapBuf == null) {
            hudSnapBuf = new byte[com.marrow.hostcore.HudBridgeCodec.MHD1_MAX_RECORD_BYTES];
        }
        return hudSnapBuf;
    }

    private void syncBossBarsMirror() {
        if (!bossBarsDirty || !runtime.isHudMirrorActive()) {
            return;
        }
        byte[] buf = ensureHudSnapBuf();
        if (trackedBossBars.isEmpty()) {
            if (!lastBossBarsNonEmpty) {
                bossBarsDirty = false;
                return;
            }
            int len = com.marrow.hostcore.HudBridgeCodec.encodeBossBars(buf, 0, List.of());
            if (len > 0 && runtime.publishHudMirrorRecord(buf, 0, len)) {
                lastBossBarsNonEmpty = false;
                lastBossSnapLen = 0;
                lastBossSnapHash = 0L;
                bossBarsDirty = false;
            }
            return;
        }
        int cap = Math.min(trackedBossBars.size(), com.marrow.hostcore.HudBridgeCodec.BOSS_BAR_MAX_COUNT);
        ArrayList<com.marrow.hostcore.HudBridgeCodec.BossBarEntry> list = new ArrayList<>(cap);
        for (TrackedBossBar bar : trackedBossBars.values()) {
            list.add(new com.marrow.hostcore.HudBridgeCodec.BossBarEntry(bar.name, bar.progress, bar.color));
            if (list.size() >= cap) {
                break;
            }
        }
        int len = com.marrow.hostcore.HudBridgeCodec.encodeBossBars(buf, 0, list);
        if (len <= 0) {
            return;
        }
        long hash = Xxh64.hash(buf, 0, len, 0L);
        if (lastBossBarsNonEmpty && len == lastBossSnapLen && hash == lastBossSnapHash) {
            bossBarsDirty = false;
            return;
        }
        if (runtime.publishHudMirrorRecord(buf, 0, len)) {
            lastBossBarsNonEmpty = true;
            lastBossSnapLen = len;
            lastBossSnapHash = hash;
            bossBarsDirty = false;
        }
    }

    private void syncSidebarMirror(Minecraft mc) {
        net.minecraft.world.scores.Objective obj = null;
        net.minecraft.world.scores.Scoreboard sb = null;
        if (mc != null && mc.level != null && mc.player != null) {
            sb = mc.level.getScoreboard();
            if (sb != null) {
                net.minecraft.world.scores.PlayerTeam pt = sb.getPlayersTeam(mc.player.getScoreboardName());
                if (pt != null) {
                    java.util.Optional<net.minecraft.world.scores.TeamColor> tc = pt.getColor();
                    if (tc.isPresent()) {
                        obj = sb.getDisplayObjective(tc.get().displaySlot());
                    }
                }
                if (obj == null) {
                    obj = sb.getDisplayObjective(net.minecraft.world.scores.DisplaySlot.SIDEBAR);
                }
            }
        }
        if (obj == null || sb == null) {
            if (lastSidebarNonEmpty) {
                byte[] buf = ensureHudSnapBuf();
                int len = com.marrow.hostcore.HudBridgeCodec.encodeSidebar(buf, 0, List.of());
                if (len > 0 && runtime.publishHudMirrorRecord(buf, 0, len)) {
                    lastSidebarNonEmpty = false;
                    lastSidebarSnapLen = 0;
                    lastSidebarSnapHash = 0L;
                }
            }
            return;
        }
        java.util.Collection<net.minecraft.world.scores.PlayerScoreEntry> raw = sb.listPlayerScores(obj);
        ArrayList<net.minecraft.world.scores.PlayerScoreEntry> visible = new ArrayList<>(raw.size());
        for (net.minecraft.world.scores.PlayerScoreEntry entry : raw) {
            if (entry != null && !entry.isHidden()) {
                visible.add(entry);
            }
        }
        visible.sort(SIDEBAR_SCORE_ORDER);
        int entryCount = Math.min(visible.size(), com.marrow.hostcore.HudBridgeCodec.SIDEBAR_MAX_LINES - 1);
        ArrayList<com.marrow.hostcore.HudBridgeCodec.SidebarEntry> lines = new ArrayList<>(1 + entryCount);
        lines.add(new com.marrow.hostcore.HudBridgeCodec.SidebarEntry(plainHudText(obj.getDisplayName()), 0));
        for (int i = 0; i < entryCount; i++) {
            net.minecraft.world.scores.PlayerScoreEntry entry = visible.get(i);
            net.minecraft.world.scores.PlayerTeam team = sb.getPlayersTeam(entry.owner());
            Component formatted = net.minecraft.world.scores.PlayerTeam.formatNameForTeam(team, entry.ownerName());
            lines.add(new com.marrow.hostcore.HudBridgeCodec.SidebarEntry(plainHudText(formatted), entry.value()));
        }
        byte[] buf = ensureHudSnapBuf();
        int len = com.marrow.hostcore.HudBridgeCodec.encodeSidebar(buf, 0, lines);
        if (len <= 0) {
            return;
        }
        long hash = Xxh64.hash(buf, 0, len, 0L);
        if (!lastSidebarNonEmpty || len != lastSidebarSnapLen || hash != lastSidebarSnapHash) {
            if (runtime.publishHudMirrorRecord(buf, 0, len)) {
                lastSidebarNonEmpty = true;
                lastSidebarSnapLen = len;
                lastSidebarSnapHash = hash;
            }
        }
    }

    private void syncServerAddressMirror(Minecraft mc) {
        String raw = null;
        if (mc != null && !mc.isLocalServer() && !mc.hasSingleplayerServer() && this.server == null) {
            ServerData sd = mc.getCurrentServer();
            if (sd != null) {
                raw = sd.ip;
            }
        }
        byte[] buf = ensureHudSnapBuf();
        int len = com.marrow.hostcore.HudBridgeCodec.encodeServerAddress(buf, 0, raw);
        if (len <= 0) {
            return;
        }
        boolean nonEmpty = len > com.marrow.hostcore.HudBridgeCodec.MHD1_LIST_HEADER_BYTES;
        if (!nonEmpty) {
            if (lastServerAddrNonEmpty && runtime.publishHudMirrorRecord(buf, 0, len)) {
                lastServerAddrNonEmpty = false;
                lastServerAddrSnapLen = 0;
                lastServerAddrSnapHash = 0L;
            }
            return;
        }
        long hash = Xxh64.hash(buf, 0, len, 0L);
        if (!lastServerAddrNonEmpty || len != lastServerAddrSnapLen || hash != lastServerAddrSnapHash) {
            if (runtime.publishHudMirrorRecord(buf, 0, len)) {
                lastServerAddrNonEmpty = true;
                lastServerAddrSnapLen = len;
                lastServerAddrSnapHash = hash;
            }
        }
    }

    private void syncHudMirror(Minecraft mc) {
        pendingChatSender = null;
        if (!runtime.isHudMirrorActive()) {
            if (lastBossBarsNonEmpty || lastSidebarNonEmpty || lastServerAddrNonEmpty || !trackedBossBars.isEmpty()) {
                resetHudMirrorLocal();
                runtime.clearHudMirror();
            }
            Mc264ScreenText.syncMirror(mc, runtime, marrowScreenOpen);
            return;
        }
        syncBossBarsMirror();
        syncSidebarMirror(mc);
        syncServerAddressMirror(mc);
        Mc264ScreenText.syncMirror(mc, runtime, marrowScreenOpen);
    }

    private void syncMenuMirror(Minecraft mc) {
        AbstractContainerMenu menu = openClientMenu(mc);
        AbstractContainerMenu invMenu = (mc != null && mc.player != null) ? mc.player.inventoryMenu : null;
        pruneMenuDataSlots(menu, invMenu);
        if (menu == null) {
            lastMenuInstance = null;
            if (lastMenuOpen) {
                java.util.Arrays.fill(menuSnapBuf, 0, MMN1_HEADER_BYTES, (byte) 0);
                putLe32(menuSnapBuf, 0, MMN1_MAGIC);
                if (runtime.publishMenuMirrorSnapshot(menuSnapBuf, 0, MMN1_HEADER_BYTES)) {
                    lastMenuOpen = false;
                    lastMenuSnapLen = 0;
                    lastMenuSnapHash = 0L;
                }
                runtime.clearMenuActionRing();
            }
            menuItemDetails.onClosedOrInactive(runtime);
            return;
        }
        if (lastMenuInstance != null && lastMenuInstance != menu) {
            runtime.clearMenuActionRing();
        }
        lastMenuInstance = menu;
        // Ensure the return action ring is allocated and published whenever a menu is open.
        runtime.menuActionRing();
        Inventory playerInv = mc.player.getInventory();
        int rawSlots = menu.slots.size();
        int slotCount = Math.min(rawSlots, MENU_MAX_SLOTS);
        int playerSlotCount = 0;
        for (int i = slotCount - 1; i >= 0; i--) {
            Slot s = menu.slots.get(i);
            if (s != null && s.container == playerInv) {
                playerSlotCount++;
            } else {
                break;
            }
        }
        ArrayList<DataSlot> dataList = menuDataSlots.get(menu);
        int dataCount = dataList != null ? Math.min(dataList.size(), MENU_MAX_DATA_SLOTS) : 0;
        MerchantOffers offers = (menu instanceof MerchantMenu merchantMenu) ? merchantMenu.getOffers() : null;
        int offerCount = offers != null ? Math.min(offers.size(), MENU_MAX_OFFERS) : 0;
        int dataBase = MMN1_OPEN_PREFIX_BYTES + slotCount * 24;
        int offerBase = dataBase + dataCount * 4;
        int total = offerBase + offerCount * MENU_OFFER_BYTES;
        byte[] buf = menuSnapBuf;
        putLe32(buf, 0, MMN1_MAGIC);
        putLe32(buf, 4, MMN1_FLAG_OPEN);
        putLe64(buf, 8, menuTypeHash(menu));
        putLe32(buf, 16, menu.containerId);
        putLe32(buf, 20, menu.getStateId());
        putLe32(buf, 24, slotCount);
        putLe32(buf, 28, playerSlotCount);
        putLe32(buf, 32, dataCount);
        putLe32(buf, 36, offerCount);
        putStackHandle(buf, 40, menu.getCarried());
        for (int i = 0; i < slotCount; i++) {
            Slot s = menu.slots.get(i);
            putStackHandle(buf, MMN1_OPEN_PREFIX_BYTES + i * 24, s != null ? s.getItem() : null);
        }
        for (int i = 0; i < dataCount; i++) {
            putLe32(buf, dataBase + i * 4, dataList.get(i).get());
        }
        for (int i = 0; i < offerCount; i++) {
            putMenuOffer(buf, offerBase + i * MENU_OFFER_BYTES, offers.get(i));
        }
        long snapHash = Xxh64.hash(buf, 0, total, 0L);
        boolean menuSnapSynced = true;
        if (!lastMenuOpen || total != lastMenuSnapLen || snapHash != lastMenuSnapHash) {
            if (runtime.publishMenuMirrorSnapshot(buf, 0, total)) {
                lastMenuOpen = true;
                lastMenuSnapLen = total;
                lastMenuSnapHash = snapHash;
            } else {
                menuSnapSynced = false;
            }
        }
        if (runtime.isHudMirrorActive()) {
            if (lastMenuOpen && menuSnapSynced) {
                menuItemDetails.syncMenu(menu, slotCount, runtime);
            }
        } else {
            menuItemDetails.onClosedOrInactive(runtime);
        }
    }

    private void drainMenuActions(Minecraft mc) {
        if (mc == null || !mc.isSameThread()) {
            return;
        }
        byte[] buf = menuActionBuf;
        int executed = 0;
        for (int step = 0; step < MENU_MAX_ACTIONS_PER_TICK; step++) {
            int n = runtime.pollMenuAction(buf);
            if (n < 0) {
                break;
            }
            if (n < MMA1_RECORD_BYTES || n > MMA1_MAX_RECORD_BYTES || le32(buf, 0) != MMA1_MAGIC) {
                runtime.diagnostics().warn("MENU_ACTION_BAD", "Dropped malformed MMA1 record len=" + n);
                continue;
            }
            int op = le32(buf, 4);
            if (op != MMA1_OP_RENAME && n != MMA1_RECORD_BYTES) {
                runtime.diagnostics().warn("MENU_ACTION_BAD", "Dropped malformed MMA1 record op=" + op + " len=" + n);
                continue;
            }
            AbstractContainerMenu menu = openClientMenu(mc);
            MultiPlayerGameMode gm = mc.gameMode;
            Player player = asPlayer(mc.player);
            if (menu == null || gm == null || player == null) {
                runtime.clearMenuActionRing();
                break;
            }
            int containerId = le32(buf, 8);
            if (containerId != menu.containerId) {
                continue;
            }
            int arg0 = le32(buf, 12);
            int arg1 = le32(buf, 16);
            int arg2 = le32(buf, 20);
            switch (op) {
                case MMA1_OP_CLICK -> {
                    if (arg2 < 0 || arg2 >= ContainerInputs.VALUES.length) {
                        runtime.diagnostics().warn("MENU_ACTION_BAD", "Dropped menu_click with invalid kind=" + arg2);
                        continue;
                    }
                    if (arg0 != AbstractContainerMenu.SLOT_CLICKED_OUTSIDE
                        && (arg0 < 0 || arg0 >= menu.slots.size())) {
                        runtime.diagnostics().warn("MENU_ACTION_BAD", "Dropped menu_click with out-of-range slot=" + arg0);
                        continue;
                    }
                    gm.handleContainerInput(containerId, arg0, arg1, ContainerInputs.VALUES[arg2], player);
                    executed++;
                }
                case MMA1_OP_BUTTON -> {
                    gm.handleInventoryButtonClick(containerId, arg0);
                    executed++;
                }
                case MMA1_OP_PLACE_RECIPE -> {
                    gm.handlePlaceRecipe(containerId, new RecipeDisplayId(arg2), arg1 != 0);
                    executed++;
                }
                case MMA1_OP_SELECT_TRADE -> {
                    if (!(menu instanceof MerchantMenu merchantMenu)) {
                        runtime.diagnostics().warn("MENU_ACTION_BAD", "Dropped menu_select_trade on non-merchant menu");
                        continue;
                    }
                    MerchantOffers offers = merchantMenu.getOffers();
                    int offerCount = offers != null ? offers.size() : 0;
                    if (arg2 < 0 || arg2 >= offerCount) {
                        runtime.diagnostics().warn(
                            "MENU_ACTION_BAD",
                            "Dropped menu_select_trade with out-of-range offer=" + Integer.toUnsignedString(arg2));
                        continue;
                    }
                    ClientPacketListener conn = mc.getConnection();
                    if (conn == null) {
                        runtime.diagnostics().warn("MENU_ACTION_BAD", "Dropped menu_select_trade with no active connection");
                        continue;
                    }
                    merchantMenu.setSelectionHint(arg2);
                    merchantMenu.tryMoveItems(arg2);
                    conn.send(new ServerboundSelectTradePacket(arg2));
                    executed++;
                }
                case MMA1_OP_RENAME -> {
                    if (arg0 < 0 || arg1 != 0 || arg2 != 0 || n != MMA1_RECORD_BYTES + arg0) {
                        runtime.diagnostics().warn("MENU_ACTION_BAD", "Dropped malformed menu_rename record len=" + n);
                        continue;
                    }
                    String name = com.marrow.hostcore.HudBridgeCodec.decodeAnvilRename(buf, MMA1_RECORD_BYTES, arg0);
                    if (name == null) {
                        runtime.diagnostics().warn("MENU_ACTION_BAD", "Dropped menu_rename with invalid UTF-8 or text");
                        continue;
                    }
                    if (Mc264ScreenText.applyAnvilRename(mc, menu, name, runtime.diagnostics())) {
                        executed++;
                    }
                }
                default -> runtime.diagnostics().warn("MENU_ACTION_BAD", "Dropped unknown MMA1 op=" + op);
            }
        }
        if (executed > 0) {
            syncMenuMirror(mc);
        }
    }

    /**
     * Tail hook on {@code Minecraft.disconnect(Screen, boolean, boolean)}. Runs after any
     * integrated server has finished shutting down so singleplayer saves finish first, then
     * flushes and clears any active remote-server or leftover {@code world_dir}.
     */
    public static void onClientDisconnect(Minecraft mc) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        OffHeapRegion frame = ad.runtime.hostFrame();
        if (frame != null && frame.address() != 0L) {
            frame.putLong(HostAbi.HF_LOCAL_PLAYER_ENTITY, 0L);
            frame.putLong(HostAbi.HF_WORLD_TIME_TICKS, 0L);
        }
        ad.marrowScreenOpen = false;
        ad.pendingScreenPresses.set(0);
        if (ad.textInputOwned && mc != null) {
            mc.textInputManager().onTextInputFocusChange(ad, false);
        }
        ad.textInputOwned = false;
        ad.textInputScreen = null;
        ad.syncScreenOpenFlag(mc);
        ad.localCrosshair = CrosshairSnapshot.NONE;
        ad.clientSenses.clear();
        ad.resetHudMirrorLocal();
        Mc264ScreenText.reset();
        ad.runtime.clearHudMirror();
        ad.runtime.clearMenuActionRing();
        ad.lastMenuInstance = null;
        ad.resetClientWorldMetaLocal();
        ad.worldIdentity.onClientDisconnect(ad.runtime, ad.server != null);
        if (ad.server == null) {
            ad.clientBlockAcks.resetAll();
            ad.runtime.clearWorldMetaMirror();
        } else {
            ad.resetClientBlockAcksAndPublish(null);
        }
        if (ad.clientRecipes != null) {
            ad.clientRecipes.clear(ad.runtime);
        }
        CreativeTabPages.reset();
        ad.drawerCursorOwned = false;
        com.marrow.mc264.bloodstream.BloodstreamEngine bs = ad.bloodstream;
        if (bs != null) {
            bs.onLevelChanged();
        }
        Mc264Atmosphere atmo = ad.atmosphere;
        if (atmo != null) {
            atmo.reset(ad.client);
        }
        Mc264LodRenderer lod = ad.lodRenderer;
        if (lod != null) {
            lod.onWorldChanged(ad.runtime);
        }
        ad.audio.onWorldClosed();
        ad.bulkNet.onClientDisconnect();
        if (ad.runtime.isAgentEnabled()) {
            Mc264AgentDriver.reset(false);
            ad.runtime.inputNormalizer().setKeyModsMask(0);
        }
        ad.leaveRemoteServer();
        if (ad.runtime.isInitialized()) {
            ad.runtime.publishSessionState(false, false);
        }
    }

    private void syncClientSessionState(Minecraft mc, boolean hasLevel) {
        if (!runtime.isInitialized() || runtime.isShutdown() || runtime.isDedicatedServer()) {
            return;
        }
        if (mc == null || !hasLevel) {
            runtime.publishSessionState(false, false);
            return;
        }
        boolean isLocal = mc.isLocalServer();
        boolean hasSp = mc.hasSingleplayerServer();
        MinecraftServer srv = this.server;
        if (!isLocal && !hasSp && srv == null) {
            runtime.publishSessionState(false, true);
            return;
        }
        boolean localSp = isLocal && hasSp
            && srv != null && !srv.isDedicatedServer() && !srv.isPublished()
            && !serverStopping && !serverStopped;
        runtime.publishSessionState(localSp, false);
    }

    public static void onClientClose(Minecraft mc) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        if (ad.activeRemoteServerDir != null) {
            ad.leaveRemoteServer();
        }
        if (ad.runtime.isAgentEnabled()) {
            Mc264AgentDriver.reset(true);
            ad.runtime.inputNormalizer().setKeyModsMask(0);
        }
        ad.releaseModHolds(mc, false);
        ad.desiredModHoldMask = 0;
        ad.pendingScreenPresses.set(0);
        ad.syncTextInput(mc, false);
        ad.drawerCursorOwned = false;
        ad.textInputScreen = null;
        ad.chunkIngestQueue.reset();
        ad.chunkIngestTouched = false;
        ad.serverTerrainIngestWasActive = false;
        ad.lastWarnedMirrorBudgetEvents = 0L;
        ad.lastClientLevel = null;
        ad.clientSenses.clear();
        ad.resetHudMirrorLocal();
        ad.resetClientWorldMetaLocal();
        ad.clientBlockAcks.resetAll();
        ad.worldIdentity.clear(ad.runtime);
        if (ad.clientRecipes != null) {
            ad.clientRecipes.resetLocal();
        }
        ad.resetRegistryIdsLocal();
        CreativeTabPages.reset();
        Mc264ScreenText.reset();
        ad.runtime.clearMenuActionRing();
        ad.lastMenuInstance = null;
        ad.audio.shutdown();
        ad.closeAtmosphere();
        ad.closeLodRenderer();
        ad.closeBloodstream();
        ad.worldBridge.close();
        if (ad.lightPass != null) {
            ad.lightPass.close();
            ad.lightPass = null;
        }
        ad.runtime.shutdown();
    }

    /** Applies composable additive camera impulses (shake, roll, FOV kick) to the extracted camera state. */
    public static void onCameraExtract(CameraRenderState state) {
        Mc264Adapter ad = active;
        if (ad != null) {
            ad.worldBridge.applyCameraOffset(state);
        }
    }

    /** Tells the runtime which player is the local one, or {@code 0} while there is none. */
    private void syncLocalPlayerId(Minecraft mc) {
        OffHeapRegion frame = runtime.hostFrame();
        if (frame != null && frame.address() != 0L) {
            Player local = mc != null ? asPlayer(mc.player) : null;
            frame.putLong(HostAbi.HF_LOCAL_PLAYER_ENTITY, local != null ? liveEntityId(local.getId()) : 0L);
        }
    }

    public static void onFrameBegin() {
        Mc264Adapter ad = active;
        if (ad != null) {
            ad.syncPerfAccelHooks();
            ad.syncViewport(ad.client);
            // A new world can be drawn before its first tick.
            ad.syncLocalPlayerId(ad.client);
            boolean renderActive = ad.runtime.isRenderFrameActive() || ad.runtime.isAgentEnabled();
            if (renderActive) {
                ad.syncScreenOpenFlag(ad.client);
                ad.syncLogicalInput(ad.client);
                ad.audio.syncBeforeHooks(ad.client);
                ad.syncLodBeforeHooks();
                ad.worldBridge.syncCamera(ad.client, ad.runtime.renderFrameSync());
            }
            int fbFlags = ad.runtime.onFrameBegin(ad.client);
            if ((fbFlags & (HostAbi.OUT_UNGRAB_CURSOR | HostAbi.OUT_GRAB_CURSOR)) != 0) {
                ad.syncCursorGrab(ad.client, fbFlags);
            } else if (ad.drawerCursorOwned) {
                ad.isDrawerCursorActive(ad.client);
            }
        }
    }

    private com.marrow.mc264.bloodstream.BloodstreamEngine ensureBloodstream() {
        com.marrow.mc264.bloodstream.BloodstreamEngine bs = this.bloodstream;
        if (bs == null) {
            synchronized (this) {
                bs = this.bloodstream;
                if (bs == null) {
                    bs = new com.marrow.mc264.bloodstream.BloodstreamEngine();
                    bs.setRuntime(this.runtime);
                    this.worldBridge.setBloodstreamStateSink(bs::applyStatePacket);
                    this.worldBridge.setBloodstreamZipSink(bs::applyZipPacket);
                    this.bloodstream = bs;
                }
            }
        }
        return bs;
    }

    private void closeBloodstream() {
        if (worldBridge != null) {
            worldBridge.setBloodstreamStateSink(null);
            worldBridge.setBloodstreamZipSink(null);
        }
        com.marrow.mc264.bloodstream.BloodstreamEngine bs = this.bloodstream;
        if (bs != null) {
            bs.close();
        }
    }

    public static boolean shouldSkipVanillaOit() {
        Mc264Adapter ad = active;
        com.marrow.mc264.bloodstream.BloodstreamEngine bs = ad != null ? ad.bloodstream : null;
        return bs != null && bs.shouldSkipVanillaOit();
    }

    public static boolean shouldSkipVanillaSkyOrClouds() {
        Mc264Adapter ad = active;
        com.marrow.mc264.bloodstream.BloodstreamEngine bs = ad != null ? ad.bloodstream : null;
        return bs != null && bs.shouldSkipVanillaSkyOrClouds();
    }

    public static com.mojang.renderpearl.api.buffers.GpuBufferSlice onBloodstreamProjectionMatrix(
        net.minecraft.client.renderer.ProjectionMatrixBuffer buf,
        org.joml.Matrix4f proj
    ) {
        Mc264Adapter ad = active;
        if (ad != null) {
            Mc264LodRenderer lod = ad.lodRenderer;
            if (lod != null) {
                lod.captureProjectionMatrix(proj);
            }
        }
        com.marrow.mc264.bloodstream.BloodstreamEngine bs = ad != null ? ad.bloodstream : null;
        if (bs == null) {
            return buf.getBuffer(proj);
        }
        return bs.onProjectionMatrix(ad.client, buf, proj);
    }

    private Mc264LodRenderer ensureLodRenderer() {
        Mc264LodRenderer lr = this.lodRenderer;
        if (lr == null) {
            synchronized (this) {
                lr = this.lodRenderer;
                if (lr == null) {
                    lr = new Mc264LodRenderer();
                    this.lodRenderer = lr;
                }
            }
        }
        return lr;
    }

    private void syncLodBeforeHooks() {
        if (runtime.isDedicatedServer() || !runtime.isRenderCapActive()) {
            return;
        }
        ensureLodRenderer().syncBeforeHooks(runtime);
    }

    private void closeLodRenderer() {
        Mc264LodRenderer lr = this.lodRenderer;
        this.lodRenderer = null;
        if (lr != null) {
            lr.close();
        }
    }

    /** Drains {@code MLD1} uploads and prepares LOD draw buffers before the main {@code RenderPass} opens. */
    public static void onLodPrepare(net.minecraft.client.renderer.state.level.LevelRenderState levelRenderState) {
        Mc264Adapter ad = active;
        if (ad == null || ad.runtime.isDedicatedServer()) {
            return;
        }
        Mc264LodRenderer lr = ad.lodRenderer;
        if (lr == null) {
            if (!ad.runtime.isRenderCapActive()) {
                return;
            }
            lr = ad.ensureLodRenderer();
        }
        Minecraft mc = ad.client;
        if (mc == null || mc.level == null) {
            return;
        }
        com.marrow.mc264.bloodstream.BloodstreamEngine bs = ad.bloodstream;
        boolean bsNative = bs != null && bs.isNativeActive();
        lr.prepareFrame(mc, ad.runtime, levelRenderState, dimensionId(asLevel(mc.level)), bsNative);
    }

    /** Draws opaque LOD regions right after {@code LevelRenderer.executeSolid} and before {@code blitSky}. */
    public static void onLodRenderOpaque(
        com.mojang.renderpearl.api.commands.RenderPass renderPass,
        net.minecraft.client.renderer.state.level.LevelRenderState levelRenderState
    ) {
        Mc264Adapter ad = active;
        Mc264LodRenderer lr = ad != null ? ad.lodRenderer : null;
        if (lr != null && levelRenderState != null) {
            lr.renderPass(ad.client, renderPass, com.marrow.hostcore.LodBridgeCodec.PASS_OPAQUE);
        }
    }

    /** Draws translucent LOD regions after {@code blitSky} and before {@code executeClassicTransparency}. */
    public static void onLodRenderTranslucent(
        com.mojang.renderpearl.api.commands.RenderPass renderPass,
        net.minecraft.client.renderer.state.level.LevelRenderState levelRenderState
    ) {
        Mc264Adapter ad = active;
        Mc264LodRenderer lr = ad != null ? ad.lodRenderer : null;
        if (lr != null && levelRenderState != null) {
            lr.renderPass(ad.client, renderPass, com.marrow.hostcore.LodBridgeCodec.PASS_TRANSLUCENT);
        }
    }

    /** Draws translucent LOD regions in a short {@code LOAD} pass ({@code depthWrite=false}) right before {@code executeOit}. */
    public static void onLodRenderTranslucentOit(
        com.mojang.blaze3d.pipeline.RenderTarget mainTarget,
        net.minecraft.client.renderer.state.level.LevelRenderState levelRenderState
    ) {
        Mc264Adapter ad = active;
        Mc264LodRenderer lr = ad != null ? ad.lodRenderer : null;
        if (lr != null && mainTarget != null && levelRenderState != null) {
            lr.renderTranslucentOit(ad.client, mainTarget);
        }
    }

    private Mc264Atmosphere ensureAtmosphere() {
        Mc264Atmosphere at = this.atmosphere;
        if (at == null) {
            synchronized (this) {
                at = this.atmosphere;
                if (at == null) {
                    at = new Mc264Atmosphere();
                    if (this.worldBridge != null) {
                        this.worldBridge.setAtmosphereSink(at::applyResourcePacket);
                    }
                    this.atmosphere = at;
                }
            }
        }
        return at;
    }

    private void closeAtmosphere() {
        if (worldBridge != null) {
            worldBridge.setAtmosphereSink(null);
        }
        Mc264Atmosphere at = this.atmosphere;
        this.atmosphere = null;
        if (at != null) {
            at.reset(null);
        }
    }

    /** Redirects {@code Camera.update}'s {@code Math.max(rd * 64, cloudRange * 16)} for {@code Gpu.set_far_plane}. */
    public static float onCameraDepthFar(float rdFar, float cloudFar) {
        float vanilla = Math.max(rdFar, cloudFar);
        Mc264Adapter ad = active;
        if (ad == null || ad.runtime.isDedicatedServer()) {
            return vanilla;
        }
        Mc264Atmosphere at = ad.atmosphere;
        if (at == null) {
            return vanilla;
        }
        com.marrow.mc264.bloodstream.BloodstreamEngine bs = ad.bloodstream;
        boolean bszp = bs != null && bs.isZipActive();
        return at.applyDepthFar(vanilla, bszp);
    }

    /** Head hook on {@code FogRenderer.updateBuffer(FogData)} for {@code Gpu.atmosphere_info}, fog, and clouds. */
    public static void onFogUpdateBuffer(net.minecraft.client.renderer.fog.FogData fogData) {
        Mc264Adapter ad = active;
        if (ad == null || ad.runtime.isDedicatedServer() || fogData == null) {
            return;
        }
        Mc264Atmosphere at = ad.atmosphere;
        if (!ad.runtime.isRenderCapActive() && (at == null || !at.hasAnyOverrideOrAppliedCloud())) {
            return;
        }
        if (at == null) {
            at = ad.ensureAtmosphere();
        }
        at.onFogUpdateBuffer(ad.client, ad.runtime, ad.bloodstream, fogData);
    }

    public static boolean onBloodstreamMainPass(
        net.minecraft.client.renderer.LevelRenderer levelRenderer,
        net.minecraft.client.renderer.state.level.LevelRenderState levelRenderState,
        net.minecraft.client.renderer.LevelTargetBundle targets,
        com.mojang.blaze3d.pipeline.RenderTarget mainTarget,
        net.minecraft.client.renderer.feature.FeatureRenderDispatcher.PreparedFrame preparedFrame,
        net.minecraft.client.renderer.chunk.ChunkSectionsToRender sections,
        com.mojang.renderpearl.api.buffers.GpuBufferSlice fogBuffer,
        boolean hasWaterMask
    ) {
        Mc264Adapter ad = active;
        com.marrow.mc264.bloodstream.BloodstreamEngine bs = ad != null ? ad.bloodstream : null;
        if (bs == null) {
            return false;
        }
        return bs.renderMainPass(
            ad.client, ad.runtime, ad.worldBridge, levelRenderer, levelRenderState,
            targets, mainTarget, preparedFrame, sections, fogBuffer, hasWaterMask, ad.lodRenderer);
    }

    public static com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline onBloodstreamRedirectPipeline(
        com.mojang.blaze3d.pipeline.RenderPipeline pipeline,
        com.mojang.renderpearl.api.pipeline.RenderPassLayout.Subpass subpass
    ) {
        Mc264Adapter ad = active;
        com.marrow.mc264.bloodstream.BloodstreamEngine bs = ad != null ? ad.bloodstream : null;
        return bs != null ? bs.redirectPipeline(pipeline, subpass) : null;
    }

    public static void onPipelineCacheChanged() {
        Mc264Adapter ad = active;
        com.marrow.mc264.bloodstream.BloodstreamEngine bs = ad != null ? ad.bloodstream : null;
        if (bs != null) {
            bs.onPipelineCacheChanged();
        }
    }

    public static void onTextureAtlasUpload(
        net.minecraft.client.renderer.texture.TextureAtlas atlas,
        net.minecraft.client.renderer.texture.SpriteLoader.Preparations prep
    ) {
        Mc264Adapter ad = active;
        Mc264BlockAppearance.onTextureAtlasUploadTail(atlas);
        if (ad != null) {
            ad.ensureBloodstream().onTextureAtlasUpload(atlas, prep);
        }
    }

    public static void onLevelExtractTail(net.minecraft.client.Camera camera) {
        Mc264Adapter ad = active;
        com.marrow.mc264.bloodstream.BloodstreamEngine bs = ad != null ? ad.bloodstream : null;
        if (bs != null) {
            bs.onLevelExtractTail(ad.client, camera);
        }
    }

    public static void onClientSkyFlash(int ticks) {
        Mc264Adapter ad = active;
        com.marrow.mc264.bloodstream.BloodstreamEngine bs = ad != null ? ad.bloodstream : null;
        if (bs != null) {
            bs.onSkyFlash(ticks);
        }
    }

    /** The world is drawn and its depth is still there: mods draw into it now. */
    public static void onWorldPost(CameraRenderState camera, Matrix4f projection) {
        Mc264Adapter ad = active;
        if (ad != null) {
            Minecraft mc = ad.client;
            long mask = ad.runtime.activeHooksMask();
            boolean wantInst = (mask & HostAbi.HOOK_WORLD_RENDER_INSTANCED) != 0L;
            boolean wantPost = (mask & HostAbi.HOOK_WORLD_POST) != 0L;
            boolean checkedLights = false;
            ad.worldBridge.beginWorldPostFrame();
            if (wantInst || wantPost) {
                RenderFrameSync rfs = ad.runtime.renderFrameSync();
                ad.worldBridge.syncCamera(mc, rfs);
                if (projection != null) {
                    // Column-major 26.4.1 Renderpearl reverse-Z projection (w > 0 in front of camera).
                    projection.get(ad.worldProjScratch);
                    rfs.setProjection(ad.worldProjScratch);
                }
                if (wantInst) {
                    ad.runtime.flushRenderToHostFrame();
                    // Snapshot the camera that rt_lights_pack subtracts before syncClientOutputs can override it.
                    double packedCamX = rfs.getCamX();
                    double packedCamY = rfs.getCamY();
                    double packedCamZ = rfs.getCamZ();
                    int instOut = ad.runtime.dispatchIfActive(HostAbi.HOOK_WORLD_RENDER_INSTANCED);
                    if (instOut != 0) {
                        ad.runtime.syncClientOutputs(instOut);
                    }
                    if (mc != null && mc.level != null && mc.gameRenderer != null
                        && camera != null && camera.pos != null && projection != null) {
                        ad.drawLights(camera, projection, packedCamX, packedCamY, packedCamZ);
                        checkedLights = true;
                    }
                }
                if (wantPost) {
                    ad.runtime.onWorldPost(!wantInst);
                }
                ad.runtime.drainClientCommands();
            }
            if (!checkedLights && ad.lightPass != null) {
                ad.lightPass.skip();
            }
            ad.worldBridge.flushWorldPost(mc, ad.runtime);
        }
    }

    /** Draws the lights of {@code Gpu.light_draw} over what mods drew and before a Look grades the picture. */
    private void drawLights(
        CameraRenderState camera, Matrix4f projection, double packedCamX, double packedCamY, double packedCamZ
    ) {
        if (lightsFailed) {
            return;
        }
        if (lightBytes == null) {
            lightBytes = new byte[LightPass.MAX_LIGHTS * LightPass.LIGHT_BYTES];
        }
        int length = runtime.queryInto(HostCoreRuntime.QUERY_LIGHTS, 0L, lightBytes);
        if (length < LightPass.LIGHT_BYTES) {
            if (lightPass != null) {
                lightPass.skip();
            }
            return;
        }
        runtime.drainClientCommands();
        worldBridge.flushWorldPost(client, runtime);
        try {
            if (lightPass == null) {
                lightPass = new LightPass(lightBytes);
            }
            // The lights are relative to the frame's camera; an impulse can have moved the one that drew.
            Vec3 eye = camera.pos;
            lightPass.draw(length / LightPass.LIGHT_BYTES, client.gameRenderer.mainRenderTarget(), client.level, eye,
                (float) (packedCamX - eye.x), (float) (packedCamY - eye.y), (float) (packedCamZ - eye.z),
                camera.viewRotationMatrix, projection, camera.projectionMatrix.m11(),
                (Util.getMillis() % 3_600_000L) * 0.001f);
        } catch (RuntimeException e) {
            // A mod's lights must not take the game down: release GPU state, go on without them, and say so once.
            lightsFailed = true;
            if (lightPass != null) {
                try {
                    lightPass.close();
                } catch (RuntimeException ignored) {
                    // Preserve the original failure diagnostic.
                }
                lightPass = null;
            }
            runtime.diagnostics().warn("AD264_LIGHTS_OFF", "Gpu.light_draw is off: " + e);
        }
    }

    public static void onFrameEnd() {
        Mc264Adapter ad = active;
        if (ad != null) {
            boolean wantFrameEnd = (ad.runtime.activeHooksMask() & HostAbi.HOOK_FRAME_END) != 0L;
            if (wantFrameEnd || ad.runtime.isRenderFrameActive() || ad.runtime.isAgentEnabled()) {
                ad.runtime.drainClientCommands();
            }
            ad.worldBridge.flushPostGui(ad.client, ad.runtime);
            if (wantFrameEnd) {
                ad.runtime.onFrameEnd(ad.client);
                ad.runtime.drainClientCommands();
            }
            ad.applyModInput(ad.client);
            ad.audio.drainAfterTick(ad.client);
        }
    }

    /**
     * Tail hook on {@code Gui.extractRenderState(DeltaTracker, boolean renderLevel, boolean renderGui)}.
     * Note: in {@code 26.4.1} the third argument is {@code renderGui} (screens/toasts enabled), not {@code hideGui};
     * F1 HUD hiding is checked via {@code gui.hud.isHidden()}.
     */
    public static void onGuiExtract(Gui gui, boolean renderLevel, boolean renderGui) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        boolean wantHud = (ad.runtime.activeHooksMask() & HostAbi.HOOK_HUD_2D) != 0L || ad.runtime.isAgentEnabled();
        boolean hudHidden = gui != null && gui.hud != null && gui.hud.isHidden();
        Minecraft mc = ad.client;
        ad.publishHudHidden(hudHidden);
        if (wantHud && ((renderLevel && !hudHidden) || (renderGui && ad.marrowScreenOpen))) {
            ad.syncViewport(mc);
            ad.syncScreenOpenFlag(mc);
            if (ad.bossBarsDirty) {
                ad.syncBossBarsMirror();
            }
            ad.runtime.flushInputToHostFrame();
            float pt = (mc != null && mc.getDeltaTracker() != null)
                ? mc.getDeltaTracker().getGameTimeDeltaPartialTick(false)
                : 0.0f;
            int flags = ad.runtime.onHud2d(gui, pt, HostAbi.MC_26_4_1);
            // Ignore negative re-entrancy sentinel (RT_DISPATCH_ERR_REENTRANT = 0x8000_0000)
            // so a skipped frame never drops active SDL3 text input or drawer cursor ownership.
            if (flags >= 0) {
                ad.syncTextInput(mc, (flags & HostAbi.OUT_TEXT_INPUT) != 0);
                ad.syncCursorGrab(mc, flags);
            }
        } else {
            ad.syncTextInput(mc, false);
            ad.syncCursorGrab(mc, 0);
        }
    }

    private boolean isDrawerCursorActive(Minecraft mc) {
        if (!drawerCursorOwned) {
            return false;
        }
        if (mc == null || mc.level == null || isScreenOpen(mc)
            || (mc.gui != null && mc.gui.overlay() != null)) {
            drawerCursorOwned = false;
            return false;
        }
        return true;
    }

    private void syncCursorGrab(Minecraft mc, int flags) {
        if (mc == null || mc.mouseHandler == null || mc.level == null
            || mc.gui == null || mc.gui.screen() != null || mc.gui.overlay() != null || marrowScreenOpen) {
            // Never fight vanilla screens, overlays, the title screen, or marrowScreenOpen.
            drawerCursorOwned = false;
            return;
        }
        boolean ungrab = (flags & HostAbi.OUT_UNGRAB_CURSOR) != 0;
        boolean grab = (flags & HostAbi.OUT_GRAB_CURSOR) != 0;
        boolean wanted = ungrab && !grab;
        if (wanted) {
            if (!drawerCursorOwned) {
                releaseModHolds(mc, false);
                physicalMouseButtons = 0;
                drawerCursorOwned = true;
            }
            if (mc.mouseHandler.isMouseGrabbed()) {
                mc.mouseHandler.releaseMouse();
            }
        } else if (drawerCursorOwned) {
            drawerCursorOwned = false;
            if (!mc.mouseHandler.isMouseGrabbed()) {
                mc.mouseHandler.grabMouse();
            }
        }
    }

    private void syncTextInput(Minecraft mc, boolean requested) {
        if (mc == null) return;
        Screen screen = mc.gui != null ? mc.gui.screen() : null;
        boolean wanted = requested && mc.gui != null && Mc264ScreenFlags.allowsTextInput(screen);
        if (screen != textInputScreen) {
            // Gui.setScreen unconditionally calls TextInputManager.stopTextInput() when replacing
            // a non-null screen (and skips it when leaving null). Release our own session if we
            // no longer want it, then clear ownership so wanted=true restarts SDL3 text input.
            if (textInputOwned && !wanted) {
                mc.textInputManager().onTextInputFocusChange(this, false);
            }
            textInputOwned = false;
            textInputScreen = screen;
        }
        if (wanted == textInputOwned) return;
        if (wanted) {
            Mc264ScreenFlags.blurVanillaEditBoxForMarrow(screen);
            mc.textInputManager().onTextInputFocusChange(this, true);
        } else {
            // Release only our own session. A vanilla text field may have taken it over.
            mc.textInputManager().onTextInputFocusChange(this, false);
            Mc264ScreenFlags.restoreVanillaEditBoxTextInput(mc, screen);
        }
        textInputOwned = wanted;
    }

    private static String truncateClipboardForRuntime(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        int nul = raw.indexOf('\0');
        String s = nul >= 0 ? raw.substring(0, nul) : raw;
        int len = s.length();
        if (len <= MAX_CLIPBOARD_UTF8_BYTES / 3) {
            return s;
        }
        int bytes = 0;
        int i = 0;
        while (i < len) {
            int cp = s.codePointAt(i);
            int cpBytes = cp <= 0x7F ? 1 : (cp <= 0x7FF ? 2 : (cp <= 0xFFFF ? 3 : 4));
            if (bytes + cpBytes > MAX_CLIPBOARD_UTF8_BYTES) {
                break;
            }
            bytes += cpBytes;
            i += Character.charCount(cp);
        }
        return i == len ? s : s.substring(0, i);
    }

    private boolean dispatchInput(int kind, int mods, int a, int b, int c) {
        if (!runtime.isRenderFrameActive() && !runtime.isAgentEnabled()) {
            syncScreenOpenFlag(client);
            syncLogicalInput(client);
        }
        runtime.pushClientEvent(kind, mods, a, b, c);
        int out = runtime.dispatchIfActive(HostAbi.HOOK_INPUT);
        runtime.syncClientOutputs(out);
        runtime.drainClientCommands();
        if ((out & (HostAbi.OUT_UNGRAB_CURSOR | HostAbi.OUT_GRAB_CURSOR)) != 0) {
            syncCursorGrab(client, out);
        }
        applyModInput(client);
        return (out & HostAbi.OUT_CANCEL_EVENT) != 0;
    }

    public static boolean onKeyPress(long window, int action, KeyEvent event) {
        Mc264Adapter ad = active;
        if (ad == null || event == null) {
            return false;
        }
        int key = InputDpiNormalizer.sdlKey(event.key());
        int mods = InputDpiNormalizer.sdlMods(event.modifiers());
        ad.runtime.inputNormalizer().setKeyModsMask(mods);
        OffHeapRegion frame = ad.runtime.hostFrame();
        if (frame != null && frame.address() != 0L) {
            frame.putByte(InputDpiNormalizer.HF_KEY_MODS_MASK, (byte) InputDpiNormalizer.maskKeyMods(mods));
        }
        int wireAction = action == InputConstants.REPEAT
            ? InputDpiNormalizer.KEY_ACTION_REPEAT
            : (action == InputConstants.PRESS
                ? InputDpiNormalizer.KEY_ACTION_PRESS
                : InputDpiNormalizer.KEY_ACTION_RELEASE);
        if (ad.textInputOwned
            && wireAction != InputDpiNormalizer.KEY_ACTION_RELEASE
            && key == KEY_V
            && (mods & (InputDpiNormalizer.MOD_CTRL | InputDpiNormalizer.MOD_SUPER)) != 0) {
            Minecraft mc = ad.client;
            if (mc != null && mc.keyboardHandler != null) {
                ad.runtime.setConfig(CFG_UI_CLIPBOARD, truncateClipboardForRuntime(mc.keyboardHandler.getClipboard()));
            }
        }
        boolean wasMarrow = ad.isMarrowScreenActive();
        boolean cancelled = ad.dispatchInput(HostAbi.EV_KEY, mods, key, wireAction, event.key());
        // Keep F2/F3/F11 working while MarrowScreen absorbs gameplay keys; swallow the key if it
        // just closed the Marrow screen (so Esc does not open the pause menu) or before attach.
        return cancelled || (wasMarrow && (!ad.marrowScreenOpen || ad.isVanillaScreenAbsent()));
    }

    public static boolean onCharTyped(long window, CharacterEvent event) {
        Mc264Adapter ad = active;
        if (ad == null || event == null) {
            return false;
        }
        boolean wasMarrow = ad.isMarrowScreenActive();
        boolean cancelled = ad.dispatchInput(HostAbi.EV_CHAR, ad.runtime.inputNormalizer().getKeyModsMask(), event.codepoint(), 0, 0);
        return cancelled || wasMarrow || ad.isMarrowScreenActive();
    }

    public static boolean onMouseButton(long window, MouseButtonInfo info, int action) {
        Mc264Adapter ad = active;
        if (ad == null || info == null) {
            return false;
        }
        boolean wasMarrow = ad.isMarrowScreenActive();
        boolean wasDrawer = ad.isDrawerCursorActive(ad.client);
        // KeyMapping uses SDL button numbers. Only the SDK event and frame use GLFW order.
        int btn = info.button();
        if (btn >= 0 && btn < 32) {
            if (action == InputConstants.PRESS && !ad.isScreenOpen(ad.client) && !wasDrawer) {
                ad.physicalMouseButtons |= (1 << btn);
            } else if (action == InputConstants.RELEASE) {
                ad.physicalMouseButtons &= ~(1 << btn);
            }
        }
        int button = InputDpiNormalizer.sdlButton(btn);
        if (button < 0) return wasMarrow;
        int mods = InputDpiNormalizer.sdlMods(info.modifiers());
        ad.runtime.inputNormalizer().setKeyModsMask(mods);
        OffHeapRegion frame = ad.runtime.hostFrame();
        if (frame != null && frame.address() != 0L) {
            frame.putByte(InputDpiNormalizer.HF_KEY_MODS_MASK, (byte) InputDpiNormalizer.maskKeyMods(mods));
            int held = frame.getInt(HostAbi.HF_MOUSE_BUTTONS);
            int mask = 1 << button;
            frame.putInt(HostAbi.HF_MOUSE_BUTTONS, action == InputConstants.PRESS ? held | mask : held & ~mask);
        }
        boolean cancelled = ad.dispatchInput(HostAbi.EV_MOUSE_BTN, mods, button, action, 0);
        boolean consume = cancelled || wasMarrow || ad.isMarrowScreenActive()
            || ad.isDrawerCursorActive(ad.client)
            || (wasDrawer && action == InputConstants.PRESS && !ad.isScreenOpen(ad.client));
        if (consume) {
            Minecraft mc = ad.client;
            if (mc != null && mc.getFramerateLimitTracker() != null) {
                mc.getFramerateLimitTracker().onInputReceived();
            }
        }
        return consume;
    }

    public static boolean onMouseScroll(long window, double dx, double dy) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return false;
        }
        boolean wasMarrow = ad.isMarrowScreenActive();
        boolean cancelled = ad.dispatchInput(HostAbi.EV_SCROLL, ad.runtime.inputNormalizer().getKeyModsMask(),
            Float.floatToRawIntBits((float) dx), Float.floatToRawIntBits((float) dy), 0);
        return cancelled || wasMarrow || ad.isMarrowScreenActive()
            || ad.isDrawerCursorActive(ad.client);
    }

    public static void onMouseMove(long window, double x, double y, double dx, double dy) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        InputDpiNormalizer.MousePos pos = ad.runtime.inputNormalizer().updateGlfwMouse(x, y);
        com.marrow.hostcore.OffHeapRegion frame = ad.runtime.hostFrame();
        if (frame != null && frame.address() != 0L) {
            frame.putFloat(HostAbi.HF_MOUSE_X, pos.x);
            frame.putFloat(HostAbi.HF_MOUSE_Y, pos.y);
        }
    }

    public static void onBeforeServerLoadLevel(MinecraftServer srv) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        ad.acts.stop(ad.server != null ? ad.server : srv);
        ad.server = srv;
        ad.serverWorldLoaded = false;
        ad.serverStopping = false;
        ad.serverSavedDuringStop = false;
        ad.serverStopped = false;
        ad.warnedPortSyncOverflow = false;
        ad.portSync.reset();
        ad.resetServerWorldMetaLocal();
        ad.resetChunkGenState();
        ad.serverLevelLoading = true;
        ad.chunkIngestQueue.reset();
        ad.chunkIngestTouched = false;
        ad.serverTerrainIngestWasActive = false;
        ad.lastWarnedMirrorBudgetEvents = 0L;
        ad.resetDynamicRegistryIdsLocal();
        ad.runtime.onBeforeWorldLoad();
        ad.clientBlockAcks.markUnpublished();
        if (ad.runtime.isInitialized()) {
            ad.publishBlockFactsIfNeeded();
            ad.publishStaticRegistryIdsIfNeeded();
        }
    }

    public static void onServerLoadLevel(MinecraftServer srv) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        if (ad.activeRemoteServerDir != null) {
            ad.leaveRemoteServer();
        }
        ad.server = srv;
        ad.serverStopping = false;
        ad.serverSavedDuringStop = false;
        ad.serverStopped = false;
        ad.transientToMcId.clear();
        ad.acts.stop(srv);
        ad.serverPlayerInvHashes.clear();
        ad.serverPlayerInvGens.clear();
        ad.serverItemDetails.resetLocal();
        ad.serverEntityExtras.resetLocal();
        ad.clearPatchMetaCache();
        ad.runtime.playerInvSync().clearAll();
        ad.damageTypeByHash = null;
        if (ad.runtime.isInitialized()) {
            ad.publishBlockFactsIfNeeded();
            ad.publishStaticRegistryIdsIfNeeded();
            ad.publishDynamicRegistryIdsIfNeeded(srv.registryAccess(), true);
            ad.publishWorldSeedIfNeeded(srv.overworld());
            ad.syncServerWorldInfo(srv);
        }
        Path worldDir = srv.getWorldPath(LevelResource.ROOT);
        ad.worldIdentity.onServerLoadLevel(srv, ad.runtime);
        boolean worldLoaded = false;
        try {
            ad.runtime.onWorldLoad(worldDir);
            ad.clientBlockAcks.markUnpublished();
            worldLoaded = true;
        } finally {
            ad.serverLevelLoading = false;
            if (!worldLoaded) {
                ad.pendingSpawnChunkGen.clear();
            }
        }
        ad.portSync.requestFullScanAfterWorldLoad();
        ad.serverWorldInfoHashes.clear();
        ad.serverSignSync.requestFullScanAfterWorldLoad();
        ad.serverWorldLoaded = true;
        if (ad.runtime.isInitialized()) {
            if (ad.runtime.isDedicatedServer()) {
                ad.runtime.publishSessionState(false, false);
            }
            ad.syncServerWorldInfo(srv);
        }
        if (ad.runtime.isInitialized()) {
            ad.publishBlockFactsIfNeeded();
            ad.publishStaticRegistryIdsIfNeeded();
            ad.publishDynamicRegistryIdsIfNeeded(srv.registryAccess(), true);
            ad.publishWorldSeedIfNeeded(srv.overworld());
            ad.flushPendingChunkGen(srv, ad.pendingSpawnChunkGen, false);
        } else {
            ad.pendingSpawnChunkGen.clear();
        }
    }

    private boolean hadPublishedWorldProbe;

    private static <T extends Comparable<T>> void appendBlockProperty(StringBuilder sb, BlockState st, Property<T> prop) {
        T val = st.getValue(prop);
        HostCoreRuntime.appendJsonString(sb, prop.getName());
        sb.append(':');
        HostCoreRuntime.appendWorldProbePropValue(sb, val, prop.getName(val));
    }

    private static void appendBlockProbeEntry(StringBuilder sb, int dim, BlockPos pos, BlockState st) {
        Identifier key = BuiltInRegistries.BLOCK.getKey(st.getBlock());
        HostCoreRuntime.appendWorldProbeBlockPrefix(
            sb,
            dim,
            pos.getX(),
            pos.getY(),
            pos.getZ(),
            key != null ? key.toString() : "minecraft:air"
        );
        java.util.Collection<Property<?>> props = st.getProperties();
        if (!props.isEmpty()) {
            sb.append(",\"props\":{");
            boolean first = true;
            for (Property<?> prop : props) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                appendBlockProperty(sb, st, prop);
            }
            sb.append('}');
        }
        sb.append('}');
    }

    /**
     * Returns {@code true} when the client thread owns {@code ChunkIngestRing} (remote server
     * connection with no integrated server in this JVM). In singleplayer and on dedicated servers,
     * the server thread owns the ring to avoid duplicate conflicting writes.
     */
    private boolean isClientChunkOwner() {
        if (runtime.isDedicatedServer() || this.server != null) {
            return false;
        }
        Minecraft mc = this.client;
        return mc != null && !mc.isLocalServer() && !mc.hasSingleplayerServer();
    }

    private void warnIfChunkQueueOverflowed() {
        if (!warnedChunkQueueOverflow
            && (chunkIngestQueue.overflowedSections() > 0L || chunkIngestQueue.overflowedUnloads() > 0L)) {
            warnedChunkQueueOverflow = true;
            runtime.diagnostics().warn(
                "CHUNK_INGEST_QUEUE_FULL",
                "ChunkIngestQueue reached its pending bound (sections="
                    + chunkIngestQueue.overflowedSections()
                    + ", unloads=" + chunkIngestQueue.overflowedUnloads() + ")"
            );
        }
    }

    private boolean shouldEnqueueChunkIngest() {
        return runtime.isTerrainIngestActive()
            || (!runtime.isInitialized() && !runtime.isShutdown() && runtime.backend().isBound());
    }

    private void resetChunkGenState() {
        serverLevelLoading = false;
        hasTrackedChunkGen = false;
        newlyPromotedChunks.clear();
        pendingSpawnChunkGen.clear();
        deferredChunkGen.clear();
        deferredChunkGenWrites.clear();
        deferredChunkGenWriteCount = 0;
        activeChunkGenTarget = null;
        activeChunkGenNotifyClients = false;
        hasPublishedWorldSeed = false;
        lastPublishedWorldSeed = 0L;
        warnedChunkGenQueueOverflow = false;
        warnedDeferredChunkGenWriteOverflow = false;
        warnedDeferredChunkGenDropped = false;
    }

    private boolean shouldTrackChunkGen() {
        if (runtime.isShutdown()) {
            return false;
        }
        if (runtime.isInitialized()) {
            return (runtime.activeHooksMask() & HostAbi.HOOK_CHUNK_GEN) != 0L;
        }
        return serverLevelLoading && runtime.backend().isBound();
    }

    private void publishWorldSeedIfNeeded(ServerLevel level) {
        if (level == null || !runtime.isInitialized() || runtime.isShutdown()) {
            return;
        }
        long seed = level.getSeed();
        if (hasPublishedWorldSeed && lastPublishedWorldSeed == seed) {
            return;
        }
        if (runtime.publishWorldSeed(seed)) {
            hasPublishedWorldSeed = true;
            lastPublishedWorldSeed = seed;
        }
    }

    private void enqueuePendingChunkGen(ArrayList<LevelChunk> queue, LevelChunk chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        if (queue.size() >= MAX_PENDING_CHUNK_GEN) {
            if (!warnedChunkGenQueueOverflow) {
                warnedChunkGenQueueOverflow = true;
                runtime.diagnostics().warn(
                    "CHUNK_GEN_QUEUE_OVERFLOW",
                    "Pending HOOK_CHUNK_GEN queue reached cap " + MAX_PENDING_CHUNK_GEN + "; dropping extra chunks"
                );
            }
            return;
        }
        queue.add(chunk);
        hasTrackedChunkGen = true;
    }

    private void enqueueDeferredChunkGenWrite(int dim, int x, int y, int z, BlockState state) {
        // FIFO-evict the oldest queued write when full so never-loaded edge chunks cannot starve new writes.
        while (deferredChunkGenWriteCount >= MAX_DEFERRED_CHUNK_GEN_WRITES && !deferredChunkGenWrites.isEmpty()) {
            java.util.Iterator<Map.Entry<ChunkIngestQueue.ColumnKey, java.util.ArrayDeque<DeferredBlockWrite>>> it =
                deferredChunkGenWrites.entrySet().iterator();
            java.util.ArrayDeque<DeferredBlockWrite> oldest = it.next().getValue();
            if (oldest.pollFirst() != null) {
                deferredChunkGenWriteCount--;
            }
            if (oldest.isEmpty()) {
                it.remove();
            }
            if (!warnedDeferredChunkGenWriteOverflow) {
                warnedDeferredChunkGenWriteOverflow = true;
                runtime.diagnostics().warn(
                    "CHUNK_GEN_WRITE_OVERFLOW",
                    "Deferred HOOK_CHUNK_GEN neighbor-write queue reached cap "
                        + MAX_DEFERRED_CHUNK_GEN_WRITES + "; evicting oldest queued writes"
                );
            }
        }
        ChunkIngestQueue.ColumnKey key = new ChunkIngestQueue.ColumnKey(dim, x >> 4, z >> 4);
        deferredChunkGenWrites.computeIfAbsent(key, ignored -> new java.util.ArrayDeque<>(4))
            .addLast(new DeferredBlockWrite(x, y, z, state));
        deferredChunkGenWriteCount++;
        hasTrackedChunkGen = true;
    }

    private void applyServerBlockWrite(ServerLevel lvl, int x, int y, int z, BlockState state) {
        LevelChunk target = this.activeChunkGenTarget;
        if (target != null) {
            BlockPos pos = new BlockPos(x, y, z);
            if (!lvl.isInValidBounds(pos)) {
                return;
            }
            int cx = x >> 4;
            int cz = z >> 4;
            if (lvl == target.getLevel()) {
                ChunkPos targetPos = target.getPos();
                if (cx == targetPos.x() && cz == targetPos.z()) {
                    // Write straight to the promoting LevelChunk; lvl.setBlock calls getChunkAt and
                    // would deadlock before ChunkStatusTasks.full completes.
                    BlockState prev = target.setBlockState(pos, state, Block.UPDATE_SKIP_ALL_SIDEEFFECTS);
                    if (prev != null && this.activeChunkGenNotifyClients) {
                        lvl.getChunkSource().blockChanged(pos);
                    }
                    return;
                }
            }
            LevelChunk loaded = lvl.getChunkSource().getChunkNow(cx, cz);
            if (loaded != null && !loaded.isEmpty()) {
                // Skip neighbor-update side effects so a border write cannot query target or
                // unloaded neighbors via getChunkAt (covers cross-dimension writes too).
                BlockState prev = loaded.setBlockState(pos, state, Block.UPDATE_SKIP_ALL_SIDEEFFECTS);
                if (prev != null) {
                    lvl.getChunkSource().blockChanged(pos);
                }
                return;
            }
            enqueueDeferredChunkGenWrite(dimensionId(lvl), x, y, z, state);
            return;
        }
        lvl.setBlock(new BlockPos(x, y, z), state, 3, 512);
    }

    private void applyDeferredWritesToChunk(
        ServerLevel sl,
        LevelChunk chunk,
        java.util.ArrayDeque<DeferredBlockWrite> writes,
        boolean notifyClients
    ) {
        if (sl == null || chunk == null || chunk.isEmpty() || writes == null || writes.isEmpty()) {
            return;
        }
        while (!writes.isEmpty()) {
            DeferredBlockWrite w = writes.pollFirst();
            BlockPos pos = new BlockPos(w.x(), w.y(), w.z());
            if (!sl.isInValidBounds(pos)) {
                continue;
            }
            // Never call ServerLevel.setBlock here: it can load/generate chunks via getChunkAt or
            // push UPDATE_NEIGHBORS into unloaded neighbors and cascade worldgen.
            BlockState prev = chunk.setBlockState(pos, w.state(), Block.UPDATE_SKIP_ALL_SIDEEFFECTS);
            if (prev != null && notifyClients) {
                sl.getChunkSource().blockChanged(pos);
            }
        }
    }

    private void flushDeferredChunkGenWritesForChunk(ServerLevel sl, LevelChunk chunk, boolean notifyClients) {
        if (deferredChunkGenWriteCount == 0 || sl == null || chunk == null || chunk.isEmpty()) {
            return;
        }
        ChunkPos pos = chunk.getPos();
        ChunkIngestQueue.ColumnKey key = new ChunkIngestQueue.ColumnKey(dimensionId(sl), pos.x(), pos.z());
        java.util.ArrayDeque<DeferredBlockWrite> writes = deferredChunkGenWrites.remove(key);
        if (writes == null) {
            return;
        }
        deferredChunkGenWriteCount -= writes.size();
        applyDeferredWritesToChunk(sl, chunk, writes, notifyClients);
    }

    private void drainDeferredChunkGenWrites(boolean notifyClients) {
        if (deferredChunkGenWriteCount == 0 || deferredChunkGenWrites.isEmpty()) {
            return;
        }
        // Snapshot keys so setBlockState hooks cannot cause ConcurrentModificationException;
        // retain entries whose target column is still unloaded until it loads or the server stops.
        ArrayList<ChunkIngestQueue.ColumnKey> keys = new ArrayList<>(deferredChunkGenWrites.keySet());
        for (int i = 0; i < keys.size(); i++) {
            ChunkIngestQueue.ColumnKey key = keys.get(i);
            ServerLevel lvl = levelForDim(key.dim());
            if (lvl == null) {
                continue;
            }
            LevelChunk chunk = lvl.getChunkSource().getChunkNow(key.cx(), key.cz());
            if (chunk == null || chunk.isEmpty()) {
                continue;
            }
            java.util.ArrayDeque<DeferredBlockWrite> writes = deferredChunkGenWrites.remove(key);
            if (writes == null) {
                continue;
            }
            deferredChunkGenWriteCount -= writes.size();
            applyDeferredWritesToChunk(lvl, chunk, writes, notifyClients);
        }
    }

    /**
     * Synchronously ingests {@code chunk} without {@code getChunkNow} (when {@code WorldRead} is
     * active) and dispatches {@link HostAbi#HOOK_CHUNK_GEN} with direct deadlock-free writes.
     *
     * @return {@code true} if dispatched or skipped, {@code false} if deferred because of
     *     re-entrancy or a temporarily full {@code ChunkIngestRing}.
     */
    private boolean runChunkGen(ServerLevel sl, LevelChunk chunk, boolean notifyClients) {
        if (sl == null || chunk == null || chunk.isEmpty() || runtime.isShutdown() || !runtime.isInitialized()) {
            return true;
        }
        if ((runtime.activeHooksMask() & HostAbi.HOOK_CHUNK_GEN) == 0L) {
            return true;
        }
        if (this.activeChunkGenTarget != null) {
            return false;
        }
        publishBlockFactsIfNeeded();
        publishWorldSeedIfNeeded(sl);
        ChunkPos pos = chunk.getPos();
        int dim = dimensionId(sl);
        int cx = pos.x();
        int cz = pos.z();
        if (runtime.isWorldReadActive()) {
            OffHeapRegion ring = chunkIngestRingForDrain(true);
            if (ring == null) {
                return true;
            }
            this.chunkIngestTouched = true;
            boolean ingested = chunkIngestQueue.writeColumnNowFlagged(
                ring,
                dim,
                cx,
                cz,
                chunk.getMinSectionY(),
                chunk.getMaxSectionY(),
                (r, d, sx, sy, sz, gen, playerEdit, extraFlags) ->
                    writeChunkSection(r, sl, chunk, d, sx, sy, sz, gen, playerEdit, extraFlags)
            );
            if (!ingested) {
                return false;
            }
        }
        this.activeChunkGenTarget = chunk;
        this.activeChunkGenNotifyClients = notifyClients;
        try {
            runtime.dispatchChunkGen(dim, cx, cz);
        } finally {
            this.activeChunkGenTarget = null;
            this.activeChunkGenNotifyClients = false;
        }
        return true;
    }

    private void flushPendingChunkGen(MinecraftServer srv, ArrayList<LevelChunk> queue, boolean notifyClients) {
        if (queue.isEmpty()) {
            return;
        }
        if (srv == null || runtime.isShutdown() || !runtime.isInitialized()
            || (runtime.activeHooksMask() & HostAbi.HOOK_CHUNK_GEN) == 0L) {
            queue.clear();
            return;
        }
        ArrayList<LevelChunk> batch = new ArrayList<>(queue);
        queue.clear();
        for (int i = 0; i < batch.size(); i++) {
            LevelChunk chunk = batch.get(i);
            if (chunk == null || chunk.isEmpty() || !(chunk.getLevel() instanceof ServerLevel sl)) {
                continue;
            }
            if (sl.getServer() != srv) {
                continue;
            }
            if (!runChunkGen(sl, chunk, notifyClients)) {
                enqueuePendingChunkGen(this.deferredChunkGen, chunk);
                for (int j = i + 1; j < batch.size(); j++) {
                    enqueuePendingChunkGen(this.deferredChunkGen, batch.get(j));
                }
                break;
            }
        }
    }

    /** Tail hook on {@code LevelChunk(ServerLevel, ProtoChunk, PostLoadProcessor)}. */
    public static void onLevelChunkPromoted(LevelChunk chunk) {
        Mc264Adapter ad = active;
        if (ad == null || chunk == null || chunk.isEmpty() || !ad.shouldTrackChunkGen()) {
            return;
        }
        if (!(chunk.getLevel() instanceof ServerLevel sl)) {
            return;
        }
        MinecraftServer srv = sl.getServer();
        if (srv == null || Thread.currentThread() != srv.getRunningThread()) {
            return;
        }
        ad.newlyPromotedChunks.add(chunk);
        ad.hasTrackedChunkGen = true;
    }

    /** Tail hook on {@code LevelChunk.setUnsavedListener} (final step of {@code ChunkStatusTasks.full}). */
    public static void onLevelChunkUnsavedListenerSet(LevelChunk chunk) {
        Mc264Adapter ad = active;
        if (ad == null || chunk == null || !ad.hasTrackedChunkGen) {
            return;
        }
        if (!(chunk.getLevel() instanceof ServerLevel sl)) {
            return;
        }
        MinecraftServer srv = sl.getServer();
        if (srv == null || Thread.currentThread() != srv.getRunningThread()) {
            return;
        }
        if (ad.deferredChunkGenWriteCount > 0) {
            ad.flushDeferredChunkGenWritesForChunk(sl, chunk, false);
        }
        if (!ad.newlyPromotedChunks.remove(chunk)) {
            return;
        }
        if (ad.serverLevelLoading) {
            ad.enqueuePendingChunkGen(ad.pendingSpawnChunkGen, chunk);
        } else if (!ad.runChunkGen(sl, chunk, false)) {
            ad.enqueuePendingChunkGen(ad.deferredChunkGen, chunk);
        }
    }

    public static void onLevelChunkSetLoaded(LevelChunk chunk, boolean loaded) {
        Mc264Adapter ad = active;
        if (ad == null || chunk == null || chunk.isEmpty()) {
            return;
        }
        EntityMoves.onChunkSetLoaded(chunk);
        if (!loaded && ad.hasTrackedChunkGen && chunk.getLevel() instanceof ServerLevel sl) {
            MinecraftServer srv = sl.getServer();
            if (srv != null && Thread.currentThread() == srv.getRunningThread()) {
                ad.newlyPromotedChunks.remove(chunk);
                if (!ad.pendingSpawnChunkGen.isEmpty()) {
                    ad.pendingSpawnChunkGen.remove(chunk);
                }
                if (!ad.deferredChunkGen.isEmpty() && ad.deferredChunkGen.remove(chunk)) {
                    if (!ad.runChunkGen(sl, chunk, false) && !ad.warnedDeferredChunkGenDropped) {
                        ad.warnedDeferredChunkGenDropped = true;
                        ChunkPos cp = chunk.getPos();
                        ad.runtime.diagnostics().warn(
                            "CHUNK_GEN_DROPPED",
                            "Dropped deferred HOOK_CHUNK_GEN chunk (" + cp.x() + ", " + cp.z()
                                + ") on unload because dispatch could not run (ingest ring full or re-entrant)"
                        );
                    }
                }
            }
        }
        boolean wantIngest = loaded
            ? ad.shouldEnqueueChunkIngest()
            : (ad.chunkIngestTouched || ad.runtime.isTerrainIngestActive());
        boolean wantHook = ad.runtime.isInitialized()
            && (ad.runtime.activeHooksMask() & (HostAbi.HOOK_CHUNK_LOAD | HostAbi.HOOK_CHUNK_UNLOAD)) != 0L;
        boolean wantPortTrack = !ad.runtime.isShutdown() && ad.runtime.backend().isBound();
        boolean wantPorts = loaded
            ? ad.shouldTrackContainerPorts()
            : (ad.portSync.hasPublished() || ad.runtime.isPortMirrorActive());
        boolean wantDeferredWrites = loaded && ad.hasTrackedChunkGen;
        if (!wantIngest && !wantHook && !wantPortTrack && !wantPorts && !wantDeferredWrites) {
            return;
        }
        Level level = chunk.getLevel();
        if (level == null) {
            return;
        }
        if (level.isClientSide()) {
            com.marrow.mc264.bloodstream.BloodstreamEngine bs = ad.bloodstream;
            if (bs != null) {
                ChunkPos cp = chunk.getPos();
                bs.onChunkDirty(cp.x(), cp.z());
            }
            return;
        }
        ChunkPos pos = chunk.getPos();
        int dim = dimensionId(level);
        if (wantPortTrack) {
            if (loaded) {
                ad.portSync.onChunkLoaded(dim, pos.x(), pos.z());
                ad.serverSignSync.onChunkLoaded(dim, pos.x(), pos.z());
                if (ad.shouldTrackServerSigns()) {
                    ad.enqueueChunkSigns(ad.serverSignSync, dim, chunk);
                }
            } else {
                ad.portSync.onChunkUnloaded(dim, pos.x(), pos.z());
                ad.serverSignSync.onChunkUnloaded(dim, pos.x(), pos.z());
            }
        }
        if (wantPorts) {
            if (loaded) {
                ad.enqueueChunkContainers(dim, chunk);
            } else {
                ad.enqueueCrossChunkChestPartners(dim, chunk, pos.x(), pos.z());
            }
        }
        if (wantIngest) {
            if (loaded) {
                ad.chunkIngestTouched = true;
                if (!ad.chunkIngestQueue.enqueueColumnLoad(
                    dim, pos.x(), pos.z(), chunk.getMinSectionY(), chunk.getMaxSectionY()
                )) {
                    ad.warnIfChunkQueueOverflowed();
                }
            } else {
                boolean canFlush = !ad.serverStopping
                    && ad.runtime.isWorldReadActive()
                    && ad.chunkIngestQueue.hasPendingColumnSections(dim, pos.x(), pos.z())
                    && level instanceof ServerLevel sl
                    && sl.getServer() != null
                    && Thread.currentThread() == sl.getServer().getRunningThread();
                OffHeapRegion ring = canFlush ? ad.chunkIngestRingForDrain(true) : null;
                if (ring != null) {
                    ad.chunkIngestQueue.flushAndUnloadColumn(
                        ring, dim, pos.x(), pos.z(), chunk.getMinSectionY(), chunk.getMaxSectionY(),
                        (r, d, sx, sy, sz, gen, pe, extra) ->
                            ad.writeChunkSection(r, level, chunk, d, sx, sy, sz, gen, pe, extra)
                    );
                } else {
                    ad.chunkIngestQueue.enqueueColumnUnload(dim, pos.x(), pos.z());
                }
                ad.warnIfChunkQueueOverflowed();
            }
        }
        if (wantDeferredWrites && level instanceof ServerLevel sl) {
            MinecraftServer srv = sl.getServer();
            if (srv != null && Thread.currentThread() == srv.getRunningThread()
                && ad.deferredChunkGenWriteCount > 0) {
                ad.flushDeferredChunkGenWritesForChunk(sl, chunk, false);
            }
        }
        if (wantHook) {
            ad.runtime.onChunkLoadEvent(dim, pos.x(), pos.z(), loaded);
        }
    }

    public static void onLevelChunkBlockChanged(LevelChunk chunk, BlockPos pos) {
        Mc264Adapter ad = active;
        if (ad == null || chunk == null || pos == null || chunk.isEmpty()) {
            return;
        }
        boolean wantIngest = ad.shouldEnqueueChunkIngest();
        boolean trackPorts = ad.shouldTrackContainerPorts();
        boolean wantPorts = trackPorts || ad.portSync.hasPublished();
        com.marrow.mc264.bloodstream.BloodstreamEngine bs = ad.bloodstream;
        if (!wantIngest && !wantPorts && bs == null) {
            return;
        }
        Level level = chunk.getLevel();
        if (level == null) {
            return;
        }
        boolean clientSide = level.isClientSide();
        if (clientSide) {
            if (bs != null) {
                bs.onBlockDirty(pos.getX(), pos.getY(), pos.getZ());
            }
            if (!wantIngest || !ad.isClientChunkOwner()) {
                return;
            }
        } else if (!wantIngest && !wantPorts) {
            return;
        }
        int dim = dimensionId(level);
        int bx = pos.getX();
        int by = pos.getY();
        int bz = pos.getZ();
        BlockState st = null;
        boolean readState = false;
        if (!clientSide && wantPorts) {
            st = chunk.getBlockState(pos);
            readState = true;
            Block block = st != null ? st.getBlock() : null;
            if (block instanceof ChestBlock) {
                // Catches single <-> double chest merges/splits where TYPE changes without setBlockEntity.
                if (trackPorts) {
                    ad.markContainerPortDirty(dim, pos, st);
                }
            } else if (isVanillaWorldlyContainerHolder(block)) {
                if (trackPorts) {
                    ad.markDirtyChecked(dim, WorldEventGate.packBlockPos(bx, by, bz));
                }
            } else if (st == null || !st.hasBlockEntity()) {
                long pos64 = WorldEventGate.packBlockPos(bx, by, bz);
                if (ad.portSync.isPublished(dim, pos64)) {
                    ad.portSync.markRemoved(dim, pos64);
                }
            }
        }
        if (!clientSide && ad.serverSignSync.hasPublished() && ad.serverSignSync.isPublished(dim, bx, by, bz)) {
            if (!readState) {
                st = chunk.getBlockState(pos);
                readState = true;
            }
            if (st == null || !st.hasBlockEntity()) {
                ad.serverSignSync.markRemoved(dim, bx, by, bz);
            }
        } else if (clientSide && ad.clientSignSync.hasPublished() && ad.clientSignSync.isPublished(dim, bx, by, bz)) {
            if (!readState) {
                st = chunk.getBlockState(pos);
                readState = true;
            }
            if (st == null || !st.hasBlockEntity()) {
                ad.clientSignSync.markRemoved(dim, bx, by, bz);
            }
        }
        if (!wantIngest) {
            return;
        }
        ad.chunkIngestTouched = true;
        ad.chunkIngestQueue.enqueueSection(dim, bx >> 4, by >> 4, bz >> 4, true);
        ad.warnIfChunkQueueOverflowed();
        if (ad.runtime.isWorldReadActive()) {
            if (!readState) {
                st = chunk.getBlockState(pos);
            }
            int stateId = (st == null || st.isAir()) ? 0 : Math.max(0, Block.getId(st));
            ad.runtime.recordBlockChange(dim, bx, by, bz, stateId);
        }
    }

    /** Hook target after {@code LevelChunk.setBlockEntity} stores a block entity in the chunk map. */
    public static void onLevelChunkSetBlockEntity(LevelChunk chunk, BlockEntity be) {
        Mc264Adapter ad = active;
        if (ad == null || chunk == null || be == null || chunk.isEmpty()) {
            return;
        }
        boolean trackPorts = ad.shouldTrackContainerPorts();
        boolean wantPorts = trackPorts || ad.portSync.hasPublished();
        boolean wantSigns = ad.runtime.isWorldReadActive()
            || ad.serverSignSync.hasPublished()
            || ad.clientSignSync.hasPublished();
        if (!wantPorts && !wantSigns) {
            return;
        }
        Level level = chunk.getLevel();
        if (level == null) {
            return;
        }
        BlockPos pos = be.getBlockPos();
        if (pos == null) {
            return;
        }
        int dim = dimensionId(level);
        int bx = pos.getX();
        int by = pos.getY();
        int bz = pos.getZ();
        if (level.isClientSide()) {
            if (wantSigns && ad.isClientChunkOwner()) {
                if (be instanceof SignBlockEntity) {
                    if (ad.shouldTrackClientSigns()) {
                        ad.markSignDirtyChecked(ad.clientSignSync, dim, bx, by, bz);
                    }
                } else if (ad.clientSignSync.hasPublished() && ad.clientSignSync.isPublished(dim, bx, by, bz)) {
                    ad.clientSignSync.markRemoved(dim, bx, by, bz);
                }
            }
            return;
        }
        if (wantSigns) {
            if (be instanceof SignBlockEntity) {
                if (ad.shouldTrackServerSigns()) {
                    ad.markSignDirtyChecked(ad.serverSignSync, dim, bx, by, bz);
                }
            } else if (ad.serverSignSync.hasPublished() && ad.serverSignSync.isPublished(dim, bx, by, bz)) {
                ad.serverSignSync.markRemoved(dim, bx, by, bz);
            }
        }
        if (!wantPorts) {
            return;
        }
        if (be instanceof Container) {
            if (trackPorts) {
                ad.markContainerPortDirty(dim, pos, be.getBlockState());
            }
        } else {
            long pos64 = WorldEventGate.packBlockPos(bx, by, bz);
            if (ad.portSync.isPublished(dim, pos64)) {
                ad.portSync.markRemoved(dim, pos64);
            }
        }
    }

    /** Hook target at the tail of {@code LevelChunk.removeBlockEntity}. */
    public static void onLevelChunkRemoveBlockEntity(LevelChunk chunk, BlockPos pos) {
        Mc264Adapter ad = active;
        if (ad == null || chunk == null || pos == null || chunk.isEmpty()) {
            return;
        }
        boolean wantPorts = ad.portSync.hasPublished() || ad.portSync.hasPending();
        boolean wantServerSigns = ad.serverSignSync.hasPublished() || ad.serverSignSync.hasPending();
        boolean wantClientSigns = ad.clientSignSync.hasPublished() || ad.clientSignSync.hasPending();
        if (!wantPorts && !wantServerSigns && !wantClientSigns) {
            return;
        }
        Level level = chunk.getLevel();
        if (level == null) {
            return;
        }
        int dim = dimensionId(level);
        int bx = pos.getX();
        int by = pos.getY();
        int bz = pos.getZ();
        if (level.isClientSide()) {
            if (wantClientSigns && ad.isClientChunkOwner()) {
                ad.clientSignSync.markRemoved(dim, bx, by, bz);
            }
            return;
        }
        if (wantServerSigns) {
            ad.serverSignSync.markRemoved(dim, bx, by, bz);
        }
        if (!wantPorts) {
            return;
        }
        long pos64 = WorldEventGate.packBlockPos(bx, by, bz);
        boolean wasPublished = ad.portSync.isPublished(dim, pos64);
        ad.portSync.markRemoved(dim, pos64);
        if (wasPublished && ad.shouldTrackContainerPorts()) {
            // Re-sync any adjacent published container in case one half of a double chest was broken.
            long n0 = WorldEventGate.packBlockPos(bx + 1, by, bz);
            long n1 = WorldEventGate.packBlockPos(bx - 1, by, bz);
            long n2 = WorldEventGate.packBlockPos(bx, by, bz + 1);
            long n3 = WorldEventGate.packBlockPos(bx, by, bz - 1);
            if (ad.portSync.isPublished(dim, n0)) ad.markDirtyChecked(dim, n0);
            if (ad.portSync.isPublished(dim, n1)) ad.markDirtyChecked(dim, n1);
            if (ad.portSync.isPublished(dim, n2)) ad.markDirtyChecked(dim, n2);
            if (ad.portSync.isPublished(dim, n3)) ad.markDirtyChecked(dim, n3);
        }
    }

    /** Hook target at the tail of {@code LevelChunk.clearAllBlockEntities}. */
    public static void onLevelChunkClearBlockEntities(LevelChunk chunk) {
        Mc264Adapter ad = active;
        if (ad == null || chunk == null || chunk.isEmpty()) {
            return;
        }
        boolean wantServer = ad.serverSignSync.hasPublished() || ad.serverSignSync.hasPending();
        boolean wantClient = ad.clientSignSync.hasPublished() || ad.clientSignSync.hasPending();
        if (!wantServer && !wantClient) {
            return;
        }
        Level level = chunk.getLevel();
        if (level == null) {
            return;
        }
        ChunkPos cp = chunk.getPos();
        int dim = dimensionId(level);
        if (level.isClientSide()) {
            if (wantClient && ad.isClientChunkOwner()) {
                ad.clientSignSync.onChunkBlockEntitiesCleared(dim, cp.x(), cp.z());
            }
        } else if (wantServer) {
            ad.serverSignSync.onChunkBlockEntitiesCleared(dim, cp.x(), cp.z());
        }
    }

    /** Hook target at the tail of {@code BlockEntity.loadWithComponents(ValueInput)}. */
    public static void onBlockEntityLoaded(BlockEntity be) {
        if (be == null || be.isRemoved()) {
            return;
        }
        if (be instanceof Container container) {
            onContainerBlockEntityChanged(container);
        }
        if (!(be instanceof SignBlockEntity)) {
            return;
        }
        Mc264Adapter ad = active;
        if (ad == null || !ad.runtime.isWorldReadActive()) {
            return;
        }
        Level level = be.getLevel();
        BlockPos pos = be.getBlockPos();
        if (level == null || pos == null) {
            return;
        }
        int dim = dimensionId(level);
        if (level.isClientSide()) {
            if (ad.shouldTrackClientSigns()) {
                ad.markSignDirtyChecked(ad.clientSignSync, dim, pos.getX(), pos.getY(), pos.getZ());
            }
        } else if (ad.shouldTrackServerSigns()) {
            ad.markSignDirtyChecked(ad.serverSignSync, dim, pos.getX(), pos.getY(), pos.getZ());
        }
    }

    /**
     * Hook target at the tail of vanilla {@link Container} block-entity slot mutators that can skip
     * {@code BlockEntity.setChanged()} (such as {@code AbstractFurnaceBlockEntity.setItem} for fuel,
     * output, or same-item input count changes, {@code HopperBlockEntity},
     * {@code ChiseledBookShelfBlockEntity}, {@code DecoratedPotBlockEntity},
     * {@code JukeboxBlockEntity}, {@code DispenserBlockEntity.insertItem}, and no-update/clear
     * methods on {@code BaseContainerBlockEntity} and {@code ListBackedContainer}).
     *
     * <p>Marks only Marrow's container port mirror dirty without calling vanilla
     * {@code BlockEntity.setChanged()}, preserving vanilla chunk-dirty and comparator semantics.
     */
    public static void onContainerBlockEntityChanged(Container container) {
        Mc264Adapter ad = active;
        if (ad == null || !ad.shouldTrackContainerPorts()) {
            return;
        }
        if (!(container instanceof BlockEntity be) || be.isRemoved()) {
            return;
        }
        Level level = be.getLevel();
        if (level == null || level.isClientSide() || !(level instanceof ServerLevel sl)) {
            return;
        }
        BlockPos pos = be.getBlockPos();
        if (pos == null) {
            return;
        }
        ad.markContainerPortDirty(dimensionId(sl), pos, be.getBlockState());
    }

    /** Hook target at the tail of {@code BlockEntity.setChanged(Level, BlockPos, BlockState)}. */
    public static void onBlockEntityChanged(Level level, BlockPos pos, BlockState state) {
        Mc264Adapter ad = active;
        if (ad == null || level == null || pos == null) {
            return;
        }
        boolean trackPorts = ad.shouldTrackContainerPorts();
        boolean trackSigns = ad.runtime.isWorldReadActive();
        if (!trackPorts && !trackSigns) {
            return;
        }
        int bx = pos.getX();
        int by = pos.getY();
        int bz = pos.getZ();
        if (level.isClientSide()) {
            if (!trackSigns || !ad.shouldTrackClientSigns()) {
                return;
            }
            int dim = dimensionId(level);
            LevelChunk chunk = level.getChunkSource().getChunkNow(bx >> 4, bz >> 4);
            if (chunk == null || chunk.isEmpty()) {
                if (ad.clientSignSync.isPublished(dim, bx, by, bz)) {
                    ad.markSignDirtyChecked(ad.clientSignSync, dim, bx, by, bz);
                }
                return;
            }
            BlockEntity be = chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK);
            if (be instanceof SignBlockEntity || ad.clientSignSync.isPublished(dim, bx, by, bz)) {
                ad.markSignDirtyChecked(ad.clientSignSync, dim, bx, by, bz);
            }
            return;
        }
        if (!(level instanceof ServerLevel sl)) {
            return;
        }
        boolean wantServerSigns = trackSigns && ad.shouldTrackServerSigns();
        if (!trackPorts && !wantServerSigns) {
            return;
        }
        int dim = dimensionId(sl);
        long pos64 = WorldEventGate.packBlockPos(bx, by, bz);
        LevelChunk chunk = sl.getChunkSource().getChunkNow(bx >> 4, bz >> 4);
        if (chunk == null || chunk.isEmpty()) {
            if (trackPorts && ad.portSync.isPublished(dim, pos64)) {
                ad.markContainerPortDirty(dim, pos, state);
            }
            if (wantServerSigns && ad.serverSignSync.isPublished(dim, bx, by, bz)) {
                ad.markSignDirtyChecked(ad.serverSignSync, dim, bx, by, bz);
            }
            return;
        }
        BlockEntity be = chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK);
        if (trackPorts && (be instanceof Container || ad.portSync.isPublished(dim, pos64))) {
            ad.markContainerPortDirty(dim, pos, state != null ? state : (be != null ? be.getBlockState() : null));
        }
        if (wantServerSigns && (be instanceof SignBlockEntity || ad.serverSignSync.isPublished(dim, bx, by, bz))) {
            ad.markSignDirtyChecked(ad.serverSignSync, dim, bx, by, bz);
        }
    }

    public static void onServerLightUpdate(ServerChunkCache cache, SectionPos pos) {
        Mc264Adapter ad = active;
        if (ad == null || cache == null || pos == null || !ad.shouldEnqueueChunkIngest()) {
            return;
        }
        Level level = cache.getLevel();
        if (level == null) {
            return;
        }
        ad.chunkIngestTouched = true;
        ad.chunkIngestQueue.enqueueSection(
            dimensionId(level), pos.x(), pos.y(), pos.z(), false, ChunkIngestQueue.REASON_LIGHT
        );
        ad.warnIfChunkQueueOverflowed();
    }

    public static void onServerBiomesChanged(List<? extends ChunkAccess> chunks) {
        Mc264Adapter ad = active;
        if (ad == null || chunks == null || chunks.isEmpty() || !ad.shouldEnqueueChunkIngest()) {
            return;
        }
        for (ChunkAccess ca : chunks) {
            if (ca instanceof LevelChunk lc && !lc.isEmpty()) {
                Level level = lc.getLevel();
                if (level != null && !level.isClientSide()) {
                    ChunkPos pos = lc.getPos();
                    ad.chunkIngestTouched = true;
                    ad.chunkIngestQueue.enqueueColumnBiomes(
                        dimensionId(level), pos.x(), pos.z(), lc.getMinSectionY(), lc.getMaxSectionY()
                    );
                }
            }
        }
        ad.warnIfChunkQueueOverflowed();
    }

    public static void onClientLevelChanged(Minecraft mc, ClientLevel newLevel) {
        Mc264Adapter ad = active;
        if (ad == null || mc == null) {
            return;
        }
        ad.client = mc;
        ClientLevel prev = ad.lastClientLevel;
        ad.lastClientLevel = newLevel;
        if (newLevel != prev) {
            ad.syncClientSessionState(mc, newLevel != null);
            if (newLevel == null) {
                ad.drawerCursorOwned = false;
            } else {
                ad.syncCursorGrab(mc, 0);
            }
            if (ad.lightPass != null) {
                ad.lightPass.clearLevel();
            }
            Mc264Atmosphere atmo = ad.atmosphere;
            if (atmo != null) {
                atmo.reset(ad.client);
            }
            Mc264LodRenderer lod = ad.lodRenderer;
            if (lod != null) {
                lod.onWorldChanged(ad.runtime);
            }
            if (newLevel != null) {
                ad.syncLodBeforeHooks();
            }
            if (ad.clientRecipes != null) {
                ad.clientRecipes.clear(ad.runtime);
            }
            ad.clientSenses.clear();
            ad.lastTagsClientLevel = null;
            ad.lastToolsClientLevel = null;
            if (ad.server == null) {
                ad.clearPatchMetaCache();
            }
            com.marrow.mc264.bloodstream.BloodstreamEngine bs = ad.bloodstream;
            if (bs != null) {
                bs.onLevelChanged();
            }
            Mc264BlockAppearance.onClientLevelChanged(ad, newLevel);
        }
        if (newLevel == null) {
            if (ad.clientRecipes != null) {
                ad.clientRecipes.clear(ad.runtime);
            }
            if (ad.server == null) {
                ad.clearDynamicRegistryIds();
            }
            ad.clientItemDetails.resetLocal();
            ad.clientEntityExtras.resetLocal();
            ad.menuItemDetails.onClosedOrInactive(ad.runtime);
            boolean hadClientMeta = ad.clientWorldMetaWasActive || ad.lastClientWorldInfoSet
                || ad.clientSignSync.hasPublished() || ad.clientSignSync.hasPending();
            ad.resetClientWorldMetaLocal();
            ad.resetClientBlockAcksAndPublish(null);
            ad.worldIdentity.onClientDisconnect(ad.runtime, ad.server != null);
            if (ad.isClientChunkOwner()
                && (prev != null
                    || hadClientMeta
                    || ad.chunkIngestQueue.emittedColumnCount() > 0
                    || ad.chunkIngestQueue.pendingUnloadCount() > 0)) {
                ad.resetHudMirrorLocal();
                Mc264ScreenText.reset();
                ad.lastMenuInstance = null;
                ad.runtime.onDisconnect();
                ad.chunkIngestQueue.unloadAllTracked();
                ad.drainChunkUnloadsOnly();
            }
        } else if (newLevel != prev) {
            if (!mc.isLocalServer() && !mc.hasSingleplayerServer() && ad.server == null
                && ad.runtime.isInitialized()) {
                ad.publishStaticRegistryIdsIfNeeded();
                Level dynLvl = asLevel(newLevel);
                if (dynLvl != null) {
                    ad.publishDynamicRegistryIdsIfNeeded(dynLvl.registryAccess(), false);
                }
            }
            ad.resetClientWorldMetaLocal();
            if (ad.isClientChunkOwner()) {
                ad.clientEntityExtras.requestResync();
                ad.runtime.clearBlockChangeMirror();
                ad.runtime.clearWorldMetaMirror();
                ad.clientBlockAcks.observeLevel(newLevel);
                ad.clientBlockAcks.markUnpublished();
                ad.chunkIngestQueue.unloadAllTracked();
                ad.drainChunkUnloadsOnly();
            } else {
                ad.resetClientBlockAcksAndPublish(newLevel);
            }
        }
    }

    public static void onClientChunkLoaded(ClientLevel level, ChunkPos pos) {
        Mc264Adapter ad = active;
        if (ad == null || level == null || pos == null) {
            return;
        }
        com.marrow.mc264.bloodstream.BloodstreamEngine bs = ad.bloodstream;
        if (bs != null) {
            bs.onChunkDirty(pos.x(), pos.z());
        }
        if (!ad.isClientChunkOwner()) {
            return;
        }
        Level commonLevel = asLevel(level);
        int dim = dimensionId(commonLevel);
        if (!ad.runtime.isShutdown() && ad.runtime.backend().isBound()) {
            ad.clientSignSync.onChunkLoaded(dim, pos.x(), pos.z());
            if (ad.runtime.isWorldReadActive()) {
                LevelChunk loadedChunk = commonLevel.getChunkSource().getChunkNow(pos.x(), pos.z());
                if (loadedChunk != null && !loadedChunk.isEmpty()) {
                    ad.enqueueChunkSigns(ad.clientSignSync, dim, loadedChunk);
                }
            }
        }
        if (!ad.shouldEnqueueChunkIngest()) {
            return;
        }
        ad.chunkIngestTouched = true;
        if (!ad.chunkIngestQueue.enqueueColumnLoad(
            dim, pos.x(), pos.z(), level.getMinSectionY(), level.getMaxSectionY()
        )) {
            ad.warnIfChunkQueueOverflowed();
        }
    }

    public static void onClientChunkUnloaded(ClientLevel level, LevelChunk chunk) {
        Mc264Adapter ad = active;
        if (ad == null || level == null || chunk == null || chunk.isEmpty()) {
            return;
        }
        com.marrow.mc264.bloodstream.BloodstreamEngine bs = ad.bloodstream;
        if (bs != null) {
            ChunkPos cp = chunk.getPos();
            bs.onChunkDirty(cp.x(), cp.z());
        }
        if (!ad.isClientChunkOwner()) {
            return;
        }
        ChunkPos pos = chunk.getPos();
        int dim = dimensionId(asLevel(level));
        if (!ad.runtime.isShutdown() && ad.runtime.backend().isBound()) {
            ad.clientSignSync.onChunkUnloaded(dim, pos.x(), pos.z());
        }
        if (!ad.chunkIngestTouched && !ad.runtime.isTerrainIngestActive()) {
            return;
        }
        boolean canFlush = ad.lastClientLevel == level
            && ad.runtime.isWorldReadActive()
            && ad.chunkIngestQueue.hasPendingColumnSections(dim, pos.x(), pos.z());
        OffHeapRegion ring = canFlush ? ad.chunkIngestRingForDrain(true) : null;
        if (ring != null) {
            Level commonLevel = asLevel(level);
            ad.chunkIngestQueue.flushAndUnloadColumn(
                ring, dim, pos.x(), pos.z(), chunk.getMinSectionY(), chunk.getMaxSectionY(),
                (r, d, sx, sy, sz, gen, pe, extra) ->
                    ad.writeChunkSection(r, commonLevel, chunk, d, sx, sy, sz, gen, pe, extra)
            );
        } else {
            ad.chunkIngestQueue.enqueueColumnUnload(dim, pos.x(), pos.z());
        }
        ad.warnIfChunkQueueOverflowed();
    }

    public static void onClientLightUpdate(ClientChunkCache cache, SectionPos pos) {
        Mc264Adapter ad = active;
        if (ad == null || cache == null || pos == null || !ad.shouldEnqueueChunkIngest() || !ad.isClientChunkOwner()) {
            return;
        }
        if (cache.getLevel() instanceof ClientLevel level) {
            ad.chunkIngestTouched = true;
            ad.chunkIngestQueue.enqueueSection(
                dimensionId(asLevel(level)), pos.x(), pos.y(), pos.z(), false, ChunkIngestQueue.REASON_LIGHT
            );
            ad.warnIfChunkQueueOverflowed();
        }
    }

    /** Queues a biome-only refresh after {@code ClientChunkCache.replaceBiomes(int, int, FriendlyByteBuf)}. */
    public static void onClientBiomesReplaced(ClientChunkCache cache, int cx, int cz) {
        Mc264Adapter ad = active;
        if (ad == null || cache == null || !ad.shouldEnqueueChunkIngest() || !ad.isClientChunkOwner()) {
            return;
        }
        if (cache.getLevel() instanceof ClientLevel level) {
            Level commonLevel = asLevel(level);
            LevelChunk chunk = commonLevel.getChunkSource().getChunkNow(cx, cz);
            if (chunk == null || chunk.isEmpty()) {
                return;
            }
            ad.chunkIngestTouched = true;
            ad.chunkIngestQueue.enqueueColumnBiomes(
                dimensionId(commonLevel), cx, cz, chunk.getMinSectionY(), chunk.getMaxSectionY()
            );
            ad.warnIfChunkQueueOverflowed();
        }
    }

    public static void onClientViewChanged(ClientChunkCache cache) {
        Mc264Adapter ad = active;
        if (ad == null || cache == null
            || (!ad.chunkIngestTouched && !ad.runtime.isTerrainIngestActive())
            || !ad.isClientChunkOwner()) {
            return;
        }
        if (cache.getLevel() instanceof ClientLevel level) {
            ad.chunkIngestQueue.pruneColumns(dimensionId(asLevel(level)), cache::hasChunk);
            ad.warnIfChunkQueueOverflowed();
        }
    }

    private OffHeapRegion chunkIngestRingForDrain(boolean allocate) {
        if (!runtime.isInitialized() || runtime.isShutdown() || !runtime.backend().isBound()) {
            return null;
        }
        return allocate ? runtime.chunkIngestRing() : runtime.chunkIngestRingIfAllocated();
    }

    private void drainChunkUnloadsOnly() {
        if (chunkIngestQueue.pendingUnloadCount() == 0) {
            return;
        }
        OffHeapRegion ring = chunkIngestRingForDrain(false);
        if (ring == null) {
            return;
        }
        chunkIngestQueue.drainUnloadsOnly(ring, ChunkIngestQueue.DEFAULT_MAX_UNLOADS_PER_DRAIN);
    }

    private void warnIfChunkMirrorBudgetHit() {
        long evicted = chunkIngestQueue.evictedColumns();
        long deferred = chunkIngestQueue.deferredEvents();
        long total = evicted + deferred;
        long prev = this.lastWarnedMirrorBudgetEvents;
        if (total > 0L && (prev == 0L || total - prev >= CHUNK_MIRROR_WARN_COLUMN_INTERVAL)) {
            this.lastWarnedMirrorBudgetEvents = total;
            String msg = "Chunk mirror reached its "
                + ChunkIngestQueue.DEFAULT_MAX_MIRROR_SECTIONS
                + "-section budget (resident=" + chunkIngestQueue.emittedSectionCount()
                + ", evictedColumns=" + evicted
                + ", deferredColumns=" + chunkIngestQueue.deferredColumnCount()
                + "); farthest columns are held and re-sent when room opens or a player returns";
            runtime.diagnostics().warn("CHUNK_MIRROR_FULL", msg);
        }
    }

    private void enqueueServerChunkForIngest(int dim, LevelChunk chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        ChunkPos pos = chunk.getPos();
        chunkIngestTouched = true;
        if (!chunkIngestQueue.enqueueColumnLoad(
            dim, pos.x(), pos.z(), chunk.getMinSectionY(), chunk.getMaxSectionY()
        )) {
            warnIfChunkQueueOverflowed();
        }
    }

    private void scanLoadedServerChunksForIngest(MinecraftServer srv) {
        for (PortMirrorContainer.SyncTracker.ChunkKey ck : portSync.snapshotLoadedChunks()) {
            ServerLevel lvl = levelForDim(ck.dim());
            if (lvl == null) {
                continue;
            }
            enqueueServerChunkForIngest(ck.dim(), lvl.getChunkSource().getChunkNow(ck.cx(), ck.cz()));
        }
        for (ServerLevel lvl : srv.getAllLevels()) {
            if (lvl == null) {
                continue;
            }
            int dim = dimensionId(lvl);
            ServerChunkCache source = lvl.getChunkSource();
            source.chunkMap.forEachReadyToSendChunk(chunk -> enqueueServerChunkForIngest(dim, chunk));
            source.chunkMap.forEachBlockTickingChunk(chunk -> enqueueServerChunkForIngest(dim, chunk));
        }
    }

    private void drainServerChunkIngest(MinecraftServer srv) {
        if (srv == null) {
            return;
        }
        boolean activeNow = runtime.isTerrainIngestActive();
        if (!activeNow) {
            serverTerrainIngestWasActive = false;
            if (!chunkIngestTouched || !runtime.isInitialized()) {
                return;
            }
            if (runtime.chunkIngestRingIfAllocated() == null) {
                chunkIngestQueue.reset();
                chunkIngestTouched = false;
            } else {
                drainChunkUnloadsOnly();
            }
            return;
        }
        if (!serverTerrainIngestWasActive && serverWorldLoaded) {
            serverTerrainIngestWasActive = true;
            scanLoadedServerChunksForIngest(srv);
        }
        if (chunkIngestQueue.isIdle() && chunkIngestQueue.deferredColumnCount() == 0) {
            return;
        }
        OffHeapRegion ring = chunkIngestRingForDrain(true);
        if (ring == null) {
            return;
        }
        List<ChunkIngestQueue.Anchor> anchors = List.of();
        if (chunkIngestQueue.needsAnchors()) {
            List<ServerPlayer> players = srv.getPlayerList().getPlayers();
            if (!players.isEmpty()) {
                java.util.ArrayList<ChunkIngestQueue.Anchor> list = new java.util.ArrayList<>(players.size());
                for (ServerPlayer p : players) {
                    if (p != null && p.level() != null) {
                        BlockPos bp = p.blockPosition();
                        list.add(new ChunkIngestQueue.Anchor(dimensionId(p.level()), bp.getX() >> 4, bp.getZ() >> 4));
                    }
                }
                anchors = list;
            }
        }
        chunkIngestQueue.drainFlagged(
            ring,
            ChunkIngestQueue.DEFAULT_MAX_UNLOADS_PER_DRAIN,
            ChunkIngestQueue.DEFAULT_MAX_SECTIONS_PER_DRAIN,
            anchors,
            (r, dim, sx, sy, sz, gen, playerEdit, extraFlags) -> {
                ServerLevel level = levelForDim(dim);
                if (level == null) {
                    return ChunkIngestQueue.WriteOutcome.SKIP;
                }
                return writeLevelSection(r, level, dim, sx, sy, sz, gen, playerEdit, extraFlags);
            }
        );
        warnIfChunkMirrorBudgetHit();
    }

    private void drainClientChunkIngest(Level level) {
        if (level == null || (!chunkIngestTouched && !runtime.isTerrainIngestActive())) {
            return;
        }
        if (!runtime.isTerrainIngestActive()) {
            if (!runtime.isInitialized()) {
                return;
            }
            if (runtime.chunkIngestRingIfAllocated() == null) {
                chunkIngestQueue.reset();
                chunkIngestTouched = false;
            } else {
                drainChunkUnloadsOnly();
            }
            return;
        }
        if (chunkIngestQueue.isIdle() && chunkIngestQueue.deferredColumnCount() == 0) {
            return;
        }
        OffHeapRegion ring = chunkIngestRingForDrain(true);
        if (ring == null) {
            return;
        }
        int activeDim = dimensionId(level);
        List<ChunkIngestQueue.Anchor> anchors = List.of();
        Minecraft mc = this.client;
        if (chunkIngestQueue.needsAnchors() && mc != null && mc.player != null) {
            BlockPos bp = mc.player.blockPosition();
            anchors = List.of(new ChunkIngestQueue.Anchor(activeDim, bp.getX() >> 4, bp.getZ() >> 4));
        }
        chunkIngestQueue.drainFlagged(
            ring,
            ChunkIngestQueue.DEFAULT_MAX_UNLOADS_PER_DRAIN,
            ChunkIngestQueue.DEFAULT_MAX_SECTIONS_PER_DRAIN,
            anchors,
            (r, dim, sx, sy, sz, gen, playerEdit, extraFlags) -> {
                if (dim != activeDim) {
                    return ChunkIngestQueue.WriteOutcome.SKIP;
                }
                return writeLevelSection(r, level, dim, sx, sy, sz, gen, playerEdit, extraFlags);
            }
        );
        warnIfChunkMirrorBudgetHit();
    }

    private ChunkIngestQueue.WriteOutcome writeLevelSection(
        OffHeapRegion ring,
        Level level,
        int dim,
        int sx,
        int sy,
        int sz,
        int generation,
        boolean playerEdit,
        int extraFlags
    ) {
        LevelChunk chunk = level.getChunkSource().getChunkNow(sx, sz);
        return writeChunkSection(ring, level, chunk, dim, sx, sy, sz, generation, playerEdit, extraFlags);
    }

    private ChunkIngestQueue.WriteOutcome writeChunkSection(
        OffHeapRegion ring,
        Level level,
        LevelChunk chunk,
        int dim,
        int sx,
        int sy,
        int sz,
        int generation,
        boolean playerEdit,
        int extraFlags
    ) {
        if (chunk == null || chunk.isEmpty()) {
            return ChunkIngestQueue.WriteOutcome.SKIP;
        }
        int secIdx = chunk.getSectionIndexFromSectionY(sy);
        LevelChunkSection[] sections = chunk.getSections();
        if (secIdx < 0 || secIdx >= sections.length) {
            return ChunkIngestQueue.WriteOutcome.SKIP;
        }
        LevelChunkSection section = sections[secIdx];
        if (section == null) {
            return ChunkIngestQueue.WriteOutcome.SKIP;
        }

        // 1. Quart-cell biomes (4x4x4 in YZX order: (by << 4) | (bz << 2) | bx).
        int[] biomes = null;
        Registry<Biome> biomeReg = level.registryAccess().lookup(Registries.BIOME).orElse(null);
        if (biomeReg != null) {
            biomes = this.chunkBiomesScratch;
            int bi = 0;
            for (int by = 0; by < 4; by++) {
                for (int bz = 0; bz < 4; bz++) {
                    for (int bx = 0; bx < 4; bx++) {
                        Holder<Biome> holder = section.getBiome(bx, by, bz);
                        int id = (holder != null && holder.isBound()) ? biomeReg.getId(holder.value()) : -1;
                        biomes[bi++] = id >= 0 ? id : 0;
                    }
                }
            }
        }

        // 2. Sky and block light (2048-byte YZX nibble arrays, or uniform fill nibbles).
        LevelLightEngine lightEngine = level.getLightEngine();
        SectionPos sp = SectionPos.of(sx, sy, sz);
        int skyFill = 0;
        byte[] skyArr = null;
        if (level.dimensionType().hasSkyLight()) {
            LayerLightEventListener skyListener = lightEngine.getLayerListener(LightLayer.SKY);
            DataLayer skyLayer = skyListener.getDataLayerData(sp);
            if (skyLayer != null) {
                if (skyLayer.isDefinitelyHomogenous()) {
                    skyFill = skyLayer.get(0, 0, 0) & 0x0F;
                } else {
                    byte[] raw = skyLayer.getData();
                    int uni = ChunkIngestBridge.uniformNibble(raw, ChunkIngestBridge.LIGHT_ARRAY_BYTES);
                    if (uni >= 0) {
                        skyFill = uni;
                    } else {
                        skyArr = raw;
                    }
                }
            } else {
                // Match SkyLightSectionStorage: sections without a DataLayer inherit the bottom
                // (y = 0) slice of the nearest DataLayer above them, or 15 when none exists above.
                int maxLightSy = lightEngine.getMaxLightSection();
                DataLayer above = null;
                for (int uy = sy + 1; uy <= maxLightSy; uy++) {
                    DataLayer candidate = skyListener.getDataLayerData(SectionPos.of(sx, uy, sz));
                    if (candidate != null) {
                        above = candidate;
                        break;
                    }
                }
                if (above == null) {
                    skyFill = 15;
                } else if (above.isDefinitelyHomogenous()) {
                    skyFill = above.get(0, 0, 0) & 0x0F;
                } else {
                    byte[] aboveRaw = above.getData();
                    int uni = ChunkIngestBridge.uniformNibble(aboveRaw, DataLayer.LAYER_SIZE);
                    if (uni >= 0) {
                        skyFill = uni;
                    } else {
                        byte[] dst = this.chunkSkyScratch;
                        for (int y = 0; y < 16; y++) {
                            System.arraycopy(aboveRaw, 0, dst, y * DataLayer.LAYER_SIZE, DataLayer.LAYER_SIZE);
                        }
                        skyArr = dst;
                    }
                }
            }
        }

        int blockFill = 0;
        byte[] blockArr = null;
        DataLayer blockLayer = lightEngine.getLayerListener(LightLayer.BLOCK).getDataLayerData(sp);
        if (blockLayer != null) {
            if (blockLayer.isDefinitelyHomogenous()) {
                blockFill = blockLayer.get(0, 0, 0) & 0x0F;
            } else {
                byte[] raw = blockLayer.getData();
                int uni = ChunkIngestBridge.uniformNibble(raw, ChunkIngestBridge.LIGHT_ARRAY_BYTES);
                if (uni >= 0) {
                    blockFill = uni;
                } else {
                    blockArr = raw;
                }
            }
        }

        // 3. Block states (global u16 Block.getId, with all isAir() variants mapped to 0 so
        // cave_air and void_air never act as opaque blockers in WorldRead.raycast or sees_sky).
        boolean ok;
        if (section.hasOnlyAir()) {
            ok = chunkEncoder.writeUniformIfFits(
                ring, dim, sx, sy, sz, generation, playerEdit, 0,
                skyFill, blockFill, skyArr, blockArr, biomes, extraFlags
            );
        } else {
            PalettedContainer<BlockState> states = section.getStates();
            short[] dst = this.chunkStatesScratch;
            BlockState lastState = null;
            short lastId = 0;
            int idx = 0;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState st = states.get(x, y, z);
                        if (st != lastState) {
                            lastState = st;
                            if (st == null || st.isAir()) {
                                lastId = 0;
                            } else {
                                int rawId = Block.getId(st);
                                if (rawId < 0 || rawId > ChunkIngestBridge.MAX_U16) {
                                    if (!warnedChunkStateOverflow) {
                                        warnedChunkStateOverflow = true;
                                        runtime.diagnostics().warn(
                                            "CHUNK_STATE_ID_OVERFLOW",
                                            "BlockState ID " + rawId + " exceeds u16 ChunkIngestRing range; encoding as 0"
                                        );
                                    }
                                    lastId = 0;
                                } else {
                                    lastId = (short) rawId;
                                }
                            }
                        }
                        dst[idx++] = lastId;
                    }
                }
            }
            ok = chunkEncoder.encodeAndWriteIfFits(
                ring, dim, sx, sy, sz, generation, playerEdit, dst,
                skyFill, blockFill, skyArr, blockArr, biomes, extraFlags
            );
        }
        return ok ? ChunkIngestQueue.WriteOutcome.WRITTEN : ChunkIngestQueue.WriteOutcome.RING_FULL;
    }

    /**
     * Resolves vanilla and modded block IDs (and block-state properties) at {@code positions} in
     * {@code level} and publishes them into the agent's {@code GET /state} snapshot via
     * {@code agent.world_probe_json}.
     */
    public boolean publishWorldProbe(ServerLevel level, java.util.List<net.minecraft.core.BlockPos> positions) {
        return publishWorldProbeLevel(level, positions);
    }

    private boolean publishWorldProbeLevel(Level level, List<BlockPos> positions) {
        if (level == null || positions == null) {
            return false;
        }
        int limit = Math.min(positions.size(), HostCoreRuntime.MAX_AGENT_PROBE_BLOCKS);
        int dim = dimensionId(level);
        StringBuilder sb = new StringBuilder(64 + limit * 80);
        sb.append("{\"blocks\":[");
        for (int i = 0; i < limit; i++) {
            BlockPos p = positions.get(i);
            if (i > 0) {
                sb.append(',');
            }
            appendBlockProbeEntry(sb, dim, p, level.getBlockState(p));
        }
        sb.append("]}");
        boolean ok = runtime.publishWorldProbeJson(sb.toString());
        if (ok) {
            hadPublishedWorldProbe = true;
        }
        return ok;
    }

    private void syncServerWorldProbes() {
        List<HostCoreRuntime.ProbeBlockPos> probes = runtime.pollAgentProbeBlocks();
        if (probes == null) {
            return;
        }
        if (probes.isEmpty()) {
            if (hadPublishedWorldProbe && runtime.publishWorldProbeJson("")) {
                hadPublishedWorldProbe = false;
            }
            return;
        }
        StringBuilder sb = new StringBuilder(64 + probes.size() * 80);
        sb.append("{\"blocks\":[");
        boolean first = true;
        for (int i = 0; i < probes.size(); i++) {
            HostCoreRuntime.ProbeBlockPos p = probes.get(i);
            ServerLevel lvl = levelForDim(p.dim());
            if (lvl == null || !lvl.hasChunk(p.x() >> 4, p.z() >> 4)) {
                continue;
            }
            if (!first) {
                sb.append(',');
            }
            first = false;
            BlockPos bp = new BlockPos(p.x(), p.y(), p.z());
            appendBlockProbeEntry(sb, p.dim(), bp, lvl.getBlockState(bp));
        }
        sb.append("]}");
        if (runtime.publishWorldProbeJson(sb.toString())) {
            hadPublishedWorldProbe = true;
        }
    }

    private void syncClientWorldProbes(Level clientLevel) {
        List<HostCoreRuntime.ProbeBlockPos> probes = runtime.pollAgentProbeBlocks();
        if (probes == null) {
            return;
        }
        if (probes.isEmpty()) {
            if (hadPublishedWorldProbe && runtime.publishWorldProbeJson("")) {
                hadPublishedWorldProbe = false;
            }
            return;
        }
        int curDim = dimensionId(clientLevel);
        StringBuilder sb = new StringBuilder(64 + probes.size() * 80);
        sb.append("{\"blocks\":[");
        boolean first = true;
        for (int i = 0; i < probes.size(); i++) {
            HostCoreRuntime.ProbeBlockPos p = probes.get(i);
            if (p.dim() != curDim || !clientLevel.hasChunk(p.x() >> 4, p.z() >> 4)) {
                continue;
            }
            if (!first) {
                sb.append(',');
            }
            first = false;
            BlockPos bp = new BlockPos(p.x(), p.y(), p.z());
            appendBlockProbeEntry(sb, curDim, bp, clientLevel.getBlockState(bp));
        }
        sb.append("]}");
        if (runtime.publishWorldProbeJson(sb.toString())) {
            hadPublishedWorldProbe = true;
        }
    }

    private static final int MAX_WATCHED_REDSTONE = 4096;
    private static final int MAX_REDSTONE_ACTIONS_PER_TICK = 1024;
    private final Map<HostCoreRuntime.RedstonePos, Integer> watchedRedstone = new HashMap<>();
    private final byte[] redstoneActionScratch = new byte[HostCoreRuntime.REDSTONE_REC_BYTES];
    private boolean warnedNonMarrowRedstoneSet;
    private MinecraftServer lastTagsServer;
    private ClientLevel lastTagsClientLevel;
    private MinecraftServer lastToolsServer;
    private ClientLevel lastToolsClientLevel;
    private Object lastRecipesManager;
    private boolean clientVcatPublished;
    private final Object blockFactsPublishLock = new Object();
    private volatile int publishedBlockFactsStates = -1;
    private volatile int publishedBlockFactsMods = -1;
    private volatile boolean publishedBlockFactsFluidTags;
    private Mc264BlockFacts.MiningScratch serverMiningScratch;
    private Mc264BlockFacts.MiningScratch clientMiningScratch;

    private static <T> Map<Long, long[]> collectRegistryTags(Registry<T> reg) {
        Map<Long, long[]> out = new HashMap<>();
        if (reg == null) {
            return out;
        }
        reg.getTags().forEach((HolderSet.Named<T> named) -> {
            Identifier tagId = named.key().location();
            long tagHash = Xxh64.hash(tagId.toString());
            int sz = named.size();
            long[] members = new long[sz];
            int n = 0;
            for (int i = 0; i < sz; i++) {
                Holder<T> h = named.get(i);
                Optional<ResourceKey<T>> rk = h.unwrapKey();
                if (rk.isPresent()) {
                    members[n++] = Xxh64.hash(rk.get().identifier().toString());
                } else {
                    Identifier key = reg.getKey(h.value());
                    if (key != null) {
                        members[n++] = Xxh64.hash(key.toString());
                    }
                }
            }
            if (n < members.length) {
                members = java.util.Arrays.copyOf(members, n);
            }
            out.put(Long.valueOf(tagHash), members);
        });
        return out;
    }

    private boolean publishVanillaTagsFrom(RegistryAccess access) {
        Map<Long, long[]> blocks = collectRegistryTags(BuiltInRegistries.BLOCK);
        Map<Long, long[]> items = collectRegistryTags(BuiltInRegistries.ITEM);
        Map<Long, long[]> fluids = collectRegistryTags(BuiltInRegistries.FLUID);
        Map<Long, long[]> entities = collectRegistryTags(BuiltInRegistries.ENTITY_TYPE);
        Map<Long, long[]> biomes = access != null
            ? access.lookup(Registries.BIOME).map(Mc264Adapter::collectRegistryTags).orElse(null)
            : null;
        int total = blocks.size() + items.size() + fluids.size() + entities.size()
            + (biomes != null ? biomes.size() : 0);
        if (total == 0) {
            return false;
        }
        byte[] mtag = HostCoreRuntime.encodeMtagV1(blocks, items, fluids, entities, biomes);
        return runtime.publishVanillaTagsMtag(mtag);
    }

    private void publishVanillaTagsIfNeeded(MinecraftServer srv) {
        if (srv == null || srv == lastTagsServer || !runtime.isInitialized()) {
            return;
        }
        if (publishVanillaTagsFrom(srv.registryAccess())) {
            lastTagsServer = srv;
        }
    }

    private void publishClientVanillaTagsIfNeeded(ClientLevel level) {
        if (level == null || this.server != null || level == lastTagsClientLevel || !runtime.isInitialized()) {
            return;
        }
        if (BuiltInRegistries.BLOCK.getTags().findAny().isEmpty()) {
            return;
        }
        if (publishVanillaTagsFrom(level.registryAccess())) {
            lastTagsClientLevel = level;
        }
    }

    private static boolean areFluidTagsBound() {
        try {
            return BuiltInRegistries.FLUID.getTags().findAny().isPresent();
        } catch (IllegalStateException unbound) {
            // MappedRegistry throws "Tags not bound" when queried before BuiltinRegistryBuilder.freeze().
            return false;
        }
    }

    private final Object registryIdsPublishLock = new Object();
    private volatile int[] publishedStaticRegistrySizes;
    private volatile RegistryAccess publishedDynamicAccess;
    private volatile Registry<?> publishedDynamicEnch;
    private volatile Registry<?> publishedDynamicBiome;
    private volatile int publishedDynamicEnchSize = -1;
    private volatile int publishedDynamicBiomeSize = -1;
    private volatile long publishedDynamicHash;
    private volatile int publishedDynamicLen;
    private volatile boolean publishedDynamicHasRegion;
    private volatile boolean dynamicRegistryIdsDirty;
    private Object lastDynamicRecipesManager;

    private void resetDynamicRegistryIdsLocal() {
        synchronized (registryIdsPublishLock) {
            publishedDynamicAccess = null;
            publishedDynamicEnch = null;
            publishedDynamicBiome = null;
            publishedDynamicEnchSize = -1;
            publishedDynamicBiomeSize = -1;
            publishedDynamicHash = 0L;
            publishedDynamicLen = 0;
            publishedDynamicHasRegion = false;
            dynamicRegistryIdsDirty = false;
            lastDynamicRecipesManager = null;
        }
    }

    private void resetRegistryIdsLocal() {
        synchronized (registryIdsPublishLock) {
            publishedStaticRegistrySizes = null;
            resetDynamicRegistryIdsLocal();
        }
    }

    private void clearDynamicRegistryIds() {
        synchronized (registryIdsPublishLock) {
            resetDynamicRegistryIdsLocal();
            runtime.clearRegistryIdsDynamicRegion();
        }
    }

    private void publishStaticRegistryIdsIfNeeded() {
        if (!runtime.isInitialized()) {
            return;
        }
        if (BuiltInRegistries.ITEM.size() <= 0 || BuiltInRegistries.BLOCK.size() <= 0) {
            return;
        }
        int[] prev = publishedStaticRegistrySizes;
        if (prev != null && runtime.hasRegistryIdsStaticRegion() && Mc264RegistryIds.staticSizesMatch(prev)) {
            return;
        }
        synchronized (registryIdsPublishLock) {
            if (!runtime.isInitialized()) {
                return;
            }
            if (publishedStaticRegistrySizes != null
                && runtime.hasRegistryIdsStaticRegion()
                && Mc264RegistryIds.staticSizesMatch(publishedStaticRegistrySizes)) {
                return;
            }
            int[] sizes = Mc264RegistryIds.captureStaticSizes();
            byte[] mrg1 = Mc264RegistryIds.buildStaticMrg1(runtime.diagnostics());
            if (mrg1 != null && runtime.publishRegistryIdsStaticRegion(mrg1)) {
                publishedStaticRegistrySizes = sizes;
                runtime.diagnostics().info(
                    "REGISTRY_IDS_STATIC_OK",
                    "Published static MRG1=" + mrg1.length + " B (items=" + sizes[0]
                        + ", blocks=" + sizes[1] + ", entities=" + sizes[3] + ")"
                );
            }
        }
    }

    private void publishDynamicRegistryIdsIfNeeded(RegistryAccess access, boolean fromServer) {
        if (access == null || !runtime.isInitialized()) {
            return;
        }
        if (!fromServer && this.server != null) {
            return;
        }
        Registry<?> ench = access.lookup(Registries.ENCHANTMENT).orElse(null);
        Registry<?> biome = access.lookup(Registries.BIOME).orElse(null);
        int enchSize = ench != null ? ench.size() : -1;
        int biomeSize = biome != null ? biome.size() : -1;
        if (!dynamicRegistryIdsDirty
            && access == publishedDynamicAccess
            && ench == publishedDynamicEnch
            && biome == publishedDynamicBiome
            && enchSize == publishedDynamicEnchSize
            && biomeSize == publishedDynamicBiomeSize
            && publishedDynamicHasRegion == runtime.hasRegistryIdsDynamicRegion()) {
            return;
        }
        synchronized (registryIdsPublishLock) {
            if (!runtime.isInitialized() || (!fromServer && this.server != null)) {
                return;
            }
            if (!dynamicRegistryIdsDirty
                && access == publishedDynamicAccess
                && ench == publishedDynamicEnch
                && biome == publishedDynamicBiome
                && enchSize == publishedDynamicEnchSize
                && biomeSize == publishedDynamicBiomeSize
                && publishedDynamicHasRegion == runtime.hasRegistryIdsDynamicRegion()) {
                return;
            }
            byte[] mrg1 = Mc264RegistryIds.buildDynamicMrg1(access, runtime.diagnostics());
            if (mrg1 == null) {
                if (runtime.hasRegistryIdsDynamicRegion()) {
                    runtime.clearRegistryIdsDynamicRegion();
                }
                publishedDynamicAccess = access;
                publishedDynamicEnch = ench;
                publishedDynamicBiome = biome;
                publishedDynamicEnchSize = enchSize;
                publishedDynamicBiomeSize = biomeSize;
                publishedDynamicHash = 0L;
                publishedDynamicLen = 0;
                publishedDynamicHasRegion = false;
                dynamicRegistryIdsDirty = false;
                return;
            }
            long hash = Xxh64.hash(mrg1, 0L);
            if (publishedDynamicHasRegion
                && runtime.hasRegistryIdsDynamicRegion()
                && hash == publishedDynamicHash
                && mrg1.length == publishedDynamicLen) {
                publishedDynamicAccess = access;
                publishedDynamicEnch = ench;
                publishedDynamicBiome = biome;
                publishedDynamicEnchSize = enchSize;
                publishedDynamicBiomeSize = biomeSize;
                dynamicRegistryIdsDirty = false;
                return;
            }
            if (runtime.publishRegistryIdsDynamicRegion(mrg1)) {
                publishedDynamicAccess = access;
                publishedDynamicEnch = ench;
                publishedDynamicBiome = biome;
                publishedDynamicEnchSize = enchSize;
                publishedDynamicBiomeSize = biomeSize;
                publishedDynamicHash = hash;
                publishedDynamicLen = mrg1.length;
                publishedDynamicHasRegion = true;
                dynamicRegistryIdsDirty = false;
                runtime.diagnostics().info(
                    "REGISTRY_IDS_DYN_OK",
                    "Published dynamic MRG1=" + mrg1.length + " B (enchantments="
                        + Math.max(0, enchSize) + ", biomes=" + Math.max(0, biomeSize) + ")"
                );
            }
        }
    }

    private void publishBlockFactsIfNeeded() {
        if (!runtime.isInitialized()) {
            return;
        }
        int stateCount = Block.BLOCK_STATE_REGISTRY.size();
        if (stateCount <= 0) {
            return;
        }
        int modCount = registeredBlocksByDefId.size();
        // Vanilla 26.4.1 has 3 fluids (EMPTY, WATER, LAVA); only re-check fluid tags when extra fluids exist.
        boolean needFluidTags = BuiltInRegistries.FLUID.size() > 3
            && areFluidTagsBound();
        if (stateCount == publishedBlockFactsStates
            && modCount == publishedBlockFactsMods
            && (!needFluidTags || publishedBlockFactsFluidTags)) {
            return;
        }
        synchronized (blockFactsPublishLock) {
            stateCount = Block.BLOCK_STATE_REGISTRY.size();
            modCount = registeredBlocksByDefId.size();
            boolean fluidTagsBound = areFluidTagsBound();
            boolean needRefresh = stateCount != publishedBlockFactsStates
                || modCount != publishedBlockFactsMods
                || (BuiltInRegistries.FLUID.size() > 3 && fluidTagsBound && !publishedBlockFactsFluidTags);
            if (!needRefresh || !runtime.isInitialized()) {
                return;
            }
            byte[] mbf1 = Mc264BlockFacts.buildMbf1(registeredBlocksByDefId, fluidTagsBound);
            if (mbf1 != null && runtime.publishBlockFactsRegion(mbf1)) {
                publishedBlockFactsStates = stateCount;
                publishedBlockFactsMods = modCount;
                publishedBlockFactsFluidTags = fluidTagsBound;
                runtime.diagnostics().info(
                    "BLOCK_FACTS_OK",
                    "Published MBF1=" + mbf1.length + " B (states=" + stateCount + ", modBlocks=" + modCount + ")"
                );
            }
        }
    }

    private void publishToolTableIfNeeded(MinecraftServer srv) {
        if (srv == null || srv == lastToolsServer || !runtime.isInitialized()) {
            return;
        }
        byte[] mtl1 = Mc264BlockFacts.buildMtl1();
        if (mtl1 != null && runtime.publishToolTableRegion(mtl1)) {
            lastToolsServer = srv;
            runtime.diagnostics().info("TOOL_TABLE_OK", "Published MTL1=" + mtl1.length + " B");
        }
    }

    private void publishClientToolTableIfNeeded(ClientLevel level) {
        if (level == null || this.server != null || level == lastToolsClientLevel || !runtime.isInitialized()) {
            return;
        }
        byte[] mtl1 = Mc264BlockFacts.buildMtl1();
        if (mtl1 != null && runtime.publishToolTableRegion(mtl1)) {
            lastToolsClientLevel = level;
            runtime.diagnostics().info("TOOL_TABLE_OK", "Published client MTL1=" + mtl1.length + " B");
        }
    }

    private void publishVanillaCatalogAndRecipesIfNeeded(MinecraftServer srv) {
        if (srv == null || !runtime.isInitialized()) {
            return;
        }
        Object rm = srv.getRecipeManager();
        if (rm == null || rm == lastRecipesManager || srv.overworld() == null) {
            return;
        }
        byte[] vcat = Mc264VanillaCatalog.buildVcat();
        if (vcat == null) {
            return;
        }
        boolean vcatOk = runtime.publishVanillaCatalogVcat(vcat);
        byte[] mrc2 = Mc264VanillaCatalog.buildMrc2(srv, HostAbi.MC_26_4_1);
        if (vcatOk && mrc2 != null && runtime.publishVanillaRecipesMrc2(mrc2)) {
            lastRecipesManager = rm;
            runtime.diagnostics().info("VANILLA_CATALOG_OK", "Published VCAT=" + vcat.length + " B, MRC2=" + mrc2.length + " B");
        }
    }

    private void syncWatchedRedstone() {
        if (watchedRedstone.isEmpty()) {
            return;
        }
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (Map.Entry<HostCoreRuntime.RedstonePos, Integer> e : watchedRedstone.entrySet()) {
            HostCoreRuntime.RedstonePos rp = e.getKey();
            ServerLevel lvl = levelForDim(rp.dim());
            if (lvl == null) {
                continue;
            }
            cursor.set(rp.x(), rp.y(), rp.z());
            if (!lvl.hasChunk(rp.x() >> 4, rp.z() >> 4)) {
                continue;
            }
            int sig = lvl.getBestOwnOrNeighbourSignal(cursor);
            if (sig != e.getValue().intValue() && runtime.publishRedstoneSignal(rp.dim(), rp.x(), rp.y(), rp.z(), sig)) {
                e.setValue(Integer.valueOf(sig));
            }
        }
    }

    private void drainRedstoneActions() {
        int processed = 0;
        while (processed < MAX_REDSTONE_ACTIONS_PER_TICK) {
            int len = runtime.pollRedstoneAction(redstoneActionScratch);
            if (len < 0) {
                break;
            }
            processed++;
            if (len != HostCoreRuntime.REDSTONE_REC_BYTES) {
                continue;
            }
            int dim = le32(redstoneActionScratch, 0);
            int x = le32(redstoneActionScratch, 4);
            int y = le32(redstoneActionScratch, 8);
            int z = le32(redstoneActionScratch, 12);
            byte op = redstoneActionScratch[16];
            int power = redstoneActionScratch[17] & 0xFF;
            if (op == HostCoreRuntime.REDSTONE_OP_SET) {
                int clamped = Math.min(15, power);
                int prev = runtime.setEmittedRedstone(dim, x, y, z, clamped);
                ServerLevel lvl = levelForDim(dim);
                if (lvl == null) {
                    continue;
                }
                BlockPos pos = new BlockPos(x, y, z);
                if (!lvl.hasChunk(x >> 4, z >> 4)) {
                    continue;
                }
                BlockState bs = lvl.getBlockState(pos);
                if (bs.getBlock() instanceof MarrowBlock mb) {
                    if (clamped > 0) {
                        mb.markDynamicSignalSource();
                    }
                    if (prev != clamped) {
                        lvl.updateNeighborsAt(pos, mb, null);
                        for (Direction dir : Direction.values()) {
                            BlockPos nb = pos.relative(dir);
                            if (lvl.hasChunk(nb.getX() >> 4, nb.getZ() >> 4)) {
                                lvl.updateNeighborsAt(nb, mb, null);
                            }
                        }
                    }
                    runtime.publishRedstoneSignal(dim, x, y, z, lvl.getBestOwnOrNeighbourSignal(pos));
                } else if (clamped > 0 && !warnedNonMarrowRedstoneSet) {
                    warnedNonMarrowRedstoneSet = true;
                    runtime.diagnostics().warn(
                        "REDSTONE_SET_NON_MARROW_BLOCK",
                        "WorldWrite.redstone_set targeted a non-Marrow block at (" + dim + "," + x + "," + y + "," + z
                            + "); only MarrowBlock instances emit live redstone power"
                    );
                }
            } else if (op == HostCoreRuntime.REDSTONE_OP_WATCH) {
                HostCoreRuntime.RedstonePos rp = new HostCoreRuntime.RedstonePos(dim, x, y, z);
                if (!watchedRedstone.containsKey(rp) && watchedRedstone.size() < MAX_WATCHED_REDSTONE) {
                    watchedRedstone.put(rp, Integer.valueOf(-1));
                }
            }
        }
    }

    public static void onServerTick(MinecraftServer srv) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return;
        }
        ad.server = srv;
        if (srv != null && !ad.pendingHandshakes.isEmpty()) {
            ad.sweepExpiredHandshakes(srv);
        }
        if (ad.runtime.isDedicatedServer()) {
            OffHeapRegion frame = ad.runtime.hostFrame();
            if (frame != null && frame.address() != 0L) {
                ServerLevel ow = srv != null ? srv.overworld() : null;
                frame.putLong(HostAbi.HF_WORLD_TIME_TICKS, ow != null ? ow.getDefaultClockTime() : 0L);
            }
        }
        if (ad.runtime.isInitialized()) {
            ad.runtime.publishHostServiceCapsMask(
                HostCoreRuntime.computeHostServiceCapsMask(ad.runtime.isDedicatedServer(), true)
            );
            if (ad.runtime.isDedicatedServer() || (srv != null && srv.isPublished())) {
                ad.runtime.publishSessionState(false, false);
            }
            if ((ad.runtime.activeCapsMask() & (HostAbi.CAP_WORLD_READ | HostAbi.CAP_WORLD_WRITE)) != 0L) {
                ad.runtime.redstoneMirrorRing();
                ad.runtime.redstoneActionRing();
            }
            ad.publishBlockFactsIfNeeded();
            ad.publishStaticRegistryIdsIfNeeded();
            if (srv != null) {
                Object rm = srv.getRecipeManager();
                if (rm != ad.lastDynamicRecipesManager) {
                    ad.lastDynamicRecipesManager = rm;
                    ad.dynamicRegistryIdsDirty = true;
                }
                ad.publishDynamicRegistryIdsIfNeeded(srv.registryAccess(), true);
            }
            ad.publishVanillaTagsIfNeeded(srv);
            ad.publishToolTableIfNeeded(srv);
            if (srv != null && !ad.serverWorldLoaded && srv.overworld() != null) {
                ad.serverWorldLoaded = true;
            }
            ad.publishVanillaCatalogAndRecipesIfNeeded(srv);
            ad.drainDirtyContainerPorts(srv);
            ad.syncServerWorldMeta(srv);
            ad.worldIdentity.flushIfDirty(ad.runtime);
            ad.syncWatchedRedstone();
            long actCaps = ad.runtime.activeCapsMask();
            boolean hasWorldRead = (actCaps & HostAbi.CAP_WORLD_READ) != 0L;
            boolean hasWorldWrite = (actCaps & HostAbi.CAP_WORLD_WRITE) != 0L;
            if (ad.runtime.isEntityMirrorActive()) {
                ad.streamEntityMirror(srv);
            } else {
                ad.serverItemDetails.onInactive(ad.runtime);
                ad.serverEntityExtras.onInactive(ad.runtime);
            }
            if (hasWorldRead || hasWorldWrite) {
                if (!hasWorldWrite) {
                    ad.acts.cancelAll(srv);
                }
                ad.acts.tick(srv, hasWorldRead);
            } else {
                ad.acts.stop(srv);
            }
            ad.drainServerChunkIngest(srv);
            ad.bulkNet.onServerTickBefore(srv);
        }
        ad.runtime.onServerTick(srv);
        if (ad.runtime.isInitialized()) {
            if (!ad.deferredChunkGen.isEmpty()) {
                ad.flushPendingChunkGen(srv, ad.deferredChunkGen, true);
            }
            if (ad.deferredChunkGenWriteCount > 0) {
                ad.drainDeferredChunkGenWrites(true);
            }
            if (ad.portSync.hasPending()) {
                ad.drainDirtyContainerPorts(srv);
            }
            if (ad.serverSignSync.hasPending()) {
                ad.drainDirtyServerSigns(srv);
            }
            if (ad.runtime.redstoneActionRingAddress() != 0L) {
                ad.drainRedstoneActions();
            }
            ad.bulkNet.onServerTickAfter(srv);
            ad.syncServerWorldProbes();
            if (ad.runtime.isAgentEnabled()) {
                Mc264ServerState.publish(srv, ad.runtime);
            }
        }
    }

    public static void onServerSave(MinecraftServer srv) {
        Mc264Adapter ad = active;
        if (ad == null || srv == null || ad.server == null || ad.server != srv || ad.serverStopped) {
            return;
        }
        if (!ad.serverWorldLoaded && ad.runtime.worldDir() == null) {
            return;
        }
        if (ad.serverStopping && ad.serverSavedDuringStop) {
            return;
        }
        ad.runtime.onWorldSave(srv.getWorldPath(LevelResource.ROOT));
        if (ad.serverStopping) {
            ad.serverSavedDuringStop = true;
        }
    }

    /**
     * Head hook on {@code MinecraftServer.stopServer()}. Runs before
     * {@code PlayerList.removeAllForShutdown()} and {@code saveAllChunks()} so deferred chunk-gen
     * flushes and {@link WorldActs#stop} execute while {@code world_dir} is still bound and
     * {@link #onServerStop} avoids double-saving.
     */
    public static void onBeforeServerStop(MinecraftServer srv) {
        Mc264Adapter ad = active;
        if (ad == null || (srv != null && ad.server != null && ad.server != srv)) {
            return;
        }
        ad.serverStopping = true;
        ad.serverSavedDuringStop = false;
        if (srv != null && ad.runtime.isInitialized() && Thread.currentThread() == srv.getRunningThread()) {
            if (!ad.deferredChunkGen.isEmpty()) {
                ad.flushPendingChunkGen(srv, ad.deferredChunkGen, false);
            }
            if (ad.deferredChunkGenWriteCount > 0) {
                ad.drainDeferredChunkGenWrites(false);
            }
        }
        ad.acts.stop(srv);
    }

    /**
     * Exit ({@code finally}) hook on {@code MinecraftServer.stopServer()}. Runs after
     * {@code PlayerList.removeAllForShutdown()} and {@code saveAllChunks()} complete (or when
     * {@code stopServer} throws) so {@code world_dir} is cleared once without wiping in-memory
     * blobs before the final save.
     */
    public static void onServerStop(MinecraftServer srv) {
        Mc264Adapter ad = active;
        if (ad == null || (srv != null && ad.server != null && ad.server != srv)) {
            return;
        }
        if (!ad.deferredChunkGen.isEmpty()) {
            ad.runtime.diagnostics().warn(
                "CHUNK_GEN_DROPPED",
                "Dropping " + ad.deferredChunkGen.size()
                    + " deferred HOOK_CHUNK_GEN chunk(s) on server stop because dispatch could not run"
            );
        }
        if (ad.deferredChunkGenWriteCount > 0) {
            ad.runtime.diagnostics().warn(
                "CHUNK_GEN_WRITES_DROPPED",
                "Dropping " + ad.deferredChunkGenWriteCount
                    + " deferred HOOK_CHUNK_GEN write(s) across " + ad.deferredChunkGenWrites.size()
                    + " unloaded chunk(s) on server stop"
            );
        }
        ad.resetChunkGenState();
        boolean wasLoaded = ad.serverWorldLoaded;
        boolean alreadySaved = ad.serverSavedDuringStop;
        boolean alreadyStopped = ad.serverStopped;
        // Keep serverStopping + serverSavedDuringStop set to block concurrent onServerSave calls
        // during teardown; mark serverStopped and clear server only after runtime.onServerStop
        // clears worldDir so leaveRemoteServer never races into a second save.
        ad.serverStopping = true;
        ad.serverSavedDuringStop = true;
        ad.serverWorldLoaded = false;
        boolean flushSave = !alreadyStopped && !alreadySaved && (wasLoaded || ad.runtime.worldDir() != null);
        Path targetDir = (!alreadyStopped && srv != null) ? srv.getWorldPath(LevelResource.ROOT) : null;
        try {
            if (ad.runtime.isAgentEnabled() && ad.runtime.isInitialized()) {
                ad.runtime.publishServerStateJson("");
            }
            ad.runtime.onServerStop(targetDir, flushSave);
        } finally {
            ad.serverStopped = true;
            ad.serverStopping = false;
            ad.serverSavedDuringStop = false;
            ad.clearContainerPortsOnStop();
            ad.worldIdentity.clear(ad.runtime);
            ad.clearServerWorldMetaOnStop();
            ad.serverTerrainIngestWasActive = false;
            ad.chunkIngestQueue.unloadAllTracked();
            ad.pendingHandshakes.clear();
            ad.transientToMcId.clear();
            ad.acts.stop(srv);
            ad.bulkNet.onServerStop();
            EntityMoves.stop(srv);
            ad.serverPlayerInvHashes.clear();
            ad.serverPlayerInvGens.clear();
            ad.serverItemDetails.resetLocal();
            ad.serverEntityExtras.resetLocal();
            ad.clearPatchMetaCache();
            ad.runtime.playerInvSync().clearAll();
            ad.watchedRedstone.clear();
            ad.runtime.clearEmittedRedstone();
            ad.warnedNonMarrowRedstoneSet = false;
            ad.hadPublishedWorldProbe = false;
            ad.lastTagsServer = null;
            ad.lastToolsServer = null;
            ad.lastRecipesManager = null;
            ad.clearDynamicRegistryIds();
            ad.damageTypeByHash = null;
            ad.server = null;
            if (ad.runtime.isInitialized()) {
                ad.runtime.publishSessionState(false, false);
            }
            ad.runtime.resetNetC2sDrainSchedule();
        }
    }

    /**
     * Head-veto target for {@code ClientPacketListener.sendCommand(String)}. Fires once per command
     * the player submits from chat (already without its leading {@code '/'}), before signing or
     * sending a packet. Returning {@code true} keeps the command on the client.
     */
    public static boolean onClientSendCommand(String command) {
        Mc264Adapter ad = active;
        if (ad == null || command == null) {
            return false;
        }
        return ad.runtime.dispatchClientCommand(command);
    }

    /**
     * Head-veto target for the static {@code Commands.performCommand}, which commands typed by players, the console,
     * command blocks and {@code performPrefixedCommand} all pass exactly once.
     */
    public static boolean onCommand(CommandSourceStack source, String command) {
        Mc264Adapter ad = active;
        if (ad == null || command == null) {
            return false;
        }
        if (source != null && ad.serverWorldLoaded && ad.runtime.isInitialized()
            && ad.runtime.isPortMirrorActive()
            && (ad.runtime.activeHooksMask() & HostAbi.HOOK_COMMAND_EXEC) != 0L) {
            MinecraftServer srv = source.getServer();
            if (srv != null && srv.isSameThread()) {
                ad.publishVanillaCatalogAndRecipesIfNeeded(srv);
                ad.drainDirtyContainerPorts(srv);
                if (ad.runtime.isWorldReadActive()) {
                    ad.syncServerWorldMeta(srv);
                }
            }
        }
        Entity entity = source != null ? source.getEntity() : null;
        return ad.runtime.dispatchCommandExec(entity != null ? entity.getId() : 0L, permissionLevel(source), command);
    }

    private static int permissionLevel(CommandSourceStack source) {
        if (source == null) {
            return 0;
        }
        PermissionSet permissions = source.permissions();
        return permissions.hasPermission(Permissions.COMMANDS_OWNER) ? 4
            : permissions.hasPermission(Permissions.COMMANDS_ADMIN) ? 3
            : permissions.hasPermission(Permissions.COMMANDS_GAMEMASTER) ? 2
            : permissions.hasPermission(Permissions.COMMANDS_MODERATOR) ? 1
            : 0;
    }

    /**
     * Redirect target for {@link EntityType#canSerialize()} inside
     * {@link Entity#startRiding(Entity, boolean, boolean)}. Allows seated non-{@code ENT_SAVEABLE}
     * {@link MarrowEntity} vehicles to be ridden on the server while keeping
     * {@code EntityType.canSerialize() == false}.
     */
    public static boolean canEntityAcceptServerRider(EntityType<?> type, Entity vehicle) {
        if (type != null && type.canSerialize()) {
            return true;
        }
        return vehicle instanceof MarrowEntity me && !me.seats().isEmpty();
    }

    /**
     * Head-veto target for {@code ServerPlayer.saveParentVehicle(ValueOutput)}. Prevents writing a
     * dangling or empty {@code RootVehicle} entry when any ancestor vehicle is a non-saveable
     * {@link MarrowEntity}.
     */
    public static boolean shouldSkipSaveParentVehicle(ServerPlayer player) {
        return hasNonSaveableMarrowVehicle(player);
    }

    /**
     * Redirect target for {@link CompoundTag#put(String, Tag)} inside
     * {@code EntityStorage.storeEntities}. Persists saveable non-player passengers riding a
     * non-saveable {@link MarrowEntity} as standalone chunk entities without persisting the
     * non-saveable vehicle itself.
     */
    public static Tag onStoreChunkEntities(
        CompoundTag root,
        String key,
        Tag entitiesTag,
        ChunkEntities<Entity> chunkEntities
    ) {
        if (entitiesTag instanceof ListTag listTag && chunkEntities != null) {
            java.util.Iterator<Entity> it = chunkEntities.getEntities().iterator();
            while (it.hasNext()) {
                Entity entity = it.next();
                if (entity != null && entity.isVehicle()) {
                    appendOrphanedSaveablePassengers(entity, isNonSaveableMarrowEntity(entity), listTag);
                }
            }
        }
        return root.put(key, entitiesTag);
    }

    private static boolean isNonSaveableMarrowEntity(Entity entity) {
        return entity instanceof MarrowEntity me && !me.isSaveable();
    }

    /** Returns {@code true} when any ancestor vehicle of {@code entity} is a non-saveable {@link MarrowEntity}. */
    static boolean hasNonSaveableMarrowVehicle(Entity entity) {
        if (entity == null) {
            return false;
        }
        Entity cur = entity.getVehicle();
        int depth = 0;
        while (cur != null && depth < 64) {
            if (isNonSaveableMarrowEntity(cur)) {
                return true;
            }
            cur = cur.getVehicle();
            depth++;
        }
        return false;
    }

    private static void appendOrphanedSaveablePassengers(Entity vehicle, boolean parentSkipped, ListTag out) {
        List<Entity> passengers = vehicle.getPassengers();
        for (int i = 0; i < passengers.size(); i++) {
            Entity passenger = passengers.get(i);
            if (passenger == null) {
                continue;
            }
            boolean skipped = isNonSaveableMarrowEntity(passenger);
            if (parentSkipped && !skipped && !(passenger instanceof Player)) {
                TagValueOutput tagOut = TagValueOutput.createWithContext(
                    ProblemReporter.DISCARDING, passenger.registryAccess());
                if (passenger.saveAsPassenger(tagOut)) {
                    out.add(tagOut.buildResult());
                }
            }
            if (passenger.isVehicle()) {
                appendOrphanedSaveablePassengers(passenger, skipped, out);
            }
        }
    }

    /** Head-veto target for {@link Player#wantsToStopRiding()} honoring {@code no_sneak_dismount}. */
    public static boolean shouldPreventSneakDismount(Player player) {
        return player != null && player.getVehicle() instanceof MarrowEntity me && me.noSneakDismount();
    }

    /** Dispatches a cancellable server-side player interaction on a {@link MarrowEntity}. */
    public static boolean onEntityInteract(MarrowEntity target, Player player, InteractionHand hand) {
        Mc264Adapter ad = active;
        if (ad == null || target == null || player == null || target.level().isClientSide()) {
            return false;
        }
        InteractionHand useHand = hand != null ? hand : InteractionHand.MAIN_HAND;
        ItemStack held = player.getItemInHand(useHand);
        long heldHash = 0L;
        if (held != null && !held.isEmpty()) {
            Identifier key = BuiltInRegistries.ITEM.getKey(held.getItem());
            if (key != null) {
                heldHash = Xxh64.hash(key.toString());
            }
        }
        return ad.runtime.dispatchEntityInteract(
            liveEntityId(player.getId()),
            liveEntityId(target.getId()),
            dimensionId(target.level()),
            target.blockPosition().asLong(),
            useHand.ordinal(),
            player.isShiftKeyDown(),
            heldHash,
            target.marrowDefId()
        );
    }

    public static boolean onLivingHurt(LivingEntity victim, ServerLevel level, DamageSource source, float amount) {
        Mc264Adapter ad = active;
        if (ad == null || victim == null) {
            return false;
        }
        if (ad.acts.keepsOff(victim, source, amount)) {
            return true;
        }
        Entity attacker = source != null ? source.getEntity() : null;
        return ad.runtime.dispatchCombatDamage(
            attacker != null ? liveEntityId(attacker.getId()) : 0L,
            liveEntityId(victim.getId()),
            0L,
            amount,
            0
        );
    }

    public static boolean onServerCustomPayload(
        ServerCommonPacketListenerImpl listener,
        ServerboundCustomPayloadPacket packet
    ) {
        Mc264Adapter ad = active;
        if (ad == null || packet == null || !(packet.payload() instanceof MarrowPayload mp)) {
            return false;
        }
        String channel = mp.type().id().toString();
        byte[] data = mp.data();
        ServerPlayer player = listener instanceof ServerGamePacketListenerImpl game ? game.player : null;
        if (WorldIdentity.isReservedChannel(channel) || PackSyncCodec.CHANNEL_CFG_SYNC.equals(channel)) {
            // S2C-only host channels; drop any C2S attempt without exposing it to mods.
            return true;
        }
        if (data.length > MarrowPayload.MAX_C2S_PAYLOAD_BYTES) {
            ad.runtime.diagnostics().error(
                "NET_C2S_TOO_LARGE",
                "Rejected oversized inbound C2S payload channel='" + channel
                    + "' len=" + data.length + " max=" + MarrowPayload.MAX_C2S_PAYLOAD_BYTES
            );
            return true;
        }
        if (VersionPolicy.HANDSHAKE_CHANNEL.equals(channel)) {
            VersionPolicy.Handshake hs = VersionPolicy.decodeHandshake(data);
            VersionPolicy.Verdict v = VersionPolicy.verifyHandshake(
                ad.runtime.mcVersion(), ad.runtime.requiredPackHash(), hs
            );
            if (v.ok()) {
                if (player != null) {
                    ad.pendingHandshakes.remove(player.getUUID());
                    ad.bulkNet.onServerSawMarrowClient(player);
                }
            } else {
                ad.runtime.diagnostics().warn(v.code(), v.message());
                if (listener != null) {
                    listener.disconnect(net.minecraft.network.chat.Component.literal(v.message()));
                }
            }
            return true;
        }
        if (PackSyncCodec.CHANNEL_PACK_SYNC.equals(channel)) {
            // Allowed during CONFIGURATION (player == null) for the dedicated pack-sync handler;
            // never forwarded to mods or PacketArena.
            return true;
        }
        if (player == null) {
            // Fail closed during CONFIGURATION: never forward unauthenticated C2S payloads with senderId = 0L.
            ad.runtime.diagnostics().warn(
                "NET_C2S_UNAUTH_DROP",
                "Dropped unauthenticated C2S payload without player on channel='" + channel
                    + "' len=" + data.length
            );
            return true;
        }
        if (ad.pendingHandshakes.containsKey(player.getUUID())) {
            // Drop C2S mod payloads until the client passes marrow:handshake.
            return true;
        }
        if (PackSyncCodec.CHANNEL_XRAY.equals(channel)) {
            // Reserved host-only X-Ray channel; never forwarded to mods or PacketArena.
            return true;
        }
        if (BulkNetScheduler.CHANNEL.equals(channel)) {
            ad.bulkNet.onServerPayload(player, data);
            return true;
        }
        long senderId = Integer.toUnsignedLong(player.getId());
        if (!ad.runtime.decodeAndEnqueueRemotePayload(false, senderId, channel, data)) {
            ad.runtime.diagnostics().error(
                "NET_C2S_RECV_DROP",
                "Dropped inbound C2S payload channel='" + channel
                    + "' len=" + data.length + " sender=" + senderId
            );
        } else {
            ad.scheduleC2sDrain();
        }
        return true;
    }

    private void scheduleC2sDrain() {
        MinecraftServer srv = this.server;
        if (srv == null || !srv.isRunning() || srv.isStopped()) {
            return;
        }
        // Re-check thread and lifecycle inside the task: MinecraftServer.scheduleExecutables()
        // returns false once isStopped() flips true, so execute() can run inline on the caller.
        runtime.scheduleNetC2sDrain(
            srv::execute,
            () -> active == this && this.server == srv
                && srv.isSameThread() && srv.isRunning() && !srv.isStopped()
        );
    }

    private final HostCoreRuntime.NetS2cSender defaultNetS2cSender = new HostCoreRuntime.NetS2cSender() {
        @Override
        public boolean sendS2c(long playerEntityId, String channel, byte[] payload, int off, int len) {
            return sendS2cWire(playerEntityId, channel, payload, off, len);
        }

        @Override
        public boolean sendS2cTracking(int dim, int cx, int cz, String channel, byte[] payload, int off, int len) {
            return sendS2cTrackingWire(dim, cx, cz, channel, payload, off, len);
        }

        @Override
        public boolean isLocalOnly() {
            MinecraftServer srv = server;
            return srv != null && !srv.isDedicatedServer() && !srv.isPublished();
        }

        @Override
        public boolean sharesLocalPacketArena() {
            MinecraftServer srv = server;
            return srv != null && !srv.isDedicatedServer();
        }

        @Override
        public boolean isLocalOwnerTracking(int dim, int cx, int cz) {
            return isLocalOwnerTrackingChunk(dim, cx, cz);
        }
    };

    private final HostCoreRuntime.NetC2sSender defaultNetC2sSender = new HostCoreRuntime.NetC2sSender() {
        @Override
        public boolean sendC2s(String channel, byte[] payload, int off, int len) {
            return sendC2sWire(channel, payload, off, len);
        }

        @Override
        public boolean isLocalOnly() {
            Minecraft mc = client;
            if (mc == null) {
                return false;
            }
            if (mc.isLocalServer() || mc.hasSingleplayerServer()) {
                return true;
            }
            ClientPacketListener conn = mc.getConnection();
            Connection netConn = conn != null ? conn.getConnection() : null;
            return netConn != null && netConn.isMemoryConnection();
        }
    };

    private Connection currentClientConnection() {
        Minecraft mc = this.client;
        ClientPacketListener conn = mc != null ? mc.getConnection() : null;
        return conn != null ? conn.getConnection() : null;
    }

    private static byte[] copyPayloadSlice(byte[] payload, int off, int len) {
        return (off == 0 && len == payload.length)
            ? payload.clone()
            : java.util.Arrays.copyOfRange(payload, off, off + len);
    }

    private boolean validateS2cSlice(String channel, byte[] payload, int off, int len) {
        if (WorldIdentity.isReservedChannel(channel) || PackSyncCodec.isReservedChannel(channel)) {
            return false;
        }
        if (channel == null || channel.isEmpty() || payload == null
            || off < 0 || len < 0 || off > payload.length - len) {
            runtime.diagnostics().error(
                "NET_S2C_BAD_SLICE",
                "Rejected outbound S2C slice channel='" + channel + "' len=" + len
            );
            return false;
        }
        if (len > MarrowPayload.MAX_PAYLOAD_BYTES) {
            runtime.diagnostics().error(
                "NET_S2C_TOO_LARGE",
                "Rejected oversized outbound S2C payload channel='" + channel
                    + "' len=" + len + " max=" + MarrowPayload.MAX_PAYLOAD_BYTES
            );
            return false;
        }
        return true;
    }

    private boolean sendS2cWire(long playerEntityId, String channel, byte[] payload, int off, int len) {
        if (!validateS2cSlice(channel, payload, off, len)) {
            return false;
        }
        MinecraftServer srv = this.server;
        if (srv == null || srv.getPlayerList() == null) {
            runtime.diagnostics().error(
                "NET_S2C_NO_SERVER",
                "No active MinecraftServer for outbound S2C channel='" + channel + "' len=" + len
            );
            return false;
        }
        boolean integrated = !srv.isDedicatedServer();
        List<ServerPlayer> players = srv.getPlayerList().getPlayers();
        if (playerEntityId == 0L) {
            ClientboundCustomPayloadPacket pkt = null;
            for (ServerPlayer sp : players) {
                if (sp == null || sp.connection == null) {
                    continue;
                }
                if (integrated && srv.isSingleplayerOwner(sp.nameAndId())) {
                    continue;
                }
                if (pkt == null) {
                    pkt = new ClientboundCustomPayloadPacket(
                        new MarrowPayload(MarrowPayload.typeFor(channel), copyPayloadSlice(payload, off, len))
                    );
                }
                sp.connection.send(pkt);
            }
            return true;
        }
        int targetMcId = (int) playerEntityId;
        for (ServerPlayer sp : players) {
            if (sp != null && sp.getId() == targetMcId) {
                if (integrated && srv.isSingleplayerOwner(sp.nameAndId())) {
                    return true;
                }
                if (sp.connection == null) {
                    break;
                }
                sp.connection.send(new ClientboundCustomPayloadPacket(
                    new MarrowPayload(MarrowPayload.typeFor(channel), copyPayloadSlice(payload, off, len))
                ));
                return true;
            }
        }
        runtime.diagnostics().error(
            "NET_S2C_NO_PLAYER",
            "Target player entityId=" + playerEntityId + " is not connected for channel='" + channel + "'"
        );
        return false;
    }

    private boolean isLocalOwnerTrackingChunk(int dim, int cx, int cz) {
        MinecraftServer srv = this.server;
        if (srv == null || srv.isDedicatedServer()) {
            return false;
        }
        ServerLevel lvl = levelForDim(dim);
        if (lvl == null) {
            return false;
        }
        List<ServerPlayer> trackers = lvl.getChunkSource().chunkMap.getPlayers(new ChunkPos(cx, cz), false);
        if (trackers == null || trackers.isEmpty()) {
            return false;
        }
        for (ServerPlayer sp : trackers) {
            if (sp != null && sp.connection != null && srv.isSingleplayerOwner(sp.nameAndId())) {
                return true;
            }
        }
        return false;
    }

    private boolean sendS2cTrackingWire(int dim, int cx, int cz, String channel, byte[] payload, int off, int len) {
        if (!validateS2cSlice(channel, payload, off, len)) {
            return false;
        }
        MinecraftServer srv = this.server;
        if (srv == null) {
            runtime.diagnostics().error(
                "NET_S2C_NO_SERVER",
                "No active MinecraftServer for tracking S2C channel='" + channel + "' len=" + len
            );
            return false;
        }
        ServerLevel lvl = levelForDim(dim);
        if (lvl == null) {
            runtime.diagnostics().error(
                "NET_S2C_BAD_DIM",
                "No ServerLevel for dim=" + dim + " (cx=" + cx + " cz=" + cz + " channel='" + channel + "')"
            );
            return false;
        }
        List<ServerPlayer> trackers = lvl.getChunkSource().chunkMap.getPlayers(new ChunkPos(cx, cz), false);
        if (trackers == null || trackers.isEmpty()) {
            return true;
        }
        boolean integrated = !srv.isDedicatedServer();
        ClientboundCustomPayloadPacket pkt = null;
        for (ServerPlayer sp : trackers) {
            if (sp == null || sp.connection == null) {
                continue;
            }
            if (integrated && srv.isSingleplayerOwner(sp.nameAndId())) {
                continue;
            }
            if (pkt == null) {
                pkt = new ClientboundCustomPayloadPacket(
                    new MarrowPayload(MarrowPayload.typeFor(channel), copyPayloadSlice(payload, off, len))
                );
            }
            sp.connection.send(pkt);
        }
        return true;
    }

    private boolean sendC2sWire(String channel, byte[] payload, int off, int len) {
        if (WorldIdentity.isReservedChannel(channel) || PackSyncCodec.isReservedChannel(channel)) {
            return false;
        }
        if (channel == null || channel.isEmpty() || payload == null
            || off < 0 || len < 0 || off > payload.length - len) {
            runtime.diagnostics().error(
                "NET_C2S_BAD_SLICE",
                "Rejected outbound C2S slice channel='" + channel + "' len=" + len
            );
            return false;
        }
        if (len > MarrowPayload.MAX_C2S_PAYLOAD_BYTES) {
            runtime.diagnostics().error(
                "NET_C2S_TOO_LARGE",
                "Rejected oversized outbound C2S payload channel='" + channel
                    + "' len=" + len + " max=" + MarrowPayload.MAX_C2S_PAYLOAD_BYTES
            );
            return false;
        }
        Minecraft mc = this.client;
        ClientPacketListener conn = mc != null ? mc.getConnection() : null;
        if (conn == null) {
            runtime.diagnostics().error(
                "NET_C2S_NO_CONN",
                "No active client connection for outbound C2S channel='" + channel + "' len=" + len
            );
            return false;
        }
        Connection netConn = conn.getConnection();
        if (netConn != null && !netConn.isConnected()) {
            runtime.diagnostics().error(
                "NET_C2S_DISCONNECTED",
                "Client connection is closed for outbound C2S channel='" + channel + "' len=" + len
            );
            return false;
        }
        conn.send(new ServerboundCustomPayloadPacket(
            new MarrowPayload(MarrowPayload.typeFor(channel), copyPayloadSlice(payload, off, len))
        ));
        return true;
    }

    /**
     * Appends {@link MarrowPayload} codecs for {@link McntDefs#DEFAULT_CHANNELS} (including
     * {@code marrow:handshake}) to vanilla's custom-payload {@code StreamCodec} tables, enforcing
     * {@link MarrowPayload#MAX_C2S_PAYLOAD_BYTES} (32,767 B) on serverbound tables and
     * {@link MarrowPayload#MAX_PAYLOAD_BYTES} (1 MiB) on clientbound tables before allocation.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static net.minecraft.network.codec.StreamCodec wrapPayloadCodec(
        net.minecraft.network.protocol.common.custom.CustomPacketPayload.FallbackProvider fallback,
        java.util.List types
    ) {
        return wrapPayloadCodec(fallback, types, detectPayloadMaxBytes(fallback));
    }

    /**
     * Appends {@link MarrowPayload} codecs capped at {@link MarrowPayload#MAX_C2S_PAYLOAD_BYTES}
     * (32,767 B) to a serverbound custom-payload {@code StreamCodec} table.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static net.minecraft.network.codec.StreamCodec wrapServerboundPayloadCodec(
        net.minecraft.network.protocol.common.custom.CustomPacketPayload.FallbackProvider fallback,
        java.util.List types
    ) {
        return wrapPayloadCodec(fallback, types, MarrowPayload.MAX_C2S_PAYLOAD_BYTES);
    }

    /**
     * Appends {@link MarrowPayload} codecs for {@link McntDefs#DEFAULT_CHANNELS} capped at
     * {@code maxBytes} (enforced before allocating the inbound {@code byte[]}).
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static net.minecraft.network.codec.StreamCodec wrapPayloadCodec(
        net.minecraft.network.protocol.common.custom.CustomPacketPayload.FallbackProvider fallback,
        java.util.List types,
        int maxBytes
    ) {
        java.util.ArrayList merged = new java.util.ArrayList(types);
        for (String ch : McntDefs.DEFAULT_CHANNELS) {
            net.minecraft.network.protocol.common.custom.CustomPacketPayload.Type<MarrowPayload> t =
                MarrowPayload.typeFor(ch);
            merged.add(new net.minecraft.network.protocol.common.custom.CustomPacketPayload.TypeAndCodec<>(
                t, MarrowPayload.codecFor(t, maxBytes)
            ));
        }
        return net.minecraft.network.protocol.common.custom.CustomPacketPayload.codec(fallback, merged);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static int detectPayloadMaxBytes(
        net.minecraft.network.protocol.common.custom.CustomPacketPayload.FallbackProvider fallback
    ) {
        if (fallback == null) {
            return MarrowPayload.MAX_C2S_PAYLOAD_BYTES;
        }
        // ServerboundCustomPayloadPacket passes DiscardedPayload.codec(id, 32_767) while
        // ClientboundCustomPayloadPacket passes DiscardedPayload.codec(id, 1_048_576).
        // Probe once at <clinit> with 32,768 readable bytes so C2S fails closed before allocation.
        io.netty.buffer.ByteBuf raw = io.netty.buffer.Unpooled.wrappedBuffer(
            new byte[MarrowPayload.MAX_C2S_PAYLOAD_BYTES + 1]
        );
        try {
            net.minecraft.network.codec.StreamCodec probe = fallback.create(Identifier.parse("marrow:probe"));
            if (probe == null) {
                return MarrowPayload.MAX_C2S_PAYLOAD_BYTES;
            }
            probe.decode(new net.minecraft.network.FriendlyByteBuf(raw));
            return MarrowPayload.MAX_PAYLOAD_BYTES;
        } catch (IllegalArgumentException e) {
            return MarrowPayload.MAX_C2S_PAYLOAD_BYTES;
        } finally {
            raw.release();
        }
    }

    public static boolean onClientCustomPayload(
        ClientCommonPacketListenerImpl listener,
        ClientboundCustomPayloadPacket packet
    ) {
        Mc264Adapter ad = active;
        if (ad == null || packet == null || !(packet.payload() instanceof MarrowPayload mp)) {
            return false;
        }
        String channel = mp.type().id().toString();
        byte[] data = mp.data();
        if (WorldIdentity.isReservedChannel(channel)) {
            return Mc264WorldIdentityClient.onClientWorldIdPayload(ad, listener, data);
        }
        if (PackSyncCodec.isReservedChannel(channel)) {
            // Reserved host-only channels; never forwarded to mods or PacketArena.
            return true;
        }
        if (VersionPolicy.HANDSHAKE_CHANNEL.equals(channel)) {
            VersionPolicy.Handshake srvHs = VersionPolicy.decodeHandshake(data);
            if (srvHs != null) {
                VersionPolicy.Verdict v = VersionPolicy.verifyHandshake(
                    srvHs.netAbi(), srvHs.mcCode(), srvHs.requiredPackHash(),
                    new VersionPolicy.Handshake(
                        VersionPolicy.NET_ABI_VERSION,
                        ad.runtime.mcVersion(),
                        VersionPolicy.BMOD_ABI_VERSION,
                        ad.runtime.requiredPackHash()
                    )
                );
                if (!v.ok()) {
                    ad.runtime.diagnostics().warn(v.code(), v.message());
                }
            }
            if (listener != null) {
                byte[] reply = VersionPolicy.encodeHandshake(ad.runtime.mcVersion(), ad.runtime.requiredPackHash());
                listener.send(new ServerboundCustomPayloadPacket(
                    new MarrowPayload(MarrowPayload.typeFor(VersionPolicy.HANDSHAKE_CHANNEL), reply)
                ));
            }
            ad.bulkNet.onClientSawMarrowServer(ad.currentClientConnection());
            return true;
        }
        if (data.length > MarrowPayload.MAX_PAYLOAD_BYTES) {
            ad.runtime.diagnostics().error(
                "NET_S2C_TOO_LARGE",
                "Rejected oversized inbound S2C payload channel='" + channel
                    + "' len=" + data.length + " max=" + MarrowPayload.MAX_PAYLOAD_BYTES
            );
            return true;
        }
        if (BulkNetScheduler.CHANNEL.equals(channel)) {
            ad.bulkNet.onClientPayload(ad.currentClientConnection(), data);
            return true;
        }
        if (!ad.runtime.decodeAndEnqueueRemotePayload(true, 0L, channel, data)) {
            ad.runtime.diagnostics().error(
                "NET_S2C_RECV_DROP",
                "Dropped inbound S2C payload channel='" + channel + "' len=" + data.length
            );
        }
        return true;
    }

    public static void onPlayerJoin(ServerPlayer player) {
        Mc264Adapter ad = active;
        if (ad == null || player == null) {
            return;
        }
        if (ad.runtime.isDedicatedServer()) {
            ad.runtime.ensureServerInitialized();
        }
        if (player.connection != null) {
            long reqHash = ad.runtime.requiredPackHash();
            if (reqHash != 0L) {
                MinecraftServer srv = ad.server;
                long nowTick = srv != null ? Integer.toUnsignedLong(srv.getTickCount()) : 0L;
                ad.pendingHandshakes.put(player.getUUID(), nowTick + VersionPolicy.handshakeTimeoutTicks());
            }
            byte[] frame = VersionPolicy.encodeHandshake(ad.runtime.mcVersion(), reqHash);
            player.connection.send(new ClientboundCustomPayloadPacket(
                new MarrowPayload(MarrowPayload.typeFor(VersionPolicy.HANDSHAKE_CHANNEL), frame)
            ));
            ad.worldIdentity.sendWorldIdOnJoin(ad.server, player, ad.runtime);
        }
        ad.acts.join(player, ad.server != null ? ad.server : player.level().getServer());
        ad.runtime.playerInvSync().registerPlayer(liveEntityId(player.getId()));
        ad.pushPlayerEvent(HostAbi.EV_PLAYER_JOIN, player);
        ad.runtime.dispatchIfActive(HostAbi.HOOK_PLAYER_JOIN);
    }

    /**
     * Head-veto hook on {@code ServerPlayerGameMode.destroyBlock(BlockPos)}. Fires
     * {@link HostAbi#EV_BLOCK_BREAK} for Marrow blocks after checking vanilla's break preconditions,
     * vetoes the break (and resends the block state) on {@link HostAbi#OUT_CANCEL_EVENT}, and opens
     * a {@link HostCoreRuntime#enterPlayerDestroyScope} paired 1:1 with {@link #onAfterDestroyBlock()}
     * on every non-vetoed path.
     */
    public static boolean onBeforeDestroyBlock(
        ServerLevel level,
        ServerPlayer player,
        BlockPos pos,
        GameType gameType
    ) {
        Mc264Adapter ad = active;
        if (ad == null) {
            return false;
        }
        if (level == null || player == null || pos == null) {
            ad.runtime.enterPlayerDestroyScope(level, 0L, false);
            return false;
        }
        long pos64 = WorldEventGate.packBlockPos(pos.getX(), pos.getY(), pos.getZ());
        BlockState state = level.getBlockState(pos);
        if (!(state.getBlock() instanceof MarrowBlockBases.MarrowBlockRef)) {
            ad.runtime.enterPlayerDestroyScope(level, pos64, false);
            return false;
        }
        ItemStack held = player.getMainHandItem();
        if (!held.canDestroyBlock(state, level, pos, player)
            || (state.getBlock() instanceof GameMasterBlock && !player.canUseGameMasterBlocks())
            || (gameType != null && player.blockActionRestricted(level, pos, gameType))) {
            ad.runtime.enterPlayerDestroyScope(level, pos64, false);
            return false;
        }
        // Clear any stale latch in case WorldEventGate deduplicates this call.
        ad.runtime.consumeLastBlockBreakSuppressVanillaDrops();
        int flags = player.isCreative() ? WorldEventGate.EV_FLAG_CREATIVE : 0;
        int rc = ad.runtime.onBlockEvent(
            false,
            false,
            HostAbi.EV_BLOCK_BREAK,
            player.getId(),
            dimensionId(level),
            pos.getX(), pos.getY(), pos.getZ(),
            0,
            state,
            0,
            player.isShiftKeyDown(),
            held,
            flags
        );
        // Clear the shared latch only; do not OR it into suppress because a nested break during
        // drainServerCommandsForActor (for example CMD_SET_BLOCK) could have flipped it to true.
        ad.runtime.consumeLastBlockBreakSuppressVanillaDrops();
        boolean suppress = (rc & HostAbi.OUT_SUPPRESS_VANILLA_DROPS) != 0;
        if ((rc & HostAbi.OUT_CANCEL_EVENT) != 0) {
            BlockState current = level.getBlockState(pos);
            level.sendBlockUpdated(pos, current, current, 3);
            if (player.connection != null) {
                player.connection.send(new ClientboundBlockUpdatePacket(pos, current));
            }
            return true;
        }
        ad.runtime.enterPlayerDestroyScope(level, pos64, suppress);
        return false;
    }

    /** Exit ({@code finally}) hook on {@code ServerPlayerGameMode.destroyBlock(BlockPos)} closing the destroy scope. */
    public static void onAfterDestroyBlock() {
        Mc264Adapter ad = active;
        if (ad != null) {
            ad.runtime.exitPlayerDestroyScope();
        }
    }

    /**
     * Head hook on {@code ServerPlayer.die(DamageSource)}. Moves any carried stack on
     * {@code inventoryMenu} back into the player's inventory (or drops it if full) before
     * {@code dropAllDeathLoot} so items held on the cursor in a {@code MarrowScreen} are not lost.
     */
    public static void onServerPlayerDie(ServerPlayer player) {
        Mc264Adapter ad = active;
        if (ad == null || player == null) {
            return;
        }
        if (returnCarriedInventoryMenuItem(player, true)) {
            AbstractContainerMenu menu = player.containerMenu;
            if (menu != null && player.connection != null) {
                menu.broadcastChanges();
            }
            ad.forceRepublishServerPlayerInventory(player, liveEntityId(player.getId()));
        }
    }

    private static boolean returnCarriedInventoryMenuItem(ServerPlayer player, boolean sendPacket) {
        AbstractContainerMenu menu = player.containerMenu;
        if (menu == null || menu != player.inventoryMenu) {
            return false;
        }
        ItemStack carried = menu.getCarried();
        if (carried == null || carried.isEmpty()) {
            return false;
        }
        menu.setCarried(ItemStack.EMPTY);
        if (player.isRemoved()) {
            player.drop(carried, false, Prediction.SERVER_ONLY);
        } else {
            player.getInventory().placeItemBackInInventory(
                carried, sendPacket && player.connection != null, Prediction.SERVER_ONLY
            );
        }
        return true;
    }

    public static void onPlayerLeave(ServerPlayer player) {
        if (player == null) {
            return;
        }
        Mc264Adapter ad = active;
        if (ad != null) {
            ad.pendingHandshakes.remove(player.getUUID());
            ad.acts.leave(player, ad.server != null ? ad.server : player.level().getServer());
            ad.runtime.clearHandledItemUseOn(player.getId());
            long eid = liveEntityId(player.getId());
            Long eidKey = Long.valueOf(eid);
            ad.pushPlayerEvent(HostAbi.EV_PLAYER_LEAVE, player);
            ad.runtime.dispatchIfActive(HostAbi.HOOK_PLAYER_LEAVE);
            ad.runtime.drainServerCommandsForActor(eid);
            returnCarriedInventoryMenuItem(player, false);
            ad.serverPlayerInvHashes.remove(eidKey);
            ad.serverPlayerInvGens.remove(eidKey);
            ad.serverItemDetails.removePlayer(eid, ad.runtime);
            ad.runtime.playerInvSync().removePlayer(eid);
            ad.bulkNet.onPlayerLeave(player);
        }
        // Dismount before PlayerList.remove saves playerdata or applies UNLOADED_WITH_PLAYER so a
        // non-saveable MarrowEntity (even nested under a saveable root vehicle) is never written
        // to RootVehicle and never removes saveable co-passengers or root vehicles.
        if (hasNonSaveableMarrowVehicle(player)) {
            player.stopRiding();
        }
    }

    private void sweepExpiredHandshakes(MinecraftServer srv) {
        long nowTick = Integer.toUnsignedLong(srv.getTickCount());
        long reqHash = runtime.requiredPackHash();
        if (reqHash == 0L) {
            pendingHandshakes.clear();
            return;
        }
        var it = pendingHandshakes.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (!VersionPolicy.isHandshakeExpired(nowTick, entry.getValue())) {
                continue;
            }
            it.remove();
            ServerPlayer p = srv.getPlayerList() != null ? srv.getPlayerList().getPlayer(entry.getKey()) : null;
            if (p != null && p.connection != null) {
                VersionPolicy.Verdict v = VersionPolicy.handshakeTimeoutVerdict(runtime.mcVersion(), reqHash);
                runtime.diagnostics().warn(v.code(), v.message());
                p.connection.disconnect(net.minecraft.network.chat.Component.literal(v.message()));
            }
        }
    }

    private void pushPlayerEvent(int kind, ServerPlayer player) {
        long entityId = liveEntityId(player.getId());
        int dim = dimensionId(player.level());
        byte[] rec = new byte[(int) HostAbi.EVENT_RECORD_BYTES];
        HostCoreRuntime.encodeEventRecord(rec, 0, kind, 0, (int) entityId, (int) (entityId >>> 32), dim);
        DualSpscRing.DualDomainRings r = runtime.rings();
        if (r == null || r.serverEvent == null || !r.serverEvent.tryPush(rec, 0, rec.length)) {
            HostDiagRing diag = runtime.diagnostics();
            if (diag != null) {
                diag.warn("AD264_SERVER_EVENT_FULL", "Dropped server event kind=" + kind);
            }
        }
    }
}
