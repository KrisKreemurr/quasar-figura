package org.figuramc.figura.mixin.particle;

import net.minecraft.client.particle.ParticleProvider;
import net.minecraft.client.particle.ParticleResources;
import net.minecraft.resources.ResourceKey;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

@Mixin(ParticleResources.class)
public interface ParticleResourcesAccessor {

    // 26.4: one static map, keyed by the particle provider's registry key (same id as the particle type)
    @Accessor("SPRITE_SETS")
    static Map<ResourceKey<ParticleProvider<?>>, ParticleResources.MutableSpriteSet> figura$getSpriteSets() {
        throw new AssertionError();
    }
}
