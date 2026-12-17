package dungeoncore.runlog;

import java.io.File;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * 周回の記録。インスタンス 1 つ = 周回 1 つとして、開いてから閉じるまでの出来事を
 * {@code plugins/dungeoncore/runs/YYYY-MM-DD.jsonl}（UTC）へ 1 行ずつ残す。取り込むのはカーディナル。
 *
 * 行の形は SRPG の周回の記録（課題票 11）と同じ。dungeoncore で取れるものだけを出す。
 *
 * インスタンスは破棄すると台帳の行ごと消える（DELETE）。破棄したあとに中で何が
 * 起きたかを知る手段はこれしか無い。
 *
 * ★ ここはメインスレッドからしか呼ばない。ファイルには触らず、行を組んで
 *   {@link RunLogWriter} へ積むだけ。書くのは非同期タスク（runlog.flush-seconds ごと）。
 *
 * ★ 記録するのは id・数・UUID・名前だけ。アイテムの表示名のような
 *   プレイヤーが書ける文字列は載せない。
 *
 * この版で出ないもの:
 *   difficulty / scale  dungeoncore に難易度・倍率が無い
 *   floor / boss_start / boss_end と kill の boss  層・ボスは中身プラグインの担当で、dungeoncore からは見えない
 *   close の clear / wipe / expire  クリア・全滅の判定も、時間切れ（最大時間）も無い
 *   drop の table / to  ドロップ表は中身プラグインの持ち物。地面に落ちるので受け取った人も決まらない
 */
public final class RunLog {

    // close の reason。文字列を散らさない（取り込む側がこの綴りで数える）
    public static final String LEAVE = "leave";
    public static final String SHUTDOWN = "shutdown";
    public static final String DESTROY = "destroy";

    /** 周回 1 つぶんの、閉じるときに要る数。メモリだけ（インスタンスと同じ寿命）。 */
    private static final class Run {
        final UUID id = UUID.randomUUID();
        final long openedAt = System.currentTimeMillis();
        /** いまワールドの中に居る人。join / leave を二重に出さないため。 */
        final Set<UUID> inside = new HashSet<>();
        /** 一度でも入った人。戻ってきたときの reason を reconnect にするため。 */
        final Set<UUID> seen = new HashSet<>();
        int deaths;
        int kills;
    }

    private final Plugin plugin;
    private final String server;
    private final int flushSeconds;
    private final RunLogWriter writer;

    /** ワールド名 → 周回。どの周回の出来事かはワールドで引く。 */
    private final Map<String, Run> runs = new HashMap<>();

    private BukkitTask flusher;

    /**
     * @param server       {@code server} に書く名前。空なら {@code port-<番号>}
     * @param flushSeconds 書き出しの間隔（秒）。1 未満は 1 にする
     */
    public RunLog(Plugin plugin, String server, int flushSeconds) {
        this(plugin, server, flushSeconds,
                new File(plugin.getDataFolder(), "runs").toPath(), plugin.getLogger()::warning);
    }

    /**
     * 試験用。plugin は null でよい（{@link #start} を呼ばない限り触らない）。
     * そのときは server を空にしないこと（空だと Bukkit にポートを訊きに行く）。
     */
    RunLog(Plugin plugin, String server, int flushSeconds, Path dir, Consumer<String> warn) {
        this.plugin = plugin;
        // Bukkit には「このサーバーの名前」が無い（getName() は実装名で、全台同じ）。
        // 台の区別がつかないと取り込む側で混ざるので、空のままでも最低限の区別は付ける。
        this.server = server == null || server.isBlank() ? "port-" + Bukkit.getPort() : server;
        this.flushSeconds = Math.max(1, flushSeconds);
        this.writer = new RunLogWriter(dir, RunLogWriter.DEFAULT_CAPACITY, warn);
    }

    // --- 起動と停止 ----------------------------------------------------------

    /** 書き出しのタスクを始める。 */
    public void start() {
        if (flusher != null) {
            return;
        }
        long period = flushSeconds * 20L;
        flusher = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, writer::flush, period, period);
        plugin.getLogger().info("周回の記録: runs/ へ " + flushSeconds + " 秒ごと (server=" + server + ")");
    }

    /**
     * プラグインの停止時。開いている周回すべてに close / shutdown を積み、残りを書き切る。
     *
     * ここだけはメインスレッドで書く。停止中は非同期タスクがもう走らないので、
     * 書かなければ最後の数秒ぶんが消える。
     */
    public void shutdown() {
        if (flusher != null) {
            flusher.cancel();
            flusher = null;
        }
        for (String worldName : List.copyOf(runs.keySet())) {
            close(worldName, SHUTDOWN);
        }
        writer.flush();
    }

    // --- 出来事 --------------------------------------------------------------

    /**
     * 割り当てられた枠にプレイヤーが着いた（テレポートの直前に呼ぶ）。
     *
     * その枠の周回がまだ無ければ open を出し、着いた人を members に載せる（join は出さない）。
     * 既にあれば join を出す。一度入った人なら reason は reconnect、初めてなら arrive。
     *
     * @param dungeon 種類の id。dungeon-type が null の台では null（そのときは項目ごと省く）
     */
    public void arrive(String worldName, String dungeon, Player player) {
        Run run = runs.get(worldName);
        if (run == null) {
            open(worldName, dungeon, List.of(player));
            return;
        }
        join(worldName, player, run.seen.contains(player.getUniqueId()) ? "reconnect" : "arrive");
    }

    /**
     * 周回が始まった。入場した面々を members に載せるので、その面々ぶんの join は出さない。
     *
     * party は open の時点で着いていた人数。後から着いた人は join で出る。
     */
    public void open(String worldName, String dungeon, List<Player> members) {
        Run run = new Run();
        runs.put(worldName, run);
        JsonObject body = event("open", run);
        if (dungeon != null) {
            body.addProperty("dungeon", dungeon);
        }
        body.addProperty("party", members.size());
        JsonArray list = new JsonArray();
        for (Player member : members) {
            run.inside.add(member.getUniqueId());
            run.seen.add(member.getUniqueId());
            list.add(who(member.getUniqueId(), member.getName()));
        }
        body.add("members", list);
        body.addProperty("world", worldName);
        offer(body);
    }

    /** 周回のワールドに入った。既に中に居る人なら何も出さない。 */
    public void join(String worldName, Player player, String reason) {
        Run run = runs.get(worldName);
        if (run == null || !run.inside.add(player.getUniqueId())) {
            return;
        }
        run.seen.add(player.getUniqueId());
        member("join", run, player, reason);
    }

    /** 周回のワールドから出た（ワールドの移動 / 切断）。中に居なかった人なら何も出さない。 */
    public void leave(String worldName, Player player, String reason) {
        Run run = runs.get(worldName);
        if (run == null || !run.inside.remove(player.getUniqueId())) {
            return;
        }
        member("leave", run, player, reason);
    }

    private void member(String ev, Run run, Player player, String reason) {
        JsonObject body = event(ev, run);
        body.addProperty("uuid", player.getUniqueId().toString());
        body.addProperty("name", player.getName());
        if (reason != null) {
            body.addProperty("reason", reason);
        }
        offer(body);
    }

    /**
     * プレイヤーが死んだ。
     *
     * @param cause ダメージの種類（{@code minecraft:mob_attack} など）
     * @param mob   殺した敵の種類の id。分からなければ null
     */
    public void death(String worldName, UUID uuid, String cause, String mob) {
        Run run = runs.get(worldName);
        if (run == null) {
            return;
        }
        run.deaths++;
        JsonObject body = event("death", run);
        body.addProperty("uuid", uuid.toString());
        body.addProperty("cause", cause);
        if (mob != null) {
            body.addProperty("mob", mob);
        }
        offer(body);
    }

    /**
     * 敵が倒れた。dungeoncore はボスを知らないので {@code boss} は出さない
     * （false と書くと「ボスではなかった」と読まれる）。
     *
     * @param killer 倒した人。環境死などで居なければ null
     */
    public void kill(String worldName, UUID killer, String mob) {
        Run run = runs.get(worldName);
        if (run == null) {
            return;
        }
        run.kills++;
        JsonObject body = event("kill", run);
        if (killer != null) {
            body.addProperty("uuid", killer.toString());
        }
        body.addProperty("mob", mob);
        offer(body);
    }

    /** ドロップ 1 件ぶんの中身。{@code id} は種類の id（表示名ではない）。 */
    public record Item(String id, int amount) {
    }

    /**
     * 敵が落とした。ドロップ表の名前（table）と受け取った人（to）は dungeoncore では取れない。
     */
    public void drop(String worldName, String mob, List<Item> items) {
        Run run = runs.get(worldName);
        if (run == null || items.isEmpty()) {
            return;
        }
        JsonObject body = event("drop", run);
        body.addProperty("mob", mob);
        JsonArray list = new JsonArray();
        for (Item item : items) {
            JsonObject row = new JsonObject();
            row.addProperty("id", item.id());
            row.addProperty("amount", item.amount());
            list.add(row);
        }
        body.add("items", list);
        offer(body);
    }

    /**
     * 周回が終わった。同じ周回で 2 回は出ない（出した時点で外す）。
     * open を出していない枠（誰も着かなかった枠・空き枠）では何も出ない。
     */
    public void close(String worldName, String reason) {
        Run run = runs.remove(worldName);
        if (run == null) {
            return;
        }
        JsonObject body = event("close", run);
        body.addProperty("reason", reason);
        body.addProperty("duration_s", (System.currentTimeMillis() - run.openedAt) / 1000L);
        body.addProperty("deaths", run.deaths);
        body.addProperty("kills", run.kills);
        offer(body);
    }

    // --- 見る ----------------------------------------------------------------

    /** そのワールドで周回を記録しているか。ダンジョンの外の出来事はここで弾く。 */
    public boolean tracks(String worldName) {
        return runs.containsKey(worldName);
    }

    // --- 中身 ----------------------------------------------------------------

    private JsonObject event(String ev, Run run) {
        return RunLogWriter.event(Instant.now(), ev, run.id, server);
    }

    private void offer(JsonObject body) {
        // 書き先の日付は行の t から引く。時刻を取り直すと、0:00 を跨いだ瞬間に
        // 「t は前日なのに翌日のファイルに入る」行ができる
        writer.offer(Instant.parse(body.get("t").getAsString()), body);
    }

    private static JsonObject who(UUID uuid, String name) {
        JsonObject row = new JsonObject();
        row.addProperty("uuid", uuid.toString());
        row.addProperty("name", name);
        return row;
    }
}
