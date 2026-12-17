package dungeoncore.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * 枠の台帳。
 *
 * このクラスのメソッドはすべてブロックする。呼ぶ側が非同期スレッドに逃がすこと。
 * メインスレッドから呼ぶと、DB が詰まった瞬間にサーバーごと止まる。
 */
public final class InstanceRepository {

    private final Logger log;
    private final String url;
    private final String user;
    private final String password;
    private final String table;

    private Connection connection;

    public InstanceRepository(Logger log, String host, int port, String database,
                              String user, String password, String table) {
        this.log = log;
        // useSSL=false は同一ホスト内の通信を前提にしている。外に出すなら見直すこと。
        this.url = "jdbc:mysql://" + host + ":" + port + "/" + database
                + "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8";
        this.user = user;
        this.password = password;
        // テーブル名は識別子なのでプレースホルダにできない。config 由来の値をそのまま
        // 埋めるため、英数字とアンダースコア以外を弾いておく。
        if (!table.matches("[A-Za-z0-9_]+")) {
            throw new IllegalArgumentException("table 名に使えない文字が含まれています: " + table);
        }
        this.table = table;
    }

    /** 接続を張る。既に生きていれば使い回す。 */
    private synchronized Connection conn() throws SQLException {
        if (connection == null || !connection.isValid(3)) {
            if (connection != null) {
                try {
                    connection.close();
                } catch (SQLException ignored) {
                    // 張り直すだけなので、閉じ損ねは無視してよい
                }
            }
            connection = DriverManager.getConnection(url, user, password);
        }
        return connection;
    }

    public void close() {
        synchronized (this) {
            if (connection != null) {
                try {
                    connection.close();
                } catch (SQLException e) {
                    log.warning("MySQL の切断に失敗しました: " + e.getMessage());
                }
                connection = null;
            }
        }
    }

    /** テーブルが無ければ作る。hub / node のどちらから呼ばれても同じ結果になる。 */
    public void ensureSchema() throws SQLException {
        String ddl = "CREATE TABLE IF NOT EXISTS " + table + " ("
                + "  id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                + "  node VARCHAR(32) NOT NULL,"
                + "  world_name VARCHAR(64) NOT NULL,"
                + "  state VARCHAR(16) NOT NULL,"
                + "  party_id VARCHAR(64) NULL,"
                + "  dungeon_type VARCHAR(32) NULL,"
                + "  seed BIGINT NOT NULL,"
                + "  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,"
                + "  heartbeat_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,"
                + "  UNIQUE KEY uk_node_world (node, world_name),"
                // party_id は「1 パーティ 1 枠」を DB 側で保証するための一意制約。
                // 解放時に NULL へ戻す。MySQL の UNIQUE は NULL を重複扱いしないので、
                // 空き枠がいくつあっても衝突しない。
                + "  UNIQUE KEY uk_party (party_id),"
                + "  KEY idx_state (state, node)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4";
        try (Statement st = conn().createStatement()) {
            st.executeUpdate(ddl);
        }
    }

    /** 生成し終わった空きワールドを枠として登録する。 */
    public long insertFree(String node, String worldName, String dungeonType, long seed) throws SQLException {
        String sql = "INSERT INTO " + table + " (node, world_name, state, party_id, dungeon_type, seed)"
                + " VALUES (?, ?, '" + Instance.STATE_FREE + "', NULL, ?, ?)";
        try (PreparedStatement ps = conn().prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, node);
            ps.setString(2, worldName);
            ps.setString(3, dungeonType);
            ps.setLong(4, seed);
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                return rs.next() ? rs.getLong(1) : -1L;
            }
        }
    }

    /**
     * 空き枠を 1 つだけ、パーティに割り当てる。
     *
     * UPDATE ... LIMIT 1 が行ロックを取るので、hub が複数あっても同じ枠を二重に
     * 掴むことはない。party_id の UNIQUE 制約が「1 パーティ 1 枠」を保証する。
     *
     * @return 掴めた枠。空きが無ければ null
     */
    public Instance claimFree(String partyId, String dungeonType) throws SQLException {
        Instance already = findByParty(partyId);
        if (already != null) {
            // 既に入場済み。二重入場は認めず、今の枠をそのまま返す。
            return already;
        }

        String sql = "UPDATE " + table
                + " SET state='" + Instance.STATE_RUNNING + "', party_id=?, heartbeat_at=CURRENT_TIMESTAMP"
                + " WHERE state='" + Instance.STATE_FREE + "'"
                + "   AND (dungeon_type IS NULL OR dungeon_type=?)"
                + " ORDER BY id LIMIT 1";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            ps.setString(1, partyId);
            ps.setString(2, dungeonType);
            if (ps.executeUpdate() == 0) {
                return null;
            }
        }
        return findByParty(partyId);
    }

    public Instance findByParty(String partyId) throws SQLException {
        String sql = "SELECT * FROM " + table + " WHERE party_id=? LIMIT 1";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            ps.setString(1, partyId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? read(rs) : null;
            }
        }
    }

    public List<Instance> listByNode(String node) throws SQLException {
        String sql = "SELECT * FROM " + table + " WHERE node=? ORDER BY id";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            ps.setString(1, node);
            try (ResultSet rs = ps.executeQuery()) {
                List<Instance> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(read(rs));
                }
                return out;
            }
        }
    }

    public int countByNodeAndState(String node, String state) throws SQLException {
        String sql = "SELECT COUNT(*) FROM " + table + " WHERE node=? AND state=?";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            ps.setString(1, node);
            ps.setString(2, state);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    public void markCleanup(long id) throws SQLException {
        String sql = "UPDATE " + table + " SET state='" + Instance.STATE_CLEANUP + "', party_id=NULL WHERE id=?";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            ps.setLong(1, id);
            ps.executeUpdate();
        }
    }

    public void delete(long id) throws SQLException {
        try (PreparedStatement ps = conn().prepareStatement("DELETE FROM " + table + " WHERE id=?")) {
            ps.setLong(1, id);
            ps.executeUpdate();
        }
    }

    /** 台ごと消す。node の起動時に、前回の残骸を台帳から落とすために呼ぶ。 */
    public int deleteAllForNode(String node) throws SQLException {
        try (PreparedStatement ps = conn().prepareStatement("DELETE FROM " + table + " WHERE node=?")) {
            ps.setString(1, node);
            return ps.executeUpdate();
        }
    }

    /** 自分の台の枠が生きていることを台帳に示す。 */
    public void heartbeat(String node) throws SQLException {
        String sql = "UPDATE " + table + " SET heartbeat_at=CURRENT_TIMESTAMP WHERE node=?";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            ps.setString(1, node);
            ps.executeUpdate();
        }
    }

    /**
     * heartbeat が途切れた枠を消す。
     *
     * これが無いと、台が落ちたときに枠が running のまま残り続けて、空きが尽きる。
     * 台は起動時に自分の行を全部消すので、消しすぎても実害は無い。
     *
     * @return 消した件数
     */
    public int reclaimStale(int timeoutSeconds) throws SQLException {
        String sql = "DELETE FROM " + table
                + " WHERE heartbeat_at < (CURRENT_TIMESTAMP - INTERVAL ? SECOND)";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            ps.setInt(1, timeoutSeconds);
            return ps.executeUpdate();
        }
    }

    private Instance read(ResultSet rs) throws SQLException {
        return new Instance(
                rs.getLong("id"),
                rs.getString("node"),
                rs.getString("world_name"),
                rs.getString("state"),
                rs.getString("party_id"),
                rs.getString("dungeon_type"),
                rs.getLong("seed"));
    }
}
