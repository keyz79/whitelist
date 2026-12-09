package dev.rolewhitelist;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.UserWhiteList;
import net.minecraft.server.players.UserWhiteListEntry;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Does the actual whitelisting. Called from Discord threads; touches the server only on the server thread. */
final class WhitelistService implements DiscordBot.Handler {
    private static final Logger LOGGER = RoleWhitelist.LOGGER;
    private static final Pattern USERNAME = Pattern.compile("^[A-Za-z0-9_]{3,16}$");
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private final MinecraftServer server;
    private final LinkStore store;

    WhitelistService(MinecraftServer server, LinkStore store) {
        this.server = server;
        this.store = store;
    }

    @Override
    public String link(String discordId, String username) {
        if (!USERNAME.matcher(username).matches()) {
            return "That doesn't look like a valid Minecraft username (3-16 letters, numbers or underscores).";
        }

        GameProfile profile;
        try {
            profile = lookup(username);
        } catch (Exception e) {
            LOGGER.warn("[RoleWhitelist] Username lookup failed: {}", e.toString());
            return "I couldn't reach Mojang to look that name up. Try again in a minute.";
        }
        if (profile == null) {
            return "No Minecraft account named **" + username + "** exists.";
        }

        String uuid = profile.getId().toString();
        var owner = store.findByUuid(uuid);
        if (owner != null && !owner.getKey().equals(discordId)) {
            return "That Minecraft account is already linked to another Discord user.";
        }

        LinkStore.Link previous = store.get(discordId);
        try {
            onServer(() -> {
                if (previous != null && !previous.uuid.equals(uuid)) {
                    removeFromWhitelist(UUID.fromString(previous.uuid), previous.name,
                            "Your whitelist entry was replaced by a new link.");
                }
                addToWhitelist(profile);
            });
        } catch (Exception e) {
            LOGGER.error("[RoleWhitelist] Could not update the whitelist: {}", e.toString());
            return "The server couldn't update the whitelist right now. Try again shortly.";
        }

        store.put(discordId, new LinkStore.Link(uuid, profile.getName()));
        LOGGER.info("[RoleWhitelist] Linked Discord user {} to {} ({})", discordId, profile.getName(), uuid);
        return "Done! **" + profile.getName() + "** is now whitelisted.";
    }

    @Override
    public String unlink(String discordId) {
        LinkStore.Link link = store.remove(discordId);
        if (link == null) {
            return "You don't have a linked Minecraft account.";
        }
        try {
            onServer(() -> removeFromWhitelist(UUID.fromString(link.uuid), link.name,
                    "You were removed from the whitelist."));
        } catch (Exception e) {
            LOGGER.error("[RoleWhitelist] Could not update the whitelist: {}", e.toString());
        }
        LOGGER.info("[RoleWhitelist] Discord user {} unlinked {}", discordId, link.name);
        return "Unlinked **" + link.name + "** and removed it from the whitelist.";
    }

    @Override
    public void roleLost(String discordId) {
        LinkStore.Link link = store.remove(discordId);
        if (link == null) {
            return;
        }
        try {
            onServer(() -> removeFromWhitelist(UUID.fromString(link.uuid), link.name,
                    "You no longer have the role required to play on this server."));
        } catch (Exception e) {
            LOGGER.error("[RoleWhitelist] Could not update the whitelist: {}", e.toString());
        }
        LOGGER.info("[RoleWhitelist] Discord user {} lost the role; removed {} from the whitelist", discordId, link.name);
    }

    @Override
    public Collection<String> linkedUsers() {
        return store.discordIds();
    }

    // ---- helpers ----

    private void onServer(Runnable task) throws Exception {
        CompletableFuture.runAsync(task, server).get(15, TimeUnit.SECONDS);
    }

    private void addToWhitelist(GameProfile profile) {
        UserWhiteList whitelist = server.getPlayerList().getWhiteList();
        if (!whitelist.isWhiteList(profile)) {
            whitelist.add(new UserWhiteListEntry(profile));
        }
    }

    private void removeFromWhitelist(UUID uuid, String name, String kickMessage) {
        server.getPlayerList().getWhiteList().remove(new GameProfile(uuid, name));
        if (Config.KICK_ON_REMOVAL.get() && server.getPlayerList().isUsingWhitelist()) {
            ServerPlayer player = server.getPlayerList().getPlayer(uuid);
            if (player != null) {
                player.connection.disconnect(Component.literal(kickMessage));
            }
        }
    }

    private GameProfile lookup(String username) throws IOException, InterruptedException {
        if (!server.usesAuthentication()) {
            // Offline-mode server: vanilla derives the UUID from the name.
            UUID id = UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
            return new GameProfile(id, username);
        }

        HttpRequest request = HttpRequest
                .newBuilder(URI.create("https://api.mojang.com/users/profiles/minecraft/" + username))
                .timeout(Duration.ofSeconds(8))
                .GET()
                .build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        int status = response.statusCode();
        if (status == 404 || status == 204) {
            return null;
        }
        if (status != 200) {
            throw new IOException("Mojang API returned HTTP " + status);
        }

        JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
        String rawId = json.get("id").getAsString();
        String name = json.get("name").getAsString();
        UUID id = UUID.fromString(rawId.replaceFirst(
                "(\\p{XDigit}{8})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}+)", "$1-$2-$3-$4-$5"));
        return new GameProfile(id, name);
    }
}
