package org.figuramc.figura.quasar;

import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import org.figuramc.figura.FiguraMod;
import org.figuramc.figura.avatar.Avatar;
import org.figuramc.figura.avatar.AvatarManager;
import org.figuramc.figura.utils.FiguraClientCommandSource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Quasar MC test crowd: {@code /figura crowd 10|30|50|70|100} spawns client-only fake players around you, each with
 * its own copy of your avatar (own scripts, physics and caches, like real players), walking in rings so animation and
 * jiggle keep running. {@code /figura crowd clear} removes them. Nothing is sent to the server. For measuring avatar
 * cost per crowd size.
 */
public final class AvatarCrowd {
    private AvatarCrowd() {}

    private static final class Member {
        RemotePlayer player;
        UUID id;
        double radius, angle, speed;
    }

    private static final List<Member> MEMBERS = new ArrayList<>();
    private static ClientLevel level;
    private static Vec3 center;
    private static int nextId = -2_000_000;

    public static boolean active() {
        return !MEMBERS.isEmpty();
    }

    public static LiteralArgumentBuilder<FiguraClientCommandSource> getCommand() {
        // literals only: argument nodes are unsafe under 26.4's client command merge
        LiteralArgumentBuilder<FiguraClientCommandSource> root = LiteralArgumentBuilder.literal("crowd");
        for (int n : new int[]{10, 30, 50, 70, 100}) {
            root.then(LiteralArgumentBuilder.<FiguraClientCommandSource>literal(Integer.toString(n)).executes(ctx -> {
                String error = spawn(n);
                if (error != null) {
                    ctx.getSource().figura$sendError(Component.literal(error));
                    return 0;
                }
                ctx.getSource().figura$sendFeedback(Component.literal("Spawned a test crowd of " + n + " (client only). /figura crowd clear removes it."));
                return 1;
            }));
        }
        root.then(LiteralArgumentBuilder.<FiguraClientCommandSource>literal("clear").executes(ctx -> {
            int n = MEMBERS.size();
            clear();
            ctx.getSource().figura$sendFeedback(Component.literal("Removed " + n + " crowd members."));
            return 1;
        }));
        return root;
    }

    private static String spawn(int count) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) return "Not in a world";
        Avatar own = AvatarManager.getAvatarForPlayer(FiguraMod.getLocalPlayerUUID());
        if (own == null || own.nbt == null) return "Load your avatar first";
        CompoundTag nbt = own.nbt;
        clear();
        level = mc.level;
        center = mc.player.position();
        for (int i = 0; i < count; i++) {
            Member m = new Member();
            m.id = UUID.randomUUID(); // version 4: Figura treats it as a real player
            RemotePlayer p = new RemotePlayer(level, new GameProfile(m.id, "Crowd" + (i + 1)));
            p.setId(nextId--);
            // rings of 8: radius 3, 5, 7, ... blocks, alternate rings walk the other way
            int ring = i / 8;
            m.radius = 3 + ring * 2;
            m.angle = (i % 8) * (Math.PI * 2 / 8) + ring * 0.4;
            m.speed = (ring % 2 == 0 ? 1 : -1) * 0.2 / m.radius; // ~0.2 blocks per tick, about walking speed
            Vec3 pos = ground(m);
            p.snapTo(pos.x, pos.y, pos.z, yaw(m), 0f);
            p.yHeadRot = p.yBodyRot = yaw(m);
            m.player = p;
            // trusted like a friend (High): avatars may then hide the vanilla body etc.; with a Low default trust the
            // copies drew the vanilla player under every avatar (two bodies each)
            org.figuramc.figura.permissions.PermissionManager.setTemporary(m.id,
                    org.figuramc.figura.permissions.Permissions.Category.HIGH);
            AvatarManager.setAvatar(m.id, nbt);
            AvatarManager.markLocalOnly(m.id); // after setAvatar (it clears the mark): no backend lookup
            level.addEntity(p);
            MEMBERS.add(m);
        }
        return null;
    }

    /** Called every client tick (FiguraMod.tick). */
    public static void tick() {
        if (MEMBERS.isEmpty()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level != level) { // world closed or changed: the entities are gone with it
            forget();
            return;
        }
        for (Member m : MEMBERS) {
            m.angle += m.speed;
            Vec3 pos = ground(m);
            float yaw = yaw(m);
            // the same path server movement takes: smooth between ticks, and the walk animation follows
            m.player.moveOrInterpolateTo(pos, yaw, 0f);
            m.player.lerpHeadTo(yaw);
        }
    }

    private static Vec3 ground(Member m) {
        double x = center.x + Math.cos(m.angle) * m.radius;
        double z = center.z + Math.sin(m.angle) * m.radius;
        int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, (int) Math.floor(x), (int) Math.floor(z));
        return new Vec3(x, y, z);
    }

    /** facing along the ring, in the walking direction */
    private static float yaw(Member m) {
        double dx = -Math.sin(m.angle) * Math.signum(m.speed);
        double dz = Math.cos(m.angle) * Math.signum(m.speed);
        return (float) Math.toDegrees(Math.atan2(-dx, dz));
    }

    public static void clear() {
        if (level != null && Minecraft.getInstance().level == level) {
            for (Member m : MEMBERS) level.removeEntity(m.player.getId(), Entity.RemovalReason.DISCARDED);
        }
        forget();
    }

    private static void forget() {
        for (Member m : MEMBERS) {
            AvatarManager.forgetLocalOnly(m.id);
            org.figuramc.figura.permissions.PermissionManager.removeTemporary(m.id);
        }
        MEMBERS.clear();
        level = null;
    }
}
