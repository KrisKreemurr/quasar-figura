package org.figuramc.figura.quasar;

import org.figuramc.figura.FiguraMod;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;

/**
 * Quasar MC: writes every thread's stack to the log when the game stops drawing frames while in a world.
 *
 * <p>Some players' games freeze with Figura installed and leave no crash report (the game hangs instead of
 * crashing). Getting a thread dump otherwise needs a terminal and the right JDK tools; this puts the same
 * information into latest.log by itself, so the log alone shows where the game is stuck.</p>
 *
 * <p>{@link #frame()} is called at the end of every frame (MinecraftMixin, runTick RETURN). A daemon thread
 * checks every 2 s; after {@link #STALL_MS} without a frame while a world is loaded it logs one dump per freeze.</p>
 */
public final class QuasarFreezeWatchdog {
    private static final long STALL_MS = 10_000;
    /// Quasar MC: bumped with fixes that matter for freeze reports, so a log shows which jar the player runs
    private static final String BUILD = "skin-fast-2 + gpu-avatars-spike-2 (file figura-gpu, F3 status line)";
    private static volatile long lastFrame = System.currentTimeMillis();
    private static volatile boolean inWorld;
    private static volatile boolean dumped;
    private static volatile boolean started;
    private static volatile int frames;          // render thread is the only writer
    private static volatile long worldSince;     // when the current world started drawing, 0 = none

    private QuasarFreezeWatchdog() {}

    /** Render thread, end of every frame. */
    public static void frame() {
        lastFrame = System.currentTimeMillis();
        inWorld = net.minecraft.client.Minecraft.getInstance().level != null;
        frames++;
        if (inWorld && worldSince == 0) worldSince = lastFrame;
        else if (!inWorld) worldSince = 0;
        if (dumped) {
            dumped = false;
            FiguraMod.LOGGER.warn("[Quasar] frames resumed after a freeze");
        }
        if (!started) start();
    }

    private static synchronized void start() {
        if (started) return;
        started = true;
        Thread t = new Thread(QuasarFreezeWatchdog::run, "Quasar Freeze Watchdog");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
        FiguraMod.LOGGER.info("[Quasar] freeze watchdog armed (dumps all threads to this log after {} s without a frame) [build: {}]", STALL_MS / 1000, BUILD);
    }

    private static void run() {
        int lastFrames = frames;
        long lastBeat = System.currentTimeMillis();
        while (true) {
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                return;
            }
            long now = System.currentTimeMillis();
            // heartbeat for the first 2 minutes in a world: tells "game loop still running, only the picture froze"
            // (frame count keeps growing) apart from "render loop stuck" (no-frame lines) and "whole game stuck"
            // (nothing at all after joining)
            long since = worldSince;
            if (since != 0 && now - since < 120_000 && now - lastBeat >= 10_000) {
                int f = frames;
                String beat = "[Quasar] heartbeat: " + (f - lastFrames) + " frames in the last " + (now - lastBeat) / 1000
                        + " s, " + (now - since) / 1000 + " s into the world";
                FiguraMod.LOGGER.info(beat);
                System.err.println(beat);
                lastFrames = f;
                lastBeat = now;
            } else if (since == 0 || now - since >= 120_000) {
                lastFrames = frames;
                lastBeat = now;
            }
            long stalled = now - lastFrame;
            if (!inWorld || stalled < STALL_MS) continue;
            // a plain line first: needs no safepoint, so it shows up even if the dump below can't run (a JVM-wide
            // hang blocks thread dumps), and repeats while the freeze lasts so a killed game still shows how long
            if (!dumped || (stalled / 1000) % 10 < 2) { // first time, then about every 10 s
                String alive = "[Quasar] no frame for " + stalled / 1000 + " s while in a world (watchdog alive)";
                FiguraMod.LOGGER.error(alive);
                System.err.println(alive);
            }
            if (dumped) continue;
            dumped = true;
            Thread dumper = new Thread(QuasarFreezeWatchdog::dump, "Quasar Freeze Dump");
            dumper.setDaemon(true);
            dumper.start();
        }
    }

    private static void dump() {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("[Quasar] thread dump follows (send this log to the pack developer)\n");
            for (ThreadInfo info : ManagementFactory.getThreadMXBean().dumpAllThreads(true, true)) {
                sb.append('"').append(info.getThreadName()).append("\" ").append(info.getThreadState());
                if (info.getLockName() != null) sb.append(" on ").append(info.getLockName());
                if (info.getLockOwnerName() != null) sb.append(" owned by \"").append(info.getLockOwnerName()).append('"');
                if (info.isInNative()) sb.append(" (in native)");
                sb.append('\n');
                // ThreadInfo.toString() cuts stacks at 8 frames: print all of them
                for (StackTraceElement e : info.getStackTrace()) sb.append("\tat ").append(e).append('\n');
                sb.append('\n');
            }
            FiguraMod.LOGGER.error(sb.toString());
            System.err.println(sb); // also to the launcher's console, in case the log file isn't flushed
        } catch (Throwable t) {
            FiguraMod.LOGGER.error("[Quasar] freeze watchdog could not dump threads", t);
        }
    }
}
