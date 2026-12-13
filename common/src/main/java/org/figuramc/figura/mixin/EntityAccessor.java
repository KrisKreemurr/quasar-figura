package org.figuramc.figura.mixin;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(Entity.class)
public interface EntityAccessor {

    @Accessor
    Level getLevel();

    /** 26.4: Entity.getId() throws until the entity has an id; this reads the raw field (0 = not assigned). */
    @Accessor("id")
    int figura$getRawId();
}
