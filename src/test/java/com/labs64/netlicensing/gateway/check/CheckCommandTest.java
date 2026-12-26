package com.labs64.netlicensing.gateway.check;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.labs64.netlicensing.gateway.Databases;
import com.labs64.netlicensing.gateway.ledger.GrantRequest;
import com.labs64.netlicensing.gateway.ledger.Ledger;

@ExtendWith(OutputCaptureExtension.class)
class CheckCommandTest {

    private static final String EXAMPLE = "src/main/resources/sources/example.yaml";
    private static final String FASTSPRING = "src/main/resources/sources/fastspring.yaml";

    private static final String SHOP = "src/main/resources/sources/shop.yaml";
    private static final String BILLING = "src/main/resources/sources/billing.yaml";

    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    private int check(final String... args) {
        return CheckCommand.run(args, new PrintStream(bytes, true, StandardCharsets.UTF_8));
    }

    private String output() {
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void printsTheOperationsOfASample() {
        assertThat(check("check", EXAMPLE, "samples/example/purchase.txt", "--products", "pro=E1")).isZero();

        assertThat(output()).contains("create licensee cust-7", "create license 1001-pro-1 template=E1",
                "create license 1001-pro-2 template=E1");
    }

    @Test
    void printsNoLogLines(final CapturedOutput log) {
        check("check", EXAMPLE, "samples/example/purchase.txt");

        check("check", FASTSPRING, "samples/fastspring/return-created.json");

        assertThat(log.getAll()).isEmpty();
    }

    @Test
    void anyProductIsAcceptedWithoutAProductMap() {
        assertThat(check("check", EXAMPLE, "samples/example/purchase.txt")).isZero();

        assertThat(output()).contains("create license 1001-pro-1");
    }

    @Test
    void unmappedProductFails() {
        assertThat(check("check", EXAMPLE, "samples/example/purchase.txt", "--products", "basic=E1")).isEqualTo(1);

        assertThat(output()).contains("unmapped product pro");
    }

    @Test
    void existingEntitiesCanBeDeclared() {
        assertThat(check("check", FASTSPRING, "samples/fastspring/order-completed.json", "--existing",
                "acc-1,ord-1-cloud-storage-1")).isZero();
        assertThat(output()).contains("create license ord-1-cloud-storage-2").doesNotContain("create licensee");

        assertThat(check("check", FASTSPRING, "samples/fastspring/return-created.json", "--existing",
                "ord-1-cloud-storage-1")).isZero();
        assertThat(output()).contains("deactivate license ord-1-cloud-storage-1").doesNotContain("waiting");
    }

    @Test
    void anExistingLicenseIsDeactivatedByARefundInTheSameSample(@TempDir final Path directory) throws Exception {
        final String order = Files.readString(Path.of("samples/fastspring/order-completed.json")).strip();
        final String refund = Files.readString(Path.of("samples/fastspring/return-created.json")).strip();
        final int first = order.indexOf('{', 1);
        final Path both = directory.resolve("both.json");
        // the refund first, so that the existing license is looked up without being created
        Files.writeString(both, refund.substring(0, refund.lastIndexOf(']')) + "," + order.substring(first));

        assertThat(check("check", FASTSPRING, both.toString(), "--existing", "ord-1-cloud-storage-1")).isZero();
        assertThat(output()).contains("create license ord-1-pro-monthly-1",
                "deactivate license ord-1-cloud-storage-1").doesNotContain("create license ord-1-cloud", "Failed");
    }

    @Test
    void aRefundWithoutItsPurchaseIsNamedAsWaiting() {
        assertThat(check("check", FASTSPRING, "samples/fastspring/return-created.json")).isZero();

        assertThat(output()).contains("event evt-return-1 return.created",
                "waiting ord-1-cloud-storage: purchase not found");
    }

    @Test
    void aChargebackThatRevokesNothingFailsTheCheck() {
        assertThat(check("check", FASTSPRING, "samples/fastspring/chargeback-created.json")).isEqualTo(1);

        assertThat(output()).contains("Failed: nothing to deactivate at fastspring.yaml:");
    }

    @Test
    void aSyncThatFailsFailsTheCheck(@TempDir final Path directory) throws Exception {
        final Path mapping = directory.resolve("clash.yaml");
        Files.writeString(mapping, """
                source: clash
                verify: { type: token, header: X-T }
                events: { each: body.events, id: event.id, type: event.type }
                on:
                  one: [ { license.create: { licensee: event.acc, number: '"o"', product: '"a"', quantity: '1' } } ]
                  two: [ { license.create: { licensee: event.acc, number: '"o-1"', product: '"a"' } } ]
                """);
        final Path sample = directory.resolve("sample.json");
        Files.writeString(sample, """
                {"events": [{"id": "1", "type": "one", "acc": "c1"}, {"id": "2", "type": "two", "acc": "c2"}]}
                """);

        assertThat(check("check", mapping.toString(), sample.toString())).isEqualTo(1);
        assertThat(output()).contains("Failed: o-1: license belongs to another licensee");
    }

    @Test
    void aLargePurchaseIsShownInFull(@TempDir final Path directory) throws Exception {
        final Path sample = directory.resolve("large.txt");
        Files.writeString(sample, Files.readString(Path.of("samples/example/purchase.txt")).strip()
                .replace("quantity=2", "quantity=60"));

        assertThat(CheckCommand.run(new String[] { "check", EXAMPLE, sample.toString() },
                new PrintStream(bytes, true, StandardCharsets.UTF_8),
                Instant.parse("2026-12-25T10:00:00.123456789Z"))).isZero();

        assertThat(output().lines().filter(line -> line.contains("create license "))).hasSize(60);
    }

    @Test
    void aGrantThatIsStillDueIsAFailure() {
        final DataSource database = Databases.h2();
        final Ledger ledger = new Ledger(database);
        ledger.grant(new GrantRequest("s", "o1-a", "c1", "a", "E1", Map.of(), 1, true));

        assertThat(CheckCommand.failures(database)).containsExactly("o1-a: not finished");

        final Instant now = Instant.now();
        ledger.syncFailed(ledger.dueGrants(now, 1).getFirst(), "Timeout", now);
        assertThat(CheckCommand.failures(database)).containsExactly("o1-a: Timeout");
    }

    @Test
    void printsGrantsThenLicenseOperationsThenMessages(@TempDir final Path directory) throws Exception {
        final Path target = Files.writeString(directory.resolve("mycrm.yaml"), """
                target: mycrm
                auth: { type: header, header: X-Key }
                on:
                  license.created:
                    when: change.license.endsWith("-2")
                    send: { contact: 'change.customerIds["mycrm"]', license: change.license }
                """);

        assertThat(check("check", SHOP, "samples/shop/order-paid.json", "--products", "pro=E1", "--target",
                target.toString())).isZero();

        assertThat(output().lines()).containsExactly("event evt-1 order.paid",
                "  grant ord-1-pro: customer acc-1, product pro, template E1, 3 bought, 3 owed",
                "  create licensee acc-1 {aliases=[\"jane@example.com\"]}",
                "  create license ord-1-pro-1 template=E1 licensee=acc-1",
                "  create license ord-1-pro-2 template=E1 licensee=acc-1",
                "  create license ord-1-pro-3 template=E1 licensee=acc-1",
                "  no message for license.created ord-1-pro-1",
                "  message for license.created ord-1-pro-2: {\"contact\":\"crm-77\",\"license\":\"ord-1-pro-2\"}",
                "  no message for license.created ord-1-pro-3");
    }

    @Test
    void aMessageThatCannotBeBuiltFailsTheCheck(@TempDir final Path directory) throws Exception {
        final Path target = Files.writeString(directory.resolve("bad.yaml"), """
                target: bad
                on:
                  license.created:
                    send: { why: change.reason }
                """);

        assertThat(check("check", EXAMPLE, "samples/example/purchase.txt", "--target", target.toString()))
                .isEqualTo(1);
        assertThat(output()).contains("create license 1001-pro-2",
                "Failed: message for license.created 1001-pro-1: bad.yaml:4");

        assertThat(check("check", EXAMPLE, "samples/example/purchase.txt", "--target", EXAMPLE)).isEqualTo(1);
        assertThat(output()).contains("unknown key in target");
    }

    @Test
    void aRefundShowsWhatIsLeft() {
        assertThat(check("check", FASTSPRING, "samples/fastspring/return-created.json")).isZero();

        assertThat(output()).contains("  grant ord-1-cloud-storage: no purchase, only refunds");
    }

    @ParameterizedTest
    @ValueSource(strings = { "chargeback-created", "subscription-ended" })
    void anEventThatNeedsTheMappedProductsSaysSo(final String sample) {
        final String hint = "needs the list of mapped products, which is empty here";
        final String file = "samples/billing/" + sample + ".json";

        assertThat(check("check", BILLING, file)).isZero();
        assertThat(output()).contains("  no purchase or refund", hint);

        bytes.reset();
        assertThat(check("check", BILLING, file, "--products", "pro-monthly=E1")).isZero();
        assertThat(output()).contains("grant ch-1-pro-monthly").doesNotContain(hint, "no purchase or refund");

        assertThat(check("check", FASTSPRING, "samples/fastspring/chargeback-created.json")).isEqualTo(1);
        assertThat(output()).contains("Failed: nothing to deactivate", hint);
    }

    @Test
    void otherFailuresAndEventsWithNothingToDoSayNothingAboutProducts(@TempDir final Path directory)
            throws Exception {
        final Path mapping = Files.writeString(directory.resolve("m.yaml"), """
                source: m
                verify: { type: token, header: X-T }
                events: { id: event.id, type: event.type }
                on:
                  nothing:
                    - claim: { key: '"k"', by: event.id, as: mine }
                  failing:
                    - license.create: { licensee: '"c"', number: '"n"', product: '"p"', quantity: '0' }
                  unrelated:
                    - forEach: event.items
                      as: item
                      requireMatch: true
                      do: [ { license.deactivate: { number: item } } ]
                """);

        for (final String type : List.of("nothing", "failing", "unrelated")) {
            check("check", mapping.toString(), Files.writeString(directory.resolve(type + ".json"),
                    "{\"id\": \"e1\", \"type\": \"" + type + "\", \"items\": []}").toString());
        }

        assertThat(output()).contains("  no purchase or refund\n",
                "Failed: quantity must be a whole number", "Failed: nothing to deactivate")
                .doesNotContain("products");
    }

    @Test
    void anEventWithoutARuleIsNamed(@TempDir final Path directory) throws Exception {
        final Path sample = Files.writeString(directory.resolve("other.txt"), "event=other&order_id=1&product=pro");

        assertThat(check("check", EXAMPLE, sample.toString())).isZero();

        assertThat(output()).isEqualTo("event other-1-pro other (ignored: no rule)\n");
    }

    @Test
    void skippedEventsAreReported() {
        assertThat(check("check", EXAMPLE, "samples/example/purchase.txt")).isZero();
        final String body = "samples/fastspring/order-completed.json";
        assertThat(check("check", FASTSPRING, body)).isZero();
        assertThat(output()).contains("event evt-order-1 order.completed");
    }

    @Test
    void badInputExits1WithAMessage() {
        assertThat(check("check")).isEqualTo(1);
        assertThat(check("check", "nope.yaml", "samples/example/purchase.txt")).isEqualTo(1);
        assertThat(check("check", EXAMPLE, "samples/fastspring/order-completed.json")).isEqualTo(1);
        assertThat(check("check", EXAMPLE, "samples/example/purchase.txt", "--colour", "red")).isEqualTo(1);

        assertThat(output()).contains("Usage", "nope.yaml", "--colour");
    }
}
