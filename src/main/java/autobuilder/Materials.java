package autobuilder;

import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.schematic.placement.SubRegionPlacement;
import net.minecraft.block.BlockState;
import net.minecraft.block.enums.BedPart;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.block.enums.SlabType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.state.property.Properties;

import java.util.LinkedHashMap;
import java.util.Map;

class Materials {
    /** Total blocks in all enabled placements. Empty if nothing is loaded. */
    static Map<Item, Integer> read() {
        Map<Item, Integer> out = new LinkedHashMap<>();
        for (var placement : DataManager.getSchematicPlacementManager().getAllSchematicsPlacements()) {
            if (!placement.isEnabled()) continue;
            for (String region : placement.getSubRegionBoxes(SubRegionPlacement.RequiredEnabled.PLACEMENT_ENABLED).keySet()) {
                var blocks = placement.getSchematic().getSubRegionContainer(region);
                if (blocks == null) continue;
                var size = blocks.getSize();
                for (int x = 0; x < Math.abs(size.getX()); x++)
                    for (int y = 0; y < Math.abs(size.getY()); y++)
                        for (int z = 0; z < Math.abs(size.getZ()); z++) add(out, blocks.get(x, y, z));
            }
        }
        return out;
    }

    private static void add(Map<Item, Integer> out, BlockState s) {
        Item item = s.getBlock().asItem();
        if (item == Items.AIR) return;
        if (s.contains(Properties.DOUBLE_BLOCK_HALF) && s.get(Properties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER) return;
        if (s.contains(Properties.BED_PART) && s.get(Properties.BED_PART) == BedPart.HEAD) return;
        boolean twoSlabs = s.contains(Properties.SLAB_TYPE) && s.get(Properties.SLAB_TYPE) == SlabType.DOUBLE;
        out.merge(item, twoSlabs ? 2 : 1, Integer::sum);
    }

    static int missing(Item item, int needed) {
        for (var stack : MinecraftClient.getInstance().player.getInventory().getMainStacks())
            if (stack.isOf(item)) needed -= stack.getCount();
        return Math.max(0, needed);
    }
}
