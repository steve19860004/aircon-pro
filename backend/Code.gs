/**
 * 冷氣師傅助手 網站後台（Google Apps Script）
 * 功能：收客戶填寫單與照片 → 存雲端硬碟與試算表 → 建 Google 日曆預約 → Gmail 通知師傅
 *       提供空檔時段給網站；讓「冷氣師傅助手」App 同步新案子、看照片、確認預約。
 * 全部用你自己的 Google 帳號，免費。
 */

// ======== 只需要改這一區 ========
const APP_KEY = '請換成你的App金鑰';          // App 同步用的金鑰，不要給別人
const SHOP_NAME = '品盛冷氣行';
const WORK_DAYS = [1, 2, 3, 4, 5];            // 1=週一 … 5=週五，6=週六，0=週日
const SLOT_STARTS = ['09:00', '11:00', '13:00', '15:00'];
const SLOT_HOURS = 2;                         // 每個時段幾小時
const DAYS_AHEAD = 14;                        // 開放幾天內的預約
const MIN_HOURS_BEFORE = 12;                  // 至少提前幾小時才能訂
const TRAVEL_MIN = 30;                        // App 排程時，前後各留幾分鐘交通時間（檢查撞期用）
const DAY_START = '09:00', DAY_END = '18:00'; // 撞期時自動找空檔的範圍
// ================================

const TZ = 'Asia/Taipei';
const SVCN = {cold:'不冷／不夠冷',heat:'暖氣不熱',leak:'漏水／滴水',noise:'有怪聲',smell:'有異味',power:'跳電／開不了機',code:'面板閃燈／代碼',wash:'清洗保養',install:'安裝新機／移機',other:'其他'};
const HEAD = ['id','送出時間','狀態','稱呼','電話','地址','需求','預約時段','照片數','資料','照片ID','日曆ID'];

function doGet(e) {
  const p = (e && e.parameter) || {};
  try {
    if (p.action === 'slots') return json({ ok: true, slots: freeSlots() });
    if (p.action === 'ping') return json({ ok: true, shop: SHOP_NAME });
    if (!keyOk(p.key)) return json({ ok: false, error: '金鑰不對' });
    if (p.action === 'list') return json({ ok: true, items: listItems(Number(p.since || 0)) });
    if (p.action === 'photo') return json({ ok: true, data: photoB64(p.id) });
    return json({ ok: false, error: 'unknown action' });
  } catch (err) { return json({ ok: false, error: String(err && err.message || err) }); }
}

function doPost(e) {
  let body = {};
  try { body = JSON.parse(e.postData.contents || '{}'); } catch (err) { return json({ ok: false, error: '資料格式錯誤' }); }
  try {
    if (body.action === 'book') { if (!keyOk(body.key)) return json({ ok: false, error: '金鑰不對' }); return json(book(body.id, body.date, body.time, body.dur, body.force)); }
    if (body.action === 'add') { if (!keyOk(body.key)) return json({ ok: false, error: '金鑰不對' }); return json(addEvent(body)); }
    if (body.action === 'status') { if (!keyOk(body.key)) return json({ ok: false, error: '金鑰不對' }); return json(setStatus(body.id, body.status)); }
    return json(submit(body));
  } catch (err) { return json({ ok: false, error: String(err && err.message || err) }); }
}

function json(o) { return ContentService.createTextOutput(JSON.stringify(o)).setMimeType(ContentService.MimeType.JSON); }
function keyOk(k) { return APP_KEY && APP_KEY.indexOf('請換成') < 0 && k === APP_KEY; }

// ---------- 空檔 ----------
function slotRange(dateStr, hhmm) {
  const s = new Date(dateStr + 'T' + hhmm + ':00+08:00');
  return [s, new Date(s.getTime() + SLOT_HOURS * 3600e3)];
}
function freeSlots() {
  const cal = CalendarApp.getDefaultCalendar();
  const now = new Date(), from = new Date(now.getTime() + MIN_HOURS_BEFORE * 3600e3);
  const end = new Date(now.getTime() + (DAYS_AHEAD + 1) * 864e5);
  const events = cal.getEvents(now, end);   // 全天行程（例如請假）會擋掉整天
  const out = [];
  for (let i = 0; i <= DAYS_AHEAD; i++) {
    const d = new Date(now.getTime() + i * 864e5);
    const ds = Utilities.formatDate(d, TZ, 'yyyy-MM-dd');
    const dow = Number(Utilities.formatDate(d, TZ, 'u')) % 7;
    if (WORK_DAYS.indexOf(dow) < 0) continue;
    SLOT_STARTS.forEach(t => {
      const [a, b] = slotRange(ds, t);
      if (a < from) return;
      const busy = events.some(ev => {
        if (ev.isAllDayEvent()) return Utilities.formatDate(ev.getAllDayStartDate(), TZ, 'yyyy-MM-dd') === ds;
        return ev.getStartTime() < b && ev.getEndTime() > a;
      });
      if (!busy) out.push({ date: ds, time: t, end: Utilities.formatDate(b, TZ, 'HH:mm'), dow });
    });
  }
  return out;
}

// ---------- 收單 ----------
function sheet() {
  const props = PropertiesService.getScriptProperties();
  let id = props.getProperty('SHEET_ID'), ss = null;
  if (id) { try { ss = SpreadsheetApp.openById(id); } catch (e) { ss = null; } }
  if (!ss) { ss = SpreadsheetApp.create(SHOP_NAME + ' 客戶需求單'); props.setProperty('SHEET_ID', ss.getId()); ss.getSheets()[0].appendRow(HEAD); }
  return ss.getSheets()[0];
}
function folder() {
  const props = PropertiesService.getScriptProperties();
  const id = props.getProperty('FOLDER_ID');
  if (id) { try { return DriveApp.getFolderById(id); } catch (e) {} }
  const f = DriveApp.createFolder(SHOP_NAME + ' 客戶照片');
  props.setProperty('FOLDER_ID', f.getId());
  return f;
}
function clean(s, n) { return String(s == null ? '' : s).slice(0, n || 200); }

function submit(b) {
  if (b.website) return { ok: true };                               // 防機器人
  const d = b.data || {};
  if (!clean(d.name, 30) || String(d.phone || '').replace(/\D/g, '').length < 8) return { ok: false, error: '請填稱呼和電話' };
  const lock = LockService.getScriptLock(); lock.waitLock(20000);
  try {
    const sh = sheet();
    // 只擋「同一份表單按了兩次送出」（同一個 sid），不同的單子一律收下
    const rows = sh.getDataRange().getValues();
    const now = new Date();
    const sid = clean(d.sid, 40);
    if (sid) for (let i = rows.length - 1; i > 0 && i > rows.length - 50; i--) {
      if (String(rows[i][9]).indexOf('"sid":"' + sid + '"') >= 0) return { ok: true, id: String(rows[i][0]), status: rows[i][2], dup: true };
    }
    const isWash = d.mode === 'wash' || ((d.svc || []).length && (d.svc || []).every(k => k === 'wash'));
    let slot = null;
    if (isWash && b.slot && b.slot.date && b.slot.time) {
      if (!freeSlots().some(s => s.date === b.slot.date && s.time === b.slot.time)) return { ok: false, error: '這個時段剛剛被訂走了，請換一個時段', taken: true };
      slot = { date: clean(b.slot.date, 10), time: clean(b.slot.time, 5) };
    }
    const id = Utilities.formatDate(now, TZ, 'yyMMddHHmmss') + Math.floor(Math.random() * 90 + 10);
    // 照片
    const photoIds = [], blobs = [];
    const fo = (b.photos || []).length ? folder() : null;
    (b.photos || []).slice(0, 9).forEach((p, i) => {
      const m = String(p).match(/^data:(image\/\w+);base64,(.+)$/); if (!m) return;
      const blob = Utilities.newBlob(Utilities.base64Decode(m[2]), m[1], id + '-' + (i + 1) + '.jpg');
      const f = fo.createFile(blob); photoIds.push(f.getId()); blobs.push(blob);
    });
    const svcText = (d.svc || []).map(k => SVCN[k] || k).join('、');
    const washOnly = isWash;
    const status = isWash ? (slot ? '已預約' : '待約時間') : '待報價';
    const summary = textSummary(d, slot, photoIds.length);
    // 日曆
    let evId = '';
    if (slot) {
      const [a, z] = slotRange(slot.date, slot.time);
      const title = (washOnly ? '【預約】' : '【待確認】') + clean(d.name, 20) + modelPart(d) + ' ' + svcText;
      const desc = summary + '\n\n照片：\n' + photoIds.map(x => 'https://drive.google.com/file/d/' + x + '/view').join('\n');
      const ev = CalendarApp.getDefaultCalendar().createEvent(title, a, z, { description: desc, location: clean(d.addr, 120) });
      ev.setColor(washOnly ? CalendarApp.EventColor.GREEN : CalendarApp.EventColor.YELLOW);
      ev.addPopupReminder(60);
      evId = ev.getId();
    }
    sh.appendRow([id, now, status, clean(d.name, 30), "'" + clean(d.phone, 20), clean(d.addr, 120), svcText, slot ? "'" + slot.date + ' ' + slot.time : '', photoIds.length, JSON.stringify(d).slice(0, 45000), photoIds.join(','), evId]);
    // Gmail 通知
    const me = Session.getEffectiveUser().getEmail();
    const subj = (isWash ? (slot ? '【清洗預約】' : '【清洗・待約時間】') : '【待報價】') + clean(d.name, 20) + '｜' + svcText + (slot ? '｜' + slot.date.slice(5).replace('-', '/') + ' ' + slot.time : '');
    const html = '<div style="font:15px/1.7 sans-serif">' + summary.split('\n').map(esc).join('<br>') +
      '<p><b>狀態：' + status + '</b>' + (status === '已預約' ? '（已直接排進 Google 日曆）' : status === '待報價' ? '（看完照片後，在 App 回覆報價；談好時間按「排進日曆」）' : '（請打電話跟客戶約時間，再到 App 按「排進日曆」）') + '</p>' +
      '<p><a href="tel:' + esc(d.phone) + '">撥打 ' + esc(d.phone) + '</a></p>' +
      (photoIds.length ? '<p>照片在附件，也存在雲端硬碟「' + SHOP_NAME + ' 客戶照片」。</p>' : '') +
      '<p style="color:#888">打開「冷氣師傅助手」App → 需求單 → 同步網站新案子，就能看分析、報價和回覆。</p></div>';
    MailApp.sendEmail({ to: me, subject: subj, htmlBody: html, attachments: blobs.slice(0, 5) });
    return { ok: true, id, status, slot };
  } finally { lock.releaseLock(); }
}

function esc(s) { return String(s == null ? '' : s).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c])); }
function textSummary(d, slot, nph) {
  const L = [];
  L.push('稱呼：' + clean(d.name, 30) + '　電話：' + clean(d.phone, 20));
  if (d.addr) L.push('地址：' + clean(d.addr, 120));
  if (d.addr) L.push('導航：' + navUrl(d.addr));
  L.push('需求：' + (d.svc || []).map(k => SVCN[k] || k).join('、'));
  if (d.wc) { if (d.wc.split) L.push('分離式 ' + d.wc.split + ' 台：' + (d.wc.method || '請師傅建議') + (d.wc.access ? '（室外機：' + String(d.wc.access).split('（')[0] + '）' : '')); if (d.wc.window) L.push('窗型 ' + d.wc.window + ' 台'); if (d.est) L.push('預估費用：' + clean(d.est, 30)); }
  else L.push('機型：' + [d.kind, d.brand, d.units && (String(d.units).indexOf('台') >= 0 ? d.units : d.units + ' 台'), d.age && '用了 ' + d.age, d.wash && '上次清洗 ' + d.wash].filter(Boolean).join('／'));
  const det = Object.keys(d.d || {}).map(k => { const v = d.d[k]; return Array.isArray(v) ? v.join('、') : v; }).filter(Boolean);
  if (det.length) L.push('狀況：' + det.join('；'));
  if (d.code) L.push('代碼：' + clean(d.code, 60));
  if (d.ping || d.floor) L.push('坪數／樓層：' + [d.ping && d.ping + ' 坪', d.floor && d.floor + ' 樓'].filter(Boolean).join('、'));
  if (slot) L.push('預約時段：' + slot.date + ' ' + slot.time); else if ((d.times || []).length) L.push('方便時間：' + d.times.join('、'));
  if (d.urgent) L.push('急迫：' + d.urgent);
  if (d.note) L.push('備註：' + clean(d.note, 300));
  if (nph) L.push('照片：' + nph + ' 張');
  return L.join('\n');
}

// ---------- 給 App ----------
function listItems(since) {
  const rows = sheet().getDataRange().getValues().slice(1);
  return rows.filter(r => new Date(r[1]).getTime() > since).slice(-100).map(r => {
    let d = {}; try { d = JSON.parse(r[9]); } catch (e) {}
    const [sd, st] = String(r[7] || '').split(' ');
    return { id: String(r[0]), at: new Date(r[1]).getTime(), status: r[2], data: d, slot: sd ? { date: sd, time: st } : null, photos: String(r[10] || '').split(',').filter(Boolean) };
  });
}
function photoB64(id) {
  const f = DriveApp.getFileById(id);
  const fo = folder(); let inFolder = false; const ps = f.getParents(); while (ps.hasNext()) if (ps.next().getId() === fo.getId()) inFolder = true;
  if (!inFolder) throw new Error('不是客戶照片');
  const b = f.getBlob(); return 'data:' + b.getContentType() + ';base64,' + Utilities.base64Encode(b.getBytes());
}
function setStatus(id, status) {
  const ok = ['已預約', '待確認', '待報價', '待約時間', '已確認', '已取消', '已完成', '新需求'];
  if (ok.indexOf(status) < 0) return { ok: false, error: '狀態不對' };
  const sh = sheet(), rows = sh.getDataRange().getValues();
  for (let i = 1; i < rows.length; i++) {
    if (String(rows[i][0]) !== String(id)) continue;
    sh.getRange(i + 1, 3).setValue(status);
    const evId = rows[i][11];
    if (evId) {
      const ev = CalendarApp.getDefaultCalendar().getEventById(evId);
      if (ev) {
        if (status === '已取消') ev.deleteEvent();
        else { ev.setTitle(ev.getTitle().replace(/^【.*?】/, '【' + (status === '已確認' ? '已確認' : status) + '】')); if (status === '已確認') ev.setColor(CalendarApp.EventColor.GREEN); }
      }
    }
    return { ok: true };
  }
  return { ok: false, error: '找不到這筆' };
}

// ---------- App 排程：撞期檢查 ----------
function navUrl(addr) { return 'https://www.google.com/maps/dir/?api=1&travelmode=driving&destination=' + encodeURIComponent(clean(addr, 120)); }
function modelPart(d) { const m = [d.brand && d.brand !== '不知道' ? d.brand : '', d.model, d.kind].filter(Boolean).map(x => clean(x, 20)).join(' '); return m ? '｜' + m : ''; }
function hm(t) { return Utilities.formatDate(t, TZ, 'MM/dd HH:mm'); }
function durMs(dur) { const h = Number(dur); return (h > 0 && h <= 12 ? h : SLOT_HOURS) * 3600e3; }
// 回傳跟 [a,z)（前後各加交通時間）重疊的行程；evs 是先抓好的行程，skipId 是這筆自己原本的日曆活動
function clashes(evs, a, z, skipId) {
  const buf = TRAVEL_MIN * 60e3, A = a.getTime() - buf, Z = z.getTime() + buf;
  return evs.filter(ev => ev.getId() !== skipId && !ev.isAllDayEvent() && ev.getStartTime().getTime() < Z && ev.getEndTime().getTime() > A);
}
// 從 a 往後每 30 分鐘找第一個空檔（工作時間內、前後留交通時間、避開全天行程），最多找 7 天
function nextFree(evs, a, ms, skipId) {
  let t = new Date(Math.ceil(a.getTime() / 1800e3) * 1800e3);
  for (let i = 0; i < 7 * 48; i++, t = new Date(t.getTime() + 1800e3)) {
    const ds = Utilities.formatDate(t, TZ, 'yyyy-MM-dd'), tm = Utilities.formatDate(t, TZ, 'HH:mm');
    const z = new Date(t.getTime() + ms);
    if (tm < DAY_START || Utilities.formatDate(z, TZ, 'HH:mm') > DAY_END || Utilities.formatDate(z, TZ, 'yyyy-MM-dd') !== ds) continue;
    if (evs.some(ev => ev.isAllDayEvent() && Utilities.formatDate(ev.getAllDayStartDate(), TZ, 'yyyy-MM-dd') === ds)) continue;
    if (!clashes(evs, t, z, skipId).length) return { date: ds, time: tm };
  }
  return null;
}
function conflictReply(cal, a, z, skipId) {
  const evs = cal.getEvents(new Date(a.getTime() - 864e5), new Date(a.getTime() + 9 * 864e5));
  const c = clashes(evs, a, z, skipId);
  if (!c.length) return null;
  return { ok: false, buffer: TRAVEL_MIN, next: nextFree(evs, z, z - a, skipId),
    conflict: c.map(ev => ({ title: ev.getTitle(), start: hm(ev.getStartTime()), end: Utilities.formatDate(ev.getEndTime(), TZ, 'HH:mm') })) };
}

function book(id, date, time, dur, force) {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(String(date)) || !/^\d{2}:\d{2}$/.test(String(time))) return { ok: false, error: '日期或時間格式不對' };
  const lock = LockService.getScriptLock(); lock.waitLock(20000);
  try {
    const sh = sheet(), rows = sh.getDataRange().getValues();
    for (let i = 1; i < rows.length; i++) {
      if (String(rows[i][0]) !== String(id)) continue;
      const cal = CalendarApp.getDefaultCalendar();
      const a = new Date(date + 'T' + time + ':00+08:00'), z = new Date(a.getTime() + durMs(dur));
      if (!force) { const c = conflictReply(cal, a, z, rows[i][11]); if (c) return c; }
      if (rows[i][11]) { const old = cal.getEventById(rows[i][11]); if (old) old.deleteEvent(); }
      let d = {}; try { d = JSON.parse(rows[i][9]); } catch (e) {}
      const title = '【已確認】' + clean(d.name, 20) + modelPart(d) + ' ' + (d.svc || []).map(k => SVCN[k] || k).join('、');
      const ev = cal.createEvent(title, a, z, { description: textSummary(d, { date, time }, rows[i][8]) + '\n\n照片：\n' + String(rows[i][10] || '').split(',').filter(Boolean).map(x => 'https://drive.google.com/file/d/' + x + '/view').join('\n'), location: clean(d.addr, 120) });
      ev.setColor(CalendarApp.EventColor.GREEN); ev.addPopupReminder(60);
      sh.getRange(i + 1, 3).setValue('已確認'); sh.getRange(i + 1, 8).setValue("'" + date + ' ' + time); sh.getRange(i + 1, 12).setValue(ev.getId());
      return { ok: true };
    }
    return { ok: false, error: '找不到這筆' };
  } finally { lock.releaseLock(); }
}

// App 裡不是從網站來的案子（LINE 貼上、電話、錄音解析）直接排進日曆
function addEvent(b) {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(String(b.date)) || !/^\d{2}:\d{2}$/.test(String(b.time))) return { ok: false, error: '日期或時間格式不對' };
  const lock = LockService.getScriptLock(); lock.waitLock(20000);
  try {
    const cal = CalendarApp.getDefaultCalendar();
    const a = new Date(b.date + 'T' + b.time + ':00+08:00'), z = new Date(a.getTime() + durMs(b.dur));
    if (!b.force) { const c = conflictReply(cal, a, z, ''); if (c) return c; }
    const ev = cal.createEvent('【預約】' + clean(b.title, 80), a, z, { description: clean(b.desc, 3000), location: clean(b.loc, 120) });
    ev.setColor(CalendarApp.EventColor.GREEN); ev.addPopupReminder(60);
    return { ok: true, evId: ev.getId() };
  } finally { lock.releaseLock(); }
}

// 第一次設定時在編輯器按「執行」這個函式，授權日曆、雲端硬碟、試算表、Gmail
function 授權測試() {
  sheet(); folder();
  Logger.log('空檔數：' + freeSlots().length);
  Logger.log('通知會寄到：' + Session.getEffectiveUser().getEmail());
}
