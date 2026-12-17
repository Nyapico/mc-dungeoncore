package dungeoncore.db;

/** dungeon_instances の 1 行。枠そのもの。 */
public final class Instance {

    /** 生成済みだが、まだ誰にも割り当てていない。ここから claim される。 */
    public static final String STATE_FREE = "free";
    /** パーティに割り当て済み。プレイヤーが向かっている、または中にいる。 */
    public static final String STATE_RUNNING = "running";
    /** 撤収中。ワールドの unload とフォルダ削除が終わるまでの間。 */
    public static final String STATE_CLEANUP = "cleanup";

    public final long id;
    public final String node;
    public final String worldName;
    public final String state;
    public final String partyId;
    public final String dungeonType;
    public final long seed;

    public Instance(long id, String node, String worldName, String state,
                    String partyId, String dungeonType, long seed) {
        this.id = id;
        this.node = node;
        this.worldName = worldName;
        this.state = state;
        this.partyId = partyId;
        this.dungeonType = dungeonType;
        this.seed = seed;
    }

    @Override
    public String toString() {
        return "Instance{id=" + id + ", node=" + node + ", world=" + worldName
                + ", state=" + state + ", party=" + partyId + ", type=" + dungeonType + "}";
    }
}
