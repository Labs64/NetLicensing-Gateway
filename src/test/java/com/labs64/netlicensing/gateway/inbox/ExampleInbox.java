package com.labs64.netlicensing.gateway.inbox;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import com.labs64.netlicensing.gateway.config.Accounts;
import com.labs64.netlicensing.gateway.config.GatewayProperties;
import com.labs64.netlicensing.gateway.config.SourceRegistry;
import com.labs64.netlicensing.gateway.ledger.Ledger;

/** The inbox of a Gateway with the shipped example source, which has the name {@code example}. */
public final class ExampleInbox {

    public final Inbox inbox;
    private final EventSource source;

    /** @param products the product map, {@code product=template,...} */
    public ExampleInbox(final DataSource database, final String products, final EventSource... others) {
        final EventSources sources = new EventSources(new SourceRegistry(properties(products)), List.of(others),
                new RequestVerifier(), new EventParser(), new MappingRunner());
        source = sources.find("example").orElseThrow();
        inbox = new Inbox(database, sources, new Ledger(database));
    }

    public static Accounts accounts() {
        return new Accounts(properties(""));
    }

    private static GatewayProperties properties(final String products) {
        return new GatewayProperties(new GatewayProperties.Netlicensing("http://nlic", "key"), null, Map.of("example",
                new GatewayProperties.Source("secret", "P1", products, List.of(), false, null, null)), null);
    }

    public void buy(final String order, final String product, final int quantity) {
        receive("event=purchase&customer_id=c1&order_id=" + order + "&product=" + product + "&quantity=" + quantity);
    }

    public void refund(final String order, final String product) {
        receive("event=refund&order_id=" + order + "&product=" + product);
    }

    /** Saves the event of a verified request. */
    public void receive(final String form) {
        inbox.save(source, source.parse(form.getBytes(StandardCharsets.UTF_8)));
    }

    public void applyAll() {
        while (inbox.applyNext()) {
            // goes on with the next one
        }
    }
}
