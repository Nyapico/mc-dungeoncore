package dungeoncore.world;

import java.util.Random;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.generator.ChunkGenerator;

/**
 * 何も生成しないワールド。
 *
 * ダンジョンは毎回ランダムに組み立てるので、バニラの地形生成は 1 ブロックも要らない。
 * shouldGenerate* をすべて false にすると、チャンクは空のまま返る。ここを省いて
 * バニラ生成を回すと、インスタンスを 1 つ作るたびにメインスレッドが数秒持っていかれる。
 */
public final class VoidChunkGenerator extends ChunkGenerator {

    @Override
    public boolean shouldGenerateNoise() {
        return false;
    }

    @Override
    public boolean shouldGenerateSurface() {
        return false;
    }

    @Override
    public boolean shouldGenerateBedrock() {
        return false;
    }

    @Override
    public boolean shouldGenerateCaves() {
        return false;
    }

    @Override
    public boolean shouldGenerateDecorations() {
        return false;
    }

    @Override
    public boolean shouldGenerateStructures() {
        return false;
    }

    /** 湧きはダンジョン側が MythicMobs などで制御する。バニラの自然湧きは止めておく。 */
    @Override
    public boolean shouldGenerateMobs() {
        return false;
    }

    @Override
    public Location getFixedSpawnLocation(World world, Random random) {
        // 実際の入場地点はダンジョン生成側が決めて teleport する。
        // ここは「読み込んだ直後に奈落へ落ちない」ための仮置き。
        return new Location(world, 0.5, 65.0, 0.5);
    }
}
