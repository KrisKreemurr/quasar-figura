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
    private static final String BUILD = "main-pose-1 + portal-pass-1 + gpu-direct-1 + shadow-rate-1 + gpu-replay-1 + auto-cutout-1 + matrix-pool-1 + avatar-rate-2 (shadow pass own build) + gpu-avatars-spike-3 (translucent+cutout) + exit-guard-2 (ends process ~4 s after stop if only idle pool threads remain; else names them at 10 s, ends at 30 s)";
    private static volatile long lastFrame = System.currentTimeMillis();
    private static volatile boolean inWorld;
    private static volatile boolean dumped;
    private static volatile boolean started;
    private static volatile int frames;          // render thread is the only writer
    private static volatile long worldSince;     // when the current world started drawing, 0 = none

    private static volatile long shutdownSince;
    private static volatile boolean shutdownLogged;

    private QuasarFreezeWatchdog() {}

    /// Non-daemon threads still alive after the game stopped: these keep the JVM from exiting.
    private static void logBlockers() {
        StringBuilder sb = new StringBuilder("[Quasar] game stopped 10 s ago; threads keeping Java alive (non-daemon):\n");
        int n = 0;
        for (java.util.Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
            Thread t = e.getKey();
            if (t.isDaemon() || !t.isAlive() || t.getName().equals("DestroyJavaVM")) continue;
            n++;
            sb.append('"').append(t.getName()).append("\" ").append(t.getState())
                    .append(" (thread group: ").append(t.getThreadGroup() == null ? "-" : t.getThreadGroup().getName()).append(")\n");
            StackTraceElement[] st = e.getValue();
            for (int i = 0; i < Math.min(st.length, 25); i++) sb.append("\tat ").append(st[i]).append('\n');
        }
        if (n == 0) sb.append("(none - something else, e.g. a shutdown hook, is holding the exit)\n");
        FiguraMod.LOGGER.error(sb.toString());
    }

    /**
     * exit-guard-2: the names of the non-daemon threads left after the game stopped, if every one of them is an idle
     * thread-pool worker (parked waiting for a task that will never come), else null. Such workers (Immersive
     * Paintings' image executor is the known one) hold the exit forever but have nothing left to do, so ending the
     * process right away loses nothing: the world was saved before the game reported stopping.
     */
    private static String idleBlockersOnly() {
        StringBuilder names = new StringBuilder();
        for (java.util.Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
            Thread t = e.getKey();
            if (t.isDaemon() || !t.isAlive() || t.getName().equals("DestroyJavaVM")) continue;
            Thread.State st = t.getState();
            if (st != Thread.State.WAITING && st != Thread.State.TIMED_WAITING) return null;
            boolean idle = false;
            for (StackTraceElement f : e.getValue()) {
                String m = f.getClassName() + "." + f.getMethodName();
                if (m.equals("java.util.concurrent.ThreadPoolExecutor.getTask")
                        || m.equals("java.util.concurrent.ForkJoinPool.awaitWork")) { idle = true; break; }
            }
            if (!idle) return null;
            if (names.length() > 0) names.append(", ");
            names.append(t.getName());
        }
        return names.toString();
    }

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
            // the game is shutting down (Minecraft.stop ran): not a freeze. Name the threads that keep Java alive,
            // then end the process if it still hasn't exited (the world was saved before this point)
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc != null && !mc.isRunning()) {
                if (shutdownSince == 0) shutdownSince = now;
                long waited = now - shutdownSince;
                if (waited >= 4_000) {
                    String idle = idleBlockersOnly();
                    if (idle != null && !idle.isEmpty()) {
                        String msg = "[Quasar] game stopped; only idle pool threads keep Java alive (" + idle + "); ending the process";
                        FiguraMod.LOGGER.warn(msg);
                        System.err.println(msg);
                        Runtime.getRuntime().halt(0);
                    }
                }
                if (waited >= 10_000 && !shutdownLogged) {
                    shutdownLogged = true;
                    logBlockers();
                }
                if (waited >= 30_000) {
                    String msg = "[Quasar] game stopped 30 s ago but Java is still running (threads above); ending the process";
                    FiguraMod.LOGGER.error(msg);
                    System.err.println(msg);
                    Runtime.getRuntime().halt(0);
                }
                continue;
            }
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
