package tomato;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/** In-memory domain objects. Locking rule (prevents deadlock): ALWAYS take the Order lock before a Rider (User) lock. */
public final class Model {
    private Model() {}

    public record Principal(String id, String role) {}

    public static final class User {
        public final String id, role;
        public String email, name, passwordHash;
        public Double lat, lng;                 // restaurants/customers: fixed address; riders: last flushed position
        public int capacity;                    // riders
        public volatile String riderStatus = "OFFLINE";
        public volatile long lastSeen;
        public final ReentrantLock lock = new ReentrantLock();
        /** active orders (READY/PICKED_UP) this rider holds; guarded by lock for writes */
        public final Set<Order> assigned = ConcurrentHashMap.newKeySet();
        /** offers currently pending for this rider (capacity is reserved by these); guarded by lock for writes */
        public final Set<Offer> pending = ConcurrentHashMap.newKeySet();
        public User(String id, String role) { this.id = id; this.role = role; }
    }

    public static final class Event {
        public final String type; public final Map<String, Object> data; public final long ts;
        public Event(String type, Map<String, Object> data) { this.type = type; this.data = data; this.ts = System.currentTimeMillis(); }
    }

    public static final class Order {
        public final String id, customerId, restaurantId;
        public final long totalCents; public final List<Object> items;
        public final double pLat, pLng, dLat, dLng;
        public final long createdAt;
        public volatile String status = "PLACED", paymentStatus = "PENDING", riderId, cancelReason;
        public volatile long updatedAt, acceptedAt, readyAt, assignedAt, pickedUpAt, deliveredAt, cancelledAt;
        public int dispatchAttempts, unansweredOffers;     // guarded by lock
        public Offer liveOffer;                            // guarded by lock
        public final Set<String> tried = new HashSet<>();  // riders already offered this order; guarded by lock
        public final List<Event> events = Collections.synchronizedList(new ArrayList<>());
        public final ReentrantLock lock = new ReentrantLock();
        public Order(String id, String customerId, String restaurantId, long totalCents, List<Object> items,
                     double pLat, double pLng, double dLat, double dLng) {
            this.id = id; this.customerId = customerId; this.restaurantId = restaurantId; this.totalCents = totalCents; this.items = items;
            this.pLat = pLat; this.pLng = pLng; this.dLat = dLat; this.dLng = dLng;
            this.createdAt = this.updatedAt = System.currentTimeMillis();
        }
        public void event(String type, Map<String, Object> data) { events.add(new Event(type, data)); }
    }

    public static final class Offer {
        public final String id; public final Order order; public final User rider; public final double km;
        public final long createdAt, expiresAt;
        public volatile String status = "PENDING";   // PENDING | ACCEPTED | DECLINED | EXPIRED | CANCELLED
        public volatile long resolvedAt;
        public Offer(String id, Order order, User rider, double km, long createdAt, long expiresAt) {
            this.id = id; this.order = order; this.rider = rider; this.km = km; this.createdAt = createdAt; this.expiresAt = expiresAt;
        }
    }
}
