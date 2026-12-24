package com.marrow.hostcore;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/**
 * Unified 16-slot virtual filesystem backed directly by {@code .clot}
 * {@code SECT_ASSET_VFS} (slot 4) and {@code SECT_DATA_ARENA} (slot 9).
 *
 * <p>Replaces separate client/server pack readers and fixes the legacy 1.7.10
 * omission where {@code data/*} entries were dropped. Serves both
 * {@code assets/<ns>/...} and {@code data/<ns>/...} with deterministic slot-0
 * precedence (slot 0 overrides slot 1, ..., slot 15), {@code O(log N)} unsigned
 * {@code xxh64} binary-search lookup with exact UTF-8 collision verification,
 * optional Minecraft 1.7.10 plural-to-singular texture fallback
 * ({@code textures/items/<x>} to {@code textures/item/<x>} and
 * {@code textures/blocks/<x>} to {@code textures/block/<x>}, including
 * {@code .png.mcmeta}), canonical synthesized {@code pack.mcmeta} matching
 * {@code packages/core/pack/lib.blood}, and strict path-traversal rejection.
 *
 * <p>Thread safety: point lookups and namespace/list queries read immutable
 * {@code volatile} snapshots without locking. Mount, unmount, and configuration
 * updates synchronize on an internal monitor and atomically publish a new
 * snapshot.
 */
public final class VirtualPackV2 {
    /** Maximum number of mounted {@code .clot} slots ({@code 0..255}). */
    public static final int MAX_SLOTS = HostCoreRuntime.MAX_CLOT_SLOTS;

    /** {@code .clot} section index for the sorted {@code xxh64} SoA asset index. */
    public static final int SECT_ASSET_VFS = 4;

    /** {@code .clot} section index for the shared immutable byte pool. */
    public static final int SECT_DATA_ARENA = HostCoreRuntime.SECT_DATA_ARENA;

    /** Byte stride of one {@code SECT_ASSET_VFS} SoA entry (32 bytes). */
    public static final int ASSET_ENTRY_STRIDE = 32;

    /** Canonical root path for Minecraft pack metadata. */
    public static final String PACK_MCMETA_PATH = "pack.mcmeta";

    /** Default pack description used when synthesizing {@code pack.mcmeta}. */
    public static final String DEFAULT_DESCRIPTION = "Marrow";

    /** Canonical {@code pack_format} for Minecraft 1.7.10. */
    public static final int PACK_FORMAT_1_7_10 = 1;

    /** Canonical {@code pack_format} for Minecraft 1.21.1. */
    public static final int PACK_FORMAT_1_21_1 = 34;

    /** Canonical {@code pack_format} for Minecraft 26.1.2. */
    public static final int PACK_FORMAT_26_1_2 = 84;

    /** Canonical {@code pack_format} for Minecraft 26.4.1. */
    public static final int PACK_FORMAT_26_4_1 = 104;

    /** Lower bound of {@code supported_formats} in synthesized modern {@code pack.mcmeta}. */
    public static final int PACK_MCMETA_MIN_FORMAT = 15;

    /** Upper bound of {@code supported_formats} in synthesized modern {@code pack.mcmeta}. */
    public static final int PACK_MCMETA_MAX_FORMAT = 99;

    /** Maximum byte length accepted for a single materialized asset or VFS section (64 MiB). */
    public static final long MAX_SECTION_BYTES = 64L * 1024L * 1024L;

    /** Maximum byte length accepted when loading a {@code SECT_DATA_ARENA} from file (256 MiB). */
    public static final long MAX_ARENA_LOAD_BYTES = 256L * 1024L * 1024L;

    /** Maximum UTF-8 byte length decoded for a single indexed VFS path. */
    public static final int MAX_PATH_BYTES = 4096;

    /** Maximum byte length accepted for one live in-memory dev asset override (16 MiB). */
    public static final int MAX_DEV_OVERRIDE_FILE_BYTES = 16 * 1024 * 1024;

    /** Maximum combined byte length retained across all live in-memory dev asset overrides (64 MiB). */
    public static final long MAX_DEV_OVERRIDE_TOTAL_BYTES = 64L * 1024L * 1024L;

    /** Thrown when a live dev asset override exceeds the per-file or total memory cap. */
    public static final class DevAssetLimitException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        /** Creates a limit exception with a user-facing diagnostic message. */
        public DevAssetLimitException(String message) {
            super(message);
        }
    }

    /** Maximum number of unloaded {@code SERVER_DATA} entries printed inline to stdout. */
    public static final int MAX_INLINE_UNLOADED_LOG = 10;

    /** Relative path under {@code gameDir} where the full unloaded {@code SERVER_DATA} list is written. */
    public static final String UNLOADED_SERVER_DATA_REL_PATH = ".marrow/unloaded-server-data.txt";

    private static final String PFX_ASSETS = "assets/";
    private static final String PFX_DATA = "data/";
    private static final String PFX_TEX_ITEMS = "textures/items/";
    private static final String PFX_TEX_BLOCKS = "textures/blocks/";
    private static final String PFX_TEX_ITEM = "textures/item/";
    private static final String PFX_TEX_BLOCK = "textures/block/";
    private static final String PFX_TEX_FLUID = "textures/fluid/";
    private static final String PFX_MC_TEXTURES = "assets/minecraft/textures/";
    private static final String PFX_WG_CONFIGURED = "worldgen/configured_feature/";
    private static final String PFX_WG_PLACED = "worldgen/placed_feature/";
    private static final String PFX_ENCHANTMENT = "enchantment/";
    private static final String PFX_DATA_MAPS = "data_maps/";
    private static final String PFX_NEOFORGE = "neoforge/";
    private static final String PFX_FORGE = "forge/";
    private static final String PFX_TRIM = "trim_";
    private static final String PFX_RECIPE = "recipe/";
    private static final String PFX_RECIPES = "recipes/";
    private static final String PFX_ADVANCEMENT = "advancement/";
    private static final String PFX_ADVANCEMENTS = "advancements/";
    private static final String PFX_LOOT_TABLE = "loot_table/";
    private static final String PFX_LOOT_TABLES = "loot_tables/";
    private static final String PFX_LOOT_TABLE_BLOCKS = "loot_table/blocks/";
    private static final String PFX_MARROW_LOOT_TABLE_BLOCKS = "marrow_loot_table/blocks/";
    private static final String PFX_TAGS = "tags/";
    private static final String PFX_TAGS_ITEM = "tags/item/";
    private static final String PFX_TAGS_ITEMS = "tags/items/";
    private static final String COLON_NEOFORGE = "neoforge:";
    private static final String COLON_FORGE = "forge:";
    private static final String KEY_FABRIC_LOAD_CONDITIONS = "fabric:load_conditions";
    private static final String KEY_QUILT_LOAD_CONDITIONS = "quilt:load_conditions";
    private static final int SD_KIND_NONE = 0;
    private static final int SD_KIND_RECIPE = 1;
    private static final int SD_KIND_ADVANCEMENT = 2;
    private static final int SD_KIND_LOOT_TABLE = 3;
    private static final int SD_KIND_MINECRAFT_RECIPE = 4;
    private static final int WG_KIND_NONE = 0;
    private static final int WG_KIND_CONFIGURED = 1;
    private static final int WG_KIND_PLACED = 2;
    private static final int WORLDGEN_MIN_Y = -2032;
    private static final int WORLDGEN_MAX_Y = 2031;

    // Sorted vanilla data/minecraft/worldgen/configured_feature/*.json stems for each supported
    // modern Minecraft version (verified against the stock client JARs in VirtualPackV2Test).
    private static final Set<String> VANILLA_1_21_1_CONFIGURED_FEATURES = Collections.unmodifiableSet(
        new HashSet<String>(Arrays.asList(
        "acacia", "amethyst_geode", "azalea_tree", "bamboo_no_podzol", "bamboo_some_podzol",
        "bamboo_vegetation", "basalt_blobs", "basalt_pillar", "birch", "birch_bees_0002", "birch_bees_002",
        "birch_bees_005", "birch_tall", "blackstone_blobs", "blue_ice", "bonus_chest", "cave_vine",
        "cave_vine_in_moss", "cherry", "cherry_bees_005", "chorus_plant", "clay_pool_with_dripleaves",
        "clay_with_dripleaves", "crimson_forest_vegetation", "crimson_forest_vegetation_bonemeal",
        "crimson_fungus", "crimson_fungus_planted", "dark_forest_vegetation", "dark_oak", "delta",
        "desert_well", "disk_clay", "disk_grass", "disk_gravel", "disk_sand", "dripleaf", "dripstone_cluster",
        "end_gateway_delayed", "end_gateway_return", "end_island", "end_platform", "end_spike", "fancy_oak",
        "fancy_oak_bees", "fancy_oak_bees_0002", "fancy_oak_bees_002", "fancy_oak_bees_005", "flower_cherry",
        "flower_default", "flower_flower_forest", "flower_meadow", "flower_plain", "flower_swamp",
        "forest_flowers", "forest_rock", "fossil_coal", "fossil_diamonds", "freeze_top_layer", "glow_lichen",
        "glowstone_extra", "huge_brown_mushroom", "huge_red_mushroom", "ice_patch", "ice_spike",
        "iceberg_blue", "iceberg_packed", "jungle_bush", "jungle_tree", "jungle_tree_no_vine", "kelp",
        "lake_lava", "large_basalt_columns", "large_dripstone", "lush_caves_clay", "mangrove",
        "mangrove_vegetation", "meadow_trees", "mega_jungle_tree", "mega_pine", "mega_spruce", "monster_room",
        "moss_patch", "moss_patch_bonemeal", "moss_patch_ceiling", "moss_vegetation",
        "mushroom_island_vegetation", "nether_sprouts", "nether_sprouts_bonemeal", "oak", "oak_bees_0002",
        "oak_bees_002", "oak_bees_005", "ore_ancient_debris_large", "ore_ancient_debris_small",
        "ore_andesite", "ore_blackstone", "ore_clay", "ore_coal", "ore_coal_buried", "ore_copper_large",
        "ore_copper_small", "ore_diamond_buried", "ore_diamond_large", "ore_diamond_medium",
        "ore_diamond_small", "ore_diorite", "ore_dirt", "ore_emerald", "ore_gold", "ore_gold_buried",
        "ore_granite", "ore_gravel", "ore_gravel_nether", "ore_infested", "ore_iron", "ore_iron_small",
        "ore_lapis", "ore_lapis_buried", "ore_magma", "ore_nether_gold", "ore_quartz", "ore_redstone",
        "ore_soul_sand", "ore_tuff", "patch_berry_bush", "patch_brown_mushroom", "patch_cactus",
        "patch_crimson_roots", "patch_dead_bush", "patch_fire", "patch_grass", "patch_grass_jungle",
        "patch_large_fern", "patch_melon", "patch_pumpkin", "patch_red_mushroom", "patch_soul_fire",
        "patch_sugar_cane", "patch_sunflower", "patch_taiga_grass", "patch_tall_grass", "patch_waterlily",
        "pile_hay", "pile_ice", "pile_melon", "pile_pumpkin", "pile_snow", "pine", "pointed_dripstone",
        "rooted_azalea_tree", "sculk_patch_ancient_city", "sculk_patch_deep_dark", "sculk_vein", "sea_pickle",
        "seagrass_mid", "seagrass_short", "seagrass_simple", "seagrass_slightly_less_short", "seagrass_tall",
        "single_piece_of_grass", "small_basalt_columns", "spore_blossom", "spring_lava_frozen",
        "spring_lava_nether", "spring_lava_overworld", "spring_nether_closed", "spring_nether_open",
        "spring_water", "spruce", "super_birch_bees", "super_birch_bees_0002", "swamp_oak", "tall_mangrove",
        "trees_birch_and_oak", "trees_flower_forest", "trees_grove", "trees_jungle",
        "trees_old_growth_pine_taiga", "trees_old_growth_spruce_taiga", "trees_plains", "trees_savanna",
        "trees_sparse_jungle", "trees_taiga", "trees_water", "trees_windswept_hills", "twisting_vines",
        "twisting_vines_bonemeal", "underwater_magma", "vines", "void_start_platform",
        "warm_ocean_vegetation", "warped_forest_vegetation", "warped_forest_vegetation_bonemeal",
        "warped_fungus", "warped_fungus_planted", "weeping_vines"
        ))
    );

    private static final Set<String> VANILLA_26_1_2_CONFIGURED_FEATURES = Collections.unmodifiableSet(
        new HashSet<String>(Arrays.asList(
        "acacia", "amethyst_geode", "azalea_tree", "bamboo_no_podzol", "bamboo_some_podzol",
        "bamboo_vegetation", "basalt_blobs", "basalt_pillar", "berry_bush", "birch", "birch_bees_0002",
        "birch_bees_0002_leaf_litter", "birch_bees_002", "birch_bees_005", "birch_leaf_litter", "birch_tall",
        "blackstone_blobs", "blue_ice", "bonus_chest", "brown_mushroom", "bush", "cactus", "cave_vine",
        "cave_vine_in_moss", "cherry", "cherry_bees_005", "chorus_plant", "clay_pool_with_dripleaves",
        "clay_with_dripleaves", "crimson_forest_vegetation", "crimson_forest_vegetation_bonemeal",
        "crimson_fungus", "crimson_fungus_planted", "crimson_roots", "dark_forest_vegetation", "dark_oak",
        "dark_oak_leaf_litter", "dead_bush", "delta", "desert_well", "disk_clay", "disk_grass", "disk_gravel",
        "disk_sand", "dripleaf", "dripstone_cluster", "dry_grass", "end_gateway_delayed",
        "end_gateway_return", "end_island", "end_platform", "end_spike", "fallen_birch_tree",
        "fallen_jungle_tree", "fallen_oak_tree", "fallen_spruce_tree", "fallen_super_birch_tree", "fancy_oak",
        "fancy_oak_bees", "fancy_oak_bees_0002_leaf_litter", "fancy_oak_bees_002", "fancy_oak_bees_005",
        "fancy_oak_leaf_litter", "firefly_bush", "flower_cherry", "flower_default", "flower_flower_forest",
        "flower_meadow", "flower_pale_garden", "flower_plain", "flower_swamp", "forest_flowers",
        "forest_rock", "fossil_coal", "fossil_diamonds", "freeze_top_layer", "glow_lichen", "glowstone_extra",
        "grass", "grass_jungle", "huge_brown_mushroom", "huge_red_mushroom", "ice_patch", "ice_spike",
        "iceberg_blue", "iceberg_packed", "jungle_bush", "jungle_tree", "jungle_tree_no_vine", "kelp",
        "lake_lava", "large_basalt_columns", "large_dripstone", "large_fern", "leaf_litter",
        "lush_caves_clay", "mangrove", "mangrove_vegetation", "meadow_trees", "mega_jungle_tree", "mega_pine",
        "mega_spruce", "melon", "monster_room", "moss_patch", "moss_patch_bonemeal", "moss_patch_ceiling",
        "moss_vegetation", "mushroom_island_vegetation", "nether_sprouts", "nether_sprouts_bonemeal", "oak",
        "oak_bees_0002_leaf_litter", "oak_bees_002", "oak_bees_005", "oak_leaf_litter",
        "ore_ancient_debris_large", "ore_ancient_debris_small", "ore_andesite", "ore_blackstone", "ore_clay",
        "ore_coal", "ore_coal_buried", "ore_copper_large", "ore_copper_small", "ore_diamond_buried",
        "ore_diamond_large", "ore_diamond_medium", "ore_diamond_small", "ore_diorite", "ore_dirt",
        "ore_emerald", "ore_gold", "ore_gold_buried", "ore_granite", "ore_gravel", "ore_gravel_nether",
        "ore_infested", "ore_iron", "ore_iron_small", "ore_lapis", "ore_lapis_buried", "ore_magma",
        "ore_nether_gold", "ore_quartz", "ore_redstone", "ore_soul_sand", "ore_tuff", "pale_forest_flower",
        "pale_garden_vegetation", "pale_moss_patch", "pale_moss_patch_bonemeal", "pale_moss_vegetation",
        "pale_oak", "pale_oak_bonemeal", "pale_oak_creaking", "patch_fire", "patch_soul_fire", "pile_hay",
        "pile_ice", "pile_melon", "pile_pumpkin", "pile_snow", "pine", "pointed_dripstone", "pumpkin",
        "red_mushroom", "rooted_azalea_tree", "sculk_patch_ancient_city", "sculk_patch_deep_dark",
        "sculk_vein", "sea_pickle", "seagrass_mid", "seagrass_short", "seagrass_slightly_less_short",
        "seagrass_tall", "small_basalt_columns", "spore_blossom", "spring_lava_frozen", "spring_lava_nether",
        "spring_lava_overworld", "spring_nether_closed", "spring_nether_open", "spring_water", "spruce",
        "sugar_cane", "sunflower", "super_birch_bees", "super_birch_bees_0002", "swamp_oak", "taiga_grass",
        "tall_grass", "tall_mangrove", "trees_badlands", "trees_birch", "trees_birch_and_oak_leaf_litter",
        "trees_flower_forest", "trees_grove", "trees_jungle", "trees_old_growth_pine_taiga",
        "trees_old_growth_spruce_taiga", "trees_plains", "trees_savanna", "trees_snowy",
        "trees_sparse_jungle", "trees_taiga", "trees_water", "trees_windswept_hills", "twisting_vines",
        "twisting_vines_bonemeal", "underwater_magma", "vines", "void_start_platform",
        "warm_ocean_vegetation", "warped_forest_vegetation", "warped_forest_vegetation_bonemeal",
        "warped_fungus", "warped_fungus_planted", "waterlily", "weeping_vines", "wildflower"
        ))
    );

    /** Returns the unmodifiable set of built-in vanilla configured_feature stems for {@code mcVersion}. */
    static Set<String> builtinVanillaConfiguredFeatures(int mcVersion) {
        if (mcVersion == HostAbi.MC_1_21_1) {
            return VANILLA_1_21_1_CONFIGURED_FEATURES;
        }
        if (mcVersion == HostAbi.MC_26_1_2) {
            return VANILLA_26_1_2_CONFIGURED_FEATURES;
        }
        return Collections.emptySet();
    }

    /** Returns {@code true} when {@code normalizedId} is a verified built-in vanilla configured feature for {@code mcVersion}. */
    static boolean isBuiltinVanillaConfiguredFeature(int mcVersion, String normalizedId) {
        if (normalizedId == null) {
            return false;
        }
        String prefix = NS_MINECRAFT + ":";
        if (!normalizedId.startsWith(prefix)) {
            return false;
        }
        return builtinVanillaConfiguredFeatures(mcVersion).contains(normalizedId.substring(prefix.length()));
    }
    private static final int MAX_MCNT_BLOCKS = 1_000_000;
    private static final String PFX_TEXTURES = "textures/";
    private static final String PFX_BLOCKSTATES = "blockstates/";
    private static final String PFX_MODELS = "models/";
    private static final String PFX_ITEMS = "items/";
    private static final String PFX_MODELS_BLOCK = "models/block/";
    private static final String PFX_MODELS_ITEM = "models/item/";
    private static final String PFX_MODELS_FALLBACK = "models/marrow_fallback/";
    private static final String PATH_ATLAS_BLOCKS = "atlases/blocks.json";
    private static final String PFX_SPRITE_ITEM = "item/";
    private static final String PFX_SPRITE_BLOCK = "block/";
    private static final String PFX_MARROW_ITEM_ALIAS = "block/marrow_item_alias/";
    private static final String ATLAS_SOURCE_SINGLE = "minecraft:single";
    private static final String SFX_JSON = ".json";
    private static final String SFX_PNG = ".png";
    private static final String SFX_MCMETA = ".mcmeta";
    private static final String SFX_PNG_MCMETA = ".png.mcmeta";
    private static final String NS_MINECRAFT = "minecraft";
    private static final String NS_NEOFORGE = "neoforge";
    private static final String NS_FORGE = "forge";
    private static final String NS_COMMON = "c";
    private static final String NS_MARROW = "marrow";
    private static final String PFX_MARROW_ENCHANT_MASK_TAG = PFX_TAGS_ITEM + "enchantable/mask_";
    private static final int MAX_REGISTRY_JSON_DEPTH = 128;
    private static final int MAX_MODEL_JSON_DEPTH = 64;
    private static final int MAX_MODEL_FLATTEN_DEPTH = 8;
    private static final int MAX_EMPTY_PARENT_DEPTH = 4;
    private static final int MAX_MODEL_CACHE_ENTRIES = 16384;
    private static final String LOADER_NEOFORGE_COMPOSITE = "neoforge:composite";
    private static final String LOADER_NEOFORGE_FLUID_CONTAINER = "neoforge:fluid_container";
    private static final String LOADER_NEOFORGE_SEPARATE_TRANSFORMS = "neoforge:separate_transforms";
    private static final String PARENT_BUILTIN_ENTITY = "builtin/entity";
    private static final String PARENT_MC_BUILTIN_ENTITY = "minecraft:builtin/entity";
    private static final String PARENT_ITEM_TEMPLATE_SKULL = "item/template_skull";
    private static final String PARENT_MC_ITEM_TEMPLATE_SKULL = "minecraft:item/template_skull";
    private static final String PARENT_NEOFORGE_BUCKET = "neoforge:item/bucket";
    private static final String PARENT_BLOCK_BASE = "block/block";
    private static final String PARENT_MC_BLOCK_BASE = "minecraft:block/block";
    private static final String PARENT_BLOCK_CUBE = "block/cube";
    private static final String PARENT_MC_BLOCK_CUBE = "minecraft:block/cube";
    private static final String PARENT_ITEM_GENERATED = "item/generated";
    private static final String PARENT_MC_ITEM_GENERATED = "minecraft:item/generated";
    private static final String PARENT_ITEM_HANDHELD = "item/handheld";
    private static final String PARENT_MC_ITEM_HANDHELD = "minecraft:item/handheld";
    private static final String PARENT_BLOCK_CUBE_ALL = "block/cube_all";
    private static final String PARENT_MC_BLOCK_CUBE_ALL = "minecraft:block/cube_all";
    private static final double MIN_UV_COORD = 0.0;
    private static final double MAX_UV_COORD = 16.0;
    private static final int MAX_OVERRIDE_CHAIN_DEPTH = 32;
    private static final int MAX_OVERRIDE_CHAIN_VISITS = 64;
    private static final int MAX_LEGACY_CLASSPATH_BYTES = 4 * 1024 * 1024;
    private static final String SFX_BUCKET = "_bucket";
    private static final String PATH_MODEL_ITEM_BUCKET = "models/item/bucket.json";
    private static final String PATH_MODEL_BUILTIN_ENTITY = "models/builtin/entity.json";
    private static final String PFX_TEX_LIQUID = "textures/liquid/";
    private static final String TEX_MC_ITEM_BUCKET = "minecraft:item/bucket";
    private static final String TEX_MC_ITEM_STICK = "minecraft:item/stick";
    private static final String TEX_MC_BLOCK_STONE = "minecraft:block/stone";
    private static final String REL17_BUCKET_EMPTY = "textures/items/bucket_empty.png";
    private static final byte[] SYNTH_NEOFORGE_BUCKET_MODEL = utf8(
        "{\"parent\":\"minecraft:item/generated\",\"textures\":{\"layer0\":\"minecraft:item/bucket\"}}"
    );
    private static final String PATH_MODEL_BLOCK_CHAIN = "models/block/chain.json";
    private static final String PATH_MODEL_ITEM_CHAIN = "models/item/chain.json";
    private static final String REF_BLOCK_CHAIN = "block/chain";
    private static final String REF_ITEM_CHAIN = "item/chain";
    private static final String REF_MC_BLOCK_IRON_CHAIN = "minecraft:block/iron_chain";
    private static final String REF_MC_ITEM_IRON_CHAIN = "minecraft:item/iron_chain";
    private static final byte[] SYNTH_MC26_BLOCK_CHAIN_MODEL = utf8(
        "{\"parent\":\"minecraft:block/iron_chain\"}"
    );
    private static final byte[] SYNTH_MC26_ITEM_CHAIN_MODEL = utf8(
        "{\"parent\":\"minecraft:item/iron_chain\"}"
    );
    private static final byte[] SYNTH_MC26_BUILTIN_ENTITY_MODEL = utf8(
        "{\"textures\":{\"particle\":\"minecraft:block/stone\"}}"
    );
    private static final String[] PREFERRED_TEXTURE_KEYS = {
        "particle", "all", "frame", "base", "front", "side"
    };
    private static final String[] CUBE_ALL_ALIAS_KEYS = {
        "particle", "down", "up", "north", "south", "west", "east"
    };
    private static final String KEY_CUSTOM_DATA = "custom_data";
    private static final String KEY_MC_CUSTOM_DATA = "minecraft:custom_data";
    private static final String KEY_COMPONENTS = "components";
    private static final String KEY_PREDICATES = "predicates";
    private static final int MAX_LEGACY_MODEL_DEPTH = 16;
    private static final int MAX_LEGACY_MODEL_VISITS = 64;
    private static final int MAX_LEGACY_BLOCKSTATE_MODELS = 32;
    private static final int MAX_LEGACY_TEX_CACHE_ENTRIES = 16384;
    private static final int MAX_LEGACY_SOUNDS_CACHE_ENTRIES = 1024;
    private static final String PATH_SOUNDS_JSON = "sounds.json";
    private static final byte[] SFX_SOUNDS_JSON_BYTES = PATH_SOUNDS_JSON.getBytes(StandardCharsets.UTF_8);
    private static final String PFX_SOUNDS = "sounds/";
    private static final String SFX_OGG = ".ogg";
    private static final String SOUND_TYPE_FILE = "file";
    private static final String SOUND_TYPE_EVENT = "event";
    private static final String LEGACY_TEX_MISS = "";
    private static final String[] LEGACY_TEXTURE_PRIORITY = {
        "front", "layer0", "all", "base", "side", "north", "top", "end",
        "texture", "frame", "lever", "up", "bottom", "particle", "0"
    };
    private static final String[] LEGACY_TRAPDOOR_SUFFIXES = {
        "_trapdoor_bottom", "_trapdoor_top", "_trapdoor_open", "_trapdoor"
    };
    private static final String[] LEGACY_SHAPE_SUFFIXES = {
        "_pressure_plate_down", "_pressure_plate",
        "_fence_gate_wall_open", "_fence_gate_wall", "_fence_gate_open", "_fence_gate",
        "_fence_post", "_fence_side", "_fence_inventory", "_fence",
        "_wall_side_tall", "_wall_post", "_wall_side", "_wall_inventory", "_wall",
        "_stairs_inner", "_stairs_outer", "_stairs",
        "_slab_top", "_slab",
        "_button_pressed", "_button_inventory", "_button"
    };
    private static final Map<String, String> LEGACY_VANILLA_WOOD_PLANKS = buildLegacyVanillaWoodPlanks();
    private static final Map<String, String> LEGACY_VANILLA_BLOCK_ICONS = buildLegacyVanillaBlockIcons();
    private static final String[] LEGACY_NESTED_BLOCK_PROBES = {
        "front", "front_active", "inactive", "active", "all", "base", "side", "top", "0"
    };
    private static final String[] LEGACY_DYED_FAMILY_FALLBACKS = {
        "base", "front", "all"
    };
    private static final String[] CANONICAL_DYE_PREFIXES = {
        "white", "orange", "magenta", "light_blue",
        "yellow", "lime", "pink", "gray",
        "light_gray", "cyan", "purple", "blue",
        "brown", "green", "red", "black"
    };
    private static final byte[] MODEL_UNMODIFIED = new byte[0];

    private static final Set<String> REGISTRY_DATA_DIRS = Collections.unmodifiableSet(
        new HashSet<String>(Arrays.asList(
            "worldgen/",
            "biome/",
            "dimension/",
            "dimension_type/",
            "damage_type/",
            "enchantment/",
            "enchantment_provider/",
            "trim_pattern/",
            "trim_material/",
            "painting_variant/",
            "wolf_variant/",
            "wolf_sound_variant/",
            "cat_variant/",
            "cow_variant/",
            "pig_variant/",
            "chicken_variant/",
            "frog_variant/",
            "jukebox_song/",
            "banner_pattern/",
            "chat_type/",
            "instrument/",
            "trial_spawner/",
            "dialog/",
            "test_environment/",
            "test_instance/",
            "zombie_nautilus_variant/",
            "timeline/",
            "villager_trade/",
            "trade_set/",
            "world_clock/"
        ))
    );

    private static final byte[] CLOT_MAGIC = { 'C', 'L', 'O', 'T', 'I', 'M', 'G', '1' };
    private static final int CLOT_FORMAT_VERSION = 1;
    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private final Object lock = new Object();
    private final int mcVersion;
    private final boolean legacyPluralFallback;
    private final String description;
    private final byte[] synthesizedMeta;
    private final Slot[] slots = new Slot[MAX_SLOTS];
    private final Set<String> extraClientNs = new LinkedHashSet<String>();
    private final Set<String> extraServerNs = new LinkedHashSet<String>();
    private int lastLoggedDeferredTotal;
    private int lastLoggedDeferredRegistry;
    private int lastLoggedDeferredCodec;
    private int lastLoggedDeferredTransitive;
    private int lastLoggedDeferredRecipe;
    private int lastLoggedDeferredAdvancement;
    private int lastLoggedDeferredLoot;
    private int lastLoggedDeferredHash;
    private volatile Path gameDir;
    private volatile long requiredPackHash;

    private volatile Map<String, byte[]> devOverrides = Collections.emptyMap();
    private long devOverrideBytes;
    private volatile Slot[] slotsSnapshot = new Slot[MAX_SLOTS];
    private volatile PublishedSlots publishedSlots = new PublishedSlots(slotsSnapshot, devOverrides);
    private volatile IndexSnapshot indexSnapshot;

    /** Creates an empty pack targeting Minecraft 1.21.1 with default description {@code "Marrow"}. */
    public VirtualPackV2() {
        this(HostAbi.MC_1_21_1, DEFAULT_DESCRIPTION, false);
    }

    /**
     * Creates an empty pack targeting {@code mcVersion} with default description {@code "Marrow"}.
     * Legacy plural texture fallback is enabled automatically for {@link HostAbi#MC_1_7_10}.
     */
    public VirtualPackV2(int mcVersion) {
        this(mcVersion, DEFAULT_DESCRIPTION, mcVersion == HostAbi.MC_1_7_10);
    }

    /**
     * Creates an empty pack targeting {@code mcVersion} and custom synthesized metadata
     * {@code description}. Legacy plural texture fallback is enabled automatically for
     * {@link HostAbi#MC_1_7_10}.
     */
    public VirtualPackV2(int mcVersion, String description) {
        this(mcVersion, description, mcVersion == HostAbi.MC_1_7_10);
    }

    /**
     * Creates an empty pack with explicit Minecraft version, synthesized {@code pack.mcmeta}
     * description, and 1.7.10 plural texture fallback toggle.
     */
    public VirtualPackV2(int mcVersion, String description, boolean legacyPluralFallback) {
        packFormatForMc(mcVersion);
        this.mcVersion = mcVersion;
        this.description = Objects.requireNonNull(description, "description");
        this.legacyPluralFallback = legacyPluralFallback;
        this.synthesizedMeta = synthesizePackMcmeta(mcVersion, description);
    }

    /** Returns the packed Minecraft version code configured for this pack. */
    public int mcVersion() {
        return mcVersion;
    }

    /** Returns the canonical {@code pack_format} for this pack's Minecraft version. */
    public int packFormat() {
        return packFormatForMc(mcVersion);
    }

    /** Returns {@code true} when 1.7.10 plural-to-singular texture fallback is enabled. */
    public boolean isLegacyPluralFallbackEnabled() {
        return legacyPluralFallback;
    }

    /** Returns the configured fallback description embedded in synthesized {@code pack.mcmeta}. */
    public String description() {
        return description;
    }

    /**
     * Sets the instance game directory used to write
     * {@code <gameDir>/.marrow/unloaded-server-data.txt} when one or more
     * {@code SERVER_DATA} entries are not loaded. Pass {@code null} to disable
     * writing the report file.
     */
    public void setGameDir(Path gameDir) {
        this.gameDir = gameDir == null ? null : gameDir.toAbsolutePath().normalize();
    }

    /**
     * Returns the canonical Minecraft {@code pack_format} for {@code mcVersion}
     * ({@code 1} for 1.7.10, {@code 34} for 1.21.1, {@code 84} for 26.1.2, {@code 104} for 26.4.1).
     *
     * @throws IllegalArgumentException if {@code mcVersion} is not a supported Marrow ruleset code.
     */
    public static int packFormatForMc(int mcVersion) {
        switch (mcVersion) {
            case HostAbi.MC_1_7_10:
                return PACK_FORMAT_1_7_10;
            case HostAbi.MC_1_21_1:
                return PACK_FORMAT_1_21_1;
            case HostAbi.MC_26_1_2:
                return PACK_FORMAT_26_1_2;
            case HostAbi.MC_26_4_1:
                return PACK_FORMAT_26_4_1;
            default:
                throw new IllegalArgumentException("Unsupported Minecraft version code: " + mcVersion);
        }
    }

    /**
     * Builds the canonical synthesized {@code pack.mcmeta} JSON matching
     * {@code packages/core/pack/lib.blood}'s {@code pack_mcmeta_json}.
     * Emits {@code supported_formats} ({@code 15..99}) alongside {@code min_format} ({@code 15})
     * and {@code max_format} ({@code 99}) for 1.21.1 and 26.1.2, and omits them for 1.7.10
     * where only {@code pack_format} and {@code description} apply.
     */
    public static String synthesizePackMcmetaJson(int mcVersion, String description) {
        Objects.requireNonNull(description, "description");
        int fmt = packFormatForMc(mcVersion);
        StringBuilder sb = new StringBuilder(160 + description.length());
        sb.append("{\"pack\":{\"pack_format\":").append(fmt);
        if (mcVersion != HostAbi.MC_1_7_10) {
            int maxFmt = mcVersion == HostAbi.MC_26_4_1
                ? Math.max(fmt, 129)
                : (fmt > PACK_MCMETA_MAX_FORMAT ? fmt : PACK_MCMETA_MAX_FORMAT);
            sb.append(",\"supported_formats\":{\"min_inclusive\":")
                .append(PACK_MCMETA_MIN_FORMAT)
                .append(",\"max_inclusive\":")
                .append(maxFmt)
                .append("},\"min_format\":")
                .append(PACK_MCMETA_MIN_FORMAT)
                .append(",\"max_format\":")
                .append(maxFmt);
        }
        sb.append(",\"description\":\"");
        appendJsonEscaped(sb, description);
        sb.append("\"}}");
        return sb.toString();
    }

    /** Returns UTF-8 bytes of the canonical synthesized {@code pack.mcmeta} with description {@code "Marrow"}. */
    public static byte[] synthesizePackMcmeta(int mcVersion) {
        return synthesizePackMcmeta(mcVersion, DEFAULT_DESCRIPTION);
    }

    /** Returns UTF-8 bytes of the canonical synthesized {@code pack.mcmeta}. */
    public static byte[] synthesizePackMcmeta(int mcVersion, String description) {
        return synthesizePackMcmetaJson(mcVersion, description).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Maps Minecraft 1.7.10 plural texture paths ({@code textures/items/<x>},
     * {@code textures/blocks/<x>}, including {@code .png.mcmeta}) to 1.13+ singular
     * paths ({@code textures/item/<x>}, {@code textures/block/<x>}).
     * Returns {@code null} for all other paths.
     */
    public static String mapLegacyTexturePath(String path) {
        if (path == null) {
            return null;
        }
        if (path.startsWith(PFX_TEX_ITEMS) && path.length() > PFX_TEX_ITEMS.length()) {
            return PFX_TEX_ITEM + path.substring(PFX_TEX_ITEMS.length());
        }
        if (path.startsWith(PFX_TEX_BLOCKS) && path.length() > PFX_TEX_BLOCKS.length()) {
            return PFX_TEX_BLOCK + path.substring(PFX_TEX_BLOCKS.length());
        }
        return null;
    }

    /**
     * Resolves a normalized block identifier (such as {@code "minecraft:block/oak_planks"},
     * {@code "minecraft:oak_planks"}, or a mod block id whose model/blockstate references a
     * vanilla block or texture) to its Minecraft 1.7.10 vanilla {@code IIconRegister} block
     * texture name (such as {@code "planks_oak"}).
     *
     * <p>For non-{@code minecraft} block identifiers, returns {@code null} whenever the mounted
     * VFS already provides a matching block or fluid texture so mod-owned textures stay in use.
     * Also returns {@code null} for unsafe identifiers or unrecognized targets.
     */
    public String resolveLegacy17VanillaTextureName(String normBlockId) {
        if (normBlockId == null || normBlockId.isEmpty()) {
            return null;
        }
        int colon = normBlockId.indexOf(':');
        if (colon == 0) {
            return null;
        }
        String ns = colon < 0 ? NS_MINECRAFT : normBlockId.substring(0, colon);
        String id = colon < 0 ? normBlockId : normBlockId.substring(colon + 1);
        if (!isSafeNamespace(ns) || !isSafePath(id)) {
            return null;
        }
        if (NS_MINECRAFT.equals(ns)) {
            String sub = id.startsWith(PFX_SPRITE_BLOCK) ? id.substring(PFX_SPRITE_BLOCK.length()) : id;
            if (!isSafePath(sub)) {
                return null;
            }
            String icon = mapModernVanillaBlockTo17IconName(sub);
            if (icon != null) {
                return icon;
            }
            return mapModernVanillaModelTo17BlockIconName(PFX_SPRITE_BLOCK + sub);
        }
        PublishedSlots pub = publishedSlots;
        String basePngPath = PFX_TEX_BLOCKS + id + SFX_PNG;
        if (findDirectOrFlatLegacyTexture(pub.slots, ns, basePngPath) != null
            || computeExtendedLegacyTexture(pub, ns, basePngPath) != null
            || probeLegacyBlockFluidInVfs(pub.slots, ns, id) != null) {
            return null;
        }
        LinkedHashSet<String> vanillaTexRefs = new LinkedHashSet<String>();
        LinkedHashSet<String> vanillaModelRefs = new LinkedHashSet<String>();
        collectLegacyVanillaCandidates(pub, ns, id, true, vanillaTexRefs, vanillaModelRefs);
        for (String sub : vanillaTexRefs) {
            String icon = mapModernVanillaTextureTo17BlockIconName(sub);
            if (icon != null) {
                return icon;
            }
        }
        for (String sub : vanillaModelRefs) {
            String icon = mapModernVanillaModelTo17BlockIconName(sub);
            if (icon != null) {
                return icon;
            }
        }
        return null;
    }

    /**
     * Validates a single path segment: non-null, non-empty, not {@code "."} or {@code ".."},
     * and free of NUL, {@code '/'}, {@code '\\'}, and UTF-16 surrogates.
     */
    public static boolean isSafeSegment(String segment) {
        if (segment == null || segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
            return false;
        }
        for (int i = 0; i < segment.length(); i++) {
            char ch = segment.charAt(i);
            if (ch == 0 || ch == '/' || ch == '\\' || Character.isSurrogate(ch)) {
                return false;
            }
        }
        return true;
    }

    /** Validates a Minecraft resource namespace segment (must also exclude {@code ':'}). */
    public static boolean isSafeNamespace(String namespace) {
        return isSafeSegment(namespace) && namespace.indexOf(':') < 0;
    }

    /**
     * Validates a slash-delimited relative resource path: no leading or trailing {@code '/'},
     * no empty segments ({@code "//"}), no {@code "."} or {@code ".."} traversal segments,
     * and no NUL, {@code '\\'}, {@code ':'}, or UTF-16 surrogate code units.
     * Literal {@code ".."} inside a segment name (such as {@code "a..b/c.png"}) is permitted.
     */
    public static boolean isSafePath(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        int len = path.length();
        if (path.charAt(0) == '/' || path.charAt(len - 1) == '/') {
            return false;
        }
        int start = 0;
        for (int i = 0; i <= len; i++) {
            if (i == len || path.charAt(i) == '/') {
                int segLen = i - start;
                if (segLen == 0
                    || (segLen == 1 && path.charAt(start) == '.')
                    || (segLen == 2 && path.charAt(start) == '.' && path.charAt(start + 1) == '.')) {
                    return false;
                }
                start = i + 1;
            } else {
                char ch = path.charAt(i);
                if (ch == 0 || ch == '\\' || ch == ':' || Character.isSurrogate(ch)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Validates a full VFS key (either a safe slash-delimited path such as
     * {@code "assets/ember/a.png"} / {@code "pack.mcmeta"}, or a legacy
     * {@code "<ns>:<path>"} key with a safe namespace and safe path).
     */
    public static boolean isSafeKey(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        int colon = key.indexOf(':');
        if (colon < 0) {
            return isSafePath(key);
        }
        return isSafeNamespace(key.substring(0, colon)) && isSafePath(key.substring(colon + 1));
    }

    /**
     * Checks whether a canonical {@code data/<namespace>/<relativePath>} entry can be safely
     * served to unmodified vanilla Minecraft's {@code SERVER_DATA} loader and
     * {@code RegistryDataLoader}.
     *
     * <p>Applies strictly to {@code SERVER_DATA} paths; non-{@code data/} paths (such as
     * {@code assets/...} or {@code pack.mcmeta}) are unaffected and return {@code true}.
     * Direct VFS reads via {@link #getRaw(String)} and native Blood {@code SECT_ASSET_VFS}
     * lookups bypass this filter completely.
     *
     * <p>Rejects loader-only namespaces and paths ({@code data/neoforge/**},
     * {@code data/forge/**}, {@code data/c/data_maps/**}, {@code data/<ns>/neoforge/**},
     * {@code data/<ns>/forge/**}), ALL non-{@code minecraft:} entries inside any vanilla
     * {@code RegistryDataLoader} directory (such as {@code damage_type/**}, {@code worldgen/**},
     * {@code dimension/**}, {@code dimension_type/**}, {@code enchantment_provider/**},
     * {@code trim_*}, {@code painting_variant/**}, {@code wolf_variant/**}, {@code jukebox_song/**},
     * {@code banner_pattern/**}, {@code chat_type/**}) because non-{@code minecraft:} entries in
     * those vanilla dynamic registries mark the world {@code Lifecycle.experimental()} and open
     * {@code BackupConfirmScreen}. Data-driven {@code enchantment/*.json} entries (in non-loader
     * namespaces) are permitted when their namespace and extension-free stem form a valid
     * Minecraft resource identifier within {@link #MAX_PATH_BYTES} and their payload is a valid
     * vanilla enchantment JSON object (with required fields, types, and ranges, only vanilla
     * codecs/effect keys, and no {@code neoforge:}/{@code forge:} keys), plus any
     * {@code minecraft:} {@code RegistryDataLoader} JSON that is valid UTF-8/JSON without
     * non-{@code minecraft:} codec/serializer types (and, for {@code enchantment/*.json}, the same
     * identifier and schema requirements). Non-loader
     * {@code worldgen/configured_feature/*.json} (vanilla {@code ore}, {@code scattered_ore},
     * {@code disk}, {@code replace_single_block}, {@code netherrack_replace_blobs}, and
     * {@code simple_block}) and {@code worldgen/placed_feature/*.json} entries are also permitted
     * when strictly matching vanilla schemas with zero loader-prefixed or custom codec keys.
     * Standard {@code tags}, {@code loot_table}, {@code recipe}, {@code advancement}, and
     * {@code marrow_recipe} entries return {@code true}.
     */
    public static boolean isSafeVanillaServerData(String path, byte[] bytes) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        if (!path.startsWith(PFX_DATA)) {
            return true;
        }
        int sep = path.indexOf('/', PFX_DATA.length());
        if (sep <= PFX_DATA.length() || sep + 1 >= path.length()) {
            return false;
        }
        String ns = path.substring(PFX_DATA.length(), sep);
        String rel = path.substring(sep + 1);
        if (isUnconditionallyExcludedServerData(ns, rel) || isNonMinecraftRegistryData(ns, rel, true)) {
            return false;
        }
        if (isRegistryDataLoaderPath(rel)) {
            boolean isEnchantment = rel.startsWith(PFX_ENCHANTMENT);
            int wgKind = worldgenFeatureKind(rel);
            if (isEnchantment && !isValidEnchantmentJson(ns, rel)) {
                return false;
            }
            if (wgKind != WG_KIND_NONE && !isValidWorldgenFeatureJson(ns, rel)) {
                return false;
            }
            RegistryJsonScan scan = scanRegistryJson(bytes, isEnchantment, wgKind, !NS_MINECRAFT.equals(ns), 0, null);
            return !scan.invalid && !scan.hasCustomCodec;
        }
        int kind = classifyServerDataEntry(ns, rel);
        if (kind != SD_KIND_NONE) {
            return !shouldDeferServerDataEntry(kind, bytes, 0, null, null, null);
        }
        return true;
    }

    /**
     * Mounts raw immutable {@code SECT_ASSET_VFS} and {@code SECT_DATA_ARENA} byte arrays into
     * {@code slot} ({@code 0..255}). Callers must not mutate the supplied arrays after mounting.
     *
     * @throws IllegalArgumentException if {@code slot} is out of range, {@code assetVfs} is not a
     *                                  multiple of 32 bytes, or its {@code xxh64} column is not
     *                                  sorted in non-decreasing unsigned order.
     */
    public void mountSlot(int slot, byte[] assetVfs, byte[] dataArena) {
        checkSlotIndex(slot);
        byte[] vfs = assetVfs != null ? assetVfs : EMPTY_BYTES;
        byte[] arena = dataArena != null ? dataArena : EMPTY_BYTES;
        if ((vfs.length % ASSET_ENTRY_STRIDE) != 0) {
            throw new IllegalArgumentException(
                "SECT_ASSET_VFS byte length must be a multiple of " + ASSET_ENTRY_STRIDE + ", got " + vfs.length
            );
        }
        int count = vfs.length / ASSET_ENTRY_STRIDE;
        if (count > 0 && arena.length == 0) {
            throw new IllegalArgumentException("Non-empty SECT_ASSET_VFS requires a non-empty SECT_DATA_ARENA");
        }
        Slot mounted = new ByteArraySlot(vfs, arena, count);
        mounted.verifySortedHashes();
        installSlot(slot, mounted);
    }

    /**
     * Mounts immutable {@link OffHeapRegion} views of {@code SECT_ASSET_VFS} and
     * {@code SECT_DATA_ARENA} into {@code slot} ({@code 0..255}).
     *
     * @throws IllegalArgumentException if {@code slot} is out of range, {@code assetVfs} size is
     *                                  not a multiple of 32 bytes or exceeds {@link #MAX_SECTION_BYTES},
     *                                  or its {@code xxh64} column is not sorted unsigned ascending.
     */
    public void mountSlot(int slot, OffHeapRegion assetVfs, OffHeapRegion dataArena) {
        checkSlotIndex(slot);
        if (assetVfs == null || assetVfs.byteSize() == 0L) {
            installSlot(slot, new ByteArraySlot(EMPTY_BYTES, EMPTY_BYTES, 0));
            return;
        }
        long vfsLen = assetVfs.byteSize();
        if ((vfsLen % ASSET_ENTRY_STRIDE) != 0L) {
            throw new IllegalArgumentException(
                "SECT_ASSET_VFS byte length must be a multiple of " + ASSET_ENTRY_STRIDE + ", got " + vfsLen
            );
        }
        if (vfsLen > MAX_SECTION_BYTES) {
            throw new IllegalArgumentException("SECT_ASSET_VFS exceeds " + MAX_SECTION_BYTES + " bytes: " + vfsLen);
        }
        if (dataArena == null || dataArena.byteSize() == 0L) {
            throw new IllegalArgumentException("Non-empty SECT_ASSET_VFS requires a non-empty SECT_DATA_ARENA");
        }
        int count = (int) (vfsLen / ASSET_ENTRY_STRIDE);
        Slot mounted = new OffHeapSlot(assetVfs, dataArena, count);
        mounted.verifySortedHashes();
        installSlot(slot, mounted);
    }

    /**
     * Parses a complete {@code CLOTIMG1} v1 image (optionally verifying its BLAKE3-256 digest)
     * and mounts its {@code SECT_ASSET_VFS} and {@code SECT_DATA_ARENA} into {@code slot}.
     */
    public void mountClotImage(int slot, byte[] clotBytes, boolean verifyDigest) {
        checkSlotIndex(slot);
        Objects.requireNonNull(clotBytes, "clotBytes");
        long total = validateClotHeader(clotBytes, clotBytes.length);
        if (verifyDigest) {
            Blake3.Hasher hasher = new Blake3.Hasher();
            hasher.update(clotBytes, 0, 32);
            hasher.update(clotBytes, HostCoreRuntime.CLOT_HEADER_BYTES, (int) total - HostCoreRuntime.CLOT_HEADER_BYTES);
            byte[] digest = hasher.digest();
            if (!Blake3.constantTimeEquals(digest, 0, clotBytes, 32, Blake3.DIGEST_LEN)) {
                throw new IllegalArgumentException("Clot BLAKE3-256 digest mismatch");
            }
        }
        SectionSpan vfsSpan = sectionSpan(clotBytes, total, SECT_ASSET_VFS);
        SectionSpan arenaSpan = sectionSpan(clotBytes, total, SECT_DATA_ARENA);
        byte[] mcnt = readMcntFromBytes(clotBytes, total);
        Set<String> contentItems = extractContentItemIds(mcnt);
        Set<String> contentBlocks = extractContentBlockIds(mcnt);
        Set<String> contentEntities = extractContentEntityIds(mcnt);
        McntDefs.EnchantmentDef[] contentEnchantments =
            isModernMcVersion(mcVersion) ? extractContentEnchantments(mcnt) : null;
        Map<String, McntDefs.BlockDef> contentBlockDefs =
            isModernMcVersion(mcVersion) ? extractContentBlockDefs(mcnt) : null;
        McntDefs.BlockDef[] contentBlockBases =
            isModernMcVersion(mcVersion) ? extractContentBlockBases(mcnt, contentBlockDefs) : null;
        if (vfsSpan == null) {
            installSlot(slot, new ByteArraySlot(EMPTY_BYTES, EMPTY_BYTES, 0, contentItems, contentBlocks, contentEntities, contentEnchantments, contentBlockBases, contentBlockDefs));
            return;
        }
        validateVfsAndArenaSpans(vfsSpan, arenaSpan);
        byte[] vfs = Arrays.copyOfRange(clotBytes, (int) vfsSpan.offset, (int) (vfsSpan.offset + vfsSpan.byteLen));
        byte[] arena = Arrays.copyOfRange(clotBytes, (int) arenaSpan.offset, (int) (arenaSpan.offset + arenaSpan.byteLen));
        Slot mounted = new ByteArraySlot(vfs, arena, (int) vfsSpan.elemCount, contentItems, contentBlocks, contentEntities, contentEnchantments, contentBlockBases, contentBlockDefs);
        mounted.verifySortedHashes();
        installSlot(slot, mounted);
    }

    /**
     * Reads a {@code CLOTIMG1} v1 file from disk, verifies its BLAKE3-256 digest in a single
     * pass, and mounts its {@code SECT_ASSET_VFS} and {@code SECT_DATA_ARENA} into {@code slot}.
     */
    public void mountClotFile(int slot, Path clotPath) throws IOException {
        checkSlotIndex(slot);
        Objects.requireNonNull(clotPath, "clotPath");
        try (RandomAccessFile raf = new RandomAccessFile(clotPath.toFile(), "r")) {
            long fileLen = raf.length();
            if (fileLen < HostCoreRuntime.CLOT_HEADER_AND_DIR_BYTES) {
                throw new IllegalArgumentException("Clot truncated: " + fileLen + " bytes");
            }
            byte[] hdr = readFullyAt(raf, 0L, HostCoreRuntime.CLOT_HEADER_AND_DIR_BYTES);
            long total = validateClotHeader(hdr, fileLen);

            Blake3.Hasher hasher = new Blake3.Hasher();
            hasher.update(hdr, 0, 32);
            hasher.update(
                hdr,
                HostCoreRuntime.CLOT_HEADER_BYTES,
                HostCoreRuntime.CLOT_HEADER_AND_DIR_BYTES - HostCoreRuntime.CLOT_HEADER_BYTES
            );
            long remaining = total - HostCoreRuntime.CLOT_HEADER_AND_DIR_BYTES;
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

            SectionSpan vfsSpan = sectionSpan(hdr, total, SECT_ASSET_VFS);
            SectionSpan arenaSpan = sectionSpan(hdr, total, SECT_DATA_ARENA);
            byte[] mcnt = readMcntFromFile(raf, hdr, total);
            Set<String> contentItems = extractContentItemIds(mcnt);
            Set<String> contentBlocks = extractContentBlockIds(mcnt);
            Set<String> contentEntities = extractContentEntityIds(mcnt);
            McntDefs.EnchantmentDef[] contentEnchantments =
                isModernMcVersion(mcVersion) ? extractContentEnchantments(mcnt) : null;
            Map<String, McntDefs.BlockDef> contentBlockDefs =
                isModernMcVersion(mcVersion) ? extractContentBlockDefs(mcnt) : null;
            McntDefs.BlockDef[] contentBlockBases =
                isModernMcVersion(mcVersion) ? extractContentBlockBases(mcnt, contentBlockDefs) : null;
            if (vfsSpan == null) {
                installSlot(slot, new ByteArraySlot(EMPTY_BYTES, EMPTY_BYTES, 0, contentItems, contentBlocks, contentEntities, contentEnchantments, contentBlockBases, contentBlockDefs));
                return;
            }
            validateVfsAndArenaSpans(vfsSpan, arenaSpan);
            byte[] vfs = readFullyAt(raf, vfsSpan.offset, (int) vfsSpan.byteLen);
            byte[] arena = readFullyAt(raf, arenaSpan.offset, (int) arenaSpan.byteLen);
            Slot mounted = new ByteArraySlot(vfs, arena, (int) vfsSpan.elemCount, contentItems, contentBlocks, contentEntities, contentEnchantments, contentBlockBases, contentBlockDefs);
            mounted.verifySortedHashes();
            installSlot(slot, mounted);
        }
    }

    /** Unmounts {@code slot} ({@code 0..255}) and invalidates the cached namespace/path index. */
    public void unmountSlot(int slot) {
        checkSlotIndex(slot);
        installSlot(slot, null);
    }

    /** Unmounts all 16 slots and invalidates the cached namespace/path index. */
    public void clear() {
        synchronized (lock) {
            Arrays.fill(slots, null);
            Slot[] empty = new Slot[MAX_SLOTS];
            devOverrides = Collections.emptyMap();
            devOverrideBytes = 0L;
            slotsSnapshot = empty;
            publishedSlots = new PublishedSlots(empty, devOverrides);
            requiredPackHash = 0L;
            indexSnapshot = null;
            lastLoggedDeferredTotal = 0;
            lastLoggedDeferredRegistry = 0;
            lastLoggedDeferredCodec = 0;
            lastLoggedDeferredTransitive = 0;
        }
    }

    /**
     * Replaces the extra declared namespaces merged into {@link #getNamespaces(boolean)} for the
     * requested domain ({@code false} = {@code assets/}, {@code true} = {@code data/}).
     * Unsafe namespace strings are ignored.
     */
    public void setExtraNamespaces(boolean isServerData, Collection<String> namespaces) {
        synchronized (lock) {
            Set<String> target = isServerData ? extraServerNs : extraClientNs;
            target.clear();
            if (namespaces != null) {
                for (String ns : namespaces) {
                    if (isSafeNamespace(ns)) {
                        target.add(ns);
                    }
                }
            }
            indexSnapshot = null;
        }
    }

    /**
     * Validates a live dev asset override key strictly restricted to {@code assets/<ns>/<rel>}.
     *
     * <p>Requires a lowercase {@code [a-z0-9_.-]} namespace, forward-slash-only segments, no
     * leading dot (rejecting {@code .}, {@code ..}, and hidden files), no trailing dot or space,
     * no empty segments, no backslashes, colons/drive prefixes, ASCII control characters, UTF-16
     * surrogates, invalid Windows filename characters ({@code < > " | ? *}), or Windows reserved
     * device names ({@code CON}, {@code PRN}, {@code AUX}, {@code NUL}, {@code COM1..9},
     * {@code LPT1..9}, {@code CONIN$}, {@code CONOUT$}, {@code CLOCK$}).
     */
    public static boolean isSafeDevAssetPath(String key) {
        if (key == null || key.length() <= PFX_ASSETS.length() || key.length() > MAX_PATH_BYTES) {
            return false;
        }
        if (!key.startsWith(PFX_ASSETS) || key.charAt(key.length() - 1) == '/') {
            return false;
        }
        int nsStart = PFX_ASSETS.length();
        int nsEnd = key.indexOf('/', nsStart);
        if (nsEnd <= nsStart || nsEnd + 1 >= key.length()) {
            return false;
        }
        String ns = key.substring(nsStart, nsEnd);
        if (ns.charAt(0) == '.' || ns.charAt(ns.length() - 1) == '.' || isWindowsReservedDeviceSegment(ns)) {
            return false;
        }
        for (int i = 0; i < ns.length(); i++) {
            char ch = ns.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z')
                || (ch >= '0' && ch <= '9')
                || ch == '_' || ch == '.' || ch == '-';
            if (!ok) {
                return false;
            }
        }
        int len = key.length();
        int segStart = nsEnd + 1;
        for (int i = segStart; i <= len; i++) {
            if (i == len || key.charAt(i) == '/') {
                int segLen = i - segStart;
                if (segLen == 0) {
                    return false;
                }
                char first = key.charAt(segStart);
                char last = key.charAt(i - 1);
                if (first == '.' || last == '.' || last == ' ') {
                    return false;
                }
                if (isWindowsReservedDeviceSegment(key.substring(segStart, i))) {
                    return false;
                }
                segStart = i + 1;
            } else {
                char ch = key.charAt(i);
                if (ch < 0x20 || ch == 0x7F || ch == '\\' || ch == ':'
                    || ch == '<' || ch == '>' || ch == '"' || ch == '|' || ch == '?' || ch == '*'
                    || Character.isSurrogate(ch)) {
                    return false;
                }
            }
        }
        return key.getBytes(StandardCharsets.UTF_8).length <= MAX_PATH_BYTES;
    }

    private static boolean isWindowsReservedDeviceSegment(String seg) {
        int end = seg.length();
        while (end > 0 && (seg.charAt(end - 1) == ' ' || seg.charAt(end - 1) == '.')) {
            end--;
        }
        int stemEnd = 0;
        while (stemEnd < end && seg.charAt(stemEnd) != '.') {
            stemEnd++;
        }
        while (stemEnd > 0 && seg.charAt(stemEnd - 1) == ' ') {
            stemEnd--;
        }
        if (stemEnd == 3) {
            String s = seg.substring(0, 3).toLowerCase(Locale.ROOT);
            return "con".equals(s) || "prn".equals(s) || "aux".equals(s) || "nul".equals(s);
        }
        if (stemEnd == 4) {
            char d = seg.charAt(3);
            if (d >= '1' && d <= '9') {
                String p = seg.substring(0, 3).toLowerCase(Locale.ROOT);
                return "com".equals(p) || "lpt".equals(p);
            }
            return false;
        }
        if (stemEnd == 6) {
            String s = seg.substring(0, 6).toLowerCase(Locale.ROOT);
            return "conin$".equals(s) || "clock$".equals(s);
        }
        if (stemEnd == 7) {
            return "conout$".equals(seg.substring(0, 7).toLowerCase(Locale.ROOT));
        }
        return false;
    }

    private static final int MAX_DEV_ASSET_JSON_DEPTH = 128;
    private static final int MAX_DEV_ASSET_MODEL_REFS = 64;
    private static final byte[] PNG_SIGNATURE = new byte[] {
        (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };

    /** Result of pre-apply validation and model-reference extraction for one dev asset payload. */
    static final class DevAssetInspection {
        static final DevAssetInspection OK = new DevAssetInspection(null, Collections.<String>emptyList());
        final String error;
        final List<String> referencedModels;

        DevAssetInspection(String error, List<String> referencedModels) {
            this.error = error;
            this.referencedModels = referencedModels;
        }
    }

    /**
     * Validates a staged live dev asset payload before replacing any existing override.
     *
     * <p>For {@code .json} and {@code .mcmeta} files, requires valid UTF-8 and strict RFC 8259 JSON
     * with no trailing content (and a root JSON object for {@code .mcmeta} and structured Minecraft
     * asset directories such as {@code models/}, {@code blockstates/}, {@code items/},
     * {@code lang/}, and {@code sounds.json}; {@code lang/*.json} values must also be JSON
     * primitives so vanilla's language loader does not abort the reload). For {@code .png} files,
     * requires the 8-byte PNG signature, a valid 13-byte {@code IHDR} chunk with positive
     * dimensions, intact chunk framing, at least one {@code IDAT} chunk, and a zero-length
     * {@code IEND} chunk.
     *
     * @return {@code null} when valid, or a concise single-line error message when invalid
     */
    public static String validateDevAssetBytes(String key, byte[] data) {
        return inspectDevAsset(key, data).error;
    }

    static DevAssetInspection inspectDevAsset(String key, byte[] data) {
        if (!isSafeDevAssetPath(key)) {
            return new DevAssetInspection("invalid dev asset path", Collections.<String>emptyList());
        }
        if (data == null) {
            return new DevAssetInspection("null dev asset payload in " + key, Collections.<String>emptyList());
        }
        int nsSlash = key.indexOf('/', 7);
        String rel = key.substring(nsSlash + 1);
        String lower = key.toLowerCase(Locale.ROOT);
        String relLower = rel.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".json") || lower.endsWith(".mcmeta")) {
            return inspectDevJsonAsset(key, relLower, lower.endsWith(".mcmeta"), data);
        }
        if (lower.endsWith(".png")) {
            String pngErr = validateDevPngBytes(key, data);
            return pngErr == null
                ? DevAssetInspection.OK
                : new DevAssetInspection(pngErr, Collections.<String>emptyList());
        }
        return DevAssetInspection.OK;
    }

    private static DevAssetInspection inspectDevJsonAsset(
        String key,
        String relLower,
        boolean isMcmeta,
        byte[] data
    ) {
        if (data.length == 0) {
            return new DevAssetInspection(
                "invalid JSON in " + key + ": empty file",
                Collections.<String>emptyList()
            );
        }
        String text = decodeStrictUtf8(data);
        if (text == null) {
            return new DevAssetInspection(
                "invalid JSON in " + key + ": invalid UTF-8",
                Collections.<String>emptyList()
            );
        }
        StrictJsonParser parser = new StrictJsonParser(text, MAX_DEV_ASSET_JSON_DEPTH);
        JsonVal val = parser.parse();
        if (val == null) {
            return new DevAssetInspection(
                "invalid JSON in " + key + ": " + parser.describeError(),
                Collections.<String>emptyList()
            );
        }
        boolean requireObject = isMcmeta || requiresJsonObjectDevAsset(relLower);
        if (requireObject && !(val instanceof JsonObj)) {
            return new DevAssetInspection(
                "invalid JSON in " + key + ": expected a JSON object",
                Collections.<String>emptyList()
            );
        }
        if (!isMcmeta && val instanceof JsonObj obj) {
            if (relLower.startsWith("lang/")) {
                for (Map.Entry<String, JsonVal> e : obj.fields.entrySet()) {
                    JsonVal v = e.getValue();
                    if (v instanceof JsonObj || v instanceof JsonArr || v instanceof JsonNull) {
                        return new DevAssetInspection(
                            "invalid JSON in " + key + ": translation value for '"
                                + sanitizeShortLabel(e.getKey()) + "' must be a string",
                            Collections.<String>emptyList()
                        );
                    }
                }
            }
            List<String> refs = extractDevModelRefs(relLower, obj);
            if (!refs.isEmpty()) {
                return new DevAssetInspection(null, refs);
            }
        }
        return DevAssetInspection.OK;
    }

    private static boolean requiresJsonObjectDevAsset(String relLower) {
        return relLower.equals("sounds.json")
            || relLower.equals("gpu_warnlist.json")
            || relLower.equals("regional_compliancies.json")
            || relLower.startsWith("models/")
            || relLower.startsWith("blockstates/")
            || relLower.startsWith("items/")
            || relLower.startsWith("lang/")
            || relLower.startsWith("font/")
            || relLower.startsWith("atlases/")
            || relLower.startsWith("particles/")
            || relLower.startsWith("equipment/")
            || relLower.startsWith("post_effect/");
    }

    private static String sanitizeShortLabel(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        int limit = Math.min(raw.length(), 64);
        StringBuilder sb = new StringBuilder(limit);
        for (int i = 0; i < limit; i++) {
            char c = raw.charAt(i);
            sb.append((c < 0x20 || c == 0x7F || (c >= 0x80 && c <= 0x9F)) ? ' ' : c);
        }
        if (raw.length() > limit) {
            sb.append("...");
        }
        return sb.toString();
    }

    private static List<String> extractDevModelRefs(String relLower, JsonObj root) {
        LinkedHashSet<String> out = new LinkedHashSet<String>();
        if (relLower.startsWith("models/")) {
            addNormalizedModelRef(out, root.getString("parent"));
        } else if (relLower.startsWith("blockstates/")) {
            JsonObj variants = root.getObject("variants");
            if (variants != null) {
                for (JsonVal v : variants.fields.values()) {
                    collectBlockstateVariantModelRefs(out, v);
                    if (out.size() >= MAX_DEV_ASSET_MODEL_REFS) {
                        break;
                    }
                }
            }
            JsonArr multipart = root.getArray("multipart");
            if (multipart != null && out.size() < MAX_DEV_ASSET_MODEL_REFS) {
                for (JsonVal item : multipart.items) {
                    if (item instanceof JsonObj part) {
                        collectBlockstateVariantModelRefs(out, part.get("apply"));
                        if (out.size() >= MAX_DEV_ASSET_MODEL_REFS) {
                            break;
                        }
                    }
                }
            }
        } else if (relLower.startsWith("items/")) {
            collectItemModelRefs(out, root.get("model"), 0);
        }
        return out.isEmpty() ? Collections.<String>emptyList() : new ArrayList<String>(out);
    }

    private static void collectBlockstateVariantModelRefs(Set<String> out, JsonVal node) {
        if (node instanceof JsonObj obj) {
            addNormalizedModelRef(out, obj.getString("model"));
        } else if (node instanceof JsonArr arr) {
            for (JsonVal elem : arr.items) {
                if (elem instanceof JsonObj obj) {
                    addNormalizedModelRef(out, obj.getString("model"));
                    if (out.size() >= MAX_DEV_ASSET_MODEL_REFS) {
                        return;
                    }
                }
            }
        }
    }

    private static void collectItemModelRefs(Set<String> out, JsonVal node, int depth) {
        if (node == null || depth > 32 || out.size() >= MAX_DEV_ASSET_MODEL_REFS) {
            return;
        }
        if (node instanceof JsonObj obj) {
            addNormalizedModelRef(out, obj.getString("model"));
            addNormalizedModelRef(out, obj.getString("base"));
            for (JsonVal child : obj.fields.values()) {
                if (child instanceof JsonObj || child instanceof JsonArr) {
                    collectItemModelRefs(out, child, depth + 1);
                    if (out.size() >= MAX_DEV_ASSET_MODEL_REFS) {
                        return;
                    }
                }
            }
        } else if (node instanceof JsonArr arr) {
            for (JsonVal child : arr.items) {
                if (child instanceof JsonObj || child instanceof JsonArr) {
                    collectItemModelRefs(out, child, depth + 1);
                    if (out.size() >= MAX_DEV_ASSET_MODEL_REFS) {
                        return;
                    }
                }
            }
        }
    }

    private static void addNormalizedModelRef(Set<String> out, String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > 512 || out.size() >= MAX_DEV_ASSET_MODEL_REFS) {
            return;
        }
        int colon = -1;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == ':') {
                if (colon >= 0) {
                    return;
                }
                colon = i;
            } else if (!((c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '_' || c == '.' || c == '-' || c == '/')) {
                return;
            }
        }
        if (colon == 0 || colon == raw.length() - 1) {
            return;
        }
        if (colon > 0 && raw.indexOf('/') >= 0 && raw.indexOf('/') < colon) {
            return;
        }
        out.add(colon < 0 ? ("minecraft:" + raw) : raw);
    }

    private static String validateDevPngBytes(String key, byte[] data) {
        if (data.length < PNG_SIGNATURE.length) {
            return "invalid PNG in " + key + ": truncated file (" + data.length + " bytes)";
        }
        for (int i = 0; i < PNG_SIGNATURE.length; i++) {
            if (data[i] != PNG_SIGNATURE[i]) {
                return "invalid PNG in " + key + ": bad PNG signature";
            }
        }
        if (data.length < 33) {
            return "invalid PNG in " + key + ": truncated IHDR chunk (" + data.length + " bytes)";
        }
        long ihdrLen = readBeU32(data, 8);
        if (ihdrLen != 13L
            || data[12] != 'I' || data[13] != 'H' || data[14] != 'D' || data[15] != 'R') {
            return "invalid PNG in " + key + ": missing or invalid IHDR chunk";
        }
        long width = readBeU32(data, 16);
        long height = readBeU32(data, 20);
        if (width <= 0L || width > 0x7FFF_FFFFL || height <= 0L || height > 0x7FFF_FFFFL) {
            return "invalid PNG in " + key + ": invalid dimensions " + width + "x" + height;
        }
        boolean sawIdat = false;
        boolean sawIend = false;
        int off = 33;
        while (off < data.length) {
            int rem = data.length - off;
            if (rem < 12) {
                return "invalid PNG in " + key + ": truncated chunk header at byte " + off;
            }
            long chunkLen = readBeU32(data, off);
            if (chunkLen > 0x7FFF_FFFFL || chunkLen > (long) (rem - 12)) {
                return "invalid PNG in " + key + ": truncated chunk at byte " + off;
            }
            byte t0 = data[off + 4];
            byte t1 = data[off + 5];
            byte t2 = data[off + 6];
            byte t3 = data[off + 7];
            if (!isPngChunkTypeByte(t0) || !isPngChunkTypeByte(t1)
                || !isPngChunkTypeByte(t2) || !isPngChunkTypeByte(t3)) {
                return "invalid PNG in " + key + ": invalid chunk type at byte " + off;
            }
            if (t0 == 'I' && t1 == 'D' && t2 == 'A' && t3 == 'T') {
                sawIdat = true;
            } else if (t0 == 'I' && t1 == 'E' && t2 == 'N' && t3 == 'D') {
                if (chunkLen != 0L) {
                    return "invalid PNG in " + key + ": invalid IEND chunk length";
                }
                sawIend = true;
                break;
            }
            off += (int) (12L + chunkLen);
        }
        if (!sawIdat) {
            return "invalid PNG in " + key + ": missing IDAT chunk";
        }
        if (!sawIend) {
            return "invalid PNG in " + key + ": missing IEND chunk (truncated file)";
        }
        return null;
    }

    private static boolean isPngChunkTypeByte(byte b) {
        return (b >= 'A' && b <= 'Z') || (b >= 'a' && b <= 'z');
    }

    private static long readBeU32(byte[] data, int off) {
        return ((long) (data[off] & 0xFF) << 24)
            | ((long) (data[off + 1] & 0xFF) << 16)
            | ((long) (data[off + 2] & 0xFF) << 8)
            | (long) (data[off + 3] & 0xFF);
    }

    /**
     * Atomically applies a batch of live in-memory client asset overrides and removals without
     * modifying any mounted {@code .clot} file.
     *
     * <p>Removing a key deletes its dev override so any underlying {@code .clot} asset is served
     * again, while a file that was only added in dev disappears from lookups, listings, and
     * namespace sets. Every key and size limit is validated before publishing the new snapshot.
     *
     * @throws DevAssetLimitException if a file exceeds {@link #MAX_DEV_OVERRIDE_FILE_BYTES} or
     *     total retained overrides would exceed {@link #MAX_DEV_OVERRIDE_TOTAL_BYTES}
     * @throws IllegalArgumentException if any key fails {@link #isSafeDevAssetPath(String)} or
     *     any updated payload is {@code null}
     */
    public void applyDevAssetOverrides(Map<String, byte[]> updated, Collection<String> deleted) {
        if (deleted != null) {
            for (String key : deleted) {
                if (!isSafeDevAssetPath(key)) {
                    throw new IllegalArgumentException("invalid dev asset path: " + key);
                }
            }
        }
        if (updated != null) {
            for (Map.Entry<String, byte[]> e : updated.entrySet()) {
                String key = e.getKey();
                if (!isSafeDevAssetPath(key)) {
                    throw new IllegalArgumentException("invalid dev asset path: " + key);
                }
                byte[] data = e.getValue();
                if (data == null) {
                    throw new IllegalArgumentException("null dev asset payload for: " + key);
                }
                if (data.length > MAX_DEV_OVERRIDE_FILE_BYTES) {
                    throw new DevAssetLimitException(
                        "asset exceeds 16 MiB limit (" + data.length + " bytes): " + key
                    );
                }
            }
        }
        synchronized (lock) {
            Map<String, byte[]> cur = this.devOverrides;
            Map<String, byte[]> next = new HashMap<String, byte[]>(cur);
            long nextBytes = this.devOverrideBytes;
            boolean changed = false;
            if (deleted != null) {
                for (String key : deleted) {
                    byte[] prev = next.remove(key);
                    if (prev != null) {
                        nextBytes -= prev.length;
                        changed = true;
                    }
                }
            }
            if (updated != null) {
                for (Map.Entry<String, byte[]> e : updated.entrySet()) {
                    String key = e.getKey();
                    byte[] data = e.getValue();
                    byte[] prev = next.get(key);
                    if (prev != null) {
                        nextBytes -= prev.length;
                    }
                    nextBytes += data.length;
                    next.put(key, data);
                    changed = true;
                }
            }
            if (nextBytes > MAX_DEV_OVERRIDE_TOTAL_BYTES) {
                throw new DevAssetLimitException(
                    "dev asset overrides exceed 64 MiB total limit (" + nextBytes + " bytes)"
                );
            }
            if (!changed) {
                return;
            }
            if (updated != null) {
                for (Map.Entry<String, byte[]> e : updated.entrySet()) {
                    next.put(e.getKey(), e.getValue().clone());
                }
            }
            Map<String, byte[]> frozen = next.isEmpty()
                ? Collections.<String, byte[]>emptyMap()
                : Collections.unmodifiableMap(next);
            this.devOverrides = frozen;
            this.devOverrideBytes = nextBytes;
            this.publishedSlots = new PublishedSlots(this.slotsSnapshot, frozen);
            this.indexSnapshot = null;
        }
    }

    /** Installs or replaces a single live in-memory dev asset override for {@code assets/<ns>/<rel>}. */
    public void putDevAssetOverride(String key, byte[] data) {
        Map<String, byte[]> one = new HashMap<String, byte[]>(2);
        one.put(key, data);
        applyDevAssetOverrides(one, null);
    }

    /**
     * Removes a single live in-memory dev asset override, restoring any underlying {@code .clot}
     * entry or hiding a dev-only asset. Returns {@code true} if an override was removed.
     */
    public boolean removeDevAssetOverride(String key) {
        if (!isSafeDevAssetPath(key)) {
            throw new IllegalArgumentException("invalid dev asset path: " + key);
        }
        synchronized (lock) {
            if (!this.devOverrides.containsKey(key)) {
                return false;
            }
            applyDevAssetOverrides(null, Collections.singletonList(key));
            return true;
        }
    }

    /** Removes all live in-memory dev asset overrides and restores mounted {@code .clot} assets. */
    public void clearDevAssetOverrides() {
        synchronized (lock) {
            if (this.devOverrides.isEmpty()) {
                return;
            }
            this.devOverrides = Collections.emptyMap();
            this.devOverrideBytes = 0L;
            this.publishedSlots = new PublishedSlots(this.slotsSnapshot, this.devOverrides);
            this.indexSnapshot = null;
        }
    }

    /** Returns the number of active live in-memory dev asset overrides. */
    public int devAssetOverrideCount() {
        return this.devOverrides.size();
    }

    /** Returns the total retained payload bytes across active live in-memory dev asset overrides. */
    public long devAssetOverrideBytes() {
        synchronized (lock) {
            return this.devOverrideBytes;
        }
    }

    /** Invalidates the lazily rebuilt namespace and prefix listing index. */
    public void invalidateIndex() {
        synchronized (lock) {
            publishedSlots = new PublishedSlots(slotsSnapshot, devOverrides);
            indexSnapshot = null;
        }
    }

    /** Returns {@code true} if a {@code .clot} slot is currently mounted at {@code slot}. */
    public boolean isSlotMounted(int slot) {
        checkSlotIndex(slot);
        return slotsSnapshot[slot] != null;
    }

    /** Returns the number of indexed {@code SECT_ASSET_VFS} entries in {@code slot}, or {@code 0} if unmounted. */
    public int slotEntryCount(int slot) {
        checkSlotIndex(slot);
        Slot s = slotsSnapshot[slot];
        return s != null ? s.count : 0;
    }

    /** Returns the number of currently mounted slots across {@code 0..255}. */
    public int mountedSlotCount() {
        Slot[] snap = slotsSnapshot;
        int n = 0;
        for (int i = 0; i < MAX_SLOTS; i++) {
            if (snap[i] != null) {
                n++;
            }
        }
        return n;
    }

    /**
     * Looks up a client resource ({@code assets/<namespace>/<path>}) across slots {@code 0..255}.
     * Returns {@code null} if missing or if {@code namespace}/{@code path} fails validation.
     */
    public byte[] getResource(String namespace, String path) {
        return getResource(false, namespace, path);
    }

    /**
     * Looks up a resource in either {@code assets/} ({@code isServerData == false}) or
     * {@code data/} ({@code isServerData == true}) across slots {@code 0..255} with slot-0
     * precedence.
     *
     * <p>Within each slot for {@code assets/} lookups, resolution tries:
     * <ol>
     *   <li>{@code assets/<namespace>/<path>}</li>
     *   <li>legacy {@code <namespace>:<path>}</li>
     *   <li>when 1.7.10 plural fallback is enabled: {@code assets/<namespace>/<singular>} then
     *       {@code <namespace>:<singular>}</li>
     * </ol>
     * For {@code data/} lookups, only {@code data/<namespace>/<path>} is queried.
     * Returns {@code null} if missing or if {@code namespace}/{@code path} fails traversal checks.
     */
    public byte[] getResource(boolean isServerData, String namespace, String path) {
        if (!isSafeNamespace(namespace) || !isSafePath(path)) {
            return null;
        }
        String primaryKey = (isServerData ? PFX_DATA : PFX_ASSETS) + namespace + "/" + path;
        if (!isServerData) {
            PublishedSlots ovPub = publishedSlots;
            if (!ovPub.devOverrides.isEmpty()) {
                byte[] override = ovPub.devOverrides.get(primaryKey);
                if (override != null) {
                    return maybeTransformClientAsset(ovPub, mcVersion, namespace, path, override.clone());
                }
            }
            if (mcVersion >= HostAbi.MC_26_1_2
                && NS_MINECRAFT.equals(namespace) && PATH_ATLAS_BLOCKS.equals(path)) {
                byte[] mergedAtlas = ensureIndex().mergedBlocksAtlas;
                if (mergedAtlas != null) {
                    return mergedAtlas.clone();
                }
            }
        }
        Slot[] snap;
        PublishedSlots pub = null;
        if (isServerData) {
            if (isUnconditionallyExcludedServerData(namespace, path)
                || isNonMinecraftRegistryData(namespace, path, isModernMcVersion(mcVersion))) {
                return null;
            }
            if (isRegistryDataLoaderPath(path) || classifyServerDataEntry(namespace, path) != SD_KIND_NONE) {
                IndexSnapshot idx = ensureIndex();
                byte[] synth = idx.synthesizedServerData.get(primaryKey);
                if (synth != null) {
                    return synth.clone();
                }
                if (idx.excludedServerKeys.contains(primaryKey) || !isIndexedServerPath(idx, namespace, path)) {
                    return null;
                }
                snap = idx.slots;
            } else if (isServerTagPath(path)) {
                IndexSnapshot idx = ensureIndex();
                byte[] synth = idx.synthesizedServerData.get(primaryKey);
                if (synth != null) {
                    return synth.clone();
                }
                snap = idx.slots;
            } else {
                snap = slotsSnapshot;
            }
        } else {
            pub = publishedSlots;
            snap = pub.slots;
            if (isExtendedLegacyTextureEnabled() && isLegacyPluralTextureMcmeta(path)) {
                String basePngPath = path.substring(0, path.length() - SFX_MCMETA.length());
                LegacyTextureHit target = resolveLegacyTextureTarget(pub, namespace, basePngPath);
                return readLegacyTextureHitBytes(target, true);
            }
        }
        byte[] primaryUtf8 = utf8(primaryKey);
        long primaryHash = Xxh64.hash(primaryUtf8, 0, primaryUtf8.length, 0L);

        byte[] colonUtf8 = null;
        long colonHash = 0L;
        byte[] mappedUtf8 = null;
        long mappedHash = 0L;
        byte[] mappedColonUtf8 = null;
        long mappedColonHash = 0L;
        boolean tryMapped = false;

        if (!isServerData) {
            String colonKey = namespace + ":" + path;
            colonUtf8 = utf8(colonKey);
            colonHash = Xxh64.hash(colonUtf8, 0, colonUtf8.length, 0L);
            if (legacyPluralFallback) {
                String mapped = mapLegacyTexturePath(path);
                if (mapped != null) {
                    tryMapped = true;
                    mappedUtf8 = utf8(PFX_ASSETS + namespace + "/" + mapped);
                    mappedHash = Xxh64.hash(mappedUtf8, 0, mappedUtf8.length, 0L);
                    mappedColonUtf8 = utf8(namespace + ":" + mapped);
                    mappedColonHash = Xxh64.hash(mappedColonUtf8, 0, mappedColonUtf8.length, 0L);
                }
            }
        }
        for (int i = 0; i < MAX_SLOTS; i++) {
            Slot s = snap[i];
            if (s == null || s.count == 0) {
                continue;
            }
            byte[] hit = s.lookup(primaryUtf8, primaryHash);
            if (hit != null) {
                return isServerData ? hit : maybeTransformClientAsset(pub, mcVersion, namespace, path, hit);
            }
            if (!isServerData) {
                hit = s.lookup(colonUtf8, colonHash);
                if (hit != null) {
                    return maybeTransformClientAsset(pub, mcVersion, namespace, path, hit);
                }
                if (tryMapped) {
                    hit = s.lookup(mappedUtf8, mappedHash);
                    if (hit != null) {
                        return hit;
                    }
                    hit = s.lookup(mappedColonUtf8, mappedColonHash);
                    if (hit != null) {
                        return hit;
                    }
                }
            }
        }
        if (!isServerData && isExtendedLegacyTextureEnabled() && isLegacyPluralTexturePng(path)) {
            LegacyTextureHit resolved = resolveExtendedLegacyTexture(pub, namespace, path);
            return readLegacyTextureHitBytes(resolved, false);
        }
        if (!isServerData && NS_NEOFORGE.equals(namespace) && PATH_MODEL_ITEM_BUCKET.equals(path)) {
            return SYNTH_NEOFORGE_BUCKET_MODEL.clone();
        }
        if (!isServerData && mcVersion >= HostAbi.MC_26_1_2 && NS_MINECRAFT.equals(namespace)) {
            if (PATH_MODEL_BLOCK_CHAIN.equals(path)) {
                return SYNTH_MC26_BLOCK_CHAIN_MODEL.clone();
            }
            if (PATH_MODEL_ITEM_CHAIN.equals(path)) {
                return SYNTH_MC26_ITEM_CHAIN_MODEL.clone();
            }
            if (PATH_MODEL_BUILTIN_ENTITY.equals(path)) {
                return SYNTH_MC26_BUILTIN_ENTITY_MODEL.clone();
            }
        }
        if (!isServerData && mcVersion >= HostAbi.MC_26_1_2 && isSynthesizableClientAssetPath(path)) {
            byte[] synth = ensureIndex().synthesizedClientAssets.get(primaryKey);
            if (synth != null) {
                return synth.clone();
            }
        }
        return null;
    }

    /** Opens a {@link ByteArrayInputStream} for the matching resource, or returns {@code null} if missing. */
    public InputStream openResource(boolean isServerData, String namespace, String path) {
        byte[] data = getResource(isServerData, namespace, path);
        return data != null ? new ByteArrayInputStream(data) : null;
    }

    /** Returns {@code true} if the requested resource exists in any mounted slot (without copying payload bytes). */
    public boolean resourceExists(boolean isServerData, String namespace, String path) {
        if (!isSafeNamespace(namespace) || !isSafePath(path)) {
            return false;
        }
        String primaryKey = (isServerData ? PFX_DATA : PFX_ASSETS) + namespace + "/" + path;
        if (!isServerData) {
            Map<String, byte[]> ov = publishedSlots.devOverrides;
            if (!ov.isEmpty() && ov.containsKey(primaryKey)) {
                return true;
            }
            if (mcVersion >= HostAbi.MC_26_1_2
                && NS_MINECRAFT.equals(namespace) && PATH_ATLAS_BLOCKS.equals(path)
                && ensureIndex().mergedBlocksAtlas != null) {
                return true;
            }
        }
        Slot[] snap;
        PublishedSlots pub = null;
        if (isServerData) {
            if (isUnconditionallyExcludedServerData(namespace, path)
                || isNonMinecraftRegistryData(namespace, path, isModernMcVersion(mcVersion))) {
                return false;
            }
            if (isRegistryDataLoaderPath(path) || classifyServerDataEntry(namespace, path) != SD_KIND_NONE) {
                IndexSnapshot idx = ensureIndex();
                if (idx.synthesizedServerData.containsKey(primaryKey)) {
                    return true;
                }
                if (idx.excludedServerKeys.contains(primaryKey) || !isIndexedServerPath(idx, namespace, path)) {
                    return false;
                }
                snap = idx.slots;
            } else if (isServerTagPath(path)) {
                IndexSnapshot idx = ensureIndex();
                if (idx.synthesizedServerData.containsKey(primaryKey)) {
                    return true;
                }
                snap = idx.slots;
            } else {
                snap = slotsSnapshot;
            }
        } else {
            pub = publishedSlots;
            snap = pub.slots;
            if (isExtendedLegacyTextureEnabled() && isLegacyPluralTextureMcmeta(path)) {
                String basePngPath = path.substring(0, path.length() - SFX_MCMETA.length());
                LegacyTextureHit target = resolveLegacyTextureTarget(pub, namespace, basePngPath);
                return legacyTextureHitExists(target, true);
            }
        }
        byte[] primaryUtf8 = utf8(primaryKey);
        long primaryHash = Xxh64.hash(primaryUtf8, 0, primaryUtf8.length, 0L);

        byte[] colonUtf8 = null;
        long colonHash = 0L;
        byte[] mappedUtf8 = null;
        long mappedHash = 0L;
        byte[] mappedColonUtf8 = null;
        long mappedColonHash = 0L;
        boolean tryMapped = false;

        if (!isServerData) {
            colonUtf8 = utf8(namespace + ":" + path);
            colonHash = Xxh64.hash(colonUtf8, 0, colonUtf8.length, 0L);
            if (legacyPluralFallback) {
                String mapped = mapLegacyTexturePath(path);
                if (mapped != null) {
                    tryMapped = true;
                    mappedUtf8 = utf8(PFX_ASSETS + namespace + "/" + mapped);
                    mappedHash = Xxh64.hash(mappedUtf8, 0, mappedUtf8.length, 0L);
                    mappedColonUtf8 = utf8(namespace + ":" + mapped);
                    mappedColonHash = Xxh64.hash(mappedColonUtf8, 0, mappedColonUtf8.length, 0L);
                }
            }
        }
        for (int i = 0; i < MAX_SLOTS; i++) {
            Slot s = snap[i];
            if (s == null || s.count == 0) {
                continue;
            }
            if (s.contains(primaryUtf8, primaryHash)) {
                return true;
            }
            if (!isServerData) {
                if (s.contains(colonUtf8, colonHash)) {
                    return true;
                }
                if (tryMapped && (s.contains(mappedUtf8, mappedHash) || s.contains(mappedColonUtf8, mappedColonHash))) {
                    return true;
                }
            }
        }
        if (!isServerData && isExtendedLegacyTextureEnabled() && isLegacyPluralTexturePng(path)) {
            return legacyTextureHitExists(resolveExtendedLegacyTexture(pub, namespace, path), false);
        }
        if (!isServerData && NS_NEOFORGE.equals(namespace) && PATH_MODEL_ITEM_BUCKET.equals(path)) {
            return true;
        }
        if (!isServerData && mcVersion >= HostAbi.MC_26_1_2 && NS_MINECRAFT.equals(namespace)
            && (PATH_MODEL_BLOCK_CHAIN.equals(path)
                || PATH_MODEL_ITEM_CHAIN.equals(path)
                || PATH_MODEL_BUILTIN_ENTITY.equals(path))) {
            return true;
        }
        if (!isServerData && mcVersion >= HostAbi.MC_26_1_2 && isSynthesizableClientAssetPath(path)
            && ensureIndex().synthesizedClientAssets.containsKey(primaryKey)) {
            return true;
        }
        return false;
    }

    /**
     * Looks up a raw VFS key directly across slots {@code 0..255} after validating with
     * {@link #isSafeKey(String)}. Returns {@code null} if invalid or missing.
     */
    public byte[] getRaw(String key) {
        if (!isSafeKey(key)) {
            return null;
        }
        return lookupExactAcrossSlots(slotsSnapshot, key);
    }

    /**
     * Resolves a root resource (such as {@code "pack.mcmeta"} or {@code "sub", "ok.txt"})
     * across slots {@code 0..255}. Every segment is validated with {@link #isSafeSegment(String)}.
     * When {@code names} resolves to {@code "pack.mcmeta"} and no slot supplies non-empty
     * metadata, returns a defensive copy of the canonical synthesized {@code pack.mcmeta}.
     */
    public byte[] getRootResource(String... names) {
        if (names == null || names.length == 0) {
            return null;
        }
        for (int i = 0; i < names.length; i++) {
            if (!isSafeSegment(names[i])) {
                return null;
            }
        }
        String joined = names.length == 1 ? names[0] : String.join("/", names);
        boolean isMcmeta = PACK_MCMETA_PATH.equals(joined);
        Slot[] snap = slotsSnapshot;
        byte[] keyUtf8 = utf8(joined);
        long keyHash = Xxh64.hash(keyUtf8, 0, keyUtf8.length, 0L);
        for (int i = 0; i < MAX_SLOTS; i++) {
            Slot s = snap[i];
            if (s == null || s.count == 0) {
                continue;
            }
            byte[] hit = s.lookup(keyUtf8, keyHash);
            if (hit != null) {
                if (!isMcmeta || hit.length > 0) {
                    return hit;
                }
            }
        }
        return isMcmeta ? synthesizedMeta.clone() : null;
    }

    /**
     * Returns {@code pack.mcmeta} from the highest-precedence slot containing a non-empty entry,
     * or a defensive copy of the canonical synthesized {@code pack.mcmeta} for this pack's
     * Minecraft version.
     */
    public byte[] getPackMcmeta() {
        return getRootResource(PACK_MCMETA_PATH);
    }

    /**
     * Returns an unmodifiable, deterministically sorted set of valid namespaces for either
     * client assets ({@code isServerData == false}) or server data ({@code isServerData == true})
     * across all mounted slots {@code 0..255}.
     */
    public Set<String> getNamespaces(boolean isServerData) {
        IndexSnapshot idx = ensureIndex();
        return isServerData ? idx.serverNamespaces : idx.clientNamespaces;
    }

    /**
     * Lists client ({@code assets/}) resources under {@code namespace} matching {@code prefix}
     * in lexicographic order, deduplicated across slots {@code 0..255} with slot-0 payload
     * precedence.
     */
    public void listResources(String namespace, String prefix, BiConsumer<String, byte[]> out) {
        listResources(false, namespace, prefix, out);
    }

    /**
     * Lists resources in {@code assets/} ({@code isServerData == false}) or {@code data/}
     * ({@code isServerData == true}) under {@code namespace} matching {@code prefix} in
     * lexicographic order, deduplicated across slots {@code 0..255} with slot-0 payload
     * precedence.
     *
     * <p>When {@code prefix} is {@code null} or empty, all resources in {@code namespace} are
     * emitted. When {@code prefix} ends with {@code '/'}, only strict descendants under that
     * directory are emitted; otherwise an exact file match at {@code prefix} is emitted before
     * descendants. Invalid namespaces or traversal prefixes emit nothing.
     */
    public void listResources(
        boolean isServerData,
        String namespace,
        String prefix,
        BiConsumer<String, byte[]> out
    ) {
        Objects.requireNonNull(out, "out");
        IndexSnapshot idx = ensureIndex();
        List<String> matches = matchPaths(idx, isServerData, namespace, prefix);
        if (matches.isEmpty()) {
            return;
        }
        String dirPrefix = (isServerData ? PFX_DATA : PFX_ASSETS) + namespace + "/";
        String colonPrefix = isServerData ? null : (namespace + ":");
        Slot[] snap = idx.slots;
        PublishedSlots pub = isServerData ? null : idx.published;
        boolean legacyTex = !isServerData && isExtendedLegacyTextureEnabled();
        for (int i = 0; i < matches.size(); i++) {
            String rel = matches.get(i);
            byte[] data;
            if (isServerData) {
                byte[] synth = idx.synthesizedServerData.get(dirPrefix + rel);
                data = synth != null ? synth.clone() : lookupCanonicalAcrossSlots(snap, dirPrefix, colonPrefix, rel);
            } else if (!pub.devOverrides.isEmpty() && pub.devOverrides.containsKey(dirPrefix + rel)) {
                byte[] override = pub.devOverrides.get(dirPrefix + rel);
                data = maybeTransformClientAsset(pub, mcVersion, namespace, rel, override.clone());
            } else if (idx.mergedBlocksAtlas != null
                && NS_MINECRAFT.equals(namespace) && PATH_ATLAS_BLOCKS.equals(rel)) {
                data = idx.mergedBlocksAtlas.clone();
            } else if (legacyTex && isLegacyPluralTextureMcmeta(rel)) {
                String basePngPath = rel.substring(0, rel.length() - SFX_MCMETA.length());
                LegacyTextureHit target = resolveLegacyTextureTarget(pub, namespace, basePngPath);
                data = readLegacyTextureHitBytes(target, true);
            } else if (legacyTex && isLegacyPluralTexturePng(rel)) {
                LegacyTextureHit target = resolveLegacyTextureTarget(pub, namespace, rel);
                data = readLegacyTextureHitBytes(target, false);
            } else {
                data = lookupCanonicalAcrossSlots(snap, dirPrefix, colonPrefix, rel);
                if (data != null) {
                    data = maybeTransformClientAsset(pub, mcVersion, namespace, rel, data);
                } else {
                    byte[] synth = idx.synthesizedClientAssets.get(dirPrefix + rel);
                    if (synth != null) {
                        data = synth.clone();
                    }
                }
            }
            if (data != null) {
                out.accept(rel, data);
            }
        }
    }

    /** Returns sorted, deduplicated relative resource paths in {@code assets/<namespace>}. */
    public List<String> listPaths(String namespace, String prefix) {
        return listPaths(false, namespace, prefix);
    }

    /** Returns sorted, deduplicated relative resource paths in {@code assets/} or {@code data/}. */
    public List<String> listPaths(boolean isServerData, String namespace, String prefix) {
        IndexSnapshot idx = ensureIndex();
        List<String> matches = matchPaths(idx, isServerData, namespace, prefix);
        if (isServerData || matches.isEmpty() || !isExtendedLegacyTextureEnabled()) {
            return matches;
        }
        PublishedSlots pub = idx.published;
        List<String> filtered = null;
        for (int i = 0; i < matches.size(); i++) {
            String rel = matches.get(i);
            if (isLegacyPluralTextureMcmeta(rel) && !legacyPluralMcmetaExists(pub, namespace, rel)) {
                if (filtered == null) {
                    filtered = new ArrayList<String>(matches.size() - 1);
                    for (int j = 0; j < i; j++) {
                        filtered.add(matches.get(j));
                    }
                }
                continue;
            }
            if (filtered != null) {
                filtered.add(rel);
            }
        }
        return filtered != null ? filtered : matches;
    }

    private static boolean legacyPluralMcmetaExists(PublishedSlots pub, String namespace, String mcmetaPath) {
        String basePngPath = mcmetaPath.substring(0, mcmetaPath.length() - SFX_MCMETA.length());
        LegacyTextureHit target = resolveLegacyTextureTarget(pub, namespace, basePngPath);
        return legacyTextureHitExists(target, true);
    }

    /** Returns the number of malformed/unsafe VFS path entries skipped while building the index. */
    public int skippedInvalidEntryCount() {
        return ensureIndex().skippedInvalidEntries;
    }

    /**
     * Returns the number of unique {@code SERVER_DATA} entries not loaded into vanilla Minecraft
     * (loader-only namespaces/paths, unsupported non-{@code minecraft:} {@code RegistryDataLoader}
     * entries, custom-codec or schema-invalid {@code RegistryDataLoader} JSONs,
     * {@code placed_feature} JSONs referencing unloaded or unresolved {@code configured_feature}
     * entries, and incompatible recipe, advancement, or loot table JSONs).
     */
    public int deferredServerDataCount() {
        return ensureIndex().deferredServerDataEntries;
    }

    /**
     * Returns an unmodifiable, path-sorted map of every {@code SERVER_DATA} entry not loaded
     * into vanilla Minecraft, mapped to the specific reason it was skipped.
     */
    public Map<String, String> unloadedServerData() {
        return ensureIndex().unloadedServerDataReasons;
    }

    /**
     * Records the active pack's combined {@code required_pack_hash} (from {@code MMET}) so
     * {@link #serverDataDigestHex()} distinguishes packs with distinct required content even when
     * they carry no {@code data/} files.
     */
    public void setRequiredPackHash(long requiredPackHash) {
        this.requiredPackHash = requiredPackHash;
    }

    /** Returns the active pack's recorded {@code required_pack_hash}. */
    public long requiredPackHash() {
        return this.requiredPackHash;
    }

    /**
     * Returns a deterministic 32-character lowercase hex digest (128-bit BLAKE3 prefix) over
     * {@code mcVersion}, {@link #requiredPackHash()}, and all active {@code data/} entries
     * (including synthesized server data), or 32 zeros when empty with zero
     * {@code required_pack_hash}. Client-only {@code assets/} entries are excluded so retained
     * client-only packs and cross-platform {@code .bmod} binaries still match the server.
     */
    public String serverDataDigestHex() {
        IndexSnapshot idx = ensureIndex();
        long reqHash = this.requiredPackHash;
        CachedDigest cached = idx.cachedServerDataDigest;
        if (cached != null && cached.reqHash() == reqHash) {
            return cached.hex();
        }
        String[] namespaces = idx.serverPaths.keySet().toArray(new String[0]);
        Arrays.sort(namespaces);
        Blake3.Hasher hasher = new Blake3.Hasher();
        byte[] num = new byte[8];
        Xxh64.putLe32(num, 0, mcVersion);
        hasher.update(num, 0, 4);
        HostCoreRuntime.putLe64(num, 0, reqHash);
        hasher.update(num, 0, 8);
        int entryCount = 0;
        Slot[] snap = idx.slots;
        for (String ns : namespaces) {
            String[] rels = idx.serverPaths.get(ns);
            if (rels == null || rels.length == 0) {
                continue;
            }
            byte[] nsBytes = ns.getBytes(StandardCharsets.UTF_8);
            String dirPrefix = PFX_DATA + ns + "/";
            for (String rel : rels) {
                byte[] data = idx.synthesizedServerData.get(dirPrefix + rel);
                if (data == null) {
                    data = lookupCanonicalAcrossSlots(snap, dirPrefix, null, rel);
                }
                if (data == null) {
                    continue;
                }
                byte[] relBytes = rel.getBytes(StandardCharsets.UTF_8);
                Xxh64.putLe32(num, 0, nsBytes.length);
                hasher.update(num, 0, 4);
                hasher.update(nsBytes, 0, nsBytes.length);
                Xxh64.putLe32(num, 0, relBytes.length);
                hasher.update(num, 0, 4);
                hasher.update(relBytes, 0, relBytes.length);
                Xxh64.putLe32(num, 0, data.length);
                hasher.update(num, 0, 4);
                if (data.length > 0) {
                    hasher.update(data, 0, data.length);
                }
                entryCount++;
            }
        }
        final String hex;
        if (entryCount == 0 && reqHash == 0L) {
            hex = "00000000000000000000000000000000";
        } else {
            byte[] digest = hasher.digest();
            char[] chars = new char[32];
            for (int i = 0; i < 16; i++) {
                int b = digest[i] & 0xFF;
                chars[i * 2] = HEX[b >>> 4];
                chars[i * 2 + 1] = HEX[b & 0x0F];
            }
            hex = new String(chars);
        }
        idx.cachedServerDataDigest = new CachedDigest(reqHash, hex);
        return hex;
    }

    private void installSlot(int slot, Slot mounted) {
        synchronized (lock) {
            slots[slot] = mounted;
            Slot[] next = slots.clone();
            slotsSnapshot = next;
            publishedSlots = new PublishedSlots(next, devOverrides);
            indexSnapshot = null;
        }
    }

    private IndexSnapshot ensureIndex() {
        IndexSnapshot cur = indexSnapshot;
        if (cur != null) {
            return cur;
        }
        IndexSnapshot built;
        String deferredLogMsg = null;
        Map<String, String> reportToWrite = null;
        synchronized (lock) {
            cur = indexSnapshot;
            if (cur != null) {
                return cur;
            }
            PublishedSlots pub = publishedSlots;
            Slot[] snap = pub.slots;
            Map<String, TreeSet<String>> clientMap = new HashMap<String, TreeSet<String>>();
            Map<String, TreeSet<String>> serverMap = new HashMap<String, TreeSet<String>>();
            TreeSet<String> clientNs = new TreeSet<String>(extraClientNs);
            TreeSet<String> serverNs = new TreeSet<String>();
            for (String ns : extraServerNs) {
                if (!isExcludedServerNamespace(ns)) {
                    serverNs.add(ns);
                }
            }
            Set<String> excludedServerKeys = new HashSet<String>();
            TreeMap<String, String> unloadedReasons = new TreeMap<String, String>();
            Set<String> allowedConfiguredFeatures = new HashSet<String>();
            Set<String> excludedConfiguredFeatures = new HashSet<String>();
            List<PlacedFeatureRef> keptPlacedFeatures = new ArrayList<PlacedFeatureRef>();
            Set<String> excludedAdvancements = new HashSet<String>();
            List<AdvancementRef> keptAdvancements = new ArrayList<AdvancementRef>();
            CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
            int skipped = 0;
            int deferredLoader = 0;
            int deferredRegistry = 0;
            int deferredCodec = 0;
            int deferredTransitive = 0;
            int deferredRecipe = 0;
            int deferredAdvancement = 0;
            int deferredLoot = 0;
            boolean allowCustomEnchantments = isModernMcVersion(mcVersion);
            Set<String> knownItemIds = null;
            Set<String> knownItemNamespaces = null;
            Set<String> knownBlockIds = null;
            Set<String> knownEntityIds = null;
            for (int si = 0; si < MAX_SLOTS; si++) {
                Slot s = snap[si];
                if (s == null) {
                    continue;
                }
                if (s.contentItemIds != null && !s.contentItemIds.isEmpty()) {
                    if (knownItemIds == null) {
                        knownItemIds = new HashSet<String>(s.contentItemIds.size() * 2);
                        knownItemNamespaces = new HashSet<String>();
                    }
                    for (String itemId : s.contentItemIds) {
                        knownItemIds.add(itemId);
                        int colon = itemId.indexOf(':');
                        if (colon > 0) {
                            knownItemNamespaces.add(itemId.substring(0, colon));
                        }
                    }
                }
                if (s.contentBlockIds != null) {
                    if (knownBlockIds == null) {
                        knownBlockIds = new HashSet<String>(Math.max(16, s.contentBlockIds.size() * 2));
                    }
                    knownBlockIds.addAll(s.contentBlockIds);
                }
                if (s.contentEntityIds != null && !s.contentEntityIds.isEmpty()) {
                    if (knownEntityIds == null) {
                        knownEntityIds = new HashSet<String>(Math.max(16, s.contentEntityIds.size() * 2));
                    }
                    knownEntityIds.addAll(s.contentEntityIds);
                }
            }
            Map<String, Integer> tagFirstSlot = null;
            Map<String, List<Integer>> tagMultiSlots = null;
            boolean hasModelFallbacks = false;

            for (int si = 0; si < MAX_SLOTS; si++) {
                Slot s = snap[si];
                if (s == null || s.count == 0) {
                    continue;
                }
                long arenaLen = s.arenaLength();
                for (int i = 0; i < s.count; i++) {
                    long pOff = s.pathOffAt(i);
                    long pLen = s.pathLenAt(i);
                    if (pLen <= 0L || pLen > MAX_PATH_BYTES
                        || Long.compareUnsigned(pOff, arenaLen) > 0
                        || Long.compareUnsigned(pLen, arenaLen - pOff) > 0) {
                        skipped++;
                        continue;
                    }
                    byte[] rawPath = s.copySlice(pOff, (int) pLen);
                    String key;
                    try {
                        key = decoder.reset().decode(ByteBuffer.wrap(rawPath)).toString();
                    } catch (CharacterCodingException e) {
                        skipped++;
                        continue;
                    }
                    if (key.startsWith(PFX_ASSETS)) {
                        int sep = key.indexOf('/', PFX_ASSETS.length());
                        if (sep <= PFX_ASSETS.length()) {
                            skipped++;
                            continue;
                        }
                        String ns = key.substring(PFX_ASSETS.length(), sep);
                        String rel = key.substring(sep + 1);
                        if (!isSafeNamespace(ns) || !isSafePath(rel)) {
                            skipped++;
                            continue;
                        }
                        clientNs.add(ns);
                        addPath(clientMap, ns, rel);
                        if (!hasModelFallbacks && rel.startsWith(PFX_MODELS_FALLBACK)) {
                            hasModelFallbacks = true;
                        }
                    } else if (key.startsWith(PFX_DATA)) {
                        int sep = key.indexOf('/', PFX_DATA.length());
                        if (sep <= PFX_DATA.length()) {
                            skipped++;
                            continue;
                        }
                        String ns = key.substring(PFX_DATA.length(), sep);
                        String rel = key.substring(sep + 1);
                        if (!isSafeNamespace(ns) || !isSafePath(rel)) {
                            skipped++;
                            continue;
                        }
                        if (isUnconditionallyExcludedServerData(ns, rel)) {
                            if (excludedServerKeys.add(key)) {
                                unloadedReasons.put(key, unconditionalExcludeReason(ns, rel));
                                deferredLoader++;
                                if (classifyServerDataEntry(ns, rel) == SD_KIND_ADVANCEMENT) {
                                    String advId = extractAdvancementId(ns, rel);
                                    if (advId != null) {
                                        excludedAdvancements.add(advId);
                                    }
                                }
                            }
                            continue;
                        }
                        if (isNonMinecraftRegistryData(ns, rel, allowCustomEnchantments)) {
                            if (excludedServerKeys.add(key)) {
                                unloadedReasons.put(key, "unsupported non-minecraft registry data entry");
                                deferredRegistry++;
                                String cfgId = extractRegistryId(ns, rel, PFX_WG_CONFIGURED);
                                if (cfgId != null) {
                                    excludedConfiguredFeatures.add(cfgId);
                                }
                            }
                            continue;
                        }
                        addPath(serverMap, ns, rel);
                        if (isServerTagPath(rel)) {
                            if (tagFirstSlot == null) {
                                tagFirstSlot = new HashMap<String, Integer>();
                            }
                            Integer firstSlot = tagFirstSlot.get(key);
                            if (firstSlot == null) {
                                tagFirstSlot.put(key, Integer.valueOf(si));
                            } else if (firstSlot.intValue() != si) {
                                if (tagMultiSlots == null) {
                                    tagMultiSlots = new HashMap<String, List<Integer>>();
                                }
                                List<Integer> slotList = tagMultiSlots.get(key);
                                if (slotList == null) {
                                    slotList = new ArrayList<Integer>(4);
                                    slotList.add(firstSlot);
                                    tagMultiSlots.put(key, slotList);
                                }
                                if (slotList.get(slotList.size() - 1).intValue() != si) {
                                    slotList.add(Integer.valueOf(si));
                                }
                            }
                        }
                    } else {
                        int colon = key.indexOf(':');
                        if (colon >= 0) {
                            String ns = key.substring(0, colon);
                            String rel = key.substring(colon + 1);
                            if (!isSafeNamespace(ns) || !isSafePath(rel)) {
                                skipped++;
                                continue;
                            }
                            clientNs.add(ns);
                            addPath(clientMap, ns, rel);
                            if (!hasModelFallbacks && rel.startsWith(PFX_MODELS_FALLBACK)) {
                                hasModelFallbacks = true;
                            }
                        }
                    }
                }
            }
            pub.hasModelFallbacks = hasModelFallbacks ? 1 : -1;

            // Evaluate RegistryDataLoader JSON payloads against the winning slot (slot-0 precedence)
            // before synthesizing missing MCNT enchantments and generated item tags.
            Iterator<Map.Entry<String, TreeSet<String>>> regNsIt = serverMap.entrySet().iterator();
            while (regNsIt.hasNext()) {
                Map.Entry<String, TreeSet<String>> nsEntry = regNsIt.next();
                String ns = nsEntry.getKey();
                TreeSet<String> rels = nsEntry.getValue();
                Iterator<String> relIt = rels.iterator();
                while (relIt.hasNext()) {
                    String rel = relIt.next();
                    if (!isRegistryDataLoaderPath(rel)) {
                        continue;
                    }
                    String fullKey = PFX_DATA + ns + "/" + rel;
                    boolean isEnchantment = rel.startsWith(PFX_ENCHANTMENT);
                    int wgKind = worldgenFeatureKind(rel);
                    if ((isEnchantment && !isValidEnchantmentJson(ns, rel))
                        || (wgKind != WG_KIND_NONE && !isValidWorldgenFeatureJson(ns, rel))) {
                        relIt.remove();
                        excludedServerKeys.add(fullKey);
                        unloadedReasons.put(fullKey, "invalid registry data path or identifier");
                        deferredRegistry++;
                        if (wgKind == WG_KIND_CONFIGURED) {
                            String cfgId = extractRegistryId(ns, rel, PFX_WG_CONFIGURED);
                            if (cfgId != null) {
                                excludedConfiguredFeatures.add(cfgId);
                            }
                        }
                        continue;
                    }
                    byte[] payload = lookupExactAcrossSlots(snap, fullKey);
                    RegistryJsonScan scan = scanRegistryJson(
                        payload, isEnchantment, wgKind, !NS_MINECRAFT.equals(ns), mcVersion, knownBlockIds
                    );
                    if (scan.invalid || scan.hasCustomCodec) {
                        relIt.remove();
                        excludedServerKeys.add(fullKey);
                        unloadedReasons.put(
                            fullKey,
                            scan.invalid ? "invalid JSON or unsupported registry schema" : "uses custom non-vanilla codec"
                        );
                        deferredCodec++;
                        if (wgKind == WG_KIND_CONFIGURED) {
                            String cfgId = extractRegistryId(ns, rel, PFX_WG_CONFIGURED);
                            if (cfgId != null) {
                                excludedConfiguredFeatures.add(cfgId);
                            }
                        }
                    } else if (wgKind == WG_KIND_CONFIGURED) {
                        String cfgId = extractRegistryId(ns, rel, PFX_WG_CONFIGURED);
                        if (cfgId != null) {
                            allowedConfiguredFeatures.add(cfgId);
                        }
                    } else if (wgKind == WG_KIND_PLACED) {
                        String targetId = normalizeResourceId(scan.topLevelFeature);
                        if (targetId == null) {
                            relIt.remove();
                            excludedServerKeys.add(fullKey);
                            unloadedReasons.put(fullKey, "missing or invalid 'feature' reference");
                            deferredCodec++;
                        } else {
                            keptPlacedFeatures.add(new PlacedFeatureRef(ns, rel, fullKey, targetId));
                        }
                    }
                }
                if (rels.isEmpty()) {
                    regNsIt.remove();
                }
            }

            // Transitively exclude placed_feature entries whose configured_feature was excluded
            // or does not resolve in the effective configured_feature registry for mcVersion
            // (accepted pack entries or verified built-in vanilla configured features).
            if (!keptPlacedFeatures.isEmpty()) {
                for (int i = 0; i < keptPlacedFeatures.size(); i++) {
                    PlacedFeatureRef ref = keptPlacedFeatures.get(i);
                    boolean resolved = !excludedConfiguredFeatures.contains(ref.featureId)
                        && (allowedConfiguredFeatures.contains(ref.featureId)
                            || isBuiltinVanillaConfiguredFeature(mcVersion, ref.featureId));
                    if (!resolved) {
                        TreeSet<String> rels = serverMap.get(ref.namespace);
                        if (rels != null && rels.remove(ref.rel) && rels.isEmpty()) {
                            serverMap.remove(ref.namespace);
                        }
                        if (excludedServerKeys.add(ref.fullKey)) {
                            unloadedReasons.put(
                                ref.fullKey,
                                excludedConfiguredFeatures.contains(ref.featureId)
                                    ? "references unloaded configured_feature '" + ref.featureId + "'"
                                    : "references unresolved configured_feature '" + ref.featureId + "'"
                            );
                            deferredTransitive++;
                        }
                    }
                }
            }

            Map<String, byte[]> synthesizedServerData = null;
            if (allowCustomEnchantments) {
                List<McntDefs.EnchantmentDef> synthesizedDefs = null;
                for (int si = 0; si < MAX_SLOTS; si++) {
                    Slot s = snap[si];
                    if (s == null || s.contentEnchantments == null) {
                        continue;
                    }
                    McntDefs.EnchantmentDef[] defs = s.contentEnchantments;
                    for (int i = 0; i < defs.length; i++) {
                        McntDefs.EnchantmentDef def = defs[i];
                        if (def == null) {
                            continue;
                        }
                        String id = def.id;
                        if (id == null || id.length() > MAX_PATH_BYTES) {
                            skipped++;
                            continue;
                        }
                        int colon = id.indexOf(':');
                        if (colon <= 0 || colon == id.length() - 1 || id.indexOf(':', colon + 1) >= 0) {
                            skipped++;
                            continue;
                        }
                        String ns = id.substring(0, colon);
                        String path = id.substring(colon + 1);
                        String rel = PFX_ENCHANTMENT + path + SFX_JSON;
                        if (!isValidEnchantmentJson(ns, rel)) {
                            skipped++;
                            continue;
                        }
                        String fullKey = PFX_DATA + ns + "/" + rel;
                        if (NS_MINECRAFT.equals(ns) || isExcludedServerNamespace(ns)
                            || isUnconditionallyExcludedServerData(ns, rel)) {
                            continue;
                        }
                        TreeSet<String> existingRels = serverMap.get(ns);
                        if (existingRels != null && existingRels.contains(rel)) {
                            continue;
                        }
                        if (synthesizedServerData != null && synthesizedServerData.containsKey(fullKey)) {
                            continue;
                        }
                        byte[] jsonBytes;
                        try {
                            jsonBytes = utf8(McntDefs.synthesizeEnchantmentJson(def, mcVersion, id));
                        } catch (IllegalArgumentException e) {
                            skipped++;
                            continue;
                        }
                        if (synthesizedServerData == null) {
                            synthesizedServerData = new HashMap<String, byte[]>();
                        }
                        if (synthesizedDefs == null) {
                            synthesizedDefs = new ArrayList<McntDefs.EnchantmentDef>();
                        }
                        synthesizedServerData.put(fullKey, jsonBytes);
                        synthesizedDefs.add(def);
                        addPath(serverMap, ns, rel);
                    }
                }
                if (synthesizedDefs != null && synthesizedServerData != null) {
                    Map<String, String> tags = McntDefs.synthesizeSupportedItemsTags(synthesizedDefs, mcVersion);
                    for (Map.Entry<String, String> tagEntry : tags.entrySet()) {
                        String tagKey = tagEntry.getKey();
                        String tagJson = tagEntry.getValue();
                        if (tagKey == null || tagJson == null
                            || tagKey.length() > MAX_PATH_BYTES || !tagKey.startsWith(PFX_DATA)) {
                            continue;
                        }
                        int tagSep = tagKey.indexOf('/', PFX_DATA.length());
                        if (tagSep <= PFX_DATA.length() || tagSep + 1 >= tagKey.length()) {
                            continue;
                        }
                        String tagNs = tagKey.substring(PFX_DATA.length(), tagSep);
                        String tagRel = tagKey.substring(tagSep + 1);
                        if (!isSynthesizedMarrowEnchantmentTag(tagNs, tagRel)
                            || !isValidMcNamespace(tagNs) || !isValidMcPath(tagRel)
                            || isUnconditionallyExcludedServerData(tagNs, tagRel)) {
                            continue;
                        }
                        TreeSet<String> existingTagRels = serverMap.get(tagNs);
                        if (existingTagRels != null && existingTagRels.contains(tagRel)) {
                            continue;
                        }
                        synthesizedServerData.put(tagKey, utf8(tagJson));
                        addPath(serverMap, tagNs, tagRel);
                    }
                }
            }

            Map<String, byte[]> collidingSynthTags = null;
            List<McntDefs.BlockDef> baseBlocks = isModernMcVersion(mcVersion) ? collectBlockBases(snap) : null;
            Map<String, String> baseTags = baseBlocks != null
                ? BlockBaseAssets.synthesizeDefaultTags(baseBlocks, knownItemIds)
                : Collections.<String, String>emptyMap();
            Map<String, String> toolTags = mcVersion >= HostAbi.MC_26_4_1
                ? synthesizeBlockToolTags(snap)
                : Collections.<String, String>emptyMap();
            if (!baseTags.isEmpty() || !toolTags.isEmpty()) {
                for (int pass = 0; pass < 2; pass++) {
                    Map<String, String> synthTags = pass == 0 ? baseTags : toolTags;
                    for (Map.Entry<String, String> tagEntry : synthTags.entrySet()) {
                        String tagRel = tagEntry.getKey();
                        String tagKey = PFX_DATA + NS_MINECRAFT + "/" + tagRel;
                        byte[] tagBytes = utf8(tagEntry.getValue());
                        if (tagFirstSlot != null && tagFirstSlot.containsKey(tagKey)) {
                            if (collidingSynthTags == null) {
                                collidingSynthTags = new HashMap<String, byte[]>();
                            }
                            collidingSynthTags.put(tagKey, tagBytes);
                            continue;
                        }
                        if (synthesizedServerData == null) {
                            synthesizedServerData = new HashMap<String, byte[]>();
                        }
                        if (!synthesizedServerData.containsKey(tagKey)) {
                            synthesizedServerData.put(tagKey, tagBytes);
                            addPath(serverMap, NS_MINECRAFT, tagRel);
                        }
                    }
                }
            }

            // Merge data/<ns>/tags/**/*.json present in >= 2 sources (lowest to highest precedence:
            // synthesized BlockBaseAssets/tool tags, then mounted slots 255..0 where slot 0 wins).
            // Single-source tags are never rewritten so their bytes stay identical.
            if (tagMultiSlots != null || collidingSynthTags != null) {
                TreeSet<String> mergeKeys = new TreeSet<String>();
                if (tagMultiSlots != null) {
                    mergeKeys.addAll(tagMultiSlots.keySet());
                }
                if (collidingSynthTags != null) {
                    mergeKeys.addAll(collidingSynthTags.keySet());
                }
                for (String tagKey : mergeKeys) {
                    List<byte[]> sourcesLowToHigh = new ArrayList<byte[]>(4);
                    byte[] synthTag = collidingSynthTags != null ? collidingSynthTags.get(tagKey) : null;
                    if (synthTag != null) {
                        sourcesLowToHigh.add(synthTag);
                    }
                    List<Integer> slotList = tagMultiSlots != null ? tagMultiSlots.get(tagKey) : null;
                    if (slotList != null) {
                        for (int i = slotList.size() - 1; i >= 0; i--) {
                            byte[] raw = lookupExactInSlot(snap[slotList.get(i).intValue()], tagKey);
                            if (raw != null) {
                                sourcesLowToHigh.add(raw);
                            }
                        }
                    } else if (tagFirstSlot != null) {
                        Integer onlySlot = tagFirstSlot.get(tagKey);
                        if (onlySlot != null) {
                            byte[] raw = lookupExactInSlot(snap[onlySlot.intValue()], tagKey);
                            if (raw != null) {
                                sourcesLowToHigh.add(raw);
                            }
                        }
                    }
                    byte[] merged = null;
                    if (sourcesLowToHigh.size() >= 2) {
                        merged = mergeTagJsonSources(tagKey, sourcesLowToHigh);
                    } else if (sourcesLowToHigh.size() == 1 && synthTag != null && sourcesLowToHigh.get(0) == synthTag) {
                        merged = synthTag;
                    }
                    if (merged != null) {
                        if (synthesizedServerData == null) {
                            synthesizedServerData = new HashMap<String, byte[]>();
                        }
                        synthesizedServerData.put(tagKey, merged);
                    }
                }
            }

            // Collect item tags after enchantment synthesis so recipes and advancements can reference
            // generated #marrow:enchantable/mask_XX tags without requiring an explicit tag file.
            Set<String> vfsItemTags = mcVersion >= HostAbi.MC_26_1_2 ? collectVfsItemTags(serverMap) : null;

            boolean adapt264 = mcVersion >= HostAbi.MC_26_4_1;
            Set<String> keptRecipeIds = adapt264 ? new HashSet<String>() : null;
            List<AdvancementRecipeRef> advRecipeRefs = adapt264 ? new ArrayList<AdvancementRecipeRef>() : null;

            // Evaluate recipe/advancement/loot_table JSON payloads against the winning slot (root load conditions only for minecraft recipes).
            Iterator<Map.Entry<String, TreeSet<String>>> nsIt = serverMap.entrySet().iterator();
            while (nsIt.hasNext()) {
                Map.Entry<String, TreeSet<String>> nsEntry = nsIt.next();
                String ns = nsEntry.getKey();
                TreeSet<String> rels = nsEntry.getValue();
                Iterator<String> relIt = rels.iterator();
                while (relIt.hasNext()) {
                    String rel = relIt.next();
                    int kind = classifyServerDataEntry(ns, rel);
                    if (kind == SD_KIND_NONE) {
                        continue;
                    }
                    String fullKey = PFX_DATA + ns + "/" + rel;
                    byte[] payload = lookupExactAcrossSlots(snap, fullKey);
                    String[] outAdvParent = kind == SD_KIND_ADVANCEMENT ? new String[1] : null;
                    byte[][] outRewritten =
                        (adapt264 && (kind == SD_KIND_ADVANCEMENT || kind == SD_KIND_LOOT_TABLE)) ? new byte[1][] : null;
                    List<String> outAdvRecipes = (adapt264 && kind == SD_KIND_ADVANCEMENT) ? new ArrayList<String>(1) : null;
                    String skipReason = serverDataSkipReason(
                        kind, payload, mcVersion, knownItemIds, knownItemNamespaces, knownEntityIds, vfsItemTags,
                        snap, outAdvParent, outRewritten, outAdvRecipes
                    );
                    if (skipReason != null) {
                        if (kind == SD_KIND_RECIPE && allowCustomEnchantments && rel.startsWith(PFX_RECIPE)) {
                            byte[] synthesized = VanillaRecipeSynthesizer.trySynthesizeVanilla(fullKey, payload, mcVersion);
                            if (synthesized != null
                                && serverDataSkipReason(SD_KIND_RECIPE, synthesized, mcVersion, knownItemIds, knownItemNamespaces, vfsItemTags, null) == null) {
                                if (synthesizedServerData == null) {
                                    synthesizedServerData = new HashMap<String, byte[]>();
                                }
                                synthesizedServerData.put(fullKey, synthesized.clone());
                                if (keptRecipeIds != null) {
                                    String recId = extractRegistryId(ns, rel, PFX_RECIPE);
                                    if (recId != null) {
                                        keptRecipeIds.add(recId);
                                    }
                                }
                                continue;
                            }
                        }
                        relIt.remove();
                        excludedServerKeys.add(fullKey);
                        unloadedReasons.put(fullKey, skipReason);
                        if (kind == SD_KIND_RECIPE || kind == SD_KIND_MINECRAFT_RECIPE) {
                            deferredRecipe++;
                        } else if (kind == SD_KIND_ADVANCEMENT) {
                            deferredAdvancement++;
                            String advId = extractAdvancementId(ns, rel);
                            if (advId != null) {
                                excludedAdvancements.add(advId);
                            }
                        } else {
                            deferredLoot++;
                        }
                    } else {
                        if (keptRecipeIds != null && kind == SD_KIND_RECIPE && rel.startsWith(PFX_RECIPE)) {
                            String recId = extractRegistryId(ns, rel, PFX_RECIPE);
                            if (recId != null) {
                                keptRecipeIds.add(recId);
                            }
                        }
                        byte[] rewritten = null;
                        if (outRewritten != null) {
                            rewritten = outRewritten[0];
                        } else if (kind == SD_KIND_RECIPE && mcVersion >= HostAbi.MC_26_4_1) {
                            rewritten = addCookingTimeFor264(payload);
                        }
                        if (rewritten != null) {
                            if (synthesizedServerData == null) {
                                synthesizedServerData = new HashMap<String, byte[]>();
                            }
                            synthesizedServerData.put(fullKey, rewritten);
                        }
                        if (outAdvRecipes != null && !outAdvRecipes.isEmpty()) {
                            String advId = extractAdvancementId(ns, rel);
                            advRecipeRefs.add(new AdvancementRecipeRef(ns, rel, fullKey, advId, outAdvRecipes));
                        }
                        if (outAdvParent != null && outAdvParent[0] != null) {
                            String parentId = normalizeResourceId(outAdvParent[0]);
                            if (parentId != null && !parentId.startsWith(NS_MINECRAFT + ":")) {
                                String advId = extractAdvancementId(ns, rel);
                                if (advId != null) {
                                    keptAdvancements.add(new AdvancementRef(ns, rel, fullKey, advId, parentId));
                                }
                            }
                        }
                    }
                }
                if (rels.isEmpty()) {
                    nsIt.remove();
                }
            }

            // On 26.4+, promote importer-quarantined data/<ns>/marrow_loot_table/blocks/*.json
            // entries to data/<ns>/loot_table/blocks/*.json when no explicit block loot table exists
            // and stripping non-vanilla modifiers/conditions/copy_components yields valid vanilla JSON.
            if (adapt264) {
                List<String> promoteNs = null;
                List<String> promoteSrcRel = null;
                List<String> promoteDstRel = null;
                for (Map.Entry<String, TreeSet<String>> nsEntry : serverMap.entrySet()) {
                    String ns = nsEntry.getKey();
                    if (NS_MINECRAFT.equals(ns) || !isValidMcNamespace(ns)) {
                        continue;
                    }
                    TreeSet<String> rels = nsEntry.getValue();
                    for (String rel : rels) {
                        if (!rel.startsWith(PFX_MARROW_LOOT_TABLE_BLOCKS) || !rel.endsWith(SFX_JSON)) {
                            continue;
                        }
                        String sub = rel.substring(PFX_MARROW_LOOT_TABLE_BLOCKS.length());
                        if (sub.length() <= SFX_JSON.length()) {
                            continue;
                        }
                        String dstRel = PFX_LOOT_TABLE_BLOCKS + sub;
                        String dstKey = PFX_DATA + ns + "/" + dstRel;
                        if (rels.contains(dstRel) || excludedServerKeys.contains(dstKey)
                            || !isValidMcPath(dstRel) || isUnconditionallyExcludedServerData(ns, dstRel)) {
                            continue;
                        }
                        if (promoteNs == null) {
                            promoteNs = new ArrayList<String>();
                            promoteSrcRel = new ArrayList<String>();
                            promoteDstRel = new ArrayList<String>();
                        }
                        promoteNs.add(ns);
                        promoteSrcRel.add(rel);
                        promoteDstRel.add(dstRel);
                    }
                }
                if (promoteNs != null) {
                    for (int i = 0; i < promoteNs.size(); i++) {
                        String ns = promoteNs.get(i);
                        String srcKey = PFX_DATA + ns + "/" + promoteSrcRel.get(i);
                        String dstRel = promoteDstRel.get(i);
                        String dstKey = PFX_DATA + ns + "/" + dstRel;
                        byte[] payload = lookupExactAcrossSlots(snap, srcKey);
                        byte[] promoted = tryPromoteMarrowLootTableFor264(
                            payload, mcVersion, knownItemIds, knownItemNamespaces, knownEntityIds, snap
                        );
                        if (promoted == null) {
                            continue;
                        }
                        if (synthesizedServerData == null) {
                            synthesizedServerData = new HashMap<String, byte[]>();
                        }
                        synthesizedServerData.put(dstKey, promoted);
                        addPath(serverMap, ns, dstRel);
                    }
                }
            }

            // On 26.4+, recipe_unlocked.conditions.recipes is a HolderSet<Recipe<?>> bound during
            // RegistryDataLoader freeze; defer advancements pointing at missing or deferred mod recipes
            // so unbound recipe holders cannot abort world loading.
            if (advRecipeRefs != null && !advRecipeRefs.isEmpty()) {
                for (int i = 0; i < advRecipeRefs.size(); i++) {
                    AdvancementRecipeRef ref = advRecipeRefs.get(i);
                    String missing = null;
                    for (int j = 0; j < ref.recipeIds.size(); j++) {
                        String recId = ref.recipeIds.get(j);
                        if (!keptRecipeIds.contains(recId)) {
                            missing = recId;
                            break;
                        }
                    }
                    if (missing == null) {
                        continue;
                    }
                    if (ref.id != null) {
                        excludedAdvancements.add(ref.id);
                    }
                    if (synthesizedServerData != null) {
                        synthesizedServerData.remove(ref.fullKey);
                    }
                    TreeSet<String> rels = serverMap.get(ref.namespace);
                    if (rels != null && rels.remove(ref.rel) && rels.isEmpty()) {
                        serverMap.remove(ref.namespace);
                    }
                    if (excludedServerKeys.add(ref.fullKey)) {
                        unloadedReasons.put(ref.fullKey, "references unloaded recipe '" + missing + "'");
                        deferredAdvancement++;
                    }
                }
            }

            // Cascade-defer non-minecraft advancements whose transitive non-minecraft parent was deferred.
            if (!excludedAdvancements.isEmpty() && !keptAdvancements.isEmpty()) {
                boolean progressed = true;
                while (progressed) {
                    progressed = false;
                    for (int i = 0; i < keptAdvancements.size(); i++) {
                        AdvancementRef ref = keptAdvancements.get(i);
                        if (ref == null || !excludedAdvancements.contains(ref.parentId)) {
                            continue;
                        }
                        keptAdvancements.set(i, null);
                        excludedAdvancements.add(ref.id);
                        if (synthesizedServerData != null) {
                            synthesizedServerData.remove(ref.fullKey);
                        }
                        TreeSet<String> rels = serverMap.get(ref.namespace);
                        if (rels != null && rels.remove(ref.rel) && rels.isEmpty()) {
                            serverMap.remove(ref.namespace);
                        }
                        if (excludedServerKeys.add(ref.fullKey)) {
                            unloadedReasons.put(ref.fullKey, "parent advancement '" + ref.parentId + "' was not loaded");
                            deferredAdvancement++;
                        }
                        progressed = true;
                    }
                }
            }

            serverNs.addAll(serverMap.keySet());
            int deferredTotal = deferredLoader + deferredRegistry + deferredCodec + deferredTransitive
                + deferredRecipe + deferredAdvancement + deferredLoot;
            Map<String, String> frozenUnloaded = unloadedReasons.isEmpty()
                ? Collections.<String, String>emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<String, String>(unloadedReasons));
            int reasonsHash = frozenUnloaded.hashCode();
            if (deferredTotal == 0) {
                lastLoggedDeferredTotal = 0;
                lastLoggedDeferredRegistry = 0;
                lastLoggedDeferredCodec = 0;
                lastLoggedDeferredTransitive = 0;
                lastLoggedDeferredRecipe = 0;
                lastLoggedDeferredAdvancement = 0;
                lastLoggedDeferredLoot = 0;
                lastLoggedDeferredHash = 0;
            } else if (deferredTotal != lastLoggedDeferredTotal
                    || deferredRegistry != lastLoggedDeferredRegistry
                    || deferredCodec != lastLoggedDeferredCodec
                    || deferredTransitive != lastLoggedDeferredTransitive
                    || deferredRecipe != lastLoggedDeferredRecipe
                    || deferredAdvancement != lastLoggedDeferredAdvancement
                    || deferredLoot != lastLoggedDeferredLoot
                    || reasonsHash != lastLoggedDeferredHash) {
                lastLoggedDeferredTotal = deferredTotal;
                lastLoggedDeferredRegistry = deferredRegistry;
                lastLoggedDeferredCodec = deferredCodec;
                lastLoggedDeferredTransitive = deferredTransitive;
                lastLoggedDeferredRecipe = deferredRecipe;
                lastLoggedDeferredAdvancement = deferredAdvancement;
                lastLoggedDeferredLoot = deferredLoot;
                lastLoggedDeferredHash = reasonsHash;
                deferredLogMsg = "[Marrow] [WARN] VirtualPackV2: " + deferredTotal
                    + " SERVER_DATA " + (deferredTotal == 1 ? "entry" : "entries") + " not loaded"
                    + " (loader=" + deferredLoader
                    + ", registry=" + deferredRegistry
                    + ", custom_codec=" + deferredCodec
                    + ", transitive=" + deferredTransitive
                    + ", recipe=" + deferredRecipe
                    + ", advancement=" + deferredAdvancement
                    + ", loot=" + deferredLoot + ")";
                reportToWrite = frozenUnloaded;
            }

            if (!pub.devOverrides.isEmpty()) {
                for (String ovKey : pub.devOverrides.keySet()) {
                    int slash = ovKey.indexOf('/', PFX_ASSETS.length());
                    if (slash > PFX_ASSETS.length() && slash + 1 < ovKey.length()) {
                        String ovNs = ovKey.substring(PFX_ASSETS.length(), slash);
                        String ovRel = ovKey.substring(slash + 1);
                        clientNs.add(ovNs);
                        addPath(clientMap, ovNs, ovRel);
                    }
                }
            }

            byte[] mergedBlocksAtlas = null;
            if (mcVersion >= HostAbi.MC_26_1_2 && !clientMap.isEmpty()) {
                TreeSet<String> blockAtlasItems = collectBlockAtlasItemAliases(pub, mcVersion, clientMap);
                if (!blockAtlasItems.isEmpty()) {
                    byte[] existingAtlas = lookupCanonicalAcrossSlots(
                        snap,
                        PFX_ASSETS + NS_MINECRAFT + "/",
                        NS_MINECRAFT + ":",
                        PATH_ATLAS_BLOCKS
                    );
                    mergedBlocksAtlas = mergeBlocksAtlasSources(existingAtlas, blockAtlasItems);
                    clientNs.add(NS_MINECRAFT);
                    addPath(clientMap, NS_MINECRAFT, PATH_ATLAS_BLOCKS);
                }
            }

            Map<String, byte[]> synthesizedClientAssets = null;
            if (mcVersion >= HostAbi.MC_26_1_2 && baseBlocks != null) {
                synthesizedClientAssets = synthesizeBlockBaseClientAssets(baseBlocks, clientMap, clientNs);
            }
            if (mcVersion >= HostAbi.MC_26_1_2 && !clientMap.isEmpty()) {
                Map<String, byte[]> itemDefs = synthesizeClientItemDefs(clientMap, clientNs, knownItemIds);
                if (itemDefs != null) {
                    if (synthesizedClientAssets == null) {
                        synthesizedClientAssets = itemDefs;
                    } else {
                        for (Map.Entry<String, byte[]> e : itemDefs.entrySet()) {
                            synthesizedClientAssets.putIfAbsent(e.getKey(), e.getValue());
                        }
                    }
                }
            }

            if (isExtendedLegacyTextureEnabled() && !clientMap.isEmpty()) {
                for (Map.Entry<String, TreeSet<String>> nsEntry : clientMap.entrySet()) {
                    String ns = nsEntry.getKey();
                    TreeSet<String> rels = nsEntry.getValue();
                    List<String> extraSidecars = null;
                    for (String rel : rels) {
                        if (!isLegacyPluralTexturePng(rel)) {
                            continue;
                        }
                        String sidecar = rel + SFX_MCMETA;
                        if (rels.contains(sidecar)) {
                            continue;
                        }
                        LegacyTextureHit target = resolveLegacyTextureTarget(pub, ns, rel);
                        if (legacyTextureHitExists(target, true)) {
                            if (extraSidecars == null) {
                                extraSidecars = new ArrayList<String>();
                            }
                            extraSidecars.add(sidecar);
                        }
                    }
                    if (extraSidecars != null) {
                        rels.addAll(extraSidecars);
                    }
                }
            }

            built = new IndexSnapshot(
                pub,
                Collections.unmodifiableSet(new LinkedHashSet<String>(clientNs)),
                Collections.unmodifiableSet(new LinkedHashSet<String>(serverNs)),
                freezePathMap(clientMap),
                freezePathMap(serverMap),
                excludedServerKeys.isEmpty()
                    ? Collections.<String>emptySet()
                    : Collections.unmodifiableSet(excludedServerKeys),
                frozenUnloaded,
                synthesizedServerData == null
                    ? Collections.<String, byte[]>emptyMap()
                    : Collections.unmodifiableMap(synthesizedServerData),
                synthesizedClientAssets == null
                    ? Collections.<String, byte[]>emptyMap()
                    : Collections.unmodifiableMap(synthesizedClientAssets),
                skipped,
                deferredTotal,
                mergedBlocksAtlas
            );
            indexSnapshot = built;
        }
        if (deferredLogMsg != null && reportToWrite != null) {
            Path writtenReport = writeUnloadedServerDataReport(gameDir, reportToWrite);
            PrintStream out = System.out;
            if (out != null) {
                if (writtenReport != null) {
                    out.println(deferredLogMsg + " [full list: " + writtenReport + "]");
                } else {
                    out.println(deferredLogMsg);
                }
                int shown = 0;
                for (Map.Entry<String, String> e : reportToWrite.entrySet()) {
                    if (shown >= MAX_INLINE_UNLOADED_LOG) {
                        break;
                    }
                    out.println("[Marrow] [WARN]   not loaded: " + e.getKey() + ": " + e.getValue());
                    shown++;
                }
                int remaining = reportToWrite.size() - shown;
                if (remaining > 0) {
                    String suffix = writtenReport != null ? " (see " + writtenReport + ")" : "";
                    out.println("[Marrow] [WARN]   ... and " + remaining + " more not loaded" + suffix);
                }
            }
        }
        return built;
    }

    private static boolean isClientItemDefPath(String path) {
        return path != null
            && path.startsWith(PFX_ITEMS)
            && path.endsWith(SFX_JSON)
            && path.length() > PFX_ITEMS.length() + SFX_JSON.length();
    }

    private static boolean isSynthesizableClientAssetPath(String path) {
        if (path == null || !path.endsWith(SFX_JSON)) {
            return false;
        }
        return isClientItemDefPath(path)
            || (path.startsWith(PFX_BLOCKSTATES) && path.length() > PFX_BLOCKSTATES.length() + SFX_JSON.length())
            || (path.startsWith(PFX_MODELS_BLOCK) && path.length() > PFX_MODELS_BLOCK.length() + SFX_JSON.length())
            || (path.startsWith(PFX_MODELS_ITEM) && path.length() > PFX_MODELS_ITEM.length() + SFX_JSON.length());
    }

    private static List<McntDefs.BlockDef> collectBlockBases(Slot[] snap) {
        List<McntDefs.BlockDef> out = null;
        Set<String> seen = null;
        for (int si = 0; si < MAX_SLOTS; si++) {
            Slot s = snap[si];
            if (s == null || s.contentBlockBases == null) {
                continue;
            }
            for (McntDefs.BlockDef bd : s.contentBlockBases) {
                if (bd == null || bd.base().isNone() || !McntDefs.isValidChannelId(bd.id())) {
                    continue;
                }
                if (seen == null) {
                    seen = new HashSet<String>();
                    out = new ArrayList<McntDefs.BlockDef>();
                }
                if (seen.add(bd.id())) {
                    out.add(bd);
                }
            }
        }
        return out;
    }

    private static Map<String, byte[]> synthesizeBlockBaseClientAssets(
        List<McntDefs.BlockDef> baseBlocks,
        Map<String, TreeSet<String>> clientMap,
        TreeSet<String> clientNs
    ) {
        Map<String, byte[]> out = null;
        for (McntDefs.BlockDef bd : baseBlocks) {
            int colon = bd.id().indexOf(':');
            if (colon <= 0 || colon >= bd.id().length() - 1) {
                continue;
            }
            String ns = bd.id().substring(0, colon);
            if (NS_MINECRAFT.equals(ns) || !isSafeNamespace(ns)) {
                continue;
            }
            TreeSet<String> existing = clientMap.get(ns);
            Map<String, String> generated = BlockBaseAssets.synthesizeClientAssets(bd, existing);
            for (Map.Entry<String, String> e : generated.entrySet()) {
                String rel = e.getKey();
                if (!isSafePath(rel) || (existing != null && existing.contains(rel))) {
                    continue;
                }
                String fullKey = PFX_ASSETS + ns + "/" + rel;
                if (fullKey.length() > MAX_PATH_BYTES) {
                    continue;
                }
                if (out == null) {
                    out = new HashMap<String, byte[]>();
                }
                if (out.putIfAbsent(fullKey, utf8(e.getValue())) == null) {
                    addPath(clientMap, ns, rel);
                    existing = clientMap.get(ns);
                    clientNs.add(ns);
                }
            }
        }
        return out;
    }

    private static byte[] buildClientItemDefJson(String ns, String kindPrefix, String id) {
        String modelRef = ns + ":" + kindPrefix + id;
        StringBuilder sb = new StringBuilder(48 + modelRef.length());
        sb.append("{\"model\":{\"type\":\"minecraft:model\",\"model\":\"");
        appendJsonEscaped(sb, modelRef);
        sb.append("\"}}");
        return utf8(sb.toString());
    }

    private static Map<String, byte[]> synthesizeClientItemDefs(
        Map<String, TreeSet<String>> clientMap,
        TreeSet<String> clientNs,
        Set<String> knownItemIds
    ) {
        Map<String, byte[]> out = null;
        for (Map.Entry<String, TreeSet<String>> nsEntry : clientMap.entrySet()) {
            String ns = nsEntry.getKey();
            // Skip minecraft so replacing a vanilla item model does not shadow its vanilla item definition.
            if (NS_MINECRAFT.equals(ns)) {
                continue;
            }
            TreeSet<String> rels = nsEntry.getValue();
            List<String> toAdd = null;
            for (String rel : rels) {
                if (!rel.startsWith(PFX_MODELS_ITEM)
                    || !rel.endsWith(SFX_JSON)
                    || rel.length() <= PFX_MODELS_ITEM.length() + SFX_JSON.length()) {
                    continue;
                }
                String id = rel.substring(PFX_MODELS_ITEM.length(), rel.length() - SFX_JSON.length());
                String itemRel = PFX_ITEMS + id + SFX_JSON;
                if (rels.contains(itemRel) || !isSafePath(itemRel)) {
                    continue;
                }
                if (out == null) {
                    out = new HashMap<String, byte[]>();
                }
                if (toAdd == null) {
                    toAdd = new ArrayList<String>();
                }
                out.put(PFX_ASSETS + ns + "/" + itemRel, buildClientItemDefJson(ns, PFX_SPRITE_ITEM, id));
                toAdd.add(itemRel);
            }
            if (toAdd != null) {
                rels.addAll(toAdd);
                clientNs.add(ns);
            }
        }
        if (knownItemIds != null) {
            for (String itemId : knownItemIds) {
                if (itemId == null) {
                    continue;
                }
                int colon = itemId.indexOf(':');
                if (colon <= 0 || colon >= itemId.length() - 1 || itemId.indexOf(':', colon + 1) >= 0) {
                    continue;
                }
                String ns = itemId.substring(0, colon);
                String id = itemId.substring(colon + 1);
                if (NS_MINECRAFT.equals(ns) || !isSafeNamespace(ns) || !isSafePath(id)) {
                    continue;
                }
                TreeSet<String> rels = clientMap.get(ns);
                if (rels == null) {
                    continue;
                }
                String itemRel = PFX_ITEMS + id + SFX_JSON;
                if (rels.contains(itemRel)
                    || rels.contains(PFX_MODELS_ITEM + id + SFX_JSON)
                    || !rels.contains(PFX_MODELS_BLOCK + id + SFX_JSON)
                    || !isSafePath(itemRel)) {
                    continue;
                }
                if (out == null) {
                    out = new HashMap<String, byte[]>();
                }
                out.put(PFX_ASSETS + ns + "/" + itemRel, buildClientItemDefJson(ns, PFX_SPRITE_BLOCK, id));
                rels.add(itemRel);
                clientNs.add(ns);
            }
        }
        return out;
    }

    private static boolean isIndexedServerPath(IndexSnapshot idx, String namespace, String path) {
        String[] paths = idx.serverPaths.get(namespace);
        return paths != null && Arrays.binarySearch(paths, path) >= 0;
    }

    private static List<String> matchPaths(IndexSnapshot idx, boolean isServerData, String namespace, String prefix) {
        if (!isSafeNamespace(namespace)) {
            return Collections.emptyList();
        }
        String[] paths = (isServerData ? idx.serverPaths : idx.clientPaths).get(namespace);
        if (paths == null || paths.length == 0) {
            return Collections.emptyList();
        }
        if (prefix == null || prefix.isEmpty()) {
            return new ArrayList<String>(Arrays.asList(paths));
        }
        boolean trailingSlash = prefix.charAt(prefix.length() - 1) == '/';
        String pfx = trailingSlash ? prefix.substring(0, prefix.length() - 1) : prefix;
        if (!isSafePath(pfx)) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<String>();
        if (!trailingSlash && Arrays.binarySearch(paths, pfx) >= 0) {
            out.add(pfx);
        }
        String wantDir = pfx + "/";
        int pos = Arrays.binarySearch(paths, wantDir);
        int start = pos >= 0 ? pos : (-pos - 1);
        for (int i = start; i < paths.length; i++) {
            String candidate = paths[i];
            if (!candidate.startsWith(wantDir)) {
                break;
            }
            out.add(candidate);
        }
        return out;
    }

    private static byte[] lookupCanonicalAcrossSlots(
        Slot[] snap,
        String dirPrefix,
        String colonPrefix,
        String rel
    ) {
        byte[] dirUtf8 = utf8(dirPrefix + rel);
        long dirHash = Xxh64.hash(dirUtf8, 0, dirUtf8.length, 0L);
        byte[] colonUtf8 = null;
        long colonHash = 0L;
        if (colonPrefix != null) {
            colonUtf8 = utf8(colonPrefix + rel);
            colonHash = Xxh64.hash(colonUtf8, 0, colonUtf8.length, 0L);
        }
        for (int i = 0; i < MAX_SLOTS; i++) {
            Slot s = snap[i];
            if (s == null || s.count == 0) {
                continue;
            }
            byte[] hit = s.lookup(dirUtf8, dirHash);
            if (hit != null) {
                return hit;
            }
            if (colonUtf8 != null) {
                hit = s.lookup(colonUtf8, colonHash);
                if (hit != null) {
                    return hit;
                }
            }
        }
        return null;
    }

    private static byte[] lookupExactAcrossSlots(Slot[] snap, String key) {
        byte[] keyUtf8 = utf8(key);
        long keyHash = Xxh64.hash(keyUtf8, 0, keyUtf8.length, 0L);
        for (int i = 0; i < MAX_SLOTS; i++) {
            Slot s = snap[i];
            if (s == null || s.count == 0) {
                continue;
            }
            byte[] hit = s.lookup(keyUtf8, keyHash);
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    private static byte[] lookupExactInSlot(Slot slot, String key) {
        if (slot == null || slot.count == 0) {
            return null;
        }
        byte[] keyUtf8 = utf8(key);
        long keyHash = Xxh64.hash(keyUtf8, 0, keyUtf8.length, 0L);
        return slot.lookup(keyUtf8, keyHash);
    }

    private static boolean containsExactInSlot(Slot slot, String key) {
        if (slot == null || slot.count == 0) {
            return false;
        }
        byte[] keyUtf8 = utf8(key);
        long keyHash = Xxh64.hash(keyUtf8, 0, keyUtf8.length, 0L);
        return slot.contains(keyUtf8, keyHash);
    }

    private static Slot findExactSlot(Slot[] snap, String key) {
        byte[] keyUtf8 = utf8(key);
        long keyHash = Xxh64.hash(keyUtf8, 0, keyUtf8.length, 0L);
        for (int i = 0; i < MAX_SLOTS; i++) {
            Slot s = snap[i];
            if (s != null && s.count != 0 && s.contains(keyUtf8, keyHash)) {
                return s;
            }
        }
        return null;
    }

    private static void addPath(Map<String, TreeSet<String>> map, String ns, String rel) {
        TreeSet<String> set = map.get(ns);
        if (set == null) {
            set = new TreeSet<String>();
            map.put(ns, set);
        }
        set.add(rel);
    }

    private static Map<String, String[]> freezePathMap(Map<String, TreeSet<String>> src) {
        if (src.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String[]> out = new HashMap<String, String[]>(src.size() * 2);
        for (Map.Entry<String, TreeSet<String>> e : src.entrySet()) {
            TreeSet<String> vals = e.getValue();
            out.put(e.getKey(), vals.toArray(new String[vals.size()]));
        }
        return out;
    }

    private static void checkSlotIndex(int slot) {
        if (slot < 0 || slot >= MAX_SLOTS) {
            throw new IllegalArgumentException("Clot slot out of range [0, " + (MAX_SLOTS - 1) + "]: " + slot);
        }
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void appendJsonEscaped(StringBuilder sb, String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append("\\u00");
                        sb.append(HEX[(c >>> 4) & 0x0F]);
                        sb.append(HEX[c & 0x0F]);
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
    }

    private static long validateClotHeader(byte[] hdr, long backingLen) {
        if (hdr.length < HostCoreRuntime.CLOT_HEADER_AND_DIR_BYTES
            || backingLen < HostCoreRuntime.CLOT_HEADER_AND_DIR_BYTES) {
            throw new IllegalArgumentException("Clot truncated: " + backingLen + " bytes");
        }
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
        if (total < HostCoreRuntime.CLOT_HEADER_AND_DIR_BYTES
            || (total & 63L) != 0L
            || Long.compareUnsigned(total, backingLen) > 0) {
            throw new IllegalArgumentException("Clot invalid total length: " + total + " (backing=" + backingLen + ")");
        }
        int sectCount = Xxh64.le32(hdr, 28);
        if (sectCount < HostCoreRuntime.CLOT_MIN_SECTIONS || sectCount > HostCoreRuntime.CLOT_MAX_SECTIONS) {
            throw new IllegalArgumentException("Clot invalid section count: " + sectCount);
        }
        return total;
    }

    private static SectionSpan sectionSpan(byte[] hdr, long total, int sectIdx) {
        int sectCount = Xxh64.le32(hdr, 28);
        if (sectIdx < 0 || sectIdx >= sectCount) {
            return null;
        }
        int base = HostCoreRuntime.CLOT_HEADER_BYTES + sectIdx * 16;
        long offGranules = Integer.toUnsignedLong(Xxh64.le32(hdr, base));
        long elemCount = Integer.toUnsignedLong(Xxh64.le32(hdr, base + 4));
        long byteLen = Xxh64.le64(hdr, base + 8);
        if (byteLen == 0L) {
            if (elemCount != 0L) {
                throw new IllegalArgumentException("Clot section " + sectIdx + " has non-zero count with 0 length");
            }
            return null;
        }
        long off = offGranules << 6;
        if (off < HostCoreRuntime.CLOT_HEADER_AND_DIR_BYTES
            || off > total
            || Long.compareUnsigned(byteLen, total - off) > 0) {
            throw new IllegalArgumentException("Clot section " + sectIdx + " out of bounds");
        }
        return new SectionSpan(off, elemCount, byteLen);
    }

    private static void validateVfsAndArenaSpans(SectionSpan vfsSpan, SectionSpan arenaSpan) {
        if (vfsSpan.elemCount > MAX_SECTION_BYTES / ASSET_ENTRY_STRIDE
            || vfsSpan.elemCount * ASSET_ENTRY_STRIDE != vfsSpan.byteLen) {
            throw new IllegalArgumentException(
                "Malformed SECT_ASSET_VFS: elemCount=" + vfsSpan.elemCount + " byteLen=" + vfsSpan.byteLen
            );
        }
        if (vfsSpan.byteLen > MAX_SECTION_BYTES) {
            throw new IllegalArgumentException("SECT_ASSET_VFS exceeds " + MAX_SECTION_BYTES + " bytes");
        }
        if (vfsSpan.elemCount > 0L && (arenaSpan == null || arenaSpan.byteLen == 0L)) {
            throw new IllegalArgumentException("Non-empty SECT_ASSET_VFS requires SECT_DATA_ARENA");
        }
        if (arenaSpan != null && arenaSpan.byteLen > MAX_ARENA_LOAD_BYTES) {
            throw new IllegalArgumentException("SECT_DATA_ARENA exceeds " + MAX_ARENA_LOAD_BYTES + " bytes");
        }
    }

    private static byte[] readFullyAt(RandomAccessFile raf, long offset, int len) throws IOException {
        byte[] out = new byte[len];
        if (len > 0) {
            raf.seek(offset);
            raf.readFully(out, 0, len);
        }
        return out;
    }

    private static final class SectionSpan {
        final long offset;
        final long elemCount;
        final long byteLen;

        SectionSpan(long offset, long elemCount, long byteLen) {
            this.offset = offset;
            this.elemCount = elemCount;
            this.byteLen = byteLen;
        }
    }

    private static boolean isExcludedServerNamespace(String namespace) {
        return NS_NEOFORGE.equals(namespace) || NS_FORGE.equals(namespace);
    }

    private static boolean isUnconditionallyExcludedServerData(String namespace, String rel) {
        return unconditionalExcludeReason(namespace, rel) != null;
    }

    private static String unconditionalExcludeReason(String namespace, String rel) {
        if (isExcludedServerNamespace(namespace)) {
            return "loader-only namespace '" + namespace + "'";
        }
        if (NS_COMMON.equals(namespace) && (rel.startsWith(PFX_DATA_MAPS) || "data_maps".equals(rel))) {
            return "loader-only data_maps entry";
        }
        if (rel.startsWith(PFX_NEOFORGE) || NS_NEOFORGE.equals(rel)
            || rel.startsWith(PFX_FORGE) || NS_FORGE.equals(rel)) {
            return "loader-only path (forge/neoforge)";
        }
        return null;
    }

    private static Path writeUnloadedServerDataReport(Path dir, Map<String, String> entries) {
        if (dir == null || entries == null || entries.isEmpty()) {
            return null;
        }
        Path reportPath = dir.resolve(".marrow").resolve("unloaded-server-data.txt");
        StringBuilder sb = new StringBuilder(entries.size() * 96 + 96);
        sb.append("# Marrow VirtualPackV2: ").append(entries.size())
            .append(" SERVER_DATA ").append(entries.size() == 1 ? "entry" : "entries")
            .append(" not loaded\n");
        for (Map.Entry<String, String> e : entries.entrySet()) {
            sb.append(e.getKey()).append(": ").append(e.getValue()).append('\n');
        }
        try {
            Path parent = reportPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(reportPath, sb.toString().getBytes(StandardCharsets.UTF_8));
            return reportPath;
        } catch (IOException e) {
            PrintStream out = System.out;
            if (out != null) {
                out.println("[Marrow] [WARN] VirtualPackV2: failed writing " + reportPath + ": " + e.getMessage());
            }
            return null;
        }
    }

    private static boolean isRegistryDataLoaderDir(String rel) {
        if (rel == null || rel.isEmpty()) {
            return false;
        }
        int slash = rel.indexOf('/');
        if (slash <= 0) {
            return false;
        }
        String dir = rel.substring(0, slash + 1);
        return REGISTRY_DATA_DIRS.contains(dir) || dir.startsWith(PFX_TRIM);
    }

    private static boolean isModernMcVersion(int mcVersion) {
        return mcVersion == HostAbi.MC_1_21_1
            || mcVersion == HostAbi.MC_26_1_2
            || mcVersion == HostAbi.MC_26_4_1;
    }

    private static boolean isSynthesizedMarrowEnchantmentTag(String namespace, String path) {
        return NS_MARROW.equals(namespace)
            && path != null
            && path.startsWith(PFX_MARROW_ENCHANT_MASK_TAG)
            && path.endsWith(SFX_JSON);
    }

    private static boolean isServerTagPath(String path) {
        return path != null && path.startsWith(PFX_TAGS) && path.endsWith(SFX_JSON);
    }

    /**
     * Synthesizes deterministic {@code data/minecraft/tags/block/mineable/{pickaxe,axe,shovel,hoe}.json}
     * and {@code needs_{stone,iron,diamond}_tool.json} payloads from mounted {@code MCNT}
     * {@link McntDefs.BlockDef} records (slot-0 precedence on duplicate block IDs). Only tags with at
     * least one matching block are emitted.
     *
     * <p>{@code BlockDef.minToolTier} follows {@code packages/game/content/defs.blood}:
     * {@code 0} hand, {@code 1} wood, {@code 2} stone, {@code 3} iron, {@code 4+} diamond.
     */
    private static Map<String, String> synthesizeBlockToolTags(Slot[] snap) {
        TreeMap<String, TreeSet<String>> buckets = null;
        HashSet<String> seen = null;
        for (int si = 0; si < MAX_SLOTS; si++) {
            Slot s = snap[si];
            if (s == null || s.contentBlockDefs == null || s.contentBlockDefs.isEmpty()) {
                continue;
            }
            for (McntDefs.BlockDef bd : s.contentBlockDefs.values()) {
                if (bd == null) {
                    continue;
                }
                String id = bd.id();
                if (!McntDefs.isValidChannelId(id) || id.startsWith(NS_MINECRAFT + ":")) {
                    continue;
                }
                if (seen == null) {
                    seen = new HashSet<String>();
                }
                if (!seen.add(id)) {
                    continue;
                }
                if (bd.base().noDefaultTags()) {
                    continue;
                }
                int mask = bd.toolKindMask();
                int tier = bd.minToolTier();
                if ((mask & (McntDefs.TOOL_PICKAXE | McntDefs.TOOL_AXE | McntDefs.TOOL_SHOVEL | McntDefs.TOOL_HOE)) == 0
                    && tier < 2) {
                    continue;
                }
                if (buckets == null) {
                    buckets = new TreeMap<String, TreeSet<String>>();
                }
                if ((mask & McntDefs.TOOL_PICKAXE) != 0) {
                    addPath(buckets, "tags/block/mineable/pickaxe.json", id);
                }
                if ((mask & McntDefs.TOOL_AXE) != 0) {
                    addPath(buckets, "tags/block/mineable/axe.json", id);
                }
                if ((mask & McntDefs.TOOL_SHOVEL) != 0) {
                    addPath(buckets, "tags/block/mineable/shovel.json", id);
                }
                if ((mask & McntDefs.TOOL_HOE) != 0) {
                    addPath(buckets, "tags/block/mineable/hoe.json", id);
                }
                if (tier == 2) {
                    addPath(buckets, "tags/block/needs_stone_tool.json", id);
                } else if (tier == 3) {
                    addPath(buckets, "tags/block/needs_iron_tool.json", id);
                } else if (tier >= 4) {
                    addPath(buckets, "tags/block/needs_diamond_tool.json", id);
                }
            }
        }
        if (buckets == null || buckets.isEmpty()) {
            return Collections.<String, String>emptyMap();
        }
        LinkedHashMap<String, String> out = new LinkedHashMap<String, String>(buckets.size());
        for (Map.Entry<String, TreeSet<String>> e : buckets.entrySet()) {
            StringBuilder sb = new StringBuilder(64);
            sb.append("{\"replace\":false,\"values\":[");
            boolean first = true;
            for (String v : e.getValue()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append('"');
                appendJsonEscaped(sb, v);
                sb.append('"');
            }
            sb.append("]}");
            out.put(e.getKey(), sb.toString());
        }
        return out;
    }

    private static String normalizeTagEntryKey(String id) {
        if (id == null || id.isEmpty()) {
            return null;
        }
        if (id.charAt(0) == '#') {
            String inner = normalizeResourceId(id.substring(1));
            return inner != null ? ("#" + inner) : null;
        }
        return normalizeResourceId(id);
    }

    /**
     * Merges {@code data/<ns>/tags/} JSON payloads ordered from lowest to highest precedence
     * (synthesized defaults first, then mounted slots {@code 255..0} so slot 0 wins). Matches
     * vanilla {@code TagLoader} stacking: a source with {@code "replace": true} clears earlier
     * entries and sets {@code "replace": true} on the merged payload. Duplicate entry IDs are
     * collapsed in deterministic first-seen order; {@code required: true} (string form) wins over
     * {@code required: false}.
     */
    private static byte[] mergeTagJsonSources(String tagKey, List<byte[]> sourcesLowToHigh) {
        boolean replace = false;
        int validSources = 0;
        LinkedHashMap<String, String> idByKey = new LinkedHashMap<String, String>();
        HashMap<String, Boolean> requiredByKey = new HashMap<String, Boolean>();
        for (int i = 0; i < sourcesLowToHigh.size(); i++) {
            String text = decodeStrictUtf8(sourcesLowToHigh.get(i));
            JsonVal parsed = text != null ? new StrictJsonParser(text, MAX_REGISTRY_JSON_DEPTH).parse() : null;
            if (!(parsed instanceof JsonObj)) {
                warnMalformedTagMerge(tagKey, "invalid JSON object");
                continue;
            }
            JsonObj obj = (JsonObj) parsed;
            JsonArr values = obj.getArray("values");
            if (values == null) {
                warnMalformedTagMerge(tagKey, "missing 'values' array");
                continue;
            }
            validSources++;
            JsonVal repVal = obj.get("replace");
            if (repVal instanceof JsonBool && ((JsonBool) repVal).value) {
                idByKey.clear();
                requiredByKey.clear();
                replace = true;
            }
            for (int j = 0; j < values.items.size(); j++) {
                JsonVal item = values.items.get(j);
                String id = null;
                boolean required = true;
                if (item instanceof JsonStr) {
                    id = ((JsonStr) item).value;
                } else if (item instanceof JsonObj) {
                    JsonObj eo = (JsonObj) item;
                    id = eo.getString("id");
                    JsonVal reqVal = eo.get("required");
                    if (reqVal instanceof JsonBool) {
                        required = ((JsonBool) reqVal).value;
                    }
                }
                String key = normalizeTagEntryKey(id);
                if (key == null) {
                    continue;
                }
                Boolean prev = requiredByKey.get(key);
                if (prev == null) {
                    idByKey.put(key, id);
                    requiredByKey.put(key, Boolean.valueOf(required));
                } else if (required && !prev.booleanValue()) {
                    requiredByKey.put(key, Boolean.TRUE);
                }
            }
        }
        if (validSources == 0) {
            return null;
        }
        JsonArr outValues = new JsonArr();
        for (Map.Entry<String, String> e : idByKey.entrySet()) {
            String id = e.getValue();
            if (Boolean.TRUE.equals(requiredByKey.get(e.getKey()))) {
                outValues.add(new JsonStr(id));
            } else {
                JsonObj eo = new JsonObj();
                eo.put("id", new JsonStr(id));
                eo.put("required", JsonBool.FALSE);
                outValues.add(eo);
            }
        }
        JsonObj out = new JsonObj();
        out.put("replace", replace ? JsonBool.TRUE : JsonBool.FALSE);
        out.put("values", outValues);
        return serializeJson(out);
    }

    private static void warnMalformedTagMerge(String tagKey, String reason) {
        PrintStream out = System.out;
        if (out != null) {
            out.println("[Marrow] [WARN] VirtualPackV2: skipping malformed tag source for " + tagKey + ": " + reason);
        }
    }

    private static boolean isMcIdentifierChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.';
    }

    private static boolean isValidMcNamespace(String namespace) {
        if (!isSafeNamespace(namespace)) {
            return false;
        }
        for (int i = 0; i < namespace.length(); i++) {
            if (!isMcIdentifierChar(namespace.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidMcPath(String path) {
        if (!isSafePath(path)) {
            return false;
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c != '/' && !isMcIdentifierChar(c)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidMcResourceLocation(String raw) {
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        int colon = raw.indexOf(':');
        if (colon < 0) {
            return isValidMcPath(raw);
        }
        if (colon == 0 || colon == raw.length() - 1 || raw.indexOf(':', colon + 1) >= 0) {
            return false;
        }
        return isValidMcNamespace(raw.substring(0, colon)) && isValidMcPath(raw.substring(colon + 1));
    }

    private static boolean isValidEnchantmentJson(String namespace, String rel) {
        if (namespace == null || rel == null || !rel.startsWith(PFX_ENCHANTMENT) || !rel.endsWith(SFX_JSON)) {
            return false;
        }
        if (namespace.length() > MAX_PATH_BYTES
            || rel.length() > MAX_PATH_BYTES
            || PFX_DATA.length() + namespace.length() + 1 + rel.length() > MAX_PATH_BYTES) {
            return false;
        }
        int stemEnd = rel.length() - SFX_JSON.length();
        if (stemEnd <= PFX_ENCHANTMENT.length()) {
            return false;
        }
        String stem = rel.substring(PFX_ENCHANTMENT.length(), stemEnd);
        if (!isValidMcNamespace(namespace) || !isValidMcPath(stem)) {
            return false;
        }
        String id = namespace + ":" + stem;
        if (!isSafePath(rel) || !isSafeResourceRef(id)) {
            return false;
        }
        try {
            return (PFX_DATA + namespace + "/" + rel).equals(McntDefs.enchantmentResourcePath(id));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static int worldgenFeatureKind(String rel) {
        if (rel == null) {
            return WG_KIND_NONE;
        }
        if (rel.startsWith(PFX_WG_CONFIGURED)) {
            return WG_KIND_CONFIGURED;
        }
        if (rel.startsWith(PFX_WG_PLACED)) {
            return WG_KIND_PLACED;
        }
        return WG_KIND_NONE;
    }

    /**
     * Translates a pre-26.4 {@code worldgen/configured_feature/*.json} payload into Minecraft
     * {@code 26.4.1}'s flattened {@code worldgen/feature/*.json} shape: hoists keys from the
     * top-level {@code "config"} object and collapses bare {@code "state": {"Name": "ns:id"}}
     * objects (without {@code "Properties"}) to {@code "state": "ns:id"}.
     */
    public static byte[] translateConfiguredFeature264(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return bytes;
        }
        JsonObj root = parseJsonObj(bytes);
        if (root == null) {
            return bytes;
        }
        boolean changed = false;
        JsonVal cfgVal = root.fields.get("config");
        if (cfgVal instanceof JsonObj) {
            root.fields.remove("config");
            JsonObj cfg = (JsonObj) cfgVal;
            for (Map.Entry<String, JsonVal> e : cfg.fields.entrySet()) {
                if (!root.fields.containsKey(e.getKey())) {
                    root.fields.put(e.getKey(), e.getValue());
                }
            }
            changed = true;
        }
        if (collapseBareBlockStateNames(root, 0)) {
            changed = true;
        }
        return changed ? serializeJson(root) : bytes;
    }

    private static boolean collapseBareBlockStateNames(JsonVal val, int depth) {
        if (depth > 16 || val == null) {
            return false;
        }
        boolean changed = false;
        if (val instanceof JsonObj) {
            JsonObj obj = (JsonObj) val;
            for (Map.Entry<String, JsonVal> e : new ArrayList<Map.Entry<String, JsonVal>>(obj.fields.entrySet())) {
                JsonVal child = e.getValue();
                if ("state".equals(e.getKey()) && child instanceof JsonObj) {
                    JsonObj so = (JsonObj) child;
                    JsonVal nameVal = so.fields.get("Name");
                    if (so.fields.size() == 1 && nameVal instanceof JsonStr) {
                        obj.fields.put("state", nameVal);
                        changed = true;
                        continue;
                    }
                }
                if (collapseBareBlockStateNames(child, depth + 1)) {
                    changed = true;
                }
            }
        } else if (val instanceof JsonArr) {
            JsonArr arr = (JsonArr) val;
            for (int i = 0; i < arr.items.size(); i++) {
                if (collapseBareBlockStateNames(arr.items.get(i), depth + 1)) {
                    changed = true;
                }
            }
        }
        return changed;
    }

    private static boolean isValidWorldgenFeatureJson(String namespace, String rel) {
        if (namespace == null || rel == null || !rel.endsWith(SFX_JSON)) {
            return false;
        }
        int kind = worldgenFeatureKind(rel);
        if (kind == WG_KIND_NONE) {
            return false;
        }
        String pfx = kind == WG_KIND_CONFIGURED ? PFX_WG_CONFIGURED : PFX_WG_PLACED;
        if (namespace.length() > MAX_PATH_BYTES
            || rel.length() > MAX_PATH_BYTES
            || PFX_DATA.length() + namespace.length() + 1 + rel.length() > MAX_PATH_BYTES) {
            return false;
        }
        int stemEnd = rel.length() - SFX_JSON.length();
        if (stemEnd <= pfx.length()) {
            return false;
        }
        String stem = rel.substring(pfx.length(), stemEnd);
        if (!isValidMcNamespace(namespace) || !isValidMcPath(stem)) {
            return false;
        }
        String id = namespace + ":" + stem;
        return isSafePath(rel) && isSafeResourceRef(id);
    }

    private static boolean isNonMinecraftRegistryData(
        String namespace,
        String rel,
        boolean allowModernCustomRegistry
    ) {
        if (NS_MINECRAFT.equals(namespace) || !isRegistryDataLoaderDir(rel)) {
            return false;
        }
        return !(allowModernCustomRegistry
            && (isValidEnchantmentJson(namespace, rel) || isValidWorldgenFeatureJson(namespace, rel)));
    }

    private static boolean isRegistryDataLoaderPath(String rel) {
        return rel != null && rel.endsWith(SFX_JSON) && isRegistryDataLoaderDir(rel);
    }

    private static byte[] readMcntFromBytes(byte[] clotBytes, long total) {
        SectionSpan span = sectionSpan(clotBytes, total, HostCoreRuntime.SECT_CONTENT_DEFS);
        if (span == null || span.byteLen < ItemDef88.MCNT_HEADER_AND_DIR_BYTES || span.byteLen > MAX_SECTION_BYTES) {
            return null;
        }
        return Arrays.copyOfRange(clotBytes, (int) span.offset, (int) (span.offset + span.byteLen));
    }

    private static byte[] readMcntFromFile(RandomAccessFile raf, byte[] hdr, long total)
        throws IOException {
        SectionSpan span = sectionSpan(hdr, total, HostCoreRuntime.SECT_CONTENT_DEFS);
        if (span == null || span.byteLen < ItemDef88.MCNT_HEADER_AND_DIR_BYTES || span.byteLen > MAX_SECTION_BYTES) {
            return null;
        }
        return readFullyAt(raf, span.offset, (int) span.byteLen);
    }

    private static McntDefs.EnchantmentDef[] extractContentEnchantments(byte[] mcnt) {
        if (mcnt == null || mcnt.length < McntDefs.MCNT_HEADER_AND_DIR_BYTES) {
            return null;
        }
        if (Xxh64.le32(mcnt, 0) != McntDefs.MCNT_MAGIC) {
            return null;
        }
        int dirBase = McntDefs.MCNT_HEADER_BYTES
            + McntDefs.TBL_ENCHANTMENT * McntDefs.MCNT_DIR_ENTRY_BYTES;
        if (Xxh64.le32(mcnt, dirBase) == 0
            && Xxh64.le32(mcnt, dirBase + 4) == 0
            && Xxh64.le32(mcnt, dirBase + 8) == 0) {
            return null;
        }
        McntDefs.EnchantmentDef[] defs;
        try {
            defs = McntDefs.parseEnchantments(mcnt);
        } catch (IllegalArgumentException e) {
            PrintStream out = System.out;
            if (out != null) {
                out.println(
                    "[Marrow] [WARN] VirtualPackV2: ignoring malformed MCNT enchantment table: " + e.getMessage()
                );
            }
            return null;
        }
        return defs.length == 0 ? null : defs;
    }

    private static Map<String, McntDefs.BlockDef> extractContentBlockDefs(byte[] mcnt) {
        if (mcnt == null || mcnt.length < McntDefs.MCNT_HEADER_AND_DIR_BYTES) {
            return null;
        }
        if (Xxh64.le32(mcnt, 0) != McntDefs.MCNT_MAGIC) {
            return null;
        }
        McntDefs.BlockDef[] defs;
        try {
            defs = McntDefs.decodeBlocksFromMcnt(mcnt, 0);
        } catch (IllegalArgumentException e) {
            PrintStream out = System.out;
            if (out != null) {
                out.println("[Marrow] [WARN] VirtualPackV2: ignoring malformed MCNT block defs: " + e.getMessage());
            }
            return null;
        }
        if (defs.length == 0) {
            return null;
        }
        LinkedHashMap<String, McntDefs.BlockDef> map = new LinkedHashMap<String, McntDefs.BlockDef>(defs.length * 2);
        for (McntDefs.BlockDef bd : defs) {
            String id = bd.id();
            if (id != null && !id.isEmpty() && id.indexOf(':') > 0) {
                map.putIfAbsent(id, bd);
            }
        }
        return map.isEmpty() ? null : Collections.unmodifiableMap(map);
    }

    private static McntDefs.BlockDef[] extractContentBlockBases(
        byte[] mcnt,
        Map<String, McntDefs.BlockDef> decoded
    ) {
        if (decoded == null || mcnt == null || mcnt.length < McntDefs.MCNT_HEADER_AND_DIR_BYTES) {
            return null;
        }
        if ((Xxh64.le32(mcnt, 8) & McntDefs.MCNT_FLAG_BLOCK_BASES) == 0) {
            return null;
        }
        int n = 0;
        for (McntDefs.BlockDef bd : decoded.values()) {
            if (!bd.base().isNone()) {
                n++;
            }
        }
        if (n == 0) {
            return null;
        }
        McntDefs.BlockDef[] out = new McntDefs.BlockDef[n];
        int w = 0;
        for (McntDefs.BlockDef bd : decoded.values()) {
            if (!bd.base().isNone()) {
                out[w++] = bd;
            }
        }
        return out;
    }

    private static Set<String> extractContentItemIds(byte[] mcnt) {
        if (mcnt == null || mcnt.length < ItemDef88.MCNT_HEADER_AND_DIR_BYTES) {
            return null;
        }
        if (Xxh64.le32(mcnt, 0) != ItemDef88.MCNT_MAGIC) {
            return null;
        }
        ItemDef88[] defs;
        try {
            defs = ItemDef88.decodeTableFromMcnt(mcnt);
        } catch (IllegalArgumentException e) {
            PrintStream out = System.out;
            if (out != null) {
                out.println("[Marrow] [WARN] VirtualPackV2: ignoring malformed MCNT item table: " + e.getMessage());
            }
            return null;
        }
        if (defs.length == 0) {
            return null;
        }
        HashSet<String> ids = new HashSet<String>(defs.length * 2);
        for (int i = 0; i < defs.length; i++) {
            String id = defs[i].id;
            if (id != null && !id.isEmpty() && id.indexOf(':') > 0) {
                ids.add(id);
            }
        }
        return ids.isEmpty() ? null : Collections.unmodifiableSet(ids);
    }

    private static Set<String> extractContentEntityIds(byte[] mcnt) {
        if (mcnt == null || mcnt.length < McntDefs.MCNT_HEADER_AND_DIR_BYTES) {
            return null;
        }
        if (Xxh64.le32(mcnt, 0) != McntDefs.MCNT_MAGIC) {
            return null;
        }
        int dirBase = McntDefs.MCNT_HEADER_BYTES
            + McntDefs.TBL_ENTITY * McntDefs.MCNT_DIR_ENTRY_BYTES;
        if (Xxh64.le32(mcnt, dirBase) == 0
            && Xxh64.le32(mcnt, dirBase + 4) == 0
            && Xxh64.le32(mcnt, dirBase + 8) == 0) {
            return null;
        }
        McntDefs.EntityDef[] defs;
        try {
            defs = McntDefs.parseEntities(mcnt);
        } catch (IllegalArgumentException e) {
            PrintStream out = System.out;
            if (out != null) {
                out.println("[Marrow] [WARN] VirtualPackV2: ignoring malformed MCNT entity table: " + e.getMessage());
            }
            return null;
        }
        if (defs.length == 0) {
            return null;
        }
        HashSet<String> ids = new HashSet<String>(defs.length * 2);
        for (int i = 0; i < defs.length; i++) {
            String id = defs[i].id;
            if (id != null && !id.isEmpty() && id.indexOf(':') > 0) {
                ids.add(id);
            }
        }
        return ids.isEmpty() ? null : Collections.unmodifiableSet(ids);
    }

    private static Set<String> extractContentBlockIds(byte[] mcnt) {
        if (mcnt == null) {
            return null;
        }
        if (mcnt.length < ItemDef88.MCNT_HEADER_AND_DIR_BYTES
            || Xxh64.le32(mcnt, 0) != ItemDef88.MCNT_MAGIC
            || Xxh64.le32(mcnt, 4) != ItemDef88.MCNT_VERSION
            || Xxh64.le32(mcnt, 12) != ItemDef88.MCNT_TABLE_COUNT) {
            warnMalformedMcntBlockTable("invalid header");
            return Collections.emptySet();
        }
        long total = Xxh64.le64(mcnt, 16);
        if (total < ItemDef88.MCNT_HEADER_AND_DIR_BYTES || total > mcnt.length) {
            warnMalformedMcntBlockTable("bad total length " + total);
            return Collections.emptySet();
        }
        long poolOff = Integer.toUnsignedLong(Xxh64.le32(mcnt, 24));
        long poolLen = Integer.toUnsignedLong(Xxh64.le32(mcnt, 28));
        boolean poolValid = poolLen == 0L
            ? (poolOff == 0L || (poolOff >= ItemDef88.MCNT_HEADER_AND_DIR_BYTES && poolOff <= total))
            : (poolOff >= ItemDef88.MCNT_HEADER_AND_DIR_BYTES && poolOff <= total && poolLen <= total - poolOff);
        if (!poolValid) {
            warnMalformedMcntBlockTable("string pool out of bounds");
            return Collections.emptySet();
        }
        int dirBase = ItemDef88.MCNT_HEADER_BYTES
            + McntDefs.TBL_BLOCK * ItemDef88.MCNT_DIR_ENTRY_BYTES;
        long blkOff = Integer.toUnsignedLong(Xxh64.le32(mcnt, dirBase));
        long blkCnt = Integer.toUnsignedLong(Xxh64.le32(mcnt, dirBase + 4));
        int stride = Xxh64.le32(mcnt, dirBase + 8);
        if (blkCnt == 0L) {
            if (stride != 0 && stride != McntDefs.STRIDE_BLOCK) {
                warnMalformedMcntBlockTable("bad TBL_BLOCK stride " + stride);
            }
            return Collections.emptySet();
        }
        if (stride != McntDefs.STRIDE_BLOCK || blkCnt > MAX_MCNT_BLOCKS) {
            warnMalformedMcntBlockTable("bad TBL_BLOCK stride/count " + stride + "/" + blkCnt);
            return Collections.emptySet();
        }
        long byteLen = blkCnt * McntDefs.STRIDE_BLOCK;
        if (blkOff < ItemDef88.MCNT_HEADER_AND_DIR_BYTES || blkOff > total || byteLen > total - blkOff) {
            warnMalformedMcntBlockTable("TBL_BLOCK out of bounds");
            return Collections.emptySet();
        }
        int count = (int) blkCnt;
        int base = (int) blkOff;
        int po = (int) poolOff;
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        HashSet<String> ids = new HashSet<String>(Math.max(16, count * 2));
        for (int i = 0; i < count; i++) {
            int at = base + i * McntDefs.STRIDE_BLOCK;
            long nameOff = Integer.toUnsignedLong(Xxh64.le32(mcnt, at + 8));
            long nameLen = Integer.toUnsignedLong(Xxh64.le32(mcnt, at + 12));
            if (nameLen == 0L || nameOff > poolLen || nameLen > poolLen - nameOff) {
                continue;
            }
            String id;
            try {
                id = decoder.reset().decode(ByteBuffer.wrap(mcnt, po + (int) nameOff, (int) nameLen)).toString();
            } catch (CharacterCodingException e) {
                continue;
            }
            if (id.indexOf(':') > 0 && isValidMcResourceLocation(id)) {
                ids.add(id);
            }
        }
        return ids.isEmpty() ? Collections.<String>emptySet() : Collections.unmodifiableSet(ids);
    }

    private static void warnMalformedMcntBlockTable(String reason) {
        PrintStream out = System.out;
        if (out != null) {
            out.println("[Marrow] [WARN] VirtualPackV2: ignoring malformed MCNT block table: " + reason);
        }
    }

    private static Set<String> collectVfsItemTags(Map<String, TreeSet<String>> serverMap) {
        HashSet<String> tags = new HashSet<String>();
        for (Map.Entry<String, TreeSet<String>> entry : serverMap.entrySet()) {
            String ns = entry.getKey();
            for (String rel : entry.getValue()) {
                if (!rel.endsWith(SFX_JSON)) {
                    continue;
                }
                String pfx = null;
                if (rel.startsWith(PFX_TAGS_ITEM)) {
                    pfx = PFX_TAGS_ITEM;
                } else if (rel.startsWith(PFX_TAGS_ITEMS)) {
                    pfx = PFX_TAGS_ITEMS;
                }
                if (pfx != null && rel.length() > pfx.length() + SFX_JSON.length()) {
                    tags.add(ns + ":" + rel.substring(pfx.length(), rel.length() - SFX_JSON.length()));
                }
            }
        }
        return tags;
    }

    private static int classifyServerDataEntry(String namespace, String rel) {
        if (rel == null || !rel.endsWith(SFX_JSON)) {
            return SD_KIND_NONE;
        }
        if (NS_MINECRAFT.equals(namespace)) {
            if (rel.startsWith(PFX_RECIPE) || rel.startsWith(PFX_RECIPES)) {
                return SD_KIND_MINECRAFT_RECIPE;
            }
            return SD_KIND_NONE;
        }
        if (rel.startsWith(PFX_RECIPE) || rel.startsWith(PFX_RECIPES)) {
            return SD_KIND_RECIPE;
        }
        if (rel.startsWith(PFX_ADVANCEMENT) || rel.startsWith(PFX_ADVANCEMENTS)) {
            return SD_KIND_ADVANCEMENT;
        }
        if (rel.startsWith(PFX_LOOT_TABLE) || rel.startsWith(PFX_LOOT_TABLES)) {
            return SD_KIND_LOOT_TABLE;
        }
        return SD_KIND_NONE;
    }

    private static boolean isLoaderPrefixedKey(String key) {
        return key != null && (key.startsWith(COLON_NEOFORGE) || key.startsWith(COLON_FORGE));
    }

    private static boolean isOpaqueCustomDataKey(String key) {
        return KEY_MC_CUSTOM_DATA.equals(key) || KEY_CUSTOM_DATA.equals(key);
    }

    private static boolean isComponentOrPredicateMapKey(String key) {
        return KEY_COMPONENTS.equals(key) || KEY_PREDICATES.equals(key);
    }

    private static boolean containsLoaderPrefixedKey(JsonVal val, String parentKey, int depth) {
        if (val == null || depth > MAX_REGISTRY_JSON_DEPTH) {
            return false;
        }
        if (val instanceof JsonObj) {
            JsonObj obj = (JsonObj) val;
            boolean inComponentMap = isComponentOrPredicateMapKey(parentKey);
            for (Map.Entry<String, JsonVal> e : obj.fields.entrySet()) {
                String k = e.getKey();
                if (isLoaderPrefixedKey(k)) {
                    return true;
                }
                if (inComponentMap && isOpaqueCustomDataKey(k)) {
                    continue;
                }
                if (containsLoaderPrefixedKey(e.getValue(), k, depth + 1)) {
                    return true;
                }
            }
        } else if (val instanceof JsonArr) {
            JsonArr arr = (JsonArr) val;
            for (int i = 0; i < arr.items.size(); i++) {
                if (containsLoaderPrefixedKey(arr.items.get(i), null, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasNonMinecraftMapKey(JsonObj obj) {
        if (obj == null || obj.fields.isEmpty()) {
            return false;
        }
        for (String key : obj.fields.keySet()) {
            if (isNonMinecraftNamespaced(key)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isUnknownModItem(
        String id,
        int mcVersion,
        Set<String> knownItemIds,
        Set<String> knownItemNamespaces
    ) {
        if (id == null || id.isEmpty() || id.charAt(0) == '#'
            || knownItemIds == null || knownItemNamespaces == null || knownItemNamespaces.isEmpty()) {
            return false;
        }
        int colon = id.indexOf(':');
        if (colon <= 0) {
            return false;
        }
        String ns = id.substring(0, colon);
        if (NS_MINECRAFT.equals(ns)) {
            return false;
        }
        // Marrow is standalone on 26.4.1+: no external loader can register items outside MCNT,
        // so items in unloaded non-minecraft namespaces are also unknown once MCNT items exist.
        if (mcVersion < HostAbi.MC_26_4_1 && !knownItemNamespaces.contains(ns)) {
            return false;
        }
        return !knownItemIds.contains(id);
    }

    private static boolean isMissingModItemTag(String tagId, Set<String> vfsItemTags) {
        if (vfsItemTags == null || !isNonMinecraftNamespaced(tagId)) {
            return false;
        }
        return !vfsItemTags.contains(tagId);
    }

    private static String extractAdvancementId(String namespace, String rel) {
        if (rel.startsWith(PFX_ADVANCEMENT)) {
            return extractRegistryId(namespace, rel, PFX_ADVANCEMENT);
        }
        if (rel.startsWith(PFX_ADVANCEMENTS)) {
            return extractRegistryId(namespace, rel, PFX_ADVANCEMENTS);
        }
        return null;
    }

    private static boolean shouldDeferServerDataEntry(
        int kind,
        byte[] rawBytes,
        int mcVersion,
        Set<String> knownItemIds,
        Set<String> knownItemNamespaces,
        Set<String> vfsItemTags
    ) {
        return serverDataSkipReason(kind, rawBytes, mcVersion, knownItemIds, knownItemNamespaces, vfsItemTags, null) != null;
    }

    private static String serverDataSkipReason(
        int kind,
        byte[] rawBytes,
        int mcVersion,
        Set<String> knownItemIds,
        Set<String> knownItemNamespaces,
        Set<String> vfsItemTags,
        String[] outAdvancementParent
    ) {
        return serverDataSkipReason(
            kind, rawBytes, mcVersion, knownItemIds, knownItemNamespaces, null, vfsItemTags,
            null, outAdvancementParent, null, null
        );
    }

    private static String serverDataSkipReason(
        int kind,
        byte[] rawBytes,
        int mcVersion,
        Set<String> knownItemIds,
        Set<String> knownItemNamespaces,
        Set<String> knownEntityIds,
        Set<String> vfsItemTags,
        Slot[] blockDefSlots,
        String[] outAdvancementParent,
        byte[][] outRewritten,
        List<String> outAdvancementRecipes
    ) {
        String text = decodeStrictUtf8(rawBytes);
        if (text == null) {
            return "invalid UTF-8 or empty file";
        }
        JsonVal parsed = new StrictJsonParser(text, MAX_REGISTRY_JSON_DEPTH).parse();
        if (!(parsed instanceof JsonObj)) {
            return "invalid JSON (expected a JSON object)";
        }
        JsonObj root = (JsonObj) parsed;
        if (kind == SD_KIND_MINECRAFT_RECIPE) {
            return rootLoadConditionReason(root);
        }
        if (containsLoaderPrefixedKey(root, null, 0)) {
            return "contains loader-prefixed key (forge:/neoforge:)";
        }
        if (kind == SD_KIND_RECIPE) {
            return recipeSkipReason(root, mcVersion, knownItemIds, knownItemNamespaces, vfsItemTags);
        }
        if (kind == SD_KIND_LOOT_TABLE) {
            String reason = lootValSkipReason(
                root, null, false, mcVersion, knownItemIds, knownItemNamespaces, knownEntityIds, 0
            );
            if (reason != null) {
                return reason;
            }
            if (mcVersion >= HostAbi.MC_26_4_1) {
                boolean[] changed = new boolean[1];
                String normReason = normalizeLootTableFor264(root, blockDefSlots, false, changed, 0);
                if (normReason != null) {
                    return normReason;
                }
                if (changed[0] && outRewritten != null && outRewritten.length > 0) {
                    outRewritten[0] = serializeJson(root);
                }
            }
            return null;
        }
        if (kind == SD_KIND_ADVANCEMENT) {
            String reason = advancementSkipReason(
                root, mcVersion, knownItemIds, knownItemNamespaces, knownEntityIds, vfsItemTags
            );
            if (reason != null) {
                return reason;
            }
            if (mcVersion >= HostAbi.MC_26_4_1) {
                boolean[] changed = new boolean[1];
                String normReason = normalizeAdvancementFor264(root, changed, outAdvancementRecipes);
                if (normReason != null) {
                    return normReason;
                }
                if (changed[0] && outRewritten != null && outRewritten.length > 0) {
                    outRewritten[0] = serializeJson(root);
                }
            }
            if (outAdvancementParent != null && outAdvancementParent.length > 0) {
                outAdvancementParent[0] = root.getString("parent");
            }
            return null;
        }
        return null;
    }

    private static String rootLoadConditionReason(JsonObj root) {
        if (root.fields.containsKey(KEY_FABRIC_LOAD_CONDITIONS)) {
            return "unsupported loader condition '" + KEY_FABRIC_LOAD_CONDITIONS + "'";
        }
        if (root.fields.containsKey(KEY_QUILT_LOAD_CONDITIONS)) {
            return "unsupported loader condition '" + KEY_QUILT_LOAD_CONDITIONS + "'";
        }
        return null;
    }

    private static String recipeSkipReason(
        JsonObj root,
        int mcVersion,
        Set<String> knownItemIds,
        Set<String> knownItemNamespaces,
        Set<String> vfsItemTags
    ) {
        String condReason = rootLoadConditionReason(root);
        if (condReason != null) {
            return condReason;
        }
        String recipeType = root.getString("type");
        if (isNonMinecraftNamespaced(recipeType)) {
            return "unsupported recipe type '" + recipeType + "'";
        }
        boolean isBrewing = "minecraft:brewing".equals(normalizeResourceId(recipeType));
        String[] singleFields = { "ingredient", "template", "base", "addition", "input", "material" };
        for (int i = 0; i < singleFields.length; i++) {
            String field = singleFields[i];
            // 26.4.1 minecraft:brewing uses an object `input` (item + potion_contents), not an Ingredient.
            if (isBrewing && "input".equals(field)) {
                continue;
            }
            String r = recipeIngredientSkipReason(root.get(field), field, mcVersion, knownItemIds, knownItemNamespaces, vfsItemTags, 0);
            if (r != null) {
                return r;
            }
        }
        JsonArr ingredients = root.getArray("ingredients");
        if (ingredients != null) {
            for (int i = 0; i < ingredients.items.size(); i++) {
                String r = recipeIngredientSkipReason(
                    ingredients.items.get(i), "ingredients[" + i + "]", mcVersion, knownItemIds, knownItemNamespaces, vfsItemTags, 0
                );
                if (r != null) {
                    return r;
                }
            }
        }
        JsonObj keyObj = root.getObject("key");
        if (keyObj != null) {
            for (Map.Entry<String, JsonVal> e : keyObj.fields.entrySet()) {
                String r = recipeIngredientSkipReason(
                    e.getValue(), "key." + e.getKey(), mcVersion, knownItemIds, knownItemNamespaces, vfsItemTags, 0
                );
                if (r != null) {
                    return r;
                }
            }
        }
        JsonVal result = root.get("result");
        if (result instanceof JsonStr) {
            String resId = ((JsonStr) result).value;
            if (isUnknownModItem(resId, mcVersion, knownItemIds, knownItemNamespaces)) {
                return "result: references unregistered item '" + resId + "'";
            }
            return null;
        }
        if (result instanceof JsonObj) {
            JsonObj resObj = (JsonObj) result;
            String resId = resObj.getString("id");
            if (isUnknownModItem(resId, mcVersion, knownItemIds, knownItemNamespaces)) {
                return "result.id: references unregistered item '" + resId + "'";
            }
            String resItem = resObj.getString("item");
            if (isUnknownModItem(resItem, mcVersion, knownItemIds, knownItemNamespaces)) {
                return "result.item: references unregistered item '" + resItem + "'";
            }
            if (hasNonMinecraftMapKey(resObj.getObject("components"))) {
                return "result.components: uses non-vanilla component key";
            }
        }
        return null;
    }

    private static String recipeIngredientSkipReason(
        JsonVal val,
        String fieldPath,
        int mcVersion,
        Set<String> knownItemIds,
        Set<String> knownItemNamespaces,
        Set<String> vfsItemTags,
        int depth
    ) {
        if (val == null || depth > MAX_MODEL_JSON_DEPTH) {
            return null;
        }
        if (val instanceof JsonStr) {
            String s = ((JsonStr) val).value;
            if (mcVersion >= HostAbi.MC_1_21_1 && mcVersion < HostAbi.MC_26_1_2) {
                return fieldPath + ": string ingredient '" + s + "' requires object format on this Minecraft version";
            }
            if (s.startsWith("#")) {
                if (mcVersion >= HostAbi.MC_26_1_2 && isMissingModItemTag(s.substring(1), vfsItemTags)) {
                    return fieldPath + ": references missing item tag '" + s + "'";
                }
                return null;
            }
            if (isUnknownModItem(s, mcVersion, knownItemIds, knownItemNamespaces)) {
                return fieldPath + ": references unregistered item '" + s + "'";
            }
            return null;
        }
        if (val instanceof JsonArr) {
            JsonArr arr = (JsonArr) val;
            for (int i = 0; i < arr.items.size(); i++) {
                String r = recipeIngredientSkipReason(
                    arr.items.get(i), fieldPath + "[" + i + "]", mcVersion, knownItemIds, knownItemNamespaces, vfsItemTags, depth + 1
                );
                if (r != null) {
                    return r;
                }
            }
            return null;
        }
        if (val instanceof JsonObj) {
            JsonObj obj = (JsonObj) val;
            String ingType = obj.getString("type");
            if (isNonMinecraftNamespaced(ingType)) {
                return fieldPath + ": unsupported ingredient type '" + ingType + "'";
            }
            String item = obj.getString("item");
            String tag = obj.getString("tag");
            if (mcVersion >= HostAbi.MC_26_1_2) {
                if (item != null) {
                    return fieldPath + ": use \"" + item + "\" instead of {\"item\": ...}";
                }
                if (tag != null) {
                    return fieldPath + ": use \"#" + tag + "\" instead of {\"tag\": ...}";
                }
            }
            if (isUnknownModItem(item, mcVersion, knownItemIds, knownItemNamespaces)) {
                return fieldPath + ": references unregistered item '" + item + "'";
            }
            if (mcVersion >= HostAbi.MC_26_1_2 && isMissingModItemTag(tag, vfsItemTags)) {
                return fieldPath + ": references missing item tag '#" + tag + "'";
            }
            if (hasNonMinecraftMapKey(obj.getObject("components"))
                || hasNonMinecraftMapKey(obj.getObject("predicates"))) {
                return fieldPath + ": uses non-vanilla component or predicate key";
            }
            for (Map.Entry<String, JsonVal> e : obj.fields.entrySet()) {
                String k = e.getKey();
                if ("components".equals(k) || "predicates".equals(k)) {
                    continue;
                }
                JsonVal child = e.getValue();
                if (child instanceof JsonObj || child instanceof JsonArr) {
                    String r = recipeIngredientSkipReason(
                        child, fieldPath + "." + k, mcVersion, knownItemIds, knownItemNamespaces, vfsItemTags, depth + 1
                    );
                    if (r != null) {
                        return r;
                    }
                }
            }
        }
        return null;
    }

    private static String lootValSkipReason(
        JsonVal val,
        String parentKey,
        boolean inEntityPredicate,
        int mcVersion,
        Set<String> knownItemIds,
        Set<String> knownItemNamespaces,
        Set<String> knownEntityIds,
        int depth
    ) {
        if (val == null || depth > MAX_REGISTRY_JSON_DEPTH) {
            return null;
        }
        if (val instanceof JsonArr) {
            JsonArr arr = (JsonArr) val;
            for (int i = 0; i < arr.items.size(); i++) {
                String r = lootValSkipReason(
                    arr.items.get(i), null, false, mcVersion,
                    knownItemIds, knownItemNamespaces, knownEntityIds, depth + 1
                );
                if (r != null) {
                    return r;
                }
            }
            return null;
        }
        if (val instanceof JsonObj) {
            JsonObj obj = (JsonObj) val;
            String type = obj.getString("type");
            if (inEntityPredicate) {
                if (hasNonMinecraftMapKey(obj)) {
                    return "uses non-vanilla entity predicate key";
                }
                String er = entityTypeValSkipReason(obj.get("type"), knownEntityIds);
                if (er == null) {
                    er = entityTypeValSkipReason(obj.get("minecraft:entity_type"), knownEntityIds);
                }
                if (er == null) {
                    er = entityTypeValSkipReason(obj.get("entity_type"), knownEntityIds);
                }
                if (er != null) {
                    return er;
                }
            } else if (isNonMinecraftNamespaced(type)) {
                return "unsupported loot type '" + type + "'";
            }
            String cond = obj.getString("condition");
            if (isNonMinecraftNamespaced(cond)) {
                return "unsupported loot condition '" + cond + "'";
            }
            String fn = obj.getString("function");
            if (isNonMinecraftNamespaced(fn)) {
                return "unsupported loot function '" + fn + "'";
            }
            String predType = obj.getString("predicate_type");
            if (isNonMinecraftNamespaced(predType)) {
                return "unsupported loot predicate_type '" + predType + "'";
            }
            String ser = obj.getString("serializer");
            if (isNonMinecraftNamespaced(ser)) {
                return "unsupported loot serializer '" + ser + "'";
            }
            if (!inEntityPredicate && ("minecraft:item".equals(type) || "item".equals(type))) {
                String name = obj.getString("name");
                if (isUnknownModItem(name, mcVersion, knownItemIds, knownItemNamespaces)) {
                    return "references unregistered item '" + name + "'";
                }
            }
            if (hasNonMinecraftMapKey(obj.getObject("components"))
                || hasNonMinecraftMapKey(obj.getObject("predicates"))) {
                return "uses non-vanilla component or predicate key";
            }
            String condOrType = !inEntityPredicate ? normalizeResourceId(type != null ? type : cond) : null;
            boolean isEntityProps = "minecraft:entity_properties".equals(condOrType);
            boolean inComponentMap = isComponentOrPredicateMapKey(parentKey);
            for (Map.Entry<String, JsonVal> e : obj.fields.entrySet()) {
                String k = e.getKey();
                if (inComponentMap && isOpaqueCustomDataKey(k)) {
                    continue;
                }
                JsonVal child = e.getValue();
                if (child instanceof JsonObj || child instanceof JsonArr) {
                    boolean childEntityPred = isEntityProps && "predicate".equals(k) && child instanceof JsonObj;
                    String r = lootValSkipReason(
                        child, k, childEntityPred, mcVersion,
                        knownItemIds, knownItemNamespaces, knownEntityIds, depth + 1
                    );
                    if (r != null) {
                        return r;
                    }
                }
            }
        }
        return null;
    }

    private static String advancementSkipReason(
        JsonObj root,
        int mcVersion,
        Set<String> knownItemIds,
        Set<String> knownItemNamespaces,
        Set<String> knownEntityIds,
        Set<String> vfsItemTags
    ) {
        JsonObj display = root.getObject("display");
        if (display != null) {
            JsonObj icon = display.getObject("icon");
            if (icon != null) {
                String iconId = icon.getString("id");
                if (isUnknownModItem(iconId, mcVersion, knownItemIds, knownItemNamespaces)) {
                    return "display.icon: references unregistered item '" + iconId + "'";
                }
                String iconItem = icon.getString("item");
                if (isUnknownModItem(iconItem, mcVersion, knownItemIds, knownItemNamespaces)) {
                    return "display.icon: references unregistered item '" + iconItem + "'";
                }
                if (hasNonMinecraftMapKey(icon.getObject("components"))) {
                    return "display.icon.components: uses non-vanilla component key";
                }
            }
        }
        JsonObj criteria = root.getObject("criteria");
        if (criteria != null) {
            for (Map.Entry<String, JsonVal> e : criteria.fields.entrySet()) {
                JsonVal critVal = e.getValue();
                if (!(critVal instanceof JsonObj)) {
                    continue;
                }
                JsonObj crit = (JsonObj) critVal;
                String trigger = crit.getString("trigger");
                if (isNonMinecraftNamespaced(trigger)) {
                    return "criteria." + e.getKey() + ": unsupported trigger '" + trigger + "'";
                }
                JsonObj conditions = crit.getObject("conditions");
                if (conditions != null) {
                    String r = advancementConditionSkipReason(
                        conditions, "conditions", false, mcVersion,
                        knownItemIds, knownItemNamespaces, knownEntityIds, vfsItemTags, 0
                    );
                    if (r != null) {
                        return "criteria." + e.getKey() + ": " + r;
                    }
                }
            }
        }
        return null;
    }

    private static String advancementConditionSkipReason(
        JsonVal val,
        String parentKey,
        boolean inEntityPredicate,
        int mcVersion,
        Set<String> knownItemIds,
        Set<String> knownItemNamespaces,
        Set<String> knownEntityIds,
        Set<String> vfsItemTags,
        int depth
    ) {
        if (val == null || depth > MAX_REGISTRY_JSON_DEPTH) {
            return null;
        }
        if (val instanceof JsonStr) {
            if ("items".equals(parentKey)) {
                return advancementItemRefSkipReason(((JsonStr) val).value, mcVersion, knownItemIds, knownItemNamespaces, vfsItemTags);
            }
            return null;
        }
        if (val instanceof JsonArr) {
            JsonArr arr = (JsonArr) val;
            boolean isItems = "items".equals(parentKey);
            for (int i = 0; i < arr.items.size(); i++) {
                JsonVal item = arr.items.get(i);
                if (isItems && item instanceof JsonStr) {
                    String r = advancementItemRefSkipReason(((JsonStr) item).value, mcVersion, knownItemIds, knownItemNamespaces, vfsItemTags);
                    if (r != null) {
                        return r;
                    }
                    continue;
                }
                String r = advancementConditionSkipReason(
                    item, isItems ? "item" : null, false, mcVersion,
                    knownItemIds, knownItemNamespaces, knownEntityIds, vfsItemTags, depth + 1
                );
                if (r != null) {
                    return r;
                }
            }
            return null;
        }
        if (val instanceof JsonObj) {
            JsonObj obj = (JsonObj) val;
            String cond = obj.getString("condition");
            if (isNonMinecraftNamespaced(cond)) {
                return "unsupported condition '" + cond + "'";
            }
            String predType = obj.getString("predicate_type");
            if (isNonMinecraftNamespaced(predType)) {
                return "unsupported predicate_type '" + predType + "'";
            }
            String type = obj.getString("type");
            if (inEntityPredicate) {
                if (hasNonMinecraftMapKey(obj)) {
                    return "uses non-vanilla entity predicate key";
                }
                String er = entityTypeValSkipReason(obj.get("type"), knownEntityIds);
                if (er == null) {
                    er = entityTypeValSkipReason(obj.get("minecraft:entity_type"), knownEntityIds);
                }
                if (er == null) {
                    er = entityTypeValSkipReason(obj.get("entity_type"), knownEntityIds);
                }
                if (er != null) {
                    return er;
                }
            } else if (isNonMinecraftNamespaced(type)) {
                return "unsupported condition type '" + type + "'";
            }
            if (hasNonMinecraftMapKey(obj.getObject("predicates"))
                || hasNonMinecraftMapKey(obj.getObject("components"))) {
                return "uses non-vanilla component or predicate key";
            }
            String condOrType = !inEntityPredicate ? normalizeResourceId(type != null ? type : cond) : null;
            boolean isEntityProps = "minecraft:entity_properties".equals(condOrType);
            boolean inComponentMap = isComponentOrPredicateMapKey(parentKey);
            for (Map.Entry<String, JsonVal> e : obj.fields.entrySet()) {
                String k = e.getKey();
                if (inComponentMap && isOpaqueCustomDataKey(k)) {
                    continue;
                }
                JsonVal child = e.getValue();
                if (child instanceof JsonObj || child instanceof JsonArr || "items".equals(k)) {
                    boolean childEntityPred = isEntityProps && "predicate".equals(k) && child instanceof JsonObj;
                    String r = advancementConditionSkipReason(
                        child, k, childEntityPred, mcVersion,
                        knownItemIds, knownItemNamespaces, knownEntityIds, vfsItemTags, depth + 1
                    );
                    if (r != null) {
                        return r;
                    }
                }
            }
        }
        return null;
    }

    private static String entityTypeValSkipReason(JsonVal val, Set<String> knownEntityIds) {
        if (val instanceof JsonStr) {
            return entityTypeRefSkipReason(((JsonStr) val).value, knownEntityIds);
        }
        if (val instanceof JsonArr) {
            JsonArr arr = (JsonArr) val;
            for (int i = 0; i < arr.items.size(); i++) {
                JsonVal item = arr.items.get(i);
                if (item instanceof JsonStr) {
                    String r = entityTypeRefSkipReason(((JsonStr) item).value, knownEntityIds);
                    if (r != null) {
                        return r;
                    }
                }
            }
        }
        return null;
    }

    private static String entityTypeRefSkipReason(String ref, Set<String> knownEntityIds) {
        if (ref == null || ref.isEmpty() || ref.charAt(0) == '#') {
            return null;
        }
        if (isNonMinecraftNamespaced(ref) && (knownEntityIds == null || !knownEntityIds.contains(ref))) {
            return "references unregistered entity '" + ref + "'";
        }
        return null;
    }

    private static String advancementItemRefSkipReason(
        String ref,
        int mcVersion,
        Set<String> knownItemIds,
        Set<String> knownItemNamespaces,
        Set<String> vfsItemTags
    ) {
        if (ref == null || ref.isEmpty()) {
            return null;
        }
        if (ref.charAt(0) == '#') {
            if (mcVersion >= HostAbi.MC_26_1_2 && isMissingModItemTag(ref.substring(1), vfsItemTags)) {
                return "references missing item tag '" + ref + "'";
            }
            return null;
        }
        if (isUnknownModItem(ref, mcVersion, knownItemIds, knownItemNamespaces)) {
            return "references unregistered item '" + ref + "'";
        }
        return null;
    }
    private static String extractRegistryId(String namespace, String rel, String dirPrefix) {
        if (!rel.startsWith(dirPrefix) || !rel.endsWith(SFX_JSON)) {
            return null;
        }
        int idStart = dirPrefix.length();
        int idEnd = rel.length() - SFX_JSON.length();
        if (idEnd <= idStart) {
            return null;
        }
        return namespace + ":" + rel.substring(idStart, idEnd);
    }

    private static String normalizeResourceId(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        return raw.indexOf(':') >= 0 ? raw : (NS_MINECRAFT + ":" + raw);
    }

    private static boolean isCodecTypeKey(String key) {
        return "type".equals(key)
            || "predicate_type".equals(key)
            || "processor_type".equals(key)
            || "element_type".equals(key)
            || "rule_test".equals(key)
            || "serializer".equals(key)
            || "condition".equals(key)
            || "function".equals(key)
            || key.endsWith("_type");
    }

    private static boolean isNonMinecraftNamespaced(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        int colon = value.indexOf(':');
        if (colon <= 0) {
            return false;
        }
        if (colon == NS_MINECRAFT.length() && value.startsWith(NS_MINECRAFT)) {
            return false;
        }
        for (int i = 0; i < colon; i++) {
            char c = value.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.')) {
                return false;
            }
        }
        return true;
    }

    private static String decodeStrictUtf8(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        int offset = 0;
        if (bytes.length >= 3
            && (bytes[0] & 0xFF) == 0xEF
            && (bytes[1] & 0xFF) == 0xBB
            && (bytes[2] & 0xFF) == 0xBF) {
            offset = 3;
        }
        try {
            CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
            return decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static RegistryJsonScan scanRegistryJson(
        byte[] bytes,
        boolean checkEnchantmentMaps,
        int wgKind,
        boolean strictWorldgenAllowlist,
        int mcVersion,
        Set<String> knownBlockIds
    ) {
        RegistryJsonScan out = new RegistryJsonScan();
        String text = decodeStrictUtf8(bytes);
        if (text == null) {
            out.invalid = true;
            return out;
        }
        boolean checkLoaderKeys = checkEnchantmentMaps || wgKind != WG_KIND_NONE;
        new JsonCodecScanner(text, checkEnchantmentMaps, checkLoaderKeys, out).scan();
        if (checkLoaderKeys && !out.invalid && !out.hasCustomCodec) {
            JsonVal parsed = new StrictJsonParser(text, MAX_REGISTRY_JSON_DEPTH).parse();
            if (!(parsed instanceof JsonObj)) {
                out.invalid = true;
                return out;
            }
            JsonObj root = (JsonObj) parsed;
            if (checkEnchantmentMaps) {
                if (!isValidVanillaEnchantment(root, mcVersion)) {
                    out.invalid = true;
                }
            } else if (wgKind == WG_KIND_CONFIGURED) {
                if (!isValidVanillaConfiguredFeature(root, mcVersion, knownBlockIds, strictWorldgenAllowlist)) {
                    out.invalid = true;
                }
            } else if (wgKind == WG_KIND_PLACED) {
                if (!isValidVanillaPlacedFeature(root, mcVersion, knownBlockIds)) {
                    out.invalid = true;
                } else {
                    out.topLevelFeature = root.getString("feature");
                }
            }
        }
        return out;
    }

    /**
     * Validates an explicit vanilla {@code enchantment/*.json} definition against Minecraft's
     * {@code Enchantment.DIRECT_CODEC} required fields, types, and numeric ranges so incomplete
     * definitions are deferred instead of breaking registry loading or hiding MCNT synthesis.
     */
    private static boolean isValidVanillaEnchantment(JsonObj root, int mcVersion) {
        if (root == null) {
            return false;
        }
        if (!isValidTextComponent(root.get("description"), 0)) {
            return false;
        }
        if (!isValidHolderSet(root.get("supported_items"))) {
            return false;
        }
        JsonVal primaryItems = root.get("primary_items");
        if (primaryItems != null && !isValidHolderSet(primaryItems)) {
            return false;
        }
        if (!isJsonIntInRange(root.get("weight"), 1, 1024)) {
            return false;
        }
        if (!isJsonIntInRange(root.get("max_level"), 1, 255)) {
            return false;
        }
        if (!isValidEnchantmentCost(root.get("min_cost"))
            || !isValidEnchantmentCost(root.get("max_cost"))) {
            return false;
        }
        if (!isJsonIntInRange(root.get("anvil_cost"), 0, Integer.MAX_VALUE)) {
            return false;
        }
        JsonVal slotsVal = root.get("slots");
        if (!(slotsVal instanceof JsonArr)) {
            return false;
        }
        JsonArr slots = (JsonArr) slotsVal;
        for (int i = 0; i < slots.items.size(); i++) {
            JsonVal item = slots.items.get(i);
            if (!(item instanceof JsonStr) || !isValidEquipmentSlotGroup(((JsonStr) item).value, mcVersion)) {
                return false;
            }
        }
        JsonVal exclusiveSet = root.get("exclusive_set");
        if (exclusiveSet != null && !isValidHolderSet(exclusiveSet)) {
            return false;
        }
        JsonVal effects = root.get("effects");
        return effects == null || (effects instanceof JsonObj && isValidEnchantmentEffects((JsonObj) effects, mcVersion));
    }

    private static final int ENCH_EFFECT_VALUE = 1;
    private static final int ENCH_EFFECT_ENTITY = 2;
    private static final int ENCH_EFFECT_LOCATION = 3;
    private static final int ENCH_EFFECT_DAMAGE_IMMUNITY = 4;

    private static final int ENCH_TARGET_NONE = 0;
    private static final int ENCH_TARGET_BOTH = 1;
    private static final int ENCH_TARGET_NON_DAMAGE = 2;

    private static final float PLAY_SOUND_MIN = 1.0E-5f;
    private static final float PLAY_SOUND_MAX_VOLUME = 10.0f;
    private static final float PLAY_SOUND_MAX_PITCH = 2.0f;
    private static final int PLAY_SOUND_MAX_LIST = 255;

    private static boolean allowsMc21EnchantmentCodec(int mcVersion) {
        return mcVersion == 0 || mcVersion == HostAbi.MC_1_21_1;
    }

    private static boolean allowsMc26EnchantmentCodec(int mcVersion) {
        return mcVersion == 0 || mcVersion >= HostAbi.MC_26_1_2;
    }

    private static String vanillaRegistryPath(String raw) {
        if (!isValidMcResourceLocation(raw)) {
            return null;
        }
        int colon = raw.indexOf(':');
        if (colon < 0) {
            return raw;
        }
        return NS_MINECRAFT.equals(raw.substring(0, colon)) ? raw.substring(colon + 1) : null;
    }

    private static boolean isValidEnchantmentEffects(JsonObj effects, int mcVersion) {
        for (Map.Entry<String, JsonVal> entry : effects.fields.entrySet()) {
            String key = vanillaRegistryPath(entry.getKey());
            if (key == null || !isValidEnchantmentEffectComponent(key, entry.getValue(), mcVersion, 0)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidEnchantmentEffectComponent(String key, JsonVal val, int mcVersion, int depth) {
        if (val == null || depth > MAX_REGISTRY_JSON_DEPTH) {
            return false;
        }
        switch (key) {
            case "damage_protection":
            case "damage":
            case "smash_damage_per_fallen_block":
            case "knockback":
            case "armor_effectiveness":
            case "item_damage":
            case "ammo_use":
            case "projectile_piercing":
            case "projectile_spread":
            case "projectile_count":
            case "trident_return_acceleration":
            case "fishing_time_reduction":
            case "fishing_luck_bonus":
            case "block_experience":
            case "mob_experience":
            case "repair_with_xp":
                return isValidConditionalEffectList(val, ENCH_EFFECT_VALUE, ENCH_TARGET_NONE, mcVersion, depth + 1);
            case "damage_immunity":
                return isValidConditionalEffectList(val, ENCH_EFFECT_DAMAGE_IMMUNITY, ENCH_TARGET_NONE, mcVersion, depth + 1);
            case "post_attack":
                return isValidConditionalEffectList(val, ENCH_EFFECT_ENTITY, ENCH_TARGET_BOTH, mcVersion, depth + 1);
            case "post_piercing_attack":
                return allowsMc26EnchantmentCodec(mcVersion)
                    && isValidConditionalEffectList(val, ENCH_EFFECT_ENTITY, ENCH_TARGET_NONE, mcVersion, depth + 1);
            case "hit_block":
            case "tick":
            case "projectile_spawned":
                return isValidConditionalEffectList(val, ENCH_EFFECT_ENTITY, ENCH_TARGET_NONE, mcVersion, depth + 1);
            case "equipment_drops":
                return isValidConditionalEffectList(val, ENCH_EFFECT_VALUE, ENCH_TARGET_NON_DAMAGE, mcVersion, depth + 1);
            case "location_changed":
                return isValidConditionalEffectList(val, ENCH_EFFECT_LOCATION, ENCH_TARGET_NONE, mcVersion, depth + 1);
            case "attributes":
                if (!(val instanceof JsonArr)) {
                    return false;
                }
                JsonArr attrs = (JsonArr) val;
                for (int i = 0; i < attrs.items.size(); i++) {
                    if (!isValidEnchantmentAttributeEffect(attrs.items.get(i), mcVersion, depth + 1)) {
                        return false;
                    }
                }
                return true;
            case "crossbow_charge_time":
            case "trident_spin_attack_strength":
                return isValidEnchantmentValueEffect(val, mcVersion, depth + 1);
            case "crossbow_charging_sounds":
                if (!(val instanceof JsonArr)) {
                    return false;
                }
                JsonArr sounds = (JsonArr) val;
                for (int i = 0; i < sounds.items.size(); i++) {
                    if (!isValidChargingSounds(sounds.items.get(i))) {
                        return false;
                    }
                }
                return true;
            case "trident_sound":
                if (!(val instanceof JsonArr)) {
                    return false;
                }
                JsonArr tridentSounds = (JsonArr) val;
                for (int i = 0; i < tridentSounds.items.size(); i++) {
                    if (!isValidSoundEventRef(tridentSounds.items.get(i))) {
                        return false;
                    }
                }
                return true;
            case "prevent_equipment_drop":
            case "prevent_armor_change":
                return val instanceof JsonObj;
            default:
                return false;
        }
    }

    private static boolean isValidConditionalEffectList(
        JsonVal val,
        int effectKind,
        int targetMode,
        int mcVersion,
        int depth
    ) {
        if (!(val instanceof JsonArr) || depth > MAX_REGISTRY_JSON_DEPTH) {
            return false;
        }
        JsonArr arr = (JsonArr) val;
        for (int i = 0; i < arr.items.size(); i++) {
            JsonVal item = arr.items.get(i);
            if (!(item instanceof JsonObj)) {
                return false;
            }
            JsonObj obj = (JsonObj) item;
            if (targetMode == ENCH_TARGET_BOTH) {
                if (!isValidEnchantmentTarget(obj.getString("enchanted"), true)
                    || !isValidEnchantmentTarget(obj.getString("affected"), true)) {
                    return false;
                }
            } else if (targetMode == ENCH_TARGET_NON_DAMAGE) {
                if (!isValidEnchantmentTarget(obj.getString("enchanted"), false)) {
                    return false;
                }
            }
            JsonVal effect = obj.get("effect");
            boolean ok;
            switch (effectKind) {
                case ENCH_EFFECT_VALUE:
                    ok = isValidEnchantmentValueEffect(effect, mcVersion, depth + 1);
                    break;
                case ENCH_EFFECT_ENTITY:
                    ok = isValidEnchantmentEntityEffect(effect, mcVersion, depth + 1);
                    break;
                case ENCH_EFFECT_LOCATION:
                    ok = isValidEnchantmentLocationEffect(effect, mcVersion, depth + 1);
                    break;
                case ENCH_EFFECT_DAMAGE_IMMUNITY:
                    ok = effect instanceof JsonObj;
                    break;
                default:
                    ok = false;
                    break;
            }
            if (!ok) {
                return false;
            }
            JsonVal req = obj.get("requirements");
            if (req != null && !isValidLootCondition(req, mcVersion, depth + 1)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidEnchantmentTarget(String target, boolean allowDamagingEntity) {
        if ("attacker".equals(target) || "victim".equals(target)) {
            return true;
        }
        return allowDamagingEntity && "damaging_entity".equals(target);
    }

    private static boolean isValidEnchantmentValueEffect(JsonVal val, int mcVersion, int depth) {
        if (!(val instanceof JsonObj) || depth > MAX_REGISTRY_JSON_DEPTH) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        String type = vanillaRegistryPath(obj.getString("type"));
        if (type == null) {
            return false;
        }
        switch (type) {
            case "add":
            case "set":
                return isValidLevelBasedValue(obj.get("value"), mcVersion, depth + 1);
            case "multiply":
                return isValidLevelBasedValue(obj.get("factor"), mcVersion, depth + 1);
            case "remove_binomial":
                return isValidLevelBasedValue(obj.get("chance"), mcVersion, depth + 1);
            case "exponential":
                return allowsMc26EnchantmentCodec(mcVersion)
                    && isValidLevelBasedValue(obj.get("base"), mcVersion, depth + 1)
                    && isValidLevelBasedValue(obj.get("exponent"), mcVersion, depth + 1);
            case "all_of":
                JsonVal nested = obj.get("effects");
                if (!(nested instanceof JsonArr)) {
                    return false;
                }
                JsonArr arr = (JsonArr) nested;
                for (int i = 0; i < arr.items.size(); i++) {
                    if (!isValidEnchantmentValueEffect(arr.items.get(i), mcVersion, depth + 1)) {
                        return false;
                    }
                }
                return true;
            default:
                return false;
        }
    }

    private static boolean isValidEnchantmentEntityEffect(JsonVal val, int mcVersion, int depth) {
        if (!(val instanceof JsonObj) || depth > MAX_REGISTRY_JSON_DEPTH) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        String type = vanillaRegistryPath(obj.getString("type"));
        if (type == null) {
            return false;
        }
        if ("all_of".equals(type)) {
            JsonVal nested = obj.get("effects");
            if (!(nested instanceof JsonArr)) {
                return false;
            }
            JsonArr arr = (JsonArr) nested;
            for (int i = 0; i < arr.items.size(); i++) {
                if (!isValidEnchantmentEntityEffect(arr.items.get(i), mcVersion, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        return isValidEnchantmentEntityEffectBody(type, obj, mcVersion, depth);
    }

    private static boolean isValidEnchantmentLocationEffect(JsonVal val, int mcVersion, int depth) {
        if (!(val instanceof JsonObj) || depth > MAX_REGISTRY_JSON_DEPTH) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        String type = vanillaRegistryPath(obj.getString("type"));
        if (type == null) {
            return false;
        }
        if ("all_of".equals(type)) {
            JsonVal nested = obj.get("effects");
            if (!(nested instanceof JsonArr)) {
                return false;
            }
            JsonArr arr = (JsonArr) nested;
            for (int i = 0; i < arr.items.size(); i++) {
                if (!isValidEnchantmentLocationEffect(arr.items.get(i), mcVersion, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        if ("attribute".equals(type)) {
            return isValidEnchantmentAttributeEffect(obj, mcVersion, depth + 1);
        }
        return isValidEnchantmentEntityEffectBody(type, obj, mcVersion, depth);
    }

    private static boolean isValidEnchantmentEntityEffectBody(String type, JsonObj obj, int mcVersion, int depth) {
        switch (type) {
            case "apply_mob_effect":
                return isValidHolderSet(obj.get("to_apply"))
                    && isValidLevelBasedValue(obj.get("min_duration"), mcVersion, depth + 1)
                    && isValidLevelBasedValue(obj.get("max_duration"), mcVersion, depth + 1)
                    && isValidLevelBasedValue(obj.get("min_amplifier"), mcVersion, depth + 1)
                    && isValidLevelBasedValue(obj.get("max_amplifier"), mcVersion, depth + 1);
            case "damage_item":
                return allowsMc21EnchantmentCodec(mcVersion)
                    && isValidLevelBasedValue(obj.get("amount"), mcVersion, depth + 1);
            case "change_item_damage":
                return allowsMc26EnchantmentCodec(mcVersion)
                    && isValidLevelBasedValue(obj.get("amount"), mcVersion, depth + 1);
            case "damage_entity":
                return isValidLevelBasedValue(obj.get("min_damage"), mcVersion, depth + 1)
                    && isValidLevelBasedValue(obj.get("max_damage"), mcVersion, depth + 1)
                    && isValidMcResourceLocation(obj.getString("damage_type"));
            case "explode":
                return isValidExplodeEffect(obj, mcVersion, depth);
            case "ignite":
                return isValidLevelBasedValue(obj.get("duration"), mcVersion, depth + 1);
            case "apply_impulse":
                return allowsMc26EnchantmentCodec(mcVersion)
                    && isValidVec3(obj.get("direction"))
                    && isValidVec3(obj.get("coordinate_scale"))
                    && isValidLevelBasedValue(obj.get("magnitude"), mcVersion, depth + 1);
            case "apply_exhaustion":
                return allowsMc26EnchantmentCodec(mcVersion)
                    && isValidLevelBasedValue(obj.get("amount"), mcVersion, depth + 1);
            case "play_sound":
                JsonVal sound = obj.get("sound");
                if (allowsMc26EnchantmentCodec(mcVersion) && sound instanceof JsonArr) {
                    JsonArr arr = (JsonArr) sound;
                    if (arr.items.size() > PLAY_SOUND_MAX_LIST) {
                        return false;
                    }
                    for (int i = 0; i < arr.items.size(); i++) {
                        if (!isValidSoundEventRef(arr.items.get(i))) {
                            return false;
                        }
                    }
                } else if (!isValidSoundEventRef(sound)) {
                    return false;
                }
                return isValidFloatProvider(obj.get("volume"), PLAY_SOUND_MIN, PLAY_SOUND_MAX_VOLUME, true)
                    && isValidFloatProvider(obj.get("pitch"), PLAY_SOUND_MIN, PLAY_SOUND_MAX_PITCH, true);
            case "replace_block":
                JsonVal rbPred = obj.get("predicate");
                return isOptionalVec3i(obj, "offset")
                    && (rbPred == null || isValidBlockPredicate(rbPred, depth + 1))
                    && isValidBlockStateProvider(obj.get("block_state"), mcVersion, null, depth + 1)
                    && isOptionalResourceLocation(obj, "trigger_game_event");
            case "replace_disk":
                JsonVal rdPred = obj.get("predicate");
                return isValidLevelBasedValue(obj.get("radius"), mcVersion, depth + 1)
                    && isValidLevelBasedValue(obj.get("height"), mcVersion, depth + 1)
                    && isOptionalVec3i(obj, "offset")
                    && (rdPred == null || isValidBlockPredicate(rdPred, depth + 1))
                    && isValidBlockStateProvider(obj.get("block_state"), mcVersion, null, depth + 1)
                    && isOptionalResourceLocation(obj, "trigger_game_event");
            case "run_function":
                return isValidMcResourceLocation(obj.getString("function"));
            case "set_block_properties":
                return isValidBlockStatePropertiesMap(obj.get("properties"))
                    && isOptionalVec3i(obj, "offset")
                    && isOptionalResourceLocation(obj, "trigger_game_event");
            case "spawn_particles":
                JsonVal speed = obj.get("speed");
                return isValidParticleOptions(obj.get("particle"))
                    && isValidPositionSource(obj.get("horizontal_position"))
                    && isValidPositionSource(obj.get("vertical_position"))
                    && isValidVelocitySource(obj.get("horizontal_velocity"))
                    && isValidVelocitySource(obj.get("vertical_velocity"))
                    && (speed == null || isValidFloatProvider(speed, 0.0f, 0.0f, false));
            case "summon_entity":
                return isValidHolderSet(obj.get("entity"))
                    && isOptionalBool(obj, "join_team");
            default:
                return false;
        }
    }

    private static boolean isValidExplodeEffect(JsonObj obj, int mcVersion, int depth) {
        if (!isOptionalBool(obj, "attribute_to_user")
            || !isOptionalResourceLocation(obj, "damage_type")
            || !isOptionalVec3(obj, "offset")
            || !isOptionalBool(obj, "create_fire")) {
            return false;
        }
        JsonVal kb = obj.get("knockback_multiplier");
        if (kb != null && !isValidLevelBasedValue(kb, mcVersion, depth + 1)) {
            return false;
        }
        JsonVal immune = obj.get("immune_blocks");
        if (immune != null && !isValidHolderSet(immune)) {
            return false;
        }
        if (!isValidLevelBasedValue(obj.get("radius"), mcVersion, depth + 1)) {
            return false;
        }
        String interaction = obj.getString("block_interaction");
        if (!"none".equals(interaction)
            && !"block".equals(interaction)
            && !"mob".equals(interaction)
            && !"tnt".equals(interaction)
            && !"trigger".equals(interaction)) {
            return false;
        }
        if (!isValidParticleOptions(obj.get("small_particle"))
            || !isValidParticleOptions(obj.get("large_particle"))
            || !isValidSoundEventRef(obj.get("sound"))) {
            return false;
        }
        if (allowsMc26EnchantmentCodec(mcVersion)) {
            JsonVal blockParticles = obj.get("block_particles");
            if (blockParticles != null) {
                if (!(blockParticles instanceof JsonArr)) {
                    return false;
                }
                JsonArr arr = (JsonArr) blockParticles;
                for (int i = 0; i < arr.items.size(); i++) {
                    JsonVal item = arr.items.get(i);
                    if (!(item instanceof JsonObj)) {
                        return false;
                    }
                    JsonObj entry = (JsonObj) item;
                    JsonVal scaling = entry.get("scaling");
                    JsonVal speed = entry.get("speed");
                    if (!isJsonIntInRange(entry.get("weight"), 0, Integer.MAX_VALUE)
                        || !isValidParticleOptions(entry.get("particle"))
                        || (scaling != null && !isJsonFloat(scaling))
                        || (speed != null && !isJsonFloat(speed))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean isValidEnchantmentAttributeEffect(JsonVal val, int mcVersion, int depth) {
        if (!(val instanceof JsonObj) || depth > MAX_REGISTRY_JSON_DEPTH) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        if (!isValidMcResourceLocation(obj.getString("id"))
            || !isValidMcResourceLocation(obj.getString("attribute"))
            || !isValidLevelBasedValue(obj.get("amount"), mcVersion, depth + 1)) {
            return false;
        }
        String op = obj.getString("operation");
        return "add_value".equals(op)
            || "add_multiplied_base".equals(op)
            || "add_multiplied_total".equals(op);
    }

    private static boolean isValidLevelBasedValue(JsonVal val, int mcVersion, int depth) {
        if (val == null || depth > MAX_REGISTRY_JSON_DEPTH) {
            return false;
        }
        if (val instanceof JsonNum) {
            return isJsonFloat(val);
        }
        if (!(val instanceof JsonObj)) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        String type = vanillaRegistryPath(obj.getString("type"));
        if (type == null) {
            return false;
        }
        switch (type) {
            case "linear":
                return isJsonFloat(obj.get("base")) && isJsonFloat(obj.get("per_level_above_first"));
            case "levels_squared":
                return isJsonFloat(obj.get("added"));
            case "clamped":
                float[] bounds = new float[2];
                return isValidLevelBasedValue(obj.get("value"), mcVersion, depth + 1)
                    && parseJsonFloat(obj.get("min"), bounds, 0)
                    && parseJsonFloat(obj.get("max"), bounds, 1)
                    && bounds[1] > bounds[0];
            case "fraction":
                return isValidLevelBasedValue(obj.get("numerator"), mcVersion, depth + 1)
                    && isValidLevelBasedValue(obj.get("denominator"), mcVersion, depth + 1);
            case "lookup":
                JsonVal values = obj.get("values");
                if (!(values instanceof JsonArr) || !isValidLevelBasedValue(obj.get("fallback"), mcVersion, depth + 1)) {
                    return false;
                }
                JsonArr arr = (JsonArr) values;
                for (int i = 0; i < arr.items.size(); i++) {
                    if (!isJsonFloat(arr.items.get(i))) {
                        return false;
                    }
                }
                return true;
            case "exponent":
                return allowsMc26EnchantmentCodec(mcVersion)
                    && isValidLevelBasedValue(obj.get("base"), mcVersion, depth + 1)
                    && isValidLevelBasedValue(obj.get("power"), mcVersion, depth + 1);
            default:
                return false;
        }
    }

    private static boolean isValidChargingSounds(JsonVal val) {
        if (!(val instanceof JsonObj)) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        JsonVal start = obj.get("start");
        JsonVal mid = obj.get("mid");
        JsonVal end = obj.get("end");
        return (start == null || isValidSoundEventRef(start))
            && (mid == null || isValidSoundEventRef(mid))
            && (end == null || isValidSoundEventRef(end));
    }

    private static boolean isValidSoundEventRef(JsonVal val) {
        if (val instanceof JsonStr) {
            return isValidMcResourceLocation(((JsonStr) val).value);
        }
        if (!(val instanceof JsonObj)) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        if (!isValidMcResourceLocation(obj.getString("sound_id"))) {
            return false;
        }
        JsonVal range = obj.get("range");
        return range == null || isJsonFloat(range);
    }

    private static boolean isValidFloatProvider(JsonVal val, float minBound, float maxBound, boolean bounded) {
        float[] tmp = new float[4];
        float pMin;
        float pMax;
        if (val instanceof JsonNum) {
            if (!parseJsonFloat(val, tmp, 0)) {
                return false;
            }
            pMin = tmp[0];
            pMax = tmp[0];
        } else if (val instanceof JsonObj) {
            JsonObj obj = (JsonObj) val;
            String type = vanillaRegistryPath(obj.getString("type"));
            if (type == null) {
                return false;
            }
            switch (type) {
                case "constant":
                    if (!parseJsonFloat(obj.get("value"), tmp, 0)) {
                        return false;
                    }
                    pMin = tmp[0];
                    pMax = tmp[0];
                    break;
                case "uniform":
                    if (!parseJsonFloat(obj.get("min_inclusive"), tmp, 0)
                        || !parseJsonFloat(obj.get("max_exclusive"), tmp, 1)
                        || !(tmp[1] > tmp[0])) {
                        return false;
                    }
                    pMin = tmp[0];
                    pMax = tmp[1];
                    break;
                case "clamped_normal":
                    if (!isJsonFloat(obj.get("mean"))
                        || !isJsonFloat(obj.get("deviation"))
                        || !parseJsonFloat(obj.get("min"), tmp, 0)
                        || !parseJsonFloat(obj.get("max"), tmp, 1)
                        || tmp[1] < tmp[0]) {
                        return false;
                    }
                    pMin = tmp[0];
                    pMax = tmp[1];
                    break;
                case "trapezoid":
                    if (!parseJsonFloat(obj.get("min"), tmp, 0)
                        || !parseJsonFloat(obj.get("max"), tmp, 1)
                        || !parseJsonFloat(obj.get("plateau"), tmp, 2)
                        || tmp[1] < tmp[0]
                        || tmp[2] > tmp[1] - tmp[0]) {
                        return false;
                    }
                    pMin = tmp[0];
                    pMax = tmp[1];
                    break;
                default:
                    return false;
            }
        } else {
            return false;
        }
        return !bounded || (pMin >= minBound && pMax <= maxBound);
    }

    private static boolean isValidPositionSource(JsonVal val) {
        if (!(val instanceof JsonObj)) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        String type = obj.getString("type");
        if (!"entity_position".equals(type) && !"in_bounding_box".equals(type)) {
            return false;
        }
        JsonVal offset = obj.get("offset");
        if (offset != null && !isJsonFloat(offset)) {
            return false;
        }
        JsonVal scale = obj.get("scale");
        if (scale != null) {
            float[] out = new float[1];
            if (!parseJsonFloat(scale, out, 0) || !(out[0] > 0.0f)) {
                return false;
            }
            if ("entity_position".equals(type) && out[0] != 1.0f) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidVelocitySource(JsonVal val) {
        if (!(val instanceof JsonObj)) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        JsonVal moveScale = obj.get("movement_scale");
        if (moveScale != null && !isJsonFloat(moveScale)) {
            return false;
        }
        JsonVal base = obj.get("base");
        return base == null || isValidFloatProvider(base, 0.0f, 0.0f, false);
    }

    private static boolean isValidParticleOptions(JsonVal val) {
        if (!(val instanceof JsonObj)) {
            return false;
        }
        return vanillaRegistryPath(((JsonObj) val).getString("type")) != null;
    }

    private static boolean isValidBlockStatePropertiesMap(JsonVal val) {
        if (!(val instanceof JsonObj)) {
            return false;
        }
        for (JsonVal entry : ((JsonObj) val).fields.values()) {
            if (!(entry instanceof JsonStr)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidBlockStateProvider(
        JsonVal val,
        int mcVersion,
        Set<String> knownBlockIds,
        int depth
    ) {
        if (!(val instanceof JsonObj) || depth > MAX_REGISTRY_JSON_DEPTH) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        String type = vanillaRegistryPath(obj.getString("type"));
        if (type == null) {
            return false;
        }
        switch (type) {
            case "simple_state_provider":
            case "rotated_block_provider":
                return isValidWorldgenBlockState(obj.get("state"), knownBlockIds);
            case "weighted_state_provider":
                JsonVal entriesVal = obj.get("entries");
                if (!(entriesVal instanceof JsonArr)) {
                    return false;
                }
                JsonArr entries = (JsonArr) entriesVal;
                if (entries.items.isEmpty()) {
                    return false;
                }
                long totalWeight = 0L;
                int[] w = new int[1];
                for (int i = 0; i < entries.items.size(); i++) {
                    JsonVal item = entries.items.get(i);
                    if (!(item instanceof JsonObj)) {
                        return false;
                    }
                    JsonObj entry = (JsonObj) item;
                    if (!isValidWorldgenBlockState(entry.get("data"), knownBlockIds)
                        || !parseJsonInt(entry.get("weight"), w, 0)
                        || w[0] < 0) {
                        return false;
                    }
                    totalWeight += w[0];
                    if (totalWeight > Integer.MAX_VALUE) {
                        return false;
                    }
                }
                return totalWeight > 0L;
            case "randomized_int_state_provider":
                String prop = obj.getString("property");
                return prop != null && !prop.isEmpty()
                    && isValidBlockStateProvider(obj.get("source"), mcVersion, knownBlockIds, depth + 1)
                    && isValidIntProvider(obj.get("values"), 0, 0, false, mcVersion, depth + 1, null);
            case "noise_provider":
                return isValidNoiseProviderBase(obj)
                    && isValidNonEmptyBlockStateList(obj.get("states"), knownBlockIds);
            case "dual_noise_provider":
                return isValidNoiseProviderBase(obj)
                    && isValidNonEmptyBlockStateList(obj.get("states"), knownBlockIds)
                    && isValidInclusiveIntRange(obj.get("variety"), 1, 64)
                    && isValidNoiseParameters(obj.get("slow_noise"))
                    && isPositiveJsonFloat(obj.get("slow_scale"));
            case "noise_threshold_provider":
                return isValidNoiseProviderBase(obj)
                    && isJsonFloatInRange(obj.get("threshold"), -1.0f, 1.0f)
                    && isJsonFloatInRange(obj.get("high_chance"), 0.0f, 1.0f)
                    && isValidWorldgenBlockState(obj.get("default_state"), knownBlockIds)
                    && isValidNonEmptyBlockStateList(obj.get("low_states"), knownBlockIds)
                    && isValidNonEmptyBlockStateList(obj.get("high_states"), knownBlockIds);
            case "rule_based_state_provider":
                return allowsMc26EnchantmentCodec(mcVersion)
                    && isValidRuleBasedBlockStateProvider(obj, mcVersion, knownBlockIds, depth + 1);
            default:
                return false;
        }
    }

    private static boolean isValidNoiseProviderBase(JsonObj obj) {
        return isJsonLong(obj.get("seed"))
            && isValidNoiseParameters(obj.get("noise"))
            && isPositiveJsonFloat(obj.get("scale"));
    }

    private static boolean isValidNoiseParameters(JsonVal val) {
        if (!(val instanceof JsonObj)) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        if (!isJsonIntInRange(obj.get("firstOctave"), Integer.MIN_VALUE, Integer.MAX_VALUE)) {
            return false;
        }
        JsonVal ampsVal = obj.get("amplitudes");
        if (!(ampsVal instanceof JsonArr)) {
            return false;
        }
        JsonArr amps = (JsonArr) ampsVal;
        for (int i = 0; i < amps.items.size(); i++) {
            if (!isJsonDouble(amps.items.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidNonEmptyBlockStateList(JsonVal val, Set<String> knownBlockIds) {
        if (!(val instanceof JsonArr)) {
            return false;
        }
        JsonArr arr = (JsonArr) val;
        if (arr.items.isEmpty()) {
            return false;
        }
        for (int i = 0; i < arr.items.size(); i++) {
            if (!isValidWorldgenBlockState(arr.items.get(i), knownBlockIds)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidInclusiveIntRange(JsonVal val, int minBound, int maxBound) {
        int[] bounds = new int[2];
        if (val instanceof JsonArr) {
            JsonArr arr = (JsonArr) val;
            if (arr.items.size() != 2
                || !parseJsonInt(arr.items.get(0), bounds, 0)
                || !parseJsonInt(arr.items.get(1), bounds, 1)) {
                return false;
            }
        } else if (val instanceof JsonObj) {
            JsonObj obj = (JsonObj) val;
            if (!parseJsonInt(obj.get("min_inclusive"), bounds, 0)
                || !parseJsonInt(obj.get("max_inclusive"), bounds, 1)) {
                return false;
            }
        } else {
            return false;
        }
        return bounds[0] >= minBound && bounds[1] <= maxBound && bounds[1] >= bounds[0];
    }

    private static boolean isValidBlockPredicate(JsonVal val, int depth) {
        if (!(val instanceof JsonObj) || depth > MAX_REGISTRY_JSON_DEPTH) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        String type = vanillaRegistryPath(obj.getString("type"));
        if (type == null) {
            return false;
        }
        switch (type) {
            case "matching_blocks":
            case "matching_block_tag":
            case "matching_fluids":
            case "has_sturdy_face":
            case "solid":
            case "replaceable":
            case "would_survive":
            case "inside_world_bounds":
            case "unobstructed":
                return isOptionalVec3i(obj, "offset");
            case "not":
                return isValidBlockPredicate(obj.get("predicate"), depth + 1);
            case "any_of":
            case "all_of":
                JsonVal preds = obj.get("predicates");
                if (!(preds instanceof JsonArr)) {
                    return false;
                }
                JsonArr arr = (JsonArr) preds;
                for (int i = 0; i < arr.items.size(); i++) {
                    if (!isValidBlockPredicate(arr.items.get(i), depth + 1)) {
                        return false;
                    }
                }
                return true;
            case "true":
                return true;
            default:
                return false;
        }
    }

    private static boolean isValidLootCondition(JsonVal val, int mcVersion, int depth) {
        if (val == null || depth > MAX_REGISTRY_JSON_DEPTH) {
            return false;
        }
        if (val instanceof JsonArr) {
            JsonArr arr = (JsonArr) val;
            for (int i = 0; i < arr.items.size(); i++) {
                if (!isValidLootCondition(arr.items.get(i), mcVersion, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        if (!(val instanceof JsonObj)) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        String cond = vanillaRegistryPath(obj.getString("condition"));
        if (cond == null) {
            return false;
        }
        switch (cond) {
            case "inverted":
                return isValidLootCondition(obj.get("term"), mcVersion, depth + 1);
            case "any_of":
            case "all_of":
                JsonVal terms = obj.get("terms");
                if (!(terms instanceof JsonArr)) {
                    return false;
                }
                JsonArr arr = (JsonArr) terms;
                for (int i = 0; i < arr.items.size(); i++) {
                    if (!isValidLootCondition(arr.items.get(i), mcVersion, depth + 1)) {
                        return false;
                    }
                }
                return true;
            case "enchantment_active_check":
                return obj.get("active") instanceof JsonBool;
            case "reference":
                return isValidMcResourceLocation(obj.getString("name"));
            case "environment_attribute_check":
                return allowsMc26EnchantmentCodec(mcVersion);
            case "random_chance":
                return isValidNumberProvider(obj.get("chance"), mcVersion, depth + 1);
            case "random_chance_with_enchanted_bonus":
            case "entity_properties":
            case "killed_by_player":
            case "entity_scores":
            case "block_state_property":
            case "match_tool":
            case "table_bonus":
            case "survives_explosion":
            case "damage_source_properties":
            case "location_check":
            case "weather_check":
            case "time_check":
            case "value_check":
                return true;
            default:
                return false;
        }
    }

    private static boolean isValidLootEntityTarget(String target, int mcVersion) {
        if ("this".equals(target) || "attacker".equals(target)
            || "direct_attacker".equals(target) || "attacking_player".equals(target)) {
            return true;
        }
        return allowsMc26EnchantmentCodec(mcVersion)
            && ("target_entity".equals(target) || "interacting_entity".equals(target));
    }

    private static boolean isValidScoreboardNameProvider(JsonVal val, int mcVersion) {
        if (val instanceof JsonStr) {
            return isValidLootEntityTarget(((JsonStr) val).value, mcVersion);
        }
        if (!(val instanceof JsonObj)) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        String type = vanillaRegistryPath(obj.getString("type"));
        if ("fixed".equals(type)) {
            return obj.get("name") instanceof JsonStr;
        }
        if ("context".equals(type)) {
            return isValidLootEntityTarget(obj.getString("target"), mcVersion);
        }
        return false;
    }

    private static boolean isValidNumberProvider(JsonVal val, int mcVersion, int depth) {
        if (val == null || depth > MAX_REGISTRY_JSON_DEPTH) {
            return false;
        }
        if (val instanceof JsonNum) {
            return isJsonFloat(val);
        }
        if (!(val instanceof JsonObj)) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        if (obj.get("type") == null) {
            return isValidNumberProvider(obj.get("min"), mcVersion, depth + 1)
                && isValidNumberProvider(obj.get("max"), mcVersion, depth + 1);
        }
        String type = vanillaRegistryPath(obj.getString("type"));
        if (type == null) {
            return false;
        }
        switch (type) {
            case "constant":
                return isJsonFloat(obj.get("value"));
            case "uniform":
                return isValidNumberProvider(obj.get("min"), mcVersion, depth + 1)
                    && isValidNumberProvider(obj.get("max"), mcVersion, depth + 1);
            case "binomial":
                return isValidNumberProvider(obj.get("n"), mcVersion, depth + 1)
                    && isValidNumberProvider(obj.get("p"), mcVersion, depth + 1);
            case "score":
                JsonVal scale = obj.get("scale");
                return isValidScoreboardNameProvider(obj.get("target"), mcVersion)
                    && obj.get("score") instanceof JsonStr
                    && (scale == null || isJsonFloat(scale));
            case "storage":
                String path = obj.getString("path");
                return isValidMcResourceLocation(obj.getString("storage"))
                    && path != null && !path.isEmpty();
            case "sum":
                if (!allowsMc26EnchantmentCodec(mcVersion)) {
                    return false;
                }
                JsonVal summandsVal = obj.get("summands");
                if (!(summandsVal instanceof JsonArr)) {
                    return false;
                }
                JsonArr summands = (JsonArr) summandsVal;
                for (int i = 0; i < summands.items.size(); i++) {
                    if (!isValidNumberProvider(summands.items.get(i), mcVersion, depth + 1)) {
                        return false;
                    }
                }
                return true;
            case "enchantment_level":
                return isValidLevelBasedValue(obj.get("amount"), mcVersion, depth + 1);
            case "environment_attribute":
                return allowsMc26EnchantmentCodec(mcVersion)
                    && isValidMcResourceLocation(obj.getString("attribute"));
            default:
                return false;
        }
    }

    private static boolean isValidVec3(JsonVal val) {
        if (!(val instanceof JsonArr)) {
            return false;
        }
        JsonArr arr = (JsonArr) val;
        if (arr.items.size() != 3) {
            return false;
        }
        double[] out = new double[3];
        for (int i = 0; i < 3; i++) {
            if (!parseJsonDouble(arr.items.get(i), out, i) || !Double.isFinite(out[i])) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidVec3i(JsonVal val) {
        if (!(val instanceof JsonArr)) {
            return false;
        }
        JsonArr arr = (JsonArr) val;
        if (arr.items.size() != 3) {
            return false;
        }
        for (int i = 0; i < 3; i++) {
            if (!isJsonIntInRange(arr.items.get(i), Integer.MIN_VALUE, Integer.MAX_VALUE)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isOptionalBool(JsonObj obj, String key) {
        JsonVal val = obj.get(key);
        return val == null || val instanceof JsonBool;
    }

    private static boolean isOptionalResourceLocation(JsonObj obj, String key) {
        JsonVal val = obj.get(key);
        return val == null || (val instanceof JsonStr && isValidMcResourceLocation(((JsonStr) val).value));
    }

    private static boolean isOptionalVec3(JsonObj obj, String key) {
        JsonVal val = obj.get(key);
        return val == null || isValidVec3(val);
    }

    private static boolean isOptionalVec3i(JsonObj obj, String key) {
        JsonVal val = obj.get(key);
        return val == null || isValidVec3i(val);
    }

    private static boolean isJsonFloat(JsonVal val) {
        return parseJsonFloat(val, new float[1], 0);
    }

    private static boolean parseJsonFloat(JsonVal val, float[] out, int idx) {
        if (!(val instanceof JsonNum)) {
            return false;
        }
        try {
            float parsed = Float.parseFloat(((JsonNum) val).raw);
            if (!Float.isFinite(parsed)) {
                return false;
            }
            out[idx] = parsed;
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean isValidTextComponent(JsonVal val, int depth) {
        if (val == null || depth > MAX_REGISTRY_JSON_DEPTH) {
            return false;
        }
        if (val instanceof JsonStr) {
            return true;
        }
        if (val instanceof JsonArr) {
            JsonArr arr = (JsonArr) val;
            if (arr.items.isEmpty()) {
                return false;
            }
            for (int i = 0; i < arr.items.size(); i++) {
                if (!isValidTextComponent(arr.items.get(i), depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        if (!(val instanceof JsonObj)) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        if (obj.fields.isEmpty()) {
            return false;
        }
        boolean hasContent = false;
        for (Map.Entry<String, JsonVal> entry : obj.fields.entrySet()) {
            String key = entry.getKey();
            JsonVal child = entry.getValue();
            if ("text".equals(key) || "translate".equals(key) || "keybind".equals(key)
                || "selector".equals(key) || "nbt".equals(key) || "sprite".equals(key)) {
                if (!(child instanceof JsonStr)) {
                    return false;
                }
                hasContent = true;
            } else if ("score".equals(key) || "player".equals(key)) {
                if (!(child instanceof JsonObj)) {
                    return false;
                }
                hasContent = true;
            } else if ("extra".equals(key)) {
                if (!(child instanceof JsonArr) || !isValidTextComponent(child, depth + 1)) {
                    return false;
                }
            }
        }
        return hasContent;
    }

    private static boolean isValidHolderSet(JsonVal val) {
        if (val instanceof JsonStr) {
            String raw = ((JsonStr) val).value;
            if (raw.isEmpty()) {
                return false;
            }
            if (raw.charAt(0) == '#') {
                return raw.length() > 1 && isValidMcResourceLocation(raw.substring(1));
            }
            return isValidMcResourceLocation(raw);
        }
        if (val instanceof JsonArr) {
            JsonArr arr = (JsonArr) val;
            for (int i = 0; i < arr.items.size(); i++) {
                JsonVal item = arr.items.get(i);
                if (!(item instanceof JsonStr)) {
                    return false;
                }
                String raw = ((JsonStr) item).value;
                if (raw.isEmpty() || raw.charAt(0) == '#' || !isValidMcResourceLocation(raw)) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static boolean parseJsonInt(JsonVal val, int[] out, int idx) {
        if (!(val instanceof JsonNum)) {
            return false;
        }
        String raw = ((JsonNum) val).raw;
        int len = raw.length();
        if (len == 0) {
            return false;
        }
        int start = raw.charAt(0) == '-' ? 1 : 0;
        if (start == len) {
            return false;
        }
        for (int i = start; i < len; i++) {
            char c = raw.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        try {
            out[idx] = Integer.parseInt(raw);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean isJsonIntInRange(JsonVal val, int min, int max) {
        int[] parsed = new int[1];
        return parseJsonInt(val, parsed, 0) && parsed[0] >= min && parsed[0] <= max;
    }

    private static boolean isOptionalJsonInt(JsonObj obj, String key) {
        JsonVal val = obj.get(key);
        return val == null || isJsonIntInRange(val, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    private static boolean isJsonLong(JsonVal val) {
        if (!(val instanceof JsonNum)) {
            return false;
        }
        String raw = ((JsonNum) val).raw;
        int len = raw.length();
        if (len == 0) {
            return false;
        }
        int start = raw.charAt(0) == '-' ? 1 : 0;
        if (start == len) {
            return false;
        }
        for (int i = start; i < len; i++) {
            char c = raw.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        try {
            Long.parseLong(raw);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean isPositiveJsonFloat(JsonVal val) {
        float[] out = new float[1];
        return parseJsonFloat(val, out, 0) && out[0] > 0.0f;
    }

    private static boolean isJsonFloatInRange(JsonVal val, float min, float max) {
        float[] out = new float[1];
        return parseJsonFloat(val, out, 0) && out[0] >= min && out[0] <= max;
    }

    private static boolean isJsonDouble(JsonVal val) {
        if (!(val instanceof JsonNum)) {
            return false;
        }
        try {
            return Double.isFinite(Double.parseDouble(((JsonNum) val).raw));
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean isValidNonLoaderResourceLocation(String raw) {
        if (!isValidMcResourceLocation(raw)) {
            return false;
        }
        int colon = raw.indexOf(':');
        return colon < 0 || !isExcludedServerNamespace(raw.substring(0, colon));
    }

    private static boolean isAllowedWorldgenBlockId(String raw, Set<String> knownBlockIds) {
        if (!isValidMcResourceLocation(raw)) {
            return false;
        }
        int colon = raw.indexOf(':');
        if (colon < 0) {
            return true;
        }
        String ns = raw.substring(0, colon);
        if (NS_MINECRAFT.equals(ns)) {
            return true;
        }
        if (isExcludedServerNamespace(ns)) {
            return false;
        }
        return knownBlockIds == null || knownBlockIds.contains(raw);
    }

    private static boolean isValidWorldgenBlockState(JsonVal val, Set<String> knownBlockIds) {
        if (!(val instanceof JsonObj)) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        if (!isAllowedWorldgenBlockId(obj.getString("Name"), knownBlockIds)) {
            return false;
        }
        JsonVal props = obj.get("Properties");
        return props == null || isValidBlockStatePropertiesMap(props);
    }

    private static boolean isValidWorldgenBlockHolderSet(JsonVal val, Set<String> knownBlockIds) {
        if (val instanceof JsonStr) {
            String raw = ((JsonStr) val).value;
            if (raw.isEmpty()) {
                return false;
            }
            if (raw.charAt(0) == '#') {
                return raw.length() > 1 && isValidNonLoaderResourceLocation(raw.substring(1));
            }
            return isAllowedWorldgenBlockId(raw, knownBlockIds);
        }
        if (val instanceof JsonArr) {
            JsonArr arr = (JsonArr) val;
            for (int i = 0; i < arr.items.size(); i++) {
                JsonVal item = arr.items.get(i);
                if (!(item instanceof JsonStr)) {
                    return false;
                }
                String raw = ((JsonStr) item).value;
                if (raw.isEmpty() || raw.charAt(0) == '#' || !isAllowedWorldgenBlockId(raw, knownBlockIds)) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static boolean isValidWorldgenFluidHolderSet(JsonVal val) {
        if (val instanceof JsonStr) {
            String raw = ((JsonStr) val).value;
            if (raw.isEmpty()) {
                return false;
            }
            if (raw.charAt(0) == '#') {
                return raw.length() > 1 && isValidNonLoaderResourceLocation(raw.substring(1));
            }
            return vanillaRegistryPath(raw) != null;
        }
        if (val instanceof JsonArr) {
            JsonArr arr = (JsonArr) val;
            for (int i = 0; i < arr.items.size(); i++) {
                JsonVal item = arr.items.get(i);
                if (!(item instanceof JsonStr) || vanillaRegistryPath(((JsonStr) item).value) == null) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static boolean isOptionalOffsetVec3i(JsonObj obj, String key, int maxAbs) {
        JsonVal val = obj.get(key);
        if (val == null) {
            return true;
        }
        if (!(val instanceof JsonArr)) {
            return false;
        }
        JsonArr arr = (JsonArr) val;
        if (arr.items.size() != 3) {
            return false;
        }
        for (int i = 0; i < 3; i++) {
            if (!isJsonIntInRange(arr.items.get(i), -maxAbs, maxAbs)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidDirection(String dir) {
        return "down".equals(dir) || "up".equals(dir)
            || "north".equals(dir) || "south".equals(dir)
            || "west".equals(dir) || "east".equals(dir);
    }

    private static boolean isValidHeightmapType(String hm) {
        return "WORLD_SURFACE_WG".equals(hm) || "WORLD_SURFACE".equals(hm)
            || "OCEAN_FLOOR_WG".equals(hm) || "OCEAN_FLOOR".equals(hm)
            || "MOTION_BLOCKING".equals(hm) || "MOTION_BLOCKING_NO_LEAVES".equals(hm);
    }

    private static boolean isValidRuleTest(JsonVal val, Set<String> knownBlockIds) {
        if (!(val instanceof JsonObj)) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        String type = vanillaRegistryPath(obj.getString("predicate_type"));
        if (type == null) {
            return false;
        }
        switch (type) {
            case "always_true":
                return true;
            case "block_match":
                return isAllowedWorldgenBlockId(obj.getString("block"), knownBlockIds);
            case "blockstate_match":
                return isValidWorldgenBlockState(obj.get("block_state"), knownBlockIds);
            case "tag_match":
                return isValidNonLoaderResourceLocation(obj.getString("tag"));
            case "random_block_match":
                return isAllowedWorldgenBlockId(obj.getString("block"), knownBlockIds)
                    && isJsonFloat(obj.get("probability"));
            case "random_blockstate_match":
                return isValidWorldgenBlockState(obj.get("block_state"), knownBlockIds)
                    && isJsonFloat(obj.get("probability"));
            default:
                return false;
        }
    }

    private static boolean isValidTargetBlockStateList(JsonVal val, Set<String> knownBlockIds) {
        if (!(val instanceof JsonArr)) {
            return false;
        }
        JsonArr arr = (JsonArr) val;
        for (int i = 0; i < arr.items.size(); i++) {
            JsonVal item = arr.items.get(i);
            if (!(item instanceof JsonObj)) {
                return false;
            }
            JsonObj entry = (JsonObj) item;
            if (!isValidRuleTest(entry.get("target"), knownBlockIds)
                || !isValidWorldgenBlockState(entry.get("state"), knownBlockIds)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidWorldgenBlockPredicate(JsonVal val, Set<String> knownBlockIds, int depth) {
        if (!(val instanceof JsonObj) || depth > MAX_REGISTRY_JSON_DEPTH) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        String type = vanillaRegistryPath(obj.getString("type"));
        if (type == null) {
            return false;
        }
        switch (type) {
            case "matching_blocks":
                return isOptionalOffsetVec3i(obj, "offset", 16)
                    && isValidWorldgenBlockHolderSet(obj.get("blocks"), knownBlockIds);
            case "matching_block_tag":
                return isOptionalOffsetVec3i(obj, "offset", 16)
                    && isValidNonLoaderResourceLocation(obj.getString("tag"));
            case "matching_fluids":
                return isOptionalOffsetVec3i(obj, "offset", 16)
                    && isValidWorldgenFluidHolderSet(obj.get("fluids"));
            case "has_sturdy_face":
                return isOptionalOffsetVec3i(obj, "offset", 16)
                    && isValidDirection(obj.getString("direction"));
            case "would_survive":
                return isOptionalOffsetVec3i(obj, "offset", 16)
                    && isValidWorldgenBlockState(obj.get("state"), knownBlockIds);
            case "solid":
            case "replaceable":
            case "inside_world_bounds":
            case "unobstructed":
                return isOptionalOffsetVec3i(obj, "offset", 16);
            case "not":
                return isValidWorldgenBlockPredicate(obj.get("predicate"), knownBlockIds, depth + 1);
            case "any_of":
            case "all_of":
                JsonVal preds = obj.get("predicates");
                if (!(preds instanceof JsonArr)) {
                    return false;
                }
                JsonArr arr = (JsonArr) preds;
                for (int i = 0; i < arr.items.size(); i++) {
                    if (!isValidWorldgenBlockPredicate(arr.items.get(i), knownBlockIds, depth + 1)) {
                        return false;
                    }
                }
                return true;
            case "true":
                return true;
            default:
                return false;
        }
    }

    private static boolean isValidRuleBasedBlockStateProvider(
        JsonObj obj,
        int mcVersion,
        Set<String> knownBlockIds,
        int depth
    ) {
        if (depth > MAX_REGISTRY_JSON_DEPTH
            || !isValidBlockStateProvider(obj.get("fallback"), mcVersion, knownBlockIds, depth + 1)) {
            return false;
        }
        JsonVal rulesVal = obj.get("rules");
        if (!(rulesVal instanceof JsonArr)) {
            return false;
        }
        JsonArr rules = (JsonArr) rulesVal;
        for (int i = 0; i < rules.items.size(); i++) {
            JsonVal item = rules.items.get(i);
            if (!(item instanceof JsonObj)) {
                return false;
            }
            JsonObj rule = (JsonObj) item;
            if (!isValidWorldgenBlockPredicate(rule.get("if_true"), knownBlockIds, depth + 1)
                || !isValidBlockStateProvider(rule.get("then"), mcVersion, knownBlockIds, depth + 1)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidIntProvider(
        JsonVal val,
        int minBound,
        int maxBound,
        boolean bounded,
        int mcVersion,
        int depth,
        int[] outRange
    ) {
        if (val == null || depth > MAX_REGISTRY_JSON_DEPTH) {
            return false;
        }
        int[] tmp = new int[3];
        int pMin;
        int pMax;
        if (val instanceof JsonNum) {
            if (!parseJsonInt(val, tmp, 0)) {
                return false;
            }
            pMin = tmp[0];
            pMax = tmp[0];
        } else if (val instanceof JsonObj) {
            JsonObj obj = (JsonObj) val;
            String type = vanillaRegistryPath(obj.getString("type"));
            if (type == null) {
                return false;
            }
            switch (type) {
                case "constant":
                    if (!parseJsonInt(obj.get("value"), tmp, 0)) {
                        return false;
                    }
                    pMin = tmp[0];
                    pMax = tmp[0];
                    break;
                case "uniform":
                case "biased_to_bottom":
                    if (!parseJsonInt(obj.get("min_inclusive"), tmp, 0)
                        || !parseJsonInt(obj.get("max_inclusive"), tmp, 1)
                        || tmp[1] < tmp[0]) {
                        return false;
                    }
                    pMin = tmp[0];
                    pMax = tmp[1];
                    break;
                case "clamped":
                    if (!parseJsonInt(obj.get("min_inclusive"), tmp, 0)
                        || !parseJsonInt(obj.get("max_inclusive"), tmp, 1)
                        || tmp[1] < tmp[0]
                        || !isValidIntProvider(obj.get("source"), 0, 0, false, mcVersion, depth + 1, null)) {
                        return false;
                    }
                    pMin = tmp[0];
                    pMax = tmp[1];
                    break;
                case "clamped_normal":
                    if (!isJsonFloat(obj.get("mean"))
                        || !isJsonFloat(obj.get("deviation"))
                        || !parseJsonInt(obj.get("min_inclusive"), tmp, 0)
                        || !parseJsonInt(obj.get("max_inclusive"), tmp, 1)
                        || tmp[1] < tmp[0]) {
                        return false;
                    }
                    pMin = tmp[0];
                    pMax = tmp[1];
                    break;
                case "weighted_list":
                    JsonVal distVal = obj.get("distribution");
                    if (!(distVal instanceof JsonArr)) {
                        return false;
                    }
                    JsonArr dist = (JsonArr) distVal;
                    if (dist.items.isEmpty()) {
                        return false;
                    }
                    int lo = Integer.MAX_VALUE;
                    int hi = Integer.MIN_VALUE;
                    long totalWeight = 0L;
                    int[] childRange = new int[2];
                    for (int i = 0; i < dist.items.size(); i++) {
                        JsonVal item = dist.items.get(i);
                        if (!(item instanceof JsonObj)) {
                            return false;
                        }
                        JsonObj entry = (JsonObj) item;
                        if (!parseJsonInt(entry.get("weight"), tmp, 0) || tmp[0] < 0
                            || !isValidIntProvider(entry.get("data"), 0, 0, false, mcVersion, depth + 1, childRange)) {
                            return false;
                        }
                        totalWeight += tmp[0];
                        if (totalWeight > Integer.MAX_VALUE) {
                            return false;
                        }
                        if (childRange[0] < lo) {
                            lo = childRange[0];
                        }
                        if (childRange[1] > hi) {
                            hi = childRange[1];
                        }
                    }
                    if (totalWeight <= 0L) {
                        return false;
                    }
                    pMin = lo;
                    pMax = hi;
                    break;
                case "trapezoid":
                    if (!allowsMc26EnchantmentCodec(mcVersion)
                        || !parseJsonInt(obj.get("min"), tmp, 0)
                        || !parseJsonInt(obj.get("max"), tmp, 1)
                        || !parseJsonInt(obj.get("plateau"), tmp, 2)
                        || tmp[1] < tmp[0]
                        || (long) tmp[2] > (long) tmp[1] - (long) tmp[0]) {
                        return false;
                    }
                    pMin = tmp[0];
                    pMax = tmp[1];
                    break;
                default:
                    return false;
            }
        } else {
            return false;
        }
        if (outRange != null) {
            outRange[0] = pMin;
            outRange[1] = pMax;
        }
        return !bounded || (pMin >= minBound && pMax <= maxBound);
    }

    private static boolean isValidVerticalAnchor(JsonVal val) {
        if (!(val instanceof JsonObj)) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        JsonVal abs = obj.get("absolute");
        JsonVal ab = obj.get("above_bottom");
        JsonVal bt = obj.get("below_top");
        int present = (abs != null ? 1 : 0) + (ab != null ? 1 : 0) + (bt != null ? 1 : 0);
        if (present != 1) {
            return false;
        }
        JsonVal chosen = abs != null ? abs : (ab != null ? ab : bt);
        return isJsonIntInRange(chosen, WORLDGEN_MIN_Y, WORLDGEN_MAX_Y);
    }

    private static boolean isValidHeightProvider(JsonVal val, int depth) {
        if (!(val instanceof JsonObj) || depth > MAX_REGISTRY_JSON_DEPTH) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        if (obj.get("type") == null) {
            return isValidVerticalAnchor(obj);
        }
        String type = vanillaRegistryPath(obj.getString("type"));
        if (type == null) {
            return false;
        }
        switch (type) {
            case "constant":
                return isValidVerticalAnchor(obj.get("value"));
            case "uniform":
                return isValidVerticalAnchor(obj.get("min_inclusive"))
                    && isValidVerticalAnchor(obj.get("max_inclusive"));
            case "biased_to_bottom":
            case "very_biased_to_bottom":
                JsonVal inner = obj.get("inner");
                return isValidVerticalAnchor(obj.get("min_inclusive"))
                    && isValidVerticalAnchor(obj.get("max_inclusive"))
                    && (inner == null || isJsonIntInRange(inner, 1, Integer.MAX_VALUE));
            case "trapezoid":
                return isValidVerticalAnchor(obj.get("min_inclusive"))
                    && isValidVerticalAnchor(obj.get("max_inclusive"))
                    && isOptionalJsonInt(obj, "plateau");
            case "weighted_list":
                JsonVal distVal = obj.get("distribution");
                if (!(distVal instanceof JsonArr)) {
                    return false;
                }
                JsonArr dist = (JsonArr) distVal;
                if (dist.items.isEmpty()) {
                    return false;
                }
                long totalWeight = 0L;
                int[] w = new int[1];
                for (int i = 0; i < dist.items.size(); i++) {
                    JsonVal item = dist.items.get(i);
                    if (!(item instanceof JsonObj)) {
                        return false;
                    }
                    JsonObj entry = (JsonObj) item;
                    if (!parseJsonInt(entry.get("weight"), w, 0) || w[0] < 0
                        || !isValidHeightProvider(entry.get("data"), depth + 1)) {
                        return false;
                    }
                    totalWeight += w[0];
                    if (totalWeight > Integer.MAX_VALUE) {
                        return false;
                    }
                }
                return totalWeight > 0L;
            default:
                return false;
        }
    }

    private static boolean isValidOreConfig(JsonObj config, Set<String> knownBlockIds) {
        float[] discard = new float[1];
        return isValidTargetBlockStateList(config.get("targets"), knownBlockIds)
            && isJsonIntInRange(config.get("size"), 0, 64)
            && parseJsonFloat(config.get("discard_chance_on_air_exposure"), discard, 0)
            && discard[0] >= 0.0f && discard[0] <= 1.0f;
    }

    private static boolean isValidDiskConfig(JsonObj config, int mcVersion, Set<String> knownBlockIds) {
        JsonObj sp = config.getObject("state_provider");
        if (sp == null) {
            return false;
        }
        boolean allowLegacyRule = allowsMc21EnchantmentCodec(mcVersion);
        boolean allowTyped = allowsMc26EnchantmentCodec(mcVersion);
        boolean spOk = (allowLegacyRule && sp.get("type") == null
                && isValidRuleBasedBlockStateProvider(sp, mcVersion, knownBlockIds, 0))
            || (allowTyped && isValidBlockStateProvider(sp, mcVersion, knownBlockIds, 0));
        return spOk
            && isValidWorldgenBlockPredicate(config.get("target"), knownBlockIds, 0)
            && isValidIntProvider(config.get("radius"), 0, 8, true, mcVersion, 0, null)
            && isJsonIntInRange(config.get("half_height"), 0, 4);
    }

    private static boolean isValidVanillaConfiguredFeature(
        JsonObj root,
        int mcVersion,
        Set<String> knownBlockIds,
        boolean strictAllowlist
    ) {
        String type = vanillaRegistryPath(root.getString("type"));
        JsonObj config = root.getObject("config");
        if (type == null || config == null) {
            return false;
        }
        switch (type) {
            case "ore":
            case "scattered_ore":
                return isValidOreConfig(config, knownBlockIds);
            case "replace_single_block":
                return isValidTargetBlockStateList(config.get("targets"), knownBlockIds);
            case "disk":
                return isValidDiskConfig(config, mcVersion, knownBlockIds);
            case "netherrack_replace_blobs":
                return isValidWorldgenBlockState(config.get("target"), knownBlockIds)
                    && isValidWorldgenBlockState(config.get("state"), knownBlockIds)
                    && isValidIntProvider(config.get("radius"), 0, 12, true, mcVersion, 0, null);
            case "simple_block":
                return isOptionalBool(config, "schedule_tick")
                    && isValidBlockStateProvider(config.get("to_place"), mcVersion, knownBlockIds, 0);
            default:
                return !strictAllowlist;
        }
    }

    private static boolean isValidPlacementModifier(JsonVal val, int mcVersion, Set<String> knownBlockIds) {
        if (!(val instanceof JsonObj)) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        String type = vanillaRegistryPath(obj.getString("type"));
        if (type == null) {
            return false;
        }
        switch (type) {
            case "biome":
            case "in_square":
                return true;
            case "count":
                int maxCount = allowsMc26EnchantmentCodec(mcVersion) ? 4096 : 256;
                return isValidIntProvider(obj.get("count"), 0, maxCount, true, mcVersion, 0, null);
            case "count_on_every_layer":
                return isValidIntProvider(obj.get("count"), 0, 256, true, mcVersion, 0, null);
            case "rarity_filter":
                return isJsonIntInRange(obj.get("chance"), 1, Integer.MAX_VALUE);
            case "height_range":
                return isValidHeightProvider(obj.get("height"), 0);
            case "heightmap":
                return isValidHeightmapType(obj.getString("heightmap"));
            case "block_predicate_filter":
                return isValidWorldgenBlockPredicate(obj.get("predicate"), knownBlockIds, 0);
            case "random_offset":
                return isValidIntProvider(obj.get("xz_spread"), -16, 16, true, mcVersion, 0, null)
                    && isValidIntProvider(obj.get("y_spread"), -16, 16, true, mcVersion, 0, null);
            case "surface_water_depth_filter":
                return isJsonIntInRange(obj.get("max_water_depth"), Integer.MIN_VALUE, Integer.MAX_VALUE);
            case "surface_relative_threshold_filter":
                return isValidHeightmapType(obj.getString("heightmap"))
                    && isOptionalJsonInt(obj, "min_inclusive")
                    && isOptionalJsonInt(obj, "max_inclusive");
            case "environment_scan":
                String dir = obj.getString("direction_of_search");
                JsonVal allowed = obj.get("allowed_search_condition");
                return ("up".equals(dir) || "down".equals(dir))
                    && isJsonIntInRange(obj.get("max_steps"), 1, 32)
                    && isValidWorldgenBlockPredicate(obj.get("target_condition"), knownBlockIds, 0)
                    && (allowed == null || isValidWorldgenBlockPredicate(allowed, knownBlockIds, 0));
            case "noise_based_count":
                JsonVal offset = obj.get("noise_offset");
                return isJsonIntInRange(obj.get("noise_to_count_ratio"), Integer.MIN_VALUE, Integer.MAX_VALUE)
                    && isJsonDouble(obj.get("noise_factor"))
                    && (offset == null || isJsonDouble(offset));
            case "noise_threshold_count":
                return isJsonDouble(obj.get("noise_level"))
                    && isJsonIntInRange(obj.get("below_noise"), Integer.MIN_VALUE, Integer.MAX_VALUE)
                    && isJsonIntInRange(obj.get("above_noise"), Integer.MIN_VALUE, Integer.MAX_VALUE);
            case "fixed_placement":
                JsonVal positionsVal = obj.get("positions");
                if (!(positionsVal instanceof JsonArr)) {
                    return false;
                }
                JsonArr positions = (JsonArr) positionsVal;
                for (int i = 0; i < positions.items.size(); i++) {
                    if (!isValidVec3i(positions.items.get(i))) {
                        return false;
                    }
                }
                return true;
            case "carving_mask":
                String step = obj.getString("step");
                return allowsMc21EnchantmentCodec(mcVersion)
                    && ("air".equals(step) || "liquid".equals(step));
            default:
                return false;
        }
    }

    private static boolean isValidVanillaPlacedFeature(JsonObj root, int mcVersion, Set<String> knownBlockIds) {
        if (!isValidNonLoaderResourceLocation(root.getString("feature"))) {
            return false;
        }
        JsonVal placementVal = root.get("placement");
        if (!(placementVal instanceof JsonArr)) {
            return false;
        }
        JsonArr placement = (JsonArr) placementVal;
        for (int i = 0; i < placement.items.size(); i++) {
            if (!isValidPlacementModifier(placement.items.get(i), mcVersion, knownBlockIds)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidEnchantmentCost(JsonVal val) {
        if (!(val instanceof JsonObj)) {
            return false;
        }
        JsonObj obj = (JsonObj) val;
        return isJsonIntInRange(obj.get("base"), Integer.MIN_VALUE, Integer.MAX_VALUE)
            && isJsonIntInRange(obj.get("per_level_above_first"), Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    private static boolean isValidEquipmentSlotGroup(String slot, int mcVersion) {
        if ("any".equals(slot)
            || "mainhand".equals(slot)
            || "offhand".equals(slot)
            || "hand".equals(slot)
            || "feet".equals(slot)
            || "legs".equals(slot)
            || "chest".equals(slot)
            || "head".equals(slot)
            || "armor".equals(slot)
            || "body".equals(slot)) {
            return true;
        }
        return "saddle".equals(slot) && mcVersion != HostAbi.MC_1_21_1;
    }

    private static final class RegistryJsonScan {
        boolean hasCustomCodec;
        boolean invalid;
        String topLevelFeature;
    }

    private static final class PlacedFeatureRef {
        final String namespace;
        final String rel;
        final String fullKey;
        final String featureId;

        PlacedFeatureRef(String namespace, String rel, String fullKey, String featureId) {
            this.namespace = namespace;
            this.rel = rel;
            this.fullKey = fullKey;
            this.featureId = featureId;
        }
    }

    private static final class AdvancementRef {
        final String namespace;
        final String rel;
        final String fullKey;
        final String id;
        final String parentId;

        AdvancementRef(String namespace, String rel, String fullKey, String id, String parentId) {
            this.namespace = namespace;
            this.rel = rel;
            this.fullKey = fullKey;
            this.id = id;
            this.parentId = parentId;
        }
    }

    private static final class AdvancementRecipeRef {
        final String namespace;
        final String rel;
        final String fullKey;
        final String id;
        final List<String> recipeIds;

        AdvancementRecipeRef(String namespace, String rel, String fullKey, String id, List<String> recipeIds) {
            this.namespace = namespace;
            this.rel = rel;
            this.fullKey = fullKey;
            this.id = id;
            this.recipeIds = recipeIds;
        }
    }

    /** Fills in the 1.21 default {@code cookingtime}, which 26.4+ requires. Returns {@code null} if unchanged. */
    private static byte[] addCookingTimeFor264(byte[] raw) {
        if (raw == null || containsAscii(raw, "\"cookingtime\"")) {
            return null;
        }
        JsonObj root = parseJsonObj(raw);
        String type = root != null ? normalizeResourceId(root.getString("type")) : null;
        String defaultTicks;
        if ("minecraft:smelting".equals(type)) {
            defaultTicks = "200";
        } else if ("minecraft:blasting".equals(type)
            || "minecraft:smoking".equals(type)
            || "minecraft:campfire_cooking".equals(type)) {
            defaultTicks = "100";
        } else {
            return null;
        }
        root.put("cookingtime", new JsonNum(defaultTicks));
        return serializeJson(root);
    }

    /**
     * Translates unambiguous 1.21 advancement criterion shapes to Minecraft 26.4+ in place:
     * {@code minecraft:recipe_unlocked} {@code conditions.recipe} becomes {@code conditions.recipes},
     * and legacy {@code location}/{@code player}/{@code entity} loot-condition lists become a single
     * {@code type}-tagged loot-condition object (wrapping multiple entries in {@code minecraft:all_of}
     * converting {@code minecraft:block_state_property} to {@code minecraft:match_block}, and
     * rewriting {@code minecraft:entity_properties} {@code predicate.type} to
     * {@code minecraft:entity_type}). Also strips legacy {@code textures/} and {@code .png} from
     * {@code display.background}.
     * Returns a non-null skip reason when an advancement uses an untranslatable shape.
     */
    private static String normalizeAdvancementFor264(
        JsonObj root,
        boolean[] outChanged,
        List<String> outRecipeRefs
    ) {
        JsonObj display = root.getObject("display");
        if (display != null) {
            String bg = display.getString("background");
            String normBg = normalizeAdvancementBackground(bg);
            if (normBg != null && !normBg.equals(bg)) {
                display.put("background", new JsonStr(normBg));
                outChanged[0] = true;
            }
        }
        JsonObj criteria = root.getObject("criteria");
        if (criteria == null) {
            return null;
        }
        for (Map.Entry<String, JsonVal> e : criteria.fields.entrySet()) {
            String critName = e.getKey();
            if (!(e.getValue() instanceof JsonObj)) {
                continue;
            }
            JsonObj crit = (JsonObj) e.getValue();
            String trigger = normalizeResourceId(crit.getString("trigger"));
            JsonObj conditions = crit.getObject("conditions");
            if ("minecraft:recipe_unlocked".equals(trigger)) {
                if (conditions == null) {
                    return "criteria." + critName + ": missing conditions.recipes";
                }
                if (!conditions.fields.containsKey("recipes") && conditions.fields.containsKey("recipe")) {
                    JsonVal legacy = conditions.fields.remove("recipe");
                    if (!(legacy instanceof JsonStr) || ((JsonStr) legacy).value.isEmpty()) {
                        return "criteria." + critName + ": invalid legacy conditions.recipe";
                    }
                    conditions.put("recipes", legacy);
                    outChanged[0] = true;
                }
                JsonVal recipesVal = conditions.get("recipes");
                if (recipesVal instanceof JsonStr) {
                    String r = ((JsonStr) recipesVal).value;
                    if (r.isEmpty()) {
                        return "criteria." + critName + ": empty conditions.recipes";
                    }
                    recordModRecipeRef(r, outRecipeRefs);
                } else if (recipesVal instanceof JsonArr) {
                    JsonArr arr = (JsonArr) recipesVal;
                    for (int i = 0; i < arr.items.size(); i++) {
                        JsonVal item = arr.items.get(i);
                        if (item instanceof JsonStr) {
                            String r = ((JsonStr) item).value;
                            if (r.isEmpty()) {
                                return "criteria." + critName + ": empty entry in conditions.recipes";
                            }
                            recordModRecipeRef(r, outRecipeRefs);
                        } else if (!(item instanceof JsonObj)) {
                            return "criteria." + critName + ": invalid entry in conditions.recipes";
                        }
                    }
                } else {
                    return "criteria." + critName + ": missing conditions.recipes";
                }
            }
            if (conditions != null) {
                String[] condFields = { "location", "player", "entity" };
                for (int i = 0; i < condFields.length; i++) {
                    String field = condFields[i];
                    JsonVal fv = conditions.get(field);
                    if (fv instanceof JsonArr) {
                        JsonObj translated = translateLegacyLootConditionList((JsonArr) fv, 0);
                        if (translated == null) {
                            return "criteria." + critName + ".conditions." + field
                                + ": untranslatable legacy 1.21 loot condition list";
                        }
                        conditions.put(field, translated);
                        outChanged[0] = true;
                    } else if (fv instanceof JsonObj) {
                        JsonObj fo = (JsonObj) fv;
                        if (fo.fields.containsKey("condition") && !fo.fields.containsKey("type")) {
                            JsonObj translated = translateLegacyLootCondition(fo, 0);
                            if (translated == null) {
                                return "criteria." + critName + ".conditions." + field
                                    + ": untranslatable legacy 1.21 loot condition object";
                            }
                            conditions.put(field, translated);
                            outChanged[0] = true;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static void recordModRecipeRef(String raw, List<String> out) {
        if (out == null || raw == null || raw.isEmpty() || raw.charAt(0) == '#') {
            return;
        }
        String norm = normalizeResourceId(raw);
        if (norm != null && !norm.startsWith(NS_MINECRAFT + ":")) {
            out.add(norm);
        }
    }

    /**
     * Strips the legacy {@code textures/} prefix and {@code .png} suffix from an advancement
     * {@code display.background} identifier so it matches 26.4+ {@code ClientAsset.ResourceTexture}.
     */
    private static String normalizeAdvancementBackground(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        int colon = raw.indexOf(':');
        if (colon == 0 || (colon > 0 && raw.indexOf(':', colon + 1) >= 0)) {
            return raw;
        }
        String prefix = colon > 0 ? raw.substring(0, colon + 1) : "";
        String path = colon > 0 ? raw.substring(colon + 1) : raw;
        String stripped = path;
        if (stripped.startsWith(PFX_TEXTURES)) {
            stripped = stripped.substring(PFX_TEXTURES.length());
        }
        if (stripped.endsWith(SFX_PNG)) {
            stripped = stripped.substring(0, stripped.length() - SFX_PNG.length());
        }
        if (stripped.isEmpty()) {
            return raw;
        }
        return prefix + stripped;
    }

    /**
     * Attempts to promote a quarantined {@code data/<ns>/marrow_loot_table/blocks/*.json} payload
     * into a valid vanilla 26.4+ loot table by stripping non-vanilla functions, conditions, and
     * {@code copy_components} IDs, then re-validating with {@link #lootValSkipReason}. Returns
     * {@code null} when the result still references unsupported types, components, or unknown items.
     */
    private static byte[] tryPromoteMarrowLootTableFor264(
        byte[] rawBytes,
        int mcVersion,
        Set<String> knownItemIds,
        Set<String> knownItemNamespaces,
        Set<String> knownEntityIds,
        Slot[] blockDefSlots
    ) {
        String text = decodeStrictUtf8(rawBytes);
        if (text == null) {
            return null;
        }
        JsonVal parsed = new StrictJsonParser(text, MAX_REGISTRY_JSON_DEPTH).parse();
        if (!(parsed instanceof JsonObj)) {
            return null;
        }
        JsonObj root = (JsonObj) parsed;
        if (containsLoaderPrefixedKey(root, null, 0)) {
            return null;
        }
        boolean[] changed = new boolean[1];
        if (normalizeLootTableFor264(root, blockDefSlots, true, changed, 0) != null) {
            return null;
        }
        if (lootValSkipReason(root, null, false, mcVersion, knownItemIds, knownItemNamespaces, knownEntityIds, 0) != null) {
            return null;
        }
        if (hasNonVanillaCopyComponents(root, 0)) {
            return null;
        }
        return changed[0] ? serializeJson(root) : rawBytes.clone();
    }

    private static boolean hasNonVanillaCopyComponents(JsonVal val, int depth) {
        if (val == null) {
            return false;
        }
        if (depth > MAX_REGISTRY_JSON_DEPTH) {
            return true;
        }
        if (val instanceof JsonArr) {
            JsonArr arr = (JsonArr) val;
            for (int i = 0; i < arr.items.size(); i++) {
                if (hasNonVanillaCopyComponents(arr.items.get(i), depth + 1)) {
                    return true;
                }
            }
            return false;
        }
        if (val instanceof JsonObj) {
            JsonObj obj = (JsonObj) val;
            String rawType = obj.getString("type");
            if (rawType == null) {
                rawType = obj.getString("function");
            }
            if ("minecraft:copy_components".equals(normalizeResourceId(rawType))) {
                if (containsNonVanillaComponentId(obj.get("include"))
                    || containsNonVanillaComponentId(obj.get("exclude"))) {
                    return true;
                }
            }
            for (JsonVal child : obj.fields.values()) {
                if ((child instanceof JsonObj || child instanceof JsonArr)
                    && hasNonVanillaCopyComponents(child, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean containsNonVanillaComponentId(JsonVal val) {
        if (val == null) {
            return false;
        }
        if (!(val instanceof JsonArr)) {
            return true;
        }
        JsonArr arr = (JsonArr) val;
        for (int i = 0; i < arr.items.size(); i++) {
            JsonVal item = arr.items.get(i);
            if (!(item instanceof JsonStr)) {
                return true;
            }
            String id = ((JsonStr) item).value;
            if (id.isEmpty() || isNonMinecraftNamespaced(id)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Translates legacy 1.21 {@code loot_table} JSON shapes to Minecraft 26.4+ in place:
     * {@code conditions} (array with inner {@code condition}) becomes {@code condition} (single
     * {@code type}-tagged object, wrapped in {@code minecraft:all_of} for multiple, omitted when
     * empty), and {@code functions} (array with inner {@code function}) becomes {@code modifier}
     * (single {@code type}-tagged object for one entry, array for multiple, omitted when empty).
     * Filters unregistered non-vanilla component IDs from {@code minecraft:copy_components} and
     * drops unregistered {@code BlockDef} properties from {@code minecraft:block_state_property}
     * (dropping conditional modifiers gated on missing properties so they never fire
     * unconditionally). When {@code stripUnsupportedNonMc} is true, non-vanilla functions and
     * conditions are dropped (also dropping any modifier gated on a dropped condition). Tables
     * without legacy {@code conditions}/{@code functions} keys leave {@code outChanged[0]} false
     * so callers serve the original bytes untouched.
     */
    private static String normalizeLootTableFor264(
        JsonObj root,
        Slot[] blockDefSlots,
        boolean stripUnsupportedNonMc,
        boolean[] outChanged,
        int depth
    ) {
        if (depth > MAX_REGISTRY_JSON_DEPTH) {
            return "loot table exceeds max JSON depth";
        }
        String rootFnErr = rewriteLootFunctionsField(
            root, "functions", blockDefSlots, stripUnsupportedNonMc, outChanged, depth + 1
        );
        if (rootFnErr != null) {
            return rootFnErr;
        }
        JsonArr pools = root.getArray("pools");
        if (pools == null) {
            return null;
        }
        for (int i = 0; i < pools.items.size(); i++) {
            JsonVal pv = pools.items.get(i);
            if (!(pv instanceof JsonObj)) {
                continue;
            }
            JsonObj pool = (JsonObj) pv;
            String pPath = "pools[" + i + "]";
            String cErr = rewriteLootConditionsField(
                pool, pPath + ".conditions", blockDefSlots, stripUnsupportedNonMc, outChanged, null, depth + 1
            );
            if (cErr != null) {
                return cErr;
            }
            String fErr = rewriteLootFunctionsField(
                pool, pPath + ".functions", blockDefSlots, stripUnsupportedNonMc, outChanged, depth + 1
            );
            if (fErr != null) {
                return fErr;
            }
            JsonArr entries = pool.getArray("entries");
            if (entries != null) {
                for (int j = 0; j < entries.items.size(); j++) {
                    JsonVal ev = entries.items.get(j);
                    if (ev instanceof JsonObj) {
                        String eErr = normalizeLootEntryFor264(
                            (JsonObj) ev, pPath + ".entries[" + j + "]",
                            blockDefSlots, stripUnsupportedNonMc, outChanged, depth + 1
                        );
                        if (eErr != null) {
                            return eErr;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static String normalizeLootEntryFor264(
        JsonObj entry,
        String path,
        Slot[] blockDefSlots,
        boolean stripUnsupportedNonMc,
        boolean[] outChanged,
        int depth
    ) {
        if (depth > MAX_REGISTRY_JSON_DEPTH) {
            return path + ": exceeds max JSON depth";
        }
        String cErr = rewriteLootConditionsField(
            entry, path + ".conditions", blockDefSlots, stripUnsupportedNonMc, outChanged, null, depth + 1
        );
        if (cErr != null) {
            return cErr;
        }
        String fErr = rewriteLootFunctionsField(
            entry, path + ".functions", blockDefSlots, stripUnsupportedNonMc, outChanged, depth + 1
        );
        if (fErr != null) {
            return fErr;
        }
        JsonArr children = entry.getArray("children");
        if (children != null) {
            for (int i = 0; i < children.items.size(); i++) {
                JsonVal cv = children.items.get(i);
                if (cv instanceof JsonObj) {
                    String err = normalizeLootEntryFor264(
                        (JsonObj) cv, path + ".children[" + i + "]",
                        blockDefSlots, stripUnsupportedNonMc, outChanged, depth + 1
                    );
                    if (err != null) {
                        return err;
                    }
                }
            }
        }
        if ("minecraft:loot_table".equals(normalizeResourceId(entry.getString("type")))) {
            JsonObj inline = entry.getObject("value");
            if (inline != null) {
                return normalizeLootTableFor264(inline, blockDefSlots, stripUnsupportedNonMc, outChanged, depth + 1);
            }
        }
        return null;
    }

    private static String rewriteLootConditionsField(
        JsonObj owner,
        String path,
        Slot[] blockDefSlots,
        boolean stripUnsupportedNonMc,
        boolean[] outChanged,
        boolean[] outDroppedCondition,
        int depth
    ) {
        if (!owner.fields.containsKey("conditions")) {
            return null;
        }
        if (owner.fields.containsKey("condition")) {
            return path + ": contains both 'condition' and legacy 'conditions'";
        }
        JsonVal raw = owner.fields.remove("conditions");
        if (!(raw instanceof JsonArr)) {
            return path + ": expected a JSON array";
        }
        outChanged[0] = true;
        JsonArr arr = (JsonArr) raw;
        if (stripUnsupportedNonMc && !arr.items.isEmpty()) {
            JsonArr kept = new JsonArr();
            for (int i = 0; i < arr.items.size(); i++) {
                JsonVal item = arr.items.get(i);
                if (item instanceof JsonObj) {
                    JsonObj co = (JsonObj) item;
                    String ct = co.getString("type");
                    if (ct == null) {
                        ct = co.getString("condition");
                    }
                    if (isNonMinecraftNamespaced(ct)) {
                        if (outDroppedCondition != null) {
                            outDroppedCondition[0] = true;
                        }
                        continue;
                    }
                }
                kept.add(item);
            }
            arr = kept;
        }
        if (arr.items.isEmpty()) {
            return null;
        }
        JsonObj translated = translateLegacyLootConditionList(arr, depth, blockDefSlots, outDroppedCondition, false);
        if (translated == null) {
            return path + ": untranslatable legacy 1.21 loot condition list";
        }
        owner.put("condition", translated);
        return null;
    }

    private static String rewriteLootFunctionsField(
        JsonObj owner,
        String path,
        Slot[] blockDefSlots,
        boolean stripUnsupportedNonMc,
        boolean[] outChanged,
        int depth
    ) {
        if (!owner.fields.containsKey("functions")) {
            return null;
        }
        if (owner.fields.containsKey("modifier")) {
            return path + ": contains both 'modifier' and legacy 'functions'";
        }
        JsonVal raw = owner.fields.remove("functions");
        if (!(raw instanceof JsonArr)) {
            return path + ": expected a JSON array";
        }
        outChanged[0] = true;
        JsonArr arr = (JsonArr) raw;
        JsonArr translated = new JsonArr();
        JsonObj[] outFn = new JsonObj[1];
        for (int i = 0; i < arr.items.size(); i++) {
            JsonVal item = arr.items.get(i);
            if (!(item instanceof JsonObj)) {
                return path + "[" + i + "]: expected a JSON object";
            }
            outFn[0] = null;
            String err = translateLegacyLootFunction(
                (JsonObj) item, path + "[" + i + "]", blockDefSlots, stripUnsupportedNonMc, outFn, depth + 1
            );
            if (err != null) {
                return err;
            }
            if (outFn[0] != null) {
                translated.add(outFn[0]);
            }
        }
        if (translated.items.size() == 1) {
            owner.put("modifier", translated.items.get(0));
        } else if (translated.items.size() > 1) {
            owner.put("modifier", translated);
        }
        return null;
    }

    private static String translateLegacyLootFunction(
        JsonObj fn,
        String path,
        Slot[] blockDefSlots,
        boolean stripUnsupportedNonMc,
        JsonObj[] outFn,
        int depth
    ) {
        if (depth > MAX_REGISTRY_JSON_DEPTH) {
            return path + ": exceeds max JSON depth";
        }
        String rawType = fn.getString("type");
        if (rawType == null) {
            rawType = fn.getString("function");
        }
        String type = normalizeResourceId(rawType);
        if (type == null || !type.startsWith(NS_MINECRAFT + ":")) {
            if (stripUnsupportedNonMc && isNonMinecraftNamespaced(rawType)) {
                outFn[0] = null;
                return null;
            }
            return path + ": unsupported loot function '" + rawType + "'";
        }
        JsonObj out = new JsonObj();
        out.put("type", new JsonStr(type));
        for (Map.Entry<String, JsonVal> e : fn.fields.entrySet()) {
            String k = e.getKey();
            if ("function".equals(k) || "type".equals(k)) {
                continue;
            }
            out.put(k, e.getValue());
        }
        boolean[] nestedChanged = new boolean[1];
        boolean[] droppedCondition = new boolean[1];
        String condErr = rewriteLootConditionsField(
            out, path + ".conditions", blockDefSlots, stripUnsupportedNonMc, nestedChanged, droppedCondition, depth + 1
        );
        if (condErr != null) {
            return condErr;
        }
        if (droppedCondition[0]) {
            outFn[0] = null;
            return null;
        }
        if ("minecraft:copy_components".equals(type)) {
            if (out.fields.containsKey("include")) {
                JsonVal incVal = out.get("include");
                if (!(incVal instanceof JsonArr)) {
                    return path + ".include: expected a JSON array";
                }
                JsonArr filtered = filterVanillaComponentIds((JsonArr) incVal);
                if (filtered == null) {
                    return path + ".include: expected component ID strings";
                }
                if (filtered.items.isEmpty()) {
                    outFn[0] = null;
                    return null;
                }
                out.put("include", filtered);
            }
            if (out.fields.containsKey("exclude")) {
                JsonVal excVal = out.get("exclude");
                if (!(excVal instanceof JsonArr)) {
                    return path + ".exclude: expected a JSON array";
                }
                JsonArr filtered = filterVanillaComponentIds((JsonArr) excVal);
                if (filtered == null) {
                    return path + ".exclude: expected component ID strings";
                }
                if (filtered.items.isEmpty()) {
                    out.fields.remove("exclude");
                } else {
                    out.put("exclude", filtered);
                }
            }
        } else if ("minecraft:sequence".equals(type)) {
            JsonVal seqVal = out.get("functions");
            if (seqVal instanceof JsonArr) {
                JsonArr seqIn = (JsonArr) seqVal;
                JsonArr seqOut = new JsonArr();
                JsonObj[] subOut = new JsonObj[1];
                for (int i = 0; i < seqIn.items.size(); i++) {
                    JsonVal item = seqIn.items.get(i);
                    if (item instanceof JsonStr) {
                        seqOut.add(item);
                    } else if (item instanceof JsonObj) {
                        subOut[0] = null;
                        String err = translateLegacyLootFunction(
                            (JsonObj) item, path + ".functions[" + i + "]",
                            blockDefSlots, stripUnsupportedNonMc, subOut, depth + 1
                        );
                        if (err != null) {
                            return err;
                        }
                        if (subOut[0] != null) {
                            seqOut.add(subOut[0]);
                        }
                    } else {
                        return path + ".functions[" + i + "]: expected a JSON object or string";
                    }
                }
                if (seqOut.items.isEmpty()) {
                    outFn[0] = null;
                    return null;
                }
                out.put("functions", seqOut);
            }
        } else if ("minecraft:set_contents".equals(type)) {
            JsonArr entries = out.getArray("entries");
            if (entries != null) {
                for (int i = 0; i < entries.items.size(); i++) {
                    JsonVal ev = entries.items.get(i);
                    if (ev instanceof JsonObj) {
                        String err = normalizeLootEntryFor264(
                            (JsonObj) ev, path + ".entries[" + i + "]",
                            blockDefSlots, stripUnsupportedNonMc, nestedChanged, depth + 1
                        );
                        if (err != null) {
                            return err;
                        }
                    }
                }
            }
        }
        outFn[0] = out;
        return null;
    }

    private static JsonArr filterVanillaComponentIds(JsonArr arr) {
        JsonArr out = new JsonArr();
        for (int i = 0; i < arr.items.size(); i++) {
            JsonVal item = arr.items.get(i);
            if (!(item instanceof JsonStr)) {
                return null;
            }
            String id = ((JsonStr) item).value;
            if (id.isEmpty() || isNonMinecraftNamespaced(id)) {
                continue;
            }
            out.add(item);
        }
        return out;
    }

    private static JsonObj translateLegacyLootConditionList(JsonArr arr, int depth) {
        return translateLegacyLootConditionList(arr, depth, null, null, false);
    }

    private static JsonObj translateLegacyLootConditionList(
        JsonArr arr,
        int depth,
        Slot[] blockDefSlots,
        boolean[] outDroppedBlockProp,
        boolean inverted
    ) {
        if (arr == null || arr.items.isEmpty() || depth > MAX_REGISTRY_JSON_DEPTH) {
            return null;
        }
        if (arr.items.size() == 1) {
            JsonVal only = arr.items.get(0);
            return only instanceof JsonObj
                ? translateLegacyLootCondition((JsonObj) only, depth + 1, blockDefSlots, outDroppedBlockProp, inverted)
                : null;
        }
        JsonArr terms = new JsonArr();
        for (int i = 0; i < arr.items.size(); i++) {
            JsonVal item = arr.items.get(i);
            if (!(item instanceof JsonObj)) {
                return null;
            }
            JsonObj t = translateLegacyLootCondition(
                (JsonObj) item, depth + 1, blockDefSlots, outDroppedBlockProp, inverted
            );
            if (t == null) {
                return null;
            }
            terms.add(t);
        }
        JsonObj allOf = new JsonObj();
        allOf.put("type", new JsonStr("minecraft:all_of"));
        allOf.put("terms", terms);
        return allOf;
    }

    private static JsonObj translateLegacyLootCondition(JsonObj obj, int depth) {
        return translateLegacyLootCondition(obj, depth, null, null, false);
    }

    private static JsonObj translateLegacyLootCondition(
        JsonObj obj,
        int depth,
        Slot[] blockDefSlots,
        boolean[] outDroppedBlockProp,
        boolean inverted
    ) {
        if (obj == null || depth > MAX_REGISTRY_JSON_DEPTH) {
            return null;
        }
        String rawType = obj.getString("type");
        if (rawType == null) {
            rawType = obj.getString("condition");
        }
        String type = normalizeResourceId(rawType);
        if (type == null || !type.startsWith(NS_MINECRAFT + ":")) {
            return null;
        }
        if ("minecraft:block_state_property".equals(type)) {
            String block = obj.getString("block");
            if (block == null || block.isEmpty()) {
                return null;
            }
            for (String k : obj.fields.keySet()) {
                if (!"condition".equals(k) && !"type".equals(k) && !"block".equals(k) && !"properties".equals(k)) {
                    return null;
                }
            }
            JsonObj out = new JsonObj();
            out.put("type", new JsonStr("minecraft:match_block"));
            out.put("blocks", new JsonStr(block));
            JsonVal props = obj.get("properties");
            if (props != null) {
                if (!(props instanceof JsonObj)) {
                    return null;
                }
                JsonObj propsObj = (JsonObj) props;
                if (blockDefSlots != null && !inverted) {
                    String normBlock = normalizeResourceId(block);
                    McntDefs.BlockDef bd = normBlock != null ? findContentBlockDef(blockDefSlots, normBlock) : null;
                    if (bd != null) {
                        Map<String, Set<String>> allowed = allowedBlockProperties(bd);
                        JsonObj filtered = new JsonObj();
                        boolean dropped = false;
                        for (Map.Entry<String, JsonVal> pe : propsObj.fields.entrySet()) {
                            Set<String> allowedVals = allowed.get(pe.getKey());
                            JsonVal pv = pe.getValue();
                            if (allowedVals == null
                                || (pv instanceof JsonStr && !allowedVals.contains(((JsonStr) pv).value))) {
                                dropped = true;
                                continue;
                            }
                            filtered.put(pe.getKey(), pv);
                        }
                        if (dropped && outDroppedBlockProp != null) {
                            outDroppedBlockProp[0] = true;
                        }
                        propsObj = filtered.fields.isEmpty() ? null : filtered;
                    }
                }
                if (propsObj != null) {
                    out.put("state", propsObj);
                }
            }
            return out;
        }
        if ("minecraft:entity_properties".equals(type)) {
            String entity = obj.getString("entity");
            if (entity == null || entity.isEmpty()) {
                return null;
            }
            for (String k : obj.fields.keySet()) {
                if (!"condition".equals(k) && !"type".equals(k) && !"entity".equals(k) && !"predicate".equals(k)) {
                    return null;
                }
            }
            JsonObj out = new JsonObj();
            out.put("type", new JsonStr("minecraft:entity_properties"));
            out.put("entity", new JsonStr(entity));
            JsonVal predVal = obj.get("predicate");
            if (predVal != null) {
                if (!(predVal instanceof JsonObj)) {
                    return null;
                }
                JsonObj translatedPred = translateLegacyEntityPredicate((JsonObj) predVal);
                if (translatedPred == null) {
                    return null;
                }
                out.put("predicate", translatedPred);
            }
            return out;
        }
        if ("minecraft:any_of".equals(type) || "minecraft:all_of".equals(type)) {
            JsonArr inTerms = obj.getArray("terms");
            if (inTerms == null) {
                return null;
            }
            JsonArr outTerms = new JsonArr();
            for (int i = 0; i < inTerms.items.size(); i++) {
                JsonVal item = inTerms.items.get(i);
                if (!(item instanceof JsonObj)) {
                    return null;
                }
                JsonObj t = translateLegacyLootCondition(
                    (JsonObj) item, depth + 1, blockDefSlots, outDroppedBlockProp, inverted
                );
                if (t == null) {
                    return null;
                }
                outTerms.add(t);
            }
            JsonObj out = new JsonObj();
            out.put("type", new JsonStr(type));
            out.put("terms", outTerms);
            return out;
        }
        if ("minecraft:inverted".equals(type)) {
            JsonObj term = obj.getObject("term");
            JsonObj t = translateLegacyLootCondition(term, depth + 1, blockDefSlots, outDroppedBlockProp, !inverted);
            if (t == null) {
                return null;
            }
            JsonObj out = new JsonObj();
            out.put("type", new JsonStr(type));
            out.put("term", t);
            return out;
        }
        if ("minecraft:location_check".equals(type)
            || "minecraft:match_tool".equals(type)
            || "minecraft:match_block".equals(type)
            || "minecraft:survives_explosion".equals(type)
            || "minecraft:weather_check".equals(type)
            || "minecraft:time_check".equals(type)
            || "minecraft:random_chance".equals(type)
            || "minecraft:table_bonus".equals(type)
            || "minecraft:killed_by_player".equals(type)) {
            JsonObj out = new JsonObj();
            out.put("type", new JsonStr(type));
            for (Map.Entry<String, JsonVal> e : obj.fields.entrySet()) {
                String k = e.getKey();
                if ("condition".equals(k) || "type".equals(k)) {
                    continue;
                }
                if (containsLegacyConditionKey(e.getValue(), depth + 1)) {
                    return null;
                }
                out.put(k, e.getValue());
            }
            return out;
        }
        return null;
    }

    private static JsonObj translateLegacyEntityPredicate(JsonObj pred) {
        JsonObj out = new JsonObj();
        for (Map.Entry<String, JsonVal> e : pred.fields.entrySet()) {
            String k = e.getKey();
            JsonVal v = e.getValue();
            if ("type".equals(k) || "entity_type".equals(k) || "minecraft:entity_type".equals(k)) {
                if (out.fields.containsKey("minecraft:entity_type") || !isValidEntityTypeHolderSet(v)) {
                    return null;
                }
                out.put("minecraft:entity_type", v);
            } else {
                // Other 1.21 EntityPredicate fields (such as type_specific) changed shape in 26.4+.
                return null;
            }
        }
        return out;
    }

    private static boolean isValidEntityTypeHolderSet(JsonVal val) {
        if (val instanceof JsonStr) {
            return !((JsonStr) val).value.isEmpty();
        }
        if (val instanceof JsonArr) {
            JsonArr arr = (JsonArr) val;
            if (arr.items.isEmpty()) {
                return false;
            }
            for (int i = 0; i < arr.items.size(); i++) {
                JsonVal item = arr.items.get(i);
                if (!(item instanceof JsonStr) || ((JsonStr) item).value.isEmpty()) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static boolean containsLegacyConditionKey(JsonVal val, int depth) {
        if (val == null || depth > MAX_REGISTRY_JSON_DEPTH) {
            return false;
        }
        if (val instanceof JsonObj) {
            JsonObj o = (JsonObj) val;
            if (o.fields.containsKey("condition")) {
                return true;
            }
            for (JsonVal v : o.fields.values()) {
                if (containsLegacyConditionKey(v, depth + 1)) {
                    return true;
                }
            }
        } else if (val instanceof JsonArr) {
            JsonArr a = (JsonArr) val;
            for (int i = 0; i < a.items.size(); i++) {
                if (containsLegacyConditionKey(a.items.get(i), depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Minimal RFC 8259 scanner extracting codec type references and top-level {@code "feature"}. */
    private static final class JsonCodecScanner {
        private final String s;
        private final int len;
        private final boolean checkEnchantmentMaps;
        private final boolean checkLoaderKeys;
        private final RegistryJsonScan out;
        private int pos;

        JsonCodecScanner(String s, boolean checkEnchantmentMaps, boolean checkLoaderKeys, RegistryJsonScan out) {
            this.s = s;
            this.len = s.length();
            this.checkEnchantmentMaps = checkEnchantmentMaps;
            this.checkLoaderKeys = checkLoaderKeys;
            this.out = out;
        }

        void scan() {
            skipWs();
            if (pos >= len) {
                out.invalid = true;
                return;
            }
            if ((checkEnchantmentMaps || checkLoaderKeys) && s.charAt(pos) != '{') {
                out.invalid = true;
                return;
            }
            parseValue(null, 0);
            if (out.invalid || out.hasCustomCodec) {
                return;
            }
            skipWs();
            if (pos != len) {
                out.invalid = true;
            }
        }

        private String parseValue(String memberKey, int depth) {
            if (depth > MAX_REGISTRY_JSON_DEPTH || pos >= len) {
                out.invalid = true;
                return null;
            }
            char c = s.charAt(pos);
            if (c == '{') {
                parseObject(memberKey, depth);
            } else if (c == '[') {
                parseArray(depth);
            } else if (c == '"') {
                String val = readString();
                if (val == null) {
                    out.invalid = true;
                    return null;
                }
                if (memberKey != null) {
                    if (depth == 1 && "feature".equals(memberKey)) {
                        out.topLevelFeature = val;
                    }
                    if (isCodecTypeKey(memberKey)
                        && !(checkEnchantmentMaps && "function".equals(memberKey))
                        && isNonMinecraftNamespaced(val)) {
                        out.hasCustomCodec = true;
                    }
                }
                return val;
            } else if (c == 't') {
                expectLiteral("true");
            } else if (c == 'f') {
                expectLiteral("false");
            } else if (c == 'n') {
                expectLiteral("null");
            } else if (c == '-' || (c >= '0' && c <= '9')) {
                readNumber();
            } else {
                out.invalid = true;
            }
            return null;
        }

        private void parseObject(String parentKey, int depth) {
            pos++;
            skipWs();
            if (pos < len && s.charAt(pos) == '}') {
                pos++;
                return;
            }
            boolean inspectMapKeys = checkEnchantmentMaps
                && ("effects".equals(parentKey) || "predicates".equals(parentKey));
            String objType = null;
            boolean sawNonMcFunction = false;
            boolean sawCondition = false;
            while (pos < len) {
                if (s.charAt(pos) != '"') {
                    out.invalid = true;
                    return;
                }
                String key = readString();
                if (key == null) {
                    out.invalid = true;
                    return;
                }
                if ((checkLoaderKeys && isLoaderPrefixedKey(key))
                    || (inspectMapKeys && isNonMinecraftNamespaced(key))) {
                    out.hasCustomCodec = true;
                    return;
                }
                skipWs();
                if (pos >= len || s.charAt(pos) != ':') {
                    out.invalid = true;
                    return;
                }
                pos++;
                skipWs();
                String strVal = parseValue(key, depth + 1);
                if (out.invalid || out.hasCustomCodec) {
                    return;
                }
                if (checkEnchantmentMaps) {
                    if ("type".equals(key)) {
                        objType = strVal;
                    } else if ("function".equals(key) && isNonMinecraftNamespaced(strVal)) {
                        sawNonMcFunction = true;
                    } else if ("condition".equals(key)) {
                        sawCondition = true;
                    }
                }
                skipWs();
                if (pos >= len) {
                    out.invalid = true;
                    return;
                }
                char c = s.charAt(pos);
                if (c == ',') {
                    pos++;
                    skipWs();
                } else if (c == '}') {
                    pos++;
                    if (sawNonMcFunction
                        && (sawCondition || !"run_function".equals(vanillaRegistryPath(objType)))) {
                        out.hasCustomCodec = true;
                    }
                    return;
                } else {
                    out.invalid = true;
                    return;
                }
            }
            out.invalid = true;
        }

        private void parseArray(int depth) {
            pos++;
            skipWs();
            if (pos < len && s.charAt(pos) == ']') {
                pos++;
                return;
            }
            while (pos < len) {
                parseValue(null, depth + 1);
                if (out.invalid || out.hasCustomCodec) {
                    return;
                }
                skipWs();
                if (pos >= len) {
                    out.invalid = true;
                    return;
                }
                char c = s.charAt(pos);
                if (c == ',') {
                    pos++;
                    skipWs();
                } else if (c == ']') {
                    pos++;
                    return;
                } else {
                    out.invalid = true;
                    return;
                }
            }
            out.invalid = true;
        }

        private String readString() {
            pos++;
            int start = pos;
            StringBuilder sb = null;
            while (pos < len) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb != null ? sb.toString() : s.substring(start, pos - 1);
                }
                if (c == '\\') {
                    if (pos >= len) {
                        return null;
                    }
                    if (sb == null) {
                        sb = new StringBuilder(pos - start + 16);
                        sb.append(s, start, pos - 1);
                    }
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > len) {
                                return null;
                            }
                            int code = 0;
                            for (int i = 0; i < 4; i++) {
                                int d = Character.digit(s.charAt(pos++), 16);
                                if (d < 0) {
                                    return null;
                                }
                                code = (code << 4) | d;
                            }
                            sb.append((char) code);
                            break;
                        default:
                            return null;
                    }
                } else if (c < 0x20) {
                    return null;
                } else if (sb != null) {
                    sb.append(c);
                }
            }
            return null;
        }

        private void expectLiteral(String lit) {
            if (s.startsWith(lit, pos)) {
                pos += lit.length();
            } else {
                out.invalid = true;
            }
        }

        private void readNumber() {
            if (s.charAt(pos) == '-') {
                pos++;
                if (pos >= len) {
                    out.invalid = true;
                    return;
                }
            }
            char c = s.charAt(pos);
            if (c == '0') {
                pos++;
            } else if (c >= '1' && c <= '9') {
                pos++;
                while (pos < len && isDigit(s.charAt(pos))) {
                    pos++;
                }
            } else {
                out.invalid = true;
                return;
            }
            if (pos < len && s.charAt(pos) == '.') {
                pos++;
                if (pos >= len || !isDigit(s.charAt(pos))) {
                    out.invalid = true;
                    return;
                }
                while (pos < len && isDigit(s.charAt(pos))) {
                    pos++;
                }
            }
            if (pos < len && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                pos++;
                if (pos < len && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) {
                    pos++;
                }
                if (pos >= len || !isDigit(s.charAt(pos))) {
                    out.invalid = true;
                    return;
                }
                while (pos < len && isDigit(s.charAt(pos))) {
                    pos++;
                }
            }
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }

        private void skipWs() {
            while (pos < len) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    return;
                }
            }
        }
    }

    private static final class LegacyTextureHit {
        static final LegacyTextureHit MISS = new LegacyTextureHit(null, LEGACY_TEX_MISS, null, null);
        final Slot slot;
        final String key;
        final WeakReference<ClassLoader> classpathLoaderRef;
        final URL classpathUrl;

        LegacyTextureHit(Slot slot, String key, ClassLoader classpathLoader) {
            this(slot, key, classpathLoader, null);
        }

        LegacyTextureHit(Slot slot, String key, ClassLoader classpathLoader, URL classpathUrl) {
            this.slot = slot;
            this.key = key;
            this.classpathLoaderRef = classpathLoader != null ? new WeakReference<ClassLoader>(classpathLoader) : null;
            this.classpathUrl = classpathUrl;
        }

        boolean isClasspath() {
            return slot == null && classpathUrl != null && classpathLoaderRef != null;
        }

        boolean isExpired() {
            return isClasspath() && classpathLoaderRef.get() == null;
        }
    }

    private static final class LegacyCacheKey extends WeakReference<ClassLoader> {
        final String pathKey;
        final boolean nullLoader;
        final int loaderHash;
        final int hash;

        LegacyCacheKey(ClassLoader tccl, String pathKey, ReferenceQueue<ClassLoader> queue) {
            super(tccl, queue);
            this.pathKey = pathKey;
            this.nullLoader = tccl == null;
            this.loaderHash = tccl == null ? 0 : System.identityHashCode(tccl);
            this.hash = 31 * pathKey.hashCode() + this.loaderHash;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof LegacyCacheKey)) {
                return false;
            }
            LegacyCacheKey other = (LegacyCacheKey) obj;
            if (hash != other.hash || loaderHash != other.loaderHash || nullLoader != other.nullLoader) {
                return false;
            }
            if (!pathKey.equals(other.pathKey)) {
                return false;
            }
            if (nullLoader) {
                return true;
            }
            ClassLoader a = get();
            ClassLoader b = other.get();
            return a != null && a == b;
        }
    }

    private static final class PublishedSlots {
        final Slot[] slots;
        final Map<String, byte[]> devOverrides;
        final ConcurrentHashMap<String, byte[]> modelCache = new ConcurrentHashMap<String, byte[]>();
        final ConcurrentHashMap<String, byte[]> blockstateCache = new ConcurrentHashMap<String, byte[]>();
        final ConcurrentHashMap<String, byte[]> legacySoundsJsonCache = new ConcurrentHashMap<String, byte[]>();
        final Object legacySoundsLock = new Object();
        volatile boolean legacySoundsReady;
        volatile boolean legacySoundsTruncated;
        /** 0 = unknown (index not built yet), 1 = has models/marrow_fallback/, -1 = none. */
        volatile int hasModelFallbacks;
        final Object modelEdgeLock = new Object();
        final Map<String, String> committedModelEdges = new HashMap<String, String>();
        final ConcurrentHashMap<LegacyCacheKey, LegacyTextureHit> legacyTextureCache =
            new ConcurrentHashMap<LegacyCacheKey, LegacyTextureHit>();
        final ReferenceQueue<ClassLoader> legacyLoaderQueue = new ReferenceQueue<ClassLoader>();
        final AtomicInteger legacyTextureResolves = new AtomicInteger();

        PublishedSlots(Slot[] slots, Map<String, byte[]> devOverrides) {
            this.slots = slots;
            this.devOverrides = devOverrides != null ? devOverrides : Collections.<String, byte[]>emptyMap();
        }
    }

    private static void expungeStaleLegacyEntries(PublishedSlots pub) {
        Reference<? extends ClassLoader> ref;
        while ((ref = pub.legacyLoaderQueue.poll()) != null) {
            pub.legacyTextureCache.remove(ref);
        }
    }

    int legacyTextureCacheSize() {
        PublishedSlots pub = publishedSlots;
        expungeStaleLegacyEntries(pub);
        return pub.legacyTextureCache.size();
    }

    int legacyTextureResolveCount() {
        return publishedSlots.legacyTextureResolves.get();
    }

    private boolean isExtendedLegacyTextureEnabled() {
        return legacyPluralFallback && mcVersion == HostAbi.MC_1_7_10;
    }

    private static boolean isLegacyPluralTexturePng(String path) {
        if (!path.endsWith(SFX_PNG)) {
            return false;
        }
        if (path.startsWith(PFX_TEX_BLOCKS)) {
            return path.length() > PFX_TEX_BLOCKS.length() + SFX_PNG.length();
        }
        if (path.startsWith(PFX_TEX_ITEMS)) {
            return path.length() > PFX_TEX_ITEMS.length() + SFX_PNG.length();
        }
        return false;
    }

    private static boolean isLegacyPluralTextureMcmeta(String path) {
        if (!path.endsWith(SFX_PNG_MCMETA)) {
            return false;
        }
        if (path.startsWith(PFX_TEX_BLOCKS)) {
            return path.length() > PFX_TEX_BLOCKS.length() + SFX_PNG_MCMETA.length();
        }
        if (path.startsWith(PFX_TEX_ITEMS)) {
            return path.length() > PFX_TEX_ITEMS.length() + SFX_PNG_MCMETA.length();
        }
        return false;
    }

    private static LegacyTextureHit resolveLegacyTextureTarget(PublishedSlots pub, String namespace, String basePngPath) {
        LegacyTextureHit direct = findDirectOrFlatLegacyTexture(pub.slots, namespace, basePngPath);
        if (direct != null) {
            return direct;
        }
        return resolveExtendedLegacyTexture(pub, namespace, basePngPath);
    }

    private static LegacyTextureHit findDirectOrFlatLegacyTexture(Slot[] snap, String namespace, String basePngPath) {
        String primaryKey = PFX_ASSETS + namespace + "/" + basePngPath;
        byte[] primaryUtf8 = utf8(primaryKey);
        long primaryHash = Xxh64.hash(primaryUtf8, 0, primaryUtf8.length, 0L);
        String colonKey = namespace + ":" + basePngPath;
        byte[] colonUtf8 = utf8(colonKey);
        long colonHash = Xxh64.hash(colonUtf8, 0, colonUtf8.length, 0L);
        String mapped = mapLegacyTexturePath(basePngPath);
        String mappedKey = null;
        byte[] mappedUtf8 = null;
        long mappedHash = 0L;
        String mappedColonKey = null;
        byte[] mappedColonUtf8 = null;
        long mappedColonHash = 0L;
        if (mapped != null) {
            mappedKey = PFX_ASSETS + namespace + "/" + mapped;
            mappedUtf8 = utf8(mappedKey);
            mappedHash = Xxh64.hash(mappedUtf8, 0, mappedUtf8.length, 0L);
            mappedColonKey = namespace + ":" + mapped;
            mappedColonUtf8 = utf8(mappedColonKey);
            mappedColonHash = Xxh64.hash(mappedColonUtf8, 0, mappedColonUtf8.length, 0L);
        }
        for (int i = 0; i < MAX_SLOTS; i++) {
            Slot s = snap[i];
            if (s == null || s.count == 0) {
                continue;
            }
            if (s.contains(primaryUtf8, primaryHash)) {
                return new LegacyTextureHit(s, primaryKey, null);
            }
            if (s.contains(colonUtf8, colonHash)) {
                return new LegacyTextureHit(s, colonKey, null);
            }
            if (mappedUtf8 != null) {
                if (s.contains(mappedUtf8, mappedHash)) {
                    return new LegacyTextureHit(s, mappedKey, null);
                }
                if (s.contains(mappedColonUtf8, mappedColonHash)) {
                    return new LegacyTextureHit(s, mappedColonKey, null);
                }
            }
        }
        return null;
    }

    private static LegacyTextureHit resolveExtendedLegacyTexture(PublishedSlots pub, String namespace, String basePngPath) {
        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        String pathKey = namespace + ":" + basePngPath;
        ConcurrentHashMap<LegacyCacheKey, LegacyTextureHit> cache = pub.legacyTextureCache;
        expungeStaleLegacyEntries(pub);
        LegacyCacheKey lookupKey = new LegacyCacheKey(tccl, pathKey, null);
        LegacyTextureHit cached = cache.get(lookupKey);
        if (cached != null) {
            if (!cached.isExpired()) {
                return cached == LegacyTextureHit.MISS ? null : cached;
            }
            cache.remove(lookupKey, cached);
        }
        pub.legacyTextureResolves.incrementAndGet();
        String resolvedKey = computeExtendedLegacyTexture(pub, namespace, basePngPath);
        Slot winningSlot = resolvedKey != null ? findExactSlot(pub.slots, resolvedKey) : null;
        LegacyTextureHit resolved = winningSlot != null ? new LegacyTextureHit(winningSlot, resolvedKey, null) : null;
        if (resolved == null) {
            resolved = computeExtendedLegacyVanillaFallback(pub, namespace, basePngPath, tccl);
        }
        LegacyTextureHit stored = resolved != null ? resolved : LegacyTextureHit.MISS;
        expungeStaleLegacyEntries(pub);
        if (cache.size() < MAX_LEGACY_TEX_CACHE_ENTRIES) {
            LegacyCacheKey insertKey = new LegacyCacheKey(tccl, pathKey, tccl != null ? pub.legacyLoaderQueue : null);
            LegacyTextureHit prev = cache.putIfAbsent(insertKey, stored);
            if (prev != null) {
                if (!prev.isExpired()) {
                    return prev == LegacyTextureHit.MISS ? null : prev;
                }
                cache.replace(insertKey, prev, stored);
            }
        }
        return resolved;
    }

    private static byte[] readLegacyTextureHitBytes(LegacyTextureHit hit, boolean mcmeta) {
        if (hit == null || hit == LegacyTextureHit.MISS) {
            return null;
        }
        String key = mcmeta ? (hit.key + SFX_MCMETA) : hit.key;
        if (hit.isClasspath()) {
            URL targetUrl = mcmeta ? resolveClasspathSiblingMcmeta(hit) : hit.classpathUrl;
            return readClasspathTextureBytes(targetUrl, key);
        }
        return lookupExactInSlot(hit.slot, key);
    }

    private static boolean legacyTextureHitExists(LegacyTextureHit hit, boolean mcmeta) {
        if (hit == null || hit == LegacyTextureHit.MISS) {
            return false;
        }
        String key = mcmeta ? (hit.key + SFX_MCMETA) : hit.key;
        if (hit.isClasspath()) {
            URL targetUrl = mcmeta ? resolveClasspathSiblingMcmeta(hit) : hit.classpathUrl;
            return classpathTextureExists(targetUrl, key);
        }
        return containsExactInSlot(hit.slot, key);
    }

    private static boolean isSafeClasspathTexturePath(String resourcePath) {
        if (resourcePath == null || !resourcePath.startsWith(PFX_MC_TEXTURES)) {
            return false;
        }
        String rel = resourcePath.substring(PFX_ASSETS.length() + NS_MINECRAFT.length() + 1);
        return isSafePath(rel);
    }

    private static void logClasspathTextureReadWarning(String resourcePath, Exception e) {
        PrintStream out = System.out;
        if (out != null) {
            out.println("[Marrow] [WARN] VirtualPackV2: failed reading classpath texture '" + resourcePath + "': " + e.getMessage());
        }
    }

    private static String classpathUrlRoot(URL url, String resourcePath) {
        if (url == null || resourcePath == null || resourcePath.isEmpty()
            || url.getQuery() != null || url.getRef() != null) {
            return null;
        }
        String ext = url.toExternalForm();
        if (ext == null) {
            return null;
        }
        String suffix = "/" + resourcePath;
        if (ext.endsWith(suffix)) {
            return ext.substring(0, ext.length() - resourcePath.length());
        }
        try {
            String encoded = new URI(null, null, suffix, null).toASCIIString();
            if (encoded != null && ext.endsWith(encoded)) {
                return ext.substring(0, ext.length() - (encoded.length() - 1));
            }
        } catch (URISyntaxException e) {
            logClasspathTextureReadWarning(resourcePath, e);
        }
        return null;
    }

    private static URL resolveClasspathSiblingMcmeta(LegacyTextureHit hit) {
        if (hit == null || !hit.isClasspath()) {
            return null;
        }
        ClassLoader loader = hit.classpathLoaderRef.get();
        if (loader == null) {
            return null;
        }
        String pngRoot = classpathUrlRoot(hit.classpathUrl, hit.key);
        if (pngRoot == null) {
            return null;
        }
        String mcmetaKey = hit.key + SFX_MCMETA;
        if (!isSafeClasspathTexturePath(mcmetaKey)) {
            return null;
        }
        URL first = loader.getResource(mcmetaKey);
        if (first != null && pngRoot.equals(classpathUrlRoot(first, mcmetaKey))) {
            return first;
        }
        try {
            Enumeration<URL> urls = loader.getResources(mcmetaKey);
            while (urls != null && urls.hasMoreElements()) {
                URL candidate = urls.nextElement();
                if (candidate != null && pngRoot.equals(classpathUrlRoot(candidate, mcmetaKey))) {
                    return candidate;
                }
            }
        } catch (IOException | SecurityException e) {
            logClasspathTextureReadWarning(mcmetaKey, e);
        }
        return null;
    }

    private static byte[] readClasspathTextureBytes(URL url, String resourcePath) {
        if (url == null || !isSafeClasspathTexturePath(resourcePath)) {
            return null;
        }
        try {
            URLConnection conn = url.openConnection();
            conn.setUseCaches(false);
            try (InputStream in = conn.getInputStream()) {
                if (in == null) {
                    return null;
                }
                long declared = conn.getContentLengthLong();
                if (declared > MAX_LEGACY_CLASSPATH_BYTES) {
                    return null;
                }
                int initCap = (declared >= 0L && declared <= 65536L) ? (int) declared : 1024;
                ByteArrayOutputStream out = new ByteArrayOutputStream(initCap);
                byte[] buf = new byte[4096];
                int total = 0;
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n == 0) {
                        continue;
                    }
                    if (n > MAX_LEGACY_CLASSPATH_BYTES - total) {
                        return null;
                    }
                    out.write(buf, 0, n);
                    total += n;
                }
                return out.toByteArray();
            }
        } catch (IOException | SecurityException e) {
            logClasspathTextureReadWarning(resourcePath, e);
            return null;
        }
    }

    private static boolean classpathTextureExists(URL url, String resourcePath) {
        if (url == null || !isSafeClasspathTexturePath(resourcePath)) {
            return false;
        }
        try {
            URLConnection conn = url.openConnection();
            conn.setUseCaches(false);
            try (InputStream in = conn.getInputStream()) {
                if (in == null) {
                    return false;
                }
                long declared = conn.getContentLengthLong();
                if (declared > MAX_LEGACY_CLASSPATH_BYTES) {
                    return false;
                }
                byte[] buf = new byte[4096];
                int total = 0;
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n == 0) {
                        continue;
                    }
                    if (n > MAX_LEGACY_CLASSPATH_BYTES - total) {
                        return false;
                    }
                    total += n;
                }
                return true;
            }
        } catch (IOException | SecurityException e) {
            logClasspathTextureReadWarning(resourcePath, e);
            return false;
        }
    }

    private static LegacyTextureHit findClasspathTexture(String resourcePath, ClassLoader tccl) {
        if (!isSafeClasspathTexturePath(resourcePath)) {
            return null;
        }
        ClassLoader own = VirtualPackV2.class.getClassLoader();
        ClassLoader sys = ClassLoader.getSystemClassLoader();
        if (tccl != null) {
            URL url = tccl.getResource(resourcePath);
            if (url != null) {
                return classpathTextureExists(url, resourcePath)
                    ? new LegacyTextureHit(null, resourcePath, tccl, url)
                    : null;
            }
        }
        if (own != null && own != tccl) {
            URL url = own.getResource(resourcePath);
            if (url != null) {
                return classpathTextureExists(url, resourcePath)
                    ? new LegacyTextureHit(null, resourcePath, own, url)
                    : null;
            }
        }
        if (sys != null && sys != tccl && sys != own) {
            URL url = sys.getResource(resourcePath);
            if (url != null) {
                return classpathTextureExists(url, resourcePath)
                    ? new LegacyTextureHit(null, resourcePath, sys, url)
                    : null;
            }
        }
        return null;
    }

    private static LegacyTextureHit computeExtendedLegacyVanillaFallback(
        PublishedSlots pub,
        String ns,
        String basePngPath,
        ClassLoader tccl
    ) {
        if (NS_MINECRAFT.equals(ns)) {
            return null;
        }
        boolean isBlock;
        String id;
        if (basePngPath.startsWith(PFX_TEX_BLOCKS)) {
            isBlock = true;
            id = basePngPath.substring(PFX_TEX_BLOCKS.length(), basePngPath.length() - SFX_PNG.length());
        } else if (basePngPath.startsWith(PFX_TEX_ITEMS)) {
            isBlock = false;
            id = basePngPath.substring(PFX_TEX_ITEMS.length(), basePngPath.length() - SFX_PNG.length());
        } else {
            return null;
        }
        if (id.isEmpty() || !isSafePath(id)) {
            return null;
        }
        if (isBlock) {
            String fluidKey = probeLegacyBlockFluidInVfs(pub.slots, ns, id);
            if (fluidKey != null) {
                Slot winning = findExactSlot(pub.slots, fluidKey);
                if (winning != null) {
                    return new LegacyTextureHit(winning, fluidKey, null);
                }
            }
        }
        LinkedHashSet<String> vanillaTexRefs = new LinkedHashSet<String>();
        LinkedHashSet<String> vanillaModelRefs = new LinkedHashSet<String>();
        collectLegacyVanillaCandidates(pub, ns, id, isBlock, vanillaTexRefs, vanillaModelRefs);
        for (String sub : vanillaTexRefs) {
            String rel17 = mapModernVanillaTextureTo17(sub);
            if (rel17 != null) {
                LegacyTextureHit hit = resolveLegacyVanillaTextureRel(pub.slots, rel17, tccl);
                if (hit != null) {
                    return hit;
                }
            }
        }
        for (String sub : vanillaModelRefs) {
            String rel17 = mapModernVanillaModelTo17Texture(sub);
            if (rel17 != null) {
                LegacyTextureHit hit = resolveLegacyVanillaTextureRel(pub.slots, rel17, tccl);
                if (hit != null) {
                    return hit;
                }
            }
        }
        if (!isBlock && id.endsWith(SFX_BUCKET) && id.length() > SFX_BUCKET.length()) {
            String stem = id.substring(0, id.length() - SFX_BUCKET.length());
            if (isSafePath(stem)) {
                String fluidKey = probeLegacyBlockFluidInVfs(pub.slots, ns, stem);
                if (fluidKey != null) {
                    Slot winning = findExactSlot(pub.slots, fluidKey);
                    if (winning != null) {
                        return new LegacyTextureHit(winning, fluidKey, null);
                    }
                }
            }
            String modBucket = findCanonicalAssetKey(pub.slots, ns, PFX_TEX_ITEM + "bucket_empty" + SFX_PNG);
            if (modBucket == null) {
                modBucket = findCanonicalAssetKey(pub.slots, ns, PFX_TEX_ITEM + "bucket" + SFX_PNG);
            }
            if (modBucket != null) {
                Slot winning = findExactSlot(pub.slots, modBucket);
                if (winning != null) {
                    return new LegacyTextureHit(winning, modBucket, null);
                }
            }
            return resolveLegacyVanillaTextureRel(pub.slots, REL17_BUCKET_EMPTY, tccl);
        }
        return null;
    }

    private static String probeLegacyBlockFluidInVfs(Slot[] snap, String ns, String id) {
        String hit = findCanonicalAssetKey(snap, ns, PFX_TEX_LIQUID + id + SFX_PNG);
        if (hit != null) {
            return hit;
        }
        hit = findCanonicalAssetKey(snap, ns, PFX_TEX_FLUID + id + SFX_PNG);
        if (hit != null) {
            return hit;
        }
        return findCanonicalAssetKey(snap, ns, PFX_TEX_BLOCK + id + "_still" + SFX_PNG);
    }

    private static void collectLegacyVanillaCandidates(
        PublishedSlots pub,
        String ns,
        String id,
        boolean isBlock,
        Set<String> vanillaTexRefs,
        Set<String> vanillaModelRefs
    ) {
        int[] budget = new int[] { MAX_LEGACY_MODEL_VISITS };
        if (isBlock) {
            collectLegacyVanillaFromModel(pub, ns, "block/" + id, 0, new HashSet<String>(), budget, vanillaTexRefs, vanillaModelRefs);
            collectLegacyVanillaFromBlockstate(pub, ns, id, budget, vanillaTexRefs, vanillaModelRefs);
            if (findCanonicalAssetKey(pub.slots, ns, PFX_MODELS + "block/" + id + SFX_JSON) != null
                || findCanonicalAssetKey(pub.slots, ns, PFX_BLOCKSTATES + id + SFX_JSON) != null) {
                collectLegacyVanillaFromModel(pub, ns, "item/" + id, 0, new HashSet<String>(), budget, vanillaTexRefs, vanillaModelRefs);
            }
        } else {
            collectLegacyVanillaFromModel(pub, ns, "item/" + id, 0, new HashSet<String>(), budget, vanillaTexRefs, vanillaModelRefs);
            collectLegacyVanillaFromModel(pub, ns, "block/" + id, 0, new HashSet<String>(), budget, vanillaTexRefs, vanillaModelRefs);
            collectLegacyVanillaFromBlockstate(pub, ns, id, budget, vanillaTexRefs, vanillaModelRefs);
        }
    }

    private static void collectLegacyVanillaFromBlockstate(
        PublishedSlots pub,
        String ns,
        String id,
        int[] budget,
        Set<String> outTex,
        Set<String> outModels
    ) {
        if (budget[0] <= 0) {
            return;
        }
        byte[] raw = lookupCanonicalAcrossSlots(pub.slots, PFX_ASSETS + ns + "/", ns + ":", PFX_BLOCKSTATES + id + SFX_JSON);
        if (raw == null || raw.length == 0) {
            return;
        }
        budget[0]--;
        JsonObj bs = parseJsonObj(raw);
        if (bs == null) {
            return;
        }
        LinkedHashSet<String> modelRefs = new LinkedHashSet<String>();
        JsonObj variants = bs.getObject("variants");
        if (variants != null) {
            for (JsonVal v : variants.fields.values()) {
                collectBlockstateModelRefs(v, modelRefs);
                if (modelRefs.size() >= MAX_LEGACY_BLOCKSTATE_MODELS) {
                    break;
                }
            }
        }
        if (modelRefs.size() < MAX_LEGACY_BLOCKSTATE_MODELS) {
            JsonArr multipart = bs.getArray("multipart");
            if (multipart != null) {
                for (int i = 0; i < multipart.items.size() && modelRefs.size() < MAX_LEGACY_BLOCKSTATE_MODELS; i++) {
                    JsonVal part = multipart.items.get(i);
                    if (part instanceof JsonObj) {
                        collectBlockstateModelRefs(((JsonObj) part).get("apply"), modelRefs);
                    }
                }
            }
        }
        for (String ref : modelRefs) {
            if (budget[0] <= 0) {
                break;
            }
            int colon = ref.indexOf(':');
            String rNs = colon < 0 ? NS_MINECRAFT : ref.substring(0, colon);
            String rSub = colon < 0 ? ref : ref.substring(colon + 1);
            collectLegacyVanillaFromModel(pub, rNs, rSub, 0, new HashSet<String>(), budget, outTex, outModels);
        }
    }

    private static void collectLegacyVanillaFromModel(
        PublishedSlots pub,
        String ns,
        String modelSub,
        int depth,
        Set<String> visiting,
        int[] budget,
        Set<String> outTex,
        Set<String> outModels
    ) {
        if (depth > MAX_LEGACY_MODEL_DEPTH || budget[0] <= 0 || !isSafeNamespace(ns) || !isSafePath(modelSub)) {
            return;
        }
        if (NS_MINECRAFT.equals(ns)) {
            byte[] mcRaw = lookupCanonicalAcrossSlots(pub.slots, PFX_ASSETS + ns + "/", ns + ":", PFX_MODELS + modelSub + SFX_JSON);
            if (mcRaw == null || mcRaw.length == 0) {
                outModels.add(modelSub);
                return;
            }
        }
        String modelPath = PFX_MODELS + modelSub + SFX_JSON;
        byte[] raw = lookupCanonicalAcrossSlots(pub.slots, PFX_ASSETS + ns + "/", ns + ":", modelPath);
        if ((raw == null || raw.length == 0) && !modelSub.startsWith("marrow_fallback/")) {
            modelPath = PFX_MODELS_FALLBACK + modelSub + SFX_JSON;
            raw = lookupCanonicalAcrossSlots(pub.slots, PFX_ASSETS + ns + "/", ns + ":", modelPath);
        }
        if (raw == null || raw.length == 0) {
            return;
        }
        String visitKey = ns + ":" + modelPath;
        if (!visiting.add(visitKey)) {
            return;
        }
        try {
            budget[0]--;
            byte[] effective = maybeNormalizeClientModel(pub, HostAbi.MC_1_7_10, ns, modelPath, raw);
            JsonObj obj = parseJsonObj(effective);
            if (obj == null && effective != raw) {
                obj = parseJsonObj(raw);
            }
            if (obj == null) {
                return;
            }
            LinkedHashMap<String, String> merged = new LinkedHashMap<String, String>();
            List<LegacyModelNode> chain = new ArrayList<LegacyModelNode>(MAX_LEGACY_MODEL_DEPTH + 1);
            collectLegacyParentChain(pub, obj, depth, visiting, budget, chain, merged);
            for (int i = 0; i < LEGACY_TEXTURE_PRIORITY.length; i++) {
                addVanillaTexCandidate(resolveConcreteTexture(merged, LEGACY_TEXTURE_PRIORITY[i], MAX_LEGACY_MODEL_DEPTH), outTex);
            }
            for (String key : merged.keySet()) {
                addVanillaTexCandidate(resolveConcreteTexture(merged, key, MAX_LEGACY_MODEL_DEPTH), outTex);
            }
            for (int i = chain.size() - 1; i >= 0; i--) {
                JsonObj nodeObj = chain.get(i).obj;
                String parent = nodeObj.getString("parent");
                String vSub = vanillaSubPath(parent);
                if (vSub != null && isSafePath(vSub)) {
                    outModels.add(vSub);
                }
            }
        } finally {
            visiting.remove(visitKey);
        }
    }

    private static void addVanillaTexCandidate(String ref, Set<String> outTex) {
        String sub = vanillaSubPath(ref);
        if (sub != null && isSafePath(sub)) {
            outTex.add(sub);
        }
    }

    private static String mapModernVanillaTextureTo17(String sub) {
        if (sub == null || sub.isEmpty() || !isSafePath(sub)) {
            return null;
        }
        if ("item/bucket".equals(sub)) {
            return REL17_BUCKET_EMPTY;
        }
        if (sub.startsWith(PFX_SPRITE_BLOCK)) {
            String stem = sub.substring(PFX_SPRITE_BLOCK.length());
            String mapped = mapModernVanillaBlockTo17IconName(stem);
            return PFX_TEX_BLOCKS + (mapped != null ? mapped : stem) + SFX_PNG;
        }
        if (sub.startsWith(PFX_SPRITE_ITEM)) {
            return PFX_TEX_ITEMS + sub.substring(PFX_SPRITE_ITEM.length()) + SFX_PNG;
        }
        return PFX_TEXTURES + sub + SFX_PNG;
    }

    private static String mapModernVanillaTextureTo17BlockIconName(String sub) {
        if (sub == null || !sub.startsWith(PFX_SPRITE_BLOCK)) {
            return null;
        }
        return mapModernVanillaBlockTo17IconName(sub.substring(PFX_SPRITE_BLOCK.length()));
    }

    private static String mapModernVanillaModelTo17BlockIconName(String sub) {
        if (sub == null || sub.isEmpty()) {
            return null;
        }
        if ("block/skull".equals(sub) || "item/template_skull".equals(sub)) {
            return "soul_sand";
        }
        if (sub.startsWith("block/fire_")) {
            return sub.endsWith("1") ? "fire_layer_1" : "fire_layer_0";
        }
        if (sub.startsWith(PFX_SPRITE_BLOCK)) {
            return mapModernVanillaBlockTo17IconName(sub.substring(PFX_SPRITE_BLOCK.length()));
        }
        return null;
    }

    private static String mapModernVanillaModelTo17Texture(String sub) {
        String icon = mapModernVanillaModelTo17BlockIconName(sub);
        return icon != null ? (PFX_TEX_BLOCKS + icon + SFX_PNG) : null;
    }

    private static String mapModernVanillaBlockTo17IconName(String stem) {
        if (stem == null || stem.isEmpty() || !isSafePath(stem)) {
            return null;
        }
        String direct = LEGACY_VANILLA_BLOCK_ICONS.get(stem);
        if (direct != null) {
            return direct;
        }
        String dyed = mapDyedVanillaBlockTo17IconName(stem);
        if (dyed != null) {
            return dyed;
        }
        for (int i = 0; i < LEGACY_TRAPDOOR_SUFFIXES.length; i++) {
            String sfx = LEGACY_TRAPDOOR_SUFFIXES[i];
            if (stem.length() > sfx.length() && stem.endsWith(sfx)) {
                String base = stem.substring(0, stem.length() - sfx.length());
                if ("iron".equals(base)) {
                    return "iron_block";
                }
                if (LEGACY_VANILLA_WOOD_PLANKS.containsKey(base)) {
                    return "trapdoor";
                }
                return null;
            }
        }
        for (int i = 0; i < LEGACY_SHAPE_SUFFIXES.length; i++) {
            String sfx = LEGACY_SHAPE_SUFFIXES[i];
            if (stem.length() > sfx.length() && stem.endsWith(sfx)) {
                String base = stem.substring(0, stem.length() - sfx.length());
                String planks = LEGACY_VANILLA_WOOD_PLANKS.get(base);
                if (planks != null) {
                    return planks;
                }
                String baseIcon = LEGACY_VANILLA_BLOCK_ICONS.get(base);
                if (baseIcon != null) {
                    return baseIcon;
                }
                return mapDyedVanillaBlockTo17IconName(base);
            }
        }
        return null;
    }

    private static String mapDyedVanillaBlockTo17IconName(String stem) {
        for (int i = 0; i < CANONICAL_DYE_PREFIXES.length; i++) {
            String dye = CANONICAL_DYE_PREFIXES[i];
            int pfxLen = dye.length();
            if (stem.length() > pfxLen + 1 && stem.startsWith(dye) && stem.charAt(pfxLen) == '_') {
                String tail = stem.substring(pfxLen + 1);
                String dye17 = "light_gray".equals(dye) ? "silver" : dye;
                if ("wool".equals(tail)) {
                    return "wool_colored_" + dye17;
                }
                if ("stained_glass".equals(tail)) {
                    return "glass_" + dye17;
                }
                if ("terracotta".equals(tail) || "concrete".equals(tail)) {
                    return "hardened_clay_stained_" + dye17;
                }
                return null;
            }
        }
        return null;
    }

    private static Map<String, String> buildLegacyVanillaWoodPlanks() {
        Map<String, String> m = new HashMap<String, String>();
        m.put("oak", "planks_oak");
        m.put("spruce", "planks_spruce");
        m.put("birch", "planks_birch");
        m.put("jungle", "planks_jungle");
        m.put("acacia", "planks_acacia");
        m.put("dark_oak", "planks_big_oak");
        m.put("mangrove", "planks_acacia");
        m.put("cherry", "planks_jungle");
        m.put("bamboo", "planks_birch");
        m.put("crimson", "planks_big_oak");
        m.put("warped", "planks_spruce");
        m.put("pale_oak", "planks_birch");
        return Collections.unmodifiableMap(m);
    }

    private static Map<String, String> buildLegacyVanillaBlockIcons() {
        Map<String, String> m = new HashMap<String, String>();
        m.put("oak_planks", "planks_oak");
        m.put("spruce_planks", "planks_spruce");
        m.put("birch_planks", "planks_birch");
        m.put("jungle_planks", "planks_jungle");
        m.put("acacia_planks", "planks_acacia");
        m.put("dark_oak_planks", "planks_big_oak");
        m.put("mangrove_planks", "planks_acacia");
        m.put("cherry_planks", "planks_jungle");
        m.put("bamboo_planks", "planks_birch");
        m.put("crimson_planks", "planks_big_oak");
        m.put("warped_planks", "planks_spruce");
        m.put("pale_oak_planks", "planks_birch");
        m.put("bamboo_mosaic", "planks_birch");
        String[][] woodRenames = {
            { "oak", "oak" }, { "spruce", "spruce" }, { "birch", "birch" },
            { "jungle", "jungle" }, { "acacia", "acacia" }, { "dark_oak", "big_oak" }
        };
        for (int i = 0; i < woodRenames.length; i++) {
            m.put(woodRenames[i][0] + "_log", "log_" + woodRenames[i][1]);
            m.put(woodRenames[i][0] + "_log_top", "log_" + woodRenames[i][1] + "_top");
            m.put(woodRenames[i][0] + "_leaves", "leaves_" + woodRenames[i][1]);
        }
        m.put("stone", "stone");
        m.put("smooth_stone", "stone_slab_top");
        m.put("stone_slab", "stone_slab_top");
        m.put("stone_slab_top", "stone_slab_top");
        m.put("smooth_stone_slab", "stone_slab_top");
        m.put("smooth_stone_slab_top", "stone_slab_top");
        m.put("petrified_oak_slab", "planks_oak");
        m.put("petrified_oak_slab_top", "planks_oak");
        m.put("cobblestone", "cobblestone");
        m.put("mossy_cobblestone", "cobblestone_mossy");
        m.put("stone_bricks", "stonebrick");
        m.put("stone_brick", "stonebrick");
        m.put("mossy_stone_bricks", "stonebrick_mossy");
        m.put("mossy_stone_brick", "stonebrick_mossy");
        m.put("cracked_stone_bricks", "stonebrick_cracked");
        m.put("chiseled_stone_bricks", "stonebrick_carved");
        m.put("bricks", "brick");
        m.put("brick", "brick");
        m.put("nether_bricks", "nether_brick");
        m.put("nether_brick", "nether_brick");
        m.put("red_nether_bricks", "nether_brick");
        m.put("red_nether_brick", "nether_brick");
        m.put("end_stone", "end_stone");
        m.put("end_stone_bricks", "end_stone");
        m.put("end_stone_brick", "end_stone");
        m.put("sandstone", "sandstone_normal");
        m.put("smooth_sandstone", "sandstone_top");
        m.put("cut_sandstone", "sandstone_smooth");
        m.put("chiseled_sandstone", "sandstone_carved");
        m.put("red_sandstone", "red_sand");
        m.put("smooth_red_sandstone", "red_sand");
        m.put("cut_red_sandstone", "red_sand");
        m.put("quartz_block", "quartz_block_side");
        m.put("quartz", "quartz_block_side");
        m.put("smooth_quartz", "quartz_block_bottom");
        m.put("granite", "stone");
        m.put("polished_granite", "stone");
        m.put("diorite", "stone");
        m.put("polished_diorite", "stone");
        m.put("andesite", "stone");
        m.put("polished_andesite", "stone");
        m.put("blackstone", "stone");
        m.put("polished_blackstone", "stone");
        m.put("polished_blackstone_bricks", "stone");
        m.put("polished_blackstone_brick", "stone");
        m.put("cracked_polished_blackstone_bricks", "stone");
        m.put("chiseled_polished_blackstone", "stone");
        m.put("deepslate", "stone");
        m.put("cobbled_deepslate", "cobblestone");
        m.put("polished_deepslate", "stone");
        m.put("deepslate_bricks", "stone");
        m.put("deepslate_brick", "stone");
        m.put("deepslate_tiles", "stone");
        m.put("deepslate_tile", "stone");
        m.put("tuff", "stone");
        m.put("polished_tuff", "stone");
        m.put("tuff_bricks", "stone");
        m.put("tuff_brick", "stone");
        m.put("basalt", "stone");
        m.put("smooth_basalt", "stone");
        m.put("polished_basalt", "stone");
        m.put("bedrock", "bedrock");
        m.put("obsidian", "obsidian");
        m.put("crying_obsidian", "obsidian");
        m.put("netherrack", "netherrack");
        m.put("soul_sand", "soul_sand");
        m.put("soul_soil", "soul_sand");
        m.put("glowstone", "glowstone");
        m.put("gravel", "gravel");
        m.put("sand", "sand");
        m.put("red_sand", "red_sand");
        m.put("dirt", "dirt");
        m.put("coarse_dirt", "dirt");
        m.put("rooted_dirt", "dirt");
        m.put("grass_block", "grass_top");
        m.put("grass_block_top", "grass_top");
        m.put("grass_block_side", "grass_side");
        m.put("mycelium", "mycelium_top");
        m.put("podzol", "dirt_podzol_top");
        m.put("clay", "clay");
        m.put("snow", "snow");
        m.put("snow_block", "snow");
        m.put("ice", "ice");
        m.put("packed_ice", "ice_packed");
        m.put("blue_ice", "ice_packed");
        m.put("sponge", "sponge");
        m.put("glass", "glass");
        m.put("terracotta", "hardened_clay");
        m.put("iron_block", "iron_block");
        m.put("gold_block", "gold_block");
        m.put("diamond_block", "diamond_block");
        m.put("emerald_block", "emerald_block");
        m.put("lapis_block", "lapis_block");
        m.put("redstone_block", "redstone_block");
        m.put("coal_block", "coal_block");
        m.put("netherite_block", "coal_block");
        m.put("iron_bars", "iron_bars");
        m.put("bookshelf", "bookshelf");
        m.put("crafting_table", "crafting_table_front");
        m.put("furnace", "furnace_front_off");
        m.put("furnace_on", "furnace_front_on");
        m.put("lever", "lever");
        m.put("lever_on", "lever");
        m.put("torch", "torch_on");
        m.put("wall_torch", "torch_on");
        m.put("redstone_torch", "redstone_torch_on");
        m.put("redstone_torch_off", "redstone_torch_off");
        m.put("redstone_lamp", "redstone_lamp_off");
        m.put("redstone_lamp_on", "redstone_lamp_on");
        m.put("anvil", "anvil_base");
        m.put("hopper", "hopper_outside");
        m.put("beacon", "beacon");
        m.put("piston", "piston_side");
        m.put("sticky_piston", "piston_top_sticky");
        m.put("tnt", "tnt_side");
        m.put("ladder", "ladder");
        m.put("cobweb", "web");
        m.put("note_block", "noteblock");
        m.put("jukebox", "jukebox_side");
        m.put("chest", "planks_oak");
        m.put("ender_chest", "obsidian");
        m.put("spawner", "mob_spawner");
        m.put("enchanting_table", "enchanting_table_top");
        m.put("end_portal_frame", "endframe_top");
        m.put("cauldron", "cauldron_side");
        m.put("brewing_stand", "brewing_stand");
        m.put("hay_block", "hay_block_side");
        m.put("pumpkin", "pumpkin_face_off");
        m.put("carved_pumpkin", "pumpkin_face_off");
        m.put("jack_o_lantern", "pumpkin_face_on");
        m.put("melon", "melon_side");
        m.put("oak_door", "door_wood_lower");
        m.put("iron_door", "door_iron_lower");
        m.put("heavy_weighted_pressure_plate", "iron_block");
        m.put("heavy_weighted_pressure_plate_down", "iron_block");
        m.put("light_weighted_pressure_plate", "gold_block");
        m.put("light_weighted_pressure_plate_down", "gold_block");
        m.put("fire_0", "fire_layer_0");
        m.put("fire_1", "fire_layer_1");
        m.put("water", "water_still");
        m.put("water_still", "water_still");
        m.put("water_flow", "water_flow");
        m.put("lava", "lava_still");
        m.put("lava_still", "lava_still");
        m.put("lava_flow", "lava_flow");
        m.put("skull", "soul_sand");
        m.put("skeleton_skull", "soul_sand");
        m.put("wither_skeleton_skull", "soul_sand");
        m.put("zombie_head", "soul_sand");
        m.put("player_head", "soul_sand");
        m.put("creeper_head", "soul_sand");
        return Collections.unmodifiableMap(m);
    }

    private static LegacyTextureHit resolveLegacyVanillaTextureRel(Slot[] snap, String rel17, ClassLoader tccl) {
        if (rel17 == null || !isSafePath(rel17)) {
            return null;
        }
        String clotKey = findCanonicalAssetKey(snap, NS_MINECRAFT, rel17);
        if (clotKey != null) {
            Slot winning = findExactSlot(snap, clotKey);
            if (winning != null) {
                return new LegacyTextureHit(winning, clotKey, null);
            }
        }
        String cpPath = PFX_ASSETS + NS_MINECRAFT + "/" + rel17;
        return findClasspathTexture(cpPath, tccl);
    }
    private static String computeExtendedLegacyTexture(PublishedSlots pub, String ns, String basePngPath) {
        boolean isBlock;
        String id;
        if (basePngPath.startsWith(PFX_TEX_BLOCKS)) {
            isBlock = true;
            id = basePngPath.substring(PFX_TEX_BLOCKS.length(), basePngPath.length() - SFX_PNG.length());
        } else if (basePngPath.startsWith(PFX_TEX_ITEMS)) {
            isBlock = false;
            id = basePngPath.substring(PFX_TEX_ITEMS.length(), basePngPath.length() - SFX_PNG.length());
        } else {
            return null;
        }
        if (id.isEmpty() || !isSafePath(id)) {
            return null;
        }
        int[] budget = new int[] { MAX_LEGACY_MODEL_VISITS };
        if (isBlock) {
            return resolveLegacyBlockTexture(pub, ns, id, true, budget);
        }
        // Step 1 for items: models/item/<id>.json (and marrow_fallback/item/<id>.json).
        String hit = resolveLegacyTextureFromModel(pub, ns, "item/" + id, 0, new HashSet<String>(), budget);
        if (hit != null) {
            return hit;
        }
        // Step 4: cross-folder fallback for block-items.
        String blockBasePath = PFX_TEX_BLOCKS + id + SFX_PNG;
        LegacyTextureHit directHit = findDirectOrFlatLegacyTexture(pub.slots, ns, blockBasePath);
        hit = directHit != null ? directHit.key : null;
        if (hit != null) {
            return hit;
        }
        return resolveLegacyBlockTexture(pub, ns, id, false, budget);
    }

    private static String resolveLegacyBlockTexture(
        PublishedSlots pub,
        String ns,
        String id,
        boolean allowItemModelFallback,
        int[] budget
    ) {
        // Step 1: model JSON lookup (with marrow_fallback variant and parent chain up to depth 16).
        String hit = resolveLegacyTextureFromModel(pub, ns, "block/" + id, 0, new HashSet<String>(), budget);
        if (hit != null) {
            return hit;
        }
        // Step 2: blockstate JSON lookup (variants, then multipart).
        hit = resolveLegacyTextureFromBlockstate(pub, ns, id, budget);
        if (hit != null) {
            return hit;
        }
        // Step 3: nested directory probes and 16 canonical dyed <color>_<family> prefixes.
        hit = probeLegacyNestedBlockTexture(pub.slots, ns, id);
        if (hit != null) {
            return hit;
        }
        // For blocks whose block model is empty/deferred (such as builtin/entity or nothing),
        // consult models/item/<id>.json when a block model entry exists.
        if (allowItemModelFallback
            && (findCanonicalAssetKey(pub.slots, ns, PFX_MODELS + "block/" + id + SFX_JSON) != null
                || findCanonicalAssetKey(pub.slots, ns, PFX_BLOCKSTATES + id + SFX_JSON) != null)) {
            return resolveLegacyTextureFromModel(pub, ns, "item/" + id, 0, new HashSet<String>(), budget);
        }
        return null;
    }

    private static String resolveLegacyTextureFromBlockstate(
        PublishedSlots pub,
        String ns,
        String id,
        int[] budget
    ) {
        if (budget[0] <= 0) {
            return null;
        }
        byte[] raw = lookupCanonicalAcrossSlots(
            pub.slots,
            PFX_ASSETS + ns + "/",
            ns + ":",
            PFX_BLOCKSTATES + id + SFX_JSON
        );
        if (raw == null || raw.length == 0) {
            return null;
        }
        budget[0]--;
        JsonObj bs = parseJsonObj(raw);
        if (bs == null) {
            return null;
        }
        LinkedHashSet<String> modelRefs = new LinkedHashSet<String>();
        JsonObj variants = bs.getObject("variants");
        if (variants != null) {
            for (JsonVal v : variants.fields.values()) {
                collectBlockstateModelRefs(v, modelRefs);
                if (modelRefs.size() >= MAX_LEGACY_BLOCKSTATE_MODELS) {
                    break;
                }
            }
        }
        if (modelRefs.size() < MAX_LEGACY_BLOCKSTATE_MODELS) {
            JsonArr multipart = bs.getArray("multipart");
            if (multipart != null) {
                for (int i = 0; i < multipart.items.size() && modelRefs.size() < MAX_LEGACY_BLOCKSTATE_MODELS; i++) {
                    JsonVal part = multipart.items.get(i);
                    if (part instanceof JsonObj) {
                        collectBlockstateModelRefs(((JsonObj) part).get("apply"), modelRefs);
                    }
                }
            }
        }
        for (String ref : modelRefs) {
            if (budget[0] <= 0) {
                break;
            }
            String hit = resolveLegacyTextureFromModelRef(pub, ref, 0, new HashSet<String>(), budget);
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    private static void collectBlockstateModelRefs(JsonVal val, Set<String> out) {
        if (val == null || out.size() >= MAX_LEGACY_BLOCKSTATE_MODELS) {
            return;
        }
        if (val instanceof JsonObj) {
            String model = ((JsonObj) val).getString("model");
            if (model != null && !model.isEmpty()) {
                out.add(model);
            }
        } else if (val instanceof JsonArr) {
            JsonArr arr = (JsonArr) val;
            for (int i = 0; i < arr.items.size() && out.size() < MAX_LEGACY_BLOCKSTATE_MODELS; i++) {
                JsonVal item = arr.items.get(i);
                if (item instanceof JsonObj) {
                    String model = ((JsonObj) item).getString("model");
                    if (model != null && !model.isEmpty()) {
                        out.add(model);
                    }
                }
            }
        }
    }

    private static String resolveLegacyTextureFromModelRef(
        PublishedSlots pub,
        String ref,
        int depth,
        Set<String> visiting,
        int[] budget
    ) {
        if (ref == null || ref.isEmpty()) {
            return null;
        }
        int colon = ref.indexOf(':');
        String ns = colon < 0 ? NS_MINECRAFT : ref.substring(0, colon);
        String sub = colon < 0 ? ref : ref.substring(colon + 1);
        return resolveLegacyTextureFromModel(pub, ns, sub, depth, visiting, budget);
    }

    private static String resolveLegacyTextureFromModel(
        PublishedSlots pub,
        String ns,
        String modelSub,
        int depth,
        Set<String> visiting,
        int[] budget
    ) {
        if (depth > MAX_LEGACY_MODEL_DEPTH || budget[0] <= 0 || !isSafeNamespace(ns) || !isSafePath(modelSub)) {
            return null;
        }
        String hit = resolveLegacyTextureFromModelPath(
            pub, ns, PFX_MODELS + modelSub + SFX_JSON, depth, visiting, budget
        );
        if (hit != null) {
            return hit;
        }
        if (!modelSub.startsWith("marrow_fallback/") && budget[0] > 0) {
            return resolveLegacyTextureFromModelPath(
                pub, ns, PFX_MODELS_FALLBACK + modelSub + SFX_JSON, depth, visiting, budget
            );
        }
        return null;
    }

    private static String resolveLegacyTextureFromModelPath(
        PublishedSlots pub,
        String ns,
        String modelPath,
        int depth,
        Set<String> visiting,
        int[] budget
    ) {
        if (depth > MAX_LEGACY_MODEL_DEPTH || budget[0] <= 0) {
            return null;
        }
        String visitKey = ns + ":" + modelPath;
        if (!visiting.add(visitKey)) {
            return null;
        }
        try {
            byte[] raw = lookupCanonicalAcrossSlots(pub.slots, PFX_ASSETS + ns + "/", ns + ":", modelPath);
            if (raw == null || raw.length == 0) {
                return null;
            }
            budget[0]--;
            byte[] effective = maybeNormalizeClientModel(pub, HostAbi.MC_1_7_10, ns, modelPath, raw);
            JsonObj parsed = parseJsonObj(effective);
            if (parsed != null) {
                String hit = resolveLegacyTextureFromModelObj(pub, parsed, depth, visiting, budget);
                if (hit != null) {
                    return hit;
                }
            }
            if (effective != raw && budget[0] > 0) {
                JsonObj rawParsed = parseJsonObj(raw);
                if (rawParsed != null) {
                    return resolveLegacyTextureFromModelObj(pub, rawParsed, depth, visiting, budget);
                }
            }
            return null;
        } finally {
            visiting.remove(visitKey);
        }
    }

    private static JsonObj parseJsonObj(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        String text = decodeStrictUtf8(bytes);
        if (text == null) {
            return null;
        }
        JsonVal val = new StrictJsonParser(text, MAX_MODEL_JSON_DEPTH).parse();
        return val instanceof JsonObj ? (JsonObj) val : null;
    }

    private static final class LegacyModelNode {
        final JsonObj obj;
        final int depth;

        LegacyModelNode(JsonObj obj, int depth) {
            this.obj = obj;
            this.depth = depth;
        }
    }

    private static String resolveLegacyTextureFromModelObj(
        PublishedSlots pub,
        JsonObj root,
        int depth,
        Set<String> visiting,
        int[] budget
    ) {
        List<LegacyModelNode> chain = new ArrayList<LegacyModelNode>(MAX_LEGACY_MODEL_DEPTH + 1);
        LinkedHashMap<String, String> mergedTex = new LinkedHashMap<String, String>();
        collectLegacyParentChain(pub, root, depth, visiting, budget, chain, mergedTex);
        String hit = pickBestLegacyTexture(pub.slots, mergedTex);
        if (hit != null) {
            return hit;
        }
        for (int i = chain.size() - 1; i >= 0 && budget[0] > 0; i--) {
            LegacyModelNode node = chain.get(i);
            if (node.depth >= MAX_LEGACY_MODEL_DEPTH) {
                continue;
            }
            hit = resolveLegacyTextureFromSubModels(pub, node.obj, node.depth + 1, visiting, budget);
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    private static void collectLegacyParentChain(
        PublishedSlots pub,
        JsonObj obj,
        int depth,
        Set<String> visiting,
        int[] budget,
        List<LegacyModelNode> chain,
        LinkedHashMap<String, String> mergedTex
    ) {
        String parent = obj.getString("parent");
        if (parent != null && !parent.isEmpty() && depth < MAX_LEGACY_MODEL_DEPTH && budget[0] > 0) {
            int colon = parent.indexOf(':');
            String pNs = colon < 0 ? NS_MINECRAFT : parent.substring(0, colon);
            String pSub = colon < 0 ? parent : parent.substring(colon + 1);
            if (isSafeNamespace(pNs) && isSafePath(pSub)) {
                String pPath = PFX_MODELS + pSub + SFX_JSON;
                byte[] pRaw = lookupCanonicalAcrossSlots(pub.slots, PFX_ASSETS + pNs + "/", pNs + ":", pPath);
                if ((pRaw == null || pRaw.length == 0) && !pSub.startsWith("marrow_fallback/")) {
                    pPath = PFX_MODELS_FALLBACK + pSub + SFX_JSON;
                    pRaw = lookupCanonicalAcrossSlots(pub.slots, PFX_ASSETS + pNs + "/", pNs + ":", pPath);
                }
                if (pRaw != null && pRaw.length > 0) {
                    String visitKey = pNs + ":" + pPath;
                    if (visiting.add(visitKey)) {
                        try {
                            budget[0]--;
                            byte[] pEff = maybeNormalizeClientModel(pub, HostAbi.MC_1_7_10, pNs, pPath, pRaw);
                            JsonObj pObj = parseJsonObj(pEff);
                            if (pObj == null && pEff != pRaw) {
                                pObj = parseJsonObj(pRaw);
                            }
                            if (pObj != null) {
                                collectLegacyParentChain(pub, pObj, depth + 1, visiting, budget, chain, mergedTex);
                            }
                        } finally {
                            visiting.remove(visitKey);
                        }
                    }
                }
            }
        }
        JsonObj texObj = obj.getObject("textures");
        if (texObj != null) {
            mergedTex.putAll(extractTextures(texObj));
        }
        chain.add(new LegacyModelNode(obj, depth));
    }

    private static String resolveLegacyTextureFromSubModels(
        PublishedSlots pub,
        JsonObj obj,
        int nextDepth,
        Set<String> visiting,
        int[] budget
    ) {
        if (nextDepth > MAX_LEGACY_MODEL_DEPTH || budget[0] <= 0) {
            return null;
        }
        JsonObj children = obj.getObject("children");
        if (children != null) {
            for (JsonVal v : children.fields.values()) {
                if (budget[0] <= 0) {
                    return null;
                }
                if (v instanceof JsonObj) {
                    String hit = resolveLegacyTextureFromModelObj(pub, (JsonObj) v, nextDepth, visiting, budget);
                    if (hit != null) {
                        return hit;
                    }
                }
            }
        }
        String[] branchKeys = { "else", "model", "if" };
        for (int i = 0; i < branchKeys.length && budget[0] > 0; i++) {
            JsonVal v = obj.get(branchKeys[i]);
            if (v instanceof JsonObj) {
                String hit = resolveLegacyTextureFromModelObj(pub, (JsonObj) v, nextDepth, visiting, budget);
                if (hit != null) {
                    return hit;
                }
            } else if (v instanceof JsonStr) {
                String hit = resolveLegacyTextureFromModelRef(pub, ((JsonStr) v).value, nextDepth, visiting, budget);
                if (hit != null) {
                    return hit;
                }
            }
        }
        JsonObj perspectives = obj.getObject("perspectives");
        if (perspectives != null && budget[0] > 0) {
            JsonObj gui = perspectives.getObject("gui");
            if (gui != null) {
                String hit = resolveLegacyTextureFromModelObj(pub, gui, nextDepth, visiting, budget);
                if (hit != null) {
                    return hit;
                }
            }
            for (Map.Entry<String, JsonVal> e : perspectives.fields.entrySet()) {
                if (budget[0] <= 0) {
                    return null;
                }
                if (!"gui".equals(e.getKey()) && e.getValue() instanceof JsonObj) {
                    String hit = resolveLegacyTextureFromModelObj(pub, (JsonObj) e.getValue(), nextDepth, visiting, budget);
                    if (hit != null) {
                        return hit;
                    }
                }
            }
        }
        JsonArr overrides = obj.getArray("overrides");
        if (overrides != null) {
            for (int i = 0; i < overrides.items.size() && budget[0] > 0; i++) {
                JsonVal v = overrides.items.get(i);
                if (v instanceof JsonObj) {
                    String modelRef = ((JsonObj) v).getString("model");
                    if (modelRef != null && !modelRef.isEmpty()) {
                        String hit = resolveLegacyTextureFromModelRef(pub, modelRef, nextDepth, visiting, budget);
                        if (hit != null) {
                            return hit;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static String pickBestLegacyTexture(Slot[] snap, Map<String, String> mergedTex) {
        if (mergedTex.isEmpty()) {
            return null;
        }
        for (int i = 0; i < LEGACY_TEXTURE_PRIORITY.length; i++) {
            String ref = resolveConcreteTexture(mergedTex, LEGACY_TEXTURE_PRIORITY[i], MAX_LEGACY_MODEL_DEPTH);
            String hit = resolveTextureRefInVfs(snap, ref);
            if (hit != null) {
                return hit;
            }
        }
        for (String key : mergedTex.keySet()) {
            String ref = resolveConcreteTexture(mergedTex, key, MAX_LEGACY_MODEL_DEPTH);
            String hit = resolveTextureRefInVfs(snap, ref);
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    private static String resolveTextureRefInVfs(Slot[] snap, String ref) {
        if (ref == null || ref.isEmpty()) {
            return null;
        }
        int colon = ref.indexOf(':');
        String ns = colon < 0 ? NS_MINECRAFT : ref.substring(0, colon);
        String sub = colon < 0 ? ref : ref.substring(colon + 1);
        if (!isSafeNamespace(ns) || !isSafePath(sub)) {
            return null;
        }
        return findCanonicalAssetKey(snap, ns, PFX_TEXTURES + sub + SFX_PNG);
    }

    private static String probeLegacyNestedBlockTexture(Slot[] snap, String ns, String id) {
        String basePrefix = PFX_TEX_BLOCK + id + "/";
        for (int i = 0; i < LEGACY_NESTED_BLOCK_PROBES.length; i++) {
            String hit = findCanonicalAssetKey(snap, ns, basePrefix + LEGACY_NESTED_BLOCK_PROBES[i] + SFX_PNG);
            if (hit != null) {
                return hit;
            }
        }
        for (int i = 0; i < CANONICAL_DYE_PREFIXES.length; i++) {
            String dye = CANONICAL_DYE_PREFIXES[i];
            int pfxLen = dye.length();
            if (id.length() > pfxLen + 1 && id.startsWith(dye) && id.charAt(pfxLen) == '_') {
                String family = id.substring(pfxLen + 1);
                if (!isSafePath(family)) {
                    break;
                }
                String famPrefix = PFX_TEX_BLOCK + family + "/";
                String hit = findCanonicalAssetKey(snap, ns, famPrefix + dye + SFX_PNG);
                if (hit != null) {
                    return hit;
                }
                for (int j = 0; j < LEGACY_DYED_FAMILY_FALLBACKS.length; j++) {
                    hit = findCanonicalAssetKey(snap, ns, famPrefix + LEGACY_DYED_FAMILY_FALLBACKS[j] + SFX_PNG);
                    if (hit != null) {
                        return hit;
                    }
                }
                break;
            }
        }
        return null;
    }

    private static String findCanonicalAssetKey(Slot[] snap, String ns, String rel) {
        String dirKey = PFX_ASSETS + ns + "/" + rel;
        byte[] dirUtf8 = utf8(dirKey);
        long dirHash = Xxh64.hash(dirUtf8, 0, dirUtf8.length, 0L);
        String colonKey = ns + ":" + rel;
        byte[] colonUtf8 = utf8(colonKey);
        long colonHash = Xxh64.hash(colonUtf8, 0, colonUtf8.length, 0L);
        for (int i = 0; i < MAX_SLOTS; i++) {
            Slot s = snap[i];
            if (s == null || s.count == 0) {
                continue;
            }
            if (s.contains(dirUtf8, dirHash)) {
                return dirKey;
            }
            if (s.contains(colonUtf8, colonHash)) {
                return colonKey;
            }
        }
        return null;
    }

    private static boolean containsCanonicalAcrossSlots(
        Slot[] snap,
        String dirPrefix,
        String colonPrefix,
        String rel
    ) {
        byte[] dirUtf8 = utf8(dirPrefix + rel);
        long dirHash = Xxh64.hash(dirUtf8, 0, dirUtf8.length, 0L);
        byte[] colonUtf8 = null;
        long colonHash = 0L;
        if (colonPrefix != null) {
            colonUtf8 = utf8(colonPrefix + rel);
            colonHash = Xxh64.hash(colonUtf8, 0, colonUtf8.length, 0L);
        }
        for (int i = 0; i < MAX_SLOTS; i++) {
            Slot s = snap[i];
            if (s == null || s.count == 0) {
                continue;
            }
            if (s.contains(dirUtf8, dirHash)) {
                return true;
            }
            if (colonUtf8 != null && s.contains(colonUtf8, colonHash)) {
                return true;
            }
        }
        return false;
    }


    private static byte[] maybeTransformClientAsset(
        PublishedSlots pub,
        int mcVersion,
        String namespace,
        String path,
        byte[] raw
    ) {
        if (mcVersion == HostAbi.MC_1_7_10 && PATH_SOUNDS_JSON.equals(path)) {
            return maybeFilterLegacySoundsJson(pub, namespace, raw);
        }
        if (mcVersion >= HostAbi.MC_26_4_1
            && path.startsWith(PFX_BLOCKSTATES)
            && path.endsWith(SFX_JSON)) {
            return maybeAdaptBlockstate(pub, namespace, path, raw);
        }
        if (mcVersion >= HostAbi.MC_26_4_1 && path.endsWith(SFX_PNG_MCMETA)) {
            return dropEmptyAnimationFramesFor264(raw);
        }
        return maybeNormalizeClientModel(pub, mcVersion, namespace, path, raw);
    }

    /** An empty {@code frames} list aborts resource loading on 26.4+; without it every frame plays. */
    private static byte[] dropEmptyAnimationFramesFor264(byte[] raw) {
        if (raw == null || !containsAscii(raw, "\"frames\"")) {
            return raw;
        }
        JsonObj root = parseJsonObj(raw);
        JsonObj animation = root != null ? root.getObject("animation") : null;
        JsonArr frames = animation != null ? animation.getArray("frames") : null;
        if (frames == null || !frames.items.isEmpty()) {
            return raw;
        }
        animation.fields.remove("frames");
        return serializeJson(root);
    }

    private static final Set<String> PROP_BOOL = Set.of("false", "true");
    private static final Set<String> PROP_FACING_4 = Set.of("north", "south", "west", "east");
    private static final Set<String> PROP_FACING_6 = Set.of("down", "up", "north", "south", "west", "east");
    private static final Set<String> PROP_AXIS = Set.of("x", "y", "z");
    private static final Set<String> PROP_TIER = Set.of("0", "1", "2", "3");
    private static final Set<String> PROP_HALF_TB = Set.of("top", "bottom");
    private static final Set<String> PROP_HALF_UL = Set.of("upper", "lower");
    private static final Set<String> PROP_STAIR_SHAPE = Set.of(
        "straight", "inner_left", "inner_right", "outer_left", "outer_right"
    );
    private static final Set<String> PROP_SLAB_TYPE = Set.of("top", "bottom", "double");
    private static final Set<String> PROP_WALL_SIDE = Set.of("none", "low", "tall");
    private static final Set<String> PROP_HINGE = Set.of("left", "right");
    private static final Set<String> PROP_ATTACH_FACE = Set.of("floor", "wall", "ceiling");

    private static final JsonObj WHEN_TRUE = new JsonObj();
    private static final JsonObj WHEN_FALSE = new JsonObj();

    /**
     * Projects a {@code blockstates/<id>.json} payload's {@code variants} and {@code multipart}
     * selectors down to the properties actually registered by the matching {@code MCNT}
     * {@link McntDefs.BlockDef}, selecting the highest-preference default variant (preferring
     * {@code north}, {@code false}, and {@code default}) when extra properties are dropped.
     */
    private static byte[] maybeAdaptBlockstate(
        PublishedSlots pub,
        String namespace,
        String path,
        byte[] raw
    ) {
        if (raw == null || raw.length == 0 || path.length() <= PFX_BLOCKSTATES.length() + SFX_JSON.length()) {
            return raw;
        }
        String blockId = namespace + ":" + path.substring(PFX_BLOCKSTATES.length(), path.length() - SFX_JSON.length());
        McntDefs.BlockDef bd = findContentBlockDef(pub.slots, blockId);
        if (bd == null) {
            return raw;
        }
        ConcurrentHashMap<String, byte[]> cache = pub.blockstateCache;
        byte[] cached = cache.get(blockId);
        if (cached != null) {
            return cached == MODEL_UNMODIFIED ? raw : cached.clone();
        }
        byte[] adapted = adaptBlockstateForDef(raw, bd);
        if (cache.size() < MAX_MODEL_CACHE_ENTRIES) {
            cache.putIfAbsent(blockId, adapted != null ? adapted : MODEL_UNMODIFIED);
        }
        return adapted != null ? adapted.clone() : raw;
    }

    private static McntDefs.BlockDef findContentBlockDef(Slot[] slots, String blockId) {
        for (int i = 0; i < MAX_SLOTS; i++) {
            Slot s = slots[i];
            if (s == null || s.contentBlockDefs == null) {
                continue;
            }
            McntDefs.BlockDef bd = s.contentBlockDefs.get(blockId);
            if (bd != null) {
                return bd;
            }
        }
        return null;
    }

    private static Map<String, Set<String>> allowedBlockProperties(McntDefs.BlockDef bd) {
        Map<String, Set<String>> out = new HashMap<String, Set<String>>();
        if (!bd.base().isNone()) {
            switch (bd.base().kind()) {
                case McntDefs.BLOCK_BASE_STAIRS:
                    out.put("facing", PROP_FACING_4);
                    out.put("half", PROP_HALF_TB);
                    out.put("shape", PROP_STAIR_SHAPE);
                    out.put("waterlogged", PROP_BOOL);
                    break;
                case McntDefs.BLOCK_BASE_SLAB:
                    out.put("type", PROP_SLAB_TYPE);
                    out.put("waterlogged", PROP_BOOL);
                    break;
                case McntDefs.BLOCK_BASE_WALL:
                    out.put("up", PROP_BOOL);
                    out.put("north", PROP_WALL_SIDE);
                    out.put("east", PROP_WALL_SIDE);
                    out.put("south", PROP_WALL_SIDE);
                    out.put("west", PROP_WALL_SIDE);
                    out.put("waterlogged", PROP_BOOL);
                    break;
                case McntDefs.BLOCK_BASE_FENCE:
                case McntDefs.BLOCK_BASE_PANE:
                    out.put("north", PROP_BOOL);
                    out.put("east", PROP_BOOL);
                    out.put("south", PROP_BOOL);
                    out.put("west", PROP_BOOL);
                    out.put("waterlogged", PROP_BOOL);
                    break;
                case McntDefs.BLOCK_BASE_FENCE_GATE:
                    out.put("facing", PROP_FACING_4);
                    out.put("open", PROP_BOOL);
                    out.put("powered", PROP_BOOL);
                    out.put("in_wall", PROP_BOOL);
                    break;
                case McntDefs.BLOCK_BASE_DOOR:
                    out.put("facing", PROP_FACING_4);
                    out.put("half", PROP_HALF_UL);
                    out.put("hinge", PROP_HINGE);
                    out.put("open", PROP_BOOL);
                    out.put("powered", PROP_BOOL);
                    break;
                case McntDefs.BLOCK_BASE_TRAPDOOR:
                    out.put("facing", PROP_FACING_4);
                    out.put("half", PROP_HALF_TB);
                    out.put("open", PROP_BOOL);
                    out.put("powered", PROP_BOOL);
                    out.put("waterlogged", PROP_BOOL);
                    break;
                case McntDefs.BLOCK_BASE_BUTTON:
                    out.put("face", PROP_ATTACH_FACE);
                    out.put("facing", PROP_FACING_4);
                    out.put("powered", PROP_BOOL);
                    break;
                case McntDefs.BLOCK_BASE_PRESSURE_PLATE:
                    out.put("powered", PROP_BOOL);
                    break;
                case McntDefs.BLOCK_BASE_PILLAR:
                    out.put("axis", PROP_AXIS);
                    break;
                default:
                    break;
            }
            return out;
        }
        int bits = bd.stateBits();
        if ((bits & McntDefs.STATE_FACING_6) != 0) {
            out.put("facing", PROP_FACING_6);
        } else if ((bits & McntDefs.STATE_FACING) != 0) {
            out.put("facing", PROP_FACING_4);
        }
        if ((bits & McntDefs.STATE_LIT) != 0) {
            out.put("lit", PROP_BOOL);
        }
        if ((bits & McntDefs.STATE_TIER) != 0) {
            out.put("tier", PROP_TIER);
        }
        if ((bits & McntDefs.STATE_AXIS) != 0) {
            out.put("axis", PROP_AXIS);
        }
        if ((bits & McntDefs.STATE_OPEN) != 0) {
            out.put("open", PROP_BOOL);
        }
        if ((bits & McntDefs.STATE_POWERED) != 0) {
            out.put("powered", PROP_BOOL);
        }
        if ((bits & McntDefs.STATE_WATERLOGGED) != 0) {
            out.put("waterlogged", PROP_BOOL);
        }
        if ((bits & McntDefs.STATE_ACTIVE) != 0) {
            out.put("active", PROP_BOOL);
        }
        return out;
    }

    private static byte[] adaptBlockstateForDef(byte[] raw, McntDefs.BlockDef bd) {
        String text = decodeStrictUtf8(raw);
        if (text == null) {
            return null;
        }
        JsonVal parsed = new StrictJsonParser(text, MAX_REGISTRY_JSON_DEPTH).parse();
        if (!(parsed instanceof JsonObj)) {
            return null;
        }
        JsonObj root = (JsonObj) parsed;
        Map<String, Set<String>> allowed = allowedBlockProperties(bd);
        boolean changed = false;

        JsonArr multipart = root.getArray("multipart");
        JsonObj variants = root.getObject("variants");
        if (variants != null && !variants.fields.isEmpty()) {
            JsonObj cur = variants;
            JsonObj adapted = adaptBlockstateVariants(cur, allowed);
            if (adapted != null) {
                cur = adapted;
                root.put("variants", cur);
                changed = true;
            }
            if ((multipart == null || multipart.items.isEmpty())
                && (bd.base().isNone() || bd.base().kind() == McntDefs.BLOCK_BASE_PILLAR)) {
                JsonObj expanded = expandOrientationVariants(cur, allowed);
                if (expanded != null) {
                    root.put("variants", expanded);
                    changed = true;
                }
            }
        }
        if (multipart != null && !multipart.items.isEmpty()) {
            JsonArr adapted = adaptBlockstateMultipart(multipart, allowed);
            if (adapted != null) {
                root.put("multipart", adapted);
                changed = true;
            }
        }
        return changed ? serializeJson(root) : null;
    }

    private static JsonObj adaptBlockstateVariants(JsonObj variants, Map<String, Set<String>> allowed) {
        boolean needsAdapt = false;
        for (String key : variants.fields.keySet()) {
            if (key.isEmpty()) {
                continue;
            }
            String[] parts = key.split(",", -1);
            for (int i = 0; i < parts.length; i++) {
                int eq = parts[i].indexOf('=');
                if (eq <= 0) {
                    needsAdapt = true;
                    break;
                }
                String pk = parts[i].substring(0, eq);
                String pv = parts[i].substring(eq + 1);
                Set<String> vals = allowed.get(pk);
                if (vals == null || !vals.contains(pv)) {
                    needsAdapt = true;
                    break;
                }
            }
            if (needsAdapt) {
                break;
            }
        }
        if (!needsAdapt) {
            return null;
        }
        LinkedHashMap<String, JsonVal> bestVal = new LinkedHashMap<String, JsonVal>();
        HashMap<String, Integer> bestScore = new HashMap<String, Integer>();
        JsonVal fallbackVal = null;
        int fallbackScore = Integer.MIN_VALUE;

        for (Map.Entry<String, JsonVal> e : variants.fields.entrySet()) {
            String key = e.getKey();
            JsonVal val = e.getValue();
            TreeMap<String, String> kept = new TreeMap<String, String>();
            int score = isUnrotatedVariant(val) ? 1 : 0;
            boolean invalidAllowedVal = false;
            if (!key.isEmpty()) {
                String[] parts = key.split(",", -1);
                for (int i = 0; i < parts.length; i++) {
                    int eq = parts[i].indexOf('=');
                    if (eq <= 0) {
                        continue;
                    }
                    String pk = parts[i].substring(0, eq);
                    String pv = parts[i].substring(eq + 1);
                    Set<String> vals = allowed.get(pk);
                    if (vals != null) {
                        if (vals.contains(pv)) {
                            kept.put(pk, pv);
                        } else {
                            invalidAllowedVal = true;
                        }
                    } else {
                        score += defaultPropertyValueScore(pv);
                    }
                }
            }
            if (score > fallbackScore) {
                fallbackScore = score;
                fallbackVal = val;
            }
            if (invalidAllowedVal) {
                continue;
            }
            StringBuilder kb = new StringBuilder();
            for (Map.Entry<String, String> ke : kept.entrySet()) {
                if (kb.length() > 0) {
                    kb.append(',');
                }
                kb.append(ke.getKey()).append('=').append(ke.getValue());
            }
            String projKey = kb.toString();
            Integer prev = bestScore.get(projKey);
            if (prev == null || score > prev.intValue()) {
                bestScore.put(projKey, Integer.valueOf(score));
                bestVal.put(projKey, val);
            }
        }
        JsonObj out = new JsonObj();
        if (bestVal.isEmpty()) {
            if (fallbackVal == null) {
                return null;
            }
            out.put("", fallbackVal);
            return out;
        }
        for (Map.Entry<String, JsonVal> e : bestVal.entrySet()) {
            out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    private static final String[] FACING_DIRS_4 = { "north", "east", "south", "west" };
    private static final int[] FACING_DX_4 = { 0, 0, 0, 0 };
    private static final int[] FACING_DY_4 = { 0, 90, 180, 270 };
    private static final String[] FACING_DIRS_6 = { "north", "east", "south", "west", "up", "down" };
    private static final int[] FACING_DX_6 = { 0, 0, 0, 0, 270, 90 };
    private static final int[] FACING_DY_6 = { 0, 90, 180, 270, 0, 0 };
    private static final String[] AXIS_DIRS = { "y", "z", "x" };
    private static final int[] AXIS_DX = { 0, 90, 90 };
    private static final int[] AXIS_DY = { 0, 0, 90 };

    /**
     * Expands flattened blockstate {@code variants} (such as imported single-entry {@code ""}
     * blockstates) across the block's registered {@code facing} (4-way or 6-way) or {@code axis}
     * property when no existing variant key mentions that property. Base {@code x}/{@code y}
     * rotations are composed assuming the input variant represents {@code facing=north} (or
     * {@code axis=y}), matching vanilla {@code furnace}, {@code observer}, {@code barrel}, and
     * {@code oak_log} blockstates.
     */
    private static JsonObj expandOrientationVariants(JsonObj variants, Map<String, Set<String>> allowed) {
        Set<String> facingVals = allowed.get("facing");
        String prop;
        String[] dirs;
        int[] dxs;
        int[] dys;
        if (facingVals != null && !variantsMentionProperty(variants, "facing")) {
            prop = "facing";
            if (facingVals.contains("up")) {
                dirs = FACING_DIRS_6;
                dxs = FACING_DX_6;
                dys = FACING_DY_6;
            } else {
                dirs = FACING_DIRS_4;
                dxs = FACING_DX_4;
                dys = FACING_DY_4;
            }
        } else if (facingVals == null && allowed.containsKey("axis") && !variantsMentionProperty(variants, "axis")) {
            prop = "axis";
            dirs = AXIS_DIRS;
            dxs = AXIS_DX;
            dys = AXIS_DY;
        } else {
            return null;
        }
        JsonObj out = new JsonObj();
        for (Map.Entry<String, JsonVal> e : variants.fields.entrySet()) {
            String baseKey = e.getKey();
            JsonVal baseVal = e.getValue();
            for (int i = 0; i < dirs.length; i++) {
                String k = insertVariantProperty(baseKey, prop, dirs[i]);
                JsonVal rotated = rotateVariantValue(baseVal, dxs[i], dys[i]);
                if (rotated == null) {
                    return null;
                }
                out.put(k, rotated);
            }
        }
        return out;
    }

    private static boolean variantsMentionProperty(JsonObj variants, String prop) {
        String prefix = prop + "=";
        for (String key : variants.fields.keySet()) {
            if (key.isEmpty()) {
                continue;
            }
            int start = 0;
            int len = key.length();
            while (start < len) {
                int comma = key.indexOf(',', start);
                int end = comma < 0 ? len : comma;
                if (end - start > prefix.length() && key.startsWith(prefix, start)) {
                    return true;
                }
                start = end + 1;
            }
        }
        return false;
    }

    private static String insertVariantProperty(String baseKey, String prop, String value) {
        if (baseKey.isEmpty()) {
            return prop + "=" + value;
        }
        TreeMap<String, String> sorted = new TreeMap<String, String>();
        String[] parts = baseKey.split(",", -1);
        for (int i = 0; i < parts.length; i++) {
            int eq = parts[i].indexOf('=');
            if (eq > 0) {
                sorted.put(parts[i].substring(0, eq), parts[i].substring(eq + 1));
            }
        }
        sorted.put(prop, value);
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    private static JsonVal rotateVariantValue(JsonVal val, int dx, int dy) {
        if (val instanceof JsonObj) {
            return rotateVariantObject((JsonObj) val, dx, dy);
        }
        if (val instanceof JsonArr) {
            JsonArr src = (JsonArr) val;
            JsonArr dst = new JsonArr();
            for (int i = 0; i < src.items.size(); i++) {
                JsonVal item = src.items.get(i);
                if (!(item instanceof JsonObj)) {
                    return null;
                }
                JsonObj rot = rotateVariantObject((JsonObj) item, dx, dy);
                if (rot == null) {
                    return null;
                }
                dst.add(rot);
            }
            return dst;
        }
        return null;
    }

    private static JsonObj rotateVariantObject(JsonObj src, int dx, int dy) {
        int bx = parseQuadrantDegrees(src.get("x"));
        int by = parseQuadrantDegrees(src.get("y"));
        if (bx < 0 || by < 0) {
            return null;
        }
        // Minecraft applies R_y(y) * R_x(x). When by == 180, R_x(dx) * R_y(180) = R_y(180) * R_x(-dx).
        int effDx = (by == 180 && dx != 0) ? -dx : dx;
        int nx = Math.floorMod(bx + effDx, 360);
        int ny = Math.floorMod(by + dy, 360);
        JsonObj out = new JsonObj();
        for (Map.Entry<String, JsonVal> e : src.fields.entrySet()) {
            String k = e.getKey();
            if (!"x".equals(k) && !"y".equals(k)) {
                out.put(k, e.getValue());
            }
        }
        if (nx != 0) {
            out.put("x", new JsonNum(Integer.toString(nx)));
        }
        if (ny != 0) {
            out.put("y", new JsonNum(Integer.toString(ny)));
        }
        return out;
    }

    private static int parseQuadrantDegrees(JsonVal val) {
        if (val == null) {
            return 0;
        }
        if (!(val instanceof JsonNum)) {
            return -1;
        }
        try {
            int deg = Integer.parseInt(((JsonNum) val).raw);
            int mod = Math.floorMod(deg, 360);
            return (mod % 90 == 0) ? mod : -1;
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    private static JsonArr adaptBlockstateMultipart(JsonArr multipart, Map<String, Set<String>> allowed) {
        boolean changed = false;
        JsonArr out = new JsonArr();
        JsonVal firstApply = null;
        for (int i = 0; i < multipart.items.size(); i++) {
            JsonVal item = multipart.items.get(i);
            if (!(item instanceof JsonObj)) {
                out.add(item);
                continue;
            }
            JsonObj part = (JsonObj) item;
            if (firstApply == null && part.get("apply") != null) {
                firstApply = part.get("apply");
            }
            JsonObj when = part.getObject("when");
            if (when == null) {
                out.add(part);
                continue;
            }
            boolean[] partChanged = new boolean[1];
            JsonObj simplified = simplifyMultipartWhen(when, allowed, partChanged, 0);
            if (simplified == WHEN_FALSE) {
                changed = true;
                continue;
            }
            if (simplified == WHEN_TRUE) {
                changed = true;
                JsonObj copy = new JsonObj();
                for (Map.Entry<String, JsonVal> e : part.fields.entrySet()) {
                    if (!"when".equals(e.getKey())) {
                        copy.put(e.getKey(), e.getValue());
                    }
                }
                out.add(copy);
            } else if (partChanged[0]) {
                changed = true;
                JsonObj copy = new JsonObj();
                for (Map.Entry<String, JsonVal> e : part.fields.entrySet()) {
                    copy.put(e.getKey(), "when".equals(e.getKey()) ? simplified : e.getValue());
                }
                out.add(copy);
            } else {
                out.add(part);
            }
        }
        if (!changed) {
            return null;
        }
        if (out.items.isEmpty() && firstApply != null) {
            JsonObj fallback = new JsonObj();
            fallback.put("apply", firstApply);
            out.add(fallback);
        }
        return out;
    }

    private static JsonObj simplifyMultipartWhen(
        JsonObj when,
        Map<String, Set<String>> allowed,
        boolean[] outChanged,
        int depth
    ) {
        if (depth > MAX_REGISTRY_JSON_DEPTH) {
            return when;
        }
        JsonObj out = new JsonObj();
        for (Map.Entry<String, JsonVal> e : when.fields.entrySet()) {
            String k = e.getKey();
            JsonVal v = e.getValue();
            if (("OR".equals(k) || "AND".equals(k)) && v instanceof JsonArr) {
                boolean isOr = "OR".equals(k);
                JsonArr arr = (JsonArr) v;
                JsonArr kept = new JsonArr();
                boolean shortCircuit = false;
                for (int i = 0; i < arr.items.size(); i++) {
                    JsonVal child = arr.items.get(i);
                    if (!(child instanceof JsonObj)) {
                        kept.add(child);
                        continue;
                    }
                    JsonObj sc = simplifyMultipartWhen((JsonObj) child, allowed, outChanged, depth + 1);
                    if (sc == WHEN_TRUE) {
                        outChanged[0] = true;
                        if (isOr) {
                            shortCircuit = true;
                            break;
                        }
                    } else if (sc == WHEN_FALSE) {
                        outChanged[0] = true;
                        if (!isOr) {
                            return WHEN_FALSE;
                        }
                    } else {
                        kept.add(sc);
                    }
                }
                if (shortCircuit) {
                    continue;
                }
                if (kept.items.isEmpty()) {
                    outChanged[0] = true;
                    if (isOr) {
                        return WHEN_FALSE;
                    }
                    continue;
                }
                if (kept.items.size() == 1 && when.fields.size() == 1 && kept.items.get(0) instanceof JsonObj) {
                    outChanged[0] = true;
                    return (JsonObj) kept.items.get(0);
                }
                out.put(k, kept);
                continue;
            }
            String rawVal = multipartLeafString(v);
            if (rawVal == null) {
                out.put(k, v);
                continue;
            }
            String[] alts = rawVal.split("\\|", -1);
            Set<String> allowedVals = allowed.get(k);
            if (allowedVals == null) {
                outChanged[0] = true;
                boolean matchesDefault = false;
                for (int i = 0; i < alts.length; i++) {
                    if (isDefaultMultipartValue(alts[i])) {
                        matchesDefault = true;
                        break;
                    }
                }
                if (!matchesDefault) {
                    return WHEN_FALSE;
                }
                continue;
            }
            StringBuilder keptAlts = new StringBuilder();
            int keptCount = 0;
            for (int i = 0; i < alts.length; i++) {
                if (allowedVals.contains(alts[i])) {
                    if (keptCount > 0) {
                        keptAlts.append('|');
                    }
                    keptAlts.append(alts[i]);
                    keptCount++;
                }
            }
            if (keptCount == 0) {
                outChanged[0] = true;
                return WHEN_FALSE;
            }
            if (keptCount != alts.length) {
                outChanged[0] = true;
                out.put(k, new JsonStr(keptAlts.toString()));
            } else {
                out.put(k, v);
            }
        }
        if (out.fields.isEmpty()) {
            outChanged[0] = true;
            return WHEN_TRUE;
        }
        return out;
    }

    private static String multipartLeafString(JsonVal v) {
        if (v instanceof JsonStr) {
            return ((JsonStr) v).value;
        }
        if (v instanceof JsonBool) {
            return ((JsonBool) v).value ? "true" : "false";
        }
        if (v instanceof JsonNum) {
            return ((JsonNum) v).raw;
        }
        return null;
    }

    private static int defaultPropertyValueScore(String v) {
        if ("north".equals(v) || "false".equals(v) || "default".equals(v)) {
            return 20;
        }
        if ("normal".equals(v) || "off".equals(v) || "none".equals(v) || "0".equals(v)
            || "y".equals(v) || "bottom".equals(v) || "lower".equals(v) || "wall".equals(v)
            || "left".equals(v) || "straight".equals(v) || "inactive".equals(v) || "idle".equals(v)) {
            return 10;
        }
        if ("down".equals(v) || "floor".equals(v)) {
            return 5;
        }
        return 0;
    }

    private static boolean isDefaultMultipartValue(String v) {
        return "false".equals(v) || "none".equals(v) || "off".equals(v) || "default".equals(v)
            || "normal".equals(v) || "north".equals(v) || "0".equals(v) || "y".equals(v)
            || "bottom".equals(v) || "lower".equals(v) || "inactive".equals(v);
    }

    private static boolean isUnrotatedVariant(JsonVal val) {
        if (!(val instanceof JsonObj)) {
            return false;
        }
        JsonObj o = (JsonObj) val;
        return isZeroOrAbsent(o.get("x")) && isZeroOrAbsent(o.get("y")) && isZeroOrAbsent(o.get("z"));
    }

    private static boolean isZeroOrAbsent(JsonVal v) {
        return v == null || (v instanceof JsonNum && "0".equals(((JsonNum) v).raw));
    }

    /**
     * Strips sound entries referencing missing {@code sounds/*.ogg} files from served
     * {@code assets/<namespace>/sounds.json} payloads on Minecraft 1.7.10 while leaving
     * {@link #getRaw(String)}, valid {@code minecraft:*} references, and events that retain
     * at least one valid entry intact.
     */
    private static byte[] maybeFilterLegacySoundsJson(PublishedSlots pub, String namespace, byte[] raw) {
        if (raw == null || raw.length == 0 || !isSafeNamespace(namespace)) {
            return raw;
        }
        ConcurrentHashMap<String, byte[]> cache = pub.legacySoundsJsonCache;
        if (pub.legacySoundsReady) {
            byte[] cached = cache.get(namespace);
            if (cached != null) {
                return cached == MODEL_UNMODIFIED ? raw : cached.clone();
            }
            if (!pub.legacySoundsTruncated) {
                return raw;
            }
        }
        synchronized (pub.legacySoundsLock) {
            if (pub.legacySoundsReady) {
                byte[] cached = cache.get(namespace);
                if (cached != null) {
                    return cached == MODEL_UNMODIFIED ? raw : cached.clone();
                }
                if (!pub.legacySoundsTruncated) {
                    return raw;
                }
            }
            Map<String, byte[]> filteredAll = filterAllLegacySoundsJson(pub.slots);
            if (!pub.legacySoundsReady) {
                boolean truncated = false;
                for (Map.Entry<String, byte[]> e : filteredAll.entrySet()) {
                    if (cache.size() >= MAX_LEGACY_SOUNDS_CACHE_ENTRIES) {
                        truncated = true;
                        break;
                    }
                    cache.putIfAbsent(e.getKey(), e.getValue());
                }
                pub.legacySoundsTruncated = truncated;
                pub.legacySoundsReady = true;
            }
            byte[] filtered = filteredAll.get(namespace);
            if (filtered == null || filtered == MODEL_UNMODIFIED) {
                return raw;
            }
            return filtered.clone();
        }
    }

    private static final class LegacySoundsFile {
        final String namespace;
        final JsonObj root;
        final LinkedHashMap<String, JsonObj> keptEvents = new LinkedHashMap<String, JsonObj>();
        final LinkedHashMap<String, List<JsonVal>> keptSounds = new LinkedHashMap<String, List<JsonVal>>();
        final LinkedHashMap<String, JsonVal> passthrough = new LinkedHashMap<String, JsonVal>();
        boolean changed;

        LegacySoundsFile(String namespace, JsonObj root) {
            this.namespace = namespace;
            this.root = root;
        }
    }

    private static final class LegacySoundNode {
        final String fqId;
        final LegacySoundsFile file;
        final String eventKey;
        final List<JsonVal> sounds;

        LegacySoundNode(String fqId, LegacySoundsFile file, String eventKey, List<JsonVal> sounds) {
            this.fqId = fqId;
            this.file = file;
            this.eventKey = eventKey;
            this.sounds = sounds;
        }
    }

    private static TreeSet<String> collectLegacySoundsNamespaces(Slot[] snap) {
        TreeSet<String> namespaces = new TreeSet<String>();
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        int suffixLen = SFX_SOUNDS_JSON_BYTES.length;
        long minLen = (long) (suffixLen + 2);
        for (int si = 0; si < MAX_SLOTS; si++) {
            Slot s = snap[si];
            if (s == null || s.count == 0) {
                continue;
            }
            long arenaLen = s.arenaLength();
            for (int i = 0; i < s.count; i++) {
                long pOff = s.pathOffAt(i);
                long pLen = s.pathLenAt(i);
                if (pLen < minLen || pLen > MAX_PATH_BYTES
                    || Long.compareUnsigned(pOff, arenaLen) > 0
                    || Long.compareUnsigned(pLen, arenaLen - pOff) > 0) {
                    continue;
                }
                if (!s.pathEquals(pOff + pLen - suffixLen, SFX_SOUNDS_JSON_BYTES)) {
                    continue;
                }
                byte[] rawPath = s.copySlice(pOff, (int) pLen);
                byte sep = rawPath[rawPath.length - suffixLen - 1];
                if (sep != '/' && sep != ':') {
                    continue;
                }
                String key;
                try {
                    key = decoder.reset().decode(ByteBuffer.wrap(rawPath)).toString();
                } catch (CharacterCodingException e) {
                    continue;
                }
                int nsEnd = key.length() - suffixLen - 1;
                String ns;
                if (sep == '/') {
                    if (!key.startsWith(PFX_ASSETS) || nsEnd <= PFX_ASSETS.length()) {
                        continue;
                    }
                    ns = key.substring(PFX_ASSETS.length(), nsEnd);
                } else {
                    ns = key.substring(0, nsEnd);
                }
                if (isSafeNamespace(ns)) {
                    namespaces.add(ns);
                }
            }
        }
        return namespaces;
    }

    private static Map<String, byte[]> filterAllLegacySoundsJson(Slot[] snap) {
        TreeSet<String> namespaces = collectLegacySoundsNamespaces(snap);
        Map<String, byte[]> results = new HashMap<String, byte[]>(Math.max(4, namespaces.size() * 2));
        if (namespaces.isEmpty()) {
            return results;
        }
        List<LegacySoundsFile> files = new ArrayList<LegacySoundsFile>(namespaces.size());
        LinkedHashMap<String, LegacySoundNode> globalKeptSounds = new LinkedHashMap<String, LegacySoundNode>();
        Set<String> droppedEvents = new HashSet<String>();

        for (String ns : namespaces) {
            byte[] raw = lookupCanonicalAcrossSlots(snap, PFX_ASSETS + ns + "/", ns + ":", PATH_SOUNDS_JSON);
            if (raw == null || raw.length == 0) {
                continue;
            }
            JsonObj root = parseJsonObj(raw);
            if (root == null || root.fields.isEmpty()) {
                results.put(ns, MODEL_UNMODIFIED);
                continue;
            }
            LegacySoundsFile file = new LegacySoundsFile(ns, root);
            for (Map.Entry<String, JsonVal> e : root.fields.entrySet()) {
                String eventKey = e.getKey();
                JsonVal val = e.getValue();
                if (!(val instanceof JsonObj)) {
                    file.passthrough.put(eventKey, val);
                    continue;
                }
                JsonObj evObj = (JsonObj) val;
                JsonVal soundsVal = evObj.get("sounds");
                if (!(soundsVal instanceof JsonArr)) {
                    file.passthrough.put(eventKey, val);
                    continue;
                }
                JsonArr soundsArr = (JsonArr) soundsVal;
                List<JsonVal> kept = new ArrayList<JsonVal>(soundsArr.items.size());
                for (int i = 0; i < soundsArr.items.size(); i++) {
                    JsonVal item = soundsArr.items.get(i);
                    if (isLegacySoundEntryValid(snap, ns, item, droppedEvents)) {
                        kept.add(item);
                    } else {
                        file.changed = true;
                    }
                }
                String fqId = ns + ":" + eventKey;
                if (kept.isEmpty()) {
                    file.changed = true;
                    droppedEvents.add(fqId);
                } else {
                    file.keptEvents.put(eventKey, evObj);
                    file.keptSounds.put(eventKey, kept);
                    globalKeptSounds.put(fqId, new LegacySoundNode(fqId, file, eventKey, kept));
                }
            }
            files.add(file);
        }

        if (removeLegacySoundCycles(globalKeptSounds)) {
            Iterator<Map.Entry<String, LegacySoundNode>> it = globalKeptSounds.entrySet().iterator();
            while (it.hasNext()) {
                LegacySoundNode node = it.next().getValue();
                if (node.sounds.isEmpty()) {
                    it.remove();
                    node.file.keptSounds.remove(node.eventKey);
                    node.file.keptEvents.remove(node.eventKey);
                    node.file.changed = true;
                    droppedEvents.add(node.fqId);
                }
            }
        }

        if (!droppedEvents.isEmpty() && !globalKeptSounds.isEmpty()) {
            boolean progress = true;
            while (progress) {
                progress = false;
                Iterator<Map.Entry<String, LegacySoundNode>> it = globalKeptSounds.entrySet().iterator();
                while (it.hasNext()) {
                    LegacySoundNode node = it.next().getValue();
                    List<JsonVal> list = node.sounds;
                    for (int i = list.size() - 1; i >= 0; i--) {
                        LegacySoundRef ref = parseLegacySoundRef(node.file.namespace, list.get(i));
                        if (ref == null || (ref.isEvent && droppedEvents.contains(ref.namespace + ":" + ref.path))) {
                            list.remove(i);
                            node.file.changed = true;
                        }
                    }
                    if (list.isEmpty()) {
                        it.remove();
                        node.file.keptSounds.remove(node.eventKey);
                        node.file.keptEvents.remove(node.eventKey);
                        node.file.changed = true;
                        droppedEvents.add(node.fqId);
                        progress = true;
                    }
                }
            }
        }

        for (int fi = 0; fi < files.size(); fi++) {
            LegacySoundsFile file = files.get(fi);
            if (!file.changed) {
                results.put(file.namespace, MODEL_UNMODIFIED);
                continue;
            }
            JsonObj out = new JsonObj();
            for (Map.Entry<String, JsonVal> e : file.root.fields.entrySet()) {
                String eventKey = e.getKey();
                if (file.passthrough.containsKey(eventKey)) {
                    out.put(eventKey, file.passthrough.get(eventKey));
                    continue;
                }
                JsonObj origEv = file.keptEvents.get(eventKey);
                if (origEv == null) {
                    continue;
                }
                List<JsonVal> list = file.keptSounds.get(eventKey);
                JsonArr newArr = new JsonArr();
                for (int i = 0; i < list.size(); i++) {
                    newArr.add(list.get(i));
                }
                JsonObj newEv = new JsonObj();
                for (Map.Entry<String, JsonVal> fe : origEv.fields.entrySet()) {
                    newEv.put(fe.getKey(), "sounds".equals(fe.getKey()) ? newArr : fe.getValue());
                }
                out.put(eventKey, newEv);
            }
            results.put(file.namespace, serializeJson(out));
        }
        return results;
    }

    private static final class LegacySoundRef {
        final String namespace;
        final String path;
        final boolean isEvent;

        LegacySoundRef(String namespace, String path, boolean isEvent) {
            this.namespace = namespace;
            this.path = path;
            this.isEvent = isEvent;
        }
    }

    private static LegacySoundRef parseLegacySoundRef(String defaultNamespace, JsonVal item) {
        String name;
        String type = SOUND_TYPE_FILE;
        if (item instanceof JsonStr) {
            name = ((JsonStr) item).value;
        } else if (item instanceof JsonObj) {
            JsonObj obj = (JsonObj) item;
            name = obj.getString("name");
            JsonVal typeVal = obj.get("type");
            if (typeVal != null) {
                if (!(typeVal instanceof JsonStr)) {
                    return null;
                }
                type = ((JsonStr) typeVal).value;
            }
        } else {
            return null;
        }
        if (name == null || name.isEmpty()) {
            return null;
        }
        boolean isEvent = SOUND_TYPE_EVENT.equals(type);
        if (!isEvent && !SOUND_TYPE_FILE.equals(type)) {
            return null;
        }
        // Mirror Minecraft 1.7.10 SoundHandler and single-argument ResourceLocation parsing:
        // retain the owning sounds.json domain when no colon exists, treat a colon at index 0
        // or 1 as "minecraft", and lowercase explicit domains with Locale.ROOT.
        int colon = name.indexOf(':');
        String sNs = colon < 0
            ? defaultNamespace
            : (colon <= 1 ? NS_MINECRAFT : name.substring(0, colon).toLowerCase(Locale.ROOT));
        String sSub = colon < 0 ? name : name.substring(colon + 1);
        if (!isSafeNamespace(sNs) || !isSafePath(sSub)) {
            return null;
        }
        return new LegacySoundRef(sNs, sSub, isEvent);
    }

    private static boolean removeLegacySoundCycles(LinkedHashMap<String, LegacySoundNode> globalKeptSounds) {
        if (globalKeptSounds.isEmpty()) {
            return false;
        }
        final Integer visiting = Integer.valueOf(1);
        final Integer visited = Integer.valueOf(2);
        Map<String, Integer> state = new HashMap<String, Integer>(globalKeptSounds.size() * 2);
        List<LegacySoundNode> nodeStack = new ArrayList<LegacySoundNode>();
        List<Integer> indexStack = new ArrayList<Integer>();
        boolean removed = false;

        for (LegacySoundNode start : globalKeptSounds.values()) {
            if (state.containsKey(start.fqId)) {
                continue;
            }
            state.put(start.fqId, visiting);
            nodeStack.add(start);
            indexStack.add(Integer.valueOf(0));
            while (!nodeStack.isEmpty()) {
                int top = nodeStack.size() - 1;
                LegacySoundNode cur = nodeStack.get(top);
                int idx = indexStack.get(top).intValue();
                List<JsonVal> list = cur.sounds;
                if (idx >= list.size()) {
                    state.put(cur.fqId, visited);
                    nodeStack.remove(top);
                    indexStack.remove(top);
                    continue;
                }
                LegacySoundRef ref = parseLegacySoundRef(cur.file.namespace, list.get(idx));
                if (ref != null && ref.isEvent) {
                    String targetFq = ref.namespace + ":" + ref.path;
                    LegacySoundNode target = globalKeptSounds.get(targetFq);
                    if (target != null) {
                        Integer targetState = state.get(targetFq);
                        if (visiting.equals(targetState)) {
                            list.remove(idx);
                            cur.file.changed = true;
                            removed = true;
                            continue;
                        }
                        indexStack.set(top, Integer.valueOf(idx + 1));
                        if (targetState == null) {
                            state.put(targetFq, visiting);
                            nodeStack.add(target);
                            indexStack.add(Integer.valueOf(0));
                        }
                        continue;
                    }
                }
                indexStack.set(top, Integer.valueOf(idx + 1));
            }
        }
        return removed;
    }

    private static boolean isLegacySoundEntryValid(
        Slot[] snap,
        String defaultNamespace,
        JsonVal item,
        Set<String> droppedEvents
    ) {
        LegacySoundRef ref = parseLegacySoundRef(defaultNamespace, item);
        if (ref == null) {
            return false;
        }
        if (ref.isEvent) {
            return !droppedEvents.contains(ref.namespace + ":" + ref.path);
        }
        if (NS_MINECRAFT.equals(ref.namespace)) {
            return true;
        }
        return containsCanonicalAcrossSlots(
            snap, PFX_ASSETS + ref.namespace + "/", ref.namespace + ":", PFX_SOUNDS + ref.path + SFX_OGG
        );
    }

    private static byte[] maybeNormalizeClientModel(
        PublishedSlots pub,
        int mcVersion,
        String namespace,
        String path,
        byte[] raw
    ) {
        if (raw == null || raw.length == 0
            || !path.startsWith(PFX_MODELS)
            || !path.endsWith(SFX_JSON)
            || path.startsWith(PFX_MODELS_FALLBACK)) {
            return raw;
        }
        if (!mightNeedModelNormalization(raw, mcVersion)
            && !(containsAscii(raw, "parent")
                && hasModelFallback(pub, namespace, path.substring(PFX_MODELS.length())))) {
            return raw;
        }
        ConcurrentHashMap<String, byte[]> cache = pub.modelCache;
        String cacheKey = namespace + ":" + path;
        byte[] cached = cache.get(cacheKey);
        if (cached != null) {
            return cached == MODEL_UNMODIFIED ? raw : cached.clone();
        }
        byte[] normalized = normalizeClientModel(pub, mcVersion, namespace, path, raw, null);
        if (cache.size() < MAX_MODEL_CACHE_ENTRIES) {
            cache.putIfAbsent(cacheKey, normalized != null ? normalized : MODEL_UNMODIFIED);
        }
        return normalized != null ? normalized.clone() : raw;
    }

    private static boolean mightNeedModelNormalization(byte[] raw, int mcVersion) {
        if (mightNeedCustomModelRewrite(raw)) {
            return true;
        }
        return mcVersion >= HostAbi.MC_26_1_2 && mightNeedModel26PostPass(raw);
    }

    private static boolean isEmptyParentRef(String parent) {
        return PARENT_BUILTIN_ENTITY.equals(parent)
            || PARENT_ITEM_TEMPLATE_SKULL.equals(parent)
            || PARENT_MC_ITEM_TEMPLATE_SKULL.equals(parent);
    }

    private static boolean mightNeedCustomModelRewrite(byte[] raw) {
        return containsAscii(raw, "loader")
            || containsAscii(raw, "children")
            || containsAscii(raw, PARENT_BUILTIN_ENTITY)
            || containsAscii(raw, PARENT_ITEM_TEMPLATE_SKULL)
            || containsAscii(raw, PARENT_NEOFORGE_BUCKET)
            || containsAscii(raw, "\\/")
            || containsAscii(raw, "\\u");
    }

    private static boolean mightNeedModel26PostPass(byte[] raw) {
        return containsAscii(raw, "\"uv\"")
            || containsAscii(raw, PFX_SPRITE_ITEM)
            || containsAscii(raw, REF_BLOCK_CHAIN)
            || containsAscii(raw, PARENT_BUILTIN_ENTITY)
            || containsAscii(raw, "cube_all")
            || containsAscii(raw, "#")
            || containsAscii(raw, "overrides")
            || containsAscii(raw, "textures")
            || containsAscii(raw, "\\/")
            || containsAscii(raw, "\\u");
    }

    private static boolean containsAscii(byte[] hay, String needle) {
        int n = needle.length();
        if (n == 0 || hay.length < n) {
            return false;
        }
        byte first = (byte) needle.charAt(0);
        int lim = hay.length - n;
        for (int i = 0; i <= lim; i++) {
            if (hay[i] != first) {
                continue;
            }
            boolean match = true;
            for (int j = 1; j < n; j++) {
                if (hay[i + j] != (byte) needle.charAt(j)) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return true;
            }
        }
        return false;
    }

    private static boolean needsModelFallback(JsonObj obj, boolean is26) {
        String loader = obj.getString("loader");
        boolean hasCustomLoader = loader != null && isNonMinecraftNamespaced(loader);
        String parent = obj.getString("parent");
        boolean hasNoParent = parent == null || parent.isEmpty();
        boolean isEmptyParent = isEmptyParentRef(parent) || (is26 && PARENT_MC_BUILTIN_ENTITY.equals(parent));
        boolean isNeoForgeBucketParent = PARENT_NEOFORGE_BUCKET.equals(parent);
        boolean hasElements = obj.getArray("elements") != null;
        boolean hasChildren = obj.getObject("children") != null;
        return hasCustomLoader
            || isEmptyParent
            || isNeoForgeBucketParent
            || (hasChildren && !hasElements && hasNoParent);
    }

    private static boolean hasModelFallback(PublishedSlots pub, String namespace, String rel) {
        if (pub.hasModelFallbacks < 0) {
            return false;
        }
        String fbRel = PFX_MODELS_FALLBACK + rel;
        Slot[] snap = pub.slots;
        return findExactSlot(snap, PFX_ASSETS + namespace + "/" + fbRel) != null
            || findExactSlot(snap, namespace + ":" + fbRel) != null;
    }

    /**
     * Returns {@code true} when {@code parentRef} resolves within {@link #MAX_EMPTY_PARENT_DEPTH}
     * hops (cycle-safe) to a mounted VFS model with no {@code loader}, no non-empty
     * {@code elements} or {@code children}, and no (or empty) {@code parent}.
     */
    private static boolean isEmptyVfsParentModel(Slot[] snap, String parentRef, boolean is26, String selfId) {
        String[] visited = new String[MAX_EMPTY_PARENT_DEPTH + 1];
        int visitedCount = 0;
        if (selfId != null && !selfId.isEmpty()) {
            visited[visitedCount++] = selfId;
        }
        String cur = parentRef;
        for (int depth = 0; depth < MAX_EMPTY_PARENT_DEPTH; depth++) {
            if (cur == null || cur.isEmpty() || !isSafeResourceRef(cur)) {
                return false;
            }
            String norm = normalizeResourceId(cur);
            if (norm == null || norm.isEmpty()) {
                return false;
            }
            if (isEmptyParentRef(cur) || isEmptyParentRef(norm) || (is26 && PARENT_MC_BUILTIN_ENTITY.equals(norm))) {
                return true;
            }
            for (int i = 0; i < visitedCount; i++) {
                if (norm.equals(visited[i])) {
                    return false;
                }
            }
            visited[visitedCount++] = norm;
            int colon = norm.indexOf(':');
            if (colon <= 0 || colon + 1 >= norm.length()) {
                return false;
            }
            String pNs = norm.substring(0, colon);
            String pSub = norm.substring(colon + 1);
            if (!isSafeNamespace(pNs) || !isSafePath(pSub) || pSub.startsWith("marrow_fallback/")) {
                return false;
            }
            byte[] pRaw = lookupCanonicalAcrossSlots(snap, PFX_ASSETS + pNs + "/", pNs + ":", PFX_MODELS + pSub + SFX_JSON);
            JsonObj pObj = parseJsonObj(pRaw);
            if (pObj == null || pObj.get("loader") != null) {
                return false;
            }
            JsonVal pElems = pObj.get("elements");
            if (pElems != null && (!(pElems instanceof JsonArr) || !((JsonArr) pElems).items.isEmpty())) {
                return false;
            }
            JsonObj pChildren = pObj.getObject("children");
            if (pChildren != null && !pChildren.fields.isEmpty()) {
                return false;
            }
            JsonVal nextParentVal = pObj.get("parent");
            if (nextParentVal == null) {
                return true;
            }
            if (!(nextParentVal instanceof JsonStr)) {
                return false;
            }
            String nextParent = ((JsonStr) nextParentVal).value;
            if (nextParent.isEmpty()) {
                return true;
            }
            cur = nextParent;
        }
        return false;
    }

    private static byte[] lookupValidModelFallback(Slot[] snap, String namespace, String rel) {
        byte[] fallback = lookupCanonicalAcrossSlots(
            snap,
            PFX_ASSETS + namespace + "/",
            namespace + ":",
            PFX_MODELS_FALLBACK + rel
        );
        return (fallback != null && fallback.length > 0 && decodeStrictUtf8(fallback) != null) ? fallback : null;
    }

    private static byte[] normalizeClientModel(
        PublishedSlots pub,
        int mcVersion,
        String namespace,
        String path,
        byte[] raw,
        Set<String> outBlockAtlasItems
    ) {
        Slot[] snap = pub.slots;
        String text = decodeStrictUtf8(raw);
        if (text == null) {
            return null;
        }
        JsonVal parsed = new StrictJsonParser(text, MAX_MODEL_JSON_DEPTH).parse();
        if (!(parsed instanceof JsonObj)) {
            return null;
        }
        JsonObj root = (JsonObj) parsed;
        boolean is26 = mcVersion >= HostAbi.MC_26_1_2;
        String rel = path.substring(PFX_MODELS.length());
        String loader = root.getString("loader");
        boolean hasCustomLoader = loader != null && isNonMinecraftNamespaced(loader);
        String parent = root.getString("parent");
        boolean hasNoParent = parent == null || parent.isEmpty();
        boolean isEmptyParent = isEmptyParentRef(parent) || (is26 && PARENT_MC_BUILTIN_ENTITY.equals(parent));
        boolean isNeoForgeBucketParent = PARENT_NEOFORGE_BUCKET.equals(parent);
        JsonArr elementsArr = root.getArray("elements");
        boolean hasElements = elementsArr != null;
        boolean hasNonEmptyElements = elementsArr != null && !elementsArr.items.isEmpty();
        boolean hasChildren = root.getObject("children") != null;
        boolean needsFallback = hasCustomLoader
            || isEmptyParent
            || isNeoForgeBucketParent
            || (hasChildren && !hasElements && hasNoParent);

        byte[] fallback = null;
        if (!needsFallback && !hasNonEmptyElements && !hasNoParent && pub.hasModelFallbacks >= 0) {
            fallback = lookupValidModelFallback(snap, namespace, rel);
            if (fallback != null) {
                String selfId = namespace + ":" + rel.substring(0, rel.length() - SFX_JSON.length());
                if (isEmptyVfsParentModel(snap, parent, is26, selfId)) {
                    isEmptyParent = true;
                    needsFallback = true;
                }
            }
        }
        boolean hasGeometryParent = !hasNoParent
            && !isEmptyParent
            && !isNeoForgeBucketParent
            && !PARENT_BLOCK_BASE.equals(parent)
            && !PARENT_MC_BLOCK_BASE.equals(parent);

        // 1. Prefer explicit marrow_fallback JSON whenever present in the mounted VFS.
        if (needsFallback) {
            if (fallback == null) {
                fallback = lookupValidModelFallback(snap, namespace, rel);
            }
            if (fallback != null) {
                return is26
                    ? applyModel26PostPassToBytes(pub, namespace, rel, fallback, outBlockAtlasItems)
                    : fallback;
            }
        }

        // 2a. Normalize neoforge:fluid_container into a clean vanilla item/generated model.
        if (LOADER_NEOFORGE_FLUID_CONTAINER.equals(loader)) {
            byte[] synth = synthesizeGeneratedItem(resolveFluidContainerTexture(snap, mcVersion, root, namespace));
            return (is26 && rel.startsWith(PFX_SPRITE_BLOCK))
                ? applyModel26PostPassToBytes(pub, namespace, rel, synth, outBlockAtlasItems)
                : synth;
        }

        // 2b. Recursively resolve and flatten composite and separate_transforms models (depth <= 8).
        boolean isComposite = LOADER_NEOFORGE_COMPOSITE.equals(loader) && hasChildren;
        boolean isSeparateTransforms = LOADER_NEOFORGE_SEPARATE_TRANSFORMS.equals(loader)
            && (root.get("base") != null || root.getObject("perspectives") != null || hasChildren);
        if (isComposite || isSeparateTransforms) {
            Set<String> visiting = new HashSet<String>();
            visiting.add(namespace + ":" + path);
            JsonObj flattened = flattenCustomModel(snap, mcVersion, root, namespace, visiting);
            if (flattened != null) {
                if (is26) {
                    applyModel26PostPass(pub, namespace, rel, flattened, outBlockAtlasItems);
                }
                return serializeJson(flattened);
            }
        }

        // 2c. Rewrite missing parent "neoforge:item/bucket" to vanilla item/generated.
        if (isNeoForgeBucketParent) {
            byte[] rewritten = rewriteNeoForgeBucketParent(root, hasElements);
            return is26
                ? applyModel26PostPassToBytes(pub, namespace, rel, rewritten, outBlockAtlasItems)
                : rewritten;
        }

        // 3. Remaining custom loader with a textures map (and no elements or geometry parent):
        //    synthesize a clean vanilla cube_all (block) or generated (item) model.
        if (hasCustomLoader && !hasElements && !hasGeometryParent) {
            String best = pickBestTexture(root.getObject("textures"));
            if (best != null) {
                byte[] synth = rel.startsWith("item/")
                    ? synthesizeGeneratedItem(best)
                    : synthesizeCubeAllBlock(best);
                return is26
                    ? applyModel26PostPassToBytes(pub, namespace, rel, synth, outBlockAtlasItems)
                    : synth;
            }
            if (is26) {
                byte[] custom26 = normalizeCustomLoaderModelFor26(pub, namespace, rel, root, loader, outBlockAtlasItems);
                if (custom26 != null) {
                    return custom26;
                }
            }
        }

        // 4. Minecraft 26.1.2+ compatibility post-pass (UV bounds, atlas split, overrides, particle).
        if (is26 && applyModel26PostPass(pub, namespace, rel, root, outBlockAtlasItems)) {
            return serializeJson(root);
        }
        return null;
    }

    private static byte[] applyModel26PostPassToBytes(
        PublishedSlots pub,
        String namespace,
        String rel,
        byte[] bytes,
        Set<String> outBlockAtlasItems
    ) {
        if (bytes == null || bytes.length == 0 || !mightNeedModel26PostPass(bytes)) {
            return bytes;
        }
        String text = decodeStrictUtf8(bytes);
        if (text == null) {
            return bytes;
        }
        JsonVal parsed = new StrictJsonParser(text, MAX_MODEL_JSON_DEPTH).parse();
        if (!(parsed instanceof JsonObj)) {
            return bytes;
        }
        JsonObj obj = (JsonObj) parsed;
        if (applyModel26PostPass(pub, namespace, rel, obj, outBlockAtlasItems)) {
            return serializeJson(obj);
        }
        return bytes;
    }

    private static boolean applyModel26PostPass(
        PublishedSlots pub,
        String namespace,
        String rel,
        JsonObj root,
        Set<String> outBlockAtlasItems
    ) {
        Slot[] snap = pub.slots;
        boolean changed = false;
        if (rewriteLegacyOverridesOnlyFor26(pub, namespace, rel, root)) {
            changed = true;
        }
        if (rewriteBuiltinEntityParentFor26(snap, namespace, rel, root)) {
            changed = true;
        }
        if (rewriteVanillaRenamesFor26(root)) {
            changed = true;
        }
        if (rewriteCubeAllWithElementsFor26(root)) {
            changed = true;
        }
        if (sanitizeModelUvsFor26(root)) {
            changed = true;
        }
        if (rewriteBlockAtlasItemTexturesFor26(snap, rel, root, outBlockAtlasItems)) {
            changed = true;
        }
        if (resolveUnresolvedTextureRefsFor26(snap, namespace, rel, root)) {
            changed = true;
        }
        if (ensureParticleTextureFor26(snap, namespace, rel, root)) {
            changed = true;
        }
        return changed;
    }

    private static boolean rewriteBuiltinEntityParentFor26(Slot[] snap, String namespace, String rel, JsonObj root) {
        String parent = root.getString("parent");
        if (!PARENT_BUILTIN_ENTITY.equals(parent) && !PARENT_MC_BUILTIN_ENTITY.equals(parent)) {
            return false;
        }
        JsonArr elements = root.getArray("elements");
        if (elements != null && !elements.items.isEmpty()) {
            root.fields.remove("parent");
            return true;
        }
        root.put("parent", new JsonStr(PARENT_MC_BLOCK_CUBE_ALL));
        JsonObj textures = root.getObject("textures");
        if (textures == null) {
            textures = new JsonObj();
            root.put("textures", textures);
        }
        if (!textures.fields.containsKey("all")) {
            String picked = pickBestTexture(textures);
            if (picked == null) {
                picked = probeFallbackBlockTextureFor26(snap, namespace, rel);
            }
            if (picked == null) {
                picked = TEX_MC_BLOCK_STONE;
            }
            textures.put("all", new JsonStr(picked));
        }
        return true;
    }

    private static boolean rewriteLegacyOverridesOnlyFor26(
        PublishedSlots pub,
        String namespace,
        String rel,
        JsonObj root
    ) {
        String parent = root.getString("parent");
        if (!isOverridesOnlyGenerated(root, parent)) {
            return false;
        }
        JsonArr overrides = root.getArray("overrides");
        String selfId = namespace + ":" + rel.substring(0, rel.length() - SFX_JSON.length());
        String resolved = resolveAndCommitOverridesTargetFor26(pub, selfId, overrides);
        if (resolved != null) {
            root.put("parent", new JsonStr(resolved));
            root.fields.remove("overrides");
            return true;
        }
        return false;
    }

    private static byte[] normalizeCustomLoaderModelFor26(
        PublishedSlots pub,
        String namespace,
        String rel,
        JsonObj root,
        String loader,
        Set<String> outBlockAtlasItems
    ) {
        Slot[] snap = pub.slots;
        String noData = root.getString("no_data");
        if (isSafeResourceRef(noData) && modelRefExistsInSnap(snap, noData)) {
            String selfId = namespace + ":" + rel.substring(0, rel.length() - SFX_JSON.length());
            String resolved = resolveAndCommitSingleModelTargetFor26(pub, selfId, noData);
            if (resolved != null) {
                JsonObj out = new JsonObj();
                out.put("parent", new JsonStr(resolved));
                return serializeJson(out);
            }
        }
        JsonObj nestedModel = root.getObject("model");
        if (nestedModel != null) {
            String nestedParent = nestedModel.getString("parent");
            if (isSafeResourceRef(nestedParent) && modelRefExistsInSnap(snap, nestedParent)) {
                String selfId = namespace + ":" + rel.substring(0, rel.length() - SFX_JSON.length());
                String resolved = resolveAndCommitSingleModelTargetFor26(pub, selfId, nestedParent);
                if (resolved != null) {
                    JsonObj out = new JsonObj();
                    out.put("parent", new JsonStr(resolved));
                    return serializeJson(out);
                }
            }
        }
        if (rel.endsWith("_left.json") || rel.endsWith("_right.json")) {
            int cut = rel.endsWith("_left.json") ? 10 : 11;
            String baseRel = rel.substring(0, rel.length() - cut) + SFX_JSON;
            byte[] fallback = lookupValidModelFallback(snap, namespace, baseRel);
            if (fallback != null) {
                return applyModel26PostPassToBytes(pub, namespace, rel, fallback, outBlockAtlasItems);
            }
        }
        return null;
    }

    private static boolean modelRefExistsInSnap(Slot[] snap, String ref) {
        int colon = ref.indexOf(':');
        String ns = colon < 0 ? NS_MINECRAFT : ref.substring(0, colon);
        String sub = colon < 0 ? ref : ref.substring(colon + 1);
        if (!isSafeNamespace(ns) || !isSafePath(sub)) {
            return false;
        }
        return containsCanonicalAcrossSlots(snap, PFX_ASSETS + ns + "/", ns + ":", PFX_MODELS + sub + SFX_JSON);
    }

    private static String resolveAndCommitOverridesTargetFor26(
        PublishedSlots pub,
        String selfId,
        JsonArr overrides
    ) {
        synchronized (pub.modelEdgeLock) {
            String existing = pub.committedModelEdges.get(selfId);
            if (existing != null) {
                return existing;
            }
            for (int i = 0; i < overrides.items.size(); i++) {
                JsonVal item = overrides.items.get(i);
                if (!(item instanceof JsonObj)) {
                    continue;
                }
                String target = ((JsonObj) item).getString("model");
                String resolved = resolveValidatedModelTargetLocked(
                    pub.slots, pub.committedModelEdges, selfId, target
                );
                if (resolved != null) {
                    pub.committedModelEdges.put(selfId, resolved);
                    return resolved;
                }
            }
            return null;
        }
    }

    private static String resolveAndCommitSingleModelTargetFor26(
        PublishedSlots pub,
        String selfId,
        String target
    ) {
        synchronized (pub.modelEdgeLock) {
            String existing = pub.committedModelEdges.get(selfId);
            if (existing != null) {
                return existing;
            }
            String resolved = resolveValidatedModelTargetLocked(
                pub.slots, pub.committedModelEdges, selfId, target
            );
            if (resolved != null) {
                pub.committedModelEdges.put(selfId, resolved);
            }
            return resolved;
        }
    }

    private static String resolveValidatedModelTargetLocked(
        Slot[] snap,
        Map<String, String> committed,
        String selfId,
        String target
    ) {
        if (!isSafeResourceRef(target)) {
            return null;
        }
        String normTarget = normalizeResourceId(target);
        if (normTarget == null || selfId.equals(normTarget)) {
            return null;
        }
        HashSet<String> visited = new HashSet<String>();
        visited.add(selfId);
        int[] budget = new int[] { MAX_OVERRIDE_CHAIN_VISITS };
        String resolved = resolveAcyclicOverrideTarget(snap, committed, target, normTarget, visited, 1, budget);
        if (resolved != null && hasCommittedCycle(snap, committed, visited, resolved)) {
            return null;
        }
        return resolved;
    }

    private static JsonObj loadEffectiveModel26(
        Slot[] snap,
        String ns,
        String sub,
        byte[] raw,
        boolean[] outFromFallback
    ) {
        JsonObj obj = parseJsonObj(raw);
        if (obj == null) {
            outFromFallback[0] = false;
            return null;
        }
        if (needsModelFallback(obj, true)) {
            byte[] fallback = lookupValidModelFallback(snap, ns, sub + SFX_JSON);
            if (fallback != null) {
                outFromFallback[0] = true;
                return parseJsonObj(fallback);
            }
        } else {
            JsonArr elems = obj.getArray("elements");
            String parent = obj.getString("parent");
            if ((elems == null || elems.items.isEmpty()) && parent != null && !parent.isEmpty()) {
                byte[] fallback = lookupValidModelFallback(snap, ns, sub + SFX_JSON);
                if (fallback != null && isEmptyVfsParentModel(snap, parent, true, ns + ":" + sub)) {
                    outFromFallback[0] = true;
                    return parseJsonObj(fallback);
                }
            }
        }
        outFromFallback[0] = false;
        return obj;
    }

    private static boolean hasCommittedCycle(
        Slot[] snap,
        Map<String, String> committed,
        Set<String> blocked,
        String startRaw
    ) {
        if (committed.isEmpty()) {
            return false;
        }
        if (!isSafeResourceRef(startRaw)) {
            return true;
        }
        String cur = normalizeResourceId(startRaw);
        if (cur == null || cur.isEmpty()) {
            return true;
        }
        HashSet<String> seen = new HashSet<String>(blocked);
        boolean[] outFromFallback = new boolean[1];
        for (int step = 0; step < MAX_OVERRIDE_CHAIN_DEPTH; step++) {
            if (!seen.add(cur)) {
                return true;
            }
            String committedNext = committed.get(cur);
            if (committedNext != null) {
                if (!isSafeResourceRef(committedNext)) {
                    return true;
                }
                cur = normalizeResourceId(committedNext);
                if (cur == null || cur.isEmpty()) {
                    return true;
                }
                continue;
            }
            int colon = cur.indexOf(':');
            if (colon <= 0 || colon + 1 >= cur.length()) {
                return true;
            }
            String ns = cur.substring(0, colon);
            String sub = cur.substring(colon + 1);
            if (!isSafeNamespace(ns) || !isSafePath(sub)) {
                return true;
            }
            byte[] raw = lookupCanonicalAcrossSlots(snap, PFX_ASSETS + ns + "/", ns + ":", PFX_MODELS + sub + SFX_JSON);
            if (raw == null || raw.length == 0) {
                return !NS_MINECRAFT.equals(ns);
            }
            JsonObj obj = loadEffectiveModel26(snap, ns, sub, raw, outFromFallback);
            if (obj == null) {
                return true;
            }
            boolean fromFallback = outFromFallback[0];
            String parent = obj.getString("parent");
            if (isOverridesOnlyGenerated(obj, parent)) {
                return false;
            }
            if (!fromFallback) {
                if (extractNoDataRedirect(snap, ns, sub, obj, parent) != null) {
                    return false;
                }
            }
            if (parent == null || parent.isEmpty()) {
                return false;
            }
            if (!isSafeResourceRef(parent)) {
                return true;
            }
            cur = normalizeResourceId(parent);
            if (cur == null || cur.isEmpty()) {
                return true;
            }
        }
        return true;
    }

    private static String extractNoDataRedirect(Slot[] snap, String ns, String sub, JsonObj obj, String parent) {
        String loader = obj.getString("loader");
        if (loader == null || !isNonMinecraftNamespaced(loader)) {
            return null;
        }
        boolean hasNoParent = parent == null || parent.isEmpty();
        boolean isEmptyParent = isEmptyParentRef(parent) || PARENT_MC_BUILTIN_ENTITY.equals(parent);
        boolean isNeoForgeBucketParent = PARENT_NEOFORGE_BUCKET.equals(parent);
        boolean hasGeometryParent = !hasNoParent
            && !isEmptyParent
            && !isNeoForgeBucketParent
            && !PARENT_BLOCK_BASE.equals(parent)
            && !PARENT_MC_BLOCK_BASE.equals(parent);
        if (isNeoForgeBucketParent || obj.getArray("elements") != null || hasGeometryParent) {
            return null;
        }
        boolean hasChildren = obj.getObject("children") != null;
        if (LOADER_NEOFORGE_FLUID_CONTAINER.equals(loader)
            || (LOADER_NEOFORGE_COMPOSITE.equals(loader) && hasChildren)
            || (LOADER_NEOFORGE_SEPARATE_TRANSFORMS.equals(loader)
                && (obj.get("base") != null || obj.getObject("perspectives") != null || hasChildren))) {
            return null;
        }
        if (pickBestTexture(obj.getObject("textures")) != null) {
            return null;
        }
        if (lookupValidModelFallback(snap, ns, sub + SFX_JSON) != null) {
            return null;
        }
        String noData = obj.getString("no_data");
        if (isSafeResourceRef(noData) && modelRefExistsInSnap(snap, noData)) {
            return noData;
        }
        JsonObj nestedModel = obj.getObject("model");
        if (nestedModel != null) {
            String nestedParent = nestedModel.getString("parent");
            if (isSafeResourceRef(nestedParent) && modelRefExistsInSnap(snap, nestedParent)) {
                return nestedParent;
            }
        }
        return null;
    }

    private static String resolveAcyclicOverrideTarget(
        Slot[] snap,
        Map<String, String> committed,
        String rawTarget,
        String normTarget,
        Set<String> visited,
        int depth,
        int[] budget
    ) {
        if (depth >= MAX_OVERRIDE_CHAIN_DEPTH || budget[0] <= 0 || normTarget == null || normTarget.isEmpty()) {
            return null;
        }
        if (!visited.add(normTarget)) {
            return null;
        }
        budget[0]--;
        try {
            int colon = normTarget.indexOf(':');
            if (colon <= 0 || colon + 1 >= normTarget.length()) {
                return null;
            }
            String ns = normTarget.substring(0, colon);
            String sub = normTarget.substring(colon + 1);
            if (!isSafeNamespace(ns) || !isSafePath(sub)) {
                return null;
            }
            byte[] raw = lookupCanonicalAcrossSlots(snap, PFX_ASSETS + ns + "/", ns + ":", PFX_MODELS + sub + SFX_JSON);
            if (raw == null || raw.length == 0) {
                return NS_MINECRAFT.equals(ns) ? rawTarget : null;
            }
            boolean[] outFromFallback = new boolean[1];
            JsonObj obj = loadEffectiveModel26(snap, ns, sub, raw, outFromFallback);
            if (obj == null) {
                return null;
            }
            boolean fromFallback = outFromFallback[0];
            String parent = obj.getString("parent");
            if (isOverridesOnlyGenerated(obj, parent)) {
                JsonArr overrides = obj.getArray("overrides");
                for (int i = 0; i < overrides.items.size(); i++) {
                    JsonVal item = overrides.items.get(i);
                    if (!(item instanceof JsonObj)) {
                        continue;
                    }
                    String next = ((JsonObj) item).getString("model");
                    if (isSafeResourceRef(next)) {
                        String normNext = normalizeResourceId(next);
                        String terminal = resolveAcyclicOverrideTarget(
                            snap, committed, next, normNext, visited, depth + 1, budget
                        );
                        if (terminal != null) {
                            return terminal;
                        }
                    }
                }
                return null;
            }
            if (!fromFallback) {
                String noDataRedirect = extractNoDataRedirect(snap, ns, sub, obj, parent);
                if (noDataRedirect != null) {
                    return resolveAcyclicOverrideTarget(
                        snap, committed, noDataRedirect, normalizeResourceId(noDataRedirect), visited, depth + 1, budget
                    );
                }
            }
            if (parent == null || parent.isEmpty()) {
                return rawTarget;
            }
            if (!isSafeResourceRef(parent)) {
                return null;
            }
            if (hasCommittedCycle(snap, committed, visited, parent)) {
                return null;
            }
            return resolveAcyclicOverrideTarget(
                snap, committed, parent, normalizeResourceId(parent), visited, depth + 1, budget
            ) != null ? rawTarget : null;
        } finally {
            visited.remove(normTarget);
        }
    }

    private static boolean isOverridesOnlyGenerated(JsonObj obj, String parent) {
        if (obj.getObject("textures") != null || obj.getArray("elements") != null) {
            return false;
        }
        if (!PARENT_ITEM_GENERATED.equals(parent) && !PARENT_MC_ITEM_GENERATED.equals(parent)) {
            return false;
        }
        JsonArr overrides = obj.getArray("overrides");
        return overrides != null && !overrides.items.isEmpty();
    }

    private static void collectReferencedTextureKeys(
        JsonObj textures,
        JsonArr elements,
        Set<String> outRefs,
        Map<String, String> outOwnMap
    ) {
        if (textures != null && !textures.fields.isEmpty()) {
            LinkedHashMap<String, String> extracted = extractTextures(textures);
            if (outOwnMap != null) {
                outOwnMap.putAll(extracted);
            }
            for (String v : extracted.values()) {
                if (v != null && v.startsWith("#") && v.length() > 1) {
                    outRefs.add(v.substring(1));
                }
            }
        }
        if (elements != null) {
            for (int i = 0; i < elements.items.size(); i++) {
                JsonVal elVal = elements.items.get(i);
                if (!(elVal instanceof JsonObj)) {
                    continue;
                }
                JsonObj faces = ((JsonObj) elVal).getObject("faces");
                if (faces == null) {
                    continue;
                }
                for (JsonVal fVal : faces.fields.values()) {
                    if (!(fVal instanceof JsonObj)) {
                        continue;
                    }
                    String fTex = ((JsonObj) fVal).getString("texture");
                    if (fTex != null && fTex.startsWith("#") && fTex.length() > 1) {
                        outRefs.add(fTex.substring(1));
                    }
                }
            }
        }
    }

    private static boolean rewriteCubeAllWithElementsFor26(JsonObj root) {
        String parent = root.getString("parent");
        if (!PARENT_BLOCK_CUBE_ALL.equals(parent) && !PARENT_MC_BLOCK_CUBE_ALL.equals(parent)) {
            return false;
        }
        JsonArr elements = root.getArray("elements");
        if (elements == null || elements.items.isEmpty()) {
            return false;
        }
        JsonObj textures = root.getObject("textures");
        if (textures != null && textures.fields.containsKey("all")) {
            return false;
        }
        LinkedHashSet<String> refKeys = new LinkedHashSet<String>();
        collectReferencedTextureKeys(textures, elements, refKeys, null);
        for (int i = 0; i < CUBE_ALL_ALIAS_KEYS.length; i++) {
            String alias = CUBE_ALL_ALIAS_KEYS[i];
            if (refKeys.contains(alias) && (textures == null || !textures.fields.containsKey(alias))) {
                if (textures == null) {
                    textures = new JsonObj();
                    root.put("textures", textures);
                }
                textures.put(alias, new JsonStr("#all"));
            }
        }
        root.put("parent", new JsonStr(PARENT_MC_BLOCK_BASE));
        return true;
    }

    private static boolean resolveUnresolvedTextureRefsFor26(
        Slot[] snap,
        String namespace,
        String rel,
        JsonObj root
    ) {
        String parent = root.getString("parent");
        JsonObj textures = root.getObject("textures");
        JsonArr elements = root.getArray("elements");

        // Bare generated/handheld item model without textures (for example item_proxy).
        if ((PARENT_ITEM_GENERATED.equals(parent) || PARENT_MC_ITEM_GENERATED.equals(parent)
                || PARENT_ITEM_HANDHELD.equals(parent) || PARENT_MC_ITEM_HANDHELD.equals(parent))
            && (textures == null || textures.fields.isEmpty())
            && elements == null
            && root.getArray("overrides") == null) {
            JsonObj tex = textures != null ? textures : new JsonObj();
            tex.put("layer0", new JsonStr(TEX_MC_ITEM_STICK));
            root.put("textures", tex);
            return true;
        }

        LinkedHashSet<String> refKeys = new LinkedHashSet<String>();
        LinkedHashMap<String, String> ownMap = new LinkedHashMap<String, String>();
        collectReferencedTextureKeys(textures, elements, refKeys, ownMap);
        if (refKeys.isEmpty()) {
            return false;
        }

        LinkedHashMap<String, String> inherited = new LinkedHashMap<String, String>();
        boolean opaqueParent = collectParentTexturesFor26(snap, namespace, rel, parent, inherited);
        if (opaqueParent) {
            return false;
        }
        LinkedHashMap<String, String> merged = new LinkedHashMap<String, String>(inherited);
        merged.putAll(ownMap);

        LinkedHashSet<String> missingTerminals = new LinkedHashSet<String>();
        for (String ref : refKeys) {
            if (resolveConcreteTexture(merged, ref) != null) {
                continue;
            }
            String cur = ref;
            int hops = 0;
            while (hops < MAX_MODEL_FLATTEN_DEPTH) {
                String next = merged.get(cur);
                if (next == null || !next.startsWith("#") || next.length() <= 1) {
                    missingTerminals.add(cur);
                    break;
                }
                String nextKey = next.substring(1);
                if (nextKey.equals(cur) || nextKey.equals(ref)) {
                    missingTerminals.add(cur);
                    break;
                }
                cur = nextKey;
                hops++;
                if (hops == MAX_MODEL_FLATTEN_DEPTH) {
                    missingTerminals.add(cur);
                }
            }
        }
        if (missingTerminals.isEmpty()) {
            return false;
        }

        String fallback = pickBestTexture(textures);
        if (fallback == null && !inherited.isEmpty()) {
            fallback = pickBestTextureFromMap(inherited);
        }
        if (fallback == null) {
            fallback = probeFallbackBlockTextureFor26(snap, namespace, rel);
        }
        if (fallback == null) {
            fallback = TEX_MC_BLOCK_STONE;
        }
        if (textures == null) {
            textures = new JsonObj();
            root.put("textures", textures);
        }
        boolean changed = false;
        for (String key : missingTerminals) {
            String cur = ownMap.get(key);
            if (cur == null || (cur.startsWith("#") && cur.substring(1).equals(key))) {
                textures.put(key, new JsonStr(fallback));
                changed = true;
            } else if (resolveConcreteTexture(merged, key) == null && !inherited.containsKey(key)) {
                textures.put(key, new JsonStr(fallback));
                changed = true;
            }
        }
        return changed;
    }

    private static boolean collectParentTexturesFor26(
        Slot[] snap,
        String selfNs,
        String selfRel,
        String initialParent,
        LinkedHashMap<String, String> out
    ) {
        String cur = initialParent;
        Set<String> visited = null;
        String selfSub = selfRel.substring(0, selfRel.length() - SFX_JSON.length());
        List<LinkedHashMap<String, String>> stack = new ArrayList<LinkedHashMap<String, String>>(MAX_MODEL_FLATTEN_DEPTH);
        boolean reachedRoot = false;
        for (int depth = 0; depth < MAX_MODEL_FLATTEN_DEPTH; depth++) {
            if (cur == null || cur.isEmpty()) {
                reachedRoot = true;
                break;
            }
            if (PARENT_BLOCK_BASE.equals(cur) || PARENT_MC_BLOCK_BASE.equals(cur)
                || PARENT_BLOCK_CUBE.equals(cur) || PARENT_MC_BLOCK_CUBE.equals(cur)) {
                reachedRoot = true;
                break;
            }
            if (PARENT_BLOCK_CUBE_ALL.equals(cur) || PARENT_MC_BLOCK_CUBE_ALL.equals(cur)) {
                LinkedHashMap<String, String> ca = new LinkedHashMap<String, String>();
                ca.put("particle", "#all");
                ca.put("down", "#all");
                ca.put("up", "#all");
                ca.put("north", "#all");
                ca.put("south", "#all");
                ca.put("west", "#all");
                ca.put("east", "#all");
                stack.add(ca);
                reachedRoot = true;
                break;
            }
            if (PARENT_ITEM_GENERATED.equals(cur) || PARENT_MC_ITEM_GENERATED.equals(cur)
                || PARENT_ITEM_HANDHELD.equals(cur) || PARENT_MC_ITEM_HANDHELD.equals(cur)) {
                LinkedHashMap<String, String> gen = new LinkedHashMap<String, String>();
                gen.put("particle", "#layer0");
                stack.add(gen);
                reachedRoot = true;
                break;
            }
            int colon = cur.indexOf(':');
            String ns = colon < 0 ? NS_MINECRAFT : cur.substring(0, colon);
            String sub = colon < 0 ? cur : cur.substring(colon + 1);
            if (!isSafeNamespace(ns) || !isSafePath(sub)) {
                return true;
            }
            if (visited == null) {
                visited = new HashSet<String>();
                visited.add(selfNs + ":" + selfSub);
            }
            if (!visited.add(ns + ":" + sub)) {
                return true;
            }
            byte[] raw = lookupCanonicalAcrossSlots(snap, PFX_ASSETS + ns + "/", ns + ":", PFX_MODELS + sub + SFX_JSON);
            if (raw == null || raw.length == 0) {
                return true;
            }
            JsonObj pObj = parseJsonObj(raw);
            if (pObj == null) {
                return true;
            }
            JsonObj pTex = pObj.getObject("textures");
            if (pTex != null && !pTex.fields.isEmpty()) {
                stack.add(extractTextures(pTex));
            }
            cur = pObj.getString("parent");
        }
        if (!reachedRoot && cur != null && !cur.isEmpty()) {
            return true;
        }
        for (int i = stack.size() - 1; i >= 0; i--) {
            out.putAll(stack.get(i));
        }
        return false;
    }

    private static String pickBestTextureFromMap(Map<String, String> map) {
        for (int i = 0; i < PREFERRED_TEXTURE_KEYS.length; i++) {
            String hit = resolveConcreteTexture(map, PREFERRED_TEXTURE_KEYS[i]);
            if (hit != null) {
                return hit;
            }
        }
        for (String key : map.keySet()) {
            String hit = resolveConcreteTexture(map, key);
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    private static String probeFallbackBlockTextureFor26(Slot[] snap, String ns, String rel) {
        if (!rel.endsWith(SFX_JSON) || !isSafeNamespace(ns)) {
            return null;
        }
        String sub = rel.substring(0, rel.length() - SFX_JSON.length());
        String stem = sub;
        if (sub.startsWith(PFX_SPRITE_ITEM)) {
            stem = sub.substring(PFX_SPRITE_ITEM.length());
        } else if (sub.startsWith(PFX_SPRITE_BLOCK)) {
            stem = sub.substring(PFX_SPRITE_BLOCK.length());
        }
        if (stem.isEmpty() || !isSafePath(stem)) {
            return null;
        }
        if (containsCanonicalAcrossSlots(snap, PFX_ASSETS + ns + "/", ns + ":", PFX_TEX_BLOCK + stem + SFX_PNG)) {
            return ns + ":block/" + stem;
        }
        int slash = stem.lastIndexOf('/');
        if (slash > 0) {
            String dir = stem.substring(0, slash);
            String[] probes = { "part_border", "base", "white", "light_blue", "front", "all" };
            for (int i = 0; i < probes.length; i++) {
                if (containsCanonicalAcrossSlots(snap, PFX_ASSETS + ns + "/", ns + ":", PFX_TEX_BLOCK + dir + "/" + probes[i] + SFX_PNG)) {
                    return ns + ":block/" + dir + "/" + probes[i];
                }
            }
        }
        return null;
    }

    // Exact 1.21.1 -> 26.1.2 vanilla asset renames and removed item-model wrappers verified
    // against minecraft-1.21.1-client.jar and minecraft-26.1.2-client.jar.
    private static boolean rewriteVanillaRenamesFor26(JsonObj root) {
        boolean changed = false;
        String remappedParent = remapVanilla26Parent(root.getString("parent"));
        if (remappedParent != null) {
            root.put("parent", new JsonStr(remappedParent));
            changed = true;
        }
        JsonObj textures = root.getObject("textures");
        if (textures != null && !textures.fields.isEmpty()) {
            for (Map.Entry<String, JsonVal> e : textures.fields.entrySet()) {
                JsonVal v = e.getValue();
                if (v instanceof JsonStr) {
                    String remapped = remapVanilla26ModelOrTextureRef(((JsonStr) v).value);
                    if (remapped != null) {
                        e.setValue(new JsonStr(remapped));
                        changed = true;
                    }
                } else if (v instanceof JsonObj) {
                    JsonObj matObj = (JsonObj) v;
                    String remapped = remapVanilla26ModelOrTextureRef(matObj.getString("sprite"));
                    if (remapped != null) {
                        matObj.put("sprite", new JsonStr(remapped));
                        changed = true;
                    }
                }
            }
        }
        return changed;
    }

    private static String vanillaSubPath(String raw) {
        if (raw == null || raw.isEmpty() || raw.charAt(0) == '#') {
            return null;
        }
        int colon = raw.indexOf(':');
        if (colon < 0) {
            return raw;
        }
        if (colon == NS_MINECRAFT.length() && raw.startsWith(NS_MINECRAFT)) {
            return raw.substring(colon + 1);
        }
        return null;
    }

    private static String remapVanilla26ModelOrTextureRef(String raw) {
        String sub = vanillaSubPath(raw);
        if (sub == null) {
            return null;
        }
        if (REF_BLOCK_CHAIN.equals(sub)) {
            return REF_MC_BLOCK_IRON_CHAIN;
        }
        if (REF_ITEM_CHAIN.equals(sub)) {
            return REF_MC_ITEM_IRON_CHAIN;
        }
        return null;
    }

    private static String remapVanilla26Parent(String raw) {
        String direct = remapVanilla26ModelOrTextureRef(raw);
        if (direct != null) {
            return direct;
        }
        String sub = vanillaSubPath(raw);
        if (sub == null) {
            return null;
        }
        switch (sub) {
            case "item/acacia_pressure_plate":
                return "minecraft:block/acacia_pressure_plate";
            case "item/birch_pressure_plate":
                return "minecraft:block/birch_pressure_plate";
            case "item/crimson_pressure_plate":
                return "minecraft:block/crimson_pressure_plate";
            case "item/dark_oak_pressure_plate":
                return "minecraft:block/dark_oak_pressure_plate";
            case "item/heavy_weighted_pressure_plate":
                return "minecraft:block/heavy_weighted_pressure_plate";
            case "item/jungle_pressure_plate":
                return "minecraft:block/jungle_pressure_plate";
            case "item/light_weighted_pressure_plate":
                return "minecraft:block/light_weighted_pressure_plate";
            case "item/oak_pressure_plate":
                return "minecraft:block/oak_pressure_plate";
            case "item/polished_blackstone_pressure_plate":
                return "minecraft:block/polished_blackstone_pressure_plate";
            case "item/spruce_pressure_plate":
                return "minecraft:block/spruce_pressure_plate";
            case "item/stone_pressure_plate":
                return "minecraft:block/stone_pressure_plate";
            case "item/warped_pressure_plate":
                return "minecraft:block/warped_pressure_plate";
            default:
                return null;
        }
    }

    private static boolean sanitizeModelUvsFor26(JsonObj root) {
        JsonArr elements = root.getArray("elements");
        if (elements == null || elements.items.isEmpty()) {
            return false;
        }
        boolean anyOutOfRange = false;
        boolean anyAbove16U = false;
        boolean anyAbove16V = false;
        double[] uvVals = new double[4];
        for (int ei = 0; ei < elements.items.size(); ei++) {
            JsonVal ev = elements.items.get(ei);
            if (!(ev instanceof JsonObj)) {
                continue;
            }
            JsonObj faces = ((JsonObj) ev).getObject("faces");
            if (faces == null || faces.fields.isEmpty()) {
                continue;
            }
            for (JsonVal fv : faces.fields.values()) {
                if (!(fv instanceof JsonObj)) {
                    continue;
                }
                JsonArr uv = ((JsonObj) fv).getArray("uv");
                if (!readUvQuad(uv, uvVals)) {
                    continue;
                }
                for (int k = 0; k < 4; k++) {
                    double v = uvVals[k];
                    if (!Double.isFinite(v) || v < MIN_UV_COORD || v > MAX_UV_COORD) {
                        anyOutOfRange = true;
                        if (Double.isFinite(v) && v > MAX_UV_COORD) {
                            if (k == 0 || k == 2) {
                                anyAbove16U = true;
                            } else {
                                anyAbove16V = true;
                            }
                        }
                    }
                }
            }
        }
        if (!anyOutOfRange) {
            return false;
        }

        double factorU = 1.0;
        double factorV = 1.0;
        boolean scaled = false;
        JsonArr ts = root.getArray("texture_size");
        if (ts != null && ts.items.size() == 2) {
            double[] dims = new double[2];
            if (parseJsonDouble(ts.items.get(0), dims, 0)
                && parseJsonDouble(ts.items.get(1), dims, 1)
                && Double.isFinite(dims[0]) && Double.isFinite(dims[1])
                && dims[0] > 0.0 && dims[1] > 0.0
                && ((anyAbove16U && dims[0] > MAX_UV_COORD) || (anyAbove16V && dims[1] > MAX_UV_COORD))) {
                factorU = dims[0] > MAX_UV_COORD ? (MAX_UV_COORD / dims[0]) : 1.0;
                factorV = dims[1] > MAX_UV_COORD ? (MAX_UV_COORD / dims[1]) : 1.0;
                scaled = true;
            }
        }

        for (int ei = 0; ei < elements.items.size(); ei++) {
            JsonVal ev = elements.items.get(ei);
            if (!(ev instanceof JsonObj)) {
                continue;
            }
            JsonObj faces = ((JsonObj) ev).getObject("faces");
            if (faces == null || faces.fields.isEmpty()) {
                continue;
            }
            for (JsonVal fv : faces.fields.values()) {
                if (!(fv instanceof JsonObj)) {
                    continue;
                }
                JsonArr uv = ((JsonObj) fv).getArray("uv");
                if (!readUvQuad(uv, uvVals)) {
                    continue;
                }
                for (int k = 0; k < 4; k++) {
                    double orig = uvVals[k];
                    boolean out = !Double.isFinite(orig) || orig < MIN_UV_COORD || orig > MAX_UV_COORD;
                    if (!scaled && !out) {
                        continue;
                    }
                    double next;
                    if (Double.isNaN(orig) || orig == Double.NEGATIVE_INFINITY) {
                        next = MIN_UV_COORD;
                    } else if (orig == Double.POSITIVE_INFINITY) {
                        next = MAX_UV_COORD;
                    } else {
                        next = orig * ((k == 0 || k == 2) ? factorU : factorV);
                    }
                    if (next < MIN_UV_COORD) {
                        next = MIN_UV_COORD;
                    } else if (next > MAX_UV_COORD) {
                        next = MAX_UV_COORD;
                    }
                    uv.items.set(k, new JsonNum(formatUvNumber(next)));
                }
            }
        }
        return true;
    }

    private static boolean readUvQuad(JsonArr uv, double[] out) {
        if (uv == null || uv.items.size() != 4) {
            return false;
        }
        for (int k = 0; k < 4; k++) {
            if (!parseJsonDouble(uv.items.get(k), out, k)) {
                return false;
            }
        }
        return true;
    }

    private static boolean parseJsonDouble(JsonVal val, double[] out, int idx) {
        if (!(val instanceof JsonNum)) {
            return false;
        }
        try {
            out[idx] = Double.parseDouble(((JsonNum) val).raw);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String formatUvNumber(double v) {
        if (!Double.isFinite(v) || v <= MIN_UV_COORD) {
            return "0";
        }
        if (v >= MAX_UV_COORD) {
            return "16";
        }
        double rounded = Math.rint(v);
        if (v == rounded) {
            return Integer.toString((int) rounded);
        }
        return BigDecimal.valueOf(v).stripTrailingZeros().toPlainString();
    }

    private static boolean rewriteBlockAtlasItemTexturesFor26(
        Slot[] snap,
        String rel,
        JsonObj root,
        Set<String> outBlockAtlasItems
    ) {
        JsonObj textures = root.getObject("textures");
        if (textures == null || textures.fields.isEmpty()) {
            return false;
        }
        boolean isBlock = rel.startsWith(PFX_SPRITE_BLOCK);
        boolean shouldRewrite = isBlock;
        if (!isBlock && rel.startsWith(PFX_SPRITE_ITEM)) {
            boolean hasBlock = false;
            boolean hasItem = false;
            for (JsonVal v : textures.fields.values()) {
                String sprite = extractTextureSprite(v);
                if (sprite == null) {
                    continue;
                }
                if (canonicalSpriteHasPrefix(sprite, PFX_SPRITE_BLOCK)) {
                    hasBlock = true;
                } else {
                    String canonItem = canonicalItemTextureId(sprite);
                    if (canonItem != null && shouldAliasItemTextureForBlockAtlas(snap, canonItem)) {
                        hasItem = true;
                    }
                }
                if (hasBlock && hasItem) {
                    shouldRewrite = true;
                    break;
                }
            }
        }
        if (!shouldRewrite) {
            return false;
        }
        boolean changed = false;
        for (Map.Entry<String, JsonVal> e : textures.fields.entrySet()) {
            JsonVal v = e.getValue();
            if (v instanceof JsonStr) {
                String canon = canonicalItemTextureId(((JsonStr) v).value);
                if (canon != null && shouldAliasItemTextureForBlockAtlas(snap, canon)) {
                    if (outBlockAtlasItems != null) {
                        outBlockAtlasItems.add(canon);
                    }
                    e.setValue(new JsonStr(blockAtlasAliasForCanonicalItem(canon)));
                    changed = true;
                }
            } else if (v instanceof JsonObj) {
                JsonObj matObj = (JsonObj) v;
                String canon = canonicalItemTextureId(matObj.getString("sprite"));
                if (canon != null && shouldAliasItemTextureForBlockAtlas(snap, canon)) {
                    if (outBlockAtlasItems != null) {
                        outBlockAtlasItems.add(canon);
                    }
                    matObj.put("sprite", new JsonStr(blockAtlasAliasForCanonicalItem(canon)));
                    changed = true;
                }
            }
        }
        return changed;
    }

    private static String extractTextureSprite(JsonVal v) {
        if (v instanceof JsonStr) {
            return ((JsonStr) v).value;
        }
        if (v instanceof JsonObj) {
            return ((JsonObj) v).getString("sprite");
        }
        return null;
    }

    private static boolean canonicalSpriteHasPrefix(String rawTex, String spritePrefix) {
        if (rawTex == null || rawTex.isEmpty() || rawTex.charAt(0) == '#') {
            return false;
        }
        int colon = rawTex.indexOf(':');
        String sub = colon < 0 ? rawTex : rawTex.substring(colon + 1);
        return sub.startsWith(spritePrefix) && sub.length() > spritePrefix.length();
    }

    private static String canonicalItemTextureId(String rawTex) {
        if (rawTex == null || rawTex.isEmpty() || rawTex.charAt(0) == '#') {
            return null;
        }
        String ns;
        String sub;
        int colon = rawTex.indexOf(':');
        if (colon < 0) {
            ns = NS_MINECRAFT;
            sub = rawTex;
        } else {
            ns = rawTex.substring(0, colon);
            sub = rawTex.substring(colon + 1);
        }
        if (!sub.startsWith(PFX_SPRITE_ITEM) || sub.length() <= PFX_SPRITE_ITEM.length()) {
            return null;
        }
        String rest = sub.substring(PFX_SPRITE_ITEM.length());
        if (!isSafeNamespace(ns) || !isSafePath(rest)) {
            return null;
        }
        return ns + ":" + PFX_SPRITE_ITEM + rest;
    }

    private static String blockAtlasAliasForCanonicalItem(String canonicalItemTex) {
        int colon = canonicalItemTex.indexOf(':');
        String ns = canonicalItemTex.substring(0, colon);
        String rest = canonicalItemTex.substring(colon + 1 + PFX_SPRITE_ITEM.length());
        return ns + ":" + PFX_MARROW_ITEM_ALIAS + rest;
    }

    private static boolean shouldAliasItemTextureForBlockAtlas(Slot[] snap, String canonicalItemTex) {
        int colon = canonicalItemTex.indexOf(':');
        String ns = canonicalItemTex.substring(0, colon);
        if (NS_MINECRAFT.equals(ns)) {
            return true;
        }
        String sub = canonicalItemTex.substring(colon + 1);
        return containsCanonicalAcrossSlots(snap, PFX_ASSETS + ns + "/", ns + ":", PFX_TEXTURES + sub + SFX_PNG);
    }

    private static boolean ensureParticleTextureFor26(Slot[] snap, String namespace, String rel, JsonObj root) {
        JsonObj textures = root.getObject("textures");
        if (textures == null || textures.fields.containsKey("particle")) {
            return false;
        }
        String picked = pickBestTexture(textures);
        if (picked == null) {
            return false;
        }
        if (parentChainProvidesParticle(snap, namespace, rel, root.getString("parent"))) {
            return false;
        }
        textures.put("particle", new JsonStr(picked));
        return true;
    }

    private static boolean parentChainProvidesParticle(
        Slot[] snap,
        String selfNs,
        String selfRel,
        String initialParent
    ) {
        String cur = initialParent;
        Set<String> visited = null;
        String selfSub = selfRel.substring(0, selfRel.length() - SFX_JSON.length());
        for (int depth = 0; depth < MAX_MODEL_FLATTEN_DEPTH; depth++) {
            if (cur == null || cur.isEmpty()) {
                return false;
            }
            if (PARENT_BLOCK_BASE.equals(cur) || PARENT_MC_BLOCK_BASE.equals(cur)
                || PARENT_BLOCK_CUBE.equals(cur) || PARENT_MC_BLOCK_CUBE.equals(cur)) {
                return false;
            }
            String ns;
            String sub;
            int colon = cur.indexOf(':');
            if (colon < 0) {
                ns = NS_MINECRAFT;
                sub = cur;
            } else {
                ns = cur.substring(0, colon);
                sub = cur.substring(colon + 1);
            }
            if (NS_MINECRAFT.equals(ns)) {
                return true;
            }
            if (!isSafeNamespace(ns) || !isSafePath(sub)) {
                return true;
            }
            if (visited == null) {
                visited = new HashSet<String>();
                visited.add(selfNs + ":" + selfSub);
            }
            if (!visited.add(ns + ":" + sub)) {
                return true;
            }
            byte[] raw = lookupCanonicalAcrossSlots(snap, PFX_ASSETS + ns + "/", ns + ":", PFX_MODELS + sub + SFX_JSON);
            if (raw == null || raw.length == 0) {
                return true;
            }
            String text = decodeStrictUtf8(raw);
            if (text == null) {
                return true;
            }
            JsonVal parsed = new StrictJsonParser(text, MAX_MODEL_JSON_DEPTH).parse();
            if (!(parsed instanceof JsonObj)) {
                return true;
            }
            JsonObj pObj = (JsonObj) parsed;
            JsonObj pTex = pObj.getObject("textures");
            if (pTex != null && pTex.fields.containsKey("particle")) {
                return true;
            }
            String pLoader = pObj.getString("loader");
            if (pLoader != null && isNonMinecraftNamespaced(pLoader)) {
                return true;
            }
            cur = pObj.getString("parent");
        }
        return true;
    }

    private static boolean isSafeResourceRef(String ref) {
        if (ref == null || ref.isEmpty()) {
            return false;
        }
        int colon = ref.indexOf(':');
        if (colon < 0) {
            return isSafePath(ref);
        }
        return isSafeNamespace(ref.substring(0, colon)) && isSafePath(ref.substring(colon + 1));
    }

    private static TreeSet<String> collectBlockAtlasItemAliases(
        PublishedSlots pub,
        int mcVersion,
        Map<String, TreeSet<String>> clientMap
    ) {
        Slot[] snap = pub.slots;
        TreeSet<String> aliases = new TreeSet<String>();
        for (Map.Entry<String, TreeSet<String>> nsEntry : clientMap.entrySet()) {
            String ns = nsEntry.getKey();
            String dirPrefix = PFX_ASSETS + ns + "/";
            String colonPrefix = ns + ":";
            TreeSet<String> nsRels = nsEntry.getValue();
            boolean anyFallbacks = pub.hasModelFallbacks >= 0;
            for (String rel : nsRels) {
                if (!rel.endsWith(SFX_JSON) || rel.startsWith(PFX_MODELS_FALLBACK)) {
                    continue;
                }
                boolean isBlock = rel.startsWith(PFX_MODELS_BLOCK);
                boolean isItem = !isBlock && rel.startsWith(PFX_MODELS_ITEM);
                if (!isBlock && !isItem) {
                    continue;
                }
                byte[] raw = pub.devOverrides.isEmpty() ? null : pub.devOverrides.get(dirPrefix + rel);
                if (raw == null) {
                    raw = lookupCanonicalAcrossSlots(snap, dirPrefix, colonPrefix, rel);
                }
                if (raw == null || raw.length == 0) {
                    continue;
                }
                boolean hasEsc = containsAscii(raw, "\\/") || containsAscii(raw, "\\u");
                if (isBlock) {
                    if (!hasEsc && !containsAscii(raw, PFX_SPRITE_ITEM) && !mightNeedCustomModelRewrite(raw)
                        && !(anyFallbacks && nsRels.contains(PFX_MODELS_FALLBACK + rel.substring(PFX_MODELS.length())))) {
                        continue;
                    }
                } else {
                    if (!hasEsc && (!containsAscii(raw, PFX_SPRITE_ITEM) || !containsAscii(raw, PFX_SPRITE_BLOCK))
                        && !mightNeedCustomModelRewrite(raw)
                        && !(anyFallbacks && nsRels.contains(PFX_MODELS_FALLBACK + rel.substring(PFX_MODELS.length())))) {
                        continue;
                    }
                }
                normalizeClientModel(pub, mcVersion, ns, rel, raw, aliases);
            }
        }
        return aliases;
    }

    private static byte[] mergeBlocksAtlasSources(byte[] existingAtlas, TreeSet<String> blockAtlasItems) {
        JsonObj root = null;
        JsonArr sources = null;
        if (existingAtlas != null && existingAtlas.length > 0) {
            String text = decodeStrictUtf8(existingAtlas);
            if (text != null) {
                JsonVal parsed = new StrictJsonParser(text, MAX_MODEL_JSON_DEPTH).parse();
                if (parsed instanceof JsonObj) {
                    JsonObj obj = (JsonObj) parsed;
                    JsonArr existingSources = obj.getArray("sources");
                    if (existingSources != null) {
                        root = obj;
                        sources = existingSources;
                    }
                }
            }
        }
        if (root == null) {
            root = new JsonObj();
            sources = new JsonArr();
            root.put("sources", sources);
        }
        Set<String> existingSprites = new HashSet<String>();
        for (int i = 0; i < sources.items.size(); i++) {
            JsonVal v = sources.items.get(i);
            if (!(v instanceof JsonObj)) {
                continue;
            }
            JsonObj entry = (JsonObj) v;
            String sprite = entry.getString("sprite");
            if (sprite == null) {
                String type = entry.getString("type");
                if ("single".equals(type) || ATLAS_SOURCE_SINGLE.equals(type)) {
                    sprite = entry.getString("resource");
                }
            }
            String norm = normalizeResourceId(sprite);
            if (norm != null) {
                existingSprites.add(norm);
            }
        }
        for (String canonicalItem : blockAtlasItems) {
            String spriteAlias = blockAtlasAliasForCanonicalItem(canonicalItem);
            if (existingSprites.add(spriteAlias)) {
                JsonObj src = new JsonObj();
                src.put("type", new JsonStr(ATLAS_SOURCE_SINGLE));
                src.put("resource", new JsonStr(canonicalItem));
                src.put("sprite", new JsonStr(spriteAlias));
                sources.add(src);
            }
        }
        return serializeJson(root);
    }

    private static byte[] rewriteNeoForgeBucketParent(JsonObj root, boolean hasElements) {
        if (hasElements) {
            JsonObj copy = new JsonObj();
            for (Map.Entry<String, JsonVal> e : root.fields.entrySet()) {
                String k = e.getKey();
                if ("parent".equals(k)) {
                    copy.put("parent", new JsonStr(PARENT_MC_ITEM_GENERATED));
                } else if (!"loader".equals(k)) {
                    copy.put(k, e.getValue());
                }
            }
            return serializeJson(copy);
        }
        JsonObj texObj = root.getObject("textures");
        if (texObj != null && !texObj.fields.isEmpty()) {
            LinkedHashMap<String, String> texMap = extractTextures(texObj);
            if (resolveConcreteTexture(texMap, "layer0") != null) {
                JsonObj synth = new JsonObj();
                synth.put("parent", new JsonStr(PARENT_MC_ITEM_GENERATED));
                synth.put("textures", texObj);
                copyIfPresent(root, synth, "display");
                copyIfPresent(root, synth, "gui_light");
                return serializeJson(synth);
            }
            String base = resolveConcreteTexture(texMap, "base");
            String picked = base != null ? base : pickBestTexture(texObj);
            if (picked != null) {
                return synthesizeGeneratedItem(picked);
            }
        }
        return SYNTH_NEOFORGE_BUCKET_MODEL;
    }

    private static byte[] synthesizeGeneratedItem(String layer0) {
        if (TEX_MC_ITEM_BUCKET.equals(layer0)) {
            return SYNTH_NEOFORGE_BUCKET_MODEL;
        }
        JsonObj synth = new JsonObj();
        JsonObj tex = new JsonObj();
        synth.put("parent", new JsonStr(PARENT_MC_ITEM_GENERATED));
        tex.put("layer0", new JsonStr(layer0));
        synth.put("textures", tex);
        return serializeJson(synth);
    }

    private static byte[] synthesizeCubeAllBlock(String allTex) {
        JsonObj synth = new JsonObj();
        JsonObj tex = new JsonObj();
        synth.put("parent", new JsonStr(PARENT_MC_BLOCK_CUBE_ALL));
        tex.put("all", new JsonStr(allTex));
        synth.put("textures", tex);
        return serializeJson(synth);
    }

    private static String resolveFluidContainerTexture(
        Slot[] snap,
        int mcVersion,
        JsonObj root,
        String fallbackNs
    ) {
        JsonObj texObj = root.getObject("textures");
        if (texObj != null && !texObj.fields.isEmpty()) {
            LinkedHashMap<String, String> texMap = extractTextures(texObj);
            String base = resolveConcreteTexture(texMap, "base");
            if (base != null) {
                return base;
            }
            String layer0 = resolveConcreteTexture(texMap, "layer0");
            if (layer0 != null) {
                return layer0;
            }
        }
        String fluid = root.getString("fluid");
        if (fluid != null && !fluid.isEmpty()) {
            int colon = fluid.indexOf(':');
            String fNs = colon < 0 ? fallbackNs : fluid.substring(0, colon);
            String fId = colon < 0 ? fluid : fluid.substring(colon + 1);
            if (isSafeNamespace(fNs) && isSafePath(fId)) {
                if (findCanonicalAssetKey(snap, fNs, PFX_TEX_ITEM + fId + "_bucket" + SFX_PNG) != null) {
                    return fNs + ":item/" + fId + "_bucket";
                }
                if (mcVersion == HostAbi.MC_1_7_10) {
                    String legacy = probeLegacyFluidTexture(snap, fNs, fId);
                    if (legacy != null) {
                        return legacy;
                    }
                }
            }
        }
        return TEX_MC_ITEM_BUCKET;
    }

    private static String probeLegacyFluidTexture(Slot[] snap, String fNs, String fId) {
        String hit = probeFluidTexturePair(snap, fNs, fId);
        if (hit != null) {
            return hit;
        }
        if (fId.endsWith("_still") && findCanonicalAssetKey(snap, fNs, PFX_TEX_BLOCK + fId + SFX_PNG) != null) {
            return fNs + ":block/" + fId;
        }
        if (fId.startsWith("fluid_") && fId.length() > 6) {
            String core = fId.substring(6);
            if (isSafePath(core)) {
                hit = probeFluidTexturePair(snap, fNs, core);
                if (hit != null) {
                    return hit;
                }
                if (core.endsWith("_still")) {
                    if (findCanonicalAssetKey(snap, fNs, PFX_TEX_BLOCK + core + SFX_PNG) != null) {
                        return fNs + ":block/" + core;
                    }
                    if (core.length() > 6) {
                        String stem = core.substring(0, core.length() - 6);
                        if (isSafePath(stem)) {
                            return probeFluidTexturePair(snap, fNs, stem);
                        }
                    }
                }
            }
        }
        return null;
    }

    private static String probeFluidTexturePair(Slot[] snap, String fNs, String id) {
        if (findCanonicalAssetKey(snap, fNs, PFX_TEX_LIQUID + id + SFX_PNG) != null) {
            return fNs + ":liquid/" + id;
        }
        if (findCanonicalAssetKey(snap, fNs, PFX_TEX_BLOCK + id + "_still" + SFX_PNG) != null) {
            return fNs + ":block/" + id + "_still";
        }
        return null;
    }

    private static JsonObj flattenCustomModel(
        Slot[] snap,
        int mcVersion,
        JsonObj root,
        String namespace,
        Set<String> visiting
    ) {
        ResolvedModel rm = resolveModelNode(snap, mcVersion, root, namespace, visiting, 0);
        if (rm == null || (rm.elements.isEmpty() && rm.parentRef == null)) {
            return null;
        }
        JsonObj out = new JsonObj();
        if (rm.parentRef != null) {
            out.put("parent", new JsonStr(rm.parentRef));
        } else {
            String rootParent = root.getString("parent");
            if (PARENT_BLOCK_BASE.equals(rootParent) || PARENT_MC_BLOCK_BASE.equals(rootParent)) {
                out.put("parent", new JsonStr(rootParent));
            }
        }
        copyIfPresent(root, out, "ambientocclusion");
        copyIfPresent(root, out, "gui_light");
        copyIfPresent(root, out, "display");
        copyIfPresent(root, out, "render_type");
        if (!rm.textures.isEmpty()) {
            JsonObj texOut = new JsonObj();
            for (Map.Entry<String, String> e : rm.textures.entrySet()) {
                texOut.put(e.getKey(), new JsonStr(e.getValue()));
            }
            out.put("textures", texOut);
        }
        if (!rm.elements.isEmpty()) {
            JsonArr elemsOut = new JsonArr();
            for (int i = 0; i < rm.elements.size(); i++) {
                elemsOut.add(rm.elements.get(i));
            }
            out.put("elements", elemsOut);
        }
        return out;
    }

    private static ResolvedModel resolveModelNode(
        Slot[] snap,
        int mcVersion,
        JsonObj node,
        String currentNs,
        Set<String> visiting,
        int depth
    ) {
        if (depth > MAX_MODEL_FLATTEN_DEPTH) {
            return null;
        }
        String loader = node.getString("loader");
        if (LOADER_NEOFORGE_FLUID_CONTAINER.equals(loader)) {
            LinkedHashMap<String, String> tex = new LinkedHashMap<String, String>();
            tex.put("layer0", resolveFluidContainerTexture(snap, mcVersion, node, currentNs));
            return new ResolvedModel(PARENT_MC_ITEM_GENERATED, tex, Collections.<JsonObj>emptyList());
        }
        if (LOADER_NEOFORGE_SEPARATE_TRANSFORMS.equals(loader)) {
            return resolveSeparateTransforms(snap, mcVersion, node, currentNs, visiting, depth);
        }
        if (LOADER_NEOFORGE_COMPOSITE.equals(loader) && node.getObject("children") != null) {
            return resolveCompositeChildren(snap, mcVersion, node, currentNs, visiting, depth);
        }
        if (loader != null && isNonMinecraftNamespaced(loader)) {
            JsonArr elems = node.getArray("elements");
            if (elems == null || elems.items.isEmpty()) {
                return null;
            }
            return new ResolvedModel(null, extractTextures(node.getObject("textures")), extractElements(elems));
        }

        LinkedHashMap<String, String> ownTex = extractTextures(node.getObject("textures"));
        List<JsonObj> ownElems = extractElements(node.getArray("elements"));
        String parent = node.getString("parent");
        String parentRef = null;
        LinkedHashMap<String, String> mergedTex = new LinkedHashMap<String, String>();
        List<JsonObj> mergedElems = ownElems;

        if (parent != null && !parent.isEmpty()) {
            if (PARENT_BUILTIN_ENTITY.equals(parent)) {
                return null;
            }
            if (PARENT_NEOFORGE_BUCKET.equals(parent)) {
                if (mergedElems.isEmpty()) {
                    parentRef = PARENT_MC_ITEM_GENERATED;
                }
                mergedTex.put("layer0", TEX_MC_ITEM_BUCKET);
            } else if (!PARENT_BLOCK_BASE.equals(parent) && !PARENT_MC_BLOCK_BASE.equals(parent)) {
                ResolvedModel base = loadAndResolveRef(snap, mcVersion, parent, currentNs, visiting, depth + 1, true);
                if (base == null) {
                    return null;
                }
                mergedTex.putAll(base.textures);
                if (mergedElems.isEmpty()) {
                    mergedElems = base.elements;
                    parentRef = base.parentRef;
                }
            }
        }
        mergedTex.putAll(ownTex);
        resolveTextureAliases(mergedTex);
        if (mergedElems.isEmpty() && parentRef == null) {
            return null;
        }
        return new ResolvedModel(parentRef, mergedTex, mergedElems);
    }

    private static ResolvedModel resolveSeparateTransforms(
        Slot[] snap,
        int mcVersion,
        JsonObj node,
        String currentNs,
        Set<String> visiting,
        int depth
    ) {
        ResolvedModel hit = resolveBranchVal(snap, mcVersion, node.get("base"), currentNs, visiting, depth + 1, true);
        if (hit == null) {
            JsonObj perspectives = node.getObject("perspectives");
            if (perspectives != null) {
                hit = resolveBranchVal(snap, mcVersion, perspectives.get("gui"), currentNs, visiting, depth + 1, true);
                if (hit == null) {
                    for (Map.Entry<String, JsonVal> e : perspectives.fields.entrySet()) {
                        if (!"gui".equals(e.getKey())) {
                            hit = resolveBranchVal(snap, mcVersion, e.getValue(), currentNs, visiting, depth + 1, true);
                            if (hit != null) {
                                break;
                            }
                        }
                    }
                }
            }
        }
        if (hit == null) {
            JsonObj children = node.getObject("children");
            if (children != null) {
                for (JsonVal v : children.fields.values()) {
                    hit = resolveBranchVal(snap, mcVersion, v, currentNs, visiting, depth + 1, true);
                    if (hit != null) {
                        break;
                    }
                }
            }
        }
        if (hit == null) {
            return null;
        }
        LinkedHashMap<String, String> rootTex = extractTextures(node.getObject("textures"));
        if (rootTex.isEmpty()) {
            return hit;
        }
        LinkedHashMap<String, String> merged = new LinkedHashMap<String, String>(rootTex);
        merged.putAll(hit.textures);
        resolveTextureAliases(merged);
        return new ResolvedModel(hit.parentRef, merged, hit.elements);
    }

    private static ResolvedModel resolveBranchVal(
        Slot[] snap,
        int mcVersion,
        JsonVal branch,
        String currentNs,
        Set<String> visiting,
        int depth,
        boolean allowExternalVanilla
    ) {
        ResolvedModel rm = null;
        if (branch instanceof JsonObj) {
            rm = resolveModelNode(snap, mcVersion, (JsonObj) branch, currentNs, visiting, depth);
        } else if (branch instanceof JsonStr) {
            rm = loadAndResolveRef(snap, mcVersion, ((JsonStr) branch).value, currentNs, visiting, depth, allowExternalVanilla);
        }
        return (rm != null && (!rm.elements.isEmpty() || rm.parentRef != null)) ? rm : null;
    }

    private static ResolvedModel resolveCompositeChildren(
        Slot[] snap,
        int mcVersion,
        JsonObj node,
        String currentNs,
        Set<String> visiting,
        int depth
    ) {
        JsonObj children = node.getObject("children");
        if (children == null || children.fields.isEmpty()) {
            return null;
        }
        LinkedHashMap<String, String> rootTex = extractTextures(node.getObject("textures"));
        List<String> order = new ArrayList<String>(children.fields.size());
        Set<String> seen = new HashSet<String>();
        JsonArr renderOrder = node.getArray("item_render_order");
        if (renderOrder != null) {
            for (int i = 0; i < renderOrder.items.size(); i++) {
                JsonVal v = renderOrder.items.get(i);
                if (v instanceof JsonStr) {
                    String name = ((JsonStr) v).value;
                    if (children.fields.containsKey(name) && seen.add(name)) {
                        order.add(name);
                    }
                }
            }
        }
        for (String name : children.fields.keySet()) {
            if (seen.add(name)) {
                order.add(name);
            }
        }

        List<ResolvedModel> parts = new ArrayList<ResolvedModel>(order.size());
        for (int i = 0; i < order.size(); i++) {
            JsonVal childVal = children.get(order.get(i));
            if (!(childVal instanceof JsonObj)) {
                continue;
            }
            ResolvedModel part = resolveModelNode(snap, mcVersion, (JsonObj) childVal, currentNs, visiting, depth + 1);
            if (part != null && (!part.elements.isEmpty() || part.parentRef != null)) {
                parts.add(part);
            }
        }
        if (parts.isEmpty()) {
            return null;
        }
        if (parts.size() == 1) {
            ResolvedModel only = parts.get(0);
            LinkedHashMap<String, String> merged = new LinkedHashMap<String, String>(rootTex);
            merged.putAll(only.textures);
            resolveTextureAliases(merged);
            return new ResolvedModel(only.parentRef, merged, only.elements);
        }

        LinkedHashMap<String, String> mergedTex = new LinkedHashMap<String, String>();
        List<JsonObj> mergedElems = new ArrayList<JsonObj>();
        String particle = resolveConcreteTexture(rootTex, "particle");
        for (int i = 0; i < parts.size(); i++) {
            ResolvedModel part = parts.get(i);
            List<JsonObj> partElems = part.elements;
            if (partElems.isEmpty() && part.parentRef != null) {
                partElems = expandVanillaCubeParent(part.parentRef);
            }
            if (partElems.isEmpty()) {
                continue;
            }
            String prefix = "c" + i + "_";
            LinkedHashMap<String, String> effTex = new LinkedHashMap<String, String>(rootTex);
            effTex.putAll(part.textures);
            resolveTextureAliases(effTex);
            for (Map.Entry<String, String> e : effTex.entrySet()) {
                mergedTex.put(prefix + e.getKey(), e.getValue());
                if (particle == null && "particle".equals(e.getKey()) && !e.getValue().startsWith("#")) {
                    particle = e.getValue();
                }
            }
            for (int ei = 0; ei < partElems.size(); ei++) {
                mergedElems.add(rewriteElementTextures(partElems.get(ei), prefix));
            }
        }
        if (mergedElems.isEmpty()) {
            return null;
        }
        if (particle == null) {
            for (String v : mergedTex.values()) {
                if (v != null && !v.isEmpty() && !v.startsWith("#")) {
                    particle = v;
                    break;
                }
            }
        }
        if (particle != null) {
            mergedTex.put("particle", particle);
        }
        return new ResolvedModel(null, mergedTex, mergedElems);
    }

    private static ResolvedModel loadAndResolveRef(
        Slot[] snap,
        int mcVersion,
        String ref,
        String currentNs,
        Set<String> visiting,
        int depth,
        boolean allowExternalVanilla
    ) {
        if (ref == null || ref.isEmpty() || depth > MAX_MODEL_FLATTEN_DEPTH) {
            return null;
        }
        String ns;
        String sub;
        int colon = ref.indexOf(':');
        if (colon < 0) {
            ns = NS_MINECRAFT;
            sub = ref;
        } else {
            ns = ref.substring(0, colon);
            sub = ref.substring(colon + 1);
        }
        if (!isSafeNamespace(ns) || !isSafePath(sub)) {
            return null;
        }
        String targetPath = PFX_MODELS + sub + SFX_JSON;
        byte[] bytes = lookupCanonicalAcrossSlots(snap, PFX_ASSETS + ns + "/", ns + ":", targetPath);
        if (bytes == null) {
            if (allowExternalVanilla && NS_MINECRAFT.equals(ns)) {
                return new ResolvedModel(ref, new LinkedHashMap<String, String>(), Collections.<JsonObj>emptyList());
            }
            return null;
        }
        String visitKey = ns + ":" + targetPath;
        if (!visiting.add(visitKey)) {
            return null;
        }
        try {
            String text = decodeStrictUtf8(bytes);
            if (text == null) {
                return null;
            }
            JsonVal parsed = new StrictJsonParser(text, MAX_MODEL_JSON_DEPTH).parse();
            if (!(parsed instanceof JsonObj)) {
                return null;
            }
            return resolveModelNode(snap, mcVersion, (JsonObj) parsed, ns, visiting, depth);
        } finally {
            visiting.remove(visitKey);
        }
    }

    private static List<JsonObj> expandVanillaCubeParent(String parentRef) {
        String p = parentRef.startsWith("minecraft:") ? parentRef.substring("minecraft:".length()) : parentRef;
        String down;
        String up;
        String north;
        String south;
        String west;
        String east;
        if ("block/cube_all".equals(p)) {
            down = up = north = south = west = east = "#all";
        } else if ("block/cube".equals(p)) {
            down = "#down";
            up = "#up";
            north = "#north";
            south = "#south";
            west = "#west";
            east = "#east";
        } else if ("block/cube_column".equals(p)) {
            down = up = "#end";
            north = south = west = east = "#side";
        } else if ("block/orientable".equals(p)) {
            down = up = "#top";
            north = "#front";
            south = west = east = "#side";
        } else {
            return Collections.emptyList();
        }
        JsonObj elem = new JsonObj();
        elem.put("from", numArray3(0, 0, 0));
        elem.put("to", numArray3(16, 16, 16));
        JsonObj faces = new JsonObj();
        faces.put("down", cubeFace(down, "down"));
        faces.put("up", cubeFace(up, "up"));
        faces.put("north", cubeFace(north, "north"));
        faces.put("south", cubeFace(south, "south"));
        faces.put("west", cubeFace(west, "west"));
        faces.put("east", cubeFace(east, "east"));
        elem.put("faces", faces);
        return Collections.singletonList(elem);
    }

    private static JsonArr numArray3(int a, int b, int c) {
        JsonArr arr = new JsonArr();
        arr.add(new JsonNum(Integer.toString(a)));
        arr.add(new JsonNum(Integer.toString(b)));
        arr.add(new JsonNum(Integer.toString(c)));
        return arr;
    }

    private static JsonObj cubeFace(String texture, String cullface) {
        JsonObj f = new JsonObj();
        f.put("texture", new JsonStr(texture));
        f.put("cullface", new JsonStr(cullface));
        return f;
    }

    private static JsonObj rewriteElementTextures(JsonObj elem, String prefix) {
        JsonObj copy = new JsonObj();
        for (Map.Entry<String, JsonVal> e : elem.fields.entrySet()) {
            String k = e.getKey();
            if ("neoforge_data".equals(k)) {
                continue;
            }
            if ("faces".equals(k) && e.getValue() instanceof JsonObj) {
                JsonObj srcFaces = (JsonObj) e.getValue();
                JsonObj dstFaces = new JsonObj();
                for (Map.Entry<String, JsonVal> fe : srcFaces.fields.entrySet()) {
                    if (fe.getValue() instanceof JsonObj) {
                        JsonObj srcFace = (JsonObj) fe.getValue();
                        JsonObj dstFace = new JsonObj();
                        for (Map.Entry<String, JsonVal> ffe : srcFace.fields.entrySet()) {
                            if ("texture".equals(ffe.getKey()) && ffe.getValue() instanceof JsonStr) {
                                String tv = ((JsonStr) ffe.getValue()).value;
                                if (tv.startsWith("#") && tv.length() > 1) {
                                    dstFace.put("texture", new JsonStr("#" + prefix + tv.substring(1)));
                                } else {
                                    dstFace.put("texture", ffe.getValue());
                                }
                            } else if (!"neoforge_data".equals(ffe.getKey())) {
                                dstFace.put(ffe.getKey(), ffe.getValue());
                            }
                        }
                        dstFaces.put(fe.getKey(), dstFace);
                    }
                }
                copy.put("faces", dstFaces);
            } else {
                copy.put(k, e.getValue());
            }
        }
        return copy;
    }

    private static LinkedHashMap<String, String> extractTextures(JsonObj texObj) {
        LinkedHashMap<String, String> out = new LinkedHashMap<String, String>();
        if (texObj == null) {
            return out;
        }
        for (Map.Entry<String, JsonVal> e : texObj.fields.entrySet()) {
            if (e.getValue() instanceof JsonStr) {
                String v = ((JsonStr) e.getValue()).value;
                if (!v.isEmpty()) {
                    out.put(e.getKey(), v);
                }
            }
        }
        return out;
    }

    private static List<JsonObj> extractElements(JsonArr elems) {
        if (elems == null || elems.items.isEmpty()) {
            return Collections.emptyList();
        }
        List<JsonObj> out = new ArrayList<JsonObj>(elems.items.size());
        for (int i = 0; i < elems.items.size(); i++) {
            JsonVal v = elems.items.get(i);
            if (v instanceof JsonObj) {
                out.add((JsonObj) v);
            }
        }
        return out;
    }

    private static void resolveTextureAliases(LinkedHashMap<String, String> tex) {
        for (Map.Entry<String, String> e : tex.entrySet()) {
            String cur = e.getValue();
            int hops = 0;
            while (cur != null && cur.startsWith("#") && cur.length() > 1 && hops < MAX_MODEL_FLATTEN_DEPTH) {
                String next = tex.get(cur.substring(1));
                if (next == null || next.equals(cur)) {
                    break;
                }
                cur = next;
                hops++;
            }
            if (cur != null && !cur.equals(e.getValue())) {
                e.setValue(cur);
            }
        }
    }

    private static String resolveConcreteTexture(Map<String, String> tex, String key) {
        return resolveConcreteTexture(tex, key, MAX_MODEL_FLATTEN_DEPTH);
    }

    private static String resolveConcreteTexture(Map<String, String> tex, String key, int maxHops) {
        String cur = tex.get(key);
        int hops = 0;
        while (cur != null && cur.startsWith("#") && cur.length() > 1 && hops < maxHops) {
            cur = tex.get(cur.substring(1));
            hops++;
        }
        return (cur != null && !cur.isEmpty() && !cur.startsWith("#")) ? cur : null;
    }

    private static String pickBestTexture(JsonObj texObj) {
        if (texObj == null || texObj.fields.isEmpty()) {
            return null;
        }
        LinkedHashMap<String, String> map = extractTextures(texObj);
        for (int i = 0; i < PREFERRED_TEXTURE_KEYS.length; i++) {
            String hit = resolveConcreteTexture(map, PREFERRED_TEXTURE_KEYS[i]);
            if (hit != null) {
                return hit;
            }
        }
        for (String key : map.keySet()) {
            String hit = resolveConcreteTexture(map, key);
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    private static void copyIfPresent(JsonObj src, JsonObj dst, String key) {
        JsonVal v = src.get(key);
        if (v != null) {
            dst.put(key, v);
        }
    }

    private static byte[] serializeJson(JsonVal val) {
        StringBuilder sb = new StringBuilder(256);
        writeJson(sb, val);
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void writeJson(StringBuilder sb, JsonVal val) {
        if (val instanceof JsonObj) {
            JsonObj obj = (JsonObj) val;
            sb.append('{');
            boolean first = true;
            for (Map.Entry<String, JsonVal> e : obj.fields.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append('"');
                appendJsonEscaped(sb, e.getKey());
                sb.append("\":");
                writeJson(sb, e.getValue());
            }
            sb.append('}');
        } else if (val instanceof JsonArr) {
            JsonArr arr = (JsonArr) val;
            sb.append('[');
            for (int i = 0; i < arr.items.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                writeJson(sb, arr.items.get(i));
            }
            sb.append(']');
        } else if (val instanceof JsonStr) {
            sb.append('"');
            appendJsonEscaped(sb, ((JsonStr) val).value);
            sb.append('"');
        } else if (val instanceof JsonNum) {
            sb.append(((JsonNum) val).raw);
        } else if (val instanceof JsonBool) {
            sb.append(((JsonBool) val).value ? "true" : "false");
        } else {
            sb.append("null");
        }
    }

    private static final class ResolvedModel {
        final String parentRef;
        final LinkedHashMap<String, String> textures;
        final List<JsonObj> elements;

        ResolvedModel(String parentRef, LinkedHashMap<String, String> textures, List<JsonObj> elements) {
            this.parentRef = parentRef;
            this.textures = textures;
            this.elements = elements;
        }
    }

    private abstract static class JsonVal {
    }

    private static final class JsonNull extends JsonVal {
        static final JsonNull INSTANCE = new JsonNull();
    }

    private static final class JsonBool extends JsonVal {
        static final JsonBool TRUE = new JsonBool(true);
        static final JsonBool FALSE = new JsonBool(false);
        final boolean value;

        private JsonBool(boolean value) {
            this.value = value;
        }
    }

    private static final class JsonNum extends JsonVal {
        final String raw;

        JsonNum(String raw) {
            this.raw = raw;
        }
    }

    private static final class JsonStr extends JsonVal {
        final String value;

        JsonStr(String value) {
            this.value = value;
        }
    }

    private static final class JsonArr extends JsonVal {
        final List<JsonVal> items = new ArrayList<JsonVal>();

        void add(JsonVal v) {
            items.add(v);
        }
    }

    private static final class JsonObj extends JsonVal {
        final LinkedHashMap<String, JsonVal> fields = new LinkedHashMap<String, JsonVal>();

        void put(String k, JsonVal v) {
            fields.put(k, v);
        }

        JsonVal get(String k) {
            return fields.get(k);
        }

        String getString(String k) {
            JsonVal v = fields.get(k);
            return v instanceof JsonStr ? ((JsonStr) v).value : null;
        }

        JsonObj getObject(String k) {
            JsonVal v = fields.get(k);
            return v instanceof JsonObj ? (JsonObj) v : null;
        }

        JsonArr getArray(String k) {
            JsonVal v = fields.get(k);
            return v instanceof JsonArr ? (JsonArr) v : null;
        }
    }

    /** Strict RFC 8259 recursive-descent JSON parser with bounded depth for model normalization. */
    private static final class StrictJsonParser {
        private final String s;
        private final int len;
        private final int maxDepth;
        private int pos;
        private boolean invalid;
        private boolean empty;
        private boolean trailing;
        private boolean depthExceeded;

        StrictJsonParser(String s, int maxDepth) {
            this.s = s;
            this.len = s.length();
            this.maxDepth = maxDepth;
        }

        JsonVal parse() {
            skipWs();
            if (pos >= len) {
                empty = true;
                return null;
            }
            JsonVal v = parseValue(0);
            if (invalid) {
                return null;
            }
            skipWs();
            if (pos != len) {
                trailing = true;
                return null;
            }
            return v;
        }

        String describeError() {
            if (empty) {
                return "empty file";
            }
            if (depthExceeded) {
                return "nesting depth exceeds " + maxDepth + " at " + formatLineCol(pos);
            }
            if (trailing) {
                return "unexpected trailing content at " + formatLineCol(pos);
            }
            if (pos >= len) {
                return "unexpected end of input at " + formatLineCol(len);
            }
            return "syntax error at " + formatLineCol(pos);
        }

        private String formatLineCol(int offset) {
            int end = Math.max(0, Math.min(offset, len));
            int line = 1;
            int col = 1;
            for (int i = 0; i < end; i++) {
                char c = s.charAt(i);
                if (c == '\n') {
                    line++;
                    col = 1;
                } else if (c == '\r') {
                    line++;
                    col = 1;
                    if (i + 1 < end && s.charAt(i + 1) == '\n') {
                        i++;
                    }
                } else {
                    col++;
                }
            }
            return "line " + line + " column " + col;
        }

        private JsonVal parseValue(int depth) {
            if (depth > maxDepth) {
                depthExceeded = true;
                invalid = true;
                return null;
            }
            if (pos >= len) {
                invalid = true;
                return null;
            }
            char c = s.charAt(pos);
            if (c == '{') {
                return parseObject(depth);
            }
            if (c == '[') {
                return parseArray(depth);
            }
            if (c == '"') {
                String str = readString();
                if (str == null) {
                    invalid = true;
                    return null;
                }
                return new JsonStr(str);
            }
            if (c == 't' && s.startsWith("true", pos)) {
                pos += 4;
                return JsonBool.TRUE;
            }
            if (c == 'f' && s.startsWith("false", pos)) {
                pos += 5;
                return JsonBool.FALSE;
            }
            if (c == 'n' && s.startsWith("null", pos)) {
                pos += 4;
                return JsonNull.INSTANCE;
            }
            if (c == '-' || (c >= '0' && c <= '9')) {
                return readNumber();
            }
            invalid = true;
            return null;
        }

        private JsonObj parseObject(int depth) {
            pos++;
            skipWs();
            JsonObj obj = new JsonObj();
            if (pos < len && s.charAt(pos) == '}') {
                pos++;
                return obj;
            }
            while (pos < len) {
                if (s.charAt(pos) != '"') {
                    invalid = true;
                    return null;
                }
                String key = readString();
                if (key == null) {
                    invalid = true;
                    return null;
                }
                skipWs();
                if (pos >= len || s.charAt(pos) != ':') {
                    invalid = true;
                    return null;
                }
                pos++;
                skipWs();
                JsonVal val = parseValue(depth + 1);
                if (invalid) {
                    return null;
                }
                obj.put(key, val);
                skipWs();
                if (pos >= len) {
                    invalid = true;
                    return null;
                }
                char c = s.charAt(pos);
                if (c == ',') {
                    pos++;
                    skipWs();
                } else if (c == '}') {
                    pos++;
                    return obj;
                } else {
                    invalid = true;
                    return null;
                }
            }
            invalid = true;
            return null;
        }

        private JsonArr parseArray(int depth) {
            pos++;
            skipWs();
            JsonArr arr = new JsonArr();
            if (pos < len && s.charAt(pos) == ']') {
                pos++;
                return arr;
            }
            while (pos < len) {
                JsonVal val = parseValue(depth + 1);
                if (invalid) {
                    return null;
                }
                arr.add(val);
                skipWs();
                if (pos >= len) {
                    invalid = true;
                    return null;
                }
                char c = s.charAt(pos);
                if (c == ',') {
                    pos++;
                    skipWs();
                } else if (c == ']') {
                    pos++;
                    return arr;
                } else {
                    invalid = true;
                    return null;
                }
            }
            invalid = true;
            return null;
        }

        private String readString() {
            pos++;
            int start = pos;
            StringBuilder sb = null;
            while (pos < len) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb != null ? sb.toString() : s.substring(start, pos - 1);
                }
                if (c == '\\') {
                    if (pos >= len) {
                        return null;
                    }
                    if (sb == null) {
                        sb = new StringBuilder(pos - start + 16);
                        sb.append(s, start, pos - 1);
                    }
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > len) {
                                return null;
                            }
                            int code = 0;
                            for (int i = 0; i < 4; i++) {
                                int d = Character.digit(s.charAt(pos++), 16);
                                if (d < 0) {
                                    return null;
                                }
                                code = (code << 4) | d;
                            }
                            sb.append((char) code);
                            break;
                        default:
                            return null;
                    }
                } else if (c < 0x20) {
                    return null;
                } else if (sb != null) {
                    sb.append(c);
                }
            }
            return null;
        }

        private JsonNum readNumber() {
            int start = pos;
            if (s.charAt(pos) == '-') {
                pos++;
                if (pos >= len) {
                    invalid = true;
                    return null;
                }
            }
            char c = s.charAt(pos);
            if (c == '0') {
                pos++;
            } else if (c >= '1' && c <= '9') {
                pos++;
                while (pos < len && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
            } else {
                invalid = true;
                return null;
            }
            if (pos < len && s.charAt(pos) == '.') {
                pos++;
                if (pos >= len || s.charAt(pos) < '0' || s.charAt(pos) > '9') {
                    invalid = true;
                    return null;
                }
                while (pos < len && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
            }
            if (pos < len && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                pos++;
                if (pos < len && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) {
                    pos++;
                }
                if (pos >= len || s.charAt(pos) < '0' || s.charAt(pos) > '9') {
                    invalid = true;
                    return null;
                }
                while (pos < len && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
            }
            return new JsonNum(s.substring(start, pos));
        }

        private void skipWs() {
            while (pos < len) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    return;
                }
            }
        }
    }

    private record CachedDigest(long reqHash, String hex) {}

    private static final class IndexSnapshot {
        final PublishedSlots published;
        volatile CachedDigest cachedServerDataDigest;
        final Slot[] slots;
        final Set<String> clientNamespaces;
        final Set<String> serverNamespaces;
        final Map<String, String[]> clientPaths;
        final Map<String, String[]> serverPaths;
        final Set<String> excludedServerKeys;
        final Map<String, String> unloadedServerDataReasons;
        final Map<String, byte[]> synthesizedServerData;
        final Map<String, byte[]> synthesizedClientAssets;
        final int skippedInvalidEntries;
        final int deferredServerDataEntries;
        final byte[] mergedBlocksAtlas;

        IndexSnapshot(
            PublishedSlots published,
            Set<String> clientNamespaces,
            Set<String> serverNamespaces,
            Map<String, String[]> clientPaths,
            Map<String, String[]> serverPaths,
            Set<String> excludedServerKeys,
            Map<String, String> unloadedServerDataReasons,
            Map<String, byte[]> synthesizedServerData,
            Map<String, byte[]> synthesizedClientAssets,
            int skippedInvalidEntries,
            int deferredServerDataEntries,
            byte[] mergedBlocksAtlas
        ) {
            this.published = published;
            this.slots = published.slots;
            this.clientNamespaces = clientNamespaces;
            this.serverNamespaces = serverNamespaces;
            this.clientPaths = clientPaths;
            this.serverPaths = serverPaths;
            this.excludedServerKeys = excludedServerKeys;
            this.unloadedServerDataReasons = unloadedServerDataReasons;
            this.synthesizedServerData = synthesizedServerData;
            this.synthesizedClientAssets = synthesizedClientAssets;
            this.skippedInvalidEntries = skippedInvalidEntries;
            this.deferredServerDataEntries = deferredServerDataEntries;
            this.mergedBlocksAtlas = mergedBlocksAtlas;
        }
    }

    /**
     * Read-only SoA view over one mounted {@code SECT_ASSET_VFS} + {@code SECT_DATA_ARENA}.
     * Layout for {@code N} entries (stride 32 B, matching {@code packages/core/pack/lib.blood}):
     * {@code hash: u64[N]} (0), {@code path_off: u32[N]} (8N), {@code path_len: u32[N]} (12N),
     * {@code data_off: u64[N]} (16N), {@code data_len: u32[N]} (24N), {@code flags: u32[N]} (28N).
     */
    private abstract static class Slot {
        final int count;
        final long pathOffBase;
        final long pathLenBase;
        final long dataOffBase;
        final long dataLenBase;
        final Set<String> contentItemIds;
        final Set<String> contentBlockIds;
        final Set<String> contentEntityIds;
        final McntDefs.EnchantmentDef[] contentEnchantments;
        final McntDefs.BlockDef[] contentBlockBases;
        final Map<String, McntDefs.BlockDef> contentBlockDefs;

        Slot(
            int count,
            Set<String> contentItemIds,
            Set<String> contentBlockIds,
            Set<String> contentEntityIds,
            McntDefs.EnchantmentDef[] contentEnchantments,
            McntDefs.BlockDef[] contentBlockBases,
            Map<String, McntDefs.BlockDef> contentBlockDefs
        ) {
            this.count = count;
            long n = count;
            this.pathOffBase = 8L * n;
            this.pathLenBase = 12L * n;
            this.dataOffBase = 16L * n;
            this.dataLenBase = 24L * n;
            this.contentItemIds = contentItemIds;
            this.contentBlockIds = contentBlockIds;
            this.contentEntityIds = contentEntityIds;
            this.contentEnchantments = contentEnchantments;
            this.contentBlockBases = contentBlockBases;
            this.contentBlockDefs = contentBlockDefs;
        }

        abstract long hashAt(int idx);
        abstract long pathOffAt(int idx);
        abstract long pathLenAt(int idx);
        abstract long dataOffAt(int idx);
        abstract long dataLenAt(int idx);
        abstract long arenaLength();
        abstract boolean pathEquals(long arenaOff, byte[] expected);
        abstract byte[] copySlice(long arenaOff, int len);

        final void verifySortedHashes() {
            if (count <= 1) {
                return;
            }
            long prev = hashAt(0);
            for (int i = 1; i < count; i++) {
                long cur = hashAt(i);
                if (Long.compareUnsigned(cur, prev) < 0) {
                    throw new IllegalArgumentException(
                        "SECT_ASSET_VFS is not sorted at index " + i
                            + " (prev=0x" + Long.toUnsignedString(prev, 16)
                            + ", cur=0x" + Long.toUnsignedString(cur, 16) + ")"
                    );
                }
                prev = cur;
            }
        }

        final int findMatchIndex(byte[] keyUtf8, long targetHash) {
            int lo = 0;
            int hi = count;
            while (lo < hi) {
                int mid = lo + ((hi - lo) >>> 1);
                long h = hashAt(mid);
                if (Long.compareUnsigned(h, targetHash) < 0) {
                    lo = mid + 1;
                } else {
                    hi = mid;
                }
            }
            long arenaLen = arenaLength();
            int wantLen = keyUtf8.length;
            while (lo < count && hashAt(lo) == targetHash) {
                long pLen = pathLenAt(lo);
                if (pLen == wantLen) {
                    long pOff = pathOffAt(lo);
                    if (Long.compareUnsigned(pOff, arenaLen) <= 0
                        && Long.compareUnsigned(pLen, arenaLen - pOff) <= 0
                        && pathEquals(pOff, keyUtf8)) {
                        return lo;
                    }
                }
                lo++;
            }
            return -1;
        }

        final boolean contains(byte[] keyUtf8, long targetHash) {
            int idx = findMatchIndex(keyUtf8, targetHash);
            if (idx < 0) {
                return false;
            }
            long arenaLen = arenaLength();
            long dOff = dataOffAt(idx);
            long dLen = dataLenAt(idx);
            return Long.compareUnsigned(dOff, arenaLen) <= 0
                && Long.compareUnsigned(dLen, arenaLen - dOff) <= 0
                && Long.compareUnsigned(dLen, MAX_SECTION_BYTES) <= 0;
        }

        final byte[] lookup(byte[] keyUtf8, long targetHash) {
            int idx = findMatchIndex(keyUtf8, targetHash);
            if (idx < 0) {
                return null;
            }
            long arenaLen = arenaLength();
            long dOff = dataOffAt(idx);
            long dLen = dataLenAt(idx);
            if (Long.compareUnsigned(dOff, arenaLen) > 0
                || Long.compareUnsigned(dLen, arenaLen - dOff) > 0
                || Long.compareUnsigned(dLen, MAX_SECTION_BYTES) > 0) {
                return null;
            }
            if (dLen == 0L) {
                return EMPTY_BYTES;
            }
            return copySlice(dOff, (int) dLen);
        }
    }

    private static final class ByteArraySlot extends Slot {
        private final byte[] vfs;
        private final byte[] arena;

        ByteArraySlot(byte[] vfs, byte[] arena, int count) {
            this(vfs, arena, count, null, null, null, null, null, null);
        }

        ByteArraySlot(
            byte[] vfs,
            byte[] arena,
            int count,
            Set<String> contentItemIds,
            Set<String> contentBlockIds,
            Set<String> contentEntityIds,
            McntDefs.EnchantmentDef[] contentEnchantments,
            McntDefs.BlockDef[] contentBlockBases,
            Map<String, McntDefs.BlockDef> contentBlockDefs
        ) {
            super(count, contentItemIds, contentBlockIds, contentEntityIds, contentEnchantments, contentBlockBases, contentBlockDefs);
            this.vfs = vfs;
            this.arena = arena;
        }

        @Override
        long hashAt(int idx) {
            return Xxh64.le64(vfs, idx * 8);
        }

        @Override
        long pathOffAt(int idx) {
            return Integer.toUnsignedLong(Xxh64.le32(vfs, (int) pathOffBase + idx * 4));
        }

        @Override
        long pathLenAt(int idx) {
            return Integer.toUnsignedLong(Xxh64.le32(vfs, (int) pathLenBase + idx * 4));
        }

        @Override
        long dataOffAt(int idx) {
            return Xxh64.le64(vfs, (int) dataOffBase + idx * 8);
        }

        @Override
        long dataLenAt(int idx) {
            return Integer.toUnsignedLong(Xxh64.le32(vfs, (int) dataLenBase + idx * 4));
        }

        @Override
        long arenaLength() {
            return arena.length;
        }

        @Override
        boolean pathEquals(long arenaOff, byte[] expected) {
            int base = (int) arenaOff;
            for (int i = 0; i < expected.length; i++) {
                if (arena[base + i] != expected[i]) {
                    return false;
                }
            }
            return true;
        }

        @Override
        byte[] copySlice(long arenaOff, int len) {
            int base = (int) arenaOff;
            byte[] out = new byte[len];
            System.arraycopy(arena, base, out, 0, len);
            return out;
        }
    }

    private static final class OffHeapSlot extends Slot {
        private final OffHeapRegion vfs;
        private final OffHeapRegion arena;

        OffHeapSlot(OffHeapRegion vfs, OffHeapRegion arena, int count) {
            super(count, null, null, null, null, null, null);
            this.vfs = vfs;
            this.arena = arena;
        }

        @Override
        long hashAt(int idx) {
            return vfs.getLong((long) idx * 8L);
        }

        @Override
        long pathOffAt(int idx) {
            return Integer.toUnsignedLong(vfs.getInt(pathOffBase + (long) idx * 4L));
        }

        @Override
        long pathLenAt(int idx) {
            return Integer.toUnsignedLong(vfs.getInt(pathLenBase + (long) idx * 4L));
        }

        @Override
        long dataOffAt(int idx) {
            return vfs.getLong(dataOffBase + (long) idx * 8L);
        }

        @Override
        long dataLenAt(int idx) {
            return Integer.toUnsignedLong(vfs.getInt(dataLenBase + (long) idx * 4L));
        }

        @Override
        long arenaLength() {
            return arena.byteSize();
        }

        @Override
        boolean pathEquals(long arenaOff, byte[] expected) {
            for (int i = 0; i < expected.length; i++) {
                if (arena.getByte(arenaOff + i) != expected[i]) {
                    return false;
                }
            }
            return true;
        }

        @Override
        byte[] copySlice(long arenaOff, int len) {
            byte[] out = new byte[len];
            arena.getBytes(arenaOff, out, 0, len);
            return out;
        }
    }
}
