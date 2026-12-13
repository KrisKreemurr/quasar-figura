package org.figuramc.figura.mixin.gui;

import net.minecraft.client.gui.components.debug.DebugScreenEntryList;
import net.minecraft.client.gui.components.debug.DebugScreenEntryStatus;
import net.minecraft.client.gui.components.debug.DebugScreenProfile;
import net.minecraft.client.core.registries.ClientRegistries;
import net.minecraft.client.gui.components.debug.DebugScreenEntry;
import net.minecraft.resources.ResourceKey;
import org.figuramc.figura.FiguraMod;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;

@Mixin(DebugScreenEntryList.class)
public class DebugScreenEntryListMixin {
    @Shadow
    private Map<ResourceKey<DebugScreenEntry>, DebugScreenEntryStatus> allStatuses;

    // 26.4: the statuses are keyed by registry key, not by plain id
    private static ResourceKey<DebugScreenEntry> figura$key() {
        return ResourceKey.create(ClientRegistries.DEBUG_SCREEN_ENTRY, FiguraMod.FIGURA_DEBUG_KEY);
    }

    private void setFullDebugStatuses() {
        this.allStatuses.put(figura$key(), DebugScreenEntryStatus.IN_OVERLAY);
    }

    @Inject(method = "loadDefaultProfile", at = @At(value = "FIELD", shift = At.Shift.AFTER, target = "Lnet/minecraft/client/gui/components/debug/DebugScreenEntryList;allStatuses:Ljava/util/Map;"))
    private void injectLoadDefaultProfile(CallbackInfo ci) {
        this.setFullDebugStatuses();
    }

    @Inject(method = "loadProfile", at = @At(value = "FIELD", shift = At.Shift.AFTER, target = "Lnet/minecraft/client/gui/components/debug/DebugScreenEntryList;allStatuses:Ljava/util/Map;"))
    private void injectLoadProfile(DebugScreenProfile debugScreenProfile, CallbackInfo ci) {
        this.setFullDebugStatuses();
    }

    @Inject(method = "rebuildCurrentList", at = @At("HEAD"))
    private void injectSodiumSettings(CallbackInfo ci) {
        if (!this.allStatuses.containsKey(figura$key())) {
            this.allStatuses.put(figura$key(), DebugScreenEntryStatus.IN_OVERLAY);
        }
    }
}
