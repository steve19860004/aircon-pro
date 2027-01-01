/**
 * 冷氣師傅助手 雲端同步＋電腦後台（Google Apps Script，第二個檔案）
 * 資料存在你自己的 Google 雲端硬碟：一份試算表（文字資料）＋一個資料夾（照片）。
 * 放法：在原本的專案按「＋ → 指令碼」，取名 Cloud，貼上這整份；再按「＋ → HTML」，取名 Admin，貼上 Admin.html。
 * 原本的 程式碼.gs 只要在 doGet、doPost 各加一行（見 backend/README.md）。
 *
 * 安全：
 * - 手機用配對產生的專屬金鑰；後台只存金鑰的雜湊值，可以隨時停用某一支手機。
 * - 電腦後台的每個函式都會先檢查是不是擁有者本人的 Google 帳號（owner_）。
 * - 名稱結尾是 _ 的函式，網頁端呼叫不到。
 */
const CLOUD_VER = 1;
const KINDS_ = ['quotes', 'customers', 'reports', 'reqs', 'codes', 'settings', 'prices'];
const KIND_NAME_ = { quotes: '單據', customers: '客戶', reports: '工作報告', reqs: '需求單', codes: '故障碼筆記', settings: '店家資料', prices: '價格表' };
const CH_ = 45000, NCH_ = 6;                       // 一格最多 5 萬字，長資料拆成最多 6 格
const DATA_HEAD_ = ['編號', '版本', '已刪除', '更新時間', '來源', '種類', '名稱'].concat(Array.from({ length: NCH_ }, (_, i) => '資料' + (i + 1)));
const META_ = 5, J0_ = 8;                          // 前 5 欄是同步用；資料從第 8 欄開始
const KEEP_DAYS_ = 30;

function prop_(k, v) { const p = PropertiesService.getScriptProperties(); if (v === undefined) return p.getProperty(k); if (v === null) p.deleteProperty(k); else p.setProperty(k, String(v)); return v; }
function sha_(s) { return Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, s, Utilities.Charset.UTF_8).map(b => ((b + 256) % 256).toString(16).padStart(2, '0')).join(''); }
function locked_(fn) {
  const lock = LockService.getScriptLock();
  if (!lock.tryLock(25000)) return { ok: false, busy: true, error: '後台忙碌中，等一下會自動再試' };
  try { return fn(); } finally { lock.releaseLock(); }
}

// ---------- 檔案位置 ----------
function root_() {
  const id = prop_('C_ROOT'); if (id) { try { const f = DriveApp.getFolderById(id); if (!f.isTrashed()) return f; } catch (e) {} }
  const f = DriveApp.createFolder(SHOP_NAME + ' App 雲端資料'); prop_('C_ROOT', f.getId()); return f;
}
function sub_(key, name) {
  const id = prop_(key); if (id) { try { const f = DriveApp.getFolderById(id); if (!f.isTrashed()) return f; } catch (e) {} }
  const f = root_().createFolder(name); prop_(key, f.getId()); return f;
}
function book_() {
  const id = prop_('C_BOOK');
  if (id) {
    // 資料表不見了一定要停下來，不能自動開一份空的，不然會被當成「全部刪掉」
    let ss; try { ss = SpreadsheetApp.openById(id); if (DriveApp.getFileById(id).isTrashed()) throw 0; } catch (e) { throw new Error('找不到雲端資料表，可能被移到垃圾桶。請到 Google 雲端硬碟的垃圾桶還原「App 資料」'); }
    return ss;
  }
  const ss = SpreadsheetApp.create('App 資料（請不要手動修改）');
  DriveApp.getFileById(ss.getId()).moveTo(root_());
  const a = ss.getSheets()[0].setName('資料'); a.getRange(1, 1, 1, DATA_HEAD_.length).setValues([DATA_HEAD_]); a.setFrozenRows(1);
  const b = ss.insertSheet('照片'); b.getRange(1, 1, 1, 4).setValues([['編號', '檔案', '類型', '大小']]); b.setFrozenRows(1);
  prop_('C_BOOK', ss.getId()); prop_('C_REV', 0);
  return ss;
}

// ---------- 資料讀寫 ----------
function split_(s) { const out = []; for (let i = 0; i < NCH_; i++) { const p = s.slice(i * CH_, (i + 1) * CH_); out.push(p ? '~' + p : ''); } return out; }   // 開頭加 ~，試算表才不會把它當公式或數字
function join_(cells) { return cells.map(c => String(c || '').slice(1)).join(''); }
function label_(kind, d) { const n = kind === 'quotes' ? [d.no, d.cName] : kind === 'customers' ? [d.name] : kind === 'reports' ? [d.date, d.cName] : kind === 'reqs' ? [d.got, d.o && d.o.name] : kind === 'codes' ? [d.b, d.c] : [KIND_NAME_[kind]]; return ' ' + n.filter(Boolean).join(' ').slice(0, 80); }
function meta_(sh) { const n = sh.getLastRow() - 1; return n > 0 ? sh.getRange(2, 1, n, META_).getValues() : []; }
function rec_(m, json) { return { k: String(m[0]), rev: Number(m[1]), del: m[2] === 1 || m[2] === '1', at: Number(m[3]), by: String(m[4]), data: json }; }
/** 讀指定列（index 從 0 起算）的內容；很多列時一次整段讀，比較快 */
function readRows_(sh, meta, idx) {
  if (!idx.length) return [];
  if (idx.length <= 8) return idx.map(i => rec_(meta[i], join_(sh.getRange(i + 2, J0_, 1, NCH_).getValues()[0])));
  const lo = idx[0], all = sh.getRange(lo + 2, J0_, idx[idx.length - 1] - lo + 1, NCH_).getValues();
  return idx.map(i => rec_(meta[i], join_(all[i - lo])));
}

/**
 * 同步核心（手機和電腦後台共用）。呼叫前要先拿到鎖。
 * changes: [{k:'quotes:abc', base:他最後看到的版本, del, data:JSON 字串}]
 * 雲端版本比 base 新、而且內容不同 → 不寫入，放進 conflicts 讓人選，絕不偷偷蓋掉。
 */
function syncCore_(since, changes, by) {
  const ss = book_(), sh = ss.getSheetByName('資料');
  let rev = Number(prop_('C_REV') || 0);
  since = Number(since) || 0; changes = changes || [];
  if (since > rev) since = 0;                          // 資料表換過或還原過：整份重抓
  if (!changes.length && since === rev) return { ok: true, rev, applied: [], conflicts: [], changes: [] };
  const meta = meta_(sh), pos = {}; meta.forEach((m, i) => pos[String(m[0])] = i);
  const applied = [], conflicts = [], rejected = [], ups = [], adds = [], mine = {};
  const hit = changes.filter(c => pos[c.k] !== undefined).map(c => pos[c.k]).sort((a, b) => a - b).filter((v, i, a) => !i || a[i - 1] !== v);
  const curs = {}; readRows_(sh, meta, hit).forEach(r => curs[r.k] = r);
  let next = rev; const now = Date.now();
  changes.forEach(c => {
    const kind = String(c.k).split(':')[0], cur = curs[c.k]; let d = null;
    if (KINDS_.indexOf(kind) < 0 || !/^[a-z]+:[\w-]{1,80}$/.test(c.k) || mine[c.k]) return rejected.push({ k: c.k, error: '格式不對' });
    const js = c.del ? (cur ? cur.data : '{}') : String(c.data || '');
    try { d = JSON.parse(js); } catch (e) { return rejected.push({ k: c.k, error: '內容讀不懂' }); }
    if (js.length > CH_ * NCH_) return rejected.push({ k: c.k, error: '這筆內容太長' });
    if (cur && cur.del === !!c.del && (c.del || cur.data === js)) { applied.push({ k: c.k, rev: cur.rev }); mine[c.k] = 1; return; }   // 重送：已經是這個內容
    if (!cur && c.del) { applied.push({ k: c.k, rev: 0 }); return; }
    if (cur && cur.rev > (Number(c.base) || 0)) { conflicts.push(cur); return; }
    next++; mine[c.k] = 1;
    const row = [c.k, next, c.del ? 1 : 0, now, clean(by, 30), KIND_NAME_[kind], label_(kind, d)].concat(split_(js));
    if (cur) ups.push([pos[c.k], row]); else adds.push(row);
    applied.push({ k: c.k, rev: next });
  });
  if (next > rev) {
    prop_('C_REV', next);                               // 先佔版本號再寫，中途斷掉也不會重複用到同一個號碼
    ups.forEach(([i, row]) => sh.getRange(i + 2, 1, 1, row.length).setValues([row]));
    if (adds.length) {
      const start = sh.getLastRow() + 1; if (sh.getMaxRows() < start + adds.length) sh.insertRowsAfter(sh.getMaxRows(), adds.length + 50);
      sh.getRange(start, 1, adds.length, adds[0].length).setValues(adds);
    }
    SpreadsheetApp.flush();
  }
  const idx = []; meta.forEach((m, i) => { if (Number(m[1]) > since && !mine[String(m[0])]) idx.push(i); });
  const out = readRows_(sh, meta, idx).sort((a, b) => a.rev - b.rev);
  out.forEach(r => { if (r.del) r.data = ''; });
  return { ok: true, rev: next, applied, conflicts, rejected, changes: out };
}

// ---------- 照片（用內容的雜湊值當編號，同一張不會存兩次） ----------
function photoIndex_() { const sh = book_().getSheetByName('照片'), n = sh.getLastRow() - 1, m = {}; if (n > 0) sh.getRange(2, 1, n, 3).getValues().forEach(r => m[String(r[0]).slice(1)] = { id: String(r[1]), mime: String(r[2]) }); return m; }
function needPhotos_(hs) { const m = photoIndex_(); return { ok: true, need: (hs || []).filter(h => /^[0-9a-f]{64}$/.test(h) && !m[h]) }; }
function putPhotos_(list) {
  const fo = sub_('C_PHOTOS', '照片'), m = photoIndex_(), rows = [], done = [], bad = [];
  (list || []).slice(0, 10).forEach(p => {
    const s = String(p.data || ''), t = s.match(/^data:(image\/[\w+.-]+);base64,/);
    if (!t || s.length > 12e6 || sha_(s) !== p.h) return bad.push(p.h);
    if (!m[p.h]) { const f = fo.createFile(Utilities.newBlob(Utilities.base64Decode(s.slice(t[0].length)), t[1], p.h.slice(0, 20) + (t[1] === 'image/png' ? '.png' : '.jpg'))); rows.push(['~' + p.h, f.getId(), t[1], s.length]); m[p.h] = 1; }
    done.push(p.h);
  });
  if (rows.length) {
    const r = locked_(() => { const sh = book_().getSheetByName('照片'), st = sh.getLastRow() + 1; if (sh.getMaxRows() < st + rows.length) sh.insertRowsAfter(sh.getMaxRows(), 200); sh.getRange(st, 1, rows.length, 4).setValues(rows); SpreadsheetApp.flush(); return { ok: true }; });
    if (!r.ok) return r;
  }
  return { ok: true, done, bad };
}
function getPhotos_(hs) {
  const m = photoIndex_(), out = {};
  (hs || []).slice(0, 10).forEach(h => { const p = m[h]; if (!p) return; try { out[h] = 'data:' + p.mime + ';base64,' + Utilities.base64Encode(DriveApp.getFileById(p.id).getBlob().getBytes()); } catch (e) {} });
  return { ok: true, photos: out };
}

// ---------- 手機入口（doPost 轉過來） ----------
function devices_() { try { return JSON.parse(prop_('C_DEV') || '[]'); } catch (e) { return []; } }
function cloudPost_(b) {
  const key = String(b.ckey || ''), h = key.length >= 40 ? sha_(key) : '', dev = h && devices_().find(d => d.h === h);
  if (!dev) return { ok: false, auth: false, error: '這支手機沒有配對，或已經被停用。請到電腦後台「設定」重新產生配對碼' };
  if (b.op === 'sync') {
    const r = locked_(() => syncCore_(b.since, b.changes, dev.name));
    if (r.ok && Date.now() - Number(prop_('C_SEEN_' + dev.id) || 0) > 3e5) prop_('C_SEEN_' + dev.id, Date.now());
    return r;
  }
  if (b.op === 'need') return needPhotos_(b.hs);
  if (b.op === 'put') return putPhotos_(b.photos);
  if (b.op === 'get') return getPhotos_(b.hs);
  if (b.op === 'ping' && /^https:\/\/script\.google\.com\/macros\/[\w\/.-]+\/exec$/.test(b.url || '')) prop_('C_URL', b.url);   // 記住手機用的網址，下一支手機的配對碼就能直接帶上
  if (b.op === 'ping') return { ok: true, ver: CLOUD_VER, name: dev.name };
  return { ok: false, error: 'unknown op' };
}

// ---------- 電腦後台 ----------
function isOwner_() { const me = Session.getEffectiveUser().getEmail(), you = Session.getActiveUser().getEmail(); return !!me && you === me; }
function owner_() { if (!isOwner_()) throw new Error('只有擁有者本人可以使用'); }
function adminPage_() {
  if (!isOwner_()) return ContentService.createTextOutput('這個頁面只有擁有者本人的 Google 帳號可以打開。\n如果你就是本人：請改用「只有我自己」那個部署的網址，並確認瀏覽器登入的是同一個 Google 帳號。');
  return HtmlService.createHtmlOutputFromFile('Admin').setTitle(SHOP_NAME + ' 後台').addMetaTag('viewport', 'width=device-width, initial-scale=1');
}
function adminSync(since, changes) { owner_(); return locked_(() => syncCore_(since, changes, '電腦後台')); }
function adminPhotos(hs) { owner_(); return getPhotos_(hs); }
function adminWeek(from) {
  owner_();
  if (!/^\d{4}-\d{2}-\d{2}$/.test(String(from))) throw new Error('日期格式不對');
  const a = new Date(from + 'T00:00:00+08:00'), f = (d, p) => Utilities.formatDate(d, TZ, p);
  return CalendarApp.getDefaultCalendar().getEvents(a, new Date(a.getTime() + 7 * 864e5)).map(e => {
    const all = e.isAllDayEvent(), s = all ? e.getAllDayStartDate() : e.getStartTime(), z = all ? new Date(e.getAllDayEndDate().getTime() - 1) : e.getEndTime();
    return { title: e.getTitle(), all, d: f(s, 'yyyy-MM-dd'), d2: f(z, 'yyyy-MM-dd'), s: f(s, 'HH:mm'), e: f(z, 'HH:mm'), loc: e.getLocation(), desc: String(e.getDescription() || '').slice(0, 1500) };
  });
}
function adminInfo() {
  owner_();
  const used = DriveApp.getStorageUsed(), limit = DriveApp.getStorageLimit();
  return { shop: SHOP_NAME, used, limit, folder: root_().getUrl(), devices: devices_().map(d => ({ id: d.id, name: d.name, at: d.at, seen: Number(prop_('C_SEEN_' + d.id) || 0) })), backups: backups_().slice(0, KEEP_DAYS_ + 5), auto: hasTrigger_(), lastErr: prop_('C_BKERR') || '' };
}
/** 產生配對碼：金鑰只顯示這一次，後台只留雜湊值 */
function adminPair(name) {
  owner_();
  return locked_(() => {
    const L = devices_(); if (L.length >= 10) return { ok: false, error: '最多 10 支手機，請先停用不用的' };
    const key = (Utilities.getUuid() + Utilities.getUuid()).replace(/-/g, ''), id = Utilities.getUuid().slice(0, 8);
    L.push({ id, name: clean(name, 20).replace(/^[=+\-@\s]+/, '') || '手機', h: sha_(key), at: Date.now() }); prop_('C_DEV', JSON.stringify(L));
    const u = prop_('C_URL');
    return { ok: true, code: 'ACSYNC:' + key + (u ? '.' + Utilities.base64EncodeWebSafe(u).replace(/=+$/, '') : ''), needUrl: !u };
  });
}
function adminUnpair(id) { owner_(); return locked_(() => { prop_('C_DEV', JSON.stringify(devices_().filter(d => d.id !== id))); prop_('C_SEEN_' + id, null); return { ok: true }; }); }

// ---------- 每日備份 ----------
function backups_() { const it = sub_('C_BACKUP', '每日備份').getFiles(), L = []; while (it.hasNext()) { const f = it.next(); if (/^備份 \d{4}-/.test(f.getName())) L.push({ id: f.getId(), name: f.getName(), at: f.getDateCreated().getTime() }); } return L.sort((a, b) => b.at - a.at); }
function makeBackup_(tag) {
  const r = locked_(() => { const id = book_().getId(); SpreadsheetApp.flush(); DriveApp.getFileById(id).makeCopy('備份 ' + Utilities.formatDate(new Date(), TZ, 'yyyy-MM-dd HH:mm') + (tag ? ' ' + tag : ''), sub_('C_BACKUP', '每日備份')); return { ok: true }; });
  if (!r.ok) throw new Error(r.error);
  const old = Date.now() - KEEP_DAYS_ * 864e5;
  backups_().slice(3).filter(b => b.at < old).forEach(b => DriveApp.getFileById(b.id).setTrashed(true));   // 至少留 3 份
}
function dailyBackup() { try { makeBackup_(); prop_('C_BKERR', null); } catch (e) { prop_('C_BKERR', Utilities.formatDate(new Date(), TZ, 'MM/dd HH:mm ') + e.message); throw e; } }
function hasTrigger_() { try { return ScriptApp.getProjectTriggers().some(t => t.getHandlerFunction() === 'dailyBackup'); } catch (e) { return false; } }
function adminBackup() { owner_(); makeBackup_('手動'); return { ok: true }; }
/** 還原：先備份現在的，再把每一筆改回那天的內容（當成新的修改，手機下次同步就會跟著變） */
function adminRestore(id) {
  owner_();
  if (!backups_().some(b => b.id === id)) throw new Error('找不到這份備份');
  makeBackup_('還原前');
  return locked_(() => {
    const read = ss => { const sh = ss.getSheetByName('資料'), m = meta_(sh); return readRows_(sh, m, m.map((_, i) => i)); };
    const cur = read(book_()), old = {}; read(SpreadsheetApp.openById(id)).forEach(r => old[r.k] = r);
    const ch = [];
    cur.forEach(c => { const o = old[c.k]; if (!o || o.del) { if (!c.del) ch.push({ k: c.k, base: c.rev, del: true }); } else if (c.del || c.data !== o.data) ch.push({ k: c.k, base: c.rev, data: o.data }); });
    const r = syncCore_(Number(prop_('C_REV') || 0), ch, '還原備份');
    return { ok: r.ok, n: r.applied.length };
  });
}

/** 第一次設定：在編輯器選這個函式按「執行」，照畫面授權。重複執行也沒關係。 */
function 安裝雲端後台() {
  book_(); sub_('C_PHOTOS', '照片'); sub_('C_BACKUP', '每日備份');
  if (!hasTrigger_()) ScriptApp.newTrigger('dailyBackup').timeBased().everyDays(1).atHour(3).inTimezone(TZ).create();
  CalendarApp.getDefaultCalendar().getName();
  Logger.log('安裝完成。資料夾：' + root_().getUrl());
}
