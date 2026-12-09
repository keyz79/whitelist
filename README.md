# Role Whitelist (NeoForge 1.21.1, server-side only)

Players run `/link <minecraft username>` in Discord. If they have your chosen role, they are
added to the server whitelist. If they lose the role (or leave the Discord server) they are
removed, and kicked if online. No DMs, no extra features, no client install.

## Build
Easiest: push this repo to GitHub. The included workflow (`.github/workflows/build.yml`) builds the jar
automatically; download it from the run's Artifacts. No local setup needed.

Locally you need JDK 21.

    ./gradlew build

If there is no `gradlew` yet, install Gradle 8.10+ once and run `gradle wrapper`, then the command above.
The jar is `build/libs/rolewhitelist-1.0.0.jar`.
If Gradle can't find plugin `net.neoforged.moddev` 2.0.78, use the version from the official NeoForge 1.21.1 MDK.

## Discord setup
1. https://discord.com/developers/applications -> New Application -> Bot -> Reset Token, copy it.
   No privileged intents are needed.
2. OAuth2 -> URL Generator -> scopes `bot` and `applications.commands`, no permissions -> open the URL and add the bot to your server.
3. In Discord, turn on Developer Mode (User Settings -> Advanced). Right-click your server -> Copy Server ID.
   Server Settings -> Roles -> right-click the role -> Copy Role ID.

## Server setup
1. Remove the AutoWhitelist jar from `mods/`. Put `rolewhitelist-1.0.0.jar` in `mods/`.
2. Make sure `white-list=true` is set in `server.properties`.
3. Start the server once, stop it, and fill in `config/rolewhitelist-common.toml`
   (`botToken`, `guildId`, `roleId`). Start again.

## Notes
- Links are saved in `config/rolewhitelist-links.json`.
- Players you whitelisted by hand are left alone unless they later use `/link` and `/unlink`.
- Role changes are checked every `syncIntervalMinutes` (default 10).
- The mod does not prove a person owns the Minecraft name they link, so anyone with the role can
  whitelist any real username. Fine for a community you trust; not for a public server.
- Online-mode servers look names up with Mojang; offline-mode servers derive the UUID from the name.
