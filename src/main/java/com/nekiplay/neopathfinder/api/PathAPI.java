package com.nekiplay.neopathfinder.api;

import com.lambda.config.automation.AutomationConfig;
import com.lambda.config.blocks.DefaultPathingConfig;
import com.lambda.config.blocks.DefaultPathingRenderConfig;
import com.lambda.config.blocks.PathingConfig;
import com.lambda.config.blocks.RotationConfig;
import com.lambda.config.blocks.SmoothRotationConfig;
import com.lambda.interaction.managers.rotating.RotationMode;
import com.lambda.context.Automated;
import com.nekiplay.neopathfinder.pathing.actions.MotionConstraints;
import com.nekiplay.neopathfinder.pathing.api.PathingService;
import com.nekiplay.neopathfinder.pathing.core.ArrivalMode;
import com.nekiplay.neopathfinder.pathing.core.Stance;
import com.nekiplay.neopathfinder.pathing.search.PublishedPath;
import com.nekiplay.neopathfinder.pathing.session.PathingRequest;
import com.nekiplay.neopathfinder.pathing.session.PathingSession;
import com.nekiplay.neopathfinder.pathing.session.Telemetry;
import com.nekiplay.neopathfinder.pathing.world.snapshot.HazardRules;
import com.nekiplay.neopathfinder.util.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Public static API for the ported Lambda pathing engine ({@code pathing} package).
 * <p>
 * Typical usage:
 * <pre>{@code
 * PathAPI.addWaypoint(100, 70, -20);
 * PathAPI.addWaypoint(120, 70, -20);
 * PathAPI.start();
 * }</pre>
 * or a single call:
 * <pre>{@code
 * PathAPI.goTo(new BlockPos(100, 70, -20));
 * }</pre>
 * All mutating methods are static and thread-safe: calls from worker threads are
 * re-scheduled onto the client thread.
 * <p>
 * Completion callbacks ({@link #onFinish(Runnable)} / {@link #onFail(Runnable)}) are
 * polled from a client tick hook ({@link PathApiTicker}) and always run on the client
 * thread. A deliberate {@link #stop()} does not fire either callback.
 */
public final class PathAPI {

    private static final List<BlockPos> WAYPOINTS = new CopyOnWriteArrayList<>();

    private static final int MAX_PLANNER_THREADS = 64;
    private static final int MAX_SEARCH_DISTANCE = 64;
    private static final Settings SETTINGS = new Settings();
    private static final RotationSettings ROTATION_SETTINGS = new RotationSettings();
    private static volatile Runnable finishCallback;
    private static volatile Runnable failCallback;
    private static volatile boolean awaitingResult;

    static {
        PathApiTicker.register();
    }

    private PathAPI() {
    }

    /* ------------------------------------------------------------------ */
    /* Movement                                                            */
    /* ------------------------------------------------------------------ */

    /**
     * Stops any running path, clears the waypoint queue and walks to the given block.
     */
    public static void goTo(BlockPos pos) {
        if (pos == null) {
            return;
        }
        onClient(() -> {
            stopInternal();
            WAYPOINTS.clear();
            WAYPOINTS.add(pos.immutable());
            startInternal();
        });
    }

    public static void goTo(int x, int y, int z) {
        goTo(new BlockPos(x, y, z));
    }

    /**
     * Queues a waypoint. Call {@link #start()} to walk through the queue in order.
     */
    public static void addWaypoint(BlockPos pos) {
        if (pos != null) {
            WAYPOINTS.add(pos.immutable());
        }
    }

    public static void addWaypoint(int x, int y, int z) {
        addWaypoint(new BlockPos(x, y, z));
    }

    /**
     * Starts walking through the queued waypoints. No-op when the queue is empty.
     */
    public static void start() {
        onClient(PathAPI::startInternal);
    }

    /**
     * Cancels the running path and any block find / entity follow. Keeps the queue.
     */
    public static void stop() {
        stop("Stopped");
    }

    /**
     * Cancels the running path. The reason is logged; the engine has no reason channel.
     */
    public static void stop(String reason) {
        onClient(() -> {
            stopInternal();
            if (reason != null && !reason.isEmpty()) {
                Logger.sendMessage("[Path] " + reason);
            }
        });
    }

    /**
     * Clears the waypoint queue. Does not stop a running path.
     */
    public static void clearWaypoints() {
        WAYPOINTS.clear();
    }

    /* ------------------------------------------------------------------ */
    /* State                                                               */
    /* ------------------------------------------------------------------ */

    /** True while the engine owns a session (planning, rehearsing or executing). */
    public static boolean isRunning() {
        return PathingService.INSTANCE.isRouting();
    }

    /** True only while the certified tape is being executed frame by frame. */
    public static boolean isPathing() {
        return PathingService.INSTANCE.getStatus() instanceof PathingSession.State.Executing;
    }

    public static boolean hasWaypoints() {
        return !WAYPOINTS.isEmpty();
    }

    /** Snapshot of the queued waypoints, in walking order. */
    public static List<BlockPos> getWaypoints() {
        return new ArrayList<>(WAYPOINTS);
    }

    /** Current engine state (Idle / Settling / Planning / Rehearsing / Aligning / Executing / Complete / Failed). */
    public static PathingSession.State getState() {
        return PathingService.INSTANCE.getStatus();
    }

    /**
     * The goal of the published path, or the last queued waypoint while planning,
     * or {@code null} when nothing is targeted.
     */
    public static BlockPos getCurrentTarget() {
        PublishedPath published = PathingService.INSTANCE.getTelemetry().getPublished();
        if (published != null) {
            return stanceToPos(published.getFinalGoal());
        }
        List<BlockPos> queue = getWaypoints();
        return queue.isEmpty() ? null : queue.get(queue.size() - 1);
    }

    /** The player's current feet block position, or {@code null} when not in a world. */
    public static BlockPos getCurrentPosition() {
        var player = Minecraft.getInstance().player;
        return player == null ? null : BlockPos.containing(player.position());
    }

    /** Live walk telemetry of the new engine (published path, deviation, recoveries, trail, ...). */
    public static Telemetry getTelemetry() {
        return PathingService.INSTANCE.getTelemetry();
    }

    /** Status line of a running block find / entity follow, empty when none. */
    public static String getFindStatus() {
        return PathingService.INSTANCE.getFindStatus();
    }

    /* ------------------------------------------------------------------ */
    /* Configuration                                                       */
    /* ------------------------------------------------------------------ */

    /**
     * Allows or forbids sprinting. Applies immediately: an active session
     * notices the change and replans when needed.
     */
    public static void setSprintAllowed(boolean allowed) {
        SETTINGS.allowSprint = allowed;
    }

    public static boolean isSprintAllowed() {
        return SETTINGS.allowSprint;
    }

    /**
     * Food preservation: when enabled the planner never sprints and jump costs
     * are increased. Applies immediately; an active session replans if needed.
     */
    public static void setSaveFood(boolean saveFood) {
        SETTINGS.saveFood = saveFood;
    }

    public static boolean isSaveFood() {
        return SETTINGS.saveFood;
    }

    /** Backwards-compatible alias for the command layer. */
    public static boolean isSaveFoodSaving() {
        return isSaveFood();
    }

    public static void setAllowClimbing(boolean allow) {
        SETTINGS.allowClimbing = allow;
    }

    public static boolean isAllowClimbing() {
        return SETTINGS.allowClimbing;
    }

    public static void setAllowSwimming(boolean allow) {
        SETTINGS.allowSwimming = allow;
    }

    public static boolean isAllowSwimming() {
        return SETTINGS.allowSwimming;
    }

    public static void setAllowDiving(boolean allow) {
        SETTINGS.allowDiving = allow;
    }

    public static boolean isAllowDiving() {
        return SETTINGS.allowDiving;
    }

    public static void setDiveSeconds(double seconds) {
        requireNonNegative("dive seconds", seconds);
        SETTINGS.diveSeconds = seconds;
    }

    public static double getDiveSeconds() {
        return SETTINGS.diveSeconds;
    }

    public static void setUnlimitedAir(boolean unlimited) {
        SETTINGS.unlimitedAir = unlimited;
    }

    public static boolean isUnlimitedAir() {
        return SETTINGS.unlimitedAir;
    }

    public static void setMaxJumpSpan(int blocks) {
        requireAtLeast("max jump span", blocks, 2);
        SETTINGS.maxJumpSpan = blocks;
    }

    public static int getMaxJumpSpan() {
        return SETTINGS.maxJumpSpan;
    }

    public static void setAllowNeoJumps(boolean allow) {
        SETTINGS.allowNeoJumps = allow;
    }

    public static boolean isAllowNeoJumps() {
        return SETTINGS.allowNeoJumps;
    }

    public static void setAllowSlimeBounces(boolean allow) {
        SETTINGS.allowSlimeBounces = allow;
    }

    public static boolean isAllowSlimeBounces() {
        return SETTINGS.allowSlimeBounces;
    }

    public static void setMaxBounceDrop(int blocks) {
        requireAtLeast("max bounce drop", blocks, 3);
        SETTINGS.maxBounceDrop = blocks;
    }

    public static int getMaxBounceDrop() {
        return SETTINGS.maxBounceDrop;
    }

    /** Enables opening doors that are on the route (and leasing the interact manager). */
    public static void setOpenDoors(boolean open) {
        SETTINGS.openDoors = open;
    }

    public static boolean isOpenDoors() {
        return SETTINGS.openDoors;
    }

    public static void setCloseDoors(boolean close) {
        SETTINGS.closeDoors = close;
    }

    public static boolean isCloseDoors() {
        return SETTINGS.closeDoors;
    }

    public static void setAvoidFire(boolean avoid) {
        SETTINGS.avoidFire = avoid;
    }

    public static boolean isAvoidFire() {
        return SETTINGS.avoidFire;
    }

    public static void setAvoidCacti(boolean avoid) {
        SETTINGS.avoidCacti = avoid;
    }

    public static boolean isAvoidCacti() {
        return SETTINGS.avoidCacti;
    }

    public static void setSneakOnMagma(boolean sneak) {
        SETTINGS.sneakOnMagma = sneak;
    }

    public static boolean isSneakOnMagma() {
        return SETTINGS.sneakOnMagma;
    }

    public static void setAvoidLavaEdges(boolean avoid) {
        SETTINGS.avoidLavaEdges = avoid;
    }

    public static boolean isAvoidLavaEdges() {
        return SETTINGS.avoidLavaEdges;
    }

    public static void setAvoidMobs(boolean avoid) {
        SETTINGS.avoidMobs = avoid;
    }

    public static boolean isAvoidMobs() {
        return SETTINGS.avoidMobs;
    }

    public static void setIgnoreFallDamage(boolean ignore) {
        SETTINGS.ignoreFallDamage = ignore;
    }

    public static boolean isIgnoreFallDamage() {
        return SETTINGS.ignoreFallDamage;
    }

    public static void setFallDamageLimit(double limit) {
        requireNonNegative("fall damage limit", limit);
        SETTINGS.fallDamageLimit = limit;
    }

    public static double getFallDamageLimit() {
        return SETTINGS.fallDamageLimit;
    }

    public static void setGoalRadius(double radius) {
        requirePositive("goal radius", radius);
        SETTINGS.goalRadius = radius;
    }

    public static double getGoalRadius() {
        return SETTINGS.goalRadius;
    }

    public static void setTouchArrival(boolean touch) {
        SETTINGS.touchArrival = touch;
    }

    public static boolean isTouchArrival() {
        return SETTINGS.touchArrival;
    }

    public static void setTouchRestRadius(double radius) {
        requirePositive("touch rest radius", radius);
        SETTINGS.touchRestRadius = radius;
    }

    public static double getTouchRestRadius() {
        return SETTINGS.touchRestRadius;
    }

    public static void setWaypointArrival(ArrivalMode mode) {
        if (mode != null) {
            SETTINGS.waypointArrival = mode;
        }
    }

    /** Accepts "STAND_STILL" / "WALK_THROUGH" (spaces, case ignored). */
    public static void setWaypointArrival(String mode) {
        if (mode == null || mode.trim().isEmpty()) {
            return;
        }
        try {
            setWaypointArrival(ArrivalMode.valueOf(mode.trim().replace(' ', '_').toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("arrival mode must be STAND_STILL or WALK_THROUGH, got: " + mode);
        }
    }

    public static ArrivalMode getWaypointArrival() {
        return SETTINGS.waypointArrival;
    }

    public static void setFrontierTicksPerBlock(double ticks) {
        requireNonNegative("frontier ticks per block", ticks);
        SETTINGS.frontierTicksPerBlock = ticks;
    }

    public static double getFrontierTicksPerBlock() {
        return SETTINGS.frontierTicksPerBlock;
    }

    public static void setHorizonRunwayFrames(int frames) {
        requireAtLeast("horizon runway frames", frames, 0);
        SETTINGS.horizonRunwayFrames = frames;
    }

    public static int getHorizonRunwayFrames() {
        return SETTINGS.horizonRunwayFrames;
    }

    public static void setHorizonCommitFrames(int frames) {
        requireAtLeast("horizon commit frames", frames, 1);
        SETTINGS.horizonCommitFrames = frames;
    }

    public static int getHorizonCommitFrames() {
        return SETTINGS.horizonCommitFrames;
    }

    public static void setCoarseExpansionBudget(int nodes) {
        requireAtLeast("coarse expansion budget", nodes, 0);
        SETTINGS.coarseExpansionBudget = nodes;
    }

    public static int getCoarseExpansionBudget() {
        return SETTINGS.coarseExpansionBudget;
    }

    public static void setWindowExpansionBudget(int nodes) {
        requireAtLeast("window expansion budget", nodes, 1);
        SETTINGS.windowExpansionBudget = nodes;
    }

    public static int getWindowExpansionBudget() {
        return SETTINGS.windowExpansionBudget;
    }

    public static void setBootstrapDelayMillis(int millis) {
        requireAtLeast("bootstrap delay millis", millis, 0);
        SETTINGS.bootstrapDelayMillis = millis;
    }

    public static int getBootstrapDelayMillis() {
        return SETTINGS.bootstrapDelayMillis;
    }

    public static void setPlannerThreads(int threads) {
        if (threads < 1 || threads > MAX_PLANNER_THREADS) {
            throw new IllegalArgumentException("planner threads must be 1.." + MAX_PLANNER_THREADS + ", got: " + threads);
        }
        SETTINGS.plannerThreads = threads;
    }

    public static int getPlannerThreads() {
        return SETTINGS.plannerThreads;
    }

    public static void setImproverThreads(int threads) {
        if (threads < 1 || threads > MAX_PLANNER_THREADS) {
            throw new IllegalArgumentException("improver threads must be 1.." + MAX_PLANNER_THREADS + ", got: " + threads);
        }
        SETTINGS.improverThreads = threads;
    }

    public static int getImproverThreads() {
        return SETTINGS.improverThreads;
    }

    public static void setUseBaritoneCache(boolean use) {
        SETTINGS.useBaritoneCache = use;
    }

    public static boolean isUseBaritoneCache() {
        return SETTINGS.useBaritoneCache;
    }

    /** Backwards-compatible aliases for the command layer. */
    public static void setBaritoneCacheAllowed(boolean allowed) {
        setUseBaritoneCache(allowed);
    }

    public static boolean isBaritoneCacheAllowed() {
        return isUseBaritoneCache();
    }

    public static void setSearchDistance(int chunks) {
        if (chunks < 1 || chunks > MAX_SEARCH_DISTANCE) {
            throw new IllegalArgumentException("search distance must be 1.." + MAX_SEARCH_DISTANCE + ", got: " + chunks);
        }
        SETTINGS.searchDistance = chunks;
    }

    public static int getSearchDistance() {
        return SETTINGS.searchDistance;
    }

    public static void setDumpFailedPlans(boolean dump) {
        SETTINGS.dumpFailedPlans = dump;
    }

    public static boolean isDumpFailedPlans() {
        return SETTINGS.dumpFailedPlans;
    }

    public static void setDumpAllPlans(boolean dump) {
        SETTINGS.dumpAllPlans = dump;
    }

    public static boolean isDumpAllPlans() {
        return SETTINGS.dumpAllPlans;
    }

    public static void setLiveImprover(boolean live) {
        SETTINGS.liveImprover = live;
    }

    public static boolean isLiveImprover() {
        return SETTINGS.liveImprover;
    }

    public static void setMaxFrames(int frames) {
        requireAtLeast("max frames", frames, 1);
        SETTINGS.maxFrames = frames;
    }

    public static int getMaxFrames() {
        return SETTINGS.maxFrames;
    }

    /* ------------------------------------------------------------------ */
    /* Rotation settings                                                    */
    /* ------------------------------------------------------------------ */

    /** "Sync", "Lock" or "Follow"; applies immediately to the active rotation request. Silent cannot steer movement. */
    public static void setRotationMode(RotationMode mode) {
        if (mode == RotationMode.Silent) {
            throw new IllegalArgumentException("rotation mode must be Sync, Lock or Follow, got: Silent");
        }
        if (mode != null) {
            ROTATION_SETTINGS.rotationMode = mode;
        }
    }

    public static void setRotationMode(String mode) {
        if (mode == null || mode.trim().isEmpty()) {
            return;
        }
        setRotationMode(parseRotationMode(mode.trim()));
    }

    public static String getRotationMode() {
        return ROTATION_SETTINGS.rotationMode.getDisplayName();
    }

    public static RotationMode getRotationModeValue() {
        return ROTATION_SETTINGS.rotationMode;
    }

    public static String getRotationModeName() {
        return ROTATION_SETTINGS.rotationMode.getDisplayName();
    }

    /** Maximum turn speed in degrees per tick. */
    public static void setTurnSpeed(double degreesPerTick) {
        requirePositive("turn speed", degreesPerTick);
        ROTATION_SETTINGS.turnSpeed = degreesPerTick;
    }

    public static double getTurnSpeed() {
        return ROTATION_SETTINGS.turnSpeed;
    }

    /** Maximum turn acceleration in degrees per tick squared. */
    public static void setTurnAcceleration(double degreesPerTickSquared) {
        requirePositive("turn acceleration", degreesPerTickSquared);
        ROTATION_SETTINGS.turnAcceleration = degreesPerTickSquared;
    }

    public static double getTurnAcceleration() {
        return ROTATION_SETTINGS.turnAcceleration;
    }

    /** Per-tick turn noise in degrees; must be finite and non-negative. */
    public static void setTurnNoise(double degrees) {
        requireNonNegative("turn noise", degrees);
        ROTATION_SETTINGS.turnNoise = degrees;
    }

    public static double getTurnNoise() {
        return ROTATION_SETTINGS.turnNoise;
    }

    /** Replaces the rotation profile; turn limits apply immediately and trigger a replan when they change. Angles are degrees per tick. */
    public static void setRotationProfile(double turnSpeed, double turnAcceleration, double turnNoise, String mode) {
        setRotationProfile(new SmoothRotationConfig(
                turnSpeed, turnAcceleration, turnNoise, parseRotationMode(mode)));
    }

    /** Uses an existing profile, for example {@code RotationConfig.Human.INSTANCE}. */
    public static void setRotationProfile(RotationConfig profile) {
        if (profile == null) {
            throw new IllegalArgumentException("rotation profile must not be null");
        }
        if (profile.getRotationMode() == RotationMode.Silent) {
            throw new IllegalArgumentException("rotation mode must be Sync, Lock or Follow, got: Silent");
        }
        requirePositive("turn speed", profile.getTurnSpeed());
        requirePositive("turn acceleration", profile.getTurnAcceleration());
        requireNonNegative("turn noise", profile.getTurnNoise());
        RotationSettings next = new RotationSettings(profile);
        ROTATION_SETTINGS.rotationMode = next.rotationMode;
        ROTATION_SETTINGS.turnSpeed = next.turnSpeed;
        ROTATION_SETTINGS.turnAcceleration = next.turnAcceleration;
        ROTATION_SETTINGS.turnNoise = next.turnNoise;
    }

    public static RotationConfig getRotationProfile() {
        return new ApiRotationConfig();
    }

    private static RotationMode parseRotationMode(String mode) {
        if (mode == null || mode.isEmpty()) {
            return RotationMode.Sync;
        }
        for (RotationMode candidate : RotationMode.values()) {
            if (candidate.name().equalsIgnoreCase(mode) || candidate.getDisplayName().equalsIgnoreCase(mode)) {
                if (candidate == RotationMode.Silent) {
                    break;
                }
                return candidate;
            }
        }
        throw new IllegalArgumentException("rotation mode must be Sync, Lock or Follow, got: " + mode);
    }

    /* ------------------------------------------------------------------ */
    /* Callbacks                                                           */
    /* ------------------------------------------------------------------ */

    /** Runs on the client thread when the walk completes. Replaces any previous callback. */
    public static void onFinish(Runnable callback) {
        finishCallback = callback;
    }

    /** Runs on the client thread when the walk fails. Replaces any previous callback. */
    public static void onFail(Runnable callback) {
        failCallback = callback;
    }

    /* ------------------------------------------------------------------ */
    /* Internals                                                           */
    /* ------------------------------------------------------------------ */

    private static void stopInternal() {
        awaitingResult = false;
        PathingService.INSTANCE.cancel();
    }

    private static void startInternal() {
        if (WAYPOINTS.isEmpty()) {
            awaitingResult = false;
            return;
        }
        List<Stance> stances = new ArrayList<>(WAYPOINTS.size());
        for (BlockPos pos : WAYPOINTS) {
            stances.add(new Stance(pos.getX(), pos.getY(), pos.getZ()));
        }
        PathingRequest request = PathingService.INSTANCE.route(automation(), stances);
        awaitingResult = request != null;
    }

    private static Automated automation() {
        return new AutomationConfig(
                "PathAPI",
                new ApiPathingConfig(),
                DefaultPathingRenderConfig.INSTANCE,
                new ApiRotationConfig());
    }

    private static BlockPos stanceToPos(Stance stance) {
        return new BlockPos(stance.getX(), stance.getY(), stance.getZ());
    }

    /** Called from {@link PathApiTicker} on the client thread every tick. */
    static void pollCompletion() {
        if (!awaitingResult || PathingService.INSTANCE.isRouting()) {
            return;
        }
        awaitingResult = false;
        PathingSession.State state = PathingService.INSTANCE.getStatus();
        if (state instanceof PathingSession.State.Complete) {
            runCallback(finishCallback);
        } else if (state instanceof PathingSession.State.Failed failed) {
            Logger.sendWarning("[Path] Failed: " + failed.getReason());
            runCallback(failCallback);
        }
        // Idle after an external cancel: no callback.
    }

    private static void runCallback(Runnable callback) {
        if (callback == null) {
            return;
        }
        try {
            callback.run();
        } catch (Throwable t) {
            Logger.sendError("[Path] Callback threw: " + t);
        }
    }

    private static void onClient(Runnable action) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.isSameThread()) {
            action.run();
        } else {
            mc.execute(action);
        }
    }

    private static void requirePositive(String name, double value) {
        PathSettings.requirePositive(name, value);
    }

    private static void requireNonNegative(String name, double value) {
        PathSettings.requireNonNegative(name, value);
    }

    private static void requireAtLeast(String name, int value, int minimum) {
        PathSettings.requireAtLeast(name, value, minimum);
    }

    /**
     * Live view of the settings. A running session sees changes made through
     * the API or commands immediately; the session notices a changed
     * configuration and replans when needed.
     */
    private static final class ApiPathingConfig implements PathingConfig {

        @Override public boolean getAllowSprint() { return SETTINGS.allowSprint; }
        @Override public boolean getSaveFood() { return SETTINGS.saveFood; }
        @Override public boolean getAllowClimbing() { return SETTINGS.allowClimbing; }
        @Override public boolean getAllowSwimming() { return SETTINGS.allowSwimming; }
        @Override public boolean getAllowDiving() { return SETTINGS.allowDiving; }
        @Override public double getDiveSeconds() { return SETTINGS.diveSeconds; }
        @Override public boolean getUnlimitedAir() { return SETTINGS.unlimitedAir; }
        @Override public int getMaxJumpSpan() { return SETTINGS.maxJumpSpan; }
        @Override public boolean getAllowNeoJumps() { return SETTINGS.allowNeoJumps; }
        @Override public boolean getAllowSlimeBounces() { return SETTINGS.allowSlimeBounces; }
        @Override public int getMaxBounceDrop() { return SETTINGS.maxBounceDrop; }
        @Override public boolean getOpenDoors() { return SETTINGS.openDoors; }
        @Override public boolean getCloseDoors() { return SETTINGS.closeDoors; }
        @Override public boolean getAvoidFire() { return SETTINGS.avoidFire; }
        @Override public boolean getAvoidCacti() { return SETTINGS.avoidCacti; }
        @Override public boolean getSneakOnMagma() { return SETTINGS.sneakOnMagma; }
        @Override public boolean getAvoidLavaEdges() { return SETTINGS.avoidLavaEdges; }
        @Override public boolean getAvoidMobs() { return SETTINGS.avoidMobs; }
        @Override public boolean getIgnoreFallDamage() { return SETTINGS.ignoreFallDamage; }
        @Override public double getFallDamageLimit() { return SETTINGS.fallDamageLimit; }
        @Override public double getGoalRadius() { return SETTINGS.goalRadius; }
        @Override public boolean getTouchArrival() { return SETTINGS.touchArrival; }
        @Override public double getTouchRestRadius() { return SETTINGS.touchRestRadius; }
        @Override public ArrivalMode getWaypointArrival() { return SETTINGS.waypointArrival; }
        @Override public double getFrontierTicksPerBlock() { return SETTINGS.frontierTicksPerBlock; }
        @Override public int getHorizonRunwayFrames() { return SETTINGS.horizonRunwayFrames; }
        @Override public int getHorizonCommitFrames() { return SETTINGS.horizonCommitFrames; }
        @Override public int getCoarseExpansionBudget() { return SETTINGS.coarseExpansionBudget; }
        @Override public int getWindowExpansionBudget() { return SETTINGS.windowExpansionBudget; }
        @Override public int getBootstrapDelayMillis() { return SETTINGS.bootstrapDelayMillis; }
        @Override public int getPlannerThreads() { return SETTINGS.plannerThreads; }
        @Override public int getImproverThreads() { return SETTINGS.improverThreads; }
        @Override public boolean getUseBaritoneCache() { return SETTINGS.useBaritoneCache; }
        @Override public int getSearchDistance() { return SETTINGS.searchDistance; }
        @Override public boolean getDumpFailedPlans() { return SETTINGS.dumpFailedPlans; }
        @Override public boolean getDumpAllPlans() { return SETTINGS.dumpAllPlans; }
        @Override public boolean getLiveImprover() { return SETTINGS.liveImprover; }
        @Override public int getMaxFrames() { return SETTINGS.maxFrames; }

        @Override
        public HazardRules getHazards() {
            return new HazardRules(getAvoidFire(), getAvoidCacti(), getSneakOnMagma(), getOpenDoors());
        }
    }

    /** Live view of the rotation settings; mode and turn limits apply immediately. */
    private static final class ApiRotationConfig implements RotationConfig {

        @Override public RotationMode getRotationMode() { return ROTATION_SETTINGS.rotationMode; }
        @Override public double getTurnSpeed() { return ROTATION_SETTINGS.turnSpeed; }
        @Override public double getTurnAcceleration() { return ROTATION_SETTINGS.turnAcceleration; }
        @Override public double getTurnNoise() { return ROTATION_SETTINGS.turnNoise; }
    }

    /** Mutable defaults copied into {@link ApiPathingConfig}. */
    private static final class Settings {
        private volatile boolean allowSprint;
        private volatile boolean saveFood;
        private volatile boolean allowClimbing;
        private volatile boolean allowSwimming;
        private volatile boolean allowDiving;
        private volatile double diveSeconds;
        private volatile boolean unlimitedAir;
        private volatile int maxJumpSpan;
        private volatile boolean allowNeoJumps;
        private volatile boolean allowSlimeBounces;
        private volatile int maxBounceDrop;
        private volatile boolean openDoors;
        private volatile boolean closeDoors;
        private volatile boolean avoidFire;
        private volatile boolean avoidCacti;
        private volatile boolean sneakOnMagma;
        private volatile boolean avoidLavaEdges;
        private volatile boolean avoidMobs;
        private volatile boolean ignoreFallDamage;
        private volatile double fallDamageLimit;
        private volatile double goalRadius;
        private volatile boolean touchArrival;
        private volatile double touchRestRadius;
        private volatile ArrivalMode waypointArrival;
        private volatile double frontierTicksPerBlock;
        private volatile int horizonRunwayFrames;
        private volatile int horizonCommitFrames;
        private volatile int coarseExpansionBudget;
        private volatile int windowExpansionBudget;
        private volatile int bootstrapDelayMillis;
        private volatile int plannerThreads;
        private volatile int improverThreads;
        private volatile boolean useBaritoneCache;
        private volatile int searchDistance;
        private volatile boolean dumpFailedPlans;
        private volatile boolean dumpAllPlans;
        private volatile boolean liveImprover;
        private volatile int maxFrames;

        private Settings() {
            this(DefaultPathingConfig.INSTANCE);
        }

        private Settings(PathingConfig base) {
            allowSprint = base.getAllowSprint();
            saveFood = base.getSaveFood();
            allowClimbing = base.getAllowClimbing();
            allowSwimming = base.getAllowSwimming();
            allowDiving = base.getAllowDiving();
            diveSeconds = base.getDiveSeconds();
            unlimitedAir = base.getUnlimitedAir();
            maxJumpSpan = base.getMaxJumpSpan();
            allowNeoJumps = base.getAllowNeoJumps();
            allowSlimeBounces = base.getAllowSlimeBounces();
            maxBounceDrop = base.getMaxBounceDrop();
            openDoors = base.getOpenDoors();
            closeDoors = base.getCloseDoors();
            avoidFire = base.getAvoidFire();
            avoidCacti = base.getAvoidCacti();
            sneakOnMagma = base.getSneakOnMagma();
            avoidLavaEdges = base.getAvoidLavaEdges();
            avoidMobs = base.getAvoidMobs();
            ignoreFallDamage = base.getIgnoreFallDamage();
            fallDamageLimit = base.getFallDamageLimit();
            goalRadius = base.getGoalRadius();
            touchArrival = base.getTouchArrival();
            touchRestRadius = base.getTouchRestRadius();
            waypointArrival = base.getWaypointArrival();
            frontierTicksPerBlock = base.getFrontierTicksPerBlock();
            horizonRunwayFrames = base.getHorizonRunwayFrames();
            horizonCommitFrames = base.getHorizonCommitFrames();
            coarseExpansionBudget = base.getCoarseExpansionBudget();
            windowExpansionBudget = base.getWindowExpansionBudget();
            bootstrapDelayMillis = base.getBootstrapDelayMillis();
            plannerThreads = base.getPlannerThreads();
            improverThreads = base.getImproverThreads();
            useBaritoneCache = base.getUseBaritoneCache();
            searchDistance = base.getSearchDistance();
            dumpFailedPlans = base.getDumpFailedPlans();
            dumpAllPlans = base.getDumpAllPlans();
            liveImprover = base.getLiveImprover();
            maxFrames = base.getMaxFrames();
        }

        private Settings(Settings o) {
            allowSprint = o.allowSprint;
            saveFood = o.saveFood;
            allowClimbing = o.allowClimbing;
            allowSwimming = o.allowSwimming;
            allowDiving = o.allowDiving;
            diveSeconds = o.diveSeconds;
            unlimitedAir = o.unlimitedAir;
            maxJumpSpan = o.maxJumpSpan;
            allowNeoJumps = o.allowNeoJumps;
            allowSlimeBounces = o.allowSlimeBounces;
            maxBounceDrop = o.maxBounceDrop;
            openDoors = o.openDoors;
            closeDoors = o.closeDoors;
            avoidFire = o.avoidFire;
            avoidCacti = o.avoidCacti;
            sneakOnMagma = o.sneakOnMagma;
            avoidLavaEdges = o.avoidLavaEdges;
            avoidMobs = o.avoidMobs;
            ignoreFallDamage = o.ignoreFallDamage;
            fallDamageLimit = o.fallDamageLimit;
            goalRadius = o.goalRadius;
            touchArrival = o.touchArrival;
            touchRestRadius = o.touchRestRadius;
            waypointArrival = o.waypointArrival;
            frontierTicksPerBlock = o.frontierTicksPerBlock;
            horizonRunwayFrames = o.horizonRunwayFrames;
            horizonCommitFrames = o.horizonCommitFrames;
            coarseExpansionBudget = o.coarseExpansionBudget;
            windowExpansionBudget = o.windowExpansionBudget;
            bootstrapDelayMillis = o.bootstrapDelayMillis;
            plannerThreads = o.plannerThreads;
            improverThreads = o.improverThreads;
            useBaritoneCache = o.useBaritoneCache;
            searchDistance = o.searchDistance;
            dumpFailedPlans = o.dumpFailedPlans;
            dumpAllPlans = o.dumpAllPlans;
            liveImprover = o.liveImprover;
            maxFrames = o.maxFrames;
        }
    }

    /** Mutable defaults copied into {@link ApiRotationConfig}. */
    private static final class RotationSettings {
        private volatile RotationMode rotationMode;
        private volatile double turnSpeed;
        private volatile double turnAcceleration;
        private volatile double turnNoise;

        private RotationSettings() {
            this(RotationConfig.Human.INSTANCE);
        }

        private RotationSettings(RotationConfig base) {
            rotationMode = base.getRotationMode();
            turnSpeed = base.getTurnSpeed();
            turnAcceleration = base.getTurnAcceleration();
            turnNoise = base.getTurnNoise();
        }

        private RotationSettings(RotationSettings o) {
            rotationMode = o.rotationMode;
            turnSpeed = o.turnSpeed;
            turnAcceleration = o.turnAcceleration;
            turnNoise = o.turnNoise;
        }
    }
}