// 從 App（www/index.html）抽出共用程式（單據繪製、價格表、PDF），組成電腦後台 Admin.html
// 用法：node backend/build-admin.mjs；加 --check 只檢查 Admin.html 是不是最新的
import { readFileSync, writeFileSync } from 'node:fs';
const at = p => new URL(p, import.meta.url);
const app = readFileSync(at('../www/index.html'), 'utf8');
const shared = [...app.matchAll(/\/\* @共用開始[^\n]*\*\/\n([\s\S]*?)\/\* @共用結束 \*\//g)].map(m => m[1]);
if (shared.length < 6) throw new Error('共用區塊少了，請檢查 www/index.html 的 @共用 標記');
const out = readFileSync(at('admin.src.html'), 'utf8').replace('/*@@SHARED@@*/', () => shared.join('\n'));
if (process.argv.includes('--check')) { if (readFileSync(at('Admin.html'), 'utf8') !== out) { console.error('Admin.html 不是最新的，請執行 node backend/build-admin.mjs'); process.exit(1); } }
else writeFileSync(at('Admin.html'), out);
console.log('ok', out.length);
