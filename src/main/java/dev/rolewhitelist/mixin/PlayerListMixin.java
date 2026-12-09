package dev.rolewhitelist.mixin;

import com.mojang.authlib.GameProfile;
import dev.rolewhitelist.RoleWhitelist;
import net.minecraft.network.chat.Component;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.net.SocketAddress;

@Mixin(PlayerList.class)
public abstract class PlayerListMixin {
    /** Runs when a player tries to join. If they aren't whitelisted, turn them away with a link code. */
    @Inject(method = "canPlayerLogin", at = @At("HEAD"), cancellable = true)
    private void rolewhitelist$issueCode(SocketAddress address, GameProfile profile,
                                         CallbackInfoReturnable<Component> cir) {
        try {
            Component message = RoleWhitelist.checkLogin((PlayerList) (Object) this, profile);
            if (message != null) {
                cir.setReturnValue(message);
            }
        } catch (Throwable t) {
            RoleWhitelist.LOGGER.warn("[RoleWhitelist] Could not issue a link code: {}", t.toString());
        }
    }
}
