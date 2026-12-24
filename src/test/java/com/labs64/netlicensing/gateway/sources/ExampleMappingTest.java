package com.labs64.netlicensing.gateway.sources;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

class ExampleMappingTest {

    private final SourceTestSupport shop = new SourceTestSupport("example", Map.of("pro", "E1"));

    @Test
    void purchaseThenRefund() {
        shop.send(SourceTestSupport.read("samples/example/purchase.txt"));

        assertThat(shop.nlic.licensees).containsOnlyKeys("cust-7");
        assertThat(shop.nlic.activeLicenses()).containsExactly("1001-pro-1", "1001-pro-2");

        shop.send("event=refund&order_id=1001&product=pro");

        assertThat(shop.nlic.activeLicenses()).isEmpty();
    }

    @Test
    void quantityDefaultsToOne() {
        shop.send("event=purchase&order_id=1002&customer_id=c&product=pro");

        assertThat(shop.nlic.licenses).containsOnlyKeys("1002-pro-1");
    }
}
