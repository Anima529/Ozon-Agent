'use strict';

import { allowedNetworkUrl } from './network-policy.js';
import { normalize1688Product } from './contracts/product-schema.js';

const COLLECTOR_RUNTIME_VERSION = '0.6.31';
const MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
const HISTORY_KEY = 'standalone1688History';
const MAX_HISTORY_ITEMS = 20;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;

const floatingTabs = new Map();
const floatingInFlight = new Map();
let historyMutationQueue = Promise.resolve();

const ACTION_FIELDS = {
  floatingCollectRegister: ['action', 'version', 'runtimeVersion', 'pageNonce', 'requestId', 'offerId', 'source'],
  floatingCollectStart: ['action', 'version', 'runtimeVersion', 'pageNonce', 'requestId', 'offerId', 'source'],
  read1688PageData: ['action', 'version', 'runtimeVersion', 'taskId', 'offerId', 'pageNonce'],
  fetchDescApi: ['action', 'version', 'runtimeVersion', 'taskId', 'offerId', 'pageNonce'],
  getHistory: ['action'],
  clearHistory: ['action'],
};

function randomUuid() {
  return crypto.randomUUID();
}

function validRequest(request) {
  if (!request || typeof request !== 'object' || Array.isArray(request) || typeof request.action !== 'string' || !ACTION_FIELDS[request.action]) {
    return false;
  }
  const allowed = new Set(ACTION_FIELDS[request.action]);
  return Object.keys(request).every((key) => allowed.has(key));
}

function collectorRuntimeFailure(message) {
  return message && message.runtimeVersion === COLLECTOR_RUNTIME_VERSION
    ? null
    : {
        success: false,
        status: 'refresh_required',
        error: '插件已更新，请刷新 1688 详情页后重试',
        runtimeVersion: COLLECTOR_RUNTIME_VERSION,
      };
}

function validOfferId(value) {
  return typeof value === 'string' && /^[1-9]\d{5,19}$/.test(value);
}

function exactDetailSource(raw) {
  let url;
  try { url = new URL(raw); } catch (_) { return null; }
  if (url.protocol !== 'https:' || url.hostname !== 'detail.1688.com' || url.username || url.password || url.port) return null;
  const match = url.pathname.match(/^\/offer\/([1-9]\d{5,19})\.html$/);
  return match ? { offerId: match[1], url: url.origin + url.pathname } : null;
}

function validFloatingEnvelope(request, sender) {
  if (!sender.tab || !Number.isInteger(sender.tab.id) || sender.frameId !== 0 || sender.id !== chrome.runtime.id) return null;
  if (request.version !== 1 || typeof request.pageNonce !== 'string' || !/^[0-9a-f]{64}$/.test(request.pageNonce)) return null;
  if (typeof request.requestId !== 'string' || !UUID_RE.test(request.requestId) || !validOfferId(request.offerId)) return null;
  if (!request.source || Object.prototype.toString.call(request.source) !== '[object Object]' || Object.keys(request.source).sort().join(',') !== 'kind,url' || request.source.kind !== 'detail_page') return null;
  const source = exactDetailSource(request.source.url);
  const current = exactDetailSource(sender.url || '');
  if (!source || !current || request.source.url !== source.url || source.offerId !== request.offerId || current.offerId !== request.offerId || source.url !== current.url) return null;
  return {
    tabId: sender.tab.id,
    documentId: typeof sender.documentId === 'string' ? sender.documentId : '',
    offerId: request.offerId,
    sourceUrl: source.url,
    pageNonce: request.pageNonce,
    runtimeVersion: request.runtimeVersion,
  };
}

function rememberFloatingRequest(seen, requestId) {
  seen.add(requestId);
  while (seen.size > 512) seen.delete(seen.values().next().value);
}

async function readHistory() {
  const stored = await chrome.storage.local.get(HISTORY_KEY);
  return Array.isArray(stored[HISTORY_KEY]) ? stored[HISTORY_KEY] : [];
}

function mutateHistory(operation) {
  const result = historyMutationQueue.then(async () => {
    const list = await readHistory();
    const updated = await operation(list);
    await chrome.storage.local.set({ [HISTORY_KEY]: updated });
    return updated;
  });
  historyMutationQueue = result.then(() => {}, () => {});
  return result;
}

async function saveCollectedRecord(offerId, data) {
  const entry = {
    offerId,
    sourceUrl: data.sourceUrl,
    productName: data.productName || '',
    skuCount: Array.isArray(data.skuList) ? data.skuList.length : 0,
    imageCount: Array.isArray(data.images) ? data.images.length : 0,
    collectedAt: new Date().toISOString(),
    data,
  };
  await mutateHistory((list) => {
    const filtered = list.filter((item) => item && item.offerId !== offerId);
    filtered.unshift(entry);
    return filtered.slice(0, MAX_HISTORY_ITEMS);
  });
  return entry;
}

async function findCachedByOfferId(offerId) {
  const list = await readHistory();
  return list.find((item) => item && item.offerId === offerId) || null;
}

function sendTaskToTab(context, message) {
  return new Promise((resolve) => {
    const target = context.documentId ? { documentId: context.documentId } : { frameId: 0 };
    chrome.tabs.sendMessage(context.tabId, message, target, (result) => {
      if (chrome.runtime.lastError) resolve({ success: false, error: chrome.runtime.lastError.message });
      else resolve(result || { success: false, error: '页面采集脚本未响应，请刷新页面后重试' });
    });
  });
}

function isCurrentFloatingContext(context) {
  const current = floatingTabs.get(context.tabId);
  return Boolean(
    current
      && current.pageNonce === context.pageNonce
      && current.offerId === context.offerId
      && current.sourceUrl === context.sourceUrl
      && current.documentId === context.documentId
      && current.runtimeVersion === context.runtimeVersion
      && current.navigationGeneration === context.navigationGeneration
  );
}

async function executeFloatingTask(context) {
  const extractionTab = floatingTabs.get(context.tabId);
  if (!extractionTab || !isCurrentFloatingContext(context)) {
    return { success: false, status: 'failed', error: '页面已切换，请重试采集' };
  }

  const taskId = randomUuid();
  extractionTab.activeTaskId = taskId;

  let extracted;
  try {
    extracted = await sendTaskToTab(context, {
      action: 'collect1688Task',
      version: 1,
      runtimeVersion: COLLECTOR_RUNTIME_VERSION,
      taskId,
      offerId: context.offerId,
      pageNonce: context.pageNonce,
    });
  } finally {
    const latestTab = floatingTabs.get(context.tabId);
    if (latestTab === extractionTab && latestTab.activeTaskId === taskId) {
      delete latestTab.activeTaskId;
    }
  }

  const runtimeFailure = collectorRuntimeFailure(extracted);
  if (runtimeFailure) return { ...runtimeFailure, taskId };

  if (!isCurrentFloatingContext(context) || extracted.pageNonce !== context.pageNonce || extracted.offerId !== context.offerId) {
    return { success: false, status: 'failed', taskId, error: '页面状态已过期，请刷新后重试' };
  }

  if (extracted.needsUserVerification) {
    return { success: false, status: 'needs_user_verification', taskId };
  }

  if (!extracted.success || !extracted.data) {
    return {
      success: false,
      status: 'failed',
      taskId,
      errorCode: extracted.errorCode || 'COLLECTION_FAILED',
      error: extracted.error || '未能完整解析商品数据，请确认页面加载完毕后重试',
    };
  }

  const outputData = normalize1688Product(extracted.data, context);
  const saved = await saveCollectedRecord(context.offerId, outputData);
  return {
    success: true,
    status: 'completed',
    taskId,
    offerId: context.offerId,
    collectedAt: saved.collectedAt,
    data: outputData,
  };
}

function startFloatingTask(context) {
  const key = `${context.tabId}:${context.offerId}`;
  if (floatingInFlight.has(key)) return floatingInFlight.get(key);
  const operation = executeFloatingTask(context).finally(() => floatingInFlight.delete(key));
  floatingInFlight.set(key, operation);
  return operation;
}

/**
 * 使用详情页已登记的文档和会话启动一次实时采集；页面尚未就绪时由工作台稍后再查。
 * @param {number} tabId 本次导入新打开的详情页标签
 * @param {string} offerId 工作台指定的商品编号
 * @returns {Promise<object>|null} 采集结果，未登记对应商品时返回空值
 */
export function collectRegisteredOffer(tabId, offerId) {
  const page = floatingTabs.get(tabId);
  if (!page || page.offerId !== offerId) {
    return null;
  }
  return startFloatingTask({ ...page, tabId });
}

async function handleFloatingMessage(request, sender) {
  const runtimeFailure = collectorRuntimeFailure(request);
  if (runtimeFailure) return runtimeFailure;
  const context = validFloatingEnvelope(request, sender);
  if (!context) return { success: false, error: '无效的 1688 详情页请求' };

  if (request.action === 'floatingCollectRegister') {
    const previous = floatingTabs.get(context.tabId);
    const sameDocument = previous && previous.documentId === context.documentId && previous.sourceUrl === context.sourceUrl && previous.pageNonce === request.pageNonce;
    const seen = sameDocument ? previous.seen : new Set();
    if (seen.has(request.requestId)) return { success: false, error: '重复请求' };
    rememberFloatingRequest(seen, request.requestId);
    floatingTabs.set(context.tabId, {
      pageNonce: request.pageNonce,
      offerId: context.offerId,
      sourceUrl: context.sourceUrl,
      documentId: context.documentId,
      runtimeVersion: context.runtimeVersion,
      navigationGeneration: sameDocument ? previous.navigationGeneration : Number((previous && previous.navigationGeneration) || 0) + 1,
      seen,
    });
    const cached = await findCachedByOfferId(context.offerId);
    return {
      success: true,
      status: cached ? 'completed' : 'ready',
      cached: cached ? { collectedAt: cached.collectedAt, data: cached.data } : null,
    };
  }

  const tabState = floatingTabs.get(context.tabId);
  if (!tabState || tabState.pageNonce !== request.pageNonce || tabState.offerId !== request.offerId || tabState.sourceUrl !== context.sourceUrl || tabState.documentId !== context.documentId || tabState.runtimeVersion !== context.runtimeVersion) {
    return { success: false, error: '页面会话不一致，请刷新页面重试' };
  }
  if (tabState.seen.has(request.requestId)) return { success: false, error: '重复请求' };
  rememberFloatingRequest(tabState.seen, request.requestId);

  if (request.action === 'floatingCollectStart') {
    return startFloatingTask({ ...context, navigationGeneration: tabState.navigationGeneration });
  }
  return { success: false, error: '未知操作' };
}

function validCollectorSubrequest(request, sender) {
  if (!sender.tab || !Number.isInteger(sender.tab.id) || sender.frameId !== 0 || request.version !== 1 || request.runtimeVersion !== COLLECTOR_RUNTIME_VERSION || !UUID_RE.test(request.taskId || '') || !validOfferId(request.offerId) || !/^[0-9a-f]{64}$/.test(request.pageNonce || '')) {
    return null;
  }
  const current = exactDetailSource(sender.url || '');
  const tabState = floatingTabs.get(sender.tab.id);
  const documentId = typeof sender.documentId === 'string' ? sender.documentId : '';
  if (!current || current.offerId !== request.offerId || !tabState || tabState.offerId !== request.offerId || tabState.sourceUrl !== current.url || tabState.pageNonce !== request.pageNonce || tabState.documentId !== documentId || tabState.runtimeVersion !== request.runtimeVersion || tabState.activeTaskId !== request.taskId) {
    return null;
  }
  return { tabId: sender.tab.id, offerId: request.offerId };
}

async function boundedText(response) {
  const length = Number(response.headers.get('content-length') || 0);
  if (length > MAX_RESPONSE_BYTES) throw new Error('response too large');
  if (!response.body || typeof response.body.getReader !== 'function') throw new Error('response stream unavailable');
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let total = 0;
  let text = '';
  while (true) {
    const chunk = await reader.read();
    if (chunk.done) break;
    total += chunk.value.byteLength;
    if (total > MAX_RESPONSE_BYTES) {
      await reader.cancel();
      throw new Error('response too large');
    }
    text += decoder.decode(chunk.value, { stream: true });
  }
  return text + decoder.decode();
}

async function restrictedFetch(url, kind) {
  const parsed = allowedNetworkUrl(url, kind);
  if (!parsed) throw new Error('network target rejected');
  const response = await fetch(parsed.href, {
    method: 'GET',
    redirect: 'manual',
    credentials: 'omit',
    signal: AbortSignal.timeout(10000),
  });
  if (response.type === 'opaqueredirect' || (response.status >= 300 && response.status < 400)) {
    throw new Error('redirect rejected');
  }
  if (!response.ok) throw new Error('upstream returned ' + response.status);
  return boundedText(response);
}

function mainWorldReadFailure(error) {
  const message = error && error.message ? String(error.message) : String(error || 'MAIN-world execution failed');
  const permissionDenied = /cannot access contents|host permission|permission denied|not allowed to access|missing host permission/i.test(message);
  return permissionDenied
    ? {
        success: false,
        status: 'permission_required',
        errorCode: 'MAIN_WORLD_PERMISSION_DENIED',
        error: '缺少 1688 页面访问权限，请重新加载插件并刷新页面',
        runtimeVersion: COLLECTOR_RUNTIME_VERSION,
      }
    : {
        success: false,
        status: 'failed',
        errorCode: 'MAIN_WORLD_EXECUTION_FAILED',
        error: message.slice(0, 500),
        runtimeVersion: COLLECTOR_RUNTIME_VERSION,
      };
}

async function readMainWorld(tabId, expectedOfferId) {
  const results = await chrome.scripting.executeScript({
    target: { tabId, frameIds: [0] },
    world: 'MAIN',
    args: [expectedOfferId],
    func: (expected) => {
      const own = (value, key) => {
        try {
          const descriptor = value && Object.getOwnPropertyDescriptor(value, key);
          return descriptor && Object.prototype.hasOwnProperty.call(descriptor, 'value') ? descriptor.value : undefined;
        } catch (_) {
          return undefined;
        }
      };
      const exactPage = (() => {
        try {
          const location = window.location;
          const match = location && String(location.pathname || '').match(/^\/offer\/([1-9]\d{5,19})\.html$/);
          return Boolean(location && location.protocol === 'https:' && location.hostname === 'detail.1688.com' && !location.username && !location.password && !location.port && match && match[1] === expected);
        } catch (_) {
          return false;
        }
      })();
      if (!exactPage) return null;
      const candidates = ['__INIT_DATA', '__INIT_DATA__', '__GLOBAL_DATA', 'globalData', 'context'].map((key) => own(window, key));
      const at = (value, path) => {
        let current = value;
        for (const key of path) {
          current = own(current, key);
          if (current === undefined || current === null) return undefined;
        }
        return current;
      };
      const addId = (set, value) => {
        if ((typeof value === 'string' || typeof value === 'number') && /^[1-9]\d{5,19}$/.test(`${value}`)) set.add(`${value}`);
      };
      const addUrlId = (set, value) => {
        if (typeof value !== 'string') return;
        const match = value.match(/\/offer\/([1-9]\d{5,19})\.html/);
        if (match) set.add(match[1]);
      };
      const hasExactIdentity = (value) => {
        const values = [
          at(value, ['result', 'data', 'product', 'fields', 'offerId']), at(value, ['result', 'data', 'product', 'fields', 'id']), at(value, ['result', 'data', 'product', 'fields', 'detailId']),
          at(value, ['result', 'data', 'gallery', 'fields', 'offerId']), at(value, ['result', 'data', 'gallery', 'fields', 'id']), at(value, ['result', 'data', 'gallery', 'fields', 'detailId']),
          at(value, ['result', 'global', 'offerId']), at(value, ['result', 'global', 'id']), at(value, ['result', 'global', 'detailId']),
          at(value, ['result', 'module', 'offerId']), at(value, ['result', 'module', 'id']), at(value, ['result', 'module', 'detailId']),
          at(value, ['result', 'global', 'globalData', 'model', 'offerDetail', 'offerId']), at(value, ['result', 'global', 'globalData', 'model', 'offerDetail', 'id']), at(value, ['result', 'global', 'globalData', 'model', 'offerDetail', 'detailId']),
          at(value, ['global', 'offerDetail', 'offerId']), at(value, ['global', 'offerDetail', 'id']), at(value, ['global', 'offerDetail', 'detailId']),
          at(value, ['offerDetail', 'offerId']), at(value, ['offerDetail', 'id']), at(value, ['offerDetail', 'detailId']),
        ];
        const urls = [at(value, ['result', 'global', 'globalData', 'model', 'offerDetail', 'detailUrl']), at(value, ['global', 'offerDetail', 'detailUrl']), at(value, ['offerDetail', 'detailUrl'])];
        const ids = new Set();
        for (const candidate of values) addId(ids, candidate);
        for (const candidate of urls) addUrlId(ids, candidate);
        return ids.size === 1 && ids.has(expected);
      };
      const allowedKeys = [
        'result','data','global','module','globalData','model','product','fields','offerId','id','detailId','detailUrl','gallery','offerImgList','mainImage','imageList','images','mainImageList','subject','title','productTitle','description','htmlContent','html','content','text','detailText','summary','productParams','attributes','name','value','label','featureAttributes','mainPrice','finalPriceModel','tradeWithoutPromotion','priceModel','offerPriceRanges','currentPrices','disPriceRanges','offerMaxPrice','offerMinPrice','skuMapOriginal','specAttrs','price','discountPrice','salePrice','quantity','stock','canBookCount','canBookedAmount','skuTradeSupported','productPackInfo','pieceWeightScale','pieceWeightScaleInfo','unitWeight','unitSize','packageSize','packageDimensions','dimensions','length','width','height','weight','l','w','h','screen','tempModel','offerDetail','customizedProcessingModel','nySkuModel','skuModel','skuProps','skuMap','skuInfoMap','skuPriceMap','skuName','specId','_skuId','skuId','sku1','sku2','sku3','sku4','sku5','sku6','fid','prop','propName','values','valueList','tradeModel','minPrice','maxPrice','beginAmount','endAmount','detailDescription','freightInfo','location','leafCategoryId','categoryId','categoryName','categoryPath','trade','logisticInfo','galleryOfferImgList','fullPathImageURI','url','src','original','imageUrl','imgUrl','summImageURI','_descHtml'
      ];
      let nodes = 0;
      let chars = 0;
      const copy = (value, depth) => {
        if (++nodes > 20000 || depth > 12) throw new Error('budget');
        if (value === null || typeof value === 'boolean' || typeof value === 'number') return value;
        if (typeof value === 'string') {
          const text = value.slice(0, 200000);
          chars += text.length;
          if (chars > 1800000) throw new Error('budget');
          return text;
        }
        if (!value || typeof value !== 'object') return undefined;
        if (Array.isArray(value)) {
          const output = [];
          const length = Math.min(Number(own(value, 'length')) || 0, 300);
          for (let index = 0; index < length; index++) {
            const item = own(value, String(index));
            if (item !== undefined) output.push(copy(item, depth + 1));
          }
          return output;
        }
        const output = {};
        for (const key of allowedKeys) {
          const item = own(value, key);
          if (item !== undefined && typeof item !== 'function') output[key] = copy(item, depth + 1);
        }
        return output;
      };
      const merge = (left, right) => {
        if (!left || typeof left !== 'object' || Array.isArray(left) || !right || typeof right !== 'object' || Array.isArray(right)) {
          return left === undefined || left === null ? right : left;
        }
        for (const key of allowedKeys) {
          if (!Object.prototype.hasOwnProperty.call(right, key)) continue;
          if (!Object.prototype.hasOwnProperty.call(left, key)) left[key] = right[key];
          else left[key] = merge(left[key], right[key]);
        }
        return left;
      };
      const stableExactSkuAvailable = (value) => {
        const lists = [
          at(value, ['result', 'data', 'mainPrice', 'fields', 'finalPriceModel', 'tradeWithoutPromotion', 'skuMapOriginal']),
          at(value, ['result', 'global', 'globalData', 'model', 'tradeModel', 'skuMap']),
          at(value, ['result', 'global', 'globalData', 'model', 'customizedProcessingModel', 'skuModel', 'skuMapOriginal']),
          at(value, ['result', 'global', 'globalData', 'model', 'customizedProcessingModel', 'skuModel', 'skuMap']),
          at(value, ['result', 'global', 'globalData', 'model', 'customizedProcessingModel', 'nySkuModel', 'skuInfoMap']),
        ];
        const validIdentity = (identity) => (typeof identity === 'string' || typeof identity === 'number') && String(identity).trim().length > 0 && String(identity).length <= 256;
        const hasIdentity = (entry) => {
          if (!entry || typeof entry !== 'object' || Array.isArray(entry)) return false;
          const identities = [own(entry, 'skuId'), own(entry, '_skuId'), own(entry, 'specId')];
          return identities.some(validIdentity);
        };
        for (const list of lists) {
          if (Array.isArray(list)) {
            if (list.length > 300) continue;
            for (let index = 0; index < list.length; index++) {
              const entry = own(list, String(index));
              if (hasIdentity(entry)) return true;
            }
            continue;
          }
          if (!list || typeof list !== 'object') continue;
          const keys = Object.keys(list);
          if (keys.length === 0 || keys.length > 300) continue;
          for (const key of keys) {
            const entry = own(list, key);
            if (!entry || typeof entry !== 'object' || Array.isArray(entry)) continue;
            if (hasIdentity(entry) || validIdentity(key)) return true;
          }
        }
        const propertyLists = [
          at(value, ['result', 'global', 'globalData', 'model', 'offerDetail', 'skuProps']),
          at(value, ['result', 'global', 'globalData', 'model', 'customizedProcessingModel', 'nySkuModel', 'skuProps']),
          at(value, ['result', 'global', 'globalData', 'model', 'customizedProcessingModel', 'skuModel', 'skuProps']),
        ];
        for (const properties of propertyLists) {
          if (!Array.isArray(properties) || properties.length > 20) continue;
          for (let propertyIndex = 0; propertyIndex < properties.length; propertyIndex++) {
            const values = own(own(properties, String(propertyIndex)), 'value');
            if (!Array.isArray(values) || values.length > 300) continue;
            for (let valueIndex = 0; valueIndex < values.length; valueIndex++) {
              if (hasIdentity(own(values, String(valueIndex)))) return true;
            }
          }
        }
        return false;
      };
      const boundedReactSkuList = () => {
        let buttons;
        try { buttons = document.querySelectorAll('button.sku-filter-button'); } catch (_) { return null; }
        if (!buttons || buttons.length === 0 || buttons.length > 120) return null;
        const lists = [];
        const seenLists = new Set();
        let propertyCount = 0;
        let fiberNodes = 0;
        let stringChars = 0;
        let invalid = false;
        const rememberProps = (props) => {
          if (!props || typeof props !== 'object') return;
          const featureName = own(props, 'featureName');
          if (featureName !== '\u89c4\u683c' && featureName !== '\u989c\u8272') return;
          const list = own(props, 'dataList');
          if (!Array.isArray(list) || list.length === 0 || list.length > 300) { invalid = true; return; }
          if (!seenLists.has(list)) { seenLists.add(list); lists.push(list); }
        };
        for (let buttonIndex = 0; buttonIndex < buttons.length && !invalid; buttonIndex++) {
          const button = buttons[buttonIndex];
          let propertyNames;
          try { propertyNames = Object.getOwnPropertyNames(button); } catch (_) { invalid = true; break; }
          propertyCount += propertyNames.length;
          if (propertyNames.length > 80 || propertyCount > 6000) { invalid = true; break; }
          for (const propertyName of propertyNames) {
            if (!/^__react(?:Fiber|Props)\$/.test(propertyName)) continue;
            let current = own(button, propertyName);
            if (propertyName.startsWith('__reactProps$')) rememberProps(current);
            else {
              for (let depth = 0; current && typeof current === 'object' && depth < 12; depth++) {
                fiberNodes++;
                if (fiberNodes > 1500) { invalid = true; break; }
                rememberProps(own(current, 'memoizedProps'));
                rememberProps(own(current, 'pendingProps'));
                current = own(current, 'return');
              }
            }
            if (invalid) break;
          }
        }
        if (invalid || lists.length !== 1) return null;
        const source = lists[0];
        const output = [];
        const safeScalar = (value) => {
          if (typeof value === 'number') return Number.isFinite(value) ? value : undefined;
          if (typeof value !== 'string') return undefined;
          if (value.length > 512) { invalid = true; return undefined; }
          stringChars += value.length;
          if (stringChars > 120000) { invalid = true; return undefined; }
          return value;
        };
        const safeSkuImage = (value) => {
          if (typeof value !== 'string' || value.length === 0 || value.length > 512) return undefined;
          let parsed;
          try { parsed = new URL(value); } catch (_) { return undefined; }
          if (parsed.protocol !== 'https:' || parsed.username || parsed.password || parsed.port) return undefined;
          if (parsed.hostname !== 'cbu01.alicdn.com' && parsed.hostname !== 'itemcdn.tmall.com') return undefined;
          parsed.search = '';
          parsed.hash = '';
          const normalized = parsed.href;
          const lower = normalized.toLowerCase();
          if (lower.endsWith('.svg')) return undefined;
          const bad = ['transparent','spacer','blank','1x1','placeholder','avatar','logo','icon','-tps-','gg_dtc','-gg_'];
          for (const marker of bad) if (lower.includes(marker)) return undefined;
          if (lower.includes('_sum') && !/\.jpe?g_sum\.jpe?g$/i.test(lower)) return undefined;
          return normalized;
        };
        for (let index = 0; index < source.length && !invalid; index++) {
          const entry = own(source, String(index));
          if (!entry || typeof entry !== 'object') continue;
          const projectedEntry = {};
          for (const field of ['skuId', 'skuKey', 'specId', 'specAttrs', 'price', 'discountPrice', 'canBookCount']) {
            const safe = safeScalar(own(entry, field));
            if (safe !== undefined) projectedEntry[field] = safe;
          }
          const labels = own(entry, 'currentLabelProps');
          const label = safeScalar(own(labels, 'label'));
          const rawImage = safeScalar(own(labels, 'imageUrl'));
          const imageUrl = safeSkuImage(rawImage);
          if (label !== undefined || imageUrl !== undefined) {
            projectedEntry.currentLabelProps = {};
            if (label !== undefined) projectedEntry.currentLabelProps.label = label;
            if (imageUrl !== undefined) projectedEntry.currentLabelProps.imageUrl = imageUrl;
          }
          if (!projectedEntry.specAttrs || !(projectedEntry.skuId || projectedEntry.skuKey || projectedEntry.specId)) continue;
          output.push(projectedEntry);
        }
        return invalid || output.length === 0 ? null : output;
      };
      const seen = new Set();
      let projected = null;
      let stableExactSkuSeen = false;
      try {
        for (const value of candidates) {
          if (!value || typeof value !== 'object' || seen.has(value) || !hasExactIdentity(value)) continue;
          seen.add(value);
          if (stableExactSkuAvailable(value)) stableExactSkuSeen = true;
          projected = merge(projected, copy(value, 0));
        }
        if (projected && !stableExactSkuSeen && !stableExactSkuAvailable(projected)) {
          const reactSkuDataList = boundedReactSkuList();
          const model = at(projected, ['result', 'global', 'globalData', 'model']);
          if (reactSkuDataList && model && typeof model === 'object' && !Array.isArray(model)) model.reactSkuDataList = reactSkuDataList;
        }
        return projected;
      } catch (_) {
        return null;
      }
    },
  });
  return results && results[0] ? results[0].result : null;
}

chrome.runtime.onMessage.addListener((request, sender, sendResponse) => {
  if (!sender || sender.id !== chrome.runtime.id || !validRequest(request)) {
    sendResponse({ success: false, error: 'invalid extension message' });
    return false;
  }

  let promise;
  switch (request.action) {
    case 'floatingCollectRegister':
    case 'floatingCollectStart':
      promise = handleFloatingMessage(request, sender);
      break;
    case 'read1688PageData': {
      const runtimeFailure = collectorRuntimeFailure(request);
      const context = runtimeFailure ? null : validCollectorSubrequest(request, sender);
      promise = runtimeFailure
        ? Promise.resolve(runtimeFailure)
        : context
          ? readMainWorld(context.tabId, context.offerId)
              .then((data) =>
                data
                  ? { success: true, data, runtimeVersion: COLLECTOR_RUNTIME_VERSION }
                  : {
                      success: false,
                      status: 'failed',
                      errorCode: 'MAIN_WORLD_DATA_UNAVAILABLE',
                      error: 'structured product provenance unavailable',
                      runtimeVersion: COLLECTOR_RUNTIME_VERSION,
                    }
              )
              .catch(mainWorldReadFailure)
          : Promise.resolve({
              success: false,
              status: 'failed',
              errorCode: 'MAIN_WORLD_CONTEXT_INVALID',
              error: 'invalid collector task context',
              runtimeVersion: COLLECTOR_RUNTIME_VERSION,
            });
      break;
    }
    case 'fetchDescApi': {
      const runtimeFailure = collectorRuntimeFailure(request);
      if (runtimeFailure) {
        promise = Promise.resolve(runtimeFailure);
      } else if (!validCollectorSubrequest(request, sender)) {
        promise = Promise.resolve({ success: false, error: 'invalid collector task context', runtimeVersion: COLLECTOR_RUNTIME_VERSION });
      } else {
        promise = restrictedFetch('https://www.alibaba.com/event/app/mainAction/desc.htm?detailId=' + request.offerId, 'desc')
          .then((text) => {
            let json = {};
            try { json = JSON.parse(text); } catch (_) {}
            return { html: (json.data && json.data.productHtmlDescription) || '', runtimeVersion: COLLECTOR_RUNTIME_VERSION };
          });
      }
      break;
    }
    case 'getHistory':
      promise = readHistory().then((history) => ({ success: true, history }));
      break;
    case 'clearHistory':
      promise = chrome.storage.local.remove(HISTORY_KEY).then(() => ({ success: true }));
      break;
    default:
      promise = Promise.resolve({ success: false, error: 'unknown action' });
  }

  Promise.resolve(promise)
    .then(sendResponse)
    .catch((error) => sendResponse({ success: false, error: (error && error.message) || 'operation failed' }));
  return true;
});

if (chrome.tabs && chrome.tabs.onRemoved) {
  chrome.tabs.onRemoved.addListener((tabId) => {
    floatingTabs.delete(tabId);
  });
}
