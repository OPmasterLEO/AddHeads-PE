package goshkow.addhead;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

public final class PlayerPreferenceService {

    private final Plugin plugin;
    private final File file;
    private final Object ioLock = new Object();
    private final ConcurrentMap<UUID, PlayerPrefs> preferences = new ConcurrentHashMap<>();
    private final AtomicBoolean saveScheduled = new AtomicBoolean(false);
    private final AtomicBoolean dirty = new AtomicBoolean(false);

    public PlayerPreferenceService(Plugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "preferences.yml");
    }

    public void load() {
        synchronized (ioLock) {
            YamlConfiguration loaded = YamlConfiguration.loadConfiguration(file);
            Map<UUID, PlayerPrefs> parsed = new HashMap<>();

            ConfigurationSection players = loaded.getConfigurationSection("players");
            if (players != null) {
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
                    Boolean chat = section.contains("chat") ? section.getBoolean("chat", true) : null;
                    Boolean tab = section.contains("tab") ? section.getBoolean("tab", true) : null;
                    Boolean premium = section.contains("premium") ? section.getBoolean("premium", false) : null;
                    if (chat != null || tab != null || premium != null) {
                        parsed.put(playerId, new PlayerPrefs(chat, tab, premium));
                    }
                }
            }

            preferences.putAll(parsed);
            preferences.keySet().retainAll(parsed.keySet());
        }
    }

    public void save() {
        synchronized (ioLock) {
            dirty.set(false);
            YamlConfiguration snapshot = new YamlConfiguration();
            for (Map.Entry<UUID, PlayerPrefs> entry : preferences.entrySet()) {
                UUID playerId = entry.getKey();
                PlayerPrefs prefs = entry.getValue();
                if (prefs == null) {
                    continue;
                }
                if (prefs.chat() != null) {
                    snapshot.set(path(playerId, "chat"), prefs.chat());
                }
                if (prefs.tab() != null) {
                    snapshot.set(path(playerId, "tab"), prefs.tab());
                }
                if (prefs.premium() != null) {
                    snapshot.set(path(playerId, "premium"), prefs.premium());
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
        PlayerPrefs prefs = playerId == null ? null : preferences.get(playerId);
        return prefs != null && prefs.chat() != null;
    }

    public boolean hasTabPreference(UUID playerId) {
        PlayerPrefs prefs = playerId == null ? null : preferences.get(playerId);
        return prefs != null && prefs.tab() != null;
    }

    public boolean hasPremiumState(UUID playerId) {
        PlayerPrefs prefs = playerId == null ? null : preferences.get(playerId);
        return prefs != null && prefs.premium() != null;
    }

    public boolean isPremiumState(UUID playerId) {
        PlayerPrefs prefs = playerId == null ? null : preferences.get(playerId);
        return prefs != null && Boolean.TRUE.equals(prefs.premium());
    }

    public boolean isChatEnabled(UUID playerId) {
        PlayerPrefs prefs = playerId == null ? null : preferences.get(playerId);
        return prefs == null || prefs.chat() == null || prefs.chat();
    }

    public boolean isTabEnabled(UUID playerId) {
        PlayerPrefs prefs = playerId == null ? null : preferences.get(playerId);
        return prefs == null || prefs.tab() == null || prefs.tab();
    }

    public boolean setChat(UUID playerId, boolean value) {
        if (playerId != null) {
            preferences.compute(playerId, (ignored, current) ->
                    current == null ? new PlayerPrefs(value, null, null) : current.withChat(value));
            scheduleSave();
        }
        return value;
    }

    public boolean setTab(UUID playerId, boolean value) {
        if (playerId != null) {
            preferences.compute(playerId, (ignored, current) ->
                    current == null ? new PlayerPrefs(null, value, null) : current.withTab(value));
            scheduleSave();
        }
        return value;
    }

    public boolean toggleChat(UUID playerId, boolean currentValue) {
        if (playerId == null) {
            return !currentValue;
        }
        AtomicBoolean result = new AtomicBoolean();
        preferences.compute(playerId, (ignored, current) -> {
            boolean existing = current != null && current.chat() != null ? current.chat() : currentValue;
            boolean next = !existing;
            result.set(next);
            return current == null ? new PlayerPrefs(next, null, null) : current.withChat(next);
        });
        scheduleSave();
        return result.get();
    }

    public boolean toggleTab(UUID playerId, boolean currentValue) {
        if (playerId == null) {
            return !currentValue;
        }
        AtomicBoolean result = new AtomicBoolean();
        preferences.compute(playerId, (ignored, current) -> {
            boolean existing = current != null && current.tab() != null ? current.tab() : currentValue;
            boolean next = !existing;
            result.set(next);
            return current == null ? new PlayerPrefs(null, next, null) : current.withTab(next);
        });
        scheduleSave();
        return result.get();
    }

    public boolean setBoth(UUID playerId, boolean value) {
        if (playerId != null) {
            preferences.compute(playerId, (ignored, current) ->
                    current == null ? new PlayerPrefs(value, value, null) : current.withBoth(value));
            scheduleSave();
        }
        return value;
    }

    public void setPremiumState(UUID playerId, boolean premium) {
        if (playerId != null) {
            preferences.compute(playerId, (ignored, current) ->
                    current == null ? new PlayerPrefs(null, null, premium) : current.withPremium(premium));
            scheduleSave();
        }
    }

    public void clearPremiumState(UUID playerId) {
        if (playerId == null) {
            return;
        }
        AtomicBoolean changed = new AtomicBoolean(false);
        preferences.computeIfPresent(playerId, (ignored, current) -> {
            if (current.premium() == null) {
                return current;
            }
            changed.set(true);
            PlayerPrefs updated = current.withPremium(null);
            return updated.isEmpty() ? null : updated;
        });
        if (changed.get()) {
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
        Schedulers.runAsync(plugin, this::drainSaveQueue);
    }

    private void drainSaveQueue() {
        try {
            while (dirty.get()) {
                save();
            }
        } finally {
            saveScheduled.set(false);
            if (dirty.get() && plugin != null && plugin.isEnabled() && saveScheduled.compareAndSet(false, true)) {
                Schedulers.runAsync(plugin, this::drainSaveQueue);
            }
        }
    }

    private String path(UUID playerId, String key) {
        return "players." + playerId + "." + key;
    }

    private record PlayerPrefs(Boolean chat, Boolean tab, Boolean premium) {
        private PlayerPrefs withChat(Boolean value) {
            return new PlayerPrefs(value, tab, premium);
        }

        private PlayerPrefs withTab(Boolean value) {
            return new PlayerPrefs(chat, value, premium);
        }

        private PlayerPrefs withBoth(Boolean value) {
            return new PlayerPrefs(value, value, premium);
        }

        private PlayerPrefs withPremium(Boolean value) {
            return new PlayerPrefs(chat, tab, value);
        }

        private boolean isEmpty() {
            return chat == null && tab == null && premium == null;
        }
    }
}
