package dev.rolewhitelist;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

/** Remembers which Discord user is linked to which Minecraft account. */
final class LinkStore {
    static final class Link {
        String uuid;
        String name;

        Link(String uuid, String name) {
            this.uuid = uuid;
            this.name = name;
        }
    }

    private static final Type MAP_TYPE = new TypeToken<LinkedHashMap<String, Link>>() {}.getType();

    private final Path file;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final Map<String, Link> links = new LinkedHashMap<>();

    LinkStore(Path file) {
        this.file = file;
        load();
    }

    private synchronized void load() {
        if (!Files.exists(file)) {
            return;
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Map<String, Link> loaded = gson.fromJson(reader, MAP_TYPE);
            if (loaded != null) {
                links.putAll(loaded);
            }
        } catch (Exception e) {
            RoleWhitelist.LOGGER.error("[RoleWhitelist] Could not read {}: {}", file, e.toString());
        }
    }

    private synchronized void save() {
        try {
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (Writer writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                gson.toJson(links, MAP_TYPE, writer);
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            RoleWhitelist.LOGGER.error("[RoleWhitelist] Could not save {}: {}", file, e.toString());
        }
    }

    synchronized Link get(String discordId) {
        return links.get(discordId);
    }

    synchronized Map.Entry<String, Link> findByUuid(String uuid) {
        for (Map.Entry<String, Link> e : links.entrySet()) {
            if (e.getValue().uuid.equals(uuid)) {
                return Map.entry(e.getKey(), e.getValue());
            }
        }
        return null;
    }

    synchronized void put(String discordId, Link link) {
        links.put(discordId, link);
        save();
    }

    synchronized Link remove(String discordId) {
        Link removed = links.remove(discordId);
        if (removed != null) {
            save();
        }
        return removed;
    }

    synchronized java.util.List<String> discordIds() {
        return new java.util.ArrayList<>(links.keySet());
    }
}
