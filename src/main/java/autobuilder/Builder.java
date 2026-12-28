package autobuilder;

import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.schematic.placement.SubRegionPlacement;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import net.minecraft.block.BlockState;
import net.minecraft.block.ChestBlock;
import net.minecraft.block.enums.BedPart;
import net.minecraft.block.enums.ChestType;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.block.enums.SlabType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.item.Items;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.state.property.Properties;
import net.minecraft.state.property.Property;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

import java.util.*;

class Builder {
    private static final Set<String> DIRECTIONAL = Set.of("facing", "orientation", "attachment", "axis", "half", "face", "rotation", "type", "hinge");
    private record Aim(BlockHitResult hit, float yaw, float pitch) {}

    boolean running;
    private final Set<BlockPos> skipped = new HashSet<>();
    private BlockPos target;
    private Aim aim;
    private List<BlockPos> path = new ArrayList<>(); // places to stand, one block apart
    private int step, wait, stuck;

    void start(MinecraftClient mc) {
        running = true; target = null; aim = null; wait = 0; skipped.clear();
        AutoBuilder.say(mc, "Building started");
    }

    void stop(MinecraftClient mc, String why) {
        if (!running) return;
        running = false;
        keys(mc, false, false, false);
        mc.options.sneakKey.setPressed(false);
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
        if (mc.currentScreen != null) { keys(mc, false, false, false); return; }
        ClientPlayerEntity p = mc.player;
        if (wait > 0) { wait--; return; }

        if (target == null || !needed(mc, schematic, target)) {
            aim = null;
            if (!plan(mc, schematic)) {
                stop(mc, "Nothing else is reachable. Build a step up, or check you have the blocks");
                return;
            }
        }
        if (step < path.size()) { walk(mc, p); return; }

        keys(mc, false, false, false);
        // sneaking lets us click chests and hoppers without opening them
        mc.options.sneakKey.setPressed(true);
        BlockState wanted = schematic.getBlockState(target);
        if (++stuck > 40 || p.getEyePos().distanceTo(Vec3d.ofCenter(target)) > 4.5) { skip(); return; }

        int slot = find(p, wanted.getBlock().asItem());
        if (slot < 0) { skip(); return; }
        if (slot > 8) {
            mc.interactionManager.clickSlot(p.playerScreenHandler.syncId, slot, 8, SlotActionType.SWAP, p);
            wait = 5;
            return;
        }
        p.getInventory().setSelectedSlot(slot);
        if (!p.isSneaking()) return;

        if (aim == null) { // turn first, place a couple of ticks later so the server sees the rotation
            aim = solve(mc, schematic, target, wanted);
            if (aim == null) skip(); // can't be placed from here, do another block first
            else { look(p, aim.yaw(), aim.pitch()); wait = 2; }
            return;
        }
        look(p, aim.yaw(), aim.pitch());
        mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, aim.hit());
        p.swingHand(Hand.MAIN_HAND);
        aim = null;
        target = null;
        skipped.clear(); // a new block may make skipped ones possible
        wait = 4;
    }

    private void skip() {
        skipped.add(target);
        target = null;
        aim = null;
    }

    /** Picks the lowest, closest block we can get within reach of, and the route to a spot for it. */
    private boolean plan(MinecraftClient mc, World schematic) {
        // every spot we can walk or jump to, including on top of blocks already placed
        BlockPos start = BlockPos.ofFloored(mc.player.getX(), mc.player.getY() + 0.5, mc.player.getZ());
        Map<BlockPos, BlockPos> from = new LinkedHashMap<>();
        Deque<BlockPos> queue = new ArrayDeque<>(List.of(start));
        from.put(start, start);
        while (!queue.isEmpty() && from.size() < 6000) {
            BlockPos here = queue.poll();
            for (Direction d : Direction.Type.HORIZONTAL) {
                for (int dy = 1; dy >= -3; dy--) {
                    BlockPos next = here.offset(d).up(dy);
                    if (!standable(mc, next)) continue;
                    if (dy == 1 && !open(mc, here.up(2))) continue; // no room to jump
                    if (dy < 0 && !open(mc, here.offset(d).up())) continue;
                    if (from.putIfAbsent(next, here) == null) queue.add(next);
                    break;
                }
            }
        }

        List<BlockPos> targets = new ArrayList<>();
        for (var placement : DataManager.getSchematicPlacementManager().getAllSchematicsPlacements()) {
            if (!placement.isEnabled()) continue;
            for (var box : placement.getSubRegionBoxes(SubRegionPlacement.RequiredEnabled.PLACEMENT_ENABLED).values()) {
                for (BlockPos pos : BlockPos.iterate(box.getPos1(), box.getPos2())) {
                    if (skipped.contains(pos) || !needed(mc, schematic, pos) || !supported(mc, pos)) continue;
                    if (find(mc.player, schematic.getBlockState(pos).getBlock().asItem()) >= 0) targets.add(pos.toImmutable());
                }
            }
        }
        targets.sort(Comparator.<BlockPos>comparingInt(BlockPos::getY).thenComparingDouble(t -> t.getSquaredDistance(start)));

        for (BlockPos t : targets) {
            for (BlockPos spot : from.keySet()) { // nearest spots come first
                if (spot.equals(t) || spot.up().equals(t)) continue;
                Vec3d eye = Vec3d.ofBottomCenter(spot).add(0, 1.27, 0);
                if (eye.distanceTo(Vec3d.ofCenter(t)) > 3.8) continue;
                path = new ArrayList<>();
                for (BlockPos at = spot; !at.equals(start); at = from.get(at)) path.add(at);
                path.add(start);
                Collections.reverse(path);
                target = t;
                step = 0;
                stuck = 0;
                return true;
            }
        }
        return false;
    }

    private void walk(MinecraftClient mc, ClientPlayerEntity p) {
        BlockPos next = path.get(step);
        Vec3d goal = Vec3d.ofBottomCenter(next);
        double flat = Math.hypot(goal.x - p.getX(), goal.z - p.getZ());
        if (flat < 0.25 && Math.abs(p.getY() - next.getY()) < 0.6) {
            step++;
            stuck = 0;
            keys(mc, false, false, false);
            return;
        }
        if (++stuck > 40) { skip(); return; }
        look(p, yawTo(p, goal), 20);
        // stay sneaking (cannot fall off) unless we are meant to step down
        mc.options.sneakKey.setPressed(next.getY() >= p.getY() - 0.5);
        keys(mc, true, false, next.getY() > p.getY() + 0.5 && p.isOnGround());
    }

    private boolean standable(MinecraftClient mc, BlockPos pos) {
        return open(mc, pos) && open(mc, pos.up())
                && !mc.world.getBlockState(pos.down()).getCollisionShape(mc.world, pos.down()).isEmpty();
    }

    private boolean open(MinecraftClient mc, BlockPos pos) {
        BlockState state = mc.world.getBlockState(pos);
        return state.getCollisionShape(mc.world, pos).isEmpty() && state.getFluidState().isEmpty();
    }

    private boolean supported(MinecraftClient mc, BlockPos pos) {
        for (Direction d : Direction.values())
            if (!mc.world.getBlockState(pos.offset(d)).isReplaceable()) return true;
        return !mc.world.getBlockState(pos).isReplaceable(); // second half of a double slab
    }

    private boolean needed(MinecraftClient mc, World schematic, BlockPos pos) {
        BlockState want = schematic.getBlockState(pos), have = mc.world.getBlockState(pos);
        if (want.isAir() || want.getBlock().asItem() == Items.AIR) return false;
        // second halves of doors and beds place themselves
        if (want.contains(Properties.DOUBLE_BLOCK_HALF) && want.get(Properties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER) return false;
        if (want.contains(Properties.BED_PART) && want.get(Properties.BED_PART) == BedPart.HEAD) return false;
        return have.isReplaceable() || halfSlab(want, have);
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
            if (mc.world.getBlockState(n).isReplaceable()) continue;
            Direction side = d.getOpposite();
            for (double height : new double[]{-0.25, 0.25}) {
                Vec3d point = Vec3d.ofCenter(n).add(Vec3d.of(side.getVector()).multiply(0.5));
                if (side.getAxis().isHorizontal()) point = point.add(0, height, 0);
                if (p.getEyePos().distanceTo(point) > 4.5) continue;
                BlockHitResult hit = new BlockHitResult(point, side, n, false);
                for (float pitch : new float[]{30, 75, 0, -75}) {
                    for (int turn = 0; turn < 16; turn++) {
                        float yaw = yawTo(p, point) + turn * 22.5f;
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

    private static void look(ClientPlayerEntity p, float yaw, float pitch) {
        p.setYaw(yaw);
        p.setPitch(pitch);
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
