package goshkow.addhead;

import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import io.papermc.paper.threadedregions.scheduler.AsyncScheduler;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler;
import io.papermc.paper.threadedregions.scheduler.RegionScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SchedulersMultithreadingTest {

    private MockedStatic<Bukkit> bukkit;
    private Plugin plugin;
    private GlobalRegionScheduler globalScheduler;
    private AsyncScheduler asyncScheduler;
    private RegionScheduler regionScheduler;
    private BukkitScheduler bukkitScheduler;

    @BeforeEach
    void setUp() {
        plugin = mock(Plugin.class);
        globalScheduler = mock(GlobalRegionScheduler.class);
        asyncScheduler = mock(AsyncScheduler.class);
        regionScheduler = mock(RegionScheduler.class);
        bukkitScheduler = mock(BukkitScheduler.class);

        bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::getGlobalRegionScheduler).thenReturn(globalScheduler);
        bukkit.when(Bukkit::getAsyncScheduler).thenReturn(asyncScheduler);
        bukkit.when(Bukkit::getRegionScheduler).thenReturn(regionScheduler);
        bukkit.when(Bukkit::getScheduler).thenReturn(bukkitScheduler);
    }

    @AfterEach
    void tearDown() {
        bukkit.close();
    }

    @Test
    @SuppressWarnings("unchecked")
    void prefersPaperAsyncSchedulerOverLegacyBukkitScheduler() {
        ScheduledTask task = mock(ScheduledTask.class);
        when(asyncScheduler.runNow(eq(plugin), any(Consumer.class))).thenReturn(task);
        when(asyncScheduler.runDelayed(eq(plugin), any(Consumer.class), eq(1000L), eq(TimeUnit.MILLISECONDS))).thenReturn(task);
        when(asyncScheduler.runAtFixedRate(eq(plugin), any(Consumer.class), eq(0L), eq(50L), eq(TimeUnit.MILLISECONDS))).thenReturn(task);

        Schedulers.Handle immediate = Schedulers.runAsync(plugin, () -> {
        });
        Schedulers.runAsyncLater(plugin, () -> {
        }, 0L);
        Schedulers.runAsyncLater(plugin, () -> {
        }, 20L);
        Schedulers.runAsyncTimer(plugin, () -> {
        }, 0L, 0L);
        immediate.cancel();

        verify(task).cancel();
        verify(asyncScheduler).runDelayed(eq(plugin), any(Consumer.class), eq(1000L), eq(TimeUnit.MILLISECONDS));
        verify(asyncScheduler).runAtFixedRate(eq(plugin), any(Consumer.class), eq(0L), eq(50L), eq(TimeUnit.MILLISECONDS));
        verify(bukkitScheduler, never()).runTaskAsynchronously(any(), any(Runnable.class));
        verify(bukkitScheduler, never()).runTaskLaterAsynchronously(any(), any(Runnable.class), anyLong());
        verify(bukkitScheduler, never()).runTaskTimerAsynchronously(any(), any(Runnable.class), anyLong(), anyLong());
    }

    @Test
    @SuppressWarnings("unchecked")
    void prefersPaperGlobalSchedulerAndHandlesZeroDelaysSafely() {
        ScheduledTask task = mock(ScheduledTask.class);
        when(globalScheduler.run(eq(plugin), any(Consumer.class))).thenReturn(task);
        when(globalScheduler.runDelayed(eq(plugin), any(Consumer.class), eq(10L))).thenReturn(task);
        when(globalScheduler.runAtFixedRate(eq(plugin), any(Consumer.class), eq(1L), eq(1L))).thenReturn(task);

        Schedulers.runGlobalLater(plugin, () -> {
        }, 0L);
        Schedulers.runGlobalLater(plugin, () -> {
        }, 10L);
        Schedulers.runGlobalTimer(plugin, () -> {
        }, 0L, 0L);

        verify(globalScheduler).run(eq(plugin), any(Consumer.class));
        verify(globalScheduler).runDelayed(eq(plugin), any(Consumer.class), eq(10L));
        verify(globalScheduler).runAtFixedRate(eq(plugin), any(Consumer.class), eq(1L), eq(1L));
        verify(globalScheduler, never()).runDelayed(eq(plugin), any(Consumer.class), eq(0L));
        verify(bukkitScheduler, never()).runTask(any(), any(Runnable.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void routesEntityAndSenderTasksToEntityOrGlobalScheduler() {
        Player player = mock(Player.class);
        EntityScheduler entityScheduler = mock(EntityScheduler.class);
        when(player.getScheduler()).thenReturn(entityScheduler);

        CommandSender console = mock(CommandSender.class);

        Schedulers.runForLater(plugin, player, () -> {
        }, 0L);
        Schedulers.runForLater(plugin, player, () -> {
        }, 5L);
        Schedulers.runFor(plugin, (CommandSender) player, () -> {
        });
        Schedulers.runFor(plugin, console, () -> {
        });

        verify(entityScheduler, never()).runDelayed(eq(plugin), any(Consumer.class), isNull(), eq(0L));
        verify(entityScheduler).runDelayed(eq(plugin), any(Consumer.class), isNull(), eq(5L));
        verify(globalScheduler).run(eq(plugin), any(Consumer.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void usesRegionSchedulerForLocationsAndCancelsAllOnShutdown() {
        World world = mock(World.class);
        Location location = new Location(world, 10, 64, 10);

        Schedulers.runAtLater(plugin, location, () -> {
        }, 0L);
        Schedulers.runAtLater(plugin, location, () -> {
        }, 4L);
        Schedulers.cancelAll(plugin);

        verify(regionScheduler).run(eq(plugin), eq(location), any(Consumer.class));
        verify(regionScheduler).runDelayed(eq(plugin), eq(location), any(Consumer.class), eq(4L));
        verify(asyncScheduler).cancelTasks(plugin);
        verify(globalScheduler).cancelTasks(plugin);
        verify(bukkitScheduler).cancelTasks(plugin);
    }

    @Test
    void playerPreferenceServiceHandlesConcurrentReadsAndWrites(@TempDir Path tempDir) throws Exception {
        when(plugin.getDataFolder()).thenReturn(tempDir.toFile());
        when(plugin.isEnabled()).thenReturn(false);

        PlayerPreferenceService service = new PlayerPreferenceService(plugin);
        service.load();

        int threads = 4;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch latch = new CountDownLatch(threads);
        UUID[] ids = new UUID[threads];
        for (int i = 0; i < threads; i++) {
            ids[i] = UUID.randomUUID();
            int index = i;
            executor.submit(() -> {
                try {
                    UUID id = ids[index];
                    service.setChat(id, index % 2 == 0);
                    service.setTab(id, index % 2 != 0);
                    service.setPremiumState(id, index == 0);
                } finally {
                    latch.countDown();
                }
            });
        }
        assertTrue(latch.await(5L, TimeUnit.SECONDS));
        executor.shutdownNow();

        PlayerPreferenceService reloaded = new PlayerPreferenceService(plugin);
        reloaded.load();

        assertTrue(reloaded.isChatEnabled(ids[0]));
        assertFalse(reloaded.isTabEnabled(ids[0]));
        assertTrue(reloaded.isPremiumState(ids[0]));
        assertFalse(reloaded.isChatEnabled(ids[1]));
        assertTrue(reloaded.isTabEnabled(ids[1]));
        assertFalse(reloaded.isPremiumState(ids[1]));
    }

    @Test
    void asyncChatListenerSchedulesSkinRefreshOncePerMessageNotPerViewer() {
        AddHeads addHeads = mock(AddHeads.class);
        SkinService skinService = mock(SkinService.class);
        Player sender = mock(Player.class);
        UUID senderId = UUID.randomUUID();
        when(sender.getUniqueId()).thenReturn(senderId);
        when(sender.getName()).thenReturn("Notch");
        when(addHeads.isChatFeatureEnabled()).thenReturn(true);
        when(addHeads.getChatHeadSpacing()).thenReturn(2);
        when(addHeads.isChatHeadShadowEnabled()).thenReturn(true);
        when(addHeads.shouldRenderChatHeadFor(any(Audience.class))).thenReturn(true);

        AsyncChatEvent event = mock(AsyncChatEvent.class);
        when(event.getPlayer()).thenReturn(sender);
        when(event.renderer()).thenReturn((source, displayName, message, viewer) -> message);

        AsyncChatListener listener = new AsyncChatListener(addHeads, skinService);
        listener.onChat(event);

        ArgumentCaptor<ChatRenderer> rendererCaptor = ArgumentCaptor.forClass(ChatRenderer.class);
        verify(event).renderer(rendererCaptor.capture());

        ChatRenderer wrapped = rendererCaptor.getValue();
        for (int i = 0; i < 20; i++) {
            wrapped.render(sender, Component.text("Notch"), Component.text("hello"), mock(Audience.class));
        }

        verify(skinService, times(1)).refreshLater(senderId, "Notch", 1L);
        verify(skinService, times(1)).refreshLater(senderId, "Notch", 20L);
        verify(skinService, times(1)).refreshLater(senderId, "Notch", 60L);
        verify(skinService, times(1)).getTexture(senderId, "Notch");
    }

    @Test
    void asyncChatListenerSkipsHeadPrefixForConsoleWhenDisabled() {
        AddHeads addHeads = mock(AddHeads.class);
        SkinService skinService = mock(SkinService.class);
        Player sender = mock(Player.class);
        UUID senderId = UUID.randomUUID();
        Audience console = mock(Audience.class);
        when(sender.getUniqueId()).thenReturn(senderId);
        when(sender.getName()).thenReturn("Notch");
        when(addHeads.isChatFeatureEnabled()).thenReturn(true);
        when(addHeads.getChatHeadSpacing()).thenReturn(2);
        when(addHeads.isChatHeadShadowEnabled()).thenReturn(true);
        when(addHeads.shouldRenderChatHeadFor(console)).thenReturn(false);

        Component original = Component.text("hello");
        AsyncChatEvent event = mock(AsyncChatEvent.class);
        when(event.getPlayer()).thenReturn(sender);
        when(event.renderer()).thenReturn((source, displayName, message, viewer) -> message);

        AsyncChatListener listener = new AsyncChatListener(addHeads, skinService);
        listener.onChat(event);

        ArgumentCaptor<ChatRenderer> rendererCaptor = ArgumentCaptor.forClass(ChatRenderer.class);
        verify(event).renderer(rendererCaptor.capture());

        Component consoleOutput = rendererCaptor.getValue().render(sender, Component.text("Notch"), original, console);
        org.junit.jupiter.api.Assertions.assertEquals(original, consoleOutput);
    }
}
