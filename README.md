# BlueMap Last Death Marker
プレイヤーごとに「最後に死んだ地点」を BlueMap にマーカー表示する、サーバー専用の NeoForge 1.21.1 mod。

- 1 人につき最後の 1 か所だけ表示（死ぬたびに上書き）
- 記録はワールドフォルダの `lastdeath.json` に保存され、再起動後も残る
- マーカーセット名「最後の死亡地点」。BlueMap 上で表示 / 非表示を切り替え可能
- 死んだディメンションに対応する BlueMap のマップにだけ表示
- 必須: BlueMap（NeoForge 版）。クライアントには入れなくてよい

## ビルド
`./gradlew build` → `build/libs/lastdeath-<version>.jar`
