package dev.rolewhitelist;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * A tiny Discord bot with no external libraries. It listens for /link and /unlink slash commands over
 * the Discord gateway, answers them privately in the channel (no DMs), and periodically checks that
 * linked members still have the role.
 */
final class DiscordBot {
    interface Handler {
        String link(String discordId, String username);

        String unlink(String discordId);

        Collection<String> linkedUsers();

        void roleLost(String discordId);
    }

    private static final Logger LOGGER = RoleWhitelist.LOGGER;
    private static final String API = "https://discord.com/api/v10";
    private static final String GATEWAY = "wss://gateway.discord.gg/?v=10&encoding=json";
    private static final int FLAG_EPHEMERAL = 64;

    private final HttpClient http = HttpClient.newHttpClient();
    private final String token;
    private final String guildId;
    private final String roleId;
    private final int syncMinutes;
    private final Handler handler;
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(4, r -> {
        Thread t = new Thread(r, "RoleWhitelist-Discord");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean running;
    private volatile String appId;
    private volatile WebSocket ws;
    private volatile int gen;
    private volatile Integer lastSeq;
    private volatile boolean acked = true;
    private ScheduledFuture<?> heartbeat;
    private CompletableFuture<WebSocket> sendChain = CompletableFuture.completedFuture(null);

    DiscordBot(String token, String guildId, String roleId, int syncMinutes, Handler handler) {
        this.token = token;
        this.guildId = guildId;
        this.roleId = roleId;
        this.syncMinutes = syncMinutes;
        this.handler = handler;
    }

    // ---- lifecycle ----

    void start() {
        running = true;
        scheduler.execute(() -> {
            try {
                JsonObject me = JsonParser.parseString(call("GET", "/users/@me", null, true).body()).getAsJsonObject();
                appId = me.get("id").getAsString();
                registerCommands();
                connect();
                scheduler.scheduleWithFixedDelay(this::syncRoles, 60, Math.max(60L, syncMinutes * 60L), TimeUnit.SECONDS);
            } catch (Exception e) {
                LOGGER.error("[RoleWhitelist] Could not start the Discord bot. Check botToken and guildId, and make sure the bot was invited to your server with the 'bot' and 'applications.commands' scopes: {}", e.toString());
            }
        });
    }

    synchronized void stop() {
        running = false;
        gen++;
        cancelHeartbeat();
        WebSocket w = ws;
        ws = null;
        if (w != null) {
            w.abort();
        }
        scheduler.shutdownNow();
    }

    // ---- REST ----

    private HttpResponse<String> raw(String method, String path, JsonElement body, boolean auth)
            throws IOException, InterruptedException {
        for (int attempt = 0; ; attempt++) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(API + path))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", "DiscordBot (rolewhitelist, 1.0.0)");
            if (auth) {
                b.header("Authorization", "Bot " + token);
            }
            if (body != null) {
                b.header("Content-Type", "application/json");
                b.method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
            } else {
                b.method(method, HttpRequest.BodyPublishers.noBody());
            }
            HttpResponse<String> res = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 429 && attempt < 2) {
                double wait = 1.0;
                try {
                    wait = JsonParser.parseString(res.body()).getAsJsonObject().get("retry_after").getAsDouble();
                } catch (Exception ignored) {
                    // use the default wait
                }
                Thread.sleep((long) (Math.min(wait, 10.0) * 1000) + 100);
                continue;
            }
            return res;
        }
    }

    private HttpResponse<String> call(String method, String path, JsonElement body, boolean auth)
            throws IOException, InterruptedException {
        HttpResponse<String> res = raw(method, path, body, auth);
        if (res.statusCode() >= 300) {
            throw new IOException("Discord returned HTTP " + res.statusCode() + " for " + method + " " + path + ": " + res.body());
        }
        return res;
    }

    private void registerCommands() throws IOException, InterruptedException {
        JsonObject usernameOption = new JsonObject();
        usernameOption.addProperty("type", 3);
        usernameOption.addProperty("name", "username");
        usernameOption.addProperty("description", "Your Minecraft username");
        usernameOption.addProperty("required", true);
        JsonArray options = new JsonArray();
        options.add(usernameOption);

        JsonObject link = new JsonObject();
        link.addProperty("name", "link");
        link.addProperty("type", 1);
        link.addProperty("description", "Link your Minecraft account and get whitelisted");
        link.add("options", options);

        JsonObject unlink = new JsonObject();
        unlink.addProperty("name", "unlink");
        unlink.addProperty("type", 1);
        unlink.addProperty("description", "Unlink your Minecraft account and leave the whitelist");

        JsonArray commands = new JsonArray();
        commands.add(link);
        commands.add(unlink);
        call("PUT", "/applications/" + appId + "/guilds/" + guildId + "/commands", commands, true);
    }

    // ---- gateway ----

    private synchronized void connect() {
        if (!running) {
            return;
        }
        final int myGen = ++gen;
        lastSeq = null;
        http.newWebSocketBuilder()
                .buildAsync(URI.create(GATEWAY), new GatewayListener(myGen))
                .whenComplete((w, err) -> {
                    if (err != null) {
                        LOGGER.warn("[RoleWhitelist] Could not connect to Discord: {}", err.toString());
                        scheduleReconnect(myGen);
                    }
                });
    }

    private synchronized void scheduleReconnect(int fromGen) {
        if (!running || fromGen != gen) {
            return;
        }
        gen++;
        cancelHeartbeat();
        WebSocket w = ws;
        ws = null;
        if (w != null) {
            w.abort();
        }
        scheduler.schedule(this::connect, 5, TimeUnit.SECONDS);
    }

    private void cancelHeartbeat() {
        if (heartbeat != null) {
            heartbeat.cancel(false);
            heartbeat = null;
        }
    }

    private synchronized void send(JsonObject payload) {
        WebSocket w = ws;
        if (w == null) {
            return;
        }
        String text = payload.toString();
        sendChain = sendChain.handle((r, t) -> (Void) null).thenCompose(v -> w.sendText(text, true));
    }

    private synchronized void onHello(long intervalMs) {
        cancelHeartbeat();
        acked = true;
        heartbeat = scheduler.scheduleAtFixedRate(this::heartbeatTick,
                (long) (intervalMs * Math.random()), intervalMs, TimeUnit.MILLISECONDS);
        identify();
    }

    private void heartbeatTick() {
        try {
            if (!acked) {
                LOGGER.warn("[RoleWhitelist] Discord did not acknowledge the heartbeat; reconnecting.");
                scheduleReconnect(gen);
                return;
            }
            acked = false;
            sendHeartbeat();
        } catch (Exception e) {
            LOGGER.warn("[RoleWhitelist] Heartbeat failed: {}", e.toString());
        }
    }

    private void sendHeartbeat() {
        JsonObject p = new JsonObject();
        p.addProperty("op", 1);
        Integer seq = lastSeq;
        p.add("d", seq == null ? JsonNull.INSTANCE : new JsonPrimitive(seq));
        send(p);
    }

    private void identify() {
        JsonObject props = new JsonObject();
        props.addProperty("os", "linux");
        props.addProperty("browser", "rolewhitelist");
        props.addProperty("device", "rolewhitelist");

        JsonObject d = new JsonObject();
        d.addProperty("token", token);
        d.addProperty("intents", 0);
        d.add("properties", props);

        JsonObject p = new JsonObject();
        p.addProperty("op", 2);
        p.add("d", d);
        send(p);
    }

    private void handleMessage(String text) {
        JsonObject msg = JsonParser.parseString(text).getAsJsonObject();
        if (msg.has("s") && !msg.get("s").isJsonNull()) {
            lastSeq = msg.get("s").getAsInt();
        }
        int op = msg.get("op").getAsInt();
        switch (op) {
            case 10 -> onHello(msg.getAsJsonObject("d").get("heartbeat_interval").getAsLong());
            case 11 -> acked = true;
            case 1 -> sendHeartbeat();
            case 7, 9 -> scheduleReconnect(gen);
            case 0 -> {
                String t = msg.has("t") && !msg.get("t").isJsonNull() ? msg.get("t").getAsString() : "";
                if (t.equals("INTERACTION_CREATE")) {
                    JsonObject d = msg.getAsJsonObject("d");
                    scheduler.execute(() -> onInteraction(d));
                } else if (t.equals("READY")) {
                    LOGGER.info("[RoleWhitelist] Discord bot connected.");
                }
            }
            default -> {
            }
        }
    }

    private final class GatewayListener implements WebSocket.Listener {
        private final int myGen;
        private final StringBuilder buffer = new StringBuilder();

        GatewayListener(int myGen) {
            this.myGen = myGen;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            synchronized (DiscordBot.this) {
                if (myGen == gen) {
                    ws = webSocket;
                }
            }
            webSocket.request(1);
        }

        @Override
        public java.util.concurrent.CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                String text = buffer.toString();
                buffer.setLength(0);
                if (myGen == gen) {
                    try {
                        handleMessage(text);
                    } catch (Exception e) {
                        LOGGER.warn("[RoleWhitelist] Error handling Discord message: {}", e.toString());
                    }
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public java.util.concurrent.CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            LOGGER.warn("[RoleWhitelist] Discord connection closed ({} {}).", statusCode, reason);
            if (statusCode == 4004 || statusCode == 4013 || statusCode == 4014) {
                LOGGER.error("[RoleWhitelist] Discord rejected the bot (code {}). Check botToken. Linking is disabled until restart.", statusCode);
                stop();
                return null;
            }
            scheduleReconnect(myGen);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            LOGGER.warn("[RoleWhitelist] Discord connection error: {}", error.toString());
            scheduleReconnect(myGen);
        }
    }

    // ---- slash commands ----

    private void onInteraction(JsonObject d) {
        try {
            if (d.get("type").getAsInt() != 2) {
                return;
            }
            if (!d.has("guild_id") || !guildId.equals(d.get("guild_id").getAsString()) || !d.has("member")) {
                return;
            }

            String interactionId = d.get("id").getAsString();
            String interactionToken = d.get("token").getAsString();
            JsonObject member = d.getAsJsonObject("member");
            String userId = member.getAsJsonObject("user").get("id").getAsString();

            boolean hasRole = false;
            for (JsonElement r : member.getAsJsonArray("roles")) {
                if (roleId.equals(r.getAsString())) {
                    hasRole = true;
                    break;
                }
            }

            JsonObject data = d.getAsJsonObject("data");
            String command = data.get("name").getAsString();

            // Tell Discord we're working on it; the reply is only visible to the person who ran the command.
            JsonObject callback = new JsonObject();
            callback.addProperty("type", 5);
            JsonObject callbackData = new JsonObject();
            callbackData.addProperty("flags", FLAG_EPHEMERAL);
            callback.add("data", callbackData);
            HttpResponse<String> ack = raw("POST", "/interactions/" + interactionId + "/" + interactionToken + "/callback", callback, false);
            if (ack.statusCode() >= 300) {
                LOGGER.warn("[RoleWhitelist] Discord rejected the interaction callback: HTTP {} {}", ack.statusCode(), ack.body());
                return;
            }

            String reply;
            try {
                if (command.equals("link")) {
                    if (!hasRole) {
                        reply = "You need the required role to be whitelisted.";
                    } else {
                        String username = optionValue(data, "username");
                        reply = username == null
                                ? "Please give your Minecraft username."
                                : handler.link(userId, username.trim());
                    }
                } else if (command.equals("unlink")) {
                    reply = handler.unlink(userId);
                } else {
                    reply = "Unknown command.";
                }
            } catch (Exception e) {
                LOGGER.error("[RoleWhitelist] Command failed: {}", e.toString());
                reply = "Something went wrong. Please tell a server admin.";
            }

            JsonObject edit = new JsonObject();
            edit.addProperty("content", reply);
            raw("PATCH", "/webhooks/" + appId + "/" + interactionToken + "/messages/@original", edit, false);
        } catch (Exception e) {
            LOGGER.error("[RoleWhitelist] Could not handle interaction: {}", e.toString());
        }
    }

    private static String optionValue(JsonObject data, String name) {
        if (!data.has("options")) {
            return null;
        }
        for (JsonElement e : data.getAsJsonArray("options")) {
            JsonObject o = e.getAsJsonObject();
            if (name.equals(o.get("name").getAsString())) {
                return o.get("value").getAsString();
            }
        }
        return null;
    }

    // ---- periodic role check ----

    private void syncRoles() {
        try {
            for (String discordId : new ArrayList<>(handler.linkedUsers())) {
                if (!running) {
                    return;
                }
                HttpResponse<String> res = raw("GET", "/guilds/" + guildId + "/members/" + discordId, null, true);
                boolean lost;
                if (res.statusCode() == 404) {
                    lost = true; // no longer in the server
                } else if (res.statusCode() == 200) {
                    lost = true;
                    JsonArray roles = JsonParser.parseString(res.body()).getAsJsonObject().getAsJsonArray("roles");
                    for (JsonElement r : roles) {
                        if (roleId.equals(r.getAsString())) {
                            lost = false;
                            break;
                        }
                    }
                } else {
                    LOGGER.warn("[RoleWhitelist] Role check for {} failed with HTTP {}; leaving them whitelisted.", discordId, res.statusCode());
                    continue;
                }
                if (lost) {
                    handler.roleLost(discordId);
                }
                Thread.sleep(200);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOGGER.warn("[RoleWhitelist] Role check failed: {}", e.toString());
        }
    }
}
