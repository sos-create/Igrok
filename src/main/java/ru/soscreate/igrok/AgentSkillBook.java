package ru.soscreate.igrok;

import org.bukkit.configuration.file.YamlConfiguration;
import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Persistent experience for a broad, optional and non-linear development tree. */
final class AgentSkillBook {
    private static final int[] LEVEL_THRESHOLDS = {0, 8, 22, 42, 68, 102, 145, 198, 264, 344, 440};
    private static final String[] SKILLS = {
            "navigation", "mining", "building", "crafting", "survival", "awareness",
            "combat", "farming", "fishing", "cooking", "social", "animal_care",
            "engineering", "exploration", "logistics",
            "woodcutting", "excavation", "ore_lore", "architecture", "decoration",
            "fortification", "ranged_combat", "melee_combat", "defense", "stealth",
            "communication", "cooperation", "trust", "trading", "bartering",
            "brewing", "enchanting", "redstone", "transport", "navigation_memory",
            "gardening", "harvesting", "herding", "hunting", "fishing_lore",
            "cooking_lore", "resource_planning", "repair", "creativity", "adaptation",
            "observation", "risk_assessment", "routine", "exploration_lore"
    };
    private static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("navigation", "ориентирование"), Map.entry("mining", "добыча"),
            Map.entry("building", "строительство"), Map.entry("crafting", "крафт"),
            Map.entry("survival", "выживание"), Map.entry("awareness", "наблюдательность"),
            Map.entry("combat", "бой"), Map.entry("farming", "фермерство"),
            Map.entry("fishing", "рыбалка"), Map.entry("cooking", "кулинария"),
            Map.entry("social", "общение"), Map.entry("animal_care", "животноводство"),
            Map.entry("engineering", "механизмы"), Map.entry("exploration", "исследование"),
            Map.entry("logistics", "управление ресурсами"), Map.entry("woodcutting", "лесное дело"),
            Map.entry("excavation", "земляные работы"), Map.entry("ore_lore", "знание руд"),
            Map.entry("architecture", "архитектура"), Map.entry("decoration", "декор"),
            Map.entry("fortification", "укрепления"), Map.entry("ranged_combat", "дальний бой"),
            Map.entry("melee_combat", "ближний бой"), Map.entry("defense", "защита"),
            Map.entry("stealth", "скрытность"), Map.entry("communication", "коммуникация"),
            Map.entry("cooperation", "сотрудничество"), Map.entry("trust", "доверие"),
            Map.entry("trading", "торговля"), Map.entry("bartering", "обмен"),
            Map.entry("brewing", "зельеварение"), Map.entry("enchanting", "зачарование"),
            Map.entry("redstone", "редстоун"), Map.entry("transport", "транспорт"),
            Map.entry("navigation_memory", "память маршрутов"), Map.entry("gardening", "садоводство"),
            Map.entry("harvesting", "сбор урожая"), Map.entry("herding", "уход за стадом"),
            Map.entry("hunting", "охота"), Map.entry("fishing_lore", "рыболовство"),
            Map.entry("cooking_lore", "кулинарное мастерство"), Map.entry("resource_planning", "планирование запасов"),
            Map.entry("repair", "ремонт"), Map.entry("creativity", "творчество"),
            Map.entry("adaptation", "адаптация"), Map.entry("observation", "наблюдение"),
            Map.entry("risk_assessment", "оценка риска"), Map.entry("routine", "повседневные привычки"),
            Map.entry("exploration_lore", "знание мира")
    );
    private final File file;
    private final Map<String, Integer> experience = new LinkedHashMap<>();
    private volatile boolean dirty;
    private long revision;
    private final AtomicBoolean saveInProgress = new AtomicBoolean();
    private final AtomicBoolean saveRequested = new AtomicBoolean();

    AgentSkillBook(File file) {
        this.file = file;
        for (String skill : SKILLS) experience.put(skill, 0);
    }
    synchronized void load() {
        if (!file.isFile()) return;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        for (String skill : SKILLS)
            experience.put(skill, Math.max(0, Math.min(100_000, yaml.getInt("skills." + skill, 0))));
        dirty = false;
        revision++;
    }
    synchronized void gain(String skill, int amount) {
        if (!experience.containsKey(skill) || amount <= 0) return;
        int old = experience.get(skill);
        int next = Math.min(100_000, old + Math.min(1000, amount));
        if (next != old) { experience.put(skill, next); dirty = true; revision++; }
    }
    synchronized int level(String skill) {
        int xp = experience.getOrDefault(skill, 0), level = 0;
        for (int i = 1; i < LEVEL_THRESHOLDS.length; i++) {
            if (xp < LEVEL_THRESHOLDS[i]) break;
            level = i;
        }
        return level;
    }
    synchronized int experience(String skill) { return experience.getOrDefault(skill, 0); }
    synchronized String summary() {
        StringBuilder result = new StringBuilder("Мои навыки: ");
        boolean first = true;
        for (String skill : SKILLS) {
            int xp = experience(skill);
            if (xp == 0) continue;
            if (!first) result.append("; ");
            first = false;
            result.append(LABELS.get(skill)).append(" — уровень ").append(level(skill));
        }
        if (first) result.append("пока только начинаю учиться");
        return result.append(". ").append(DevelopmentTree.describe(this)).toString();
    }
    synchronized void save() {
        if (!dirty) return;
        if (!saveInProgress.compareAndSet(false, true)) {
            saveRequested.set(true);
            return;
        }

        long snapshotRevision = revision;
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("format-version", 3);
        for (String skill : SKILLS) yaml.set("skills." + skill, experience.get(skill));
        String snapshot = yaml.saveToString();

        AsyncFileWriter.execute(() -> {
            boolean saved = false;
            try {
                AsyncFileWriter.writeTextAtomically(file, snapshot);
                saved = true;
            } catch (IOException error) {
                org.bukkit.Bukkit.getLogger().warning(
                        "[Igrok] Не удалось сохранить навыки: " + error.getMessage());
            } finally {
                synchronized (AgentSkillBook.this) {
                    if (saved && revision == snapshotRevision) dirty = false;
                    saveInProgress.set(false);
                    // A newer snapshot was requested while the previous write was
                    // running. Queue it after this one so disk writes stay ordered.
                    if (saveRequested.getAndSet(false) || (saved && dirty)) save();
                }
            }
        });
    }
}
