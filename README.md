# 冷氣師傅助手（免 Root）

給冷氣師傅用的現場工具 App。資料預設只存在手機裡；開啟雲端同步後，會存到你自己的 Google 雲端硬碟。

| 功能 | 說明 |
|---|---|
| 🧾 報價單 | 參考 Invoice Bee：估價單一鍵轉請款單、客戶手寫簽名、現場照片、分享圖片／PDF 到 LINE、記錄收款並開收據、逾期提醒、本月收款統計 |
| 📐 勘查估價 | 填銅管長度、配線、機架、排水泵等，自動算追加冷媒量和價格，一鍵轉成估價單；附坪數試算 |
| 📅 排進日曆 | 需求單一鍵排進 Google 日曆（標題含客戶與機型、附 Google 地圖導航連結），撞期時建議下一個空檔；也有一鍵導航按鈕 |
| 🔔 保養提醒 | 每位客戶每台冷氣分開記，自動算下次保養日，到期前 7 天通知，一鍵傳 LINE 提醒客戶 |
| 🔎 故障碼 | 內建大金常見碼、離線搜尋、自己累積筆記；AI 文字查詢或拍面板／燈號辨識 |
| 📞 報修自動整理 | 在「需求單」貼上客戶簡訊／LINE、或用鍵盤語音口述通話內容，自動抓出姓名、電話、地址、預約時間、品牌型號、故障碼和問題，直接變成需求單（可估價、存客戶、導航）；錄音檔可用 Gemini 轉文字後一起整理 |
| 🎧 聲音診斷 | 錄 10 秒機器聲音，本機頻譜分析（標出峰值頻率）＋ Gemini AI 判讀可能故障 |
| ☁️ 雲端同步＋電腦後台 | 選用。資料同步到自己的 Google 雲端硬碟，電腦上可以查客戶、打報價、存 PDF、標記收款、看整週行程；換手機抓得回來，每天自動備份。安裝方式見 [backend/README.md](backend/README.md) |

## 安裝

介紹與教學：https://steve19860004.github.io/timeline-macrodroid-guide/aircon.html

客戶冷氣問題填寫單：https://steve19860004.github.io/timeline-macrodroid-guide/acform.html

到 [Releases](../../releases) 下載最新的 `aircon-pro.apk` 安裝。
每次 push 到 `main`，GitHub Actions 會自動打包新版。

APK 使用 repo 內固定的 `aircon-debug.keystore` 簽章，所以更新時直接覆蓋安裝，資料不會不見。
（這是除錯用金鑰，只適合自己側載，不要拿來上架。）

## AI 功能

故障碼 AI 查詢與聲音診斷使用 Google Gemini API。到 Google AI Studio 申請金鑰後，填在 App 的 ⚙︎ 設定。

## 授權

GPL-3.0-or-later。與 Invoice Bee 無關，僅參考其功能概念。
