package cz.autoparkour.parkour;

import cz.autoparkour.config.ParkourConfig;
import cz.autoparkour.debug.ParkourLogger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import java.util.Locale;
import java.util.Optional;

public class ParkourController {

    public enum State {
        OFF("VYPNUTO", 0xFF7D8596),
        SCANNING("HLEDÁ BLOK...", 0xFF9EA8BC),
        SETTLING("STABILIZACE", 0xFFF472B6),
        WALK_TO_EDGE("PŘESUN", 0xFF38BDF8),
        ALIGNING("SROVNÁNÍ", 0xFFF59E0B),
        UNCROUCHING("PŘIPRAVEN", 0xFFA3E635),
        SPRINTING("ROZBĚH", 0xFFFACC15),
        JUMP_TRIGGER("ODRAZ!", 0xFF4ADE80),
        AIR_FLOW("LET", 0xFF34D399),
        ANTI_VOID("ANTI-VOID!", 0xFFFB7185);

        private final String label;
        private final int color;

        State(String label, int color) {
            this.label = label;
            this.color = color;
        }

        public String label() { return label; }
        public int color() { return color; }
    }

    private final ParkourConfig config;
    private final ParkourLogger logger = new ParkourLogger();
    private final LocalWorldCache worldCache = new LocalWorldCache();
    private final PhysicsEngine.PlayerParams playerParams = new PhysicsEngine.PlayerParams();
    private final PhysicsEngine.SimCursor scratchCursor = new PhysicsEngine.SimCursor();
    private final TrajectoryPlanner planner = new TrajectoryPlanner();
    private final WorldTracker tracker = new WorldTracker();

    private State state = State.OFF;
    private LandingScanner.JumpTarget activeTarget = null;
    private LandingScanner.LookaheadPreview lookahead = null;

    private enum GroundPhase { SETTLE, WALK_TO_EDGE, ALIGN, UNCROUCH, SPRINT }
    private GroundPhase groundPhase = GroundPhase.SETTLE;

    private Vec3 alignTargetPos = null;
    private float activeRunYaw = 0.0f;
    private boolean fineAlignMode = false;
    private int walkLeadRemaining = 0;

    private BlockPos currentStartBlock = null;
    private boolean voidDumpedThisFall = false;
    private int ticksOnSameTarget = 0;

    private boolean wasOnGround = true;
    private int airTicks = 0;
    private int alignTicks = 0;
    private int uncrouchTicks = 0;
    private int settleTicks = 0;
    private int jumpCooldownTicks = 0;
    private int antiVoidAborts = 0;
    private int hudRefreshCounter = 0;

    private boolean hasCameraGoal = false;
    private float goalYaw = 0.0f;
    private float goalPitch = 10.0f;
    private long lastFrameNanos = 0L;

    private double lastActualSpeed = 0.0;
    private double lastClearance = 0.0;
    private double lastTickComputeMs = 0.0;
    private int bestStreak = 0;
    private long sessionStartMs = 0L;
    private boolean hasPrevPos = false;
    private double prevX, prevZ;

    private String lastTickNote = "";

    private String hudStatsText = "#0  Rek:0  0/m";
    private String hudTargetText = "Cíl: čekám na blok...";
    private int hudTargetColor = 0xFF94A3B8;
    private String hudClearanceText = "Anti-Void záchran: 0";
    private int hudClearanceColor = 0xFF64748B;
    private String hudNextText = "";
    private String hudSpeedText = "0.00 m/s (0.000 b/t)";
    private String hudCpuText = "0.00 ms | AV:0";

    private boolean modUp = false;
    private boolean modDown = false;
    private boolean modLeft = false;
    private boolean modRight = false;
    private boolean modJump = false;
    private boolean modShift = false;
    private boolean modSprint = false;

    public ParkourController(ParkourConfig config) {
        this.config = config;
        this.logger.setEnabled(config.debugLogging);
    }

    public State getState() { return state; }
    public double getLastActualSpeed() { return lastActualSpeed; }
    public boolean isLoggingEnabled() { return config.debugLogging; }
    public String getHudStatsText() { return hudStatsText; }
    public String getHudTargetText() { return hudTargetText; }
    public int getHudTargetColor() { return hudTargetColor; }
    public String getHudClearanceText() { return hudClearanceText; }
    public int getHudClearanceColor() { return hudClearanceColor; }
    public String getHudNextText() { return hudNextText; }
    public String getHudSpeedText() { return hudSpeedText; }
    public String getHudCpuText() { return hudCpuText; }

    public boolean isModUp() { return modUp; }
    public boolean isModDown() { return modDown; }
    public boolean isModLeft() { return modLeft; }
    public boolean isModRight() { return modRight; }
    public boolean isModJump() { return modJump; }
    public boolean isModShift() { return modShift; }
    public boolean isModSprint() { return modSprint; }

    public String manualDumpSnapshot(Minecraft mc) {
        LocalPlayer p = mc.player;
        double x = p != null ? p.getX() : 0.0;
        double y = p != null ? p.getY() : 0.0;
        double z = p != null ? p.getZ() : 0.0;
        logger.dumpIncident(
                "MANUAL_SNAPSHOT_KEY_L",
                tracker.getSuccessfulJumps(),
                x, y, z,
                currentStartBlock,
                activeTarget != null ? activeTarget.blockPos() : null,
                worldCache
        );
        return logger.getLatestLogRelativePath();
    }

    public void onToggle(Minecraft mc, boolean enabled) {
        logger.setEnabled(config.debugLogging);
        if (!enabled) {
            logger.logEvent("TOGGLE", "DISABLED (streak=" + tracker.getSuccessfulJumps() + ", best=" + bestStreak + ", aborts=" + antiVoidAborts + ")");
            releaseAllModKeys(mc);
            hasCameraGoal = false;
            state = State.OFF;
            activeTarget = null;
            lookahead = null;
            alignTargetPos = null;
            groundPhase = GroundPhase.SETTLE;
        } else {
            tracker.reset();
            sessionStartMs = System.currentTimeMillis();
            antiVoidAborts = 0;
            activeTarget = null;
            lookahead = null;
            alignTargetPos = null;
            currentStartBlock = null;
            voidDumpedThisFall = false;
            ticksOnSameTarget = 0;
            hasCameraGoal = false;
            fineAlignMode = false;
            walkLeadRemaining = 0;
            groundPhase = GroundPhase.SETTLE;
            alignTicks = 0;
            uncrouchTicks = 0;
            settleTicks = 0;
            state = State.SCANNING;
            logger.logEvent("TOGGLE", "ENABLED mode=" + config.mode.displayName() + " skipAlign=" + config.smartSkipAlign);
        }
        rebuildHudStrings();
    }

    public void onRenderFrame(Minecraft mc) {
        long now = System.nanoTime();
        if (lastFrameNanos == 0L) {
            lastFrameNanos = now;
            return;
        }
        double dt = (now - lastFrameNanos) * 1e-9;
        lastFrameNanos = now;
        if (dt <= 0.0 || dt > 0.05) dt = 0.00416;

        LocalPlayer player = mc.player;
        if (!config.enabled || config.mode != ParkourConfig.Mode.AUTO_PILOT
                || !hasCameraGoal || player == null || mc.gui.screen() != null) {
            return;
        }

        double alpha = 1.0 - Math.exp(-config.cameraSmoothness * dt);
        double maxStep = config.maxCameraDegPerSec * dt;

        double diffYaw = PhysicsEngine.angleDelta(player.getYRot(), goalYaw);
        double stepYaw = (Math.abs(diffYaw) < 0.02) ? 0.0 : Mth.clamp(diffYaw * alpha, -maxStep, maxStep);

        double stepPitch = 0.0;
        if (config.autoPitch) {
            double diffPitch = goalPitch - player.getXRot();
            stepPitch = (Math.abs(diffPitch) < 0.02) ? 0.0 : Mth.clamp(diffPitch * alpha * 0.7, -maxStep * 0.55, maxStep * 0.55);
        }

        if (stepYaw != 0.0 || stepPitch != 0.0) {
            player.turn(stepYaw / 0.15, stepPitch / 0.15);
        }
    }

    public void onStartClientTick(Minecraft mc) {
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;

        if (!config.enabled || player == null || level == null || mc.gui.screen() != null) {
            releaseAllModKeys(mc);
            hasCameraGoal = false;
            state = config.enabled ? State.SCANNING : State.OFF;
            activeTarget = null;
            lookahead = null;
            hasPrevPos = false;
            return;
        }

        mc.getFramerateLimitTracker().onInputReceived();

        if (player.isInWater() || player.isInLava() || player.onClimbable()
                || player.isFallFlying() || player.getAbilities().flying || player.isPassenger()) {
            releaseAllModKeys(mc);
            hasCameraGoal = false;
            state = State.SCANNING;
            activeTarget = null;
            lookahead = null;
            hasPrevPos = false;
            return;
        }

        long t0 = System.nanoTime();
        lastTickNote = "";

        worldCache.capture(level, player);
        playerParams.capture(player);

        double curX = player.getX();
        double curZ = player.getZ();
        if (hasPrevPos) {
            lastActualSpeed = Math.hypot(curX - prevX, curZ - prevZ);
        } else {
            lastActualSpeed = Math.hypot(player.getDeltaMovement().x, player.getDeltaMovement().z);
        }
        prevX = curX;
        prevZ = curZ;
        hasPrevPos = true;

        int streakBeforeUpdate = tracker.getSuccessfulJumps();
        boolean teleported = tracker.updateFromCache(worldCache, player);
        if (teleported) {
            if (!voidDumpedThisFall && streakBeforeUpdate > 0) {
                logger.dumpIncident(
                        "TELEPORT_RESET_AFTER_FALL",
                        streakBeforeUpdate,
                        player.getX(), player.getY(), player.getZ(),
                        currentStartBlock,
                        activeTarget != null ? activeTarget.blockPos() : null,
                        worldCache
                );
            }
            releaseAllModKeys(mc);
            activeTarget = null;
            lookahead = null;
            alignTargetPos = null;
            currentStartBlock = null;
            fineAlignMode = false;
            walkLeadRemaining = 0;
            voidDumpedThisFall = false;
            ticksOnSameTarget = 0;
            groundPhase = GroundPhase.SETTLE;
            sessionStartMs = System.currentTimeMillis();
        }

        if (tracker.getSuccessfulJumps() > bestStreak) {
            bestStreak = tracker.getSuccessfulJumps();
        }
        if (tracker.getSuccessfulJumps() == 0 && sessionStartMs == 0L) {
            sessionStartMs = System.currentTimeMillis();
        }

        if (jumpCooldownTicks > 0) jumpCooldownTicks--;
        setKeyJump(mc, false);

        boolean onGround = player.onGround();

        if (!onGround && !voidDumpedThisFall && activeTarget != null) {
            double refY = Math.min(
                    currentStartBlock != null ? currentStartBlock.getY() + 1.0 : player.getY(),
                    activeTarget.landingCenter().y
            );
            if (player.getY() < refY - 2.2) {
                voidDumpedThisFall = true;
                logger.dumpIncident(
                        "FELL_INTO_VOID",
                        tracker.getSuccessfulJumps(),
                        player.getX(), player.getY(), player.getZ(),
                        currentStartBlock,
                        activeTarget.blockPos(),
                        worldCache
                );
            }
        }

        if (onGround && !wasOnGround) {
            int finishedAirTicks = airTicks;
            airTicks = 0;
            alignTicks = 0;
            uncrouchTicks = 0;
            settleTicks = 0;
            walkLeadRemaining = 0;
            fineAlignMode = false;
            voidDumpedThisFall = false;
            ticksOnSameTarget = 0;

            BlockPos landedOn = tracker.findSupportingBlock(worldCache, player);
            if (landedOn != null) {
                double actualClr = worldCache.getLandingEdgeClearance(
                        player.getX(), player.getY(), player.getZ(), playerParams.halfW,
                        landedOn.getX(), landedOn.getY(), landedOn.getZ()
                );
                boolean hitExpected = activeTarget != null && landedOn.equals(activeTarget.blockPos());
                logger.logEvent("LAND", String.format(Locale.ROOT,
                        "on=(%s) expected=%s actualClr=%.1fcm airTicks=%d pos=(%.3f,%.3f,%.3f)",
                        ParkourLogger.fmtPos(landedOn), hitExpected, actualClr * 100.0, finishedAirTicks,
                        player.getX(), player.getY(), player.getZ()));

                tracker.onJumpLanded(landedOn.getX(), landedOn.getY(), landedOn.getZ());
                if (tracker.getSuccessfulJumps() > bestStreak) {
                    bestStreak = tracker.getSuccessfulJumps();
                }
                currentStartBlock = landedOn;
            }

            activeTarget = null;
            lookahead = null;
            alignTargetPos = null;
            groundPhase = GroundPhase.SETTLE;
        }

        wasOnGround = onGround;

        if (config.mode == ParkourConfig.Mode.EDGE_ASSIST) {
            hasCameraGoal = false;
            handleEdgeAssist(mc, player, onGround);
        } else {
            handleAutoPilot(mc, player, onGround);
        }

        Vec3 v = player.getDeltaMovement();
        logger.recordTick(
                onGround ? groundPhase.name() : "AIR",
                state.name(),
                player.getX(), player.getY(), player.getZ(),
                v.x, v.y, v.z,
                player.getYRot(), goalYaw,
                onGround, player.isCrouching(), player.isSprinting(),
                modUp, modLeft, modDown, modRight, modJump, modShift, modSprint,
                activeTarget != null ? activeTarget.blockPos() : null,
                lastClearance,
                walkLeadRemaining,
                lastTickNote
        );

        lastTickComputeMs = (System.nanoTime() - t0) * 1e-6;

        hudRefreshCounter++;
        if (hudRefreshCounter >= 2) {
            hudRefreshCounter = 0;
            rebuildHudStrings();
        }
    }

    private void handleAutoPilot(Minecraft mc, LocalPlayer player, boolean onGround) {
        if (!onGround) {
            airTicks++;
            state = State.AIR_FLOW;
            setKeyShift(mc, false);

            if (activeTarget != null) {
                if (airTicks == 2) {
                    lookahead = LandingScanner.findLookaheadFrom(worldCache, playerParams, config, tracker, activeTarget).orElse(null);
                }

                TrajectoryPlanner.AirControl ctrl = planner.computeCalmAirControl(
                        worldCache, playerParams, player,
                        activeTarget.blockPos(),
                        activeTarget.landingCenter(),
                        activeTarget.plan(),
                        airTicks
                );

                if (ctrl.landsOnTarget()) {
                    lastClearance = ctrl.predictedClearance();
                }
                lastTickNote = ctrl.note();

                setCameraGoal(player, ctrl.aimYaw(), activeTarget.landingCenter());
                applyMoveKeys(mc, player, ctrl.forward(), ctrl.strafe(), ctrl.sprint(), false);
            } else {
                applyMoveKeys(mc, player, 1, 0, config.autoSprint, false);
            }
            return;
        }

        if (activeTarget != null) {
            ticksOnSameTarget++;
            if (!isTargetStillValid(activeTarget)) {
                logger.logEvent("TARGET_INVALID", "Unlocking " + ParkourLogger.fmtPos(activeTarget.blockPos()));
                activeTarget = null;
                lookahead = null;
                alignTargetPos = null;
                ticksOnSameTarget = 0;
                groundPhase = GroundPhase.SETTLE;
            } else if (ticksOnSameTarget > 160) {
                logger.dumpIncident(
                        "STUCK_TIMEOUT_160_TICKS",
                        tracker.getSuccessfulJumps(),
                        player.getX(), player.getY(), player.getZ(),
                        currentStartBlock,
                        activeTarget.blockPos(),
                        worldCache
                );
                ticksOnSameTarget = 0;
                activeTarget = null;
                groundPhase = GroundPhase.SETTLE;
            }
        }

        if (activeTarget == null) {
            currentStartBlock = tracker.findSupportingBlock(worldCache, player);
            Optional<LandingScanner.JumpTarget> found = LandingScanner.findBestTarget(
                    worldCache, playerParams, planner, player, config, tracker
            );
            if (found.isPresent()) {
                activeTarget = found.get();
                TrajectoryPlanner.JumpPlan p = activeTarget.plan();
                alignTargetPos = p.runwayStartPos();
                activeRunYaw = p.takeoffYaw();
                lastClearance = p.edgeClearance();
                ticksOnSameTarget = 0;
                lookahead = LandingScanner.findLookaheadFrom(worldCache, playerParams, config, tracker, activeTarget).orElse(null);
                fineAlignMode = false;
                groundPhase = GroundPhase.SETTLE;
                settleTicks = 0;

                logger.logEvent("PLAN", String.format(Locale.ROOT,
                        "start=(%s) -> tgt=(%s) [%s] strat=%s spr=%s corner=%s clr=+%.1fcm yaw=%.1f startPos=(%.2f,%.2f) seq=%d",
                        ParkourLogger.fmtPos(currentStartBlock),
                        ParkourLogger.fmtPos(activeTarget.blockPos()),
                        activeTarget.shortLabel(),
                        p.strategy().name(), p.useSprint(), p.isCornerLane(),
                        p.edgeClearance() * 100.0, p.takeoffYaw(),
                        p.runwayStartPos().x, p.runwayStartPos().z,
                        activeTarget.spawnSeq()));
            } else {
                state = State.SCANNING;
                hasCameraGoal = false;
                Vec3 v = player.getDeltaMovement();
                if (Math.hypot(v.x, v.z) > 0.02) {
                    applySafeBrake(mc, player);
                } else {
                    releaseAllModKeys(mc);
                }
                return;
            }
        }

        TrajectoryPlanner.JumpPlan plan = activeTarget.plan();
        if (alignTargetPos == null) {
            alignTargetPos = plan.runwayStartPos();
        }

        if (groundPhase == GroundPhase.SETTLE) {
            settleTicks++;
            state = State.SETTLING;
            setCameraGoal(player, activeRunYaw, activeTarget.landingCenter());

            Vec3 v = player.getDeltaMovement();
            double spd = Math.hypot(v.x, v.z);

            if (!config.airBrake || spd <= 0.012 || settleTicks >= 6) {
                double distToEdge = Math.hypot(
                        player.getX() - activeTarget.takeoffEdge().x,
                        player.getZ() - activeTarget.takeoffEdge().z
                );
                double distToStart = Math.hypot(
                        player.getX() - alignTargetPos.x,
                        player.getZ() - alignTargetPos.z
                );

                if (distToEdge > 1.85 && distToStart > 1.55) {
                    groundPhase = GroundPhase.WALK_TO_EDGE;
                } else if (config.smartSkipAlign && !plan.isCornerLane() && plan.neoSide() == 0 && !fineAlignMode) {
                    BlockPos curBlk = tracker.findSupportingBlock(worldCache, player);
                    double curMargin = (curBlk != null)
                            ? worldCache.getLandingEdgeClearance(player.getX(), player.getY(), player.getZ(), playerParams.halfW, curBlk.getX(), curBlk.getY(), curBlk.getZ())
                            : -1.0;
                    float liveYaw = PhysicsEngine.yawTo(player.getX(), player.getZ(), activeTarget.landingCenter().x, activeTarget.landingCenter().z);
                    boolean useSpr = plan.useSprint() && config.autoSprint && playerParams.canSprint;
                    TrajectoryPlanner.WalkLeadResult hereRes = planner.computeBestWalkLead(
                            worldCache, playerParams,
                            player.getX(), player.getY(), player.getZ(),
                            liveYaw, useSpr,
                            activeTarget.blockPos(), activeTarget.landingCenter(),
                            plan.isShortJump(), false
                    );

                    if (curMargin >= 0.08 && hereRes.clearance() >= 0.18) {
                        activeRunYaw = liveYaw;
                        groundPhase = GroundPhase.UNCROUCH;
                        uncrouchTicks = 0;
                        lastTickNote = String.format(Locale.ROOT, "skip-align(m=%.2f,c=%.2f)", curMargin, hereRes.clearance());
                        applyMoveKeys(mc, player, 0, 0, false, false);
                        return;
                    }
                    groundPhase = plan.needRunwayAlign() ? GroundPhase.ALIGN : GroundPhase.UNCROUCH;
                    alignTicks = 0;
                    uncrouchTicks = 0;
                } else if (plan.needRunwayAlign()) {
                    groundPhase = GroundPhase.ALIGN;
                    alignTicks = 0;
                } else {
                    groundPhase = GroundPhase.UNCROUCH;
                    uncrouchTicks = 0;
                }
            } else {
                applySafeBrake(mc, player);
                return;
            }
        }

        if (groundPhase == GroundPhase.WALK_TO_EDGE) {
            state = State.WALK_TO_EDGE;
            Vec3 wp = alignTargetPos;
            double distWp = Math.hypot(wp.x - player.getX(), wp.z - player.getZ());
            if (distWp <= 1.25) {
                groundPhase = GroundPhase.ALIGN;
                alignTicks = 0;
            } else {
                float walkYaw = PhysicsEngine.yawTo(player.getX(), player.getZ(), wp.x, wp.z);
                setCameraGoal(player, walkYaw, activeTarget.landingCenter());

                scratchCursor.setFromPlayer(player);
                PhysicsEngine.stepInPlace(worldCache, playerParams, scratchCursor, 1, 0, false, true, false, walkYaw);
                if (!scratchCursor.supportedAfterMove) {
                    groundPhase = GroundPhase.SETTLE;
                    settleTicks = 0;
                    applySafeBrake(mc, player);
                    return;
                }
                float yawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), walkYaw));
                applyMoveKeys(mc, player, yawErr < 30.0f ? 1 : 0, 0, distWp > 2.2 && yawErr < 18.0f, false);
                return;
            }
        }

        if (groundPhase == GroundPhase.ALIGN) {
            alignTicks++;
            state = State.ALIGNING;
            setCameraGoal(player, activeRunYaw, activeTarget.landingCenter());

            double dx = alignTargetPos.x - player.getX();
            double dz = alignTargetPos.z - player.getZ();
            double err = Math.hypot(dx, dz);
            float yawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), activeRunYaw));
            double spd = Math.hypot(player.getDeltaMovement().x, player.getDeltaMovement().z);

            double tol = fineAlignMode ? 0.024 : (alignTicks < 20 ? 0.048 : 0.095);

            if ((err <= tol && yawErr <= 2.0f && spd <= 0.016) || (alignTicks >= 28 && yawErr <= 3.0f && spd <= 0.016)) {
                groundPhase = GroundPhase.UNCROUCH;
                uncrouchTicks = 0;
                applyMoveKeys(mc, player, 0, 0, false, false);
                return;
            } else if (err <= tol) {
                applyMoveKeys(mc, player, 0, 0, false, true);
                return;
            } else {
                double rad = Math.toRadians(player.getYRot());
                double fwdX = -Math.sin(rad);
                double fwdZ = Math.cos(rad);
                double leftX = Math.cos(rad);
                double leftZ = Math.sin(rad);

                double localFwd = dx * fwdX + dz * fwdZ;
                double localLeft = dx * leftX + dz * leftZ;

                double dead = fineAlignMode ? 0.012 : 0.018;
                int cf = localFwd > dead ? 1 : (localFwd < -dead ? -1 : 0);
                int cs = localLeft > dead ? 1 : (localLeft < -dead ? -1 : 0);

                scratchCursor.setFromPlayer(player);
                PhysicsEngine.stepInPlace(worldCache, playerParams, scratchCursor, cf, cs, false, false, false, player.getYRot());
                boolean needSneak = !scratchCursor.supportedAfterMove || err < 0.26;
                applyMoveKeys(mc, player, cf, cs, false, needSneak);
                return;
            }
        }

        if (groundPhase == GroundPhase.UNCROUCH) {
            uncrouchTicks++;
            state = State.UNCROUCHING;
            setCameraGoal(player, activeRunYaw, activeTarget.landingCenter());

            boolean standingUpright = !player.isCrouching() && !player.isShiftKeyDown();
            float yawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), activeRunYaw));

            if (standingUpright && uncrouchTicks >= 2 && yawErr <= 2.2f) {
                boolean useSprint = plan.useSprint() && config.autoSprint && playerParams.canSprint;
                TrajectoryPlanner.WalkLeadResult wl = planner.computeBestWalkLead(
                        worldCache, playerParams,
                        player.getX(), player.getY(), player.getZ(),
                        player.getYRot(), useSprint,
                        activeTarget.blockPos(), activeTarget.landingCenter(),
                        plan.isShortJump(), plan.isCornerLane()
                );

                if (wl.clearance() > 0.015 || plan.strategy() == TrajectoryPlanner.Strategy.STEP_UP) {
                    walkLeadRemaining = wl.walkLeadTicks();
                    lastClearance = wl.clearance();
                    fineAlignMode = false;
                    groundPhase = GroundPhase.SPRINT;
                    lastTickNote = "go-wl=" + walkLeadRemaining;
                } else {
                    Vec3 better = planner.findNearestValidPhasePoint(
                            worldCache, playerParams,
                            player.getX(), player.getY(), player.getZ(),
                            plan.takeoffYaw(), useSprint,
                            activeTarget.blockPos(), activeTarget.landingCenter(),
                            plan.isShortJump(), plan.isCornerLane()
                    );
                    alignTargetPos = (better != null) ? better : plan.runwayStartPos();
                    activeRunYaw = plan.takeoffYaw();
                    fineAlignMode = true;
                    groundPhase = GroundPhase.ALIGN;
                    alignTicks = 0;
                    lastTickNote = "phase-nudge";
                    applyMoveKeys(mc, player, 0, 0, false, false);
                    return;
                }
            } else {
                applyMoveKeys(mc, player, 0, 0, false, false);
                return;
            }
        }

        executeCleanSprint(mc, player, activeTarget);
    }

    private void executeCleanSprint(
            Minecraft mc,
            LocalPlayer player,
            LandingScanner.JumpTarget target
    ) {
        TrajectoryPlanner.JumpPlan plan = target.plan();
        float aimYaw = (plan.neoSide() != 0 || plan.isCornerLane())
                ? plan.takeoffYaw()
                : PhysicsEngine.yawTo(player.getX(), player.getZ(), target.landingCenter().x, target.landingCenter().z);

        setCameraGoal(player, aimYaw, target.landingCenter());

        if (plan.strategy() == TrajectoryPlanner.Strategy.STEP_UP) {
            applyMoveKeys(mc, player, 1, 0, false, false);
            if (jumpCooldownTicks == 0) {
                triggerJump(mc, player, false);
            }
            return;
        }

        if (walkLeadRemaining > 0) {
            walkLeadRemaining--;
            scratchCursor.setFromPlayer(player);
            PhysicsEngine.stepInPlace(worldCache, playerParams, scratchCursor, 1, 0, false, false, false, player.getYRot());
            if (scratchCursor.supportedAfterMove && !scratchCursor.hitWall) {
                state = State.SPRINTING;
                lastTickNote = "walk-lead";
                applyMoveKeys(mc, player, 1, 0, false, false);
                return;
            } else {
                walkLeadRemaining = 0;
            }
        }

        boolean canActuallySprint = !player.isCrouching() && !player.isShiftKeyDown() && playerParams.canSprint;
        boolean useSprint = plan.useSprint() && config.autoSprint && canActuallySprint;

        TrajectoryPlanner.EdgeDecision decision = planner.evaluateLiveSprintTick(
                worldCache, playerParams, player,
                target.blockPos(), target.landingCenter(),
                plan, player.getYRot(), canActuallySprint
        );

        switch (decision.type()) {
            case KEEP_MOVING -> {
                state = State.SPRINTING;
                lastTickNote = "run";
                applyMoveKeys(mc, player, 1, 0, useSprint, false);
            }
            case JUMP_NOW -> {
                lastClearance = decision.predictedClearance();
                lastTickNote = decision.isEdgeTick() ? "EDGE_JUMP" : "EARLY_JUMP";
                applyMoveKeys(mc, player, 1, 0, useSprint, false);
                if (jumpCooldownTicks == 0) {
                    logger.logEvent("JUMP", String.format(Locale.ROOT,
                            "type=%s pos=(%.3f,%.3f,%.3f) yaw=%.1f spr=%s predClr=+%.1fcm -> tgt=(%s)",
                            lastTickNote, player.getX(), player.getY(), player.getZ(),
                            player.getYRot(), useSprint, decision.predictedClearance() * 100.0,
                            ParkourLogger.fmtPos(target.blockPos())));
                    triggerJump(mc, player, useSprint);
                }
            }
            case ABORT_SHIFT -> {
                antiVoidAborts++;
                state = State.ANTI_VOID;
                walkLeadRemaining = 0;
                alignTargetPos = plan.runwayStartPos();
                activeRunYaw = plan.takeoffYaw();
                fineAlignMode = true;
                groundPhase = GroundPhase.SETTLE;
                settleTicks = 0;
                lastTickNote = "ABORT_SHIFT";
                logger.logEvent("ABORT", String.format(Locale.ROOT,
                        "Anti-Void abort #%d at pos=(%.3f,%.3f,%.3f) yaw=%.1f predClr=%.1fcm",
                        antiVoidAborts, player.getX(), player.getY(), player.getZ(),
                        player.getYRot(), decision.predictedClearance() * 100.0));
                applyMoveKeys(mc, player, -1, 0, false, true);
            }
        }
    }

    private void handleEdgeAssist(Minecraft mc, LocalPlayer player, boolean onGround) {
        setKeyUp(mc, false);
        setKeyDown(mc, false);
        setKeyLeft(mc, false);
        setKeyRight(mc, false);

        if (!onGround) {
            airTicks++;
            state = State.AIR_FLOW;
            setKeyShift(mc, false);
            return;
        }

        if (settleTicks > 0) {
            settleTicks--;
            state = State.SETTLING;
            setKeySprint(mc, false);
            setKeyShift(mc, true);
            if (settleTicks == 0) setKeyShift(mc, false);
            return;
        } else {
            setKeyShift(mc, false);
        }

        boolean movingForward = mc.options.keyUp.isDown() && !mc.options.keyShift.isDown();
        if (!movingForward) {
            setKeySprint(mc, false);
            state = State.SCANNING;
            return;
        }

        boolean sprint = config.autoSprint && playerParams.canSprint && !player.isCrouching();
        if (sprint) {
            player.setSprinting(true);
            setKeySprint(mc, true);
        }

        scratchCursor.setFromPlayer(player);
        PhysicsEngine.stepInPlace(worldCache, playerParams, scratchCursor, 1, 0, false, sprint, false, player.getYRot());
        if ((!scratchCursor.supportedAfterMove || scratchCursor.hitWall) && jumpCooldownTicks == 0) {
            triggerJump(mc, player, sprint);
            return;
        }

        state = State.SPRINTING;
    }

    private void rebuildHudStrings() {
        int jumps = tracker.getSuccessfulJumps();
        double jpm = 0.0;
        if (jumps > 0 && sessionStartMs > 0L) {
            double mins = Math.max(0.05, (System.currentTimeMillis() - sessionStartMs) / 60000.0);
            jpm = jumps / mins;
        }
        hudStatsText = "#" + jumps + "  Rek:" + bestStreak + "  " + Math.round(jpm) + "/m";

        if (activeTarget != null) {
            String fifoTag = activeTarget.newlySpawned() ? " FIFO" : "";
            hudTargetText = activeTarget.shortLabel() + " [" + activeTarget.plan().strategy().label() + "]" + fifoTag;
            hudTargetColor = activeTarget.newlySpawned()
                    ? 0xFF38BDF8
                    : (activeTarget.isHardJump() ? 0xFFFACC15 : 0xFF4ADE80);

            long cm = Math.round(Math.max(0.0, lastClearance) * 100.0);
            hudClearanceText = "Rezerva: +" + cm + " cm";
            hudClearanceColor = cm >= 20 ? 0xFF4ADE80 : (cm >= 6 ? 0xFFFACC15 : 0xFFFB923C);
        } else {
            hudTargetText = "Cíl: čekám na blok...";
            hudTargetColor = 0xFF94A3B8;
            hudClearanceText = "Anti-Void záchran: " + antiVoidAborts;
            hudClearanceColor = 0xFF64748B;
        }

        hudNextText = (lookahead != null) ? ("N+2: " + lookahead.shortLabel()) : "";

        double mps = lastActualSpeed * 20.0;
        hudSpeedText = String.format(Locale.ROOT, "%.2f m/s (%.3f b/t)", mps, lastActualSpeed);
        hudCpuText = String.format(Locale.ROOT, "%.2f ms | AV:%d", lastTickComputeMs, antiVoidAborts);
    }

    private boolean isTargetStillValid(LandingScanner.JumpTarget target) {
        BlockPos p = target.blockPos();
        if (!worldCache.isSolidAt(p.getX(), p.getY(), p.getZ())) return false;
        return !tracker.isRecentlyVisited(p.getX(), p.getY(), p.getZ())
                || tracker.isNewlySpawned(p.getX(), p.getY(), p.getZ());
    }

    private void applySafeBrake(Minecraft mc, LocalPlayer player) {
        Vec3 v = player.getDeltaMovement();
        double speed = Math.hypot(v.x, v.z);
        int cmdFwd = 0;
        int cmdStr = 0;
        if (speed > 0.04) {
            double rad = Math.toRadians(player.getYRot());
            double fwdX = -Math.sin(rad);
            double fwdZ = Math.cos(rad);
            double leftX = Math.cos(rad);
            double leftZ = Math.sin(rad);
            double velFwd = v.x * fwdX + v.z * fwdZ;
            double velLeft = v.x * leftX + v.z * leftZ;
            if (velFwd > 0.03) cmdFwd = -1;
            else if (velFwd < -0.03) cmdFwd = 1;
            if (velLeft > 0.03) cmdStr = -1;
            else if (velLeft < -0.03) cmdStr = 1;
        }
        applyMoveKeys(mc, player, cmdFwd, cmdStr, false, true);
    }

    private void triggerJump(Minecraft mc, LocalPlayer player, boolean sprint) {
        boolean doSprint = sprint && playerParams.canSprint && !player.isCrouching();
        player.setSprinting(doSprint);
        setKeySprint(mc, doSprint);
        setKeyShift(mc, false);
        setKeyJump(mc, true);
        jumpCooldownTicks = 3;
        state = State.JUMP_TRIGGER;
    }

    private void setCameraGoal(LocalPlayer player, float targetYaw, Vec3 lookTarget) {
        this.goalYaw = targetYaw;
        if (config.autoPitch && lookTarget != null) {
            float desired = PhysicsEngine.pitchTo(
                    player.getX(), player.getY() + 1.62, player.getZ(),
                    lookTarget.x, lookTarget.y, lookTarget.z
            );
            this.goalPitch = Mth.clamp(desired, -14.0f, 32.0f);
        } else {
            this.goalPitch = player.getXRot();
        }
        this.hasCameraGoal = true;
    }

    private void applyMoveKeys(
            Minecraft mc,
            LocalPlayer player,
            int forward,
            int strafe,
            boolean sprint,
            boolean sneak
    ) {
        setKeyUp(mc, forward > 0);
        setKeyDown(mc, forward < 0);
        setKeyLeft(mc, strafe > 0);
        setKeyRight(mc, strafe < 0);
        setKeyShift(mc, sneak);

        boolean wantSprint = sprint && forward > 0 && !sneak && playerParams.canSprint && !player.isCrouching();
        setKeySprint(mc, wantSprint);
        if (wantSprint) {
            if (!player.isSprinting()) player.setSprinting(true);
        } else {
            if (player.isSprinting()) player.setSprinting(false);
        }
    }

    private void setKeyUp(Minecraft mc, boolean down) {
        if (down) { mc.options.keyUp.setDown(true); modUp = true; }
        else if (modUp) { mc.options.keyUp.setDown(false); modUp = false; }
    }

    private void setKeyDown(Minecraft mc, boolean down) {
        if (down) { mc.options.keyDown.setDown(true); modDown = true; }
        else if (modDown) { mc.options.keyDown.setDown(false); modDown = false; }
    }

    private void setKeyLeft(Minecraft mc, boolean down) {
        if (down) { mc.options.keyLeft.setDown(true); modLeft = true; }
        else if (modLeft) { mc.options.keyLeft.setDown(false); modLeft = false; }
    }

    private void setKeyRight(Minecraft mc, boolean down) {
        if (down) { mc.options.keyRight.setDown(true); modRight = true; }
        else if (modRight) { mc.options.keyRight.setDown(false); modRight = false; }
    }

    private void setKeyJump(Minecraft mc, boolean down) {
        if (down) { mc.options.keyJump.setDown(true); modJump = true; }
        else if (modJump) { mc.options.keyJump.setDown(false); modJump = false; }
    }

    private void setKeyShift(Minecraft mc, boolean down) {
        if (down) { mc.options.keyShift.setDown(true); modShift = true; }
        else if (modShift) { mc.options.keyShift.setDown(false); modShift = false; }
    }

    private void setKeySprint(Minecraft mc, boolean down) {
        if (down) { mc.options.keySprint.setDown(true); modSprint = true; }
        else if (modSprint) { mc.options.keySprint.setDown(false); modSprint = false; }
    }

    public void releaseAllModKeys(Minecraft mc) {
        setKeyUp(mc, false);
        setKeyDown(mc, false);
        setKeyLeft(mc, false);
        setKeyRight(mc, false);
        setKeyJump(mc, false);
        setKeyShift(mc, false);
        setKeySprint(mc, false);
        settleTicks = 0;
        alignTicks = 0;
        uncrouchTicks = 0;
        walkLeadRemaining = 0;
    }
}
