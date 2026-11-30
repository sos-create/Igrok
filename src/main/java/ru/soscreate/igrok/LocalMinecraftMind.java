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
    record GameDecision(String goal, String resource, String reason) { }

    private static final String MODEL_FILE = "qwen2.5-1.5b-instruct-q3_k_m.gguf";
    private static final String MODEL_URL =
            "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/" + MODEL_FILE;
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
                        if (!plugin.getConfig().getBoolean("ai.download-model", true)) {
                            throw new IllegalStateException("GGUF model missing and ai.download-model=false");
                        }
                        downloadModel(modelPath);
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
                            .setBatchSize(64)
                            .setUbatchSize(64)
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
            String answer = complete(prompt);
            answer = cleanAnswer(answer);
            return answer.isBlank() ? null : new Answer(answer);
        });
    }

    CompletableFuture<GameDecision> chooseGameAction(String context) {
        if (!enabled()) return CompletableFuture.completedFuture(null);
        String prompt = """
                <|im_start|>system
                Ты стратегический мозг автономного Minecraft-игрока Igrok на Paper 1.21.4.
                Выбери ОДНУ следующую долгосрочную цель по переданному состоянию мира.
                Учитывай выживание, здоровье, голод, инвентарь, доступные рецепты, опасности,
                текущую задачу, прогресс и сохранённые уроки. Не выдумывай предметы и ресурсы.
                Не повторяй недавно проваленный маршрут или опасную тактику.
                При низком здоровье/голоде предпочитай HUNT или SLEEP только если контекст
                подтверждает возможность безопасно выполнить задачу; непосредственная опасность
                всегда обрабатывается отдельным контроллером и имеет приоритет.
                Допустимые GOAL: IDLE, EXPLORE, MINE, HUNT, SLEEP.
                RESOURCE может быть WOOD, STONE, COAL, IRON, FOOD, NONE.
                Ответ строго в трёх строках:
                GOAL=...
                RESOURCE=...
                REASON=краткая причина по-русски
                Не добавляй никаких иных строк.
                <|im_end|>
                <|im_start|>user
                Текущее состояние:
                """ + safe(context, 3500) + """
                <|im_end|>
                <|im_start|>assistant
                """;
        return submit(() -> {
            String raw = complete(prompt);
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

    private String complete(String prompt) {
        if (model == null || closed.get()) return "";
        int contextSize = Math.max(1024, plugin.getConfig().getInt("ai.context-size", 3072));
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
                .setTemperature(0.38f)
                .setTopP(0.86f)
                .setRepeatPenalty(1.08f));
    }

    private String fitPromptToContext(String prompt, int reservedOutputTokens) {
        int contextSize = Math.max(1024, plugin.getConfig().getInt("ai.context-size", 3072));
        int maximumPromptTokens = Math.max(256, contextSize - reservedOutputTokens);
        int originalTokens = model.encode(prompt).length;
        if (originalTokens <= maximumPromptTokens) return prompt;

        // Only compact the observed world snapshot. System rules, the current goal,
        // user message and assistant prefix stay intact.
        String marker = prompt.contains("Текущее состояние:\\n")
                ? "Текущее состояние:\\n" : "Состояние Minecraft:\\n";
        int contextStart = prompt.indexOf(marker);
        if (contextStart < 0) return prompt;
        contextStart += marker.length();
        int contextEnd = prompt.indexOf("\\n<|im_end|>", contextStart);
        if (contextEnd < contextStart) return prompt;

        String prefix = prompt.substring(0, contextStart);
        String snapshot = prompt.substring(contextStart, contextEnd);
        String suffix = prompt.substring(contextEnd);
        int low = 0;
        int high = snapshot.length();
        while (low < high) {
            int middle = low + (high - low + 1) / 2;
            String candidate = prefix + snapshot.substring(0, middle) + suffix;
            if (model.encode(candidate).length <= maximumPromptTokens) low = middle;
            else high = middle - 1;
        }
        String fitted = prefix + snapshot.substring(0, low) + suffix;
        int fittedTokens = model.encode(fitted).length;
        if (fittedTokens > maximumPromptTokens) return prompt;
        plugin.getLogger().info("[IgrokAI] Контекст запроса уплотнён: "
                + originalTokens + "→" + fittedTokens + " токенов; состояние и цель сохранены.");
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

    private void downloadModel(Path destination) throws Exception {
        Path temporary = destination.resolveSibling(destination.getFileName() + ".part");
        Files.deleteIfExists(temporary);
        plugin.getLogger().info("[IgrokAI] Загружаю Qwen2.5-1.5B-Instruct Q3_K_M (около 924 МБ). "
                + "Загрузка выполняется в фоне и не блокирует Paper.");
        java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                .followRedirects(java.net.http.HttpClient.Redirect.NORMAL)
                .connectTimeout(java.time.Duration.ofSeconds(30))
                .build();
        java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(MODEL_URL))
                .timeout(java.time.Duration.ofHours(3))
                .header("User-Agent", "Igrok-Paper-Plugin/1.1")
                .GET().build();
        java.net.http.HttpResponse<Path> response = client.send(request,
                java.net.http.HttpResponse.BodyHandlers.ofFile(temporary));
        if (response.statusCode() != 200) {
            Files.deleteIfExists(temporary);
            throw new IllegalStateException("Model download HTTP " + response.statusCode());
        }
        long size = Files.size(temporary);
        if (size < MODEL_MIN_BYTES || size > MODEL_MAX_BYTES
                || !MODEL_SHA256.equalsIgnoreCase(sha256(temporary))) {
            Files.deleteIfExists(temporary);
            throw new IllegalStateException("Downloaded GGUF failed size/SHA-256 verification");
        }
        try {
            Files.move(temporary, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
            Files.move(temporary, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        plugin.getLogger().info("[IgrokAI] Модель загружена и SHA-256 проверен: " + size + " байт.");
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
                Ты — автономный персонаж Igrok, живущий в Minecraft 1.21.4. Отвечай на русском,
                естественно и по существу, помни что ты именно игровой персонаж, а не справочник.
                Учитывай переданный контекст мира, инвентарь, здоровье, голод, текущую цель,
                реальные рецепты сервера, характер, отношения и прошлые ошибки. Не утверждай,
                что сделал действие, если контекст не подтверждает его выполнение. Не выдумывай
                содержимое инвентаря, координаты, события и возможности. Если не знаешь — скажи
                честно. Игровые действия выполняются отдельными проверенными контроллерами.
                """.strip() + "\nПримеры манеры общения (это примеры, не факты текущего мира):\n"
                + safe(examples, 900) + "\nСостояние Minecraft:\n" + safe(context, 4200)
                + "\n<|im_end|>\n<|im_start|>user\n" + safe(player, 48) + ": "
                + safe(message, 500) + "\n<|im_end|>\n<|im_start|>assistant\n";
    }

    private String retrieveDialogueExamples(String query) {
        if (query == null || query.isBlank()) return "";
        String[] terms = query.toLowerCase(Locale.ROOT).replace('ё', 'е')
                .split("[^\\p{L}\\p{N}]+");
        List<String[]> ranked = new ArrayList<>();
        try (InputStream stream = getClass().getResourceAsStream("/ai-data/dialogue-seed-ru.jsonl")) {
            if (stream == null) return "";
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(stream, java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String lower = line.toLowerCase(Locale.ROOT).replace('ё', 'е');
                    int score = 0;
                    for (String term : terms) {
                        if (term.length() >= 4 && lower.contains(term)) score++;
                    }
                    if (score > 0) ranked.add(new String[]{Integer.toString(score), line});
                }
            }
        } catch (Exception ignored) { }
        ranked.sort((a, b) -> Integer.compare(Integer.parseInt(b[0]), Integer.parseInt(a[0])));
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < Math.min(3, ranked.size()); i++) {
            if (result.length() > 0) result.append('\n');
            result.append(ranked.get(i)[1]);
        }
        return result.toString();
    }

    private static GameDecision parseDecision(String output) {
        if (output == null || output.isBlank()) return null;
        String goal = null, resource = "NONE", reason = "";
        java.util.regex.Pattern goalPattern = java.util.regex.Pattern.compile(
                "(?i)\\\\bGOAL\\\\b\\\\s*(?:=|:|-)\\\\s*(IDLE|EXPLORE|MINE|HUNT|SLEEP)\\\\b");
        java.util.regex.Matcher goalMatcher = goalPattern.matcher(output);
        if (goalMatcher.find()) goal = goalMatcher.group(1).toUpperCase(Locale.ROOT);

        for (String line : output.split("\\\\R")) {
            int split = line.indexOf('=');
            if (split < 0) split = line.indexOf(':');
            if (split < 0) continue;
            String key = line.substring(0, split).replaceAll("[^A-Za-z_]", "")
                    .trim().toUpperCase(Locale.ROOT);
            String value = line.substring(split + 1).trim().toUpperCase(Locale.ROOT);
            switch (key) {
                case "GOAL" -> {
                    java.util.regex.Matcher valueMatcher = java.util.regex.Pattern
                            .compile("^(IDLE|EXPLORE|MINE|HUNT|SLEEP)\\\\b").matcher(value);
                    if (valueMatcher.find()) goal = valueMatcher.group(1);
                }
                case "RESOURCE" -> {
                    java.util.regex.Matcher valueMatcher = java.util.regex.Pattern
                            .compile("^(WOOD|STONE|COAL|IRON|FOOD|NONE)\\\\b").matcher(value);
                    if (valueMatcher.find()) resource = valueMatcher.group(1);
                }
                case "REASON" -> reason = safe(line.substring(split + 1).trim(), 180);
            }
        }
        // Validate null separately: ImmutableCollections.List.of(...).contains(null)
        // throws NullPointerException on Java 21 instead of returning false.
        if (goal == null || !List.of("IDLE", "EXPLORE", "MINE", "HUNT", "SLEEP").contains(goal)) return null;
        if (!List.of("WOOD", "STONE", "COAL", "IRON", "FOOD", "NONE").contains(resource)) resource = "NONE";
        return new GameDecision(goal, resource, reason);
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
