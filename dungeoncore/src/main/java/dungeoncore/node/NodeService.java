package dungeoncore.node;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import dungeoncore.DungeonCoreMain;
import dungeoncore.db.Instance;
import dungeoncore.db.InstanceRepository;
import dungeoncore.event.DungeonBuildRequestEvent;
import dungeoncore.runlog.RunLog;
import dungeoncore.world.InstanceWorldManager;

/**
 * ダンジョン実行側（dun1〜dun5）の振る舞い。
 *
 * やることは 4 つだけ。
 *   - 起動時に前回の残骸を消す
 *   - 空きインスタンスを warm-standby の数だけ常に用意しておく
 *   - 着いたプレイヤーを、割り当てられたワールドへ落とす
 *   - 誰もいなくなったインスタンスを潰して、枠を作り直す
 */
public final class NodeService implements Listener {

    private final DungeonCoreMain plugin;
    private final InstanceRepository repo;
    private final InstanceWorldManager worlds;
    private final String nodeName;
    private final int warmStandby;
    private final int maxInstances;
    private final long emptyGraceMillis;
    /** 周回の記録。runlog.enabled が false なら null。 */
    private final RunLog runLog;

    /** ワールド名 → 枠 id。破棄のときに台帳から消す行を引くため。 */
    private final Map<String, Long> worldToInstance = new HashMap<>();
    /** ワールド名 → 無人になった時刻。転送のラグで一瞬 0 人になる隙を吸収する。 */
    private final Map<String, Long> emptySince = new HashMap<>();
    /** 生成中のワールドを二重に数えないためのカウンタ。 */
    private int building = 0;

    public NodeService(DungeonCoreMain plugin, InstanceRepository repo, InstanceWorldManager worlds,
                       String nodeName, int warmStandby, int maxInstances, int emptyGraceSeconds,
                       RunLog runLog) {
        this.plugin = plugin;
        this.repo = repo;
        this.worlds = worlds;
        this.nodeName = nodeName;
        this.warmStandby = warmStandby;
        this.maxInstances = maxInstances;
        this.emptyGraceMillis = emptyGraceSeconds * 1000L;
        this.runLog = runLog;
    }

    /**
     * 起動時の後片付け。
     *
     * 前回この台が落ちていた場合、台帳には running のままの行が、ディスクには
     * ワールドフォルダが残っている。どちらも中身は無効なので、両方消してから始める。
     */
    public void cleanStart() {
        int folders = worlds.deleteLeftovers();
        plugin.getLogger().info("前回のインスタンスフォルダを " + folders + " 件削除しました");

        plugin.async(() -> {
            try {
                int rows = repo.deleteAllForNode(nodeName);
                plugin.getLogger().info("台帳から " + nodeName + " の枠を " + rows + " 件削除しました");
            } catch (SQLException e) {
                plugin.getLogger().severe("起動時の台帳掃除に失敗しました: " + e.getMessage());
            }
        });
    }

    /**
     * 定期処理。台帳を 1 回だけ読んで、撤収と補充の両方をその結果で判断する。
     *
     * 状態の正は台帳にある。ワールドに人が居るかどうかだけで判断すると、
     * まだ誰にも渡していない空き枠まで「無人」とみなして潰し、補充と撤収が
     * 無限に往復する。
     */
    public void tick() {
        plugin.async(() -> {
            final List<Instance> rows;
            try {
                rows = repo.listByNode(nodeName);
            } catch (SQLException e) {
                plugin.getLogger().warning("枠の一覧を読めませんでした: " + e.getMessage());
                return;
            }
            plugin.sync(() -> {
                reconcile(rows);
                refill(rows);
            });
        });
    }

    /** 台帳に「この台は生きている」と示す。 */
    public void heartbeat() {
        plugin.async(() -> {
            try {
                repo.heartbeat(nodeName);
            } catch (SQLException e) {
                plugin.getLogger().warning("heartbeat に失敗しました: " + e.getMessage());
            }
        });
    }

    // --- 空き枠の補充 --------------------------------------------------------

    private void refill(List<Instance> rows) {
        int free = 0;
        for (Instance row : rows) {
            if (Instance.STATE_FREE.equals(row.state)) {
                free++;
            }
        }
        // building は生成を投げてから台帳に載るまでの間を埋めるためのもの。
        // これを数え忘れると、1 tick に何個も生成を投げて台が固まる。
        if (free + building >= warmStandby) {
            return;
        }
        if (rows.size() + building >= maxInstances) {
            return;
        }
        buildOne();
    }

    /** 空のワールドを 1 つだけ作る。メインスレッド。1 tick に 1 つを超えないこと。 */
    private void buildOne() {
        long seed = ThreadLocalRandom.current().nextLong();
        String worldName = InstanceWorldManager.newWorldName(nodeName, seed);
        if (Bukkit.getWorld(worldName) != null) {
            return; // seed がぶつかった。次の tick でやり直す
        }

        World world = worlds.create(worldName, seed);
        if (world == null) {
            plugin.getLogger().warning("ワールドを作れませんでした: " + worldName);
            return;
        }

        building++;
        String type = plugin.getDungeonType();
        DungeonBuildRequestEvent request = new DungeonBuildRequestEvent(world, seed, type);
        Bukkit.getPluginManager().callEvent(request);

        CompletableFuture<Boolean> completion = request.getCompletion();
        if (completion == null) {
            // 中身を作るプラグインが居ない。器だけの確認用に、落ちない足場だけ敷く。
            buildFallbackPlatform(world);
            building--;
            registerFree(world, type, seed);
            return;
        }

        completion.whenComplete((ok, err) -> plugin.sync(() -> {
            building--;
            if (err != null || !Boolean.TRUE.equals(ok)) {
                plugin.getLogger().warning("ダンジョンの組み立てに失敗しました。破棄します: " + worldName
                        + (err != null ? " (" + err.getMessage() + ")" : ""));
                worlds.destroy(world);
                return;
            }
            registerFree(world, type, seed);
        }));
    }

    private void registerFree(World world, String type, long seed) {
        plugin.async(() -> {
            try {
                long id = repo.insertFree(nodeName, world.getName(), type, seed);
                plugin.sync(() -> worldToInstance.put(world.getName(), id));
            } catch (SQLException e) {
                plugin.getLogger().severe("枠を登録できませんでした。ワールドを破棄します: " + e.getMessage());
                plugin.sync(() -> worlds.destroy(world));
            }
        });
    }

    /** 中身プラグインが居ないときの仮の足場。器の動作確認だけに使う。 */
    private void buildFallbackPlatform(World world) {
        for (int x = -4; x <= 4; x++) {
            for (int z = -4; z <= 4; z++) {
                world.getBlockAt(x, 64, z).setType(Material.STONE);
            }
        }
        world.setSpawnLocation(0, 65, 0);
    }

    // --- 撤収 ----------------------------------------------------------------

    /**
     * 台帳の状態に合わせてワールドを片付ける。状態ごとに扱いが違う。
     *
     *   free    まだ誰にも渡していない空き枠。触らない
     *   running 割り当て済み。無人のまま empty-grace を過ぎたら撤収する。
     *           転送の途中で切れて誰も来なかった枠も、同じ経路で回収される
     *   cleanup /dungeon leave で解放済み。すぐ撤収する
     */
    private void reconcile(List<Instance> rows) {
        long now = System.currentTimeMillis();
        for (Instance row : rows) {
            World world = Bukkit.getWorld(row.worldName);
            if (world == null) {
                // ワールドが無いのに行だけ残っている。撤収の途中で落ちた跡なので消す。
                dropRow(row.id, row.worldName);
                continue;
            }
            worldToInstance.put(row.worldName, row.id);

            if (Instance.STATE_FREE.equals(row.state)) {
                emptySince.remove(row.worldName);
                continue;
            }
            if (Instance.STATE_CLEANUP.equals(row.state)) {
                destroyInstance(world, row.id, RunLog.LEAVE);
                continue;
            }

            if (!world.getPlayers().isEmpty()) {
                emptySince.remove(row.worldName);
                continue;
            }
            Long since = emptySince.get(row.worldName);
            if (since == null) {
                emptySince.put(row.worldName, now);
                continue;
            }
            if (now - since >= emptyGraceMillis) {
                // 全員出て猶予が過ぎた。周回としては「抜けて終わった」
                destroyInstance(world, row.id, RunLog.LEAVE);
            }
        }
    }

    /** ワールドが既に無い行を台帳から落とす。 */
    private void dropRow(long id, String worldName) {
        if (runLog != null) {
            runLog.close(worldName, RunLog.DESTROY);
        }
        emptySince.remove(worldName);
        worldToInstance.remove(worldName);
        plugin.async(() -> {
            try {
                repo.delete(id);
            } catch (SQLException e) {
                plugin.getLogger().warning("枠を台帳から消せませんでした id=" + id + ": " + e.getMessage());
            }
        });
    }

    /** @param closeReason 周回の記録に書く close の reason（{@link RunLog} の定数） */
    private void destroyInstance(World world, long id, String closeReason) {
        String name = world.getName();
        emptySince.remove(name);
        worldToInstance.remove(name);
        if (!worlds.destroy(world)) {
            return; // 誰か残っていた。次の tick で再試行
        }
        if (runLog != null) {
            // 降ろせたときだけ閉じる。降ろせなければ次の tick でまた来る
            runLog.close(name, closeReason);
        }
        plugin.async(() -> {
            try {
                repo.delete(id);
            } catch (SQLException e) {
                plugin.getLogger().warning("枠を台帳から消せませんでした id=" + id + ": " + e.getMessage());
            }
        });
    }

    // --- 到着したプレイヤーを落とす ------------------------------------------

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        String partyId = plugin.getPartyResolver().partyIdOf(player);

        plugin.async(() -> {
            final Instance inst;
            try {
                inst = repo.findByParty(partyId);
            } catch (SQLException e) {
                plugin.getLogger().warning("入場先を引けませんでした: " + e.getMessage());
                return;
            }
            if (inst == null || !nodeName.equals(inst.node)) {
                // この台に割り当てられていない。hub から来たのでなければ普通の入室。
                return;
            }
            plugin.sync(() -> {
                World world = Bukkit.getWorld(inst.worldName);
                if (world == null) {
                    player.sendMessage("ダンジョンの用意ができていませんでした。もう一度入り直してください。");
                    return;
                }
                worldToInstance.put(world.getName(), inst.id);
                emptySince.remove(world.getName());
                if (runLog != null) {
                    // テレポートより先に呼ぶ。後にすると、移動の瞬間に出る
                    // PlayerChangedWorldEvent の join が open より前に来る
                    runLog.arrive(world.getName(), inst.dungeonType, player);
                }
                player.teleport(world.getSpawnLocation());
            });
        });
    }
}
