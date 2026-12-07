// Serves the film with byte-range support (Safari and iPhones need it to play and seek video).
// The static asset server answers every range request with the whole file, so this slices the stream itself.
const FILM_BYTES = 16827242;

export async function onRequest({ request, env }) {
  if (request.method !== 'GET' && request.method !== 'HEAD') return new Response('method not allowed', { status: 405 });
  const asset = await env.ASSETS.fetch(new Request(new URL(request.url).toString(), { method: 'GET' }));
  if (!asset.ok) return asset;
  const size = Number(asset.headers.get('content-length')) || FILM_BYTES;   // the asset server sends no length, so the deploy script writes it here
  const base = { 'content-type': 'video/mp4', 'accept-ranges': 'bytes', 'cache-control': 'public, max-age=300', 'etag': asset.headers.get('etag') || '' };
  const m = /^bytes=(\d*)-(\d*)$/.exec(request.headers.get('range') || '');
  if (!m || (!m[1] && !m[2])) {
    return new Response(request.method === 'HEAD' ? null : asset.body, { status: 200, headers: { ...base, 'content-length': String(size) } });
  }
  let start = m[1] ? Number(m[1]) : Math.max(0, size - Number(m[2]));
  let end = m[1] && m[2] ? Math.min(Number(m[2]), size - 1) : size - 1;
  if (start >= size || start > end) return new Response(null, { status: 416, headers: { ...base, 'content-range': `bytes */${size}` } });
  const headers = { ...base, 'content-range': `bytes ${start}-${end}/${size}`, 'content-length': String(end - start + 1) };
  if (request.method === 'HEAD') return new Response(null, { status: 206, headers });
  const reader = asset.body.getReader(); let pos = 0;
  const body = new ReadableStream({
    async pull(ctrl) {
      for (;;) {
        const { done, value } = await reader.read();
        if (done) { ctrl.close(); return; }
        const a = pos, b = pos + value.length; pos = b;
        if (b <= start) continue;                                   // still before the range
        const from = Math.max(0, start - a), to = Math.min(value.length, end + 1 - a);
        if (to > from) ctrl.enqueue(value.subarray(from, to));
        if (b > end) { ctrl.close(); reader.cancel().catch(() => {}); }
        return;
      }
    },
    cancel() { reader.cancel().catch(() => {}); },
  });
  return new Response(body, { status: 206, headers });
}
