// 雲端同步＋電腦後台整套測試：node test/cloud.test.mjs（需要 playwright-core 和 Chrome）
import { makeGas, serve } from './gas-mock.mjs'; import { readFileSync } from 'node:fs'; import assert from 'node:assert/strict'; import { createRequire } from 'node:module';
const { chromium } = createRequire(process.env.PW || import.meta.url)('playwright-core');
const gas = makeGas(), PORT = 8765, U = `http://localhost:${PORT}`; await serve(gas, PORT); gas.run('安裝雲端後台');
const br = await chromium.launch({ executablePath: process.env.CHROME || '/usr/bin/google-chrome', args: ['--no-sandbox'] }); const errs = [];
const shot = process.env.SHOT; const ok = m => console.log('✓', m);
async function phone(name) { const c = await br.newContext({ viewport: { width: 400, height: 860 } }), p = await c.newPage(); p.on('pageerror', e => errs.push(name + ': ' + e.message)); await p.goto(U + '/app'); await p.waitForFunction(() => IDB.db); p.ctx = c; return p; }
const pair = async (p, name) => { const code = gas.run('adminPair', name).code; await p.evaluate(u => { DB.settings.apiUrl = u; go('settings'); }, U + '/exec'); await p.fill('#ccode', code); await p.click('#con'); await p.waitForFunction(() => SY.last && !cloudRun); };
const sync = p => p.evaluate(async () => { if (cloudRun) await cloudRun; return cloudSync(true); });
const recs = () => { const j = gas.run('adminSync', 0, []); return Object.fromEntries(j.changes.filter(r => !r.del).map(r => [r.k, JSON.parse(r.data)])); };
const A = await phone('A');
// 造資料：客戶、報價（含照片和簽名）、報告、需求單
await A.evaluate(async () => { const img = (c, t) => { const v = document.createElement('canvas'); v.width = 300; v.height = 200; const x = v.getContext('2d'); x.fillStyle = c; x.fillRect(0, 0, 300, 200); return v.toDataURL(t, .7); };
  Object.assign(DB.settings, { company: '品盛冷氣行', master: '測試師傅', phone: '0900000000', bank: '測試付款資訊', terms: '保固一年', geminiKey: 'SECRETKEY', apiKey: 'SECRETAPI' });
  DB.customers.push({ id: 'c1', name: '王小明', phone: '0911111111', addr: '台北市測試路 1 號', units: [{ id: 'u1', loc: '客廳', brand: '大金', model: 'X1', months: 12, install: '', last: '2026-01-10' }] });
  DB.quotes.push(newQuote({ id: 'q1', no: 'INV-1', type: 'I', cName: '王小明', cPhone: '0911111111', items: [{ name: '分離式清洗', qty: 2, price: 1500 }], photos: [img('red', 'image/jpeg'), img('blue', 'image/jpeg')], sig: img('black', 'image/png'), status: 'unpaid', due: '2026-12-01' }));
  for (let i = 0; i < 230; i++) DB.quotes.push(newQuote({ id: 'b' + i, no: 'OLD-' + i, cName: '客' + i, date: '2026-05-01', status: 'accepted', items: [{ name: '銅管', qty: 1, price: 100 + i }] }));
  DB.reports.push(newReport({ id: 'r1', cid: 'c1', cName: '王小明', before: [img('green', 'image/jpeg')], after: [], found: '=SUM(1)「特殊字」\n第二行' }));
  DB.reqs.push({ id: 'k1', got: ymd(), raw: '長'.repeat(60000), o: { name: '李太太', svc: ['leak'], d: {}, phone: '0922', addr: '新北' }, status: '新需求', cal: ymd() + ' 10:00' }); await saveNow(); });
gas.S.drop = 0; await pair(A, 'A 手機'); let R = recs();
assert.equal(Object.keys(R).filter(k => k.startsWith('quotes:')).length, 231); assert.equal(R['reports:r1'].found, '=SUM(1)「特殊字」\n第二行'); assert.equal(R['reqs:k1'].raw.length, 60000); assert.match(R['quotes:q1'].photos[0], /^ph:/);
assert.ok(!JSON.stringify(R).includes('SECRET')); assert.ok(!JSON.stringify(Object.values(gas.files).filter(f => f.sheets).map(f => f.sheets.map(s => s.g))).includes('SECRET')); ok('首次上傳 231 張單據、4 張照片，特殊字和長文正確；Gemini 與網站金鑰沒有上傳');
const p0 = gas.S.posts; await sync(A); assert.ok(gas.S.posts - p0 <= 1); ok('沒有變動時只問一次，不重傳');

const D = await br.newPage({ viewport: { width: 1360, height: 860 } }); D.on('pageerror', e => errs.push('後台: ' + e.message)); D.on('dialog', d => d.accept());
const t0 = new Date(); gas.S.events.push({ t: '【已確認】陳先生｜大金 清洗', s: new Date(t0.getTime() - 36e5), e: new Date(t0.getTime() + 36e5), loc: '台北市大安區' });
await D.goto(U + '/admin'); await D.waitForSelector('tr[data-k]');
// 驗收 1：手機新增客戶 → 電腦看得到
await A.evaluate(async () => { DB.customers.push({ id: 'c2', name: '新客張三', phone: '0933', addr: '', units: [] }); await saveNow(); }); await sync(A);
await D.evaluate(() => refresh()); await D.click('[data-v=cust]'); await D.waitForSelector('text=新客張三'); ok('驗收 1：手機新增客戶，電腦看得到');
// 驗收 2：電腦改報價 → 手機跟著變（照片、簽名還在）
await D.click('[data-v=quotes]'); await D.fill('#q', '王小明'); await D.click('tr[data-k="quotes:q1"]'); await D.waitForFunction(() => document.querySelector('.ph img')?.src.startsWith('data:')); await D.fill('[data-p=price]', '1800'); if (shot) await D.screenshot({ path: shot + '/edit.png' });
await D.click('#sv'); await D.waitForFunction(() => !document.querySelector('#dlg').classList.contains('open')); await sync(A);
let q = await A.evaluate(() => DB.quotes.find(x => x.id === 'q1')); assert.equal(num(q.items[0].price), 1800); assert.match(q.photos[0], /^data:image\/jpeg/); assert.match(q.sig, /^data:image\/png/); ok('驗收 2：電腦改單價，手機跟著變，照片和簽名沒掉');
function num(v) { return Number(v); }
// 收款＋PDF
await D.click('tr[data-k="quotes:q1"]'); await D.click('#py'); await D.waitForSelector('text=存收據 PDF'); const [dl] = await Promise.all([D.waitForEvent('download'), D.click('#pd')]); const pdf = readFileSync(await dl.path()); assert.equal(pdf.subarray(0, 5).toString(), '%PDF-'); assert.ok(pdf.length > 20000); if (shot) await dl.saveAs(shot + '/q.pdf'); await sync(A); assert.equal(await A.evaluate(() => DB.quotes.find(x => x.id === 'q1').status), 'paid'); await D.click('#cl'); ok('標記收款會同步；PDF 檔名：' + dl.suggestedFilename());
// 驗收 3：離線修改 → 連線後補傳
await A.ctx.setOffline(true); await A.evaluate(async () => { DB.customers.find(c => c.id === 'c2').addr = '地下室填的地址'; await saveNow(); }); assert.equal(await sync(A), false); assert.match(await A.evaluate(() => SY.err), /沒有網路/); assert.equal(recs()['customers:c2'].addr, '');
await A.ctx.setOffline(false); await sync(A); assert.equal(recs()['customers:c2'].addr, '地下室填的地址'); ok('驗收 3：飛航模式填的資料，連線後補傳');
// 回應途中斷線：重送不會變成衝突或重複
await A.evaluate(async () => { DB.customers.find(c => c.id === 'c2').memo = '斷線測試'; await saveNow(); }); gas.S.drop = 1; await sync(A); await sync(A); assert.deepEqual(await A.evaluate(() => Object.keys(SY.conf)), []); assert.equal(recs()['customers:c2'].memo, '斷線測試'); ok('傳到一半斷線，重送不會重複也不會誤判');
// 衝突：兩邊同時改
const edit2 = async (v, w) => { const c = gas.run('adminSync', 0, []).changes.find(r => r.k === 'customers:c2'); gas.run('adminSync', 0, [{ k: c.k, base: c.rev, data: JSON.stringify(Object.assign(JSON.parse(c.data), { memo: v })) }]); await A.evaluate(async w => { DB.customers.find(c => c.id === 'c2').memo = w; await saveNow(); }, w); };
await edit2('電腦寫的', '手機寫的'); await sync(A); assert.equal(recs()['customers:c2'].memo, '電腦寫的'); assert.equal(await A.evaluate(() => DB.customers.find(c => c.id === 'c2').memo), '手機寫的'); await A.evaluate(() => openConf()); await A.waitForSelector('#cfme'); if (shot) await A.screenshot({ path: shot + '/conf.png' }); await A.click('#cfme'); await A.waitForFunction(() => !sheetOpen()); await sync(A); assert.equal(recs()['customers:c2'].memo, '手機寫的');
await edit2('電腦二', '手機二'); await sync(A); await A.evaluate(() => openConf()); await A.click('#cfcl'); await A.waitForFunction(() => !sheetOpen()); await sync(A); assert.equal(await A.evaluate(() => DB.customers.find(c => c.id === 'c2').memo), '電腦二'); assert.equal(recs()['customers:c2'].memo, '電腦二'); ok('兩邊同時改：都不會被偷偷蓋掉，選哪份就留哪份');
// 電腦端衝突
await D.evaluate(() => refresh()); await D.click('[data-v=cust]'); await D.click('tr[data-k="customers:c2"]'); await A.evaluate(async () => { DB.customers.find(c => c.id === 'c2').memo = '手機三'; await saveNow(); }); await sync(A); await D.fill('#cm', '電腦三'); await D.click('#sv'); await D.waitForSelector('text=手機也改過這一筆'); if (shot) await D.screenshot({ path: shot + '/dconf.png' }); assert.equal(recs()['customers:c2'].memo, '手機三'); await D.click('[data-a=mine]'); await D.waitForFunction(() => !document.querySelector('.dlg.open')); assert.equal(recs()['customers:c2'].memo, '電腦三'); await sync(A); ok('電腦存檔時發現手機改過，也會先問');
// 編輯中不換資料
await A.evaluate(() => { go('quotes'); editQuote(JSON.parse(JSON.stringify(DB.quotes.find(x => x.id === 'q1'))), false); }); { const c = gas.run('adminSync', 0, []).changes.find(r => r.k === 'quotes:q1'); gas.run('adminSync', 0, [{ k: c.k, base: c.rev, data: JSON.stringify(Object.assign(JSON.parse(c.data), { note: '電腦備註' })) }]); } await sync(A); await A.fill('#qnote', '手機備註'); await A.click('#qsave'); await sync(A); assert.equal(await A.evaluate(() => Object.keys(SY.conf).length), 1); assert.equal(recs()['quotes:q1'].note, '電腦備註'); await A.evaluate(() => openConf()); await A.click('#cfcl'); await A.waitForFunction(() => !sheetOpen()); await sync(A); ok('手機正在編輯時電腦改了同一張：存檔後會問，不會蓋掉');
// 簽名沒動，存檔不會變
const s0 = await A.evaluate(() => DB.quotes.find(x => x.id === 'q1').sig); await A.evaluate(() => editQuote(JSON.parse(JSON.stringify(DB.quotes.find(x => x.id === 'q1'))), false)); await A.click('#qsave'); assert.equal(await A.evaluate(() => DB.quotes.find(x => x.id === 'q1').sig), s0); await sync(A);
// 驗收 4：換手機
const B = await phone('B'); await pair(B, 'B 手機'); const cmp = p => p.evaluate(async () => { const o = {}; for (const k of cloudKeys()) o[k] = await cloudJson(cloudGet(k)); return o; }); assert.deepEqual(await cmp(B), await cmp(A)); q = await B.evaluate(() => DB.quotes.find(x => x.id === 'q1')); assert.equal(q.sig, s0); assert.match(q.photos[1], /^data:/); assert.equal(await B.evaluate(() => DB.settings.company), '品盛冷氣行'); assert.deepEqual(await B.evaluate(() => Object.keys(SY.conf)), []); await B.reload(); await B.waitForFunction(() => IDB.db && SY.key && DB.quotes.length > 200); ok('驗收 4：新手機配對後，資料、照片、簽名、店家資料都回來，重開還在');
// 刪除會同步
await B.evaluate(async () => { DB.quotes = DB.quotes.filter(x => x.id !== 'b0'); await saveNow(); }); await sync(B); await sync(A); assert.equal(await A.evaluate(() => DB.quotes.some(x => x.id === 'b0')), false); ok('一支手機刪除，另一支跟著刪');
// 大量消失保護
await B.evaluate(async () => { DB.quotes = DB.quotes.slice(0, 3); await saveNow(); }); const sp = sync(B); await B.waitForSelector('text=這支手機比雲端少了'); await B.click('[data-a="0"]'); await sp; assert.ok(await B.evaluate(() => DB.quotes.length) >= 230); assert.ok(Object.keys(recs()).filter(k => k.startsWith('quotes:')).length >= 230); ok('手機資料突然少很多：先問，按取消就從雲端抓回來');
// 備份與還原
gas.run('dailyBackup'); await A.evaluate(async () => { DB.customers.find(c => c.id === 'c1').name = '改壞了'; DB.customers.push({ id: 'c9', name: '備份後新增', units: [] }); await saveNow(); }); await sync(A); const bk = gas.run('adminInfo').backups[0]; gas.run('adminRestore', bk.id); await sync(A); assert.equal(await A.evaluate(() => DB.customers.find(c => c.id === 'c1').name), '王小明'); assert.equal(await A.evaluate(() => DB.customers.some(c => c.id === 'c9')), false); assert.ok(gas.run('adminInfo').backups.some(b => /還原前/.test(b.name)));
for (let i = 0; i < 6; i++) gas.run('adminBackup'); Object.values(gas.files).filter(f => /^備份/.test(f.name)).slice(0, 4).forEach(f => f.at -= 40 * 864e5); gas.run('dailyBackup'); assert.ok(!Object.values(gas.files).some(f => /^備份/.test(f.name) && !f.trash && f.at < Date.now() - 31 * 864e5)); ok('每日備份、還原、超過 30 天自動清掉');
// 驗收 5：別人打不開
gas.S.active = 'other@x.com'; for (const a of [['adminSync', 0, []], ['adminPhotos', []], ['adminWeek', '2027-01-01'], ['adminInfo'], ['adminPair', 'x'], ['adminUnpair', 'x'], ['adminBackup'], ['adminRestore', 'x']]) assert.throws(() => gas.run(...a), /只有擁有者/); assert.match(gas.raw('doGet', { parameter: { page: 'admin' } }).t, /只有擁有者/); gas.S.active = ''; assert.match(gas.raw('doGet', { parameter: { page: 'admin' } }).t, /只有擁有者/); gas.S.active = 'me@x.com'; assert.equal(gas.raw('doGet', { parameter: { page: 'admin' } }).html, 'Admin'); ok('驗收 5：別的帳號、沒登入都打不開，每個後台函式都擋');
// 金鑰
const bad = k => JSON.parse(gas.raw('doPost', { postData: { contents: JSON.stringify({ action: 'cloud', op: 'sync', since: 0, ckey: k }) } }).t); assert.equal(bad('').auth, false); assert.equal(bad('a'.repeat(64)).auth, false); const dev = gas.run('adminInfo').devices.find(d => d.name === 'B 手機'); gas.run('adminUnpair', dev.id); await sync(B); assert.match(await B.evaluate(() => SY.err), /停用/); assert.ok(await B.evaluate(() => DB.quotes.length) > 200); ok('停用手機後馬上連不到，錯的金鑰也進不去');
// 資料表被丟進垃圾桶：停下來，不會清空手機
gas.files[gas.props.C_BOOK].trash = true; await A.evaluate(async () => { DB.customers[0].memo = 'x'; await saveNow(); }); await sync(A); assert.match(await A.evaluate(() => SY.err), /垃圾桶/); assert.ok(await A.evaluate(() => DB.quotes.length) > 200); gas.files[gas.props.C_BOOK].trash = false; await sync(A); ok('雲端資料表被誤刪：停止同步並提醒，手機資料不動');
// 原本的網站填單沒壞
const sub = JSON.parse(gas.raw('doPost', { postData: { contents: JSON.stringify({ data: { name: '網站客', phone: '0912345678', svc: ['leak'], sid: 's1' } }) } }).t); assert.equal(sub.ok, true); ok('原本的網站填單照常運作');
if (shot) { await D.reload(); await D.waitForSelector('tr[data-k]'); await D.screenshot({ path: shot + '/home.png' }); await D.click('[data-v=week]'); await D.waitForSelector('.week'); await D.screenshot({ path: shot + '/week.png' }); await D.click('[data-v=set]'); await D.waitForSelector('#pa'); await D.screenshot({ path: shot + '/set.png' }); await A.evaluate(() => { go('settings'); document.querySelector('#cloudCard').scrollIntoView(); }); await A.screenshot({ path: shot + '/phone.png' }); await D.setViewportSize({ width: 400, height: 860 }); await D.click('[data-v=home]'); await D.waitForTimeout(300); await D.screenshot({ path: shot + '/mob.png' }); }
assert.deepEqual(errs, []); ok('沒有任何網頁錯誤'); await br.close(); process.exit(0);
