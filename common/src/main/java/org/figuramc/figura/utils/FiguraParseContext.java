package org.figuramc.figura.utils;

import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.ValidationWrapper;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.level.Level;

/**
 * 26.4: argument parsers (items, particles, blocks...) take a ParseContext instead of a CommandBuildContext or
 * registry access. Scripts parse with the level's registries and features, and no permissions.
 */
public final class FiguraParseContext {
    private FiguraParseContext() {}

    public static ParseContext of(Level level) {
        return new ParseContext.Simple(PermissionSet.NO_PERMISSIONS, level.registryAccess(), level.enabledFeatures(), ValidationWrapper.Provider.IMMEDIATE);
    }
}
