// Tomato Control Room: plain React (no JSX / no build step). h = React.createElement.
const { useState, useEffect, useRef, useCallback } = React;
const h = React.createElement;

async function api(method, path, token, body, headers) {
  const res = await fetch(path, { method, headers: { 'content-type': 'application/json', ...(token ? { authorization: 'Bearer ' + token } : {}), ...(headers || {}) }, body: body ? JSON.stringify(body) : undefined });
  const text = await res.text();
  let json = null; try { json = text ? JSON.parse(text) : null; } catch { json = text; }
  return { ok: res.ok, status: res.status, body: json };
}
const errText = (r) => (r.body && r.body.error ? `${r.body.error.code}: ${r.body.error.message}` : `HTTP ${r.status}`);
const uuid = () => (crypto.randomUUID ? crypto.randomUUID() : String(Date.now()) + Math.random());

function MapView({ order, track }) {
  if (!order) return h('div', { className: 'mute' }, 'Select an order to see the live map.');
  const pts = [order.pickup, order.delivery, track && track.rider_location].filter(Boolean);
  const lats = pts.map((p) => p.lat), lngs = pts.map((p) => p.lng);
  const minLat = Math.min(...lats) - 0.002, maxLat = Math.max(...lats) + 0.002, minLng = Math.min(...lngs) - 0.002, maxLng = Math.max(...lngs) + 0.002;
  const X = (p) => 20 + ((p.lng - minLng) / (maxLng - minLng || 1)) * 360, Y = (p) => 240 - ((p.lat - minLat) / (maxLat - minLat || 1)) * 220;
  const dot = (p, color, label, r = 7) => p && h('g', { key: label }, h('circle', { cx: X(p), cy: Y(p), r, fill: color }), h('text', { x: X(p) + 10, y: Y(p) + 4, fontSize: 12, fill: 'currentColor' }, label));
  return h('svg', { viewBox: '0 0 400 260' },
    h('line', { x1: X(order.pickup), y1: Y(order.pickup), x2: X(order.delivery), y2: Y(order.delivery), stroke: '#9aa0a6', strokeDasharray: '4 4' }),
    dot(order.pickup, '#e23b2e', 'Restaurant'), dot(order.delivery, '#17803d', 'Customer'),
    track && track.rider_location && dot(track.rider_location, '#2563eb', 'Rider', 9));
}

function App() {
  const [actors, setActors] = useState(null);
  const [orders, setOrders] = useState([]);         // [{id, customerIdx, restIdx}]
  const [sel, setSel] = useState(null);
  const [order, setOrder] = useState(null);
  const [track, setTrack] = useState(null);
  const [events, setEvents] = useState([]);
  const [offers, setOffers] = useState({});         // riderId -> offers[]
  const [msg, setMsg] = useState('');
  const [restIdx, setRestIdx] = useState(0);
  const [question, setQuestion] = useState('Where is my order?');
  const [chat, setChat] = useState([]);
  const note = (t) => setMsg(t);

  const setup = async () => {
    const r = await api('POST', '/api/eval/actors', null, { riders: 3, restaurants: 2, customers: 2, near: { lat: 12.9716, lng: 77.5946 }, rider_capacity: 2 });
    if (!r.ok) return note('Setup failed: ' + errText(r) + ' (start the server with ENABLE_EVAL=1)');
    setActors(r.body); note('Created 3 riders, 2 restaurants, 2 customers.');
  };

  const place = async () => {
    const rest = actors.restaurants[restIdx], cust = actors.customers[0];
    const r = await api('POST', '/api/orders', cust.token, { restaurant_id: rest.id, items: [{ name: 'Burger', price: 9.5, quantity: 2 }, { name: 'Fries', price: 3, quantity: 1 }] }, { 'Idempotency-Key': uuid() });
    if (!r.ok) return note('Order failed: ' + errText(r));
    const p = await api('POST', '/api/eval/mock-pay', null, { order_id: r.body.id });
    setOrders((o) => [{ id: r.body.id, restIdx }, ...o]); setSel(r.body.id);
    note(p.ok ? 'Order placed and paid by the mock provider (signed webhook) -> ACCEPTED.' : 'Payment failed: ' + errText(p));
  };

  const refreshOrder = useCallback(async () => {
    if (!sel || !actors) return;
    const r = await api('GET', '/api/orders/' + sel, actors.customers[0].token);
    if (r.ok) setOrder(r.body);
  }, [sel, actors]);

  // live tracking over SSE
  useEffect(() => {
    if (!sel || !actors) return;
    setEvents([]); setTrack(null); refreshOrder();
    const es = new EventSource('/api/orders/' + sel + '/track?access_token=' + encodeURIComponent(actors.customers[0].token));
    es.onmessage = (e) => { const d = JSON.parse(e.data); setTrack(d); setEvents((ev) => [`${new Date().toLocaleTimeString()} ${d.type} ${d.status} eta=${d.eta_seconds}s`, ...ev].slice(0, 60)); refreshOrder(); };
    es.onerror = () => es.close();
    return () => es.close();
  }, [sel, actors]);

  // poll offers for each rider
  useEffect(() => {
    if (!actors) return;
    const t = setInterval(async () => {
      const next = {};
      for (const r of actors.riders) { const x = await api('GET', `/api/riders/${r.id}/offers`, r.token); if (x.ok) next[r.id] = x.body.offers; }
      setOffers(next);
    }, 1000);
    return () => clearInterval(t);
  }, [actors]);

  const restOf = order && actors ? actors.restaurants.find((x) => x.id === order.restaurant_id) : null;
  const riderOf = order && actors ? actors.riders.find((x) => x.id === order.rider_id) : null;
  const setStatus = async (token, status) => { const r = await api('POST', `/api/orders/${sel}/status`, token, { status }); note(r.ok ? `Order is now ${r.body.status}` : errText(r)); refreshOrder(); };
  const accept = async (rider, offerId) => { const r = await api('POST', `/api/riders/${rider.id}/offers/${offerId}/accept`, rider.token); note(r.ok ? 'Offer accepted' : errText(r)); refreshOrder(); };
  const ping = async (rider, lat, lng) => api('POST', `/api/riders/${rider.id}/location`, rider.token, { lat, lng });
  const drive = async () => {   // move the assigned rider 30% of the way to the next stop
    if (!riderOf || !order) return;
    const target = order.status === 'PICKED_UP' ? order.delivery : order.pickup;
    const cur = (track && track.rider_location) || order.pickup;
    const r = await ping(riderOf, cur.lat + (target.lat - cur.lat) * 0.3, cur.lng + (target.lng - cur.lng) * 0.3);
    if (!r.ok) note(errText(r));
  };
  const scatter = async () => { for (const r of actors.riders) await ping(r, 12.9716 + (Math.random() - 0.5) * 0.02, 77.5946 + (Math.random() - 0.5) * 0.02); note('Riders sent a fresh location ping.'); };
  const ask = async () => {
    const r = await api('POST', '/api/support/ask', actors.customers[0].token, { question, order_id: sel || undefined });
    setChat((c) => [{ q: question, a: r.ok ? r.body.answer : errText(r), tools: r.ok ? r.body.tool_calls.map((t) => t.name).join(', ') : '' }, ...c]);
  };

  return h('div', null,
    h('header', null, h('h1', null, 'Tomato ', h('span', null, 'Control Room')), h('span', { className: 'mute' }, msg), h('a', { href: '/docs', target: '_blank' }, 'API docs')),
    h('main', null,
      h('section', { className: 'card' }, h('h2', null, '1 · Demo actors'),
        h('div', { className: 'row' }, h('button', { className: 'primary', onClick: setup }, actors ? 'Recreate actors' : 'Create demo actors'), actors && h('button', { onClick: scatter }, 'Ping all riders')),
        actors ? h('div', { className: 'mute' }, `${actors.riders.length} riders · ${actors.restaurants.length} restaurants · ${actors.customers.length} customers`) : h('div', { className: 'mute' }, 'Calls POST /api/eval/actors (server needs ENABLE_EVAL=1).')),
      actors && h('section', { className: 'card' }, h('h2', null, '2 · Customer'),
        h('div', { className: 'row' }, h('select', { value: restIdx, onChange: (e) => setRestIdx(+e.target.value) }, actors.restaurants.map((r, i) => h('option', { key: r.id, value: i }, 'Restaurant ' + (i + 1))))),
        h('button', { className: 'primary', onClick: place }, 'Place order and pay'),
        orders.map((o) => h('div', { key: o.id, className: 'order' + (o.id === sel ? ' sel' : ''), onClick: () => setSel(o.id) }, h('span', { className: 'mute' }, o.id.slice(0, 8)), ' · Restaurant ' + (o.restIdx + 1)))),
      order && h('section', { className: 'card' }, h('h2', null, '3 · Order'),
        h('div', { className: 'row' }, h('span', { className: 'pill ' + order.status }, order.status), h('span', null, '$' + order.total.toFixed(2)), h('span', { className: 'mute' }, order.payment_status)),
        h('div', { className: 'mute' }, 'ETA: ' + (track ? Math.round(track.eta_seconds / 60 * 10) / 10 + ' min' : '–') + ' · rider: ' + (order.rider_id ? order.rider_id.slice(0, 8) : 'none yet')),
        h('div', { className: 'row' },
          h('button', { onClick: () => setStatus(restOf.token, 'READY'), disabled: order.status !== 'ACCEPTED' }, 'Restaurant: READY'),
          h('button', { onClick: () => setStatus(riderOf.token, 'PICKED_UP'), disabled: !riderOf || order.status !== 'READY' }, 'Rider: PICKED_UP'),
          h('button', { onClick: () => setStatus(riderOf.token, 'DELIVERED'), disabled: !riderOf || order.status !== 'PICKED_UP' }, 'Rider: DELIVERED'),
          h('button', { onClick: drive, disabled: !riderOf }, 'Drive rider 30%'),
          h('button', { onClick: () => setStatus(actors.customers[0].token, 'CANCELLED'), disabled: !['PLACED', 'ACCEPTED'].includes(order.status) }, 'Cancel'))),
      order && h('section', { className: 'card' }, h('h2', null, 'Live map (SSE)'), h(MapView, { order, track }), h('div', { className: 'log' }, events.map((e, i) => h('div', { key: i }, e)))),
      actors && h('section', { className: 'card' }, h('h2', null, 'Riders & offers'),
        actors.riders.map((r, i) => h('div', { key: r.id, className: 'order' }, h('b', null, 'Rider ' + (i + 1)), h('span', { className: 'mute' }, ' · capacity ' + r.capacity),
          (offers[r.id] || []).length === 0 ? h('div', { className: 'mute' }, 'no offers') :
            offers[r.id].map((o) => h('div', { key: o.offer_id, className: 'row' }, h('span', null, `Offer ${o.distance_km} km away · ${Math.round(o.expires_in_ms / 1000)}s left`), h('button', { className: 'primary', onClick: () => accept(r, o.offer_id) }, 'Accept')))))),
      actors && h('section', { className: 'card' }, h('h2', null, 'AI support'),
        h('div', { className: 'row' }, h('input', { value: question, onChange: (e) => setQuestion(e.target.value), onKeyDown: (e) => e.key === 'Enter' && ask() }), h('button', { className: 'primary', onClick: ask }, 'Ask')),
        h('div', { className: 'mute' }, 'Answers come only from tool calls on real order data.'),
        chat.map((c, i) => h('div', { key: i, className: 'chat' }, h('b', null, c.q), '\n', c.a, c.tools && h('div', { className: 'mute' }, 'tools: ' + c.tools))))));
}
ReactDOM.createRoot(document.getElementById('root')).render(h(App));
