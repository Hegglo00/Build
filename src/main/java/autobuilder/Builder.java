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

import java.util.HashSet;
import java.util.Set;

class Builder {
    private static final Set<String> DIRECTIONAL = Set.of("facing", "axis", "half", "face", "rotation", "type", "hinge");
    private record Aim(BlockHitResult hit, float yaw, float pitch) {}

    boolean running;
    private final Set<BlockPos> skipped = new HashSet<>();
    private BlockPos target;
    private Aim aim;
    private int wait, stuck;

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
        // sneaking lets us click chests and hoppers without opening them
        mc.options.sneakKey.setPressed(true);
        if (wait > 0) { wait--; return; }
        ClientPlayerEntity p = mc.player;

        if (target == null || !needed(mc, schematic, target)) {
            aim = null; stuck = 0;
            target = nextTarget(mc, schematic);
            if (target == null) {
                stop(mc, skipped.isEmpty() ? "Nothing left to place nearby (check you have the blocks)"
                        : "Done, but " + skipped.size() + " blocks could not be placed");
                return;
            }
        }
        if (++stuck > 100) { skipped.add(target); target = null; return; }

        BlockState wanted = schematic.getBlockState(target);
        Vec3d center = Vec3d.ofCenter(target);
        if (p.getBoundingBox().intersects(new Box(target))) { // step out of the way
            look(p, yawTo(p, center), 45);
            keys(mc, false, true, false);
            return;
        }
        if (p.getEyePos().distanceTo(center) > 3.8) { // walk closer
            look(p, yawTo(p, center), 20);
            keys(mc, true, false, p.horizontalCollision);
            aim = null;
            return;
        }
        keys(mc, false, false, false);

        int slot = find(p, wanted.getBlock().asItem());
        if (slot < 0) { target = null; return; }
        if (slot > 8) {
            mc.interactionManager.clickSlot(p.playerScreenHandler.syncId, slot, 8, SlotActionType.SWAP, p);
            wait = 5;
            return;
        }
        p.getInventory().setSelectedSlot(slot);
        if (!p.isSneaking()) return;

        if (aim == null) { // turn first, place a couple of ticks later so the server sees the rotation
            aim = solve(mc, schematic, target, wanted);
            if (aim != null) { look(p, aim.yaw(), aim.pitch()); wait = 2; }
            return;
        }
        look(p, aim.yaw(), aim.pitch());
        mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, aim.hit());
        p.swingHand(Hand.MAIN_HAND);
        aim = null;
        wait = 5;
    }

    private BlockPos nextTarget(MinecraftClient mc, World schematic) {
        BlockPos best = null, here = mc.player.getBlockPos();
        for (var placement : DataManager.getSchematicPlacementManager().getAllSchematicsPlacements()) {
            if (!placement.isEnabled()) continue;
            for (var box : placement.getSubRegionBoxes(SubRegionPlacement.RequiredEnabled.PLACEMENT_ENABLED).values()) {
                for (BlockPos pos : BlockPos.iterate(box.getPos1(), box.getPos2())) {
                    if (skipped.contains(pos) || !needed(mc, schematic, pos)) continue;
                    if (find(mc.player, schematic.getBlockState(pos).getBlock().asItem()) < 0) continue;
                    // lowest layer first, then closest
                    if (best == null || pos.getY() < best.getY()
                            || pos.getY() == best.getY() && pos.getSquaredDistance(here) < best.getSquaredDistance(here))
                        best = pos.toImmutable();
                }
            }
        }
        return best;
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
