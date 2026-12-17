package dungeoncore.command;

import java.sql.SQLException;
import java.util.List;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import dungeoncore.DungeonCoreMain;
import dungeoncore.db.Instance;
import dungeoncore.db.InstanceRepository;

/** 器の動作確認用コマンド。実運用の入場導線（アイテム消費）は別プラグインが持つ。 */
public final class DungeonCommand implements CommandExecutor {

    private final DungeonCoreMain plugin;
    private final InstanceRepository repo;

    public DungeonCommand(DungeonCoreMain plugin, InstanceRepository repo) {
        this.plugin = plugin;
        this.repo = repo;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length > 0 ? args[0].toLowerCase() : "status";

        switch (sub) {
            case "enter":
                return enter(sender, args);
            case "leave":
                return leave(sender);
            case "status":
                return status(sender);
            case "reclaim":
                return reclaim(sender);
            default:
                sender.sendMessage("/dungeon <enter|leave|status|reclaim>");
                return true;
        }
    }

    private boolean enter(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("プレイヤーから実行してください。");
            return true;
        }
        if (plugin.getHubService() == null) {
            sender.sendMessage("このサーバーは入口ではありません（role: hub のサーバーで実行してください）。");
            return true;
        }
        String type = args.length > 1 ? args[1] : plugin.getDungeonType();
        plugin.getHubService().enter(player, type);
        return true;
    }

    private boolean leave(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("プレイヤーから実行してください。");
            return true;
        }
        String partyId = plugin.getPartyResolver().partyIdOf(player);
        plugin.async(() -> {
            try {
                Instance inst = repo.findByParty(partyId);
                if (inst == null) {
                    plugin.sync(() -> player.sendMessage("ダンジョンに入っていません。"));
                    return;
                }
                // 先に枠を解放しておく。転送より後に解放すると、戻った直後の再入場が
                // 「まだ running」に弾かれる。ワールドの撤収は node の定期処理が拾う。
                repo.markCleanup(inst.id);
            } catch (SQLException e) {
                plugin.getLogger().warning("退出処理に失敗しました: " + e.getMessage());
            }
            plugin.sync(() -> {
                player.sendMessage("ダンジョンから戻ります...");
                plugin.getTransfer().connect(player, plugin.getHubServerName());
            });
        });
        return true;
    }

    private boolean status(CommandSender sender) {
        if (!sender.hasPermission("dungeoncore.admin") && !sender.isOp()) {
            sender.sendMessage("権限がありません。");
            return true;
        }
        plugin.async(() -> {
            try {
                String node = plugin.getNodeName();
                List<Instance> list = node == null ? List.of() : repo.listByNode(node);
                plugin.sync(() -> {
                    sender.sendMessage("role=" + plugin.getRole() + " node=" + node);
                    if (list.isEmpty()) {
                        sender.sendMessage("この台の枠はありません。");
                    }
                    for (Instance i : list) {
                        sender.sendMessage("  " + i);
                    }
                });
            } catch (SQLException e) {
                plugin.sync(() -> sender.sendMessage("台帳を読めませんでした: " + e.getMessage()));
            }
        });
        return true;
    }

    private boolean reclaim(CommandSender sender) {
        if (!sender.hasPermission("dungeoncore.admin") && !sender.isOp()) {
            sender.sendMessage("権限がありません。");
            return true;
        }
        if (plugin.getHubService() == null) {
            sender.sendMessage("回収は入口（role: hub）で実行してください。");
            return true;
        }
        plugin.getHubService().reclaimStale();
        sender.sendMessage("応答の無い枠の回収を実行しました。ログを確認してください。");
        return true;
    }
}
