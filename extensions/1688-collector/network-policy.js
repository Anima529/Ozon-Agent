export function allowedNetworkUrl(raw, kind) {
  let url;
  try { url = new URL(raw); } catch (_) { return null; }
  if (url.protocol !== 'https:' || url.username || url.password || url.port || url.hash) return null;
  if (kind !== 'desc' || url.hostname !== 'www.alibaba.com' || url.pathname !== '/event/app/mainAction/desc.htm') return null;
  const keys = Array.from(url.searchParams.keys());
  if (keys.length !== 1 || keys[0] !== 'detailId') return null;
  const detailId = url.searchParams.get('detailId');
  return typeof detailId === 'string' && /^[1-9]\d{5,19}$/.test(detailId) ? url : null;
}
