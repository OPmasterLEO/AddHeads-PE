package goshkow.addhead;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

public final class PlayerPreferenceService {

    private final Plugin plugin;
    private final File file;
    private final Object ioLock = new Object();
    private final ConcurrentMap<UUID, Boolean> chatPreferences = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, Boolean> tabPreferences = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, Boolean> premiumStates = new ConcurrentHashMap<>();
    private final AtomicBoolean saveScheduled = new AtomicBoolean(false);
    private final AtomicBoolean dirty = new AtomicBoolean(false);

    public PlayerPreferenceService(Plugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "preferences.yml");
    }

    public void load() {
        synchronized (ioLock) {
            YamlConfiguration loaded = YamlConfiguration.loadConfiguration(file);
            chatPreferences.clear();
            tabPreferences.clear();
            premiumStates.clear();

            ConfigurationSection players = loaded.getConfigurationSection("players");
            if (players == null) {
                return;
            }
            for (String key : players.getKeys(false)) {
                UUID playerId;
                try {
                    playerId = UUID.fromString(key);
                } catch (IllegalArgumentException ignored) {
                    continue;
                }
                ConfigurationSection section = players.getConfigurationSection(key);
                if (section == null) {
                    continue;
                }
                if (section.contains("chat")) {
                    chatPreferences.put(playerId, section.getBoolean("chat", true));
                }
                if (section.contains("tab")) {
                    tabPreferences.put(playerId, section.getBoolean("tab", true));
                }
                if (section.contains("premium")) {
                    premiumStates.put(playerId, section.getBoolean("premium", false));
                }
            }
        }
    }

    public void save() {
        synchronized (ioLock) {
            dirty.set(false);
            YamlConfiguration snapshot = new YamlConfiguration();
            Set<UUID> allPlayers = new HashSet<>();
            allPlayers.addAll(chatPreferences.keySet());
            allPlayers.addAll(tabPreferences.keySet());
            allPlayers.addAll(premiumStates.keySet());

            for (UUID playerId : allPlayers) {
                Boolean chat = chatPreferences.get(playerId);
                if (chat != null) {
                    snapshot.set(path(playerId, "chat"), chat);
                }
                Boolean tab = tabPreferences.get(playerId);
                if (tab != null) {
                    snapshot.set(path(playerId, "tab"), tab);
                }
                Boolean premium = premiumStates.get(playerId);
                if (premium != null) {
                    snapshot.set(path(playerId, "premium"), premium);
                }
            }

            try {
                File parent = file.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                snapshot.save(file);
            } catch (IOException ignored) {
            }
        }
    }

    public boolean hasChatPreference(UUID playerId) {
        return playerId != null && chatPreferences.containsKey(playerId);
    }

    public boolean hasTabPreference(UUID playerId) {
        return playerId != null && tabPreferences.containsKey(playerId);
    }

    public boolean hasPremiumState(UUID playerId) {
        return playerId != null && premiumStates.containsKey(playerId);
    }

    public boolean isPremiumState(UUID playerId) {
        return playerId != null && Boolean.TRUE.equals(premiumStates.get(playerId));
    }

    public boolean isChatEnabled(UUID playerId) {
        if (playerId == null) {
            return true;
        }
        return chatPreferences.getOrDefault(playerId, true);
    }

    public boolean isTabEnabled(UUID playerId) {
        if (playerId == null) {
            return true;
        }
        return tabPreferences.getOrDefault(playerId, true);
    }

    public boolean setChat(UUID playerId, boolean value) {
        if (playerId != null) {
            chatPreferences.put(playerId, value);
            scheduleSave();
        }
        return value;
    }

    public boolean setTab(UUID playerId, boolean value) {
        if (playerId != null) {
            tabPreferences.put(playerId, value);
            scheduleSave();
        }
        return value;
    }

    public boolean toggleChat(UUID playerId, boolean currentValue) {
        boolean next = !currentValue;
        return setChat(playerId, next);
    }

    public boolean toggleTab(UUID playerId, boolean currentValue) {
        boolean next = !currentValue;
        return setTab(playerId, next);
    }

    public boolean setBoth(UUID playerId, boolean value) {
        if (playerId != null) {
            chatPreferences.put(playerId, value);
            tabPreferences.put(playerId, value);
            scheduleSave();
        }
        return value;
    }

    public void setPremiumState(UUID playerId, boolean premium) {
        if (playerId != null) {
            premiumStates.put(playerId, premium);
            scheduleSave();
        }
    }

    public void clearPremiumState(UUID playerId) {
        if (playerId != null && premiumStates.remove(playerId) != null) {
            scheduleSave();
        }
    }

    private void scheduleSave() {
        dirty.set(true);
        if (plugin == null || !plugin.isEnabled()) {
            save();
            return;
        }
        if (!saveScheduled.compareAndSet(false, true)) {
            return;
        }
        Schedulers.runAsync(plugin, () -> {
            try {
                while (dirty.get()) {
                    save();
                }
            } finally {
                saveScheduled.set(false);
                if (dirty.get() && plugin.isEnabled() && saveScheduled.compareAndSet(false, true)) {
                    Schedulers.runAsync(plugin, () -> {
                        try {
                            while (dirty.get()) {
                                save();
                            }
                        } finally {
                            saveScheduled.set(false);
                        }
                    });
                }
            }
        });
    }

    private String path(UUID playerId, String key) {
        return "players." + playerId + "." + key;
    }
}
