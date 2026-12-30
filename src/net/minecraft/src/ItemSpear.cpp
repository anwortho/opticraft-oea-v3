#include "ItemSpear.h"

#include <cmath>

#include "Enchantment.h"
#include "EnchantmentHelper.h"
#include "EntityLiving.h"
#include "EntityPlayer.h"
#include "ItemStack.h"

namespace
{
constexpr double kPi = 3.14159265358979323846;
constexpr double kDegToRad = kPi / 180.0;
}

ItemSpear::ItemSpear(int id, EnumToolMaterial material)
    : ItemSword(id, material)
{
}

EnumAction ItemSpear::getItemUseAction(ItemStack *)
{
    // Charged lance stance (not blocking and not thrown like a trident).
    return EnumAction::bow;
}

int ItemSpear::getMaxItemUseDuration(ItemStack *)
{
    return 72000;
}

ItemStack *ItemSpear::onItemRightClick(ItemStack *itemstack, World *, EntityPlayer *entityplayer)
{
    if (entityplayer != nullptr)
    {
        entityplayer->setItemInUse(itemstack, getMaxItemUseDuration(itemstack));
    }
    return itemstack;
}

void ItemSpear::onPlayerStoppedUsing(ItemStack *itemstack, World *, EntityPlayer *entityplayer, int timeLeft)
{
    if (entityplayer == nullptr || itemstack == nullptr)
        return;

    const int usedTicks = getMaxItemUseDuration(itemstack) - timeLeft;
    if (usedTicks < 6)
        return;

    int lungeLevel = 0;
    if (Enchantment::lunge != nullptr)
        lungeLevel = EnchantmentHelper::getEnchantmentLevel(Enchantment::lunge->effectId, itemstack);
    if (lungeLevel <= 0 && Enchantment::knockback != nullptr)
        lungeLevel = EnchantmentHelper::getEnchantmentLevel(Enchantment::knockback->effectId, itemstack);

    const float chargeFactor = (usedTicks >= 20) ? 1.0f : (static_cast<float>(usedTicks) / 20.0f);
    const double strength = (0.55 + 0.28 * static_cast<double>(lungeLevel)) * static_cast<double>(chargeFactor);

    const double yawRad = static_cast<double>(entityplayer->rotationYaw) * kDegToRad;
    const double pitchRad = static_cast<double>(entityplayer->rotationPitch) * kDegToRad;
    const double cosPitch = std::cos(pitchRad);

    const double dirX = -std::sin(yawRad) * cosPitch;
    const double dirZ =  std::cos(yawRad) * cosPitch;
    const double dirY = -std::sin(pitchRad) * 0.25;

    entityplayer->motionX += dirX * strength;
    entityplayer->motionZ += dirZ * strength;
    if (entityplayer->onGround)
    {
        entityplayer->motionY += 0.14 + (dirY > 0.0 ? dirY * strength : 0.0);
    }
    else if (dirY > 0.0)
    {
        entityplayer->motionY += dirY * strength * 0.5;
    }

    entityplayer->addExhaustion(0.15f);
    itemstack->damageItem(1, entityplayer);
}

bool ItemSpear::hitEntity(ItemStack *itemstack, EntityLiving *target, EntityLiving *attacker)
{
    const bool result = ItemSword::hitEntity(itemstack, target, attacker);
    if (target == nullptr || attacker == nullptr)
        return result;

    // Direction vector from attacker toward target
    double dx = target->posX - attacker->posX;
    double dy = target->posY - attacker->posY;
    double dz = target->posZ - attacker->posZ;
    const double dist = std::sqrt(dx * dx + dy * dy + dz * dz);
    if (dist > 0.001)
    {
        dx /= dist;
        dy /= dist;
        dz /= dist;
    }

    // Relative closing speed: positive when attacker dashes toward target
    // OR when target rushes into the spear.
    const double rvx = attacker->motionX - target->motionX;
    const double rvy = attacker->motionY - target->motionY;
    const double rvz = attacker->motionZ - target->motionZ;
    const double closingSpeed = rvx * dx + rvy * dy + rvz * dz;

    if (closingSpeed > 0.12)
    {
        double mult = 10.0;
        if (attacker->isPlayer())
        {
            EntityPlayer *player = static_cast<EntityPlayer *>(attacker);
            if (player->isUsingItem())
                mult = 16.0;
        }
        int bonus = static_cast<int>(closingSpeed * mult);
        if (bonus > 18)
            bonus = 18;
        if (bonus > 0)
        {
            target->attackEntityFrom(attacker, bonus);
        }
    }

    return result;
}
