package ru.soscreate.igrok;

import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.data.Ageable;
import org.bukkit.block.data.Openable;
import org.bukkit.block.data.Powerable;
import org.bukkit.block.data.Directional;

/**
 * Practical affordance knowledge for Minecraft blocks.
 *
 * This class describes what a block is useful for, how Igrok can safely work
 * with it, and which tool or resource is required. It deliberately distinguishes
 * supported interactions from ideas the bot cannot currently perform.
 */
final class BlockKnowledge {
    private BlockKnowledge() { }

    private static final java.util.Map<String, Material> RUSSIAN_MATERIAL_NAMES = createRussianMaterialNames();

    private static java.util.Map<String, Material> createRussianMaterialNames() {
        java.util.Map<String, Material> names = new java.util.LinkedHashMap<>();
        putMaterialAlias(names, "поршень", Material.PISTON);
        putMaterialAlias(names, "липкий поршень", Material.STICKY_PISTON);
        putMaterialAlias(names, "блок редстоуна", Material.REDSTONE_BLOCK);
        putMaterialAlias(names, "редстоуновая пыль", Material.REDSTONE);
        putMaterialAlias(names, "повторитель", Material.REPEATER);
        putMaterialAlias(names, "наблюдатель", Material.OBSERVER);
        putMaterialAlias(names, "раздатчик", Material.DISPENSER);
        putMaterialAlias(names, "выбрасыватель", Material.DROPPER);
        putMaterialAlias(names, "воронка", Material.HOPPER);
        putMaterialAlias(names, "верстак", Material.CRAFTING_TABLE);
        putMaterialAlias(names, "печь", Material.FURNACE);
        putMaterialAlias(names, "плавильная печь", Material.BLAST_FURNACE);
        putMaterialAlias(names, "коптильня", Material.SMOKER);
        putMaterialAlias(names, "сундук", Material.CHEST);
        putMaterialAlias(names, "бочка", Material.BARREL);
        putMaterialAlias(names, "железная кирка", Material.IRON_PICKAXE);
        putMaterialAlias(names, "каменная кирка", Material.STONE_PICKAXE);
        putMaterialAlias(names, "деревянная кирка", Material.WOODEN_PICKAXE);
        putMaterialAlias(names, "кирка", Material.IRON_PICKAXE);
        putMaterialAlias(names, "железный топор", Material.IRON_AXE);
        putMaterialAlias(names, "каменный топор", Material.STONE_AXE);
        putMaterialAlias(names, "топор", Material.IRON_AXE);
        putMaterialAlias(names, "меч", Material.IRON_SWORD);
        putMaterialAlias(names, "щит", Material.SHIELD);
        putMaterialAlias(names, "факел", Material.TORCH);
        putMaterialAlias(names, "кровать", Material.WHITE_BED);
        putMaterialAlias(names, "хлеб", Material.BREAD);
        putMaterialAlias(names, "палка", Material.STICK);
        putMaterialAlias(names, "булыжник", Material.COBBLESTONE);
        putMaterialAlias(names, "дубовые доски", Material.OAK_PLANKS);
        putMaterialAlias(names, "доски", Material.OAK_PLANKS);
        putMaterialAlias(names, "бревно", Material.OAK_LOG);
        putMaterialAlias(names, "дубовое бревно", Material.OAK_LOG);
        putMaterialAlias(names, "уголь", Material.COAL);
        putMaterialAlias(names, "железный слиток", Material.IRON_INGOT);
        putMaterialAlias(names, "железо", Material.IRON_INGOT);
        putMaterialAlias(names, "красная пыль", Material.REDSTONE);
        putMaterialAlias(names, "алмазная руда", Material.DIAMOND_ORE);
        putMaterialAlias(names, "железная руда", Material.IRON_ORE);
        putMaterialAlias(names, "золотая руда", Material.GOLD_ORE);
        putMaterialAlias(names, "медная руда", Material.COPPER_ORE);
        putMaterialAlias(names, "угольная руда", Material.COAL_ORE);
        putMaterialAlias(names, "редстоуновая руда", Material.REDSTONE_ORE);
        putMaterialAlias(names, "лазуритовая руда", Material.LAPIS_ORE);
        putMaterialAlias(names, "изумрудная руда", Material.EMERALD_ORE);
        putMaterialAlias(names, "алмаз", Material.DIAMOND);
        putMaterialAlias(names, "камень", Material.STONE);
        putMaterialAlias(names, "глубинный сланец", Material.DEEPSLATE);
        putMaterialAlias(names, "песок", Material.SAND);
        putMaterialAlias(names, "гравий", Material.GRAVEL);
        putMaterialAlias(names, "железная дверь", Material.IRON_DOOR);
        putMaterialAlias(names, "дверь", Material.OAK_DOOR);
        putMaterialAlias(names, "калитка", Material.OAK_FENCE_GATE);
        putMaterialAlias(names, "железная лопата", Material.IRON_SHOVEL);
        putMaterialAlias(names, "лопата", Material.IRON_SHOVEL);
        putMaterialAlias(names, "мотыга", Material.IRON_HOE);
        putMaterialAlias(names, "ножницы", Material.SHEARS);
        putMaterialAlias(names, "компостер", Material.COMPOSTER);
        putMaterialAlias(names, "наковальня", Material.ANVIL);
        putMaterialAlias(names, "кузнечный стол", Material.SMITHING_TABLE);
        putMaterialAlias(names, "стол зачарований", Material.ENCHANTING_TABLE);
        putMaterialAlias(names, "варочная стойка", Material.BREWING_STAND);
        putMaterialAlias(names, "камнерез", Material.STONECUTTER);
        putMaterialAlias(names, "точило", Material.GRINDSTONE);
        putMaterialAlias(names, "грядка", Material.FARMLAND);
        putMaterialAlias(names, "ягодный куст", Material.SWEET_BERRY_BUSH);
        putMaterialAlias(names, "какао", Material.COCOA);
        putMaterialAlias(names, "адский нарост", Material.NETHER_WART);
        putMaterialAlias(names, "доски из ели", Material.SPRUCE_PLANKS);
        putMaterialAlias(names, "еловые доски", Material.SPRUCE_PLANKS);
        putMaterialAlias(names, "еловое бревно", Material.SPRUCE_LOG);
        putMaterialAlias(names, "бревна", Material.OAK_LOG);
        putMaterialAlias(names, "брёвна", Material.OAK_LOG);
        putMaterialAlias(names, "угольной руды", Material.COAL_ORE);
        putMaterialAlias(names, "железной руды", Material.IRON_ORE);
        putMaterialAlias(names, "железную руду", Material.IRON_ORE);
        putMaterialAlias(names, "угольную руду", Material.COAL_ORE);
        putMaterialAlias(names, "золотую руду", Material.GOLD_ORE);
        putMaterialAlias(names, "медную руду", Material.COPPER_ORE);
        putMaterialAlias(names, "алмазную руду", Material.DIAMOND_ORE);
        putMaterialAlias(names, "редстоуновую руду", Material.REDSTONE_ORE);
        putMaterialAlias(names, "рудой железа", Material.IRON_ORE);
        putMaterialAlias(names, "досок", Material.OAK_PLANKS);
        putMaterialAlias(names, "железа", Material.IRON_INGOT);
        // Complete the common tool, weapon and workstation names so Russian
        // questions resolve to an exact Material and then to the live server recipe.
        putMaterialAlias(names, "золотая кирка", Material.GOLDEN_PICKAXE);
        putMaterialAlias(names, "алмазная кирка", Material.DIAMOND_PICKAXE);
        putMaterialAlias(names, "незеритовая кирка", Material.NETHERITE_PICKAXE);
        putMaterialAlias(names, "железный топор", Material.IRON_AXE);
        putMaterialAlias(names, "деревянный топор", Material.WOODEN_AXE);
        putMaterialAlias(names, "золотой топор", Material.GOLDEN_AXE);
        putMaterialAlias(names, "алмазный топор", Material.DIAMOND_AXE);
        putMaterialAlias(names, "незеритовый топор", Material.NETHERITE_AXE);
        putMaterialAlias(names, "деревянная лопата", Material.WOODEN_SHOVEL);
        putMaterialAlias(names, "каменная лопата", Material.STONE_SHOVEL);
        putMaterialAlias(names, "железная лопата", Material.IRON_SHOVEL);
        putMaterialAlias(names, "алмазная лопата", Material.DIAMOND_SHOVEL);
        putMaterialAlias(names, "деревянная мотыга", Material.WOODEN_HOE);
        putMaterialAlias(names, "каменная мотыга", Material.STONE_HOE);
        putMaterialAlias(names, "железная мотыга", Material.IRON_HOE);
        putMaterialAlias(names, "алмазная мотыга", Material.DIAMOND_HOE);
        putMaterialAlias(names, "деревянный меч", Material.WOODEN_SWORD);
        putMaterialAlias(names, "каменный меч", Material.STONE_SWORD);
        putMaterialAlias(names, "железный меч", Material.IRON_SWORD);
        putMaterialAlias(names, "золотой меч", Material.GOLDEN_SWORD);
        putMaterialAlias(names, "алмазный меч", Material.DIAMOND_SWORD);
        putMaterialAlias(names, "незеритовый меч", Material.NETHERITE_SWORD);
        putMaterialAlias(names, "железная броня", Material.IRON_CHESTPLATE);
        putMaterialAlias(names, "алмазная броня", Material.DIAMOND_CHESTPLATE);
        putMaterialAlias(names, "золотая броня", Material.GOLDEN_CHESTPLATE);
        putMaterialAlias(names, "незеритовая броня", Material.NETHERITE_CHESTPLATE);
        putMaterialAlias(names, "железная кираса", Material.IRON_CHESTPLATE);
        putMaterialAlias(names, "алмазная кираса", Material.DIAMOND_CHESTPLATE);
        putMaterialAlias(names, "железный нагрудник", Material.IRON_CHESTPLATE);
        putMaterialAlias(names, "нагрудник", Material.IRON_CHESTPLATE);
        putMaterialAlias(names, "железный шлем", Material.IRON_HELMET);
        putMaterialAlias(names, "шлем", Material.IRON_HELMET);
        putMaterialAlias(names, "поножи", Material.IRON_LEGGINGS);
        putMaterialAlias(names, "железные поножи", Material.IRON_LEGGINGS);
        putMaterialAlias(names, "ботинки", Material.IRON_BOOTS);
        putMaterialAlias(names, "железные ботинки", Material.IRON_BOOTS);
        putMaterialAlias(names, "золотой слиток", Material.GOLD_INGOT);
        putMaterialAlias(names, "медный слиток", Material.COPPER_INGOT);
        putMaterialAlias(names, "незеритовый слиток", Material.NETHERITE_INGOT);
        putMaterialAlias(names, "осколок незерита", Material.NETHERITE_SCRAP);
        putMaterialAlias(names, "алмазный блок", Material.DIAMOND_BLOCK);
        putMaterialAlias(names, "блок железа", Material.IRON_BLOCK);
        putMaterialAlias(names, "блок золота", Material.GOLD_BLOCK);
        putMaterialAlias(names, "редстоун", Material.REDSTONE);
        putMaterialAlias(names, "компаратор", Material.COMPARATOR);
        putMaterialAlias(names, "кнопка", Material.STONE_BUTTON);
        putMaterialAlias(names, "рычаг", Material.LEVER);
        putMaterialAlias(names, "люк", Material.OAK_TRAPDOOR);
        putMaterialAlias(names, "булыжная стена", Material.COBBLESTONE_WALL);
        putMaterialAlias(names, "плита", Material.STONE_SLAB);
        putMaterialAlias(names, "ступени", Material.STONE_STAIRS);
        putMaterialAlias(names, "факелы", Material.TORCH);
        putMaterialAlias(names, "верстак", Material.CRAFTING_TABLE);
        putMaterialAlias(names, "печка", Material.FURNACE);
        putMaterialAlias(names, "сундуки", Material.CHEST);
        return java.util.Collections.unmodifiableMap(names);
    }

    private static void putMaterialAlias(java.util.Map<String, Material> names, String alias, Material material) {
        Material previous = names.putIfAbsent(alias, material);
        if (previous != null && previous != material) {
            throw new IllegalStateException("Conflicting Russian material alias '" + alias + "': "
                    + previous + " vs " + material);
        }
    }

    static Material findMaterialMention(String text) {
        if (text == null || text.isBlank()) return null;
        String normalized = text.toLowerCase(java.util.Locale.ROOT).replace('ё', 'е');
        for (String alias : RUSSIAN_MATERIAL_NAMES.keySet().stream()
                .sorted((a, b) -> Integer.compare(b.length(), a.length())).toList()) {
            if (normalized.contains(alias)) return RUSSIAN_MATERIAL_NAMES.get(alias);
        }
        for (Material material : Material.values()) {
            String id = material.name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ');
            if (id.length() >= 4 && normalized.contains(id)) return material;
        }
        return null;
    }

    static String quickAction(Material material) {
        if (material == null) return "назначение пока неизвестно";
        String name = material.name();

        if (isOre(name)) return oreAction(name);
        if (name.equals("RAW_IRON") || name.equals("RAW_GOLD") || name.equals("RAW_COPPER")) {
            return "переплавить в печи или плавильной печи; не расходовать, пока проекту нужны слитки";
        }
        if (name.endsWith("_INGOT")) return "металл для инструментов, брони и механизмов; сначала проверить дефицит активного проекта";
        if (name.equals("COAL") || name.equals("CHARCOAL")) return "топливо для печи и сырьё для факелов; сохранять часть для освещения";
        if (name.equals("REDSTONE")) return "компонент схем; резервировать под поршень и блок питания, не тратить на случайные механизмы";
        if (name.equals("STICK")) return "ингредиент для инструментов и оружия; не крафтить сверх ближайшей потребности";
        if (name.endsWith("_PLANKS")) return "строительный материал; сначала оставить точное количество для чертежа, излишек использовать на верстак и инструменты";
        if (name.endsWith("_PICKAXE")) return "использовать для камня и руды только в пределах уровня этой кирки";
        if (name.endsWith("_AXE")) return "использовать для брёвен, древесины и стеблей";
        if (name.endsWith("_SWORD") || name.equals("SHIELD")
                || name.endsWith("_HELMET") || name.endsWith("_CHESTPLATE")
                || name.endsWith("_LEGGINGS") || name.endsWith("_BOOTS")) {
            return "экипировать для защиты и боя; не создавать дубликат исправного снаряжения";
        }
        if (name.startsWith("COOKED_") || name.equals("BREAD") || name.equals("BAKED_POTATO")
                || name.endsWith("_STEW") || name.endsWith("_SOUP")) {
            return "пища для восстановления голода; есть при необходимости, не тратить ингредиенты проекта";
        }
        if (isLog(name) || name.equals("BAMBOO_BLOCK")) return "срубить топором; сырьё переработать в доски и палки";
        if (name.endsWith("_LEAVES")) return "можно разобрать после рубки дерева; искать саженцы и еду";
        if (isCrop(name)) return "проверить зрелость; собрать урожай и пересадить имеющимися семенами";
        if (name.equals("COCOA")) return "какао растёт на боковой стороне джунглевых брёвен; автоматическая посадка и сбор пока не реализованы";
        if (name.equals("PUMPKIN_STEM") || name.equals("MELON_STEM")) {
            return "не ломать стебель: плод вырастает на соседнем блоке; автоматический сбор пока не реализован";
        }
        if (name.equals("SWEET_BERRY_BUSH")) return "ягодный куст даёт ягоды при сборе; автоматический сбор и пересадка пока не реализованы";
        if (name.equals("FARMLAND")) return "почва для посадки культур; не выкапывать без необходимости";
        if (name.equals("CHEST") || name.equals("TRAPPED_CHEST") || name.equals("BARREL")
                || name.endsWith("SHULKER_BOX")) return "контейнер: открыть по доступу и сложить только собственные излишки";
        if (name.equals("FURNACE") || name.equals("BLAST_FURNACE")) {
            return "переплавлять руды и сырьё; нужны топливо и входные материалы";
        }
        if (name.equals("SMOKER")) return "готовить пищу быстрее обычной печи; нужны топливо и сырая еда";
        if (name.equals("CRAFTING_TABLE")) return "изготовлять предметы по известным серверным рецептам";
        if (name.equals("BED") || name.endsWith("_BED")) return "спать ночью, чтобы пропустить опасное время";
        if (name.equals("WATER")) return "источник воды; учитывать течение и не идти в глубокую воду без причины";
        if (name.equals("LAVA") || name.equals("MAGMA_BLOCK") || name.equals("FIRE")
                || name.equals("SOUL_FIRE") || name.equals("CACTUS") || name.equals("POWDER_SNOW")) {
            return "опасность: обходить, не прокладывать через неё маршрут";
        }
        if (name.equals("STONE") || name.equals("DEEPSLATE") || name.equals("COBBLESTONE")) {
            return "добывать киркой только при потребности в камне, печи или строительстве";
        }
        if (name.equals("GRAVEL") || name.equals("SAND")) return "сыпучий блок: учитывать падение и возможное удушье";
        if (name.equals("CRAFTING_TABLE") || name.equals("FURNACE")) return "рабочая станция";
        if (name.equals("COMPOSTER")) return "компостер превращает растительные предметы в костную муку; автоматическая загрузка и извлечение ботом пока не реализованы";
        if (name.equals("BEE_NEST") || name.equals("BEEHIVE")) return "дом пчёл; не ломать без Шёлкового касания; автоматический сбор мёда пока не реализован";
        if (name.equals("ANVIL") || name.equals("CHIPPED_ANVIL") || name.equals("DAMAGED_ANVIL")) {
            return "наковальня ремонтирует и объединяет снаряжение за опыт; автоматическая работа с её интерфейсом пока не реализована";
        }
        if (name.equals("SMITHING_TABLE")) return "кузнечный стол улучшает снаряжение по шаблонам и материалам; автоматическое улучшение пока не реализовано";
        if (name.equals("ENCHANTING_TABLE")) return "стол зачарований требует опыт и лазурит; автоматическое зачарование пока не реализовано";
        if (name.equals("BREWING_STAND")) return "варочная стойка используется для зелий; автоматическая варка пока не реализована";
        if (name.equals("STONECUTTER")) return "камнерез изготавливает варианты каменных строительных блоков; автоматическая работа пока не реализована";
        if (name.equals("GRINDSTONE")) return "точило снимает зачарования и ремонтирует одинаковые предметы; автоматическая работа пока не реализована";
        if (name.equals("PISTON") || name.equals("STICKY_PISTON")) {
            return "поршень выдвигает блок на один шаг при подаче сигнала; использовать в готовой схеме";
        }
        if (name.equals("OBSERVER")) return "наблюдатель замечает изменение соседнего блока и выдаёт короткий импульс";
        if (name.equals("REPEATER")) return "повторитель передаёт и задерживает сигнал редстоуна";
        if (name.equals("COMPARATOR")) return "компаратор сравнивает силу сигналов и состояние контейнеров";
        if (name.equals("HOPPER")) return "воронка перемещает предметы между контейнерами; использовать в системе хранения";
        if (name.equals("DROPPER")) return "выбрасыватель выдаёт предметы по сигналу редстоуна";
        if (name.equals("DISPENSER")) return "раздатчик использует предметы по сигналу редстоуна";
        if (name.equals("REDSTONE_BLOCK")) return "постоянный источник питания для соседних компонентов";
        if (name.equals("LEVER") || name.endsWith("_BUTTON") || name.endsWith("_PRESSURE_PLATE")
                || name.equals("REDSTONE_TORCH") || name.equals("REDSTONE_WIRE")) {
            return "элемент редстоун-схемы; автоматическое переключение ботом пока не реализовано, поэтому не тратить без чертежа";
        }
        if (name.endsWith("_DOOR")) {
            return name.contains("IRON")
                    ? "дверь с редстоун-управлением; без питания не пытаться проходить сквозь неё"
                    : "при подходе попробовать открыть обычным взаимодействием, если это разрешено защитой";
        }
        if (name.endsWith("_TRAPDOOR") || name.endsWith("_FENCE_GATE")) {
            return "проход или преграда; проверить открытое состояние перед движением";
        }
        if (name.contains("PISTON") || name.equals("OBSERVER") || name.equals("REPEATER")
                || name.equals("COMPARATOR") || name.equals("DROPPER") || name.equals("DISPENSER")
                || name.equals("HOPPER")) {
            return "компонент автоматики; не тратить без конкретной схемы";
        }
        if (name.endsWith("_ORE") || name.equals("ANCIENT_DEBRIS")) return oreAction(name);
        return "оценить прочность, полезность и необходимость для текущего проекта перед добычей";
    }

    static String describe(Block block) {
        if (block == null) return "Блок не определён.";
        Material material = block.getType();
        String result = BlockPerception.russianName(material) + ": " + quickAction(material) + ".";
        if (isCrop(material.name()) && block.getBlockData() instanceof Ageable ageable) {
            if (ageable.getAge() >= ageable.getMaximumAge()) {
                result += " Урожай созрел — можно собрать и пересадить.";
            } else {
                result += " Урожай ещё растёт (" + ageable.getAge() + "/"
                        + ageable.getMaximumAge() + "); пока не ломать.";
            }
        }
        if (block.getBlockData() instanceof Openable openable) {
            result += openable.isOpen() ? " Сейчас открыто." : " Сейчас закрыто; если это обычная дверь, я могу попробовать открыть её при проходе.";
        }
        if (block.getBlockData() instanceof Powerable powerable) {
            result += powerable.isPowered() ? " Сейчас подано питание." : " Сейчас питание выключено.";
        }
        if (block.getBlockData() instanceof Directional directional
                && (material == Material.PISTON || material == Material.STICKY_PISTON
                    || material == Material.OBSERVER || material == Material.DISPENSER
                    || material == Material.DROPPER)) {
            result += " Направление: " + directional.getFacing().name().toLowerCase(java.util.Locale.ROOT) + ".";
        }
        return result;
    }

    /**
     * How the current NPC implementation can interact with common block families.
     * This explicitly separates working actions from knowledge-only station mechanics.
     */
    static String interactionGuide() {
        return "ПРАКТИКА ВЗАИМОДЕЙСТВИЯ С БЛОКАМИ: "
                + "Добыча: бот использует Player.breakBlock, поэтому серверные BlockBreakEvent и защита региона могут запретить ломание; "
                + "нужно выбрать инструмент по материалу и уровню кирки, а дроп зависит от фактического инструмента/чар. "
                + "Размещение: перед установкой проверяется свободное место и опора, вызывается BlockPlaceEvent; отменённую защитой установку не обходить. "
                + "Проходы: навигатор умеет открывать обычные деревянные двери, люки и калитки через PlayerInteractEvent; "
                + "железные двери автоматически не взламывает и не открывает. "
                + "Контейнеры: рядом можно открыть сундук/бочку штатным Inventory API; бот переносит только собственные излишки, "
                + "сохраняет материалы чертежей и не забирает чужой лут. "
                + "Печь/плавильная печь/коптильня: бот умеет помещать подходящее сырьё, топливо и забирать готовый результат; "
                + "плавильная печь не готовит пищу, коптильня не переплавляет руды. "
                + "Крафт: зарегистрированные shaped/shapeless рецепты выполняются по реальным RecipeChoice; "
                + "для раскладки 3x3 нужна доступная верстачная станция, ингредиенты проверяются до списания. "
                + "Ферма: бот может собирать зрелые пшеницу/морковь/картофель/свёклу и засаживать существующую грядку "
                + "тем, что уже есть в инвентаре; землю под ферму он автоматически не перепахивает. "
                + "Знание о наковальне, точиле, зачаровании, варке зелий, камнерезе и сложных редстоун-схемах "
                + "не означает, что их интерфейс уже автоматически управляется: для них сначала нужны отдельные проверенные действия.";
    }

    static String purpose(Material material) {
        if (material == null) return "назначение неизвестно";
        String name = material.name();
        if (isOre(name) || isLog(name) || name.equals("BAMBOO_BLOCK") || name.endsWith("_LEAVES")
                || name.equals("STONE") || name.equals("DEEPSLATE")
                || name.equals("COBBLESTONE")) return "сырьё";
        if (name.endsWith("_PICKAXE") || name.endsWith("_AXE") || name.endsWith("_SWORD")
                || name.endsWith("_SHOVEL") || name.endsWith("_HOE") || name.endsWith("_SHEARS")
                || name.equals("FISHING_ROD") || name.equals("BOW") || name.equals("CROSSBOW")) {
            return "инструмент или оружие";
        }
        if (name.startsWith("RAW_") || name.endsWith("_INGOT") || name.endsWith("_NUGGET")) {
            return "металл и сырьё для крафта";
        }
        if (name.equals("COAL") || name.equals("CHARCOAL") || name.equals("BLAZE_ROD")) return "топливо";
        if (name.equals("REDSTONE") || name.equals("REDSTONE_BLOCK")) return "автоматика";
        if (name.endsWith("_HELMET") || name.endsWith("_CHESTPLATE")
                || name.endsWith("_LEGGINGS") || name.endsWith("_BOOTS") || name.equals("SHIELD")) {
            return "защита";
        }
        if (name.endsWith("_PLANKS") || name.endsWith("_STAIRS") || name.endsWith("_SLAB")
                || name.endsWith("_FENCE") || name.endsWith("_DOOR") || name.endsWith("_TRAPDOOR")
                || name.endsWith("_WALL") || name.endsWith("_BRICKS")) return "строительство";
        if (name.contains("PISTON") || name.contains("REDSTONE") || name.equals("OBSERVER")
                || name.equals("REPEATER") || name.equals("COMPARATOR")
                || name.equals("DISPENSER") || name.equals("DROPPER") || name.equals("HOPPER")) {
            return "автоматика";
        }
        if (name.equals("CRAFTING_TABLE") || name.equals("FURNACE") || name.equals("BLAST_FURNACE")
                || name.equals("SMOKER") || name.equals("STONECUTTER") || name.equals("SMITHING_TABLE")
                || name.equals("ANVIL") || name.equals("GRINDSTONE") || name.equals("BREWING_STAND")) {
            return "рабочая станция";
        }
        if (name.equals("CHEST") || name.equals("TRAPPED_CHEST") || name.equals("BARREL")
                || name.endsWith("SHULKER_BOX")) return "хранение";
        if (isCrop(name) || name.equals("WHEAT_SEEDS") || name.equals("BEETROOT_SEEDS")) return "земледелие";
        if (name.endsWith("_BED")) return "отдых";
        if (name.equals("TORCH") || name.equals("LANTERN") || name.equals("GLOWSTONE")) return "освещение";
        if (name.equals("BREAD") || name.endsWith("_STEW") || name.endsWith("_SOUP")
                || name.startsWith("COOKED_") || name.equals("BAKED_POTATO")) return "пища";
        return "вспомогательный ресурс";
    }

    static Material planksForLog(Material log) {
        if (log == null) return null;
        String name = log.name();
        if (name.equals("BAMBOO_BLOCK") || name.equals("STRIPPED_BAMBOO_BLOCK")) {
            return Material.BAMBOO_PLANKS;
        }
        if (!(name.endsWith("_LOG") || name.endsWith("_WOOD")
                || name.endsWith("_STEM") || name.endsWith("_HYPHAE"))) return null;
        if (name.startsWith("STRIPPED_")) name = name.substring("STRIPPED_".length());
        int separator = name.lastIndexOf('_');
        if (separator <= 0) return null;
        return Material.matchMaterial(name.substring(0, separator) + "_PLANKS");
    }

    private static boolean isCrop(String name) {
        return name.equals("WHEAT") || name.equals("CARROTS") || name.equals("POTATOES")
                || name.equals("BEETROOTS") || name.equals("NETHER_WART");
    }

    private static boolean isLog(String name) {
        return name.endsWith("_LOG") || name.endsWith("_WOOD")
                || name.endsWith("_STEM") || name.endsWith("_HYPHAE");
    }

    private static boolean isOre(String name) {
        return name.endsWith("_ORE") || name.equals("ANCIENT_DEBRIS");
    }

    private static String oreAction(String name) {
        int tier;
        String tool;
        if (name.equals("NETHER_GOLD_ORE") || name.contains("QUARTZ") || name.contains("COAL")) {
            return "добывать любой киркой";
        }
        if (name.contains("DIAMOND") || name.contains("EMERALD") || name.contains("GOLD")
                || name.contains("REDSTONE") || name.equals("ANCIENT_DEBRIS")) {
            tier = name.equals("ANCIENT_DEBRIS") ? 5 : 4;
            tool = tier == 5 ? "алмазная кирка" : "железная кирка или лучше";
        } else if (name.contains("IRON") || name.contains("COPPER") || name.contains("LAPIS")) {
            tier = 3;
            tool = "каменная кирка или лучше";
        } else {
            tier = 1;
            tool = "кирка подходящего уровня";
        }
        return "добывать " + tool + "; минимальный уровень инструмента " + tier;
    }
}
