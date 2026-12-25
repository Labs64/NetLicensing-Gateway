package com.labs64.netlicensing.gateway.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;

import com.labs64.netlicensing.gateway.ledger.LedgerWriter;
import com.labs64.netlicensing.gateway.licensing.InMemoryLicensing;
import com.labs64.netlicensing.gateway.support.SafeLog;

@ExtendWith(OutputCaptureExtension.class)
class MappingRunnerTest {

    private static final String YAML = """
            source: demo
            verify: { type: token, header: X-T }
            events: { id: event.id, type: event.type }
            on:
              buy:
                - licensee.ensure: { number: event.acc, alias: "has(event.mail) ? event.mail : ''" }
                - forEach: event.items
                  as: item
                  do:
                    - license.create:
                        licensee: event.acc
                        number: event.order + "-" + item.p
                        product: item.p
                        quantity: item.q
              single:
                - license.create: { licensee: event.acc, number: event.order, product: event.p, properties: { note: event.id } }
              return:
                - license.deactivate:
                    number: event.order + "-" + event.p
                    product: event.p
                    units: event.q
                    reason: event.ret
              chargeback:
                - forEach: config.productIds
                  as: p
                  requireMatch: true
                  do:
                    - license.deactivate: { number: 'event.order + "-" + p', units: all, reason: event.order, onMissing: skip }
              cancel:
                - forEach: event.orders
                  as: o
                  do:
                    - forEach: event.products
                      as: p
                      requireMatch: true
                      do:
                        - license.deactivate: { number: 'o + "-" + p', product: p, reason: '"x"' }
                          when: event.ok
              rows:
                - forEach: event.rows
                  as: row
                  do:
                    - forEach: row
                      as: p
                      requireMatch: true
                      do:
                        - license.deactivate: { number: p, product: p }
              revoke:
                - license.deactivate: { number: event.order }
              forget:
                - license.deactivate: { number: event.order, onMissing: skip }
              renew:
                - claim: { key: event.period, by: event.order, as: mine }
                  when: event.ok
                - license.create: { licensee: event.acc, number: event.order, product: event.p }
                  when: mine
              rename:
                - licensee.setProperty: { number: event.acc, name: '"name"', value: event.name }
              connect:
                - licensee.link: { number: event.acc, system: '"crm"', id: event.crm }
              mixed:
                - licensee.ensure: { number: event.acc }
                - licensee.link: { number: event.acc, system: '"crm"', id: '"77"' }
                - claim: { key: '"k"', by: '"o"', as: mine }
                - license.deactivate: { number: '"o0"' }
                - forEach: event.items
                  as: item
                  do:
                    - license.create: { licensee: event.acc, number: item, product: item }
              pair:
                - license.create: { licensee: event.acc, number: event.first, product: '"a"', quantity: '1' }
                - license.create: { licensee: event.acc, number: event.second, product: '"a"', quantity: '1' }
              clash:
                - license.create: { licensee: event.acc, number: event.first, product: '"a"', quantity: '1' }
                - license.create: { licensee: event.acc, number: event.second, product: '"a"' }
              takeback:
                - forEach: event.lines
                  as: line
                  do:
                    - license.deactivate: { number: line.n, units: line.u, reason: line.r }
              explode:
                - licensee.ensure: { number: event.mail.nothing }
            """;

    private final EventHarness gateway = new EventHarness(YAML, "demo.yaml", Map.of("a", "E1", "b", "E2"));
    private final InMemoryLicensing nlic = gateway.nlic;

    private void process(final String type, final Map<String, Object> data) {
        final Map<String, Object> raw = new HashMap<>(data);
        raw.put("id", "evt-1");
        raw.put("type", type);
        gateway.apply(new Event("evt-1", type, false, raw));
    }

    private void buy(final Object quantity) {
        process("buy", Map.of("acc", "acc1", "order", "o1", "mail", "jane@x.test",
                "items", List.of(Map.of("p", "a", "q", quantity))));
    }

    private void refund(final Object quantity, final String reason) {
        process("return", Map.of("order", "o1", "p", "a", "q", quantity, "ret", reason));
    }

    @Test
    void createsLicenseeWithAliasAndUnits() {
        buy(3);

        assertThat(nlic.licensees.get("acc1")).containsEntry("aliases", "[\"jane@x.test\"]");
        assertThat(nlic.licenses).containsOnlyKeys("o1-a-1", "o1-a-2", "o1-a-3");
        assertThat(nlic.licenses.get("o1-a-1").template).isEqualTo("E1");
        assertThat(nlic.licenses.get("o1-a-1").properties).isEmpty();
    }

    @Test
    void noEmailStillCreatesLicensee() {
        process("buy", Map.of("acc", "acc1", "order", "o1", "items", List.of(Map.of("p", "a", "q", 1))));

        assertThat(nlic.licensees.get("acc1")).doesNotContainKey("aliases");
    }

    @Test
    void anAliasTakenByAnotherLicenseeDoesNotFailTheEventButWaits() {
        buy(1);

        process("buy", Map.of("acc", "acc2", "order", "o2", "mail", "jane@x.test", "items", List.of()));

        assertThat(nlic.licensees).containsOnlyKeys("acc1");
        assertThat(gateway.ledger.findCustomer("demo", "acc2").orElseThrow().attempts()).isEqualTo(1);
    }

    @Test
    void createWithoutQuantityUsesTheNumberAndTimeVolumeStartsNow() {
        nlic.licensees.put("acc1", Map.of());
        nlic.timeVolumeTemplates.add("E2");

        process("single", Map.of("acc", "acc1", "order", "o9", "p", "b"));

        assertThat(nlic.licenses.get("o9").properties)
                .containsExactlyInAnyOrderEntriesOf(Map.of("note", "evt-1", "startDate", "now"));
    }

    @Test
    void ignoredProductIsSkippedAndUnmappedFails() {
        process("single", Map.of("acc", "acc1", "order", "o1", "p", "free"));
        assertThat(nlic.licenses).isEmpty();

        assertThatThrownBy(() -> process("single", Map.of("acc", "acc1", "order", "o1", "p", "zzz")))
                .hasMessageContaining("unmapped product zzz");
    }

    @Test
    void aFailedEventLeavesNothingInTheLedger() {
        assertThatThrownBy(() -> process("mixed", Map.of("acc", "acc1", "items", List.of("a", "zzz"))))
                .hasMessageContaining("unmapped product zzz");

        for (final String table : List.of("customer", "customer_link", "claim", "revocation", "license_grant")) {
            assertThat(gateway.count(table)).as(table).isZero();
        }

        process("mixed", Map.of("acc", "acc1", "items", List.of("a", "b")));
        for (final String table : List.of("customer", "customer_link", "claim", "revocation")) {
            assertThat(gateway.count(table)).as(table).isEqualTo(1);
        }
        assertThat(nlic.activeLicenses()).containsExactly("a", "b");
    }

    @Test
    void repeatCreatesNothingNewAndNeverReactivates() {
        buy(2);
        refund(1, "r1");

        buy(2);

        assertThat(nlic.licenses).hasSize(2);
        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
    }

    @Test
    void replayedPartialReturnDeactivatesNoMore() {
        buy(3);

        refund(1, "r1");
        refund(1, "r1");

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1", "o1-a-2");
    }

    @Test
    void secondReturnTakesNextUnit() {
        buy(3);

        refund(1, "r1");
        refund(1, "r2");

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
    }

    @Test
    void concurrentReturnsEachTakeTheirOwnUnit() throws Exception {
        buy(3);
        // hold every deactivation back long enough for the other refund to read the same state
        nlic.beforeDeactivate = () -> {
            try {
                Thread.sleep(100);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        try (var threads = Executors.newFixedThreadPool(2)) {
            final var first = threads.submit(() -> refund(1, "r1"));
            final var second = threads.submit(() -> refund(1, "r2"));
            first.get();
            second.get();
        }

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
    }

    @Test
    void returnBeforeAllUnitsExistReducesALaterPurchase() {
        buy(1);

        refund(2, "r1");
        assertThat(nlic.activeLicenses()).isEmpty();
        assertThat(gateway.problems()).containsExactly("o1-a: refund exceeds purchase");

        buy(3);
        assertThat(nlic.activeLicenses()).hasSize(1);
        assertThat(gateway.problems()).isEmpty();
    }

    @Test
    void returnBeforeAnyUnitExistsReducesTheLaterPurchase() {
        refund(1, "r1");
        assertThat(gateway.problems()).containsExactly("o1-a: purchase not found");

        buy(3);

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1", "o1-a-2");
        assertThat(gateway.problems()).isEmpty();
    }

    @Test
    void returnOfAnIgnoredProductDoesNothing() {
        process("return", Map.of("order", "o1", "p", "free", "q", 1, "ret", "r1"));

        assertThat(nlic.licenses).isEmpty();
        assertThat(gateway.count("revocation")).isZero();
    }

    @Test
    void chargebackDeactivatesAllUnitsOfAllProducts() {
        process("buy", Map.of("acc", "acc1", "order", "o1",
                "items", List.of(Map.of("p", "a", "q", 2), Map.of("p", "b", "q", 1))));

        process("chargeback", Map.of("order", "o1"));

        assertThat(nlic.activeLicenses()).isEmpty();
    }

    @Test
    void chargebackThatFindsNothingIsReportedOnce() {
        process("chargeback", Map.of("order", "o1"));

        assertThat(gateway.count("revocation")).isEqualTo(2);
        assertThat(gateway.problems()).containsExactly("evt-1: purchase not found");
    }

    @Test
    void chargebackOfOneOfTwoProductsReportsNothing() {
        buy(2);

        process("chargeback", Map.of("order", "o1"));

        assertThat(nlic.activeLicenses()).isEmpty();
        assertThat(gateway.problems()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({ "'', true", "free, true", "a, false" })
    void aLoopThatHasToMatchFailsIfItRevokesNothing(final String product, final boolean ok) {
        buy(1);

        assertThatThrownBy(() -> cancel(List.of("o1"), product.isEmpty() ? List.of() : List.of(product), ok))
                .isInstanceOf(EventFailedException.class)
                .hasMessage("nothing to deactivate at demo.yaml:" + line("event.products"));

        assertThat(gateway.count("revocation")).isZero();
        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
    }

    @Test
    void onePassThatRevokesNothingFailsTheWholeEvent() {
        final Map<String, Object> data = Map.of("rows", List.of(List.of("a"), List.of("free")));

        assertThatThrownBy(() -> process("rows", data)).hasMessageContaining("nothing to deactivate");

        assertThat(gateway.count("revocation")).isZero();
    }

    @Test
    void anUnknownOrderIsReportedBesideAKnownOne() {
        buy(1);

        cancel(List.of("o1", "o2"), List.of("a", "b"), true);

        assertThat(nlic.activeLicenses()).isEmpty();
        assertThat(gateway.problems()).containsExactly("evt-1: purchase not found");
        final String loop = "evt-1@demo.yaml:" + line("event.products");
        assertThat(gateway.jdbc.sql("SELECT DISTINCT match_group FROM revocation ORDER BY 1").query(String.class)
                .list()).containsExactly(loop + "#0", loop + "#1");
    }

    private void cancel(final List<String> orders, final List<String> products, final boolean ok) {
        process("cancel", Map.of("orders", orders, "products", products, "ok", ok));
    }

    private static int line(final String text) {
        return YAML.substring(0, YAML.indexOf(text)).split("\n", -1).length;
    }

    @Test
    void theGroupOfALoopIsTheEventAndItsPlaceInTheFile() {
        process("chargeback", Map.of("order", "o1"));

        assertThat(gateway.jdbc.sql("SELECT DISTINCT match_group FROM revocation").query(String.class).single())
                .isEqualTo("evt-1@demo.yaml:" + line("config.productIds"));
    }

    @Test
    void singleDeactivationHonoursOnMissing() {
        process("forget", Map.of("order", "o1"));
        assertThat(gateway.problems()).isEmpty();

        process("revoke", Map.of("order", "o2"));
        assertThat(gateway.problems()).containsExactly("o2: purchase not found");

        nlic.licensees.put("acc1", Map.of());
        process("single", Map.of("acc", "acc1", "order", "o3", "p", "a"));
        process("revoke", Map.of("order", "o3"));

        assertThat(nlic.licenses).containsOnlyKeys("o3");
        assertThat(nlic.activeLicenses()).isEmpty();
    }

    @Test
    void aSkippedClaimIsFalseAndClaimsNothing() {
        nlic.licensees.put("acc1", Map.of());

        renew("o1", false);
        assertThat(nlic.licenses).isEmpty();
        assertThat(gateway.count("claim")).isZero();

        renew("o2", true);
        renew("o3", true);
        renew("o2", true);
        assertThat(nlic.licenses).containsOnlyKeys("o2");
    }

    @Test
    void aLostClaimIsLoggedWithoutItsKey(final CapturedOutput output) {
        renew("o1", true);
        renew("o1", true);
        renew("o2", false);
        assertThat(output.getAll()).doesNotContain("already claimed");

        renew("o2", true);

        assertThat(output.getAll().lines().filter(line -> line.contains("already claimed"))).singleElement()
                .asString().contains("WARN").endsWith("source=demo event=evt-1 type=renew already claimed by another: "
                        + "demo.yaml:" + line("claim: { key: event.period"));
    }

    private void renew(final String order, final boolean ok) {
        process("renew", Map.of("acc", "acc1", "ok", ok, "period", "2026-12", "order", order, "p", "a"));
    }

    @Test
    void setsALicenseeProperty() {
        buy(1);

        process("rename", Map.of("acc", "acc1", "name", "Jane"));

        assertThat(nlic.licensees.get("acc1")).containsEntry("name", "Jane");
    }

    @Test
    void linksACustomerAndAClashDoesNotFailTheEvent() {
        process("connect", Map.of("acc", "acc1", "crm", 77));
        process("connect", Map.of("acc", "acc2", "crm", 77));

        assertThat(gateway.jdbc.sql("SELECT customer_number, external_id FROM customer_link").query().singleRow())
                .containsEntry("customer_number", "acc1").containsEntry("external_id", "77");
        assertThat(gateway.problems()).containsExactly("acc2: link belongs to another customer");
    }

    @Test
    void aLockedLedgerIsNotAFailedEvent() {
        final LedgerWriter locked = (LedgerWriter) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] { LedgerWriter.class }, (proxy, method, args) -> {
                    throw new CannotAcquireLockException("locked");
                });

        assertThatThrownBy(() -> gateway.source.apply(
                new Event("e", "revoke", false, Map.of("order", "o1")), locked))
                .isInstanceOf(PessimisticLockingFailureException.class);
    }

    @Test
    void anUnexpectedErrorNamesOnlyItsKind() {
        final LedgerWriter broken = (LedgerWriter) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] { LedgerWriter.class }, (proxy, method, args) -> {
                    throw new DataIntegrityViolationException("jane@x.test");
                });

        assertThatThrownBy(() -> gateway.source.apply(
                new Event("e", "revoke", false, Map.of("order", "o1")), broken))
                .isInstanceOf(EventFailedException.class).hasMessage("DataIntegrityViolationException");
    }

    @Test
    void duplicateProductInOneEventFails() {
        assertThatThrownBy(() -> process("buy", Map.of("acc", "acc1", "order", "o1",
                "items", List.of(Map.of("p", "a", "q", 2), Map.of("p", "a", "q", 3)))))
                .isInstanceOf(EventFailedException.class).hasMessageContaining("twice");
    }

    @ParameterizedTest
    @CsvSource({ "o1-a, 1, r1, o1-a, 1, r1, false", "o1-a, 1, r1, o1-a, 2, r1, false",
            "o1-a, 1, r1, o1-a, all, r1, false", "o1-a, all, r1, o1-a, 1, r1, false",
            "o1-a, all, r1, o1-a, all, r1, true", "o1-a, 1, r1, o1-a, 1, r2, true",
            "o1-a, 1, r1, o2-a, 1, r1, true" })
    void aNumberIsDeactivatedOnlyOnceUnderAReasonUnlessBothTimesEntirely(final String first, final String units,
            final String reason, final String second, final String otherUnits, final String otherReason,
            final boolean ok) {
        final Map<String, Object> data = Map.of("lines", List.of(Map.of("n", first, "u", units, "r", reason),
                Map.of("n", second, "u", otherUnits, "r", otherReason)));

        if (ok) {
            process("takeback", data);
            assertThat(gateway.count("revocation")).isPositive();
        } else {
            assertThatThrownBy(() -> process("takeback", data)).isInstanceOf(EventFailedException.class)
                    .hasMessageContaining("twice");
            assertThat(gateway.count("revocation")).isZero();
        }
    }

    @Test
    void aProductNumberThatLooksLikeAUnitIsNoDuplicate() {
        nlic.licensees.put("acc1", Map.of());

        process("pair", Map.of("acc", "acc1", "first", "x", "second", "x-1"));
        assertThat(nlic.licenses).containsOnlyKeys("x-1", "x-1-1");

        assertThatThrownBy(() -> process("clash", Map.of("acc", "acc1", "first", "y", "second", "y-1")))
                .hasMessageContaining("twice");
        assertThatThrownBy(() -> process("clash", Map.of("acc", "acc1", "first", "z", "second", "z")))
                .hasMessageContaining("twice");
    }

    @ParameterizedTest
    @ValueSource(strings = { "\"3\"", "3" })
    void quantityMayBeTextOrNumber(final String quantity) {
        buy(quantity.startsWith("\"") ? "3" : (Object) 3);

        assertThat(nlic.licenses).hasSize(3);
    }

    @ParameterizedTest
    @ValueSource(strings = { "0", "abc", "1001", "-1", "" })
    void unusableQuantityFails(final String quantity) {
        assertThatThrownBy(() -> buy(quantity)).hasMessageContaining("quantity");
        assertThat(nlic.licenses).isEmpty();
    }

    @Test
    void fractionalQuantityFails() {
        assertThatThrownBy(() -> buy(2.5)).hasMessageContaining("quantity");
    }

    @Test
    void anEventThatWritesNothingSaysSo(final CapturedOutput output) {
        nlic.licensees.put("acc1", Map.of());
        renew("o1", true);
        assertThat(output.getAll()).contains("type=renew processed").doesNotContain("nothing to do");

        renew("o2", true);

        assertThat(output.getAll()).contains("type=renew processed: nothing to do");
    }

    @Test
    void unknownEventTypeIsIgnored() {
        assertThat(gateway.source.handles("buy")).isTrue();
        assertThat(gateway.source.handles("something.else")).isFalse();

        process("something.else", Map.of());

        assertThat(gateway.count("customer")).isZero();
    }

    @Test
    void failureLogsNoData(final CapturedOutput output) {
        assertThatThrownBy(() -> process("explode", Map.of("mail", "jane@x.test")))
                .isInstanceOf(EventFailedException.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("jane"));

        assertThat(output.getAll()).doesNotContain("jane@x.test");
    }

    @Test
    void maskHidesAddressesAndLineBreaks() {
        assertThat(SafeLog.mask("jane@x.test")).isEqualTo("***");
        assertThat(SafeLog.mask("a\r\nb")).isEqualTo("a__b");
        assertThat(SafeLog.mask(null)).isEqualTo("null");
    }
}
