'use strict';

export const PRODUCT_DATA_LIMITS = Object.freeze({
  productName: 200,
  description: 20000,
  images: 20,
  skuList: 500,
  detailImages: 30,
  detailHtml: 100000,
  packageSize: 200,
  descSource: 64,
  skuText: 500,
  dimensionCm: 100000,
  rawDimension: 1000000,
});

const MAX_DIMENSION_CM = PRODUCT_DATA_LIMITS.dimensionCm;
const MAX_WEIGHT_G = 1000000000;

function text(value, limit) {
  return String(value == null ? '' : value).normalize('NFC').slice(0, limit);
}

function positiveNumber(value, max) {
  const number = Number(value);
  return Number.isFinite(number) && number > 0 ? Math.min(number, max) : null;
}

function nonNegativeNumber(value, max) {
  const number = Number(value);
  return Number.isFinite(number) && number >= 0 ? Math.min(number, max) : undefined;
}

function normalizedWeight(value, max) {
  const number = positiveNumber(value, max);
  return number == null ? undefined : Number(number.toFixed(4));
}

export function normalizeDimensionAxes(length, width, height, unit) {
  const divisor = unit === 'mm' ? 10 : unit === 'cm' ? 1 : undefined;
  if (divisor === undefined) return undefined;
  const axes = [length, width, height];
  if (!axes.every((axis) => typeof axis === 'number' && Number.isFinite(axis) && axis > 0 && axis <= MAX_DIMENSION_CM * divisor)) {
    return undefined;
  }
  const normalized = axes.map((axis) => Number((axis / divisor).toFixed(4)));
  if (!normalized.every((axis) => Number.isFinite(axis) && axis > 0)) return undefined;
  return {
    length_cm: normalized[0],
    width_cm: normalized[1],
    height_cm: normalized[2],
    unit: 'cm',
  };
}

function canonicalDimensions(length, width, height, divisor) {
  const values = [length, width, height].map((value) => positiveNumber(value, MAX_DIMENSION_CM * divisor));
  if (values.some((value) => value == null)) return undefined;
  return normalizeDimensionAxes(values[0], values[1], values[2], divisor === 10 ? 'mm' : 'cm');
}

export function normalizeCanonicalDimensions(value) {
  if (!value) return undefined;
  if (typeof value === 'string') {
    const normalized = value.trim().toLowerCase().replace(/×/g, 'x');
    const units = normalized.match(/(?:^|[^a-z])(mm|cm)(?=$|[^a-z])/g) || [];
    const unitNames = Array.from(new Set(units.map((unit) => unit.replace(/[^a-z]/g, ''))));
    if (unitNames.length !== 1) return undefined;
    const numbers = normalized.match(/\d+(?:\.\d+)?/g);
    if (!numbers || numbers.length < 3) return undefined;
    return canonicalDimensions(numbers[0], numbers[1], numbers[2], unitNames[0] === 'mm' ? 10 : 1);
  }
  if (Object.prototype.toString.call(value) !== '[object Object]') return undefined;
  if (value.unit !== undefined && value.unit !== 'cm' && value.unit !== 'mm') return undefined;
  if (value.length_cm != null || value.width_cm != null || value.height_cm != null) {
    return canonicalDimensions(value.length_cm, value.width_cm, value.height_cm, value.unit === 'mm' ? 10 : 1);
  }
  if (value.length_mm != null || value.width_mm != null || value.height_mm != null) {
    return canonicalDimensions(value.length_mm, value.width_mm, value.height_mm, 10);
  }
  if (value.unit === 'cm' || value.unit === 'mm') {
    return canonicalDimensions(value.length, value.width, value.height, value.unit === 'mm' ? 10 : 1);
  }
  return undefined;
}

function safe1688Image(value) {
  try {
    const url = new URL(String(value || ''));
    if (url.protocol !== 'https:' || url.username || url.password || url.port) return '';
    const allowed = url.hostname === 'cbu01.alicdn.com'
      || url.hostname === 'itemcdn.tmall.com'
      || url.hostname.endsWith('.alicdn.com');
    if (!allowed) return '';
    url.search = '';
    url.hash = '';
    return url.toString();
  } catch (_) {
    return '';
  }
}

function safeImageList(value, limit) {
  const list = Array.isArray(value) ? value : (value == null ? [] : [value]);
  return Array.from(new Set(list.map(safe1688Image).filter(Boolean))).slice(0, limit);
}

function rawDimensions(value) {
  if (Object.prototype.toString.call(value) !== '[object Object]') return undefined;
  const allowed = ['length', 'width', 'height', 'length_cm', 'width_cm', 'height_cm', 'length_mm', 'width_mm', 'height_mm', 'unit'];
  const result = {};
  for (const key of allowed) {
    if (value[key] == null) continue;
    if (key === 'unit' && typeof value.unit === 'string') {
      result.unit = text(value.unit, 8);
    } else {
      const number = typeof value[key] === 'number' ? positiveNumber(value[key], PRODUCT_DATA_LIMITS.rawDimension) : null;
      if (number != null) result[key] = number;
    }
  }
  return Object.keys(result).length ? result : undefined;
}

function normalizeCategory(value) {
  if (!value || Object.prototype.toString.call(value) !== '[object Object]') return undefined;
  const result = {};
  if (typeof value.categoryId === 'string' || typeof value.categoryId === 'number') result.categoryId = value.categoryId;
  const categoryName = text(value.categoryName, 200);
  const categoryPath = text(value.categoryPath, 1000);
  if (categoryName) result.categoryName = categoryName;
  if (categoryPath) result.categoryPath = categoryPath;
  return Object.keys(result).length ? result : undefined;
}

function normalizeSku(value, productDimensions, index) {
  const source = value && Object.prototype.toString.call(value) === '[object Object]' ? value : {};
  const sku = {
    name: text(source.name || source.specDesc || `SKU-${index + 1}`, 128),
    specDesc: text(source.specDesc || source.name || '', PRODUCT_DATA_LIMITS.skuText),
  };
  const purchasePrice = source.purchasePrice == null ? undefined : nonNegativeNumber(source.purchasePrice, 10000000);
  if (purchasePrice != null) sku.purchasePrice = purchasePrice;
  if (Number.isSafeInteger(source.stock) && source.stock >= 0) {
    sku.stock = Math.min(source.stock, 1000000000);
  }
  const specId = text(source.specId, 64);
  const skuId = text(source._skuId || source.skuId, 64);
  const weightG = normalizedWeight(source._weight_g, MAX_WEIGHT_G);
  const weightKg = normalizedWeight(source._weight_kg, MAX_WEIGHT_G / 1000);
  const dimensions = normalizeCanonicalDimensions(source._dimensions) || normalizeCanonicalDimensions(source.packageSize) || productDimensions;
  const packageSize = text(source.packageSize, PRODUCT_DATA_LIMITS.packageSize);
  const image = safe1688Image(source._skuImage || source.imageUrl);
  if (specId) sku.specId = specId;
  if (skuId) sku._skuId = skuId;
  if (weightG != null) sku._weight_g = weightG;
  if (weightKg != null) sku._weight_kg = weightKg;
  if (dimensions) sku._dimensions = dimensions;
  if (packageSize) sku.packageSize = packageSize;
  if (image) sku._skuImage = image;
  return sku;
}

export function normalize1688Product(raw, context) {
  const input = raw && Object.prototype.toString.call(raw) === '[object Object]' ? raw : {};
  const galleryImages = safeImageList(input.images, PRODUCT_DATA_LIMITS.images);
  const detailImages = safeImageList(input.detailImages, PRODUCT_DATA_LIMITS.detailImages);
  const images = galleryImages.length ? galleryImages : detailImages.slice(0, PRODUCT_DATA_LIMITS.images);
  const productDimensions = normalizeCanonicalDimensions(input.packageDimensions) || normalizeCanonicalDimensions(input.packageSize);

  const skuList = (Array.isArray(input.skuList) ? input.skuList : [])
    .slice(0, PRODUCT_DATA_LIMITS.skuList)
    .map((sku, idx) => normalizeSku(sku, productDimensions, idx));

  const validPrices = skuList
    .map((item) => item.purchasePrice)
    .filter((price) => typeof price === 'number' && Number.isFinite(price) && price > 0);

  const weight = normalizedWeight(input.weight_g, MAX_WEIGHT_G);
  const packageSize = text(input.packageSize, PRODUCT_DATA_LIMITS.packageSize);
  const descSource = text(input.descSource, PRODUCT_DATA_LIMITS.descSource);
  const category = normalizeCategory(input.sourceCategory);
  const detailHtml = typeof input.detailHtml === 'string'
    ? text(input.detailHtml, PRODUCT_DATA_LIMITS.detailHtml)
    : (input.rawEvidence && typeof input.rawEvidence.detailHtml === 'string'
      ? text(input.rawEvidence.detailHtml, PRODUCT_DATA_LIMITS.detailHtml)
      : '');

  const product = {
    offerId: context.offerId,
    sourcePlatform: '1688',
    sourceUrl: context.sourceUrl,
    collectedAt: new Date().toISOString(),
    productName: text(input.productName || input.title || '', PRODUCT_DATA_LIMITS.productName),
    priceMinCny: validPrices.length ? Math.min(...validPrices) : null,
    priceMaxCny: validPrices.length ? Math.max(...validPrices) : null,
    images,
    detailImages,
    skuList,
    description: text(input.description, PRODUCT_DATA_LIMITS.description),
  };

  if (category) product.sourceCategory = category;
  if (weight != null) product.weight_g = weight;
  if (packageSize) product.packageSize = packageSize;
  if (productDimensions) product.packageDimensions = productDimensions;
  if (Array.isArray(input.visualAxisCandidates) && input.visualAxisCandidates.length) {
    product.visualAxisCandidates = input.visualAxisCandidates;
  }

  const rawEvidence = {};
  if (weight != null) rawEvidence.weight_g = weight;
  if (packageSize) rawEvidence.packageSize = packageSize;
  const rawDims = rawDimensions(input.packageDimensions);
  if (rawDims) rawEvidence.packageDimensions = rawDims;
  if (descSource) rawEvidence.descSource = descSource;
  if (detailHtml) rawEvidence.detailHtml = detailHtml;
  if (Object.keys(rawEvidence).length) product.rawEvidence = rawEvidence;

  return product;
}
