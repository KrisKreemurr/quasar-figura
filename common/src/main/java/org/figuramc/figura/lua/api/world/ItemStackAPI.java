package org.figuramc.figura.lua.api.world;

import net.minecraft.client.Minecraft;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.component.TypedDataComponent;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.*;
import org.figuramc.figura.lua.LuaWhitelist;
import org.figuramc.figura.lua.NbtToLua;
import org.figuramc.figura.lua.ReadOnlyLuaTable;
import org.figuramc.figura.lua.docs.LuaFieldDoc;
import org.figuramc.figura.lua.docs.LuaMethodDoc;
import org.figuramc.figura.lua.docs.LuaTypeDoc;
import org.figuramc.figura.utils.LuaUtils;
import org.luaj.vm2.LuaTable;

import java.util.*;

@LuaWhitelist
@LuaTypeDoc(
        name = "ItemStack",
        value = "itemstack"
)
public class ItemStackAPI {

    public final ItemStack itemStack;

    /**
     * Checks whether the given ItemStack is null, empty. If it is, returns air. If it isn't,
     * returns a new ItemStack for that item.
     * @param itemStack The ItemStack to check if it's a valid stack.
     * @return Null if the stack was invalid, or a wrapper for the stack if it was valid.
     */
    // Quasar MC item-event-1: the item handed to ITEM_RENDER by the render hooks. Null when the avatar doesn't listen to
    // the event (itemRenderEvent then draws the item normally), so the NBT -> Lua conversion is skipped; otherwise the
    // wrapper of an equal stack (same item, count and components) from a recent frame is reused. Render thread only.
    private static final int RENDER_CACHE = 4;
    private static final ItemStack[] renderKeys = new ItemStack[RENDER_CACHE];
    private static final ItemStackAPI[] renderValues = new ItemStackAPI[RENDER_CACHE];
    private static int renderNext;

    public static ItemStackAPI forRender(org.figuramc.figura.avatar.Avatar avatar, ItemStack itemStack) {
        if (avatar == null || !avatar.wantsItemRender())
            return null;
        if (itemStack == null || itemStack.isEmpty())
            return verify(itemStack);
        for (int i = 0; i < RENDER_CACHE; i++) {
            ItemStack key = renderKeys[i];
            if (key != null && key.getCount() == itemStack.getCount() && ItemStack.isSameItemSameComponents(key, itemStack))
                return renderValues[i];
        }
        ItemStackAPI api = verify(itemStack.copy());
        int slot = renderNext;
        renderNext = (slot + 1) % RENDER_CACHE;
        renderKeys[slot] = api.itemStack;
        renderValues[slot] = api;
        return api;
    }

    public static ItemStackAPI verify(ItemStack itemStack) {
        if (itemStack == null || itemStack == ItemStack.EMPTY)
            itemStack = Items.AIR.getDefaultInstance();
        return new ItemStackAPI(itemStack);
    }

    @LuaWhitelist
    @LuaFieldDoc("itemstack.id")
    public final String id;
    @LuaWhitelist
    @LuaFieldDoc("itemstack.tag")
    public final LuaTable tag;

    public ItemStackAPI(ItemStack itemStack, LuaTable tag) {
        this.itemStack = itemStack;
        this.id = BuiltInRegistries.ITEM.getKey(itemStack.getItem()).toString();
        this.tag = tag;
    }

    public ItemStackAPI(ItemStack itemStack) {
        this.itemStack = itemStack;
        this.id = BuiltInRegistries.ITEM.getKey(itemStack.getItem()).toString();
        LuaTable tag = itemStack.getComponents() != DataComponentMap.EMPTY ? (LuaTable) NbtToLua.convert(NbtToLua.convertToNbt(itemStack.getComponents())) : new LuaTable();
        LuaUtils.addLegacyNbtNames(tag, tag);
        this.tag = new ReadOnlyLuaTable(tag);
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.get_id")
    public String getID() {
        return id;
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.get_tag")
    public LuaTable getTag() {
        return tag;
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.get_count")
    public int getCount() {
        return itemStack.getCount();
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.get_damage")
    public int getDamage() {
        return itemStack.getDamageValue();
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.get_pop_time")
    public int getPopTime() {
        return itemStack.getPopTime();
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.has_glint")
    public boolean hasGlint() {
        return itemStack.hasFoil();
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.get_tags")
    public List<String> getTags() {
        List<String> list = new ArrayList<>();

        Registry<Item> registry = WorldAPI.getCurrentWorld().registryAccess().lookupOrThrow(Registries.ITEM);
        Optional<ResourceKey<Item>> key = registry.getResourceKey(itemStack.getItem());

        if (key.isEmpty())
            return list;

        for (TagKey<Item> itemTagKey : registry.getOrThrow(key.get()).tags().toList())
            list.add(itemTagKey.location().toString());

        return list;
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.is_block_item")
    public boolean isBlockItem() {
        return itemStack.getItem() instanceof BlockItem;
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.is_food")
    public boolean isFood() {
        return itemStack.getComponents().has(DataComponents.FOOD);
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.get_use_action")
    public String getUseAction() {
        return itemStack.getUseAnimation().name();
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.get_name")
    public String getName() {
        return itemStack.getHoverName().getString();
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.get_max_count")
    public int getMaxCount() {
        return itemStack.getMaxStackSize();
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.get_rarity")
    public String getRarity() {
        return itemStack.getRarity().name();
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.is_enchantable")
    public boolean isEnchantable() {
        return itemStack.isEnchantable();
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.get_max_damage")
    public int getMaxDamage() {
        return itemStack.getMaxDamage();
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.is_damageable")
    public boolean isDamageable() {
        return itemStack.isDamageableItem();
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.is_stackable")
    public boolean isStackable() {
        return itemStack.isStackable();
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.get_repair_cost")
    public int getRepairCost() {
        return itemStack != null && itemStack != ItemStack.EMPTY && itemStack.getComponents().has(DataComponents.REPAIR_COST) ? itemStack.get(DataComponents.REPAIR_COST).intValue() : 0;
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.get_use_duration")
    public int getUseDuration() {
        return itemStack.getUseDuration(Minecraft.getInstance().player);
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.to_stack_string")
    public String toStackString() {
        ItemStack stack = itemStack;
        String ret = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        String components = LuaUtils.getItemStackString(stack);
        if (!components.isEmpty())
            ret += components;

        return ret;
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.is_armor")
    public boolean isArmor() {
        return itemStack.getItem().components().has(DataComponents.EQUIPPABLE);
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.is_tool")
    public boolean isTool() {
        return itemStack.getItem().components().has(DataComponents.TOOL);
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.get_equipment_slot")
    public String getEquipmentSlot() {
        return Minecraft.getInstance().player.getEquipmentSlotForItem(itemStack).name();
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.copy")
    public ItemStackAPI copy() {
        return new ItemStackAPI(itemStack.copy(), this.tag);
    }

    @LuaWhitelist
    @LuaMethodDoc("itemstack.get_blockstate")
    public BlockStateAPI getBlockstate() {
        return itemStack.getItem() instanceof BlockItem blockItem ? new BlockStateAPI(blockItem.getBlock().defaultBlockState(), null) : null;
    }

    @LuaWhitelist
    public boolean __eq(ItemStackAPI other) {
        if (this == other)
            return true;

        ItemStack t = this.itemStack;
        ItemStack o = other.itemStack;
        if (t.getCount() != o.getCount())
            return false;
        if (!t.is(o.getItem()))
            return false;

        DataComponentMap tag1 = t.getComponents();
        DataComponentMap tag2 = o.getComponents();
        if (tag1 == null && tag2 != null)
            return false;

        return tag1 == null || tag1.equals(tag2);
    }

    @LuaWhitelist
    public Object __index(String arg) {
        if (arg == null) return null;
        return switch (arg) {
            case "id" -> id;
            case "tag" -> tag;
            default -> null;
        };
    }

    @Override
    public String toString() {
        return id + " x" + getCount() + " (ItemStack)";
    }
}
