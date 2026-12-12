package cz.autoparkour.parkour;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

public final class TrajectoryPlanner {

    public enum Strategy {
        STEP_UP("VÝSKOK +1Y"),
        WALK_HOP("KRÁTKÝ HOP"),
        RUNWAY_PHASE("ROZBĚH"),
        CORNER_STRAIGHT("ROHOVÝ 3x1"),
        NEO_LEFT("NEO VLEVO"),
        NEO_RIGHT("NEO VPRAVO");

        private final String label;
        Strategy(String label) { this.label = label; }
        public String label() { return label; }
    }

    public enum EdgeDecisionType {
        KEEP_MOVING,
        JUMP_NOW,
        ABORT_SHIFT
    }

    public record JumpPlan(
            Strategy strategy,
            Vec3 runwayStartPos,
            Vec3 takeoffEdgePos,
            float takeoffYaw,
            boolean requireMaxEdge,
            boolean needRunwayAlign,
            boolean useSprint,
            boolean isShortJump,
            boolean isCornerLane,
            int neoSide,
            int neoOutTicks,
            double edgeClearance,
            boolean verified
    ) {}

    public record WalkLeadResult(
            double clearance,
            int walkLeadTicks
    ) {}

    public record EdgeDecision(
            EdgeDecisionType type,
            double predictedClearance,
            boolean isEdgeTick
    ) {}

    public record AirControl(
            int forward,
            int strafe,
            boolean sprint,
            float aimYaw,
            boolean landsOnTarget,
            double predictedClearance,
            String note
    ) {}

    private final PhysicsEngine.SimCursor sMain = new PhysicsEngine.SimCursor();
    private final PhysicsEngine.SimCursor sRun = new PhysicsEngine.SimCursor();
    private final PhysicsEngine.SimCursor sNext = new PhysicsEngine.SimCursor();
    private final PhysicsEngine.SimCursor sAir = new PhysicsEngine.SimCursor();

    private static final int[] HOLD_LONG = {22};
    private static final int[] HOLD_SHORT = {22, 6, 3};

    public JumpPlan planJump(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            LocalPlayer player,
            BlockPos startBlock,
            BlockPos targetBlock,
            Vec3 targetCenter,
            Vec3 takeoffAnchor,
            boolean allowNeo,
            boolean allowRunway
    ) {
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();
        double dy = targetCenter.y - py;
        double ax = cache.getCenterX(startBlock.getX(), startBlock.getY(), startBlock.getZ());
        double az = cache.getCenterZ(startBlock.getX(), startBlock.getY(), startBlock.getZ());
        double hdist = Math.hypot(targetCenter.x - ax, targetCenter.z - az);
        float directYaw = PhysicsEngine.yawTo(ax, az, targetCenter.x, targetCenter.z);

        int tx = targetBlock.getX();
        int ty = targetBlock.getY();
        int tz = targetBlock.getZ();

        boolean isVeryShort = (hdist <= 2.35 && dy <= 1.05);
        boolean isShort = (hdist < 3.25 && dy <= 1.05);

        if (hdist <= 1.65 && dy >= 0.35 && dy <= 1.25) {
            sMain.setFromPlayer(player);
            double clr = simJumpClean(cache, params, sMain, directYaw, false, tx, ty, tz, targetCenter, true, false);
            if (clr > 0.04) {
                return new JumpPlan(
                        Strategy.STEP_UP, new Vec3(px, py, pz), takeoffAnchor, directYaw,
                        false, false, false, true, false, 0, 0, clr, true
                );
            }
        }

        if (allowRunway) {
            JumpPlan runway = planRobustRunway(
                    cache, params, startBlock, targetBlock, targetCenter, takeoffAnchor.y, isVeryShort, isShort
            );
            if (runway != null) {
                return runway;
            }
        }

        if (allowNeo && hdist <= 5.4) {
            return planNeoJump(cache, params, takeoffAnchor, directYaw, tx, ty, tz, targetCenter);
        }

        return null;
    }

    public WalkLeadResult computeBestWalkLead(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            double sx, double ay, double sz,
            float yawDeg,
            boolean useSprint,
            BlockPos targetBlock,
            Vec3 targetCenter,
            boolean isShort,
            boolean isCorner
    ) {
        int tx = targetBlock.getX();
        int ty = targetBlock.getY();
        int tz = targetBlock.getZ();

        double bestClr = -1.0;
        int bestWl = 0;
        int maxWl = useSprint ? 3 : 0;

        for (int wl = 0; wl <= maxWl; wl++) {
            sRun.setAtRest(sx, ay, sz);
            boolean ok = true;
            for (int wt = 0; wt < wl; wt++) {
                PhysicsEngine.stepInPlace(cache, params, sRun, 1, 0, false, false, false, yawDeg);
                if (!sRun.supportedAfterMove || sRun.hitWall) {
                    ok = false;
                    break;
                }
            }
            if (!ok) continue;

            for (int gt = 0; gt < 10; gt++) {
                sNext.copyFrom(sRun);
                PhysicsEngine.stepInPlace(cache, params, sNext, 1, 0, false, useSprint, false, yawDeg);
                boolean isEdge = !sNext.supportedAfterMove || sNext.hitWall;
                if (isEdge || (!useSprint && gt == 2)) {
                    double clr = simJumpClean(cache, params, sRun, yawDeg, useSprint, tx, ty, tz, targetCenter, isShort, isCorner);
                    if (clr > bestClr) {
                        bestClr = clr;
                        bestWl = wl;
                    }
                }
                if (isEdge) break;
                sRun.copyFrom(sNext);
            }
        }
        return new WalkLeadResult(bestClr, bestWl);
    }

    public Vec3 findNearestValidPhasePoint(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            double x, double y, double z,
            float yawDeg,
            boolean useSprint,
            BlockPos targetBlock,
            Vec3 targetCenter,
            boolean isShort,
            boolean isCorner
    ) {
        double rad = Math.toRadians(yawDeg);
        double dirX = -Math.sin(rad);
        double dirZ = Math.cos(rad);
        double[] offsets = {0.04, -0.04, 0.07, -0.07, 0.10, -0.10, 0.14, -0.14};

        double bestClr = 0.025;
        Vec3 bestPt = null;
        for (double off : offsets) {
            double nx = x + dirX * off;
            double nz = z + dirZ * off;
            if (!cache.isSupported(nx, y, nz, params.halfW, params.height)) continue;
            WalkLeadResult res = computeBestWalkLead(
                    cache, params, nx, y, nz, yawDeg, useSprint, targetBlock, targetCenter, isShort, isCorner
            );
            if (res.clearance() > bestClr) {
                bestClr = res.clearance();
                bestPt = new Vec3(nx, y, nz);
            }
        }
        return bestPt;
    }

    private JumpPlan planRobustRunway(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            BlockPos startBlock,
            BlockPos targetBlock,
            Vec3 targetCenter,
            double ay,
            boolean isVeryShort,
            boolean isShort
    ) {
        double ax = cache.getCenterX(startBlock.getX(), startBlock.getY(), startBlock.getZ());
        double az = cache.getCenterZ(startBlock.getX(), startBlock.getY(), startBlock.getZ());
        int tx = targetBlock.getX();
        int tz = targetBlock.getZ();

        double[] laneFromX = new double[3];
        double[] laneFromZ = new double[3];
        double[] laneToX = new double[3];
        double[] laneToZ = new double[3];
        boolean[] laneCorner = new boolean[3];
        int laneCount = 0;

        laneFromX[laneCount] = ax; laneFromZ[laneCount] = az;
        laneToX[laneCount] = targetCenter.x; laneToZ[laneCount] = targetCenter.z;
        laneCorner[laneCount] = false;
        laneCount++;

        int dxB = tx - startBlock.getX();
        int dzB = tz - startBlock.getZ();
        if (Math.abs(dxB) >= 3 && Math.abs(dzB) == 1) {
            double zLane = startBlock.getZ() + (dzB > 0 ? 0.98 : 0.02);
            laneFromX[laneCount] = ax; laneFromZ[laneCount] = zLane;
            laneToX[laneCount] = targetCenter.x; laneToZ[laneCount] = zLane;
            laneCorner[laneCount] = true;
            laneCount++;
        }
        if (Math.abs(dzB) >= 3 && Math.abs(dxB) == 1) {
            double xLane = startBlock.getX() + (dxB > 0 ? 0.98 : 0.02);
            laneFromX[laneCount] = xLane; laneFromZ[laneCount] = az;
            laneToX[laneCount] = xLane; laneToZ[laneCount] = targetCenter.z;
            laneCorner[laneCount] = true;
            laneCount++;
        }

        double bestScore = -1e9;
        double bestClr = -1.0;
        double bestSx = ax, bestSz = az;
        double bestEdgeX = ax, bestEdgeZ = az;
        float bestYaw = 0.0f;
        boolean bestSprint = true;
        boolean bestCorner = false;

        boolean[] sprintModes = isVeryShort ? new boolean[]{false, true} : new boolean[]{true};
        double[] sampleClrs = new double[14];
        double[] sampleOffs = new double[14];

        for (boolean sprTry : sprintModes) {
            if (bestClr >= 0.30) break;

            for (int li = 0; li < laneCount; li++) {
                boolean isCorner = laneCorner[li];
                if (isCorner && (!sprTry || bestClr >= 0.05)) break;

                double lx = laneFromX[li];
                double lz = laneFromZ[li];
                float yaw = PhysicsEngine.yawTo(lx, lz, laneToX[li], laneToZ[li]);
                double rad = Math.toRadians(yaw);
                double dirX = -Math.sin(rad);
                double dirZ = Math.cos(rad);

                double front = 0.0;
                for (int st = 1; st <= 26; st++) {
                    double d = st * 0.05;
                    if (cache.isSupported(lx + dirX * d, ay, lz + dirZ * d, params.halfW, params.height)
                            && cache.hasSpace(lx + dirX * d, ay + 0.05, lz + dirZ * d, params.halfW, params.height)) {
                        front = d;
                    } else break;
                }
                double back = 0.0;
                for (int st = 1; st <= 26; st++) {
                    double d = st * 0.05;
                    if (cache.isSupported(lx - dirX * d, ay, lz - dirZ * d, params.halfW, params.height)
                            && cache.hasSpace(lx - dirX * d, ay + 0.05, lz - dirZ * d, params.halfW, params.height)) {
                        back = d;
                    } else break;
                }
                if (front + back < 0.25) continue;

                double safeBack = Math.max(0.0, back - 0.14);
                double span = Math.min(0.42, Math.max(0.08, (front + safeBack) - 0.22));
                int samples = sprTry ? 14 : 5;

                for (int i = 0; i < samples; i++) {
                    double frac = (double) i / Math.max(1, samples - 1);
                    double off = -safeBack + frac * span;
                    sampleOffs[i] = off;
                    double sx = lx + dirX * off;
                    double sz = lz + dirZ * off;
                    if (!cache.isSupported(sx, ay, sz, params.halfW, params.height)) {
                        sampleClrs[i] = -1.0;
                        continue;
                    }
                    WalkLeadResult r = computeBestWalkLead(
                            cache, params, sx, ay, sz, yaw, sprTry, targetBlock, targetCenter, isShort, isCorner
                    );
                    sampleClrs[i] = r.clearance();
                }

                for (int i = 0; i < samples; i++) {
                    double c0 = sampleClrs[i];
                    if (c0 <= 0.02) continue;
                    double cl = (i > 0) ? sampleClrs[i - 1] : c0;
                    double cr = (i < samples - 1) ? sampleClrs[i + 1] : c0;
                    double minNb = Math.min(cl, Math.min(c0, cr));
                    double score = (minNb > 0.015 ? minNb * 260.0 : -30.0) + c0 * 80.0 - (isCorner ? 5.0 : 0.0);
                    if (score > bestScore) {
                        bestScore = score;
                        bestClr = c0;
                        bestSx = lx + dirX * sampleOffs[i];
                        bestSz = lz + dirZ * sampleOffs[i];
                        bestEdgeX = lx + dirX * front;
                        bestEdgeZ = lz + dirZ * front;
                        bestYaw = yaw;
                        bestSprint = sprTry;
                        bestCorner = isCorner;
                    }
                }
            }
        }

        if (bestClr > 0.02) {
            Strategy st = !bestSprint
                    ? Strategy.WALK_HOP
                    : (bestCorner ? Strategy.CORNER_STRAIGHT : Strategy.RUNWAY_PHASE);
            return new JumpPlan(
                    st,
                    new Vec3(bestSx, ay, bestSz),
                    new Vec3(bestEdgeX, ay, bestEdgeZ),
                    bestYaw,
                    bestClr < 0.25 || bestCorner,
                    true,
                    bestSprint,
                    isShort,
                    bestCorner,
                    0, 0,
                    bestClr,
                    true
            );
        }
        return null;
    }

    public EdgeDecision evaluateLiveSprintTick(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            LocalPlayer player,
            BlockPos targetBlock,
            Vec3 targetCenter,
            JumpPlan plan,
            float actualYaw,
            boolean actuallyCanSprint
    ) {
        int tx = targetBlock.getX();
        int ty = targetBlock.getY();
        int tz = targetBlock.getZ();
        boolean spr = plan.useSprint() && actuallyCanSprint;
        boolean isShort = plan.isShortJump();
        boolean isCorner = plan.isCornerLane();

        sRun.setFromPlayer(player);
        PhysicsEngine.stepInPlace(cache, params, sRun, 1, 0, false, spr, false, actualYaw);
        boolean isEdge = !sRun.supportedAfterMove || sRun.hitWall;

        sMain.setFromPlayer(player);
        double clrNow = simJumpClean(cache, params, sMain, actualYaw, spr, tx, ty, tz, targetCenter, isShort, isCorner);

        if (isEdge) {
            if (clrNow > 0.010) {
                return new EdgeDecision(EdgeDecisionType.JUMP_NOW, clrNow, true);
            }
            return new EdgeDecision(EdgeDecisionType.ABORT_SHIFT, clrNow, true);
        }

        if (isShort && !plan.requireMaxEdge() && clrNow > 0.36) {
            return new EdgeDecision(EdgeDecisionType.JUMP_NOW, clrNow, false);
        }

        return new EdgeDecision(EdgeDecisionType.KEEP_MOVING, clrNow, false);
    }

    public AirControl computeCalmAirControl(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            LocalPlayer player,
            BlockPos targetBlock,
            Vec3 targetCenter,
            JumpPlan plan,
            int airTicks
    ) {
        int tx = targetBlock.getX();
        int ty = targetBlock.getY();
        int tz = targetBlock.getZ();

        double px = player.getX();
        double pz = player.getZ();
        float curYaw = player.getYRot();
        boolean isCorner = plan != null && plan.isCornerLane();
        float aimYaw = (isCorner && airTicks <= 8)
                ? plan.takeoffYaw()
                : PhysicsEngine.yawTo(px, pz, targetCenter.x, targetCenter.z);
        double dist = Math.hypot(px - targetCenter.x, pz - targetCenter.z);

        if (plan != null && plan.neoSide() != 0 && airTicks <= plan.neoOutTicks()) {
            return new AirControl(1, 0, true, plan.takeoffYaw(), false, 0.0, "neo-out");
        }

        boolean spr = (plan == null) || plan.useSprint();
        float planYaw = (plan != null) ? plan.takeoffYaw() : aimYaw;

        double clrW = simAirOption(cache, params, player, curYaw, tx, ty, tz, targetCenter, 1, 0, spr, isCorner, planYaw, airTicks);
        if (clrW >= 0.04) {
            if (!isCorner && airTicks >= 3 && dist < 1.35) {
                double clrC = simAirOption(cache, params, player, curYaw, tx, ty, tz, targetCenter, 0, 0, false, false, planYaw, airTicks);
                if (clrC > clrW + 0.12) {
                    return new AirControl(0, 0, false, aimYaw, true, clrC, "air-coast-center");
                }
            }
            return new AirControl(1, 0, spr, aimYaw, true, clrW, "air-W");
        }

        double clrC = simAirOption(cache, params, player, curYaw, tx, ty, tz, targetCenter, 0, 0, false, isCorner, planYaw, airTicks);
        if (clrC >= 0.04 && clrC > clrW) {
            return new AirControl(0, 0, false, aimYaw, true, clrC, "air-coast-anti-overshoot");
        }

        int bestStr = 0;
        double bestClr = clrW;
        double clrL = simAirOption(cache, params, player, curYaw, tx, ty, tz, targetCenter, 1, 1, spr, isCorner, planYaw, airTicks);
        if (clrL > bestClr + 0.02) { bestClr = clrL; bestStr = 1; }
        double clrR = simAirOption(cache, params, player, curYaw, tx, ty, tz, targetCenter, 1, -1, spr, isCorner, planYaw, airTicks);
        if (clrR > bestClr + 0.02) { bestClr = clrR; bestStr = -1; }
        if (bestClr > 0.015) {
            return new AirControl(1, bestStr, spr, aimYaw, true, bestClr, bestStr > 0 ? "air-WA" : "air-WD");
        }

        if (airTicks >= 4 && player.getDeltaMovement().y < 0.0 && dist < 1.25) {
            double clrS = simAirOption(cache, params, player, curYaw, tx, ty, tz, targetCenter, -1, 0, false, false, planYaw, airTicks);
            if (clrS > Math.max(0.05, bestClr + 0.05)) {
                return new AirControl(-1, 0, false, aimYaw, true, clrS, "air-S-save");
            }
        }

        return new AirControl(1, bestStr, spr, aimYaw, bestClr > 0.005, bestClr, "air-fallback");
    }

    private double simAirOption(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            LocalPlayer player,
            float curYaw,
            int tx, int ty, int tz,
            Vec3 targetCenter,
            int fwd, int strafe, boolean sprint,
            boolean isCorner, float planYaw, int airTicks
    ) {
        sAir.setFromPlayer(player);
        PhysicsEngine.stepInPlace(cache, params, sAir, fwd, strafe, false, sprint, false, curYaw);

        for (int t = 1; t <= 16; t++) {
            if (sAir.onGround || sAir.landedThisTick) {
                return cache.getLandingEdgeClearance(sAir.x, sAir.y, sAir.z, params.halfW, tx, ty, tz);
            }
            if (sAir.y < targetCenter.y - 4.0) return -1.0;

            float fy = (isCorner && (airTicks + t) <= 8)
                    ? planYaw
                    : PhysicsEngine.yawTo(sAir.x, sAir.z, targetCenter.x, targetCenter.z);
            int cf = (fwd < 0 && t >= 2) ? 0 : fwd;
            int cs = (t >= 2) ? 0 : strafe;
            PhysicsEngine.stepInPlace(cache, params, sAir, cf, cs, false, sprint && cf > 0, false, fy);
        }
        return -1.0;
    }

    private double simJumpClean(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            PhysicsEngine.SimCursor takeoff,
            float yawDeg,
            boolean sprint,
            int tx, int ty, int tz,
            Vec3 targetCenter,
            boolean isShort,
            boolean isCorner
    ) {
        double bestClr = -1.0;
        int[] holds = isShort ? HOLD_SHORT : HOLD_LONG;

        for (int h = 0; h < holds.length; h++) {
            int holdTicks = holds[h];
            sAir.copyFrom(takeoff);
            PhysicsEngine.stepInPlace(cache, params, sAir, 1, 0, true, sprint, false, yawDeg);

            for (int t = 1; t <= 22; t++) {
                if (sAir.onGround || sAir.landedThisTick) {
                    double clr = cache.getLandingEdgeClearance(sAir.x, sAir.y, sAir.z, params.halfW, tx, ty, tz);
                    if (clr > bestClr) bestClr = clr;
                    break;
                }
                if (sAir.y < targetCenter.y - 4.5) break;

                float aim = isCorner ? yawDeg : PhysicsEngine.yawTo(sAir.x, sAir.z, targetCenter.x, targetCenter.z);
                if (t <= holdTicks) {
                    PhysicsEngine.stepInPlace(cache, params, sAir, 1, 0, false, sprint, false, aim);
                } else {
                    PhysicsEngine.stepInPlace(cache, params, sAir, 0, 0, false, false, false, aim);
                }
            }
            if (bestClr > 0.28) break;
        }
        return bestClr;
    }

    private JumpPlan planNeoJump(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            Vec3 edgePos,
            float directYaw,
            int tx, int ty, int tz,
            Vec3 targetCenter
    ) {
        int[] sides = {-1, 1};
        float[] yawOffsets = {30.0f, 44.0f};
        int[] outTicksList = {3, 4};

        JumpPlan bestNeo = null;
        for (int side : sides) {
            for (float yawOff : yawOffsets) {
                for (int outTicks : outTicksList) {
                    float outYaw = Mth.wrapDegrees(directYaw + side * yawOff);
                    double rad = Math.toRadians(outYaw);
                    sAir.x = edgePos.x; sAir.y = edgePos.y; sAir.z = edgePos.z;
                    sAir.vx = -Math.sin(rad) * 0.135; sAir.vy = 0.0; sAir.vz = Math.cos(rad) * 0.135;
                    sAir.onGround = true;

                    PhysicsEngine.stepInPlace(cache, params, sAir, 1, 0, true, true, false, outYaw);
                    double clr = -1.0;
                    for (int t = 1; t <= 20; t++) {
                        if (sAir.onGround || sAir.landedThisTick) {
                            clr = cache.getLandingEdgeClearance(sAir.x, sAir.y, sAir.z, params.halfW, tx, ty, tz);
                            break;
                        }
                        if (sAir.y < targetCenter.y - 4.0) break;
                        float curYaw = (t <= outTicks) ? outYaw : PhysicsEngine.yawTo(sAir.x, sAir.z, targetCenter.x, targetCenter.z);
                        PhysicsEngine.stepInPlace(cache, params, sAir, 1, 0, false, true, false, curYaw);
                    }

                    if (clr > 0.02 && (bestNeo == null || clr > bestNeo.edgeClearance())) {
                        bestNeo = new JumpPlan(
                                side < 0 ? Strategy.NEO_LEFT : Strategy.NEO_RIGHT,
                                edgePos, edgePos, outYaw,
                                true, false, true, false, false,
                                side, outTicks, clr, true
                        );
                    }
                }
            }
        }
        return bestNeo;
    }

    public static Vec3 findBestEdgeOnPlatform(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            double anchorX, double anchorY, double anchorZ,
            double targetX, double targetZ
    ) {
        float yaw = PhysicsEngine.yawTo(anchorX, anchorZ, targetX, targetZ);
        double rad = Math.toRadians(yaw);
        double dirX = -Math.sin(rad);
        double dirZ = Math.cos(rad);

        double bestStep = 0.0;
        for (double step = 0.05; step <= 1.20; step += 0.05) {
            double nx = anchorX + dirX * step;
            double nz = anchorZ + dirZ * step;
            if (!cache.hasSpace(nx, anchorY + 0.05, nz, params.halfW, params.height)) break;
            if (cache.isSupported(nx, anchorY, nz, params.halfW, params.height)) bestStep = step;
            else break;
        }
        return new Vec3(anchorX + dirX * bestStep, anchorY, anchorZ + dirZ * bestStep);
    }
}
