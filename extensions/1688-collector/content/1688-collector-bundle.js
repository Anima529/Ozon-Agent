(function(){'use strict';var COLLECTOR_RUNTIME_VERSION='0.6.31';let collectorPageNonceV1='';function setCollectorPageNonceV1(value){collectorPageNonceV1=value;}function clearCollectorPageNonceV1(){collectorPageNonceV1='';}function currentCollectorPageNonceV1(){return collectorPageNonceV1;}
/**
 * 1688 Product Page Content Script — v0.6.31
 * Standalone 1688 detail-page structured extractor & local JSON exporter.
 */

(function () {
  'use strict';

  var pageUrl;
  try {
    pageUrl = new URL(window.location.href);
  } catch (_) {
    return;
  }
  if (pageUrl.protocol !== 'https:' || pageUrl.hostname !== 'detail.1688.com' || pageUrl.port) return;
  var offerId = (pageUrl.pathname.match(/^\/offer\/(\d+)\.html$/) || [])[1] || '';
  if (!offerId) return;
  // Query strings and fragments may contain navigation secrets. Keep only the
  // canonical detail-page URL inside the isolated collector runtime.
  var href = pageUrl.origin + pageUrl.pathname;

  var MAX_POLL_TIME = 5000;
  var POLL_INTERVAL = 300;
  var MAX_POLLS = Math.ceil(MAX_POLL_TIME / POLL_INTERVAL);

  function toAbsolute(url) {
    if (!url) return '';
    try { return new URL(url, window.location.origin).href; } catch(e) { return url; }
  }

  function isGifImage(url) {
    if (!url) return false;
    var L = String(url).toLowerCase();
    if (/\.gif(?:$|[?#])/i.test(L)) return true;
    try {
      var parsed = new URL(url, window.location.origin);
      var formatKeys = ['format', 'fm', 'type', 'ext', 'extension', 'image_format'];
      return formatKeys.some(function (key) { return /^gif$/i.test(parsed.searchParams.get(key) || ''); });
    } catch (e) { return false; }
  }

  function isValidImage(url) {
    if (!url || url.startsWith('data:')) return false;
    var L = url.toLowerCase();
    if (L.endsWith('.svg') || isGifImage(url)) return false;
    var bad = ['transparent','spacer','blank','1x1','placeholder','avatar','logo','icon','-tps-','_sum','gg_dtc','-gg_'];
    for (var i = 0; i < bad.length; i++) { if (L.indexOf(bad[i]) !== -1) return false; }
    return true;
  }

  function stripGifImagesFromHtml(html) {
    if (!html) return '';
    try {
      var wrapper = document.createElement('div');
      wrapper.innerHTML = String(html);
      Array.from(wrapper.querySelectorAll('img,source')).forEach(function (node) {
        var attributes = ['src', 'data-src', 'data-original', 'data-lazyload', 'srcset'];
        var containsGif = attributes.some(function (attribute) {
          var value = node.getAttribute(attribute);
          if (!value) return false;
          return attribute === 'srcset'
            ? value.split(',').some(function (candidate) { return isGifImage(candidate.trim().split(/\s+/)[0]); })
            : isGifImage(value);
        });
        if (containsGif) node.remove();
      });
      return wrapper.innerHTML;
    } catch (e) {
      return String(html);
    }
  }

  function isValidSkuImage(url) {
    if (!url) return false;
    var lower = String(url).toLowerCase();
    if (!/\.jpe?g_sum\.jpe?g$/i.test(lower)) return isValidImage(url);
    var bad = ['transparent','spacer','blank','1x1','placeholder','avatar','logo','icon','-tps-','gg_dtc','-gg_'];
    for (var i = 0; i < bad.length; i++) if (lower.indexOf(bad[i]) !== -1) return false;
    return true;
  }

  var SKU_IMAGE_HOSTS = { 'cbu01.alicdn.com': true, 'itemcdn.tmall.com': true };
  var SKU_SOURCE_SELECTOR = '.sku-filter-button, .module-od-sku-selection button, .module-od-sku-selection .v-flex';

  function recordSkuImageDiagnostic(diagnostic, field, value) {
    if (!diagnostic || !value) return;
    if (!diagnostic[field]) diagnostic[field] = {};
    diagnostic[field][String(value).slice(0, 80)] = true;
  }

  function canonicalSkuImageUrl(value, diagnostic, sourceAttribute) {
    var raw = String(value || '').trim();
    if (!raw) return '';
    recordSkuImageDiagnostic(diagnostic, 'sourceAttributes', sourceAttribute);
    try {
      var parsed = new URL(raw, window.location.origin);
      recordSkuImageDiagnostic(diagnostic, 'hostnames', parsed.hostname || 'none');
      if (parsed.protocol !== 'https:') { recordSkuImageDiagnostic(diagnostic, 'rejections', 'protocol'); return ''; }
      if (parsed.username || parsed.password) { recordSkuImageDiagnostic(diagnostic, 'rejections', 'credentials'); return ''; }
      if (parsed.port) { recordSkuImageDiagnostic(diagnostic, 'rejections', 'port'); return ''; }
      if (!SKU_IMAGE_HOSTS[parsed.hostname]) { recordSkuImageDiagnostic(diagnostic, 'rejections', 'hostname'); return ''; }
      parsed.search = '';
      parsed.hash = '';
      if (!isValidSkuImage(parsed.href)) { recordSkuImageDiagnostic(diagnostic, 'rejections', 'image-shape'); return ''; }
      return parsed.href;
    } catch(e) {
      recordSkuImageDiagnostic(diagnostic, 'rejections', 'parse');
      return '';
    }
  }

  function srcsetCandidates(value) {
    var parts = String(value || '').split(',');
    var result = [];
    for (var i = 0; i < parts.length; i++) {
      var candidate = parts[i].trim().split(/\s+/)[0];
      if (candidate) result.push(candidate);
    }
    return result;
  }

  function backgroundCandidates(value) {
    var result = [];
    var pattern = /url\(\s*(['"]?)(.*?)\1\s*\)/gi;
    var match;
    while ((match = pattern.exec(String(value || ''))) && result.length < 8) {
      if (match[2]) result.push(match[2]);
    }
    return result;
  }

  function firstSkuImageForElement(element, diagnostic) {
    if (!element || !element.getAttribute) return { image: '', invalid: false };
    var candidates = [];
    try { candidates.push({ value: element.currentSrc || '', attr: 'currentSrc' }); } catch(e) {}
    var attrs = ['src', 'data-src', 'data-original', 'data-lazy'];
    for (var ai = 0; ai < attrs.length; ai++) candidates.push({ value: element.getAttribute(attrs[ai]) || '', attr: attrs[ai] });
    var srcsets = srcsetCandidates(element.getAttribute('srcset') || '');
    for (var si = 0; si < srcsets.length; si++) candidates.push({ value: srcsets[si], attr: 'srcset' });
    var backgrounds = backgroundCandidates(element.getAttribute('style') || '');
    for (var bi = 0; bi < backgrounds.length; bi++) candidates.push({ value: backgrounds[bi], attr: 'background-image' });
    var hadCandidate = false;
    for (var ci = 0; ci < candidates.length; ci++) {
      if (String(candidates[ci].value || '').trim()) hadCandidate = true;
      var selected = canonicalSkuImageUrl(candidates[ci].value, diagnostic, candidates[ci].attr);
      if (selected) return { image: selected, invalid: false };
    }
    return { image: '', invalid: hadCandidate };
  }

  function resolveSkuScopeImageEvidence(scope, diagnostic) {
    if (!scope || !scope.querySelectorAll) return { image: '', invalid: false };
    var elements = [];
    if (scope.matches && scope.matches('img,source,[style*="background-image"]')) elements.push(scope);
    var nested = scope.querySelectorAll('img,source,[style*="background-image"]');
    for (var ni = 0; ni < nested.length; ni++) elements.push(nested[ni]);
    var unique = {};
    var invalid = false;
    for (var ei = 0; ei < elements.length; ei++) {
      var evidence = firstSkuImageForElement(elements[ei], diagnostic);
      if (evidence.invalid) invalid = true;
      if (evidence.image) unique[evidence.image] = true;
    }
    var urls = Object.keys(unique);
    recordSkuImageDiagnostic(diagnostic, 'distinctCounts', String(urls.length));
    if (urls.length > 1) invalid = true;
    return { image: !invalid && urls.length === 1 ? urls[0] : '', invalid: invalid };
  }

  function normalizedSkuSourceText(source) {
    return String(source && source.textContent || '').replace(/[\u200b-\u200d\ufeff]/g, '').replace(/\s+/g, ' ').trim().toLowerCase();
  }

  function sameSemanticSkuSource(left, right) {
    if (!left || !right || left === right) return left === right;
    var ancestor = null;
    if (left.contains && left.contains(right)) ancestor = left;
    else if (right.contains && right.contains(left)) ancestor = right;
    if (!ancestor) return false;
    if (ancestor.matches && ancestor.matches('button,.sku-filter-button')) return true;
    var leftText = normalizedSkuSourceText(left);
    return !!leftText && leftText === normalizedSkuSourceText(right);
  }

  function semanticSkuSourceCount(scope) {
    var sources = [];
    if (scope.matches && scope.matches(SKU_SOURCE_SELECTOR)) sources.push(scope);
    var nested = scope.querySelectorAll(SKU_SOURCE_SELECTOR);
    for (var si = 0; si < nested.length; si++) sources.push(nested[si]);
    var groups = [];
    for (var sourceIndex = 0; sourceIndex < sources.length; sourceIndex++) {
      var source = sources[sourceIndex];
      var groupFound = false;
      for (var groupIndex = 0; groupIndex < groups.length && !groupFound; groupIndex++) {
        for (var memberIndex = 0; memberIndex < groups[groupIndex].length; memberIndex++) {
          if (sameSemanticSkuSource(source, groups[groupIndex][memberIndex])) {
            groups[groupIndex].push(source);
            groupFound = true;
            break;
          }
        }
      }
      if (!groupFound) groups.push([source]);
    }
    return groups.length;
  }

  function rejectSkuScope(diagnostic, reason) {
    recordSkuImageDiagnostic(diagnostic, 'scopeRejections', reason);
    return null;
  }

  function smallestSingleSkuScope(source, diagnostic) {
    if (!source || !source.querySelectorAll) return rejectSkuScope(diagnostic, 'invalid-source');
    var scope = source;
    var depth = 0;
    while (scope && depth < 6) {
      if (scope.matches && scope.matches('.module-od-sku-selection')) return rejectSkuScope(diagnostic, 'module-boundary');
      var semanticCount = semanticSkuSourceCount(scope);
      if (semanticCount > 1) return rejectSkuScope(diagnostic, 'multiple-options');
      var hasMedia = (scope.matches && scope.matches('img,source,[style*="background-image"]')) || scope.querySelector('img,source,[style*="background-image"]');
      if (semanticCount === 1 && hasMedia) {
        diagnostic.scopeAcceptedCount = Number(diagnostic.scopeAcceptedCount || 0) + 1;
        return scope;
      }
      scope = scope.parentElement;
      depth++;
    }
    return rejectSkuScope(diagnostic, scope ? 'depth-limit' : 'no-local-media');
  }

  function safeDomSkuImage(scope, diagnostic) {
    return resolveSkuScopeImageEvidence(scope, diagnostic).image;
  }

  function safeDomSkuButtonImageEvidence(source, diagnostic) {
    diagnostic.optionSourceResolveCount = Number(diagnostic.optionSourceResolveCount || 0) + 1;
    var scope = smallestSingleSkuScope(source, diagnostic);
    return scope ? resolveSkuScopeImageEvidence(scope, diagnostic) : { image: '', invalid: false };
  }

  function logSkuImageDiagnostic(branch, count, diagnostic) {
    var safe = { branch: branch, count: count, sourceAttributes: [], hostnames: [], rejectionReasons: [], distinctCounts: [], scopeRejectionReasons: [] };
    var mappings = [['sourceAttributes', 'sourceAttributes'], ['hostnames', 'hostnames'], ['rejections', 'rejectionReasons'], ['distinctCounts', 'distinctCounts'], ['scopeRejections', 'scopeRejectionReasons']];
    for (var mi = 0; mi < mappings.length; mi++) safe[mappings[mi][1]] = Object.keys(diagnostic[mappings[mi][0]] || {}).slice(0, 16);
    safe.optionSourceResolveCount = Number(diagnostic.optionSourceResolveCount || 0);
    safe.scopeAcceptedCount = Number(diagnostic.scopeAcceptedCount || 0);
    console.log('[1688Collector] sku-image-schema ' + JSON.stringify(safe));
  }

  function decodeSkuText(value) {
    var raw = String(value || '');
    if (!raw || raw.length > 1000) return '';
    try {
      var textarea = document.createElement('textarea');
      textarea.innerHTML = raw.replace(/</g, '&lt;').replace(/>/g, '&gt;');
      return textarea.value;
    } catch (_) {
      return raw.replace(/&gt;|&#62;|&#x3e;/gi, '>').replace(/&amp;/gi, '&');
    }
  }

  // Decode each source field before joining it.  Chrome's textarea HTML
  // decoder removes NUL characters, so joining first with `\u0000` can merge
  // a SKU's final axis value with its specId and break boundary matching.
  function decodeSkuParts(values) {
    return (Array.isArray(values) ? values : [values]).filter(function(value) {
      return value !== undefined && value !== null && String(value).trim();
    }).map(function(value) {
      return decodeSkuText(value);
    }).filter(Boolean).join(' | ').trim();
  }

  function normalizedColorLabel(value) {
    return decodeSkuText(value).replace(/[\u200b-\u200d\ufeff]/g, '').replace(/\s+/g, ' ').trim().toLowerCase();
  }

  function exactColorButtonImages() {
    var diagnostic = {};
    var evidenceByLabel = Object.create(null);
    var buttons = document.querySelectorAll('button.sku-filter-button');
    var buttonCount = Math.min(buttons.length, 120);
    if (buttons.length > 120) recordSkuImageDiagnostic(diagnostic, 'rejections', 'button-budget');
    for (var buttonIndex = 0; buttonIndex < buttonCount; buttonIndex++) {
      var button = buttons[buttonIndex];
      var labels = button.querySelectorAll('.label-name');
      var images = button.querySelectorAll('img.ant-image-img');
      if (labels.length !== 1) continue;
      var label = normalizedColorLabel(labels[0].textContent || '');
      if (!label || label.length > 120) continue;
      if (!evidenceByLabel[label]) evidenceByLabel[label] = { urls: Object.create(null), invalid: false };
      var labelEvidence = evidenceByLabel[label];
      if (images.length !== 1) { labelEvidence.invalid = true; continue; }
      var imageEvidence = firstSkuImageForElement(images[0], diagnostic);
      if (imageEvidence.invalid || !imageEvidence.image) labelEvidence.invalid = true;
      if (imageEvidence.image) labelEvidence.urls[imageEvidence.image] = true;
    }
    var exact = Object.create(null);
    var conflictLabels = 0; var invalidLabels = 0;
    var labels = Object.keys(evidenceByLabel);
    for (var labelIndex = 0; labelIndex < labels.length; labelIndex++) {
      var current = evidenceByLabel[labels[labelIndex]];
      var urls = Object.keys(current.urls);
      if (!current.invalid && urls.length === 1) exact[labels[labelIndex]] = urls[0];
      else {
        if (urls.length > 1) conflictLabels++;
        if (current.invalid || urls.length === 0) invalidLabels++;
      }
    }
    return { images: exact, buttonCount: buttons.length, uniqueLabels: Object.keys(exact).length, conflictLabels: conflictLabels, invalidLabels: invalidLabels, diagnostic: diagnostic };
  }

  function normalizedFullSkuLabel(value) {
    return normalizedColorLabel(value).replace(/\s*>\s*/g, '>');
  }

  function exactFullSkuRowImages() {
    var diagnostic = {};
    var evidenceByLabel = Object.create(null);
    var rows = document.querySelectorAll('.expand-view-item.v-flex');
    var rowCount = Math.min(rows.length, 300);
    if (rows.length > 300) recordSkuImageDiagnostic(diagnostic, 'rejections', 'row-budget');
    for (var rowIndex = 0; rowIndex < rowCount; rowIndex++) {
      var row = rows[rowIndex];
      var labels = row.querySelectorAll('.item-label');
      var ownLabels = [];
      for (var labelIndex = 0; labelIndex < labels.length; labelIndex++) {
        if (!labels[labelIndex].closest || labels[labelIndex].closest('.expand-view-item.v-flex') === row) ownLabels.push(labels[labelIndex]);
      }
      if (ownLabels.length !== 1) continue;
      var title = String(ownLabels[0].getAttribute('title') || '').trim();
      var label = normalizedFullSkuLabel(title || ownLabels[0].textContent || '');
      if (!label || label.length > 300) continue;
      if (!evidenceByLabel[label]) evidenceByLabel[label] = { urls: Object.create(null), invalid: false };
      var labelEvidence = evidenceByLabel[label];
      var images = row.querySelectorAll('.item-image-icon img.ant-image-img');
      if (images.length === 0) images = row.querySelectorAll('img.ant-image-img');
      var ownImages = [];
      for (var imageIndex = 0; imageIndex < images.length; imageIndex++) {
        if (!images[imageIndex].closest || images[imageIndex].closest('.expand-view-item.v-flex') === row) ownImages.push(images[imageIndex]);
      }
      if (ownImages.length === 0) { labelEvidence.invalid = true; continue; }
      var rowUrls = Object.create(null); var rowInvalid = false;
      for (var ownImageIndex = 0; ownImageIndex < ownImages.length; ownImageIndex++) {
        var imageEvidence = firstSkuImageForElement(ownImages[ownImageIndex], diagnostic);
        if (imageEvidence.invalid || !imageEvidence.image) rowInvalid = true;
        if (imageEvidence.image) rowUrls[imageEvidence.image] = true;
      }
      var rowDistinct = Object.keys(rowUrls);
      if (rowInvalid || rowDistinct.length !== 1) labelEvidence.invalid = true;
      for (var rowUrlIndex = 0; rowUrlIndex < rowDistinct.length; rowUrlIndex++) labelEvidence.urls[rowDistinct[rowUrlIndex]] = true;
    }
    var imagesByLabel = Object.create(null); var matchedLabels = Object.create(null);
    var labels = Object.keys(evidenceByLabel); var conflictLabels = 0; var invalidLabels = 0;
    for (var evidenceIndex = 0; evidenceIndex < labels.length; evidenceIndex++) {
      var currentLabel = labels[evidenceIndex]; var current = evidenceByLabel[currentLabel]; var urls = Object.keys(current.urls);
      matchedLabels[currentLabel] = true;
      if (!current.invalid && urls.length === 1) imagesByLabel[currentLabel] = urls[0];
      else {
        if (urls.length > 1) conflictLabels++;
        if (current.invalid || urls.length === 0) invalidLabels++;
      }
    }
    return { images: imagesByLabel, matchedLabels: matchedLabels, rowCount: rows.length, uniqueLabels: Object.keys(imagesByLabel).length, conflictLabels: conflictLabels, invalidLabels: invalidLabels, diagnostic: diagnostic };
  }

  // The final 1688 template renders each complete SKU label and its thumbnail
  // together inside .gyp-pro-table-title. Keep the lookup row-local so fixed
  // table clones and unrelated gallery images cannot be paired with a SKU.
  function exactGypTableSkuRowImages() {
    var diagnostic = {};
    var evidenceByLabel = Object.create(null);
    var titleCells = document.querySelectorAll('tr.ant-table-row .gyp-pro-table-title');
    var cellCount = Math.min(titleCells.length, 300);
    if (titleCells.length > 300) recordSkuImageDiagnostic(diagnostic, 'rejections', 'gyp-row-budget');
    for (var cellIndex = 0; cellIndex < cellCount; cellIndex++) {
      var titleCell = titleCells[cellIndex];
      var labels = titleCell.querySelectorAll('p');
      if (labels.length !== 1) continue;
      var label = normalizedFullSkuLabel(labels[0].getAttribute('title') || labels[0].textContent || '');
      if (!label || label.length > 300) continue;
      if (!evidenceByLabel[label]) evidenceByLabel[label] = { urls: Object.create(null), invalid: false };
      var labelEvidence = evidenceByLabel[label];
      var images = titleCell.querySelectorAll('img');
      if (images.length !== 1) { labelEvidence.invalid = true; continue; }
      var imageEvidence = firstSkuImageForElement(images[0], diagnostic);
      if (imageEvidence.invalid || !imageEvidence.image) labelEvidence.invalid = true;
      if (imageEvidence.image) labelEvidence.urls[imageEvidence.image] = true;
    }
    var imagesByLabel = Object.create(null); var matchedLabels = Object.create(null);
    var labels = Object.keys(evidenceByLabel); var conflictLabels = 0; var invalidLabels = 0;
    for (var evidenceIndex = 0; evidenceIndex < labels.length; evidenceIndex++) {
      var currentLabel = labels[evidenceIndex]; var current = evidenceByLabel[currentLabel]; var urls = Object.keys(current.urls);
      matchedLabels[currentLabel] = true;
      if (!current.invalid && urls.length === 1) imagesByLabel[currentLabel] = urls[0];
      else {
        if (urls.length > 1) conflictLabels++;
        if (current.invalid || urls.length === 0) invalidLabels++;
      }
    }
    return { images: imagesByLabel, matchedLabels: matchedLabels, rowCount: titleCells.length, uniqueLabels: Object.keys(imagesByLabel).length, conflictLabels: conflictLabels, invalidLabels: invalidLabels, diagnostic: diagnostic };
  }

  function exactGypTableSkus() {
    var diagnostic = {};
    var rows = document.querySelectorAll('tr.ant-table-row');
    var rowCount = Math.min(rows.length, 300);
    var result = []; var seen = Object.create(null);
    if (rows.length > 300) recordSkuImageDiagnostic(diagnostic, 'rejections', 'gyp-sku-row-budget');
    for (var rowIndex = 0; rowIndex < rowCount; rowIndex++) {
      var row = rows[rowIndex];
      var titleCells = row.querySelectorAll('.gyp-pro-table-title');
      if (titleCells.length !== 1) continue;
      var labels = titleCells[0].querySelectorAll('p');
      var images = titleCells[0].querySelectorAll('img');
      if (labels.length !== 1 || images.length !== 1) continue;
      var name = decodeSkuText(labels[0].getAttribute('title') || labels[0].textContent || '')
        .replace(/[\u200b-\u200d\ufeff]/g, '').replace(/\s+/g, ' ').trim();
      if (!name || name.length > 300) continue;
      var sourceSkuId = String(row.getAttribute('data-row-key') || '').trim();
      if (!/^[A-Za-z0-9_-]{1,128}$/.test(sourceSkuId)) sourceSkuId = '';
      var identity = sourceSkuId || normalizedFullSkuLabel(name);
      if (!identity || seen[identity]) continue;
      var priceBox = row.querySelector('.gyp-pro-table-price');
      var priceParts = priceBox ? priceBox.querySelectorAll('span') : [];
      if (priceParts.length < 2) continue;
      var price = parseFloat(String(priceParts[0].textContent || '').replace(/[^0-9.]/g, ''));
      var stock = parseInt(String(priceParts[1].textContent || '').replace(/[^0-9]/g, ''), 10);
      if (isNaN(price) || price <= 0 || isNaN(stock) || stock < 0) continue;
      var sku = { name: name, specDesc: name, purchasePrice: price, stock: stock };
      if (sourceSkuId) sku._skuId = sourceSkuId;
      var imageEvidence = firstSkuImageForElement(images[0], diagnostic);
      if (imageEvidence.image && !imageEvidence.invalid) sku._skuImage = imageEvidence.image;
      result.push(sku); seen[identity] = true;
    }
    logSkuImageDiagnostic('gypTableRows', result.length, diagnostic);
    return result;
  }

  function enrichStructuredSkuImagesFromColorButtons(result) {
    if (!result || !Array.isArray(result.skuList) || result.skuList.length === 0) return result;
    var exactRowMap = exactFullSkuRowImages();
    var exactGypRowMap = exactGypTableSkuRowImages();
    var exactColorMap = exactColorButtonImages();
    var rowMatched = 0; var gypRowMatched = 0; var matched = 0; var unmatched = 0; var preserved = 0;
    for (var skuIndex = 0; skuIndex < result.skuList.length; skuIndex++) {
      var sku = result.skuList[skuIndex];
      if (!sku) continue;
      var existing = canonicalSkuImageUrl(sku._skuImage, exactRowMap.diagnostic, 'structured');
      if (existing) { sku._skuImage = existing; preserved++; continue; }
      if (sku._skuImage) delete sku._skuImage;
      var decoded = decodeSkuText(sku.specDesc || sku.name || '');
      var fullSpec = normalizedFullSkuLabel(decoded);
      if (fullSpec && exactRowMap.matchedLabels[fullSpec]) {
        var rowImage = exactRowMap.images[fullSpec];
        if (rowImage) { sku._skuImage = rowImage; rowMatched++; }
        else unmatched++;
        continue;
      }
      if (fullSpec && exactGypRowMap.matchedLabels[fullSpec]) {
        var gypRowImage = exactGypRowMap.images[fullSpec];
        if (gypRowImage) { sku._skuImage = gypRowImage; gypRowMatched++; }
        else unmatched++;
        continue;
      }
      var separator = decoded.indexOf('>');
      if (separator < 0) { unmatched++; continue; }
      var firstDimension = normalizedColorLabel(decoded.slice(0, separator));
      var image = firstDimension && exactColorMap.images[firstDimension];
      if (image) { sku._skuImage = image; matched++; }
      else unmatched++;
    }
    if (exactRowMap.conflictLabels > 0 || exactRowMap.invalidLabels > 0 || exactGypRowMap.conflictLabels > 0 || exactGypRowMap.invalidLabels > 0 || exactColorMap.conflictLabels > 0 || exactColorMap.invalidLabels > 0 || unmatched > 0) {
      console.warn('[1688Collector] sku-color-map-schema ' + JSON.stringify({
        rows: Math.min(Number(exactRowMap.rowCount || 0), 300),
        uniqueRowLabels: Number(exactRowMap.uniqueLabels || 0),
        ambiguousRowLabels: Number(exactRowMap.conflictLabels || 0),
        rowInvalidLabels: Number(exactRowMap.invalidLabels || 0),
        rowMatchedSkus: rowMatched,
        gypRows: Math.min(Number(exactGypRowMap.rowCount || 0), 300),
        uniqueGypRowLabels: Number(exactGypRowMap.uniqueLabels || 0),
        ambiguousGypRowLabels: Number(exactGypRowMap.conflictLabels || 0),
        gypRowInvalidLabels: Number(exactGypRowMap.invalidLabels || 0),
        gypRowMatchedSkus: gypRowMatched,
        buttons: Math.min(Number(exactColorMap.buttonCount || 0), 120),
        uniqueLabels: Number(exactColorMap.uniqueLabels || 0),
        conflictLabels: Number(exactColorMap.conflictLabels || 0),
        invalidLabels: Number(exactColorMap.invalidLabels || 0),
        matchedSkus: matched,
        unmatchedSkus: unmatched,
        preservedSkus: preserved,
        rejectionReasons: Object.keys(Object.assign({}, exactRowMap.diagnostic.rejections || {}, exactGypRowMap.diagnostic.rejections || {}, exactColorMap.diagnostic.rejections || {})).slice(0, 16),
      }));
    }
    return result;
  }

  // ── Template detection (v0.5.2) ──
  // Detects which 1688 template the current page uses
  function detectTemplate() {
    var model = null;
    try {
      model = window.context && window.context.result &&
              window.context.result.global && window.context.result.global.globalData &&
              window.context.result.global.globalData.model;
    } catch(e) {}

    if (model && model.offerDetail && model.offerDetail.subject) {
      // Modern template detected — check SKU sub-type
      var hasNySku = !!(model.customizedProcessingModel &&
                        model.customizedProcessingModel.nySkuModel &&
                        model.customizedProcessingModel.nySkuModel.skuInfoMap);
      var hasSkuModel = !!(model.customizedProcessingModel &&
                           model.customizedProcessingModel.skuModel);
      if (hasNySku) {
        console.log('[1688Collector] Template: modern_nySku (A)');
        return 'modern_nySku';
      }
      if (hasSkuModel) {
        console.log('[1688Collector] Template: modern_skuModel (B)');
        return 'modern_skuModel';
      }
      console.log('[1688Collector] Template: modern_basic (C) — no structured SKU');
      return 'modern_basic';
    }

    // Check for old __INIT_DATA template
    var init = window.__INIT_DATA || window.__detail_data__;
    if (init && init.result && init.result.data && init.result.data.productTitle) {
      console.log('[1688Collector] Template: old_initData (D)');
      return 'old_initData';
    }

    console.log('[1688Collector] Template: dom_only (E)');
    return 'dom_only';
  }

  // ── Patch images from multiple sources (v0.5.2: enhanced) ──
  function patchImages(result) {
    var found = 0;

    // Path 1: __INIT_DATA.result.data.gallery.fields.offerImgList
    try {
      var init = window.__INIT_DATA || window.__detail_data__;
      if (init) {
        var rd = init.result && init.result.data;
        if (rd && rd.gallery && rd.gallery.fields && rd.gallery.fields.offerImgList) {
          var list = rd.gallery.fields.offerImgList;
          for (var i = 0; i < list.length; i++) {
            var src = String(list[i]).trim();
            if (src && src.startsWith('http') && isValidImage(src)) {
              result.images.push(toAbsolute(src)); found++;
            }
          }
          console.log('[1688Collector] patchImages: path1 (offerImgList) → ' + found + ' imgs');
        }
      }
    } catch(e) {}

    // Path 2: __INIT_DATA.result.global.offerDetail.images
    if (found === 0) try {
      var init2 = window.__INIT_DATA || window.__detail_data__;
      if (init2) {
        var gl = init2.result && init2.result.global;
        if (gl && gl.offerDetail) {
          var odImages = gl.offerDetail.images || gl.offerDetail.imageList || [];
          for (var j = 0; j < odImages.length; j++) {
            var s = typeof odImages[j] === 'string' ? odImages[j] : (odImages[j].fullPathImageURI || odImages[j].url || odImages[j].src || odImages[j].summImageURI || '');
            if (s && s.startsWith('http') && isValidImage(s)) {
              result.images.push(toAbsolute(s)); found++;
            }
          }
          console.log('[1688Collector] patchImages: path2 (global.offerDetail) → ' + found + ' imgs');
        }
      }
    } catch(e) {}

    // Path 5 (v0.5.3): window.context.result.global.globalData.model.offerDetail.imageList
    if (found === 0) try {
      var ctxModel = window.context && window.context.result && window.context.result.global &&
                     window.context.result.global.globalData && window.context.result.global.globalData.model;
      if (ctxModel && ctxModel.offerDetail) {
        var ctxImgs = ctxModel.offerDetail.imageList || ctxModel.offerDetail.images || [];
        for (var ci = 0; ci < ctxImgs.length; ci++) {
          var cs = '';
          if (typeof ctxImgs[ci] === 'string') {
            cs = ctxImgs[ci];
          } else if (ctxImgs[ci] && typeof ctxImgs[ci] === 'object') {
            cs = ctxImgs[ci].fullPathImageURI || ctxImgs[ci].url || ctxImgs[ci].src || ctxImgs[ci].summImageURI || '';
          }
          if (cs && cs.startsWith('http') && isValidImage(cs)) {
            result.images.push(toAbsolute(cs)); found++;
          }
        }
        console.log('[1688Collector] patchImages: path5 (window.context.model.imageList) → ' + found + ' imgs');
      }
    } catch(e) {}

    // Path 3: DOM extraction (modern selectors)
    if (found === 0) {
      try {
        var domImgs = extractDomImages();
        for (var k = 0; k < domImgs.length; k++) {
          if (result.images.indexOf(domImgs[k]) === -1) {
            result.images.push(domImgs[k]); found++;
          }
        }
        console.log('[1688Collector] patchImages: path3 (DOM) → ' + found + ' imgs');
      } catch(e) {}
    }

    // Path 4: Use first N detailImages as main images
    if (found === 0 && result.detailImages && result.detailImages.length > 0) {
      var maxFromDetail = Math.min(10, result.detailImages.length);
      for (var d = 0; d < maxFromDetail; d++) {
        result.images.push(result.detailImages[d]); found++;
      }
      console.log('[1688Collector] patchImages: path4 (detailImages fallback) → ' + found + ' imgs');
    }
  }

  // Quick DOM image grab (used by patchImages)
  function extractDomImages() {
    var urls = [];
    var seen = {};
    // Modern template selectors + classic
    var sels = [
      'img[src*="cbu01.alicdn.com"]', 'img[src*="img.alicdn.com/imgextra"]',
      'img[data-src*="alicdn.com"]', 'img[src*="alicdn.com/img/ibank"]',
      '.mod-detail-gallery img', '.detail-gallery img',
      '.od-pc-offer-main-image img', '[class*="gallery"] img:not([class*="lazy"])',
    ];
    for (var is = 0; is < sels.length; is++) {
      var els = document.querySelectorAll(sels[is]);
      for (var ii = 0; ii < els.length; ii++) {
        var src = els[ii].getAttribute('src') || els[ii].getAttribute('data-src') || '';
        var rawName = src.split('?')[0];
        var clean = rawName.split('_').slice(0, -1).join('_') || rawName;
        if (src && src.startsWith('http') && isValidImage(src) && !seen[clean]) {
          seen[clean] = true;
          urls.push(toAbsolute(src));
        }
      }
      if (urls.length >= 10) break;
    }
    return urls;
  }

  // ── parseGlobalDataModel: Modern 1688 template (2025-2026) ──
  // Verified via opencli-browser: model.offerDetail has ALL structured data
  //   subject, imageList, featureAttributes, detailUrl, leafCategoryId
  // model.customizedProcessingModel.nySkuModel has SKU names + prices + stock
  // model.detailDescription.freightInfo has unitWeight (g), location
  // model.tradeModel has minPrice, maxPrice, beginAmount

  function structuredOfferMatches(value, expected) {
    var candidates = [];
    try { candidates.push(value.result && value.result.data && value.result.data.product && value.result.data.product.fields && value.result.data.product.fields.offerId); candidates.push(value.result && value.result.data && value.result.data.product && value.result.data.product.fields && value.result.data.product.fields.id); candidates.push(value.result && value.result.data && value.result.data.product && value.result.data.product.fields && value.result.data.product.fields.detailId); } catch(e) {}
    try { candidates.push(value.result && value.result.data && value.result.data.gallery && value.result.data.gallery.fields && value.result.data.gallery.fields.offerId); candidates.push(value.result && value.result.data && value.result.data.gallery && value.result.data.gallery.fields && value.result.data.gallery.fields.id); candidates.push(value.result && value.result.data && value.result.data.gallery && value.result.data.gallery.fields && value.result.data.gallery.fields.detailId); } catch(e) {}
    try { candidates.push(value.result && value.result.global && value.result.global.offerId); candidates.push(value.result && value.result.global && value.result.global.id); candidates.push(value.result && value.result.global && value.result.global.detailId); } catch(e) {}
    try { candidates.push(value.result && value.result.module && value.result.module.offerId); candidates.push(value.result && value.result.module && value.result.module.id); candidates.push(value.result && value.result.module && value.result.module.detailId); } catch(e) {}
    try { candidates.push(value.result && value.result.global && value.result.global.globalData && value.result.global.globalData.model && value.result.global.globalData.model.offerDetail && value.result.global.globalData.model.offerDetail.offerId); candidates.push(value.result && value.result.global && value.result.global.globalData && value.result.global.globalData.model && value.result.global.globalData.model.offerDetail && value.result.global.globalData.model.offerDetail.id); candidates.push(value.result && value.result.global && value.result.global.globalData && value.result.global.globalData.model && value.result.global.globalData.model.offerDetail && value.result.global.globalData.model.offerDetail.detailId); } catch(e) {}
    try { candidates.push(value.global && value.global.offerDetail && value.global.offerDetail.offerId); candidates.push(value.global && value.global.offerDetail && value.global.offerDetail.id); candidates.push(value.global && value.global.offerDetail && value.global.offerDetail.detailId); } catch(e) {}
    try { candidates.push(value.offerDetail && value.offerDetail.offerId); candidates.push(value.offerDetail && value.offerDetail.id); candidates.push(value.offerDetail && value.offerDetail.detailId); } catch(e) {}
    var ids = {};
    for (var i = 0; i < candidates.length; i++) { var id = String(candidates[i] || ''); if (/^[1-9]\d{5,19}$/.test(id)) ids[id] = true; }
    var urls = [];
    try { urls.push(value.result.global.globalData.model.offerDetail.detailUrl); } catch(e) {}
    try { urls.push(value.global.offerDetail.detailUrl); } catch(e) {}
    try { urls.push(value.offerDetail.detailUrl); } catch(e) {}
    for (var j = 0; j < urls.length; j++) { var match = String(urls[j] || '').match(/\/offer\/([1-9]\d{5,19})\.html/); if (match) ids[match[1]] = true; }
    var exact = Object.keys(ids);
    return exact.length === 1 && exact[0] === expected;
  }

  function strictHttpsImage(value) {
    return canonicalSkuImageUrl(value, null, 'structured');
  }

  function canonicalReferenceImage(value) {
    var image = strictHttpsImage(value);
    if (!image) return '';
    // 1688's selector thumbnails use the stable `*.jpg_sum.jpg` form while
    // the corresponding source asset is the same path without `_sum`.
    return image.replace(/(\.jpe?g)_sum\.jpe?g$/i, '$1')
      .replace(/(\.png)_sum\.png$/i, '$1')
      .replace(/(\.webp)_sum\.webp$/i, '$1');
  }

  function normalizedSkuValue(value) {
    return String(value || '').trim().toLowerCase();
  }

  function candidateImageResolution(candidates, predicate) {
    var images = {};
    var matched = false;
    for (var i = 0; i < candidates.length; i++) {
      if (predicate(candidates[i])) {
        matched = true;
        images[candidates[i].image] = true;
      }
    }
    var urls = Object.keys(images);
    return { matched: matched, image: urls.length === 1 ? urls[0] : '' };
  }

  function skuIdentityTokens(value) {
    var normalized = normalizedSkuValue(value);
    if (!normalized) return [];
    var tokens = [normalized];
    var split = normalized.split(/[;；,，|>&＆/]+/);
    for (var i = 0; i < split.length; i++) {
      var token = split[i].trim();
      if (token && tokens.indexOf(token) === -1) tokens.push(token);
    }
    return tokens;
  }

  function skuOptionTokens(sku) {
    var tokens = [];
    var values = [sku && sku.name, sku && sku.specDesc];
    for (var i = 0; i < values.length; i++) {
      var normalized = normalizedSkuValue(values[i]);
      if (!normalized) continue;
      var parts = normalized.split(/\s*(?:>|&|＆|\||,|，|;|；|\/|\+)\s*|\s+/);
      parts.push(normalized);
      for (var j = 0; j < parts.length; j++) {
        var part = parts[j].trim();
        if (!part) continue;
        if (tokens.indexOf(part) === -1) tokens.push(part);
        var labelSeparator = Math.max(part.lastIndexOf(':'), part.lastIndexOf('：'));
        if (labelSeparator >= 0) {
          var optionValue = part.slice(labelSeparator + 1).trim();
          if (optionValue && tokens.indexOf(optionValue) === -1) tokens.push(optionValue);
        }
      }
    }
    return tokens;
  }

  function skuImageCandidates(offerDetail) {
    var result = [];
    var seen = {};
    var props = offerDetail && offerDetail.skuProps;
    if (!Array.isArray(props)) return result;
    for (var pi = 0; pi < props.length; pi++) {
      var values = props[pi] && (props[pi].value || props[pi].values || props[pi].valueList);
      if (!Array.isArray(values)) continue;
      for (var vi = 0; vi < values.length; vi++) {
        var value = values[vi];
        if (!value || typeof value !== 'object') continue;
        var image = strictHttpsImage(value.imageUrl || value.imgUrl || value.url || value.src || value.original);
        if (!image) continue;
        var label = normalizedSkuValue(value.name || value.label || value.value);
        var skuIds = skuIdentityTokens(value.skuId || value._skuId);
        var specIds = skuIdentityTokens(value.specId || value.id || value.prop);
        var signature = label + '\n' + image + '\n' + skuIds.join(',') + '\n' + specIds.join(',');
        if (seen[signature]) continue;
        seen[signature] = true;
        result.push({ label: label, image: image, skuIds: skuIds, specIds: specIds });
      }
    }
    return result;
  }

  // Compound skuProps labels often carry the value of more than one axis,
  // for example `紫色;4*4*2.7戒指盒`.  Match complete separator-delimited
  // segments so a feature-item axis can recover its image even when the
  // rendered SKU rows only expose *_sum.jpg thumbnails.
  function compoundAxisValueMatches(label, value) {
    var target = normalizedAxisText(value);
    if (!target) return false;
    var normalizedLabel = normalizedAxisText(label);
    if (normalizedLabel === target) return true;
    var segments = String(label == null ? '' : label).split(/[;；,，|>&＆]+/);
    for (var index = 0; index < segments.length; index++) {
      if (normalizedAxisText(segments[index]) === target) return true;
    }
    return false;
  }

  function imagesForFeatureAxisValues(axis, optionImages) {
    if (!axis || !Array.isArray(axis.values) || !optionImages.length) return [];
    return axis.values.map(function(value) {
      var images = Object.create(null);
      for (var optionIndex = 0; optionIndex < optionImages.length; optionIndex++) {
        var option = optionImages[optionIndex];
        if (compoundAxisValueMatches(option.label, value.displayText)) images[option.image] = true;
      }
      var urls = Object.keys(images);
      return urls.length === 1 ? urls[0] : '';
    });
  }

  function deterministicSourceUuid(value) {
    var text = String(value || '');
    var words = [2166136261, 2246822507, 3266489909, 668265263];
    for (var wi = 0; wi < words.length; wi++) {
      var hash = words[wi] >>> 0;
      for (var ci = 0; ci < text.length; ci++) {
        hash ^= text.charCodeAt(ci) + wi;
        hash = Math.imul(hash, 16777619) >>> 0;
      }
      words[wi] = hash.toString(16).padStart(8, '0');
    }
    var hex = words.join('').slice(0, 32).split('');
    hex[12] = '5';
    hex[16] = ['8', '9', 'a', 'b'][parseInt(hex[16], 16) % 4];
    return hex.slice(0, 8).join('') + '-' + hex.slice(8, 12).join('') + '-' +
      hex.slice(12, 16).join('') + '-' + hex.slice(16, 20).join('') + '-' + hex.slice(20).join('');
  }

  function exactSourceTokens(value) {
    return String(value == null ? '' : value).split(/[;；,，|>&＆/]+/).map(function(token) {
      return decodeSkuText(token).trim();
    }).filter(Boolean);
  }

  function exactPageAxisTokens(value) {
    // A slash is part of option names such as "定裁其他长度/米", not an axis delimiter.
    var parts = String(value == null ? '' : value).split(/[;；,，|>&＆]+/).map(function(part) {
      return decodeSkuText(part).trim();
    }).filter(Boolean);
    return parts.reduce(function(tokens, token) {
      return tokens.concat(token.split(/[\*＊]/).map(function(part) { return part.trim(); }).filter(Boolean));
    }, []);
  }

  function normalizedAxisText(value) {
    return decodeSkuText(value == null ? '' : value)
      .normalize('NFKC').toLocaleLowerCase().replace(/\s+/g, '');
  }

  function axisTextContains(haystack, needle) {
    if (!needle) return false;
    var escaped = needle.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    try {
      return new RegExp('(^|[^\\p{L}\\p{N}])' + escaped + '($|[^\\p{L}\\p{N}])', 'u').test(haystack);
    } catch (_) {
      return haystack === needle || haystack.indexOf(needle) !== -1;
    }
  }

  // Prefer the page's complete axis labels over delimiter guesses.  1688
  // encodes some SKU combinations as `valueA>valueB`, but `/` can be part of
  // a legitimate value (for example `亮光17寸/M`).
  function matchAxisValue(axis, sourceText) {
    var haystack = normalizedAxisText(sourceText);
    var matches = axis.values.filter(function(value) {
      var label = normalizedAxisText(value.displayText);
      var valueId = normalizedAxisText(value.valueId);
      return axisTextContains(haystack, label) || axisTextContains(haystack, valueId);
    });
    if (!matches.length) return null;
    var longest = Math.max.apply(null, matches.map(function(value) {
      return normalizedAxisText(value.displayText).length;
    }));
    matches = matches.filter(function(value) {
      return normalizedAxisText(value.displayText).length === longest;
    });
    return matches.length === 1 ? matches[0] : null;
  }

  function exactGypFilterAxes() {
    var sections = document.querySelectorAll('.filter-item');
    if (!sections.length || sections.length > 16) return null;
    var axes = [];
    for (var sectionIndex = 0; sectionIndex < sections.length; sectionIndex++) {
      var section = sections[sectionIndex];
      var labels = section.querySelectorAll('.filter-item-label');
      var buttons = section.querySelectorAll('button.sku-filter-button');
      if (labels.length !== 1 || !buttons.length || buttons.length > 2001) continue;
      var name = decodeSkuText(labels[0].textContent || '').replace(/[：:]\s*$/, '').trim();
      if (!name) return null;
      var values = []; var seen = Object.create(null);
      for (var buttonIndex = 0; buttonIndex < buttons.length; buttonIndex++) {
        var button = buttons[buttonIndex];
        var label = button.querySelector('.label-name');
        var displayText = decodeSkuText(label ? label.textContent : button.textContent).trim();
        if (!displayText || /^(全部|all)$/i.test(displayText)) continue;
        var normalized = displayText.normalize('NFKC').toLocaleLowerCase().replace(/\s+/g, '');
        if (seen[normalized]) return null;
        seen[normalized] = true;
        values.push({ valueId: 'filter:' + axes.length + ':' + values.length,
          displayText: displayText, position: values.length });
      }
      if (!values.length) return null;
      axes.push({ axisId: 'filter:' + axes.length, displayName: name, position: axes.length, values: values });
    }
    return axes.length ? axes : null;
  }

  function exactGypFilterEvidence(result, rawSkus) {
    var axes = exactGypFilterAxes();
    if (!axes || !result.skuList.length || rawSkus.length !== result.skuList.length) return null;
    var sourceById = Object.create(null);
    for (var i = 0; i < rawSkus.length; i++) {
      var source = rawSkus[i];
      var id = String(source && (source.skuId || source._skuId || source._sourceMapKey) || '').trim();
      if (!id || sourceById[id]) return null;
      sourceById[id] = source;
    }
    var skus = []; var members = Object.create(null); var seenCoordinates = Object.create(null);
    for (var si = 0; si < result.skuList.length; si++) {
      var collected = result.skuList[si];
      var skuId = String(collected && (collected._skuId || collected.skuId) || '').trim();
      var raw = sourceById[skuId];
      if (!skuId || !raw) return null;
      var tokens = exactPageAxisTokens(raw.specAttrs).concat(exactPageAxisTokens(raw.specId));
      if (!tokens.length) tokens = exactPageAxisTokens(collected.specDesc || collected.name);
      tokens = tokens.map(function(token) {
        return token.normalize('NFKC').toLocaleLowerCase().replace(/\s+/g, '');
      });
      var coordinates = [];
      for (var ai = 0; ai < axes.length; ai++) {
        var axis = axes[ai];
        var matches = axis.values.filter(function(value) {
          return tokens.indexOf(value.displayText.normalize('NFKC').toLocaleLowerCase().replace(/\s+/g, '')) !== -1;
        });
        if (matches.length !== 1) return null;
        var value = matches[0];
        coordinates.push({ axisId: axis.axisId, valueId: value.valueId,
          displayText: value.displayText, position: axis.position });
        var key = axis.axisId + ':' + value.valueId;
        if (!members[key]) members[key] = [];
        members[key].push(skuId);
      }
      var signature = coordinates.map(function(coordinate) { return coordinate.valueId; }).join('|');
      if (seenCoordinates[signature]) return null;
      seenCoordinates[signature] = true;
      skus.push(Object.assign({}, collected, { skuId: skuId, sourceCoordinates: coordinates }));
    }
    axes = axes.map(function(axis) {
      return Object.assign({}, axis, { values: axis.values.filter(function(value) {
        return Array.isArray(members[axis.axisId + ':' + value.valueId]) &&
          members[axis.axisId + ':' + value.valueId].length > 0;
      }) });
    });
    if (axes.some(function(axis) { return !axis.values.length; })) return null;
    // Build initial partition for visual axis grouping.
    // Some industrial tables have exact SKU coordinates but only a gallery image.
    // Keep that image explicitly shared instead of inventing per-option pictures.
    var sharedImage = skus.every(function(sku) { return !strictHttpsImage(sku._skuImage); })
      ? strictHttpsImage(result.images && result.images[0]) : '';
    var initialAxis = axes[0]; var groups = [];
    for (var vi = 0; vi < initialAxis.values.length; vi++) {
      var option = initialAxis.values[vi];
      var groupKey = initialAxis.axisId + ':' + option.valueId;
      var ids = members[groupKey];
      var representative = skus.find(function(sku) {
        return ids.indexOf(sku.skuId) !== -1 && strictHttpsImage(sku._skuImage);
      });
      if (!representative) representative = skus.find(function(sku) { return ids.indexOf(sku.skuId) !== -1; });
      groups.push({ id: deterministicSourceUuid(canonicalDetailUrl() + '|' + groupKey),
        groupKey: groupKey, representativeSkuId: representative.skuId,
        referenceImageRefs: (strictHttpsImage(representative._skuImage) || sharedImage)
          ? [strictHttpsImage(representative._skuImage) || sharedImage] : [], appliesToSkuIds: ids });
    }
    return { axes: axes, skus: skus, groups: groups };
  }

  function exactFeatureItemEvidence(result, rawSkus, offerDetail) {
    var root = document.querySelector('.module-od-sku-selection');
    var sections = root && root.querySelectorAll('.feature-item');
    if (!sections || sections.length < 2 || sections.length > 16 ||
        !result.skuList.length || result.skuList.length > 10000) return null;
    var sourceById = Object.create(null); var sourceTextById = Object.create(null);
    for (var si = 0; si < rawSkus.length; si++) {
      var raw = rawSkus[si];
      var id = String(raw && (raw.skuId || raw._skuId || raw._sourceMapKey) || '').trim();
      var sourceText = decodeSkuParts([raw && raw.specAttrs, raw && raw.specId]);
      if (!id || sourceById[id]) return null;
      sourceById[id] = raw; sourceTextById[id] = sourceText;
    }
    var axes = []; var domImagesByValue = Object.create(null);
    for (var ai = 0; ai < sections.length; ai++) {
      var section = sections[ai];
      var label = section.querySelector('.feature-item-label');
      var name = decodeSkuText(label && label.textContent || '').replace(/[：:]\s*$/, '').trim();
      if (!name) return null;
      var values = []; var seen = Object.create(null);
      var optionNodes = section.querySelectorAll('button.sku-filter-button, .expand-view-item .item-label');
      if (!optionNodes.length || optionNodes.length > 2001) return null;
      function addValue(value) {
        var normalized = normalizedAxisText(value);
        if (!normalized || /^(全部|all)$/i.test(value) || seen[normalized]) return;
        seen[normalized] = true;
        values.push({ valueId: 'feature:' + ai + ':' + values.length,
          displayText: value, position: values.length });
      }
      for (var oi = 0; oi < optionNodes.length; oi++) {
        var option = optionNodes[oi];
        var optionText = decodeSkuText((option.querySelector('.label-name') || option).textContent || '').trim();
        addValue(optionText);
        var optionImage = option.querySelector('img, source') || (option.matches && option.matches('img,source') ? option : null);
        if (optionImage) {
          var optionEvidence = firstSkuImageForElement(optionImage, null);
          var normalizedOption = normalizedAxisText(optionText);
          if (normalizedOption && optionEvidence.image) domImagesByValue[ai + ':' + normalizedOption] = canonicalReferenceImage(optionEvidence.image);
        }
      }
      if (!values.length || values.length > 2000) return null;
      axes.push({ axisId: 'feature:' + ai, displayName: name, position: ai, values: values });
    }
    var skus = []; var skuImagesById = Object.create(null);
    var members = Object.create(null); var seenCoordinates = Object.create(null);
    for (var ri = 0; ri < result.skuList.length; ri++) {
      var collected = result.skuList[ri];
      var skuId = String(collected && (collected._skuId || collected.skuId) || '').trim();
      if (!skuId && rawSkus.length === result.skuList.length) {
        var indexedRaw = rawSkus[ri];
        skuId = String(indexedRaw && (indexedRaw.skuId || indexedRaw._skuId || indexedRaw._sourceMapKey) || '').trim();
      }
      if (!skuId) return null;
      var sourceText = sourceTextById[skuId] || decodeSkuParts([
        collected && collected.specDesc, collected && collected.name,
      ]);
      if (!sourceText) return null;
      var coordinates = [];
      for (var ci = 0; ci < axes.length; ci++) {
        var matched = matchAxisValue(axes[ci], sourceText);
        if (!matched) return null;
        coordinates.push({ axisId: axes[ci].axisId, valueId: matched.valueId,
          displayText: matched.displayText, position: ci });
        var groupKey = axes[ci].axisId + ':' + matched.valueId;
        if (!members[groupKey]) members[groupKey] = [];
        members[groupKey].push(skuId);
      }
      var signature = coordinates.map(function(coordinate) { return coordinate.valueId; }).join('|');
      if (seenCoordinates[signature]) return null;
      seenCoordinates[signature] = true;
      var sku = Object.assign({}, collected, { skuId: skuId, sourceCoordinates: coordinates });
      skus.push(sku);
      skuImagesById[skuId] = strictHttpsImage(sku._skuImage);
    }
    // Sparse SKU matrices are valid: retain only values observed in at least
    // one SKU and never synthesize missing cross-axis combinations.
    axes = axes.map(function(axis) {
      return Object.assign({}, axis, { values: axis.values.filter(function(value) {
        return Array.isArray(members[axis.axisId + ':' + value.valueId]) &&
          members[axis.axisId + ':' + value.valueId].length > 0;
      }) });
    });
    if (axes.some(function(axis) { return !axis.values.length; })) return null;
    var initialAxis = axes[0]; var initialImages = []; var bestImageCount = -1;
    for (var candidateIndex = 0; candidateIndex < axes.length; candidateIndex++) {
      var candidate = axes[candidateIndex]; var images = [];
      for (var vi = 0; vi < candidate.values.length; vi++) {
        var key = candidate.axisId + ':' + candidate.values[vi].valueId;
        var memberIds = members[key] || [];
        var groupImages = Object.create(null);
        memberIds.forEach(function(id) { if (skuImagesById[id]) groupImages[skuImagesById[id]] = true; });
        var matchedImages = Object.keys(groupImages);
        images.push(matchedImages.length === 1 ? matchedImages[0] : '');
      }
      var imageCount = images.filter(Boolean).length;
      if (imageCount > bestImageCount) {
        initialAxis = candidate; initialImages = images; bestImageCount = imageCount;
      }
    }
    // Some 1688 templates expose only thumbnail URLs in the DOM (`*_sum.jpg`).
    // Those URLs are intentionally rejected as source evidence, while the
    // authoritative offerDetail.skuProps still contains the original image
    // for each option.  Use that source to recover the image-bearing axis when
    // every SKU image was unavailable or ambiguous at DOM-enrichment time.
    if (offerDetail) {
      var optionImages = skuImageCandidates(offerDetail);
      for (var fallbackIndex = 0; fallbackIndex < axes.length; fallbackIndex++) {
        var fallbackAxis = axes[fallbackIndex];
        var fallbackImages = imagesForFeatureAxisValues(fallbackAxis, optionImages);
        fallbackImages = fallbackAxis.values.map(function(value, index) {
          return fallbackImages[index] ||
            domImagesByValue[fallbackIndex + ':' + normalizedAxisText(value.displayText)] || '';
        });
        var fallbackCount = fallbackImages.filter(Boolean).length;
        if (fallbackCount > bestImageCount) {
          initialAxis = fallbackAxis;
          initialImages = fallbackImages;
          bestImageCount = fallbackCount;
        }
      }
    }
    var groups = initialAxis.values.map(function(value, index) {
      var key = initialAxis.axisId + ':' + value.valueId;
      return { id: deterministicSourceUuid(canonicalDetailUrl() + '|' + key),
        groupKey: key, representativeSkuId: members[key][0],
        referenceImageRefs: initialImages[index] ? [initialImages[index]] : [], appliesToSkuIds: members[key] };
    });
    return { axes: axes, skus: skus, groups: groups };
  }

  function exactPostedDataV3Evidence(result, offerDetail, tradeModel) {
    function reject(reason) {
      console.log('[1688Collector] visual-axis-evidence ' + reason);
      return null;
    }
    var rawAxes = offerDetail && offerDetail.skuProps;
    var rawSkuMap = tradeModel && tradeModel.skuMap;
    var rawSkus = Array.isArray(rawSkuMap) ? rawSkuMap :
      (rawSkuMap && typeof rawSkuMap === 'object' ? Object.keys(rawSkuMap).map(function(key) {
        return Object.assign({ _sourceMapKey: key }, rawSkuMap[key]);
      }) : []);
    var pageAxes = exactGypFilterEvidence(result, rawSkus);
    if (pageAxes) return pageAxes;
    var featureAxes = exactFeatureItemEvidence(result, rawSkus, offerDetail);
    if (featureAxes) return featureAxes;
    var featureSections = document.querySelectorAll('.module-od-sku-selection .feature-item');
    if (featureSections && featureSections.length > 0 && Array.isArray(rawAxes) && rawAxes.length === 1 &&
        rawAxes[0] && Array.isArray(rawAxes[0].value) && rawAxes[0].value.some(function(value) {
          return /[>;；]/.test(String(value && (value.name || value.value || value.label || '')));
        })) return reject('feature-axis-evidence');
    if (!Array.isArray(rawAxes) || rawAxes.length === 0 || rawAxes.length > 16) return reject('axis-count');
    if (rawSkus.length === 0 || rawSkus.length !== result.skuList.length) return reject('sku-count');

    var axisIds = {}; var axes = []; var imageAxisIndexes = [];
    for (var ai = 0; ai < rawAxes.length; ai++) {
      var rawAxis = rawAxes[ai];
      if (!rawAxis || typeof rawAxis !== 'object') return reject('axis-shape');
      var axisId = String(rawAxis.propId || rawAxis.id || rawAxis.pid || rawAxis.propName || rawAxis.fid || rawAxis.prop || '').trim();
      var axisName = String(rawAxis.propName || rawAxis.name || rawAxis.label || rawAxis.prop || '').trim();
      var rawValues = rawAxis.value || rawAxis.values || rawAxis.valueList;
      if (!axisId || !axisName || axisIds[axisId] || !Array.isArray(rawValues) || rawValues.length === 0 || rawValues.length > 2000) return reject('axis-shape');
      axisIds[axisId] = true;
      var valueIds = {}; var values = []; var imageCount = 0;
      for (var vi = 0; vi < rawValues.length; vi++) {
        var rawValue = rawValues[vi];
        if (!rawValue || typeof rawValue !== 'object') return reject('value-shape');
        var displayText = String(rawValue.name || rawValue.value || rawValue.label || '').trim();
        var valueId = String(rawValue.specId || rawValue.id || rawValue.vid || rawValue.valueId || displayText).trim();
        if (!valueId || !displayText || valueIds[valueId]) return reject('value-shape');
        valueIds[valueId] = true;
        var image = strictHttpsImage(rawValue.imageUrl || rawValue.imgUrl || rawValue.url || rawValue.src || rawValue.original);
        if (image) imageCount++;
        values.push({ valueId: valueId, displayText: displayText, position: vi, _image: image });
      }
      if (imageCount > 0) {
        imageAxisIndexes.push(ai);
      }
      axes.push({ axisId: axisId, displayName: axisName, position: ai, values: values });
    }
    var initialAxisIndex = imageAxisIndexes.length ? imageAxisIndexes[0] : 0;

    var sourceBySkuId = {};
    for (var si = 0; si < rawSkus.length; si++) {
      var rawSku = rawSkus[si];
      if (!rawSku || typeof rawSku !== 'object') return reject('source-sku-shape');
      var rawSkuId = String(rawSku.skuId || rawSku._skuId || rawSku._sourceMapKey || '').trim();
      if (!rawSkuId || sourceBySkuId[rawSkuId]) return reject('source-sku-identity');
      sourceBySkuId[rawSkuId] = rawSku;
    }

    var groupMembers = {}; var axisMembers = {}; var skus = [];
    for (var ri = 0; ri < result.skuList.length; ri++) {
      var collectedSku = result.skuList[ri];
      var skuId = String(collectedSku && (collectedSku._skuId || collectedSku.skuId) || '').trim();
      var sourceSku = sourceBySkuId[skuId];
      if (!skuId || !sourceSku) return reject('sku-identity-match');
      var sourceText = decodeSkuParts([sourceSku.specAttrs, sourceSku.specId]);
      var coordinates = [];
      for (var coordinateAxisIndex = 0; coordinateAxisIndex < axes.length; coordinateAxisIndex++) {
        var coordinateAxis = axes[coordinateAxisIndex];
        var matchedValue = matchAxisValue(coordinateAxis, sourceText);
        if (!matchedValue) return reject('sku-coordinate-match');
        coordinates.push({ axisId: coordinateAxis.axisId, valueId: matchedValue.valueId,
          displayText: matchedValue.displayText, position: coordinateAxis.position });
        var axisMemberKey = coordinateAxis.axisId + ':' + matchedValue.valueId;
        if (!axisMembers[axisMemberKey]) axisMembers[axisMemberKey] = [];
        axisMembers[axisMemberKey].push(skuId);
        if (coordinateAxisIndex === initialAxisIndex) {
          if (!groupMembers[matchedValue.valueId]) groupMembers[matchedValue.valueId] = [];
          groupMembers[matchedValue.valueId].push(skuId);
        }
      }
      skus.push(Object.assign({}, collectedSku, { skuId: skuId, sourceCoordinates: coordinates }));
    }
    axes = axes.map(function(axis) {
      return Object.assign({}, axis, { values: axis.values.filter(function(value) {
        return Array.isArray(axisMembers[axis.axisId + ':' + value.valueId]) &&
          axisMembers[axis.axisId + ':' + value.valueId].length > 0;
      }) });
    });
    if (axes.some(function(axis) { return !axis.values.length; })) return reject('axis-without-skus');

    var visualAxis = axes[initialAxisIndex];
    var groups = [];
    for (var valueIndex = 0; valueIndex < visualAxis.values.length; valueIndex++) {
      var visualValue = visualAxis.values[valueIndex];
      var appliesToSkuIds = groupMembers[visualValue.valueId] || [];
      if (appliesToSkuIds.length === 0) return reject('empty-image-group');
      var referenceImage = visualValue._image;
      if (!referenceImage) {
        var memberImages = {};
        for (var memberIndex = 0; memberIndex < appliesToSkuIds.length; memberIndex++) {
          var memberSku = skus.find(function(sku) { return sku.skuId === appliesToSkuIds[memberIndex]; });
          var memberImage = strictHttpsImage(memberSku && memberSku._skuImage);
          if (memberImage) memberImages[memberImage] = true;
        }
        var exactMemberImages = Object.keys(memberImages);
        referenceImage = exactMemberImages.length === 1 ? exactMemberImages[0] : '';
      }
      groups.push({
        id: deterministicSourceUuid(canonicalDetailUrl() + '|' + visualAxis.axisId + '|' + visualValue.valueId),
        groupKey: visualAxis.axisId + ':' + visualValue.valueId,
        representativeSkuId: appliesToSkuIds[0],
        referenceImageRefs: referenceImage ? [referenceImage] : [],
        appliesToSkuIds: appliesToSkuIds,
      });
    }
    return {
      axes: axes.map(function(axis) { return Object.assign({}, axis, { values: axis.values.map(function(value) {
        return { valueId: value.valueId, displayText: value.displayText, position: value.position };
      }) }); }),
      skus: skus,
      groups: groups,
    };
  }

  function deterministicSkuImage(sku, candidates) {
    var skuIds = skuIdentityTokens(sku && (sku._skuId || sku.skuId));
    var exactSku = candidateImageResolution(candidates, function(candidate) {
      for (var i = 0; i < skuIds.length; i++) if (candidate.skuIds.indexOf(skuIds[i]) !== -1) return true;
      return false;
    });
    if (exactSku.matched) return exactSku.image;

    var specIds = skuIdentityTokens(sku && sku.specId);
    var exactSpec = candidateImageResolution(candidates, function(candidate) {
      for (var i = 0; i < specIds.length; i++) if (candidate.specIds.indexOf(specIds[i]) !== -1) return true;
      return false;
    });
    if (exactSpec.matched) return exactSpec.image;

    var options = skuOptionTokens(sku);
    var exactOption = candidateImageResolution(candidates, function(candidate) {
      return candidate.label && options.indexOf(candidate.label) !== -1;
    });
    if (exactOption.matched) return exactOption.image;

    var compoundLabels = {};
    var compoundValues = [normalizedSkuValue(sku && sku.name), normalizedSkuValue(sku && sku.specDesc)];
    for (var ci = 0; ci < candidates.length; ci++) {
      var label = candidates[ci].label;
      if (!label) continue;
      var contained = false;
      for (var vi = 0; vi < compoundValues.length; vi++) {
        if (compoundValues[vi] && compoundValues[vi].indexOf(label) !== -1) { contained = true; break; }
      }
      if (!contained) continue;
      if (!compoundLabels[label]) compoundLabels[label] = {};
      compoundLabels[label][candidates[ci].image] = true;
    }
    var labels = Object.keys(compoundLabels);
    if (labels.length !== 1) return '';
    var containedImages = Object.keys(compoundLabels[labels[0]]);
    return containedImages.length === 1 ? containedImages[0] : '';
  }

  // Reuse the original collector branch's skuProps strategy at the production
  // boundary. Exact option names are sufficient image provenance even when a
  // legacy/DOM SKU row has no source skuId or specId yet.
  function enrichSkuImagesFromMainWorld(result, mainData) {
    if (!result || !Array.isArray(result.skuList) || result.skuList.length === 0 || !mainData) return result;
    var model = mainData.result && mainData.result.global &&
      mainData.result.global.globalData && mainData.result.global.globalData.model;
    var offerDetail = model && model.offerDetail;
    var candidates = skuImageCandidates(offerDetail);
    if (candidates.length === 0) return result;
    var matched = 0;
    for (var i = 0; i < result.skuList.length; i++) {
      var sku = result.skuList[i];
      if (!sku || strictHttpsImage(sku._skuImage)) continue;
      var image = deterministicSkuImage(sku, candidates);
      if (image) { sku._skuImage = image; matched++; }
    }
    console.log('[1688Collector] production skuProps image reuse: ' + matched + '/' + result.skuList.length);
    return result;
  }

  function collectionHasEntries(value) {
    if (Array.isArray(value)) return value.length > 0;
    return !!value && typeof value === 'object' && Object.keys(value).length > 0;
  }

  function mainWorldHasExactModernSkus(mainData) {
    var result = mainData && mainData.result;
    var globalData = result && result.global && result.global.globalData;
    var model = globalData && globalData.model;
    var tradeModel = model && model.tradeModel;
    var customized = model && model.customizedProcessingModel;
    return collectionHasEntries(tradeModel && tradeModel.skuMap) ||
      collectionHasEntries(customized && customized.nySkuModel && customized.nySkuModel.skuInfoMap) ||
      collectionHasEntries(customized && customized.skuModel && (customized.skuModel.skuMap || customized.skuModel.skuProps)) ||
      collectionHasEntries(model && model.reactSkuDataList);
  }

  function mainWorldHasExactModernAxes(mainData) {
    var result = mainData && mainData.result;
    var globalData = result && result.global && result.global.globalData;
    var model = globalData && globalData.model;
    var offerDetail = model && model.offerDetail;
    var axes = offerDetail && offerDetail.skuProps;
    // Bounded React/Fiber pages may intentionally expose an empty skuProps
    // array. If the real SKU feature sections are already mounted, however,
    // an empty array is usually an early snapshot and must keep polling.
    if (Array.isArray(axes) && axes.length === 0) {
      return !document.querySelector('.module-od-sku-selection .feature-item');
    }
    return Array.isArray(axes) && axes.length > 0 && axes.length <= 16
      && axes.every(function(axis) {
        var values = axis && (axis.value || axis.values || axis.valueList);
        return !!axis && typeof axis === 'object' && Array.isArray(values) && values.length > 0;
      });
  }

  function positiveStructuredPrice(value) {
    var price = parseFloat(String(value == null ? '' : value).replace(/[^0-9.]/g, ''));
    return !isNaN(price) && price > 0 ? price : 0;
  }

  function firstPriceTier(ranges) {
    if (!Array.isArray(ranges) || ranges.length === 0) return 0;
    var selectedPrice = 0; var selectedBegin = Infinity;
    for (var index = 0; index < ranges.length; index++) {
      var range = ranges[index];
      if (!range || typeof range !== 'object') continue;
      var price = positiveStructuredPrice(range.discountPrice) || positiveStructuredPrice(range.price) || positiveStructuredPrice(range.salePrice);
      if (!price) continue;
      var begin = parseFloat(String(range.beginAmount == null ? '' : range.beginAmount).replace(/[^0-9.]/g, ''));
      if (isNaN(begin) || begin < 0) begin = index;
      if (!selectedPrice || begin < selectedBegin) { selectedPrice = price; selectedBegin = begin; }
    }
    return selectedPrice;
  }

  // Some 1688 wholesale tables omit price from every skuMap entry because one
  // offer-level tier applies to all rows. The visible row price is the first
  // (smallest-quantity) tier, not the cheapest high-volume tier.
  function mainWorldFirstTierPrice(mainData) {
    var result = mainData && mainData.result;
    var data = result && result.data;
    var fields = data && data.mainPrice && data.mainPrice.fields;
    var finalPriceModel = fields && fields.finalPriceModel;
    var withoutPromotion = finalPriceModel && finalPriceModel.tradeWithoutPromotion;
    var priceModel = fields && fields.priceModel;
    var model = result && result.global && result.global.globalData && result.global.globalData.model;
    var tradeModel = model && model.tradeModel;
    var ranges = [
      withoutPromotion && withoutPromotion.offerPriceRanges,
      priceModel && priceModel.currentPrices,
      tradeModel && tradeModel.offerPriceRanges,
      tradeModel && tradeModel.disPriceRanges,
    ];
    for (var rangeIndex = 0; rangeIndex < ranges.length; rangeIndex++) {
      var tierPrice = firstPriceTier(ranges[rangeIndex]);
      if (tierPrice) return tierPrice;
    }
    var scalarCandidates = [
      withoutPromotion && withoutPromotion.offerMaxPrice,
      finalPriceModel && finalPriceModel.offerMaxPrice,
      fields && fields.offerMaxPrice,
      priceModel && priceModel.offerMaxPrice,
      tradeModel && tradeModel.maxPrice,
    ];
    for (var scalarIndex = 0; scalarIndex < scalarCandidates.length; scalarIndex++) {
      var scalarPrice = positiveStructuredPrice(scalarCandidates[scalarIndex]);
      if (scalarPrice) return scalarPrice;
    }
    return 0;
  }

  function mainWorldModernSkusNeedTierPrice(mainData) {
    var model = mainData && mainData.result && mainData.result.global &&
      mainData.result.global.globalData && mainData.result.global.globalData.model;
    var source = model && model.tradeModel && model.tradeModel.skuMap;
    var entries = Array.isArray(source) ? source : (source && typeof source === 'object' ? Object.keys(source).map(function(key) { return source[key]; }) : []);
    if (entries.length === 0 || !mainWorldFirstTierPrice(mainData)) return false;
    for (var index = 0; index < entries.length; index++) {
      var entry = entries[index];
      if (entry && (positiveStructuredPrice(entry.price) || positiveStructuredPrice(entry.discountPrice) || positiveStructuredPrice(entry.salePrice))) return false;
    }
    return true;
  }

  function applyMainWorldTierPrice(result, mainData) {
    if (!result || !Array.isArray(result.skuList) || result.skuList.length === 0) return result;
    var price = mainWorldFirstTierPrice(mainData);
    if (!price) return result;
    var applied = 0;
    for (var index = 0; index < result.skuList.length; index++) {
      var sku = result.skuList[index];
      if (sku && !positiveStructuredPrice(sku.purchasePrice)) { sku.purchasePrice = price; applied++; }
    }
    if (applied > 0) console.log('[1688Collector] first-tier offer price reuse: ' + applied + '/' + result.skuList.length + ' SKU @ ' + price);
    return result;
  }

  function positivePackagingNumber(value) {
    var number = parseFloat(String(value == null ? '' : value).replace(/,/g, '').replace(/[^0-9.]/g, ''));
    return !isNaN(number) && number > 0 ? number : 0;
  }

  function unitWeightToGrams(value) {
    var number = positivePackagingNumber(value);
    if (!number) return 0;
    return number < 100 ? Math.round(number * 1000 * 1000) / 1000 : number;
  }

  function packagingSpecKey(value) {
    return decodeSkuText(value).replace(/[\u200b-\u200d\ufeff]/g, '')
      .replace(/\s*(?:>|&|\|)\s*/g, '>').replace(/\s+/g, '').trim().toLowerCase();
  }

  function packagingFact(entry) {
    if (!entry || typeof entry !== 'object') return null;
    var labels = [];
    for (var labelIndex = 1; labelIndex <= 6; labelIndex++) {
      var label = String(entry['sku' + labelIndex] || '').trim();
      if (label) labels.push(label);
    }
    if (labels.length === 0) {
      var fallbackLabel = String(entry.specAttrs || entry.skuName || entry.name || '').trim();
      if (fallbackLabel) labels.push(fallbackLabel);
    }
    var length = positivePackagingNumber(entry.length || entry.l);
    var width = positivePackagingNumber(entry.width || entry.w);
    var height = positivePackagingNumber(entry.height || entry.h);
    var weight = positivePackagingNumber(entry.weight);
    var dimensions = length && width && height ? { length_cm: length, width_cm: width, height_cm: height } : null;
    if (!weight && !dimensions) return null;
    return {
      skuId: String(entry.skuId || entry._skuId || '').trim(),
      labels: labels,
      key: packagingSpecKey(labels.join('>')),
      weight_g: weight,
      dimensions: dimensions,
      packageSize: dimensions ? length + '*' + width + '*' + height + ' cm' : '',
    };
  }

  function samePackagingDimensions(left, right) {
    return !!left && !!right && left.length_cm === right.length_cm && left.width_cm === right.width_cm && left.height_cm === right.height_cm;
  }

  function applyPackagingFacts(result, rawEntries, globalWeightGrams, source) {
    if (!result) return result;
    var entries = Array.isArray(rawEntries) ? rawEntries.slice(0, 300) : [];
    var facts = [];
    for (var entryIndex = 0; entryIndex < entries.length; entryIndex++) {
      var fact = packagingFact(entries[entryIndex]);
      if (fact) facts.push(fact);
    }

    var uniformWeight = 0; var uniformDimensions = null;
    if (facts.length > 0) {
      var allWeights = facts.every(function(fact) { return fact.weight_g > 0; });
      var allDimensions = facts.every(function(fact) { return !!fact.dimensions; });
      if (allWeights && facts.every(function(fact) { return fact.weight_g === facts[0].weight_g; })) uniformWeight = facts[0].weight_g;
      if (allDimensions && facts.every(function(fact) { return samePackagingDimensions(fact.dimensions, facts[0].dimensions); })) uniformDimensions = facts[0].dimensions;
    }
    if (uniformWeight) result.weight_g = uniformWeight;
    else if (!(result.weight_g > 0) && globalWeightGrams > 0) result.weight_g = globalWeightGrams;
    if (uniformDimensions) result.packageSize = uniformDimensions.length_cm + '*' + uniformDimensions.width_cm + '*' + uniformDimensions.height_cm + ' cm';

    var matched = 0; var ambiguous = 0;
    var skus = Array.isArray(result.skuList) ? result.skuList : [];
    // An unlabeled packaging row is product-level evidence. It is safe to
    // bind it to one SKU only when the page exposes exactly one SKU; with
    // multiple SKUs the value must remain product-level rather than guessed.
    var singleSkuWeight = uniformWeight || globalWeightGrams;
    if (skus.length === 1 && singleSkuWeight > 0 && !(skus[0]._weight_g > 0)) {
      skus[0]._weight_g = singleSkuWeight;
      if (!(skus[0]._weight_kg > 0)) skus[0]._weight_kg = singleSkuWeight / 1000;
    }
    var assigned = Object.create(null);
    for (var factIndex = 0; factIndex < facts.length; factIndex++) {
      var current = facts[factIndex]; var candidates = [];
      if (current.skuId) {
        for (var skuIdIndex = 0; skuIdIndex < skus.length; skuIdIndex++) {
          var skuIdentity = String(skus[skuIdIndex] && (skus[skuIdIndex]._skuId || skus[skuIdIndex].skuId) || '').trim();
          if (skuIdentity && skuIdentity === current.skuId) candidates.push(skuIdIndex);
        }
      }
      if (candidates.length === 0 && current.key) {
        for (var keyIndex = 0; keyIndex < skus.length; keyIndex++) {
          var skuKey = packagingSpecKey(skus[keyIndex] && (skus[keyIndex].specDesc || skus[keyIndex].name) || '');
          if (skuKey === current.key) candidates.push(keyIndex);
        }
      }
      if (candidates.length === 0 && current.labels.length > 0) {
        for (var containsIndex = 0; containsIndex < skus.length; containsIndex++) {
          var compoundKey = packagingSpecKey(skus[containsIndex] && (skus[containsIndex].specDesc || skus[containsIndex].name) || '');
          if (compoundKey && current.labels.every(function(label) { return compoundKey.indexOf(packagingSpecKey(label)) !== -1; })) candidates.push(containsIndex);
        }
      }
      if (candidates.length !== 1 || assigned[candidates[0]]) { if (candidates.length > 1) ambiguous++; continue; }
      var sku = skus[candidates[0]];
      if (current.weight_g > 0) { sku._weight_g = current.weight_g; if (sku._weight_kg) delete sku._weight_kg; }
      if (current.dimensions) { sku._dimensions = current.dimensions; sku.packageSize = current.packageSize; }
      assigned[candidates[0]] = true; matched++;
    }
    if (facts.length > 0 || globalWeightGrams > 0) console.log('[1688Collector] packaging-schema ' + JSON.stringify({ source: source, rows: facts.length, matchedSkus: matched, ambiguousRows: ambiguous, globalWeight_g: result.weight_g || 0, uniformDimensions: !!uniformDimensions }));
    return result;
  }

  function enrichPackagingFromMainWorld(result, mainData) {
    var root = mainData && mainData.result;
    var dataFields = root && root.data && root.data.productPackInfo && root.data.productPackInfo.fields;
    var model = root && root.global && root.global.globalData && root.global.globalData.model;
    var detail = model && model.detailDescription;
    var modelEntries = detail && detail.pieceWeightScale && detail.pieceWeightScale.pieceWeightScaleInfo;
    var dataEntries = dataFields && dataFields.pieceWeightScale && dataFields.pieceWeightScale.pieceWeightScaleInfo;
    var entries = Array.isArray(modelEntries) && modelEntries.length ? modelEntries : dataEntries;
    var unitWeight = dataFields && dataFields.unitWeight;
    if (!(positivePackagingNumber(unitWeight) > 0)) unitWeight = detail && detail.freightInfo && detail.freightInfo.unitWeight;
    return applyPackagingFacts(result, entries, unitWeightToGrams(unitWeight), 'main-world');
  }

  function packagingHeaderIndex(headers, name) {
    for (var index = 0; index < headers.length; index++) {
      var header = String(headers[index] || '').replace(/\s+/g, '').toLowerCase();
      if (header === name || header.indexOf(name + '(') === 0 || header.indexOf(name + '（') === 0) return index;
    }
    return -1;
  }

  function enrichPackagingFromDom(result) {
    if (!result) return result;
    var modules = document.querySelectorAll('.module-od-product-pack-info');
    var rawEntries = []; var globalWeights = []; var seenRows = Object.create(null);
    for (var moduleIndex = 0; moduleIndex < Math.min(modules.length, 10); moduleIndex++) {
      var tables = modules[moduleIndex].querySelectorAll('table');
      for (var tableIndex = 0; tableIndex < Math.min(tables.length, 5); tableIndex++) {
        var table = tables[tableIndex];
        var headerNodes = table.querySelectorAll('thead th');
        var headers = [];
        for (var headerIndex = 0; headerIndex < headerNodes.length; headerIndex++) headers.push((headerNodes[headerIndex].textContent || '').trim());
        var lengthIndex = packagingHeaderIndex(headers, '长');
        var widthIndex = packagingHeaderIndex(headers, '宽');
        var heightIndex = packagingHeaderIndex(headers, '高');
        var weightIndex = packagingHeaderIndex(headers, '重量');
        if (weightIndex < 0) continue;
        var metricIndexes = [lengthIndex, widthIndex, heightIndex, weightIndex].filter(function(value) { return value >= 0; });
        var firstMetric = metricIndexes.length ? Math.min.apply(Math, metricIndexes) : 0;
        var rows = table.querySelectorAll('tbody tr');
        for (var rowIndex = 0; rowIndex < Math.min(rows.length, 300); rowIndex++) {
          var cells = rows[rowIndex].children; if (!cells || cells.length <= weightIndex) continue;
          var weight = positivePackagingNumber(cells[weightIndex].textContent || '');
          var labels = [];
          for (var labelIndex = 0; labelIndex < firstMetric && labelIndex < cells.length; labelIndex++) {
            var label = String(cells[labelIndex].textContent || '').replace(/\s+/g, ' ').trim();
            if (label) labels.push(label);
          }
          if (labels.length === 0) { if (weight) globalWeights.push(weight); continue; }
          var entry = { skuId: String(rows[rowIndex].getAttribute('data-row-key') || '').trim(), weight: weight };
          for (var partIndex = 0; partIndex < labels.length && partIndex < 6; partIndex++) entry['sku' + (partIndex + 1)] = labels[partIndex];
          if (lengthIndex >= 0 && cells[lengthIndex]) entry.length = positivePackagingNumber(cells[lengthIndex].textContent || '');
          if (widthIndex >= 0 && cells[widthIndex]) entry.width = positivePackagingNumber(cells[widthIndex].textContent || '');
          if (heightIndex >= 0 && cells[heightIndex]) entry.height = positivePackagingNumber(cells[heightIndex].textContent || '');
          var signature = [entry.skuId, labels.join('>'), entry.length, entry.width, entry.height, entry.weight].join('|');
          if (!seenRows[signature]) { seenRows[signature] = true; rawEntries.push(entry); }
        }
      }
    }
    var globalWeight = globalWeights.length && globalWeights.every(function(value) { return value === globalWeights[0]; }) ? globalWeights[0] : 0;
    return applyPackagingFacts(result, rawEntries, globalWeight, 'dom');
  }

  // Route only from the allowlisted MAIN-world projection. This is the actual
  // production router; unlike detectTemplate(), it does not try to read page
  // globals from the isolated content-script world.
  function detectMainWorldRoute(mainData) {
    if (!mainData || typeof mainData !== 'object') return 'dom-fallback';
    var result = mainData.result || {};
    var globalData = result.global && result.global.globalData;
    var model = globalData && globalData.model;
    var offerDetail = model && model.offerDetail;
    var exactModernSkus = mainWorldHasExactModernSkus(mainData);

    var data = result.data;
    var legacyTitle = data && data.productTitle && data.productTitle.fields;
    var legacyPrice = data && data.mainPrice && data.mainPrice.fields;
    var legacyGallery = data && data.gallery && data.gallery.fields;
    var exactLegacySkus = collectionHasEntries(legacyPrice && legacyPrice.finalPriceModel &&
      legacyPrice.finalPriceModel.tradeWithoutPromotion &&
      legacyPrice.finalPriceModel.tradeWithoutPromotion.skuMapOriginal);

    // A model with stable source SKU identities is authoritative. If the model
    // is only a sparse shell while a complete legacy payload coexists, route to
    // legacy instead of letting a generic score make the decision.
    if (offerDetail && exactModernSkus && mainWorldModernSkusNeedTierPrice(mainData)) return 'modern-tier-table';
    if (offerDetail && exactModernSkus) return 'modern-model';
    if (legacyTitle && (exactLegacySkus || legacyGallery)) return 'legacy-init';
    if (offerDetail) return 'modern-model';
    if (data && (data.productPackInfo || data.description || data.screen)) return 'modern-components';
    return 'dom-fallback';
  }

  function mergeExplicitSkuFacts(primary, secondary) {
    if (!primary || !secondary || !Array.isArray(primary.skuList) || !Array.isArray(secondary.skuList)) return primary;
    for (var pi = 0; pi < primary.skuList.length; pi++) {
      var target = primary.skuList[pi];
      var sourceMatches = [];
      var sourceSkuId = normalizedSkuValue(target && (target._skuId || target.skuId));
      if (sourceSkuId) {
        sourceMatches = secondary.skuList.filter(function(candidate) {
          return normalizedSkuValue(candidate && (candidate._skuId || candidate.skuId)) === sourceSkuId;
        });
      }
      if (sourceMatches.length === 0) {
        var sourceSpecId = normalizedSkuValue(target && target.specId);
        if (sourceSpecId) {
          sourceMatches = secondary.skuList.filter(function(candidate) {
            return normalizedSkuValue(candidate && candidate.specId) === sourceSpecId;
          });
        }
      }
      if (sourceMatches.length !== 1) continue;
      var source = sourceMatches[0];
      if (!(target.purchasePrice > 0) && source.purchasePrice > 0) target.purchasePrice = source.purchasePrice;
      if (!(target.stock > 0) && source.stock > 0) target.stock = source.stock;
    }
    return primary;
  }

  function parseGlobalDataModel(windowCtx) {
    try {
      if (!structuredOfferMatches(windowCtx, offerId)) return null;
      var model = windowCtx.result && windowCtx.result.global &&
                  windowCtx.result.global.globalData &&
                  windowCtx.result.global.globalData.model;
      if (!model) return null;
      var od = model.offerDetail;
      if (!od) return null;

      var result = {
        productName: '',
        images: [],
        skuList: [],
        description: '',
        weight_g: 0,
        packageSize: '',
        detailUrl: '',
        categoryId: 0,
        categoryName: '',
        categoryPath: '',
      };

      // Title
      result.productName = String(od.subject || '').trim();

      // Images — try multiple property names (1688 template variations)
      var imgSources = od.imageList || od.images || od.mainImageList || [];
      console.log('[1688Collector] globalDataModel images: imageList=' + (od.imageList ? od.imageList.length : 'undefined') +
        ', images=' + (od.images ? od.images.length : 'undefined') +
        ', mainImageList=' + (od.mainImageList ? od.mainImageList.length : 'undefined'));
      for (var i = 0; i < imgSources.length; i++) {
        var src = '';
        if (typeof imgSources[i] === 'string') {
          src = imgSources[i];
        } else if (imgSources[i] && typeof imgSources[i] === 'object') {
          src = imgSources[i].fullPathImageURI || imgSources[i].url || imgSources[i].src || imgSources[i].original || imgSources[i].imgUrl || imgSources[i].summImageURI || '';
        }
        if (src && src.startsWith('http') && isValidImage(src)) {
          result.images.push(toAbsolute(src));
        }
      }
      console.log('[1688Collector] globalDataModel images extracted: ' + result.images.length + ' from ' + imgSources.length + ' sources');

      // Attributes from featureAttributes[]
      var fas = od.featureAttributes || [];
      if (Array.isArray(fas) && fas.length > 0) {
        var parts = [];
        for (var ai = 0; ai < fas.length; ai++) {
          var fa = fas[ai];
          if (fa && fa.name) {
            parts.push(fa.name + ': ' + (Array.isArray(fa.value) ? fa.value.join(', ') : fa.value || ''));
          }
        }
        if (parts.length > 0) result.description = parts.join('\n');
      }

      // Category
      result.categoryId = firstValue([
        od.leafCategoryId,
        od.categoryId,
        od.categoryID,
        od.catId,
        od.cid,
      ]) || 0;
      result.categoryName = firstValue([
        od.leafCategoryName,
        od.categoryName,
        od.catName,
        od.leafName,
      ]) || '';
      result.categoryPath = buildCategoryPath(od) || buildCategoryPath(model);

      // Detail CDN URL (tmall CDN, returns var offer_details={content:"<HTML>"})
      result.detailUrl = od.detailUrl || '';

      // Weight from detailDescription.freightInfo (in grams / kg)
      try {
        var dd = model.detailDescription;
        if (dd && dd.freightInfo) {
          var fi = dd.freightInfo;
          var uw = fi.unitWeight;
          if (uw !== undefined && uw !== null) {
            var uwNum = parseFloat(String(uw).replace(/[^0-9.]/g, ''));
            if (!isNaN(uwNum) && uwNum > 0) {
              // unitWeight may be in kg (e.g. 2) or g (e.g. 2000); normalize to g
              result.weight_g = uwNum < 10 ? Math.round(uwNum * 1000) : uwNum;
            }
          }
          // Fallback: use first skuWeight value as overall weight (convert kg→g)
          if (!result.weight_g && fi.skuWeight) {
            var skuWtKeys = Object.keys(fi.skuWeight);
            if (skuWtKeys.length > 0) {
              var firstWt = parseFloat(String(fi.skuWeight[skuWtKeys[0]]));
              if (!isNaN(firstWt) && firstWt > 0) {
                // skuWeight is in kg, convert to g if value < 100 (heuristic)
                result.weight_g = firstWt < 100 ? Math.round(firstWt * 1000) : firstWt;
              }
            }
          }
          if (fi.location) result._location = fi.location;
        }
      } catch(e) {}

      // v0.5.5: Packaging dimensions from detailDescription.pieceWeightScale.pieceWeightScaleInfo[]
      // Each entry: { length, width, height, volume (cm), weight (g), skuId (number), sku1 (name) }
      var _pieceWeightMap = null;
      try {
        var dd2 = model.detailDescription;
        if (dd2 && dd2.pieceWeightScale && dd2.pieceWeightScale.pieceWeightScaleInfo) {
          var pwsInfo = dd2.pieceWeightScale.pieceWeightScaleInfo;
          if (Array.isArray(pwsInfo) && pwsInfo.length > 0) {
            _pieceWeightMap = {};
            var _globalDims = null;
            for (var pi = 0; pi < pwsInfo.length; pi++) {
              var pw = pwsInfo[pi];
              var pwWeight = parseFloat(String(pw.weight || '0'));
              var pwLength = parseFloat(String(pw.length || '0'));
              var pwWidth = parseFloat(String(pw.width || '0'));
              var pwHeight = parseFloat(String(pw.height || '0'));
              var pwEntry = {
                weight_g: !isNaN(pwWeight) && pwWeight > 0 ? pwWeight : 0,
                length_cm: !isNaN(pwLength) && pwLength > 0 ? pwLength : 0,
                width_cm: !isNaN(pwWidth) && pwWidth > 0 ? pwWidth : 0,
                height_cm: !isNaN(pwHeight) && pwHeight > 0 ? pwHeight : 0,
                volume: pw.volume || 0,
                skuName: pw.sku1 || '',
              };
              var skuIdKey = String(pw.skuId || '');
              if (skuIdKey) _pieceWeightMap[skuIdKey] = pwEntry;
              if (pwEntry.skuName) _pieceWeightMap['_name:' + pwEntry.skuName] = pwEntry;
              // Use first valid dimensions for top-level packageSize
              if (!_globalDims && pwEntry.length_cm > 0 && pwEntry.width_cm > 0 && pwEntry.height_cm > 0) {
                _globalDims = pwEntry.length_cm + '*' + pwEntry.width_cm + '*' + pwEntry.height_cm + ' cm';
              }
              // Top-level weight from pieceWeightScale (grams, authoritative source)
              if (pwEntry.weight_g > 0 && !result._pwWeightSet) {
                result.weight_g = pwEntry.weight_g;
                result._pwWeightSet = true;
              }
            }
            if (_globalDims) result.packageSize = _globalDims;
            result._pieceWeightMap = _pieceWeightMap;
            console.log('[1688Collector] pieceWeightScaleInfo: ' + pwsInfo.length + ' entries, globalDims=' + (_globalDims || 'none'));
          }
        }
      } catch(e) { console.log('[1688Collector] pieceWeightScale parse error:', e.message); }

      // SKU from customizedProcessingModel.nySkuModel
      try {
        var nysm = model.customizedProcessingModel && model.customizedProcessingModel.nySkuModel;
        if (nysm) {
          var skuInfoMap = nysm.skuInfoMap || {};
          var skuProps = nysm.skuProps || [];
          var skuNames = [];
          if (skuProps.length > 0 && skuProps[0].value && Array.isArray(skuProps[0].value)) {
            skuNames = skuProps[0].value;
          }
          if (skuNames.length === 0 && Object.keys(skuInfoMap).length > 0) {
            skuNames = Object.keys(skuInfoMap).map(function(k) {
              var mappedInfo = skuInfoMap[k] || {};
              return { name: mappedInfo.skuName || mappedInfo.specAttrs || k, _sourceKey: k };
            });
          }
          for (var si = 0; si < skuNames.length; si++) {
            var sn = skuNames[si];
            var skuName = String(sn.name || '').trim();
            if (!skuName) continue;
            var info = skuInfoMap[sn.skuId || sn._skuId || sn._sourceKey] || skuInfoMap[skuName] || {};
            var sourceSkuId = String(info.skuId || info._skuId || sn.skuId || sn._skuId || sn._sourceKey || '');
            var skuPrice = parseFloat(String(info.price || '0').replace(/[^0-9.]/g, ''));
            result.skuList.push({
              name: skuName,
              specDesc: skuName,
              purchasePrice: skuPrice || 0,
              stock: info.canBookCount || 0,
              specId: info.specId || sn.specId || '',
              _skuId: sourceSkuId,
            });
          }
        }
      } catch(e) {}

      // v0.5.2: SKU fallback for Template B — customizedProcessingModel.skuModel
      if (result.skuList.length === 0) try {
        var skum = model.customizedProcessingModel && model.customizedProcessingModel.skuModel;
        if (skum) {
          var skuMap = skum.skuMapOriginal || skum.skuMap || null;
          if (!skuMap || !skuMap.length) {
            var sim = skum.skuInfoMap;
            if (sim) { skuMap = []; for (var simK in sim) { if (sim.hasOwnProperty(simK)) skuMap.push(sim[simK]); } }
          }
          if (!skuMap || !skuMap.length) {
            var pm = skum.priceMap;
            if (pm) { skuMap = []; for (var pmK in pm) { if (pm.hasOwnProperty(pmK)) { var entry = pm[pmK]; entry._skuId = pmK; skuMap.push(entry); } } }
          }
          if (!skuMap || !skuMap.length) {
            var sp = skum.skuProps;
            if (sp && sp.length) skuMap = sp;
          }
          if (skuMap && skuMap.length > 0) {
            for (var si = 0; si < skuMap.length; si++) {
              var se = skuMap[si];
              if (!se || typeof se !== 'object') continue;
              var sname = (se.skuName || se.name || se.specId || se._skuId || 'SKU-' + (si + 1)).trim();
              var sprice = parseFloat(String(se.price || se.discountPrice || se.salePrice || '0').replace(/[^0-9.]/g, ''));
              result.skuList.push({ name: sname, specDesc: sname, purchasePrice: sprice || 0, stock: se.quantity || se.canBookCount || se.stock || 0, specId: se.specId || '', _skuId: String(se.skuId || se._skuId || '') });
            }
            console.log('[1688Collector] parseGlobalDataModel: skuModel fallback → ' + result.skuList.length + ' SKU');
          }
        }
      } catch(e) {}

      // v0.5.4: SKU fallback for modern_basic — tradeModel.skuMap (prices+stock) → offerDetail.skuProps
      if (result.skuList.length === 0) try {
        var tm = model.tradeModel;
        var skuWeightMap = null;
        try {
          var dd = model.detailDescription;
          if (dd && dd.freightInfo && dd.freightInfo.skuWeight) {
            skuWeightMap = dd.freightInfo.skuWeight;
          }
        } catch(e) {}

        // Path A: tradeModel.skuMap has full data (price, stock, skuId, specAttrs)
        var skuMapArr = null;
        if (tm) {
          skuMapArr = tm.skuMap;
          if (!skuMapArr || !skuMapArr.length) {
            // skuMap might be an object keyed by skuId
            if (tm.skuMap && typeof tm.skuMap === 'object') {
              skuMapArr = [];
              for (var sk in tm.skuMap) { if (tm.skuMap.hasOwnProperty(sk)) { var e = tm.skuMap[sk]; e._skuId = sk; skuMapArr.push(e); } }
            }
          }
        }
        if (skuMapArr && skuMapArr.length > 0) {
          for (var si = 0; si < skuMapArr.length; si++) {
            var se = skuMapArr[si];
            if (!se || typeof se !== 'object') continue;
            var sname = (se.specAttrs || se.skuName || se.name || se.specId || se._skuId || ('SKU-' + (si + 1))).trim();
            var sprice = parseFloat(String(se.price || se.discountPrice || se.salePrice || '0').replace(/[^0-9.]/g, ''));
            var sstock = parseInt(se.canBookCount, 10) || 0;
            var skuId = String(se.skuId || se._skuId || '');
            var skuWeight = 0;
            if (skuWeightMap && skuId) {
              var sw = skuWeightMap[skuId];
              if (sw !== undefined) skuWeight = parseFloat(String(sw));
            }
            var tradeSku = {
              name: sname,
              specDesc: sname,
              purchasePrice: sprice || 0,
              stock: sstock,
              specId: se.specId || '',
              _skuId: skuId,
            };
            if (skuWeight > 0) tradeSku._weight_kg = skuWeight;
            result.skuList.push(tradeSku);
          }
          if (result.skuList.length > 0) {
            console.log('[1688Collector] parseGlobalDataModel: skuMap fallback → ' + result.skuList.length + ' SKU (with prices)');
          }
        }

        // Path B: offerDetail.skuProps[0].value (names + images, no individual prices)
        if (result.skuList.length === 0) {
          var odSkuProps = od.skuProps;
          if (odSkuProps && Array.isArray(odSkuProps) && odSkuProps.length > 0) {
            var skuValues = odSkuProps[0].value;
            if (skuValues && Array.isArray(skuValues) && skuValues.length > 0) {
              var minPrice = 0, maxPrice = 0;
              if (tm) {
                minPrice = parseFloat(String(tm.minPrice || '0').replace(/[^0-9.]/g, ''));
                maxPrice = parseFloat(String(tm.maxPrice || '0').replace(/[^0-9.]/g, ''));
              }
              for (var svi = 0; svi < skuValues.length; svi++) {
                var sv = skuValues[svi];
                var svName = sv.name || '';
                if (!svName) continue;
                var fallbackSku = {
                  name: svName,
                  specDesc: svName,
                  purchasePrice: minPrice || 0,
                  stock: 0,
                  specId: '',
                };
                var fallbackImage = strictHttpsImage(sv.imageUrl);
                if (fallbackImage) fallbackSku._skuImage = fallbackImage;
                result.skuList.push(fallbackSku);
              }
              if (result.skuList.length > 0) {
                if (minPrice > 0 && maxPrice > 0) {
                  result._priceRange = String(minPrice) + '-' + String(maxPrice);
                }
                console.log('[1688Collector] parseGlobalDataModel: od.skuProps fallback → ' + result.skuList.length + ' SKU, price range ' + (result._priceRange || 'N/A'));
              }
            }
          }
        }
      } catch(e) { console.log('[1688Collector] SKU fallback error:', e.message); }

      // Bounded MAIN-world React fallback. The background projector has already
      // validated exact-offer provenance and reduced the Fiber data to this
      // explicit field allowlist; arbitrary React props never reach this path.
      if (result.skuList.length === 0) try {
        var reactSkuDataList = model.reactSkuDataList;
        if (Array.isArray(reactSkuDataList) && reactSkuDataList.length > 0 && reactSkuDataList.length <= 300) {
          for (var reactSkuIndex = 0; reactSkuIndex < reactSkuDataList.length; reactSkuIndex++) {
            var reactEntry = reactSkuDataList[reactSkuIndex];
            if (!reactEntry || typeof reactEntry !== 'object') continue;
            var reactIdentity = String(reactEntry.skuId || reactEntry.skuKey || '').trim();
            var reactSpecId = String(reactEntry.specId || '').trim();
            var reactSpecAttrs = decodeSkuText(reactEntry.specAttrs || '').trim();
            if ((!reactIdentity && !reactSpecId) || !reactSpecAttrs) continue;
            var reactPrice = parseFloat(String(reactEntry.price || reactEntry.discountPrice || '0').replace(/[^0-9.]/g, ''));
            var reactStock = parseInt(reactEntry.canBookCount, 10);
            var reactSku = {
              name: reactSpecAttrs,
              specDesc: reactSpecAttrs,
              purchasePrice: isNaN(reactPrice) ? 0 : reactPrice,
              stock: isNaN(reactStock) ? 0 : reactStock,
              specId: reactSpecId,
              _skuId: reactIdentity,
            };
            var reactLabels = reactEntry.currentLabelProps;
            var reactImage = canonicalSkuImageUrl(reactLabels && reactLabels.imageUrl, null, 'react-entry');
            if (reactImage) reactSku._skuImage = reactImage;
            result.skuList.push(reactSku);
          }
          if (result.skuList.length > 0) console.log('[1688Collector] parseGlobalDataModel: bounded React SKU fallback → ' + result.skuList.length + ' SKU');
        }
      } catch(e) { console.log('[1688Collector] React SKU fallback error:', e.message); }

      if (result.skuList.length === 0 && model.tradeModel && model.tradeModel.skuTradeSupported === false) {
        var singlePrice = mainWorldFirstTierPrice(windowCtx);
        if (singlePrice > 0) {
          var singleStock = parseInt(model.tradeModel.canBookedAmount, 10);
          result.skuList.push({
            name: '默认', specDesc: '默认规格', purchasePrice: singlePrice,
            specId: 'default-' + offerId,
            stock: isNaN(singleStock) || singleStock < 0 ? 0 : singleStock,
          });
        }
      }

      // Trade/pricing metadata
      try {
        var tm2 = model.tradeModel;
        if (tm2) {
          if (tm2.beginAmount) result._beginAmount = tm2.beginAmount;
          if (tm2.minPrice && !result._priceRange) result._priceRange = String(tm2.minPrice) + '-' + String(tm2.maxPrice || tm2.minPrice);
          if (tm2.canBookedAmount) result._stockTotal = tm2.canBookedAmount;
        }
      } catch(e) {}

      // v0.5.5: Apply pieceWeightScaleInfo to SKU entries (match by skuId or name)
      if (_pieceWeightMap && result.skuList.length > 0) {
        for (var si = 0; si < result.skuList.length; si++) {
          var sku = result.skuList[si];
          var matchKey = sku._skuId || '';
          var pw = _pieceWeightMap[matchKey];
          if (!pw && sku.name) pw = _pieceWeightMap['_name:' + sku.name];
          if (!pw) continue;
          if (pw.weight_g > 0) sku._weight_g = pw.weight_g;
          if (pw.weight_g > 0 && !sku._weight_kg) sku._weight_kg = pw.weight_g / 1000;
          if (pw.length_cm > 0 || pw.width_cm > 0 || pw.height_cm > 0) {
            sku._dimensions = { length_cm: pw.length_cm, width_cm: pw.width_cm, height_cm: pw.height_cm };
            if (!sku.packageSize) sku.packageSize = pw.length_cm + '*' + pw.width_cm + '*' + pw.height_cm + ' cm';
          }
        }
      }

      // SKU images from every offerDetail.skuProps layer. Source identity wins;
      // otherwise a single option-value image may be reused across compound SKUs.
      if (result.skuList.length > 0) try {
        var imageCandidates = skuImageCandidates(od);
        if (imageCandidates.length > 0) {
          var matchedImgs = 0;
          for (var imageSkuIndex = 0; imageSkuIndex < result.skuList.length; imageSkuIndex++) {
            var imageSku = result.skuList[imageSkuIndex];
            if (strictHttpsImage(imageSku._skuImage)) continue;
            var matchedImage = deterministicSkuImage(imageSku, imageCandidates);
            if (matchedImage) {
              imageSku._skuImage = matchedImage;
              matchedImgs++;
            }
          }
          console.log('[1688Collector] parseGlobalDataModel: skuImages matched ' + matchedImgs + '/' + result.skuList.length + ' SKU from skuProps');
        }
      } catch(e) {}

      if (!result.productName && result.images.length === 0 && result.skuList.length === 0) return null;
      console.log('[1688Collector] Extracted from globalDataModel: ' + result.productName.substring(0,40) +
        ' (' + result.skuList.length + ' SKU, ' + result.images.length + ' imgs, ' + result.weight_g + 'g)');
      return result;
    } catch(e) {
      console.log('[1688Collector] parseGlobalDataModel error:', e.message);
      return null;
    }
  }

  // Fetch desc HTML from tmall CDN (modern 1688 template)
  // Returns JS wrapper: var offer_details={content:"<img src=...>"}
  function resolveItemCdnReference(_detailUrl, callback) {
    // Item CDN URLs are provenance-only in protocol v1 and are never fetched by the extension.
    callback(null);
  }

  function parseTmallResponse(text) {
    var html = '';
    // Format 1: var offer_details={content:"<HTML>"}
    var contentMatch = text.match(/"content"\s*:\s*"([\s\S]*?)(?:"\s*\}|"\s*,)/);
    if (contentMatch) {
      html = contentMatch[1];
      html = html.replace(/\\"/g, '"').replace(/\\n/g, '\n').replace(/\\r/g, '\r').replace(/\\t/g, '\t').replace(/\\\\/g, '\\');
    } else {
      var m2 = text.match(/"content"\s*:\s*"([^"]+(?:\\"[^"]+)*)"\s*\}/);
      if (m2) html = m2[1].replace(/\\"/g, '"').replace(/\\n/g, '\n').replace(/\\r/g, '\r');
    }
    // Format 2: var desc='<HTML>' (newer tmall CDN format)
    if (!html || html.length <= 10) {
      var descMatch = text.match(/var desc='([\s\S]*)'\s*;?\s*$/);
      if (descMatch && descMatch[1]) {
        html = descMatch[1];
        html = html.replace(/\\'/g, "'").replace(/\\n/g, '\n').replace(/\\r/g, '\r').replace(/\\t/g, '\t');
      }
    }
    return html && html.length > 10 ? html : '';
  }

  function disabledItemCdnReference(_detailUrl, callback) {
    try {
      var request = null;
      if (!request) { callback(''); return; }
      chrome.runtime.sendMessage(request, function(response) {
        if (chrome.runtime.lastError) {
          console.log('[1688Collector] tmall CDN background proxy error:', chrome.runtime.lastError.message);
          callback(null);
          return;
        }
        var html = '';
        if (response && typeof response.text === 'string') html = parseTmallResponse(response.text);
        else if (response && typeof response.html === 'string') html = response.html;
        if (!html) {
          var responseLength = response && typeof response.text === 'string' ? response.text.length : 0;
          console.log('[1688Collector] tmall CDN background proxy returned empty html. body length=' + responseLength);
          // Fallback: try alibaba desc API as last resort
          if (offerId) {
            fetchDescHtml(offerId, callback);
          } else {
            callback(null);
          }
          return;
        }
        if (html) html = html.replace(/data-src=/gi, 'src=');
        console.log('[1688Collector] tmall CDN background proxy OK, html len=' + html.length);
        callback(html || null);
      });
    } catch(e) {
      console.log('[1688Collector] tmall background send exception:', e.message);
      callback(null);
    }
  }

  // Package size parser (unitSize "30X20X15" -> structured dimensions)
  function parsePackageSize(raw) {
    if (!raw || typeof raw !== 'string') return null;
    var cleaned = raw.replace(/CM|cm|mm|MM/gi, '').trim();
    var parts = cleaned.split(/[*xX]/);
    if (parts.length < 3) return null;
    var l = parseFloat(parts[0]);
    var w = parseFloat(parts[1]);
    var h = parseFloat(parts[2]);
    if (isNaN(l) || isNaN(w) || isNaN(h) || l <= 0 || w <= 0 || h <= 0) return null;
    return { length_cm: l, width_cm: w, height_cm: h };
  }

  // Desc HTML fetch (primary: alibaba.com desc API)
  function fetchDescHtml(offerId, callback) {
    if (!offerId) { callback(null); return; }
    function fetchThroughWorker() {
      var done = false;
      var safety = setTimeout(function() {
        if (!done) { done = true; callback(null); }
      }, 10000);
      try {
        var request = collectorSubrequest('fetchDescApi');
        if (!request || request.offerId !== offerId) { clearTimeout(safety); done = true; callback(''); return; }
        chrome.runtime.sendMessage(request, function(response) {
          if (done) return;
          clearTimeout(safety);
          done = true;
          if (chrome.runtime.lastError || !response || !response.html) {
            callback(null);
            return;
          }
          callback(response.html);
        });
      } catch(e) {
        if (!done) { clearTimeout(safety); done = true; callback(null); }
      }
    }

    fetchThroughWorker();
  }

  function canonicalDetailImageUrl(value) {
    if (!value) return '';
    try {
      var parsed = new URL(value, window.location.origin);
      if (parsed.protocol === 'http:' && (parsed.hostname === 'cbu01.alicdn.com' || parsed.hostname === 'itemcdn.tmall.com')) parsed.protocol = 'https:';
      if (parsed.protocol !== 'https:' || parsed.username || parsed.password || parsed.port) return '';
      parsed.search = '';
      parsed.hash = '';
      return isValidImage(parsed.href) ? parsed.href : '';
    } catch(e) { return ''; }
  }

  function isExcludedDetailImageNode(img) {
    if (!img) return true;
    var className = String(img.className || '').toLowerCase();
    if (className.indexOf('dynamic-backup-img') !== -1) return true;
    if (img.closest && img.closest('.offer-image-wrap, [class*="recommend"], [class*="Recommend"], a[href*="/offer/"]')) return true;
    return false;
  }

  function detailImagesFromScope(scope) {
    if (!scope || !scope.querySelectorAll) return [];
    var images = [];
    var seen = {};
    var nodes = scope.querySelectorAll('img');
    for (var i = 0; i < nodes.length; i++) {
      var img = nodes[i];
      if (isExcludedDetailImageNode(img)) continue;
      var source = img.getAttribute('src') || img.getAttribute('data-src') || img.getAttribute('data-lazyload') || img.getAttribute('data-original') || '';
      var canonical = canonicalDetailImageUrl(source);
      if (!canonical || seen[canonical]) continue;
      seen[canonical] = true;
      images.push(canonical);
    }
    return images;
  }

  function extractDetailImagesFromDom() {
    try {
      var section = document.querySelector('#description');
      if (!section) return [];
      var directImages = detailImagesFromScope(section.querySelector('#detail'));
      if (directImages.length) return directImages;
      var nodes = section.querySelectorAll('*');
      for (var i = 0; i < nodes.length; i++) {
        var shadow = nodes[i] && nodes[i].shadowRoot;
        if (!shadow) continue;
        var shadowImages = detailImagesFromScope(shadow.querySelector('#detail'));
        if (shadowImages.length) return shadowImages;
      }
      return [];
    } catch(e) { return []; }
  }

  function preferPreciseDomDetailImages(baseData) {
    var domImages = extractDetailImagesFromDom();
    if (!domImages.length) return false;
    baseData.detailImages = domImages;
    if (String(baseData.descSource || '').indexOf('detail-dom') === -1) {
      baseData.descSource = baseData.descSource && baseData.descSource !== 'none'
        ? baseData.descSource + '+detail-dom'
        : 'detail-dom';
    }
    return true;
  }

  function detailDomCouldStillMount() {
    try {
      var section = document.querySelector('#description');
      if (section) {
        if (section.querySelector('.html-description, v-detail-m, v-detail-7, [id^="detail-shadow-vender-"]')) return true;
        return document.readyState !== 'complete' && !!section.querySelector('.collapse-body');
      }
      return document.readyState !== 'complete' && !!document.querySelector('#navTabs');
    } catch(e) { return false; }
  }

  function finishWithDetailImages(baseData, callback, startedAt) {
    var started = startedAt || Date.now();
    var foundInDom = preferPreciseDomDetailImages(baseData);
    var hasExistingDetails = Array.isArray(baseData.detailImages) && baseData.detailImages.length > 0;
    if (foundInDom || hasExistingDetails || !detailDomCouldStillMount() || Date.now() - started >= 10000) {
      if (!baseData.descSource) baseData.descSource = 'none';
      callback(formatResult(baseData));
      return;
    }
    window.setTimeout(function() { finishWithDetailImages(baseData, callback, started); }, 250);
  }

  // Extract image URLs from HTML string
  function extractImagesFromHtml(html) {
    if (!html) return [];
    try {
      var parsed = new DOMParser().parseFromString(html, 'text/html');
      var scope = parsed.querySelector('#detail') || parsed.body;
      return detailImagesFromScope(scope);
    } catch(e) {
      var images = [];
      var seen = {};
      var re = /<img\b[^>]*>/gi;
      var tag;
      while ((tag = re.exec(html)) !== null) {
        if (/dynamic-backup-img|offer-image-wrap|recommend/i.test(tag[0])) continue;
        var sourceMatch = tag[0].match(/(?:src|data-src|data-lazyload|data-original)=["']([^"']+)["']/i);
        var source = sourceMatch && sourceMatch[1] || '';
        if (!source || !source.startsWith('http') || !isValidImage(source)) continue;
        var canonical = toAbsolute(source).split('?')[0].split('#')[0];
        if (!canonical || seen[canonical]) continue;
        seen[canonical] = true;
        images.push(canonical);
      }
      return images;
    }
  }

  // Build HTML from nodeMap details array (fallback)
  function buildDescFromNodeMap(details) {
    if (!details || !details.length) return '';
    var html = '';
    for (var i = 0; i < details.length; i++) {
      var item = details[i];
      if (!item || !item.type) continue;
      if (item.type === 'text' && item.text) {
        html += '<p>' + item.text + '</p>';
      } else if (item.type === 'image' && item.url) {
        html += '<img src="' + item.url + '" />';
      }
    }
    return html;
  }

  // ── MAIN world bridge ──
  var _mainWorldNodeMapDesc = null;
  var _activeCollectionContext = null;

  function collectorSubrequest(action, extra) {
    var context = _activeCollectionContext;
    if (!context || needsUserVerification()) { _activeCollectionContext = null; return null; }
    var request = { action: action, version: 1, runtimeVersion: COLLECTOR_RUNTIME_VERSION, taskId: context.taskId, offerId: context.offerId, pageNonce: context.pageNonce };
    if (extra) for (var key in extra) if (Object.prototype.hasOwnProperty.call(extra, key)) request[key] = extra[key];
    return request;
  }

  function fetchFromMainWorld(callback) {
    var request = collectorSubrequest('read1688PageData');
    if (!request) {
      callback(null, { status: 'failed', errorCode: 'MAIN_WORLD_CONTEXT_INVALID', error: 'collector task context is unavailable' });
      return;
    }
    chrome.runtime.sendMessage(request, function(response) {
      if (chrome.runtime.lastError) {
        callback(null, { status: 'failed', errorCode: 'MAIN_WORLD_EXECUTION_FAILED', error: String(chrome.runtime.lastError.message || 'MAIN-world bridge failed').slice(0, 500) });
        return;
      }
      if (!response || !response.success) {
        callback(null, {
          status: response && response.status || 'failed',
          errorCode: response && response.errorCode || 'MAIN_WORLD_DATA_UNAVAILABLE',
          error: String(response && response.error || 'structured product provenance unavailable').slice(0, 500),
        });
        return;
      }
      if (!response.data) {
        callback(null, { status: 'failed', errorCode: 'MAIN_WORLD_DATA_UNAVAILABLE', error: 'structured product provenance unavailable' });
        return;
      }
      callback(response.data, null);
    });
  }

  function fetchReadyMainWorld(callback, startedAt, attempts, previousFailure) {
    var started = startedAt || Date.now();
    var readAttempts = attempts || 0;
    var context = _activeCollectionContext;
    fetchFromMainWorld(function(mainData, bridgeFailure) {
      var currentFailure = mainData ? null : (bridgeFailure || previousFailure || null);
      if (_activeCollectionContext !== context || needsUserVerification()) { callback(null, currentFailure); return; }
      if (currentFailure && currentFailure.errorCode === 'MAIN_WORLD_PERMISSION_DENIED') {
        callback(null, currentFailure);
        return;
      }
      var elapsed = Date.now() - started;
      var modernPage = !!document.querySelector('.expand-view-item.v-flex, .gyp-pro-table-title, .od-pc-offer-main-image, [class*="od-pc-offer"]');
      // The SKU table and the authoritative axis/image model mount separately
      // on modern 1688 pages. Do not commit the first snapshot that has prices
      // while skuProps is still absent; that snapshot can only produce a v2
      // import and permanently loses visual grouping evidence.
      var exactModernReady = mainWorldHasExactModernSkus(mainData)
        && mainWorldHasExactModernAxes(mainData);
      // Modern 1688 pages expose usable-looking DOM rows before their exact
      // source SKU identities and skuProps images reach MAIN world. Do not
      // commit that early DOM snapshot: it creates variant-N identities and
      // permanently loses per-SKU image evidence at the import boundary.
      if ((mainData && (!modernPage || exactModernReady)) ||
          (!mainData && readAttempts > 0 && domHasCurrentOfferEvidence() && !modernPage) ||
          elapsed >= 5000) {
        callback(mainData, mainData ? null : currentFailure);
        return;
      }
      window.setTimeout(function() {
        fetchReadyMainWorld(callback, started, readAttempts + 1, currentFailure);
      }, 200);
    });
  }

  // ── ISOLATED world direct read ──
  function tryIsolatedInitData() {
    try {
      var init = window.__INIT_DATA || window.__detail_data__;
      if (!init) return null;
      var rd = init.result && init.result.data;
      if (!rd || !rd.productTitle) return null;
      var title = rd.productTitle.fields && rd.productTitle.fields.title || '';
      if (title && title.length > 2) { console.log('[1688Collector] ISOLATED world has data'); return init; }
      return null;
    } catch(e) { return null; }
  }

  function tryReadInitData() {
    try {
      var init = window.__INIT_DATA || window.__detail_data__;
      if (!init) return null;
      var rd = init.result && init.result.data;
      if (!rd) return null;

      try {
        var rg = init.result && init.result.global;
        if (rg) {
          console.log('[1688Collector DEBUG] global keys:', Object.keys(rg));
          if (rg.offerDetail) {
            var od2 = rg.offerDetail;
            console.log('[1688Collector DEBUG] offerDetail keys:', Object.keys(od2));
            console.log('[1688Collector DEBUG] offerDetail.subject:', od2.subject ? String(od2.subject).substring(0,60) : '(none)');
            console.log('[1688Collector DEBUG] offerDetail.imageList:', od2.imageList ? (Array.isArray(od2.imageList) ? od2.imageList.length : typeof od2.imageList) : '(none)');
          }
        }
      } catch(e) {}

      var title = '';
      try { title = rd.productTitle && rd.productTitle.fields && rd.productTitle.fields.title || ''; } catch(e) {}
      if (!title || title.length < 2) return null;

      var images = [];
      try { images = rd.gallery && rd.gallery.fields && rd.gallery.fields.offerImgList || []; } catch(e) {}
      if (!title && images.length === 0) return null;

      return init;
    } catch(e) { return null; }
  }

  // ── Parse __INIT_DATA (old template) ──
  function parseInitData(init) {
    if (!init) return null;
    var result = { productName: '', images: [], skuList: [], description: '', weight_g: 0, packageSize: '' };
    var rd = init.result && init.result.data;
    if (!rd) return null;

    try {
      if (!structuredOfferMatches(init, offerId)) return null;
      var ptf = rd.productTitle && rd.productTitle.fields;
      if (ptf) result.productName = String(ptf.title || ptf.subject || '').trim();

      var gf = rd.gallery && rd.gallery.fields;
      if (gf && gf.offerImgList) {
        for (var gi = 0; gi < gf.offerImgList.length; gi++) {
          var u = String(gf.offerImgList[gi]).trim();
          if (u && u.startsWith('http') && isValidImage(u)) result.images.push(toAbsolute(u));
        }
      }
      if (result.images.length === 0 && gf && gf.mainImage && Array.isArray(gf.mainImage)) {
        for (var mii = 0; mii < gf.mainImage.length; mii++) {
          var mu = String(gf.mainImage[mii]).trim();
          if (mu && mu.startsWith('http')) result.images.push(toAbsolute(mu));
        }
      }

      var skuSource = null;
      try {
        var fpm = rd.mainPrice && rd.mainPrice.fields && rd.mainPrice.fields.finalPriceModel;
        if (fpm && fpm.tradeWithoutPromotion && fpm.tradeWithoutPromotion.skuMapOriginal) {
          skuSource = fpm.tradeWithoutPromotion.skuMapOriginal;
        }
      } catch(e) {}

      if (skuSource && skuSource.length > 0) {
        for (var si = 0; si < skuSource.length; si++) {
          var entry = skuSource[si];
          var attrs = entry.specAttrs || [];
          var parts = [];
          for (var sa = 0; sa < attrs.length; sa++) {
            if (attrs[sa].value) parts.push(attrs[sa].value);
          }
          var skuName = parts.join(' > ') || 'SKU-' + (si + 1);
          var skuPrice = parseFloat(
            String(entry.price || entry.discountPrice || '0').replace(/[^0-9.]/g, '')
          );
          var legacySku = {
            name: skuName,
            specDesc: skuName,
            purchasePrice: skuPrice || 0,
            stock: entry.quantity || entry.stock || 0,
          };
          var explicitSkuId = String(entry.skuId || entry._skuId || '').trim();
          var explicitSpecId = String(entry.specId || '').trim();
          var directImage = strictHttpsImage(entry.imageUrl || entry.imgUrl || entry.url);
          if (explicitSkuId) legacySku._skuId = explicitSkuId;
          if (explicitSpecId) legacySku.specId = explicitSpecId;
          if (directImage) legacySku._skuImage = directImage;
          result.skuList.push(legacySku);
        }
      }

      var parts2 = [];
      try {
        var productParams = rd.productParams && rd.productParams.fields;
        if (productParams && productParams.attributes && Array.isArray(productParams.attributes)) {
          for (var ai = 0; ai < productParams.attributes.length; ai++) {
            var attr = productParams.attributes[ai];
            if (attr.name && attr.value) {
              parts2.push(attr.name + ': ' + attr.value);
            }
          }
        }
      } catch(e) {}

      var offerDetail = null;
      try {
        offerDetail = init.result && init.result.global && init.result.global.offerDetail;
        if (offerDetail) {
          var attrs2 = offerDetail.attributes || {};
          for (var ak in attrs2) {
            var av = attrs2[ak];
            if (av !== null && av !== undefined && String(av).trim()) {
              parts2.push(ak + ': ' + String(av).trim());
            }
          }
          var detailKeys = ['material','brand','placeOfOrigin','style','function','color','size','weight',
                           'packageSize','packageWeight','model','productionDate','usage'];
          var labels = { material:'材质', brand:'品牌', placeOfOrigin:'产地', style:'风格', function:'功能',
                         color:'颜色', size:'尺寸', weight:'重量', packageSize:'包装尺寸',
                         packageWeight:'包装重量', model:'型号', productionDate:'上市时间', usage:'适用场景' };
          for (var dk = 0; dk < detailKeys.length; dk++) {
            var k = detailKeys[dk];
            var v = offerDetail[k];
            if (v !== undefined && v !== null && String(v).trim()) {
              parts2.push((labels[k] || k) + ': ' + String(v).trim());
            }
          }
        }
      } catch(e) {}
      if (parts2.length > 0) result.description = parts2.join('\n');

      if (offerDetail) {
        try {
          var w = offerDetail.weight || offerDetail.packageWeight;
          if (w !== undefined && w !== null) {
            var wNum = parseFloat(String(w).replace(/[^0-9.]/g, ''));
            if (!isNaN(wNum) && wNum > 0) result.weight_g = wNum;
          }
          if (offerDetail.packageSize) {
            result.packageSize = String(offerDetail.packageSize).trim();
          }
        } catch(e) {}
      }

    } catch(e) {}

    if (!result.productName && result.images.length === 0 && result.skuList.length === 0) return null;

    try {
      var pageOfferId = (href.match(/offer\/(\d+)/) || [])[1] || '';
      if (pageOfferId) {
        var dataOfferId = '';
        try { dataOfferId = rd.product && rd.product.fields && rd.product.fields.offerId || ''; } catch(e) {}
        if (!dataOfferId) try { dataOfferId = rd.gallery && rd.gallery.fields && rd.gallery.fields.offerId || ''; } catch(e) {}
        if (!dataOfferId) try { dataOfferId = init.result && init.result.global && init.result.global.offerId || ''; } catch(e) {}
        if (!dataOfferId) try { dataOfferId = init.result && init.result.module && init.result.module.id || ''; } catch(e) {}
        if (!dataOfferId || dataOfferId !== pageOfferId) {
          console.log('[1688Collector] offerId mismatch: page=' + pageOfferId + ' data=' + dataOfferId + ', skipping __INIT_DATA');
          return null;
        }
      }
    } catch(e) {}

    return result;
  }

  // ── Tier 2: DOM fallback ──
  function extractDom() {
    var data = { productName: '', images: [], skuList: [], description: '', categoryId: '', categoryName: '', categoryPath: '' };

    var docTitle = (document.title || '').replace(/\s*[-—|｜]\s*1688.*$/, '').replace(/\s*[-—|｜]\s*阿里巴巴.*$/, '').trim();

    var titleSelectors = [
      '.d-title', '.detail-title', 'h1.d-title', '.mod-detail-title h1',
      '[data-trace="title"]', '.offer-title', '#mod-detail-title h1',
      '.title-content', '.product-title', '.main-title',
    ];
    var bodyTitle = '';
    for (var ts = 0; ts < titleSelectors.length; ts++) {
      var el = document.querySelector(titleSelectors[ts]);
      if (el && el.textContent.trim().length > 5) {
        bodyTitle = el.textContent.trim();
        break;
      }
    }

    if (bodyTitle && docTitle) {
      var bodyWords = bodyTitle.replace(/\s+/g, '');
      var docWords = docTitle.replace(/\s+/g, '');
      if (docWords.indexOf(bodyWords) !== -1 || bodyWords.indexOf(docWords) !== -1 ||
          docWords.indexOf(bodyWords.substring(0, 4)) !== -1) {
        data.productName = bodyTitle;
      } else {
        data.productName = docTitle;
        console.log('[1688Collector] title mismatch — body="' + bodyTitle.substring(0,30) + '" doc="' + docTitle.substring(0,30) + '", using doc');
      }
    } else if (bodyTitle) {
      data.productName = bodyTitle;
    } else if (docTitle) {
      data.productName = docTitle;
    }

    var domCategory = extractDomCategory();
    data.categoryId = domCategory.categoryId || '';
    data.categoryName = domCategory.categoryName || '';
    data.categoryPath = domCategory.categoryPath || '';

    // Images — broad + modern template selectors
    var imgSelectors = [
      '.mod-detail-gallery img', '.detail-gallery img',
      '.mod-detail-preview img', '.detail-preview img',
      '.mod-detail-main-img img', '.detail-main-img img',
      '#J_ImgBooth img', '.tab-gallery img',
      '.main-img-box img', '.detail-gallery-item img',
      '.offer-img img', '.od-pc-offer-main-image img',
      '.ant-image img', '.v-image-wrap img',
      'img[src*="cbu01.alicdn.com"]', 'img[src*="img.alicdn.com/imgextra"]',
      'img[src*="alicdn.com"]', 'img[data-src*="alicdn.com"]',
    ];
    var seen = {};
    for (var is = 0; is < imgSelectors.length; is++) {
      var els = document.querySelectorAll(imgSelectors[is]);
      for (var ii = 0; ii < els.length; ii++) {
        var src = els[ii].getAttribute('src') || els[ii].getAttribute('data-src') ||
                  els[ii].getAttribute('data-original') || els[ii].getAttribute('data-lazy') || '';
        var clean = src.split('?')[0];
        if (src && !seen[clean] && isValidImage(src)) {
          seen[clean] = true;
          data.images.push(toAbsolute(src));
        }
      }
      if (data.images.length >= 10) break;
    }

    // SKU
    // The gyp-pro table is already the fully expanded sellable-variant list.
    // Parse it before generic filters; the grain selector also contains an
    // "全部" button and would otherwise create 17 image-less pseudo variants.
    data.skuList = exactGypTableSkus();
    var skuRows = document.querySelectorAll(
      '.sku-item, [data-role="sku-item"], .variation-item, ' +
      '.sku-row, .spec-item, .mod-sku-item, ' +
      '.js-sku-item, [class*="sku-item"], [class*="variation"]:not([class*="gallery"])'
    );
    if (data.skuList.length === 0 && skuRows.length > 0) {
      var rowImageDiagnostic = {};
      for (var sr = 0; sr < skuRows.length; sr++) {
        var el2 = skuRows[sr];
        var nameEl = el2.querySelector('.sku-name, .spec-name, .name, dt');
        var name = nameEl ? (nameEl.textContent || '').trim() : (el2.textContent || '').trim();
        if (!name) continue;
        var priceEl = el2.querySelector('.sku-price, .spec-price, .price, dd');
        var priceText = priceEl ? (priceEl.textContent || '') : (el2.textContent || '');
        var pr = parseFloat(priceText.replace(/[^0-9.]/g, ''));
        var domSku = { name: name, specDesc: name, purchasePrice: isNaN(pr) ? 0 : pr };
        var rowImage = safeDomSkuImage(el2, rowImageDiagnostic);
        if (rowImage) domSku._skuImage = rowImage;
        data.skuList.push(domSku);
      }
      logSkuImageDiagnostic('skuRows', data.skuList.length, rowImageDiagnostic);
    }

    if (data.skuList.length === 0) {
      var skuBtns = document.querySelectorAll(SKU_SOURCE_SELECTOR);
      var freeSpecs = [];
      var pricedSpecs = [];
      var buttonImageDiagnostic = {};
      for (var sb = 0; sb < skuBtns.length; sb++) {
        var btn = skuBtns[sb];
        var btnText = (btn.textContent || '').trim();
        if (!btnText || btnText.length > 60) continue;
        var priceMatch = btnText.match(/[¥￥]([\d.]+)/);
        if (priceMatch) {
          var btnPrice = parseFloat(priceMatch[1]);
          var btnName = btnText.replace(/[¥￥][\d.]+.*$/, '').trim();
          if (btnName && btnPrice > 0) pricedSpecs.push({ name: btnName, price: btnPrice, source: btn });
        } else {
          freeSpecs.push({ name: btnText, source: btn });
        }
      }
      var pricedNames = {};
      for (var pni = 0; pni < pricedSpecs.length; pni++) {
        pricedNames[pricedSpecs[pni].name] = true;
      }
      freeSpecs = freeSpecs.filter(function(fs) { return !pricedNames[fs.name]; });
      var freeSeen = {};
      freeSpecs = freeSpecs.filter(function(fs) { if (freeSeen[fs.name]) return false; freeSeen[fs.name] = true; return true; });
      for (var pri = 0; pri < pricedSpecs.length; pri++) {
        pricedSpecs[pri].imageEvidence = safeDomSkuButtonImageEvidence(pricedSpecs[pri].source, buttonImageDiagnostic);
      }
      for (var fri = 0; fri < freeSpecs.length; fri++) {
        freeSpecs[fri].imageEvidence = safeDomSkuButtonImageEvidence(freeSpecs[fri].source, buttonImageDiagnostic);
      }

      if (pricedSpecs.length > 0 && freeSpecs.length > 0) {
        for (var psi = 0; psi < pricedSpecs.length; psi++) {
          for (var fsi = 0; fsi < freeSpecs.length; fsi++) {
            var combinedName = freeSpecs[fsi].name + ' > ' + pricedSpecs[psi].name;
            var combinedSku = { name: combinedName, specDesc: combinedName, purchasePrice: pricedSpecs[psi].price };
            var freeImageEvidence = freeSpecs[fsi].imageEvidence;
            var pricedImageEvidence = pricedSpecs[psi].imageEvidence;
            var combinedImages = {};
            if (freeImageEvidence.image) combinedImages[freeImageEvidence.image] = true;
            if (pricedImageEvidence.image) combinedImages[pricedImageEvidence.image] = true;
            var combinedUrls = Object.keys(combinedImages);
            if (!freeImageEvidence.invalid && !pricedImageEvidence.invalid && combinedUrls.length === 1) combinedSku._skuImage = combinedUrls[0];
            data.skuList.push(combinedSku);
          }
        }
      } else if (pricedSpecs.length > 0) {
        for (var psi2 = 0; psi2 < pricedSpecs.length; psi2++) {
          var pricedSku = { name: pricedSpecs[psi2].name, specDesc: pricedSpecs[psi2].name, purchasePrice: pricedSpecs[psi2].price };
          var pricedImage = pricedSpecs[psi2].imageEvidence.image;
          if (pricedImage) pricedSku._skuImage = pricedImage;
          data.skuList.push(pricedSku);
        }
      } else if (freeSpecs.length > 0) {
        var domPrice = 0;
        var priceEls = document.querySelectorAll('.price-info, .price-current, .sale-price, .od-price-container .price-info');
        for (var pi = 0; pi < priceEls.length; pi++) {
          var pt = (priceEls[pi].textContent || '').replace(/[^0-9.]/g, '');
          var pv = parseFloat(pt);
          if (!isNaN(pv) && pv > 0) { domPrice = pv; break; }
        }
        for (var fsi2 = 0; fsi2 < freeSpecs.length; fsi2++) {
          var freeSku = { name: freeSpecs[fsi2].name, specDesc: freeSpecs[fsi2].name, purchasePrice: domPrice };
          var freeImage = freeSpecs[fsi2].imageEvidence.image;
          if (freeImage) freeSku._skuImage = freeImage;
          data.skuList.push(freeSku);
        }
      }
      logSkuImageDiagnostic('skuBtns', data.skuList.length, buttonImageDiagnostic);
    }

    if (data.skuList.length === 0) {
      var priceSel = ['.mod-detail-price .price-text', '.offer-price .value',
                      '.price-current', '.sale-price', '.price .price-text',
                      '#J_Price', '.mod-detail-price .detail-price-num', '.offer-price',
                      '.price-info', '.od-price-container .price-info', '[class*="price"]'];
      var pText = '';
      for (var ps = 0; ps < priceSel.length; ps++) {
        var pEl = document.querySelector(priceSel[ps]);
        if (pEl) { pText = pEl.textContent.trim(); if (pText) break; }
      }
      var pVal = parseFloat(pText.replace(/[^0-9.]/g, ''));
      data.skuList.push({ name: '默认', specDesc: '默认规格', purchasePrice: isNaN(pVal) ? 0 : pVal });
    }

    enrichPackagingFromDom(data);

    // Description
    var descTables = ['.mod-detail-attributes', '.detail-attributes', '[class*="attributes"] table',
                      '.attributes-table', '#attributes', '[class*="params"]', '[class*="specs"]',
                      '.module-od-attributes', '.product-attributes', '.detail-params',
                      '.mod-detail-params', '[class*="detail-att"]', '[class*="product-att"]',
                      '.od-attributes', '.offer-attributes', '[class*="property"]'];
    var parts3 = [];
    for (var dt2 = 0; dt2 < descTables.length; dt2++) {
      var table = document.querySelector(descTables[dt2]);
      if (!table) continue;
      var rows = table.querySelectorAll('tr, .attr-item, li');
      for (var dr = 0; dr < rows.length; dr++) {
        var label = rows[dr].querySelector('th, .attr-name, .label, dt, .field-name');
        var value = rows[dr].querySelector('td, .attr-value, .value, dd, .field-value');
        if (label && value) {
          parts3.push((label.textContent || '').trim() + ': ' + (value.textContent || '').trim());
        }
      }
      if (parts3.length > 0) break;
    }
    if (parts3.length === 0) {
      var fieldNames = document.querySelectorAll('.field-name, .prop-name, [class*="field-name"]');
      for (var fn = 0; fn < fieldNames.length; fn++) {
        var fnEl = fieldNames[fn];
        var fvEl = fnEl.nextElementSibling;
        if (!fvEl) fvEl = fnEl.parentElement && fnEl.parentElement.querySelector('.field-value, .prop-value');
        if (fvEl) {
          parts3.push((fnEl.textContent || '').trim() + ': ' + (fvEl.textContent || '').trim());
        }
      }
    }
    if (parts3.length === 0 && !data.description) {
      var descContainers = document.querySelectorAll(
        '.mod-detail-description, .detail-description, .description-content, ' +
        '#J_Detail, .mod-detail-detail, [class*="desc-content"], ' +
        '[class*="detail-content"], .offer-desc, .product-desc, ' +
        '[data-module="description"], [class*="od-product-desc"]'
      );
      for (var dci = 0; dci < descContainers.length; dci++) {
        var dcEl = descContainers[dci];
        var dcText = (dcEl.textContent || '').trim();
        if (dcText.length > 20) {
          data.description = dcText.substring(0, 3000);
          break;
        }
      }
    }
    if (parts3.length > 0) data.description = parts3.join('\n');

    return data;
  }

  // ── Parse window.context.result.data (new 2026 template) ──
  function parseContextResultData(windowCtx) {
    if (!structuredOfferMatches(windowCtx, offerId)) return null;
    var rd = windowCtx.result && windowCtx.result.data;
    if (!rd) return null;
    var result = { productName: '', images: [], skuList: [], description: '', weight_g: 0, packageSize: '' };

    try {
      var ppi = rd.productPackInfo;
      if (ppi && ppi.fields) {
        var uw = ppi.fields.unitWeight;
        if (uw !== undefined && uw !== null) {
          var uwNum = parseFloat(String(uw).replace(/[^0-9.]/g, ''));
          if (!isNaN(uwNum) && uwNum > 0) {
            result.weight_g = Math.round(uwNum * 1000);
            console.log('[1688Collector] weight from productPackInfo.unitWeight: ' + uwNum + 'kg -> ' + result.weight_g + 'g');
          }
        }
        if (ppi.fields.packageSize || ppi.fields.unitSize) {
          result.packageSize = String(ppi.fields.packageSize || ppi.fields.unitSize || '').trim();
        }
        var dims = ppi.fields.dimensions || ppi.fields.packageDimensions;
        if (dims && typeof dims === 'object') {
          result.packageSize = [dims.length || dims.l, dims.width || dims.w, dims.height || dims.h]
            .filter(Boolean).join('x');
        }
      }
    } catch(e) {}

    try {
      var descModule = rd.description;
      if (descModule && descModule.fields) {
        var df = descModule.fields;
        if (df.htmlContent || df.html || df.content) {
          result._descHtml = df.htmlContent || df.html || df.content;
        }
        if (df.text || df.detailText || df.summary) {
          var txt = df.text || df.detailText || df.summary;
          if (!result.description) result.description = String(txt);
        }
        if (df.images && Array.isArray(df.images)) {
          for (var i = 0; i < df.images.length; i++) {
            var imgUrl = typeof df.images[i] === 'string' ? df.images[i] : df.images[i].url || df.images[i].src || '';
            if (imgUrl && imgUrl.startsWith('http') && isValidImage(imgUrl)) {
              result.images.push(toAbsolute(imgUrl));
            }
          }
        }
      }
    } catch(e) {}

    try {
      var gl = windowCtx.result && windowCtx.result.global;
      if (gl && gl.globalData) {
        var gd = gl.globalData;
        if (gd.tempModel && gd.tempModel.offerDetail) {
          var od = gd.tempModel.offerDetail;
          result.productName = result.productName || od.subject || od.title || '';
          if (od.images && Array.isArray(od.images) && result.images.length === 0) {
            for (var j = 0; j < od.images.length; j++) {
              var oi = typeof od.images[j] === 'string' ? od.images[j] : od.images[j].url || '';
              if (oi && oi.startsWith('http') && isValidImage(oi)) result.images.push(toAbsolute(oi));
            }
          }
        }
      }
    } catch(e) {}

    try {
      var mod = windowCtx.module;
      if (mod) {
        for (var mk in mod) {
          if (!mod.hasOwnProperty(mk) || typeof mod[mk] !== 'object') continue;
          var comp = mod[mk];
          if (comp.offerDetail && !result.productName) {
            result.productName = comp.offerDetail.subject || comp.offerDetail.title || '';
          }
          if (comp.fields && comp.fields.offerImgList && result.images.length === 0) {
            for (var k = 0; k < comp.fields.offerImgList.length; k++) {
              var u = String(comp.fields.offerImgList[k]);
              if (u && u.startsWith('http') && isValidImage(u)) result.images.push(toAbsolute(u));
            }
          }
        }
      }
    } catch(e) {}

    if (!result.productName && !result.weight_g && !result.description && !result._descHtml) return null;
    return result;
  }

  // ── Parse window.context (old template) ──
  function parseWindowContext(ctx) {
    if (!ctx) return null;
    if (!structuredOfferMatches(ctx, offerId)) return null;
    var result = { productName: '', images: [], skuList: [], description: '', weight_g: 0, packageSize: '' };
    try {
      var od = ctx.global && ctx.global.offerDetail;
      if (od) {
        result.productName = (od.subject || od.title || '').trim();
        try {
          var rawImages = od.images || od.imageList || [];
          if (rawImages && rawImages.length) {
            for (var imgI = 0; imgI < rawImages.length; imgI++) {
              var imgSrc = '';
              if (typeof rawImages[imgI] === 'string') {
                imgSrc = rawImages[imgI];
              } else if (rawImages[imgI] && typeof rawImages[imgI] === 'object') {
                imgSrc = rawImages[imgI].url || rawImages[imgI].src || rawImages[imgI].original || '';
              }
              if (imgSrc && imgSrc.startsWith('http') && isValidImage(imgSrc)) {
                result.images.push(toAbsolute(imgSrc));
              }
            }
          }
        } catch(e) {}
        var parts = [];
        var keys = ['material','brand','placeOfOrigin','style','function','color','size','weight',
                    'packageSize','model','productionDate','usage'];
        var labels = { material:'材质', brand:'品牌', placeOfOrigin:'产地', style:'风格', function:'功能',
                      color:'颜色', size:'尺寸', weight:'重量', packageSize:'包装尺寸',
                      model:'型号', productionDate:'上市时间', usage:'适用场景' };
        for (var dk = 0; dk < keys.length; dk++) {
          var k = keys[dk];
          var v = od[k];
          if (v !== undefined && v !== null && String(v).trim()) {
            parts.push((labels[k] || k) + ': ' + String(v).trim());
          }
        }
        if (parts.length > 0) result.description = parts.join('\n');
      }
      try {
        var ppi = ctx.productPackInfo && ctx.productPackInfo.fields &&
                  ctx.productPackInfo.fields.pieceWeightScale &&
                  ctx.productPackInfo.fields.pieceWeightScale.pieceWeightScaleInfo;
        if (ppi && ppi.weight) {
          result.weight_g = parseFloat(ppi.weight) || 0;
        }
      } catch(e) {}
      if (!result.weight_g && od) {
        var w = od.weight || od.packageWeight;
        if (w !== undefined && w !== null) {
          var wNum = parseFloat(String(w).replace(/[^0-9.]/g, ''));
          if (!isNaN(wNum) && wNum > 0) result.weight_g = wNum;
        }
      }
      if (od && od.packageSize) {
        result.packageSize = String(od.packageSize).trim();
      }
      try {
        if (ctx.skuModel) console.log('[1688Collector] skuModel keys:', Object.keys(ctx.skuModel));
        var skuMap = null;
        try { skuMap = ctx.skuModel && ctx.skuModel.skuMapOriginal; } catch(e) {}
        if (!skuMap || !skuMap.length) try { skuMap = ctx.skuModel && ctx.skuModel.skuMap; } catch(e) {}
        if (!skuMap || !skuMap.length) try {
          var sim = ctx.skuModel && ctx.skuModel.skuInfoMap;
          if (sim) { skuMap = []; for (var simK in sim) { if (sim.hasOwnProperty(simK)) skuMap.push(sim[simK]); } }
        } catch(e) {}
        if (!skuMap || !skuMap.length) try {
          var pm = ctx.skuModel && ctx.skuModel.priceMap;
          if (pm) { skuMap = []; for (var pmK in pm) { if (pm.hasOwnProperty(pmK)) { var entry = pm[pmK]; entry._skuId = pmK; skuMap.push(entry); } } }
        } catch(e) {}
        if (!skuMap || !skuMap.length) try {
          var sp = ctx.skuModel && ctx.skuModel.skuProps;
          if (sp && sp.length) { skuMap = sp; }
        } catch(e) {}

        if (skuMap && skuMap.length > 0) {
          for (var si = 0; si < skuMap.length; si++) {
            var skuEntry = skuMap[si];
            if (!skuEntry || typeof skuEntry !== 'object') continue;
            var name = (skuEntry.skuName || skuEntry.name || skuEntry.specId || skuEntry._skuId || 'SKU-' + (si + 1)).trim();
            var skuPrice = parseFloat(
              String(skuEntry.price || skuEntry.discountPrice || skuEntry.salePrice || '0').replace(/[^0-9.]/g, '')
            );
            result.skuList.push({
              name: name,
              specDesc: name,
              purchasePrice: skuPrice || 0,
              stock: skuEntry.quantity || skuEntry.canBookCount || skuEntry.stock || 0,
            });
          }
        } else {
          console.log('[1688Collector] skuMap not found via any path, skuModel:', ctx.skuModel ? 'present' : 'absent');
        }
      } catch(e) {}
    } catch(e) {}
    if (!result.productName && !result.skuList.length) return null;
    return result;
  }

  // ── tryWindowContext: Main data extraction hub ──
  function tryWindowContext() {
    var logisticInfo = null;
    try {
      if (window.globalData && window.globalData.trade && window.globalData.trade.logisticInfo) {
        logisticInfo = window.globalData.trade.logisticInfo;
        if (logisticInfo) console.log('[1688Collector] globalData.trade.logisticInfo found');
      }
    } catch(e) {}

    try {
      var result = null;

      // v0.5.2: Detect template first, then extract accordingly
      var template = detectTemplate();

      // TIER 0b (HIGHEST): window.context.result.global.globalData.model
      if (!result && window.context && (template === 'modern_nySku' || template === 'modern_skuModel' || template === 'modern_basic')) {
        result = parseGlobalDataModel(window.context);
        if (result) {
          console.log('[1688Collector] Tier 0b (' + template + '): ' + result.productName.substring(0,30) +
            ' (' + result.skuList.length + ' SKU, ' + result.images.length + ' imgs)');
          // v0.5.2: Patch images from all available sources
          if (result.images.length === 0) {
            patchImages(result);
          }
          // v0.5.2: For modern_skuModel / modern_basic, try DOM SKU fallback
          if (result.skuList.length === 0 && (template === 'modern_skuModel' || template === 'modern_basic')) {
            var domSkus = extractDom().skuList;
            if (domSkus.length > 0) {
              result.skuList = domSkus;
              console.log('[1688Collector] SKU from DOM fallback: ' + domSkus.length + ' items');
            }
          }
        }
      }

      // NEW PATH (2026 template): window.context.result.data.*
      if (!result && window.context) {
        var rd = window.context.result && window.context.result.data;
        if (rd && (rd.productPackInfo || rd.description || rd.screen)) {
          console.log('[1688Collector] new template: window.context.result.data detected, keys=' +
            Object.keys(rd).slice(0, 8).join(','));
          result = parseContextResultData(window.context);
        }
      }

      // OLD PATHS
      if (!result && window.__NUXT__) {
        console.log('[1688Collector] window.__NUXT__ found');
        result = parseWindowContext(window.__NUXT__);
      }
      if (!result && window.__INITIAL_STATE__) {
        console.log('[1688Collector] window.__INITIAL_STATE__ found');
        result = parseWindowContext(window.__INITIAL_STATE__);
      }
      if (!result && window.context) {
        console.log('[1688Collector] window.context found (old template)');
        result = parseWindowContext(window.context);
      }

      // Try extracting from <script> tags (SSR pages)
      if (!result) {
        var scripts = document.querySelectorAll('script:not([src])');
        for (var si = 0; si < scripts.length; si++) {
          var text = scripts[si].textContent || '';
          var match = text.match(/window\.context\s*=\s*\{/);
          if (match) {
            var start = match.index + 'window.context = '.length;
            try {
              var jsonStr = text.substring(start);
              var depth = 0, end = -1;
              for (var ci = 0; ci < jsonStr.length; ci++) {
                if (jsonStr[ci] === '{') depth++;
                else if (jsonStr[ci] === '}') { depth--; if (depth === 0) { end = ci + 1; break; } }
              }
              if (end > 0) {
                var ctx = JSON.parse(jsonStr.substring(0, end));
                console.log('[1688Collector] window.context extracted from script tag');
                result = parseWindowContext(ctx);
                break;
              }
            } catch(e) {}
          }
          var nordicIdx = text.indexOf('#__NORDIC_RENDERING_CTX__');
          if (nordicIdx !== -1) {
            try {
              var ctxStart = text.indexOf('_n.ctx.r=', nordicIdx);
              if (ctxStart > 0) {
                var ctxJson = text.substring(ctxStart + '_n.ctx.r='.length);
                var depth2 = 0, end2 = -1;
                for (var cj = 0; cj < ctxJson.length; cj++) {
                  if (ctxJson[cj] === '{') depth2++;
                  else if (ctxJson[cj] === '}') { depth2--; if (depth2 === 0) { end2 = cj + 1; break; } }
                }
                if (end2 > 0) {
                  var nordicCtx = JSON.parse(ctxJson.substring(0, end2));
                  console.log('[1688Collector] __NORDIC_RENDERING_CTX__ extracted');
                  result = parseWindowContext(nordicCtx);
                  break;
                }
              }
            } catch(e) {}
          }
          var nuxtMatch = text.match(/window\.__NUXT__\s*=\s*(\{)/);
          if (!nuxtMatch) nuxtMatch = text.match(/window\.__INITIAL_STATE__\s*=\s*(\{)/);
          if (nuxtMatch) {
            try {
              var nuxtStart = nuxtMatch.index + nuxtMatch[0].length - 1;
              var nuxtJson = text.substring(nuxtStart);
              var nd = 0, ne = -1;
              for (var nj = 0; nj < nuxtJson.length; nj++) {
                if (nuxtJson[nj] === '{') nd++;
                else if (nuxtJson[nj] === '}') { nd--; if (nd === 0) { ne = nj + 1; break; } }
              }
              if (ne > 0 && ne < 500000) {
                var nuxtData = JSON.parse(nuxtJson.substring(0, ne));
                console.log('[1688Collector] Nuxt/Vue SSR data extracted from script tag');
                if (nuxtData) result = parseWindowContext(nuxtData);
                if (result) break;
              }
            } catch(e) {}
          }
        }
      }

      if (result && logisticInfo) {
        if (logisticInfo.unitSize && !result.packageSize) {
          result.packageSize = String(logisticInfo.unitSize).trim();
        }
        if (logisticInfo.unitWeight && (!result.weight_g || result.weight_g === 0)) {
          var uwNum = parseFloat(String(logisticInfo.unitWeight).replace(/[^0-9.]/g, ''));
          if (!isNaN(uwNum) && uwNum > 0) {
            // unitWeight may be in kg (e.g. 2) or g (e.g. 2000); normalize to g
            result.weight_g = uwNum < 100 ? Math.round(uwNum * 1000) : uwNum;
          }
        }
      }
      return result;
    } catch(e) {}
    return null;
  }

  // ── finalizeWithDesc: Add detail HTML + format result ──
  // v0.5.7: tmall CDN → alibaba API → nodeMap (3-level fallback chain)
  function finalizeWithDesc(baseData, callback) {
    // Primary: tmall CDN desc URL from modern template model
    if (baseData.detailUrl && baseData.detailUrl.indexOf('itemcdn.tmall.com') !== -1) {
      resolveItemCdnReference(baseData.detailUrl, function(descHtml) {
        if (descHtml) {
          baseData.detailHtml = descHtml;
          baseData.detailImages = extractImagesFromHtml(descHtml);
          baseData.descSource = 'tmall-cdn';
          console.log('[1688Collector] desc detail from tmall CDN (' + baseData.detailImages.length + ' imgs)');
        }
        // If tmall CDN failed, try alibaba API before nodeMap
        if (!baseData.detailHtml) {
          fetchDescHtml(offerId, function(descHtml2) {
            if (descHtml2) {
              baseData.detailHtml = descHtml2;
              baseData.detailImages = extractImagesFromHtml(descHtml2);
              baseData.descSource = 'alibaba-api';
              console.log('[1688Collector] desc detail from alibaba API (tmall fallback, ' + baseData.detailImages.length + ' imgs)');
            }
            doneWithDesc();
          });
        } else {
          doneWithDesc();
        }
      });
    } else {
      // Fallback: alibaba.com desc API (old template)
      fetchDescHtml(offerId, function(descHtml) {
        if (descHtml) {
          baseData.detailHtml = descHtml;
          baseData.detailImages = extractImagesFromHtml(descHtml);
          baseData.descSource = 'alibaba-api';
          console.log('[1688Collector] desc detail from alibaba API (' + baseData.detailImages.length + ' imgs)');
        }
        doneWithDesc();
      });
    }

    function doneWithDesc() {
      if (!baseData.detailHtml && _mainWorldNodeMapDesc && _mainWorldNodeMapDesc.length) {
        baseData.detailHtml = buildDescFromNodeMap(_mainWorldNodeMapDesc);
        baseData.detailImages = extractImagesFromHtml(baseData.detailHtml);
        baseData.descSource = 'nodeMap';
        console.log('[1688Collector] desc detail from nodeMap fallback (' + baseData.detailImages.length + ' imgs)');
      }
      finishWithDetailImages(baseData, callback);
    }
  }

  function finalizeWithoutDesc(baseData, callback) {
    if (baseData.detailUrl && baseData.detailUrl.indexOf('itemcdn.tmall.com') !== -1) {
      resolveItemCdnReference(baseData.detailUrl, function(descHtml) {
        if (descHtml) {
          baseData.detailHtml = descHtml;
          baseData.detailImages = extractImagesFromHtml(descHtml);
          baseData.descSource = 'tmall-cdn';
          console.log('[1688Collector] desc detail from tmall CDN (noDesc path, ' + baseData.detailImages.length + ' imgs)');
        }
        doneNoDesc();
      });
      return;
    }
    doneNoDesc();

    function doneNoDesc() {
      if (!baseData.detailHtml && _mainWorldNodeMapDesc && _mainWorldNodeMapDesc.length) {
        baseData.detailHtml = buildDescFromNodeMap(_mainWorldNodeMapDesc);
        baseData.detailImages = extractImagesFromHtml(baseData.detailHtml);
        baseData.descSource = 'nodeMap';
        console.log('[1688Collector] desc detail from nodeMap (' + baseData.detailImages.length + ' imgs)');
      }
      preferPreciseDomDetailImages(baseData);
      if (!baseData.detailHtml) {
        fetchDescHtml(offerId, function(descHtml) {
          if (descHtml) {
            baseData.detailHtml = descHtml;
            baseData.detailImages = extractImagesFromHtml(descHtml);
            baseData.descSource = 'alibaba-api';
          }
          finishWithDetailImages(baseData, callback);
        });
      } else {
        finishWithDetailImages(baseData, callback);
      }
    }
  }

  function fillStructuredGapsFromDom(result) {
    if (!result) return result;
    var needsDom = !result.productName || !Array.isArray(result.images) || result.images.length === 0 ||
      !Array.isArray(result.skuList) || result.skuList.length === 0 || (!result.description && !result._descHtml);
    if (!needsDom) return result;
    var domData = extractDom();
    if (!result.productName) result.productName = domData.productName;
    if (!Array.isArray(result.images) || result.images.length === 0) result.images = domData.images;
    if (!Array.isArray(result.skuList) || result.skuList.length === 0) result.skuList = domData.skuList;
    if (!result.description && !result._descHtml) result.description = domData.description;
    return result;
  }

  function usableStructuredResult(result) {
    return !!result && (!!result.productName || (result.images && result.images.length > 0) || (result.skuList && result.skuList.length > 0));
  }

  // ── Main extraction ──
  function extractProductData(callback) {
    fetchReadyMainWorld(function(mainData, mainWorldFailure) {
      if (needsUserVerification()) { callback(null); return; }
      var authoritativeGypFallback = false;
      if (mainWorldFailure && mainWorldFailure.errorCode === 'MAIN_WORLD_DATA_UNAVAILABLE') {
        authoritativeGypFallback = exactGypTableSkus().length > 0;
      }
      if (mainWorldFailure && mainWorldFailure.errorCode !== 'MAIN_WORLD_DATA_UNAVAILABLE') { callback(null, mainWorldFailure); return; }

      var route = detectMainWorldRoute(mainData);
      var selected = null;
      var modelParsed = null;
      var legacyParsed = null;
      var componentsParsed = null;

      if (mainData && (route === 'modern-model' || route === 'modern-tier-table')) {
        modelParsed = parseGlobalDataModel(mainData);
        legacyParsed = parseInitData(mainData);
        if (modelParsed && legacyParsed) mergeExplicitSkuFacts(modelParsed, legacyParsed);
        selected = modelParsed;
      } else if (mainData && route === 'legacy-init') {
        legacyParsed = parseInitData(mainData);
        modelParsed = parseGlobalDataModel(mainData);
        if (legacyParsed && modelParsed) mergeExplicitSkuFacts(legacyParsed, modelParsed);
        selected = legacyParsed;
      } else if (mainData && route === 'modern-components') {
        componentsParsed = parseContextResultData(mainData);
        selected = componentsParsed;
      }

      // A selected parser may reject stale/mismatched provenance. Keep the
      // fallback order explicit and never use a completeness score as routing.
      if (!usableStructuredResult(selected) && mainData) {
        if (!modelParsed) modelParsed = parseGlobalDataModel(mainData);
        if (!legacyParsed) legacyParsed = parseInitData(mainData);
        if (!componentsParsed) componentsParsed = parseContextResultData(mainData);
        if (usableStructuredResult(modelParsed)) { selected = modelParsed; route = 'modern-model-fallback'; }
        else if (usableStructuredResult(legacyParsed)) { selected = legacyParsed; route = 'legacy-init-fallback'; }
        else if (usableStructuredResult(componentsParsed)) { selected = componentsParsed; route = 'modern-components-fallback'; }
      }

      if (usableStructuredResult(selected)) {
        fillStructuredGapsFromDom(selected);
        applyMainWorldTierPrice(selected, mainData);
        enrichPackagingFromMainWorld(selected, mainData);
        enrichPackagingFromDom(selected);
        enrichSkuImagesFromMainWorld(selected, mainData);
        enrichStructuredSkuImagesFromColorButtons(selected);
        var selectedModel = mainData && mainData.result && mainData.result.global &&
          mainData.result.global.globalData && mainData.result.global.globalData.model;
        if (selectedModel && selectedModel.offerDetail) {
          selected._postedDataV3Evidence = exactPostedDataV3Evidence(
            selected, selectedModel.offerDetail, selectedModel.tradeModel,
          );
        }
        console.log('[1688Collector] Route ' + route + ': ' + String(selected.productName || '(from DOM)').substring(0,40) +
          ' (' + selected.skuList.length + ' SKU, ' + selected.images.length + ' imgs)');
        finalizeWithDesc(selected, callback);
        return;
      }

      if (!authoritativeGypFallback && (route === 'modern-model' || route === 'modern-tier-table' || route === 'modern-model-fallback' ||
          !!document.querySelector('.expand-view-item.v-flex, .gyp-pro-table-title, .od-pc-offer-main-image, [class*="od-pc-offer"]'))) {
        callback(null, { status: 'failed', errorCode: 'STRUCTURED_SKU_REQUIRED', error: 'modern 1688 page did not produce an authoritative structured SKU list' });
        return;
      }

      console.log('[1688Collector] Route dom-fallback');
      if (!domHasCurrentOfferEvidence()) { callback(null); return; }
      var domResult = extractDom();
      enrichPackagingFromMainWorld(domResult, mainData);
      enrichStructuredSkuImagesFromColorButtons(domResult);
      finalizeWithoutDesc(domResult, callback);
    });
  }

  function formatResult(data) {
    var seen = {};
    data.images = (data.images || []).filter(function(u) {
      if (isGifImage(u)) return false;
      var c = u.split('?')[0]
        .replace(/\.jpg_\.\w+$/i, '.jpg')
        .replace(/\.jpeg_\.\w+$/i, '.jpeg')
        .replace(/\.png_\.\w+$/i, '.png');
      if (seen[c]) return false; seen[c] = true; return true;
    }).slice(0, 30);
    (data.skuList || []).forEach(function (sku) {
      if (sku && sku._skuImage && isGifImage(sku._skuImage)) delete sku._skuImage;
    });
    var detailSeen = {};
    data.detailImages = (data.detailImages || []).map(canonicalDetailImageUrl).filter(function(c) {
      if (!c || detailSeen[c]) return false; detailSeen[c] = true; return true;
    }).slice(0, 30);
    data.description = (data.description || '').trim();
    var category = {
      categoryId: data.categoryId || '',
      categoryName: data.categoryName || '',
      categoryPath: data.categoryPath || data.categoryName || '',
    };
    if (!category.categoryName && !category.categoryPath) {
      category = extractDomCategory();
    }
    var formatted = {
      productName: data.productName || '',
      description: data.description || '',
      images: data.images || [],
      skuList: data.skuList || [],
      sourceUrl: canonicalDetailUrl(),
      timestamp: new Date().toISOString(),
      weight_g: data.weight_g || 0,
      packageSize: data.packageSize || '',
      packageDimensions: parsePackageSize(data.packageSize) || undefined,
      detailHtml: stripGifImagesFromHtml(data.detailHtml || data._descHtml || ''),
      detailImages: data.detailImages || [],
      descSource: data.descSource || 'none',
      sourceCategory: category,
    };
    if (data._postedDataV3Evidence) {
      formatted.postedDataVersion = 'postedData-v3';
      formatted.variantContractVersion = 2;
      formatted.variantAxes = data._postedDataV3Evidence.axes;
      formatted.skuList = data._postedDataV3Evidence.skus;
      formatted.visualGroups = data._postedDataV3Evidence.groups;
      delete formatted.timestamp;
    }
    return formatted;
  }

  function firstValue(values) {
    for (var i = 0; i < values.length; i++) {
      var value = values[i];
      if (value !== undefined && value !== null && String(value).trim()) return value;
    }
    return '';
  }

  function buildCategoryPath(offerDetail) {
    var candidates = [
      offerDetail.categoryPath,
      offerDetail.categoryNamePath,
      offerDetail.leafCategoryPath,
      offerDetail.fullCategoryPath,
      offerDetail.rootCategoryNamePath,
      offerDetail.parentCategoryNamePath,
      offerDetail.breadcrumb,
      offerDetail.breadcrumbs,
      offerDetail.categoryList,
      offerDetail.categories,
      offerDetail.cats,
      offerDetail.catList,
    ];

    for (var i = 0; i < candidates.length; i++) {
      var path = normalizeCategoryPath(candidates[i]);
      if (path) return path;
    }

    return offerDetail.leafCategoryName || '';
  }

  function extractDomCategory() {
    var result = { categoryId: '', categoryName: '', categoryPath: '' };
    var segments = [];
    var selectors = [
      '.breadcrumb',
      '.breadcrumbs',
      '.bread-crumb',
      '.breadcrumb-container',
      '[class*="breadcrumb"]',
      '[class*="bread-crumb"]',
      '[class*="crumb"]',
      '[data-testid*="breadcrumb"]',
    ];

    for (var si = 0; si < selectors.length; si++) {
      var root = document.querySelector(selectors[si]);
      if (!root) continue;
      var links = root.querySelectorAll('a, span, li');
      var parts = [];
      for (var li = 0; li < links.length; li++) {
        var text = cleanCategorySegment(links[li].textContent || '');
        if (text) parts.push(text);
        if (!result.categoryId) {
          var href = links[li].getAttribute && (links[li].getAttribute('href') || '');
          result.categoryId = extractCategoryIdFromUrl(href);
        }
      }
      if (parts.length === 0) {
        parts = splitCategoryText(root.textContent || '');
      }
      if (parts.length > segments.length) segments = parts;
    }

    if (segments.length === 0) {
      var metaSelectors = [
        'meta[property="og:category"]',
        'meta[name="category"]',
        'meta[name="keywords"]',
      ];
      for (var mi = 0; mi < metaSelectors.length; mi++) {
        var meta = document.querySelector(metaSelectors[mi]);
        var content = meta && meta.getAttribute('content');
        var metaParts = splitCategoryText(content || '');
        if (metaParts.length > segments.length) segments = metaParts;
      }
    }

    if (segments.length === 0) {
      var scripts = document.querySelectorAll('script[type="application/ld+json"]');
      for (var ji = 0; ji < scripts.length; ji++) {
        try {
          var parsed = JSON.parse(scripts[ji].textContent || '{}');
          var jsonParts = extractJsonLdBreadcrumb(parsed);
          if (jsonParts.length > segments.length) segments = jsonParts;
        } catch(e) {}
      }
    }

    if (segments.length > 0) {
      result.categoryPath = segments.join('/');
      result.categoryName = segments[segments.length - 1] || '';
    }
    return result;
  }

  function splitCategoryText(value) {
    return String(value || '')
      .replace(/\s+/g, ' ')
      .split(/>|›|»|\/|\\|，|,|、/)
      .map(cleanCategorySegment)
      .filter(Boolean);
  }

  function cleanCategorySegment(value) {
    var text = String(value || '').replace(/\s+/g, ' ').trim();
    if (!text) return '';
    if (/^(首页|全部类目|所有类目|阿里巴巴|1688|商品详情|供应商|旺铺)$/i.test(text)) return '';
    if (text.length > 40) return '';
    return text;
  }

  function extractCategoryIdFromUrl(value) {
    var url = String(value || '');
    var match = url.match(/[?&](?:categoryId|catId|catid|cid|cat)=(\d+)/i) ||
      url.match(/\/(?:offerlist|category)\/(\d+)/i);
    return match ? match[1] : '';
  }

  function extractJsonLdBreadcrumb(value) {
    var nodes = Array.isArray(value) ? value : [value];
    for (var i = 0; i < nodes.length; i++) {
      var node = nodes[i] || {};
      if (node['@type'] === 'BreadcrumbList' && Array.isArray(node.itemListElement)) {
        return node.itemListElement
          .map(function(item) {
            var raw = item && (item.name || (item.item && item.item.name));
            return cleanCategorySegment(raw || '');
          })
          .filter(Boolean);
      }
    }
    return [];
  }

  function normalizeCategoryPath(value) {
    if (!value) return '';
    if (typeof value === 'string') return value.trim();
    if (Array.isArray(value)) {
      return value.map(function(item) {
        if (!item) return '';
        if (typeof item === 'string') return item.trim();
        return String(item.name || item.categoryName || item.title || item.text || '').trim();
      }).filter(Boolean).join('/');
    }
    if (typeof value === 'object') {
      return String(value.name || value.categoryName || value.title || value.text || '').trim();
    }
    return '';
  }

  function exactCurrentOfferId() {
    var parsed;
    try { parsed = new URL(window.location.href); } catch(e) { return ''; }
    if (parsed.protocol !== 'https:' || parsed.hostname !== 'detail.1688.com' || parsed.username || parsed.password || parsed.port) return '';
    var match = parsed.pathname.match(/^\/offer\/([1-9]\d{5,19})\.html$/);
    return match ? match[1] : '';
  }

  function canonicalDetailUrl() {
    var parsed;
    try { parsed = new URL(window.location.href); } catch(e) { return ''; }
    if (parsed.protocol !== 'https:' || parsed.hostname !== 'detail.1688.com' || parsed.username || parsed.password || parsed.port) return '';
    if (!/^\/offer\/[1-9]\d{5,19}\.html$/.test(parsed.pathname)) return '';
    return parsed.origin + parsed.pathname;
  }

  function domHasCurrentOfferEvidence() {
    var expected = canonicalDetailUrl(); var currentOfferId = exactCurrentOfferId();
    if (!expected || !currentOfferId) return false;
    var canonical = document.querySelector('link[rel="canonical"]');
    var openGraph = document.querySelector('meta[property="og:url"]');
    var offerNode = document.querySelector('[data-offer-id]');
    var candidates = [canonical && canonical.getAttribute('href'), openGraph && openGraph.getAttribute('content'), offerNode && offerNode.getAttribute('data-offer-id')];
    for (var i = 0; i < candidates.length; i++) {
      var value = String(candidates[i] || '');
      if (value === currentOfferId) return true;
      try { var parsed = new URL(value, expected); if (parsed.origin + parsed.pathname === expected) return true; } catch(e) {}
    }
    return false;
  }

  function needsUserVerification() {
    var title = String(document.title || '');
    if (/验证码|安全验证|登录|captcha|verify|sign\s*in/i.test(title)) return true;
    var selectors = [
      'iframe[src*="captcha"]', '[class*="captcha"]', '[id*="captcha"]',
      '[class*="verify"]', '[id*="verify"]', '.login-box', '#login-form',
    ];
    for (var i = 0; i < selectors.length; i++) {
      if (document.querySelector(selectors[i])) return true;
    }
    return false;
  }

  function validCollectionTaskMessage(request) {
    if (!request || Object.prototype.toString.call(request) !== '[object Object]') return false;
    if (Object.keys(request).sort().join(',') !== 'action,offerId,pageNonce,runtimeVersion,taskId,version') return false;
    return request.action === 'collect1688Task' && request.version === 1 && request.runtimeVersion === COLLECTOR_RUNTIME_VERSION &&
      typeof request.taskId === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(request.taskId) &&
      typeof request.pageNonce === 'string' && /^[0-9a-f]{64}$/.test(request.pageNonce) && request.pageNonce === currentCollectorPageNonceV1() &&
      typeof request.offerId === 'string' && request.offerId === exactCurrentOfferId();
  }

  // ── Message handler ──
  chrome.runtime.onMessage.addListener(function(request, sender, sendResponse) {
    if (request.action === 'collect1688Task') {
      if (!request || request.runtimeVersion !== COLLECTOR_RUNTIME_VERSION) { sendResponse({ success: false, status: 'refresh_required', error: '插件已更新，请刷新1688详情页后重试', runtimeVersion: COLLECTOR_RUNTIME_VERSION }); return false; }
      if (!validCollectionTaskMessage(request)) { sendResponse({ success: false, error: 'invalid collection task', runtimeVersion: COLLECTOR_RUNTIME_VERSION }); return false; }
      var taskPageNonce = request.pageNonce;
      var taskOfferId = request.offerId;
      if (needsUserVerification()) { sendResponse({ success: false, needsUserVerification: true, pageNonce: taskPageNonce, offerId: taskOfferId, runtimeVersion: COLLECTOR_RUNTIME_VERSION }); return false; }
      href = canonicalDetailUrl();
      offerId = exactCurrentOfferId();
      var taskContext = { taskId: request.taskId, offerId: taskOfferId, pageNonce: taskPageNonce };
      _activeCollectionContext = taskContext;
      extractProductData(function(data, collectionFailure) {
        if (_activeCollectionContext === taskContext) _activeCollectionContext = null;
        if (needsUserVerification()) { sendResponse({ success: false, needsUserVerification: true, pageNonce: taskPageNonce, offerId: taskOfferId, runtimeVersion: COLLECTOR_RUNTIME_VERSION }); return; }
        if (currentCollectorPageNonceV1() !== taskPageNonce || exactCurrentOfferId() !== taskOfferId) {
          sendResponse({ success: false, error: 'stale page generation', pageNonce: taskPageNonce, offerId: taskOfferId, runtimeVersion: COLLECTOR_RUNTIME_VERSION });
          return;
        }
        if (collectionFailure) {
          sendResponse({
            success: false,
            status: collectionFailure.status || 'failed',
            errorCode: collectionFailure.errorCode || 'COLLECTION_FAILED',
            error: String(collectionFailure.error || 'collection failed').slice(0, 500),
            pageNonce: taskPageNonce,
            offerId: taskOfferId,
            runtimeVersion: COLLECTOR_RUNTIME_VERSION,
          });
          return;
        }
        if (!data || typeof data.productName !== 'string' || !data.productName.trim() || !Array.isArray(data.images) || data.images.length === 0 || !Array.isArray(data.skuList) || data.skuList.length === 0) {
          sendResponse({ success: false, error: 'product parser incomplete', pageNonce: taskPageNonce, offerId: taskOfferId, runtimeVersion: COLLECTOR_RUNTIME_VERSION });
          return;
        }
        sendResponse({ success: true, data: data, pageNonce: taskPageNonce, offerId: taskOfferId, runtimeVersion: COLLECTOR_RUNTIME_VERSION });
      });
      return true;
    }
    if (request.action === 'ping') { sendResponse({ online: true, isProductPage: true }); return false; }
    if (false) {
      // Collect ISOLATED world debug first
      var debugInfo = { offerId: offerId, pageUrl: href, timestamp: new Date().toISOString() };
      debugInfo.template = detectTemplate();

      // ISOLATED: window.context structure
      try {
        if (window.context) {
          var ctx = window.context;
          var ctxRes = ctx.result;
          var ctxGlobal = ctxRes && ctxRes.global;
          var ctxGlobalData = ctxGlobal && ctxGlobal.globalData;
          var ctxModel = ctxGlobalData && ctxGlobalData.model;
          debugInfo.windowContext = {
            topKeys: Object.keys(ctx).slice(0, 20),
            resultKeys: ctxRes ? Object.keys(ctxRes).slice(0, 20) : [],
            globalKeys: ctxGlobal ? Object.keys(ctxGlobal).slice(0, 20) : [],
            globalDataKeys: ctxGlobalData ? Object.keys(ctxGlobalData).slice(0, 20) : [],
            modelKeys: ctxModel ? Object.keys(ctxModel).slice(0, 20) : [],
          };
          if (ctxModel) {
            var od = ctxModel.offerDetail;
            debugInfo.model_offerDetail = od ? {
              keys: Object.keys(od).slice(0, 20),
              subject: String(od.subject || '').substring(0, 80),
              hasImages: !!(od.images || od.imageList || od.mainImageList),
              imageKeys: (od.images || od.imageList || od.mainImageList || []).length + ' items',
              featureAttributesCount: (od.featureAttributes || []).length,
              detailUrl: String(od.detailUrl || '').substring(0, 120),
              leafCategoryId: od.leafCategoryId,
            } : '(no offerDetail)';
            var cpm = ctxModel.customizedProcessingModel;
            debugInfo.model_skuModel = cpm ? {
              keys: Object.keys(cpm).slice(0, 15),
              hasNySkuModel: !!(cpm.nySkuModel),
              hasSkuModel: !!(cpm.skuModel),
              nySkuModelKeys: cpm.nySkuModel ? Object.keys(cpm.nySkuModel).slice(0, 10) : [],
              skuModelKeys: cpm.skuModel ? Object.keys(cpm.skuModel).slice(0, 10) : [],
              nySkuInfoMapSize: (cpm.nySkuModel && cpm.nySkuModel.skuInfoMap) ? Object.keys(cpm.nySkuModel.skuInfoMap).length : 0,
            } : '(no customizedProcessingModel)';
            var dd = ctxModel.detailDescription;
            debugInfo.model_detailDescription = dd ? {
              keys: Object.keys(dd).slice(0, 10),
              freightInfoKeys: dd.freightInfo ? Object.keys(dd.freightInfo).slice(0, 10) : [],
              unitWeight: dd.freightInfo ? dd.freightInfo.unitWeight : undefined,
            } : '(no detailDescription)';
          }
        } else {
          debugInfo.windowContext = '(missing)';
        }
      } catch(e) { debugInfo.windowContext = 'error: ' + e.message; }

      // ISOLATED: __INIT_DATA
      try {
        var init = window.__INIT_DATA || window.__detail_data__;
        if (init) {
          var rd = init.result && init.result.data;
          var rg = init.result && init.result.global;
          debugInfo.initData = {
            topKeys: Object.keys(init).slice(0, 15),
            resultInnerKeys: init.result ? Object.keys(init.result).slice(0, 15) : [],
            dataKeys: rd ? Object.keys(rd).slice(0, 30) : [],
            globalKeys: rg ? Object.keys(rg).slice(0, 15) : [],
            hasGallery: !!(rd && rd.gallery),
            galleryKeys: (rd && rd.gallery && rd.gallery.fields) ? Object.keys(rd.gallery.fields).slice(0, 10) : [],
            hasGlobalOfferDetail: !!(rg && rg.offerDetail),
          };
        } else { debugInfo.initData = '(missing)'; }
      } catch(e) { debugInfo.initData = 'error: ' + e.message; }

      // ISOLATED: globalData
      try {
        if (window.globalData) {
          debugInfo.globalData = {
            keys: Object.keys(window.globalData).slice(0, 15),
            tradeKeys: window.globalData.trade ? Object.keys(window.globalData.trade).slice(0, 10) : [],
            logisticInfo: window.globalData.trade && window.globalData.trade.logisticInfo ?
              JSON.stringify(window.globalData.trade.logisticInfo) : '(none)',
          };
        } else { debugInfo.globalData = '(missing)'; }
      } catch(e) { debugInfo.globalData = 'error: ' + e.message; }

      // ISOLATED: DOM overview
      try {
        var allImgs = document.querySelectorAll('img');
        var cdnImgs = document.querySelectorAll('img[src*="alicdn"], img[src*="alibaba"], img[src*="1688"]');
        var skuEls = document.querySelectorAll('[class*="sku"], [class*="variation"], [class*="spec"]');
        var galleryEls = document.querySelectorAll('.mod-detail-gallery, .detail-gallery, [class*="gallery"], [class*="od-pc-offer"]');
        debugInfo.domOverview = {
          title: document.title ? document.title.substring(0, 100) : '',
          totalImgs: allImgs.length,
          cdnImgs: cdnImgs.length,
          skuElements: skuEls.length,
          galleryContainers: galleryEls.length,
        };
      } catch(e) { debugInfo.domOverview = 'error: ' + e.message; }

      debugInfo.nodeMapAvailable = _mainWorldNodeMapDesc ? (_mainWorldNodeMapDesc.length + ' items') : 'no';

      // Now fetch MAIN world data (async)
      fetchFromMainWorld(function(mainData) {
        try {
          if (mainData) {
            var mainKeys = Object.keys(mainData);
            debugInfo.mainWorld = {
              source: 'MAIN world via CustomEvent bridge',
              topKeys: mainKeys.slice(0, 25),
              dataSize: JSON.stringify(mainData).length,
            };
            // If it has result.data (__INIT_DATA pattern)
            if (mainData.result) {
              var mrd = mainData.result.data;
              var mrg = mainData.result.global;
              debugInfo.mainWorld.resultKeys = Object.keys(mainData.result).slice(0, 15);
              debugInfo.mainWorld.dataKeys = mrd ? Object.keys(mrd).slice(0, 30) : [];
              debugInfo.mainWorld.globalKeys = mrg ? Object.keys(mrg).slice(0, 20) : [];
              if (mrd && mrd.gallery && mrd.gallery.fields) {
                debugInfo.mainWorld.galleryOfferImgList = (mrd.gallery.fields.offerImgList || []).length + ' imgs';
              }
            }
            // If it has result.global.globalData.model (window.context pattern)
            if (mainData.result && mainData.result.global && mainData.result.global.globalData && mainData.result.global.globalData.model) {
              var mm = mainData.result.global.globalData.model;
              debugInfo.mainWorld.modelKeys = Object.keys(mm).slice(0, 20);
              if (mm.customizedProcessingModel) {
                var mcpm = mm.customizedProcessingModel;
                debugInfo.mainWorld.skuModelType = mcpm.nySkuModel ? 'nySkuModel' : (mcpm.skuModel ? 'skuModel' : 'none');
              }
            }
          } else {
            debugInfo.mainWorld = '(timeout or unavailable)';
          }
        } catch(e) { debugInfo.mainWorld = 'error: ' + e.message; }

        sendResponse({ success: true, debug: debugInfo });
      });

      return true; // async response
    }
    sendResponse({ success: false, error: 'unknown action: ' + request.action });
    return false;
  });

})();

  // ── Standalone 1688 Local Export UI ──
  (function () {
    'use strict';

    var INSTANCE_KEY = '__standalone1688CollectorV1';
    var HOST_ID = 'standalone-1688-collector';
    var SETTING_KEY = 'floatingCollectEnabled';
    var AUTO_DOWNLOAD_KEY = 'autoDownloadJson';

    if (window[INSTANCE_KEY] && typeof window[INSTANCE_KEY].dispose === 'function') {
      window[INSTANCE_KEY].dispose();
    }

    var enabled = true;
    var autoDownload = false;
    var disposed = false;
    var currentUrl = '';
    var currentPage = null;
    var host = null;
    var shadow = null;
    var collapsed = false;
    var busy = false;
    var lastCollected = null;
    var drag = null;

    function exactDetailPage(raw) {
      var url;
      try { url = new URL(raw); } catch (_) { return null; }
      if (url.protocol !== 'https:' || url.hostname !== 'detail.1688.com' || url.username || url.password || url.port) return null;
      var match = url.pathname.match(/^\/offer\/([1-9]\d{5,19})\.html$/);
      if (!match) return null;
      return { offerId: match[1], url: url.origin + url.pathname };
    }

    function randomHex(bytesLength) {
      var bytes = crypto.getRandomValues(new Uint8Array(bytesLength));
      return Array.prototype.map.call(bytes, function (value) { return value.toString(16).padStart(2, '0'); }).join('');
    }

    function requestId() {
      if (crypto.randomUUID) return crypto.randomUUID();
      var hex = randomHex(16).split('');
      hex[12] = '4';
      hex[16] = ((parseInt(hex[16], 16) & 3) | 8).toString(16);
      return hex.slice(0, 8).join('') + '-' + hex.slice(8, 12).join('') + '-' + hex.slice(12, 16).join('') + '-' + hex.slice(16, 20).join('') + '-' + hex.slice(20).join('');
    }

    function send(action, page, extra) {
      return new Promise(function (resolve) {
        chrome.runtime.sendMessage(Object.assign({
          action: action,
          version: 1,
          runtimeVersion: COLLECTOR_RUNTIME_VERSION,
          pageNonce: page.pageNonce,
          requestId: requestId(),
          offerId: page.offerId,
          source: { kind: 'detail_page', url: page.url },
        }, extra || {}), function (result) {
          if (chrome.runtime.lastError) resolve({ success: false, status: 'failed', error: chrome.runtime.lastError.message });
          else resolve(result || { success: false, status: 'failed' });
        });
      });
    }

    function safeFileName(offerId, productName) {
      var clean = String(productName || '')
        .replace(/[\\/:*?"<>|\r\n\t]+/g, ' ')
        .replace(/\s+/g, ' ')
        .trim()
        .slice(0, 48);
      return '1688_' + offerId + (clean ? '_' + clean : '') + '.json';
    }

    function downloadJson(payload, offerId) {
      var json = JSON.stringify(payload, null, 2);
      var blob = new Blob([json], { type: 'application/json;charset=utf-8' });
      var blobUrl = URL.createObjectURL(blob);
      var link = document.createElement('a');
      link.href = blobUrl;
      link.download = safeFileName(offerId, payload && payload.productName);
      document.body.appendChild(link);
      link.click();
      document.body.removeChild(link);
      setTimeout(function () { URL.revokeObjectURL(blobUrl); }, 2000);
    }

    async function copyText(text) {
      if (navigator.clipboard && navigator.clipboard.writeText) {
        try {
          await navigator.clipboard.writeText(text);
          return true;
        } catch (_) {}
      }
      var area = document.createElement('textarea');
      area.value = text;
      area.style.cssText = 'position:fixed;left:-9999px;top:0;opacity:0';
      document.body.appendChild(area);
      area.focus();
      area.select();
      var ok = false;
      try { ok = document.execCommand('copy'); } catch (_) {}
      document.body.removeChild(area);
      return ok;
    }

    function place(x, y) {
      if (!host || !host.isConnected) return;
      var rect = host.getBoundingClientRect();
      var maxLeft = Math.max(12, window.innerWidth - (rect.width || 320) - 12);
      var maxTop = Math.max(12, window.innerHeight - (rect.height || 180) - 12);
      host.style.left = Math.max(12, Math.min(x, maxLeft)) + 'px';
      host.style.top = Math.max(12, Math.min(y, maxTop)) + 'px';
      host.style.right = 'auto';
    }

    function clamp() {
      if (!host || !host.isConnected) return;
      var rect = host.getBoundingClientRect();
      if (host.style.left) place(rect.left, rect.top);
    }

    function setFeedback(text, tone) {
      if (!shadow) return;
      var box = shadow.querySelector('.feedback');
      var mini = shadow.querySelector('.mini');
      if (box) {
        box.textContent = text;
        box.dataset.tone = tone || 'info';
      }
      if (mini) mini.textContent = text;
    }

    function renderCollectedSummary(record) {
      if (!shadow) return;
      var summary = shadow.querySelector('.summary');
      var actions = shadow.querySelector('.export-actions');
      var previewWrap = shadow.querySelector('.preview-wrap');
      var preview = shadow.querySelector('.preview');
      if (!record || !record.data) {
        summary.hidden = true;
        actions.hidden = true;
        previewWrap.hidden = true;
        return;
      }
      var data = record.data;
      var skuCount = Array.isArray(data.skuList) ? data.skuList.length : 0;
      var imgCount = Array.isArray(data.images) ? data.images.length : 0;
      var detailImgCount = Array.isArray(data.detailImages) ? data.detailImages.length : 0;
      summary.hidden = false;
      actions.hidden = false;
      summary.innerHTML = '';
      var titleEl = document.createElement('div');
      titleEl.className = 'prod-title';
      titleEl.textContent = data.productName || ('Offer ' + record.offerId);
      var metaEl = document.createElement('div');
      metaEl.className = 'prod-meta';
      metaEl.textContent = 'SKU: ' + skuCount + ' 个 · 主图: ' + imgCount + ' 张 · 详情图: ' + detailImgCount + ' 张';
      summary.appendChild(titleEl);
      summary.appendChild(metaEl);
      if (preview) {
        preview.value = JSON.stringify(data, null, 2);
      }
    }

    async function handleCollect(event) {
      if (!event || event.isTrusted !== true) return;
      if (busy || !currentPage || !shadow) return;
      var page = currentPage;
      var collectBtn = shadow.querySelector('.collect-btn');
      busy = true;
      collectBtn.disabled = true;
      collectBtn.textContent = '正在采集商品信息…';
      setFeedback('正在读取主图、SKU 价格库存、重量尺寸与详情图…', 'busy');

      var registration = await send('floatingCollectRegister', page);
      if (disposed || currentPage !== page) return;
      if (!registration || !registration.success) {
        busy = false;
        collectBtn.disabled = false;
        collectBtn.textContent = '重新采集当前商品';
        setFeedback((registration && registration.error) || '页面注册失败，请刷新 1688 页面重试', 'error');
        return;
      }

      var result = await send('floatingCollectStart', page);
      if (disposed || currentPage !== page) return;
      busy = false;
      collectBtn.disabled = false;

      if (result && result.status === 'needs_user_verification') {
        collectBtn.textContent = '重新采集当前商品';
        setFeedback('检测到 1688 登录或滑块验证，请先在页面完成后再点采集。', 'warn');
        return;
      }
      if (!result || !result.success || !result.data) {
        collectBtn.textContent = '失败，点击重试';
        setFeedback((result && result.error) || '采集未完成，请稍后或刷新页面重试。', 'error');
        return;
      }

      lastCollected = { offerId: page.offerId, data: result.data, collectedAt: result.collectedAt || new Date().toISOString() };
      collectBtn.textContent = '重新采集当前商品';
      renderCollectedSummary(lastCollected);

      if (autoDownload) {
        downloadJson(lastCollected.data, page.offerId);
        setFeedback('采集成功，已自动下载 JSON 文件！', 'ok');
      } else {
        setFeedback('采集完成！可点击下方按钮下载 JSON 或复制到剪贴板。', 'ok');
      }
    }

    function removeHost() {
      if (host && host.parentNode) host.parentNode.removeChild(host);
      host = null;
      shadow = null;
      busy = false;
      lastCollected = null;
      clearCollectorPageNonceV1();
    }

    function createHost(page) {
      removeHost();
      host = document.createElement('div');
      host.id = HOST_ID;
      host.setAttribute('data-runtime-version', COLLECTOR_RUNTIME_VERSION);
      host.style.cssText = 'all:initial;position:fixed;right:24px;top:110px;width:330px;max-width:calc(100vw - 24px);z-index:2147483000;display:block;color-scheme:light';
      shadow = host.attachShadow({ mode: 'open' });
      var logoUrl = chrome.runtime.getURL('icons/icon128.png');
      var manifestVersion = chrome.runtime.getManifest().version;
      shadow.innerHTML = [
        '<style>',
        ':host{font:13px/1.5 -apple-system,BlinkMacSystemFont,"Microsoft YaHei",sans-serif;color:#0f172a}',
        '*{box-sizing:border-box}button{font:inherit;cursor:pointer}button:focus-visible{outline:2px solid #10b981;outline-offset:2px}[hidden]{display:none!important}',
        '.shell{background:#ffffff;border:1px solid #cbd5e1;border-radius:14px;box-shadow:0 16px 42px rgba(15,23,42,.18);overflow:hidden}',
        'header{display:flex;align-items:center;gap:10px;padding:13px 15px;background:linear-gradient(125deg,#ecfdf5,#d1fae5);border-bottom:1px solid #bbf7d0;cursor:grab;user-select:none;touch-action:none}',
        '.logo{width:30px;height:30px;border-radius:7px;object-fit:contain;flex:none;pointer-events:none}',
        '.title-wrap{flex:1;min-width:0}.name{font-size:14px;font-weight:700;color:#064e3b}.sub{font-size:11px;color:#047857}.mini{font-size:11px;color:#475569;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}',
        '.collapse{border:0;border-radius:7px;background:rgba(255,255,255,.78);color:#065f46;width:28px;height:28px;font-size:18px;line-height:1;font-weight:700}',
        '.body{padding:14px;max-height:calc(100dvh - 190px);overflow:auto;display:grid;gap:10px}',
        '.offer-pill{display:flex;align-items:center;justify-content:space-between;font-size:11px;color:#475569;background:#f8fafc;border:1px solid #e2e8f0;border-radius:8px;padding:6px 10px}',
        '.collect-btn{width:100%;border:0;border-radius:9px;padding:11px 14px;background:#059669;color:#fff;font-weight:600;font-size:14px;transition:background .15s}',
        '.collect-btn:hover{background:#047857}.collect-btn:disabled{opacity:.65;cursor:default}',
        '.feedback{font-size:12px;line-height:1.5;padding:9px 11px;border-radius:8px;background:#f1f5f9;color:#334155}',
        '.feedback[data-tone="ok"]{background:#ecfdf5;color:#065f46;border:1px solid #a7f3d0}',
        '.feedback[data-tone="warn"]{background:#fffbeb;color:#92400e;border:1px solid #fde68a}',
        '.feedback[data-tone="error"]{background:#fef2f2;color:#991b1b;border:1px solid #fecaca}',
        '.summary{border:1px solid #e2e8f0;border-radius:9px;padding:9px 11px;background:#f8fafc}',
        '.prod-title{font-size:12px;font-weight:600;color:#0f172a;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden}',
        '.prod-meta{font-size:11px;color:#64748b;margin-top:4px}',
        '.export-actions{display:grid;grid-template-columns:1fr 1fr;gap:8px}',
        '.act-btn{border:1px solid #cbd5e1;border-radius:8px;padding:8px 10px;background:#fff;color:#0f172a;font-size:12px;font-weight:600}',
        '.act-btn:hover{background:#f1f5f9}.act-btn.primary-outline{border-color:#10b981;color:#065f46;background:#ecfdf5}.act-btn.primary-outline:hover{background:#d1fae5}',
        '.toggle-preview{grid-column:1 / -1;border:0;background:transparent;color:#059669;font-size:11px;padding:2px 0;text-align:left}',
        '.preview{width:100%;height:150px;font:11px/1.4 Consolas,Monaco,monospace;color:#1e293b;background:#f8fafc;border:1px solid #cbd5e1;border-radius:8px;padding:8px;resize:vertical}',
        '.auto-row{display:flex;align-items:center;gap:6px;font-size:11px;color:#475569;user-select:none}',
        'footer{display:flex;align-items:center;justify-content:space-between;border-top:1px solid #f1f5f9;padding-top:8px;font-size:11px;color:#94a3b8}',
        '</style>',
        '<section class="shell" aria-label="1688 商品采集助手">',
        '  <header>',
        '    <img class="logo" src="' + logoUrl + '" alt="" aria-hidden="true" draggable="false">',
        '    <div class="title-wrap">',
        '      <div class="name">鸥赞 · 1688 商品采集器</div>',
        '      <div class="sub">TECH-001 配套工具 · JSON 导出</div>',
        '      <div class="mini" hidden>准备就绪</div>',
        '    </div>',
        '    <button class="collapse" type="button" aria-label="收起窗口" aria-expanded="true">−</button>',
        '  </header>',
        '  <div class="body">',
        '    <div class="offer-pill"><span>商品 ID</span><strong>' + page.offerId + '</strong></div>',
        '    <button class="collect-btn" type="button">一键采集当前商品</button>',
        '    <div class="feedback" data-tone="info">点击上方按钮提取标题、主图、SKU 规格价格、库存、包装重量尺寸及详情图。</div>',
        '    <div class="summary" hidden></div>',
        '    <div class="export-actions" hidden>',
        '      <button class="act-btn primary-outline download-btn" type="button">下载 JSON</button>',
        '      <button class="act-btn copy-btn" type="button">复制 JSON</button>',
        '      <button class="toggle-preview" type="button">展开 / 收起 JSON 预览</button>',
        '    </div>',
        '    <div class="preview-wrap" hidden><textarea class="preview" readonly aria-label="采集结果 JSON 预览"></textarea></div>',
        '    <label class="auto-row"><input class="auto-download" type="checkbox"> 采集完成后自动下载 JSON 文件</label>',
        '    <footer><span>本地运行 · 无外部上传</span><span>v' + manifestVersion + '</span></footer>',
        '  </div>',
        '</section>',
      ].join('');

      var header = shadow.querySelector('header');
      var body = shadow.querySelector('.body');
      var mini = shadow.querySelector('.mini');
      var sub = shadow.querySelector('.sub');
      var toggle = shadow.querySelector('.collapse');
      var collectBtn = shadow.querySelector('.collect-btn');
      var downloadBtn = shadow.querySelector('.download-btn');
      var copyBtn = shadow.querySelector('.copy-btn');
      var togglePreviewBtn = shadow.querySelector('.toggle-preview');
      var previewWrap = shadow.querySelector('.preview-wrap');
      var autoCheckbox = shadow.querySelector('.auto-download');

      autoCheckbox.checked = autoDownload;
      autoCheckbox.addEventListener('change', function () {
        autoDownload = Boolean(autoCheckbox.checked);
        chrome.storage.local.set({ [AUTO_DOWNLOAD_KEY]: autoDownload }).catch(function () {});
      });

      toggle.addEventListener('click', function () {
        collapsed = !collapsed;
        body.hidden = collapsed;
        sub.hidden = collapsed;
        mini.hidden = !collapsed;
        toggle.textContent = collapsed ? '+' : '−';
        toggle.setAttribute('aria-label', collapsed ? '展开窗口' : '收起窗口');
        toggle.setAttribute('aria-expanded', String(!collapsed));
        clamp();
      });

      collectBtn.addEventListener('click', handleCollect);

      downloadBtn.addEventListener('click', function () {
        if (!lastCollected || !lastCollected.data) return;
        downloadJson(lastCollected.data, lastCollected.offerId);
        setFeedback('已触发浏览器下载 JSON 文件。', 'ok');
      });

      copyBtn.addEventListener('click', async function () {
        if (!lastCollected || !lastCollected.data) return;
        var ok = await copyText(JSON.stringify(lastCollected.data, null, 2));
        setFeedback(ok ? '完整 JSON 已复制到剪贴板！' : '复制失败，请展开预览框手动全选复制。', ok ? 'ok' : 'warn');
      });

      togglePreviewBtn.addEventListener('click', function () {
        previewWrap.hidden = !previewWrap.hidden;
      });

      header.addEventListener('pointerdown', function (event) {
        if (event.button !== 0 || event.target.closest('button')) return;
        var rect = host.getBoundingClientRect();
        drag = { id: event.pointerId, x: event.clientX - rect.left, y: event.clientY - rect.top };
        if (header.setPointerCapture) header.setPointerCapture(event.pointerId);
        event.preventDefault();
      });
      header.addEventListener('pointermove', function (event) {
        if (!drag || drag.id !== event.pointerId) return;
        place(event.clientX - drag.x, event.clientY - drag.y);
      });
      function finishDrag(event) {
        if (!drag || drag.id !== event.pointerId) return;
        drag = null;
        if (header.releasePointerCapture) header.releasePointerCapture(event.pointerId);
      }
      header.addEventListener('pointerup', finishDrag);
      header.addEventListener('pointercancel', finishDrag);

      (document.body || document.documentElement).appendChild(host);
      registerDetailPage(page).then(function (res) {
        if (disposed || currentPage !== page) return;
        if (res && res.cached && res.cached.data) {
          lastCollected = { offerId: page.offerId, data: res.cached.data, collectedAt: res.cached.collectedAt };
          renderCollectedSummary(lastCollected);
          collectBtn.textContent = '重新采集当前商品';
          setFeedback('已恢复本页上次采集结果，可直接下载或复制 JSON。', 'ok');
        }
      });
    }

    /**
     * 将当前商品文档登记到后台。悬浮面板可以隐藏，工作台仍能通过链接发起采集。
     * @param {object} page 已核对商品编号和来源地址的页面会话
     * @returns {Promise<object>} 登记结果及可供悬浮面板显示的历史记录
     */
    function registerDetailPage(page) {
      setCollectorPageNonceV1(page.pageNonce);
      return send('floatingCollectRegister', page);
    }

    function reconcile() {
      if (disposed) return;
      var currentHref = window.location.href;
      if (currentHref === currentUrl && (host || !enabled || !currentPage)) {
        if (host && !host.isConnected) {
          (document.body || document.documentElement).appendChild(host);
        }
        return;
      }
      currentUrl = currentHref;
      var parsed = exactDetailPage(currentHref);
      if (!parsed) {
        currentPage = null;
        removeHost();
        return;
      }
      currentPage = { offerId: parsed.offerId, url: parsed.url, pageNonce: randomHex(32) };
      if (enabled) {
        createHost(currentPage);
      } else {
        removeHost();
        registerDetailPage(currentPage);
      }
    }

    function onNavigation() { currentUrl = ''; reconcile(); }
    function onStorageChanged(changes, areaName) {
      if (areaName !== 'local' || !changes) return;
      if (changes[AUTO_DOWNLOAD_KEY]) {
        autoDownload = Boolean(changes[AUTO_DOWNLOAD_KEY].newValue);
        if (shadow) {
          var box = shadow.querySelector('.auto-download');
          if (box) box.checked = autoDownload;
        }
      }
      if (changes[SETTING_KEY]) {
        enabled = changes[SETTING_KEY].newValue !== false;
        currentUrl = '';
        reconcile();
      }
    }

    var intervalId = window.setInterval(reconcile, 250);
    window.addEventListener('popstate', onNavigation);
    window.addEventListener('resize', clamp);
    chrome.storage.onChanged.addListener(onStorageChanged);

    var instance = {
      dispose: function () {
        if (disposed) return;
        disposed = true;
        window.clearInterval(intervalId);
        window.removeEventListener('popstate', onNavigation);
        window.removeEventListener('resize', clamp);
        if (chrome.storage.onChanged.removeListener) chrome.storage.onChanged.removeListener(onStorageChanged);
        removeHost();
        if (window[INSTANCE_KEY] === instance) delete window[INSTANCE_KEY];
      },
    };
    window[INSTANCE_KEY] = instance;

    chrome.storage.local.get([SETTING_KEY, AUTO_DOWNLOAD_KEY]).then(function (stored) {
      if (disposed) return;
      enabled = !stored || stored[SETTING_KEY] !== false;
      autoDownload = Boolean(stored && stored[AUTO_DOWNLOAD_KEY]);
      currentUrl = '';
      reconcile();
    }).catch(function () {
      currentUrl = '';
      reconcile();
    });
  })();

})();
