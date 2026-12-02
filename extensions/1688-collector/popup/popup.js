'use strict';

const $ = (id) => document.getElementById(id);
const versionText = $('versionText');
const pageState = $('pageState');
const floatingCollectEnabled = $('floatingCollectEnabled');
const autoDownloadJson = $('autoDownloadJson');
const historyList = $('historyList');
const exportAllBtn = $('exportAllBtn');
const clearHistoryBtn = $('clearHistoryBtn');
const toast = $('toast');

let currentHistory = [];

function showToast(text) {
  toast.textContent = text;
  setTimeout(() => {
    if (toast.textContent === text) toast.textContent = '';
  }, 2500);
}

function sendMessage(action) {
  return new Promise((resolve) => {
    chrome.runtime.sendMessage({ action }, (res) => {
      if (chrome.runtime.lastError) resolve({ success: false, error: chrome.runtime.lastError.message });
      else resolve(res || { success: false });
    });
  });
}

function safeFileName(offerId, productName) {
  const clean = String(productName || '')
    .replace(/[\\/:*?"<>|\r\n\t]+/g, ' ')
    .replace(/\s+/g, ' ')
    .trim()
    .slice(0, 48);
  return `1688_${offerId}${clean ? '_' + clean : ''}.json`;
}

function downloadJson(payload, fileName) {
  const json = JSON.stringify(payload, null, 2);
  const blob = new Blob([json], { type: 'application/json;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = fileName;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
  setTimeout(() => URL.revokeObjectURL(url), 2000);
}

async function copyText(text) {
  if (navigator.clipboard && navigator.clipboard.writeText) {
    try {
      await navigator.clipboard.writeText(text);
      return true;
    } catch (_) {}
  }
  const area = document.createElement('textarea');
  area.value = text;
  area.style.cssText = 'position:fixed;left:-9999px;top:0;opacity:0';
  document.body.appendChild(area);
  area.select();
  let ok = false;
  try { ok = document.execCommand('copy'); } catch (_) {}
  document.body.removeChild(area);
  return ok;
}

function formatTime(iso) {
  if (!iso) return '';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return '';
  const pad = (n) => String(n).padStart(2, '0');
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

function renderHistory(items) {
  currentHistory = Array.isArray(items) ? items : [];
  exportAllBtn.disabled = currentHistory.length === 0;
  clearHistoryBtn.disabled = currentHistory.length === 0;
  historyList.innerHTML = '';

  if (currentHistory.length === 0) {
    const empty = document.createElement('div');
    empty.className = 'empty';
    empty.textContent = '暂无采集记录，打开 1688 商品详情页即可采集';
    historyList.appendChild(empty);
    return;
  }

  for (const item of currentHistory) {
    const row = document.createElement('div');
    row.className = 'item';

    const title = document.createElement('div');
    title.className = 'item-title';
    title.textContent = item.productName || `1688 商品 ${item.offerId}`;

    const meta = document.createElement('div');
    meta.className = 'item-meta';
    meta.innerHTML = `<span>ID: ${item.offerId} · SKU: ${item.skuCount || 0}</span><span>${formatTime(item.collectedAt)}</span>`;

    const actions = document.createElement('div');
    actions.className = 'item-actions';

    const dlBtn = document.createElement('button');
    dlBtn.type = 'button';
    dlBtn.className = 'btn primary';
    dlBtn.textContent = '下载 JSON';
    dlBtn.addEventListener('click', () => {
      downloadJson(item.data, safeFileName(item.offerId, item.productName));
      showToast(`已下载 ${item.offerId} JSON`);
    });

    const cpBtn = document.createElement('button');
    cpBtn.type = 'button';
    cpBtn.className = 'btn';
    cpBtn.textContent = '复制 JSON';
    cpBtn.addEventListener('click', async () => {
      const ok = await copyText(JSON.stringify(item.data, null, 2));
      showToast(ok ? '已复制 JSON 到剪贴板' : '复制失败');
    });

    const openBtn = document.createElement('button');
    openBtn.type = 'button';
    openBtn.className = 'btn';
    openBtn.textContent = '打开原链接';
    openBtn.addEventListener('click', () => {
      if (item.sourceUrl) chrome.tabs.create({ url: item.sourceUrl });
    });

    actions.append(dlBtn, cpBtn, openBtn);
    row.append(title, meta, actions);
    historyList.appendChild(row);
  }
}

async function inspectActiveTab() {
  try {
    const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
    const url = (tab && tab.url) || '';
    const match = url.match(/^https:\/\/detail\.1688\.com\/offer\/([1-9]\d{5,19})\.html/);
    if (match) {
      pageState.textContent = `已识别 1688 商品详情页（Offer ID: ${match[1]}），可直接在页面右侧悬浮面板点击采集。`;
    } else {
      pageState.textContent = '当前不是 1688 商品详情页。请打开 https://detail.1688.com/offer/*.html 进行采集。';
    }
  } catch (_) {
    pageState.textContent = '请打开 1688 商品详情页使用右侧悬浮面板采集。';
  }
}

async function init() {
  versionText.textContent = `v${chrome.runtime.getManifest().version}`;
  await inspectActiveTab();

  const settings = await chrome.storage.local.get(['floatingCollectEnabled', 'autoDownloadJson']);
  floatingCollectEnabled.checked = settings.floatingCollectEnabled !== false;
  autoDownloadJson.checked = Boolean(settings.autoDownloadJson);

  floatingCollectEnabled.addEventListener('change', () => {
    chrome.storage.local.set({ floatingCollectEnabled: floatingCollectEnabled.checked });
    showToast(floatingCollectEnabled.checked ? '已开启页面悬浮面板' : '已隐藏页面悬浮面板');
  });

  autoDownloadJson.addEventListener('change', () => {
    chrome.storage.local.set({ autoDownloadJson: autoDownloadJson.checked });
    showToast(autoDownloadJson.checked ? '已开启自动下载 JSON' : '已关闭自动下载 JSON');
  });

  exportAllBtn.addEventListener('click', () => {
    if (!currentHistory.length) return;
    const allData = currentHistory.map((item) => item.data);
    const stamp = new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-');
    downloadJson(allData, `1688_批量导出_${currentHistory.length}条_${stamp}.json`);
    showToast(`已合并导出 ${currentHistory.length} 条商品 JSON`);
  });

  clearHistoryBtn.addEventListener('click', async () => {
    await sendMessage('clearHistory');
    renderHistory([]);
    showToast('已清空本地历史记录');
  });

  const res = await sendMessage('getHistory');
  renderHistory(res && res.history ? res.history : []);
}

init();
