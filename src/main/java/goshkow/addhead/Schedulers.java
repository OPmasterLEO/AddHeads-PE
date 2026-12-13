package goshkow.addhead;

import io.papermc.paper.threadedregions.scheduler.AsyncScheduler;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler;
import io.papermc.paper.threadedregions.scheduler.RegionScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;

import java.util.concurrent.TimeUnit;

public final class Schedulers {

    public interface Handle {
        Handle NONE = () -> {
        };

        void cancel();
    }

    private static final boolean CANVAS = detectCanvas();
    private static final boolean REGIONIZED = CANVAS || detectFolia();

    private Schedulers() {
    }

    public static boolean isFolia() {
        return REGIONIZED;
    }

    public static boolean isCanvas() {
        return CANVAS;
    }

    public static boolean isRegionized() {
        return REGIONIZED;
    }

    public static boolean isOwnedByCurrentRegion(Entity entity) {
        if (entity == null) {
            return false;
        }
        if (!REGIONIZED) {
            return isPrimaryThreadSafe();
        }
        try {
            return Bukkit.isOwnedByCurrentRegion(entity);
        } catch (NoSuchMethodError | UnsupportedOperationException ignored) {
            return isPrimaryThreadSafe();
        }
    }

    public static boolean isOwnedByCurrentRegion(Location location) {
        if (location == null) {
            return false;
        }
        if (!REGIONIZED) {
            return isPrimaryThreadSafe();
        }
        try {
            return Bukkit.isOwnedByCurrentRegion(location);
        } catch (NoSuchMethodError | UnsupportedOperationException ignored) {
            return isPrimaryThreadSafe();
        }
    }

    public static boolean isGlobalTickThread() {
        if (!REGIONIZED) {
            return isPrimaryThreadSafe();
        }
        try {
            return Bukkit.isGlobalTickThread();
        } catch (NoSuchMethodError | UnsupportedOperationException ignored) {
            return isPrimaryThreadSafe();
        }
    }

    public static Handle runGlobal(Plugin plugin, Runnable task) {
        if (plugin == null || task == null) {
            return Handle.NONE;
        }
        try {
            GlobalRegionScheduler scheduler = globalRegionScheduler();
            if (scheduler != null) {
                return wrap(scheduler.run(plugin, ignored -> task.run()));
            }
            return handle(Bukkit.getScheduler().runTask(plugin, task));
        } catch (IllegalPluginAccessException ignored) {
            return Handle.NONE;
        }
    }

    public static Handle runGlobalLater(Plugin plugin, Runnable task, long delayTicks) {
        if (plugin == null || task == null) {
            return Handle.NONE;
        }
        long delay = Math.max(0L, delayTicks);
        try {
            GlobalRegionScheduler scheduler = globalRegionScheduler();
            if (scheduler != null) {
                if (delay <= 0L) {
                    return wrap(scheduler.run(plugin, ignored -> task.run()));
                }
                return wrap(scheduler.runDelayed(plugin, ignored -> task.run(), delay));
            }
            return handle(Bukkit.getScheduler().runTaskLater(plugin, task, delay));
        } catch (IllegalPluginAccessException ignored) {
            return Handle.NONE;
        }
    }

    public static Handle runGlobalTimer(Plugin plugin, Runnable task, long delayTicks, long periodTicks) {
        if (plugin == null || task == null) {
            return Handle.NONE;
        }
        long delay = Math.max(1L, delayTicks);
        long period = Math.max(1L, periodTicks);
        try {
            GlobalRegionScheduler scheduler = globalRegionScheduler();
            if (scheduler != null) {
                return wrap(scheduler.runAtFixedRate(plugin, ignored -> task.run(), delay, period));
            }
            return handle(Bukkit.getScheduler().runTaskTimer(plugin, task, Math.max(0L, delayTicks), period));
        } catch (IllegalPluginAccessException ignored) {
            return Handle.NONE;
        }
    }

    public static Handle runFor(Plugin plugin, Entity entity, Runnable task) {
        if (plugin == null || task == null) {
            return Handle.NONE;
        }
        try {
            EntityScheduler scheduler = entityScheduler(entity);
            if (scheduler != null) {
                return wrap(scheduler.run(plugin, ignored -> task.run(), null));
            }
            return runGlobal(plugin, task);
        } catch (IllegalPluginAccessException ignored) {
            return Handle.NONE;
        }
    }

    public static Handle runFor(Plugin plugin, CommandSender sender, Runnable task) {
        if (sender instanceof Entity entity) {
            return runFor(plugin, entity, task);
        }
        return runGlobal(plugin, task);
    }

    public static void runForIfNeeded(Plugin plugin, Entity entity, Runnable task) {
        if (plugin == null || task == null) {
            return;
        }
        if (entity != null && isOwnedByCurrentRegion(entity)) {
            task.run();
            return;
        }
        runFor(plugin, entity, task);
    }

    public static Handle runForLater(Plugin plugin, Entity entity, Runnable task, long delayTicks) {
        if (plugin == null || task == null) {
            return Handle.NONE;
        }
        long delay = Math.max(0L, delayTicks);
        try {
            EntityScheduler scheduler = entityScheduler(entity);
            if (scheduler != null) {
                if (delay <= 0L) {
                    return wrap(scheduler.run(plugin, ignored -> task.run(), null));
                }
                return wrap(scheduler.runDelayed(plugin, ignored -> task.run(), null, delay));
            }
            return runGlobalLater(plugin, task, delay);
        } catch (IllegalPluginAccessException ignored) {
            return Handle.NONE;
        }
    }

    public static Handle runAt(Plugin plugin, Location location, Runnable task) {
        if (plugin == null || task == null) {
            return Handle.NONE;
        }
        try {
            RegionScheduler scheduler = regionScheduler();
            if (scheduler != null && location != null && location.getWorld() != null) {
                return wrap(scheduler.run(plugin, location, ignored -> task.run()));
            }
            return runGlobal(plugin, task);
        } catch (IllegalPluginAccessException ignored) {
            return Handle.NONE;
        }
    }

    public static Handle runAtLater(Plugin plugin, Location location, Runnable task, long delayTicks) {
        if (plugin == null || task == null) {
            return Handle.NONE;
        }
        long delay = Math.max(0L, delayTicks);
        try {
            RegionScheduler scheduler = regionScheduler();
            if (scheduler != null && location != null && location.getWorld() != null) {
                if (delay <= 0L) {
                    return wrap(scheduler.run(plugin, location, ignored -> task.run()));
                }
                return wrap(scheduler.runDelayed(plugin, location, ignored -> task.run(), delay));
            }
            return runGlobalLater(plugin, task, delay);
        } catch (IllegalPluginAccessException ignored) {
            return Handle.NONE;
        }
    }

    public static Handle runAsync(Plugin plugin, Runnable task) {
        if (plugin == null || task == null) {
            return Handle.NONE;
        }
        try {
            AsyncScheduler scheduler = asyncScheduler();
            if (scheduler != null) {
                return wrap(scheduler.runNow(plugin, ignored -> task.run()));
            }
            return handle(Bukkit.getScheduler().runTaskAsynchronously(plugin, task));
        } catch (IllegalPluginAccessException ignored) {
            return Handle.NONE;
        }
    }

    public static Handle runAsyncLater(Plugin plugin, Runnable task, long delayTicks) {
        if (plugin == null || task == null) {
            return Handle.NONE;
        }
        long delay = Math.max(0L, delayTicks);
        try {
            AsyncScheduler scheduler = asyncScheduler();
            if (scheduler != null) {
                if (delay <= 0L) {
                    return wrap(scheduler.runNow(plugin, ignored -> task.run()));
                }
                return wrap(scheduler.runDelayed(plugin, ignored -> task.run(), toMillis(delay), TimeUnit.MILLISECONDS));
            }
            return handle(Bukkit.getScheduler().runTaskLaterAsynchronously(plugin, task, delay));
        } catch (IllegalPluginAccessException ignored) {
            return Handle.NONE;
        }
    }

    public static Handle runAsyncTimer(Plugin plugin, Runnable task, long delayTicks, long periodTicks) {
        if (plugin == null || task == null) {
            return Handle.NONE;
        }
        long delay = Math.max(0L, delayTicks);
        long period = Math.max(1L, periodTicks);
        try {
            AsyncScheduler scheduler = asyncScheduler();
            if (scheduler != null) {
                return wrap(scheduler.runAtFixedRate(
                        plugin,
                        ignored -> task.run(),
                        delay == 0L ? 0L : toMillis(delay),
                        toMillis(period),
                        TimeUnit.MILLISECONDS
                ));
            }
            return handle(Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, task, delay, period));
        } catch (IllegalPluginAccessException ignored) {
            return Handle.NONE;
        }
    }

    public static void cancelAll(Plugin plugin) {
        if (plugin == null) {
            return;
        }
        AsyncScheduler async = asyncScheduler();
        if (async != null) {
            try {
                async.cancelTasks(plugin);
            } catch (RuntimeException ignored) {
            }
        }
        GlobalRegionScheduler global = globalRegionScheduler();
        if (global != null) {
            try {
                global.cancelTasks(plugin);
            } catch (RuntimeException ignored) {
            }
        }
        if (!REGIONIZED) {
            try {
                org.bukkit.scheduler.BukkitScheduler bukkitScheduler = Bukkit.getScheduler();
                if (bukkitScheduler != null) {
                    bukkitScheduler.cancelTasks(plugin);
                }
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static GlobalRegionScheduler globalRegionScheduler() {
        try {
            return Bukkit.getGlobalRegionScheduler();
        } catch (NoSuchMethodError | RuntimeException ignored) {
            return null;
        }
    }

    private static AsyncScheduler asyncScheduler() {
        try {
            return Bukkit.getAsyncScheduler();
        } catch (NoSuchMethodError | RuntimeException ignored) {
            return null;
        }
    }

    private static RegionScheduler regionScheduler() {
        try {
            return Bukkit.getRegionScheduler();
        } catch (NoSuchMethodError | RuntimeException ignored) {
            return null;
        }
    }

    private static EntityScheduler entityScheduler(Entity entity) {
        if (entity == null) {
            return null;
        }
        try {
            return entity.getScheduler();
        } catch (NoSuchMethodError | RuntimeException ignored) {
            return null;
        }
    }

    private static boolean isPrimaryThreadSafe() {
        try {
            return Bukkit.isPrimaryThread();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static long toMillis(long ticks) {
        return Math.max(1L, ticks * 50L);
    }

    private static Handle handle(org.bukkit.scheduler.BukkitTask task) {
        return task == null ? Handle.NONE : task::cancel;
    }

    private static Handle wrap(ScheduledTask task) {
        return task == null ? Handle.NONE : task::cancel;
    }

    private static boolean detectFolia() {
        return classPresent("io.papermc.paper.threadedregions.RegionizedServer");
    }

    private static boolean detectCanvas() {
        return classPresent("io.canvasmc.canvas.util.TickGuard")
                || classPresent("io.canvasmc.canvas.Config")
                || classPresent("io.canvasmc.canvas.server.ThreadedServer");
    }

    private static boolean classPresent(String className) {
        try {
            Class.forName(className);
            return true;
        } catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }
}
