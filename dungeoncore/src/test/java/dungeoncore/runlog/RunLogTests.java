package dungeoncore.runlog;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

import org.bukkit.entity.Player;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

/**
 * 周回の記録の回帰試験。サーバーは要らない（ビルドには入らない。src/test/ は build.sh の対象外）。
 *
 * 見るのはサーバーに入れても目で見えないもの——行の形、日付でのファイルの切り替え、
 * 溢れたときの捨て方、1 周ぶんの行の並び。どれも間違っていても鯖は普通に動き、
 * 取り込む側で初めて壊れる。
 *
 * 前半は SRPG の RunLogTests（課題票 11）の写し。後半が dungeoncore の RunLog の流れ。
 *
 *   bash test.sh
 */
public final class RunLogTests {

    /** 読み戻し用。JsonParser.parseString は古い gson に無いので使わない。 */
    private static final Gson GSON = new Gson();

    private static final UUID RUN = UUID.fromString("00000000-0000-4000-8000-000000000001");

    private static int passed;
    private static int failed;

    private RunLogTests() {
    }

    public static void main(String[] args) {
        run();
        System.out.println("passed=" + passed + " failed=" + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    static void run() {

        test("共通の頭が v t ev run server の順で並ぶ", () -> {
            JsonObject body = RunLogWriter.event(Instant.parse("2026-09-30T01:02:03Z"), "open", RUN, "dun1");
            eq("{\"v\":1,\"t\":\"2026-09-30T01:02:03.000Z\",\"ev\":\"open\",\"run\":\"" + RUN
                    + "\",\"server\":\"dun1\"}", RunLogWriter.line(body), "1 行");
        });

        test("t はミリ秒を 3 桁で出し、それ以下は切り捨てる", () -> {
            JsonObject body = RunLogWriter.event(Instant.parse("2026-09-30T01:02:03.045678Z"), "kill", RUN, "s");
            eq("2026-09-30T01:02:03.045Z", body.get("t").getAsString(), "t");
        });

        test("名前に引用符・改行・< が入っても 1 行の正しい JSON になる", () -> {
            JsonObject body = RunLogWriter.event(Instant.EPOCH, "join", RUN, "s");
            String name = "a\"b\\c\nd<e>";
            body.addProperty("name", name);
            String line = RunLogWriter.line(body);
            isTrue(!line.contains("\n"), "改行が生で入っていない: " + line);
            isTrue(line.contains("<e>"), "< > をエスケープしない（grep で探せるように）: " + line);
            eq(name, GSON.fromJson(line, JsonObject.class).get("name").getAsString(), "読み戻した名前");
        });

        test("書き先は UTC の日付で切り替わる（0:00 を跨いだ 2 行は別ファイル）", () -> withDir(dir -> {
            RunLogWriter writer = new RunLogWriter(dir, 100, msg -> { });
            offer(writer, "2026-09-30T23:59:59.999Z", "a");
            offer(writer, "2026-10-01T00:00:00.000Z", "b");
            isTrue(writer.flush(), "書けた");
            eq(List.of("a"), evs(dir.resolve("2026-09-30.jsonl")), "前日のファイル");
            eq(List.of("b"), evs(dir.resolve("2026-10-01.jsonl")), "翌日のファイル");
        }));

        test("JST の朝 8 時台は UTC では前日のファイルに入る", () ->
                eq("2026-09-29.jsonl", RunLogWriter.fileName(Instant.parse("2026-09-29T23:30:00Z")), "ファイル名"));

        test("追記だけ。既にある行は残り、後ろに足される", () -> withDir(dir -> {
            RunLogWriter writer = new RunLogWriter(dir, 100, msg -> { });
            offer(writer, "2026-09-30T00:00:00Z", "a");
            writer.flush();
            offer(writer, "2026-09-30T00:00:01Z", "b");
            writer.flush();
            eq(List.of("a", "b"), evs(dir.resolve("2026-09-30.jsonl")), "2 回に分けて書いた行");
        }));

        test("溢れたら古いものから捨て、捨てた件数を次に書く行に載せる", () -> withDir(dir -> {
            RunLogWriter writer = new RunLogWriter(dir, 3, msg -> { });
            for (int i = 1; i <= 5; i++) {
                offer(writer, "2026-09-30T00:00:0" + i + "Z", "e" + i);
            }
            eq(3, writer.pending(), "残っている行");
            eq(2L, writer.droppedPending(), "捨てた件数");
            isTrue(writer.flush(), "書けた");
            List<JsonObject> rows = rows(dir.resolve("2026-09-30.jsonl"));
            eq(List.of("e3", "e4", "e5"), rows.stream().map(r -> r.get("ev").getAsString()).toList(), "残ったのは新しい 3 行");
            eq(2L, rows.get(0).get("dropped").getAsLong(), "先頭の行に dropped");
            isTrue(!rows.get(1).has("dropped"), "2 行目には載せない");
            eq(0L, writer.droppedPending(), "載せたら持ち越さない");
        }));

        test("書けなければ例外を投げず、警告は 1 回、行は次の回に持ち越す", () -> withDir(dir -> {
            // 書き先のフォルダがあるべき場所にファイルを置いて、書けない状態を作る
            Path blocked = dir.resolve("runs");
            Files.writeString(blocked, "x");
            List<String> warnings = new ArrayList<>();
            RunLogWriter writer = new RunLogWriter(blocked, 2, warnings::add);
            offer(writer, "2026-09-30T00:00:01Z", "a");
            isTrue(!writer.flush(), "1 回目は失敗");
            offer(writer, "2026-09-30T00:00:02Z", "b");
            offer(writer, "2026-09-30T00:00:03Z", "c");
            isTrue(!writer.flush(), "2 回目も失敗");
            eq(1, warnings.size(), "警告は続いている間 1 回だけ");
            eq(2, writer.pending(), "上限 2 まで持ち越す");
            eq(1L, writer.droppedPending(), "溢れた 1 件を数えている");

            Files.delete(blocked);
            isTrue(writer.flush(), "直ったら書ける");
            List<JsonObject> rows = rows(blocked.resolve("2026-09-30.jsonl"));
            eq(List.of("b", "c"), rows.stream().map(r -> r.get("ev").getAsString()).toList(), "持ち越した行");
            eq(1L, rows.get(0).get("dropped").getAsLong(), "捨てた件数が載る");
            eq(2, warnings.size(), "直ったことも 1 回だけ知らせる");
        }));

        test("書いたあとに行を汚さない（失敗して戻した行に dropped が 2 重に付かない）", () -> withDir(dir -> {
            Path blocked = dir.resolve("runs");
            Files.writeString(blocked, "x");
            RunLogWriter writer = new RunLogWriter(blocked, 1, msg -> { });
            offer(writer, "2026-09-30T00:00:01Z", "a");
            offer(writer, "2026-09-30T00:00:02Z", "b");
            writer.flush();
            writer.flush();
            Files.delete(blocked);
            writer.flush();
            List<JsonObject> rows = rows(blocked.resolve("2026-09-30.jsonl"));
            eq(1, rows.size(), "1 行");
            eq(1L, rows.get(0).get("dropped").getAsLong(), "dropped は 1 のまま");
        }));

        test("1 周: 着いた人は open の members に入り、join は二重に出ない", () -> withDir(dir -> {
            RunLog log = new RunLog(null, "dun1", 5, dir.resolve("runs"), msg -> { });
            Player a = player("00000000-0000-4000-8000-00000000000a", "Player1");
            Player b = player("00000000-0000-4000-8000-00000000000b", "Player2");
            log.arrive("dgn_dun1_x", null, a);
            log.join("dgn_dun1_x", a, "world_change");      // テレポートで出る分。出ない
            log.arrive("dgn_dun1_x", "cave", b);            // 2 人目は join / arrive
            log.death("dgn_dun1_x", b.getUniqueId(), "minecraft:mob_attack", "minecraft:zombie");
            log.kill("dgn_dun1_x", a.getUniqueId(), "minecraft:zombie");
            log.drop("dgn_dun1_x", "minecraft:zombie", List.of(new RunLog.Item("minecraft:rotten_flesh", 2)));
            log.drop("dgn_dun1_x", "minecraft:zombie", List.of());   // 空は出ない
            log.leave("dgn_dun1_x", b, "quit");
            log.leave("dgn_dun1_x", b, "quit");             // 2 回目は出ない
            log.arrive("dgn_dun1_x", null, b);              // 戻ってきた
            log.death("world", a.getUniqueId(), "minecraft:fall", null);   // 周回の外。出ない
            log.close("dgn_dun1_x", RunLog.LEAVE);
            log.close("dgn_dun1_x", RunLog.LEAVE);          // 2 回目は出ない
            eq(false, log.tracks("dgn_dun1_x"), "閉じたら追わない");
            log.shutdown();

            List<JsonObject> rows = rows(only(dir.resolve("runs")));
            eq(List.of("open", "join", "death", "kill", "drop", "leave", "join", "close"),
                    rows.stream().map(r -> r.get("ev").getAsString()).toList(), "行の並び");
            String run = rows.get(0).get("run").getAsString();
            isTrue(rows.stream().allMatch(r -> r.get("run").getAsString().equals(run)), "run は全行同じ");
            isTrue(rows.stream().allMatch(r -> r.get("server").getAsString().equals("dun1")), "server");
            JsonObject open = rows.get(0);
            eq(false, open.has("dungeon"), "dungeon-type が null なら dungeon は出さない");
            eq(false, open.has("difficulty") || open.has("scale"), "difficulty / scale は出さない");
            eq(1, open.get("party").getAsInt(), "party");
            eq("Player1", open.getAsJsonArray("members").get(0).getAsJsonObject().get("name").getAsString(), "members");
            eq("dgn_dun1_x", open.get("world").getAsString(), "world");
            eq("arrive", rows.get(1).get("reason").getAsString(), "初めて着いた人");
            eq("reconnect", rows.get(6).get("reason").getAsString(), "戻ってきた人");
            eq(false, rows.get(3).has("boss"), "boss は出さない");
            eq(2, rows.get(4).getAsJsonArray("items").get(0).getAsJsonObject().get("amount").getAsInt(), "items");
            JsonObject close = rows.get(7);
            eq("leave", close.get("reason").getAsString(), "reason");
            eq(1, close.get("deaths").getAsInt(), "deaths");
            eq(1, close.get("kills").getAsInt(), "kills");
            isTrue(close.has("duration_s"), "duration_s");
        }));

        test("停止時は開いている周回すべてに close / shutdown を書き切る", () -> withDir(dir -> {
            RunLog log = new RunLog(null, "dun1", 5, dir.resolve("runs"), msg -> { });
            log.arrive("dgn_dun1_a", null, player("00000000-0000-4000-8000-00000000000a", "Player1"));
            log.arrive("dgn_dun1_b", null, player("00000000-0000-4000-8000-00000000000b", "Player2"));
            log.shutdown();
            List<JsonObject> rows = rows(only(dir.resolve("runs")));
            eq(4, rows.size(), "open 2 + close 2");
            eq(2L, rows.stream().filter(r -> r.get("ev").getAsString().equals("close")
                    && r.get("reason").getAsString().equals("shutdown")).count(), "close / shutdown");
        }));

        test("open していない枠（誰も着かなかった枠）は close も出さない", () -> withDir(dir -> {
            RunLog log = new RunLog(null, "dun1", 5, dir.resolve("runs"), msg -> { });
            log.close("dgn_dun1_free", RunLog.DESTROY);
            log.shutdown();
            eq(false, Files.exists(dir.resolve("runs")), "何も書かない");
        }));
    }

    // --- 道具 ----------------------------------------------------------------

    private interface Body {
        void run() throws Exception;
    }

    private static void test(String name, Body body) {
        try {
            body.run();
            passed++;
            System.out.println("  ok   " + name);
        } catch (Throwable t) {
            failed++;
            System.out.println("  FAIL " + name + ": " + t.getMessage());
        }
    }

    private static void eq(Object expected, Object actual, String what) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(what + ": 期待 " + expected + " / 実際 " + actual);
        }
    }

    private static void isTrue(boolean cond, String what) {
        if (!cond) {
            throw new AssertionError(what);
        }
    }

    private interface DirBody {
        void run(Path dir) throws Exception;
    }

    /** 使い捨てのフォルダで走らせ、終わったら中身ごと片付ける（試験が作ったものだけ）。 */
    private static void withDir(DirBody body) throws Exception {
        Path dir = Files.createTempDirectory("dungeoncore-runlog-test");
        try {
            body.run(dir);
        } finally {
            try (Stream<Path> walk = Files.walk(dir)) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    private static void offer(RunLogWriter writer, String at, String ev) {
        Instant t = Instant.parse(at);
        writer.offer(t, RunLogWriter.event(t, ev, RUN, "test"));
    }

    private static List<JsonObject> rows(Path file) throws IOException {
        List<JsonObject> out = new ArrayList<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            out.add(GSON.fromJson(line, JsonObject.class));
        }
        return out;
    }

    private static List<String> evs(Path file) throws IOException {
        return rows(file).stream().map(r -> r.get("ev").getAsString()).toList();
    }

    /** フォルダの中のただ 1 つのファイル（日付は実行した日の UTC になるので名前で引かない）。 */
    private static Path only(Path dir) throws IOException {
        try (Stream<Path> list = Files.list(dir)) {
            List<Path> files = list.toList();
            eq(1, files.size(), "runs/ のファイル数");
            return files.get(0);
        }
    }

    /** getUniqueId と getName だけ答える Player。 */
    private static Player player(String uuid, String name) {
        UUID id = UUID.fromString(uuid);
        return (Player) Proxy.newProxyInstance(RunLogTests.class.getClassLoader(), new Class<?>[] {Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "getName" -> name;
                    case "hashCode" -> id.hashCode();
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
