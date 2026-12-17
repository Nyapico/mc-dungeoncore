package dungeoncore.runlog;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.bukkit.damage.DamageSource;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;

/**
 * 周回のワールドで起きた出入り・死亡・撃破・ドロップを {@link RunLog} へ渡す。
 *
 * どの周回かはワールド名で引き、記録していないワールド（通常のワールド・空き枠）は
 * {@link RunLog#tracks} で弾く。
 *
 * 全部 MONITOR。結果を見るだけで、何も書き換えない。
 *
 * dungeoncore は MythicMobs / MMOItems に依存しない。敵もアイテムも、
 * id はバニラの種類（{@code minecraft:zombie} など）になる。
 */
public final class RunLogListener implements Listener {

    private final RunLog runLog;

    public RunLogListener(RunLog runLog) {
        this.runLog = runLog;
    }

    /**
     * ワールドの移動。出た側に leave、入った側に join。
     *
     * 割り当てられた枠への最初のテレポートは NodeService が先に {@link RunLog#arrive} を
     * 呼んでいるので、ここでの join は二重にならない（中に居る人には出さない）。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onChangedWorld(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        runLog.leave(event.getFrom().getName(), player, "world_change");
        runLog.join(player.getWorld().getName(), player, "world_change");
    }

    /** 切断。/dungeon leave で hub へ戻るときもこの経路になる。 */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        runLog.leave(player.getWorld().getName(), player, "quit");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        String world = player.getWorld().getName();
        if (!runLog.tracks(world)) {
            return;
        }
        DamageSource source = event.getDamageSource();
        String cause = source.getDamageType().getKey().toString();
        Entity by = source.getCausingEntity();
        // プレイヤーに殺された場合は mob を書かない。mob の欄に名前が混ざると数えられない
        String mob = by == null || by instanceof Player ? null : mobId(by);
        runLog.death(world, player.getUniqueId(), cause, mob);
    }

    /**
     * 撃破とドロップ。
     *
     * ドロップは MONITOR 時点の {@code getDrops()}——他のプラグインが足し引きした最終の中身。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDeath(EntityDeathEvent event) {
        LivingEntity entity = event.getEntity();
        if (entity instanceof Player) {
            return; // プレイヤーの死は onPlayerDeath。落とした持ち物は記録しない
        }
        String world = entity.getWorld().getName();
        if (!runLog.tracks(world)) {
            return;
        }
        String mob = mobId(entity);
        Player killer = entity.getKiller();
        UUID killerId = killer == null ? null : killer.getUniqueId();
        runLog.kill(world, killerId, mob);

        List<RunLog.Item> items = new ArrayList<>();
        for (ItemStack stack : event.getDrops()) {
            if (stack == null || stack.getType().isAir() || stack.getAmount() <= 0) {
                continue;
            }
            items.add(new RunLog.Item(stack.getType().getKey().toString(), stack.getAmount()));
        }
        runLog.drop(world, mob, items);
    }

    /** 敵の id。バニラの種類。表示名は名札で書き換えられるので使わない。 */
    static String mobId(Entity entity) {
        return entity.getType().getKey().toString();
    }
}
