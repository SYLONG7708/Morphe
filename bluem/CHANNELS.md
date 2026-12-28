# 藍色 M 車機更新

新機使用同一組主程式和 MicroG。安裝時不必選車型。系統 WebView 由車機的實際提供者負責，不能把相同版本強裝到所有車機。

| 檔案 | 用途 |
| --- | --- |
| [一般車機](../channels/blue-m-general.json) | 7862、7870、7865、9863、825 及無法精確辨識的其他機型 |
| [賓士高通](../channels/blue-m-gt6.json) | GT6、GT6H、GT6-CAR、符合 KSW 平台與晶片條件的機型 |
| [桌面安裝組](../channels/blue-m-current.json) | 同一次驗證的兩個 APK，供新機安裝 |
| [舊版過渡入口](../channels/blue-m-stable.json) | 保留 2026100950，舊客戶先取得能辨識新套件名稱和分組的更新程式 |

## 發布方式

在 [rollout.json](rollout.json) 針對 general 與 gt6 個別調整。paused 設為 true 會暫緩該組的升級。hold_models 可指定機型。delay_minutes 是自簽署清單發布起的等待分鐘數，出廠時間有誤時先連網校時。兩組使用相同簽章與 APK，獨立的簽署清單控制放行。簽署依賴 GitHub Actions，請勿手改 channels 裡的輸出檔。

目前一般車機先行，賓士高通延後 10 分鐘。要暫停 7862，可將 general 的 hold_models 改為 ["7862"]。只有 ums512 主板標示且無法確認是 7862 或 7865 時，任一型號暫停都會保留原版。舊版本分流前仍可收到過渡版，已安裝的版本不自動降版。暫緩不能撤回已交給 Android 的安裝。離線、已下載或已快取時，政策需等下一次成功取得清單才生效。若暫緩某組，也應避免把最新桌面安裝組裝到該組。

更新檢查每五分鐘排程一次，另支援經授權的 repository_dispatch 事件 bluem-stable-upstream 及手動執行。排隊、上游可用性、下載、驗證及 GitHub 快取都會影響延遲。同一來源指紋不重複建置。通過驗證後先發布 APK，再以單一提交更新清單。測試失敗時保留已發布版本。建置通過不代表所有車機的實體播放都已驗收。

## 過渡與驗收

MicroG 8 使用 app.morphe.android.gms。過渡版先確認相符的新服務，再更新主程式。保留 app.revanced.android.gms，勿清除使用者資料。依 Android 提示完成安裝、背景執行與必要的登入。若舊版只更新一次，請再開啟更新中心檢查後續版本。

交機前確認正式簽章、兩個 APK 的 SHA-256、實際車機 WebView、兩分鐘以上連播、暫停續播、換片、切到原廠桌面後再返回。安裝新 WebView 前先確認系統提供者及 Android 版本，並停止播放。

