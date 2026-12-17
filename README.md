# dungeoncore

ダンジョンの**インスタンス基盤**。ダンジョンの中身は作らない。

空のワールドを用意して、枠を数えて、プレイヤーを送り届けて、終わったら片付ける。
中身（ランダム配置のダンジョン）は別プラグインが `DungeonBuildRequestEvent` を受けて組み立てる。

## 構成

同じ jar を全台に入れ、`config.yml` の `role` で振る舞いを切り替える。

| role | 入れるサーバー | やること |
|---|---|---|
| `hub` | `dh` | 入場受付。空き枠を確保してプレイヤーを node へ送る |
| `node` | `dun1`〜`dun5` | ワールドの生成・破棄、空き枠の維持、到着したプレイヤーの落とし込み |

台を増やすときは `dun6` を立てて `velocity.toml` に足し、`node-name: dun6` で起動するだけ。
**hub 側の設定は変えなくてよい。** どの台に送るかは台帳が決めるため。

## ウォームスタンバイ

`warm-standby` の数だけ「生成済みで空のダンジョン」を常に持っておく。
パーティが来たら即入場でき、生成は裏で走る。

`0` にすると入場のたびに生成が走り、**その間その台の全パーティがラグる**。
ランダム生成は重いので、ここを削らないこと。

## 枠の台帳（`dungeon_instances`）

hub と node が同じテーブルを見る。空き枠の確保は
`UPDATE ... WHERE state='free' ORDER BY id LIMIT 1` の行ロックで直列化しているので、
hub が複数あっても同じ枠を二重に掴まない。`party_id` の UNIQUE が「1 パーティ 1 枠」を保証する。

| 列 | 意味 |
|---|---|
| `node` | どの台の枠か（`dun1`〜） |
| `world_name` | `dgn_<node>_<seed36>` |
| `state` | `free` / `running` / `cleanup` |
| `party_id` | 割り当て先。空き枠は NULL |
| `dungeon_type` | 種類。NULL なら種類を問わない |
| `seed` | 同じ seed からは同じダンジョンが出ること（再現用） |
| `heartbeat_at` | node が 30 秒ごとに更新 |

### 落ちた台の始末

node は 30 秒ごとに `heartbeat_at` を更新する。`heartbeat-timeout-seconds` を過ぎた枠は
hub が台帳から消す。これが無いと `running` のまま枠を占有し続け、やがて誰も入れなくなる。

node は起動時に **自分の行を全部消し、`dgn_` で始まるワールドフォルダも全部消す**。
落ちたあとのワールドは中身が無効なので残す意味が無く、放っておくとディスクが埋まる。

## 中身プラグイン側の実装

`DungeonBuildRequestEvent` を受けて、次の 4 つをやる。

1. イベントを受け取る
2. `setCompletion(future)` で、組み立て完了に解決する `CompletableFuture<Boolean>` を渡す
3. 組み立てが終わったら `world.setSpawnLocation(...)` で入場地点を決める
4. future を `true` で完了させる（失敗なら `false` → dungeoncore がワールドを破棄する）

future を渡さなかった場合は「中身の担当が居ない」とみなし、落ちないだけの仮の足場を敷く。
器だけの動作確認はこの経路になる。

**ブロックの設置はメインスレッドで行うこと。** 組み立ての計算だけを非同期に逃がし、
設置は数 tick に分割して投入する。ここを守らないと、1 インスタンスの生成が
その台の全パーティを巻き込んで固める。

## パーティ

dungeoncore はパーティの概念を持たない。枠を割り当てる識別子だけを使う。
既定は 1 人 1 枠。パーティプラグインが入ったら
`DungeonCoreMain#setPartyResolver` で差し替える。

## 入場アイテムの消費

**`HubService#enter` を呼ぶ前に、呼び出し側で消費を済ませておくこと。**
枠を掴んでからアイテムを消すと、その間に落ちた場合に枠だけが残る。
掴めなかったときはアイテムを返すこと。

## 一緒に入れるもの / 入れてはいけないもの

**入れる**（main と同じ MySQL 設定にして、お金だけ共有する）
`ExcellentEconomy` / `VaultUnlocked` / `nightcore`

**入れる**（Dungeon 群の中だけで持ち物を共有する）
`MySqlPlayerBridge` — ただし `mysql.yml` の `main-table-name` を
`dungeon_player_data` にして、main/hub/sigen の `player_data` と分けること。
`config.yml` の `vaultEconomy` は **false**（main と同じ）。
`dh` は既定データの発生源なので該当オプションを false、`dun*` は true。

**入れてはいけない**
`domeconomy`（ATM・物理紙幣）、`QuickShop`、`AuctionHouse`、その他の換金手段。

> Dungeon 群では持ち物が MySqlPlayerBridge の同期対象、お金は ExcellentEconomy の
> 同期対象で、**同期の経路が別**。両者をまたぐ変換（アイテム⇄お金）ができると、
> サーバー間の往復で片方だけが巻き戻り、複製になる。
> ダンジョンは出入りが常態なので、往復の敷居は当時より遥かに低い。
> **報酬はアイテムで渡し、換金は main 側でだけ行うこと。**

## ビルド

```bash
bash build.sh          # dist/dungeoncore-<version>.jar
```

`Material` を参照するので guava が要る（NationSystem/libs には無い。3 番目で拾う）。

## コマンド

```
/dungeon enter [type]   入場（hub でのみ）
/dungeon leave          枠を解放して hub へ戻る
/dungeon status         この台の枠の一覧（要 OP / dungeoncore.admin）
/dungeon reclaim        応答の無い枠を回収（hub でのみ、要 OP）
```
