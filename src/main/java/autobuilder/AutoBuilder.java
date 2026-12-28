package autobuilder;

import fi.dy.masa.litematica.world.SchematicWorldHandler;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.lwjgl.glfw.GLFW;


public class AutoBuilder implements ClientModInitializer {
    private boolean running;
    private int wait;
    private final Auction auction = new Auction();

    @Override
    public void onInitializeClient() {
        KeyBinding key = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "Toggle Auto Builder", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_K, "Auto Builder"));
        KeyBinding gui = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "Open Material GUI", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_MINUS, "Auto Builder")); // "+" on Nordic keyboards
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (mc.player == null || mc.world == null) { running = false; auction.cancel(); return; }
            while (gui.wasPressed()) mc.setScreen(new MaterialScreen(auction));
            while (key.wasPressed()) {
                running = !running;
                say(mc, running ? "Placing started" : "Placing stopped");
            }
            if (auction.busy()) { auction.tick(mc); return; }
            if (!running) return;
            if (wait > 0) wait--;
            else if (mc.currentScreen == null) build(mc);
        });
    }

    private void build(MinecraftClient mc) {
        World schematic = SchematicWorldHandler.getSchematicWorld();
        if (schematic == null) { running = false; say(mc, "No schematic loaded"); return; }
        ClientPlayerEntity p = mc.player;
        for (int y = -4; y <= 4; y++) for (int x = -4; x <= 4; x++) for (int z = -4; z <= 4; z++) {
            BlockPos pos = p.getBlockPos().add(x, y, z);
            BlockState target = schematic.getBlockState(pos);
            if (target.isAir() || !mc.world.getBlockState(pos).isReplaceable()) continue;
            if (p.getBoundingBox().intersects(new net.minecraft.util.math.Box(pos))) continue;
            Item item = target.getBlock().asItem();
            if (item == Items.AIR) continue;
            BlockHitResult hit = support(mc, pos);
            int slot = find(p, item);
            if (hit == null || slot < 0) continue;
            if (slot > 8) {
                mc.interactionManager.clickSlot(p.playerScreenHandler.syncId, slot, 8, SlotActionType.SWAP, p);
            } else {
                p.getInventory().setSelectedSlot(slot);
                mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, hit);
                p.swingHand(Hand.MAIN_HAND);
            }
            wait = 4;
            return;
        }
    }

    private BlockHitResult support(MinecraftClient mc, BlockPos pos) {
        for (Direction d : Direction.values()) {
            BlockPos n = pos.offset(d);
            BlockState s = mc.world.getBlockState(n);
            if (s.isReplaceable() || s.hasBlockEntity()) continue;
            Vec3d face = Vec3d.ofCenter(n).add(Vec3d.of(d.getOpposite().getVector()).multiply(0.5));
            if (mc.player.getEyePos().distanceTo(face) <= 4.5)
                return new BlockHitResult(face, d.getOpposite(), n, false);
        }
        return null;
    }

    private int find(ClientPlayerEntity p, Item item) {
        var stacks = p.getInventory().getMainStacks();
        for (int i = 0; i < stacks.size(); i++) if (stacks.get(i).isOf(item)) return i;
        return -1;
    }

    static void say(MinecraftClient mc, String msg) {
        if (mc.player != null) mc.player.sendMessage(Text.literal("[AutoBuilder] " + msg), false);
    }
}
