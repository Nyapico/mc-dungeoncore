package dungeoncore.hub;

import java.sql.SQLException;

import org.bukkit.entity.Player;

import dungeoncore.DungeonCoreMain;
import dungeoncore.db.Instance;
import dungeoncore.db.InstanceRepository;
import dungeoncore.net.ProxyTransfer;

/**
 * 入口側（dh）の振る舞い。
 *
 * 空き枠を 1 つ掴んで、その枠を持っている台へプレイヤーを送る。それだけ。
 * どの台に送るかは台帳が決めるので、hub は node の名前を設定に持たない。
 * 台を増やしたいときは dun6 を立てて velocity に足すだけで、hub 側は無変更で済む。
 */
public final class HubService {

    private final DungeonCoreMain plugin;
    private final InstanceRepository repo;
    private final ProxyTransfer transfer;
    private final int heartbeatTimeoutSeconds;

    public HubService(DungeonCoreMain plugin, InstanceRepository repo,
                      ProxyTransfer transfer, int heartbeatTimeoutSeconds) {
        this.plugin = plugin;
        this.repo = repo;
        this.transfer = transfer;
        this.heartbeatTimeoutSeconds = heartbeatTimeoutSeconds;
    }

    /**
     * 入場。
     *
     * ★ 入場アイテムの消費は、ここを呼ぶ前に呼び出し側で済ませておくこと。
     *   枠を掴んでからアイテムを消すと、消す前に落ちた場合に枠だけが残る。
     *   逆に、掴めなかったときはアイテムを返すこと。
     */
    public void enter(Player player, String dungeonType) {
        String partyId = plugin.getPartyResolver().partyIdOf(player);

        plugin.async(() -> {
            final Instance inst;
            try {
                inst = repo.claimFree(partyId, dungeonType);
            } catch (SQLException e) {
                plugin.getLogger().severe("枠の確保に失敗しました: " + e.getMessage());
                plugin.sync(() -> player.sendMessage("ダンジョンに接続できませんでした。時間をおいて試してください。"));
                return;
            }
            if (inst == null) {
                plugin.sync(() -> player.sendMessage("いま空いているダンジョンがありません。しばらくお待ちください。"));
                return;
            }
            plugin.sync(() -> {
                player.sendMessage("ダンジョンへ移動します...");
                transfer.connect(player, inst.node);
            });
        });
    }

    /**
     * 落ちた台の枠を台帳から掃除する。
     *
     * heartbeat が途切れた枠は、その台のワールドごと失われている。消さずに残すと
     * running のまま枠を占有し続け、やがて空きが尽きて誰も入れなくなる。
     */
    public void reclaimStale() {
        plugin.async(() -> {
            try {
                int removed = repo.reclaimStale(heartbeatTimeoutSeconds);
                if (removed > 0) {
                    plugin.getLogger().info("応答の無い枠を " + removed + " 件回収しました");
                }
            } catch (SQLException e) {
                plugin.getLogger().warning("枠の回収に失敗しました: " + e.getMessage());
            }
        });
    }
}
