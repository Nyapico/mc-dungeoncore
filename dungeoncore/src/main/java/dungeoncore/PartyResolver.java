package dungeoncore;

import org.bukkit.entity.Player;

/**
 * 「このプレイヤーはどのパーティか」を答える役。
 *
 * dungeoncore はパーティの概念を持たない。枠を 1 パーティに 1 つ割り当てるための
 * 識別子だけを必要としている。パーティプラグインが入ったら
 * {@link DungeonCoreMain#setPartyResolver(PartyResolver)} で差し替えること。
 */
@FunctionalInterface
public interface PartyResolver {

    /** 既定。パーティを考えず、1 人 1 枠として扱う。 */
    PartyResolver SOLO = player -> player.getUniqueId().toString();

    /** 同じパーティのプレイヤーには、必ず同じ文字列を返すこと（64 文字以内）。 */
    String partyIdOf(Player player);
}
