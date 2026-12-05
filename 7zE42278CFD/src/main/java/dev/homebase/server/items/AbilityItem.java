package dev.homebase.server.items;

import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.text.Text;

/** Custom ability items. Identity lives in item data. WARD/PHANTOM/WILD/BEAM_BOW/HEART = Strength SMP, NULL_HORN = Unstable SMP. */
public enum AbilityItem {
    WARD_SWORD("ward_sword", "Ward Sword", Items.NETHERITE_SWORD, 0x55FFFF),
    PHANTOM_DAGGERS("phantom_daggers", "Phantom Daggers", Items.AMETHYST_SHARD, 0xA06BFF),
    WILD_SWORD("wild_sword", "Wild Sword", Items.DIAMOND_SWORD, 0x55FF55),
    BEAM_BOW("beam_bow", "Raycast Bow", Items.BOW, 0xFFFFFF),
    HEART("heart", "Heart", Items.RED_DYE, 0xFF5555),
    NULL_HORN("null_horn", "Null Horn", Items.GOAT_HORN, 0x9A55FF);

    private static final String KEY = "homebase_item";
    public final String id, display; public final Item base; public final int color;
    AbilityItem(String id, String display, Item base, int color) { this.id = id; this.display = display; this.base = base; this.color = color; }

    public ItemStack create() {
        ItemStack s = new ItemStack(base);
        NbtCompound n = new NbtCompound();
        n.putString(KEY, id);
        s.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(n));
        s.set(DataComponentTypes.CUSTOM_NAME, Text.literal(display).styled(st -> st.withColor(color).withItalic(false)));
        s.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
        return s;
    }

    public static AbilityItem of(ItemStack s) {
        if (s == null || s.isEmpty()) return null;
        NbtComponent c = s.get(DataComponentTypes.CUSTOM_DATA);
        if (c == null) return null;
        String id = c.copyNbt().getString(KEY, "");
        for (AbilityItem a : values()) if (a.id.equals(id)) return a;
        return null;
    }
}
