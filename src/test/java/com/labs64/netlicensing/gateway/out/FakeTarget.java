package com.labs64.netlicensing.gateway.out;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import com.labs64.netlicensing.gateway.config.GatewayProperties;
import com.labs64.netlicensing.gateway.ledger.Change;
import com.labs64.netlicensing.gateway.ledger.Ledger;

/** Keeps what it hears about. */
public class FakeTarget implements ChangeTarget {

    public final List<Change> changes = new CopyOnWriteArrayList<>();
    /** The reason why every delivery fails; null if none does. */
    public volatile String failure;
    private final String name;

    public FakeTarget(final String name) {
        this.name = name;
    }

    public static Outbox outbox(final DataSource database, final ChangeTarget... targets) {
        return new Outbox(database, new Targets(new GatewayProperties(null, null, null, null), List.of(targets)),
                new Ledger(database));
    }

    /** Type and license of each. */
    public List<String> heard() {
        return changes.stream().map(change -> change.type() + " " + change.license()).toList();
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public boolean wants(final Change change) {
        return true;
    }

    @Override
    public void deliver(final Change change) throws DeliveryException {
        if (failure != null) {
            throw new DeliveryException(failure);
        }
        changes.add(change);
    }
}
