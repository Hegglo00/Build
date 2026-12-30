package autobuilder;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;

public class AutoBuilder implements ClientModInitializer {
    private final Auction auction = new Auction();
    private final Builder builder = new Builder();

    @Override
    public void onInitializeClient() {
        builder.auction = auction;
        KeyBinding toggle = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "Toggle Auto Builder", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_K, "Auto Builder"));
        KeyBinding gui = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "Open Material GUI", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_MINUS, "Auto Builder"));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (mc.player == null || mc.world == null) { builder.stop(mc, null); auction.cancel(); return; }
            while (gui.wasPressed()) { builder.stop(mc, null); mc.setScreen(new MaterialScreen(auction)); }
            while (toggle.wasPressed()) {
                if (builder.running) { auction.cancel(); builder.stop(mc, "Stopped"); }
                else builder.start(mc);
            }
            if (auction.busy()) auction.tick(mc);
            else if (builder.running) builder.tick(mc);
        });
    }

    static void say(MinecraftClient mc, String msg) {
        if (mc.player != null) mc.player.sendMessage(Text.literal("[AutoBuilder] " + msg), false);
    }
}
