package autobuilder;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.item.Item;
import net.minecraft.text.Text;

import java.util.*;

class MaterialScreen extends Screen {
    private final Auction auction;
    private Map<Item, Integer> materials;
    private int scroll;
    private boolean confirming;

    MaterialScreen(Auction auction) {
        super(Text.literal("Auto Builder"));
        this.auction = auction;
    }

    @Override
    protected void init() {
        materials = Materials.read();
        button("Scan prices", width / 2 - 154, () -> { if (!materials.isEmpty()) { auction.scan(materials.keySet()); close(); } });
        button("Buy missing", width / 2 - 50, () -> {
            if (total() <= 0) auction.status = "Scan prices first";
            else if (!confirming) { confirming = true; auction.status = "Click again to spend about " + Auction.money(total()); }
            else { auction.buy(materials); close(); }
        });
        if (client.player.getAbilities().creativeMode && client.isInSingleplayer())
            addDrawableChild(ButtonWidget.builder(Text.literal("Materials"), b -> giveMaterials())
                    .dimensions(width - 84, 4, 80, 20).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("Speed: " + Builder.speed), b -> {
            Builder.speed = Builder.Speed.values()[(Builder.speed.ordinal() + 1) % 3];
            b.setMessage(Text.literal("Speed: " + Builder.speed));
        }).dimensions(4, 4, 100, 20).build());
        button("Stop", width / 2 + 54, () -> { auction.cancel(); auction.status = "Stopped"; });
    }

    /** Creative only: one stack of each block in the schematic, into empty slots. */
    private void giveMaterials() {
        var inventory = client.player.getInventory();
        int slot = 0, given = 0;
        for (Item item : materials.keySet()) {
            if (Materials.missing(item, 1) == 0) continue;
            while (slot < 36 && !inventory.getStack(slot).isEmpty()) slot++;
            if (slot == 36) break;
            var stack = new net.minecraft.item.ItemStack(item, item.getMaxCount());
            inventory.setStack(slot, stack.copy());
            client.interactionManager.clickCreativeStack(stack, slot < 9 ? slot + 36 : slot);
            given++;
        }
        auction.status = "Added " + given + " stacks";
    }

    private void button(String label, int x, Runnable action) {
        addDrawableChild(ButtonWidget.builder(Text.literal(label), b -> action.run()).dimensions(x, height - 28, 100, 20).build());
    }

    private double total() {
        double sum = 0;
        for (var e : materials.entrySet()) {
            var plan = auction.plan(e.getKey(), Materials.missing(e.getKey(), e.getValue()));
            if (plan != null) sum += plan.cost();
        }
        return sum;
    }

    // galaxy: deep purple gradient, soft nebulae, twinkling stars
    @Override
    public void renderBackground(DrawContext c, int mouseX, int mouseY, float delta) {
        c.fillGradient(0, 0, width, height, 0xF0050316, 0xF0240B45);
        c.fillGradient(0, height / 4, width / 2, height, 0x002A5CFF, 0x302A5CFF);
        c.fillGradient(width / 2, 0, width, height * 2 / 3, 0x35E0409F, 0x00E0409F);
        Random random = new Random(7);
        double time = System.currentTimeMillis() / 600.0;
        for (int i = 0; i < 160; i++) {
            int x = random.nextInt(Math.max(1, width)), y = random.nextInt(Math.max(1, height));
            int alpha = 90 + (int) (165 * Math.abs(Math.sin(time + i)));
            int size = i % 17 == 0 ? 2 : 1;
            c.fill(x, y, x + size, y + size, alpha << 24 | 0xDDE4FF);
        }
    }

    @Override
    public void render(DrawContext c, int mouseX, int mouseY, float delta) {
        super.render(c, mouseX, mouseY, delta);
        c.drawCenteredTextWithShadow(textRenderer, "✦ Auto Builder ✦", width / 2, 10, 0xFFC9A6FF);
        int left = width / 2 - 170, right = width / 2 + 170;
        if (materials.isEmpty()) {
            c.drawCenteredTextWithShadow(textRenderer, "No schematic loaded", width / 2, height / 2, 0xFFFFFFFF);
            return;
        }
        var list = new ArrayList<>(materials.entrySet());
        int rows = Math.max(1, (height - 80) / 22);
        scroll = Math.max(0, Math.min(scroll, list.size() - rows));
        for (int i = 0; i < rows && i + scroll < list.size(); i++) {
            var e = list.get(i + scroll);
            Item item = e.getKey();
            int y = 26 + i * 22, need = Materials.missing(item, e.getValue());
            c.fill(left, y, right, y + 20, 0x50603A9E);
            c.drawItem(item.getDefaultStack(), left + 3, y + 2);
            c.drawTextWithShadow(textRenderer, item.getName().getString() + " (need " + need + ")", left + 24, y + 2, 0xFFFFFFFF);
            var p = auction.prices.get(item);
            String line = "(x1 " + Auction.money(p == null ? -1 : p.single) + ")";
            if (item.getMaxCount() > 1) line += "  (x" + item.getMaxCount() + " " + Auction.money(p == null ? -1 : p.stack) + ")";
            var plan = auction.plan(item, need);
            if (plan != null && need > 0)
                line += "  → " + plan.stacks() + " stacks + " + plan.singles() + " single = " + Auction.money(plan.cost());
            c.drawTextWithShadow(textRenderer, line, left + 24, y + 11, 0xFF9FE8FF);
        }
        c.drawCenteredTextWithShadow(textRenderer, auction.status, width / 2, height - 42, 0xFFFFD166);
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double horizontal, double vertical) {
        scroll -= (int) Math.signum(vertical);
        return true;
    }

    @Override
    public boolean shouldPause() { return false; }
}
