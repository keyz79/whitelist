package dev.rolewhitelist;

import com.mojang.authlib.GameProfile;
import com.mojang.logging.LogUtils;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.players.PlayerList;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import org.slf4j.Logger;

@Mod(RoleWhitelist.MODID)
public class RoleWhitelist {
    public static final String MODID = "rolewhitelist";
    public static final Logger LOGGER = LogUtils.getLogger();

    private static volatile WhitelistService activeService;

    private DiscordBot bot;

    public RoleWhitelist(IEventBus modBus, ModContainer container) {
        container.registerConfig(ModConfig.Type.COMMON, Config.SPEC);
        NeoForge.EVENT_BUS.addListener(this::onServerStarted);
        NeoForge.EVENT_BUS.addListener(this::onServerStopping);
    }

    /**
     * Called by the login mixin when a player tries to join. Returns a disconnect message containing a
     * link code if the player is not whitelisted, or null to let the normal login checks carry on.
     */
    public static Component checkLogin(PlayerList players, GameProfile profile) {
        WhitelistService service = activeService;
        if (service == null) {
            return null;
        }
        if (players.isWhiteListed(profile)) {
            return null; // already allowed (whitelisted, op, or the whitelist is off)
        }
        return service.loginMessage(profile);
    }

    private void onServerStarted(ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        if (!server.isDedicatedServer()) {
            return;
        }

        String token = Config.BOT_TOKEN.get().trim();
        String guild = Config.GUILD_ID.get().trim();
        String role = Config.ROLE_ID.get().trim();
        if (token.isEmpty() || guild.isEmpty() || role.isEmpty()) {
            LOGGER.warn("[RoleWhitelist] Set botToken, guildId and roleId in config/rolewhitelist-common.toml and restart. Discord linking is disabled.");
            return;
        }

        if (!server.getPlayerList().isUsingWhitelist()) {
            LOGGER.warn("[RoleWhitelist] The server whitelist is OFF. Set white-list=true in server.properties (or run /whitelist on) or players will not be asked to link.");
        }

        LinkStore store = new LinkStore(FMLPaths.CONFIGDIR.get().resolve("rolewhitelist-links.json"));
        WhitelistService service = new WhitelistService(server, store);
        bot = new DiscordBot(token, guild, role, Config.SYNC_MINUTES.get(), service);
        bot.start();
        activeService = service;
    }

    private void onServerStopping(ServerStoppingEvent event) {
        activeService = null;
        if (bot != null) {
            bot.stop();
            bot = null;
        }
    }
}
