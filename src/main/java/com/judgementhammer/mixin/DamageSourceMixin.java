package com.judgementhammer.mixin;

import com.judgementhammer.Judgement;
import com.judgementhammer.JudgementHammerMod;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Changes the death message text when a player is killed by the Judgement Hammer
 * (a direct hit from its wielder, or the hammer's bonus/splash damage):
 * "X was judged by Y", in red.
 */
@Mixin(DamageSource.class)
public abstract class DamageSourceMixin {
    @Inject(method = "getLocalizedDeathMessage", at = @At("HEAD"), cancellable = true)
    private void judgement_hammer$judged(LivingEntity victim, CallbackInfoReturnable<Component> cir) {
        DamageSource self = (DamageSource) (Object) this;
        Entity cause = self.getEntity();
        if (!(victim instanceof Player) || JudgementHammerMod.JUDGEMENT_HAMMER == null
                || !(cause instanceof LivingEntity attacker)) return;

        boolean hammerHit = self.getDirectEntity() == attacker
                && attacker.getMainHandItem().is(JudgementHammerMod.JUDGEMENT_HAMMER);
        if (hammerHit || self.is(Judgement.JUDGED)) {
            cir.setReturnValue(Component.translatable("death.attack.judged",
                    victim.getDisplayName(), attacker.getDisplayName()).withStyle(ChatFormatting.RED));
        }
    }
}
