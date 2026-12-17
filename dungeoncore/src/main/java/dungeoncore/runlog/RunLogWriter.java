package dungeoncore.runlog;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 周回の記録を {@code runs/YYYY-MM-DD.jsonl} へ書く側。<b>Bukkit に触らない</b>
 * （サーバーなしで試験できるようにするため。{@code src/test/} の {@code RunLogTests}）。
 *
 * <p>積むのはメインスレッド、書くのは非同期タスク。<b>メインスレッドでファイルを開かない。</b>
 * 例外はプラグインの停止時の書き切り（{@link RunLog#shutdown}）だけで、そのときは
 * 非同期タスクがもう走らないので、ここで書かないと最後の数秒ぶんが消える。
 *
 * <p><b>追記だけ。</b>既存の行は書き換えない。取り込む側（カーディナル）が
 * 続きから読めるよう、書いた行は動かさない。
 */
public final class RunLogWriter {

    /** 記録の形の版。<b>項目の意味を変えたら上げる</b>（足すだけなら据え置き）。 */
    public static final int VERSION = 1;

    /** 溜めておける行数の上限。<b>超えたら古いものから捨てる</b>（新しいほうが価値が高い）。 */
    public static final int DEFAULT_CAPACITY = 10_000;

    /**
     * {@code t} の書式。<b>ミリ秒を必ず 3 桁出す。</b>
     * {@code ISO_INSTANT} は端数が 0 のとき省くので、行によって桁が揃わなくなる。
     */
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    /**
     * {@code <} {@code >} {@code =} {@code '} を {@code <} にしない。
     * JSON としてはどちらも正しいが、<b>人が grep で探すときに引っかからなくなる</b>。
     */
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    /** 積まれた 1 行。<b>書き先の日付は書いた時刻ではなく {@code at} で決める</b>。 */
    private record Entry(Instant at, JsonObject body) {
    }

    private final Path dir;
    private final int capacity;
    private final Consumer<String> warn;

    /** 積む側（メイン）と書く側（非同期）で共有する。<b>触るときは必ず {@code this} で同期</b>。 */
    private final ArrayDeque<Entry> queue = new ArrayDeque<>();

    /** 溢れて捨てた行数。<b>次に書けた行に {@code dropped} として載せる</b>まで持ち越す。 */
    private long dropped;

    /** 書く処理どうしを 1 本に並べる錠。<b>キューの錠（{@code this}）とは別</b>。 */
    private final Object writeLock = new Object();

    /**
     * 書き込みの失敗が続いているか。<b>警告は続いている間 1 回だけ</b>（ログを埋めない）。
     * {@link #writeLock} の中でだけ触る。
     */
    private boolean failing;

    /**
     * @param dir      書き先のフォルダ（{@code plugins/dungeoncore/runs}）。無ければ書くときに作る
     * @param capacity 溜めておける行数の上限
     * @param warn     失敗を知らせる口。<b>非同期スレッドから呼ばれる</b>
     */
    public RunLogWriter(Path dir, int capacity, Consumer<String> warn) {
        this.dir = dir;
        this.capacity = Math.max(1, capacity);
        this.warn = warn;
    }

    // ------------------------------------------------------------ 行の組み立て

    /**
     * 全行に共通の頭（{@code v t ev run server}）だけを持った 1 行。
     * 呼ぶ側はこれに項目を足してから {@link #offer} する。
     *
     * <p><b>時刻はミリ秒で切り捨てる。</b>書式が 3 桁なので、それ以下を持っていても出ない。
     */
    public static JsonObject event(Instant at, String ev, UUID run, String server) {
        JsonObject body = new JsonObject();
        body.addProperty("v", VERSION);
        body.addProperty("t", TIME.format(at.truncatedTo(ChronoUnit.MILLIS)));
        body.addProperty("ev", ev);
        body.addProperty("run", run.toString());
        body.addProperty("server", server);
        return body;
    }

    /** 1 行ぶんの文字列（改行なし）。<b>エスケープは Gson に任せる</b>。手で組まない。 */
    public static String line(JsonObject body) {
        return GSON.toJson(body);
    }

    /**
     * {@code dropped} を足した写し。<b>{@code deepCopy()} は使わない</b>——
     * 古い gson（2.8.0）では非公開で、本番の libraries には 2.8.0 と 2.11.0 が並んでいる
     * （どちらが読まれるかは読み込み順で決まる）。項目は入れ替えないので浅い写しで足りる。
     */
    private static JsonObject withDropped(JsonObject body, long dropped) {
        JsonObject copy = new JsonObject();
        for (Map.Entry<String, com.google.gson.JsonElement> e : body.entrySet()) {
            copy.add(e.getKey(), e.getValue());
        }
        copy.addProperty("dropped", dropped);
        return copy;
    }

    /** その時刻の行が入るファイル名。<b>日付は UTC</b>。 */
    public static String fileName(Instant at) {
        return LocalDate.ofInstant(at, ZoneOffset.UTC) + ".jsonl";
    }

    // ------------------------------------------------------------ 積む

    /**
     * 1 行積む。<b>ファイルには触らない</b>ので、メインスレッドから呼んでよい。
     *
     * @param at   その出来事の時刻。<b>書き先の日付はこれで決まる</b>
     * @param body {@link #event} で作った行。<b>渡したあとは触らないこと</b>（書く側が持つ）
     */
    public synchronized void offer(Instant at, JsonObject body) {
        queue.addLast(new Entry(at, body));
        trim();
    }

    /** いま溜まっている行数。 */
    public synchronized int pending() {
        return queue.size();
    }

    /** 溢れて捨て、まだどの行にも載せていない件数。 */
    public synchronized long droppedPending() {
        return dropped;
    }

    /** 上限を超えたぶんを<b>古いほうから</b>捨てて数える。 */
    private void trim() {
        while (queue.size() > capacity) {
            queue.pollFirst();
            dropped++;
        }
    }

    // ------------------------------------------------------------ 書く

    /**
     * 溜まっている行を全部書く。<b>非同期タスクと停止時の両方から呼ばれる</b>ので、
     * 書く処理どうしは {@link #writeLock} で 1 本に並べる（行が混ざらない）。
     *
     * <p><b>ファイルを開いている間はキューの錠を持たない。</b>持つと、ディスクが遅いときに
     * メインスレッドの {@link #offer} が待たされ、結局メインが書き込みを待つのと同じになる。
     *
     * <p><b>失敗しても例外を投げない。</b>書けなかった行は前に戻して次の回に持ち越す。
     * 戻した結果が上限を超えたら、古いものから捨てて {@code dropped} に数える。
     *
     * @return 全部書けたら true
     */
    public boolean flush() {
        synchronized (writeLock) {
            List<Entry> batch;
            long droppedNow;
            synchronized (this) {
                if (queue.isEmpty()) {
                    return true;
                }
                batch = new ArrayList<>(queue);
                queue.clear();
                droppedNow = dropped;
            }

            // **行は積まれた順のまま、日付ごとに束ねる。** 日をまたいだ束は 2 ファイルに分かれる
            Map<String, StringBuilder> byFile = new LinkedHashMap<>();
            for (int i = 0; i < batch.size(); i++) {
                JsonObject body = batch.get(i).body();
                if (i == 0 && droppedNow > 0) {
                    // **捨てた件数は「捨てた後に最初に書く行」に載せる。**
                    // 別の行を作ると、その行自体がまた溢れて捨てられうる。
                    // 失敗して戻すときに元の行を汚さないよう、写しに載せる
                    body = withDropped(body, droppedNow);
                }
                byFile.computeIfAbsent(fileName(batch.get(i).at()), k -> new StringBuilder())
                        .append(line(body)).append('\n');
            }

            List<String> written = new ArrayList<>();
            Exception failure = null;
            try {
                Files.createDirectories(dir);
                for (Map.Entry<String, StringBuilder> file : byFile.entrySet()) {
                    try (BufferedWriter out = Files.newBufferedWriter(dir.resolve(file.getKey()),
                            StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE)) {
                        out.write(file.getValue().toString());
                    }
                    written.add(file.getKey());
                }
            } catch (IOException | RuntimeException ex) {
                failure = ex;
            }

            synchronized (this) {
                // 先頭の行（dropped を載せた行）が書けていれば、件数は記録済み
                if (written.contains(fileName(batch.get(0).at()))) {
                    dropped -= droppedNow;
                }
                if (failure != null) {
                    // **書けたファイルの行は戻さない。** 戻すと次の回に同じ行が 2 回出る。
                    // 戻す行は、その間に積まれた行より前に置く（順番を保つ）
                    for (int i = batch.size() - 1; i >= 0; i--) {
                        Entry entry = batch.get(i);
                        if (!written.contains(fileName(entry.at()))) {
                            queue.addFirst(entry);
                        }
                    }
                    trim();
                }
            }

            if (failure != null) {
                if (!failing) {
                    failing = true;
                    warn.accept("周回の記録を書けなかった (" + dir + "): " + failure
                            + "。溜めて次の回に書き直す（上限 " + capacity + " 行を超えたら古いものから捨てる）");
                }
                return false;
            }
            if (failing) {
                failing = false;
                warn.accept("周回の記録を書けるようになった (" + dir + ")");
            }
            return true;
        }
    }
}
