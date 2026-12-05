/**
 * BridgeMeet 訪客 IP 與使用時間紀錄後端（Google Apps Script + Google Sheet）
 *
 * 部署步驟（約 2 分鐘，完全免費）：
 * 1. 新建一個 Google 試算表（Google Sheets），例如命名為「BridgeMeet 存取紀錄」。
 * 2. 點擊上方選單：「擴充功能」→「Apps Script」。
 * 3. 清空預設程式碼，將本檔案完整內容貼上。
 * 4. 修改下方 ADMIN_TOKEN 為您自己的後台管理密碼（請勿使用預設值）。
 * 5. 點擊右上角「部署」→「新增部署作業」→ 類型選「網頁應用程式」：
 *    - 執行身分：「我」
 *    - 誰可以存取：「所有人」
 *    - 點擊「部署」並授權，複製產生的「網頁應用程式網址」（https://script.google.com/macros/s/.../exec）。
 * 6. 將該網址填入 BridgeMeet 專案 index.html 的 ACCESS_LOG_ENDPOINT（或把網址貼給 AI 幫您寫入並推送），
 *    之後即可在 https://stvvyj.github.io/bridgemeet/admin.html 輸入該網址與 ADMIN_TOKEN 查看視覺化後台，
 *    也能隨時直接打開這份 Google 試算表查看所有紀錄！
 */

const ADMIN_TOKEN = 'CHANGE_ME_TO_YOUR_SECRET_PASSWORD';
const SHEET_NAME = 'AccessLogs';
const TIMEZONE = 'Asia/Taipei';
const MAX_STORED_ROWS = 20000;

function getOrCreateLogSheet_() {
  const ss = SpreadsheetApp.getActiveSpreadsheet();
  let sheet = ss.getSheetByName(SHEET_NAME);
  if (!sheet) {
    sheet = ss.insertSheet(SHEET_NAME);
    sheet.appendRow([
      '台灣時間',
      'ISO時間',
      'IP位址',
      '地區',
      'ISP/網路',
      '事件類型',
      '裝置平台',
      '來源模式',
      '螢幕解析度',
      '版本',
      'SessionID',
      'UserAgent',
    ]);
    sheet.setFrozenRows(1);
    sheet.getRange(1, 1, 1, 12).setFontWeight('bold').setBackground('#1F4E79').setFontColor('#FFFFFF');
  }
  return sheet;
}

function jsonOut_(obj) {
  return ContentService
    .createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}

function doPost(e) {
  const lock = LockService.getScriptLock();
  try {
    lock.waitLock(5000);
    const raw = (e && e.postData && e.postData.contents) ? e.postData.contents : '{}';
    let data = {};
    try {
      data = JSON.parse(raw);
    } catch (_) {
      return jsonOut_({ ok: false, error: 'Invalid JSON' });
    }

    const now = new Date();
    const twTime = Utilities.formatDate(now, TIMEZONE, 'yyyy-MM-dd HH:mm:ss');
    const isoTime = now.toISOString();

    // The endpoint is public: neutralise spreadsheet formula injection (=, +, -, @ prefixes)
    const safeStr = (v, maxLen) => {
      const s = String(v || '').replace(/[\r\n\t]+/g, ' ').trim().slice(0, maxLen);
      return /^[=+\-@]/.test(s) ? "'" + s : s;
    };

    const ip = safeStr(data.ip || '未知(可能被攔截器阻擋)', 64);
    const geo = safeStr(data.geo || '', 80);
    const isp = safeStr(data.isp || '', 80);
    const eventName = safeStr(data.event || 'page_open', 32);
    const platform = safeStr(data.platform || 'Unknown', 40);
    const clientMode = safeStr(data.clientMode || 'Web', 32);
    const screen = safeStr(data.screen || '', 32);
    const version = safeStr(data.version || '', 24);
    const sessionId = safeStr(data.sessionId || '', 48);
    const ua = safeStr(data.ua || '', 240);

    const sheet = getOrCreateLogSheet_();
    sheet.appendRow([
      twTime,
      isoTime,
      ip,
      geo,
      isp,
      eventName,
      platform,
      clientMode,
      screen,
      version,
      sessionId,
      ua,
    ]);

    // Auto-trim oldest rows if exceeding ceiling
    const lastRow = sheet.getLastRow();
    if (lastRow > MAX_STORED_ROWS + 1) {
      sheet.deleteRows(2, lastRow - MAX_STORED_ROWS - 1);
    }

    return jsonOut_({ ok: true, time: twTime });
  } catch (err) {
    return jsonOut_({ ok: false, error: String(err && err.message ? err.message : err) });
  } finally {
    try { lock.releaseLock(); } catch (_) {}
  }
}

function doGet(e) {
  const params = (e && e.parameter) ? e.parameter : {};
  const token = String(params.token || '').trim();

  if (!ADMIN_TOKEN || ADMIN_TOKEN === 'CHANGE_ME_TO_YOUR_SECRET_PASSWORD') {
    return jsonOut_({ ok: false, error: '請先在 Apps Script 中修改 ADMIN_TOKEN 密碼後重新部署。' });
  }
  if (!token || token !== ADMIN_TOKEN) {
    return jsonOut_({ ok: false, error: 'Unauthorized: 管理密碼錯誤' });
  }

  const sheet = getOrCreateLogSheet_();
  const lastRow = sheet.getLastRow();
  if (lastRow <= 1) {
    return jsonOut_({
      ok: true,
      total: 0,
      uniqueIps: 0,
      todayCount: 0,
      todayUniqueIps: 0,
      logs: [],
    });
  }

  const limit = Math.max(10, Math.min(2000, Number(params.limit) || 500));
  const filterIp = String(params.ip || '').trim().toLowerCase();
  const filterEvent = String(params.event || '').trim().toLowerCase();
  const fromDate = String(params.from || '').trim(); // YYYY-MM-DD
  const toDate = String(params.to || '').trim();     // YYYY-MM-DD

  const totalRows = lastRow - 1;
  const readCount = Math.min(totalRows, 5000);
  const startRow = Math.max(2, lastRow - readCount + 1);
  const values = sheet.getRange(startRow, 1, readCount, 12).getDisplayValues();

  const todayStr = Utilities.formatDate(new Date(), TIMEZONE, 'yyyy-MM-dd');
  const allIpSet = {};
  const todayIpSet = {};
  let todayCount = 0;

  const matched = [];
  for (let i = values.length - 1; i >= 0; i--) {
    const r = values[i];
    const timeStr = String(r[0] || '');
    const datePart = timeStr.slice(0, 10);
    const ip = String(r[2] || '');
    const geo = String(r[3] || '');
    const isp = String(r[4] || '');
    const ev = String(r[5] || '');
    const platform = String(r[6] || '');
    const clientMode = String(r[7] || '');
    const screen = String(r[8] || '');
    const version = String(r[9] || '');
    const sessionId = String(r[10] || '');
    const ua = String(r[11] || '');

    if (ip) allIpSet[ip] = true;
    if (datePart === todayStr) {
      todayCount++;
      if (ip) todayIpSet[ip] = true;
    }

    if (fromDate && datePart < fromDate) continue;
    if (toDate && datePart > toDate) continue;
    if (filterEvent && ev.toLowerCase() !== filterEvent) continue;
    if (filterIp) {
      const hay = (ip + ' ' + geo + ' ' + isp + ' ' + platform + ' ' + ua).toLowerCase();
      if (hay.indexOf(filterIp) === -1) continue;
    }

    if (matched.length < limit) {
      matched.push({
        time: timeStr,
        iso: String(r[1] || ''),
        ip: ip,
        geo: geo,
        isp: isp,
        event: ev,
        platform: platform,
        clientMode: clientMode,
        screen: screen,
        version: version,
        sessionId: sessionId,
        ua: ua,
      });
    }
  }

  return jsonOut_({
    ok: true,
    total: totalRows,
    scanned: readCount,
    uniqueIps: Object.keys(allIpSet).length,
    todayCount: todayCount,
    todayUniqueIps: Object.keys(todayIpSet).length,
    matchedCount: matched.length,
    logs: matched,
  });
}
