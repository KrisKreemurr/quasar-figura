package org.figuramc.figura.quasar;

import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import org.figuramc.figura.config.ConfigManager;
import org.figuramc.figura.config.ConfigType;
import org.figuramc.figura.config.Configs;

import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Quasar MC: Figura's graphics settings as a page of Video Settings (the "Figura" tab Quasium adds to the sidebar,
 * like Meshelium's and Portals' pages). Everything here is about how avatars are drawn; trust, permissions and the
 * wardrobe stay in Figura's own menu. Quasium appends its crowd settings (impostors) under these rows.
 */
public final class QuasarVideoPage {
    private QuasarVideoPage() {}

    /** Called by Quasium's Video Settings screen: adds this page's rows; returns a per-tick hook (none). */
    public static Runnable buildEmbeddedPage(Screen host, Consumer<Component> header, Consumer<AbstractWidget> big,
                                             BiConsumer<AbstractWidget, AbstractWidget> small, Runnable rebuild) {
        header.accept(Component.literal("Figura Avatars"));
        big.accept(toggle(Configs.AVATAR_GPU, "GPU Avatars (Experimental)", GpuAvatars::settingChanged, 310));
        // short labels: the full names (and what each does) are in the tooltips
        small.accept(cycle(Configs.AVATAR_RATE_SELF, "Own Updates"), cycle(Configs.AVATAR_RATE_OTHERS, "Others' Updates"));
        small.accept(cycle(Configs.AVATAR_RATE_SHADOW, "Shadow Updates"), toggle(Configs.AVATAR_GPU_REUSE, "GPU Reuse", null, 150));
        return null;
    }

    private static Button toggle(ConfigType.BoolConfig cfg, String label, Runnable onChange, int width) {
        return Button.builder(boolLabel(cfg, label), b -> {
                    cfg.setValue(Boolean.toString(!cfg.value));
                    ConfigManager.saveConfig();
                    if (onChange != null) onChange.run();
                    b.setMessage(boolLabel(cfg, label));
                })
                .tooltip(Tooltip.create(cfg.tooltip))
                .width(width)
                .build();
    }

    private static Component boolLabel(ConfigType.BoolConfig cfg, String label) {
        MutableComponent c = Component.literal(label + ": ");
        return c.append(Component.translatable(cfg.value ? "options.on" : "options.off"));
    }

    private static Button cycle(ConfigType.EnumConfig cfg, String label) {
        return Button.builder(enumLabel(cfg, label), b -> {
                    cfg.setValue(Integer.toString(cfg.value + 1));
                    ConfigManager.saveConfig();
                    b.setMessage(enumLabel(cfg, label));
                })
                .tooltip(Tooltip.create(cfg.tooltip))
                .width(150)
                .build();
    }

    private static Component enumLabel(ConfigType.EnumConfig cfg, String label) {
        Component value = cfg.value >= 0 && cfg.value < cfg.enumList.size() ? cfg.enumList.get(cfg.value) : Component.literal("?");
        return Component.literal(label + ": ").append(value);
    }
}
