package vn.myplugin;

import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChunkData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerMultiBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUnloadChunk;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.Location;
import org.bukkit.block.data.BlockData;
import org.bukkit.FluidCollisionMode;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.Set;
import java.util.UUID;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MyPlugin-owned ore obfuscation. PacketEvents is only the embedded protocol adapter.
 * Bukkit world/player access is kept on the server thread; packet callbacks use immutable snapshots.
 */
public final class AntiXrayEngine extends PacketListenerAbstract {
    private final MyPlugin plugin;
    private final Map<UUID, PlayerSnapshot> snapshots = new ConcurrentHashMap<>();
    private final Map<UUID, Set<OrePosition>> trackedOres = new ConcurrentHashMap<>();
    private final Map<UUID, Map<Long, Set<OrePosition>>> oresByChunk = new ConcurrentHashMap<>();
    private final Map<UUID, Set<OrePosition>> currentlyRevealed = new ConcurrentHashMap<>();
    private final Map<UUID, Map<OrePosition, Long>> revealPacketOverrides = new ConcurrentHashMap<>();
    private final Set<UUID> refreshQueued = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> lastRefreshNanos = new ConcurrentHashMap<>();
    private static final int MAX_TRACKED_ORES = 120_000;
    private final Set<UUID> capWarned = ConcurrentHashMap.newKeySet();
    private volatile Set<String> configuredOres = Set.of();
    // Resolved once on reload so the chunk scan compares types instead of building Strings per block.
    private volatile Set<StateType> configuredOreTypes = Set.of();
    private volatile boolean enabled = true;
    private volatile boolean maskBlockUpdates = true;
    private volatile double revealRadius = 12.0;
    private volatile java.util.List<String> fakeBlocks = java.util.List.of("STONE", "ANDESITE", "DIORITE", "GRANITE", "TUFF");
    private volatile String fallbackFakeBlock = "STONE";
    private volatile WrappedBlockState stone;
    private volatile WrappedBlockState deepslate;
    private volatile WrappedBlockState netherrack;
    private volatile WrappedBlockState endStone;

    public AntiXrayEngine(MyPlugin plugin) {
        super(PacketListenerPriority.HIGH);
        this.plugin = plugin;
        reloadOreList();
        Bukkit.getScheduler().runTaskTimer(plugin, () ->
                Bukkit.getOnlinePlayers().forEach(this::updateSnapshot), 20L, 20L);
        stone = WrappedBlockState.getByString("minecraft:stone");
        deepslate = WrappedBlockState.getByString("minecraft:deepslate");
        netherrack = WrappedBlockState.getByString("minecraft:netherrack");
        endStone = WrappedBlockState.getByString("minecraft:end_stone");
    }

    public void reloadOreList() {
        enabled = plugin.getConfig().getBoolean("settings.antixray.enabled", true);
        maskBlockUpdates = plugin.getConfig().getBoolean("settings.antixray.mask-block-updates", true);
        revealRadius = Math.max(2.0, Math.min(32.0, plugin.getConfig().getDouble("settings.antixray.reveal-radius", 12.0)));
        fallbackFakeBlock = plugin.getConfig().getString("settings.antixray.fake-block", "STONE");
        java.util.List<String> configuredFakeBlocks = plugin.getConfig().getStringList("settings.antixray.fake-blocks");
        fakeBlocks = configuredFakeBlocks.isEmpty() ? java.util.List.of(fallbackFakeBlock) : java.util.List.copyOf(configuredFakeBlocks);
        Set<String> nextOres = new java.util.HashSet<>(plugin.getConfig().getStringList("settings.antixray.ores"));
        if (nextOres.isEmpty()) {
            nextOres.addAll(Set.of(
                    "coal_ore", "deepslate_coal_ore", "copper_ore", "deepslate_copper_ore",
                    "iron_ore", "deepslate_iron_ore", "gold_ore", "deepslate_gold_ore",
                    "redstone_ore", "deepslate_redstone_ore", "lit_redstone_ore", "deepslate_lit_redstone_ore",
                    "lapis_ore", "deepslate_lapis_ore",
                    "diamond_ore", "deepslate_diamond_ore", "emerald_ore", "deepslate_emerald_ore",
                    "nether_gold_ore", "nether_quartz_ore", "ancient_debris"
            ));
        }
        configuredOres = Set.copyOf(nextOres);
        Set<StateType> types = new java.util.HashSet<>();
        for (String ore : nextOres) {
            try {
                WrappedBlockState resolved = WrappedBlockState.getByString("minecraft:" + ore);
                if (resolved != null && !normalize(resolved.getType().getName()).equals("air")) types.add(resolved.getType());
            } catch (RuntimeException unknownBlock) {
                // Names such as lit_redstone_ore no longer exist as blocks; ignore them.
            }
        }
        configuredOreTypes = Set.copyOf(types);
    }

    public void updateSnapshot(Player player) {
        Location location = player.getLocation();
        UUID uuid = player.getUniqueId();
        UUID currentWorld = player.getWorld().getUID();
        PlayerSnapshot previous = snapshots.get(uuid);
        if (previous != null && !previous.world.equals(currentWorld)) {
            // Coordinates are not globally unique: never carry hidden ore positions across dimensions.
            trackedOres.remove(uuid);
            oresByChunk.remove(uuid);
            currentlyRevealed.remove(uuid);
            revealPacketOverrides.remove(uuid);
            refreshQueued.remove(uuid);
            lastRefreshNanos.remove(uuid);
        }
        snapshots.put(uuid, new PlayerSnapshot(
                currentWorld, player.getWorld().getMinHeight(),
                location.getX(), location.getY(), location.getZ(),
                player.hasPermission("myplugin.antixray.bypass") || player.hasPermission("myplugin.admin"),
                player.getGameMode().name()
        ));
    }

    public void removePlayer(UUID uuid) {
        capWarned.remove(uuid);
        snapshots.remove(uuid);
        trackedOres.remove(uuid);
        oresByChunk.remove(uuid);
        currentlyRevealed.remove(uuid);
        revealPacketOverrides.remove(uuid);
        refreshQueued.remove(uuid);
        lastRefreshNanos.remove(uuid);
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (!enabled) return;
        // Packet callbacks may run on Netty threads: use the protocol UUID and defer
        // every Bukkit Player/World access to the server thread.
        UUID uuid = event.getUser().getUUID();
        if (uuid == null) return; // login/configuration phase: profile not known yet
        PlayerSnapshot snapshot = snapshots.get(uuid);
        if (snapshot == null || snapshot.bypass) return;
        try {
            if (event.getPacketType() == PacketType.Play.Server.CHUNK_DATA) {
                Set<OrePosition> alreadyTracked = trackedOres.get(uuid);
                if (alreadyTracked != null && alreadyTracked.size() >= MAX_TRACKED_ORES) {
                    // Fail open: leaving ores unmasked is safer than masking ores we can never reveal again.
                    if (capWarned.add(uuid)) plugin.getLogger().warning("Anti-Xray tracking cap reached for player UUID " + uuid + "; new chunks are not masked until old chunks unload.");
                    return;
                }
                WrapperPlayServerChunkData wrapper = new WrapperPlayServerChunkData(event);
                Column column = wrapper.getColumn();
                if (column == null) return;
                BaseChunk[] sections = column.getChunks();
                if (sections == null) return;
                boolean changed = false;
                for (int sectionIndex = 0; sectionIndex < sections.length; sectionIndex++) {
                    BaseChunk section = sections[sectionIndex];
                    if (section == null || section.isEmpty()) continue;
                    for (int x = 0; x < 16; x++) {
                        for (int y = 0; y < 16; y++) {
                            for (int z = 0; z < 16; z++) {
                                WrappedBlockState state = section.get(x, y, z, false);
                                if (state == null) continue;
                                if (!configuredOreTypes.contains(state.getType())) continue;
                                String oreName = normalize(state.getType().getName());
                                int worldX = (column.getX() << 4) + x;
                                int worldY = snapshot.minHeight + sectionIndex * 16 + y;
                                int worldZ = (column.getZ() << 4) + z;
                                OrePosition pos = new OrePosition(worldX, worldY, worldZ);
                                track(uuid, pos);
                                // Always mask in the packet thread. Visibility checks and real block
                                // reveals are done safely on the Bukkit thread after the chunk is sent.
                                section.set(x, y, z, fakeState(oreName, worldX, worldY, worldZ));
                                changed = true;
                            }
                        }
                    }
                }
                if (changed) {
                    wrapper.setColumn(column);
                    event.markForReEncode(true);
                }
                scheduleRefresh(uuid);
            } else if (event.getPacketType() == PacketType.Play.Server.UNLOAD_CHUNK) {
                WrapperPlayServerUnloadChunk unload = new WrapperPlayServerUnloadChunk(event);
                forgetChunk(uuid, unload.getChunkX(), unload.getChunkZ());
            } else if (event.getPacketType() == PacketType.Play.Server.BLOCK_CHANGE && maskBlockUpdates) {
                WrapperPlayServerBlockChange wrapper = new WrapperPlayServerBlockChange(event);
                var pos = wrapper.getBlockPosition();
                WrappedBlockState state = wrapper.getBlockState();
                OrePosition orePosition = new OrePosition(pos.getX(), pos.getY(), pos.getZ());
                if (state != null && isOre(state) && consumeRevealOverride(uuid, orePosition)) return;
                if (state != null && isOre(state)) {
                    track(uuid, orePosition);
                    wrapper.setBlockState(fakeState(normalize(state.getType().getName()), pos.getX(), pos.getY(), pos.getZ()));
                    event.markForReEncode(true);
                    scheduleRefresh(uuid);
                }
            } else if (event.getPacketType() == PacketType.Play.Server.MULTI_BLOCK_CHANGE && maskBlockUpdates) {
                WrapperPlayServerMultiBlockChange wrapper = new WrapperPlayServerMultiBlockChange(event);
                var blocks = wrapper.getBlocks();
                if (blocks == null || blocks.length == 0) return;
                boolean changed = false;
                for (WrapperPlayServerMultiBlockChange.EncodedBlock block : blocks) {
                    WrappedBlockState state = block.getBlockState(event.getClientVersion());
                    if (state != null && isOre(state)) {
                        track(uuid, new OrePosition(block.getX(), block.getY(), block.getZ()));
                        block.setBlockState(fakeState(normalize(state.getType().getName()), block.getX(), block.getY(), block.getZ()));
                        changed = true;
                    }
                }
                if (changed) {
                    wrapper.setBlocks(blocks);
                    event.markForReEncode(true);
                    scheduleRefresh(uuid);
                }
            }
        } catch (Throwable error) {
            // Fail open: never corrupt a chunk packet or disconnect a player because of Anti-Xray.
            plugin.getLogger().warning("Anti-Xray packet inspection failed safely: " + error.getClass().getSimpleName());
        }
    }

    /** Called only from Bukkit's main thread. Reveals ores as a player gets close and re-masks them after leaving. */
    public void refreshNearby(Player player) {
        if (!enabled || player.hasPermission("myplugin.antixray.bypass")
                || player.hasPermission("myplugin.admin")) return;
        UUID uuid = player.getUniqueId();
        updateSnapshot(player);
        Set<OrePosition> positions = trackedOres.get(uuid);
        Map<Long, Set<OrePosition>> chunkIndex = oresByChunk.get(uuid);
        if (positions == null || positions.isEmpty() || chunkIndex == null || chunkIndex.isEmpty()) return;
        Set<OrePosition> revealed = currentlyRevealed.computeIfAbsent(uuid, k -> ConcurrentHashMap.newKeySet());
        long now = System.nanoTime();
        long previousRefresh = lastRefreshNanos.getOrDefault(uuid, 0L);
        if (now - previousRefresh < 100_000_000L) return; // at most 10 scans/second/player
        lastRefreshNanos.put(uuid, now);
        double radiusSquared = revealRadius * revealRadius;
        World world = player.getWorld();
        Location playerLocation = player.getLocation();
        int centerChunkX = playerLocation.getBlockX() >> 4;
        int centerChunkZ = playerLocation.getBlockZ() >> 4;
        // A reveal radius of at most 32 blocks can intersect at most four chunk columns
        // in either direction. Do not scan the server's full view distance on every move.
        int viewDistance = Math.max(2, (int) Math.ceil(revealRadius / 16.0) + 1);
        // A chunk index avoids scanning every tracked ore on every player movement.
        for (int cx = centerChunkX - viewDistance; cx <= centerChunkX + viewDistance; cx++) {
            for (int cz = centerChunkZ - viewDistance; cz <= centerChunkZ + viewDistance; cz++) {
                Set<OrePosition> chunkOres = chunkIndex.get(chunkKey(cx, cz));
                if (chunkOres == null || !world.isChunkLoaded(cx, cz)) continue;
                for (OrePosition pos : chunkOres) {
                    double dx = playerLocation.getX() - (pos.x + 0.5);
                    double dy = playerLocation.getY() - (pos.y + 0.5);
                    double dz = playerLocation.getZ() - (pos.z + 0.5);
                    boolean near = dx * dx + dy * dy + dz * dz <= radiusSquared;
                    boolean wasRevealed = revealed.contains(pos);
                    // Avoid world block lookups/ray traces for distant, still-masked ores.
                    if (!near && !wasRevealed) continue;
                    Block block = world.getBlockAt(pos.x, pos.y, pos.z);
                    if (!isBukkitOre(block.getType())) {
                        positions.remove(pos);
                        chunkOres.remove(pos);
                        revealed.remove(pos);
                        continue;
                    }
                    // Only reveal an ore when it is genuinely visible through air/passable blocks,
                    // not merely because an X-ray user is standing a few blocks away through stone.
                    boolean visible = near && hasLineOfSight(player, block);
                    if (visible && !wasRevealed) {
                        // Permit exactly this matching ore packet through the mask once.
                        revealPacketOverrides.computeIfAbsent(uuid, k -> new ConcurrentHashMap<>())
                                .put(pos, System.nanoTime() + 5_000_000_000L);
                        player.sendBlockChange(block.getLocation(), block.getBlockData());
                        revealed.add(pos);
                    } else if (!visible && wasRevealed) {
                        player.sendBlockChange(block.getLocation(), fakeBukkitData(block.getType(), pos));
                        revealed.remove(pos);
                    }
                }
            }
        }
    }

    private boolean hasLineOfSight(Player player, Block target) {
        Location eye = player.getEyeLocation();
        Location center = target.getLocation().add(0.5, 0.5, 0.5);
        Vector direction = center.toVector().subtract(eye.toVector());
        double distance = direction.length();
        if (distance <= 0.05) return true;
        RayTraceResult trace = target.getWorld().rayTraceBlocks(
                eye, direction.multiply(1.0 / distance), distance + 0.05,
                FluidCollisionMode.NEVER, true
        );
        return trace != null && target.equals(trace.getHitBlock());
    }

    private BlockData fakeBukkitData(Material ore, OrePosition position) {
        String fake = fakeMaterialName(ore.name().toLowerCase(), position.x, position.y, position.z);
        Material material = Material.matchMaterial(fake.toUpperCase());
        if (material == null || !material.isBlock()) material = Material.STONE;
        return Bukkit.createBlockData(material);
    }

    private WrappedBlockState fakeState(String oreName, int x, int y, int z) {
        String fake = fakeMaterialName(oreName, x, y, z);
        return switch (fake) {
            case "deepslate" -> deepslate == null ? stone : deepslate;
            case "netherrack" -> netherrack == null ? stone : netherrack;
            case "end_stone" -> endStone == null ? stone : endStone;
            default -> {
                try {
                    WrappedBlockState configured = WrappedBlockState.getByString("minecraft:" + fake);
                    yield configured == null ? stone : configured;
                } catch (RuntimeException invalidFakeBlock) {
                    yield stone;
                }
            }
        };
    }

    private String fakeMaterialName(String oreName, int x, int y, int z) {
        if (oreName.contains("deepslate")) return "deepslate";
        if (oreName.contains("ancient_debris") || oreName.contains("nether_") || oreName.equals("nether_gold_ore")) return "netherrack";
        java.util.List<String> choices = fakeBlocks;
        // Coordinate-stable selection: the same ore always maps to the same plausible host block
        // for chunk data, block updates and later remasking. No per-packet randomness/desync.
        long mixed = (x * 341873128712L) ^ (z * 132897987541L) ^ (y * 42317861L);
        int index = (int) Math.floorMod(mixed ^ (mixed >>> 32), choices.size());
        String chosen = choices.get(index).toLowerCase(java.util.Locale.ROOT).replace(':', '_');
        if (!chosen.matches("[a-z0-9_]+")) return "stone";
        return chosen;
    }

    private boolean isOre(WrappedBlockState state) {
        return configuredOreTypes.contains(state.getType());
    }

    private boolean isBukkitOre(Material material) {
        return configuredOres.contains(material.name().toLowerCase());
    }

    private static String normalize(String name) {
        int colon = name.indexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }

    private boolean consumeRevealOverride(UUID uuid, OrePosition position) {
        Map<OrePosition, Long> overrides = revealPacketOverrides.get(uuid);
        if (overrides == null) return false;
        Long expiresAt = overrides.remove(position);
        if (expiresAt == null) return false;
        if (expiresAt < System.nanoTime()) return false;
        if (overrides.isEmpty()) revealPacketOverrides.remove(uuid, overrides);
        return true;
    }

    private void track(UUID uuid, OrePosition position) {
        trackedOres.computeIfAbsent(uuid, k -> ConcurrentHashMap.newKeySet()).add(position);
        oresByChunk.computeIfAbsent(uuid, k -> new ConcurrentHashMap<>())
                .computeIfAbsent(chunkKey(position.x >> 4, position.z >> 4), k -> ConcurrentHashMap.newKeySet())
                .add(position);
        currentlyRevealed.computeIfAbsent(uuid, k -> ConcurrentHashMap.newKeySet()).remove(position);
    }

    /** Drops everything tracked for a chunk the client just unloaded, so memory stays bounded. */
    private void forgetChunk(UUID uuid, int chunkX, int chunkZ) {
        Map<Long, Set<OrePosition>> index = oresByChunk.get(uuid);
        if (index == null) return;
        Set<OrePosition> removed = index.remove(chunkKey(chunkX, chunkZ));
        if (removed == null) return;
        Set<OrePosition> tracked = trackedOres.get(uuid);
        if (tracked != null) tracked.removeAll(removed);
        Set<OrePosition> revealed = currentlyRevealed.get(uuid);
        if (revealed != null) revealed.removeAll(removed);
        Map<OrePosition, Long> overrides = revealPacketOverrides.get(uuid);
        if (overrides != null) overrides.keySet().removeAll(removed);
    }

    private void scheduleRefresh(UUID uuid) {
        if (!refreshQueued.add(uuid)) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            refreshQueued.remove(uuid);
            Player player = Bukkit.getPlayer(uuid);
            if (player != null && player.isOnline() && plugin.isEnabled()) refreshNearby(player);
        });
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xffffffffL);
    }

    private record PlayerSnapshot(UUID world, int minHeight, double x, double y, double z,
                                  boolean bypass, String gameMode) {}
    private record OrePosition(int x, int y, int z) {
        int worldChunkDistance(int chunkX, int chunkZ) {
            return Math.max(Math.abs((x >> 4) - chunkX), Math.abs((z >> 4) - chunkZ));
        }
    }
}
