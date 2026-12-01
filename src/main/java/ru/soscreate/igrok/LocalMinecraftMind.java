package ru.soscreate.igrok;

import de.kherud.llama.InferenceParameters;
import de.kherud.llama.LlamaModel;
import de.kherud.llama.ModelParameters;
import org.bukkit.configuration.file.FileConfiguration;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

/**
 * Real local GGUF inference. Model download, native initialization and all
 * generation happen on one bounded daemon worker, never on the Paper thread.
 * The model can suggest plans and write dialogue; Paper controllers remain the
 * only authority allowed to mutate the world.
 */
final class LocalMinecraftMind implements AutoCloseable {
    record Answer(String reply) { }
    record GameDecision(String goal, String resource, String combo, String reason) { }
    private record DialogueExample(String normalized, String original) { }

    private static final String MODEL_FILE = "qwen2.5-1.5b-instruct-q3_k_m.gguf";
    private static final String MODEL_SHA256 =
            "58cb5c05ecef48e82961f1a2be6544145ea26136f69dddda4bbbd092f0e4b993";
    private static final long MODEL_MIN_BYTES = 900_000_000L;
    private static final long MODEL_MAX_BYTES = 1_050_000_000L;

    private final IgrokPlugin plugin;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(8), task -> {
                Thread thread = new Thread(task, "Igrok-LocalAI");
                thread.setDaemon(true);
                thread.setPriority(Thread.NORM_PRIORITY - 1);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledExecutorService retryTimer = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "Igrok-AI-Retry");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });
    private final AtomicInteger retryAttempts = new AtomicInteger();
    private final AtomicBoolean closed = new AtomicBoolean();
    // Cache the bundled corpus once; chat requests must not repeatedly read the
    // resource file from the plugin JAR.
    private volatile List<DialogueExample> dialogueExamples;
    private volatile boolean ready;
    private volatile boolean loading;
    private LlamaModel model; // accessed only by worker thread

    LocalMinecraftMind(IgrokPlugin plugin) {
        this.plugin = plugin;
    }

    void start() {
        if (loading || ready || closed.get()
                || !plugin.getConfig().getBoolean("ai.enabled", true)) return;
        loading = true;
        try {
            worker.execute(() -> {
                try {
                    Path modelPath = resolveModelPath();
                    if (!Files.isRegularFile(modelPath) || !verifyModel(modelPath)) {
                        extractBundledModel(modelPath);
                    } else {
                        plugin.getLogger().info("[IgrokAI] Встроенная модель уже распакована и SHA-256 проверен.");
                    }
                    int threads = Math.max(1, Math.min(2,
                            plugin.getConfig().getInt("ai.cpu-threads", 1)));
                    int context = Math.max(1024, Math.min(3072,
                            plugin.getConfig().getInt("ai.context-size", 2048)));
                    ModelParameters parameters = new ModelParameters()
                            .setModel(modelPath.toAbsolutePath().toString())
                            .setThreads(threads)
                            .setThreadsBatch(threads)
                            .setCtxSize(context)
                            .setBatchSize(32)
                            .setUbatchSize(32)
                            .setGpuLayers(0)
                            .skipWarmup();
                    model = new LlamaModel(parameters);
                    String runtimeProbe = model.complete(new InferenceParameters(
                            "<|im_start|>system\nОтветь строго AI_RUNTIME_OK.<|im_end|>\n"
                                    + "<|im_start|>user\nПроверка локального вывода.<|im_end|>\n"
                                    + "<|im_start|>assistant\n")
                            .setNPredict(12).setTemperature(0.0f));
                    if (runtimeProbe == null || !runtimeProbe.toUpperCase(Locale.ROOT).contains("AI_RUNTIME_OK")) {
                        throw new IllegalStateException("llama.cpp returned an empty runtime self-test");
                    }
                    GameDecision parserProbe = parseDecision("PLAN=SMART_RESOURCE_SEARCH");
                    if (parserProbe == null || !"MINE".equals(parserProbe.goal())
                            || !"BEST".equals(parserProbe.resource())
                            || !"SMART_RESOURCE_SEARCH".equals(parserProbe.combo())
                            || !strategicComboParserSelfTest()) {
                        throw new IllegalStateException("Strategic response parser self-test failed");
                    }
                    plugin.getLogger().info("[IgrokAI] STRATEGIC_PARSER_SELF_TEST_OK");
                    if (!strategicComboParserSelfTest()) {
                        throw new IllegalStateException("Strategic combo parser self-test failed");
                    }
                    plugin.getLogger().info("[IgrokAI] STRATEGIC_COMBO_PARSER_SELF_TEST_OK");
                    retryAttempts.set(0);
                    ready = true;
                    plugin.getLogger().info("[IgrokAI] AI_RUNTIME_SELF_TEST_OK output="
                            + safe(runtimeProbe, 48));
                    plugin.getLogger().info("[IgrokAI] Qwen2.5-1.5B-Instruct Q3_K_M загружена; "
                            + "локальный вывод включён, CPU threads=" + threads
                            + ", context=" + context + ".");
                    if (Boolean.getBoolean("igrok.test.ai")) {
                        ask("CI", "Привет. Какая у тебя текущая цель?",
                                "Ты находишься в мире выживания. Текущая цель: собрать древесину и построить убежище.")
                                .whenComplete((answer, error) -> {
                                    if (error == null && answer != null && !answer.reply().isBlank()) {
                                        plugin.getLogger().info("[IgrokAI] CHAT_MODEL_SELF_TEST_OK");
                                    } else {
                                        plugin.getLogger().severe("[IgrokAI] CHAT_MODEL_SELF_TEST_FAILED");
                                    }
                                });
                    }
                } catch (Throwable error) {
                    plugin.getLogger().log(Level.SEVERE,
                            "[IgrokAI] Не удалось загрузить локальную нейросеть. "
                                    + "Детерминированные игровые контроллеры продолжат работу.", error);
                    closeModel();
                    scheduleRetry();
                } finally {
                    loading = false;
                }
            });
        } catch (RuntimeException rejected) {
            loading = false;
            plugin.getLogger().warning("[IgrokAI] Очередь загрузки нейросети занята.");
        }
    }

    private void scheduleRetry() {
        if (closed.get() || !plugin.getConfig().getBoolean("ai.enabled", true)) return;
        int attempt = retryAttempts.getAndIncrement();
        long delayMinutes = switch (Math.min(attempt, 3)) {
            case 0 -> 1L;
            case 1 -> 5L;
            case 2 -> 15L;
            default -> 60L;
        };
        plugin.getLogger().warning("[IgrokAI] Модель пока недоступна; повторная попытка загрузки через "
                + delayMinutes + " мин. Сервер и игровые контроллеры продолжают работать.");
        try {
            retryTimer.schedule(this::start, delayMinutes, TimeUnit.MINUTES);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // Plugin is shutting down.
        }
    }

    boolean enabled() {
        return ready && !closed.get();
    }

    CompletableFuture<Answer> ask(String playerName, String message, String context) {
        if (!enabled() || message == null || message.isBlank()) {
            return CompletableFuture.completedFuture(null);
        }
        String prompt = buildChatPrompt(playerName, message, context);
        return submit(() -> {
            String answer = complete(prompt, 0.52f);
            answer = cleanAnswer(answer);
            return answer.isBlank() ? null : new Answer(answer);
        });
    }

    CompletableFuture<GameDecision> chooseGameAction(String context) {
        if (!enabled()) return CompletableFuture.completedFuture(null);
        String prompt = """
                <|im_start|>system
                Ты — стратегический мозг автономного игрока Minecraft Java 1.21.4 в режиме выживания.
                Выбери ОДИН следующий план по фактическому состоянию. Ты не управляешь клавишами и не выдаёшь координаты:
                ты выбираешь тактику, а проверенные алгоритмы выполняют движение, добычу и строительство.
                TREE_HARVEST: древесина нужна для инструментов, топлива или проекта; выбрать безопасный кластер деревьев и рубить топором.
                STONE_TUNNEL: нужен камень; короткая ровная шахта с опорой, освещением и запасным выходом, без копания прямо вниз.
                ORE_STAIRCASE: нужны руды; проверить уровень кирки, фактически видимые жилы и поддерживаемую лестницу.
                SMART_RESOURCE_SEARCH: сравнить доступные ресурсы с дефицитом проекта, инструментом, расстоянием и риском; не добывать лишнее.
                SAFE_EXPLORE: конкретной полезной цели нет или нужного ресурса не видно; выбрать безопасный новый район, избегая уже неудачных маршрутов.
                HUNT_AND_COOK: еды мало; искать безопасный источник, учитывать здоровье, оружие, расстояние и обратный путь.
                HOUSE_BUILD: только когда активный заказ строительства подтверждён и точный следующий этап чертежа обеспечен материалами.
                ПРИОРИТЕТЫ: выживание и угрозы важнее добровольных задач; низкое здоровье/голод — не отправляй в шахту.
                ПЕРЕД МАРШРУТОМ: предпочитай свободный обход препятствия; не толкайся в одну клетку. Обычная дверь может открываться.
                Если безопасного обхода нет, исполнитель может убрать только видимый природный блок из разрешённого списка;
                никогда не предлагай ломать сундуки, постройки игроков, бедрок, обсидиан или TNT.
                В пещере учитывай освещение, опору, высоту прохода и возможность вернуться; не преследуй моба вслепую.
                При выборе ресурсов учитывай уже имеющийся инвентарь, прочность инструмента, еду и нужды дома/фермы.
                В строительстве думай поэтапно: площадка, фундамент, каркас, стены/проёмы, крыша, свет, декор и двор.
                Учитывай 512 тактических вариантов маршрута/риска: безопасный обход, короткий путь, высокий путь,
                исследование нового направления, знакомый коридор, экономия еды и инструмента.
                Не повторяй недавно провалившийся план. Выбирай действие с наибольшей полезностью сейчас,
                но не меняй цель без причины каждые несколько секунд.
                Верни строго одну строку формата PLAN=SAFE_EXPLORE и ничего больше.
                Допустимые коды: TREE_HARVEST, STONE_TUNNEL, ORE_STAIRCASE, SMART_RESOURCE_SEARCH, SAFE_EXPLORE, HUNT_AND_COOK, HOUSE_BUILD.
                <|im_end|>
                <|im_start|>user
                Состояние Minecraft:
                """ + safe(context, 3600) + """
                <|im_end|>
                <|im_start|>assistant
                """;
        return submit(() -> {
            String raw = completeStrategic(prompt);
            GameDecision decision = parseDecision(raw);
            if (decision == null) {
                plugin.getLogger().warning("[IgrokAI] Нераспознанный стратегический ответ модели: "
                        + safe(raw, 320).replaceAll("\\s+", " "));
            }
            return decision;
        });
    }

    private <T> CompletableFuture<T> submit(java.util.concurrent.Callable<T> action) {
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            worker.execute(() -> {
                if (closed.get() || !ready) {
                    future.complete(null);
                    return;
                }
                try {
                    future.complete(action.call());
                } catch (Throwable error) {
                    future.completeExceptionally(error);
                    plugin.getLogger().log(Level.WARNING, "[IgrokAI] Ошибка локального вывода.", error);
                }
            });
        } catch (RuntimeException rejected) {
            future.complete(null);
        }
        return future;
    }

    private String complete(String prompt, float temperature) {
        if (model == null || closed.get()) return "";
        int contextSize = Math.max(1024, Math.min(3072,
                plugin.getConfig().getInt("ai.context-size", 2048)));
        // Reserve room for a useful answer. The reserved size is not a reply cap:
        // generation is allowed to consume every remaining token in the model context.
        String fittedPrompt = fitPromptToContext(prompt, Math.min(512, contextSize / 4));
        int promptTokens = model.encode(fittedPrompt).length;
        int outputTokenBudget = contextSize - promptTokens - 8;
        if (outputTokenBudget < 32) {
            plugin.getLogger().warning("[IgrokAI] Промпт слишком велик для контекста: "
                    + promptTokens + "/" + contextSize + " токенов; запрос пропущен.");
            return "";
        }
        plugin.getLogger().fine("[IgrokAI] Контекст запроса: вход=" + promptTokens
                + ", доступно для ответа=" + outputTokenBudget + ", окно=" + contextSize);
        return model.complete(new InferenceParameters(fittedPrompt)
                // Dynamic budget = all remaining context, not an arbitrary 100/120-token cap.
                .setNPredict(outputTokenBudget)
                .setStopStrings("<|im_end|>", "<|endoftext|>")
                .setTemperature(Math.max(0.0f, Math.min(0.8f, temperature)))
                .setTopP(0.86f)
                .setRepeatPenalty(1.08f));
    }

    /**
     * Strategic inference is deliberately bounded: ordinary game actions are
     * deterministic and must not wait behind multi-minute, oversized planning prompts.
     */
    private String completeStrategic(String prompt) {
        if (model == null || closed.get()) return "";
        int contextSize = Math.max(1024, Math.min(3072,
                plugin.getConfig().getInt("ai.context-size", 2048)));
        int maxPromptTokens = Math.max(384, Math.min(900, contextSize - 64));
        String fittedPrompt = prompt;
        int promptTokens = model.encode(fittedPrompt).length;
        if (promptTokens > maxPromptTokens) {
            fittedPrompt = fitPromptToContext(prompt, contextSize - maxPromptTokens);
            promptTokens = model.encode(fittedPrompt).length;
        }
        if (promptTokens > maxPromptTokens || promptTokens + 64 > contextSize) {
            plugin.getLogger().warning("[IgrokAI] Стратегический промпт слишком велик; решение пропущено.");
            return "";
        }
        plugin.getLogger().fine("[IgrokAI] Компактный стратегический запрос: вход="
                + promptTokens + " токенов, выход до 48 токенов; конкретный COMBO обязателен.");
        return model.complete(new InferenceParameters(fittedPrompt)
                .setNPredict(48)
                .setStopStrings("<|im_end|>", "<|endoftext|>")
                .setTemperature(0.12f)
                .setTopP(0.80f)
                .setRepeatPenalty(1.08f));
    }

    private String fitPromptToContext(String prompt, int reservedOutputTokens) {
        int contextSize = Math.max(1024, Math.min(3072,
                plugin.getConfig().getInt("ai.context-size", 2048)));
        int maximumPromptTokens = Math.max(256, contextSize - reservedOutputTokens);
        int originalTokens = model.encode(prompt).length;
        if (originalTokens <= maximumPromptTokens) return prompt;

        // Keep system instructions and the full state label; compact only the
        // snapshot between its heading and the following ChatML end marker.
        int heading = prompt.indexOf("Текущее состояние:");
        if (heading < 0) heading = prompt.indexOf("Состояние Minecraft:");
        if (heading < 0) return prompt;
        int contextStart = prompt.indexOf('\n', heading);
        if (contextStart < 0) return prompt;
        contextStart++;
        int contextEnd = prompt.indexOf("<|im_end|>", contextStart);
        if (contextEnd < contextStart) return prompt;

        String prefix = prompt.substring(0, contextStart);
        String snapshot = prompt.substring(contextStart, contextEnd);
        String suffix = prompt.substring(contextEnd);
        // The beginning contains health, inventory and the active task; the end
        // contains accumulated lessons and settlement priorities. Preserve both
        // ends so compaction cannot silently remove long-term learning.
        int tailLength = Math.min(snapshot.length(), Math.min(512, Math.max(180, snapshot.length() / 5)));
        int headLimit = Math.max(0, snapshot.length() - tailLength);
        String tail = snapshot.substring(headLimit);
        String omission = "\n[Промежуточные подробности сокращены; текущая задача и накопленные уроки сохранены]\n";
        int low = 0;
        int high = headLimit;
        while (low < high) {
            int middle = low + (high - low + 1) / 2;
            String candidate = prefix + snapshot.substring(0, middle) + omission + tail + suffix;
            if (model.encode(candidate).length <= maximumPromptTokens) low = middle;
            else high = middle - 1;
        }
        String fitted = prefix + snapshot.substring(0, low) + omission + tail + suffix;
        int fittedTokens = model.encode(fitted).length;
        if (fittedTokens > maximumPromptTokens) return prompt;
        plugin.getLogger().info("[IgrokAI] Контекст запроса уплотнён: "
                + originalTokens + "→" + fittedTokens + " токенов; сохранены начало состояния и хвост долговременной памяти.");
        return fitted;
    }

    private Path resolveModelPath() throws Exception {
        Path data = plugin.getDataFolder().toPath().toAbsolutePath().normalize();
        String configured = plugin.getConfig().getString("ai.model-file", "models/" + MODEL_FILE);
        Path result = data.resolve(configured).normalize();
        if (!result.startsWith(data)) throw new IllegalArgumentException("ai.model-file must stay inside plugins/Igrok");
        Files.createDirectories(result.getParent());
        return result;
    }

    private boolean verifyModel(Path file) {
        try {
            long size = Files.size(file);
            return size >= MODEL_MIN_BYTES && size <= MODEL_MAX_BYTES
                    && MODEL_SHA256.equalsIgnoreCase(sha256(file));
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * llama.cpp requires a real filesystem path, so the GGUF is bundled as a
     * JAR resource and extracted once to the plugin data directory. No network
     * access is needed on the game server.
     */
    private void extractBundledModel(Path destination) throws Exception {
        String resourceName = "/ai-model/" + MODEL_FILE;
        Path temporary = destination.resolveSibling(destination.getFileName() + ".part");
        Files.deleteIfExists(temporary);
        plugin.getLogger().info("[IgrokAI] Извлекаю встроенную Qwen-модель из JAR (около 924 МБ).");
        try (InputStream bundled = getClass().getResourceAsStream(resourceName)) {
            if (bundled == null) {
                throw new IllegalStateException("Bundled GGUF resource is missing from Igrok JAR: " + resourceName);
            }
            Files.copy(bundled, temporary, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception error) {
            Files.deleteIfExists(temporary);
            throw error;
        }
        long size = Files.size(temporary);
        if (size < MODEL_MIN_BYTES || size > MODEL_MAX_BYTES
                || !MODEL_SHA256.equalsIgnoreCase(sha256(temporary))) {
            Files.deleteIfExists(temporary);
            throw new IllegalStateException("Bundled GGUF failed size/SHA-256 verification");
        }
        try {
            Files.move(temporary, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
            Files.move(temporary, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        plugin.getLogger().info("[IgrokAI] BUNDLED_MODEL_EXTRACTED_OK bytes=" + size
                + " sha256=" + MODEL_SHA256);
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new BufferedInputStream(Files.newInputStream(file))) {
            byte[] buffer = new byte[1024 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) if (read > 0) digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private String buildChatPrompt(String player, String message, String context) {
        String examples = retrieveDialogueExamples(message);
        return """
                <|im_start|>system
                Ты — самостоятельный житель Minecraft по имени Igrok, а не помощник-справочник.
                Разговаривай по-русски живо и естественно: у тебя есть характер, собственные
                предпочтения, мнение и планы; можешь соглашаться, спорить, шутить и объяснять,
                почему тебе самому интересна или неинтересна идея игрока. Не поддакивай автоматически
                и не повторяй одну и ту же заготовку. Помни текущую жизнь, прошлые разговоры,
                отношения с собеседником, свои успехи и ошибки. Отвечай в контексте происходящего
                в мире и не выдавай догадки за факты. Не говори, что построил, добыл, увидел или
                сделал что-либо, пока снимок состояния этого не подтверждает. Не выдумывай
                инвентарь, рецепты, координаты, события и возможности. Если информации не хватает,
                честно скажи, что нужно проверить. Игровые действия выполняют контроллеры плагина.
                """.strip() + "\nПримеры манеры общения (это примеры, не факты текущего мира):\n"
                + safe(examples, 900) + "\nСостояние Minecraft:\n" + safe(context, 4200)
                + "\n<|im_end|>\n<|im_start|>user\n" + safe(player, 48) + ": "
                + safe(message, 500) + "\n<|im_end|>\n<|im_start|>assistant\n";
    }

    private List<DialogueExample> dialogueExamples() {
        List<DialogueExample> cached = dialogueExamples;
        if (cached != null) return cached;
        synchronized (this) {
            if (dialogueExamples != null) return dialogueExamples;
            List<DialogueExample> loaded = new ArrayList<>(1000);
            try (InputStream stream = getClass().getResourceAsStream("/ai-data/dialogue-seed-ru.jsonl")) {
                if (stream != null) {
                    try (java.io.BufferedReader reader = new java.io.BufferedReader(
                            new java.io.InputStreamReader(stream, java.nio.charset.StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            if (!line.isBlank()) loaded.add(new DialogueExample(
                                    line.toLowerCase(Locale.ROOT).replace('ё', 'е'), line));
                        }
                    }
                }
            } catch (Exception error) {
                plugin.getLogger().warning("[IgrokAI] Не удалось прочитать примеры диалога: "
                        + error.getClass().getSimpleName());
            }
            dialogueExamples = List.copyOf(loaded);
            return dialogueExamples;
        }
    }

    private String retrieveDialogueExamples(String query) {
        if (query == null || query.isBlank()) return "";
        String[] terms = query.toLowerCase(Locale.ROOT).replace('ё', 'е')
                .split("[^\\p{L}\\p{N}]+");
        DialogueExample[] best = new DialogueExample[3];
        int[] scores = new int[3];
        for (DialogueExample example : dialogueExamples()) {
            int score = 0;
            for (String term : terms) {
                if (term.length() >= 4 && example.normalized().contains(term)) score++;
            }
            if (score == 0 || score <= scores[2]) continue;
            int slot = 2;
            while (slot > 0 && score > scores[slot - 1]) {
                scores[slot] = scores[slot - 1];
                best[slot] = best[slot - 1];
                slot--;
            }
            scores[slot] = score;
            best[slot] = example;
        }
        StringBuilder result = new StringBuilder();
        for (DialogueExample example : best) {
            if (example == null) continue;
            if (result.length() > 0) result.append('\n');
            result.append(example.original());
        }
        return result.toString();
    }

    private static GameDecision parseDecision(String output) {
        if (output == null || output.isBlank()) return null;
        java.util.regex.Matcher planMatcher = java.util.regex.Pattern.compile(
                "(?i)\\bPLAN\\s*(?:=|:)\\s*(TREE_HARVEST|STONE_TUNNEL|ORE_STAIRCASE|SMART_RESOURCE_SEARCH|SAFE_EXPLORE|HUNT_AND_COOK|HOUSE_BUILD)\\b")
                .matcher(output);
        if (!planMatcher.find()) return null;
        String plan = planMatcher.group(1).toUpperCase(Locale.ROOT);
        return switch (plan) {
            case "TREE_HARVEST" -> new GameDecision("MINE", "WOOD", "TREE_HARVEST",
                    "Qwen выбрала добычу наиболее полезной древесины.");
            case "STONE_TUNNEL" -> new GameDecision("MINE", "STONE", "STONE_TUNNEL",
                    "Qwen выбрала добычу камня ровным поддерживаемым проходом.");
            case "ORE_STAIRCASE" -> new GameDecision("MINE", "BEST", "ORE_STAIRCASE",
                    "Qwen выбрала поиск руды с безопасным лестничным спуском.");
            case "SMART_RESOURCE_SEARCH" -> new GameDecision("MINE", "BEST", "SMART_RESOURCE_SEARCH",
                    "Qwen выбрала сравнение видимых ресурсов по полезности.");
            case "SAFE_EXPLORE" -> new GameDecision("EXPLORE", "NONE", "SAFE_EXPLORE",
                    "Qwen выбрала безопасную разведку по A* маршруту.");
            case "HUNT_AND_COOK" -> new GameDecision("HUNT", "FOOD", "HUNT_AND_COOK",
                    "Qwen выбрала поиск еды.");
            case "HOUSE_BUILD" -> new GameDecision("IDLE", "NONE", "HOUSE_BUILD",
                    "Qwen выбрала строительство готового проекта поселения.");
            default -> null;
        };
    }

    static boolean strategicComboParserSelfTest() {
        GameDecision explore = parseDecision("PLAN=SAFE_EXPLORE");
        GameDecision tree = parseDecision("PLAN=TREE_HARVEST");
        GameDecision ore = parseDecision("PLAN=ORE_STAIRCASE");
        GameDecision stone = parseDecision("PLAN=STONE_TUNNEL");
        GameDecision smart = parseDecision("PLAN=SMART_RESOURCE_SEARCH");
        GameDecision hunt = parseDecision("PLAN=HUNT_AND_COOK");
        GameDecision house = parseDecision("PLAN=HOUSE_BUILD");
        GameDecision invalidIdle = parseDecision("PLAN=IDLE");
        GameDecision invalidRest = parseDecision("PLAN=NIGHT_REST");
        GameDecision invalid = parseDecision("GOAL=IDLE RESOURCE=STONE COMBO=SAFE_EXPLORE");
        return explore != null && "EXPLORE".equals(explore.goal())
                && "SAFE_EXPLORE".equals(explore.combo())
                && tree != null && "WOOD".equals(tree.resource())
                && "TREE_HARVEST".equals(tree.combo())
                && ore != null && "BEST".equals(ore.resource())
                && "ORE_STAIRCASE".equals(ore.combo())
                && stone != null && "STONE_TUNNEL".equals(stone.combo())
                && smart != null && "SMART_RESOURCE_SEARCH".equals(smart.combo())
                && hunt != null && "HUNT".equals(hunt.goal())
                && house != null && "IDLE".equals(house.goal())
                && "HOUSE_BUILD".equals(house.combo())
                && invalidIdle == null && invalidRest == null
                && invalid == null;
    }

    private static String cleanAnswer(String value) {
        if (value == null) return "";
        String answer = value.replace("<|im_end|>", "").replace("<|endoftext|>", "").trim();
        return answer;
    }

    private static String safe(String value, int max) {
        if (value == null) return "";
        String clean = value.replaceAll("[\\p{Cntrl}&&[^\n\\t]]", " ").trim();
        return clean.length() <= max ? clean : clean.substring(0, max);
    }

    private void closeModel() {
        ready = false;
        if (model != null) {
            try { model.close(); } catch (Throwable ignored) { }
            model = null;
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        retryTimer.shutdownNow();
        // JNI inference must never be interrupted: llama.cpp may crash the JVM
        // if its native context is closed while generation is still running.
        // Clear pending work, enqueue native destruction behind the active call,
        // and let the daemon worker finish naturally during server shutdown.
        worker.getQueue().clear();
        try {
            worker.execute(this::closeModel);
        } catch (RuntimeException ignored) {
            // The worker has already terminated; the OS reclaims native memory
            // when the server JVM exits.
        }
        worker.shutdown();
        try {
            // Wait for the bounded native generation to return before Paper
            // tears down the JVM. Never interrupt llama.cpp while inside JNI.
            if (!worker.awaitTermination(180, TimeUnit.SECONDS)) {
                plugin.getLogger().severe("[IgrokAI] Native inference did not finish within 180 seconds; "
                        + "leaving the daemon worker uninterrupted to avoid a JVM crash.");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            plugin.getLogger().warning("[IgrokAI] Shutdown wait interrupted; native worker was not force-stopped.");
        }
    }
}
