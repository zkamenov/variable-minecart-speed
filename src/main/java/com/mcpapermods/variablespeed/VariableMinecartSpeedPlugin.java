package com.mcpapermods.variablespeed;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import net.kyori.adventure.util.TriState;
import org.bukkit.Bukkit;
import org.bukkit.FeatureFlag;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.block.Block;
import org.bukkit.block.data.Powerable;
import org.bukkit.block.data.Rail;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.vehicle.VehicleMoveEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Vector;

public final class VariableMinecartSpeedPlugin extends JavaPlugin implements Listener, CommandExecutor {
    // Paper's Minecart interface is the common parent for rideable, storage,
    // hopper, powered, explosive, spawner, and command minecart variants.
    private static final double DEFAULT_SPEED_METERS_PER_SECOND = 8.0;
    private static final double MAX_SPEED_METERS_PER_SECOND = 100.0;
    private static final double RAIL_REATTACH_RADIUS = 3.0;
    private static final double RAIL_REATTACH_MAX_LATERAL_DISTANCE = 0.75;
    private static final int RAIL_REATTACH_PATH_SAMPLES_PER_BLOCK = 8;
    private static final int MAX_RAIL_CONNECTION_STEPS = 12;
    private static final double TICKS_PER_SECOND = 20.0;
    private static final double COPPER_MULTIPLIER = 0.80;
    private static final double GOLD_MULTIPLIER = 1.25;
    private static final int SAMPLES_PER_BLOCK = 4;
    private static final int MAX_PATH_SAMPLES = 4096;
    private static final int SPEED_SAMPLE_WINDOW_TICKS = 20;
    private static final double DEFAULT_SPEED_PER_TICK = DEFAULT_SPEED_METERS_PER_SECOND / TICKS_PER_SECOND;
    private static final double LEGACY_MOMENTUM_LIMIT = 2.0;
    private static final double POWERED_RAIL_BOOST = 0.06;
    private static final double BRAKE_STOP_THRESHOLD = 0.03;
    private static final double BASE_SLOPE_ACCELERATION = 0.0078125;

    private NamespacedKey speedKey;
    private NamespacedKey lastTrackBlockKey;
    private NamespacedKey slopeShapeKey;
    private NamespacedKey slopeDirectionKey;
    private NamespacedKey lastRailSpeedKey;
    private final Set<UUID> correctingMinecarts = new HashSet<>();
    private final Map<UUID, TickDistanceHistory> movementSamples = new HashMap<>();
    private final Map<Minecart, BrakeMomentum> brakeMomentum = new WeakHashMap<>();

    @Override
    public void onEnable() {
        speedKey = new NamespacedKey(this, "max-speed-meters-per-second");
        lastTrackBlockKey = new NamespacedKey(this, "last-track-support-block");
        slopeShapeKey = new NamespacedKey(this, "slope-shape");
        slopeDirectionKey = new NamespacedKey(this, "slope-direction");
        lastRailSpeedKey = new NamespacedKey(this, "last-rail-speed-blocks-per-tick");
        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("cartinfo") != null) {
            getCommand("cartinfo").setExecutor(this);
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!command.getName().equalsIgnoreCase("cartinfo")) {
            return false;
        }
        if (!(sender instanceof Player player)) {
            sender.sendMessage("This command can only be used by a player.");
            return true;
        }

        Minecart minecart = player.getVehicle() instanceof Minecart ridden ? ridden : nearestMinecart(player);
        if (minecart == null) {
            player.sendMessage("Ride a minecart or stand within 8 blocks of one to inspect its speed.");
            return true;
        }

        double configuredCap = currentSpeed(minecart);
        double paperCap = minecart.getMaxSpeed() * TICKS_PER_SECOND;
        Vector velocity = minecart.getVelocity();
        double velocityHorizontal = Math.hypot(velocity.getX(), velocity.getZ()) * TICKS_PER_SECOND;
        double velocityTotal = velocity.length() * TICKS_PER_SECOND;
        Block support = trackSupportBlock(minecart.getLocation());
        TickDistanceHistory history = movementSamples.get(minecart.getUniqueId());

        player.sendMessage(String.format(
                Locale.ROOT,
                "Cart caps: configured %.2f m/s; Paper %.2f m/s. Velocity vector: %.2f m/s horizontal (%.2f m/s total).",
                configuredCap,
                paperCap,
                velocityHorizontal,
                velocityTotal));
        if (history == null) {
            player.sendMessage("Travel speed: waiting for the cart to move so it can be measured.");
        } else {
            double travelSpeed = history.averageMetersPerSecond(Bukkit.getCurrentTick());
            player.sendMessage(String.format(
                    Locale.ROOT,
                    "Travel speed: %.2f m/s average over the last %d server ticks; passenger: %s.",
                    travelSpeed,
                    SPEED_SAMPLE_WINDOW_TICKS,
                    minecart.isEmpty() ? "none" : "yes"));
        }
        player.sendMessage("Track support: " + support.getType());
        return true;
    }

    private Minecart nearestMinecart(Player player) {
        Minecart nearest = null;
        double nearestDistanceSquared = 64.0;
        for (Entity entity : player.getNearbyEntities(8.0, 8.0, 8.0)) {
            if (!(entity instanceof Minecart minecart)) {
                continue;
            }
            double distanceSquared = player.getLocation().distanceSquared(minecart.getLocation());
            if (distanceSquared < nearestDistanceSquared) {
                nearest = minecart;
                nearestDistanceSquared = distanceSquared;
            }
        }
        return nearest;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMinecartSpawn(EntitySpawnEvent event) {
        if (!(event.getEntity() instanceof Minecart minecart)) {
            return;
        }

        setSpeed(minecart, DEFAULT_SPEED_METERS_PER_SECOND);
        minecart.getPersistentDataContainer().set(
                lastTrackBlockKey,
                PersistentDataType.STRING,
                blockKey(trackSupportBlock(event.getLocation())));
        applyTrackMotion(minecart, event.getLocation(), event.getLocation(), null);
    }

    @EventHandler
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        for (Entity entity : event.getEntities()) {
            if (!(entity instanceof Minecart minecart)) {
                continue;
            }

            ensureSpeed(minecart);
            PersistentDataContainer data = minecart.getPersistentDataContainer();
            if (!data.has(lastTrackBlockKey, PersistentDataType.STRING)) {
                data.set(
                        lastTrackBlockKey,
                        PersistentDataType.STRING,
                        blockKey(trackSupportBlock(minecart.getLocation())));
            }
            Location location = minecart.getLocation();
            applyTrackMotion(minecart, location, location, null);
        }
    }

    @EventHandler
    public void onMinecartMove(VehicleMoveEvent event) {
        if (!(event.getVehicle() instanceof Minecart minecart)) {
            return;
        }
        if (correctingMinecarts.contains(minecart.getUniqueId())) {
            return;
        }

        ensureSpeed(minecart);
        Location from = event.getFrom();
        Location to = event.getTo();
        if (from.getWorld() == to.getWorld()) {
            movementSamples.computeIfAbsent(minecart.getUniqueId(), id -> new TickDistanceHistory())
                    .record(Bukkit.getCurrentTick(), from.distance(to));
        }
        Block fromSupport = trackSupportBlock(from);
        Block toSupport = trackSupportBlock(to);
        PersistentDataContainer data = minecart.getPersistentDataContainer();
        String lastBlock = data.get(lastTrackBlockKey, PersistentDataType.STRING);

        if (lastBlock == null) {
            lastBlock = blockKey(fromSupport);
        }

        if (from.getWorld() != to.getWorld()) {
            brakeMomentum.remove(minecart);
            data.set(lastTrackBlockKey, PersistentDataType.STRING, blockKey(toSupport));
            applyTrackMotion(minecart, to, to, null);
            return;
        }

        double dx = to.getX() - from.getX();
        double dy = to.getY() - from.getY();
        double dz = to.getZ() - from.getZ();
        double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
        int samples = Math.max(1, (int) Math.ceil(distance * SAMPLES_PER_BLOCK));

        if (samples > MAX_PATH_SAMPLES) {
            // A very large jump is most likely a teleport; only observe the destination.
            applyBlockIfEntered(minecart, toSupport, lastBlock);
            lastBlock = blockKey(toSupport);
        } else {
            for (int i = 1; i <= samples; i++) {
                double progress = (double) i / samples;
                Location point = new Location(
                        from.getWorld(),
                        from.getX() + dx * progress,
                        from.getY() + dy * progress,
                        from.getZ() + dz * progress);
                Block support = trackSupportBlock(point);
                String supportKey = blockKey(support);
                if (!supportKey.equals(lastBlock)) {
                    applyTrackBlock(minecart, support);
                    lastBlock = supportKey;
                }
            }
        }

        data.set(lastTrackBlockKey, PersistentDataType.STRING, lastBlock);
        Vector movement = new Vector(dx, dy, dz);
        applyTrackMotion(minecart, from, to, movement);
        preserveLegacyBrakeMomentum(minecart, from, to, movement);
    }

    private void preserveLegacyBrakeMomentum(Minecart minecart, Location from, Location to, Vector movement) {
        if (Math.abs(currentSpeed(minecart) - DEFAULT_SPEED_METERS_PER_SECOND) > 1.0e-6
                || !to.getWorld().getFeatureFlags().contains(FeatureFlag.MINECART_IMPROVEMENTS)
                || minecart.isInWater()) {
            brakeMomentum.remove(minecart);
            return;
        }

        Vector horizontalMovement = horizontalVector(movement);
        double distance = horizontalMovement.length();
        Location actualLocation = minecart.getLocation();
        if (distance < 1.0e-5 || distance > DEFAULT_SPEED_PER_TICK + POWERED_RAIL_BOOST + 1.0e-4
                || actualLocation.getWorld() != to.getWorld() || actualLocation.distanceSquared(to) > 1.0e-8) {
            brakeMomentum.remove(minecart);
            return;
        }

        Vector direction = horizontalMovement.multiply(1.0 / distance);
        Vector velocity = minecart.getVelocity();
        double nativeSpeed = horizontalDot(velocity, direction);
        if (!Double.isFinite(nativeSpeed) || nativeSpeed < 1.0e-5
                || nativeSpeed > DEFAULT_SPEED_PER_TICK + POWERED_RAIL_BOOST + 1.0e-4
                || Math.abs(movement.getY()) > distance + 0.11) {
            brakeMomentum.remove(minecart);
            return;
        }

        Block previousRail = experimentalRailAt(from);
        Block nextRail = experimentalRailAt(to);
        if (previousRail == null || nextRail == null) {
            brakeMomentum.remove(minecart);
            return;
        }
        Rail.Shape previousShape = ((Rail) previousRail.getBlockData()).getShape();
        Rail.Shape nextShape = ((Rail) nextRail.getBlockData()).getShape();
        if (!followsRailAxis(direction, previousShape) || !followsRailAxis(direction, nextShape)) {
            brakeMomentum.remove(minecart);
            return;
        }

        boolean boosted = previousRail.getType() == Material.POWERED_RAIL
                && ((Powerable) previousRail.getBlockData()).isPowered();
        int tick = Bukkit.getCurrentTick();
        BrakeMomentum previous = brakeMomentum.get(minecart);
        boolean continuous = previous != null && previous.tick() == tick - 1
                && previous.rail().equals(previousRail) && previous.direction().dot(direction) > 0.99;
        if (!continuous && !boosted) {
            brakeMomentum.remove(minecart);
            return;
        }

        boolean emptyWithDrag = minecart.isEmpty() && minecart.isSlowWhenEmpty();
        boolean frictionDisabled = minecart.getFrictionState() == TriState.FALSE;
        double legacyDrag = frictionDisabled ? 1.0 : (emptyWithDrag ? 0.96 : 0.997);
        double momentum = nativeSpeed;
        if (continuous) {
            // Legacy movement caps distance, while retaining powered rail momentum above that cap.
            momentum = legacySpeedBeforeBrake(previous.speed(), previousShape, direction);
            if (isBrakeRail(previousRail)) {
                momentum = momentum < BRAKE_STOP_THRESHOLD ? 0.0 : momentum * 0.5;
            }
            if (momentum > 0.0) {
                momentum = Math.max(0.0, momentum * legacyDrag - 0.05 * movement.getY());
            }
            if (boosted && momentum > 0.01) {
                momentum += POWERED_RAIL_BOOST;
            }
        }
        brakeMomentum.put(minecart, new BrakeMomentum(tick, nextRail, direction, momentum));

        if (!isBrakeRail(nextRail)) {
            return;
        }

        // Let Paper apply its brake and move the cart. Supply the momentum that produces
        // the legacy travel distance, including the rider factor and downhill acceleration.
        double beforeBrake = legacySpeedBeforeBrake(momentum, nextShape, direction);
        double preparedSpeed = 0.0;
        if (beforeBrake >= BRAKE_STOP_THRESHOLD) {
            double riderFactor = minecart.isEmpty() ? 1.0 : 0.75;
            double experimentalDrag = frictionDisabled ? 1.0 : (emptyWithDrag ? 0.975 : 0.997);
            double brakeInput = Math.max(BRAKE_STOP_THRESHOLD, beforeBrake * riderFactor / experimentalDrag);
            double slopeSign = -horizontalDot(direction, uphillDirection(nextShape));
            preparedSpeed = brakeInput - slopeSign * BASE_SLOPE_ACCELERATION;
            if (preparedSpeed * 0.02 > BASE_SLOPE_ACCELERATION) {
                preparedSpeed = brakeInput / (1.0 + slopeSign * 0.02);
            }
        }
        minecart.setVelocity(direction.clone().multiply(preparedSpeed).setY(velocity.getY()));
    }

    private Block experimentalRailAt(Location location) {
        // Match Paper's rail lookup near the upper end of a slope.
        Block below = location.getWorld().getBlockAt(location.getBlockX(),
                Location.locToBlock(location.getY() - 0.1 - 1.0e-5), location.getBlockZ());
        if (Tag.RAILS.isTagged(below.getType())) {
            return below;
        }
        Block current = location.getBlock();
        return Tag.RAILS.isTagged(current.getType()) ? current : null;
    }

    private boolean followsRailAxis(Vector direction, Rail.Shape shape) {
        return switch (shape) {
            case EAST_WEST, ASCENDING_EAST, ASCENDING_WEST -> Math.abs(direction.getX()) > 0.99;
            case NORTH_SOUTH, ASCENDING_NORTH, ASCENDING_SOUTH -> Math.abs(direction.getZ()) > 0.99;
            default -> false;
        };
    }

    private boolean isBrakeRail(Block block) {
        return block.getType() == Material.POWERED_RAIL && !((Powerable) block.getBlockData()).isPowered();
    }

    private double legacySpeedBeforeBrake(double speed, Rail.Shape shape, Vector direction) {
        double slopeSpeed = BASE_SLOPE_ACCELERATION * horizontalDot(direction, uphillDirection(shape));
        return Math.clamp(speed - slopeSpeed, 0.0, LEGACY_MOMENTUM_LIMIT);
    }

    private record BrakeMomentum(int tick, Block rail, Vector direction, double speed) {}

    private void applyBlockIfEntered(Minecart minecart, Block support, String lastBlock) {
        if (!blockKey(support).equals(lastBlock)) {
            applyTrackBlock(minecart, support);
        }
    }

    private void applyTrackBlock(Minecart minecart, Block support) {
        Material material = support.getType();
        double speed = currentSpeed(minecart);

        if (isCopperBlock(material)) {
            speed *= COPPER_MULTIPLIER;
        } else if (material == Material.GOLD_BLOCK) {
            speed *= GOLD_MULTIPLIER;
        } else if (material == Material.IRON_BLOCK) {
            speed = DEFAULT_SPEED_METERS_PER_SECOND;
        } else {
            return;
        }

        if (Double.isFinite(speed) && speed > 0.0) {
            setSpeed(minecart, speed);
        }
    }

    private void ensureSpeed(Minecart minecart) {
        PersistentDataContainer data = minecart.getPersistentDataContainer();
        Double storedSpeed = data.get(speedKey, PersistentDataType.DOUBLE);
        if (storedSpeed == null || !Double.isFinite(storedSpeed) || storedSpeed <= 0.0) {
            setSpeed(minecart, DEFAULT_SPEED_METERS_PER_SECOND);
        } else {
            setSpeed(minecart, storedSpeed);
        }
    }

    private double currentSpeed(Minecart minecart) {
        Double storedSpeed = minecart.getPersistentDataContainer().get(speedKey, PersistentDataType.DOUBLE);
        if (storedSpeed == null || !Double.isFinite(storedSpeed) || storedSpeed <= 0.0) {
            return DEFAULT_SPEED_METERS_PER_SECOND;
        }
        return Math.min(storedSpeed, MAX_SPEED_METERS_PER_SECOND);
    }

    private void setSpeed(Minecart minecart, double metersPerSecond) {
        double cappedSpeed = Math.max(0.0, Math.min(metersPerSecond, MAX_SPEED_METERS_PER_SECOND));
        minecart.setMaxSpeed(cappedSpeed / TICKS_PER_SECOND);
        minecart.getPersistentDataContainer().set(speedKey, PersistentDataType.DOUBLE, cappedSpeed);
    }

    private Block trackSupportBlock(Location location) {
        Block rail = railBlockAt(location);
        if (rail != null) {
            return rail.getRelative(0, -1, 0);
        }
        return location.getWorld().getBlockAt(location.getBlockX(), location.getBlockY() - 1, location.getBlockZ());
    }

    private Block railBlockAt(Location location) {
        int x = location.getBlockX();
        int z = location.getBlockZ();
        int y = location.getBlockY();
        Block closestRail = null;
        double closestRailDistance = Double.MAX_VALUE;

        for (int candidateY = y - 1; candidateY <= y + 1; candidateY++) {
            Block candidate = location.getWorld().getBlockAt(x, candidateY, z);
            if (Tag.RAILS.isTagged(candidate.getType())) {
                double railDistance = Math.abs(location.getY() - (candidateY + 0.0625));
                if (railDistance < closestRailDistance) {
                    closestRail = candidate;
                    closestRailDistance = railDistance;
                }
            }
        }

        return closestRail;
    }

    private boolean isCopperBlock(Material material) {
        String name = material.name();
        if (name.startsWith("WAXED_")) {
            name = name.substring("WAXED_".length());
        }
        return name.equals("COPPER_BLOCK")
                || name.equals("EXPOSED_COPPER")
                || name.equals("WEATHERED_COPPER")
                || name.equals("OXIDIZED_COPPER");
    }

    private void applyTrackMotion(Minecart minecart, Location previousLocation, Location location, Vector movement) {
        double maxBlocksPerTick = currentSpeed(minecart) / TICKS_PER_SECOND;
        minecart.setMaxSpeed(maxBlocksPerTick);
        if (movement == null) {
            return;
        }

        Vector velocityBeforeCorrection = horizontalVector(minecart.getVelocity());
        Block railBlock = railBlockAt(location);
        boolean corrected = false;
        if (railBlock == null) {
            Vector movementDirection = horizontalVector(movement);
            if (movementDirection.lengthSquared() < 1.0e-8) {
                movementDirection = velocityBeforeCorrection;
            }
            Block previousRail = railBlockAt(previousLocation);
            railBlock = nearestRailBlock(minecart, location, movementDirection, previousRail);
            if (railBlock == null) {
                clearSlopeDirection(minecart);
                return;
            }
            location = railCenterLocation(location, railBlock);
            corrected = true;
            UUID id = minecart.getUniqueId();
            correctingMinecarts.add(id);
            try {
                minecart.teleport(location);
            } finally {
                correctingMinecarts.remove(id);
            }
        } else {
            Location aligned = railAlignedLocation(location, railBlock);
            if (aligned.distanceSquared(location) > 0.04) {
                corrected = true;
                UUID id = minecart.getUniqueId();
                correctingMinecarts.add(id);
                try {
                    minecart.teleport(aligned);
                } finally {
                    correctingMinecarts.remove(id);
                }
                location = aligned;
            }
        }

        if (!(railBlock.getBlockData() instanceof Rail railData)) {
            return;
        }
        Rail.Shape shape = railData.getShape();
        Vector direction = trackDirection(
                minecart, railBlock, shape, movement, velocityBeforeCorrection, location);
        boolean brakingAtDefaultSpeed =
                Math.abs(maxBlocksPerTick - DEFAULT_SPEED_PER_TICK) < 1.0e-8 && isBrakeRail(railBlock);
        if (brakingAtDefaultSpeed) {
            minecart.getPersistentDataContainer().set(
                    lastRailSpeedKey, PersistentDataType.DOUBLE, velocityBeforeCorrection.length());
        } else {
            maintainUphillMomentum(minecart, shape, direction, maxBlocksPerTick);
        }

        if (corrected) {
            double speed = horizontalVector(minecart.getVelocity()).length();
            if (speed < 1.0e-8 && !brakingAtDefaultSpeed) {
                speed = horizontalVector(movement).length();
            }
            if (direction != null && direction.lengthSquared() > 1.0e-8 && speed > 1.0e-8) {
                minecart.setVelocity(new Vector(direction.getX() * speed, 0.0, direction.getZ() * speed));
            }
        }
    }

    private void maintainUphillMomentum(
            Minecart minecart, Rail.Shape shape, Vector direction, double maxBlocksPerTick) {
        PersistentDataContainer data = minecart.getPersistentDataContainer();
        Vector velocity = horizontalVector(minecart.getVelocity());
        double currentSpeed = velocity.length();
        Double priorRailSpeed = data.get(lastRailSpeedKey, PersistentDataType.DOUBLE);

        if (!isAscending(shape) || direction == null) {
            data.set(lastRailSpeedKey, PersistentDataType.DOUBLE, currentSpeed);
            return;
        }

        Integer slopeDirection = data.get(slopeDirectionKey, PersistentDataType.INTEGER);
        if (slopeDirection == null || slopeDirection <= 0) {
            data.set(lastRailSpeedKey, PersistentDataType.DOUBLE, currentSpeed);
            return;
        }

        double targetSpeed = priorRailSpeed == null || !Double.isFinite(priorRailSpeed)
                ? currentSpeed
                : priorRailSpeed;
        targetSpeed = Math.min(targetSpeed, maxBlocksPerTick);

        if (currentSpeed < targetSpeed && targetSpeed > 1.0e-8) {
            minecart.setVelocity(new Vector(
                    direction.getX() * targetSpeed,
                    0.0,
                    direction.getZ() * targetSpeed));
        } else if (currentSpeed > targetSpeed) {
            // Keep boosts from powered rails; the raised speed becomes the new uphill baseline.
            targetSpeed = Math.min(currentSpeed, maxBlocksPerTick);
        }
        data.set(lastRailSpeedKey, PersistentDataType.DOUBLE, targetSpeed);
    }

    private Vector trackDirection(
            Minecart minecart, Block railBlock, Rail.Shape shape, Vector movement,
            Vector priorVelocity, Location location) {
        if (isAscending(shape)) {
            Vector uphill = uphillDirection(shape);
            PersistentDataContainer data = minecart.getPersistentDataContainer();
            String shapeName = shape.name();
            String previousShape = data.get(slopeShapeKey, PersistentDataType.STRING);
            Integer direction = data.get(slopeDirectionKey, PersistentDataType.INTEGER);
            if (!shapeName.equals(previousShape)) {
                direction = null;
            }
            if (direction == null || direction == 0) {
                double heading = horizontalDot(movement, uphill);
                if (Math.abs(heading) < 1.0e-6) {
                    heading = priorVelocity.dot(uphill);
                }
                if (Math.abs(heading) < 1.0e-6) {
                    return null;
                }
                direction = heading > 0.0 ? 1 : -1;
                data.set(slopeShapeKey, PersistentDataType.STRING, shapeName);
                data.set(slopeDirectionKey, PersistentDataType.INTEGER, direction);
            }
            return uphill.multiply(direction);
        }

        clearSlopeDirection(minecart);
        if (isCurve(shape)) {
            Vector tangent = curveTangent(location, railBlock, shape);
            double heading = horizontalDot(movement, tangent);
            if (Math.abs(heading) < 1.0e-6) {
                heading = horizontalDot(priorVelocity, tangent);
            }
            if (Math.abs(heading) < 1.0e-6) {
                return null;
            }
            return tangent.multiply(heading > 0.0 ? 1.0 : -1.0);
        }

        Vector axis = switch (shape) {
            case EAST_WEST -> new Vector(1.0, 0.0, 0.0);
            case NORTH_SOUTH -> new Vector(0.0, 0.0, 1.0);
            default -> null;
        };
        if (axis == null) {
            return null;
        }
        double heading = horizontalDot(movement, axis);
        if (Math.abs(heading) < 1.0e-6) {
            heading = priorVelocity.dot(axis);
        }
        if (Math.abs(heading) < 1.0e-6) {
            return null;
        }
        return axis.multiply(heading > 0.0 ? 1.0 : -1.0);
    }

    private Block nearestRailBlock(
            Minecart minecart, Location location, Vector movementDirection, Block previousRail) {
        if (movementDirection == null
                || movementDirection.lengthSquared() < 1.0e-8
                || previousRail == null) {
            return null;
        }
        Vector heading = movementDirection.clone().normalize();
        Set<String> connectedRails = connectedRailsWithin(previousRail);
        int x = location.getBlockX();
        int y = location.getBlockY();
        int z = location.getBlockZ();
        Block nearest = null;
        double bestDistanceSquared = RAIL_REATTACH_RADIUS * RAIL_REATTACH_RADIUS;
        for (int candidateX = x - 3; candidateX <= x + 3; candidateX++) {
            for (int candidateZ = z - 3; candidateZ <= z + 3; candidateZ++) {
                for (int candidateY = y - 2; candidateY <= y + 2; candidateY++) {
                    Block candidate = location.getWorld().getBlockAt(candidateX, candidateY, candidateZ);
                    if (!Tag.RAILS.isTagged(candidate.getType())) {
                        continue;
                    }
                    Location closestPoint = railCenterLocation(location, candidate);
                    Vector offset = closestPoint.toVector().subtract(location.toVector());
                    double forwardDistance = horizontalDot(offset, heading);
                    if (forwardDistance <= 0.05 || forwardDistance > RAIL_REATTACH_RADIUS) {
                        continue;
                    }
                    double lateralX = offset.getX() - heading.getX() * forwardDistance;
                    double lateralZ = offset.getZ() - heading.getZ() * forwardDistance;
                    if (lateralX * lateralX + lateralZ * lateralZ
                            > RAIL_REATTACH_MAX_LATERAL_DISTANCE * RAIL_REATTACH_MAX_LATERAL_DISTANCE) {
                        continue;
                    }
                    double distanceSquared = location.distanceSquared(closestPoint);
                    if (distanceSquared >= bestDistanceSquared
                            || !connectedRails.contains(blockKey(candidate))
                            || !reattachmentPathIsClear(minecart, location, closestPoint)) {
                        continue;
                    }
                    bestDistanceSquared = distanceSquared;
                    nearest = candidate;
                }
            }
        }
        return nearest;
    }

    private Set<String> connectedRailsWithin(Block start) {
        Queue<Block> pending = new ArrayDeque<>();
        Map<String, Integer> depths = new HashMap<>();
        Set<String> connected = new HashSet<>();
        String startKey = blockKey(start);
        pending.add(start);
        depths.put(startKey, 0);
        connected.add(startKey);

        while (!pending.isEmpty()) {
            Block current = pending.remove();
            int depth = depths.get(blockKey(current));
            if (depth >= MAX_RAIL_CONNECTION_STEPS) {
                continue;
            }

            for (int offsetX = -1; offsetX <= 1; offsetX++) {
                for (int offsetY = -1; offsetY <= 1; offsetY++) {
                    for (int offsetZ = -1; offsetZ <= 1; offsetZ++) {
                        if (offsetX == 0 && offsetY == 0 && offsetZ == 0) {
                            continue;
                        }
                        Block neighbor = current.getRelative(offsetX, offsetY, offsetZ);
                        if (!Tag.RAILS.isTagged(neighbor.getType())) {
                            continue;
                        }
                        String neighborKey = blockKey(neighbor);
                        if (connected.contains(neighborKey)
                                || !railsShareEndpoint(current, neighbor)) {
                            continue;
                        }
                        connected.add(neighborKey);
                        pending.add(neighbor);
                        depths.put(neighborKey, depth + 1);
                    }
                }
            }
        }
        return connected;
    }

    private boolean railsShareEndpoint(Block first, Block second) {
        for (Vector firstEndpoint : railEndpoints(first)) {
            for (Vector secondEndpoint : railEndpoints(second)) {
                if (firstEndpoint.distanceSquared(secondEndpoint) <= 1.0e-6) {
                    return true;
                }
            }
        }
        return false;
    }

    private Vector[] railEndpoints(Block railBlock) {
        Rail.Shape shape = ((Rail) railBlock.getBlockData()).getShape();
        double x = railBlock.getX();
        double y = railBlock.getY() + 0.0625;
        double z = railBlock.getZ();
        return switch (shape) {
            case EAST_WEST -> new Vector[] {
                    new Vector(x, y, z + 0.5), new Vector(x + 1.0, y, z + 0.5)
            };
            case NORTH_SOUTH -> new Vector[] {
                    new Vector(x + 0.5, y, z), new Vector(x + 0.5, y, z + 1.0)
            };
            case ASCENDING_EAST -> new Vector[] {
                    new Vector(x, y, z + 0.5), new Vector(x + 1.0, y + 1.0, z + 0.5)
            };
            case ASCENDING_WEST -> new Vector[] {
                    new Vector(x, y + 1.0, z + 0.5), new Vector(x + 1.0, y, z + 0.5)
            };
            case ASCENDING_NORTH -> new Vector[] {
                    new Vector(x + 0.5, y + 1.0, z), new Vector(x + 0.5, y, z + 1.0)
            };
            case ASCENDING_SOUTH -> new Vector[] {
                    new Vector(x + 0.5, y, z), new Vector(x + 0.5, y + 1.0, z + 1.0)
            };
            case SOUTH_EAST, SOUTH_WEST, NORTH_WEST, NORTH_EAST -> new Vector[] {
                    curveEndpoint(railBlock, shape, false).toVector(),
                    curveEndpoint(railBlock, shape, true).toVector()
            };
        };
    }

    private boolean reattachmentPathIsClear(Minecart minecart, Location start, Location destination) {
        if (start.getWorld() != destination.getWorld()) {
            return false;
        }
        double dx = destination.getX() - start.getX();
        double dy = destination.getY() - start.getY();
        double dz = destination.getZ() - start.getZ();
        double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
        int samples = Math.max(1, (int) Math.ceil(distance * RAIL_REATTACH_PATH_SAMPLES_PER_BLOCK));
        for (int i = 1; i <= samples; i++) {
            double progress = (double) i / samples;
            Location sample = new Location(
                    start.getWorld(),
                    start.getX() + dx * progress,
                    start.getY() + dy * progress,
                    start.getZ() + dz * progress,
                    start.getYaw(),
                    start.getPitch());
            if (minecart.collidesAt(sample)) {
                return false;
            }
        }
        return true;
    }

    private Location railAlignedLocation(Location location, Block railBlock) {
        Rail.Shape shape = ((Rail) railBlock.getBlockData()).getShape();
        if (isCurve(shape)) {
            Vector point = projectOntoCurve(location, railBlock, shape);
            return new Location(location.getWorld(), point.getX(), trackHeight(railBlock, shape,
                    point.getX(), point.getZ()), point.getZ(), location.getYaw(), location.getPitch());
        }
        double x = location.getX();
        double y = trackHeight(railBlock, shape, x, location.getZ());
        double z = location.getZ();
        if (shape == Rail.Shape.EAST_WEST
                || shape == Rail.Shape.ASCENDING_EAST
                || shape == Rail.Shape.ASCENDING_WEST) {
            z = railBlock.getZ() + 0.5;
        } else if (shape == Rail.Shape.NORTH_SOUTH
                || shape == Rail.Shape.ASCENDING_NORTH
                || shape == Rail.Shape.ASCENDING_SOUTH) {
            x = railBlock.getX() + 0.5;
        }
        return new Location(location.getWorld(), x, y, z, location.getYaw(), location.getPitch());
    }

    private Location railCenterLocation(Location location, Block railBlock) {
        Rail.Shape shape = ((Rail) railBlock.getBlockData()).getShape();
        if (isCurve(shape)) {
            Vector point = projectOntoCurve(location, railBlock, shape);
            return new Location(location.getWorld(), point.getX(), trackHeight(railBlock, shape,
                    point.getX(), point.getZ()), point.getZ(), location.getYaw(), location.getPitch());
        }
        double x = railBlock.getX() + 0.5;
        double z = railBlock.getZ() + 0.5;
        double y = trackHeight(railBlock, shape, x, z);
        return new Location(location.getWorld(), x, y, z, location.getYaw(), location.getPitch());
    }

    private Vector curveTangent(Location location, Block railBlock, Rail.Shape shape) {
        Vector first = curveEndpoint(railBlock, shape, false).toVector();
        Vector second = curveEndpoint(railBlock, shape, true).toVector();
        return second.subtract(first).setY(0.0).normalize();
    }

    private Vector projectOntoCurve(Location location, Block railBlock, Rail.Shape shape) {
        Vector start = curveEndpoint(railBlock, shape, false).toVector();
        Vector end = curveEndpoint(railBlock, shape, true).toVector();
        Vector segment = end.clone().subtract(start);
        double denominator = segment.getX() * segment.getX() + segment.getZ() * segment.getZ();
        Vector offset = new Vector(location.getX() - start.getX(), 0.0, location.getZ() - start.getZ());
        double progress = (offset.getX() * segment.getX() + offset.getZ() * segment.getZ()) / denominator;
        progress = clamp01(progress);
        return start.add(segment.multiply(progress));
    }

    private Location curveEndpoint(Block railBlock, Rail.Shape shape, boolean second) {
        double x;
        double z;
        switch (shape) {
            case SOUTH_EAST -> {
                x = railBlock.getX() + (second ? 1.0 : 0.5);
                z = railBlock.getZ() + (second ? 0.5 : 1.0);
            }
            case SOUTH_WEST -> {
                x = railBlock.getX() + (second ? 0.0 : 0.5);
                z = railBlock.getZ() + (second ? 0.5 : 1.0);
            }
            case NORTH_WEST -> {
                x = railBlock.getX() + (second ? 0.0 : 0.5);
                z = railBlock.getZ() + (second ? 0.5 : 0.0);
            }
            case NORTH_EAST -> {
                x = railBlock.getX() + (second ? 1.0 : 0.5);
                z = railBlock.getZ() + (second ? 0.5 : 0.0);
            }
            default -> {
                x = railBlock.getX() + 0.5;
                z = railBlock.getZ() + 0.5;
            }
        }
        return new Location(railBlock.getWorld(), x, railBlock.getY() + 0.0625, z);
    }

    private double trackHeight(Block railBlock, Rail.Shape shape, double x, double z) {
        double height = railBlock.getY() + 0.0625;
        return switch (shape) {
            case ASCENDING_EAST -> height + clamp01(x - railBlock.getX());
            case ASCENDING_WEST -> height + clamp01(1.0 - (x - railBlock.getX()));
            case ASCENDING_NORTH -> height + clamp01(1.0 - (z - railBlock.getZ()));
            case ASCENDING_SOUTH -> height + clamp01(z - railBlock.getZ());
            default -> height;
        };
    }

    private double clamp01(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    private Vector horizontalVector(Vector vector) {
        return vector == null ? new Vector() : vector.clone().setY(0.0);
    }

    private double horizontalDot(Vector first, Vector second) {
        if (first == null) {
            return 0.0;
        }
        return first.getX() * second.getX() + first.getZ() * second.getZ();
    }

    private boolean isAscending(Rail.Shape shape) {
        return switch (shape) {
            case ASCENDING_EAST, ASCENDING_WEST, ASCENDING_NORTH, ASCENDING_SOUTH -> true;
            default -> false;
        };
    }

    private boolean isCurve(Rail.Shape shape) {
        return switch (shape) {
            case SOUTH_EAST, SOUTH_WEST, NORTH_WEST, NORTH_EAST -> true;
            default -> false;
        };
    }

    private Vector uphillDirection(Rail.Shape shape) {
        return switch (shape) {
            case ASCENDING_EAST -> new Vector(1.0, 0.0, 0.0);
            case ASCENDING_WEST -> new Vector(-1.0, 0.0, 0.0);
            case ASCENDING_NORTH -> new Vector(0.0, 0.0, -1.0);
            case ASCENDING_SOUTH -> new Vector(0.0, 0.0, 1.0);
            default -> new Vector(0.0, 0.0, 0.0);
        };
    }

    private void clearSlopeDirection(Minecart minecart) {
        PersistentDataContainer data = minecart.getPersistentDataContainer();
        data.remove(slopeShapeKey);
        data.remove(slopeDirectionKey);
    }

    private String blockKey(Block block) {
        UUID worldId = block.getWorld().getUID();
        return worldId + ":" + block.getX() + ":" + block.getY() + ":" + block.getZ();
    }

    private static final class TickDistanceHistory {
        private final int[] ticks = new int[SPEED_SAMPLE_WINDOW_TICKS];
        private final double[] distances = new double[SPEED_SAMPLE_WINDOW_TICKS];
        private boolean initialized;
        private int firstTick;

        private void record(int tick, double distance) {
            if (!initialized) {
                firstTick = tick;
                initialized = true;
            }

            int slot = Math.floorMod(tick, SPEED_SAMPLE_WINDOW_TICKS);
            if (ticks[slot] != tick) {
                ticks[slot] = tick;
                distances[slot] = 0.0;
            }
            distances[slot] += distance;
        }

        private double averageMetersPerSecond(int currentTick) {
            int elapsedTicks = Math.max(1, Math.min(
                    SPEED_SAMPLE_WINDOW_TICKS,
                    currentTick - firstTick + 1));
            double distance = 0.0;
            for (int age = 0; age < elapsedTicks; age++) {
                int tick = currentTick - age;
                int slot = Math.floorMod(tick, SPEED_SAMPLE_WINDOW_TICKS);
                if (ticks[slot] == tick) {
                    distance += distances[slot];
                }
            }
            return distance / elapsedTicks * TICKS_PER_SECOND;
        }
    }
}
