package com.carpetai.nav;

import carpet.helpers.EntityPlayerActionPack;
import carpet.patches.EntityPlayerMPFake;
import com.carpetai.bot.FakePlayerController;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.ScaffoldingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Lightweight server-side 3D grid A* pathfinder and tick-by-tick movement driver
 * built on top of Carpet's {@link EntityPlayerActionPack}.
 */
public final class SimpleNavigator {
    private static final int MAX_PATH_NODES = 1200;
    private static final int[][] CARDINALS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private SimpleNavigator() {}

    public static List<BlockPos> findPath(ServerLevel level, BlockPos start, BlockPos goal, int toleranceBlocks) {
        if (start.distManhattan(goal) <= toleranceBlocks) {
            return List.of(start);
        }

        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(n -> n.f));
        Map<BlockPos, Double> gScore = new HashMap<>();
        Map<BlockPos, BlockPos> cameFrom = new HashMap<>();
        Set<BlockPos> closed = new HashSet<>();

        gScore.put(start, 0.0);
        open.add(new Node(start, 0.0, heuristic(start, goal)));

        int expanded = 0;
        BlockPos bestNode = start;
        double bestDist = heuristic(start, goal);

        while (!open.isEmpty() && expanded < MAX_PATH_NODES) {
            Node current = open.poll();
            if (closed.contains(current.pos)) {
                continue;
            }
            closed.add(current.pos);
            expanded++;

            double distToGoal = current.pos.distSqr(goal);
            if (current.pos.distManhattan(goal) <= toleranceBlocks || distToGoal <= (double) toleranceBlocks * toleranceBlocks) {
                return reconstruct(cameFrom, current.pos);
            }
            double h = heuristic(current.pos, goal);
            if (h < bestDist) {
                bestDist = h;
                bestNode = current.pos;
            }

            for (BlockPos next : neighbors(level, current.pos)) {
                if (closed.contains(next)) {
                    continue;
                }
                double tentativeG = current.g + transitionCost(level, current.pos, next);
                if (tentativeG < gScore.getOrDefault(next, Double.POSITIVE_INFINITY)) {
                    cameFrom.put(next, current.pos);
                    gScore.put(next, tentativeG);
                    open.add(new Node(next, tentativeG, tentativeG + heuristic(next, goal)));
                }
            }
        }

        // If goal wasn't reached within budget, return partial path if it meaningfully progressed
        if (!bestNode.equals(start) && bestDist < heuristic(start, goal) - 1.0) {
            return reconstruct(cameFrom, bestNode);
        }
        return null;
    }

    private static List<BlockPos> neighbors(ServerLevel level, BlockPos pos) {
        List<BlockPos> out = new ArrayList<>(48);
        if (isClimbable(level, pos) || isScaffolding(level, pos)) {
            for (BlockPos vertical : new BlockPos[]{pos.above(), pos.below()}) {
                if ((isClimbable(level, vertical) || isScaffolding(level, vertical)) && isPassable(level, vertical.above())) out.add(vertical);
            }
        }
        for (int[] dir : CARDINALS) {
            int nx = pos.getX() + dir[0];
            int nz = pos.getZ() + dir[1];
            int ny = pos.getY();

            // 1. Same level
            BlockPos flat = new BlockPos(nx, ny, nz);
            if (isStandable(level, flat)) {
                out.add(flat);
                continue;
            }
            // 2. Step up +1 (must have headroom above current pos)
            BlockPos up = new BlockPos(nx, ny + 1, nz);
            if (isPassable(level, pos.above(2)) && isStandable(level, up)) {
                out.add(up);
                continue;
            }
            // 3. Step down one block.
            if (isPassable(level, flat) && isPassable(level, flat.above())) {
                BlockPos down = new BlockPos(nx, ny - 1, nz);
                if (isStandable(level, down)) out.add(down);
            }
        }
        // Water cells are navigable volumes: permit vertical swimming through water.
        if (isWater(level,pos)) {
            for (BlockPos vertical : new BlockPos[]{pos.above(),pos.below()})
                if (isWater(level,vertical) && isStandable(level,vertical)) out.add(vertical);
        }
        // All eight neighboring cells: flat/down are walked, upward steps are jumped.
        for(int dx:new int[]{-1,1})for(int dz:new int[]{-1,1}){
            BlockPos sideX=pos.offset(dx,0,0),sideZ=pos.offset(0,0,dz);
            if(!isPassable(level,sideX)||!isPassable(level,sideX.above())||!isPassable(level,sideZ)||!isPassable(level,sideZ.above()))continue;
            for(int dy=-1;dy<=1;dy++){
                BlockPos diagonal=pos.offset(dx,dy,dz);
                if(dy==1&&!isPassable(level,pos.above(2)))continue;
                if(isStandable(level,diagonal))out.add(diagonal);
            }
        }
        // Jump gaps whose 3D Euclidean distance is approximately 2 or 3 blocks.
        for(int dx=-3;dx<=3;dx++)for(int dz=-3;dz<=3;dz++){
            for(int dy=-1;dy<=1;dy++){
                double distance=Math.sqrt(dx*dx+dy*dy+dz*dz);
                boolean twoBlockGap=Math.abs(distance-2.0)<=0.3;
                boolean threeBlockGap=Math.abs(distance-3.0)<=0.3;
                if(!twoBlockGap&&!threeBlockGap)continue;
                BlockPos landing=pos.offset(dx,dy,dz);
                if(isStandable(level,landing)&&jumpCorridorClear(level,pos,landing))out.add(landing);
            }
        }
        return out;
    }

    /** Check a three-block-high swept corridor around the line between takeoff and landing. */
    private static boolean jumpCorridorClear(ServerLevel level,BlockPos from,BlockPos to){
        double dx=to.getX()-from.getX(),dy=to.getY()-from.getY(),dz=to.getZ()-from.getZ();
        double horizontal=Math.sqrt(dx*dx+dz*dz);
        int samples=Math.max(2,(int)Math.ceil(horizontal*4));
        for(int i=1;i<samples;i++){
            double t=(double)i/samples;
            double x=from.getX()+0.5+dx*t,y=from.getY()+dy*t,z=from.getZ()+0.5+dz*t;
            int minX=(int)Math.floor(x-0.5),maxX=(int)Math.floor(x+0.5);
            int minZ=(int)Math.floor(z-0.5),maxZ=(int)Math.floor(z+0.5);
            int baseY=(int)Math.floor(y);
            for(int cx=minX;cx<=maxX;cx++)for(int cz=minZ;cz<=maxZ;cz++)for(int cy=baseY;cy<baseY+3;cy++)
                if(!isPassable(level,new BlockPos(cx,cy,cz)))return false;
        }
        return true;
    }

    private static boolean isWater(ServerLevel level,BlockPos pos){return level.hasChunkAt(pos)&&level.getBlockState(pos).is(Blocks.WATER);}
    private static boolean isClimbable(ServerLevel level, BlockPos pos) {
        if (!level.hasChunkAt(pos)) return false;
        BlockState state = level.getBlockState(pos);
        return state.is(Blocks.LADDER) || state.is(Blocks.WEEPING_VINES) || state.is(Blocks.WEEPING_VINES_PLANT)
                || state.is(Blocks.TWISTING_VINES) || state.is(Blocks.TWISTING_VINES_PLANT);
    }
    private static boolean isScaffolding(ServerLevel level, BlockPos pos) {
        return level.hasChunkAt(pos) && level.getBlockState(pos).getBlock() instanceof ScaffoldingBlock;
    }
    private static double transitionCost(ServerLevel level, BlockPos from, BlockPos to){
        int dx=Math.abs(from.getX()-to.getX()),dy=Math.abs(from.getY()-to.getY()),dz=Math.abs(from.getZ()-to.getZ());
        double cost = dx==1&&dz==1&&dy==1 ? 1.6 : Math.sqrt(from.distSqr(to));
        boolean waterEdge = isWater(level, from) || isWater(level, to);
        if (waterEdge) cost *= 1.5;
        boolean jumpEdge = Math.abs(from.getY() - to.getY()) > 0
                || Math.sqrt(Math.pow(from.getX() - to.getX(), 2) + Math.pow(from.getZ() - to.getZ(), 2)) > 1.5;
        if (jumpEdge && !waterEdge) cost *= 1.2;
        if (isPartialBlock(level, from) || isPartialBlock(level, to)) cost *= 1.1;
        return cost;
    }

    private static boolean isPartialBlock(ServerLevel level, BlockPos pos) {
        if (!level.hasChunkAt(pos)) return false;
        VoxelShape shape = level.getBlockState(pos).getCollisionShape(level, pos);
        return !shape.isEmpty() && (shape.max(Direction.Axis.Y) - shape.min(Direction.Axis.Y) < 1.0
                || shape.max(Direction.Axis.X) - shape.min(Direction.Axis.X) < 1.0
                || shape.max(Direction.Axis.Z) - shape.min(Direction.Axis.Z) < 1.0);
    }

    public static boolean isStandable(ServerLevel level, BlockPos pos) {
        if (!level.hasChunkAt(pos)) {
            return false;
        }
        if (isClimbable(level, pos) || isScaffolding(level, pos)) {
            return isPassable(level, pos.above()) && !isHazard(level.getBlockState(pos));
        }
        // Treat the water surface as a walkable block when the cell above is clear.
        if (isWater(level, pos) && !isWater(level, pos.above()) && isPassable(level, pos.above())) {
            return isPassable(level, pos) && !isHazard(level.getBlockState(pos));
        }
        BlockPos below = pos.below();
        BlockState ground = level.getBlockState(below);
        if (isHazard(ground) || !ground.blocksMotion()) {
            // Allow standing in shallow water
            if (!level.getBlockState(pos).is(Blocks.WATER) && !ground.is(Blocks.WATER)) {
                return false;
            }
        }
        return isPassable(level, pos) && isPassable(level, pos.above()) && !isHazard(level.getBlockState(pos));
    }

    private static boolean isPassable(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) {
            return true;
        }
        if (isHazard(state)) {
            return false;
        }
        if (state.getBlock() instanceof DoorBlock || state.getBlock() instanceof FenceGateBlock) {
            return true;
        }
        if (state.getBlock() instanceof ScaffoldingBlock || state.is(Blocks.LADDER) || state.is(Blocks.WEEPING_VINES)
                || state.is(Blocks.WEEPING_VINES_PLANT) || state.is(Blocks.TWISTING_VINES) || state.is(Blocks.TWISTING_VINES_PLANT)) return true;
        return !state.blocksMotion() || state.is(BlockTags.REPLACEABLE);
    }

    public static boolean isHazard(BlockState state) {
        return state.is(Blocks.LAVA) || state.is(Blocks.FIRE) || state.is(Blocks.SOUL_FIRE)
                || state.is(Blocks.CACTUS) || state.is(Blocks.MAGMA_BLOCK) || state.is(Blocks.SWEET_BERRY_BUSH);
    }

    private static double heuristic(BlockPos a, BlockPos b) {
        return Math.sqrt(a.distSqr(b));
    }

    private static List<BlockPos> reconstruct(Map<BlockPos, BlockPos> cameFrom, BlockPos end) {
        List<BlockPos> path = new ArrayList<>();
        BlockPos cur = end;
        while (cur != null) {
            path.add(cur);
            cur = cameFrom.get(cur);
        }
        Collections.reverse(path);
        return path;
    }

    private record Node(BlockPos pos, double g, double f) {}

    /**
     * Stateful tick driver for following a path toward a goal position.
     */
    public static final class NavSession {
        private final BlockPos goal;
        private final int toleranceBlocks;
        private final boolean sprint;
        private List<BlockPos> path;
        private int pathIndex;
        private int stuckTicks;
        private BlockPos stuckOrigin;
        private int repaths;
        private boolean wasSprinting;
        private int walkTransitionPauseTicks;
        private boolean wasInWater;

        public NavSession(BlockPos goal, int toleranceBlocks, boolean sprint) {
            this.goal = goal;
            this.toleranceBlocks = Math.max(1, toleranceBlocks);
            this.sprint = sprint;
        }

        public enum Result { RUNNING, ARRIVED, FAILED }

        public Result tick(EntityPlayerMPFake bot) {
            ServerLevel level = bot.level();
            boolean inWater = bot.isInWater();
            if (wasInWater && !inWater) {
                path = null;
                pathIndex = 0;
            }
            wasInWater = inWater;
            if (bot.blockPosition().distSqr(goal) <= (double) toleranceBlocks * toleranceBlocks) {
                FakePlayerController.actionPack(bot).stopMovement();
                return Result.ARRIVED;
            }

            if (path == null || pathIndex >= path.size()) {
                path = findPath(level, bot.blockPosition(), goal, toleranceBlocks);
                pathIndex = 0;
                if (path == null || path.isEmpty()) {
                    FakePlayerController.actionPack(bot).stopMovement();
                    return Result.FAILED;
                }
            }

            // Advance waypoint index when close horizontally
            while (pathIndex < path.size()) {
                BlockPos wp = path.get(pathIndex);
                double dx = (wp.getX() + 0.5) - bot.getX();
                double dz = (wp.getZ() + 0.5) - bot.getZ();
                double dy = Math.abs(wp.getY() - bot.getY());
                if (dx * dx + dz * dz < 0.45 && dy < 1.3) {
                    pathIndex++;
                } else {
                    break;
                }
            }
            if (pathIndex >= path.size()) {
                if (bot.blockPosition().distSqr(goal) <= (double) (toleranceBlocks + 1) * (toleranceBlocks + 1)) {
                    FakePlayerController.actionPack(bot).stopMovement();
                    return Result.ARRIVED;
                }
                if (repaths++ > 3) {
                    FakePlayerController.actionPack(bot).stopMovement();
                    return Result.FAILED;
                }
                path = null;
                return Result.RUNNING;
            }

            BlockPos targetWp = path.get(pathIndex);
            openDoorIfBlocking(bot, level, targetWp);

            EntityPlayerActionPack ap = FakePlayerController.actionPack(bot);
            ap.lookAt(new Vec3(targetWp.getX() + 0.5, bot.getEyeY(), targetWp.getZ() + 0.5));
            ap.setForward(1.0F);
            int dx=targetWp.getX()-bot.blockPosition().getX(),dy=targetWp.getY()-bot.blockPosition().getY(),dz=targetWp.getZ()-bot.blockPosition().getZ();
            double horizontalWaypointDistance=Math.sqrt(dx*dx+dz*dz);
            boolean jumpLink = (dy == 0 && horizontalWaypointDistance >= 1.5)
                    || (dy == 1 && horizontalWaypointDistance >= 0.5)
                    || (dy == -1 && horizontalWaypointDistance >= 1.5);
            boolean runJump = (dy == 0 && horizontalWaypointDistance >= 2.5)
                    || (dy == 1 && horizontalWaypointDistance >= 1.5);
            boolean shouldSprint=(sprint||runJump)&&bot.getFoodData().getFoodLevel()>6;
            if(wasSprinting&&!shouldSprint&&walkTransitionPauseTicks==0){
                wasSprinting=false;walkTransitionPauseTicks=3;ap.stopMovement();return Result.RUNNING;
            }
            if(walkTransitionPauseTicks>0){walkTransitionPauseTicks--;ap.stopMovement();return Result.RUNNING;}
            wasSprinting=shouldSprint;
            ap.setSprinting(shouldSprint);

            boolean onWaterSurface = isWater(level, bot.blockPosition())
                    && !isWater(level, bot.blockPosition().above());
            boolean currentScaffold = isScaffolding(level, bot.blockPosition());
            boolean targetScaffold = isScaffolding(level, targetWp);
            boolean narrowOrSlipperyLanding = isNarrowOrSlipperyLanding(level, targetWp);
            ap.setSneaking(narrowOrSlipperyLanding);
            if (currentScaffold && targetScaffold && dy < 0) {
                ap.stopMovement();
                ap.setSneaking(true);
            } else if (bot.isInWater() || onWaterSurface) {
                ap.start(EntityPlayerActionPack.ActionType.JUMP, EntityPlayerActionPack.Action.continuous());
            } else if (jumpLink || dy>0) {
                ap.setSneaking(false);
                if(bot.onGround())ap.start(EntityPlayerActionPack.ActionType.JUMP, EntityPlayerActionPack.Action.once());
            } else {
                ap.setSneaking(false);
            }

            BlockPos currentBlock=bot.blockPosition();
            if(stuckOrigin==null)stuckOrigin=currentBlock;
            if(Math.abs(currentBlock.getX()-stuckOrigin.getX())<=1&&Math.abs(currentBlock.getY()-stuckOrigin.getY())<=1&&Math.abs(currentBlock.getZ()-stuckOrigin.getZ())<=1){
                stuckTicks++;
                if (stuckTicks > 100) {
                    stuckTicks = 0;
                    stuckOrigin=currentBlock;
                    if (repaths++ > 3) {
                        ap.stopMovement();
                        return Result.FAILED;
                    }
                    path = null;
                }
            } else {
                stuckTicks = 0;
                stuckOrigin=currentBlock;
            }
            return Result.RUNNING;
        }

        private static boolean isNarrowOrSlipperyLanding(ServerLevel level, BlockPos pos) {
            if (!level.hasChunkAt(pos)) return false;
            BlockState ground = level.getBlockState(pos.below());
            return ground.is(Blocks.ICE) || ground.is(Blocks.PACKED_ICE) || ground.is(Blocks.BLUE_ICE)
                    || ground.is(Blocks.FROSTED_ICE) || ground.getCollisionShape(level, pos.below()).max(Direction.Axis.X) < 1.0
                    || ground.getCollisionShape(level, pos.below()).max(Direction.Axis.Z) < 1.0;
        }

        private static void openDoorIfBlocking(EntityPlayerMPFake bot, ServerLevel level, BlockPos wp) {
            for (BlockPos check : new BlockPos[]{wp, wp.above()}) {
                BlockState state = level.getBlockState(check);
                if (state.getBlock() instanceof DoorBlock door && !door.isOpen(state)) {
                    BlockHitResult hit = new BlockHitResult(check.getCenter(), Direction.NORTH, check, false);
                    bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
                } else if (state.getBlock() instanceof FenceGateBlock && state.hasProperty(FenceGateBlock.OPEN)
                        && !state.getValue(FenceGateBlock.OPEN)) {
                    BlockHitResult hit = new BlockHitResult(check.getCenter(), Direction.NORTH, check, false);
                    bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
                }
            }
        }
    }
}
