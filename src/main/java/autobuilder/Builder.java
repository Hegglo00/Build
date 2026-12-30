package autobuilder;

import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.schematic.placement.SubRegionPlacement;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.FenceGateBlock;
import net.minecraft.block.TrapdoorBlock;
import net.minecraft.block.ChestBlock;
import net.minecraft.block.ComparatorBlock;
import net.minecraft.block.RepeaterBlock;
import net.minecraft.block.enums.BedPart;
import net.minecraft.block.enums.ChestType;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.block.enums.SlabType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.AbstractSignEditScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.state.property.Properties;
import net.minecraft.state.property.Property;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.World;

import java.util.*;

class Builder {
    enum Speed {
        SLOW(16, 12), MEDIUM(6, 30), ULTRA(2, 360);
        final int delay; final float turn;
        Speed(int delay, float turn) { this.delay = delay; this.turn = turn; }
    }
    static Speed speed = Speed.MEDIUM;
    // straight directions first; the rest are only needed for signs and banners
    private static final float[] YAWS = {0, 90, 180, 270, 22.5f, 45, 67.5f, 112.5f, 135, 157.5f,
            202.5f, 225, 247.5f, 292.5f, 315, 337.5f};

    private static final Set<String> DIRECTIONAL = Set.of("facing", "orientation", "attachment", "axis", "half", "face", "rotation", "type", "hinge");
    private record Aim(BlockHitResult hit, float yaw, float pitch) {}

    boolean running;
    private final Set<List<BlockPos>> skipped = new HashSet<>(); // (block, standing spot) pairs that failed
    private String problem = "";
    private final Set<BlockPos> helpers = new LinkedHashSet<>(); // our own temporary blocks
    private boolean climbing, eating;
    private int penalty, placedCount, climbTo;
    private final Map<BlockPos, Integer> usedBases = new HashMap<>(); // blocks placed when we last climbed there
    private final Map<BlockPos, Integer> redos = new HashMap<>();
    Auction auction;
    private static final double MAX_HELPER_PRICE = 20_000; // per stack
    private int bought;
    private final Map<List<BlockPos>, Integer> usedBridges = new HashMap<>();
    private BlockPos bridgeAt; // cell we are bridging from
    private Direction bridgeDir;
    private int bridgeLeft;
    private int settled; // ticks we have held the aim, so the server has our head angle
    private Vec3d faceAt; // block just placed, to keep it on screen
    private BlockPos redo; // placed facing the wrong way, break and place again
    private boolean smooth; // gradual head turns: singleplayer and other servers, not DonutSMP
    private boolean sent; // a placement was sent and has not been checked yet
    private BlockState pretendState;
    private final Map<BlockPos, Integer> clicks = new HashMap<>();
    private final Set<List<BlockPos>> badMoves = new HashSet<>(); // (from, to) steps that did not work
    private Vec3d lastPos = Vec3d.ZERO;
    private int still;
    private BlockPos pretend; // treated as solid while testing what a placement would block
    private BlockPos target;
    private Aim aim;
    private List<BlockPos> path = new ArrayList<>(); // places to stand, one block apart
    private int step, wait, stuck;

    void start(MinecraftClient mc) {
        var server = mc.getCurrentServerEntry();
        smooth = server == null || !server.address.toLowerCase().contains("donutsmp");
        running = true; target = null; aim = null; wait = 0; sent = false; climbing = false; penalty = 0; settled = 0; bought = 0; bridgeLeft = 0; usedBridges.clear(); faceAt = null; redo = null; usedBases.clear(); redos.clear(); skipped.clear(); clicks.clear(); badMoves.clear();
        AutoBuilder.say(mc, "Building started");
        StringJoiner missing = new StringJoiner(", ");
        Materials.read().forEach((item, total) -> {
            int need = Materials.missing(item, total);
            if (need > 0) missing.add(need + " " + item.getName().getString());
        });
        if (missing.length() > 0) AutoBuilder.say(mc, "Not in inventory (may include already placed): " + missing);
    }

    void stop(MinecraftClient mc, String why) {
        if (!running) return;
        running = false;
        keys(mc, false, false, false);
        mc.options.sneakKey.setPressed(false);
        mc.options.useKey.setPressed(false);
        eating = false;
        if (why != null) AutoBuilder.say(mc, why);
    }

    private void keys(MinecraftClient mc, boolean forward, boolean back, boolean jump) {
        mc.options.forwardKey.setPressed(forward);
        mc.options.backKey.setPressed(back);
        mc.options.jumpKey.setPressed(jump);
    }

    void tick(MinecraftClient mc) {
        World schematic = SchematicWorldHandler.getSchematicWorld();
        if (schematic == null) { stop(mc, "No schematic loaded"); return; }
        if (mc.currentScreen instanceof AbstractSignEditScreen) { mc.currentScreen.close(); return; }
        if (mc.currentScreen != null) { keys(mc, false, false, false); return; }
        ClientPlayerEntity p = mc.player;
        if (wait > 0) {
            wait--;
            if (faceAt != null) turn(p, yawTo(p, faceAt), pitchTo(p, faceAt));
            return;
        }
        faceAt = null;

        if (sent) { check(mc, schematic); return; }
        if (eat(mc, p)) return;
        if (redo != null) {
            if (mc.world.getBlockState(redo).isReplaceable()) redo = null;
            else { breakBlock(mc, p, redo); return; }
        }

        if (target == null && step < path.size() && !helpers.isEmpty()) { walk(mc, p); return; }
        if (target == null || !needed(mc, schematic, target)) {
            aim = null;
            climbing = false;
            bridgeLeft = 0;
            if (supply(mc, schematic)) return;
            if (!plan(mc, schematic, true)) {
                BlockPos under = p.getBlockPos().down();
                if (helpers.contains(under) && safeToDig(mc, under)) { dig(mc, p, under); return; } // done up here
                for (BlockPos helper : helpers) {
                    if (!helper.equals(under) && p.getEyePos().distanceTo(Vec3d.ofCenter(helper)) < 4.5
                            && safeToDig(mc, helper)) { dig(mc, p, helper); return; }
                }
                if (helperSlot(p) < 0 && restock(mc, schematic)) return;
                if (!planClimb(mc, schematic) && !planBridge(mc, schematic) && !plan(mc, schematic, false) && !planCleanup(mc)) {
                    stop(mc, helpers.isEmpty() ? problem : problem + " (" + helpers.size() + " helper blocks I can't reach)");
                    return;
                }
                if (target == null) return;
            }
        }
        if (step < path.size()) { walk(mc, p); return; }

        if (bridgeLeft > 0) { bridge(mc, p, schematic); return; }
        if (climbing) {
            if (p.getBlockPos().getY() < climbTo) { climb(mc, p, schematic); return; }
            climbing = false;
            target = null; // look around from up here
            return;
        }
        keys(mc, false, false, false);
        if (needsClicks(schematic.getBlockState(target), mc.world.getBlockState(target))) {
            adjust(mc, p);
            return;
        }
        // sneaking lets us click chests and hoppers without opening them
        mc.options.sneakKey.setPressed(true);
        BlockState wanted = schematic.getBlockState(target);
        if (++stuck > 40 || p.getEyePos().distanceTo(Vec3d.ofCenter(target)) > 4.5) { skip(); return; }

        int slot = find(p, wanted.getBlock().asItem());
        if (slot < 0) { skip(); return; }
        if (slot > 8) {
            mc.interactionManager.clickSlot(p.playerScreenHandler.syncId, slot, 8, SlotActionType.SWAP, p);
            wait = speed.delay;
            return;
        }
        p.getInventory().setSelectedSlot(slot);
        if (!p.isSneaking()) return;

        if (aim == null) { // turn first, place a couple of ticks later so the server sees the rotation
            aim = solve(mc, schematic, target, wanted);
            if (aim == null) skip(); // can't be placed from here, do another block first
            return;
        }
        if (!turn(p, aim.yaw(), aim.pitch())) { settled = 0; return; }
        boolean directional = wanted.getProperties().stream().anyMatch(prop -> DIRECTIONAL.contains(prop.getName()));
        if (directional && ++settled < 3) return;
        settled = 0;
        if (!halfSlab(wanted, mc.world.getBlockState(target))) { // last check with the angle we really have
            var context = new ItemPlacementContext(p, Hand.MAIN_HAND, p.getMainHandStack(), aim.hit());
            BlockState result = wanted.getBlock().getPlacementState(context);
            if (result == null || !matches(schematic, mc, target, wanted, result)) { aim = null; return; }
        }
        p.networkHandler.sendPacket(new PlayerMoveC2SPacket.LookAndOnGround(
                aim.yaw(), aim.pitch(), p.isOnGround(), p.horizontalCollision));
        mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, aim.hit());
        p.swingHand(Hand.MAIN_HAND);
        aim = null;
        sent = true;
        faceAt = Vec3d.ofCenter(target);
        wait = speed.delay + penalty; // give the server time to accept or reject it
    }

    /** Did the block really appear? If not, don't try the same thing again. */
    private void check(MinecraftClient mc, World schematic) {
        sent = false;
        BlockState want = schematic.getBlockState(target), have = mc.world.getBlockState(target);
        if (have.isOf(want.getBlock()) && halfSlab(want, have)) { target = null; return; } // second half next
        if (have.isOf(want.getBlock()) && !halfSlab(want, have)) {
            if (!matches(schematic, mc, target, want, have) && redos.merge(target, 1, Integer::sum) <= 3) {
                AutoBuilder.say(mc, want.getBlock().getName().getString() + " faced the wrong way, redoing it");
                redo = target;
                target = null;
                return;
            }
            placedCount++;
            penalty = Math.max(0, penalty - 1);
            BlockPos placed = target;
            // only blocks next to this one can have become possible, so only retry those
            skipped.removeIf(failed -> failed.get(0).getManhattanDistance(placed) <= 2);
            target = null;
        } else {
            penalty = Math.min(30, penalty + 5); // server refused: slow down
            AutoBuilder.say(mc, want.getBlock().getName().getString() + " at " + target.toShortString()
                    + " did not place, doing something else");
            skip();
        }
    }

    /** Right-click a placed repeater (delay) or comparator (mode) until it matches. */
    private void adjust(MinecraftClient mc, ClientPlayerEntity p) {
        mc.options.sneakKey.setPressed(false);
        if (++stuck > 40) { skip(); return; }
        if (p.isSneaking()) return;
        // redstone power can hold a block open or shut, so don't click forever
        if (clicks.getOrDefault(target, 0) >= 8) { skip(); return; }
        Vec3d point = Vec3d.ofBottomCenter(target).add(0, 0.125, 0);
        if (p.getEyePos().distanceTo(point) > 4.5) { skip(); return; }
        look(p, yawTo(p, point), 45);
        mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, new BlockHitResult(point, Direction.UP, target, false));
        p.swingHand(Hand.MAIN_HAND);
        clicks.merge(target, 1, Integer::sum);
        stuck = 0;
        wait = 8; // let the server update before checking again
    }

    private static boolean handOpenable(BlockState state) {
        var block = state.getBlock();
        if (block == Blocks.IRON_DOOR || block == Blocks.IRON_TRAPDOOR) return false;
        return block instanceof TrapdoorBlock || block instanceof DoorBlock || block instanceof FenceGateBlock;
    }

    private boolean needsClicks(BlockState want, BlockState have) {
        if (!have.isOf(want.getBlock())) return false;
        for (Property<?> prop : want.getProperties()) {
            String name = prop.getName();
            if ((name.equals("delay") && want.getBlock() instanceof RepeaterBlock
                    || name.equals("mode") && want.getBlock() instanceof ComparatorBlock
                    || name.equals("open") && handOpenable(want))
                    && !want.get(prop).equals(have.get(prop))) return true;
        }
        return false;
    }

    private void skip() {
        step = path.size();
        bridgeLeft = 0;
        if (target == null) return;
        skipped.add(List.of(target, path.get(path.size() - 1))); // try the same block from another spot
        target = null;
        aim = null;
    }

    /** Next block to place. Strict keeps to the lowest layer and the one above it. */
    private boolean plan(MinecraftClient mc, World schematic, boolean strict) {
        BlockPos start = feet(mc);
        pretend = null;
        Map<BlockPos, BlockPos> from = reach(mc, start);
        List<BlockPos> targets = remaining(mc, schematic);
        if (targets.isEmpty()) { problem = "Finished, nothing left to place"; return false; }
        targets.sort(Comparator.<BlockPos>comparingInt(BlockPos::getY).thenComparingDouble(t -> t.getSquaredDistance(start)));
        problem = explain(mc, schematic, targets, from);

        List<BlockPos> ready = new ArrayList<>(targets);
        ready.removeIf(t -> !ready(mc, schematic, t));
        if (ready.isEmpty()) return false;
        int top = strict ? ready.get(0).getY() + 1 : Integer.MAX_VALUE;
        List<BlockPos> reachable = new ArrayList<>(targets);
        reachable.removeIf(t -> spotFor(t, from.keySet()) == null);

        // first everything we can do without moving, then walk
        BlockPos fallback = null, fallbackSpot = null;
        int tested = 0;
        for (boolean here : new boolean[]{true, false}) {
            for (BlockPos t : ready) {
                if (t.getY() > top) break;
                BlockPos spot = here
                        ? (inReach(start, t) && !skipped.contains(List.of(t, start)) ? start : null)
                        : spotFor(t, from.keySet());
                if (spot == null) continue;
                if (fallback == null) { fallback = t; fallbackSpot = spot; }
                if (++tested > 40) break;
                if (blocksOthers(mc, schematic, t, spot, reachable)) continue;
                go(t, spot, start, from);
                return true;
            }
        }
        if (fallback == null || strict) return false; // try helper blocks before blocking anything
        go(fallback, fallbackSpot, start, from);
        return true;
    }

    private static BlockPos feet(MinecraftClient mc) {
        return BlockPos.ofFloored(mc.player.getX(), mc.player.getY() + 0.5, mc.player.getZ());
    }

    private List<BlockPos> remaining(MinecraftClient mc, World schematic) {
        List<BlockPos> out = new ArrayList<>();
        for (var placement : DataManager.getSchematicPlacementManager().getAllSchematicsPlacements()) {
            if (!placement.isEnabled()) continue;
            for (var box : placement.getSubRegionBoxes(SubRegionPlacement.RequiredEnabled.PLACEMENT_ENABLED).values())
                for (BlockPos pos : BlockPos.iterate(box.getPos1(), box.getPos2()))
                    if (needed(mc, schematic, pos)) out.add(pos.toImmutable());
        }
        return out;
    }

    private boolean ready(MinecraftClient mc, World schematic, BlockPos t) {
        return supported(mc, t) && (needsClicks(schematic.getBlockState(t), mc.world.getBlockState(t))
                || find(mc.player, schematic.getBlockState(t).getBlock().asItem()) >= 0);
    }

    /** Walk to any leftover helper block and remove it. */
    private boolean planCleanup(MinecraftClient mc) {
        BlockPos start = feet(mc);
        Map<BlockPos, BlockPos> from = reach(mc, start);
        List<BlockPos> newestFirst = new ArrayList<>(helpers);
        Collections.reverse(newestFirst);
        for (BlockPos helper : newestFirst) {
            for (BlockPos spot : from.keySet()) {
                if (spot.down().equals(helper) && !safeDrop(mc, helper)) continue;
                if (Vec3d.ofBottomCenter(spot).add(0, 1.27, 0).distanceTo(Vec3d.ofCenter(helper)) > 4) continue;
                go(helper, spot, start, from);
                if (step < path.size()) walk(mc, mc.player);
                target = null; // only walking there; it is dug on a later tick
                return true;
            }
        }
        return false;
    }

    private void go(BlockPos t, BlockPos spot, BlockPos start, Map<BlockPos, BlockPos> from) {
        path = new ArrayList<>();
        for (BlockPos at = spot; !at.equals(start); at = from.get(at)) path.add(at);
        path.add(start);
        Collections.reverse(path);
        target = t;
        step = 0;
        stuck = 0;
        if (spot.equals(start)) step = path.size(); // already there, don't shuffle around
    }

    /** Nearest spot, preferably level with the block, that it can be placed from. */
    private BlockPos spotFor(BlockPos t, Set<BlockPos> spots) {
        if (skipped.stream().filter(failed -> failed.get(0).equals(t)).count() >= 4) return null;
        BlockPos best = null;
        for (BlockPos spot : spots) {
            if (!inReach(spot, t) || skipped.contains(List.of(t, spot))) continue;
            if (best == null || Math.abs(spot.getY() - t.getY()) < Math.abs(best.getY() - t.getY())) best = spot;
            if (best.getY() == t.getY()) break;
        }
        return best;
    }

    private static boolean inReach(BlockPos spot, BlockPos t) {
        return !spot.equals(t) && !spot.up().equals(t)
                && Vec3d.ofBottomCenter(spot).add(0, 1.27, 0).distanceTo(Vec3d.ofCenter(t)) <= 3.8;
    }

    /** Would filling this block leave another one with nowhere to place it from? */
    private boolean blocksOthers(MinecraftClient mc, World schematic, BlockPos t, BlockPos spot, List<BlockPos> others) {
        if (schematic.getBlockState(t).getCollisionShape(schematic, t).isEmpty()) return false;
        pretend = t;
        pretendState = schematic.getBlockState(t);
        Set<BlockPos> after = reach(mc, spot).keySet();
        pretend = null;
        if (after.size() < 12 && reach(mc, spot).size() >= 12) return true; // would box us in
        for (BlockPos other : others) {
            if (!other.equals(t) && spotFor(other, after) == null) return true;
        }
        return false;
    }

    /** Every spot we can walk or jump to, judged by the real collision heights. */
    private Map<BlockPos, BlockPos> reach(MinecraftClient mc, BlockPos start) {
        Map<BlockPos, BlockPos> from = new LinkedHashMap<>();
        Deque<BlockPos> queue = new ArrayDeque<>(List.of(start));
        from.put(start, start);
        while (!queue.isEmpty() && from.size() < 3000) {
            BlockPos here = queue.poll();
            double height = surface(mc, here);
            if (Double.isNaN(height)) height = mc.player.getY();
            for (Direction d : Direction.Type.HORIZONTAL) {
                for (int dy = 1; dy >= -3; dy--) {
                    BlockPos next = here.offset(d).up(dy);
                    double to = surface(mc, next);
                    if (Double.isNaN(to)) continue;
                    double rise = to - height;
                    if (rise > 1.25 || rise < -3.2 || badMoves.contains(List.of(here, next))) continue;
                    if (rise > 0.6 && !open(mc, here.up(2))) continue; // no room to jump
                    if (dy < 0 && !open(mc, here.offset(d).up())) continue;
                    if (from.putIfAbsent(next, here) == null) queue.add(next);
                    break;
                }
            }
        }
        return from;
    }

    /** The real reason the first remaining block is stuck. */
    private String explain(MinecraftClient mc, World schematic, List<BlockPos> targets, Map<BlockPos, BlockPos> from) {
        BlockPos t = targets.get(0);
        BlockState want = schematic.getBlockState(t);
        String why;
        if (!needsClicks(want, mc.world.getBlockState(t)) && find(mc.player, want.getBlock().asItem()) < 0) why = "you are out of it";
        else if (!supported(mc, t)) why = "nothing next to it to place against";
        else if (from.keySet().stream().noneMatch(spot -> inReach(spot, t))) why = "no spot to stand within reach";
        else why = "tried every spot, could not place or turn it";
        return "Stopped, " + targets.size() + " left. " + want.getBlock().getName().getString()
                + " at " + t.toShortString() + ": " + why;
    }

    private void walk(MinecraftClient mc, ClientPlayerEntity p) {
        BlockPos next = path.get(step);
        double height = surface(mc, next);
        if (Double.isNaN(height)) height = next.getY();
        Vec3d goal = Vec3d.ofBottomCenter(next);
        double flat = Math.hypot(goal.x - p.getX(), goal.z - p.getZ());
        if (flat < 0.25 && Math.abs(p.getY() - height) < 0.6) {
            step++;
            stuck = 0;
            keys(mc, false, false, false);
            return;
        }
        still = p.getPos().squaredDistanceTo(lastPos) < 0.002 ? still + 1 : 0;
        lastPos = p.getPos();
        if (++stuck > 60 || still > 20) { // blocked: remember this step and find another way
            if (step > 0) badMoves.add(List.of(path.get(step - 1), next));
            else if (target != null) skipped.add(List.of(target, path.get(path.size() - 1)));
            keys(mc, false, false, false);
            target = null;
            step = path.size();
            still = 0;
            return;
        }
        turn(p, yawTo(p, goal), 20);
        // walk normally, only crouch right next to a drop we don't want to take
        double length = Math.max(flat, 0.01);
        BlockPos ahead = BlockPos.ofFloored(p.getX() + (goal.x - p.getX()) / length * 0.6, p.getY() + 0.5,
                p.getZ() + (goal.z - p.getZ()) / length * 0.6);
        boolean drop = open(mc, ahead.down()) && open(mc, ahead.down(2));
        mc.options.sneakKey.setPressed(drop && height >= p.getY() - 0.5);
        keys(mc, true, false, height > p.getY() + 0.6 && p.isOnGround());
    }

    private VoxelShape shape(MinecraftClient mc, BlockPos pos) {
        if (pos.equals(pretend)) return pretendState.getCollisionShape(mc.world, pos);
        return mc.world.getBlockState(pos).getCollisionShape(mc.world, pos);
    }

    /** Height your feet would be at in this cell, or NaN if you cannot stand there. */
    private double surface(MinecraftClient mc, BlockPos pos) {
        VoxelShape own = shape(mc, pos);
        double y;
        if (!own.isEmpty()) { // carpet, snow and other very low blocks
            if (own.getMax(Direction.Axis.Y) >= 0.5) return Double.NaN;
            y = pos.getY() + own.getMax(Direction.Axis.Y);
        } else {
            VoxelShape below = shape(mc, pos.down());
            if (below.isEmpty() || below.getMax(Direction.Axis.Y) < 0.5) return Double.NaN;
            y = pos.getY() - 1 + below.getMax(Direction.Axis.Y); // walls and fences are 1.5 tall
        }
        if (!mc.world.getBlockState(pos).getFluidState().isEmpty() || !open(mc, pos.up())) return Double.NaN;
        if (y > pos.getY() && !open(mc, pos.up(2))) return Double.NaN;
        return y;
    }

    private boolean open(MinecraftClient mc, BlockPos pos) {
        return shape(mc, pos).isEmpty() && mc.world.getBlockState(pos).getFluidState().isEmpty();
    }

    private boolean supported(MinecraftClient mc, BlockPos pos) {
        for (Direction d : Direction.values())
            if (!mc.world.getBlockState(pos.offset(d)).isReplaceable()) return true;
        return !mc.world.getBlockState(pos).isReplaceable(); // already there (slab half, repeater)
    }

    private boolean needed(MinecraftClient mc, World schematic, BlockPos pos) {
        BlockState want = schematic.getBlockState(pos), have = mc.world.getBlockState(pos);
        if (want.isAir() || want.getBlock().asItem() == Items.AIR) return false;
        // second halves of doors and beds place themselves
        if (want.contains(Properties.DOUBLE_BLOCK_HALF) && want.get(Properties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER) return false;
        if (want.contains(Properties.BED_PART) && want.get(Properties.BED_PART) == BedPart.HEAD) return false;
        return have.isReplaceable() || halfSlab(want, have)
                || needsClicks(want, have) && clicks.getOrDefault(pos, 0) < 8;
    }

    private boolean halfSlab(BlockState want, BlockState have) {
        return have.isOf(want.getBlock()) && want.contains(Properties.SLAB_TYPE)
                && want.get(Properties.SLAB_TYPE) == SlabType.DOUBLE && have.get(Properties.SLAB_TYPE) != SlabType.DOUBLE;
    }

    /** Try faces and look angles until vanilla placement would give the same block state. */
    private Aim solve(MinecraftClient mc, World schematic, BlockPos pos, BlockState wanted) {
        ClientPlayerEntity p = mc.player;
        BlockState have = mc.world.getBlockState(pos);
        if (halfSlab(wanted, have)) {
            boolean bottom = have.get(Properties.SLAB_TYPE) == SlabType.BOTTOM;
            Vec3d point = Vec3d.ofCenter(pos);
            return new Aim(new BlockHitResult(point, bottom ? Direction.UP : Direction.DOWN, pos, false), yawTo(p, point), 45);
        }
        float oldYaw = p.getYaw(), oldPitch = p.getPitch();
        Aim result = null;
        search:
        for (Direction d : Direction.values()) {
            BlockPos n = pos.offset(d);
            if (helpers.contains(n) || mc.world.getBlockState(n).isReplaceable()) continue;
            Direction side = d.getOpposite();
            for (double height : new double[]{-0.25, 0.25}) {
                Vec3d point = Vec3d.ofCenter(n).add(Vec3d.of(side.getVector()).multiply(0.5));
                if (side.getAxis().isHorizontal()) point = point.add(0, height, 0);
                if (p.getEyePos().distanceTo(point) > 4.5) continue;
                BlockHitResult hit = new BlockHitResult(point, side, n, false);
                float toYaw = yawTo(p, point), toPitch = pitchTo(p, point);
                for (float pitch : new float[]{toPitch, 0, 30, 75, -75}) {
                    for (int turn = -1; turn < 16; turn++) {
                        float yaw = turn < 0 ? toYaw : YAWS[turn];
                        look(p, yaw, pitch);
                        var context = new ItemPlacementContext(p, Hand.MAIN_HAND, p.getMainHandStack(), hit);
                        BlockState result0 = wanted.getBlock().getPlacementState(context);
                        if (result0 != null && context.getBlockPos().equals(pos) && matches(schematic, mc, pos, wanted, result0)) {
                            result = new Aim(hit, yaw, pitch);
                            break search;
                        }
                    }
                }
            }
        }
        look(p, oldYaw, oldPitch);
        return result;
    }

    private boolean matches(World schematic, MinecraftClient mc, BlockPos pos, BlockState want, BlockState got) {
        boolean chest = want.getBlock() instanceof ChestBlock;
        for (Property<?> prop : want.getProperties()) {
            if (!DIRECTIONAL.contains(prop.getName()) || chest && prop.getName().equals("type")) continue;
            if (!want.get(prop).equals(got.get(prop))) return false;
        }
        if (!chest) return true;
        ChestType type = want.get(Properties.CHEST_TYPE);
        if (type == ChestType.SINGLE) return got.get(Properties.CHEST_TYPE) == ChestType.SINGLE;
        Direction facing = want.get(Properties.HORIZONTAL_FACING);
        BlockPos partner = pos.offset(type == ChestType.LEFT ? facing.rotateYClockwise() : facing.rotateYCounterclockwise());
        // first half goes down single, the second half has to join it
        boolean partnerPlaced = mc.world.getBlockState(partner).isOf(want.getBlock());
        return got.get(Properties.CHEST_TYPE) == (partnerPlaced ? type : ChestType.SINGLE);
    }

    /**
     * Finds the lowest pillar that lets us stand somewhere useful, ideally a step up onto
     * blocks already built, and counts how much can be placed from everywhere it opens up.
     */
    private boolean planClimb(MinecraftClient mc, World schematic) {
        if (helperSlot(mc.player) < 0) return false;
        BlockPos start = feet(mc);
        Map<BlockPos, BlockPos> from = reach(mc, start);
        List<BlockPos> todo = remaining(mc, schematic);
        todo.removeIf(t -> !ready(mc, schematic, t));
        if (todo.isEmpty()) return false;
        todo.sort(Comparator.comparingInt(BlockPos::getY));
        BlockPos bestBase = null, bestTarget = null;
        int bestScore = 0, bestHeight = 0, tested = 0;
        search:
        for (int height = 1; height <= 16; height++) {
            for (BlockPos base : from.keySet()) {
                if (todo.stream().limit(12).noneMatch(t -> Math.abs(base.getX() - t.getX()) <= 4
                        && Math.abs(base.getZ() - t.getZ()) <= 4)) continue;
                if (usedBases.getOrDefault(base, -1) == placedCount || !columnFree(mc, schematic, base, height)) continue;
                if (++tested > 300) break search;
                pretend = base.up(height - 1);
                pretendState = Blocks.DIRT.getDefaultState();
                Set<BlockPos> spots = reach(mc, base.up(height)).keySet();
                pretend = null;
                int score = 0;
                BlockPos found = null;
                for (BlockPos t : todo.subList(0, Math.min(todo.size(), 80))) {
                    if (spotFor(t, spots) == null || spotFor(t, from.keySet()) != null) continue;
                    score++;
                    if (found == null) found = t;
                }
                // each extra helper block has to earn its place
                if (score > 0 && score - 3 * height > bestScore - 3 * bestHeight - (bestBase == null ? 1000 : 0)) {
                    bestScore = score; bestHeight = height; bestBase = base; bestTarget = found;
                }
            }
        }
        if (bestBase == null) return false;
        usedBases.put(bestBase, placedCount);
        go(bestTarget, bestBase, start, from);
        climbTo = bestBase.getY() + bestHeight;
        climbing = true;
        return true;
    }

    /** Finds the shortest straight bridge that brings new blocks within reach. */
    private boolean planBridge(MinecraftClient mc, World schematic) {
        if (helperSlot(mc.player) < 0) return false;
        BlockPos start = feet(mc);
        Map<BlockPos, BlockPos> from = reach(mc, start);
        List<BlockPos> todo = remaining(mc, schematic);
        todo.removeIf(t -> !ready(mc, schematic, t) || spotFor(t, from.keySet()) != null);
        if (todo.isEmpty()) return false;
        int tested = 0;
        for (int length = 1; length <= 12; length++) {
            for (BlockPos base : from.keySet()) {
                int range = length + 8; // lambdas can't use the changing loop variable
                if (todo.stream().limit(20).noneMatch(t -> base.getManhattanDistance(t) <= range)) continue;
                for (Direction d : Direction.Type.HORIZONTAL) {
                    if (usedBridges.getOrDefault(List.of(base, base.offset(d, length)), -1) == placedCount
                            || !bridgeFree(mc, schematic, base, d, length)) continue;
                    if (++tested > 250) return false;
                    BlockPos end = base.offset(d, length);
                    pretend = end.down();
                    pretendState = Blocks.DIRT.getDefaultState();
                    Set<BlockPos> spots = reach(mc, end).keySet();
                    pretend = null;
                    for (BlockPos t : todo) {
                        if (spotFor(t, spots) == null) continue;
                        usedBridges.put(List.of(base, end), placedCount);
                        go(t, base, start, from);
                        bridgeAt = base;
                        bridgeDir = d;
                        bridgeLeft = length;
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Every cell of the bridge must be an empty gap with head room, outside the schematic. */
    private boolean bridgeFree(MinecraftClient mc, World schematic, BlockPos base, Direction d, int length) {
        if (mc.world.getBlockState(base.down()).isReplaceable()) return false; // need something to start from
        for (int i = 1; i <= length; i++) {
            BlockPos cell = base.offset(d, i);
            if (!mc.world.getBlockState(cell.down()).isReplaceable() || !schematic.getBlockState(cell.down()).isAir()
                    || !open(mc, cell) || !open(mc, cell.up())) return false;
        }
        return true;
    }

    /** Place the next floor block against the side of the last one, then step onto it. */
    private void bridge(MinecraftClient mc, ClientPlayerEntity p, World schematic) {
        BlockPos next = bridgeAt.offset(bridgeDir), floor = next.down();
        if (!mc.world.getBlockState(floor).isReplaceable()) {
            path = new ArrayList<>(List.of(next)); // walk() takes us there
            step = 0;
            stuck = 0;
            bridgeAt = next;
            if (--bridgeLeft == 0) target = null; // across: look around again
            return;
        }
        int slot = helperSlot(p);
        keys(mc, false, false, false);
        mc.options.sneakKey.setPressed(true);
        if (++stuck > 40 || slot < 0 || !schematic.getBlockState(floor).isAir()) { skip(); return; }
        if (!hold(mc, p, slot) || !p.isSneaking()) return;
        Vec3d point = Vec3d.ofCenter(bridgeAt.down()).add(Vec3d.of(bridgeDir.getVector()).multiply(0.5));
        look(p, yawTo(p, point), pitchTo(p, point));
        mc.interactionManager.interactBlock(p, Hand.MAIN_HAND,
                new BlockHitResult(point, bridgeDir, bridgeAt.down(), false));
        p.swingHand(Hand.MAIN_HAND);
        helpers.add(floor);
        wait = speed.delay + penalty;
    }

    private boolean safeDrop(MinecraftClient mc, BlockPos helper) {
        return !mc.world.getBlockState(helper.down()).isReplaceable()
                || !mc.world.getBlockState(helper.down(2)).isReplaceable();
    }

    /** Breaking this helper must not drop us far or cut us off from the other helpers. */
    private boolean safeToDig(MinecraftClient mc, BlockPos helper) {
        BlockPos feet = feet(mc);
        boolean under = helper.equals(feet.down());
        if (under) return safeDrop(mc, helper);
        pretend = helper;
        pretendState = Blocks.AIR.getDefaultState();
        Set<BlockPos> spots = reach(mc, feet).keySet();
        pretend = null;
        for (BlockPos other : helpers) {
            if (!other.equals(helper) && spots.stream().noneMatch(spot ->
                    Vec3d.ofBottomCenter(spot).add(0, 1.27, 0).distanceTo(Vec3d.ofCenter(other)) <= 4)) return false;
        }
        return true;
    }

    private boolean columnFree(MinecraftClient mc, World schematic, BlockPos base, int height) {
        for (int i = 0; i < height + 2; i++) {
            BlockPos pos = base.up(i);
            if (!mc.world.getBlockState(pos).isReplaceable() || i < height && !schematic.getBlockState(pos).isAir())
                return false;
        }
        return true;
    }

    /** Singleplayer creative: fetch any block the schematic still needs, lowest first. */
    private boolean supply(MinecraftClient mc, World schematic) {
        if (!mc.isInSingleplayer() || !mc.player.getAbilities().creativeMode) return false;
        List<BlockPos> todo = remaining(mc, schematic);
        todo.sort(Comparator.comparingInt(BlockPos::getY));
        Set<Item> wanted = new LinkedHashSet<>();
        for (BlockPos t : todo) wanted.add(schematic.getBlockState(t).getBlock().asItem());
        var inventory = mc.player.getInventory();
        for (Item item : wanted) {
            if (find(mc.player, item) >= 0) continue;
            int free = -1;
            for (int slot = 0; slot < 36 && free < 0; slot++)
                if (inventory.getStack(slot).isEmpty()) free = slot;
            // full: reuse a stack of a material that is already finished
            var used = Materials.read().keySet();
            for (int slot = 0; slot < 36 && free < 0; slot++) {
                Item held = inventory.getStack(slot).getItem();
                if (used.contains(held) && !wanted.contains(held)) free = slot;
            }
            if (free < 0) return false; // build with what we have
            var stack = new ItemStack(item, item.getMaxCount());
            inventory.setStack(free, stack.copy());
            mc.interactionManager.clickCreativeStack(stack, free < 9 ? free + 36 : free);
            wait = 2;
            return true;
        }
        return false;
    }

    /** Gets helper blocks, but only if something we could place is out of reach. */
    private boolean restock(MinecraftClient mc, World schematic) {
        Set<BlockPos> spots = reach(mc, feet(mc)).keySet();
        if (remaining(mc, schematic).stream().noneMatch(t -> ready(mc, schematic, t) && spotFor(t, spots) == null))
            return false;
        var inventory = mc.player.getInventory();
        if (mc.player.getAbilities().creativeMode) {
            for (int slot = 0; slot < 36; slot++) {
                if (!inventory.getStack(slot).isEmpty()) continue;
                var stack = new ItemStack(Items.DIRT, 64);
                inventory.setStack(slot, stack.copy());
                mc.interactionManager.clickCreativeStack(stack, slot < 9 ? slot + 36 : slot);
                wait = 5;
                return true;
            }
            return false;
        }
        if (mc.isInSingleplayer() || bought >= 2 || inventory.getEmptySlot() < 0) return false;
        bought++;
        keys(mc, false, false, false);
        mc.options.sneakKey.setPressed(false);
        AutoBuilder.say(mc, "Out of helper blocks, buying a stack of dirt from /ah");
        auction.buyStack(Items.DIRT, MAX_HELPER_PRICE);
        return true;
    }

    private int helperSlot(ClientPlayerEntity p) {
        for (Item item : new Item[]{Items.DIRT, Items.COBBLESTONE, Items.GLASS}) {
            int slot = find(p, item);
            if (slot >= 0) return slot;
        }
        return -1;
    }

    private void climb(MinecraftClient mc, ClientPlayerEntity p, World schematic) {
        BlockPos feet = p.getBlockPos();
        int slot = helperSlot(p);
        boolean jumping = mc.options.jumpKey.isPressed();
        if (++stuck > 40 || slot < 0 || !jumping && p.isOnGround()
                && (!schematic.getBlockState(feet).isAir() || !open(mc, feet.up(2)))) {
            keys(mc, false, false, false);
            climbing = false;
            skip();
            return;
        }
        if (!hold(mc, p, slot)) return;
        mc.options.sneakKey.setPressed(true);
        keys(mc, false, false, true);
        look(p, p.getYaw(), 90);
        BlockPos below = BlockPos.ofFloored(p.getX(), p.getY() - 1.05, p.getZ());
        if (!p.isOnGround() && mc.world.getBlockState(below).isReplaceable()
                && !mc.world.getBlockState(below.down()).isReplaceable()) {
            var hit = new BlockHitResult(Vec3d.ofBottomCenter(below), Direction.UP, below.down(), false);
            mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, hit);
            p.swingHand(Hand.MAIN_HAND);
            helpers.add(below);
            keys(mc, false, false, false);
            stuck = 0;
            wait = speed.delay + penalty;
        }
    }

    /** Breaks one of our own helper blocks with the best tool we carry. */
    private void dig(MinecraftClient mc, ClientPlayerEntity p, BlockPos pos) {
        BlockState state = mc.world.getBlockState(pos);
        if (state.isReplaceable() || !(state.isOf(Blocks.DIRT) || state.isOf(Blocks.GRASS_BLOCK)
                || state.isOf(Blocks.COBBLESTONE) || state.isOf(Blocks.GLASS))) {
            helpers.remove(pos);
            wait = 8;
            return;
        }
        breakBlock(mc, p, pos);
    }

    private void breakBlock(MinecraftClient mc, ClientPlayerEntity p, BlockPos pos) {
        BlockState state = mc.world.getBlockState(pos);
        var stacks = p.getInventory().getMainStacks();
        int best = 0;
        for (int i = 1; i < stacks.size(); i++)
            if (stacks.get(i).getMiningSpeedMultiplier(state) > stacks.get(best).getMiningSpeedMultiplier(state)) best = i;
        if (stacks.get(best).getMiningSpeedMultiplier(state) > 1 && !hold(mc, p, best)) return;
        keys(mc, false, false, false);
        mc.options.sneakKey.setPressed(true);
        Vec3d c = Vec3d.ofCenter(pos);
        look(p, yawTo(p, c), (float) Math.toDegrees(Math.atan2(p.getEyeY() - c.y, Math.hypot(c.x - p.getX(), c.z - p.getZ()))));
        mc.interactionManager.updateBlockBreakingProgress(pos, Direction.UP);
        p.swingHand(Hand.MAIN_HAND);
    }

    /** Puts an inventory slot in the hand. False while the item is still moving. */
    private boolean hold(MinecraftClient mc, ClientPlayerEntity p, int slot) {
        if (slot > 8) {
            mc.interactionManager.clickSlot(p.playerScreenHandler.syncId, slot, 8, SlotActionType.SWAP, p);
            wait = speed.delay;
            return false;
        }
        p.getInventory().setSelectedSlot(slot);
        return true;
    }

    private boolean eat(MinecraftClient mc, ClientPlayerEntity p) {
        int slot = -1;
        if (p.getHungerManager().getFoodLevel() <= (eating ? 18 : 14) && p.isOnGround()) {
            for (Item food : new Item[]{Items.COOKED_BEEF, Items.COOKED_PORKCHOP, Items.GOLDEN_CARROT,
                    Items.COOKED_CHICKEN, Items.BREAD, Items.BAKED_POTATO})
                if (slot < 0) slot = find(p, food);
        }
        if (slot < 0) {
            if (eating) mc.options.useKey.setPressed(false);
            eating = false;
            return false;
        }
        keys(mc, false, false, false);
        mc.options.sneakKey.setPressed(true);
        aim = null;
        if (hold(mc, p, slot)) {
            mc.options.useKey.setPressed(true);
            eating = true;
        }
        return true;
    }

    /** Turns towards an angle. True once we were already facing it. */
    private boolean turn(ClientPlayerEntity p, float yaw, float pitch) {
        float dy = MathHelper.wrapDegrees(yaw - p.getYaw()), dp = pitch - p.getPitch();
        if (Math.abs(dy) < 0.01f && Math.abs(dp) < 0.01f) return true;
        float max = smooth ? speed.turn : 360;
        look(p, p.getYaw() + MathHelper.clamp(dy, -max, max), p.getPitch() + MathHelper.clamp(dp, -max, max));
        return false;
    }

    private static void look(ClientPlayerEntity p, float yaw, float pitch) {
        p.setYaw(yaw);
        p.setPitch(pitch);
        p.setHeadYaw(yaw);
    }

    private static float pitchTo(ClientPlayerEntity p, Vec3d to) {
        return (float) Math.toDegrees(Math.atan2(p.getEyeY() - to.y, Math.hypot(to.x - p.getX(), to.z - p.getZ())));
    }

    private static float yawTo(ClientPlayerEntity p, Vec3d to) {
        return (float) Math.toDegrees(Math.atan2(to.z - p.getZ(), to.x - p.getX())) - 90;
    }

    private static int find(ClientPlayerEntity p, Item item) {
        var stacks = p.getInventory().getMainStacks();
        for (int i = 0; i < stacks.size(); i++) if (stacks.get(i).isOf(item)) return i;
        return -1;
    }
}
