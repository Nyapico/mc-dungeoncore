package dungeoncore.event;

import java.util.concurrent.CompletableFuture;

import org.bukkit.World;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * 「空のワールドを用意したので、ここにダンジョンを組み立ててほしい」という依頼。
 *
 * dungeoncore と、中身を作るプラグインの間の唯一の接点。
 * node がインスタンス用の空ワールドを読み込んだ直後に、メインスレッドで呼ばれる。
 *
 * 中身プラグイン側がやること:
 *   1. このイベントを受け取る
 *   2. {@link #setCompletion(CompletableFuture)} に、組み立て完了で解決する Future を渡す
 *   3. 組み立てが終わったら {@code world.setSpawnLocation(...)} で入場地点を決める
 *   4. Future を true で完了させる（失敗なら false）
 *
 * Future を渡さなかった場合、dungeoncore は「中身の担当が居ない」とみなし、
 * 奈落に落ちないだけの仮の足場を敷いて枠を空きとして登録する。開発中の器だけの
 * 動作確認はこの経路になる。
 *
 * ★ ブロックの設置はメインスレッドで行うこと。組み立ての計算だけを非同期に逃がし、
 *   設置は数 tick に分割して投入する。ここを守らないと、1 インスタンスの生成が
 *   その台の全パーティを巻き込んで固める。
 */
public final class DungeonBuildRequestEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final World world;
    private final long seed;
    private final String dungeonType;

    private CompletableFuture<Boolean> completion;

    public DungeonBuildRequestEvent(World world, long seed, String dungeonType) {
        this.world = world;
        this.seed = seed;
        this.dungeonType = dungeonType;
    }

    public World getWorld() {
        return world;
    }

    /** 同じ seed からは同じダンジョンが出るように使うこと。再現できないと不具合を追えない。 */
    public long getSeed() {
        return seed;
    }

    /** config で分けたダンジョンの種類。未指定なら null。 */
    public String getDungeonType() {
        return dungeonType;
    }

    public CompletableFuture<Boolean> getCompletion() {
        return completion;
    }

    public void setCompletion(CompletableFuture<Boolean> completion) {
        this.completion = completion;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
