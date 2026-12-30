#pragma once

#include "ItemSword.h"

// Melee Spear (distinct from Trident: NOT thrown).
// Supports two combat mechanics:
// 1. Lunge dash on releasing a charged Use press (stronger with Lunge enchantment).
// 2. Couched Lance stance while holding Use: damage scales with relative closing
//    speed between player and target (faster dash or enemy rushing into the spear).
class ItemSpear : public ItemSword
{
public:
    ItemSpear(int id, EnumToolMaterial material);

    EnumAction getItemUseAction(ItemStack *itemstack) override;
    int getMaxItemUseDuration(ItemStack *itemstack) override;
    ItemStack *onItemRightClick(ItemStack *itemstack, World *world, EntityPlayer *entityplayer) override;
    void onPlayerStoppedUsing(ItemStack *itemstack, World *world, EntityPlayer *entityplayer, int timeLeft) override;
    bool hitEntity(ItemStack *itemstack, EntityLiving *target, EntityLiving *attacker) override;
};
