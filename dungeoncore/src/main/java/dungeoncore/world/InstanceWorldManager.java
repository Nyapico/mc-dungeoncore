package dungeoncore.world;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.logging.Logger;
import java.util.stream.Stream;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.WorldCreator;

/**
 * インスタンス用ワールドの生成と破棄。
 *
 * ワールド名は必ず {@link #PREFIX} で始める。フォルダを消すときの安全弁が
 * この接頭辞なので、ここを崩すと「関係ないワールドを消す」経路ができる。
 */
public final class InstanceWorldManager {

    /** インスタンスのワールド名につく接頭辞。削除対象を絞る唯一の目印。 */
    public static final String PREFIX = "dgn_";

    private final Logger log;

    public InstanceWorldManager(Logger log) {
        this.log = log;
    }

    public static String newWorldName(String node, long seed) {
        return PREFIX + node + "_" + Long.toUnsignedString(seed, 36);
    }

    /**
     * 空のワールドを読み込む。メインスレッドから呼ぶこと。
     *
     * VoidChunkGenerator なので生成そのものは軽いが、World の登録自体は
     * メインスレッドでしか行えない。1 tick に 1 つまでに抑える前提。
     */
    public World create(String worldName, long seed) {
        if (!worldName.startsWith(PREFIX)) {
            throw new IllegalArgumentException("インスタンスのワールド名は " + PREFIX + " で始める必要があります: " + worldName);
        }
        WorldCreator wc = new WorldCreator(worldName)
                .environment(World.Environment.NORMAL)
                .generator(new VoidChunkGenerator())
                .seed(seed);
        World world = wc.createWorld();
        if (world != null) {
            // 使い捨てなので保存しない。ディスクに書き戻す意味が無いうえ、
            // 破棄のたびに数百 MB の書き込みが走るのを避ける。
            world.setAutoSave(false);
            world.setKeepSpawnInMemory(false);
        }
        return world;
    }

    /**
     * ワールドを降ろしてフォルダごと消す。メインスレッドから呼ぶこと。
     *
     * @return 降ろせたら true。中に誰か残っていれば false（呼ぶ側で追い出してから再試行する）
     */
    public boolean destroy(World world) {
        if (world == null) {
            return true;
        }
        String name = world.getName();
        if (!name.startsWith(PREFIX)) {
            // 設定ミスなどでインスタンス以外を渡された場合。消さずに拒否する。
            log.severe("インスタンス以外のワールドを破棄しようとしました。中止します: " + name);
            return false;
        }
        if (!world.getPlayers().isEmpty()) {
            return false;
        }
        File folder = world.getWorldFolder();
        if (!Bukkit.unloadWorld(world, false)) {
            log.warning("ワールドを降ろせませんでした: " + name);
            return false;
        }
        deleteFolder(folder.toPath(), name);
        return true;
    }

    /**
     * 起動時に、前回のインスタンスのフォルダを掃除する。
     *
     * 台が落ちるとワールドフォルダだけが残る。放っておくとディスクが埋まるので、
     * 起動のたびに接頭辞で拾って消す。読み込む前に消すこと。
     *
     * @return 消したフォルダ数
     */
    public int deleteLeftovers() {
        File container = Bukkit.getWorldContainer();
        File[] entries = container.listFiles();
        if (entries == null) {
            return 0;
        }
        int removed = 0;
        for (File f : entries) {
            if (!f.isDirectory() || !f.getName().startsWith(PREFIX)) {
                continue;
            }
            if (Bukkit.getWorld(f.getName()) != null) {
                // 読み込み済みのものは destroy() 経由で消す。ここでは触らない。
                continue;
            }
            if (deleteFolder(f.toPath(), f.getName())) {
                removed++;
            }
        }
        return removed;
    }

    private boolean deleteFolder(Path path, String name) {
        if (!name.startsWith(PREFIX)) {
            log.severe("接頭辞が一致しないフォルダの削除を拒否しました: " + path);
            return false;
        }
        try (Stream<Path> walk = Files.walk(path)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warning("削除に失敗しました: " + p + " (" + e.getMessage() + ")");
                }
            });
            return true;
        } catch (IOException e) {
            log.warning("ワールドフォルダを削除できませんでした: " + path + " (" + e.getMessage() + ")");
            return false;
        }
    }
}
