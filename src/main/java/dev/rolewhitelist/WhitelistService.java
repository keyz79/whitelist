package dev.rolewhitelist;

import com.mojang.authlib.GameProfile;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.UserWhiteList;
import net.minecraft.server.players.UserWhiteListEntry;
import org.slf4j.Logger;

import java.security.SecureRandom;
import java.util.Collection;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Hands out link codes to players who try to join, and whitelists them when the code is used in Discord.
 * Called from Discord threads; touches the server only on the server thread.
 */
final class WhitelistService implements DiscordBot.Handler {
    private static final Logger LOGGER = RoleWhitelist.LOGGER;
    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    private record Pending(UUID uuid, String name, long expiresAt) {}

    private final MinecraftServer server;
    private final LinkStore store;
    private final Map<String, Pending> pending = new HashMap<>();

    WhitelistService(MinecraftServer server, LinkStore store) {
        this.server = server;
        this.store = store;
    }

    // ---- login side (server thread) ----

    Component loginMessage(GameProfile profile) {
        String code = codeFor(profile);
        int minutes = Config.CODE_MINUTES.get();
        return Component.literal("You are not whitelisted yet.\n\nYour link code: ")
                .append(Component.literal(code).withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD))
                .append(Component.literal("\n\nIn the Discord server, type /link and enter this code.\n"
                        + "The code expires in " + minutes + " minutes."));
    }

    private synchronized String codeFor(GameProfile profile) {
        long now = System.currentTimeMillis();
        pending.values().removeIf(p -> p.expiresAt() < now);

        for (Map.Entry<String, Pending> e : pending.entrySet()) {
            if (e.getValue().uuid().equals(profile.getId())) {
                return e.getKey(); // same player trying again: show the same code
            }
        }

        String code;
        do {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
            }
            code = sb.toString();
        } while (pending.containsKey(code));

        long expires = now + Config.CODE_MINUTES.get() * 60_000L;
        pending.put(code, new Pending(profile.getId(), profile.getName(), expires));
        return code;
    }

    // ---- Discord side ----

    @Override
    public String link(String discordId, String rawCode) {
        String code = rawCode.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");

        Pending found;
        synchronized (this) {
            long now = System.currentTimeMillis();
            pending.values().removeIf(p -> p.expiresAt() < now);
            found = pending.get(code);
        }
        if (found == null) {
            return "That code isn't valid or has expired. Try joining the server again to get a new one.";
        }
        final Pending request = found;

        String uuid = request.uuid().toString();
        var owner = store.findByUuid(uuid);
        if (owner != null && !owner.getKey().equals(discordId)) {
            return "That Minecraft account is already linked to another Discord user.";
        }

        GameProfile profile = new GameProfile(request.uuid(), request.name());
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

        store.put(discordId, new LinkStore.Link(uuid, request.name()));
        synchronized (this) {
            pending.remove(code);
        }
        LOGGER.info("[RoleWhitelist] Linked Discord user {} to {} ({})", discordId, request.name(), uuid);
        return "Done! **" + request.name() + "** is now whitelisted. You can join the server now.";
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
        whitelist.add(new UserWhiteListEntry(profile));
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
}
