# Lemonade・Strata・Ollamaの共通GPU制御

3サービスの公開ポートでHTTPとWebSocketを受け、GPUを使う要求を共通のFIFOキューに通します。要求は生成・モデル読み込み・ストリーミングが終了するまで利用権を持ちます。別サービスの要求は先行処理を待ち、公式APIで旧モデルのアンロード完了を確認してから開始します。同一サービスの生成も直列化します。

| サービス | 公開ポート | 本体のローカル専用ポート |
| --- | --- | --- |
| Lemonade | 13305、WebSocket 9000 | 23305、専用WebSocket 19000 |
| Strata | 18080 | 28080 |
| Ollama | 11434 | 21434 |

モデル一覧やヘルスチェック、ログ購読は生成待ちをしません。Realtime WebSocketは接続中に利用権を持ちます。モデル解放だけの要求は他サービスへの切り替えを起こしません。APIキーと応答形式は本体へ引き継ぎ、推論サービスや選択モデルの代替は行いません。

クライアント中断時には上流接続を閉じ、モデルの解放を確認するまで次の生成を止めます。モデル一覧が空になった後も、AMD KFDとcgroupで旧サービスのGPUプロセスが終了したことを確認します。ドライバーのメモリ解放が遅れる場合も必要な空き容量まで待ちます。解放や状態確認に失敗した場合はエラーにして、GPU利用を重ねません。処理中の状態はディスクに記録し、ゲートウェイが異常終了した後も解放確認から再開します。別プロセスのゲートウェイ起動もファイルロックで拒否します。

Lemonadeが生成中・準備中・モデル固定中の場合には一方的に解放しません。非同期ジョブもqueued/runningの間は切り替えを拒否し、まだモデルをロードしていない待機中のジョブも保護します。ジョブの状態取得・中断・一時停止は継続して使えます。公開APIを通るStrata・Ollamaの生成はゲートウェイが処理中と追跡します。本体のローカル専用ポートは管理用です。クライアントやCodexから本体へ直接生成を送らず、公開ポートを使ってください。

## 設定と導入

`install.py`はこのPCの既存構成用です。配置先は`/opt/lami-gpu-gateway`、サービスは`lami-gpu-gateway.service`、状態は`/var/lib/lami-gpu-gateway`です。APIキーが必要な本体には`config.json`の各サービスの`api_key`を登録します。既存のモデル、モデルファイル、量子化・コンテキスト設定には触れません。

```sh
sudo python3 tools/gpu_gateway/install.py --action install
```

本番の切り替え前に全サービスの処理完了を確認し、モデルを解放します。Lemonadeの`websocket_port`を19000へ保存し、StrataのComposeのポートを`127.0.0.1:28080:8080`、`cgroup_parent`を`lami-gpu-strata.slice`にします。systemdを再読み込みしてLemonade・OllamaとStrataを再起動し、本体のローカル待受を確認してからゲートウェイを起動します。既存のCodex接続で`gpu_memory_guard`を設定している場合は、共通ゲートウェイのモデル別`min_free_mib`へ移します。切り替え前にCodex側で空き容量を判定すると、旧モデルを解放する前に失敗するためです。

Lemonadeの`allowed_origins`には公開側Web UIのOriginを登録します。公開側Web UIのOriginと、ローカルで利用する`http://127.0.0.1:13305`、`http://localhost:13305`を登録します。本体がローカル専用になっても、公開Web UIからのWebSocketログ購読を維持するためです。別のOriginは引き続き拒否します。

```sh
systemctl status lami-gpu-gateway.service
curl -fsS http://127.0.0.1:13305/_gpu/status
journalctl -u lami-gpu-gateway.service
```

状態APIはPC内部からだけ読めます。ログにはサービス名と利用権の取得・解放だけを記録し、プロンプト・生成内容・認証ヘッダー・URLクエリを記録しません。メモリ不足の条件は`gpu_device`と各サービスの`min_free_mib`で設定します。他のGPUアプリケーションは停止しません。

待ち時間は`queue_timeout_seconds`、上流の読み込み待ちは`upstream_timeout_seconds`で設定し、既定は120秒と1800秒です。待ち行列の上限は64要求で、`max_queue`から変更できます。

本体はローカル専用なのでLemonade本体のUDP広告を無効にします。CLIやトレイの接続先は公開側の13305番を明示してください。ブラウザやAndroidの既存URLは引き続き使えます。待受先を変更する`/internal/set`は公開側から拒否し、運用設定を通して管理します。

## 検証

```sh
python3 -m unittest discover -s tools/gpu_gateway -p 'test_*.py'
```

同時要求の直列化、生成中の保護、中断後の解放確認、異常終了からの回復、状態取得失敗時の停止、メタデータ取得とストリーミングを検証します。実環境では3サービス間を順番に切り替え、他2サービスのロード済みモデルが空であることと実際の生成完了を確認します。

解放は[LemonadeのAPI](https://lemonade-server.ai/docs/)、[llama-swapのアンロードAPI](https://github.com/mostlygeek/llama-swap#features)、[Ollamaの`keep_alive`](https://docs.ollama.com/api/generate)を使い、[Ollamaの実行中モデル一覧](https://docs.ollama.com/api/ps)などで完了を確認します。

## 戻し方

ゲートウェイを停止してから、`install.py --action rollback`で追加したsystemd設定を戻します。LemonadeのWebSocket設定、StrataのCompose、Codexの事前メモリ確認を導入前のバックアップへ戻し、systemdの再読み込みと各サービスの再起動を行います。サービスを戻す際も生成中でないことを確認してください。
