# Google 後台：雲端同步＋電腦後台

資料全部在你自己的 Google 帳號裡，不用另外付費。原本的網站填單不受影響。

## 安裝（已經有「網站聯動」後台的人）

1. 用電腦打開 [script.google.com](https://script.google.com)，進入原本的後台專案。
2. 打開原本的 `程式碼.gs`，**不要整份換掉**（裡面有你的店名和金鑰），只加兩行：
   - 在 `function doGet(e)` 裡，`if (p.action === 'slots')` 的**上面**加：
     ```js
     if (p.page === 'admin') return adminPage_();
     ```
   - 在 `function doPost(e)` 裡，`if (body.action === 'book')` 的**上面**加：
     ```js
     if (body.action === 'cloud') return json(cloudPost_(body));
     ```
3. 左邊「檔案」按 **＋ → 指令碼**，取名 `Cloud`，貼上 [Cloud.gs](Cloud.gs) 整份。
4. 再按 **＋ → HTML**，取名 `Admin`，貼上 [Admin.html](Admin.html) 整份。按儲存。
5. 上方選 `安裝雲端後台`，按「執行」，照畫面授權。
6. 更新手機和網站用的部署：**部署 → 管理部署作業 → 鉛筆 → 版本選「新版本」→ 部署**。網址不會變。
7. 新增電腦後台的部署：**部署 → 新增部署作業 → 網頁應用程式**，執行身分選「我」，存取權選「**只有我自己**」。
   複製網址，後面加上 `?page=admin`，就是電腦後台，加到書籤。

> 第 7 步一定要選「只有我自己」。選錯也打不開後台（程式會再檢查一次帳號），但請不要依賴這一層。

## 連接手機

1. 手機瀏覽器登入同一個 Google 帳號，打開電腦後台的網址 → 設定 → 填手機名稱 → 產生配對碼 → 複製。
2. 冷氣師傅助手 App → ⚙︎ 設定 → 先按「匯出備份」留一份 → 「雲端同步」貼上配對碼 → 開始同步。

## 給開發者

- `Admin.html` 是組出來的，請改 `admin.src.html`，再執行 `node backend/build-admin.mjs`。
- 測試：`node test/cloud.test.mjs`（模擬 Google 環境，需要 playwright-core 和 Chrome）。
