package dungeoncore.net;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/** Velocity へ「このプレイヤーをこのサーバーへ送れ」と頼む。 */
public final class ProxyTransfer {

    /**
     * BungeeCord 互換チャンネル。
     * Velocity 側で bungee-plugin-message-channel = true になっている必要がある
     * （本番の velocity.toml では有効になっているのを確認済み）。
     */
    public static final String CHANNEL = "BungeeCord";

    private final Plugin plugin;

    public ProxyTransfer(Plugin plugin) {
        this.plugin = plugin;
    }

    /**
     * プレイヤーを別のサーバーへ送る。
     *
     * serverName は velocity.toml の [servers] のキーと一致していること。
     * 存在しない名前を送ると Velocity は黙って無視するので、失敗が表に出ない。
     */
    public void connect(Player player, String serverName) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeUTF("Connect");
            out.writeUTF(serverName);
        } catch (IOException e) {
            // ByteArrayOutputStream 相手なので実際には起きない
            plugin.getLogger().warning("転送メッセージの組み立てに失敗しました: " + e.getMessage());
            return;
        }
        player.sendPluginMessage(plugin, CHANNEL, buf.toByteArray());
    }
}
