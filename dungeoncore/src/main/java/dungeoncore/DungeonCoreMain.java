package dungeoncore;

import java.sql.SQLException;

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import dungeoncore.command.DungeonCommand;
import dungeoncore.db.InstanceRepository;
import dungeoncore.hub.HubService;
import dungeoncore.net.ProxyTransfer;
import dungeoncore.node.NodeService;
import dungeoncore.runlog.RunLog;
import dungeoncore.runlog.RunLogListener;
import dungeoncore.world.InstanceWorldManager;

/**
 * ダンジョンのインスタンス基盤。
 *
 * 同じ jar を dh（入口）と dun1〜dun5（実行）の両方に入れ、config の role で
 * 振る舞いを切り替える。ダンジョンの中身は作らない。中身は
 * {@link dungeoncore.event.DungeonBuildRequestEvent} を受ける別プラグインが担当する。
 */
public final class DungeonCoreMain extends JavaPlugin {

    private InstanceRepository repo;
    private ProxyTransfer transfer;
    private HubService hubService;
    private NodeService nodeService;
    private RunLog runLog;

    private String role;
    private String nodeName;
    private String hubServerName;
    private String dungeonType;
    private PartyResolver partyResolver = PartyResolver.SOLO;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        FileConfiguration cfg = getConfig();

        this.role = cfg.getString("role", "node").toLowerCase();
        this.nodeName = cfg.getString("node-name", "dun1");
        this.hubServerName = cfg.getString("hub-server", "dh");
        this.dungeonType = cfg.getString("dungeon-type", null);

        try {
            this.repo = new InstanceRepository(
                    getLogger(),
                    cfg.getString("mysql.host", "127.0.0.1"),
                    cfg.getInt("mysql.port", 3306),
                    cfg.getString("mysql.database", "dungeon_dev"),
                    cfg.getString("mysql.user", "dungeon"),
                    cfg.getString("mysql.password", ""),
                    cfg.getString("mysql.table", "dungeon_instances"));
            repo.ensureSchema();
        } catch (SQLException | IllegalArgumentException e) {
            // 台帳が無いと枠を数えられない。数えられないまま動かすと二重割り当てが
            // 起きるので、繋がらないときは起動しない。
            getLogger().severe("台帳に接続できませんでした。dungeoncore を停止します: " + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.transfer = new ProxyTransfer(this);
        getServer().getMessenger().registerOutgoingPluginChannel(this, ProxyTransfer.CHANNEL);

        int pollTicks = cfg.getInt("poll-interval-ticks", 20);
        int heartbeatTimeout = cfg.getInt("heartbeat-timeout-seconds", 120);

        if ("hub".equals(role)) {
            this.hubService = new HubService(this, repo, transfer, heartbeatTimeout);
            // 回収は heartbeat のタイムアウトと同じ間隔で回せば十分。
            long period = Math.max(20L * 30, 20L * heartbeatTimeout / 2);
            getServer().getScheduler().runTaskTimer(this, hubService::reclaimStale, period, period);
            getLogger().info("role=hub として起動しました（hub-server=" + hubServerName + "）");
            // hub にはインスタンスが無いので、周回の記録は node だけが取る
            getLogger().info("周回の記録: role=hub のため記録しません");
        } else {
            if (cfg.getBoolean("runlog.enabled", true)) {
                this.runLog = new RunLog(this,
                        cfg.getString("runlog.server", ""),
                        cfg.getInt("runlog.flush-seconds", 5));
                getServer().getPluginManager().registerEvents(new RunLogListener(runLog), this);
                runLog.start();
            } else {
                getLogger().info("周回の記録: runlog.enabled=false のため記録しません");
            }
            InstanceWorldManager worlds = new InstanceWorldManager(getLogger());
            this.nodeService = new NodeService(this, repo, worlds, nodeName,
                    cfg.getInt("warm-standby", 2),
                    cfg.getInt("max-instances", 3),
                    cfg.getInt("empty-grace-seconds", 30),
                    runLog);
            getServer().getPluginManager().registerEvents(nodeService, this);
            nodeService.cleanStart();
            getServer().getScheduler().runTaskTimer(this, nodeService::tick, 100L, pollTicks);
            getServer().getScheduler().runTaskTimer(this, nodeService::heartbeat, 100L, 20L * 30);
            getLogger().info("role=node として起動しました（node-name=" + nodeName + "）");
        }

        getCommand("dungeon").setExecutor(new DungeonCommand(this, repo));
    }

    @Override
    public void onDisable() {
        // 開いている周回すべてに close / shutdown を積んで書き切る。ワールドは
        // サーバーの停止と一緒に消え、次の起動の cleanStart でフォルダも消える。
        if (runLog != null) {
            runLog.shutdown();
        }
        // 落ちる前に自分の枠を台帳から消す。消し損ねても hub の reclaimStale が
        // heartbeat の途切れで拾うが、正常終了のときくらいは自分で片付ける。
        if (nodeService != null && repo != null) {
            try {
                repo.deleteAllForNode(nodeName);
            } catch (SQLException e) {
                getLogger().warning("停止時の台帳掃除に失敗しました: " + e.getMessage());
            }
        }
        if (repo != null) {
            repo.close();
        }
    }

    // --- 小道具 --------------------------------------------------------------

    /** メインスレッドで走らせる。既にメインスレッドなら、その場で実行する。 */
    public void sync(Runnable task) {
        if (getServer().isPrimaryThread()) {
            task.run();
        } else {
            getServer().getScheduler().runTask(this, task);
        }
    }

    /** 非同期スレッドで走らせる。DB を触る処理は必ずこちらを通す。 */
    public void async(Runnable task) {
        if (!isEnabled()) {
            return;
        }
        getServer().getScheduler().runTaskAsynchronously(this, task);
    }

    public String getRole() {
        return role;
    }

    public String getNodeName() {
        return nodeName;
    }

    public String getHubServerName() {
        return hubServerName;
    }

    public String getDungeonType() {
        return dungeonType;
    }

    public HubService getHubService() {
        return hubService;
    }

    public ProxyTransfer getTransfer() {
        return transfer;
    }

    public PartyResolver getPartyResolver() {
        return partyResolver;
    }

    /** パーティプラグインから差し替える。 */
    public void setPartyResolver(PartyResolver partyResolver) {
        this.partyResolver = partyResolver == null ? PartyResolver.SOLO : partyResolver;
    }
}
