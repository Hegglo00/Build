package autobuilder;

import net.minecraft.client.MinecraftClient;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;

import java.util.*;
import java.util.regex.Pattern;

class Auction {
    static class Price { double single = -1, stack = -1; }
    record Plan(int stacks, int singles, double cost) {}
    private record Job(Item item, boolean stack, boolean buy) {}

    private static final Pattern MONEY = Pattern.compile("\\$\\s*([\\d,.]+)\\s*([KMBkmb]?)");
    final Map<Item, Price> prices = new HashMap<>();
    String status = "";
    private final Deque<Job> jobs = new ArrayDeque<>();
    private int phase, wait, timeout, before;
    private double cap = Double.MAX_VALUE; // most we will pay for one listing

    boolean busy() { return !jobs.isEmpty(); }

    void cancel() { jobs.clear(); phase = 0; wait = 0; timeout = 0; cap = Double.MAX_VALUE; }

    /** Look up one stack, then buy it if it costs no more than the limit. */
    void buyStack(Item item, double limit) {
        cancel(); cap = limit; status = "Buying " + item.getName().getString();
        jobs.add(new Job(item, true, false));
        jobs.add(new Job(item, true, true));
    }

    void scan(Collection<Item> items) {
        cancel(); prices.clear(); status = "Scanning...";
        for (Item i : items) {
            jobs.add(new Job(i, false, false));
            if (i.getMaxCount() > 1) jobs.add(new Job(i, true, false));
        }
    }

    /** Cheapest mix of stacks and singles. Null if not scanned or not listed. */
    Plan plan(Item item, int need) {
        Price p = prices.get(item);
        if (p == null) return null;
        int size = item.getMaxCount();
        Plan best = null;
        for (int stacks : new int[]{0, need / size, (need + size - 1) / size}) {
            int singles = Math.max(0, need - stacks * size);
            if (stacks > 0 && p.stack < 0 || singles > 0 && p.single < 0) continue;
            double cost = stacks * Math.max(0, p.stack) + singles * Math.max(0, p.single);
            if (best == null || cost < best.cost()) best = new Plan(stacks, singles, cost);
        }
        return best;
    }

    void buy(Map<Item, Integer> materials) {
        cancel(); status = "Buying...";
        materials.forEach((item, total) -> {
            Plan plan = plan(item, Materials.missing(item, total));
            if (plan == null) return;
            for (int i = 0; i < plan.stacks(); i++) jobs.add(new Job(item, true, true));
            for (int i = 0; i < plan.singles(); i++) jobs.add(new Job(item, false, true));
        });
    }

    void tick(MinecraftClient mc) {
        if (wait > 0) { wait--; return; }
        var player = mc.player;
        Job job = jobs.peek();
        ScreenHandler menu = player.currentScreenHandler;
        boolean open = menu != player.playerScreenHandler;
        if (++timeout > 100) { fail(mc, "The auction menu did not respond"); return; }

        if (phase == 0) { // search
            if (job.buy() && player.getInventory().getEmptySlot() < 0) { fail(mc, "Inventory is full"); return; }
            String name = job.item().getName().getString();
            player.networkHandler.sendChatCommand("ah " + name + (job.stack() ? " stack" : ""));
            next(1, 20);
        } else if (phase == 1 && open) { // read listings
            int count = job.stack() ? job.item().getMaxCount() : 1;
            int slot = -1;
            double best = -1;
            for (int i = 0; i < menu.slots.size() - 36; i++) {
                ItemStack s = menu.slots.get(i).getStack();
                if (!s.isOf(job.item()) || s.getCount() != count) continue;
                double price = price(s);
                if (price >= 0 && (best < 0 || price < best)) { best = price; slot = i; }
            }
            if (!job.buy()) {
                Price p = prices.computeIfAbsent(job.item(), k -> new Price());
                if (job.stack()) p.stack = best; else p.single = best;
                player.closeHandledScreen();
                done();
                return;
            }
            Price p = prices.get(job.item());
            double expected = job.stack() ? p.stack : p.single;
            if (slot < 0 || best > expected * 1.2 || best > cap) { fail(mc, "No listing at an acceptable price"); return; }
            before = Materials.missing(job.item(), Integer.MAX_VALUE);
            mc.interactionManager.clickSlot(menu.syncId, slot, 0, SlotActionType.PICKUP, player);
            next(2, 15);
        } else if (phase == 2 && open) { // confirm screen: green pane
            for (int i = 0; i < menu.slots.size() - 36; i++) {
                if (!menu.slots.get(i).getStack().isOf(Items.LIME_STAINED_GLASS_PANE)) continue;
                mc.interactionManager.clickSlot(menu.syncId, i, 0, SlotActionType.PICKUP, player);
                next(3, 30);
                return;
            }
        } else if (phase == 3) { // make sure the item arrived
            if (open) player.closeHandledScreen();
            if (Materials.missing(job.item(), Integer.MAX_VALUE) >= before) { fail(mc, "Item did not arrive"); return; }
            done();
        }
    }

    private static double price(ItemStack stack) {
        var lore = stack.get(DataComponentTypes.LORE);
        if (lore == null) return -1;
        for (var line : lore.lines()) {
            var m = MONEY.matcher(line.getString());
            if (!m.find()) continue;
            double v = Double.parseDouble(m.group(1).replace(",", ""));
            return v * switch (m.group(2).toUpperCase()) { case "K" -> 1e3; case "M" -> 1e6; case "B" -> 1e9; default -> 1; };
        }
        return -1;
    }

    static String money(double v) {
        if (v < 0) return "?";
        if (v >= 1e9) return trim(v / 1e9) + "B";
        if (v >= 1e6) return trim(v / 1e6) + "M";
        return v >= 1e3 ? trim(v / 1e3) + "k" : trim(v);
    }

    private static String trim(double v) { return String.valueOf(Math.round(v * 10) / 10.0).replace(".0", ""); }

    private void next(int to, int delay) { phase = to; wait = delay; timeout = 0; }

    private void done() {
        jobs.poll();
        next(0, 20);
        if (jobs.isEmpty()) status = "Done";
    }

    private void fail(MinecraftClient mc, String why) {
        cancel(); status = why;
        if (mc.player.currentScreenHandler != mc.player.playerScreenHandler) mc.player.closeHandledScreen();
        AutoBuilder.say(mc, why);
    }
}
