package dev.rolewhitelist;

import net.neoforged.neoforge.common.ModConfigSpec;

public final class Config {
    private static final ModConfigSpec.Builder B = new ModConfigSpec.Builder();

    public static final ModConfigSpec.ConfigValue<String> BOT_TOKEN = B
            .comment("Discord bot token. Keep this private.")
            .define("botToken", "");

    public static final ModConfigSpec.ConfigValue<String> GUILD_ID = B
            .comment("ID of your Discord server (turn on Developer Mode in Discord, right-click the server, Copy Server ID).")
            .define("guildId", "");

    public static final ModConfigSpec.ConfigValue<String> ROLE_ID = B
            .comment("ID of the role that grants whitelist access (Server Settings > Roles > right-click the role > Copy Role ID).")
            .define("roleId", "");

    public static final ModConfigSpec.IntValue SYNC_MINUTES = B
            .comment("How often (in minutes) to check that linked members still have the role.")
            .defineInRange("syncIntervalMinutes", 10, 1, 1440);

    public static final ModConfigSpec.IntValue CODE_MINUTES = B
            .comment("How long (in minutes) a link code stays valid.")
            .defineInRange("codeExpiryMinutes", 10, 1, 60);

    public static final ModConfigSpec.BooleanValue KICK_ON_REMOVAL = B
            .comment("Kick a player who is online when they lose whitelist access.")
            .define("kickOnRemoval", true);

    public static final ModConfigSpec SPEC = B.build();

    private Config() {}
}
