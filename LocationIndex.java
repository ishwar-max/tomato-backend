package tomato;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Uniform-grid spatial index of rider positions (~1.1 km cells).
 *  - write (ping): O(1): replace the rider's Pos; touch cell sets only when the rider crosses a cell boundary.
 *  - nearest: scan only the cells overlapping the search box, sort by haversine distance.
 * Lock-free (ConcurrentHashMap + concurrent sets), so thousands of pings/s from many threads never block each other.
 */
public final class LocationIndex {
    public record Pos(double lat, double lng, long ts, long cell) {}
    public record Near(String id, double km) {}
    private static final double C = 0.01;
    private final ConcurrentHashMap<String, Pos> pos = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Set<String>> cells = new ConcurrentHashMap<>();

    private static long k(long i, long j) { return (i << 32) ^ (j & 0xffffffffL); }
    private static long key(double lat, double lng) { return k((long) Math.floor(lat / C), (long) Math.floor(lng / C)); }

    public Pos get(String id) { return pos.get(id); }
    public int size() { return pos.size(); }
    public Set<Map.Entry<String, Pos>> entries() { return pos.entrySet(); }

    public void set(String id, double lat, double lng, long ts) {
        long nk = key(lat, lng);
        cells.computeIfAbsent(nk, x -> ConcurrentHashMap.newKeySet()).add(id);   // add to new cell first so the rider never "disappears"
        Pos old = pos.put(id, new Pos(lat, lng, ts, nk));
        if (old != null && old.cell != nk) { Set<String> s = cells.get(old.cell); if (s != null) s.remove(id); }
    }
    public void remove(String id) {
        Pos p = pos.remove(id);
        if (p != null) { Set<String> s = cells.get(p.cell); if (s != null) s.remove(id); }
    }

    public List<Near> nearby(double lat, double lng, double radiusKm, int limit) {
        List<Near> out = new ArrayList<>();
        double dLat = radiusKm / 111.2, dLng = radiusKm / (111.2 * Math.max(0.05, Math.cos(Math.toRadians(lat))));
        long i0 = (long) Math.floor((lat - dLat) / C), i1 = (long) Math.floor((lat + dLat) / C);
        long j0 = (long) Math.floor((lng - dLng) / C), j1 = (long) Math.floor((lng + dLng) / C);
        if ((i1 - i0 + 1) * (j1 - j0 + 1) > pos.size()) {            // huge radius, few riders: linear scan is cheaper
            for (Map.Entry<String, Pos> e : pos.entrySet()) add(out, e.getKey(), e.getValue(), lat, lng, radiusKm);
        } else {
            for (long i = i0; i <= i1; i++) for (long j = j0; j <= j1; j++) {
                Set<String> s = cells.get(k(i, j));
                if (s == null) continue;
                for (String id : s) { Pos p = pos.get(id); if (p != null) add(out, id, p, lat, lng, radiusKm); }
            }
        }
        out.sort(Comparator.comparingDouble(Near::km));
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }
    private static void add(List<Near> out, String id, Pos p, double lat, double lng, double r) {
        double km = Util.haversineKm(lat, lng, p.lat, p.lng);
        if (km <= r) out.add(new Near(id, km));
    }
}
