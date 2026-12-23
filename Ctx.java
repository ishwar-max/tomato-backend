package tomato;

import java.util.concurrent.ConcurrentHashMap;

/** Wires all services together; one per running server (tests create many). */
public final class Ctx {
    public final Config cfg;
    public final Auth auth;
    public final LocationIndex index = new LocationIndex();
    public final ConcurrentHashMap<String, Model.User> users = new ConcurrentHashMap<>();
    public final ConcurrentHashMap<String, String> emails = new ConcurrentHashMap<>();
    public final ConcurrentHashMap<String, Model.Order> orderMap = new ConcurrentHashMap<>();
    public final ConcurrentHashMap<String, Model.Offer> offerMap = new ConcurrentHashMap<>();
    public final ConcurrentHashMap<String, String> lastOrderOf = new ConcurrentHashMap<>();
    public final Tracking tracking;
    public final Locations locations;
    public final Dispatch dispatch;
    public final Orders orders;
    public final Payments payments;
    public final Support support;

    public Ctx(Config cfg) {
        this.cfg = cfg;
        this.auth = new Auth(cfg);
        this.tracking = new Tracking(this);
        this.locations = new Locations(this);
        this.dispatch = new Dispatch(this);
        this.orders = new Orders(this);
        this.payments = new Payments(this);
        this.support = new Support(this);
    }
    public void start() { locations.start(); dispatch.start(); tracking.start(); }
    public void stop() { dispatch.stop(); locations.stop(); tracking.stop(); }
}
