package ru.soscreate.igrok;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.Material;
import org.bukkit.FluidCollisionMode;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Openable;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Bounded A* ground navigation. It only examines already-loaded chunks and
 * never requests chunk generation. Movement is applied through server physics.
 */
final class AgentNavigator {
    private record Node(int x, int y, int z) { }
    private record OpenNode(Node node, double g, double f) { }

    private final Player bot;
    private final AgentSkillBook skills;
    private final SurvivalController survival;
    private final IgrokPlugin plugin;
    private final List<Node> path = new ArrayList<>();
    /** Landing nodes whose previous A* edge crosses exactly one unsupported block. */
    private final Set<Node> gapJumpTargets = new HashSet<>();
    private int gapJumpsCompleted;
    // A collision can reveal a narrow obstacle that a simple passability test misses.
    // Temporarily blacklist that next cell so A* chooses another side instead of retrying it.
    private final Map<Node, Integer> blockedNodesUntil = new HashMap<>();
    private final Map<Node, Integer> blockedNodeFailures = new HashMap<>();
    private Block obstacleTarget;
    private int obstacleBreakTicks;
    private int obstacleBreakCooldown;
    private Node plannedDestination;
    private int pathIndex;
    private int stuckTicks;
    private int retryCooldown;
    private Location previousPosition;
    private Location lastRequestedDestination;
    private Node finalGoal;
    private Node cachedGoal;
    private int goalLookupCooldown;
    private int lastSearchExpanded;
    private int lastSearchPolled;
    private int routeLegs;
    private String lastPathFailure = "not-planned";
    private int gaitTick;
    private int nextSprintDecisionTick;
    private int sprintUntilTick;
    private boolean sprinting;
    private int doorCheckCooldown;
    private Node jumpPrimedNode;
    private int jumpStartedTick = Integer.MIN_VALUE;
    private int routeVariant;
    private int lastTurnUpdateTick = Integer.MIN_VALUE;
    private BehaviorVariantEngine.RouteStyle routeStyle =
            BehaviorVariantEngine.RouteStyle.SAFE_GROUND;
    private BehaviorVariantEngine.RiskStyle riskStyle =
            BehaviorVariantEngine.RiskStyle.BALANCED;
    private int behaviorVariantId = -1;
    // Bounded local route memory: successful cells can be reused as corridors
    // or deliberately avoided by an exploration-oriented behavior.
    private final LinkedHashMap<Node, Integer> routeVisits =
            new LinkedHashMap<>(128, 0.75f, true);
    private static final int MAX_ROUTE_VISITS = 1024;

    /**
     * Installs the selected tactical profile into A*. A changed profile invalidates
     * only the cached path, never the current velocity or server physics state.
     */
    void setBehaviorProfile(BehaviorVariantEngine.Variant variant) {
        if (variant == null || variant.id() == behaviorVariantId) return;
        behaviorVariantId = variant.id();
        routeStyle = variant.routeStyle();
        riskStyle = variant.riskStyle();
        path.clear();
        gapJumpTargets.clear();
        pathIndex = 0;
        plannedDestination = null;
        cachedGoal = null;
        finalGoal = null;
        goalLookupCooldown = 0;
    }

    AgentNavigator(Player bot) {
        this(bot, null, null, null);
    }

    AgentNavigator(Player bot, AgentSkillBook skills) {
        this(bot, skills, null, null);
    }

    AgentNavigator(Player bot, AgentSkillBook skills, SurvivalController survival) {
        this(bot, skills, survival, null);
    }

    AgentNavigator(Player bot, AgentSkillBook skills, SurvivalController survival, IgrokPlugin plugin) {
        this.bot = bot;
        this.skills = skills;
        this.survival = survival;
        this.plugin = plugin;
    }

    private int pathSearchBudget() {
        int level = skills == null ? 0 : Math.max(0, skills.level("navigation"));
        // More room for detours while keeping synchronous A* work strictly bounded.
        return 224 + Math.min(160, level * 8);
    }

    private int pathRadius() {
        int level = skills == null ? 0 : Math.max(0, skills.level("navigation"));
        return 18 + Math.min(8, level / 2);
    }

    boolean moveTo(Location destination) {
        return moveTo(destination, false);
    }

    /**
     * Walk normally; sprint is used only when the caller marks the journey urgent or long.
     * Returns true while a valid route is progressing and after arrival; false only when
     * the destination is invalid or no safe route/local step can be made.
     */
    boolean moveTo(Location destination, boolean allowSprint) {
        updateGait(allowSprint);
        if (retryCooldown > 0) {
            retryCooldown--;
            return true;
        }
        if (destination == null || destination.getWorld() == null
                || destination.getWorld() != bot.getWorld()) {
            lastPathFailure = "invalid-or-cross-world-destination";
            failPath();
            return false;
        }
        tryOpenDoorAhead(destination);

        boolean destinationChanged = lastRequestedDestination == null
                || lastRequestedDestination.getWorld() != destination.getWorld()
                || lastRequestedDestination.getBlockX() != destination.getBlockX()
                || lastRequestedDestination.getBlockY() != destination.getBlockY()
                || lastRequestedDestination.getBlockZ() != destination.getBlockZ();
        if (destinationChanged) {
            lastRequestedDestination = destination.clone();
            finalGoal = null;
            cachedGoal = selectLocalGoal(destination);
            plannedDestination = null;
            path.clear();
            gapJumpTargets.clear();
            gapJumpsCompleted = 0;
            pathIndex = 0;
            routeLegs = 0;
            stuckTicks = 0;
            goalLookupCooldown = 8;
        } else if (goalLookupCooldown > 0) {
            goalLookupCooldown--;
        }

        if (cachedGoal == null) cachedGoal = selectLocalGoal(destination);
        if (cachedGoal == null) {
            lastPathFailure = "no-safe-loaded-frontier";
            if (moveDirectlyToward(destination)) {
                retryCooldown = 2;
                return true;
            }
            failPath();
            return false;
        }
        if (!bot.getWorld().isChunkLoaded(cachedGoal.x() >> 4, cachedGoal.z() >> 4)) {
            cachedGoal = null;
            plannedDestination = null;
            path.clear();
            gapJumpTargets.clear();
            pathIndex = 0;
            retryCooldown = 2;
            clearMovementIntent();
            return true;
        }

        // Reaching an intermediate A* endpoint is not a failed trip. Plan the
        // next leg from the new position until the original destination is near.
        if (plannedDestination != null && pathIndex >= path.size()) {
            if (isNearDestination(destination)) {
                stop();
                lastPathFailure = "none";
                return true;
            }
            if (!advanceRouteSegment(destination)) {
                lastPathFailure = "could-not-advance-route-segment";
                if (moveDirectlyToward(destination)) {
                    retryCooldown = 2;
                    return true;
                }
                failPath();
                return false;
            }
        }

        if (plannedDestination == null || !plannedDestination.equals(cachedGoal)
                || path.isEmpty() || stuckTicks > 8) {
            if (!buildPath(cachedGoal)) {
                // A* can exhaust its bounded search in a maze-like area. Keep
                // making one collision-checked local step, then retry shortly.
                if (moveDirectlyToward(destination)) {
                    retryCooldown = 2;
                    return true;
                }
                if (tryClearObstacleAhead(destination)) return true;
                lastPathFailure = "astar-no-route-and-no-safe-local-step";
                failPath();
                return false;
            } else if (routeLegs == 0) {
                // Count the initial successful A* leg as well as later segments.
                // advanceRouteSegment() counts every subsequent leg; previously
                // this diagnostic counted only transitions, making a genuine
                // two-leg journey report "legs=1" and fail the Paper smoke test.
                routeLegs = 1;
            }
        }

        while (pathIndex < path.size() && reached(path.get(pathIndex))) {
            Node reachedNode = path.get(pathIndex++);
            if (gapJumpTargets.remove(reachedNode)) gapJumpsCompleted++;
            recordVisitedNode(reachedNode);
            blockedNodesUntil.remove(reachedNode);
            blockedNodeFailures.remove(reachedNode);
            if (reachedNode.equals(jumpPrimedNode)) jumpPrimedNode = null;
            stuckTicks = 0;
        }

        if (pathIndex >= path.size()) {
            if (isNearDestination(destination)) {
                stop();
                lastPathFailure = "none";
                return false;
            }
            if (!advanceRouteSegment(destination)) {
                lastPathFailure = "segment-complete-but-next-leg-unavailable";
                if (moveDirectlyToward(destination)) {
                    retryCooldown = 2;
                    return true;
                }
                failPath();
                return false;
            }
            while (pathIndex < path.size() && reached(path.get(pathIndex))) {
                Node reachedNode = path.get(pathIndex++);
                recordVisitedNode(reachedNode);
                blockedNodesUntil.remove(reachedNode);
                blockedNodeFailures.remove(reachedNode);
            }
            if (pathIndex >= path.size()) {
                cachedGoal = null;
                plannedDestination = null;
                retryCooldown = 2;
                clearMovementIntent();
                return true;
            }
        }

        Node next = path.get(pathIndex);
        World currentWorld = bot.getWorld();
        pruneBlockedNodes();
        if (!currentWorld.isChunkLoaded(next.x() >> 4, next.z() >> 4) || !standable(currentWorld, next)) {
            path.clear();
            gapJumpTargets.clear();
            pathIndex = 0;
            plannedDestination = null;
            cachedGoal = null;
            retryCooldown = 2;
            clearMovementIntent();
            return true;
        }
        Location current = bot.getLocation();
        boolean gapJump = gapJumpTargets.contains(next);
        boolean gapJumpAlreadyLaunched = gapJump && next.equals(jumpPrimedNode) && !bot.isOnGround();
        if (gapJump ? (!gapJumpAlreadyLaunched && !hasGapJumpClearance(currentWorld, current, next))
                : !hasClearPlayerWidth(currentWorld, current, next)) {
            markBlocked(next);
            path.clear();
            gapJumpTargets.clear();
            pathIndex = 0;
            plannedDestination = null;
            stuckTicks = 0;
            clearMovementIntent();
            return true;
        }

        double dx = next.x() + 0.5 - current.getX();
        double dz = next.z() + 0.5 - current.getZ();
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        if (horizontal < 0.04) {
            pathIndex++;
            return pathIndex < path.size();
        }

        dx /= horizontal;
        dz /= horizontal;
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        double turnError = turnToward(yaw);
        double vertical = bot.isOnGround() ? 0.0 : bot.getVelocity().getY();
        double alignment = turnError > 110.0 ? 0.48 : turnError > 65.0 ? 0.68 : 1.0;
        double speed = movementSpeed() * alignment;
        if (gapJump) {
            if (bot.isOnGround() && !next.equals(jumpPrimedNode)) {
                jumpPrimedNode = next;
                jumpStartedTick = bot.getTicksLived();
                vertical = 0.42;
            }
            // Keep enough forward momentum to cross a one-block hole before
            // vanilla gravity brings the player back down.
            if (next.equals(jumpPrimedNode)
                    && bot.getTicksLived() - jumpStartedTick < 5) {
                speed = Math.max(speed, 0.30);
            } else if (next.equals(jumpPrimedNode)
                    && bot.isOnGround() && bot.getTicksLived() - jumpStartedTick > 5) {
                markBlocked(next);
                jumpPrimedNode = null;
                path.clear();
                gapJumpTargets.clear();
                plannedDestination = null;
                clearMovementIntent();
                return true;
            }
        } else if (next.y() > current.getBlockY()) {
            if (bot.isOnGround() && !next.equals(jumpPrimedNode)) {
                Block feet = current.getBlock();
                if (feet.getRelative(0, 1, 0).isPassable()
                        && feet.getRelative(0, 2, 0).isPassable()) {
                    jumpPrimedNode = next;
                    jumpStartedTick = bot.getTicksLived();
                    vertical = 0.42;
                } else {
                    markBlocked(next);
                    path.clear();
                    gapJumpTargets.clear();
                    plannedDestination = null;
                    clearMovementIntent();
                    return true;
                }
            }
            if (next.equals(jumpPrimedNode)
                    && bot.getTicksLived() - jumpStartedTick < 4) {
                speed = Math.min(speed, 0.035);
            } else if (next.equals(jumpPrimedNode)
                    && bot.isOnGround() && bot.getTicksLived() - jumpStartedTick > 5) {
                markBlocked(next);
                jumpPrimedNode = null;
                path.clear();
                gapJumpTargets.clear();
                plannedDestination = null;
                clearMovementIntent();
                return true;
            }
        }
        applyHorizontalVelocity(dx, dz, speed);
        if (vertical > bot.getVelocity().getY()) {
            Vector velocity = bot.getVelocity();
            bot.setVelocity(new Vector(velocity.getX(), vertical, velocity.getZ()));
        }

        Location now = bot.getLocation();
        if (previousPosition != null && now.distanceSquared(previousPosition) < 0.0025) {
            stuckTicks++;
        } else {
            stuckTicks = 0;
        }
        previousPosition = now.clone();
        if (stuckTicks > 8) {
            // Detour was attempted first. When every checked step is blocked,
            // clear only a visible, natural, low-hardness block in the travel lane.
            if (tryClearObstacleAhead(destination)) return true;
            if (pathIndex < path.size()) markBlocked(path.get(pathIndex));
            path.clear();
            gapJumpTargets.clear();
            plannedDestination = null;
            retryCooldown = 3;
            if (bot.isOnGround()) {
                Block feet = bot.getLocation().getBlock();
                Block head = feet.getRelative(0, 1, 0);
                Block aboveHead = feet.getRelative(0, 2, 0);
                if (head.isPassable() && aboveHead.isPassable()
                        && !head.isLiquid() && !aboveHead.isLiquid()
                        && !isHazard(head.getType()) && !isHazard(aboveHead.getType())) {
                    Vector currentVelocity = bot.getVelocity();
                    bot.setVelocity(new Vector(currentVelocity.getX(), 0.42, currentVelocity.getZ()));
                }
            }
        }
        return true;
    }

    /**
     * Resolve a destination to a local A* target. If its chunk is unloaded or the
     * destination lies outside the current search window, choose a safe frontier
     * in the same direction and replan after reaching it.
     */
    private Node selectLocalGoal(Location destination) {
        if (destination == null || destination.getWorld() != bot.getWorld()) return null;
        Node start = findStandable(bot.getWorld(), bot.getLocation().getBlockX(),
                bot.getLocation().getBlockY(), bot.getLocation().getBlockZ());
        if (start == null) return null;

        if (finalGoal != null && !bot.getWorld().isChunkLoaded(finalGoal.x() >> 4, finalGoal.z() >> 4)) {
            finalGoal = null;
        }
        if (finalGoal == null) finalGoal = findGoal(destination);
        if (finalGoal != null && withinSearchWindow(start, finalGoal, pathRadius() - 2)) {
            return finalGoal;
        }
        return findForwardFrontier(destination, start);
    }

    private Node findForwardFrontier(Location destination, Node start) {
        World world = bot.getWorld();
        double dx = destination.getX() - (start.x() + 0.5);
        double dz = destination.getZ() - (start.z() + 0.5);
        double totalDistance = Math.hypot(dx, dz);
        if (totalDistance < 0.75) {
            if (finalGoal != null) return finalGoal;
            return findGoal(destination);
        }

        double ux = dx / totalDistance;
        double uz = dz / totalDistance;
        int maxForward = Math.min(pathRadius() - 3, (int) Math.floor(totalDistance - 3.5));
        if (maxForward < 4) return finalGoal;
        int minForward = Math.max(4, maxForward - 5);
        int[] verticalOffsets = {0, 1, -1, 2, -2, -3, 3};
        Node best = null;
        double bestScore = Double.POSITIVE_INFINITY;

        // A narrow fan offers alternatives without scanning a large square of blocks.
        for (int forward = maxForward; forward >= minForward; forward--) {
            for (int lane = 0; lane <= 8; lane++) {
                int lateral = Math.floorMod(lane + routeVariant, 9) - 4;
                int x = (int) Math.round(start.x() + 0.5 + ux * forward - uz * lateral);
                int z = (int) Math.round(start.z() + 0.5 + uz * forward + ux * lateral);
                if (!world.isChunkLoaded(x >> 4, z >> 4)
                        || Math.abs(x - start.x()) > pathRadius() - 1
                        || Math.abs(z - start.z()) > pathRadius() - 1) continue;

                for (int yOffset : verticalOffsets) {
                    Node candidate = new Node(x, start.y() + yOffset, z);
                    if (isTemporarilyBlocked(candidate) || !standable(world, candidate)) continue;
                    double fromStart = Math.hypot(candidate.x() - start.x(), candidate.z() - start.z());
                    if (fromStart < 3.0 || fromStart > pathRadius() - 1.0) continue;
                    double remaining = Math.hypot(destination.getX() - (candidate.x() + 0.5),
                            destination.getZ() - (candidate.z() + 0.5));
                    if (!hasForwardProgress(totalDistance, remaining, 3.0)) continue;

                    double score = remaining + Math.abs(lateral) * 0.62
                            + Math.abs(candidate.y() - start.y()) * 1.35
                            + terrainPenalty(world, candidate) * 0.45
                            + routeVisits.getOrDefault(candidate, 0) * 0.30;
                    if (score < bestScore) {
                        bestScore = score;
                        best = candidate;
                    }
                }
            }
        }
        return best;
    }

    private boolean advanceRouteSegment(Location destination) {
        if (isNearDestination(destination)) return false;
        path.clear();
        gapJumpTargets.clear();
        pathIndex = 0;
        plannedDestination = null;
        cachedGoal = selectLocalGoal(destination);
        if (cachedGoal == null) return false;

        Node current = findStandable(bot.getWorld(), bot.getLocation().getBlockX(),
                bot.getLocation().getBlockY(), bot.getLocation().getBlockZ());
        if (current == null || current.equals(cachedGoal)) return false;
        if (!buildPath(cachedGoal)) return false;
        routeLegs++;
        return true;
    }

    private boolean isNearDestination(Location destination) {
        return destination != null && destination.getWorld() == bot.getWorld()
                && bot.getLocation().distanceSquared(destination) <= 2.0;
    }

    private static boolean withinSearchWindow(Node start, Node goal, int radius) {
        return Math.abs(goal.x() - start.x()) <= radius
                && Math.abs(goal.z() - start.z()) <= radius;
    }

    private static boolean hasForwardProgress(double currentDistance, double candidateDistance,
                                              double minimumProgress) {
        return candidateDistance <= currentDistance - minimumProgress;
    }

    void stop() {
        // Let the fake-player movement controller brake over several game ticks.
        // Repeated stop() calls from the idle brain must not multiply velocity down
        // to zero in a single frame.
        clearMovementIntent();
        bot.setSprinting(false);
        sprinting = false;
        gaitTick = 0;
        nextSprintDecisionTick = 0;
        sprintUntilTick = 0;
        path.clear();
        gapJumpTargets.clear();
        pathIndex = 0;
        plannedDestination = null;
        jumpPrimedNode = null;
        jumpStartedTick = Integer.MIN_VALUE;
        obstacleTarget = null;
        obstacleBreakTicks = 0;
        obstacleBreakCooldown = 0;
        blockedNodesUntil.clear();
        blockedNodeFailures.clear();
        stuckTicks = 0;
        retryCooldown = 0;
        previousPosition = null;
        lastRequestedDestination = null;
        cachedGoal = null;
        finalGoal = null;
        goalLookupCooldown = 0;
        // Keep the completed route's segment count for diagnostics. A new
        // destination resets it in moveTo() before planning its first A* leg.
        lastTurnUpdateTick = Integer.MIN_VALUE;
    }

    private void clearMovementIntent() {
        if (bot instanceof org.bukkit.craftbukkit.entity.CraftPlayer craftPlayer
                && craftPlayer.getHandle() instanceof IgrokServerPlayer fakePlayer) {
            fakePlayer.clearMovementIntent();
            return;
        }
        Vector velocity = bot.getVelocity();
        bot.setVelocity(new Vector(velocity.getX() * 0.65,
                bot.isOnGround() ? 0.0 : velocity.getY(), velocity.getZ() * 0.65));
    }

    /**
     * Opens a closed wooden/copper door or fence gate when it blocks the requested
     * route. The normal PlayerInteractEvent is fired first so protection plugins
     * can deny it; iron doors are never forced open.
     */
    private void tryOpenDoorAhead(Location destination) {
        if (doorCheckCooldown > 0) {
            doorCheckCooldown--;
            return;
        }
        doorCheckCooldown = 4; // AgentBrain calls the navigator every two ticks.
        Location position = bot.getLocation();
        Vector desired = destination.toVector().subtract(position.toVector());
        desired.setY(0.0);
        if (desired.lengthSquared() < 0.01) return;
        desired.normalize();

        World world = bot.getWorld();
        Location eye = bot.getEyeLocation();
        int ox = position.getBlockX();
        int oy = position.getBlockY();
        int oz = position.getBlockZ();
        Block best = null;
        Openable bestData = null;
        double bestDistance = Double.POSITIVE_INFINITY;

        for (int x = ox - 1; x <= ox + 1; x++) {
            for (int z = oz - 1; z <= oz + 1; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = oy - 1; y <= oy + 2; y++) {
                    if (y <= world.getMinHeight() || y >= world.getMaxHeight()) continue;
                    Block block = world.getBlockAt(x, y, z);
                    String name = block.getType().name();
                    if (name.contains("IRON") || !(name.endsWith("_DOOR")
                            || name.endsWith("_FENCE_GATE") || name.endsWith("_TRAPDOOR"))) continue;
                    if (!(block.getBlockData() instanceof Openable openable) || openable.isOpen()) continue;

                    Vector toward = block.getLocation().add(0.5, 0.5, 0.5).toVector()
                            .subtract(position.toVector());
                    Vector horizontal = toward.clone();
                    horizontal.setY(0.0);
                    double distanceSquared = toward.lengthSquared();
                    if (distanceSquared > 2.6 * 2.6 || Math.abs(toward.getY()) > 1.7
                            || horizontal.lengthSquared() < 0.01) continue;
                    horizontal.normalize();
                    if (desired.dot(horizontal) < 0.35
                            || distanceSquared >= bestDistance
                            || !BlockPerception.canSee(eye, block, 4.5)) continue;
                    best = block;
                    bestData = openable;
                    bestDistance = distanceSquared;
                }
            }
        }
        if (best == null || bestData == null) return;

        PlayerInteractEvent event = new PlayerInteractEvent(bot, Action.RIGHT_CLICK_BLOCK,
                bot.getInventory().getItemInMainHand(), best, BlockFace.UP, EquipmentSlot.HAND);
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled() || event.useInteractedBlock() == Event.Result.DENY) return;

        bestData.setOpen(true);
        best.setBlockData((org.bukkit.block.data.BlockData) bestData, true);
    }

    private boolean moveDirectlyToward(Location destination) {
        if (destination == null || destination.getWorld() != bot.getWorld()) return false;
        World world = bot.getWorld();
        Location current = bot.getLocation();
        double currentDistance = square(destination.getX() - current.getX())
                + square(destination.getZ() - current.getZ());
        Node best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (int[] dir : DIRECTIONS) {
            int x = current.getBlockX() + dir[0];
            int z = current.getBlockZ() + dir[1];
            if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
            Node candidate = findStandable(world, x, current.getBlockY(), z);
            if (candidate == null || candidate.y() - current.getBlockY() > 1
                    || current.getBlockY() - candidate.y() > 3
                    || isTemporarilyBlocked(candidate)
                    || !hasClearPlayerWidth(world, current, candidate)) continue;
            if (dir[0] != 0 && dir[1] != 0) {
                Node sideA = findStandable(world, current.getBlockX() + dir[0],
                        current.getBlockY(), current.getBlockZ());
                Node sideB = findStandable(world, current.getBlockX(),
                        current.getBlockY(), current.getBlockZ() + dir[1]);
                if (sideA == null || sideB == null) continue;
            }
            double dx = candidate.x() + 0.5 - destination.getX();
            double dz = candidate.z() + 0.5 - destination.getZ();
            double distance = dx * dx + dz * dz;
            if (distance >= currentDistance - 0.02) continue;
            double score = distance + Math.abs(candidate.y() - current.getBlockY()) * 0.8
                    + terrainPenalty(world, candidate);
            if (score < bestScore) {
                bestScore = score;
                best = candidate;
            }
        }
        if (best == null) return false;
        double dx = best.x() + 0.5 - current.getX();
        double dz = best.z() + 0.5 - current.getZ();
        double length = Math.sqrt(dx * dx + dz * dz);
        if (length < 0.001) return false;
        dx /= length;
        dz /= length;
        double turnError = turnToward((float) Math.toDegrees(Math.atan2(-dx, dz)));
        double alignment = turnError > 110.0 ? 0.48 : turnError > 65.0 ? 0.68 : 1.0;
        double speed = movementSpeed() * alignment;
        double vertical = bot.isOnGround() ? 0.0 : bot.getVelocity().getY();
        if (bot.isOnGround() && best.y() > current.getBlockY()) {
            Block feet = current.getBlock();
            if (feet.getRelative(0, 1, 0).isPassable()
                    && feet.getRelative(0, 2, 0).isPassable()) vertical = 0.42;
        }
        applyHorizontalVelocity(dx, dz, speed);
        if (vertical > bot.getVelocity().getY()) {
            Vector velocity = bot.getVelocity();
            bot.setVelocity(new Vector(velocity.getX(), vertical, velocity.getZ()));
        }
        return true;
    }

    /**
     * Turn like a player instead of snapping the body to the next path vector.
     * The fake player's tick keeps these angles after vanilla movement physics.
     */
    /**
     * Rotate the head slightly ahead of the torso. A real player can look toward
     * the destination before the body has fully turned; preserving that lag also
     * prevents the avatar from snapping around corners.
     *
     * @return remaining head-yaw error in degrees
     */
    private double turnToward(float targetYaw) {
        org.bukkit.craftbukkit.entity.CraftPlayer craftPlayer =
                (org.bukkit.craftbukkit.entity.CraftPlayer) bot;
        net.minecraft.server.level.ServerPlayer handle = craftPlayer.getHandle();
        float currentHeadYaw = handle.getYHeadRot();
        float currentBodyYaw = handle.yBodyRot;
        float headDelta = wrapDegrees(targetYaw - currentHeadYaw);
        float bodyDelta = wrapDegrees(targetYaw - currentBodyYaw);
        int currentTick = bot.getTicksLived();
        int elapsedTicks = lastTurnUpdateTick == Integer.MIN_VALUE ? 2
                : Math.max(1, Math.min(6, currentTick - lastTurnUpdateTick));
        lastTurnUpdateTick = currentTick;
        float headStep = 9.0F * elapsedTicks;
        float bodyStep = 5.5F * elapsedTicks;
        float nextHeadYaw = currentHeadYaw + Math.max(-headStep, Math.min(headStep, headDelta));
        float nextBodyYaw = currentBodyYaw + Math.max(-bodyStep, Math.min(bodyStep, bodyDelta));
        float pitch = handle.getXRot();

        // The network-facing player yaw stays aligned with the torso, while the
        // head is allowed to lead it by a limited angle during a turn.
        handle.setYRot(nextBodyYaw);
        handle.setXRot(pitch);
        handle.setYHeadRot(nextHeadYaw);
        handle.setYBodyRot(nextBodyYaw);
        return Math.max(Math.abs(wrapDegrees(targetYaw - nextHeadYaw)),
                Math.abs(wrapDegrees(targetYaw - nextBodyYaw)));
    }

    /** Publish a movement target; the fake player smooths it every server tick. */
    private void applyHorizontalVelocity(double directionX, double directionZ, double targetSpeed) {
        if (!Double.isFinite(directionX) || !Double.isFinite(directionZ)
                || !Double.isFinite(targetSpeed) || targetSpeed <= 0.0) {
            clearMovementIntent();
            return;
        }
        if (bot instanceof org.bukkit.craftbukkit.entity.CraftPlayer craftPlayer
                && craftPlayer.getHandle() instanceof IgrokServerPlayer fakePlayer) {
            fakePlayer.setMovementIntent(directionX, directionZ, targetSpeed);
            return;
        }

        // Fallback for non-Igrok Player implementations used by isolated tests.
        double length = Math.sqrt(directionX * directionX + directionZ * directionZ);
        if (length < 0.0001) return;
        Vector current = bot.getVelocity();
        double targetX = directionX / length * targetSpeed;
        double targetZ = directionZ / length * targetSpeed;
        bot.setVelocity(new Vector(targetX, current.getY(), targetZ));
    }

    private float wrapDegrees(float degrees) {
        float wrapped = degrees % 360.0F;
        if (wrapped <= -180.0F) wrapped += 360.0F;
        if (wrapped > 180.0F) wrapped -= 360.0F;
        return wrapped;
    }

    private void updateGait(boolean allowSprint) {
        gaitTick++;
        boolean canSprint = allowSprint && bot.getFoodLevel() >= 9 && bot.getHealth() >= 7.0;
        if (!canSprint) {
            sprinting = false;
            bot.setSprinting(false);
            return;
        }
        if (gaitTick >= nextSprintDecisionTick) {
            sprinting = ThreadLocalRandom.current().nextDouble() < 0.78;
            sprintUntilTick = gaitTick + ThreadLocalRandom.current().nextInt(24, 56);
            nextSprintDecisionTick = sprintUntilTick + ThreadLocalRandom.current().nextInt(12, 29);
        }
        if (gaitTick > sprintUntilTick) sprinting = false;
        bot.setSprinting(sprinting);
    }

    private double movementSpeed() {
        return sprinting ? 0.275 : 0.205;
    }

    private void failPath() {
        stop();
        retryCooldown = 20;
    }

    boolean arrived() {
        return !path.isEmpty() && pathIndex >= path.size();
    }

    /** Small bounded diagnostic snapshot; never scans the world. */
    String diagnosticStatus() {
        Node next = pathIndex >= 0 && pathIndex < path.size() ? path.get(pathIndex) : null;
        Vector velocity = bot.getVelocity();
        Location position = bot.getLocation();
        return "pos=" + position.getBlockX() + "," + position.getBlockY() + "," + position.getBlockZ()
                + ",path=" + pathIndex + "/" + path.size()
                + ",legGoal=" + (cachedGoal == null ? "none"
                    : cachedGoal.x() + "," + cachedGoal.y() + "," + cachedGoal.z())
                + ",finalGoal=" + (finalGoal == null ? "unloaded"
                    : finalGoal.x() + "," + finalGoal.y() + "," + finalGoal.z())
                + ",next=" + (next == null ? "none"
                    : next.x() + "," + next.y() + "," + next.z())
                + ",legs=" + routeLegs + ",gapJumps=" + gapJumpsCompleted
                + ",astar=" + lastSearchExpanded + "/" + lastSearchPolled
                + ",failure=" + lastPathFailure + ",stuck=" + stuckTicks + ",retry=" + retryCooldown
                + ",velocity=" + String.format(java.util.Locale.ROOT, "%.3f,%.3f",
                    velocity.getX(), velocity.getZ());
    }

    boolean canStandAt(Location location) {
        if (location == null || location.getWorld() == null || location.getWorld() != bot.getWorld()) return false;
        return findStandable(location.getWorld(), location.getBlockX(),
                location.getBlockY(), location.getBlockZ()) != null;
    }

    /** A short sidestep or retreat checked against loaded chunks and safe ground. */
    boolean moveVector(Vector direction, double speed) {
        if (direction == null || !Double.isFinite(speed) || speed <= 0.0) return false;
        Vector horizontal = direction.clone();
        horizontal.setY(0.0);
        if (horizontal.lengthSquared() < 0.0001) return false;
        horizontal.normalize();

        Location current = bot.getLocation();
        int targetX = (int) Math.floor(current.getX() + horizontal.getX() * 1.25);
        int targetZ = (int) Math.floor(current.getZ() + horizontal.getZ() * 1.25);
        Node safeTarget = findStandable(bot.getWorld(), targetX, current.getBlockY(), targetZ);
        if (safeTarget == null || Math.abs(safeTarget.y() - current.getBlockY()) > 1) return false;

        float yaw = (float) Math.toDegrees(Math.atan2(-horizontal.getX(), horizontal.getZ()));
        double turnError = turnToward(yaw);
        bot.setSprinting(false);
        double alignment = turnError > 110.0 ? 0.48 : turnError > 65.0 ? 0.68 : 1.0;
        double vertical = bot.isOnGround() ? 0.0 : bot.getVelocity().getY();
        if (bot.isOnGround() && safeTarget.y() > current.getBlockY()) {
            Block feet = current.getBlock();
            if (feet.getRelative(0, 1, 0).isPassable()
                    && feet.getRelative(0, 2, 0).isPassable()) vertical = 0.42;
        }
        applyHorizontalVelocity(horizontal.getX(), horizontal.getZ(), speed * alignment);
        if (vertical > bot.getVelocity().getY()) {
            Vector velocity = bot.getVelocity();
            bot.setVelocity(new Vector(velocity.getX(), vertical, velocity.getZ()));
        }
        return true;
    }

    private boolean buildPath(Node requestedGoal) {
        World world = bot.getWorld();
        Node start = findStandable(world, bot.getLocation().getBlockX(),
                bot.getLocation().getBlockY(), bot.getLocation().getBlockZ());
        if (start == null) {
            lastSearchExpanded = 0;
            lastSearchPolled = 0;
            lastPathFailure = "no-safe-start-node";
            return false;
        }
        // Never leave stale nodes from a failed previous search executable.
        path.clear();
        gapJumpTargets.clear();
        pathIndex = 0;
        plannedDestination = null;
        if (start.equals(requestedGoal)) {
            lastSearchExpanded = 0;
            lastSearchPolled = 0;
            lastPathFailure = "none";
            path.clear();
            plannedDestination = requestedGoal;
            pathIndex = 0;
            return true;
        }

        PriorityQueue<OpenNode> open = new PriorityQueue<>(
                Comparator.comparingDouble(OpenNode::f).thenComparingDouble(OpenNode::g));
        Map<Node, Double> costs = new HashMap<>();
        Map<Node, Node> parents = new HashMap<>();
        gapJumpTargets.clear();
        open.add(new OpenNode(start, 0.0, heuristic(start, requestedGoal)));
        costs.put(start, 0.0);
        Node found = null;
        int searchBudget = pathSearchBudget();
        int expanded = 0;
        int polled = 0;
        // Stale duplicate entries do not count as expansions. Cap queue polling too,
        // otherwise a crowded open set could keep the main thread busy past the A* budget.
        while (!open.isEmpty() && expanded < searchBudget && polled < searchBudget * 4) {
            OpenNode current = open.poll();
            polled++;
            if (current.g() > costs.getOrDefault(current.node(), Double.POSITIVE_INFINITY)) continue;
            if (current.node().equals(requestedGoal)) {
                found = current.node();
                break;
            }
            expanded++;

            int directionIndex = 0;
            for (int[] dir : DIRECTIONS) {
                for (int dy = 1; dy >= -3; dy--) {
                    Node candidate = new Node(current.node().x() + dir[0],
                            current.node().y() + dy, current.node().z() + dir[1]);
                    if (Math.abs(candidate.x() - start.x()) > pathRadius()
                            || Math.abs(candidate.z() - start.z()) > pathRadius()
                            || isTemporarilyBlocked(candidate)
                            || (!costs.containsKey(candidate) && !standable(world, candidate))) continue;
                    if (dir[0] != 0 && dir[1] != 0) {
                        Node sideA = new Node(current.node().x() + dir[0], current.node().y(), current.node().z());
                        Node sideB = new Node(current.node().x(), current.node().y(), current.node().z() + dir[1]);
                        if (isTemporarilyBlocked(sideA) || isTemporarilyBlocked(sideB)
                                || !isStandableOrKnown(world, sideA, costs)
                                || !isStandableOrKnown(world, sideB, costs)) continue;
                    }

                    int drop = Math.max(0, -dy);
                    double verticalCost = dy > 0 ? 0.85 : drop * 0.38 + drop * drop * 0.20;
                    double step = (dir[0] == 0 || dir[1] == 0 ? 1.0 : 1.414)
                            + verticalCost;
                    // On equal-cost routes, rotate the preferred direction after
                    // a failed attempt so the bot does not repeat the same approach.
                    double directionBias = Math.floorMod(directionIndex + routeVariant, DIRECTIONS.length)
                            * directionBiasScale() * 0.0015;
                    double nextCost = current.g() + step
                            + terrainPenalty(world, candidate) * terrainRiskMultiplier()
                            + behaviorRoutePenalty(world, current.node(), candidate)
                            + directionBias;
                    if (nextCost >= costs.getOrDefault(candidate, Double.POSITIVE_INFINITY)) continue;
                    costs.put(candidate, nextCost);
                    parents.put(candidate, current.node());
                    open.add(new OpenNode(candidate, nextCost,
                            nextCost + heuristic(candidate, requestedGoal)));
                }
                directionIndex++;
            }

            // A real player can jump across a single unsupported block when
            // there is headroom and a solid landing cell. This edge is cardinal,
            // same-height and never crosses liquids or hazardous blocks.
            for (int[] dir : CARDINAL_DIRECTIONS) {
                Node landing = new Node(current.node().x() + dir[0] * 2,
                        current.node().y(), current.node().z() + dir[1] * 2);
                if (Math.abs(landing.x() - start.x()) > pathRadius()
                        || Math.abs(landing.z() - start.z()) > pathRadius()
                        || isTemporarilyBlocked(landing)
                        || (!costs.containsKey(landing) && !standable(world, landing))
                        || !canJumpSingleGap(world, current.node(), landing)) continue;
                double directionBias = routeStyle == BehaviorVariantEngine.RouteStyle.FASTEST_PATH
                        ? 0.0 : directionBiasScale() * 0.012;
                double jumpCost = current.g() + 2.0 + 0.62
                        + terrainPenalty(world, landing) * terrainRiskMultiplier()
                        + directionBias;
                if (jumpCost >= costs.getOrDefault(landing, Double.POSITIVE_INFINITY)) continue;
                costs.put(landing, jumpCost);
                parents.put(landing, current.node());
                open.add(new OpenNode(landing, jumpCost,
                        jumpCost + heuristic(landing, requestedGoal)));
            }
        }

        lastSearchExpanded = expanded;
        lastSearchPolled = polled;
        if (found == null) {
            lastPathFailure = open.isEmpty() ? "no-route-in-loaded-area" : "astar-budget-exhausted";
            return false;
        }
        lastPathFailure = "none";
        List<Node> reverse = new ArrayList<>();
        Node cursor = found;
        while (!cursor.equals(start)) {
            reverse.add(cursor);
            Node parent = parents.get(cursor);
            if (parent == null) return false;
            if (isSingleGapEdge(parent, cursor)) gapJumpTargets.add(cursor);
            cursor = parent;
        }
        path.clear();
        for (int i = reverse.size() - 1; i >= 0; i--) path.add(reverse.get(i));
        pathIndex = 0;
        plannedDestination = requestedGoal;
        stuckTicks = 0;
        return true;
    }

    private boolean canJumpSingleGap(World world, Node from, Node landing) {
        if (from.y() != landing.y() || !isSingleGapEdge(from, landing)) return false;
        int gapX = (from.x() + landing.x()) / 2;
        int gapZ = (from.z() + landing.z()) / 2;
        if (!world.isChunkLoaded(gapX >> 4, gapZ >> 4)) return false;
        Block gapFeet = world.getBlockAt(gapX, from.y(), gapZ);
        Block gapHead = world.getBlockAt(gapX, from.y() + 1, gapZ);
        Block gapAbove = world.getBlockAt(gapX, from.y() + 2, gapZ);
        Block gapFloor = world.getBlockAt(gapX, from.y() - 1, gapZ);
        Block gapBottom = world.getBlockAt(gapX, from.y() - 2, gapZ);
        return gapFeet.isPassable() && gapHead.isPassable() && gapAbove.isPassable()
                && !gapFeet.isLiquid() && !gapHead.isLiquid() && !gapAbove.isLiquid()
                && !isHazard(gapFeet.getType()) && !isHazard(gapHead.getType())
                && !gapFloor.isLiquid() && !isHazard(gapFloor.getType())
                && (gapFloor.isPassable() || !gapFloor.getType().isSolid())
                // A failed jump must only drop into a one-block-deep, supported
                // pocket; never create a route over a deep pit or ravine.
                && gapBottom.getType().isSolid() && !gapBottom.isLiquid()
                && !isHazard(gapBottom.getType());
    }

    private boolean hasGapJumpClearance(World world, Location current, Node landing) {
        if (current == null || current.getWorld() != world || !bot.isOnGround()
                || !world.isChunkLoaded(landing.x() >> 4, landing.z() >> 4)) return false;
        Node from = new Node(current.getBlockX(), current.getBlockY(), current.getBlockZ());
        if (!isSingleGapEdge(from, landing) || !canJumpSingleGap(world, from, landing)) return false;

        double dx = landing.x() + 0.5 - current.getX();
        double dz = landing.z() + 0.5 - current.getZ();
        double sideX = -dz * 0.095;
        double sideZ = dx * 0.095;
        double[] samples = {0.18, 0.36, 0.54, 0.72, 0.90};
        double[] bodyHeights = {0.10, 0.90, 1.70};
        for (double t : samples) {
            double x = current.getX() + dx * t;
            double z = current.getZ() + dz * t;
            double feetY = current.getY() + 0.62 * 4.0 * t * (1.0 - t);
            for (int side = -1; side <= 1; side++) {
                int blockX = (int) Math.floor(x + sideX * side);
                int blockZ = (int) Math.floor(z + sideZ * side);
                if (!world.isChunkLoaded(blockX >> 4, blockZ >> 4)) return false;
                for (double bodyHeight : bodyHeights) {
                    Block occupied = world.getBlockAt(blockX,
                            (int) Math.floor(feetY + bodyHeight), blockZ);
                    if (!occupied.isPassable() || occupied.isLiquid()
                            || isHazard(occupied.getType())) return false;
                }
            }
        }
        return true;
    }

    private static boolean isSingleGapEdge(Node from, Node to) {
        return from != null && to != null && from.y() == to.y()
                && (Math.abs(from.x() - to.x()) == 2 && from.z() == to.z()
                    || Math.abs(from.z() - to.z()) == 2 && from.x() == to.x());
    }

    static boolean singleGapJumpSelfTest() {
        Node from = new Node(0, 64, 0);
        Node across = new Node(2, 64, 0);
        Node tooFar = new Node(3, 64, 0);
        Node differentHeight = new Node(2, 65, 0);
        double midArc = 0.62 * 4.0 * 0.5 * (1.0 - 0.5);
        double endpointArc = 0.62 * 4.0 * 0.1 * (1.0 - 0.1);
        return isSingleGapEdge(from, across) && !isSingleGapEdge(from, tooFar)
                && !isSingleGapEdge(from, differentHeight)
                && midArc > 0.60 && endpointArc > 0.20;
    }

    /**
     * Checks the swept width of a player, not just the center line. Three short
     * collision rays at shoulder/torso/leg height catch walls, protruding blocks,
     * and tight corners before velocity is applied. Only already-loaded chunks
     * are queried.
     */
    private boolean hasClearPlayerWidth(World world, Location current, Node next) {
        if (next.y() > current.getBlockY()) {
            // Once this exact step has been launched, let vanilla physics finish it.
            if (next.equals(jumpPrimedNode) && !bot.isOnGround()) return true;
            return hasJumpClearance(world, current, next);
        }
        if (current == null || current.getWorld() != world
                || !world.isChunkLoaded(next.x() >> 4, next.z() >> 4)) return false;
        double dx = next.x() + 0.5 - current.getX();
        double dz = next.z() + 0.5 - current.getZ();
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        if (horizontal < 0.08) return true;
        double sideX = -dz / horizontal * 0.19;
        double sideZ = dx / horizontal * 0.19;
        Vector ray = new Vector(dx, next.y() - current.getY(), dz);
        double length = ray.length();
        if (length < 0.08) return true;
        ray.normalize();
        // Three lanes at leg, torso and head height catch wall edges and fences.
        double[] heights = {0.32, 0.92, 1.52};
        for (int side = -1; side <= 1; side++) {
            for (double height : heights) {
                Location start = new Location(world,
                        current.getX() + sideX * side, current.getY() + height,
                        current.getZ() + sideZ * side);
                org.bukkit.util.RayTraceResult hit = world.rayTraceBlocks(
                        start, ray, length, FluidCollisionMode.NEVER, true);
                if (hit != null && hit.getHitBlock() != null) return false;
            }
        }
        return true;
    }

    /**
     * A one-block rise is a jump, not a wall. Sample the predicted jump arc at
     * four points and across the bot's width. This permits a normal step-up while
     * still rejecting low ceilings, overhangs, fences and solid collision shapes.
     */
    private boolean hasJumpClearance(World world, Location current, Node next) {
        if (current == null || current.getWorld() != world || !bot.isOnGround()
                || !world.isChunkLoaded(next.x() >> 4, next.z() >> 4)) return false;
        Block currentFeet = current.getBlock();
        if (!currentFeet.isPassable()
                || !currentFeet.getRelative(0, 1, 0).isPassable()
                || !currentFeet.getRelative(0, 2, 0).isPassable()) return false;
        double dx = next.x() + 0.5 - current.getX();
        double dz = next.z() + 0.5 - current.getZ();
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        if (horizontal < 0.08) return true;
        double sideX = -dz / horizontal * 0.19;
        double sideZ = dx / horizontal * 0.19;
        double startY = current.getY();
        double rise = Math.max(0.0, next.y() - startY);
        // Igrok primes a jump before horizontal movement and limits horizontal
        // speed for the first four ticks. Samples before 42% of the arc therefore
        // overestimate how far the player has travelled while underestimating
        // the vertical rise, falsely treating ordinary one-block steps as walls.
        // Keep the later samples conservative; vanilla physics still decides motion.
        double jumpHeight = 0.62;
        double[] samples = {0.42, 0.56, 0.70, 0.84, 0.96};
        double[] bodyHeights = {0.10, 0.90, 1.70};
        for (double t : samples) {
            double x = current.getX() + dx * t;
            double z = current.getZ() + dz * t;
            double feetY = startY + rise * t + jumpHeight * 4.0 * t * (1.0 - t);
            for (int side = -1; side <= 1; side++) {
                double sampleX = x + sideX * side;
                double sampleZ = z + sideZ * side;
                int blockX = (int) Math.floor(sampleX);
                int blockZ = (int) Math.floor(sampleZ);
                if (!world.isChunkLoaded(blockX >> 4, blockZ >> 4)) return false;
                for (double bodyHeight : bodyHeights) {
                    Block occupied = world.getBlockAt(blockX,
                            (int) Math.floor(feetY + bodyHeight), blockZ);
                    if (!occupied.isPassable() || occupied.isLiquid()
                            || isHazard(occupied.getType())) return false;
                }
            }
        }
        return true;
    }

    private boolean tryClearObstacleAhead(Location destination) {
        if (survival == null || destination == null || destination.getWorld() != bot.getWorld()) return false;
        if (obstacleBreakCooldown > 0 && obstacleTarget == null) {
            obstacleBreakCooldown--;
            return false;
        }

        Block target = obstacleTarget;
        if (target == null || target.getType().isAir()) {
            Location position = bot.getLocation();
            Vector direction = destination.toVector().subtract(position.toVector());
            direction.setY(0.0);
            if (direction.lengthSquared() < 0.01) return false;
            direction.normalize();
            Vector side = new Vector(-direction.getZ(), 0.0, direction.getX());

            double bestDistance = Double.POSITIVE_INFINITY;
            Block best = null;
            // Small forward fan only: no chunk loads and no broad world scan.
            for (double forward = 0.85; forward <= 2.45; forward += 0.40) {
                for (int lane = -1; lane <= 1; lane++) {
                    double x = position.getX() + direction.getX() * forward + side.getX() * lane * 0.34;
                    double z = position.getZ() + direction.getZ() * forward + side.getZ() * lane * 0.34;
                    int blockX = (int) Math.floor(x);
                    int blockZ = (int) Math.floor(z);
                    if (!bot.getWorld().isChunkLoaded(blockX >> 4, blockZ >> 4)) continue;
                    for (int y = position.getBlockY(); y <= position.getBlockY() + 1; y++) {
                        if (y < bot.getWorld().getMinHeight() || y >= bot.getWorld().getMaxHeight()) continue;
                        Block candidate = bot.getWorld().getBlockAt(blockX, y, blockZ);
                        if (!isSafeNavigationObstacle(candidate.getType())
                                || (plugin != null && plugin.isKnownPlayerPlacedBlock(candidate))
                                || !BlockPerception.canSee(bot.getEyeLocation(), candidate, 4.5)) continue;
                        double distance = candidate.getLocation().add(0.5, 0.5, 0.5)
                                .distanceSquared(bot.getEyeLocation());
                        if (distance < bestDistance) {
                            bestDistance = distance;
                            best = candidate;
                        }
                    }
                }
            }
            target = best;
            if (target == null) {
                obstacleBreakTicks = 0;
                obstacleTarget = null;
                return false;
            }
            obstacleTarget = target;
            obstacleBreakTicks = 0;
        }

        if (target.getWorld() != bot.getWorld() || target.getType().isAir()
                || !isSafeNavigationObstacle(target.getType())
                || (plugin != null && plugin.isKnownPlayerPlacedBlock(target))) {
            obstacleTarget = null;
            obstacleBreakTicks = 0;
            return false;
        }
        Location center = target.getLocation().add(0.5, 0.5, 0.5);
        if (center.distanceSquared(bot.getEyeLocation()) > 4.5 * 4.5
                || !BlockPerception.canSee(bot.getEyeLocation(), target, 4.5)) {
            obstacleTarget = null;
            obstacleBreakTicks = 0;
            obstacleBreakCooldown = 4;
            return false;
        }

        String blockName = target.getType().name();
        String tool = blockName.endsWith("_LOG") || blockName.endsWith("_LEAVES")
                ? "AXE"
                : switch (blockName) {
                    case "DIRT", "COARSE_DIRT", "ROOTED_DIRT", "GRASS_BLOCK", "PODZOL",
                            "MYCELIUM", "SAND", "RED_SAND", "GRAVEL", "CLAY", "MUD",
                            "SOUL_SAND", "SOUL_SOIL", "SNOW_BLOCK" -> "SHOVEL";
                    default -> "PICKAXE";
                };
        survival.equipBestTool(bot, tool);
        Vector look = center.toVector().subtract(bot.getEyeLocation().toVector());
        double horizontal = Math.sqrt(look.getX() * look.getX() + look.getZ() * look.getZ());
        if (horizontal > 0.001) {
            float yaw = (float) Math.toDegrees(Math.atan2(-look.getX(), look.getZ()));
            turnToward(yaw);
        }

        int requiredTicks = Math.max(12, survival.breakTicks(bot, target.getType(), 28));
        obstacleBreakTicks++;
        float progress = Math.min(0.95F, obstacleBreakTicks / (float) requiredTicks);
        if (bot.getTicksLived() % 4 == 0) {
            for (Player viewer : bot.getWorld().getPlayers()) {
                if (viewer != bot && viewer.getLocation().distanceSquared(center) <= 144.0) {
                    viewer.sendBlockDamage(center, progress, bot);
                }
            }
            bot.swingMainHand();
        }
        lastPathFailure = "clearing-natural-obstacle=" + blockName;
        if (obstacleBreakTicks < requiredTicks) return true;

        // Player#breakBlock fires BlockBreakEvent, so region-protection plugins
        // retain the final authority and can refuse the action.
        boolean broken = bot.breakBlock(target);
        if (!broken) {
            markBlocked(new Node(target.getX(), target.getY() + 1, target.getZ()));
            lastPathFailure = "obstacle-break-denied=" + blockName;
        } else {
            lastPathFailure = "obstacle-cleared=" + blockName;
        }
        obstacleTarget = null;
        obstacleBreakTicks = 0;
        obstacleBreakCooldown = 6;
        path.clear();
        gapJumpTargets.clear();
        pathIndex = 0;
        plannedDestination = null;
        cachedGoal = null;
        stuckTicks = 0;
        retryCooldown = 2;
        clearMovementIntent();
        return true;
    }

    /** Only low-risk natural terrain is eligible; player-built blocks and containers are never candidates. */
    private static boolean isSafeNavigationObstacle(Material material) {
        if (material == null || !material.isBlock() || !material.isSolid()
                || material.getHardness() < 0.0F || material.getHardness() > 5.0F) return false;
        String name = material.name();
        if (name.endsWith("_LOG") || name.endsWith("_LEAVES")) return true;
        // Restrict automatic excavation to low-impact terrain and organic
        // obstacles. Solid masonry/stone bricks are deliberately excluded because
        // a material type alone cannot distinguish natural rock from old player builds.
        return switch (name) {
            case "DIRT", "COARSE_DIRT", "ROOTED_DIRT", "GRASS_BLOCK", "PODZOL",
                    "MYCELIUM", "MUD", "CLAY", "SAND", "RED_SAND", "GRAVEL",
                    "NETHERRACK", "SOUL_SAND", "SOUL_SOIL", "SNOW_BLOCK",
                    "PACKED_ICE", "ICE" -> true;
            default -> false;
        };
    }

    static boolean obstacleBreakPolicySelfTest() {
        return !isSafeNavigationObstacle(Material.STONE)
                && !isSafeNavigationObstacle(Material.COBBLESTONE)
                && isSafeNavigationObstacle(Material.DIRT)
                && isSafeNavigationObstacle(Material.OAK_LOG)
                && !isSafeNavigationObstacle(Material.CHEST)
                && !isSafeNavigationObstacle(Material.OBSIDIAN)
                && !isSafeNavigationObstacle(Material.BEDROCK)
                && !isSafeNavigationObstacle(Material.TNT);
    }

    private void markBlocked(Node node) {
        if (node == null) return;
        routeVariant = (routeVariant + 1) & 7;
        int failures = Math.min(5, blockedNodeFailures.getOrDefault(node, 0) + 1);
        blockedNodeFailures.put(node, failures);
        // Repeated failures keep the bot from trying the same bad maneuver again.
        blockedNodesUntil.put(node, bot.getTicksLived() + 40 * failures);
    }

    private boolean isTemporarilyBlocked(Node node) {
        Integer until = blockedNodesUntil.get(node);
        return until != null && until > bot.getTicksLived();
    }

    private void pruneBlockedNodes() {
        int now = bot.getTicksLived();
        blockedNodesUntil.entrySet().removeIf(entry -> {
            if (entry.getValue() > now) return false;
            blockedNodeFailures.remove(entry.getKey());
            return true;
        });
    }

    private boolean isStandableOrKnown(World world, Node node, Map<Node, Double> knownCosts) {
        // A node enters the cost map only after a successful standability check.
        // Reusing that fact avoids repeated Bukkit block/world-border reads from
        // several neighboring A* nodes.
        return knownCosts.containsKey(node) || standable(world, node);
    }

    private Node findGoal(Location destination) {
        World world = destination.getWorld();
        int x = destination.getBlockX();
        int y = destination.getBlockY();
        int z = destination.getBlockZ();
        Node best = null;
        double bestDistance = Double.POSITIVE_INFINITY;
        for (int radius = 0; radius <= 2; radius++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) continue;
                    for (int dy = 1; dy >= -1; dy--) {
                        Node candidate = findStandable(world, x + dx, y + dy, z + dz);
                        if (candidate == null) continue;
                        double d = square(candidate.x() + 0.5 - destination.getX())
                                + square(candidate.y() - destination.getY())
                                + square(candidate.z() + 0.5 - destination.getZ())
                                + terrainPenalty(world, candidate);
                        if (d < bestDistance) {
                            bestDistance = d;
                            best = candidate;
                        }
                    }
                }
            }
            if (best != null) return best;
        }
        return null;
    }

    private Node findStandable(World world, int x, int y, int z) {
        // Prefer level ground; only climb or descend when the current height is blocked.
        Node level = new Node(x, y, z);
        if (standable(world, level)) return level;
        Node above = new Node(x, y + 1, z);
        if (standable(world, above)) return above;
        Node below = new Node(x, y - 1, z);
        return standable(world, below) ? below : null;
    }

    private boolean standable(World world, Node node) {
        if (node.y() <= world.getMinHeight() || node.y() + 1 >= world.getMaxHeight()
                || !world.isChunkLoaded(node.x() >> 4, node.z() >> 4)
                || !world.getWorldBorder().isInside(
                        new Location(world, node.x() + 0.5, node.y(), node.z() + 0.5))) return false;
        Block feet = world.getBlockAt(node.x(), node.y(), node.z());
        Block head = world.getBlockAt(node.x(), node.y() + 1, node.z());
        Block floor = world.getBlockAt(node.x(), node.y() - 1, node.z());
        return feet.isPassable() && head.isPassable() && !feet.isLiquid() && !head.isLiquid()
                && !isHazard(feet.getType()) && !isHazard(head.getType())
                && floor.getType().isSolid() && !floor.isLiquid() && !isHazard(floor.getType());
    }

    private void recordVisitedNode(Node node) {
        if (node == null) return;
        routeVisits.merge(node, 1, (oldValue, one) -> Math.min(255, oldValue + 1));
        while (routeVisits.size() > MAX_ROUTE_VISITS) {
            Node eldest = routeVisits.keySet().iterator().next();
            routeVisits.remove(eldest);
        }
    }

    private double directionBiasScale() {
        return switch (routeStyle) {
            case FASTEST_PATH, KNOWN_CORRIDOR -> 0.35;
            case WIDE_SCOUT, UNSEEN_TERRITORY -> 0.75;
            case HIGH_GROUND, RESOURCE_EDGES, CAVE_SYSTEMS -> 1.10;
            case SAFE_GROUND -> 1.0;
        };
    }

    private double terrainRiskMultiplier() {
        return riskMultiplierForTest(routeStyle, riskStyle);
    }

    /**
     * Adds a small, non-negative A* cost for the selected route style.
     * All candidate cells are already standable, loaded and collision-safe;
     * this only changes preference, never permits a hazardous shortcut.
     */
    private double behaviorRoutePenalty(World world, Node from, Node to) {
        double dy = to.y() - from.y();
        double penalty = 0.0;
        switch (routeStyle) {
            case FASTEST_PATH -> penalty += Math.abs(dy) * 0.04;
            case SAFE_GROUND -> {
                penalty += terrainPenalty(world, to) * 0.45;
                if (dy < -1) penalty += Math.abs(dy) * 0.16;
            }
            case WIDE_SCOUT ->
                    penalty += routeVisits.containsKey(to) ? 0.08 : 0.0;
            case UNSEEN_TERRITORY ->
                    penalty += routeVisits.containsKey(to) ? 0.24 : 0.0;
            case CAVE_SYSTEMS -> {
                int roofY = Math.min(world.getMaxHeight() - 1, to.y() + 3);
                Block roof = world.getBlockAt(to.x(), roofY, to.z());
                if (!roof.getType().isSolid()) penalty += 0.22;
                if (world.getBlockAt(to.x(), to.y(), to.z()).getLightLevel() > 10) penalty += 0.08;
            }
            case RESOURCE_EDGES -> {
                int exposed = 0;
                int[][] sides = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
                for (int[] side : sides) {
                    int x = to.x() + side[0], z = to.z() + side[1];
                    if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                    Block sideBlock = world.getBlockAt(x, to.y(), z);
                    Block upperBlock = world.getBlockAt(x, to.y() + 1, z);
                    if (sideBlock.isPassable() || upperBlock.isPassable()) exposed++;
                }
                penalty += Math.max(0, 2 - exposed) * 0.06;
            }
            case HIGH_GROUND -> {
                if (dy < 0) penalty += Math.abs(dy) * 0.28;
            }
            case KNOWN_CORRIDOR -> {
                int visits = routeVisits.getOrDefault(to, 0);
                penalty += visits > 0 ? Math.max(0.0, 0.10 - visits * 0.015) : 0.14;
            }
        }
        if (riskStyle == BehaviorVariantEngine.RiskStyle.NIGHT_SAFE
                && bot.getWorld().getTime() >= 12500 && bot.getWorld().getTime() <= 23500) {
            int light = world.getBlockAt(to.x(), to.y(), to.z()).getLightLevel();
            if (light < 7) penalty += (7 - light) * 0.045;
        }
        return penalty;
    }

    /** Prefer paths with support underfoot and a little room from fire, lava and ledges. */
    private double terrainPenalty(World world, Node node) {
        int unsupportedSides = 0;
        int nearbyHazards = 0;
        int[][] sides = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] side : sides) {
            int x = node.x() + side[0];
            int z = node.z() + side[1];
            if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                unsupportedSides++;
                continue;
            }
            Block sideFloor = world.getBlockAt(x, node.y() - 1, z);
            Block sideFeet = world.getBlockAt(x, node.y(), z);
            if (!sideFloor.getType().isSolid() || sideFloor.isLiquid()) unsupportedSides++;
            if (sideFeet.isLiquid() || isHazard(sideFeet.getType()) || isHazard(sideFloor.getType())) {
                nearbyHazards++;
            }
        }
        double edgePenalty = Math.max(0, unsupportedSides - 1) * 0.75;
        if (unsupportedSides >= 3) edgePenalty += 2.5;
        return edgePenalty + nearbyHazards * 1.8;
    }

    private boolean reached(Node node) {
        Location loc = bot.getLocation();
        double dx = loc.getX() - (node.x() + 0.5);
        double dz = loc.getZ() - (node.z() + 0.5);
        return dx * dx + dz * dz < 0.28 && Math.abs(loc.getY() - node.y()) < 1.1;
    }

    /** Octile distance is a tighter admissible heuristic for 8-way movement. */
    private static double heuristic(Node a, Node b) {
        int dx = Math.abs(a.x() - b.x());
        int dz = Math.abs(a.z() - b.z());
        int diagonal = Math.min(dx, dz);
        int straight = Math.max(dx, dz) - diagonal;
        return diagonal * Math.sqrt(2.0) + straight + Math.abs(a.y() - b.y()) * 0.55;
    }

    static boolean segmentedRouteSelfTest() {
        Node origin = new Node(0, 64, 0);
        Node nearGoal = new Node(15, 64, 12);
        Node farGoal = new Node(24, 64, 0);
        double diagonal = heuristic(origin, new Node(1, 64, 1));
        double mixed = heuristic(origin, new Node(5, 65, 3));
        return withinSearchWindow(origin, nearGoal, 16)
                && !withinSearchWindow(origin, farGoal, 16)
                && hasForwardProgress(40.0, 15.0, 3.0)
                && !hasForwardProgress(40.0, 39.0, 3.0)
                && Math.abs(diagonal - Math.sqrt(2.0)) < 0.0001
                && Math.abs(mixed - (3.0 * Math.sqrt(2.0) + 2.0 + 0.55)) < 0.0001;
    }

    private static boolean isHazard(Material material) {
        return switch (material) {
            case FIRE, SOUL_FIRE, MAGMA_BLOCK, CACTUS, CAMPFIRE, SOUL_CAMPFIRE,
                    WITHER_ROSE, SWEET_BERRY_BUSH, POWDER_SNOW, POINTED_DRIPSTONE -> true;
            default -> false;
        };
    }

    static boolean jumpStepArcSelfTest() {
        double[] samples = {0.42, 0.56, 0.70, 0.84, 0.96};
        for (double t : samples) {
            double feetHeight = t + 0.62 * 4.0 * t * (1.0 - t);
            if (feetHeight < 1.0) return false;
        }
        return true;
    }

    static boolean behaviorCostSelfTest() {
        double balanced = riskMultiplierForTest(
                BehaviorVariantEngine.RouteStyle.WIDE_SCOUT,
                BehaviorVariantEngine.RiskStyle.BALANCED);
        double cautious = riskMultiplierForTest(
                BehaviorVariantEngine.RouteStyle.WIDE_SCOUT,
                BehaviorVariantEngine.RiskStyle.CAUTIOUS);
        double fastest = directionBiasForTest(BehaviorVariantEngine.RouteStyle.FASTEST_PATH);
        double safe = directionBiasForTest(BehaviorVariantEngine.RouteStyle.SAFE_GROUND);
        return balanced > 0.0 && cautious > balanced && fastest < safe
                && BehaviorVariantEngine.VARIANT_COUNT == 512;
    }

    private static double riskMultiplierForTest(BehaviorVariantEngine.RouteStyle route,
                                                BehaviorVariantEngine.RiskStyle risk) {
        double riskScale = switch (risk) {
            case CAUTIOUS, HEALTH_FIRST, NIGHT_SAFE -> 1.85;
            case BALANCED -> 1.0;
            case ADVENTUROUS, OPPORTUNISTIC -> 0.72;
            case FOOD_CONSERVING -> 1.12;
            case TOOL_CONSERVING -> 1.25;
        };
        double routeScale = switch (route) {
            case SAFE_GROUND -> 1.35;
            case FASTEST_PATH -> 0.68;
            case HIGH_GROUND -> 1.08;
            case RESOURCE_EDGES, CAVE_SYSTEMS -> 0.92;
            case WIDE_SCOUT, UNSEEN_TERRITORY, KNOWN_CORRIDOR -> 1.0;
        };
        return riskScale * routeScale;
    }

    private static double directionBiasForTest(BehaviorVariantEngine.RouteStyle route) {
        return switch (route) {
            case FASTEST_PATH, KNOWN_CORRIDOR -> 0.35;
            case WIDE_SCOUT, UNSEEN_TERRITORY -> 0.75;
            case HIGH_GROUND, RESOURCE_EDGES, CAVE_SYSTEMS -> 1.10;
            case SAFE_GROUND -> 1.0;
        };
    }

    private static double square(double x) { return x * x; }
    private static int manhattan(Node a, Node b) {
        return Math.abs(a.x() - b.x()) + Math.abs(a.y() - b.y()) + Math.abs(a.z() - b.z());
    }

    private static final int[][] DIRECTIONS = {
            {1, 0}, {-1, 0}, {0, 1}, {0, -1},
            {1, 1}, {1, -1}, {-1, 1}, {-1, -1}
    };
    private static final int[][] CARDINAL_DIRECTIONS = {
            {1, 0}, {-1, 0}, {0, 1}, {0, -1}
    };
}
