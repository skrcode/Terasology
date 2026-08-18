// Copyright 2021 The Terasology Foundation
// SPDX-License-Identifier: Apache-2.0
package org.terasology.engine.logic.behavior.core;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Repairs a class of malformed {@code .behavior} JSON files: a stray/trailing comma in a composite node's child
 * array (e.g. {@code { selector: [success, success,] } }) parses as an extra, phantom {@code null} array entry -
 * see {@link BehaviorTreeBuilder#getCompositeNode} and https://github.com/MovingBlocks/Terasology/issues/5099.
 * That slot never represented a real child (there's nothing between the comma and the closing bracket), so
 * removing it loses nothing and is safe to do automatically.
 * <p>
 * A decorator with an explicit {@code "child": null} is a different, <em>not</em> safely auto-fixable case: a
 * real child was supposed to be there and isn't, and there's no way to guess what it should have been. Those are
 * reported, not touched. A decorator missing the {@code child} key entirely can't be told apart from a legitimate
 * childless action without knowing which JSON keys are registered as decorators (that needs a live module
 * environment, which this offline tool doesn't have) - it will slip through undetected here and still needs
 * {@link BehaviorTreeBuilder}'s own load-time check to be caught.
 */
public final class BehaviorTreeRepairTool {
    private static final Logger logger = LoggerFactory.getLogger(BehaviorTreeRepairTool.class);

    private BehaviorTreeRepairTool() {
    }

    public static final class Result {
        public final boolean changed;
        public final int nullArrayEntriesRemoved;
        public final List<String> unfixableIssues;
        /** The cleaned JSON, or {@code null} if {@link #changed} is false. */
        public final String cleanedJson;

        private Result(boolean changed, int nullArrayEntriesRemoved, List<String> unfixableIssues, String cleanedJson) {
            this.changed = changed;
            this.nullArrayEntriesRemoved = nullArrayEntriesRemoved;
            this.unfixableIssues = unfixableIssues;
            this.cleanedJson = cleanedJson;
        }
    }

    /**
     * Cleans the given behavior tree JSON: strips phantom null entries from composite child arrays, and reports
     * (without touching) any null/missing decorator child it finds along the way. Does not touch any file.
     *
     * @param json the raw file contents
     * @return the result of the scan - {@link Result#changed} is false if there was nothing to remove
     */
    public static Result clean(String json) {
        JsonElement root = JsonParser.parseString(json);
        List<String> unfixable = new ArrayList<>();
        int[] removed = {0};
        JsonElement cleaned = stripPhantomNulls(root, unfixable, removed);
        if (removed[0] == 0) {
            return new Result(false, 0, unfixable, null);
        }
        String cleanedJson = new GsonBuilder().setPrettyPrinting().create().toJson(cleaned);
        return new Result(true, removed[0], unfixable, cleanedJson);
    }

    /**
     * Repairs a {@code .behavior} file on disk in place, if it has any safely-fixable phantom null array entries.
     * The original is preserved alongside as {@code <name>.bak} - or {@code <name>.bak.1}, {@code .bak.2}, etc. if
     * an earlier repair already left a {@code .bak} there, so a repeat run never clobbers a previous backup.
     * The repaired content is written to a temporary file first and moved into place atomically, so a failure
     * partway through can't leave the source file truncated or corrupt.
     * <p>
     * If the file also has an unfixable issue (a decorator's null/missing child - see the class doc), nothing is
     * written: fixing the array entries alone would still leave a broken file, and this tool can't guess what the
     * decorator's missing child was supposed to be. Deliberately does not validate the result by loading it
     * through {@link BehaviorTreeBuilder}: that requires a live module environment to resolve custom
     * action/decorator names, which an offline repair tool doesn't have.
     *
     * @param file the {@code .behavior} file to repair
     * @return the result of the repair attempt
     * @throws IOException if the file can't be read, backed up or written
     */
    public static Result repair(Path file) throws IOException {
        String original = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        Result result = clean(original);
        if (!result.changed) {
            return result;
        }
        if (!result.unfixableIssues.isEmpty()) {
            logger.warn("Not repairing '{}': found unfixable issues too - {}", file, result.unfixableIssues);
            return new Result(false, result.nullArrayEntriesRemoved, result.unfixableIssues, null);
        }
        Path backup = nextFreeBackupPath(file);
        Files.write(backup, original.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);

        Path temporary = Files.createTempFile(file.toAbsolutePath().getParent(), file.getFileName().toString(), ".tmp");
        try {
            Files.write(temporary, result.cleanedJson.getBytes(StandardCharsets.UTF_8));
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }

        logger.info("Repaired '{}': removed {} phantom null entr{} (backup at '{}')",
                file, result.nullArrayEntriesRemoved, result.nullArrayEntriesRemoved == 1 ? "y" : "ies", backup);
        return result;
    }

    private static Path nextFreeBackupPath(Path file) {
        Path candidate = file.resolveSibling(file.getFileName() + ".bak");
        int suffix = 1;
        while (Files.exists(candidate)) {
            candidate = file.resolveSibling(file.getFileName() + ".bak." + suffix);
            suffix++;
        }
        return candidate;
    }

    /**
     * Command-line entry point, since a file broken this way stops the game from even starting -
     * {@code gradle :engine:run... } isn't an option, this needs to run standalone against the raw file(s).
     *
     * @param args one or more paths to {@code .behavior} files
     */
    public static void main(String[] args) throws IOException {
        if (args.length == 0) {
            System.err.println("Usage: BehaviorTreeRepairTool <file.behavior> [more files...]");
            System.exit(1);
        }
        for (String arg : args) {
            Path file = Path.of(arg);
            Result result = repair(file);
            if (result.changed) {
                System.out.println(file + ": removed " + result.nullArrayEntriesRemoved + " phantom null entr"
                        + (result.nullArrayEntriesRemoved == 1 ? "y" : "ies") + ", backup saved alongside it.");
            } else if (!result.unfixableIssues.isEmpty()) {
                System.out.println(file + ": NOT repaired, needs manual fixing - " + result.unfixableIssues);
            } else {
                System.out.println(file + ": nothing to repair.");
            }
        }
    }

    private static JsonElement stripPhantomNulls(JsonElement element, List<String> unfixable, int[] removedCount) {
        if (element.isJsonArray()) {
            JsonArray source = element.getAsJsonArray();
            JsonArray cleaned = new JsonArray();
            for (JsonElement child : source) {
                if (child.isJsonNull()) {
                    removedCount[0]++;
                } else {
                    cleaned.add(stripPhantomNulls(child, unfixable, removedCount));
                }
            }
            return cleaned;
        } else if (element.isJsonObject()) {
            JsonObject source = element.getAsJsonObject();
            JsonObject cleaned = new JsonObject();
            for (Map.Entry<String, JsonElement> entry : source.entrySet()) {
                JsonElement value = entry.getValue();
                if ("child".equals(entry.getKey()) && value.isJsonNull()) {
                    // A decorator missing its one required child - there's nothing to safely infer here, unlike
                    // an array's phantom trailing-comma slot. Leave it as-is and flag it instead.
                    unfixable.add("decorator has a null/missing 'child' - needs a real child added by hand");
                    cleaned.add(entry.getKey(), value);
                } else {
                    cleaned.add(entry.getKey(), stripPhantomNulls(value, unfixable, removedCount));
                }
            }
            return cleaned;
        }
        return element;
    }
}
