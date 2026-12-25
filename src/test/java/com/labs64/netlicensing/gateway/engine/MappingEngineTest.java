package com.labs64.netlicensing.gateway.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.labs64.netlicensing.gateway.config.SourceRuntime;
import com.labs64.netlicensing.gateway.licensing.Account;
import com.labs64.netlicensing.gateway.licensing.InMemoryLicensing;
import com.labs64.netlicensing.gateway.mapping.MappingLoader;
import com.labs64.netlicensing.gateway.support.SafeLog;

@ExtendWith(OutputCaptureExtension.class)
class MappingEngineTest {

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
              revoke:
                - license.deactivate: { number: event.order }
              forget:
                - license.deactivate: { number: event.order, onMissing: skip }
              renew:
                - licensee.read: { number: event.acc, as: lic }
                  when: event.ok
                - licensee.setProperty: { number: event.acc, name: '"seq"', value: event.seq }
                  when: event.ok
              explode:
                - licensee.ensure: { number: event.mail.nothing }
            """;

    private final MappingEngine engine = new MappingEngine();
    private final InMemoryLicensing nlic = new InMemoryLicensing();
    private final SourceRuntime source = new SourceRuntime(new MappingLoader().load(YAML, "demo.yaml"), "s",
            new Account("u", "k"), "P1", Map.of("a", "E1", "b", "E2"), Set.of("free"), false);

    private void process(final String type, final Map<String, Object> data) {
        final Map<String, Object> raw = new java.util.HashMap<>(data);
        raw.put("id", "evt-1");
        raw.put("type", type);
        engine.process(source, new Event("evt-1", type, false, raw), nlic);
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
    void aliasTakenByAnotherLicenseeFails() {
        buy(1);

        assertThatThrownBy(() -> process("buy", Map.of("acc", "acc2", "order", "o2", "mail", "jane@x.test",
                "items", List.of()))).isInstanceOf(EventFailedException.class).hasMessageContaining("alias");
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

        try (var threads = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            final var first = threads.submit(() -> refund(1, "r1"));
            final var second = threads.submit(() -> refund(1, "r2"));
            first.get();
            second.get();
        }

        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
    }

    @Test
    void returnBeforeAllUnitsExistFails() {
        buy(1);

        assertThatThrownBy(() -> refund(2, "r1")).isInstanceOf(EventFailedException.class);
        assertThat(nlic.activeLicenses()).containsExactly("o1-a-1");
    }

    @Test
    void returnBeforeAnyUnitExistsFails() {
        assertThatThrownBy(() -> refund(1, "r1")).hasMessageContaining("nothing to deactivate");
    }

    @Test
    void returnOfAnIgnoredProductDoesNothing() {
        process("return", Map.of("order", "o1", "p", "free", "q", 1, "ret", "r1"));

        assertThat(nlic.licenses).isEmpty();
    }

    @Test
    void chargebackDeactivatesAllUnitsOfAllProducts() {
        process("buy", Map.of("acc", "acc1", "order", "o1",
                "items", List.of(Map.of("p", "a", "q", 2), Map.of("p", "b", "q", 1))));

        process("chargeback", Map.of("order", "o1"));

        assertThat(nlic.activeLicenses()).isEmpty();
    }

    @Test
    void chargebackThatFindsNothingFails() {
        assertThatThrownBy(() -> process("chargeback", Map.of("order", "o1")))
                .hasMessageContaining("nothing to deactivate");
    }

    @Test
    void singleDeactivationHonoursOnMissing() {
        nlic.licensees.put("acc1", Map.of());
        assertThatThrownBy(() -> process("revoke", Map.of("order", "o1"))).isInstanceOf(EventFailedException.class);

        process("forget", Map.of("order", "o1"));
        process("single", Map.of("acc", "acc1", "order", "o1", "p", "a"));
        process("revoke", Map.of("order", "o1"));

        assertThat(nlic.activeLicenses()).isEmpty();
    }

    @Test
    void readsAndSetsLicenseePropertiesWhenAsked() {
        process("renew", Map.of("acc", "acc1", "ok", false, "seq", 2));

        assertThatThrownBy(() -> process("renew", Map.of("acc", "acc1", "ok", true, "seq", 2)))
                .hasMessageContaining("licensee not found");
        buy(1);
        process("renew", Map.of("acc", "acc1", "ok", true, "seq", 2));

        assertThat(nlic.licensees.get("acc1")).containsEntry("seq", "2");
    }

    @Test
    void duplicateProductInOneEventFails() {
        assertThatThrownBy(() -> process("buy", Map.of("acc", "acc1", "order", "o1",
                "items", List.of(Map.of("p", "a", "q", 2), Map.of("p", "a", "q", 3)))))
                .isInstanceOf(EventFailedException.class).hasMessageContaining("twice");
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
        process("renew", Map.of("acc", "acc1", "ok", false, "seq", 2));

        assertThat(output.getAll()).contains("type=renew processed: nothing to do");
    }

    @Test
    void unknownEventTypeIsIgnored() {
        process("something.else", Map.of());

        assertThat(nlic.licensees).isEmpty();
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
