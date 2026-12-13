package vn.myplugin;

import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientAttack;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import org.bukkit.util.BoundingBox;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumSet;
import java.util.Set;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Packet-level anti-cheat foundation owned by MyPlugin.
 * It currently implements conservative movement, hover, invalid-coordinate and packet-rate checks.
 * Combat is alert-only; this is not yet a full predictive simulator or GrimAC-equivalent system.
 */
public final class PacketAntiCheat extends PacketListenerAbstract {
    /** Blocks that legitimately keep a player's vertical position nearly constant while not on ground. */
    private static final Set<Material> SPECIAL_BLOCKS = EnumSet.of(Material.COBWEB, Material.HONEY_BLOCK,
            Material.POWDER_SNOW, Material.BUBBLE_COLUMN, Material.SCAFFOLDING, Material.SWEET_BERRY_BUSH);
    /** Reach hits are only cancelled when clearly beyond the limit; slightly over is flagged but allowed. */
    private static final double REACH_CANCEL_MARGIN = 0.6;
    private final MyPlugin plugin;
    private final Map<UUID, State> states = new ConcurrentHashMap<>();
    private final Map<UUID, Context> contexts = new ConcurrentHashMap<>();
    private final Map<UUID, CombatSnapshot> combatSnapshots = new ConcurrentHashMap<>();
    private volatile Map<Integer, TargetSnapshot> targetSnapshots = Map.of();
    private volatile AntiCheatSettings settings;

    public PacketAntiCheat(MyPlugin plugin) {
        super(PacketListenerPriority.NORMAL);
        this.plugin = plugin;
        reloadSettings();
        Bukkit.getScheduler().runTaskTimer(plugin, this::decayViolations, 20L, 20L);
        Bukkit.getScheduler().runTaskTimer(plugin, () ->
                Bukkit.getOnlinePlayers().forEach(this::updateContext), 20L, 20L);
        Bukkit.getScheduler().runTaskTimer(plugin, this::refreshTargetSnapshots, 1L, 1L);
    }

    /** Refreshes an immutable settings snapshot on the Bukkit thread; packet threads only read this snapshot. */
    public void reloadSettings() {
        var config = plugin.getConfig();
        settings = new AntiCheatSettings(
                config.getBoolean("settings.anticheat.enabled", true),
                Math.max(20, config.getInt("settings.anticheat.max-movement-packets-per-second", 80)),
                Math.max(1.0, config.getDouble("settings.anticheat.base-horizontal-speed", 6.0)),
                Math.max(0.0, config.getDouble("settings.anticheat.horizontal-burst-tolerance", 0.22)),
                Math.max(10, config.getInt("settings.anticheat.airborne-hover-ticks", 40)),
                Math.max(1, config.getInt("settings.anticheat.max-attacks-per-second", 24)),
                Math.max(3.0, Math.min(6.0, config.getDouble("settings.anticheat.max-player-reach", 3.7))),
                Math.max(1, config.getInt("settings.anticheat.alert-vl", 4)),
                Math.max(0, config.getInt("settings.anticheat.kick-vl", 0)),
                Math.max(0, config.getInt("settings.anticheat.ban-vl", 0)),
                config.getBoolean("settings.anticheat.automatic-kick-enabled", false),
                config.getBoolean("settings.anticheat.automatic-ban-enabled", false)
        );
    }

    /** Must be called from the Bukkit server thread. */
    public void updateContext(Player player) {
        boolean movementPotion = player.getActivePotionEffects().stream().anyMatch(effect -> {
            String key = effect.getType().getKey().getKey();
            return key.equals("levitation") || key.equals("jump_boost") || key.equals("slow_falling");
        });
        int speedAmplifier = player.getActivePotionEffects().stream()
                .filter(effect -> effect.getType().getKey().getKey().equals("speed"))
                .mapToInt(effect -> effect.getAmplifier() + 1).findFirst().orElse(0);
        var feetLocation = player.getLocation();
        boolean specialBlock = player.isInLava()
                || SPECIAL_BLOCKS.contains(feetLocation.getBlock().getType())
                || SPECIAL_BLOCKS.contains(feetLocation.clone().subtract(0, 0.2, 0).getBlock().getType());
        contexts.put(player.getUniqueId(), new Context(
                player.hasPermission("myplugin.anticheat.bypass") || player.hasPermission("myplugin.admin"),
                player.getGameMode().name(), player.isFlying(), player.isGliding(), player.isInsideVehicle(),
                player.isSwimming(), player.isInWater(), player.isDead(), player.isClimbing(), player.isRiptiding(),
                player.isSprinting(), movementPotion, speedAmplifier, specialBlock
        ));
        var eye = player.getEyeLocation();
        combatSnapshots.put(player.getUniqueId(), new CombatSnapshot(
                player.getWorld().getUID(), eye.getX(), eye.getY(), eye.getZ(), Math.max(0, player.getPing())
        ));
    }

    public void resetMovement(UUID uuid) {
        State state = states.get(uuid);
        if (state != null) {
            synchronized (state) {
                state.hasPosition = false;
                state.hoverTicks = 0;
                state.airborneTicks = 0;
                state.lastMoveNanos = System.nanoTime();
            }
        }
    }

    public void grantVelocityGrace(UUID uuid, long durationMillis) {
        State state = states.computeIfAbsent(uuid, ignored -> new State());
        synchronized (state) {
            state.velocityGraceUntil = System.nanoTime() + Math.max(0L, durationMillis) * 1_000_000L;
        }
    }

    public void removePlayer(UUID uuid) {
        contexts.remove(uuid);
        combatSnapshots.remove(uuid);
        states.remove(uuid);
    }

    public void clearViolations(UUID uuid) {
        State state = states.get(uuid);
        if (state != null) synchronized (state) {
            state.vl = 0;
            state.hoverTicks = 0;
            state.airborneTicks = 0;
            state.punishmentScheduled = false;
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        AntiCheatSettings activeSettings = settings;
        if (activeSettings == null || !activeSettings.enabled) return;
        UUID uuid = event.getUser().getUUID();
        if (uuid == null) return; // login/configuration phase: profile not known yet
        Context context = contexts.get(uuid);
        if (context == null || context.exempt) return;

        State state = states.computeIfAbsent(uuid, ignored -> new State());
        long now = System.nanoTime();
        if (WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())) {
            inspectMovement(event, uuid, context, state, now);
        } else if (event.getPacketType() == PacketType.Play.Client.ATTACK) {
            // Dedicated attack packet: Minecraft 26.1+ clients.
            handleAttack(event, uuid, context, state, now, new WrapperPlayClientAttack(event).getEntityId());
        } else if (event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY) {
            // Older clients (e.g. through ViaVersion) still attack via Interact Entity.
            WrapperPlayClientInteractEntity interact = new WrapperPlayClientInteractEntity(event);
            if (interact.getAction() == WrapperPlayClientInteractEntity.InteractAction.ATTACK) {
                handleAttack(event, uuid, context, state, now, interact.getEntityId());
            }
        }
    }

    private void handleAttack(PacketReceiveEvent event, UUID uuid, Context context, State state, long now, int entityId) {
        inspectAttackRate(uuid, state, now);
        if (!context.creativeOrSpectator) inspectReach(event, uuid, state, entityId);
    }

    private void inspectMovement(PacketReceiveEvent event, UUID uuid, Context context, State state, long now) {
        WrapperPlayClientPlayerFlying packet = new WrapperPlayClientPlayerFlying(event);
        synchronized (state) {
            state.movementPackets++;
            if (now - state.packetWindowStart >= 1_000_000_000L) {
                int count = state.movementPackets;
                state.movementPackets = 0;
                state.packetWindowStart = now;
                if (count > settings.maxMovementPackets) alertOnly(uuid, "MOVEMENT_PACKET_RATE", count);
            }

            // Ground/rotation-only packets still matter for hover detection, even when
            // the client did not include new coordinates in this packet.
            boolean hasPosition = packet.hasPositionChanged();
            double x = state.lastX, y = state.lastY, z = state.lastZ;
            if (hasPosition) {
                var location = packet.getLocation();
                x = location.getX(); y = location.getY(); z = location.getZ();
                if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                        || Math.abs(x) > 29_999_984 || Math.abs(z) > 29_999_984
                        || y < -2048 || y > 2048) {
                    event.setCancelled(true);
                    flag(uuid, state, "INVALID_POSITION", 4);
                    return;
                }
            }

            if (state.hasPosition) {
                long elapsedNanos = now - state.lastMoveNanos;
                // Large gaps are usually lag, pause, or packet batching; do not infer speed from them.
                if (hasPosition && elapsedNanos >= 12_000_000L && elapsedNanos <= 500_000_000L
                        && now >= state.velocityGraceUntil) {
                    double elapsed = elapsedNanos / 1_000_000_000.0;
                    double dx = x - state.lastX;
                    double dz = z - state.lastZ;
                    double horizontalDistance = Math.sqrt(dx * dx + dz * dz);
                    double baseSpeed = settings.baseHorizontalSpeed;
                    double sprintMultiplier = context.sprinting ? 1.30 : 1.0;
                    double potionMultiplier = 1.0 + (0.20 * context.speedAmplifier);
                    double allowedDistance = baseSpeed * sprintMultiplier * potionMultiplier * elapsed
                            + settings.horizontalBurstTolerance;
                    if (!context.specialMovement() && horizontalDistance > allowedDistance) {
                        flag(uuid, state, "HORIZONTAL_SPEED", 1);
                    }
                }

                if (!context.specialMovement()) {
                    double dy = y - state.lastY;
                    if (!packet.isOnGround() && Math.abs(dy) <= 0.018) {
                        state.hoverTicks++;
                    } else {
                        state.hoverTicks = 0;
                    }
                    if (!packet.isOnGround()) state.airborneTicks++;
                    else state.airborneTicks = 0;

                    int hoverLimit = settings.airborneHoverTicks;
                    if (state.hoverTicks >= hoverLimit) {
                        flag(uuid, state, "AIR_HOVER", 2);
                        state.hoverTicks = hoverLimit / 2;
                    }
                } else {
                    state.hoverTicks = 0;
                    state.airborneTicks = 0;
                }
            }

            if (!hasPosition) return;
            state.lastX = x;
            state.lastY = y;
            state.lastZ = z;
            state.lastMoveNanos = now;
            state.hasPosition = true;
        }
    }

    private void refreshTargetSnapshots() {
        Map<Integer, TargetSnapshot> fresh = new java.util.HashMap<>();
        for (Player target : Bukkit.getOnlinePlayers()) {
            BoundingBox box = target.getBoundingBox();
            fresh.put(target.getEntityId(), new TargetSnapshot(
                    target.getWorld().getUID(), box.getMinX(), box.getMinY(), box.getMinZ(),
                    box.getMaxX(), box.getMaxY(), box.getMaxZ()
            ));
        }
        targetSnapshots = Map.copyOf(fresh);
    }

    /** A conservative PvP reach guard using per-tick server-side player hitbox snapshots. */
    private void inspectReach(PacketReceiveEvent event, UUID uuid, State state, int entityId) {
        TargetSnapshot target = targetSnapshots.get(entityId);
        CombatSnapshot attacker = combatSnapshots.get(uuid);
        if (target == null || attacker == null || !target.world.equals(attacker.world)) return;

        double dx = distanceToRange(attacker.x, target.minX, target.maxX);
        double dy = distanceToRange(attacker.y, target.minY, target.maxY);
        double dz = distanceToRange(attacker.z, target.minZ, target.maxZ);
        double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double baseReach = settings.maxPlayerReach;
        double pingAllowance = Math.min(0.9, attacker.ping * 0.0035);
        double limit = baseReach + pingAllowance;
        if (distance > limit) {
            if (distance > limit + REACH_CANCEL_MARGIN) event.setCancelled(true);
            flag(uuid, state, "PLAYER_REACH", 2);
        }
    }

    private static double distanceToRange(double value, double min, double max) {
        if (value < min) return min - value;
        if (value > max) return value - max;
        return 0.0;
    }

    private record AntiCheatSettings(boolean enabled, int maxMovementPackets, double baseHorizontalSpeed,
                                     double horizontalBurstTolerance, int airborneHoverTicks,
                                     int maxAttacksPerSecond, double maxPlayerReach, int alertVl,
                                     int kickVl, int banVl, boolean automaticKickEnabled,
                                     boolean automaticBanEnabled) {}

    private record CombatSnapshot(UUID world, double x, double y, double z, int ping) {}
    private record TargetSnapshot(UUID world, double minX, double minY, double minZ,
                                  double maxX, double maxY, double maxZ) {}

    /** CPS is deliberately alert-only: high click rates alone are not proof of cheating. */
    private void inspectAttackRate(UUID uuid, State state, long now) {
        synchronized (state) {
            state.attacks.addLast(now);
            while (!state.attacks.isEmpty() && now - state.attacks.peekFirst() > 1_000_000_000L) {
                state.attacks.removeFirst();
            }
            int cps = settings.maxAttacksPerSecond;
            if (state.attacks.size() == cps + 1) alertOnly(uuid, "HIGH_ATTACK_RATE", state.attacks.size());
        }
    }

    private void alertOnly(UUID uuid, String check, int value) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player target = Bukkit.getPlayer(uuid);
            if (target != null) plugin.alertStaff("&c[MyPlugin AC] &e" + target.getName()
                    + " &7" + check + " value=" + value + " (alert only)");
        });
    }

    private void flag(UUID uuid, State state, String check, int amount) {
        int current;
        synchronized (state) {
            state.vl = Math.min(10_000, state.vl + Math.max(1, amount));
            current = state.vl;
        }
        AntiCheatSettings activeSettings = settings;
        int alertVl = activeSettings.alertVl;
        int kickVl = activeSettings.kickVl;
        int banVl = activeSettings.banVl;
        if (current >= alertVl && (current == alertVl || current % 5 == 0)) {
            Bukkit.getScheduler().runTask(plugin, () -> {
                Player target = Bukkit.getPlayer(uuid);
                if (target != null) plugin.alertStaff("&c[MyPlugin AC] &e" + target.getName()
                        + " &7" + check + " VL=" + current);
            });
        }
        boolean banEnabled = banVl > 0 && current >= banVl && activeSettings.automaticBanEnabled;
        boolean kickEnabled = kickVl > 0 && current >= kickVl && activeSettings.automaticKickEnabled;
        if ((banEnabled || kickEnabled) && reservePunishment(state)) {
            boolean shouldBan = banEnabled;
            Bukkit.getScheduler().runTask(plugin, () -> {
                Player target = Bukkit.getPlayer(uuid);
                if (target != null && target.isOnline()) plugin.punishAuto(target, check, shouldBan);
                synchronized (state) {
                    state.vl = 0;
                    state.punishmentScheduled = false;
                    state.hasPosition = false;
                }
            });
        }
    }

    private boolean reservePunishment(State state) {
        synchronized (state) {
            if (state.punishmentScheduled) return false;
            state.punishmentScheduled = true;
            return true;
        }
    }

    private void decayViolations() {
        for (State state : states.values()) {
            synchronized (state) {
                if (state.vl > 0) state.vl--;
            }
        }
    }

    private record Context(boolean exempt, boolean creativeOrSpectator, boolean flying, boolean gliding,
                           boolean vehicle, boolean swimming, boolean inWater, boolean dead, boolean climbing,
                           boolean riptiding, boolean sprinting, boolean movementPotion, int speedAmplifier,
                           boolean inSpecialBlock) {
        Context(boolean bypass, String gameMode, boolean flying, boolean gliding, boolean vehicle,
                boolean swimming, boolean inWater, boolean dead, boolean climbing, boolean riptiding,
                boolean sprinting, boolean movementPotion, int speedAmplifier, boolean inSpecialBlock) {
            this(bypass, gameMode.equals("CREATIVE") || gameMode.equals("SPECTATOR"), flying, gliding,
                    vehicle, swimming, inWater, dead, climbing, riptiding, sprinting, movementPotion, speedAmplifier,
                    inSpecialBlock);
        }
        boolean specialMovement() {
            return creativeOrSpectator || flying || gliding || vehicle || swimming || inWater || dead
                    || climbing || riptiding || movementPotion || inSpecialBlock;
        }
    }

    private static final class State {
        private double lastX, lastY, lastZ;
        private long lastMoveNanos, packetWindowStart = System.nanoTime(), velocityGraceUntil;
        private boolean hasPosition;
        private boolean punishmentScheduled;
        private int movementPackets, hoverTicks, airborneTicks, vl;
        private final Deque<Long> attacks = new ArrayDeque<>();
    }
}
