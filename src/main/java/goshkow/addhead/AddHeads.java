package goshkow.addhead;

import goshkow.addhead.api.AddHeadsProvider;
import goshkow.addhead.api.SkinTexture;
import goshkow.addhead.api.event.AddHeadsReloadEvent;
import goshkow.addhead.api.event.AddHeadsSkinResolvedEvent;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Main plugin bootstrap.
 *
 * <p>AddHeads keeps built-in behavior intentionally narrow:
 * chat decoration plus reusable placeholders for external plugins.</p>
 */
public final class AddHeads extends JavaPlugin {

    private volatile SkinService skinService;
    private volatile SkinSyncListener skinSyncListener;
    private volatile HeadPlaceholderExpansion placeholderExpansion;
    private volatile PlayerPreferenceService preferenceService;
    private volatile LanguageManager languageManager;
    private volatile SettingsSessionService settingsSessionService;
    private volatile SettingsMenu settingsMenu;
    private volatile UpdateCheckerService updateCheckerService;
    private volatile AddHeadsApiProvider apiProvider;
    private volatile PacketEventsTabViewHook packetEventsTabViewHook;
    private volatile TabApiBridge tabApiBridge;
    private final ConcurrentMap<UUID, Component> tabBaseNames = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, Component> tabRenderedNames = new ConcurrentHashMap<>();
    private final Object configLock = new Object();
    private final Object configIoLock = new Object();
    private final Object tabConfigIoLock = new Object();
    private final Object tabBridgeLock = new Object();
    private final AtomicBoolean configSaveScheduled = new AtomicBoolean(false);
    private final AtomicBoolean configDirty = new AtomicBoolean(false);
    private final AtomicBoolean reloadRunning = new AtomicBoolean(false);
    private volatile boolean disabling = false;
    private volatile ConfigSnapshot configSnapshot = ConfigSnapshot.defaults();
    private volatile NamespacedKey tabBaseNameKey;
    private volatile NamespacedKey tabRenderedNameKey;

    @Override
    public void onEnable() {
        disabling = false;
        saveDefaultConfig();
        refreshConfigDefaults();
        refreshConfigSnapshot();
        skinService = new SkinService(this);
        preferenceService = new PlayerPreferenceService(this);
        languageManager = new LanguageManager(this);
        settingsSessionService = new SettingsSessionService();
        settingsMenu = new SettingsMenu(this, settingsSessionService);
        apiProvider = new AddHeadsApiProvider(this);
        tabBaseNameKey = new NamespacedKey(this, "tab_base_name");
        tabRenderedNameKey = new NamespacedKey(this, "tab_rendered_name");
        preferenceService.load();
        languageManager.reload(getLanguageFile());
        getServer().getServicesManager().register(AddHeadsProvider.class, apiProvider, this, ServicePriority.Normal);

        // Decorate the final chat component after external formatters finish their work.
        getServer().getPluginManager().registerEvents(new AsyncChatListener(this, skinService), this);

        skinSyncListener = new SkinSyncListener(this, skinService);
        getServer().getPluginManager().registerEvents(skinSyncListener, this);
        getServer().getPluginManager().registerEvents(new AdminNoticeListener(this), this);
        getServer().getPluginManager().registerEvents(new SettingsMenuListener(this, settingsMenu, settingsSessionService), this);
        skinService.start(getCacheRefreshIntervalTicks());
        if (getServer().getPluginManager().getPlugin("packetevents") != null) {
            packetEventsTabViewHook = new PacketEventsTabViewHook(this);
            if (!packetEventsTabViewHook.start()) {
                packetEventsTabViewHook = null;
            }
        } else {
            getLogger().warning("PacketEvents not found. Falling back to global player-list head rendering.");
        }
        boolean tabReloadNeeded = synchronizeTabPluginConfig();
        startTabApiBridge();
        if (tabReloadNeeded) {
            scheduleTabReload();
        }
        updateCheckerService = new UpdateCheckerService(this);
        updateCheckerService.start();

        // Placeholder outputs are the supported compatibility layer for custom layouts and external plugins.
        if (getServer().getPluginManager().getPlugin("PlaceholderAPI") != null) {
            placeholderExpansion = new HeadPlaceholderExpansion(this);
            boolean registered = placeholderExpansion.register();
            if (registered) {
                getLogger().info("PlaceholderAPI expansion registered successfully.");
            } else {
                getLogger().warning("Failed to register PlaceholderAPI expansion.");
            }
        } else {
            getLogger().warning("PlaceholderAPI not found, placeholder expansion is disabled.");
        }

        if (getServer().getPluginManager().getPlugin("SkinsRestorer") != null) {
            getLogger().info("SkinsRestorer detected, custom skins will be used when available.");
        }

        AddHeadsCommand command = new AddHeadsCommand(this);
        if (getCommand("addhead") != null) {
            getCommand("addhead").setExecutor(command);
            getCommand("addhead").setTabCompleter(command);
        }
    }

    @Override
    public void onDisable() {
        disabling = true;
        SkinSyncListener syncListener = skinSyncListener;
        if (syncListener != null) {
            syncListener.clear();
        }
        SkinService skins = skinService;
        if (skins != null) {
            skins.close();
        }
        UpdateCheckerService updater = updateCheckerService;
        if (updater != null) {
            updater.close();
        }
        PacketEventsTabViewHook hook = packetEventsTabViewHook;
        packetEventsTabViewHook = null;
        if (hook != null) {
            hook.stop();
        }
        synchronized (tabBridgeLock) {
            TabApiBridge bridge = tabApiBridge;
            tabApiBridge = null;
            if (bridge != null) {
                bridge.stop();
            }
        }
        restoreAllTabListNames();
        Schedulers.cancelAll(this);
        if (configDirty.get()) {
            flushConfigToDisk();
        }
        PlayerPreferenceService prefs = preferenceService;
        if (prefs != null) {
            prefs.save();
        }
        AddHeadsApiProvider provider = apiProvider;
        if (provider != null) {
            getServer().getServicesManager().unregister(AddHeadsProvider.class, provider);
        }
        tabBaseNames.clear();
        tabRenderedNames.clear();
    }

    public void reloadPlugin() {
        reloadPlugin(null);
    }

    public void reloadPlugin(Runnable onComplete) {
        if (disabling || !isEnabled()) {
            return;
        }
        if (!reloadRunning.compareAndSet(false, true)) {
            if (onComplete != null) {
                onComplete.run();
            }
            return;
        }
        restoreAllTabListNames(true);

        Schedulers.runAsync(this, () -> {
            try {
                if (disabling || !isEnabled()) {
                    reloadRunning.set(false);
                    return;
                }
                if (configDirty.get()) {
                    flushConfigToDisk();
                }
                YamlConfiguration defaultConfig = loadBundledConfig();
                File configFile = new File(getDataFolder(), "config.yml");
                YamlConfiguration fileConfig;
                synchronized (configIoLock) {
                    fileConfig = YamlConfiguration.loadConfiguration(configFile);
                    if (defaultConfig != null && mergeMissingConfigKeys(fileConfig, defaultConfig)) {
                        try {
                            fileConfig.save(configFile);
                        } catch (IOException exception) {
                            getLogger().warning("Failed to update config.yml with new defaults: " + exception.getMessage());
                        }
                    }
                }
                String serialized = fileConfig.saveToString();
                synchronized (configLock) {
                    try {
                        getConfig().loadFromString(serialized);
                    } catch (Exception exception) {
                        getLogger().warning("Failed to apply reloaded config.yml: " + exception.getMessage());
                    }
                    if (defaultConfig != null) {
                        getConfig().setDefaults(defaultConfig);
                        getConfig().options().copyDefaults(true);
                    }
                    refreshConfigSnapshotLocked();
                }

                PlayerPreferenceService prefs = preferenceService;
                if (prefs != null) {
                    prefs.load();
                }
                LanguageManager languages = languageManager;
                if (languages != null) {
                    languages.reload(getLanguageFile());
                }
                boolean tabReloadNeeded = synchronizeTabPluginConfig();

                if (disabling || !isEnabled()) {
                    reloadRunning.set(false);
                    return;
                }

                Schedulers.runGlobal(this, () -> {
                    try {
                        if (disabling || !isEnabled()) {
                            return;
                        }
                        restartSkinService();
                        UpdateCheckerService updater = updateCheckerService;
                        if (updater != null) {
                            updater.restart();
                        }
                        if (tabApiBridge == null) {
                            startTabApiBridge();
                        }
                        if (tabReloadNeeded) {
                            scheduleTabReload();
                        }
                        for (org.bukkit.entity.Player player : Bukkit.getOnlinePlayers()) {
                            Schedulers.runFor(this, player, () -> {
                                if (disabling || !player.isOnline()) {
                                    return;
                                }
                                captureTabBaseName(player);
                                syncPremiumDefaults(player);
                            });
                        }
                        refreshAllTabListNames();
                        Bukkit.getPluginManager().callEvent(new AddHeadsReloadEvent());
                    } finally {
                        reloadRunning.set(false);
                        if (!disabling && onComplete != null) {
                            onComplete.run();
                        }
                    }
                });
            } catch (RuntimeException exception) {
                reloadRunning.set(false);
                throw exception;
            }
        });
    }

    public void reloadLanguage() {
        if (languageManager != null) {
            languageManager.reload(getLanguageFile());
        }
    }

    public void reloadLanguageAsync(Runnable onComplete) {
        if (languageManager != null) {
            languageManager.reloadAsync(getLanguageFile(), onComplete);
        } else if (onComplete != null) {
            onComplete.run();
        }
    }

    public void setConfigValueAsync(String path, Object value) {
        synchronized (configLock) {
            getConfig().set(path, value);
            refreshConfigSnapshotLocked();
        }
        saveConfigAsync();
    }

    public boolean toggleConfigBooleanAsync(String path, boolean defaultValue) {
        boolean next;
        synchronized (configLock) {
            next = !getConfig().getBoolean(path, defaultValue);
            getConfig().set(path, next);
            refreshConfigSnapshotLocked();
        }
        saveConfigAsync();
        return next;
    }

    public void saveConfigAsync() {
        configDirty.set(true);
        if (!isEnabled()) {
            flushConfigToDisk();
            return;
        }
        if (!configSaveScheduled.compareAndSet(false, true)) {
            return;
        }
        Schedulers.runAsync(this, this::drainConfigSaveQueue);
    }

    private void drainConfigSaveQueue() {
        try {
            while (configDirty.get()) {
                flushConfigToDisk();
            }
        } finally {
            configSaveScheduled.set(false);
            if (configDirty.get() && isEnabled() && configSaveScheduled.compareAndSet(false, true)) {
                Schedulers.runAsync(this, this::drainConfigSaveQueue);
            }
        }
    }

    private void flushConfigToDisk() {
        String serialized;
        synchronized (configLock) {
            configDirty.set(false);
            serialized = getConfig().saveToString();
        }
        synchronized (configIoLock) {
            try {
                Path configPath = new File(getDataFolder(), "config.yml").toPath();
                Path parent = configPath.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(configPath, serialized, StandardCharsets.UTF_8);
            } catch (IOException exception) {
                getLogger().warning("Failed to save config.yml: " + exception.getMessage());
            }
        }
    }

    public void restartSkinService() {
        if (skinService != null) {
            skinService.clear();
            skinService.start(getCacheRefreshIntervalTicks());
        }
    }

    public boolean isChatFeatureEnabled() {
        return configSnapshot.chatEnabled();
    }

    public boolean isPlaceholderFeatureEnabled() {
        return configSnapshot.placeholderEnabled();
    }

    public boolean isTabFeatureEnabled() {
        return configSnapshot.tabEnabled();
    }

    public int getChatHeadSpacing() {
        return configSnapshot.chatHeadSpacing();
    }

    public boolean isChatHeadShadowEnabled() {
        return configSnapshot.chatHeadShadow();
    }

    public boolean isConsoleChatHeadEnabled() {
        return configSnapshot.consoleChatHead();
    }

    public int getTabHeadSpacing() {
        return configSnapshot.tabHeadSpacing();
    }

    public boolean isTabHeadShadowEnabled() {
        return configSnapshot.tabHeadShadow();
    }

    public boolean isPremiumFeatureEnabled() {
        return configSnapshot.premiumEnabled();
    }

    public String getPremiumMode() {
        return configSnapshot.premiumMode();
    }

    public boolean isPremiumDisableChatHeads() {
        return configSnapshot.premiumDisableChatHeads();
    }

    public boolean isPremiumDisableTabHeads() {
        return configSnapshot.premiumDisableTabHeads();
    }

    public String getLanguageFile() {
        return configSnapshot.languageFile();
    }

    public List<String> getAvailableLanguageFiles() {
        return languageManager.getAvailableLanguageFiles();
    }

    public long getCacheRefreshIntervalSeconds() {
        return configSnapshot.cacheRefreshIntervalSeconds();
    }

    public long getCacheRefreshIntervalTicks() {
        return getCacheRefreshIntervalSeconds() * 20L;
    }

    public boolean isUpdateCheckEnabled() {
        return configSnapshot.updateCheckEnabled();
    }

    public long getUpdateCheckIntervalHours() {
        return configSnapshot.updateCheckIntervalHours();
    }

    public long getUpdateCheckIntervalTicks() {
        return getUpdateCheckIntervalHours() * 60L * 60L * 20L;
    }

    public SkinTexture getResolvedSkinTexture(UUID playerId, String playerName) {
        Utils.TextureData texture = Utils.getCurrentTextureData(skinService, playerId, playerName);
        if (texture == null) {
            return null;
        }
        return new SkinTexture(texture.value(), texture.signature());
    }

    public void openSettingsMenu(org.bukkit.entity.Player player) {
        if (settingsMenu != null) {
            settingsMenu.open(player);
        }
    }

    public void reopenSettingsMenuLater(org.bukkit.entity.Player player) {
        if (settingsMenu != null) {
            settingsMenu.reopenLater(player);
        }
    }

    public void cancelSettingsInput(org.bukkit.entity.Player player) {
        if (settingsMenu != null) {
            settingsMenu.cancelPendingInput(player);
        }
    }

    public SkinService getSkinService() {
        return skinService;
    }

    public PlayerPreferenceService getPreferenceService() {
        return preferenceService;
    }

    public LanguageManager getLanguageManager() {
        return languageManager;
    }

    public UpdateCheckerService getUpdateCheckerService() {
        return updateCheckerService;
    }

    public AddHeadsApiProvider getApiProvider() {
        return apiProvider;
    }

    public TabApiBridge getTabApiBridge() {
        return tabApiBridge;
    }

    public String message(String key) {
        return prefix() + languageManager.get(key);
    }

    public String message(String key, Map<String, String> placeholders) {
        return prefix() + languageManager.get(key, placeholders);
    }

    public boolean shouldRenderChatHeadFor(net.kyori.adventure.audience.Audience viewer) {
        if (!(viewer instanceof org.bukkit.entity.Player player)) {
            return isChatFeatureEnabled() && isConsoleChatHeadEnabled();
        }
        return isChatFeatureEnabled() && isChatEnabledFor(player);
    }

    public boolean shouldRenderChatHeadFor(org.bukkit.command.CommandSender viewer) {
        if (!(viewer instanceof org.bukkit.entity.Player player)) {
            return isChatFeatureEnabled() && isConsoleChatHeadEnabled();
        }
        return isChatFeatureEnabled() && isChatEnabledFor(player);
    }

    public boolean shouldRenderTabHeadFor(org.bukkit.entity.Player viewer) {
        return isTabFeatureEnabled() && isTabEnabledFor(viewer);
    }

    public void captureTabBaseName(org.bukkit.entity.Player player) {
        if (player == null) {
            return;
        }
        if (Schedulers.isRegionized() && !Schedulers.isOwnedByCurrentRegion(player)) {
            Schedulers.runFor(this, player, () -> captureTabBaseName(player));
            return;
        }
        UUID playerId = player.getUniqueId();
        Component stored = readStoredTabBaseName(player);
        if (stored != null) {
            tabBaseNames.put(playerId, stored);
            return;
        }

        Component base = resolveCurrentTabBaseName(player);
        tabBaseNames.put(playerId, base);
        writeStoredTabBaseName(player, base);
    }

    public void forgetTabBaseName(UUID playerId) {
        if (playerId != null) {
            tabBaseNames.remove(playerId);
            tabRenderedNames.remove(playerId);
            PacketEventsTabViewHook hook = packetEventsTabViewHook;
            if (hook != null) {
                hook.forgetPlayer(playerId);
            }
        }
    }

    public void refreshTabListName(org.bukkit.entity.Player player) {
        if (player == null) {
            return;
        }
        if (Schedulers.isRegionized() && !Schedulers.isOwnedByCurrentRegion(player)) {
            Schedulers.runFor(this, player, () -> refreshTabListName(player));
            return;
        }
        TabApiBridge bridge = tabApiBridge;
        if (bridge != null && bridge.isManagingTabFormatting()) {
            bridge.refreshTarget(player);
            return;
        }
        PacketEventsTabViewHook hook = packetEventsTabViewHook;
        if (hook != null) {
            hook.refreshEntryForAllViewers(player);
            return;
        }
        Component base = tabBaseNames.computeIfAbsent(player.getUniqueId(), ignored -> {
            Component stored = readStoredTabBaseName(player);
            if (stored != null) {
                return stored;
            }
            Component current = resolveCurrentTabBaseName(player);
            writeStoredTabBaseName(player, current);
            return current;
        });

        if (!shouldRenderTabHeadFor(player)) {
            player.playerListName(base);
            tabRenderedNames.remove(player.getUniqueId());
            clearStoredTabRenderedName(player);
            return;
        }

        Component current = currentTabBaseName(player);
        Component headed = Utils.prependTabHead(
                skinService,
                base,
                player.getUniqueId(),
                player.getName(),
                getTabHeadSpacing(),
                isTabHeadShadowEnabled()
        );
        if (headed.equals(current)) {
            tabRenderedNames.put(player.getUniqueId(), headed);
            writeStoredTabRenderedName(player, headed);
            return;
        }
        tabRenderedNames.put(player.getUniqueId(), headed);
        writeStoredTabRenderedName(player, headed);
        player.playerListName(headed);
    }

    public Schedulers.Handle refreshTabListNameLater(org.bukkit.entity.Player player, long delayTicks) {
        if (player == null) {
            return Schedulers.Handle.NONE;
        }
        return Schedulers.runForLater(this, player, () -> {
            if (player.isOnline()) {
                refreshTabListName(player);
            }
        }, Math.max(0L, delayTicks));
    }

    public void refreshTabView(org.bukkit.entity.Player viewer) {
        if (viewer == null) {
            return;
        }
        TabApiBridge bridge = tabApiBridge;
        if (bridge != null && bridge.isManagingTabFormatting()) {
            bridge.refreshViewer(viewer);
            return;
        }
        PacketEventsTabViewHook hook = packetEventsTabViewHook;
        if (hook != null) {
            hook.refreshViewer(viewer);
            return;
        }
        refreshTabListName(viewer);
    }

    public Schedulers.Handle refreshTabViewLater(org.bukkit.entity.Player viewer, long delayTicks) {
        if (viewer == null) {
            return Schedulers.Handle.NONE;
        }
        return Schedulers.runForLater(this, viewer, () -> {
            if (viewer.isOnline()) {
                refreshTabView(viewer);
            }
        }, Math.max(0L, delayTicks));
    }

    public void refreshAllTabListNames() {
        TabApiBridge bridge = tabApiBridge;
        if (bridge != null && bridge.isManagingTabFormatting()) {
            bridge.refreshAll();
            return;
        }
        PacketEventsTabViewHook hook = packetEventsTabViewHook;
        if (hook != null) {
            hook.refreshAllViewers();
            return;
        }
        for (org.bukkit.entity.Player player : Bukkit.getOnlinePlayers()) {
            Schedulers.runFor(this, player, () -> refreshTabListName(player));
        }
    }

    public void restoreAllTabListNames() {
        restoreAllTabListNames(false);
    }

    private void restoreAllTabListNames(boolean clearCacheAfterRestore) {
        for (org.bukkit.entity.Player player : Bukkit.getOnlinePlayers()) {
            if (Schedulers.isRegionized() && !Schedulers.isOwnedByCurrentRegion(player)) {
                if (!disabling && isEnabled()) {
                    Schedulers.runFor(this, player, () -> restoreTabListName(player, clearCacheAfterRestore));
                }
                continue;
            }
            restoreTabListName(player, clearCacheAfterRestore);
        }
    }

    public void restoreTabListName(org.bukkit.entity.Player player) {
        restoreTabListName(player, false);
    }

    private void restoreTabListName(org.bukkit.entity.Player player, boolean clearBaseCache) {
        if (player == null) {
            return;
        }
        if (Schedulers.isRegionized() && !Schedulers.isOwnedByCurrentRegion(player)) {
            if (!disabling && isEnabled()) {
                Schedulers.runFor(this, player, () -> restoreTabListName(player, clearBaseCache));
            }
            return;
        }
        TabApiBridge bridge = tabApiBridge;
        if (bridge != null && bridge.isManagingTabFormatting()) {
            bridge.clearTarget(player);
        }
        UUID playerId = player.getUniqueId();
        Component base = clearBaseCache ? tabBaseNames.remove(playerId) : tabBaseNames.get(playerId);
        if (base == null) {
            Component stored = readStoredTabBaseName(player);
            base = stored != null ? stored : currentTabBaseName(player);
            if (!clearBaseCache) {
                tabBaseNames.put(playerId, base);
            }
        }
        player.playerListName(base);
        tabRenderedNames.remove(playerId);
        clearStoredTabRenderedName(player);
    }

    Component getKnownTabBaseName(UUID playerId) {
        return playerId == null ? null : tabBaseNames.get(playerId);
    }

    public boolean shouldRenderTabHeadFor(java.util.UUID viewerId) {
        if (viewerId == null) {
            return isTabFeatureEnabled();
        }
        org.bukkit.entity.Player viewer = getServer().getPlayer(viewerId);
        if (viewer == null) {
            if (preferenceService.hasTabPreference(viewerId)) {
                return isTabFeatureEnabled() && preferenceService.isTabEnabled(viewerId);
            }
            return isTabFeatureEnabled();
        }
        return shouldRenderTabHeadFor(viewer);
    }

    public boolean shouldReceiveUpdateNotifications(org.bukkit.entity.Player player) {
        return player != null && (player.isOp() || player.hasPermission("addhead.settings") || player.hasPermission("addhead.reload"));
    }

    public boolean isTabPluginPresent() {
        return getServer().getPluginManager().getPlugin("TAB") != null;
    }

    public boolean isTabApiCompatibilityEnabled() {
        TabApiBridge bridge = tabApiBridge;
        return bridge != null && bridge.isAvailable();
    }

    public boolean isTabFormattingCompatibilityEnabled() {
        TabApiBridge bridge = tabApiBridge;
        return bridge != null && bridge.isManagingTabFormatting();
    }

    private File getTabConfigFile() {
        return new File(new File(getDataFolder().getParentFile(), "TAB"), "config.yml");
    }

    private void startTabApiBridge() {
        synchronized (tabBridgeLock) {
            if (disabling) {
                return;
            }
            if (!isTabFeatureEnabled()) {
                TabApiBridge existing = tabApiBridge;
                tabApiBridge = null;
                if (existing != null) {
                    existing.stop();
                }
                return;
            }
            if (tabApiBridge != null) {
                return;
            }

            TabApiBridge bridge = new TabApiBridge(this);
            if (bridge.start()) {
                tabApiBridge = bridge;
                return;
            }
        }

        if (!isTabPluginPresent()) {
            return;
        }

        Schedulers.runGlobalLater(this, () -> {
            boolean started = false;
            synchronized (tabBridgeLock) {
                if (disabling || !isEnabled() || tabApiBridge != null || !isTabPluginPresent() || !isTabFeatureEnabled()) {
                    return;
                }
                TabApiBridge delayedBridge = new TabApiBridge(this);
                if (delayedBridge.start()) {
                    tabApiBridge = delayedBridge;
                    started = true;
                }
            }
            if (started) {
                refreshAllTabListNames();
            }
        }, 40L);
    }

    private void scheduleTabReload() {
        if (!isTabPluginPresent()) {
            return;
        }
        Schedulers.runGlobalLater(this, () ->
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "tab reload"), 20L);
    }

    public boolean isTabListFormattingLikelyEnabled() {
        if (!isTabPluginPresent()) {
            return false;
        }

        synchronized (tabConfigIoLock) {
            File tabConfigFile = getTabConfigFile();
            if (!tabConfigFile.isFile()) {
                return true;
            }

            YamlConfiguration tabConfig = YamlConfiguration.loadConfiguration(tabConfigFile);
            return tabConfig.getBoolean("tablist-name-formatting.enabled", true);
        }
    }

    public boolean synchronizeTabPluginConfig() {
        if (!isTabPluginPresent() || !isTabFeatureEnabled()) {
            return false;
        }

        synchronized (tabConfigIoLock) {
            File tabConfigFile = getTabConfigFile();
            if (!tabConfigFile.isFile()) {
                return false;
            }

            YamlConfiguration tabConfig = YamlConfiguration.loadConfiguration(tabConfigFile);
            boolean changed = false;

            if (!tabConfig.getBoolean("components.minimessage-support", true)) {
                getLogger().info("TAB MiniMessage support is disabled in TAB's config.yml; AddHeads works with both of TAB's parsers and leaves that setting untouched.");
            }

            boolean disableShadowForHeads = !isTabHeadShadowEnabled();
            if (tabConfig.getBoolean("components.disable-shadow-for-heads", false) != disableShadowForHeads) {
                tabConfig.set("components.disable-shadow-for-heads", disableShadowForHeads);
                changed = true;
            }

            if (!changed) {
                return false;
            }

            try {
                tabConfig.save(tabConfigFile);
                getLogger().info("Synchronized TAB component settings for AddHeads.");
                return true;
            } catch (IOException exception) {
                getLogger().warning("Failed to update TAB config for AddHeads compatibility: " + exception.getMessage());
                return false;
            }
        }
    }

    public boolean toggleChatFor(org.bukkit.entity.Player player) {
        return preferenceService.toggleChat(player.getUniqueId(), isChatEnabledFor(player));
    }

    public boolean toggleTabFor(org.bukkit.entity.Player player) {
        boolean enabled = preferenceService.toggleTab(player.getUniqueId(), isTabEnabledFor(player));
        refreshTabView(player);
        return enabled;
    }

    public boolean toggleAllFor(org.bukkit.entity.Player player) {
        boolean next = !(isChatEnabledFor(player) || isTabEnabledFor(player));
        preferenceService.setBoth(player.getUniqueId(), next);
        refreshTabView(player);
        return next;
    }

    private boolean isChatEnabledFor(org.bukkit.entity.Player player) {
        UUID playerId = player.getUniqueId();
        if (preferenceService.hasChatPreference(playerId)) {
            return preferenceService.isChatEnabled(playerId);
        }
        return !isPremiumSuppressed(player, true);
    }

    private boolean isTabEnabledFor(org.bukkit.entity.Player player) {
        if (!isTabFeatureEnabled()) {
            return false;
        }
        UUID playerId = player.getUniqueId();
        if (preferenceService.hasTabPreference(playerId)) {
            return preferenceService.isTabEnabled(playerId);
        }
        return !isPremiumSuppressed(player, false);
    }

    private boolean isPremiumSuppressed(org.bukkit.entity.Player player, boolean chat) {
        ConfigSnapshot snapshot = configSnapshot;
        if (!snapshot.premiumEnabled()) {
            return false;
        }
        if (!isPremiumPlayer(player)) {
            return false;
        }
        return chat ? snapshot.premiumDisableChatHeads() : snapshot.premiumDisableTabHeads();
    }

    public boolean isPremiumPlayerDetected(org.bukkit.entity.Player player) {
        return isPremiumPlayer(player);
    }

    public void syncPremiumDefaults(org.bukkit.entity.Player player) {
        if (player == null || preferenceService == null) {
            return;
        }

        if (!isPremiumFeatureEnabled()) {
            preferenceService.clearPremiumState(player.getUniqueId());
            return;
        }

        boolean premium = isPremiumPlayer(player);
        UUID playerId = player.getUniqueId();
        boolean hadState = preferenceService.hasPremiumState(playerId);
        boolean previous = hadState && preferenceService.isPremiumState(playerId);
        preferenceService.setPremiumState(playerId, premium);

        if (!premium) {
            return;
        }

        if (!hadState || !previous) {
            ConfigSnapshot snapshot = configSnapshot;
            preferenceService.setChat(playerId, !snapshot.premiumDisableChatHeads());
            preferenceService.setTab(playerId, !snapshot.premiumDisableTabHeads());
            refreshTabView(player);
        }
    }

    public boolean isPerViewerTabRenderingEnabled() {
        return packetEventsTabViewHook != null;
    }

    private boolean isPremiumPlayer(org.bukkit.entity.Player player) {
        ConfigSnapshot snapshot = configSnapshot;
        String mode = snapshot.premiumMode();
        String permission = snapshot.premiumPermission();
        boolean hasPermission = permission != null && !permission.isBlank() && player.hasPermission(permission);

        if ("permission".equalsIgnoreCase(mode)) {
            return hasPermission;
        }

        boolean autoDetected = isPremiumAutoDetected(player);
        if ("auto".equalsIgnoreCase(mode)) {
            return autoDetected;
        }

        if ("auto_permission".equalsIgnoreCase(mode)) {
            return hasPermission || autoDetected;
        }

        return hasPermission || autoDetected;
    }

    private boolean isPremiumAutoDetected(org.bukkit.entity.Player player) {
        if (getServer().getOnlineMode()) {
            return true;
        }

        UUID offlineUuid = UUID.nameUUIDFromBytes(("OfflinePlayer:" + player.getName()).getBytes(StandardCharsets.UTF_8));
        return !offlineUuid.equals(player.getUniqueId());
    }

    private Component currentTabBaseName(org.bukkit.entity.Player player) {
        Component name = player.playerListName();
        return name != null ? name : Component.text(player.getName());
    }

    private Component resolveCurrentTabBaseName(org.bukkit.entity.Player player) {
        Component current = currentTabBaseName(player);
        Component rendered = tabRenderedNames.get(player.getUniqueId());
        if (rendered != null && rendered.equals(current)) {
            Component storedBase = readStoredTabBaseName(player);
            if (storedBase != null) {
                return storedBase;
            }
        }

        Component storedRendered = readStoredTabRenderedName(player);
        if (storedRendered != null && storedRendered.equals(current)) {
            Component storedBase = readStoredTabBaseName(player);
            if (storedBase != null) {
                return storedBase;
            }
        }

        return current;
    }

    private Component readStoredTabBaseName(org.bukkit.entity.Player player) {
        if (tabBaseNameKey == null || player == null) {
            return null;
        }
        String json = player.getPersistentDataContainer().get(tabBaseNameKey, PersistentDataType.STRING);
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return GsonComponentSerializer.gson().deserialize(json);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private void writeStoredTabBaseName(org.bukkit.entity.Player player, Component component) {
        if (tabBaseNameKey == null || player == null || component == null) {
            return;
        }
        try {
            player.getPersistentDataContainer().set(
                    tabBaseNameKey,
                    PersistentDataType.STRING,
                    GsonComponentSerializer.gson().serialize(component)
            );
        } catch (RuntimeException ignored) {
            // Persistent storage is best-effort; in-memory fallback still works.
        }
    }

    private void writeStoredTabRenderedName(org.bukkit.entity.Player player, Component component) {
        if (tabRenderedNameKey == null || player == null || component == null) {
            return;
        }
        try {
            player.getPersistentDataContainer().set(
                    tabRenderedNameKey,
                    PersistentDataType.STRING,
                    GsonComponentSerializer.gson().serialize(component)
            );
        } catch (RuntimeException ignored) {
            // Persistent storage is best-effort; in-memory fallback still works.
        }
    }

    private Component readStoredTabRenderedName(org.bukkit.entity.Player player) {
        if (tabRenderedNameKey == null || player == null) {
            return null;
        }
        String json = player.getPersistentDataContainer().get(tabRenderedNameKey, PersistentDataType.STRING);
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return GsonComponentSerializer.gson().deserialize(json);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private void clearStoredTabRenderedName(org.bukkit.entity.Player player) {
        if (tabRenderedNameKey == null || player == null) {
            return;
        }
        try {
            player.getPersistentDataContainer().remove(tabRenderedNameKey);
        } catch (RuntimeException ignored) {
            // Best effort only.
        }
    }

    private int resolveHeadSpacing(String newPath, String legacyBooleanPath, int defaultValue) {
        Object configured = getConfig().get(newPath);
        if (configured instanceof Number number) {
            return clampHeadSpacing(number.intValue());
        }
        if (configured instanceof String text) {
            try {
                return clampHeadSpacing(Integer.parseInt(text.trim()));
            } catch (NumberFormatException ignored) {
                // Fall back to legacy value or default.
            }
        }

        if (getConfig().isBoolean(legacyBooleanPath)) {
            return getConfig().getBoolean(legacyBooleanPath) ? defaultValue : 0;
        }
        return clampHeadSpacing(defaultValue);
    }

    private int clampHeadSpacing(int value) {
        return Math.max(0, Math.min(10, value));
    }

    public void fireSkinResolvedEvent(UUID playerId, String playerName, Utils.TextureData textureData) {
        if (disabling || !isEnabled() || playerId == null || textureData == null || textureData.value() == null || textureData.value().isBlank()) {
            return;
        }
        SkinTexture texture = new SkinTexture(textureData.value(), textureData.signature());
        Schedulers.runGlobal(this, () -> {
            if (!disabling && isEnabled()) {
                Bukkit.getPluginManager().callEvent(new AddHeadsSkinResolvedEvent(playerId, playerName, texture));
            }
        });
    }

    private String prefix() {
        return configSnapshot.prefix();
    }

    private void refreshConfigSnapshot() {
        synchronized (configLock) {
            refreshConfigSnapshotLocked();
        }
    }

    private void refreshConfigSnapshotLocked() {
        org.bukkit.configuration.file.FileConfiguration config = getConfig();
        long seconds = config.getLong("cache-refresh-interval-seconds", -1L);
        if (seconds < 0L) {
            seconds = config.getLong("skin-refresh-interval-seconds", -1L);
        }
        if (seconds < 0L) {
            seconds = config.getLong("tab.refresh-interval-seconds", -1L);
        }
        if (seconds < 0L) {
            long ticks = config.getLong("skin-refresh-interval-ticks", 1200L);
            seconds = Math.max(1L, Math.round(ticks / 20.0d));
        }
        if (seconds < 0L) {
            seconds = 60L;
        }

        String rawPrefix = config.getString("messages.prefix", "&b[AddHeads] &r");
        String translatedPrefix = Utils.translateLegacyColors(rawPrefix != null ? rawPrefix : "&b[AddHeads] &r");

        configSnapshot = new ConfigSnapshot(
                config.getBoolean("chat", true),
                config.getBoolean("placeholder", true),
                config.getBoolean("tab.enabled", true),
                resolveHeadSpacing("formatting.chat-head-spacing", "formatting.chat-head-space", 2),
                config.getBoolean("formatting.chat-head-shadow", true),
                config.getBoolean("formatting.console-chat-head", false),
                resolveHeadSpacing("formatting.tab-head-spacing", "formatting.tab-head-space", 2),
                config.getBoolean("formatting.tab-head-shadow", false),
                config.getBoolean("premium.enabled", false),
                config.getString("premium.mode", "auto_permission"),
                config.getString("premium.permission", "addhead.premium"),
                config.getBoolean("premium.disable-chat-heads", false),
                config.getBoolean("premium.disable-tab-heads", true),
                config.getString("language.file", "en-us.yml"),
                translatedPrefix,
                Math.max(1L, seconds),
                config.getBoolean("update-check.enabled", true),
                Math.max(1L, config.getLong("update-check.interval-hours", 6L))
        );
    }

    private record ConfigSnapshot(
            boolean chatEnabled,
            boolean placeholderEnabled,
            boolean tabEnabled,
            int chatHeadSpacing,
            boolean chatHeadShadow,
            boolean consoleChatHead,
            int tabHeadSpacing,
            boolean tabHeadShadow,
            boolean premiumEnabled,
            String premiumMode,
            String premiumPermission,
            boolean premiumDisableChatHeads,
            boolean premiumDisableTabHeads,
            String languageFile,
            String prefix,
            long cacheRefreshIntervalSeconds,
            boolean updateCheckEnabled,
            long updateCheckIntervalHours
    ) {
        private static ConfigSnapshot defaults() {
            return new ConfigSnapshot(
                    true,
                    true,
                    true,
                    2,
                    true,
                    false,
                    2,
                    false,
                    false,
                    "auto_permission",
                    "addhead.premium",
                    false,
                    true,
                    "en-us.yml",
                    Utils.translateLegacyColors("&b[AddHeads] &r"),
                    60L,
                    true,
                    6L
            );
        }
    }

    private void refreshConfigDefaults() {
        File configFile = new File(getDataFolder(), "config.yml");
        YamlConfiguration fileConfig = YamlConfiguration.loadConfiguration(configFile);
        YamlConfiguration defaultConfig = loadBundledConfig();
        if (defaultConfig == null) {
            return;
        }

        if (mergeMissingConfigKeys(fileConfig, defaultConfig)) {
            try {
                fileConfig.save(configFile);
            } catch (IOException exception) {
                getLogger().warning("Failed to update config.yml with new defaults: " + exception.getMessage());
            }
        }
        getConfig().setDefaults(defaultConfig);
        getConfig().options().copyDefaults(true);
    }

    private YamlConfiguration loadBundledConfig() {
        try (InputStream in = getResource("config.yml")) {
            if (in == null) {
                return null;
            }
            return YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8));
        } catch (Exception exception) {
            getLogger().warning("Failed to load bundled config defaults: " + exception.getMessage());
            return null;
        }
    }

    private boolean mergeMissingConfigKeys(YamlConfiguration target, ConfigurationSection templateSection) {
        return mergeMissingConfigKeys(target, templateSection, "");
    }

    private boolean mergeMissingConfigKeys(YamlConfiguration target, ConfigurationSection templateSection, String path) {
        boolean changed = false;
        for (String key : templateSection.getKeys(false)) {
            String fullPath = path.isEmpty() ? key : path + "." + key;
            Object templateValue = templateSection.get(key);
            if (templateValue instanceof ConfigurationSection) {
                if (!target.isConfigurationSection(fullPath)) {
                    if (target.contains(fullPath)) {
                        target.set(fullPath, null);
                    }
                    target.createSection(fullPath);
                    changed = true;
                }
                ConfigurationSection childSection = templateSection.getConfigurationSection(key);
                if (childSection != null) {
                    changed |= mergeMissingConfigKeys(target, childSection, fullPath);
                }
                continue;
            }

            if (!target.contains(fullPath)) {
                target.set(fullPath, templateValue);
                changed = true;
            }
        }
        return changed;
    }
}
