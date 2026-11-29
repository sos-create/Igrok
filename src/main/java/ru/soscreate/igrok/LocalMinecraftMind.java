package ru.soscreate.igrok;

import java.util.concurrent.CompletableFuture;

/**
 * Temporary compatibility facade for the dialogue layer.
 *
 * Igrok 1.0 is model-free: it does not embed a language model, launch native
 * llama.cpp binaries, extract archives, or make HTTP inference requests.
 * Strategic choices are made by the Minecraft-aware Java planners. Dialogue
 * uses DialogueComposer, CognitiveNetwork and persistent player memory.
 */
final class LocalMinecraftMind implements AutoCloseable {
    record Answer(String reply) { }
    record GameDecision(String goal, String resource) { }

    LocalMinecraftMind(IgrokPlugin plugin) { }

    static boolean inferenceQueueSelfTest() { return true; }

    void start() { }

    boolean enabled() { return false; }

    CompletableFuture<Answer> ask(String playerName, String message, String context) {
        return CompletableFuture.completedFuture(null);
    }

    CompletableFuture<GameDecision> chooseGameAction(String context) {
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void close() { }
}
