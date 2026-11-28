package ru.soscreate.igrok;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.inventory.CookingRecipe;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Recipe;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.ShapelessRecipe;
import org.bukkit.inventory.SmithingRecipe;
import org.bukkit.inventory.StonecuttingRecipe;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.StringJoiner;

/**
 * Runtime knowledge of every recipe registered by the exact Paper server.
 *
 * This deliberately reads the live recipe registry, so datapacks and other
 * server-registered recipes are included. Crafting, cooking, stonecutting and
 * smithing are distinguished instead of pretending every recipe uses a table.
 * Recipe data is refreshed from the main thread at a low frequency.
 */
final class RecipeKnowledge {
    private static final int MAX_ALTERNATIVES = 4;

    private final Map<Material, List<Recipe>> byResult = new EnumMap<>(Material.class);
    private List<Recipe> allRecipes = List.of();
    private List<Recipe> craftingRecipes = List.of();
    private final Map<String, Integer> recipeFamilies = new LinkedHashMap<>();
    private int registeredRecipeCount;
    private boolean loaded;

    void refresh() {
        byResult.clear();
        recipeFamilies.clear();
        List<Recipe> all = new ArrayList<>();
        List<Recipe> crafting = new ArrayList<>();
        int registered = 0;
        Iterator<Recipe> iterator = Bukkit.recipeIterator();
        while (iterator.hasNext()) {
            Recipe recipe = iterator.next();
            if (recipe == null) continue;
            registered++;
            all.add(recipe);
            recipeFamilies.merge(recipe.getClass().getSimpleName(), 1, Integer::sum);
            ItemStack result = recipe.getResult();
            if (result == null || result.getType().isAir()) continue;
            byResult.computeIfAbsent(result.getType(), ignored -> new ArrayList<>()).add(recipe);
            if (recipe instanceof ShapedRecipe || recipe instanceof ShapelessRecipe) {
                crafting.add(recipe);
            }
        }
        allRecipes = List.copyOf(all);
        craftingRecipes = List.copyOf(crafting);
        registeredRecipeCount = registered;
        loaded = true;
    }

    boolean isLoaded() { return loaded; }
    int registeredRecipeCount() { return registeredRecipeCount; }
    int craftingRecipeCount() { return craftingRecipes.size(); }
    List<Recipe> allRecipes() { return allRecipes; }
    List<Recipe> craftingRecipes() { return craftingRecipes; }
    Map<String, Integer> recipeFamilies() { return Map.copyOf(recipeFamilies); }
    List<Recipe> recipesFor(Material result) {
        return result == null ? List.of() : byResult.getOrDefault(result, List.of());
    }

    boolean knowsRecipeFor(Material result) {
        return result != null && byResult.containsKey(result);
    }

    /** Compact factual summary of the live server recipe registry. */
    String knowledgeSummary() {
        if (!loaded) return "Ещё загружаю рецепты сервера.";
        StringBuilder types = new StringBuilder();
        recipeFamilies.forEach((family, count) -> {
            if (types.length() > 0) types.append(", ");
            types.append(family).append(": ").append(count);
        });
        return "В реестре текущего Paper-сервера найдено " + registeredRecipeCount
                + " рецептов; из них " + craftingRecipes.size()
                + " рецептов обычного крафта. Семейства рецептов: " + types + ". "
                + "Состав ингредиентов, количество и рабочую станцию нужно брать из конкретного рецепта, "
                + "а не угадывать по названию предмета.";
    }

    /**
     * Produces a bounded knowledge branch for the LLM. Exact ingredients are
     * obtained from Bukkit recipe choices, including alternatives such as any
     * plank type. The output is intentionally limited to fit the local model.
     */
    String knowledgeContext(String question, int maxChars) {
        if (!loaded) return "Реестр рецептов сервера ещё загружается.";
        int limit = Math.max(300, Math.min(4600, maxChars));
        String q = question == null ? "" : question.toLowerCase(java.util.Locale.ROOT).replace('ё', 'е');
        StringBuilder out = new StringBuilder(limit);
        append(out, "РЕЕСТР РЕЦЕПТОВ: " + registeredRecipeCount + " рецептов сервера, "
                + craftingRecipes.size() + " shaped/shapeless рецептов. " + stationSummary() + "\n", limit);
        append(out, "Правила: рецепт 2x2 делается в личном инвентаре; раскладка больше 2x2 требует верстак 3x3. "
                + "Печь плавит руды и готовит пищу; плавильная печь предназначена для руд/металлов; "
                + "коптильня — для еды; камнерез преобразует каменные материалы; кузнечный стол использует "
                + "шаблон, основу и добавку. Проверяй точную станцию и все ингредиенты до расходования вещей.\n",
                limit);

        if (contains(q, "все рецепты", "список рецептов", "полный список", "каталог рецептов",
                "все крафты", "список крафтов", "какие крафты", "какие рецепты")) {
            append(out, "КАТАЛОГ РЕЗУЛЬТАТОВ РЕЦЕПТОВ, сгруппированный по станции: "
                    + allRecipeIndex(Math.min(3700, limit - out.length())) + "\n"
                    + "Это полный индекс доступных результатов в сжатом виде. Для любого конкретного результата "
                    + "можно запросить точные ингредиенты, их альтернативы, количество и станцию отдельно.", limit);
            return out.toString();
        }

        Material focus = BlockKnowledge.findMaterialMention(question);
        if (focus != null && knowsRecipeFor(focus)) {
            append(out, "РЕЦЕПТЫ ДЛЯ " + BlockPerception.russianName(focus).toUpperCase(java.util.Locale.ROOT)
                    + ": " + recipeExplanation(focus) + "\n", limit);
            return out.toString();
        }

        if (contains(q, "редстоун", "порш", "схем", "автомат", "механизм")) {
            appendRecipes(out, List.of(Material.PISTON, Material.STICKY_PISTON, Material.REDSTONE_BLOCK,
                    Material.REPEATER, Material.COMPARATOR, Material.OBSERVER, Material.DISPENSER,
                    Material.DROPPER, Material.HOPPER), limit);
        } else if (contains(q, "кирк", "топор", "лопат", "моты", "инструмент", "добыч")) {
            appendRecipes(out, List.of(Material.WOODEN_PICKAXE, Material.STONE_PICKAXE,
                    Material.IRON_PICKAXE, Material.GOLDEN_PICKAXE, Material.DIAMOND_PICKAXE,
                    Material.NETHERITE_PICKAXE, Material.WOODEN_AXE, Material.STONE_AXE,
                    Material.IRON_AXE, Material.DIAMOND_AXE, Material.WOODEN_SHOVEL,
                    Material.IRON_SHOVEL, Material.IRON_HOE, Material.SHEARS,
                    Material.FISHING_ROD, Material.FLINT_AND_STEEL), limit);
        } else if (contains(q, "брон", "оруж", "меч", "щит", "бой", "экип")) {
            appendRecipes(out, List.of(Material.WOODEN_SWORD, Material.STONE_SWORD, Material.IRON_SWORD,
                    Material.SHIELD, Material.IRON_HELMET, Material.IRON_CHESTPLATE,
                    Material.IRON_LEGGINGS, Material.IRON_BOOTS, Material.BOW, Material.ARROW), limit);
        } else if (contains(q, "ед", "пищ", "готов", "голод", "ферм")) {
            appendRecipes(out, List.of(Material.BREAD, Material.COOKED_BEEF, Material.COOKED_PORKCHOP,
                    Material.COOKED_CHICKEN, Material.COOKED_COD, Material.COOKED_SALMON,
                    Material.BAKED_POTATO, Material.CAKE, Material.COOKIE), limit);
        } else if (contains(q, "стро", "дом", "хран", "свет", "убежищ")) {
            appendRecipes(out, List.of(Material.CRAFTING_TABLE, Material.CHEST, Material.BARREL,
                    Material.FURNACE, Material.TORCH, Material.WHITE_BED, Material.OAK_DOOR,
                    Material.OAK_STAIRS, Material.OAK_SLAB), limit);
        } else {
            // The default AI context receives a compact progression tree, not a
            // random slice of the 1,000+ recipe registry.
            appendRecipes(out, List.of(Material.OAK_PLANKS, Material.STICK, Material.CRAFTING_TABLE,
                    Material.WOODEN_PICKAXE, Material.STONE_PICKAXE, Material.FURNACE,
                    Material.TORCH, Material.CHEST, Material.WHITE_BED, Material.BREAD,
                    Material.IRON_PICKAXE, Material.SHIELD), limit);
        }
        append(out, "Если нужного предмета нет в этом кратком списке, запроси его точный рецепт по названию: "
                + "реестр хранит также альтернативные варианты ингредиентов и рецепты datapack-ов.", limit);
        return out.toString();
    }

    private String allRecipeIndex(int maxChars) {
        int budget = Math.max(200, Math.min(3700, maxChars));
        Map<String, LinkedHashSet<Material>> grouped = new LinkedHashMap<>();
        for (Recipe recipe : allRecipes) {
            ItemStack result = recipe.getResult();
            if (result == null || result.getType().isAir()) continue;
            grouped.computeIfAbsent(stationFor(recipe), ignored -> new LinkedHashSet<>()).add(result.getType());
        }
        StringBuilder index = new StringBuilder(budget);
        grouped.forEach((station, outputs) -> {
            if (index.length() >= budget) return;
            StringJoiner names = new StringJoiner(", ");
            outputs.stream().map(BlockPerception::russianName).forEach(names::add);
            append(index, "\n" + station + ": " + names + ".", budget);
        });
        if (index.length() >= budget) {
            index.setLength(Math.max(0, budget - 18));
            index.append("... список сокращён");
        }
        return index.toString();
    }

    private void appendRecipes(StringBuilder out, List<Material> outputs, int limit) {
        for (Material material : outputs) {
            if (out.length() >= limit) break;
            List<Recipe> recipes = recipesFor(material);
            if (recipes.isEmpty()) continue;
            append(out, BlockPerception.russianName(material) + ": "
                    + compactFirstRecipe(recipes.get(0)) + "\n", limit);
        }
    }

    private String stationSummary() {
        Map<String, Integer> stations = new LinkedHashMap<>();
        for (Recipe recipe : allRecipes) {
            stations.merge(stationFor(recipe), 1, Integer::sum);
        }
        StringJoiner joiner = new StringJoiner(", ");
        stations.forEach((station, count) -> joiner.add(station + " — " + count));
        return "По станциям: " + joiner;
    }

    /** Detailed recipe explanation; all registered variants are retained. */
    String recipeExplanation(Material result) {
        List<Recipe> recipes = recipesFor(result);
        if (recipes.isEmpty()) {
            return "На этом сервере не найден зарегистрированный рецепт для "
                    + BlockPerception.russianName(result) + ".";
        }
        StringJoiner variants = new StringJoiner(" | ");
        int shown = 0;
        for (Recipe recipe : recipes) {
            if (shown++ >= 5) break;
            variants.add(compactFirstRecipe(recipe));
        }
        String suffix = recipes.size() > 5 ? " Ещё вариантов: " + (recipes.size() - 5) + "." : "";
        return "Зарегистрированные рецепты для " + BlockPerception.russianName(result) + ": "
                + variants + "." + suffix;
    }

    private String compactFirstRecipe(Recipe recipe) {
        ItemStack result = recipe.getResult();
        if (result == null || result.getType().isAir()) return "неизвестный результат";
        List<String> ingredients = ingredientDescriptions(recipe);
        if (ingredients.isEmpty()) {
            return "тип " + recipe.getClass().getSimpleName()
                    + "; ингредиенты API этого типа не раскрыты в кратком описании";
        }
        StringJoiner joiner = new StringJoiner(" + ");
        ingredients.forEach(joiner::add);
        return result.getAmount() + " × " + BlockPerception.russianName(result.getType())
                + " ← " + joiner + "; станция: " + stationFor(recipe);
    }

    private List<String> ingredientDescriptions(Recipe recipe) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (recipe instanceof ShapelessRecipe shapeless) {
            for (RecipeChoice choice : shapeless.getChoiceList()) addChoice(counts, choice);
        } else if (recipe instanceof ShapedRecipe shaped) {
            Map<Character, RecipeChoice> choices = shaped.getChoiceMap();
            for (String row : shaped.getShape()) {
                for (int i = 0; i < row.length(); i++) {
                    RecipeChoice choice = choices.get(row.charAt(i));
                    if (choice != null) addChoice(counts, choice);
                }
            }
        } else if (recipe instanceof CookingRecipe<?> cooking) {
            addChoice(counts, cooking.getInputChoice());
        } else if (recipe instanceof StonecuttingRecipe stonecutting) {
            addChoice(counts, stonecutting.getInputChoice());
        } else if (recipe instanceof SmithingRecipe smithing) {
            addChoice(counts, smithing.getBase());
            addChoice(counts, smithing.getAddition());
            if (recipe instanceof org.bukkit.inventory.SmithingTransformRecipe transform) {
                addChoice(counts, transform.getTemplate());
            } else if (recipe instanceof org.bukkit.inventory.SmithingTrimRecipe trim) {
                addChoice(counts, trim.getTemplate());
            }
        }

        List<String> result = new ArrayList<>();
        counts.forEach((choice, amount) -> result.add(amount + " × " + choice));
        return result;
    }

    private void addChoice(Map<String, Integer> ingredients, RecipeChoice choice) {
        String description = describeChoice(choice);
        if (description != null && !description.isBlank()) ingredients.merge(description, 1, Integer::sum);
    }

    private String describeChoice(RecipeChoice choice) {
        if (choice == null) return null;
        if (choice instanceof RecipeChoice.MaterialChoice materials) {
            List<Material> values = materials.getChoices();
            if (values.isEmpty()) return null;
            StringJoiner alternatives = new StringJoiner(" / ");
            values.stream().limit(MAX_ALTERNATIVES)
                    .forEach(material -> alternatives.add(BlockPerception.russianName(material)));
            if (values.size() > MAX_ALTERNATIVES) alternatives.add("и ещё " + (values.size() - MAX_ALTERNATIVES));
            return alternatives.toString();
        }
        if (choice instanceof RecipeChoice.ExactChoice exact) {
            List<ItemStack> values = exact.getChoices();
            if (values.isEmpty()) return null;
            StringJoiner alternatives = new StringJoiner(" / ");
            values.stream().limit(MAX_ALTERNATIVES).filter(this::hasItem)
                    .forEach(item -> alternatives.add(BlockPerception.russianName(item.getType())));
            if (alternatives.length() == 0) return null;
            if (values.size() > MAX_ALTERNATIVES) alternatives.add("и ещё " + (values.size() - MAX_ALTERNATIVES));
            return alternatives.toString();
        }
        ItemStack representative = choice.getItemStack();
        return hasItem(representative) ? BlockPerception.russianName(representative.getType()) : null;
    }

    private boolean hasItem(ItemStack item) {
        return item != null && !item.getType().isAir();
    }

    private String stationFor(Recipe recipe) {
        if (recipe instanceof ShapedRecipe shaped) {
            String[] shape = shaped.getShape();
            int width = 0;
            for (String row : shape) width = Math.max(width, row.length());
            return shape.length > 2 || width > 2 ? "верстак 3x3" : "инвентарь 2x2 / верстак";
        }
        if (recipe instanceof ShapelessRecipe shapeless) {
            return shapeless.getChoiceList().size() > 4 ? "верстак 3x3" : "инвентарь 2x2 / верстак";
        }
        if (recipe instanceof CookingRecipe<?> cooking) {
            String kind = recipe.getClass().getSimpleName();
            String station = switch (kind) {
                case "BlastingRecipe" -> "плавильная печь";
                case "SmokingRecipe" -> "коптильня";
                case "CampfireRecipe" -> "костёр";
                default -> "обычная печь";
            };
            return station + " (" + cooking.getCookingTime() + " тиков)";
        }
        if (recipe instanceof StonecuttingRecipe) return "камнерез";
        if (recipe instanceof SmithingRecipe) return "кузнечный стол";
        return "специальная обработка (" + recipe.getClass().getSimpleName() + ")";
    }

    private boolean contains(String value, String... tokens) {
        for (String token : tokens) if (value.contains(token)) return true;
        return false;
    }

    private void append(StringBuilder target, String text, int limit) {
        if (text == null || target.length() >= limit) return;
        int remaining = limit - target.length();
        target.append(text, 0, Math.min(text.length(), remaining));
    }
}
